package com.android.tvremoteime.browser;

import android.app.ActivityManager;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.webkit.WebView;

import com.android.tvremoteime.http.HttpFetcher;
import com.norman.webviewup.lib.WebViewUpgrade;
import com.norman.webviewup.lib.source.UpgradeFileSource;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

/**
 * 应用内 WebView 内核管理：
 * - 维护用户下载/选择的内核 APK（私有目录 kernels/）；
 * - 列表来自内置索引 + 用户本地安装；
 * - 冷启动时在首次创建 WebView 之前调用 {@link #applyOnStartup(Context)} 替换 provider；
 * - 提供重启应用入口，使切换内核生效。
 */
public final class WebViewKernel {
    private static final String TAG = "WebViewKernel";
    private static final String PREF = "webview_kernel";
    private static final String KEY_ACTIVE = "active_id";
    private static final String KEY_ACTIVE_PKG = "active_pkg";
    private static final String KEY_ACTIVE_VER = "active_ver";
    private static final String KEY_APPROVED = "approved_id";
    private static final String KEY_APPROVED_PKG = "approved_pkg";
    private static final String KEY_APPROVED_VER = "approved_ver";
    private static final String INDEX_URL =
            "https://raw.githubusercontent.com/JonaNorman/WebViewPackage/main/webview_packages.json";
    private static final String INDEX_URL_CDN =
            "https://cdn.jsdelivr.net/gh/JonaNorman/WebViewPackage@main/webview_packages.json";
    private static final String CACHE_INDEX = "kernel_index.json";
    private static final long MAX_APK_BYTES = 250L * 1024 * 1024;
    /** 内置加速下载源（前缀直拼原始 URL）；直连失败时依次回退。 */
    private static final String[] MIRROR_PREFIXES = {
            "https://ghfast.top/",
            "https://gh-proxy.com/",
            "https://ghproxy.net/",
            "https://gh-proxy.org/"
    };
    private static final String KEY_DOWNLOAD_SOURCE = "download_source";
    private static final String KEY_INDEX_SOURCE = "index_source";
    /** 每个下载源 host 的历史速度记录前缀（字节/秒），用于优先选快源。 */
    private static final String KEY_SPEED_PREFIX = "speed_";
    /** 慢速检测窗口：连续 15 秒的平均速度低于阈值则切换下一源（最后一个源除外）。 */
    private static final long SLOW_WINDOW_MS = 15000;
    private static final long SLOW_MIN_BPS = 128L * 1024;

    private static final Object LOCK = new Object();
    private static volatile boolean applying;
    private static String lastApplyMessage = "";
    private static String lastApplyError = "";
    // 下载进度（供调试页轮询展示）
    private static volatile boolean sDlActive = false;
    private static volatile long sDlRead = 0;
    private static volatile long sDlTotal = 0;
    // 当前下载的内核 id 与展示名（刷新调试页后仍能恢复进度）
    private static volatile String sDlId = "";
    private static volatile String sDlLabel = "";
    // 用户请求取消当前下载
    private static volatile boolean sDlCancelled = false;
    // 最近一次下载结果（成功/失败 + 说明），供调试页展示
    private static volatile String sLastDownload = "";

    private WebViewKernel() { }

