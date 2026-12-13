package app.volna;

import android.system.ErrnoException;
import android.system.OsConstants;
import java.io.*;
import java.net.*;
import javax.net.ssl.HttpsURLConnection;

final class UpdateSources {
    static final String RELEASES = "https://github.com/Volna-TG/volna-android/releases";
    static final String MANIFEST = "/updates/stable/release.json";

    static boolean hasMirror(String origin) {
        return !origin.isEmpty() && origin.equals(Endpoints.site());
    }

    interface Transfer {
        void get(String url, boolean github, long size, OutputStream out) throws Exception;
    }

    static byte[] manifest(String site, boolean mirror, Transfer transfer) throws Exception {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        try {
            transfer.get(site + MANIFEST, false, -1, data);
        } catch (IOException first) {
            if (!mirror || !retry(first)) throw first;
            data.reset();
            try {
                transfer.get(RELEASES + "/latest/download/release.json", true, -1, data);
            } catch (IOException second) {
                if (!retry(second)) throw second;
                throw new NetworkFailure(message(first) + " Проверка через GitHub тоже не удалась.");
            }
        }
        return data.toByteArray();
    }

    static void apk(Updates.Release release, File file, boolean mirror, Transfer transfer,
                    Updates.Progress progress) throws Exception {
        String name = "/volna-" + release.version + ".apk";
        try {
            fetch(release.origin + name, false, release, file, transfer, progress);
        } catch (IOException first) {
            if (!mirror || !retry(first)) throw first;
            progress.mirror();
            fetch(RELEASES + "/download/v" + release.version + name, true, release, file, transfer, progress);
        }
    }

    private static void fetch(String url, boolean github, Updates.Release release, File file,
                              Transfer transfer, Updates.Progress progress) throws Exception {
        try (OutputStream out = new FileOutputStream(file)) {
            transfer.get(url, github, release.apkSize, out);
        }
        progress.verifying();
        if (file.length() != release.apkSize || !release.apkHash.equals(Updates.hash(file)))
            throw new IntegrityFailure();
    }

    static boolean noSpace(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof ErrnoException && ((ErrnoException) cause).errno == OsConstants.ENOSPC)
                return true;
            String message = cause.getMessage();
            if (message != null && (message.contains("ENOSPC") || message.contains("No space left on device")))
                return true;
        }
        return false;
    }

    private static boolean retry(IOException ex) {
        return !Thread.currentThread().isInterrupted() && !noSpace(ex)
                && !(ex instanceof FileNotFoundException)
                && (!(ex instanceof InterruptedIOException) || ex instanceof SocketTimeoutException);
    }

    static final class IntegrityFailure extends IOException {}
    static final class NetworkFailure extends IOException {
        NetworkFailure(String message) { super(message); }
    }

    static String message(Throwable error) {
        if (noSpace(error)) return "Во внутренней памяти нет места для обновления. Освободи место и повтори загрузку.";
        if (error instanceof IntegrityFailure || error instanceof java.security.GeneralSecurityException
                || error instanceof org.json.JSONException)
            return "Проверка обновления не пройдена. Установка остановлена. Проверь адрес сайта и повтори позже.";
        if (error instanceof UnknownHostException) return "Не удалось найти сервер обновлений. Проверь подключение или смени сеть.";
        if (error instanceof SocketTimeoutException) return "Сервер слишком долго не отвечал. Попробуй другую сеть.";
        if (error instanceof javax.net.ssl.SSLException) return "Не удалось установить защищённое соединение. Проверь дату и время на телефоне.";
        if (error instanceof NetworkFailure) return error.getMessage();
        if (error instanceof SocketException) return "Соединение прервалось. Проверь сеть и повтори загрузку.";
        if (error instanceof FileNotFoundException) return "Не удалось открыть файл обновления в кэше приложения. Повтори загрузку.";
        return "Не удалось получить или проверить файлы обновления. Повтори попытку позже.";
    }

    static URL redirected(URL from, String location) throws IOException {
        if (location == null) throw new IOException("Missing redirect");
        URL next = new URL(from, location);
        boolean allowed = "release-assets.githubusercontent.com".equalsIgnoreCase(next.getHost())
                || ("github.com".equalsIgnoreCase(next.getHost())
                    && next.getPath().matches("/Volna-TG/volna-android/releases/download/v[0-9]+[.][0-9]+[.][0-9]+/release[.]json"));
        if (!allowed || !"https".equals(next.getProtocol()) || next.getUserInfo() != null
                || (next.getPort() != -1 && next.getPort() != 443) || next.getRef() != null)
            throw new IOException("Unexpected redirect");
        return next;
    }

    static HttpsURLConnection connect(String address, boolean github, boolean small) throws IOException {
        URL url = new URL(address);
        for (int i = 0; ; i++) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            HttpsURLConnection connection = (HttpsURLConnection) url.openConnection();
            connection.setUseCaches(false);
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(small ? 7000 : 20000);
            connection.setRequestProperty("Accept-Encoding", "identity");
            boolean ready = false;
            try {
                int status = connection.getResponseCode();
                if (status == 200) {
                    ready = true;
                    return connection;
                }
                if (!github || i >= 3 || !(status == 301 || status == 302 || status == 303 || status == 307 || status == 308))
                    throw new NetworkFailure((github ? "GitHub" : "Сайт обновлений")
                            + " вернул HTTP " + status + ". Попробуй позже или смени сеть.");
                url = redirected(url, connection.getHeaderField("Location"));
            } finally {
                if (!ready) connection.disconnect();
            }
        }
    }
}
