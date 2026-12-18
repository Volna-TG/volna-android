package app.volna;

import static app.volna.StandardRouteTest.*;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class IdleProxyBench {
    private static long[] workers() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.isAlive() && t.getName().startsWith("volna-local-"))
                .mapToLong(Thread::getId).sorted().toArray();
    }

    private static long cpu(ThreadMXBean bean, long[] ids) {
        long total = 0;
        for (long id : ids) {
            long spent = bean.getThreadCpuTime(id);
            if (spent < 0) throw new AssertionError("Missing proxy worker");
            total += spent;
        }
        return total;
    }

    public static void main(String[] args) throws Exception {
        int seconds = args.length == 0 ? 60 : Integer.parseInt(args[0]);
        int count = args.length < 2 ? 8 : Integer.parseInt(args[1]);
        require(seconds >= 1 && count >= 1 && count <= 32, "Invalid idle duration or connection count");
        ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        bean.setThreadCpuTimeEnabled(true);
        AtomicInteger transitions = new AtomicInteger();
        AtomicInteger dials = new AtomicInteger();
        TgWebEngine engine = new TgWebEngine();
        engine.setFirstTrafficListener(transitions::incrementAndGet);
        List<StandardStress.Session> active = new ArrayList<>();
        try (ServerSocket backend = ListenerPort.bindExact(0)) {
            RouteOptions.Connector open = websocket(backend);
            try (LocalProxy proxy = startProxy(engine, options((socket, name, timeout) -> {
                dials.incrementAndGet();
                return open.open(socket, name, timeout);
            }))) {
                try (Peer check = new Peer(backend)) { answerProbe(check, true); }
                await(engine::isRouteReady, "Missing status");
                for (int i = 0; i < count; i++) {
                    StandardStress.Session session = new StandardStress.Session(proxy, backend, 8273 + i);
                    active.add(session);
                    session.transfer(1);
                }
                await(() -> transitions.get() == 1, "Missing first traffic");
                Thread.sleep(500);
                long[] ids = workers();
                require(ids.length == 2 * count + 1, "Unexpected worker count");
                int initial = dials.get();
                long first = cpu(bean, ids);
                long at = System.nanoTime();
                TimeUnit.SECONDS.sleep(seconds);
                long elapsed = System.nanoTime() - at;
                long used = cpu(bean, ids) - first;
                require(java.util.Arrays.equals(workers(), ids), "Recreated idle workers");
                require(dials.get() == initial, "Idle reconnect");
                require(transitions.get() == 1 && engine.isRouteReady(), "Lost status");
                long before = System.nanoTime();
                for (StandardStress.Session session : active) session.transfer(1);
                double resume = (System.nanoTime() - before) / 1e6;
                if (seconds >= 40) await(() -> transitions.get() == 2, "Missing activation after idle");
                System.out.printf(Locale.ROOT, "idle_seconds=%.2f sessions=%d local_worker_threads=%d worker_cpu_ms=%.6f extra_dials=%d verified_resume_ms=%.3f%n",
                        elapsed / 1e9, count, ids.length, used / 1e6, dials.get() - initial, resume);
            }
        } finally {
            engine.stop();
            for (StandardStress.Session session : active) session.close();
        }
        await(() -> workers().length == 0, "Proxy worker survived shutdown");
    }
}
