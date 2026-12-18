package app.volna;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

public final class RouteTrafficTest {
    private static void expect(RouteTraffic traffic, long received, long pending) {
        RouteTraffic.Snapshot state = traffic.snapshot();
        if (state.receivedAt != received || state.pendingSince != pending)
            throw new AssertionError(state.receivedAt + "/" + state.pendingSince + " expected " + received + "/" + pending);
    }

    private static void independentReplies() {
        RouteTraffic traffic = new RouteTraffic();
        try (RouteTraffic.Flow a = traffic.open(); RouteTraffic.Flow b = traffic.open()) {
            if (!a.sending(1010) || a.sending(1011) || !b.sending(1012)) throw new AssertionError();
            expect(traffic, 0, 1010);
            b.received(1020);
            expect(traffic, 1020, 1010);
            a.received(1030);
            expect(traffic, 1030, 0);
            a.sending(1040);
            b.sending(1050);
            traffic.clearThrough(1045);
            expect(traffic, 1030, 1050);
            b.received(1060);
            a.sending(1070);
            a.received(1069);
            expect(traffic, 1069, 1070);
            a.received(1100);
            expect(traffic, 1100, 0);
            a.sending(1200);
            a.outputClosed();
            b.sending(1210);
        }
        expect(traffic, 1100, 1210);
        traffic.clearThrough(1300);
        expect(traffic, 1100, 0);
        try (RouteTraffic.Flow old = traffic.open()) {
            old.sending(1500);
            traffic.reset();
            if (old.received(1600) || old.sending(1700)) throw new AssertionError("Previous network revived");
            expect(traffic, 0, 0);
        }
        try (RouteTraffic.Flow current = traffic.open()) {
            current.sending(1800);
            current.outputClosed();
        }
        expect(traffic, 0, 0);
    }

    private static void concurrentReplies() throws Exception {
        RouteTraffic traffic = new RouteTraffic();
        ExecutorService workers = Executors.newFixedThreadPool(8);
        List<Future<?>> running = new ArrayList<>();
        try {
            for (int id = 0; id < 40; id++) {
                int offset = id * 100000;
                running.add(workers.submit(() -> {
                    try (RouteTraffic.Flow flow = traffic.open()) {
                        for (int i = 1; i <= 20000; i++) {
                            int sent = offset + 2 * i;
                            if (!flow.sending(sent) || !flow.received(sent + 1)) throw new AssertionError("Missing signal");
                        }
                    }
                }));
            }
            for (Future<?> task : running) task.get(12, TimeUnit.SECONDS);
            expect(traffic, 3940001, 0);
        } finally { workers.shutdownNow(); }
    }

    public static void main(String[] args) throws Exception {
        independentReplies();
        concurrentReplies();
        System.out.println("Independent connection replies, stale callbacks, graceful and abrupt disconnects OK");
    }
}
