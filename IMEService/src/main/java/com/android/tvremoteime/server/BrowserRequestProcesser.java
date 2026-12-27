package com.android.tvremoteime.server;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.util.Log;
import android.webkit.CookieManager;

import com.android.tvremoteime.R;
import com.android.tvremoteime.browser.PluginStore;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.util.Map;

import fi.iki.elonen.NanoHTTPD;

/**
 * Web 端「网页视频」功能的后端接口：
 * - GET  /browser/menu                 读取频道菜单（不存在时用内置 R.raw.browser_channels 种子化）
 * - POST /browser/menu {menu}          保存频道菜单（整体替换，JSON 校验 + 原子写）
 * - POST /browser/open {name,url,autoNext}  拉起电视端 BrowserActivity 打开网页
 * - POST /browser/cookie {url,cookie}  把 Cookie 写入 WebView CookieManager（立即 flush）
 * - POST /browser/cookieClear {url}    清除该域登录态（Cookie + WebView 缓存数据）
 */
public class BrowserRequestProcesser implements RequestProcesser {

    private static final String TAG = "BrowserRequestProcesser";

    /** 菜单请求体总大小上限（字节）。 */
    private static final int MENU_MAX_BYTES = 4 * 1024 * 1024;
    private static final int URL_MAX_LEN = 2048;
    private static final int NAME_MAX_LEN = 100;
    private static final int JS_MAX_LEN = 16 * 1024;
    private static final int SELECTOR_MAX_LEN = 256;
    private static final int CHANNEL_MAX = 3000;
    private static final int COOKIE_MAX_LEN = 16 * 1024;

    private final Context context;
    private final File menuFile;
    private final PluginStore pluginStore;

    public BrowserRequestProcesser(Context context) {
        this.context = context;
        this.menuFile = new File(context.getFilesDir(), "browser_menu.json");
        this.pluginStore = new PluginStore(context);
    }

    @Override
    public boolean isRequest(NanoHTTPD.IHTTPSession session, String fileName) {
        if (session.getMethod() == NanoHTTPD.Method.GET) {
            switch (fileName) {
                case "/browser/menu":
                case "/browser/plugins":
                case "/browser/repos":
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
                case "/browser/cookie":
                case "/browser/cookieClear":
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
                    return jsonResponse(handleOpen(params.get("name"), params.get("url"), params.get("autoNext"), params.get("pluginId")));
                case "/browser/cookie":
                    return jsonResponse(handleSetCookie(params.get("url"), params.get("cookie")));
                case "/browser/cookieClear":
                    return jsonResponse(handleClearCookie(params.get("url")));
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
                JSONObject out = messageJson("ok", "插件已安装");
                out.put("plugin", p);
                return out.toString();
            }
            if ("update".equals(action)) {
                JSONObject p = pluginStore.updatePlugin(params.get("id"));
                JSONObject out = messageJson("ok", "插件已更新");
                out.put("plugin", p);
                return out.toString();
            }
            if ("uninstall".equals(action)) {
                boolean del = "true".equalsIgnoreCase(params.get("deleteData"));
                boolean ok = pluginStore.uninstallPlugin(params.get("id"), del);
                return ok ? messageJson("ok", "插件已卸载").toString() : errorJson("插件未安装").toString();
            }
            if ("toggle".equals(action)) {
                boolean en = !"false".equalsIgnoreCase(params.get("enable"));
                boolean ok = pluginStore.setEnabled(params.get("id"), en);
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
                pluginStore.clearUserdata(params.get("id"));
                return messageJson("ok", "插件数据已清除").toString();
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
                JSONObject out = messageJson("ok", "插件已安装");
                out.put("plugin", p);
                return out.toString();
            }
            String filePath = files != null ? files.get("file") : null;
            if (filePath == null || filePath.trim().isEmpty()) {
                return errorJson("请选择插件 zip 文件或填写单插件清单 URL").toString();
            }
            JSONObject p = pluginStore.installFromZip(new File(filePath));
            JSONObject out = messageJson("ok", "插件已安装");
            out.put("plugin", p);
            return out.toString();
        } catch (Exception e) {
            Log.w(TAG, "本地安装插件失败", e);
            return errorJson(e.getMessage() == null ? "安装失败" : e.getMessage()).toString();
        }
    }

    // ------------------------------------------------------------ 菜单读写

    private String handleGetMenu() throws JSONException {
        synchronized (this) {
            JSONObject cached = loadMenuFile();
            if (cached != null) {
                return cached.toString();
            }
            // 首次：从内置资源种子化（tv.json 原始只有 data，服务端补齐 version/updated）
            JSONObject seeded = loadSeedMenu();
            if (seeded == null) {
                return errorJson("内置频道数据读取失败").toString();
            }
            if (!saveMenuFile(seeded)) {
                Log.e(TAG, "写入内置频道种子失败");
            }
            return seeded.toString();
        }
    }

