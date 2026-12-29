package app.silvr.sound

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaActionSound
import android.media.SoundPool
import android.os.Build
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * Plays shutter and wind sounds: optional uncompressed WAV recordings from `assets/sounds/`
 * ([ShutterRecording]), falling back to Android's system shutter click ([MediaActionSound]) when
 * none are bundled or when the Android voice is selected. Recordings are preloaded into a
 * [SoundPool] for low-latency playback.
 *
 * Rules: silent when the ringer is on silent or vibrate, matching the system camera; in regions
 * where shutter sound is mandatory ([MediaActionSound.mustPlayShutterSound]), the system click
 * plays even when the shutter sound toggle is off.
 */
class ShutterSounds(context: Context) {
    private val appContext = context.applicationContext
    private val audio: AudioManager? = appContext.getSystemService(AudioManager::class.java)
    private val systemLock = Any()
    private val system = MediaActionSound()
    private val pool = SoundPool.Builder()
        .setMaxStreams(4)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build(),
        )
        .build()
    private val ids = ConcurrentHashMap<Pair<ShutterKind, ShutterClip>, Int>()
    private val loaded: MutableSet<Int> = ConcurrentHashMap.newKeySet()
    @Volatile private var windStream = 0
    @Volatile private var released = false

    /** Whether this device enforces a shutter sound regardless of user settings (e.g. Japan, Korea). */
    private val mustPlay: Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && MediaActionSound.mustPlayShutterSound()

    init {
        pool.setOnLoadCompleteListener { _, id, status -> if (status == 0) loaded += id }
        thread(name = "shutter-voices", isDaemon = true) {
            runCatching {
                synchronized(systemLock) {
                    if (!released) system.load(MediaActionSound.SHUTTER_CLICK)
                }
            }.onFailure { Log.w(TAG, "system shutter sound not preloaded", it) }
            runCatching { prepare() }.onFailure { Log.w(TAG, "shutter voices not prepared", it) }
        }
    }

    /**
     * Plays [clip] of [kind] (`null` for the Android voice). [soundOn] is the "Shutter sound"
     * switch and [windOn] is the "Wind on" switch.
     */
    fun play(kind: ShutterKind?, clip: ShutterClip, soundOn: Boolean, windOn: Boolean) {
        if (released) return
        val quiet = !soundOn || audio?.ringerMode != AudioManager.RINGER_MODE_NORMAL
        if (clip == ShutterClip.Wind) {
            if (quiet || !windOn || kind == null) return
            val id = ids[kind to clip]?.takeIf { it in loaded } ?: return
            windStream = pool.play(id, 1f, 1f, 0, 0, 1f)
            return
        }
        // The system click marks the release (short shutter) or the closing (split shutter).
        val systemClick = clip != ShutterClip.Open
        when {
            quiet -> if (mustPlay && systemClick) playSystemClick()
            kind == null -> if (systemClick) playSystemClick()
            else -> {
                val id = ids[kind to clip]?.takeIf { it in loaded }
                if (id != null) {
                    pool.play(id, 1f, 1f, 1, 0, 1f)
                } else if (systemClick) {
                    // No custom recording bundled or not yet loaded: fall back to the system click.
                    playSystemClick()
                }
            }
        }
    }

    private fun playSystemClick() {
        synchronized(systemLock) {
            if (!released) system.play(MediaActionSound.SHUTTER_CLICK)
        }
    }

    /** Cuts a wind sound short when the next shot starts immediately. */
    fun stopWind() {
        val stream = windStream
        if (stream != 0) {
            pool.stop(stream)
            windStream = 0
        }
    }

    fun release() {
        released = true
        pool.release()
        synchronized(systemLock) {
            system.release()
        }
    }

    /** Preloads any optional shutter recordings present under `assets/sounds/`. */
    private fun prepare() {
        val assets = appContext.assets
        val present = assets.list(ShutterRecording.ASSET_DIR)?.toSet().orEmpty()
        if (present.isEmpty()) return
        for (recording in ShutterRecording.entries) {
            if (released) return
            if ("${recording.file}.wav" !in present) continue
            assets.openFd(recording.assetPath).use { afd ->
                ids[recording.kind to recording.clip] = pool.load(afd, 1)
            }
        }
    }

    private companion object {
        const val TAG = "ShutterSounds"
    }
}
