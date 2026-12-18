package app.volna;

import android.app.*;
import android.content.*;
import android.net.*;
import android.os.*;
import java.util.Set;
import java.util.concurrent.*;

public final class LinkService extends Service {
 public static final String STOP="app.volna.STOP", RESTART="app.volna.RESTART";
 static final String WIDGET = "app.volna.WIDGET";
 public static volatile LinkService live;
 private static final Set<Runnable> listeners=new CopyOnWriteArraySet<>();
 public static void addListener(Runnable listener){listeners.add(listener);}
 public static void removeListener(Runnable listener){listeners.remove(listener);}
 private static void signal(){for(Runnable listener:listeners)listener.run();}
 private volatile XrayEngine xray;
 private volatile TgWebEngine standard;

 private volatile LocalProxy local;
 static final String OPEN_TELEGRAM = "app.volna.OPEN_PROXY";
 private final Set<String> failedRoutes = new java.util.LinkedHashSet<>();
 private static final int RECOVERY_MINUTES = 5;
 private static final ThreadPoolExecutor probes = new ThreadPoolExecutor(1, 1, 10,
         TimeUnit.SECONDS, new LinkedBlockingQueue<>());
 static { probes.allowCoreThreadTimeOut(true); }
 private ScheduledFuture<?> recoveryTask, rotationTask;
 private volatile Object routeCheck;
 private volatile boolean telegramConfigured;
 private boolean recoveryRunning;
 private volatile boolean halted;
 private volatile long requestedRestart;
 private long appliedRestart;
 private int recoveryDelay = RECOVERY_MINUTES;
 private volatile long selectionGeneration;

 String telegramLink(String secret) {
  LocalProxy proxy = local;
  if (proxy == null || !isRunning()) throw new IllegalStateException("Сначала запустите подключение");
  return "tg://socks?server=127.0.0.1&port=" + proxy.port() + "&user=volna&pass=" + secret;
 }

 public boolean isRunning(){
  TgWebEngine engine = standard;
  XrayEngine socks = xray;
  LocalProxy proxy = local;
  if (destroyed || halted || proxy == null || !proxy.hasRoute()) return false;
  return engine != null && engine.isRunning() || socks != null && socks.isRunning();
 }
 public boolean isReady(){
  TgWebEngine engine = standard;
  return isRunning() && (engine == null || paused || engine.isRouteReady());
 }

 void changePort(int value, java.util.function.Consumer<Boolean> result) {
  serial.execute(() -> {
   LocalProxy previous = local;
   try {
    if (destroyed || halted) { resultOnMain(result, false); return; }
    if (previous != null && previous.port() == value) {
     resultOnMain(result, true);
     return;
    }
    LocalProxy next = bindLocal(value);
    local = next;
    if (previous != null) previous.close();
    telegramConfigured = false;
    Prefs.get(this).edit().remove("telegram_confirmed_port").apply();
    resetTraffic();
    attachRoute();
    refreshStage();
    watchTraffic();
    notifyState();
    resultOnMain(result, true);
   } catch (java.io.IOException busy) {
    resultOnMain(result, false);
   }
  });
 }

 static void rotatePassword(Context context, java.util.function.Consumer<Boolean> result) {
  Context app = context.getApplicationContext();
  serial.execute(() -> {
   boolean saved = Prefs.rotateSecret(app);
   LinkService service = live;
   if (saved && service != null && !service.destroyed) {
    if (service.local != null) service.local.setRoute(null);
    service.telegramConfigured = false;
    service.resetTraffic();
    service.attachRoute();
    service.watchTraffic();
    service.refreshStage();
    service.notifyState();
   }
   new Handler(Looper.getMainLooper()).post(() -> result.accept(saved));
  });
 }

 private void resetTraffic() {
  routeCheck = null;
  lastTraffic = awaitingReply = 0;
  checkedStall = false;
  if (standard != null) standard.resetTraffic();
  if (xray != null) xray.resetTraffic();
 }

 private void resultOnMain(java.util.function.Consumer<Boolean> result, boolean saved) {
  new Handler(Looper.getMainLooper()).post(() -> result.accept(saved));
 }

