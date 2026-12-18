package app.volna;

import java.net.URI;
import java.net.URLDecoder;
import java.util.*;
import org.json.*;

public final class VlessProfile extends ProxyProfile {
 public final String host,id,transport,sni,publicKey,shortId,fingerprint,spider,path,mode,flow,httpHost,serviceName,authority;
 public final int port;
 final String title;
 private final boolean webSocketTls;
 private static final java.util.regex.Pattern PUBLIC_KEY = java.util.regex.Pattern.compile("[A-Za-z0-9_-]{43}");
 private static final java.util.regex.Pattern SHORT_ID = java.util.regex.Pattern.compile("(?:[0-9a-fA-F]{2}){0,8}");
 private static final java.util.regex.Pattern SERVICE = java.util.regex.Pattern.compile("[A-Za-z0-9_.-]{1,128}");
 private static final java.util.regex.Pattern AUTHORITY = java.util.regex.Pattern.compile("[a-zA-Z0-9.:-]{1,253}");

 private static String decode(String value) throws Exception {
  return URLDecoder.decode(value.replace("+","%2B"),"UTF-8");
 }

 public static VlessProfile parse(String input) {
  try {
   return new VlessProfile(input.trim());
  } catch (ProfileProblem error) {
   throw error;
  } catch (Exception error) {
   throw new ProfileProblem("В ссылке VLESS есть недопустимые символы. Скопируйте её целиком, без пробелов и переносов строки.");
  }
 }

