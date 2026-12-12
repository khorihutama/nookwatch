package id.nookwatch.camera.core

import id.nookwatch.camera.core.ThermalLevel.CUTOFF
import id.nookwatch.camera.core.ThermalLevel.NORMAL
import id.nookwatch.camera.core.ThermalLevel.THROTTLE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ThermalGuardTest {

    @Test
    fun normalThrottleCutoffAndRecoveryWithHysteresis() {
        val g = ThermalGuard()
        assertEquals(NORMAL, g.update(36.0))
        assertEquals(NORMAL, g.update(42.9))
        assertEquals(THROTTLE, g.update(43.0))
        assertEquals(THROTTLE, g.update(45.9))
        assertEquals(CUTOFF, g.update(46.0))
        // Still hot: stays stopped.
        assertEquals(CUTOFF, g.update(44.0))
        assertEquals(CUTOFF, g.update(43.0))
        // Below the throttle threshold: camera may run again, throttled.
        assertEquals(THROTTLE, g.update(42.9))
        // Hysteresis: 41.0 is not yet below 43 - 2.
        assertEquals(THROTTLE, g.update(41.5))
        assertEquals(THROTTLE, g.update(41.0))
        assertEquals(NORMAL, g.update(40.9))
        assertEquals(NORMAL, g.update(42.9))
    }

    @Test
    fun jumpStraightToCutoff() {
        val g = ThermalGuard()
        assertEquals(CUTOFF, g.update(47.5))
        assertEquals(NORMAL, g.update(35.0))
    }

    @Test
    fun throttleDoesNotFlapAroundThreshold() {
        val g = ThermalGuard()
        val seen = listOf(43.0, 42.8, 43.1, 42.5, 43.0, 41.2).map(g::update)
        assertEquals(List(6) { THROTTLE }, seen)
    }

    @Test
    fun sensorGlitchesAreIgnored() {
        val g = ThermalGuard()
        g.update(44.0)
        assertEquals(THROTTLE, g.update(Double.NaN))
        assertEquals(THROTTLE, g.update(-40.0))
        assertEquals(THROTTLE, g.update(150.0))
        assertEquals(THROTTLE, g.level)
    }

    @Test
    fun customThresholds() {
        val g = ThermalGuard(ThermalConfig(throttleAtC = 40.0, cutoffAtC = 42.0, hysteresisC = 1.0))
        assertEquals(THROTTLE, g.update(40.0))
        assertEquals(CUTOFF, g.update(42.0))
        assertEquals(THROTTLE, g.update(39.5))
        assertEquals(NORMAL, g.update(38.9))
    }

    @Test
    fun configValidation() {
        assertNull(ThermalConfig().validate())
        assertNotNull(ThermalConfig(throttleAtC = 45.0, cutoffAtC = 45.5).validate())
        assertNotNull(ThermalConfig(throttleAtC = 25.0).validate())
        assertNotNull(ThermalConfig(cutoffAtC = 61.0).validate())
        assertNotNull(ThermalConfig(throttleAtC = Double.NaN).validate())
        assertNotNull(ThermalConfig(hysteresisC = 0.0).validate())
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsInvalidReconfigure() {
        ThermalGuard().reconfigure(ThermalConfig(throttleAtC = 46.0, cutoffAtC = 43.0))
    }

    @Test
    fun profiles() {
        assertEquals(Profile(1280, 720, 20), Profile.forLevel(NORMAL))
        assertEquals(Profile(640, 480, 10), Profile.forLevel(THROTTLE))
        assertEquals("720p · 20 fps", Profile.NORMAL.label)
        assertEquals("480p · 10 fps", Profile.THROTTLED.label)
    }
}
