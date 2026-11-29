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

 String telegramLink(String secret) {
  TgWebEngine engine = standard;
  if (engine != null && engine.isRunning()) {
   int port = engine.getPort();
   if (port > 0) return "tg://proxy?server=127.0.0.1&port=" + port + "&secret=dd" + secret;
  }
  int port = socksPort();
  if (port > 0) return "tg://socks?server=127.0.0.1&port=" + port + "&user=volna&pass=" + secret;
  throw new IllegalStateException("Сначала запустите подключение");
 }

 public boolean isStandard() { return standard != null; }
 public int socksPort(){XrayEngine x=xray;return x!=null?x.getPort():0;}
 public boolean isRunning(){
  TgWebEngine engine = standard;
  return engine != null && engine.isRunning() || socksPort() > 0;
 }
 public boolean isReady(){
  TgWebEngine engine = standard;
  return engine != null ? engine.isRunning() && (paused || engine.isRouteReady()) : socksPort() > 0;
 }
 public volatile String error="";
 public volatile boolean paused,starting;
 volatile ConnectionStage stage = ConnectionStage.STARTING;
 private volatile Profiles.Entry activeProfile;
 private volatile boolean backupActive;
 private boolean backupUsed;
 private int failures;
 private volatile long networkGeneration;
 private long downlink, uplink, lastTraffic, awaitingReply;
 private boolean checkedStall;
 private ScheduledFuture<?> monitorTask, retryTask, engineRetryTask;
 // A new service instance must wait for the old one to release its local listeners.
 private static final ScheduledThreadPoolExecutor serial = new ScheduledThreadPoolExecutor(1);
 static { serial.setRemoveOnCancelPolicy(true); }

 Profiles.Entry activeProfile() { return activeProfile; }
 boolean isBackupActive() { return backupActive; }

 private long lastTrafficTime() {
  TgWebEngine mt = standard;
  return mt == null ? lastTraffic : mt.lastTraffic();
 }

 private boolean recentTraffic() {
  long last = lastTrafficTime();
  return last != 0 && SystemClock.elapsedRealtime() - last < 40_000;
 }

 private void watchTraffic() {
  if (monitorTask != null) monitorTask.cancel(false);
  if (!isRunning() || destroyed || !getSystemService(PowerManager.class).isInteractive()) return;
  monitorTask = serial.scheduleWithFixedDelay(() -> {
   if (destroyed || !isRunning()) return;
   XrayEngine current = xray;
   if (current != null && getSystemService(PowerManager.class).isInteractive()) {
    try {
     long now = SystemClock.elapsedRealtime();
     XrayEngine.Traffic traffic = current.traffic();
     if (traffic.received > downlink) {
      lastTraffic = now;
      awaitingReply = 0;
      checkedStall = false;
      failures = 0;
      error = "";
      if (retryTask != null) retryTask.cancel(false);
     } else if (traffic.sent > uplink && awaitingReply == 0) {
      awaitingReply = now;
     }
     downlink = traffic.received;
     uplink = traffic.sent;
     if (awaitingReply != 0 && now - awaitingReply >= 9000 && !checkedStall && reserve() != null
             && (retryTask == null || retryTask.isDone())) {
      checkedStall = true;
      checkXray(current);
     }
    } catch (Exception unavailable) { }
   }
   refreshStage();
  }, 0, 3, TimeUnit.SECONDS);
 }

 private Profiles.Entry reserve() {
  if (destroyed || backupUsed || directNetwork != null || defaultNetwork == null || activeProfile == null) return null;
  Profiles.Entry candidate = Profiles.backup(this);
  return candidate != null && !candidate.id.equals(activeProfile.id) ? candidate : null;
 }

 private void scheduleCheck(Runnable task) {
  if (retryTask != null) retryTask.cancel(false);
  retryTask = serial.schedule(() -> { if (!destroyed) task.run(); }, 2, TimeUnit.SECONDS);
 }

 private void checkXray(XrayEngine engine) {
  if (Endpoints.dataCenter(2) == null || reserve() == null || engine != xray || !engine.isRunning() || (recentTraffic() && awaitingReply == 0)) return;
  long generation = networkGeneration;
  boolean healthy = engine.probeTelegram();
  if (destroyed || generation != networkGeneration || engine != xray || reserve() == null) return;
  if (!healthy) try { healthy = engine.traffic().received > downlink; } catch (Exception unavailable) { }
  if (healthy) {
   failures = 0;
   error = "";
   refreshStage();
  } else {
   error = "Telegram не ответил по выбранному маршруту.";
   refreshStage();
   if (++failures >= 2) useReserve();
   else scheduleCheck(() -> checkXray(engine));
  }
 }

 private void useReserve() {
  Profiles.Entry fallback = reserve();
  if (fallback == null) return;
  backupUsed = true;
  backupActive = true;
  closeEngine();
  startEngine(fallback);
 }

 private synchronized void refreshStage() {
  ConnectionStage next = starting ? ConnectionStage.STARTING : !error.isEmpty() ? ConnectionStage.ERROR
          : recentTraffic() ? ConnectionStage.ACTIVE : lastTrafficTime() != 0 && isReady() ? ConnectionStage.IDLE
          : isReady() ? ConnectionStage.WAITING
          : isRunning() ? ConnectionStage.ROUTING : ConnectionStage.STARTING;
  if (next != stage) {
   stage = next;
   CrashReport.connection(this, next);
   notifyState();
  }
 }

 private final BroadcastReceiver screenChanges = new BroadcastReceiver() {
  @Override public void onReceive(Context context, Intent intent) {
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
  boolean changed = !java.util.Objects.equals(defaultNetwork, network);
  boolean vpn = caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
  if (!changed && defaultIsVpn == vpn) return;
  networkGeneration++;
  defaultNetwork = network;
  defaultIsVpn = vpn;
  updatePolicy(changed);
 }

 private void updatePolicy(boolean networkChanged) {
  if (destroyed) return;
  directNetwork = defaultIsVpn && Prefs.get(this).getBoolean("sleep_vpn", false) ? defaultNetwork : null;
  serial.execute(() -> {
   if (destroyed) return;
   boolean direct = directNetwork != null;
   XrayEngine current = xray;
   try {
    if (current != null && current.isRunning()) current.setDirect(direct);
   } catch (Exception failure) {
    if (!destroyed) {
     closeEngine();
     startEngine(activeProfile);
    }
    return;
   }
   boolean policyChanged = paused != direct;
   paused = direct;
   TgWebEngine mt = standard;
   if (mt != null && (policyChanged || networkChanged)) mt.networkChanged(direct || defaultNetwork == null);
   if (networkChanged || policyChanged) {
    lastTraffic = 0;
    awaitingReply = 0;
    checkedStall = false;
    if (current != null) try {
     XrayEngine.Traffic traffic = current.traffic();
     downlink = traffic.received;
     uplink = traffic.sent;
    } catch (Exception ignored) { }
    failures = 0;
    if (retryTask != null) retryTask.cancel(false);
    if (current != null && !direct && reserve() != null) scheduleCheck(() -> checkXray(current));
   }
   if (isRunning()) {
    if (direct || networkChanged) error = "";
    refreshStage();
    notifyState();
   }
  });
 }
 public void onCreate(){
  super.onCreate();live=this;
  getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel("connection","Подключение",NotificationManager.IMPORTANCE_LOW));
  startForeground(1,notification("Запуск подключения"));lastNotification="Запуск подключения";
  Prefs.secret(this);cm=getSystemService(ConnectivityManager.class);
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
  IntentFilter screens = new IntentFilter(Intent.ACTION_SCREEN_ON);
  screens.addAction(Intent.ACTION_SCREEN_OFF);
  registerReceiver(screenChanges, screens);
  preferences=(prefs,key)->{
   if ("sleep_vpn".equals(key)) main.post(() -> updatePolicy(false));
   if ("backup_profile_id".equals(key) && !destroyed) try { serial.execute(() -> {
    failures = 0;
    if (retryTask != null) retryTask.cancel(false);
    if (reserve() == null || error.isEmpty() && recentTraffic()) return;
    XrayEngine route = xray;
    if (route != null) scheduleCheck(() -> checkXray(route));
    else if (standard != null && !standard.isRouteReady()) scheduleCheck(standard::retryProbe);
   }); } catch (RejectedExecutionException stopped) { }
  };
  Prefs.get(this).registerOnSharedPreferenceChangeListener(preferences);
  CrashReport.connection(this, stage);
  VolnaWidget.refresh(this);
  signal();
 }
 public int onStartCommand(Intent intent,int flags,int id){
  if(intent!=null&&STOP.equals(intent.getAction())){Prefs.get(this).edit().putBoolean("wanted",false).apply();stopSelf();return START_NOT_STICKY;}
  Prefs.get(this).edit().putBoolean("wanted",true).apply();
  serial.execute(() -> {
   if (destroyed) return;
   boolean restart = intent != null && RESTART.equals(intent.getAction());
   if (restart) closeEngine();
   if (restart || (!isRunning() && !starting)) {
    backupActive = false;
    backupUsed = false;
    failures = 0;
    startEngine(Profiles.selected(this));
   }
  });
  return START_STICKY;
 }

 private void engineFailed(String message) {
  if (destroyed) return;
  error = message;
  closeEngine();
  if (destroyed) return;
  if (reserve() != null) {
   if (++failures >= 2) useReserve();
   else {
    refreshStage();
    Profiles.Entry current = activeProfile;
    engineRetryTask = serial.schedule(() -> startEngine(current), 2, TimeUnit.SECONDS);
   }
   return;
  }
  Prefs.get(this).edit().putString("last_error", error).putBoolean("wanted", false).apply();
  refreshStage();
  main.post(() -> { if (!destroyed && !isRunning() && !starting) stopSelf(); });
 }

 private void startEngine(Profiles.Entry profile){
  if (destroyed) return;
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
   if (profile == null) throw new IllegalStateException("Сначала добавьте профиль");
   if (Profiles.STANDARD.equals(profile.id)) {
    startStandard();
   } else {
    boolean direct = directNetwork != null;
    org.json.JSONObject outbound = ProxyProfile.parse(profile.link).outbound;
    if (destroyed) return;
    XrayEngine current = new XrayEngine();
    xray = current;
    current.start(this, outbound, Prefs.socksPassword(this), direct, () -> destroyed, () -> {
     if (destroyed) return;
     serial.execute(() -> {
      if (!destroyed && xray == current) engineFailed("Ядро подключения остановилось");
     });
    });
    paused = direct;
    if (reserve() != null) scheduleCheck(() -> checkXray(current));
   }
  } catch (Exception | LinkageError failure) {
   failureMessage = "Не удалось запустить подключение. Проверьте выбранный профиль.";
  } finally {
   starting = false;
   if (lock.isHeld()) lock.release();
   if (!destroyed) refreshStage();
  }
  if (destroyed) return;
  if (failureMessage != null) engineFailed(failureMessage);
  else {
   notifyState();
   watchTraffic();
  }
 }
 private void startStandard() throws Exception {
  if (destroyed) return;
  TgWebEngine current = new TgWebEngine();
  standard = current;
  current.setFatalErrorListener(message -> serial.execute(() -> {
   if (!destroyed && standard == current) engineFailed("Локальный прокси остановился");
  }));
  current.setRouteStateListener((ready, message, routeGeneration) -> {
   long generation = networkGeneration;
   serial.execute(() -> {
    if (destroyed || standard != current || generation != networkGeneration
            || routeGeneration != current.routeGeneration() || directNetwork != null) return;
    error = ready || recentTraffic() ? "" : "Стандартный маршрут недоступен в текущей сети.";
    if (ready || recentTraffic()) {
     failures = 0;
     if (retryTask != null) retryTask.cancel(false);
    } else if (reserve() != null) {
     if (++failures >= 2) useReserve();
     else scheduleCheck(current::retryProbe);
    }
    refreshStage();
   });
  });
  RouteOptions options = new RouteOptions();
  options.vpnNetwork = () -> directNetwork;
  paused = directNetwork != null;
  int port = Prefs.get(this).getInt("standard_port", 1443);
  if (defaultNetwork == null) current.networkChanged(true);
  current.start(port, Prefs.secret(this), options);
  Prefs.get(this).edit().putInt("standard_port", current.getPort()).apply();
 }

 static void profilesChanged() {
  LinkService service = live;
  if (service == null || service.destroyed) return;
  try { serial.execute(service::reloadProfile); }
  catch (RejectedExecutionException stopped) { }
 }

 private void reloadProfile() {
  Profiles.Entry active = activeProfile;
  if (destroyed || active == null || !Prefs.get(this).getBoolean("wanted", false)) return;
  Profiles.Entry next = backupActive ? Profiles.find(this, active.id) : Profiles.selected(this);
  if (next == null) {
   next = Profiles.selected(this);
   backupActive = false;
   backupUsed = false;
  }
  if (next == null) {
   engineFailed("Сначала добавьте профиль");
   return;
  }
  if (active.id.equals(next.id) && active.link.equals(next.link)) {
   activeProfile = next;
   notifyState();
   return;
  }
  closeEngine();
  failures = 0;
  startEngine(next);
 }

 private void closeEngine() {
  if (monitorTask != null) monitorTask.cancel(false);
  if (retryTask != null) retryTask.cancel(false);
  if (engineRetryTask != null) engineRetryTask.cancel(false);
  lastTraffic = 0;
  downlink = 0;
  uplink = 0;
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
  return new Notification.Builder(this,"connection").setSmallIcon(R.drawable.ic_stat).setContentTitle("Волна").setContentText(text).setContentIntent(content).setOngoing(true).addAction(new Notification.Action.Builder(null,"Остановить",stop).build()).build();
 }
 private synchronized void notifyState(){
  if(destroyed)return;
  String text=stage.label + (backupActive && activeProfile != null ? " · " + activeProfile.name : "");
  if(!text.equals(lastNotification)){getSystemService(NotificationManager.class).notify(1,notification(text));lastNotification=text;}
  VolnaWidget.refresh(this);
  signal();
 }
 public void onDestroy(){
  destroyed=true;
  serial.execute(this::closeEngine);
  unregisterReceiver(screenChanges);main.removeCallbacksAndMessages(null);
  if(cm!=null){try{cm.unregisterNetworkCallback(networkCallback);}catch(Exception ignored){}}
  if(preferences!=null)Prefs.get(this).unregisterOnSharedPreferenceChangeListener(preferences);
  if(live==this)live=null;stopForeground(STOP_FOREGROUND_REMOVE);VolnaWidget.refresh(this);signal();super.onDestroy();
 }
 public IBinder onBind(Intent intent){return null;}
}
