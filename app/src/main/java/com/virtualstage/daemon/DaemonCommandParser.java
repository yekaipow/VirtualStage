package com.virtualstage.daemon;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Pure-JVM command line parsing and ASCII stream helpers for {@link StageDaemon}.
 */
final class DaemonCommandParser {

    static final class SnapshotRequest {
        final int displayId;
        final int maxEdge;
        final int quality;
        final long knownSeq;

        SnapshotRequest(int displayId, int maxEdge, int quality, long knownSeq) {
            this.displayId = displayId;
            this.maxEdge = maxEdge;
            this.quality = quality;
            this.knownSeq = knownSeq;
        }
    }

    static final class StreamRequest {
        final int displayId;
        final int maxEdge;
        final int quality;
        final int targetFps;

        StreamRequest(int displayId, int maxEdge, int quality, int targetFps) {
            this.displayId = displayId;
            this.maxEdge = maxEdge;
            this.quality = quality;
            this.targetFps = targetFps;
        }
    }

    static final class H264StreamRequest {
        final int displayId;
        final int maxEdge;
        final int bitrateKbps;
        final int targetFps;

        H264StreamRequest(int displayId, int maxEdge, int bitrateKbps, int targetFps) {
            this.displayId = displayId;
            this.maxEdge = maxEdge;
            this.bitrateKbps = bitrateKbps;
            this.targetFps = targetFps;
        }
    }

    static final class InputTapRequest {
        final int displayId;
        final float x;
        final float y;

        InputTapRequest(int displayId, float x, float y) {
            this.displayId = displayId;
            this.x = x;
            this.y = y;
        }
    }

    static final class InputKeyRequest {
        final int displayId;
        final int keyCode;

        InputKeyRequest(int displayId, int keyCode) {
            this.displayId = displayId;
            this.keyCode = keyCode;
        }
    }

    static final class InputSwipeRequest {
        final int displayId;
        final float x1;
        final float y1;
        final float x2;
        final float y2;
        final long durationMs;

        InputSwipeRequest(int displayId, float x1, float y1, float x2, float y2, long durationMs) {
            this.displayId = displayId;
            this.x1 = x1;
            this.y1 = y1;
            this.x2 = x2;
            this.y2 = y2;
            this.durationMs = durationMs;
        }
    }

    static final class InputTextRequest {
        final int displayId;
        final String text;

        InputTextRequest(int displayId, String text) {
            this.displayId = displayId;
            this.text = text;
        }
    }

    static final class DumpUiRequest {
        final int displayId;
        final int maxNodes;

        DumpUiRequest(int displayId, int maxNodes) {
            this.displayId = displayId;
            this.maxNodes = maxNodes;
        }
    }

    static final class TapNodeRequest {
        final int displayId;
        final int nodeId;

        TapNodeRequest(int displayId, int nodeId) {
            this.displayId = displayId;
            this.nodeId = nodeId;
        }
    }

    static final class MuteTaskRequest {
        final int taskId;
        final boolean muted;

        MuteTaskRequest(int taskId, boolean muted) {
            this.taskId = taskId;
            this.muted = muted;
        }
    }

    static final class InputStreamEvent {
        enum Type { TOUCH, KEY, RESET }

        final Type type;
        final char actionChar;
        final int pointerId;
        final float x;
        final float y;
        final int keyCode;

        private InputStreamEvent(Type type, char actionChar, int pointerId, float x, float y, int keyCode) {
            this.type = type;
            this.actionChar = actionChar;
            this.pointerId = pointerId;
            this.x = x;
            this.y = y;
            this.keyCode = keyCode;
        }

        static InputStreamEvent touch(char actionChar, int pointerId, float x, float y) {
            return new InputStreamEvent(Type.TOUCH, actionChar, pointerId, x, y, 0);
        }

        static InputStreamEvent key(int keyCode) {
            return new InputStreamEvent(Type.KEY, '\0', 0, 0f, 0f, keyCode);
        }

        static InputStreamEvent reset() {
            return new InputStreamEvent(Type.RESET, '\0', 0, 0f, 0f, 0);
        }
    }

    private DaemonCommandParser() {
    }

