package app.silvr.engine

import app.silvr.engine.NegsEngine.Companion.DataUnpackAction
import app.silvr.engine.NegsEngine.Companion.expectedDataStamp
import app.silvr.engine.NegsEngine.Companion.resolveDataUnpackAction
import org.junit.Assert.assertEquals
import org.junit.Test

class NegsDataUnpackTest {

    @Test
    fun fullBuildReusesWhenStampAndFilesMatch() {
        assertEquals(
            DataUnpackAction.ReuseInstalled,
            resolveDataUnpackAction(
                bundledStamp = "abc123",
                hasBundledAssets = true,
                installedStamp = "abc123",
                hasUnpackedFiles = true,
            ),
        )
    }

    @Test
    fun fullBuildUnpacksWhenStampChangedOrDirEmpty() {
        assertEquals(
            DataUnpackAction.Unpack,
            resolveDataUnpackAction(
                bundledStamp = "new-stamp",
                hasBundledAssets = true,
                installedStamp = "old-stamp",
                hasUnpackedFiles = true,
            ),
        )
        assertEquals(
            DataUnpackAction.Unpack,
            resolveDataUnpackAction(
                bundledStamp = "abc123",
                hasBundledAssets = true,
                installedStamp = "abc123",
                hasUnpackedFiles = false,
            ),
        )
    }

    @Test
    fun slimDevBuildReusesAlreadyUnpackedDeviceData() {
        assertEquals(
            DataUnpackAction.ReuseInstalled,
            resolveDataUnpackAction(
                bundledStamp = null,
                hasBundledAssets = false,
                installedStamp = "prev-release-stamp",
                hasUnpackedFiles = true,
            ),
        )
    }

    @Test
    fun slimDevBuildFailsCleanlyOnFreshDeviceWithNoData() {
        assertEquals(
            DataUnpackAction.MissingInSlimBuild,
            resolveDataUnpackAction(
                bundledStamp = null,
                hasBundledAssets = false,
                installedStamp = null,
                hasUnpackedFiles = false,
            ),
        )
        assertEquals(
            DataUnpackAction.MissingInSlimBuild,
            resolveDataUnpackAction(
                bundledStamp = null,
                hasBundledAssets = false,
                installedStamp = "stale-marker",
                hasUnpackedFiles = false,
            ),
        )
    }

    @Test
    fun bundleWithoutDataStampUnpacksOnceAndReusesFallbackStampOnLaterStarts() {
        val fallback = "1:1733110000000"
        assertEquals(fallback, expectedDataStamp(bundledStamp = null, fallbackStamp = fallback))
        assertEquals(fallback, expectedDataStamp(bundledStamp = "", fallbackStamp = fallback))
        assertEquals("abc123", expectedDataStamp(bundledStamp = "abc123", fallbackStamp = fallback))

        // First start: nothing unpacked yet.
        assertEquals(
            DataUnpackAction.Unpack,
            resolveDataUnpackAction(
                bundledStamp = null,
                hasBundledAssets = true,
                installedStamp = null,
                hasUnpackedFiles = false,
                fallbackStamp = fallback,
            ),
        )
        // Later start of the same install: .unpacked carries the fallback stamp, so reuse.
        assertEquals(
            DataUnpackAction.ReuseInstalled,
            resolveDataUnpackAction(
                bundledStamp = null,
                hasBundledAssets = true,
                installedStamp = fallback,
                hasUnpackedFiles = true,
                fallbackStamp = fallback,
            ),
        )
        // Blank data.stamp behaves like a missing stamp.
        assertEquals(
            DataUnpackAction.ReuseInstalled,
            resolveDataUnpackAction(
                bundledStamp = "",
                hasBundledAssets = true,
                installedStamp = fallback,
                hasUnpackedFiles = true,
                fallbackStamp = fallback,
            ),
        )
        // After an app update, the fallback stamp changes and triggers one fresh copy.
        assertEquals(
            DataUnpackAction.Unpack,
            resolveDataUnpackAction(
                bundledStamp = null,
                hasBundledAssets = true,
                installedStamp = fallback,
                hasUnpackedFiles = true,
                fallbackStamp = "2:1733120000000",
            ),
        )
    }
}
