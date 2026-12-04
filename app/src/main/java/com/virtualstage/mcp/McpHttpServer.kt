package com.virtualstage.mcp

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Minimal HTTP/1.1 server for the MCP Streamable HTTP transport.
 *
 * The daemon runs on-device (root) but this server deliberately lives in the app
 * process so it can share the accessibility connection used for UI dumps. It binds
 * to loopback only; remote access is expected through `adb forward`.
 *
 * Supported surface:
 *  - `POST /mcp`   JSON-RPC 2.0 payload (single object or batch)
 *  - `GET  /mcp`   405 (no server-initiated SSE stream)
 *  - `GET  /health` liveness probe
 *  - `OPTIONS *`   CORS preflight
 */
class McpHttpServer(
    val port: Int,
    private val token: String,
    private val shiftOnConflict: Boolean = true,
    private val handler: (String) -> String?
) {
    private val running = AtomicBoolean(false)

    @Volatile
    private var executor = newExecutor()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var actualPort: Int = port

    /** Real listening port; differs from [port] when the caller asked for an ephemeral port (0). */
    val boundPort: Int
        get() = actualPort

    /** True when [port] was taken and another port in the fallback range had to be used. */
    @Volatile
    var fellBack: Boolean = false
        private set

    @Volatile
    var lastError: String = ""

    @Volatile
    var lastRequestAt: Long = 0L

    val requestCount = AtomicInteger(0)
    val toolCallCount = AtomicInteger(0)

    val isRunning: Boolean
        get() = running.get()

    @Throws(Exception::class)
    fun start() {
        if (!running.compareAndSet(false, true)) return
        if (executor.isShutdown) {
            executor = newExecutor()
        }
        fellBack = false
        var failure: Throwable? = null
        for (candidate in candidatePorts()) {
            try {
                val socket = bind(candidate)
                actualPort = socket.localPort
                serverSocket = socket
                acceptThread = Thread({ acceptLoop(socket) }, "virtualstage-mcp-accept").apply {
                    isDaemon = true
                    start()
                }
                lastError = ""
                fellBack = port != 0 && actualPort != port
                Log.i(
                    TAG,
                    "MCP server listening on $LOOPBACK:$actualPort/mcp" +
                        if (fellBack) " (requested $port was busy)" else ""
                )
                return
            } catch (t: Throwable) {
                failure = t
                Log.w(TAG, "bind $LOOPBACK:$candidate failed: ${t.message}")
                // A busy port is worth retrying elsewhere; anything else is fatal.
                if (!isPortInUse(t)) break
            }
        }
        running.set(false)
        serverSocket = null
        lastError = failure?.message ?: failure?.javaClass?.simpleName ?: "bind failed"
        throw failure ?: IllegalStateException("bind failed")
    }

    /**
     * Requests the configured port first, then walks a small contiguous range so a
     * stale instance or an unrelated app holding 8765 does not kill the feature.
     * Ephemeral (0) is the last resort before giving up.
     */
    private fun candidatePorts(): List<Int> {
        if (!shiftOnConflict || port == 0) return listOf(port)
        val shifted = (1..SHIFT_RANGE)
            .map { port + it }
            .filter { it in 1..MAX_PORT_NUMBER }
        return (listOf(port) + shifted + 0).distinct()
    }

    private fun bind(candidate: Int): ServerSocket {
        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByName(LOOPBACK), candidate), BACKLOG)
            return socket
        } catch (t: Throwable) {
            runCatching { socket.close() }
            throw t
        }
    }

    private fun isPortInUse(t: Throwable): Boolean {
        if (t is java.net.BindException) return true
        val message = t.message ?: return false
        return message.contains("EADDRINUSE", ignoreCase = true) ||
            message.contains("Address already in use", ignoreCase = true)
    }

    private fun newExecutor() = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "virtualstage-mcp-conn").apply { isDaemon = true }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        executor.shutdownNow()
        Log.i(TAG, "MCP server stopped")
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running.get()) {
            val client = try {
                socket.accept()
            } catch (t: Throwable) {
                if (running.get()) {
                    lastError = t.message ?: t.javaClass.simpleName
                    Log.w(TAG, "accept failed: ${t.message}")
                }
                running.set(false)
                break
            }
            try {
                executor.execute { serve(client) }
            } catch (_: Throwable) {
                runCatching { client.close() }
            }
        }
    }

    private fun serve(client: Socket) {
        client.use { socket ->
            try {
                socket.soTimeout = CONNECTION_TIMEOUT_MS
                val input = socket.getInputStream()
                val output = socket.getOutputStream()
                val request = readRequest(input) ?: return
                requestCount.incrementAndGet()
                lastRequestAt = System.currentTimeMillis()
                route(request, output)
            } catch (t: Throwable) {
                if (t !is SocketException) {
                    Log.w(TAG, "connection error: ${t.message}")
                }
            }
        }
    }

    private fun route(request: HttpRequest, output: OutputStream) {
        val path = request.path.substringBefore('?')
        if (request.method == "OPTIONS") {
            writeResponse(output, 204, ByteArray(0), null, corsHeaders())
            return
        }
        if (path == "/health" || path == "/healthz") {
            if (request.method != "GET" && request.method != "HEAD") {
                writeJson(output, 405, """{"error":"method not allowed"}""", emptyMap())
                return
            }
            val body = """{"ok":true,"server":"virtualstage-mcp","port":$actualPort,"requests":${requestCount.get()}}"""
            writeJson(output, 200, body, emptyMap())
            return
        }
        if (path != "/mcp" && path != "/") {
            writeJson(output, 404, """{"error":"not found"}""", emptyMap())
            return
        }
        when (request.method) {
            "POST" -> {}
            "GET" -> {
                // No server-initiated SSE stream; the spec allows 405 here.
                writeJson(
                    output, 405,
                    """{"error":"SSE stream is not offered, use POST /mcp"}""",
                    mapOf("Allow" to "POST, OPTIONS")
                )
                return
            }
            "DELETE" -> {
                writeJson(
                    output, 405,
                    """{"error":"sessions are stateless, DELETE is not supported"}""",
                    mapOf("Allow" to "POST, OPTIONS")
                )
                return
            }
            else -> {
                writeJson(output, 405, """{"error":"method not allowed"}""", mapOf("Allow" to "POST, OPTIONS"))
                return
            }
        }

        if (token.isNotEmpty() && !isAuthorized(request)) {
            writeJson(
                output, 401,
                """{"error":"unauthorized","message":"missing or invalid bearer token"}""",
                mapOf("WWW-Authenticate" to "Bearer realm=\"virtualstage-mcp\"")
            )
            return
        }
        if (request.body.isEmpty()) {
            writeJson(output, 400, """{"jsonrpc":"2.0","error":{"code":-32700,"message":"empty request body"},"id":null}""", emptyMap())
            return
        }
        val payload = String(request.body, StandardCharsets.UTF_8)
        val response = try {
            handler(payload)
        } catch (t: Throwable) {
            Log.w(TAG, "handler failed: ${t.message}")
            """{"jsonrpc":"2.0","error":{"code":-32603,"message":${quote(t.message ?: "internal error")}},"id":null}"""
        }
        if (response == null) {
            // Notification-only payload: acknowledge without a JSON-RPC body.
            writeResponse(output, 202, ByteArray(0), null, emptyMap())
        } else {
            writeJson(output, 200, response, emptyMap())
        }
    }

    private fun isAuthorized(request: HttpRequest): Boolean {
        val header = request.headers["authorization"] ?: return false
        if (!header.startsWith("Bearer ", ignoreCase = true)) return false
        val presented = header.substring(7).trim()
        // Constant-time-ish comparison; tokens are short and local-only.
        if (presented.length != token.length) return false
        var diff = 0
        for (i in token.indices) {
            diff = diff or (token[i].code xor presented[i].code)
        }
        return diff == 0
    }

    private fun readRequest(input: InputStream): HttpRequest? {
        val headerBuffer = ByteArrayOutputStream(512)
        var consecutiveNewlines = 0
        while (true) {
            val b = input.read()
            if (b == -1) return null
            headerBuffer.write(b)
            if (headerBuffer.size() > MAX_HEADER_BYTES) {
                return null
            }
            if (b == '\n'.code) {
                consecutiveNewlines++
                if (consecutiveNewlines >= 2) break
            } else if (b != '\r'.code) {
                consecutiveNewlines = 0
            }
        }

        val headerText = String(headerBuffer.toByteArray(), StandardCharsets.ISO_8859_1)
        val lines = headerText.split("\r\n", "\n")
        if (lines.isEmpty()) return null
        val requestLine = lines.first().trim()
        val segments = requestLine.split(" ")
        if (segments.size < 2) return null

        val headers = LinkedHashMap<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.isBlank()) continue
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }

        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
        if (contentLength > MAX_BODY_BYTES) return null
        val chunked = headers["transfer-encoding"]?.lowercase()?.contains("chunked") == true
        val body = when {
            chunked -> readChunked(input) ?: return null
            contentLength > 0 -> readFully(input, contentLength)
            else -> ByteArray(0)
        }

        return HttpRequest(
            method = segments[0].uppercase(),
            path = segments[1],
            headers = headers,
            body = body
        )
    }

    /**
     * Some MCP clients stream the JSON-RPC body with `Transfer-Encoding: chunked`
     * instead of declaring a length, so decode it rather than rejecting the call.
     */
    private fun readChunked(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream(512)
        while (true) {
            val sizeLine = readLine(input) ?: return null
            val size = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: return null
            if (size < 0 || out.size() + size > MAX_BODY_BYTES) return null
            if (size == 0) {
                // Consume trailers up to the terminating blank line.
                while (true) {
                    val trailer = readLine(input) ?: break
                    if (trailer.isEmpty()) break
                }
                break
            }
            val chunk = ByteArray(size)
            var read = 0
            while (read < size) {
                val n = input.read(chunk, read, size - read)
                if (n <= 0) return null
                read += n
            }
            out.write(chunk, 0, size)
            readLine(input)
        }
        return out.toByteArray()
    }

    private fun readLine(input: InputStream): String? {
        val buffer = ByteArrayOutputStream(16)
        while (true) {
            val b = input.read()
            if (b == -1) return if (buffer.size() == 0) null else String(buffer.toByteArray(), StandardCharsets.ISO_8859_1)
            if (b == '\n'.code) return String(buffer.toByteArray(), StandardCharsets.ISO_8859_1).trimEnd('\r')
            buffer.write(b)
            if (buffer.size() > 4096) return null
        }
    }

    private fun readFully(input: InputStream, length: Int): ByteArray {
        val buffer = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(buffer, read, length - read)
            if (n <= 0) break
            read += n
        }
        return if (read == length) buffer else buffer.copyOf(read)
    }

    private fun writeJson(
        output: OutputStream,
        status: Int,
        body: String,
        extraHeaders: Map<String, String>
    ) {
        writeResponse(
            output, status, body.toByteArray(StandardCharsets.UTF_8),
            "application/json; charset=utf-8", extraHeaders
        )
    }

    private fun writeResponse(
        output: OutputStream,
        status: Int,
        body: ByteArray,
        contentType: String?,
        extraHeaders: Map<String, String>
    ) {
        val builder = StringBuilder()
        builder.append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n")
        if (contentType != null) {
            builder.append("Content-Type: ").append(contentType).append("\r\n")
        }
        builder.append("Content-Length: ").append(body.size).append("\r\n")
        builder.append("Connection: close\r\n")
        builder.append("Cache-Control: no-store\r\n")
        for ((key, value) in corsHeaders()) {
            builder.append(key).append(": ").append(value).append("\r\n")
        }
        for ((key, value) in extraHeaders) {
            builder.append(key).append(": ").append(value).append("\r\n")
        }
        builder.append("\r\n")
        output.write(builder.toString().toByteArray(StandardCharsets.ISO_8859_1))
        if (body.isNotEmpty()) {
            output.write(body)
        }
        output.flush()
    }

    private fun corsHeaders(): Map<String, String> = mapOf(
        "Access-Control-Allow-Origin" to "*",
        "Access-Control-Allow-Methods" to "POST, GET, OPTIONS, DELETE",
        "Access-Control-Allow-Headers" to "content-type, authorization, mcp-protocol-version, mcp-session-id",
        "Access-Control-Expose-Headers" to "mcp-session-id"
    )

    private fun reason(status: Int): String = when (status) {
        200 -> "OK"
        202 -> "Accepted"
        204 -> "No Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        413 -> "Payload Too Large"
        else -> "Error"
    }

    private data class HttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: ByteArray
    )

    companion object {
        /** How many consecutive ports are tried after the configured one is busy. */
        const val SHIFT_RANGE = 9

        private const val TAG = "VirtualStage-MCP"
        const val LOOPBACK = "127.0.0.1"
        const val BACKLOG = 16
        const val MAX_HEADER_BYTES = 32 * 1024
        const val MAX_BODY_BYTES = 4 * 1024 * 1024
        const val CONNECTION_TIMEOUT_MS = 15_000
        const val MAX_PORT_NUMBER = 65535

        fun quote(raw: String): String {
            val escaped = raw.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ")
            return "\"$escaped\""
        }
    }
}
