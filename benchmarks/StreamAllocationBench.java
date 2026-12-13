package app.volna;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;

public final class StreamAllocationBench {
    private static volatile int sink;

    private static void run(int rounds) {
        byte[] init = new byte[64];
        for (int i = 0; i < rounds; i++) {
            init[8] = (byte)i;
            try (NativeCrypto.Stream stream = NativeCrypto.handshakeStream(init, (i & 1) != 0)) {
                sink ^= stream.update(init)[42];
            }
        }
    }

    public static void main(String[] args) {
        ThreadMXBean bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        bean.setThreadAllocatedMemoryEnabled(true);
        long id = Thread.currentThread().getId();
        run(50000);
        long start = bean.getThreadAllocatedBytes(id);
        run(200000);
        System.out.printf("stream_B %.2f%n", (bean.getThreadAllocatedBytes(id) - start) / 200000.0);
    }
}
