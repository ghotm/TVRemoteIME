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
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 网页视频（电视端 WebView 浏览器）：
 * - Web 端点频道 → 打开网页并自动全屏播放（内置通用自动播放 JS；频道配置了 js 时注入自定义 js）
 * - MENU 键侧边滑出频道列表，方向键选择、OK 切台、BACK 收起
 * - 抽屉关闭时 BACK：历史栈回退 → 栈空退出（电视端无首页，重开只能走 Web 端）
 * - 登录：CookieManager 持久化；从 loginUrl 进入登录页期间临时开启第三方 Cookie
 * - 连播：视频播完自动尝试下一集（autoNext 开关，自下次 /browser/open 起生效）
 */
public class BrowserActivity extends Activity {

    private static final String TAG = "BrowserActivity";

    private static final int REQ_DRAWER_BG = 0xE6101A24;
    private static final int REQ_DRAWER_HIGHLIGHT = 0xFF1E88E5;

    private FrameLayout root;
    private FrameLayout webContainer;
    private FrameLayout customViewContainer;
    private WebView webView;
    private LinearLayout drawer;
    private ScrollView drawerScroll;
    private final List<ChannelItem> drawerItems = new ArrayList<>();
    private final List<View> drawerViews = new ArrayList<>();

    private String currentUrl = "";
    private String currentName = "";
    private boolean autoNext = true;

    private boolean drawerOpen = false;
    private int drawerSelected = -1;

    /** 历史栈（回退用）。 */
    private final List<String> historyStack = new ArrayList<>();

    /** 登录页上下文：从 loginUrl 进入后保持第三方 Cookie 开启，直到返回。 */
    private boolean loginMode = false;

    private WebChromeClient.CustomViewCallback customViewCallback;
    private boolean isFullscreenCustom = false;

