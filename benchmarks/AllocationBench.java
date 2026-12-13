package app.volna;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.net.Socket;
import com.sun.management.ThreadMXBean;

public final class AllocationBench {
    static volatile Object sink;
    static final class Mock extends Socket {
        final InputStream input = new ByteArrayInputStream(new byte[0]);
        final OutputStream output = OutputStream.nullOutputStream();
        public InputStream getInputStream() { return input; }
        public OutputStream getOutputStream() { return output; }
    }

    public static void main(String[] args) throws Exception {
        ThreadMXBean bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        bean.setThreadAllocatedMemoryEnabled(true);
        long tid = Thread.currentThread().getId();
        try (Mock socket = new Mock()) {
            for (int i = 0; i < 3000; i++) sink = new RawWebSocket(socket);
            long start = bean.getThreadAllocatedBytes(tid);
            for (int i = 0; i < 10000; i++) sink = new RawWebSocket(socket);
            System.out.printf("WebSocket %.1f bytes%n", (bean.getThreadAllocatedBytes(tid) - start) / 10000.0);
            for (int i = 0; i < 30000; i++) sink = Dns.resolve("127.0.0.1", 1000);
            start = bean.getThreadAllocatedBytes(tid);
            for (int i = 0; i < 100000; i++) sink = Dns.resolve("127.0.0.1", 1000);
            System.out.printf("Numeric address %.1f bytes%n", (bean.getThreadAllocatedBytes(tid) - start) / 100000.0);
        }
    }
}
