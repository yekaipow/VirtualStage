package com.virtualstage.mcp

import java.net.BindException
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.After
import org.junit.Test

/**
 * The settings screen asks for a fixed port, but on a real device that port is
 * often already taken (a previous instance, another app, a debug proxy). Binding
 * must degrade to a nearby free port instead of failing the whole feature.
 */
class McpPortFallbackTest {

    private lateinit var primary: McpHttpServer

    @Before
    fun setUp() {
        primary = McpHttpServer(0, "") { """{"jsonrpc":"2.0","id":1,"result":{}}""" }
        primary.start()
    }

    @After
    fun tearDown() {
        primary.stop()
    }

    private fun health(port: Int): Boolean {
        val connection = URL("http://127.0.0.1:$port/health").openConnection() as HttpURLConnection
        connection.connectTimeout = 2000
        connection.readTimeout = 2000
        return try {
            val code = connection.responseCode
            val text = connection.inputStream.bufferedReader().use { it.readText() }
            code == 200 && JSONObject(text).getBoolean("ok")
        } finally {
            connection.disconnect()
        }
    }

    @Test
    fun busyPort_movesToNextFreePort() {
        val taken = primary.boundPort
        val second = McpHttpServer(taken, "") { """{"jsonrpc":"2.0","id":1,"result":{}}""" }
        try {
            second.start()
            assertTrue(second.isRunning)
            assertNotEquals(taken, second.boundPort)
            assertTrue(second.fellBack)
            assertTrue("fallback port should serve /health", health(second.boundPort))
        } finally {
            second.stop()
        }
    }

    @Test
    fun shiftingDisabled_stillFails() {
        val taken = primary.boundPort
        val strict = McpHttpServer(taken, "", shiftOnConflict = false) { "" }
        try {
            strict.start()
            fail("binding a busy port without fallback must throw")
        } catch (expected: BindException) {
            assertFalse(strict.isRunning)
            assertTrue(strict.lastError.contains("EADDRINUSE") || strict.lastError.contains("already in use"))
        } finally {
            strict.stop()
        }
    }

    @Test
    fun ephemeralPort_isNotAFallback() {
        val fresh = McpHttpServer(0, "") { "" }
        try {
            fresh.start()
            assertFalse(fresh.fellBack)
            assertTrue(fresh.boundPort > 0)
        } finally {
            fresh.stop()
        }
    }
}
