package com.android.tvremoteime.browser;

import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.webkit.WebSettings;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

/** 调试页内核探测：读取设备 WebView 版本、候选包与可切换方案。 */
public final class KernelProbe {
    private KernelProbe() { }

    private static final String[][] CANDIDATE_PACKAGES = {
            {"com.google.android.webview", "Android System WebView (Google)"},
            {"com.android.webview", "Android System WebView (AOSP)"},
            {"com.android.chrome", "Chrome"},
            {"com.vasthread.webviewtv.v2", "WebViewTV"},
            {"com.tcl.browser", "TCL 浏览器"},
            {"com.tencent.mtt", "QQ 浏览器"},
            {"com.android.browser", "系统浏览器"}
    };

    public static JSONObject probe(Context context) {
        JSONObject out = new JSONObject();
        try {
            out.put("androidVersion", Build.VERSION.RELEASE);
            out.put("sdkInt", Build.VERSION.SDK_INT);
            out.put("abi", abiOf());
            boolean has32Or64 = (Build.SUPPORTED_64_BIT_ABIS != null && Build.SUPPORTED_64_BIT_ABIS.length > 0)
                    || (Build.SUPPORTED_32_BIT_ABIS != null && Build.SUPPORTED_32_BIT_ABIS.length > 0);
            out.put("is64Bit", Build.SUPPORTED_64_BIT_ABIS != null && Build.SUPPORTED_64_BIT_ABIS.length > 0);
            PackageInfo current = null;
            try { current = WebView.getCurrentWebViewPackage(); } catch (Exception ignored) { }
            out.put("webViewPackage", current == null ? "" : current.packageName);
            out.put("webViewVersion", current == null ? "" : (current.versionName == null ? "" : current.versionName));
            out.put("defaultUserAgent", WebSettings.getDefaultUserAgent(context));
            JSONArray packages = new JSONArray();
            PackageManager pm = context.getPackageManager();
            for (String[] cand : CANDIDATE_PACKAGES) {
                String pkg = cand[0];
                if (!isInstalled(pm, pkg)) continue;
                JSONObject p = new JSONObject();
                p.put("package", pkg);
                p.put("label", cand[1]);
                try {
                    PackageInfo pi = pm.getPackageInfo(pkg, 0);
                    p.put("version", pi.versionName == null ? "" : pi.versionName);
                    p.put("enabled", pi.applicationInfo == null || pi.applicationInfo.enabled);
                } catch (Exception ignored) { }
                p.put("isProvider", pkg.startsWith("com.android.webview") || pkg.startsWith("com.google.android.webview"));
                packages.put(p);
            }
            out.put("installedCandidates", packages);
            out.put("maxCandidates", maxWebViewVersion(pm));
            JSONArray plans = new JSONArray();
            plans.put(plan("system", "系统 WebView", current == null ? "" : current.packageName,
                    current == null ? "" : (current.versionName == null ? "" : current.versionName),
                    false, "当前内核，由系统更新决定，应用无法切换"));
            boolean hasUpgradePkg = isInstalled(pm, "com.google.android.webview") || isInstalled(pm, "com.google.android.trichromelibrary");
            plans.put(plan("webviewupgrade", "WebViewUpgrade 加载外部 WebView APK", "com.google.android.webview",
                    maxWebViewVersion(pm), hasUpgradePkg,
                    "接入 WebViewUpgrade 后可加载新版 armv7 WebView APK，进程首次创建 WebView 后锁定 provider，切换需重启应用"));
            plans.put(plan("geckoview", "内嵌 GeckoView", "org.mozilla.geckoview",
                    "", has32Or64,
                    "支持 Android 8+ 与 ARMv7，但 API 与 android.webkit 不同，需重写页面注入、插件桥、全屏与 DRM 适配，包体约 80-150MB"));
            plans.put(plan("cef", "内嵌 CEF (Cefrium)", "cefrium",
                    "", has32Or64,
                    "LGPL-3.0 商业封装，支持 armv7/arm64，每架构约 95MB，需接入原生绑定"));
            out.put("plans", plans);
            out.put("switchable", false);
            out.put("switchableReason", "当前仅系统 WebView 单内核，应用内没有可切换的第二个内核；需接入 WebViewUpgrade 或内嵌内核");
            out.put("recommendation", recommendationOf());
        } catch (Exception e) {
            try { out.put("error", String.valueOf(e)); } catch (Exception ignored) { }
        }
        return out;
    }

    private static String abiOf() {
        try {
            boolean has64 = Build.SUPPORTED_64_BIT_ABIS != null && Build.SUPPORTED_64_BIT_ABIS.length > 0;
            boolean has32 = Build.SUPPORTED_32_BIT_ABIS != null && Build.SUPPORTED_32_BIT_ABIS.length > 0;
            if (has64 && has32) return "arm64-v8a / armeabi-v7a";
            if (has64) return "arm64-v8a";
            if (has32) return "armeabi-v7a";
        } catch (Exception ignored) { }
        return "";
    }

    private static boolean isInstalled(PackageManager pm, String pkg) {
        try {
            ApplicationInfo info = pm.getApplicationInfo(pkg, 0);
            return info != null;
        } catch (Exception e) {
            return false;
        }
    }

    private static String maxWebViewVersion(PackageManager pm) {
        String best = "";
        for (String[] cand : CANDIDATE_PACKAGES) {
            if (!cand[0].contains("webview")) continue;
            try {
                PackageInfo pi = pm.getPackageInfo(cand[0], 0);
                String ver = pi.versionName == null ? "" : pi.versionName;
                if (compare(ver, best) > 0) best = ver;
            } catch (Exception ignored) { }
        }
        return best;
    }

    private static int compare(String a, String b) {
        if (a == null) a = "";
        if (b == null) b = "";
        String[] pa = a.split("\\.");
        String[] pb = b.split("\\.");
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            int va = i < pa.length ? parseIntSafe(pa[i]) : 0;
            int vb = i < pb.length ? parseIntSafe(pb[i]) : 0;
            if (va != vb) return va < vb ? -1 : 1;
        }
        return 0;
    }

    private static int parseIntSafe(String s) {
        try { return Integer.parseInt(s); } catch (Exception e) { return 0; }
    }

    private static JSONObject plan(String id, String title, String pkg, String version,
                                   boolean available, String desc) {
        JSONObject o = new JSONObject();
        try {
            o.put("id", id);
            o.put("title", title);
            o.put("package", pkg);
            o.put("version", version == null ? "" : version);
            o.put("available", available);
            o.put("desc", desc);
        } catch (Exception ignored) { }
        return o;
    }

    private static String recommendationOf() {
        return "可优先使用 WebViewUpgrade 加载新版 armv7 WebView APK（需重启应用后生效）；或内嵌 GeckoView/CEF，但需适配页面注入与插件桥";
    }
}
