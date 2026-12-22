package app.silvr.gl

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * AAC-LC from 16-bit PCM, run synchronously on the caller's thread, for a clip's sound track
 * (48 kHz stereo, 192 kbps: docs/plan-video-mode.md). Input timestamps count the samples fed, so
 * the track's clock is the PCM's own; encoded access units go to the sink [encode] and [finish]
 * are given, and [outputFormat] (with its csd) is known once the codec reports it.
 */
class AacEncoder(
    private val sampleRate: Int = 48_000,
    private val channels: Int = 2,
    bitrate: Int = 192_000,
) : Closeable {
    /** Receives one encoded access unit (its remaining bytes), presented at `ptsUs`, with codec `flags`. */
    fun interface Sink {
        fun write(data: ByteBuffer, ptsUs: Long, flags: Int)
    }

    private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    private val info = MediaCodec.BufferInfo()
    private var framesQueued = 0L
    private var released = false

    /** The encoder's output format, with the AudioSpecificConfig the muxer needs; null until reported. */
    var outputFormat: MediaFormat? = null
        private set

    /** Whether the end of stream came out: everything fed is encoded. */
    var ended = false
        private set

    init {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, INPUT_FRAMES * channels * 2)
        }
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        } catch (e: Exception) {
            codec.release()
            released = true
            throw e
        }
    }

    /** Encodes [frames] interleaved frames of [pcm], writing what comes out to [sink]. */
    fun encode(pcm: ShortArray, frames: Int, sink: Sink) {
        var done = 0
        var stalls = 0
        while (done < frames) {
            val index = codec.dequeueInputBuffer(TIMEOUT_US)
            if (index < 0) {
                drain(sink, untilEnd = false)
                check(++stalls < MAX_STALLS) { "AAC encoder takes no input" }
                continue
            }
            stalls = 0
            val buffer = checkNotNull(codec.getInputBuffer(index)) { "AAC encoder gave no input buffer" }
            buffer.clear()
            val n = minOf(buffer.remaining() / (channels * 2), frames - done)
            buffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(pcm, done * channels, n * channels)
            codec.queueInputBuffer(index, 0, n * channels * 2, ptsUs(framesQueued), 0)
            framesQueued += n
            done += n
            drain(sink, untilEnd = false)
        }
    }

    /** Ends the stream and writes the rest to [sink]; [ended] tells whether the end came out in time. */
    fun finish(sink: Sink) {
        var stalls = 0
        while (true) {
            val index = codec.dequeueInputBuffer(TIMEOUT_US)
            if (index >= 0) {
                codec.queueInputBuffer(index, 0, 0, ptsUs(framesQueued), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                break
            }
            drain(sink, untilEnd = false)
            if (++stalls >= MAX_STALLS) return
        }
        drain(sink, untilEnd = true)
    }

    /**
     * Waits up to about 2 s for the encoder to report its [outputFormat], writing anything that
     * comes out first to [sink]; true once it is known. The codec runs in its own process, so
     * the format can arrive well after the input that produces it was queued.
     */
    fun awaitFormat(sink: Sink): Boolean {
        var waits = 0
        while (outputFormat == null && !ended) {
            if (!drainOne(sink, TIMEOUT_US) && ++waits >= MAX_STALLS) break
        }
        return outputFormat != null
    }

    private fun drain(sink: Sink, untilEnd: Boolean) {
        var waits = 0
        while (!ended) {
            if (drainOne(sink, if (untilEnd) TIMEOUT_US else 0L)) {
                waits = 0
            } else if (!untilEnd || ++waits >= MAX_STALLS) {
                return
            }
        }
    }

    /** Takes one output from the codec, waiting up to [timeoutUs]; false when none came. */
    private fun drainOne(sink: Sink, timeoutUs: Long): Boolean {
        val index = codec.dequeueOutputBuffer(info, timeoutUs)
        when {
            index == MediaCodec.INFO_TRY_AGAIN_LATER -> return false
            index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> outputFormat = codec.outputFormat
            index >= 0 -> {
                val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                val out = codec.getOutputBuffer(index)
                if (!config && info.size > 0 && out != null) {
                    out.position(info.offset)
                    out.limit(info.offset + info.size)
                    sink.write(out, info.presentationTimeUs, info.flags)
                }
                codec.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) ended = true
            }
        }
        return true
    }

    private fun ptsUs(frames: Long): Long = frames * 1_000_000L / sampleRate

    override fun close() {
        if (released) return
        released = true
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }

    companion object {
        /** PCM frames per input buffer: a few AAC frames' worth. */
        const val INPUT_FRAMES = 4096
        private const val TIMEOUT_US = 10_000L
        /** About 2 s of 10 ms waits before giving up on a stuck codec. */
        private const val MAX_STALLS = 200
    }
}
