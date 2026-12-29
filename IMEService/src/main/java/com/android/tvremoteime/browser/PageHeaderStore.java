package com.android.tvremoteime.browser;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 当前插件页面的 WebView 请求头记录器（仅内存，不落盘、不暴露给插件 JS）。
 * - 只在当前页面同站（eTLD+1）范围内记录；
 * - 页面跳转/频道切换时由 BrowserActivity 调用 resetForPage 完整替换；
 * - 记录按 host 精确保存，同时保留同站最近值作为子域回退（www.bilibili.com 与 api.bilibili.com 同属 bilibili.com）。
 */
public final class PageHeaderStore {
    private static final int MAX_HEADERS = 80;
    private static final int MAX_KEY_LEN = 128;
    private static final int MAX_VALUE_LEN = 8192;
    private static final Set<String> BLOCKED = new HashSet<>();
    static {
        BLOCKED.add("host");
        BLOCKED.add("content-length");
        BLOCKED.add("connection");
        BLOCKED.add("transfer-encoding");
        BLOCKED.add("upgrade");
        BLOCKED.add("accept-encoding");
    }

    private final Object lock = new Object();
    private String site = "";
    private final Map<String, Map<String, String>> byHost = new HashMap<>();
    private final Map<String, String> siteHeaders = new HashMap<>();

    public void resetForPage(String pageUrl) {
        synchronized (lock) {
            byHost.clear();
            siteHeaders.clear();
            site = BrowserActivity.etldPlusOne(hostOf(pageUrl));
        }
    }

    public void clear() {
        synchronized (lock) {
            byHost.clear();
            siteHeaders.clear();
            site = "";
        }
    }

    public void record(String requestUrl, Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) return;
        String host = hostOf(requestUrl);
        if (host.isEmpty()) return;
        String reqSite = BrowserActivity.etldPlusOne(host);
        synchronized (lock) {
            if (site.isEmpty() || !site.equals(reqSite)) return;
            Map<String, String> hm = byHost.get(host);
            if (hm == null) hm = new HashMap<>();
            int count = 0;
            for (Map.Entry<String, String> e : headers.entrySet()) {
                String k = e.getKey();
                String v = e.getValue();
                if (k == null || v == null) continue;
                k = k.trim().toLowerCase(Locale.ROOT);
                if (k.isEmpty() || k.length() > MAX_KEY_LEN || k.startsWith(":")) continue;
                if (BLOCKED.contains(k)) continue;
                if (v.length() > MAX_VALUE_LEN) continue;
                if (k.indexOf('\r') >= 0 || k.indexOf('\n') >= 0 || v.indexOf('\r') >= 0 || v.indexOf('\n') >= 0) continue;
                hm.put(k, v);
                siteHeaders.put(k, v);
                if (++count > MAX_HEADERS) break;
            }
            if (!hm.isEmpty()) byHost.put(host, hm);
        }
    }

    /** 仅返回同站记录的请求头；找不到返回 null。 */
    public String get(String requestUrl, String headerName) {
        if (headerName == null) return null;
        String host = hostOf(requestUrl);
        if (host.isEmpty()) return null;
        String reqSite = BrowserActivity.etldPlusOne(host);
        String key = headerName.trim().toLowerCase(Locale.ROOT);
        synchronized (lock) {
            if (site.isEmpty() || !site.equals(reqSite)) return null;
            Map<String, String> hm = byHost.get(host);
            if (hm != null) {
                String v = hm.get(key);
                if (v != null) return v;
            }
            return siteHeaders.get(key);
        }
    }

    private static String hostOf(String url) {
        if (url == null) return "";
        try {
            java.net.URL u = new java.net.URL(url.trim());
            String h = u.getHost();
            return h == null ? "" : h.toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return "";
        }
    }
}
