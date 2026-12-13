package app.volna;

import com.sun.management.ThreadMXBean;
import java.io.*;
import java.lang.management.ManagementFactory;
import java.net.Socket;
import java.util.Arrays;
import java.util.UUID;

public final class SocksBench {
    private static final byte[] PASSWORD = new byte[32];
    private static final UUID ID = new UUID(0, 1);
    private static volatile int sink;

    private static final class Input extends ByteArrayInputStream {
        int calls;
        Input(byte[] data) { super(data); }
        @Override public int read() { calls++; return super.read(); }
        @Override public int read(byte[] b, int off, int len) { calls++; return super.read(b, off, len); }
    }

    private static final class Client extends Socket {
        final Input input;
        final ByteArrayOutputStream output = new ByteArrayOutputStream(64);

        Client() throws IOException {
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            data.write(new byte[]{5, 2, 0, 2, 1, 5, 'v','o','l','n','a', 32});
            data.write(PASSWORD);
            data.write(new byte[]{5, 1, 0, 1, 127, 0, 0, 1, 1, (byte)187});
            input = new Input(data.toByteArray());
        }
        @Override public InputStream getInputStream() { return input; }
        @Override public OutputStream getOutputStream() { return output; }

        void run(LocalProxy proxy) throws Exception {
            input.reset();
            input.calls = 0;
            output.reset();
            SocksRequest request = SocksRequest.authenticate(proxy, this, PASSWORD);
            request.writeVlessHeader(output, ID);
            request.reply(0);
            if (input.available() != 0 || output.size() != 40) throw new AssertionError();
            sink = output.size();
        }
    }

    public static void main(String[] args) throws Exception {
        ThreadMXBean bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        bean.setThreadAllocatedMemoryEnabled(true);
        long id = Thread.currentThread().getId();
        int n = 50000;
        long[] times = new long[9];
        try (Client client = new Client(); LocalProxy proxy = new LocalProxy(0, () -> {})) {
            for (int i = 0; i < n; i++) client.run(proxy);
            long start = bean.getThreadAllocatedBytes(id);
            for (int round = 0; round < times.length; round++) {
                long t = System.nanoTime();
                for (int i = 0; i < n; i++) client.run(proxy);
                times[round] = (System.nanoTime() - t) / n;
            }
            long allocated = (bean.getThreadAllocatedBytes(id) - start) / (n * times.length);
            Arrays.sort(times);
            System.out.println(client.input.calls + "," + allocated + "," + times[4]);
        }
    }
}
