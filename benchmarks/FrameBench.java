package app.volna;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

public final class FrameBench {
    private static volatile int sink;

    private static void run(int size, int frames) throws Exception {
        byte[] key = new byte[32], iv = new byte[16];
        Cipher encrypt = Cipher.getInstance("AES/CTR/NoPadding");
        encrypt.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        int count = 8 * 1024 * 1024 / size;
        byte[][] packets = new byte[count][];
        byte[] input = new byte[size];
        int frameSize = size / frames;
        for (int i = 0; i < size; i += frameSize) {
            input[i] = (byte)(frameSize - 4);
            input[i + 1] = (byte)((frameSize - 4) >>> 8);
        }
        for (int i = 0; i < count; i++) packets[i] = encrypt.update(input);
        long[] samples = new long[9];
        ThreadMXBean bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        bean.setThreadAllocatedMemoryEnabled(true);
        long id = Thread.currentThread().getId();
        long bytes = 0;
        int capacity = 0;
        for (int round = -6; round < samples.length; round++) {
            TgWebMsgSplitter splitter = new TgWebMsgSplitter(0xeeeeeeee);
            int[] seen = {0, 0};
            TgWebMsgSplitter.Sink output = (data, pos, len, last) -> {
                if (!last || len != frameSize) throw new AssertionError("Unexpected frame");
                seen[0]++;
                seen[1] ^= data[pos + len - 1];
            };
            try (NativeCrypto.Stream dec = new NativeCrypto.Stream(key, iv);
                 NativeCrypto.Stream enc = new NativeCrypto.Stream(key, iv)) {
                long before = bean.getThreadAllocatedBytes(id);
                long start = System.nanoTime();
                for (byte[] packet : packets) {
                    splitter.transcode(dec, enc, packet, size, output);
                }
                long elapsed = System.nanoTime() - start;
                if (round >= 0) {
                    samples[round] = elapsed;
                    bytes += bean.getThreadAllocatedBytes(id) - before;
                }
                capacity = splitter.index.length * Integer.BYTES;
                if (seen[0] != count * frames) throw new AssertionError("Wrong number of frames");
                sink ^= seen[1];
            }
        }
        Arrays.sort(samples);
        System.out.printf(java.util.Locale.ROOT, "%d,%d,%.1f,%.2f,%d%n", size, frames,
            samples[4] / (double) count, bytes / (double) (samples.length * count), capacity);
    }

    public static void main(String[] args) throws Exception {
        for (int size : new int[]{64, 1100, 4500, 16384}) run(size, 1);
        run(4096, 8);
        run(16384, 256);
    }
}
