package com.virtualstage.daemon;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.hardware.display.DisplayManager;
import android.net.Credentials;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.BatteryManager;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.provider.Settings;
import android.util.Log;
import com.virtualstage.model.StageConfig;
import com.virtualstage.model.StageConstants;
import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Root app_process daemon orchestrating VirtualDisplayPool, task staging
 * (moveRootTaskToDisplay), PARTIAL_WAKE_LOCK, binary preview streaming,
 * and battery/slot watchdogs.
 */
@SuppressLint("PrivateApi")
public final class StageDaemon {
    private static final String TAG = StageConstants.DAEMON_TAG;
    private static final String APP_PACKAGE = "io.github.linoleic.virtualstage";
    private static final String DAEMON_APK_PATH = resolveApkPath();
    private static final int FLAG_RECEIVER_INCLUDE_BACKGROUND = 0x01000000;
    private static final int MAX_CLIENT_THREADS = 16;

    private final Context systemContext;
    private final PowerManager powerManager;
    private final Object atm;
    private final Method moveRootTaskMethod;
    private final Method getTasksOnDisplayMethod;

    private final AtomicBoolean running = new AtomicBoolean(true);
    private final VirtualDisplayPool displayPool;
    private final FrameCaptureService captureService;
    private final H264PreviewService h264Service;
    private final InputInjectionService inputService;
    private final RootUiDumper uiDumper = new RootUiDumper();
    private final StagedAudioMuteManager muteManager;
    private final StageResourceMonitor resourceMonitor;
    private final StageSafetyPolicy safetyPolicy = new StageSafetyPolicy();
    private final Map<String, Integer> uidCache = new HashMap<>();
    private final VirtualDisplayPool.TaskQuery taskQuery = this::queryTasksOnDisplay;

    private volatile LocalServerSocket serverSocket;
    private PowerManager.WakeLock wakeLock;
    private int cachedAppUid = -1;
    private int lastNotifiedStagedCount = 0;
    private String lastNotifiedStagedSig = "";
    private long lastNotifiedStagedAtMs = 0L;

    private static String resolveApkPath() {
        String cp = System.getenv("CLASSPATH");
        return cp != null ? cp.trim() : "";
    }

    private StageDaemon(Context ctx) throws Exception {
        this.systemContext = ctx;
        DisplayManager displayManager = ctx.getSystemService(DisplayManager.class);
        this.powerManager = ctx.getSystemService(PowerManager.class);

        Class<?> atmClass = Class.forName("android.app.ActivityTaskManager");
        this.atm = atmClass.getMethod("getService").invoke(null);
        this.moveRootTaskMethod = atm.getClass().getMethod("moveRootTaskToDisplay", int.class, int.class);
        this.getTasksOnDisplayMethod = atm.getClass().getMethod("getAllRootTaskInfosOnDisplay", int.class);

        this.displayPool = new VirtualDisplayPool(displayManager, powerManager);
        this.captureService = new FrameCaptureService(displayPool, running);
        this.h264Service = new H264PreviewService(displayPool, running);
        this.inputService = new InputInjectionService(displayPool, running);
        this.muteManager = new StagedAudioMuteManager(ctx, () -> sendSystemBroadcast(StageConstants.ACTION_CONFIG_UPDATED, "mute_changed"));
        this.resourceMonitor = new StageResourceMonitor();
        this.muteManager.recoverStaleMutes(Collections.emptySet());
        refreshAppUid();
    }

    public static void main(String[] args) throws Exception {
        if (args != null && args.length > 0 && !"--serve".equals(args[0])) {
            String cmd = "--cmd".equals(args[0]) && args.length > 1
                    ? String.join(" ", Arrays.copyOfRange(args, 1, args.length))
                    : String.join(" ", args);
            System.out.println(sendLocalCommand(cmd));
            return;
        }
        Looper.prepareMainLooper();
        Class<?> atClass = Class.forName("android.app.ActivityThread");
        Object at = atClass.getMethod("systemMain").invoke(null);
        Context ctx = (Context) atClass.getMethod("getSystemContext").invoke(at);

        StageDaemon daemon = new StageDaemon(ctx);
        daemon.startWatchdog();
        daemon.serveLoop();
    }

    private void refreshAppUid() {
        try {
            cachedAppUid = systemContext.getPackageManager().getPackageUid(APP_PACKAGE, 0);
        } catch (PackageManager.NameNotFoundException ignored) {
            cachedAppUid = -1;
        } catch (Throwable t) {
            Log.w(TAG, "getPackageUid failed: " + t.getMessage());
        }
    }

    private boolean isAuthorizedUid(int uid) {
        if (uid == 0 || uid == Process.SYSTEM_UID || uid == 2000) return true;
        if (cachedAppUid < 0) refreshAppUid();
        return cachedAppUid > 0 && uid == cachedAppUid;
    }

