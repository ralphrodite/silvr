package app.silvr.capture

import app.silvr.camera.RecordedClipResult
import app.silvr.film.Recipe
import app.silvr.film.VideoAspect
import app.silvr.film.VideoFrameSize
import app.silvr.film.VideoGate
import app.silvr.film.VideoStocks
import app.silvr.film.WhiteBalance

/**
 * A clip's roll entry from the shutter to the develop queue (docs/plan-video-mode.md): [begin]
 * makes it before recording starts, so a recording the app dies in still has a record that
 * points at its RAW frames, and [finish] fills it in from what the recording wrote.
 */
object ClipRecords {
    /**
     * How a clip on [stockId] develops: video mode's stock (Vision3 500T when unset), printed on
     * its video paper at develop time ([VideoStocks.paperForVideo]), with Lab white balance or a
     * locked [wbKelvin].
     */
    fun recipeFor(stockId: String?, wbKelvin: Int?): Recipe {
        val film = stockId?.takeIf { it.isNotBlank() } ?: VideoStocks.DEFAULT_STOCK_ID
        return if (wbKelvin != null && wbKelvin in KELVIN_RANGE) {
            Recipe(film, whiteBalance = WhiteBalance.Custom, temperature = wbKelvin.toFloat())
        } else {
            Recipe(film)
        }
    }

    /**
     * A new clip on [roll], marked recording, for `CameraController.startVideoRecording`. Its
     * size is the Standard frame until [finish] records the real one.
     */
    fun begin(
        roll: Roll,
        recipe: Recipe,
        aspect: VideoAspect,
        gate: VideoGate,
        fps: Int,
        now: Long = System.currentTimeMillis(),
    ): Shot {
        val shot = roll.newShot(now)
        val size = VideoFrameSize.Standard
        shot.write(
            ShotInfo(
                recipe = recipe,
                takenAt = now,
                front = false,
                clip = ClipMeta(fps = fps, width = size.width, height = size.height, aspect = aspect, gate = gate, recording = true),
            ),
        )
        return shot
    }

    /**
     * Records what [result] wrote into its clip and readies it to develop. A recording with no
     * frame to develop (it never started, or failed before the first frame) is deleted whole and
     * this returns false; otherwise true, and the clip is the develop queue's to take.
     */
    fun finish(roll: Roll, result: RecordedClipResult): Boolean {
        val shot = result.shot
        if (result.framesWritten <= 0 || !shot.hasRawClip) {
            roll.delete(shot)
            return false
        }
        val updated = shot.update { info ->
            val clip = info.clip ?: return@update info
            info.copy(
                clip = clip.copy(
                    fps = result.fps,
                    width = result.width.takeIf { it > 0 } ?: clip.width,
                    height = result.height.takeIf { it > 0 } ?: clip.height,
                    frames = result.framesWritten,
                    durationMs = result.durationMs,
                    exifOrientation = result.exifOrientation.takeIf { it in 1..8 } ?: 1,
                    hasAudio = result.hasAudio && shot.audioPcm.length() > 0,
                    audioStartNs = result.audioStartNs,
                    audioRateHz = result.audioRateHz,
                    firstFrameNs = result.firstFrameTimestampNs,
                    droppedFrames = result.droppedFrames,
                    recording = false,
                ),
            )
        }
        if (updated?.clip == null) {
            roll.delete(shot)
            return false
        }
        return true
    }

    /** Kelvin values a locked video white balance may take (negs' custom white balance range). */
    private val KELVIN_RANGE = 2000..12000
}
