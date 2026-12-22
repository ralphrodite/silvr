package app.silvr

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.core.net.toUri
import app.silvr.camera.RecordedClipResult
import app.silvr.camera.StorageMonitor
import app.silvr.capture.ClipDevelopQueue
import app.silvr.capture.ClipDevelopService
import app.silvr.capture.ClipDeveloper
import app.silvr.capture.ClipRecords
import app.silvr.capture.Developer
import app.silvr.capture.PhotoStore
import app.silvr.capture.Roll
import app.silvr.capture.Shot
import app.silvr.engine.NegsEngine
import app.silvr.film.FilmLibrary
import app.silvr.film.FilmStock
import app.silvr.film.LutCache
import app.silvr.film.RecipeBookStore
import app.silvr.settings.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Silvr's process: holds the [AppServices] every activity shares. */
class SilvrApp : Application() {
    val services: AppServices by lazy { AppServices(this) }
}

/**
 * What outlives an activity, one per process: the film engine and the developer, so a shot keeps
 * developing when the activity is recreated or closed right after the shutter; the clip develop
 * queue and its foreground service; the roll and the photo store; settings, recipes and films. The
 * engine stops once Silvr is off screen and nothing is left to develop ([show], [hide], [detach];
 * see [EngineKeeper]), so leaving Silvr, by BACK or HOME, still frees its memory.
 */
class AppServices(context: Context) {
    private val app = context.applicationContext

    /** When this process's services began: a clip still marked recording from before died with the app. */
    private val startedAt = System.currentTimeMillis()

    val store = PhotoStore(app)
    val roll = Roll(app)

    /** negs' film engine, its own process; started by the first develop. */
    val engine = NegsEngine(app)
    val developer = Developer(engine, store, java.io.File(app.cacheDir, "last-burst"))
    val settings = SettingsStore(app)
    val recipes = RecipeBookStore(app)

    private val baked: List<FilmStock> = FilmLibrary.load(app)
    val defaultStock: FilmStock = baked.firstOrNull { it.id == "kodak_portra_400" } ?: baked.first()

    /** The baked stocks at once; every negs film once the engine's catalog is read. */
    val stocks = MutableStateFlow(baked)

    /** The viewfinder's LUTs, baked or exported by negs. */
    val luts = LutCache(app, engine) { developer.catalog() }

    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val metadataIo = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    /** Develops RAW clips into MP4s, taking the engine one frame at a time so stills go between. */
    private val clipDeveloper = ClipDeveloper(app, engine, store) { developer.catalog() }

    /**
     * RAW clips waiting to develop (docs/plan-video-mode.md Step 2), one at a time in the
     * background; [ClipDevelopService] keeps the process going while it works.
     */
    internal val clipQueue = ClipDevelopQueue(background, ClipWorker())

    private val _clipChanged = MutableSharedFlow<String>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Emits a clip's roll id whenever its develop completes, fails, retries or is cancelled. */
    val clipChanged: SharedFlow<String> = _clipChanged.asSharedFlow()

    /** Stills and clips still to develop: the engine stays until both are done. */
    private val developing: StateFlow<Int> =
        combine(developer.pending, clipQueue.active) { stills, clips -> stills + clips }
            .stateIn(background, SharingStarted.Eagerly, developer.pending.value + clipQueue.active.value)

    private val keeper = EngineKeeper(
        background,
        developing,
        lock = engine.session,
        onShownAfterStop = ::warmUpAgain,
        work = { developer.pending.value + clipQueue.active.value },
    ) {
        Log.i(TAG, "Silvr off screen and nothing to develop: stopping the film engine")
        engine.stop()
    }

    init {
        developer.warmUp { keeper.shown }
        background.launch { runCatching { stocks.value = FilmLibrary.withNegs(baked, developer.catalog()) } }
        background.launch { settings.settings.collect { developer.exportColorSpace = it.exportColorSpace } }
        background.launch { resumeUnfinished() }
    }

    /**
     * Queues clip [id] to develop under [ClipDevelopService], which stops itself once none is left.
     * Every enqueue starts it, rather than a watch on [ClipDevelopQueue.active]: that count can go
     * 1 → 0 → 1 between two looks, after the service already stopped itself at the 0.
     */
    internal fun enqueueClip(id: String) {
        clipQueue.enqueue(id)
        if (clipQueue.active.value > 0) ClipDevelopService.start(app)
    }

    /** An activity was created and uses these services. */
    fun attach() = keeper.attach()

    /** The service's time limit ran out while Silvr was on screen: the queue halts once it leaves. */
    @Volatile private var clipServiceExpired = false

    /**
     * The clip service's time limit ran out ([ClipDevelopService.onTimeout]). Off screen the queue
     * halts until Silvr is opened again; on screen it carries on without the service, since the
     * activity keeps the process.
     */
    fun clipServiceTimedOut() {
        if (keeper.shown) clipServiceExpired = true else clipQueue.halt()
    }

