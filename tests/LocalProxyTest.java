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
            if (proxy.hasRoute()) throw new AssertionError("Listener ready before route attachment");
            int port = proxy.port();
            proxy.setRoute(client -> respond(client, 21));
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
            }
            try (Socket accepted = connect(port)) {
                request(accepted, 21);
                proxy.setRoute(client -> respond(client, 42));
                equal(-1, accepted.getInputStream().read());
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
        System.out.println("Local proxy authentication, fixed port and route replacement OK");
    }

    private static void respond(Socket socket, int marker) throws Exception {
        SocksRequest request = SocksRequest.authenticate(socket, PASSWORD);
        if (request == null) return;
        if (!"127.0.0.1".equals(request.host)) throw new AssertionError("Invalid address");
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
