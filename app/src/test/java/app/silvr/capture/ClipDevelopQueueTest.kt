package app.silvr.capture

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Clips develop one at a time, oldest first; between frames the queue waits out the camera,
 * stops a cancelled clip (deleting it), and on a halt keeps every clip unfinished for later.
 */
class ClipDevelopQueueTest {
    /** Each clip has [frames] frames; each frame waits for one [step] so the test sets the pace. */
    private class FakeWorker(private val frames: Int = 2) : ClipDevelopQueue.Worker {
        val log = ArrayList<String>()
        val step = Channel<Unit>(Channel.UNLIMITED)
        var failOn: String? = null
        val bytes = HashMap<String, Long>()

        override suspend fun develop(id: String, checkpoint: suspend () -> Unit, onProgress: (done: Int, total: Int) -> Unit) {
            log += "start $id"
            for (f in 1..frames) {
                checkpoint()
                step.receive()
                if (id == failOn) error("negs failed on $id")
                onProgress(f, frames)
            }
            log += "done $id"
        }

        override fun failed(id: String, error: Throwable) {
            log += "failed $id: ${error.message}"
        }

        override fun cancelled(id: String) {
            log += "cancelled $id"
        }

        override fun mp4Bytes(id: String): Long = bytes[id] ?: 100L

        suspend fun frame() = step.send(Unit)
    }

