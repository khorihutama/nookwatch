package id.nookwatch.camera.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** Secrets must not reach logs, toString output or protocol messages. */
class RedactionTest {

    private val token = "nw1.dev_c4m3ra.T0kenSecretPart_xyz"
    private val turnUser = "canary-turn-user-7f3a"
    private val turnCred = "canary-turn-cred-9b1c"
    private val net = NetworkSettings(true, "turns:own.example.org:5349", turnUser, turnCred)

    private fun assertClean(s: String) {
        assertFalse(s, s.contains("T0kenSecretPart"))
        assertFalse(s, s.contains(turnUser))
        assertFalse(s, s.contains(turnCred))
    }

    @Test
    fun toStringHidesSecrets() {
        assertClean(CameraSession("https://signal.example.com", token, "dev_c", "room_1", "Kamar", "HP").toString())
        assertClean(net.toString())
        assertClean(IceServerSpec(listOf("turns:own.example.org"), turnUser, turnCred).toString())
        assertClean(IcePlan.build(emptyList(), net).toString())
        assertClean(Registration("dev_c", "room_1", token).toString())
        val p = Pairing("pair_1", "482913", 0, 120, "nookwatch://pair?id=pair_1&k=SECRETK&v=1")
        assertFalse(p.toString().contains("SECRETK"))
        assertFalse(p.toString().contains("482913"))
    }

    @Test
    fun redactRemovesTokensBearerQrSecretAndJsonFields() {
        assertClean(Redact.text("auth with $token failed"))
        assertClean(Redact.text("Authorization: Bearer $token"))
        assertClean(Redact.text("""{"type":"auth","token":"$token"}"""))
        assertClean(Redact.text("""{"username":"$turnUser","credential":"$turnCred"}"""))
        assertEquals(
            "nookwatch://pair?id=pair_1&k=<redacted>&v=1",
            Redact.text("nookwatch://pair?id=pair_1&k=AbC_123-x&v=1"),
        )
        assertEquals("plain text stays", Redact.text("plain text stays"))
    }

    @Test
    fun byoTurnNeverAppearsInAnyOutgoingMessage() {
        // Everything the camera can send over REST or WSS is built from these
        // functions; none of them takes NetworkSettings, and none leaks it.
        val outgoing = listOf(
            Messages.auth(token),
            Messages.ping(),
            Messages.offer("dev_v1", "v=0\r\n"),
            Messages.ice("dev_v1", Candidate("candidate:1 1 udp 1 192.0.2.5 5000 typ relay", "0", 0)),
            Messages.ice("dev_v1", Candidate("", null, null)),
            Payloads.registerBody("Kamar bayi", "HP kamera"),
        )
        outgoing.forEach {
            assertFalse(it, it.contains(turnUser))
            assertFalse(it, it.contains(turnCred))
            assertFalse(it, it.contains("own.example.org"))
        }
    }
}
