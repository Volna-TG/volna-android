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

    @Test public void settingsCardHasOneContinuousBorder() {
        View home = launch(true, false);
        tap(home, "Настройки");
        ViewGroup row = (ViewGroup) find(home, "Запуск при открытии").getParent().getParent();
        ViewGroup card = (ViewGroup) row.getParent();
        int separator = card.getChildAt(1).getTop();
        assertTrue(separator > 0);
        Bitmap pixels = Bitmap.createBitmap(card.getWidth(), card.getHeight(), Bitmap.Config.ARGB_8888);
        try {
            card.draw(new Canvas(pixels));
            for (int x : new int[]{0, 3, card.getWidth() - 4, card.getWidth() - 1}) {
                int expected = pixels.getPixel(x, separator);
                for (int y = separator - 22; y <= separator + 22; y++) {
                    assertEquals("Edge at " + x + ", " + y, expected, pixels.getPixel(x, y));
                }
            }
        } finally {
            pixels.recycle();
        }
        assertTrue(row.createAccessibilityNodeInfo().isCheckable());
        assertFalse(row.createAccessibilityNodeInfo().isChecked());
        tap(home, "Запуск при открытии");
        assertTrue(row.createAccessibilityNodeInfo().isChecked());
        assertTrue(Prefs.get(activity).getBoolean("open_start", false));
        descendant(row, android.widget.Switch.class).performClick();
        assertFalse(row.createAccessibilityNodeInfo().isChecked());
        assertFalse(Prefs.get(activity).getBoolean("open_start", true));
    }

    @Test public void scrollIsRememberedAcrossPagesAndRecreation() {
        View home = launch(false, false);
        View settings = home.findViewById(R.id.tab_settings);
        View connection = home.findViewById(R.id.tab_connection);
        settings.performClick();
        idle();
        android.widget.ScrollView scroll = org.robolectric.util.ReflectionHelpers.getField(activity, "pageScroll");
        int offset = find(home, "Работа в фоне").getTop() - 10;
        scroll.scrollTo(0, offset);
        assertTrue(offset > 0);
        assertEquals(offset, scroll.getScrollY());
        connection.performClick();
        idle();
        assertEquals(0, ((android.widget.ScrollView) org.robolectric.util.ReflectionHelpers.getField(activity, "pageScroll")).getScrollY());
        assertSame(settings, home.findViewById(R.id.tab_settings));
        settings.performClick();
        idle();
        scroll = org.robolectric.util.ReflectionHelpers.getField(activity, "pageScroll");
        assertEquals(offset, scroll.getScrollY());
        android.os.Bundle saved = new android.os.Bundle();
        org.robolectric.util.ReflectionHelpers.callInstanceMethod(activity, "onSaveInstanceState",
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(android.os.Bundle.class, saved));
        activity = Robolectric.buildActivity(MainActivity.class).setup(saved).get();
        idle();
        scroll = org.robolectric.util.ReflectionHelpers.getField(activity, "pageScroll");
        assertEquals(offset, scroll.getScrollY());
        assertTrue(activity.findViewById(R.id.tab_settings).isSelected());
    }

    @Test public void reversalReusesPagesWithoutJumpOrDuplicateTabs() throws Exception {
        View home = launch(true, true);
        View settings = home.findViewById(R.id.tab_settings);
        View connection = home.findViewById(R.id.tab_connection);
        ViewGroup deck = org.robolectric.util.ReflectionHelpers.getField(activity, "deck");
        View original = deck.getChildAt(0);
        assertTrue(deck.getWidth() > 0);
        assertTrue(android.animation.ValueAnimator.areAnimatorsEnabled());
        assertTrue(settings.performClick());
        assertEquals(2, deck.getChildCount());
        deck.measure(View.MeasureSpec.makeMeasureSpec(deck.getWidth(), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(deck.getHeight(), View.MeasureSpec.EXACTLY));
        deck.layout(deck.getLeft(), deck.getTop(), deck.getRight(), deck.getBottom());
        View target = deck.getChildAt(1);
        for (int i = 0; i < 9; i++) {
            android.animation.ValueAnimator anim = org.robolectric.util.ReflectionHelpers.getField(deck, "slide");
            assertNotNull(anim);
            anim.setCurrentFraction(0.27f);
            float x = original.getTranslationX();
            assertTrue(x < 0 && x > -deck.getWidth());
            assertEquals(deck.getWidth() + x, target.getTranslationX(), 0.1f);
            if (i == 0) capture(home, "transition");
            assertTrue((i % 2 == 0 ? connection : settings).performClick());
            assertEquals(x, original.getTranslationX(), 0.1f);
            assertEquals(2, deck.getChildCount());
            assertSame(original, deck.getChildAt(0));
            assertSame(target, deck.getChildAt(1));
        }
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500));
        assertEquals(1, deck.getChildCount());
        assertSame(original, deck.getChildAt(0));
        assertEquals(0f, original.getTranslationX(), 0f);
        assertTrue(connection.isSelected());
        assertFalse(settings.isSelected());
        assertNull(org.robolectric.util.ReflectionHelpers.getField(deck, "slide"));
        assertTrue(settings.performClick());
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500));
        assertEquals(1, deck.getChildCount());
        assertNull(home.findViewById(R.id.proxy_toggle));
        assertNull(org.robolectric.util.ReflectionHelpers.getField(activity, "powerIcon"));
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

    private static <T extends View> T descendant(View view, Class<T> type) {
        if (type.isInstance(view)) return type.cast(view);
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                T child = descendant(group.getChildAt(i), type);
                if (child != null) return child;
            }
        }
        return null;
    }

    private static void waitForDialog(String label) throws Exception {
        for (int i = 0; i < 250; i++) {
            idle();
            Dialog current = ShadowDialog.getLatestDialog();
            if (current != null && current.isShowing() && find(dialog(), label) != null) return;
            Thread.sleep(8);
        }
        fail("Missing dialog " + label);
    }

    private static final String VLESS = "vless://f31e876f-cfd7-4885-98cd-4aebfc2a40ac@private.invalid:443?";
    private static final String REALITY = "security=reality&pbk=CQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA&";

    @Test public void profileErrorsAreSpecificAndDoNotEchoSecrets() throws Exception {
        String[][] cases = {
            {VLESS + "security=reality&pbk=secret", "pbk"},
            {VLESS + REALITY + "sid=abc", "sid"},
            {VLESS + "type=grpc&" + REALITY, "serviceName"},
            {VLESS + "type=grpc&serviceName=t&mode=wrong&" + REALITY, "mode"},
            {VLESS + "type=grpc&serviceName=t&authority=%0D&" + REALITY, "authority"},
            {VLESS + "type=xhttp&mode=wrong&" + REALITY, "mode"},
            {VLESS + "type=ws&security=tls&path=abc", "path"},
            {VLESS + "type=ws&security=tls&alpn=h2", "alpn"},
            {VLESS + "type=ws&security=tls&allowInsecure=1", "сертификата"},
            {VLESS + "type=ws&security=tls&flow=wrong", "flow"},
            {VLESS + "type=tcp&security=tls", "Reality"},
            {VLESS + "type=ws&security=none", "TLS"},
            {VLESS + "type=kcp&security=reality", "type"},
            {VLESS + "security=reality&encryption=wrong", "encryption"},
            {"vless://secret@private.invalid:443?security=tls&type=ws", "UUID"},
            {"vless://secret@private.invalid:70000", "порт"},
            {"hy2://secret@private.invalid?insecure=1", "отпечаток"},
            {"hy2://secret@private.invalid?fake=true", "неподдерживаемый"},
            {"ss://secret@private.invalid", "не поддерживается"}
        };
        for (String[] c : cases) {
            ProfileProblem problem = assertThrows(ProfileProblem.class, () -> Profiles.parse(c[0]));
            String message = ProfileProblem.describe(problem);
            assertTrue(c[1] + " not found in " + message, message.contains(c[1]));
            assertFalse(message.contains("secret"));
            assertFalse(message.contains("private.invalid"));
            assertFalse(message.contains("f31e876f"));
            assertFalse(message.contains("CQAAAA"));
        }
        assertFalse(ProfileProblem.describe(new IllegalArgumentException("secret")).contains("secret"));
        assertTrue(ProfileProblem.describe(new java.net.SocketTimeoutException()).contains("вовремя"));
        assertThrows(ProfileProblem.class, () -> Profiles.importInput(RuntimeEnvironment.getApplication(), "https://a.invalid\nhttps://b.invalid"));
    }

    @Test public void mixedListReportsOnlyRejectedLinesAndKeepsLabels() throws Exception {
        String valid = VLESS + "type=WS&security=TLS&path=%2Fa#Мой профиль";
        String mixed = "\uFEFF# comment\n" + valid + "\r\n" + VLESS + "security=reality\n" + valid + "\nhy2://pass@private.invalid#Hi%20there\nbad";
        Profiles.Parsed result = Profiles.parse(mixed);
        assertEquals(2, result.titles.size());
        assertEquals("Мой профиль", result.titles.get(valid));
        assertEquals("Hi there", new java.util.ArrayList<>(result.titles.values()).get(1));
        assertEquals(2, result.skipped);
        assertTrue(result.firstProblem.startsWith("Строка 3."));
        assertTrue(result.firstProblem.contains("pbk"));
        String encoded = android.util.Base64.encodeToString(mixed.getBytes(java.nio.charset.StandardCharsets.UTF_8), android.util.Base64.NO_WRAP);
        Profiles.Parsed decoded = Profiles.parse(encoded);
        assertEquals(result.titles, decoded.titles);
        assertEquals(-1, decoded.editOffset);
        assertEquals("/a", ProxyProfile.parse(valid).outbound().getJSONObject("streamSettings")
                .getJSONObject("wsSettings").getString("path"));
    }

    @Test public void problemOffsetsReferToOriginalTextIncludingBlankAndCrLines() throws Exception {
        String valid = VLESS + REALITY + "type=tcp";
        String invalid = VLESS + REALITY + "type=grpc";
        String head = "  \r\n\n\uFEFF# comment\r  ";
        ProfileProblem problem = assertThrows(ProfileProblem.class, () -> Profiles.parse(head + invalid));
        assertEquals(head.length(), problem.editOffset);
        assertTrue(problem.getMessage().startsWith("Строка 4."));
        String mixed = head + valid + "\r\n\r  " + invalid;
        Profiles.Parsed result = Profiles.parse(mixed);
        assertEquals(mixed.indexOf(invalid), result.editOffset);
        assertTrue(result.firstProblem.startsWith("Строка 6."));
        assertEquals(1, result.skipped);
        assertTrue(result.titles.containsKey(valid));
        String encoded = android.util.Base64.encodeToString(invalid.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                android.util.Base64.NO_WRAP);
        assertEquals(-1, assertThrows(ProfileProblem.class, () -> Profiles.parse("\uFEFF" + encoded)).editOffset);
        assertThrows(ProfileProblem.class, () -> Profiles.importInput(RuntimeEnvironment.getApplication(),
                "https://a.invalid\rhttps://b.invalid"));
    }

    @Test @Config(qualifiers = "ru-w320dp-h480dp-port-mdpi")
    public void importErrorStaysReadableAndRestoresDraft() throws Exception {
        View home = launch(true, false);
        tap(home, "Настройки");
        tap(home, "Профиль");
        tap(dialog(), "Добавить профиль");
        tap(dialog(), "Импортировать");
        assertNotNull(find(dialog(), "Вставьте ссылку на профиль или HTTPS-подписку."));
        tap(dialog(), "ОК");
        String draft = "\n\n# test\n  " + VLESS + REALITY + "type=grpc";
        android.widget.EditText field = descendant(dialog(), android.widget.EditText.class);
        assertFalse(field.isSaveEnabled());
        field.setText(draft);
        tap(dialog(), "Импортировать");
        waitForDialog("Не удалось импортировать");
        String reason = assertThrows(ProfileProblem.class, () -> Profiles.parse(draft)).getMessage();
        TextView message = (TextView) find(dialog(), reason);
        assertNotNull(message);
        assertNotNull(descendant(dialog(), android.widget.ScrollView.class));
        assertTrue(message.getLineCount() > 1);
        assertEquals(0, message.getLayout().getEllipsisCount(message.getLineCount() - 1));
        assertTrue(find(dialog(), "ОК").getGlobalVisibleRect(new android.graphics.Rect()));
        capture(dialog(), "import-problem");
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(30));
        assertSame(message, find(dialog(), reason));
        tap(dialog(), "ОК");
        android.widget.EditText restored = descendant(dialog(), android.widget.EditText.class);
        assertEquals(draft, restored.getText().toString());
        assertEquals(draft.indexOf(VLESS), restored.getSelectionStart());
    }

    @Test @Config(qualifiers = "ru-w640dp-h320dp-land-mdpi")
    public void partialImportCanBeCorrectedInLandscape() throws Exception {
        RuntimeEnvironment.setFontScale(1.6f);
        View home = launch(true, false);
        seedProfiles(2);
        tap(home, "Настройки");
        tap(home, "Профиль");
        tap(dialog(), "Добавить профиль");
        String text = VLESS + REALITY + "type=tcp#Швейцария\n" + VLESS + REALITY + "type=grpc";
        android.widget.EditText edit = descendant(dialog(), android.widget.EditText.class);
        assertTrue(edit.getHeight() >= 48);
        edit.setText(text);
        tap(dialog(), "Импортировать");
        waitForDialog("Часть ссылок пропущена");
        capture(dialog(), "import-mixed-large");
        android.widget.ScrollView scroll = descendant(dialog(), android.widget.ScrollView.class);
        assertNotNull(scroll);
        assertTrue("No space for the error", scroll.getHeight() >= 48);
        android.graphics.Rect visible = new android.graphics.Rect();
        View fix = find(dialog(), "Исправить");
        assertTrue(fix.getGlobalVisibleRect(visible));
        assertEquals(fix.getHeight(), visible.height());
        assertTrue(find(dialog(), "ОК").getGlobalVisibleRect(visible));
        assertEquals("custom-0", Profiles.selected(activity).id);
        tap(dialog(), "Исправить");
        android.widget.EditText restored = descendant(dialog(), android.widget.EditText.class);
        assertEquals(text, restored.getText().toString());
        assertEquals(text.lastIndexOf(VLESS), restored.getSelectionStart());
    }

    private void seedProfiles(int count) throws Exception {
        org.json.JSONArray profiles = new org.json.JSONArray();
        for (int i = 0; i < count; i++) {
            profiles.put(new org.json.JSONObject().put("id", "custom-" + i).put("source", "")
                    .put("link", VLESS + REALITY + "type=tcp#" + (i == 0 ? "Швейцария" : i == 1 ? "Финляндия" : "Профиль%20" + i)));
        }
        Prefs.get(activity).edit().putString("profiles_v1", profiles.toString()).putString("profile_id", "custom-0").commit();
    }

    @Test public void backupListShowsPrimaryButBlocksSelection() throws Exception {
        View home = launch(true, false);
        String[] oldBases = org.robolectric.util.ReflectionHelpers.getStaticField(Endpoints.class, "bases");
        Object oldCatalog = org.robolectric.util.ReflectionHelpers.getStaticField(ProfileCatalog.class, "current");
        try {
            verifyBackupList(home);
        } finally {
            org.robolectric.util.ReflectionHelpers.setStaticField(Endpoints.class, "bases", oldBases);
            org.robolectric.util.ReflectionHelpers.setStaticField(ProfileCatalog.class, "current", oldCatalog);
        }
    }

    private void verifyBackupList(View home) throws Exception {
        org.robolectric.util.ReflectionHelpers.setStaticField(Endpoints.class, "bases", new String[]{"test.invalid"});
        org.robolectric.util.ReflectionHelpers.setStaticField(ProfileCatalog.class, "current", java.util.Arrays.asList(
            Profiles.bundled("de1", "Германия · TCP", VLESS + REALITY),
            Profiles.bundled("de2", "Германия · gRPC", VLESS + REALITY + "type=grpc&serviceName=t"),
            Profiles.bundled("de3", "Германия · XHTTP", VLESS + REALITY + "type=xhttp")));
        seedProfiles(2);
        tap(home, "Настройки");
        assertTrue(Profiles.select(activity, Profiles.STANDARD));
        for (String id : new String[]{Profiles.STANDARD, "bundled-de3", "custom-0", "custom-1"}) {
            assertTrue(Profiles.select(activity, id));
            tap(home, "Запасной профиль");
            android.widget.ListView list = descendant(dialog(), android.widget.ListView.class);
            assertNotNull(list);
            assertEquals(7, list.getCount());
            assertNull(descendant(dialog(), android.widget.EditText.class));
            java.util.List<Profiles.Entry> profiles = Profiles.list(activity);
            assertEquals("Выключен", list.getAdapter().getItem(0));
            for (int i = 0; i < profiles.size(); i++) {
                Profiles.Entry entry = profiles.get(i);
                assertEquals(entry.name, list.getAdapter().getItem(i + 1));
                assertEquals(!entry.id.equals(id), list.getAdapter().isEnabled(i + 1));
            }
            assertNotNull(find(dialog(), "Основной · нельзя выбрать запасным"));
            assertFalse(Profiles.setBackup(activity, id));
            int locked = 1;
            while (locked < list.getCount() && list.getAdapter().isEnabled(locked)) locked++;
            assertTrue(locked < list.getCount());
            Dialog opened = ShadowDialog.getLatestDialog();
            list.performItemClick(list.getAdapter().getView(locked, null, list), locked, locked);
            idle();
            assertTrue(opened.isShowing());
            assertNull(Profiles.backup(activity));
            if (id.equals(Profiles.STANDARD)) capture(dialog(), "backup-six");
            tap(dialog(), "Закрыть диалог");
        }
        assertTrue(Profiles.setBackup(activity, "custom-0"));
        assertTrue(Profiles.select(activity, "custom-0"));
        assertNull(Profiles.backup(activity));
        assertFalse(Prefs.get(activity).contains(Profiles.BACKUP_ID));
    }

    @Test @Config(qualifiers = "ru-w320dp-h480dp-port-mdpi")
    public void backupListReusesRowsAndReachesLastProfile() throws Exception {
        View home = launch(false, false);
        seedProfiles(256);
        tap(home, "Настройки");
        tap(home, "Запасной профиль");
        android.widget.ListView list = descendant(dialog(), android.widget.ListView.class);
        int last = list.getCount() - 1;
        assertTrue(last >= 256);
        assertTrue(list.isVerticalScrollBarEnabled());
        assertTrue(list.getChildCount() > 0 && list.getChildCount() < 15);
        assertTrue(list.canScrollVertically(1));
        list.setSelection(last);
        idle();
        assertEquals(last, list.getLastVisiblePosition());
        assertNotNull(find(dialog(), "Профиль 255"));
        capture(dialog(), "backup-end");
        assertTrue(list.performItemClick(list.getChildAt(last - list.getFirstVisiblePosition()), last, last));
        idle();
        assertEquals("custom-255", Profiles.backup(activity).id);
        assertNotNull(find(home, "Профиль 255"));
    }

    @Test public void searchKeepsOriginalIdsAndBlocksThePrimary() throws Exception {
        View home = launch(true, false);
        seedProfiles(64);
        tap(home, "Настройки");
        tap(home, "Запасной профиль");
        android.widget.ListView list = descendant(dialog(), android.widget.ListView.class);
        android.widget.EditText search = descendant(dialog(), android.widget.EditText.class);
        int total = Profiles.list(activity).size() + 1;
        assertEquals(total, list.getCount());
        assertTrue(total >= 65);
        assertEquals("Найти профиль", search.getHint().toString());
        assertFalse(search.isSaveEnabled());
        int searchHeight = search.getHeight();
        assertTrue("Empty search needs a full touch target", searchHeight >= 48);
        search.setText("   швейЦ  ");
        idle();
        assertEquals(searchHeight, search.getHeight());
        assertEquals(1, list.getCount());
        assertEquals("Швейцария", list.getAdapter().getItem(0));
        assertFalse(list.getAdapter().isEnabled(0));
        list.performItemClick(list.getChildAt(0), 0, list.getItemIdAtPosition(0));
        idle();
        assertNull(Profiles.backup(activity));
        assertTrue(ShadowDialog.getLatestDialog().isShowing());
        search.setText("не существует");
        idle();
        assertNotNull(find(dialog(), "Профили не найдены"));
        assertFalse(list.getAdapter().isEnabled(0));
        tap(dialog(), "Очистить поиск");
        assertEquals(searchHeight, search.getHeight());
        assertEquals(total, list.getCount());
        search.setText("ПРОФИЛЬ 6");
        idle();
        assertEquals(5, list.getCount());
        assertEquals("Профиль 63", list.getAdapter().getItem(4));
        assertEquals(total - 1, list.getItemIdAtPosition(4));
        capture(dialog(), "backup-search");
        list.performItemClick(list.getChildAt(4), 4, list.getItemIdAtPosition(4));
        idle();
        assertEquals("custom-63", Profiles.backup(activity).id);
        assertEquals("custom-0", Profiles.selected(activity).id);
        tap(home, "Запасной профиль");
        list = descendant(dialog(), android.widget.ListView.class);
        assertEquals(total - 1, list.getLastVisiblePosition());
        assertNotNull(find(dialog(), "Профиль 63"));
    }

    @Test @Config(qualifiers = "ru-w640dp-h320dp-land-mdpi")
    public void searchAndActionsLeaveSpaceForProfilesInLandscape() throws Exception {
        RuntimeEnvironment.setFontScale(1.6f);
        View home = launch(false, false);
        seedProfiles(40);
        tap(home, "Настройки");
        tap(home, "Профиль");
        android.widget.EditText field = descendant(dialog(), android.widget.EditText.class);
        field.setText("  фИНл ");
        idle();
        capture(dialog(), "route-search-landscape");
        android.widget.ListView list = descendant(dialog(), android.widget.ListView.class);
        assertTrue("No space for profiles", list.getHeight() >= 48);
        assertEquals(1, list.getCount());
        android.graphics.Rect visible = new android.graphics.Rect();
        for (String action : new String[]{"Добавить профиль", "Управление профилями"}) {
            View button = find(dialog(), action);
            assertTrue(button.getGlobalVisibleRect(visible));
            assertEquals(button.getHeight(), visible.height());
        }
        assertTrue(find(dialog(), "Управление профилями").getLeft() - find(dialog(), "Добавить профиль").getRight() >= 8);
        list.performItemClick(list.getChildAt(0), 0, list.getItemIdAtPosition(0));
        idle();
        assertEquals("custom-1", Profiles.selected(activity).id);
    }

    @Test public void repeatedSubscriptionLinesPreserveOrderAndLimit() throws Exception {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 10000; i++) {
            text.append("hy2://test@host").append(i % 256).append(".invalid:443\r\n\n");
        }
        java.util.Set<?> result = Profiles.parse(text.toString()).titles.keySet();
        assertEquals(256, result.size());
        assertEquals("hy2://test@host0.invalid:443", result.iterator().next());
        text.append("hy2://test@extra.invalid:443");
        assertThrows(ProfileProblem.class, () -> Profiles.parse(text.toString()));
    }

    @Test public void widgetLayoutsKeepStatusWaveAndTelegramVisible() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        for (boolean wide : new boolean[]{true, false}) {
            android.widget.RemoteViews remote = new android.widget.RemoteViews(app.getPackageName(),
                    wide ? R.layout.widget_wide : R.layout.widget_square);
            remote.setTextViewCompoundDrawablesRelative(R.id.widget_title, 0, 0, R.drawable.widget_snowflake, 0);
            remote.setTextViewText(R.id.widget_action, "Отключить");
            if (wide) remote.setTextViewText(R.id.widget_profile, "Германия · TCP");
            android.widget.FrameLayout host = new android.widget.FrameLayout(app);
            View widget = remote.apply(app, host);
            for (boolean action : new boolean[]{true, false}) {
                remote.setTextViewText(R.id.widget_status, (action ? ConnectionStage.IDLE : ConnectionStage.OFF).widgetLabel);
                remote.setImageViewResource(R.id.widget_wave, action ? R.drawable.widget_wave_ready : R.drawable.widget_wave_off);
                remote.setViewVisibility(R.id.widget_action, action ? View.VISIBLE : View.GONE);
                remote.reapply(app, widget);
                int width = wide ? 260 : 124;
                int height = 124;
                widget.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
                widget.layout(0, 0, width, height);
                TextView title = widget.findViewById(R.id.widget_title);
                assertNotNull(title.getCompoundDrawablesRelative()[2]);
                View wave = widget.findViewById(R.id.widget_wave);
                View status = widget.findViewById(R.id.widget_status);
                assertTrue(wave.getWidth() > 0 && wave.getHeight() >= 24);
                assertTrue(wave.getBottom() <= status.getTop());
                assertTrue(status.getHeight() >= 10);
                if (action) assertTrue(status.getBottom() <= widget.findViewById(R.id.widget_action).getTop());
                if (wide) {
                    View button = widget.findViewById(R.id.widget_telegram);
                    assertTrue(button.getHeight() >= 48);
                    assertTrue(button.getBottom() <= ((View) button.getParent()).getHeight());
                }
                capture(widget, "widget-" + (wide ? "wide" : "compact") + (action ? "-on" : "-off"));
            }
        }
    }

    @Test public void noWidgetSkipsUpdatesUntilProviderIsEnabled() {
        Context app = RuntimeEnvironment.getApplication();
        VolnaWidget widget = new VolnaWidget();
        java.util.concurrent.atomic.AtomicBoolean queued = org.robolectric.util.ReflectionHelpers
                .getStaticField(VolnaWidget.class, "queued");
        idle();
        widget.onDisabled(app);
        try {
            for (int i = 0; i < 1000; i++) VolnaWidget.refresh(app);
            assertFalse(queued.get());
            widget.onEnabled(app);
            VolnaWidget.refresh(app);
            assertTrue(queued.get());
            idle();
            assertFalse(queued.get());
            VolnaWidget.refresh(app);
            assertFalse(queued.get());
        } finally {
            widget.onEnabled(app);
            idle();
        }
    }

    @Test public void restartBurstAppliesOnlyTheLatestRequestAndStopStaysStopped() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        Prefs.get(app).edit().clear().commit();
        String[] oldBases = org.robolectric.util.ReflectionHelpers.getStaticField(Endpoints.class, "bases");
        Object oldCatalog = org.robolectric.util.ReflectionHelpers.getStaticField(ProfileCatalog.class, "current");
        org.robolectric.util.ReflectionHelpers.setStaticField(Endpoints.class, "bases", new String[0]);
        org.robolectric.util.ReflectionHelpers.setStaticField(ProfileCatalog.class, "current", java.util.Collections.emptyList());
        java.util.concurrent.ScheduledThreadPoolExecutor serial =
                org.robolectric.util.ReflectionHelpers.getStaticField(LinkService.class, "serial");
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger starts = new java.util.concurrent.atomic.AtomicInteger();
        org.robolectric.android.controller.ServiceController<LinkService> controller = Robolectric.buildService(LinkService.class);
        LinkService service = controller.create().get();
        Runnable event = () -> { if (service.starting) starts.incrementAndGet(); };
        try {
            assertFalse(serial.allowsCoreThreadTimeOut());
            LinkService.addListener(event);
            serial.submit(() -> release.await(8, java.util.concurrent.TimeUnit.SECONDS));
            for (int i = 1; i <= 50; i++) {
                service.onStartCommand(new android.content.Intent(LinkService.RESTART), 0, i);
            }
            assertTrue((boolean) org.robolectric.util.ReflectionHelpers.callInstanceMethod(service, "startupCancelled"));
            release.countDown();
            serial.submit(() -> {}).get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(1, starts.get());
            assertEquals("Сначала добавьте профиль.", service.error);
            assertFalse((boolean) org.robolectric.util.ReflectionHelpers.callInstanceMethod(service, "startupCancelled"));
            assertFalse(Prefs.get(app).getBoolean("wanted", true));
            int port = Prefs.localPort(app);
            assertTrue(port > 0);
            service.onStartCommand(new android.content.Intent(LinkService.STOP), 0, 51);
            assertEquals(android.app.Service.START_NOT_STICKY, service.onStartCommand(null, 0, 52));
            serial.submit(() -> {}).get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertFalse(Prefs.get(app).getBoolean("wanted", true));
            assertEquals(1, starts.get());
        } finally {
            release.countDown();
            LinkService.removeListener(event);
            controller.destroy();
            serial.submit(() -> {}).get(5, java.util.concurrent.TimeUnit.SECONDS);
            org.robolectric.util.ReflectionHelpers.setStaticField(Endpoints.class, "bases", oldBases);
            org.robolectric.util.ReflectionHelpers.setStaticField(ProfileCatalog.class, "current", oldCatalog);
        }
        assertTrue(serial.allowsCoreThreadTimeOut());
        assertNull(LinkService.live);
        assertNull(org.robolectric.util.ReflectionHelpers.getField(service, "local"));
        idle();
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

    @Test public void inactiveScreenDoesNotPollConfirmedTrafficWithoutFallback() {
        LinkService service = Robolectric.buildService(LinkService.class).get();
        org.robolectric.util.ReflectionHelpers.setField(service, "telegramConfigured", true);
        org.robolectric.util.ReflectionHelpers.setField(service, "screenInteractive", false);
        service.stage = ConnectionStage.ACTIVE;
        for (int i = 0; i < 1000; i++) {
            org.robolectric.util.ReflectionHelpers.callInstanceMethod(service, "queueTrafficUpdate");
        }
        assertNull(org.robolectric.util.ReflectionHelpers.getField(service, "trafficTask"));
        org.robolectric.util.ReflectionHelpers.setField(service, "fallbackConfigured", true);
        org.robolectric.util.ReflectionHelpers.callInstanceMethod(service, "queueTrafficUpdate");
        java.util.concurrent.ScheduledFuture<?> task =
                org.robolectric.util.ReflectionHelpers.getField(service, "trafficTask");
        assertNotNull(task);
        assertTrue(task.getDelay(java.util.concurrent.TimeUnit.MILLISECONDS) > 4000);
        for (int i = 0; i < 1000; i++) {
            org.robolectric.util.ReflectionHelpers.callInstanceMethod(service, "queueTrafficUpdate");
        }
        assertSame(task, org.robolectric.util.ReflectionHelpers.getField(service, "trafficTask"));
        org.robolectric.util.ReflectionHelpers.callInstanceMethod(service, "closeEngine");
        assertTrue(task.isCancelled());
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

    @Test public void oldRouteCheckCannotFinishNewCheck() {
        LinkService service = Robolectric.buildService(LinkService.class).get();
        XrayEngine engine = new XrayEngine();
        Object old = new Object();
        Object fresh = new Object();
        org.robolectric.util.ReflectionHelpers.setField(service, "routeCheck", old);
        org.robolectric.util.ReflectionHelpers.setField(service, "lastTraffic", 100022L);
        org.robolectric.util.ReflectionHelpers.setField(service, "awaitingReply", 100041L);
        org.robolectric.util.ReflectionHelpers.callInstanceMethod(service, "resetTraffic");
        assertNull(org.robolectric.util.ReflectionHelpers.getField(service, "routeCheck"));
        assertEquals(0L, (long) org.robolectric.util.ReflectionHelpers.getField(service, "awaitingReply"));
        assertEquals(0L, (long) org.robolectric.util.ReflectionHelpers.getField(service, "lastTraffic"));
        org.robolectric.util.ReflectionHelpers.setField(service, "routeCheck", fresh);
        boolean accepted = org.robolectric.util.ReflectionHelpers.callInstanceMethod(service, "finishRouteCheck",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Object.class, old),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(XrayEngine.class, engine));
        assertFalse(accepted);
        assertSame(fresh, org.robolectric.util.ReflectionHelpers.getField(service, "routeCheck"));
        org.robolectric.util.ReflectionHelpers.callInstanceMethod(service, "closeEngine");
        assertNull(org.robolectric.util.ReflectionHelpers.getField(service, "routeCheck"));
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

    @Test public void vaultFormatIsReadableWithPreviousIvAndTagLayout() throws Exception {
        byte[] key = new byte[32];
        new java.util.Random(132).nextBytes(key);
        javax.crypto.spec.SecretKeySpec secret = new javax.crypto.spec.SecretKeySpec(key, "AES");
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 256; i++) text.append("Профиль ").append(i).append(" ").append(VLESS).append(REALITY).append("\n");
        for (String plain : new String[]{"", "[]", "Швейцария", text.toString()}) {
            javax.crypto.Cipher enc = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            enc.init(javax.crypto.Cipher.ENCRYPT_MODE, secret);
            String stored = ProfileVault.encrypt(plain, enc);
            assertTrue(stored.startsWith("gcm1."));
            byte[] blob = android.util.Base64.decode(stored.substring(5), android.util.Base64.NO_WRAP);
            byte[] original = plain.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(12 + original.length + 16, blob.length);
            javax.crypto.Cipher dec = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            dec.init(javax.crypto.Cipher.DECRYPT_MODE, secret, new javax.crypto.spec.GCMParameterSpec(128, blob, 0, 12));
            assertArrayEquals(original, dec.doFinal(blob, 12, blob.length - 12));
        }
    }

    @Test public void importedProfilesRoundTripAndReleaseUnderMemoryPressure() throws Exception {
        String source = "https://list.invalid/s?key=%22%5C&flag=1";
        String link = "hy2://test@duplicate.invalid:443#Имя%20%22профиля%22";
        java.util.List<Profiles.Entry> originals = java.util.Arrays.asList(
                new Profiles.Entry("тест\"\\\n", link, source),
                new Profiles.Entry("two", "hy2://test@second.invalid:443", source),
                new Profiles.Entry("three", "hy2://test@third.invalid:443", ""));
        String saved = Profiles.serialize(originals);
        java.util.List<Profiles.Entry> parsed = Profiles.decode(saved);
        assertEquals(3, parsed.size());
        for (int i = 0; i < parsed.size(); i++) {
            assertEquals(originals.get(i).id, parsed.get(i).id);
            assertEquals(originals.get(i).name, parsed.get(i).name);
            assertEquals(originals.get(i).link, parsed.get(i).link);
            assertEquals(originals.get(i).source, parsed.get(i).source);
        }
        assertSame(parsed.get(0).source, parsed.get(1).source);
        android.app.Application app = RuntimeEnvironment.getApplication();
        Prefs.get(app).edit().clear().putString("profiles_v1", saved).putString("profile_id", "two").commit();
        assertEquals("two", Profiles.selected(app).id);
        for (int level : new int[]{android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
                android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
                android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND}) {
            Class<?> type = Class.forName("app.volna.Profiles$Cache");
            java.lang.reflect.Constructor<?> constructor = type.getDeclaredConstructor(String.class, java.util.List.class);
            constructor.setAccessible(true);
            Object cache = constructor.newInstance(saved, parsed);
            org.robolectric.util.ReflectionHelpers.setStaticField(Profiles.class, "cache", cache);
            app.onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN);
            assertSame(cache, org.robolectric.util.ReflectionHelpers.getStaticField(Profiles.class, "cache"));
            app.onTrimMemory(level);
            assertNull(org.robolectric.util.ReflectionHelpers.getStaticField(Profiles.class, "cache"));
            assertEquals("two", Profiles.selected(app).id);
        }
    }

    @Test public void updateCheckSharesCooldownAndRejectsLateResultsFromPreviousSite() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        String origin = "https://a.invalid";
        Prefs.get(app).edit().clear().commit();
        Updates.changeSite(app, origin);
        long now = 1700000000000L;
        assertTrue(Updates.due(app, now));
        Updates.recordCheck(app, origin, false, now);
        assertFalse(Updates.due(app, now + 899999));
        assertTrue(Updates.due(app, now + 900000));
        assertTrue(Updates.due(app, now - 1));
        Updates.recordCheck(app, origin, true, now);
        assertFalse(Prefs.get(app).contains("update_retry_site"));
        assertFalse(Updates.due(app, now + Updates.CHECK_INTERVAL_MS - 1));
        assertTrue(Updates.due(app, now + Updates.CHECK_INTERVAL_MS));
        assertTrue(Updates.due(app, now - 1));
        Updates.changeSite(app, "https://b.invalid");
        Updates.recordCheck(app, origin, true, now + 1);
        assertTrue(Updates.due(app, now + 2));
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
                org.json.JSONObject outbound = ProxyProfile.parse(links[active]).outbound();
                org.json.JSONObject config = VlessProfile.config("/tmp/s.sock", java.util.UUID.randomUUID().toString(),
                        java.util.UUID.randomUUID().toString(), outbound, "/tmp/h.sock", "127.0.0.1");
                org.json.JSONObject probe = ProxyProfile.parse(links[primary]).outbound();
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
