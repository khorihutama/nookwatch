package id.nookwatch.camera.core

/** The camera's registration. Stored encrypted; the token is never logged. */
data class CameraSession(
    val server: String,
    val token: String,
    val deviceId: String,
    val roomId: String,
    val roomName: String,
    val deviceName: String,
    val localHost: Boolean = false,
) {
    override fun toString(): String =
        "CameraSession(server=$server, deviceId=$deviceId, roomId=$roomId, roomName=$roomName, localHost=$localHost, token=<redacted>)"
}

/**
 * Local network settings. The BYO-TURN fields stay on this phone: they are
 * stored encrypted and handed only to the local PeerConnection.
 */
data class NetworkSettings(
    val customTurn: Boolean = false,
    val turnUrls: String = "",
    val turnUsername: String = "",
    val turnCredential: String = "",
) {
    val isCustomised: Boolean get() = customTurn || turnUrls.isNotEmpty() || turnUsername.isNotEmpty() || turnCredential.isNotEmpty()

    override fun toString(): String =
        "NetworkSettings(customTurn=$customTurn, turnUrls=$turnUrls, turnUsername=${if (turnUsername.isEmpty()) "" else "<set>"}, turnCredential=${if (turnCredential.isEmpty()) "" else "<redacted>"})"
}

enum class ThermalError {
    NOT_A_NUMBER,
    OUT_OF_RANGE,
    CUTOFF_TOO_CLOSE,
    BAD_HYSTERESIS,
}

/** Thermal thresholds in °C. Defaults are conservative until the D7 phone tests. */
data class ThermalConfig(
    val throttleAtC: Double = 43.0,
    val cutoffAtC: Double = 46.0,
    /** A throttled camera returns to normal only below throttleAt - hysteresis. */
    val hysteresisC: Double = 2.0,
) {
    fun validate(): ThermalError? = when {
        throttleAtC.isNaN() || cutoffAtC.isNaN() -> ThermalError.NOT_A_NUMBER
        throttleAtC < 30.0 || cutoffAtC > 60.0 -> ThermalError.OUT_OF_RANGE
        cutoffAtC - throttleAtC < 1.0 -> ThermalError.CUTOFF_TOO_CLOSE
        hysteresisC <= 0.0 || hysteresisC > 10.0 -> ThermalError.BAD_HYSTERESIS
        else -> null
    }
}

/** The ICE servers for one PeerConnection, built on the phone. */
object IcePlan {
    /**
     * Same rule as the PWA (web/src/lib/ice.ts): without Custom TURN the
     * server's list is used as is. With Custom TURN, the user's servers are
     * used and only the server's STUN entries are kept.
     */
    fun build(server: List<IceServerSpec>, net: NetworkSettings): List<IceServerSpec> {
        if (!net.customTurn) return server
        val urls = splitList(net.turnUrls).filter { checkIceUri(it) == Check.Ok }
        val turn = urls.filter(::isTurnUri)
        val stun = urls.filterNot(::isTurnUri)
        val own = buildList {
            if (stun.isNotEmpty()) add(IceServerSpec(stun))
            if (turn.isNotEmpty()) add(IceServerSpec(turn, net.turnUsername.trim(), net.turnCredential))
        }
        val serverStun = server.filter { s -> s.urls.none(::isTurnUri) }.map { IceServerSpec(it.urls) }
        return serverStun + own
    }
}

/** Display helpers for the pairing dialog. */
object PairingFormat {
    /** "482913" -> "482 913". */
    fun code(code: String): String = if (code.length == 6) code.substring(0, 3) + " " + code.substring(3) else code

    /** Whole seconds left, never negative. */
    fun secondsLeft(expiresAtMs: Long, nowMs: Long): Int = ((expiresAtMs - nowMs + 999) / 1000).coerceAtLeast(0).toInt()

    /** "01:45". */
    fun clock(seconds: Int): String = "%02d:%02d".format(seconds / 60, seconds % 60)
}

/** Removes secrets from text before it reaches Logcat or a UI error line. */
object Redact {
    private val TOKEN = Regex("nw1\\.[A-Za-z0-9_]+\\.[A-Za-z0-9_-]+")
    private val BEARER = Regex("(?i)bearer\\s+\\S+")
    private val QR_SECRET = Regex("([?&]k=)[^&\\s]+")
    private val FIELDS = Regex("(?i)(\"(?:token|credential|username|secret)\"\\s*:\\s*)\"[^\"]*\"")

    fun text(s: String): String = s
        .replace(TOKEN, "nw1.<redacted>")
        .replace(BEARER, "Bearer <redacted>")
        .replace(QR_SECRET, "$1<redacted>")
        .replace(FIELDS, "$1\"<redacted>\"")
}