    private fun queueTest(block: suspend (CoroutineScope) -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job())
        try {
            block(scope)
        } finally {
            scope.cancel()
        }
    }

    /** Lets every coroutine on the test's thread run until it waits. */
    private suspend fun settle() = repeat(10) { yield() }

    @Test
    fun clipsDevelopOneAtATimeOldestFirstAndCountWhatIsLeft() = queueTest { scope ->
        val worker = FakeWorker().apply { bytes["b"] = 250L }
        val queue = ClipDevelopQueue(scope, worker)
        assertTrue(queue.enqueue("a"))
        assertTrue(queue.enqueue("b"))
        assertEquals(2, queue.pending.value)
        assertEquals(2, queue.active.value)
        assertEquals(350L, queue.pendingMp4Bytes)
        settle()
        assertEquals(listOf("start a"), worker.log)

        worker.frame()
        settle()
        assertEquals(ClipDevelopQueue.Progress(clipId = "a", done = 1, total = 2, clips = 2), queue.progress.value)
        assertEquals(50, queue.progress.value.percent)

        worker.frame()
        settle()
        assertEquals(listOf("start a", "done a", "start b"), worker.log)
        assertEquals(1, queue.pending.value)
        assertEquals(250L, queue.pendingMp4Bytes)

        worker.frame()
        worker.frame()
        settle()
        assertEquals(listOf("start a", "done a", "start b", "done b"), worker.log)
        assertEquals(0, queue.pending.value)
        assertEquals(0, queue.active.value)
        assertEquals(0L, queue.pendingMp4Bytes)
        assertEquals(ClipDevelopQueue.Progress(), queue.progress.value)
    }

    @Test
    fun aClipAlreadyQueuedOrDevelopingIsNotQueuedTwice() = queueTest { scope ->
        val worker = FakeWorker()
        val queue = ClipDevelopQueue(scope, worker)
        assertTrue(queue.enqueue("a"))
        assertFalse(queue.enqueue("a"))
        settle()
        assertFalse("developing now", queue.enqueue("a"))
        assertEquals(1, queue.pending.value)
    }

    @Test
    fun cancellingTheClipDevelopingStopsItAfterTheFrameUnderWayAndDeletesIt() = queueTest { scope ->
        val worker = FakeWorker(frames = 3)
        val queue = ClipDevelopQueue(scope, worker)
        queue.enqueue("a")
        queue.enqueue("b")
        settle()
        assertTrue(queue.cancel("a"))
        settle()
        assertEquals("the frame under way finishes first", listOf("start a"), worker.log)
        worker.frame()
        settle()
        assertEquals(listOf("start a", "cancelled a", "start b"), worker.log)
        assertEquals(1, queue.pending.value)
    }

    @Test
    fun cancellingAWaitingClipTakesItOutAndDeletesIt() = queueTest { scope ->
        val worker = FakeWorker()
        val queue = ClipDevelopQueue(scope, worker)
        queue.enqueue("a")
        queue.enqueue("b")
        settle()
        assertTrue(queue.cancel("b"))
        settle()
        assertEquals(listOf("start a", "cancelled b"), worker.log)
        assertEquals(1, queue.pending.value)
        assertEquals(100L, queue.pendingMp4Bytes)
        assertFalse("not queued", queue.cancel("zzz"))
    }

    @Test
    fun aFailedClipKeepsItsRawForRetryAndTheNextOneDevelops() = queueTest { scope ->
        val worker = FakeWorker().apply { failOn = "a" }
        val queue = ClipDevelopQueue(scope, worker)
        queue.enqueue("a")
        queue.enqueue("b")
        settle()
        worker.frame()
        settle()
        assertEquals(listOf("start a", "failed a: negs failed on a", "start b"), worker.log)
        // Retry is a new enqueue.
        worker.failOn = null
        assertTrue(queue.enqueue("a"))
    }

    @Test
    fun theDevelopWaitsBetweenFramesWhileTheCameraIsBusy() = queueTest { scope ->
        val worker = FakeWorker()
        val queue = ClipDevelopQueue(scope, worker)
        val busy = MutableStateFlow(true)
        queue.pauseWhile(busy)
        queue.enqueue("a")
        settle()
        assertTrue(queue.progress.value.paused)
        worker.frame()
        settle()
        assertEquals("no frame while the camera records", 0, queue.progress.value.done)

        busy.value = false
        settle()
        assertFalse(queue.progress.value.paused)
        assertEquals(1, queue.progress.value.done)
        assertEquals("a paused clip still keeps the engine and the service", 1, queue.active.value)
    }

    @Test
    fun cancellingAPausedClipStopsItWithoutWaitingForTheCamera() = queueTest { scope ->
        val worker = FakeWorker()
        val queue = ClipDevelopQueue(scope, worker)
        val busy = MutableStateFlow(true)
        queue.pauseWhile(busy)
        queue.enqueue("a")
        settle()
        queue.cancel("a")
        settle()
        assertEquals(listOf("start a", "cancelled a"), worker.log)
        assertEquals(0, queue.pending.value)
    }

    @Test
    fun theActivityGoingAwayReleasesItsPauseButAnotherActivitysStays() = queueTest { scope ->
        val worker = FakeWorker()
        val queue = ClipDevelopQueue(scope, worker)
        val old = MutableStateFlow(true)
        val current = MutableStateFlow(true)
        queue.pauseWhile(old)
        queue.pauseWhile(current)
        queue.enqueue("a")
        settle()
        queue.stopPausingFor(old)
        worker.frame()
        settle()
        assertTrue("the activity on screen is still recording", queue.progress.value.paused)
        queue.stopPausingFor(current)
        settle()
        assertEquals(1, queue.progress.value.done)
    }

    @Test
    fun aHaltKeepsEveryClipUnfinishedAndResumeDevelopsThemAgainFromTheStart() = queueTest { scope ->
        val worker = FakeWorker()
        val queue = ClipDevelopQueue(scope, worker)
        queue.enqueue("a")
        queue.enqueue("b")
        settle()
        queue.halt()
        assertEquals(2, queue.pending.value)
        assertEquals("the frame under way still renders: the engine stays for it", 2, queue.active.value)
        worker.frame()
        settle()
        assertEquals("then the service and the engine may stop", 0, queue.active.value)
        assertEquals("nothing failed or deleted", listOf("start a"), worker.log)
        assertNull(queue.progress.value.clipId)
        assertEquals(2, queue.pending.value)
        assertEquals(200L, queue.pendingMp4Bytes)

        queue.resume()
        assertEquals(2, queue.active.value)
        settle()
        assertEquals(listOf("start a", "start a"), worker.log)
        repeat(4) { worker.frame() }
        settle()
        assertEquals(listOf("start a", "start a", "done a", "start b", "done b"), worker.log)
    }

    @Test
    fun aHaltTakenBackBeforeTheNextFrameLetsTheClipGoOnAndStillPause() = queueTest { scope ->
        val worker = FakeWorker(frames = 3)
        val queue = ClipDevelopQueue(scope, worker)
        val busy = MutableStateFlow(false)
        queue.pauseWhile(busy)
        queue.enqueue("a")
        settle()
        queue.halt()
        queue.resume()
        busy.value = true
        worker.frame()
        settle()
        assertEquals(listOf("start a"), worker.log)
        assertEquals(1, queue.progress.value.done)
        assertTrue("a later pause still pauses", queue.progress.value.paused)
        busy.value = false
        worker.frame()
        worker.frame()
        settle()
        assertEquals(listOf("start a", "done a"), worker.log)
    }

    @Test
    fun aCancelThatLandsAsTheDevelopFinishesStillDeletesTheClip() = queueTest { scope ->
        val worker = FakeWorker(frames = 1)
        val queue = ClipDevelopQueue(scope, worker)
        queue.enqueue("a")
        settle()
        queue.cancel("a") // past the clip's last checkpoint: the develop finishes anyway
        worker.frame()
        settle()
        assertEquals(listOf("start a", "done a", "cancelled a"), worker.log)
        assertEquals(0, queue.pending.value)
    }

    @Test
    fun aPausedClipWokenByAHaltTakenBackWaitsForTheCameraAgain() = queueTest { scope ->
        val worker = FakeWorker()
        val queue = ClipDevelopQueue(scope, worker)
        val busy = MutableStateFlow(true)
        queue.pauseWhile(busy)
        queue.enqueue("a")
        settle()
        queue.halt()
        queue.resume()
        worker.frame()
        settle()
        assertTrue("still recording: no frame", queue.progress.value.paused)
        assertEquals(0, queue.progress.value.done)
        busy.value = false
        settle()
        assertEquals(1, queue.progress.value.done)
    }

    @Test
    fun enqueueingWhileHaltedWaitsForResume() = queueTest { scope ->
        val worker = FakeWorker()
        val queue = ClipDevelopQueue(scope, worker)
        queue.halt()
        queue.enqueue("a")
        settle()
        assertEquals(emptyList<String>(), worker.log)
        assertEquals(1, queue.pending.value)
        assertEquals(0, queue.active.value)
        queue.resume()
        settle()
        assertEquals(listOf("start a"), worker.log)
    }
}