 private LocalProxy bindLocal(int port) throws java.io.IOException {
  LocalProxy proxy = new LocalProxy(port, () -> serial.execute(() -> {
   if (destroyed || halted || local == null || !local.failed()) return;
   LocalProxy failed = local;
   local = null;
   if (failed != null) failed.close();
   stopWithError("Локальный прокси остановился.");
  }));
  Prefs.get(this).edit().putInt("local_proxy_port", proxy.port()).apply();
  telegramConfigured = Prefs.get(this).getInt("telegram_confirmed_port", -1) == proxy.port();
  return proxy;
 }

 private void attachRoute() {
  LocalProxy proxy = local;
  if (proxy == null) return;
  TgWebEngine mt = standard;
  XrayEngine socks = xray;
  byte[] password = Prefs.socksPassword(this).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
  if (mt != null && mt.isRunning()) proxy.setRoute(client -> mt.handleClient(proxy, client, password));
  else if (socks != null && socks.isRunning()) {
   java.util.function.BooleanSupplier direct = () -> directNetwork != null;
   Runnable traffic = this::queueTrafficUpdate;
   proxy.setRoute(client -> socks.forward(proxy, client, password, direct, traffic));
  }
  else proxy.setRoute(null);
 }
 public volatile String error="";
 public volatile boolean paused,starting;
 volatile ConnectionStage stage = ConnectionStage.STARTING;
 private volatile Profiles.Entry activeProfile;
 private volatile boolean backupActive;
 private int failures;
 private volatile long networkGeneration;
 private static final long TRAFFIC_ACTIVE_MS = 40_000;
 private static final long STALL_MS = 9_000;
 private long lastTraffic, awaitingReply;
 private volatile boolean screenInteractive;
 private volatile boolean fallbackConfigured;
 private final Object trafficLock = new Object();
 private ScheduledFuture<?> trafficTask;
 private boolean checkedStall;
 private volatile ScheduledFuture<?> monitorTask;
 private ScheduledFuture<?> retryTask, engineRetryTask;

 private static final ScheduledThreadPoolExecutor serial = new ScheduledThreadPoolExecutor(1);
 static {
  serial.setRemoveOnCancelPolicy(true);
  serial.setKeepAliveTime(5, TimeUnit.SECONDS);
  serial.allowCoreThreadTimeOut(true);
 }

 Profiles.Entry activeProfile() { return activeProfile; }
 boolean isBackupActive() { return backupActive; }

 private long lastTrafficTime() {
  TgWebEngine mt = standard;
  return mt == null ? lastTraffic : mt.lastTraffic();
 }

 private boolean recentTraffic() {
  long last = lastTrafficTime();
  return last != 0 && SystemClock.elapsedRealtime() - last < TRAFFIC_ACTIVE_MS;
 }

 private void queueTrafficUpdate() {
  if (destroyed || halted) return;
  boolean visible = screenInteractive;
  ScheduledFuture<?> monitor = monitorTask;
  boolean active = stage == ConnectionStage.ACTIVE && monitor != null && !monitor.isDone();
  boolean needStatus = !telegramConfigured || stage == ConnectionStage.ERROR || visible && !active;
  if (!needStatus && (!fallbackConfigured || directNetwork != null)) return;
  long delay = needStatus && visible ? 120 : STALL_MS;
  synchronized (trafficLock) {
   if (destroyed || halted || trafficTask != null) return;
   trafficTask = serial.schedule(() -> {
    synchronized (trafficLock) { trafficTask = null; }
    watchTraffic();
   }, delay, TimeUnit.MILLISECONDS);
  }
 }

 private void cancelTrafficUpdate() {
  synchronized (trafficLock) {
   if (trafficTask != null) trafficTask.cancel(false);
   trafficTask = null;
  }
 }

