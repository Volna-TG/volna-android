package app.volna;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.Socket;
import java.util.function.LongSupplier;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class Dns {
    private static final long FRESH = TimeUnit.MINUTES.toNanos(5);
    private static final long STALE = TimeUnit.HOURS.toNanos(1);
    private static final ThreadPoolExecutor pool = new ThreadPoolExecutor(3, 3, 5, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(12), task -> {
                Thread thread = new Thread(task, "volna-dns");
                thread.setDaemon(true);
                return thread;
            });
    static { pool.allowCoreThreadTimeOut(true); }

    private static final class NetworkCache {
        final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();
        final ConcurrentHashMap<String, FutureTask<String>> resolving = new ConcurrentHashMap<>();
    }
    private static volatile NetworkCache cache = new NetworkCache();

    private static final class Entry {
        final String ip;
        final long created;

        Entry(String ip, long now) { this.ip = ip; created = now; }
    }

    interface Resolver { InetAddress[] lookup(String host) throws Exception; }

    static synchronized void clear() {
        NetworkCache previous = cache;
        cache = new NetworkCache();
        if (!previous.resolving.isEmpty()) {
            for (FutureTask<String> query : previous.resolving.values()) query.cancel(true);
            pool.purge();
        }
    }

    static String resolve(String host, int timeoutMs) {
        return resolve(host, timeoutMs, null);
    }

    static String resolve(String host, int timeoutMs, Socket connection) {
        return resolve(host, timeoutMs, connection, InetAddress::getAllByName, System::nanoTime);
    }

    static String resolve(String host, int timeoutMs, Socket connection, Resolver resolver, LongSupplier clock) {
        if (host == null || host.isEmpty() || timeoutMs <= 0 || connection != null && connection.isClosed()) return null;
        boolean numeric = true;
        for (int i = 0; i < host.length(); i++) {
            char ch = host.charAt(i);
            if (ch != '.' && (ch < '0' || ch > '9')) {
                numeric = false;
                break;
            }
        }
        if (numeric) return host;
        NetworkCache network = cache;
        Entry previous = network.entries.get(host);
        long age = previous == null ? Long.MAX_VALUE : clock.getAsLong() - previous.created;
        if (age < FRESH) return previous.ip;

        FutureTask<String> lookup = network.resolving.get(host);
        if (lookup != null && lookup.isDone()) {
            network.resolving.remove(host, lookup);
            lookup = null;
        }
        if (lookup == null) {
            FutureTask<String> candidate = new FutureTask<String>(() -> {
                Entry current = network.entries.get(host);
                if (current != null && clock.getAsLong() - current.created < FRESH) return current.ip;
                if (network != cache) return null;
                InetAddress[] addresses = resolver.lookup(host);
                if (addresses.length == 0) throw new java.net.UnknownHostException();
                InetAddress chosen = addresses[0];
                for (InetAddress address : addresses) {
                    if (address instanceof Inet4Address) { chosen = address; break; }
                }
                String ip = chosen.getHostAddress();
                network.entries.put(host, new Entry(ip, clock.getAsLong()));
                return ip;
            }) {
                @Override protected void done() { network.resolving.remove(host, this); }
            };
            lookup = network.resolving.putIfAbsent(host, candidate);
            if (lookup == null) {
                lookup = candidate;
                if (network != cache) { candidate.cancel(false); return null; }
                try { pool.execute(candidate); }
                catch (RejectedExecutionException busy) { candidate.cancel(false); }
            }
        }
        try {
            int wait = Math.min(2000, timeoutMs);
            if (connection == null) {
                String result = lookup.get(wait, TimeUnit.MILLISECONDS);
                return network == cache ? result : null;
            }
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(wait);
            while (!connection.isClosed()) {
                long left = deadline - System.nanoTime();
                if (left <= 0) break;
                try {
                    String result = lookup.get(Math.min(left, TimeUnit.MILLISECONDS.toNanos(200)), TimeUnit.NANOSECONDS);
                    return network == cache && !connection.isClosed() ? result : null;
                } catch (TimeoutException pending) {
                    if (left <= TimeUnit.MILLISECONDS.toNanos(200)) break;
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException | TimeoutException | java.util.concurrent.CancellationException unavailable) {
        }
        return network == cache && (connection == null || !connection.isClosed()) && previous != null
                && clock.getAsLong() - previous.created < STALE ? previous.ip : null;
    }
}
