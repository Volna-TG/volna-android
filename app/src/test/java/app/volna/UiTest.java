package app.volna;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowDialog;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {26, 29, 30, 34, 35}, qualifiers = "ru-w390dp-h800dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class UiTest {
    private MainActivity activity;

    private View launch(boolean dark, boolean motion) {
        Context app = RuntimeEnvironment.getApplication();
        shadowOf((android.app.Application) app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS);
        Prefs.get(app).edit().clear().putBoolean("winter_always", true).putBoolean("motion", motion)
            .putString("appearance", dark ? "dark" : "light")
            .putLong("update_last_check", System.currentTimeMillis())
            .putLong("catalog_next", System.currentTimeMillis() + 120000)
            .putString("catalog_checked_site", Updates.site(app)).commit();
        activity = Robolectric.buildActivity(MainActivity.class).setup().get();
        idle();
        return activity.getWindow().getDecorView();
    }

    private static void idle() {
        shadowOf(Looper.getMainLooper()).idle();
    }

    private static View find(View view, String label) {
        if (view.getVisibility() != View.VISIBLE) return null;
        if (label.contentEquals(String.valueOf(view.getContentDescription())) ||
            view instanceof TextView && label.contentEquals(((TextView) view).getText())) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View result = find(group.getChildAt(i), label);
                if (result != null) return result;
            }
        }
        return null;
    }

    private static void tap(View root, String label) {
        View target = find(root, label);
        assertNotNull(label, target);
        while (!target.isClickable() && target.getParent() instanceof View) target = (View) target.getParent();
        assertTrue(label, target.performClick());
        idle();
    }

    private static View dialog() {
        Dialog dialog = ShadowDialog.getLatestDialog();
        assertTrue(dialog.isShowing());
        return dialog.getWindow().getDecorView();
    }

    private static void seek(View child, long milliseconds) {
        while (!(child instanceof GuidePreview)) child = (View) child.getParent();
        android.animation.ValueAnimator player = org.robolectric.util.ReflectionHelpers.getField(child, "player");
        assertNotNull(player);
        player.setCurrentPlayTime(milliseconds);
        float fraction = org.robolectric.util.ReflectionHelpers.getField(child, "time");
        assertTrue("Unexpected animation time " + fraction, fraction > 0.4f && fraction < 0.6f);
    }

    private static void capture(View view, String name) throws Exception {
        assertTrue(name, view.getWidth() > 0 && view.getHeight() > 0);
        String output = System.getProperty("volna.screenshots");
        if (output == null) return;
        Bitmap image = Bitmap.createBitmap(view.getWidth(), view.getHeight(), Bitmap.Config.ARGB_8888);
        view.draw(new Canvas(image));
        try (FileOutputStream stream = new FileOutputStream(new File(output, name + ".png"))) {
            image.compress(Bitmap.CompressFormat.PNG, 100, stream);
        } finally {
            image.recycle();
        }
    }

    @Test public void telegramLessonStaysInOneWindow() throws Exception {
        View home = launch(false, true);
        assertTrue(home.findViewById(R.id.proxy_toggle).getGlobalVisibleRect(new android.graphics.Rect()));
        assertTrue(home.findViewById(R.id.tab_connection).getGlobalVisibleRect(new android.graphics.Rect()));
        capture(home, "home");
        tap(home, "Как пользоваться Волной");
        capture(dialog(), "help");
        tap(dialog(), "Подключить Telegram");
        View guide = dialog();
        org.robolectric.shadows.ShadowViewRootImpl window = org.robolectric.shadow.api.Shadow.extract(guide.getParent());
        window.callWindowFocusChanged(true);
        idle();
        assertTrue(guide.hasWindowFocus());
        tap(guide, "Повторить");
        seek(find(guide, "Подключиться"), 1200);
        capture(guide, "power");
        tap(guide, "Подключиться");
        tap(guide, "Открыть Telegram");
        assertSame(guide, dialog());
        capture(guide, "proxy");
        tap(guide, "Подключить прокси");
        seek(find(guide, "Отправить пример"), 2450);
        capture(guide, "chat");
        tap(guide, "Отправить пример");
        assertNotNull(find(guide, "Шаг 5 из 6"));
        tap(guide, "Привет!");
        capture(guide, "read");
        assertNotNull(find(guide, "✓✓"));
        ShadowDialog.getLatestDialog().onBackPressed();
        idle();
        assertNotNull(find(guide, "Шаг 5 из 6"));
        tap(guide, "Далее");
        tap(guide, "Готово");
        assertNotNull(find(dialog(), "Тренировка завершена"));
        assertNull(shadowOf(activity).getNextStartedActivity());
        assertNull(LinkService.live);
    }

    @Test @Config(qualifiers = "ru-w320dp-h568dp-port-mdpi")
    public void compactProfileLessonAndBack() throws Exception {
        View home = launch(true, false);
        tap(home, "Как пользоваться Волной");
        tap(dialog(), "Добавить профиль");
        View guide = dialog();
        assertNull(find(guide, "Повторить"));
        tap(guide, "Профиль");
        tap(guide, "Добавить профиль");
        assertSame(guide, dialog());
        assertNotNull(find(guide, "https://example.org/sub"));
        capture(guide, "import");
        tap(guide, "Назад");
        tap(guide, "Назад");
        tap(guide, "К темам");
        assertNotNull(find(dialog(), "Частые вопросы"));
    }

    @Test public void toggleUsesEntireRow() throws Exception {
        View home = launch(false, false);
        tap(home, "Настройки");
        capture(home, "settings");
        tap(home, "Анимации");
        assertTrue(Prefs.get(activity).getBoolean("motion", false));
        tap(home, "Переходы и отклики интерфейса");
        assertFalse(Prefs.get(activity).getBoolean("motion", true));
    }

    @Test @Config(qualifiers = "ru-w320dp-h568dp-port-mdpi")
    public void largeFontControlsStayReachable() throws Exception {
        RuntimeEnvironment.setFontScale(1.6f);
        View home = launch(true, true);
        View telegram = home.findViewById(R.id.open_telegram);
        assertTrue(telegram.getHeight() >= telegram.getPaddingTop() + telegram.getPaddingBottom() +
            ((ViewGroup) telegram).getChildAt(1).getHeight());
        assertTrue(home.findViewById(R.id.tab_settings).getGlobalVisibleRect(new android.graphics.Rect()));
        capture(home, "large");
        tap(home, "Как пользоваться Волной");
        tap(dialog(), "Подключить Telegram");
        tap(dialog(), "Далее");
        activity.onConfigurationChanged(activity.getResources().getConfiguration());
        idle();
        assertNotNull(find(dialog(), "Шаг 2 из 6"));
        assertTrue(find(dialog(), "Далее").getGlobalVisibleRect(new android.graphics.Rect()));
        capture(dialog(), "large-open");
    }

    @Test @Config(qualifiers = "ru-w640dp-h320dp-land-mdpi")
    public void landscapeLessonRetainsControls() throws Exception {
        View home = launch(false, true);
        tap(home, "Как пользоваться Волной");
        tap(dialog(), "Добавить профиль");
        tap(dialog(), "Далее");
        tap(dialog(), "Далее");
        assertTrue(find(dialog(), "Готово").getGlobalVisibleRect(new android.graphics.Rect()));
        assertTrue(find(dialog(), "Шаг 3 из 3").getGlobalVisibleRect(new android.graphics.Rect()));
        assertTrue(find(dialog(), "Импортировать").getGlobalVisibleRect(new android.graphics.Rect()));
        capture(dialog(), "landscape");
    }

    @Test public void pausingSnowCancelsPendingFrame() {
        launch(true, true);
        WinterSnow snow = org.robolectric.util.ReflectionHelpers.getField(activity, "winterSnow");
        assertNotNull(snow);
        snow.setPlaying(true);
        for (int i = 0; i < 50; i++)
            org.robolectric.util.ReflectionHelpers.callInstanceMethod(snow, "requestFrame");
        assertEquals(Boolean.TRUE, org.robolectric.util.ReflectionHelpers.getField(snow, "framePending"));
        snow.setPlaying(false);
        assertEquals(Boolean.FALSE, org.robolectric.util.ReflectionHelpers.getField(snow, "framePending"));
    }

    @Test public void snowBudgetSurvivesNavigation() {
        View home = launch(true, true);
        WinterSnow.Clock clock = org.robolectric.util.ReflectionHelpers.getField(activity, "snowClock");
        assertNotNull(org.robolectric.util.ReflectionHelpers.getField(activity, "winterSnow"));
        clock.setElapsed(12000);
        tap(home, "Настройки");
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500));
        tap(home, "Закрыть настройки");
        assertSame(clock, org.robolectric.util.ReflectionHelpers.getField(activity, "snowClock"));
        assertNull(org.robolectric.util.ReflectionHelpers.getField(activity, "winterSnow"));
    }

    @Test public void restoresGuideAfterRecreation() {
        View home = launch(false, false);
        tap(home, "Как пользоваться Волной");
        tap(dialog(), "Добавить профиль");
        tap(dialog(), "Далее");
        android.os.Bundle state = new android.os.Bundle();
        org.robolectric.util.ReflectionHelpers.callInstanceMethod(activity, "onSaveInstanceState",
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(android.os.Bundle.class, state));
        ShadowDialog.getLatestDialog().dismiss();
        idle();
        activity = Robolectric.buildActivity(MainActivity.class).setup(state).get();
        idle();
        assertNotNull(find(dialog(), "Шаг 2 из 3"));
        tap(dialog(), "Добавить профиль");
        assertNotNull(find(dialog(), "Шаг 3 из 3"));
    }

    @Test public void finishedSnowStaysFinishedAfterRecreation() {
        launch(true, true);
        WinterSnow.Clock clock = org.robolectric.util.ReflectionHelpers.getField(activity, "snowClock");
        clock.setElapsed(12000);
        android.os.Bundle state = new android.os.Bundle();
        org.robolectric.util.ReflectionHelpers.callInstanceMethod(activity, "onSaveInstanceState",
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(android.os.Bundle.class, state));
        activity = Robolectric.buildActivity(MainActivity.class).setup(state).get();
        idle();
        assertNull(org.robolectric.util.ReflectionHelpers.getField(activity, "winterSnow"));
    }

    @Test public void repeatedNavigationKeepsOnePage() {
        View home = launch(true, false);
        ViewGroup screen = org.robolectric.util.ReflectionHelpers.getField(activity, "screen");
        for (int i = 0; i < 50; i++) {
            tap(home, "Настройки");
            assertEquals(1, screen.getChildCount());
            tap(home, "Закрыть настройки");
            assertEquals(1, screen.getChildCount());
            assertNotNull(find(home, "Готово к работе"));
        }
    }

    @Test public void repeatedSubscriptionLinesPreserveOrderAndLimit() throws Exception {
        java.lang.reflect.Method parse = Profiles.class.getDeclaredMethod("parse", String.class);
        parse.setAccessible(true);
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 10000; i++) {
            text.append("hy2://test@host").append(i % 256).append(".invalid:443\r\n\n");
        }
        java.util.Set<?> result = (java.util.Set<?>) parse.invoke(null, text.toString());
        assertEquals(256, result.size());
        assertEquals("hy2://test@host0.invalid:443", result.iterator().next());
        text.append("hy2://test@extra.invalid:443");
        try {
            parse.invoke(null, text.toString());
            fail("Profile limit ignored");
        } catch (java.lang.reflect.InvocationTargetException failure) {
            assertTrue(failure.getCause() instanceof IllegalArgumentException);
        }
    }

    @Test public void stoppingServiceCancelsPendingTrafficUpdate() {
        LinkService service = Robolectric.buildService(LinkService.class).get();
        org.robolectric.util.ReflectionHelpers.callInstanceMethod(service, "queueTrafficUpdate");
        java.util.concurrent.ScheduledFuture<?> task =
            org.robolectric.util.ReflectionHelpers.getField(service, "trafficTask");
        assertNotNull(task);
        org.robolectric.util.ReflectionHelpers.callInstanceMethod(service, "queueTrafficUpdate");
        assertSame(task, org.robolectric.util.ReflectionHelpers.getField(service, "trafficTask"));
        org.robolectric.util.ReflectionHelpers.callInstanceMethod(service, "closeEngine");
        assertTrue(task.isCancelled());
        assertNull(org.robolectric.util.ReflectionHelpers.getField(service, "trafficTask"));
    }

    @Test public void trafficUsesActiveMonitorUnlessFallbackNeedsStallChecks() {
        LinkService service = Robolectric.buildService(LinkService.class).get();
        org.robolectric.util.ReflectionHelpers.setField(service, "telegramConfigured", true);
        org.robolectric.util.ReflectionHelpers.setField(service, "screenInteractive", true);
        service.stage = ConnectionStage.ACTIVE;
        java.util.concurrent.ScheduledThreadPoolExecutor executor = new java.util.concurrent.ScheduledThreadPoolExecutor(1);
        try {
            java.util.concurrent.ScheduledFuture<?> monitor = executor.schedule(() -> {}, 40, java.util.concurrent.TimeUnit.SECONDS);
            org.robolectric.util.ReflectionHelpers.setField(service, "monitorTask", monitor);
            org.robolectric.util.ReflectionHelpers.callInstanceMethod(service, "queueTrafficUpdate");
            assertNull(org.robolectric.util.ReflectionHelpers.getField(service, "trafficTask"));
            org.robolectric.util.ReflectionHelpers.setField(service, "fallbackConfigured", true);
            org.robolectric.util.ReflectionHelpers.callInstanceMethod(service, "queueTrafficUpdate");
            assertNotNull(org.robolectric.util.ReflectionHelpers.getField(service, "trafficTask"));
            org.robolectric.util.ReflectionHelpers.callInstanceMethod(service, "cancelTrafficUpdate");
            monitor.cancel(false);
            org.robolectric.util.ReflectionHelpers.setField(service, "fallbackConfigured", false);
            org.robolectric.util.ReflectionHelpers.callInstanceMethod(service, "queueTrafficUpdate");
            assertNotNull(org.robolectric.util.ReflectionHelpers.getField(service, "trafficTask"));
        } finally {
            org.robolectric.util.ReflectionHelpers.callInstanceMethod(service, "closeEngine");
            executor.shutdownNow();
        }
    }

    @Test public void stableRouteStopsDelayedRotation() {
        LinkService service = Robolectric.buildService(LinkService.class).get();
        java.util.Set<String> failed = org.robolectric.util.ReflectionHelpers.getField(service, "failedRoutes");
        failed.add("previous");
        java.util.concurrent.ScheduledThreadPoolExecutor executor = new java.util.concurrent.ScheduledThreadPoolExecutor(1);
        try {
            java.util.concurrent.ScheduledFuture<?> task = executor.schedule(() -> {}, 2, java.util.concurrent.TimeUnit.MINUTES);
            org.robolectric.util.ReflectionHelpers.setField(service, "rotationTask", task);
            org.robolectric.util.ReflectionHelpers.callInstanceMethod(service, "routeHealthy");
            assertTrue(task.isCancelled());
            assertTrue(failed.isEmpty());
            assertNull(org.robolectric.util.ReflectionHelpers.getField(service, "rotationTask"));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test public void manualDuplicateKeepsSelection() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        String link = "hy2://test@duplicate.invalid:443";
        String saved = new org.json.JSONArray().put(new org.json.JSONObject()
            .put("id", "keep").put("link", link).put("source", "")).toString();
        Prefs.get(app).edit().clear().putString("profiles_v1", saved).putString("profile_id", "keep").commit();
        assertEquals(1, Profiles.importInput(app, link + "\n" + link));
        assertEquals("keep", Profiles.selected(app).id);
        assertEquals(link, Profiles.selected(app).link);
    }

    @Test public void xraySeparatesNewConnectionsFromHealthChecks() throws Exception {
        String normal = java.util.UUID.randomUUID().toString();
        String direct = java.util.UUID.randomUUID().toString();
        org.json.JSONObject out = new org.json.JSONObject().put("protocol", "freedom");
        org.json.JSONObject config = VlessProfile.config("/tmp/s.sock", normal, direct, out, "/tmp/h.sock", "127.0.0.1");
        assertFalse(config.has("api"));
        org.json.JSONArray listeners = config.getJSONArray("inbounds");
        assertEquals(2, listeners.length());
        org.json.JSONArray clients = listeners.getJSONObject(0).getJSONObject("settings").getJSONArray("clients");
        assertEquals(normal, clients.getJSONObject(0).getString("id"));
        assertEquals(direct, clients.getJSONObject(1).getString("id"));
        org.json.JSONObject rule = config.getJSONObject("routing").getJSONArray("rules").getJSONObject(0);
        assertEquals("vpn", rule.getString("outboundTag"));
        assertEquals("telegram", rule.getJSONArray("inboundTag").getString(0));
        assertEquals(clients.getJSONObject(1).getString("email"), rule.getJSONArray("user").getString(0));
        assertEquals("profile", config.getJSONArray("outbounds").getJSONObject(0).getString("tag"));
        org.json.JSONObject probe = VlessProfile.probeConfig(out, "/tmp/h.sock", "127.0.0.1");
        assertEquals(1, probe.getJSONArray("inbounds").length());
        assertEquals("health-local", probe.getJSONArray("inbounds").getJSONObject(0).getString("tag"));
        assertEquals(1, probe.getJSONArray("outbounds").length());
        assertFalse(probe.has("api") || probe.has("routing"));
        org.json.JSONObject manual = VlessProfile.config("/tmp/s.sock", normal, direct, out, "/tmp/h.sock", null);
        assertEquals(1, manual.getJSONArray("inbounds").length());
        org.json.JSONObject recovery = new org.json.JSONObject(config.toString());
        VlessProfile.addRecovery(recovery, new org.json.JSONObject().put("protocol", "freedom"), "/tmp/r.sock", "127.0.0.1");
        assertEquals(3, recovery.getJSONArray("inbounds").length());
        assertEquals("/tmp/r.sock", recovery.getJSONArray("inbounds").getJSONObject(2).getString("listen"));
        assertEquals("recovery", recovery.getJSONArray("outbounds").getJSONObject(2).getString("tag"));
        org.json.JSONObject recoveryRule = recovery.getJSONObject("routing").getJSONArray("rules").getJSONObject(1);
        assertEquals("recovery-local", recoveryRule.getJSONArray("inboundTag").getString(0));
        assertEquals("recovery", recoveryRule.getString("outboundTag"));
        String output = System.getProperty("volna.testConfigs");
        if (output != null) {
            java.nio.file.Files.write(new File(output, "after.json").toPath(), config.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            java.nio.file.Files.write(new File(output, "recovery.json").toPath(), recovery.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            java.nio.file.Files.write(new File(output, "probe.json").toPath(), probe.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    @Test public void recoveryConfigurationsKeepTheActiveOutboundFirst() throws Exception {
        String output = System.getProperty("volna.testConfigs");
        String vless = "vless://" + java.util.UUID.randomUUID() + "@127.0.0.1:443?sni=example.invalid&";
        String reality = vless + "security=reality&pbk=CQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA&type=";
        String[] links = {reality + "tcp&flow=xtls-rprx-vision", reality + "grpc&serviceName=test",
                reality + "xhttp", vless + "security=tls&type=ws", "hy2://test@127.0.0.1:443?sni=example.invalid"};
        for (int active = 0; active < links.length; active++) {
            for (int primary = 0; primary < 4; primary++) {
                org.json.JSONObject outbound = ProxyProfile.parse(links[active]).outbound;
                org.json.JSONObject config = VlessProfile.config("/tmp/s.sock", java.util.UUID.randomUUID().toString(),
                        java.util.UUID.randomUUID().toString(), outbound, "/tmp/h.sock", "127.0.0.1");
                org.json.JSONObject probe = ProxyProfile.parse(links[primary]).outbound;
                VlessProfile.addRecovery(config, probe, "/tmp/r.sock", "127.0.0.1");
                assertSame(outbound, config.getJSONArray("outbounds").getJSONObject(0));
                assertEquals("profile", outbound.getString("tag"));
                assertSame(probe, config.getJSONArray("outbounds").getJSONObject(2));
                assertEquals("recovery", probe.getString("tag"));
                if (output != null) java.nio.file.Files.write(
                        new File(output, "matrix-" + active + "-" + primary + ".json").toPath(),
                        config.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        }
    }

    @Test public void burstOfConnectionChangesQueuesOneRefresh() {
        View home = launch(true, false);
        Runnable notify = org.robolectric.util.ReflectionHelpers.getField(activity, "connectionChanged");
        java.util.concurrent.atomic.AtomicBoolean queued = org.robolectric.util.ReflectionHelpers.getField(activity, "renderPending");
        for (int i = 0; i < 10000; i++) notify.run();
        assertTrue(queued.get());
        idle();
        assertFalse(queued.get());
        assertNotNull(find(home, "Готово к работе"));
    }

    @Test public void lessonReusesPlayerAndReleasesItOnFocusLoss() {
        View home = launch(false, true);
        tap(home, "Как пользоваться Волной");
        tap(dialog(), "Подключить Telegram");
        View guide = dialog();
        org.robolectric.shadows.ShadowViewRootImpl window = org.robolectric.shadow.api.Shadow.extract(guide.getParent());
        window.callWindowFocusChanged(true);
        idle();
        tap(guide, "Повторить");
        View preview = find(guide, "Подключиться");
        while (!(preview instanceof GuidePreview)) preview = (View) preview.getParent();
        android.animation.ValueAnimator first = org.robolectric.util.ReflectionHelpers.getField(preview, "player");
        assertNotNull(first);
        first.end();
        tap(guide, "Повторить");
        assertSame(first, org.robolectric.util.ReflectionHelpers.getField(preview, "player"));
        seek(preview, 1200);
        window.callWindowFocusChanged(false);
        idle();
        assertNull(org.robolectric.util.ReflectionHelpers.getField(preview, "player"));
    }

    @Test public void artworkSurvivesResizeAndReplaysDeterministically() throws Exception {
        WaveArtwork wave = new WaveArtwork(RuntimeEnvironment.getApplication());
        for (int width : new int[]{330, 640, 330}) {
            wave.layout(0, 0, width, 240);
            Bitmap start = Bitmap.createBitmap(width, 240, Bitmap.Config.ARGB_8888);
            Bitmap end = Bitmap.createBitmap(width, 240, Bitmap.Config.ARGB_8888);
            try {
                wave.seek(0.2f);
                wave.draw(new Canvas(start));
                wave.seek(1f);
                wave.draw(new Canvas(end));
                assertFalse(start.sameAs(end));
                wave.seek(0.2f);
                wave.draw(new Canvas(end));
                assertTrue(start.sameAs(end));
                capture(wave, "partial-" + width);
            } finally {
                start.recycle();
                end.recycle();
            }
        }
    }

    @Test public void relayPrefixAcceptsOnlyAllowedHeaders() {
        for (int word : new int[]{0x48454144, 0x504f5354, 0x47455420, 0x4f505449, 0xeeeeeeee,
                                  0xdddddddd, 0x16030102, 0xef112233}) {
            byte[] packet = java.nio.ByteBuffer.allocate(8).putInt(word).putInt(1).array();
            assertFalse(TgWebEngine.validRelayPrefix(packet));
        }
        assertFalse(TgWebEngine.validRelayPrefix(new byte[8]));
        assertTrue(TgWebEngine.validRelayPrefix(new byte[]{1, 2, 3, 4, 0, 0, 0, -1}));
    }

    @Test public void notificationDoesNotReadApkAndUserCheckFindsPatch() throws Exception {
        String digest = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
        org.json.JSONObject patch = new org.json.JSONObject().put("file", "test.vlp")
            .put("size", 100).put("sha256", digest);
        org.json.JSONObject manifest = new org.json.JSONObject().put("versionCode", 32)
            .put("version", "2.7.11").put("apkSha256", digest).put("apkSize", 1024)
            .put("patches", new org.json.JSONObject().put(digest, patch));
        String site = "https://updates.invalid";
        Updates.Release notice = Updates.selectRelease(site, manifest, null);
        assertEquals(0, notice.patchSize);
        assertEquals(32, notice.code);
        File installed = File.createTempFile("installed", ".apk", RuntimeEnvironment.getApplication().getCacheDir());
        try {
            Updates.Release offer = Updates.selectRelease(site, manifest, installed);
            assertEquals(100, offer.patchSize);
            assertEquals(digest, offer.patchHash);
            java.nio.file.Files.write(installed.toPath(), new byte[]{1, 2, 3});
            assertNull(Updates.selectRelease(site, manifest, installed).patchHash);
        } finally {
            installed.delete();
        }
    }

    @Test public void telegramIpv6DatacentersMatchOfficialClient() throws Exception {
        String[] hosts = {"2001:b28:f23d:f001::a", "2001:67c:4e8:f002::a", "2001:b28:f23d:f003::a",
                          "2001:67c:4e8:f004::a", "2001:b28:f23f:f005::a"};
        for (int i = 0; i < hosts.length; i++) {
            assertEquals(hosts[i], i + 1, TelegramDc.identify(hosts[i]));
            assertEquals(i + 1, TelegramDc.identify(java.net.InetAddress.getByName(hosts[i]).getHostAddress()));
        }
        assertEquals(0, TelegramDc.identify("2001:228:f23d:f001::a"));
        assertEquals(0, TelegramDc.identify("2001:b28:f23d:f005::a"));
        assertEquals(0, TelegramDc.identify("::1"));
    }

    @Test public void redirectsStayInsideGithubReleaseAssets() throws Exception {
        java.net.URL from = new java.net.URL(UpdateSources.RELEASES + "/latest/download/release.json");
        java.net.URL tagged = UpdateSources.redirected(from, "/Volna-TG/volna-android/releases/download/v2.7.11/release.json");
        String asset = "https://release-assets.githubusercontent.com/a?token=test";
        assertEquals(asset, UpdateSources.redirected(tagged, asset).toString());
        for (String invalid : new String[]{null, "http://release-assets.githubusercontent.com/a",
                "https://release-assets.githubusercontent.com.invalid/a", "https://user@release-assets.githubusercontent.com/a",
                "https://github.com/other/repo/releases/download/v2.7.11/release.json",
                "https://release-assets.githubusercontent.com:9443/a", "file:///data/local/"}) {
            assertThrows(java.io.IOException.class, () -> UpdateSources.redirected(from, invalid));
        }
    }

    @Test public void manifestRetryDropsPartialDataAndRespectsCustomSite() throws Exception {
        String origin = "https://test.invalid";
        int[] calls = {0};
        UpdateSources.Transfer transfer = (url, github, size, out) -> {
            calls[0]++;
            if (!github) {
                out.write(99);
                throw new java.net.SocketTimeoutException();
            }
            assertEquals(UpdateSources.RELEASES + "/latest/download/release.json", url);
            out.write(1);
        };
        assertArrayEquals(new byte[]{1}, UpdateSources.manifest(origin, true, transfer));
        assertEquals(2, calls[0]);
        assertFalse(UpdateSources.hasMirror(origin));
        assertThrows(java.net.SocketTimeoutException.class, () -> UpdateSources.manifest(origin, false, transfer));
        assertEquals(3, calls[0]);
    }

    @Test public void apkMirrorRetriesFromZeroAndRejectsBadDigest() throws Exception {
        byte[] bytes = {1, 2, 3};
        String sha = Updates.hex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        Updates.Release release = new Updates.Release("https://test.invalid", new org.json.JSONObject()
            .put("version", "2.7.11").put("versionCode", 32).put("apkSha256", sha).put("apkSize", 3), null);
        int[] calls = {0};
        Updates.Progress progress = new Updates.Progress() {
            public void mirror() { calls[0]++; }
            public void downloading(int n) {}
            public void verifying() {}
            public void fallbackToApk() { fail(); }
        };
        File file = File.createTempFile("build-", ".apk", RuntimeEnvironment.getApplication().getCacheDir());
        try {
            UpdateSources.apk(release, file, true, (url, github, size, out) -> {
                if (!github) {
                    out.write(88);
                    throw new java.net.UnknownHostException();
                }
                assertEquals(UpdateSources.RELEASES + "/download/v2.7.11/volna-2.7.11.apk", url);
                out.write(bytes);
            }, progress);
            assertArrayEquals(bytes, java.nio.file.Files.readAllBytes(file.toPath()));
            assertEquals(1, calls[0]);
            assertThrows(UpdateSources.IntegrityFailure.class, () -> UpdateSources.apk(release, file, true,
                (url, github, size, out) -> out.write(new byte[]{0, 2, 3}), progress));
            assertEquals(2, calls[0]);
            for (java.io.IOException error : new java.io.IOException[]{new java.io.IOException("ENOSPC"),
                    new java.io.InterruptedIOException()}) {
                assertThrows(java.io.IOException.class, () -> UpdateSources.apk(release, file, true,
                    (url, github, size, out) -> { throw error; }, progress));
                assertEquals(2, calls[0]);
            }
        } finally { file.delete(); }
    }

    @Test public void updateErrorsAndCacheCleanupAreSpecific() throws Exception {
        assertTrue(UpdateSources.message(new java.io.IOException("write failed: ENOSPC")).contains("нет места"));
        assertFalse(UpdateSources.message(new java.net.SocketTimeoutException()).contains("мест"));
        assertTrue(UpdateSources.message(new UpdateSources.IntegrityFailure()).contains("Проверка"));
        File dir = java.nio.file.Files.createTempDirectory(RuntimeEnvironment.getApplication().getCacheDir().toPath(), "updates").toFile();
        File apk = new File(dir, Updates.APK_NAME), other = new File(dir, "other.apk");
        File build = new File(dir, "build-1.apk"), patch = new File(dir, "patch-2.vlp");
        try {
            for (File f : new File[]{apk, other, build, patch}) assertTrue(f.createNewFile());
            Updates.clean(dir, true);
            assertTrue(apk.exists() && other.exists());
            assertFalse(build.exists() || patch.exists());
            Updates.clean(dir, false);
            assertTrue(other.exists());
            assertFalse(apk.exists());
        } finally {
            for (File f : new File[]{apk, other, build, patch, dir}) f.delete();
        }
    }

    @Test public void diagnosticsExplainStoppedProxyWithoutStartingIt() {
        View home = launch(true, false);
        tap(home, "Настройки");
        tap(home, "Диагностика прокси");
        assertNotNull(find(dialog(), "Последняя попытка"));
        assertNotNull(find(dialog(), "Прокси не запущен. Включи его на главном экране."));
        assertNull(LinkService.live);
        assertNull(shadowOf(activity).getNextStartedActivity());
    }

    @Test public void telegramSocksRequestReachesIpv6Route() throws Exception {
        byte[] password = "test".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        try (LocalProxy proxy = new LocalProxy(0, () -> fail("Listener stopped"))) {
            proxy.setRoute(socket -> {
                SocksRequest req = SocksRequest.authenticate(proxy, socket, password);
                if (req != null) req.reply(req.port == 443 && TelegramDc.identify(req.host()) == 5 ? 0 : 2);
            });
            try (java.net.Socket client = new java.net.Socket("127.0.0.1", proxy.port())) {
                client.setSoTimeout(3000);
                java.io.DataInputStream in = new java.io.DataInputStream(client.getInputStream());
                java.io.DataOutputStream out = new java.io.DataOutputStream(client.getOutputStream());
                out.write(new byte[]{5, 2, 0, 2});
                assertEquals(0x0502, in.readUnsignedShort());
                out.write(new byte[]{1, 5, 'v', 'o', 'l', 'n', 'a', 4});
                out.write(password);
                assertEquals(0x0100, in.readUnsignedShort());
                out.write(new byte[]{5, 1, 0, 4});
                out.write(java.net.InetAddress.getByName("2001:b28:f23f:f005::a").getAddress());
                out.writeShort(443);
                assertEquals(0x0500, in.readUnsignedShort());
                assertEquals(LocalProxy.Step.ROUTING, proxy.lastStep());
            }
        }
    }
}
