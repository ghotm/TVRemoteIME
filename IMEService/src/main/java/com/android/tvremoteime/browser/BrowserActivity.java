package com.android.tvremoteime.browser;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.android.tvremoteime.http.HttpFetcher;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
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
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 网页视频（电视端 WebView 浏览器，插件驱动）：
 * - 频道/分类全部来自 PluginStore 合并菜单（getMergedMenu），不再读取旧频道文件
 * - 按当前频道 pluginId 只注入一个 sandbox="allow-scripts" 的插件 iframe（srcdoc 内 BOOTSTRAP + 插件 main.js）
 * - 内核运行时（window.__tvKernel / window.__tvBrowser）：能力分发以 capabilities 为准，
 *   未声明/未实现/异常/超时（默认 5s，setQuality 10s）回退内核默认播放/全屏/连播逻辑
 * - 工具 API 桥（__tvNativeTool）：request/storage/log/navigate/episodes/qualities
 * - 抽屉三分区（清晰度 → 选集 → 频道）线性焦点模型；BACK/MENU/TAB 只收起抽屉
 */
public class BrowserActivity extends Activity {

    private static final String TAG = "BrowserActivity";
    private static final int REQ_DRAWER_BG = 0xE6101A24;
    private static final int REQ_DRAWER_HIGHLIGHT = 0xFF1E88E5;
    private static final int REQ_DRAWER_ACCENT = 0xFF4FC3F7;
    private static final int REQ_DRAWER_SUB = 0xFF8FB8D8;

    private static final int KERNEL_API_VERSION = 1;
    private static final int MAX_EPISODES = 200;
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
    private WebView webView;
    private LinearLayout drawer;
    private ScrollView drawerScroll;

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
    private volatile String previousPageUrl = "";
    private volatile String currentPageUrl = "";

    private boolean drawerOpen = false;
    private int drawerSelected = -1;