    /**
     * An activity is on screen ([android.app.Activity.onStart]): keep the engine, and take up clips
     * the service's time limit halted, or whose service Android refused to start off screen.
     */
    fun show() {
        clipServiceExpired = false
        keeper.show()
        clipQueue.resume()
        if (clipQueue.active.value > 0) ClipDevelopService.start(app)
    }

    /**
     * An activity left the screen ([android.app.Activity.onStop]): the engine stops a grace period
     * later. Clips whose service timed out while on screen wait for the next [show]: off screen,
     * nothing would keep the process going for them.
     */
    fun hide() {
        keeper.hide()
        if (clipServiceExpired && !keeper.shown) clipQueue.halt()
    }

    /**
     * An activity is gone. [finishing] (BACK): the engine stops as soon as nothing is left to
     * develop, without waiting out the grace period.
     */
    fun detach(finishing: Boolean) = keeper.detach(finishing)

    /** Silvr is back on screen after the engine was stopped: ready the GPU again before the next shot. */
    private fun warmUpAgain() {
        Log.i(TAG, "back on screen after the film engine stopped: warming it up again")
        developer.warmUp { keeper.shown }
    }

    /** Deletes [shots] from app storage on the serialized IO scope, surviving screen disposal. */
    fun deleteShots(shots: List<app.silvr.capture.Shot>) {
        if (shots.isEmpty()) return
        metadataIo.launch { shots.forEach { roll.delete(it) } }
    }

    /** Runs a disk metadata update in FIFO order on a background IO worker, surviving screen disposal. */
    fun persistOnIo(block: () -> Unit) {
        metadataIo.launch { block() }
    }

    /**
     * A recording ended (the `onFinished` of [app.silvr.camera.CameraController.startVideoRecording]
     * for [shot]): fills in its clip and queues it to develop, or deletes it when nothing was
     * recorded ([result] null: the recording never started).
     */
    fun clipRecorded(shot: Shot, result: RecordedClipResult?) {
        background.launch {
            if (result == null) {
                roll.delete(shot)
            } else if (ClipRecords.finish(roll, result)) {
                enqueueClip(shot.id)
            }
        }
    }

    /**
     * Retries a failed clip off the main thread: clears its recorded error and queues it on
     * [clipQueue] again when its RAW frames are still on disk.
     */
    fun retryClip(id: String) {
        background.launch {
            val shot = roll.get(id)
            val info = shot?.read()
            if (shot != null && info?.clip != null && info.developed == null && shot.hasRawClip) {
                if (shot.update { it.copy(error = null) } != null) {
                    enqueueClip(id)
                }
            }
            _clipChanged.tryEmit(id)
        }
    }

    /**
     * Develops the shots and clips the app died before saving (the viewer otherwise shows them
     * developing for good): once per process, as these services are, before anything records.
     */
    private suspend fun resumeUnfinished() {
        roll.emptyRecordings(startedBefore = startedAt).forEach { shot ->
            Log.i(TAG, "deleting clip ${shot.id}: the app stopped before its first frame was saved")
            roll.delete(shot)
        }
        val clips = roll.unfinishedClips(startedBefore = startedAt)
        if (clips.isNotEmpty()) {
            Log.i(TAG, "developing ${clips.size} clip(s) the app stopped before saving: ${clips.joinToString { it.id }}")
            clips.forEach { enqueueClip(it.id) }
        }
        val unfinished = roll.unfinished().map { shot -> shot to (shot.read()?.developed == null) }
        if (unfinished.isEmpty()) return
        val prefs = settings.settings.first()
        developer.exportColorSpace = prefs.exportColorSpace
        Log.i(TAG, "developing ${unfinished.size} shot(s) the app stopped before saving: ${unfinished.joinToString { it.first.id }}")
        withContext(Dispatchers.Main) {
            unfinished.forEach { (shot, firstDevelop) ->
                developer.develop(shot, keepOriginal = firstDevelop && prefs.keepOriginal)
            }
        }
    }

