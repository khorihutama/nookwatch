package id.nookwatch.camera.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * The camera side of docs/protocol.md: message types, codes and the JSON
 * shapes the camera sends and receives. Only the fields the camera uses are
 * modelled; the server rejects unknown fields, so the camera never adds any.
 */
object Protocol {
    const val MAX_VIEWERS = 2
    const val PING_INTERVAL_MS = 25_000L

    // Close codes (docs/protocol.md "Close codes").
    const val CLOSE_PROTOCOL = 4400
    const val CLOSE_UNAUTHORIZED = 4401
    const val CLOSE_REVOKED = 4403
    const val CLOSE_SLOW = 4408
    const val CLOSE_REPLACED = 4409
    const val CLOSE_RATE_LIMITED = 4429

    /** Close codes after which reconnecting cannot help. */
    val FINAL_CLOSE_CODES = setOf(CLOSE_PROTOCOL, CLOSE_UNAUTHORIZED, CLOSE_REVOKED, CLOSE_REPLACED)

    // stream_stop reasons.
    const val REASON_REVOKED = "viewer_revoked"

    // camera_facing values.
    const val FACING_BACK = "back"
    const val FACING_FRONT = "front"

    fun isValidFacing(facing: String): Boolean = facing == FACING_BACK || facing == FACING_FRONT
}

/** One ICE server entry, as in RTCIceServer. */
data class IceServerSpec(val urls: List<String>, val username: String? = null, val credential: String? = null) {
    /** Never prints the credential. */
    override fun toString(): String =
        "IceServerSpec(urls=$urls, username=${if (username == null) "null" else "<set>"}, credential=${if (credential == null) "null" else "<redacted>"})"
}

/** Messages the server sends to the camera. */
sealed interface ServerMessage {
    data class AuthOk(val deviceId: String, val role: String, val name: String, val roomId: String) : ServerMessage
    data class State(val cameraOnline: Boolean, val watching: Int, val limit: Int, val viewersOnline: Int, val cameraFacing: String? = null) : ServerMessage
    data class CameraSwitch(val from: String) : ServerMessage
    data class StreamStart(val viewerId: String, val viewerName: String, val first: Boolean) : ServerMessage
    data class StreamStop(val viewerId: String, val reason: String, val last: Boolean) : ServerMessage
    data class Answer(val from: String, val sdp: String) : ServerMessage
    data class Ice(val from: String, val candidate: Candidate) : ServerMessage
    data class Error(val code: String, val requestType: String, val message: String) : ServerMessage
    data object Pong : ServerMessage
    data class Unknown(val type: String) : ServerMessage
}

/** RTCIceCandidateInit. An empty [candidate] means end of candidates. */
data class Candidate(val candidate: String, val sdpMid: String?, val sdpMLineIndex: Int?)

object Messages {
    fun auth(token: String): String = JSONObject().put("type", "auth").put("token", token).toString()

    fun ping(): String = JSONObject().put("type", "ping").toString()

    fun cameraFacing(facing: String): String {
        require(Protocol.isValidFacing(facing)) { "Invalid camera facing: $facing" }
        return JSONObject().put("type", "camera_facing").put("facing", facing).toString()
    }

    fun offer(to: String, sdp: String): String =
        JSONObject().put("type", "offer").put("to", to).put("sdp", sdp).toString()

    fun ice(to: String, c: Candidate): String {
        val cand = JSONObject().put("candidate", c.candidate)
        c.sdpMid?.let { cand.put("sdpMid", it) }
        c.sdpMLineIndex?.let { cand.put("sdpMLineIndex", it) }
        return JSONObject().put("type", "ice_candidate").put("to", to).put("candidate", cand).toString()
    }

