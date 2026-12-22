package app.silvr.gl

import android.opengl.GLES30

/**
 * GPU time of a span of GL commands, from GL_EXT_disjoint_timer_query. Results arrive a frame or
 * two later ([poll]); a span is skipped rather than waited on when every query is still in flight.
 * Must be created and used on a thread with a current GL context.
 */
internal class GpuTimer private constructor() {
    private val ids = IntArray(RING)
    private val pending = BooleanArray(RING)
    private var next = 0
    private var open = false
    private val result = IntArray(1)

    /** Spans not timed because every query was still in flight. */
    var skipped = 0
        private set

    init {
        GLES30.glGenQueries(RING, ids, 0)
    }

    fun begin() {
        if (pending[next]) {
            skipped++
            return
        }
        GLES30.glBeginQuery(TIME_ELAPSED_EXT, ids[next])
        open = true
    }

    fun end() {
        if (!open) return
        GLES30.glEndQuery(TIME_ELAPSED_EXT)
        open = false
        pending[next] = true
        next = (next + 1) % RING
    }

    /** Hands each finished span's nanoseconds to [onResult]; drops them all if the GPU timer was disjoint. */
    fun poll(onResult: (Long) -> Unit) {
        GLES30.glGetIntegerv(GPU_DISJOINT_EXT, result, 0)
        val disjoint = result[0] != 0
        for (i in 0 until RING) {
            if (!pending[i]) continue
            GLES30.glGetQueryObjectuiv(ids[i], GLES30.GL_QUERY_RESULT_AVAILABLE, result, 0)
            if (result[0] == 0) continue
            GLES30.glGetQueryObjectuiv(ids[i], GLES30.GL_QUERY_RESULT, result, 0)
            pending[i] = false
            if (!disjoint) onResult(result[0].toLong() and 0xFFFFFFFFL)
        }
    }

    fun release() {
        GLES30.glDeleteQueries(RING, ids, 0)
    }

    companion object {
        private const val RING = 6
        private const val TIME_ELAPSED_EXT = 0x88BF
        private const val GPU_DISJOINT_EXT = 0x8FBB

        /** A timer, or null when the driver doesn't list GL_EXT_disjoint_timer_query. */
        fun createIfSupported(): GpuTimer? {
            val extensions = GLES30.glGetString(GLES30.GL_EXTENSIONS).orEmpty()
            return if ("GL_EXT_disjoint_timer_query" in extensions) GpuTimer() else null
        }
    }
}
