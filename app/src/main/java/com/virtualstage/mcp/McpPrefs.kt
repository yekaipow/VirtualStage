package com.virtualstage.mcp

import android.content.Context
import android.content.SharedPreferences

/**
 * Persisted MCP server settings. Kept out of [com.virtualstage.model.StageConfig]
 * because MCP is a host-side automation surface, not a device staging behaviour.
 */
object McpPrefs {
    private const val FILE = "virtualstage_mcp"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_PORT = "port"
    private const val KEY_TOKEN = "token"
    private const val KEY_SELECTED_DISPLAY = "selected_display"

    const val DEFAULT_PORT = 8765
    const val MIN_PORT = 1024
    const val MAX_PORT = 65535

    fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun port(context: Context): Int {
        val raw = prefs(context).getInt(KEY_PORT, DEFAULT_PORT)
        return if (raw in MIN_PORT..MAX_PORT) raw else DEFAULT_PORT
    }

    fun setPort(context: Context, port: Int) {
        val safe = if (port in MIN_PORT..MAX_PORT) port else DEFAULT_PORT
        prefs(context).edit().putInt(KEY_PORT, safe).apply()
    }

    fun token(context: Context): String = prefs(context).getString(KEY_TOKEN, "").orEmpty()

    fun setToken(context: Context, token: String) {
        prefs(context).edit().putString(KEY_TOKEN, token.trim()).apply()
    }

    /** Display 0 is the main screen; -1 means "no explicit selection". */
    fun selectedDisplay(context: Context): Int = prefs(context).getInt(KEY_SELECTED_DISPLAY, -1)

    fun setSelectedDisplay(context: Context, displayId: Int) {
        prefs(context).edit().putInt(KEY_SELECTED_DISPLAY, displayId).apply()
    }

    fun endpoint(context: Context): String = endpoint(port(context))

    fun endpoint(port: Int): String = "http://127.0.0.1:$port/mcp"

    /** Port currently accepting connections, falling back to the configured one when stopped. */
    fun activePort(context: Context): Int {
        val live = McpRuntime.port
        return if (live > 0) live else port(context)
    }
}
