package app.silvr.camera

import app.silvr.capture.Shot
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Single shots and RAW HDR bursts through [CaptureCoordinator], with [FakeCamera2] playing Camera2. */
class CaptureCoordinatorTest {

    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var camera: FakeCamera2

    @Before
    fun setUp() {
        camera = FakeCamera2(temp.root)
    }

    @After
    fun tearDown() {
        camera.close()
    }

    @Test
    fun singleShotSavesRawAndJpegWhicheverCallbackComesFirst() {
        val orders = mapOf<String, (List<CameraEvent>) -> List<CameraEvent>>(
            "result first" to { e: List<CameraEvent> -> e },
            "images first" to { e: List<CameraEvent> -> e.sortedBy { it is CameraEvent.Shutter || it is CameraEvent.Result } },
            "result last" to { e: List<CameraEvent> -> e.sortedBy { it is CameraEvent.Result } },
            "jpeg before raw" to { e: List<CameraEvent> -> e.sortedBy { it is CameraEvent.Raw } },
        )
        for ((name, order) in orders) {
            val shot = camera.newShot()
            camera.reported.clear()
            val slot = singleShotSlot(shot, wantRaw = true, wantJpeg = true, mirror = false, timeNs = T0, iso = ISO0)
            val capture = camera.coordinator(listOf(slot))
            camera.play(capture, order(camera.events(listOf(slot))))

            assertEquals(name, true, awaitDone(capture))
            assertArrayEquals(name, FakeCamera2.dngBytes(0), shot.raw.readBytes())
            assertArrayEquals(name, FakeCamera2.jpegBytes(0), shot.cameraJpeg.readBytes())
            assertEquals(name, listOf(0), camera.reported.toList())
            assertNoParts(shot)
        }
        assertEveryImageClosedOnce()
        assertTrue(camera.pendingWrites.isEmpty())
    }

    @Test
    fun jpegOnlyShotSavesTheCameraJpegAlone() {
        val shot = camera.newShot()
        val slot = singleShotSlot(shot, wantRaw = false, wantJpeg = true, mirror = false, timeNs = T0, iso = ISO0)
        val capture = camera.coordinator(listOf(slot))
        camera.play(capture, camera.events(listOf(slot)))

        assertEquals(true, awaitDone(capture))
        assertTrue(shot.cameraJpeg.isFile)
        assertFalse(shot.raw.exists())
        assertEveryImageClosedOnce()
    }

    @Test
    fun burstSlotsFollowTheBurstPlan() {
        val shot = camera.newShot()
        val bracket = burstSlots(shot, CameraController.hdrBurstPlan(T0, ISO0), T0, ISO0, MIN_ISO, MAX_ISO, wantJpeg = true, mirror = false)
        assertEquals(listOf("raw.dng", "stack-2.dng", "stack-highlight-m2.dng"), bracket.map { it.rawTarget!!.name })
        assertEquals(listOf(0, 0, -2), bracket.map { it.ev })
        assertEquals(listOf(0, 1, 2), bracket.map { it.index })
        assertEquals(shot.cameraJpeg, bracket[0].jpegTarget)
        assertTrue("only the reference has a JPEG", bracket.drop(1).all { it.jpegPart == null && it.jpegTarget == null })
        assertTrue(bracket.all { it.rawPart == java.io.File(shot.dir, "${it.rawTarget!!.name}.part") })
        for (slot in bracket) {
            assertEquals(CameraController.bracketExposure(T0, ISO0, slot.ev, MIN_ISO, MAX_ISO), slot.timeNs to slot.iso)
        }
        assertEquals(T0 / 4, bracket[2].timeNs)

        val stack = burstSlots(shot, CameraController.hdrBurstPlan(T0, ISO0, forceNightStack = true), T0, ISO0, MIN_ISO, MAX_ISO, wantJpeg = false, mirror = true)
        assertEquals(listOf("raw.dng", "stack-2.dng", "stack-3.dng", "stack-highlight-m2.dng"), stack.map { it.rawTarget!!.name })
        assertTrue("RAW-only: no JPEG", stack.all { it.jpegPart == null })
        assertTrue(stack.all { it.mirror })
    }

