package app.silvr.capture

import android.content.pm.ServiceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Foreground service type and notification copy for [ClipDevelopService]. */
class ClipDevelopServiceTest {
    @Test
    fun foregroundServiceTypeUsesMediaProcessingFromApi35AndDataSyncBelow() {
        assertNotEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING,
        )
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, ClipDevelopNotice.foregroundServiceType(29))
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, ClipDevelopNotice.foregroundServiceType(34))
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING, ClipDevelopNotice.foregroundServiceType(35))
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING, ClipDevelopNotice.foregroundServiceType(36))
    }

    @Test
    fun titleFormatsSingleAndMultipleClipsAcrossPercentages() {
        assertEquals("Developing clip · 0%", ClipDevelopNotice.title(clips = 1, percent = 0))
        assertEquals("Developing clip · 37%", ClipDevelopNotice.title(clips = 1, percent = 37))
        assertEquals("Developing clip · 100%", ClipDevelopNotice.title(clips = 1, percent = 100))

        assertEquals("Developing 2 clips · 0%", ClipDevelopNotice.title(clips = 2, percent = 0))
        assertEquals("Developing 2 clips · 37%", ClipDevelopNotice.title(clips = 2, percent = 37))
        assertEquals("Developing 3 clips · 100%", ClipDevelopNotice.title(clips = 3, percent = 100))

        // Defensive bounds: zero clips stays singular and percentages clamp to 0..100.
        assertEquals("Developing clip · 0%", ClipDevelopNotice.title(clips = 0, percent = -5))
        assertEquals("Developing 2 clips · 100%", ClipDevelopNotice.title(clips = 2, percent = 120))
    }

    @Test
    fun textExplainsPauseAndIsNullWhileDeveloping() {
        assertNull(ClipDevelopNotice.text(paused = false))
        val paused = ClipDevelopNotice.text(paused = true)
        assertNotNull(paused)
        assertTrue(paused!!.isNotBlank())
    }
}
