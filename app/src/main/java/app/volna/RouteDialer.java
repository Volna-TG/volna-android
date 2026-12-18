package app.volna;

import java.io.Closeable;
import java.io.IOException;
import java.net.Socket;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

final class RouteDialer implements AutoCloseable {
    private static final long SECOND_ATTEMPT_MS = 400;
    private static final long RETRY_MS = 30_000;
    private final RouteOptions options;
    private final int offset;
    private final ScheduledExecutorService scheduler;
    private final AtomicReference<Flight> racing = new AtomicReference<>();

    private static final class Routes {
        final long generation;
        final Map<Integer, String> preferred = new ConcurrentHashMap<>();
        final Map<Integer, Integer> startAt = new ConcurrentHashMap<>();
        final Map<String, Long> retryAt = new ConcurrentHashMap<>();
        final Set<Flight> opening = ConcurrentHashMap.newKeySet();

        Routes(long generation) { this.generation = generation; }

        void cancelPending() {
            for (Flight pending : opening) pending.close();
        }
    }

    static final class Probe implements AutoCloseable {
        private volatile boolean cancelled;
        private Closeable active;

        synchronized boolean attach(Closeable pending) {
            if (cancelled) return false;
            active = pending;
            return true;
        }

        boolean cancelled() { return cancelled; }

        @Override public void close() {
            Closeable pending;
            synchronized (this) {
                cancelled = true;
                pending = active;
                active = null;
            }
            if (pending != null) try { pending.close(); } catch (IOException ignored) { }
        }
    }

    private volatile Routes routes;
    private final Map<RawWebSocket, String> opened = new ConcurrentHashMap<>();
    private volatile boolean closed;

    RouteDialer(long generation, RouteOptions options, ScheduledExecutorService scheduler) {
        this.options = options;
        this.scheduler = scheduler;
        offset = options.bases.length < 2 ? 0 : ThreadLocalRandom.current().nextInt(options.bases.length);
        routes = new Routes(generation);
    }

    static int dcNum(int dc) { return dc == 203 ? 2 : dc; }

    boolean opening() { return !routes.opening.isEmpty(); }

    long nextProbeDelay() {
        Routes current = routes;
        long now = options.clock.getAsLong();
        long delay = RETRY_MS;
        for (String base : options.bases) {
            Long at = current.retryAt.get("kws2." + base);
            if (at == null || at - now <= 2000) return 2000;
            delay = Math.min(delay, at - now);
        }
        return delay;
    }

    RawWebSocket open(int dc, int timeout, long generation, LocalProxy proxy, Socket client) throws Exception {
        return open(dc, timeout, generation, proxy, client, null);
    }

    RawWebSocket openProbe(int timeout, long generation, Probe probe) throws Exception {
        return open(2, timeout, generation, null, null, probe);
    }

    private RawWebSocket open(int dc, int timeout, long generation, LocalProxy proxy, Socket client, Probe probe)
            throws Exception {
        Routes current = routes;
        if (closed || current.generation != generation) throw new IOException("Сеть изменилась");
        Flight call = new Flight(current, dcNum(dc), timeout);
        current.opening.add(call);
        try {
            if (proxy != null && !proxy.attachUpstream(client, call)) throw new IOException("Подключение отменено");
            if (probe != null && !probe.attach(call)) throw new IOException("Проверка отменена");
            return call.connect(proxy, client, probe);
        } finally {
            current.opening.remove(call);
            call.close();
        }
    }

    private final class Flight implements Closeable {
        private final Routes current;
        private final int dc;
        private final long deadline;
        private String preferred;
        private final int startAt;
        private int index = -1;
        private Socket first, extra;
        private String initialHost, redirect;
        private long initialStart;
        private boolean canFollow;
        private boolean cancelled;
        private RawWebSocket winner;
        private String selected;
        private ScheduledFuture<?> timer;

        Flight(Routes current, int dc, int timeout) {
            this.current = current;
            this.dc = dc;
            preferred = current.preferred.get(dc);
            startAt = current.startAt.getOrDefault(dc, offset);
            deadline = options.clock.getAsLong() + timeout;
        }

        private boolean active() {
            return !closed && current == routes && !cancelled && !Thread.currentThread().isInterrupted();
        }

        private String next(long now) {
            String[] bases = options.bases;
            if (index < 0) {
                index = 0;
                if (preferred != null && current.retryAt.getOrDefault(preferred, 0L) <= now) return preferred;
            }
            while (index < bases.length) {
                String host = "kws" + dc + "." + bases[(startAt + index++) % bases.length];
                if (!host.equals(preferred) && current.retryAt.getOrDefault(host, 0L) <= now) return host;
            }
            return null;
        }

