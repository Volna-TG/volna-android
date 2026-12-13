package app.volna;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONArray;
import org.json.JSONObject;

public final class Profiles {
    private static final int MAX_BYTES = 1024 * 1024;
    private static final int MAX_PROFILES = 256;
    private static final String KEY = "profiles_v1";
    private static final String SELECTED_ID = "profile_id";
    static final String BACKUP_ID = "backup_profile_id";

    public static final class Entry {
        public final String id, link, source, name;

        private Entry(String mode, String label, String uri, boolean bundled) {
            id = mode;
            name = label;
            source = "";
            link = uri;
        }

        public boolean managed() { return link.isEmpty() || id.startsWith("bundled-"); }

        Entry(String id, String link, String source) throws Exception {
            this.id = id;
            this.link = link;
            this.source = source;
            ProxyProfile profile = ProxyProfile.parse(link);
            String title = URI.create(link).getFragment();
            title = title == null ? "" : title.replaceAll("[\\p{Cntrl}\\p{Cf}]", "").trim();
            name = title.isEmpty() ? profile.label + " · " + profile.host : title.substring(0, Math.min(80, title.length()));
        }
    }

    private static String cachedValue;
    private static List<Entry> cachedEntries;

    private static List<Entry> load(Context context) throws Exception {
        SharedPreferences prefs = Prefs.get(context);
        String saved = prefs.getString(KEY, null);
        if (saved == null) return new ArrayList<>();
        if (saved.equals(cachedValue) && cachedEntries != null) return cachedEntries;
        if (saved.startsWith(ProfileVault.PREFIX)) {
            List<Entry> decoded = decode(ProfileVault.open(saved));
            cachedValue = saved;
            cachedEntries = decoded;
            return decoded;
        }

        List<Entry> entries = decode(saved);
        try {
            prefs.edit().putString(KEY, ProfileVault.seal(saved)).apply();
        } catch (Exception migrationUnavailable) {

        }
        return entries;
    }

    static final String STANDARD = "cf80";

    private static final Entry DEFAULT = new Entry(STANDARD, "Стандарт", "", true);

    static Entry bundled(String id, String label, String uri) {
        return new Entry("bundled-" + id, label, uri, true);
    }

    public static synchronized List<Entry> list(Context context) {
        List<Entry> entries = new ArrayList<>();
        if (Endpoints.hasStandard()) entries.add(DEFAULT);
        entries.addAll(ProfileCatalog.entries(context));
        try { entries.addAll(load(context)); } catch (Exception unavailable) {}
        return entries;
    }

    private static boolean builtin(Context context, String id) {
        if (STANDARD.equals(id)) return Endpoints.hasStandard();
        for (Entry entry : ProfileCatalog.entries(context)) if (entry.id.equals(id)) return true;
        return false;
    }

    public static synchronized Entry selected(Context context) {
        String id = Prefs.get(context).getString(SELECTED_ID, STANDARD);
        Entry selected = find(context, id);
        if (selected != null) return selected;
        if (Endpoints.hasStandard()) return DEFAULT;
        List<Entry> bundled = ProfileCatalog.entries(context);
        if (!bundled.isEmpty()) return bundled.get(0);
        try {
            List<Entry> imported = load(context);
            return imported.isEmpty() ? null : imported.get(0);
        } catch (Exception unavailable) {
            return null;
        }
    }

    static synchronized Entry find(Context context, String id) {
        if (STANDARD.equals(id)) return Endpoints.hasStandard() ? DEFAULT : null;
        for (Entry entry : ProfileCatalog.entries(context)) if (entry.id.equals(id)) return entry;
        try {
            for (Entry entry : load(context)) if (entry.id.equals(id)) return entry;
        } catch (Exception unavailable) {
            return null;
        }
        return null;
    }

    static synchronized Entry backup(Context context) {
        SharedPreferences prefs = Prefs.get(context);
        String id = prefs.getString(BACKUP_ID, "");
        if (id.isEmpty()) return null;
        if (STANDARD.equals(id) && Endpoints.hasStandard()) return DEFAULT;
        for (Entry entry : ProfileCatalog.entries(context)) if (entry.id.equals(id)) return entry;
        try {
            for (Entry entry : load(context)) if (entry.id.equals(id)) return entry;
        } catch (Exception unavailable) {
            return null;
        }
        prefs.edit().remove(BACKUP_ID).apply();
        return null;
    }

    static synchronized void setBackup(Context context, String id) {
        SharedPreferences.Editor editor = Prefs.get(context).edit();
        if (id.isEmpty()) editor.remove(BACKUP_ID).apply();
        else if (find(context, id) != null) editor.putString(BACKUP_ID, id).apply();
    }

    public static synchronized boolean select(Context context, String id) {
        if (find(context, id) == null) return false;
        Prefs.get(context).edit().putString(SELECTED_ID, id).remove("last_error").apply();
        return true;
    }

    private static String encode(List<Entry> entries) throws Exception {
        JSONArray array = new JSONArray();
        for (Entry entry : entries)
            array.put(new JSONObject().put("id", entry.id).put("link", entry.link).put("source", entry.source));
        return ProfileVault.seal(array.toString());
    }