    private String handleSaveMenu(String menuJson) throws JSONException {
        if (menuJson == null || menuJson.trim().isEmpty()) {
            return errorJson("菜单内容为空").toString();
        }
        if (menuJson.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MENU_MAX_BYTES) {
            return errorJson("菜单内容过大（超过 4MB 上限）").toString();
        }
        JSONObject root;
        try {
            root = new JSONObject(menuJson);
        } catch (JSONException e) {
            return errorJson("菜单不是合法的 JSON").toString();
        }
        JSONArray data = root.optJSONArray("data");
        if (data == null) {
            return errorJson("菜单缺少 data 数组").toString();
        }
        int totalChannels = 0;
        for (int i = 0; i < data.length(); i++) {
            JSONObject g = data.optJSONObject(i);
            if (g == null) {
                return errorJson("第 " + (i + 1) + " 个分组格式错误").toString();
            }
            String tag = g.optString("tag", "").trim();
            String gname = g.optString("name", "").trim();
            if (tag.isEmpty() || gname.isEmpty()) {
                return errorJson("第 " + (i + 1) + " 个分组缺少 tag 或 name").toString();
            }
            // 分类（可选）：live=直播电视 / movie=影视 / kids=儿童 / 其它自定义文本，缺省 live
            String category = g.optString("category", "").trim();
            if (category.isEmpty()) {
                g.remove("category");
            } else {
                if (category.length() > NAME_MAX_LEN) {
                    return errorJson("第 " + (i + 1) + " 个分组的分类名过长").toString();
                }
                g.put("category", category);
            }
            if (tag.length() > NAME_MAX_LEN || gname.length() > NAME_MAX_LEN) {
                return errorJson("分组名称过长").toString();
            }
            JSONArray vods = g.optJSONArray("vods");
            if (vods == null) {
                g.put("vods", new JSONArray());
                vods = g.optJSONArray("vods");
            }
            for (int j = 0; j < vods.length(); j++) {
                totalChannels++;
                if (totalChannels > CHANNEL_MAX) {
                    return errorJson("频道总数超过上限（" + CHANNEL_MAX + "）").toString();
                }
                JSONObject v = vods.optJSONObject(j);
                if (v == null) {
                    return errorJson("分组「" + gname + "」第 " + (j + 1) + " 个频道格式错误").toString();
                }
                String vname = v.optString("name", "").trim();
                String vurl = v.optString("url", "").trim();
                String verr = validateName(vname);
                if (verr != null) {
                    return errorJson("分组「" + gname + "」第 " + (j + 1) + " 个频道：" + verr).toString();
                }
                String uerr = validateUrl(vurl);
                if (uerr != null) {
                    return errorJson("频道「" + vname + "」：" + uerr).toString();
                }
                v.put("name", vname);
                v.put("url", vurl);
                String js = v.optString("js", "");
                if (!js.isEmpty()) {
                    if (js.length() > JS_MAX_LEN) {
                        return errorJson("频道「" + vname + "」的自定义 JS 超过 16KB").toString();
                    }
                } else {
                    v.remove("js");
                }
                String loginUrl = v.optString("loginUrl", "").trim();
                if (!loginUrl.isEmpty()) {
                    String lerr = validateUrl(loginUrl);
                    if (lerr != null) {
                        return errorJson("频道「" + vname + "」的登录页地址：" + lerr).toString();
                    }
                    v.put("loginUrl", loginUrl);
                } else {
                    v.remove("loginUrl");
                }
                String selector = v.optString("autoNextSelector", "").trim();
                if (!selector.isEmpty()) {
                    if (selector.length() > SELECTOR_MAX_LEN) {
                        return errorJson("频道「" + vname + "」的下一集选择器过长").toString();
                    }
                    for (int k = 0; k < selector.length(); k++) {
                        char c = selector.charAt(k);
                        if (c == '"' || c == '\'' || c == '\\' || c == '<' || c == '>' || c == '\r' || c == '\n') {
                            return errorJson("频道「" + vname + "」的下一集选择器含有非法字符").toString();
                        }
                    }
                    v.put("autoNextSelector", selector);
                } else {
                    v.remove("autoNextSelector");
                }
            }
        }
        // 服务端生成 version/updated，忽略客户端提交值；categories（分类清单）为可选顶层字段
        JSONObject toSave = new JSONObject();
        toSave.put("version", 1);
        toSave.put("updated", System.currentTimeMillis());
        toSave.put("data", data);
        JSONArray cats = root.optJSONArray("categories");
        if (cats != null) {
            if (cats.length() > 64) {
                return errorJson("分类数量超过上限（64）").toString();
            }
            toSave.put("categories", cats);
        }
        boolean saved;
        synchronized (this) {
            saved = saveMenuFile(toSave);
        }
        if (!saved) {
            return errorJson("保存失败：无法写入频道文件").toString();
        }
        return messageJson("ok", "已保存 " + totalChannels + " 个频道").toString();
    }

