package app.volna;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.SecureRandom;
import java.util.function.LongSupplier;

final class TelegramProbe {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final byte[] nonce = new byte[16];

    TelegramProbe() { RANDOM.nextBytes(nonce); }

    byte[] request() { return request(false); }

    private byte[] request(boolean transport) {
        ByteBuffer packet = ByteBuffer.allocate(transport ? 42 : 41).order(ByteOrder.LITTLE_ENDIAN);
        if (transport) packet.put((byte) 0xef);
        packet.put((byte) 10).putLong(0).putLong((System.currentTimeMillis() / 1000) << 32)
                .putInt(20).putInt(0xbe7e8ef1).put(nonce);
        return packet.array();
    }

    interface Timeout { void set(int millis) throws IOException; }

    boolean check(InputStream input, OutputStream output, Timeout timeout, LongSupplier clock, int budget)
            throws IOException {
        long deadline = clock.getAsLong() + budget;
        output.write(request(true));
        Reply response = reply();
        while (!response.complete()) {
            long remaining = deadline - clock.getAsLong();
            if (remaining <= 0) return false;
            timeout.set((int) Math.min(remaining, budget));
            int n = input.read(response.prefix, response.length, response.prefix.length - response.length);
            if (n <= 0) return false;
            response.length += n;
            if (!response.validSize()) return false;
        }
        return clock.getAsLong() <= deadline && response.valid();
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

        private boolean validSize() {
            int size = prefix[0] & 255;
            return size >= 10 && size < 127;
        }

        boolean valid() {
            return complete() && validSize() && accepts(prefix, 1);
        }
    }

    boolean accepts(byte[] message) {
        return accepts(message, 0);
    }

    private boolean accepts(byte[] message, int offset) {
        if (message.length - offset < 40) return false;
        ByteBuffer data = ByteBuffer.wrap(message).order(ByteOrder.LITTLE_ENDIAN);
        if (data.getLong(offset) != 0L || data.getInt(offset + 20) != 0x05162463) return false;
        int difference = 0;
        for (int i = 0; i < nonce.length; i++) difference |= nonce[i] ^ message[offset + 24 + i];
        return difference == 0;
    }
}
