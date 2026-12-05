package com.codex.brydgerelay;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import java.io.FileDescriptor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

final class NativeTrackpad implements AutoCloseable {
    private static final int EVENT_CAPACITY = 4380;
    private final FileDescriptor device;
    private final byte[] capabilities;
    private final byte[] certification;
    private final Thread reader;
    private boolean closed;
    private volatile boolean stopping;

    NativeTrackpad(byte[] descriptor, byte[] capabilities, byte[] certification) throws Exception {
        this.capabilities = capabilities.clone();
        this.certification = certification.clone();
        device = Os.open("/dev/uhid", OsConstants.O_RDWR | OsConstants.O_CLOEXEC, 0);
        try {
            ByteBuffer create = event(11, 4376);
            create.put("Brydge Precision Trackpad Relay".getBytes(StandardCharsets.US_ASCII));
            create.position(260);
            create.putShort((short) descriptor.length);
            create.putShort((short) 0x03);
            create.putInt(0x3175);
            create.putInt(0xa001);
            create.putInt(0x0101);
            create.putInt(0);
            create.put(descriptor);
            send(create);
        } catch (Exception exception) {
            Os.close(device);
            throw exception;
        }
        reader = new Thread(this::serveKernel, "brydge-hid-feature-reports");
        reader.setDaemon(true);
        reader.start();
    }

    private void serveKernel() {
        StructPollfd request = new StructPollfd();
        request.fd = device;
        request.events = (short) OsConstants.POLLIN;
        StructPollfd[] pending = {request};
        byte[] data = new byte[EVENT_CAPACITY];
        ByteBuffer incoming = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        try {
            while (!stopping) {
                if (Os.poll(pending, 200) == 0) continue;
                int length = Os.read(device, data, 0, data.length);
                if (length < 4) break;
                int type = incoming.getInt(0);
                if (type == 9 && length >= 10) {
                    int id = incoming.getInt(4);
                    byte number = incoming.get(8);
                    byte[] value = number == 12 ? capabilities : number == 13 ? certification : null;
                    int size = value == null ? 0 : value.length + 1;
                    ByteBuffer reply = event(10, 12 + size);
                    reply.putInt(id).putShort((short) (size == 0 ? OsConstants.EIO : 0)).putShort((short) size);
                    if (size != 0) reply.put(number).put(value);
                    send(reply);
                } else if (type == 13 && length >= 10) {
                    ByteBuffer reply = event(14, 10);
                    reply.putInt(incoming.getInt(4)).putShort((short) OsConstants.EIO);
                    send(reply);
                }
            }
        } catch (Exception exception) {
            if (!stopping) System.err.println("Touchpad device event error: " + exception.getMessage());
        }
    }

    void accept(byte[] report) throws Exception {
        if (report.length != 23) return;
        byte[] normalized = report.clone();
        for (int offset = 0; offset < 20; offset += 5) {
            if ((normalized[offset] & 3) != 3) continue;
            // Map the device's proprietary pressure scale to a normal finger value.
            normalized[offset] &= 0x7f;
            normalized[offset + 1] = 20;
        }
        ByteBuffer input = event(12, 7 + report.length);
        input.putShort((short) (normalized.length + 1)).put((byte) 11).put(normalized);
        send(input);
    }

    private static ByteBuffer event(int type, int length) {
        return ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN).putInt(type);
    }

    private synchronized void send(ByteBuffer data) throws Exception {
        if (!closed && Os.write(device, data.array(), 0, data.capacity()) != data.capacity()) {
            throw new IllegalStateException("Short write to touchpad device");
        }
    }

    @Override public void close() throws Exception {
        stopping = true;
        reader.join(600);
        synchronized (this) {
            try {
                send(event(1, 4));
            } finally {
                closed = true;
                Os.close(device);
            }
        }
    }
}