 private VlessProfile(String input) throws Exception {
  URI uri = ProxyProfile.uri(input);
  if (!"vless".equalsIgnoreCase(uri.getScheme()))
   throw new ProfileProblem("Ссылка VLESS должна начинаться с vless://.");
  if (uri.getHost()==null)
   throw new ProfileProblem("В ссылке VLESS не удалось прочитать адрес сервера. Проверьте часть после @ и номер порта.");
  if (uri.getPort()<1 || uri.getPort()>65535)
   throw new ProfileProblem("В ссылке VLESS укажите порт от 1 до 65535 после адреса сервера.");
  host=uri.getHost();
  port=uri.getPort();
  title=uri.getFragment();
  String user=uri.getUserInfo();
  try {
   if (user==null) throw new IllegalArgumentException();
   id=UUID.fromString(user).toString();
  } catch (IllegalArgumentException invalid) {
   throw new ProfileProblem("В ссылке VLESS нужен UUID перед знаком @. Скопируйте ссылку целиком.");
  }
  Map<String,String> q=new HashMap<>();
  if (uri.getRawQuery()!=null) for (String pair : uri.getRawQuery().split("&")) {
   int separator=pair.indexOf('=');
   if (separator>0) {
    String key=decode(pair.substring(0,separator)), value=decode(pair.substring(separator+1));
    String previous=q.put(key,value);
    if (previous!=null && !previous.equals(value))
     throw new ProfileProblem("Один параметр VLESS указан несколько раз с разными значениями. Проверьте ссылку.");
   }
  }
  String type=q.getOrDefault("type","tcp").toLowerCase(Locale.ROOT);
  transport=type.equals("raw")?"tcp":type.equals("splithttp")?"xhttp":type;
  String security=q.getOrDefault("security","").toLowerCase(Locale.ROOT);
  webSocketTls=transport.equals("ws") && "tls".equals(security);
  if (transport.equals("ws") && !webSocketTls)
   throw new ProfileProblem("Для VLESS WebSocket нужна защита TLS (security=tls). Запросите у поставщика профиль WebSocket + TLS.");
  if (!webSocketTls) {
   if (!transport.equals("tcp") && !transport.equals("xhttp") && !transport.equals("grpc"))
    throw new ProfileProblem("Этот транспорт VLESS (type) не поддерживается. Подойдут TCP, XHTTP или gRPC с Reality, а также WebSocket с TLS.");
   if (!"reality".equals(security))
    throw new ProfileProblem("Для VLESS по TCP, XHTTP и gRPC нужна защита Reality (security=reality). Для TLS поддерживается только WebSocket.");
  }
  if (!"none".equals(q.getOrDefault("encryption","none")))
   throw new ProfileProblem("Этот вариант шифрования VLESS не поддерживается. Нужен профиль с encryption=none.");
  sni=q.getOrDefault("sni",host);
  fingerprint=q.getOrDefault("fp",webSocketTls?"":"chrome");
  publicKey=q.getOrDefault("pbk","");
  shortId=q.getOrDefault("sid","");
  spider=q.getOrDefault("spx","/");
  httpHost=q.getOrDefault("host","");
  path=q.getOrDefault("path","/");
  mode=q.getOrDefault("mode",transport.equals("grpc")?"gun":"auto");
  flow=q.getOrDefault("flow","");
  serviceName=q.getOrDefault("serviceName","");
  authority=q.getOrDefault("authority","");
  if (sni.isEmpty() || containsControl(sni))
   throw new ProfileProblem("Проверьте имя сервера в параметре sni. Оно не должно быть пустым или содержать управляющие символы.");
  if (!flow.isEmpty() && (!transport.equals("tcp") || !flow.equals("xtls-rprx-vision")))
   throw new ProfileProblem("Параметр flow поддерживается только для TCP с Reality и значением xtls-rprx-vision.");
  if (containsControl(path) || containsControl(httpHost))
   throw new ProfileProblem("Проверьте параметры path и host. В них не должно быть переносов строки и управляющих символов.");
  if (webSocketTls) {
   if (!ProxyProfile.verifiesTls(q.get("allowInsecure")) || !ProxyProfile.verifiesTls(q.get("insecure")))
    throw new ProfileProblem("Для WebSocket + TLS обязательна проверка сертификата. Профили с allowInsecure=1 или insecure=1 не поддерживаются.");
   if (!path.startsWith("/"))
    throw new ProfileProblem("В профиле WebSocket путь (path) должен начинаться с /.");
   String alpn=q.getOrDefault("alpn","");
   if (!alpn.isEmpty() && !Arrays.asList(alpn.split(",",-1)).contains("http/1.1"))
    throw new ProfileProblem("Для WebSocket нужен протокол http/1.1 в параметре alpn.");
   return;
  }
  if (!PUBLIC_KEY.matcher(publicKey).matches())
   throw new ProfileProblem("В ссылке Reality нужен публичный ключ (pbk) из 43 символов Base64URL. Скопируйте полную ссылку у поставщика.");
  if (!SHORT_ID.matcher(shortId).matches())
   throw new ProfileProblem("Проверьте короткий идентификатор Reality (sid). Допустимо до 16 символов 0–9 и A–F, число символов должно быть чётным.");
  if (transport.equals("xhttp") && !Arrays.asList("auto","stream-one","stream-up","packet-up").contains(mode))
   throw new ProfileProblem("Для XHTTP поддерживаются режимы (mode) auto, stream-one, stream-up и packet-up.");
  if (transport.equals("grpc")) {
   if (!SERVICE.matcher(serviceName).matches())
    throw new ProfileProblem("Для gRPC укажите имя службы (serviceName) от 1 до 128 символов. Подойдут латинские буквы, цифры, точка, дефис и подчёркивание.");
   if (!mode.equals("gun") && !mode.equals("multi"))
    throw new ProfileProblem("Для gRPC поддерживаются режимы (mode) gun и multi.");
   if (!authority.isEmpty() && !AUTHORITY.matcher(authority).matches())
    throw new ProfileProblem("Проверьте адрес службы gRPC (authority). Допустимы латинские буквы, цифры, точка, дефис и двоеточие.");
  }
 }

 private static boolean containsControl(String value) {
  for (int i=0;i<value.length();i++) if (Character.isISOControl(value.charAt(i))) return true;
  return false;
 }

 public String label() {
  return webSocketTls?"VLESS WebSocket + TLS":"VLESS "+transport.toUpperCase(Locale.ROOT)+" Reality";
 }

 @Override String displayName() { return name(title,label(),host); }

