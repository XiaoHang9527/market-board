package cn.marketboard.tv;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.os.Build;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * 在线检查更新：读取版本清单、下载 APK、校验文件与签名。
 * 安装界面和系统设置引导留在 BoardActivity 里。
 */
final class UpdateManager {
    private static final String TAG = "MarketBoardUpdate";
    private static final String PREFS = "app_updates";
    private static final String MANIFEST = "pending_manifest";
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 25_000;
    private static final int MIRROR_CONNECT_TIMEOUT_MS = 8_000;
    private static final int MIRROR_READ_TIMEOUT_MS = 12_000;
    private static final int MAX_MANIFEST_BYTES = 64 * 1024;
    private static final long MAX_APK_BYTES = 64L * 1024 * 1024;
    /**
     * github.com 的下载域名在国内会被间歇性阻断（api.github.com 通常还能通），
     * 主地址失败时依次换镜像；镜像只转发文件，安装包仍做大小/SHA-256/包名/签名四重校验。
     * 想换回直连或换别的源，可以清空这里，或用 -PUPDATE_MANIFEST_URL 指定新清单地址。
     */
    private static final String[] MIRRORS = {
            "https://ghproxy.net/",
            "https://gh-proxy.com/"
    };
    /** 内置的 Let's Encrypt 根证书（Android 7.1 以前系统里没有）。 */
    private static final String[] EXTRA_ROOT_ASSETS = {"isrgrootx1.pem", "isrg-root-x2.pem"};
    private static volatile List<X509Certificate> extraRoots = new ArrayList<>();
    private static SSLSocketFactory cachedFactory;

    interface ProgressListener {
        void onProgress(int percent);
    }

    static final class DownloadControl {
        private volatile boolean cancelled;
        private HttpURLConnection connection;

        boolean isCancelled() {
            return cancelled;
        }

        void checkCancelled() throws CancelledException {
            if (cancelled) throw new CancelledException();
        }

        synchronized void attach(HttpURLConnection current) throws CancelledException {
            checkCancelled();
            connection = current;
        }

        synchronized void detach() {
            connection = null;
        }

        void cancel() {
            HttpURLConnection current;
            synchronized (this) {
                if (cancelled) return;
                cancelled = true;
                current = connection;
            }
            // The network stack may block while disconnecting.
            if (current != null) new Thread(current::disconnect, "update-cancel").start();
        }
    }

    static final class Manifest {
        final int versionCode;
        final String versionName;
        final String apkUrl;
        final long size;
        final String sha256;
        final String notes;
        final String json;

        boolean sameApk(Manifest other) {
            return other != null && versionCode == other.versionCode
                    && size == other.size && sha256.equals(other.sha256);
        }

        Manifest(int versionCode, String versionName, String apkUrl, long size,
                 String sha256, String notes, String json) {
            this.versionCode = versionCode;
            this.versionName = versionName;
            this.apkUrl = apkUrl;
            this.size = size;
            this.sha256 = sha256;
            this.notes = notes;
            this.json = json;
        }
    }

    static final class UpdateException extends Exception {
        UpdateException(String message) {
            super(message);
        }
    }

    static final class CancelledException extends Exception {
    }

    private UpdateManager() {
    }

    static Manifest fetch(String manifestUrl) throws IOException, UpdateException, CancelledException {
        IOException lastError = null;
        int index = 0;
        for (String base : candidates(manifestUrl)) {
            // GitHub Release 的下载地址经过 CDN，同一地址内容变化时可能拿到旧缓存；加时间戳强制取最新清单。
            String url = base + (base.contains("?") ? "&" : "?")
                    + "t=" + System.currentTimeMillis();
            boolean mirror = base.startsWith(GITEE) || (index > 0 && !base.startsWith(GITHUB));
            try {
                Manifest result = parse(readText(url, mirror));
                if (base.startsWith(GITEE) && !result.apkUrl.equals(GITHUB + "releases/download/v"
                        + result.versionName + "/market-board-tv.apk")) {
                    throw new UpdateException("更新清单地址不匹配");
                }
                return result;
            } catch (UpdateException error) {
                if (index == 0 && !base.startsWith(GITEE) && !base.startsWith(GITHUB)) throw error;
                Log.w(TAG, "Invalid update manifest on source " + index, error);
            } catch (IOException error) {
                lastError = error;
                Log.w(TAG, "Manifest " + (mirror ? "mirror " : "direct ") + index + " failed", error);
            }
            index++;
        }
        if (lastError != null) {
            throw lastError;
        }
        throw new UpdateException("版本清单无法读取");
    }

