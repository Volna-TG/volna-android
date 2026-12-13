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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public final class TgWebEngine {
    private static final int HANDSHAKE_LEN = 64;
    private static final int READ_BUFFER = LocalProxy.INITIAL_BUFFER;
    private static final SecureRandom RNG = new SecureRandom();

    private volatile boolean running = false;
    private ExecutorService executor;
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
        dialer = new RouteDialer(routeGeneration);

        ThreadPoolExecutor pool = new ThreadPoolExecutor(0, 3, 10L, TimeUnit.SECONDS,
                new java.util.concurrent.SynchronousQueue<>(), task -> {
                    Thread thread = new Thread(task, "tg-route-probe");
                    thread.setDaemon(true);
                    return thread;
                });
        executor = pool;
        running = true;

        try { pool.execute(this::probeRoute); }
        catch (RejectedExecutionException ignored) {}
    }

    public synchronized void stop() {
        running = false;
        routeReady = false;
        if (dialer != null) dialer.close();
        for (Socket s : remoteSockets) closeQuiet(s);
        remoteSockets.clear();
        if (executor != null) executor.shutdownNow();
        executor = null;
    }

    public boolean isRunning() { return running; }
    public boolean isRouteReady() { return routeReady; }

    long routeGeneration() { return routeGeneration; }

    void resetTraffic() { synchronized (routeLock) { lastTraffic = 0; } }

    long lastTraffic() { return lastTraffic; }

    void retryProbe() {
        ExecutorService pool = executor;
        if (pool != null) try { pool.execute(this::probeRoute); } catch (RejectedExecutionException ignored) {}
    }

    private RawWebSocket openUpstream(int dc, int timeoutMs, long generation) throws Exception {
        try {
            RawWebSocket ws = dialer.open(dc, timeoutMs, generation);
            if (!running) { ws.abort(); throw new IOException("Остановлено"); }
            markRouteReady(generation);
            return ws;
        } catch (Exception e) {
            markRouteError("Стандартный маршрут недоступен в текущей сети.", generation);
            throw e;
        }
    }

    public void probeRoute() {
        long generation;
        synchronized (routeLock) {
            if (!running || !routeProbeAllowed || options.vpnNetwork.get() != null || probingGeneration == routeGeneration) return;
            generation = routeGeneration;
            probingGeneration = generation;
        }
        RawWebSocket ws = null;
        try {
            ws = openUpstream(2, 10_000, generation);
        } catch (Exception ignored) {

        } finally {
            if (ws != null) { ws.abort(); if(dialer!=null) dialer.release(ws); }
            synchronized (routeLock) {
                if (probingGeneration == generation) probingGeneration = -1;
            }
        }
    }

    void networkChanged(boolean direct) {
        synchronized (routeLock) {
            routeGeneration++;
            routeProbeAllowed = !direct;
            routeReady = false;
            lastTraffic = 0;
            RouteDialer routes = dialer;
            if (routes != null) routes.networkChanged(routeGeneration);
        }
        if (!direct) retryProbe();
    }

    private void recordTraffic(long generation) {
        synchronized (routeLock) {
            if (!running || generation != routeGeneration) return;
            long now = android.os.SystemClock.elapsedRealtime();
            boolean becameActive = lastTraffic == 0 || now - lastTraffic >= 40_000;
            lastTraffic = now;
            if (!routeReady && routeProbeAllowed) markRouteReady(generation);
            if (becameActive && firstTrafficListener != null) firstTrafficListener.run();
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
            if (!running || generation != routeGeneration) return;
            routeReady = false;
            OnRouteState listener = routeStateListener;
            if (listener != null) listener.onRouteState(false, message, generation);
        }
    }

    void handleClient(LocalProxy proxy, Socket client, byte[] password) throws Exception {
        client.setSoTimeout(5000);
        SocksRequest request = SocksRequest.authenticate(proxy, client, password);
        if (request == null) return;
        int dc = TelegramDc.identify(request.host());
        if (dc == 0 || (request.port != 443 && request.port != 80 && request.port != 5222)) {
            proxy.record(client, LocalProxy.Step.UNSUPPORTED);
            request.reply(2);
            return;
        }

        long generation = routeGeneration;
        android.net.Network vpn = options.vpnNetwork.get();
        if (vpn != null) {
            bridgeDirect(proxy, client, request, vpn, generation);
            return;
        }
        client.setSoTimeout(0);
        RawWebSocket ws;
        try { ws = openUpstream(Math.abs(dc), 16_000, generation); }
        catch (Exception failure) {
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
                    bridge(proxy, client, ws, crypto, new TgWebMsgSplitter(tag), generation);
                }
            }
        } finally {
            Arrays.fill(incoming, (byte) 0);
            if (relay != null) Arrays.fill(relay, (byte) 0);
            ws.abort();
            dialer.release(ws);
        }
    }

    private void bridgeDirect(LocalProxy proxy, Socket client, SocksRequest request, android.net.Network vpn, long generation) throws Exception {
        Socket remote = new Socket();
        remoteSockets.add(remote);
        try {
            vpn.bindSocket(remote);
            remote.connect(new InetSocketAddress(request.host(), request.port), 4000);
            remote.setTcpNoDelay(true);
            remote.setKeepAlive(true);
            request.reply(0);
            proxy.record(client, LocalProxy.Step.FORWARDED);
            client.setSoTimeout(0);
            proxy.upload(() -> {
                try { pipe(client.getInputStream(), remote.getOutputStream(), false, generation); }
                catch (IOException ignored) { }
                finally { closeQuiet(remote); }
            });
            pipe(remote.getInputStream(), client.getOutputStream(), true, generation);
        } finally {
            remoteSockets.remove(remote);
            closeQuiet(remote);
            closeQuiet(client);
        }
    }

    private void pipe(InputStream input, OutputStream output, boolean downstream, long generation) throws IOException {
        byte[] buffer = new byte[READ_BUFFER];
        for (int length; running && (length = input.read(buffer)) != -1;) {
            output.write(buffer, 0, length);
            if (downstream) recordTraffic(generation);
            buffer = LocalProxy.growBuffer(buffer, length);
        }
    }

    static boolean probeTelegram() {
        try {
            NativeCrypto.initialize();
            RouteDialer dialer = new RouteDialer(0);
            try {
                RawWebSocket ws = dialer.open(2, 6500, 0);
                ws.setReadDeadline(3700);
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
            } finally { dialer.close(); }
        } catch (Exception | LinkageError unavailable) { return false; }
    }

    private void bridge(LocalProxy proxy, Socket client, RawWebSocket ws, CryptoContext crypto,
                        TgWebMsgSplitter splitter, long generation) {
        AtomicBoolean done = new AtomicBoolean(false);
        AtomicBoolean clientEnded = new AtomicBoolean(false);
        AtomicReference<String> wsFailure = new AtomicReference<>(null);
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
            byte[] plain = null;
            TgWebMsgSplitter.Sink send = ws::writeFragment;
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
                    byte[] capture = null;
                    if (splitter.needsPlaintext(n)) {
                        if (plain == null || plain.length < n) {
                            if (plain != null) Arrays.fill(plain, (byte) 0);
                            plain = new byte[Math.max(256, Integer.highestOneBit(n - 1) << 1)];
                        }
                        capture = plain;
                    }
                    NativeCrypto.transcodeBuffer(crypto.clientDecrypt, crypto.telegramEncrypt, buf, n, capture);
                    splitter.split(buf, capture, n, send);
                    ws.flush();
                    buf = LocalProxy.growBuffer(buf, n);
                }
                if (clientEnded.get() && !done.get()) {
                    splitter.finish(send);
                    ws.flush();
                }
            } catch (Exception e) {
                if (!clientEnded.get())
                    wsFailure.compareAndSet(null, "WebSocket send failed: " + safeMessage(e));
            } finally {
                if (plain != null) Arrays.fill(plain, (byte) 0);
                done.set(true);
                ws.abort();
            }
        }, null);
        proxy.upload(upload);

        Runnable download = () -> {
            try {
                byte[] buffer = new byte[READ_BUFFER];
                while (!done.get()) {
                    int length = ws.read(buffer);
                    if (length < 0) {
                        if (!clientEnded.get())
                            wsFailure.compareAndSet(null, "WebSocket closed");
                        break;
                    }
                    NativeCrypto.transcodeBuffer(crypto.telegramDecrypt, crypto.clientEncrypt, buffer, length, null);
                    out.write(buffer, 0, length);
                    recordTraffic(generation);
                    buffer = LocalProxy.growBuffer(buffer, length);
                }
            } catch (Exception e) {
                if (!clientEnded.get())
                    wsFailure.compareAndSet(null, "WebSocket receive failed: " + safeMessage(e));
            } finally {
                done.set(true);
                closeQuiet(client);
                ws.abort();
            }
        };

        try {
            download.run();
        } finally {
            closeQuiet(client);
            ws.abort();
            boolean interrupted = false;
            while (true) {
                try { upload.get(); break; }
                catch (InterruptedException stopped) { interrupted = true; }
                catch (java.util.concurrent.ExecutionException failure) {
                    if (interrupted) Thread.currentThread().interrupt();
                    throw new IllegalStateException(failure.getCause());
                }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }

        String failure = wsFailure.get();
        if (failure != null && running && !clientEnded.get()) markRouteError(failure, generation);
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

    private static String safeMessage(Throwable t) {
        if (t == null) return "unknown";
        String m = t.getMessage();
        return m == null || m.trim().isEmpty() ? t.getClass().getSimpleName() : m;
    }
}
