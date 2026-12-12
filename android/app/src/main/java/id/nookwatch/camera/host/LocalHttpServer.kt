package id.nookwatch.camera.host

import id.nookwatch.camera.core.Protocol
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Provides bundled viewer PWA files from Android assets (or a stub in JVM tests). */
fun interface StaticAssets {
    data class Asset(val bytes: ByteArray, val contentType: String)

    /** Returns the static asset for a clean relative path like "index.html", or null. */
    fun open(relativePath: String): Asset?
}

/**
 * Lightweight zero-dependency HTTP/1.1 + RFC 6455 WebSocket server for
 * Android standalone LAN mode.
 *
 * Serves:
 * - Static viewer PWA files from [assets] (with strict path-traversal rejection)
 * - REST endpoints (/healthz and /api/v1/...) routed to [hub]
 * - WebSocket signaling (/api/v1/ws) routed to [hub]
 *
 * Concurrency is strictly bounded globally and per client IP, browser Origins
 * are restricted to exact same-origin http://<Host>, and WebSocket connections
 * must complete first-message authentication before the auth deadline.
 */
class LocalHttpServer(
    private val hub: LocalHub,
    private val assets: StaticAssets,
    private val bindAddress: InetAddress? = null,
    private val preferredPort: Int = DEFAULT_PORT,
    private val maxConnections: Int = DEFAULT_MAX_CONNECTIONS,
    private val maxConnectionsPerIp: Int = DEFAULT_MAX_CONNECTIONS_PER_IP,
    private val wsAuthTimeoutMs: Long = WS_AUTH_TIMEOUT_MS,
) {
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var workers: ExecutorService? = null
    private val activeSockets = Collections.synchronizedSet(HashSet<Socket>())
    private val connSlots = Semaphore(maxConnections)
    private val perIpLock = Any()
    private val perIpCounts = HashMap<String, Int>()
    private val nextConnId = AtomicLong(1)
    private val nextWorkerId = AtomicInteger(1)

    @Volatile
    private var running = false

    val port: Int
        get() = serverSocket?.localPort ?: 0

    fun start(): Int {
        if (running) return port
        val ss = try {
            ServerSocket(preferredPort, 32, bindAddress)
        } catch (_: IOException) {
            ServerSocket(0, 32, bindAddress)
        }
        serverSocket = ss
        running = true
        val coreThreads = minOf(4, maxConnections).coerceAtLeast(1)
        workers = ThreadPoolExecutor(
            coreThreads,
            maxConnections,
            30L,
            TimeUnit.SECONDS,
            SynchronousQueue(),
            { r -> Thread(r, "nw-lan-worker-${nextWorkerId.getAndIncrement()}").apply { isDaemon = true } },
            ThreadPoolExecutor.AbortPolicy(),
        )
        acceptThread = Thread({ acceptLoop(ss) }, "nw-lan-accept").apply {
            isDaemon = true
            start()
        }
        return ss.localPort
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        synchronized(activeSockets) {
            activeSockets.toList().forEach { s -> runCatching { s.close() } }
            activeSockets.clear()
        }
        workers?.shutdownNow()
        workers = null
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running) {
            val socket = try {
                ss.accept()
            } catch (_: SocketException) {
                if (!running) break
                continue
            } catch (_: IOException) {
                continue
            } catch (_: Throwable) {
                // Keep the camera service alive if the OS temporarily runs out of fds/memory.
                if (!running) break
                continue
            }

            val remoteIp = socket.inetAddress?.hostAddress ?: "unknown"
            if (!tryAcquireSlot(remoteIp)) {
                rejectBusy(socket)
                continue
            }

            val exec = workers
            if (exec == null || exec.isShutdown) {
                releaseSlot(remoteIp)
                runCatching { socket.close() }
                break
            }

            activeSockets.add(socket)
            try {
                exec.execute { handleConnection(socket, remoteIp) }
            } catch (_: RejectedExecutionException) {
                activeSockets.remove(socket)
                releaseSlot(remoteIp)
                rejectBusy(socket)
            } catch (_: Throwable) {
                activeSockets.remove(socket)
                releaseSlot(remoteIp)
                rejectBusy(socket)
            }
        }
    }

    private fun tryAcquireSlot(ip: String): Boolean {
        if (!connSlots.tryAcquire()) return false
        val ok = synchronized(perIpLock) {
            val cur = perIpCounts[ip] ?: 0
            if (cur >= maxConnectionsPerIp) {
                false
            } else {
                perIpCounts[ip] = cur + 1
                true
            }
        }
        if (!ok) connSlots.release()
        return ok
    }

    private fun releaseSlot(ip: String) {
        synchronized(perIpLock) {
            val cur = perIpCounts[ip] ?: 0
            if (cur <= 1) perIpCounts.remove(ip) else perIpCounts[ip] = cur - 1
        }
        connSlots.release()
    }

    private fun rejectBusy(socket: Socket) {
        runCatching {
            socket.soTimeout = 500
            writeResponse(
                socket.getOutputStream(),
                503,
                "text/plain; charset=utf-8",
                "Service Unavailable".toByteArray(Charsets.UTF_8),
                baseHeaders(),
            )
        }
        runCatching { socket.close() }
    }

    private fun handleConnection(socket: Socket, remoteIp: String) {
        try {
            socket.soTimeout = HTTP_TIMEOUT_MS
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            val req = when (val parsed = readHttpRequest(input)) {
                ParseResult.Eof -> return
                is ParseResult.Error -> {
                    writeResponse(
                        output,
                        parsed.status,
                        "application/json; charset=utf-8",
                        """{"error":{"code":"bad_request","message":"${parsed.message}"}}""".toByteArray(Charsets.UTF_8),
                        apiHeaders(),
                    )
                    return
                }
                is ParseResult.Ok -> parsed.request
            }

            val ua = req.headers["user-agent"] ?: ""
            val origin = req.headers["origin"]
            val host = req.headers["host"]

            if (req.method == "GET" && req.path == "/api/v1/ws" && isWebSocketUpgrade(req.headers)) {
                handleWebSocket(socket, input, output, req.headers, remoteIp, ua)
                return
            }

            if (req.method == "OPTIONS") {
                if (origin != null && !isSameLocalOrigin(origin, host)) {
                    writeOriginForbidden(output)
                    return
                }
                val hdrs = LinkedHashMap(baseHeaders())
                hdrs["Vary"] = "Origin"
                hdrs["Access-Control-Allow-Methods"] = "GET, POST, DELETE, OPTIONS"
                hdrs["Access-Control-Allow-Headers"] = "Authorization, Content-Type"
                writeResponse(output, 204, "text/plain", ByteArray(0), hdrs)
                return
            }

            if (req.path == "/healthz") {
                val reply = hub.handleRest("GET", "/healthz", req.query, null, "", remoteIp, ua)
                writeResponse(output, reply.status, "application/json; charset=utf-8", reply.body.toByteArray(Charsets.UTF_8), apiHeaders())
                return
            }

            if (req.path.startsWith("/api/v1/")) {
                if (origin != null && !isSameLocalOrigin(origin, host)) {
                    writeOriginForbidden(output)
                    return
                }
                val reply = hub.handleRest(
                    method = req.method,
                    path = req.path,
                    query = req.query,
                    authHeader = req.headers["authorization"],
                    body = req.body,
                    remoteIp = remoteIp,
                    userAgent = ua,
                )
                val hdrs = apiHeaders().toMutableMap()
                if (origin != null) hdrs["Vary"] = "Origin"
                hdrs.putAll(reply.headers)
                writeResponse(output, reply.status, "application/json; charset=utf-8", reply.body.toByteArray(Charsets.UTF_8), hdrs)
                return
            }

            if (req.method != "GET" && req.method != "HEAD") {
                writeResponse(output, 405, "text/plain; charset=utf-8", "Method Not Allowed".toByteArray(), baseHeaders())
                return
            }

            serveStatic(output, req.path, req.method == "HEAD")
        } catch (_: IOException) {
            // Peer closed or timed out.
        } catch (_: Throwable) {
            // Isolate unexpected per-connection failures from the accept loop.
        } finally {
            activeSockets.remove(socket)
            runCatching { socket.close() }
            releaseSlot(remoteIp)
        }
    }

    private fun writeOriginForbidden(output: OutputStream) {
        val hdrs = LinkedHashMap(apiHeaders())
        hdrs["Vary"] = "Origin"
        writeResponse(
            output,
            403,
            "application/json; charset=utf-8",
            """{"error":{"code":"origin_not_allowed","message":"Origin tidak diizinkan."}}""".toByteArray(Charsets.UTF_8),
            hdrs,
        )
    }

    private fun serveStatic(output: OutputStream, rawPath: String, headOnly: Boolean) {
        val clean = sanitizeStaticPath(rawPath)
        if (clean == null) {
            writeResponse(output, 400, "text/plain; charset=utf-8", "Bad Request".toByteArray(), baseHeaders())
            return
        }
        val candidate = if (clean.isEmpty()) "index.html" else clean
        val asset = assets.open(candidate) ?: if (!candidate.contains('.')) assets.open("index.html") else null
        if (asset == null) {
            writeResponse(output, 404, "text/plain; charset=utf-8", "Not Found".toByteArray(), baseHeaders())
            return
        }
        val headers = baseHeaders().toMutableMap()
        headers["Cache-Control"] = if (candidate.startsWith("assets/")) "public, max-age=31536000, immutable" else "no-cache"
        val body = if (headOnly) ByteArray(0) else asset.bytes
        writeResponse(output, 200, asset.contentType, body, headers, contentLengthOverride = asset.bytes.size)
    }

    // ---------- RFC 6455 WebSocket ----------

    private fun handleWebSocket(
        socket: Socket,
        input: BufferedInputStream,
        output: OutputStream,
        headers: Map<String, String>,
        remoteIp: String,
        userAgent: String,
    ) {
        val origin = headers["origin"]
        if (origin != null && !isSameLocalOrigin(origin, headers["host"])) {
            writeOriginForbidden(output)
            return
        }

        val retryAfter = hub.allowWsHandshake(remoteIp, userAgent)
        if (retryAfter != null) {
            val hdrs = LinkedHashMap(apiHeaders())
            hdrs["Retry-After"] = retryAfter.toString()
            writeResponse(
                output,
                429,
                "application/json; charset=utf-8",
                """{"error":{"code":"rate_limited","message":"Terlalu banyak percobaan."}}""".toByteArray(Charsets.UTF_8),
                hdrs,
            )
            return
        }

        val key = headers["sec-websocket-key"]?.trim()
        if (key.isNullOrEmpty() || headers["sec-websocket-version"]?.trim() != "13") {
            writeResponse(output, 400, "text/plain", "Bad WebSocket Upgrade".toByteArray(), baseHeaders())
            return
        }
        val accept = computeWsAccept(key)
        val upgrade = buildString {
            append("HTTP/1.1 101 Switching Protocols\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Accept: ").append(accept).append("\r\n\r\n")
        }
        output.write(upgrade.toByteArray(Charsets.US_ASCII))
        output.flush()

        val authTimeout = wsAuthTimeoutMs.coerceIn(100L, WS_READ_TIMEOUT_MS.toLong()).toInt()
        socket.soTimeout = authTimeout
        val authDeadlineMs = System.currentTimeMillis() + authTimeout

        val connId = "ws_" + nextConnId.getAndIncrement()
        val writeLock = Any()
        var closed = false

        val handle = object : ViewerSocket {
            override fun sendText(text: String): Boolean = synchronized(writeLock) {
                if (closed) return false
                return try {
                    writeWsFrame(output, 0x1, text.toByteArray(Charsets.UTF_8))
                    true
                } catch (_: IOException) {
                    closed = true
                    false
                }
            }

            override fun close(code: Int, reason: String) {
                synchronized(writeLock) {
                    if (closed) return
                    closed = true
                    runCatching {
                        val reasonBytes = reason.toByteArray(Charsets.UTF_8)
                        val maxReason = reasonBytes.size.coerceAtMost(123)
                        val payload = ByteArray(2 + maxReason)
                        payload[0] = ((code shr 8) and 0xFF).toByte()
                        payload[1] = (code and 0xFF).toByte()
                        System.arraycopy(reasonBytes, 0, payload, 2, maxReason)
                        writeWsFrame(output, 0x8, payload)
                    }
                    runCatching { socket.close() }
                }
            }
        }

        hub.onWsOpen(connId, handle, remoteIp, userAgent)
        var promotedTimeout = false
        try {
            val fragBuf = ByteArrayOutputStream()
            var inFrag = false
            while (running && !closed) {
                if (!promotedTimeout && System.currentTimeMillis() > authDeadlineMs) {
                    handle.close(Protocol.CLOSE_UNAUTHORIZED, "auth_timeout")
                    break
                }
                val frame = readWsFrame(input) ?: break
                // RFC 6455 section 5.5: control frames MUST NOT be fragmented and MUST have payload <= 125 bytes.
                if (frame.opcode >= 0x8 && (!frame.fin || frame.payload.size > MAX_WS_CONTROL_PAYLOAD)) {
                    handle.close(1002, "control_frame_too_big")
                    break
                }
                if (!promotedTimeout) {
                    if (frame.opcode == 0x8) {
                        handle.close(1000, "")
                        break
                    }
                    // Reject every non-auth frame (including Ping 0x9 / Pong 0xA / fragmented frames) before auth_ok.
                    if (frame.opcode != 0x1 || !frame.fin) {
                        handle.close(Protocol.CLOSE_PROTOCOL, "auth_required")
                        break
                    }
                    hub.onWsText(connId, String(frame.payload, Charsets.UTF_8))
                    if (hub.isWsAuthenticated(connId)) {
                        promotedTimeout = true
                        socket.soTimeout = WS_READ_TIMEOUT_MS
                    } else if (!closed) {
                        handle.close(Protocol.CLOSE_UNAUTHORIZED, "auth_failed")
                        break
                    }
                    continue
                }

                when (frame.opcode) {
                    0x1 -> {
                        if (frame.fin) {
                            hub.onWsText(connId, String(frame.payload, Charsets.UTF_8))
                        } else {
                            fragBuf.reset()
                            fragBuf.write(frame.payload)
                            inFrag = true
                        }
                    }
                    0x0 -> {
                        if (!inFrag) {
                            handle.close(1002, "unexpected_continuation")
                            break
                        }
                        if (fragBuf.size() + frame.payload.size > MAX_WS_PAYLOAD) {
                            handle.close(1009, "message_too_big")
                            break
                        }
                        fragBuf.write(frame.payload)
                        if (frame.fin) {
                            inFrag = false
                            hub.onWsText(connId, String(fragBuf.toByteArray(), Charsets.UTF_8))
                            fragBuf.reset()
                        }
                    }
                    0x8 -> {
                        handle.close(1000, "")
                        break
                    }
                    0x9 -> {
                        synchronized(writeLock) {
                            if (!closed) runCatching { writeWsFrame(output, 0xA, frame.payload) }
                        }
                    }
                    0xA -> Unit // Pong
                    else -> {
                        handle.close(1003, "unsupported_opcode")
                        break
                    }
                }
            }
        } catch (_: SocketTimeoutException) {
            if (!promotedTimeout && !closed) {
                handle.close(Protocol.CLOSE_UNAUTHORIZED, "auth_timeout")
            }
        } catch (_: IOException) {
            // Closed or timed out.
        } finally {
            closed = true
            hub.onWsClose(connId)
        }
    }

    private data class WsFrame(val fin: Boolean, val opcode: Int, val payload: ByteArray)

    private fun readWsFrame(input: InputStream): WsFrame? {
        val b0 = input.read()
        if (b0 < 0) return null
        val b1 = input.read()
        if (b1 < 0) return null
        val fin = (b0 and 0x80) != 0
        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        if (!masked) throw IOException("client frame must be masked")
        var len = (b1 and 0x7F).toLong()
        if (len == 126L) {
            val hi = readByte(input)
            val lo = readByte(input)
            len = ((hi shl 8) or lo).toLong()
        } else if (len == 127L) {
            len = 0
            repeat(8) { len = (len shl 8) or readByte(input).toLong() }
        }
        if (len < 0 || len > MAX_WS_PAYLOAD) throw IOException("frame too large")
        val mask = ByteArray(4)
        readFully(input, mask)
        val payload = ByteArray(len.toInt())
        readFully(input, payload)
        for (i in payload.indices) {
            payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
        }
        return WsFrame(fin, opcode, payload)
    }

    private fun writeWsFrame(output: OutputStream, opcode: Int, payload: ByteArray) {
        val len = payload.size
        val header = ByteArrayOutputStream(10)
        header.write(0x80 or (opcode and 0x0F))
        when {
            len <= 125 -> header.write(len)
            len <= 65535 -> {
                header.write(126)
                header.write((len shr 8) and 0xFF)
                header.write(len and 0xFF)
            }
            else -> {
                header.write(127)
                val l = len.toLong()
                for (shift in 56 downTo 0 step 8) {
                    header.write(((l shr shift) and 0xFF).toInt())
                }
            }
        }
        output.write(header.toByteArray())
        output.write(payload)
        output.flush()
    }

    // ---------- HTTP parsing & response ----------

    private data class HttpRequest(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
        val body: String,
    )

    private sealed interface ParseResult {
        data object Eof : ParseResult
        data class Error(val status: Int, val message: String) : ParseResult
        data class Ok(val request: HttpRequest) : ParseResult
    }

    private fun readHttpRequest(input: BufferedInputStream): ParseResult {
        val requestLine = readLine(input, MAX_LINE_BYTES) ?: return ParseResult.Eof
        if (requestLine.isEmpty()) return ParseResult.Eof
        if (hasControlChars(requestLine)) return ParseResult.Error(400, "Permintaan HTTP tidak valid.")
        val parts = requestLine.split(' ')
        if (parts.size < 2) return ParseResult.Error(400, "Baris permintaan HTTP tidak valid.")
        val method = parts[0].uppercase()
        val rawTarget = parts[1]
        val qIdx = rawTarget.indexOf('?')
        val rawPath = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
        val query = if (qIdx >= 0) parseQuery(rawTarget.substring(qIdx + 1)) else emptyMap()

        val headers = LinkedHashMap<String, String>()
        var headerBytes = requestLine.length
        while (true) {
            val line = readLine(input, MAX_LINE_BYTES) ?: return ParseResult.Eof
            if (line.isEmpty()) break
            headerBytes += line.length + 2
            if (headerBytes > MAX_HEADER_BYTES) return ParseResult.Error(400, "Header HTTP terlalu besar.")
            if (hasControlChars(line)) return ParseResult.Error(400, "Header HTTP mengandung karakter ilegal.")
            val colon = line.indexOf(':')
            if (colon <= 0) return ParseResult.Error(400, "Format header HTTP tidak valid.")
            val name = line.substring(0, colon).trim().lowercase()
            val value = line.substring(colon + 1).trim()
            if (name == "content-length" && headers.containsKey(name) && headers[name] != value) {
                return ParseResult.Error(400, "Content-Length ganda tidak valid.")
            }
            headers[name] = value
        }

        if (headers.containsKey("transfer-encoding")) {
            return ParseResult.Error(501, "Transfer-Encoding tidak didukung.")
        }

        val rawLen = headers["content-length"]
        val contentLength = if (rawLen == null) {
            0
        } else {
            if (rawLen.isEmpty() || !rawLen.all { it in '0'..'9' }) {
                return ParseResult.Error(400, "Content-Length tidak valid.")
            }
            val parsed = rawLen.toIntOrNull()
                ?: return ParseResult.Error(400, "Content-Length tidak valid.")
            if (parsed < 0) return ParseResult.Error(400, "Content-Length tidak valid.")
            parsed
        }
        if (contentLength > MAX_BODY_BYTES) {
            return ParseResult.Error(413, "Body terlalu besar.")
        }
        val bodyBytes = ByteArray(contentLength)
        if (contentLength > 0) readFully(input, bodyBytes)
        return ParseResult.Ok(HttpRequest(method, rawPath, query, headers, String(bodyBytes, Charsets.UTF_8)))
    }

    private fun writeResponse(
        output: OutputStream,
        status: Int,
        contentType: String,
        body: ByteArray,
        headers: Map<String, String>,
        contentLengthOverride: Int? = null,
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(status).append(' ').append(statusText(status)).append("\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Content-Length: ").append(contentLengthOverride ?: body.size).append("\r\n")
        sb.append("Connection: close\r\n")
        headers.forEach { (k, v) -> sb.append(k).append(": ").append(v).append("\r\n") }
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(Charsets.US_ASCII))
        if (body.isNotEmpty()) output.write(body)
        output.flush()
    }

    private fun baseHeaders(): Map<String, String> = mapOf(
        "Content-Security-Policy" to LOCAL_CSP,
        "X-Content-Type-Options" to "nosniff",
        "Referrer-Policy" to "no-referrer",
        "X-Frame-Options" to "DENY",
        "Cross-Origin-Opener-Policy" to "same-origin",
        "Permissions-Policy" to "camera=(self), microphone=(), geolocation=(), payment=(), usb=()",
    )

    private fun apiHeaders(): Map<String, String> {
        val m = LinkedHashMap(baseHeaders())
        m["Cache-Control"] = "no-store"
        return m
    }

    private fun isWebSocketUpgrade(headers: Map<String, String>): Boolean {
        val upgrade = headers["upgrade"]?.lowercase() ?: return false
        val conn = headers["connection"]?.lowercase() ?: return false
        return upgrade == "websocket" && conn.contains("upgrade")
    }

    private fun readLine(input: InputStream, maxBytes: Int): String? {
        val buf = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString("ISO-8859-1")
            if (b == '\n'.code) {
                val arr = buf.toByteArray()
                val end = if (arr.isNotEmpty() && arr[arr.size - 1] == '\r'.code.toByte()) arr.size - 1 else arr.size
                return String(arr, 0, end, Charsets.ISO_8859_1)
            }
            if (buf.size() >= maxBytes) throw IOException("line too long")
            buf.write(b)
        }
    }

    private fun readByte(input: InputStream): Int {
        val b = input.read()
        if (b < 0) throw EOFException()
        return b
    }

    private fun readFully(input: InputStream, dest: ByteArray) {
        var offset = 0
        while (offset < dest.size) {
            val n = input.read(dest, offset, dest.size - offset)
            if (n < 0) throw EOFException()
            offset += n
        }
    }

    private fun parseQuery(raw: String): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        raw.split('&').forEach { pair ->
            if (pair.isEmpty()) return@forEach
            val eq = pair.indexOf('=')
            val k = decodeUrl(if (eq >= 0) pair.substring(0, eq) else pair)
            val v = if (eq >= 0) decodeUrl(pair.substring(eq + 1)) else ""
            if (k.isNotEmpty()) out[k] = v
        }
        return out
    }

    private fun decodeUrl(s: String): String =
        runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)

    companion object {
        const val DEFAULT_PORT = 8080
        const val DEFAULT_MAX_CONNECTIONS = 24
        const val DEFAULT_MAX_CONNECTIONS_PER_IP = 8
        const val WS_AUTH_TIMEOUT_MS = 10_000L
        private const val HTTP_TIMEOUT_MS = 15_000
        private const val WS_READ_TIMEOUT_MS = 90_000
        private const val MAX_LINE_BYTES = 4096
        private const val MAX_HEADER_BYTES = 8192
        private const val MAX_BODY_BYTES = 4096
        private const val MAX_WS_PAYLOAD = 65_536
        private const val MAX_WS_CONTROL_PAYLOAD = 125
        private const val WS_MAGIC_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

        private const val LOCAL_CSP =
            "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data: blob:; " +
                "font-src 'self'; connect-src 'self' ws: http:; media-src 'self' blob:; " +
                "object-src 'none'; base-uri 'none'; frame-ancestors 'none'"

        fun computeWsAccept(key: String): String {
            val sha1 = MessageDigest.getInstance("SHA-1").digest((key + WS_MAGIC_GUID).toByteArray(Charsets.US_ASCII))
            return Base64.getEncoder().encodeToString(sha1)
        }

        /**
         * Embedded LAN PWA is served same-origin over HTTP. Any request with an
         * Origin header must match `http://<Host>` exactly.
         */
        fun isSameLocalOrigin(origin: String?, hostHeader: String?): Boolean {
            if (origin == null) return true
            val o = origin.trim()
            val h = hostHeader?.trim().orEmpty()
            if (o.isEmpty() || h.isEmpty()) return false
            if (hasControlChars(o) || hasControlChars(h)) return false
            return o.equals("http://$h", ignoreCase = true)
        }

        private fun hasControlChars(s: String): Boolean {
            for (ch in s) {
                if (ch == '\r' || ch == '\n' || ch == '\u0000') return true
            }
            return false
        }

        /** Normalises a request path to a safe relative asset path, or returns null if unsafe. */
        fun sanitizeStaticPath(rawPath: String): String? {
            val decoded = runCatching { URLDecoder.decode(rawPath, "UTF-8") }.getOrNull() ?: return null
            if (decoded.contains('\u0000') || decoded.contains('\\')) return null
            val trimmed = decoded.trimStart('/')
            if (trimmed.isEmpty()) return ""
            val segments = trimmed.split('/')
            for (seg in segments) {
                if (seg.isEmpty() || seg == "." || seg == "..") return null
            }
            return segments.joinToString("/")
        }

        fun contentTypeFor(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
            "html" -> "text/html; charset=utf-8"
            "js", "mjs" -> "application/javascript; charset=utf-8"
            "css" -> "text/css; charset=utf-8"
            "json", "webmanifest" -> "application/json; charset=utf-8"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "ico" -> "image/x-icon"
            "woff2" -> "font/woff2"
            "woff" -> "font/woff"
            "ttf" -> "font/ttf"
            else -> "application/octet-stream"
        }

        private fun statusText(code: Int): String = when (code) {
            200 -> "OK"
            201 -> "Created"
            204 -> "No Content"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            410 -> "Gone"
            413 -> "Payload Too Large"
            429 -> "Too Many Requests"
            501 -> "Not Implemented"
            503 -> "Service Unavailable"
            else -> "Error"
        }
    }
}
