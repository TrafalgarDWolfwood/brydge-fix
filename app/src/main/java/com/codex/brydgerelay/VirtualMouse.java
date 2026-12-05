package com.codex.brydgerelay;
import android.system.Os;
import android.system.OsConstants;
import java.io.FileDescriptor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

final class VirtualMouse implements AutoCloseable {
    private static final byte[] MOUSE_DESCRIPTOR = HexFormat.of().parseHex(
            "05010902a1010901a10005091901290315002501950375018102950175058103"
                    + "05010930093109381581257f750895038106c0c0");
    private final FileDescriptor device;
    private int lastX, lastY, lastCount, lastButtons;
    private double scroll;

    VirtualMouse() throws Exception {
        device = Os.open("/dev/uhid", OsConstants.O_RDWR | OsConstants.O_CLOEXEC, 0);
        try {
            ByteBuffer deviceEvent = event(11, 4376);
            deviceEvent.put("Brydge trackpad relay".getBytes(StandardCharsets.US_ASCII));
            deviceEvent.position(260);
            deviceEvent.putShort((short) MOUSE_DESCRIPTOR.length);
            deviceEvent.putShort((short) 0x06);
            deviceEvent.putInt(0);
            deviceEvent.putInt(0);
            deviceEvent.putInt(1);
            deviceEvent.putInt(0);
            deviceEvent.put(MOUSE_DESCRIPTOR);
            write(deviceEvent);
        } catch (Exception exception) {
            Os.close(device);
            throw exception;
        }
    }

    synchronized void acceptBootMouse(byte[] report) throws Exception {
        if (report.length < 3) return;
        move(report[0] & 7, report[1], report[2], report.length == 4 ? report[3] : 0);
    }

    synchronized void acceptPrecisionMouse(byte[] report) throws Exception {
        if (report.length != 23) return;
        int contactBytes = report.length - 3;
        int contacts = 0, sumX = 0, sumY = 0;
        for (int offset = 0; offset < contactBytes; offset += 5) {
            if ((report[offset] & 3) != 3) continue;
            contacts++;
            sumX += Byte.toUnsignedInt(report[offset + 2]) + ((report[offset + 3] & 15) << 8);
            sumY += ((report[offset + 3] & 255) >>> 4) + (Byte.toUnsignedInt(report[offset + 4]) << 4);
        }
        int buttons = (report[contactBytes] & 128) == 0 ? 0 : (contacts == 2 ? 2 : 1);
        int dx = 0, dy = 0, wheel = 0;
        if (contacts != 0) {
            int x = sumX / contacts, y = sumY / contacts;
            if (contacts == 1 && lastCount == 1) {
                dx = x - lastX;
                dy = y - lastY;
            } else if (contacts == 2 && lastCount == 2) {
                scroll += (lastY - y) / 35.0;
                wheel = (int) scroll;
                scroll -= wheel;
            } else {
                scroll = 0;
            }
            lastX = x;
            lastY = y;
        }
        lastCount = contacts;
        if (dx != 0 || dy != 0 || wheel != 0 || buttons != lastButtons) move(buttons, dx, dy, wheel);
        lastButtons = buttons;
    }

    private void move(int buttons, int x, int y, int scroll) throws Exception {
        ByteBuffer motion = event(12, 10);
        motion.putShort((short) 4);
        motion.put((byte) buttons);
        motion.put(axis(x));
        motion.put(axis(y));
        motion.put(axis(scroll));
        write(motion);
    }

    private static byte axis(int value) {
        return (byte) Math.max(-127, Math.min(127, value));
    }

    private static ByteBuffer event(int type, int size) {
        return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).putInt(type);
    }

    private void write(ByteBuffer event) throws Exception {
        if (Os.write(device, event.array(), 0, event.capacity()) != event.capacity()) {
            throw new IllegalStateException("Short write to virtual mouse");
        }
    }

    @Override public synchronized void close() throws Exception {
        try {
            write(event(1, 4));
        } finally {
            Os.close(device);
        }
    }
}
