package com.android.tvremoteime.browser;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.android.tvremoteime.http.HttpFetcher;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.net.URL;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 网页视频（电视端 WebView 浏览器，QuickJS 插件驱动）：
 * - 频道/分类来自 PluginStore 合并菜单（QuickJS 插件 categories/groups，支持动态 provider）
 * - 插件 JS 全部在 QuickJS-NG 执行（QuickJsRuntimeHost），不再注入插件 iframe/BOOTSTRAP
 * - Page Agent 只做可信 DOM/video/默认播放/全屏/事件桥（PageAgentScript）
 * - 抽屉三分区（清晰度 → 选集 → 频道）+ 一级分类/二级分组页签
 */
public class BrowserActivity extends Activity {

    private static final String TAG = "BrowserActivity";
    private static volatile WeakReference<BrowserActivity> activeActivity;
    private static final int REQ_DRAWER_BG = 0xF20B1118;
    private static final int REQ_DRAWER_HIGHLIGHT = 0xFF1E88E5;
    private static final int REQ_DRAWER_ACCENT = 0xFF63C7FF;
    private static final int REQ_DRAWER_SUB = 0xFFA9C0D4;
    private static final int REQ_DRAWER_DIVIDER = 0x334EA8E0;

    private static final int KERNEL_API_VERSION = 1;
    private static final int MAX_EPISODES = 500;
    private static final int MAX_QUALITIES = 50;
    private static final int MAX_EPISODE_NAME = 64;
    private static final int MAX_EPISODE_URL = 2048;
    private static final int MAX_STORAGE_PER_PLUGIN = 1024 * 1024;
    private static final int MAX_STORAGE_TOTAL = 16 * 1024 * 1024;
    private static final int MAX_LOG_RING = 200;
    private static final int MAX_REQUEST_CONCURRENCY = 4;
    private static final int MAX_REQUEST_PER_MIN = 30;
    private static final String PLUGIN_ID_PATTERN = "^[a-z0-9][a-z0-9._-]{0,63}$";

    private static final Set<String> ALLOWED_METHODS = new HashSet<>(Arrays.asList(
            "GET", "HEAD", "POST", "PUT", "DELETE", "PATCH"));
    private static final Set<String> BLOCKED_HEADERS = new HashSet<>(Arrays.asList(
            "host", "content-length", "connection", "upgrade", "transfer-encoding", "cookie"));

    private static final Set<String> MULTI_TLDS = new HashSet<>(Arrays.asList(
            "co.uk", "org.uk", "ac.uk", "gov.uk", "mil.uk", "net.uk", "sch.uk", "ltd.uk", "plc.uk",
            "com.cn", "net.cn", "org.cn", "gov.cn", "edu.cn", "ac.cn",
            "com.hk", "net.hk", "org.hk", "edu.hk", "gov.hk", "idv.hk",
            "com.tw", "net.tw", "org.tw", "edu.tw", "gov.tw", "idv.tw",
            "com.sg", "net.sg", "org.sg", "edu.sg", "gov.sg", "per.sg",
            "com.jp", "net.jp", "org.jp", "ac.jp", "go.jp", "co.jp", "ne.jp", "or.jp",
            "co.kr", "ne.kr", "or.kr", "re.kr", "pe.kr", "go.kr",
            "com.au", "net.au", "org.au", "edu.au", "gov.au", "id.au",
            "co.nz", "net.nz", "org.nz", "govt.nz", "ac.nz", "school.nz",
            "com.br", "net.br", "org.br", "gov.br", "edu.br",
            "com.mx", "net.mx", "org.mx", "gob.mx", "edu.mx",
            "co.in", "net.in", "org.in", "firm.in", "gen.in", "ind.in", "ac.in", "edu.in", "res.in", "gov.in", "nic.in",
            "co.za", "net.za", "org.za", "web.za", "gov.za", "ac.za",
            "com.ar", "net.ar", "org.ar", "gob.ar", "edu.ar",
            "com.tr", "net.tr", "org.tr", "gov.tr", "edu.tr",
            "com.ru", "net.ru", "org.ru", "pp.ru",
            "com.ua", "net.ua", "org.ua", "gov.ua", "edu.ua",
            "com.vn", "net.vn", "org.vn", "gov.vn", "edu.vn",
            "com.my", "net.my", "org.my", "edu.my", "gov.my",
            "com.ph", "net.ph", "org.ph", "gov.ph", "edu.ph",
            "com.pk", "net.pk", "org.pk", "gov.pk", "edu.pk",
            "com.co", "net.co", "org.co", "edu.co", "gov.co", "nom.co",
            "com.pe", "net.pe", "org.pe", "gob.pe", "edu.pe",
            "com.ve", "net.ve", "org.ve", "gob.ve", "edu.ve",
            "com.ec", "net.ec", "org.ec", "gob.ec", "edu.ec",
            "com.do", "net.do", "org.do", "gob.do", "edu.do",
            "com.py", "net.py", "org.py", "gov.py", "edu.py",
            "com.uy", "net.uy", "org.uy", "gub.uy", "edu.uy",
            "com.bo", "net.bo", "org.bo", "gob.bo", "edu.bo",
            "com.gt", "net.gt", "org.gt", "gob.gt", "edu.gt",
            "com.sv", "edu.sv", "gob.sv", "org.sv", "red.sv",
            "com.ni", "net.ni", "org.ni", "gob.ni", "edu.ni", "co.ni",
            "com.pa", "net.pa", "org.pa", "gob.pa", "edu.pa", "sld.pa",
            "com.cr", "net.cr", "org.cr", "gob.cr", "edu.cr", "ac.cr",
            "com.hn", "net.hn", "org.hn", "gob.hn", "edu.hn",
            "pages.dev", "vercel.app", "netlify.app", "github.io", "gitlab.io",
            "bitbucket.io", "appspot.com", "blogspot.com", "herokuapp.com",
            "azurewebsites.net", "cloudfront.net", "firebaseapp.com", "web.app",
            "workers.dev", "readthedocs.io", "r2.dev", "trycloudflare.com",
            "ngrok.io", "nip.io"));

    private FrameLayout root;
    private FrameLayout webContainer;
    private FrameLayout customViewContainer;
    private FrameLayout drawerOverlay;
    private WebView webView;
    private LinearLayout drawer;
    private LinearLayout drawerContextBar;
    private LinearLayout drawerList;
    private ScrollView drawerScroll;
    private LinearLayout playerHud;
    private TextView hudTitle;
    private TextView hudQualityText;
    private TextView hudTime;
    private TextView hudDuration;
    private ProgressBar hudProgress;
    private LinearLayout hudQualityRow;
    private TextView hudHint;
    private boolean hudQualityFocused = false;
    private String resolvedItemId = "";
    private String resolvedEpisodeId = "";
    private String resolvedQualityId = "";
    private String resolvedTitle = "";
    private LinearLayout episodeSheet;
    private TextView episodeSheetTitle;
    private TextView episodeSheetMeta;
    private ScrollView episodeScroll;
    private GridLayout episodeGrid;
    private final List<View> episodeViews = new ArrayList<>();

    private final List<ChannelItem> drawerItems = new ArrayList<>();
    private final List<View> drawerViews = new ArrayList<>();
    private final List<DrawerRow> drawerRows = new ArrayList<>();
    private final Map<String, String> categoryNames = new HashMap<>();
    /** 抽屉页签：一级分类 / 当前分类下的二级分组。 */
    private final List<String> drawerCategoryTags = new ArrayList<>();
    private final List<String> drawerCategoryLabels = new ArrayList<>();
    private final List<String> drawerGroups = new ArrayList<>();
    private int drawerCategoryIndex = 0;
    private int drawerGroupIndex = 0;
    private boolean drawerResetGroupOnBuild = false;

    private String currentUrl = "";
    private String currentName = "";
    private boolean autoNext = true;
    private String uaMode = "mobile";
    private volatile String previousPageUrl = "";
    private volatile String currentPageUrl = "";

    private boolean drawerOpen = false;
    private int drawerSelected = -1;
    private int drawerFocusZone = 0; // 0=list 1=category tabs 2=group tabs
    private int pendingDrawerFocusZone = 0;
    private boolean hudOpen = false;
    private boolean episodeSheetOpen = false;
    private int episodeSelectedIndex = -1;
    private final Runnable hudRefreshRunnable = new Runnable() {
        @Override public void run() {
            if (!hudOpen) return;
            refreshVideoHud();
            if (root != null) root.postDelayed(this, 1000);
        }
    };
    private static final long OVERLAY_AUTO_HIDE_MS = 10000;
    /** UA 里 Chrome 版本下限：内核版本低于此时伪装到该版本，避免被站点判定“浏览器版本太低”。 */
    private static final String MIN_UA_CHROME_VERSION = "131.0.0.0";
    private static final int MIN_UA_CHROME_MAJOR = 131;
    private static final String HUD_HINT_NORMAL = "←→ 快退/快进 · OK 播放/暂停 · ↑ 选集 · ↓ 清晰度 · BACK 收起";
    private static final String HUD_HINT_QUALITY = "清晰度选择：←→ 切换 · OK/↓/BACK 返回 · ↑ 选集";
    private final Runnable overlayAutoHideRunnable = new Runnable() {
        @Override public void run() {
            if (episodeSheetOpen) closeEpisodeSheet();
            else if (hudOpen) closeHud();
        }
    };

    private volatile PluginStore pluginStore;
    private volatile JSONArray pluginRuntime = new JSONArray();
    private volatile Map<String, Set<String>> pluginDomains = new HashMap<>();
    private volatile String currentPluginId = "";
    private volatile long pageStartAt = 0;
    private final PageHeaderStore pageHeaderStore = new PageHeaderStore();
    private volatile ChannelItem currentChannel;
    private volatile boolean pageReady = false;
    // 加载看门狗：loadUrl 后迟迟未触发 onPageStarted（渲染进程已失效）时自动重建一次
    private int loadWatchdogSeq = 0;
    private int pendingLoadSeq = -1;
    private boolean rebuildingForLoad = false;
    private volatile boolean popupBusy = false;
    private volatile String lastPopupKey = "";
    private volatile long lastPopupAt = 0;
    private volatile int pageEpoch = 0;
    private volatile QuickJsRuntimeHost qjsHost;
    private volatile PageAgentBridge pageBridge;
    private final Map<String, PendingPageCall> pendingPageCalls = new java.util.concurrent.ConcurrentHashMap<>();
    private final AtomicInteger pageCallSeq = new AtomicInteger(1);
    private static final class PendingPageCall {
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        volatile boolean ok;
        volatile String payload;
    }

    private final List<HistoryEntry> historyStack = new ArrayList<>();

    /** 抽屉上报数据（绑定 navEpoch；整页导航/切换插件时清空）。 */
    private final List<JSONObject> episodes = new ArrayList<>();
    private final List<String> qualities = new ArrayList<>();
    private int currentQualityIndex = -1;
    private int episodesEpoch = -1;
    private int qualitiesEpoch = -1;
    private int episodesPullEpoch = -1;
    private int qualitiesPullEpoch = -1;
    private volatile int navEpoch = 0;

    /** 原生侧登记的插件 iframe 实例 id（单实例：当前页面唯一插件）。 */
    private final Set<String> registeredInstances = Collections.synchronizedSet(new HashSet<String>());
    private volatile String activeInstanceId = "";
    private volatile String activeInstancePluginId = "";

    /** 插件调试日志环形缓冲（≤200 条）。 */
    private final ArrayDeque<String> pluginLogs = new ArrayDeque<>();
    private final Object storageLock = new Object();
    private final RequestQuota requestQuota = new RequestQuota();

    private boolean loginMode = false;
    private WebChromeClient.CustomViewCallback customViewCallback;
    private boolean isFullscreenCustom = false;
    /** BACK 键异步退出全屏探测：超时或页面无响应时仍必须能退出，不能一直吞掉返回键。 */
    private boolean backPending = false;
    private int backProbeSeq = 0;
    private Runnable backProbeTimeout;

    private static final class ChannelItem {
        String name;
        String url;
        String loginUrl;
        String selector;
        String tag;
        String groupName;
        String category = "";
        String pluginId = "";
        String site = "";
    }

    private static final class HistoryEntry {
        final String url;
        final String pluginId;
        HistoryEntry(String url, String pluginId) {
            this.url = url == null ? "" : url;
            this.pluginId = pluginId == null ? "" : pluginId;
        }
    }

    private static final class DrawerRow {
        static final int TYPE_HEADER = 0;
        static final int TYPE_QUALITY = 1;
        static final int TYPE_EPISODE = 2;
        static final int TYPE_CHANNEL = 3;
        static final int TYPE_CAT_TAB = 4;
        static final int TYPE_GROUP_TAB = 5;
        final int type;
        final String title;
        final String name;
        final int index;
        final String url;
        final String pluginId;
        final JSONObject episode;
        DrawerRow(int type, String title, String name, int index, String url, String pluginId, JSONObject episode) {
            this.type = type;
            this.title = title == null ? "" : title;
            this.name = name == null ? "" : name;
            this.index = index;
            this.url = url == null ? "" : url;
            this.pluginId = pluginId == null ? "" : pluginId;
            this.episode = episode;
        }
        static DrawerRow header(String title) {
            return new DrawerRow(TYPE_HEADER, title, "", -1, "", "", null);
        }
        static DrawerRow quality(int index, String name) {
            return new DrawerRow(TYPE_QUALITY, "", name, index, "", "", null);
        }
        static DrawerRow episode(int index, String name, String url, JSONObject raw) {
            return new DrawerRow(TYPE_EPISODE, "", name, index, url, "", raw);
        }
        static DrawerRow channel(int index, String name, String url, String pluginId) {
            return new DrawerRow(TYPE_CHANNEL, "", name, index, url, pluginId, null);
        }
        static DrawerRow catTab(int index, String name) {
            return new DrawerRow(TYPE_CAT_TAB, "", name, index, "", "", null);
        }
        static DrawerRow groupTab(int index, String name) {
            return new DrawerRow(TYPE_GROUP_TAB, "", name, index, "", "", null);
        }
    }

    /** 请求并发 ≤4 且每插件 ≤30 次/分钟（仅经内核 postMessage 桥的带 id 路径）。 */
    private static final class RequestQuota {
        private final AtomicInteger inflight = new AtomicInteger(0);
        private final Map<String, ArrayDeque<Long>> perPlugin = new HashMap<>();
        synchronized boolean enter(String pluginId) {
            if (inflight.get() >= MAX_REQUEST_CONCURRENCY) return false;
            long now = System.currentTimeMillis();
            ArrayDeque<Long> q = perPlugin.get(pluginId);
            if (q == null) {
                q = new ArrayDeque<>();
                perPlugin.put(pluginId, q);
            }
            while (!q.isEmpty() && now - q.peekFirst() > 60000L) q.pollFirst();
            if (q.size() >= MAX_REQUEST_PER_MIN) return false;
            q.addLast(now);
            inflight.incrementAndGet();
            return true;
        }
        synchronized void exit() {
            inflight.decrementAndGet();
        }
    }