    static int parseInputStreamDisplayId(String cmdLine) {
        String[] parts = splitTokens(cmdLine);
        return parseIntOrDefault(parts, 1, -1);
    }

    static InputTapRequest parseInputTap(String cmdLine) {
        String[] parts = splitTokens(cmdLine);
        if (parts.length < 4) return null;
        int displayId = parseIntOrDefault(parts, 1, -1);
        float x = parseFiniteFloatOrNaN(parts[2]);
        float y = parseFiniteFloatOrNaN(parts[3]);
        if (displayId <= 0 || Float.isNaN(x) || Float.isNaN(y)) {
            return null;
        }
        return new InputTapRequest(displayId, x, y);
    }

    static InputKeyRequest parseInputKey(String cmdLine) {
        String[] parts = splitTokens(cmdLine);
        if (parts.length < 3) return null;
        int displayId = parseIntOrDefault(parts, 1, -1);
        int keyCode = parseIntOrDefault(parts, 2, -1);
        if (displayId <= 0 || keyCode <= 0) {
            return null;
        }
        return new InputKeyRequest(displayId, keyCode);
    }

    static InputSwipeRequest parseInputSwipe(String cmdLine) {
        String[] parts = splitTokens(cmdLine);
        if (parts.length < 6) return null;
        int displayId = parseIntOrDefault(parts, 1, -1);
        float x1 = parseFiniteFloatOrNaN(parts[2]);
        float y1 = parseFiniteFloatOrNaN(parts[3]);
        float x2 = parseFiniteFloatOrNaN(parts[4]);
        float y2 = parseFiniteFloatOrNaN(parts[5]);
        if (displayId <= 0 || Float.isNaN(x1) || Float.isNaN(y1) || Float.isNaN(x2) || Float.isNaN(y2)) {
            return null;
        }
        long durationMs = clampInt((int) parseLongOrDefault(parts, 6, 260L), 30, 5000);
        return new InputSwipeRequest(displayId, x1, y1, x2, y2, durationMs);
    }

