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
        frame[25] ^= 1;
        TelegramProbe.Reply response = probe.reply();
        response.append(frame, response.remaining(frame.length));
        if (response.valid()) throw new AssertionError("Accepted mismatched nonce");
    }
}
