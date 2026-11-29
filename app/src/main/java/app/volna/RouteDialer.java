package app.volna;

import android.os.SystemClock;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.Set;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

final class RouteDialer {
    private final String[] bases = Endpoints.standardBases();
    private final int offset = bases.length == 0 ? 0 : new SecureRandom().nextInt(bases.length);
    private static final class Routes {
        final long generation;
        final Map<Integer, String> preferred = new ConcurrentHashMap<>();
        final Map<String, Long> retryAt = new ConcurrentHashMap<>();

        Routes(long generation) { this.generation = generation; }
    }

    private volatile Routes routes;

    RouteDialer(long generation) { routes = new Routes(generation); }
    private final Set<RawWebSocket> opened = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    static int dcNum(int dc) { return dc == 203 ? 2 : dc; }

    RawWebSocket open(int dc, int timeout, long generation) throws Exception {
        Routes current = routes;
        if (current.generation != generation) throw new IOException("Сеть изменилась");
        int number = dcNum(dc);
        long deadline = SystemClock.elapsedRealtime() + timeout;
        String saved = current.preferred.get(number);
        if (saved != null) {
            RawWebSocket socket = connect(current, saved, number, deadline);
            if (socket != null) return socket;
        }
        for (int i = 0; i < bases.length; i++) {
            String host = "kws" + number + "." + bases[(offset + i) % bases.length];
            if (host.equals(saved)) continue;
            RawWebSocket socket = connect(current, host, number, deadline);
            if (socket != null) return socket;
        }
        throw new IOException("Стандартный маршрут недоступен в текущей сети");
    }

    private RawWebSocket connect(Routes current, String host, int dc, long deadline) throws IOException {
        long now = SystemClock.elapsedRealtime();
        if (current != routes || closed || Thread.currentThread().isInterrupted() || now >= deadline)
            throw new IOException("Поиск маршрута завершён");
        if (current.retryAt.getOrDefault(host, 0L) > now) return null;
        RawWebSocket socket;
        try {
            socket = RawWebSocket.cloudflare80(host, (int) Math.min(2200, deadline - now));
        } catch (Exception failure) {
            current.retryAt.put(host, now + 30000);
            return null;
        }
        opened.add(socket);
        if (closed || current != routes) {
            release(socket);
            socket.abort();
            throw new IOException("Подключение остановлено");
        }
        current.retryAt.remove(host);
        current.preferred.put(dc, host);
        return socket;
    }

    void networkChanged(long generation) {
        Dns.clear();
        routes = new Routes(generation);
    }

    void release(RawWebSocket socket) { opened.remove(socket); }

    void close() {
        closed = true;
        for (RawWebSocket socket : opened) socket.abort();
        opened.clear();
    }
}
