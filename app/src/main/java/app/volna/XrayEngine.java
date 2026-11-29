package app.volna;

import android.content.Context;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.SystemClock;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.SecureRandom;
import java.util.Arrays;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

final class XrayEngine {
 private volatile Process process;
 private volatile int port;
 static final String METRICS_HOST = "volna-stats.invalid";
 private File binary, control, metrics, health;
 private boolean direct;


 int getPort() {
  int activePort = port;
  Process current = process;
  return activePort > 0 && current != null && current.isAlive() ? activePort : 0;
 }
 boolean isRunning() { return getPort() > 0; }
 void start(Context context, JSONObject outbound, String password, boolean useVpn,
            BooleanSupplier cancelled, Runnable onExit) throws Exception {
  binary=new File(context.getApplicationInfo().nativeLibraryDir,"libxray_exec.so");
  if(!binary.isFile())throw new IOException("В APK отсутствует libxray_exec.so ("+android.os.Build.SUPPORTED_ABIS[0]+")");
  if(!binary.canExecute())throw new IOException("Android не разрешает запуск встроенного Xray");
  int candidate=Prefs.get(context).getInt("socks_port",10808);
  try(ServerSocket s=new ServerSocket()){s.bind(new InetSocketAddress("127.0.0.1",candidate));}catch(IOException busy){try(ServerSocket s=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))){candidate=s.getLocalPort();}}
  File stale = new File(context.getNoBackupFilesDir(),"xray-runtime.json");
  if (stale.exists() && !stale.delete()) throw new IOException("Не удалось очистить старые настройки");
  control = new File(context.getNoBackupFilesDir(),"routing.sock");
  metrics = new File(context.getNoBackupFilesDir(), "metrics.sock");
  health = new File(context.getNoBackupFilesDir(), "health.sock");
  java.nio.file.Files.deleteIfExists(control.toPath());
  java.nio.file.Files.deleteIfExists(metrics.toPath());
  java.nio.file.Files.deleteIfExists(health.toPath());
  direct = useVpn;
  ProcessBuilder builder=new ProcessBuilder(binary.getAbsolutePath(),"run","-format","json","-config","stdin:");
  builder.directory(context.getNoBackupFilesDir());
  builder.redirectErrorStream(true);
  builder.redirectOutput(ProcessBuilder.Redirect.to(new File("/dev/null")));
  try {
   if (cancelled.getAsBoolean()) throw new InterruptedIOException();
   byte[] settings = VlessProfile.config(candidate,password,outbound,control.getAbsolutePath(),metrics.getAbsolutePath(),health.getAbsolutePath(),useVpn).toString().getBytes(StandardCharsets.UTF_8);
   Process child;
   try {
    child = builder.start();
    process = child;
    try (OutputStream pipe = child.getOutputStream()) {
     pipe.write(settings);
    }
   } finally {
    Arrays.fill(settings, (byte) 0);
   }
   long deadline = SystemClock.elapsedRealtime() + 6000;
   while (!cancelled.getAsBoolean()) {
    if (!child.isAlive()) throw new IOException("Xray завершился при запуске (код " + child.exitValue() + "). Проверьте совместимость ключа и ядра");
    if (listenersReady(candidate) && child.isAlive() && !cancelled.getAsBoolean()) {
     Thread watcher = new Thread(() -> {
      try {
       child.waitFor();
       if (process == child) onExit.run();
      } catch (InterruptedException interrupted) {
       Thread.currentThread().interrupt();
      }
     }, "volna-xray-exit");
     watcher.setDaemon(true);
     watcher.start();
     Prefs.get(context).edit().putInt("socks_port", candidate).apply();
     port = candidate;
     return;
    }
    if (SystemClock.elapsedRealtime() >= deadline) break;
    Thread.sleep(100);
   }
   throw new IOException("Локальный SOCKS5 не запустился");
  } catch (Exception failure) {
   stop();
   throw failure;
  }
 }

 private boolean listenersReady(int candidate) {
  if (!control.exists()) return false;
  try (LocalSocket routing = openInternal(control, 200); Socket socks = new Socket()) {
   socks.connect(new InetSocketAddress("127.0.0.1", candidate), 150);
   socks.setSoTimeout(200);
   socks.getOutputStream().write(new byte[]{5, 1, 2});
   InputStream reply = socks.getInputStream();
   return reply.read() == 5 && reply.read() == 2;
  } catch (IOException unavailable) {
   return false;
  }
 }
 void setDirect(boolean enable) throws Exception {
  if (direct == enable) return;
  Process command = new ProcessBuilder(binary.getAbsolutePath(), "api", "bo",
          "--server=unix://" + control.getAbsolutePath(), "--timeout=2", "-b", "active",
          enable ? "vpn" : "profile")
          .redirectErrorStream(true).redirectOutput(new File("/dev/null")).start();
  try {
   if (!command.waitFor(3, TimeUnit.SECONDS) || command.exitValue() != 0)
    throw new IOException("Не удалось переключить маршрут");
   direct = enable;
  } finally {
   if (command.isAlive()) command.destroyForcibly();
  }
 }
 static final class Traffic {
  final long sent, received;
  Traffic(long sent, long received) { this.sent = sent; this.received = received; }
 }

 Traffic traffic() throws Exception {
  try (LocalSocket socket = openInternal(metrics, 650)) {
   socket.getOutputStream().write(("GET /debug/vars HTTP/1.0\r\nHost: " + METRICS_HOST + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
   ByteArrayOutputStream response = new ByteArrayOutputStream();
   byte[] buffer = new byte[4096];
   for (int size; (size = socket.getInputStream().read(buffer)) != -1;) {
    if (response.size() + size > 65_536) throw new IOException();
    response.write(buffer, 0, size);
    String http = response.toString("UTF-8");
    int body = http.indexOf("\r\n\r\n");
    if (body < 0) continue;
    if (!http.startsWith("HTTP/1.0 200 ")) throw new IOException();
    String payload = http.substring(body + 4).trim();
    if (!payload.endsWith("}")) continue;
    JSONObject root;
    try { root = new JSONObject(payload); }
    catch (org.json.JSONException incomplete) { continue; }
    JSONObject counters = root.getJSONObject("stats").getJSONObject("outbound");
    return new Traffic(count(counters, "profile", "uplink") + count(counters, "vpn", "uplink"),
            count(counters, "profile", "downlink") + count(counters, "vpn", "downlink"));
   }
   throw new IOException();
  }
 }

 private static long count(JSONObject counters, String tag, String direction) {
  JSONObject outbound = counters.optJSONObject(tag);
  return outbound == null ? 0 : outbound.optLong(direction, 0);
 }

 boolean probeTelegram() {
  try (LocalSocket socket = openInternal(health, 3700)) {
   byte[] nonce = new byte[16];
   new SecureRandom().nextBytes(nonce);
   ByteBuffer request = ByteBuffer.allocate(42).order(ByteOrder.LITTLE_ENDIAN);
   request.put((byte)0xef).put((byte)10).putLong(0).putLong((System.currentTimeMillis() / 1000) << 32)
           .putInt(20).putInt(0xbe7e8ef1).put(nonce);
   socket.getOutputStream().write(request.array());
   DataInputStream in = new DataInputStream(socket.getInputStream());
   int size = in.readUnsignedByte();
   if (size < 10 || size >= 127) return false;
   byte[] response = new byte[40];
   in.readFully(response);
   ByteBuffer message = ByteBuffer.wrap(response).order(ByteOrder.LITTLE_ENDIAN);
   return message.getLong(0) == 0L && message.getInt(20) == 0x05162463
           && Arrays.equals(nonce, Arrays.copyOfRange(response, 24, 40));
  } catch (IOException unavailable) { return false; }
 }

 private static LocalSocket openInternal(File endpoint, int timeout) throws IOException {
  LocalSocket socket = new LocalSocket();
  try {
   socket.connect(new LocalSocketAddress(endpoint.getAbsolutePath(), LocalSocketAddress.Namespace.FILESYSTEM));
   socket.setSoTimeout(timeout);
   return socket;
  } catch (IOException failure) {
   socket.close();
   throw failure;
  }
 }

 void stop() {
  port = 0;
  Process child = process;
  process = null;
  if (child == null) return;
  child.destroy();
  try {
   if (!child.waitFor(300, TimeUnit.MILLISECONDS)) {
    child.destroyForcibly();
    child.waitFor();
   }
  } catch (InterruptedException interrupted) {
   child.destroyForcibly();
   Thread.currentThread().interrupt();
  }
 }
}
