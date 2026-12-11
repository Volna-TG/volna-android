package app.volna;

import android.content.Context;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.SystemClock;
import java.util.Arrays;
import org.json.JSONObject;
import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

final class XrayEngine {
 private volatile Process process;
 private volatile boolean ready;
 private File gateway;
 private final java.util.UUID gatewayId = java.util.UUID.randomUUID();
 private File binary, control, health;
 private long lastReceived, pendingSince;
 private boolean direct;


 boolean isRunning() {
  Process current = process;
  return ready && current != null && current.isAlive();
 }

 void forward(Socket client, byte[] password, Runnable onAuthenticated, Runnable onTraffic) throws IOException {
  client.setSoTimeout(5000);
  SocksRequest request = SocksRequest.authenticate(client, password);
  if (request == null) return;
  onAuthenticated.run();
  try (LocalSocket tunnel = openInternal(gateway, 0)) {
   request.writeVlessHeader(tunnel.getOutputStream(), gatewayId);
   request.reply(0);
   client.setSoTimeout(0);
   InputStream incoming = new FilterInputStream(tunnel.getInputStream()) {
    private boolean headerRead;

    private void readHeader() throws IOException {
     if (headerRead) return;
     DataInputStream header = new DataInputStream(in);
     if (header.readUnsignedByte() != 0) throw new IOException("Неверная версия локального туннеля");
     int length = header.readUnsignedByte();
     header.readFully(new byte[length]);
     headerRead = true;
    }

    @Override public int read(byte[] buffer, int offset, int length) throws IOException {
     readHeader();
     return super.read(buffer, offset, length);
    }
   };
   LocalProxy.forward(client, incoming, tunnel.getOutputStream(), tunnel::shutdownOutput, tunnel,
           () -> { if (sent()) onTraffic.run(); }, () -> { if (received()) onTraffic.run(); });
  }
 }

 private static final java.util.concurrent.atomic.AtomicInteger NEXT_INSTANCE = new java.util.concurrent.atomic.AtomicInteger();

 void start(Context context, JSONObject outbound, boolean useVpn,
            BooleanSupplier cancelled, Runnable onExit) throws Exception {
  binary=new File(context.getApplicationInfo().nativeLibraryDir,"libxray_exec.so");
  if(!binary.isFile())throw new IOException("В APK отсутствует libxray_exec.so ("+android.os.Build.SUPPORTED_ABIS[0]+")");
  if(!binary.canExecute())throw new IOException("Android не разрешает запуск встроенного Xray");
  String scope = "x" + android.os.Process.myPid() + "-" + NEXT_INSTANCE.incrementAndGet();
  gateway = new File(context.getNoBackupFilesDir(), scope + "-s.sock");
  control = new File(context.getNoBackupFilesDir(), scope + "-r.sock");
  health = new File(context.getNoBackupFilesDir(), scope + "-h.sock");
  direct = useVpn;
  ProcessBuilder builder=new ProcessBuilder(binary.getAbsolutePath(),"run","-format","json","-config","stdin:");
  builder.directory(context.getNoBackupFilesDir());
  builder.redirectErrorStream(true);
  builder.redirectOutput(ProcessBuilder.Redirect.to(new File("/dev/null")));
  try {
   if (cancelled.getAsBoolean()) throw new InterruptedIOException();
   byte[] settings = VlessProfile.config(gateway.getAbsolutePath(),gatewayId.toString(),outbound,control.getAbsolutePath(),health.getAbsolutePath(),useVpn).toString().getBytes(StandardCharsets.UTF_8);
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
   int startupDelay = 8;
   while (!cancelled.getAsBoolean()) {
    if (!child.isAlive()) throw new IOException("Xray завершился при запуске (код " + child.exitValue() + "). Проверьте совместимость ключа и ядра");
    if (listenersReady() && child.isAlive() && !cancelled.getAsBoolean()) {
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
     ready = true;
     return;
    }
    if (SystemClock.elapsedRealtime() >= deadline) break;
    Thread.sleep(startupDelay);
    startupDelay = Math.min(100, startupDelay * 2);
   }
   throw new IOException("Локальный SOCKS5 не запустился");
  } catch (Exception failure) {
   stop();
   throw failure;
  }
 }

 private boolean listenersReady() {
  if (!control.exists() || !gateway.exists()) return false;
  try (LocalSocket routing = openInternal(control, 200); LocalSocket tunnel = openInternal(gateway, 200)) {
   return true;
  } catch (IOException unavailable) { return false; }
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
 private synchronized boolean sent() {
  if (pendingSince != 0) return false;
  pendingSince = SystemClock.elapsedRealtime();
  return true;
 }

 private synchronized boolean received() {
  long now = SystemClock.elapsedRealtime();
  boolean report = pendingSince != 0 || lastReceived == 0 || now - lastReceived >= 40_000;
  pendingSince = 0;
  lastReceived = now;
  return report;
 }

 static final class Traffic {
  final long receivedAt, pendingSince;
  Traffic(long receivedAt, long pendingSince) {
   this.receivedAt = receivedAt;
   this.pendingSince = pendingSince;
  }
 }

 synchronized Traffic traffic() {
  return new Traffic(lastReceived, pendingSince);
 }

 synchronized void clearPending(long observed) {
  if (pendingSince == observed) pendingSince = 0;
 }

 synchronized void resetTraffic() {
  lastReceived = pendingSince = 0;
 }

 boolean probeTelegram() {
  try (LocalSocket socket = openInternal(health, 3700)) {
   TelegramProbe probe = new TelegramProbe();
   socket.getOutputStream().write(0xef);
   socket.getOutputStream().write(probe.request());
   DataInputStream in = new DataInputStream(socket.getInputStream());
   int size = in.readUnsignedByte();
   if (size < 10 || size >= 127) return false;
   byte[] response = new byte[40];
   in.readFully(response);
   return probe.accepts(response);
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
  ready = false;
  Process child = process;
  process = null;
  try {
   if (child == null) return;
   child.destroy();
   if (!child.waitFor(300, TimeUnit.MILLISECONDS)) {
    child.destroyForcibly();
    child.waitFor(700, TimeUnit.MILLISECONDS);
   }
  } catch (InterruptedException interrupted) {
   child.destroyForcibly();
   Thread.currentThread().interrupt();
  } finally {
   for (File socket : new File[]{gateway, control, health}) {
    if (socket != null) socket.delete();
   }
  }
 }
}
