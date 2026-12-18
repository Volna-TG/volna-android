package app.volna;

import com.sun.management.ThreadMXBean;
import java.io.*;
import java.lang.management.ManagementFactory;
import java.net.*;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.*;

public final class DownstreamBench {
    private static volatile int sink;

    private static final class Receiver extends Socket {
        long syscalls;

        Receiver(int port) throws IOException {
            super("127.0.0.1", port);
            setSoTimeout(6000);
        }

        @Override public InputStream getInputStream() throws IOException {
            return new FilterInputStream(super.getInputStream()) {
                @Override public int read(byte[] b, int off, int len) throws IOException {
                    syscalls++;
                    return in.read(b, off, len);
                }
            };
        }
    }

    private static byte[] frame(int n) throws IOException {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(data);
        out.writeByte(0x82);
        if (n < 126) out.writeByte(n);
        else if (n < 65536) {
            out.writeByte(126);
            out.writeShort(n);
        } else {
            out.writeByte(127);
            out.writeLong(n);
        }
        byte[] content = new byte[n];
        Arrays.fill(content, (byte) 7);
        out.write(content);
        return data.toByteArray();
    }

    private static void measure(int size, int repetitions, ExecutorService service, ThreadMXBean bean) throws Exception {
        byte[] frame = frame(size);
        int n = (8 * 1024 * 1024) / size;
        long[] times = new long[repetitions], calls = new long[repetitions], allocated = new long[repetitions];
        for (int r = -2; r < repetitions; r++) {
            try (ServerSocket listener = ListenerPort.bindExact(0); Receiver client = new Receiver(listener.getLocalPort());
                 Socket peer = listener.accept()) {
                peer.setTcpNoDelay(true);
                long id = Thread.currentThread().getId();
                long heap = bean.getThreadAllocatedBytes(id);
                RawWebSocket ws = new RawWebSocket(client);
                byte[] buffer = new byte[LocalProxy.INITIAL_BUFFER];
                peer.getOutputStream().write(new byte[]{(byte)0x82,1,7});
                if (ws.read(buffer) != 1) throw new AssertionError("Missing greeting");
                heap = bean.getThreadAllocatedBytes(id) - heap;
                client.syscalls = 0;
                Future<?> sender = service.submit(() -> {
                    OutputStream out = new BufferedOutputStream(peer.getOutputStream(), 65536);
                    for (int i = 0; i < n; i++) out.write(frame);
                    out.flush();
                    return null;
                });
                long firstAllocated = bean.getThreadAllocatedBytes(id);
                long start = System.nanoTime();
                int left = n * size;
                int check = 0;
                while (left > 0) {
                    int read = ws.read(buffer);
                    if (read < 1 || read > left || buffer[0] != 7 || buffer[read - 1] != 7)
                        throw new AssertionError("Invalid relay data");
                    check ^= buffer[read - 1];
                    left -= read;
                    buffer = LocalProxy.growBuffer(buffer, read);
                }
                sink = check;
                if (r >= 0) {
                    times[r] = System.nanoTime() - start;
                    calls[r] = client.syscalls;
                    allocated[r] = heap + bean.getThreadAllocatedBytes(id) - firstAllocated;
                }
                sender.get(5, TimeUnit.SECONDS);
            }
        }
        Arrays.sort(times);
        Arrays.sort(calls);
        Arrays.sort(allocated);
        int m = repetitions / 2;
        System.out.printf(Locale.ROOT, "%d,%d,%.3f,%d,%d%n", size, n, times[m] / 1e6, calls[m], allocated[m]);
    }

    public static void main(String[] args) throws Exception {
        ThreadMXBean bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        bean.setThreadAllocatedMemoryEnabled(true);
        ExecutorService sender = Executors.newSingleThreadExecutor();
        try {
            for (int size : new int[]{64, 1100, 2048, 4500, 16384, 131072})
                measure(size, 7, sender, bean);
        } finally { sender.shutdownNow(); }
    }
}
