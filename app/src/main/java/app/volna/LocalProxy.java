package app.volna;

import java.io.IOException;
import java.net.*;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.*;

final class LocalProxy implements AutoCloseable {
    interface Route { void handle(Socket client) throws Exception; }

    private final ServerSocket server;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(
            0, 40, 5, TimeUnit.SECONDS, new SynchronousQueue<>(), task -> {
        Thread thread = new Thread(task, "volna-local-client");
        thread.setDaemon(true);
        return thread;
    });
    private final Set<Socket> clients = new HashSet<>();
    private volatile Route route;
    private boolean closed;
    private volatile boolean failed;

    LocalProxy(int port, Runnable onFailure) throws IOException {
        server = ListenerPort.bindExact(port);
        Thread accept = new Thread(() -> {
            try {
                while (!server.isClosed()) dispatch(server.accept());
            } catch (IOException failure) {
                if (!server.isClosed()) {
                    failed = true;
                    onFailure.run();
                }
            }
        }, "volna-local-accept");
        accept.setDaemon(true);
        accept.start();
    }

    boolean hasRoute() { return route != null && !failed; }

    boolean failed() { return failed; }

    int port() { return server.getLocalPort(); }

    synchronized void setRoute(Route next) {
        route = next;
        for (Socket client : new ArrayList<>(clients)) close(client);
    }

    private synchronized void dispatch(Socket client) {
        Route current = route;
        if (closed || current == null) {
            close(client);
            return;
        }
        try {
            client.setTcpNoDelay(true);
            client.setKeepAlive(true);
            clients.add(client);
            workers.execute(() -> {
                try { current.handle(client); }
                catch (Exception ignored) { }
                finally {
                    close(client);
                    synchronized (LocalProxy.this) { clients.remove(client); }
                }
            });
        } catch (IOException | RejectedExecutionException busy) {
            clients.remove(client);
            close(client);
        }
    }

    interface Shutdown { void run() throws IOException; }

    static void forward(Socket client, java.io.InputStream upstreamInput, java.io.OutputStream upstreamOutput,
                        Shutdown shutdownUpstream, java.io.Closeable upstream,
                        Runnable onSent, Runnable onReceived) throws IOException {
        Thread upload = new Thread(() -> {
            try {
                copy(client.getInputStream(), upstreamOutput, onSent);
                shutdownUpstream.run();
            } catch (IOException failure) {
                try { upstream.close(); } catch (IOException ignored) { }
            }
        }, "volna-local-upload");
        upload.setDaemon(true);
        upload.start();
        try { copy(upstreamInput, client.getOutputStream(), onReceived); }
        finally { close(client); }
    }

    static final int INITIAL_BUFFER = 2048;

    static byte[] growBuffer(byte[] buffer, int received) {
        if (received < buffer.length || buffer.length >= 16 * 1024) return buffer;
        return new byte[buffer.length * 2];
    }

    private static void copy(java.io.InputStream input, java.io.OutputStream output,
                             Runnable onTraffic) throws IOException {
        byte[] buffer = new byte[INITIAL_BUFFER];
        for (int length; (length = input.read(buffer)) != -1;) {
            output.write(buffer, 0, length);
            onTraffic.run();
            buffer = growBuffer(buffer, length);
        }
    }

    private static void close(Socket socket) {
        try { socket.close(); } catch (IOException ignored) { }
    }

    @Override public synchronized void close() {
        closed = true;
        try { server.close(); } catch (IOException ignored) { }
        setRoute(null);
        workers.shutdownNow();
    }
}
