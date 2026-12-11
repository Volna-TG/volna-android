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
    private static final int READ_BUFFER = NativeCrypto.BUFFER_BYTES;
    private static final byte[] ZERO_64 = new byte[64];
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

    void handleClient(Socket client, byte[] password) throws Exception {
        client.setSoTimeout(5000);
        SocksRequest request = SocksRequest.authenticate(client, password);
        if (request == null) return;
        int dc = TelegramDc.identify(request.host);
        if (dc == 0 || (request.port != 443 && request.port != 80 && request.port != 5222)) {
            request.reply(2);
            return;
        }

        long generation = routeGeneration;
        android.net.Network vpn = options.vpnNetwork.get();
        if (vpn != null) {
            bridgeDirect(client, request, vpn, generation);
            return;
        }
        client.setSoTimeout(0);
        RawWebSocket ws;
        try { ws = openUpstream(Math.abs(dc), 16_000, generation); }
        catch (Exception failure) {
            request.reply(4);
            return;
        }
        try {
            request.reply(0);
            client.setSoTimeout(7000);
            byte[] incoming = readExactly(client.getInputStream(), HANDSHAKE_LEN);
            byte[] material = Arrays.copyOfRange(incoming, 8, 56);
            byte[] clear;
            try (NativeCrypto.Stream stream = newStream(Arrays.copyOfRange(material, 0, 32),
                                                       Arrays.copyOfRange(material, 32, 48))) {
                clear = crypt(stream, incoming);
            }
            int tag = java.nio.ByteBuffer.wrap(clear, 56, 4)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt();
            if (tag != 0xefefefef && tag != 0xeeeeeeee && tag != 0xdddddddd) return;
            client.setSoTimeout(0);
            byte[] relayInit = generateRelayInit(Arrays.copyOfRange(clear, 56, 60), dc);
            try (CryptoContext crypto = buildCryptoContext(material, relayInit)) {
                ws.send(relayInit);
                bridge(client, ws, crypto, new TgWebMsgSplitter(tag), generation);
            }
        } finally {
            ws.abort();
            dialer.release(ws);
        }
    }

    private void bridgeDirect(Socket client, SocksRequest request, android.net.Network vpn, long generation) throws Exception {
        Socket remote = new Socket();
        remoteSockets.add(remote);
        try {
            vpn.bindSocket(remote);
            remote.connect(new InetSocketAddress(request.host, request.port), 4000);
            remote.setTcpNoDelay(true);
            remote.setKeepAlive(true);
            request.reply(0);
            client.setSoTimeout(0);
            Thread upload = new Thread(() -> {
                try { pipe(client.getInputStream(), remote.getOutputStream(), false, generation); }
                catch (IOException ignored) { }
                finally { closeQuiet(remote); }
            }, "tg-direct-up");
            upload.setDaemon(true);
            upload.start();
            pipe(remote.getInputStream(), client.getOutputStream(), true, generation);
        } finally {
            remoteSockets.remove(remote);
            closeQuiet(remote);
            closeQuiet(client);
        }
    }

    private void pipe(InputStream input, OutputStream output, boolean downstream, long generation) throws IOException {
        byte[] buffer = new byte[16 * 1024];
        for (int length; running && (length = input.read(buffer)) != -1;) {
            output.write(buffer, 0, length);
            if (downstream) recordTraffic(generation);
        }
    }

    static boolean probeTelegram() {
        try {
            NativeCrypto.initialize();
            RouteDialer dialer = new RouteDialer(0);
            try {
                RawWebSocket ws = dialer.open(2, 6500, 0);
                ws.setReadDeadline(3700);
                byte[] init = generateRelayInit(new byte[]{(byte) 0xef, (byte) 0xef, (byte) 0xef, (byte) 0xef}, 2);
                byte[] key = Arrays.copyOfRange(init, 8, 40);
                byte[] iv = Arrays.copyOfRange(init, 40, 56);
                byte[] reverse = reverse(Arrays.copyOfRange(init, 8, 56));
                TelegramProbe probe = new TelegramProbe();
                try (NativeCrypto.Stream up = newStream(key, iv);
                     NativeCrypto.Stream down = newStream(Arrays.copyOfRange(reverse, 0, 32),
                                                          Arrays.copyOfRange(reverse, 32, 48))) {
                    crypt(up, ZERO_64);
                    ws.send(init);
                    ws.send(crypt(up, probe.request()));
                    TelegramProbe.Reply response = probe.reply();
                    byte[] packet = new byte[response.remaining(Integer.MAX_VALUE)];
                    while (!response.complete()) {
                        int received = ws.read(packet);
                        if (received < 0) return false;
                        int take = response.remaining(received);
                        byte[] decoded = crypt(down, take == packet.length ? packet : Arrays.copyOf(packet, take));
                        response.append(decoded, decoded.length);
                    }
                    return response.valid();
                }
            } finally { dialer.close(); }
        } catch (Exception | LinkageError unavailable) { return false; }
    }

    private void bridge(Socket client, RawWebSocket ws, CryptoContext crypto,
                        TgWebMsgSplitter splitter, long generation) throws InterruptedException {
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

        Thread up = new Thread(() -> {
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
        }, "tg-route-up");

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

        up.setDaemon(true);
        up.start();
        try {
            download.run();
        } finally {
            closeQuiet(client);
            ws.abort();
            up.join();
        }

        String failure = wsFailure.get();
        if (failure != null && running && !clientEnded.get()) markRouteError(failure, generation);
    }

    private static final class CryptoContext implements AutoCloseable {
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
        public void close(){clientDecrypt.close();clientEncrypt.close();telegramEncrypt.close();telegramDecrypt.close();}
    }

    private static CryptoContext buildCryptoContext(byte[] clientMaterial,
                                                    byte[] relayInit) throws Exception {
        NativeCrypto.Stream clientDec = null;
        NativeCrypto.Stream clientEnc = null;
        NativeCrypto.Stream tgEnc = null;
        NativeCrypto.Stream tgDec = null;
        boolean complete = false;
        try {
            byte[] clientPrekey = Arrays.copyOfRange(clientMaterial, 0, 32);
            byte[] clientIv = Arrays.copyOfRange(clientMaterial, 32, 48);
            clientDec = newStream(clientPrekey, clientIv);
            crypt(clientDec, ZERO_64);

            byte[] reversedClient = reverse(clientMaterial);
            byte[] clientEncPrekey = Arrays.copyOfRange(reversedClient, 0, 32);
            byte[] clientEncIv = Arrays.copyOfRange(reversedClient, 32, 48);
            clientEnc = newStream(clientEncPrekey, clientEncIv);

            byte[] relayKey = Arrays.copyOfRange(relayInit, 8, 40);
            byte[] relayIv = Arrays.copyOfRange(relayInit, 40, 56);
            tgEnc = newStream(relayKey, relayIv);
            crypt(tgEnc, ZERO_64);

            byte[] reversedRelay = reverse(Arrays.copyOfRange(relayInit, 8, 56));
            tgDec = newStream(Arrays.copyOfRange(reversedRelay, 0, 32),
                    Arrays.copyOfRange(reversedRelay, 32, 48));

            CryptoContext context = new CryptoContext(clientDec, clientEnc, tgEnc, tgDec);
            complete = true;
            return context;
        } finally {
            if (!complete) {
                if (tgDec != null) tgDec.close();
                if (tgEnc != null) tgEnc.close();
                if (clientEnc != null) clientEnc.close();
                if (clientDec != null) clientDec.close();
            }
        }
    }

    private static byte[] generateRelayInit(byte[] protocolTag, int dcIndex) throws Exception {
        byte[] raw = new byte[HANDSHAKE_LEN];
        while (true) {
            RNG.nextBytes(raw);
            if ((raw[0] & 0xFF) == 0xEF) continue;
            if (startsWith(raw, "HEAD") || startsWith(raw, "POST") || startsWith(raw, "GET ") || startsWith(raw, "OPTI")) continue;
            if (startsWith(raw, new byte[]{(byte) 0xEE, (byte) 0xEE, (byte) 0xEE, (byte) 0xEE})
                    || startsWith(raw, new byte[]{(byte) 0xDD, (byte) 0xDD, (byte) 0xDD, (byte) 0xDD})
                    || startsWith(raw, new byte[]{0x16, 0x03, 0x01, 0x02})) continue;
            if (allZero(raw, 4, 8)) continue;
            break;
        }

        byte[] key = Arrays.copyOfRange(raw, 8, 40);
        byte[] iv = Arrays.copyOfRange(raw, 40, 56);
        byte[] encryptedFull;
        try(NativeCrypto.Stream stream=newStream(key,iv)){encryptedFull=crypt(stream,raw);}
        byte[] result = Arrays.copyOf(raw, raw.length);
        byte[] tail = new byte[8];
        System.arraycopy(protocolTag, 0, tail, 0, 4);
        tail[4] = (byte) (dcIndex & 0xFF);
        tail[5] = (byte) ((dcIndex >>> 8) & 0xFF);
        tail[6] = (byte) RNG.nextInt(256);
        tail[7] = (byte) RNG.nextInt(256);
        for (int i = 0; i < 8; i++) {
            byte keystream = (byte) (encryptedFull[56 + i] ^ raw[56 + i]);
            result[56 + i] = (byte) (tail[i] ^ keystream);
        }
        return result;
    }

    private static NativeCrypto.Stream newStream(byte[] key,byte[] iv){return new NativeCrypto.Stream(key,iv);}
    private static byte[] crypt(NativeCrypto.Stream stream,byte[] input){return stream.update(input);}

    private static byte[] reverse(byte[] in) {
        byte[] out = new byte[in.length];
        for (int i = 0; i < in.length; i++) out[i] = in[in.length - 1 - i];
        return out;
    }

    private static boolean startsWith(byte[] b, String ascii) {
        byte[] p;
        try { p = ascii.getBytes("US-ASCII"); }
        catch (Exception e) { return false; }
        if (b.length < p.length) return false;
        for (int i = 0; i < p.length; i++) if (b[i] != p[i]) return false;
        return true;
    }

    private static boolean startsWith(byte[] b, byte[] prefix) {
        if (b == null || prefix == null || b.length < prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) if (b[i] != prefix[i]) return false;
        return true;
    }

    private static boolean allZero(byte[] b, int from, int to) {
        for (int i = from; i < to; i++) if (b[i] != 0) return false;
        return true;
    }

    private static byte[] readExactly(InputStream in, int length) throws IOException {
        byte[] out = new byte[length];
        int pos = 0;
        while (pos < length) {
            int n = in.read(out, pos, length - pos);
            if (n < 0) throw new IOException("EOF");
            pos += n;
        }
        return out;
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
