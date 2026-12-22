package app.silvr.camera

import android.content.Context
import android.hardware.camera2.CaptureResult
import android.media.Image
import android.util.Log
import app.silvr.gl.FrameStats
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentSkipListMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Records binned 10-bit RAW_SENSOR frames to a `.slvraw` file ([RawClip]): bins each frame 2×2
 * and packs it to 10 bits on [WORKERS] threads, then appends it with its capture metadata
 * ([onResult]) on a dedicated writer thread. Used by both production video mode and the adb RAW
 * recording test (`docs/plan-video-test.md`, test 3). Logs under `SilvrRaw`.
 *
 * [onImage] and [onResult] are called on the camera thread; [finish] / [finishWithResult] on any
 * other.
 */
internal class RawRecorder(
    context: Context,
    val file: File,
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    cfa: Int,
    black: IntArray,
    white: Int,
    isoCeiling: Int,
    colour: RawClip.Colour,
    private val label: String,
    private val mp4BitrateBps: Int = 25_000_000,
    private val includeAudio: Boolean = false,
    /** MP4 bytes the clips still to develop will write, for the storage reserve ([StorageMonitor.reserveBytes]). */
    private val pendingMp4Bytes: () -> Long = { 0L },
    private val onProgress: ((Progress) -> Unit)? = null,
    private val onLowStorageStop: (() -> Unit)? = null,
) {
    data class Progress(
        val elapsedMs: Long,
        val framesWritten: Int,
        val bytesWritten: Long,
        val availableBytes: Long,
        val remainingSeconds: Long,
        val lowStorage: Boolean,
        val criticalStorage: Boolean,
    )

    data class Result(
        val framesWritten: Int,
        val bytesWritten: Long,
        val firstFrameTimestampNs: Long?,
        val lastFrameTimestampNs: Long?,
        val durationMs: Long,
        val width: Int,
        val height: Int,
        val droppedFrames: Int,
        val stoppedByStorageLimit: Boolean,
        val summary: String,
        val failure: String?,
    )

    private val outWidth = width / 2
    private val outHeight = height / 2
    private val rowBytes = RawBin.packedBytes(outWidth)
    val frameBytes = rowBytes * outHeight
    private val estimatedBytesPerSec = StorageMonitor.bytesPerSecond(outWidth, outHeight, fps, includeAudio)

    private val telemetry = TestTelemetry(context)
    private val workers = Executors.newFixedThreadPool(WORKERS) { Thread(it, "SilvrRawBin").apply { isDaemon = true } }
    private val pool = ArrayBlockingQueue<ByteArray>(WORKERS + WRITE_QUEUE)
    private val written = ArrayBlockingQueue<Packed>(WORKERS + WRITE_QUEUE)
    private val inFlight = AtomicInteger()
    private val channel = RandomAccessFile(file, "rw").channel
    private val writer = Thread(::writeLoop, "SilvrRawWrite").apply { isDaemon = true }
    private val logger = Executors.newSingleThreadScheduledExecutor { Thread(it, "SilvrRawLog").apply { isDaemon = true } }
    private val scratch = ThreadLocal.withInitial { Scratch(width, outWidth) }

    private val stats = FrameStats(fps) // guarded by itself
    private var frameIndex = 0 // camera thread
    private val busyDropped = AtomicInteger()
    private val writerDropped = AtomicInteger()
    private val framesWritten = AtomicInteger()
    private val metaMissing = AtomicInteger()
    /** Capture results by sensor timestamp, waiting for their frames; the writer takes them. */
    private val metaByTimestamp = ConcurrentSkipListMap<Long, RawClip.FrameMeta>()
    @Volatile private var newestResultNs = Long.MIN_VALUE
    private val bytesWritten = AtomicLong()
    @Volatile private var accepting = true
    @Volatile private var stopping = false
    @Volatile private var failure: String? = null
    private val storageLimitTriggered = AtomicBoolean(false)

    // Written exclusively by the single writer thread; read after writer.join() in finishWithResult().
    private var minWrittenIndex = Int.MAX_VALUE
    private var maxWrittenIndex = Int.MIN_VALUE
    private var firstFrameTimestampNs: Long? = null
    private var lastFrameTimestampNs: Long? = null

    private val startNs = System.nanoTime()
    private var lastLogNs = startNs
    private var logTick = 0
    private var lastBusy = 0
    private var lastWriter = 0
    private var lastWritten = 0
    private var lastMissing = 0
    private var lastBytes = 0L
    private var maxThermal = 0
    private var maxBacklog = 0
    private val batteryStartC = telemetry.batteryCelsius()

    private class Packed(val index: Int, val timestampNs: Long, val bytes: ByteArray)

    private class Scratch(width: Int, outWidth: Int) {
        val rows = Array(4) { ShortArray(width) }
        val out0 = ShortArray(outWidth)
        val out1 = ShortArray(outWidth)
    }

    init {
        require(width % 8 == 0 && height % 4 == 0) { "RAW size ${width}x$height doesn't bin 2×2 into 10-bit groups" }
        repeat(WORKERS + WRITE_QUEUE) { pool.add(ByteArray(frameBytes)) }
        channel.write(ByteBuffer.wrap(RawClip.header(RawClip.Header(outWidth, outHeight, cfa, black, white, bin = 2, fps = fps, isoCeiling = isoCeiling, colour = colour))))
        writer.start()
        logger.scheduleWithFixedDelay({ runCatching { onMonitorTick() } }, 250, 250, TimeUnit.MILLISECONDS)
        Log.i(
            TAG,
            "raw $label start: ${width}x$height RAW → ${outWidth}x$outHeight binned, ${String.format(Locale.US, "%.2f", frameBytes / 1e6)} MB a frame, " +
                "$WORKERS workers, battery ${fmt(batteryStartC)} °C, free ${fmt(freeBytes() / 1e9)} GB, file ${file.path}",
        )
    }

    private fun freeBytes(): Long = file.parentFile?.let(StorageMonitor::availableBytes) ?: 0L

    /** A capture result from the RAW request: kept by sensor timestamp until its frame is written. */
    fun onResult(result: CaptureResult) {
        if (!accepting) return
        val timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
        val neutral = result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
            ?.takeIf { it.size == 3 }?.let { r -> FloatArray(3) { r[it].toFloat() } } ?: FloatArray(3)
        val shading = result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)
        val gains = shading?.let { FloatArray(it.gainFactorCount).also { g -> it.copyGainFactors(g, 0) } } ?: FloatArray(0)
        metaByTimestamp[timestamp] = RawClip.FrameMeta(
            exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L,
            frameDurationNs = result.get(CaptureResult.SENSOR_FRAME_DURATION) ?: 0L,
            iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0,
            boost = result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 0,
            neutral = neutral,
            lsmWidth = shading?.columnCount ?: 0,
            lsmHeight = shading?.rowCount ?: 0,
            lsm = gains,
        )
        if (timestamp > newestResultNs) newestResultNs = timestamp
        // Results for frames dropped unprocessed are never taken; keep the map small.
        while (metaByTimestamp.size > 240) metaByTimestamp.pollFirstEntry()
    }

    /**
     * The capture result for the frame at [timestamp]. Results arrive in frame order, so once a
     * later one has come, a missing one isn't coming; until then wait up to 100 ms for it.
     */
    private fun metaFor(timestamp: Long): RawClip.FrameMeta? {
        val deadline = System.nanoTime() + 100_000_000L
        while (true) {
            metaByTimestamp.remove(timestamp)?.let { return it }
            if (newestResultNs >= timestamp || System.nanoTime() > deadline) return null
            Thread.sleep(2)
        }
    }

    /** A RAW frame from the camera. Always closes [image], now or once it's processed. */
    fun onImage(image: Image) {
        val timestamp = image.timestamp
        val index = frameIndex++
        synchronized(stats) { stats.onCameraFrame(timestamp) }
        if (!accepting || inFlight.get() >= WORKERS) {
            image.close()
            if (accepting) busyDropped.incrementAndGet()
            return
        }
        val buffer = pool.poll()
        if (buffer == null) {
            image.close()
            writerDropped.incrementAndGet()
            return
        }
        inFlight.incrementAndGet()
        try {
            workers.execute { process(image, buffer, index, timestamp) }
        } catch (e: Exception) {
            inFlight.decrementAndGet()
            pool.offer(buffer)
            image.close()
        }
    }

    private fun process(image: Image, buffer: ByteArray, index: Int, timestamp: Long) {
        val t0 = System.nanoTime()
        var ok = false
        try {
            binAndPack(image, buffer)
            ok = true
        } catch (e: Exception) {
            failure = failure ?: e.toString()
            Log.w(TAG, "raw test: frame $index failed", e)
        } finally {
            image.close()
        }
        synchronized(stats) { stats.onRendered(System.nanoTime() - t0) }
        if (ok) written.offer(Packed(index, timestamp, buffer)) else pool.offer(buffer)
        inFlight.decrementAndGet()
    }

    private fun binAndPack(image: Image, dst: ByteArray) {
        val plane = image.planes[0]
        check(image.width == width && image.height == height) { "frame ${image.width}x${image.height}, expected ${width}x$height" }
        val shorts = plane.buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val strideShorts = plane.rowStride / 2
        val s = scratch.get()!!
        for (i in 0 until height / 4) {
            for (k in 0 until 4) {
                shorts.position((4 * i + k) * strideShorts)
                shorts.get(s.rows[k], 0, width)
            }
            RawBin.binRows(s.rows[0], s.rows[1], s.rows[2], s.rows[3], width, s.out0, s.out1)
            RawBin.pack10(s.out0, outWidth, dst, (2 * i) * rowBytes)
            RawBin.pack10(s.out1, outWidth, dst, (2 * i + 1) * rowBytes)
        }
    }

    private fun writeLoop() {
        while (true) {
            val p = written.poll(100, TimeUnit.MILLISECONDS)
            if (p == null) {
                if (stopping && inFlight.get() == 0 && written.isEmpty()) break
                continue
            }
            try {
                val meta = metaFor(p.timestampNs)?.let { RawClip.meta(it) } ?: ByteArray(0).also { metaMissing.incrementAndGet() }
                channel.write(
                    arrayOf(
                        ByteBuffer.wrap(RawClip.frameHeader(p.timestampNs, p.index, p.bytes.size, meta.size)),
                        ByteBuffer.wrap(meta),
                        ByteBuffer.wrap(p.bytes),
                    ),
                )
                framesWritten.incrementAndGet()
                bytesWritten.addAndGet((RawClip.FRAME_HEADER_BYTES + meta.size + p.bytes.size).toLong())
                if (p.index < minWrittenIndex) {
                    minWrittenIndex = p.index
                    firstFrameTimestampNs = p.timestampNs
                }
                if (p.index > maxWrittenIndex) {
                    maxWrittenIndex = p.index
                    lastFrameTimestampNs = p.timestampNs
                }
            } catch (e: Exception) {
                failure = failure ?: e.toString()
                Log.w(TAG, "raw $label: write failed", e)
            }
            pool.offer(p.bytes)
        }
    }

    private fun onMonitorTick() {
        val now = System.nanoTime()
        val elapsedMs = ((now - startNs) / 1_000_000L).coerceAtLeast(0L)
        val avail = freeBytes()
        val pending = runCatching { pendingMp4Bytes() }.getOrDefault(0L)
        val remainingSec = StorageMonitor.remainingSeconds(
            availableBytes = avail,
            rawBytesPerSec = estimatedBytesPerSec,
            recordedMs = elapsedMs,
            videoBitrateBps = mp4BitrateBps,
            includeAudio = includeAudio,
            pendingMp4Bytes = pending,
        )
        onProgress?.invoke(
            Progress(
                elapsedMs = elapsedMs,
                framesWritten = framesWritten.get(),
                bytesWritten = bytesWritten.get(),
                availableBytes = avail,
                remainingSeconds = remainingSec,
                lowStorage = remainingSec <= StorageMonitor.LOW_REMAINING_SECONDS,
                criticalStorage = remainingSec <= StorageMonitor.CRITICAL_REMAINING_SECONDS,
            ),
        )
        if (onLowStorageStop != null &&
            StorageMonitor.shouldAutoStop(avail, elapsedMs, mp4BitrateBps, includeAudio, pending) &&
            storageLimitTriggered.compareAndSet(false, true)
        ) {
            Log.w(TAG, "raw $label: storage reserve reached (${fmt(avail / 1e9)} GB free); stopping recording")
            onLowStorageStop.invoke()
        }
        logTick++
        if (logTick % 4 == 0) logWindow(now, avail)
    }

    private fun logWindow(now: Long, availBytes: Long) {
        val w = synchronized(stats) { stats.takeWindow() }
        val seconds = ((now - lastLogNs) / 1e9).coerceAtLeast(1e-3)
        val busy = busyDropped.get()
        val behind = writerDropped.get()
        val done = framesWritten.get()
        val missing = metaMissing.get()
        val bytes = bytesWritten.get()
        val thermal = telemetry.thermalStatus()
        maxThermal = maxOf(maxThermal, thermal)
        val backlog = written.size
        maxBacklog = maxOf(maxBacklog, backlog)
        Log.i(
            TAG,
            "raw $label: t=${(now - startNs) / 1_000_000_000L}s camera ${w.camera} skipped ${w.dropped} busy ${busy - lastBusy} " +
                "writer-behind ${behind - lastWriter} written ${done - lastWritten} (no metadata ${missing - lastMissing}) | ${fmt((bytes - lastBytes) / seconds / 1e6)} MB/s | " +
                "work p50 ${fmt(w.renderP50)} p99 ${fmt(w.renderP99)} ms | backlog $backlog | thermal $thermal headroom ${telemetry.headroom()?.let { fmt(it) } ?: "?"} " +
                "battery ${fmt(telemetry.batteryCelsius())} °C | free ${fmt(availBytes / 1e9)} GB",
        )
        lastLogNs = now
        lastBusy = busy
        lastWriter = behind
        lastWritten = done
        lastMissing = missing
        lastBytes = bytes
    }

    /** Stops taking frames, waits for the workers and the writer, closes the file and returns [Result]. */
    fun finishWithResult(): Result {
        accepting = false
        workers.shutdown()
        workers.awaitTermination(10, TimeUnit.SECONDS)
        stopping = true
        writer.join(30_000)
        logger.shutdownNow()
        runCatching { channel.force(false) }
        runCatching { channel.close() }
        val t = synchronized(stats) { stats.total() }
        val seconds = ((System.nanoTime() - startNs) / 1e9).coerceAtLeast(1e-3)
        val lost = t.dropped + busyDropped.get() + writerDropped.get()
        val expected = t.camera + t.dropped
        val thermal = telemetry.thermalStatus()
        maxThermal = maxOf(maxThermal, thermal)
        val writtenCount = framesWritten.get()
        val firstTs = firstFrameTimestampNs
        val lastTs = lastFrameTimestampNs
        val durationMs = when {
            writtenCount <= 0 -> 0L
            firstTs != null && lastTs != null && lastTs > firstTs ->
                ((lastTs - firstTs) / 1_000_000L) + (1000L / fps.coerceAtLeast(1))
            else -> (writtenCount * 1000L) / fps.coerceAtLeast(1)
        }
        val summary = "raw $label summary: ${fmt(seconds)} s, camera ${t.camera} frames, skipped ${t.dropped}, busy ${busyDropped.get()}, " +
            "writer-behind ${writerDropped.get()}, written $writtenCount (without metadata ${metaMissing.get()}), lost $lost (${fmt(if (expected == 0) 0f else 100f * lost / expected)}%) | " +
            "work p50 ${fmt(t.renderP50)} p99 ${fmt(t.renderP99)} ms | max backlog $maxBacklog | ${fmt(bytesWritten.get() / seconds / 1e6)} MB/s average, " +
            "${fmt(file.length() / 1e9)} GB | thermal now $thermal, max $maxThermal | battery ${fmt(batteryStartC)} → ${fmt(telemetry.batteryCelsius())} °C" +
            (failure?.let { " | failure: $it" } ?: "")
        return Result(
            framesWritten = writtenCount,
            bytesWritten = bytesWritten.get(),
            firstFrameTimestampNs = firstTs,
            lastFrameTimestampNs = lastTs,
            durationMs = durationMs,
            width = outWidth,
            height = outHeight,
            droppedFrames = lost,
            stoppedByStorageLimit = storageLimitTriggered.get(),
            summary = summary,
            failure = failure,
        )
    }

    /** Stops taking frames, waits for the workers and the writer, closes the file and logs the summary. */
    fun finish(): String = finishWithResult().summary

    companion object {
        const val TAG = "SilvrRaw"
        /** Frames binned at once. */
        const val WORKERS = 4
        /** Binned frames that may wait for the writer. */
        const val WRITE_QUEUE = 4

        private fun fmt(v: Float): String = String.format(Locale.US, "%.1f", v)
        private fun fmt(v: Double): String = String.format(Locale.US, "%.1f", v)
    }
}
