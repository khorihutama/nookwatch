package id.nookwatch.camera.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenPolicyTest {
    @Test
    fun setupAndSettingsRequireSecureWindow() {
        assertTrue(UnitScreen.SETUP.requiresSecureWindow())
        assertTrue(UnitScreen.SETTINGS.requiresSecureWindow())
        assertFalse(UnitScreen.CAMERA.requiresSecureWindow())
    }
}
