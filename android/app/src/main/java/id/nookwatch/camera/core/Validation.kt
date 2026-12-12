package id.nookwatch.camera.core

import java.net.URI
import java.net.URISyntaxException

/**
 * Input checks for the network settings. The ICE URI rules mirror the
 * server allowlist (server/internal/turn/uri.go) and the PWA
 * (web/src/lib/validate.ts), so all three agree on what is accepted.
 */
sealed interface Check {
    data object Ok : Check
    data class Fail(val message: String) : Check
}

private val SCHEMES = setOf("stun", "stuns", "turn", "turns")
private const val SCHEME_LIST = "stun:, stuns:, turn:, atau turns:"
private val HOST_LABEL = Regex("^[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?$")
private val PORT = Regex("^[1-9][0-9]{0,4}$")
private val CONTROL_OR_SPACE = Regex("[\\s\\u0000-\\u001f\\u007f]")
private val NOT_PRINTABLE_ASCII = Regex("[^\\x21-\\x7e]")

private fun validHostname(h: String): Boolean =
    h.isNotEmpty() && h.length <= 253 && h.split(".").all { HOST_LABEL.matches(it) }

private fun validIPv6(h: String): Boolean =
    Regex("^[0-9A-Fa-f:.]+$").matches(h) && h.contains(':') && !Regex("^[0-9.]+$").matches(h)

/** Validates one ICE server URI (RFC 7064 / RFC 7065). */
fun checkIceUri(uri: String): Check {
    if (uri.isEmpty()) return Check.Fail("URL kosong.")
    if (uri.length > 512) return Check.Fail("URL terlalu panjang.")
    if (CONTROL_OR_SPACE.containsMatchIn(uri)) return Check.Fail("\"$uri\" tidak boleh memuat spasi.")
    if (NOT_PRINTABLE_ASCII.containsMatchIn(uri)) return Check.Fail("\"$uri\" memuat karakter yang tidak didukung.")
    val colon = uri.indexOf(':')
    if (colon < 0) return Check.Fail("\"$uri\" tidak punya skema. Mulai dengan $SCHEME_LIST")
    val scheme = uri.substring(0, colon)
    if (scheme !in SCHEMES) return Check.Fail("Skema \"$scheme:\" tidak diterima. Pakai $SCHEME_LIST")
    val isTurn = scheme == "turn" || scheme == "turns"
    val parts = uri.substring(colon + 1).split("?")
    if (parts.size > 2) return Check.Fail("\"$uri\" punya lebih dari satu \"?\".")
    val hostport = parts[0]
    if (parts.size == 2) {
        if (!isTurn) return Check.Fail("URL $scheme: tidak boleh memakai parameter.")
        if (parts[1] != "transport=udp" && parts[1] != "transport=tcp") {
            return Check.Fail("Parameter hanya boleh transport=udp atau transport=tcp.")
        }
    }
    if (hostport.isEmpty()) return Check.Fail("Alamat $scheme: belum lengkap.")
    if (hostport.startsWith("//") || hostport.any { it == '@' || it == '/' || it == '#' }) {
        return Check.Fail("Tulis $scheme:host:port tanpa \"//\", \"@\", atau path.")
    }
    var port = ""
    if (hostport.startsWith("[")) {
        val end = hostport.indexOf(']')
        if (end < 0) return Check.Fail("Alamat IPv6 belum ditutup dengan ].")
        if (!validIPv6(hostport.substring(1, end))) return Check.Fail("Alamat IPv6 tidak sah.")
        val tail = hostport.substring(end + 1)
        if (tail.isNotEmpty()) {
            if (!tail.startsWith(":") || tail.length == 1) return Check.Fail("Port setelah alamat IPv6 tidak sah.")
            port = tail.substring(1)
        }
    } else {
        var host = hostport
        val i = hostport.indexOf(':')
        if (i >= 0) {
            host = hostport.substring(0, i)
            port = hostport.substring(i + 1)
            if (port.isEmpty()) return Check.Fail("Port kosong.")
        }
        if (!validHostname(host)) return Check.Fail("Nama host \"$host\" tidak sah.")
    }
    if (port.isNotEmpty() && (!PORT.matches(port) || port.toInt() > 65535)) {
        return Check.Fail("Port harus 1 sampai 65535.")
    }
    return Check.Ok
}

fun isTurnUri(u: String): Boolean = u.startsWith("turn:") || u.startsWith("turns:")

/** Splits a comma-separated list and drops blanks. */
fun splitList(s: String): List<String> = s.split(",").map { it.trim() }.filter { it.isNotEmpty() }

data class TurnErrors(val urls: String? = null, val username: String? = null, val credential: String? = null) {
    val isEmpty: Boolean get() = urls == null && username == null && credential == null
}

