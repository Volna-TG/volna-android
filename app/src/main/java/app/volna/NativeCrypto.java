package app.volna;

import java.util.Objects;

public final class NativeCrypto {
    static { System.loadLibrary("volna_core"); }

    private NativeCrypto() {}

    public static void initialize() {}

    private static native long create(byte[] key, byte[] iv);
    private static native byte[] apply(long handle, byte[] input);
    private static native void release(long handle);
    private static native byte[] transcodeNative(long decrypt, long encrypt, byte[] input);
    private static native byte[][] transcodePacketNative(long decrypt, long encrypt, byte[] input);
    public static native int[] parseHandshake(byte[] raw, byte[] secret);

    public static byte[] transcode(Stream decrypt, Stream encrypt, byte[] input) {
        return withPair(decrypt, encrypt, input, NativeCrypto::transcodeNative);
    }

    public static byte[][] transcodePacket(Stream decrypt, Stream encrypt, byte[] input) {
        return withPair(decrypt, encrypt, input, NativeCrypto::transcodePacketNative);
    }

    private interface PairOperation<T> {
        T apply(long decrypt, long encrypt, byte[] input);
    }

    private static <T> T withPair(Stream decrypt, Stream encrypt, byte[] input, PairOperation<T> operation) {
        if (decrypt == encrypt) throw new IllegalStateException("Нужны два разных потока");
        // Both layers lock in creation-handle order, regardless of the direction of traffic.
        Stream first = decrypt.order < encrypt.order ? decrypt : encrypt;
        Stream second = first == decrypt ? encrypt : decrypt;
        synchronized (first) {
            synchronized (second) {
                Objects.requireNonNull(input);
                long decryptHandle = decrypt.openHandle();
                long encryptHandle = encrypt.openHandle();
                boolean complete = false;
                try {
                    T result = operation.apply(decryptHandle, encryptHandle, input);
                    if (result == null) throw new IllegalStateException("Не удалось обработать данные");
                    complete = true;
                    return result;
                } finally {
                    if (!complete) {
                        // A failed native operation may have advanced one cipher.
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
            handle = create(key, iv);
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
