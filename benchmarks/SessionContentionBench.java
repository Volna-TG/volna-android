package app.volna;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public final class SessionContentionBench {
    private static final ThreadMXBean CPU = ManagementFactory.getThreadMXBean();
    private static final int WARMUP = 4;
    private static final int ROUNDS = 11;

    private static void run(int size, int parallel, boolean churn) throws Exception {
        int calls = Math.max(256, (48 << 20) / Math.max(256, size) / parallel);
        long[] wall = new long[ROUNDS], cpu = new long[ROUNDS], spent = new long[parallel];
        CyclicBarrier start = new CyclicBarrier(parallel + 1), end = new CyclicBarrier(parallel + 1);
        CountDownLatch ready = new CountDownLatch(parallel);
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread[] workers = new Thread[parallel];
        NativeCrypto.Stream[][] sessions = new NativeCrypto.Stream[(parallel + 1) / 2][4];
        try {
            for (int i = 0; i < sessions.length; i++) {
                byte[] key = new byte[32], iv = new byte[16];
                key[0] = (byte) i;
                for (int j = 0; j < 4; j++) sessions[i][j] = new NativeCrypto.Stream(key, iv);
            }
            for (int p = 0; p < parallel; ++p) {
                final int id = p;
                workers[p] = new Thread(() -> {
                    byte[] key = new byte[32], iv = new byte[16], data = new byte[size];
                    key[0] = (byte) id;
                    Arrays.fill(data, (byte) 0xab);
                    try {
                        NativeCrypto.Stream dec = sessions[id / 2][(id & 1) == 0 ? 0 : 3];
                        NativeCrypto.Stream enc = sessions[id / 2][(id & 1) == 0 ? 2 : 1];
                        ready.countDown();
                        for (int r = -WARMUP; r < ROUNDS; r++) {
                            start.await(5, TimeUnit.SECONDS);
                            long t = CPU.getCurrentThreadCpuTime();
                            for (int i = 0; i < calls; i++) {
                                NativeCrypto.transcodeBuffer(dec, enc, data, size, null);
                                if (churn && (i & 31) == 31) {
                                    try (NativeCrypto.Stream next = new NativeCrypto.Stream(key, iv)) {
                                        if (next.update(new byte[64]).length != 64) throw new AssertionError();
                                    }
                                }
                            }
                            spent[id] = CPU.getCurrentThreadCpuTime() - t;
                            end.await(5, TimeUnit.SECONDS);
                            if (data[0] != (byte) 0xab || data[size - 1] != (byte) 0xab)
                                throw new AssertionError("Corrupt block");
                        }
                    } catch (Throwable problem) {
                        failed.compareAndSet(null, problem);
                    }
                });
                workers[p].start();
            }
            if (!ready.await(5, TimeUnit.SECONDS)) throw new AssertionError(failed.get());
            for (int r = -WARMUP; r < ROUNDS; r++) {
                long now = System.nanoTime();
                start.await(5, TimeUnit.SECONDS);
                end.await(5, TimeUnit.SECONDS);
                if (r >= 0) {
                    wall[r] = System.nanoTime() - now;
                    for (long value : spent) cpu[r] += value;
                }
            }
            for (Thread worker : workers) {
                worker.join(3000);
                if (worker.isAlive()) throw new AssertionError("Worker timeout");
            }
            if (failed.get() != null) throw new AssertionError(failed.get());
        } finally {
            for (NativeCrypto.Stream[] session : sessions)
                for (NativeCrypto.Stream stream : session) if (stream != null) stream.close();
        }
        Arrays.sort(wall);
        Arrays.sort(cpu);
        long total = (long) calls * parallel;
        System.out.printf(Locale.ROOT, "%d,%d,%b,%d,%.1f,%.1f%n", size, parallel, churn, total,
                wall[ROUNDS / 2] / (double) total, cpu[ROUNDS / 2] / (double) total);
    }

    public static void main(String[] args) throws Exception {
        if (!CPU.isCurrentThreadCpuTimeSupported()) throw new UnsupportedOperationException("No CPU clock");
        if (!CPU.isThreadCpuTimeEnabled()) CPU.setThreadCpuTimeEnabled(true);
        for (int n : new int[]{1, 2, 4, 8, 16}) {
            for (int size : new int[]{64, 256, 1100, 4096, 16384}) run(size, n, false);
            run(64, n, true);
        }
    }
}
