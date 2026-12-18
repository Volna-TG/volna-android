package app.volna;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

public final class TgWebEngine {
    private static final int HANDSHAKE_LEN = 64;
    private static final int READ_BUFFER = LocalProxy.INITIAL_BUFFER;
    private static final long FIRST_REPLY_MS = 9_000;
    private static final SecureRandom RNG = new SecureRandom();

    private volatile boolean running = false;
    private ScheduledThreadPoolExecutor executor;
    private ScheduledFuture<?> pendingProbe;
    private ReplyWatch replyWatch;
    private RouteDialer.Probe activeProbe;
    private OnRouteState routeStateListener;
    private Runnable firstTrafficListener;

    void setFirstTrafficListener(Runnable listener) { firstTrafficListener = listener; }
    private RouteOptions options;
    private RouteDialer dialer;
    private final Set<Socket> remoteSockets = ConcurrentHashMap.newKeySet();
    private final Object routeLock = new Object();
    private volatile long routeGeneration;
    private volatile boolean routeProbeAllowed = true;
    private volatile boolean routeReady = false;
    private long probingGeneration = -1;
    private volatile long lastTraffic;

    public interface OnRouteState {
        void onRouteState(boolean ready, String error, long generation);
    }

    public void setRouteStateListener(OnRouteState listener) {
        this.routeStateListener = listener;
    }

    public synchronized void start(RouteOptions selectedOptions) throws Exception {
        if (running) return;
        NativeCrypto.initialize();
        options = selectedOptions;
        routeReady = false;
        ScheduledThreadPoolExecutor pool = new ScheduledThreadPoolExecutor(2, task -> {
            Thread thread = new Thread(task, "tg-route-probe");
            thread.setDaemon(true);
            return thread;
        });
        pool.setRemoveOnCancelPolicy(true);
        pool.setKeepAliveTime(5, TimeUnit.SECONDS);
        pool.allowCoreThreadTimeOut(true);
        synchronized (routeLock) {
            executor = pool;
            dialer = new RouteDialer(routeGeneration, options, pool);
            running = true;
            scheduleProbe(350);
        }
    }

    public synchronized void stop() {
        synchronized (routeLock) {
            running = false;
            routeReady = false;
            routeGeneration++;
            lastTraffic = 0;
            cancelProbe();
            if (executor != null) executor.shutdownNow();
            executor = null;
        }
        if (dialer != null) dialer.close();
        for (Socket s : remoteSockets) closeQuiet(s);
        remoteSockets.clear();
    }

    public boolean isRunning() { return running; }
    public boolean isRouteReady() { return routeReady; }

    long routeGeneration() { return routeGeneration; }

    void resetTraffic() {
        synchronized (routeLock) {
            lastTraffic = 0;
            cancelReplyWatch();
        }
    }

    long lastTraffic() { return lastTraffic; }

    void retryProbe() { scheduleProbe(0); }

    long nextProbeDelay() { return dialer.nextProbeDelay(); }

    private boolean recentTraffic() {
        return lastTraffic != 0 && options.clock.getAsLong() - lastTraffic < 40_000;
    }

    private final class ReplyWatch implements Runnable {
        int clients;
        ScheduledFuture<?> timer;

        @Override public void run() {
            synchronized (routeLock) {
                if (replyWatch != this) return;
                replyWatch = null;
                if (clients > 0) scheduleProbe(0);
            }
        }

        void leave() {
            synchronized (routeLock) {
                if (replyWatch == this && --clients == 0) cancelReplyWatch();
            }
        }
    }

    private ReplyWatch watchFirstReply(long generation) {
        if (!routeReady || recentTraffic()) return null;
        synchronized (routeLock) {
            if (!running || generation != routeGeneration || !routeReady || !routeProbeAllowed
                    || pendingProbe != null || probingGeneration == generation || recentTraffic()) return null;
            if (replyWatch == null) {
                replyWatch = new ReplyWatch();
                replyWatch.timer = executor.schedule(replyWatch, FIRST_REPLY_MS, TimeUnit.MILLISECONDS);
            }
            replyWatch.clients++;
            return replyWatch;
        }
    }

