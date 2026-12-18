package app.volna;

import java.io.*;
import java.net.Socket;
import java.util.Arrays;
import java.util.Locale;

public final class SocketRetention {
    private static volatile RawWebSocket[] live;
    private static final int COUNT = 2048;

    private static final class Peer extends Socket {
        final ByteArrayInputStream input;
        final OutputStream output = OutputStream.nullOutputStream();
        final byte[] payload;
        final byte[] scratch = new byte[16384];

        Peer(int size, int frames) throws IOException {
            payload = new byte[size];
            Arrays.fill(payload, (byte) 7);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            for (int i = 0; i < frames; i++) {
                out.writeByte(0x82);
                if (size < 126) out.writeByte(size);
                else {
                    out.writeByte(126);
                    out.writeShort(size);
                }
                out.write(payload);
            }
            input = new ByteArrayInputStream(bytes.toByteArray());
        }

        public InputStream getInputStream() { return input; }
        public OutputStream getOutputStream() { return output; }

        RawWebSocket open(int frames) throws IOException {
            input.reset();
            RawWebSocket ws = new RawWebSocket(this);
            for (int i = 0; i < frames; i++) {
                ws.send(payload);
                int left = payload.length;
                while (left > 0) {
                    int n = ws.read(scratch);
                    if (n <= 0 || n > left || scratch[0] != 7 || scratch[n-1] != 7) throw new AssertionError();
                    left -= n;
                }
            }
            if (input.available() != 0) throw new AssertionError("Unconsumed data");
            return ws;
        }
    }

    private static long retained() {
        Runtime rt = Runtime.getRuntime();
        long least = Long.MAX_VALUE;
        for (int i = 0; i < 3; i++) {
            rt.gc();
            least = Math.min(least, rt.totalMemory() - rt.freeMemory());
        }
        return least;
    }

    private static void measure(int size, int frames) throws Exception {
        try (Peer peer = new Peer(size, frames)) {
            live = new RawWebSocket[COUNT];
            for (int i = 0; i < 768; i++) peer.open(frames);
            long[] bytes = new long[5];
            for (int pass = 0; pass < bytes.length; pass++) {
                Arrays.fill(live, null);
                long before = retained();
                for (int i = 0; i < live.length; i++) live[i] = peer.open(frames);
                long after = retained();
                bytes[pass] = (after - before) / COUNT;
                if (live[COUNT - 1] == null) throw new AssertionError();
            }
            live = null;
            Arrays.sort(bytes);
            System.out.printf(Locale.ROOT, "%d,%d,%d,%d,%d,%d%n", size, frames, COUNT, bytes[0], bytes[2], bytes[4]);
        }
    }

    public static void main(String[] args) throws Exception {
        for (int size : new int[]{64, 1100, 1440, 1610, 2048, 4500, 16384}) measure(size, 1);
        for (int size : new int[]{64, 1100, 2048, 16384}) measure(size, 16);
    }
}
