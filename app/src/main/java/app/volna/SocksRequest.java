package app.volna;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;

final class SocksRequest {
    private static final byte[] USER = "volna".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PASSWORD_METHOD = {5, 2};
    private static final byte[] NO_METHOD = {5, (byte) 255};
    private static final byte[] ACCEPT = {1, 0};
    private static final byte[] DENY = {1, 1};
    private static final byte[] CONNECTED = {5, 0, 0, 1, 0, 0, 0, 0, 0, 0};
    final int port;
    private final int addressType;
    private final byte[] address;
    private final OutputStream output;

    private SocksRequest(int port, int addressType, byte[] address, OutputStream output) {
        this.port = port;
        this.addressType = addressType;
        this.address = address;
        this.output = output;
    }

    static SocksRequest authenticate(LocalProxy proxy, Socket socket, byte[] password) throws IOException {
        DataInputStream input = new DataInputStream(socket.getInputStream());
        OutputStream output = socket.getOutputStream();

        byte[] scratch = new byte[Math.max(password.length, 4)];
        input.readFully(scratch, 0, 2);
        if (scratch[0] != 5) return null;
        int count = scratch[1] & 255;
        byte[] methods = count <= scratch.length ? scratch : new byte[count];
        input.readFully(methods, 0, count);
        boolean supportsPassword = false;
        for (int i = 0; i < count; i++) supportsPassword |= methods[i] == 2;
        proxy.record(socket, supportsPassword ? LocalProxy.Step.CREDENTIALS : LocalProxy.Step.REJECTED);
        output.write(supportsPassword ? PASSWORD_METHOD : NO_METHOD);
        if (!supportsPassword) return null;

        input.readFully(scratch, 0, 2);
        if (scratch[0] != 1) return null;
        byte[] user = bytes(input, scratch[1] & 255);
        int size = input.readUnsignedByte();
        byte[] pass = size == scratch.length ? scratch : new byte[size];
        boolean allowed;
        try {
            input.readFully(pass);
            allowed = MessageDigest.isEqual(USER, user) & MessageDigest.isEqual(password, pass);
        } finally {
            Arrays.fill(pass, (byte) 0);
        }
        proxy.record(socket, allowed ? LocalProxy.Step.AUTHENTICATED : LocalProxy.Step.REJECTED);
        output.write(allowed ? ACCEPT : DENY);
        if (!allowed) return null;

        input.readFully(scratch, 0, 4);
        if (scratch[0] != 5 || scratch[2] != 0) return null;
        int command = scratch[1] & 255;
        int type = scratch[3] & 255;
        byte[] address;
        switch (type) {
            case 1: address = bytes(input, 4); break;
            case 3: address = bytes(input, input.readUnsignedByte()); break;
            case 4: address = bytes(input, 16); break;
            default: reply(output, 8); return null;
        }
        if (address.length == 0) {
            reply(output, 8);
            return null;
        }
        input.readFully(scratch, 0, 2);
        int port = ((scratch[0] & 255) << 8) | (scratch[1] & 255);
        if (command != 1) {
            reply(output, 7);
            return null;
        }
        proxy.record(socket, LocalProxy.Step.ROUTING);
        return new SocksRequest(port, type, address, output);
    }

    String host() throws java.net.UnknownHostException {
        return addressType == 3 ? new String(address, StandardCharsets.US_ASCII)
                : InetAddress.getByAddress(address).getHostAddress();
    }

    void writeVlessHeader(OutputStream stream, java.util.UUID id) throws IOException {
        java.nio.ByteBuffer header = java.nio.ByteBuffer.allocate(22 + address.length + (addressType == 3 ? 1 : 0));
        header.put((byte) 0).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());
        header.put((byte) 0).put((byte) 1).putShort((short) port);
        header.put((byte) (addressType == 1 ? 1 : addressType == 3 ? 2 : 3));
        if (addressType == 3) header.put((byte) address.length);
        header.put(address);
        stream.write(header.array());
    }

    void reply(int status) throws IOException { reply(output, status); }

    private static void reply(OutputStream output, int status) throws IOException {
        output.write(status == 0 ? CONNECTED : new byte[]{5, (byte) status, 0, 1, 0, 0, 0, 0, 0, 0});
    }

    private static byte[] bytes(DataInputStream input, int length) throws IOException {
        byte[] data = new byte[length];
        input.readFully(data);
        return data;
    }
}
