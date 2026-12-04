package com.virtualstage.daemon;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.annotation.SuppressLint;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.Looper;
import android.util.Log;
import android.util.SparseArray;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import com.virtualstage.model.StageConstants;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Root-side UI hierarchy reader.
 *
 * <p>The accessibility service in the app process can only see windows while the user keeps it
 * enabled. This daemon already runs as root via app_process, so it can own a
 * {@code UiAutomation} connection itself and read the window hierarchy of every display,
 * including VirtualStage virtual displays, without any user-facing setup.
 *
 * <p>Notes on the plumbing:
 * <ul>
 *   <li>{@code UiAutomation.connect(int)} and the constructor are hidden API, hence reflection.
 *       app_process is not an app process, so the hidden-API blocklist does not apply here -
 *       the same reason {@link InputInjectionService} can call {@code injectInputEvent}.</li>
 *   <li>The connection needs a spinning Looper to receive accessibility callbacks, so a
 *       dedicated thread owns it. Queries run on a *different* thread, because the interaction
 *       client delivers results back through the connection and blocking on the looper thread
 *       itself would deadlock.</li>
 *   <li>Node queries are not covered here: {@code AccessibilityNodeInfo.performAction} is plain
 *       public API and can be reached from the cached snapshot directly.</li>
 * </ul>
 */
@SuppressLint({"PrivateApi", "DiscouragedPrivateApi"})
final class RootUiDumper {

    private static final String TAG = StageConstants.DAEMON_TAG;

    /**
     * {@code UiAutomation.connect(int)} takes UiAutomation flags, not AccessibilityServiceInfo
     * flags. The two namespaces overlap: on current releases 0x2 is
     * {@code FLAG_DONT_USE_ACCESSIBILITY}, so passing a service-info flag here silently
     * disables the accessibility connection and every window query returns nothing.
     */
    private static final int CONNECT_FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES = 0x00000001;

    // AccessibilityServiceInfo flags were renumbered (FLAG_RETRIEVE_INTERACTIVE_WINDOWS is 0x1
    // before Android 14 and 0x40 from Android 14 on), so they are read from the runtime class
    // instead of being inlined from the compile SDK.
    private static final String INFO_FLAG_RETRIEVE_WINDOWS = "FLAG_RETRIEVE_INTERACTIVE_WINDOWS";
    private static final String INFO_FLAG_REPORT_VIEW_IDS = "FLAG_REPORT_VIEW_IDS";
    private static final String INFO_FLAG_INCLUDE_NOT_IMPORTANT = "FLAG_INCLUDE_NOT_IMPORTANT_VIEWS";

    private static final long LOOPER_START_TIMEOUT_MS = 5000L;
    private static final long QUERY_TIMEOUT_MS = 12_000L;
    private static final long CONNECT_RETRY_COOLDOWN_MS = 30_000L;
    private static final long CONNECTION_ID_TIMEOUT_MS = 3000L;
    private static final int WINDOW_RETRIES = 5;
    private static final long WINDOW_RETRY_DELAY_MS = 200L;

    private static final int MAX_DEPTH = 40;
    private static final int MAX_TEXT_CHARS = 200;

    private final Map<Integer, Snapshot> snapshots = new ConcurrentHashMap<>();

    private Looper automationLooper;
    private Object automation;
    private Method getWindowsOnAllDisplaysMethod;
    private Method getWindowsMethod;
    private Method windowDisplayIdMethod;
    private Method windowRootMethod;

    private long lastConnectAttemptMs;
    private String lastError = "";
    private volatile boolean degraded;
    private volatile String degradedReason = "";

    // Diagnostics for the most recent dump: how many windows the platform handed back,
    // whether their display id was readable, and why the query failed if it did.
    private volatile int lastRawWindowCount;
    private volatile boolean lastDisplayIdUnknown;
    private volatile String lastWindowError = "";
    private volatile String lastAvailableDisplays = "";
    private volatile String lastWindowQuery = "";
    private volatile int lastConnectionId;
    private volatile int lastConnectFlags;
    private volatile int lastServiceInfoFlags;
    private volatile String lastServiceInfoError = "";