    public static File kernelsDir(Context context) {
        File dir = new File(context.getApplicationContext().getFilesDir(), "kernels");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    // ------------------------------------------------------------ 冷启动应用内核

    /**
     * 在进程首次创建 WebView 前调用。读取“已批准”的内核并尝试替换 provider。
     * 失败只记录错误并保留系统内核，不抛异常。成功时把该内核记为 active。
     */
    public static void applyOnStartup(Context context) {
        synchronized (LOCK) {
            if (applying) return;
            applying = true;
            try {
                Context app = context.getApplicationContext();
                SharedPreferences sp = prefs(app);
                String id = sp.getString(KEY_APPROVED, "");
                if (id == null || id.isEmpty()) {
                    lastApplyMessage = "未选择外部内核，使用系统 WebView";
                    return;
                }
                File apk = new File(kernelsDir(app), id + ".apk");
                if (!apk.exists()) {
                    lastApplyError = "内核文件不存在：" + id;
                    lastApplyMessage = "内核文件不存在，已回退系统 WebView";
                    sp.edit().remove(KEY_APPROVED).remove(KEY_APPROVED_PKG).remove(KEY_APPROVED_VER).apply();
                    logStartup(app, "kernel-missing", lastApplyError, id);
                    return;
                }
                final String fid = id;
                final String pkg = sp.getString(KEY_APPROVED_PKG, "");
                final String ver = sp.getString(KEY_APPROVED_VER, "");
                try {
                    WebViewUpgrade.addUpgradeCallback(new com.norman.webviewup.lib.UpgradeCallback() {
                        @Override public void onUpgradeProcess(float percent) { }
                        @Override public void onUpgradeComplete() {
                            Context a = app;
                            prefs(a).edit()
                                    .putString(KEY_ACTIVE, fid)
                                    .putString(KEY_ACTIVE_PKG, pkg)
                                    .putString(KEY_ACTIVE_VER, ver)
                                    .apply();
                            lastApplyMessage = "已加载外部内核：" + pkg + " " + ver;
                            lastApplyError = "";
                            logStartup(a, "kernel-applied", lastApplyMessage, fid);
                        }
                        @Override public void onUpgradeError(Throwable throwable) {
                            lastApplyError = throwable == null ? "未知原因" : shortError(throwable);
                            lastApplyMessage = "外部内核加载失败，已回退系统 WebView";
                            logStartup(app, "kernel-apply-error", lastApplyError, fid);
                        }
                    });
                    WebViewUpgrade.upgrade(new UpgradeFileSource(app, apk));
                    if (WebViewUpgrade.isCompleted()) {
                        // 已缓存内核在主线程调用时同步完成，回调已执行
                    } else if (WebViewUpgrade.isFailed()) {
                        lastApplyError = shortError(WebViewUpgrade.getUpgradeError());
                        lastApplyMessage = "外部内核加载失败，已回退系统 WebView";
                    } else {
                        lastApplyMessage = "外部内核正在准备（首次复制较大文件），本进程若先创建 WebView 将回退系统内核";
                    }
                } catch (Throwable t) {
                    lastApplyError = shortError(t);
                    lastApplyMessage = "外部内核加载失败，已回退系统 WebView";
                    Log.w(TAG, "applyOnStartup throwable", t);
                    logStartup(app, "kernel-apply-error", lastApplyError, id);
                }
            } finally {
                applying = false;
            }
        }
    }

    private static void logKernel(String event, String code, String message) {
        try {
            DebugLogStore.getInstance().add("browser", "kernel", "download", event, code, message, "", "");
        } catch (Throwable ignored) { }
    }

    private static void recordLastDownload(boolean ok, String message) {
        String time = new java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.CHINA)
                .format(new java.util.Date());
        sLastDownload = (ok ? "成功" : "失败") + " · " + message + " · " + time;
    }

    private static void logStartup(Context app, String event, String message, String id) {
        try {
            DebugLogStore.getInstance().add("browser", "kernel", "startup", event, "",
                    message + (id == null || id.isEmpty() ? "" : "（" + id + "）"), "", "");
        } catch (Throwable ignored) { }
    }

    private static String shortError(Throwable t) {
        String msg = t.getMessage();
        String cls = t.getClass().getSimpleName();
        return msg == null || msg.isEmpty() ? cls : cls + ": " + msg;
    }

    public static String getLastApplyMessage() { return lastApplyMessage; }
    public static String getLastApplyError() { return lastApplyError; }

    // ------------------------------------------------------------ 内核 APK 安装/校验

    /**
     * 校验并安装一个本地内核 APK 到 kernels 目录，返回内核条目 JSON。
     * 只接受包名为 WebView 提供者形态（com.android.webview / com.google.android.webview /
     * com.amazon.webview.chromium / com.android.chrome）且与当前设备 ABI 匹配的 APK。
     */
    public static JSONObject installFromFile(Context context, File apkFile, String displayName) throws IOException {
        String label = apkFile == null ? "(null)" : apkFile.getName();
        long size = apkFile == null ? 0 : apkFile.length();
        logKernel("install-start", "", "开始安装内核 APK：" + label + "（" + (size / 1024 / 1024) + "MB）");
        try {
            JSONObject o = installFromFileInternal(context, apkFile, displayName);
            logKernel("install-ok", "", "内核 APK 校验并安装成功：" + o.optString("package") + " " + o.optString("version") + "（id=" + o.optString("id") + "）");
            return o;
        } catch (IOException e) {
            logKernel("install-failed", "install-failed", "内核 APK 安装失败：" + label + "：" + e.getMessage());
            throw e;
        } catch (Throwable t) {
            String msg = shortError(t);
            logKernel("install-failed", "install-failed", "内核 APK 安装失败：" + label + "：" + msg);
            throw new IOException("内核安装失败：" + msg);
        }
    }

