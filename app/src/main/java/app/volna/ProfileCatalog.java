package app.volna;

import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

final class ProfileCatalog {
    private static List<Profiles.Entry> current;
    private static JSONObject activeDocument;
    private static long highestRevision = -1;
    private static final String CACHE = "public_catalog";
    private static final String PREVIOUS = "previous_public_catalog";
    private static final String HIGHEST = "public_catalog_highest";

    private static List<Profiles.Entry> parse(JSONObject document) throws Exception {
        if (document.getLong("revision") < 1) throw new IllegalArgumentException();
        JSONArray rows = document.getJSONArray("profiles");
        if (rows.length() > 64) throw new IllegalArgumentException();
        List<Profiles.Entry> result = new ArrayList<>();
        HashSet<String> ids = new HashSet<>();
        for (int i=0; i<rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            String id = row.getString("id"), name = row.getString("name"), uri = row.getString("link");
            if (!id.matches("[a-z0-9-]{1,40}") || !ids.add(id) || name.isEmpty() || name.length() > 80 ||
                    uri.length() > 8192) throw new IllegalArgumentException();
            ProxyProfile.parse(uri);
            result.add(Profiles.bundled(id, name, uri));
        }
        return Collections.unmodifiableList(result);
    }

    private static void activate(JSONObject document, List<Profiles.Entry> parsed) {
        current = parsed;
        activeDocument = document;
        if (document != null) highestRevision = Math.max(highestRevision, document.optLong("revision", -1));
    }

    static synchronized List<Profiles.Entry> entries(Context context) {
        if (current != null) return current;
        current = Collections.emptyList();
        highestRevision = Prefs.get(context).getLong(HIGHEST, -1);
        try (InputStream input = context.getAssets().open("profiles.json");
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            for (int n; (n=input.read(buffer))!=-1;) {
                if (out.size()+n > 65536) throw new java.io.IOException();
                out.write(buffer,0,n);
            }
            JSONObject bundled = new JSONObject(out.toString("UTF-8"));
            activate(bundled, parse(bundled));
        } catch (Exception absent) { }
        String cached = Prefs.get(context).getString(CACHE, null);
        if (cached != null) try {
            boolean encrypted = cached.startsWith(ProfileVault.PREFIX);
            JSONObject document = new JSONObject(encrypted ? ProfileVault.open(cached) : cached);
            long bundledRevision = activeDocument == null ? -1 : activeDocument.getLong("revision");
            List<Profiles.Entry> parsed = parse(document);
            if (Prefs.get(context).getLong(HIGHEST, -1) >= bundledRevision || document.getLong("revision") >= bundledRevision) {
                activate(document, parsed);
                if (!encrypted) {
                    Prefs.get(context).edit().putString(CACHE, ProfileVault.seal(cached))
                            .putLong(HIGHEST, highestRevision).apply();
                }
            } else {
                Prefs.get(context).edit().putString(PREVIOUS, ProfileVault.seal(document.toString()))
                        .putString(CACHE, ProfileVault.seal(activeDocument.toString()))
                        .putLong(HIGHEST, highestRevision).commit();
            }
        } catch (Exception invalid) { }
        return current;
    }

    static boolean refresh(Context context, String site) throws Exception {
        JSONObject document = Updates.catalog(context, site);
        synchronized (ProfileCatalog.class) {
            if (!site.equals(Updates.site(context))) return false;
            entries(context);
            long next = document.getLong("revision");
            if (next <= highestRevision) return false;
            List<Profiles.Entry> parsed = parse(document);
            android.content.SharedPreferences.Editor editor = Prefs.get(context).edit()
                    .putString(CACHE, ProfileVault.seal(document.toString())).putLong(HIGHEST, next);
            if (activeDocument != null) editor.putString(PREVIOUS, ProfileVault.seal(activeDocument.toString()));
            clearRemovedBackup(context, editor, parsed);
            if (!commitCatalog(context, editor)) throw new java.io.IOException("Не удалось сохранить каталог");
            activate(document, parsed);
            LinkService.profilesChanged();
            return true;
        }
    }

    private static boolean commitCatalog(Context context, android.content.SharedPreferences.Editor editor) {
        android.content.SharedPreferences prefs = Prefs.get(context);
        android.content.SharedPreferences.Editor restore = prefs.edit()
                .putString(CACHE, prefs.getString(CACHE, null))
                .putString(PREVIOUS, prefs.getString(PREVIOUS, null))
                .putString(Profiles.BACKUP_ID, prefs.getString(Profiles.BACKUP_ID, null));
        if (prefs.contains(HIGHEST)) restore.putLong(HIGHEST, prefs.getLong(HIGHEST, -1));
        else restore.remove(HIGHEST);
        if (editor.commit()) return true;
        restore.apply();
        return false;
    }

    private static void clearRemovedBackup(Context context, android.content.SharedPreferences.Editor editor,
                                           List<Profiles.Entry> entries) {
        String backup = Prefs.get(context).getString(Profiles.BACKUP_ID, "");
        if (backup.startsWith("bundled-") && entries.stream().noneMatch(entry -> entry.id.equals(backup))) {
            editor.remove(Profiles.BACKUP_ID);
        }
    }

    static synchronized boolean canRollback(Context context) {
        return Prefs.get(context).contains(PREVIOUS);
    }

    static synchronized boolean rollback(Context context) throws Exception {
        entries(context);
        String saved = Prefs.get(context).getString(PREVIOUS, null);
        if (saved == null) return false;
        JSONObject document = new JSONObject(ProfileVault.open(saved));
        List<Profiles.Entry> parsed = parse(document);
        android.content.SharedPreferences.Editor editor = Prefs.get(context).edit()
                .putString(CACHE, saved).putLong(HIGHEST, highestRevision).remove(PREVIOUS);
        clearRemovedBackup(context, editor, parsed);
        if (!commitCatalog(context, editor)) throw new java.io.IOException("Не удалось восстановить каталог");
        activate(document, parsed);
        LinkService.profilesChanged();
        return true;
    }
}
