package id.nookwatch.camera.core

import java.net.URI
import java.net.URISyntaxException

/** Structured validation error codes mapped to localised string resources in the UI layer. */
enum class ValidationCode {
    ICE_EMPTY,
    ICE_TOO_LONG,
    ICE_SPACE,
    ICE_UNSUPPORTED_CHARS,
    ICE_NO_SCHEME,
    ICE_BAD_SCHEME,
    ICE_MULTI_QUERY,
    ICE_STUN_PARAMS,
    ICE_BAD_TRANSPORT,
    ICE_HOST_EMPTY,
    ICE_BAD_HOST_CHARS,
    ICE_IPV6_UNCLOSED,
    ICE_IPV6_INVALID,
    ICE_IPV6_BAD_PORT,
    ICE_PORT_EMPTY,
    ICE_BAD_HOST,
    ICE_BAD_PORT,
    TURN_URLS_REQUIRED,
    TURN_USER_REQUIRED,
    TURN_USER_TOO_LONG,
    TURN_CRED_REQUIRED,
    TURN_CRED_TOO_LONG,
    SIG_REQUIRED,
    SIG_SPACE,
    SIG_INVALID,
    SIG_WS_PLAIN,
    SIG_HTTP_PLAIN,
    SIG_BAD_SCHEME,
    SIG_EXTRA_PARTS,
    NAME_REQUIRED,
    NAME_TOO_LONG,
    NAME_UNSUPPORTED_CHARS,
    ENROLL_TOO_SHORT,
    ENROLL_TOO_LONG,
    ENROLL_UNSUPPORTED_CHARS,
}

data class ValidationIssue(val code: ValidationCode, val arg: String? = null)

/**
 * Input checks for the network settings. The ICE URI rules mirror the
 * server allowlist (server/internal/turn/uri.go) and the PWA
 * (web/src/lib/validate.ts), so all three agree on what is accepted.
 */
sealed interface Check {
    data object Ok : Check
    data class Fail(val issue: ValidationIssue) : Check
}

private val SCHEMES = setOf("stun", "stuns", "turn", "turns")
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
    if (uri.isEmpty()) return Check.Fail(ValidationIssue(ValidationCode.ICE_EMPTY))
    if (uri.length > 512) return Check.Fail(ValidationIssue(ValidationCode.ICE_TOO_LONG))
    if (CONTROL_OR_SPACE.containsMatchIn(uri)) return Check.Fail(ValidationIssue(ValidationCode.ICE_SPACE, uri))
    if (NOT_PRINTABLE_ASCII.containsMatchIn(uri)) return Check.Fail(ValidationIssue(ValidationCode.ICE_UNSUPPORTED_CHARS, uri))
    val colon = uri.indexOf(':')
    if (colon < 0) return Check.Fail(ValidationIssue(ValidationCode.ICE_NO_SCHEME, uri))
    val scheme = uri.substring(0, colon)
    if (scheme !in SCHEMES) return Check.Fail(ValidationIssue(ValidationCode.ICE_BAD_SCHEME, scheme))
    val isTurn = scheme == "turn" || scheme == "turns"
    val parts = uri.substring(colon + 1).split("?")
    if (parts.size > 2) return Check.Fail(ValidationIssue(ValidationCode.ICE_MULTI_QUERY, uri))
    val hostport = parts[0]
    if (parts.size == 2) {
        if (!isTurn) return Check.Fail(ValidationIssue(ValidationCode.ICE_STUN_PARAMS, scheme))
        if (parts[1] != "transport=udp" && parts[1] != "transport=tcp") {
            return Check.Fail(ValidationIssue(ValidationCode.ICE_BAD_TRANSPORT))
        }
    }
    if (hostport.isEmpty()) return Check.Fail(ValidationIssue(ValidationCode.ICE_HOST_EMPTY, scheme))
    if (hostport.startsWith("//") || hostport.any { it == '@' || it == '/' || it == '#' }) {
        return Check.Fail(ValidationIssue(ValidationCode.ICE_BAD_HOST_CHARS, scheme))
    }
    var port = ""
    if (hostport.startsWith("[")) {
        val end = hostport.indexOf(']')
        if (end < 0) return Check.Fail(ValidationIssue(ValidationCode.ICE_IPV6_UNCLOSED))
        if (!validIPv6(hostport.substring(1, end))) return Check.Fail(ValidationIssue(ValidationCode.ICE_IPV6_INVALID))
        val tail = hostport.substring(end + 1)
        if (tail.isNotEmpty()) {
            if (!tail.startsWith(":") || tail.length == 1) return Check.Fail(ValidationIssue(ValidationCode.ICE_IPV6_BAD_PORT))
            port = tail.substring(1)
        }
    } else {
        var host = hostport
        val i = hostport.indexOf(':')
        if (i >= 0) {
            host = hostport.substring(0, i)
            port = hostport.substring(i + 1)
            if (port.isEmpty()) return Check.Fail(ValidationIssue(ValidationCode.ICE_PORT_EMPTY))
        }
        if (!validHostname(host)) return Check.Fail(ValidationIssue(ValidationCode.ICE_BAD_HOST, host))
    }
    if (port.isNotEmpty() && (!PORT.matches(port) || port.toInt() > 65535)) {
        return Check.Fail(ValidationIssue(ValidationCode.ICE_BAD_PORT))
    }
    return Check.Ok
}

fun isTurnUri(u: String): Boolean = u.startsWith("turn:") || u.startsWith("turns:")

/** Splits a comma-separated list and drops blanks. */
fun splitList(s: String): List<String> = s.split(",").map { it.trim() }.filter { it.isNotEmpty() }