    private static String sendLocalCommand(String cmd) {
        try (LocalSocket sock = new LocalSocket()) {
            sock.connect(new LocalSocketAddress(
                    StageConstants.DAEMON_SOCKET_NAME,
                    LocalSocketAddress.Namespace.ABSTRACT));
            sock.setSoTimeout(3000);
            BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8));
            BufferedReader reader = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
            writer.write(cmd);
            writer.write('\n');
            writer.flush();
            String resp = reader.readLine();
            return resp != null ? resp : errorJson("empty response");
        } catch (Throwable t) {
            return errorJson("connect failed: " + t.getMessage());
        }
    }

    private void startWatchdog() {
        Thread t = new Thread(() -> {
            while (running.get()) {
                try {
                    Thread.sleep(5000L);
                    if (!running.get()) break;
                    StageConfig cfg = readConfig();
                    StageResourceMonitor.DeviceBatteryInfo bat = readDeviceBatteryInfo();
                    int pct = bat.percent;
                    if (pct >= 0 && cfg.getMinBatteryPercent() > 0 && pct <= cfg.getMinBatteryPercent()) {
                        if (isBlackoutActiveFromBeacon()) {
                            Log.w(TAG, "Battery " + pct + "% <= min " + cfg.getMinBatteryPercent() + "%, forcing blackout off");
                            sendSystemBroadcast(StageConstants.ACTION_BLACKOUT_OFF, "low_battery");
                        }
                    }
                    displayPool.reapDeadSlots(taskQuery);
                    reconcileResourceAndMuteState(cfg, bat, false, null);
                    int stagedCount = countStagedTasks();
                    StageSafetyPolicy.TriggerResult safetyTrigger = safetyPolicy.evaluate(
                            cfg, bat.percent, bat.tempC, bat.charging, stagedCount
                    );
                    if (safetyTrigger != null) {
                        Log.w(TAG, "Safety guard triggered: " + safetyTrigger.reason
                                + " (value=" + safetyTrigger.displayValue
                                + ", staged=" + stagedCount + ")");
                        unstageAllTasks(safetyTrigger.reason);
                        displayPool.releaseAll();
                        releaseWakeLock();
                        sendSafetyAlertToApp(safetyTrigger.reason, safetyTrigger.displayValue, stagedCount);
                    }
                    syncWakeLock();
                } catch (InterruptedException e) {
                    break;
                } catch (Throwable tr) {
                    Log.w(TAG, "Watchdog error: " + tr.getMessage());
                }
            }
        }, "VirtualStage-Watchdog");
        t.setDaemon(true);
        t.start();
    }

    private boolean isBlackoutActiveFromBeacon() {
        try {
            String raw = Settings.Global.getString(systemContext.getContentResolver(), StageConstants.SETTING_BEACON);
            if (raw == null || raw.isEmpty()) return false;
            return new JSONObject(raw).optBoolean("blackoutActive", false);
        } catch (Throwable t) {
            return false;
        }
    }

    private StageConfig readConfig() {
        try {
            String raw = Settings.Global.getString(systemContext.getContentResolver(), StageConstants.SETTING_CONFIG);
            return StageConfig.Companion.fromJson(raw);
        } catch (Throwable t) {
            return new StageConfig();
        }
    }

    private int readBatteryPercent() {
        return readDeviceBatteryInfo().percent;
    }

    private StageResourceMonitor.DeviceBatteryInfo readDeviceBatteryInfo() {
        int pct = -1;
        float tempC = Float.NaN;
        int voltageMv = 0;
        int currentRaw = 0;
        boolean charging = false;
        try {
            Intent intent = systemContext.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (intent != null) {
                int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                if (level >= 0 && scale > 0) pct = (level * 100) / scale;
                int tempTenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
                if (tempTenths != Integer.MIN_VALUE && tempTenths > -500 && tempTenths < 1500) {
                    tempC = tempTenths / 10f;
                }
                voltageMv = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0);
                int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                int plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
                charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                        || status == BatteryManager.BATTERY_STATUS_FULL
                        || plugged != 0;
            }
            BatteryManager bm = systemContext.getSystemService(BatteryManager.class);
            if (bm != null) {
                if (pct < 0) {
                    int cap = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
                    if (cap >= 0 && cap <= 100) pct = cap;
                }
                currentRaw = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
            }
        } catch (Throwable ignored) {
        }
        if (pct < 0) {
            int cap = ProcStatsParser.parseSysfsInt(readSysfsText("/sys/class/power_supply/battery/capacity"), -1);
            if (cap >= 0 && cap <= 100) pct = cap;
        }
        if (!Float.isFinite(tempC)) {
            tempC = ProcStatsParser.parseSysfsTempC(readSysfsText("/sys/class/power_supply/battery/temp"));
        }
        if (voltageMv <= 0) {
            voltageMv = ProcStatsParser.parseSysfsVoltageMv(readSysfsText("/sys/class/power_supply/battery/voltage_now"));
        }
        if (currentRaw == 0 || currentRaw == Integer.MIN_VALUE) {
            currentRaw = ProcStatsParser.parseSysfsInt(readSysfsText("/sys/class/power_supply/battery/current_now"), 0);
        }
        if (!charging) {
            charging = ProcStatsParser.parseSysfsCharging(readSysfsText("/sys/class/power_supply/battery/status"));
        }
        float watts = ProcStatsParser.computePowerWatts(currentRaw, voltageMv);
        return new StageResourceMonitor.DeviceBatteryInfo(pct, tempC, watts, charging);
    }

    private static String readSysfsText(String path) {
        try {
            java.io.File file = new java.io.File(path);
            if (!file.isFile()) return null;
            return new String(java.nio.file.Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void serveLoop() throws Exception {
        ThreadPoolExecutor clientPool = new ThreadPoolExecutor(
                2,
                MAX_CLIENT_THREADS,
                30L,
                TimeUnit.SECONDS,
                new SynchronousQueue<>(),
                new ThreadFactory() {
                    private final AtomicInteger tid = new AtomicInteger(1);

                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "VirtualStage-Client-" + tid.getAndIncrement());
                        t.setDaemon(true);
                        return t;
                    }
                }
        );

        LocalServerSocket server = new LocalServerSocket(StageConstants.DAEMON_SOCKET_NAME);
        this.serverSocket = server;
        Log.i(TAG, "StageDaemon listening on @" + StageConstants.DAEMON_SOCKET_NAME + " pid=" + Process.myPid());
        try {
            while (running.get()) {
                final LocalSocket client;
                try {
                    client = server.accept();
                } catch (IOException e) {
                    if (!running.get()) break;
                    throw e;
                }
                try {
                    clientPool.execute(() -> handleClient(client));
                } catch (RejectedExecutionException full) {
                    Log.w(TAG, "Client pool saturated (max=" + MAX_CLIENT_THREADS + "), dropping connection");
                    try {
                        client.close();
                    } catch (IOException ignored) {
                    }
                }
            }
        } finally {
            closeServerQuietly(server);
            clientPool.shutdownNow();
            releaseWakeLock();
            displayPool.shutdown();
        }
    }

    private void closeServerQuietly(LocalServerSocket server) {
        if (server == null) return;
        try {
            server.close();
        } catch (IOException ignored) {
        }
    }

    private void handleClient(LocalSocket client) {
        try (LocalSocket s = client) {
            Credentials cred = s.getPeerCredentials();
            int peerUid = cred != null ? cred.getUid() : -1;
            if (!isAuthorizedUid(peerUid)) {
                Log.w(TAG, "Rejected unauthorized socket peer uid=" + peerUid);
                return;
            }
            InputStream rawIn = new BufferedInputStream(s.getInputStream());
            OutputStream rawOut = s.getOutputStream();
            String line = DaemonCommandParser.readAsciiLine(rawIn, 4096);
            String trimmed = line == null ? "" : line.trim();
            String upper = trimmed.toUpperCase();
            if (upper.startsWith("SNAPSHOT_BIN")) {
                captureService.handleSnapshotBin(trimmed, rawOut);
                return;
            }
            if (upper.startsWith("PREVIEW_STREAM")) {
                captureService.handlePreviewStream(trimmed, rawOut);
                return;
            }
            if (upper.startsWith("PREVIEW_H264")) {
                h264Service.handleH264Stream(trimmed, rawOut);
                return;
            }
            if (upper.startsWith("INPUT_STREAM")) {
                inputService.handleInputStream(trimmed, rawIn);
                return;
            }
            String resp = handleCommand(trimmed);
            byte[] respBytes = (resp + "\n").getBytes(StandardCharsets.UTF_8);
            rawOut.write(respBytes);
            rawOut.flush();
        } catch (Throwable t) {
            Log.w(TAG, "Client error: " + t.getMessage());
        }
    }

    private String handleCommand(String cmdLine) {
        try {
            if (cmdLine.isEmpty()) return errorJson("empty command");
            String[] parts = cmdLine.split("\\s+", 3);
            String op = parts[0].toUpperCase();
            switch (op) {
                case "PING":
                    return new JSONObject()
                            .put("ok", true)
                            .put("pid", Process.myPid())
                            .put("apkPath", DAEMON_APK_PATH)
                            .toString();
                case "STATUS":
                    return buildStatusJson().toString();
                case "ENSURE_VD": {
                    StageConfig cfg = readConfig();
                    int id = displayPool.ensureVirtualDisplayForConfig(cfg, taskQuery);
                    return buildStatusJson().put("vdId", id).toString();
                }
                case "RELEASE_VD":
                    unstageAllTasks("released");
                    displayPool.releaseAll();
                    releaseWakeLock();
                    return buildStatusJson().toString();
                case "STAGE_TOP": {
                    int id = stageTopTaskOnDisplay0();
                    return buildStatusJson().put("stagedTaskId", id).toString();
                }
                case "STAGE_PKG": {
                    if (parts.length < 2) return errorJson("missing package");
                    int id = stagePackage(parts[1]);
                    return buildStatusJson().put("stagedTaskId", id).toString();
                }
                case "STAGE_TASK": {
                    if (parts.length < 2) return errorJson("missing taskId");
                    int tid = Integer.parseInt(parts[1]);
                    int id = stageTask(tid);
                    return buildStatusJson().put("stagedTaskId", id).toString();
                }
                case "UNSTAGE": {
                    if (parts.length < 2) return errorJson("missing taskId");
                    int tid = Integer.parseInt(parts[1]);
                    unstageTask(tid);
                    return buildStatusJson().toString();
                }
                case "UNSTAGE_ALL":
                    unstageAllTasks("unstaged");
                    return buildStatusJson().toString();
                case "REAP": {
                    int tid = parts.length >= 2 ? Integer.parseInt(parts[1]) : -1;
                    displayPool.reapReturnedTaskSlot(tid, taskQuery);
                    reconcileResourceAndMuteState(readConfig(), readDeviceBatteryInfo(), false, "returned");
                    syncWakeLock();
                    return buildStatusJson().toString();
                }
                case "MUTE_TASK": {
                    DaemonCommandParser.MuteTaskRequest req = DaemonCommandParser.parseMuteTask(cmdLine);
                    if (req == null) return errorJson("invalid MUTE_TASK args");
                    StageConfig cfg = readConfig();
                    List<StagedAudioMuteManager.TaskUidInfo> stagedUids = collectStagedUidInfos();
                    boolean ok = muteManager.setTaskMuted(req.taskId, req.muted, stagedUids, cfg);
                    return buildStatusJson().put("muted", req.muted).put("updated", ok).toString();
                }
                case "HISTORY":
                    return resourceMonitor.buildHistoryJson().toString();
                case "CLEAR_HISTORY":
                    resourceMonitor.clearHistory();
                    return new JSONObject().put("ok", true).toString();
                case "SYNC_CONFIG":
                    reconcileResourceAndMuteState(readConfig(), readDeviceBatteryInfo(), false, null);
                    return buildStatusJson().toString();
                case "BLACKOUT": {
                    String mode = parts.length >= 2 ? parts[1].toLowerCase() : "toggle";
                    String action = "on".equals(mode)
                            ? StageConstants.ACTION_BLACKOUT_ON
                            : ("off".equals(mode) ? StageConstants.ACTION_BLACKOUT_OFF : StageConstants.ACTION_BLACKOUT_TOGGLE);
                    sendSystemBroadcast(action, "daemon_cmd");
                    return new JSONObject().put("ok", true).put("action", action).toString();
                }
                case "PREVIEW":
                    return buildPreviewJson().toString();
                case "INPUT_TAP": {
                    DaemonCommandParser.InputTapRequest req = DaemonCommandParser.parseInputTap(cmdLine);
                    if (req == null) return errorJson("invalid INPUT_TAP args");
                    boolean injected = inputService.injectTap(req.displayId, req.x, req.y);
                    return new JSONObject().put("ok", true).put("injected", injected).toString();
                }
                case "INPUT_KEY": {
                    DaemonCommandParser.InputKeyRequest req = DaemonCommandParser.parseInputKey(cmdLine);
                    if (req == null) return errorJson("invalid INPUT_KEY args");
                    boolean injected = inputService.injectKey(req.displayId, req.keyCode);
                    return new JSONObject().put("ok", true).put("injected", injected).toString();
                }
                case "INPUT_SWIPE": {
                    DaemonCommandParser.InputSwipeRequest req = DaemonCommandParser.parseInputSwipe(cmdLine);
                    if (req == null) return errorJson("invalid INPUT_SWIPE args");
                    boolean injected = inputService.injectSwipe(
                            req.displayId, req.x1, req.y1, req.x2, req.y2, req.durationMs);
                    return new JSONObject()
                            .put("ok", true)
                            .put("injected", injected)
                            .put("displayId", req.displayId)
                            .put("durationMs", req.durationMs)
                            .toString();
                }
                case "INPUT_TEXT": {
                    DaemonCommandParser.InputTextRequest req = DaemonCommandParser.parseInputText(cmdLine);
                    if (req == null) return errorJson("invalid INPUT_TEXT args");
                    int dispatched = inputService.injectText(req.displayId, req.text);
                    return new JSONObject()
                            .put("ok", true)
                            .put("displayId", req.displayId)
                            .put("requested", req.text.length())
                            .put("dispatched", dispatched)
                            .toString();
                }
                case "DUMP_UI": {
                    DaemonCommandParser.DumpUiRequest req = DaemonCommandParser.parseDumpUi(cmdLine);
                    if (req == null) return errorJson("invalid DUMP_UI args");
                    try {
                        return uiDumper.dump(req.displayId, req.maxNodes).toString();
                    } catch (Throwable t) {
                        // Root UI automation is best-effort: the app falls back to its own
                        // accessibility bridge, so report the reason instead of failing hard.
                        return errorJson("root dump failed: " + t.getMessage());
                    }
                }
                case "TAP_NODE": {
                    DaemonCommandParser.TapNodeRequest req = DaemonCommandParser.parseTapNode(cmdLine);
                    if (req == null) return errorJson("invalid TAP_NODE args");
                    String strategy = uiDumper.clickNode(req.displayId, req.nodeId);
                    if (strategy != null) {
                        return new JSONObject()
                                .put("ok", true)
                                .put("displayId", req.displayId)
                                .put("nodeId", req.nodeId)
                                .put("method", strategy)
                                .put("clicked", true)
                                .put("label", uiDumper.nodeLabel(req.displayId, req.nodeId))
                                .toString();
                    }
                    int[] center = uiDumper.nodeCenter(req.displayId, req.nodeId);
                    if (center == null) {
                        return errorJson("nodeId " + req.nodeId + " not in last dump of display " + req.displayId);
                    }
                    if (req.displayId == 0) {
                        return errorJson("main display does not accept coordinate injection");
                    }
                    boolean injected = inputService.injectTap(req.displayId, center[0], center[1]);
                    return new JSONObject()
                            .put("ok", true)
                            .put("displayId", req.displayId)
                            .put("nodeId", req.nodeId)
                            .put("method", "root-coordinate")
                            .put("clicked", injected)
                            .put("label", uiDumper.nodeLabel(req.displayId, req.nodeId))
                            .put("x", center[0])
                            .put("y", center[1])
                            .toString();
                }
                case "TEXT_UI": {
                    // Same wire format as INPUT_TEXT: TEXT_UI <displayId> <base64(utf-8)>
                    DaemonCommandParser.InputTextRequest req = DaemonCommandParser.parseInputText(cmdLine);
                    if (req == null) return errorJson("invalid TEXT_UI args");
                    try {
                        boolean committed = uiDumper.setText(req.displayId, req.text);
                        return new JSONObject()
                                .put("ok", true)
                                .put("displayId", req.displayId)
                                .put("committed", committed)
                                .toString();
                    } catch (Throwable t) {
                        return errorJson("root set-text failed: " + t.getMessage());
                    }
                }
                case "DISPLAYS":
                    return buildDisplaysJson().toString();
                case "ROTATE_VD": {
                    if (parts.length < 2) return errorJson("missing displayId");
                    int did = Integer.parseInt(parts[1]);
                    int rot = displayPool.toggleDisplayRotation(did);
                    return new JSONObject().put("ok", rot >= 0).put("displayId", did).put("rotation", rot).toString();
                }
                case "SHUTDOWN":
                    unstageAllTasks("shutdown");
                    displayPool.releaseAll();
                    releaseWakeLock();
                    if (lastNotifiedStagedCount > 0) {
                        sendStagedStatusToApp("{\"ok\":true,\"stagedTasks\":[]}");
                        lastNotifiedStagedCount = 0;
                        lastNotifiedStagedSig = "";
                        lastNotifiedStagedAtMs = 0L;
                    }
                    running.set(false);
                    closeServerQuietly(serverSocket);
                    return new JSONObject().put("ok", true).toString();
                default:
                    return errorJson("unknown command: " + op);
            }
        } catch (Throwable t) {
            Log.e(TAG, "Command failed: " + cmdLine, t);
            return errorJson(t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private int stageTopTaskOnDisplay0() throws Exception {
        List<TaskSummary> tasks = queryTasksOnDisplay(0);
        for (TaskSummary t : tasks) {
            if (!t.isHome && !APP_PACKAGE.equals(t.packageName) && !"com.android.systemui".equals(t.packageName)) {
                return stageTask(t.taskId);
            }
        }
        return -1;
    }

    private int stagePackage(String pkg) throws Exception {
        List<TaskSummary> tasks = queryTasksOnDisplay(0);
        for (TaskSummary t : tasks) {
            if (pkg.equals(t.packageName)) {
                return stageTask(t.taskId);
            }
        }
        for (VirtualDisplayPool.StageSlot slot : displayPool.snapshotSlots()) {
            for (TaskSummary t : queryTasksOnDisplay(slot.displayId)) {
                if (pkg.equals(t.packageName)) {
                    syncWakeLock();
                    return t.taskId;
                }
            }
        }
        return -1;
    }

    private int stageTask(int taskId) throws Exception {
        StageConfig cfg = readConfig();
        Boolean preferLandscape = null;
        String targetPkg = null;
        try {
            for (TaskSummary t : queryTasksOnDisplay(0)) {
                if (t.taskId == taskId) {
                    preferLandscape = t.isLandscape;
                    targetPkg = t.packageName;
                    break;
                }
            }
        } catch (Throwable ignored) {
        }
        StageConfig effectiveCfg = (targetPkg != null && !targetPkg.isEmpty())
                ? cfg.resolveConfigForPackage(targetPkg)
                : cfg;
        int targetVd = displayPool.allocateSlotForTask(taskId, effectiveCfg, preferLandscape, taskQuery);
        moveRootTaskMethod.invoke(atm, taskId, targetVd);
        reconcileResourceAndMuteState(cfg, readDeviceBatteryInfo(), false, null);
        syncWakeLock();
        Log.i(TAG, "Staged task #" + taskId + " -> D#" + targetVd + " (preferLand=" + preferLandscape + ", active VDs=" + displayPool.snapshotSlots().size() + ")");
        return taskId;
    }

    private void unstageTask(int taskId) throws Exception {
        moveRootTaskMethod.invoke(atm, taskId, 0);
        for (VirtualDisplayPool.StageSlot slot : displayPool.snapshotSlots()) {
            boolean empty = false;
            try {
                empty = queryTasksOnDisplay(slot.displayId).isEmpty();
            } catch (Throwable ignored) {
            }
            if (slot.ownerTaskId == taskId || (slot.ownerTaskId > 0 && empty)) {
                displayPool.releaseSlotIfPresent(slot.displayId);
            }
        }
        reconcileResourceAndMuteState(readConfig(), readDeviceBatteryInfo(), false, "unstaged");
        syncWakeLock();
        Log.i(TAG, "Unstaged task #" + taskId + " -> D#0");
    }

    private void unstageAllTasks(String reason) {
        for (VirtualDisplayPool.StageSlot slot : displayPool.snapshotSlots()) {
            try {
                List<TaskSummary> staged = queryTasksOnDisplay(slot.displayId);
                for (TaskSummary t : staged) {
                    try {
                        moveRootTaskMethod.invoke(atm, t.taskId, 0);
                    } catch (Throwable tr) {
                        Log.w(TAG, "Failed to move task #" + t.taskId + " back: " + tr.getMessage());
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "unstageAllTasks err on D#" + slot.displayId + ": " + t.getMessage());
            }
            displayPool.releaseSlotIfPresent(slot.displayId);
        }
        resourceMonitor.finalizeAllSessions(readDeviceBatteryInfo(), reason);
        muteManager.restoreAll();
        syncWakeLock();
    }

    private void syncWakeLock() {
        boolean need = false;
        for (VirtualDisplayPool.StageSlot slot : displayPool.snapshotSlots()) {
            try {
                if (!queryTasksOnDisplay(slot.displayId).isEmpty()) {
                    need = true;
                    break;
                }
            } catch (Throwable ignored) {
            }
        }
        if (!need) {
            need = isBlackoutActiveFromBeacon();
        }
        if (need) {
            acquireWakeLock();
        } else {
            releaseWakeLock();
        }
    }

    private synchronized void acquireWakeLock() {
        if (wakeLock == null) {
            wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VirtualStage:StageWake");
            wakeLock.setReferenceCounted(false);
        }
        if (!wakeLock.isHeld()) {
            wakeLock.acquire();
        }
    }

    private synchronized void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) {
            try {
                wakeLock.release();
            } catch (Throwable ignored) {
            }
        }
    }

    @SuppressLint("WrongConstant")
    private void sendSystemBroadcast(String action, String reason) {
        Intent intent = new Intent(action);
        intent.putExtra(StageConstants.EXTRA_REASON, reason);
        intent.addFlags(FLAG_RECEIVER_INCLUDE_BACKGROUND);
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            android.os.Bundle opts = android.app.BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle();
            systemContext.sendBroadcast(intent, null, opts);
        } else {
            systemContext.sendBroadcast(intent);
        }
    }

    @SuppressLint("WrongConstant")
    private void sendSafetyAlertToApp(String reason, int value, int count) {
        try {
            Intent intent = new Intent(StageConstants.ACTION_SAFETY_ALERT);
            intent.setPackage(APP_PACKAGE);
            intent.putExtra(StageConstants.EXTRA_REASON, reason);
            intent.putExtra(StageConstants.EXTRA_VALUE, value);
            intent.putExtra(StageConstants.EXTRA_COUNT, count);
            intent.addFlags(FLAG_RECEIVER_INCLUDE_BACKGROUND);
            if (android.os.Build.VERSION.SDK_INT >= 34) {
                android.os.Bundle opts = android.app.BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle();
                systemContext.sendBroadcast(intent, null, opts);
            } else {
                systemContext.sendBroadcast(intent);
            }
        } catch (Throwable t) {
            Log.w(TAG, "sendSafetyAlertToApp failed: " + t.getMessage());
        }
    }

    private void maybeBroadcastStagedStatus(
            List<TaskSummary> staged,
            StageConfig cfg,
            StageResourceMonitor.DeviceBatteryInfo battery
    ) {
        if (!cfg.getPersistentStageNotification() || staged.isEmpty()) {
            if (lastNotifiedStagedCount > 0) {
                sendStagedStatusToApp("{\"ok\":true,\"stagedTasks\":[]}");
                lastNotifiedStagedCount = 0;
                lastNotifiedStagedSig = "";
                lastNotifiedStagedAtMs = 0L;
            }
            return;
        }
        StringBuilder sig = new StringBuilder();
        for (TaskSummary t : staged) {
            boolean muted = muteManager.isMuted(t.uid, t.packageName);
            sig.append(t.taskId).append(':').append(t.displayId).append(':').append(muted).append(';');
        }
        String nextSig = sig.toString();
        long now = System.currentTimeMillis();
        boolean structureChanged = !nextSig.equals(lastNotifiedStagedSig);
        boolean periodicInteractive = powerManager.isInteractive() && (now - lastNotifiedStagedAtMs >= 5000L);
        if (!structureChanged && !periodicInteractive) {
            return;
        }
        try {
            JSONObject payload = new JSONObject()
                    .put("ok", true)
                    .put("batteryPercent", battery.percent)
                    .put("isCharging", battery.charging)
                    .put("stagedTasks", toJsonArray(staged, true));
            if (Float.isFinite(battery.tempC)) {
                payload.put("batteryTempC", battery.tempC);
            }
            sendStagedStatusToApp(payload.toString());
            lastNotifiedStagedCount = staged.size();
            lastNotifiedStagedSig = nextSig;
            lastNotifiedStagedAtMs = now;
        } catch (Throwable t) {
            Log.w(TAG, "maybeBroadcastStagedStatus failed: " + t.getMessage());
        }
    }

    @SuppressLint("WrongConstant")
    private void sendStagedStatusToApp(String payloadJson) {
        try {
            Intent intent = new Intent(StageConstants.ACTION_STAGED_STATUS);
            intent.setPackage(APP_PACKAGE);
            intent.putExtra(StageConstants.EXTRA_PAYLOAD, payloadJson);
            intent.addFlags(FLAG_RECEIVER_INCLUDE_BACKGROUND);
            if (android.os.Build.VERSION.SDK_INT >= 34) {
                android.os.Bundle opts = android.app.BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle();
                systemContext.sendBroadcast(intent, null, opts);
            } else {
                systemContext.sendBroadcast(intent);
            }
        } catch (Throwable t) {
            Log.w(TAG, "sendStagedStatusToApp failed: " + t.getMessage());
        }
    }

    private int countStagedTasks() {
        int count = 0;
        for (VirtualDisplayPool.StageSlot slot : displayPool.snapshotSlots()) {
            try {
                count += queryTasksOnDisplay(slot.displayId).size();
            } catch (Throwable ignored) {
            }
        }
        return count;
    }

    private void reconcileResourceAndMuteState(
            StageConfig cfg,
            StageResourceMonitor.DeviceBatteryInfo battery,
            boolean forceSample,
            String explicitEndReason
    ) {
        try {
            List<VirtualDisplayPool.StageSlot> activeSlots = displayPool.snapshotSlots();
            List<TaskSummary> staged = new ArrayList<>();
            for (VirtualDisplayPool.StageSlot slot : activeSlots) {
                long sf = slot.frameCount.get();
                for (TaskSummary t : queryTasksOnDisplay(slot.displayId)) {
                    t.slotFrames = sf;
                    staged.add(t);
                }
            }
            List<TaskSummary> d0 = queryTasksOnDisplay(0);
            reconcileWithTasks(staged, d0, cfg, battery, forceSample, explicitEndReason);
        } catch (Throwable t) {
            Log.w(TAG, "reconcileResourceAndMuteState failed: " + t.getMessage());
        }
    }

    private void reconcileWithTasks(
            List<TaskSummary> staged,
            List<TaskSummary> d0,
            StageConfig cfg,
            StageResourceMonitor.DeviceBatteryInfo battery,
            boolean forceSample,
            String explicitEndReason
    ) {
        List<StagedAudioMuteManager.TaskUidInfo> uidInfos = new ArrayList<>(staged.size());
        for (TaskSummary t : staged) {
            t.uid = resolveUid(t.packageName, t.userId);
            uidInfos.add(new StagedAudioMuteManager.TaskUidInfo(t.taskId, t.uid, t.packageName));
        }
        muteManager.syncStagedTasks(uidInfos, cfg);

        Set<Integer> d0Ids = new HashSet<>(d0.size());
        for (TaskSummary t : d0) {
            d0Ids.add(t.taskId);
        }
        List<StageResourceMonitor.TaskSampleInput> inputs = new ArrayList<>(staged.size());
        for (TaskSummary t : staged) {
            boolean muted = muteManager.isMuted(t.uid, t.packageName);
            inputs.add(new StageResourceMonitor.TaskSampleInput(t.taskId, t.packageName, t.userId, t.uid, t.slotFrames, muted));
        }
        resourceMonitor.sampleAndReconcile(inputs, d0Ids, battery, forceSample, explicitEndReason);
        maybeBroadcastStagedStatus(staged, cfg, battery);
    }

    private List<StagedAudioMuteManager.TaskUidInfo> collectStagedUidInfos() throws Exception {
        List<VirtualDisplayPool.StageSlot> activeSlots = displayPool.snapshotSlots();
        List<StagedAudioMuteManager.TaskUidInfo> out = new ArrayList<>();
        for (VirtualDisplayPool.StageSlot slot : activeSlots) {
            for (TaskSummary t : queryTasksOnDisplay(slot.displayId)) {
                int uid = resolveUid(t.packageName, t.userId);
                out.add(new StagedAudioMuteManager.TaskUidInfo(t.taskId, uid, t.packageName));
            }
        }
        return out;
    }

    private int resolveUid(String pkg, int userId) {
        if (pkg == null || pkg.isEmpty()) return -1;
        String key = userId + ":" + pkg;
        synchronized (uidCache) {
            Integer cached = uidCache.get(key);
            if (cached != null) return cached;
        }
        int uid = -1;
        try {
            PackageManager pm = systemContext.getPackageManager();
            if (userId != 0) {
                try {
                    Method m = PackageManager.class.getMethod("getPackageUidAsUser", String.class, int.class);
                    Object res = m.invoke(pm, pkg, userId);
                    if (res instanceof Integer) uid = (Integer) res;
                } catch (Throwable ignored) {
                }
            }
            if (uid <= 0) {
                uid = pm.getPackageUid(pkg, 0);
            }
        } catch (Throwable ignored) {
        }
        if (uid > 0) {
            synchronized (uidCache) {
                uidCache.put(key, uid);
            }
        }
        return uid;
    }

    private JSONObject buildDisplaysJson() throws Exception {
        displayPool.reapDeadSlots(taskQuery);
        JSONArray displays = new JSONArray();
        for (VirtualDisplayPool.StageSlot slot : displayPool.snapshotSlots()) {
            VirtualDisplayPool.DisplayGeometry geo = displayPool.queryDisplayGeometry(slot);
            String name = "";
            try {
                android.view.Display display = slot.virtualDisplay.getDisplay();
                if (display != null) name = display.getName();
            } catch (Throwable ignored) {
            }

            JSONArray tasksArr = new JSONArray();
            String pkg = "";
            String top = "";
            int ownerTaskId = slot.ownerTaskId;
            for (TaskSummary t : queryTasksOnDisplay(slot.displayId)) {
                tasksArr.put(new JSONObject()
                        .put("taskId", t.taskId)
                        .put("packageName", t.packageName)
                        .put("topActivity", t.topActivity)
                        .put("visible", t.visible)
                        .put("running", t.isRunning));
                if (pkg.isEmpty() && !t.isHome && !t.packageName.isEmpty()) {
                    pkg = t.packageName;
                    top = t.topActivity;
                    if (ownerTaskId <= 0) ownerTaskId = t.taskId;
                }
            }

            displays.put(new JSONObject()
                    .put("displayId", slot.displayId)
                    .put("name", name)
                    .put("width", geo.logicalWidth)
                    .put("height", geo.logicalHeight)
                    .put("dpi", slot.dpi)
                    .put("rotation", geo.rotation)
                    .put("taskId", ownerTaskId)
                    .put("packageName", pkg)
                    .put("topActivity", top)
                    .put("frameCount", slot.frameCount.get())
                    .put("lastFrameMs", slot.lastFrameMs.get())
                    .put("wakeLockHeld", slot.displayWakeLock != null && slot.displayWakeLock.isHeld())
                    .put("tasks", tasksArr));
        }

        JSONObject main = new JSONObject().put("displayId", 0);
        try {
            DisplayManager dm = systemContext.getSystemService(DisplayManager.class);
            android.view.Display display0 = dm == null ? null : dm.getDisplay(android.view.Display.DEFAULT_DISPLAY);
            if (display0 != null) {
                android.util.DisplayMetrics metrics = new android.util.DisplayMetrics();
                display0.getRealMetrics(metrics);
                main.put("name", display0.getName());
                main.put("width", metrics.widthPixels);
                main.put("height", metrics.heightPixels);
                main.put("dpi", metrics.densityDpi);
                main.put("rotation", display0.getRotation());
            }
        } catch (Throwable t) {
            main.put("error", String.valueOf(t.getMessage()));
        }

        return new JSONObject()
                .put("ok", true)
                .put("main", main)
                .put("displays", displays)
                .put("count", displays.length())
                .put("inputReady", inputService.isReady());
    }

    private JSONObject buildStatusJson() throws Exception {
        displayPool.reapDeadSlots(taskQuery);
        StageConfig cfg = readConfig();
        StageResourceMonitor.DeviceBatteryInfo bat = readDeviceBatteryInfo();
        List<VirtualDisplayPool.StageSlot> activeSlots = displayPool.snapshotSlots();
        JSONArray vdIdsArr = new JSONArray();
        List<TaskSummary> staged = new ArrayList<>();
        int primaryVd = -1;
        for (VirtualDisplayPool.StageSlot slot : activeSlots) {
            if (primaryVd < 0) primaryVd = slot.displayId;
            vdIdsArr.put(slot.displayId);
            long sf = slot.frameCount.get();
            for (TaskSummary t : queryTasksOnDisplay(slot.displayId)) {
                t.slotFrames = sf;
                staged.add(t);
            }
        }
        List<TaskSummary> d0 = queryTasksOnDisplay(0);
        reconcileWithTasks(staged, d0, cfg, bat, true, null);

        JSONObject root = new JSONObject()
                .put("ok", true)
                .put("pid", Process.myPid())
                .put("vdId", primaryVd)
                .put("vdIds", vdIdsArr)
                .put("vdCount", activeSlots.size())
                .put("frameCount", displayPool.getTotalFrameCount())
                .put("lastFrameMs", displayPool.getLastFrameMs())
                .put("wakeLockHeld", wakeLock != null && wakeLock.isHeld())
                .put("batteryPercent", bat.percent)
                .put("isCharging", bat.charging)
                .put("sessionHistoryCount", resourceMonitor.getHistoryCount())
                .put("inputReady", inputService.isReady())
                .put("inputBackend", inputService.getBackendName())
                .put("uiDump", uiDumper.statusJson())
                .put("stagedTasks", toJsonArray(staged, true))
                .put("display0Tasks", toJsonArray(d0, false));
        if (Float.isFinite(bat.tempC)) {
            root.put("batteryTempC", bat.tempC);
        }
        if (Float.isFinite(bat.powerWatts)) {
            root.put("powerWatts", bat.powerWatts);
        }
        return root;
    }

    private JSONObject buildPreviewJson() throws Exception {
        List<VirtualDisplayPool.StageSlot> activeSlots = displayPool.snapshotSlots();
        int primaryVd = activeSlots.isEmpty() ? -1 : activeSlots.get(0).displayId;
        return new JSONObject()
                .put("ok", true)
                .put("vdId", primaryVd)
                .put("vdCount", activeSlots.size())
                .put("frameCount", displayPool.getTotalFrameCount());
    }

    private JSONArray toJsonArray(List<TaskSummary> tasks, boolean includeMetrics) throws Exception {
        JSONArray arr = new JSONArray();
        for (TaskSummary t : tasks) {
            JSONObject obj = new JSONObject()
                    .put("taskId", t.taskId)
                    .put("packageName", t.packageName)
                    .put("topActivity", t.topActivity)
                    .put("displayId", t.displayId)
                    .put("userId", t.userId)
                    .put("visible", t.visible)
                    .put("isRunning", t.isRunning)
                    .put("slotFrames", t.slotFrames);
            if (includeMetrics) {
                boolean muted = muteManager.isMuted(t.uid, t.packageName);
                obj.put("metrics", resourceMonitor.toMetricsJson(t.taskId, muted));
            }
            arr.put(obj);
        }
        return arr;
    }

    private List<TaskSummary> queryTasksOnDisplay(int displayId) throws Exception {
        List<?> raw = (List<?>) getTasksOnDisplayMethod.invoke(atm, displayId);
        List<TaskSummary> out = new ArrayList<>();
        if (raw == null) return out;
        for (Object obj : raw) {
            Class<?> c = obj.getClass();
            int taskId = c.getField("taskId").getInt(obj);
            int dId = c.getField("displayId").getInt(obj);
            int userId = 0;
            try {
                userId = c.getField("userId").getInt(obj);
            } catch (Throwable ignored) {
            }
            boolean visible = c.getField("visible").getBoolean(obj);
            boolean isRunning = c.getField("isRunning").getBoolean(obj);
            Object top = c.getField("topActivity").get(obj);
            String topStr = top != null ? top.toString() : "";
            String pkg = "";
            if (top != null) {
                pkg = (String) top.getClass().getMethod("getPackageName").invoke(top);
            }
            boolean isHome = false;
            Boolean isLandscape = null;
            try {
                Object cfg = c.getField("configuration").get(obj);
                int orient = cfg.getClass().getField("orientation").getInt(cfg);
                if (orient == 2) {
                    isLandscape = Boolean.TRUE;
                } else if (orient == 1) {
                    isLandscape = Boolean.FALSE;
                }
                Object winCfg = cfg.getClass().getField("windowConfiguration").get(cfg);
                int actType = (int) winCfg.getClass().getMethod("getActivityType").invoke(winCfg);
                isHome = (actType == 2 || actType == 3); // ACTIVITY_TYPE_HOME or RECENTS
                if (isLandscape == null) {
                    android.graphics.Rect bounds = (android.graphics.Rect) winCfg.getClass().getMethod("getBounds").invoke(winCfg);
                    if (bounds != null && !bounds.isEmpty()) {
                        isLandscape = bounds.width() > bounds.height();
                    }
                }
            } catch (Throwable ignored) {
            }
            if (!pkg.isEmpty()) {
                out.add(new TaskSummary(taskId, pkg, topStr, dId, userId, visible, isRunning, isHome, isLandscape));
            }
        }
        return out;
    }

    private static String errorJson(String msg) {
        try {
            return new JSONObject().put("ok", false).put("error", msg).toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"json\"}";
        }
    }

    static final class TaskSummary {
        final int taskId;
        final String packageName;
        final String topActivity;
        final int displayId;
        final int userId;
        final boolean visible;
        final boolean isRunning;
        final boolean isHome;
        final Boolean isLandscape;
        long slotFrames = 0L;
        int uid = -1;

        TaskSummary(int taskId, String packageName, String topActivity, int displayId, int userId, boolean visible, boolean isRunning, boolean isHome, Boolean isLandscape) {
            this.taskId = taskId;
            this.packageName = packageName;
            this.topActivity = topActivity;
            this.displayId = displayId;
            this.userId = userId;
            this.visible = visible;
            this.isRunning = isRunning;
            this.isHome = isHome;
            this.isLandscape = isLandscape;
        }
    }
}