    boolean isConnected() {
        return automation != null && lastConnectionId > 0;
    }

    JSONObject statusJson() {
        JSONObject status = new JSONObject();
        try {
            status.put("connected", isConnected());
            status.put("degraded", degraded);
            status.put("error", degraded ? degradedReason : lastError);
            status.put("cachedDisplays", snapshots.keySet().toString());
            status.put("connectionId", lastConnectionId);
            status.put("connectFlags", lastConnectFlags);
            status.put("serviceInfoFlags", lastServiceInfoFlags);
            if (!lastServiceInfoError.isEmpty()) status.put("serviceInfoError", lastServiceInfoError);
            status.put("lastWindows", lastAvailableDisplays);
            status.put("lastQuery", lastWindowQuery);
        } catch (Throwable ignored) {
        }
        return status;
    }

    /**
     * Reads the hierarchy of one display and caches node ids so a later {@link #clickNode} call
     * can act on them. Only nodes that are visible and have a non-empty area are reported:
     * zero-sized layout wrappers are noise for automation.
     */
    JSONObject dump(final int displayId, final int maxNodes) throws Exception {
        if (!ensureConnected()) throw new IllegalStateException(unavailableReason());
        try {
            return callGuarded(new Callable<JSONObject>() {
                @Override
                public JSONObject call() throws Exception {
                    List<AccessibilityWindowInfo> windows = windowsFor(displayId);
                    // The window list arrives asynchronously right after connecting; an empty
                    // result on the first query is not conclusive.
                    for (int attempt = 0; attempt < WINDOW_RETRIES && windows.isEmpty(); attempt++) {
                        Thread.sleep(WINDOW_RETRY_DELAY_MS);
                        windows = windowsFor(displayId);
                    }
                    return buildTree(displayId, windows, maxNodes);
                }
            }, QUERY_TIMEOUT_MS);
        } catch (Throwable t) {
            if (!isConnectionLost(t)) throw t;
            // The accessibility connection can be torn down by the system (service restart,
            // user switch). Rebuild it once instead of failing until the app restarts.
            resetConnection();
            if (!ensureConnected()) throw t;
            return callGuarded(new Callable<JSONObject>() {
                @Override
                public JSONObject call() throws Exception {
                    return buildTree(displayId, windowsFor(displayId), maxNodes);
                }
            }, QUERY_TIMEOUT_MS);
        }
    }

