package app.volna;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.Arrays;

public final class WebSocketBench {
    private static volatile int sink;

    public static void main(String[] args) throws Exception {
        ThreadMXBean bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        bean.setThreadAllocatedMemoryEnabled(true);
        long tid = Thread.currentThread().getId();
        byte[] key = new byte[32], iv = new byte[16];
        try (NativeCrypto.Stream dec = new NativeCrypto.Stream(key, iv);
             NativeCrypto.Stream enc = new NativeCrypto.Stream(key, iv);
             AuditBench.Mock client = new AuditBench.Mock()) {
            RawWebSocket ws = new RawWebSocket(client);
            for (int length : new int[]{64, 1100, 2048, 4500, 16384}) {
                int n = 48 * 1024 * 1024 / Math.max(length,512);
                byte[] buffer = new byte[length];
                for (String part : new String[]{"ws","crypto"}) {
                    if (args.length > 0 && !args[0].equals(part)) continue;
                    long[] samples = new long[11];
                    long allocated = 0;
                    for (int round = -6; round < samples.length; round++) {
                        long initial = bean.getThreadAllocatedBytes(tid);
                        long start = System.nanoTime();
                        if (part.equals("ws")) {
                            for (int i = 0; i < n; i++) ws.send(buffer);
                        } else {
                            for (int i = 0; i < n; i++) NativeCrypto.transcodeBuffer(dec, enc, buffer, length, null);
                        }
                        long time = System.nanoTime() - start;
                        if (round >= 0) {
                            samples[round] = time;
                            allocated += bean.getThreadAllocatedBytes(tid) - initial;
                        }
                        sink ^= buffer[buffer.length - 1];
                    }
                    Arrays.sort(samples);
                    System.out.printf(java.util.Locale.ROOT, "%s,%d,%.1f,%.2f%n", part, length,
                            samples[samples.length / 2] / (double)n, allocated / (double)n / samples.length);
                }
            }
        }
    }
}
