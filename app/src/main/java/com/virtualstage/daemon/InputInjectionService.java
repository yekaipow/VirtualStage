package com.virtualstage.daemon;

import android.annotation.SuppressLint;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import com.virtualstage.model.StageConstants;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * In-memory InputEvent injection service for managed VirtualStage virtual displays.
 * Reflection patterns follow scrcpy's InputManager wrapper for Android 11-17 compatibility.
 */
@SuppressLint({"PrivateApi", "BlockedPrivateApi"})
final class InputInjectionService {

    private static final String TAG = StageConstants.DAEMON_TAG;
    private static final int INJECT_INPUT_EVENT_MODE_ASYNC = 0;

    private final VirtualDisplayPool pool;
    private final AtomicBoolean running;

    private final Object inputManager;
    private final Method injectInputEventMethod;
    private final boolean injectHasTargetUid;
    private final Method setDisplayIdMethod;
    private final String backendName;

    InputInjectionService(VirtualDisplayPool pool, AtomicBoolean running) {
        this.pool = pool;
        this.running = running;

        Method setDisp = null;
        try {
            setDisp = InputEvent.class.getMethod("setDisplayId", int.class);
        } catch (Throwable ignored) {
            try {
                setDisp = InputEvent.class.getDeclaredMethod("setDisplayId", int.class);
                setDisp.setAccessible(true);
            } catch (Throwable t) {
                Log.w(TAG, "InputEvent.setDisplayId unavailable: " + t.getMessage());
            }
        }
        this.setDisplayIdMethod = setDisp;

        Object mgr = null;
        Method inject = null;
        boolean hasTargetUid = false;
        String backend = "none";

        // 1. Android 14+ (API 34-37): InputManagerGlobal
        try {
            Class<?> imgClass = Class.forName("android.hardware.input.InputManagerGlobal");
            Method getInstance = imgClass.getDeclaredMethod("getInstance");
            getInstance.setAccessible(true);
            mgr = getInstance.invoke(null);
            if (mgr != null) {
                try {
                    inject = imgClass.getDeclaredMethod("injectInputEvent", InputEvent.class, int.class);
                    inject.setAccessible(true);
                    backend = "InputManagerGlobal";
                } catch (NoSuchMethodException e) {
                    inject = imgClass.getDeclaredMethod("injectInputEvent", InputEvent.class, int.class, int.class);
                    inject.setAccessible(true);
                    hasTargetUid = true;
                    backend = "InputManagerGlobal(uid)";
                }
            }
        } catch (Throwable ignored) {
            mgr = null;
            inject = null;
        }

        // 2. Android 11-13 (API 30-33): InputManager.getInstance()
        if (mgr == null || inject == null) {
            try {
                Class<?> imClass = Class.forName("android.hardware.input.InputManager");
                Method getInstance = imClass.getDeclaredMethod("getInstance");
                getInstance.setAccessible(true);
                mgr = getInstance.invoke(null);
                if (mgr != null) {
                    inject = imClass.getDeclaredMethod("injectInputEvent", InputEvent.class, int.class);
                    inject.setAccessible(true);
                    hasTargetUid = false;
                    backend = "InputManager";
                }
            } catch (Throwable ignored) {
                mgr = null;
                inject = null;
            }
        }

        // 3. Fallback: ServiceManager("input") -> IInputManager$Stub.asInterface
        if (mgr == null || inject == null) {
            try {
                Class<?> smClass = Class.forName("android.os.ServiceManager");
                IBinder binder = (IBinder) smClass.getMethod("getService", String.class).invoke(null, "input");
                if (binder != null) {
                    Class<?> stubClass = Class.forName("android.hardware.input.IInputManager$Stub");
                    mgr = stubClass.getMethod("asInterface", IBinder.class).invoke(null, binder);
                    if (mgr != null) {
                        inject = mgr.getClass().getMethod("injectInputEvent", InputEvent.class, int.class);
                        hasTargetUid = false;
                        backend = "IInputManager";
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "IInputManager fallback failed: " + t.getMessage());
            }
        }

        this.inputManager = mgr;
        this.injectInputEventMethod = inject;
        this.injectHasTargetUid = hasTargetUid;
        this.backendName = backend;
        Log.i(TAG, "InputInjectionService backend=" + backendName + " setDisplayId=" + (setDisplayIdMethod != null));
    }

    boolean isReady() {
        return inputManager != null && injectInputEventMethod != null && setDisplayIdMethod != null;
    }

    String getBackendName() {
        return backendName;
    }

    boolean injectTap(int displayId, float x, float y) {
        VirtualDisplayPool.StageSlot slot = activeSlot(displayId);
        if (slot == null || !isReady()) return false;
        PointerTracker tracker = new PointerTracker();
        long downAt = SystemClock.uptimeMillis();
        PointerTracker.TouchFrame down = tracker.apply('D', 0, x, y, downAt);
        if (down == null || !injectTouchFrame(slot, down)) return false;
        try {
            Thread.sleep(15L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        long upAt = SystemClock.uptimeMillis();
        if (upAt <= downAt) upAt = downAt + 15L;
        PointerTracker.TouchFrame up = tracker.apply('U', 0, x, y, upAt);
        return up != null && injectTouchFrame(slot, up);
    }

    boolean injectKey(int displayId, int keyCode) {
        VirtualDisplayPool.StageSlot slot = activeSlot(displayId);
        if (slot == null || !isReady() || keyCode <= 0) return false;
        long now = SystemClock.uptimeMillis();
        KeyEvent down = new KeyEvent(
                now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
        );
        KeyEvent up = new KeyEvent(
                now, now, KeyEvent.ACTION_UP, keyCode, 0, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
        );
        return injectEventOnDisplay(down, displayId) && injectEventOnDisplay(up, displayId);
    }

    boolean injectSwipe(int displayId, float x1, float y1, float x2, float y2, long durationMs) {
        VirtualDisplayPool.StageSlot slot = activeSlot(displayId);
        if (slot == null || !isReady()) return false;

        long duration = Math.max(30L, Math.min(5000L, durationMs));
        int steps = (int) Math.max(2L, Math.min(120L, duration / 12L));
        long stepDelay = Math.max(6L, duration / steps);

        PointerTracker tracker = new PointerTracker();
        long downAt = SystemClock.uptimeMillis();
        PointerTracker.TouchFrame down = tracker.apply('D', 0, x1, y1, downAt);
        if (down == null || !injectTouchFrame(slot, down)) return false;

        boolean ok = true;
        for (int i = 1; i <= steps; i++) {
            if (!running.get()) break;
            float progress = i / (float) steps;
            float x = x1 + (x2 - x1) * progress;
            float y = y1 + (y2 - y1) * progress;
            sleepQuietly(stepDelay);
            long at = SystemClock.uptimeMillis();
            PointerTracker.TouchFrame move = tracker.apply('M', 0, x, y, at);
            if (move != null && !injectTouchFrame(slot, move)) {
                ok = false;
                break;
            }
        }

        long upAt = SystemClock.uptimeMillis();
        PointerTracker.TouchFrame up = tracker.apply('U', 0, x2, y2, upAt);
        boolean lifted = up != null && injectTouchFrame(slot, up);
        return ok && lifted;
    }

    /**
     * Types text into the target display by synthesizing key events through
     * {@link KeyCharacterMap}. Returns the number of code points dispatched.
     * Non-ASCII characters that the virtual keyboard cannot produce are skipped;
     * callers should prefer an accessibility ACTION_SET_TEXT path for full Unicode.
     */
    int injectText(int displayId, String text) {
        VirtualDisplayPool.StageSlot slot = activeSlot(displayId);
        if (slot == null || !isReady() || text == null || text.isEmpty()) return 0;

        KeyCharacterMap map;
        try {
            map = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);
        } catch (Throwable t) {
            Log.w(TAG, "KeyCharacterMap unavailable: " + t.getMessage());
            return 0;
        }

        int dispatched = 0;
        int index = 0;
        while (index < text.length()) {
            int codePoint = text.codePointAt(index);
            index += Character.charCount(codePoint);
            char[] chars = Character.toChars(codePoint);
            KeyEvent[] events;
            try {
                events = map.getEvents(chars);
            } catch (Throwable t) {
                events = null;
            }
            if (events == null || events.length == 0) continue;
            boolean frameOk = true;
            for (KeyEvent event : events) {
                if (event == null) continue;
                if (!injectEventOnDisplay(event, displayId)) {
                    frameOk = false;
                    break;
                }
            }
            if (!frameOk) break;
            dispatched++;
            sleepQuietly(8L);
        }
        return dispatched;
    }

    private static void sleepQuietly(long ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    void handleInputStream(String cmdLine, InputStream rawIn) throws IOException {
        int displayId = DaemonCommandParser.parseInputStreamDisplayId(cmdLine);
        VirtualDisplayPool.StageSlot initialSlot = activeSlot(displayId);
        if (initialSlot == null || !isReady()) {
            Log.w(TAG, "INPUT_STREAM rejected for D#" + displayId + " (ready=" + isReady() + ")");
            return;
        }
        PointerTracker tracker = new PointerTracker();
        try {
            while (running.get()) {
                String line = DaemonCommandParser.readAsciiLine(rawIn, 256);
                if (line == null) break;
                DaemonCommandParser.InputStreamEvent ev = DaemonCommandParser.parseInputStreamLine(line);
                if (ev == null) continue;

                VirtualDisplayPool.StageSlot slot = activeSlot(displayId);
                if (slot == null) break;

                long now = SystemClock.uptimeMillis();
                switch (ev.type) {
                    case TOUCH: {
                        PointerTracker.TouchFrame frame = tracker.apply(ev.actionChar, ev.pointerId, ev.x, ev.y, now);
                        if (frame != null) {
                            injectTouchFrame(slot, frame);
                        }
                        break;
                    }
                    case KEY:
                        injectKey(displayId, ev.keyCode);
                        break;
                    case RESET: {
                        PointerTracker.TouchFrame cancel = tracker.cancelAll(now);
                        if (cancel != null) {
                            injectTouchFrame(slot, cancel);
                        }
                        break;
                    }
                }
            }
        } finally {
            VirtualDisplayPool.StageSlot slot = pool.findSlotByDisplayId(displayId);
            PointerTracker.TouchFrame cancel = tracker.cancelAll(SystemClock.uptimeMillis());
            if (cancel != null && slot != null && !slot.frameHolder.released) {
                injectTouchFrame(slot, cancel);
            }
        }
    }

    private VirtualDisplayPool.StageSlot activeSlot(int displayId) {
        if (displayId <= 0) return null;
        VirtualDisplayPool.StageSlot slot = pool.findSlotByDisplayId(displayId);
        if (slot == null || slot.frameHolder.released) return null;
        return slot;
    }

    private boolean injectTouchFrame(VirtualDisplayPool.StageSlot slot, PointerTracker.TouchFrame frame) {
        if (!isReady()) return false;
        int[] bounds = resolveDisplayBounds(slot);
        float maxX = Math.max(0f, bounds[0] - 1f);
        float maxY = Math.max(0f, bounds[1] - 1f);

        int count = frame.pointerCount;
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[count];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[count];
        float pressure = frame.isUpOrCancel ? 0f : 1f;

        for (int i = 0; i < count; i++) {
            MotionEvent.PointerProperties p = new MotionEvent.PointerProperties();
            p.id = frame.pointerIds[i];
            p.toolType = MotionEvent.TOOL_TYPE_FINGER;
            props[i] = p;

            MotionEvent.PointerCoords c = new MotionEvent.PointerCoords();
            c.x = clamp(frame.xs[i], 0f, maxX);
            c.y = clamp(frame.ys[i], 0f, maxY);
            c.pressure = pressure;
            c.size = 1f;
            coords[i] = c;
        }

        MotionEvent event = MotionEvent.obtain(
                frame.downTimeMs,
                frame.eventTimeMs,
                frame.androidAction,
                count,
                props,
                coords,
                0,
                0,
                1f,
                1f,
                0,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0
        );
        if (event == null) return false;
        try {
            return injectEventOnDisplay(event, slot.displayId);
        } finally {
            event.recycle();
        }
    }

    private boolean injectEventOnDisplay(InputEvent event, int displayId) {
        try {
            setDisplayIdMethod.invoke(event, displayId);
            Object res = injectHasTargetUid
                    ? injectInputEventMethod.invoke(inputManager, event, INJECT_INPUT_EVENT_MODE_ASYNC, -1)
                    : injectInputEventMethod.invoke(inputManager, event, INJECT_INPUT_EVENT_MODE_ASYNC);
            return !(res instanceof Boolean) || (Boolean) res;
        } catch (Throwable t) {
            Log.w(TAG, "injectEventOnDisplay D#" + displayId + " failed: " + t.getMessage());
            return false;
        }
    }

    private int[] resolveDisplayBounds(VirtualDisplayPool.StageSlot slot) {
        VirtualDisplayPool.DisplayGeometry geo = pool.queryDisplayGeometry(slot);
        return new int[] { geo.logicalWidth, geo.logicalHeight };
    }

    private static float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }
}
