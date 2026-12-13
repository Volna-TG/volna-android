package app.volna;

import java.io.DataInputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

public final class LocalProxyTest {
    private static final byte[] PASSWORD = "test-pass".getBytes(StandardCharsets.US_ASCII);

    public static void main(String[] args) throws Exception {
        byte[] buffer = new byte[LocalProxy.INITIAL_BUFFER];
        equal(2048, buffer.length);
        if (LocalProxy.growBuffer(buffer, 64) != buffer) throw new AssertionError("Short read allocated a buffer");
        while (buffer.length < 16384) {
            byte[] next = LocalProxy.growBuffer(buffer, buffer.length);
            equal(buffer.length * 2, next.length);
            buffer = next;
        }
        if (LocalProxy.growBuffer(buffer, buffer.length) != buffer) throw new AssertionError("Exceeded buffer cap");
        try (LocalProxy proxy = new LocalProxy(0, () -> { throw new AssertionError("Listener failed"); })) {
            fragmentedHandshake(proxy);
            if (proxy.hasRoute()) throw new AssertionError("Listener ready before route attachment");
            int port = proxy.port();
            proxy.setRoute(client -> respond(proxy, client, 21));
            if (!proxy.hasRoute()) throw new AssertionError("Missing listener route");
            try (Socket client = connect(port)) {
                OutputStream out = client.getOutputStream();
                out.write(new byte[]{5, 1, 0});
                DataInputStream in = new DataInputStream(client.getInputStream());
                equal(5, in.readUnsignedByte());
                equal(255, in.readUnsignedByte());
            }
            try (Socket client = connect(port)) {
                authenticate(client, "wrong", 1);
                if (proxy.lastStep() != LocalProxy.Step.REJECTED) throw new AssertionError("Wrong credentials");
            }
            try (Socket accepted = connect(port)) {
                request(accepted, 21);
                if (proxy.lastStep() != LocalProxy.Step.ROUTING) throw new AssertionError("Missing authenticated request");
                proxy.setRoute(client -> respond(proxy, client, 42));
                equal(-1, accepted.getInputStream().read());
                if (proxy.lastStep() != LocalProxy.Step.WAITING) throw new AssertionError("Stale diagnostic");
                equal(port, proxy.port());
                try (Socket replacement = connect(port)) {
                    request(replacement, 42);
                }
            }
            proxy.setRoute(null);
            if (proxy.hasRoute()) throw new AssertionError("Detached listener still ready");
            try {
                ListenerPort.bindExact(port).close();
                throw new AssertionError("Port collision was silently ignored");
            } catch (BindException expected) { }
        }
        checkHalfClosedRoute();
        System.out.println("Local proxy authentication, fixed port and route replacement OK");
    }

    private static void fragmentedHandshake(LocalProxy proxy) throws Exception {
        java.io.ByteArrayOutputStream data = new java.io.ByteArrayOutputStream();
        data.write(new byte[]{5, (byte) 255});
        data.write(new byte[254]);
        data.write(new byte[]{2, 1, 5, 'v','o','l','n','a', (byte) PASSWORD.length});
        data.write(PASSWORD);
        data.write(new byte[]{5, 1, 0, 3, 3, 't', 'g', 'x', 1, (byte) 187, 99});
        java.io.ByteArrayInputStream stream = new java.io.ByteArrayInputStream(data.toByteArray()) {
            @Override public int read(byte[] b, int start, int len) {
                return super.read(b, start, Math.min(1, len));
            }
        };
        java.io.ByteArrayOutputStream answer = new java.io.ByteArrayOutputStream();
        try (Socket client = new Socket() {
            @Override public java.io.InputStream getInputStream() { return stream; }
            @Override public OutputStream getOutputStream() { return answer; }
        }) {
            SocksRequest request = SocksRequest.authenticate(proxy, client, PASSWORD);
            if (request == null || !"tgx".equals(request.host())) throw new AssertionError("Fragmented domain");
            equal(443, request.port);
            equal(99, stream.read());
            request.reply(0);
            equal(14, answer.size());
        }
    }

    private static void checkHalfClosedRoute() throws Exception {
        java.util.concurrent.CountDownLatch halfClosed = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch released = new java.util.concurrent.CountDownLatch(1);
        try (java.net.ServerSocket endpoint = ListenerPort.bindExact(0);
             LocalProxy proxy = new LocalProxy(0, () -> { throw new AssertionError("Listener failure"); })) {
            endpoint.setSoTimeout(3000);
            proxy.setRoute(client -> {
                try (Socket upstream = connect(endpoint.getLocalPort())) {
                    upstream.setSoTimeout(10000);
                    if (!proxy.attachUpstream(client, upstream)) throw new AssertionError("No matching client");
                    proxy.forward(client, upstream.getInputStream(), upstream.getOutputStream(), () -> {
                        upstream.shutdownOutput();
                        halfClosed.countDown();
                    }, upstream, () -> {}, () -> {});
                } finally {
                    released.countDown();
                }
            });
            try (Socket client = connect(proxy.port()); Socket waiting = endpoint.accept()) {
                client.shutdownOutput();
                if (!halfClosed.await(2, java.util.concurrent.TimeUnit.SECONDS))
                    throw new AssertionError("Missing half-close");
                waiting.setSoTimeout(2000);
                equal(-1, waiting.getInputStream().read());
                waiting.getOutputStream().write(91);
                equal(91, client.getInputStream().read());
                proxy.setRoute(null);
                if (!released.await(2, java.util.concurrent.TimeUnit.SECONDS))
                    throw new AssertionError("Half-closed upstream leaked");
            }
        }
    }

    private static void respond(LocalProxy proxy, Socket socket, int marker) throws Exception {
        SocksRequest request = SocksRequest.authenticate(proxy, socket, PASSWORD);
        if (request == null) return;
        if (!"127.0.0.1".equals(request.host())) throw new AssertionError("Invalid address");
        equal(443, request.port);
        request.reply(0);
        socket.getOutputStream().write(marker);
        while (socket.getInputStream().read() != -1) { }
    }

    private static Socket connect(int port) throws Exception {
        Socket socket = new Socket();
        socket.setSoTimeout(2000);
        socket.connect(new InetSocketAddress("127.0.0.1", port), 1000);
        return socket;
    }

    private static void request(Socket socket, int marker) throws Exception {
        DataInputStream input = authenticate(socket, "test-pass", 0);
        socket.getOutputStream().write(new byte[]{5, 1, 0, 1, 127, 0, 0, 1, 1, (byte) 187});
        equal(5, input.readUnsignedByte());
        equal(0, input.readUnsignedByte());
        byte[] response = new byte[8];
        input.readFully(response);
        equal(marker, input.readUnsignedByte());
    }

    private static DataInputStream authenticate(Socket socket, String password, int status) throws Exception {
        OutputStream out = socket.getOutputStream();
        out.write(new byte[]{5, 2, 0, 2});
        DataInputStream in = new DataInputStream(socket.getInputStream());
        equal(5, in.readUnsignedByte());
        equal(2, in.readUnsignedByte());
        out.write(new byte[]{1, 5, 'v', 'o', 'l', 'n', 'a', (byte) password.length()});
        out.write(password.getBytes(StandardCharsets.US_ASCII));
        equal(1, in.readUnsignedByte());
        equal(status, in.readUnsignedByte());
        return in;
    }

    private static void equal(int expected, int actual) {
        if (expected != actual) throw new AssertionError(expected + " != " + actual);
    }
}
