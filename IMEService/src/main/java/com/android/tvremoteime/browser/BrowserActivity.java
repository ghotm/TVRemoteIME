package com.android.tvremoteime.browser;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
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
import android.webkit.WebResourceResponse;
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
    private final PageHeaderStore pageHeaderStore = new PageHeaderStore();
    private volatile ChannelItem currentChannel;
    private volatile boolean pageReady = false;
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
    /** 切台/返回后的导航看门狗：若 WebView 无响应导致新地址迟迟不开始加载，则重建 WebView。 */
    private int navWatchSeq = 0;
    private Runnable navWatchTimeout;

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
        @Override public String pageHeader(String url, String name) { return pageHeaderStore.get(url, name); }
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

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        activeActivity = new WeakReference<>(this);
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
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                if (url != null) pageHeaderStore.resetForPage(url);
                pageReady = false;
                cancelNavWatchdog();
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
                cancelNavWatchdog();
                injectPageScripts(url);
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                Log.w(TAG, "WebView 渲染进程崩溃，重建页面");
                cancelNavWatchdog();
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
        cancelNavWatchdog();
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
            if (r.type == DrawerRow.TYPE_CAT_TAB || r.type == DrawerRow.TYPE_GROUP_TAB) {
                // 页签行只用浅色表示当前聚焦行，选中页签本身仍用蓝色高亮，避免蓝底叠蓝底看不见
                v.setBackgroundColor(selected ? 0x33FFFFFF : Color.TRANSPARENT);
            } else {
                v.setBackgroundColor(selected ? REQ_DRAWER_HIGHLIGHT : Color.TRANSPARENT);
            }
            if (v instanceof TextView && r.type == DrawerRow.TYPE_QUALITY) {
                ((TextView) v).setTextColor(r.index == currentQualityIndex ? REQ_DRAWER_ACCENT : Color.WHITE);
            }
        }
        if (drawerSelected >= 0 && drawerSelected < drawerViews.size()) {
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
        if (url != null) pageHeaderStore.resetForPage(url);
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
            armNavWatchdog();
            webView.loadUrl(url);
        }
    }

    /** 发起导航后 3 秒仍未进入 onPageStarted，说明 WebView 无响应，重建后重新加载当前地址。 */
    private void armNavWatchdog() {
        if (root == null) return;
        cancelNavWatchdog();
        final int seq = ++navWatchSeq;
        navWatchTimeout = new Runnable() {
            @Override public void run() {
                if (seq != navWatchSeq) return;
                navWatchSeq++;
                navWatchTimeout = null;
                Log.w(TAG, "WebView 导航无响应，重建 WebView 并重新加载：" + currentUrl);
                rebuildWebView();
            }
        };
        root.postDelayed(navWatchTimeout, 3000);
    }

    private void cancelNavWatchdog() {
        navWatchSeq++;
        if (navWatchTimeout != null && root != null) root.removeCallbacks(navWatchTimeout);
        navWatchTimeout = null;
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
                armNavWatchdog();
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
                + "var attempts=0,MAX_ATTEMPTS=12,EXITED=false,FS_CLICKED=false,CSS_FS=false,lastTry=0,FS_EXIT_INIT=false,NATIVE_TAPPED=false;\n"
                + "function visible(el){try{var r=el.getBoundingClientRect();var s=getComputedStyle(el);return r.width>0&&r.height>0&&s.display!=='none'&&s.visibility!=='hidden';}catch(e){return false;}}\n"
                + "function findVideo(){var vs=document.querySelectorAll('video');var best=null,area=0;for(var i=0;i<vs.length;i++){try{var r=vs[i].getBoundingClientRect();var a=r.width*r.height;if(a>area){area=a;best=vs[i];}}catch(e){}}return best;}\n"
                + "function nativeFs(){try{var n=!!(document.fullscreenElement||document.webkitFullscreenElement||document.mozFullScreenElement||document.msFullscreenElement);if(n)FS_EXIT_INIT=true;return n;}catch(e){return false;}}\n"                + "function pageFullscreen(){try{var els=document.querySelectorAll('[aria-label*=退出全屏],[title*=退出全屏],[aria-label*=退出网页全屏],[title*=退出网页全屏]');for(var i=0;i<els.length;i++){if(visible(els[i]))return true;}var bs=['.bpx-player-ctrl-full','.bpx-player-ctrl-web'];for(var j=0;j<bs.length;j++){var b=document.querySelector(bs[j]);if(b){var h=((b.getAttribute('aria-label')||'')+(b.getAttribute('title')||''));if(/退出|exit/i.test(h))return true;}}}catch(e){}return false;}\n"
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
                + "  if(EXITED||nativeFs()||pageFullscreen())return;\n"
                + "  var now=Date.now();if(now-lastTry<1500&&attempts>0)return;lastTry=now;\n"
                + "  var v=findVideo();if(!v)return;\n"
                + "  if(!(v.readyState>=2)&&!(v.currentTime>0))return;\n"
                + "  attempts++;\n"
                + "  try{\n"
                + "    if(!CSS_FS&&attempts>=2){cssFakeFullscreen();}\n"
                + "    if(!FS_CLICKED&&!NATIVE_TAPPED){var btn=findFullscreenBtn();if(btn){FS_CLICKED=true;btn.click();return;}}\n"
                + "    if(!FS_CLICKED&&!NATIVE_TAPPED&&window.__tvNativeTouch){NATIVE_TAPPED=true;window.__tvNativeTouch.fullscreen();return;}\n"
                + "    if(nativeFs()||pageFullscreen())return;\n"
                + "    if(!CSS_FS&&attempts>=4){cssFakeFullscreen();}\n"
                + "    if(!nativeFs()&&attempts>=8&&!CSS_FS){requestFs(v);requestFs(document.documentElement);}\n"
                + "    if(attempts>=MAX_ATTEMPTS&&!CSS_FS){cssFakeFullscreen();}\n"
                + "    if(!nativeFs()&&!CSS_FS)setTimeout(function(){try{tick();}catch(e){}},2000);\n"
                + "  }catch(e){}\n"
                + "}\n"
                + "function tick(){try{tryFullscreen();}catch(e){}}\n"
                + "document.addEventListener('fullscreenchange',function(){var n=nativeFs();if(n){FS_EXIT_INIT=true;return;}if(FS_EXIT_INIT&&!CSS_FS){EXITED=true;FS_EXIT_INIT=false;}});\n"
                + "window.__tvFsExit=function(){EXITED=true;};\n"
                + "window.__tvFullscreen={request:function(){EXITED=false;lastTry=0;attempts=0;FS_CLICKED=false;NATIVE_TAPPED=false;tick();},try:tick,exit:function(){var had=false;try{if(document.fullscreenElement||document.webkitFullscreenElement){had=true;if(document.exitFullscreen)document.exitFullscreen();else if(document.webkitExitFullscreen)document.webkitExitFullscreen();}}catch(e){}if(pageFullscreen()){try{var eb=document.querySelector('[aria-label*=退出全屏],[title*=退出全屏],[aria-label*=退出网页全屏],[title*=退出网页全屏],.bpx-player-ctrl-full,.bpx-player-ctrl-web');if(eb&&visible(eb)){eb.click();had=true;}}catch(e2){}}if(CSS_FS){had=cssExit()||had;}if(had)EXITED=true;return had;},isFull:function(){return nativeFs()||CSS_FS||pageFullscreen();}};\n"
                + "setInterval(tick,1500);\n"
                + "})();";
    }

    /** 全屏按钮候选选择器（含常见拼音类名 quanping，如优酷 kui-toplayer-quanping）。 */
    private static final String FS_BTN_SELECTOR =
            "[class*=fullscreen],[id*=fullscreen],[class*=fullScreen],[id*=fullScreen],[class*=quanping],[id*=quanping],"
            + "[aria-label*=全屏],[title*=全屏],"
            + ".bpx-player-ctrl-full,.bilibili-player-video-btn-fullscreen";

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
                    pageHeaderStore.resetForPage(url);
                }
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
