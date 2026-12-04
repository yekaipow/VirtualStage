package com.virtualstage.daemon

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.provider.Settings
import android.util.Log
import com.virtualstage.model.DaemonStatus
import com.virtualstage.model.PreviewPacketCodec
import com.virtualstage.model.StageBeacon
import com.virtualstage.model.StageConfig
import com.virtualstage.model.StageConstants
import com.virtualstage.model.StageSessionRecord
import com.virtualstage.util.RootShellExecutor
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.Closeable
import java.io.DataInputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal object DaemonClient {
    private const val TAG = "VirtualStage-Client"

    /** Frame grab + JPEG encode of a full-size virtual display can take a moment on low-end SoCs. */
    private const val SNAPSHOT_TIMEOUT_MS = 8000

    fun queryStatus(): DaemonStatus {
        val raw = sendCommand("STATUS") ?: return DaemonStatus(connected = false, error = "Daemon not running")
        return DaemonStatus.fromJson(raw)
    }

    fun setTaskMuted(taskId: Int, muted: Boolean): DaemonStatus? {
        val raw = sendCommand("MUTE_TASK $taskId ${if (muted) 1 else 0}") ?: return null
        return DaemonStatus.fromJson(raw)
    }

    fun fetchSessionHistory(): List<StageSessionRecord> {
        val raw = sendCommand("HISTORY") ?: return emptyList()
        return StageSessionRecord.listFromJson(raw)
    }

    fun clearSessionHistory(): Boolean {
        val raw = sendCommand("CLEAR_HISTORY") ?: return false
        return runCatching { org.json.JSONObject(raw).optBoolean("ok", false) }.getOrDefault(false)
    }

    fun ensureDaemonRunning(context: Context): Boolean {
        val expectedApkPath = context.applicationInfo.sourceDir
        val pingRaw = sendCommand("PING")
        if (pingRaw != null) {
            val daemonApkPath = runCatching {
                org.json.JSONObject(pingRaw).optString("apkPath", "")
            }.getOrDefault("")
            if (daemonApkPath == expectedApkPath) {
                return true
            }
            val status = queryStatus()
            if (!status.connected || status.stagedTasks.isNotEmpty()) {
                return true
            }
            sendCommand("SHUTDOWN")
            for (i in 0 until 15) {
                Thread.sleep(100)
                if (sendCommand("PING") == null) {
                    break
                }
            }
        }
        val cmd = "nohup sh -c 'CLASSPATH=$expectedApkPath /system/bin/app_process /system/bin com.virtualstage.daemon.StageDaemon' >/dev/null 2>&1 </dev/null &"
        val launched = RootShellExecutor.default.executeCommand(cmd, timeoutSeconds = 5)
        if (!launched) return false
        repeat(30) {
            Thread.sleep(200)
            if (sendCommand("PING") != null) return true
        }
        return false
    }

    fun sendCommand(cmd: String, timeoutMs: Int = 3000): String? {
        return try {
            LocalSocket().use { sock ->
                sock.connect(LocalSocketAddress(StageConstants.DAEMON_SOCKET_NAME, LocalSocketAddress.Namespace.ABSTRACT))
                sock.soTimeout = timeoutMs
                val writer = BufferedWriter(OutputStreamWriter(sock.outputStream, StandardCharsets.UTF_8))
                val reader = BufferedReader(InputStreamReader(sock.inputStream, StandardCharsets.UTF_8))
                writer.write(cmd)
                writer.newLine()
                writer.flush()
                reader.readLine()
            }
        } catch (t: Throwable) {
            Log.d(TAG, "Daemon socket cmd '$cmd' failed: ${t.message}")
            null
        }
    }

    sealed interface SnapshotResult {
        data class Frame(
            val bitmap: Bitmap,
            val displayWidth: Int,
            val displayHeight: Int,
            val frameSeq: Long
        ) : SnapshotResult

        data class Unchanged(
            val displayWidth: Int,
            val displayHeight: Int,
            val frameSeq: Long
        ) : SnapshotResult

        data object Unavailable : SnapshotResult
    }

    sealed interface PreviewStreamEvent {
        data class Frame(
            val bitmap: Bitmap,
            val displayWidth: Int,
            val displayHeight: Int,
            val frameSeq: Long,
            val payloadBytes: Int
        ) : PreviewStreamEvent

        data class Heartbeat(
            val displayWidth: Int,
            val displayHeight: Int,
            val frameSeq: Long
        ) : PreviewStreamEvent

        data object Closed : PreviewStreamEvent
        data class Error(val message: String) : PreviewStreamEvent
    }

    fun fetchSnapshot(
        displayId: Int,
        maxEdge: Int = 280,
        quality: Int = 68,
        knownSeq: Long = -1L
    ): SnapshotResult {
        return try {
            LocalSocket().use { sock ->
                sock.connect(LocalSocketAddress(StageConstants.DAEMON_SOCKET_NAME, LocalSocketAddress.Namespace.ABSTRACT))
                sock.soTimeout = 3000
                val cmdBytes = "SNAPSHOT_BIN $displayId $maxEdge $quality $knownSeq\n".toByteArray(StandardCharsets.UTF_8)
                sock.outputStream.write(cmdBytes)
                sock.outputStream.flush()

                val input = DataInputStream(BufferedInputStream(sock.inputStream))
                val pkt = PreviewPacketCodec.readPacket(input)
                when (pkt.status) {
                    StageConstants.PREVIEW_STATUS_FRAME -> {
                        val bmp = BitmapFactory.decodeByteArray(pkt.jpegBytes, 0, pkt.jpegBytes.size)
                            ?: return SnapshotResult.Unavailable
                        SnapshotResult.Frame(
                            bitmap = bmp,
                            displayWidth = pkt.displayWidth,
                            displayHeight = pkt.displayHeight,
                            frameSeq = pkt.frameSeq
                        )
                    }
                    StageConstants.PREVIEW_STATUS_UNCHANGED -> SnapshotResult.Unchanged(
                        displayWidth = pkt.displayWidth,
                        displayHeight = pkt.displayHeight,
                        frameSeq = pkt.frameSeq
                    )
                    else -> SnapshotResult.Unavailable
                }
            }
        } catch (t: Throwable) {
            Log.d(TAG, "fetchSnapshot D#$displayId failed: ${t.message}")
            SnapshotResult.Unavailable
        }
    }

    /** JPEG snapshot kept encoded: callers that only need the bytes skip a decode. */
    class SnapshotJpeg(
        val jpeg: ByteArray,
        val displayWidth: Int,
        val displayHeight: Int,
        val frameSeq: Long
    )

    fun fetchSnapshotJpeg(
        displayId: Int,
        maxEdge: Int = 960,
        quality: Int = 75
    ): SnapshotJpeg? {
        return try {
            LocalSocket().use { sock ->
                sock.connect(LocalSocketAddress(StageConstants.DAEMON_SOCKET_NAME, LocalSocketAddress.Namespace.ABSTRACT))
                sock.soTimeout = SNAPSHOT_TIMEOUT_MS
                val cmdBytes = "SNAPSHOT_BIN $displayId $maxEdge $quality -1\n".toByteArray(StandardCharsets.UTF_8)
                sock.outputStream.write(cmdBytes)
                sock.outputStream.flush()

                val input = DataInputStream(BufferedInputStream(sock.inputStream, 64 * 1024))
                val pkt = PreviewPacketCodec.readPacket(input)
                if (pkt.status != StageConstants.PREVIEW_STATUS_FRAME || pkt.jpegBytes.isEmpty()) {
                    null
                } else {
                    SnapshotJpeg(pkt.jpegBytes, pkt.displayWidth, pkt.displayHeight, pkt.frameSeq)
                }
            }
        } catch (t: Throwable) {
            Log.d(TAG, "fetchSnapshotJpeg D#$displayId failed: ${t.message}")
            null
        }
    }

    fun streamPreview(
        displayId: Int,
        maxEdge: Int = 880,
        quality: Int = 78,
        targetFps: Int = 15
    ): Flow<PreviewStreamEvent> = callbackFlow {
        val sock = LocalSocket()
        val job = launch(Dispatchers.IO) {
            try {
                sock.connect(LocalSocketAddress(StageConstants.DAEMON_SOCKET_NAME, LocalSocketAddress.Namespace.ABSTRACT))
                sock.soTimeout = 3500
                val cmdBytes = "PREVIEW_STREAM $displayId $maxEdge $quality $targetFps\n".toByteArray(StandardCharsets.UTF_8)
                sock.outputStream.write(cmdBytes)
                sock.outputStream.flush()

                val input = DataInputStream(BufferedInputStream(sock.inputStream, 32 * 1024))
                while (isActive) {
                    val pkt = PreviewPacketCodec.readPacket(input)
                    when (pkt.status) {
                        StageConstants.PREVIEW_STATUS_FRAME -> {
                            val bmp = BitmapFactory.decodeByteArray(pkt.jpegBytes, 0, pkt.jpegBytes.size)
                            if (bmp != null) {
                                trySend(
                                    PreviewStreamEvent.Frame(
                                        bitmap = bmp,
                                        displayWidth = pkt.displayWidth,
                                        displayHeight = pkt.displayHeight,
                                        frameSeq = pkt.frameSeq,
                                        payloadBytes = pkt.jpegBytes.size
                                    )
                                )
                            }
                        }
                        StageConstants.PREVIEW_STATUS_UNCHANGED -> {
                            trySend(
                                PreviewStreamEvent.Heartbeat(
                                    displayWidth = pkt.displayWidth,
                                    displayHeight = pkt.displayHeight,
                                    frameSeq = pkt.frameSeq
                                )
                            )
                        }
                        StageConstants.PREVIEW_STATUS_CLOSED,
                        StageConstants.PREVIEW_STATUS_UNAVAILABLE -> {
                            trySend(PreviewStreamEvent.Closed)
                            break
                        }
                    }
                }
            } catch (t: Throwable) {
                if (isActive) {
                    Log.d(TAG, "streamPreview D#$displayId ended: ${t.message}")
                    trySend(PreviewStreamEvent.Error(t.message ?: "Preview stream interrupted"))
                }
            } finally {
                runCatching { sock.close() }
                channel.close()
            }
        }
        awaitClose {
            job.cancel()
            runCatching { sock.shutdownInput() }
            runCatching { sock.close() }
        }
    }.conflate()

    class InputSession internal constructor(
        val displayId: Int,
        scope: CoroutineScope
    ) : Closeable {
        private val queue = Channel<String>(Channel.UNLIMITED)
        @Volatile
        private var closed = false
        private val sock = LocalSocket()

        private val writerJob = scope.launch(Dispatchers.IO) {
            try {
                sock.connect(LocalSocketAddress(StageConstants.DAEMON_SOCKET_NAME, LocalSocketAddress.Namespace.ABSTRACT))
                val writer = BufferedWriter(OutputStreamWriter(sock.outputStream, StandardCharsets.UTF_8))
                writer.write("INPUT_STREAM $displayId\n")
                writer.flush()
                for (line in queue) {
                    writer.write(line)
                    writer.flush()
                }
            } catch (t: Throwable) {
                if (!closed) {
                    Log.d(TAG, "InputSession D#$displayId ended: ${t.message}")
                }
            } finally {
                runCatching { sock.close() }
                queue.close()
            }
        }

        fun sendTouch(action: Char, pointerId: Int, x: Float, y: Float) {
            if (closed || !x.isFinite() || !y.isFinite()) return
            val line = String.format(Locale.US, "T %c %d %.1f %.1f\n", action, pointerId, x, y)
            queue.trySend(line)
        }

        fun sendKey(keyCode: Int) {
            if (closed || keyCode <= 0) return
            queue.trySend("K $keyCode\n")
        }

        fun sendReset() {
            if (closed) return
            queue.trySend("R\n")
        }

        override fun close() {
            if (closed) return
            closed = true
            queue.trySend("R\n")
            queue.close()
            writerJob.cancel()
            runCatching { sock.close() }
        }
    }

    fun openInputSession(displayId: Int, scope: CoroutineScope): InputSession =
        InputSession(displayId, scope)

    fun readBeacon(context: Context): StageBeacon? {
        val raw = Settings.Global.getString(context.contentResolver, StageConstants.SETTING_BEACON)
        return StageBeacon.fromJson(raw)
    }

    fun readConfig(context: Context): StageConfig {
        val raw = Settings.Global.getString(context.contentResolver, StageConstants.SETTING_CONFIG)
        return StageConfig.fromJson(raw)
    }

    fun saveConfig(context: Context, config: StageConfig): Boolean {
        val json = config.toJson()
        val ok = try {
            Settings.Global.putString(context.contentResolver, StageConstants.SETTING_CONFIG, json)
        } catch (_: SecurityException) {
            val quoted = "'" + json.replace("'", "'\\''") + "'"
            RootShellExecutor.default.executeCommand("settings put global ${StageConstants.SETTING_CONFIG} $quoted")
        }
        if (ok) {
            sendBlackoutBroadcast(context, StageConstants.ACTION_CONFIG_UPDATED, "config_saved")
            sendCommand("SYNC_CONFIG")
        }
        return ok
    }

    fun sendBlackoutBroadcast(context: Context, action: String, reason: String = "ui") {
        val intent = Intent(action).putExtra(StageConstants.EXTRA_REASON, reason)
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            val opts = android.app.BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle()
            context.sendBroadcast(intent, null, opts)
        } else {
            context.sendBroadcast(intent)
        }
    }
}
