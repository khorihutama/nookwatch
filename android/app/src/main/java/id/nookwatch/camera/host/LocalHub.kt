package id.nookwatch.camera.host

import id.nookwatch.camera.core.Candidate
import id.nookwatch.camera.core.DeviceView
import id.nookwatch.camera.core.NameCheck
import id.nookwatch.camera.core.Pairing
import id.nookwatch.camera.core.Protocol
import id.nookwatch.camera.core.ServerMessage
import id.nookwatch.camera.core.checkName
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64

/** Persistent storage for viewers and append-only audit events in local host mode. */
interface LocalPersistence {
    data class StoredViewer(
        val id: String,
        val name: String,
        val tokenHash: ByteArray,
        val createdAt: String,
        val lastSeenAt: String,
        val revokedAt: String? = null,
    )

    data class StoredAudit(
        val id: Long,
        val at: String,
        val deviceId: String,
        val event: String,
        val detail: String,
    )

    fun loadViewers(): List<StoredViewer>
    fun insertViewer(viewer: StoredViewer)
    fun touchViewer(id: String, at: String)
    fun revokeViewer(id: String, at: String): Boolean
    fun revokeAllViewers(at: String): Int
    fun appendAudit(at: String, deviceId: String, event: String, detail: String, ip: String, ua: String)
    fun recentAudit(limit: Int): List<StoredAudit>
}

/** Pure JVM persistence used in unit tests. */
class InMemoryPersistence : LocalPersistence {
    private val viewers = LinkedHashMap<String, LocalPersistence.StoredViewer>()
    private val audits = mutableListOf<LocalPersistence.StoredAudit>()
    private var nextAuditId = 1L

    override fun loadViewers(): List<LocalPersistence.StoredViewer> = viewers.values.toList()

    override fun insertViewer(viewer: LocalPersistence.StoredViewer) {
        viewers[viewer.id] = viewer
    }

    override fun touchViewer(id: String, at: String) {
        viewers[id]?.let { viewers[id] = it.copy(lastSeenAt = at) }
    }

    override fun revokeViewer(id: String, at: String): Boolean {
        val v = viewers[id] ?: return false
        if (v.revokedAt != null) return false
        viewers[id] = v.copy(revokedAt = at)
        return true
    }

    override fun revokeAllViewers(at: String): Int {
        var count = 0
        for ((k, v) in viewers) {
            if (v.revokedAt == null) {
                viewers[k] = v.copy(revokedAt = at)
                count++
            }
        }
        return count
    }

    override fun appendAudit(at: String, deviceId: String, event: String, detail: String, ip: String, ua: String) {
        audits += LocalPersistence.StoredAudit(nextAuditId++, at, deviceId, event, detail)
    }

    override fun recentAudit(limit: Int): List<LocalPersistence.StoredAudit> =
        audits.asReversed().take(limit.coerceIn(1, 200))
}

/** Minimal WebSocket handle owned by LocalHttpServer. */
interface ViewerSocket {
    fun sendText(text: String): Boolean
    fun close(code: Int, reason: String)
}

/** In-process link from LocalHub to CameraService/CameraController. */
interface CameraBridge {
    fun onCameraMessage(message: ServerMessage)
    fun onDevicesChanged() = Unit
}

/** HTTP response produced by LocalHub for /healthz and /api/v1/.... */
data class HttpReply(
    val status: Int,
    val body: String,
    val headers: Map<String, String> = emptyMap(),
)

/**
 * Pure-Kotlin local signaling, pairing, auth and audit hub that mirrors
 * docs/protocol.md inside the Android camera app for zero-server Wi-Fi use.
 *
 * Tokens are hashed with SHA-256 and compared in constant time; plaintext
 * tokens, pairing secrets, codes, SDP and BYO-TURN credentials are never
 * stored or written to the audit log.
 */