    private static final String GITHUB = "https://github.com/XiaoHang9527/market-board/";
    private static final String GITEE = "https://gitee.com/xiaohang_hw/market-board/";

    // Keep the original GitHub URLs in update.json for installed clients.
    static List<String> candidates(String url) {
        List<String> urls = new ArrayList<>();
        String githubManifest = GITHUB + "releases/latest/download/update.json";
        if (url.equals(GITEE + "raw/main/update.json")) url = githubManifest;
        if (url.equals(githubManifest)) {
            urls.add(GITEE + "raw/main/update.json");
        } else if (url.startsWith(GITHUB + "releases/download/")) {
            urls.add(GITEE + url.substring(GITHUB.length()));
        }
        urls.add(url);
        if (url.startsWith("https://github.com/")) {
            for (String mirror : MIRRORS) urls.add(mirror + url);
        }
        return urls;
    }

    private static Manifest parse(String body) throws UpdateException {
        try {
            JSONObject json = new JSONObject(body);
            int versionCode = json.optInt("versionCode", 0);
            String versionName = json.optString("versionName", "").trim();
            String apkUrl = json.optString("apkUrl", "").trim();
            long size = json.optLong("size", 0);
            String sha256 = json.optString("sha256", "").trim().toLowerCase(Locale.ROOT);
            String notes = json.optString("notes", "").trim();
            if (versionCode <= 0 || versionName.isEmpty() || apkUrl.isEmpty() || size <= 0
                    || size > MAX_APK_BYTES || !sha256.matches("[0-9a-f]{64}") || !(apkUrl.startsWith("https://")
                    || apkUrl.startsWith("http://"))) {
                throw new UpdateException("版本清单格式不对");
            }
            return new Manifest(versionCode, versionName, apkUrl, size, sha256, notes, body);
        } catch (JSONException error) {
            throw new UpdateException("版本清单无法读取");
        }
    }

    static Manifest pending(Context context) {
        String saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(MANIFEST, null);
        if (saved != null) {
            try {
                Manifest manifest = parse(saved);
                if (manifest.versionCode > BuildConfig.VERSION_CODE) return manifest;
            } catch (UpdateException error) {
                Log.w(TAG, "Ignoring invalid saved update manifest", error);
            }
            remember(context, null);
        }
        return null;
    }

