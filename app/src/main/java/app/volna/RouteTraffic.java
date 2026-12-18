package app.volna;

import java.util.ArrayList;

final class RouteTraffic {
    private static final long ACTIVE_MS = 40_000;
    private final ArrayList<Flow> active = new ArrayList<>();
    private volatile long lastReceived;
    private long lostReply;

    final class Flow implements AutoCloseable {
        private volatile long pending;
        private volatile boolean open = true;
        private volatile boolean outputClosed;

        boolean sending(long now) {
            if (!open || pending != 0) return false;
            synchronized (RouteTraffic.this) {
                if (!open || pending != 0) return false;
                pending = now;
                return true;
            }
        }

        boolean received(long now) {
            if (!open) return false;
            long previous = lastReceived;
            if (pending == 0 && previous != 0 && now >= previous && now - previous < 250) return false;
            synchronized (RouteTraffic.this) {
                if (!open) return false;
                boolean report = pending != 0 || lastReceived == 0 || now - lastReceived >= ACTIVE_MS;
                if (now >= pending) pending = 0;
                if (now >= lostReply) lostReply = 0;
                if (now > lastReceived) lastReceived = now;
                return report;
            }
        }

        void outputClosed() { outputClosed = true; }

        @Override public void close() {
            synchronized (RouteTraffic.this) {
                if (!open) return;
                open = false;
                if (!outputClosed && pending > lastReceived && (lostReply == 0 || pending < lostReply)) lostReply = pending;
                active.remove(this);
            }
        }
    }

    synchronized Flow open() {
        Flow flow = new Flow();
        active.add(flow);
        return flow;
    }

    static final class Snapshot {
        final long receivedAt, pendingSince;

        Snapshot(long receivedAt, long pendingSince) {
            this.receivedAt = receivedAt;
            this.pendingSince = pendingSince;
        }
    }

    synchronized Snapshot snapshot() {
        long first = lostReply;
        for (int i = 0; i < active.size(); i++) {
            long pending = active.get(i).pending;
            if (pending != 0 && (first == 0 || pending < first)) first = pending;
        }
        return new Snapshot(lastReceived, first);
    }

    synchronized void clearThrough(long observed) {
        if (lostReply <= observed) lostReply = 0;
        for (int i = 0; i < active.size(); i++) {
            Flow flow = active.get(i);
            if (flow.pending <= observed) flow.pending = 0;
        }
    }

    synchronized void reset() {
        for (int i = 0; i < active.size(); i++) active.get(i).open = false;
        active.clear();
        lastReceived = lostReply = 0;
    }
}