    @Test
    fun burstReportsFramesInRequestOrderHoweverTheyArrive() {
        for (night in listOf(false, true)) {
            for (seed in 0L until 40L) {
                val shot = camera.newShot()
                camera.reported.clear()
                val slots = bracketSlots(shot, night)
                val capture = camera.coordinator(slots)
                camera.play(capture, FakeCamera2.shuffled(camera.events(slots), seed))

                val what = "${if (night) "stack" else "bracket"} seed $seed"
                assertEquals(what, true, awaitDone(capture))
                assertEquals(what, slots.indices.toList(), camera.reported.toList())
                for (slot in slots) {
                    assertArrayEquals(what, FakeCamera2.dngBytes(slot.index), slot.rawTarget!!.readBytes())
                }
                assertTrue(what, shot.cameraJpeg.isFile)
                assertNoParts(shot)
            }
        }
        assertEveryImageClosedOnce()
        assertTrue(camera.pendingWrites.isEmpty())
    }

    @Test
    fun burstIsDoneOnlyAfterEveryFrameHasBeenReported() {
        // Frame 0's report (Developer.burstFrame, which starts the streaming merge) is slow; the
        // others finish writing meanwhile. They must wait their turn, and the burst must not
        // count as done while frame 0's report is still running.
        val release = CountDownLatch(1)
        val inFirstReport = CountDownLatch(1)
        camera.onReport = { slot ->
            if (slot.index == 0) {
                inFirstReport.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }
        val shot = camera.newShot()
        val slots = bracketSlots(shot)
        val capture = camera.coordinator(slots)
        camera.play(capture, camera.events(slots))

        assertTrue(inFirstReport.await(5, TimeUnit.SECONDS))
        waitUntil { slots.all { it.rawTarget!!.isFile } }
        assertNull("done while frame 0 was still being reported", awaitDone(capture, timeoutMs = 300))
        assertEquals(listOf(0), camera.reported.toList())

        release.countDown()
        assertEquals(true, awaitDone(capture))
        assertEquals(listOf(0, 1, 2), camera.reported.toList())
    }

    @Test
    fun frameMissingAnImageNeverFinishesAndCloseReleasesWhatItHeld() {
        val shot = camera.newShot()
        val slot = singleShotSlot(shot, wantRaw = true, wantJpeg = true, mirror = false, timeNs = T0, iso = ISO0)
        val capture = camera.coordinator(listOf(slot))
        camera.play(capture, camera.events(listOf(slot)).filterNot { it is CameraEvent.Jpeg })

        assertNull(awaitDone(capture, timeoutMs = 300))
        capture.cancelAndClose()
        assertEquals(false, awaitDone(capture))
        assertFalse(shot.raw.exists())
        assertEveryImageClosedOnce()
        assertTrue(camera.pendingWrites.isEmpty())
    }

    @Test
    fun failedFrameFailsTheBurst() {
        val shot = camera.newShot()
        val slots = bracketSlots(shot)
        val capture = camera.coordinator(slots)
        val events = camera.events(slots)
        camera.play(capture, events.filter { it.frame == 0 })
        camera.send(capture, events.first { it.frame == 1 && it is CameraEvent.Shutter })
        capture.fail() // onCaptureFailed for frame 1
        camera.play(capture, events.filter { it.frame == 2 })

        assertEquals(false, awaitDone(capture))
        capture.cancelAndClose() // executeCaptureRequests' finally
        drainWrites()
        assertEveryImageClosedOnce()
    }

    @Test
    fun writeErrorDeletesTheFrameAndCaptureHdrCleansUpTheBurst() {
        camera.beforeWrite = { slot ->
            if (slot.index == 1) {
                slot.rawPart!!.writeBytes(byteArrayOf(1, 2, 3))
                throw IOException("disk full")
            }
        }
        val shot = camera.newShot()
        val slots = bracketSlots(shot)
        val capture = camera.coordinator(slots)
        camera.play(capture, camera.events(slots))

        assertEquals(false, awaitDone(capture))
        capture.cancelAndClose()
        drainWrites()
        assertFalse(slots[1].rawPart!!.exists())
        assertFalse(slots[1].rawTarget!!.exists())
        assertEveryImageClosedOnce()

        // What captureHdr does with a burst that didn't complete: only the shot's own files stay.
        CameraController.discardIncompleteBurstBrackets(shot.dir, slots.drop(1).map { it.rawTarget!!.name })
        assertEquals(setOf("raw.dng", "camera.jpg"), shot.dir.list()!!.toSet())
    }

    @Test
    fun truncatedRawIsDroppedAndTheJpegStillSavesTheShot() {
        camera.rawBytes = { ByteArray(10) }
        val dual = camera.newShot()
        val dualSlot = singleShotSlot(dual, wantRaw = true, wantJpeg = true, mirror = false, timeNs = T0, iso = ISO0)
        val dualCapture = camera.coordinator(listOf(dualSlot))
        camera.play(dualCapture, camera.events(listOf(dualSlot)))
        assertEquals(true, awaitDone(dualCapture))
        assertFalse(dual.raw.exists())
        assertTrue(dual.cameraJpeg.isFile)
        assertNoParts(dual)

        val rawOnly = camera.newShot()
        val rawSlot = singleShotSlot(rawOnly, wantRaw = true, wantJpeg = false, mirror = false, timeNs = T0, iso = ISO0)
        val rawCapture = camera.coordinator(listOf(rawSlot))
        camera.play(rawCapture, camera.events(listOf(rawSlot)))
        assertEquals(false, awaitDone(rawCapture))
        assertEquals(emptyList<String>(), rawOnly.dir.list()!!.toList())
        assertEveryImageClosedOnce()
    }

    @Test
    fun repeatedImageReplacesAndClosesTheEarlierOne() {
        val shot = camera.newShot()
        val slot = singleShotSlot(shot, wantRaw = true, wantJpeg = false, mirror = false, timeNs = T0, iso = ISO0)
        val capture = camera.coordinator(listOf(slot))
        val ts = FakeCamera2.timestampOf(slot)
        val first = FakeImage(ts, FakeCamera2.dngBytes(7))
        val second = FakeImage(ts, FakeCamera2.dngBytes(8))
        camera.send(capture, CameraEvent.Raw(0, first))
        camera.send(capture, CameraEvent.Raw(0, second))
        camera.play(capture, camera.events(listOf(slot)).filter { it is CameraEvent.Shutter || it is CameraEvent.Result })

        assertEquals(true, awaitDone(capture))
        assertArrayEquals(FakeCamera2.dngBytes(8), shot.raw.readBytes())
        assertEveryImageClosedOnce()
    }

    @Test
    fun imagesArrivingAfterCloseAreClosedAtOnce() {
        val shot = camera.newShot()
        val slot = singleShotSlot(shot, wantRaw = true, wantJpeg = true, mirror = false, timeNs = T0, iso = ISO0)
        val capture = camera.coordinator(listOf(slot))
        capture.cancelAndClose()
        camera.play(capture, camera.events(listOf(slot)))

        assertEquals(false, awaitDone(capture))
        assertEveryImageClosedOnce()
        assertEquals(emptyList<String>(), shot.dir.list()!!.toList())
        assertTrue(camera.pendingWrites.isEmpty())
    }

    @Test
    fun leavingTheAppWaitsForTheFrameBeingWrittenAndKeepsIt() {
        val writing = CountDownLatch(1)
        val release = CountDownLatch(1)
        camera.beforeWrite = {
            writing.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        val shot = camera.newShot()
        val slot = singleShotSlot(shot, wantRaw = true, wantJpeg = true, mirror = false, timeNs = T0, iso = ISO0)
        val capture = camera.coordinator(listOf(slot))
        camera.play(capture, camera.events(listOf(slot)))
        assertTrue(writing.await(5, TimeUnit.SECONDS))

        // CameraController.releaseHardwareLocked: cancel the capture, then wait for pendingWrites
        // before closing the readers (which would close the images under the writer).
        capture.cancelAndClose()
        assertEquals(1, camera.pendingWrites.size)
        assertTrue("images closed while still being written", camera.images.all { it.closes.get() == 0 })

        release.countDown()
        drainWrites()
        assertEveryImageClosedOnce()
        assertTrue("the photo taken just before leaving was lost", shot.raw.isFile && shot.cameraJpeg.isFile)
        assertEquals(false, awaitDone(capture))
    }

    @Test
    fun callbacksFromSeveralThreadsAtOnce() {
        for (round in 0 until 25) {
            val shot = camera.newShot()
            camera.reported.clear()
            val slots = bracketSlots(shot, night = round % 2 == 1)
            val capture = camera.coordinator(slots)
            val events = camera.events(slots)
            val streams = listOf(
                events.filter { it is CameraEvent.Shutter || it is CameraEvent.Result },
                events.filterIsInstance<CameraEvent.Raw>(),
                events.filterIsInstance<CameraEvent.Jpeg>(),
            )
            val start = CountDownLatch(1)
            streams.map { stream ->
                thread {
                    start.await()
                    camera.play(capture, stream)
                }
            }.also { start.countDown() }.forEach { it.join(5_000) }

            assertEquals("round $round", true, awaitDone(capture))
            assertEquals("round $round", slots.indices.toList(), camera.reported.toList())
        }
        assertEveryImageClosedOnce()
    }

    @Test
    fun cancelAndCloseSkipsQueuedWritesAndAwaitPendingWritesDrainsInFlight() {
        val shot = camera.newShot()
        val slots = bracketSlots(shot).take(2)
        val queued = ArrayDeque<Runnable>()
        val writesStarted = AtomicInteger(0)
        val allowFinish = CountDownLatch(1)
        val inFlightStarted = CountDownLatch(1)
        val capture = CaptureCoordinator<FakeImage, FakeResult>(
            totalSlots = slots.size,
            io = { queued += it },
            pendingWrites = camera.pendingWrites,
            timestampOf = { it.timestamp },
            close = { it.close() },
            writeParts = { slot, raw, jpeg, _ ->
                writesStarted.incrementAndGet()
                inFlightStarted.countDown()
                allowFinish.await(5, TimeUnit.SECONDS)
                if (raw != null) slot.rawPart!!.writeBytes(raw.bytes)
                if (jpeg != null) slot.jpegPart!!.writeBytes(jpeg.bytes)
            },
            onSlotDone = { slot, _ -> camera.reported += slot.index },
        )

        val raw0 = FakeImage(100L, FakeCamera2.dngBytes(0))
        val jpeg0 = FakeImage(100L, FakeCamera2.jpegBytes(0))
        val raw1 = FakeImage(200L, FakeCamera2.dngBytes(1))
        capture.onStarted(100L, slots[0])
        capture.onResult(100L, slots[0], FakeResult(100L, T0, ISO0))
        capture.onRawImage(raw0)
        capture.onJpegImage(jpeg0)
        capture.onStarted(200L, slots[1])
        capture.onResult(200L, slots[1], FakeResult(200L, T0, ISO0))
        capture.onRawImage(raw1)
        assertEquals(2, queued.size)

        // Start slot 0 in flight on a background thread; leave slot 1 queued.
        val t0 = thread { queued.removeFirst().run() }
        assertTrue(inFlightStarted.await(5, TimeUnit.SECONDS))

        capture.cancelAndClose()
        // Queued slot 1 must skip writeParts and still close its image when drained.
        queued.removeFirst().run()
        assertEquals(1, writesStarted.get())
        assertEquals(1, raw1.closes.get())
        assertFalse(slots[1].rawTarget!!.exists())

        val drained = AtomicBoolean(false)
        val waiter = thread {
            runBlocking {
                capture.awaitPendingWrites(5_000L)
                drained.set(true)
            }
        }
        Thread.sleep(50)
        assertFalse("awaitPendingWrites must wait for in-flight write", drained.get())

        allowFinish.countDown()
        t0.join(5_000)
        waiter.join(5_000)
        assertTrue(drained.get())
        assertEquals(1, raw0.closes.get())
        assertEquals(1, jpeg0.closes.get())
        assertTrue("in-flight frame kept after cancelAndClose", shot.raw.isFile && shot.cameraJpeg.isFile)
        assertTrue(camera.pendingWrites.isEmpty())
    }

    @Test
    fun awaitCapturesDoneWaitsForTheShotUnderWay() = runBlocking {
        // Nothing under way: no wait.
        assertTrue(awaitCapturesDone(MutableStateFlow(0), timeoutMs = 50L))

        // A burst still running when the time is up: the caller must not take the camera.
        assertFalse(awaitCapturesDone(MutableStateFlow(1), timeoutMs = 50L))

        // A burst that finishes in time: the wait ends as soon as the count reaches zero.
        val inFlight = MutableStateFlow(1)
        launch {
            delay(20L)
            inFlight.value = 0
        }
        assertTrue(awaitCapturesDone(inFlight, timeoutMs = 5_000L))
    }

    @Test
    fun awaitPendingWritesDoesNotThrowWhenLastWriteCompletesConcurrently() = runBlocking {
        // Kotlin's Collection.toList() checks size == 1 and calls iterator().next(), which throws
        // NoSuchElementException on a ConcurrentHashMap key set if the last element is removed in between.
        repeat(200) {
            val shot = camera.newShot()
            val slot = singleShotSlot(shot, wantRaw = true, wantJpeg = false, mirror = false, timeNs = T0, iso = ISO0)
            val capture = camera.coordinator(listOf(slot))
            camera.play(capture, camera.events(listOf(slot)))
            capture.awaitPendingWrites()
            assertEquals(true, awaitDone(capture))
        }
    }

    private fun bracketSlots(shot: Shot, night: Boolean = false) = burstSlots(
        shot, CameraController.hdrBurstPlan(T0, ISO0, forceNightStack = night), T0, ISO0, MIN_ISO, MAX_ISO,
        wantJpeg = true, mirror = false,
    )

    private fun awaitDone(capture: CaptureCoordinator<*, *>, timeoutMs: Long = 5_000L): Boolean? =
        runBlocking { withTimeoutOrNull(timeoutMs) { capture.done.await() } }

    private fun drainWrites() = runBlocking {
        withTimeout(5_000L) { ArrayList(camera.pendingWrites).forEach { it.await() } }
    }

    private fun waitUntil(condition: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000L
        while (!condition()) {
            assertTrue("timed out", System.currentTimeMillis() < until)
            Thread.sleep(5)
        }
    }

    private fun assertEveryImageClosedOnce() {
        for (image in camera.images) {
            assertEquals("image at ${image.timestamp} close count", 1, image.closes.get())
        }
    }

    private fun assertNoParts(shot: Shot) {
        assertEquals(emptyList<String>(), shot.dir.list()!!.filter { it.endsWith(".part") })
    }

    private companion object {
        const val T0 = 10_000_000L
        const val ISO0 = 400
        const val MIN_ISO = 72
        const val MAX_ISO = 6400
    }
}
