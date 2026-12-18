package app.volna;

import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {26, 29, 30, 34, 35})
public class CatalogTest {
    private static JSONObject asset(Context app, String name) throws Exception {
        try (InputStream input = app.getAssets().open(name);
             ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            for (int n; (n = input.read(buffer)) != -1;) bytes.write(buffer, 0, n);
            return new JSONObject(bytes.toString("UTF-8"));
        }
    }

    @Test public void websiteCanBeChangedAndRestored() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        boolean preview = app.getResources().getBoolean(R.bool.volna_preview);
        assertEquals(preview ? "app.volna.android.preview" : "app.volna.android", app.getPackageName());
        String original = asset(app, "deployment.json").getString("site");
        assertTrue(original.startsWith("https://"));
        assertEquals(original, Updates.site(app));
        assertEquals(preview, Updates.previewOnStableSite(app));
        Prefs.get(app).edit().putString("site_origin",
                "https://auckland-sophisticated-cindy-sufficiently.trycloudflare.com").commit();
        assertEquals(original, Updates.site(app));
        Updates.changeSite(app, "https://custom.invalid/");
        assertEquals("https://custom.invalid", Updates.site(app));
        assertFalse(Updates.previewOnStableSite(app));
        Updates.changeSite(app, "");
        assertEquals(original, Updates.site(app));
        assertEquals(preview, Updates.previewOnStableSite(app));
    }

    @Test public void bundledProfilesSupersedeOldCacheAndKeepBothSelections() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        JSONObject catalog = asset(app, "profiles.json");
        JSONArray rows = catalog.getJSONArray("profiles");
        assertTrue(rows.length() >= 2);
        JSONObject old = new JSONObject(catalog.toString());
        long previous = catalog.getLong("revision") - 1;
        old.put("revision", previous);
        for (int i = 0; i < rows.length(); i++) {
            old.getJSONArray("profiles").getJSONObject(i).put("name", "Old " + i);
        }
        String primary = "bundled-" + rows.getJSONObject(0).getString("id");
        String backup = "bundled-" + rows.getJSONObject(1).getString("id");
        Prefs.get(app).edit().putString("profile_id", primary).putString(Profiles.BACKUP_ID, backup)
                .putString("public_catalog", old.toString()).putLong("public_catalog_highest", previous).commit();
        ReflectionHelpers.setStaticField(ProfileCatalog.class, "current", null);
        assertTrue(Endpoints.hasStandard());
        List<Profiles.Entry> profiles = Profiles.list(app);
        assertEquals(rows.length() + 1, profiles.size());
        assertEquals(Profiles.STANDARD, profiles.get(0).id);
        assertEquals(primary, Profiles.selected(app).id);
        assertEquals(backup, Profiles.backup(app).id);
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            Profiles.Entry entry = profiles.get(i + 1);
            assertTrue(ids.add(entry.id));
            assertTrue(entry.managed());
            assertEquals(row.getString("name"), entry.name);
            assertTrue(row.getString("link").equals(entry.link));
            assertNotNull(ProxyProfile.parse(entry.link).outbound().getJSONObject("streamSettings"));
        }
    }
}
