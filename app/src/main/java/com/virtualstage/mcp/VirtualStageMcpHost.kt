package com.virtualstage.mcp

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Tool catalogue for the on-device MCP server.
 *
 * Design rules:
 *  - every mutating tool resolves a target display first (explicit > selected > sole),
 *    so a single `select_display` makes the whole session follow one virtual screen;
 *  - coordinates are validated against the target display's logical size;
 *  - UI dumping is served by the accessibility connection, input by the root daemon.
 */
internal class VirtualStageMcpHost(
    private val context: Context
) : McpToolHost {

    override fun tools(): List<McpTool> = TOOLS

    override fun invoke(name: String, args: JSONObject): JSONObject {
        return when (name) {
            "list_displays" -> listDisplays(args)
            "select_display" -> selectDisplay(args)
            "tap" -> tap(args)
            "swipe" -> swipe(args)
            "key" -> key(args)
            "text" -> text(args)
            "dump" -> dump(args)
            "screenshot" -> screenshot(args)
            "tap_node" -> tapNode(args)
            "stage_app" -> stageApp(args)
            "unstage_app" -> unstageApp(args)
            "server_status" -> serverStatus()
            else -> throw McpToolException("未知工具: $name")
        }
    }

    @Volatile
    private var lastDumpSource: String = "unknown"

    private fun listDisplays(args: JSONObject): JSONObject {
        val payload = StageControl.displays(context)
        val displays = JSONArray()
        for (display in payload.displays) {
            displays.put(display.toJson())
        }
        val selected = McpPrefs.selectedDisplay(context)
        val structured = JSONObject()
            .put("count", payload.displays.size)
            .put("selectedDisplayId", if (payload.displays.any { it.displayId == selected }) selected else -1)
            .put("displays", displays)
            .put("inputReady", payload.inputReady)
            .put("accessibility", UiHierarchy.statusJson())
        if (args.optBoolean("includeMain", true)) {
            payload.main?.let { structured.put("main", it.toJson()) }
        }
        if (payload.displays.isEmpty()) {
            structured.put(
                "hint",
                "没有虚拟屏。调用 stage_app(packageName) 把一个应用挂起到虚拟屏，或在 VirtualStage 控制台手动挂起。"
            )
        }
        return result(structured)
    }

    private fun selectDisplay(args: JSONObject): JSONObject {
        val displayId = requireInt(args, "displayId")
        val target = StageControl.selectDisplay(context, displayId)
        return result(
            JSONObject()
                .put("selectedDisplayId", target.displayId)
                .put("display", target.toJson())
                .put("note", "后续未显式传 displayId 的 tap/swipe/key/text/dump/tap_node 都会作用于该虚拟屏。")
        )
    }

    private fun tap(args: JSONObject): JSONObject {
        val (target, _) = StageControl.resolveDisplay(context, args, allowMain = false)
        val rawX = requireDouble(args, "x").toFloat()
        val rawY = requireDouble(args, "y").toFloat()
        val durationMs = args.optLong("durationMs", 0L).coerceIn(0L, 5000L)
        val x = rawX.coerceIn(0f, (target.width - 1).coerceAtLeast(0).toFloat())
        val y = rawY.coerceIn(0f, (target.height - 1).coerceAtLeast(0).toFloat())

        val payload = StageControl.tap(context, target.displayId, x, y, durationMs)
        payload.put("display", target.toJson())
        if (x != rawX || y != rawY) {
            payload.put("clamped", true).put("requested", JSONObject().put("x", rawX).put("y", rawY))
        }
        return result(payload)
    }

    private fun swipe(args: JSONObject): JSONObject {
        val (target, _) = StageControl.resolveDisplay(context, args, allowMain = false)
        val maxX = (target.width - 1).coerceAtLeast(0).toFloat()
        val maxY = (target.height - 1).coerceAtLeast(0).toFloat()
        val x1 = requireDouble(args, "x1").toFloat().coerceIn(0f, maxX)
        val y1 = requireDouble(args, "y1").toFloat().coerceIn(0f, maxY)
        val x2 = requireDouble(args, "x2").toFloat().coerceIn(0f, maxX)
        val y2 = requireDouble(args, "y2").toFloat().coerceIn(0f, maxY)
        val durationMs = args.optLong("durationMs", 260L).coerceIn(30L, 5000L)

        val payload = StageControl.swipe(context, target.displayId, x1, y1, x2, y2, durationMs)
        payload.put("display", target.toJson())
        return result(payload)
    }

    private fun key(args: JSONObject): JSONObject {
        val (target, _) = StageControl.resolveDisplay(context, args, allowMain = false)
        val raw = args.opt("key")
        val keyCode: Int
        val keyName: String
        when (raw) {
            is Number -> {
                keyCode = raw.toInt()
                keyName = android.view.KeyEvent.keyCodeToString(keyCode)
            }
            is String -> {
                val resolved = StageControl.keyCodeFor(raw)
                    ?: throw McpToolException(
                        "无法识别的按键: $raw，可用: BACK/HOME/ENTER/TAB/DEL/APP_SWITCH/DPAD_*，或直接传 keyCode 整数"
                    )
                keyCode = resolved
                keyName = raw.uppercase()
            }
            else -> throw McpToolException("缺少 key 参数")
        }
        val payload = StageControl.key(context, target.displayId, keyCode, keyName)
        payload.put("display", target.toJson())
        return result(payload)
    }

    private fun text(args: JSONObject): JSONObject {
        val (target, _) = StageControl.resolveDisplay(context, args, allowMain = false)
        val value = args.optString("text")
        if (value.isEmpty()) throw McpToolException("text 不能为空")
        val mode = args.optString("mode", "auto").lowercase()

        if (mode == "accessibility" || mode == "auto") {
            // Root first: the daemon owns a UiAutomation connection, so committing text through
            // the focused node needs no user-visible accessibility service.
            val root = StageControl.setTextRoot(target.displayId, value)
            if (root.json?.optBoolean("committed") == true) {
                return result(
                    JSONObject()
                        .put("displayId", target.displayId)
                        .put("mode", "root-set-text")
                        .put("requested", value.length)
                        .put("committed", true)
                )
            }
            if (UiHierarchy.isAvailable && UiHierarchy.setText(target.displayId, value)) {
                return result(
                    JSONObject()
                        .put("displayId", target.displayId)
                        .put("mode", "accessibility-set-text")
                        .put("requested", value.length)
                        .put("committed", true)
                        .put("rootError", root.error ?: "")
                )
            }
            if (mode == "accessibility") {
                throw McpToolException(
                    "setText 失败：目标输入框未获得焦点。root 通道原因：" +
                        (root.error ?: "unknown") + "。可改用 mode=keys。"
                )
            }
        }

        val payload = StageControl.text(context, target.displayId, value)
        payload.put("mode", "key-events")
        payload.put(
            "note",
            "按 key-events 方式注入，仅支持虚拟键盘能产生的字符；中文等字符请用 mode=auto（走 root/无障碍节点）。"
        )
        return result(payload)
    }

    private fun dump(args: JSONObject): JSONObject {
        val (target, _) = StageControl.resolveDisplay(context, args, allowMain = true)
        val maxNodes = args.optInt("maxNodes", DEFAULT_MAX_NODES).coerceIn(50, 4000)

        // Primary path: the root daemon reads the tree through its own UiAutomation connection,
        // so dumping works without the user enabling the accessibility service.
        val rootDump = StageControl.dumpRoot(target.displayId, maxNodes)
        var tree = rootDump.json
        var rootError = rootDump.error

        // A root connection that comes up but sees nothing on a virtual display usually means the
        // ROM hides those windows from non-system accessibility clients. Try the bridge before
        // reporting an empty tree.
        if (tree != null && tree.optInt("nodeCount", 0) == 0 && !target.isMain && UiHierarchy.isAvailable) {
            val fallback = runCatching {
                UiHierarchy.dump(target.displayId, maxNodes)
            }.getOrNull()
            if (fallback != null && fallback.optInt("nodeCount", 0) > 0) {
                fallback.put("rootError", "root dump returned no nodes, fell back to accessibility")
                tree = fallback
                rootError = null
            }
        }

        val resolved = tree ?: try {
            val fallback = UiHierarchy.dump(target.displayId, maxNodes)
            fallback.put("rootError", rootError ?: "")
            fallback
        } catch (t: McpToolException) {
            throw McpToolException(
                "dump 失败。root 通道：" + (rootError ?: "unknown") +
                    "；无障碍兜底：" + (t.message ?: "unknown") +
                    "。可重试 dump，或到系统设置开启 VirtualStage 无障碍服务。"
            )
        }

        lastDumpSource = resolved.optString("source", "unknown")
        if (resolved.optInt("nodeCount", 0) == 0) {
            val rawWindows = resolved.optInt("rawWindowCount", -1)
            val windowError = resolved.optString("windowError", "")
            val serviceInfoError = resolved.optString("serviceInfoError", "")
            resolved.put(
                "hint",
                when {
                    windowError.isNotEmpty() -> "窗口查询失败：$windowError"
                    serviceInfoError.isNotEmpty() -> "无障碍窗口权限未生效：$serviceInfoError"
                    rawWindows == 0 -> "系统没有返回任何窗口：设备可能息屏或锁屏，也可能该 ROM 不允许外部进程读取窗口。点亮并解锁屏幕后重试。"
                    rawWindows > 0 -> "拿到 $rawWindows 个窗口但读不到可见节点：可能是 FLAG_SECURE 界面，或界面还没绘制完。"
                    else -> "该 display 上没有可读取窗口。确认里面的应用处于前台可见状态（FLAG_SECURE 窗口只能读到容器节点）。"
                }
            )
        }
        resolved.put(
            "display",
            JSONObject()
                .put("displayId", target.displayId)
                .put("width", target.width)
                .put("height", target.height)
                .put("rotation", target.rotation)
        )
        return result(resolved)
    }

    private fun screenshot(args: JSONObject): JSONObject {
        val (target, _) = StageControl.resolveDisplay(context, args, allowMain = false, mainAction = "截图")
        val maxEdge = args.optInt("maxEdge", DEFAULT_SHOT_MAX_EDGE).coerceIn(160, 2160)
        val quality = args.optInt("quality", DEFAULT_SHOT_QUALITY).coerceIn(25, 95)
        return result(StageControl.screenshot(context, target, maxEdge, quality))
    }

    private fun tapNode(args: JSONObject): JSONObject {
        val (target, _) = StageControl.resolveDisplay(context, args, allowMain = true)
        val nodeId = requireInt(args, "nodeId")

        // Primary path: the node came from a root dump, so the daemon still holds it (or its
        // bounds) and can activate it without any accessibility service on the app side.
        val rootTap = StageControl.tapNodeRoot(target.displayId, nodeId)
        val rootJson = rootTap.json
        if (rootJson != null && rootJson.optBoolean("clicked", false)) {
            return result(
                JSONObject()
                    .put("displayId", target.displayId)
                    .put("nodeId", nodeId)
                    .put("label", rootJson.optString("label", ""))
                    .put("method", rootJson.optString("method", "root-node"))
                    .put("clicked", true)
                    .put("x", rootJson.optInt("x", -1))
                    .put("y", rootJson.optInt("y", -1))
                    .put("source", "root")
            )
        }

        val label = UiHierarchy.nodeLabel(target.displayId, nodeId)
        val strategy = UiHierarchy.clickNode(target.displayId, nodeId)
        if (strategy != null) {
            return result(
                JSONObject()
                    .put("displayId", target.displayId)
                    .put("nodeId", nodeId)
                    .put("label", label ?: "")
                    .put("method", strategy)
                    .put("clicked", true)
                    .put("source", "accessibility")
            )
        }

        val center = UiHierarchy.nodeCenter(target.displayId, nodeId)
            ?: throw McpToolException(
                "nodeId=$nodeId 不在 displayId=${target.displayId} 的最近一次 dump 结果里，请先调用 dump。" +
                    (rootTap.error?.let { "（root 通道：$it）" } ?: "")
            )
        if (target.isMain) {
            throw McpToolException("该节点无法直接点击，且主屏不支持坐标注入，请改用 dump 后自行定位。")
        }
        StageControl.tap(context, target.displayId, center.first.toFloat(), center.second.toFloat(), 0L)
        return result(
            JSONObject()
                .put("displayId", target.displayId)
                .put("nodeId", nodeId)
                .put("label", label ?: "")
                .put("method", "coordinate-tap")
                .put("clicked", true)
                .put("x", center.first)
                .put("y", center.second)
                .put("source", "accessibility")
        )
    }

    private fun stageApp(args: JSONObject): JSONObject {
        val pkg = args.optString("packageName").trim()
        if (pkg.isEmpty()) throw McpToolException("缺少 packageName")
        val payload = StageControl.stageApp(context, pkg)
        return result(payload)
    }

    private fun unstageApp(args: JSONObject): JSONObject {
        val all = args.optBoolean("all", false)
        if (!all) {
            val explicitTask = if (args.has("taskId")) args.optInt("taskId", -1) else -1
            val taskId = if (explicitTask > 0) {
                explicitTask
            } else {
                val (target, _) = StageControl.resolveDisplay(context, args, allowMain = false)
                if (target.taskId <= 0) {
                    throw McpToolException("无法确定 displayId=${target.displayId} 上的 taskId，请显式传 taskId")
                }
                target.taskId
            }
            return result(StageControl.unstage(context, taskId, all = false))
        }
        return result(StageControl.unstage(context, -1, all = true))
    }

    private fun serverStatus(): JSONObject = result(
        JSONObject()
            .put("running", McpRuntime.isRunning)
            .put("port", McpPrefs.activePort(context))
            .put("configuredPort", McpPrefs.port(context))
            .put("endpoint", McpPrefs.endpoint(McpPrefs.activePort(context)))
            .put("requests", McpRuntime.requestCount)
            .put("lastError", McpRuntime.lastError)
            .put("accessibility", UiHierarchy.statusJson())
            .put("dump", dumpBackendJson())
            .put("daemon", daemonStatusJson())
    )

    /** Reports which backend the last `dump` used, so clients can tell root from fallback. */
    private fun dumpBackendJson(): JSONObject = JSONObject()
        .put("lastSource", lastDumpSource)
        .put("accessibilityFallback", UiHierarchy.isAvailable)

    private fun daemonStatusJson(): JSONObject {
        val raw = com.virtualstage.daemon.DaemonClient.sendCommand("STATUS")
            ?: return JSONObject().put("connected", false)
        return runCatching {
            val obj = JSONObject(raw)
            JSONObject()
                .put("connected", true)
                .put("pid", obj.optInt("pid", -1))
                .put("vdCount", obj.optInt("vdCount", 0))
                .put("inputReady", obj.optBoolean("inputReady", false))
                .put("inputBackend", obj.optString("inputBackend", ""))
                .put("uiDump", obj.optJSONObject("uiDump") ?: JSONObject())
        }.getOrDefault(JSONObject().put("connected", false))
    }

    private fun result(structured: JSONObject): JSONObject = JSONObject()
        .put(
            "content",
            JSONArray().put(
                JSONObject().put("type", "text").put("text", structured.toString())
            )
        )
        .put("structuredContent", structured)
        .put("isError", false)

    private fun requireInt(args: JSONObject, name: String): Int {
        if (!args.has(name)) throw McpToolException("缺少参数 $name")
        val value = args.optInt(name, Int.MIN_VALUE)
        if (value == Int.MIN_VALUE) throw McpToolException("参数 $name 必须是整数")
        return value
    }

    private fun requireDouble(args: JSONObject, name: String): Double {
        if (!args.has(name)) throw McpToolException("缺少参数 $name")
        val value = args.optDouble(name, Double.NaN)
        if (value.isNaN()) throw McpToolException("参数 $name 必须是数字")
        return value
    }

    private companion object {
        const val DEFAULT_MAX_NODES = 1200
        const val DEFAULT_SHOT_MAX_EDGE = 960
        const val DEFAULT_SHOT_QUALITY = 75

        private fun schema(required: List<String>, properties: JSONObject): JSONObject {
            val obj = JSONObject()
                .put("type", "object")
                .put("properties", properties)
                .put("additionalProperties", false)
            if (required.isNotEmpty()) obj.put("required", JSONArray(required))
            return obj
        }

        private fun num(description: String): JSONObject =
            JSONObject().put("type", "number").put("description", description)

        private fun int(description: String, minimum: Int? = null, maximum: Int? = null): JSONObject {
            val obj = JSONObject().put("type", "integer").put("description", description)
            if (minimum != null) obj.put("minimum", minimum)
            if (maximum != null) obj.put("maximum", maximum)
            return obj
        }

        private fun str(description: String): JSONObject =
            JSONObject().put("type", "string").put("description", description)

        private fun bool(description: String, default: Boolean? = null): JSONObject {
            val obj = JSONObject().put("type", "boolean").put("description", description)
            if (default != null) obj.put("default", default)
            return obj
        }

        private val displayIdProperty = int(
            "目标虚拟屏的 displayId。省略时使用 select_display 选中的屏；若只有一个虚拟屏则自动使用它。",
            1
        )

        private val TOOLS: List<McpTool> = listOf(
            McpTool(
                name = "list_displays",
                title = "列出虚拟屏",
                description = "列出当前挂起的虚拟屏（displayId、名称、逻辑分辨率、DPI、旋转、所在应用/任务），" +
                    "以及主屏几何信息和当前选中的虚拟屏。虚拟屏由 VirtualStage 把一个应用迁移到独立 VirtualDisplay 产生。",
                inputSchema = schema(emptyList(), JSONObject().put("includeMain", bool("是否附带主屏几何信息", true))),
                readOnly = true
            ),
            McpTool(
                name = "select_display",
                title = "选择虚拟屏",
                description = "把某个虚拟屏设为默认目标。之后不带 displayId 的 tap/swipe/key/text/dump/tap_node 都作用于它。",
                inputSchema = schema(
                    listOf("displayId"),
                    JSONObject().put("displayId", int("要选中的虚拟屏 displayId（来自 list_displays）", 1))
                )
            ),
            McpTool(
                name = "tap",
                title = "点击",
                description = "在目标虚拟屏上点击坐标 (x, y)。传 durationMs(>=30) 可变为长按。坐标使用虚拟屏逻辑像素，左上角为原点。",
                inputSchema = schema(
                    listOf("x", "y"),
                    JSONObject()
                        .put("x", num("横坐标（逻辑像素）"))
                        .put("y", num("纵坐标（逻辑像素）"))
                        .put("displayId", displayIdProperty)
                        .put("durationMs", int("按住时长，毫秒；>=30 表示长按，省略为普通点击", 0, 5000))
                )
            ),
            McpTool(
                name = "swipe",
                title = "滑动",
                description = "在目标虚拟屏上从 (x1,y1) 滑动到 (x2,y2)，默认 260ms。用于滚动列表、拖动、翻页。",
                inputSchema = schema(
                    listOf("x1", "y1", "x2", "y2"),
                    JSONObject()
                        .put("x1", num("起点 x"))
                        .put("y1", num("起点 y"))
                        .put("x2", num("终点 x"))
                        .put("y2", num("终点 y"))
                        .put("durationMs", int("滑动时长，毫秒（30-5000）", 30, 5000))
                        .put("displayId", displayIdProperty)
                )
            ),
            McpTool(
                name = "key",
                title = "按键",
                description = "向目标虚拟屏注入按键：BACK / HOME / ENTER / TAB / DEL / APP_SWITCH / DPAD_* 等，" +
                    "也可以直接传 Android keyCode 整数。",
                inputSchema = schema(
                    listOf("key"),
                    JSONObject()
                        .put(
                            "key",
                            JSONObject()
                                .put("description", "按键名（字符串）或 Android keyCode（整数）")
                                .put(
                                    "anyOf",
                                    JSONArray()
                                        .put(JSONObject().put("type", "string"))
                                        .put(JSONObject().put("type", "integer"))
                                )
                        )
                        .put("displayId", displayIdProperty)
                )
            ),
            McpTool(
                name = "text",
                title = "输入文本",
                description = "向目标虚拟屏的输入框输入文本。默认 auto：优先由 root daemon 通过 ACTION_SET_TEXT 提交（支持中文/任意 Unicode，" +
                    "无需开启无障碍），再退到无障碍服务，最后退回按键注入（仅 ASCII）。mode=keys 可强制按键注入。",
                inputSchema = schema(
                    listOf("text"),
                    JSONObject()
                        .put("text", str("要输入的文本（<=4000 字符）"))
                        .put("displayId", displayIdProperty)
                        .put(
                            "mode",
                            JSONObject()
                                .put("type", "string")
                                .put("enum", JSONArray().put("auto").put("accessibility").put("keys"))
                                .put("description", "输入通道，默认 auto")
                        )
                )
            ),
            McpTool(
                name = "dump",
                title = "导出 UI 树",
                description = "导出目标屏的窗口与控件树（class、text、desc、viewId、bounds、center、clickable/editable/focused 等），" +
                    "节点带 id，可直接交给 tap_node。由 root daemon 直接读取（UiAutomation），不需要开启无障碍服务；" +
                    "root 通道不可用时自动回退到无障碍，结果里的 source 字段标明来源（root / accessibility）。",
                inputSchema = schema(
                    emptyList(),
                    JSONObject()
                        .put("displayId", int("目标屏 displayId；0 表示主屏，省略则用选中的虚拟屏", 0))
                        .put("maxNodes", int("节点上限（50-4000），超出会标记 truncated", 50, 4000))
                ),
                readOnly = true
            ),
            McpTool(
                name = "tap_node",
                title = "点击节点",
                description = "点击最近一次 dump 结果中 id 对应的节点：优先由 root daemon 执行 ACTION_CLICK（含祖先链），" +
                    "失败则回退到节点中心坐标点击；root 不可用时才走无障碍。",
                inputSchema = schema(
                    listOf("nodeId"),
                    JSONObject()
                        .put("nodeId", int("dump 返回的节点 id", 0))
                        .put("displayId", displayIdProperty)
                )
            ),
            McpTool(
                name = "stage_app",
                title = "挂起应用到虚拟屏",
                description = "把一个已安装应用的任务迁移到新的虚拟屏（等价于控制台里的手动挂起）。返回最新的虚拟屏列表。",
                inputSchema = schema(
                    listOf("packageName"),
                    JSONObject().put("packageName", str("应用包名，例如 com.example.game"))
                )
            ),
            McpTool(
                name = "unstage_app",
                title = "归还应用",
                description = "把挂起任务迁回主屏并回收虚拟屏。可传 taskId，或用 all=true 归还全部。",
                inputSchema = schema(
                    emptyList(),
                    JSONObject()
                        .put("taskId", int("要归还的 taskId", 1))
                        .put("displayId", int("按虚拟屏归还（取其 taskId）", 1))
                        .put("all", bool("归还全部挂起任务", false))
                )
            ),
            McpTool(
                name = "screenshot",
                title = "截图",
                description = "截取目标虚拟屏当前画面，返回 JPEG 的 base64（字段 base64，可直接当图片数据用）。" +
                    "画面先在 daemon 里栅格化，再按 maxEdge 缩放长边、按 quality 重新压缩，默认长边 960、质量 75。" +
                    "返回里同时带 width/height（图片像素）、displayWidth/displayHeight（屏幕逻辑尺寸）和 bytes。" +
                    "只支持虚拟屏，不支持主屏。",
                inputSchema = schema(
                    emptyList(),
                    JSONObject()
                        .put("displayId", displayIdProperty)
                        .put("maxEdge", int("长边像素上限（160-2160），默认 960；越大越清晰也越大", 160, 2160))
                        .put("quality", int("JPEG 质量（25-95），默认 75", 25, 95))
                ),
                readOnly = true
            ),
            McpTool(
                name = "server_status",
                title = "服务状态",
                description = "查看 MCP 服务、无障碍连接、Root daemon 与输入注入后端的状态，用于排查为什么某个操作没生效。",
                inputSchema = schema(emptyList(), JSONObject()),
                readOnly = true
            )
        )
    }
}
