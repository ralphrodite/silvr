package app.silvr

import android.content.Context
import android.graphics.Bitmap
import app.silvr.camera.CameraController
import app.silvr.capture.ClipDevelopQueue
import app.silvr.capture.ClipRecords
import app.silvr.capture.Developer
import app.silvr.capture.PhotoStore
import app.silvr.capture.Roll
import app.silvr.capture.Shot
import app.silvr.engine.NegsEngine
import app.silvr.film.FilmStock
import app.silvr.film.LutCache
import app.silvr.film.RecipeBookStore
import app.silvr.film.VideoAspect
import app.silvr.film.VideoGate
import app.silvr.gl.ViewfinderRenderer
import app.silvr.settings.SettingsStore
import app.silvr.sound.ShutterSounds
import app.silvr.ui.Haptics
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext

/**
 * Everything the screens share. The camera, the viewfinder renderer and the shutter sound belong to
 * the activity; the engine, the developer, the roll and the rest come from the process's
 * [AppServices], so a develop outlives the activity that started it.
 */
class Services(context: Context) {
    private val app: AppServices = (context.applicationContext as SilvrApp).services.also { it.attach() }

    val renderer = ViewfinderRenderer(context)
    val camera = CameraController(context, renderer)
    val store: PhotoStore get() = app.store
    val roll: Roll get() = app.roll
    /** negs' film engine, its own process; started by the first develop. */
    val engine: NegsEngine get() = app.engine
    val developer: Developer get() = app.developer
    internal val clipQueue: ClipDevelopQueue get() = app.clipQueue
    val settings: SettingsStore get() = app.settings
    val recipes: RecipeBookStore get() = app.recipes
    val haptics = Haptics(context)
    val defaultStock: FilmStock get() = app.defaultStock

    /** The baked stocks at once; every negs film once the engine's catalog is read. */
    val stocks: MutableStateFlow<List<FilmStock>> get() = app.stocks

    /** The viewfinder's LUTs, baked or exported by negs. */
    val luts: LutCache get() = app.luts

    /**
     * Volume buttons fire the shutter, as in Google Camera, while the camera screen collects this;
     * on the other screens they change the volume.
     */
    val shutterKey = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Degrees the device is turned from portrait (0, 90, 180, 270); the UI is locked portrait. */
    val deviceRotation = MutableStateFlow(0)
    /**
     * How far the phone leans off level, in degrees (clockwise positive, 1° steps), from the
     * orientation it's held in; null when it's lying flat. The level indicator shows it, and each
     * shot records it for auto straighten.
     */
    val deviceTilt = MutableStateFlow<Float?>(null)

    /** Internal render scale; lowered when the phone reports thermal pressure. */
    val quality = MutableStateFlow(1f)

    /** Whether the video viewfinder's "Preview · develops after" caption has already shown this session. */
    var videoPreviewCaptionShown: Boolean = false

    /** The film camera's shutter and wind, or the system's own click (docs/plan-film-shutter.md). */
    val shutterSounds = ShutterSounds(context)

    init {
        // Clips develop between frames only while this camera isn't capturing, and a recording
        // keeps free the space the clips still to develop will need.
        app.clipQueue.pauseWhile(camera.captureActive)
        camera.pendingClipBytes = { app.clipQueue.pendingMp4Bytes }
    }

    /**
     * Records a RAW video clip on the back camera (docs/plan-video-mode.md): its roll entry first
     * ([ClipRecords.begin]), so a recording the app dies in still develops, then the recording,
     * which goes to the develop queue when it stops ([CameraController.stopVideoRecording]). On
     * [stockId] (video mode's default when null) with Lab white balance or a locked [wbKelvin].
     */
    suspend fun recordClip(
        stockId: String?,
        wbKelvin: Int?,
        aspect: VideoAspect,
        gate: VideoGate,
        fps: Int,
        recordAudio: Boolean,
        viewfinder: Bitmap? = null,
    ): Shot {
        // A stop (the shutter again, HOME) while the record is written still stops the start.
        val stopMark = camera.stopMark
        var written: Shot? = null
        try {
            withContext(Dispatchers.IO) {
                val s = ClipRecords.begin(roll, ClipRecords.recipeFor(stockId, wbKelvin), aspect, gate, fps)
                written = s
                // The roll shows this frame while the clip develops.
                if (viewfinder != null) {
                    runCatching { s.viewfinder.outputStream().use { out -> viewfinder.compress(Bitmap.CompressFormat.JPEG, 92, out) } }
                }
            }
        } catch (t: Throwable) {
            // Cancelled or failed with the record already written: nothing will record into it.
            written?.let { app.deleteShots(listOf(it)) }
            throw t
        }
        val shot = checkNotNull(written)
        // Wait until the controller leaves Idle (Starting) or abandons the start so the UI's
        // startingRecord guard never clears while videoRecording is still Idle.
        val startSettled = CompletableDeferred<Unit>()
        camera.startVideoRecording(
            shot = shot,
            fps = fps,
            aspect = aspect,
            recordAudio = recordAudio,
            stopMark = stopMark,
            onStartSettled = { startSettled.complete(Unit) },
        ) { result -> app.clipRecorded(shot, result) }
        startSettled.await()
        return shot
    }

    /** Deletes [shots] from app storage on the process scope, outliving leaving the viewer. */
    fun deleteShots(shots: List<app.silvr.capture.Shot>) = app.deleteShots(shots)

    /** Runs a disk metadata update in FIFO order off the main thread, surviving screen disposal. */
    fun persistOnIo(block: () -> Unit) = app.persistOnIo(block)

    /** The activity is on screen ([android.app.Activity.onStart]). */
    fun shown() {
        // The activity on screen pauses clip develops: one stacked on it may have taken that over.
        app.clipQueue.pauseWhile(camera.captureActive)
        app.show()
    }

    /** The activity left the screen ([android.app.Activity.onStop]): the engine stops a grace period later. */
    fun hidden() = app.hide()

    /**
     * The activity is going: release the camera and the renderer. The engine stays while shots
     * are still developing, and stops after ([AppServices.detach]); at once when [finishing]
     * (BACK), otherwise after the grace period that [hidden] started.
     */
    fun release(finishing: Boolean) {
        // The renderer's camera surface goes only once the camera has stopped drawing into it;
        // clips pause for this camera until its recording has finished writing.
        camera.release {
            renderer.release()
            app.clipQueue.stopPausingFor(camera.captureActive)
        }
        shutterSounds.release()
        app.detach(finishing)
    }
}
