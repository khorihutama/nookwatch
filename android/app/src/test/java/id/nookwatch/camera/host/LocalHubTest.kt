package id.nookwatch.camera.host

import id.nookwatch.camera.core.Messages
import id.nookwatch.camera.core.Protocol
import id.nookwatch.camera.core.ServerMessage
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalHubTest {

    private class FakeSocket : ViewerSocket {
        val sent = mutableListOf<String>()
        var closeCode: Int? = null
        var closeReason: String? = null

        override fun sendText(text: String): Boolean {
            sent += text
            return true
        }

        override fun close(code: Int, reason: String) {
            closeCode = code
            closeReason = reason
        }
    }

    private fun newHub(
        roomId: String = "room_" + "11".repeat(16),
        persistence: InMemoryPersistence = InMemoryPersistence(),
        clock: () -> Long = { 1_700_000_000_000L },
    ): Triple<LocalHub, InMemoryPersistence, MutableList<ServerMessage>> {
        val camMsgs = mutableListOf<ServerMessage>()
        val hub = LocalHub(
            roomId = roomId,
            roomName = "Kamar bayi",
            cameraId = "dev_" + "aa".repeat(16),
            cameraName = "HP kamera",
            cameraCreatedAt = LocalHub.iso(1_700_000_000_000L),
            persistence = persistence,
            bridge = object : CameraBridge {
                override fun onCameraMessage(message: ServerMessage) {
                    camMsgs += message
                }
            },
            clock = clock,
        )
        return Triple(hub, persistence, camMsgs)
    }

    @Test
    fun pairingSingleUseAndExpiry() {
        var now = 1_700_000_000_000L
        val (hub, db, _) = newHub(clock = { now })

        val p1 = hub.openPairing("http://192.0.2.20:8080")
        assertTrue(p1.qrUri.startsWith("http://192.0.2.20:8080/#pair=v1&id=${p1.pairingId}&k="))
        assertEquals(6, p1.code.length)

        // Redeem once by 6-digit code -> 201
        val r1 = hub.handleRest("POST", "/api/v1/pairings/redeem", emptyMap(), null, """{"code":"${p1.code}","device_name":"HP Ibu"}""", "192.0.2.5", "ua")
        assertEquals(201, r1.status)
        val token = JSONObject(r1.body).getString("token")
        assertTrue(token.startsWith("nw1.dev_"))

        // Replay same code -> 410 pairing_used
        val replay = hub.handleRest("POST", "/api/v1/pairings/redeem", emptyMap(), null, """{"code":"${p1.code}","device_name":"HP Lain"}""", "192.0.2.6", "ua")
        assertEquals(410, replay.status)
        assertEquals("pairing_used", JSONObject(replay.body).getJSONObject("error").getString("code"))

        // Expired pairing -> 410 pairing_expired
        val p2 = hub.openPairing()
        assertTrue(p2.qrUri.startsWith("nookwatch://pair?v=1&id=${p2.pairingId}&k="))
        now += 121_000L
        val exp = hub.handleRest("POST", "/api/v1/pairings/redeem", emptyMap(), null, """{"code":"${p2.code}","device_name":"HP Ayah"}""", "192.0.2.7", "ua")
        assertEquals(410, exp.status)
        assertEquals("pairing_expired", JSONObject(exp.body).getJSONObject("error").getString("code"))

        // Plaintext token and pairing code never appear in audit log.
        val auditDump = db.recentAudit(50).joinToString("\n") { "${it.event}:${it.detail}" }
        assertFalse(auditDump.contains(token))
        assertFalse(auditDump.contains(p1.code))
    }

    @Test
    fun rateLimitBlocksAfterFiveFailures() {
        val (hub, _, _) = newHub()
        hub.openPairing()
        repeat(5) {
            val r = hub.handleRest("POST", "/api/v1/pairings/redeem", emptyMap(), null, """{"code":"000000","device_name":"Test"}""", "192.0.2.9", "ua")
            assertEquals(400, r.status)
        }
        val blocked = hub.handleRest("POST", "/api/v1/pairings/redeem", emptyMap(), null, """{"code":"000000","device_name":"Test"}""", "192.0.2.9", "ua")
        assertEquals(429, blocked.status)
        assertTrue(blocked.headers.containsKey("Retry-After"))
    }

    @Test
    fun twoViewersAllowedThirdRefusedAndRevokeStopsCamera() {
        val (hub, _, camMsgs) = newHub()

        fun pairAndConnect(name: String, connId: String): Pair<String, FakeSocket> {
            val p = hub.openPairing()
            val r = hub.handleRest("POST", "/api/v1/pairings/redeem", emptyMap(), null, """{"code":"${p.code}","device_name":"$name"}""", "192.0.2.10", "ua")
            val tok = JSONObject(r.body).getString("token")
            val sock = FakeSocket()
            hub.onWsOpen(connId, sock, "192.0.2.10", "ua")
            hub.onWsText(connId, """{"type":"auth","token":"$tok"}""")
            assertTrue(sock.sent.any { JSONObject(it).optString("type") == "auth_ok" })
            return tok to sock
        }

        val (tok1, s1) = pairAndConnect("Viewer 1", "c1")
        val (_, s2) = pairAndConnect("Viewer 2", "c2")
        val (_, s3) = pairAndConnect("Viewer 3", "c3")

        // Viewer 1 starts -> camera gets StreamStart(first = true)
        hub.onWsText("c1", """{"type":"watch_start"}""")
        val start1 = camMsgs.last() as ServerMessage.StreamStart
        assertTrue(start1.first)

        // Camera sends offer -> relayed to Viewer 1
        hub.sendFromCamera("""{"type":"offer","to":"${start1.viewerId}","sdp":"v=0-offer"}""")
        assertTrue(s1.sent.any { JSONObject(it).optString("type") == "offer" })

        // Viewer 2 starts -> camera gets StreamStart(first = false)
        hub.onWsText("c2", """{"type":"watch_start"}""")
        val start2 = camMsgs.last() as ServerMessage.StreamStart
        assertFalse(start2.first)

        // Viewer 3 refused -> viewer_limit_reached
        hub.onWsText("c3", """{"type":"watch_start"}""")
        assertTrue(s3.sent.any { JSONObject(it).optString("code") == "viewer_limit_reached" })

        // Revoke all from camera -> sends session_revoked (NW2-I2), closes sockets with 4403, stops camera
        val revoked = hub.revokeAllFromCamera()
        assertEquals(3, revoked)
        assertTrue(s1.sent.any { JSONObject(it).optString("type") == "session_revoked" })
        assertTrue(s2.sent.any { JSONObject(it).optString("type") == "session_revoked" })
        assertTrue(s3.sent.any { JSONObject(it).optString("type") == "session_revoked" })
        assertEquals(4403, s1.closeCode)
        assertEquals(4403, s2.closeCode)
        assertEquals(4403, s3.closeCode)
        val stopLast = camMsgs.last() as ServerMessage.StreamStop
        assertTrue(stopLast.last)

        // Revoked token rejected with 401 session_revoked on REST
        val me = hub.handleRest("GET", "/api/v1/me", emptyMap(), "Bearer $tok1", "", "192.0.2.10", "ua")
        assertEquals(401, me.status)
        assertEquals("session_revoked", JSONObject(me.body).getJSONObject("error").getString("code"))
    }

    @Test
    fun authFailuresRateLimitedAndAuditWritesThrottled() {
        val (hub, db, _) = newHub()
        val ip = "192.0.2.30"

        // 10 auth failures -> 401; next 20 -> 429 with Retry-After
        repeat(10) {
            val r = hub.handleRest("GET", "/api/v1/me", emptyMap(), null, "", ip, "ua")
            assertEquals(401, r.status)
        }
        repeat(20) {
            val r = hub.handleRest("GET", "/api/v1/me", emptyMap(), null, "", ip, "ua")
            assertEquals(429, r.status)
            assertTrue(r.headers.containsKey("Retry-After"))
        }

        // WS handshake from the blocked IP is also rejected with Retry-After.
        assertNotNull(hub.allowWsHandshake(ip, "ua"))

        // Append-only audit log must cap auth_failed and rate_limited to 1 row each per IP/min.
        val events = db.recentAudit(200)
        assertEquals(1, events.count { it.event == "auth_failed" })
        assertEquals(1, events.count { it.event == "rate_limited" })

        // Repeated blocked redeem requests also cap rate_limited audit rows to 1 per IP/min.
        val ip2 = "192.0.2.31"
        hub.openPairing()
        repeat(5) {
            assertEquals(400, hub.handleRest("POST", "/api/v1/pairings/redeem", emptyMap(), null, """{"code":"000000","device_name":"T"}""", ip2, "ua").status)
        }
        repeat(15) {
            assertEquals(429, hub.handleRest("POST", "/api/v1/pairings/redeem", emptyMap(), null, """{"code":"000000","device_name":"T"}""", ip2, "ua").status)
        }
        val ip2RateRows = db.recentAudit(200).count { it.event == "rate_limited" && it.detail == "redeem" }
        assertEquals(1, ip2RateRows)
    }

    @Test
    fun globalRedeemFailureCapAndBoundedRateBuckets() {
        val (hub, _, _) = newHub()
        hub.openPairing()

        // Spend the 100 global redeem failures across distinct IPs (4 failures each across 25 IPs).
        for (i in 0 until 25) {
            val ip = "192.0.2.${50 + i}"
            repeat(4) {
                val r = hub.handleRest("POST", "/api/v1/pairings/redeem", emptyMap(), null, """{"code":"000000","device_name":"T"}""", ip, "ua")
                assertEquals(400, r.status)
            }
        }
        // A brand-new IP must now be blocked by the global cap.
        val blockedGlobal = hub.handleRest("POST", "/api/v1/pairings/redeem", emptyMap(), null, """{"code":"000000","device_name":"T"}""", "198.51.100.1", "ua")
        assertEquals(429, blockedGlobal.status)

        // Flooding > MAX_RATE_KEYS unique IPs into wsHandshakes caps map size and fails closed.
        var denied = 0
        for (i in 0 until LocalHub.MAX_RATE_KEYS + 64) {
            val ip = "198.51.${i / 250}.${(i % 250) + 1}"
            if (hub.allowWsHandshake(ip, "ua") != null) denied++
        }
        assertTrue("rate bucket map capped", hub.rateBucketCountForTest() <= LocalHub.MAX_RATE_KEYS)
        assertTrue("overflow IPs fail closed", denied >= 64)
    }

    @Test
    fun roomIsolationPreventsOldRoomViewersFromAccessingNewRoom() {
        val sharedDb = InMemoryPersistence()
        val (hub1, _, _) = newHub(roomId = "room_" + "11".repeat(16), persistence = sharedDb)
        val p = hub1.openPairing()
        val redeem = hub1.handleRest("POST", "/api/v1/pairings/redeem", emptyMap(), null, """{"code":"${p.code}","device_name":"Viewer Lama"}""", "192.0.2.40", "ua")
        assertEquals(201, redeem.status)
        val oldToken = JSONObject(redeem.body).getString("token")
        assertEquals(200, hub1.handleRest("GET", "/api/v1/me", emptyMap(), "Bearer $oldToken", "", "192.0.2.40", "ua").status)

        // New room on the same SQLite/persistence store must not accept viewers from the old room.
        val (hub2, _, _) = newHub(roomId = "room_" + "22".repeat(16), persistence = sharedDb)
        assertEquals(1, hub2.devicesForCamera().size) // camera only
        val meNew = hub2.handleRest("GET", "/api/v1/me", emptyMap(), "Bearer $oldToken", "", "192.0.2.40", "ua")
        assertEquals(401, meNew.status)

        val sock = FakeSocket()
        hub2.onWsOpen("old_c", sock, "192.0.2.40", "ua")
        hub2.onWsText("old_c", """{"type":"auth","token":"$oldToken"}""")
        assertEquals(Protocol.CLOSE_UNAUTHORIZED, sock.closeCode)
    }

    @Test
    fun sdpAnswerValidationRevokeOneEventAndPairingPruning() {
        var now = 1_700_000_000_000L
        val (hub, _, camMsgs) = newHub(clock = { now })

        // Open multiple pairings and advance time -> expired/used entries are pruned.
        repeat(5) {
            hub.openPairing()
            now += 130_000L
        }
        assertEquals(1, hub.activePairingCountForTest())

        // Pair two viewers so viewer 2 can revoke viewer 1 and verify single-revoke event name.
        val p1 = hub.openPairing()
        val tok1 = JSONObject(hub.handleRest("POST", "/api/v1/pairings/redeem", emptyMap(), null, """{"code":"${p1.code}","device_name":"V1"}""", "192.0.2.60", "ua").body).getString("token")
        val p2 = hub.openPairing()
        val r2 = JSONObject(hub.handleRest("POST", "/api/v1/pairings/redeem", emptyMap(), null, """{"code":"${p2.code}","device_name":"V2"}""", "192.0.2.61", "ua").body)
        val tok2 = r2.getString("token")

        val s1 = FakeSocket()
        hub.onWsOpen("c1", s1, "192.0.2.60", "ua")
        hub.onWsText("c1", """{"type":"auth","token":"$tok1"}""")
        hub.onWsText("c1", """{"type":"watch_start"}""")
        val v1Id = (camMsgs.last() as ServerMessage.StreamStart).viewerId

        // Invalid SDP (missing v=0) and oversized SDP (> 32 KiB) must be rejected.
        hub.onWsText("c1", """{"type":"answer","sdp":"not-sdp"}""")
        assertTrue(s1.sent.last().contains("bad_request"))
        val bigSdp = "v=0\r\n" + "a".repeat(LocalHub.MAX_SDP_BYTES + 1)
        hub.onWsText("c1", JSONObject().put("type", "answer").put("sdp", bigSdp).toString())
        assertTrue(s1.sent.last().contains("bad_request"))
        assertFalse(camMsgs.any { it is ServerMessage.Answer })

        // Valid SDP passes through.
        hub.onWsText("c1", """{"type":"answer","sdp":"v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\n"}""")
        assertTrue(camMsgs.last() is ServerMessage.Answer)

        // Single revoke sends "session_revoked" (NW2-I2).
        val revRes = hub.handleRest("DELETE", "/api/v1/devices/$v1Id", emptyMap(), "Bearer $tok2", "", "192.0.2.61", "ua")
        assertEquals(200, revRes.status)
        assertTrue(s1.sent.any { JSONObject(it).optString("type") == "session_revoked" })
        assertEquals(Protocol.CLOSE_REVOKED, s1.closeCode)
    }

    @Test
    fun cameraSwitchAndFacingFlowInLocalHub() {
        val (hub, db, camMsgs) = newHub()
        val p = hub.openPairing()
        val tok = JSONObject(
            hub.handleRest("POST", "/api/v1/pairings/redeem", emptyMap(), null, """{"code":"${p.code}","device_name":"Viewer A"}""", "192.0.2.70", "ua").body,
        ).getString("token")

        val sock = FakeSocket()
        hub.onWsOpen("c1", sock, "192.0.2.70", "ua")
        hub.onWsText("c1", """{"type":"auth","token":"$tok"}""")

        // Not watching -> not_watching error.
        hub.onWsText("c1", """{"type":"camera_switch"}""")
        assertEquals("not_watching", JSONObject(sock.sent.last()).optString("code"))
        assertFalse(camMsgs.any { it is ServerMessage.CameraSwitch })

        // Unknown field -> bad_message error.
        hub.onWsText("c1", """{"type":"camera_switch","extra":1}""")
        assertEquals("bad_message", JSONObject(sock.sent.last()).optString("code"))

        // Camera reports back facing -> viewer receives state with camera_facing=back.
        hub.sendFromCamera(Messages.cameraFacing(Protocol.FACING_BACK))
        val stateBack = JSONObject(sock.sent.last()).getJSONObject("state")
        assertEquals("back", stateBack.optString("camera_facing"))

        // Viewer starts watching -> camera_switch forwarded to camera + audited.
        hub.onWsText("c1", """{"type":"watch_start"}""")
        val vId = (camMsgs.last() as ServerMessage.StreamStart).viewerId
        hub.onWsText("c1", """{"type":"camera_switch"}""")
        val sw = camMsgs.last() as ServerMessage.CameraSwitch
        assertEquals(vId, sw.from)
        assertTrue(db.recentAudit(50).any { it.event == "camera_switch" && it.detail == "Viewer A" })

        // Camera confirms switch to front -> broadcast state updated.
        hub.sendFromCamera(Messages.cameraFacing(Protocol.FACING_FRONT))
        val stateFront = JSONObject(sock.sent.last()).getJSONObject("state")
        assertEquals("front", stateFront.optString("camera_facing"))

        // Camera offline -> camera_facing cleared and camera_switch refused with camera_offline.
        hub.setCameraOnline(false)
        val stateOff = JSONObject(sock.sent.last()).getJSONObject("state")
        assertFalse(stateOff.has("camera_facing"))
        hub.onWsText("c1", """{"type":"camera_switch"}""")
        assertEquals("camera_offline", JSONObject(sock.sent.last()).optString("code"))
    }
}