    /** 由 JS 调用的原生触摸桥：对页面全屏按钮执行真实触摸（授予 user activation）。 */
    private final class NativePageBridge {
        @JavascriptInterface
        public void result(String callId, boolean ok, String payloadJson) {
            if (callId == null) return;
            PendingPageCall p = pendingPageCalls.remove(callId);
            if (p == null) return;
            p.ok = ok;
            p.payload = payloadJson;
            p.latch.countDown();
        }
        @JavascriptInterface
        public void event(String eventJson) {
            handlePageEvent(eventJson);
        }
        @JavascriptInterface
        public boolean tapAt(final int xCss, final int yCss) {
            final CountDownLatch latch = new CountDownLatch(1);
            final boolean[] ok = {false};
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    ok[0] = dispatchTrustedTap(xCss, yCss);
                    latch.countDown();
                }
            });
            try { latch.await(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            return ok[0];
        }
        @JavascriptInterface
        public boolean openEpisode(String epJson) {
            try {
                JSONObject ep = new JSONObject(epJson == null ? "{}" : epJson);
                closePlayerOverlays();
                invokeCapability("playEpisode", "[" + ep.toString() + "]");
                return true;
            } catch (Exception e) { return false; }
        }
        @JavascriptInterface
        public boolean openQuality(String qJson) {
            try {
                JSONObject q = new JSONObject(qJson == null ? "{}" : qJson);
                int idx = -1;
                for (int i = 0; i < qualities.size(); i++) {
                    if (qualities.get(i).equals(q.optString("name", ""))) { idx = i; break; }
                }
                if (idx >= 0) selectQuality(idx);
                return idx >= 0;
            } catch (Exception e) { return false; }
        }
    }

    private final class PageBridgeImpl implements PageAgentBridge {
        @Override public JSONObject pageEnv() {
            JSONObject env = new JSONObject();
            try {
                env.put("pageUrl", sanitizeForEnv(currentPageUrl.isEmpty() ? currentUrl : currentPageUrl));
                env.put("prevUrl", sanitizeForEnv(previousPageUrl));
                env.put("host", hostOfUrl(currentPageUrl.isEmpty() ? currentUrl : currentPageUrl));
                ChannelItem ch = currentChannel;
                JSONObject c = new JSONObject();
                if (ch != null) {
                    c.put("name", ch.name == null ? "" : ch.name);
                    c.put("url", ch.url == null ? "" : ch.url);
                    c.put("category", ch.category == null ? "" : ch.category);
                    c.put("site", ch.site == null ? "" : ch.site);
                    c.put("loginUrl", ch.loginUrl == null ? "" : ch.loginUrl);
                    env.put("channelKey", currentPluginId + ":" + stripTrailingSlash(ch.url));
                } else {
                    env.put("channelKey", currentPluginId + ":" + stripTrailingSlash(currentUrl));
                }
                env.put("channel", ch == null ? JSONObject.NULL : c);
                env.put("uaMode", uaMode);
                env.put("userAgent", currentUserAgent());
            } catch (JSONException ignored) { }
            return env;
        }
        private String sanitizeForEnv(String url) {
            if (url == null) return "";
            try {
                java.net.URL u = new java.net.URL(url);
                String h = u.getHost();
                if (hostDeclared(currentPluginId, h)) return url;
                return u.getProtocol() + "://" + h + "/";
            } catch (Exception e) { return ""; }
        }
        @Override public JSONObject callPage(final String op, final JSONObject args) throws Exception {
            if (!pageReady || webView == null) {
                JSONObject err = new JSONObject(); err.put("ok", false); err.put("code", "page-not-ready"); err.put("message", "页面未就绪"); return err;
            }
            if ("navigate".equals(op)) {
                String url = args.optString("url", "");
                if (!(url.startsWith("http://") || url.startsWith("https://"))) {
                    JSONObject err = new JSONObject(); err.put("ok", false); err.put("code", "invalid-url"); err.put("message", "仅支持 http/https"); return err;
                }
                if (!isDeclaredDomain(currentPluginId, url)) {
                    JSONObject err = new JSONObject(); err.put("ok", false); err.put("code", "out-of-scope"); err.put("message", "目标不在声明域内"); return err;
                }
                runOnUiThread(new Runnable() { @Override public void run() { if (isFullscreenCustom) exitCustomFullscreen(); openUrl(url, true, currentPluginId); } });
                JSONObject ok = new JSONObject(); ok.put("ok", true); ok.put("result", true); return ok;
            }
            if ("episodes.set".equals(op)) return handlePageEpisodes(args);
            if ("qualities.set".equals(op)) return handlePageQualities(args);
            final String callId = "pg" + pageCallSeq.getAndIncrement();
            final PendingPageCall pc = new PendingPageCall();
            pendingPageCalls.put(callId, pc);
            final String opLocal = op;
            final String argsStr = args == null ? "{}" : args.toString();
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    if (webView == null) { pendingPageCalls.remove(callId); pc.latch.countDown(); return; }
                    try {
                        String js = "window.__tvPageAgent&&window.__tvPageAgent.call(" + JSONObject.quote(callId) + ","
                                + JSONObject.quote(opLocal) + "," + JSONObject.quote(argsStr) + ")";
                        webView.evaluateJavascript(js, null);
                    } catch (Exception e) {
                        pendingPageCalls.remove(callId); pc.latch.countDown();
                    }
                }
            });
            if (!pc.latch.await(35, java.util.concurrent.TimeUnit.SECONDS)) {
                pendingPageCalls.remove(callId);
                JSONObject err = new JSONObject(); err.put("ok", false); err.put("code", "tool-timeout"); err.put("message", "页面操作超时"); return err;
            }
            if (pc.payload == null) {
                JSONObject err = new JSONObject(); err.put("ok", false); err.put("code", "page-error"); err.put("message", "页面无响应"); return err;
            }
            JSONObject out = new JSONObject();
            if (pc.ok) { out.put("ok", true); out.put("result", new org.json.JSONTokener(pc.payload).nextValue()); }
            else {
                JSONObject e = new JSONObject(pc.payload);
                out.put("ok", false); out.put("code", e.optString("code", "page-error")); out.put("message", e.optString("message", ""));
            }
            return out;
        }
        @Override public boolean isPageReady() { return pageReady && webView != null; }
        @Override public String currentPluginId() { return currentPluginId; }
        @Override public String pageHeader(String url, String name) { return pageHeaderStore.get(url, name); }
        @Override public boolean tapAt(final float x, final float y) {
            final CountDownLatch latch = new CountDownLatch(1);
            final boolean[] ok = {false};
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    ok[0] = dispatchTrustedTap((int) x, (int) y);
                    latch.countDown();
                }
            });
            try { latch.await(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            return ok[0];
        }
        @Override public void setVideoOverride(final String rawJson) {
            if (webView == null || TextUtils.isEmpty(rawJson)) return;
            final String safe = rawJson.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        if (webView != null) {
                            webView.evaluateJavascript("window.__tvPageAgent&&window.__tvPageAgent.setVideo(" + safe + ")", null);
                        }
                    } catch (Exception ignored) { }
                }
            });
        }
    }

    /** 调试页手动强制结束当前 WebView 页面；无活动页面时返回 false。 */
    public static boolean forceFinishActive() {
        WeakReference<BrowserActivity> ref = activeActivity;
        final BrowserActivity a = ref == null ? null : ref.get();
        if (a == null || a.isFinishing() || a.isDestroyed()) return false;
        a.runOnUiThread(new Runnable() {
            @Override public void run() {
                try {
                    a.pageReady = false;
                    if (a.qjsHost != null) a.qjsHost.clearPageBridge(a.pageBridge);
                    a.pageHeaderStore.clear();
                    a.destroyWebViewNow();
                    DebugLogStore.getInstance().add("browser", "webview", "webview", "force-stop", "manual",
                            "调试页强制结束 WebView：" + (a.currentUrl == null ? "" : a.currentUrl), "", "");
                } catch (Exception ignored) { }
                try { a.finish(); } catch (Exception ignored) { }
            }
        });
        return true;
    }

    /** 在当前活动 WebView 中异步检测 EME/Widevine 支持；无活动页面或超时返回错误说明。 */
    public static JSONObject probeWebViewDrm(long timeoutMs) {
        JSONObject out = new JSONObject();
        WeakReference<BrowserActivity> ref = activeActivity;
        final BrowserActivity a = ref == null ? null : ref.get();
        if (a == null || a.isFinishing() || a.isDestroyed()) {
            try {
                out.put("available", false);
                out.put("message", "当前没有打开的网页视频页面，请先在电视打开任意网页后重试");
            } catch (JSONException ignored) { }
            return out;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final String[] raw = new String[1];
        final String js = "(function(){try{"
                + "if(window.__tvDrmProbeRunning)return 'running';"
                + "window.__tvDrmProbeRunning=true;window.__tvDrmProbeResult=null;"
                + "var o={userAgent:navigator.userAgent||'',hasRequestMediaKeySystemAccess:typeof navigator.requestMediaKeySystemAccess==='function',hasMediaKeys:typeof window.MediaKeys!=='undefined',hasMediaSource:typeof window.MediaSource!=='undefined'||typeof window.WebKitMediaSource!=='undefined',hasSetMediaKeys:!!(window.HTMLMediaElement&&HTMLMediaElement.prototype&&HTMLMediaElement.prototype.setMediaKeys),tests:[]};"
                + "var cfgBase=[{initDataTypes:['cenc'],audioCapabilities:[{contentType:'audio/mp4; codecs=\"mp4a.40.2\"'}],videoCapabilities:[{contentType:'video/mp4; codecs=\"avc1.42E01E\"'}]}];"
                + "function withRobust(r){return [{initDataTypes:['cenc'],audioCapabilities:[{contentType:'audio/mp4; codecs=\"mp4a.40.2\"',robustness:r}],videoCapabilities:[{contentType:'video/mp4; codecs=\"avc1.42E01E\"',robustness:r}]}];}"
                + "var list=[{label:'widevine-default',config:cfgBase},{label:'widevine-SW_SECURE_CRYPTO',config:withRobust('SW_SECURE_CRYPTO')},{label:'widevine-HW_SECURE_CRYPTO',config:withRobust('HW_SECURE_CRYPTO')},{label:'widevine-HW_SECURE_DECODE',config:withRobust('HW_SECURE_DECODE')},{label:'widevine-HW_SECURE_ALL',config:withRobust('HW_SECURE_ALL')}];"
                + "if(!o.hasRequestMediaKeySystemAccess){window.__tvDrmProbeRunning=false;window.__tvDrmProbeResult=JSON.stringify(o);return 'done';}"
                + "var i=0;function next(){if(i>=list.length){window.__tvDrmProbeRunning=false;window.__tvDrmProbeResult=JSON.stringify(o);return;}var t=list[i++];var done=false;var tm=setTimeout(function(){if(done)return;done=true;o.tests.push({label:t.label,ok:false,error:'timeout'});next();},1500);try{navigator.requestMediaKeySystemAccess('com.widevine.alpha',t.config).then(function(acc){if(done)return;done=true;clearTimeout(tm);var c={};try{c=acc.getConfiguration?acc.getConfiguration():{};}catch(e){}o.tests.push({label:t.label,ok:true,configuration:c});next();},function(err){if(done)return;done=true;clearTimeout(tm);o.tests.push({label:t.label,ok:false,error:String(err&&(err.name||err.message)||err)});next();});}catch(e){if(done)return;done=true;clearTimeout(tm);o.tests.push({label:t.label,ok:false,error:String(e)});next();}}next();"
                + "}catch(e){try{window.__tvDrmProbeRunning=false;window.__tvDrmProbeResult=JSON.stringify({error:String(e)});}catch(x){}}return 'started';})()";
        final long deadline = System.currentTimeMillis() + Math.max(1000L, timeoutMs);
        a.runOnUiThread(new Runnable() {
            @Override public void run() {
                if (a.webView == null) { latch.countDown(); return; }
                try {
                    a.webView.evaluateJavascript(js, null);
                } catch (Exception e) {
                    latch.countDown();
                    return;
                }
                pollDrmProbe(a, latch, raw, deadline);
            }
        });
        try {
            if (!latch.await(Math.max(1000L, timeoutMs) + 1500L, TimeUnit.MILLISECONDS)) {
                try { out.put("available", false); out.put("message", "WebView DRM 检测超时（页面可能无响应）"); } catch (JSONException ignored) { }
                return out;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            try { out.put("available", false); out.put("message", "检测被中断"); } catch (JSONException ignored) { }
            return out;
        }
        if (raw[0] == null || raw[0].isEmpty() || "null".equals(raw[0])) {
            try { out.put("available", false); out.put("message", "未获取到检测结果"); } catch (JSONException ignored) { }
            return out;
        }
        try {
            Object v = new org.json.JSONTokener(raw[0]).nextValue();
            if (v instanceof String) v = new org.json.JSONTokener((String) v).nextValue();
            if (v instanceof JSONObject) return (JSONObject) v;
            out.put("available", false);
            out.put("message", "检测结果格式无效");
        } catch (Exception e) {
            try { out.put("available", false); out.put("message", "解析检测结果失败：" + e.getMessage()); } catch (JSONException ignored) { }
        }
        return out;
    }

    /** 调试用：在当前前台 BrowserActivity 的 WebView 主世界执行一段 JS 表达式并返回结果。 */
    public static JSONObject evaluateActiveJs(final String js, long timeoutMs) {
        JSONObject out = new JSONObject();
        WeakReference<BrowserActivity> ref = activeActivity;
        final BrowserActivity a = ref == null ? null : ref.get();
        if (a == null || a.isFinishing() || a.isDestroyed() || a.webView == null) {
            try {
                out.put("ok", false);
                out.put("code", "no-activity");
                out.put("message", "当前没有打开的网页视频页面");
            } catch (JSONException ignored) { }
            return out;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final String[] raw = new String[1];
        final boolean[] failed = new boolean[1];
        a.runOnUiThread(new Runnable() {
            @Override public void run() {
                if (a.webView == null) { latch.countDown(); return; }
                try {
                    a.webView.evaluateJavascript("(function(){try{return JSON.stringify((function(){return (" + js + ");})());}catch(e){return JSON.stringify({__error:String(e&&e.message||e)});}})()", new android.webkit.ValueCallback<String>() {
                        @Override public void onReceiveValue(String value) {
                            raw[0] = value;
                            latch.countDown();
                        }
                    });
                } catch (Throwable t) {
                    failed[0] = true;
                    latch.countDown();
                }
            }
        });
        try {
            if (!latch.await(Math.max(1000L, timeoutMs), TimeUnit.MILLISECONDS)) {
                try { out.put("ok", false); out.put("code", "timeout"); out.put("message", "求值超时"); } catch (JSONException ignored) { }
                return out;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            try { out.put("ok", false); out.put("code", "interrupted"); } catch (JSONException ignored) { }
            return out;
        }
        if (failed[0] || raw[0] == null || raw[0].isEmpty() || "null".equals(raw[0])) {
            try { out.put("ok", false); out.put("code", "no-result"); out.put("message", "未获取到结果"); } catch (JSONException ignored) { }
            return out;
        }
        try {
            Object v = new org.json.JSONTokener(raw[0]).nextValue();
            if (v instanceof String) v = new org.json.JSONTokener((String) v).nextValue();
            if (v instanceof JSONObject) {
                JSONObject obj = (JSONObject) v;
                if (obj.has("__error")) {
                    out.put("ok", false);
                    out.put("code", "eval-error");
                    out.put("message", obj.optString("__error"));
                    return out;
                }
                obj.put("ok", true);
                return obj;
            }
            out.put("ok", true);
            out.put("result", String.valueOf(v));
        } catch (Exception e) {
            try { out.put("ok", false); out.put("code", "parse-error"); out.put("message", String.valueOf(e.getMessage())); } catch (JSONException ignored) { }
        }
        return out;
    }

    private static void pollDrmProbe(final BrowserActivity a, final CountDownLatch latch,
                                     final String[] raw, final long deadline) {
        if (System.currentTimeMillis() >= deadline) { latch.countDown(); return; }
        final Runnable[] holder = new Runnable[1];
        holder[0] = new Runnable() {
            @Override public void run() {
                if (a.webView == null || System.currentTimeMillis() >= deadline) { latch.countDown(); return; }
                try {
                    a.webView.evaluateJavascript("window.__tvDrmProbeResult||''", new android.webkit.ValueCallback<String>() {
                        @Override public void onReceiveValue(String value) {
                            if (value != null && !value.isEmpty() && !"\"\"".equals(value) && !"null".equals(value)) {
                                raw[0] = value;
                                latch.countDown();
                                return;
                            }
                            if (a.root != null) a.root.postDelayed(holder[0], 150);
                            else latch.countDown();
                        }
                    });
                } catch (Exception e) {
                    latch.countDown();
                }
            }
        };
        if (a.root != null) a.root.postDelayed(holder[0], 150);
        else latch.countDown();
    }

    /** 调试页手动重建当前 WebView：保留频道上下文，只重建 WebView 实例并重新加载当前地址。 */
    public static boolean rebuildActiveWebView() {
        WeakReference<BrowserActivity> ref = activeActivity;
        final BrowserActivity a = ref == null ? null : ref.get();
        if (a == null || a.isFinishing() || a.isDestroyed()) return false;
        a.runOnUiThread(new Runnable() {
            @Override public void run() {
                a.rebuildingForLoad = false;
                a.rebuildWebViewAndLoad(a.currentUrl, "manual",
                        "调试页手动重建 WebView：" + (a.currentUrl == null ? "" : a.currentUrl));
            }
        });
        return true;
    }

    /** 设置页切换 UA 后立即作用于正在运行的页面：更新 WebView UA 并重载当前 URL。 */
    public static void updateUaMode(final String mode) {
        final String m = "pc".equals(mode) ? "pc" : "mobile";
        WeakReference<BrowserActivity> ref = activeActivity;
        final BrowserActivity a = ref == null ? null : ref.get();
        if (a == null || a.isFinishing() || a.isDestroyed()) return;
        a.runOnUiThread(new Runnable() {
            @Override public void run() {
                try {
                    a.uaMode = m;
                    if (a.webView != null) {
                        a.applyUserAgent(a.webView.getSettings());
                        String target = !TextUtils.isEmpty(a.currentPageUrl) ? a.currentPageUrl : a.currentUrl;
                        if (!TextUtils.isEmpty(target)) a.loadUrlWithWatchdog(target);
                    }
                } catch (Exception e) {
                    Log.w(TAG, "切换 UA 后重载页面失败", e);
                }
            }
        });
    }

    private void destroyWebViewNow() {
        try {
            if (webView != null) {
                try { webView.stopLoading(); } catch (Exception ignored) { }
                if (webView.getParent() instanceof ViewGroup) {
                    ((ViewGroup) webView.getParent()).removeView(webView);
                }
                webView.destroy();
                webView = null;
            }
        } catch (Exception ignored) { }
    }

    /**
     * 加载 URL 并启动看门狗：若 6 秒内未触发 onPageStarted，说明 WebView 渲染进程已失效
     * （常见于从一个正在播放视频的页面切频道后内核无响应），自动重建 WebView 一次并重新加载。
     * 只重建一次，重建后仍无响应则记录日志，交给用户手动重建，避免反复重建死循环。
     */
    private void loadUrlWithWatchdog(final String url) {
        if (webView == null) return;
        final int seq = ++loadWatchdogSeq;
        pendingLoadSeq = seq;
        try {
            webView.loadUrl(url);
        } catch (Exception e) {
            Log.w(TAG, "loadUrl 失败", e);
        }
        if (root == null) return;
        root.postDelayed(new Runnable() {
            @Override public void run() {
                if (seq != loadWatchdogSeq) return;      // 已有更新的加载
                if (pendingLoadSeq != seq) return;       // onPageStarted 已触发，加载正常
                pendingLoadSeq = -1;
                dlog(currentPluginId, "player", "page", "load-watchdog", "no-page-start",
                        "加载 6 秒未响应，自动重建 WebView：" + url);
                rebuildWebViewAndLoad(url, "auto-watchdog", "加载无响应，已自动重建 WebView：" + url);
            }
        }, 6000);
    }

    /** 销毁并重建 WebView 后加载指定 URL（自动恢复用；重建后不再挂看门狗，失败需手动处理）。 */
    private void rebuildWebViewAndLoad(final String targetUrl, final String reasonCode, final String reasonMsg) {
        if (isFinishing() || isDestroyed()) return;
        if (rebuildingForLoad) return;
        rebuildingForLoad = true;
        loadWatchdogSeq++;      // 取消所有待触发的看门狗
        pendingLoadSeq = -1;
        try {
            pageReady = false;
            if (qjsHost != null && pageBridge != null) qjsHost.clearPageBridge(pageBridge);
            pageHeaderStore.clear();
            clearReportedData();
            destroyWebViewNow();
            customViewContainer.removeAllViews();
            customViewContainer.setVisibility(View.GONE);
            isFullscreenCustom = false;
            customViewCallback = null;
            createWebView();
            // 重建后必须重新注册 PageAgent 桥，否则插件页面工具（dom.*/video.*）全部 page-not-ready
            if (qjsHost != null && pageBridge != null) qjsHost.setPageBridge(pageBridge);
            applyThirdPartyCookies(loginMode);
            if (webView != null && !TextUtils.isEmpty(targetUrl)) {
                try { webView.loadUrl(targetUrl); } catch (Exception ignored) { }
            }
            dlog(currentPluginId, "player", "page", "rebuild",
                    reasonCode == null ? "auto" : reasonCode, reasonMsg == null ? "" : reasonMsg);
        } catch (Exception e) {
            Log.w(TAG, "自动重建 WebView 失败", e);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 首次创建 WebView（含 CookieManager）之前应用已批准的外部内核；缓存路径下同步完成
        try { WebViewKernel.applyOnStartup(this); } catch (Throwable ignored) { }
        activeActivity = new WeakReference<>(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN, WindowManager.LayoutParams.FLAG_FULLSCREEN);

        ensurePluginStore();
        qjsHost = QuickJsRuntimeHost.getInstance(this);
        pageBridge = new PageBridgeImpl();
        qjsHost.setPageBridge(pageBridge);
        refreshRuntime();
        // 必须在 buildLayout() 创建 WebView 之前读取 UA 设置，否则 applyUserAgent 会误用默认 mobile
        uaMode = getSharedPreferences("browser_settings", MODE_PRIVATE).getString("ua_mode", "mobile");
        if (!"pc".equals(uaMode)) uaMode = "mobile";
        buildLayout();
        loadChannels();
        buildDrawer();

        CookieManager.getInstance().setAcceptCookie(true);
        applyThirdPartyCookies(false);

        Intent intent = getIntent();
        String url = intent != null ? intent.getStringExtra("url") : null;
        String name = intent != null ? intent.getStringExtra("name") : null;
        String pluginId = intent != null ? intent.getStringExtra("pluginId") : null;
        autoNext = intent == null || intent.getBooleanExtra("autoNext", true);
        if (intent != null) {
            resolvedItemId = intent.getStringExtra("itemId") == null ? "" : intent.getStringExtra("itemId");
            resolvedEpisodeId = intent.getStringExtra("episodeId") == null ? "" : intent.getStringExtra("episodeId");
            resolvedQualityId = intent.getStringExtra("qualityId") == null ? "" : intent.getStringExtra("qualityId");
            resolvedTitle = intent.getStringExtra("name") == null ? "" : intent.getStringExtra("name");
        }
        currentName = name == null ? "" : name;
        if (url != null && !url.trim().isEmpty()) {
            openUrl(url.trim(), true, pluginId == null ? "" : pluginId.trim());
        }
    }

    private void ensurePluginStore() {
        if (pluginStore == null) {
            pluginStore = new PluginStore(this);
        }
    }

    private void buildLayout() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        webContainer = new FrameLayout(this);
        root.addView(webContainer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        customViewContainer = new FrameLayout(this);
        customViewContainer.setBackgroundColor(Color.BLACK);
        customViewContainer.setVisibility(View.GONE);
        root.addView(customViewContainer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        createWebView();
        buildPlayerOverlays();

        drawerOverlay = new FrameLayout(this);
        drawerOverlay.setBackgroundColor(0x7A000000);
        drawerOverlay.setVisibility(View.GONE);
        drawerOverlay.setClickable(false);
        root.addView(drawerOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout drawerPanel = new LinearLayout(this);
        drawerPanel.setOrientation(LinearLayout.VERTICAL);
        drawerPanel.setBackgroundColor(REQ_DRAWER_BG);
        drawerPanel.setPadding(0, dp(10), 0, 0);
        drawerPanel.setClickable(true);

        drawerContextBar = new LinearLayout(this);
        drawerContextBar.setOrientation(LinearLayout.VERTICAL);
        drawerContextBar.setPadding(dp(14), 0, dp(14), dp(4));
        drawerPanel.addView(drawerContextBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View contextDivider = new View(this);
        contextDivider.setBackgroundColor(REQ_DRAWER_DIVIDER);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        divLp.setMargins(dp(14), 0, dp(14), dp(6));
        drawerPanel.addView(contextDivider, divLp);

        drawerScroll = new ScrollView(this);
        drawerScroll.setBackgroundColor(REQ_DRAWER_BG);
        drawerScroll.setVerticalScrollBarEnabled(true);
        drawerScroll.setScrollbarFadingEnabled(false);
        drawer = new LinearLayout(this);
        drawer.setOrientation(LinearLayout.VERTICAL);
        drawer.setPadding(0, 0, 0, 0);
        drawerScroll.addView(drawer, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        drawerPanel.addView(drawerScroll, scrollLp);

        FrameLayout.LayoutParams drawerLp = new FrameLayout.LayoutParams(
                dp(380), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END);
        drawerOverlay.addView(drawerPanel, drawerLp);
        drawerOverlay.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { closeDrawer(); }
        });

        setContentView(root);
    }

    private android.graphics.drawable.GradientDrawable roundedBackground(int color, int radiusDp, int strokeColor) {
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) g.setStroke(dp(1), strokeColor);
        return g;
    }

    private void buildPlayerOverlays() {
        // 播放控制层：播放中按 ↓ 显示
        playerHud = new LinearLayout(this);
        playerHud.setOrientation(LinearLayout.VERTICAL);
        playerHud.setPadding(dp(20), dp(14), dp(20), dp(14));
        playerHud.setBackground(roundedBackground(0xEE0B1118, 16, 0x334EA8E0));
        playerHud.setVisibility(View.GONE);

        LinearLayout hudTop = new LinearLayout(this);
        hudTop.setOrientation(LinearLayout.HORIZONTAL);
        hudTop.setGravity(Gravity.CENTER_VERTICAL);
        hudTitle = new TextView(this);
        hudTitle.setTextColor(Color.WHITE);
        hudTitle.setTextSize(19);
        hudTitle.setSingleLine(true);
        hudTitle.setEllipsize(TextUtils.TruncateAt.END);
        hudTop.addView(hudTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        hudQualityText = new TextView(this);
        hudQualityText.setTextColor(REQ_DRAWER_ACCENT);
        hudQualityText.setTextSize(14);
        hudTop.addView(hudQualityText, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        playerHud.addView(hudTop, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        hudProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        hudProgress.setMax(1000);
        hudProgress.setProgress(0);
        LinearLayout.LayoutParams progLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(8));
        progLp.setMargins(0, dp(10), 0, dp(6));
        playerHud.addView(hudProgress, progLp);

        LinearLayout timeRow = new LinearLayout(this);
        timeRow.setOrientation(LinearLayout.HORIZONTAL);
        hudTime = new TextView(this);
        hudTime.setTextColor(REQ_DRAWER_SUB);
        hudTime.setTextSize(13);
        hudTime.setText("00:00");
        timeRow.addView(hudTime, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        hudDuration = new TextView(this);
        hudDuration.setTextColor(REQ_DRAWER_SUB);
        hudDuration.setTextSize(13);
        hudDuration.setText("00:00");
        timeRow.addView(hudDuration, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        playerHud.addView(timeRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        HorizontalScrollView qualityScroll = new HorizontalScrollView(this);
        qualityScroll.setHorizontalScrollBarEnabled(false);
        hudQualityRow = new LinearLayout(this);
        hudQualityRow.setOrientation(LinearLayout.HORIZONTAL);
        qualityScroll.addView(hudQualityRow, new HorizontalScrollView.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams qLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        qLp.setMargins(0, dp(8), 0, 0);
        playerHud.addView(qualityScroll, qLp);

        hudHint = new TextView(this);
        hudHint.setText(HUD_HINT_NORMAL);
        hudHint.setTextColor(REQ_DRAWER_SUB);
        hudHint.setTextSize(12);
        hudHint.setPadding(0, dp(8), 0, 0);
        playerHud.addView(hudHint, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout.LayoutParams hudLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        hudLp.setMargins(dp(24), 0, dp(24), dp(24));
        root.addView(playerHud, hudLp);

        // 选集层：播放中按 ↑ 显示
        episodeSheet = new LinearLayout(this);
        episodeSheet.setOrientation(LinearLayout.VERTICAL);
        episodeSheet.setPadding(dp(20), dp(16), dp(20), dp(14));
        episodeSheet.setBackground(roundedBackground(0xF50B1118, 16, 0x334EA8E0));
        episodeSheet.setVisibility(View.GONE);

        LinearLayout sheetHead = new LinearLayout(this);
        sheetHead.setOrientation(LinearLayout.HORIZONTAL);
        sheetHead.setGravity(Gravity.CENTER_VERTICAL);
        episodeSheetTitle = new TextView(this);
        episodeSheetTitle.setTextColor(Color.WHITE);
        episodeSheetTitle.setTextSize(19);
        episodeSheetTitle.setSingleLine(true);
        episodeSheetTitle.setEllipsize(TextUtils.TruncateAt.END);
        sheetHead.addView(episodeSheetTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        episodeSheetMeta = new TextView(this);
        episodeSheetMeta.setTextColor(REQ_DRAWER_SUB);
        episodeSheetMeta.setTextSize(14);
        sheetHead.addView(episodeSheetMeta, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        episodeSheet.addView(sheetHead, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View sheetDivider = new View(this);
        sheetDivider.setBackgroundColor(REQ_DRAWER_DIVIDER);
        LinearLayout.LayoutParams sdLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        sdLp.setMargins(0, dp(10), 0, dp(4));
        episodeSheet.addView(sheetDivider, sdLp);

        episodeScroll = new ScrollView(this);
        episodeScroll.setVerticalScrollBarEnabled(true);
        episodeGrid = new GridLayout(this);
        episodeGrid.setColumnCount(6);
        episodeGrid.setUseDefaultMargins(false);
        episodeGrid.setPadding(0, 0, 0, 0);
        episodeScroll.addView(episodeGrid, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        episodeSheet.addView(episodeScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(300)));

        TextView sheetHint = new TextView(this);
        sheetHint.setText("←→↑↓ 选择集数 · OK 播放 · 返回关闭");
        sheetHint.setTextColor(REQ_DRAWER_SUB);
        sheetHint.setTextSize(12);
        sheetHint.setPadding(0, dp(8), 0, 0);
        episodeSheet.addView(sheetHint, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout.LayoutParams sheetLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        sheetLp.setMargins(dp(24), 0, dp(24), dp(24));
        root.addView(episodeSheet, sheetLp);
    }

    private void setPlayerOverlayVisibility() {
        if (playerHud != null) {
            playerHud.setVisibility(hudOpen && !drawerOpen && !episodeSheetOpen ? View.VISIBLE : View.GONE);
        }
        if (episodeSheet != null) {
            episodeSheet.setVisibility(episodeSheetOpen && !drawerOpen ? View.VISIBLE : View.GONE);
        }
    }

    private void closePlayerOverlays() {
        hudOpen = false;
        hudQualityFocused = false;
        episodeSheetOpen = false;
        if (root != null) {
            root.removeCallbacks(hudRefreshRunnable);
            root.removeCallbacks(overlayAutoHideRunnable);
        }
        setPlayerOverlayVisibility();
    }

    private void resetOverlayAutoHide() {
        if (root == null) return;
        root.removeCallbacks(overlayAutoHideRunnable);
        if (hudOpen || episodeSheetOpen) root.postDelayed(overlayAutoHideRunnable, OVERLAY_AUTO_HIDE_MS);
    }

    private void openHud() {
        if (drawerOpen) closeDrawer();
        episodeSheetOpen = false;
        hudOpen = true;
        hudQualityFocused = false;
        applyHudQualityFocusUi();
        if (qjsHost != null && !TextUtils.isEmpty(currentPluginId)) qjsHost.requestVideoPicker(currentPluginId, "hud");
        maybePullPlayerData();
        pullHudQualitiesNow();
        rebuildHudQualities();
        refreshVideoHud();
        setPlayerOverlayVisibility();
        if (root != null) {
            root.removeCallbacks(hudRefreshRunnable);
            root.postDelayed(hudRefreshRunnable, 1000);
        }
        resetOverlayAutoHide();
    }

    private void closeHud() {
        hudOpen = false;
        hudQualityFocused = false;
        applyHudQualityFocusUi();
        if (root != null) {
            root.removeCallbacks(hudRefreshRunnable);
            root.removeCallbacks(overlayAutoHideRunnable);
        }
        setPlayerOverlayVisibility();
    }

    private void openEpisodeSheet() {
        if (drawerOpen) closeDrawer();
        if (!hasEpisodesCapability() && episodes.isEmpty()) {
            Toast.makeText(this, "当前内容没有选集", Toast.LENGTH_SHORT).show();
            return;
        }
        hudOpen = false;
        if (root != null) root.removeCallbacks(hudRefreshRunnable);
        episodeSheetOpen = true;
        if (qjsHost != null && !TextUtils.isEmpty(currentPluginId)) qjsHost.requestVideoPicker(currentPluginId, "episode-sheet");
        maybePullPlayerData();
        episodeSelectedIndex = findCurrentEpisodeIndex();
        renderEpisodeSheet();
        setPlayerOverlayVisibility();
        resetOverlayAutoHide();
    }

    private void closeEpisodeSheet() {
        episodeSheetOpen = false;
        if (root != null) root.removeCallbacks(overlayAutoHideRunnable);
        setPlayerOverlayVisibility();
    }

    private boolean hasEpisodesCapability() {
        return qjsHost != null && !TextUtils.isEmpty(currentPluginId)
                && qjsHost.hasCapability(currentPluginId, "episodes");
    }

    private void maybePullPlayerData() {
        if (TextUtils.isEmpty(currentPluginId) || qjsHost == null) return;
        if (episodes.isEmpty() && episodesPullEpoch != pageEpoch && qjsHost.hasCapability(currentPluginId, "episodes")) {
            episodesPullEpoch = pageEpoch;
            pullList("episodes");
        }
        if (qualities.isEmpty() && qualitiesPullEpoch != pageEpoch && qjsHost.hasCapability(currentPluginId, "qualities")) {
            qualitiesPullEpoch = pageEpoch;
            pullList("qualities");
        }
    }

    /** 每次打开 HUD 都主动向插件拉取当前页面清晰度，返回后刷新清晰度行。 */
    private void pullHudQualitiesNow() {
        if (TextUtils.isEmpty(currentPluginId) || qjsHost == null) return;
        if (!qjsHost.hasCapability(currentPluginId, "qualities")) return;
        qualitiesPullEpoch = pageEpoch;
        pullList("qualities");
    }

    private void rebuildHudQualities() {
        if (hudQualityRow == null) return;
        hudQualityRow.removeAllViews();
        if (qualities.isEmpty()) {
            TextView tv = new TextView(this);
            tv.setText("暂无清晰度信息");
            tv.setTextColor(REQ_DRAWER_SUB);
            tv.setTextSize(14);
            tv.setPadding(dp(4), dp(6), dp(4), dp(6));
            hudQualityRow.addView(tv);
        } else {
            for (int i = 0; i < qualities.size(); i++) {
                final int idx = i;
                TextView chip = new TextView(this);
                chip.setText(qualities.get(i));
                chip.setTextSize(14);
                chip.setGravity(Gravity.CENTER);
                chip.setPadding(dp(14), dp(7), dp(14), dp(7));
                chip.setSingleLine(true);
                boolean active = i == currentQualityIndex;
                chip.setTextColor(active ? Color.WHITE : Color.WHITE);
                chip.setBackground(roundedBackground(active ? REQ_DRAWER_HIGHLIGHT : 0x22FFFFFF, 14,
                        active ? REQ_DRAWER_ACCENT : 0x334EA8E0));
                chip.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) { selectQuality(idx); }
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.setMargins(0, 0, dp(8), 0);
                hudQualityRow.addView(chip, lp);
            }
        }
        applyHudQualityFocusUi();
        if (hudTitle != null) {
            hudTitle.setText(TextUtils.isEmpty(currentName) ? (TextUtils.isEmpty(currentUrl) ? "正在播放" : currentUrl) : currentName);
        }
    }

    private void selectQuality(int index) {
        if (index < 0 || index >= qualities.size()) return;
        if (!resolvedItemId.isEmpty() && qjsHost != null && qjsHost.hasCapability(currentPluginId, "resolve")) {
            resolvedQualityId = qualities.get(index);
            invokeResolveAndApply("quality");
            currentQualityIndex = index;
            rebuildHudQualities();
            return;
        }
        currentQualityIndex = index;
        invokeCapability("setQuality", "[" + index + "]");
        rebuildHudQualities();
    }

    /** 插件声明 resolve 时：通过 resolve 重新解析当前条目，直链交给原生播放器，网页则加载页面。 */
    private void invokeResolveAndApply(final String reason) {
        if (resolvedItemId.isEmpty() || TextUtils.isEmpty(currentPluginId) || qjsHost == null) return;
        JSONObject item = new JSONObject();
        try {
            item.put("id", resolvedItemId);
            item.put("name", resolvedTitle);
            item.put("url", currentUrl == null ? "" : currentUrl);
        } catch (JSONException ignored) { }
        JSONObject opts = new JSONObject();
        try {
            if (!resolvedEpisodeId.isEmpty()) opts.put("episodeId", resolvedEpisodeId);
            if (!resolvedQualityId.isEmpty()) opts.put("qualityId", resolvedQualityId);
        } catch (JSONException ignored) { }
        final String pid = currentPluginId;
        qjsHost.callExport(pid, "resolve", "[" + item.toString() + "," + opts.toString() + "]", "player",
                "resolve", "", "{}", 12000, new QuickJsRuntimeHost.Callback() {
                    @Override public void onResult(boolean ok, String payloadJson, String code, String message, String stack) {
                        if (!ok || payloadJson == null) return;
                        try {
                            Object v = new org.json.JSONTokener(payloadJson).nextValue();
                            if (!(v instanceof JSONObject)) return;
                            JSONObject resolved = (JSONObject) v;
                            JSONObject target = resolved.optJSONObject("target");
                            if (target == null) return;
                            final String type = target.optString("type", "");
                            final String tu = target.optString("url", "");
                            if ("stream".equals(type) && !tu.isEmpty()) {
                                runOnUiThread(new Runnable() {
                                    @Override public void run() {
                                        if (!pid.equals(currentPluginId)) return;
                                        closePlayerOverlays();
                                        String title2 = resolved.optString("title", currentName);
                                        com.android.tvremoteime.VideoPlayHelper.playUrl(BrowserActivity.this, tu, 0, false, true, title2);
                                    }
                                });
                            } else if ("page".equals(type) && !tu.isEmpty()) {
                                runOnUiThread(new Runnable() {
                                    @Override public void run() {
                                        if (pid.equals(currentPluginId)) openUrl(tu, true, pid);
                                    }
                                });
                            }
                        } catch (Exception ignored) { }
                    }
                });
    }

    private void cycleQuality(int delta) {
        if (qualities.isEmpty()) {
            maybePullPlayerData();
            return;
        }
        int idx = currentQualityIndex < 0 ? 0 : currentQualityIndex;
        idx = (idx + delta + qualities.size()) % qualities.size();
        selectQuality(idx);
    }

    private void applyHudQualityFocusUi() {
        if (hudHint != null) {
            hudHint.setText(hudQualityFocused ? HUD_HINT_QUALITY : HUD_HINT_NORMAL);
        }
        if (hudQualityText != null) {
            if (currentQualityIndex >= 0 && currentQualityIndex < qualities.size()) {
                hudQualityText.setText((hudQualityFocused ? "清晰度（选择中）：" : "清晰度：") + qualities.get(currentQualityIndex));
            } else {
                hudQualityText.setText(hudQualityFocused ? "清晰度（无）" : (qualities.isEmpty() ? "清晰度：--" : "清晰度：未识别"));
            }
        }
        if (hudQualityRow != null) {
            hudQualityRow.setAlpha(hudQualityFocused ? 1f : 0.85f);
        }
    }

    private void seekFromHud(final int delta) {
        invokeCapability("seek", "[" + delta + "]");
        if (root != null) {
            root.postDelayed(new Runnable() {
                @Override public void run() {
                    if (hudOpen) refreshVideoHud();
                }
            }, 120);
        }
    }

    private void refreshVideoHud() {
        if (webView == null || hudProgress == null) return;
        String js = "(function(){try{var st=(window.__tvPageAgent&&window.__tvPageAgent.getVideoState)?window.__tvPageAgent.getVideoState():'';if(st){var o=JSON.parse(st);return JSON.stringify({t:o.currentTime||0,d:o.duration||0,p:!!o.paused});}var vs=document.querySelectorAll('video');var b=null,a=0;for(var i=0;i<vs.length;i++){var r=vs[i].getBoundingClientRect();var ar=(r.width||0)*(r.height||0);if(ar>a){a=ar;b=vs[i];}}if(!b)return '';return JSON.stringify({t:b.currentTime||0,d:b.duration||0,p:!!b.paused});}catch(e){return '';}})()";
        webView.evaluateJavascript(js, new android.webkit.ValueCallback<String>() {
            @Override public void onReceiveValue(String value) {
                if (!hudOpen || value == null) return;
                String raw = value.trim();
                try {
                    Object v = new org.json.JSONTokener(raw).nextValue();
                    if (v instanceof String) raw = (String) v;
                    if (raw.isEmpty() || "null".equals(raw)) return;
                    JSONObject o = new JSONObject(raw);
                    double t = o.optDouble("t", 0);
                    double d = o.optDouble("d", 0);
                    if (!(d > 0)) d = 0;
                    int max = hudProgress.getMax();
                    hudProgress.setProgress(d > 0 ? (int) Math.max(0, Math.min(max, Math.round(max * t / d))) : 0);
                    hudTime.setText(formatPlaybackTime(t));
                    hudDuration.setText(formatPlaybackTime(d));
                } catch (Exception ignored) { }
            }
        });
    }

    private static String formatPlaybackTime(double seconds) {
        if (seconds < 0 || Double.isNaN(seconds) || Double.isInfinite(seconds)) seconds = 0;
        int total = (int) Math.floor(seconds);
        int h = total / 3600;
        int m = (total % 3600) / 60;
        int s = total % 60;
        if (h > 0) return String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s);
        return String.format(Locale.ROOT, "%02d:%02d", m, s);
    }

    private int findCurrentEpisodeIndex() {
        if (episodes.isEmpty()) return -1;
        String page = !TextUtils.isEmpty(currentPageUrl) ? currentPageUrl : currentUrl;
        for (int i = 0; i < episodes.size(); i++) {
            JSONObject ep = episodes.get(i);
            if (ep == null) continue;
            String url = ep.optString("url", "");
            if (matchesChannel(page, url) || page.equals(url)) return i;
        }
        return 0;
    }

    private void renderEpisodeSheet() {
        if (episodeGrid == null) return;
        episodeGrid.removeAllViews();
        episodeViews.clear();
        if (episodeSheetTitle != null) {
            episodeSheetTitle.setText("选集 · " + (TextUtils.isEmpty(currentName) ? "当前内容" : currentName));
        }
        if (episodes.isEmpty()) {
            if (episodeSheetMeta != null) episodeSheetMeta.setText("正在加载选集…");
            if (episodeScroll != null) episodeScroll.setVisibility(View.GONE);
            return;
        }
        if (episodeScroll != null) episodeScroll.setVisibility(View.VISIBLE);
        if (episodeSelectedIndex < 0 || episodeSelectedIndex >= episodes.size()) {
            episodeSelectedIndex = findCurrentEpisodeIndex();
            if (episodeSelectedIndex < 0) episodeSelectedIndex = 0;
        }
        for (int i = 0; i < episodes.size(); i++) {
            final int idx = i;
            JSONObject ep = episodes.get(i);
            TextView cell = new TextView(this);
            cell.setText(ep.optString("name", "第" + (i + 1) + "集"));
            cell.setTextSize(14);
            cell.setGravity(Gravity.CENTER);
            cell.setSingleLine(true);
            cell.setEllipsize(TextUtils.TruncateAt.END);
            cell.setPadding(dp(6), dp(6), dp(6), dp(6));
            cell.setMinHeight(dp(44));
            cell.setBackground(roundedBackground(0x221E88E5, 8, 0x334EA8E0));
            cell.setTextColor(Color.WHITE);
            cell.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    episodeSelectedIndex = idx;
                    selectEpisode(idx);
                }
            });
            GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
            lp.width = 0;
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
            lp.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f);
            lp.setMargins(dp(4), dp(4), dp(4), dp(4));
            episodeGrid.addView(cell, lp);
            episodeViews.add(cell);
        }
        updateEpisodeSheetVisuals();
        if (episodeSheetMeta != null) {
            episodeSheetMeta.setText("第 " + (episodeSelectedIndex + 1) + " / " + episodes.size() + " 集");
        }
        final int target = episodeSelectedIndex;
        if (episodeScroll != null) {
            episodeScroll.post(new Runnable() {
                @Override public void run() {
                    if (target >= 0 && target < episodeViews.size()) {
                        View t = episodeViews.get(target);
                        episodeScroll.smoothScrollTo(0, Math.max(0, t.getTop() - dp(12)));
                    }
                }
            });
        }
    }

    private void updateEpisodeSheetVisuals() {
        for (int i = 0; i < episodeViews.size(); i++) {
            View cell = episodeViews.get(i);
            boolean selected = i == episodeSelectedIndex;
            cell.setBackground(roundedBackground(selected ? REQ_DRAWER_HIGHLIGHT : 0x221E88E5, 8,
                    selected ? REQ_DRAWER_ACCENT : 0x334EA8E0));
        }
    }

    private void moveEpisodeSelection(int delta) {
        if (episodes.isEmpty()) return;
        int cols = 6;
        int next = episodeSelectedIndex + delta;
        if (next < 0) next = 0;
        if (next >= episodes.size()) next = episodes.size() - 1;
        if (next == episodeSelectedIndex) return;
        episodeSelectedIndex = next;
        updateEpisodeSheetVisuals();
        if (episodeSheetMeta != null) {
            episodeSheetMeta.setText("第 " + (episodeSelectedIndex + 1) + " / " + episodes.size() + " 集");
        }
        if (episodeScroll != null && episodeSelectedIndex < episodeViews.size()) {
            final View t = episodeViews.get(episodeSelectedIndex);
            episodeScroll.post(new Runnable() {
                @Override public void run() {
                    int top = t.getTop();
                    if (top < episodeScroll.getScrollY() + dp(12) ||
                            top + t.getHeight() > episodeScroll.getScrollY() + episodeScroll.getHeight() - dp(12)) {
                        episodeScroll.smoothScrollTo(0, Math.max(0, top - dp(12)));
                    }
                }
            });
        }
    }

    private void selectEpisode(int index) {
        if (index < 0 || index >= episodes.size()) return;
        JSONObject ep = episodes.get(index);
        closePlayerOverlays();
        if (!resolvedItemId.isEmpty() && qjsHost != null && qjsHost.hasCapability(currentPluginId, "resolve")) {
            resolvedEpisodeId = ep.optString("id", "");
            if (resolvedEpisodeId.isEmpty()) resolvedEpisodeId = ep.optString("url", "");
            invokeResolveAndApply("episode");
            return;
        }
        invokeCapability("playEpisode", "[" + ep.toString() + "]");
    }

    private void applyUserAgent(WebSettings ws) {
        if (ws == null) return;
        if ("pc".equals(uaMode)) {
            ws.setUserAgentString(buildPcUserAgent(WebSettings.getDefaultUserAgent(this)));
        } else {
            // 移动版保留内核默认 UA 形态（B 站等站点据此下发移动页），Chrome 版本跟随当前 WebView 内核
            ws.setUserAgentString(boostChromeVersion(WebSettings.getDefaultUserAgent(this)));
        }
    }

    /**
     * 取当前 WebView 内核的真实 Chrome 版本（来自内核默认 UA，如系统 83 / 外部内核 134）。
     * 内核版本过低（主版本低于下限）时伪装到下限版本，避免爱奇艺等站点按 UA 版本渲染“浏览器版本太低”拦截页。
     */
    private static String effectiveChromeVersion(String defaultUa) {
        String actual = "";
        try {
            if (defaultUa != null) {
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("Chrome/([0-9]+(?:\\.[0-9]+)*)").matcher(defaultUa);
                if (m.find()) actual = m.group(1);
            }
        } catch (Exception ignored) { }
        int major = 0;
        try {
            int dot = actual.indexOf('.');
            major = Integer.parseInt(dot > 0 ? actual.substring(0, dot) : actual);
        } catch (Exception ignored) { }
        if (actual.isEmpty() || major < MIN_UA_CHROME_MAJOR) return MIN_UA_CHROME_VERSION;
        return actual;
    }

    /** 将 UA 中的 Chrome 版本号替换为当前内核版本（不低于下限），其余保持不变（移动形态、机型信息均保留）。 */
    private static String boostChromeVersion(String ua) {
        if (ua == null || ua.isEmpty()) return "";
        try {
            return ua.replaceAll("Chrome/[0-9][0-9.]*", "Chrome/" + effectiveChromeVersion(ua));
        } catch (Exception e) {
            return ua;
        }
    }

    private static String buildPcUserAgent(String defaultUa) {
        // PC UA 的 Chrome 版本同样跟随当前内核（不低于下限），避免 PC 版站点按 UA 版本拦截
        return "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/"
                + effectiveChromeVersion(defaultUa) + " Safari/537.36";
    }

    private String currentUserAgent() {
        if ("pc".equals(uaMode)) return buildPcUserAgent(WebSettings.getDefaultUserAgent(this));
        String d = "";
        try { d = WebSettings.getDefaultUserAgent(this); } catch (Exception ignored) { }
        return boostChromeVersion(d);
    }

    private void createWebView() {
        webView = new WebView(this);
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setJavaScriptCanOpenWindowsAutomatically(false);
        ws.setSupportZoom(false);
        ws.setBuiltInZoomControls(false);
        ws.setDisplayZoomControls(false);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        ws.setGeolocationEnabled(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            ws.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        }
        applyUserAgent(ws);

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                if (customViewContainer.getChildCount() > 0) {
                    customViewContainer.removeAllViews();
                }
                customViewCallback = callback;
                isFullscreenCustom = true;
                customViewContainer.addView(view, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                customViewContainer.setVisibility(View.VISIBLE);
                if (webView != null) webView.setVisibility(View.INVISIBLE);
            }

            @Override
            public void onHideCustomView() {
                exitCustomFullscreen();
            }

            @Override
            public void onPermissionRequest(PermissionRequest request) {
                // 一律拒绝网页的摄像头/麦克风/定位等权限请求
                request.deny();
            }
        });

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                try {
                    if (request != null && request.getUrl() != null) {
                        return blockNonHttpScheme(request.getUrl().getScheme(), request.getUrl().toString());
                    }
                } catch (Exception ignored) { }
                return false;
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                try {
                    String scheme = null;
                    int i = url == null ? -1 : url.indexOf(':');
                    if (i > 0) scheme = url.substring(0, i);
                    return blockNonHttpScheme(scheme, url);
                } catch (Exception ignored) { }
                return false;
            }

            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                if (url != null) pageHeaderStore.resetForPage(url);
                pageReady = false;
                pageStartAt = System.currentTimeMillis();
                // 页面已开始加载：取消加载看门狗
                pendingLoadSeq = -1;
                rebuildingForLoad = false;
                dlog("browser", "webview", "page", "page-start", "", url == null ? "" : url);
            }

            @Override
            public void onPageCommitVisible(WebView view, String url) {
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                try {
                    if (request != null && request.getUrl() != null) {
                        pageHeaderStore.record(request.getUrl().toString(), request.getRequestHeaders());
                    }
                } catch (Exception ignored) { }
                return null;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                long el = pageStartAt > 0 ? System.currentTimeMillis() - pageStartAt : 0;
                dlog("browser", "webview", "page", "page-finished", "",
                        (url == null ? "" : url) + " 耗时 " + el + "ms");
                injectPageScripts(url);
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (android.os.Build.VERSION.SDK_INT < 23) return;
                try {
                    if (request != null && request.isForMainFrame()) {
                        String code = error == null ? "" : String.valueOf(error.getErrorCode());
                        String desc = error == null ? "" : String.valueOf(error.getDescription());
                        dlog("browser", "webview", "page", "page-load-error", code,
                                desc + " " + (request.getUrl() == null ? "" : request.getUrl().toString()));
                    }
                } catch (Exception ignored) { }
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                String url = currentUrl == null ? "" : currentUrl;
                Log.w(TAG, "WebView 渲染进程崩溃，自动重建：" + url);
                pageReady = false;
                clearReportedData();
                try {
                    DebugLogStore.getInstance().add("browser", "webview", "webview", "render-process-gone", "crash",
                            "渲染进程崩溃" + (detail != null ? (detail.didCrash() ? "（崩溃）" : "（系统回收）") : "") + "：" + url,
                            "", "");
                } catch (Exception ignored) { }
                if (qjsHost != null && pageBridge != null) qjsHost.clearPageBridge(pageBridge);
                // 自动重建一次当前页面，避免页面卡死无法继续播放（用 url 变量，避免 currentUrl 已被关闭页面清空）
                final String targetUrl = url;
                try {
                    view.post(new Runnable() {
                        @Override public void run() {
                            if (!TextUtils.isEmpty(targetUrl)) rebuildWebViewAndLoad(targetUrl, "render-gone", "渲染进程崩溃后自动重建");
                        }
                    });
                } catch (Exception ignored) { }
                return true;
            }
        });

        webView.addJavascriptInterface(new NativePageBridge(), "__tvNativePage");
        webView.setBackgroundColor(Color.BLACK);
        if (webView.getParent() instanceof ViewGroup) {
            ((ViewGroup) webView.getParent()).removeView(webView);
        }
        webContainer.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void exitCustomFullscreen() {
        try {
            customViewContainer.removeAllViews();
            customViewContainer.setVisibility(View.GONE);
            if (webView != null) webView.setVisibility(View.VISIBLE);
        } catch (Exception ignored) { }
        if (customViewCallback != null) {
            try {
                customViewCallback.onCustomViewHidden();
            } catch (Exception ignored) { }
            customViewCallback = null;
        }
        isFullscreenCustom = false;
    }

    // ------------------------------------------------------------ 插件运行时与频道合并菜单

    private void refreshRuntime() {
        ensurePluginStore();
        JSONArray runtime = pluginStore.getEnabledPluginsRuntime();
        Map<String, Set<String>> domains = new HashMap<>();
        try {
            for (int i = 0; i < runtime.length(); i++) {
                JSONObject p = runtime.optJSONObject(i);
                if (p == null) continue;
                String pid = p.optString("id", "");
                if (pid.isEmpty()) continue;
                Set<String> set = new HashSet<>();
                JSONArray groups = p.optJSONArray("groups");
                if (groups != null) {
                    for (int gi = 0; gi < groups.length(); gi++) {
                        JSONObject g = groups.optJSONObject(gi);
                        if (g == null) continue;
                        JSONArray channels = g.optJSONArray("channels");
                        if (channels == null) continue;
                        for (int c = 0; c < channels.length(); c++) {
                            JSONObject ch = channels.optJSONObject(c);
                            if (ch == null) continue;
                            addChannelDomain(set, ch.optString("url", ""));
                            addChannelDomain(set, ch.optString("loginUrl", ""));
                        }
                    }
                }
                JSONArray doms = p.optJSONArray("domains");
                if (doms != null) {
                    for (int d = 0; d < doms.length(); d++) addExplicitDomain(set, doms.optString(d, ""));
                }
                domains.put(pid, set);
            }
        } catch (Exception e) {
            Log.w(TAG, "解析插件声明域失败", e);
        }
        pluginRuntime = runtime;
        pluginDomains = domains;
    }

    private JSONObject findRuntimePlugin(String pluginId) {
        if (TextUtils.isEmpty(pluginId)) return null;
        JSONArray rt = pluginRuntime;
        if (rt == null) return null;
        for (int i = 0; i < rt.length(); i++) {
            JSONObject p = rt.optJSONObject(i);
            if (p != null && pluginId.equals(p.optString("id", ""))) return p;
        }
        return null;
    }

    private boolean isApiVersionCompatible(int apiVersion) {
        // 内核契约版本 1：仅支持已声明的当前版本（更高版本降级运行，不注入脚本）
        return apiVersion >= 1 && apiVersion <= KERNEL_API_VERSION;
    }

    /** 运行时插件兼容性：apiVersion 与 minKernel 同时满足才注入脚本，否则按设计降级为内核默认。 */
    private boolean isRuntimeCompatible(JSONObject p) {
        if (p == null) return false;
        int apiVer = p.optInt("apiVersion", 1);
        int minKernel = p.optInt("minKernel", 0);
        return isApiVersionCompatible(apiVer) && minKernel <= PluginStore.KERNEL_VERSION;
    }

    private boolean hasCapability(String pluginId, String cap) {
        JSONObject p = findRuntimePlugin(pluginId);
        if (p == null) return false;
        if (!isRuntimeCompatible(p)) return false;
        JSONArray caps = p.optJSONArray("capabilities");
        if (caps == null) return false;
        for (int i = 0; i < caps.length(); i++) {
            if (cap.equals(caps.optString(i))) return true;
        }
        return false;
    }

    private void loadChannels() {
        drawerItems.clear();
        categoryNames.clear();
        ensurePluginStore();
        try {
            JSONObject menu = pluginStore.getMergedMenu();
            JSONArray cats = menu.optJSONArray("categories");
            if (cats != null) {
                for (int i = 0; i < cats.length(); i++) {
                    JSONObject c = cats.optJSONObject(i);
                    if (c == null) continue;
                    String tag = c.optString("tag", "");
                    String nm = c.optString("name", "");
                    if (!tag.isEmpty() && !nm.isEmpty()) categoryNames.put(tag, nm);
                }
            }
            JSONArray data = menu.optJSONArray("data");
            if (data == null) return;
            for (int i = 0; i < data.length(); i++) {
                JSONObject g = data.optJSONObject(i);
                if (g == null) continue;
                String gname = g.optString("name", "");
                String tag = g.optString("tag", "");
                String category = g.optString("category", "");
                String groupPluginId = g.optString("pluginId", "");
                JSONArray vods = g.optJSONArray("vods");
                if (vods == null) continue;
                for (int j = 0; j < vods.length(); j++) {
                    JSONObject v = vods.optJSONObject(j);
                    if (v == null) continue;
                    ChannelItem it = new ChannelItem();
                    it.name = v.optString("name", "");
                    it.url = v.optString("url", "");
                    it.loginUrl = v.optString("loginUrl", "");
                    it.selector = v.optString("autoNextSelector", "");
                    it.pluginId = v.optString("pluginId", groupPluginId);
                    it.site = v.optString("site", "");
                    it.tag = tag;
                    it.groupName = gname;
                    it.category = v.optString("category", category);
                    if (!it.url.isEmpty() && !it.name.isEmpty()) drawerItems.add(it);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "读取插件合并频道失败", e);
        }
    }

    private String categoryNameOf(String tag) {
        if (tag == null || tag.isEmpty()) return "未分类";
        String name = categoryNames.get(tag);
        return name != null ? name : tag;
    }

    // ------------------------------------------------------------ 频道抽屉（三分区）

    private void addDrawerBottomSpace() {
        View spacer = new View(this);
        spacer.setFocusable(false);
        spacer.setClickable(false);
        drawer.addView(spacer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(32)));
    }

    private void addHeaderRow(DrawerRow row, String text, int color, float size, int padTop, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(color);
        tv.setTextSize(size);
        tv.setLetterSpacing(0.06f);
        if (bold) tv.setTypeface(null, android.graphics.Typeface.BOLD);
        tv.setPadding(dp(20), dp(padTop), dp(20), dp(6));
        tv.setBackgroundColor(Color.TRANSPARENT);
        tv.setFocusable(false);
        tv.setClickable(false);
        drawer.addView(tv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        drawerRows.add(row);
        drawerViews.add(tv);
    }

    private void addItemRow(final DrawerRow data) {
        final int rowIndex = drawerRows.size();
        TextView row = new TextView(this);
        row.setText(data.name);
        row.setTextColor(Color.WHITE);
        row.setTextSize(18);
        row.setPadding(dp(24), dp(14), dp(20), dp(14));
        row.setSingleLine(true);
        row.setEllipsize(TextUtils.TruncateAt.END);
        row.setBackgroundColor(Color.TRANSPARENT);
        row.setSelected(false);
        row.setTag(Integer.valueOf(rowIndex));
        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                int idx = (Integer) v.getTag();
                if (idx < 0 || idx >= drawerRows.size()) return;
                drawerSelected = idx;
                activateSelectedDrawerRow();
            }
        });
        drawer.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        drawerRows.add(data);
        drawerViews.add(row);
    }

    private void buildDrawer() {
        if (drawer == null) return;
        drawer.removeAllViews();
        drawerViews.clear();
        drawerRows.clear();
        if (drawerItems.isEmpty()) {
            addHeaderRow(DrawerRow.header("提示"), "请先在 Web 端插件管理安装插件",
                    REQ_DRAWER_SUB, 16, 20, false);
            addDrawerBottomSpace();
            drawerSelected = -1;
            return;
        }
        // 主菜单只展示分类/分组与影视、频道名称；清晰度和选集在播放浮层中处理
        addHeaderRow(DrawerRow.header("影视 / 频道"), "影视 / 频道", REQ_DRAWER_ACCENT, 16, 14, true);
        rebuildDrawerTabs();
        drawerContextBar.removeAllViews();
        if (!drawerCategoryLabels.isEmpty()) {
            HorizontalScrollView row = buildTabRowView(DrawerRow.catTab(drawerCategoryIndex, drawerCategoryLabels.get(drawerCategoryIndex)),
                    drawerCategoryLabels, drawerCategoryIndex);
            drawerContextBar.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        if (!drawerGroups.isEmpty()) {
            HorizontalScrollView row2 = buildTabRowView(DrawerRow.groupTab(drawerGroupIndex, drawerGroups.get(drawerGroupIndex)),
                    drawerGroups, drawerGroupIndex);
            drawerContextBar.addView(row2, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        String selCat = drawerCategoryTags.isEmpty() ? "" : drawerCategoryTags.get(drawerCategoryIndex);
        String selGroup = drawerGroups.isEmpty() ? "" : drawerGroups.get(drawerGroupIndex);
        for (int i = 0; i < drawerItems.size(); i++) {
            ChannelItem it = drawerItems.get(i);
            String cat = it.category == null ? "" : it.category;
            String grp = drawerGroupName(it);
            if (!cat.equals(selCat)) continue;
            if (!drawerGroups.isEmpty() && !grp.equals(selGroup)) continue;
            addItemRow(DrawerRow.channel(i, it.name, it.url, it.pluginId));
        }
        addDrawerBottomSpace();
        if (drawerSelected < 0) {
            drawerSelected = firstFocusableRow();
        } else if (drawerSelected >= drawerRows.size() || drawerRows.get(drawerSelected).type == DrawerRow.TYPE_HEADER) {
            drawerSelected = firstFocusableRow();
        }
        updateDrawerHighlight();
    }

    private String drawerGroupName(ChannelItem it) {
        if (it == null) return "";
        if (!TextUtils.isEmpty(it.groupName)) return it.groupName;
        return categoryNameOf(it.category == null ? "" : it.category);
    }

    /** 重新计算一级分类、当前分类下二级分组列表，并钳制选中索引。 */
    private void rebuildDrawerTabs() {
        String oldCat = (drawerCategoryIndex >= 0 && drawerCategoryIndex < drawerCategoryTags.size())
                ? drawerCategoryTags.get(drawerCategoryIndex) : null;
        String oldGroup = (drawerGroupIndex >= 0 && drawerGroupIndex < drawerGroups.size())
                ? drawerGroups.get(drawerGroupIndex) : null;
        if (drawerResetGroupOnBuild) {
            oldGroup = null;
            drawerResetGroupOnBuild = false;
        }
        drawerCategoryTags.clear();
        drawerCategoryLabels.clear();
        for (int i = 0; i < drawerItems.size(); i++) {
            ChannelItem it = drawerItems.get(i);
            String cat = it.category == null ? "" : it.category;
            if (!drawerCategoryTags.contains(cat)) {
                drawerCategoryTags.add(cat);
                drawerCategoryLabels.add(categoryNameOf(cat));
            }
        }
        if (drawerCategoryTags.isEmpty()) {
            drawerCategoryTags.add("");
            drawerCategoryLabels.add("全部");
        }
        drawerCategoryIndex = 0;
        if (oldCat != null) {
            int idx = drawerCategoryTags.indexOf(oldCat);
            if (idx >= 0) drawerCategoryIndex = idx;
        }
        String selCat = drawerCategoryTags.get(drawerCategoryIndex);
        drawerGroups.clear();
        for (int i = 0; i < drawerItems.size(); i++) {
            ChannelItem it = drawerItems.get(i);
            String cat = it.category == null ? "" : it.category;
            if (!cat.equals(selCat)) continue;
            String g = drawerGroupName(it);
            if (!drawerGroups.contains(g)) drawerGroups.add(g);
        }
        drawerGroupIndex = 0;
        if (oldGroup != null) {
            int gi = drawerGroups.indexOf(oldGroup);
            if (gi >= 0) drawerGroupIndex = gi;
        }
        if (drawerGroupIndex >= drawerGroups.size()) drawerGroupIndex = 0;
        if (drawerCategoryIndex >= drawerCatalogSize()) drawerCategoryIndex = 0;
    }

    private int drawerCatalogSize() {
        return drawerCategoryTags.size();
    }

    /** 根据当前播放频道定位其分类/分组，用于打开抽屉时高亮所在分类页签。 */
    private void selectDrawerTabsForChannel(String url) {
        if (TextUtils.isEmpty(url) || drawerItems.isEmpty()) return;
        int found = -1;
        for (int i = 0; i < drawerItems.size(); i++) {
            ChannelItem it = drawerItems.get(i);
            if (matchesChannel(url, it.url)) { found = i; break; }
        }
        if (found < 0) return;
        ChannelItem it = drawerItems.get(found);
        String cat = it.category == null ? "" : it.category;
        int ci = drawerCategoryTags.indexOf(cat);
        if (ci >= 0) drawerCategoryIndex = ci;
        // 重新计算该分类下的分组
        drawerGroups.clear();
        for (int i = 0; i < drawerItems.size(); i++) {
            ChannelItem x = drawerItems.get(i);
            String xc = x.category == null ? "" : x.category;
            if (!xc.equals(cat)) continue;
            String g = drawerGroupName(x);
            if (!drawerGroups.contains(g)) drawerGroups.add(g);
        }
        int gi = drawerGroups.indexOf(drawerGroupName(it));
        drawerGroupIndex = gi >= 0 ? gi : 0;
    }

    /** 抽屉页签行：显示在固定上下文区，不进入列表的焦点行。 */
    private HorizontalScrollView buildTabRowView(final DrawerRow data, List<String> labels, int selectedIdx) {
        final int rowIndex = -1;
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        hsv.setFocusable(false);
        hsv.setClickable(false);
        LinearLayout ll = new LinearLayout(this);
        ll.setOrientation(LinearLayout.HORIZONTAL);
        ll.setPadding(dp(4), dp(5), dp(4), dp(5));
        hsv.addView(ll, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView selectedView = null;
        for (int i = 0; i < labels.size(); i++) {
            final boolean sel = i == selectedIdx;
            TextView t = new TextView(this);
            t.setText(labels.get(i));
            t.setTextSize(16);
            t.setSingleLine(true);
            t.setPadding(dp(16), dp(9), dp(16), dp(9));
            t.setTextColor(sel ? Color.WHITE : REQ_DRAWER_SUB);
            t.setTypeface(null, sel ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
            t.setBackgroundColor(sel ? REQ_DRAWER_HIGHLIGHT : Color.TRANSPARENT);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(dp(4), 0, dp(4), 0);
            ll.addView(t, lp);
            if (sel) selectedView = t;
        }
        final TextView ensureVisible = selectedView;
        if (ensureVisible != null) {
            final int[] attempts = new int[]{0};
            final Runnable scrollSelected = new Runnable() {
                @Override public void run() {
                    if (!hsv.isAttachedToWindow()) return;
                    int viewWidth = hsv.getWidth();
                    if ((viewWidth <= 0 || ensureVisible.getWidth() <= 0) && attempts[0]++ < 30) {
                        hsv.postDelayed(this, 50);
                        return;
                    }
                    if (viewWidth <= 0 || ensureVisible.getWidth() <= 0) return;
                    int target = ensureVisible.getLeft() + ll.getLeft();
                    int centered = target - (viewWidth - ensureVisible.getWidth()) / 2;
                    if (centered < 0) centered = 0;
                    int maxScroll = Math.max(0, ll.getWidth() + ll.getPaddingLeft() + ll.getPaddingRight() - viewWidth);
                    if (centered > maxScroll) centered = maxScroll;
                    final int targetScroll = centered;
                    hsv.post(new Runnable() {
                        @Override public void run() { hsv.scrollTo(targetScroll, 0); }
                    });
                }
            };
            hsv.post(scrollSelected);
        }
        return hsv;
    }

    private List<Integer> focusableRowIndices() {
        List<Integer> out = new ArrayList<>();
        for (int i = 0; i < drawerRows.size(); i++) {
            if (drawerRows.get(i).type != DrawerRow.TYPE_HEADER) out.add(Integer.valueOf(i));
        }
        return out;
    }

    private void updateDrawerHighlight() {
        for (int i = 0; i < drawerViews.size() && i < drawerRows.size(); i++) {
            View v = drawerViews.get(i);
            DrawerRow r = drawerRows.get(i);
            boolean selected = i == drawerSelected && drawerFocusZone == 0 && r.type != DrawerRow.TYPE_HEADER;
            if (r.type == DrawerRow.TYPE_CAT_TAB || r.type == DrawerRow.TYPE_GROUP_TAB) {
                v.setBackgroundColor(selected ? 0x33FFFFFF : Color.TRANSPARENT);
            } else {
                v.setBackgroundColor(selected ? REQ_DRAWER_HIGHLIGHT : Color.TRANSPARENT);
            }
            if (v instanceof TextView && r.type == DrawerRow.TYPE_QUALITY) {
                ((TextView) v).setTextColor(r.index == currentQualityIndex ? REQ_DRAWER_ACCENT : Color.WHITE);
            }
        }
        if (drawerFocusZone == 0 && drawerSelected >= 0 && drawerSelected < drawerViews.size()) {
            final View target = drawerViews.get(drawerSelected);
            drawerScroll.post(new Runnable() {
                @Override
                public void run() {
                    if (target.getParent() == null) return;
                    int viewH = drawerScroll.getHeight();
                    if (viewH <= 0) return;
                    int scrollY = drawerScroll.getScrollY();
                    int top = target.getTop();
                    int bottom = top + target.getHeight();
                    int margin = dp(18);
                    int desired = scrollY;
                    if (top < scrollY + margin) desired = Math.max(0, top - margin);
                    else if (bottom > scrollY + viewH - margin) desired = bottom - viewH + margin;
                    if (desired != scrollY) drawerScroll.smoothScrollTo(0, desired);
                }
            });
        }
    }

    private void moveDrawerSelection(int delta) {
        List<Integer> f = focusableRowIndices();
        if (f.isEmpty()) {
            drawerSelected = -1;
            return;
        }
        int pos = -1;
        for (int i = 0; i < f.size(); i++) {
            if (f.get(i).intValue() == drawerSelected) {
                pos = i;
                break;
            }
        }
        int nextPos;
        if (pos < 0) {
            nextPos = delta >= 0 ? 0 : f.size() - 1;
        } else {
            nextPos = (pos + delta) % f.size();
            if (nextPos < 0) nextPos += f.size();
        }
        drawerSelected = f.get(nextPos).intValue();
        updateDrawerHighlight();
    }

    private void toggleDrawer() {
        if (drawerOpen) {
            closeDrawer();
        } else {
            openDrawer();
        }
    }

    private void openDrawer() {
        closePlayerOverlays();
        refreshRuntime();
        loadChannels();
        refreshDynamicGroupsIfNeeded();
        selectDrawerTabsForChannel(currentUrl);
        buildDrawer();
        selectCurrentChannelRow();
        drawerOpen = true;
        if (pendingDrawerFocusZone >= 0) {
            drawerFocusZone = pendingDrawerFocusZone;
            pendingDrawerFocusZone = 0;
        }
        drawerOverlay.setVisibility(View.VISIBLE);
        drawerScroll.setVisibility(View.VISIBLE);
        drawerScroll.bringToFront();
        rebuildDrawerFocusStructure();
    }

    private void refreshDynamicGroupsIfNeeded() {
        try {
            ensurePluginStore();
            JSONObject menu = pluginStore.getMergedMenu();
            JSONArray data = menu.optJSONArray("data");
            if (data == null) return;
            CatalogManager cm = CatalogManager.getInstance();
            cm.init(this);
            long now = System.currentTimeMillis();
            for (int i = 0; i < data.length(); i++) {
                final JSONObject g = data.optJSONObject(i);
                if (g == null || !g.optBoolean("dynamic", false)) continue;
                if (!CatalogManager.shouldRefresh(g, now, false, g.optBoolean("stale", false))) continue;
                final String pid = g.optString("pluginId", "");
                final String gid = g.optString("groupId", "");
                if (pid.isEmpty() || gid.isEmpty()) continue;
                cm.refresh(this, pid, gid, false, new QuickJsRuntimeHost.Callback() {
                    @Override public void onResult(boolean ok, String payloadJson, String code, String message, String stack) {
                        runOnUiThread(new Runnable() {
                            @Override public void run() {
                                refreshRuntime();
                                loadChannels();
                                selectDrawerTabsForChannel(currentUrl);
                                buildDrawer();
                                if (drawerOpen) updateDrawerHighlight();
                            }
                        });
                    }
                });
            }
        } catch (Exception ignored) { }
    }

    private void closeDrawer() {
        drawerOpen = false;
        drawerOverlay.setVisibility(View.GONE);
        drawerScroll.setVisibility(View.GONE);
    }

    /** 抽屉在某 nav epoch 首次打开且尚无上报数据时，调用一次 episodes/qualities 能力拉取（若已声明）。 */
    private void maybePullDrawerData() {
        if (TextUtils.isEmpty(currentPluginId) || qjsHost == null) return;
        if (episodes.isEmpty() && episodesPullEpoch != pageEpoch && qjsHost.hasCapability(currentPluginId, "episodes")) {
            episodesPullEpoch = pageEpoch;
            pullList("episodes");
        }
        if (qualities.isEmpty() && qualitiesPullEpoch != pageEpoch && qjsHost.hasCapability(currentPluginId, "qualities")) {
            qualitiesPullEpoch = pageEpoch;
            pullList("qualities");
        }
    }

    private void pullList(final String kind) {
        final String pid = currentPluginId;
        qjsHost.callExport(pid, kind, "[]", "player", "", "", "{}", 5000, new QuickJsRuntimeHost.Callback() {
            @Override public void onResult(boolean ok, String payloadJson, String code, String message, String stack) {
                if (!ok) {
                    resetPullEpochIfStillSame(pid, kind);
                    return;
                }
                try {
                    Object v = new org.json.JSONTokener(payloadJson == null ? "null" : payloadJson).nextValue();
                    if (!(v instanceof JSONArray)) { resetPullEpochIfStillSame(pid, kind); return; }
                    final JSONArray arr = (JSONArray) v;
                    if (arr.length() == 0) { resetPullEpochIfStillSame(pid, kind); return; }
                    runOnUiThread(new Runnable() { @Override public void run() {
                        if (!pid.equals(currentPluginId)) return;
                        if ("episodes".equals(kind) && episodes.isEmpty()) {
                            List<JSONObject> parsed = new ArrayList<>();
                            if (validateEpisodeList(arr, parsed) == null && !parsed.isEmpty()) {
                                episodes.addAll(parsed);
                                episodesEpoch = pageEpoch;
                                if (episodeSheetOpen) renderEpisodeSheet();
                            } else {
                                episodesPullEpoch = -1;
                            }
                        } else if ("qualities".equals(kind) && qualities.isEmpty()) {
                            List<String> names = new ArrayList<>();
                            int[] cur = new int[]{-1};
                            if (validateQualityList(arr, names, cur) == null && !names.isEmpty()) {
                                qualities.addAll(names);
                                qualitiesEpoch = pageEpoch;
                                if (hudOpen) rebuildHudQualities();
                            } else {
                                qualitiesPullEpoch = -1;
                            }
                        }
                    }});
                } catch (Exception ignored) { resetPullEpochIfStillSame(pid, kind); }
            }
        });
    }

    private void resetPullEpochIfStillSame(final String pid, final String kind) {
        runOnUiThread(new Runnable() { @Override public void run() {
            if (!pid.equals(currentPluginId)) return;
            if ("episodes".equals(kind)) episodesPullEpoch = -1;
            else if ("qualities".equals(kind)) qualitiesPullEpoch = -1;
        }});
    }

    private void selectCurrentChannelRow() {
        drawerSelected = -1;
        List<Integer> f = focusableRowIndices();
        if (f.isEmpty()) return;
        // 优先当前播放频道（同插件 + URL 匹配），其次 URL 匹配，再次首个频道行
        for (int i = 0; i < drawerRows.size(); i++) {
            DrawerRow r = drawerRows.get(i);
            if (r.type != DrawerRow.TYPE_CHANNEL) continue;
            ChannelItem it = (r.index >= 0 && r.index < drawerItems.size()) ? drawerItems.get(r.index) : null;
            boolean pluginMatch = TextUtils.isEmpty(currentPluginId) || currentPluginId.equals(r.pluginId);
            if (it != null && pluginMatch && matchesChannel(currentUrl, it.url)) {
                drawerSelected = i;
                break;
            }
        }
        if (drawerSelected < 0) {
            for (int i = 0; i < drawerRows.size(); i++) {
                DrawerRow r = drawerRows.get(i);
                if (r.type == DrawerRow.TYPE_CHANNEL && matchesChannel(currentUrl, r.url)) {
                    drawerSelected = i;
                    break;
                }
            }
        }
        if (drawerSelected < 0) {
            for (int i = 0; i < drawerRows.size(); i++) {
                if (drawerRows.get(i).type == DrawerRow.TYPE_CHANNEL) {
                    drawerSelected = i;
                    break;
                }
            }
        }
        if (drawerSelected < 0) drawerSelected = f.get(0).intValue();
        updateDrawerHighlight();
    }

    /** 遥控器焦点模型：列表上下移动；顶部向上进入分组/一级页签；页签左右切换；底部向下循环到顶部。 */
    private void moveDrawerDown(int delta) {
        if (drawerFocusZone == 0) {
            if (delta < 0) {
                List<Integer> f = focusableRowIndices();
                if (!f.isEmpty() && drawerSelected == f.get(0).intValue()) {
                    drawerFocusZone = drawerGroups.size() > 1 ? 2 : (drawerCategoryTags.size() > 1 ? 1 : 0);
                    if (drawerFocusZone == 0) {
                        drawerSelected = f.get(f.size() - 1).intValue();
                    }
                    updateDrawerHighlight();
                    rebuildDrawerFocusStructure();
                    return;
                }
            }
            moveDrawerSelection(delta);
            return;
        }
        if (drawerFocusZone == 2) {
            if (delta < 0) {
                drawerFocusZone = drawerCategoryTags.size() > 1 ? 1 : 2;
            } else {
                drawerFocusZone = 0;
                if (drawerSelected < 0 || drawerSelected >= drawerRows.size()) drawerSelected = firstFocusableRow();
            }
            updateDrawerHighlight();
            rebuildDrawerFocusStructure();
            return;
        }
        if (drawerFocusZone == 1) {
            if (delta > 0) {
                drawerFocusZone = drawerGroups.size() > 1 ? 2 : 0;
                if (drawerFocusZone == 0 && (drawerSelected < 0 || drawerSelected >= drawerRows.size())) {
                    drawerSelected = firstFocusableRow();
                }
            }
            updateDrawerHighlight();
            rebuildDrawerFocusStructure();
        }
    }

    private void moveDrawerHorizontal(int delta) {
        if (drawerFocusZone == 0) {
            // 列表中左右键直接切换一级分类
            if (drawerCategoryTags.size() <= 1) return;
            drawerCategoryIndex = (drawerCategoryIndex + delta + drawerCategoryTags.size()) % drawerCategoryTags.size();
            drawerGroupIndex = 0;
            drawerResetGroupOnBuild = true;
            buildDrawer();
            selectCurrentChannelRow();
            updateDrawerHighlight();
            rebuildDrawerFocusStructure();
            return;
        }
        if (drawerFocusZone == 2) {
            if (drawerGroups.isEmpty()) { drawerFocusZone = 1; rebuildDrawerFocusStructure(); return; }
            drawerGroupIndex = (drawerGroupIndex + delta + drawerGroups.size()) % drawerGroups.size();
            buildDrawer();
            selectCurrentChannelRow();
            updateDrawerHighlight();
            rebuildDrawerFocusStructure();
            return;
        }
        if (drawerFocusZone == 1) {
            if (drawerCategoryTags.isEmpty()) return;
            drawerCategoryIndex = (drawerCategoryIndex + delta + drawerCategoryTags.size()) % drawerCategoryTags.size();
            drawerGroupIndex = 0;
            drawerResetGroupOnBuild = true;
            buildDrawer();
            selectCurrentChannelRow();
            updateDrawerHighlight();
            rebuildDrawerFocusStructure();
        }
    }

    private int firstFocusableRow() {
        List<Integer> f = focusableRowIndices();
        return f.isEmpty() ? -1 : f.get(0).intValue();
    }

    private void rebuildDrawerFocusStructure() {
        // 根据层级焦点重建页签视觉状态（页签不在列表行中，仅刷新上下文区）
        if (drawerContextBar == null) return;
        drawerContextBar.removeAllViews();
        if (!drawerCategoryLabels.isEmpty()) {
            HorizontalScrollView row = buildTabRowView(DrawerRow.catTab(drawerCategoryIndex, drawerCategoryLabels.get(drawerCategoryIndex)),
                    drawerCategoryLabels, drawerCategoryIndex);
            row.setBackgroundColor(drawerFocusZone == 1 ? Color.argb(0x33, 0x63, 0xC7, 0xFF) : Color.TRANSPARENT);
            drawerContextBar.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        if (!drawerGroups.isEmpty()) {
            HorizontalScrollView row2 = buildTabRowView(DrawerRow.groupTab(drawerGroupIndex, drawerGroups.get(drawerGroupIndex)),
                    drawerGroups, drawerGroupIndex);
            row2.setBackgroundColor(drawerFocusZone == 2 ? Color.argb(0x33, 0x63, 0xC7, 0xFF) : Color.TRANSPARENT);
            drawerContextBar.addView(row2, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
    }

    private void focusDrawerRowByType(int type) {
        for (int i = 0; i < drawerRows.size(); i++) {
            if (drawerRows.get(i).type == type) {
                drawerSelected = i;
                updateDrawerHighlight();
                return;
            }
        }
        selectCurrentChannelRow();
    }

    private void rebuildDrawerPreserveSelection() {
        if (drawer == null) return;
        DrawerRow old = (drawerSelected >= 0 && drawerSelected < drawerRows.size())
                ? drawerRows.get(drawerSelected) : null;
        buildDrawer();
        if (old != null) {
            for (int i = 0; i < drawerRows.size(); i++) {
                DrawerRow r = drawerRows.get(i);
                if (r.type == old.type && r.index == old.index && TextUtils.equals(r.name, old.name)) {
                    drawerSelected = i;
                    updateDrawerHighlight();
                    return;
                }
            }
        }
        selectCurrentChannelRow();
    }

    private void activateSelectedDrawerRow() {
        if (drawerFocusZone != 0) {
            drawerFocusZone = 0;
            updateDrawerHighlight();
            rebuildDrawerFocusStructure();
            return;
        }
        if (drawerSelected < 0 || drawerSelected >= drawerRows.size()) return;
        DrawerRow r = drawerRows.get(drawerSelected);
        if (r.type == DrawerRow.TYPE_HEADER) return;
        switch (r.type) {
            case DrawerRow.TYPE_QUALITY: {
                final int idx = r.index;
                closeDrawer();
                invokeCapability("setQuality", "[" + idx + "]");
                break;
            }
            case DrawerRow.TYPE_EPISODE: {
                JSONObject ep = r.episode;
                if (ep == null && r.index >= 0 && r.index < episodes.size()) ep = episodes.get(r.index);
                closeDrawer();
                if (ep != null) invokeCapability("playEpisode", "[" + ep.toString() + "]");
                break;
            }
            case DrawerRow.TYPE_CHANNEL:
                switchToChannel(r.index);
                break;
        }
    }

    private void switchToChannel(int idx) {
        if (idx < 0 || idx >= drawerItems.size()) return;
        ChannelItem it = drawerItems.get(idx);
        closeDrawer();
        if (isFullscreenCustom) {
            exitCustomFullscreen();
        }
        // 先记录旧页面（旧插件归属）到历史栈，再按新频道 pluginId 切换插件并打开
        if (!TextUtils.isEmpty(currentUrl) && !currentUrl.equals(it.url)) {
            pushHistoryEntry(currentUrl, currentPluginId);
        }
        applyChannelPlugin(it.pluginId);
        openUrl(it.url, false, it.pluginId);
    }

    /** 插件归属切换：不同则清空上报数据、销毁旧 iframe，待页面加载后重建；相同保持。 */
    private void applyChannelPlugin(String pluginId) {
        String pid = pluginId == null ? "" : pluginId.trim();
        if (pid.equals(currentPluginId)) return;
        String old = currentPluginId;
        if (qjsHost != null && !TextUtils.isEmpty(old) && !old.equals(pid)) qjsHost.invalidatePlugin(old);
        currentPluginId = pid;
        currentChannel = null;
        clearReportedData();
        destroyPluginFrame();
    }

    private void clearReportedData() {
        episodes.clear();
        qualities.clear();
        currentQualityIndex = -1;
        episodesEpoch = -1;
        qualitiesEpoch = -1;
        episodesPullEpoch = -1;
        qualitiesPullEpoch = -1;
        if (hudOpen) rebuildHudQualities();
        if (episodeSheetOpen) renderEpisodeSheet();
    }

    private void destroyPluginFrame() {
        pageReady = false;
    }

    private void pushHistoryEntry(String url, String pluginId) {
        if (TextUtils.isEmpty(url)) return;
        historyStack.add(new HistoryEntry(url, pluginId));
        if (historyStack.size() > 50) {
            historyStack.remove(0);
        }
    }

    // ------------------------------------------------------------ 打开/回退/频道匹配

    private void openUrl(String url, boolean pushHistory) {
        openUrl(url, pushHistory, "");
    }

    private void openUrl(String url, boolean pushHistory, String pluginHint) {
        if (url != null) pageHeaderStore.resetForPage(url);
        if (TextUtils.isEmpty(url)) return;
        closePlayerOverlays();
        url = url.trim();
        if (pushHistory && !TextUtils.isEmpty(currentUrl) && !currentUrl.equals(url)) {
            pushHistoryEntry(currentUrl, currentPluginId);
        }
        String outgoingPage = !TextUtils.isEmpty(currentPageUrl) ? currentPageUrl : currentUrl;
        ChannelItem prevChannel = currentChannel;
        ChannelItem ch = findChannel(url, pluginHint);
        String pid = !TextUtils.isEmpty(pluginHint) ? pluginHint
                : (ch != null && !TextUtils.isEmpty(ch.pluginId) ? ch.pluginId : currentPluginId);
        boolean samePlugin = pid != null && pid.equals(currentPluginId);
        if (!TextUtils.isEmpty(pid)) {
            applyChannelPlugin(pid);
        }
        currentUrl = url;
        if (ch != null) {
            currentName = ch.name;
            currentChannel = ch;
        } else if (samePlugin && prevChannel != null && pid.equals(prevChannel.pluginId)) {
            // 同插件内跳转（重定向/插件 navigate）：会话频道上下文保持不变
            currentChannel = prevChannel;
        } else if (!TextUtils.isEmpty(pid)) {
            currentChannel = firstChannelOfPlugin(pid);
            if (currentChannel != null) currentName = currentChannel.name;
        }
        previousPageUrl = TextUtils.isEmpty(outgoingPage) ? "" : outgoingPage;
        currentPageUrl = "";
        dlog(pid, "player", "page", "open-url", "", url + " plugin=" + pid);
        loadUrlWithWatchdog(url);
    }

    private void navigateBack() {
        if (!historyStack.isEmpty()) {
            HistoryEntry back = historyStack.remove(historyStack.size() - 1);
            String outgoing = !TextUtils.isEmpty(currentPageUrl) ? currentPageUrl : currentUrl;
            previousPageUrl = TextUtils.isEmpty(outgoing) ? "" : outgoing;
            ChannelItem prevChannel = currentChannel;
            applyChannelPlugin(back.pluginId);
            currentUrl = back.url;
            ChannelItem ch = findChannel(back.url, back.pluginId);
            if (ch == null && prevChannel != null && back.pluginId.equals(prevChannel.pluginId)) {
                ch = prevChannel;
            }
            if (ch == null) ch = firstChannelOfPlugin(back.pluginId);
            currentChannel = ch;
            currentName = ch != null ? ch.name : "";
            currentPageUrl = "";
            loadUrlWithWatchdog(back.url);
            return;
        }
        finish();
    }

    /** 频道匹配：精确相等，或同源且一方路径是另一方前缀（兼容登录/重定向后的 URL 变化）。 */
    private ChannelItem findChannel(String pageUrl) {
        return findChannel(pageUrl, "");
    }

    private ChannelItem findChannel(String pageUrl, String pluginIdHint) {
        if (TextUtils.isEmpty(pageUrl)) return null;
        String hint = pluginIdHint == null ? "" : pluginIdHint.trim();
        ChannelItem first = null;
        for (ChannelItem it : drawerItems) {
            if (!matchesChannel(pageUrl, it.url)) continue;
            if (first == null) first = it;
            if (!hint.isEmpty() && hint.equals(it.pluginId)) return it;
        }
        return first;
    }

    private ChannelItem firstChannelOfPlugin(String pluginId) {
        if (TextUtils.isEmpty(pluginId)) return null;
        for (ChannelItem it : drawerItems) {
            if (pluginId.equals(it.pluginId)) return it;
        }
        return null;
    }

    private static String stripTrailingSlash(String s) {
        String t = s == null ? "" : s.trim();
        while (t.endsWith("/") && t.length() > 1) {
            t = t.substring(0, t.length() - 1);
        }
        return t;
    }

    private static boolean matchesChannel(String pageUrl, String channelUrl) {
        String p = stripTrailingSlash(pageUrl);
        String c = stripTrailingSlash(channelUrl);
        if (p.isEmpty() || c.isEmpty()) return false;
        if (p.equals(c)) return true;
        if (!sameOrigin(p, c)) return false;
        // 前缀匹配必须落在分隔符边界，避免 /live/cctv1 误匹配 /live/cctv10、?id=1 误匹配 ?id=11
        return pathPrefixMatch(p, c) || pathPrefixMatch(c, p);
    }

    /** longer 以 prefix 开头且边界字符是分隔符（/ ? # & =）或长度相等。 */
    private static boolean pathPrefixMatch(String longer, String prefix) {
        if (!longer.startsWith(prefix)) return false;
        if (longer.length() == prefix.length()) return true;
        char n = longer.charAt(prefix.length());
        return n == '/' || n == '?' || n == '#' || n == '&' || n == '=';
    }

    /** 判断当前 URL 是否属于某频道配置的 loginUrl（同源且路径前缀一致）→ 登录期间开启第三方 Cookie。 */
    private void updateLoginMode(String url) {
        boolean inLogin = false;
        for (ChannelItem it : drawerItems) {
            if (!it.loginUrl.isEmpty() && matchesLogin(url, it.loginUrl)) {
                inLogin = true;
                break;
            }
        }
        if (inLogin) {
            loginMode = true;
            applyThirdPartyCookies(true);
        } else if (loginMode) {
            // 仍处于登录流程的跨域跳转（OAuth/验证码）时保持开启；仅当回到原频道时关闭
            boolean isChannel = false;
            for (ChannelItem it : drawerItems) {
                if (matchesChannel(url, it.url)) {
                    isChannel = true;
                    break;
                }
            }
            if (isChannel) {
                loginMode = false;
                applyThirdPartyCookies(false);
            }
        }
    }

    /**
     * 登录页判定（比同源更精确）：同源且满足其一——
     * loginUrl 未指定路径（仅域）或当前页路径以 loginUrl 路径开头（如 /login、/passport/...）。
     * 避免与登录页同域的普通频道页被误判为登录页。
     */
    private static boolean matchesLogin(String pageUrl, String loginUrl) {
        if (!sameOrigin(pageUrl, loginUrl)) {
            return false;
        }
        try {
            String lp = Uri.parse(loginUrl).getPath();
            String pp = Uri.parse(pageUrl).getPath();
            if (lp == null || lp.isEmpty() || "/".equals(lp)) {
                return true;
            }
            if (pp == null) {
                return false;
            }
            // 路径段边界：/login 不应匹配 /login2、/loginbox
            String lpSlash = lp.endsWith("/") ? lp : lp + "/";
            return pp.equals(lp) || pp.startsWith(lpSlash);
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean sameOrigin(String a, String b) {
        try {
            Uri ua = Uri.parse(a);
            Uri ub = Uri.parse(b);
            String ha = ua.getHost();
            String hb = ub.getHost();
            return ha != null && ha.equalsIgnoreCase(hb)
                    && String.valueOf(ua.getScheme()).equalsIgnoreCase(String.valueOf(ub.getScheme()));
        } catch (Exception e) {
            return false;
        }
    }

    private void applyThirdPartyCookies(boolean enable) {
        try {
            if (webView != null) {
                CookieManager.getInstance().setAcceptThirdPartyCookies(webView, enable);
            }
        } catch (Exception ignored) { }
    }

    // ------------------------------------------------------------ 页面加载与内核注入

    private void injectPageScripts(String url) {
        if (webView == null) return;
        if (url == null || url.startsWith("about:")) return;
        updateLoginMode(url);
        currentPageUrl = url;
        if (currentChannel == null) {
            ChannelItem ch0 = findChannel(url, currentPluginId);
            if (ch0 != null) currentChannel = ch0;
        }
        if (TextUtils.isEmpty(currentPluginId)) {
            ChannelItem ch = findChannel(url, "");
            if (ch != null && !TextUtils.isEmpty(ch.pluginId)) currentPluginId = ch.pluginId;
        }
        pageEpoch++;
        clearReportedData();
        try {
            JSONObject cfg = new JSONObject();
            cfg.put("autoNext", autoNext);
            ChannelItem ch = currentChannel;
            cfg.put("autoNextSelector", ch != null && isValidSelector(ch.selector) ? ch.selector : "");
            String js = "window.__tvPageConfig=" + jsonForJs(cfg) + ";\n"
                    + buildFullscreenEngineJs() + "\n" + PageAgentScript.JS;
            pageReady = false;
            webView.evaluateJavascript(js, null);
            dlog("browser", "webview", "page", "page-agent-injected", "",
                    "epoch=" + pageEpoch + " " + (url == null ? "" : url));
        } catch (Exception e) {
            pageReady = false;
            dlog("browser", "webview", "page", "page-agent-inject-error", "error", String.valueOf(e.getMessage()));
            Log.w(TAG, "注入 Page Agent 失败", e);
        }
    }

    private static String jsonForJs(Object o) {
        if (o == null) return "null";
        String s = o.toString();
        return s.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
    }

    private static boolean isValidSelector(String s) {
        if (s == null || s.isEmpty() || s.length() > 256) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\'' || c == '\\' || c == '<' || c == '>' || c == '\r' || c == '\n') return false;
        }
        return true;
    }

    private static boolean isValidPluginId(String id) {
        return id != null && id.matches(PLUGIN_ID_PATTERN);
    }

    // ------------------------------------------------------------ 声明域 / eTLD+1

    private static String hostOfUrl(String url) {
        if (url == null) return "";
        String u = url.trim();
        if (u.isEmpty()) return "";
        if (!u.contains("://")) return "";
        try {
            URL parsed = new URL(u);
            String h = parsed.getHost();
            return h == null ? "" : h.toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            try {
                String h = Uri.parse(u).getHost();
                return h == null ? "" : h.toLowerCase(Locale.ROOT);
            } catch (Exception e2) {
                return "";
            }
        }
    }

    private static void addChannelDomain(Set<String> set, String url) {
        String host = hostOfUrl(url);
        if (host.isEmpty()) return;
        String d = etldPlusOne(host);
        if (!d.isEmpty()) set.add(d);
    }

    private static void addExplicitDomain(Set<String> set, String raw) {
        if (raw == null) return;
        String host = raw.trim().toLowerCase(Locale.ROOT);
        if (host.isEmpty()) return;
        if (host.contains("://")) host = hostOfUrl(host);
        while (host.startsWith(".")) host = host.substring(1);
        int slash = host.indexOf('/');
        if (slash >= 0) host = host.substring(0, slash);
        int colon = host.indexOf(':');
        if (colon >= 0) host = host.substring(0, colon);
        if (!host.isEmpty()) set.add(host);
    }

    /** 内置简化 PublicSuffixList 的 eTLD+1 计算（覆盖 co.uk / github.io 等常见多级后缀）。 */
    static String etldPlusOne(String host) {
        if (host == null) return "";
        String h = host.toLowerCase(Locale.ROOT).trim();
        while (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        if (h.isEmpty() || h.indexOf(':') >= 0) return h;
        if (h.matches("\\d{1,3}(\\.\\d{1,3}){3}")) return h;
        String[] parts = h.split("\\.");
        if (parts.length <= 2) return h;
        String last2 = parts[parts.length - 2] + "." + parts[parts.length - 1];
        if (MULTI_TLDS.contains(last2)) {
            return parts[parts.length - 3] + "." + last2;
        }
        return last2;
    }

    private boolean hostDeclared(String pluginId, String host) {
        if (TextUtils.isEmpty(pluginId) || TextUtils.isEmpty(host)) return false;
        String h = host.toLowerCase(Locale.ROOT);
        ChannelItem cur = currentChannel;
        if (cur != null && pluginId.equals(currentPluginId)) {
            String chHost = hostOfUrl(cur.url);
            if (!chHost.isEmpty() && (h.equals(etldPlusOne(chHost)) || h.endsWith("." + etldPlusOne(chHost)))) return true;
            String lh = hostOfUrl(cur.loginUrl);
            if (!lh.isEmpty() && (h.equals(etldPlusOne(lh)) || h.endsWith("." + etldPlusOne(lh)))) return true;
        }
        Map<String, Set<String>> map = pluginDomains;
        Set<String> ds = map == null ? null : map.get(pluginId);
        if (ds == null) return false;
        for (String d : ds) {
            if (h.equals(d) || h.endsWith("." + d)) return true;
        }
        return false;
    }

    private boolean isDeclaredDomain(String pluginId, String url) {
        return hostDeclared(pluginId, hostOfUrl(url));
    }

    // ------------------------------------------------------------ 自动全屏引擎（共享）

    /**
     * 自动全屏脚本块（独立于自动播放）：
     * - 多次重试尝试（覆盖视频延迟加载/控件延迟出现的网站）
     * - 步骤：点击页面「全屏」按钮 → 真实触摸点击全屏按钮（授予 user activation，
     *   Chrome 83 WebView 的 requestFullscreen 需要手势）→ requestFullscreen → CSS 伪全屏兜底
     * - 仅在 video 就绪后尝试；已处于全屏或用户手动退出全屏（EXITED）后不再强制
     */
    private static String buildFullscreenEngineJs() {
        return "(function(){\n"
                + "if(window.__tvFullscreenEngine){return;}window.__tvFullscreenEngine=true;\n"
                + "var attempts=0,EXITED=false,CSS_FS=false,FS_VIDEO=null,lastTry=0,FS_ANCESTORS=[];\n"
                + "function visible(el){try{var r=el.getBoundingClientRect();var s=getComputedStyle(el);return r.width>0&&r.height>0&&s.display!=='none'&&s.visibility!=='hidden'&&s.opacity!=='0';}catch(e){return false;}}\n"
                + "function collectVideos(root,out,shadowOnly){try{var vs=root.querySelectorAll('video');for(var i=0;i<vs.length;i++)out.push(vs[i]);}catch(e){}\n"
                + "  try{var els=root.querySelectorAll('*');for(var j=0;j<els.length;j++){var sr=els[j].shadowRoot;if(sr)collectVideos(sr,out,true);}}catch(e2){}}\n"
                + "function findVideo(){var pv=null;try{pv=window.__tvPageAgent&&window.__tvPageAgent.currentVideo?window.__tvPageAgent.currentVideo():null;}catch(e){pv=null;}if(pv&&visible(pv))return pv;var vw=window.innerWidth||document.documentElement.clientWidth||1920;var vh=window.innerHeight||document.documentElement.clientHeight||1080;var vs=[];collectVideos(document,vs,false);var best=null,bestScore=0;for(var i=0;i<vs.length;i++){var v=vs[i];if(!visible(v))continue;try{var r=v.getBoundingClientRect();var iw=Math.max(0,Math.min(r.right,vw)-Math.max(r.left,0));var ih=Math.max(0,Math.min(r.bottom,vh)-Math.max(r.top,0));var vis=iw*ih;if(vis<=0)continue;var sc=vis+(r.width*r.height)/10000;if(sc>bestScore){bestScore=sc;best=v;}}catch(e){}}return best;}\n"
                + "function nativeFs(){try{var n=!!(document.fullscreenElement||document.webkitFullscreenElement||document.mozFullScreenElement||document.msFullscreenElement);return n;}catch(e){return false;}}\n"
                + "function injectCss(){if(document.getElementById('__tvfs_style'))return;var st=document.createElement('style');st.id='__tvfs_style';st.textContent='[data-tvfs=\"1\"]{position:fixed!important;z-index:2147483647!important;width:100vw!important;height:100vh!important;top:0!important;left:0!important;right:0!important;bottom:0!important;margin:0!important;background:#000!important;object-fit:contain!important;}'\n"
                + "  +'video[data-tvfs=\"1\"]{width:100vw!important;height:100vh!important;max-width:none!important;max-height:none!important;object-fit:contain!important;background:#000!important;}'\n"
                + "  +'html[data-tvfs-html=\"1\"],html[data-tvfs-html=\"1\"] body{overflow:hidden!important;}'\n"
                + "  +'video::-webkit-media-controls{display:none!important;}video::-webkit-media-controls-enclosure{display:none!important;}video::-webkit-media-controls-panel{display:none!important;}';"
                + "(document.head||document.documentElement).appendChild(st);}\n"
                + "function flattenAncestors(v){try{var el=v.parentElement;while(el&&el!==document.documentElement){var saved={el:el,style:el.getAttribute('style')||''};FS_ANCESTORS.push(saved);var cs=getComputedStyle(el);if(cs.transform&&cs.transform!=='none')el.style.setProperty('transform','none','important');if(cs.filter&&cs.filter!=='none')el.style.setProperty('filter','none','important');if(cs.perspective&&cs.perspective!=='none')el.style.setProperty('perspective','none','important');if(cs.backdropFilter&&cs.backdropFilter!=='none')el.style.setProperty('backdrop-filter','none','important');if(cs.willChange&&cs.willChange!=='auto')el.style.setProperty('will-change','auto','important');el.style.setProperty('contain','none','important');el.style.setProperty('z-index','2147483647','important');if(cs.position==='static')el.style.setProperty('position','relative','important');el=el.parentElement;}}catch(e){}}\n"
                + "function restoreAncestors(){try{for(var i=0;i<FS_ANCESTORS.length;i++){var x=FS_ANCESTORS[i];if(x.style)x.el.setAttribute('style',x.style);else x.el.removeAttribute('style');}}catch(e){}FS_ANCESTORS=[];}\n"
                + "function cssFakeFullscreen(v){try{if(!v)return false;injectCss();if(v.dataset.tvfs!=='1'){v.__tvfsOld=v.getAttribute('style')||'';v.dataset.tvfs='1';}flattenAncestors(v);FS_VIDEO=v;document.documentElement.dataset.tvfsHtml='1';CSS_FS=true;return true;}catch(e){return false;}}\n"
                + "function cssExit(){try{var els=document.querySelectorAll('[data-tvfs]');for(var i=0;i<els.length;i++){var e=els[i];e.style.cssText=e.__tvfsOld||'';try{delete e.dataset.tvfs;}catch(x){}}restoreAncestors();try{delete document.documentElement.dataset.tvfsHtml;}catch(x3){}CSS_FS=false;FS_VIDEO=null;return true;}catch(e){return false;}}\n"
                + "function tryFullscreen(){if(EXITED||nativeFs()||CSS_FS)return;var now=Date.now();if(now-lastTry<1500&&attempts>0)return;lastTry=now;var v=findVideo();if(!v)return;if(!(v.readyState>=2)&&!(v.currentTime>0))return;attempts++;try{cssFakeFullscreen(v);}catch(e){}}\n"
                + "function tick(){try{if(CSS_FS&&FS_VIDEO){var cur=findVideo();if(!document.contains(FS_VIDEO)||!visible(FS_VIDEO)||(cur&&cur!==FS_VIDEO)){cssExit();}}tryFullscreen();}catch(e){}}\n"
                + "document.addEventListener('fullscreenchange',function(){if(!nativeFs()&&!CSS_FS)EXITED=true;});\n"
                + "window.__tvFsExit=function(){EXITED=true;};\n"
                + "window.__tvFullscreen={request:function(){EXITED=false;lastTry=0;attempts=0;if(CSS_FS)cssExit();tick();},autoRequest:function(){if(EXITED||nativeFs()||CSS_FS)return;tryFullscreen();},try:tick,exit:function(){var had=false;try{if(document.fullscreenElement||document.webkitFullscreenElement){had=true;if(document.exitFullscreen)document.exitFullscreen();else if(document.webkitExitFullscreen)document.webkitExitFullscreen();}}catch(e){}if(CSS_FS){had=cssExit()||had;}if(had)EXITED=true;return had;},isFull:function(){return nativeFs()||CSS_FS;}};\n"
                + "setInterval(tick,1500);\n"
                + "})();";
    }

    // ------------------------------------------------------------ 插件内核运行时（主页面）、沙箱 BOOTSTRAP（iframe）

    // 供 PageBridgeImpl 校验 episodes/qualities 参数
    private String validateEpisodeList(Object raw, List<JSONObject> out) {
        if (!(raw instanceof JSONArray)) return "invalid-list";
        JSONArray arr = (JSONArray) raw;
        if (arr.length() > MAX_EPISODES) return "too-many-episodes";
        for (int i = 0; i < arr.length(); i++) {
            JSONObject item = arr.optJSONObject(i);
            if (item == null) return "invalid-item";
            if (!item.has("name")) return "invalid-name";
            String name = item.optString("name", "");
            if (name.length() < 1 || name.length() > MAX_EPISODE_NAME) return "invalid-name";
            if (!item.has("url")) return "invalid-url";
            String url = item.optString("url", "");
            if (url.length() > MAX_EPISODE_URL) return "invalid-url";
            if (!url.isEmpty() && !(url.startsWith("http://") || url.startsWith("https://"))) return "invalid-url";
            out.add(item);
        }
        return null;
    }

    private String validateQualityList(Object raw, List<String> out, int[] currentIndex) {
        if (!(raw instanceof JSONArray)) return "invalid-list";
        JSONArray arr = (JSONArray) raw;
        if (arr.length() > MAX_QUALITIES) return "too-many-qualities";
        for (int i = 0; i < arr.length(); i++) {
            JSONObject item = arr.optJSONObject(i);
            if (item == null) return "invalid-item";
            if (!item.has("name")) return "invalid-name";
            String name = item.optString("name", "");
            if (name.length() < 1 || name.length() > 64) return "invalid-name";
            out.add(name);
        }
        currentIndex[0] = -1;
        return null;
    }

    // ------------------------------------------------------------ 生命周期与按键

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent == null) return;
        String url = intent.getStringExtra("url");
        String name = intent.getStringExtra("name");
        String pluginId = intent.getStringExtra("pluginId");
        autoNext = intent.getBooleanExtra("autoNext", true);
        if (name != null && !name.trim().isEmpty()) currentName = name.trim();
        ensurePluginStore();
        refreshRuntime();
        loadChannels();
        if (url != null && !url.trim().isEmpty()) {
            if (isFullscreenCustom) {
                exitCustomFullscreen();
            }
            closeDrawer();
            openUrl(url.trim(), true, pluginId == null ? "" : pluginId.trim());
        } else {
            buildDrawer();
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int keyCode = event.getKeyCode();
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            if (keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_TAB) {
                // 长按会连续触发 ACTION_DOWN，getRepeatCount()>0 时忽略，避免抽屉反复翻转
                if (event.getRepeatCount() == 0) {
                    toggleDrawer();
                }
                return true;
            }
            if (drawerOpen) {
                // 抽屉打开：只处理抽屉内导航与选择；BACK/MENU/TAB 只收起抽屉
                switch (keyCode) {
                    case KeyEvent.KEYCODE_DPAD_UP:
                        moveDrawerDown(-1);
                        return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN:
                        moveDrawerDown(1);
                        return true;
                    case KeyEvent.KEYCODE_DPAD_LEFT:
                        moveDrawerHorizontal(-1);
                        return true;
                    case KeyEvent.KEYCODE_DPAD_RIGHT:
                        moveDrawerHorizontal(1);
                        return true;
                    case KeyEvent.KEYCODE_DPAD_CENTER:
                    case KeyEvent.KEYCODE_ENTER:
                        if (event.getRepeatCount() == 0) {
                            activateSelectedDrawerRow();
                        }
                        return true;
                    case KeyEvent.KEYCODE_BACK:
                        closeDrawer();
                        return true;
                }
            } else if (episodeSheetOpen) {
                resetOverlayAutoHide();
                switch (keyCode) {
                    case KeyEvent.KEYCODE_DPAD_LEFT:
                        moveEpisodeSelection(-1);
                        return true;
                    case KeyEvent.KEYCODE_DPAD_RIGHT:
                        moveEpisodeSelection(1);
                        return true;
                    case KeyEvent.KEYCODE_DPAD_UP:
                        moveEpisodeSelection(-6);
                        return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN:
                        moveEpisodeSelection(6);
                        return true;
                    case KeyEvent.KEYCODE_DPAD_CENTER:
                    case KeyEvent.KEYCODE_ENTER:
                        if (event.getRepeatCount() == 0) selectEpisode(episodeSelectedIndex);
                        return true;
                    case KeyEvent.KEYCODE_BACK:
                        closeEpisodeSheet();
                        return true;
                }
            } else if (hudOpen) {
                resetOverlayAutoHide();
                if (hudQualityFocused) {
                    switch (keyCode) {
                        case KeyEvent.KEYCODE_DPAD_LEFT:
                            cycleQuality(-1);
                            return true;
                        case KeyEvent.KEYCODE_DPAD_RIGHT:
                            cycleQuality(1);
                            return true;
                        case KeyEvent.KEYCODE_DPAD_CENTER:
                        case KeyEvent.KEYCODE_ENTER:
                            if (event.getRepeatCount() == 0) {
                                hudQualityFocused = false;
                                applyHudQualityFocusUi();
                            }
                            return true;
                        case KeyEvent.KEYCODE_DPAD_DOWN:
                            hudQualityFocused = false;
                            applyHudQualityFocusUi();
                            return true;
                        case KeyEvent.KEYCODE_DPAD_UP:
                            hudQualityFocused = false;
                            applyHudQualityFocusUi();
                            openEpisodeSheet();
                            return true;
                        case KeyEvent.KEYCODE_BACK:
                            hudQualityFocused = false;
                            applyHudQualityFocusUi();
                            closeHud();
                            return true;
                    }
                }
                switch (keyCode) {
                    case KeyEvent.KEYCODE_DPAD_LEFT:
                        seekFromHud(-10);
                        return true;
                    case KeyEvent.KEYCODE_DPAD_RIGHT:
                        seekFromHud(10);
                        return true;
                    case KeyEvent.KEYCODE_DPAD_UP:
                        openEpisodeSheet();
                        return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN:
                        if (!qualities.isEmpty()) {
                            hudQualityFocused = true;
                            applyHudQualityFocusUi();
                        } else {
                            closeHud();
                        }
                        return true;
                    case KeyEvent.KEYCODE_BACK:
                        closeHud();
                        return true;
                }
            } else if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                openHud();
                return true;
            } else if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                openEpisodeSheet();
                return true;
            }
            if (isPlaybackKey(keyCode)) {
                // 播放控制键：交给页面 video（暂停/播放、快进/快退）
                handlePlaybackKey(keyCode);
                return true;
            } else if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                // OK 键 = 播放/暂停（能力未声明/失败时回退内核默认）
                if (event.getRepeatCount() == 0) {
                    invokeCapability("ok", "[]");
                }
                return true;
            } else if (keyCode == KeyEvent.KEYCODE_BACK) {
                handleBackKey();
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    /** 处理返回键：先尝试退出页面全屏；页面无响应/JS 卡住时超时兜底直接返回上一页或关闭页面。 */
    private void handleBackKey() {
        if (isFullscreenCustom) {
            exitCustomFullscreen();
            return;
        }
        if (backPending) {
            // 上一次返回探测尚未回调：用户再次按返回，立即执行退出，不再吞键。
            cancelBackProbe();
            navigateBack();
            return;
        }
        if (webView == null) {
            navigateBack();
            return;
        }
        final int seq = ++backProbeSeq;
        backPending = true;
        backProbeTimeout = new Runnable() {
            @Override public void run() {
                if (seq != backProbeSeq) return;
                backProbeSeq++;
                backPending = false;
                backProbeTimeout = null;
                navigateBack();
            }
        };
        if (root != null) root.postDelayed(backProbeTimeout, 450);
        try {
            webView.evaluateJavascript(
                    "(function(){try{if(document.fullscreenElement||document.webkitFullscreenElement){if(document.exitFullscreen)document.exitFullscreen();else if(document.webkitExitFullscreen)document.webkitExitFullscreen();return true;}"
                            + "if(window.__tvFullscreen&&window.__tvFullscreen.exit){return !!window.__tvFullscreen.exit();}return false;})()",
                    value -> {
                        if (seq != backProbeSeq) return;
                        backProbeSeq++;
                        backPending = false;
                        if (backProbeTimeout != null && root != null) root.removeCallbacks(backProbeTimeout);
                        backProbeTimeout = null;
                        boolean consumed = value != null && "true".equals(value.trim());
                        if (!consumed) {
                            navigateBack();
                        }
                    });
        } catch (Exception e) {
            if (seq != backProbeSeq) return;
            backProbeSeq++;
            backPending = false;
            if (backProbeTimeout != null && root != null) root.removeCallbacks(backProbeTimeout);
            backProbeTimeout = null;
            navigateBack();
        }
    }

    private void cancelBackProbe() {
        backProbeSeq++;
        backPending = false;
        if (backProbeTimeout != null && root != null) root.removeCallbacks(backProbeTimeout);
        backProbeTimeout = null;
    }

    private void invokeCapability(final String cap, final String argsJson) {
        final String pid = currentPluginId;
        if (TextUtils.isEmpty(pid) || qjsHost == null || !qjsHost.hasCapability(pid, cap)) {
            callDefaultCapability(cap, argsJson);
            return;
        }
        long timeout = "setQuality".equals(cap) ? 10000 : ("onPageLoaded".equals(cap) ? 10000 : 5000);
        qjsHost.callExport(pid, cap, argsJson, "player", "", "", "{}", timeout,
                new QuickJsRuntimeHost.Callback() {
                    @Override public void onResult(boolean ok, String payloadJson, String code, String message, String stack) {
                        if (!ok) {
                            Log.w(TAG, "插件能力 " + cap + " 失败(" + code + ")，回退内核默认：" + message);
                            dlog(pid, "player", "invoke", "capability-fallback", code,
                                    cap + " 失败，回退内核默认：" + (message == null ? "" : message));
                            callDefaultCapability(cap, argsJson);
                        }
                    }
                });
    }

    /** 在 WebView 上注入一次真实触摸点击（页面收到 isTrusted 的 touch 事件）。入参为 CSS 像素。 */
    private boolean dispatchTrustedTap(int xCss, int yCss) {
        final WebView wv = webView;
        if (wv == null) return false;
        try {
            float density = getResources().getDisplayMetrics().density;
            final float x = xCss * density;
            final float y = yCss * density;
            final long downTime = SystemClock.uptimeMillis();
            MotionEvent downEvent = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0);
            downEvent.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
            wv.dispatchTouchEvent(downEvent);
            downEvent.recycle();
            wv.postDelayed(new Runnable() {
                @Override public void run() {
                    try {
                        MotionEvent upEvent = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y, 0);
                        upEvent.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
                        wv.dispatchTouchEvent(upEvent);
                        upEvent.recycle();
                    } catch (Exception ignored) { }
                }
            }, 60);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "真实触摸注入失败: " + e.getMessage());
            return false;
        }
    }

    private void callDefaultCapability(final String cap, String argsJson) {
        if (webView == null) return;
        if ("setQuality".equals(cap) || "onPageLoaded".equals(cap) || "pickVideo".equals(cap)
                || "episodes".equals(cap) || "qualities".equals(cap)) return;
        if ("playEpisode".equals(cap)) {
            try {
                JSONArray a = new JSONArray(argsJson == null ? "[]" : argsJson);
                JSONObject ep = a.optJSONObject(0);
                String u = ep == null ? "" : ep.optString("url", "");
                if (u.startsWith("http://") || u.startsWith("https://")) {
                    if (isDeclaredDomain(currentPluginId, u)) {
                        runOnUiThread(new Runnable() { @Override public void run() { openUrl(u, true, currentPluginId); } });
                    } else {
                        Log.w(TAG, "playEpisode 回退 URL 不在声明域内，拒绝跳转");
                    }
                }
            } catch (Exception ignored) { }
            return;
        }
        String op = "default." + cap;
        String args = "{}";
        try {
            JSONArray a = new JSONArray(argsJson == null ? "[]" : argsJson);
            if ("seek".equals(cap) && a.length() > 0) {
                JSONObject o = new JSONObject();
                o.put("delta", a.optDouble(0, 0));
                args = o.toString();
            }
        } catch (Exception ignored) { }
        final String js = "window.__tvPageAgent&&window.__tvPageAgent.call("
                + JSONObject.quote("d" + pageCallSeq.getAndIncrement()) + "," + JSONObject.quote(op)
                + "," + JSONObject.quote(args) + ")";
        runOnUiThread(new Runnable() {
            @Override public void run() {
                try { if (webView != null) webView.evaluateJavascript(js, null); } catch (Exception ignored) { }
            }
        });
    }

    /** 自动连播调用清单 nextMethod 指定的能力（默认 next）；实现 episodes 但未实现该方法时不自动连播。 */
    private String resolveAutoNextMethod() {
        String pid = currentPluginId;
        if (TextUtils.isEmpty(pid) || qjsHost == null) return "";
        String method = "next";
        try {
            JSONObject m = pluginStore == null ? null : pluginStore.getManifest(pid);
            if (m != null) {
                String cfg = m.optString("nextMethod", "next").trim();
                if (!cfg.isEmpty()) method = cfg;
            }
        } catch (Exception ignored) { }
        if (qjsHost.hasCapability(pid, "episodes") && !qjsHost.hasCapability(pid, method)) return "";
        return method;
    }

    /** 拦截 intent://、hntvmobile:// 等非 http(s) scheme，避免页面唤起系统「打开方式」选择弹窗。 */
    private boolean blockNonHttpScheme(String scheme, String url) {
        if (scheme == null || scheme.isEmpty()) return false;
        String s = scheme.toLowerCase();
        if ("http".equals(s) || "https".equals(s) || "about".equals(s) || "data".equals(s) || "blob".equals(s)) return false;
        dlog(currentPluginId, "browser", "webview", "url-scheme-blocked", s, url == null ? "" : url);
        return true;
    }

    /** 调试日志快捷方法：写入 DebugLogStore（pluginId 为空时记为 browser）。 */
    private void dlog(String pluginId, String mode, String phase, String event, String code, String message) {
        String pid = TextUtils.isEmpty(pluginId) ? "browser" : pluginId;
        try {
            DebugLogStore.getInstance().add(pid, mode, phase, event, code == null ? "" : code,
                    message == null ? "" : message, "", "");
        } catch (Exception ignored) { }
    }

    private void handlePageEvent(String eventJson) {
        try {
            JSONObject e = new JSONObject(eventJson == null ? "{}" : eventJson);
            String ev = e.optString("event", "");
            if ("pageReady".equals(ev)) {
                pageReady = true;
                if (qjsHost != null && !TextUtils.isEmpty(currentPluginId)) {
                    qjsHost.notifyPageReady(currentPluginId, pageEpoch);
                }
                return;
            }
            if ("videoEvent".equals(ev)) {
                String name = e.optString("name", "");
                if (qjsHost != null && !TextUtils.isEmpty(currentPluginId)) {
                    JSONObject out = new JSONObject();
                    out.put("event", name);
                    out.put("state", e.optJSONObject("state") == null ? new JSONObject() : e.optJSONObject("state"));
                    qjsHost.deliverEvent(currentPluginId, out.toString());
                }
                if ("ended".equals(name)) {
                    if (!autoNext) {
                        dlog(currentPluginId, "player", "play", "auto-next-skip", "disabled", "自动连播未开启");
                    } else {
                        String method = resolveAutoNextMethod();
                        if (method.isEmpty()) {
                            dlog(currentPluginId, "player", "play", "auto-next-skip", "no-method", "清单未配置可用的连播方法");
                        } else {
                            dlog(currentPluginId, "player", "play", "auto-next", "", "触发：" + method);
                            invokeCapability(method, "[]");
                        }
                    }
                }
            } else if ("routeChange".equals(ev)) {
                String url = e.optString("url", "");
                if (!url.isEmpty()) {
                    dlog(currentPluginId, "player", "page", "route-change", "", url);
                    previousPageUrl = e.optString("prevUrl", currentPageUrl);
                    currentPageUrl = url;
                    pageHeaderStore.resetForPage(url);
                    if (qjsHost != null && !TextUtils.isEmpty(currentPluginId)) qjsHost.requestVideoPicker(currentPluginId, "route");
                }
            } else if ("pageError".equals(ev)) {
                dlog(currentPluginId, "player", "page", "page-js-error", e.optString("kind", ""),
                        e.optString("message", "") + " @" + e.optString("source", "") + ":" + e.optInt("line", 0));
            } else if ("videoPresence".equals(ev)) {
                dlog(currentPluginId, "player", "page", "video-presence",
                        e.optBoolean("found") ? "found" : "gone", "");
            } else if ("popup".equals(ev)) {
                JSONObject info = e.optJSONObject("popup");
                if (info != null) handlePopupEvent(info);
            }
        } catch (Exception ignored) { }
    }

    private static boolean jsonArrayContains(JSONArray arr, String value) {
        if (arr == null) return false;
        for (int i = 0; i < arr.length(); i++) if (value.equals(arr.optString(i))) return true;
        return false;
    }

    /**
     * 页面弹窗处理优先级（用户约定）：
     * 1) 插件声明并实现 onPopup → 只交插件处理，不做通用兜底；
     * 2) 否则插件声明 popupCloseSelectors → 只按该选择器列表关闭，不做通用兜底；
     * 3) 两者都未声明 → 宿主通用弹窗检测与关闭。
     */
    private void handlePopupEvent(final JSONObject info) {
        if (popupBusy) return;
        final String key = info.optString("key", "");
        long now = System.currentTimeMillis();
        if (!key.isEmpty() && key.equals(lastPopupKey) && now - lastPopupAt < 8000L) return;
        lastPopupKey = key;
        lastPopupAt = now;
        popupBusy = true;
        final String pid = currentPluginId;
        try {
            JSONObject manifest = pluginStore == null ? null : pluginStore.getManifest(pid);
            if (manifest != null && jsonArrayContains(manifest.optJSONArray("capabilities"), "onPopup") && qjsHost != null) {
                // 声明了 onPopup 即由插件全权处理，失败也不回退通用
                String args = "[" + info.toString() + "]";
                qjsHost.callExport(pid, "onPopup", args, "player", "", "", "{}", 5000,
                        new QuickJsRuntimeHost.Callback() {
                            @Override public void onResult(boolean ok, String payloadJson, String code, String message, String stack) {
                                popupBusy = false;
                                Log.d(TAG, "onPopup 结果: ok=" + ok + " code=" + code + " payload=" + payloadJson);
                                if (!ok) return;
                                if (payloadJson != null && (payloadJson.contains("ignore") || payloadJson.contains("keep"))) return;
                                retryPlayAfterPopup();
                            }
                        });
                return;
            }
            JSONArray selectors = manifest == null ? null : manifest.optJSONArray("popupCloseSelectors");
            if (selectors != null && selectors.length() > 0) {
                JSONObject args = new JSONObject();
                args.put("selectors", selectors);
                JSONObject r = pageBridge == null ? null : pageBridge.callPage("popup.closeSelectors", args);
                popupBusy = false;
                boolean closed = r != null && r.optBoolean("ok", false) && r.optBoolean("result", false);
                if (closed) retryPlayAfterPopup();
                return;
            }
            // 未定义 onPopup / popupCloseSelectors：宿主通用兜底
            JSONObject r = pageBridge == null ? null : pageBridge.callPage("popup.genericClose", new JSONObject());
            popupBusy = false;
            boolean closed = r != null && r.optBoolean("ok", false) && r.optBoolean("result", false);
            if (closed) retryPlayAfterPopup();
        } catch (Exception e) {
            popupBusy = false;
            Log.w(TAG, "处理页面弹窗失败", e);
        }
    }

    private void retryPlayAfterPopup() {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (webView == null) return;
                webView.postDelayed(new Runnable() {
                    @Override public void run() {
                        if (webView != null) invokeCapability("play", "[]");
                    }
                }, 500);
            }
        });
    }

    private JSONObject handlePageEpisodes(JSONObject args) throws Exception {
        final List<JSONObject> parsed = new ArrayList<>();
        String err = validateEpisodeList(args.opt("list"), parsed);
        if (err != null) {
            dlog(currentPluginId, "player", "page", "episodes-set-invalid", err, "选集列表不合法");
            return pageError(err, "选集列表不合法");
        }
        if (!isDeclaredDomain(currentPluginId, currentPageUrl)) {
            dlog(currentPluginId, "player", "page", "episodes-set-invalid", "out-of-scope", "当前页面不在声明域内");
            return pageError("out-of-scope", "当前页面不在声明域内");
        }
        dlog(currentPluginId, "player", "page", "episodes-set", "", "count=" + parsed.size());
        runOnUiAndWait(new Runnable() {
            @Override public void run() {
                episodes.clear();
                episodes.addAll(parsed);
                episodesEpoch = pageEpoch;
                if (episodeSheetOpen) renderEpisodeSheet();
            }
        });
        JSONObject out = new JSONObject();
        out.put("ok", true); out.put("result", true);
        return out;
    }

    private JSONObject handlePageQualities(JSONObject args) throws Exception {
        final List<String> names = new ArrayList<>();
        final int[] cur = new int[]{-1};
        String err = validateQualityList(args.opt("list"), names, cur);
        if (err != null) {
            dlog(currentPluginId, "player", "page", "qualities-set-invalid", err, "清晰度列表不合法");
            return pageError(err, "清晰度列表不合法");
        }
        Object rawIdx = args.opt("currentIndex");
        if (rawIdx instanceof Number) {
            int idx = ((Number) rawIdx).intValue();
            cur[0] = (idx >= 0 && idx < names.size()) ? idx : -1;
        }
        if (!isDeclaredDomain(currentPluginId, currentPageUrl)) {
            dlog(currentPluginId, "player", "page", "qualities-set-invalid", "out-of-scope", "当前页面不在声明域内");
            return pageError("out-of-scope", "当前页面不在声明域内");
        }
        dlog(currentPluginId, "player", "page", "qualities-set", "",
                "count=" + names.size() + " current=" + cur[0]);
        runOnUiAndWait(new Runnable() {
            @Override public void run() {
                qualities.clear();
                qualities.addAll(names);
                currentQualityIndex = cur[0];
                qualitiesEpoch = pageEpoch;
                if (hudOpen) rebuildHudQualities();
            }
        });
        JSONObject out = new JSONObject();
        out.put("ok", true); out.put("result", true);
        return out;
    }

    private static JSONObject pageError(String code, String msg) throws JSONException {
        JSONObject out = new JSONObject();
        out.put("ok", false); out.put("code", code); out.put("message", msg);
        return out;
    }

    private void runOnUiAndWait(final Runnable r) throws InterruptedException {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) { r.run(); return; }
        final java.util.concurrent.CountDownLatch l = new java.util.concurrent.CountDownLatch(1);
        runOnUiThread(new Runnable() { @Override public void run() { try { r.run(); } finally { l.countDown(); } } });
        l.await(5, java.util.concurrent.TimeUnit.SECONDS);
    }

    private void handlePlaybackJs(String js) {
        if (webView == null || js == null) return;
        try {
            webView.evaluateJavascript(js, null);
        } catch (Exception e) {
            Log.w(TAG, "发送播放控制指令失败", e);
        }
    }

    private static boolean isPlaybackKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY
                || keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE
                || keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
                || keyCode == KeyEvent.KEYCODE_MEDIA_REWIND
                || keyCode == KeyEvent.KEYCODE_MEDIA_NEXT
                || keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS;
    }

    private void handlePlaybackKey(int keyCode) {
        if (webView == null) return;
        switch (keyCode) {
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                invokeCapability("togglePlay", "[]");
                break;
            case KeyEvent.KEYCODE_MEDIA_PLAY:
                invokeCapability("play", "[]");
                break;
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                invokeCapability("pause", "[]");
                break;
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                invokeCapability("seek", "[10]");
                break;
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                invokeCapability("seek", "[-10]");
                break;
            case KeyEvent.KEYCODE_MEDIA_NEXT:
                invokeCapability("next", "[]");
                break;
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                invokeCapability("prev", "[]");
                break;
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        try {
            CookieManager.getInstance().flush();
        } catch (Exception ignored) { }
        if (webView != null) {
            try {
                webView.evaluateJavascript("window.__tvPageAgent&&window.__tvPageAgent.onBackground&&window.__tvPageAgent.onBackground()", null);
            } catch (Exception ignored) { }
            try {
                webView.onPause();
            } catch (Exception ignored) { }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) {
            try {
                webView.onResume();
            } catch (Exception ignored) { }
            try {
                webView.evaluateJavascript("window.__tvPageAgent&&window.__tvPageAgent.onForeground&&window.__tvPageAgent.onForeground()", null);
            } catch (Exception ignored) { }
        }
    }

    @Override
    protected void onDestroy() {
        WeakReference<BrowserActivity> ref = activeActivity;
        if (ref != null && ref.get() == this) activeActivity = null;
        try { pageReady = false; if (qjsHost != null) qjsHost.clearPageBridge(pageBridge); pageHeaderStore.clear(); } catch (Exception ignored) { }
        try {
            CookieManager.getInstance().flush();
        } catch (Exception ignored) { }
        destroyWebViewNow();
        super.onDestroy();
    }

    private static String readFileToString(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new String(out.toByteArray(), "UTF-8");
        }
    }

    private static void atomicWriteFile(File target, byte[] data) throws IOException {
        File parent = target.getParentFile();
        if (parent != null) parent.mkdirs();
        File tmp = new File(parent, target.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(data);
            out.flush();
        }
        if (!tmp.renameTo(target)) {
            if (target.exists() && target.delete() && tmp.renameTo(target)) return;
            throw new IOException("无法写入 " + target.getName());
        }
    }

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }
}