    private void cancelReplyWatch() {
        if (replyWatch != null) replyWatch.timer.cancel(false);
        replyWatch = null;
    }

    private void cancelProbe() {
        cancelReplyWatch();
        if (pendingProbe != null) pendingProbe.cancel(false);
        pendingProbe = null;
        if (activeProbe != null) activeProbe.close();
        activeProbe = null;
    }

    private void scheduleProbe(long delay) {
        synchronized (routeLock) {
            if (!running || !routeProbeAllowed || options.vpnNetwork.get() != null ||
                    probingGeneration == routeGeneration || pendingProbe != null || recentTraffic()) return;
            long generation = routeGeneration;
            cancelReplyWatch();
            try {
                pendingProbe = executor.schedule(() -> probeRoute(generation), delay, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException stopped) { }
        }
    }

    private void probeRoute(long generation) {
        RouteDialer routes;
        RouteDialer.Probe probe;
        synchronized (routeLock) {
            if (!running || generation != routeGeneration) return;
            pendingProbe = null;
            if (!routeProbeAllowed || options.vpnNetwork.get() != null || recentTraffic()) return;
            routes = dialer;
            if (routes.opening()) {
                scheduleProbe(2000);
                return;
            }
            probingGeneration = generation;
            activeProbe = probe = new RouteDialer.Probe();
        }
        boolean healthy = false;
        try {
            healthy = verifyTelegram(options, routes, probe, generation, 10_000, probe::cancelled);
        } finally {
            synchronized (routeLock) {
                if (activeProbe == probe) activeProbe = null;
                if (probingGeneration == generation) probingGeneration = -1;
                if (!probe.cancelled() && running && generation == routeGeneration && !recentTraffic()) {
                    if (healthy) markRouteReady(generation);
                    else markRouteError("Telegram не ответил по стандартному маршруту.", generation);
                }
            }
            probe.close();
        }
    }

    void networkChanged(boolean direct) {
        synchronized (routeLock) {
            routeGeneration++;
            cancelProbe();
            routeProbeAllowed = !direct;
            routeReady = false;
            lastTraffic = 0;
            RouteDialer routes = dialer;
            if (routes != null) routes.networkChanged(routeGeneration);
        }
        if (!direct) scheduleProbe(250);
    }

    private void recordTraffic(long generation) {
        if (!running || generation != routeGeneration) return;
        long now = options.clock.getAsLong();
        long previous = lastTraffic;
        if (previous != 0 && now - previous < 250 && (routeReady || !routeProbeAllowed)) return;
        synchronized (routeLock) {
            if (!running || generation != routeGeneration || now < lastTraffic) return;
            boolean becameActive = lastTraffic == 0 || now - lastTraffic >= 40_000;
            lastTraffic = now;
            if (!routeReady && routeProbeAllowed) markRouteReady(generation);
            if (becameActive) {
                cancelProbe();
                if (firstTrafficListener != null) firstTrafficListener.run();
            }
        }
    }

    private void markRouteReady(long generation) {
        synchronized (routeLock) {
            if (!running || generation != routeGeneration) return;
            if (routeReady) return;
            routeReady = true;
            OnRouteState listener = routeStateListener;
            if (listener != null) listener.onRouteState(true, "", generation);
        }
    }

    private void markRouteError(String message, long generation) {
        synchronized (routeLock) {
            if (!running || generation != routeGeneration || recentTraffic()) return;
            routeReady = false;
            OnRouteState listener = routeStateListener;
            if (listener != null) listener.onRouteState(false, message, generation);
        }
    }

    void handleClient(LocalProxy proxy, Socket client, byte[] password) throws Exception {
        client.setSoTimeout(5000);
        SocksRequest request = SocksRequest.authenticate(proxy, client, password);
        if (request == null) return;
        String host = request.host();
        int dc = options.identify.applyAsInt(host);
        if (dc == 0 || (request.port != 443 && request.port != 80 && request.port != 5222)) {
            proxy.record(client, LocalProxy.Step.UNSUPPORTED);
            request.reply(2);
            return;
        }

        long generation = routeGeneration;
        RouteOptions.Network vpn = options.vpnNetwork.get();
        if (vpn != null) {
            bridgeDirect(proxy, client, request, host, vpn, generation);
            return;
        }
        client.setSoTimeout(0);
        RawWebSocket ws;
        RouteDialer routes = dialer;
        try { ws = routes.open(Math.abs(dc), 16_000, generation, proxy, client); }
        catch (Exception failure) {
            if (client.isClosed() || !running || generation != routeGeneration) return;
            markRouteError("Стандартный маршрут недоступен в текущей сети.", generation);
            proxy.record(client, LocalProxy.Step.FAILED);
            request.reply(4);
            return;
        }
        byte[] incoming = new byte[HANDSHAKE_LEN];
        byte[] relay = null;
        try {
            request.reply(0);
            proxy.record(client, LocalProxy.Step.HANDSHAKE);
            client.setSoTimeout(7000);
            new java.io.DataInputStream(client.getInputStream()).readFully(incoming);
            try (NativeCrypto.Stream clientDecrypt = NativeCrypto.handshakeStream(incoming, false)) {
                byte[] clear = clientDecrypt.update(incoming);
                int tag = (clear[56] & 255) | ((clear[57] & 255) << 8)
                        | ((clear[58] & 255) << 16) | (clear[59] << 24);
                Arrays.fill(clear, (byte) 0);
                if (tag != 0xefefefef && tag != 0xeeeeeeee && tag != 0xdddddddd) return;
                client.setSoTimeout(0);
                relay = generateRelayInit(tag, dc);
                try (NativeCrypto.Stream clientEncrypt = NativeCrypto.handshakeStream(incoming, true);
                     NativeCrypto.Stream telegramEncrypt = NativeCrypto.handshakeStream(relay, false);
                     NativeCrypto.Stream telegramDecrypt = NativeCrypto.handshakeStream(relay, true)) {
                    NativeCrypto.encryptHandshakeTail(telegramEncrypt, relay);
                    ws.send(relay);
                    proxy.record(client, LocalProxy.Step.FORWARDED);
                    Arrays.fill(incoming, (byte) 0);
                    Arrays.fill(relay, (byte) 0);
                    CryptoContext crypto = new CryptoContext(clientDecrypt, clientEncrypt, telegramEncrypt, telegramDecrypt);
                    bridge(proxy, client, ws, crypto, new TgWebMsgSplitter(tag), generation, dc);
                }
            }
        } finally {
            Arrays.fill(incoming, (byte) 0);
            if (relay != null) Arrays.fill(relay, (byte) 0);
            ws.abort();
            routes.release(ws);
        }
    }

    private void bridgeDirect(LocalProxy proxy, Socket client, SocksRequest request, String host,
                              RouteOptions.Network vpn, long generation) throws Exception {
        Socket remote = new Socket();
        remoteSockets.add(remote);
        try {
            if (!running || !proxy.attachUpstream(client, remote)) return;
            vpn.bindSocket(remote);
            remote.connect(new InetSocketAddress(host, request.port), 4000);
            remote.setTcpNoDelay(true);
            remote.setKeepAlive(true);
            request.reply(0);
            proxy.record(client, LocalProxy.Step.FORWARDED);
            client.setSoTimeout(0);
            proxy.forward(client, remote.getInputStream(), remote.getOutputStream(), remote::close,
                    remote, null, () -> recordTraffic(generation));
        } finally {
            remoteSockets.remove(remote);
            closeQuiet(remote);
            closeQuiet(client);
        }
    }

    static boolean probeTelegram(RouteOptions options, BooleanSupplier cancelled) {
        try (RouteDialer dialer = new RouteDialer(0, options, null);
             RouteDialer.Probe probe = new RouteDialer.Probe()) {
            NativeCrypto.initialize();
            return verifyTelegram(options, dialer, probe, 0, 6500, cancelled);
        } catch (Exception | LinkageError unavailable) { return false; }
    }

    private static boolean verifyTelegram(RouteOptions options, RouteDialer routes, RouteDialer.Probe probe,
                                          long generation, int timeout, BooleanSupplier cancelled) {
        long deadline = options.clock.getAsLong() + timeout;
        for (int attempt = 0; attempt < Math.min(2, options.bases.length); attempt++) {
            int remaining = (int) (deadline - options.clock.getAsLong());
            if (remaining <= 0 || cancelled.getAsBoolean()) return false;
            RawWebSocket ws = null;
            boolean healthy = false;
            try {
                ws = routes.openProbe(remaining, generation, probe);
                remaining = (int) (deadline - options.clock.getAsLong());
                if (remaining <= 0 || cancelled.getAsBoolean()) return false;
                healthy = exchangeProbe(ws, Math.min(3700, remaining));
            } catch (Exception | LinkageError unavailable) {
                if (ws == null || Thread.currentThread().isInterrupted()) return false;
            } finally {
                if (ws != null) {
                    if (!cancelled.getAsBoolean()) routes.probeResult(ws, healthy, generation);
                    routes.release(ws);
                    ws.abort();
                }
            }
            if (healthy) return !cancelled.getAsBoolean();
        }
        return false;
    }

    private static boolean exchangeProbe(RawWebSocket ws, int timeout) throws IOException {
        ws.setReadDeadline(timeout);
        byte[] init = generateRelayInit(0xefefefef, 2);
        TelegramProbe probe = new TelegramProbe();
        try (NativeCrypto.Stream up = NativeCrypto.handshakeStream(init, false);
             NativeCrypto.Stream down = NativeCrypto.handshakeStream(init, true)) {
            NativeCrypto.encryptHandshakeTail(up, init);
            ws.send(init);
            Arrays.fill(init, (byte) 0);
            ws.send(up.update(probe.request()));
            TelegramProbe.Reply response = probe.reply();
            byte[] packet = new byte[response.remaining(Integer.MAX_VALUE)];
            while (!response.complete()) {
                int received = ws.read(packet);
                if (received < 0) return false;
                int take = response.remaining(received);
                byte[] decoded = down.update(take == packet.length ? packet : Arrays.copyOf(packet, take));
                response.append(decoded, decoded.length);
            }
            return response.valid();
        } finally { Arrays.fill(init, (byte) 0); }
    }

    private void bridge(LocalProxy proxy, Socket client, RawWebSocket ws, CryptoContext crypto,
                        TgWebMsgSplitter splitter, long generation, int dc) {
        AtomicBoolean done = new AtomicBoolean(false);
        AtomicBoolean clientEnded = new AtomicBoolean(false);
        AtomicBoolean requestSent = new AtomicBoolean(false);
        InputStream in;
        OutputStream out;
        try {
            in = client.getInputStream();
            out = client.getOutputStream();
        } catch (IOException e) {
            return;
        }

        java.util.concurrent.FutureTask<Void> upload = new java.util.concurrent.FutureTask<>(() -> {
            byte[] buf = new byte[READ_BUFFER];
            TgWebMsgSplitter.Sink send = ws::writeFragment;
            ReplyWatch watch = null;
            try {
                while (!done.get()) {
                    int n;
                    try {
                        n = in.read(buf);
                    } catch (IOException clientReadError) {
                        clientEnded.set(true);
                        break;
                    }
                    if (n <= 0) {
                        clientEnded.set(true);
                        break;
                    }
                    boolean completed = splitter.transcode(crypto.clientDecrypt, crypto.telegramEncrypt, buf, n, send);
                    boolean first = completed && !requestSent.get();
                    if (first) requestSent.set(true);
                    ws.flush();
                    if (first) watch = watchFirstReply(generation);
                    buf = LocalProxy.growBuffer(buf, n);
                }
                if (clientEnded.get() && !done.get()) {
                    splitter.finish(send);
                    ws.flush();
                }
            } catch (Exception failed) {
                if (!clientEnded.get() && !done.get() && !client.isClosed() && generation == routeGeneration)
                    scheduleProbe(250);
            } finally {
                if (watch != null) watch.leave();
                done.set(true);
                ws.abort();
            }
        }, null);
        proxy.upload(upload);

        boolean received = false;
        try {
            byte[] buffer = new byte[READ_BUFFER];
            while (!done.get()) {
                int length = ws.read(buffer);
                if (length < 0) break;
                NativeCrypto.transcodeBuffer(crypto.telegramDecrypt, crypto.clientEncrypt, buffer, length, null);
                if (!received) {
                    received = true;
                    if (generation == routeGeneration) dialer.received(ws, dc, generation);
                }
                out.write(buffer, 0, length);
                recordTraffic(generation);
                buffer = LocalProxy.growBuffer(buffer, length);
            }
        } catch (IOException closed) {
        } finally {
            done.set(true);
            boolean verify = !received && requestSent.get() && !clientEnded.get() && !client.isClosed();
            if (verify && running && generation == routeGeneration) {
                dialer.noReply(ws, dc, generation);
                scheduleProbe(250);
            }
            closeQuiet(client);
            ws.abort();
            LocalProxy.awaitUpload(upload);
        }
    }

    private static final class CryptoContext {
        final NativeCrypto.Stream clientDecrypt;
        final NativeCrypto.Stream clientEncrypt;
        final NativeCrypto.Stream telegramEncrypt;
        final NativeCrypto.Stream telegramDecrypt;

        CryptoContext(NativeCrypto.Stream clientDecrypt, NativeCrypto.Stream clientEncrypt,
                      NativeCrypto.Stream telegramEncrypt, NativeCrypto.Stream telegramDecrypt) {
            this.clientDecrypt = clientDecrypt;
            this.clientEncrypt = clientEncrypt;
            this.telegramEncrypt = telegramEncrypt;
            this.telegramDecrypt = telegramDecrypt;
        }
    }

    static boolean validRelayPrefix(byte[] packet) {
        if (packet.length < 8 || (packet[0] & 255) == 0xef
                || (packet[4] | packet[5] | packet[6] | packet[7]) == 0) return false;
        int prefix = (packet[0] << 24) | ((packet[1] & 255) << 16)
                | ((packet[2] & 255) << 8) | (packet[3] & 255);
        switch (prefix) {
            case ('H' << 24) | ('E' << 16) | ('A' << 8) | 'D':
            case ('P' << 24) | ('O' << 16) | ('S' << 8) | 'T':
            case ('G' << 24) | ('E' << 16) | ('T' << 8) | ' ':
            case ('O' << 24) | ('P' << 16) | ('T' << 8) | 'I':
            case 0xeeeeeeee:
            case 0xdddddddd:
            case 0x16030102:
                return false;
            default:
                return true;
        }
    }

    private static byte[] generateRelayInit(int tag, int dcIndex) {
        byte[] raw = new byte[HANDSHAKE_LEN];
        do { RNG.nextBytes(raw); } while (!validRelayPrefix(raw));
        for (int i = 0; i < 4; i++) raw[56 + i] = (byte) (tag >>> (8 * i));
        raw[60] = (byte) dcIndex;
        raw[61] = (byte) (dcIndex >>> 8);
        return raw;
    }

    private static void closeQuiet(Socket s) {
        try { if (s != null) s.close(); } catch (Exception ignored) {}
    }


}
