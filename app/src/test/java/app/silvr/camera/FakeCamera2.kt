package app.silvr.camera

import app.silvr.capture.Shot
import kotlinx.coroutines.CompletableDeferred
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

// A stand-in for Camera2 under CaptureCoordinator, for tests of single shots and RAW HDR bursts.

/** An image as the fake camera delivers it. It counts its closes, so tests catch leaked or double-closed images. */
internal class FakeImage(val timestamp: Long, val bytes: ByteArray) {
    val closes = AtomicInteger()
    fun close() {
        closes.incrementAndGet()
    }
}

/** A capture result: the exposure the fake sensor ran the frame at. */
internal data class FakeResult(val timestamp: Long, val exposureNs: Long, val iso: Int)

/** One call Camera2 makes for a frame, through CameraController's capture callback or an ImageReader listener. */
internal sealed interface CameraEvent {
    val frame: Int

    data class Shutter(override val frame: Int, val timestamp: Long, val slot: CaptureSlot) : CameraEvent
    data class Result(override val frame: Int, val slot: CaptureSlot, val result: FakeResult) : CameraEvent
    data class Raw(override val frame: Int, val image: FakeImage) : CameraEvent
    data class Jpeg(override val frame: Int, val image: FakeImage) : CameraEvent
}

/**
 * Plays the camera for [CaptureCoordinator]. For each request it makes the calls the app's
 * capture callback and ImageReader listeners make (shutter, result, RAW image, JPEG image), in
 * whatever order a test sets. Frames are written the way the app writes them, with fixed bytes
 * in place of DngCreator's output, on two writer threads like CameraController's.
 */
internal class FakeCamera2(private val root: File) : AutoCloseable {
    val io: ExecutorService = Executors.newFixedThreadPool(2)
    val pendingWrites: MutableSet<CompletableDeferred<Unit>> = ConcurrentHashMap.newKeySet()
    /** Every image handed to a coordinator, for the close counts. */
    val images = CopyOnWriteArrayList<FakeImage>()
    /** Slot indices in the order onSlotDone reported them. */
    val reported = CopyOnWriteArrayList<Int>()
    /** Runs on the writer thread before each frame is written: a test throws or blocks here. */
    @Volatile var beforeWrite: (CaptureSlot) -> Unit = {}
    /** Runs inside each onSlotDone, after the frame is recorded in [reported]. */
    @Volatile var onReport: (CaptureSlot) -> Unit = {}
    /** The RAW bytes the sensor sends for each frame. */
    @Volatile var rawBytes: (CaptureSlot) -> ByteArray = { dngBytes(it.index) }
    private var shots = 0

    fun newShot(): Shot = Shot(File(root, "shot-${shots++}").apply { mkdirs() })

    fun coordinator(slots: List<CaptureSlot>) = CaptureCoordinator<FakeImage, FakeResult>(
        totalSlots = slots.size,
        io = io,
        pendingWrites = pendingWrites,
        timestampOf = { it.timestamp },
        close = { it.close() },
        writeParts = { slot, raw, jpeg, _ ->
            beforeWrite(slot)
            if (raw != null) slot.rawPart!!.writeBytes(raw.bytes)
            if (jpeg != null) slot.jpegPart!!.writeBytes(jpeg.bytes)
        },
        onSlotDone = { slot, _ ->
            reported += slot.index
            onReport(slot)
        },
    )

    /** What Camera2 sends for [slots], frame by frame: the shutter, the result, and an image per output the request targets. */
    fun events(slots: List<CaptureSlot>): List<CameraEvent> = slots.flatMap { slot ->
        val ts = timestampOf(slot)
        buildList {
            add(CameraEvent.Shutter(slot.index, ts, slot))
            add(CameraEvent.Result(slot.index, slot, FakeResult(ts, slot.timeNs, slot.iso)))
            if (slot.rawPart != null) add(CameraEvent.Raw(slot.index, FakeImage(ts, rawBytes(slot))))
            if (slot.jpegPart != null) add(CameraEvent.Jpeg(slot.index, FakeImage(ts, jpegBytes(slot.index))))
        }
    }

    fun play(capture: CaptureCoordinator<FakeImage, FakeResult>, events: List<CameraEvent>) = events.forEach { send(capture, it) }

    fun send(capture: CaptureCoordinator<FakeImage, FakeResult>, event: CameraEvent) {
        when (event) {
            is CameraEvent.Shutter -> capture.onStarted(event.timestamp, event.slot)
            is CameraEvent.Result -> capture.onResult(event.result.timestamp, event.slot, event.result)
            is CameraEvent.Raw -> {
                images += event.image
                capture.onRawImage(event.image)
            }
            is CameraEvent.Jpeg -> {
                images += event.image
                capture.onJpegImage(event.image)
            }
        }
    }

    override fun close() {
        io.shutdownNow()
    }

    companion object {
        fun timestampOf(slot: CaptureSlot): Long = 1_000_000_000L + slot.index * 50_000_000L

        /** [events] in a random order Camera2 could deliver: each frame's shutter still comes before its result. */
        fun shuffled(events: List<CameraEvent>, seed: Long): List<CameraEvent> {
            val out = events.shuffled(Random(seed)).toMutableList()
            for (frame in events.map { it.frame }.distinct()) {
                val shutter = out.indexOfFirst { it is CameraEvent.Shutter && it.frame == frame }
                val result = out.indexOfFirst { it is CameraEvent.Result && it.frame == frame }
                if (result < shutter) out[result] = out[shutter].also { out[shutter] = out[result] }
            }
            return out
        }

        /**
         * A minimal little-endian DNG (TIFF header and one IFD entry) that passes the app's
         * completeness check, padded to [MIN_FAKE_DNG] bytes and tagged with [marker].
         */
        fun dngBytes(marker: Int): ByteArray = ByteBuffer.allocate(MIN_FAKE_DNG).order(ByteOrder.LITTLE_ENDIAN).apply {
            put('I'.code.toByte()).put('I'.code.toByte()).putShort(42).putInt(8)
            putShort(1)
            putShort(256).putShort(4).putInt(1).putInt(marker) // ImageWidth (LONG)
            putInt(0)
        }.array()

        fun jpegBytes(marker: Int): ByteArray = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), marker.toByte(), 0xFF.toByte(), 0xD9.toByte())

        private const val MIN_FAKE_DNG = 96
    }
}
