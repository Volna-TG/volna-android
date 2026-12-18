package app.volna;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.SizeF;
import android.util.SparseArray;
import android.view.View;
import android.widget.RemoteViews;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

public final class VolnaWidget extends AppWidgetProvider {
 static final String OPEN_CONNECTION = "app.volna.WIDGET_CONNECTION";
 static final String OPEN_TELEGRAM = "app.volna.WIDGET_TELEGRAM";

 private static final Handler MAIN = new Handler(Looper.getMainLooper());
 private static final AtomicBoolean queued = new AtomicBoolean();
 private static final SparseArray<String> rendered = new SparseArray<>();
 private static volatile boolean noWidgets;

 static void refresh(Context context) {
  if (noWidgets || !queued.compareAndSet(false, true)) return;
  Context app = context.getApplicationContext();
  MAIN.post(() -> {
   queued.set(false);
   if (noWidgets) return;
   AppWidgetManager manager = AppWidgetManager.getInstance(app);
   if (manager == null) return;
   int[] ids = manager.getAppWidgetIds(new ComponentName(app, VolnaWidget.class));
   if (ids.length == 0) {
    noWidgets = true;
    rendered.clear();
    return;
   }
   for (int id : ids) {
    render(app, manager, id, manager.getAppWidgetOptions(id), false);
   }
  });
 }

 @Override public void onEnabled(Context context) { noWidgets = false; }

 @Override public void onDisabled(Context context) {
  noWidgets = true;
  rendered.clear();
 }

 @Override public void onUpdate(Context context, AppWidgetManager manager, int[] ids) {
  if (ids.length != 0) noWidgets = false;
  for (int id : ids) render(context, manager, id, manager.getAppWidgetOptions(id), true);
 }

 @Override public void onAppWidgetOptionsChanged(Context context, AppWidgetManager manager, int id, Bundle options) {
  noWidgets = false;
  render(context, manager, id, options, true);
 }

 @Override public void onDeleted(Context context, int[] ids) {
  for (int id : ids) rendered.remove(id);
 }

