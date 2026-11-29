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
    private static final ThreadPoolExecutor pool = new ThreadPoolExecutor(3, 3, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(12), task -> {
                Thread thread = new Thread(task, "dns");
                thread.setDaemon(true);
                return thread;
            });
    private static volatile ConcurrentHashMap<String, Entry> cache = new ConcurrentHashMap<>();

    private static final class Entry {
        final String ip;
        final long created = System.nanoTime();

        Entry(String ip) { this.ip = ip; }
    }

    static void clear() {
        cache = new ConcurrentHashMap<>();
    }

    public static String resolve(String host) {
        if (host == null || host.isEmpty()) return null;
        if (host.matches("[0-9.]+")) return host;
        ConcurrentHashMap<String, Entry> entries = cache;
        Entry previous = entries.get(host);
        long age = previous == null ? Long.MAX_VALUE : System.nanoTime() - previous.created;
        if (age < FRESH) return previous.ip;

        FutureTask<String> lookup = new FutureTask<>(() -> {
            InetAddress[] addresses = InetAddress.getAllByName(host);
            for (InetAddress address : addresses) {
                if (address instanceof Inet4Address) return address.getHostAddress();
            }
            return addresses[0].getHostAddress();
        });
        try {
            pool.execute(lookup);
            String ip = lookup.get(2, TimeUnit.SECONDS);
            entries.put(host, new Entry(ip));
            return ip;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException | TimeoutException | RejectedExecutionException unavailable) {
            return age < STALE ? previous.ip : null;
        } finally {
            if (!lookup.isDone()) {
                lookup.cancel(true);
                pool.remove(lookup);
            }
        }
    }
}
