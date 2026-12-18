package app.volna;

import java.net.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public final class DnsTest {
    private static final String HOST = "local.invalid";
    private static final String FIRST = "127.0.0.1";
    private static final String SECOND = "127.0.0.2";

    private static void expect(String expected, String actual) {
        if (!java.util.Objects.equals(expected, actual))
            throw new AssertionError("Expected " + expected + ", got " + actual);
    }

    private static InetAddress[] addresses(int suffix) throws UnknownHostException {
        return new InetAddress[]{InetAddress.getByAddress(new byte[16]),
                InetAddress.getByAddress(new byte[]{127, 0, 0, (byte) suffix})};
    }

    private static void lifetime() throws Exception {
        Dns.clear();
        AtomicLong clock = new AtomicLong(1000);
        AtomicInteger queries = new AtomicInteger();
        Dns.Resolver resolver = host -> addresses(queries.incrementAndGet());
        Dns.Resolver down = host -> { throw new UnknownHostException(); };
        expect(FIRST, Dns.resolve(FIRST, 1000, null, down, clock::get));
        expect(FIRST, Dns.resolve(HOST, 1000, null, resolver, clock::get));
        clock.addAndGet(TimeUnit.MINUTES.toNanos(4));
        expect(FIRST, Dns.resolve(HOST, 1000, null, resolver, clock::get));
        clock.addAndGet(TimeUnit.MINUTES.toNanos(1));
        expect(FIRST, Dns.resolve(HOST, 1000, null, down, clock::get));
        expect(SECOND, Dns.resolve(HOST, 1000, null, resolver, clock::get));
        clock.addAndGet(TimeUnit.HOURS.toNanos(1));
        expect(null, Dns.resolve(HOST, 1000, null, down, clock::get));
        try (Socket closed = new Socket()) {
            closed.close();
            expect(null, Dns.resolve(HOST, 1000, closed, resolver, clock::get));
        }
        if (queries.get() != 2) throw new AssertionError("Extra resolver calls");
    }

    private static void coalescing(ExecutorService tasks) throws Exception {
        Dns.clear();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger count = new AtomicInteger();
        Dns.Resolver lookup = host -> {
            count.incrementAndGet();
            started.countDown();
            if (!release.await(3, TimeUnit.SECONDS)) throw new TimeoutException();
            return addresses(1);
        };
        try (Socket socket = new Socket()) {
            Future<String> cancelled = tasks.submit(() -> Dns.resolve(HOST, 2000, socket, lookup, System::nanoTime));
            if (!started.await(2, TimeUnit.SECONDS)) throw new AssertionError("Resolver not started");
            List<Future<String>> group = new ArrayList<>();
            for (int i = 0; i < 32; i++) group.add(tasks.submit(() -> Dns.resolve(HOST, 2000, null, lookup, System::nanoTime)));
            expect(null, Dns.resolve(HOST, 5, null, lookup, System::nanoTime));
            socket.close();
            expect(null, cancelled.get(1, TimeUnit.SECONDS));
            release.countDown();
            for (Future<String> result : group) expect(FIRST, result.get(2, TimeUnit.SECONDS));
            if (count.get() != 1) throw new AssertionError("Lookup repeated " + count.get() + " times");
        } finally { release.countDown(); }
    }

    private static void networkSwitch(ExecutorService tasks) throws Exception {
        Dns.clear();
        CountDownLatch started = new CountDownLatch(3);
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(3);
        Dns.Resolver slow = host -> {
            started.countDown();
            try { blocked.await(4, TimeUnit.SECONDS); }
            catch (InterruptedException stopped) { interrupted.countDown(); }
            return addresses(1);
        };
        try {
            List<Future<String>> waiting = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                String name = i + HOST;
                waiting.add(tasks.submit(() -> Dns.resolve(name, 2000, null, slow, System::nanoTime)));
            }
            if (!started.await(2, TimeUnit.SECONDS)) throw new AssertionError("Missing query");
            Dns.clear();
            expect(SECOND, Dns.resolve("0" + HOST, 1000, null, h -> addresses(2), System::nanoTime));
            for (Future<String> result : waiting) expect(null, result.get(1, TimeUnit.SECONDS));
            if (!interrupted.await(1, TimeUnit.SECONDS)) throw new AssertionError("Stale work was left running");
            expect(SECOND, Dns.resolve("0" + HOST, 1000, null,
                    h -> { throw new AssertionError("Cache was lost"); }, System::nanoTime));
        } finally { blocked.countDown(); }
    }

    public static void main(String[] args) throws Exception {
        ExecutorService tasks = Executors.newFixedThreadPool(10);
        try {
            lifetime();
            coalescing(tasks);
            networkSwitch(tasks);
        } finally {
            Dns.clear();
            tasks.shutdownNow();
        }
        if (!tasks.awaitTermination(2, TimeUnit.SECONDS)) throw new AssertionError("Stuck waiter");
        System.out.println("DNS coalescing, timeouts, age, cancellation and network switch OK");
    }
}
