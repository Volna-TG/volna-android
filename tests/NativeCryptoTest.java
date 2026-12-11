package app.volna;

import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

public final class NativeCryptoTest {
    private static Cipher reference(byte[] key, byte[] iv) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/CTR/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        return cipher;
    }

    private static void requireEqual(byte[] expected, byte[] actual, String operation) {
        if (!Arrays.equals(expected, actual)) throw new AssertionError(operation);
    }

    private static FutureTask<Void> exercisePair(CountDownLatch start, NativeCrypto.Stream first,
                                                NativeCrypto.Stream second) {
        FutureTask<Void> task = new FutureTask<>(() -> {
            start.await();
            byte[] input = new byte[17];
            for (int i = 0; i < 2000; i++) {
                if (NativeCrypto.transcode(first, second, input).length != input.length) {
                    throw new AssertionError("Invalid output size");
                }
            }
            return null;
        });
        Thread worker = new Thread(task);
        worker.setDaemon(true);
        worker.start();
        return task;
    }

    private static void verifyOppositeOrders(byte[] key, byte[] iv) throws Exception {
        NativeCrypto.Stream first = new NativeCrypto.Stream(key, iv);
        NativeCrypto.Stream second = new NativeCrypto.Stream(key, iv);
        CountDownLatch start = new CountDownLatch(1);
        FutureTask<Void> forward = exercisePair(start, first, second);
        FutureTask<Void> reverse = exercisePair(start, second, first);
        start.countDown();
        forward.get(10, TimeUnit.SECONDS);
        reverse.get(10, TimeUnit.SECONDS);
        first.close();
        first.close();
        try {
            NativeCrypto.transcode(first, second, new byte[1]);
            throw new AssertionError("Closed stream accepted");
        } catch (IllegalStateException expected) {
            second.update(new byte[1]);
        } finally {
            second.close();
        }
    }

    private static void verifyInPlace(byte[] clientKey, byte[] upstreamKey, byte[] iv) throws Exception {
        byte[] data = new byte[NativeCrypto.BUFFER_BYTES];
        byte[] plainOut = new byte[data.length];
        Cipher client = reference(clientKey, iv);
        Cipher upstream = reference(upstreamKey, iv);
        try (NativeCrypto.Stream decrypt = new NativeCrypto.Stream(clientKey, iv);
             NativeCrypto.Stream encrypt = new NativeCrypto.Stream(upstreamKey, iv)) {
            for (int size : new int[]{1, 15, 16, 17, 64, 65, 256, 257, 1024, 1025, 4095, 4096, 4097, 8192, 8193, data.length, 23}) {
                byte[] plain = new byte[size];
                for (int i = 0; i < size; i++) plain[i] = (byte) (i - size);
                Arrays.fill(data, (byte) 109);
                Arrays.fill(plainOut, (byte) 110);
                System.arraycopy(client.update(plain), 0, data, 0, size);
                byte[] capture = (size & 1) == 1 ? plainOut : null;
                NativeCrypto.transcodeBuffer(decrypt, encrypt, data, size, capture);
                requireEqual(upstream.update(plain), Arrays.copyOf(data, size), "in-place encrypted");
                if (capture != null) requireEqual(plain, Arrays.copyOf(capture, size), "in-place plaintext");
                if (size < data.length && (data[size] != 109 || plainOut[size] != 110))
                    throw new AssertionError("Bytes outside the active region changed");
            }
        }
    }

    public static void main(String[] args) throws Exception {
        byte[] clientKey = new byte[32];
        byte[] upstreamKey = new byte[32];
        byte[] iv = new byte[16];
        Arrays.fill(upstreamKey, (byte) 17);
        verifyOppositeOrders(clientKey, iv);
        verifyInPlace(clientKey, upstreamKey, iv);
        Cipher client = reference(clientKey, iv);
        Cipher upstream = reference(upstreamKey, iv);
        try (NativeCrypto.Stream decrypt = new NativeCrypto.Stream(clientKey, iv);
             NativeCrypto.Stream encrypt = new NativeCrypto.Stream(upstreamKey, iv)) {
            for (int size : new int[]{1, 15, 16, 17, 255, 4096}) {
                byte[] plain = new byte[size];
                for (int i = 0; i < size; i++) plain[i] = (byte) (size + i);
                byte[] input = client.update(plain);
                byte[] expected = upstream.update(plain);
                if ((size & 1) == 0) {
                    requireEqual(expected, NativeCrypto.transcode(decrypt, encrypt, input), "transcode");
                } else {
                    byte[][] packet = NativeCrypto.transcodePacket(decrypt, encrypt, input);
                    if (packet.length != 2) throw new AssertionError("packet fields");
                    requireEqual(plain, packet[0], "plain");
                    requireEqual(expected, packet[1], "encrypted");
                }
            }
        }
    }
}
