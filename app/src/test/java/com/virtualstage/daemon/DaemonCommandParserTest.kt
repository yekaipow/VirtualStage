package com.virtualstage.daemon

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DaemonCommandParserTest {

    @Test
    fun parseSnapshotRequest_defaultsAndClamping() {
        val defaults = DaemonCommandParser.parseSnapshotRequest("SNAPSHOT_BIN")
        assertEquals(-1, defaults.displayId)
        assertEquals(320, defaults.maxEdge)
        assertEquals(70, defaults.quality)
        assertEquals(-1L, defaults.knownSeq)

        val explicit = DaemonCommandParser.parseSnapshotRequest("SNAPSHOT_BIN 8 720 85 123")
        assertEquals(8, explicit.displayId)
        assertEquals(720, explicit.maxEdge)
        assertEquals(85, explicit.quality)
        assertEquals(123L, explicit.knownSeq)

        val clamped = DaemonCommandParser.parseSnapshotRequest("SNAPSHOT_BIN 4 9999 5 0")
        assertEquals(4, clamped.displayId)
        assertEquals(2160, clamped.maxEdge)
        assertEquals(20, clamped.quality)
        assertEquals(0L, clamped.knownSeq)

        val malformed = DaemonCommandParser.parseSnapshotRequest("SNAPSHOT_BIN abc xyz foo bar")
        assertEquals(-1, malformed.displayId)
        assertEquals(320, malformed.maxEdge)
        assertEquals(70, malformed.quality)
        assertEquals(-1L, malformed.knownSeq)
    }

    @Test
    fun parseStreamRequest_defaultsAndClamping() {
        val defaults = DaemonCommandParser.parseStreamRequest("PREVIEW_STREAM 5")
        assertEquals(5, defaults.displayId)
        assertEquals(880, defaults.maxEdge)
        assertEquals(78, defaults.quality)
        assertEquals(15, defaults.targetFps)

        val explicit = DaemonCommandParser.parseStreamRequest("PREVIEW_STREAM 9 960 80 12")
        assertEquals(9, explicit.displayId)
        assertEquals(960, explicit.maxEdge)
        assertEquals(80, explicit.quality)
        assertEquals(12, explicit.targetFps)

        val clamped = DaemonCommandParser.parseStreamRequest("PREVIEW_STREAM 9 50 100 60")
        assertEquals(160, clamped.maxEdge)
        assertEquals(95, clamped.quality)
        assertEquals(30, clamped.targetFps)

        val malformed = DaemonCommandParser.parseStreamRequest("PREVIEW_STREAM bad a b c")
        assertEquals(-1, malformed.displayId)
        assertEquals(880, malformed.maxEdge)
        assertEquals(78, malformed.quality)
        assertEquals(15, malformed.targetFps)
    }

    @Test
    fun readAsciiLine_handlesNewlinesCrlfEofAndCap() {
        fun stream(s: String) = ByteArrayInputStream(s.toByteArray(StandardCharsets.UTF_8))

        assertEquals("PING", DaemonCommandParser.readAsciiLine(stream("PING\n"), 4096))
        assertEquals("STATUS", DaemonCommandParser.readAsciiLine(stream("STATUS\r\nEXTRA"), 4096))
        assertEquals("EOF_NO_NL", DaemonCommandParser.readAsciiLine(stream("EOF_NO_NL"), 4096))
        assertNull(DaemonCommandParser.readAsciiLine(stream(""), 4096))
        assertEquals("1234", DaemonCommandParser.readAsciiLine(stream("12345678\n"), 4))
    }

    @Test
    fun parseInputCommands_validAndInvalid() {
        assertEquals(5, DaemonCommandParser.parseInputStreamDisplayId("INPUT_STREAM 5"))
        assertEquals(-1, DaemonCommandParser.parseInputStreamDisplayId("INPUT_STREAM bad"))

        val tap = DaemonCommandParser.parseInputTap("INPUT_TAP 6 360.5 640.25")
        assertEquals(6, tap.displayId)
        assertEquals(360.5f, tap.x, 0.01f)
        assertEquals(640.25f, tap.y, 0.01f)
        assertNull(DaemonCommandParser.parseInputTap("INPUT_TAP 0 10 20"))
        assertNull(DaemonCommandParser.parseInputTap("INPUT_TAP 6 NaN 20"))
        assertNull(DaemonCommandParser.parseInputTap("INPUT_TAP 6 10"))

        val key = DaemonCommandParser.parseInputKey("INPUT_KEY 6 4")
        assertEquals(6, key.displayId)
        assertEquals(4, key.keyCode)
        assertNull(DaemonCommandParser.parseInputKey("INPUT_KEY 6 0"))
        assertNull(DaemonCommandParser.parseInputKey("INPUT_KEY -1 4"))
    }

    @Test
    fun parseInputStreamLine_touchKeyResetAndMalformed() {
        val touch = DaemonCommandParser.parseInputStreamLine("T D 0 123.4 567.8")!!
        assertEquals(DaemonCommandParser.InputStreamEvent.Type.TOUCH, touch.type)
        assertEquals('D', touch.actionChar)
        assertEquals(0, touch.pointerId)
        assertEquals(123.4f, touch.x, 0.01f)
        assertEquals(567.8f, touch.y, 0.01f)

        val key = DaemonCommandParser.parseInputStreamLine("K 4")!!
        assertEquals(DaemonCommandParser.InputStreamEvent.Type.KEY, key.type)
        assertEquals(4, key.keyCode)

        val reset = DaemonCommandParser.parseInputStreamLine("R")!!
        assertEquals(DaemonCommandParser.InputStreamEvent.Type.RESET, reset.type)

        assertNull(DaemonCommandParser.parseInputStreamLine(""))
        assertNull(DaemonCommandParser.parseInputStreamLine("T X 0 10 20"))
        assertNull(DaemonCommandParser.parseInputStreamLine("T D -1 10 20"))
        assertNull(DaemonCommandParser.parseInputStreamLine("T M 0 Infinity 20"))
        assertNull(DaemonCommandParser.parseInputStreamLine("K 0"))
        assertNull(DaemonCommandParser.parseInputStreamLine("UNKNOWN 1 2"))
    }

    @Test
    fun parseH264StreamRequest_defaultsAndClamping() {
        val defaults = DaemonCommandParser.parseH264StreamRequest("PREVIEW_H264 4")
        assertEquals(4, defaults.displayId)
        assertEquals(1280, defaults.maxEdge)
        assertEquals(6000, defaults.bitrateKbps)
        assertEquals(60, defaults.targetFps)

        val clamped = DaemonCommandParser.parseH264StreamRequest("PREVIEW_H264 7 9999 99999 120")
        assertEquals(7, clamped.displayId)
        assertEquals(2160, clamped.maxEdge)
        assertEquals(16000, clamped.bitrateKbps)
        assertEquals(60, clamped.targetFps)

        val low = DaemonCommandParser.parseH264StreamRequest("PREVIEW_H264 bad 100 100 5")
        assertEquals(-1, low.displayId)
        assertEquals(320, low.maxEdge)
        assertEquals(500, low.bitrateKbps)
        assertEquals(15, low.targetFps)
    }

    @Test
    fun parseMuteTask_validAndInvalid() {
        val m1 = DaemonCommandParser.parseMuteTask("MUTE_TASK 42 1")!!
        assertEquals(42, m1.taskId)
        assertEquals(true, m1.muted)

        val m0 = DaemonCommandParser.parseMuteTask("MUTE_TASK 42 false")!!
        assertEquals(42, m0.taskId)
        assertEquals(false, m0.muted)

        assertNull(DaemonCommandParser.parseMuteTask("MUTE_TASK 0 1"))
        assertNull(DaemonCommandParser.parseMuteTask("MUTE_TASK 42 maybe"))
        assertNull(DaemonCommandParser.parseMuteTask("MUTE_TASK 42"))
    }

    @Test
    fun parseInputSwipe_validAndClamped() {
        val swipe = DaemonCommandParser.parseInputSwipe("INPUT_SWIPE 3 100.5 200 300 800 240")!!
        assertEquals(3, swipe.displayId)
        assertEquals(100.5f, swipe.x1, 0.001f)
        assertEquals(200f, swipe.y1, 0.001f)
        assertEquals(300f, swipe.x2, 0.001f)
        assertEquals(800f, swipe.y2, 0.001f)
        assertEquals(240L, swipe.durationMs)

        val defaults = DaemonCommandParser.parseInputSwipe("INPUT_SWIPE 5 0 0 10 10")!!
        assertEquals(260L, defaults.durationMs)

        val clamped = DaemonCommandParser.parseInputSwipe("INPUT_SWIPE 5 0 0 10 10 99999")!!
        assertEquals(5000L, clamped.durationMs)

        assertNull(DaemonCommandParser.parseInputSwipe("INPUT_SWIPE 0 0 0 10 10"))
        assertNull(DaemonCommandParser.parseInputSwipe("INPUT_SWIPE 5 0 0 10"))
        assertNull(DaemonCommandParser.parseInputSwipe("INPUT_SWIPE 5 0 NaN 10 10"))
    }

    @Test
    fun parseInputText_decodesBase64() {
        val b64 = java.util.Base64.getEncoder()
            .encodeToString("你好 A1".toByteArray(Charsets.UTF_8))
        val req = DaemonCommandParser.parseInputText("INPUT_TEXT 7 $b64")!!
        assertEquals(7, req.displayId)
        assertEquals("你好 A1", req.text)

        assertNull(DaemonCommandParser.parseInputText("INPUT_TEXT 0 $b64"))
        assertNull(DaemonCommandParser.parseInputText("INPUT_TEXT 7"))
        assertNull(DaemonCommandParser.parseInputText("INPUT_TEXT 7 %%%not-base64%%%"))
    }

    @Test
    fun parseDumpUi_appliesDefaultsAndClamps() {
        val defaults = DaemonCommandParser.parseDumpUi("DUMP_UI 12")!!
        assertEquals(12, defaults.displayId)
        assertEquals(800, defaults.maxNodes)

        // 0 is the physical display: allowed for read-only dumping.
        val main = DaemonCommandParser.parseDumpUi("DUMP_UI 0 4000")!!
        assertEquals(0, main.displayId)
        assertEquals(4000, main.maxNodes)

        assertEquals(50, DaemonCommandParser.parseDumpUi("DUMP_UI 12 1")!!.maxNodes)
        assertEquals(4000, DaemonCommandParser.parseDumpUi("DUMP_UI 12 99999")!!.maxNodes)
        assertEquals(800, DaemonCommandParser.parseDumpUi("DUMP_UI 12 abc")!!.maxNodes)

        assertNull(DaemonCommandParser.parseDumpUi("DUMP_UI"))
        assertNull(DaemonCommandParser.parseDumpUi("DUMP_UI -3"))
        assertNull(DaemonCommandParser.parseDumpUi("DUMP_UI abc"))
    }

    @Test
    fun parseTapNode_requiresDisplayAndNode() {
        val req = DaemonCommandParser.parseTapNode("TAP_NODE 5 3")!!
        assertEquals(5, req.displayId)
        assertEquals(3, req.nodeId)

        assertEquals(0, DaemonCommandParser.parseTapNode("TAP_NODE 0 0")!!.displayId)
        assertNull(DaemonCommandParser.parseTapNode("TAP_NODE 5"))
        assertNull(DaemonCommandParser.parseTapNode("TAP_NODE x 3"))
        assertNull(DaemonCommandParser.parseTapNode("TAP_NODE 5 -1"))
    }
}