 private void watchTraffic() {
  cancelTrafficUpdate();
  if (monitorTask != null) monitorTask.cancel(false);
  monitorTask = null;
  if (destroyed || halted || !isRunning()) return;
  long now = SystemClock.elapsedRealtime();
  long next = Long.MAX_VALUE;
  XrayEngine current = xray;
  if (current != null) {
   observeTraffic(current);
   if (awaitingReply != 0 && !checkedStall && canCheckRoute()
           && (retryTask == null || retryTask.isDone())) {
    long deadline = awaitingReply + STALL_MS;
    if (deadline <= now) {
     checkedStall = true;
     checkXray(current);
    } else next = deadline;
   }
  }
  if (screenInteractive || stage == ConnectionStage.ERROR) refreshStage();
  if (screenInteractive && stage == ConnectionStage.ACTIVE) next = Math.min(next, lastTrafficTime() + TRAFFIC_ACTIVE_MS);
  if (next != Long.MAX_VALUE)
   monitorTask = serial.schedule(this::watchTraffic, Math.max(1, next - now), TimeUnit.MILLISECONDS);
 }

 private boolean observeTraffic(XrayEngine engine) {
  RouteTraffic.Snapshot traffic = engine.traffic();
  if (awaitingReply != traffic.pendingSince) {
   awaitingReply = traffic.pendingSince;
   checkedStall = false;
  }
  if (traffic.receivedAt <= lastTraffic) return false;
  lastTraffic = traffic.receivedAt;
  rememberTelegram();
  routeHealthy();
  error = "";
  if (retryTask != null) retryTask.cancel(false);
  return true;
 }

 private boolean canCheckRoute() {
  return !destroyed && !halted && directNetwork == null && defaultNetwork != null && fallbackEnabled();
 }

 private void readFallbackPreference() {
  SharedPreferences prefs = Prefs.get(this);
  fallbackConfigured = prefs.getBoolean("rotate_profiles", false)
          || !prefs.getString(Profiles.BACKUP_ID, "").isEmpty();
 }

 private boolean fallbackEnabled() {
  return Profiles.backup(this) != null || Prefs.get(this).getBoolean("rotate_profiles", false);
 }

 private Profiles.Entry reserve() {
  if (destroyed || halted || directNetwork != null || defaultNetwork == null || activeProfile == null
          || !fallbackEnabled()) return null;
  Profiles.Entry primary = Profiles.selected(this);
  Profiles.Entry configured = Profiles.backup(this);
  if (canTry(configured, primary)) return configured;
  if (Prefs.get(this).getBoolean("rotate_profiles", false)) {
   for (Profiles.Entry candidate : Profiles.list(this)) {
    if (canTry(candidate, primary)) return candidate;
   }
  }
  return null;
 }

 private boolean canTry(Profiles.Entry candidate, Profiles.Entry primary) {
  return candidate != null && !candidate.id.equals(activeProfile.id)
          && (primary == null || !candidate.id.equals(primary.id)) && !failedRoutes.contains(candidate.id);
 }

 private void scheduleRecovery(long minutes) {
  if (recoveryTask != null) recoveryTask.cancel(false);
  if (destroyed || halted || !backupActive || directNetwork != null || defaultNetwork == null || recoveryRunning) return;
  if (Endpoints.dataCenter(2) == null) {
   Profiles.Entry selected = Profiles.selected(this);
   if (selected == null || !Profiles.STANDARD.equals(selected.id)) return;
  }
  recoveryTask = serial.schedule(this::probePrimary, minutes, TimeUnit.MINUTES);
 }

 private boolean skipPrimaryProbe(long network, long selection) {
  return destroyed || halted || !backupActive || directNetwork != null || defaultNetwork == null
          || network != networkGeneration || selection != selectionGeneration;
 }

