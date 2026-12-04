package com.virtualstage.mcp

import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * End-to-end checks against a real loopback socket: request framing, status codes,
 * auth and the notification/202 path are all exercised the way an MCP client would.
 */
class McpHttpServerTest {

    private lateinit var server: McpHttpServer

    private fun startServer(token: String) {
        val dispatcher = McpDispatcher(
            object : McpToolHost {
                override fun tools(): List<McpTool> = emptyList()
                override fun invoke(name: String, args: JSONObject): JSONObject =
                    JSONObject().put("ok", true)
            },
            "1.0.0"
        )
        server = McpHttpServer(0, token) { payload -> dispatcher.handle(payload) }
        server.start()
    }

    @Before
    fun setUp() {
        startServer("")
    }

    @After
    fun tearDown() {
        server.stop()
    }

    private fun post(body: String, headers: Map<String, String> = emptyMap()): Pair<Int, String> {
        val connection = URL("http://127.0.0.1:${server.boundPort}/mcp").openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.connectTimeout = 3000
        connection.readTimeout = 3000
        connection.setRequestProperty("Content-Type", "application/json")
        connection.setRequestProperty("Accept", "application/json, text/event-stream")
        headers.forEach { (k, v) -> connection.setRequestProperty(k, v) }
        connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val code = connection.responseCode
        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
        val text = stream?.bufferedReader()?.use { reader -> reader.readText() }.orEmpty()
        connection.disconnect()
        return code to text
    }

    @Test
    fun ping_returnsJsonRpcResult() {
        val (code, body) = post("""{"jsonrpc":"2.0","id":1,"method":"ping"}""")
        assertEquals(200, code)
        val json = JSONObject(body)
        assertEquals("2.0", json.getString("jsonrpc"))
        assertEquals(1, json.getInt("id"))
        assertTrue(json.has("result"))
    }

    @Test
    fun getMcp_isMethodNotAllowed() {
        val connection = URL("http://127.0.0.1:${server.boundPort}/mcp").openConnection() as HttpURLConnection
        connection.requestMethod = "GET"
        val code = connection.responseCode
        connection.disconnect()
        assertEquals(405, code)
    }

    @Test
    fun notification_onlyPayload_returns202() {
        val (code, body) = post("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
        assertEquals(202, code)
        assertTrue(body.isEmpty())
    }

    @Test
    fun chunkedBody_isAccepted() {
        java.net.Socket("127.0.0.1", server.boundPort).use { socket ->
            socket.soTimeout = 3000
            val payload = """{"jsonrpc":"2.0","id":11,"method":"ping"}"""
            val half = payload.length / 2
            val request = buildString {
                append("POST /mcp HTTP/1.1\r\n")
                append("Host: 127.0.0.1\r\n")
                append("Content-Type: application/json\r\n")
                append("Transfer-Encoding: chunked\r\n")
                append("Connection: close\r\n\r\n")
                append(Integer.toHexString(half)).append("\r\n").append(payload.substring(0, half)).append("\r\n")
                append(Integer.toHexString(payload.length - half)).append("\r\n")
                append(payload.substring(half)).append("\r\n")
                append("0\r\n\r\n")
            }
            socket.getOutputStream().write(request.toByteArray(Charsets.UTF_8))
            socket.getOutputStream().flush()
            val response = socket.getInputStream().bufferedReader().readText()
            assertTrue(response.startsWith("HTTP/1.1 200"))
            assertTrue(response.contains("\"result\""))
        }
    }

    @Test
    fun health_isServed() {
        val connection = URL("http://127.0.0.1:${server.boundPort}/health").openConnection() as HttpURLConnection
        val code = connection.responseCode
        val text = connection.inputStream.bufferedReader().use { reader -> reader.readText() }
        connection.disconnect()
        assertEquals(200, code)
        assertTrue(JSONObject(text).getBoolean("ok"))
    }

    @Test
    fun unknownPath_returns404() {
        val connection = URL("http://127.0.0.1:${server.boundPort}/nope").openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.outputStream.use { it.write("{}".toByteArray()) }
        val code = connection.responseCode
        connection.disconnect()
        assertEquals(404, code)
    }

    @Test
    fun bearerToken_isEnforcedWhenConfigured() {
        server.stop()
        startServer("s3cret")

        val (unauthorized, _) = post("""{"jsonrpc":"2.0","id":1,"method":"ping"}""")
        assertEquals(401, unauthorized)

        val (authorized, body) = post(
            """{"jsonrpc":"2.0","id":1,"method":"ping"}""",
            mapOf("Authorization" to "Bearer s3cret")
        )
        assertEquals(200, authorized)
        assertTrue(JSONObject(body).has("result"))
    }

}
