package app.volna;

import java.io.IOException;

final class TgWebMsgSplitter {
    interface Sink {
        void write(byte[] buffer, int offset, int length, boolean last) throws IOException;
    }

    private static final int LIMIT = 16 * 1024 * 1024;
    private final boolean abridged;
    private final byte[] header = new byte[4];
    private final byte[] encryptedHeader = new byte[4];
    private int headerSize;
    private int remaining;
    private boolean passthrough;

    TgWebMsgSplitter(int tag) {
        abridged = tag == 0xefefefef;
        passthrough = !abridged && tag != 0xeeeeeeee && tag != 0xdddddddd;
    }

    boolean needsPlaintext(int length) {
        return !passthrough && length > remaining;
    }

    void split(byte[] encrypted, byte[] plain, int length, Sink sink) throws IOException {
        if (length < 0 || length > encrypted.length || (needsPlaintext(length) && (plain == null || length > plain.length)))
            throw new IllegalArgumentException("Invalid frame buffer length");
        for (int offset = 0; offset < length;) {
            int start = offset;
            if (passthrough) {
                sink.write(encrypted, start, length - start, true);
                return;
            }
            if (remaining == 0) {
                int carried = headerSize;
                while (offset < length && headerSize < headerLength()) {
                    header[headerSize] = plain[offset];
                    encryptedHeader[headerSize++] = encrypted[offset++];
                }
                if (headerSize < headerLength()) return;

                int payload = payloadLength();
                if (payload <= 0 || payload > LIMIT - headerSize) {
                    if (carried > 0) sink.write(encryptedHeader, 0, carried, true);
                    headerSize = 0;
                    passthrough = true;
                    sink.write(encrypted, start, length - start, true);
                    return;
                }
                remaining = payload;
                headerSize = 0;
                if (carried > 0) sink.write(encryptedHeader, 0, carried, false);
            }
            int count = Math.min(length - offset, remaining);
            remaining -= count;
            offset += count;
            sink.write(encrypted, start, offset - start, remaining == 0);
        }
    }

    private int headerLength() {
        if (!abridged) return 4;
        return headerSize == 0 || (header[0] & 127) != 127 ? 1 : 4;
    }

    private int payloadLength() {
        if (abridged) {
            int words = headerSize == 1 ? header[0] & 127 :
                    (header[1] & 255) | ((header[2] & 255) << 8) | ((header[3] & 255) << 16);
            return words * 4;
        }
        return (header[0] & 255) | ((header[1] & 255) << 8)
                | ((header[2] & 255) << 16) | ((header[3] & 127) << 24);
    }

    void finish(Sink sink) throws IOException {
        if (headerSize > 0 || remaining > 0) sink.write(encryptedHeader, 0, headerSize, true);
        headerSize = 0;
        remaining = 0;
    }
}
