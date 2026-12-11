package app.volna;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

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

    private static void verify(int tag, int[] sizes, int seed) throws IOException {
        Random random = new Random(seed);
        ByteArrayOutputStream input = new ByteArrayOutputStream();
        List<byte[]> expected = new ArrayList<>();
        for (int words : sizes) {
            int header = tag == 0xefefefef && words < 127 ? 1 : 4;
            byte[] frame = new byte[header + words * 4];
            random.nextBytes(frame);
            if (tag == 0xefefefef) {
                frame[0] = (byte)(header == 1 ? words : 127);
                if (header == 4) for (int j=0; j<3; j++) frame[1+j] = (byte)(words >>> (8*j));
            } else {
                for (int j=0; j<4; j++) frame[j] = (byte)((words*4) >>> (8*j));
            }
            input.write(frame,0,frame.length);
            for (int j=0; j<frame.length; j++) frame[j] ^= 0x55;
            expected.add(frame);
        }
        TgWebMsgSplitter splitter = new TgWebMsgSplitter(tag);
        byte[] bytes = input.toByteArray();
        Messages received = new Messages();
        for (int at=0; at<bytes.length;) {
            int end = Math.min(bytes.length, at + (seed==0 ? 1 : random.nextInt(4096)+1));
            byte[] plain = Arrays.copyOfRange(bytes,at,end), encrypted = plain.clone();
            for (int j=0;j<encrypted.length;j++) encrypted[j] ^= 0x55;
            if (!splitter.needsPlaintext(encrypted.length)) plain = null;
            splitter.split(encrypted, plain, encrypted.length, received);
            at=end;
        }
        int count = received.messages.size();
        splitter.finish(received);
        List<byte[]> actual = received.messages;
        if (count != expected.size() || actual.size() != expected.size()) throw new AssertionError();
        for (int i=0;i<actual.size();i++) if (!Arrays.equals(actual.get(i),expected.get(i))) throw new AssertionError();
    }

    private static void verifyLargeMessage() throws IOException {
        int length = 16 * 1024 * 1024;
        byte[] chunk = new byte[16 * 1024];
        int payload = length - 4;
        for (int i = 0; i < 4; i++) chunk[i] = (byte) (payload >>> (i * 8));
        TgWebMsgSplitter splitter = new TgWebMsgSplitter(0xdddddddd);
        int[] received = {0, 0};
        TgWebMsgSplitter.Sink sink = (buffer, offset, size, last) -> {
            if (buffer != chunk || size > chunk.length) throw new AssertionError("Unexpected frame allocation");
            received[0] += size;
            if (last) received[1]++;
        };
        splitter.split(chunk, chunk, chunk.length, sink);
        if (received[0] != chunk.length || received[1] != 0) throw new AssertionError("Streaming did not start");
        if (splitter.needsPlaintext(chunk.length)) throw new AssertionError("Payload-only JNI copy");
        for (int i = chunk.length; i < length; i += chunk.length) splitter.split(chunk, null, chunk.length, sink);
        splitter.finish(sink);
        if (received[0] != length || received[1] != 1) throw new AssertionError("Large message boundary");
    }

    public static void main(String[] args) throws IOException {
        for (int tag : new int[]{0xdddddddd, 0xeeeeeeee, 0xefefefef})
            for (int seed = 0; seed < 20; seed++) verify(tag, new int[]{1,126,127,5,700,4}, seed);
        Messages parts = new Messages();
        TgWebMsgSplitter invalid = new TgWebMsgSplitter(0xdddddddd);
        invalid.split(new byte[]{1}, new byte[]{0}, 1, parts);
        invalid.split(new byte[]{2,3,4,5}, new byte[]{0,0,0,0}, 4, parts);
        if (parts.messages.size() != 2 || parts.messages.get(0)[0] != 1 || parts.messages.get(1)[3] != 5)
            throw new AssertionError();
        Messages tail = new Messages();
        TgWebMsgSplitter incomplete = new TgWebMsgSplitter(0xeeeeeeee);
        incomplete.split(new byte[]{11,12}, new byte[]{32,0}, 2, tail);
        incomplete.finish(tail);
        if (!Arrays.equals(tail.messages.get(0), new byte[]{11,12})) throw new AssertionError();
        verifyLargeMessage();
    }
}