    private static JSONObject installFromFileInternal(Context context, File apkFile, String displayName) throws IOException {
        if (apkFile == null || !apkFile.exists()) throw new IOException("内核 APK 文件不存在");
        if (apkFile.length() <= 0) throw new IOException("内核 APK 为空");
        if (apkFile.length() > MAX_APK_BYTES) throw new IOException("内核 APK 过大");
        Context app = context.getApplicationContext();
        PackageInfo pi;
        try {
            pi = app.getPackageManager().getPackageArchiveInfo(apkFile.getAbsolutePath(), 0);
        } catch (Throwable t) {
            pi = null;
        }
        if (pi == null) throw new IOException("无法解析 APK（可能已损坏或 Android 版本过低不支持该 APK）");
        String pkg = pi.packageName == null ? "" : pi.packageName;
        String ver = pi.versionName == null ? "" : pi.versionName;
        if (!isWebViewProviderPackage(pkg)) {
            throw new IOException("不是 WebView 内核包：" + pkg + "（需 com.android.webview / com.google.android.webview / com.android.chrome 等）");
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            int minSdk = pi.applicationInfo == null ? 0 : pi.applicationInfo.minSdkVersion;
            if (minSdk > Build.VERSION.SDK_INT) {
                throw new IOException("该内核要求 Android API " + minSdk + "，当前设备为 API " + Build.VERSION.SDK_INT);
            }
        }
        String id = safeId(pkg + "_" + ver);
        File dir = kernelsDir(app);
        File target = new File(dir, id + ".apk");
        File tmp = new File(dir, id + ".apk.tmp");
        copyFile(apkFile, tmp);
        if (target.exists()) target.delete();
        if (!tmp.renameTo(target)) {
            tmp.delete();
            throw new IOException("保存内核 APK 失败");
        }
        JSONObject o = new JSONObject();
        try {
            o.put("id", id);
            o.put("name", (displayName == null || displayName.isEmpty()) ? pkg : displayName);
            o.put("package", pkg);
            o.put("version", ver);
            o.put("minApi", Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && pi.applicationInfo != null ? pi.applicationInfo.minSdkVersion : 0);
            o.put("arch", archOf());
            o.put("size", target.length());
            o.put("path", target.getAbsolutePath());
            o.put("source", "local");
            o.put("installed", true);
            o.put("active", id.equals(prefs(app).getString(KEY_APPROVED, "")));
        } catch (Exception ignored) { }
        return o;
    }

    /**
     * 从 URL 下载内核 APK 并安装（后台线程调用）。直连失败时按内置加速源依次重试；
     * 多个源中优先选历史上速度快的源，慢源自动切换下一源（最后一个源除外）。
     *
     * @param id   内核条目 id（目录行标识，用于刷新页面后恢复进度展示，可为空）
     * @param name 展示名称
     */
    public static JSONObject downloadAndInstall(Context context, String id, String url, String name) throws IOException {
        String u = url == null ? "" : url.trim();
        if (!(u.startsWith("https://") || u.startsWith("http://"))) throw new IOException("仅支持 http/https 内核地址");
        if (sDlActive) throw new IOException("已有内核正在下载，请等待完成后再试");
        Context app = context.getApplicationContext();
        java.util.List<String> candidates = buildCandidates(app, u, KEY_DOWNLOAD_SOURCE);
        logKernel("download-start", "", "开始下载内核：" + (name == null ? u : name) + "，候选源 " + candidates.size() + " 个");
        sDlActive = true;
        sDlCancelled = false;
        sDlId = id == null ? "" : id.trim();
        sDlLabel = name == null || name.trim().isEmpty() ? u : name.trim();
        sDlRead = 0;
        sDlTotal = 0;
        long startAt = System.currentTimeMillis();
        try {
            StringBuilder errors = new StringBuilder();
            for (int ci = 0; ci < candidates.size(); ci++) {
                String cand = candidates.get(ci);
                boolean lastAttempt = ci == candidates.size() - 1;
                long t0 = System.currentTimeMillis();
                try {
                    JSONObject installed = downloadOnce(app, cand, name, lastAttempt);
                    long cost = System.currentTimeMillis() - t0;
                    prefs(app).edit().putString(KEY_DOWNLOAD_SOURCE, cand).apply();
                    try {
                        installed.put("sourceUrl", cand);
                        installed.put("viaMirror", !cand.equals(u));
                    } catch (Exception ignored) { }
                    String okMsg = "下载完成：" + (name == null ? u : name)
                            + "（" + (installed.optLong("size", 0) / 1024 / 1024) + "MB，"
                            + hostOf(cand) + (cand.equals(u) ? " 直连" : " 加速源") + "，耗时 " + (cost / 1000) + "s）";
                    logKernel("download-ok", "", okMsg);
                    recordLastDownload(true, okMsg);
                    return installed;
                } catch (IOException e) {
                    // 用户取消：不再尝试下一源，直接结束
                    if (sDlCancelled) {
                        logKernel("download-cancelled", "download-cancelled", "用户取消了内核下载");
                        recordLastDownload(false, "已取消");
                        throw new IOException("下载已取消");
                    }
                    String err = hostOf(cand) + ": " + e.getMessage();
                    logKernel("download-source-failed", "download-failed", "下载源失败：" + err + "，尝试下一源");
                    if (errors.length() > 0) errors.append("；");
                    errors.append(err);
                } catch (Throwable t) {
                    if (sDlCancelled) {
                        logKernel("download-cancelled", "download-cancelled", "用户取消了内核下载");
                        recordLastDownload(false, "已取消");
                        throw new IOException("下载已取消");
                    }
                    String err = hostOf(cand) + ": " + shortError(t);
                    logKernel("download-source-failed", "download-failed", "下载源失败：" + err + "，尝试下一源");
                    if (errors.length() > 0) errors.append("；");
                    errors.append(err);
                }
            }
            String failMsg = "所有下载源均失败（" + errors + "）";
            logKernel("download-failed", "download-failed", failMsg);
            recordLastDownload(false, failMsg);
            throw new IOException(failMsg);
        } finally {
            sDlActive = false;
            sDlCancelled = false;
            sDlId = "";
            sDlLabel = "";
            sDlRead = 0;
            sDlTotal = 0;
        }
    }

