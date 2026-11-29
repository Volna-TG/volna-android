package app.volna;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;

public final class RawWebSocketTest {
    private static final class MemorySocket extends Socket {
        final ByteArrayOutputStream wire = new ByteArrayOutputStream();
        final InputStream input;
        int flushes;

        MemorySocket(byte... input) { this.input = new ByteArrayInputStream(input); }
        @Override public InputStream getInputStream() { return input; }
        @Override public OutputStream getOutputStream() {
            return new OutputStream() {
                @Override public void write(int b) { wire.write(b); }
                @Override public void write(byte[] b, int off, int len) { wire.write(b, off, len); }
                @Override public void flush() { flushes++; }
            };
        }
        DataInputStream frames() {
            return new DataInputStream(new ByteArrayInputStream(wire.toByteArray()));
        }
    }

    private static byte[] payload(int size, int seed) {
        byte[] bytes = new byte[size];
        new Random(seed).nextBytes(bytes);
        return bytes;
    }

    private static byte[] readFrame(DataInputStream wire, int opcode, int length) throws Exception {
        if (wire.readUnsignedByte() != (0x80 | opcode)) throw new AssertionError("FIN/opcode");
        int code = length < 126 ? length : length < 65536 ? 126 : 127;
        if (wire.readUnsignedByte() != (0x80 | code)) throw new AssertionError("mask/length");
        if (code == 126 && wire.readUnsignedShort() != length) throw new AssertionError("16-bit length");
        if (code == 127 && wire.readLong() != length) throw new AssertionError("64-bit length");
        byte[] mask = new byte[4], frame = new byte[length];
        wire.readFully(mask);
        wire.readFully(frame);
        for (int i = 0; i < length; i++) frame[i] ^= mask[i & 3];
        return frame;
    }

    private static void verifyLengths() throws Exception {
        MemorySocket socket = new MemorySocket();
        RawWebSocket ws = new RawWebSocket(socket);
        int[] sizes = {0, 1, 125, 126, 127, 4096, 32767, 32768, 32769, 65535, 65536, 1048577};
        for (int size : sizes) {
            byte[] data = payload(size, size);
            ws.send(data);
            if (!Arrays.equals(data, payload(size, size))) throw new AssertionError("input changed");
        }
        DataInputStream frames = socket.frames();
        for (int size : sizes)
            if (!Arrays.equals(readFrame(frames, 2, size), payload(size, size)))
                throw new AssertionError("payload at length " + size);
        if (frames.read() != -1 || socket.flushes != sizes.length) throw new AssertionError("send boundary");
    }

    private static void verifyControls() throws Exception {
        MemorySocket socket = new MemorySocket((byte)0x89, (byte)3, (byte)1, (byte)2, (byte)3,
                (byte)0x88, (byte)2, (byte)3, (byte)0xe8);
        RawWebSocket ws = new RawWebSocket(socket);
        if (ws.recv() != null) throw new AssertionError("close");
        DataInputStream frames = socket.frames();
        if (!Arrays.equals(readFrame(frames, 10, 3), new byte[]{1, 2, 3})) throw new AssertionError("pong");
        if (!Arrays.equals(readFrame(frames, 8, 2), new byte[]{3, (byte)0xe8})) throw new AssertionError("close reply");
        if (frames.read() != -1 || socket.flushes != 2) throw new AssertionError("control boundary");
    }

    private static void verifyConcurrentBatches() throws Exception {
        MemorySocket socket = new MemorySocket();
        RawWebSocket ws = new RawWebSocket(socket);
        CountDownLatch start = new CountDownLatch(1);
        FutureTask<?>[] tasks = new FutureTask<?>[3];
        int length = 65539;
        for (int writer = 0; writer < tasks.length; writer++) {
            int id = writer;
            tasks[id] = new FutureTask<Void>(() -> {
                start.await();
                ws.sendBatch(Arrays.asList(payload(length, id), new byte[]{(byte)id}));
                return null;
            });
            new Thread(tasks[id]).start();
        }
        start.countDown();
        for (FutureTask<?> task : tasks) task.get();
        DataInputStream frames = socket.frames();
        boolean[] seen = new boolean[tasks.length];
        for (int i = 0; i < tasks.length; i++) {
            byte[] body = readFrame(frames, 2, length);
            int id = readFrame(frames, 2, 1)[0] & 255;
            if (id >= seen.length || seen[id] || !Arrays.equals(body, payload(length, id)))
                throw new AssertionError("batch interleaved");
            seen[id] = true;
        }
        if (frames.read() != -1 || socket.flushes != tasks.length) throw new AssertionError("batch boundary");
    }

    private static void rejectInvalidFrame(byte... wire) throws Exception {
        RawWebSocket socket = new RawWebSocket(new MemorySocket(wire));
        try {
            socket.recv();
            throw new AssertionError("Malformed frame accepted");
        } catch (java.io.IOException expected) {
            if ("EOF".equals(expected.getMessage())) throw expected;
        } finally {
            socket.abort();
        }
    }

    private static void verifyInvalidInput() throws Exception {
        MemorySocket fragmented = new MemorySocket((byte) 0x02, (byte) 1, (byte) 17,
                (byte) 0x89, (byte) 0, (byte) 0x80, (byte) 1, (byte) 31);
        RawWebSocket socket = new RawWebSocket(fragmented);
        try {
            if (!Arrays.equals(socket.recv(), new byte[]{17, 31})) {
                throw new AssertionError("Fragmented message was not reconstructed");
            }
            readFrame(fragmented.frames(), 10, 0);
        } finally {
            socket.abort();
        }

        rejectInvalidFrame((byte) 0xc2, (byte) 0);
        rejectInvalidFrame((byte) 0x82, (byte) 0x80);
        rejectInvalidFrame((byte) 0x83, (byte) 0);
        rejectInvalidFrame((byte) 0x88, (byte) 1, (byte) 0);
        rejectInvalidFrame((byte) 0x02, (byte) 0, (byte) 0x82, (byte) 0);
    }

    public static void main(String[] args) throws Exception {
        verifyLengths();
        verifyControls();
        verifyInvalidInput();
        verifyConcurrentBatches();
    }
}
