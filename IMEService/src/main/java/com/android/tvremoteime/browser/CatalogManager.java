package com.android.tvremoteime.browser;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** 动态频道目录管理器（进程单例）：TTL/refreshOnOpen 真值表、单飞、缓存、旧缓存回退。 */
public final class CatalogManager {
    private static final CatalogManager INSTANCE = new CatalogManager();

    private final Map<String, JSONObject> inflight = new HashMap<>();
    private final Map<String, JSONObject> lastErrors = new HashMap<>();
    private Context appContext;
    private PluginStore pluginStore;
    private QuickJsRuntimeHost host;

    private CatalogManager() { }

    public static CatalogManager getInstance() { return INSTANCE; }

    public synchronized void init(Context context) {
        if (appContext != null) return;
        appContext = context.getApplicationContext();
        pluginStore = new PluginStore(appContext);
        host = QuickJsRuntimeHost.getInstance(appContext);
    }

    private void ensureInit(Context context) {
        if (appContext == null) init(context);
    }

    public static boolean shouldRefresh(JSONObject group, long now, boolean manual, boolean staleFlag) {
        if (group == null) return false;
        if (manual) return true;
        long fetchedAt = group.optLong("fetchedAt", 0);
        if (fetchedAt <= 0) return true;
        int ttl = group.optInt("ttlSec", 300);
        boolean expired = ttl <= 0 || now - fetchedAt > ttl * 1000L;
        boolean stale = staleFlag || group.optBoolean("stale", false);
        if (stale) expired = true;
        if (!expired) return false;
        return group.optBoolean("refreshOnOpen", true);
    }

    public JSONObject getStatus(Context context, String pluginId, String groupId) {
        ensureInit(context);
        JSONObject out = new JSONObject();
        String key = pluginId + ":" + groupId;
        try {
            synchronized (this) { out.put("fetching", inflight.containsKey(key)); }
            JSONObject cache = pluginStore.loadDynamicCache(pluginId, groupId);
            long fetchedAt = cache == null ? 0 : cache.optLong("fetchedAt", 0);
            out.put("fetchedAt", fetchedAt);
            JSONObject err = lastErrors.get(key);
            out.put("lastError", err == null ? "" : err.optString("message", ""));
            JSONObject group = findGroup(pluginId, groupId);
            int ttl = group == null ? 300 : group.optInt("ttlSec", 300);
            out.put("stale", fetchedAt == 0 || ttl <= 0 || System.currentTimeMillis() - fetchedAt > ttl * 1000L);
            out.put("code", 0);
        } catch (JSONException ignored) { }
        return out;
    }

    private JSONObject findGroup(String pluginId, String groupId) {
        try {
            JSONObject m = pluginStore.getManifest(pluginId);
            JSONArray groups = m.optJSONArray("groups");
            if (groups == null) return null;
            for (int i = 0; i < groups.length(); i++) {
                JSONObject g = groups.optJSONObject(i);
                if (g != null && groupId.equals(g.optString("id", ""))) return g;
            }
        } catch (Exception ignored) { }
        return null;
    }

    public void refresh(Context context, final String pluginId, final String groupId, boolean force,
                        final QuickJsRuntimeHost.Callback callback) {
        ensureInit(context);
        final JSONObject group = findGroup(pluginId, groupId);
        if (group == null) {
            callback.onResult(false, "", "method-not-found", "分组不存在", "");
            return;
        }
        JSONObject provider = group.optJSONObject("provider");
        if (provider == null) {
            callback.onResult(false, "", "method-not-found", "静态分组无需刷新", "");
            return;
        }
        final String method = provider.optString("method", "");
        final String params = provider.optJSONObject("params") != null ? provider.optJSONObject("params").toString() : "{}";
        final String key = pluginId + ":" + groupId;
        synchronized (this) {
            JSONObject existing = inflight.get(key);
            if (existing != null) {
                // 单飞：复用等待者列表
                try {
                    JSONArray waiters = existing.optJSONArray("_waiters");
                    JSONObject w = new JSONObject();
                    w.put("callback", callback);
                    waiters.put(w);
                } catch (JSONException ignored) { }
                return;
            }
            try {
                JSONObject state = new JSONObject();
                state.put("_waiters", new JSONArray());
                inflight.put(key, state);
            } catch (JSONException ignored) { }
        }
        host.callExport(pluginId, method, "[" + params + "]", "catalog", method, pluginId + ":" + groupId,
                params, 15000, new QuickJsRuntimeHost.Callback() {
                    @Override public void onResult(boolean ok, String payloadJson, String code, String message, String stack) {
                        finishRefresh(pluginId, groupId, key, ok, payloadJson, code, message, callback);
                    }
                });
    }

