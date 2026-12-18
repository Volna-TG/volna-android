package app.volna;

import java.util.Objects;

public final class NativeCrypto {
    static final int BUFFER_BYTES = 16 * 1024;

    static { System.loadLibrary("volna_core"); }

    private NativeCrypto() {}

    public static void initialize() {}

    static Stream handshakeStream(byte[] packet, boolean reverse) {
        if (packet.length != 64) throw new IllegalArgumentException("Invalid handshake length");
        return new Stream(createHandshake(packet, reverse));
    }

    static void encryptHandshakeTail(Stream stream, byte[] packet) {
        if (packet.length != 64) throw new IllegalArgumentException("Invalid handshake length");
        byte[] encrypted = stream.update(packet);
        System.arraycopy(encrypted, 56, packet, 56, 8);
        java.util.Arrays.fill(encrypted, (byte) 0);
    }

    static native void copyMasked(byte[] source, int offset, byte[] target, int start, int length, int mask);

    private static native long createHandshake(byte[] packet, boolean reverse);
    private static native long create(byte[] key, byte[] iv);
    private static native byte[] apply(long handle, byte[] input);
    private static native void release(long handle);
    private static native byte[] transcodeNative(long decrypt, long encrypt, byte[] input);
    private static native byte[][] transcodePacketNative(long decrypt, long encrypt, byte[] input);
    private static native boolean transcodeBufferNative(long decrypt, long encrypt, byte[] data, int length, byte[] plain);
    private static final int[] COMPLETE_FRAME = new int[0];
    private static native int[] transcodeFramesNative(long decrypt, long encrypt, byte[] data, int length,
            boolean abridged, int remaining, int partial, int header, int[] index, int[] complete);

    static int[] transcodeFrames(Stream decrypt, Stream encrypt, byte[] data, int length, TgWebMsgSplitter frames) {
        return withPair(decrypt, encrypt, data, length, frames, (dec, enc, bytes, n, state) ->
                transcodeFramesNative(dec, enc, bytes, n, state.abridged, state.index[0],
                        state.index[1], state.index[2], state.index, COMPLETE_FRAME));
    }

    public static native int[] parseHandshake(byte[] raw, byte[] secret);

    static void transcodeBuffer(Stream decrypt, Stream encrypt, byte[] data, int length, byte[] plain) {
        if (length < 0 || length > data.length || length > BUFFER_BYTES
                || (plain != null && (plain == data || length > plain.length)))
            throw new IllegalArgumentException("Invalid transcode buffer");
        withPair(decrypt, encrypt, data, length, plain, NativeCrypto::transcodeBuffer);
    }

    public static byte[] transcode(Stream decrypt, Stream encrypt, byte[] input) {
        return withPair(decrypt, encrypt, input, input.length, null,
                (dec, enc, data, length, plain) -> transcodeNative(dec, enc, data));
    }

    public static byte[][] transcodePacket(Stream decrypt, Stream encrypt, byte[] input) {
        return withPair(decrypt, encrypt, input, input.length, null,
                (dec, enc, data, length, plain) -> transcodePacketNative(dec, enc, data));
    }

    private static Boolean transcodeBuffer(long decrypt, long encrypt, byte[] data, int length, byte[] plain) {
        return transcodeBufferNative(decrypt, encrypt, data, length, plain) ? Boolean.TRUE : null;
    }

    private interface PairOperation<T, S> {
        T apply(long decrypt, long encrypt, byte[] input, int length, S state);
    }

    private static <T, S> T withPair(Stream decrypt, Stream encrypt, byte[] input, int length, S state, PairOperation<T, S> operation) {
        if (decrypt == encrypt) throw new IllegalStateException("Нужны два разных потока");

        Stream first = decrypt.order < encrypt.order ? decrypt : encrypt;
        Stream second = first == decrypt ? encrypt : decrypt;
        synchronized (first) {
            synchronized (second) {
                Objects.requireNonNull(input);
                long decryptHandle = decrypt.openHandle();
                long encryptHandle = encrypt.openHandle();
                boolean complete = false;
                try {
                    T result = operation.apply(decryptHandle, encryptHandle, input, length, state);
                    if (result == null) throw new IllegalStateException("Не удалось обработать данные");
                    complete = true;
                    return result;
                } finally {
                    if (!complete) {

                        first.close();
                        second.close();
                    }
                }
            }
        }
    }

    public static final class Stream implements AutoCloseable {
        private final long order;
        private long handle;

        Stream(byte[] key, byte[] iv) {
            this(create(key, iv));
        }

        private Stream(long id) {
            handle = id;
            if (handle == 0) throw new IllegalStateException("Не удалось создать шифрование");
            order = handle;
        }

        private long openHandle() {
            if (handle == 0) throw new IllegalStateException("Соединение закрыто");
            return handle;
        }

        public synchronized byte[] update(byte[] bytes) {
            Objects.requireNonNull(bytes);
            long active = openHandle();
            boolean complete = false;
            try {
                byte[] result = apply(active, bytes);
                if (result == null) throw new IllegalStateException("Не удалось обработать данные");
                complete = true;
                return result;
            } finally {
                if (!complete) close();
            }
        }

        @Override public synchronized void close() {
            if (handle != 0) {
                release(handle);
                handle = 0;
            }
        }
    }
}
