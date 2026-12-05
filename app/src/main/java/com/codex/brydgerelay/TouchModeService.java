package com.codex.brydgerelay;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.KeyguardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import rikka.shizuku.Shizuku;

public final class TouchModeService extends AccessibilityService {
    static final String SELECTED_APPS = "selected_apps";
    static final String RELAY_DEVICE = "Brydge Precision Trackpad Relay";
    // Android's MotionEvent classification for three- and four-finger swipes.
    private static final int MULTI_FINGER_SWIPE = 4;
    static final float CAPTION_EDGE_PIXELS = 96;
    private static TouchModeService instance;
    private static IBinder sharedRelay;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService touchEvents = Executors.newSingleThreadExecutor();
    private final ArrayList<MotionEvent> gesture = new ArrayList<>();
    private SharedPreferences preferences;
    private String windowPackage, selectedPackage, dragPackage;
    private float lastX, lastY;
    private boolean listening;
    private boolean hoveringNearCaption;
    private int focusSequence;
    private IBinder watchedRelay;
    private final IBinder.DeathRecipient relayDeath = () -> main.post(() -> setRelay(null));
    private final SharedPreferences.OnSharedPreferenceChangeListener selectionListener = (prefs, key) -> {
        updateTarget();
        queueFocusCheck();
    };
    private final Runnable checkFocus = this::refreshFocus;
    private final Shizuku.OnBinderReceivedListener askRelay = this::findRunningRelay;
    private final Shizuku.OnBinderDeadListener lostRelay = () -> setRelay(null);
    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            if (instance == TouchModeService.this) setRelay(binder);
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            if (instance == TouchModeService.this) setRelay(null);
        }
    };

    static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("touch_mode", MODE_PRIVATE);
    }

    static boolean isEnabled(Context context) {
        ComponentName ownService = new ComponentName(context, TouchModeService.class);
        AccessibilityManager manager = context.getSystemService(AccessibilityManager.class);
        return manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .stream().anyMatch(info -> ownService.equals(
                        new ComponentName(info.getResolveInfo().serviceInfo.packageName, info.getResolveInfo().serviceInfo.name)));
    }

    static void setRelay(IBinder relay) {
        sharedRelay = relay;
        if (instance != null) {
            instance.updateTarget();
            instance.queueFocusCheck();
        }
    }

    @Override protected void onServiceConnected() {
        instance = this;
        preferences = preferences(this);
        preferences.registerOnSharedPreferenceChangeListener(selectionListener);
        Shizuku.addBinderDeadListener(lostRelay);
        Shizuku.addBinderReceivedListenerSticky(askRelay);
        updateTarget();
        queueFocusCheck();
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        if (sharedRelay == null && event.getPackageName() != null
                && preferences.getStringSet(SELECTED_APPS, Set.of()).contains(event.getPackageName().toString())) findRunningRelay();
        queueFocusCheck();
    }

    private void queueFocusCheck() {
        main.removeCallbacks(checkFocus);
        focusSequence++;
        if (watchedRelay != null && !preferences.getStringSet(SELECTED_APPS, Set.of()).isEmpty()) {
            main.postDelayed(checkFocus, 60);
        }
    }

    private void refreshFocus() {
        IBinder binder = watchedRelay;
        if (binder == null || touchEvents.isShutdown()) return;
        int sequence = focusSequence;
        touchEvents.execute(() -> {
            String focused = null;
            Parcel data = Parcel.obtain(), reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(RelayService.INTERFACE);
                if (binder.transact(RelayService.FOREGROUND_APP, data, reply, 0)) {
                    reply.readException();
                    focused = reply.readString();
                }
            } catch (RemoteException | RuntimeException error) {
                android.util.Log.w("BrydgeTouchMode", "Could not check the focused app", error);
            } finally {
                data.recycle();
                reply.recycle();
            }
            String result = focused;
            main.post(() -> {
                if (instance != this || sequence != focusSequence || watchedRelay != binder) return;
                windowPackage = getSystemService(KeyguardManager.class).isKeyguardLocked() ? null : result;
                updateTarget();
            });
        });
    }

    private void findRunningRelay() {
        if (sharedRelay != null || !Shizuku.pingBinder()) return;
        try {
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                Shizuku.peekUserService(MainActivity.serviceArgs(this), connection);
            }
        } catch (RuntimeException e) {
            android.util.Log.w("BrydgeTouchMode", "Could not connect to the running relay", e);
        }
    }

    private void updateTarget() {
        if (watchedRelay != sharedRelay) {
            finishDrag(watchedRelay);
            if (watchedRelay != null) watchedRelay.unlinkToDeath(relayDeath, 0);
            watchedRelay = sharedRelay;
            if (watchedRelay != null) {
                try { watchedRelay.linkToDeath(relayDeath, 0); }
                catch (RemoteException disconnected) { watchedRelay = null; sharedRelay = null; }
            }
        }
        String chosen = windowPackage != null && watchedRelay != null
                && preferences.getStringSet(SELECTED_APPS, Set.of()).contains(windowPackage) ? windowPackage : null;
        if (!Objects.equals(chosen, selectedPackage)) {
            clearGesture();
            hoveringNearCaption = false;
        }
        selectedPackage = chosen;
        boolean shouldListen = selectedPackage != null || dragPackage != null;
        if (shouldListen != listening) {
            AccessibilityServiceInfo info = getServiceInfo();
            info.setMotionEventSources(shouldListen ? InputDevice.SOURCE_MOUSE : 0);
            setServiceInfo(info);
            listening = shouldListen;
            android.util.Log.i("BrydgeTouchMode", shouldListen ? "Touch mode active" : "Touch mode inactive");
        }
    }

    @Override public void onMotionEvent(MotionEvent event) {
        if ((selectedPackage == null && dragPackage == null) || watchedRelay == null
                || !event.isFromSource(InputDevice.SOURCE_MOUSE)) return;
        InputDevice device = event.getDevice();
        if (device == null || !RELAY_DEVICE.equals(device.getName())) return;
        int action = event.getActionMasked();
        if (isHover(action)) {
            if (selectedPackage == null) return;
            boolean nearCaption = action != MotionEvent.ACTION_HOVER_EXIT
                    && event.getRawY() <= CAPTION_EDGE_PIXELS;
            if (nearCaption || hoveringNearCaption) {
                forwardGesture(watchedRelay, selectedPackage, List.of(MotionEvent.obtainNoHistory(event)));
            }
            hoveringNearCaption = nearCaption;
            return;
        }
        if (selectedPackage != null && action == MotionEvent.ACTION_SCROLL) {
            forwardGesture(watchedRelay, selectedPackage, List.of(MotionEvent.obtainNoHistory(event)));
            return;
        }
        if (collectGesture(event)) return;
        if (action == MotionEvent.ACTION_DOWN) {
            if (selectedPackage == null) return;
            finishDrag(watchedRelay);
            dragPackage = selectedPackage;
        } else if (dragPackage == null || (action != MotionEvent.ACTION_MOVE
                && action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_CANCEL
                && action != MotionEvent.ACTION_BUTTON_PRESS && action != MotionEvent.ACTION_BUTTON_RELEASE)) {
            return;
        }
        float x = event.getRawX(), y = event.getRawY();
        if (action != MotionEvent.ACTION_MOVE || x != lastX || y != lastY) {
            send(watchedRelay, dragPackage, action, x, y, MotionEvent.obtainNoHistory(event));
        }
        lastX = x;
        lastY = y;
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            dragPackage = null;
            updateTarget();
            queueFocusCheck();
        }
    }

    static boolean isHover(int action) {
        return action == MotionEvent.ACTION_HOVER_ENTER || action == MotionEvent.ACTION_HOVER_MOVE
                || action == MotionEvent.ACTION_HOVER_EXIT;
    }

    private static boolean isTrackpadGesture(MotionEvent event) {
        int classification = event.getClassification();
        return classification == MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE
                || classification == MULTI_FINGER_SWIPE || classification == MotionEvent.CLASSIFICATION_PINCH;
    }

    private boolean collectGesture(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            clearGesture();
            if (selectedPackage != null && isTrackpadGesture(event)) gesture.add(MotionEvent.obtainNoHistory(event));
            return isTrackpadGesture(event);
        }
        if (gesture.isEmpty()) return isTrackpadGesture(event);
        if (gesture.get(0).getDownTime() != event.getDownTime() || action == MotionEvent.ACTION_CANCEL
                || gesture.size() == 160) {
            clearGesture();
            return isTrackpadGesture(event);
        }
        if (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_POINTER_DOWN
                || action == MotionEvent.ACTION_POINTER_UP || action == MotionEvent.ACTION_UP) {
            gesture.add(MotionEvent.obtainNoHistory(event));
        }
        if (action == MotionEvent.ACTION_UP) {
            // Replay only a finished gesture, so focus loss cannot leave injected pointers down.
            List<MotionEvent> completed = new ArrayList<>(gesture);
            gesture.clear();
            forwardGesture(watchedRelay, selectedPackage, completed);
        }
        return true;
    }

    private void clearGesture() {
        for (MotionEvent event : gesture) event.recycle();
        gesture.clear();
    }

    private void forwardGesture(IBinder binder, String target, List<MotionEvent> events) {
        touchEvents.execute(() -> {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(RelayService.INTERFACE);
                data.writeString(target);
                data.writeTypedList(events);
                if (binder.transact(RelayService.FORWARD_GESTURE, data, reply, 0)) reply.readException();
            } catch (RemoteException | RuntimeException error) {
                android.util.Log.w("BrydgeTouchMode", "Could not pass through a trackpad gesture", error);
            } finally {
                data.recycle();
                reply.recycle();
                for (MotionEvent event : events) event.recycle();
            }
        });
    }

    private void finishDrag(IBinder binder) {
        if (dragPackage != null && binder != null) {
            send(binder, dragPackage, MotionEvent.ACTION_CANCEL, lastX, lastY, null);
        }
        dragPackage = null;
    }

    private void send(IBinder binder, String target, int action, float x, float y, MotionEvent source) {
        touchEvents.execute(() -> {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(RelayService.INTERFACE);
                data.writeString(target);
                data.writeInt(action);
                data.writeFloat(x);
                data.writeFloat(y);
                data.writeTypedObject(source, 0);
                if (binder.transact(RelayService.ROUTE_TOUCH, data, reply, 0)) {
                    reply.readException();
                    boolean sent = reply.readInt() != 0;
                    if (action == MotionEvent.ACTION_DOWN) {
                        android.util.Log.i("BrydgeTouchMode", sent ? "Touch press delivered" : "Touch press rejected");
                    }
                }
            } catch (RemoteException | RuntimeException error) {
                android.util.Log.w("BrydgeTouchMode", "Could not reach the relay", error);
            } finally {
                data.recycle();
                reply.recycle();
                if (source != null) source.recycle();
            }
        });
    }

    @Override public void onInterrupt() {
        clearGesture();
        finishDrag(watchedRelay);
    }

    @Override public boolean onUnbind(Intent intent) {
        main.removeCallbacksAndMessages(null);
        clearGesture();
        finishDrag(watchedRelay);
        if (watchedRelay != null) watchedRelay.unlinkToDeath(relayDeath, 0);
        if (preferences != null) preferences.unregisterOnSharedPreferenceChangeListener(selectionListener);
        Shizuku.removeBinderReceivedListener(askRelay);
        Shizuku.removeBinderDeadListener(lostRelay);
        if (instance == this) instance = null;
        return super.onUnbind(intent);
    }

    @Override public void onDestroy() {
        touchEvents.shutdown();
        super.onDestroy();
    }
}
