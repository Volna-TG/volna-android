package app.volna;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.Random;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

public final class StandardRouteTest {
    private static final byte[] PASSWORD = "test".getBytes(StandardCharsets.US_ASCII);
    private static final int ABRIDGED = 0xefefefef;
    private static final int INTERMEDIATE = 0xeeeeeeee;
    private static final int PADDED = 0xdddddddd;

    static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    static void await(BooleanSupplier done, String reason) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!done.getAsBoolean()) {
            require(System.nanoTime() < end, reason);
            Thread.sleep(2);
        }
    }

    static RouteOptions options(RouteOptions.Connector connector) {
        return new RouteOptions(new String[]{"test.invalid"}, () -> null, host -> 2,
                () -> TimeUnit.NANOSECONDS.toMillis(System.nanoTime()), connector);
    }

    static RouteOptions.Connector websocket(ServerSocket backend) {
        return (socket, host, timeout) -> {
            socket.connect(new InetSocketAddress("127.0.0.1", backend.getLocalPort()), timeout);
            return RawWebSocket.upgrade(socket, host, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout));
        };
    }

    static final class Peer implements AutoCloseable {
        final Socket socket;
        final DataInputStream input;
        final OutputStream output;

        Peer(ServerSocket backend) throws Exception {
            backend.setSoTimeout(3500);
            socket = backend.accept();
            socket.setSoTimeout(4000);
            socket.setTcpNoDelay(true);
            input = new DataInputStream(socket.getInputStream());
            output = socket.getOutputStream();
            String key = null;
            while (true) {
                StringBuilder line = new StringBuilder();
                for (int c; (c = input.readUnsignedByte()) != '\n';) if (c != '\r') line.append((char)c);
                if (line.length() == 0) break;
                if (line.toString().startsWith("Sec-WebSocket-Key: ")) key = line.substring(19);
            }
            require(key != null, "Missing upgrade key");
            byte[] answer = MessageDigest.getInstance("SHA-1")
                    .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.ISO_8859_1));
            String headers = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + Base64.getEncoder().encodeToString(answer) + "\r\n\r\n";
            output.write(headers.getBytes(StandardCharsets.US_ASCII));
        }

        byte[] receive() throws IOException {
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            boolean first = true;
            for (;;) {
                int flags = input.readUnsignedByte();
                require((flags & 15) == (first ? 2 : 0), "Incorrect WebSocket data opcode");
                int length = input.readUnsignedByte();
                require((length & 128) != 0, "Unmasked data");
                length &= 127;
                if (length == 126) length = input.readUnsignedShort();
                require(length <= 16384, "Unexpected frame size");
                byte[] mask = new byte[4], bytes = new byte[length];
                input.readFully(mask);
                input.readFully(bytes);
                for (int i = 0; i < bytes.length; i++) bytes[i] ^= mask[i & 3];
                data.write(bytes);
                if ((flags & 128) != 0) return data.toByteArray();
                first = false;
            }
        }

        void send(byte[] data) throws IOException {
            for (int offset = 0; offset < data.length;) {
                int n = Math.min(93, data.length - offset);
                output.write(0x82);
                output.write(n);
                output.write(data, offset, n);
                offset += n;
            }
        }

        @Override public void close() throws IOException { socket.close(); }
    }

    static Cipher cipher(byte[] packet, boolean reverse) throws Exception {
        byte[] material = Arrays.copyOfRange(packet, 8, 56);
        if (reverse) for (int i = 0; i < material.length / 2; i++) {
            byte tmp = material[i];
            material[i] = material[47 - i];
            material[47 - i] = tmp;
        }
        Cipher cipher = Cipher.getInstance("AES/CTR/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(material, 0, 32, "AES"),
                new IvParameterSpec(material, 32, 16));
        return cipher;
    }

    static Cipher verifyRelay(byte[] hello, int tag) throws Exception {
        require(hello.length == 64 && TgWebEngine.validRelayPrefix(hello), "Invalid relay greeting");
        Cipher stream = cipher(hello, false);
        ByteBuffer clear = ByteBuffer.wrap(stream.update(hello)).order(ByteOrder.LITTLE_ENDIAN);
        require(clear.getInt(56) == tag && clear.getShort(60) == 2, "Wrong relay transport or DC");
        return stream;
    }

    static void answerProbe(Peer peer, boolean valid) throws Exception {
        byte[] hello = peer.receive();
        Cipher up = verifyRelay(hello, ABRIDGED);
        byte[] query = up.update(peer.receive());
        ByteBuffer request = ByteBuffer.wrap(query).order(ByteOrder.LITTLE_ENDIAN);
        require(query.length == 41 && query[0] == 10 && request.getInt(21) == 0xbe7e8ef1, "Missing Telegram query");
        request.putInt(21, 0x05162463);
        if (!valid) query[39] ^= 1;
        byte[] answer = cipher(hello, true).update(query);
        peer.send(Arrays.copyOfRange(answer, 0, 7));
        peer.send(Arrays.copyOfRange(answer, 7, answer.length));
    }

    static LocalProxy startProxy(TgWebEngine engine, RouteOptions options) throws Exception {
        LocalProxy proxy = new LocalProxy(0, () -> { throw new AssertionError("Listener failure"); });
        engine.start(options);
        proxy.setRoute(socket -> engine.handleClient(proxy, socket, PASSWORD));
        return proxy;
    }

    static Socket connect(LocalProxy proxy) throws Exception {
        Socket client = new Socket("127.0.0.1", proxy.port());
        client.setSoTimeout(4000);
        client.setTcpNoDelay(true);
        DataInputStream input = new DataInputStream(client.getInputStream());
        DataOutputStream output = new DataOutputStream(client.getOutputStream());
        output.write(new byte[]{5, 1, 2});
        require(input.readUnsignedShort() == 0x0502, "SOCKS negotiation");
        output.write(new byte[]{1, 5, 'v','o','l','n','a', 4, 't','e','s','t'});
        require(input.readUnsignedShort() == 0x0100, "SOCKS authentication");
        output.write(new byte[]{5, 1, 0, 1, 127, 0, 0, 1, 1, (byte)187});
        return client;
    }

    private static void verifySession(int tag) throws Exception {
        TgWebEngine engine = new TgWebEngine();
        AtomicInteger failures = new AtomicInteger(), data = new AtomicInteger();
        engine.setRouteStateListener((ready, error, generation) -> { if (!ready) failures.incrementAndGet(); });
        engine.setFirstTrafficListener(data::incrementAndGet);
        try (ServerSocket backend = ListenerPort.bindExact(0);
             LocalProxy proxy = startProxy(engine, options(websocket(backend)));
             Socket client = connect(proxy); Peer peer = new Peer(backend)) {
            DataInputStream input = new DataInputStream(client.getInputStream());
            OutputStream output = client.getOutputStream();
            require(input.readUnsignedShort() == 0x0500, "SOCKS connection");
            input.readFully(new byte[8]);
            require(!engine.isRouteReady(), "Upgrade reported as Telegram reply");
            byte[] hello = new byte[64];
            new Random(0x91).nextBytes(hello);
            ByteBuffer.wrap(hello).order(ByteOrder.LITTLE_ENDIAN).putInt(56,tag).putShort(60, (short) 2);
            Cipher up = cipher(hello, false), down = cipher(hello, true);
            System.arraycopy(up.update(hello), 56, hello, 56, 8);
            output.write(hello);
            byte[] relay = peer.receive();
            Cipher incoming = verifyRelay(relay, tag), outgoing = cipher(relay, true);
            for (int size : new int[]{4, 508, 4092, 16384, 44444}) {
                int header = tag == ABRIDGED && size < 508 ? 1 : 4;
                byte[] message = new byte[header + size];
                new Random(size).nextBytes(message);
                if (header == 1) message[0] = (byte)(size / 4);
                else ByteBuffer.wrap(message).order(ByteOrder.LITTLE_ENDIAN)
                        .putInt(tag == ABRIDGED ? ((size / 4) << 8) | 127 : size);
                byte[] sent = up.update(message);
                output.write(sent, 0, 1);
                output.write(sent, 1, sent.length - 1);
                require(Arrays.equals(message, incoming.update(peer.receive())), "Wrong Telegram request");
                peer.send(outgoing.update(message));
                byte[] received = new byte[message.length];
                input.readFully(received);
                require(Arrays.equals(message, down.update(received)), "Wrong Telegram reply");
            }
            await(engine::isRouteReady, "Real Telegram traffic was ignored");
            require(data.get() == 1, "Repeated active notifications");
            peer.output.write(new byte[]{(byte)0x88, 0});
            require(input.read() == -1, "Closed peer did not release Telegram");
            require(failures.get() == 0, "Routine close reported a route failure");
        } finally { engine.stop(); }
    }

    private static void verifyProbe(boolean valid) throws Exception {
        TgWebEngine engine = new TgWebEngine();
        AtomicInteger state = new AtomicInteger();
        engine.setRouteStateListener((ready, error, generation) -> state.set(ready ? 1 : -1));
        try (ServerSocket backend = ListenerPort.bindExact(0);
             LocalProxy proxy = startProxy(engine, options(websocket(backend)));
             Peer peer = new Peer(backend)) {
            require(!engine.isRouteReady(), "Upgrade alone reported success");
            answerProbe(peer, valid);
            await(() -> state.get() != 0, "Probe stalled");
            require(engine.isRouteReady() == valid && (state.get() > 0) == valid, "Invalid probe decision");
        } finally { engine.stop(); }
    }

    private static void recoverAfterBadReply(boolean recovery, boolean validSecond) throws Exception {
        TgWebEngine engine = new TgWebEngine();
        AtomicInteger reports = new AtomicInteger();
        AtomicBoolean status = new AtomicBoolean();
        engine.setRouteStateListener((ready, error, generation) -> {
            status.set(ready);
            reports.incrementAndGet();
        });
        java.util.List<String> hosts = new CopyOnWriteArrayList<>();
        try (ServerSocket backend = ListenerPort.bindExact(0)) {
            RouteOptions.Connector open = websocket(backend);
            RouteOptions options = new RouteOptions(new String[]{"one.invalid","two.invalid","three.invalid"},
                    () -> null, host -> 2, () -> TimeUnit.NANOSECONDS.toMillis(System.nanoTime()),
                    (socket, host, timeout) -> {
                        hosts.add(host);
                        return open.open(socket, host, timeout);
                    });
            FutureTask<Boolean> result = new FutureTask<>(() -> TgWebEngine.probeTelegram(options, () -> false));
            if (recovery) new Thread(result, "check-primary").start();
            else engine.start(options);
            try (Peer failed = new Peer(backend)) { answerProbe(failed, false); }
            try (Peer next = new Peer(backend)) {
                require(reports.get() == 0, "Sent an error before checking the next route");
                answerProbe(next, validSecond);
            }
            if (recovery) require(result.get(2, TimeUnit.SECONDS) == validSecond, "Wrong recovery status");
            else {
                await(() -> reports.get() == 1, "Missing status");
                require(status.get() == validSecond && engine.isRouteReady() == validSecond, "Wrong route status");
            }
            require(hosts.size() == 2 && !hosts.get(0).equals(hosts.get(1)), "Reused a failed endpoint");
        } finally { engine.stop(); }
    }

    private static void cancelProbeWhenTrafficArrives() throws Exception {
        TgWebEngine engine = new TgWebEngine();
        AtomicInteger failures = new AtomicInteger(), calls = new AtomicInteger();
        engine.setRouteStateListener((ok, message, generation) -> { if (!ok) failures.incrementAndGet(); });
        try (ServerSocket backend = ListenerPort.bindExact(0)) {
            RouteOptions.Connector open = websocket(backend);
            RouteOptions options = new RouteOptions(new String[]{"one.invalid","two.invalid"},
                    () -> null, host -> 2, () -> TimeUnit.NANOSECONDS.toMillis(System.nanoTime()),
                    (socket, host, timeout) -> {
                        calls.incrementAndGet();
                        return open.open(socket, host, timeout);
                    });
            backend.setSoTimeout(3000);
            try (LocalProxy proxy = startProxy(engine, options); Socket probe = backend.accept()) {
                probe.setSoTimeout(1500);
                InputStream pending = probe.getInputStream();
                require(pending.read() == 'G', "Missing probe");
                try (Socket client = connect(proxy); Socket slow = backend.accept(); Peer peer = new Peer(backend)) {
                    slow.setSoTimeout(1000);
                    while (slow.getInputStream().read() != -1) { }
                    DataInputStream input = new DataInputStream(client.getInputStream());
                    require(input.readUnsignedShort() == 0x0500, "Foreground connection blocked by probe");
                    input.readFully(new byte[8]);
                    byte[] hello = new byte[64];
                    new Random(11).nextBytes(hello);
                    ByteBuffer.wrap(hello).order(ByteOrder.LITTLE_ENDIAN).putInt(56, ABRIDGED);
                    System.arraycopy(cipher(hello, false).update(hello), 56, hello, 56, 8);
                    client.getOutputStream().write(hello);
                    byte[] relay = peer.receive();
                    peer.send(cipher(relay, true).update(new byte[]{1, 0, 0, 0, 0}));
                    input.readFully(new byte[5]);
                    await(engine::isRouteReady, "Missing foreground traffic");
                    while (pending.read() != -1) { }
                    require(calls.get() == 3 && failures.get() == 0, "Redundant check after real traffic");
                }
            }
        } finally { engine.stop(); }
    }

    private static void earlyRemoteClose() throws Exception {
        TgWebEngine engine = new TgWebEngine();
        java.util.List<String> hosts = new CopyOnWriteArrayList<>();
        try (ServerSocket backend = ListenerPort.bindExact(0)) {
            RouteOptions.Connector open = websocket(backend);
            RouteOptions options = new RouteOptions(new String[]{"one.invalid","two.invalid"},
                    () -> null, host -> -2, () -> TimeUnit.NANOSECONDS.toMillis(System.nanoTime()),
                    (socket, host, timeout) -> {
                        hosts.add(host);
                        return open.open(socket, host, timeout);
                    });
            try (LocalProxy proxy = startProxy(engine, options)) {
                try (Socket client = connect(proxy); Peer peer = new Peer(backend)) {
                    DataInputStream input = new DataInputStream(client.getInputStream());
                    require(input.readUnsignedShort() == 0x0500, "SOCKS connection");
                    input.readFully(new byte[8]);
                    byte[] hello = new byte[64];
                    new Random(7).nextBytes(hello);
                    ByteBuffer.wrap(hello).order(ByteOrder.LITTLE_ENDIAN).putInt(56, ABRIDGED);
                    Cipher up = cipher(hello, false);
                    System.arraycopy(up.update(hello), 56, hello, 56, 8);
                    client.getOutputStream().write(hello);
                    client.getOutputStream().write(up.update(new byte[]{1, 0, 0, 0, 0}));
                    require(peer.receive().length == 64 && peer.receive().length == 5, "Missing request");
                    peer.output.write(new byte[]{(byte)0x88, 0});
                    require(input.read() == -1, "Closed route retained");
                }
                try (Socket next = connect(proxy); Peer peer = new Peer(backend)) {
                    require(new DataInputStream(next.getInputStream()).readUnsignedShort() == 0x0500, "Retry failed");
                    require(hosts.size() == 2 && !hosts.get(0).equals(hosts.get(1)), "Reused a silent endpoint");
                }
            }
        } finally { engine.stop(); }
    }

    private static void cancelOpening(boolean changeNetwork) throws Exception {
        TgWebEngine engine = new TgWebEngine();
        AtomicInteger failures = new AtomicInteger();
        engine.setRouteStateListener((ready, error, generation) -> { if (!ready) failures.incrementAndGet(); });
        try (ServerSocket backend = ListenerPort.bindExact(0);
             LocalProxy proxy = startProxy(engine, options(websocket(backend)));
             Socket client = connect(proxy)) {
            backend.setSoTimeout(2000);
            try (Socket pending = backend.accept()) {
                pending.setSoTimeout(1200);
                InputStream input = pending.getInputStream();
                require(input.read() == 'G', "Upgrade was not started");
                if (changeNetwork) engine.networkChanged(true);
                else proxy.setRoute(null);
                while (input.read() != -1) { }
                require(client.getInputStream().read() == -1, "Local socket stayed open");
                require(failures.get() == 0, "Cancellation reported a failure");
            }
            if (changeNetwork) {
                engine.networkChanged(false);
                try (Peer peer = new Peer(backend)) {
                    answerProbe(peer, true);
                    await(engine::isRouteReady, "New network did not recover");
                    require(engine.routeGeneration() == 2, "Wrong network generation");
                }
            }
        } finally { engine.stop(); }
    }

    private static void cancelDirect() throws Exception {
        TgWebEngine engine = new TgWebEngine();
        CountDownLatch bound = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        RouteOptions options = new RouteOptions(new String[0], () -> remote -> {
            bound.countDown();
            try {
                await(remote::isClosed, "Direct socket survived route replacement");
                done.countDown();
                throw new IOException("Cancelled");
            } catch (Exception problem) {
                throw new IOException(problem);
            }
        }, host -> 2, System::currentTimeMillis, (socket, host, timeout) -> {
            throw new AssertionError("Unexpected WebSocket");
        });
        try (LocalProxy proxy = startProxy(engine, options); Socket client = connect(proxy)) {
            require(bound.await(1, TimeUnit.SECONDS), "Missing VPN bind");
            proxy.setRoute(null);
            require(done.await(1, TimeUnit.SECONDS), "Leaked VPN socket");
            require(client.getInputStream().read() == -1, "Old direct route still active");
        } finally { engine.stop(); }
    }

    private static void firstReplyWatch() throws Exception {
        AtomicInteger calls = new AtomicInteger(), failures = new AtomicInteger();
        TgWebEngine engine = new TgWebEngine();
        engine.setRouteStateListener((ready, message, generation) -> { if (!ready) failures.incrementAndGet(); });
        java.lang.reflect.Field field = TgWebEngine.class.getDeclaredField("replyWatch");
        field.setAccessible(true);
        BooleanSupplier watching = () -> {
            try { return field.get(engine) != null; }
            catch (IllegalAccessException failed) { throw new AssertionError(failed); }
        };
        CountDownLatch recheck = new CountDownLatch(1);
        try (ServerSocket server = ListenerPort.bindExact(0)) {
            RouteOptions.Connector open = websocket(server);
            try (LocalProxy proxy = startProxy(engine, options((socket, name, timeout) -> {
                if (calls.incrementAndGet() == 5) recheck.countDown();
                return open.open(socket, name, timeout);
            }))) {
                try (Peer check = new Peer(server)) { answerProbe(check, true); }
                await(engine::isRouteReady, "Missing initial status");
                byte[] request = {4,0,0,0,1,2,3,4};
                try (StandardStress.Session closed = new StandardStress.Session(proxy, server, 138)) {
                    closed.output.write(closed.up.update(request));
                    closed.peer.receive();
                    await(watching, "Failed to arm timeout");
                    closed.client.close();
                    await(() -> !watching.getAsBoolean(), "Client closure left a pending check");
                }
                try (StandardStress.Session one = new StandardStress.Session(proxy, server, 139);
                     StandardStress.Session two = new StandardStress.Session(proxy, server, 140)) {
                    byte[] encrypted = one.up.update(request);
                    one.output.write(encrypted, 0, 5);
                    require(one.peer.input.readUnsignedByte() == 2, "Incomplete fragment was not streamed");
                    byte[] fragment = new byte[10];
                    one.peer.input.readFully(fragment);
                    require(!watching.getAsBoolean(), "Incomplete request armed the timer");
                    long sent = System.nanoTime();
                    one.output.write(encrypted, 5, 3);
                    await(watching, "No check after last fragment");
                    Object shared = field.get(engine);
                    two.output.write(two.up.update(request));
                    two.peer.receive();
                    require(shared == field.get(engine), "Duplicated first reply timer");
                    require(recheck.await(12, TimeUnit.SECONDS), "Stalled connection not checked");
                    require(System.nanoTime() - sent >= TimeUnit.MILLISECONDS.toNanos(8800), "Premature route check");
                    try (Peer retry = new Peer(server)) { answerProbe(retry, false); }
                    await(() -> failures.get() == 1, "Silent route reported as healthy");
                    require(!engine.isRouteReady() && !watching.getAsBoolean(), "Stale ready status");
                    two.peer.send(two.response.update(request));
                    byte[] reply = new byte[8];
                    two.input.readFully(reply);
                    require(Arrays.equals(two.down.update(reply), request), "Recovery lost the late reply");
                    await(engine::isRouteReady, "No recovery from late traffic");
                    engine.resetTraffic();
                    try (StandardStress.Session success = new StandardStress.Session(proxy, server, 141)) {
                        success.transfer(1);
                        await(() -> engine.lastTraffic() != 0 && !watching.getAsBoolean(), "Reply did not cancel check");
                    }
                    require(calls.get() == 6, "Unexpected extra connections");
                }
            }
        } finally { engine.stop(); }
    }

    public static void main(String[] args) throws Exception {
        for (int tag : new int[]{ABRIDGED, INTERMEDIATE, PADDED}) verifySession(tag);
        verifyProbe(false);
        verifyProbe(true);
        recoverAfterBadReply(false, true);
        recoverAfterBadReply(false, false);
        recoverAfterBadReply(true, true);
        recoverAfterBadReply(true, false);
        cancelProbeWhenTrafficArrives();
        earlyRemoteClose();
        cancelOpening(false);
        cancelOpening(true);
        cancelDirect();
        firstReplyWatch();
        System.out.println("Standard round trips, probe validation, network and local cancellation OK");
    }
}
