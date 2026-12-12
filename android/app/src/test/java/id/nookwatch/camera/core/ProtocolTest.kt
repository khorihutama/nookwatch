package id.nookwatch.camera.core

import id.nookwatch.camera.support.keyNames
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {

    private fun keys(json: String): Set<String> = JSONObject(json).keyNames()

    @Test
    fun authCarriesTokenInFirstMessageOnly() {
        val m = JSONObject(Messages.auth("nw1.dev_abc.secret"))
        assertEquals(setOf("type", "token"), m.keyNames())
        assertEquals("auth", m.getString("type"))
        assertEquals("nw1.dev_abc.secret", m.getString("token"))
    }

    @Test
    fun pingShape() {
        assertEquals(setOf("type"), keys(Messages.ping()))
        assertEquals("ping", JSONObject(Messages.ping()).getString("type"))
    }

    @Test
    fun cameraFacingShapeAndValidation() {
        val back = JSONObject(Messages.cameraFacing(Protocol.FACING_BACK))
        assertEquals(setOf("type", "facing"), back.keyNames())
        assertEquals("camera_facing", back.getString("type"))
        assertEquals("back", back.getString("facing"))

        val front = JSONObject(Messages.cameraFacing(Protocol.FACING_FRONT))
        assertEquals("front", front.getString("facing"))

        val bad = runCatching { Messages.cameraFacing("side") }.exceptionOrNull()
        assertTrue(bad is IllegalArgumentException)
    }

    @Test
    fun offerShape() {
        val m = JSONObject(Messages.offer("dev_v1", "v=0\r\no=- 1 1 IN IP4 0.0.0.0\r\n"))
        assertEquals(setOf("type", "to", "sdp"), m.keyNames())
        assertEquals("offer", m.getString("type"))
        assertEquals("dev_v1", m.getString("to"))
        assertTrue(m.getString("sdp").startsWith("v=0"))
    }

    @Test
    fun iceCandidateShapeMatchesRtcIceCandidateInit() {
        val m = JSONObject(Messages.ice("dev_v1", Candidate("candidate:1 1 udp 2122260223 192.0.2.5 50000 typ host", "0", 0)))
        assertEquals(setOf("type", "to", "candidate"), m.keyNames())
        assertEquals("ice_candidate", m.getString("type"))
        val c = m.getJSONObject("candidate")
        assertEquals(setOf("candidate", "sdpMid", "sdpMLineIndex"), c.keyNames())
        assertEquals("0", c.getString("sdpMid"))
        assertEquals(0, c.getInt("sdpMLineIndex"))

        // End of candidates: empty candidate, optional fields left out.
        val end = JSONObject(Messages.ice("dev_v1", Candidate("", null, null))).getJSONObject("candidate")
        assertEquals(setOf("candidate"), end.keyNames())
        assertEquals("", end.getString("candidate"))
    }

    @Test
    fun parsesServerMessages() {
        assertEquals(
            ServerMessage.AuthOk("dev_c", "camera", "HP kamera", "room_1"),
            Messages.parse("""{"type":"auth_ok","device":{"id":"dev_c","role":"camera","name":"HP kamera","room_id":"room_1"}}"""),
        )
        assertEquals(
            ServerMessage.State(true, 1, 2, 2, null),
            Messages.parse("""{"type":"state","state":{"camera_online":true,"watching":1,"limit":2,"viewers_online":2}}"""),
        )
        assertEquals(
            ServerMessage.State(true, 1, 2, 2, "front"),
            Messages.parse("""{"type":"state","state":{"camera_online":true,"watching":1,"limit":2,"viewers_online":2,"camera_facing":"front"}}"""),
        )
        assertEquals(
            ServerMessage.State(true, 1, 2, 2, null),
            Messages.parse("""{"type":"state","state":{"camera_online":true,"watching":1,"limit":2,"viewers_online":2,"camera_facing":"invalid"}}"""),
        )
        assertEquals(
            ServerMessage.CameraSwitch("dev_v1"),
            Messages.parse("""{"type":"camera_switch","from":"dev_v1"}"""),
        )
        assertEquals(
            ServerMessage.StreamStart("dev_v1", "iPhone Ibu", true),
            Messages.parse("""{"type":"stream_start","viewer_id":"dev_v1","viewer_name":"iPhone Ibu","first":true}"""),
        )
        assertEquals(
            ServerMessage.StreamStop("dev_v1", Protocol.REASON_REVOKED, true),
            Messages.parse("""{"type":"stream_stop","viewer_id":"dev_v1","reason":"viewer_revoked","last":true}"""),
        )
        assertEquals(
            ServerMessage.Answer("dev_v1", "v=0\r\n"),
            Messages.parse("""{"type":"answer","from":"dev_v1","sdp":"v=0\r\n"}"""),
        )
        assertEquals(
            ServerMessage.Ice("dev_v1", Candidate("candidate:2", "1", 1)),
            Messages.parse("""{"type":"ice_candidate","from":"dev_v1","candidate":{"candidate":"candidate:2","sdpMid":"1","sdpMLineIndex":1}}"""),
        )
        assertEquals(
            ServerMessage.Ice("dev_v1", Candidate("", null, null)),
            Messages.parse("""{"type":"ice_candidate","from":"dev_v1","candidate":{"candidate":"","sdpMid":null}}"""),
        )
        assertEquals(
            ServerMessage.Error("viewer_limit_reached", "start_stream", "limit"),
            Messages.parse("""{"type":"error","code":"viewer_limit_reached","request_type":"start_stream","message":"limit"}"""),
        )
        assertEquals(ServerMessage.Pong, Messages.parse("""{"type":"pong"}"""))
        assertEquals(ServerMessage.Unknown("camera_online"), Messages.parse("""{"type":"camera_online"}"""))
    }

    @Test
    fun rejectsMalformedFrames() {
        listOf(
            "",
            "not json",
            "[]",
            "{}",
            """{"type":""}""",
            """{"type":"stream_start"}""",
            """{"type":"stream_stop","viewer_id":""}""",
            """{"type":"answer","from":"dev_v1","sdp":"<script>"}""",
            """{"type":"answer","sdp":"v=0"}""",
            """{"type":"ice_candidate","from":"dev_v1"}""",
            """{"type":"auth_ok"}""",
            """{"type":"camera_switch"}""",
            """{"type":"camera_switch","from":""}""",
        ).forEach { assertNull(it, Messages.parse(it)) }
    }

    @Test
    fun closeCodes() {
        assertEquals(4403, Protocol.CLOSE_REVOKED)
        assertTrue(Protocol.CLOSE_REVOKED in Protocol.FINAL_CLOSE_CODES)
        assertTrue(Protocol.CLOSE_UNAUTHORIZED in Protocol.FINAL_CLOSE_CODES)
        assertTrue(Protocol.CLOSE_REPLACED in Protocol.FINAL_CLOSE_CODES)
        assertFalse(Protocol.CLOSE_SLOW in Protocol.FINAL_CLOSE_CODES)
        assertFalse(Protocol.CLOSE_RATE_LIMITED in Protocol.FINAL_CLOSE_CODES)
        assertEquals(2, Protocol.MAX_VIEWERS)
    }

    @Test
    fun registerBodyHasOnlyNames() {
        val b = JSONObject(Payloads.registerBody("Kamar bayi", "HP kamera"))
        assertEquals(setOf("room_name", "device_name"), b.keyNames())
        assertEquals("Kamar bayi", b.getString("room_name"))
    }

    @Test
    fun parsesRestPayloads() {
        assertEquals(
            Registration("dev_c", "room_1", "nw1.dev_c.s3cr3t"),
            Payloads.registration("""{"device_id":"dev_c","room_id":"room_1","token":"nw1.dev_c.s3cr3t"}"""),
        )

        val p = Payloads.pairing(
            """{"pairing_id":"pair_1","code":"482913","secret":"abc","expires_at":"2026-12-12T04:02:00Z","ttl_seconds":120,"qr_uri":"nookwatch://pair?id=pair_1&k=abc&v=1"}""",
            nowMs = 1_000,
        )
        assertEquals(Pairing("pair_1", "482913", 121_000, 120, "nookwatch://pair?id=pair_1&k=abc&v=1"), p)

        val d = Payloads.devices(
            """{"devices":[
              {"id":"dev_c","role":"camera","name":"HP kamera","online":true,"watching":false,"you":true},
              {"id":"dev_v1","role":"viewer","name":"iPhone Ibu","online":true,"watching":true},
              {"id":"dev_v2","role":"viewer","name":"Tablet","online":false,"watching":false,"revoked_at":"2026-12-12T04:00:00Z"},
              {"id":"dev_v3","role":"viewer","name":"Laptop","revoked_at":null}
            ]}""",
        )
        assertEquals(4, d.size)
        assertEquals(DeviceView("dev_v1", "viewer", "iPhone Ibu", online = true, watching = true, revoked = false), d[1])
        assertTrue(d[2].revoked)
        assertFalse(d[3].revoked)

        assertEquals(3, Payloads.revoked("""{"revoked":3}"""))
        assertEquals("session_revoked", Payloads.errorCode("""{"error":{"code":"session_revoked","message":"x"}}"""))
        assertNull(Payloads.errorCode("<html>"))
        assertNull(Payloads.errorCode(null))
    }

    @Test
    fun parsesIceConfigAndDropsUnsafeUris() {
        val c = Payloads.iceConfig(
            """{"ice_servers":[
              {"urls":["stun:stun.example.org:3478","http://evil.example"]},
              {"urls":"turn:turn.example.org:3478?transport=udp","username":"1700000000:dev_c","credential":"hmac"},
              {"urls":["javascript:alert(1)"]}
            ],"provider":"coturn-rest","ttl_seconds":3600}""",
        )
        assertEquals("coturn-rest", c.provider)
        assertEquals(3600, c.ttlSeconds)
        assertEquals(
            listOf(
                IceServerSpec(listOf("stun:stun.example.org:3478")),
                IceServerSpec(listOf("turn:turn.example.org:3478?transport=udp"), "1700000000:dev_c", "hmac"),
            ),
            c.servers,
        )
    }

    @Test
    fun icePlanWithoutCustomTurnUsesServerList() {
        val server = listOf(
            IceServerSpec(listOf("stun:stun.example.org")),
            IceServerSpec(listOf("turn:turn.example.org"), "u", "p"),
        )
        assertEquals(server, IcePlan.build(server, NetworkSettings()))
        // Saved but switched off: still the server list.
        assertEquals(server, IcePlan.build(server, NetworkSettings(false, "turns:own.example.org", "me", "pw")))
    }

    @Test
    fun icePlanWithCustomTurnKeepsServerStunAndAddsOwnServers() {
        val server = listOf(
            IceServerSpec(listOf("stun:stun.example.org")),
            IceServerSpec(listOf("turn:turn.example.org"), "u", "p"),
        )
        val plan = IcePlan.build(
            server,
            NetworkSettings(true, "stun:own.example.org, turns:own.example.org:5349, http://bad", " me ", "pw"),
        )
        assertEquals(
            listOf(
                IceServerSpec(listOf("stun:stun.example.org")),
                IceServerSpec(listOf("stun:own.example.org")),
                IceServerSpec(listOf("turns:own.example.org:5349"), "me", "pw"),
            ),
            plan,
        )
    }

    @Test
    fun pairingFormat() {
        assertEquals("482 913", PairingFormat.code("482913"))
        assertEquals("12345", PairingFormat.code("12345"))
        assertEquals(105, PairingFormat.secondsLeft(105_000, 0))
        assertEquals(1, PairingFormat.secondsLeft(1_000, 1))
        assertEquals(0, PairingFormat.secondsLeft(1_000, 5_000))
        assertEquals("01:45", PairingFormat.clock(105))
        assertEquals("00:00", PairingFormat.clock(0))
    }
}
