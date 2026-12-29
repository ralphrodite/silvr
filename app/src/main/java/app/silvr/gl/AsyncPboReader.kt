package app.silvr.gl

import android.opengl.GLES30
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure double-buffered PBO slot state machine (FIFO over 2 slots) for JVM testability and
 * non-blocking fence tracking. Slot lifecycle:
 * - [nextWritableSlot] returns a free slot index (`0` or `1`), or `-1` when both slots are
 *   still in flight (caller skips enqueue rather than stalling on an active PBO).
 * - [markEnqueued] records that [slot] now holds an active async readback with [fence].
 * - [oldestPendingSlot] returns the FIFO-oldest in-flight slot to poll with a 0-ns wait, or `-1`.
 * - [complete] / [discardAll] clear slots and return their fence handles so the GL driver deletes
 *   every `GLsync` object with zero leaks.
 */
internal class PboSlotQueue {
    private val fences = LongArray(2)
    private val pending = BooleanArray(2)
    private var head = 0
    private var tail = 0
    private var count = 0

    val pendingCount: Int get() = count

    fun nextWritableSlot(): Int = if (count < 2) tail else -1

    fun markEnqueued(slot: Int, fence: Long) {
        check(count < 2 && slot == tail && !pending[slot]) { "PBO slot $slot not writable" }
        fences[slot] = fence
        pending[slot] = true
        tail = (tail + 1) and 1
        count++
    }

    fun oldestPendingSlot(): Int = if (count > 0) head else -1

    fun fenceAt(slot: Int): Long = fences[slot]

    /** Marks the FIFO-oldest slot done and returns its fence handle for deletion. */
    fun completeOldest(): Long {
        check(count > 0) { "no pending PBO slot" }
        val slot = head
        val fence = fences[slot]
        fences[slot] = 0L
        pending[slot] = false
        head = (head + 1) and 1
        count--
        return fence
    }

    /** Clears all pending slots and invokes [onFence] for every non-zero fence handle. */
    inline fun discardAll(onFence: (Long) -> Unit) {
        while (count > 0) {
            val fence = completeOldest()
            if (fence != 0L) onFence(fence)
        }
        head = 0
        tail = 0
    }
}

/**
 * Non-blocking GLES 3.0 double-buffered `GL_PIXEL_PACK_BUFFER` readback helper for small FBOs
 * (histogram and scene tone analysis). Enqueues DMA transfers with `glReadPixels(..., 0)` +
 * `glFenceSync` and polls completion on subsequent frames with `glClientWaitSync(0)` (0 ns
 * timeout) so the 60 fps viewfinder never stalls waiting for the GPU pipeline to drain.
 *
 * Falls back cleanly to synchronous `glReadPixels` into a direct `ByteBuffer` if PBO creation or
 * `glFenceSync` ever fails on an unusual driver. Must be used on a single GL thread.
 */
internal class AsyncPboReader(val width: Int, val height: Int) {
    private val byteCount = width * height * 4
    private val outBytes = ByteArray(byteCount)
    private val queue = PboSlotQueue()
    private val pbos = IntArray(2)
    private var initialized = false
    private var fallback = false
    private var fallbackBuffer: ByteBuffer? = null

    val hasPending: Boolean get() = queue.pendingCount > 0

    private fun ensureInit() {
        if (initialized) return
        initialized = true
        while (GLES30.glGetError() != GLES30.GL_NO_ERROR) {}
        GLES30.glGenBuffers(2, pbos, 0)
        if (pbos[0] == 0 || pbos[1] == 0) {
            releaseBuffers()
            fallback = true
            return
        }
        for (i in 0 until 2) {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pbos[i])
            GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, byteCount, null, GLES30.GL_STREAM_READ)
        }
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        if (GLES30.glGetError() != GLES30.GL_NO_ERROR) {
            releaseBuffers()
            fallback = true
        }
    }

    /**
     * Polls the oldest in-flight PBO without blocking (`timeout = 0`). Returns the reused
     * RGBA8 byte array if the GPU finished writing it, or `null` if still in flight / none queued.
     */
    fun pollReady(): ByteArray? {
        if (!initialized || fallback) return null
        val slot = queue.oldestPendingSlot()
        if (slot < 0) return null
        val fence = queue.fenceAt(slot)
        val status = if (fence != 0L) {
            GLES30.glClientWaitSync(fence, 0, 0L)
        } else {
            GLES30.GL_ALREADY_SIGNALED
        }
        return when (status) {
            GLES30.GL_ALREADY_SIGNALED, GLES30.GL_CONDITION_SATISFIED -> {
                val doneFence = queue.completeOldest()
                if (doneFence != 0L) GLES30.glDeleteSync(doneFence)
                readMappedPbo(pbos[slot])
            }
            GLES30.GL_TIMEOUT_EXPIRED -> null
            else -> {
                // GL_WAIT_FAILED or unexpected driver error: drop this slot without leaking sync.
                val badFence = queue.completeOldest()
                if (badFence != 0L) GLES30.glDeleteSync(badFence)
                null
            }
        }
    }

    /**
     * Starts an async readback from the currently bound FBO (`0, 0, width, height`).
     * On the PBO path returns `null` immediately (result arrives on a subsequent [pollReady]).
     * On fallback (if PBO init failed) performs a synchronous read and returns the bytes directly.
     */
    fun enqueueFromBoundFbo(): ByteArray? {
        ensureInit()
        if (fallback) return readSyncFromBoundFbo()
        val slot = queue.nextWritableSlot()
        if (slot < 0) return null
        GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 4)
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pbos[slot])
        GLES30.glReadPixels(0, 0, width, height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, 0)
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        val fence = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
        if (fence == 0L) {
            // Driver refused fence creation: abandon PBOs cleanly and fall back to sync read.
            discardPending()
            releaseBuffers()
            fallback = true
            return readSyncFromBoundFbo()
        }
        GLES30.glFlush()
        queue.markEnqueued(slot, fence)
        return null
    }

    /** Drops any in-flight fences without freeing the PBO storage (e.g. when toggling a meter off or hiding the surface). */
    fun discardPending() {
        queue.discardAll { fence -> GLES30.glDeleteSync(fence) }
    }

    /** Deletes all sync fences and PBO buffers; call on the GL thread before destroying the EGL context. */
    fun release() {
        discardPending()
        releaseBuffers()
        initialized = false
        fallback = false
        fallbackBuffer = null
    }

    private fun readMappedPbo(pbo: Int): ByteArray? {
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pbo)
        val mapped = GLES30.glMapBufferRange(
            GLES30.GL_PIXEL_PACK_BUFFER,
            0,
            byteCount,
            GLES30.GL_MAP_READ_BIT,
        ) as? ByteBuffer
        return try {
            if (mapped != null && mapped.remaining() >= byteCount) {
                mapped.position(0)
                mapped.get(outBytes, 0, byteCount)
                outBytes
            } else {
                null
            }
        } finally {
            if (mapped != null) GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        }
    }

    private fun readSyncFromBoundFbo(): ByteArray {
        val buf = fallbackBuffer
            ?: ByteBuffer.allocateDirect(byteCount).order(ByteOrder.nativeOrder()).also { fallbackBuffer = it }
        buf.clear()
        GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 4)
        GLES30.glReadPixels(0, 0, width, height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
        buf.rewind()
        buf.get(outBytes, 0, byteCount)
        return outBytes
    }

    private fun releaseBuffers() {
        if (pbos[0] != 0 || pbos[1] != 0) {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
            GLES30.glDeleteBuffers(2, pbos, 0)
            pbos[0] = 0
            pbos[1] = 0
        }
    }
}
