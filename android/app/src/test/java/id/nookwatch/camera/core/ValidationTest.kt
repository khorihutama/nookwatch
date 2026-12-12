package id.nookwatch.camera.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ValidationTest {

    @Test
    fun acceptsIceUris() {
        listOf(
            "stun:stun.example.org",
            "stun:stun.example.org:3478",
            "stuns:stun.example.org:5349",
            "turn:turn.example.org",
            "turn:turn.example.org:3478?transport=udp",
            "turns:turn.example.org:5349?transport=tcp",
            "turn:192.0.2.7:3478",
            "turn:[2001:db8::1]:3478",
            "stun:[2001:db8::2]",
        ).forEach { assertEquals(it, Check.Ok, checkIceUri(it)) }
    }

    @Test
    fun rejectsIceUris() {
        listOf(
            "",
            "http://turn.example.org",
            "https:turn.example.org",
            "ws:turn.example.org",
            "turn://turn.example.org",
            "turn: turn.example.org",
            "turn:turn.example.org ",
            "turn:user@turn.example.org",
            "turn:turn.example.org/path",
            "turn:turn.example.org:",
            "turn:turn.example.org:0",
            "turn:turn.example.org:65536",
            "turn:turn.example.org?transport=sctp",
            "turn:turn.example.org?transport=udp?x",
            "stun:stun.example.org?transport=udp",
            "turn:[2001:db8::1",
            "turn:-bad-.example.org",
            "turn:tûrn.example.org",
            "turn:" + "a".repeat(600),
            "stun",
        ).forEach { assertTrue(it, checkIceUri(it) is Check.Fail) }
    }

    @Test
    fun turnFormDisabledIsAlwaysValid() {
        assertTrue(checkTurnForm(false, "http://nope", "", "").isEmpty)
    }

    @Test
    fun turnFormNeedsUrls() {
        assertNotNull(checkTurnForm(true, "", "u", "p").urls)
        assertNotNull(checkTurnForm(true, " , ", "u", "p").urls)
        assertNotNull(checkTurnForm(true, "turn:turn.example.org, http://x", "u", "p").urls)
    }

    @Test
    fun credentialsOnlyRequiredForTurn() {
        assertTrue(checkTurnForm(true, "stun:stun.example.org, stuns:stun.example.org:5349", "", "").isEmpty)

        val missing = checkTurnForm(true, "stun:stun.example.org, turns:turn.example.org:5349", "", "")
        assertNull(missing.urls)
        assertNotNull(missing.username)
        assertNotNull(missing.credential)

        assertNotNull(checkTurnForm(true, "turn:turn.example.org", "   ", "secret").username)
        assertNotNull(checkTurnForm(true, "turn:turn.example.org", "user", "").credential)
        assertTrue(checkTurnForm(true, "turn:turn.example.org:3478", "user", "secret").isEmpty)
    }

    @Test
    fun acceptsSignalingUrls() {
        val ok = mapOf(
            "https://signal.example.com" to "https://signal.example.com",
            "https://signal.example.com/" to "https://signal.example.com",
            "  https://signal.example.com  " to "https://signal.example.com",
            "wss://signal.example.com:8443" to "https://signal.example.com:8443",
            "HTTPS://Signal.Example.COM" to "https://signal.example.com",
            "http://127.0.0.1:8080" to "http://127.0.0.1:8080",
            "ws://localhost:8080" to "http://localhost:8080",
            "http://[::1]:8080" to "http://[::1]:8080",
        )
        ok.forEach { (raw, origin) -> assertEquals(raw, OriginCheck.Ok(origin), checkSignalingUrl(raw)) }
    }

    @Test
    fun rejectsSignalingUrls() {
        listOf(
            "",
            "   ",
            "http://signal.example.com",
            "ws://signal.example.com",
            "http://192.0.2.10:8080",
            "ftp://signal.example.com",
            "stun:signal.example.com",
            "signal.example.com",
            "https://signal example.com",
            "https://signal.example.com /",
            "https://user:pw@signal.example.com",
            "https://signal.example.com/api",
            "https://signal.example.com?x=1",
            "https://signal.example.com#x",
            "https://",
        ).forEach { assertTrue("'$it'", checkSignalingUrl(it) is OriginCheck.Fail) }
    }

    @Test
    fun wsUrlKeepsTls() {
        assertEquals("wss://signal.example.com/api/v1/ws", wsUrl("https://signal.example.com"))
        assertEquals("ws://127.0.0.1:8080/api/v1/ws", wsUrl("http://127.0.0.1:8080"))
    }

    @Test
    fun names() {
        assertEquals(NameCheck.Ok("Kamar bayi"), checkName("  Kamar bayi "))
        assertEquals(NameCheck.Ok("a".repeat(40)), checkName("a".repeat(40)))
        assertTrue(checkName("") is NameCheck.Fail)
        assertTrue(checkName("a".repeat(41)) is NameCheck.Fail)
        assertTrue(checkName("HP\u0000kamera") is NameCheck.Fail)
        assertTrue(checkName("HP‮kamera") is NameCheck.Fail)
        // 40 emoji are 40 characters, not 80 UTF-16 units.
        assertTrue(checkName("👶".repeat(40)) is NameCheck.Ok)
    }

    @Test
    fun enrollToken() {
        assertNull(checkEnrollToken(""))
        assertNull(checkEnrollToken("x".repeat(24)))
        assertNotNull(checkEnrollToken("short"))
        assertNotNull(checkEnrollToken("x".repeat(257)))
        assertNotNull(checkEnrollToken("x".repeat(20) + " abcd"))
    }
}