    private static boolean isConnectionLost(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            String message = cur.getMessage();
            if (message != null && message.contains("not connected")) return true;
            if (cur.getCause() == cur) break;
        }
        return false;
    }

    /** Returns the strategy that worked, or null when the node cannot be activated. */
    String clickNode(int displayId, int nodeId) {
        Snapshot snapshot = snapshots.get(displayId);
        if (snapshot == null) return null;
        Entry entry = snapshot.find(nodeId);
        if (entry == null || entry.node == null) return null;
        AccessibilityNodeInfo node = entry.node;
        try {
            node.refresh();
        } catch (Throwable ignored) {
        }
        if (entry.clickable && performClick(node)) return "root-node";
        AccessibilityNodeInfo parent = null;
        try {
            parent = node.getParent();
        } catch (Throwable ignored) {
        }
        for (int hop = 0; hop < 4 && parent != null; hop++) {
            boolean clickable = false;
            try {
                clickable = parent.isClickable();
            } catch (Throwable ignored) {
            }
            if (clickable && performClick(parent)) return "root-node-ancestor";
            try {
                parent = parent.getParent();
            } catch (Throwable t) {
                parent = null;
            }
        }
        return null;
    }

    /** Screen-space center of a node from the most recent dump, or null. */
    int[] nodeCenter(int displayId, int nodeId) {
        Snapshot snapshot = snapshots.get(displayId);
        if (snapshot == null) return null;
        Entry entry = snapshot.find(nodeId);
        if (entry == null || entry.bounds.isEmpty()) return null;
        return new int[]{entry.bounds.centerX(), entry.bounds.centerY()};
    }

    String nodeLabel(int displayId, int nodeId) {
        Snapshot snapshot = snapshots.get(displayId);
        if (snapshot == null) return null;
        Entry entry = snapshot.find(nodeId);
        return entry != null ? entry.label : null;
    }

    /**
     * Commits text through the focused editable node of a display. Unlike key-event injection
     * this supports non-ASCII input, and it does not need the app-side accessibility service.
     */
    boolean setText(final int displayId, final String text) throws Exception {
        if (text == null || text.isEmpty()) return false;
        if (!ensureConnected()) return false;
        return callGuarded(new Callable<Boolean>() {
            @Override
            public Boolean call() throws Exception {
                Bundle args = new Bundle();
                args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
                for (AccessibilityWindowInfo window : windowsFor(displayId)) {
                    AccessibilityNodeInfo root = rootOf(window);
                    if (root == null) continue;
                    AccessibilityNodeInfo focused = null;
                    try {
                        focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                    } catch (Throwable ignored) {
                    }
                    if (focused == null || !isEditable(focused)) continue;
                    if (commitText(focused, args)) return Boolean.TRUE;
                }
                Snapshot snapshot = snapshots.get(displayId);
                if (snapshot != null) {
                    for (Entry entry : snapshot.entries) {
                        if (!entry.editable || entry.node == null) continue;
                        boolean focused = false;
                        try {
                            focused = entry.node.isFocused();
                        } catch (Throwable ignored) {
                        }
                        if (focused && commitText(entry.node, args)) return Boolean.TRUE;
                    }
                }
                return Boolean.FALSE;
            }
        }, QUERY_TIMEOUT_MS);
    }

    // ---------------------------------------------------------------- connection

    private synchronized boolean ensureConnected() {
        if (isConnected()) return true;
        if (degraded) return false;
        long now = System.currentTimeMillis();
        if (now - lastConnectAttemptMs < CONNECT_RETRY_COOLDOWN_MS) return false;
        lastConnectAttemptMs = now;
        try {
            connectInternal();
            lastError = "";
            Log.i(TAG, "Root UI dump connected (UiAutomation)");
            return true;
        } catch (Throwable t) {
            lastError = describe(t);
            automation = null;
            lastConnectionId = -1;
            Log.w(TAG, "Root UI dump unavailable: " + lastError);
            return false;
        }
    }

    /** Drops the cached connection so the next query performs a fresh handshake. */
    private synchronized void resetConnection() {
        automation = null;
        lastConnectionId = -1;
        lastConnectAttemptMs = 0L;
    }

    private void connectInternal() throws Exception {
        Looper looper = ensureAutomationLooper();

        Class<?> automationClass = Class.forName("android.app.UiAutomation");
        Class<?> connectionClass = Class.forName("android.app.UiAutomationConnection");
        Class<?> connectionInterface = Class.forName("android.app.IUiAutomationConnection");

        Object connection = connectionClass.getConstructor().newInstance();
        Constructor<?> constructor = automationClass.getDeclaredConstructor(Looper.class, connectionInterface);
        constructor.setAccessible(true);
        Object instance = constructor.newInstance(looper, connection);

        Method connect = automationClass.getDeclaredMethod("connect", int.class);
        connect.setAccessible(true);
        lastConnectFlags = CONNECT_FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES;
        connect.invoke(instance, lastConnectFlags);

        this.getWindowsOnAllDisplaysMethod = optionalMethod(automationClass, "getWindowsOnAllDisplays");
        this.getWindowsMethod = optionalMethod(automationClass, "getWindows");
        if (getWindowsOnAllDisplaysMethod == null && getWindowsMethod == null) {
            throw new IllegalStateException("UiAutomation has no window query method");
        }
        this.windowDisplayIdMethod = optionalMethod(AccessibilityWindowInfo.class, "getDisplayId");
        this.windowRootMethod = optionalMethod(AccessibilityWindowInfo.class, "getRoot");
        if (windowRootMethod == null) {
            throw new IllegalStateException("AccessibilityWindowInfo.getRoot unavailable");
        }

        this.automation = instance;
        awaitConnectionId(automationClass, instance);
        if (lastConnectionId <= 0) {
            this.automation = null;
            throw new IllegalStateException("UiAutomation connection not established"
                    + " (connectFlags=" + lastConnectFlags + ")");
        }
        // Service info can only be changed once the connection exists; doing it before the
        // handshake finishes throws and leaves the window flag unset.
        applyServiceInfo(automationClass, instance);
    }

    /**
     * {@code connect()} only starts the handshake: the connection id is assigned when the
     * accessibility service calls back. Querying windows before that returns an empty list,
     * so wait briefly instead of reporting a bogus "no windows".
     */
    private void awaitConnectionId(Class<?> automationClass, Object instance) {
        Field idField = null;
        Field stateField = null;
        try {
            idField = automationClass.getDeclaredField("mConnectionId");
            idField.setAccessible(true);
            stateField = automationClass.getDeclaredField("mConnectionState");
            stateField.setAccessible(true);
        } catch (Throwable t) {
            Log.d(TAG, "connection state probe unavailable: " + describe(t));
        }
        long deadline = System.currentTimeMillis() + CONNECTION_ID_TIMEOUT_MS;
        String state = "";
        while (System.currentTimeMillis() < deadline) {
            int id = readInt(idField, instance, -1);
            state = readState(stateField, instance);
            if (id > 0) {
                lastConnectionId = id;
                Log.i(TAG, "UiAutomation connection ready: id=" + id + " state=" + state);
                return;
            }
            try {
                Thread.sleep(50L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        lastConnectionId = readInt(idField, instance, -1);
        Log.w(TAG, "UiAutomation connection not ready after " + CONNECTION_ID_TIMEOUT_MS
                + "ms: id=" + lastConnectionId + " state=" + state);
    }

    private static int readInt(Field field, Object target, int fallback) {
        if (field == null || target == null) return fallback;
        try {
            Object value = field.get(target);
            return value instanceof Integer ? (Integer) value : fallback;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    /** {@code mConnectionState} is a private enum; its name is all the diagnostics need. */
    private static String readState(Field field, Object target) {
        if (field == null || target == null) return "";
        try {
            Object value = field.get(target);
            return value == null ? "" : value.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    /**
     * A single long-lived looper thread owns the accessibility callback connection. It is created
     * once even when {@code connect} fails, so repeated retries do not leak threads.
     */
    private synchronized Looper ensureAutomationLooper() throws Exception {
        if (automationLooper != null) return automationLooper;
        final AtomicReference<Looper> holder = new AtomicReference<>();
        final CountDownLatch ready = new CountDownLatch(1);
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                Looper.prepare();
                holder.set(Looper.myLooper());
                ready.countDown();
                Looper.loop();
            }
        }, "VirtualStage-UiAutomation");
        thread.setDaemon(true);
        thread.start();
        if (!ready.await(LOOPER_START_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            throw new IllegalStateException("UiAutomation looper thread did not start");
        }
        Looper looper = holder.get();
        if (looper == null) throw new IllegalStateException("UiAutomation looper unavailable");
        automationLooper = looper;
        return looper;
    }

    /**
     * Interactive-window access is a service-info flag, not a connect flag. Ask for it (plus
     * view resource ids) after the connection is live; without it the platform reports zero
     * windows.
     */
    private void applyServiceInfo(Class<?> automationClass, Object instance) {
        lastServiceInfoFlags = 0;
        lastServiceInfoError = "";
        try {
            int retrieveWindows = serviceInfoFlag(INFO_FLAG_RETRIEVE_WINDOWS, 0x00000040);
            int reportViewIds = serviceInfoFlag(INFO_FLAG_REPORT_VIEW_IDS, 0x00000010);
            int includeNotImportant = serviceInfoFlag(INFO_FLAG_INCLUDE_NOT_IMPORTANT, 0x00000002);

            Method getInfo = automationClass.getMethod("getServiceInfo");
            Method setInfo = automationClass.getMethod("setServiceInfo", AccessibilityServiceInfo.class);
            Object raw = getInfo.invoke(instance);
            if (!(raw instanceof AccessibilityServiceInfo)) {
                lastServiceInfoError = "getServiceInfo returned " + (raw == null ? "null" : raw.getClass().getName());
                return;
            }
            AccessibilityServiceInfo info = (AccessibilityServiceInfo) raw;
            info.flags |= retrieveWindows | reportViewIds | includeNotImportant;
            setInfo.invoke(instance, info);
            lastServiceInfoFlags = info.flags;

            Object updated = getInfo.invoke(instance);
            if (updated instanceof AccessibilityServiceInfo) {
                int flags = ((AccessibilityServiceInfo) updated).flags;
                lastServiceInfoFlags = flags;
                if ((flags & retrieveWindows) == 0) {
                    lastServiceInfoError = "FLAG_RETRIEVE_INTERACTIVE_WINDOWS rejected (flags="
                            + flags + ")";
                }
            }
            Log.i(TAG, "UiAutomation service info flags: " + lastServiceInfoFlags
                    + " (retrieveWindows=0x" + Integer.toHexString(retrieveWindows) + ")");
        } catch (Throwable t) {
            lastServiceInfoError = describe(t);
            Log.d(TAG, "setServiceInfo failed: " + lastServiceInfoError);
        }
    }

    /** Reads an AccessibilityServiceInfo flag at runtime; values differ between releases. */
    private static int serviceInfoFlag(String name, int fallback) {
        try {
            Field field = AccessibilityServiceInfo.class.getField(name);
            return field.getInt(null);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    // ---------------------------------------------------------------- queries

    /**
     * Runs a query off the looper thread with a hard deadline. If the interaction client ever
     * blocks instead of returning, the daemon stays responsive: we abandon the call, mark the
     * backend degraded and let the caller fall back to the accessibility bridge.
     */
    private <T> T callGuarded(final Callable<T> task, long timeoutMs) throws Exception {
        if (degraded) throw new IllegalStateException(degradedReason);
        final AtomicReference<T> result = new AtomicReference<>();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final CountDownLatch done = new CountDownLatch(1);
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                // The interaction client constructs a Handler for accessibility events; a looper
                // must exist on this thread even though we never spin it (we do not need events).
                Looper.prepare();
                try {
                    result.set(task.call());
                } catch (Throwable t) {
                    failure.set(t);
                } finally {
                    done.countDown();
                }
            }
        }, "VirtualStage-UiDump");
        worker.setDaemon(true);
        worker.start();
        if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            degraded = true;
            degradedReason = "root UI dump timed out after " + timeoutMs + "ms";
            Log.w(TAG, degradedReason);
            throw new IllegalStateException(degradedReason);
        }
        Throwable error = failure.get();
        if (error != null) throw new IllegalStateException(describe(error));
        return result.get();
    }

    private List<AccessibilityWindowInfo> windowsFor(int displayId) {
        lastRawWindowCount = 0;
        lastDisplayIdUnknown = false;
        lastWindowError = "";
        lastAvailableDisplays = "";
        lastWindowQuery = "";
        Object raw = null;
        if (getWindowsOnAllDisplaysMethod != null) {
            try {
                raw = getWindowsOnAllDisplaysMethod.invoke(automation);
                lastWindowQuery = "getWindowsOnAllDisplays";
            } catch (Throwable t) {
                lastWindowError = "getWindowsOnAllDisplays: " + describe(t);
                Log.d(TAG, "getWindowsOnAllDisplays failed: " + describe(t));
            }
            if (raw instanceof SparseArray) {
                SparseArray<?> array = (SparseArray<?>) raw;
                lastAvailableDisplays = describeDisplays(array);
                Object perDisplay = array.get(displayId);
                if (perDisplay instanceof List) {
                    return castWindows((List<?>) perDisplay, displayId);
                }
                return Collections.emptyList();
            }
        }
        if (getWindowsMethod != null) {
            try {
                raw = getWindowsMethod.invoke(automation);
                lastWindowQuery = "getWindows";
            } catch (Throwable t) {
                if (lastWindowError.isEmpty()) lastWindowError = "getWindows: " + describe(t);
                Log.d(TAG, "getWindows failed: " + describe(t));
                return Collections.emptyList();
            }
            if (raw instanceof List) return castWindows((List<?>) raw, displayId);
        }
        return Collections.emptyList();
    }

    /** "displayId:windowCount" pairs, so an unexpected display id is obvious in the response. */
    private String describeDisplays(SparseArray<?> array) {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < array.size(); i++) {
            if (builder.length() > 0) builder.append(',');
            builder.append(array.keyAt(i)).append(':');
            Object value = array.valueAt(i);
            builder.append(value instanceof List ? ((List<?>) value).size() : "?");
        }
        return builder.toString();
    }

    private List<AccessibilityWindowInfo> castWindows(List<?> raw, int displayId) {
        List<AccessibilityWindowInfo> all = new ArrayList<>(raw.size());
        List<AccessibilityWindowInfo> matched = new ArrayList<>();
        boolean anyKnownDisplay = false;
        for (Object item : raw) {
            if (!(item instanceof AccessibilityWindowInfo)) continue;
            AccessibilityWindowInfo window = (AccessibilityWindowInfo) item;
            all.add(window);
            int id = windowDisplayId(window);
            if (id >= 0) anyKnownDisplay = true;
            if (id == displayId) matched.add(window);
        }
        lastRawWindowCount = all.size();

        List<AccessibilityWindowInfo> windows;
        if (matched.isEmpty() && !all.isEmpty() && !anyKnownDisplay) {
            // getDisplayId() is unset on some ROMs; filtering would hide every window.
            windows = all;
            lastDisplayIdUnknown = true;
        } else {
            windows = matched;
        }
        // Foreground first so the visible app window leads the list.
        Collections.sort(windows, (a, b) -> {
            if (a.isActive() != b.isActive()) return a.isActive() ? -1 : 1;
            if (a.isFocused() != b.isFocused()) return a.isFocused() ? -1 : 1;
            return Integer.compare(b.getLayer(), a.getLayer());
        });
        return windows;
    }

    private int windowDisplayId(AccessibilityWindowInfo window) {
        if (windowDisplayIdMethod == null) return -1;
        try {
            Object value = windowDisplayIdMethod.invoke(window);
            return value instanceof Integer ? (Integer) value : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private AccessibilityNodeInfo rootOf(AccessibilityWindowInfo window) {
        if (windowRootMethod == null) return null;
        try {
            Object value = windowRootMethod.invoke(window);
            return value instanceof AccessibilityNodeInfo ? (AccessibilityNodeInfo) value : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private JSONObject buildTree(int displayId, List<AccessibilityWindowInfo> windows, int maxNodes) {
        List<Entry> entries = new ArrayList<>(128);
        JSONArray windowsJson = new JSONArray();
        JSONArray nodesJson = new JSONArray();
        boolean truncated = false;

        for (int windowIndex = 0; windowIndex < windows.size(); windowIndex++) {
            AccessibilityWindowInfo window = windows.get(windowIndex);
            try {
                windowsJson.put(new JSONObject()
                        .put("index", windowIndex)
                        .put("windowId", window.getId())
                        .put("type", windowTypeName(window.getType()))
                        .put("layer", window.getLayer())
                        .put("active", window.isActive())
                        .put("focused", window.isFocused()));
            } catch (Throwable ignored) {
            }

            AccessibilityNodeInfo root = rootOf(window);
            if (root == null) continue;
            List<NodeDepth> queue = new ArrayList<>(64);
            queue.add(new NodeDepth(root, 0));
            int cursor = 0;
            while (cursor < queue.size()) {
                if (entries.size() >= maxNodes) {
                    truncated = true;
                    break;
                }
                NodeDepth current = queue.get(cursor++);
                AccessibilityNodeInfo node = current.node;
                Rect bounds = new Rect();
                try {
                    node.getBoundsInScreen(bounds);
                } catch (Throwable ignored) {
                }
                // Skip invisible nodes and zero-sized layout wrappers.
                if (flag(node, Flag.VISIBLE, true) && bounds.width() > 0 && bounds.height() > 0) {
                    int id = entries.size();
                    String label = "";
                    try {
                        CharSequence text = node.getText();
                        label = text != null ? text.toString() : "";
                    } catch (Throwable ignored) {
                    }
                    entries.add(new Entry(id, node, bounds, isClickable(node), isEditable(node), label));
                    try {
                        nodesJson.put(serializeNode(id, current.depth, windowIndex, node, bounds));
                    } catch (Throwable ignored) {
                    }
                }
                if (current.depth >= MAX_DEPTH) continue;
                int childCount = 0;
                try {
                    childCount = node.getChildCount();
                } catch (Throwable ignored) {
                }
                for (int i = 0; i < childCount; i++) {
                    try {
                        AccessibilityNodeInfo child = node.getChild(i);
                        if (child != null) queue.add(new NodeDepth(child, current.depth + 1));
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (truncated) break;
        }

        snapshots.put(displayId, new Snapshot(entries));

        JSONObject tree = new JSONObject();
        try {
            tree.put("displayId", displayId);
            tree.put("source", "root");
            tree.put("windowCount", windows.size());
            tree.put("nodeCount", entries.size());
            tree.put("truncated", truncated);
            tree.put("windows", windowsJson);
            tree.put("nodes", nodesJson);
            tree.put("rawWindowCount", lastRawWindowCount);
            tree.put("connectionId", lastConnectionId);
            tree.put("connectFlags", lastConnectFlags);
            tree.put("serviceInfoFlags", lastServiceInfoFlags);
            if (!lastServiceInfoError.isEmpty()) tree.put("serviceInfoError", lastServiceInfoError);
            if (!lastWindowQuery.isEmpty()) tree.put("windowQuery", lastWindowQuery);
            if (!lastAvailableDisplays.isEmpty()) tree.put("availableDisplays", lastAvailableDisplays);
            if (lastDisplayIdUnknown) tree.put("displayIdUnknown", true);
            if (!lastWindowError.isEmpty()) tree.put("windowError", lastWindowError);
        } catch (Throwable ignored) {
        }
        return tree;
    }

    private JSONObject serializeNode(int id, int depth, int windowIndex,
                                     AccessibilityNodeInfo node, Rect bounds) throws Exception {
        JSONObject obj = new JSONObject()
                .put("id", id)
                .put("depth", depth)
                .put("window", windowIndex)
                .put("class", shortName(safeString(node.getClassName())))
                .put("bounds", new JSONArray()
                        .put(bounds.left).put(bounds.top).put(bounds.right).put(bounds.bottom))
                .put("center", new JSONArray().put(bounds.centerX()).put(bounds.centerY()));

        putIfNotEmpty(obj, "text", safeString(node.getText()));
        putIfNotEmpty(obj, "desc", safeString(node.getContentDescription()));
        putIfNotEmpty(obj, "viewId", shortViewId(safeString(node.getViewIdResourceName())));
        putIfNotEmpty(obj, "package", safeString(node.getPackageName()));

        boolean clickable = isClickable(node);
        boolean longClickable = flag(node, Flag.LONG_CLICKABLE);
        boolean editable = isEditable(node);
        boolean scrollable = flag(node, Flag.SCROLLABLE);
        boolean checkable = flag(node, Flag.CHECKABLE);
        boolean focused = flag(node, Flag.FOCUSED);
        boolean enabled = flag(node, Flag.ENABLED, true);
        int childCount = 0;
        try {
            childCount = node.getChildCount();
        } catch (Throwable ignored) {
        }

        if (clickable) obj.put("clickable", true);
        if (longClickable) obj.put("longClickable", true);
        if (editable) obj.put("editable", true);
        if (scrollable) obj.put("scrollable", true);
        if (checkable) {
            obj.put("checkable", true);
            obj.put("checked", flag(node, Flag.CHECKED));
        }
        if (focused) obj.put("focused", true);
        if (!enabled) obj.put("enabled", false);
        if (childCount > 0) obj.put("children", childCount);
        return obj;
    }

    // ---------------------------------------------------------------- node helpers

    private boolean performClick(AccessibilityNodeInfo node) {
        try {
            return node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        } catch (Throwable t) {
            Log.d(TAG, "ACTION_CLICK failed on node: " + describe(t));
            return false;
        }
    }

    private boolean commitText(AccessibilityNodeInfo node, Bundle args) {
        try {
            return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        } catch (Throwable t) {
            return false;
        }
    }

    private enum Flag {CLICKABLE, LONG_CLICKABLE, SCROLLABLE, CHECKABLE, CHECKED, FOCUSED, ENABLED, VISIBLE}

    private boolean flag(AccessibilityNodeInfo node, Flag which) {
        return flag(node, which, false);
    }

    private boolean flag(AccessibilityNodeInfo node, Flag which, boolean fallback) {
        try {
            switch (which) {
                case CLICKABLE:
                    return node.isClickable();
                case LONG_CLICKABLE:
                    return node.isLongClickable();
                case SCROLLABLE:
                    return node.isScrollable();
                case CHECKABLE:
                    return node.isCheckable();
                case CHECKED:
                    return node.isChecked();
                case FOCUSED:
                    return node.isFocused();
                case ENABLED:
                    return node.isEnabled();
                case VISIBLE:
                    return node.isVisibleToUser();
                default:
                    return fallback;
            }
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private boolean isClickable(AccessibilityNodeInfo node) {
        return flag(node, Flag.CLICKABLE);
    }

    private boolean isEditable(AccessibilityNodeInfo node) {
        try {
            return node.isEditable();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private String safeString(CharSequence value) {
        if (value == null) return "";
        try {
            return value.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private void putIfNotEmpty(JSONObject target, String key, String value) throws Exception {
        if (value == null || value.isEmpty()) return;
        target.put(key, value.length() > MAX_TEXT_CHARS ? value.substring(0, MAX_TEXT_CHARS) + "…" : value);
    }

    private String shortName(String className) {
        if (className == null || className.isEmpty()) return "";
        int dot = className.lastIndexOf('.');
        return dot >= 0 ? className.substring(dot + 1) : className;
    }

    private String shortViewId(String viewId) {
        if (viewId == null || viewId.isEmpty()) return "";
        int slash = viewId.lastIndexOf('/');
        return slash >= 0 ? viewId.substring(slash + 1) : viewId;
    }

    private String windowTypeName(int type) {
        switch (type) {
            case AccessibilityWindowInfo.TYPE_APPLICATION:
                return "application";
            case AccessibilityWindowInfo.TYPE_INPUT_METHOD:
                return "input_method";
            case AccessibilityWindowInfo.TYPE_SYSTEM:
                return "system";
            case AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY:
                return "accessibility_overlay";
            case AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER:
                return "split_divider";
            default:
                return "type_" + type;
        }
    }

    private String unavailableReason() {
        if (degraded) return degradedReason;
        if (!lastError.isEmpty()) return lastError;
        return "root UiAutomation unavailable";
    }

    private static Method optionalMethod(Class<?> owner, String name, Class<?>... params) {
        try {
            Method method = owner.getDeclaredMethod(name, params);
            method.setAccessible(true);
            return method;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String describe(Throwable t) {
        Throwable cause = t;
        if (cause instanceof InvocationTargetException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        String message = cause.getMessage();
        return message != null && !message.isEmpty()
                ? cause.getClass().getSimpleName() + ": " + message
                : cause.getClass().getSimpleName();
    }

    private static final class NodeDepth {
        final AccessibilityNodeInfo node;
        final int depth;

        NodeDepth(AccessibilityNodeInfo node, int depth) {
            this.node = node;
            this.depth = depth;
        }
    }

    private static final class Entry {
        final int id;
        final AccessibilityNodeInfo node;
        final Rect bounds;
        final boolean clickable;
        final boolean editable;
        final String label;

        Entry(int id, AccessibilityNodeInfo node, Rect bounds,
              boolean clickable, boolean editable, String label) {
            this.id = id;
            this.node = node;
            this.bounds = bounds;
            this.clickable = clickable;
            this.editable = editable;
            this.label = label;
        }
    }

    private static final class Snapshot {
        final List<Entry> entries;
        final long takenAtMs = System.currentTimeMillis();

        Snapshot(List<Entry> entries) {
            this.entries = entries;
        }

        Entry find(int id) {
            if (id < 0 || id >= entries.size()) return null;
            for (Entry entry : entries) {
                if (entry.id == id) return entry;
            }
            return null;
        }
    }
}
