package app.silvr.camera

import android.util.Log
import app.silvr.capture.Shot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

// A capture between the camera's callbacks and the files: which files each frame goes to, and
// pairing each frame's result with its images before writing it.

/** One request of a capture: the files its frame is written to and the exposure asked for it. */
internal class CaptureSlot(
    val index: Int,
    val rawPart: File?,
    val rawTarget: File?,
    val jpegPart: File?,
    val jpegTarget: File?,
    val mirror: Boolean,
    val timeNs: Long,
    val iso: Int,
    val ev: Int = 0,
) {
    @Volatile var sensorTimestamp: Long = 0L
    @Volatile var shutterAtMs: Long = 0L
    /** Physical sub-camera ID that produced this slot's RAW image, or null for single-camera captures. */
    @Volatile var capturedPhysicalId: String? = null
}

/**
 * Waits up to [timeoutMs] for [inFlight] (the still captures under way) to reach zero, so a shot
 * the shutter already took finishes before something else closes or rebinds the camera. False if
 * one is still running when the time is up.
 */
internal suspend fun awaitCapturesDone(inFlight: StateFlow<Int>, timeoutMs: Long): Boolean =
    withTimeoutOrNull(timeoutMs) { inFlight.first { it <= 0 } } != null

/** A single shot's slot: [Shot.raw] and/or [Shot.cameraJpeg], each written through a `.part` file. */
internal fun singleShotSlot(
    shot: Shot,
    wantRaw: Boolean,
    wantJpeg: Boolean,
    mirror: Boolean,
    timeNs: Long,
    iso: Int,
) = CaptureSlot(
    index = 0,
    rawPart = if (wantRaw) File(shot.dir, "raw.dng.part") else null,
    rawTarget = if (wantRaw) shot.raw else null,
    jpegPart = if (wantJpeg) File(shot.dir, "camera.jpg.part") else null,
    jpegTarget = if (wantJpeg) shot.cameraJpeg else null,
    mirror = mirror,
    timeNs = timeNs,
    iso = iso,
)

/**
 * A RAW HDR burst's slots, one per frame of [plan] ([CameraController.hdrBurstPlan]). The first
 * is the shot's raw.dng (and its camera.jpg when [wantJpeg]); the others are `<name>.dng` beside
 * it. Each is at its bracket's exposure from the metered [t0] and [iso0], within [minIso]..[maxIso].
 */
internal fun burstSlots(
    shot: Shot,
    plan: List<Pair<Int, String>>,
    t0: Long,
    iso0: Int,
    minIso: Int,
    maxIso: Int,
    wantJpeg: Boolean,
    mirror: Boolean,
    minExposureNs: Long = CameraController.MIN_EXPOSURE_NS,
    maxExposureNs: Long = 0L,
): List<CaptureSlot> = plan.mapIndexed { index, (ev, name) ->
    val (time, iso) = CameraController.bracketExposure(t0, iso0, ev, minIso, maxIso, minExposureNs, maxExposureNs)
    val first = index == 0
    val rawTarget = if (first) shot.raw else File(shot.dir, "$name.dng")
    val jpeg = first && wantJpeg
    CaptureSlot(
        index = index,
        rawPart = File(shot.dir, "${rawTarget.name}.part"),
        rawTarget = rawTarget,
        jpegPart = if (jpeg) File(shot.dir, "camera.jpg.part") else null,
        jpegTarget = if (jpeg) shot.cameraJpeg else null,
        mirror = mirror,
        timeNs = time,
        iso = iso,
        ev = ev,
    )
}

/**
 * One capture (a single shot or a RAW HDR burst) from the camera's callbacks to its files.
 *
 * Camera2 delivers each frame's result and its RAW and JPEG images separately, in any order. They
 * are paired by sensor timestamp. A frame that has everything its slot asked for is written on
 * [io]: [writeParts] encodes the images into the slot's `.part` files, which are then checked and
 * renamed into place. While a frame is being written it is in [pendingWrites], so releasing the
 * camera can wait for it.
 *
 * [onSlotDone] runs once per written frame, in request order, never two at once. [done]
 * completes true only after the last of those calls has returned. It completes false as soon as
 * a frame fails, or on [cancelAndClose]. Every image handed in is closed exactly once: after its
 * frame is written, when a second image with the same timestamp replaces it, or on close.
 *
 * [I] and [R] are the camera's image and result types (Camera2's Image and TotalCaptureResult in
 * the app), so tests can drive it with fakes.
 */
