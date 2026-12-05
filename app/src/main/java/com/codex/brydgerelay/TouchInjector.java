package com.codex.brydgerelay;

import android.content.ComponentName;
import android.content.Context;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.List;

final class TouchInjector {
    private static final int FLAG_CANCELED = 0x20;
    private final Context context;
    private final Object tasks, inputs;
    private final Method focusedTask, inject, injectMouse, setDisplay, getDisplay;
    private final Field topActivity, displayId;
    private String targetPackage;
    private int targetUid, targetDisplay;
    private long downTime;
    private float lastX, lastY;
    private MotionEvent lastMouse;
    private MotionEvent lastHover;
    private String hoverPackage;

    TouchInjector(Context context) throws ReflectiveOperationException {
        this.context = context;
        Class<?> taskManager = Class.forName("android.app.ActivityTaskManager");
        tasks = taskManager.getMethod("getService").invoke(null);
        focusedTask = Class.forName("android.app.IActivityTaskManager").getMethod("getFocusedRootTaskInfo");
        Class<?> taskInfo = Class.forName("android.app.TaskInfo");
        topActivity = taskInfo.getField("topActivity");
        displayId = taskInfo.getField("displayId");
        Class<?> inputManager = Class.forName("android.hardware.input.InputManagerGlobal");
        inputs = inputManager.getMethod("getInstance").invoke(null);
        inject = inputManager.getMethod("injectInputEvent", InputEvent.class, int.class, int.class);
        injectMouse = inputManager.getMethod("injectInputEvent", InputEvent.class, int.class);
        setDisplay = MotionEvent.class.getMethod("setDisplayId", int.class);
        getDisplay = MotionEvent.class.getMethod("getDisplayId");
    }

    synchronized String foregroundPackage() throws ReflectiveOperationException {
        Object focused = focusedTask.invoke(tasks);
        ComponentName activity = focused == null ? null : (ComponentName) topActivity.get(focused);
        String foreground = activity == null ? null : activity.getPackageName();
        if (lastHover != null && (!hoverPackage.equals(foreground)
                || (int) getDisplay.invoke(lastHover) != displayId.getInt(focused))) {
            finishHover();
        }
        return foreground;
    }

    synchronized boolean route(String packageName, int action, float x, float y, MotionEvent source) throws Exception {
        if (packageName == null || !Float.isFinite(x) || !Float.isFinite(y) || x < 0 || y < 0) return false;
        int inputDisplay = source == null ? -1 : (int) getDisplay.invoke(source);
        if (source != null && !isBrydgeMouse(source)) return false;
        if (action == MotionEvent.ACTION_DOWN) {
            finishHover();
            cancel();
            if (source == null) return false;
            Object focused = focusedTask.invoke(tasks);
            ComponentName activity = focused == null ? null : (ComponentName) topActivity.get(focused);
            if (activity == null || !packageName.equals(activity.getPackageName())
                    || inputDisplay != displayId.getInt(focused)
                    || (source.getButtonState() & MotionEvent.BUTTON_PRIMARY) == 0) {
                return startMouseFallback(source);
            }
            targetUid = context.getPackageManager().getApplicationInfo(packageName, 0).uid;
            targetDisplay = inputDisplay;
            downTime = SystemClock.uptimeMillis();
            lastX = x;
            lastY = y;
            if (!send(MotionEvent.ACTION_DOWN, x, y)) return startMouseFallback(source);
            targetPackage = packageName;
            return true;
        }
        if (lastMouse != null) {
            if (source == null || inputDisplay != (int) getDisplay.invoke(lastMouse)) {
                cancel();
            } else {
                boolean delivered = (boolean) injectMouse.invoke(inputs, source, 0);
                lastMouse.recycle();
                lastMouse = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL
                        ? null : MotionEvent.obtainNoHistory(source);
                return delivered;
            }
            return false;
        }
        if (!packageName.equals(targetPackage)) return false;
        if (action == MotionEvent.ACTION_CANCEL) {
            cancel();
            return true;
        }
        if (inputDisplay != targetDisplay) {
            cancel();
            return false;
        }
        if (action != MotionEvent.ACTION_MOVE && action != MotionEvent.ACTION_UP) return false;
        lastX = x;
        lastY = y;
        try {
            return send(action, x, y);
        } finally {
            if (action == MotionEvent.ACTION_UP) targetPackage = null;
        }
    }

    synchronized void cancel() throws Exception {
        if (lastMouse != null) {
            try {
                MotionEvent.PointerProperties pointer = new MotionEvent.PointerProperties();
                MotionEvent.PointerCoords position = new MotionEvent.PointerCoords();
                lastMouse.getPointerProperties(0, pointer);
                lastMouse.getPointerCoords(0, position);
                MotionEvent canceled = MotionEvent.obtain(lastMouse.getDownTime(), SystemClock.uptimeMillis(),
                        MotionEvent.ACTION_CANCEL, 1, new MotionEvent.PointerProperties[]{pointer},
                        new MotionEvent.PointerCoords[]{position}, 0, 0, 1f, 1f,
                        lastMouse.getDeviceId(), 0, InputDevice.SOURCE_MOUSE, FLAG_CANCELED);
                try {
                    setDisplay.invoke(canceled, getDisplay.invoke(lastMouse));
                    injectMouse.invoke(inputs, canceled, 0);
                } finally {
                    canceled.recycle();
                }
            } finally {
                lastMouse.recycle();
                lastMouse = null;
            }
        }
        if (targetPackage == null) return;
        try {
            send(MotionEvent.ACTION_CANCEL, lastX, lastY);
        } finally {
            targetPackage = null;
        }
    }

