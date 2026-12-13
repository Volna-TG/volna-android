package app.volna;

import java.net.InetAddress;

final class TelegramDc {
    static int identify(String address) {
        for (int id = 1; id <= 5; id++) {
            if (address.equalsIgnoreCase(Endpoints.dataCenter(id))) return id;
        }
        switch (address) {
            case "91.105.192.110": return 203;
            case "149.154.161.184": return -2;
            case "149.154.166.120":
            case "149.154.165.109": return -4;
            case "149.154.175.50":
            case "149.154.175.53":
            case "149.154.175.54": return 1;
            case "149.154.161.144":
            case "149.154.167.50":
            case "149.154.167.51":
            case "149.154.167.41":
            case "95.161.76.100": return 2;
            case "149.154.175.100":
            case "149.154.175.101":
            case "149.154.175.102": return 3;
            case "149.154.167.91":
            case "149.154.167.92":
            case "149.154.165.120": return 4;
            case "149.154.171.5":
            case "149.154.171.6":
            case "91.108.56.130": return 5;
            default: break;
        }
        if (!address.contains(":") || !address.matches("[0-9A-Fa-f:]+")) return 0;
        try {
            byte[] ip = InetAddress.getByName(address).getAddress();
            if (ip.length != 16 || ip[0] != 0x20 || ip[1] != 1 || ip[6] != (byte) 0xf0) return 0;
            int dc = ip[7] & 255;
            if ((dc == 2 || dc == 4) && ip[2] == 6 && ip[3] == 0x7c && ip[4] == 4 && ip[5] == (byte) 0xe8) return dc;
            if ((dc == 1 || dc == 3 || dc == 5) && ip[2] == 0x0b && ip[3] == 0x28 && ip[4] == (byte) 0xf2
                    && ip[5] == (byte) (dc == 5 ? 0x3f : 0x3d)) return dc;
        } catch (java.net.UnknownHostException ignored) { }
        return 0;
    }

    private TelegramDc() { }
}
