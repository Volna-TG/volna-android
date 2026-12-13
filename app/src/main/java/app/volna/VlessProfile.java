package app.volna;

import java.net.URI;
import java.net.URLDecoder;
import java.util.*;
import org.json.*;

public final class VlessProfile {
 public final String host,id,transport,sni,publicKey,shortId,fingerprint,spider,path,mode,flow,httpHost,serviceName,authority;
 public final int port;
 private final boolean webSocketTls;

 private static String decode(String value) throws Exception {
  return URLDecoder.decode(value.replace("+","%2B"),"UTF-8");
 }

 public static VlessProfile parse(String input) {
  try {
   return new VlessProfile(input.trim());
  } catch (UnsupportedProfile error) {
   throw error;
  } catch (Exception error) {
   throw new IllegalArgumentException("Проверьте адрес и параметры VLESS");
  }
 }

 private static final class UnsupportedProfile extends IllegalArgumentException {
  UnsupportedProfile(String message) { super(message); }
 }

 private VlessProfile(String input) throws Exception {
  URI uri = new URI(input);
  if (!"vless".equalsIgnoreCase(uri.getScheme()) || uri.getHost()==null || uri.getPort()<1 || uri.getPort()>65535)
   throw new IllegalArgumentException();
  host=uri.getHost();
  port=uri.getPort();
  id=UUID.fromString(uri.getUserInfo()).toString();
  Map<String,String> q=new HashMap<>();
  if (uri.getRawQuery()!=null) for (String pair : uri.getRawQuery().split("&")) {
   int separator=pair.indexOf('=');
   if (separator>0) q.put(decode(pair.substring(0,separator)),decode(pair.substring(separator+1)));
  }
  String type=q.getOrDefault("type","tcp");
  transport=type.equals("raw")?"tcp":type.equals("splithttp")?"xhttp":type;
  String security=q.get("security");
  webSocketTls=transport.equals("ws") && "tls".equals(security);
  boolean reality="reality".equals(security) && Arrays.asList("tcp","xhttp","grpc").contains(transport);
  if (!webSocketTls && !reality)
   throw new UnsupportedProfile("VLESS: поддерживаются Reality (TCP, XHTTP, gRPC) и WebSocket + TLS");
  if (!"none".equals(q.getOrDefault("encryption","none")))
   throw new UnsupportedProfile("Этот вариант шифрования VLESS не поддерживается");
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
  if (sni.isEmpty() || (!flow.isEmpty() && (!transport.equals("tcp") || !flow.equals("xtls-rprx-vision"))))
   throw new IllegalArgumentException();
  if (webSocketTls) {
   if (!q.getOrDefault("allowInsecure","0").matches("0|false") || !q.getOrDefault("insecure","0").matches("0|false"))
    throw new UnsupportedProfile("WebSocket + TLS требует проверки сертификата");
   if (!path.startsWith("/") || containsControl(path) || containsControl(httpHost) || containsControl(sni))
    throw new IllegalArgumentException();
   String alpn=q.getOrDefault("alpn","");
   if (!alpn.isEmpty() && !Arrays.asList(alpn.split(",",-1)).contains("http/1.1"))
    throw new UnsupportedProfile("WebSocket требует ALPN http/1.1");
   return;
  }
  if (!publicKey.matches("[A-Za-z0-9_-]{43}") || !shortId.matches("(?:[0-9a-fA-F]{2}){0,8}"))
   throw new IllegalArgumentException();
  if (transport.equals("xhttp") && !Arrays.asList("auto","stream-one","stream-up","packet-up").contains(mode))
   throw new IllegalArgumentException();
  if (transport.equals("grpc") && (!serviceName.matches("[A-Za-z0-9_.-]{1,128}") ||
      !Arrays.asList("gun","multi").contains(mode) || (!authority.isEmpty() && !authority.matches("[a-zA-Z0-9.:-]{1,253}"))))
   throw new IllegalArgumentException();
 }

 private static boolean containsControl(String value) {
  for (int i=0;i<value.length();i++) if (Character.isISOControl(value.charAt(i))) return true;
  return false;
 }

 public String label() {
  return webSocketTls?"VLESS WebSocket + TLS":"VLESS "+transport.toUpperCase(Locale.ROOT)+" Reality";
 }

 public JSONObject outbound() throws JSONException {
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