    private boolean startMouseFallback(MotionEvent source) throws Exception {
        boolean delivered = (boolean) injectMouse.invoke(inputs, source, 0);
        if (delivered) lastMouse = MotionEvent.obtainNoHistory(source);
        return delivered;
    }

    private static boolean isBrydgeMouse(MotionEvent event) {
        InputDevice device = event.getDevice();
        return event.isFromSource(InputDevice.SOURCE_MOUSE) && device != null
                && TouchModeService.RELAY_DEVICE.equals(device.getName());
    }

    synchronized void forwardGesture(String packageName, List<MotionEvent> events) throws Exception {
        if (packageName == null || events.isEmpty() || lastMouse != null || targetPackage != null) return;
        MotionEvent begin = events.get(0);
        MotionEvent end = events.get(events.size() - 1);
        int action = begin.getActionMasked();
        boolean hover = events.size() == 1 && TouchModeService.isHover(action);
        if (events.size() == 1 ? !hover && action != MotionEvent.ACTION_SCROLL
                : begin.getActionMasked() != MotionEvent.ACTION_DOWN || end.getActionMasked() != MotionEvent.ACTION_UP
                || !completePointerStream(events)) return;
        Object focused = focusedTask.invoke(tasks);
        ComponentName activity = focused == null ? null : (ComponentName) topActivity.get(focused);
        if (activity == null || !packageName.equals(activity.getPackageName())) return;
        int display = displayId.getInt(focused);
        for (MotionEvent event : events) {
            if (!isBrydgeMouse(event) || (int) getDisplay.invoke(event) != display) return;
        }
        if (hover) {
            if (display != 0) forwardHover(packageName, begin);
            return;
        }
        finishHover();
        for (MotionEvent event : events) injectMouse.invoke(inputs, event, 0);
    }

    private void forwardHover(String packageName, MotionEvent event) throws ReflectiveOperationException {
        if (event.getActionMasked() == MotionEvent.ACTION_HOVER_EXIT) {
            finishHover();
            return;
        }
        if (lastHover == null) {
            event.setAction(MotionEvent.ACTION_HOVER_ENTER);
            if (!(boolean) injectMouse.invoke(inputs, event, 0)) return;
        } else {
            lastHover.recycle();
        }
        lastHover = MotionEvent.obtainNoHistory(event);
        hoverPackage = packageName;
        event.setAction(MotionEvent.ACTION_HOVER_MOVE);
        injectMouse.invoke(inputs, event, 0);
        if (event.getRawY() > TouchModeService.CAPTION_EDGE_PIXELS) finishHover();
    }

    private void finishHover() throws ReflectiveOperationException {
        if (lastHover == null) return;
        try {
            lastHover.setAction(MotionEvent.ACTION_HOVER_EXIT);
            injectMouse.invoke(inputs, lastHover, 0);
        } finally {
            lastHover.recycle();
            lastHover = null;
            hoverPackage = null;
        }
    }

    private static boolean completePointerStream(List<MotionEvent> events) {
        HashSet<Integer> down = new HashSet<>();
        for (MotionEvent event : events) {
            int action = event.getActionMasked();
            int changingId = event.getPointerId(event.getActionIndex());
            if ((action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN)
                    && !down.add(changingId)) return false;
            if (down.size() != event.getPointerCount()) return false;
            for (int i = 0; i < event.getPointerCount(); i++) {
                if (!down.contains(event.getPointerId(i))) return false;
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP) down.remove(changingId);
        }
        return down.isEmpty();
    }

    private boolean send(int action, float x, float y) throws Exception {
        MotionEvent.PointerProperties finger = new MotionEvent.PointerProperties();
        finger.id = 0;
        finger.toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords location = new MotionEvent.PointerCoords();
        location.x = x;
        location.y = y;
        location.pressure = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL ? 0f : 1f;
        location.size = 1f;
        MotionEvent event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, 1,
                new MotionEvent.PointerProperties[]{finger}, new MotionEvent.PointerCoords[]{location},
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN,
                action == MotionEvent.ACTION_CANCEL ? FLAG_CANCELED : 0);
        try {
            setDisplay.invoke(event, targetDisplay);
            // Await the DOWN so a mismatched window never starts a drag.
            return (boolean) inject.invoke(inputs, event, action == MotionEvent.ACTION_DOWN ? 1 : 0, targetUid);
        } catch (InvocationTargetException failure) {
            if (failure.getCause() instanceof IllegalArgumentException) return false;
            throw failure;
        } finally {
            event.recycle();
        }
    }
}
