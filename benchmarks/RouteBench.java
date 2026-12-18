package app.volna;

import java.io.IOException;
import java.net.*;
import java.util.Arrays;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

public final class RouteBench {
    private static long now() { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()); }

    private static long measure(boolean overlap, boolean delayed, ScheduledThreadPoolExecutor scheduler) throws Exception {
        AtomicInteger calls = new AtomicInteger();
        try (ServerSocket listener = ListenerPort.bindExact(0)) {
            listener.setSoTimeout(3500);
            RouteOptions options = new RouteOptions(new String[]{"a.invalid", "b.invalid"}, () -> null, h -> 2,
                    RouteBench::now, (raw, host, timeout) -> {
                boolean stalled = calls.getAndIncrement() == 0 && delayed;
                raw.connect(new InetSocketAddress("127.0.0.1", listener.getLocalPort()), 1000);
                try (Socket peer = listener.accept()) {
                    raw.setSoTimeout(stalled ? timeout : 15);
                    try {
                        if (raw.getInputStream().read() == -1) throw new IOException("Unexpected EOF");
                    } catch (SocketTimeoutException expected) {
                        if (stalled) throw expected;
                    }
                    return new RawWebSocket(raw);
                }
            });
            try (RouteDialer dialer = new RouteDialer(0, options, overlap ? scheduler : null)) {
                long start = System.nanoTime();
                RawWebSocket ws = dialer.open(2, 6000, 0, null, null);
                long elapsed = System.nanoTime() - start;
                ws.abort();
                dialer.release(ws);
                if (calls.get() != (delayed ? 2 : 1)) throw new AssertionError("Unexpected extra attempts");
                return elapsed;
            }
        }
    }

    public static void main(String[] args) throws Exception {
        int count = args.length == 0 ? 10 : Integer.parseInt(args[0]);
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1);
        scheduler.setRemoveOnCancelPolicy(true);
        try {
            for (int i = 0; i < 10; i++) measure(i % 2 == 0, false, scheduler);
            for (boolean delayed : new boolean[]{false, true}) {
                long[][] times = new long[2][count];
                for (int i = 0; i < count; i++) for (int order = 0; order < 2; order++) {
                    int test = (i + order) % 2;
                    times[test][i] = measure(test == 1, delayed, scheduler);
                }
                for (int version = 0; version < 2; version++) {
                    long[] series = times[version];
                    Arrays.sort(series);
                    System.out.printf(java.util.Locale.ROOT, "%s,%s,%d,%.3f,%.3f,%d%n",
                            delayed ? "stalled" : "fast", version == 0 ? "serial" : "overlap", count,
                            series[count / 2] / 1e6, series[(int)Math.ceil(count * 0.95) - 1] / 1e6, delayed ? 2 : 1);
                }
            }
        } finally { scheduler.shutdownNow(); }
    }
}