 private static void render(Context context, AppWidgetManager manager, int id, Bundle dimensions, boolean force) {
  Configuration configuration = context.getResources().getConfiguration();
  float extraScale = Math.max(0f, configuration.fontScale - 1f);

  int wideWidth = 216 + Math.round(44 * extraScale);
  int wideHeight = 90 + Math.round(17 * extraScale);
  int wideTitleHeight = 108 + Math.round(36 * extraScale);
  int titleHeight = 96 + Math.round(42 * extraScale);

  int portraitWidth = dimensions.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH);
  int landscapeWidth = dimensions.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, portraitWidth);
  int landscapeHeight = dimensions.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT);
  int portraitHeight = dimensions.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, landscapeHeight);
  boolean responsive = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S;
  boolean widePortrait = portraitWidth >= wideWidth && portraitHeight >= wideHeight;
  boolean wideLandscape = landscapeWidth >= wideWidth && landscapeHeight >= wideHeight;
  boolean titlePortrait = portraitHeight == 0 || portraitHeight >= (widePortrait ? wideTitleHeight : titleHeight);
  boolean titleLandscape = landscapeHeight == 0 || landscapeHeight >= (wideLandscape ? wideTitleHeight : titleHeight);

  LinkService service = LinkService.live;
  boolean canStop = service != null;
  ConnectionStage stage = service != null ? service.stage : ConnectionStage.current(context);
  String profileLabel = "";
  if (responsive || widePortrait || wideLandscape) {
   Profiles.Entry profile = service == null ? Profiles.selected(context) : service.activeProfile();
   if (profile != null) {
    profileLabel = canStop && service.isBackupActive() ? "Резерв · " + profile.name : profile.name;
   }
  }
  boolean winter = WinterSnowKt.winterEnabled(context);
  String state = stage + ":" + canStop + ":" + winter + ":" + configuration.uiMode + ":" + configuration.fontScale
          + ":" + widePortrait + ":" + wideLandscape + ":" + titlePortrait + ":" + titleLandscape + ":" + profileLabel;
  if (!force && state.equals(rendered.get(id))) return;

  final int wave;
  switch (stage) {
   case STARTING: case ROUTING: wave = R.drawable.widget_wave_start; break;
   case WAITING: case ACTIVE: case IDLE: wave = R.drawable.widget_wave_ready; break;
   case ERROR: wave = R.drawable.widget_wave_error; break;
   default: wave = R.drawable.widget_wave_off;
  }
  String status = stage == ConnectionStage.ERROR ? stage.label : stage.widgetLabel;
  String action = canStop ? "Отключить" : stage == ConnectionStage.ERROR ? "Подробнее" : "";
  String spokenAction = stage == ConnectionStage.ERROR && !canStop ? "Открыть приложение"
          : canStop ? action : "Подключить";
  int flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
  Intent openApp = new Intent().setClassName(context, context.getPackageName() + ".WidgetEntry")
          .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
  PendingIntent toggle;
  if (stage == ConnectionStage.ERROR && !canStop) {
   toggle = PendingIntent.getActivity(context, id, new Intent(openApp).setAction(OPEN_CONNECTION), flags);
  } else {
   Intent serviceIntent = new Intent(context, LinkService.class).setAction(canStop ? LinkService.STOP : LinkService.WIDGET);
   toggle = canStop ? PendingIntent.getService(context, id, serviceIntent, flags)
           : PendingIntent.getForegroundService(context, id, serviceIntent, flags);
  }

  String toggleDescription = "Волна. " + stage.label + ". " + spokenAction;
  PendingIntent openTelegram = responsive || widePortrait || wideLandscape
          ? PendingIntent.getActivity(context, id, new Intent(openApp).setAction(OPEN_TELEGRAM), flags) : null;
  String profileText = profileLabel.isEmpty() ? "Профиль не выбран" : profileLabel;
  String profileDescription = profileLabel.isEmpty() ? profileText : "Профиль. " + profileText;
  Layout layout = (wide, title) -> {
   RemoteViews item = connectionViews(context, wide ? R.layout.widget_wide : R.layout.widget_square,
           wave, status, action, toggleDescription, toggle);
   item.setViewVisibility(R.id.widget_title, title ? View.VISIBLE : View.GONE);
   if (title) item.setTextViewCompoundDrawablesRelative(R.id.widget_title, 0, 0,
           winter ? R.drawable.widget_snowflake : 0, 0);
   if (wide) {
    item.setTextViewText(R.id.widget_profile, profileText);
    item.setContentDescription(R.id.widget_profile, profileDescription);
    item.setOnClickPendingIntent(R.id.widget_telegram, openTelegram);
   }
   return item;
  };

  RemoteViews views;
  if (responsive) {
   Map<SizeF, RemoteViews> layouts = new LinkedHashMap<>();
   layouts.put(new SizeF(1, 1), layout.create(false, false));
   layouts.put(new SizeF(1, titleHeight), layout.create(false, true));
   layouts.put(new SizeF(wideWidth, wideHeight), layout.create(true, false));
   layouts.put(new SizeF(wideWidth, wideTitleHeight), layout.create(true, true));
   views = new RemoteViews(layouts);
  } else {
   RemoteViews portrait = layout.create(widePortrait, titlePortrait);
   views = titlePortrait == titleLandscape && widePortrait == wideLandscape ? portrait
           : new RemoteViews(layout.create(wideLandscape, titleLandscape), portrait);
  }

  manager.updateAppWidget(id, views);
  rendered.put(id, state);
 }

 private interface Layout {
  RemoteViews create(boolean wide, boolean title);
 }

 private static RemoteViews connectionViews(Context context, int layout, int wave, String status, String action,
                                            String description, PendingIntent toggle) {
  RemoteViews views = new RemoteViews(context.getPackageName(), layout);
  views.setImageViewResource(R.id.widget_wave, wave);
  views.setTextViewText(R.id.widget_status, status);
  views.setTextViewText(R.id.widget_action, action);
  views.setViewVisibility(R.id.widget_action, action.isEmpty() ? View.GONE : View.VISIBLE);
  views.setContentDescription(R.id.widget_toggle, description);
  views.setOnClickPendingIntent(R.id.widget_toggle, toggle);
  return views;
 }
}
