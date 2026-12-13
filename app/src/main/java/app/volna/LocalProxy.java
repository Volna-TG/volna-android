package app.volna;

import java.io.IOException;
import java.net.*;
import java.io.Closeable;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.*;

final class LocalProxy implements AutoCloseable {
    interface Route { void handle(Socket client) throws Exception; }

    enum Step {
        WAITING, ACCEPTED, CREDENTIALS, REJECTED, AUTHENTICATED, UNSUPPORTED, ROUTING, FAILED, HANDSHAKE, FORWARDED
    }

    private Socket latest;
    private volatile Step step = Step.WAITING;

    Step lastStep() { return step; }

    synchronized void record(Socket client, Step value) {
        if (latest == client) step = value;
    }

    private final ServerSocket server;
    private final ThreadPoolExecutor workers = pool("volna-local-client", 5);
    private final ThreadPoolExecutor uploads = pool("volna-local-upload", 1);

    private static ThreadPoolExecutor pool(String name, int timeout) {
        return new ThreadPoolExecutor(0, 40, timeout, TimeUnit.SECONDS, new SynchronousQueue<>(), task -> {
            Thread thread = new Thread(task, name);
            thread.setDaemon(true);
            return thread;
        });
    }

    void upload(Runnable task) { uploads.execute(task); }

    private final Map<Socket, Closeable> clients = new HashMap<>();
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
        latest = null;
        step = Step.WAITING;
        for (Map.Entry<Socket, Closeable> entry : clients.entrySet()) {
            close(entry.getKey());
            if (entry.getValue() != null) close(entry.getValue());
        }
        clients.clear();
    }

    synchronized boolean attachUpstream(Socket client, Closeable tunnel) {
        if (closed || client.isClosed() || !clients.containsKey(client)) return false;
        clients.put(client, tunnel);
        return true;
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
            clients.put(client, null);
            latest = client;
            step = Step.ACCEPTED;
            workers.execute(() -> {
                try { current.handle(client); }
                catch (Exception ignored) { }
                finally {
                    close(client);
                    synchronized (LocalProxy.this) {
                        clients.remove(client);
                        if (latest == client) latest = null;
                    }
                }
            });
        } catch (IOException | RejectedExecutionException busy) {
            clients.remove(client);
            latest = null;
            step = Step.FAILED;
            close(client);
        }
    }

    interface Shutdown { void run() throws IOException; }

    void forward(Socket client, java.io.InputStream upstreamInput, java.io.OutputStream upstreamOutput,
                 Shutdown shutdownUpstream, java.io.Closeable upstream,
                 Runnable onSent, Runnable onReceived) throws IOException {
        upload(() -> {
            try {
                copy(client.getInputStream(), upstreamOutput, onSent);
                shutdownUpstream.run();
            } catch (IOException failure) {
                try { upstream.close(); } catch (IOException ignored) { }
            }
        });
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

    private static void close(Closeable socket) {
        try { socket.close(); } catch (IOException ignored) { }
    }

    @Override public synchronized void close() {
        closed = true;
        try { server.close(); } catch (IOException ignored) { }
        setRoute(null);
        workers.shutdownNow();
        uploads.shutdownNow();
    }
}
