package app.silvr.capture

import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Collections
import java.util.concurrent.Executors

/**
 * A clip's frames are prepared, rendered and finished in order. Overlapping, the stages run at
 * once on different frames, but never reuse a frame's DNG or RGBA while it's still in use, and a
 * failure anywhere stops the develop.
 */
class ClipFramePipelineTest {
    private val prepareThread: ExecutorCoroutineDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val finishThread: ExecutorCoroutineDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()

    @After
    fun close() {
        prepareThread.close()
        finishThread.close()
    }

    /** Each stage's start ("p+3") and end ("p-3"), in the order they happened. */
    private class Events {
        val list: MutableList<String> = Collections.synchronizedList(ArrayList())
        val nexts: MutableMap<Int, Int?> = Collections.synchronizedMap(HashMap())
        val finished = ArrayList<Int>()

        fun at(event: String): Int = list.indexOf(event).also { assertTrue("$event never happened in $list", it >= 0) }
        fun has(event: String): Boolean = event in list
    }

    private fun pipeline(
        events: Events,
        count: Int,
        overlap: Boolean,
        failPrepare: Int = -1,
        failRender: Int = -1,
        failFinish: Int = -1,
    ) = ClipFramePipeline(
        count = count,
        overlap = overlap,
        prepare = { j ->
            events.list += "p+$j"
            Thread.sleep(2)
            if (j == failPrepare) error("prepare $j failed")
            events.list += "p-$j"
            j
        },
        render = { i, current, next ->
            assertEquals(i, current)
            events.nexts[i] = next
            events.list += "r+$i"
            Thread.sleep(10)
            if (i == failRender) error("render $i failed")
            events.list += "r-$i"
            "rgba $i"
        },
        finish = { i, current, rendered ->
            assertEquals(i, current)
            assertEquals("rgba $i", rendered)
            events.list += "f+$i"
            Thread.sleep(6)
            if (i == failFinish) error("finish $i failed")
            events.list += "f-$i"
        },
    )

    private fun run(events: Events, pipeline: ClipFramePipeline<Int, String>, stopAt: Int = -1): Int = runBlocking {
        var next = 0
        pipeline.run(prepareThread, finishThread, proceed = { next++ != stopAt }) { events.finished += it }
    }

    @Test
    fun withoutOverlapEachFrameIsDoneBeforeTheNextStarts() {
        val events = Events()
        assertEquals(3, run(events, pipeline(events, count = 3, overlap = false)))
        assertEquals(
            (0 until 3).flatMap { listOf("p+$it", "p-$it", "r+$it", "r-$it", "f+$it", "f-$it") },
            events.list.toList(),
        )
        assertEquals(listOf(0, 1, 2), events.finished)
        assertTrue("no prefetch without overlap", events.nexts.values.all { it == null })
    }

    @Test
    fun overlappingKeepsEachStageInOrderAndItsFilesUntilDone() {
        val events = Events()
        val count = 8
        assertEquals(count, run(events, pipeline(events, count, overlap = true)))
        assertEquals((0 until count).toList(), events.finished)
        for (i in 0 until count) {
            // One at a time, in order, in every stage.
            for (stage in listOf("p", "r", "f")) {
                if (i > 0) assertTrue("$stage$i before $stage${i - 1} ended", events.at("$stage+$i") > events.at("$stage-${i - 1}"))
            }
            // A frame finishes only once rendered; the render gets the frame after it, prepared.
            assertTrue(events.at("f+$i") > events.at("r-$i"))
            assertTrue(events.at("r+$i") > events.at("p-$i"))
            assertEquals(if (i < count - 1) i + 1 else null, events.nexts[i])
            if (i < count - 1) assertTrue(events.at("r+$i") > events.at("p-${i + 1}"))
            // A DNG is reused only after its render, an RGBA only after its finish.
            val dngOwner = i - ClipFramePipeline.DNG_SLOTS
            if (dngOwner >= 0) assertTrue("p$i reused frame $dngOwner's DNG", events.at("p+$i") > events.at("r-$dngOwner"))
            val rgbaOwner = i - ClipFramePipeline.RGBA_SLOTS
            if (rgbaOwner >= 0) assertTrue("r$i reused frame $rgbaOwner's RGBA", events.at("r+$i") > events.at("f-$rgbaOwner"))
        }
        // And the stages did run at once: a frame finished while the next rendered.
        assertTrue(
            "no finish overlapped a render: ${events.list}",
            (0 until count - 1).any { events.at("f+$it") < events.at("r-${it + 1}") && events.at("f-$it") > events.at("r+${it + 1}") },
        )
    }

    @Test
    fun anEarlyStopFinishesWhatRenderedAndNothingMore() {
        val events = Events()
        assertEquals(3, run(events, pipeline(events, count = 8, overlap = true), stopAt = 3))
        assertEquals(listOf(0, 1, 2), events.finished)
        assertFalse(events.has("r+3"))
        assertTrue(events.has("f-2"))
    }

    @Test
    fun aFailedRenderStopsAfterTheFinishUnderWay() {
        val events = Events()
        val error = runCatching { run(events, pipeline(events, count = 6, overlap = true, failRender = 2)) }.exceptionOrNull()
        assertEquals("render 2 failed", error?.message)
        assertTrue("frame 1's finish was cut short", events.has("f-1"))
        assertFalse(events.has("f+2"))
        assertFalse(events.has("r+3"))
    }

    @Test
    fun aFailedFinishFailsTheRun() {
        val events = Events()
        val error = runCatching { run(events, pipeline(events, count = 6, overlap = true, failFinish = 1)) }.exceptionOrNull()
        assertEquals("finish 1 failed", error?.message)
        assertFalse(events.has("f+2"))
        assertFalse(events.finished.contains(1))
    }

    @Test
    fun aFailedPrepareFailsTheRunBeforeItsRender() {
        val events = Events()
        val error = runCatching { run(events, pipeline(events, count = 6, overlap = true, failPrepare = 3)) }.exceptionOrNull()
        assertEquals("prepare 3 failed", error?.message)
        assertFalse(events.has("r+3"))
    }

    @Test
    fun aCancelBetweenFramesStopsTheRun() {
        val events = Events()
        val pipeline = pipeline(events, count = 6, overlap = true)
        var frame = 0
        val error = runCatching {
            runBlocking {
                pipeline.run(prepareThread, finishThread, proceed = { if (frame++ == 2) error("cancelled") else true }) { events.finished += it }
            }
        }.exceptionOrNull()
        assertEquals("cancelled", error?.message)
        assertFalse(events.has("r+2"))
        assertNull(events.nexts[2])
    }

    @Test
    fun noFramesFinishNothing() {
        val events = Events()
        assertEquals(0, run(events, pipeline(events, count = 0, overlap = true)))
        assertTrue(events.list.isEmpty())
    }

    @Test
    fun aRunThatThrowsWithoutMessageStillReportsIt() {
        val events = Events()
        val pipeline = ClipFramePipeline<Int, String>(
            count = 2,
            overlap = true,
            prepare = { it },
            render = { _, _, _ -> throw IllegalStateException() },
            finish = { _, _, _ -> fail("nothing rendered") },
        )
        val error = runCatching { run(events, pipeline) }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
    }
}
