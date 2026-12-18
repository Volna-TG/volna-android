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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONArray;
import org.json.JSONObject;

public final class Profiles {
    private static final int MAX_BYTES = 1024 * 1024;
    private static final int MAX_LINK = 8192;
    private static final int MAX_PROFILES = 256;
    private static final String KEY = "profiles_v1";
    private static final String SELECTED_ID = "profile_id";
    static final String BACKUP_ID = "backup_profile_id";

    public static final class Entry {
        public final String id, link, source, name;

        private Entry(String id, String link, String source, String name) {
            this.id = id;
            this.link = link;
            this.source = source;
            this.name = name;
        }

        public boolean managed() { return link.isEmpty() || id.startsWith("bundled-"); }

        Entry(String id, String link, String source) {
            this(id, link, source, ProxyProfile.parse(link).displayName());
        }
    }

    private static final class Cache {
        final String value;
        final List<Entry> entries;

        Cache(String value, List<Entry> entries) {
            this.value = value;
            this.entries = entries;
        }
    }

    private static volatile Cache cache;

    static void releaseCache() { cache = null; }

    private static List<Entry> load(Context context) throws Exception {
        SharedPreferences prefs = Prefs.get(context);
        String saved = prefs.getString(KEY, null);
        if (saved == null) {
            releaseCache();
            return java.util.Collections.emptyList();
        }
        Cache stored = cache;
        if (stored != null && saved.equals(stored.value)) return stored.entries;
        if (saved.startsWith(ProfileVault.PREFIX)) {
            List<Entry> decoded = decode(ProfileVault.open(saved));
            cache = new Cache(saved, decoded);
            return decoded;
        }

        List<Entry> entries = decode(saved);
        try {
            String encrypted = ProfileVault.seal(saved);
            prefs.edit().putString(KEY, encrypted).apply();
            cache = new Cache(encrypted, entries);
        } catch (Exception migrationUnavailable) { }
        return entries;
    }

    static final String STANDARD = "cf80";

    private static final Entry DEFAULT = new Entry(STANDARD, "", "", "Стандарт");

