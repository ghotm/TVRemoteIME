package com.android.tvremoteime.server;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.util.Log;
import android.webkit.CookieManager;

import com.android.tvremoteime.browser.BrowserActivity;
import com.android.tvremoteime.browser.CatalogManager;
import com.android.tvremoteime.browser.DebugLogStore;
import com.android.tvremoteime.browser.DrmProbe;
import com.android.tvremoteime.browser.KernelProbe;
import com.android.tvremoteime.browser.PluginStore;
import com.android.tvremoteime.browser.WebViewKernel;
import com.android.tvremoteime.browser.QuickJsRuntimeHost;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.net.URI;
import java.net.URL;
import java.util.Map;

import fi.iki.elonen.NanoHTTPD;

/**
 * Web 端「网页视频」功能的后端接口：
 * - GET  /browser/menu                 合并启用插件的频道菜单
 * - GET  /browser/plugins              已安装插件 + 仓库目录 + 菜单
 * - GET  /browser/repos                仓库列表
 * - POST /browser/repos | /browser/plugins | /browser/installLocal 插件仓库/安装管理
 * - POST /browser/open {name,url,autoNext,pluginId}  拉起电视端 BrowserActivity 打开网页
 * - POST /browser/cookieClear {url}    清除该域登录态（Cookie + WebView 缓存数据）
 */
public class BrowserRequestProcesser implements RequestProcesser {

    private static final String TAG = "BrowserRequestProcesser";

    private static final int URL_MAX_LEN = 2048;
    private static final int NAME_MAX_LEN = 100;
    private static final int COOKIE_MAX_LEN = 16 * 1024;

    private final Context context;
    private final PluginStore pluginStore;

    public BrowserRequestProcesser(Context context) {
        this.context = context;
        this.pluginStore = new PluginStore(context);
    }

    @Override
    public boolean isRequest(NanoHTTPD.IHTTPSession session, String fileName) {
        if (session.getMethod() == NanoHTTPD.Method.GET) {
            switch (fileName) {
                case "/browser/menu":
                case "/browser/plugins":
                case "/browser/repos":
                case "/browser/catalog/status":
                case "/browser/catalog/search":
                case "/browser/debug":
                case "/browser/debug/source":
                case "/browser/settings":
                case "/browser/resolve":
                case "/browser/webview/kernel":
                case "/browser/webview/kernel/catalog":
                    return true;
            }
            return false;
        }
        if (session.getMethod() == NanoHTTPD.Method.POST) {
            switch (fileName) {
                case "/browser/repos":
                case "/browser/plugins":
                case "/browser/installLocal":
                case "/browser/open":
                case "/browser/cookieClear":
                case "/browser/catalog/refresh":
                case "/browser/debug/clear":
                case "/browser/settings":
                case "/browser/resolve":
                case "/browser/webview/forceStop":
                case "/browser/webview/rebuild":
                case "/browser/webview/drmProbe":
                case "/browser/webview/kernelProbe":
                case "/browser/webview/eval":
                    return true;
                case "/browser/webview/kernel/installLocal":
                case "/browser/webview/kernel/download":
                case "/browser/webview/kernel/downloadCancel":
                case "/browser/webview/kernel/delete":
                case "/browser/webview/kernel/activate":
                case "/browser/webview/kernel/clear":
                case "/browser/webview/restart":
                    return true;
            }
        }
        return false;
    }