 @Override public JSONObject outbound() throws JSONException {
  JSONObject stream=new JSONObject().put("network",transport);
  if (webSocketTls) {
   JSONObject tls=new JSONObject().put("serverName",sni).put("alpn",new JSONArray().put("http/1.1"));
   if (!fingerprint.isEmpty()) tls.put("fingerprint",fingerprint);
   JSONObject ws=new JSONObject().put("path",path);
   if (!httpHost.isEmpty()) ws.put("host",httpHost);
   stream.put("security","tls").put("tlsSettings",tls).put("wsSettings",ws);
  } else {
   JSONObject reality=new JSONObject().put("serverName",sni).put("fingerprint",fingerprint)
           .put("publicKey",publicKey).put("shortId",shortId).put("spiderX",spider);
   stream.put("security","reality").put("realitySettings",reality);
   if (transport.equals("xhttp"))
    stream.put("xhttpSettings",new JSONObject().put("path",path).put("mode",mode).put("host",httpHost));
   if (transport.equals("grpc")) {
    JSONObject grpc=new JSONObject().put("serviceName",serviceName).put("multiMode",mode.equals("multi"));
    if (!authority.isEmpty()) grpc.put("authority",authority);
    stream.put("grpcSettings",grpc);
   }
  }
  JSONObject user=new JSONObject().put("id",id).put("encryption","none");if(!flow.isEmpty())user.put("flow",flow);
  JSONObject remote=new JSONObject().put("address",host).put("port",port).put("users",new JSONArray().put(user));
  JSONObject outbound=new JSONObject().put("protocol","vless").put("settings",new JSONObject().put("vnext",new JSONArray().put(remote))).put("streamSettings",stream);
  return outbound;
 }
 static JSONObject config(String entrance, String localId, String directId, JSONObject outbound,
                          String healthPath, String location) throws JSONException {
  JSONObject tunnel = new JSONObject().put("decryption", "none")
          .put("clients", new JSONArray()
                  .put(new JSONObject().put("id", localId).put("email", "profile@volna.invalid"))
                  .put(new JSONObject().put("id", directId).put("email", "vpn@volna.invalid")));
  JSONObject inbound = new JSONObject().put("listen", entrance).put("protocol", "vless")
          .put("settings", tunnel).put("tag", "telegram");
  JSONObject rule = new JSONObject().put("type", "field")
          .put("inboundTag", new JSONArray().put("telegram"))
          .put("user", new JSONArray().put("vpn@volna.invalid")).put("outboundTag", "vpn");
  JSONArray listeners = new JSONArray().put(inbound);
  if (location != null) listeners.put(internalListener(healthPath, "health-local", location, 443));
  return new JSONObject()
          .put("log", new JSONObject().put("loglevel", "none"))
          .put("inbounds", listeners)
          .put("outbounds", new JSONArray().put(outbound.put("tag", "profile"))
                  .put(new JSONObject().put("tag", "vpn").put("protocol", "freedom")))
          .put("routing", new JSONObject().put("rules", new JSONArray().put(rule)));
 }

 static void addRecovery(JSONObject config, JSONObject outbound, String path, String location) throws JSONException {
  config.getJSONArray("inbounds").put(internalListener(path, "recovery-local", location, 443));
  config.getJSONArray("outbounds").put(outbound.put("tag", "recovery"));
  config.getJSONObject("routing").getJSONArray("rules").put(new JSONObject().put("type", "field")
          .put("inboundTag", new JSONArray().put("recovery-local")).put("outboundTag", "recovery"));
 }

 static JSONObject probeConfig(JSONObject outbound, String healthPath, String location) throws JSONException {
  if (location == null) throw new IllegalArgumentException("Адрес проверки недоступен");
  return new JSONObject()
          .put("log", new JSONObject().put("loglevel", "none"))
          .put("inbounds", new JSONArray().put(internalListener(healthPath, "health-local", location, 443)))
          .put("outbounds", new JSONArray().put(outbound.put("tag", "profile")));
 }

 private static JSONObject internalListener(String path, String tag, String host, int port) throws JSONException {
  return new JSONObject().put("listen", path).put("tag", tag).put("protocol", "dokodemo-door")
          .put("settings", new JSONObject().put("network", "tcp").put("address", host).put("port", port));
 }

}
