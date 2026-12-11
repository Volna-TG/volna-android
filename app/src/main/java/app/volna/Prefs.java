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
   byte[] bytes = new byte[16];
   new SecureRandom().nextBytes(bytes);
   StringBuilder hex = new StringBuilder(32);
   for (byte value : bytes) {
    hex.append(Character.forDigit((value & 255) >>> 4, 16));
    hex.append(Character.forDigit(value & 15, 16));
   }
   secret = hex.toString();
  }
  pendingSecret = prefs.edit().putString("secret", secret).commit() ? null : secret;
  return secret;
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
