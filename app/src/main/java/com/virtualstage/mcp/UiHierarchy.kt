package com.virtualstage.mcp

import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

/**
 * UI tree access for virtual displays.
 *
 * The daemon can inject input into any display, but it cannot read the view
 * hierarchy: that requires an accessibility connection. This bridge keeps the
 * windows of every display in one place so `dump` / `tap_node` / `text` can target
 * a specific `displayId`, including displays that are not the physical screen.
 */
internal object UiHierarchy {

    @Volatile
    private var service: StageAccessibilityService? = null

    private val snapshots = ConcurrentHashMap<Int, Snapshot>()

    val isAvailable: Boolean
        get() = service != null

    fun attach(target: StageAccessibilityService) {
        service = target
    }

    fun detach(target: StageAccessibilityService) {
        if (service === target) {
            service = null
            snapshots.clear()
        }
    }

    fun statusJson(): JSONObject {
        val svc = service
        if (svc == null) {
            return JSONObject().put("available", false).put("reason", "accessibility service not enabled")
        }
        val windows = runCatching { svc.windows }.getOrNull().orEmpty()
        val displays = windows.mapNotNull { runCatching { it.displayId }.getOrNull() }.distinct()
        return JSONObject()
            .put("available", true)
            .put("windowCount", windows.size)
            .put("displays", JSONArray(displays))
    }

    fun dump(displayId: Int, maxNodes: Int): JSONObject {
        val svc = service ?: throw McpToolException(ACCESSIBILITY_HINT)
        val allWindows = runCatching { svc.windows }.getOrNull().orEmpty()
        val targetWindows = allWindows
            .filter { runCatching { it.displayId == displayId }.getOrDefault(false) }
            .sortedWith(
                compareByDescending<AccessibilityWindowInfo> { it.isActive }
                    .thenByDescending { it.isFocused }
                    .thenByDescending { it.layer }
            )

        if (targetWindows.isEmpty()) {
            val known = allWindows
                .mapNotNull { runCatching { it.displayId }.getOrNull() }
                .distinct()
            throw McpToolException(
                "displayId=$displayId 上没有可读取的窗口（无障碍当前可见 display: " +
                    known.joinToString(", ").ifEmpty { "无" } +
                    "）。请确认该虚拟屏里的应用处于前台可见状态。"
            )
        }

        val entries = ArrayList<Entry>(128)
        val nodesJson = JSONArray()
        val windowsJson = JSONArray()
        var truncated = false

        for ((windowIndex, window) in targetWindows.withIndex()) {
            windowsJson.put(
                JSONObject()
                    .put("index", windowIndex)
                    .put("windowId", window.id)
                    .put("type", windowTypeName(window.type))
                    .put("layer", window.layer)
                    .put("active", window.isActive)
                    .put("focused", window.isFocused)
            )
            val root = runCatching { window.root }.getOrNull() ?: continue
            val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
            queue.add(root to 0)
            while (queue.isNotEmpty()) {
                if (entries.size >= maxNodes) {
                    truncated = true
                    break
                }
                val (node, depth) = queue.removeFirst()
                val bounds = Rect()
                runCatching { node.getBoundsInScreen(bounds) }
                // Only visible nodes with a real area: zero-sized wrappers are noise.
                val visible = runCatching { node.isVisibleToUser }.getOrDefault(true)
                if (visible && !bounds.isEmpty) {
                    val id = entries.size
                    val clickable = runCatching { node.isClickable }.getOrDefault(false)
                    val editable = runCatching { node.isEditable }.getOrDefault(false)
                    val label = runCatching { node.text?.toString().orEmpty() }.getOrDefault("")
                    entries.add(Entry(id, node, bounds, clickable, editable, label))
                    nodesJson.put(serializeNode(id, depth, windowIndex, node, bounds))
                }
                if (depth >= MAX_DEPTH) continue
                val childCount = runCatching { node.childCount }.getOrDefault(0)
                for (i in 0 until childCount) {
                    val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                    queue.add(child to depth + 1)
                }
            }
            if (truncated) break
        }

        snapshots[displayId] = Snapshot(displayId, System.currentTimeMillis(), entries)

        return JSONObject()
            .put("displayId", displayId)
            .put("source", "accessibility")
            .put("windowCount", targetWindows.size)
            .put("nodeCount", entries.size)
            .put("truncated", truncated)
            .put("windows", windowsJson)
            .put("nodes", nodesJson)
    }

    /** Returns the click strategy used, or null when the node cannot be resolved. */
    fun clickNode(displayId: Int, nodeId: Int): String? {
        val snapshot = snapshots[displayId] ?: return null
        val entry = snapshot.entries.firstOrNull { it.id == nodeId } ?: return null
        val node = entry.node ?: return null
        runCatching { node.refresh() }
        if (entry.clickable) {
            val clicked = runCatching {
                node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }.getOrDefault(false)
            if (clicked) return "accessibility"
        }
        // Walk up: Compose / RN often put the click handler on an ancestor.
        var parent = runCatching { node.parent }.getOrNull()
        var hops = 0
        while (parent != null && hops < 4) {
            val ok = runCatching {
                parent!!.isClickable && parent!!.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }.getOrDefault(false)
            if (ok) return "accessibility-ancestor"
            parent = runCatching { parent!!.parent }.getOrNull()
            hops++
        }
        return null
    }