    private static List<Entry> decode(String plain) throws Exception {
        List<Entry> entries = new ArrayList<>();
        JSONArray array = new JSONArray(plain);
        for (int i = 0; i < array.length(); i++) {
            try {
                JSONObject item = array.getJSONObject(i);
                entries.add(new Entry(item.getString("id"), item.getString("link"), item.getString("source")));
            } catch (Exception ignored) { }
        }
        return entries;
    }

    private static String snapshotKey(String source) throws Exception {
        byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(source.getBytes(StandardCharsets.UTF_8));
        return "previous_subscription_" + Base64.encodeToString(digest, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
    }

    private static SharedPreferences.Editor update(Context context, List<Entry> entries, String selectedId) throws Exception {
        SharedPreferences prefs = Prefs.get(context);
        SharedPreferences.Editor editor = prefs.edit().putString(KEY, encode(entries))
                .putString(SELECTED_ID, selectedId).remove("last_error");
        String backup = prefs.getString(BACKUP_ID, "");
        if (!backup.isEmpty() && !builtin(context, backup) && entries.stream().noneMatch(entry -> entry.id.equals(backup))) {
            editor.remove(BACKUP_ID);
        }
        return editor;
    }

    private static void commit(Context context, SharedPreferences.Editor editor, String snapshot,
                               List<Entry> entries) {
        SharedPreferences prefs = Prefs.get(context);
        SharedPreferences.Editor restore = prefs.edit()
                .putString(KEY, prefs.getString(KEY, null))
                .putString(SELECTED_ID, prefs.getString(SELECTED_ID, null))
                .putString(BACKUP_ID, prefs.getString(BACKUP_ID, null));
        if (snapshot != null) {
            for (String key : new String[]{snapshot, snapshot + "_selection", snapshot + "_replacement"}) {
                restore.putString(key, prefs.getString(key, null));
            }
        }
        String lastError = prefs.getString("last_error", null);
        if (editor.commit()) {
            cachedValue = prefs.getString(KEY, null);
            cachedEntries = entries;
            return;
        }

        if (!prefs.contains("last_error")) restore.putString("last_error", lastError);
        restore.apply();
        throw new IllegalStateException("Не удалось сохранить профили");
    }

    static synchronized boolean canRollback(Context context, String source) {
        try { return !source.isEmpty() && Prefs.get(context).contains(snapshotKey(source)); }
        catch (Exception invalid) { return false; }
    }

    static synchronized boolean rollback(Context context, String source) throws Exception {
        if (source.isEmpty()) return false;
        String key = snapshotKey(source);
        String saved = Prefs.get(context).getString(key, null);
        if (saved == null) return false;
        List<Entry> previous = decode(ProfileVault.open(saved));
        if (previous.isEmpty()) throw new IllegalStateException("Предыдущая подписка недоступна");
        List<Entry> entries = new ArrayList<>(load(context));
        entries.removeIf(entry -> source.equals(entry.source));
        entries.addAll(previous);
        if (entries.size() > MAX_PROFILES) throw new IllegalStateException("Лимит — 256 профилей");
        String selected = Prefs.get(context).getString(SELECTED_ID, STANDARD);
        boolean retained = builtin(context, selected) || entries.stream().anyMatch(entry -> entry.id.equals(selected));
        String previousSelected = Prefs.get(context).getString(key + "_selection", "");
        String replacement = Prefs.get(context).getString(key + "_replacement", "");
        boolean restoreSelection = selected.equals(replacement) && previous.stream().anyMatch(entry -> entry.id.equals(previousSelected));
        String restored = restoreSelection ? previousSelected : retained ? selected : previous.get(0).id;
        commit(context, update(context, entries, restored).remove(key).remove(key + "_selection").remove(key + "_replacement"), key, entries);
        LinkService.profilesChanged();
        return true;
    }

    public static synchronized void remove(Context context, Entry entry) throws Exception {
        List<Entry> entries = new ArrayList<>(load(context));
        entries.removeIf(item -> entry.source.isEmpty() ? item.id.equals(entry.id) : item.source.equals(entry.source));
        String selectedId = Prefs.get(context).getString(SELECTED_ID, "");
        boolean retained = builtin(context, selectedId) || entries.stream().anyMatch(item -> item.id.equals(selectedId));
        SharedPreferences.Editor editor = update(context, entries, retained ? selectedId : entries.isEmpty() ? STANDARD : entries.get(0).id);
        String key = entry.source.isEmpty() ? null : snapshotKey(entry.source);
        if (key != null) {
            editor.remove(key).remove(key + "_selection").remove(key + "_replacement");
        }
        commit(context, editor, key, entries);
        LinkService.profilesChanged();
    }

    public static int importInput(Context context, String raw) throws Exception {
        String source = "";
        String body = raw.trim();
        if (body.isEmpty()) throw new IllegalArgumentException("Вставьте ссылку на профиль или HTTPS-подписку");
        if (body.length() > MAX_BYTES) throw new IllegalArgumentException("Список слишком большой");
        if (body.regionMatches(true, 0, "https://", 0, 8)) {
            source = body;
            body = download(source);
        }
        LinkedHashSet<String> links = parse(body);
        synchronized (Profiles.class) {
            List<Entry> old = load(context);
            List<Entry> entries = new ArrayList<>(), replaced = new ArrayList<>();
            HashMap<String, Entry> existing = new HashMap<>();
            for (Entry entry : old) {
                boolean sameSource = source.equals(entry.source);
                if (sameSource) existing.putIfAbsent(entry.link, entry);
                if (source.isEmpty() || !sameSource) entries.add(entry);
                else replaced.add(entry);
            }
            if (!replaced.isEmpty() && links.equals(existing.keySet())) return links.size();
            List<Entry> imported = new ArrayList<>();
            for (String link : links) {
                Entry retainedEntry = existing.get(link);
                if (retainedEntry != null && source.isEmpty()) continue;
                imported.add(retainedEntry != null ? retainedEntry : new Entry(UUID.randomUUID().toString(), link, source));
            }
            if (source.isEmpty() && imported.isEmpty()) return links.size();
            entries.addAll(imported);
            if (entries.size() > MAX_PROFILES) throw new IllegalArgumentException("Лимит — 256 профилей");
            String selectedId = Prefs.get(context).getString(SELECTED_ID, "");
            boolean retained = builtin(context, selectedId) || entries.stream().anyMatch(item -> item.id.equals(selectedId));
            String nextSelected = retained ? selectedId : !imported.isEmpty() ? imported.get(0).id : entries.get(0).id;
            SharedPreferences.Editor editor = update(context, entries, nextSelected);
            String key = replaced.isEmpty() ? null : snapshotKey(source);
            if (key != null) {
                editor.putString(key, encode(replaced));
                if (replaced.stream().anyMatch(entry -> entry.id.equals(selectedId))) {
                    editor.putString(key + "_selection", selectedId).putString(key + "_replacement", nextSelected);
                } else {
                    editor.remove(key + "_selection").remove(key + "_replacement");
                }
            }
            commit(context, editor, key, entries);
            LinkService.profilesChanged();
            return links.size();
        }
    }

    private static LinkedHashSet<String> parse(String raw) {
        String body = raw.trim().replace("\uFEFF", "");
        if (!body.contains("://")) {
            try {
                String encoded = body.replaceAll("\\s+", "");
                int flags = encoded.contains("_") || encoded.contains("-") ? Base64.URL_SAFE : Base64.DEFAULT;
                body = new String(Base64.decode(encoded, flags), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException ignored) {}
        }
        LinkedHashSet<String> links = new LinkedHashSet<>();
        IllegalArgumentException firstError = null;
        for (int offset = 0; offset < body.length();) {
            int end = body.indexOf('\n', offset);
            if (end < 0) end = body.length();
            String link = body.substring(offset, end).trim();
            offset = end + 1;
            if (link.isEmpty() || link.length() > 8192 || links.contains(link)) continue;
            try {
                ProxyProfile.parse(link);
            } catch (IllegalArgumentException unsupported) {
                if (firstError == null && (link.regionMatches(true, 0, "vless://", 0, 8)
                        || link.regionMatches(true, 0, "hysteria2://", 0, 12)
                        || link.regionMatches(true, 0, "hy2://", 0, 6))) firstError = unsupported;
                continue;
            }
            links.add(link);
            if (links.size() > MAX_PROFILES) throw new IllegalArgumentException("В подписке больше 256 профилей");
        }
        if (links.isEmpty()) {
            if (firstError != null) throw firstError;
            throw new IllegalArgumentException("Нет совместимых профилей VLESS или Hysteria 2");
        }
        return links;
    }

    private static String download(String source) throws Exception {
        URI uri;
        try {
            uri = new URI(source);
        } catch (URISyntaxException invalid) {
            throw new IllegalArgumentException("Нужна корректная HTTPS-ссылка подписки");
        }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null ||
                uri.getRawFragment() != null || uri.getPort() == 0 || uri.getPort() > 65535)
            throw new IllegalArgumentException("Нужна корректная HTTPS-ссылка подписки");
        HttpsURLConnection connection = (HttpsURLConnection) uri.toURL().openConnection();
        connection.setUseCaches(false);
        connection.setConnectTimeout(8000);
        connection.setReadTimeout(8000);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("User-Agent", "Volna-Android/2.4");
        try {
            if (connection.getResponseCode() != 200) throw new IllegalArgumentException("Сервер подписки не вернул список");
            long deadline = android.os.SystemClock.elapsedRealtime() + 15000;
            try (InputStream in = connection.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                for (int n; (n = in.read(buffer)) != -1;) {
                    if (out.size() + n > MAX_BYTES) throw new IllegalArgumentException("Подписка больше 1 МБ");
                    if (android.os.SystemClock.elapsedRealtime() > deadline) throw new java.io.IOException("Время загрузки истекло");
                    out.write(buffer, 0, n);
                }
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
        } finally { connection.disconnect(); }
    }
}
