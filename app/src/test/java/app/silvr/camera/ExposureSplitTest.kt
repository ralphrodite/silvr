package app.silvr.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExposureSplitTest {

    @Test
    fun plusGoesToTheFilmOnlyForRawStillsWithoutTheFlash() {
        assertTrue(ExposureSplit.plusOnFilm(rawBound = true, videoMode = false, flashMayFire = false))
        // The camera's JPEG has no room above its own clip.
        assertFalse(ExposureSplit.plusOnFilm(rawBound = false, videoMode = false, flashMayFire = false))
        // Clips develop with their own recipe.
        assertFalse(ExposureSplit.plusOnFilm(rawBound = true, videoMode = true, flashMayFire = false))
        // The flash is metered with the compensation, and Auto can't be known before the shot.
        assertFalse(ExposureSplit.plusOnFilm(rawBound = true, videoMode = false, flashMayFire = true))
    }

    @Test
    fun minusCompensationAlwaysExposesTheSensor() {
        for (onFilm in listOf(true, false)) {
            assertEquals(-6, ExposureSplit.sensorIndex(-6, onFilm))
            assertEquals(0, ExposureSplit.filmIndex(-6, onFilm))
            assertEquals(0, ExposureSplit.sensorIndex(0, onFilm))
            assertEquals(0, ExposureSplit.filmIndex(0, onFilm))
        }
    }

    @Test
    fun plusCompensationGoesWhollyToTheFilmWhenItCan() {
        // +2 EV at the POCO's 1/6 EV step: the sensor stays at the meter.
        assertEquals(0, ExposureSplit.sensorIndex(12, plusOnFilm = true))
        assertEquals(12, ExposureSplit.filmIndex(12, plusOnFilm = true))
        // Otherwise it's hardware compensation, as before.
        assertEquals(12, ExposureSplit.sensorIndex(12, plusOnFilm = false))
        assertEquals(0, ExposureSplit.filmIndex(12, plusOnFilm = false))
    }

    @Test
    fun theTwoSharesAlwaysAddUpToTheUsersCompensation() {
        for (index in -24..24) {
            for (onFilm in listOf(true, false)) {
                assertEquals(index, ExposureSplit.sensorIndex(index, onFilm) + ExposureSplit.filmIndex(index, onFilm))
            }
        }
    }
}