    static InputTextRequest parseInputText(String cmdLine) {
        String[] parts = splitTokens(cmdLine);
        if (parts.length < 3) return null;
        int displayId = parseIntOrDefault(parts, 1, -1);
        if (displayId <= 0) return null;
        String decoded;
        try {
            byte[] raw = java.util.Base64.getDecoder().decode(parts[2]);
            decoded = new String(raw, StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return null;
        }
        if (decoded.isEmpty()) return null;
        return new InputTextRequest(displayId, decoded);
    }

    /**
     * DUMP_UI &lt;displayId&gt; [maxNodes]
     * displayId 0 is the physical screen, which is legal for dumping (read-only).
     */
    static DumpUiRequest parseDumpUi(String cmdLine) {
        String[] parts = splitTokens(cmdLine);
        if (parts.length < 2) return null;
        int displayId = parseIntOrDefault(parts, 1, -1);
        if (displayId < 0) return null;
        int maxNodes = clampInt(parseIntOrDefault(parts, 2, 800), 50, 4000);
        return new DumpUiRequest(displayId, maxNodes);
    }

    /** TAP_NODE &lt;displayId&gt; &lt;nodeId&gt; */
    static TapNodeRequest parseTapNode(String cmdLine) {
        String[] parts = splitTokens(cmdLine);
        if (parts.length < 3) return null;
        int displayId = parseIntOrDefault(parts, 1, -1);
        int nodeId = parseIntOrDefault(parts, 2, -1);
        if (displayId < 0 || nodeId < 0) return null;
        return new TapNodeRequest(displayId, nodeId);
    }

    static MuteTaskRequest parseMuteTask(String cmdLine) {
        String[] parts = splitTokens(cmdLine);
        if (parts.length < 3) return null;
        int taskId = parseIntOrDefault(parts, 1, -1);
        if (taskId <= 0) return null;
        String flag = parts[2].trim().toLowerCase();
        boolean muted;
        if ("1".equals(flag) || "true".equals(flag) || "on".equals(flag)) {
            muted = true;
        } else if ("0".equals(flag) || "false".equals(flag) || "off".equals(flag)) {
            muted = false;
        } else {
            return null;
        }
        return new MuteTaskRequest(taskId, muted);
    }

    static InputStreamEvent parseInputStreamLine(String line) {
        String[] parts = splitTokens(line);
        if (parts.length == 0) return null;
        String op = parts[0].toUpperCase();
        if ("R".equals(op)) {
            return InputStreamEvent.reset();
        }
        if ("K".equals(op)) {
            if (parts.length < 2) return null;
            int keyCode = parseIntOrDefault(parts, 1, -1);
            return keyCode > 0 ? InputStreamEvent.key(keyCode) : null;
        }
        if ("T".equals(op)) {
            if (parts.length < 5 || parts[1].length() != 1) return null;
            char action = Character.toUpperCase(parts[1].charAt(0));
            if (action != 'D' && action != 'M' && action != 'U' && action != 'C') {
                return null;
            }
            int pointerId = parseIntOrDefault(parts, 2, -1);
            float x = parseFiniteFloatOrNaN(parts[3]);
            float y = parseFiniteFloatOrNaN(parts[4]);
            if (pointerId < 0 || Float.isNaN(x) || Float.isNaN(y)) {
                return null;
            }
            return InputStreamEvent.touch(action, pointerId, x, y);
        }
        return null;
    }

    static SnapshotRequest parseSnapshotRequest(String cmdLine) {
        String[] parts = splitTokens(cmdLine);
        int displayId = parseIntOrDefault(parts, 1, -1);
        int maxEdge = clampInt(parseIntOrDefault(parts, 2, 320), 64, 2160);
        int quality = clampInt(parseIntOrDefault(parts, 3, 70), 20, 95);
        long knownSeq = parseLongOrDefault(parts, 4, -1L);
        return new SnapshotRequest(displayId, maxEdge, quality, knownSeq);
    }

    static StreamRequest parseStreamRequest(String cmdLine) {
        String[] parts = splitTokens(cmdLine);
        int displayId = parseIntOrDefault(parts, 1, -1);
        int maxEdge = clampInt(parseIntOrDefault(parts, 2, 880), 160, 2160);
        int quality = clampInt(parseIntOrDefault(parts, 3, 78), 25, 95);
        int targetFps = clampInt(parseIntOrDefault(parts, 4, 15), 1, 30);
        return new StreamRequest(displayId, maxEdge, quality, targetFps);
    }

    static H264StreamRequest parseH264StreamRequest(String cmdLine) {
        String[] parts = splitTokens(cmdLine);
        int displayId = parseIntOrDefault(parts, 1, -1);
        int maxEdge = clampInt(parseIntOrDefault(parts, 2, 1280), 320, 2160);
        int bitrateKbps = clampInt(parseIntOrDefault(parts, 3, 6000), 500, 16000);
        int targetFps = clampInt(parseIntOrDefault(parts, 4, 60), 15, 60);
        return new H264StreamRequest(displayId, maxEdge, bitrateKbps, targetFps);
    }

    static String readAsciiLine(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(64);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r' && buf.size() < maxBytes) {
                buf.write(b);
            }
        }
        if (b == -1 && buf.size() == 0) return null;
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    static int parseIntOrDefault(String[] parts, int idx, int def) {
        if (parts == null || idx < 0 || idx >= parts.length) return def;
        try {
            return Integer.parseInt(parts[idx]);
        } catch (Throwable ignored) {
            return def;
        }
    }

    static long parseLongOrDefault(String[] parts, int idx, long def) {
        if (parts == null || idx < 0 || idx >= parts.length) return def;
        try {
            return Long.parseLong(parts[idx]);
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static float parseFiniteFloatOrNaN(String raw) {
        if (raw == null) return Float.NaN;
        try {
            float v = Float.parseFloat(raw);
            return Float.isFinite(v) ? v : Float.NaN;
        } catch (Throwable ignored) {
            return Float.NaN;
        }
    }

    static int clampInt(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private static String[] splitTokens(String cmdLine) {
        if (cmdLine == null) return new String[0];
        String trimmed = cmdLine.trim();
        if (trimmed.isEmpty()) return new String[0];
        return trimmed.split("\\s+");
    }
}
