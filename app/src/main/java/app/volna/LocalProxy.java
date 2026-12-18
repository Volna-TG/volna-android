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

    private Map<Socket, Closeable> clients = new HashMap<>();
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

    void setRoute(Route next) {
        Map<Socket, Closeable> previous;
        synchronized (this) {
            route = closed ? null : next;
            latest = null;
            step = Step.WAITING;
            if (clients.isEmpty()) return;
            previous = clients;
            clients = new HashMap<>();
        }
        for (Map.Entry<Socket, Closeable> entry : previous.entrySet()) {
            close(entry.getKey());
            if (entry.getValue() != null) close(entry.getValue());
        }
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

    static void awaitUpload(Future<?> upload) {
        boolean interrupted = false;
        try {
            for (;;) {
                try {
                    upload.get();
                    return;
                } catch (InterruptedException stopped) {
                    interrupted = true;
                } catch (ExecutionException failed) {
                    throw new IllegalStateException(failed.getCause());
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    void forward(Socket client, java.io.InputStream upstreamInput, java.io.OutputStream upstreamOutput,
                 Shutdown shutdownUpstream, java.io.Closeable upstream,
                 Runnable onSending, Runnable onReceived) throws IOException {
        FutureTask<Void> sender = new FutureTask<>(() -> {
            try {
                copy(client.getInputStream(), upstreamOutput, onSending, null);
                shutdownUpstream.run();
            } catch (IOException | RuntimeException failure) {
                close(upstream);
            }
        }, null);
        upload(sender);
        try { copy(upstreamInput, client.getOutputStream(), null, onReceived); }
        finally {
            close(client);
            close(upstream);
            awaitUpload(sender);
        }
    }

    static final int INITIAL_BUFFER = 2048;

    static byte[] growBuffer(byte[] buffer, int received) {
        if (received < buffer.length || buffer.length >= 16 * 1024) return buffer;
        return new byte[buffer.length * 2];
    }

    private static void copy(java.io.InputStream input, java.io.OutputStream output,
                             Runnable before, Runnable after) throws IOException {
        byte[] buffer = new byte[INITIAL_BUFFER];
        for (int length; (length = input.read(buffer)) != -1;) {
            if (before != null) before.run();
            output.write(buffer, 0, length);
            if (after != null) after.run();
            buffer = growBuffer(buffer, length);
        }
    }

    private static void close(Closeable socket) {
        try { socket.close(); } catch (IOException ignored) { }
    }

    @Override public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
            route = null;
        }
        try { server.close(); } catch (IOException ignored) { }
        setRoute(null);
        workers.shutdownNow();
        uploads.shutdownNow();
    }
}
