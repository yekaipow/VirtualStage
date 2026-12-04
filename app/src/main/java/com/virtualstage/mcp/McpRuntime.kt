package com.virtualstage.mcp

/**
 * Live status of the in-app MCP server, read by the settings UI.
 * The HTTP server itself lives in [McpHttpServer].
 */
object McpRuntime {
    @Volatile
    var server: McpHttpServer? = null

    @Volatile
    var lastError: String = ""

    @Volatile
    var startedAt: Long = 0L

    /** True while the 1px off-screen keep-alive window is attached. */
    @Volatile
    var keepAliveActive: Boolean = false

    val isRunning: Boolean
        get() = server?.isRunning == true

    val port: Int
        get() = server?.boundPort ?: -1

    /** Port the user configured; may differ from [port] after a busy-port fallback. */
    val requestedPort: Int
        get() = server?.port ?: -1

    val fellBack: Boolean
        get() = server?.fellBack == true

    val requestCount: Int
        get() = server?.requestCount?.get() ?: 0

    val lastRequestAt: Long
        get() = server?.lastRequestAt ?: 0L

    val toolCallCount: Int
        get() = server?.toolCallCount?.get() ?: 0
}
