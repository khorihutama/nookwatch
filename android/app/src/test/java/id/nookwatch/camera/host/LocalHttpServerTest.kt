package id.nookwatch.camera.host

import id.nookwatch.camera.core.Protocol
import id.nookwatch.camera.core.ServerMessage
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LocalHttpServerTest {

    private fun testAssets(): StaticAssets = StaticAssets { path ->
        when (path) {
            "index.html" -> StaticAssets.Asset("<!doctype html><title>Nookwatch</title>".toByteArray(), "text/html; charset=utf-8")
            "assets/app.js" -> StaticAssets.Asset("console.log('ok')".toByteArray(), "application/javascript; charset=utf-8")
            else -> null
        }
    }

    private fun newHub(onCam: (ServerMessage) -> Unit = {}): LocalHub = LocalHub(
        roomId = "room_" + "22".repeat(16),
        roomName = "Kamar",
        cameraId = "dev_" + "bb".repeat(16),
        cameraName = "Kamera",
        cameraCreatedAt = LocalHub.iso(1_700_000_000_000L),
        persistence = InMemoryPersistence(),
        bridge = object : CameraBridge {
            override fun onCameraMessage(message: ServerMessage) = onCam(message)
        },
    )

    private fun writeMaskedFrame(out: OutputStream, opcode: Int, payload: ByteArray, fin: Boolean = true) {
        val mask = byteArrayOf(0x12, 0x34, 0x56, 0x78)
        val header = ByteArrayOutputStream()
        header.write((if (fin) 0x80 else 0x00) or (opcode and 0x0F))
        when {
            payload.size <= 125 -> header.write(0x80 or payload.size)
            else -> {
                header.write(0x80 or 126)
                header.write((payload.size shr 8) and 0xFF)
                header.write(payload.size and 0xFF)
            }
        }
        header.write(mask)
        val masked = ByteArray(payload.size) { i -> (payload[i].toInt() xor mask[i and 3].toInt()).toByte() }
        out.write(header.toByteArray())
        out.write(masked)
        out.flush()
    }

    private fun readServerFrame(input: InputStream): Pair<Int, ByteArray> {
        val b0 = input.read()
        val b1 = input.read()
        assertTrue("expected frame byte", b0 >= 0 && b1 >= 0)
        val opcode = b0 and 0x0F
        var len = b1 and 0x7F
        if (len == 126) {
            len = (input.read() shl 8) or input.read()
        }
        val payload = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = input.read(payload, off, len - off)
            assertTrue("unexpected EOF", n > 0)
            off += n
        }
        return opcode to payload
    }

    private fun readHttpHeaders(input: BufferedInputStream): String {
        val out = ByteArrayOutputStream()
        var state = 0
        while (true) {
            val b = input.read()
            if (b < 0) break
            out.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> break
                else -> 0
            }
        }
        return out.toString("ISO-8859-1")
    }

    private fun rawHttp(port: Int, request: String): String {
        Socket("127.0.0.1", port).use { s ->
            s.soTimeout = 3000
            s.getOutputStream().write(request.toByteArray(Charsets.ISO_8859_1))
            s.getOutputStream().flush()
            return s.getInputStream().readBytes().toString(Charsets.UTF_8)
        }
    }

    @Test
    fun servesStaticPwaRestAndRealWebSocketSignaling() {
        val camMsgs = mutableListOf<ServerMessage>()
        val startLatch = CountDownLatch(1)
        val stopLatch = CountDownLatch(1)
        val hub = newHub { message ->
            camMsgs += message
            if (message is ServerMessage.StreamStart) startLatch.countDown()
            if (message is ServerMessage.StreamStop && message.last) stopLatch.countDown()
        }
        val server = LocalHttpServer(hub, testAssets(), InetAddress.getByName("127.0.0.1"), preferredPort = 0)
        val port = server.start()
        val client = OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build()
        try {
            val base = "http://127.0.0.1:$port"

            // 1. Static HTML & healthz + security headers (NW2-L1)
            client.newCall(Request.Builder().url("$base/").get().build()).execute().use { res ->
                assertEquals(200, res.code)
                assertTrue(res.body.string().contains("Nookwatch"))
                val csp = res.header("Content-Security-Policy") ?: ""
                assertTrue(csp.contains("script-src 'self'"))
                assertTrue(csp.contains("object-src 'none'"))
                assertTrue(csp.contains("frame-ancestors 'none'"))
                assertEquals("same-origin", res.header("Cross-Origin-Opener-Policy"))
                assertTrue((res.header("Permissions-Policy") ?: "").contains("camera=(self)"))
            }
            client.newCall(Request.Builder().url("$base/healthz").get().build()).execute().use { res ->
                assertEquals(200, res.code)
                assertEquals("ok", JSONObject(res.body.string()).getString("status"))
            }

            // 2. Path traversal blocked
            assertNull(LocalHttpServer.sanitizeStaticPath("/../secret.txt"))
            assertNull(LocalHttpServer.sanitizeStaticPath("/%2e%2e/secret.txt"))

            // 3. Pair via REST using 6-digit code with matching same-origin header
            val pairing = hub.openPairing(base)
            val redeemBody = """{"code":"${pairing.code}","device_name":"Browser Uji"}""".toRequestBody("application/json".toMediaType())
            val token = client.newCall(
                Request.Builder()
                    .url("$base/api/v1/pairings/redeem")
                    .header("Origin", base)
                    .post(redeemBody)
                    .build(),
            ).execute().use { res ->
                assertEquals(201, res.code)
                JSONObject(res.body.string()).getString("token")
            }

            // 4. Real RFC 6455 WebSocket upgrade + auth + watch_start + offer + watch_stop
            val authOk = CountDownLatch(1)
            val offerGot = CountDownLatch(1)
            var offerSdp = ""
            val ws = client.newWebSocket(
                Request.Builder().url("ws://127.0.0.1:$port/api/v1/ws").header("Origin", base).build(),
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send("""{"type":"auth","token":"$token"}""")
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val o = JSONObject(text)
                        when (o.optString("type")) {
                            "auth_ok" -> {
                                authOk.countDown()
                                webSocket.send("""{"type":"watch_start"}""")
                            }
                            "offer" -> {
                                offerSdp = o.optString("sdp")
                                offerGot.countDown()
                                webSocket.send("""{"type":"watch_stop"}""")
                            }
                        }
                    }
                },
            )
            assertTrue("auth_ok received", authOk.await(5, TimeUnit.SECONDS))
            assertTrue("camera got StreamStart", startLatch.await(5, TimeUnit.SECONDS))
            val viewerId = (camMsgs.first { it is ServerMessage.StreamStart } as ServerMessage.StreamStart).viewerId
            hub.sendFromCamera("""{"type":"offer","to":"$viewerId","sdp":"v=0-local-sdp"}""")
            assertTrue("viewer got offer", offerGot.await(5, TimeUnit.SECONDS))
            assertEquals("v=0-local-sdp", offerSdp)
            assertTrue("camera got final StreamStop", stopLatch.await(5, TimeUnit.SECONDS))
            ws.close(1000, "done")
        } finally {
            server.stop()
            client.dispatcher.executorService.shutdownNow()
        }
    }

    @Test
    fun rejectsForeignOriginOnRestOptionsHealthzAndWs() {
        val server = LocalHttpServer(newHub(), testAssets(), InetAddress.getByName("127.0.0.1"), preferredPort = 0)
        val port = server.start()
        val client = OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build()
        try {
            val base = "http://127.0.0.1:$port"

            // /healthz must never reflect arbitrary Origin
            client.newCall(Request.Builder().url("$base/healthz").header("Origin", "https://evil.example").get().build()).execute().use { res ->
                assertEquals(200, res.code)
                assertNull(res.header("Access-Control-Allow-Origin"))
            }

            // /api/v1/* with foreign Origin -> 403 Forbidden
            client.newCall(Request.Builder().url("$base/api/v1/me").header("Origin", "https://evil.example").get().build()).execute().use { res ->
                assertEquals(403, res.code)
                assertNull(res.header("Access-Control-Allow-Origin"))
            }

            // OPTIONS with foreign Origin -> 403 Forbidden
            client.newCall(Request.Builder().url("$base/api/v1/me").header("Origin", "https://evil.example").method("OPTIONS", null).build()).execute().use { res ->
                assertEquals(403, res.code)
                assertNull(res.header("Access-Control-Allow-Origin"))
            }

            // WebSocket upgrade with foreign Origin -> 403 Forbidden (not 101)
            val wsResp = rawHttp(
                port,
                "GET /api/v1/ws HTTP/1.1\r\n" +
                    "Host: 127.0.0.1:$port\r\n" +
                    "Origin: https://evil.example\r\n" +
                    "Upgrade: websocket\r\n" +
                    "Connection: Upgrade\r\n" +
                    "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n" +
                    "Sec-WebSocket-Version: 13\r\n\r\n",
            )
            assertTrue("expected 403, got: $wsResp", wsResp.startsWith("HTTP/1.1 403"))

            // Origin helper checks
            assertTrue(LocalHttpServer.isSameLocalOrigin("http://192.0.2.10:8080", "192.0.2.10:8080"))
            assertFalse(LocalHttpServer.isSameLocalOrigin("https://192.0.2.10:8080", "192.0.2.10:8080"))
            assertFalse(LocalHttpServer.isSameLocalOrigin("http://192.0.2.10:9999", "192.0.2.10:8080"))
            assertFalse(LocalHttpServer.isSameLocalOrigin("http://192.0.2.10:8080\r\nX-Inj: 1", "192.0.2.10:8080"))
        } finally {
            server.stop()
            client.dispatcher.executorService.shutdownNow()
        }
    }

    @Test
    fun enforcesConnectionCapAndRejectsPreAuthPingAndTimeout() {
        val server = LocalHttpServer(
            hub = newHub(),
            assets = testAssets(),
            bindAddress = InetAddress.getByName("127.0.0.1"),
            preferredPort = 0,
            maxConnections = 3,
            maxConnectionsPerIp = 2,
            wsAuthTimeoutMs = 400L,
        )
        val port = server.start()
        try {
            // 1. Pre-auth Ping (0x9) must be rejected with CLOSE_PROTOCOL (4400), never answered with Pong.
            Socket("127.0.0.1", port).use { s ->
                s.soTimeout = 3000
                val out = s.getOutputStream()
                val inp = BufferedInputStream(s.getInputStream())
                out.write(
                    (
                        "GET /api/v1/ws HTTP/1.1\r\n" +
                            "Host: 127.0.0.1:$port\r\n" +
                            "Upgrade: websocket\r\n" +
                            "Connection: Upgrade\r\n" +
                            "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n" +
                            "Sec-WebSocket-Version: 13\r\n\r\n"
                        ).toByteArray(Charsets.US_ASCII),
                )
                out.flush()
                assertTrue(readHttpHeaders(inp).startsWith("HTTP/1.1 101"))
                writeMaskedFrame(out, 0x9, byteArrayOf(1, 2, 3))
                val (op, payload) = readServerFrame(inp)
                assertEquals(0x8, op)
                val closeCode = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
                assertEquals(Protocol.CLOSE_PROTOCOL, closeCode)
            }

            // 2. Idle unauthenticated WS closes after wsAuthTimeoutMs with 4401.
            Socket("127.0.0.1", port).use { s ->
                s.soTimeout = 3000
                val out = s.getOutputStream()
                val inp = BufferedInputStream(s.getInputStream())
                out.write(
                    (
                        "GET /api/v1/ws HTTP/1.1\r\n" +
                            "Host: 127.0.0.1:$port\r\n" +
                            "Upgrade: websocket\r\n" +
                            "Connection: Upgrade\r\n" +
                            "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n" +
                            "Sec-WebSocket-Version: 13\r\n\r\n"
                        ).toByteArray(Charsets.US_ASCII),
                )
                out.flush()
                assertTrue(readHttpHeaders(inp).startsWith("HTTP/1.1 101"))
                val (op, payload) = readServerFrame(inp)
                assertEquals(0x8, op)
                val closeCode = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
                assertEquals(Protocol.CLOSE_UNAUTHORIZED, closeCode)
            }

            // 3. Exceeding maxConnectionsPerIp (2) returns 503 Service Unavailable immediately.
            val held1 = Socket("127.0.0.1", port)
            val held2 = Socket("127.0.0.1", port)
            try {
                // Send partial request lines so workers hold both slots.
                held1.getOutputStream().write("GET /healthz HTTP/1.1\r\n".toByteArray(Charsets.US_ASCII))
                held2.getOutputStream().write("GET /healthz HTTP/1.1\r\n".toByteArray(Charsets.US_ASCII))
                Thread.sleep(100)
                val third = rawHttp(port, "GET /healthz HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n")
                assertTrue("expected 503 when cap reached, got: $third", third.startsWith("HTTP/1.1 503"))
            } finally {
                held1.close()
                held2.close()
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun rejectsInvalidHttpHeadersAndOversizedWsControlFrames() {
        val hub = newHub()
        val server = LocalHttpServer(hub, testAssets(), InetAddress.getByName("127.0.0.1"), preferredPort = 0)
        val port = server.start()
        try {
            // Invalid Content-Length values -> 400 Bad Request
            for (badLen in listOf("abc", "-5", "999999999999999")) {
                val res = rawHttp(
                    port,
                    "POST /api/v1/pairings/redeem HTTP/1.1\r\n" +
                        "Host: 127.0.0.1:$port\r\n" +
                        "Content-Length: $badLen\r\n\r\n",
                )
                assertTrue("Content-Length=$badLen expected 400, got: $res", res.startsWith("HTTP/1.1 400"))
            }

            // Transfer-Encoding -> 501 Not Implemented
            val teRes = rawHttp(
                port,
                "POST /api/v1/pairings/redeem HTTP/1.1\r\n" +
                    "Host: 127.0.0.1:$port\r\n" +
                    "Transfer-Encoding: chunked\r\n\r\n0\r\n\r\n",
            )
            assertTrue("Transfer-Encoding expected 501, got: $teRes", teRes.startsWith("HTTP/1.1 501"))

            // Bare CR inside header value -> 400 Bad Request
            val crRes = rawHttp(
                port,
                "GET /healthz HTTP/1.1\r\n" +
                    "Host: 127.0.0.1:$port\r\n" +
                    "X-Test: a\rb\r\n\r\n",
            )
            assertTrue("bare CR expected 400, got: $crRes", crRes.startsWith("HTTP/1.1 400"))

            // Authenticated WS control frame > 125 bytes -> close 1002 (RFC 6455)
            val pairing = hub.openPairing()
            val tok = JSONObject(
                hub.handleRest("POST", "/api/v1/pairings/redeem", emptyMap(), null, """{"code":"${pairing.code}","device_name":"Uji"}""", "192.0.2.80", "ua").body,
            ).getString("token")
            Socket("127.0.0.1", port).use { s ->
                s.soTimeout = 3000
                val out = s.getOutputStream()
                val inp = BufferedInputStream(s.getInputStream())
                out.write(
                    (
                        "GET /api/v1/ws HTTP/1.1\r\n" +
                            "Host: 127.0.0.1:$port\r\n" +
                            "Upgrade: websocket\r\n" +
                            "Connection: Upgrade\r\n" +
                            "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n" +
                            "Sec-WebSocket-Version: 13\r\n\r\n"
                        ).toByteArray(Charsets.US_ASCII),
                )
                out.flush()
                assertTrue(readHttpHeaders(inp).startsWith("HTTP/1.1 101"))
                writeMaskedFrame(out, 0x1, """{"type":"auth","token":"$tok"}""".toByteArray(Charsets.UTF_8))
                // Drain auth_ok + initial state
                val (op1, p1) = readServerFrame(inp)
                assertEquals(0x1, op1)
                assertTrue(String(p1, Charsets.UTF_8).contains("auth_ok"))
                readServerFrame(inp) // state

                // Send Ping with 126-byte payload -> must close with 1002
                writeMaskedFrame(out, 0x9, ByteArray(126) { 0x41 })
                val (opClose, closePayload) = readServerFrame(inp)
                assertEquals(0x8, opClose)
                val code = ((closePayload[0].toInt() and 0xFF) shl 8) or (closePayload[1].toInt() and 0xFF)
                assertEquals(1002, code)
            }
        } finally {
            server.stop()
        }
    }
}
