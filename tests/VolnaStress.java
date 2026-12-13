package app.volna;

import java.io.DataInputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

public final class VolnaStress {
    private static Cipher reference(byte[] key, byte[] iv) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/CTR/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        return cipher;
    }

    private static long transfer(int seed) throws Exception {
        Random random = new Random(seed);
        byte[] key = new byte[32], otherKey = new byte[32], iv = new byte[16];
        byte[] packet = new byte[16384], clear = new byte[16384], captured = new byte[16384];
        byte[] expected = new byte[16384];
        random.nextBytes(clear);
        long total = 0;
        for (int round = 0; round < 256; round++) {
            random.nextBytes(key);
            random.nextBytes(otherKey);
            random.nextBytes(iv);
            Cipher first = reference(key, iv), second = reference(otherKey, iv);
            try (NativeCrypto.Stream dec = new NativeCrypto.Stream(key, iv);
                 NativeCrypto.Stream enc = new NativeCrypto.Stream(otherKey, iv)) {
                for (int part = 0; part < 64; part++) {
                    int n = 1 + random.nextInt(packet.length);
                    if (first.update(clear, 0, n, packet) != n || second.update(clear, 0, n, expected) != n)
                        throw new AssertionError("Reference output incomplete");
                    boolean copy = part % 3 == 0;
                    NativeCrypto.transcodeBuffer(dec, enc, packet, n, copy ? captured : null);
                    if (!Arrays.equals(packet, 0, n, expected, 0, n) ||
                        (copy && !Arrays.equals(captured, 0, n, clear, 0, n)))
                        throw new AssertionError("Stream " + seed + " round " + round + " chunk " + part);
                    total += n;
                }
            }
        }
        return total;
    }

    private static void routeChanges() throws Exception {
        AtomicBoolean failed = new AtomicBoolean();
        try (LocalProxy proxy = new LocalProxy(0, () -> failed.set(true))) {
            for (int round = 0; round < 256; round++) {
                int marker = round;
                proxy.setRoute(socket -> {
                    java.util.concurrent.CountDownLatch stopped = new java.util.concurrent.CountDownLatch(1);
                    proxy.upload(() -> {
                        try {
                            socket.getOutputStream().write(marker);
                            socket.getInputStream().read();
                        } catch (java.io.IOException closed) {
                            if (!socket.isClosed()) failed.set(true);
                        } finally {
                            stopped.countDown();
                        }
                    });
                    if (!stopped.await(5, TimeUnit.SECONDS)) failed.set(true);
                });
                List<Socket> clients = new ArrayList<>();
                try {
                    for (int j = 0; j < 8; j++) {
                        Socket client = new Socket();
                        clients.add(client);
                        client.setSoTimeout(3000);
                        client.connect(new InetSocketAddress("127.0.0.1", proxy.port()), 3000);
                        if (new DataInputStream(client.getInputStream()).readUnsignedByte() != marker)
                            throw new AssertionError("Wrong route");
                    }
                    proxy.setRoute(null);
                    for (Socket client : clients)
                        if (client.getInputStream().read() != -1) throw new AssertionError("Old route still active");
                } finally {
                    for (Socket client : clients) client.close();
                }
            }
        }
        if (failed.get()) throw new AssertionError("Listener failure");
    }

    public static void main(String[] args) throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(8);
        try {
            List<Future<Long>> work = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                int seed = i;
                work.add(workers.submit(() -> transfer(seed)));
            }
            routeChanges();
            long bytes = 0;
            for (Future<Long> result : work) bytes += result.get(90, TimeUnit.SECONDS);
            System.out.println("verified " + bytes + " bytes, 131072 chunks, 2048 pairs, 2048 local connections");
        } finally {
            workers.shutdownNow();
        }
        for (int i = 0; i < 100; i++) {
            boolean gone = Thread.getAllStackTraces().keySet().stream()
                    .noneMatch(thread -> thread.getName().startsWith("volna-local-"));
            if (gone) return;
            Thread.sleep(20);
        }
        throw new AssertionError("Local proxy threads did not terminate");
    }
}