    @Override
    public NanoHTTPD.Response doResponse(NanoHTTPD.IHTTPSession session, String fileName,
                                          Map<String, String> params, Map<String, String> files) {
        try {
            if (session.getMethod() == NanoHTTPD.Method.GET) {
                switch (fileName) {
                    case "/browser/menu":
                        return jsonResponse(pluginStore.getMergedMenu());
                    case "/browser/plugins":
                        return jsonResponse(handleGetPlugins());
                    case "/browser/repos":
                        return jsonResponse(messageJsonWith("ok", "ok", "list", pluginStore.listRepositories()));
                    case "/browser/catalog/status": {
                        CatalogManager cm = CatalogManager.getInstance();
                        cm.init(context);
                        return jsonResponse(cm.getStatus(context, params.get("pluginId"), params.get("groupId")).toString());
                    }
                    case "/browser/catalog/search":
                        return jsonResponse(handleCatalogSearch(params));
                    case "/browser/debug": {
                        long since = parseLong(params.get("since"), 0);
                        int limit = (int) parseLong(params.get("limit"), 200);
                        JSONObject out = new JSONObject();
                        out.put("now", DebugLogStore.getInstance().nextSince());
                        out.put("nextSince", DebugLogStore.getInstance().nextSince());
                        out.put("logs", DebugLogStore.getInstance().query(since, params.get("pluginId"), params.get("mode"), limit));
                        JSONObject active = new JSONObject();
                        try {
                            QuickJsRuntimeHost qh = QuickJsRuntimeHost.getCachedInstance();
                            if (qh != null) {
                                active.put("pluginId", qh.currentPluginId());
                                active.put("pickVideo", qh.getLastPickVideoSummary());
                            }
                        } catch (Exception ignored) { }
                        out.put("active", active);
                        return jsonResponse(out.toString());
                    }
                    case "/browser/debug/source":
                        return jsonResponse(handleDebugSource(params));
                    case "/browser/webview/kernel": {
                        JSONObject out = new JSONObject();
                        out.put("code", "ok");
                        out.put("msg", "ok");
                        out.put("kernel", WebViewKernel.state(context));
                        return jsonResponse(out.toString());
                    }
                    case "/browser/webview/kernel/catalog": {
                        JSONObject out = new JSONObject();
                        out.put("code", "ok");
                        out.put("msg", "ok");
                        out.put("items", WebViewKernel.listCatalog(context));
                        out.put("kernel", WebViewKernel.state(context));
                        return jsonResponse(out.toString());
                    }
                    case "/browser/settings":
                        return jsonResponse(handleGetSettings());
                    default:
                        return jsonResponse(errorJson("未知接口"));
                }
            }
            switch (fileName) {
                case "/browser/repos":
                    return jsonResponse(handleReposPost(params));
                case "/browser/plugins":
                    return jsonResponse(handlePluginsPost(params));
                case "/browser/installLocal":
                    return jsonResponse(handleInstallLocal(params, files));
                case "/browser/open":
                    return jsonResponse(handleOpen(params.get("name"), params.get("url"), params.get("autoNext"), params.get("pluginId"), params.get("itemId"), params.get("episodeId"), params.get("qualityId")));
                case "/browser/cookieClear":
                    return jsonResponse(handleClearCookie(params.get("url")));
                case "/browser/catalog/refresh":
                    return jsonResponse(handleCatalogRefresh(params));
                case "/browser/debug/clear":
                    DebugLogStore.getInstance().clear();
                    return jsonResponse(messageJson("ok", "日志已清理").toString());
                case "/browser/settings":
                    return jsonResponse(handlePostSettings(params));
                case "/browser/resolve":
                    return jsonResponse(handleResolve(params));
                case "/browser/webview/forceStop":
                    return jsonResponse(BrowserActivity.forceFinishActive()
                            ? messageJson("ok", "已强制结束 WebView").toString()
                            : errorJson("当前没有打开的网页视频页面").toString());
                case "/browser/webview/rebuild":
                    return jsonResponse(BrowserActivity.rebuildActiveWebView()
                            ? messageJson("ok", "已重建 WebView 并重新加载当前页面").toString()
                            : errorJson("当前没有打开的网页视频页面").toString());
                case "/browser/webview/eval": {
                    String js = params.get("js");
                    if (js == null || js.trim().isEmpty()) return jsonResponse(errorJson("缺少 js 参数").toString());
                    if (js.length() > 4000) return jsonResponse(errorJson("js 太长（上限 4000 字符）").toString());
                    return jsonResponse(BrowserActivity.evaluateActiveJs(js, 5000).toString());
                }
                case "/browser/webview/kernelProbe": {
                    JSONObject out = new JSONObject();
                    out.put("code", "ok");
                    out.put("msg", "检测完成");
                    out.put("kernel", KernelProbe.probe(context));
                    return jsonResponse(out.toString());
                }
                case "/browser/webview/drmProbe": {
                    JSONObject out = new JSONObject();
                    out.put("code", "ok");
                    out.put("msg", "检测完成");
                    out.put("device", DrmProbe.probeDeviceWidevine());
                    out.put("webview", BrowserActivity.probeWebViewDrm(6000));
                    return jsonResponse(out.toString());
                }
                case "/browser/webview/kernel/installLocal": {
                    JSONObject out = new JSONObject();
                    try {
                        String filePath = files != null ? files.get("file") : null;
                        if (filePath == null || filePath.trim().isEmpty()) {
                            DebugLogStore.getInstance().add("browser", "kernel", "install", "install-failed", "install-failed",
                                    "上传安装失败：未收到上传文件" + (params.get("name") == null ? "" : "（" + params.get("name") + "）"), "", "");
                            return jsonResponse(errorJson("请选择内核 APK 文件").toString());
                        }
                        String upName = params.get("name");
                        if (upName != null && !upName.trim().isEmpty()) {
                            DebugLogStore.getInstance().add("browser", "kernel", "install", "install-upload", "",
                                    "收到上传文件：" + upName.trim() + "（" + new File(filePath.trim()).length() / 1024 / 1024 + "MB）", "", "");
                        }
                        JSONObject item = WebViewKernel.installFromFile(context, new File(filePath.trim()), params.get("name"));
                        out.put("code", "ok");
                        out.put("msg", "内核已安装");
                        out.put("item", item);
                        out.put("kernel", WebViewKernel.state(context));
                        return jsonResponse(out.toString());
                    } catch (Exception e) {
                        return jsonResponse(errorJson(e.getMessage() == null ? "内核安装失败" : e.getMessage()).toString());
                    }
                }
                case "/browser/webview/kernel/download": {
                    JSONObject out = new JSONObject();
                    try {
                        String url = params.get("url");
                        if (url == null || url.trim().isEmpty()) return jsonResponse(errorJson("缺少内核下载地址").toString());
                        JSONObject item = WebViewKernel.downloadAndInstall(context, params.get("id"), url.trim(), params.get("name"));
                        out.put("code", "ok");
                        out.put("msg", "内核已下载并安装");
                        out.put("item", item);
                        out.put("kernel", WebViewKernel.state(context));
                        return jsonResponse(out.toString());
                    } catch (Exception e) {
                        return jsonResponse(errorJson(e.getMessage() == null ? "内核下载失败" : e.getMessage()).toString());
                    }
                }
                case "/browser/webview/kernel/downloadCancel": {
                    JSONObject out = new JSONObject();
                    if (WebViewKernel.cancelDownload()) {
                        out.put("code", "ok");
                        out.put("msg", "已请求取消下载，正在中断");
                    } else {
                        return jsonResponse(errorJson("当前没有正在进行的内核下载").toString());
                    }
                    out.put("kernel", WebViewKernel.state(context));
                    return jsonResponse(out.toString());
                }
                case "/browser/webview/kernel/delete": {
                    JSONObject out = new JSONObject();
                    try {
                        String id = params.get("id");
                        if (id == null || id.trim().isEmpty()) return jsonResponse(errorJson("缺少内核 ID").toString());
                        WebViewKernel.deleteKernel(context, id.trim());
                        out.put("code", "ok");
                        out.put("msg", "内核已卸载");
                        out.put("kernel", WebViewKernel.state(context));
                        return jsonResponse(out.toString());
                    } catch (Exception e) {
                        return jsonResponse(errorJson(e.getMessage() == null ? "卸载内核失败" : e.getMessage()).toString());
                    }
                }
                case "/browser/webview/kernel/activate": {
                    JSONObject out = new JSONObject();
                    try {
                        String id = params.get("id");
                        if (id == null || id.trim().isEmpty()) return jsonResponse(errorJson("缺少内核 ID").toString());
                        WebViewKernel.activate(context, id.trim());
                        out.put("code", "ok");
                        out.put("msg", "已选中内核，重启应用后生效");
                        out.put("kernel", WebViewKernel.state(context));
                        return jsonResponse(out.toString());
                    } catch (Exception e) {
                        return jsonResponse(errorJson(e.getMessage() == null ? "选择内核失败" : e.getMessage()).toString());
                    }
                }
                case "/browser/webview/kernel/clear": {
                    WebViewKernel.clearActive(context);
                    JSONObject out = messageJson("ok", "已恢复使用系统 WebView（重启应用后生效）");
                    out.put("kernel", WebViewKernel.state(context));
                    return jsonResponse(out.toString());
                }
                case "/browser/webview/restart": {
                    JSONObject out = messageJson("ok", "应用正在重启");
                    new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                        @Override public void run() { WebViewKernel.restartApp(context); }
                    }, 300);
                    return jsonResponse(out.toString());
                }
                default:
                    return jsonResponse(errorJson("未知接口"));
            }
        } catch (Exception e) {
            Log.e(TAG, "处理浏览器接口出错: " + fileName, e);
            return jsonResponse(errorJson("服务器内部错误：" + shorten(e.getMessage())));
        }
    }

    // ------------------------------------------------------------ 插件管理接口

    private String handleGetPlugins() throws JSONException {
        JSONObject out = new JSONObject();
        out.put("code", 0);
        out.put("installed", pluginStore.listInstalledPlugins());
        out.put("repos", pluginStore.getCatalog());
        out.put("menu", pluginStore.getMergedMenu());
        return out.toString();
    }

    private static JSONObject messageJsonWith(String code, String msg, String key, Object value) throws JSONException {
        JSONObject out = new JSONObject();
        out.put("code", code);
        out.put("msg", msg);
        out.put(key, value);
        return out;
    }

    private String handleReposPost(Map<String, String> params) throws JSONException {
        String action = params.get("action") == null ? "" : params.get("action").trim();
        try {
            if ("add".equals(action)) {
                JSONObject repo = pluginStore.addRepository(params.get("url"), params.get("name"));
                JSONObject out = messageJson("ok", "仓库已添加");
                out.put("repo", repo);
                return out.toString();
            }
            if ("remove".equals(action)) {
                boolean ok = pluginStore.removeRepository(params.get("id"));
                return ok ? messageJson("ok", "仓库已移除").toString() : errorJson("仓库不存在").toString();
            }
            if ("refresh".equals(action)) {
                pluginStore.refreshRepository(params.get("id"));
                return messageJson("ok", "仓库已刷新").toString();
            }
            return errorJson("未知操作").toString();
        } catch (Exception e) {
            Log.w(TAG, "仓库操作失败: " + action, e);
            return errorJson(e.getMessage() == null ? "操作失败" : e.getMessage()).toString();
        }
    }

    private String handlePluginsPost(Map<String, String> params) throws JSONException {
        String action = params.get("action") == null ? "" : params.get("action").trim();
        try {
            if ("install".equals(action)) {
                boolean sw = "true".equalsIgnoreCase(params.get("switchSource"));
                JSONObject p = pluginStore.installFromRepo(params.get("repoId"), params.get("id"), sw);
                QuickJsRuntimeHost.getInstance(context).invalidatePlugin(params.get("id"));
                JSONObject out = messageJson("ok", "插件已安装");
                out.put("plugin", p);
                return out.toString();
            }
            if ("update".equals(action)) {
                JSONObject p = pluginStore.updatePlugin(params.get("id"));
                QuickJsRuntimeHost.getInstance(context).invalidatePlugin(params.get("id"));
                JSONObject out = messageJson("ok", "插件已更新");
                out.put("plugin", p);
                return out.toString();
            }
            if ("uninstall".equals(action)) {
                boolean del = "true".equalsIgnoreCase(params.get("deleteData"));
                boolean ok = pluginStore.uninstallPlugin(params.get("id"), del);
                if (ok) QuickJsRuntimeHost.getInstance(context).invalidatePlugin(params.get("id"));
                return ok ? messageJson("ok", "插件已卸载").toString() : errorJson("插件未安装").toString();
            }
            if ("toggle".equals(action)) {
                boolean en = !"false".equalsIgnoreCase(params.get("enable"));
                boolean ok = pluginStore.setEnabled(params.get("id"), en);
                if (ok) QuickJsRuntimeHost.getInstance(context).invalidatePlugin(params.get("id"));
                return ok ? messageJson("ok", en ? "已启用" : "已停用").toString() : errorJson("插件未安装").toString();
            }
            if ("reorder".equals(action)) {
                String raw = params.get("ids");
                JSONArray ids = new JSONArray();
                if (raw != null && !raw.trim().isEmpty()) {
                    if (raw.trim().startsWith("[")) {
                        ids = new JSONArray(raw);
                    } else {
                        for (String k : raw.split(",")) if (!k.trim().isEmpty()) ids.put(k.trim());
                    }
                }
                boolean ok = pluginStore.reorderPlugins(ids);
                return ok ? messageJson("ok", "顺序已保存").toString() : errorJson("排序失败").toString();
            }
            if ("checkUpdates".equals(action)) {
                // 先刷新所有仓库快照（失败保留旧快照并记录 lastError），再比对版本
                JSONArray repos = pluginStore.listRepositories();
                for (int i = 0; i < repos.length(); i++) {
                    JSONObject r = repos.optJSONObject(i);
                    if (r == null) continue;
                    String rid = r.optString("id", "");
                    if (rid.isEmpty()) continue;
                    try { pluginStore.refreshRepository(rid); } catch (Exception ignored) { }
                }
                JSONArray updates = new JSONArray();
                JSONArray installed = pluginStore.listInstalledPlugins();
                JSONArray catalog = pluginStore.getCatalog();
                for (int i = 0; i < installed.length(); i++) {
                    JSONObject p = installed.optJSONObject(i);
                    if (p == null) continue;
                    String id = p.optString("id", "");
                    String repoId = p.optString("repositoryId", "");
                    if ("local".equals(repoId)) continue;
                    for (int r = 0; r < catalog.length(); r++) {
                        JSONObject repo = catalog.optJSONObject(r);
                        if (repo == null || !repoId.equals(repo.optString("id", ""))) continue;
                        JSONArray ps = repo.optJSONArray("plugins");
                        if (ps == null) continue;
                        for (int j = 0; j < ps.length(); j++) {
                            JSONObject ep = ps.optJSONObject(j);
                            if (ep == null || !id.equals(ep.optString("id", ""))) continue;
                            if (PluginStore.compareVersions(ep.optString("version", ""), p.optString("version", "")) > 0) {
                                JSONObject u = new JSONObject();
                                u.put("id", id);
                                u.put("name", p.optString("name", id));
                                u.put("installedVersion", p.optString("version", ""));
                                u.put("version", ep.optString("version", ""));
                                updates.put(u);
                            }
                        }
                    }
                }
                JSONObject out = messageJson("ok", updates.length() == 0 ? "所有插件已是最新" : ("发现 " + updates.length() + " 个可更新插件"));
                out.put("updates", updates);
                return out.toString();
            }
            if ("clearData".equals(action)) {
                boolean cleared = pluginStore.clearUserdata(params.get("id"));
                if (cleared) QuickJsRuntimeHost.getInstance(context).invalidatePlugin(params.get("id"));
                return cleared ? messageJson("ok", "插件数据已清除").toString() : errorJson("插件标识非法").toString();
            }
            return errorJson("未知操作").toString();
        } catch (Exception e) {
            Log.w(TAG, "插件操作失败: " + action, e);
            return errorJson(e.getMessage() == null ? "操作失败" : e.getMessage()).toString();
        }
    }

    private String handleInstallLocal(Map<String, String> params, Map<String, String> files) throws JSONException {
        try {
            String url = params.get("url");
            if (url != null && !url.trim().isEmpty()) {
                JSONObject p = pluginStore.installFromManifestUrl(url.trim());
                QuickJsRuntimeHost.getInstance(context).invalidatePlugin(p.optString("id", ""));
                JSONObject out = messageJson("ok", "插件已安装");
                out.put("plugin", p);
                return out.toString();
            }
            String filePath = files != null ? files.get("file") : null;
            if (filePath == null || filePath.trim().isEmpty()) {
                return errorJson("请选择插件 zip 文件或填写单插件清单 URL").toString();
            }
            JSONObject p = pluginStore.installFromZip(new File(filePath));
            QuickJsRuntimeHost.getInstance(context).invalidatePlugin(p.optString("id", ""));
            JSONObject out = messageJson("ok", "插件已安装");
            out.put("plugin", p);
            return out.toString();
        } catch (Exception e) {
            Log.w(TAG, "本地安装插件失败", e);
            return errorJson(e.getMessage() == null ? "安装失败" : e.getMessage()).toString();
        }
    }

    private String handleGetSettings() throws JSONException {
        String mode = context.getSharedPreferences("browser_settings", Context.MODE_PRIVATE).getString("ua_mode", "mobile");
        if (!"pc".equals(mode)) mode = "mobile";
        JSONObject out = new JSONObject();
        out.put("code", "ok");
        out.put("uaMode", mode);
        return out.toString();
    }

    private String handlePostSettings(Map<String, String> params) throws JSONException {
        String mode = params.get("uaMode");
        if (!"pc".equals(mode) && !"mobile".equals(mode)) return errorJson("无效的 UA 设置").toString();
        context.getSharedPreferences("browser_settings", Context.MODE_PRIVATE).edit().putString("ua_mode", mode).apply();
        // 通知正在运行的浏览器页面立即应用新 UA（重载当前页）
        try { com.android.tvremoteime.browser.BrowserActivity.updateUaMode(mode); } catch (Throwable ignored) { }
        JSONObject out = messageJson("ok", "UA 设置已保存并立即生效");
        out.put("uaMode", mode);
        return out.toString();
    }

    private String handleOpen(String name, String url, String autoNext, String pluginId,
                              String itemId, String episodeId, String qualityId) throws JSONException {
        String u = url == null ? "" : url.trim();
        String uerr = validateUrl(u);
        if (uerr != null) {
            return errorJson(uerr).toString();
        }
        String n = name == null ? "" : name.trim();
        if (n.length() > NAME_MAX_LEN) n = n.substring(0, NAME_MAX_LEN);
        boolean next = autoNext == null || !"false".equalsIgnoreCase(autoNext.trim());
        String pid = pluginId == null ? "" : pluginId.trim();
        // 插件声明 resolve 且传入条目引用时，先解析成媒体描述（page / stream），失败则回退网页地址
        JSONObject resolved = null;
        if (!pid.isEmpty() && isResolvePlugin(pid) && itemId != null && !itemId.trim().isEmpty()) {
            resolved = resolveSync(pid, "open", name, url, itemId.trim(), episodeId, qualityId);
        }
        if (resolved != null) {
            JSONObject target = resolved.optJSONObject("target");
            if (target != null && "stream".equals(target.optString("type", ""))) {
                String su = target.optString("url", "").trim();
                String serr = validateStreamUrl(su);
                if (serr != null) return errorJson(serr).toString();
                String surl = resolved.optString("url", u);
                String stitle = resolved.optString("title", n);
                String[] epUrls = null;
                String[] epNames = null;
                JSONArray eps = resolved.optJSONArray("episodes");
                if (eps != null && eps.length() > 1) {
                    java.util.List<String> ul = new java.util.ArrayList<>();
                    java.util.List<String> nl = new java.util.ArrayList<>();
                    for (int i = 0; i < eps.length() && i < 200; i++) {
                        JSONObject ep = eps.optJSONObject(i);
                        if (ep == null) continue;
                        String eu = ep.optString("url", "");
                        String en = ep.optString("name", "");
                        if (validateUrl(eu) != null) continue;
                        ul.add(eu);
                        nl.add(en);
                        if (eu.equals(su) && surl.isEmpty()) surl = u;
                    }
                    if (!ul.isEmpty()) {
                        epUrls = ul.toArray(new String[0]);
                        epNames = nl.toArray(new String[0]);
                    }
                }
                int epIndex = Math.max(0, resolved.optInt("currentEpisode", 0));
                try {
                    com.android.tvremoteime.VideoPlayHelper.playUrl(context, su, epIndex, false, true,
                            stitle.isEmpty() ? n : stitle, epUrls, epNames);
                    JSONObject out = messageJson("ok", "已打开直链播放");
                    out.put("mode", "stream");
                    return out.toString();
                } catch (Exception e) {
                    Log.w(TAG, "直链播放失败，回退网页：", e);
                }
            } else if (target != null && "page".equals(target.optString("type", ""))) {
                String pu = target.optString("url", "").trim();
                if (validateUrl(pu) == null) u = pu;
            }
        }
        try {
            Intent intent = new Intent();
            intent.setClassName(context, "com.android.tvremoteime.browser.BrowserActivity");
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            intent.putExtra("name", n);
            intent.putExtra("url", u);
            intent.putExtra("autoNext", next);
            if (!pid.isEmpty()) {
                intent.putExtra("pluginId", pid);
                if (resolved != null) intent.putExtra("resolved", resolved.toString());
                if (itemId != null && !itemId.trim().isEmpty()) intent.putExtra("itemId", itemId.trim());
                if (episodeId != null) intent.putExtra("episodeId", episodeId);
                if (qualityId != null) intent.putExtra("qualityId", qualityId);
            }
            context.startActivity(intent);
            return messageJson("ok", "已打开").toString();
        } catch (Exception e) {
            Log.e(TAG, "拉起网页视频页面失败", e);
            return errorJson("无法打开网页视频页面：" + shorten(e.getMessage())).toString();
        }
    }

    /** 校验插件 resolve 返回的直链：只允许 http/https。 */
    private static String validateStreamUrl(String url) {
        if (url == null || url.trim().isEmpty()) return "直链为空";
        if (url.length() > URL_MAX_LEN) return "直链过长";
        String lower = url.toLowerCase(java.util.Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return "直链仅支持 http/https";
        try { new URL(url); } catch (Exception e) { return "直链格式不正确"; }
        return null;
    }

    private boolean isResolvePlugin(String pluginId) {
        try {
            JSONObject m = pluginStore.getManifest(pluginId);
            JSONArray caps = m == null ? null : m.optJSONArray("capabilities");
            if (caps == null) return false;
            for (int i = 0; i < caps.length(); i++) {
                if ("resolve".equals(caps.optString(i))) return true;
            }
        } catch (Exception ignored) { }
        return false;
    }

    /** /browser/resolve：解析条目为媒体描述（供前端预览或直接播放），不启动播放。 */
    private String handleResolve(final Map<String, String> params) throws JSONException {
        final String pid = params.get("pluginId") == null ? "" : params.get("pluginId").trim();
        final String itemId = params.get("itemId") == null ? "" : params.get("itemId").trim();
        final String name = params.get("name") == null ? "" : params.get("name").trim();
        final String url = params.get("url") == null ? "" : params.get("url").trim();
        if (pid.isEmpty() || itemId.isEmpty()) return errorJson("缺少插件或条目标识").toString();
        if (!isResolvePlugin(pid)) return errorJson("该插件未声明 resolve 能力").toString();
        final QuickJsRuntimeHost qh = QuickJsRuntimeHost.getInstance(context);
        final String args = resolveArgs(name, url, itemId, params.get("episodeId"), params.get("qualityId"));
        if (args == null) return errorJson("resolve 参数不合法").toString();
        final JSONObject holder = new JSONObject();
        JSONObject env = new JSONObject();
        env.put("pageUrl", url);
        env.put("host", hostOfUrl(url));
        qh.callExport(pid, "resolve", "[" + args + "]", "catalog", "resolve", "", "{}", 15000,
                new QuickJsRuntimeHost.Callback() {
                    @Override public void onResult(boolean ok, String payloadJson, String code, String message, String stack) {
                        synchronized (holder) {
                            try {
                                if (!ok) {
                                    holder.put("code", "error");
                                    holder.put("msg", message == null ? "resolve 失败" : message);
                                } else {
                                    JSONObject r = normalizeResolved(payloadJson);
                                    if (r == null) {
                                        holder.put("code", "error");
                                        holder.put("msg", "resolve 返回无效：" + shorten(payloadJson == null ? "" : payloadJson));
                                    } else {
                                        JSONObject out = new JSONObject();
                                        out.put("code", "ok");
                                        out.put("resolved", r);
                                        holder.put("result", out);
                                    }
                                }
                            } catch (Exception e) {
                                try {
                                    holder.put("code", "error");
                                    holder.put("msg", "resolve 解析失败");
                                } catch (JSONException ignored) { }
                            }
                            holder.notifyAll();
                        }
                    }
                });
        synchronized (holder) {
            long deadline = System.currentTimeMillis() + 16000;
            while (!holder.has("result") && !holder.has("code")) {
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) break;
                try { holder.wait(remain); } catch (InterruptedException e) { break; }
            }
            if (holder.has("result")) return holder.optJSONObject("result").toString();
            if (holder.has("code")) return errorJson(holder.optString("msg", "resolve 失败")).toString();
        }
        return errorJson("resolve 超时").toString();
    }

    /** 同步调用 resolve，供 handleOpen 使用（独立于请求线程）。 */
    private JSONObject resolveSync(final String pid, final String action, final String name, final String url,
                                   final String itemId, final String episodeId, final String qualityId) {
        final QuickJsRuntimeHost qh = QuickJsRuntimeHost.getInstance(context);
        final String args = resolveArgs(name, url, itemId, episodeId, qualityId);
        if (args == null) return null;
        final JSONObject holder = new JSONObject();
        qh.callExport(pid, "resolve", "[" + args + "]", "catalog", "resolve", "", "{}", 12000,
                new QuickJsRuntimeHost.Callback() {
                    @Override public void onResult(boolean ok, String payloadJson, String code, String message, String stack) {
                        synchronized (holder) {
                            try {
                                if (ok) {
                                    JSONObject r = normalizeResolved(payloadJson);
                                    if (r != null) holder.put("result", r);
                                }
                            } catch (Exception ignored) { }
                            holder.notifyAll();
                        }
                    }
                });
        synchronized (holder) {
            long deadline = System.currentTimeMillis() + 13000;
            while (!holder.has("result")) {
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) break;
                try { holder.wait(remain); } catch (InterruptedException e) { break; }
            }
            return holder.optJSONObject("result");
        }
    }

    private static String resolveArgs(String name, String url, String itemId, String episodeId, String qualityId) {
        try {
            JSONObject item = new JSONObject();
            item.put("id", itemId == null ? "" : itemId.trim());
            item.put("name", name == null ? "" : name.trim());
            item.put("url", url == null ? "" : url.trim());
            JSONObject opts = new JSONObject();
            if (episodeId != null && !episodeId.isEmpty()) opts.put("episodeId", episodeId);
            if (qualityId != null && !qualityId.isEmpty()) opts.put("qualityId", qualityId);
            return item.toString() + "," + opts.toString();
        } catch (JSONException e) { return null; }
    }

    private static String hostOfUrl(String url) {
        try { return new URL(url).getHost(); } catch (Exception e) { return ""; }
    }

    /** 校验并规范化插件 resolve 返回的媒体描述（target.type 仅允许 page/stream）。 */
    private static JSONObject normalizeResolved(String payloadJson) {
        if (payloadJson == null || payloadJson.trim().isEmpty() || payloadJson.trim().length() > 64 * 1024) return null;
        try {
            Object v = new org.json.JSONTokener(payloadJson).nextValue();
            if (!(v instanceof JSONObject)) return null;
            JSONObject r = (JSONObject) v;
            JSONObject target = r.optJSONObject("target");
            if (target == null) return null;
            String type = target.optString("type", "");
            if (!"page".equals(type) && !"stream".equals(type)) return null;
            JSONObject out = new JSONObject();
            out.put("title", r.optString("title", ""));
            JSONObject t = new JSONObject();
            String tu = target.optString("url", "").trim();
            if (tu.length() > URL_MAX_LEN || validateUrl(tu) != null) return null;
            t.put("type", type);
            t.put("url", tu);
            String proto = target.optString("protocol", "");
            if (proto.length() <= 16) t.put("protocol", proto);
            t.put("live", target.optBoolean("live", false));
            out.put("target", t);
            JSONArray episodes = r.optJSONArray("episodes");
            if (episodes != null) {
                JSONArray cleanEps = new JSONArray();
                for (int i = 0; i < episodes.length() && i < 200; i++) {
                    JSONObject ep = episodes.optJSONObject(i);
                    if (ep == null) continue;
                    String eu = ep.optString("url", "").trim();
                    String en = ep.optString("name", "").trim();
                    if (en.isEmpty() || en.length() > 64 || validateUrl(eu) != null) continue;
                    JSONObject ce = new JSONObject();
                    ce.put("name", en);
                    ce.put("url", eu);
                    if (ep.has("id")) ce.put("id", ep.optString("id", ""));
                    cleanEps.put(ce);
                }
                out.put("episodes", cleanEps);
            }
            JSONArray qualityArr = r.optJSONArray("qualities");
            if (qualityArr != null) {
                JSONArray cleanQ = new JSONArray();
                for (int i = 0; i < qualityArr.length() && i < 50; i++) {
                    JSONObject q = qualityArr.optJSONObject(i);
                    if (q == null) continue;
                    String qn = q.optString("name", "").trim();
                    String qu = q.optString("url", "").trim();
                    if (qn.isEmpty() || qn.length() > 64 || validateUrl(qu) != null) continue;
                    JSONObject cq = new JSONObject();
                    cq.put("name", qn);
                    cq.put("url", qu);
                    if (q.has("id")) cq.put("id", q.optString("id", ""));
                    cleanQ.put(cq);
                }
                out.put("qualities", cleanQ);
            }
            out.put("currentEpisode", Math.max(0, r.optInt("currentEpisode", 0)));
            out.put("currentQuality", Math.max(0, r.optInt("currentQuality", 0)));
            return out;
        } catch (Exception e) { return null; }
    }

    private static long parseLong(String s, long def) {
        try { return s == null ? def : Long.parseLong(s.trim()); } catch (Exception e) { return def; }
    }

    private String handleCatalogSearch(Map<String, String> params) throws Exception {
        final String pluginId = params.get("pluginId") == null ? "" : params.get("pluginId").trim();
        final String groupId = params.get("groupId") == null ? "" : params.get("groupId").trim();
        String wd = params.get("wd");
        if (wd == null) wd = params.get("keyword");
        final String keyword = wd == null ? "" : wd.trim();
        if (pluginId.isEmpty() || groupId.isEmpty()) return errorJson("缺少插件或分组标识").toString();
        if (keyword.isEmpty()) return errorJson("请输入搜索关键词").toString();
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        final JSONObject[] result = new JSONObject[1];
        CatalogManager.getInstance().init(context);
        CatalogManager.getInstance().search(context, pluginId, groupId, keyword, new QuickJsRuntimeHost.Callback() {
            @Override public void onResult(boolean ok, String payloadJson, String code, String message, String stack) {
                try {
                    result[0] = new JSONObject(payloadJson == null ? "{}" : payloadJson);
                } catch (Exception e) {
                    try { result[0] = errorJson(message == null ? "搜索失败" : message); } catch (Exception ignored) { }
                }
                latch.countDown();
            }
        });
        latch.await(30, java.util.concurrent.TimeUnit.SECONDS);
        if (result[0] == null) return errorJson("搜索超时").toString();
        return result[0].toString();
    }

    private String handleCatalogRefresh(Map<String, String> params) throws Exception {
        final String pluginId = params.get("pluginId") == null ? "" : params.get("pluginId").trim();
        final String groupId = params.get("groupId") == null ? "" : params.get("groupId").trim();
        final boolean force = "true".equalsIgnoreCase(params.get("force"));
        if (pluginId.isEmpty() || groupId.isEmpty()) return errorJson("缺少插件或分组标识").toString();
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        final JSONObject[] result = new JSONObject[1];
        CatalogManager.getInstance().init(context);
        CatalogManager.getInstance().refresh(context, pluginId, groupId, force, new QuickJsRuntimeHost.Callback() {
            @Override public void onResult(boolean ok, String payloadJson, String code, String message, String stack) {
                try {
                    result[0] = new JSONObject(payloadJson == null ? "{}" : payloadJson);
                } catch (Exception e) {
                    try { result[0] = errorJson(message == null ? "刷新失败" : message); } catch (Exception ignored) { }
                }
                latch.countDown();
            }
        });
        latch.await(30, java.util.concurrent.TimeUnit.SECONDS);
        if (result[0] == null) return errorJson("刷新超时").toString();
        return result[0].toString();
    }

    private String handleDebugSource(Map<String, String> params) throws Exception {
        String pluginId = params.get("pluginId") == null ? "" : params.get("pluginId").trim();
        if (!pluginId.matches("^[a-z0-9][a-z0-9._-]{0,63}$")) return errorJson("插件标识非法").toString();
        JSONObject manifest = pluginStore.getManifest(pluginId);
        JSONObject out = new JSONObject();
        String file = params.get("file");
        if (file != null && !file.trim().isEmpty()) {
            String rel = file.trim().replace('\\', '/');
            if (!(rel.endsWith(".js") || rel.endsWith(".mjs")) || rel.contains("..") || rel.startsWith("/")) {
                return errorJson("仅允许读取插件包内 .js/.mjs 模块").toString();
            }
            java.io.File f = pluginStore.getPluginFile(pluginId, rel);
            if (f == null || !f.exists()) return errorJson("模块不存在").toString();
            String src = readText(f);
            String sha = sha256(src.getBytes("UTF-8"));
            out.put("file", rel);
            out.put("source", src);
            out.put("version", manifest.optString("version", ""));
            out.put("sha256", sha);
            String expect = params.get("sha256");
            out.put("matches", expect == null || expect.isEmpty() || expect.equalsIgnoreCase(sha));
            return out.toString();
        }
        String module = params.get("module");
        if (module == null || module.trim().isEmpty()) return errorJson("缺少 file 或 module 参数").toString();
        String norm = PluginStore.normalizeRemoteUrl(module.trim());
        JSONArray remotes = manifest.optJSONArray("remoteModules");
        boolean declared = false;
        if (remotes != null) {
            for (int i = 0; i < remotes.length(); i++) {
                JSONObject rm = remotes.optJSONObject(i);
                if (rm != null) {
                    try { if (norm.equals(PluginStore.normalizeRemoteUrl(rm.optString("url", "")))) { declared = true; break; } }
                    catch (Exception ignored) { }
                }
            }
        }
        if (!declared) return errorJson("远程模块未声明").toString();
        java.io.File cache = new java.io.File(pluginStore.getRemoteCacheDir(pluginId), sha256(norm.getBytes("UTF-8")) + ".js");
        if (!cache.exists()) return errorJson("远程模块未缓存").toString();
        String src = readText(cache);
        String sha = sha256(src.getBytes("UTF-8"));
        out.put("module", norm);
        out.put("source", src);
        out.put("version", manifest.optString("version", ""));
        out.put("sha256", sha);
        out.put("remote", true);
        String expect = params.get("sha256");
        out.put("matches", expect == null || expect.isEmpty() || expect.equalsIgnoreCase(sha));
        return out.toString();
    }

    private static String readText(java.io.File f) throws Exception {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        java.io.FileInputStream in = new java.io.FileInputStream(f);
        try {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), "UTF-8");
        } finally { try { in.close(); } catch (Exception ignored) { } }
    }

    private static String sha256(byte[] data) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        byte[] d = md.digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    // ------------------------------------------------------------ Cookie 同步

    private String handleClearCookie(String url) throws JSONException {
        String u = url == null ? "" : url.trim();
        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        if (u.isEmpty()) {
            // 留空表示清除全部登录态（WebView 全部 Cookie）
            cm.removeAllCookies(null);
            cm.flush();
            return messageJson("ok", "已清除全部登录态").toString();
        }
        // 以下按域名清理
        String uerr = validateUrl(u);
        if (uerr != null) {
            return errorJson(uerr).toString();
        }
        String origin = originOf(u);
        if (origin == null) {
            return errorJson("无法解析网址").toString();
        }
        cm.setAcceptCookie(true);
        String host = Uri.parse(origin).getHost();
        String existing = cm.getCookie(origin);
        int removed = 0;
        if (existing != null && !existing.isEmpty()) {
            for (String raw : existing.split(";")) {
                String part = raw.trim();
                int eq = part.indexOf('=');
                if (eq > 0) {
                    String key = part.substring(0, eq).trim();
                    if (!key.isEmpty()) {
                        // 仅 Max-Age=0 删不掉带 Domain 属性的 Cookie，需按域分别清除
                        cm.setCookie(origin, key + "=; Max-Age=0");
                        cm.setCookie(origin, key + "=; Max-Age=0; Path=/");
                        if (host != null && !host.isEmpty()) {
                            cm.setCookie(origin, key + "=; Max-Age=0; Path=/; Domain=" + host);
                            if (!host.startsWith(".")) {
                                cm.setCookie(origin, key + "=; Max-Age=0; Path=/; Domain=." + host);
                            }
                        }
                        removed++;
                    }
                }
            }
        }
        cm.flush();
        return messageJson("ok", "已清除登录态（" + removed + " 条 Cookie，域名 " + origin + "）").toString();
    }

    // ------------------------------------------------------------ 工具方法

    private static String validateUrl(String url) {
        if (url == null || url.trim().isEmpty()) {
            return "网址不能为空";
        }
        if (url.length() > URL_MAX_LEN) {
            return "网址过长（超过 " + URL_MAX_LEN + " 字符）";
        }
        String lower = url.toLowerCase();
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return "仅支持 http:// 或 https:// 开头的网址";
        }
        try {
            URL u = new URL(url);
            String host = u.getHost();
            if (host == null || host.trim().isEmpty()) {
                return "网址缺少主机名";
            }
        } catch (Exception e) {
            return "网址格式不正确";
        }
        return null;
    }

    private static String validateName(String name) {
        if (name == null || name.trim().isEmpty()) {
            return "频道名称不能为空";
        }
        if (name.length() > NAME_MAX_LEN) {
            return "频道名称过长（超过 " + NAME_MAX_LEN + " 字符）";
        }
        return null;
    }

    private static String originOf(String url) {
        try {
            URI uri = new URI(url);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null) {
                return null;
            }
            int port = uri.getPort();
            return scheme + "://" + host + (port > 0 ? ":" + port : "");
        } catch (Exception e) {
            return null;
        }
    }

    private static String readFileAsString(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), "UTF-8");
        }
    }

    private static String shorten(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > 120 ? s.substring(0, 120) + "…" : s;
    }

    private static NanoHTTPD.Response jsonResponse(JSONObject obj) {
        return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK,
                "application/json; charset=utf-8", obj.toString());
    }

    private static NanoHTTPD.Response jsonResponse(String text) {
        return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK,
                "application/json; charset=utf-8", text);
    }

    private static JSONObject messageJson(String code, String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("code", code);
            o.put("msg", msg);
        } catch (JSONException ignored) { }
        return o;
    }

    private static JSONObject errorJson(String msg) {
        return messageJson("error", msg);
    }
}