    /** 动态分组内搜索：调用 provider.searchMethod，不写动态缓存；结果按频道项规则校验。 */
    public void search(Context context, final String pluginId, final String groupId,
                       final String keyword, final QuickJsRuntimeHost.Callback callback) {
        ensureInit(context);
        final JSONObject group = findGroup(pluginId, groupId);
        if (group == null) { callback.onResult(false, "", "method-not-found", "分组不存在", ""); return; }
        JSONObject provider = group.optJSONObject("provider");
        if (provider == null) { callback.onResult(false, "", "method-not-found", "静态分组不支持搜索", ""); return; }
        final String method = provider.optString("searchMethod", "");
        if (method.isEmpty()) { callback.onResult(false, "", "method-not-found", "该分组未配置搜索方法", ""); return; }
        final String kw = keyword == null ? "" : keyword.trim();
        if (kw.isEmpty()) { callback.onResult(false, "", "invalid-args", "请输入搜索关键词", ""); return; }
        JSONObject params = new JSONObject();
        JSONObject base = provider.optJSONObject("params");
        if (base != null) {
            java.util.Iterator<String> it = base.keys();
            while (it.hasNext()) { String k = it.next(); try { params.put(k, base.opt(k)); } catch (JSONException ignored) { } }
        }
        try { params.put("keyword", kw); } catch (JSONException ignored) { }
        final String paramsJson = params.toString();
        host.callExport(pluginId, method, "[" + paramsJson + "]", "catalog", method, pluginId + ":" + groupId,
                paramsJson, 15000, new QuickJsRuntimeHost.Callback() {
                    @Override public void onResult(boolean ok, String payloadJson, String code, String message, String stack) {
                        JSONObject out = new JSONObject();
                        if (ok) {
                            try {
                                JSONObject r = new JSONObject(payloadJson == null ? "{}" : payloadJson);
                                JSONArray items = r.optJSONArray("items");
                                if (items == null) throw new IllegalArgumentException("invalid-result");
                                if (items.length() > 2000) throw new IllegalArgumentException("too-many-items");
                                JSONArray clean = validateItems(items);
                                out.put("code", "ok");
                                out.put("pluginId", pluginId);
                                out.put("groupId", groupId);
                                out.put("keyword", kw);
                                out.put("items", clean);
                                callback.onResult(true, out.toString(), "", "", "");
                            } catch (Exception e) {
                                try { out.put("code", "error"); out.put("msg", e.getMessage() == null ? "搜索结果无效" : e.getMessage()); } catch (JSONException ignored) { }
                                callback.onResult(true, out.toString(), "", "", "");
                            }
                        } else {
                            try {
                                out.put("code", "error");
                                out.put("msg", message == null || message.isEmpty() ? "搜索失败" : message);
                                out.put("error", code == null ? "plugin-error" : code);
                            } catch (JSONException ignored) { }
                            callback.onResult(true, out.toString(), "", "", "");
                        }
                    }
                });
    }

