package app.volna;

import java.io.IOException;

final class TgWebMsgSplitter {
    interface Sink {
        void write(byte[] buffer, int offset, int length, boolean last) throws IOException;
    }

    final boolean abridged;
    int[] index = new int[8];
    private final byte[] encryptedHeader = new byte[4];

    TgWebMsgSplitter(int tag) {
        abridged = tag == 0xefefefef;
        if (!abridged && tag != 0xeeeeeeee && tag != 0xdddddddd) index[0] = -1;
    }

    boolean transcode(NativeCrypto.Stream decrypt, NativeCrypto.Stream encrypt, byte[] data, int length, Sink sink)
            throws IOException {
        if (length < 0 || length > data.length || length > NativeCrypto.BUFFER_BYTES)
            throw new IllegalArgumentException("Invalid frame buffer length");
        if (length == 0) return false;
        int remaining = index[0];
        if (remaining < 0 || remaining >= length) {
            NativeCrypto.transcodeBuffer(decrypt, encrypt, data, length, null);
            if (remaining >= 0) index[0] -= length;
            sink.write(data, 0, length, index[0] <= 0);
            return index[0] <= 0;
        }

        int carried = index[1];
        int[] next = NativeCrypto.transcodeFrames(decrypt, encrypt, data, length, this);
        if (next.length == 0) {
            sink.write(data, 0, length, true);
            return true;
        }
        index = next;
        int pending = index[1], boundaries = index[3];
        int start = 0;
        if (carried > 0) {
            if (pending == carried + length) {
                System.arraycopy(data, 0, encryptedHeader, carried, length);
                return false;
            }
            boolean invalid = boundaries > 0 && index[4] == 0;
            sink.write(encryptedHeader, 0, carried, invalid);
            if (invalid) start++;
        }
        int offset = 0;
        for (int i = start; i < boundaries; i++) {
            int end = index[4 + i];
            sink.write(data, offset, end - offset, true);
            offset = end;
        }
        int end = length - pending;
        if (offset < end) sink.write(data, offset, end - offset, false);
        if (pending != 0) System.arraycopy(data, end, encryptedHeader, 0, pending);
        return boundaries != 0;
    }

    void finish(Sink sink) throws IOException {
        if (index[1] > 0 || index[0] > 0) sink.write(encryptedHeader, 0, index[1], true);
        java.util.Arrays.fill(index, 0);
        java.util.Arrays.fill(encryptedHeader, (byte) 0);
    }
}
