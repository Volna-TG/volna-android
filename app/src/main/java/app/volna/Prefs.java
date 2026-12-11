package app.volna;
import android.content.*;
import java.security.SecureRandom;
public final class Prefs {
 private static String pendingSecret;
 public static SharedPreferences get(Context c){return c.getSharedPreferences("volna",Context.MODE_PRIVATE);}
 public static synchronized String secret(Context context) {
  SharedPreferences prefs = get(context);
  String secret = prefs.getString("secret", "");
  if (secret.matches("[a-f0-9]{32}")) {
   if (!secret.equals(pendingSecret)) return secret;
  } else {
   secret = generateSecret();
  }
  pendingSecret = prefs.edit().putString("secret", secret).commit() ? null : secret;
  return secret;
 }
 private static String generateSecret() {
   byte[] bytes = new byte[16];
   new SecureRandom().nextBytes(bytes);
   StringBuilder hex = new StringBuilder(32);
   for (byte value : bytes) {
    hex.append(Character.forDigit((value & 255) >>> 4, 16));
    hex.append(Character.forDigit(value & 15, 16));
   }
   return hex.toString();
 }
 static synchronized boolean rotateSecret(Context context) {
  SharedPreferences prefs = get(context);
  String previous = secret(context);
  int confirmed = prefs.getInt("telegram_confirmed_port", -1);
  if (!prefs.edit().putString("secret", generateSecret()).remove("telegram_confirmed_port").commit()) {
   SharedPreferences.Editor restore = prefs.edit().putString("secret", previous);
   if (confirmed >= 0) restore.putInt("telegram_confirmed_port", confirmed);
   restore.apply();
   return false;
  }
  pendingSecret = null;
  return true;
 }
 static int localPort(Context context) {
  SharedPreferences prefs = get(context);
  int port = prefs.getInt("local_proxy_port", prefs.getInt("socks_port", 0));
  return port >= 1024 && port <= 65535 ? port : 0;
 }
 public static String socksPassword(Context c){return secret(c);}
 public static String link(Context c){
  LinkService service=LinkService.live;
  if(service==null)throw new IllegalStateException("Сначала запустите подключение");
  return service.telegramLink(secret(c));
 }
}
