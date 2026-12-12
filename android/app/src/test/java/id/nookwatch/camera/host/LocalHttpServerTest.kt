package id.nookwatch.camera.host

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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LocalHttpServerTest {

    @Test
    fun servesStaticPwaRestAndRealWebSocketSignaling() {
        val camMsgs = mutableListOf<ServerMessage>()
        val startLatch = CountDownLatch(1)
        val stopLatch = CountDownLatch(1)
        val hub = LocalHub(
            roomId = "room_" + "22".repeat(16),
            roomName = "Kamar",
            cameraId = "dev_" + "bb".repeat(16),
            cameraName = "Kamera",
            cameraCreatedAt = LocalHub.iso(1_700_000_000_000L),
            persistence = InMemoryPersistence(),
            bridge = object : CameraBridge {
                override fun onCameraMessage(message: ServerMessage) {
                    camMsgs += message
                    if (message is ServerMessage.StreamStart) startLatch.countDown()
                    if (message is ServerMessage.StreamStop && message.last) stopLatch.countDown()
                }
            },
        )
        val assets = StaticAssets { path ->
            when (path) {
                "index.html" -> StaticAssets.Asset("<!doctype html><title>Nookwatch</title>".toByteArray(), "text/html; charset=utf-8")
                "assets/app.js" -> StaticAssets.Asset("console.log('ok')".toByteArray(), "application/javascript; charset=utf-8")
                else -> null
            }
        }
        val server = LocalHttpServer(hub, assets, InetAddress.getByName("127.0.0.1"), preferredPort = 0)
        val port = server.start()
        val client = OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build()
        try {
            val base = "http://127.0.0.1:$port"

            // 1. Static HTML & healthz
            client.newCall(Request.Builder().url("$base/").get().build()).execute().use { res ->
                assertEquals(200, res.code)
                assertTrue(res.body.string().contains("Nookwatch"))
            }
            client.newCall(Request.Builder().url("$base/healthz").get().build()).execute().use { res ->
                assertEquals(200, res.code)
                assertEquals("ok", JSONObject(res.body.string()).getString("status"))
            }

            // 2. Path traversal blocked
            assertNull(LocalHttpServer.sanitizeStaticPath("/../secret.txt"))
            assertNull(LocalHttpServer.sanitizeStaticPath("/%2e%2e/secret.txt"))

            // 3. Pair via REST using 6-digit code
            val pairing = hub.openPairing(base)
            val redeemBody = """{"code":"${pairing.code}","device_name":"Browser Uji"}""".toRequestBody("application/json".toMediaType())
            val token = client.newCall(Request.Builder().url("$base/api/v1/pairings/redeem").post(redeemBody).build()).execute().use { res ->
                assertEquals(201, res.code)
                JSONObject(res.body.string()).getString("token")
            }

            // 4. Real RFC 6455 WebSocket upgrade + auth + watch_start + offer + watch_stop
            val authOk = CountDownLatch(1)
            val offerGot = CountDownLatch(1)
            var offerSdp = ""
            val ws = client.newWebSocket(
                Request.Builder().url("ws://127.0.0.1:$port/api/v1/ws").build(),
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
}