 private void probePrimary() {
  Profiles.Entry primary = Profiles.selected(this);
  if (destroyed || halted || !backupActive || directNetwork != null || defaultNetwork == null || recoveryRunning
          || primary == null || activeProfile == null || primary.id.equals(activeProfile.id)) return;
  recoveryRunning = true;
  XrayEngine running = xray;
  long generation = networkGeneration;
  long selection = selectionGeneration;
  probes.execute(() -> {
   boolean healthy = false;
   try {
    if (skipPrimaryProbe(generation, selection)) healthy = false;
    else if (Profiles.STANDARD.equals(primary.id)) healthy = TgWebEngine.probeTelegram(routeOptions(), () -> skipPrimaryProbe(generation, selection));
    else if (running != null && running.canProbePrimary(primary.link)) healthy = running.probePrimary();
    else {
     org.json.JSONObject outbound = ProxyProfile.parse(primary.link).outbound();
     healthy = new XrayEngine().checkProfile(this, outbound, () -> skipPrimaryProbe(generation, selection));
    }
   } catch (Exception | LinkageError unavailable) { }
   boolean passed = healthy;
   serial.execute(() -> {
    recoveryRunning = false;
    if (destroyed || halted || !backupActive || directNetwork != null) return;
    Profiles.Entry selected = Profiles.selected(this);
    if (generation == networkGeneration && selection == selectionGeneration && selected != null
            && primary.id.equals(selected.id) && primary.link.equals(selected.link) && passed) {
     closeEngine();
     backupActive = false;
     failedRoutes.clear();
     recoveryDelay = RECOVERY_MINUTES;
     failures = 0;
     startEngine(selected);
    } else {
     if (generation == networkGeneration && selection == selectionGeneration) {
      recoveryDelay = Math.min(20, recoveryDelay + RECOVERY_MINUTES);
     }
     scheduleRecovery(recoveryDelay);
    }
   });
  });
 }

 private void scheduleCheck(Runnable task) {
  if (retryTask != null) retryTask.cancel(false);
  retryTask = serial.schedule(() -> { if (!destroyed) task.run(); }, 2, TimeUnit.SECONDS);
 }

 private void scheduleStandardCheck(TgWebEngine current) {
  if (retryTask != null) retryTask.cancel(false);
  retryTask = serial.schedule(() -> {
   if (standard == current && canCheckRoute()) current.retryProbe();
  }, current.nextProbeDelay(), TimeUnit.MILLISECONDS);
 }

 private void checkXray(XrayEngine engine) {
  if (Endpoints.dataCenter(2) == null || !canCheckRoute() || routeCheck != null || engine != xray
          || !engine.isRunning()) return;
  if (observeTraffic(engine)) refreshStage();
  if (recentTraffic() && awaitingReply == 0) return;
  Object ticket = new Object();
  routeCheck = ticket;
  long generation = networkGeneration;
  long observedAt = SystemClock.elapsedRealtime();
  long receivedBeforeProbe = lastTraffic;
  probes.execute(() -> {
   boolean healthy = !destroyed && !halted && engine == xray && generation == networkGeneration
           && routeCheck == ticket && directNetwork == null && engine.probeTelegram();
   serial.execute(() -> {
    if (!finishRouteCheck(ticket, engine)) return;
    if (generation != networkGeneration) {
     scheduleCheck(() -> checkXray(engine));
     return;
    }
    if (observeTraffic(engine) || lastTraffic > receivedBeforeProbe || healthy || (recentTraffic() && awaitingReply == 0)) {
     healthyXray(engine, observedAt);
     return;
    }
    error = "Telegram не ответил по выбранному маршруту.";
    refreshStage();
    if (++failures >= 2) useReserve();
    else scheduleCheck(() -> checkXray(engine));
   });
  });
 }

 private boolean finishRouteCheck(Object ticket, XrayEngine engine) {
  if (routeCheck != ticket) return false;
  routeCheck = null;
  return engine == xray && canCheckRoute();
 }

 private void healthyXray(XrayEngine engine, long observedAt) {
  engine.clearPending(observedAt);
  routeHealthy();
  checkedStall = false;
  error = "";
  refreshStage();
  watchTraffic();
 }

 private void rememberTelegram() {
  LocalProxy proxy = local;
  if (proxy == null || telegramConfigured) return;
  telegramConfigured = true;
  Prefs.get(this).edit().putInt("telegram_confirmed_port", proxy.port()).apply();
 }

 LocalProxy.Step lastProxyStep() {
  LocalProxy proxy = local;
  return proxy == null || !proxy.hasRoute() ? null : proxy.lastStep();
 }

 boolean needsTelegramSetup() { return !telegramConfigured; }

 private void routeHealthy() {
  if (rotationTask != null) {
   cancelRotation();
   failedRoutes.clear();
  }
  failures = 0;
 }

 private void cancelRotation() {
  if (rotationTask != null) rotationTask.cancel(false);
  rotationTask = null;
 }