    private JSONObject loadMenuFile() {
        if (!menuFile.exists()) {
            return null;
        }
        try {
            String text = readFileAsString(menuFile);
            JSONObject o = new JSONObject(text);
            if (o.optJSONArray("data") == null) {
                return null;
            }
            if (!o.has("version")) {
                o.put("version", 1);
            }
            if (!o.has("updated")) {
                o.put("updated", 0);
            }
            return o;
        } catch (Exception e) {
            Log.w(TAG, "读取菜单文件失败", e);
            return null;
        }
    }

    private JSONObject loadSeedMenu() {
        try (InputStream in = context.getResources().openRawResource(R.raw.browser_channels)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            JSONObject seed = new JSONObject(new String(out.toByteArray(), "UTF-8"));
            JSONObject o = new JSONObject();
            o.put("version", 1);
            o.put("updated", System.currentTimeMillis());
            o.put("data", seed.optJSONArray("data") != null ? seed.optJSONArray("data") : new JSONArray());
            return o;
        } catch (Exception e) {
            Log.e(TAG, "读取内置频道数据失败", e);
            return null;
        }
    }

    private boolean saveMenuFile(JSONObject obj) {
        File tmp = new File(menuFile.getParentFile(), menuFile.getName() + ".tmp");
        try {
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(obj.toString().getBytes("UTF-8"));
                out.flush();
            }
            if (!tmp.renameTo(menuFile)) {
                Log.e(TAG, "保存菜单失败：重命名临时文件失败");
                return false;
            }
            return true;
        } catch (Exception e) {
            Log.e(TAG, "保存菜单失败", e);
            return false;
        }
    }

    // ------------------------------------------------------------ 打开网页

    private String handleOpen(String name, String url, String autoNext, String pluginId) throws JSONException {
        String u = url == null ? "" : url.trim();
        String uerr = validateUrl(u);
        if (uerr != null) {
            return errorJson(uerr).toString();
        }
        String n = name == null ? "" : name.trim();
        if (n.length() > NAME_MAX_LEN) {
            n = n.substring(0, NAME_MAX_LEN);
        }
        boolean next = autoNext == null || !"false".equalsIgnoreCase(autoNext.trim());
        try {
            Intent intent = new Intent();
            intent.setClassName(context, "com.android.tvremoteime.browser.BrowserActivity");
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            intent.putExtra("name", n);
            intent.putExtra("url", u);
            intent.putExtra("autoNext", next);
            if (pluginId != null && !pluginId.trim().isEmpty()) {
                intent.putExtra("pluginId", pluginId.trim());
            }
            context.startActivity(intent);
            return messageJson("ok", "已打开").toString();
        } catch (Exception e) {
            Log.e(TAG, "拉起网页视频页面失败", e);
            return errorJson("无法打开网页视频页面：" + shorten(e.getMessage())).toString();
        }
    }

    // ------------------------------------------------------------ Cookie 同步

    private String handleSetCookie(String url, String cookie) throws JSONException {
        String u = url == null ? "" : url.trim();
        String uerr = validateUrl(u);
        if (uerr != null) {
            return errorJson(uerr).toString();
        }
        if (cookie == null || cookie.trim().isEmpty()) {
            return errorJson("Cookie 内容为空").toString();
        }
        if (cookie.length() > COOKIE_MAX_LEN) {
            return errorJson("Cookie 内容过长").toString();
        }
        String origin = originOf(u);
        if (origin == null) {
            return errorJson("无法解析网址").toString();
        }
        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        int count = 0;
        String[] parts = cookie.split(";");
        for (String raw : parts) {
            String part = raw.trim();
            if (part.isEmpty()) {
                continue;
            }
            int eq = part.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = part.substring(0, eq).trim();
            String val = part.substring(eq + 1).trim();
            // 禁止注入 Set-Cookie 属性段（Domain/Path/Expires 等）或控制字符
            if (key.isEmpty() || key.indexOf(';') >= 0 || key.indexOf('\r') >= 0 || key.indexOf('\n') >= 0
                    || val.indexOf(';') >= 0 || val.indexOf('\r') >= 0 || val.indexOf('\n') >= 0) {
                return errorJson("Cookie 格式非法：" + key).toString();
            }
            cm.setCookie(origin, key + "=" + val);
            count++;
        }
        cm.flush();
        if (count == 0) {
            return errorJson("未解析到有效的 Cookie（格式应为 k=v; k2=v2）").toString();
        }
        return messageJson("ok", "已写入 " + count + " 条 Cookie（域名 " + origin + "）").toString();
    }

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
