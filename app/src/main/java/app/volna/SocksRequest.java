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
    final String host;
    final int port;
    private final int addressType;
    private final byte[] address;
    private final OutputStream output;

    private SocksRequest(String host, int port, int addressType, byte[] address, OutputStream output) {
        this.host = host;
        this.port = port;
        this.addressType = addressType;
        this.address = address;
        this.output = output;
    }

    static SocksRequest authenticate(Socket socket, byte[] password) throws IOException {
        DataInputStream input = new DataInputStream(socket.getInputStream());
        OutputStream output = socket.getOutputStream();

        if (input.readUnsignedByte() != 5) return null;
        byte[] methods = bytes(input, input.readUnsignedByte());
        boolean supportsPassword = false;
        for (byte method : methods) supportsPassword |= method == 2;
        output.write(new byte[]{5, (byte) (supportsPassword ? 2 : 255)});
        if (!supportsPassword || input.readUnsignedByte() != 1) return null;

        byte[] user = bytes(input, input.readUnsignedByte());
        byte[] pass = bytes(input, input.readUnsignedByte());
        boolean allowed = MessageDigest.isEqual(USER, user) & MessageDigest.isEqual(password, pass);
        Arrays.fill(pass, (byte) 0);
        output.write(new byte[]{1, (byte) (allowed ? 0 : 1)});
        if (!allowed || input.readUnsignedByte() != 5) return null;

        int command = input.readUnsignedByte();
        if (input.readUnsignedByte() != 0) return null;
        int type = input.readUnsignedByte();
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
        String host = type == 3 ? new String(address, StandardCharsets.US_ASCII)
                : InetAddress.getByAddress(address).getHostAddress();
        int port = input.readUnsignedShort();
        if (command != 1) {
            reply(output, 7);
            return null;
        }
        return new SocksRequest(host, port, type, address, output);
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
        output.write(new byte[]{5, (byte) status, 0, 1, 0, 0, 0, 0, 0, 0});
    }

    private static byte[] bytes(DataInputStream input, int length) throws IOException {
        byte[] data = new byte[length];
        input.readFully(data);
        return data;
    }
}