    /** Parses one server frame. Returns null for anything that is not a JSON object with a type. */
    fun parse(text: String): ServerMessage? {
        val o = try {
            JSONObject(text)
        } catch (_: Exception) {
            return null
        }
        val type = o.optString("type")
        if (type.isEmpty()) return null
        return when (type) {
            "auth_ok" -> o.optJSONObject("device")?.let {
                ServerMessage.AuthOk(it.optString("id"), it.optString("role"), it.optString("name"), it.optString("room_id"))
            }
            "state" -> o.optJSONObject("state")?.let {
                val facing = it.optString("camera_facing").takeIf { f -> Protocol.isValidFacing(f) }
                ServerMessage.State(
                    it.optBoolean("camera_online"),
                    it.optInt("watching"),
                    it.optInt("limit", Protocol.MAX_VIEWERS),
                    it.optInt("viewers_online"),
                    facing,
                )
            }
            "camera_switch" -> o.optString("from").takeIf { it.isNotEmpty() }?.let {
                ServerMessage.CameraSwitch(it)
            }
            "stream_start" -> o.optString("viewer_id").takeIf { it.isNotEmpty() }?.let {
                ServerMessage.StreamStart(it, o.optString("viewer_name"), o.optBoolean("first"))
            }
            "stream_stop" -> o.optString("viewer_id").takeIf { it.isNotEmpty() }?.let {
                ServerMessage.StreamStop(it, o.optString("reason"), o.optBoolean("last"))
            }
            "answer" -> {
                val from = o.optString("from")
                val sdp = o.optString("sdp")
                if (from.isEmpty() || !sdp.startsWith("v=0")) null else ServerMessage.Answer(from, sdp)
            }
            "ice_candidate" -> {
                val from = o.optString("from")
                val c = o.optJSONObject("candidate")
                if (from.isEmpty() || c == null) {
                    null
                } else {
                    ServerMessage.Ice(
                        from,
                        Candidate(
                            c.optString("candidate"),
                            if (c.has("sdpMid") && !c.isNull("sdpMid")) c.optString("sdpMid") else null,
                            if (c.has("sdpMLineIndex") && !c.isNull("sdpMLineIndex")) c.optInt("sdpMLineIndex") else null,
                        ),
                    )
                }
            }
            "error" -> ServerMessage.Error(o.optString("code"), o.optString("request_type"), o.optString("message"))
            "pong" -> ServerMessage.Pong
            else -> ServerMessage.Unknown(type)
        }
    }
}

/** Parsed REST payloads. */
data class Registration(val deviceId: String, val roomId: String, val token: String) {
    override fun toString(): String = "Registration(deviceId=$deviceId, roomId=$roomId, token=<redacted>)"
}

data class Pairing(
    val pairingId: String,
    val code: String,
    val expiresAtMs: Long,
    val ttlSeconds: Int,
    val qrUri: String,
) {
    /** The QR URI carries the one-time secret; keep it out of logs. */
    override fun toString(): String = "Pairing(pairingId=$pairingId, ttlSeconds=$ttlSeconds)"
}

data class DeviceView(
    val id: String,
    val role: String,
    val name: String,
    val online: Boolean,
    val watching: Boolean,
    val revoked: Boolean,
)

data class IceConfig(val servers: List<IceServerSpec>, val provider: String, val ttlSeconds: Int)

object Payloads {
    fun registerBody(roomName: String, deviceName: String): String =
        JSONObject().put("room_name", roomName).put("device_name", deviceName).toString()

    fun registration(json: String): Registration {
        val o = JSONObject(json)
        return Registration(o.getString("device_id"), o.getString("room_id"), o.getString("token"))
    }

    fun pairing(json: String, nowMs: Long): Pairing {
        val o = JSONObject(json)
        val ttl = o.getInt("ttl_seconds")
        return Pairing(o.getString("pairing_id"), o.getString("code"), nowMs + ttl * 1000L, ttl, o.getString("qr_uri"))
    }

    fun devices(json: String): List<DeviceView> {
        val arr = JSONObject(json).optJSONArray("devices") ?: JSONArray()
        return (0 until arr.length()).map { i ->
            val d = arr.getJSONObject(i)
            DeviceView(
                d.getString("id"),
                d.getString("role"),
                d.optString("name"),
                d.optBoolean("online"),
                d.optBoolean("watching"),
                d.has("revoked_at") && !d.isNull("revoked_at"),
            )
        }
    }

    fun revoked(json: String): Int = JSONObject(json).optInt("revoked")

    fun iceConfig(json: String): IceConfig {
        val o = JSONObject(json)
        val arr = o.optJSONArray("ice_servers") ?: JSONArray()
        val servers = (0 until arr.length()).mapNotNull { i ->
            val s = arr.getJSONObject(i)
            val urls = when (val u = s.opt("urls")) {
                is JSONArray -> (0 until u.length()).map { u.getString(it) }
                is String -> listOf(u)
                else -> emptyList()
            }.filter { checkIceUri(it) == Check.Ok }
            if (urls.isEmpty()) {
                null
            } else {
                IceServerSpec(
                    urls,
                    s.optString("username").takeIf { it.isNotEmpty() },
                    s.optString("credential").takeIf { it.isNotEmpty() },
                )
            }
        }
        return IceConfig(servers, o.optString("provider"), o.optInt("ttl_seconds"))
    }

    /** Error code from {"error":{"code":...}}, or null. */
    fun errorCode(json: String?): String? = try {
        json?.let { JSONObject(it).optJSONObject("error")?.optString("code")?.takeIf { c -> c.isNotEmpty() } }
    } catch (_: Exception) {
        null
    }
}
