package app.silvr.gl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FocusAssistTest {

    @Test
    fun focusPeakingModesCycleCleanly() {
        assertEquals(FocusAssistMode.Peaking, FocusAssistMode.Off.next())
        assertEquals(FocusAssistMode.Off, FocusAssistMode.Peaking.next())
        assertFalse(FocusAssistMode.Off.showPeaking)
        assertTrue(FocusAssistMode.Peaking.showPeaking)
    }
}