    private volatile PluginStore pluginStore;
    private volatile JSONArray pluginRuntime = new JSONArray();
    private volatile Map<String, Set<String>> pluginDomains = new HashMap<>();
    private volatile String currentPluginId = "";
    private volatile ChannelItem currentChannel;
    private volatile boolean pageReady = false;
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
    /** BACK 键异步退出全屏期间防抖：避免连按导致跳过历史记录。 */
    private boolean backPending = false;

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
    }

    private final class NativeTouchBridge {
        @JavascriptInterface
        public void fullscreen() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    dispatchNativeTapOnFullscreenButton();
                }
            });
        }
    }

    /**
     * 插件工具 API 原生桥：注册名 __tvNativeTool。
     * call(pluginId, instanceId, callId, tool, argsJson) 处理 request/storage/log/navigate/episodes/qualities；
     * 结果通过 window.__tvKernel.toolResult(callId, ok, json) 回传。
     */
    private final class NativeToolBridge {
        @JavascriptInterface
        public void call(final String pluginId, final String instanceId, final String callId,
                         final String tool, final String argsJson) {
            final int callEpoch = navEpoch;
            new Thread(new Runnable() {
                @Override
                public void run() {
                    handleNativeToolCall(pluginId, instanceId, callId, tool, argsJson, callEpoch);
                }
            }, "tv-native-tool").start();
        }

        @JavascriptInterface
        public void toggleDrawer() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    BrowserActivity.this.toggleDrawer();
                }
            });
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN, WindowManager.LayoutParams.FLAG_FULLSCREEN);

        ensurePluginStore();
        qjsHost = QuickJsRuntimeHost.getInstance(this);
        pageBridge = new PageBridgeImpl();
        qjsHost.setPageBridge(pageBridge);
        refreshRuntime();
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

        drawerScroll = new ScrollView(this);
        drawerScroll.setBackgroundColor(REQ_DRAWER_BG);
        drawer = new LinearLayout(this);
        drawer.setOrientation(LinearLayout.VERTICAL);
        drawer.setPadding(0, 0, 0, 0);
        drawerScroll.addView(drawer, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        FrameLayout.LayoutParams drawerLp = new FrameLayout.LayoutParams(
                dp(320), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END);
        drawerScroll.setVisibility(View.GONE);
        root.addView(drawerScroll, drawerLp);

        setContentView(root);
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
        // 使用桌面版 Chrome UA：平台手机网页版对普通 Android WebView UA 更易触发风控/降级
        ws.setUserAgentString("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36");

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
                return false;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                injectPageScripts(url);
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                Log.w(TAG, "WebView 渲染进程崩溃，重建页面");
                rebuildWebView();
                return true;
            }
        });

        webView.addJavascriptInterface(new NativeTouchBridge(), "__tvNativeTouch");
        webView.addJavascriptInterface(new NativePageBridge(), "__tvNativePage");
        webView.setBackgroundColor(Color.BLACK);
        if (webView.getParent() instanceof ViewGroup) {
            ((ViewGroup) webView.getParent()).removeView(webView);
        }
        webContainer.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    /** WebView 渲染进程崩溃后销毁重建，避免宿主 IME 进程被系统连带杀掉。 */
    private void rebuildWebView() {
        try {
            if (webView != null) {
                if (webView.getParent() instanceof ViewGroup) {
                    ((ViewGroup) webView.getParent()).removeView(webView);
                }
                webView.destroy();
            }
        } catch (Exception ignored) { }
        webView = null;
        customViewContainer.removeAllViews();
        customViewContainer.setVisibility(View.GONE);
        isFullscreenCustom = false;
        customViewCallback = null;
        pageReady = false;
        clearReportedData();
        createWebView();
        applyThirdPartyCookies(loginMode);
        if (!TextUtils.isEmpty(currentUrl)) {
            webView.loadUrl(currentUrl);
        }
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

    private void addHeaderRow(DrawerRow row, String text, int color, float size, int padTop, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(color);
        tv.setTextSize(size);
        if (bold) tv.setTypeface(null, android.graphics.Typeface.BOLD);
        tv.setPadding(dp(16), dp(padTop), dp(16), dp(4));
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
        row.setPadding(dp(20), dp(12), dp(16), dp(12));
        row.setSingleLine(true);
        row.setEllipsize(TextUtils.TruncateAt.END);
        row.setBackgroundColor(Color.TRANSPARENT);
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
            drawerSelected = -1;
            return;
        }
        // 分区顺序：清晰度 → 选集 → 频道（无数据的分区不显示，频道分区始终存在）
        if (!qualities.isEmpty()) {
            addHeaderRow(DrawerRow.header("清晰度"), "清晰度", REQ_DRAWER_ACCENT, 17, 16, true);
            for (int i = 0; i < qualities.size(); i++) {
                addItemRow(DrawerRow.quality(i, qualities.get(i)));
            }
        }
        if (!episodes.isEmpty()) {
            addHeaderRow(DrawerRow.header("选集"), "选集", REQ_DRAWER_ACCENT, 17, 16, true);
            for (int i = 0; i < episodes.size(); i++) {
                JSONObject ep = episodes.get(i);
                addItemRow(DrawerRow.episode(i, ep.optString("name", ""), ep.optString("url", ""), ep));
            }
        }
        addHeaderRow(DrawerRow.header("频道"), "频道", REQ_DRAWER_ACCENT, 17, 16, true);
        rebuildDrawerTabs();
        if (!drawerCategoryLabels.isEmpty()) {
            addTabRow(DrawerRow.catTab(drawerCategoryIndex, drawerCategoryLabels.get(drawerCategoryIndex)),
                    drawerCategoryLabels, drawerCategoryIndex);
        }
        if (!drawerGroups.isEmpty()) {
            addTabRow(DrawerRow.groupTab(drawerGroupIndex, drawerGroups.get(drawerGroupIndex)),
                    drawerGroups, drawerGroupIndex);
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

    /** 抽屉页签行：横向排列的分类/分组页签，作为可聚焦行参与上下导航。 */
    private void addTabRow(final DrawerRow data, List<String> labels, int selectedIdx) {
        final int rowIndex = drawerRows.size();
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        hsv.setFocusable(false);
        hsv.setClickable(false);
        LinearLayout ll = new LinearLayout(this);
        ll.setOrientation(LinearLayout.HORIZONTAL);
        ll.setPadding(dp(12), dp(6), dp(12), dp(6));
        hsv.addView(ll, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        for (int i = 0; i < labels.size(); i++) {
            final boolean sel = i == selectedIdx;
            TextView t = new TextView(this);
            t.setText(labels.get(i));
            t.setTextSize(16);
            t.setSingleLine(true);
            t.setPadding(dp(16), dp(8), dp(16), dp(8));
            t.setTextColor(sel ? Color.WHITE : REQ_DRAWER_SUB);
            t.setTypeface(null, sel ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
            t.setBackgroundColor(sel ? REQ_DRAWER_HIGHLIGHT : Color.TRANSPARENT);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(dp(4), 0, dp(4), 0);
            ll.addView(t, lp);
        }
        hsv.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                drawerSelected = rowIndex;
                updateDrawerHighlight();
            }
        });
        drawer.addView(hsv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        drawerRows.add(data);
        drawerViews.add(hsv);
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
            boolean selected = i == drawerSelected && r.type != DrawerRow.TYPE_HEADER;
            v.setBackgroundColor(selected ? REQ_DRAWER_HIGHLIGHT : Color.TRANSPARENT);
            if (v instanceof TextView && r.type == DrawerRow.TYPE_QUALITY) {
                ((TextView) v).setTextColor(r.index == currentQualityIndex ? REQ_DRAWER_ACCENT : Color.WHITE);
            }
        }
        if (drawerSelected >= 0 && drawerSelected < drawerViews.size()) {
            final View target = drawerViews.get(drawerSelected);
            drawerScroll.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        drawerScroll.requestChildFocus(target, target);
                    } catch (Exception ignored) { }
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
            nextPos = pos + delta;
            if (nextPos < 0) nextPos = 0;
            if (nextPos >= f.size()) nextPos = f.size() - 1;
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
        refreshRuntime();
        loadChannels();
        refreshDynamicGroupsIfNeeded();
        selectDrawerTabsForChannel(currentUrl);
        buildDrawer();
        maybePullDrawerData();
        selectCurrentChannelRow();
        drawerOpen = true;
        drawerScroll.setVisibility(View.VISIBLE);
        drawerScroll.bringToFront();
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
                if (!ok) return;
                try {
                    Object v = new org.json.JSONTokener(payloadJson == null ? "null" : payloadJson).nextValue();
                    if (!(v instanceof JSONArray)) return;
                    final JSONArray arr = (JSONArray) v;
                    runOnUiThread(new Runnable() { @Override public void run() {
                        if (!pid.equals(currentPluginId)) return;
                        if ("episodes".equals(kind) && episodes.isEmpty()) {
                            List<JSONObject> parsed = new ArrayList<>();
                            if (validateEpisodeList(arr, parsed) == null) {
                                episodes.addAll(parsed);
                                episodesEpoch = pageEpoch;
                                if (drawerOpen) rebuildDrawerPreserveSelection();
                            }
                        } else if ("qualities".equals(kind) && qualities.isEmpty()) {
                            List<String> names = new ArrayList<>();
                            int[] cur = new int[]{-1};
                            if (validateQualityList(arr, names, cur) == null) {
                                qualities.addAll(names);
                                qualitiesEpoch = pageEpoch;
                                if (drawerOpen) rebuildDrawerPreserveSelection();
                            }
                        }
                    }});
                } catch (Exception ignored) { }
            }
        });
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

    /** 左右键切换分类/分组页签：一级页签行与频道行上切换分类，二级页签行上切换分组。 */
    private void switchDrawerTab(int delta) {
        if (drawerRows.isEmpty()) return;
        DrawerRow cur = (drawerSelected >= 0 && drawerSelected < drawerRows.size())
                ? drawerRows.get(drawerSelected) : null;
        int curType = cur != null ? cur.type : -1;
        if (curType == DrawerRow.TYPE_GROUP_TAB) {
            if (drawerGroups.isEmpty()) return;
            drawerGroupIndex = (drawerGroupIndex + delta + drawerGroups.size()) % drawerGroups.size();
            buildDrawer();
            focusDrawerRowByType(DrawerRow.TYPE_GROUP_TAB);
            return;
        }
        if (curType == DrawerRow.TYPE_CAT_TAB || curType == DrawerRow.TYPE_CHANNEL) {
            if (drawerCategoryTags.isEmpty()) return;
            drawerCategoryIndex = (drawerCategoryIndex + delta + drawerCategoryTags.size()) % drawerCategoryTags.size();
            drawerGroupIndex = 0;
            drawerResetGroupOnBuild = true;
            buildDrawer();
            if (curType == DrawerRow.TYPE_CAT_TAB) {
                focusDrawerRowByType(DrawerRow.TYPE_CAT_TAB);
            } else {
                selectCurrentChannelRow();
            }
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
        if (drawerOpen) rebuildDrawerPreserveSelection();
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
        if (TextUtils.isEmpty(url)) return;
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
        if (webView != null) {
            webView.loadUrl(url);
        }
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
            if (webView != null) {
                webView.loadUrl(back.url);
            }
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
        } catch (Exception e) {
            pageReady = false;
            Log.w(TAG, "注入 Page Agent 失败", e);
        }
    }

    private JSONObject buildKernelConfig(String pageUrl, String prevUrl, String instanceId) {
        JSONObject cfg = new JSONObject();
        try {
            JSONObject runtime = findRuntimePlugin(currentPluginId);
            JSONObject pluginCfg = null;
            if (runtime != null && !TextUtils.isEmpty(currentPluginId)) {
                pluginCfg = new JSONObject();
                pluginCfg.put("id", currentPluginId);
                pluginCfg.put("name", runtime.optString("name", currentPluginId));
                pluginCfg.put("version", runtime.optString("version", ""));
                int apiVer = runtime.optInt("apiVersion", 1);
                pluginCfg.put("apiVersion", apiVer);
                boolean compat = isRuntimeCompatible(runtime);
                JSONArray caps = new JSONArray();
                if (compat) {
                    JSONArray rawCaps = runtime.optJSONArray("capabilities");
                    if (rawCaps != null) {
                        for (int i = 0; i < rawCaps.length(); i++) {
                            String c = rawCaps.optString(i, "");
                            if (!c.isEmpty()) caps.put(c);
                        }
                    }
                } else {
                    Log.w(TAG, "插件 " + currentPluginId + " apiVersion=" + apiVer + " 不兼容，降级为内核默认");
                }
                pluginCfg.put("capabilities", caps);
                JSONArray domains = new JSONArray();
                Set<String> ds = pluginDomains.get(currentPluginId);
                if (ds != null) {
                    for (String d : ds) domains.put(d);
                }
                pluginCfg.put("declaredDomains", domains);
                pluginCfg.put("script", compat ? escapeForSrcdoc(runtime.optString("script", "")) : "");
            }
            cfg.put("plugin", pluginCfg != null ? pluginCfg : JSONObject.NULL);

            ChannelItem ch = currentChannel;
            if (ch == null) ch = findChannel(pageUrl, currentPluginId);
            JSONObject channelCfg = new JSONObject();
            if (ch != null) {
                channelCfg.put("name", ch.name == null ? "" : ch.name);
                channelCfg.put("url", ch.url == null ? "" : ch.url);
                channelCfg.put("category", ch.category == null ? "" : ch.category);
                channelCfg.put("site", ch.site == null ? "" : ch.site);
                channelCfg.put("selector", isValidSelector(ch.selector) ? ch.selector : "");
            } else {
                channelCfg.put("name", currentName == null ? "" : currentName);
                channelCfg.put("url", pageUrl == null ? "" : pageUrl);
                channelCfg.put("category", "");
                channelCfg.put("site", "");
                channelCfg.put("selector", "");
            }
            cfg.put("channel", channelCfg);
            String keyUrl = ch != null && !TextUtils.isEmpty(ch.url) ? ch.url : pageUrl;
            cfg.put("channelKey", (currentPluginId == null ? "" : currentPluginId) + ":" + stripTrailingSlash(keyUrl));
            cfg.put("autoNext", autoNext);
            cfg.put("pageUrl", pageUrl == null ? "" : pageUrl);
            cfg.put("prevUrl", prevUrl == null ? "" : prevUrl);
            cfg.put("instanceId", instanceId);
        } catch (JSONException ignored) { }
        return cfg;
    }

    private static String jsonForJs(Object o) {
        if (o == null) return "null";
        String s = o.toString();
        return s.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
    }

    /** 转义内联 script 中的结束标签，避免插件脚本提前闭合 srcdoc 的 script 元素。 */
    private static String escapeForSrcdoc(String js) {
        if (js == null) return "";
        String lower = js.toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(js.length() + 16);
        int last = 0;
        int idx;
        while ((idx = lower.indexOf("</script", last)) >= 0) {
            sb.append(js, last, idx).append("<\\/");
            sb.append(js, idx + 2, idx + 8);
            last = idx + 8;
        }
        sb.append(js, last, js.length());
        return sb.toString();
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
    private static String etldPlusOne(String host) {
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
                + "var attempts=0,MAX_ATTEMPTS=12,EXITED=false,FS_CLICKED=false,CSS_FS=false,lastTry=0,FS_EXIT_INIT=false;\n"
                + "function visible(el){try{var r=el.getBoundingClientRect();var s=getComputedStyle(el);return r.width>0&&r.height>0&&s.display!=='none'&&s.visibility!=='hidden';}catch(e){return false;}}\n"
                + "function findVideo(){var vs=document.querySelectorAll('video');var best=null,area=0;for(var i=0;i<vs.length;i++){try{var r=vs[i].getBoundingClientRect();var a=r.width*r.height;if(a>area){area=a;best=vs[i];}}catch(e){}}return best;}\n"
                + "function nativeFs(){try{var n=!!(document.fullscreenElement||document.webkitFullscreenElement||document.mozFullScreenElement||document.msFullscreenElement);if(n)FS_EXIT_INIT=true;return n;}catch(e){return false;}}\n"
                + "function findFullscreenBtn(){\n"
                + "  try{var sel='" + FS_BTN_SELECTOR + "';var els=document.querySelectorAll(sel);var best=null,bestScore=-1;\n"
                + "    for(var i=0;i<els.length;i++){var el=els[i];if(!visible(el))continue;var t=((el.innerText||el.textContent||'')+'').trim();if(t.length>8)continue;\n"
                + "      var hint=((el.getAttribute('aria-label')||'')+(el.getAttribute('title')||'')+(el.className||'')+' '+t);\n"
                + "      if(/网页全屏|pagefullscreen|web\\s*full/i.test(hint))continue;\n"
                + "      var score=1;if(/full/i.test(el.className||'')||/全屏/i.test(t))score=2;\n"
                + "      if(score>bestScore){bestScore=score;best=el;}}\n"
                + "    return best;}catch(e){return null;}\n"
                + "}\n"
                + "function requestFs(el){\n"
                + "  try{if(el.requestFullscreen){var p=el.requestFullscreen();if(p&&p.catch)p.catch(function(){});return true;}\n"
                + "    if(el.webkitRequestFullscreen){el.webkitRequestFullscreen();return true;}\n"
                + "    if(el.webkitEnterFullscreen){el.webkitEnterFullscreen();return true;}}catch(e){}\n"
                + "  return false;\n"
                + "}\n"
                + "function injectCss(){\n"
                + "  if(document.getElementById('__tvfs_style'))return;\n"
                + "  var st=document.createElement('style');st.id='__tvfs_style';\n"
                + "  st.textContent='[data-tvfs=\"1\"]{position:fixed!important;z-index:2147483000!important;width:100vw!important;height:100vh!important;top:0!important;left:0!important;right:0!important;bottom:0!important;margin:0!important;background:#000!important;}'\n"
                + "    +'[data-tvfs=\"1\"] video{width:100%!important;height:100%!important;object-fit:contain!important;}'\n"
                + "    +'video::-webkit-media-controls{display:none!important;}video::-webkit-media-controls-enclosure{display:none!important;}video::-webkit-media-controls-panel{display:none!important;}video::-internal-media-controls-overlay-cast-button{display:none!important;}'\n"
                + "    +'html[data-tvfs-html=\"1\"],html[data-tvfs-html=\"1\"] body{overflow:hidden!important;}'\n"
                + "    +'[data-tvfs-hide=\"1\"]{display:none!important;}';\n"
                + "  (document.head||document.documentElement).appendChild(st);\n"
                + "}\n"
                + "function cssExit(){try{var els=document.querySelectorAll('[data-tvfs]');for(var i=0;i<els.length;i++){var e=els[i];e.style.cssText=e.__tvfsOld||'';try{delete e.dataset.tvfs;}catch(x){}}var hs=document.querySelectorAll('[data-tvfs-hide]');for(var j=0;j<hs.length;j++){try{delete hs[j].dataset.tvfsHide;}catch(x2){}}try{delete document.documentElement.dataset.tvfsHtml;}catch(x3){}CSS_FS=false;return true;}catch(e){return false;}}\n"
                + "function pickPlayerContainer(v){\n"
                + "  try{var sels=['#_video_player','#bilibili-player-wrap','#player-container','#video','#mgtv-player-wrap','#ykPlayer','.txp_player','.txp_videos_container','.video-js','#player','.fs-video','.player','.player-wrap','.bpx-player-container','#bilibili-player'];\n"
                + "    for(var i=0;i<sels.length;i++){try{var e=document.querySelector(sels[i]);if(e&&visible(e)&&e.contains(v))return e;}catch(x){}}\n"
                + "    var p=v.parentElement;for(var k=0;k<6&&p&&p!==document.body;k++){var c=(p.className||'')+' '+(p.id||'');if(/player|video|bpx|txp|yk|container|wrap|stage/i.test(c))return p;p=p.parentElement;}\n"
                + "  }catch(e){}\n"
                + "  return v;\n"
                + "}\n"
                + "function cssFakeFullscreen(){\n"
                + "  try{var v=findVideo();if(!v)return false;\n"
                + "    injectCss();\n"
                + "    var target=pickPlayerContainer(v);\n"
                + "    if(target&&target!==document.body&&target!==document.documentElement){target.dataset.tvfs='1';target.__tvfsOld=target.getAttribute('style')||'';}\n"
                + "    var hides=['.header_nav','.nav_wrapper_bg','.retrieve','.kj','.gwA18043_ind01','.bpx-player-sending-bar','.videoFull'];var tn=target;\n"
                + "    for(var i=0;i<hides.length;i++){try{var hs=document.querySelectorAll(hides[i]);for(var j=0;j<hs.length;j++){if(tn&&hs[j].contains(tn))continue;hs[j].dataset.tvfsHide='1';}}catch(x){}}\n"
                + "    document.documentElement.dataset.tvfsHtml='1';\n"
                + "    CSS_FS=true;return true;}catch(e){return false;}\n"
                + "}\n"
                + "function tryFullscreen(){\n"
                + "  if(EXITED||nativeFs())return;\n"
                + "  var now=Date.now();if(now-lastTry<1500&&attempts>0)return;lastTry=now;\n"
                + "  var v=findVideo();if(!v)return;\n"
                + "  if(!(v.readyState>=2)&&!(v.currentTime>0))return;\n"
                + "  attempts++;\n"
                + "  try{\n"
                + "    if(!CSS_FS&&attempts>=2){cssFakeFullscreen();}\n"
                + "    if(!FS_CLICKED){var btn=findFullscreenBtn();if(btn){FS_CLICKED=true;btn.click();}}\n"
                + "    if(!nativeFs()&&window.__tvNativeTouch){window.__tvNativeTouch.fullscreen();}\n"
                + "    if(nativeFs())return;\n"
                + "    if(!CSS_FS&&attempts>=4){cssFakeFullscreen();}\n"
                + "    if(!nativeFs()&&attempts>=8&&!CSS_FS){requestFs(v);requestFs(document.documentElement);}\n"
                + "    if(attempts>=MAX_ATTEMPTS&&!CSS_FS){cssFakeFullscreen();}\n"
                + "    if(!nativeFs()&&!CSS_FS)setTimeout(function(){try{tick();}catch(e){}},2000);\n"
                + "  }catch(e){}\n"
                + "}\n"
                + "function tick(){try{tryFullscreen();}catch(e){}}\n"
                + "document.addEventListener('fullscreenchange',function(){var n=nativeFs();if(n){FS_EXIT_INIT=true;return;}if(FS_EXIT_INIT&&!CSS_FS){EXITED=true;FS_EXIT_INIT=false;}});\n"
                + "window.__tvFsExit=function(){EXITED=true;};\n"
                + "window.__tvFullscreen={request:function(){EXITED=false;lastTry=0;attempts=0;tick();},try:tick,exit:function(){var had=false;try{if(document.fullscreenElement||document.webkitFullscreenElement){had=true;if(document.exitFullscreen)document.exitFullscreen();else if(document.webkitExitFullscreen)document.webkitExitFullscreen();}}catch(e){}if(CSS_FS){had=cssExit()||had;}if(had)EXITED=true;return had;},isFull:function(){return nativeFs()||CSS_FS;}};\n"
                + "setInterval(tick,1500);\n"
                + "})();";
    }

    /** 全屏按钮候选选择器（含常见拼音类名 quanping，如优酷 kui-toplayer-quanping）。 */
    private static final String FS_BTN_SELECTOR =
            "[class*=fullscreen],[id*=fullscreen],[class*=fullScreen],[id*=fullScreen],[class*=quanping],[id*=quanping],"
            + "[aria-label*=全屏],[title*=全屏]";

    // ------------------------------------------------------------ 插件内核运行时（主页面）、沙箱 BOOTSTRAP（iframe）

    /** iframe 沙箱内 BOOTSTRAP：构造 ctx 8 项工具、消息校验、握手与能力调用。 */
    private static final String BOOTSTRAP_JS = """
(function(){
'use strict';
var BOOT={};
try{BOOT=JSON.parse(window.name||'{}')||{};}catch(e){}
var INSTANCE_ID=String(BOOT.instanceId||'');
var EPOCH=Number(BOOT.epoch)||0;
var CAPS=(BOOT.capabilities&&BOOT.capabilities.slice)?BOOT.capabilities.slice():[];
var pending={};
var seq=0;
var listeners={play:[],pause:[],ended:[]};
var ctx={};
ctx.env={pageUrl:'',prevUrl:'',host:'',plugin:(BOOT.plugin||{}),channel:(BOOT.channel||{}),channelKey:(BOOT.channelKey||'')};
function post(m){m.__tv=1;m.instanceId=INSTANCE_ID;m.epoch=EPOCH;try{parent.postMessage(m,'*');}catch(e){}}
function tool(name,args,timeoutMs){
  var callId='t'+INSTANCE_ID+'_'+EPOCH+'_'+(++seq);
  return new Promise(function(resolve,reject){
    pending[callId]={resolve:resolve,reject:reject,timer:0};
    var to=Number(timeoutMs)||70000;if(to<1000)to=1000;if(to>120000)to=120000;
    pending[callId].timer=setTimeout(function(){
      var p=pending[callId];if(!p)return;
      delete pending[callId];
      reject(new Error('tool-timeout'));
    },to);
    post({type:'tool',callId:callId,tool:name,args:(args==null?{}:args)});
  });
}
function updateEnv(env){if(env&&typeof env==='object'){ctx.env=env;}}
window.addEventListener('message',function(e){
  if(e.source!==window.parent)return;
  var m=e.data;
  if(!m||m.__tv!==1)return;
  if(m.instanceId!==INSTANCE_ID||m.epoch!==EPOCH)return;
  if(m.type==='env'){updateEnv(m.env);return;}
  if(m.type==='toolResult'){
    var p=pending[m.callId];if(!p)return;
    delete pending[m.callId];
    if(p.timer)clearTimeout(p.timer);
    if(m.ok){p.resolve(m.result===undefined?null:m.result);}
    else{var err=new Error(m.message?((m.error||'tool-error')+': '+m.message):(m.error||'tool-error'));err.code=m.error||'tool-error';p.reject(err);}
    return;
  }
  if(m.type==='videoEvent'){
    var arr=listeners[m.event]||[];
    for(var i=0;i<arr.length;i++){try{arr[i](m.state||{});}catch(x){}}
    return;
  }
  if(m.type==='invoke'){handleInvoke(m);return;}
});
function handleInvoke(m){
  var cap=String(m.cap||'');
  var callId=String(m.callId||'');
  function reply(ok,value,error,message){post({type:'result',callId:callId,ok:!!ok,value:value===undefined?null:value,error:error||'',message:message||''});}
  if(CAPS.indexOf(cap)<0){reply(false,null,'not-declared');return;}
  var fn=null;
  try{fn=window.__tvBrowserPlugin?window.__tvBrowserPlugin[cap]:null;}catch(e){fn=null;}
  if(typeof fn!=='function'){reply(false,null,'not-implemented');return;}
  updateEnv(m.env);
  var args=(m.args&&m.args.slice)?m.args.slice():[];
  Promise.resolve().then(function(){
    return fn.apply(window.__tvBrowserPlugin,[ctx].concat(args));
  }).then(function(r){reply(true,r);},function(err){
    reply(false,null,'plugin-error',String((err&&err.message)||err));
  });
}
ctx.request=function(url,opts){
  opts=opts||{};
  var tmo=Number(opts.timeout)||15000;if(tmo<1000)tmo=1000;if(tmo>60000)tmo=60000;
  return tool('request',{
    url:String(url==null?'':url),
    method:opts.method||'GET',
    headers:(opts.headers&&typeof opts.headers==='object')?opts.headers:{},
    body:(opts.body==null?'':String(opts.body)),
    timeout:tmo
  },tmo+8000).then(function(res){
    var body=(res&&typeof res.body==='string')?res.body:'';
    var out={ok:!!(res&&res.ok),status:(res&&res.status)||0,body:body,error:(res&&res.error)||''};
    out.text=function(){return Promise.resolve(body);};
    out.json=function(){try{return Promise.resolve(JSON.parse(body));}catch(e){return Promise.reject(e);}};
    return out;
  });
};
ctx.dom={
  query:function(sel){return tool('dom',{op:'query',selector:sel});},
  queryAll:function(sel){return tool('dom',{op:'queryAll',selector:sel});},
  click:function(target){return tool('dom',{op:'click',target:target});},
  text:function(target){return tool('dom',{op:'text',target:target});},
  attr:function(target,name){return tool('dom',{op:'attr',target:target,name:name});},
  wait:function(sel,timeoutMs){var t=Number(timeoutMs)||10000;if(t<0)t=0;if(t>30000)t=30000;return tool('dom',{op:'wait',selector:sel,timeoutMs:t},t+5000);}
};
ctx.video=function(){
  var ctl={
    play:function(){return tool('video',{op:'play'});},
    pause:function(){return tool('video',{op:'pause'});},
    seek:function(delta){return tool('video',{op:'seek',delta:Number(delta)||0});},
    on:function(event,cb){var k=String(event||'');if(listeners[k]&&typeof cb==='function'){if(listeners[k].indexOf(cb)<0)listeners[k].push(cb);}return tool('video',{op:'subscribe',event:k});},
    refresh:function(){return tool('video',{op:'get'});}
  };
  var p=tool('video',{op:'get'}).then(function(state){
    try{
      if(state&&typeof state==='object'){
        ctl.found=!!state.found;ctl.currentTime=state.currentTime;ctl.duration=state.duration;ctl.paused=state.paused;ctl.ended=state.ended;
      }
    }catch(e){}
    return ctl;
  });
  p.play=ctl.play;p.pause=ctl.pause;p.seek=ctl.seek;p.on=ctl.on;p.refresh=ctl.refresh;
  return p;
};
ctx.navigate=function(url){return tool('navigate',{url:String(url==null?'':url)});};
ctx.episodes={set:function(list){return tool('episodes',{list:list});}};
ctx.qualities={set:function(list,currentIndex){return tool('qualities',{list:list,currentIndex:currentIndex});}};
ctx.storage={
  get:function(key){return tool('storage',{op:'get',key:String(key==null?'':key)});},
  set:function(key,value){return tool('storage',{op:'set',key:String(key==null?'':key),value:(value===undefined?null:value)});}
};
ctx.log=function(){
  var parts=[];
  for(var i=0;i<arguments.length;i++){
    var a=arguments[i];
    if(typeof a==='string'){parts.push(a);}
    else{try{parts.push(JSON.stringify(a));}catch(e){parts.push(String(a));}}
  }
  return tool('log',{message:parts.join(' ')});
};
var started=false;
window.__tvBootStart=function(){
  if(started)return;
  started=true;
  try{post({type:'hello'});}catch(e){}
};
setTimeout(function(){try{window.__tvBootStart();}catch(e){}},800);
})();
""";

    /** 主页面内核运行时：window.__tvKernel / window.__tvBrowser + 默认能力 + 工具桥。 */
    private static final String KERNEL_RUNTIME_JS = """
var K={};
K.plugin=(CFG&&CFG.plugin)||null;
K.channel=(CFG&&CFG.channel)||null;
K.channelKey=(CFG&&CFG.channelKey)||'';
K.autoNext=!!(CFG&&CFG.autoNext);
K.instanceId=(CFG&&CFG.instanceId)||'';
K.epoch=0;
K.pageUrl='';
K.prevUrl=(CFG&&CFG.prevUrl)||'';
K.ready=false;
K.frame=null;
K.handles={};
K.handleSeq=0;
K.callSeq=0;
K.pendingCaps={};
K.pendingTools={};
K.episodes=[];
K.qualities=[];
K.currentQualityIndex=-1;
K.pickSelector=null;
K.pickHandle=null;
K.waitActive=0;

function klog(m){try{console.log('[tvKernel] '+m);}catch(e){}}
function hostOf(u){try{return new URL(u).hostname.toLowerCase();}catch(e){return '';}}
function declaredDomains(){return (K.plugin&&K.plugin.declaredDomains)||[];}
function domainDeclared(host){
  if(!host)return false;
  var ds=declaredDomains();
  for(var i=0;i<ds.length;i++){var d=String(ds[i]).toLowerCase();if(!d)continue;
    if(host===d||host.slice(-(d.length+1))==='.'+d)return true;}
  return false;
}
function inScope(){return domainDeclared(hostOf(location.href));}
function sanitizeUrl(u,force){
  try{var p=new URL(u);var h=p.hostname.toLowerCase();
    if(!force&&domainDeclared(h))return u;
    return p.protocol+'//'+p.hostname+'/';}catch(e){return u;}
}
function buildEnv(){
  var scope=inScope();
  var env={pageUrl:sanitizeUrl(K.pageUrl||location.href,!scope),prevUrl:(K.prevUrl?sanitizeUrl(K.prevUrl,!scope):''),host:hostOf(location.href)};
  if(K.plugin){env.plugin={id:K.plugin.id,version:K.plugin.version};}
  var ch=K.channel||{};
  env.channel={name:ch.name||'',url:ch.url||'',category:ch.category||'',site:ch.site||''};
  env.channelKey=K.channelKey||'';
  return env;
}
var SEL_BAD={34:1,39:1,92:1,60:1,62:1,13:1,10:1};
function validSelector(s){
  if(typeof s!=='string')return false;
  if(!s||s.length>256)return false;
  for(var i=0;i<s.length;i++){if(SEL_BAD[s.charCodeAt(i)])return false;}
  return true;
}
function isHandle(v){return !!v&&typeof v==='object'&&typeof v.__handle==='string'&&!!v.__handle;}
function storeHandle(el,selector,index){var id='h'+(++K.handleSeq);K.handles[id]={el:el,selector:selector,index:index||0};return {__handle:id};}
function resolveHandleObj(h){
  var rec=K.handles[h.__handle];
  if(!rec)return {err:'invalid-handle'};
  var el=rec.el;var ok=false;
  try{ok=!!el&&(el.isConnected!==undefined?el.isConnected:document.contains(el));}catch(e){ok=false;}
  if(!ok){
    try{var els=document.querySelectorAll(rec.selector);var cand=(rec.index||0)<els.length?els[rec.index||0]:null;
      if(cand){rec.el=cand;return {el:cand};}}catch(e){}
    return {err:'stale-handle'};
  }
  return {el:el};
}
function targetOf(arg){
  if(isHandle(arg))return resolveHandleObj(arg);
  if(!validSelector(arg))return {err:'invalid-selector'};
  var el=null;
  try{el=document.querySelector(arg);}catch(e){return {err:'invalid-selector'};}
  if(!el)return {err:'not-found'};
  return {el:el};
}
function visible(el){try{var r=el.getBoundingClientRect();var s=getComputedStyle(el);return r.width>0&&r.height>0&&s.display!=='none'&&s.visibility!=='hidden';}catch(e){return false;}}
function asVideo(el){
  if(!el)return null;
  if(el.tagName==='VIDEO')return el;
  try{var v=el.querySelector('video');if(v)return v;}catch(e){}
  return null;
}
function defaultFindVideo(){
  var vs=document.querySelectorAll('video');var best=null,area=0;
  for(var i=0;i<vs.length;i++){if(!visible(vs[i]))continue;
    try{var r=vs[i].getBoundingClientRect();var a=r.width*r.height;if(a>area){area=a;best=vs[i];}}catch(e){}}
  if(!best){for(var j=0;j<vs.length;j++){try{var r2=vs[j].getBoundingClientRect();var a2=r2.width*r2.height;if(a2>area){area=a2;best=vs[j];}}catch(e){}}}
  return best;
}
function findMainVideo(){
  if(K.pickSelector){try{var v=asVideo(document.querySelector(K.pickSelector));if(v)return v;}catch(e){}}
  if(K.pickHandle){var r=resolveHandleObj(K.pickHandle);if(!r.err){var v2=asVideo(r.el);if(v2)return v2;}}
  return defaultFindVideo();
}

var MANUAL_PAUSE=false;
var lastEndedAt=0;
var SEL_NEXT=(K.channel&&validSelector(K.channel.selector))?K.channel.selector:'';
function defaultPlay(){var v=findMainVideo();if(!v)return false;try{MANUAL_PAUSE=false;var p=v.play();if(p&&p.catch)p.catch(function(){});return true;}catch(e){return false;}}
function defaultPause(){var v=findMainVideo();if(!v)return false;try{MANUAL_PAUSE=true;v.pause();return true;}catch(e){return false;}}
function defaultTogglePlay(){var v=findMainVideo();if(!v)return false;try{if(v.paused)return defaultPlay();return defaultPause();}catch(e){return false;}}
function defaultSeek(d){var v=findMainVideo();if(!v)return false;try{var n=Number(d);if(!isFinite(n))return false;var t=(isFinite(v.currentTime)?v.currentTime:0)+n;if(t<0)t=0;if(isFinite(v.duration)&&v.duration>0&&t>v.duration)t=v.duration;v.currentTime=t;return true;}catch(e){return false;}}
function clickPlayBtn(){
  try{
    var sel='.bpx-player-ctrl-play,.txp_btn_play,.kui-play-icon-0,.vjs-big-play-button,.vjs-play-control,.txp-btn-play,.prism-play-btn,[aria-label=播放],[aria-label=暂停],[title=播放],[title=暂停]';
    var els=document.querySelectorAll(sel);
    for(var i=0;i<els.length;i++){var el=els[i];if(!visible(el))continue;
      var h=((el.className||'')+' '+(el.getAttribute('aria-label')||'')+' '+(el.getAttribute('title')||''));
      if(/fullscreen|全屏|next|下一|prev|上一/i.test(h))continue;
      el.click();return true;}
  }catch(e){}
  return false;
}
function clickNextByText(){
  try{
    var sel='button,a,[role=button],div,span,li';
    var re1=/下一集|下集|next\\s*episode/i;
    var re2=/下一期|下一回|下一集|下集/i;
    var re3=/^\\s*next\\s*$/i;
    var bad=/下一页|next\\s*page/i;
    var els=document.querySelectorAll(sel);
    for(var i=0;i<els.length;i++){var el=els[i];var t=(el.innerText||el.textContent||'').trim();if(!t||t.length>20)continue;if(bad.test(t))continue;
      if(re1.test(t)||re2.test(t)||re3.test(t)){if(visible(el)&&!el.disabled){el.click();return true;}}}
  }catch(e){}
  return false;
}
function clickPrevByText(){
  try{
    var sel='button,a,[role=button]';
    var re=/^(上一集|上集|前一集|上一话|上一期|上一回|previous)\\s*$/i;
    var els=document.querySelectorAll(sel);
    for(var j=els.length-1;j>=0;j--){var el=els[j];var t=((el.innerText||el.textContent||'')+'').trim();if(!t||t.length>20)continue;
      if(re.test(t)&&visible(el)&&!el.disabled){el.click();return true;}}
  }catch(e){}
  return false;
}
function defaultPrev(){try{return clickPrevByText();}catch(e){return false;}}
function defaultNext(){
  if(SEL_NEXT){try{var e=document.querySelector(SEL_NEXT);if(e&&visible(e)){e.click();return true;}}catch(x){}}
  return clickNextByText();
}
function defaultFullscreen(){
  try{if(window.__tvFullscreen){if(window.__tvFullscreen.request)window.__tvFullscreen.request();else window.__tvFullscreen.try();return true;}}catch(e){}
  try{var v=findMainVideo();if(v){if(v.requestFullscreen){var p=v.requestFullscreen();if(p&&p.catch)p.catch(function(){});return true;}if(v.webkitEnterFullscreen){v.webkitEnterFullscreen();return true;}}}catch(e){}
  try{var de=document.documentElement;if(de&&de.requestFullscreen){var p2=de.requestFullscreen();if(p2&&p2.catch)p2.catch(function(){});return true;}if(de&&de.webkitRequestFullscreen){de.webkitRequestFullscreen();return true;}}catch(e){}
  return false;
}
function defaultOk(){
  try{if(clickPlayBtn()){setTimeout(function(){try{var v=findMainVideo();if(v)MANUAL_PAUSE=v.paused;}catch(e){}},400);return true;}}catch(e){}
  return defaultTogglePlay();
}
function videoStateOf(v){
  if(!v)return {found:false,currentTime:0,duration:0,paused:true,ended:false};
  return {found:true,currentTime:isFinite(v.currentTime)?v.currentTime:0,duration:isFinite(v.duration)?v.duration:0,paused:!!v.paused,ended:!!v.ended};
}
function sendVideoEvent(name,v){postToFrame({type:'videoEvent',event:name,state:videoStateOf(v)});}
function attachVideoEvents(v){
  if(!v||v.__tvEvHooked)return;
  v.__tvEvHooked=true;
  var names=['play','pause','ended'];
  for(var i=0;i<names.length;i++){
    (function(name){try{v.addEventListener(name,function(){sendVideoEvent(name,v);},false);}catch(e){}})(names[i]);
  }
}
function onEnded(){
  if(!K.autoNext)return;
  var now=Date.now();if(now-lastEndedAt<5000)return;lastEndedAt=now;
  try{invoke('next',[],defaultNext).catch(function(){});}catch(e){}
}
function playAll(){
  try{
    var vs=document.querySelectorAll('video');
    for(var i=0;i<vs.length;i++){
      (function(v){
        if(v.__tvHooked)return;
        v.__tvHooked=true;
        try{var p=v.play();if(p&&p.catch)p.catch(function(){});}catch(e){}
        try{v.addEventListener('canplay',function(){try{if(!MANUAL_PAUSE)v.play();}catch(e){}});}catch(e){}
        try{v.addEventListener('ended',function(){onEnded();},false);}catch(e){}
        try{v.addEventListener('pause',function(){
          if(v.ended||MANUAL_PAUSE)return;
          setTimeout(function(){try{if(v.paused&&!v.ended&&!MANUAL_PAUSE)v.play();}catch(e){}},300);
        },false);}catch(e){}
        attachVideoEvents(v);
      })(vs[i]);
    }
  }catch(e){}
}
function postToFrame(msg){
  if(!K.frame||!K.frame.contentWindow)return;
  try{msg.__tv=1;msg.instanceId=K.instanceId;msg.epoch=K.epoch;K.frame.contentWindow.postMessage(msg,'*');}catch(e){}
}
function toolDone(m,ok,result,error,message){
  if(!m||!m.callId)return;
  postToFrame({type:'toolResult',callId:m.callId,ok:!!ok,result:(result===undefined?null:result),error:error||'',message:message||''});
}

function declared(cap){
  var caps=(K.plugin&&K.plugin.capabilities)||[];
  for(var i=0;i<caps.length;i++){if(caps[i]===cap)return true;}
  return false;
}
function runFallback(p){
  if(p.fallback){try{p.resolve(p.fallback());return;}catch(e){}}
  p.resolve(undefined);
}
function invoke(cap,args,fallback,timeoutMs){
  args=args||[];
  var to=timeoutMs||5000;
  if(!K.plugin||!declared(cap)||!K.ready||!K.frame){return Promise.resolve(fallback?fallback():undefined);}
  var callId='c'+(++K.callSeq);
  return new Promise(function(resolve,reject){
    K.pendingCaps[callId]={cap:cap,resolve:resolve,reject:reject,fallback:fallback,timer:0};
    K.pendingCaps[callId].timer=setTimeout(function(){
      var p=K.pendingCaps[callId];if(!p)return;
      delete K.pendingCaps[callId];
      klog('capability '+cap+' 超时，回退内核默认');
      runFallback(p);
    },to);
    postToFrame({type:'invoke',callId:callId,cap:cap,args:args,env:buildEnv()});
  });
}
function onPluginResult(m){
  var p=K.pendingCaps[m.callId];if(!p)return;
  delete K.pendingCaps[m.callId];
  if(p.timer)clearTimeout(p.timer);
  if(m.ok){p.resolve(m.value===undefined?null:m.value);return;}
  klog('capability '+p.cap+' 失败：'+(m.error||'')+(m.message?('：'+m.message):''));
  runFallback(p);
}
function handleDomTool(m,args){
  if(!inScope()){toolDone(m,false,null,'out-of-scope');return;}
  var op=String(args.op||'');
  if(op==='query'||op==='queryAll'){
    var sel=args.selector;
    if(!validSelector(sel)){toolDone(m,false,null,'invalid-selector');return;}
    try{
      if(op==='query'){
        var el=document.querySelector(sel);
        toolDone(m,true,el?storeHandle(el,sel,0):null);
      }else{
        var els=document.querySelectorAll(sel);var out=[];
        for(var i=0;i<els.length;i++){out.push(storeHandle(els[i],sel,i));}
        toolDone(m,true,out);
      }
    }catch(e){toolDone(m,false,null,'invalid-selector');}
    return;
  }
  if(op==='click'){
    var t=targetOf(args.target);if(t.err){toolDone(m,false,null,t.err);return;}
    try{t.el.click();toolDone(m,true,true);}catch(e){toolDone(m,false,null,'click-failed');}
    return;
  }
  if(op==='text'){
    var t2=targetOf(args.target);if(t2.err){toolDone(m,false,null,t2.err);return;}
    var txt='';try{txt=String(t2.el.textContent==null?'':t2.el.textContent);}catch(e){}
    toolDone(m,true,txt);
    return;
  }
  if(op==='attr'){
    var name=String(args.name||'');
    if(!name||name.length>64){toolDone(m,false,null,'invalid-attr');return;}
    var t3=targetOf(args.target);if(t3.err){toolDone(m,false,null,t3.err);return;}
    var val=null;try{val=t3.el.getAttribute(name);}catch(e){}
    toolDone(m,true,val===null?null:String(val));
    return;
  }
  if(op==='wait'){
    var selw=String(args.selector||'');
    if(!validSelector(selw)){toolDone(m,false,null,'invalid-selector');return;}
    var tmo=Number(args.timeoutMs)||10000;
    if(!(tmo>0))tmo=10000;
    if(tmo>30000)tmo=30000;
    if(K.waitActive>=4){toolDone(m,false,null,'too-many-waits');return;}
    K.waitActive++;
    var startEpoch=K.epoch;
    var started=Date.now();
    var timer=setInterval(function(){
      if(K.epoch!==startEpoch){
        clearInterval(timer);K.waitActive=Math.max(0,K.waitActive-1);
        toolDone(m,false,null,'navigation-interrupted');return;
      }
      var el=null;try{el=document.querySelector(selw);}catch(e){}
      if(el){
        clearInterval(timer);K.waitActive=Math.max(0,K.waitActive-1);
        toolDone(m,true,storeHandle(el,selw,0));return;
      }
      if(Date.now()-started>=tmo){
        clearInterval(timer);K.waitActive=Math.max(0,K.waitActive-1);
        toolDone(m,true,null);
      }
    },250);
    return;
  }
  toolDone(m,false,null,'unknown-op');
}
function handleVideoTool(m,args){
  if(!inScope()){toolDone(m,false,null,'out-of-scope');return;}
  var op=String(args.op||'');
  if(op==='get'){
    var v=findMainVideo();attachVideoEvents(v);
    toolDone(m,true,videoStateOf(v));
    return;
  }
  if(op==='play'){toolDone(m,true,!!defaultPlay());return;}
  if(op==='pause'){toolDone(m,true,!!defaultPause());return;}
  if(op==='seek'){toolDone(m,true,!!defaultSeek(args.delta));return;}
  if(op==='subscribe'){var v2=findMainVideo();attachVideoEvents(v2);toolDone(m,true,true);return;}
  toolDone(m,false,null,'unknown-op');
}
function validateEpisodes(list){
  if(!Array.isArray(list))return {ok:false,error:'invalid-list'};
  if(list.length>200)return {ok:false,error:'too-many-episodes'};
  var out=[];
  for(var i=0;i<list.length;i++){
    var it=list[i];
    if(!it||typeof it!=='object')return {ok:false,error:'invalid-item'};
    var name=it.name;var url=it.url;
    if(typeof name!=='string'||!name||name.length>64)return {ok:false,error:'invalid-name'};
    if(typeof url!=='string'||url.length>2048)return {ok:false,error:'invalid-url'};
    out.push(it);
  }
  return {ok:true,list:out};
}
function validateQualities(list,currentIndex){
  if(!Array.isArray(list))return {ok:false,error:'invalid-list'};
  if(list.length>50)return {ok:false,error:'too-many-qualities'};
  var out=[];
  for(var i=0;i<list.length;i++){
    var it=list[i];
    if(!it||typeof it!=='object')return {ok:false,error:'invalid-item'};
    var name=it.name;
    if(typeof name!=='string'||!name||name.length>64)return {ok:false,error:'invalid-name'};
    out.push(name);
  }
  var cur=-1;
  if(typeof currentIndex==='number'&&isFinite(currentIndex)){
    cur=Math.floor(currentIndex);
    if(cur<0||cur>=out.length)cur=-1;
  }
  return {ok:true,list:out,currentIndex:cur};
}
function handleReportTool(m,tool,args){
  if(!inScope()){toolDone(m,false,null,'out-of-scope');return;}
  if(tool==='episodes'){
    var v=validateEpisodes(args.list);
    if(!v.ok){toolDone(m,false,null,v.error);return;}
    K.episodes=v.list;
    forwardNativeTool(m,'episodes',{list:v.list});
    return;
  }
  var q=validateQualities(args.list,args.currentIndex);
  if(!q.ok){toolDone(m,false,null,q.error);return;}
  K.qualities=q.list;K.currentQualityIndex=q.currentIndex;
  forwardNativeTool(m,'qualities',{list:q.list,currentIndex:q.currentIndex});
}
function onFrameTool(m){
  var tool=String(m.tool||'');
  var args=(m.args&&typeof m.args==='object')?m.args:{};
  if(tool==='dom'){handleDomTool(m,args);return;}
  if(tool==='video'){handleVideoTool(m,args);return;}
  if(tool==='episodes'||tool==='qualities'){handleReportTool(m,tool,args);return;}
  if(tool==='request'||tool==='storage'||tool==='log'||tool==='navigate'){forwardNativeTool(m,tool,args);return;}
  toolDone(m,false,null,'unknown-tool');
}
function forwardNativeTool(m,tool,args){
  var callId=String(m.callId||'');
  if(!callId){toolDone(m,false,null,'invalid-call');return;}
  var payload='';
  try{payload=JSON.stringify(args||{});}catch(e){toolDone(m,false,null,'invalid-args');return;}
  if(payload.length>2097152){toolDone(m,false,null,'payload-too-large');return;}
  if(!window.__tvNativeTool){toolDone(m,false,null,'bridge-unavailable');return;}
  var timeoutMs=(tool==='request')?70000:15000;
  K.pendingTools[callId]={frameMsg:m,timer:setTimeout(function(){
    var p=K.pendingTools[callId];if(!p)return;
    delete K.pendingTools[callId];
    toolDone(p.frameMsg,false,null,'tool-timeout');
  },timeoutMs)};
  try{
    window.__tvNativeTool.call(K.plugin?K.plugin.id:'',K.instanceId,callId,tool,payload);
  }catch(e){
    var p=K.pendingTools[callId];
    if(p){delete K.pendingTools[callId];if(p.timer)clearTimeout(p.timer);}
    toolDone(m,false,null,'bridge-unavailable');
  }
}
K.toolResult=function(callId,ok,json){
  var p=K.pendingTools[callId];if(!p)return;
  delete K.pendingTools[callId];
  if(p.timer)clearTimeout(p.timer);
  var payload=null;
  try{payload=json?JSON.parse(json):null;}catch(e){payload=null;}
  var result=ok?((payload&&typeof payload==='object'&&payload.hasOwnProperty('result'))?payload.result:payload):null;
  var err=ok?'':((payload&&typeof payload==='object'&&payload.error)||'tool-error');
  var msg=ok?'':((payload&&typeof payload==='object'&&payload.message)||'');
  toolDone(p.frameMsg,!!ok,result,err,msg);
};
function reportToNative(tool,args){
  try{
    if(!window.__tvNativeTool)return;
    var callId='p'+(++K.callSeq);
    var payload=JSON.stringify(args||{});
    if(payload.length>2097152)return;
    window.__tvNativeTool.call(K.plugin?K.plugin.id:'',K.instanceId,callId,tool,payload);
  }catch(e){klog('上报失败：'+e);}
}
function pullList(kind){
  return invoke(kind,[],function(){return null;}).then(function(list){
    if(!Array.isArray(list))return list;
    if(kind==='episodes'){
      var v=validateEpisodes(list);
      if(v.ok){K.episodes=v.list;reportToNative('episodes',{list:v.list,pull:true});}
      else{klog('episodes 拉取结果无效：'+v.error);}
    }else{
      var q=validateQualities(list,-1);
      if(q.ok){K.qualities=q.list;K.currentQualityIndex=q.currentIndex;reportToNative('qualities',{list:q.list,currentIndex:q.currentIndex,pull:true});}
      else{klog('qualities 拉取结果无效：'+q.error);}
    }
    return list;
  }).catch(function(e){klog(kind+' 拉取失败：'+e);return null;});
}
function applyPickResult(r){
  if(typeof r==='string'&&validSelector(r)){K.pickSelector=r;K.pickHandle=null;return;}
  if(r&&typeof r==='object'&&typeof r.__handle==='string'){K.pickHandle={__handle:r.__handle};K.pickSelector=null;return;}
  K.pickSelector=null;K.pickHandle=null;
}
function pickVideoInvoke(){
  return invoke('pickVideo',[],function(){return null;}).then(function(r){applyPickResult(r);try{attachVideoEvents(findMainVideo());}catch(e){}return r;}).catch(function(e){klog('pickVideo 失败：'+e);});
}
function onHandshake(){
  postToFrame({type:'env',env:buildEnv()});
  try{attachVideoEvents(findMainVideo());}catch(e){}
  if(declared('onPageLoaded')){invoke('onPageLoaded',[],function(){return undefined;}).catch(function(e){klog('onPageLoaded 失败：'+e);});}
  if(declared('pickVideo')){pickVideoInvoke();}
}
function destroyFrameInternal(){
  K.ready=false;
  try{if(K.frame&&K.frame.parentNode)K.frame.parentNode.removeChild(K.frame);}catch(e){}
  K.frame=null;
}
K.destroyFrame=function(){destroyFrameInternal();};
function createFrame(){
  if(!K.plugin||!K.plugin.id)return;
  try{
    var f=document.createElement('iframe');
    f.setAttribute('sandbox','allow-scripts');
    f.setAttribute('aria-hidden','true');
    f.setAttribute('tabindex','-1');
    f.style.cssText='position:absolute;left:-9999px;top:0;width:1px;height:1px;border:0;visibility:hidden;';
    var boot={instanceId:K.instanceId,epoch:K.epoch,plugin:{id:K.plugin.id,version:K.plugin.version},capabilities:(K.plugin.capabilities||[]),channel:(K.channel||{}),channelKey:(K.channelKey||'')};
    try{f.name=JSON.stringify(boot);}catch(e){}
    var pluginSrc=String(K.plugin.script||'');
    var srcdoc='<!doctype html><html><head><meta charset="utf-8"></head><body><script>'+BOOTSTRAP_SRC+'</script><script>'+pluginSrc+'</script><script>try{window.__tvBootStart&&window.__tvBootStart();}catch(e){}</script></body></html>';
    f.srcdoc=srcdoc;
    K.frame=f;
    (document.body||document.documentElement).appendChild(f);
  }catch(e){K.frame=null;klog('创建插件 iframe 失败：'+e);}
}

window.addEventListener('message',function(e){
  if(!K.frame||e.source!==K.frame.contentWindow)return;
  var m=e.data;
  if(!m||m.__tv!==1)return;
  if(m.instanceId!==K.instanceId)return;
  if(m.epoch!==K.epoch)return;
  if(m.type==='hello'){if(!K.ready){K.ready=true;onHandshake();}return;}
  if(m.type==='result'){onPluginResult(m);return;}
  if(m.type==='tool'){onFrameTool(m);return;}
});
K.beginNavigation=function(url,prevOverride){
  K.prevUrl=(prevOverride!==undefined&&prevOverride!==null)?String(prevOverride):(K.pageUrl||'');
  K.pageUrl=String(url||location.href);
  K.epoch=K.epoch+1;
  K.ready=false;
  K.episodes=[];K.qualities=[];K.currentQualityIndex=-1;
  K.handles={};K.handleSeq=0;K.waitActive=0;K.pickSelector=null;K.pickHandle=null;
  var capIds=Object.keys(K.pendingCaps);
  for(var i=0;i<capIds.length;i++){
    var p=K.pendingCaps[capIds[i]];delete K.pendingCaps[capIds[i]];
    if(p.timer)clearTimeout(p.timer);
    try{if(p.reject)p.reject(new Error('navigation-interrupted'));}catch(e){}
  }
  var toolIds=Object.keys(K.pendingTools);
  for(var j=0;j<toolIds.length;j++){
    var q=K.pendingTools[toolIds[j]];delete K.pendingTools[toolIds[j]];
    if(q.timer)clearTimeout(q.timer);
    if(q.frameMsg)toolDone(q.frameMsg,false,null,'navigation-interrupted');
  }
  destroyFrameInternal();
  createFrame();
};
(function(){
  function spaChange(){
    try{
      var u=location.href;
      if(u===K.pageUrl)return;
      K.prevUrl=K.pageUrl||'';
      K.pageUrl=u;
      postToFrame({type:'env',env:buildEnv()});
    }catch(e){}
  }
  try{
    var _ps=history.pushState;
    history.pushState=function(){var r=_ps.apply(history,arguments);setTimeout(spaChange,0);return r;};
  }catch(e){}
  try{
    var _rs=history.replaceState;
    history.replaceState=function(){var r=_rs.apply(history,arguments);setTimeout(spaChange,0);return r;};
  }catch(e){}
  window.addEventListener('popstate',function(){setTimeout(spaChange,0);});
  window.addEventListener('hashchange',function(){setTimeout(spaChange,0);});
})();
window.__tvKernel={
  get epoch(){return K.epoch;},
  get pageUrl(){return K.pageUrl;},
  get prevUrl(){return K.prevUrl;},
  get frames(){var o={};if(K.frame&&K.instanceId)o[K.instanceId]=K.frame;return o;},
  get ready(){return K.ready;},
  plugin:K.plugin,
  channel:K.channel,
  invoke:invoke,
  toolResult:function(callId,ok,json){K.toolResult(callId,ok,json);},
  beginNavigation:K.beginNavigation,
  destroyFrame:K.destroyFrame,
  env:buildEnv
};
window.__tvBrowser={
  ok:function(){return invoke('ok',[],defaultOk);},
  play:function(){return invoke('play',[],defaultPlay);},
  pause:function(){return invoke('pause',[],defaultPause);},
  togglePlay:function(){return invoke('togglePlay',[],defaultTogglePlay);},
  seek:function(d){return invoke('seek',[d],function(){return defaultSeek(d);});},
  prev:function(){return invoke('prev',[],defaultPrev);},
  next:function(){return invoke('next',[],defaultNext);},
  fullscreen:function(){return invoke('fullscreen',[],defaultFullscreen);},
  pickVideo:function(){return pickVideoInvoke();},
  episodes:function(){return pullList('episodes');},
  playEpisode:function(ep){return invoke('playEpisode',[ep],function(){return false;});},
  qualities:function(){return pullList('qualities');},
  setQuality:function(index){return invoke('setQuality',[index],function(){return false;},10000);},
  toggleDrawer:function(){try{if(window.__tvNativeTool&&window.__tvNativeTool.toggleDrawer)window.__tvNativeTool.toggleDrawer();}catch(e){}}
};
K.beginNavigation(CFG.pageUrl,CFG.prevUrl||'');
playAll();
setInterval(function(){playAll();},1500);
""";

    private static String buildKernelRuntimeJs(JSONObject cfg) {
        return "(function(){\n"
                + "if(window.__tvKernel){try{window.__tvKernel.destroyFrame();}catch(e){}}\n"
                + "var CFG=" + jsonForJs(cfg) + ";\n"
                + "var BOOTSTRAP_SRC=" + JSONObject.quote(BOOTSTRAP_JS) + ";\n"
                + KERNEL_RUNTIME_JS
                + "\n})();";
    }

    // ------------------------------------------------------------ 原生工具桥处理

    private boolean isRegisteredToolCaller(String pluginId, String instanceId) {
        if (TextUtils.isEmpty(pluginId) || TextUtils.isEmpty(instanceId)) return false;
        if (!pluginId.equals(activeInstancePluginId)) return false;
        synchronized (registeredInstances) {
            return registeredInstances.contains(instanceId) && instanceId.equals(activeInstanceId);
        }
    }

    private void handleNativeToolCall(String pluginId, String instanceId, String callId, String tool,
                                      String argsJson, int callEpoch) {
        if (TextUtils.isEmpty(callId)) return;
        if (!isRegisteredToolCaller(pluginId, instanceId)) {
            Log.w(TAG, "拒绝未登记的工具调用：plugin=" + pluginId + " instance=" + instanceId);
            return;
        }
        if (argsJson != null && argsJson.length() > 4 * 1024 * 1024) {
            deliverToolError(callId, "payload-too-large", "参数过大");
            return;
        }
        JSONObject args;
        try {
            args = new JSONObject(argsJson == null || argsJson.trim().isEmpty() ? "{}" : argsJson);
        } catch (Exception e) {
            deliverToolError(callId, "invalid-args", "参数不是合法 JSON");
            return;
        }
        String t = tool == null ? "" : tool.trim();
        try {
            if ("request".equals(t)) {
                handleToolRequest(pluginId, callId, args);
            } else if ("storage".equals(t)) {
                handleToolStorage(pluginId, callId, args);
            } else if ("log".equals(t)) {
                handleToolLog(pluginId, callId, args);
            } else if ("navigate".equals(t)) {
                handleToolNavigate(pluginId, instanceId, callId, callEpoch, args);
            } else if ("episodes".equals(t)) {
                handleToolEpisodes(pluginId, instanceId, callId, callEpoch, args);
            } else if ("qualities".equals(t)) {
                handleToolQualities(pluginId, instanceId, callId, callEpoch, args);
            } else {
                deliverToolError(callId, "unknown-tool", "未知工具：" + t);
            }
        } catch (Exception e) {
            Log.w(TAG, "工具调用处理失败：" + t, e);
            deliverToolError(callId, "tool-error", e.getMessage() == null ? "处理失败" : e.getMessage());
        }
    }

    private void deliverToolOk(final String callId, final Object result) {
        JSONObject env = new JSONObject();
        try {
            env.put("ok", true);
            env.put("result", result == null ? JSONObject.NULL : result);
        } catch (JSONException ignored) { }
        deliverToolResult(callId, true, env);
    }

    private void deliverToolError(final String callId, final String code, final String message) {
        JSONObject env = new JSONObject();
        try {
            env.put("ok", false);
            env.put("error", code == null ? "tool-error" : code);
            env.put("message", message == null ? "" : message);
        } catch (JSONException ignored) { }
        deliverToolResult(callId, false, env);
    }

    private void deliverToolResult(final String callId, final boolean ok, final JSONObject env) {
        if (TextUtils.isEmpty(callId)) return;
        final String json = env == null ? "{}" : env.toString();
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (webView == null) return;
                String js = "window.__tvKernel&&window.__tvKernel.toolResult("
                        + JSONObject.quote(callId) + "," + (ok ? "true" : "false") + ","
                        + JSONObject.quote(json) + ");";
                try {
                    webView.evaluateJavascript(js, null);
                } catch (Exception ignored) { }
            }
        });
    }

    private String safeGetCookie(String url) {
        try {
            String c = CookieManager.getInstance().getCookie(url);
            return c == null ? "" : c;
        } catch (Exception e) {
            return "";
        }
    }

    private void handleToolRequest(String pluginId, String callId, JSONObject args) {
        String url = args.optString("url", "");
        String method = args.optString("method", "GET");
        JSONObject headers = args.optJSONObject("headers");
        String body = args.optString("body", "");
        int timeout = args.optInt("timeout", 15000);
        if (!requestQuota.enter(pluginId)) {
            deliverToolError(callId, "rate-limited", "请求过于频繁");
            return;
        }
        JSONObject res;
        try {
            String headersJson = headers == null ? "{}" : headers.toString();
            String cookie = isDeclaredDomain(pluginId, url) ? safeGetCookie(url) : "";
            res = doNativeRequest(url, method, headersJson, body, timeout, cookie);
        } catch (Exception e) {
            res = new JSONObject();
            try {
                res.put("ok", false);
                res.put("error", e.getMessage() == null ? "请求失败" : e.getMessage());
            } catch (JSONException ignored) { }
        } finally {
            requestQuota.exit();
        }
        deliverToolOk(callId, res);
    }

    /** 在后台线程执行 GET/POST 等请求（GET/HEAD 走 HttpFetcher；其余复用 SSRF 校验后手动发请求）。 */
    private JSONObject doNativeRequest(String url, String method, String headersJson, String body,
                                       int timeoutMs, String cookie) {
        JSONObject out = new JSONObject();
        try {
            if (url == null || !(url.startsWith("http://") || url.startsWith("https://"))) {
                out.put("ok", false);
                out.put("error", "仅支持 http/https");
                return out;
            }
            String m = method == null || method.trim().isEmpty() ? "GET" : method.trim().toUpperCase(Locale.ROOT);
            if (!ALLOWED_METHODS.contains(m)) {
                out.put("ok", false);
                out.put("error", "不支持的请求方法：" + m);
                return out;
            }
            java.util.Map<String, String> headers = new java.util.HashMap<>();
            if (headersJson != null && !headersJson.isEmpty()) {
                try {
                    JSONObject ho = new JSONObject(headersJson);
                    java.util.Iterator<String> it = ho.keys();
                    int count = 0;
                    while (it.hasNext() && count < 64) {
                        String k = it.next();
                        if (k == null || k.isEmpty() || k.length() > 128) continue;
                        if (k.indexOf('\r') >= 0 || k.indexOf('\n') >= 0) continue;
                        if (BLOCKED_HEADERS.contains(k.toLowerCase(Locale.ROOT))) continue;
                        String v = ho.optString(k, "");
                        if (v == null || v.length() > 8192) continue;
                        if (v.indexOf('\r') >= 0 || v.indexOf('\n') >= 0) continue;
                        headers.put(k, v);
                        count++;
                    }
                } catch (Exception ignored) { }
            }
            if (cookie != null && !cookie.isEmpty()) {
                headers.put("Cookie", cookie);
            } else {
                headers.remove("Cookie");
            }
            int timeout = timeoutMs <= 0 ? 15000 : Math.min(timeoutMs, 60000);
            if ("GET".equals(m) || "HEAD".equals(m)) {
                // 复用 HttpFetcher 的 SSRF / 重定向 / gzip 逻辑；跨主机重定向由 HttpFetcher 剥离 Cookie/Authorization
                HttpFetcher.Fetched f = HttpFetcher.fetchBytes(url, headers, timeout, timeout, HttpFetcher.MAX_RESPONSE_BYTES, m);
                boolean ok2xx = f.status >= 200 && f.status < 300;
                out.put("ok", ok2xx);
                out.put("status", f.status);
                out.put("body", "HEAD".equals(m) ? "" : new String(f.data, f.charset != null ? f.charset : "UTF-8"));
                out.put("charset", f.charset != null ? f.charset : "UTF-8");
                if (!ok2xx) out.put("error", "HTTP " + f.status);
                return out;
            }
            // 非 GET：normalizeIdnPublic 内做公网 SSRF 校验；不跟随重定向
            java.net.URL u = new java.net.URL(HttpFetcher.normalizeIdnPublic(url));
            java.net.HttpURLConnection conn = (java.net.HttpURLConnection) u.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(timeout);
            conn.setReadTimeout(timeout);
            conn.setRequestMethod(m);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 Chrome/131.0 Safari/537.36");
            for (java.util.Map.Entry<String, String> e : headers.entrySet()) {
                conn.setRequestProperty(e.getKey(), e.getValue());
            }
            if (body != null && !body.isEmpty()) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", headers.containsKey("Content-Type")
                        ? headers.get("Content-Type") : "application/json; charset=utf-8");
                try (java.io.OutputStream os = conn.getOutputStream()) {
                    os.write(body.getBytes("UTF-8"));
                }
            }
            int code = conn.getResponseCode();
            java.io.InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            if (in != null) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    bos.write(buf, 0, n);
                    if (bos.size() > 8 * 1024 * 1024) break;
                }
                in.close();
            }
            conn.disconnect();
            out.put("ok", code >= 200 && code < 400);
            out.put("status", code);
            out.put("body", new String(bos.toByteArray(), "UTF-8"));
            return out;
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", e.getMessage() == null ? e.toString() : e.getMessage());
            } catch (Exception ignored) { }
            return out;
        }
    }

    // ------------------------------------------------------------ storage / log / navigate / episodes / qualities

    private boolean isValidStorageKey(String key) {
        return key != null && !key.isEmpty() && key.length() <= 128
                && key.indexOf('\r') < 0 && key.indexOf('\n') < 0;
    }

    private File pluginStorageFile(String pluginId) {
        return new File(pluginStore.getUserdataDir(pluginId), "storage.json");
    }

    private JSONObject loadStorage(String pluginId) {
        File f = pluginStorageFile(pluginId);
        if (!f.exists()) return new JSONObject();
        try {
            return new JSONObject(readFileToString(f));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private long totalStorageBytes(File exclude) {
        File root = new File(new File(getFilesDir(), "browser"), "userdata");
        File[] children = root.listFiles();
        long total = 0;
        if (children != null) {
            for (File d : children) {
                File f = new File(d, "storage.json");
                if (f.exists() && !f.equals(exclude)) total += f.length();
            }
        }
        return total;
    }

    private void handleToolStorage(String pluginId, String callId, JSONObject args) {
        if (!isValidPluginId(pluginId) || pluginStore == null) {
            deliverToolError(callId, "invalid-plugin", "插件不可用");
            return;
        }
        String op = args.optString("op", "");
        String key = args.optString("key", "");
        if (!isValidStorageKey(key)) {
            deliverToolError(callId, "invalid-key", "存储键不合法");
            return;
        }
        synchronized (storageLock) {
            try {
                if ("get".equals(op)) {
                    JSONObject o = loadStorage(pluginId);
                    Object val = (o.has(key) && !o.isNull(key)) ? o.opt(key) : null;
                    deliverToolOk(callId, val == null ? JSONObject.NULL : val);
                    return;
                }
                if ("set".equals(op)) {
                    JSONObject o = loadStorage(pluginId);
                    Object value = args.isNull("value") ? null : args.opt("value");
                    o.put(key, value == null ? JSONObject.NULL : value);
                    byte[] data = o.toString().getBytes("UTF-8");
                    if (data.length > MAX_STORAGE_PER_PLUGIN) {
                        deliverToolError(callId, "storage-limit", "单插件存储超过 1MB 上限");
                        return;
                    }
                    File f = pluginStorageFile(pluginId);
                    long total = totalStorageBytes(f) + data.length;
                    if (total > MAX_STORAGE_TOTAL) {
                        deliverToolError(callId, "storage-total-limit", "插件存储总量超过 16MB 上限");
                        return;
                    }
                    atomicWriteFile(f, data);
                    deliverToolOk(callId, true);
                    return;
                }
                deliverToolError(callId, "unknown-op", "未知 storage 操作");
            } catch (Exception e) {
                deliverToolError(callId, "storage-error", e.getMessage() == null ? "存储失败" : e.getMessage());
            }
        }
    }

    private void handleToolLog(String pluginId, String callId, JSONObject args) {
        String msg = args.optString("message", "");
        if (msg.length() > 2000) msg = msg.substring(0, 2000);
        appendPluginLog("[" + pluginId + "] " + msg);
        deliverToolOk(callId, true);
    }

    private void appendPluginLog(String line) {
        synchronized (pluginLogs) {
            if (pluginLogs.size() >= MAX_LOG_RING) pluginLogs.pollFirst();
            pluginLogs.addLast(line);
        }
        Log.d(TAG, line);
    }

    private void handleToolNavigate(final String pluginId, final String instanceId, final String callId,
                                    final int callEpoch, JSONObject args) {
        final String url = args.optString("url", "");
        if (url == null || !(url.startsWith("http://") || url.startsWith("https://"))) {
            deliverToolError(callId, "invalid-url", "仅支持 http/https");
            return;
        }
        if (!isDeclaredDomain(pluginId, url)) {
            deliverToolError(callId, "out-of-scope", "目标域名不在插件声明域内");
            return;
        }
        deliverToolOk(callId, true);
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (callEpoch != navEpoch || !instanceId.equals(activeInstanceId)) return;
                if (isFullscreenCustom) exitCustomFullscreen();
                openUrl(url, true, pluginId);
            }
        });
    }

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

    private void handleToolEpisodes(final String pluginId, final String instanceId, final String callId,
                                    final int callEpoch, JSONObject args) {
        final boolean pull = args.optBoolean("pull", false);
        final List<JSONObject> parsed = new ArrayList<>();
        String err = validateEpisodeList(args.opt("list"), parsed);
        if (err != null) {
            deliverToolError(callId, err, "选集列表不合法或超出上限");
            return;
        }
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (callEpoch != navEpoch || !instanceId.equals(activeInstanceId)) {
                    deliverToolError(callId, "navigation-interrupted", "页面已导航");
                    return;
                }
                String pageHost = webView == null ? "" : hostOfUrl(webView.getUrl());
                if (!hostDeclared(pluginId, pageHost)) {
                    deliverToolError(callId, "out-of-scope", "当前页面不在插件声明域内");
                    return;
                }
                // push/pull 先到者生效：pull 结果到达时已有 push 数据则忽略
                if (!(pull && !episodes.isEmpty())) {
                    episodes.clear();
                    episodes.addAll(parsed);
                    episodesEpoch = navEpoch;
                    if (drawerOpen) rebuildDrawerPreserveSelection();
                }
                deliverToolOk(callId, true);
            }
        });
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

    private void handleToolQualities(final String pluginId, final String instanceId, final String callId,
                                     final int callEpoch, JSONObject args) {
        final boolean pull = args.optBoolean("pull", false);
        final List<String> names = new ArrayList<>();
        final int[] cur = new int[]{-1};
        String err = validateQualityList(args.opt("list"), names, cur);
        if (err != null) {
            deliverToolError(callId, err, "清晰度列表不合法或超出上限");
            return;
        }
        Object rawIdx = args.opt("currentIndex");
        if (rawIdx instanceof Number) {
            int idx = ((Number) rawIdx).intValue();
            cur[0] = (idx >= 0 && idx < names.size()) ? idx : -1;
        }
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (callEpoch != navEpoch || !instanceId.equals(activeInstanceId)) {
                    deliverToolError(callId, "navigation-interrupted", "页面已导航");
                    return;
                }
                String pageHost = webView == null ? "" : hostOfUrl(webView.getUrl());
                if (!hostDeclared(pluginId, pageHost)) {
                    deliverToolError(callId, "out-of-scope", "当前页面不在插件声明域内");
                    return;
                }
                if (!(pull && !qualities.isEmpty())) {
                    qualities.clear();
                    qualities.addAll(names);
                    currentQualityIndex = cur[0];
                    qualitiesEpoch = navEpoch;
                    if (drawerOpen) rebuildDrawerPreserveSelection();
                }
                deliverToolOk(callId, true);
            }
        });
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
                        moveDrawerSelection(-1);
                        return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN:
                        moveDrawerSelection(1);
                        return true;
                    case KeyEvent.KEYCODE_DPAD_LEFT:
                        switchDrawerTab(-1);
                        return true;
                    case KeyEvent.KEYCODE_DPAD_RIGHT:
                        switchDrawerTab(1);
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
            } else if (isPlaybackKey(keyCode)) {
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
                if (isFullscreenCustom) {
                    exitCustomFullscreen();
                    return true;
                }
                // 浏览器全屏 / 网页全屏 / CSS 伪全屏状态：先让页面退出全屏（不翻历史）
                if (backPending) return true;
                if (webView != null) {
                    backPending = true;
                    try {
                        webView.evaluateJavascript(
                                "(function(){try{if(document.fullscreenElement||document.webkitFullscreenElement){if(document.exitFullscreen)document.exitFullscreen();else if(document.webkitExitFullscreen)document.webkitExitFullscreen();return true;}"
                                        + "if(window.__tvFullscreen&&window.__tvFullscreen.exit){return !!window.__tvFullscreen.exit();}return false;})()",
                                value -> {
                                    backPending = false;
                                    boolean consumed = value != null && "true".equals(value.trim());
                                    if (!consumed) {
                                        navigateBack();
                                    }
                                });
                    } catch (Exception e) {
                        backPending = false;
                        navigateBack();
                    }
                } else {
                    navigateBack();
                }
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    /**
     * 用真实触摸事件点击页面上的全屏按钮（坐标由 JS 提供或按页面布局扫描）：
     * 先尝试找顶部/底部控制栏区域中心点击，避免依赖元素精确坐标。
     * 该路径在拿不到全屏按钮坐标时跳过（改为不发送，避免误触页面其它按钮）。
     */
    private void dispatchNativeTapOnFullscreenButton() {
        if (webView == null) return;
        try {
            webView.evaluateJavascript(
                    "(function(){try{var sel='" + FS_BTN_SELECTOR + "';var els=document.querySelectorAll(sel);"
                            + "for(var i=0;i<els.length;i++){var el=els[i];var r=el.getBoundingClientRect();if(r.width<=0||r.height<=0)continue;"
                            + "var s=getComputedStyle(el);if(s.display==='none'||s.visibility==='hidden')continue;"
                            + "var hint=((el.getAttribute('aria-label')||'')+(el.getAttribute('title')||'')+(el.className||'')+' '+((el.innerText||'').trim()));"
                            + "if(/网页全屏|pagefullscreen|web\\s*full/i.test(hint))continue;"
                            + "return JSON.stringify({x:Math.round(r.left+r.width/2),y:Math.round(r.top+r.height/2)});}return '';}catch(e){return '';}})()",
                    value -> {
                        if (value == null || value.isEmpty() || "null".equals(value)) return;
                        try {
                            String raw = value.trim();
                            if (raw.startsWith("\"")) {
                                raw = raw.substring(1, raw.length() - 1).replace("\\\"", "\"");
                            }
                            org.json.JSONObject o = new org.json.JSONObject(raw);
                            float x = (float) o.optDouble("x", -1);
                            float y = (float) o.optDouble("y", -1);
                            if (x <= 0 || y <= 0) return;
                            tapWebViewAt(x, y);
                        } catch (Exception ignored) { }
                    });
        } catch (Exception ignored) { }
    }

    /** 在 WebView 指定 CSS 坐标处派发真实 DOWN/UP 触摸事件（isTrusted=true，授予 user activation）。 */
    private void tapWebViewAt(float cssX, float cssY) {
        if (webView == null) return;
        try {
            float scale = getResources().getDisplayMetrics().density;
            if (scale <= 0.01f) scale = 1f;
            long t = android.os.SystemClock.uptimeMillis();
            android.view.MotionEvent down = android.view.MotionEvent.obtain(t, t, android.view.MotionEvent.ACTION_DOWN, cssX * scale, cssY * scale, 0);
            final android.view.MotionEvent up = android.view.MotionEvent.obtain(t, t + 60, android.view.MotionEvent.ACTION_UP, cssX * scale, cssY * scale, 0);
            webView.dispatchTouchEvent(down);
            webView.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (webView != null) webView.dispatchTouchEvent(up);
                    } catch (Exception ignored) { }
                    try { up.recycle(); } catch (Exception ignored) { }
                }
            }, 60);
            down.recycle();
        } catch (Exception ignored) { }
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
                            callDefaultCapability(cap, argsJson);
                        }
                    }
                });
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
                if ("ended".equals(name) && autoNext) {
                    invokeCapability("next", "[]");
                }
            } else if ("routeChange".equals(ev)) {
                String url = e.optString("url", "");
                if (!url.isEmpty()) {
                    previousPageUrl = e.optString("prevUrl", currentPageUrl);
                    currentPageUrl = url;
                }
            }
        } catch (Exception ignored) { }
    }

    private JSONObject handlePageEpisodes(JSONObject args) throws Exception {
        final List<JSONObject> parsed = new ArrayList<>();
        String err = validateEpisodeList(args.opt("list"), parsed);
        if (err != null) return pageError(err, "选集列表不合法");
        if (!isDeclaredDomain(currentPluginId, currentPageUrl)) return pageError("out-of-scope", "当前页面不在声明域内");
        runOnUiAndWait(new Runnable() {
            @Override public void run() {
                episodes.clear();
                episodes.addAll(parsed);
                episodesEpoch = pageEpoch;
                if (drawerOpen) rebuildDrawerPreserveSelection();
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
        if (err != null) return pageError(err, "清晰度列表不合法");
        Object rawIdx = args.opt("currentIndex");
        if (rawIdx instanceof Number) {
            int idx = ((Number) rawIdx).intValue();
            cur[0] = (idx >= 0 && idx < names.size()) ? idx : -1;
        }
        if (!isDeclaredDomain(currentPluginId, currentPageUrl)) return pageError("out-of-scope", "当前页面不在声明域内");
        runOnUiAndWait(new Runnable() {
            @Override public void run() {
                qualities.clear();
                qualities.addAll(names);
                currentQualityIndex = cur[0];
                qualitiesEpoch = pageEpoch;
                if (drawerOpen) rebuildDrawerPreserveSelection();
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
        }
    }

    @Override
    protected void onDestroy() {
        try { pageReady = false; if (qjsHost != null) qjsHost.clearPageBridge(pageBridge); } catch (Exception ignored) { }
        try {
            CookieManager.getInstance().flush();
        } catch (Exception ignored) { }
        try {
            if (webView != null) {
                if (webView.getParent() instanceof ViewGroup) {
                    ((ViewGroup) webView.getParent()).removeView(webView);
                }
                webView.destroy();
                webView = null;
            }
        } catch (Exception ignored) { }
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