    static Entry bundled(String id, String label, String uri) {
        return new Entry("bundled-" + id, uri, "", label);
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
        Entry primary = selected(context);
        if (primary != null && primary.id.equals(id)) return null;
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

    static synchronized boolean setBackup(Context context, String id) {
        SharedPreferences.Editor editor = Prefs.get(context).edit();
        if (id.isEmpty()) editor.remove(BACKUP_ID).apply();
        else {
            Entry primary = selected(context);
            if (primary == null || primary.id.equals(id) || find(context, id) == null) return false;
            editor.putString(BACKUP_ID, id).apply();
        }
        return true;
    }

    public static synchronized boolean select(Context context, String id) {
        if (find(context, id) == null) return false;
        SharedPreferences prefs = Prefs.get(context);
        SharedPreferences.Editor editor = prefs.edit().putString(SELECTED_ID, id).remove("last_error");
        if (id.equals(prefs.getString(BACKUP_ID, ""))) editor.remove(BACKUP_ID);
        editor.apply();
        return true;
    }

    private static String encode(List<Entry> entries) throws Exception {
        return ProfileVault.seal(serialize(entries));
    }

    static String serialize(List<Entry> entries) throws Exception {
        org.json.JSONStringer output = new org.json.JSONStringer().array();
        for (Entry entry : entries) {
            output.object().key("id").value(entry.id).key("link").value(entry.link)
                    .key("source").value(entry.source).endObject();
        }
        return output.endArray().toString();
    }

    static List<Entry> decode(String plain) throws Exception {
        JSONArray array = new JSONArray(plain);
        List<Entry> entries = new ArrayList<>(array.length());
        HashMap<String, String> sources = new HashMap<>();
        for (int i = 0; i < array.length(); i++) {
            try {
                JSONObject item = array.getJSONObject(i);
                String source = item.getString("source");
                String known = sources.putIfAbsent(source, source);
                entries.add(new Entry(item.getString("id"), item.getString("link"), known == null ? source : known));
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
        if (backup.equals(selectedId) || !backup.isEmpty() && !builtin(context, backup) && entries.stream().noneMatch(entry -> entry.id.equals(backup))) {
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
            cache = new Cache(prefs.getString(KEY, null), entries);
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

    static final class ImportResult {
        final int count, skipped, editOffset;
        final String firstProblem;

        ImportResult(Parsed parsed) {
            count = parsed.titles.size();
            skipped = parsed.skipped;
            editOffset = parsed.editOffset;
            firstProblem = parsed.firstProblem;
        }
    }

    static final class Parsed {
        final LinkedHashMap<String, String> titles = new LinkedHashMap<>();
        int skipped;
        String firstProblem;
        int editOffset = -1;

        void skip(int line, int offset, String problem) {
            if (++skipped == 1) {
                firstProblem = "Строка " + line + ". " + problem;
                editOffset = offset;
            }
        }
    }

    public static int importInput(Context context, String raw) throws Exception {
        return importProfiles(context, raw).count;
    }

    static ImportResult importProfiles(Context context, String raw) throws Exception {
        if (raw.length() > MAX_BYTES) throw new ProfileProblem("Список слишком большой. Разделите его на части до 1 МБ.");
        String source = "";
        String body = raw.trim();
        if (body.startsWith("\uFEFF")) body = body.substring(1).trim();
        if (body.isEmpty()) throw new ProfileProblem("Вставьте ссылку на профиль или HTTPS-подписку.");
        boolean multiple = body.indexOf('\n') >= 0 || body.indexOf('\r') >= 0;
        if (body.regionMatches(true, 0, "http://", 0, 7) && !multiple)
            throw new ProfileProblem("Для подписки нужна защищённая ссылка, которая начинается с https://.");
        if (body.regionMatches(true, 0, "https://", 0, 8)) {
            if (body.length() > MAX_LINK) throw new ProfileProblem("Адрес подписки длиннее 8192 символов. Проверьте ссылку.");
            if (multiple) throw new ProfileProblem("Добавляйте HTTPS-подписки по одной, отдельно от ссылок на профили.");
            source = body;
            body = download(source);
        }
        Parsed parsed = source.isEmpty() ? parse(raw) : parse(body, false);
        ImportResult result = new ImportResult(parsed);
        java.util.Set<String> links = parsed.titles.keySet();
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
            if (!replaced.isEmpty() && links.equals(existing.keySet())) return result;
            List<Entry> imported = new ArrayList<>();
            for (String link : links) {
                Entry retainedEntry = existing.get(link);
                if (retainedEntry != null && source.isEmpty()) continue;
                imported.add(retainedEntry != null ? retainedEntry : new Entry(UUID.randomUUID().toString(), link, source, parsed.titles.get(link)));
            }
            if (source.isEmpty() && imported.isEmpty()) return result;
            entries.addAll(imported);
            if (entries.size() > MAX_PROFILES) throw new ProfileProblem("Можно сохранить до 256 профилей. Удалите ненужные профили или выберите меньше ссылок.");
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
            return result;
        }
    }

    static Parsed parse(String raw) {
        return parse(raw, true);
    }

    private static Parsed parse(String raw, boolean editable) {
        String body = raw;
        if (!body.contains("://")) {
            try {
                String encoded = raw.trim();
                if (encoded.startsWith("\uFEFF")) encoded = encoded.substring(1);
                int flags = encoded.contains("_") || encoded.contains("-") ? Base64.URL_SAFE : Base64.DEFAULT;
                body = new String(Base64.decode(encoded, flags), StandardCharsets.UTF_8);
                editable = false;
            } catch (IllegalArgumentException ignored) {}
        }
        Parsed parsed = new Parsed();
        int line = 0;
        for (int offset = 0; offset < body.length();) {
            line++;
            int start = offset;
            while (offset < body.length() && body.charAt(offset) != '\n' && body.charAt(offset) != '\r') offset++;
            int end = offset;
            if (offset < body.length()) {
                offset++;
                if (body.charAt(end) == '\r' && offset < body.length() && body.charAt(offset) == '\n') offset++;
            }
            while (start < end && (body.charAt(start) <= ' ' || body.charAt(start) == '\uFEFF')) start++;
            while (end > start && body.charAt(end - 1) <= ' ') end--;
            if (start == end || body.charAt(start) == '#') continue;
            int editOffset = editable ? start : -1;
            if (end - start > MAX_LINK) {
                parsed.skip(line, editOffset, "Ссылка длиннее 8192 символов. Вставьте каждую ссылку с новой строки.");
                continue;
            }
            String link = body.substring(start, end);
            if (parsed.titles.containsKey(link)) continue;
            if (!link.contains("://")) {
                parsed.skip(line, editOffset, "Не удалось прочитать ссылку. Проверьте, что она скопирована целиком.");
                continue;
            }
            try {
                parsed.titles.put(link, ProxyProfile.parse(link).displayName());
            } catch (ProfileProblem problem) {
                parsed.skip(line, editOffset, problem.getMessage());
            }
            if (parsed.titles.size() > MAX_PROFILES) throw new ProfileProblem("В списке больше 256 профилей. Разделите его на части.");
        }
        if (parsed.titles.isEmpty()) {
            if (parsed.firstProblem != null) throw new ProfileProblem(parsed.firstProblem, parsed.editOffset);
            throw new ProfileProblem("В списке нет ссылок VLESS или Hysteria 2. Проверьте содержимое подписки.");
        }
        return parsed;
    }

    private static String download(String source) throws Exception {
        URI uri;
        try {
            uri = new URI(source);
        } catch (URISyntaxException invalid) {
            throw new ProfileProblem("Нужна корректная HTTPS-ссылка подписки.");
        }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null ||
                uri.getRawFragment() != null || uri.getPort() == 0 || uri.getPort() > 65535)
            throw new ProfileProblem("Нужна HTTPS-ссылка без логина, пароля и фрагмента после знака #.");
        HttpsURLConnection connection = (HttpsURLConnection) uri.toURL().openConnection();
        connection.setUseCaches(false);
        connection.setConnectTimeout(8000);
        connection.setReadTimeout(8000);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("User-Agent", "Volna-Android/2.4");
        try {
            int status = connection.getResponseCode();
            if (status != 200) throw new ProfileProblem("Сервер подписки не вернул список (HTTP " + status + "). Проверьте адрес и срок действия подписки.");
            if (connection.getContentLengthLong() > MAX_BYTES)
                throw new ProfileProblem("Подписка больше 1 МБ. Выберите список меньшего размера.");
            long deadline = android.os.SystemClock.elapsedRealtime() + 15000;
            try (InputStream in = connection.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                for (int n; (n = in.read(buffer)) != -1;) {
                    if (out.size() + n > MAX_BYTES) throw new ProfileProblem("Подписка больше 1 МБ. Выберите список меньшего размера.");
                    if (android.os.SystemClock.elapsedRealtime() > deadline) throw new java.net.SocketTimeoutException();
                    out.write(buffer, 0, n);
                }
                return out.toString("UTF-8");
            }
        } finally { connection.disconnect(); }
    }
}
