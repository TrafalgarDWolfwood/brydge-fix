package com.codex.brydgerelay;

import android.content.Context;
import android.os.Binder;
import android.os.Parcel;
import android.os.RemoteException;
import android.view.MotionEvent;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

public final class RelayService extends Binder {
    static final String INTERFACE = "com.codex.brydgerelay.RelayService";
    static final int READ_STATUS = FIRST_CALL_TRANSACTION;
    static final int TAP_DRAGGING = FIRST_CALL_TRANSACTION + 1;
    static final int ROUTE_TOUCH = FIRST_CALL_TRANSACTION + 2;
    static final int FOREGROUND_APP = FIRST_CALL_TRANSACTION + 3;
    static final int FORWARD_GESTURE = FIRST_CALL_TRANSACTION + 4;
    static final int DESTROY = 16777115;
    private static final String TAP_DRAGGING_KEY = "touchpad_tap_dragging";
    private final int appUid;
    private final Context context;
    private final Thread worker;
    private volatile String status = "Starting trackpad relay";
    private volatile boolean stopping;
    private TouchInjector touchInjector;

    public RelayService(Context context) {
        this.context = context;
        appUid = context.getApplicationInfo().uid;
        worker = new Thread(() -> {
            BrydgeProbe.statusListener = message -> status = message;
            try {
                BrydgeProbe.relay(BrydgeProbe.attributedShell(context), "native");
            } catch (Exception e) {
                status = "Could not start the relay. " + e.getMessage();
            }
        }, "brydge-bluetooth");
        worker.start();
    }

    @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (code == READ_STATUS) {
            if (getCallingUid() != appUid) throw new SecurityException("Unknown app");
            data.enforceInterface(INTERFACE);
            reply.writeNoException();
            reply.writeString(status);
            return true;
        }
        if (code == TAP_DRAGGING) {
            if (getCallingUid() != appUid) throw new SecurityException("Unknown app");
            data.enforceInterface(INTERFACE);
            int requested = data.readInt();
            boolean enabled;
            try {
                enabled = updateTapDragging(requested);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Tap dragging request interrupted", interrupted);
            } catch (IOException error) {
                throw new IllegalStateException("Could not access Android's tap dragging setting", error);
            }
            reply.writeNoException();
            reply.writeInt(enabled ? 1 : 0);
            return true;
        }
        if (code == ROUTE_TOUCH) {
            if (getCallingUid() != appUid) throw new SecurityException("Unknown app");
            data.enforceInterface(INTERFACE);
            String target = data.readString();
            int action = data.readInt();
            float x = data.readFloat();
            float y = data.readFloat();
            MotionEvent source = data.readTypedObject(MotionEvent.CREATOR);
            boolean sent = false;
            long identity = Binder.clearCallingIdentity();
            try {
                sent = routeTouch(target, action, x, y, source);
            } catch (Exception error) {
                android.util.Log.w("BrydgeRelay", "Could not forward a touch event", error);
            } finally {
                Binder.restoreCallingIdentity(identity);
                if (source != null) source.recycle();
            }
            reply.writeNoException();
            reply.writeInt(sent ? 1 : 0);
            return true;
        }
        if (code == FOREGROUND_APP) {
            if (getCallingUid() != appUid) throw new SecurityException("Unknown app");
            data.enforceInterface(INTERFACE);
            String foreground = null;
            long identity = Binder.clearCallingIdentity();
            try {
                foreground = touchInjector().foregroundPackage();
            } catch (ReflectiveOperationException error) {
                android.util.Log.w("BrydgeRelay", "Could not check the focused app", error);
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
            reply.writeNoException();
            reply.writeString(foreground);
            return true;
        }
        if (code == FORWARD_GESTURE) {
            if (getCallingUid() != appUid) throw new SecurityException("Unknown app");
            data.enforceInterface(INTERFACE);
            String target = data.readString();
            List<MotionEvent> gesture = data.createTypedArrayList(MotionEvent.CREATOR);
            long identity = Binder.clearCallingIdentity();
            try {
                if (!stopping && gesture != null) touchInjector().forwardGesture(target, gesture);
            } catch (Exception error) {
                android.util.Log.w("BrydgeRelay", "Could not pass through a trackpad gesture", error);
            } finally {
                Binder.restoreCallingIdentity(identity);
                if (gesture != null) for (MotionEvent event : gesture) event.recycle();
            }
            reply.writeNoException();
            return true;
        }
        if (code == DESTROY) {
            int caller = getCallingUid();
            if (caller != appUid && caller != android.os.Process.myUid()) {
                throw new SecurityException("Unknown service controller");
            }
            if (!stopping) {
                stopping = true;
                new Thread(() -> {
                    try {
                        if (worker.isAlive()) {
                            Files.writeString(Path.of("/data/local/tmp/codex-brydge-relay.stop"), "");
                            worker.join(2600);
                        }
                    } catch (Exception e) {
                        android.util.Log.w("BrydgeRelay", "Could not wait for relay shutdown", e);
                    } finally {
                        System.exit(0);
                    }
                }, "brydge-stop").start();
            }
            if (reply != null) reply.writeNoException();
            return true;
        }
        return super.onTransact(code, data, reply, flags);
    }

    private synchronized TouchInjector touchInjector() throws ReflectiveOperationException {
        if (touchInjector == null) touchInjector = new TouchInjector(context);
        return touchInjector;
    }

    private boolean routeTouch(String target, int action, float x, float y, MotionEvent source) throws Exception {
        if (stopping) return false;
        return touchInjector().route(target, action, x, y, source);
    }

    private synchronized boolean updateTapDragging(int requested) throws IOException, InterruptedException {
        if (requested < -1 || requested > 1) throw new IllegalArgumentException("Invalid tap dragging value");
        if (requested != -1) {
            runSettings("put", Integer.toString(requested));
        }
        String current = runSettings("get", null);
        if (requested != -1 && !Integer.toString(requested).equals(current)) {
            throw new IOException("Android did not save tap dragging");
        }
        if ("1".equals(current)) return true;
        if ("0".equals(current) || "null".equals(current)) return false;
        throw new IOException("Unexpected value for tap dragging");
    }

    private static String runSettings(String operation, String value) throws IOException, InterruptedException {
        ProcessBuilder command = new ProcessBuilder("/system/bin/settings", "--user", "current",
                operation, "system", TAP_DRAGGING_KEY);
        if (value != null) command.command().add(value);
        Process process = command.redirectErrorStream(true).start();
        try (var output = process.getInputStream()) {
            if (!process.waitFor(2, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new IOException("Settings command failed");
            }
            return new String(output.readAllBytes(), StandardCharsets.UTF_8).trim();
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }
}