/** Validates the BYO-TURN part of the network settings. */
fun checkTurnForm(enabled: Boolean, urls: String, username: String, credential: String): TurnErrors {
    if (!enabled) return TurnErrors()
    val list = splitList(urls)
    if (list.isEmpty()) return TurnErrors(urls = "URL TURN wajib diisi saat Custom TURN aktif.")
    for (u in list) {
        val c = checkIceUri(u)
        if (c is Check.Fail) return TurnErrors(urls = c.message)
    }
    if (list.none(::isTurnUri)) return TurnErrors()
    val userErr = when {
        username.isBlank() -> "Username wajib untuk turn: dan turns:."
        username.length > 256 -> "Username terlalu panjang."
        else -> null
    }
    val credErr = when {
        credential.isEmpty() -> "Credential wajib untuk turn: dan turns:."
        credential.length > 512 -> "Credential terlalu panjang."
        else -> null
    }
    return TurnErrors(username = userErr, credential = credErr)
}

private val LOOPBACK = setOf("localhost", "127.0.0.1", "[::1]")

sealed interface OriginCheck {
    data class Ok(val origin: String) : OriginCheck
    data class Fail(val message: String) : OriginCheck
}

/**
 * Validates the signaling server URL and returns its normalised http(s)
 * origin. https:// and wss:// are accepted; http:// and ws:// only for a
 * server on this phone's own loopback address (development).
 */
fun checkSignalingUrl(raw: String): OriginCheck {
    val s = raw.trim()
    if (s.isEmpty()) return OriginCheck.Fail("URL server wajib diisi. Contoh: https://signal.example.com")
    if (s.any { it.isWhitespace() }) return OriginCheck.Fail("URL tidak boleh memuat spasi.")
    val u = try {
        URI(s)
    } catch (_: URISyntaxException) {
        return OriginCheck.Fail("URL tidak sah. Contoh: https://signal.example.com")
    }
    val scheme = u.scheme?.lowercase()
    val host = u.host?.lowercase()
    if (scheme == null || host.isNullOrEmpty() || u.isOpaque) {
        return OriginCheck.Fail("URL tidak sah. Contoh: https://signal.example.com")
    }
    val local = host in LOOPBACK
    when (scheme) {
        "https", "wss" -> Unit
        "ws" -> if (!local) return OriginCheck.Fail("ws:// tidak terenkripsi. Pakai wss:// atau https://.")
        "http" -> if (!local) return OriginCheck.Fail("http:// tidak terenkripsi. Pakai https:// atau wss://.")
        else -> return OriginCheck.Fail("Hanya https:// atau wss:// yang diterima.")
    }
    val path = u.rawPath ?: ""
    if (u.rawUserInfo != null || (path != "" && path != "/") || u.rawQuery != null || u.rawFragment != null) {
        return OriginCheck.Fail("Isi alamat server saja, tanpa path, query, atau login.")
    }
    if (u.port == 0 || u.port > 65535) return OriginCheck.Fail("Port harus 1 sampai 65535.")
    val httpScheme = if (scheme == "https" || scheme == "wss") "https" else "http"
    val port = if (u.port == -1) "" else ":${u.port}"
    return OriginCheck.Ok("$httpScheme://$host$port")
}

/** WebSocket URL of the signaling route for an http(s) origin. */
fun wsUrl(origin: String): String = origin.replaceFirst(Regex("^http"), "ws") + "/api/v1/ws"

sealed interface NameCheck {
    data class Ok(val name: String) : NameCheck
    data class Fail(val message: String) : NameCheck
}

private val NAME_FORBIDDEN = Regex("[\\u0000-\\u001f\\u007f-\\u009f\\u200b-\\u200f\\u202a-\\u202e\\u2060-\\u2064\\ufeff]")

/** Normalises a device or room name like the server does (1 to 40 characters). */
fun checkName(raw: String, label: String = "Nama perangkat"): NameCheck {
    val name = raw.trim()
    val n = name.codePointCount(0, name.length)
    return when {
        n == 0 -> NameCheck.Fail("$label wajib diisi.")
        n > 40 -> NameCheck.Fail("$label maksimal 40 karakter.")
        NAME_FORBIDDEN.containsMatchIn(name) -> NameCheck.Fail("$label memuat karakter yang tidak didukung.")
        else -> NameCheck.Ok(name)
    }
}

/** The server's enrollment token is at least 24 characters when set. */
fun checkEnrollToken(raw: String): String? {
    val t = raw.trim()
    return when {
        t.isEmpty() -> null
        t.length < 24 -> "Token pendaftaran minimal 24 karakter."
        t.length > 256 -> "Token pendaftaran terlalu panjang."
        t.any { it.code < 0x21 || it.code > 0x7e } -> "Token pendaftaran memuat karakter yang tidak didukung."
        else -> null
    }
}
