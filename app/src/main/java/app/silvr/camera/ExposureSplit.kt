package app.silvr.camera

/**
 * How the user's exposure compensation is shared between the sensor and the film
 * (docs/plan-film-exposure.md, section 1).
 *
 * Minus compensation always exposes the sensor: real underexposure, a thin negative, and more
 * highlight room. Plus compensation goes to the film's rating when the shot develops from RAW
 * without the flash, so the sensor keeps the highlights a negative would hold: negative film
 * looks best a stop or two over and rolls its highlights off, where a sensor given more light
 * clips them. Counted in the camera's compensation steps (CONTROL_AE_COMPENSATION_STEP).
 */
internal object ExposureSplit {
    /**
     * Whether plus compensation goes to the film: the shot develops from a RAW ([rawBound]),
     * outside video mode (clips develop with their own recipe), and no flash may fire (the flash
     * is metered with the compensation, and Auto can't be known before the shot).
     */
    fun plusOnFilm(rawBound: Boolean, videoMode: Boolean, flashMayFire: Boolean): Boolean =
        rawBound && !videoMode && !flashMayFire

    /** The compensation the sensor gets from the user's [evIndex]. */
    fun sensorIndex(evIndex: Int, plusOnFilm: Boolean): Int =
        if (plusOnFilm && evIndex > 0) 0 else evIndex

    /** The compensation the film gets: whatever the sensor doesn't. */
    fun filmIndex(evIndex: Int, plusOnFilm: Boolean): Int = evIndex - sensorIndex(evIndex, plusOnFilm)
}
