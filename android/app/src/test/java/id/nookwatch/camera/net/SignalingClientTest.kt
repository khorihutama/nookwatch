package id.nookwatch.camera.net

import id.nookwatch.camera.core.Protocol
import id.nookwatch.camera.core.ServerMessage
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

class SignalingClientTest {

    private lateinit var server: MockWebServer
    private lateinit var executor: ScheduledExecutorService
    private lateinit var origin: String
    private val http = OkHttpClient()
    private val token = "nw1.dev_c.CameraSecret_123"

    private val statuses = LinkedBlockingQueue<SignalingClient.Status>()
    private val messages = CopyOnWriteArrayList<ServerMessage>()
    private val listener = object : SignalingClient.Listener {
        override fun onStatus(status: SignalingClient.Status) {
            statuses += status
        }

        override fun onMessage(message: ServerMessage) {
            messages += message
        }
    }

    /** Server side of one WebSocket: records frames, answers auth with auth_ok or a close code. */
    private class FakeServer(private val closeWith: Int? = null) : WebSocketListener() {
        val frames = LinkedBlockingQueue<String>()

        override fun onMessage(webSocket: WebSocket, text: String) {
            frames += text
            if (JSONObject(text).optString("type") == "auth") {
                if (closeWith != null) {
                    webSocket.close(closeWith, "nope")
                } else {
                    webSocket.send("""{"type":"auth_ok","device":{"id":"dev_c","role":"camera","name":"HP","room_id":"room_1"}}""")
                    webSocket.send("""{"type":"stream_start","viewer_id":"dev_v1","viewer_name":"iPhone","first":true}""")
                }
            }
        }

        override fun onOpen(webSocket: WebSocket, response: Response) = Unit

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        origin = server.url("/").toString().removeSuffix("/")
        executor = Executors.newSingleThreadScheduledExecutor()
    }

    @After
    fun tearDown() {
        executor.shutdownNow()
        http.dispatcher.cancelAll()
        http.connectionPool.evictAll()
        server.close()
    }

    private fun awaitStatus(want: SignalingClient.Status) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            val s = statuses.poll(100, TimeUnit.MILLISECONDS) ?: continue
            if (s == want) return
        }
        throw AssertionError("status $want not reached")
    }

    @Test
    fun tokenIsSentAsFirstMessageNeverInTheUrl() {
        val fake = FakeServer()
        server.enqueue(MockResponse.Builder().webSocketUpgrade(fake).build())
        val client = SignalingClient(http, origin, token, executor, listener)
        executor.execute { client.connect() }

        awaitStatus(SignalingClient.Status.ONLINE)
        val upgrade = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/api/v1/ws", upgrade.url.encodedPath)
        assertNull(upgrade.url.query)
        assertNull(upgrade.headers["Authorization"])
        assertTrue(upgrade.headers.none { (_, v) -> v.contains("CameraSecret") })

        val first = JSONObject(fake.frames.poll(5, TimeUnit.SECONDS)!!)
        assertEquals("auth", first.getString("type"))
        assertEquals(token, first.getString("token"))

        val deadline = System.currentTimeMillis() + 5000
        while (messages.none { it is ServerMessage.StreamStart } && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue(messages.first() is ServerMessage.AuthOk)
        assertEquals(ServerMessage.StreamStart("dev_v1", "iPhone", true), messages.first { it is ServerMessage.StreamStart })

        executor.submit { client.close() }.get(5, TimeUnit.SECONDS)
        assertEquals(SignalingClient.Status.OFFLINE, client.status)
    }

    @Test
    fun revokedCloseStopsReconnecting() {
        server.enqueue(MockResponse.Builder().webSocketUpgrade(FakeServer(closeWith = Protocol.CLOSE_REVOKED)).build())
        val client = SignalingClient(http, origin, token, executor, listener)
        executor.execute { client.connect() }

        awaitStatus(SignalingClient.Status.REVOKED)
        // Longer than the first backoff step: no second connection attempt.
        Thread.sleep(1500)
        assertEquals(1, server.requestCount)
        assertEquals(SignalingClient.Status.REVOKED, client.status)
    }

    @Test
    fun unauthorizedCloseIsFinal() {
        server.enqueue(MockResponse.Builder().webSocketUpgrade(FakeServer(closeWith = Protocol.CLOSE_UNAUTHORIZED)).build())
        val client = SignalingClient(http, origin, token, executor, listener)
        executor.execute { client.connect() }
        awaitStatus(SignalingClient.Status.UNAUTHORIZED)
        Thread.sleep(1500)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun transientFailureReconnectsWithBackoff() {
        server.enqueue(MockResponse.Builder().code(503).build())
        server.enqueue(MockResponse.Builder().webSocketUpgrade(FakeServer()).build())
        val client = SignalingClient(http, origin, token, executor, listener)
        executor.execute { client.connect() }
        awaitStatus(SignalingClient.Status.OFFLINE)
        awaitStatus(SignalingClient.Status.ONLINE)
        assertEquals(2, server.requestCount)
        executor.submit { client.close() }.get(5, TimeUnit.SECONDS)
    }

    @Test
    fun sendIsRefusedUntilAuthenticated() {
        val client = SignalingClient(http, origin, token, executor, listener)
        assertEquals(false, client.send("""{"type":"ping"}"""))
        assertEquals(listOf(1L, 2L, 5L, 10L, 30L), SignalingClient.BACKOFF_SECONDS.toList())
    }
}
