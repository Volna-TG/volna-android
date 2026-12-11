package app.volna;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;

final class ListenerPort {
    static ServerSocket bindExact(int port) throws IOException {
        ServerSocket socket = new ServerSocket();
        try {
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress("127.0.0.1", port));
            return socket;
        } catch (IOException | IllegalArgumentException failure) {
            try { socket.close(); } catch (IOException ignored) { }
            throw failure;
        }
    }
}