    static void remember(Context context, Manifest manifest) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(MANIFEST, manifest == null ? null : manifest.json).apply();
    }

    static File directory(Context context) {
        return new File(context.getNoBackupFilesDir(), "updates");
    }

    private static File readyFile(Context context, Manifest manifest) {
        return new File(directory(context), "market-board-" + manifest.versionCode
                + "-" + manifest.sha256 + ".apk");
    }

    static File preparedApk(Context context, Manifest manifest) {
        if (manifest == null) return null;
        File file = readyFile(context, manifest);
        return file.isFile() && file.length() == manifest.size ? file : null;
    }

    static void prune(Context context, Manifest keep) {
        File ready = keep == null ? null : readyFile(context, keep);
        File partial = ready == null ? null : new File(ready.getPath() + ".pending.apk");
        File[] files = directory(context).listFiles();
        if (files == null) return;
        for (File file : files) {
            if (file.isFile() && !file.equals(ready) && !file.equals(partial) && !file.delete()) {
                Log.w(TAG, "Cannot remove obsolete update package " + file.getName());
            }
        }
    }

    static boolean verifyPrepared(Context context, File apk, Manifest manifest)
            throws IOException, UpdateException {
        verifyPart(apk, manifest);
        return verifyApk(context, apk, manifest);
    }

    static void download(Context context, Manifest manifest, ProgressListener listener,
                         DownloadControl task) throws IOException, UpdateException, CancelledException {
        task.checkCancelled();
        File directory = directory(context);
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("无法创建下载目录");
        }
        File target = readyFile(context, manifest);
        if (target.exists() && target.length() != manifest.size && !target.delete()) {
            throw new IOException("无法清理不完整的安装包");
        }
        File part = new File(target.getPath() + ".pending.apk");
        if (part.length() >= manifest.size && !part.delete()) throw new IOException("无法清理旧下载");
        if (directory.getUsableSpace() < manifest.size - part.length()) {
            throw new UpdateException("电视剩余空间不足，无法下载更新");
        }
        IOException lastError = null;
        UpdateException lastVerify = null;
        int index = 0;
        try {
            for (String url : candidates(manifest.apkUrl)) {
                task.checkCancelled();
                try {
                    downloadTo(url, part, manifest.size, listener, task, !url.equals(manifest.apkUrl));
                    task.checkCancelled();
                    if (!verifyPrepared(context, part, manifest)) {
                        throw new UpdateException("安装包的版本、包名或签名不匹配");
                    }
                    task.checkCancelled();
                    if (!part.renameTo(target)) throw new IOException("无法保存安装包");
                    return;
                } catch (UpdateException error) {
                    task.checkCancelled();
                    if (part.exists() && !part.delete()) throw new IOException("无法清理错误下载", error);
                    lastVerify = error;
                    Log.w(TAG, "Download verify failed on source " + index, error);
                } catch (IOException error) {
                    task.checkCancelled();
                    lastError = error;
                    Log.w(TAG, "Download failed on source " + index, error);
                }
                index++;
            }
            if (lastVerify != null) throw lastVerify;
            throw lastError != null ? lastError : new IOException("下载失败");
        } finally {
            // Only retain sizeable incomplete downloads. The name includes version and SHA-256.
            if (part.length() < 65536 || part.length() >= manifest.size) part.delete();
        }
    }

    private static void downloadTo(String url, File part, long expectedSize,
                                   ProgressListener listener, DownloadControl task, boolean mirror)
            throws IOException, CancelledException, UpdateException {
        HttpURLConnection connection = open(url, false, mirror);
        try {
            task.attach(connection);
            task.checkCancelled();
            long offset = part.length();
            connection.setRequestProperty("Accept-Encoding", "identity");
            if (offset > 0) connection.setRequestProperty("Range", "bytes=" + offset + "-");
            int response = connection.getResponseCode();
            if (response == HttpURLConnection.HTTP_PARTIAL) {
                String range = "bytes " + offset + "-" + (expectedSize - 1) + "/" + expectedSize;
                if (!range.equals(connection.getHeaderField("Content-Range"))) {
                    throw new UpdateException("断点下载位置不匹配");
                }
            } else if (response == HttpURLConnection.HTTP_OK) {
                offset = 0;
            } else if (response == 416) {
                throw new UpdateException("下载断点已失效");
            } else {
                throw new IOException("HTTP " + response);
            }
            String type = connection.getContentType();
            if (type != null && type.toLowerCase(Locale.ROOT).startsWith("text/html")) {
                throw new IOException("更新源没有返回安装包");
            }
            task.checkCancelled();
            try (InputStream input = connection.getInputStream();
                 FileOutputStream output = new FileOutputStream(part, offset > 0)) {
                byte[] buffer = new byte[16 * 1024];
                long done = offset;
                int displayedPercent = -1;
                int read;
                while ((read = input.read(buffer)) != -1) {
                    task.checkCancelled();
                    if (read > expectedSize - done) throw new UpdateException("安装包大小不符");
                    output.write(buffer, 0, read);
                    done += read;
                    int percent = (int) (done * 100 / expectedSize);
                    if (listener != null && percent != displayedPercent) {
                        displayedPercent = percent;
                        listener.onProgress(percent);
                    }
                }
                task.checkCancelled();
                if (done != expectedSize) throw new IOException("更新包接收不完整");
                output.getFD().sync();
            }
        } finally {
            task.detach();
            connection.disconnect();
        }
    }

    private static void verifyPart(File part, Manifest manifest) throws IOException, UpdateException {
        if (part.length() != manifest.size) {
            Log.w(TAG, "Size mismatch: got " + part.length() + ", expected " + manifest.size);
            throw new UpdateException("安装包大小不符");
        }
        String actualDigest = sha256(part);
        if (!actualDigest.equals(manifest.sha256)) {
            Log.w(TAG, "SHA-256 mismatch: got " + actualDigest + ", expected " + manifest.sha256);
            throw new UpdateException("安装包校验失败");
        }
    }

    /** 包名、版本号和签名都要和清单、当前应用一致，避免装错包或装一半失败。 */
    @SuppressWarnings("deprecation")
    static boolean verifyApk(Context context, File apk, Manifest manifest) {
        try {
            PackageManager manager = context.getPackageManager();
            // Android 9 的 APK 文件元数据只在 GET_SIGNATURES 下带签名，仍用这个兼容的取值方式。
            int flags = PackageManager.GET_SIGNATURES;
            PackageInfo info = manager.getPackageArchiveInfo(apk.getAbsolutePath(), flags);
            if (info == null) {
                Log.w(TAG, "Cannot read apk metadata: " + apk.getAbsolutePath());
                return false;
            }
            long versionCode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    ? info.getLongVersionCode() : info.versionCode;
            if (!context.getPackageName().equals(info.packageName)
                    || versionCode != manifest.versionCode) {
                Log.w(TAG, "Apk mismatch: package=" + info.packageName
                        + " version=" + versionCode + " expected=" + manifest.versionCode);
                return false;
            }
            PackageInfo current = manager.getPackageInfo(context.getPackageName(), flags);
            String apkCert = certificateDigest(info);
            String currentCert = certificateDigest(current);
            if (apkCert == null || currentCert == null || !apkCert.equals(currentCert)) {
                Log.w(TAG, "Certificate mismatch: apk=" + apkCert + " current=" + currentCert);
                return false;
            }
            return true;
        } catch (Exception error) {
            Log.e(TAG, "Cannot verify downloaded apk", error);
            return false;
        }
    }

    @SuppressWarnings("deprecation")
    private static String certificateDigest(PackageInfo info) {
        try {
            Signature[] signatures = info.signatures;
            if ((signatures == null || signatures.length == 0)
                    && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                SigningInfo signing = info.signingInfo;
                signatures = signing == null ? null : signing.getApkContentsSigners();
            }
            if (signatures == null || signatures.length == 0) {
                return null;
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return hex(digest.digest(signatures[0].toByteArray()));
        } catch (Exception error) {
            return null;
        }
    }

    static String sha256(File file) throws IOException {
        try (InputStream input = new java.io.FileInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[16 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
            return hex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException error) {
            throw new IOException("无法计算校验值", error);
        }
    }

    private static String readText(String url, boolean mirror) throws IOException, UpdateException, CancelledException {
        HttpURLConnection connection = open(url, true, mirror);
        try {
            requireSuccess(connection);
            try (InputStream input = connection.getInputStream()) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    bytes.write(buffer, 0, read);
                    if (bytes.size() > MAX_MANIFEST_BYTES) {
                        throw new UpdateException("版本清单过大");
                    }
                }
                return bytes.toString("UTF-8");
            }
        } finally {
            connection.disconnect();
        }
    }

    private static HttpURLConnection open(String url, boolean json, boolean mirror) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(mirror ? MIRROR_CONNECT_TIMEOUT_MS : CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(mirror ? MIRROR_READ_TIMEOUT_MS : READ_TIMEOUT_MS);
        connection.setInstanceFollowRedirects(true);
        connection.setRequestProperty("User-Agent", "MarketBoardTV/" + BuildConfig.VERSION_NAME);
        connection.setRequestProperty("Accept", json
                ? "application/json, text/plain, */*"
                : "application/vnd.android.package-archive, application/octet-stream, */*");
        connection.setRequestProperty("Cache-Control", "no-cache");
        if (connection instanceof HttpsURLConnection) {
            SSLSocketFactory factory = trustingSocketFactory();
            if (factory != null) {
                ((HttpsURLConnection) connection).setSSLSocketFactory(factory);
            }
        }
        return connection;
    }

    private static void requireSuccess(HttpURLConnection connection) throws IOException {
        int code = connection.getResponseCode();
        if (code != HttpURLConnection.HTTP_OK) throw new IOException("HTTP " + code);
    }

    /**
     * 镜像站用 Let's Encrypt 证书，其根（ISRG Root X1/X2）在 Android 7.1 以前没有内置，
     * 老电视会报 “Trust anchor for certification path not found”。这里把系统信任库和内置根合起来用：
     * 系统认可的照常通过，只有系统不认、但能链到内置根时才放行；主机名校验保持开启。
     */
    private static SSLSocketFactory trustingSocketFactory() {
        if (extraRoots.isEmpty()) {
            return null;
        }
        synchronized (UpdateManager.class) {
            if (cachedFactory != null) {
                return cachedFactory;
            }
            try {
                KeyStore bundled = KeyStore.getInstance(KeyStore.getDefaultType());
                bundled.load(null, null);
                for (int index = 0; index < extraRoots.size(); index++) {
                    bundled.setCertificateEntry("bundled-root-" + index, extraRoots.get(index));
                }
                SSLContext context = SSLContext.getInstance("TLS");
                context.init(null, new TrustManager[]{
                        new ExtraTrustManager(trustManager(null), trustManager(bundled))}, null);
                cachedFactory = context.getSocketFactory();
                return cachedFactory;
            } catch (Exception error) {
                Log.w(TAG, "Cannot build trusting SSL context", error);
                return null;
            }
        }
    }

    private static X509TrustManager trustManager(KeyStore roots) throws GeneralSecurityException {
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(roots);
        for (TrustManager manager : factory.getTrustManagers()) {
            if (manager instanceof X509TrustManager) {
                return (X509TrustManager) manager;
            }
        }
        throw new java.security.GeneralSecurityException("No X.509 trust manager");
    }

    /** 系统信任库优先，失败后再尝试用内置根校验证书链。 */
    private static final class ExtraTrustManager implements X509TrustManager {
        private final X509TrustManager system;
        private final X509TrustManager bundled;

        ExtraTrustManager(X509TrustManager system, X509TrustManager bundled) {
            this.system = system;
            this.bundled = bundled;
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType)
                throws CertificateException {
            system.checkClientTrusted(chain, authType);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType)
                throws CertificateException {
            try {
                system.checkServerTrusted(chain, authType);
            } catch (CertificateException systemRejects) {
                bundled.checkServerTrusted(chain, authType);
            }
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return system.getAcceptedIssuers();
        }
    }

    /** 启动时读一次内置根证书；读不到就退回只用系统信任库。 */
    static void loadExtraRoots(Context context) {
        List<X509Certificate> roots = new ArrayList<>();
        for (String name : EXTRA_ROOT_ASSETS) {
            try (InputStream input = context.getAssets().open("updates/" + name)) {
                CertificateFactory factory = CertificateFactory.getInstance("X.509");
                Certificate parsed = factory.generateCertificate(input);
                if (parsed instanceof X509Certificate) {
                    roots.add((X509Certificate) parsed);
                }
            } catch (Exception error) {
                Log.w(TAG, "Cannot read bundled root " + name, error);
            }
        }
        extraRoots = roots;
        synchronized (UpdateManager.class) {
            cachedFactory = null;
        }
        Log.i(TAG, "Bundled update roots: " + roots.size());
    }

    private static String hex(byte[] value) {
        StringBuilder builder = new StringBuilder(value.length * 2);
        for (byte item : value) {
            builder.append(String.format(Locale.ROOT, "%02x", item));
        }
        return builder.toString();
    }
}