    /**
     * 请求取消当前正在进行的内核下载。下载线程会在下一次数据块读取时中断并退出（不再换源）。
     *
     * @return true 已置取消标志；false 当前没有正在进行的下载
     */
    public static boolean cancelDownload() {
        if (!sDlActive) return false;
        sDlCancelled = true;
        logKernel("download-cancel-request", "", "收到取消请求，正在中断内核下载：" + sDlLabel);
        return true;
    }

    /**
     * 候选下载地址：上次成功的源 → 原始直连地址 → 各内置加速源；
     * 再按各源历史速度降序稳定排序（有速度记录的快源排前，无记录的保持原相对顺序）。
     */
    private static java.util.List<String> buildCandidates(Context app, String url, String prefKey) {
        java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<>();
        String saved = prefs(app).getString(prefKey, "");
        if (saved != null && !saved.isEmpty() && saved.contains(url)) set.add(saved);
        set.add(url);
        if (url.equals(INDEX_URL)) set.add(INDEX_URL_CDN);
        for (String p : MIRROR_PREFIXES) set.add(p + url);
        java.util.List<String> list = new ArrayList<>(set);
        final java.util.HashMap<String, Long> speeds = new java.util.HashMap<>();
        for (String c : list) speeds.put(c, speedOf(app, c));
        // Collections.sort 稳定排序：速度未知（<=0）的源保持原相对顺序排在有记录的源之后
        java.util.Collections.sort(list, new java.util.Comparator<String>() {
            @Override public int compare(String a, String b) {
                long sa = speeds.containsKey(a) ? speeds.get(a) : -1;
                long sb = speeds.containsKey(b) ? speeds.get(b) : -1;
                boolean ka = sa > 0, kb = sb > 0;
                if (ka && kb) return sa > sb ? -1 : (sa < sb ? 1 : 0);
                if (ka != kb) return ka ? -1 : 1;
                return 0;
            }
        });
        return list;
    }

    /** 记录某源 host 的历史下载速度（字节/秒），供下次优先选快源。 */
    private static void recordSpeed(Context app, String url, long bps) {
        if (bps <= 0) return;
        try { prefs(app).edit().putLong(KEY_SPEED_PREFIX + hostOf(url), bps).apply(); } catch (Throwable ignored) { }
    }

    private static long speedOf(Context app, String url) {
        try { return prefs(app).getLong(KEY_SPEED_PREFIX + hostOf(url), -1); } catch (Throwable t) { return -1; }
    }

    private static String hostOf(String url) {
        try { return new URL(url).getHost(); } catch (Exception e) { return "source"; }
    }