    private void finishRefresh(String pluginId, String groupId, String key, boolean ok,
                               String payloadJson, String code, String message, QuickJsRuntimeHost.Callback callback) {
        JSONObject state;
        synchronized (this) { state = inflight.remove(key); }
        JSONObject result = null;
        String errCode = code;
        String errMsg = message;
        if (ok) {
            try {
                JSONObject r = new JSONObject(payloadJson == null ? "{}" : payloadJson);
                JSONArray items = r.optJSONArray("items");
                if (items == null) throw new IllegalArgumentException("invalid-result");
                if (items.length() > 2000) throw new IllegalArgumentException("too-many-items");
                JSONArray clean = validateItems(items);
                long now = System.currentTimeMillis();
                JSONObject cache = new JSONObject();
                cache.put("version", 1);
                cache.put("pluginId", pluginId);
                cache.put("groupId", groupId);
                cache.put("method", "");
                cache.put("fetchedAt", now);
                cache.put("ttlSec", 300);
                cache.put("items", clean);
                pluginStore.saveDynamicCache(pluginId, groupId, cache);
                synchronized (this) { lastErrors.remove(key); }
                result = new JSONObject();
                result.put("code", "ok");
                result.put("groupId", groupId);
                result.put("items", clean);
                result.put("fetchedAt", now);
                result.put("stale", false);
            } catch (Exception e) {
                ok = false;
                errCode = "invalid-result";
                errMsg = e.getMessage() == null ? "插件返回数据无效" : e.getMessage();
            }
        }
        if (!ok) {
            JSONObject err = new JSONObject();
            try { err.put("code", errCode == null ? "plugin-error" : errCode); err.put("message", errMsg == null ? "" : errMsg); } catch (JSONException ignored) { }
            synchronized (this) { lastErrors.put(key, err); }
            JSONObject old = pluginStore.loadDynamicCache(pluginId, groupId);
            result = new JSONObject();
            try {
                result.put("code", "error");
                result.put("msg", errMsg == null ? "刷新失败" : errMsg);
                result.put("error", errCode == null ? "plugin-error" : errCode);
                result.put("stale", true);
                if (old != null) {
                    result.put("items", old.optJSONArray("items") != null ? old.optJSONArray("items") : new JSONArray());
                    result.put("fetchedAt", old.optLong("fetchedAt", 0));
                }
            } catch (JSONException ignored) { }
            DebugLogStore.getInstance().add(pluginId, "catalog", "refresh", "catalog-error",
                    errCode == null ? "plugin-error" : errCode, errMsg, "", "");
        }
        final JSONObject finalResult = result;
        final boolean finalOk = ok;
        callback.onResult(finalOk, finalResult == null ? "{}" : finalResult.toString(), finalOk ? "" : errCode,
                finalOk ? "" : errMsg, "");
        if (state != null) {
            JSONArray waiters = state.optJSONArray("_waiters");
            if (waiters != null) {
                for (int i = 0; i < waiters.length(); i++) {
                    JSONObject w = waiters.optJSONObject(i);
                    if (w == null) continue;
                    Object cb = w.opt("callback");
                    if (cb instanceof QuickJsRuntimeHost.Callback) {
                        ((QuickJsRuntimeHost.Callback) cb).onResult(finalOk,
                                finalResult == null ? "{}" : finalResult.toString(),
                                finalOk ? "" : errCode, finalOk ? "" : errMsg, "");
                    }
                }
            }
        }
    }

    private static JSONArray validateItems(JSONArray items) throws JSONException {
        JSONArray out = new JSONArray();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < items.length(); i++) {
            JSONObject it = items.optJSONObject(i);
            if (it == null) throw new JSONException("invalid-item");
            String name = it.optString("name", "").trim();
            String url = it.optString("url", "").trim();
            if (name.isEmpty() || name.length() > 120) throw new JSONException("invalid-name");
            if (!(url.startsWith("http://") || url.startsWith("https://")) || url.length() > 2048) throw new JSONException("invalid-url");
            String norm = url.toLowerCase(java.util.Locale.ROOT);
            if (!seen.add(norm)) continue;
            String login = it.optString("loginUrl", "");
            if (!login.isEmpty() && !(login.startsWith("http://") || login.startsWith("https://"))) throw new JSONException("invalid-url");
            String sel = it.optString("autoNextSelector", "");
            if (sel.length() > 256) throw new JSONException("invalid-field");
            JSONObject clean = new JSONObject();
            clean.put("name", name);
            clean.put("url", url);
            clean.put("loginUrl", login);
            clean.put("autoNextSelector", sel);
            clean.put("site", it.optString("site", ""));
            String itemId = it.optString("id", "").trim();
            if (!itemId.isEmpty() && itemId.length() <= 256) clean.put("id", itemId);
            out.put(clean);
        }
        return out;
    }
}
