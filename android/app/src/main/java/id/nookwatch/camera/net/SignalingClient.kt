package id.nookwatch.camera.net

import id.nookwatch.camera.core.Messages
import id.nookwatch.camera.core.Protocol
import id.nookwatch.camera.core.ServerMessage
import id.nookwatch.camera.core.wsUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Outbound WSS link to the signaling server. The token goes in the first
 * message, never in the URL. Reconnects with backoff, except after close
 * codes that reconnecting cannot fix (unauthorized, revoked, replaced).
 *
 * Every callback runs on [executor], the same single thread that drives the
 * camera controller, so no locking is needed.
 */
class SignalingClient(
    private val http: OkHttpClient,
    origin: String,
    private val token: String,
    private val executor: ScheduledExecutorService,
    private val listener: Listener,
) {
    enum class Status { CONNECTING, ONLINE, OFFLINE, UNAUTHORIZED, REVOKED, REPLACED }

    interface Listener {
        fun onStatus(status: Status)
        fun onMessage(message: ServerMessage)
    }

    private val url = wsUrl(origin)
    private var socket: WebSocket? = null
    private var generation = 0
    private var attempt = 0
    private var wanted = false
    private var retry: ScheduledFuture<*>? = null
    private var ping: ScheduledFuture<*>? = null

    var status: Status = Status.OFFLINE
        private set

    fun connect() {
        wanted = true
        if (socket != null) return
        retry?.cancel(false)
        open()
    }

    /** Closes the link and stops reconnecting. */
    fun close() {
        wanted = false
        retry?.cancel(false)
        teardown(1000, "bye")
        set(Status.OFFLINE)
    }

    fun send(text: String): Boolean = status == Status.ONLINE && socket?.send(text) == true

    private fun open() {
        val gen = ++generation
        set(Status.CONNECTING)
        val request = Request.Builder().url(url).build()
        socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                executor.execute { if (gen == generation) webSocket.send(Messages.auth(token)) }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                executor.execute { if (gen == generation) receive(text) }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                executor.execute { if (gen == generation) closed(code) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                executor.execute { if (gen == generation) closed(null) }
            }
        })
    }

    private fun receive(text: String) {
        val m = Messages.parse(text) ?: return
        if (m is ServerMessage.AuthOk) {
            attempt = 0
            set(Status.ONLINE)
            ping?.cancel(false)
            ping = executor.scheduleWithFixedDelay(
                { if (status == Status.ONLINE) socket?.send(Messages.ping()) },
                Protocol.PING_INTERVAL_MS, Protocol.PING_INTERVAL_MS, TimeUnit.MILLISECONDS,
            )
        }
        listener.onMessage(m)
    }

    private fun closed(code: Int?) {
        teardown(null, null)
        val final = when (code) {
            Protocol.CLOSE_UNAUTHORIZED, Protocol.CLOSE_PROTOCOL -> Status.UNAUTHORIZED
            Protocol.CLOSE_REVOKED -> Status.REVOKED
            Protocol.CLOSE_REPLACED -> Status.REPLACED
            else -> null
        }
        if (final != null) {
            wanted = false
            set(final)
            return
        }
        set(Status.OFFLINE)
        if (wanted) {
            val delay = BACKOFF_SECONDS[attempt.coerceAtMost(BACKOFF_SECONDS.size - 1)]
            attempt++
            retry = executor.schedule({ if (wanted && socket == null) open() }, delay, TimeUnit.SECONDS)
        }
    }

    private fun teardown(code: Int?, reason: String?) {
        generation++
        ping?.cancel(false)
        ping = null
        val s = socket
        socket = null
        if (s != null) {
            if (code != null) s.close(code, reason) else s.cancel()
        }
    }

    private fun set(s: Status) {
        if (s == status) return
        status = s
        listener.onStatus(s)
    }

    companion object {
        val BACKOFF_SECONDS = longArrayOf(1, 2, 5, 10, 30)
    }
}
