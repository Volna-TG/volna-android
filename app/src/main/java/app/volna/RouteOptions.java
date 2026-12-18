package app.volna;

import java.io.IOException;
import java.net.Socket;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;

final class RouteOptions {
    interface Network { void bindSocket(Socket socket) throws IOException; }
    interface Connector { RawWebSocket open(Socket socket, String host, int timeout) throws Exception; }

    final String[] bases;
    final Supplier<Network> vpnNetwork;
    final ToIntFunction<String> identify;
    final LongSupplier clock;
    final Connector connector;

    RouteOptions(String[] bases, Supplier<Network> vpnNetwork, ToIntFunction<String> identify,
                 LongSupplier clock, Connector connector) {
        this.bases = bases;
        this.vpnNetwork = vpnNetwork;
        this.identify = identify;
        this.clock = clock;
        this.connector = connector;
    }
}