internal class CaptureCoordinator<I : Any, R : Any>(
    private val totalSlots: Int,
    private val io: Executor,
    private val pendingWrites: MutableSet<CompletableDeferred<Unit>>,
    private val timestampOf: (I) -> Long,
    private val close: (I) -> Unit,
    private val writeParts: (slot: CaptureSlot, raw: I?, jpeg: I?, result: R) -> Unit,
    private val onSlotDone: (CaptureSlot, R) -> Unit,
) {
    val done = CompletableDeferred<Boolean>()
    private val lock = Any()
    private var closed = false
    private val ownWrites: MutableSet<CompletableDeferred<Unit>> = ConcurrentHashMap.newKeySet()
    private val results = HashMap<Long, Pair<CaptureSlot, R>>()
    private val rawImages = HashMap<Long, I>()
    private val jpegImages = HashMap<Long, I>()
    /** Frames written but not yet reported, by slot index. */
    private val written = HashMap<Int, Pair<CaptureSlot, R>>()
    private var nextToReport = 0
    /** Whether a thread is calling [onSlotDone]; the others leave their frames to it. */
    private var reporting = false

    fun onStarted(timestamp: Long, slot: CaptureSlot) {
        slot.sensorTimestamp = timestamp
    }

    fun onRawImage(image: I) = hold(rawImages, image)

    fun onJpegImage(image: I) = hold(jpegImages, image)

    fun onResult(timestamp: Long, slot: CaptureSlot, result: R) {
        val ready = synchronized(lock) {
            if (closed) return
            results[timestamp] = slot to result
            takeIfCompleteLocked(timestamp)
        }
        ready?.let(::write)
    }

    fun fail() {
        done.complete(false)
    }

    fun cancelAndClose() {
        val dropped = ArrayList<I>()
        synchronized(lock) {
            closed = true
            results.clear()
            written.clear()
            dropped += rawImages.values
            dropped += jpegImages.values
            rawImages.clear()
            jpegImages.clear()
        }
        dropped.forEach { runCatching { close(it) } }
        done.complete(false)
    }

    suspend fun awaitPendingWrites(timeoutMs: Long = 2_000L) {
        val active = ArrayList(ownWrites)
        if (active.isEmpty()) return
        withTimeoutOrNull(timeoutMs) { active.forEach { it.await() } }
    }

    private fun hold(images: HashMap<Long, I>, image: I) {
        val timestamp = timestampOf(image)
        var replaced: I? = null
        val ready = synchronized(lock) {
            if (closed) {
                replaced = image
                null
            } else {
                replaced = images.put(timestamp, image)
                takeIfCompleteLocked(timestamp)
            }
        }
        replaced?.let { runCatching { close(it) } }
        ready?.let(::write)
    }

    private class Frame<I, R>(val slot: CaptureSlot, val raw: I?, val jpeg: I?, val result: R, val written: CompletableDeferred<Unit>)

    /** The frame at [timestamp] if its result and every image its slot asked for are in, taken out of the maps. */
    private fun takeIfCompleteLocked(timestamp: Long): Frame<I, R>? {
        val (slot, result) = results[timestamp] ?: return null
        if (slot.rawPart != null && timestamp !in rawImages) return null
        if (slot.jpegPart != null && timestamp !in jpegImages) return null
        results.remove(timestamp)
        val raw = if (slot.rawPart != null) rawImages.remove(timestamp) else null
        val jpeg = if (slot.jpegPart != null) jpegImages.remove(timestamp) else null
        val writing = CompletableDeferred<Unit>().also {
            pendingWrites += it
            ownWrites += it
        }
        return Frame(slot, raw, jpeg, result, writing)
    }

    private fun write(frame: Frame<I, R>) {
        try {
            io.execute { writeNow(frame) }
        } catch (e: RejectedExecutionException) {
            Log.w(TAG, "frame ${frame.slot.index} arrived after the camera's writers stopped", e)
            release(frame)
            done.complete(false)
        }
    }

    private fun writeNow(frame: Frame<I, R>) {
        val slot = frame.slot
        var ok = false
        try {
            if (synchronized(lock) { closed }) {
                slot.rawPart?.delete()
                slot.jpegPart?.delete()
                return
            }
            writeParts(slot, frame.raw, frame.jpeg, frame.result)
            val primary = slot.rawTarget ?: slot.jpegTarget
            if (primary != null) {
                ok = CameraController.finalizeCapturedOutputs(
                    rawPart = slot.rawPart,
                    rawTarget = primary,
                    jpegPart = slot.jpegPart,
                    jpegTarget = slot.jpegTarget,
                    mirror = slot.mirror,
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Frame write failed", e)
            slot.rawPart?.delete()
            slot.jpegPart?.delete()
        } finally {
            release(frame)
        }
        if (ok) report(slot, frame.result) else done.complete(false)
    }

    private fun release(frame: Frame<I, R>) {
        frame.raw?.let { runCatching { close(it) } }
        frame.jpeg?.let { runCatching { close(it) } }
        pendingWrites -= frame.written
        ownWrites -= frame.written
        frame.written.complete(Unit)
    }

    /** Reports frames in request order, from one thread at a time; the last report completes [done]. */
    private fun report(slot: CaptureSlot, result: R) {
        synchronized(lock) {
            if (closed) return
            written[slot.index] = slot to result
            if (reporting) return
            reporting = true
        }
        while (true) {
            var allReported = false
            val next = synchronized(lock) {
                val n = if (closed) null else written.remove(nextToReport)
                if (n == null) {
                    reporting = false
                    allReported = !closed && nextToReport >= totalSlots
                } else {
                    nextToReport++
                }
                n
            }
            if (next == null) {
                if (allReported) done.complete(true)
                return
            }
            try {
                onSlotDone(next.first, next.second)
            } catch (e: Exception) {
                Log.w(TAG, "frame ${next.first.index}'s callback failed", e)
                done.complete(false)
            }
        }
    }

    private companion object {
        const val TAG = "CaptureCoordinator"
    }
}
