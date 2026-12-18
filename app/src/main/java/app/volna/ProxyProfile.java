package app.volna;

import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

abstract class ProxyProfile {
    private static final Pattern INVISIBLE = Pattern.compile("[\\p{Cntrl}\\p{Cf}]");
    private static final Pattern PIN = Pattern.compile("[0-9a-f]{64}");

    abstract JSONObject outbound() throws JSONException;
    abstract String displayName();

    static String name(String title, String label, String host) {
        if (title != null && !title.isEmpty()) {
            String clean = INVISIBLE.matcher(title).replaceAll("").trim();
            if (!clean.isEmpty()) {
                int end = Math.min(80, clean.length());
                if (Character.isHighSurrogate(clean.charAt(end - 1))) end--;
                return clean.substring(0, end);
            }
        }
        return label + " · " + host;
    }

    static URI uri(String input) throws URISyntaxException {
        int fragment = input.indexOf('#');
        if (fragment >= 0 && input.indexOf(' ', fragment) >= 0)
            input = input.substring(0, fragment) + input.substring(fragment).replace(" ", "%20");
        return new URI(input);
    }

    static boolean verifiesTls(String value) {
        return value == null || value.equals("0") || value.equalsIgnoreCase("false");
    }

    static ProxyProfile parse(String link) {
        if (link.regionMatches(true, 0, "vless://", 0, 8)) return VlessProfile.parse(link);
        if (!link.regionMatches(true, 0, "hy2://", 0, 6) &&
                !link.regionMatches(true, 0, "hysteria2://", 0, 12))
            throw new ProfileProblem("Этот формат не поддерживается. Вставьте ссылку VLESS, Hysteria 2 или HTTPS-ссылку на подписку.");
        try {
            return new Hysteria(uri(link));
        } catch (ProfileProblem problem) {
            throw problem;
        } catch (Exception invalid) {
            throw new ProfileProblem("Не удалось прочитать ссылку Hysteria 2. Скопируйте её целиком, без переносов строки.");
        }
    }

    private static final class Hysteria extends ProxyProfile {
        private final String host, auth, title, sni, pin;
        private final int port;

        Hysteria(URI uri) throws Exception {
            host = uri.getHost();
            auth = uri.getUserInfo();
            title = uri.getFragment();
            port = uri.getPort() == -1 ? 443 : uri.getPort();
            if (host == null || port < 1 || port > 65535)
                throw new ProfileProblem("Проверьте адрес сервера и порт Hysteria 2. Допустимы порты от 1 до 65535.");
            if (auth == null || auth.isEmpty())
                throw new ProfileProblem("В ссылке Hysteria 2 перед знаком @ не хватает пароля.");
            Map<String,String> params = new HashMap<>();
            if (uri.getRawQuery() != null) for (String item : uri.getRawQuery().split("&")) {
                int equals = item.indexOf('=');
                String key = equals > 0 ? item.substring(0, equals) : "";
                if (!key.equals("sni") && !key.equals("pinSHA256") && !key.equals("pcs") && !key.equals("insecure"))
                    throw new ProfileProblem("В ссылке Hysteria 2 есть неподдерживаемый параметр. Поддерживаются sni, pinSHA256, pcs и insecure.");
                String value = URLDecoder.decode(item.substring(equals + 1).replace("+", "%2B"), "UTF-8");
                if (params.put(key, value) != null)
                    throw new ProfileProblem("В ссылке Hysteria 2 повторяется один и тот же параметр.");
            }
            sni = params.getOrDefault("sni", host);
            if (sni.isEmpty()) throw new ProfileProblem("В параметре sni Hysteria 2 не указано имя сервера.");
            pin = params.getOrDefault("pinSHA256",params.getOrDefault("pcs","")).replace(":","").toLowerCase(Locale.ROOT);
            if (!pin.isEmpty()) {
                if (!PIN.matcher(pin).matches() || !pin.equalsIgnoreCase(params.getOrDefault("pcs",pin).replace(":","")))
                    throw new ProfileProblem("Проверьте отпечаток сертификата Hysteria 2 (pinSHA256 или pcs). Нужны 64 шестнадцатеричные цифры.");
            } else if (!verifiesTls(params.get("insecure"))) {
                throw new ProfileProblem("Для Hysteria 2 с insecure=1 нужен отпечаток сертификата (pinSHA256 или pcs).");
            }
        }

        @Override String displayName() { return name(title, "Hysteria 2", host); }

        @Override JSONObject outbound() throws JSONException {
            JSONObject tls = new JSONObject().put("serverName",sni).put("alpn",new JSONArray().put("h3"));
            if (!pin.isEmpty()) tls.put("pinnedPeerCertSha256",pin);
            JSONObject stream = new JSONObject().put("network","hysteria").put("security","tls")
                    .put("tlsSettings",tls).put("hysteriaSettings",new JSONObject().put("version",2).put("auth",auth));
            return new JSONObject().put("protocol","hysteria")
                    .put("settings",new JSONObject().put("version",2).put("address",host).put("port",port))
                    .put("streamSettings",stream);
        }
    }
}
