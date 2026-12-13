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
 private java.util.UUID gatewayId, directId;
 private File health, recovery;
 private String recoveryLink;
 private long lastReceived, pendingSince;

 boolean isRunning() {
  Process current = process;
  return ready && current != null && current.isAlive();
 }

 void forward(LocalProxy proxy, Socket client, byte[] password, BooleanSupplier useVpn, Runnable onTraffic) throws IOException {
  client.setSoTimeout(5000);
  SocksRequest request = SocksRequest.authenticate(proxy, client, password);
  if (request == null) return;
  try (LocalSocket tunnel = openInternal(gateway, 0)) {
   if (!proxy.attachUpstream(client, tunnel)) return;
   boolean direct = useVpn.getAsBoolean();
   request.writeVlessHeader(tunnel.getOutputStream(), direct ? directId : gatewayId);
   request.reply(0);
   proxy.record(client, LocalProxy.Step.FORWARDED);
   client.setSoTimeout(0);
   InputStream incoming = new FilterInputStream(tunnel.getInputStream()) {
    private boolean headerRead;

    private void readHeader() throws IOException {
     if (headerRead) return;
     DataInputStream header = new DataInputStream(in);
     if (header.readUnsignedByte() != 0) throw new IOException("Неверная версия локального туннеля");
     int length = header.readUnsignedByte();
     if (length != 0) header.readFully(new byte[length]);
     headerRead = true;
    }

    @Override public int read(byte[] buffer, int offset, int length) throws IOException {
     readHeader();
     return super.read(buffer, offset, length);
    }
   };
   proxy.forward(client, incoming, tunnel.getOutputStream(), tunnel::shutdownOutput, tunnel,
           () -> { if (useVpn.getAsBoolean() == direct && sent()) onTraffic.run(); },
           () -> { if (useVpn.getAsBoolean() == direct && received()) onTraffic.run(); });
  }
 }

 private static final java.util.concurrent.atomic.AtomicInteger NEXT_INSTANCE = new java.util.concurrent.atomic.AtomicInteger();

 void start(Context context, JSONObject outbound, Profiles.Entry primary, BooleanSupplier cancelled, Runnable onExit) throws Exception {
  if (primary != null && primary.link.regionMatches(true, 0, "vless://", 0, 8) && Endpoints.dataCenter(2) != null) {
   try {
    launch(context, outbound, cancelled, onExit, false, primary.link);
    return;
   } catch (Exception failure) {
    if (failure instanceof InterruptedException || cancelled.getAsBoolean()) throw failure;
    recovery = null;
    recoveryLink = null;
   }
  }
  launch(context, outbound, cancelled, onExit, false, null);
 }

 boolean checkProfile(Context context, JSONObject outbound, BooleanSupplier cancelled) throws Exception {
  if (Endpoints.dataCenter(2) == null || cancelled.getAsBoolean()) return false;
  try (LocalSocket socket = launch(context, outbound, cancelled, null, true, null)) {
   return !cancelled.getAsBoolean() && probeTelegram(socket);
  } finally { stop(); }
 }

 private LocalSocket launch(Context context, JSONObject outbound, BooleanSupplier cancelled, Runnable onExit, boolean probeOnly, String primaryLink) throws Exception {
  File binary=new File(context.getApplicationInfo().nativeLibraryDir,"libxray_exec.so");
  if(!binary.isFile())throw new IOException("В APK отсутствует libxray_exec.so ("+android.os.Build.SUPPORTED_ABIS[0]+")");
  if(!binary.canExecute())throw new IOException("Android не разрешает запуск встроенного Xray");
  String scope = "x" + android.os.Process.myPid() + "-" + NEXT_INSTANCE.incrementAndGet();
  if (!probeOnly) {
   gateway = new File(context.getNoBackupFilesDir(), scope + "-s.sock");
   gatewayId = java.util.UUID.randomUUID();
   directId = java.util.UUID.randomUUID();
  }
  health = new File(context.getNoBackupFilesDir(), scope + "-h.sock");
  ProcessBuilder builder=new ProcessBuilder(binary.getAbsolutePath(),"run","-format","json","-config","stdin:");
  builder.directory(context.getNoBackupFilesDir());
  builder.redirectErrorStream(true);
  builder.redirectOutput(ProcessBuilder.Redirect.to(new File("/dev/null")));
  try {
   if (cancelled.getAsBoolean()) throw new InterruptedIOException();
   String location = Endpoints.dataCenter(2);
   JSONObject config = probeOnly ? VlessProfile.probeConfig(outbound, health.getAbsolutePath(), location)
           : VlessProfile.config(gateway.getAbsolutePath(), gatewayId.toString(), directId.toString(),
                   outbound, health.getAbsolutePath(), location);
   if (primaryLink != null) {
    recovery = new File(context.getNoBackupFilesDir(), scope + "-r.sock");
    VlessProfile.addRecovery(config, ProxyProfile.parse(primaryLink).outbound, recovery.getAbsolutePath(), location);
    recoveryLink = primaryLink;
   }
   byte[] settings = config.toString().getBytes(StandardCharsets.UTF_8);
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
   int startupDelay = 6;
   while (!cancelled.getAsBoolean()) {
    if (!child.isAlive()) throw new IOException("Xray завершился при запуске (код " + child.exitValue() + "). Проверьте совместимость ключа и ядра");
    if (probeOnly && health.exists()) {
     try { return openInternal(health, 3700); }
     catch (IOException notReady) { }
    }
    if (!probeOnly && listenerReady(gateway) && child.isAlive() && !cancelled.getAsBoolean()) {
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
     return null;
    }
    if (SystemClock.elapsedRealtime() >= deadline) break;
    Thread.sleep(startupDelay);
    startupDelay = Math.min(100, startupDelay + (startupDelay >> 1));
   }
   throw new IOException("Локальный SOCKS5 не запустился");
  } catch (Exception failure) {
   stop();
   throw failure;
  }
 }

 private static boolean listenerReady(File endpoint) {
  if (!endpoint.exists()) return false;
  try (LocalSocket ignored = openInternal(endpoint, 200)) {
   return true;
  } catch (IOException unavailable) { return false; }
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
  return probeEndpoint(health);
 }

 boolean canProbePrimary(String link) {
  return isRunning() && recoveryLink != null && recoveryLink.equals(link);
 }

 boolean probePrimary() {
  return probeEndpoint(recovery);
 }

 private boolean probeEndpoint(File endpoint) {
  if (endpoint == null) return false;
  try (LocalSocket socket = openInternal(endpoint, 3700)) {
   return probeTelegram(socket);
  } catch (IOException unavailable) { return false; }
 }

 private boolean probeTelegram(LocalSocket socket) throws IOException {
   TelegramProbe probe = new TelegramProbe();
   socket.getOutputStream().write(0xef);
   socket.getOutputStream().write(probe.request());
   DataInputStream in = new DataInputStream(socket.getInputStream());
   int size = in.readUnsignedByte();
   if (size < 10 || size >= 127) return false;
   byte[] response = new byte[40];
   in.readFully(response);
   return probe.accepts(response);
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
   for (File socket : new File[]{gateway, health, recovery}) {
    if (socket != null) socket.delete();
   }
  }
 }
}
