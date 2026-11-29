package app.volna;

import android.content.Context;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONObject;

final class Endpoints {
    private static String origin = "";
    private static String[] bases = {};
    private static String[] centers = {};

    static void initialize(Context context) {
        try (InputStream input = context.getAssets().open("deployment.json")) {
            byte[] bytes = new byte[16384];
            int size = 0;
            while (size < bytes.length) {
                int n = input.read(bytes, size, bytes.length - size);
                if (n < 0) break;
                size += n;
            }
            if (input.read() != -1) throw new IOException();
            JSONObject doc = new JSONObject(new String(bytes, 0, size, StandardCharsets.UTF_8));
            URI uri = URI.create(doc.getString("site"));
            if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                    || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || !(uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()))) return;
            String[] standard = hosts(doc.getJSONArray("standard"), 64);
            String[] dc = hosts(doc.getJSONArray("dc"), 5);
            origin = "https://" + uri.getRawAuthority();
            bases = standard;
            centers = dc;
        } catch (Exception unavailable) { }
    }

    private static String[] hosts(JSONArray list, int limit) throws Exception {
        if (list.length() > limit) throw new IOException();
        String[] result = new String[list.length()];
        for (int i = 0; i < result.length; i++) {
            String host = list.getString(i);
            if (host.length() > 253 || !host.matches("[A-Za-z0-9.-]+")
                    || !host.equals(URI.create("https://" + host).getHost())) throw new IOException();
            result[i] = host;
        }
        return result;
    }

    static String site() { return origin; }
    static boolean hasStandard() { return bases.length > 0; }
    static String[] standardBases() { return bases.clone(); }
    static String dataCenter(int id) { return id > 0 && id <= centers.length ? centers[id - 1] : null; }
}
