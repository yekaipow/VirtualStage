package com.virtualstage.mcp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.virtualstage.BuildConfig
import com.virtualstage.MainActivity
import com.virtualstage.R

/**
 * Foreground service hosting the MCP endpoint while the user wants agent access.
 *
 * It is intentionally independent from [com.virtualstage.daemon.StageDaemon]:
 * the daemon owns privileged display/input work, while this service owns the
 * accessibility connection used for UI dumping.
 */
class McpServerService : Service() {

    private var server: McpHttpServer? = null
    private var dispatcher: McpDispatcher? = null
    private var keepAlive: FloatingKeepAlive? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForegroundCompat(buildNotification(getString(R.string.mcp_notification_starting), error = false))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                teardownServer()
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            else -> startServer()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        teardownServer()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startServer() {
        teardownServer()
        val port = McpPrefs.port(this)
        val token = McpPrefs.token(this)
        val host = VirtualStageMcpHost(applicationContext)
        val newDispatcher = McpDispatcher(host, BuildConfig.VERSION_NAME)
        val newServer = McpHttpServer(port, token) { payload -> newDispatcher.handle(payload) }
        dispatcher = newDispatcher
        server = newServer
        McpRuntime.server = newServer
        McpRuntime.startedAt = System.currentTimeMillis()

        try {
            newServer.start()
            McpRuntime.lastError = ""
            attachKeepAlive()
            val actual = newServer.boundPort
            updateNotification(
                if (newServer.fellBack) {
                    getString(R.string.mcp_notification_running_shifted, port, actual)
                } else {
                    getString(R.string.mcp_notification_running, actual)
                },
                error = false
            )
        } catch (t: Throwable) {
            Log.w(TAG, "failed to start MCP server on port $port: ${t.message}")
            McpRuntime.lastError = describeFailure(t, port)
            updateNotification(
                getString(R.string.mcp_notification_failed, port, McpRuntime.lastError),
                error = true
            )
            teardownServer()
            stopForegroundCompat()
            stopSelf()
        }
    }

    /** Turns raw socket errors into something the settings card can show as-is. */
    private fun describeFailure(t: Throwable, port: Int): String {
        val raw = t.message.orEmpty()
        val busy = t is java.net.BindException ||
            raw.contains("EADDRINUSE", ignoreCase = true) ||
            raw.contains("Address already in use", ignoreCase = true)
        return if (busy) {
            getString(R.string.mcp_error_port_busy, port, McpHttpServer.SHIFT_RANGE + 1)
        } else {
            raw.ifBlank { t.javaClass.simpleName }
        }
    }

    /** Adds the 1px off-screen window that keeps the process alive in background. */
    private fun attachKeepAlive() {
        val window = keepAlive ?: FloatingKeepAlive(this).also { keepAlive = it }
        McpRuntime.keepAliveActive = window.show()
    }

    private fun teardownServer() {
        runCatching { server?.stop() }
        server = null
        dispatcher = null
        McpRuntime.server = null
        runCatching { keepAlive?.hide() }
        keepAlive = null
        McpRuntime.keepAliveActive = false
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.mcp_notification_channel),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.mcp_notification_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String, error: Boolean): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, McpServerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(getString(R.string.mcp_notification_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(!error)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.mcp_action_stop), stopIntent)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification(text: String, error: Boolean) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(text, error))
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    companion object {
        private const val TAG = "VirtualStage-MCP"
        private const val CHANNEL_ID = "virtualstage_mcp"
        private const val NOTIFICATION_ID = 4301

        const val ACTION_START = "com.virtualstage.mcp.action.START"
        const val ACTION_STOP = "com.virtualstage.mcp.action.STOP"

        fun start(context: Context) {
            val intent = Intent(context, McpServerService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, McpServerService::class.java).setAction(ACTION_STOP))
        }

        fun restart(context: Context) {
            start(context)
        }
    }
}
