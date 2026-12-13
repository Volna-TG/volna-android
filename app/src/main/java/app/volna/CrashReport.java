package app.volna;

import android.app.ActivityManager;
import android.app.Application;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.util.AtomicFile;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public final class CrashReport extends Application {
 private static final String NATIVE_SEEN = "native_crash_seen";
 private static volatile String version = "—";
 private static volatile String network = "—";
 private static volatile String stage = "—";

 @Override public void onCreate() {
  super.onCreate();
  Endpoints.initialize(this);
  try { version = Updates.version(this); } catch (Exception unavailable) { }
  Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
  if (previous != null) Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
   try { write(this, report("Сбой Android-приложения", System.currentTimeMillis(), error)); }
   catch (Exception unavailable) { }
   finally { previous.uncaughtException(thread, error); }
  });
  if (Build.VERSION.SDK_INT >= 30) new Thread(this::collectNative, "volna-crash-check").start();
 }

 static void connection(Context context, ConnectionStage current) {
  stage = current.label;
  try {
   ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
   Network active = manager.getActiveNetwork();
   NetworkCapabilities caps = active == null ? null : manager.getNetworkCapabilities(active);
   network = caps == null ? "Сеть недоступна" : caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ? "VPN"
           : caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? "Wi-Fi"
           : caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? "Мобильная сеть" : "Другая сеть";
  } catch (Exception unavailable) { network = "—"; }
 }

 private void collectNative() {
  if (Build.VERSION.SDK_INT < 30) return;
  try {
   ActivityManager manager = getSystemService(ActivityManager.class);
   long seen = Prefs.get(this).getLong(NATIVE_SEEN, 0);
   for (ApplicationExitInfo exit : manager.getHistoricalProcessExitReasons(null, 0, 8)) {
    if (exit.getReason() != ApplicationExitInfo.REASON_CRASH_NATIVE || !getPackageName().equals(exit.getProcessName())) continue;
    long time = exit.getTimestamp();
    if (time <= seen || time < System.currentTimeMillis() - 604_800_000L) return;
    writeNativeIfNewer(this, time);
    Prefs.get(this).edit().putLong(NATIVE_SEEN, time).apply();
    return;
   }
  } catch (Exception unavailable) { }
 }

 private static synchronized void writeNativeIfNewer(Context context, long time) throws Exception {
  if (file(context).getBaseFile().lastModified() < time)
   write(context, report("Сбой нативной части", time, null));
 }

 private static String report(String type, long time, Throwable error) {
  StringBuilder result = new StringBuilder("Волна · отчёт о сбое\n")
          .append(type).append('\n').append(error == null ? "Версия при чтении отчёта: " : "Версия приложения: ").append(version)
          .append("\nAndroid API: ").append(Build.VERSION.SDK_INT)
          .append("\nВремя: ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm Z", Locale.ROOT).format(new Date(time)));
  if (error == null) return result.toString();
  result.append("\nЭтап: ").append(stage).append("\nСеть: ").append(network);
  int count = 0;
  for (StackTraceElement frame : error.getStackTrace()) {
   String typeName = frame.getClassName(), method = frame.getMethodName();
   if (!typeName.matches("app\\.volna\\.[A-Za-z0-9_.$]{1,120}") || !method.matches("[A-Za-z0-9_.$<>-]{1,100}")) continue;
   result.append('\n').append(typeName).append('.').append(method);
   if (frame.getLineNumber() > 0) result.append(':').append(frame.getLineNumber());
   if (++count == 8) break;
  }
  return result.toString();
 }

 private static AtomicFile file(Context context) {
  return new AtomicFile(new File(context.getNoBackupFilesDir(), "last-crash.txt"));
 }

 private static synchronized void write(Context context, String report) throws Exception {
  AtomicFile file = file(context);
  FileOutputStream stream = file.startWrite();
  try {
   stream.write(report.getBytes(StandardCharsets.UTF_8));
   file.finishWrite(stream);
  } catch (Exception failure) {
   file.failWrite(stream);
   throw failure;
  }
 }

 static synchronized String read(Context context) {
  try { return new String(file(context).readFully(), StandardCharsets.UTF_8); }
  catch (Exception unavailable) { return null; }
 }

 static synchronized void remove(Context context) { file(context).delete(); }
}
