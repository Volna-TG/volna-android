package app.volna;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.SecureRandom;
import java.util.Arrays;

final class TelegramProbe {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final byte[] nonce = new byte[16];

    TelegramProbe() { RANDOM.nextBytes(nonce); }

    byte[] request() {
        ByteBuffer packet = ByteBuffer.allocate(41).order(ByteOrder.LITTLE_ENDIAN);
        packet.put((byte) 10).putLong(0).putLong((System.currentTimeMillis() / 1000) << 32)
                .putInt(20).putInt(0xbe7e8ef1).put(nonce);
        return packet.array();
    }

    Reply reply() { return new Reply(); }

    final class Reply {
        private final byte[] prefix = new byte[41];
        private int length;

        boolean complete() { return length == prefix.length; }

        int remaining(int available) { return Math.min(available, prefix.length - length); }

        void append(byte[] packet, int size) {
            System.arraycopy(packet, 0, prefix, length, size);
            length += size;
        }

        boolean valid() {
            int size = prefix[0] & 255;
            return complete() && size >= 10 && size < 127 && accepts(Arrays.copyOfRange(prefix, 1, prefix.length));
        }
    }

    boolean accepts(byte[] message) {
        if (message.length < 40) return false;
        ByteBuffer data = ByteBuffer.wrap(message).order(ByteOrder.LITTLE_ENDIAN);
        return data.getLong(0) == 0L && data.getInt(20) == 0x05162463
                && Arrays.equals(nonce, Arrays.copyOfRange(message, 24, 40));
    }
}
