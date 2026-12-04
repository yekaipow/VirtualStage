package com.virtualstage.mcp

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * 1x1 overlay kept off-screen while the MCP service runs.
 *
 * A visible window of our own gives the process a stronger oom_adj than a plain
 * foreground service on many ROMs, so the endpoint survives longer in the
 * background. It is 1px, fully non-interactive and parked at (-1000, -1000).
 *
 * Requires [Settings.canDrawOverlays]; without it the service still runs, only
 * this extra hold is skipped.
 */
class FloatingKeepAlive(private val context: Context) {

    private var view: View? = null
    private var added = false

    val isShowing: Boolean
        get() = added

    fun show(): Boolean {
        if (added) return true
        if (!Settings.canDrawOverlays(context)) {
            Log.i(TAG, "overlay permission missing, keep-alive window skipped")
            return false
        }
        val manager = context.getSystemService(WindowManager::class.java) ?: return false
        val params = WindowManager.LayoutParams(
            SIZE_PX,
            SIZE_PX,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = OFFSCREEN
            y = OFFSCREEN
            // Fully transparent windows are collapsed by some ROMs; 1% is invisible
            // to the eye but still counts as a drawn window.
            alpha = 0.01f
        }
        val window = View(context)
        return try {
            manager.addView(window, params)
            view = window
            added = true
            Log.i(TAG, "keep-alive window added at ($OFFSCREEN, $OFFSCREEN)")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "failed to add keep-alive window: ${t.message}")
            runCatching { manager.removeViewImmediate(window) }
            false
        }
    }

    fun hide() {
        if (!added) return
        added = false
        val window = view ?: return
        view = null
        runCatching {
            context.getSystemService(WindowManager::class.java)?.removeViewImmediate(window)
        }
        Log.i(TAG, "keep-alive window removed")
    }

    @Suppress("DEPRECATION")
    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_PHONE
        }

    private companion object {
        const val TAG = "VirtualStage-MCP"
        const val SIZE_PX = 1
        const val OFFSCREEN = -1000
    }
}
