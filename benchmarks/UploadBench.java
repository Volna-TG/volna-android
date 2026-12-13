package app.volna;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;

public final class UploadBench {
    private static void exchange(int port) throws IOException {
        try (Socket client = new Socket("127.0.0.1", port)) {
            client.setSoTimeout(3000);
            client.getOutputStream().write(91);
            client.shutdownOutput();
            if (client.getInputStream().read() != 92 || client.getInputStream().read() != -1)
                throw new AssertionError("Invalid response");
        }
    }

    public static void main(String[] args) throws Exception {
        ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        try (ServerSocket server = ListenerPort.bindExact(0);
             LocalProxy proxy = new LocalProxy(0, () -> { throw new AssertionError(); })) {
            int n = 1000;
            Thread echo = new Thread(() -> {
                try {
                    for (int i = 0; i < n + 100; i++) {
                        try (Socket peer = server.accept()) {
                            peer.setSoTimeout(3000);
                            if (peer.getInputStream().read() != 91 || peer.getInputStream().read() != -1)
                                throw new AssertionError("Invalid request");
                            peer.getOutputStream().write(92);
                        }
                    }
                } catch (IOException e) { throw new AssertionError(e); }
            });
            echo.setDaemon(true);
            echo.start();
            proxy.setRoute(client -> {
                try (Socket upstream = new Socket("127.0.0.1", server.getLocalPort())) {
                    if (!proxy.attachUpstream(client, upstream)) throw new AssertionError();
                    proxy.forward(client, upstream.getInputStream(), upstream.getOutputStream(),
                            upstream::shutdownOutput, upstream, () -> {}, () -> {});
                }
            });
            for (int i = 0; i < 100; i++) exchange(proxy.port());
            long[] times = new long[n];
            long started = threads.getTotalStartedThreadCount();
            for (int i = 0; i < n; i++) {
                long t = System.nanoTime();
                exchange(proxy.port());
                times[i] = System.nanoTime() - t;
            }
            echo.join(3000);
            if (echo.isAlive()) throw new AssertionError("Echo did not exit");
            Arrays.sort(times);
            System.out.printf("%d,%d,%d%n", threads.getTotalStartedThreadCount() - started,
                    times[n / 2], times[n * 95 / 100 - 1]);
        }
    }
}
