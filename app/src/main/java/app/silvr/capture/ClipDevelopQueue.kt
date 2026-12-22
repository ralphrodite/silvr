package app.silvr.capture

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The background develop queue for RAW clips (docs/plan-video-mode.md Step 2): one clip at a time,
 * oldest first, on one worker coroutine in [scope].
 *
 * Between a clip's frames ([Worker.develop]'s checkpoint) the queue waits while the camera is
 * busy ([pauseWhile]: a recording or a RAW HDR burst), and stops the clip when it is cancelled
 * or the queue halted. A cancelled clip is deleted whole ([Worker.cancelled]); a failed one keeps
 * its RAW frames for Retry ([Worker.failed]); a halted one goes back to the front, unfinished, and
 * develops again from its first frame once [resume]d.
 *
 * [pending] counts every clip waiting or developing, [active] the same but 0 while halted: the
 * film engine and the foreground service stay while [active] is above 0. [pendingMp4Bytes] is what
 * their MP4s will take, for the recording's storage reserve.
 */
internal class ClipDevelopQueue(
    private val scope: CoroutineScope,
    private val worker: Worker,
) {
    /** What the queue does with a clip, by its roll id. */
    interface Worker {
        /**
         * Develops clip [id] into its MP4, running [checkpoint] between frames (it suspends while
         * paused, and throws when the clip is cancelled or the queue halted) and reporting each
         * frame to [onProgress]. Throws if the develop fails.
         */
        suspend fun develop(id: String, checkpoint: suspend () -> Unit, onProgress: (done: Int, total: Int) -> Unit)

        /** [id]'s develop failed with [error]: record why, keeping its RAW frames for Retry. */
        fun failed(id: String, error: Throwable)

        /** [id] was cancelled: delete it whole. */
        fun cancelled(id: String)

        /** The bytes [id]'s MP4 is estimated to take once developed. */
        fun mp4Bytes(id: String): Long
    }

    data class Progress(
        /** The clip developing now; null when none is. */
        val clipId: String? = null,
        /** Its frames done. */
        val done: Int = 0,
        /** Its frames in all; 0 until known. */
        val total: Int = 0,
        /** Clips waiting or developing, this one included. */
        val clips: Int = 0,
        /** Waiting between frames while the camera records or shoots a burst. */
        val paused: Boolean = false,
    ) {
        /** The clip developing now, 0..100 %. */
        val percent: Int get() = ClipFrames.percent(done, total)
    }

    private class Entry(val id: String, val mp4Bytes: Long)

    /** Thrown out of a clip's checkpoint to stop it: [cancelled], or the queue halted. */
    private class Stopped(val cancelled: Boolean) : Exception(if (cancelled) "clip develop cancelled" else "clip develop halted")

    private val lock = Any()
    private val waiting = ArrayDeque<Entry>()
    private var current: Entry? = null
    private var cancelCurrent = false
    private var halted = false
    private var loop: Job? = null

    /** Set when the clip developing now should stop at its next checkpoint (cancelled, or halted). */
    private val stopCurrent = MutableStateFlow(false)
    private val pauseSource = MutableStateFlow<StateFlow<Boolean>?>(null)

    private val _pending = MutableStateFlow(0)
    private val _active = MutableStateFlow(0)
    private val _progress = MutableStateFlow(Progress())

    /** Clips waiting or developing, halted ones included. */
    val pending: StateFlow<Int> = _pending.asStateFlow()

    /** Clips the queue is working through: [pending], but 0 while halted. */
    val active: StateFlow<Int> = _active.asStateFlow()

    /** The clip developing now and how far along it is. */
    val progress: StateFlow<Progress> = _progress.asStateFlow()

    /** Estimated bytes of the MP4s still to be written, for every clip waiting or developing. */
    @Volatile
    var pendingMp4Bytes: Long = 0L
        private set

    /** Whether the queue is halted ([halt]) until [resume]. */
    val isHalted: Boolean get() = synchronized(lock) { halted }

    /**
     * Queues clip [id] to develop after the others. False if it is already queued or developing.
     * Reads the clip's record ([Worker.mp4Bytes]), so call it off the main thread.
     */
    fun enqueue(id: String): Boolean {
        synchronized(lock) { if (isQueued(id)) return false }
        val bytes = runCatching { worker.mp4Bytes(id) }.getOrDefault(0L).coerceAtLeast(0L)
        synchronized(lock) {
            if (isQueued(id)) return false
            waiting.addLast(Entry(id, bytes))
            changed()
            startIfIdle()
        }
        return true
    }

    /**
     * Cancels clip [id]: the one developing stops after the frame under way, one waiting leaves
     * the queue; either is then deleted whole, even one whose develop finished before it reached
     * another frame (its published video goes too). False if it isn't queued.
     */
    fun cancel(id: String): Boolean {
        synchronized(lock) {
            if (current?.id == id) {
                cancelCurrent = true
                stopCurrent.value = true
                return true
            }
            val entry = waiting.firstOrNull { it.id == id } ?: return false
            waiting.remove(entry)
            changed()
        }
        scope.launch { runCatching { worker.cancelled(id) } }
        return true
    }

    /**
     * Stops between frames and keeps every clip unfinished, for the foreground service's
     * timeout: the clip under way goes back to the front and develops again after [resume].
     */
    fun halt() {
        synchronized(lock) {
            if (halted) return
            halted = true
            if (current != null) stopCurrent.value = true
            changed()
        }
    }

    /** Takes up a [halt]ed queue again (Silvr is back on screen). */
    fun resume() {
        synchronized(lock) {
            if (!halted) return
            halted = false
            // A halt the clip under way hadn't reached yet no longer stops it.
            stopCurrent.value = cancelCurrent
            changed()
            startIfIdle()
        }
    }

    /**
     * Pauses clip develops between frames while [busy] is true (the camera's capture under way).
     * One source at a time: the camera of the activity on screen.
     */
    fun pauseWhile(busy: StateFlow<Boolean>) {
        pauseSource.value = busy
    }

    /** Stops pausing for [busy] (its activity is gone); a source set since is left alone. */
    fun stopPausingFor(busy: StateFlow<Boolean>) {
        pauseSource.compareAndSet(busy, null)
    }

    private fun isQueued(id: String): Boolean = current?.id == id || waiting.any { it.id == id }

    /** Starts the worker if there is work and none is running. Called holding [lock]. */
    private fun startIfIdle() {
        if (loop != null || halted || waiting.isEmpty()) return
        loop = scope.launch { work() }
    }

    /** Publishes the counts. Called holding [lock]. */
    private fun changed() {
        val count = waiting.size + if (current != null) 1 else 0
        _pending.value = count
        // A halted queue lets the engine and the service go only once the frame under way has
        // finished: that frame still renders, and would start a stopped engine again.
        _active.value = if (halted && current == null) 0 else count
        pendingMp4Bytes = waiting.sumOf { it.mp4Bytes } + (current?.mp4Bytes ?: 0L)
        _progress.value = _progress.value.let {
            if (current == null) Progress(clips = count) else it.copy(clipId = current?.id, clips = count)
        }
    }

    private suspend fun work() {
        while (true) {
            val entry = synchronized(lock) {
                if (halted || waiting.isEmpty()) {
                    loop = null
                    return
                }
                waiting.removeFirst().also {
                    current = it
                    cancelCurrent = false
                    stopCurrent.value = false
                    _progress.value = Progress(clipId = it.id, clips = waiting.size + 1)
                    changed()
                }
            }
            var outcome: Throwable? = null
            try {
                worker.develop(entry.id, { checkpoint() }) { done, total ->
                    synchronized(lock) { _progress.value = _progress.value.copy(done = done, total = total) }
                }
            } catch (e: CancellationException) {
                if (!currentCoroutineContext().isActive) {
                    // The queue's scope is going: the clip stays unfinished on disk.
                    synchronized(lock) {
                        waiting.addFirst(entry)
                        current = null
                        loop = null
                        changed()
                    }
                    throw e
                }
                outcome = e
            } catch (e: Throwable) {
                outcome = e
            }
            // Settle the clip in one step, so a cancel arriving now either finds it back in the
            // queue or finds it gone, and the counts never hold it twice.
            val failure = outcome
            val cancelled = synchronized(lock) {
                val cancelled = cancelCurrent
                current = null
                cancelCurrent = false
                // A halted clip goes back to the front, unfinished.
                if (!cancelled && failure is Stopped) waiting.addFirst(entry)
                changed()
                cancelled
            }
            when {
                // A cancel wins over whatever else ended the develop, a finished one included.
                cancelled -> runCatching { worker.cancelled(entry.id) }
                failure == null || failure is Stopped -> Unit
                else -> runCatching { worker.failed(entry.id, failure) }
            }
        }
    }

    /** Between two frames: wait out a pause, and stop if the clip is cancelled or the queue halted. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun checkpoint() {
        stopIfAsked()
        // Checked again after each wake: a halt taken back, or the camera busy again, keeps it waiting.
        while (pauseSource.value?.value == true) {
            synchronized(lock) { _progress.value = _progress.value.copy(paused = true) }
            try {
                val busy = pauseSource.flatMapLatest { it ?: flowOf(false) }
                combine(busy, stopCurrent) { paused, stop -> !paused || stop }.first { it }
            } finally {
                synchronized(lock) { _progress.value = _progress.value.copy(paused = false) }
            }
            stopIfAsked()
        }
    }

    private fun stopIfAsked() {
        synchronized(lock) {
            if (cancelCurrent) throw Stopped(cancelled = true)
            if (halted) throw Stopped(cancelled = false)
        }
    }
}
