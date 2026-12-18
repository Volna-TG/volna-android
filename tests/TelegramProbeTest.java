package app.volna;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public final class TelegramProbeTest {
    public static void main(String[] args) throws Exception {
        TelegramProbe probe = new TelegramProbe();
        byte[] nonce = java.util.Arrays.copyOfRange(probe.request(), 25, 41);
        ByteBuffer reply = ByteBuffer.allocate(85).order(ByteOrder.LITTLE_ENDIAN);
        reply.put((byte) 21).putLong(0).putLong(0).putInt(64).putInt(0x05162463).put(nonce);
        reply.put(new byte[16]).put((byte) 8).putLong(12).put(new byte[3]);
        reply.putInt(0x1cb5c415).putInt(1).putLong(42);
        byte[] frame = reply.array();
        for (int first : new int[]{1, 13, 40, 85}) {
            TelegramProbe.Reply response = probe.reply();
            int firstTake = response.remaining(first);
            response.append(frame, firstTake);
            if (!response.complete()) {
                byte[] tail = java.util.Arrays.copyOfRange(frame, first, frame.length);
                response.append(tail, response.remaining(tail.length));
            }
            if (!response.valid()) throw new AssertionError("Rejected valid response split at " + first);
        }
        for (int step : new int[]{5, 95, 550}) {
            java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong();
            java.io.InputStream input = new java.io.ByteArrayInputStream(frame) {
                @Override public int read(byte[] b, int off, int len) {
                    clock.addAndGet(step);
                    return super.read(b, off, 1);
                }
            };
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            boolean passed = probe.check(input, out, timeout -> {
                if (timeout != 3700 - clock.get()) throw new AssertionError("Wrong deadline");
            }, clock::get, 3700);
            if (passed != (step == 5)) throw new AssertionError("Probe missed its total timeout");
            if (clock.get() > 3700 + step) throw new AssertionError("Late read");
            byte[] written = out.toByteArray();
            if (written.length != 42 || written[0] != (byte) 0xef || written[1] != 10
                    || !java.util.Arrays.equals(nonce, java.util.Arrays.copyOfRange(written, 26, 42)))
                throw new AssertionError("Malformed query");
        }
        for (int n : new int[]{0, 1, 39, 40}) {
            java.io.InputStream truncated = new java.io.ByteArrayInputStream(frame, 0, n);
            if (probe.check(truncated, new java.io.ByteArrayOutputStream(), t -> {}, () -> 1000, 3700))
                throw new AssertionError("Truncated reply");
        }
        frame[25] ^= 1;
        TelegramProbe.Reply response = probe.reply();
        response.append(frame, response.remaining(frame.length));
        if (response.valid()) throw new AssertionError("Accepted mismatched nonce");
    }
}