 private void useReserve() {
  Profiles.Entry fallback = reserve();
  if (fallback == null) {
   if (canCheckRoute() && (rotationTask == null || rotationTask.isDone())) {
    rotationTask = serial.schedule(() -> {
     rotationTask = null;
     if (!canCheckRoute()) return;
     failedRoutes.clear();
     failures = 0;
     if (xray != null) checkXray(xray);
     else if (standard != null) standard.retryProbe();
    }, 2, TimeUnit.MINUTES);
   }
   return;
  }
  failedRoutes.add(activeProfile.id);
  recoveryDelay = RECOVERY_MINUTES;
  backupActive = true;
  closeEngine();
  startEngine(fallback);
 }

 private synchronized void refreshStage() {
  ConnectionStage next = starting ? ConnectionStage.STARTING : !error.isEmpty() ? ConnectionStage.ERROR
          : recentTraffic() ? ConnectionStage.ACTIVE : lastTrafficTime() != 0 && isReady() ? ConnectionStage.IDLE
          : isReady() ? (telegramConfigured ? ConnectionStage.ROUTING : ConnectionStage.WAITING)
          : isRunning() ? ConnectionStage.ROUTING : ConnectionStage.STARTING;
  if (next != stage) {
   stage = next;
   CrashReport.connection(next);
   notifyState();
  }
 }

 private final BroadcastReceiver screenChanges = new BroadcastReceiver() {
  @Override public void onReceive(Context context, Intent intent) {
   screenInteractive = Intent.ACTION_SCREEN_ON.equals(intent.getAction());
   if (!destroyed) serial.execute(LinkService.this::watchTraffic);
  }
 };
 private final Handler main=new Handler(Looper.getMainLooper());
 private volatile boolean destroyed;
 private String lastNotification="";
 private ConnectivityManager cm;
 private ConnectivityManager.NetworkCallback networkCallback;
 private android.content.SharedPreferences.OnSharedPreferenceChangeListener preferences;
 private volatile Network defaultNetwork;
 private volatile Network directNetwork;
 private volatile boolean defaultIsVpn;
 private void setNetwork(Network network, NetworkCapabilities caps) {
  CrashReport.network(caps);
  boolean changed = !java.util.Objects.equals(defaultNetwork, network);
  boolean vpn = caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
  if (!changed && defaultIsVpn == vpn) return;
  defaultNetwork = network;
  defaultIsVpn = vpn;
  updatePolicy(true);
 }

