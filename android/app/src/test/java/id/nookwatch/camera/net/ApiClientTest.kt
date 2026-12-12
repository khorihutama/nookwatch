package id.nookwatch.camera.net

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import id.nookwatch.camera.support.keyNames
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class ApiClientTest {

    private lateinit var server: MockWebServer
    private lateinit var origin: String
    private val token = "nw1.dev_c.CameraSecret_123"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        origin = server.url("/").toString().removeSuffix("/")
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun reply(code: Int, body: String) =
        server.enqueue(MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build())

    private fun taken(): RecordedRequest = server.takeRequest(5, TimeUnit.SECONDS) ?: error("no request")

    @Test
    fun registerSendsNamesAndEnrollHeaderWithoutBearer() {
        reply(201, """{"device_id":"dev_c","room_id":"room_1","token":"$token"}""")
        val reg = ApiClient(origin, null).registerCamera("Kamar bayi", "HP kamera", "e".repeat(32))
        assertEquals("dev_c", reg.deviceId)
        assertEquals(token, reg.token)

        val r = taken()
        assertEquals("POST", r.method)
        assertEquals("/api/v1/cameras", r.url.encodedPath)
        assertEquals("e".repeat(32), r.headers["X-Nookwatch-Enroll"])
        assertNull(r.headers["Authorization"])
        assertNull("native app sends no Origin", r.headers["Origin"])
        val body = JSONObject(r.body!!.utf8())
        assertEquals(setOf("room_name", "device_name"), body.keyNames())
    }

    @Test
    fun registerWithoutEnrollTokenOmitsHeader() {
        reply(201, """{"device_id":"dev_c","room_id":"room_1","token":"$token"}""")
        ApiClient(origin, null).registerCamera("Kamar bayi", "HP kamera", null)
        assertNull(taken().headers["X-Nookwatch-Enroll"])
    }

    @Test
    fun authenticatedCallsUseBearerAndTheRightRoutes() {
        reply(201, """{"pairing_id":"pair_1","code":"482913","secret":"s","expires_at":"2026-12-12T04:02:00Z","ttl_seconds":120,"qr_uri":"nookwatch://pair?id=pair_1&k=s&v=1"}""")
        reply(200, """{"devices":[{"id":"dev_v1","role":"viewer","name":"iPhone","online":true,"watching":true}]}""")
        reply(200, """{"revoked":2}""")
        reply(200, """{"ice_servers":[{"urls":["stun:stun.example.org"]}],"provider":"stun-only","ttl_seconds":3600}""")

        val api = ApiClient(origin, token, clock = { 0L })
        assertEquals(120_000L, api.openPairing().expiresAtMs)
        assertEquals("dev_v1", api.devices().single().id)
        assertEquals(2, api.revokeAll())
        assertEquals("stun-only", api.iceConfig().provider)

        val expected = listOf(
            "POST" to "/api/v1/pairings",
            "GET" to "/api/v1/devices",
            "POST" to "/api/v1/devices/revoke-all",
            "GET" to "/api/v1/ice-config",
        )
        for ((method, path) in expected) {
            val r = taken()
            assertEquals(method, r.method)
            assertEquals(path, r.url.encodedPath)
            assertNull("no query string, token never in URL", r.url.query)
            assertEquals("Bearer $token", r.headers["Authorization"])
        }
    }

    @Test
    fun iceConfigIsAPlainGetWithNoBody() {
        reply(200, """{"ice_servers":[],"provider":"stun-only","ttl_seconds":3600}""")
        ApiClient(origin, token).iceConfig()
        val r = taken()
        assertEquals("GET", r.method)
        assertTrue((r.body?.size ?: 0) == 0)
    }

    @Test
    fun errorsCarryStatusAndCode() {
        reply(401, """{"error":{"code":"session_revoked","message":"revoked"}}""")
        try {
            ApiClient(origin, token).devices()
            fail("expected ApiException")
        } catch (e: ApiException) {
            assertEquals(401, e.status)
            assertEquals("session_revoked", e.code)
            assertFalse(describe(e).contains(token))
        }
    }

    @Test
    fun redirectsAreNotFollowed() {
        server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "http://192.0.2.9/").build())
        try {
            ApiClient(origin, token).devices()
            fail("expected ApiException")
        } catch (e: ApiException) {
            assertEquals(302, e.status)
        }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun networkFailureIsStatusZero() {
        val dead = origin
        server.close()
        try {
            ApiClient(dead, token).devices()
            fail("expected ApiException")
        } catch (e: ApiException) {
            assertEquals(0, e.status)
            assertEquals("Unable to reach server. Check your network and server URL.", describe(e))
        }
    }

    @Test
    fun noTokenMeansNoAuthenticatedCall() {
        try {
            ApiClient(origin, null).devices()
            fail("expected ApiException")
        } catch (e: ApiException) {
            assertEquals(401, e.status)
        }
        assertEquals(0, server.requestCount)
    }
}