    private static JSONObject downloadOnce(Context app, String u, String name, boolean lastAttempt) throws IOException {
        File dir = kernelsDir(app);
        File tmp = new File(dir, "download_" + System.currentTimeMillis() + ".tmp");
        InputStream in = null;
        FileOutputStream out = null;
        try {
            URL urlObj = new URL(u);
            HttpURLConnection conn = (HttpURLConnection) urlObj.openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(30000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) TVRemoteIME");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) throw new IOException("HTTP " + code);
            sDlRead = 0;
            sDlTotal = conn.getContentLength() > 0 ? conn.getContentLength() : 0;
            in = conn.getInputStream();
            out = new FileOutputStream(tmp);
            byte[] buf = new byte[64 * 1024];
            long total = 0;
            int n;
            long startedAt = System.currentTimeMillis();
            long windowStart = startedAt;
            long windowBytes = 0;
            java.io.ByteArrayOutputStream head = new java.io.ByteArrayOutputStream();
            while ((n = in.read(buf)) > 0) {
                if (head.size() < 4) {
                    int take = Math.min(n, 4 - head.size());
                    head.write(buf, 0, take);
                    if (head.size() == 4) {
                        byte[] h = head.toByteArray();
                        // APK 是 zip 包，必须 PK 开头，否则是镜像返回的错误页/HTML
                        if (h[0] != 'P' || h[1] != 'K') {
                            throw new IOException("返回内容不是 APK（可能是镜像错误页）");
                        }
                    }
                }
                if (sDlCancelled) throw new IOException("下载已取消");
                total += n;
                windowBytes += n;
                sDlRead = total;
                if (total > MAX_APK_BYTES) throw new IOException("内核 APK 过大（>" + (MAX_APK_BYTES / 1024 / 1024) + "MB）");
                out.write(buf, 0, n);
                long now = System.currentTimeMillis();
                // 非最后一个源时：15 秒窗口平均速度过低就中断换下一源；最后一个源坚持下完
                if (!lastAttempt && now - windowStart >= SLOW_WINDOW_MS) {
                    long bps = windowBytes * 1000 / Math.max(1, now - windowStart);
                    if (bps < SLOW_MIN_BPS) {
                        recordSpeed(app, u, bps);
                        throw new IOException("下载速度过慢（" + (bps / 1024) + "KB/s），切换下一源");
                    }
                    windowStart = now;
                    windowBytes = 0;
                }
            }
            if (total < 1024) throw new IOException("下载内容过小（" + total + " 字节）");
            // 成功：记录该源速度，下次优先选快源
            long cost = System.currentTimeMillis() - startedAt;
            if (cost > 0) recordSpeed(app, u, total * 1000 / cost);
            out.flush();
            out.close();
            out = null;
            in.close();
            in = null;
            conn.disconnect();
            JSONObject installed = installFromFile(app, tmp, name);
            try { installed.put("source", "download"); installed.put("url", u); } catch (Exception ignored) { }
            return installed;
        } catch (IOException e) {
            throw e;
        } catch (Throwable t) {
            throw new IOException("下载内核失败：" + shortError(t));
        } finally {
            try { if (out != null) out.close(); } catch (Exception ignored) { }
            try { if (in != null) in.close(); } catch (Exception ignored) { }
            if (tmp.exists()) tmp.delete();
        }
    }

    // ------------------------------------------------------------ 选择/激活/回退