 private void updatePolicy(boolean networkChanged) {
  if (destroyed) return;
  Network direct = defaultIsVpn && Prefs.get(this).getBoolean("sleep_vpn", false) ? defaultNetwork : null;
  if (!networkChanged && java.util.Objects.equals(directNetwork, direct)) return;
  directNetwork = direct;
  long generation = ++networkGeneration;
  serial.execute(() -> {
   if (destroyed || halted || generation != networkGeneration) return;
   paused = direct != null;
   XrayEngine current = xray;
   TgWebEngine mt = standard;
   resetTraffic();
   if (mt != null) mt.networkChanged(paused || defaultNetwork == null);
   else Dns.clear();
   cancelRotation();
   failures = 0;
   failedRoutes.clear();
   recoveryDelay = RECOVERY_MINUTES;
   scheduleRecovery(recoveryDelay);
   if (retryTask != null) retryTask.cancel(false);
   if (current != null && canCheckRoute()) scheduleCheck(() -> checkXray(current));
   if (isRunning()) {
    error = "";
    refreshStage();
    watchTraffic();
    notifyState();
   }
  });
 }
 public void onCreate(){
  serial.allowCoreThreadTimeOut(false);
  super.onCreate();live=this;
  getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel("connection","Подключение",NotificationManager.IMPORTANCE_LOW));
  startForeground(1,notification("Запуск подключения"));lastNotification="Запуск подключения";
  cm=getSystemService(ConnectivityManager.class);
  Network initial = cm.getActiveNetwork();
  setNetwork(initial, initial == null ? null : cm.getNetworkCapabilities(initial));
  networkCallback=new ConnectivityManager.NetworkCallback(){
   private Network newest;
   public void onAvailable(Network network){ newest = network; }
   public void onCapabilitiesChanged(Network network, NetworkCapabilities caps){
    if (network.equals(newest)) setNetwork(network, caps);
   }
   public void onLost(Network network){
    if (network.equals(newest)) newest = null;
    if (network.equals(defaultNetwork)) setNetwork(null, null);
   }
  };
  cm.registerDefaultNetworkCallback(networkCallback, main);
  screenInteractive = getSystemService(PowerManager.class).isInteractive();
  IntentFilter screens = new IntentFilter(Intent.ACTION_SCREEN_ON);
  screens.addAction(Intent.ACTION_SCREEN_OFF);
  registerReceiver(screenChanges, screens);
  preferences=(prefs,key)->{
   if ("sleep_vpn".equals(key)) main.post(() -> updatePolicy(false));
   if ((Profiles.BACKUP_ID.equals(key) || "rotate_profiles".equals(key)) && !destroyed) try { serial.execute(() -> {
    readFallbackPreference();
    routeCheck = null;
    cancelRotation();
    failures = 0;
    failedRoutes.clear();
    recoveryDelay = RECOVERY_MINUTES;
    scheduleRecovery(recoveryDelay);
    if (retryTask != null) retryTask.cancel(false);
    XrayEngine route = xray;
    if (route != null) watchTraffic();
    if (reserve() == null || error.isEmpty() && recentTraffic()) return;
    if (route != null) scheduleCheck(() -> checkXray(route));
    else if (standard != null && !standard.isRouteReady()) scheduleCheck(standard::retryProbe);
   }); } catch (RejectedExecutionException stopped) { }
  };
  Prefs.get(this).registerOnSharedPreferenceChangeListener(preferences);
  readFallbackPreference();
  CrashReport.connection(stage);
  VolnaWidget.refresh(this);
  signal();
 }
 private boolean startupCancelled() {
  return destroyed || halted || appliedRestart != requestedRestart;
 }

 @Override public int onStartCommand(Intent intent, int flags, int id) {
  String action = intent == null ? null : intent.getAction();
  if (STOP.equals(action)) {
   halted = true;
   requestedRestart++;
   Prefs.get(this).edit().putBoolean("wanted", false).apply();
   stopSelf(id);
   return START_NOT_STICKY;
  }
  if (intent == null && (halted || !Prefs.get(this).getBoolean("wanted", false))) {
   stopSelf(id);
   return START_NOT_STICKY;
  }
  boolean restart = halted || RESTART.equals(action);
  long request = restart ? ++requestedRestart : requestedRestart;
  halted = false;
  Prefs.get(this).edit().putBoolean("wanted", true).apply();
  serial.execute(() -> {
   if (destroyed || halted || request != requestedRestart) return;
   if (restart) {
    appliedRestart = request;
    closeEngine();
   }
   if (restart || (!isRunning() && !starting)) {
    backupActive = false;
    failedRoutes.clear();
    recoveryDelay = RECOVERY_MINUTES;
    failures = 0;
    startEngine(Profiles.selected(this));
   }
  });
  return START_STICKY;
 }

 private void engineFailed(String message) {
  if (startupCancelled()) return;
  error = message;
  closeEngine();
  if (startupCancelled()) return;
  if (local != null && activeProfile != null && fallbackEnabled() && ++failures < 2) {
   refreshStage();
   Profiles.Entry current = activeProfile;
   engineRetryTask = serial.schedule(() -> startEngine(current), 2, TimeUnit.SECONDS);
  } else if (reserve() != null) {
   useReserve();
  } else if (local != null && activeProfile != null && fallbackEnabled()) {
   refreshStage();
   engineRetryTask = serial.schedule(() -> {
    Profiles.Entry primary = Profiles.selected(this);
    failedRoutes.clear();
    backupActive = false;
    failures = 0;
    startEngine(primary);
   }, 60, TimeUnit.SECONDS);
  } else {
   stopWithError(message);
  }
 }

 private void stopWithError(String message) {
  if (startupCancelled()) return;
  error = message;
  closeEngine();
  if (startupCancelled()) return;
  Prefs.get(this).edit().putString("last_error", error).putBoolean("wanted", false).apply();
  refreshStage();
  main.post(() -> {
   if (!destroyed && !isRunning() && !starting && !Prefs.get(this).getBoolean("wanted", false)) stopSelf();
  });
 }

 private static final class PortUnavailable extends Exception { }

 private void startEngine(Profiles.Entry profile){
  if (startupCancelled()) return;
  if (engineRetryTask != null) {
   engineRetryTask.cancel(false);
   engineRetryTask = null;
  }
  activeProfile = profile;
  starting = true;
  error = "";
  Prefs.get(this).edit().remove("last_error").apply();
  refreshStage();
  notifyState();
  PowerManager.WakeLock lock = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"volna:startup");
  String failureMessage = null;
  try {
   lock.acquire(15000);
   if (local == null) {
    try { local = bindLocal(Prefs.localPort(this)); }
    catch (java.io.IOException busy) {
     throw new PortUnavailable();
    }
   }
   if (startupCancelled()) return;
   if (profile == null) {
    failureMessage = "Сначала добавьте профиль.";
   } else if (Profiles.STANDARD.equals(profile.id)) {
    startStandard();
   } else {
    boolean direct = directNetwork != null;
    org.json.JSONObject outbound = ProxyProfile.parse(profile.link).outbound();
    if (startupCancelled()) return;
    XrayEngine current = new XrayEngine();
    xray = current;
    current.start(this, outbound, backupActive ? Profiles.selected(this) : null, this::startupCancelled, () -> {
     if (destroyed) return;
     serial.execute(() -> {
      if (!destroyed && xray == current) engineFailed("Ядро подключения остановилось");
     });
    });
    paused = direct;
    if (canCheckRoute()) scheduleCheck(() -> checkXray(current));
   }
   if (failureMessage == null && !startupCancelled()) attachRoute();
  } catch (PortUnavailable busy) {
   failureMessage = "Локальный порт занят. Выберите другой порт в настройках «Волны».";
  } catch (Exception | LinkageError failure) {
   failureMessage = "Не удалось запустить подключение. Проверьте выбранный профиль.";
  } finally {
   starting = false;
   if (lock.isHeld()) lock.release();
   if (!startupCancelled()) refreshStage();
  }
  if (startupCancelled()) return;
  if (failureMessage != null) engineFailed(failureMessage);
  else {
   notifyState();
   watchTraffic();
   scheduleRecovery(recoveryDelay);
  }
 }
 private RouteOptions routeOptions() {
  return new RouteOptions(Endpoints.standardBases(), () -> {
   Network vpn = directNetwork;
   return vpn == null ? null : vpn::bindSocket;
  }, TelegramDc::identify, SystemClock::elapsedRealtime, RawWebSocket::cloudflare80);
 }

 private void startStandard() throws Exception {
  if (destroyed) return;
  TgWebEngine current = new TgWebEngine();
  standard = current;
  current.setFirstTrafficListener(() -> serial.execute(() -> {
   if (!destroyed && !halted && standard == current && current.lastTraffic() != 0) {
    routeHealthy();
    error = "";
    if (retryTask != null) retryTask.cancel(false);
    rememberTelegram();
    refreshStage();
    watchTraffic();
   }
  }));
  current.setRouteStateListener((ready, message, routeGeneration) -> {
   long generation = networkGeneration;
   serial.execute(() -> {
    if (destroyed || halted || standard != current || generation != networkGeneration
            || routeGeneration != current.routeGeneration() || directNetwork != null) return;
    error = ready || recentTraffic() ? "" : message;
    if (ready || recentTraffic()) {
     routeHealthy();
     if (retryTask != null) retryTask.cancel(false);
    } else if (canCheckRoute() && (retryTask == null || retryTask.isDone())) {
     if (++failures >= 2) useReserve();
     else scheduleStandardCheck(current);
    }
    refreshStage();
   });
  });
  RouteOptions options = routeOptions();
  paused = directNetwork != null;
  if (defaultNetwork == null) current.networkChanged(true);
  current.start(options);
 }

 static void profilesChanged() {
  LinkService service = live;
  if (service == null || service.destroyed) return;
  try { serial.execute(service::reloadProfile); }
  catch (RejectedExecutionException stopped) { }
 }

 private void reloadProfile() {
  Profiles.Entry active = activeProfile;
  if (startupCancelled() || active == null || !Prefs.get(this).getBoolean("wanted", false)) return;
  Profiles.Entry next = backupActive ? Profiles.find(this, active.id) : Profiles.selected(this);
  if (next == null) {
   next = Profiles.selected(this);
   backupActive = false;
   failedRoutes.clear();
  }
  if (next == null) {
   activeProfile = null;
   stopWithError("Сначала добавьте профиль");
   return;
  }
  if (active.id.equals(next.id) && active.link.equals(next.link)) {
   activeProfile = next;
   Profiles.Entry selected = Profiles.selected(this);
   if (backupActive && selected != null && selected.id.equals(next.id)) {
    backupActive = false;
    selectionGeneration++;
    failedRoutes.clear();
    if (recoveryTask != null) recoveryTask.cancel(false);
   }
   notifyState();
   return;
  }
  closeEngine();
  failures = 0;
  startEngine(next);
 }

 private void closeEngine() {
  selectionGeneration++;
  routeCheck = null;
  cancelTrafficUpdate();
  if (recoveryTask != null) recoveryTask.cancel(false);
  cancelRotation();
  LocalProxy proxy = local;
  if (proxy != null) proxy.setRoute(null);
  if (monitorTask != null) monitorTask.cancel(false);
  if (retryTask != null) retryTask.cancel(false);
  if (engineRetryTask != null) engineRetryTask.cancel(false);
  lastTraffic = 0;
  awaitingReply = 0;
  checkedStall = false;
  TgWebEngine mtproto = standard;
  XrayEngine socks = xray;
  standard = null;
  xray = null;
  if (mtproto != null) mtproto.stop();
  if (socks != null) socks.stop();
 }
 private Notification notification(String text){
  PendingIntent content=PendingIntent.getActivity(this,0,new Intent(this,MainActivity.class),PendingIntent.FLAG_IMMUTABLE);
  PendingIntent stop=PendingIntent.getService(this,1,new Intent(this,LinkService.class).setAction(STOP),PendingIntent.FLAG_IMMUTABLE);
  Notification.Builder builder = new Notification.Builder(this, "connection").setSmallIcon(R.drawable.ic_stat)
          .setContentTitle("Волна").setContentText(text).setContentIntent(content).setOngoing(true)
          .setOnlyAlertOnce(true).setStyle(new Notification.BigTextStyle().bigText(text));
  if (isRunning()) {
   Intent open = new Intent().setClassName(this, getPackageName() + ".WidgetEntry").setAction(OPEN_TELEGRAM)
           .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
   PendingIntent telegram = PendingIntent.getActivity(this, 2, open, PendingIntent.FLAG_IMMUTABLE);
   builder.addAction(new Notification.Action.Builder(null, "Открыть Telegram", telegram).build());
  }
  return builder.addAction(new Notification.Action.Builder(null, "Остановить", stop).build()).build();
 }
 private synchronized void notifyState(){
  if(destroyed)return;
  String text=stage.label + (backupActive && activeProfile != null ? " · " + activeProfile.name : "");
  if (stage == ConnectionStage.WAITING) text += " · Нажмите «Открыть Telegram», чтобы применить прокси";
  if (stage == ConnectionStage.ERROR && !error.isEmpty()) text += " · " + error;
  String key = text + isRunning();
  if (!key.equals(lastNotification)) {
   getSystemService(NotificationManager.class).notify(1, notification(text));
   lastNotification = key;
  }
  VolnaWidget.refresh(this);
  signal();
 }
 public void onDestroy(){
  destroyed=true;
  serial.execute(() -> {
   closeEngine();
   LocalProxy proxy = local;
   local = null;
   if (proxy != null) proxy.close();
  });
  unregisterReceiver(screenChanges);main.removeCallbacksAndMessages(null);
  if(cm!=null){try{cm.unregisterNetworkCallback(networkCallback);}catch(Exception ignored){}}
  if(preferences!=null)Prefs.get(this).unregisterOnSharedPreferenceChangeListener(preferences);
  if(live==this) {
   live=null;
   serial.allowCoreThreadTimeOut(true);
  }
  stopForeground(STOP_FOREGROUND_REMOVE);VolnaWidget.refresh(this);signal();super.onDestroy();
 }
 public IBinder onBind(Intent intent){return null;}
}
