package app.silvr.gl

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.io.File
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * HEVC from a Surface into an MP4: SDR BT.709, 1 s keyframes. Frames go in through [inputSurface]
 * (an EGL window surface swapped by the render thread); output is drained and muxed on its own
 * thread.
 *
 * The adb video test writes to a [File] with no sound. A developed clip streams into its gallery
 * entry's descriptor (`MediaMuxer(fd, …)`, so publishing needs no second copy of the MP4) with an
 * AAC track: its [audioFormat] is added first, and the muxer starts once the HEVC track joins it
 * ([MuxerGate]); [writeAudio] feeds the encoded sound.
 *
 * The frame is tagged to play rotated by [orientationDegrees], the way phones store portrait video.
 */
class VideoEncoder private constructor(
    val width: Int,
    val height: Int,
    fps: Int,
    bitrate: Int,
    orientationDegrees: Int,
    /** The MP4 file, when writing to one; null when writing to a descriptor. */
    val file: File?,
    newMuxer: () -> MediaMuxer,
    audioFormat: MediaFormat?,
    codecName: String?,
) {
    /** The adb video test's MP4 [file], no sound. */
    constructor(width: Int, height: Int, fps: Int, bitrate: Int, orientationDegrees: Int, file: File) :
        this(width, height, fps, bitrate, orientationDegrees, file, { MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4) }, null, null)

    /**
     * An MP4 written into [fd] (seekable and writable; the caller closes it after [finish]), with
     * an AAC track when [audioFormat] is given (an AAC encoder's output format, with its csd).
     * [codecName] picks the HEVC encoder [hevcRules] measured; null takes the platform's choice.
     */
    constructor(
        width: Int,
        height: Int,
        fps: Int,
        bitrate: Int,
        orientationDegrees: Int,
        fd: FileDescriptor,
        audioFormat: MediaFormat? = null,
        codecName: String? = null,
    ) : this(width, height, fps, bitrate, orientationDegrees, null, { MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4) }, audioFormat, codecName)

    private val thread = HandlerThread("SilvrVideoEncoder").apply { start() }
    private val handler = Handler(thread.looper)
    private val codec: MediaCodec
    private val muxer: MediaMuxer
    private val gate = MuxerGate(
        if (audioFormat != null) setOf(MuxerGate.Slot.Video, MuxerGate.Slot.Audio) else setOf(MuxerGate.Slot.Video),
        object : MuxerGate.Sink<MediaFormat> {
            override fun addTrack(format: MediaFormat): Int = muxer.addTrack(format)
            override fun start() = muxer.start()
            override fun write(track: Int, data: ByteBuffer, size: Int, ptsUs: Long, flags: Int) {
                val info = MediaCodec.BufferInfo().apply { set(data.position(), size, ptsUs, flags) }
                muxer.writeSampleData(track, data, info)
            }
            override fun stop() = muxer.stop()
        },
    )
    private val drained = CountDownLatch(1)
    private val framesOut = AtomicInteger()
    private val bytesOut = AtomicLong()

    /** Why the encoder stopped early, if it did. */
    @Volatile var failure: String? = null
        private set

    val inputSurface: Surface
    val codecName: String get() = codec.name

    /** Encoded frames written to the file so far. */
    val frames: Int get() = framesOut.get()

    /** Encoded bytes written to the file so far. */
    val bytes: Long get() = bytesOut.get()

    init {
        // A constructor that fails partway releases what it made: hardware encoders are few, and a
        // develop that fails here may be retried.
        var madeCodec: MediaCodec? = null
        var madeMuxer: MediaMuxer? = null
        var madeSurface: Surface? = null
        try {
            madeCodec = codecName?.let { runCatching { MediaCodec.createByCodecName(it) }.getOrNull() }
                ?: MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC)
            codec = madeCodec
            madeMuxer = newMuxer()
            muxer = madeMuxer
            madeSurface = configure(width, height, fps, bitrate, orientationDegrees, audioFormat)
            inputSurface = madeSurface
        } catch (e: Throwable) {
            runCatching { madeSurface?.release() }
            runCatching { madeCodec?.release() }
            runCatching { madeMuxer?.release() }
            thread.quitSafely()
            throw e
        }
    }

    /** Sets the codec up to encode into the muxer and starts it; returns its input surface. */
    private fun configure(width: Int, height: Int, fps: Int, bitrate: Int, orientationDegrees: Int, audioFormat: MediaFormat?): Surface {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        }
        muxer.setOrientationHint(orientationDegrees)
        if (audioFormat != null) gate.add(MuxerGate.Slot.Audio, audioFormat)
        codec.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                try {
                    gate.add(MuxerGate.Slot.Video, format)
                } catch (e: Exception) {
                    failure = e.toString()
                    drained.countDown()
                }
            }

            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                try {
                    val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (!config && info.size > 0) {
                        val buffer = codec.getOutputBuffer(index)
                        if (buffer != null) {
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            gate.write(MuxerGate.Slot.Video, buffer, info.presentationTimeUs, info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM.inv())
                            framesOut.incrementAndGet()
                            bytesOut.addAndGet(info.size.toLong())
                        }
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) drained.countDown()
                } catch (e: Exception) {
                    failure = failure ?: e.toString()
                    drained.countDown()
                } finally {
                    // Always handed back, even when the write failed: an encoder out of output
                    // buffers stops taking frames, and the GL thread's swap would block for good.
                    runCatching { codec.releaseOutputBuffer(index, false) }
                }
            }

            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                failure = e.diagnosticInfo
                drained.countDown()
            }
        }, handler)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = codec.createInputSurface()
        try {
            codec.start()
        } catch (e: Exception) {
            surface.release()
            throw e
        }
        return surface
    }

    /**
     * One encoded AAC access unit for the sound track, presented at [ptsUs] (only when this
     * encoder was made with an audio format). Safe from any thread; held until the muxer starts.
     */
    fun writeAudio(data: ByteBuffer, ptsUs: Long, flags: Int = 0) {
        gate.write(MuxerGate.Slot.Audio, data, ptsUs, flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM.inv())
    }

    /**
     * Ends the stream (after the render thread's last swap and the last [writeAudio]), waits up to
     * [timeoutMs] for the encoder to drain, and closes the file. True when the file was finished
     * cleanly.
     */
    fun finish(timeoutMs: Long = 5_000L): Boolean {
        runCatching { codec.signalEndOfInputStream() }.onFailure { failure = failure ?: it.toString() }
        val complete = drained.await(timeoutMs, TimeUnit.MILLISECONDS)
        // Stop the codec on its own thread so no callback runs while the muxer closes.
        val closed = CountDownLatch(1)
        var muxed = false
        handler.post {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { muxed = gate.stop() }.onFailure { failure = failure ?: it.toString() }
            runCatching { muxer.release() }
            closed.countDown()
        }
        val released = closed.await(timeoutMs, TimeUnit.MILLISECONDS)
        inputSurface.release()
        thread.quitSafely()
        return complete && released && muxed && failure == null
    }

    /** What the HEVC encoder accepts: size alignment and largest size, from its `VideoCapabilities`. */
    data class SizeRules(
        val codecName: String?,
        val widthAlignment: Int,
        val heightAlignment: Int,
        val supported: (Int, Int) -> Boolean,
    )

    companion object {
        /**
         * The HEVC encoder a clip encodes with and the sizes it takes. Without a readable
         * capability (none listed), even sizes and the platform's own choice.
         */
        fun hevcRules(): SizeRules = runCatching {
            val probe = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, 1920, 1080).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            }
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            val name = list.findEncoderForFormat(probe)
            val info = list.codecInfos.firstOrNull { it.isEncoder && it.name == name }
                ?: list.codecInfos.firstOrNull { it.isEncoder && MediaFormat.MIMETYPE_VIDEO_HEVC in it.supportedTypes.map(String::lowercase) }
            val video = info?.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC)?.videoCapabilities
            if (info == null || video == null) {
                SizeRules(null, 2, 2) { _, _ -> true }
            } else {
                SizeRules(info.name, video.widthAlignment, video.heightAlignment) { w, h -> video.isSizeSupported(w, h) }
            }
        }.getOrElse { SizeRules(null, 2, 2) { _, _ -> true } }
    }
}
