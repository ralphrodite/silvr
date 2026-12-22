package app.silvr.gl

import java.nio.ByteBuffer

/**
 * Starts an MP4 muxer only once every track it expects is added, holding samples written before
 * then and writing them, in order, at the start. `MediaMuxer` refuses samples before `start()`
 * and refuses tracks after it, while a video encoder only reports its format once its first frame
 * is encoded: so a clip's AAC track, primed first, waits here for the HEVC track.
 *
 * [F] is the track format (`MediaFormat` on the phone); the [Sink] does the muxing. Every call is
 * synchronized, so the video encoder's thread and the develop's audio feed can both write.
 */
internal class MuxerGate<F>(expected: Set<Slot>, private val sink: Sink<F>, private val maxPendingBytes: Long = MAX_PENDING_BYTES) {
    enum class Slot { Video, Audio }

    interface Sink<F> {
        fun addTrack(format: F): Int
        fun start()
        /** Writes [size] bytes of [data] from its position, presented at [ptsUs]. */
        fun write(track: Int, data: ByteBuffer, size: Int, ptsUs: Long, flags: Int)
        fun stop()
    }

    private class Pending(val slot: Slot, val bytes: ByteBuffer, val ptsUs: Long, val flags: Int)

    private val expected = expected.toMutableSet()
    private val tracks = HashMap<Slot, Int>()
    private val pending = ArrayList<Pending>()
    private var pendingBytes = 0L
    private var stopped = false

    /** Whether the muxer has started (every expected track added). */
    @get:Synchronized
    var started = false
        private set

    init {
        require(expected.isNotEmpty()) { "a muxer needs at least one track" }
    }

    /** Adds [slot]'s track; the muxer starts once every expected slot has one. A second add is ignored. */
    @Synchronized
    fun add(slot: Slot, format: F) {
        check(!started || slot in tracks) { "$slot added after the muxer started" }
        if (slot in tracks || stopped) return
        require(slot in expected) { "$slot isn't a track this muxer expects" }
        tracks[slot] = sink.addTrack(format)
        startIfReady()
    }

    /**
     * Gives up on [slot] before its track was added (its encoder failed): the muxer starts
     * without it once the rest are in. Too late once started.
     */
    @Synchronized
    fun drop(slot: Slot) {
        if (started || stopped || slot in tracks) return
        expected -= slot
        pending.removeAll { it.slot == slot }
        pendingBytes = pending.sumOf { it.bytes.remaining().toLong() }
        if (expected.isNotEmpty()) startIfReady()
    }

    /**
     * Writes [data] (its remaining bytes) to [slot]'s track, or holds a copy until the muxer
     * starts. Throws once held samples pass [maxPendingBytes]: a track that never arrives would
     * otherwise hold the whole clip in memory.
     */
    @Synchronized
    fun write(slot: Slot, data: ByteBuffer, ptsUs: Long, flags: Int) {
        if (stopped || slot !in expected) return
        val size = data.remaining()
        if (started) {
            sink.write(tracks.getValue(slot), data, size, ptsUs, flags)
            return
        }
        check(pendingBytes + size <= maxPendingBytes) { "held ${pendingBytes + size} bytes waiting for ${expected - tracks.keys}" }
        val copy = ByteBuffer.allocate(size)
        copy.put(data.duplicate())
        copy.flip()
        pending += Pending(slot, copy, ptsUs, flags)
        pendingBytes += size
    }

    /** Stops the muxer if it started; true when it did (the file is a playable MP4). */
    @Synchronized
    fun stop(): Boolean {
        if (stopped) return started
        stopped = true
        pending.clear()
        if (started) sink.stop()
        return started
    }

    private fun startIfReady() {
        if (started || !tracks.keys.containsAll(expected)) return
        sink.start()
        started = true
        for (p in pending) sink.write(tracks.getValue(p.slot), p.bytes, p.bytes.remaining(), p.ptsUs, p.flags)
        pending.clear()
        pendingBytes = 0L
    }

    companion object {
        /** Held samples allowed before the muxer starts: far more than an AAC encoder's priming. */
        const val MAX_PENDING_BYTES = 32L * 1024 * 1024
    }
}
