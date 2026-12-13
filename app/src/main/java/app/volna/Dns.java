package app.volna;

import java.net.Inet4Address;
import java.net.InetAddress;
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
    private static final ThreadPoolExecutor pool = new ThreadPoolExecutor(3, 3, 10, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(12), task -> {
                Thread thread = new Thread(task, "dns");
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
        final long created = System.nanoTime();

        Entry(String ip) { this.ip = ip; }
    }

    static void clear() {
        cache = new NetworkCache();
    }

    static String resolve(String host, int timeoutMs) {
        if (host == null || host.isEmpty()) return null;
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
        long age = previous == null ? Long.MAX_VALUE : System.nanoTime() - previous.created;
        if (age < FRESH) return previous.ip;

        FutureTask<String> lookup = network.resolving.get(host);
        if (lookup == null) {
            FutureTask<String> candidate = new FutureTask<String>(() -> {
                Entry current = network.entries.get(host);
                if (current != null && System.nanoTime() - current.created < FRESH) return current.ip;
                InetAddress[] addresses = InetAddress.getAllByName(host);
                InetAddress chosen = addresses[0];
                for (InetAddress address : addresses) {
                    if (address instanceof Inet4Address) { chosen = address; break; }
                }
                String ip = chosen.getHostAddress();
                network.entries.put(host, new Entry(ip));
                return ip;
            }) {
                @Override protected void done() { network.resolving.remove(host, this); }
            };
            lookup = network.resolving.putIfAbsent(host, candidate);
            if (lookup == null) {
                lookup = candidate;
                try { pool.execute(candidate); }
                catch (RejectedExecutionException busy) { candidate.cancel(false); }
            }
        }
        try {
            return lookup.get(Math.min(2000, timeoutMs), TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException | TimeoutException | java.util.concurrent.CancellationException unavailable) {
            return age < STALE ? previous.ip : null;
        }
    }
}
