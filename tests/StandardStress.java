package app.volna;

import static app.volna.StandardRouteTest.*;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Cipher;

public final class StandardStress {
    private static final int INTERMEDIATE = 0xeeeeeeee;

    static final class Session implements AutoCloseable {
        final Socket client;
        final Peer peer;
        final DataInputStream input;
        final OutputStream output;
        final Cipher up, down, request, response;
        final Random random;

        Session(LocalProxy proxy, ServerSocket backend, long seed) throws Exception {
            client = connect(proxy);
            try {
                peer = new Peer(backend);
                try {
                    input = new DataInputStream(client.getInputStream());
                    output = client.getOutputStream();
                    random = new Random(seed);
                    require(input.readUnsignedShort() == 0x0500, "SOCKS connection");
                    input.readFully(new byte[8]);
                    byte[] hello = new byte[64];
                    random.nextBytes(hello);
                    ByteBuffer.wrap(hello).order(ByteOrder.LITTLE_ENDIAN).putInt(56, INTERMEDIATE).putShort(60, (short) 2);
                    up = cipher(hello, false);
                    down = cipher(hello, true);
                    System.arraycopy(up.update(hello), 56, hello, 56, 8);
                    output.write(hello);
                    byte[] relay = peer.receive();
                    request = verifyRelay(relay, INTERMEDIATE);
                    response = cipher(relay, true);
                } catch (Throwable failure) {
                    peer.close();
                    throw failure;
                }
            } catch (Throwable failure) {
                client.close();
                throw failure;
            }
        }

        long transfer(int count) throws Exception {
            long bytes = 0;
            for (int i = 0; i < count; i++) {
                int n = i == 0 ? 8 : 4 + 4 * (1 + random.nextInt(16000));
                byte[] packet = new byte[n];
                random.nextBytes(packet);
                ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN).putInt(n - 4);
                byte[] encrypted = up.update(packet);
                int split = 1 + random.nextInt(n - 1);
                output.write(encrypted, 0, split);
                output.write(encrypted, split, n - split);
                require(Arrays.equals(packet, request.update(peer.receive())), "Request mismatch");
                packet[5] ^= (byte) i;
                byte[] reply = response.update(packet);
                DataOutputStream remote = new DataOutputStream(peer.output);
                remote.writeByte(0x82);
                if (n < 126) remote.writeByte(n);
                else {
                    remote.writeByte(126);
                    remote.writeShort(n);
                }
                remote.write(reply);
                input.readFully(encrypted);
                require(Arrays.equals(packet, down.update(encrypted)), "Reply mismatch");
                bytes += 2L * n;
            }
            return bytes;
        }

        @Override public void close() throws IOException {
            try { peer.close(); } finally { client.close(); }
        }
    }

    private static int threads() {
        int count = 0;
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.isAlive() && (t.getName().startsWith("volna-local-") || t.getName().equals("tg-route-probe")))
                count++;
        }
        return count;
    }

    private static int sockets() {
        File root = new File("/proc/self/fd");
        File[] entries = root.listFiles();
        if (entries == null) return -1;
        int n = 0;
        for (File file : entries) {
            try {
                if (java.nio.file.Files.readSymbolicLink(file.toPath()).toString().startsWith("socket:")) n++;
            } catch (IOException gone) { }
        }
        return n;
    }

    public static void main(String[] args) throws Exception {
        int rounds = args.length == 0 ? 4 : Integer.parseInt(args[0]);
        int parallel = args.length < 2 ? 8 : Integer.parseInt(args[1]);
        int packets = args.length < 3 ? 12 : Integer.parseInt(args[2]);
        require(rounds >= 1 && parallel >= 1 && parallel <= 32 && packets >= 2, "Wrong limits");
        int socketsBefore;
        try (ServerSocket warm = ListenerPort.bindExact(0)) { warm.getLocalPort(); }
        socketsBefore = sockets();
        int high = 0;
        long bytes = 0;
        int sessions = 0;
        AtomicInteger errors = new AtomicInteger();
        TgWebEngine engine = new TgWebEngine();
        engine.setRouteStateListener((ready, message, generation) -> { if (!ready) errors.incrementAndGet(); });
        ExecutorService workers = Executors.newFixedThreadPool(parallel);
        try (ServerSocket backend = ListenerPort.bindExact(0);
             LocalProxy proxy = startProxy(engine, options(websocket(backend)))) {
            try (Peer check = new Peer(backend)) { answerProbe(check, true); }
            await(engine::isRouteReady, "Initial check failed");
            int port = proxy.port();
            for (int round = 0; round < rounds; round++) {
                if (round > 0) {
                    engine.networkChanged(false);
                    proxy.setRoute(s -> engine.handleClient(proxy, s, new byte[]{'t','e','s','t'}));
                }
                require(proxy.port() == port, "Local port changed");
                List<Session> active = new ArrayList<>();
                try {
                    for (int i = 0; i < parallel; i++) {
                        Session session = new Session(proxy, backend, 923L + round * 137L + i);
                        active.add(session);
                        bytes += session.transfer(1);
                        sessions++;
                    }
                    await(() -> engine.lastTraffic() != 0, "New sessions produced no traffic");
                    high = Math.max(high, threads());
                    if (round % 2 == 0) engine.networkChanged(true);
                    List<Future<Long>> running = new ArrayList<>();
                    for (Session session : active) running.add(workers.submit(() -> session.transfer(packets)));
                    for (Future<Long> task : running) bytes += task.get(30, TimeUnit.SECONDS);
                    if (round % 2 == 0)
                        require(engine.lastTraffic() == 0 && !engine.isRouteReady(), "Stale connection changed state");
                    proxy.setRoute(null);
                    for (Session session : active)
                        require(session.input.read() == -1, "Local connection survived removal");
                    require(errors.get() == 0, "Unexpected fallback");
                } finally {
                    for (Session session : active) session.close();
                }
            }
        } finally {
            engine.stop();
            workers.shutdownNow();
            require(workers.awaitTermination(4, TimeUnit.SECONDS), "Test thread leaked");
        }
        await(() -> threads() == 0, "Engine thread leaked");
        int socketsAfter = sockets();
        if (socketsBefore >= 0) require(socketsAfter <= socketsBefore, "Open sockets " + socketsBefore + " -> " + socketsAfter);
        System.out.printf("Standard sessions=%d parallel=%d rounds=%d bytes=%d peak_threads=%d remaining_threads=%d sockets=%d->%d%n",
                sessions, parallel, rounds, bytes, high, threads(), socketsBefore, socketsAfter);
    }
}
