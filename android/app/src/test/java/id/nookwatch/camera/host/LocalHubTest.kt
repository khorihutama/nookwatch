package id.nookwatch.camera.host

import id.nookwatch.camera.core.ServerMessage
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    private fun newHub(clock: () -> Long = { 1_700_000_000_000L }): Triple<LocalHub, InMemoryPersistence, MutableList<ServerMessage>> {
        val db = InMemoryPersistence()
        val camMsgs = mutableListOf<ServerMessage>()
        val hub = LocalHub(
            roomId = "room_" + "11".repeat(16),
            roomName = "Kamar bayi",
            cameraId = "dev_" + "aa".repeat(16),
            cameraName = "HP kamera",
            cameraCreatedAt = LocalHub.iso(1_700_000_000_000L),
            persistence = db,
            bridge = object : CameraBridge {
                override fun onCameraMessage(message: ServerMessage) {
                    camMsgs += message
                }
            },
            clock = clock,
        )
        return Triple(hub, db, camMsgs)
    }

    @Test
    fun pairingSingleUseAndExpiry() {
        var now = 1_700_000_000_000L
        val (hub, db, _) = newHub { now }

        val p1 = hub.openPairing("http://192.168.1.20:8080")
        assertTrue(p1.qrUri.startsWith("http://192.168.1.20:8080/#pair=v1&id=${p1.pairingId}&k="))
        assertEquals(6, p1.code.length)

        // Redeem once by 6-digit code -> 201
        val r1 = hub.handleRest("POST", "/api/v1/pairings/redeem", emptyMap(), null, """{"code":"${p1.code}","device_name":"HP Ibu"}""", "192.168.1.5", "ua")
        assertEquals(201, r1.status)
        val token = JSONObject(r1.body).getString("token")
        assertTrue(token.startsWith("nw1.dev_"))

        // Replay same code -> 410 pairing_used
        val replay = hub.handleRest("POST", "/api/v1/pairings/redeem", emptyMap(), null, """{"code":"${p1.code}","device_name":"HP Lain"}""", "192.168.1.6", "ua")
        assertEquals(410, replay.status)
        assertEquals("pairing_used", JSONObject(replay.body).getJSONObject("error").getString("code"))

        // Expired pairing -> 410 pairing_expired
        val p2 = hub.openPairing()
        assertTrue(p2.qrUri.startsWith("nookwatch://pair?v=1&id=${p2.pairingId}&k="))
        now += 121_000L
        val exp = hub.handleRest("POST", "/api/v1/pairings/redeem", emptyMap(), null, """{"code":"${p2.code}","device_name":"HP Ayah"}""", "192.168.1.7", "ua")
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
            val r = hub.handleRest("POST", "/api/v1/pairings/redeem", emptyMap(), null, """{"code":"000000","device_name":"Test"}""", "192.168.1.9", "ua")
            assertEquals(400, r.status)
        }
        val blocked = hub.handleRest("POST", "/api/v1/pairings/redeem", emptyMap(), null, """{"code":"000000","device_name":"Test"}""", "192.168.1.9", "ua")
        assertEquals(429, blocked.status)
        assertTrue(blocked.headers.containsKey("Retry-After"))
    }

    @Test
    fun twoViewersAllowedThirdRefusedAndRevokeStopsCamera() {
        val (hub, _, camMsgs) = newHub()

        fun pairAndConnect(name: String, connId: String): Pair<String, FakeSocket> {
            val p = hub.openPairing()
            val r = hub.handleRest("POST", "/api/v1/pairings/redeem", emptyMap(), null, """{"code":"${p.code}","device_name":"$name"}""", "192.168.1.10", "ua")
            val tok = JSONObject(r.body).getString("token")
            val sock = FakeSocket()
            hub.onWsOpen(connId, sock, "192.168.1.10", "ua")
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

        // Revoke all from camera -> closes sockets with 4403 and sends final StreamStop(last = true)
        val revoked = hub.revokeAllFromCamera()
        assertEquals(3, revoked)
        assertEquals(4403, s1.closeCode)
        assertEquals(4403, s2.closeCode)
        assertEquals(4403, s3.closeCode)
        val stopLast = camMsgs.last() as ServerMessage.StreamStop
        assertTrue(stopLast.last)

        // Revoked token rejected with 401 session_revoked on REST
        val me = hub.handleRest("GET", "/api/v1/me", emptyMap(), "Bearer $tok1", "", "192.168.1.10", "ua")
        assertEquals(401, me.status)
        assertEquals("session_revoked", JSONObject(me.body).getJSONObject("error").getString("code"))
    }
}
