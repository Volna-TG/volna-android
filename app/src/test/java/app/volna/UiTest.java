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
@Config(sdk = 34, qualifiers = "ru-w390dp-h800dp-port-mdpi")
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
        assertTrue(home.findViewById(1001).getGlobalVisibleRect(new android.graphics.Rect()));
        assertTrue(home.findViewById(3000).getGlobalVisibleRect(new android.graphics.Rect()));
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
        View telegram = home.findViewById(1002);
        assertTrue(telegram.getHeight() >= telegram.getPaddingTop() + telegram.getPaddingBottom() +
            ((ViewGroup) telegram).getChildAt(1).getHeight());
        assertTrue(home.findViewById(3001).getGlobalVisibleRect(new android.graphics.Rect()));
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
}
