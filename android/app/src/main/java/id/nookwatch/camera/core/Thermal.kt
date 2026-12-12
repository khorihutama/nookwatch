package id.nookwatch.camera.core

enum class ThermalLevel { NORMAL, THROTTLE, CUTOFF }

/** Capture profile handed to the camera capturer. */
data class Profile(val width: Int, val height: Int, val fps: Int) {
    val label: String get() = "${height}p · $fps fps"

    companion object {
        val NORMAL = Profile(1280, 720, 20)
        val THROTTLED = Profile(640, 480, 10)

        fun forLevel(level: ThermalLevel): Profile = if (level == ThermalLevel.NORMAL) NORMAL else THROTTLED
    }
}

/**
 * Turns battery temperature readings into a thermal level with hysteresis:
 *
 * - NORMAL -> THROTTLE at throttleAt, -> CUTOFF at cutoffAt.
 * - THROTTLE -> NORMAL only below throttleAt - hysteresis.
 * - CUTOFF -> THROTTLE only below throttleAt, so a stopped camera does not
 *   restart while the phone is still near the cutoff.
 *
 * Readings outside -20..90 °C are sensor glitches and are ignored.
 */
class ThermalGuard(private var config: ThermalConfig = ThermalConfig()) {
    var level: ThermalLevel = ThermalLevel.NORMAL
        private set

    fun reconfigure(c: ThermalConfig) {
        require(c.validate() == null) { "invalid thermal config" }
        config = c
    }

    fun update(tempC: Double): ThermalLevel {
        if (tempC.isNaN() || tempC < -20.0 || tempC > 90.0) return level
        level = when (level) {
            ThermalLevel.NORMAL -> when {
                tempC >= config.cutoffAtC -> ThermalLevel.CUTOFF
                tempC >= config.throttleAtC -> ThermalLevel.THROTTLE
                else -> ThermalLevel.NORMAL
            }
            ThermalLevel.THROTTLE -> when {
                tempC >= config.cutoffAtC -> ThermalLevel.CUTOFF
                tempC < config.throttleAtC - config.hysteresisC -> ThermalLevel.NORMAL
                else -> ThermalLevel.THROTTLE
            }
            ThermalLevel.CUTOFF -> when {
                tempC < config.throttleAtC - config.hysteresisC -> ThermalLevel.NORMAL
                tempC < config.throttleAtC -> ThermalLevel.THROTTLE
                else -> ThermalLevel.CUTOFF
            }
        }
        return level
    }
}
