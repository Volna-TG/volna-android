package app.volna;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.concurrent.TimeUnit;



public class RawWebSocket {

    private static final int OP_CONT   = 0x0;
    private static final int OP_TEXT   = 0x1;
    private static final int OP_BINARY = 0x2;
    private static final int OP_CLOSE  = 0x8;
    private static final int OP_PING   = 0x9;
    private static final int OP_PONG   = 0xA;
    private static final int MAX_MESSAGE_BYTES = 16 * 1024 * 1024;

    private static final int READ_BYTES = 4096;
    private static final int INITIAL_WRITE_BYTES = 2048;
    private static final int MAX_WRITE_BYTES = 8192;

    private final byte[] sendMask = new byte[4];
    private byte[] controlPayload;
    private int frameRemaining;
    private int messageBytes;
    private boolean receivingFragments;
    private boolean sendingFragments;
    private boolean outputPending;
    private final InputStream in;
    private final FrameOutput out;
    private final Socket socket;
    private volatile boolean closed = false;
    private static final SecureRandom rng = new SecureRandom();

    RawWebSocket(Socket socket) throws IOException {
        this.socket = socket;
        this.in = new java.io.BufferedInputStream(new FilterInputStream(socket.getInputStream()) {
            @Override public int read(byte[] buffer, int offset, int length) throws IOException {
                if (readDeadline != 0) socket.setSoTimeout(remainingMillis(readDeadline));
                return in.read(buffer, offset, length);
            }
        }, READ_BYTES);
        this.out = new FrameOutput(socket.getOutputStream());
    }

    private long readDeadline;

    void setReadDeadline(int millis) {
        readDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
    }

