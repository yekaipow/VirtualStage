package com.virtualstage.mcp

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpDispatcherTest {

    private val host = object : McpToolHost {
        override fun tools(): List<McpTool> = listOf(
            McpTool(
                name = "echo",
                title = "Echo",
                description = "echoes text",
                inputSchema = JSONObject()
                    .put("type", "object")
                    .put("properties", JSONObject().put("text", JSONObject().put("type", "string"))),
                readOnly = true
            )
        )

        override fun invoke(name: String, args: JSONObject): JSONObject {
            if (name != "echo") throw McpToolException("未知工具: $name")
            return JSONObject()
                .put(
                    "content",
                    JSONArray().put(
                        JSONObject().put("type", "text").put("text", args.optString("text"))
                    )
                )
                .put("isError", false)
        }
    }

    private val dispatcher = McpDispatcher(host, "9.9.9")

    @Test
    fun initialize_negotiatesRequestedVersion() {
        val raw = dispatcher.handle(
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26"}}"""
        )!!
        val response = JSONObject(raw)
        assertEquals("2.0", response.getString("jsonrpc"))
        assertEquals(1, response.getInt("id"))
        val result = response.getJSONObject("result")
        assertEquals("2025-03-26", result.getString("protocolVersion"))
        assertTrue(result.getJSONObject("capabilities").has("tools"))
        assertEquals("virtualstage-mcp", result.getJSONObject("serverInfo").getString("name"))
        assertEquals("9.9.9", result.getJSONObject("serverInfo").getString("version"))
    }

    @Test
    fun initialize_fallsBackToLatestForUnknownVersion() {
        val raw = dispatcher.handle(
            """{"jsonrpc":"2.0","id":"a","method":"initialize","params":{"protocolVersion":"1999-01-01"}}"""
        )!!
        assertEquals("2025-06-18", JSONObject(raw).getJSONObject("result").getString("protocolVersion"))
    }

    @Test
    fun toolsList_exposesNameDescriptionAndSchema() {
        val raw = dispatcher.handle("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""")!!
        val tools = JSONObject(raw).getJSONObject("result").getJSONArray("tools")
        assertEquals(1, tools.length())
        val tool = tools.getJSONObject(0)
        assertEquals("echo", tool.getString("name"))
        assertEquals("Echo", tool.getString("title"))
        assertEquals("object", tool.getJSONObject("inputSchema").getString("type"))
        assertTrue(tool.getJSONObject("annotations").getBoolean("readOnlyHint"))
    }

    @Test
    fun toolsCall_returnsStructuredContent() {
        val raw = dispatcher.handle(
            """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"echo","arguments":{"text":"hi"}}}"""
        )!!
        val result = JSONObject(raw).getJSONObject("result")
        assertEquals("hi", result.getJSONArray("content").getJSONObject(0).getString("text"))
        assertEquals(false, result.getBoolean("isError"))
    }

    @Test
    fun toolsCall_unknownToolBecomesToolError() {
        val raw = dispatcher.handle(
            """{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"nope"}}"""
        )!!
        val result = JSONObject(raw).getJSONObject("result")
        assertTrue(result.getBoolean("isError"))
        assertTrue(result.getJSONArray("content").getJSONObject(0).getString("text").contains("nope"))
    }

    @Test
    fun toolsCall_missingNameIsInvalidParams() {
        val raw = dispatcher.handle(
            """{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{}}"""
        )!!
        val error = JSONObject(raw).getJSONObject("error")
        assertEquals(-32602, error.getInt("code"))
    }

    @Test
    fun notification_returnsNullFor202() {
        assertNull(dispatcher.handle("""{"jsonrpc":"2.0","method":"notifications/initialized"}"""))
    }

    @Test
    fun unknownMethod_returnsMethodNotFound() {
        val raw = dispatcher.handle("""{"jsonrpc":"2.0","id":6,"method":"does/not/exist"}""")!!
        assertEquals(-32601, JSONObject(raw).getJSONObject("error").getInt("code"))
    }

    @Test
    fun invalidJson_returnsParseError() {
        val raw = dispatcher.handle("{not json")!!
        assertEquals(-32700, JSONObject(raw).getJSONObject("error").getInt("code"))
    }

    @Test
    fun batch_returnsOneResponsePerRequestAndSkipsNotifications() {
        val raw = dispatcher.handle(
            """[{"jsonrpc":"2.0","id":7,"method":"ping"},{"jsonrpc":"2.0","method":"notifications/initialized"},{"jsonrpc":"2.0","id":8,"method":"tools/list"}]"""
        )!!
        val batch = JSONArray(raw)
        assertEquals(2, batch.length())
        assertNotNull(batch.getJSONObject(0).get("result"))
        assertEquals(8, batch.getJSONObject(1).getInt("id"))
    }
}
