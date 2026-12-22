package app.silvr.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class PermissionGateTest {

    @Test
    fun requestResultDecidesWhetherToAskAgainOrSendToSettings() {
        assertEquals(CameraAccess.Granted, cameraAccessAfterRequest(granted = true, canAskAgain = false))
        assertEquals(CameraAccess.Granted, cameraAccessAfterRequest(granted = true, canAskAgain = true))
        // First "Don't allow": Android still shows its dialog.
        assertEquals(CameraAccess.Declined, cameraAccessAfterRequest(granted = false, canAskAgain = true))
        // Declined twice, or "Don't ask again": requests return at once, only Settings helps.
        assertEquals(CameraAccess.Blocked, cameraAccessAfterRequest(granted = false, canAskAgain = false))
    }

    @Test
    fun resumingPicksUpTheCameraTurnedOnOrOffInSettings() {
        for (saved in CameraAccess.entries) {
            assertEquals("turned on in Settings from $saved", CameraAccess.Granted, cameraAccessOnResume(hasCamera = true, saved = saved))
        }
        // Turned off in Settings: Android restarts the app, which restores "granted".
        assertEquals(CameraAccess.NotAsked, cameraAccessOnResume(hasCamera = false, saved = CameraAccess.Granted))
        // Otherwise where it was: a blocked camera stays on "Open Settings".
        assertEquals(CameraAccess.Blocked, cameraAccessOnResume(hasCamera = false, saved = CameraAccess.Blocked))
        assertEquals(CameraAccess.Declined, cameraAccessOnResume(hasCamera = false, saved = CameraAccess.Declined))
        assertEquals(CameraAccess.NotAsked, cameraAccessOnResume(hasCamera = false, saved = CameraAccess.NotAsked))
    }
}