    fun nodeCenter(displayId: Int, nodeId: Int): Pair<Int, Int>? {
        val snapshot = snapshots[displayId] ?: return null
        val entry = snapshot.entries.firstOrNull { it.id == nodeId } ?: return null
        if (entry.bounds.isEmpty) return null
        return entry.bounds.centerX() to entry.bounds.centerY()
    }

    fun nodeLabel(displayId: Int, nodeId: Int): String? {
        val snapshot = snapshots[displayId] ?: return null
        return snapshot.entries.firstOrNull { it.id == nodeId }?.label
    }

    /**
     * Commits text through the accessibility node that currently holds input focus
     * on the target display. This is the only path that supports non-ASCII text.
     */
    fun setText(displayId: Int, text: String): Boolean {
        val svc = service ?: return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val windows = runCatching { svc.windows }.getOrNull().orEmpty()
            .filter { runCatching { it.displayId == displayId }.getOrDefault(false) }
            .sortedByDescending { runCatching { it.isActive }.getOrDefault(false) }

        for (window in windows) {
            val root = runCatching { window.root }.getOrNull() ?: continue
            val focused = runCatching {
                root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            }.getOrNull() ?: continue
            val editable = runCatching { focused.isEditable }.getOrDefault(false)
            if (!editable) continue
            val ok = runCatching {
                focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            }.getOrDefault(false)
            if (ok) return true
        }

        // Fall back to the most recent dump: pick the focused editable node.
        val snapshot = snapshots[displayId] ?: return false
        val candidate = snapshot.entries.lastOrNull { entry ->
            entry.editable && runCatching { entry.node?.isFocused == true }.getOrDefault(false)
        } ?: snapshot.entries.lastOrNull { it.editable }
        val node = candidate?.node ?: return false
        return runCatching {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }.getOrDefault(false)
    }

    private fun serializeNode(
        id: Int,
        depth: Int,
        windowIndex: Int,
        node: AccessibilityNodeInfo,
        bounds: Rect
    ): JSONObject {
        val obj = JSONObject()
            .put("id", id)
            .put("depth", depth)
            .put("window", windowIndex)
            .put("class", shortClassName(node.className))
            .put("bounds", JSONArray().put(bounds.left).put(bounds.top).put(bounds.right).put(bounds.bottom))
            .put("center", JSONArray().put(bounds.centerX()).put(bounds.centerY()))
        putIfNotEmpty(obj, "text", runCatching { node.text?.toString() }.getOrNull())
        putIfNotEmpty(obj, "desc", runCatching { node.contentDescription?.toString() }.getOrNull())
        putIfNotEmpty(obj, "viewId", shortViewId(runCatching { node.viewIdResourceName }.getOrNull()))
        putIfNotEmpty(obj, "package", runCatching { node.packageName?.toString() }.getOrNull())

        val clickable = runCatching { node.isClickable }.getOrDefault(false)
        val longClickable = runCatching { node.isLongClickable }.getOrDefault(false)
        val editable = runCatching { node.isEditable }.getOrDefault(false)
        val scrollable = runCatching { node.isScrollable }.getOrDefault(false)
        val checkable = runCatching { node.isCheckable }.getOrDefault(false)
        val focused = runCatching { node.isFocused }.getOrDefault(false)
        val enabled = runCatching { node.isEnabled }.getOrDefault(true)
        val childCount = runCatching { node.childCount }.getOrDefault(0)

        if (clickable) obj.put("clickable", true)
        if (longClickable) obj.put("longClickable", true)
        if (editable) obj.put("editable", true)
        if (scrollable) obj.put("scrollable", true)
        if (checkable) {
            obj.put("checkable", true)
            obj.put("checked", runCatching { node.isChecked }.getOrDefault(false))
        }
        if (focused) obj.put("focused", true)
        if (!enabled) obj.put("enabled", false)
        if (childCount > 0) obj.put("children", childCount)
        return obj
    }

    private fun putIfNotEmpty(target: JSONObject, key: String, value: String?) {
        if (value.isNullOrEmpty()) return
        target.put(key, if (value.length > MAX_TEXT_CHARS) value.take(MAX_TEXT_CHARS) + "…" else value)
    }

    private fun shortClassName(raw: CharSequence?): String {
        val name = raw?.toString().orEmpty()
        if (name.isEmpty()) return ""
        return name.substringAfterLast('.')
    }

    private fun shortViewId(raw: String?): String {
        val id = raw.orEmpty()
        if (id.isEmpty()) return ""
        return id.substringAfterLast('/')
    }

    private fun windowTypeName(type: Int): String = when (type) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> "application"
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "input_method"
        AccessibilityWindowInfo.TYPE_SYSTEM -> "system"
        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "accessibility_overlay"
        AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> "split_divider"
        else -> "type_$type"
    }

    private class Entry(
        val id: Int,
        val node: AccessibilityNodeInfo?,
        val bounds: Rect,
        val clickable: Boolean,
        val editable: Boolean,
        val label: String
    )

    private class Snapshot(
        val displayId: Int,
        val takenAt: Long,
        val entries: List<Entry>
    )

    private const val MAX_DEPTH = 40
    private const val MAX_TEXT_CHARS = 200

    const val ACCESSIBILITY_HINT =
        "无障碍服务未启用，无法读取 UI 树。请到 系统设置 → 无障碍 → VirtualStage 开启后重试；" +
            "仅坐标点击/滑动/按键不需要无障碍。"
}