class LocalHub(
    val roomId: String,
    val roomName: String,
    val cameraId: String,
    val cameraName: String,
    private val cameraCreatedAt: String,
    private val persistence: LocalPersistence,
    private val bridge: CameraBridge,
    private val stunUrls: List<String> = listOf("stun:stun.cloudflare.com:3478"),
    private val pairingTtlSeconds: Int = 120,
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: SecureRandom = SecureRandom(),
) {
    private data class ActivePairing(
        val id: String,
        val code: String,
        val secretHash: ByteArray,
        val expiresAtMs: Long,
        var used: Boolean = false,
        var wrongSecrets: Int = 0,
    )

    private class Connection(
        val connId: String,
        val socket: ViewerSocket,
        val ip: String,
        val ua: String,
        var viewerId: String? = null,
    )

    private sealed interface Action {
        data class Send(val socket: ViewerSocket, val text: String) : Action
        data class Close(val socket: ViewerSocket, val code: Int, val reason: String) : Action
        data class ToCamera(val message: ServerMessage) : Action
        data object DevicesChanged : Action
    }

    private val lock = Any()
    private val viewers = LinkedHashMap<String, LocalPersistence.StoredViewer>()
    private val pairings = LinkedHashMap<String, ActivePairing>()
    private val connections = LinkedHashMap<String, Connection>()
    private val viewerConn = HashMap<String, Connection>()
    private val watching = LinkedHashSet<String>()
    private val failBuckets = HashMap<String, ArrayDeque<Long>>()
    private var cameraOnline = true
    private var streamStartedAtMs: Long? = null

    init {
        persistence.loadViewers().forEach { viewers[it.id] = it }
    }

    // ---------- Camera-side calls ----------

    fun setCameraOnline(online: Boolean) {
        val actions = mutableListOf<Action>()
        synchronized(lock) {
            if (cameraOnline == online) return
            cameraOnline = online
            if (!online && watching.isNotEmpty()) {
                val now = isoNow()
                watching.forEach { vid ->
                    auditLocked(now, vid, "watch_stopped", "camera_offline", "", "")
                }
                watching.clear()
                auditLocked(now, cameraId, "stream_stopped", streamDetailLocked(), "", "")
                streamStartedAtMs = null
            }
            broadcastStateLocked(actions)
            actions += Action.DevicesChanged
        }
        runActions(actions)
    }

    /** Opens a one-time pairing. If [baseUrl] is set, encodes an HTTP LAN fragment QR for phone cameras. */
    fun openPairing(baseUrl: String? = null): Pairing {
        val nowMs = clock()
        val now = iso(nowMs)
        val expiresAtMs = nowMs + pairingTtlSeconds * 1000L
        val id = "pair_" + hex(16)
        val secret = base64Url(32)
        val code = nextUniqueCode()
        val qr = if (!baseUrl.isNullOrBlank()) {
            val clean = baseUrl.trimEnd('/')
            "$clean/#pair=v1&id=$id&k=$secret"
        } else {
            "nookwatch://pair?v=1&id=$id&k=$secret"
        }
        synchronized(lock) {
            pairings.values.forEach { if (!it.used) it.used = true }
            pairings[id] = ActivePairing(id, code, sha256(secret), expiresAtMs)
            auditLocked(now, cameraId, "pairing_opened", id, "", "")
        }
        return Pairing(pairingId = id, code = code, expiresAtMs = expiresAtMs, ttlSeconds = pairingTtlSeconds, qrUri = qr)
    }

    fun devicesForCamera(): List<DeviceView> = synchronized(lock) {
        val out = mutableListOf<DeviceView>()
        out += DeviceView(cameraId, "camera", cameraName, cameraOnline, watching.isNotEmpty(), revoked = false)
        viewers.values.filter { it.revokedAt == null }.forEach { v ->
            out += DeviceView(v.id, "viewer", v.name, viewerConn.containsKey(v.id), watching.contains(v.id), revoked = false)
        }
        out
    }

    fun revokeAllFromCamera(): Int {
        val actions = mutableListOf<Action>()
        val count: Int
        synchronized(lock) {
            count = revokeAllLocked(cameraId, "", "", actions)
        }
        runActions(actions)
        return count
    }

    /** Routes an offer or ICE candidate from RtcEngine to the target authenticated viewer. */
    fun sendFromCamera(text: String) {
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return
        val type = o.optString("type")
        val to = o.optString("to")
        if (to.isEmpty()) return
        val actions = mutableListOf<Action>()
        synchronized(lock) {
            val v = viewers[to]
            val c = viewerConn[to]
            if (v == null || v.revokedAt != null || c == null || !watching.contains(to)) return
            val payload = when (type) {
                "offer" -> {
                    val sdp = o.optString("sdp")
                    if (sdp.isEmpty()) return
                    JSONObject().put("type", "offer").put("from", cameraId).put("sdp", sdp).toString()
                }
                "ice_candidate" -> {
                    val cand = o.optJSONObject("candidate") ?: return
                    JSONObject().put("type", "ice_candidate").put("from", cameraId).put("candidate", cand).toString()
                }
                else -> return
            }
            actions += Action.Send(c.socket, payload)
        }
        runActions(actions)
    }

    // ---------- REST endpoints ----------

    fun handleRest(
        method: String,
        path: String,
        query: Map<String, String>,
        authHeader: String?,
        body: String,
        remoteIp: String,
        userAgent: String,
    ): HttpReply {
        if (method == "GET" && path == "/healthz") {
            return HttpReply(200, JSONObject().put("status", "ok").put("service", "nookwatch").toString())
        }
        if (method == "POST" && path == "/api/v1/pairings/redeem") {
            return handleRedeem(body, remoteIp, userAgent)
        }

        val auth = authenticateHeader(authHeader, remoteIp, userAgent)
        if (auth is AuthResult.Fail) {
            return errorReply(401, auth.code, auth.message)
        }
        val caller = (auth as AuthResult.Ok).viewer

        return when {
            method == "GET" && path == "/api/v1/me" -> HttpReply(
                200,
                JSONObject()
                    .put("device", JSONObject().put("id", caller.id).put("role", "viewer").put("name", caller.name))
                    .put("room", JSONObject().put("id", roomId).put("name", roomName))
                    .toString(),
            )
            method == "GET" && path == "/api/v1/devices" -> handleDevices(caller.id)
            method == "DELETE" && path.startsWith("/api/v1/devices/") -> {
                val targetId = path.removePrefix("/api/v1/devices/")
                handleRevokeOne(caller.id, targetId, remoteIp, userAgent)
            }
            method == "POST" && path == "/api/v1/devices/revoke-all" -> {
                val actions = mutableListOf<Action>()
                val count = synchronized(lock) { revokeAllLocked(caller.id, remoteIp, userAgent, actions) }
                runActions(actions)
                HttpReply(200, JSONObject().put("revoked", count).toString())
            }
            method == "GET" && path == "/api/v1/audit" -> {
                val limit = (query["limit"]?.toIntOrNull() ?: 50).coerceIn(1, 200)
                val events = synchronized(lock) { persistence.recentAudit(limit) }
                val arr = JSONArray()
                events.forEach { e ->
                    arr.put(
                        JSONObject()
                            .put("id", e.id)
                            .put("at", e.at)
                            .put("device_id", e.deviceId)
                            .put("event", e.event)
                            .put("detail", e.detail),
                    )
                }
                HttpReply(200, JSONObject().put("events", arr).toString())
            }
            method == "GET" && path == "/api/v1/ice-config" -> {
                val servers = JSONArray()
                if (stunUrls.isNotEmpty()) {
                    val urls = JSONArray()
                    stunUrls.forEach { urls.put(it) }
                    servers.put(JSONObject().put("urls", urls))
                }
                HttpReply(
                    200,
                    JSONObject()
                        .put("ice_servers", servers)
                        .put("provider", "stun-only")
                        .put("ttl_seconds", 3600)
                        .toString(),
                )
            }
            else -> errorReply(404, "not_found", "Endpoint tidak ditemukan.")
        }
    }

    private fun handleRedeem(body: String, remoteIp: String, userAgent: String): HttpReply {
        val o = parseJsonObject(body) ?: return errorReply(400, "bad_request", "Body JSON tidak valid.")
        val keys = o.keys().asSequence().toSet()
        val hasCode = "code" in keys
        val hasQr = "pairing_id" in keys || "secret" in keys
        val allowed = if (hasCode) setOf("code", "device_name") else setOf("pairing_id", "secret", "device_name")
        if ((hasCode && hasQr) || (!hasCode && !hasQr) || !allowed.containsAll(keys)) {
            return errorReply(400, "bad_request", "Kirim kode 6 digit atau pairing_id + secret, tidak keduanya.")
        }

        val nameCheck = checkName(o.optString("device_name"), "Nama perangkat")
        if (nameCheck is NameCheck.Fail) return errorReply(400, "bad_name", nameCheck.message)
        val deviceName = (nameCheck as NameCheck.Ok).name

        val nowMs = clock()
        val now = iso(nowMs)
        var devicesChanged = false
        val reply = synchronized(lock) {
            val retryAfter = checkRateLimitLocked(remoteIp, nowMs)
            if (retryAfter != null) {
                auditLocked(now, "", "rate_limited", "redeem", remoteIp, userAgent)
                return@synchronized HttpReply(
                    429,
                    errorJson("rate_limited", "Terlalu banyak percobaan."),
                    mapOf("Retry-After" to retryAfter.toString()),
                )
            }

            val found: ActivePairing? = if (hasCode) {
                val code = o.optString("code").trim()
                pairings.values.lastOrNull { it.code == code }
            } else {
                val id = o.optString("pairing_id")
                pairings[id]
            }

            if (found == null) {
                recordFailureLocked(remoteIp, nowMs)
                auditLocked(now, "", "pair_failed", "unknown", remoteIp, userAgent)
                return@synchronized errorReply(400, "pairing_invalid", "Kode pairing tidak cocok.")
            }
            if (found.used) {
                recordFailureLocked(remoteIp, nowMs)
                auditLocked(now, "", "pair_failed", "used", remoteIp, userAgent)
                return@synchronized errorReply(410, "pairing_used", "Kode pairing sudah dipakai.")
            }
            if (nowMs >= found.expiresAtMs) {
                recordFailureLocked(remoteIp, nowMs)
                auditLocked(now, "", "pair_failed", "expired", remoteIp, userAgent)
                return@synchronized errorReply(410, "pairing_expired", "Kode pairing sudah kedaluwarsa.")
            }
            if (!hasCode) {
                val secret = o.optString("secret")
                if (secret.isEmpty() || !MessageDigest.isEqual(found.secretHash, sha256(secret))) {
                    found.wrongSecrets++
                    if (found.wrongSecrets >= 5) found.used = true
                    recordFailureLocked(remoteIp, nowMs)
                    auditLocked(now, "", "pair_failed", "bad_secret", remoteIp, userAgent)
                    return@synchronized errorReply(400, "pairing_invalid", "Kode pairing tidak cocok.")
                }
            }

            found.used = true
            val devId = "dev_" + hex(16)
            val secret = base64Url(32)
            val token = "nw1.$devId.$secret"
            val stored = LocalPersistence.StoredViewer(devId, deviceName, sha256(secret), now, now, null)
            viewers[devId] = stored
            persistence.insertViewer(stored)
            auditLocked(now, devId, "pair_created", deviceName, remoteIp, userAgent)
            devicesChanged = true
            HttpReply(
                201,
                JSONObject()
                    .put("device_id", devId)
                    .put("room_id", roomId)
                    .put("room_name", roomName)
                    .put("role", "viewer")
                    .put("token", token)
                    .toString(),
            )
        }
        if (devicesChanged) bridge.onDevicesChanged()
        return reply
    }

    private fun handleDevices(callerId: String): HttpReply = synchronized(lock) {
        val arr = JSONArray()
        arr.put(
            JSONObject()
                .put("id", cameraId)
                .put("role", "camera")
                .put("name", cameraName)
                .put("created_at", cameraCreatedAt)
                .put("last_seen_at", isoNow())
                .put("online", cameraOnline)
                .put("watching", watching.isNotEmpty())
                .put("you", false),
        )
        viewers.values.filter { it.revokedAt == null }.forEach { v ->
            arr.put(
                JSONObject()
                    .put("id", v.id)
                    .put("role", "viewer")
                    .put("name", v.name)
                    .put("created_at", v.createdAt)
                    .put("last_seen_at", v.lastSeenAt)
                    .put("online", viewerConn.containsKey(v.id))
                    .put("watching", watching.contains(v.id))
                    .put("you", v.id == callerId),
            )
        }
        HttpReply(200, JSONObject().put("devices", arr).put("limit", Protocol.MAX_VIEWERS).toString())
    }

    private fun handleRevokeOne(callerId: String, targetId: String, ip: String, ua: String): HttpReply {
        val actions = mutableListOf<Action>()
        val ok = synchronized(lock) { revokeOneLocked(callerId, targetId, ip, ua, actions) }
        runActions(actions)
        return if (ok) {
            HttpReply(200, JSONObject().put("revoked", 1).toString())
        } else {
            errorReply(404, "not_found", "Perangkat tidak ditemukan.")
        }
    }

    // ---------- WebSocket lifecycle ----------

    fun onWsOpen(connId: String, socket: ViewerSocket, remoteIp: String, userAgent: String) {
        synchronized(lock) {
            connections[connId] = Connection(connId, socket, remoteIp, userAgent)
        }
    }

    fun onWsText(connId: String, text: String) {
        val actions = mutableListOf<Action>()
        synchronized(lock) {
            val conn = connections[connId] ?: return
            val o = parseJsonObject(text)
            if (o == null) {
                actions += Action.Close(conn.socket, Protocol.CLOSE_PROTOCOL, "bad_json")
                return@synchronized
            }
            val type = o.optString("type")
            if (conn.viewerId == null) {
                handleWsAuthLocked(conn, type, o, actions)
                return@synchronized
            }
            val viewerId = conn.viewerId!!
            val viewer = viewers[viewerId]
            if (viewer == null || viewer.revokedAt != null) {
                actions += Action.Close(conn.socket, Protocol.CLOSE_REVOKED, "session_revoked")
                return@synchronized
            }
            handleWsMessageLocked(conn, viewer, type, o, actions)
        }
        runActions(actions)
    }

    fun onWsClose(connId: String) {
        val actions = mutableListOf<Action>()
        synchronized(lock) {
            val conn = connections.remove(connId) ?: return
            val vid = conn.viewerId ?: return
            if (viewerConn[vid]?.connId != connId) return
            viewerConn.remove(vid)
            val now = isoNow()
            auditLocked(now, vid, "viewer_disconnected", "", conn.ip, conn.ua)
            if (watching.remove(vid)) {
                val last = watching.isEmpty()
                auditLocked(now, vid, "watch_stopped", "viewer_disconnected", conn.ip, conn.ua)
                if (last) {
                    auditLocked(now, cameraId, "stream_stopped", streamDetailLocked(), conn.ip, conn.ua)
                    streamStartedAtMs = null
                }
                actions += Action.ToCamera(ServerMessage.StreamStop(vid, "viewer_disconnected", last))
            }
            broadcastStateLocked(actions)
            actions += Action.DevicesChanged
        }
        runActions(actions)
    }

    private fun handleWsAuthLocked(conn: Connection, type: String, o: JSONObject, actions: MutableList<Action>) {
        val keys = o.keys().asSequence().toSet()
        if (type != "auth" || keys != setOf("type", "token")) {
            actions += Action.Close(conn.socket, Protocol.CLOSE_PROTOCOL, "auth_required")
            return
        }
        val token = o.optString("token")
        when (val r = verifyTokenLocked(token, conn.ip, conn.ua)) {
            is AuthResult.Fail -> {
                val code = if (r.code == "session_revoked") Protocol.CLOSE_REVOKED else Protocol.CLOSE_UNAUTHORIZED
                actions += Action.Close(conn.socket, code, r.code)
            }
            is AuthResult.Ok -> {
                val v = r.viewer
                viewerConn[v.id]?.let { old ->
                    if (old.connId != conn.connId) {
                        actions += Action.Close(old.socket, Protocol.CLOSE_REPLACED, "replaced")
                    }
                }
                conn.viewerId = v.id
                viewerConn[v.id] = conn
                val now = isoNow()
                viewers[v.id] = v.copy(lastSeenAt = now)
                persistence.touchViewer(v.id, now)
                auditLocked(now, v.id, "viewer_connected", v.name, conn.ip, conn.ua)
                actions += Action.Send(
                    conn.socket,
                    JSONObject()
                        .put("type", "auth_ok")
                        .put(
                            "device",
                            JSONObject()
                                .put("id", v.id)
                                .put("role", "viewer")
                                .put("name", v.name)
                                .put("room_id", roomId),
                        )
                        .toString(),
                )
                broadcastStateLocked(actions)
                actions += Action.DevicesChanged
            }
        }
    }

    private fun handleWsMessageLocked(
        conn: Connection,
        viewer: LocalPersistence.StoredViewer,
        type: String,
        o: JSONObject,
        actions: MutableList<Action>,
    ) {
        val keys = o.keys().asSequence().toSet()
        val now = isoNow()
        when (type) {
            "ping" -> {
                if (keys != setOf("type")) {
                    sendWsErrorLocked(conn.socket, "bad_request", type, "Field tidak dikenal.", actions)
                } else {
                    actions += Action.Send(conn.socket, JSONObject().put("type", "pong").toString())
                }
            }
            "watch_start" -> {
                if (keys != setOf("type")) {
                    sendWsErrorLocked(conn.socket, "bad_request", type, "Field tidak dikenal.", actions)
                    return
                }
                if (!cameraOnline) {
                    sendWsErrorLocked(conn.socket, "camera_offline", type, "Kamera sedang tidak aktif.", actions)
                    return
                }
                if (viewer.id !in watching && watching.size >= Protocol.MAX_VIEWERS) {
                    auditLocked(now, viewer.id, "viewer_limit_reached", "limit=${Protocol.MAX_VIEWERS}", conn.ip, conn.ua)
                    sendWsErrorLocked(conn.socket, "viewer_limit_reached", type, "Batas 2 viewer serentak tercapai.", actions)
                    return
                }
                val first = watching.isEmpty()
                watching.add(viewer.id)
                if (first) {
                    streamStartedAtMs = clock()
                    auditLocked(now, cameraId, "stream_started", viewer.id, conn.ip, conn.ua)
                }
                auditLocked(now, viewer.id, "watch_started", viewer.name, conn.ip, conn.ua)
                broadcastStateLocked(actions)
                actions += Action.ToCamera(ServerMessage.StreamStart(viewer.id, viewer.name, first))
                actions += Action.DevicesChanged
            }
            "watch_stop" -> {
                if (keys != setOf("type")) {
                    sendWsErrorLocked(conn.socket, "bad_request", type, "Field tidak dikenal.", actions)
                    return
                }
                if (watching.remove(viewer.id)) {
                    val last = watching.isEmpty()
                    auditLocked(now, viewer.id, "watch_stopped", "viewer_stopped", conn.ip, conn.ua)
                    if (last) {
                        auditLocked(now, cameraId, "stream_stopped", streamDetailLocked(), conn.ip, conn.ua)
                        streamStartedAtMs = null
                    }
                    broadcastStateLocked(actions)
                    actions += Action.ToCamera(ServerMessage.StreamStop(viewer.id, "viewer_stopped", last))
                    actions += Action.DevicesChanged
                }
            }
            "answer" -> {
                if (keys != setOf("type", "sdp")) {
                    sendWsErrorLocked(conn.socket, "bad_request", type, "Format answer tidak valid.", actions)
                    return
                }
                if (viewer.id !in watching) {
                    auditLocked(now, viewer.id, "message_rejected", "answer_not_watching", conn.ip, conn.ua)
                    sendWsErrorLocked(conn.socket, "forbidden", type, "Mulai pantau dulu sebelum mengirim answer.", actions)
                    return
                }
                val sdp = o.optString("sdp")
                if (sdp.isEmpty()) {
                    sendWsErrorLocked(conn.socket, "bad_request", type, "SDP kosong.", actions)
                    return
                }
                actions += Action.ToCamera(ServerMessage.Answer(viewer.id, sdp))
            }
            "ice_candidate" -> {
                if (keys != setOf("type", "candidate")) {
                    sendWsErrorLocked(conn.socket, "bad_request", type, "Format kandidat ICE tidak valid.", actions)
                    return
                }
                if (viewer.id !in watching) {
                    auditLocked(now, viewer.id, "message_rejected", "ice_not_watching", conn.ip, conn.ua)
                    sendWsErrorLocked(conn.socket, "forbidden", type, "Mulai pantau dulu sebelum mengirim kandidat.", actions)
                    return
                }
                val c = o.optJSONObject("candidate")
                if (c == null) {
                    sendWsErrorLocked(conn.socket, "bad_request", type, "Kandidat kosong.", actions)
                    return
                }
                val mid = if (c.has("sdpMid") && !c.isNull("sdpMid")) c.optString("sdpMid") else null
                val idx = if (c.has("sdpMLineIndex") && !c.isNull("sdpMLineIndex")) c.optInt("sdpMLineIndex") else null
                actions += Action.ToCamera(ServerMessage.Ice(viewer.id, Candidate(c.optString("candidate"), mid, idx)))
            }
            "revoke" -> {
                if (keys != setOf("type", "device_id")) {
                    sendWsErrorLocked(conn.socket, "bad_request", type, "Field tidak valid.", actions)
                    return
                }
                val targetId = o.optString("device_id")
                if (!revokeOneLocked(viewer.id, targetId, conn.ip, conn.ua, actions)) {
                    sendWsErrorLocked(conn.socket, "not_found", type, "Perangkat tidak ditemukan.", actions)
                }
            }
            "revoke_all" -> {
                if (keys != setOf("type")) {
                    sendWsErrorLocked(conn.socket, "bad_request", type, "Field tidak valid.", actions)
                    return
                }
                revokeAllLocked(viewer.id, conn.ip, conn.ua, actions)
            }
            else -> {
                auditLocked(now, viewer.id, "message_rejected", type, conn.ip, conn.ua)
                sendWsErrorLocked(conn.socket, "forbidden", type, "Pesan tidak diizinkan.", actions)
            }
        }
    }

    // ---------- Internal helpers ----------

    private sealed interface AuthResult {
        data class Ok(val viewer: LocalPersistence.StoredViewer) : AuthResult
        data class Fail(val code: String, val message: String) : AuthResult
    }

    private fun authenticateHeader(authHeader: String?, ip: String, ua: String): AuthResult = synchronized(lock) {
        if (authHeader == null || !authHeader.startsWith("Bearer ", ignoreCase = true)) {
            auditLocked(isoNow(), "", "auth_failed", "missing_bearer", ip, ua)
            return@synchronized AuthResult.Fail("unauthorized", "Token diperlukan.")
        }
        verifyTokenLocked(authHeader.substring(7).trim(), ip, ua)
    }

    private fun verifyTokenLocked(token: String, ip: String, ua: String): AuthResult {
        val parts = token.split('.')
        if (parts.size != 3 || parts[0] != "nw1" || !parts[1].startsWith("dev_") || parts[2].length < 32) {
            auditLocked(isoNow(), "", "auth_failed", "malformed", ip, ua)
            return AuthResult.Fail("unauthorized", "Token tidak valid.")
        }
        val viewer = viewers[parts[1]]
        if (viewer == null) {
            auditLocked(isoNow(), "", "auth_failed", "unknown", ip, ua)
            return AuthResult.Fail("unauthorized", "Token tidak dikenali.")
        }
        if (!MessageDigest.isEqual(viewer.tokenHash, sha256(parts[2]))) {
            auditLocked(isoNow(), viewer.id, "auth_failed", "mismatch", ip, ua)
            return AuthResult.Fail("unauthorized", "Token tidak valid.")
        }
        if (viewer.revokedAt != null) {
            auditLocked(isoNow(), viewer.id, "auth_failed", "revoked", ip, ua)
            return AuthResult.Fail("session_revoked", "Sesi perangkat ini sudah dicabut.")
        }
        return AuthResult.Ok(viewer)
    }

    private fun revokeOneLocked(
        byId: String,
        targetId: String,
        ip: String,
        ua: String,
        actions: MutableList<Action>,
    ): Boolean {
        val target = viewers[targetId] ?: return false
        if (target.revokedAt != null) return false
        val now = isoNow()
        viewers[targetId] = target.copy(revokedAt = now)
        persistence.revokeViewer(targetId, now)
        auditLocked(now, targetId, "session_revoked", "by=$byId", ip, ua)
        viewerConn.remove(targetId)?.let { c ->
            actions += Action.Send(c.socket, JSONObject().put("type", "revoked").put("by", byId).toString())
            actions += Action.Close(c.socket, Protocol.CLOSE_REVOKED, "session_revoked")
        }
        if (watching.remove(targetId)) {
            val last = watching.isEmpty()
            auditLocked(now, targetId, "watch_stopped", Protocol.REASON_REVOKED, ip, ua)
            if (last) {
                auditLocked(now, cameraId, "stream_stopped", streamDetailLocked(), ip, ua)
                streamStartedAtMs = null
            }
            actions += Action.ToCamera(ServerMessage.StreamStop(targetId, Protocol.REASON_REVOKED, last))
        }
        broadcastStateLocked(actions)
        actions += Action.DevicesChanged
        return true
    }

    private fun revokeAllLocked(byId: String, ip: String, ua: String, actions: MutableList<Action>): Int {
        val now = isoNow()
        val count = persistence.revokeAllViewers(now)
        val activeIds = viewers.values.filter { it.revokedAt == null }.map { it.id }
        activeIds.forEach { id ->
            viewers[id]?.let { viewers[id] = it.copy(revokedAt = now) }
            auditLocked(now, id, "session_revoked", "by=$byId", ip, ua)
            viewerConn.remove(id)?.let { c ->
                actions += Action.Send(c.socket, JSONObject().put("type", "revoked").put("by", byId).toString())
                actions += Action.Close(c.socket, Protocol.CLOSE_REVOKED, "session_revoked")
            }
        }
        if (watching.isNotEmpty()) {
            val list = watching.toList()
            watching.clear()
            list.forEachIndexed { idx, vid ->
                auditLocked(now, vid, "watch_stopped", Protocol.REASON_REVOKED, ip, ua)
                actions += Action.ToCamera(ServerMessage.StreamStop(vid, Protocol.REASON_REVOKED, idx == list.lastIndex))
            }
            auditLocked(now, cameraId, "stream_stopped", streamDetailLocked(), ip, ua)
            streamStartedAtMs = null
        }
        actions += Action.DevicesChanged
        return maxOf(count, activeIds.size)
    }

    private fun broadcastStateLocked(actions: MutableList<Action>) {
        val onlineCount = viewerConn.size
        val watchCount = watching.size
        for ((vid, conn) in viewerConn) {
            val state = JSONObject()
                .put("camera_online", cameraOnline)
                .put("watching", watchCount)
                .put("limit", Protocol.MAX_VIEWERS)
                .put("viewers_online", onlineCount)
                .put("you_watching", watching.contains(vid))
            actions += Action.Send(conn.socket, JSONObject().put("type", "state").put("state", state).toString())
        }
    }

    private fun sendWsErrorLocked(
        socket: ViewerSocket,
        code: String,
        requestType: String,
        message: String,
        actions: MutableList<Action>,
    ) {
        actions += Action.Send(
            socket,
            JSONObject()
                .put("type", "error")
                .put("code", code)
                .put("request_type", requestType)
                .put("message", message)
                .toString(),
        )
    }

    private fun checkRateLimitLocked(ip: String, nowMs: Long): Long? {
        val q = failBuckets[ip] ?: return null
        while (q.isNotEmpty() && nowMs - q.first() >= RATE_WINDOW_MS) q.removeFirst()
        if (q.size < RATE_MAX_FAILS) return null
        val waitMs = RATE_WINDOW_MS - (nowMs - q.first())
        return ((waitMs + 999) / 1000).coerceAtLeast(1)
    }

    private fun recordFailureLocked(ip: String, nowMs: Long) {
        val q = failBuckets.getOrPut(ip) { ArrayDeque() }
        while (q.isNotEmpty() && nowMs - q.first() >= RATE_WINDOW_MS) q.removeFirst()
        q.addLast(nowMs)
    }

    private fun auditLocked(at: String, deviceId: String, event: String, detail: String, ip: String, ua: String) {
        persistence.appendAudit(at, deviceId, event, detail.take(120), ip.take(64), ua.take(120))
    }

    private fun streamDetailLocked(): String {
        val start = streamStartedAtMs ?: return ""
        val secs = ((clock() - start) / 1000L).coerceAtLeast(0)
        return "duration=${secs}s"
    }

    private fun runActions(actions: List<Action>) {
        for (a in actions) {
            when (a) {
                is Action.Send -> runCatching { a.socket.sendText(a.text) }
                is Action.Close -> runCatching { a.socket.close(a.code, a.reason) }
                is Action.ToCamera -> bridge.onCameraMessage(a.message)
                Action.DevicesChanged -> bridge.onDevicesChanged()
            }
        }
    }

    private fun parseJsonObject(text: String): JSONObject? {
        val trimmed = text.trim()
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null
        return runCatching { JSONObject(trimmed) }.getOrNull()
    }

    private fun nextUniqueCode(): String {
        val used = synchronized(lock) { pairings.values.filter { !it.used }.map { it.code }.toSet() }
        repeat(32) {
            val c = "%06d".format(random.nextInt(1_000_000))
            if (c !in used) return c
        }
        return "%06d".format(random.nextInt(1_000_000))
    }

    private fun hex(bytes: Int): String {
        val b = ByteArray(bytes)
        random.nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }

    private fun base64Url(bytes: Int): String {
        val b = ByteArray(bytes)
        random.nextBytes(b)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    }

    private fun sha256(s: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))

    private fun isoNow(): String = iso(clock())

    companion object {
        private const val RATE_MAX_FAILS = 5
        private const val RATE_WINDOW_MS = 5 * 60 * 1000L

        private val ISO_FMT = DateTimeFormatter.ISO_INSTANT.withZone(ZoneOffset.UTC)

        fun iso(ms: Long): String = ISO_FMT.format(Instant.ofEpochMilli(ms))

        fun newId(prefix: String, random: SecureRandom = SecureRandom()): String {
            val b = ByteArray(16)
            random.nextBytes(b)
            return prefix + b.joinToString("") { "%02x".format(it) }
        }

        private fun errorJson(code: String, message: String): String =
            JSONObject().put("error", JSONObject().put("code", code).put("message", message)).toString()

        private fun errorReply(status: Int, code: String, message: String): HttpReply =
            HttpReply(status, errorJson(code, message))
    }
}
