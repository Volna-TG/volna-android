package app.volna;

import com.sun.management.ThreadMXBean;
import java.io.*;
import java.lang.management.ManagementFactory;
import java.net.Socket;
import java.util.Arrays;
import java.util.Locale;

public final class SocketBuffersBench {
    private static volatile RawWebSocket current;

    private static final class Mock extends Socket {
        int reads, writes;
        final byte[] payload;
        final ByteArrayInputStream stream;
        final OutputStream output = new OutputStream() {
            @Override public void write(int value) { writes++; }
            @Override public void write(byte[] b, int start, int count) { writes++; }
        };

        Mock(int length) throws Exception {
            payload = new byte[length];
            Arrays.fill(payload, (byte) 7);
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(data);
            out.writeByte(0x82);
            if (length < 126) out.writeByte(length);
            else { out.writeByte(126); out.writeShort(length); }
            out.write(payload);
            stream = new ByteArrayInputStream(data.toByteArray()) {
                @Override public int read(byte[] b, int offset, int count) {
                    reads++;
                    return super.read(b, offset, count);
                }
            };
        }

        @Override public InputStream getInputStream() { return stream; }
        @Override public OutputStream getOutputStream() { return output; }

        void transfer(byte[] read) throws Exception {
            stream.reset();
            reads = writes = 0;
            RawWebSocket ws = new RawWebSocket(this);
            ws.send(payload);
            int left = payload.length;
            while (left > 0) {
                int n = ws.read(read);
                if (n <= 0 || n > left || read[0] != 7 || read[n-1] != 7) throw new AssertionError("Corrupt frame");
                left -= n;
            }
            current = ws;
        }
    }

    public static void main(String[] args) throws Exception {
        ThreadMXBean bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        bean.setThreadAllocatedMemoryEnabled(true);
        long tid = Thread.currentThread().getId();
        byte[] read = new byte[16384];
        for (int length : new int[]{64,512,1100,1440,1610,2048,4500,16384}) {
            try (Mock socket = new Mock(length)) {
                int count = 3000;
                long[] allocations = new long[7], times = new long[7];
                for (int round = -3; round < 7; round++) {
                    long start = System.nanoTime();
                    long allocated = bean.getThreadAllocatedBytes(tid);
                    for (int i = 0; i < count; i++) socket.transfer(read);
                    if (round < 0) continue;
                    allocations[round] = (bean.getThreadAllocatedBytes(tid) - allocated) / count;
                    times[round] = (System.nanoTime() - start) / count;
                }
                Arrays.sort(times);
                Arrays.sort(allocations);
                System.out.printf(Locale.ROOT, "%d,%d,%d,%d,%d%n", length, allocations[3], socket.reads, socket.writes, times[3]);
            }
        }
    }
}
