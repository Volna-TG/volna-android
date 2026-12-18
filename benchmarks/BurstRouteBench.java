package app.volna;

import java.io.IOException;
import java.net.*;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public final class BurstRouteBench {
    private static long now() { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()); }

    static long simulate(int count, boolean stall, boolean follow, ScheduledThreadPoolExecutor scheduler) throws Exception {
        ExecutorService clients = Executors.newFixedThreadPool(count);
        AtomicReference<String> first = new AtomicReference<>();
        AtomicInteger calls = new AtomicInteger(), cancelled = new AtomicInteger(), active = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        try (ServerSocket listener = ListenerPort.bindExact(0)) {
            listener.setSoTimeout(3500);
            RouteOptions options = new RouteOptions(new String[]{"a.invalid","b.invalid"}, () -> null,
                    h -> 2, BurstRouteBench::now, (raw, host, timeout) -> {
                first.compareAndSet(null, host);
                boolean slow = stall && first.get().equals(host);
                calls.incrementAndGet();
                peak.accumulateAndGet(active.incrementAndGet(), Math::max);
                try {
                    Socket accepted;
                    synchronized (listener) {
                        raw.connect(new InetSocketAddress("127.0.0.1", listener.getLocalPort()), 1000);
                        accepted = listener.accept();
                    }
                    try (Socket peer = accepted) {
                        raw.setSoTimeout(slow ? timeout : 30);
                        try {
                            if (raw.getInputStream().read() == -1) throw new IOException("Unexpected EOF");
                        } catch (SocketTimeoutException finished) {
                            if (slow) throw finished;
                        }
                        return new RawWebSocket(raw);
                    }
                } finally {
                    if (slow && raw.isClosed()) cancelled.incrementAndGet();
                    active.decrementAndGet();
                }
            });
            try (RouteDialer dialer = new RouteDialer(0, options, scheduler)) {
                CompletionService<Long> results = new ExecutorCompletionService<>(clients);
                for (int i = 0; i < count; i++) {
                    results.submit(() -> {
                        start.await();
                        RawWebSocket ws = dialer.open(2, 5000, 0, null, null);
                        try {
                            if (follow) dialer.received(ws, 2, 0);
                            return System.nanoTime();
                        } finally {
                            dialer.release(ws);
                            ws.abort();
                        }
                    });
                }
                long then = System.nanoTime();
                start.countDown();
                long last = then;
                for (int i = 0; i < count; i++) {
                    Future<Long> next = results.poll(6, TimeUnit.SECONDS);
                    if (next == null) throw new AssertionError("Opening stalled");
                    last = Math.max(last, next.get());
                }
                if (active.get() != 0 || peak.get() > count + 1 || calls.get() > (stall ? 2 : 1) * count)
                    throw new AssertionError("Connection budget exceeded");
                if (!stall && (cancelled.get() != 0 || calls.get() != count))
                    throw new AssertionError("Extra dials on fast route");
                if (stall && follow && cancelled.get() < count - 1)
                    throw new AssertionError("Stale attempts still waiting " + cancelled.get());
                return last - then;
            }
        } finally {
            clients.shutdownNow();
            if (!clients.awaitTermination(2, TimeUnit.SECONDS)) throw new AssertionError("Leaked worker");
        }
    }

    public static void main(String[] args) throws Exception {
        int runs = args.length == 0 ? 10 : Integer.parseInt(args[0]);
        int count = args.length < 2 ? 8 : Integer.parseInt(args[1]);
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(2);
        scheduler.setRemoveOnCancelPolicy(true);
        try {
            for (int i = 0; i < 4; i++) simulate(count, false, true, scheduler);
            System.out.println("case,policy,runs,clients,p50_last_ms,p95_last_ms");
            for (boolean stall : new boolean[]{false, true}) {
                long[][] times = new long[2][runs];
                for (int i = 0; i < runs; i++) for (int order = 0; order < 2; order++) {
                    int test = (i + order) % 2;
                    times[test][i] = simulate(count, stall, test != 0, scheduler);
                }
                for (int test = 0; test < 2; test++) {
                    long[] series = times[test];
                    Arrays.sort(series);
                    System.out.printf(Locale.ROOT, "%s,%s,%d,%d,%.3f,%.3f%n", stall ? "stalled" : "fast",
                            test == 0 ? "single" : "follow", runs, count, series[runs / 2] / 1e6,
                            series[(int) Math.ceil(runs * 0.95) - 1] / 1e6);
                }
            }
        } finally { scheduler.shutdownNow(); }
    }
}