    /** 由 JS 调用的原生触摸桥：对页面全屏按钮执行真实触摸（授予 user activation）。 */
    private final class NativeTouchBridge {
        @android.webkit.JavascriptInterface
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
     * 由插件脚本调用的原生跨域请求桥：__tvNativeRequest.request(reqId, url, method, headersJson, body, timeoutMs)
     * 请求完成后回调 window.__tvNativeResolve(reqId, resultJson)。
     * 复用 HttpFetcher（超时、gzip、重定向、SSRF 公网校验）；Cookie 由 CookieManager 按 url 带来。
     */
    private final class NativeRequestBridge {
        @android.webkit.JavascriptInterface
        public void request(final String reqId, final String url, final String method, final String headersJson,
                            final String body, final int timeoutMs) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    final JSONObject res = doNativeRequest(url, method, headersJson, body, timeoutMs);
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (webView != null) {
                                String js = "window.__tvNativeResolve&&window.__tvNativeResolve(" + JSONObject.quote(reqId) + "," + JSONObject.quote(res.toString()) + ");";
                                try { webView.evaluateJavascript(js, null); } catch (Exception ignored) { }
                            }
                        }
                    });
                }
            }, "tv-native-request").start();
        }
    }

    /** 在后台线程执行 GET/POST 等请求（HttpFetcher 仅 GET：POST 用 HttpURLConnection 自行实现）。 */
    private JSONObject doNativeRequest(String url, String method, String headersJson, String body, int timeoutMs) {
        JSONObject out = new JSONObject();
        try {
            if (url == null || !(url.startsWith("http://") || url.startsWith("https://"))) {
                out.put("ok", false); out.put("error", "仅支持 http/https"); return out;
            }
            String m = method == null || method.isEmpty() ? "GET" : method.toUpperCase();
            java.util.Map<String, String> headers = new java.util.HashMap<>();
            if (headersJson != null && !headersJson.isEmpty()) {
                try {
                    JSONObject ho = new JSONObject(headersJson);
                    java.util.Iterator<String> it = ho.keys();
                    while (it.hasNext()) { String k = it.next(); headers.put(k, ho.optString(k, "")); }
                } catch (Exception ignored) { }
            }
            int timeout = timeoutMs <= 0 ? 15000 : Math.min(timeoutMs, 60000);
            if ("GET".equals(m) || "HEAD".equals(m)) {
                // 复用 HttpFetcher 的 SSRF/重定向/gzip 逻辑
                com.android.tvremoteime.http.HttpFetcher.Fetched f = com.android.tvremoteime.http.HttpFetcher.fetchBytes(url, headers, timeout, timeout);
                out.put("ok", true);
                out.put("status", 200);
                out.put("body", new String(f.data, f.charset != null ? f.charset : "UTF-8"));
                out.put("charset", f.charset != null ? f.charset : "UTF-8");
                return out;
            }
            // 非 GET：手动 new URL 做 SSRF 校验 + POST
            java.net.URL u = new java.net.URL(com.android.tvremoteime.http.HttpFetcher.normalizeIdnPublic(url));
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
                conn.setRequestProperty("Content-Type", headers.containsKey("Content-Type") ? headers.get("Content-Type") : "application/json; charset=utf-8");
                try (java.io.OutputStream os = conn.getOutputStream()) {
                    os.write(body.getBytes("UTF-8"));
                }
            }
            int code = conn.getResponseCode();
            java.io.InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            if (in != null) {
                byte[] buf = new byte[8192]; int n;
                while ((n = in.read(buf)) > 0) { bos.write(buf, 0, n); if (bos.size() > 8 * 1024 * 1024) break; }
                in.close();
            }
            conn.disconnect();
            out.put("ok", code >= 200 && code < 400);
            out.put("status", code);
            out.put("body", new String(bos.toByteArray(), "UTF-8"));
            return out;
        } catch (Exception e) {
            try { out.put("ok", false); out.put("error", e.getMessage() == null ? e.toString() : e.getMessage()); } catch (Exception ignored) { }
            return out;
        }
    }

    private static final class ChannelItem {
        String name;
        String url;
        String loginUrl;
        String selector;
        String customJs = "";
        String tag;
        String groupName;
        String category = "";
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN, WindowManager.LayoutParams.FLAG_FULLSCREEN);

        buildLayout();
        loadChannels();
        buildDrawer();

        CookieManager.getInstance().setAcceptCookie(true);
        applyThirdPartyCookies(false);

        Intent intent = getIntent();
        String url = intent != null ? intent.getStringExtra("url") : null;
        String name = intent != null ? intent.getStringExtra("name") : null;
        autoNext = intent == null || intent.getBooleanExtra("autoNext", true);
        currentName = name == null ? "" : name;
        if (url != null && !url.trim().isEmpty()) {
            openUrl(url.trim(), true);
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
        webView.addJavascriptInterface(new NativeRequestBridge(), "__tvNativeRequest");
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

    // ------------------------------------------------------------ 频道抽屉

    private void loadChannels() {
        drawerItems.clear();
        try {
            File f = new File(getFilesDir(), "browser_menu.json");
            if (!f.exists()) {
                return;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (FileInputStream in = new FileInputStream(f)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
            }
            JSONObject rootObj = new JSONObject(new String(out.toByteArray(), "UTF-8"));
            JSONArray data = rootObj.optJSONArray("data");
            if (data == null) {
                return;
            }
            for (int i = 0; i < data.length(); i++) {
                JSONObject g = data.optJSONObject(i);
                if (g == null) continue;
                String gname = g.optString("name", "");
                String tag = g.optString("tag", "");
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
                    it.customJs = v.optString("js", "");
                    it.tag = tag;
                    it.groupName = gname;
                    it.category = g.optString("category", "");
                    if (!it.url.isEmpty()) {
                        drawerItems.add(it);
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "读取频道列表失败", e);
        }
    }

    private void buildDrawer() {
        drawer.removeAllViews();
        drawerViews.clear();
        String lastGroup = null;
        String lastCategory = null;
        for (int i = 0; i < drawerItems.size(); i++) {
            ChannelItem it = drawerItems.get(i);
            String cat = it.category == null ? "" : it.category;
            if (!cat.equals(lastCategory)) {
                lastCategory = cat;
                if (!cat.isEmpty()) {
                    TextView catHeader = new TextView(this);
                    catHeader.setText(categoryNameOf(cat));
                    catHeader.setTextColor(0xFF4FC3F7);
                    catHeader.setTextSize(17);
                    catHeader.setTypeface(null, android.graphics.Typeface.BOLD);
                    catHeader.setPadding(dp(16), dp(16), dp(16), dp(4));
                    drawer.addView(catHeader);
                }
            }
            if (!it.groupName.equals(lastGroup)) {
                lastGroup = it.groupName;
                TextView header = new TextView(this);
                header.setText(it.groupName);
                header.setTextColor(0xFF8FB8D8);
                header.setTextSize(16);
                header.setPadding(dp(16), dp(12), dp(16), dp(6));
                drawer.addView(header);
            }
            TextView row = new TextView(this);
            row.setText(it.name);
            row.setTextColor(Color.WHITE);
            row.setTextSize(18);
            row.setPadding(dp(20), dp(12), dp(16), dp(12));
            row.setSingleLine(true);
            row.setEllipsize(TextUtils.TruncateAt.END);
            row.setBackgroundColor(Color.TRANSPARENT);
            row.setTag(i);
            row.setOnClickListener(v -> {
                int idx = (Integer) v.getTag();
                switchToChannel(idx);
            });
            drawer.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            drawerViews.add(row);
        }
        updateDrawerHighlight();
    }

    private void updateDrawerHighlight() {
        for (int i = 0; i < drawerViews.size(); i++) {
            View v = drawerViews.get(i);
            v.setBackgroundColor(i == drawerSelected ? REQ_DRAWER_HIGHLIGHT : Color.TRANSPARENT);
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

    private void toggleDrawer() {
        if (drawerOpen) {
            closeDrawer();
        } else {
            openDrawer();
        }
    }

    private void openDrawer() {
        if (drawerItems.isEmpty()) {
            loadChannels();
            buildDrawer();
        }
        // 当前播放的频道高亮（兼容重定向后的 URL）
        drawerSelected = -1;
        for (int i = 0; i < drawerItems.size(); i++) {
            if (matchesChannel(currentUrl, drawerItems.get(i).url)) {
                drawerSelected = i;
                break;
            }
        }
        if (drawerSelected < 0 && !drawerItems.isEmpty()) {
            drawerSelected = 0;
        }
        updateDrawerHighlight();
        drawerOpen = true;
        drawerScroll.setVisibility(View.VISIBLE);
        drawerScroll.bringToFront();
    }

    private void closeDrawer() {
        drawerOpen = false;
        drawerScroll.setVisibility(View.GONE);
    }

    private void switchToChannel(int idx) {
        if (idx < 0 || idx >= drawerItems.size()) return;
        ChannelItem it = drawerItems.get(idx);
        closeDrawer();
        if (isFullscreenCustom) {
            exitCustomFullscreen();
        }
        openUrl(it.url, true);
    }

    // ------------------------------------------------------------ 页面加载与 JS 注入

    private void openUrl(String url, boolean pushHistory) {
        if (TextUtils.isEmpty(url)) return;
        if (pushHistory && !TextUtils.isEmpty(currentUrl) && !currentUrl.equals(url)) {
            historyStack.add(currentUrl);
            if (historyStack.size() > 50) {
                historyStack.remove(0);
            }
        }
        currentUrl = url;
        // 当前频道名（用于从抽屉/配置匹配 autoNextSelector 等）
        ChannelItem ch = findChannel(url);
        currentName = ch != null ? ch.name : "";
        if (webView != null) {
            webView.loadUrl(url);
        }
    }

    /** 频道匹配：精确相等，或同源且一方路径是另一方前缀（兼容登录/重定向后的 URL 变化）。 */
    private ChannelItem findChannel(String pageUrl) {
        if (TextUtils.isEmpty(pageUrl)) return null;
        for (ChannelItem it : drawerItems) {
            if (matchesChannel(pageUrl, it.url)) return it;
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

    private String selectorForUrl(String url) {
        ChannelItem it = findChannel(url);
        return it != null ? it.selector : "";
    }

    private boolean hasCustomJs(String url) {
        ChannelItem it = findChannel(url);
        return it != null && it.customJs != null && !it.customJs.isEmpty();
    }

    private String customJsForUrl(String url) {
        ChannelItem it = findChannel(url);
        return it != null ? it.customJs : "";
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

    private void injectPageScripts(String url) {
        if (webView == null) return;
        updateLoginMode(url);
        ChannelItem ch = findChannel(url);
        String js;
        if (ch != null && ch.customJs != null && !ch.customJs.isEmpty()) {
            // 配置了自定义 js 的频道：先注入「连播辅助」helper（仅 next()/工具函数，不含自动播放），
            // 再执行用户 js，保证 window.__tvBrowser 在自定义脚本中可用；随后追加自动全屏引擎
            js = buildCustomJsWrapper(ch.customJs, ch.selector) + "\n" + buildFullscreenEngineJs();
        } else {
            js = buildAutoPlayAndNextJs(autoNext, ch != null ? ch.selector : "");
        }
        try {
            webView.evaluateJavascript(js, null);
        } catch (Exception e) {
            Log.w(TAG, "注入页面脚本失败", e);
        }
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
                // 参考 utao 的做法：给播放器容器注入固定定位样式铺满视口（CSS 全屏不依赖用户手势/全屏按钮，Chrome 83 WebView 也可靠），
                // 并隐藏 video 原生控件避免遮挡页面自己的控制条。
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
                // 找播放器容器：按站点/常见容器选择器优先，其次从 video 往上看 class/id 像 player 的祖先，兜底用 video 本身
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
                + "    // 隐藏页面顶部导航/右侧频道栏等干扰元素（针对央视网/卫视类页面，不影响播放器容器内部）\n"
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
                + "    // CSS 全屏优先（utao 思路）：无需用户手势，播放器容器直接铺满视口\n"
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
                + "window.__tvFullscreen={try:tick,exit:function(){EXITED=true;var had=false;try{if(document.fullscreenElement||document.webkitFullscreenElement){had=true;if(document.exitFullscreen)document.exitFullscreen();else if(document.webkitExitFullscreen)document.webkitExitFullscreen();}}catch(e){}if(CSS_FS){had=cssExit()||had;}return had;},isFull:function(){return nativeFs()||CSS_FS;}};\n"
                + "setInterval(tick,1500);\n"
                + "})();";
    }

    /** 全屏按钮候选选择器（含常见拼音类名 quanping，如优酷 kui-toplayer-quanping）。 */
    private static final String FS_BTN_SELECTOR =
            "[class*=fullscreen],[id*=fullscreen],[class*=fullScreen],[id*=fullScreen],[class*=quanping],[id*=quanping],"
            + "[aria-label*=全屏],[title*=全屏]";

    /** 连播辅助函数块（不含自动播放）：供自定义 js 频道使用 window.__tvBrowser.next()。 */
    private static String buildHelperJs(String selector) {
        String sel = selector == null ? "" : selector;
        return "(function(){\n"
                + "if(window.__tvBrowserHelper){return;}window.__tvBrowserHelper=true;\n"
                + "var SEL=" + JSONObject.quote(sel) + ";\n"
                + "var lastNextAt=0;\n"
                + "function visible(el){try{var r=el.getBoundingClientRect();var s=getComputedStyle(el);return r.width>0&&r.height>0&&s.display!=='none'&&s.visibility!=='hidden';}catch(e){return false;}}\n"
                + "function clickNextByText(){\n"
                + "  var sel='button,a,[role=button],div,span,li';\n"
                + "  var re1=/下一集|下集|next\\s*episode/i;\n"
                + "  var re2=/下一期|下一回|下一集|下集/i;\n"
                + "  var re3=/^\\s*next\\s*$/i;\n"
                + "  var bad=/下一页|next\\s*page/i;\n"
                + "  var els=document.querySelectorAll(sel);\n"
                + "  for(var i=0;i<els.length;i++){var el=els[i];var t=(el.innerText||el.textContent||'').trim();if(!t||t.length>20)continue;if(bad.test(t))continue;\n"
                + "    if(re1.test(t)||re2.test(t)||re3.test(t)){if(visible(el)&&!el.disabled){el.click();return true;}}\n"
                + "  }\n"
                + "  return false;\n"
                + "}\n"
                + "function next(){\n"
                + "  var now=Date.now();if(now-lastNextAt<5000)return;lastNextAt=now;\n"
                + "  if(SEL){try{var e=document.querySelector(SEL);if(e&&visible(e)){e.click();return;}}catch(e){}}\n"
                + "  clickNextByText();\n"
                + "}\n"
                + "function findVideo(){var vs=document.querySelectorAll('video');var best=null,area=0;for(var i=0;i<vs.length;i++){try{var r=vs[i].getBoundingClientRect();var a=r.width*r.height;if(a>area){area=a;best=vs[i];}}catch(e){}}return best;}\n"

                + "function fullscreen(){try{if(window.__tvFullscreen){window.__tvFullscreen.try();return true;}}catch(e){}try{var v=findVideo();if(v){try{if(v.requestFullscreen){var p=v.requestFullscreen();if(p&&p.catch)p.catch(function(){});return true;}if(v.webkitEnterFullscreen){v.webkitEnterFullscreen();return true;}}catch(e){}}var de=document.documentElement;if(de&&de.requestFullscreen){try{var p2=de.requestFullscreen();if(p2&&p2.catch)p2.catch(function(){});return true;}catch(e){}}if(de&&de.webkitRequestFullscreen){try{de.webkitRequestFullscreen();return true;}catch(e){}}}catch(e){}return false;}\n"
                + "function clickPlayBtn(){\n"
                + "  try{var sel='.bpx-player-ctrl-play,.txp_btn_play,.kui-play-icon-0,.vjs-big-play-button,.vjs-play-control,.txp-btn-play,.prism-play-btn,[aria-label=播放],[aria-label=暂停],[title=播放],[title=暂停]';\n"
                + "    var els=document.querySelectorAll(sel);\n"
                + "    for(var i=0;i<els.length;i++){var el=els[i];if(!visible(el))continue;\n"
                + "      var h=((el.className||'')+' '+(el.getAttribute('aria-label')||'')+' '+(el.getAttribute('title')||''));\n"
                + "      if(/fullscreen|全屏|next|下一|prev|上一/i.test(h))continue;\n"
                + "      el.click();return true;}\n"
                + "  }catch(e){}\n"
                + "  return false;\n"
                + "}\n"
                + "function togglePlay(){try{var v=findVideo();if(!v)return false;if(v.paused){v.play();}else{v.pause();}return true;}catch(e){return false;}}\n"
                + "function play(){try{var v=findVideo();if(!v)return false;v.play();return true;}catch(e){return false;}}\n"
                + "function pause(){try{var v=findVideo();if(!v)return false;v.pause();return true;}catch(e){return false;}}\n"
                + "function seek(delta){try{var v=findVideo();if(!v)return false;var t=(isFinite(v.currentTime)?v.currentTime:0)+delta;if(t<0)t=0;if(isFinite(v.duration)&&v.duration>0&&t>v.duration)t=v.duration;v.currentTime=t;return true;}catch(e){return false;}}\n"
                + "function clickPrevByText(){\n"
                + "  try{var sel='button,a,[role=button]';var re=/^(上一集|上集|前一集|上一话|上一期|上一回|previous)\\s*$/i;\n"
                + "    var els=document.querySelectorAll(sel);\n"
                + "    for(var j=els.length-1;j>=0;j--){var el=els[j];var t=((el.innerText||el.textContent||'')+'').trim();if(!t||t.length>20)continue;\n"
                + "      if(re.test(t)&&visible(el)&&!el.disabled){el.click();return true;}}}\n"
                + "  catch(e){}\n"
                + "  return false;\n"
                + "}\n"
                + "function prev(){try{return clickPrevByText();}catch(e){}return false;}\n"
                + "function ok(){try{if(clickPlayBtn()){return true;}}catch(e){}return togglePlay();}\n"
                // 声明式插件分发：用户自定义 js 可设置 window.__tvBrowserPlugin = { ok:fn, next:fn, ... }；
                // 未声明的方法回退内置默认实现；插件抛异常时记日志并回退内置，避免影响播放。
                + "window.__tvBrowserPlugin=window.__tvBrowserPlugin||null;\n"
                + "function __tvCall(name,args,fallback){\n"
                + "  var p=window.__tvBrowserPlugin;\n"
                + "  if(p&&typeof p[name]==='function'){try{var r=p[name].apply(p,args||[]);return r;}catch(e){try{console.log('TVBrowser plugin '+name+' error',e);}catch(x){}}}\n"
                + "  return fallback();\n"
                + "}\n"
                + "window.__tvBrowser={next:function(){return __tvCall('next',[],next);},visible:visible,fullscreen:function(){return __tvCall('fullscreen',[],fullscreen);},togglePlay:function(){return __tvCall('togglePlay',[],togglePlay);},play:function(){return __tvCall('play',[],play);},pause:function(){return __tvCall('pause',[],pause);},seek:function(d){return __tvCall('seek',[d],function(){return seek(d);});},prev:function(){return __tvCall('prev',[],prev);},ok:function(){return __tvCall('ok',[],ok);}};\n"
                + "window.__tvPending=window.__tvPending||{};window.__tvReqSeq=window.__tvReqSeq||0;\n"
                + "window.__tvNativeResolve=window.__tvNativeResolve||function(rid,resStr){var p=window.__tvPending[rid];if(!p)return;delete window.__tvPending[rid];var r={};try{r=JSON.parse(resStr||'{}');}catch(e){}if(r&&r.ok){var out={ok:true,status:r.status||200,body:r.body||''};out.text=function(){return Promise.resolve(out.body);};out.json=function(){try{return Promise.resolve(JSON.parse(out.body));}catch(e){return Promise.reject(e);}};p.resolve(out);}else{p.resolve({ok:false,status:r.status||0,error:(r&&r.error)||'request failed',body:(r&&r.body)||''});}};\n"
                + "window.__tvTool={request:function(url,opt){opt=opt||{};return new Promise(function(resolve,reject){var rid='r'+(++window.__tvReqSeq);window.__tvPending[rid]={resolve:resolve,reject:reject};try{if(window.__tvNativeRequest){window.__tvNativeRequest.request(rid,String(url||''),opt.method||'GET',JSON.stringify(opt.headers||{}),opt.body==null?'':String(opt.body),opt.timeout||15000);}else{delete window.__tvPending[rid];resolve({ok:false,status:0,error:'native request bridge unavailable'});}}catch(e){delete window.__tvPending[rid];resolve({ok:false,status:0,error:String(e)});}});}};\n"
                + "})();";
    }

    private static String buildCustomJsWrapper(String customJs, String selector) {
        return buildHelperJs(selector)
                + "\n(function(){try{\n" + customJs + "\n}catch(e){console.log('TVBrowser custom js error',e);}})();";
    }

    /**
     * 内置通用自动播放 + 连播脚本：
     * - 自动播放页面内所有 video（play + canplay 重试 + pause 抵抗）
     * - 视频 ended 时若 autoNext：按 autoNextSelector → 通用启发式「下一集」按钮 → 剧集型 URL 递增 尝试下一集
     */
    private static String buildAutoPlayAndNextJs(boolean autoNext, String selector) {
        String sel = selector == null ? "" : selector;
        return "(function(){\n"
                + "if(window.__tvBrowserInjected){return;}window.__tvBrowserInjected=true;\n"
                + "var SEL=" + JSONObject.quote(sel) + ";\n"
                + "var AUTO_NEXT=" + (autoNext ? "true" : "false") + ";\n"
                + "var lastNextAt=0;\n"
                + "var MANUAL_PAUSE=false;\n"

                + "function markManual(){MANUAL_PAUSE=true;}\n"
                + "function findVideo(){var vs=document.querySelectorAll('video');var best=null,area=0;for(var i=0;i<vs.length;i++){try{var r=vs[i].getBoundingClientRect();var a=r.width*r.height;if(a>area){area=a;best=vs[i];}}catch(e){}}return best;}\n"
                + "function clickByFullscreenHint(){try{var sel='[class*=fullscreen],[id*=fullscreen],[class*=fullScreen],[id*=fullScreen],[aria-label*=全屏],[title*=全屏]';var els=document.querySelectorAll(sel);var best=null;for(var i=0;i<els.length;i++){var el=els[i];if(!visible(el))continue;var t=((el.innerText||el.textContent||'')+'').trim();if(t.length>8)continue;var hint=((el.getAttribute('aria-label')||'')+(el.getAttribute('title')||'')+(el.className||'')+' '+t);if(/网页全屏|pagefullscreen|web\s*full/i.test(hint))continue;best=el;break;}if(best){best.click();return true;}}catch(e){}return false;}\n"
                + "function fullscreen(){try{if(window.__tvFullscreen){window.__tvFullscreen.try();return true;}}catch(e){}try{var v=findVideo();if(v){try{if(v.requestFullscreen){var p=v.requestFullscreen();if(p&&p.catch)p.catch(function(){});return true;}if(v.webkitEnterFullscreen){v.webkitEnterFullscreen();return true;}}catch(e){}}var de=document.documentElement;if(de&&de.requestFullscreen){try{var p2=de.requestFullscreen();if(p2&&p2.catch)p2.catch(function(){});return true;}catch(e){}}if(de&&de.webkitRequestFullscreen){try{de.webkitRequestFullscreen();return true;}catch(e){}}}catch(e){}return false;}\n"
                + "function clickPlayBtn(){\n"
                + "  try{var sel='.bpx-player-ctrl-play,.txp_btn_play,.kui-play-icon-0,.vjs-big-play-button,.vjs-play-control,.txp-btn-play,.prism-play-btn,[aria-label=播放],[aria-label=暂停],[title=播放],[title=暂停]';\n"
                + "    var els=document.querySelectorAll(sel);\n"
                + "    for(var i=0;i<els.length;i++){var el=els[i];if(!visible(el))continue;\n"
                + "      var h=((el.className||'')+' '+(el.getAttribute('aria-label')||'')+' '+(el.getAttribute('title')||''));\n"
                + "      if(/fullscreen|全屏|next|下一|prev|上一/i.test(h))continue;\n"
                + "      el.click();return true;}\n"
                + "  }catch(e){}\n"
                + "  return false;\n"
                + "}\n"
                + "function togglePlay(){try{var v=findVideo();if(!v)return false;if(v.paused){MANUAL_PAUSE=false;v.play();}else{MANUAL_PAUSE=true;v.pause();}return true;}catch(e){return false;}}\n"
                + "function play(){try{var v=findVideo();if(!v)return false;MANUAL_PAUSE=false;v.play();return true;}catch(e){return false;}}\n"
                + "function pause(){try{var v=findVideo();if(!v)return false;MANUAL_PAUSE=true;v.pause();return true;}catch(e){return false;}}\n"
                + "function seek(delta){try{var v=findVideo();if(!v)return false;var t=(isFinite(v.currentTime)?v.currentTime:0)+delta;if(t<0)t=0;if(isFinite(v.duration)&&v.duration>0&&t>v.duration)t=v.duration;v.currentTime=t;return true;}catch(e){return false;}}\n"
                + "function clickPrevByText(){\n"
                + "  try{var sel='button,a,[role=button]';var re=/^(上一集|上集|前一集|上一话|上一期|上一回|previous)\\s*$/i;\n"
                + "    var els=document.querySelectorAll(sel);\n"
                + "    for(var j=els.length-1;j>=0;j--){var el=els[j];var t=((el.innerText||el.textContent||'')+'').trim();if(!t||t.length>20)continue;\n"
                + "      if(re.test(t)&&visible(el)&&!el.disabled){el.click();return true;}}}\n"
                + "  catch(e){}\n"
                + "  return false;\n"
                + "}\n"
                + "function prev(){try{return clickPrevByText();}catch(e){}return false;}\n"
                + "function ok(){try{if(clickPlayBtn()){setTimeout(function(){try{var v=findVideo();if(v){MANUAL_PAUSE=v.paused;}}catch(e){}},400);return true;}}catch(e){}return togglePlay();}\n"

                + "function playAll(){\n"
                + "  try{var vs=document.querySelectorAll('video');for(var i=0;i<vs.length;i++){var v=vs[i];\n"
                + "    if(v.__tvHooked)continue;v.__tvHooked=true;\n"
                + "    try{v.play();}catch(e){}\n"
                + "    v.addEventListener('canplay',function(){try{if(!MANUAL_PAUSE)v.play();}catch(e){}},{once:false});\n"

                + "    v.addEventListener('ended',function(){onEnded();},false);\n"
                + "    v.addEventListener('pause',function(){\n"
                + "      if(v.ended||MANUAL_PAUSE)return;\n"
                + "      setTimeout(function(){try{if(v.paused&&!v.ended&&!MANUAL_PAUSE)v.play();}catch(e){}},300);\n"
                + "    },false);\n"
                + "  }}catch(e){}\n"
                + "}\n"
                + "function onEnded(){\n"
                + "  if(!AUTO_NEXT)return;\n"
                + "  var now=Date.now();if(now-lastNextAt<5000)return;lastNextAt=now;\n"
                + "  try{next();}catch(e){}\n"
                + "}\n"
                + "function visible(el){try{var r=el.getBoundingClientRect();var s=getComputedStyle(el);return r.width>0&&r.height>0&&s.display!=='none'&&s.visibility!=='hidden';}catch(e){return false;}}\n"
                + "function clickNextByText(){\n"
                + "  var sel='button,a,[role=button],div,span,li';\n"
                + "  var re1=/下一集|下集|next\\s*episode/i;\n"
                + "  var re2=/下一期|下一回|下一集|下集/i;\n"
                + "  var re3=/^\\s*next\\s*$/i;\n"
                + "  var bad=/下一页|next\\s*page/i;\n"
                + "  var els=document.querySelectorAll(sel);\n"
                + "  for(var i=0;i<els.length;i++){var el=els[i];var t=(el.innerText||el.textContent||'').trim();if(!t||t.length>20)continue;if(bad.test(t))continue;\n"
                + "    if(re1.test(t)||re2.test(t)||re3.test(t)){if(visible(el)&&!el.disabled){el.click();return true;}}\n"
                + "  }\n"
                + "  return false;\n"
                + "}\n"
                + "function next(){\n"
                + "  if(SEL){try{var e=document.querySelector(SEL);if(e&&visible(e)){e.click();return;}}catch(e){}}\n"
                + "  clickNextByText();\n"
                + "}\n"
                + "window.__tvBrowserPlugin=window.__tvBrowserPlugin||null;\n"
                + "function __tvCall(name,args,fallback){\n"
                + "  var p=window.__tvBrowserPlugin;\n"
                + "  if(p&&typeof p[name]==='function'){try{var r=p[name].apply(p,args||[]);return r;}catch(e){try{console.log('TVBrowser plugin '+name+' error',e);}catch(x){}}}\n"
                + "  return fallback();\n"
                + "}\n"
                + "window.__tvBrowser={next:function(){return __tvCall('next',[],next);},playAll:playAll,fullscreen:function(){if(window.__tvFullscreen)window.__tvFullscreen.try();return true;},togglePlay:function(){return __tvCall('togglePlay',[],togglePlay);},play:function(){return __tvCall('play',[],play);},pause:function(){return __tvCall('pause',[],pause);},seek:function(d){return __tvCall('seek',[d],function(){return seek(d);});},prev:function(){return __tvCall('prev',[],prev);},ok:function(){return __tvCall('ok',[],ok);}};\n"
                + "playAll();\n"
                + "var iv=setInterval(function(){playAll();},1500);\n"
                + "})();";
    }

    // ------------------------------------------------------------ 生命周期与按键

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent == null) return;
        String url = intent.getStringExtra("url");
        String name = intent.getStringExtra("name");
        autoNext = intent.getBooleanExtra("autoNext", true);
        if (name != null) currentName = name;
        if (url != null && !url.trim().isEmpty()) {
            if (isFullscreenCustom) {
                exitCustomFullscreen();
            }
            closeDrawer();
            openUrl(url.trim(), true);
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
                switch (keyCode) {
                    case KeyEvent.KEYCODE_DPAD_UP:
                        moveDrawerSelection(-1);
                        return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN:
                        moveDrawerSelection(1);
                        return true;
                    case KeyEvent.KEYCODE_DPAD_CENTER:
                    case KeyEvent.KEYCODE_ENTER:
                        switchToChannel(drawerSelected);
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
                // OK 键 = 播放/暂停（参考 utao：优先点击页面自己的播放按钮，兜底 video.play/pause）
                // 长按会连发 ACTION_DOWN，只在 repeatCount==0 时切换，避免快速来回切换
                if (event.getRepeatCount() == 0) {
                    handlePlaybackJs("window.__tvBrowser&&window.__tvBrowser.ok&&window.__tvBrowser.ok()");
                }
                return true;
            } else if (keyCode == KeyEvent.KEYCODE_BACK) {
                if (isFullscreenCustom) {
                    exitCustomFullscreen();
                    return true;
                }
                // 浏览器全屏 / 网页全屏 / CSS 伪全屏状态：先让页面退出全屏（不翻历史）
                if (webView != null) {
                    try {
                        final View wv = webView;
                        webView.evaluateJavascript(
                                "(function(){try{if(document.fullscreenElement||document.webkitFullscreenElement){if(document.exitFullscreen)document.exitFullscreen();else if(document.webkitExitFullscreen)document.webkitExitFullscreen();return true;}"
                                        + "if(window.__tvFullscreen&&window.__tvFullscreen.exit){return !!window.__tvFullscreen.exit();}return false;})()",
                                value -> {
                                    boolean consumed = value != null && "true".equals(value.trim());
                                    if (!consumed) {
                                        navigateBack();
                                    }
                                });
                    } catch (Exception e) {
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
            // 让 JS 返回全屏按钮的可视中心坐标（CSS px），再用原生触摸点击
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
            float scale = webView.getScale();
            if (scale <= 0.01f) scale = 1f;
            long t = android.os.SystemClock.uptimeMillis();
            android.view.MotionEvent down = android.view.MotionEvent.obtain(t, t, android.view.MotionEvent.ACTION_DOWN, cssX * scale, cssY * scale, 0);
            android.view.MotionEvent up = android.view.MotionEvent.obtain(t, t + 60, android.view.MotionEvent.ACTION_UP, cssX * scale, cssY * scale, 0);
            webView.dispatchTouchEvent(down);
            webView.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (webView != null) webView.dispatchTouchEvent(up);
                    } catch (Exception ignored) { }
                }
            }, 60);
            down.recycle();
        } catch (Exception ignored) { }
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
        String js = null;
        switch (keyCode) {
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                js = "window.__tvBrowser&&window.__tvBrowser.togglePlay&&window.__tvBrowser.togglePlay()";
                break;
            case KeyEvent.KEYCODE_MEDIA_PLAY:
                js = "window.__tvBrowser&&window.__tvBrowser.play&&window.__tvBrowser.play()";
                break;
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                js = "window.__tvBrowser&&window.__tvBrowser.pause&&window.__tvBrowser.pause()";
                break;
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                js = "window.__tvBrowser&&window.__tvBrowser.seek&&window.__tvBrowser.seek(10)";
                break;
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                js = "window.__tvBrowser&&window.__tvBrowser.seek&&window.__tvBrowser.seek(-10)";
                break;
            case KeyEvent.KEYCODE_MEDIA_NEXT:
                js = "window.__tvBrowser&&window.__tvBrowser.next&&window.__tvBrowser.next()";
                break;
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                js = "window.__tvBrowser&&window.__tvBrowser.prev&&window.__tvBrowser.prev()";
                break;
        }
        handlePlaybackJs(js);
    }

    /** BACK 的历史栈回退 / 退出（供全屏退出判定后异步调用）。 */
    private void navigateBack() {
        if (!historyStack.isEmpty()) {
            String back = historyStack.remove(historyStack.size() - 1);
            currentUrl = back;
            if (webView != null) {
                webView.loadUrl(back);
            }
            return;
        }
        finish();
    }

    private void moveDrawerSelection(int delta) {
        if (drawerItems.isEmpty()) return;
        int n = drawerItems.size();
        int idx = drawerSelected + delta;
        if (idx < 0) idx = 0;
        if (idx >= n) idx = n - 1;
        drawerSelected = idx;
        updateDrawerHighlight();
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

    private static String categoryNameOf(String tag) {
        if ("cctv".equals(tag)) return "央视";
        if ("ws".equals(tag)) return "卫视";
        if ("kids".equals(tag)) return "少儿";
        if ("edu".equals(tag)) return "教育";
        if ("local".equals(tag)) return "地方台";
        if ("movie".equals(tag)) return "影视";
        if ("live".equals(tag)) return "直播电视";
        return tag == null || tag.isEmpty() ? "未分类" : tag;
    }

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }
}
