package app.volna;

import java.io.IOException;
import java.net.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public final class RouteDialerTest {
    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private static RouteOptions options(RouteOptions.Connector connector) {
        return new RouteOptions(new String[]{"one.invalid","two.invalid","three.invalid"}, () -> null, h -> 2,
                () -> TimeUnit.NANOSECONDS.toMillis(System.nanoTime()), connector);
    }

    private static void connect(Socket raw, ServerSocket listener) throws IOException {
        raw.connect(new InetSocketAddress("127.0.0.1", listener.getLocalPort()), 1000);
        raw.setSoTimeout(2000);
    }

    private static void slowFirst(ScheduledThreadPoolExecutor timer) throws Exception {
        try (ServerSocket listener = ListenerPort.bindExact(0)) {
            listener.setSoTimeout(2500);
            List<String> order = new CopyOnWriteArrayList<>();
            AtomicInteger started = new AtomicInteger();
            AtomicReference<Socket> slow = new AtomicReference<>();
            RouteOptions options = options((raw, host, timeout) -> {
                order.add(host);
                connect(raw, listener);
                try (Socket peer = listener.accept()) {
                    if (started.incrementAndGet() == 1) {
                        slow.set(raw);
                        raw.getInputStream().read();
                        throw new IOException("Unexpected EOF");
                    }
                    return new RawWebSocket(raw);
                }
            });
            try (RouteDialer dialer = new RouteDialer(0, options, timer)) {
                RawWebSocket first = dialer.open(2, 4000, 0, null, null);
                require(slow.get().isClosed() && started.get() == 2, "Slow connection was left open");
                require(!order.get(0).equals(order.get(1)), "Duplicate request to the same endpoint");
                dialer.release(first);
                first.abort();
                RawWebSocket preferred = dialer.open(203, 4000, 0, null, null);
                require(order.size() == 3 && order.get(2).equals(order.get(1)), "Working route not reused");
                dialer.probeResult(preferred, false, 0);
                dialer.release(preferred);
                preferred.abort();
                RawWebSocket replacement = dialer.open(2, 4000, 0, null, null);
                require(order.size() == 4 && !order.get(3).equals(order.get(2)), "Failed probe preferred again");
                dialer.release(replacement);
                replacement.abort();
                require(timer.getQueue().isEmpty(), "Delayed attempt remained scheduled");
            }
        }
    }

    private static void networkSwitch(ScheduledThreadPoolExecutor timer) throws Exception {
        try (ServerSocket listener = ListenerPort.bindExact(0)) {
            listener.setSoTimeout(3000);
            AtomicInteger started = new AtomicInteger();
            CountDownLatch waiting = new CountDownLatch(3);
            CountDownLatch released = new CountDownLatch(3);
            RouteOptions options = options((raw, host, timeout) -> {
                connect(raw, listener);
                try (Socket peer = listener.accept()) {
                    if (started.incrementAndGet() <= 3) {
                        waiting.countDown();
                        try {
                            raw.getInputStream().read();
                            throw new IOException("Unexpected EOF");
                        } finally {
                            if (raw.isClosed()) released.countDown();
                        }
                    }
                    return new RawWebSocket(raw);
                }
            });
            ExecutorService tasks = Executors.newFixedThreadPool(2);
            try (RouteDialer dialer = new RouteDialer(5, options, timer)) {
                Callable<Boolean> open = () -> {
                    try {
                        dialer.open(1, 4000, 5, null, null);
                        return false;
                    } catch (IOException stopped) { return true; }
                };
                Future<Boolean> first = tasks.submit(open);
                Future<Boolean> other = tasks.submit(open);
                require(waiting.await(1500, TimeUnit.MILLISECONDS), "No delayed attempt");
                require(started.get() == 3, "Too many simultaneous attempts");
                dialer.networkChanged(6);
                require(released.await(900, TimeUnit.MILLISECONDS), "Stale connection not cancelled");
                require(first.get(1, TimeUnit.SECONDS) && other.get(1, TimeUnit.SECONDS), "Stale win");
                require(!dialer.opening(), "Old network marked busy");
                RawWebSocket active = dialer.open(1, 3000, 6, null, null);
                require(started.get() == 4, "Unexpected retries on new network");
                dialer.release(active);
                active.abort();
            } finally { tasks.shutdownNow(); }
        }
    }

    private static void followConfirmedRoute() throws Exception {
        AtomicLong clock = new AtomicLong(1000);
        CountDownLatch waiting = new CountDownLatch(2);
        AtomicReference<Socket> stalled = new AtomicReference<>(), unrelated = new AtomicReference<>();
        AtomicInteger dials = new AtomicInteger();
        List<String> order = new CopyOnWriteArrayList<>();
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try (ServerSocket listener = ListenerPort.bindExact(0)) {
            RouteOptions options = new RouteOptions(new String[]{"one.invalid","two.invalid"}, () -> null,
                h -> 2, clock::get, (raw, host, timeout) -> {
                    int call = dials.incrementAndGet();
                    if (host.startsWith("kws2.")) order.add(host);
                    if (call == 3) throw new IOException("First address unavailable");
                    Socket peer;
                    synchronized (listener) {
                        connect(raw, listener);
                        peer = listener.accept();
                    }
                    try (Socket accepted = peer) {
                        if (call <= 2) {
                            (host.startsWith("kws2.") ? stalled : unrelated).set(raw);
                            waiting.countDown();
                            raw.getInputStream().read();
                            throw new IOException("Unexpected EOF");
                        }
                        return new RawWebSocket(raw);
                    }
                });
            try (RouteDialer dialer = new RouteDialer(4, options, null)) {
                Future<RawWebSocket> slow = workers.submit(() -> dialer.open(2, 4000, 4, null, null));
                Future<RawWebSocket> different = workers.submit(() -> dialer.open(1, 4000, 4, null, null));
                require(waiting.await(1, TimeUnit.SECONDS), "Missing initial sockets");
                RawWebSocket ready = dialer.open(203, 4000, 4, null, null);
                clock.set(1399);
                dialer.received(ready, -203, 4);
                require(!stalled.get().isClosed(), "Healthy attempt cut short");
                clock.set(1500);
                dialer.received(ready, 2, 3);
                require(!stalled.get().isClosed(), "Stale generation rerouted a fresh connection");
                dialer.received(ready, -203, 4);
                RawWebSocket moved = slow.get(1, TimeUnit.SECONDS);
                require(stalled.get().isClosed() && !unrelated.get().isClosed(), "Wrong sockets cancelled");
                require(order.size() == 4 && order.get(2).equals(order.get(3)), "Did not follow working endpoint");
                require(!order.get(0).equals(order.get(2)), "Retry returned to the stalled address");
                dialer.release(moved);
                moved.abort();
                dialer.release(ready);
                ready.abort();
                dialer.networkChanged(5);
                try {
                    different.get(1, TimeUnit.SECONDS);
                    throw new AssertionError("Unexpected win after network change");
                } catch (ExecutionException stopped) {
                    require(stopped.getCause() instanceof IOException, "Wrong cancellation");
                }
            }
        } finally { workers.shutdownNow(); }
    }

    private static void cooldown() throws Exception {
        AtomicLong time = new AtomicLong(1000);
        List<String> requests = new ArrayList<>();
        RouteOptions options = new RouteOptions(new String[]{"a.invalid","b.invalid"}, () -> null, host -> 2,
            time::get, (raw, host, timeout) -> {
                requests.add(host);
                throw new IOException("unavailable");
            });
        try (RouteDialer dialer = new RouteDialer(0, options, null)) {
            require(dialer.nextProbeDelay() == 2000, "Unused routes delayed");
            for (int i = 0; i < 4; i++) {
                if (i == 1) {
                    time.addAndGet(14000);
                    require(dialer.nextProbeDelay() == 16000, "Cooldown did not drop as time passed");
                }
                if (i == 2) time.addAndGet(16000);
                if (i == 3) {
                    dialer.networkChanged(1);
                    require(dialer.nextProbeDelay() == 2000, "New network inherited cooldown");
                }
                try {
                    dialer.open(2, 3000, i == 3 ? 1 : 0, null, null);
                    throw new AssertionError("Unexpected success");
                } catch (IOException expected) { }
                require(requests.size() == new int[]{2,2,4,6}[i], "Wrong cooldown");
                if (i != 1) require(dialer.nextProbeDelay() == 30000, "Failed routes retried prematurely");
            }
        }
    }

    public static void main(String[] args) throws Exception {
        ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1);
        timer.setRemoveOnCancelPolicy(true);
        try {
            slowFirst(timer);
            networkSwitch(timer);
            followConfirmedRoute();
            cooldown();
        } finally { timer.shutdownNow(); }
        require(timer.awaitTermination(1, TimeUnit.SECONDS), "Timer thread leaked");
        System.out.println("Standard slow route, preference, cancellation and cooldown OK");
    }
}