    /** What the clip queue does with a clip, through the roll and [clipDeveloper]. */
    private inner class ClipWorker : ClipDevelopQueue.Worker {
        override suspend fun develop(id: String, checkpoint: suspend () -> Unit, onProgress: (done: Int, total: Int) -> Unit) {
            val shot = roll.get(id) ?: error("Clip $id is gone")
            // A recording the app died in is still marked recording: what reached its RAW file develops.
            shot.update { info -> info.clip?.takeIf { it.recording }?.let { info.copy(clip = it.copy(recording = false)) } ?: info }
            clipDeveloper.develop(shot, checkpoint, onProgress)
            _clipChanged.tryEmit(id)
        }

        override fun failed(id: String, error: Throwable) {
            Log.w(TAG, "clip $id didn't develop; its RAW stays for Retry", error)
            roll.get(id)?.update { it.copy(error = error.message ?: error.javaClass.simpleName) }
            _clipChanged.tryEmit(id)
        }

        override fun cancelled(id: String) {
            Log.i(TAG, "clip $id cancelled: deleting it")
            val shot = roll.get(id)
            if (shot != null) {
                val info = shot.read()
                // Its gallery entry goes too: a pending one a killed develop left, or the video a
                // develop published just as the cancel came.
                listOfNotNull(info?.clip?.reservedVideo?.let { runCatching { it.toUri() }.getOrNull() }, info?.developed)
                    .forEach(store::abandonVideo)
                roll.delete(shot)
            }
            _clipChanged.tryEmit(id)
        }

        override fun mp4Bytes(id: String): Long {
            val shot = roll.get(id) ?: return 0L
            val clip = shot.read()?.clip ?: return 0L
            if (clip.lengthMs > 0L) return clip.estimatedMp4Bytes()
            // A recording the app died in never recorded its length: count its frames on disk.
            val frameBytes = StorageMonitor.bytesPerSecond(clip.width, clip.height, clip.fps, includeAudio = false) / clip.fps.coerceAtLeast(1)
            val frames = (shot.rawClip.length() / frameBytes.coerceAtLeast(1L)).toInt()
            return clip.copy(frames = frames).estimatedMp4Bytes()
        }
    }

    private companion object {
        const val TAG = "AppServices"
    }
}

/**
 * Keeps the film engine while Silvr is on screen or a shot is still [pending], and calls [stop]
 * once neither holds. Leaving the screen any way (HOME, another app, the screen off: [hide]) stops
 * it [graceMs] later, so a share sheet or a quick switch comes back to a warm engine; closing
 * Silvr ([detach] while finishing) stops it as soon as nothing is developing. A shot still
 * developing holds the stop until it's done. While hidden it keeps watching, so work that starts
 * the engine again later (a shot left over from a crash) stops it again too.
 *
 * The stop takes [lock] (the engine's session), so it never lands in the middle of a request: the
 * editor's renders take that lock but don't count as [pending]. [onShownAfterStop] runs when Silvr
 * comes back on screen after the keeper stopped the engine, to warm it up again.
 */
internal class EngineKeeper(
    private val scope: CoroutineScope,
    private val pending: StateFlow<Int>,
    private val graceMs: Long = GRACE_MS,
    private val lock: Mutex? = null,
    private val onShownAfterStop: () -> Unit = {},
    private val wait: suspend (Long) -> Unit = { delay(it) },
    /**
     * The work left right now, read once the stop holds [lock]. [pending] may be derived on
     * another thread and lag behind its sources; this reads them directly.
     */
    private val work: () -> Int = { pending.value },
    private val stop: () -> Unit,
) {
    private var activities = 0
    private var visible = 0
    private var stopping: Job? = null
    private var stoppedEngine = false

    /** Whether Silvr is on screen (an activity is started). */
    val shown: Boolean @Synchronized get() = visible > 0

    /**
     * An activity was created. One recreated while Silvr is off screen gets a fresh grace period
     * to come back on screen.
     */
    @Synchronized
    fun attach() {
        activities++
        if (visible == 0 && stopping != null) scheduleStop(graceMs)
    }

    /** An activity is on screen: keep the engine, and warm it up again if the keeper stopped it. */
    fun show() {
        val warmAgain = synchronized(this) {
            visible++
            stopping?.cancel()
            stopping = null
            stoppedEngine.also { stoppedEngine = false }
        }
        if (warmAgain) onShownAfterStop()
    }

    /** An activity left the screen: once none is on screen, the engine stops [graceMs] later. */
    @Synchronized
    fun hide() {
        visible = (visible - 1).coerceAtLeast(0)
        if (visible == 0) scheduleStop(graceMs)
    }

    /**
     * An activity is gone. When it was [finishing] (BACK, not a configuration change) and it was
     * the last, the engine stops as soon as nothing is developing, without the grace period.
     */
    @Synchronized
    fun detach(finishing: Boolean = true) {
        activities = (activities - 1).coerceAtLeast(0)
        if (finishing && activities == 0 && visible == 0) scheduleStop(0)
    }

    /** Replaces any scheduled stop. Called holding this keeper's monitor. */
    private fun scheduleStop(afterMs: Long) {
        stopping?.cancel()
        stopping = scope.launch {
            if (afterMs > 0) wait(afterMs)
            val job = coroutineContext[Job]
            pending.collect { work ->
                if (work != 0) return@collect
                if (lock != null) lock.withLock { stopIfHidden(job) } else stopIfHidden(job)
            }
        }
    }

    private fun stopIfHidden(job: Job?) = synchronized(this) {
        // A show() that won the race cancelled this job and counted itself first; work that came
        // while the stop waited for the session (a clip's next frame) keeps the engine.
        if (visible == 0 && job?.isActive != false && work() == 0) {
            stop()
            stoppedEngine = true
        }
    }

    companion object {
        /** How long the engine outlives Silvr leaving the screen: a share sheet, a quick switch. */
        const val GRACE_MS = 60_000L
    }
}
