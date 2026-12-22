package app.silvr.ui

import app.silvr.capture.RollFilter
import app.silvr.capture.ShotInfo
import app.silvr.film.Recipe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

class ViewerFormattingTest {

    private fun millis(year: Int, month: Int, day: Int, hour: Int, minute: Int, tz: TimeZone): Long =
        Calendar.getInstance(tz).apply {
            clear()
            set(year, month - 1, day, hour, minute, 0)
        }.timeInMillis

    @Test
    fun dayGroupKeyAndFormatDaySeparateSameCalendarDateAcrossYears() {
        val utc = TimeZone.getTimeZone("UTC")
        val now = millis(2026, 11, 26, 15, 0, utc)
        val todayMorning = millis(2026, 11, 26, 8, 30, utc)
        val yesterday = millis(2026, 11, 25, 22, 15, utc)
        val earlierThisYear = millis(2026, 5, 14, 12, 0, utc)
        val lastYearSameMonthDay = millis(2025, 11, 26, 15, 0, utc)
        val lastYearMay = millis(2025, 5, 14, 12, 0, utc)

        assertEquals("20261126", dayGroupKey(todayMorning, utc))
        assertEquals("20251126", dayGroupKey(lastYearSameMonthDay, utc))
        assertNotEquals(dayGroupKey(earlierThisYear, utc), dayGroupKey(lastYearMay, utc))

        assertEquals("Today", formatDay(todayMorning, now, Locale.US, utc))
        assertEquals("Yesterday", formatDay(yesterday, now, Locale.US, utc))
        assertEquals("14 May", formatDay(earlierThisYear, now, Locale.US, utc))
        assertEquals("26 Nov 2025", formatDay(lastYearSameMonthDay, now, Locale.US, utc))
        assertEquals("14 May 2025", formatDay(lastYearMay, now, Locale.US, utc))
    }

    @Test
    fun formatDayHandlesDaylightSavingTransitionsWithoutSkippingYesterday() {
        val ny = TimeZone.getTimeZone("America/New_York")
        // 2026-03-08 is US spring-forward (23-hour day); 00:30 on Mar 9 minus 24h is 00:30 Mar 8,
        // while 00:30 on Mar 8 is still Yesterday relative to 00:30 Mar 9.
        val afterSpringForward = millis(2026, 3, 9, 0, 30, ny)
        val springForwardDayLate = millis(2026, 3, 8, 23, 0, ny)
        val dayBeforeSpringForward = millis(2026, 3, 7, 23, 30, ny)

        assertEquals("Yesterday", formatDay(springForwardDayLate, afterSpringForward, Locale.US, ny))
        assertEquals("7 Mar", formatDay(dayBeforeSpringForward, afterSpringForward, Locale.US, ny))

        // 2026-11-01 is US fall-back (25-hour day): 00:30 on Nov 2 minus 86_400_000 ms lands on Nov 1,
        // and 23:30 on Nov 1 minus 86_400_000 ms would wrongly match Nov 1 if using raw ms subtraction.
        val afterFallBack = millis(2026, 11, 2, 0, 30, ny)
        val fallBackMorning = millis(2026, 11, 1, 0, 15, ny)
        val twoDaysAgo = millis(2026, 10, 31, 23, 45, ny)

        assertEquals("Yesterday", formatDay(fallBackMorning, afterFallBack, Locale.US, ny))
        assertEquals("31 Oct", formatDay(twoDaysAgo, afterFallBack, Locale.US, ny))
    }

    @Test
    fun viewerDateTimePairsDayWithTwentyFourHourClock() {
        val utc = TimeZone.getTimeZone("UTC")
        val now = millis(2026, 12, 1, 19, 30, utc)
        assertEquals("Today · 18:42", viewerDateTime(millis(2026, 12, 1, 18, 42, utc), now, Locale.US, utc))
        assertEquals("Yesterday · 09:05", viewerDateTime(millis(2026, 11, 30, 9, 5, utc), now, Locale.US, utc))
        assertEquals("14 May · 20:15", viewerDateTime(millis(2026, 5, 14, 20, 15, utc), now, Locale.US, utc))
    }

