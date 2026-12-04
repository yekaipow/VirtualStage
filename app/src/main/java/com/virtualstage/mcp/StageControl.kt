package com.virtualstage.mcp

import android.content.Context
import android.graphics.BitmapFactory
import android.view.KeyEvent
import com.virtualstage.daemon.DaemonClient
import java.util.Base64
import java.util.Locale
import org.json.JSONObject

internal data class DisplayTarget(
    val displayId: Int,
    val name: String,
    val width: Int,
    val height: Int,
    val dpi: Int,
    val rotation: Int,
    val taskId: Int,
    val packageName: String,
    val topActivity: String,
    val frameCount: Long,
    val isMain: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject()
        .put("displayId", displayId)
        .put("name", name)
        .put("width", width)
        .put("height", height)
        .put("dpi", dpi)
        .put("rotation", rotation)
        .put("isMain", isMain)
        .put("taskId", taskId)
        .put("packageName", packageName)
        .put("topActivity", topActivity)
        .put("frameCount", frameCount)
}

internal class DisplaysPayload(
    val main: DisplayTarget?,
    val displays: List<DisplayTarget>,
    val inputReady: Boolean
)

/** Result of a daemon call that is allowed to fail softly (root UI backend may be absent). */
internal data class DaemonResult(val json: JSONObject?, val error: String?)

/**
 * Thin, error-normalising facade over the root daemon command socket.
 * Every call returns parsed JSON or throws [McpToolException] with a message that
 * can be surfaced to the MCP client verbatim.
 */
internal object StageControl {

