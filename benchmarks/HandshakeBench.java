package app.volna;
import java.util.Arrays;
public final class HandshakeBench {
    static volatile int sink;
    public static void main(String[] args) {
        byte[] init = new byte[64];
        long[] times = new long[9];
        int n = 25000;
        for (int round=-3; round<times.length; round++) {
            long start = System.nanoTime();
            for (int i=0; i<n; i++) {
                init[8] = (byte)i;
                try (NativeCrypto.Stream stream = NativeCrypto.handshakeStream(init, false)) {
                    sink ^= stream.update(init)[42];
                }
            }
            if (round>=0) times[round] = (System.nanoTime()-start)/n;
        }
        Arrays.sort(times);
        System.out.println("create/update64/close ns " + Arrays.toString(times));
    }
}