    @Test
    fun viewerSubtitleCombinesShortFilmPaperAndModeAndSkipsPaperForSlides() {
        assertEquals(
            "Portra 400 · Endura Premier · RAW HDR",
            viewerSubtitle("Kodak Portra 400", "Kodak Professional Endura Premier", "RAW HDR", isPositive = false),
        )
        assertEquals(
            "Ektachrome 100 · RAW",
            viewerSubtitle("Kodak Ektachrome 100", "Scanned transparency", "RAW", isPositive = true),
        )
        assertEquals(
            "HP5 Plus · JPEG",
            viewerSubtitle("Ilford HP5 Plus", null, "JPEG", isPositive = false),
        )
    }

    @Test
    fun viewerExifSummaryAndFileSizeFormatCleanly() {
        assertEquals("1/125 · ISO 100 · Main 1×", viewerExifSummary(8_000_000L, 100, "Main 1×"))
        assertEquals("– · ISO – · Front", viewerExifSummary(null, null, "Front"))
        assertEquals("", formatFileSize(0L))
        assertEquals("512 B", formatFileSize(512L))
        assertEquals("320 KB", formatFileSize(320L * 1024L))
        assertEquals("4.2 MB", formatFileSize((4.2 * 1024 * 1024).toLong()))
    }

    @Test
    fun recipeEditSummaryListsOnlyChangedControls() {
        val plain = Recipe(film = "kodak_portra_400")
        assertNull(recipeEditSummary(plain))
        val edited = plain.copy(rating = 0.7f, printWarmth = 12f, grain = 0.5f)
        assertEquals("+0.7 EV · warmth 12 · grain 50%", recipeEditSummary(edited))
    }

    @Test
    fun rollHeaderSubtitleAndTileStatesMatchDevelopingAndErrors() {
        assertEquals("1 shot", rollHeaderSubtitle(shownCount = 1, developingCount = 0))
        assertEquals("52 shots", rollHeaderSubtitle(shownCount = 52, developingCount = 0))
        assertEquals("52 shots · 2 developing", rollHeaderSubtitle(shownCount = 52, developingCount = 2))
        assertEquals("Developing 3 of 8", rollHeaderSubtitle(shownCount = 52, developingCount = 5, batchDone = 3, batchTotal = 8))
        // Clips count as the day sections count them (the Clips filter said "1 shot" on the phone).
        assertEquals("1 clip", rollHeaderSubtitle(shownCount = 1, developingCount = 0, clipCount = 1))
        assertEquals("205 shots · 2 clips", rollHeaderSubtitle(shownCount = 207, developingCount = 0, clipCount = 2))
        assertEquals("2 clips · 1 developing", rollHeaderSubtitle(shownCount = 2, developingCount = 1, clipCount = 2))

        val base = ShotInfo(recipe = Recipe(film = "kodak_portra_400"), takenAt = 1L, front = false)
        assertTrue(isEntryDeveloping(base))
        assertFalse(isEntryFailed(base))
        val failed = base.copy(error = "negs exited")
        assertFalse(isEntryDeveloping(failed))
        assertTrue(isEntryFailed(failed))
        val redeveloping = base.copy(needsDevelop = true)
        assertTrue(isEntryDeveloping(redeveloping))
    }

    @Test
    fun rollFilterLabelsStayShortAndKeepTalkBackDescriptions() {
        assertEquals("Clips", rollFilterLabel(RollFilter.Clips))
        assertEquals("Video clips", rollFilterDescription(RollFilter.Clips))
        for (filter in RollFilter.entries) {
            assertTrue("${filter.name} label too long for filter chip", rollFilterLabel(filter).length <= 5)
            assertTrue("${filter.name} needs a non-empty description", rollFilterDescription(filter).isNotBlank())
        }
    }
}
