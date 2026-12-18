package app.volna;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

public final class FramingTest {
    private static final class Messages implements TgWebMsgSplitter.Sink {
        final List<byte[]> messages = new ArrayList<>();
        private final ByteArrayOutputStream current = new ByteArrayOutputStream();

        @Override public void write(byte[] buffer, int offset, int length, boolean last) {
            current.write(buffer, offset, length);
            if (last) {
                messages.add(current.toByteArray());
                current.reset();
            }
        }
    }

    private static final class Tunnel implements AutoCloseable {
        private final Cipher source = Cipher.getInstance("AES/CTR/NoPadding");
        private final Cipher destination = Cipher.getInstance("AES/CTR/NoPadding");
        private final NativeCrypto.Stream up, down;
        private final TgWebMsgSplitter splitter;

        Tunnel(int tag) throws Exception {
            byte[] key = new byte[32], iv = new byte[16];
            new Random(503).nextBytes(key);
            source.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
            up = new NativeCrypto.Stream(key, iv);
            new Random(701).nextBytes(key);
            destination.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
            down = new NativeCrypto.Stream(key, iv);
            splitter = new TgWebMsgSplitter(tag);
        }

        boolean send(byte[] data, TgWebMsgSplitter.Sink sink) throws Exception {
            source.update(data, 0, data.length, data);
            return splitter.transcode(up, down, data, data.length, sink);
        }

        @Override public void close() {
            up.close();
            down.close();
        }
    }

    private static void verify(int tag, int[] sizes, int seed) throws Exception {
        Random random = new Random(seed);
        ByteArrayOutputStream input = new ByteArrayOutputStream();
        List<byte[]> expected = new ArrayList<>();
        try (Tunnel tunnel = new Tunnel(tag)) {
            for (int words : sizes) {
                int header = tag == 0xefefefef && words < 127 ? 1 : 4;
                byte[] frame = new byte[header + words * 4];
                random.nextBytes(frame);
                if (tag == 0xefefefef) {
                    frame[0] = (byte)(header == 1 ? words : 127);
                    if (header == 4) for (int j=0; j<3; j++) frame[1+j] = (byte)(words >>> (8*j));
                    if (random.nextBoolean()) frame[0] |= (byte) 128;
                } else {
                    for (int j=0; j<4; j++) frame[j] = (byte)((words*4) >>> (8*j));
                    if (random.nextBoolean()) frame[3] |= (byte) 128;
                }
                input.write(frame, 0, frame.length);
                expected.add(tunnel.destination.update(frame));
            }
            byte[] bytes = input.toByteArray();
            Messages received = new Messages();
            for (int at=0; at<bytes.length;) {
                int step = seed == 0 ? 1 : seed == -1 ? 16384 : random.nextInt(4096)+1;
                int end = Math.min(bytes.length, at + step);
                int before = received.messages.size();
                boolean ended = tunnel.send(Arrays.copyOfRange(bytes, at, end), received);
                if (ended != (received.messages.size() != before)) throw new AssertionError("Wrong completion flag");
                at=end;
            }
            int count = received.messages.size();
            tunnel.splitter.finish(received);
            if (count != expected.size() || received.messages.size() != expected.size())
                throw new AssertionError("Unexpected frame count");
            for (int i=0; i<expected.size(); i++) {
                if (!Arrays.equals(received.messages.get(i), expected.get(i)))
                    throw new AssertionError("Wrong boundary at frame " + i);
            }
        }
    }

    private static void verifyLargeMessage() throws Exception {
        int length = 16 * 1024 * 1024;
        byte[] chunk = new byte[16 * 1024];
        int payload = length - 4;
        for (int i = 0; i < 4; i++) chunk[i] = (byte) (payload >>> (i * 8));
        int[] received = {0, 0};
        TgWebMsgSplitter.Sink sink = (buffer, offset, size, last) -> {
            if (buffer != chunk || size > chunk.length) throw new AssertionError("Unexpected frame allocation");
            received[0] += size;
            if (last) received[1]++;
        };
        try (Tunnel tunnel = new Tunnel(0xdddddddd)) {
            int[] initial = tunnel.splitter.index;
            tunnel.send(chunk, sink);
            if (received[0] != chunk.length || received[1] != 0) throw new AssertionError("Streaming did not start");
            if (tunnel.splitter.index[0] != length - chunk.length) throw new AssertionError("Wrong remaining length");
            for (int i = chunk.length; i < length; i += chunk.length) tunnel.send(chunk, sink);
            if (tunnel.splitter.index != initial) throw new AssertionError("Unnecessary index growth");
            tunnel.splitter.finish(sink);
        }
        if (received[0] != length || received[1] != 1) throw new AssertionError("Large message boundary");
    }

    public static void main(String[] args) throws Exception {
        for (int tag : new int[]{0xdddddddd, 0xeeeeeeee, 0xefefefef}) {
            for (int seed = 0; seed < 20; seed++) verify(tag, new int[]{1,126,127,5,700,4}, seed);
            int[] dense = new int[3500];
            Arrays.fill(dense, 1);
            verify(tag, dense, -1);
        }
        Messages parts = new Messages();
        try (Tunnel invalid = new Tunnel(0xdddddddd)) {
            byte[] first = new byte[]{0}, second = new byte[]{0,0,0,0};
            byte[] expectedFirst = invalid.destination.update(first);
            byte[] expectedSecond = invalid.destination.update(second);
            invalid.send(first, parts);
            invalid.send(second, parts);
            if (parts.messages.size() != 2 || !Arrays.equals(expectedFirst, parts.messages.get(0)) ||
                    !Arrays.equals(expectedSecond, parts.messages.get(1))) throw new AssertionError("Invalid header");
        }
        Messages tail = new Messages();
        try (Tunnel incomplete = new Tunnel(0xeeeeeeee)) {
            byte[] header = new byte[]{32,0}, expected = incomplete.destination.update(header);
            incomplete.send(header, tail);
            incomplete.splitter.finish(tail);
            if (!Arrays.equals(tail.messages.get(0), expected)) throw new AssertionError("Incomplete header");
        }
        verifyLargeMessage();
    }
}
