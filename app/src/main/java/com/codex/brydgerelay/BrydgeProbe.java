package com.codex.brydgerelay;
import android.bluetooth.*;
import android.content.*;
import android.os.*;
import java.lang.reflect.*;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

public class BrydgeProbe {
    private static final String SHELL = "com.android.shell";
    private static final UUID HID = sig("1812");
    private static final UUID INFO = sig("180a");
    private static final UUID MAP = sig("2a4b");
    private static final UUID REPORT = sig("2a4d");
    private static final UUID PNP = sig("2a50");
    private static final UUID REF = sig("2908");
    private static final UUID CCCD = sig("2902");
    private static final UUID PROTOCOL = sig("2a4e");
    private static final UUID BOOT_MOUSE = sig("2a33");
    private static final Path RELAY_STOP = Path.of("/data/local/tmp/codex-brydge-relay.stop");
    private static final Path RELAY_LOCK = Path.of("/data/local/tmp/codex-brydge-relay.lock");
    static volatile Consumer<String> statusListener = ignored -> {};

    static UUID sig(String uuid) {
        return UUID.fromString("0000" + uuid + "-0000-1000-8000-00805f9b34fb");
    }

    static void setField(Class<?> owner, Object object, String name, Object value) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(object, value);
    }

    static Context shellContext() throws Exception {
        Looper.prepareMainLooper();
        Class<?> threadClass = Class.forName("android.app.ActivityThread");
        Constructor<?> constructor = threadClass.getDeclaredConstructor();
        constructor.setAccessible(true);
        Object thread = constructor.newInstance();
        setField(threadClass, null, "sCurrentActivityThread", thread);
        setField(threadClass, thread, "mSystemThread", true);
        Class<?> configuration = Class.forName("android.app.ConfigurationController");
        Constructor<?> config = configuration.getDeclaredConstructor(Class.forName("android.app.ActivityThreadInternal"));
        config.setAccessible(true);
        setField(threadClass, thread, "mConfigurationController", config.newInstance(thread));
        Method getContext = threadClass.getDeclaredMethod("getSystemContext");
        getContext.setAccessible(true);
        return attributedShell((Context) getContext.invoke(thread));
    }

    static Context attributedShell(Context context) {
        return new ContextWrapper(context) {
            public Context getApplicationContext() { return this; }
            public String getPackageName() { return SHELL; }
            public String getOpPackageName() { return SHELL; }
            public AttributionSource getAttributionSource() {
                return new AttributionSource.Builder(android.os.Process.myUid()).setPackageName(SHELL).build();
            }
        };
    }

    public static void main(String[] args) {
        try {
            if (args.length != 0 && args[0].equals("mouse-check")) {
                try (VirtualMouse mouse = new VirtualMouse()) {
                    System.out.println("Virtual mouse registered.");
                    Thread.sleep(16000);
                }
            } else if (args.length != 0 && List.of("relay", "native").contains(args[0])) {
                relay(shellContext(), args[0]);
            } else {
                run(shellContext(), args);
            }
            System.exit(0);
        } catch (Exception e) {
            e.printStackTrace();
            System.exit(1);
        }
    }

    static void relay(Context context, String mode) throws Exception {
        try (FileChannel channel = FileChannel.open(RELAY_LOCK, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                FileLock lock = channel.tryLock()) {
            if (lock == null) throw new IllegalStateException("The relay is already running");
            Files.deleteIfExists(RELAY_STOP);
            while (!Files.exists(RELAY_STOP)) {
                try {
                    statusListener.accept("Connecting to the paired Brydge");
                    run(context, new String[]{mode});
                } catch (Exception e) {
                    System.out.println("Reconnecting after: " + e.getMessage());
                    statusListener.accept("Waiting for the Brydge. " + e.getMessage());
                }
                for (int second = 0; second < 3 && !Files.exists(RELAY_STOP); second++) {
                    Thread.sleep(1000);
                }
            }
            System.out.println("Brydge relay stopped.");
            statusListener.accept("Relay stopped");
        }
    }

    static void run(Context context, String[] args) throws Exception {
        Class<?> serviceManagerType = Class.forName("android.os.BluetoothServiceManager");
        Class<?> initializer = Class.forName("android.bluetooth.BluetoothFrameworkInitializer");
        Method getManager = initializer.getDeclaredMethod("getBluetoothServiceManager");
        if (getManager.invoke(null) == null) {
            Constructor<?> serviceManager = serviceManagerType.getDeclaredConstructor();
            serviceManager.setAccessible(true);
            initializer.getDeclaredMethod("setBluetoothServiceManager", serviceManagerType).invoke(null, serviceManager.newInstance());
        }
        Constructor<BluetoothManager> managerConstructor = BluetoothManager.class.getDeclaredConstructor(Context.class);
        managerConstructor.setAccessible(true);
        BluetoothManager manager = managerConstructor.newInstance(context);
        BluetoothDevice device = null;
        for (BluetoothDevice bonded : manager.getAdapter().getBondedDevices()) {
            if ("Brydge 12.3 Pro+".equals(bonded.getName())) {
                if (device != null) throw new IllegalStateException("Multiple paired Brydge keyboards");
                device = bonded;
            }
        }
        if (device == null) throw new IllegalStateException("Pair the Brydge first");

        Probe callback = new Probe();
        BluetoothGatt gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE);
        try {
            callback.await("connection");
            if (args.length > 0 && args[0].equals("mtu")) {
                if (gatt.requestMtu(251)) callback.await("MTU");
            }
            if (!gatt.discoverServices()) throw new IllegalStateException("Discovery did not start");
            callback.await("discovery");
            if (args.length != 0 && List.of("listen", "boot", "relay", "native").contains(args[0])) {
                BluetoothGattService trackpad = gatt.getServices().stream()
                        .filter(service -> HID.equals(service.getUuid()) && service.getCharacteristic(BOOT_MOUSE) != null)
                        .findFirst().orElseThrow();
                BluetoothGattCharacteristic protocol = trackpad.getCharacteristic(PROTOCOL);
                if (!gatt.readCharacteristic(protocol)) throw new IllegalStateException("Cannot read protocol");
                callback.await("characteristic");
                byte originalMode = callback.lastRead[0];
                boolean bootMode = args[0].equals("boot");
                boolean nativeMode = args[0].equals("native");
                BluetoothGattCharacteristic input = trackpad.getCharacteristic(bootMode ? BOOT_MOUSE : REPORT);
                byte[] descriptor = null, capabilities = null, certification = null;
                if (nativeMode) {
                    if (!gatt.readCharacteristic(trackpad.getCharacteristic(MAP))) throw new IllegalStateException("Cannot read touchpad descriptor");
                    callback.await("characteristic");
                    descriptor = callback.lastRead;
                }
                if (!bootMode) {
                    for (BluetoothGattCharacteristic feature : trackpad.getCharacteristics()) {
                        if (REPORT.equals(feature.getUuid()) && (feature.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0
                                && gatt.readCharacteristic(feature)) {
                            callback.await("characteristic");
                            if (callback.lastRead.length == 1) capabilities = callback.lastRead;
                            else if (callback.lastRead.length == 256) certification = callback.lastRead;
                        }
                    }
                }
                if (nativeMode && (descriptor == null || capabilities == null || certification == null)) {
                    throw new IllegalStateException("Incomplete touchpad information");
                }
                try (VirtualMouse mouse = nativeMode ? null : new VirtualMouse();
                        NativeTrackpad nativePad = nativeMode ? new NativeTrackpad(descriptor, capabilities, certification) : null) {
                    callback.mouse = mouse;
                    callback.nativePad = nativePad;
                    callback.bootMode = bootMode;
                    subscribe(gatt, callback, input, true);
                    byte testMode = (byte) (bootMode ? 0 : 1);
                    if (originalMode != testMode) setMode(gatt, callback, protocol, testMode);
                    System.out.println("Touchpad subscription active.");
                    statusListener.accept(nativeMode ? "Trackpad connected with Android gestures" : "Trackpad connected in mouse mode");
                    if (args[0].equals("relay") || nativeMode) {
                        while (callback.connected && !Files.exists(RELAY_STOP)
                                && callback.completed.poll(1, TimeUnit.SECONDS) == null) {
                            // Check the stop file between Bluetooth events.
                        }
                    } else {
                        callback.completed.poll(160, TimeUnit.SECONDS);
                    }
                } finally {
                    callback.mouse = null;
                    callback.nativePad = null;
                    System.out.println("Touchpad reports received: " + callback.touchReports);
                    if (callback.connected) {
                        if ((bootMode ? 0 : 1) != originalMode) setMode(gatt, callback, protocol, originalMode);
                        subscribe(gatt, callback, input, false);
                    }
                }
                return;
            }
            for (BluetoothGattService service : gatt.getServices()) {
                System.out.printf("SERVICE %s #%d%n", service.getUuid(), service.getInstanceId());
                if (!List.of(HID, INFO).contains(service.getUuid())) continue;
                for (BluetoothGattCharacteristic c : service.getCharacteristics()) {
                    System.out.printf("  CHAR %s #%d properties %02x%n", c.getUuid(), c.getInstanceId(), c.getProperties());
                    if (List.of(MAP, PNP).contains(c.getUuid()) && gatt.readCharacteristic(c)) {
                        callback.await("characteristic");
                    }
                    BluetoothGattDescriptor ref = c.getDescriptor(REF);
                    if (REPORT.equals(c.getUuid()) && ref != null && gatt.readDescriptor(ref)) {
                        callback.await("descriptor");
                    }
                }
            }
        } finally {
            gatt.close();
        }
    }


    static void setMode(BluetoothGatt gatt, Probe callback, BluetoothGattCharacteristic protocol, byte mode) throws Exception {
        if (gatt.writeCharacteristic(protocol, new byte[]{mode}, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
                != BluetoothStatusCodes.SUCCESS) throw new IllegalStateException("Could not set protocol mode");
        callback.await("mode");
    }


    static void subscribe(BluetoothGatt gatt, Probe callback, BluetoothGattCharacteristic input, boolean enable) throws Exception {
        if (!gatt.setCharacteristicNotification(input, enable)
                || gatt.writeDescriptor(input.getDescriptor(CCCD), enable ? BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        : BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE) != BluetoothStatusCodes.SUCCESS) {
            throw new IllegalStateException("Could not change touchpad subscription");
        }
        callback.await("subscribe");
    }

    static class Probe extends BluetoothGattCallback {
        final BlockingQueue<String> completed = new LinkedBlockingQueue<>();
        volatile int touchReports;
        volatile boolean connected;
        volatile byte[] lastRead;
        volatile VirtualMouse mouse;
        volatile NativeTrackpad nativePad;
        volatile boolean bootMode;

        void await(String expected) throws InterruptedException {
            String event = completed.poll(8, TimeUnit.SECONDS);
            if (!expected.equals(event)) throw new IllegalStateException("Waiting for " + expected + ", got " + event);
        }

        @Override public void onConnectionStateChange(BluetoothGatt gatt, int status, int state) {
            System.out.printf("CONNECT status=%d state=%d%n", status, state);
            connected = state == BluetoothProfile.STATE_CONNECTED;
            completed.add(connected ? "connection" : "disconnected");
        }

        @Override public void onMtuChanged(BluetoothGatt gatt, int mtu, int status) {
            System.out.printf("MTU %d status=%d%n", mtu, status);
            completed.add("MTU");
        }


        @Override public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            System.out.println("DISCOVERY status=" + status);
            completed.add("discovery");
        }

        @Override public void onCharacteristicRead(BluetoothGatt gatt, BluetoothGattCharacteristic c, byte[] value, int status) {
            lastRead = value;
            System.out.printf("    READ status=%d length=%d %s%n", status, value.length,
                    String.valueOf(value.length <= 8 || MAP.equals(c.getUuid()) ? HexFormat.of().formatHex(value) : "") );
            completed.add(status == BluetoothGatt.GATT_SUCCESS ? "characteristic" : "read failed");
        }

        @Override public void onDescriptorRead(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status, byte[] value) {
            System.out.printf("    REF status=%d %s%n", status, HexFormat.of().formatHex(value));
            completed.add("descriptor");
        }
        @Override public void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
            System.out.println("SUBSCRIBE status=" + status);
            completed.add(status == BluetoothGatt.GATT_SUCCESS ? "subscribe" : "write failed");
        }
        @Override public void onCharacteristicWrite(BluetoothGatt gatt, BluetoothGattCharacteristic c, int status) {
            System.out.println("MODE status=" + status);
            completed.add(status == BluetoothGatt.GATT_SUCCESS ? "mode" : "mode failed");
        }
        @Override public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic c, byte[] value) {
            if (touchReports++ == 0) System.out.println("First touchpad report length=" + value.length);
            VirtualMouse active = mouse;
            NativeTrackpad pad = nativePad;
            try {
                if (pad != null) pad.accept(value);
                else if (active != null && bootMode) active.acceptBootMouse(value);
                else if (active != null) active.acceptPrecisionMouse(value);
            } catch (Exception e) {
                completed.add("virtual mouse failed");
                System.out.println(e);
            }
        }
    }
}