    /** 将某个已安装内核设为下次启动启用（写入 approved）。 */
    public static boolean activate(Context context, String id) throws IOException {
        Context app = context.getApplicationContext();
        File apk = new File(kernelsDir(app), safeId(id) + ".apk");
        if (!apk.exists()) throw new IOException("内核不存在：" + id);
        PackageInfo pi = null;
        try { pi = app.getPackageManager().getPackageArchiveInfo(apk.getAbsolutePath(), 0); } catch (Throwable ignored) { }
        if (pi == null) throw new IOException("内核 APK 无法解析");
        String pkg = pi.packageName == null ? "" : pi.packageName;
        String ver = pi.versionName == null ? "" : pi.versionName;
        if (!isWebViewProviderPackage(pkg)) throw new IOException("不是 WebView 内核包：" + pkg);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && pi.applicationInfo != null
                && pi.applicationInfo.minSdkVersion > Build.VERSION.SDK_INT) {
            throw new IOException("该内核要求 Android API " + pi.applicationInfo.minSdkVersion + "，当前设备为 API " + Build.VERSION.SDK_INT);
        }
        prefs(app).edit()
                .putString(KEY_APPROVED, safeId(id))
                .putString(KEY_APPROVED_PKG, pkg)
                .putString(KEY_APPROVED_VER, ver)
                .apply();
        return true;
    }

    /** 清除外部内核设置，下次启动使用系统 WebView。 */
    public static void clearActive(Context context) {
        prefs(context.getApplicationContext()).edit()
                .remove(KEY_APPROVED).remove(KEY_APPROVED_PKG).remove(KEY_APPROVED_VER)
                .remove(KEY_ACTIVE).remove(KEY_ACTIVE_PKG).remove(KEY_ACTIVE_VER)
                .apply();
    }

    /**
     * 卸载一个本地内核：删除 APK 与沙盒缓存；若该内核是当前已生效（active）的，
     * 拒绝删除并提示先切换回系统内核；若是已选待生效（approved）的，删除时一并清除选择。
     */
    public static void deleteKernel(Context context, String id) throws IOException {
        Context app = context.getApplicationContext();
        String sid = safeId(id);
        SharedPreferences sp = prefs(app);
        String activeId = sp.getString(KEY_ACTIVE, "");
        if (sid.equals(activeId)) {
            throw new IOException("该内核正在使用中，请先恢复系统内核并重启应用后再卸载");
        }
        try { deleteSandboxCache(app, sid); } catch (Throwable ignored) { }
        File apk = new File(kernelsDir(app), sid + ".apk");
        if (!apk.exists()) throw new IOException("内核不存在：" + id);
        if (!apk.delete()) throw new IOException("删除内核文件失败：" + id);
        if (sid.equals(sp.getString(KEY_APPROVED, ""))) clearActive(app);
        logKernel("uninstall-ok", "", "已卸载内核：" + id);
    }

    /**
     * 清理内核在 WebViewUpgrade 沙盒中的缓存副本（getDir("package_webview")/<md5(identifier)>）。
     * identifier 与 {@link com.norman.webviewup.lib.source.UpgradeFileSource} 一致：
     * 源 APK 的 path_lastModified_length。
     */
    private static void deleteSandboxCache(Context app, String id) throws Exception {
        File apk = new File(kernelsDir(app), id + ".apk");
        String identifier = apk.getPath() + "_" + apk.lastModified() + "_" + apk.length();
        String md5 = com.norman.webviewup.lib.util.FileUtils.md5(identifier);
        File dir = new File(app.getDir("package_webview", Context.MODE_PRIVATE), md5);
        if (dir.exists()) com.norman.webviewup.lib.util.FileUtils.delete(dir);
        // 同步清除 UpgradePathSource 里该 archiveKey 的成功标记
        SharedPreferences sp = app.getSharedPreferences("UPGRADE_PATH_SOURCE", Context.MODE_PRIVATE);
        sp.edit().remove(identifier).apply();
    }

    // ------------------------------------------------------------ 索引列表

    /** 读取内置/远程内核索引并筛出当前设备可用条目。直连失败时按内置加速源依次重试。 */
    public static JSONArray listCatalog(Context context) throws IOException {
        Context app = context.getApplicationContext();
        File cache = new File(app.getCacheDir(), CACHE_INDEX);
        String text = null;
        try {
            if (cache.exists()) text = readText(cache);
        } catch (Exception ignored) { }
        if (text == null || text.isEmpty() || text.trim().startsWith("<")) {
            StringBuilder errors = new StringBuilder();
            for (String cand : buildCandidates(app, INDEX_URL, KEY_INDEX_SOURCE)) {
                try {
                    HttpFetcher.Fetched f = HttpFetcher.fetchBytes(cand, null, 8000, 15000, 4L * 1024 * 1024);
                    String t = new String(f.data, "UTF-8");
                    if (t == null || t.trim().isEmpty() || t.trim().startsWith("<")) {
                        throw new IOException("返回内容不是内核索引");
                    }
                    text = t;
                    prefs(app).edit().putString(KEY_INDEX_SOURCE, cand).apply();
                    try {
                        FileOutputStream fos = new FileOutputStream(cache);
                        fos.write(f.data);
                        fos.close();
                    } catch (Exception ignored) { }
                    break;
                } catch (Exception e) {
                    String err = hostOf(cand) + ": " + shortError(e);
                    logKernel("index-source-failed", "index-failed", "内核索引源失败：" + err);
                    if (errors.length() > 0) errors.append("；");
                    errors.append(err);
                }
            }
            if (text == null) {
                logKernel("index-failed", "index-failed", "无法获取内核索引（" + errors + "）");
                throw new IOException("无法获取内核索引（" + errors + "）");
            }
        }
        JSONObject root;
        try {
            root = new JSONObject(text);
        } catch (Exception e) {
            throw new IOException("内核索引格式错误：" + shortError(e));
        }
        return filterCatalog(root);
    }

    private static JSONArray filterCatalog(JSONObject root) throws IOException {
        JSONArray out = new JSONArray();
        String abi = archOf();
        int sdk = Build.VERSION.SDK_INT;
        boolean is64 = Build.SUPPORTED_64_BIT_ABIS != null && Build.SUPPORTED_64_BIT_ABIS.length > 0;
        String wantArch = is64 ? "arm64" : "arm32";
        JSONArray vendors = root.optJSONArray("vendors");
        if (vendors == null) return out;
        // 先收纯架构包（体积小），再收 arm32+64 多架构包
        for (int pass = 0; pass < 2; pass++) {
            for (int i = 0; i < vendors.length(); i++) {
                JSONObject v = vendors.optJSONObject(i);
                if (v == null) continue;
                String vendor = v.optString("vendor", "");
                String name = v.optString("name", vendor);
                String pkg = "";
                JSONArray pn = v.optJSONArray("package_names");
                if (pn != null && pn.length() > 0) pkg = pn.optString(0, "");
                JSONArray pkgs = v.optJSONArray("packages");
                if (pkgs == null) continue;
                for (int j = 0; j < pkgs.length(); j++) {
                    JSONObject p = pkgs.optJSONObject(j);
                    if (p == null) continue;
                    String arch = p.optString("arch", "");
                    boolean multi = arch.indexOf('+') >= 0;
                    if (pass == 0 ? !wantArch.equals(arch)
                            : !(multi && archMatches(arch, wantArch))) continue;
                    int minApi = p.optInt("min_api", 0);
                    if (minApi > sdk) continue;
                    String version = p.optString("version", "");
                    String url = p.optString("url", "");
                    if (version.isEmpty() || url.isEmpty()) continue;
                    JSONObject o = new JSONObject();
                    try {
                        o.put("id", safeId(pkg + "_" + version));
                        o.put("name", name);
                        o.put("vendor", vendor);
                        o.put("package", pkg);
                        o.put("version", version);
                        o.put("minApi", minApi);
                        o.put("arch", arch);
                        o.put("url", url);
                        o.put("source", "remote");
                    } catch (Exception ignored) { }
                    out.put(o);
                }
            }
        }
        return out;
    }

    /** “arm32+64”这类多架构标记是否包含目标架构。 */
    private static boolean archMatches(String arch, String want) {
        String[] parts = arch.split("\\+");
        for (String t : parts) {
            if (want.equals(t.trim())) return true;
        }
        return false;
    }

    // ------------------------------------------------------------ 状态

    public static JSONObject state(Context context) {
        Context app = context.getApplicationContext();
        JSONObject out = new JSONObject();
        try {
            SharedPreferences sp = prefs(app);
            String approvedId = sp.getString(KEY_APPROVED, "");
            String activeId = sp.getString(KEY_ACTIVE, "");
            // 已选外部内核但本次进程尚未完成替换时，不要探测系统 provider：
            // WebView.getCurrentWebViewPackage 会提前锁定 provider，导致正在准备的替换失败
            boolean probeSystemSafe = approvedId == null || approvedId.isEmpty()
                    || WebViewUpgrade.isCompleted() || WebViewUpgrade.isFailed();
            PackageInfo current = null;
            if (probeSystemSafe) {
                try { current = WebView.getCurrentWebViewPackage(); } catch (Throwable ignored) { }
            }
            out.put("systemPackage", current == null ? "" : current.packageName);
            out.put("systemVersion", current == null || current.versionName == null ? "" : current.versionName);
            String upPkg = "";
            String upVer = "";
            try {
                upPkg = WebViewUpgrade.getUpgradeWebViewPackageName();
                upVer = WebViewUpgrade.getUpgradeWebViewVersion();
            } catch (Throwable ignored) { }
            out.put("upgradePackage", upPkg == null ? "" : upPkg);
            out.put("upgradeVersion", upVer == null ? "" : upVer);
            out.put("upgradeCompleted", WebViewUpgrade.isCompleted());
            out.put("upgradeFailed", WebViewUpgrade.isFailed());
            out.put("upgradeProcessing", WebViewUpgrade.isProcessing());
            out.put("approvedId", approvedId == null ? "" : approvedId);
            out.put("approvedPackage", sp.getString(KEY_APPROVED_PKG, ""));
            out.put("approvedVersion", sp.getString(KEY_APPROVED_VER, ""));
            out.put("activeId", activeId == null ? "" : activeId);
            out.put("activePackage", sp.getString(KEY_ACTIVE_PKG, ""));
            out.put("activeVersion", sp.getString(KEY_ACTIVE_VER, ""));
            out.put("lastApplyMessage", lastApplyMessage);
            out.put("lastApplyError", lastApplyError);
            out.put("restartRequired", !approvedId.isEmpty() && !approvedId.equals(activeId));
            out.put("abi", archOf());
            out.put("sdkInt", Build.VERSION.SDK_INT);
            out.put("is64Bit", Build.SUPPORTED_64_BIT_ABIS != null && Build.SUPPORTED_64_BIT_ABIS.length > 0);
            out.put("downloading", sDlActive);
            out.put("downloadingId", sDlId == null ? "" : sDlId);
            out.put("downloadingLabel", sDlLabel == null ? "" : sDlLabel);
            out.put("downloadRead", sDlRead);
            out.put("downloadTotal", sDlTotal);
            out.put("lastDownload", sLastDownload);
            JSONArray local = new JSONArray();
            File dir = kernelsDir(app);
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    String fn = f.getName();
                    if (!fn.endsWith(".apk")) continue;
                    String id = fn.substring(0, fn.length() - 4);
                    JSONObject item = new JSONObject();
                    item.put("id", id);
                    item.put("name", id);
                    try {
                        PackageInfo pi = app.getPackageManager().getPackageArchiveInfo(f.getAbsolutePath(), 0);
                        if (pi != null) {
                            item.put("package", pi.packageName == null ? "" : pi.packageName);
                            item.put("version", pi.versionName == null ? "" : pi.versionName);
                            item.put("minApi", Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && pi.applicationInfo != null ? pi.applicationInfo.minSdkVersion : 0);
                        }
                    } catch (Throwable ignored) { }
                    item.put("arch", archOf());
                    item.put("size", f.length());
                    item.put("installed", true);
                    item.put("approved", id.equals(approvedId));
                    item.put("active", id.equals(activeId));
                    item.put("path", f.getAbsolutePath());
                    local.put(item);
                }
            }
            out.put("installed", local);
        } catch (Exception ignored) { }
        return out;
    }

    // ------------------------------------------------------------ 重启

    /** 冷启动应用进程，使内核切换生效。 */
    public static void restartApp(Context context) {
        Context app = context.getApplicationContext();
        ActivityManager am = (ActivityManager) app.getSystemService(Context.ACTIVITY_SERVICE);
        if (am != null) {
            try { am.killBackgroundProcesses(app.getPackageName()); } catch (Throwable ignored) { }
        }
        Intent intent = app.getPackageManager().getLaunchIntentForPackage(app.getPackageName());
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            app.startActivity(intent);
        }
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() {
                try { System.exit(0); } catch (Throwable ignored) { }
            }
        }, 150);
    }

    // ------------------------------------------------------------ 工具

    public static boolean isWebViewProviderPackage(String pkg) {
        if (pkg == null) return false;
        return pkg.equals("com.android.webview")
                || pkg.equals("com.google.android.webview")
                || pkg.equals("com.android.chrome")
                || pkg.equals("com.amazon.webview.chromium");
    }

    private static String archOf() {
        boolean is64 = Build.SUPPORTED_64_BIT_ABIS != null && Build.SUPPORTED_64_BIT_ABIS.length > 0;
        if (is64) return "arm64";
        return "arm32";
    }

    private static String safeId(String raw) {
        StringBuilder sb = new StringBuilder();
        if (raw != null) {
            for (int i = 0; i < raw.length(); i++) {
                char c = raw.charAt(i);
                if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.') sb.append(c);
                else sb.append('_');
            }
        }
        String s = sb.toString();
        if (s.length() > 120) s = s.substring(0, 120);
        return s.isEmpty() ? "kernel" : s;
    }

    private static void copyFile(File from, File to) throws IOException {
        InputStream in = null;
        FileOutputStream out = null;
        try {
            in = new java.io.FileInputStream(from);
            out = new FileOutputStream(to);
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
        } finally {
            try { if (in != null) in.close(); } catch (Exception ignored) { }
            try { if (out != null) out.close(); } catch (Exception ignored) { }
        }
    }

    private static String readText(File f) throws IOException {
        java.io.FileInputStream in = new java.io.FileInputStream(f);
        try {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), "UTF-8");
        } finally {
            try { in.close(); } catch (Exception ignored) { }
        }
    }
}