    fun displays(context: Context): DisplaysPayload {
        val raw = command(context, "DISPLAYS")
        val root = try {
            JSONObject(raw)
        } catch (_: Throwable) {
            throw McpToolException("daemon returned malformed DISPLAYS payload")
        }
        if (!root.optBoolean("ok", false)) {
            throw McpToolException(root.optString("error", "daemon rejected DISPLAYS"))
        }

        val mainObj = root.optJSONObject("main")
        val main = mainObj?.let {
            DisplayTarget(
                displayId = it.optInt("displayId", 0),
                name = it.optString("name", "main"),
                width = it.optInt("width", 0),
                height = it.optInt("height", 0),
                dpi = it.optInt("dpi", 0),
                rotation = it.optInt("rotation", 0),
                taskId = -1,
                packageName = "",
                topActivity = "",
                frameCount = 0L,
                isMain = true
            )
        }

        val array = root.optJSONArray("displays")
        val displays = ArrayList<DisplayTarget>(array?.length() ?: 0)
        if (array != null) {
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                displays.add(
                    DisplayTarget(
                        displayId = obj.optInt("displayId", -1),
                        name = obj.optString("name", ""),
                        width = obj.optInt("width", 0),
                        height = obj.optInt("height", 0),
                        dpi = obj.optInt("dpi", 0),
                        rotation = obj.optInt("rotation", 0),
                        taskId = obj.optInt("taskId", -1),
                        packageName = obj.optString("packageName", ""),
                        topActivity = obj.optString("topActivity", ""),
                        frameCount = obj.optLong("frameCount", 0L)
                    )
                )
            }
        }
        return DisplaysPayload(main, displays, root.optBoolean("inputReady", false))
    }

    /**
     * Resolves the target display: explicit argument > persisted selection > the
     * only available virtual display. Main display (0) is only allowed for read-only
     * operations such as [dump].
     */
    fun resolveDisplay(
        context: Context,
        args: JSONObject,
        allowMain: Boolean,
        mainAction: String = "输入注入"
    ): Pair<DisplayTarget, DisplaysPayload> {
        val payload = displays(context)
        val explicit = if (args.has("displayId")) args.optInt("displayId", -1) else -1

        if (explicit == 0 && allowMain) {
            val main = payload.main ?: throw McpToolException("main display information unavailable")
            return main to payload
        }
        if (explicit == 0) {
            throw McpToolException(
                "displayId=0 是物理主屏，${mainAction}只支持虚拟屏。请用 list_displays 里的虚拟屏 displayId。"
            )
        }

        val selected = McpPrefs.selectedDisplay(context)
        val candidate = when {
            explicit > 0 -> payload.displays.firstOrNull { it.displayId == explicit }
            selected > 0 -> payload.displays.firstOrNull { it.displayId == selected }
            payload.displays.size == 1 -> payload.displays.first()
            else -> null
        }

        if (candidate == null) {
            val available = payload.displays.joinToString(", ") {
                "#${it.displayId}${if (it.packageName.isNotEmpty()) "(${it.packageName})" else ""}"
            }
            val hint = when {
                payload.displays.isEmpty() ->
                    "当前没有虚拟屏。请先在 VirtualStage 里把一个应用挂起到虚拟屏，或调用 stage_app。"
                explicit > 0 -> "displayId=$explicit 不存在。"
                else -> "存在多个虚拟屏，请先调用 select_display 指定目标。"
            }
            throw McpToolException("$hint 可用虚拟屏: ${available.ifEmpty { "无" }}")
        }
        return candidate to payload
    }

    fun selectDisplay(context: Context, displayId: Int): DisplayTarget {
        val payload = displays(context)
        val target = payload.displays.firstOrNull { it.displayId == displayId }
            ?: throw McpToolException(
                "displayId=$displayId 不是可用的虚拟屏。可用: " +
                    payload.displays.joinToString(", ") { "#${it.displayId}" }.ifEmpty { "无" }
            )
        McpPrefs.setSelectedDisplay(context, displayId)
        return target
    }

    fun tap(context: Context, displayId: Int, x: Float, y: Float, durationMs: Long): JSONObject {
        if (durationMs in 1..29) throw McpToolException("durationMs 至少 30，或省略表示普通点击")
        val command = if (durationMs >= 30) {
            "INPUT_SWIPE $displayId ${fmt(x)} ${fmt(y)} ${fmt(x)} ${fmt(y)} $durationMs"
        } else {
            "INPUT_TAP $displayId ${fmt(x)} ${fmt(y)}"
        }
        val result = simple(context, command, "INPUT_TAP")
        return JSONObject()
            .put("displayId", displayId)
            .put("x", x)
            .put("y", y)
            .put("injected", result.optBoolean("injected", false))
            .put("gesture", if (durationMs >= 30) "long_press" else "tap")
    }

    fun swipe(
        context: Context,
        displayId: Int,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long
    ): JSONObject {
        val result = simple(
            context,
            "INPUT_SWIPE $displayId ${fmt(x1)} ${fmt(y1)} ${fmt(x2)} ${fmt(y2)} $durationMs",
            "INPUT_SWIPE"
        )
        return JSONObject()
            .put("displayId", displayId)
            .put("from", JSONObject().put("x", x1).put("y", y1))
            .put("to", JSONObject().put("x", x2).put("y", y2))
            .put("durationMs", durationMs)
            .put("injected", result.optBoolean("injected", false))
    }

    fun key(context: Context, displayId: Int, keyCode: Int, keyName: String): JSONObject {
        val result = simple(context, "INPUT_KEY $displayId $keyCode", "INPUT_KEY")
        return JSONObject()
            .put("displayId", displayId)
            .put("key", keyName)
            .put("keyCode", keyCode)
            .put("injected", result.optBoolean("injected", false))
    }

    fun text(context: Context, displayId: Int, text: String): JSONObject {
        if (text.isEmpty()) throw McpToolException("text 不能为空")
        if (text.length > MAX_TEXT_LENGTH) {
            throw McpToolException("text 超过 $MAX_TEXT_LENGTH 字符上限，请分段发送")
        }
        var dispatched = 0
        var offset = 0
        while (offset < text.length) {
            val end = minOf(offset + TEXT_CHUNK, text.length)
            // Avoid splitting a surrogate pair across chunks.
            val safeEnd = if (end < text.length && Character.isHighSurrogate(text[end - 1])) end - 1 else end
            val chunk = text.substring(offset, safeEnd)
            if (chunk.isNotEmpty()) {
                val encoded = Base64.getEncoder().encodeToString(chunk.toByteArray(Charsets.UTF_8))
                val result = simple(context, "INPUT_TEXT $displayId $encoded", "INPUT_TEXT")
                dispatched += result.optInt("dispatched", 0)
            }
            offset = maxOf(safeEnd, offset + 1)
        }
        return JSONObject()
            .put("displayId", displayId)
            .put("requested", text.length)
            .put("dispatched", dispatched)
    }

    fun screenshot(context: Context, target: DisplayTarget, maxEdge: Int, quality: Int): JSONObject {
        if (!DaemonClient.ensureDaemonRunning(context)) {
            throw McpToolException("后台守护进程未运行，且启动失败（需要 Root 授权）")
        }
        val shot = DaemonClient.fetchSnapshotJpeg(target.displayId, maxEdge, quality)
            ?: throw McpToolException(
                "截屏失败：displayId=${target.displayId} 没有可用画面帧" +
                    "（虚拟屏刚创建、应用还没绘制，或已被释放）"
            )
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(shot.jpeg, 0, shot.jpeg.size, bounds)
        return JSONObject()
            .put("displayId", target.displayId)
            .put("format", "jpeg")
            .put("mimeType", "image/jpeg")
            .put("width", bounds.outWidth)
            .put("height", bounds.outHeight)
            .put("displayWidth", shot.displayWidth)
            .put("displayHeight", shot.displayHeight)
            .put("maxEdge", maxEdge)
            .put("quality", quality)
            .put("bytes", shot.jpeg.size)
            .put("frameSeq", shot.frameSeq)
            .put("base64", Base64.getEncoder().encodeToString(shot.jpeg))
    }

    /**
     * Reads the hierarchy through the root daemon (UiAutomation in the root process), so no
     * accessibility service has to be enabled by the user. Fails softly: the caller decides
     * whether to fall back to [UiHierarchy].
     */
    fun dumpRoot(displayId: Int, maxNodes: Int): DaemonResult {
        val command = "DUMP_UI $displayId $maxNodes"
        return callSoftly(command, DUMP_TIMEOUT_MS, "DUMP_UI")
    }

    /** Activates a node from the most recent root dump; the daemon picks the best strategy. */
    fun tapNodeRoot(displayId: Int, nodeId: Int): DaemonResult =
        callSoftly("TAP_NODE $displayId $nodeId", 6000, "TAP_NODE")

    /** Commits text through the root accessibility node (supports non-ASCII, no service needed). */
    fun setTextRoot(displayId: Int, text: String): DaemonResult {
        if (text.isEmpty() || text.length > ROOT_TEXT_LIMIT) {
            return DaemonResult(null, "text length ${text.length} outside root set-text range")
        }
        val encoded = Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))
        return callSoftly("TEXT_UI $displayId $encoded", 6000, "TEXT_UI")
    }

    fun stageApp(context: Context, packageName: String): JSONObject {
        val result = simple(context, "STAGE_PKG $packageName", "STAGE_PKG")
        return JSONObject()
            .put("packageName", packageName)
            .put("stagedTaskId", result.optInt("stagedTaskId", -1))
            .put("displays", displays(context).displays.map { it.toJson() }.let { org.json.JSONArray(it) })
    }

    fun unstage(context: Context, taskId: Int, all: Boolean): JSONObject {
        if (all) {
            simple(context, "UNSTAGE_ALL", "UNSTAGE_ALL")
            return JSONObject().put("unstagedAll", true)
        }
        if (taskId <= 0) throw McpToolException("需要 taskId，或设置 all=true 归还全部挂起任务")
        simple(context, "UNSTAGE $taskId", "UNSTAGE")
        return JSONObject().put("taskId", taskId).put("unstaged", true)
    }

    fun keyCodeFor(name: String): Int? = KEY_CODES[name.trim().uppercase(Locale.US)]

    private fun simple(context: Context, command: String, label: String): JSONObject {
        val raw = command(context, command)
        val obj = try {
            JSONObject(raw)
        } catch (_: Throwable) {
            throw McpToolException("$label 返回了无法解析的响应")
        }
        if (!obj.optBoolean("ok", false)) {
            throw McpToolException(obj.optString("error", "$label 被 daemon 拒绝"))
        }
        return obj
    }

    private fun callSoftly(command: String, timeoutMs: Int, label: String): DaemonResult {
        val raw = try {
            DaemonClient.sendCommand(command, timeoutMs)
        } catch (t: Throwable) {
            return DaemonResult(null, t.message ?: "$label failed")
        } ?: return DaemonResult(null, "daemon not reachable")
        val obj = try {
            JSONObject(raw)
        } catch (_: Throwable) {
            return DaemonResult(null, "$label returned malformed payload")
        }
        if (obj.has("error")) return DaemonResult(null, obj.optString("error", "$label failed"))
        return DaemonResult(obj, null)
    }

    private fun command(context: Context, command: String): String {
        val existing = DaemonClient.sendCommand(command)
        if (existing != null) return existing
        if (!DaemonClient.ensureDaemonRunning(context)) {
            throw McpToolException("后台守护进程未运行，且启动失败（需要 Root 授权）")
        }
        return DaemonClient.sendCommand(command)
            ?: throw McpToolException("无法连接后台守护进程（需要 Root）")
    }

    private fun fmt(value: Float): String = String.format(Locale.US, "%.1f", value)

    private const val TEXT_CHUNK = 200
    private const val DUMP_TIMEOUT_MS = 15_000

    /** Root set-text travels as one base64 socket line, capped by the daemon's 4KB reader. */
    private const val ROOT_TEXT_LIMIT = 1200
    private const val MAX_TEXT_LENGTH = 4000

    private val KEY_CODES = mapOf(
        "BACK" to KeyEvent.KEYCODE_BACK,
        "HOME" to KeyEvent.KEYCODE_HOME,
        "ENTER" to KeyEvent.KEYCODE_ENTER,
        "TAB" to KeyEvent.KEYCODE_TAB,
        "SPACE" to KeyEvent.KEYCODE_SPACE,
        "DEL" to KeyEvent.KEYCODE_DEL,
        "FORWARD_DEL" to KeyEvent.KEYCODE_FORWARD_DEL,
        "ESCAPE" to KeyEvent.KEYCODE_ESCAPE,
        "MENU" to KeyEvent.KEYCODE_MENU,
        "APP_SWITCH" to KeyEvent.KEYCODE_APP_SWITCH,
        "DPAD_UP" to KeyEvent.KEYCODE_DPAD_UP,
        "DPAD_DOWN" to KeyEvent.KEYCODE_DPAD_DOWN,
        "DPAD_LEFT" to KeyEvent.KEYCODE_DPAD_LEFT,
        "DPAD_RIGHT" to KeyEvent.KEYCODE_DPAD_RIGHT,
        "DPAD_CENTER" to KeyEvent.KEYCODE_DPAD_CENTER,
        "PAGE_UP" to KeyEvent.KEYCODE_PAGE_UP,
        "PAGE_DOWN" to KeyEvent.KEYCODE_PAGE_DOWN,
        "MOVE_HOME" to KeyEvent.KEYCODE_MOVE_HOME,
        "MOVE_END" to KeyEvent.KEYCODE_MOVE_END
    )
}