    private static int remainingMillis(long deadline) throws SocketTimeoutException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw new SocketTimeoutException("WebSocket deadline");
        return (int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining));
    }

    private void enforceReadDeadline() throws SocketTimeoutException {
        if (readDeadline != 0 && readDeadline - System.nanoTime() <= 0)
            throw new SocketTimeoutException("WebSocket read deadline");
    }

    static RawWebSocket cloudflare80(String host, int timeout) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout);
        Socket raw = new Socket();
        try {
            String address = Dns.resolve(host, remainingMillis(deadline));
            if (address == null) throw new IOException("DNS: " + host);
            raw.connect(new java.net.InetSocketAddress(address, 80), remainingMillis(deadline));
            raw.setTcpNoDelay(true);
            raw.setKeepAlive(true);
            RawWebSocket ws = new RawWebSocket(raw);
            ws.readDeadline = deadline;
            byte[] keyBytes = new byte[16];
            rng.nextBytes(keyBytes);
            String wsKey = java.util.Base64.getEncoder().encodeToString(keyBytes);
            String expectedAccept = websocketAccept(wsKey);

            StringBuilder req = new StringBuilder();
            req.append("GET /apiws HTTP/1.1\r\n")
                    .append("Host: ").append(host).append("\r\n")
                    .append("Upgrade: websocket\r\n")
                    .append("Connection: Upgrade\r\n")
                    .append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n")
                    .append("Sec-WebSocket-Version: 13\r\n")
                    .append("Sec-WebSocket-Protocol: binary\r\n")
                    .append("Origin: https://web.telegram.org\r\n")
                    .append("User-Agent: Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36\r\n");
            req.append("\r\n");
            ws.out.write(req.toString().getBytes("UTF-8"));
            ws.out.flush();

            int statusCode = 0;
            String statusLine = "";
            boolean firstLine = true;
            String upgradeHeader = "";
            String connectionHeader = "";
            String acceptHeader = "";
            int headerLines = 0;
            int headerChars = 0;
            while (true) {
                ws.enforceReadDeadline();
                String line = readLine(ws.in);
                if (line == null) throw new IOException("Incomplete WebSocket upgrade");
                if (line.isEmpty()) break;
                headerLines++;
                headerChars += line.length();
                if (headerLines > 64 || headerChars > 64 * 1024)
                    throw new IOException("WS response headers too large");
                if (firstLine) {
                    statusLine = line;
                    String[] parts = line.split(" ", 3);
                    if (parts.length >= 2) {
                        try { statusCode = Integer.parseInt(parts[1]); }
                        catch (NumberFormatException ignored) {}
                    }
                    firstLine = false;
                } else {
                    int colon = line.indexOf(':');
                    if (colon > 0) {
                        String name = line.substring(0, colon).trim().toLowerCase(Locale.US);
                        String value = line.substring(colon + 1).trim();
                        if ("upgrade".equals(name)) upgradeHeader = value;
                        else if ("connection".equals(name)) connectionHeader = value;
                        else if ("sec-websocket-accept".equals(name)) acceptHeader = value;
                    }
                }
            }

            if (statusCode == 101) {
                boolean upgradeOk = "websocket".equalsIgnoreCase(upgradeHeader);
                boolean connectionOk = containsUpgrade(connectionHeader);
                boolean acceptOk = constantTimeEquals(expectedAccept, acceptHeader);
                if (!upgradeOk || !connectionOk || !acceptOk) {
                    ws.closeQuiet();
                    throw new IOException("Invalid WebSocket upgrade response");
                }
                ws.enforceReadDeadline();
                ws.readDeadline = 0;
                raw.setSoTimeout(0);
                return ws;
            }

            ws.closeQuiet();
            if (statusCode == 301 || statusCode == 302 || statusCode == 303 ||
                    statusCode == 307 || statusCode == 308) {
                throw new WsRedirectException(statusCode);
            }
            String suffix = statusLine == null || statusLine.isEmpty() ? "" : " (" + statusLine + ")";
            throw new IOException("WS handshake failed: " + statusCode + suffix);
        } catch (Exception e) {
            try { raw.close(); } catch (Exception ignored) {}
            throw e;
        }
    }


    static boolean containsUpgrade(String header) {
        for (String token : header.split(",")) {
            if ("upgrade".equalsIgnoreCase(token.trim())) return true;
        }
        return false;
    }

    private static String websocketAccept(String key) throws Exception {
        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
        byte[] digest = sha1.digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
                .getBytes("ISO-8859-1"));
        return java.util.Base64.getEncoder().encodeToString(digest);
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        try {
            return MessageDigest.isEqual(a.trim().getBytes("US-ASCII"), b.trim().getBytes("US-ASCII"));
        } catch (Exception e) {
            return false;
        }
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') {
                if (sb.length() > 0 && sb.charAt(sb.length() - 1) == '\r') sb.setLength(sb.length() - 1);
                return sb.toString();
            }
            sb.append((char) c);
            if (sb.length() > 8192) throw new IOException("WS header line too long");
        }
        return sb.length() > 0 ? sb.toString() : null;
    }

    public void send(byte[] data) throws IOException {
        synchronized (out) {
            requireOpen();
            if (sendingFragments) throw new IOException("Incomplete outgoing WebSocket message");
            writeFrame(OP_BINARY, true, data, 0, data.length);
            flush();
        }
    }

    void writeFragment(byte[] data, int offset, int length, boolean last) throws IOException {
        synchronized (out) {
            requireOpen();
            writeFrame(sendingFragments ? OP_CONT : OP_BINARY, last, data, offset, length);
            sendingFragments = !last;
        }
    }

    void flush() throws IOException {
        synchronized (out) {
            if (outputPending) {
                out.flush();
                outputPending = false;
            }
        }
    }

    int read(byte[] buffer) throws IOException {
        if (buffer.length == 0) throw new IllegalArgumentException("Empty WebSocket buffer");
        while (!closed) {
            enforceReadDeadline();
            if (frameRemaining > 0) {
                int count = in.read(buffer, 0, Math.min(buffer.length, frameRemaining));
                if (count < 0) throw new IOException("Incomplete WebSocket frame");
                frameRemaining -= count;
                return count;
            }

            int flags = readByte();
            int size = readByte();
            boolean last = (flags & 0x80) != 0;
            int opcode = flags & 0x0F;
            if ((flags & 0x70) != 0 || (size & 0x80) != 0)
                throw new IOException("Invalid WebSocket frame flags");
            if (opcode != OP_CONT && opcode != OP_TEXT && opcode != OP_BINARY
                    && opcode != OP_CLOSE && opcode != OP_PING && opcode != OP_PONG)
                throw new IOException("Invalid WebSocket opcode");

            long length = size & 0x7F;
            if ((opcode & 8) != 0 && length >= 126) throw new IOException("Extended control frame");
            if (length == 126) {
                length = (readByte() << 8) | readByte();
                if (length < 126) throw new IOException("Non-minimal WebSocket length");
            } else if (length == 127) {
                length = readByte();
                if (length >= 128) throw new IOException("Invalid WebSocket length");
                for (int i = 1; i < 8; i++) length = (length << 8) | readByte();
                if (length < 65536) throw new IOException("Non-minimal WebSocket length");
            }
            if (length > MAX_MESSAGE_BYTES) throw new IOException("WS frame too large: " + length);
            if ((opcode & 0x8) != 0) {
                if (!last || length > 125 || (opcode == OP_CLOSE && length == 1))
                    throw new IOException("Invalid WebSocket control frame");
                readControl(opcode, (int) length);
                continue;
            }

            if (receivingFragments != (opcode == OP_CONT))
                throw new IOException("Unexpected WebSocket data frame");
            messageBytes += (int) length;
            if (messageBytes > MAX_MESSAGE_BYTES) throw new IOException("WS message too large");
            receivingFragments = !last;
            if (last) messageBytes = 0;
            frameRemaining = (int) length;
        }
        return -1;
    }

    private int readByte() throws IOException {
        enforceReadDeadline();
        int value = in.read();
        if (value < 0) throw new IOException("EOF");
        return value;
    }

    private void readControl(int opcode, int length) throws IOException {
        if (controlPayload == null) controlPayload = new byte[125];
        for (int offset = 0; offset < length;) {
            enforceReadDeadline();
            int count = in.read(controlPayload, offset, length - offset);
            if (count < 0) throw new IOException("Incomplete WebSocket control frame");
            offset += count;
        }
        if (opcode == OP_PONG) return;
        if (opcode == OP_CLOSE) {
            closed = true;
            try {
                synchronized (out) {
                    writeFrame(OP_CLOSE, true, controlPayload, 0, Math.min(2, length));
                    flush();
                }
            } catch (IOException ignored) {
            } finally {
                closeQuiet();
            }
            return;
        }
        synchronized (out) {
            requireOpen();
            writeFrame(OP_PONG, true, controlPayload, 0, length);
            flush();
        }
    }

    public void abort() { closed=true; closeQuiet(); }

    private void closeQuiet() { try { socket.close(); } catch (Exception ignored) {} }

    private void requireOpen() throws IOException {
        if (closed) throw new IOException("closed");
    }

    private void writeFrame(int opcode, boolean last, byte[] data, int start, int length) throws IOException {
        rng.nextBytes(sendMask);
        out.write((last ? 0x80 : 0) | opcode);
        if (length < 126) {
            out.write(0x80 | length);
        } else if (length < 65536) {
            out.write(0x80 | 126);
            out.write(length >>> 8);
            out.write(length);
        } else {
            out.write(0x80 | 127);
            for (int shift = 56; shift >= 0; shift -= 8)
                out.write((int) ((long) length >>> shift));
        }
        out.write(sendMask);
        outputPending = true;
        out.ensurePayloadCapacity(length);
        out.writeMasked(data, start, length, sendMask);
    }

    private static final class FrameOutput extends java.io.BufferedOutputStream {
        FrameOutput(OutputStream socket) {
            super(socket, INITIAL_WRITE_BYTES);
        }

        void ensurePayloadCapacity(int length) {
            if (buf.length < MAX_WRITE_BYTES && length > buf.length - count) {
                buf = java.util.Arrays.copyOf(buf, MAX_WRITE_BYTES);
            }
        }

        void writeMasked(byte[] data, int start, int length, byte[] mask) throws IOException {
            for (int offset = 0; offset < length;) {
                if (count == buf.length) {
                    out.write(buf, 0, count);
                    count = 0;
                }
                int size = Math.min(buf.length - count, length - offset);
                byte[] target = buf;
                int dest = count;
                int source = start + offset;
                int end = source + size;
                byte first = mask[offset & 3];
                byte second = mask[(offset + 1) & 3];
                byte third = mask[(offset + 2) & 3];
                byte fourth = mask[(offset + 3) & 3];
                while (source <= end - 4) {
                    target[dest++] = (byte) (data[source++] ^ first);
                    target[dest++] = (byte) (data[source++] ^ second);
                    target[dest++] = (byte) (data[source++] ^ third);
                    target[dest++] = (byte) (data[source++] ^ fourth);
                }
                while (source < end) {
                    target[dest++] = (byte) (data[source] ^ mask[(source - start) & 3]);
                    source++;
                }
                count += size;
                offset += size;
            }
        }
    }

    public static class WsRedirectException extends IOException {
        public final int statusCode;
        public WsRedirectException(int code) { super("Redirect " + code); this.statusCode = code; }
    }
}
