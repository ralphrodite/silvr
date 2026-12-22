package app.silvr.capture

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlin.coroutines.CoroutineContext

/**
 * The order a clip's frames develop in ([ClipDeveloper], docs/plan-faster-clip-develop.md):
 * each frame is prepared (read and written as a DNG), rendered by negs, then finished (drawn into
 * the encoder). With [overlap], the three run at once on different frames, so the CPU and GPU no
 * longer take turns: frames are prepared [PREPARED_AHEAD] ahead of the one rendering (the next
 * one goes to negs with the render, for it to decode while the GPU works), and a frame is finished
 * while the next one renders. Without it, each frame is prepared, rendered and finished before the
 * next starts, as before.
 *
 * Each stage keeps its frames in order. A prepared frame's files may be reused by the frame
 * [DNG_SLOTS] after it, a rendered frame's by the frame [RGBA_SLOTS] after it: the runner
 * guarantees neither is still in use by then. A failure in any stage fails the run, after the
 * finish under way (if any) is done.
 */
internal class ClipFramePipeline<P : Any, R : Any>(
    private val count: Int,
    private val overlap: Boolean,
    private val prepare: suspend (index: Int) -> P,
    /** Renders frame [index]; [next] is the frame after it, already prepared, when overlapping. */
    private val render: suspend (index: Int, current: P, next: P?) -> R,
    private val finish: suspend (index: Int, current: P, rendered: R) -> Unit,
) {
    /**
     * Runs frames 0 until [count]: [prepare] on [prepareOn] (which must run one at a time),
     * [render] on the caller's context, [finish] on [finishOn]. Before each render, [proceed]
     * suspends while paused, throws when cancelled, and returns false to stop early (the frames
     * already rendered still finish). [onFinished] hears each frame finished, in order, on the
     * caller's context. Returns how many frames finished.
     */
    suspend fun run(
        prepareOn: CoroutineContext,
        finishOn: CoroutineContext,
        proceed: suspend () -> Boolean,
        onFinished: (index: Int) -> Unit,
    ): Int = coroutineScope {
        val ahead = ArrayDeque<Deferred<P>>()
        var scheduled = 0
        var finishing: Deferred<Unit>? = null
        var finishingIndex = -1
        var finished = 0
        suspend fun awaitFinishing() {
            val running = finishing ?: return
            running.await()
            finishing = null
            finished++
            onFinished(finishingIndex)
        }
        try {
            for (i in 0 until count) {
                if (!proceed()) break
                // Frame i, the next (the render's prefetch) and the one after: preparing frame
                // i + 2 reuses frame i - 1's DNG only now, after its render returned.
                val limit = minOf(count, i + if (overlap) PREPARED_AHEAD + 1 else 1)
                while (scheduled < limit) {
                    val j = scheduled++
                    ahead.addLast(async(prepareOn) { prepare(j) })
                }
                val current = ahead.removeFirst().await()
                val next = if (overlap) ahead.firstOrNull()?.await() else null
                val rendered = render(i, current, next)
                // Frame i - 1 is drawn before frame i, and done before frame i + 1's render
                // reuses its RGBA.
                awaitFinishing()
                finishingIndex = i
                finishing = async(finishOn) { finish(i, current, rendered) }
                if (!overlap) awaitFinishing()
            }
            awaitFinishing()
        } finally {
            // Frames prepared past an early stop.
            ahead.forEach { it.cancel() }
        }
        finished
    }

    companion object {
        /** Frames prepared beyond the one rendering: the next (negs' prefetch) and one more. */
        const val PREPARED_AHEAD = 2

        /** Prepared frames in use at once, each with its own DNG: the one rendering and those ahead. */
        const val DNG_SLOTS = PREPARED_AHEAD + 1

        /** Rendered frames in use at once, each with its own RGBA: one finishing while the next renders. */
        const val RGBA_SLOTS = 2
    }
}