        RawWebSocket connect(LocalProxy proxy, Socket client, Probe probe) throws Exception {
            synchronized (this) {
                if (active() && probe == null && scheduler != null && options.bases.length > 1 && racing.compareAndSet(null, this)) {
                    try {
                        timer = scheduler.schedule(() -> attempt(true), SECOND_ATTEMPT_MS, TimeUnit.MILLISECONDS);
                    } catch (RejectedExecutionException stopped) {
                        racing.compareAndSet(this, null);
                    }
                }
                canFollow = probe == null && timer == null;
            }
            while (attempt(false)) { }
            synchronized (this) {
                while (active() && winner == null && extra != null) {
                    long remaining = deadline - options.clock.getAsLong();
                    if (remaining <= 0) break;
                    wait(remaining);
                }
                if (!active() || winner == null) throw new IOException("Стандартный маршрут недоступен в текущей сети");
                RawWebSocket ws = winner;
                opened.put(ws, selected);
                if (!active() || proxy != null && !proxy.attachUpstream(client, ws::abort)
                        || probe != null && !probe.attach(ws::abort)) {
                    opened.remove(ws);
                    throw new IOException("Подключение остановлено");
                }
                if (probe == null) {
                    current.retryAt.remove(selected);
                    current.preferred.put(dc, selected);
                }
                winner = null;
                cancelled = true;
                return ws;
            }
        }

        private boolean attempt(boolean parallel) {
            Socket raw;
            String host;
            long now;
            synchronized (this) {
                now = options.clock.getAsLong();
                if (!active() || winner != null || now >= deadline || (host = next(now)) == null) return false;
                if (canFollow && !parallel) {
                    canFollow = false;
                    initialHost = host;
                    initialStart = now;
                }
                raw = new Socket();
                if (parallel) extra = raw; else first = raw;
            }
            RawWebSocket ws = null;
            try {
                ws = options.connector.open(raw, host, (int) Math.min(2200, deadline - now));
            } catch (Exception unavailable) {
                if (unavailable instanceof InterruptedException) Thread.currentThread().interrupt();
            } finally {
                synchronized (this) {
                    if (parallel) extra = null;
                    else {
                        first = null;
                        initialHost = null;
                    }
                    if (active() && winner == null) {
                        if (!parallel && redirect != null) {
                            ws = null;
                            preferred = redirect;
                            redirect = null;
                            index = -1;
                        } else if (ws != null) {
                            winner = ws;
                            selected = host;
                            closeSocket(parallel ? first : extra);
                        } else reject(current, host, dc);
                    }
                    if (ws == null || winner != ws) closeSocket(raw);
                    notifyAll();
                }
            }
            return ws == null && !parallel;
        }

        synchronized void follow(int targetDc, String host, long now) {
            if (dc != targetDc || initialHost == null || initialHost.equals(host) || redirect != null
                    || now - initialStart < SECOND_ATTEMPT_MS || !active() || first == null || first.isClosed()) return;
            redirect = host;
            closeSocket(first);
        }

        @Override public synchronized void close() {
            cancelled = true;
            if (timer != null) {
                timer.cancel(false);
                racing.compareAndSet(this, null);
            }
            closeSocket(first);
            closeSocket(extra);
            if (winner != null) winner.abort();
            notifyAll();
        }
    }

    private void reject(Routes current, String host, int dc) {
        current.preferred.remove(dc, host);
        current.retryAt.put(host, options.clock.getAsLong() + RETRY_MS);
        String base = host.substring(host.indexOf('.') + 1);
        for (int i = 0; i < options.bases.length; i++) {
            if (options.bases[i].equals(base)) {
                current.startAt.put(dc, (i + 1) % options.bases.length);
                break;
            }
        }
    }

    void noReply(RawWebSocket ws, int dc, long generation) {
        Routes current = routes;
        if (closed || current.generation != generation || options.bases.length < 2) return;
        String host = opened.get(ws);
        if (host != null) reject(current, host, dcNum(Math.abs(dc)));
    }

    void received(RawWebSocket ws, int dc, long generation) {
        Routes current = routes;
        if (closed || current.generation != generation) return;
        String host = opened.get(ws);
        if (host == null) return;
        int target = dcNum(Math.abs(dc));
        current.preferred.put(target, host);
        current.retryAt.remove(host);
        if (!current.opening.isEmpty()) {
            long now = options.clock.getAsLong();
            for (Flight pending : current.opening) pending.follow(target, host, now);
        }
    }

    void probeResult(RawWebSocket ws, boolean healthy, long generation) {
        Routes current = routes;
        String host = opened.get(ws);
        if (host == null || current.generation != generation) return;
        if (healthy) {
            current.retryAt.remove(host);
            current.preferred.put(2, host);
        } else reject(current, host, 2);
    }

    void networkChanged(long generation) {
        Dns.clear();
        Routes previous = routes;
        routes = new Routes(generation);
        previous.cancelPending();
    }

    private static void closeSocket(Socket socket) {
        if (socket != null) try { socket.close(); } catch (IOException ignored) { }
    }

    void release(RawWebSocket socket) { opened.remove(socket); }

    @Override public void close() {
        closed = true;
        routes.cancelPending();
        for (RawWebSocket socket : opened.keySet()) socket.abort();
        opened.clear();
    }
}
