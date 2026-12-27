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
    private String loginReturnUrl = "";

    private WebChromeClient.CustomViewCallback customViewCallback;
    private boolean isFullscreenCustom = false;

    private static final class ChannelItem {
        String name;
        String url;
        String loginUrl;
        String selector;
        String customJs = "";
        String tag;
        String groupName;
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
        createWebView();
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
        for (int i = 0; i < drawerItems.size(); i++) {
            ChannelItem it = drawerItems.get(i);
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
        // 当前播放的频道高亮
        drawerSelected = -1;
        for (int i = 0; i < drawerItems.size(); i++) {
            if (drawerItems.get(i).url.equals(currentUrl)) {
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
        String name = "";
        for (ChannelItem it : drawerItems) {
            if (it.url.equals(url)) {
                name = it.name;
                break;
            }
        }
        currentName = name;
        if (webView != null) {
            webView.loadUrl(url);
        }
    }

    private String selectorForUrl(String url) {
        for (ChannelItem it : drawerItems) {
            if (it.url.equals(url)) {
                return it.selector;
            }
        }
        return "";
    }

    private boolean hasCustomJs(String url) {
        for (ChannelItem it : drawerItems) {
            if (it.url.equals(url)) {
                return it.customJs != null && !it.customJs.isEmpty();
            }
        }
        return false;
    }

    private String customJsForUrl(String url) {
        for (ChannelItem it : drawerItems) {
            if (it.url.equals(url)) {
                return it.customJs;
            }
        }
        return "";
    }

    /** 判断当前 URL 是否属于某频道配置的 loginUrl（同域）→ 登录期间开启第三方 Cookie。 */
    private void updateLoginMode(String url) {
        boolean inLogin = false;
        String loginOrigin = null;
        for (ChannelItem it : drawerItems) {
            if (!it.loginUrl.isEmpty() && sameOrigin(url, it.loginUrl)) {
                inLogin = true;
                loginOrigin = it.loginUrl;
                break;
            }
        }
        if (inLogin) {
            loginMode = true;
            loginReturnUrl = loginOrigin;
            applyThirdPartyCookies(true);
        } else if (loginMode) {
            // 仍处于登录流程的跨域跳转（OAuth/验证码）时保持开启；仅当回到原频道时关闭
            boolean isChannel = false;
            for (ChannelItem it : drawerItems) {
                if (it.url.equals(url)) {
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
        String js;
        if (hasCustomJs(url)) {
            js = buildCustomJsWrapper(customJsForUrl(url));
        } else {
            js = buildAutoPlayAndNextJs(autoNext, selectorForUrl(url));
        }
        try {
            webView.evaluateJavascript(js, null);
        } catch (Exception e) {
            Log.w(TAG, "注入页面脚本失败", e);
        }
    }

    private static String buildCustomJsWrapper(String customJs) {
        return "(function(){try{\n" + customJs + "\n}catch(e){console.log('TVBrowser custom js error',e);}})();";
    }

    /**
     * 内置通用自动播放 + 连播脚本：
     * - 自动播放页面内所有 video（play + 事件重试）
     * - 视频 ended 时若 autoNext：按 autoNextSelector → 通用启发式「下一集」按钮 → URL 序号递增 尝试下一集
     */
    private static String buildAutoPlayAndNextJs(boolean autoNext, String selector) {
        String sel = selector == null ? "" : selector;
        return "(function(){\n"
                + "if(window.__tvBrowserInjected){return;}window.__tvBrowserInjected=true;\n"
                + "var SEL=" + JSONObject.quote(sel) + ";\n"
                + "var AUTO_NEXT=" + (autoNext ? "true" : "false") + ";\n"
                + "var lastNextAt=0;\n"
                + "function playAll(){\n"
                + "  try{var vs=document.querySelectorAll('video');for(var i=0;i<vs.length;i++){var v=vs[i];\n"
                + "    if(v.__tvHooked)continue;v.__tvHooked=true;\n"
                + "    try{v.play();}catch(e){}\n"
                + "    v.addEventListener('canplay',function(){try{v.play();}catch(e){}},{once:false});\n"
                + "    v.addEventListener('play',function(){},false);\n"
                + "    v.addEventListener('ended',function(){onEnded();},false);\n"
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
                + "  if(clickNextByText())return;\n"
                + "  var href=location.href;\n"
                + "  var m=href.match(/(.*?)(\\d+)(\\D*)$/);\n"
                + "  if(m&&m[2]){var n=parseInt(m[2],10);if(n>0&&n<100000){try{location.href=m[1]+(n+1)+m[3];return;}catch(e){}}}\n"
                + "}\n"
                + "window.__tvBrowser={next:next,playAll:playAll};\n"
                + "playAll();\n"
                + "var iv=setInterval(function(){playAll();},1500);\n"
                + "setTimeout(function(){clearInterval(iv);},60000);\n"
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
                toggleDrawer();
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
            } else if (keyCode == KeyEvent.KEYCODE_BACK) {
                if (isFullscreenCustom) {
                    exitCustomFullscreen();
                    return true;
                }
                if (!historyStack.isEmpty()) {
                    String back = historyStack.remove(historyStack.size() - 1);
                    currentUrl = back;
                    if (webView != null) {
                        webView.loadUrl(back);
                    }
                    return true;
                }
                finish();
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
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

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }
}
