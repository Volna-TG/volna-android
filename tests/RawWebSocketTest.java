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

        MemorySocket(byte... input) { this(new ByteArrayInputStream(input)); }
        MemorySocket(InputStream input) { this.input = input; }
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

    private static byte[] readFrame(DataInputStream wire, int flags, int length) throws Exception {
        if (wire.readUnsignedByte() != flags) throw new AssertionError("FIN/opcode");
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
        int[] sizes = {0, 1, 125, 126, 127, 1527, 1528, 1529, 1536, 2039, 2040, 2041, 2048, 4087, 4088, 4089, 4096, 8183, 8184, 8185, 8192, 16384, 32767, 32768, 32769, 65535, 65536, 1048577};
        for (int size : sizes) {
            byte[] data = payload(size, size);
            ws.send(data);
            if (!Arrays.equals(data, payload(size, size))) throw new AssertionError("input changed");
        }
        DataInputStream frames = socket.frames();
        for (int size : sizes)
            if (!Arrays.equals(readFrame(frames, 0x82, size), payload(size, size)))
                throw new AssertionError("payload at length " + size);
        if (frames.read() != -1 || socket.flushes != sizes.length) throw new AssertionError("send boundary");
    }

    private static void verifyControls() throws Exception {
        MemorySocket socket = new MemorySocket((byte)0x89, (byte)3, (byte)1, (byte)2, (byte)3,
                (byte)0x88, (byte)2, (byte)3, (byte)0xe8);
        RawWebSocket ws = new RawWebSocket(socket);
        if (ws.read(new byte[8]) != -1) throw new AssertionError("close");
        DataInputStream frames = socket.frames();
        if (!Arrays.equals(readFrame(frames, 0x8a, 3), new byte[]{1, 2, 3})) throw new AssertionError("pong");
        if (!Arrays.equals(readFrame(frames, 0x88, 2), new byte[]{3, (byte)0xe8})) throw new AssertionError("close reply");
        if (frames.read() != -1 || socket.flushes != 2) throw new AssertionError("control boundary");
    }

    private static void verifyConcurrentSends() throws Exception {
        MemorySocket socket = new MemorySocket();
        RawWebSocket ws = new RawWebSocket(socket);
        CountDownLatch start = new CountDownLatch(1);
        FutureTask<?>[] tasks = new FutureTask<?>[3];
        int length = 65539;
        for (int writer = 0; writer < tasks.length; writer++) {
            int id = writer;
            tasks[id] = new FutureTask<Void>(() -> {
                start.await();
                byte[] message = payload(length, id);
                message[0] = (byte) id;
                ws.send(message);
                return null;
            });
            new Thread(tasks[id]).start();
        }
        start.countDown();
        for (FutureTask<?> task : tasks) task.get();
        DataInputStream frames = socket.frames();
        boolean[] seen = new boolean[tasks.length];
        for (int i = 0; i < tasks.length; i++) {
            byte[] body = readFrame(frames, 0x82, length);
            int id = body[0] & 255;
            if (id >= seen.length || seen[id]) throw new AssertionError("Concurrent frame id");
            byte[] expected = payload(length, id);
            expected[0] = (byte) id;
            if (!Arrays.equals(body, expected)) throw new AssertionError("Concurrent frame payload");
            seen[id] = true;
        }
        if (frames.read() != -1 || socket.flushes != tasks.length) throw new AssertionError("Send boundary");
    }

    private static void rejectInvalidFrame(byte... wire) throws Exception {
        RawWebSocket socket = new RawWebSocket(new MemorySocket(wire));
        try {
            socket.read(new byte[8]);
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
            byte[] piece = new byte[8];
            if (socket.read(piece) != 1 || piece[0] != 17 || socket.read(piece) != 1 || piece[0] != 31)
                throw new AssertionError("Incoming fragments");
            readFrame(fragmented.frames(), 0x8a, 0);
        } finally {
            socket.abort();
        }

        rejectInvalidFrame((byte) 0x82, (byte) 126, (byte) 0, (byte) 1, (byte) 42);
        rejectInvalidFrame((byte) 0x82, (byte) 127, (byte) 0, (byte) 0, (byte) 0, (byte) 0, (byte) 0, (byte) 0, (byte) 0, (byte) 0);
        rejectInvalidFrame((byte) 0x89, (byte) 126, (byte) 0, (byte) 0);
        rejectInvalidFrame((byte) 0xc2, (byte) 0);
        rejectInvalidFrame((byte) 0x82, (byte) 0x80);
        rejectInvalidFrame((byte) 0x81, (byte) 1, (byte) '!');
        rejectInvalidFrame((byte) 0x83, (byte) 0);
        rejectInvalidFrame((byte) 0x88, (byte) 1, (byte) 0);
        rejectInvalidFrame((byte) 0x02, (byte) 0, (byte) 0x82, (byte) 0);
    }

    private static void verifyOutgoingFragments() throws Exception {
        MemorySocket socket = new MemorySocket((byte) 0x89, (byte) 1, (byte) 7, (byte) 0x82, (byte) 1, (byte) 42);
        RawWebSocket ws = new RawWebSocket(socket);
        byte[] bytes = {1, 2, 3, 4};
        ws.writeFragment(bytes, 1, 2, false);
        byte[] incoming = new byte[1];
        if (ws.read(incoming) != 1 || incoming[0] != 42) throw new AssertionError("Incoming data");
        ws.writeFragment(bytes, 3, 1, true);
        ws.flush();
        DataInputStream frames = socket.frames();
        if (!Arrays.equals(readFrame(frames, 0x02, 2), new byte[]{2, 3})
                || readFrame(frames, 0x8a, 1)[0] != 7
                || readFrame(frames, 0x80, 1)[0] != 4
                || frames.read() != -1) throw new AssertionError("Outgoing fragment sequence");
    }

    private static void verifyMixedReceive() throws Exception {
        int[] sizes = {0, 7, 2047, 2050, 63, 4095, 125, 126, 8191, 8192, 8193, 65535, 65536, 192731, 4};
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        java.io.DataOutputStream out = new java.io.DataOutputStream(data);
        for (int n : sizes) {
            out.writeByte(0x82);
            if (n < 126) out.writeByte(n);
            else if (n < 65536) {
                out.writeByte(126);
                out.writeShort(n);
            } else {
                out.writeByte(127);
                out.writeLong(n);
            }
            out.write(payload(n, n));
            out.write(new byte[]{(byte) 0x89, 3, 4, 5, 6});
        }
        out.write(new byte[]{(byte) 0x88, 0});
        for (int split : new int[]{1, 3, 124, 125, 126, 1535, 1536, 1537, 2047, 2048, 4096, 8191, 8192, 65536}) {
            MemorySocket socket = new MemorySocket(new ByteArrayInputStream(data.toByteArray()) {
                @Override public int read(byte[] b, int off, int len) {
                    return super.read(b, off, Math.min(split, len));
                }
            });
            RawWebSocket ws = new RawWebSocket(socket);
            byte[] buf = new byte[16384];
            for (int n : sizes) {
                byte[] expected = payload(n, n);
                for (int at = 0; at < n;) {
                    int read = ws.read(buf);
                    if (read <= 0 || read > n - at || !Arrays.equals(expected, at, at + read, buf, 0, read))
                        throw new AssertionError("Corrupt frame " + n + " at " + at + ", split " + split);
                    at += read;
                }
            }
            if (ws.read(buf) != -1) throw new AssertionError("Missing close");
            DataInputStream sent = socket.frames();
            for (int ignored : sizes)
                if (!Arrays.equals(readFrame(sent, 0x8a, 3), new byte[]{4,5,6})) throw new AssertionError("Ping lost");
            readFrame(sent, 0x88, 0);
            if (sent.read() != -1) throw new AssertionError("Extra control response");
        }
    }

    private static void verifyAdaptiveReceive() throws Exception {
        byte[] frame = payload(1100, 31);
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        java.io.DataOutputStream out = new java.io.DataOutputStream(data);
        for (int i = 0; i < 64; i++) {
            out.writeByte(0x82);
            out.writeByte(126);
            out.writeShort(frame.length);
            out.write(frame);
        }
        int[] largest = {0};
        MemorySocket peer = new MemorySocket(new ByteArrayInputStream(data.toByteArray()) {
            @Override public int read(byte[] b, int off, int len) {
                largest[0] = Math.max(largest[0], len);
                return super.read(b, off, len);
            }
        });
        RawWebSocket ws = new RawWebSocket(peer);
        byte[] input = new byte[2048];
        for (int i = 0; i < 64; i++) {
            for (int pos = 0; pos < frame.length;) {
                int n = ws.read(input);
                if (n <= 0 || n > frame.length - pos || !Arrays.equals(frame, pos, pos + n, input, 0, n))
                    throw new AssertionError("Corruption while resizing the input buffer");
                pos += n;
            }
            if (i < 16 && largest[0] > 1536) throw new AssertionError("Short burst retained a large buffer");
        }
        if (largest[0] != 8192) throw new AssertionError("Sustained transfer never grew the buffer");
        ws.abort();
    }

    private static void verifyLargeReceive() throws Exception {
        byte[] header = {(byte) 0x82, 127, 0, 0, 0, 0, 1, 0, 0, 0};
        int length = 16 * 1024 * 1024;
        InputStream input = new InputStream() {
            private int at;
            @Override public int read() {
                if (at < header.length) return header[at++] & 255;
                if (at >= header.length + length) return -1;
                at++;
                return 42;
            }
        };
        RawWebSocket ws = new RawWebSocket(new MemorySocket(input));
        byte[] chunk = new byte[16 * 1024];
        for (int remaining = length; remaining > 0;) {
            int count = ws.read(chunk);
            if (count <= 0 || count > chunk.length || chunk[0] != 42 || chunk[count - 1] != 42)
                throw new AssertionError("Large receive");
            remaining -= count;
        }
    }

    public static void main(String[] args) throws Exception {
        if (!RawWebSocket.containsUpgrade("keep-alive, Upgrade") || RawWebSocket.containsUpgrade("no-upgrade"))
            throw new AssertionError("Invalid upgrade token matching");
        verifyLengths();
        verifyControls();
        verifyInvalidInput();
        verifyConcurrentSends();
        verifyOutgoingFragments();
        verifyAdaptiveReceive();
        verifyLargeReceive();
        verifyMixedReceive();
    }
}
