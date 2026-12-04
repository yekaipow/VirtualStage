package com.virtualstage.mcp

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent

/**
 * Read-only accessibility connection used by the MCP `dump` tool.
 *
 * It never observes or reacts to events on its own: the service exists so the
 * process holds an accessibility connection that can enumerate windows of every
 * display (including virtual ones) and commit `ACTION_SET_TEXT` / `ACTION_CLICK`.
 * All mutating input still goes through the root daemon's injector.
 */
class StageAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        UiHierarchy.attach(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        UiHierarchy.detach(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        UiHierarchy.detach(this)
        super.onDestroy()
    }
}