data class TurnErrors(
    val urls: ValidationIssue? = null,
    val username: ValidationIssue? = null,
    val credential: ValidationIssue? = null,
) {
    val isEmpty: Boolean get() = urls == null && username == null && credential == null
}

/** Validates the BYO-TURN part of the network settings. */
fun checkTurnForm(enabled: Boolean, urls: String, username: String, credential: String): TurnErrors {
    if (!enabled) return TurnErrors()
    val list = splitList(urls)
    if (list.isEmpty()) return TurnErrors(urls = ValidationIssue(ValidationCode.TURN_URLS_REQUIRED))
    for (u in list) {
        val c = checkIceUri(u)
        if (c is Check.Fail) return TurnErrors(urls = c.issue)
    }
    if (list.none(::isTurnUri)) return TurnErrors()
    val userErr = when {
        username.isBlank() -> ValidationIssue(ValidationCode.TURN_USER_REQUIRED)
        username.length > 256 -> ValidationIssue(ValidationCode.TURN_USER_TOO_LONG)
        else -> null
    }
    val credErr = when {
        credential.isEmpty() -> ValidationIssue(ValidationCode.TURN_CRED_REQUIRED)
        credential.length > 512 -> ValidationIssue(ValidationCode.TURN_CRED_TOO_LONG)
        else -> null
    }
    return TurnErrors(username = userErr, credential = credErr)
}

private val LOOPBACK = setOf("localhost", "127.0.0.1", "[::1]")

sealed interface OriginCheck {
    data class Ok(val origin: String) : OriginCheck
    data class Fail(val issue: ValidationIssue) : OriginCheck
}

/**
 * Validates the signaling server URL and returns its normalised http(s)
 * origin. https:// and wss:// are accepted; http:// and ws:// only for a
 * server on this phone's own loopback address (development).
 */
fun checkSignalingUrl(raw: String): OriginCheck {
    val s = raw.trim()
    if (s.isEmpty()) return OriginCheck.Fail(ValidationIssue(ValidationCode.SIG_REQUIRED))
    if (s.any { it.isWhitespace() }) return OriginCheck.Fail(ValidationIssue(ValidationCode.SIG_SPACE))
    val u = try {
        URI(s)
    } catch (_: URISyntaxException) {
        return OriginCheck.Fail(ValidationIssue(ValidationCode.SIG_INVALID))
    }
    val scheme = u.scheme?.lowercase()
    val host = u.host?.lowercase()
    if (scheme == null || host.isNullOrEmpty() || u.isOpaque) {
        return OriginCheck.Fail(ValidationIssue(ValidationCode.SIG_INVALID))
    }
    val local = host in LOOPBACK
    when (scheme) {
        "https", "wss" -> Unit
        "ws" -> if (!local) return OriginCheck.Fail(ValidationIssue(ValidationCode.SIG_WS_PLAIN))
        "http" -> if (!local) return OriginCheck.Fail(ValidationIssue(ValidationCode.SIG_HTTP_PLAIN))
        else -> return OriginCheck.Fail(ValidationIssue(ValidationCode.SIG_BAD_SCHEME))
    }
    val path = u.rawPath ?: ""
    if (u.rawUserInfo != null || (path != "" && path != "/") || u.rawQuery != null || u.rawFragment != null) {
        return OriginCheck.Fail(ValidationIssue(ValidationCode.SIG_EXTRA_PARTS))
    }
    if (u.port == 0 || u.port > 65535) return OriginCheck.Fail(ValidationIssue(ValidationCode.ICE_BAD_PORT))
    val httpScheme = if (scheme == "https" || scheme == "wss") "https" else "http"
    val port = if (u.port == -1) "" else ":${u.port}"
    return OriginCheck.Ok("$httpScheme://$host$port")
}

/** WebSocket URL of the signaling route for an http(s) origin. */
fun wsUrl(origin: String): String = origin.replaceFirst(Regex("^http"), "ws") + "/api/v1/ws"

sealed interface NameCheck {
    data class Ok(val name: String) : NameCheck
    data class Fail(val issue: ValidationIssue) : NameCheck
}

private val NAME_FORBIDDEN = Regex("[\\u0000-\\u001f\\u007f-\\u009f\\u200b-\\u200f\\u202a-\\u202e\\u2060-\\u2064\\ufeff]")

/** Normalises a device or room name like the server does (1 to 40 characters). */
fun checkName(raw: String, label: String = "Device name"): NameCheck {
    val name = raw.trim()
    val n = name.codePointCount(0, name.length)
    return when {
        n == 0 -> NameCheck.Fail(ValidationIssue(ValidationCode.NAME_REQUIRED, label))
        n > 40 -> NameCheck.Fail(ValidationIssue(ValidationCode.NAME_TOO_LONG, label))
        NAME_FORBIDDEN.containsMatchIn(name) -> NameCheck.Fail(ValidationIssue(ValidationCode.NAME_UNSUPPORTED_CHARS, label))
        else -> NameCheck.Ok(name)
    }
}

/** The server's enrollment token is at least 24 characters when set. */
fun checkEnrollToken(raw: String): ValidationIssue? {
    val t = raw.trim()
    return when {
        t.isEmpty() -> null
        t.length < 24 -> ValidationIssue(ValidationCode.ENROLL_TOO_SHORT)
        t.length > 256 -> ValidationIssue(ValidationCode.ENROLL_TOO_LONG)
        t.any { it.code < 0x21 || it.code > 0x7e } -> ValidationIssue(ValidationCode.ENROLL_UNSUPPORTED_CHARS)
        else -> null
    }
}
