package com.virtualstage.mcp

import org.json.JSONArray
import org.json.JSONObject

/** Declarative description of one MCP tool. */
class McpTool(
    val name: String,
    val title: String,
    val description: String,
    val inputSchema: JSONObject,
    val readOnly: Boolean = false,
    val destructive: Boolean = false
)

/** Raised by tool implementations for expected, user-facing failures. */
class McpToolException(message: String) : Exception(message)

/** Tools are implemented by [VirtualStageMcpHost]; this keeps the transport testable. */
interface McpToolHost {
    fun tools(): List<McpTool>

    @Throws(McpToolException::class)
    fun invoke(name: String, args: JSONObject): JSONObject
}

/**
 * JSON-RPC 2.0 dispatcher for the MCP `initialize` / `tools/list` / `tools/call`
 * surface. Returns `null` when the payload was notification-only (HTTP 202).
 */
class McpDispatcher(
    private val host: McpToolHost,
    private val serverVersion: String
) {
    fun handle(payload: String): String? {
        val text = payload.trim()
        if (text.isEmpty()) return errorResponse(null, PARSE_ERROR, "empty payload").toString()
        return if (text.startsWith("[")) handleBatch(text) else handleSingle(text)
    }

    private fun handleSingle(text: String): String? {
        val message = try {
            JSONObject(text)
        } catch (_: Throwable) {
            return errorResponse(null, PARSE_ERROR, "invalid JSON payload").toString()
        }
        return handleMessage(message)?.toString()
    }

    private fun handleBatch(text: String): String? {
        val batch = try {
            JSONArray(text)
        } catch (_: Throwable) {
            return errorResponse(null, PARSE_ERROR, "invalid JSON payload").toString()
        }
        if (batch.length() == 0) return errorResponse(null, INVALID_REQUEST, "empty batch").toString()
        val responses = JSONArray()
        for (i in 0 until batch.length()) {
            val message = batch.optJSONObject(i) ?: continue
            val response = handleMessage(message) ?: continue
            responses.put(response)
        }
        return if (responses.length() == 0) null else responses.toString()
    }

    private fun handleMessage(message: JSONObject): JSONObject? {
        val hasId = message.has("id") && message.opt("id") != JSONObject.NULL
        val id = if (hasId) message.opt("id") else null
        val method = message.optString("method", "")
        if (method.isEmpty()) {
            return if (hasId) errorResponse(id, INVALID_REQUEST, "missing method") else null
        }
        if (!hasId) {
            // notifications/initialized, notifications/cancelled, ... need no reply
            return null
        }
        return when (method) {
            "initialize" -> okResponse(id, initializeResult(message.optJSONObject("params")))
            "ping" -> okResponse(id, JSONObject())
            "tools/list" -> okResponse(id, toolsListResult())
            "tools/call" -> toolsCall(id, message.optJSONObject("params"))
            "resources/list", "prompts/list" ->
                errorResponse(id, METHOD_NOT_FOUND, "this server only exposes tools")
            else -> errorResponse(id, METHOD_NOT_FOUND, "method not found: $method")
        }
    }

    private fun initializeResult(params: JSONObject?): JSONObject {
        val requested = params?.optString("protocolVersion").orEmpty()
        val negotiated = if (requested in SUPPORTED_PROTOCOLS) requested else LATEST_PROTOCOL
        return JSONObject()
            .put("protocolVersion", negotiated)
            .put(
                "capabilities",
                JSONObject().put("tools", JSONObject().put("listChanged", false))
            )
            .put(
                "serverInfo",
                JSONObject()
                    .put("name", "virtualstage-mcp")
                    .put("title", "VirtualStage MCP")
                    .put("version", serverVersion)
            )
            .put("instructions", INSTRUCTIONS)
    }

    private fun toolsListResult(): JSONObject {
        val array = JSONArray()
        for (tool in host.tools()) {
            array.put(
                JSONObject()
                    .put("name", tool.name)
                    .put("title", tool.title)
                    .put("description", tool.description)
                    .put("inputSchema", tool.inputSchema)
                    .put(
                        "annotations",
                        JSONObject()
                            .put("readOnlyHint", tool.readOnly)
                            .put("destructiveHint", tool.destructive)
                            .put("openWorldHint", false)
                    )
            )
        }
        return JSONObject().put("tools", array)
    }

    private fun toolsCall(id: Any?, params: JSONObject?): JSONObject {
        val name = params?.optString("name").orEmpty()
        if (name.isEmpty()) return errorResponse(id, INVALID_PARAMS, "missing tool name")
        val arguments = params?.optJSONObject("arguments") ?: JSONObject()
        val result = try {
            host.invoke(name, arguments)
        } catch (t: Throwable) {
            return okResponse(id, toolErrorResult(t.message ?: t.javaClass.simpleName))
        }
        return okResponse(id, result)
    }

    private fun okResponse(id: Any?, result: JSONObject): JSONObject = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", id ?: JSONObject.NULL)
        .put("result", result)

    private fun errorResponse(id: Any?, code: Int, message: String): JSONObject = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", id ?: JSONObject.NULL)
        .put(
            "error",
            JSONObject().put("code", code).put("message", message)
        )

    private fun toolErrorResult(message: String): JSONObject = JSONObject()
        .put(
            "content",
            JSONArray().put(
                JSONObject().put("type", "text").put("text", message)
            )
        )
        .put("isError", true)

    private companion object {
        const val PARSE_ERROR = -32700
        const val INVALID_REQUEST = -32600
        const val METHOD_NOT_FOUND = -32601
        const val INVALID_PARAMS = -32602
        const val LATEST_PROTOCOL = "2025-06-18"
        val SUPPORTED_PROTOCOLS = setOf("2025-06-18", "2025-03-26", "2024-11-05")

        const val INSTRUCTIONS =
            "VirtualStage MCP exposes the phone's staged virtual displays. " +
                "Workflow: call list_displays to see virtual displays (displayId, size, staged app), " +
                "call select_display to pin a default target, then use dump to read the UI tree, " +
                "tap / swipe / key / text to interact, and tap_node to click a node from the last dump. " +
                "All input is injected into the chosen virtual display only, so the physical screen keeps working. " +
                "dump requires the VirtualStage Accessibility service to be enabled in system settings."
    }
}
