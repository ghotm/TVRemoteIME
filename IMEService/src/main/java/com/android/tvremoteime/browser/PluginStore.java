package com.android.tvremoteime.browser;

import android.content.Context;
import android.util.Log;

import com.android.tvremoteime.http.HttpFetcher;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * QuickJS 插件存储层（manifest v2：categories + groups + 统一 ctx）。
 * 仅负责磁盘状态（仓库快照、插件包、用户数据、动态/远程缓存）；运行时由 QuickJsRuntimeHost 处理。
 */
public class PluginStore {

    private static final String TAG = "PluginStore";
    public static final String STATE_VERSION = "1";
    private static final String ID_PATTERN = "^[a-z0-9][a-z0-9._-]{0,63}$";
    private static final String METHOD_PATTERN = "^[A-Za-z_][A-Za-z0-9_]{0,63}$";

    public static final int KERNEL_API_VERSION = 2;
    public static final int KERNEL_VERSION = 2;

    private static final long MAX_MANIFEST_BYTES = 2L * 1024 * 1024;
    private static final long MAX_MODULE_BYTES = 2L * 1024 * 1024;
    private static final long MAX_TOTAL_JS_BYTES = 10L * 1024 * 1024;
    private static final int MAX_MODULES = 100;
    private static final int MAX_CATEGORIES = 64;
    private static final int MAX_GROUPS = 64;
    private static final int MAX_CHANNELS_PER_GROUP = 3000;
    private static final int MAX_DOMAINS = 50;
    private static final int MAX_REMOTE_MODULES = 50;
    private static final long MAX_ZIP_TOTAL = 20L * 1024 * 1024;
    private static final long MAX_ZIP_SINGLE = 5L * 1024 * 1024;
    private static final int MAX_ZIP_ENTRIES = 500;
    private static final int MAX_REPO_PLUGINS = 500;

    private static final Set<String> CAPABILITIES = new HashSet<>(java.util.Arrays.asList(
            "ok", "play", "pause", "togglePlay", "seek", "next", "prev", "fullscreen",
            "pickVideo", "resolve", "episodes", "playEpisode", "qualities", "setQuality", "onPageLoaded", "onPopup"));
    private static final Set<String> CATALOG_EFFECTS = new HashSet<>(java.util.Arrays.asList(
            "navigate", "click", "videoControl", "episodes", "qualities"));

    private static final Object GLOBAL_LOCK = new Object();

    private final Context context;
    private final File baseDir;
    private final File pluginsDir;
    private final File reposDir;
    private final File userdataDir;
    private final File cacheDir;
    private final File updateDir;
    private final File stateFile;

    public PluginStore(Context context) {
        Context app = context.getApplicationContext();
        this.context = app;
        this.baseDir = new File(app.getFilesDir(), "browser");
        this.pluginsDir = new File(baseDir, "plugins");
        this.reposDir = new File(baseDir, "repositories");
        this.userdataDir = new File(baseDir, "userdata");
        this.cacheDir = new File(baseDir, "cache");
        this.updateDir = new File(baseDir, "plugin_update");
        this.stateFile = new File(baseDir, "plugins.json");
        ensureDirs();
        recoverIncompleteInstall();
    }

    // ------------------------------------------------------------ 通用工具

    private void ensureDirs() {
        for (File f : new File[]{baseDir, pluginsDir, reposDir, userdataDir, cacheDir, updateDir}) {
            if (!f.exists()) f.mkdirs();
        }
    }

    private static String readFile(File f) throws IOException {
        FileInputStream in = new FileInputStream(f);
        try {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), "UTF-8");
        } finally {
            try { in.close(); } catch (IOException ignored) { }
        }
    }

    private static void atomicWrite(File target, byte[] data) throws IOException {
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.exists()) {
            throw new IOException("无法创建目录：" + parent.getAbsolutePath());
        }
        File tmp = new File(parent, target.getName() + ".tmp");
        FileOutputStream out = new FileOutputStream(tmp);
        try { out.write(data); out.flush(); } finally { try { out.close(); } catch (IOException ignored) { } }
        if (!tmp.renameTo(target)) {
            if (!target.delete()) throw new IOException("无法覆盖文件：" + target.getName());
            if (!tmp.renameTo(target)) throw new IOException("无法写入文件：" + target.getName());
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRecursive(c);
        }
        f.delete();
    }

    private static void copyLimited(InputStream in, File out, long maxBytes) throws IOException {
        File parent = out.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        FileOutputStream fos = new FileOutputStream(out);
        try {
            byte[] buf = new byte[8192];
            long total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > maxBytes) throw new IOException("文件超过大小上限");
                fos.write(buf, 0, n);
            }
        } finally {
            try { fos.close(); } catch (IOException ignored) { }
        }
    }

    private static String resolveUrl(String base, String rel) throws IOException {
        String b = base == null ? "" : base.trim();
        String r = rel == null ? "" : rel.trim();
        if (r.isEmpty()) throw new IOException("空地址");
        if (r.startsWith("http://") || r.startsWith("https://")) return r;
        if (b.isEmpty()) throw new IOException("缺少基础地址");
        try {
            java.net.URL bu = new java.net.URL(b);
            return new java.net.URL(bu, r).toString();
        } catch (Exception e) {
            throw new IOException("地址解析失败：" + r);
        }
    }

    private static void validateHttpUrl(String url) throws IOException {
        String u = url == null ? "" : url.trim();
        if (!(u.startsWith("http://") || u.startsWith("https://"))) throw new IOException("仅支持 http/https");
        try {
            java.net.URL parsed = new java.net.URL(u);
            if (parsed.getHost() == null || parsed.getHost().isEmpty()) throw new IOException("地址缺少主机名");
        } catch (Exception e) {
            throw new IOException("地址无效：" + u);
        }
    }

    private static boolean isValidId(String id) {
        return id != null && id.matches(ID_PATTERN);
    }

    private JSONObject loadState() {
        if (!stateFile.exists()) return freshState();
        try {
            JSONObject o = new JSONObject(readFile(stateFile));
            if (!o.has("repositories")) o.put("repositories", new JSONArray());
            if (!o.has("plugins")) o.put("plugins", new JSONArray());
            return o;
        } catch (Exception e) {
            return freshState();
        }
    }

    private JSONObject freshState() {
        JSONObject o = new JSONObject();
        try {
            o.put("version", STATE_VERSION);
            o.put("repositories", new JSONArray());
            o.put("plugins", new JSONArray());
        } catch (JSONException ignored) { }
        return o;
    }

    private void saveState(JSONObject state) throws IOException {
        atomicWrite(stateFile, state.toString().getBytes("UTF-8"));
    }

    private void recoverIncompleteInstall() {
        File[] files = updateDir.listFiles();
        if (files != null) {
            for (File f : files) {
                String n = f.getName();
                if (n.endsWith(".bak")) continue;
                String id = n.endsWith(".tmp") ? n.substring(0, n.length() - 4) : n;
                if (id.isEmpty() || !isValidId(id)) { deleteRecursive(f); continue; }
                File target = new File(pluginsDir, id);
                File bak = new File(pluginsDir, id + ".bak");
                if (bak.exists() && !target.exists()) {
                    if (!bak.renameTo(target)) deleteRecursive(bak);
                } else if (bak.exists()) {
                    deleteRecursive(bak);
                }
            }
        }
        File[] pluginDirs = pluginsDir.listFiles();
        if (pluginDirs != null) {
            for (File d : pluginDirs) {
                if (!d.isDirectory()) continue;
                String n = d.getName();
                if (n.endsWith(".bak")) {
                    File target = new File(pluginsDir, n.substring(0, n.length() - 4));
                    if (target.exists()) deleteRecursive(d);
                } else if (n.endsWith(".tmp")) {
                    deleteRecursive(d);
                }
            }
        }
    }

    private JSONObject findRepo(JSONObject state, String id) {
        JSONArray arr = state.optJSONArray("repositories");
        if (arr == null) return null;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && id.equals(o.optString("id", ""))) return o;
        }
        return null;
    }

    private JSONObject findPlugin(JSONObject state, String id) {
        JSONArray arr = state.optJSONArray("plugins");
        if (arr == null) return null;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && id.equals(o.optString("id", ""))) return o;
        }
        return null;
    }

    private int findPluginIndex(JSONArray arr, String id) {
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && id.equals(o.optString("id", ""))) return i;
        }
        return -1;
    }

    public File getPluginDir(String id) { return new File(pluginsDir, id); }
    public File getManifestFile(String id) { return new File(getPluginDir(id), "plugin.json"); }
    public File getUserdataDir(String id) { return new File(userdataDir, id); }
    public File getCacheDir(String id) { return new File(cacheDir, id); }
    public File getRemoteCacheDir(String id) { return new File(getCacheDir(id), "remote-modules"); }
    public File getStorageFile(String id) { return new File(getUserdataDir(id), "storage.json"); }

    /** 插件包内相对路径对应的文件（要求规范化后必须在插件根目录内）。 */
    public File getPluginFile(String id, String relPath) {
        String rel = sanitizePluginPath(relPath);
        if (rel == null) return null;
        return new File(getPluginDir(id), rel);
    }

    private static String sanitizePluginPath(String rel) {
        if (rel == null) return null;
        String s = rel.replace('\\', '/').trim();
        while (s.startsWith("/")) s = s.substring(1);
        if (s.isEmpty()) return null;
        List<String> parts = new ArrayList<>();
        for (String seg : s.split("/")) {
            if (seg.isEmpty() || ".".equals(seg)) continue;
            if ("..".equals(seg)) return null;
            parts.add(seg);
        }
        if (parts.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) sb.append('/');
            sb.append(parts.get(i));
        }
        return sb.toString();
    }

    // ------------------------------------------------------------ 仓库管理

    private JSONObject parseRepoManifest(String body, String baseUrl) throws IOException {
        JSONObject m;
        try { m = new JSONObject(body); } catch (Exception e) { throw new IOException("仓库清单不是合法 JSON"); }
        JSONArray plugins = m.optJSONArray("plugins");
        if (plugins == null) throw new IOException("仓库清单缺少 plugins 数组");
        JSONArray cleanPlugins = new JSONArray();
        int limit = Math.min(plugins.length(), MAX_REPO_PLUGINS);
        for (int i = 0; i < limit; i++) {
            JSONObject p = plugins.optJSONObject(i);
            if (p == null) continue;
            String id = p.optString("id", "");
            if (!isValidId(id)) continue;
            JSONObject item = new JSONObject();
            try {
                item.put("id", id);
                item.put("name", p.optString("name", id).trim());
                item.put("version", p.optString("version", "0.0.0").trim());
                item.put("desc", p.optString("desc", ""));
                String icon = p.optString("icon", "");
                if (icon.startsWith("https://")) item.put("icon", icon);
                item.put("manifest", p.optString("manifest", ""));
                item.put("files", p.optJSONArray("files") != null ? p.optJSONArray("files") : new JSONArray());
            } catch (JSONException ignored) { }
            cleanPlugins.put(item);
        }
        JSONObject out;
        try { out = new JSONObject(m.toString()); } catch (JSONException e) { throw new IOException("仓库清单 JSON 解析失败"); }
        try {
            String name = m.optString("name", "").trim();
            out.put("name", name.isEmpty() ? "未命名仓库" : name);
            out.put("plugins", cleanPlugins);
            out.put("_baseUrl", baseUrl);
        } catch (JSONException e) {
            throw new IOException("仓库清单格式错误");
        }
        return out;
    }

    private HttpFetcher.Fetched fetchBytes(String url, long maxBytes) throws IOException {
        HttpFetcher.Fetched f = HttpFetcher.fetchBytes(url, null, 10000, 15000, maxBytes);
        requireOkStatus(f, "下载");
        return f;
    }

    private static void requireOkStatus(HttpFetcher.Fetched f, String what) throws IOException {
        if (f == null) throw new IOException(what + "失败");
        if (f.status < 200 || f.status >= 300) throw new IOException(what + "失败（HTTP " + f.status + "）");
    }

    public JSONObject addRepository(String url, String customName) throws IOException {
        String u = url == null ? "" : url.trim();
        validateHttpUrl(u);
        JSONObject manifest = parseRepoManifest(new String(fetchBytes(u, MAX_MANIFEST_BYTES).data, "UTF-8"), u);
        if (customName != null && !customName.trim().isEmpty()) {
            try { manifest.put("name", customName.trim()); } catch (JSONException ignored) { }
        }
        synchronized (GLOBAL_LOCK) {
            JSONObject state = loadState();
            JSONArray repos = state.optJSONArray("repositories");
            String repoId = "r" + Integer.toHexString(u.hashCode());
            JSONObject repo = findRepo(state, repoId);
            try {
                if (repo == null) {
                    repo = new JSONObject();
                    repo.put("id", repoId);
                    repo.put("name", manifest.optString("name", "仓库"));
                    repo.put("url", u);
                    repo.put("addedAt", System.currentTimeMillis());
                    repo.put("lastFetchedAt", System.currentTimeMillis());
                    repo.put("lastError", "");
                    repos.put(repo);
                } else {
                    repo.put("name", manifest.optString("name", repo.optString("name", "仓库")));
                    repo.put("url", u);
                    repo.put("lastFetchedAt", System.currentTimeMillis());
                    repo.put("lastError", "");
                }
            } catch (JSONException ignored) { }
            atomicWrite(new File(reposDir, repoId + ".json"), manifest.toString().getBytes("UTF-8"));
            saveState(state);
            return repo;
        }
    }

    public JSONArray listRepositories() {
        synchronized (GLOBAL_LOCK) {
            JSONObject state = loadState();
            JSONArray repos = state.optJSONArray("repositories");
            return repos != null ? repos : new JSONArray();
        }
    }

    public boolean removeRepository(String repoId) throws IOException {
        synchronized (GLOBAL_LOCK) {
            JSONObject state = loadState();
            JSONArray repos = state.optJSONArray("repositories");
            if (repos == null) return false;
            int idx = -1;
            for (int i = 0; i < repos.length(); i++) {
                JSONObject o = repos.optJSONObject(i);
                if (o != null && repoId.equals(o.optString("id", ""))) { idx = i; break; }
            }
            if (idx < 0) return false;
            repos.remove(idx);
            saveState(state);
            new File(reposDir, repoId + ".json").delete();
            return true;
        }
    }

    public JSONObject refreshRepository(String repoId) throws IOException {
        String url;
        synchronized (GLOBAL_LOCK) {
            JSONObject state = loadState();
            JSONObject repo = findRepo(state, repoId);
            if (repo == null) throw new IOException("仓库不存在");
            url = repo.optString("url", "");
        }
        try {
            JSONObject manifest = parseRepoManifest(new String(fetchBytes(url, MAX_MANIFEST_BYTES).data, "UTF-8"), url);
            synchronized (GLOBAL_LOCK) {
                JSONObject state = loadState();
                JSONObject repo = findRepo(state, repoId);
                if (repo != null) {
                    try {
                        repo.put("name", manifest.optString("name", repo.optString("name", "仓库")));
                        repo.put("lastFetchedAt", System.currentTimeMillis());
                        repo.put("lastError", "");
                    } catch (JSONException ignored) { }
                    saveState(state);
                }
                atomicWrite(new File(reposDir, repoId + ".json"), manifest.toString().getBytes("UTF-8"));
                return manifest;
            }
        } catch (IOException e) {
            synchronized (GLOBAL_LOCK) {
                JSONObject state = loadState();
                JSONObject repo = findRepo(state, repoId);
                if (repo != null) {
                    try { repo.put("lastError", e.getMessage() == null ? "刷新失败" : e.getMessage()); saveState(state); }
                    catch (IOException | JSONException ignored) { }
                }
            }
            throw e;
        }
    }

    private JSONObject loadRepoSnapshot(String repoId) {
        File f = new File(reposDir, repoId + ".json");
        if (!f.exists()) return null;
        try { return new JSONObject(readFile(f)); } catch (Exception e) { return null; }
    }

    public JSONArray getCatalog() {
        synchronized (GLOBAL_LOCK) {
            JSONObject state = loadState();
            JSONArray repos = state.optJSONArray("repositories");
            JSONArray out = new JSONArray();
            if (repos == null) return out;
            for (int i = 0; i < repos.length(); i++) {
                JSONObject repo = repos.optJSONObject(i);
                if (repo == null) continue;
                String repoId = repo.optString("id", "");
                JSONObject snap = loadRepoSnapshot(repoId);
                JSONObject row = new JSONObject();
                try {
                    row.put("id", repoId);
                    row.put("name", repo.optString("name", ""));
                    row.put("url", repo.optString("url", ""));
                    row.put("lastFetchedAt", repo.optLong("lastFetchedAt", 0));
                    row.put("lastError", repo.optString("lastError", ""));
                    JSONArray list = new JSONArray();
                    JSONArray ps = snap != null ? snap.optJSONArray("plugins") : null;
                    if (ps != null) {
                        for (int j = 0; j < ps.length(); j++) {
                            JSONObject p = ps.optJSONObject(j);
                            if (p == null) continue;
                            JSONObject item = new JSONObject(p.toString());
                            JSONObject installed = findPlugin(state, p.optString("id", ""));
                            item.put("installed", installed != null);
                            item.put("enabled", installed != null && installed.optBoolean("enabled", false));
                            item.put("installedVersion", installed != null ? installed.optString("version", "") : "");
                            item.put("hasUpdate", installed != null && compareVersions(p.optString("version", ""), installed.optString("version", "")) > 0);
                            item.put("installedFromOther", installed != null && !repoId.equals(installed.optString("repositoryId", "")));
                            list.put(item);
                        }
                    }
                    row.put("plugins", list);
                } catch (JSONException ignored) { }
                out.put(row);
            }
            return out;
        }
    }

    // ------------------------------------------------------------ 清单 v2 校验

    public static boolean isApiCompatible(int apiVersion) {
        return apiVersion == KERNEL_API_VERSION;
    }

    private void applyManifestMeta(JSONObject stateEntry, JSONObject manifest, String id, boolean isUpdate) {
        try {
            String newMin = manifest.optString("minUserdataVersion", "");
            if (isUpdate) {
                String oldMin = stateEntry.optString("minUserdataVersion", "");
                if (!newMin.isEmpty() && compareVersions(newMin, oldMin) > 0 && getUserdataDir(id).exists()) {
                    stateEntry.put("userDataOutdated", true);
                }
            }
            stateEntry.put("minUserdataVersion", newMin);
        } catch (JSONException ignored) { }
    }

    private static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static boolean validSelector(String s) {
        if (s == null) return true;
        if (s.length() > 256) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\'' || c == '\\' || c == '<' || c == '>' || c == '\r' || c == '\n') return false;
        }
        return true;
    }

    private JSONObject validateManifest(JSONObject m, String expectedId) throws IOException {
        if (m == null) throw new IOException("插件清单为空");
        String id = m.optString("id", "");
        if (!isValidId(id)) throw new IOException("插件 id 不合法");
        if (expectedId != null && !expectedId.equals(id)) throw new IOException("插件清单 id 不一致");
        String name = m.optString("name", "").trim();
        if (name.isEmpty() || name.length() > 80) throw new IOException("插件名称无效");
        String version = m.optString("version", "").trim();
        if (version.isEmpty() || version.length() > 32) throw new IOException("插件版本无效");
        int apiVersion = m.optInt("apiVersion", KERNEL_API_VERSION);
        if (apiVersion < 1 || apiVersion > 1000) throw new IOException("apiVersion 无效");
        int minKernel = m.optInt("minKernel", 0);
        if (minKernel < 0 || minKernel > 1000) throw new IOException("minKernel 无效");
        String minUserdataVersion = m.optString("minUserdataVersion", "");
        if (minUserdataVersion.length() > 32) throw new IOException("minUserdataVersion 过长");

        JSONArray caps = m.optJSONArray("capabilities");
        Set<String> capSet = new HashSet<>();
        if (caps != null) {
            for (int i = 0; i < caps.length(); i++) {
                String c = caps.optString(i, "");
                if (!CAPABILITIES.contains(c)) throw new IOException("未知能力：" + c);
                capSet.add(c);
            }
        }
        String nextMethod = m.optString("nextMethod", "").trim();
        if (!nextMethod.isEmpty()) {
            if (!nextMethod.matches("[A-Za-z_][A-Za-z0-9_]{0,63}")) throw new IOException("nextMethod 无效");
            if (!capSet.contains(nextMethod)) throw new IOException("nextMethod 未在 capabilities 中声明：" + nextMethod);
        }
        JSONArray popupSels = m.optJSONArray("popupCloseSelectors");
        if (popupSels != null) {
            if (popupSels.length() > 20) throw new IOException("popupCloseSelectors 过多");
            for (int i = 0; i < popupSels.length(); i++) {
                String sel = popupSels.optString(i, "");
                if (sel.isEmpty() || !validSelector(sel)) throw new IOException("popupCloseSelectors 选择器无效");
            }
        }
        JSONArray methods = m.optJSONArray("methods");
        Set<String> methodSet = new HashSet<>();
        if (methods != null) {
            for (int i = 0; i < methods.length(); i++) {
                String s = methods.optString(i, "");
                if (!s.matches(METHOD_PATTERN)) throw new IOException("目录方法名无效：" + s);
                if (!methodSet.add(s)) throw new IOException("目录方法名重复：" + s);
            }
        }
        Set<String> intersection = new HashSet<>(capSet);
        intersection.retainAll(methodSet);
        if (!intersection.isEmpty()) throw new IOException("能力与目录方法重名：" + intersection);

        String script = m.optString("script", "plugin.js");
        String safeScript = sanitizePluginPath(script);
        if (safeScript == null || !(safeScript.endsWith(".js") || safeScript.endsWith(".mjs"))) {
            throw new IOException("入口脚本路径无效：" + script);
        }
        boolean needScript = !capSet.isEmpty() || !methodSet.isEmpty();
        if (needScript && safeScript == null) throw new IOException("声明能力/方法时必须提供入口脚本");

        JSONArray domains = m.optJSONArray("domains");
        if (domains != null) {
            if (domains.length() > MAX_DOMAINS) throw new IOException("domains 过多");
            for (int i = 0; i < domains.length(); i++) {
                String d = domains.optString(i, "").trim().toLowerCase(java.util.Locale.ROOT);
                if (d.isEmpty() || d.contains("/") || d.startsWith(".")) throw new IOException("domains 域名无效");
            }
        }
        JSONArray remoteModules = m.optJSONArray("remoteModules");
        if (remoteModules != null) {
            if (remoteModules.length() > MAX_REMOTE_MODULES) throw new IOException("remoteModules 过多");
            Set<String> urls = new HashSet<>();
            for (int i = 0; i < remoteModules.length(); i++) {
                JSONObject rm = remoteModules.optJSONObject(i);
                if (rm == null) throw new IOException("remoteModules 格式错误");
                String u = rm.optString("url", "").trim();
                if (!u.startsWith("https://") || u.length() > 2048 || u.contains("#") || u.contains("@")) {
                    throw new IOException("远程模块地址无效：" + u);
                }
                String normalized = normalizeRemoteUrl(u);
                if (!urls.add(normalized)) throw new IOException("远程模块地址重复：" + u);
                String sha = rm.optString("sha256", "");
                if (!sha.isEmpty() && !sha.matches("[0-9a-fA-F]{64}")) throw new IOException("远程模块 sha256 无效");
            }
        }
        int remoteCacheTtl = m.optInt("remoteCacheTtlSec", 86400);
        if (remoteCacheTtl < 0 || remoteCacheTtl > 2592000) throw new IOException("remoteCacheTtlSec 无效");
        JSONArray effects = m.optJSONArray("catalogEffects");
        if (effects != null) {
            if (effects.length() > 5) throw new IOException("catalogEffects 过多");
            for (int i = 0; i < effects.length(); i++) {
                if (!CATALOG_EFFECTS.contains(effects.optString(i, ""))) throw new IOException("catalogEffects 取值无效");
            }
        }
        JSONArray cats = m.optJSONArray("categories");
        if (cats != null && cats.length() > MAX_CATEGORIES) throw new IOException("分类过多");

        JSONArray groups = m.optJSONArray("groups");
        if (groups == null || groups.length() == 0) throw new IOException("插件清单缺少 groups");
        if (groups.length() > MAX_GROUPS) throw new IOException("分组过多");
        int totalChannels = 0;
        Set<String> groupIds = new HashSet<>();
        for (int i = 0; i < groups.length(); i++) {
            JSONObject g = groups.optJSONObject(i);
            if (g == null) throw new IOException("分组格式错误");
            String gid = g.optString("id", "");
            if (!gid.matches(ID_PATTERN) || !groupIds.add(gid)) throw new IOException("分组 id 无效或重复：" + gid);
            String gname = g.optString("name", "").trim();
            if (gname.isEmpty() || gname.length() > 80) throw new IOException("分组名称无效");
            int ttl = g.optInt("ttlSec", 300);
            if (ttl < 0 || ttl > 86400) throw new IOException("ttlSec 无效");
            boolean hasStatic = g.optJSONArray("channels") != null;
            JSONObject provider = g.optJSONObject("provider");
            if (hasStatic == (provider != null)) throw new IOException("分组必须且只能二选一：channels 或 provider");
            if (hasStatic) {
                JSONArray chs = g.optJSONArray("channels");
                if (chs.length() > MAX_CHANNELS_PER_GROUP) throw new IOException("单分组频道过多");
                totalChannels += chs.length();
                Set<String> urls = new HashSet<>();
                for (int j = 0; j < chs.length(); j++) {
                    JSONObject ch = chs.optJSONObject(j);
                    if (ch == null) throw new IOException("频道格式错误");
                    String cn = ch.optString("name", "").trim();
                    String cu = ch.optString("url", "").trim();
                    if (cn.isEmpty() || cn.length() > 120) throw new IOException("频道名称无效");
                    try { validateHttpUrl(cu); } catch (IOException e) { throw new IOException("频道地址无效：" + cu); }
                    if (!urls.add(cu.toLowerCase(java.util.Locale.ROOT))) throw new IOException("同分组频道地址重复：" + cu);
                    String login = ch.optString("loginUrl", "");
                    if (!login.isEmpty()) validateHttpUrl(login);
                    String sel = ch.optString("autoNextSelector", "");
                    if (!validSelector(sel)) throw new IOException("autoNextSelector 非法");
                    if (ch.optString("site", "").length() > 64) throw new IOException("site 过长");
                }
            } else {
                String method = provider.optString("method", "");
                if (!methodSet.contains(method)) throw new IOException("provider.method 未在 methods 中声明：" + method);
                String searchMethod = provider.optString("searchMethod", "");
                if (!searchMethod.isEmpty() && !methodSet.contains(searchMethod)) {
                    throw new IOException("provider.searchMethod 未在 methods 中声明：" + searchMethod);
                }
                if (provider.has("params")) {
                    Object p = provider.opt("params");
                    if (p != null && p.toString().length() > 8 * 1024) throw new IOException("provider.params 过大");
                }
            }
        }
        if (totalChannels > MAX_CHANNELS_PER_GROUP) throw new IOException("全插件频道数量超过上限");
        JSONArray files = m.optJSONArray("files");
        if (files != null) {
            if (files.length() > 200) throw new IOException("files 过多");
            boolean hasScript = false;
            for (int i = 0; i < files.length(); i++) {
                String f = files.optString(i, "");
                String safe = sanitizePluginPath(f);
                if (safe == null) throw new IOException("files 路径无效：" + f);
                if (safe.equals(safeScript)) hasScript = true;
            }
            if (needScript && !hasScript) throw new IOException("files 必须包含入口脚本");
        }
        return m;
    }

    public static String normalizeRemoteUrl(String url) throws IOException {
        String u = url == null ? "" : url.trim();
        if (!u.startsWith("https://")) throw new IOException("仅支持 https 远程模块");
        try {
            java.net.URL parsed = new java.net.URL(u);
            String host = parsed.getHost() == null ? "" : parsed.getHost().toLowerCase(java.util.Locale.ROOT);
            if (host.isEmpty()) throw new IOException("远程模块缺少主机名");
            String path = parsed.getPath() == null || parsed.getPath().isEmpty() ? "/" : parsed.getPath();
            if (!path.endsWith(".js") && !path.endsWith(".mjs")) throw new IOException("远程模块必须是 .js/.mjs");
            int port = parsed.getPort();
            String portPart = (port == -1 || port == 443) ? "" : ":" + port;
            String query = parsed.getQuery() == null || parsed.getQuery().isEmpty() ? "" : "?" + parsed.getQuery();
            return "https://" + host + portPart + path + query;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("远程模块地址无效");
        }
    }

    private static String[] parseVersionParts(String v) {
        String[] raw = (v == null ? "" : v).trim().split("[^0-9]+");
        List<String> out = new ArrayList<>();
        for (String s : raw) { if (s != null && !s.isEmpty()) out.add(s); }
        return out.toArray(new String[0]);
    }

    public static int compareVersions(String a, String b) {
        String[] pa = parseVersionParts(a);
        String[] pb = parseVersionParts(b);
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            long va = 0, vb = 0;
            try { if (i < pa.length && !pa[i].isEmpty()) va = Long.parseLong(pa[i]); } catch (Exception ignored) { }
            try { if (i < pb.length && !pb[i].isEmpty()) vb = Long.parseLong(pb[i]); } catch (Exception ignored) { }
            if (va != vb) return va > vb ? 1 : -1;
        }
        return 0;
    }

    // ------------------------------------------------------------ 安装 / 更新 / 卸载

    private void writeBundle(File targetDir, JSONObject manifest, LinkedHashMap<String, byte[]> files) throws IOException {
        String id = manifest.optString("id", "");
        File tmp = new File(updateDir, id + "_" + System.currentTimeMillis() + "_" + (int)(Math.random() * 100000) + ".tmp");
        deleteRecursive(tmp);
        if (!tmp.mkdirs()) throw new IOException("无法创建临时目录");
        try {
            atomicWrite(new File(tmp, "plugin.json"), manifest.toString().getBytes("UTF-8"));
            for (java.util.Map.Entry<String, byte[]> e : files.entrySet()) {
                String rel = sanitizePluginPath(e.getKey());
                if (rel == null) throw new IOException("插件文件路径非法：" + e.getKey());
                atomicWrite(new File(tmp, rel), e.getValue());
            }
            File bak = new File(pluginsDir, id + ".bak");
            File target = new File(pluginsDir, id);
            deleteRecursive(bak);
            if (target.exists()) {
                if (!target.renameTo(bak)) throw new IOException("备份旧插件失败");
            }
            if (!tmp.renameTo(target)) {
                if (bak.exists()) bak.renameTo(target);
                throw new IOException("替换插件目录失败");
            }
            deleteRecursive(bak);
        } finally {
            deleteRecursive(tmp);
        }
    }

    private static final Pattern IMPORT_STMT_RE = Pattern.compile(
            "(?s)\\bimport\\s+(?:[^'\";]*?\\s+from\\s+)?[\"']([^\"']+)[\"']");
    private static final Pattern EXPORT_FROM_RE = Pattern.compile(
            "(?s)\\bexport\\s+[^'\";]*?\\s+from\\s+[\"']([^\"']+)[\"']");
    private static final Pattern DYNAMIC_IMPORT_RE = Pattern.compile(
            "\\bimport\\s*\\(\\s*[\"']([^\"']+)[\"']\\s*\\)");

    private static String resolveRelativeImport(String fromRel, String spec) {
        String base = fromRel;
        int slash = base.lastIndexOf('/');
        base = slash >= 0 ? base.substring(0, slash + 1) : "";
        String combined = base + spec;
        List<String> parts = new ArrayList<>();
        for (String seg : combined.replace('\\', '/').split("/")) {
            if (seg.isEmpty() || ".".equals(seg)) continue;
            if ("..".equals(seg)) {
                if (parts.isEmpty()) return null;
                parts.remove(parts.size() - 1);
            } else parts.add(seg);
        }
        if (parts.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) { if (i > 0) sb.append('/'); sb.append(parts.get(i)); }
        return sb.toString();
    }

    /** 安装期静态 import/export-from/字面量动态 import 校验（zip 与清单 URL 共用）。 */
    private static void validateStaticImports(Map<String, byte[]> files, JSONObject manifest) throws IOException {
        Set<String> declared = null;
        JSONArray fa = manifest.optJSONArray("files");
        if (fa != null) {
            declared = new HashSet<>();
            for (int i = 0; i < fa.length(); i++) {
                String p = sanitizePluginPath(fa.optString(i, ""));
                if (p != null) declared.add(p);
            }
        }
        Set<String> remotes = new HashSet<>();
        JSONArray ra = manifest.optJSONArray("remoteModules");
        if (ra != null) {
            for (int i = 0; i < ra.length(); i++) {
                JSONObject rm = ra.optJSONObject(i);
                if (rm != null) remotes.add(normalizeRemoteUrl(rm.optString("url", "")));
            }
        }
        for (Map.Entry<String, byte[]> en : files.entrySet()) {
            String rel = en.getKey();
            if (!(rel.endsWith(".js") || rel.endsWith(".mjs"))) continue;
            String src = new String(en.getValue(), "UTF-8");
            List<String> specs = new ArrayList<>();
            Matcher m = IMPORT_STMT_RE.matcher(src);
            while (m.find()) specs.add(m.group(1));
            Matcher m2 = EXPORT_FROM_RE.matcher(src);
            while (m2.find()) specs.add(m2.group(1));
            Matcher m3 = DYNAMIC_IMPORT_RE.matcher(src);
            while (m3.find()) specs.add(m3.group(1));
            for (String spec : specs) {
                if (spec.startsWith("https://")) {
                    if (!remotes.contains(normalizeRemoteUrl(spec))) throw new IOException("import-not-declared：" + spec);
                } else if (spec.startsWith("http://") || spec.startsWith("data:") || spec.startsWith("file:")) {
                    throw new IOException("import-not-declared：" + spec);
                } else if (spec.startsWith("./") || spec.startsWith("../")) {
                    String target = resolveRelativeImport(rel, spec);
                    if (target == null || !(target.endsWith(".js") || target.endsWith(".mjs"))) throw new IOException("import-path-invalid：" + spec);
                    if (declared != null && !declared.contains(target)) throw new IOException("import-not-declared：" + spec);
                    if (!files.containsKey(target)) throw new IOException("import-not-found：" + spec);
                } else {
                    throw new IOException("import-path-invalid：" + spec);
                }
            }
        }
    }

    private LinkedHashMap<String, byte[]> downloadPluginFiles(JSONObject manifest, String baseUrl) throws IOException {
        String id = manifest.optString("id", "");
        String script = manifest.optString("script", "plugin.js");
        LinkedHashMap<String, byte[]> out = new LinkedHashMap<>();
        JSONArray files = manifest.optJSONArray("files");
        List<String> rels = new ArrayList<>();
        if (files != null) {
            for (int i = 0; i < files.length(); i++) {
                String p = files.optString(i, "");
                if (!p.isEmpty() && !rels.contains(p)) rels.add(p);
            }
        } else {
            rels.add(script);
        }
        if (!rels.contains(script)) rels.add(0, script);
        long totalJs = 0;
        for (String rel : rels) {
            String safe = sanitizePluginPath(rel);
            if (safe == null) throw new IOException("插件文件路径非法：" + rel);
            String url = resolveUrl(baseUrl, rel);
            HttpFetcher.Fetched f = fetchBytes(url, MAX_MODULE_BYTES);
            if (safe.endsWith(".js") || safe.endsWith(".mjs")) {
                totalJs += f.data.length;
                if (totalJs > MAX_TOTAL_JS_BYTES) throw new IOException("插件 JS 总量超过上限");
            }
            out.put(safe, f.data);
        }
        validateStaticImports(out, manifest);
        return out;
    }

    private JSONObject finishInstall(JSONObject manifest, LinkedHashMap<String, byte[]> files,
                                     String repositoryId, String sourceUrl, boolean switchSource) throws IOException {
        String id = manifest.optString("id", "");
        synchronized (GLOBAL_LOCK) {
            JSONObject state = loadState();
            JSONObject existing = findPlugin(state, id);
            if (existing != null && !repositoryId.equals(existing.optString("repositoryId", ""))) {
                if ("zip".equals(repositoryId)) {
                    if (!"local".equals(existing.optString("repositoryId", ""))) throw new IOException("已从其他来源安装同 id 插件，请先卸载");
                } else if (!switchSource) {
                    throw new IOException("已从其他来源安装同 id 插件，请先卸载或确认切换来源");
                }
            }
            if (existing != null && repositoryId.equals(existing.optString("repositoryId", ""))
                    && compareVersions(manifest.optString("version", ""), existing.optString("version", "")) < 0) {
                throw new IOException("目标版本低于已安装版本");
            }
            writeBundle(getPluginDir(id), manifest, files);
            long now = System.currentTimeMillis();
            JSONObject p = existing != null ? existing : new JSONObject();
            try {
                p.put("id", id);
                p.put("repositoryId", repositoryId);
                p.put("sourceUrl", sourceUrl);
                p.put("version", manifest.optString("version", "0.0.0"));
                p.put("enabled", existing != null ? existing.optBoolean("enabled", true) : true);
                p.put("installedAt", existing != null ? existing.optLong("installedAt", now) : now);
                p.put("updatedAt", now);
                p.put("modules", collectModuleHashes(id, pluginsDir));
                p.put("remoteModules", collectRemoteModuleHashes(manifest));
                if (existing == null) p.put("userDataOutdated", false);
                applyManifestMeta(p, manifest, id, existing != null);
            } catch (JSONException e) { throw new IOException("保存插件状态失败"); }
            JSONArray plugins = state.optJSONArray("plugins");
            if (existing == null) plugins.put(p);
            saveState(state);
            return p;
        }
    }

    private static JSONObject collectModuleHashes(String id, File pluginsDir) {
        JSONObject out = new JSONObject();
        File dir = new File(pluginsDir, id);
        List<File> all = new ArrayList<>();
        collectJsFiles(dir, all);
        for (File f : all) {
            try {
                String rel = dir.toPath().relativize(f.toPath()).toString().replace('\\', '/');
                try { out.put(rel, sha256Hex(readFile(f).getBytes("UTF-8"))); } catch (Exception ignored) { }
            } catch (Exception ignored) { }
        }
        return out;
    }

    private static void collectJsFiles(File dir, List<File> out) {
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File f : children) {
            if (f.isDirectory()) collectJsFiles(f, out);
            else if (f.getName().endsWith(".js") || f.getName().endsWith(".mjs")) out.add(f);
        }
    }

    private static JSONObject collectRemoteModuleHashes(JSONObject manifest) {
        JSONObject out = new JSONObject();
        JSONArray arr = manifest.optJSONArray("remoteModules");
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject rm = arr.optJSONObject(i);
            if (rm == null) continue;
            String url = rm.optString("url", "");
            String sha = rm.optString("sha256", "");
            try { out.put(url, sha); } catch (JSONException ignored) { }
        }
        return out;
    }

    public JSONObject installFromRepo(String repoId, String pluginId, boolean switchSource) throws IOException {
        if (repoId == null || !repoId.matches("[A-Za-z0-9_-]{1,64}")) throw new IOException("仓库标识非法");
        JSONObject entry;
        String repoUrl;
        synchronized (GLOBAL_LOCK) {
            JSONObject snap = loadRepoSnapshot(repoId);
            if (snap == null) throw new IOException("仓库清单不存在，请先刷新仓库");
            repoUrl = snap.optString("_baseUrl", "");
            JSONArray ps = snap.optJSONArray("plugins");
            entry = null;
            if (ps != null) {
                for (int i = 0; i < ps.length(); i++) {
                    JSONObject p = ps.optJSONObject(i);
                    if (p != null && pluginId.equals(p.optString("id", ""))) { entry = p; break; }
                }
            }
            if (entry == null) throw new IOException("仓库中未找到该插件");
        }
        String manifestRel = entry.optString("manifest", "plugins/" + pluginId + "/plugin.json");
        String manifestUrl = resolveUrl(repoUrl, manifestRel);
        validateHttpUrl(manifestUrl);
        JSONObject manifest;
        try {
            manifest = new JSONObject(new String(fetchBytes(manifestUrl, MAX_MANIFEST_BYTES).data, "UTF-8"));
        } catch (Exception e) {
            throw new IOException("插件清单不是合法 JSON");
        }
        manifest = validateManifest(manifest, pluginId);
        if (manifest.optJSONArray("files") == null) {
            JSONArray ef = entry.optJSONArray("files");
            if (ef != null && ef.length() > 0) {
                JSONArray filesArr = new JSONArray();
                for (int i = 0; i < ef.length(); i++) {
                    JSONObject fo = ef.optJSONObject(i);
                    String path = fo != null ? fo.optString("path", "") : ef.optString(i, "");
                    if (path != null && !path.isEmpty()) filesArr.put(path);
                }
                if (filesArr.length() > 0) {
                    try { manifest.put("files", filesArr); } catch (JSONException ignored) { }
                }
            }
        }
        LinkedHashMap<String, byte[]> files = downloadPluginFiles(manifest, manifestUrl);
        return finishInstall(manifest, files, repoId, manifestUrl, switchSource);
    }

    public JSONObject installFromManifestUrl(String url) throws IOException {
        validateHttpUrl(url);
        JSONObject manifest;
        try {
            manifest = new JSONObject(new String(fetchBytes(url, MAX_MANIFEST_BYTES).data, "UTF-8"));
        } catch (Exception e) {
            throw new IOException("插件清单无效：" + e.getMessage());
        }
        manifest = validateManifest(manifest, null);
        LinkedHashMap<String, byte[]> files = downloadPluginFiles(manifest, url);
        return finishInstall(manifest, files, "local", url, false);
    }

    public JSONObject installFromZip(File zipFile) throws IOException {
        if (zipFile == null || !zipFile.exists()) throw new IOException("上传文件不存在");
        if (zipFile.length() > MAX_ZIP_TOTAL) throw new IOException("zip 文件过大");
        File tmpExtract = new File(updateDir, "zip_" + System.currentTimeMillis() + "_" + (int)(Math.random() * 100000) + ".tmp");
        deleteRecursive(tmpExtract);
        if (!tmpExtract.mkdirs()) throw new IOException("无法创建解压目录");
        try {
            ZipFile zf = new ZipFile(zipFile);
            try {
                Enumeration<? extends ZipEntry> entries = zf.entries();
                int count = 0;
                long total = 0;
                while (entries.hasMoreElements()) {
                    ZipEntry e = entries.nextElement();
                    count++;
                    if (count > MAX_ZIP_ENTRIES) throw new IOException("zip 条目过多");
                    String name = e.getName() == null ? "" : e.getName().replace('\\', '/');
                    if (name.isEmpty() || e.isDirectory()) continue;
                    if (name.startsWith("/") || name.contains("../") || name.equals("..") || name.contains("/..")) {
                        throw new IOException("zip 包含非法路径：" + name);
                    }
                    if (e.getSize() > 0 && e.getCompressedSize() > 0
                            && e.getSize() > e.getCompressedSize() * 100L) {
                        throw new IOException("zip 压缩比异常：" + name);
                    }
                    String safe = sanitizePluginPath(name);
                    if (safe == null) throw new IOException("zip 包含非法路径：" + name);
                    File out = new File(tmpExtract, safe);
                    String canonOut = out.getCanonicalPath();
                    String canonBase = tmpExtract.getCanonicalPath() + File.separator;
                    if (!canonOut.startsWith(canonBase)) throw new IOException("zip 路径穿越：" + name);
                    try (InputStream in = zf.getInputStream(e)) {
                        copyLimited(in, out, MAX_ZIP_SINGLE);
                    }
                    total += out.length();
                    if (total > MAX_ZIP_TOTAL) throw new IOException("zip 解压总量过大");
                }
            } finally {
                zf.close();
            }
            JSONObject manifest;
            try {
                manifest = new JSONObject(readFile(new File(tmpExtract, "plugin.json")));
            } catch (Exception e) {
                throw new IOException("缺少或非法 plugin.json");
            }
            manifest = validateManifest(manifest, null);
            String id = manifest.optString("id", "");
            LinkedHashMap<String, byte[]> files = new LinkedHashMap<>();
            JSONArray declared = manifest.optJSONArray("files");
            if (declared != null) {
                for (int i = 0; i < declared.length(); i++) {
                    String rel = declared.optString(i, "");
                    String safe = sanitizePluginPath(rel);
                    if (safe == null) throw new IOException("files 路径非法：" + rel);
                    File f = new File(tmpExtract, safe);
                    if (!f.exists()) throw new IOException("缺少插件文件：" + safe);
                    if (f.length() > MAX_MODULE_BYTES) throw new IOException("模块过大：" + safe);
                    files.put(safe, readFile(f).getBytes("UTF-8"));
                }
            } else {
                File dir = tmpExtract;
                List<File> js = new ArrayList<>();
                collectJsFiles(dir, js);
                for (File f : js) {
                    String rel = dir.toPath().relativize(f.toPath()).toString().replace('\\', '/');
                    if (f.length() > MAX_MODULE_BYTES) throw new IOException("模块过大：" + rel);
                    files.put(rel, readFile(f).getBytes("UTF-8"));
                }
            }
            validateStaticImports(files, manifest);
            return finishInstall(manifest, files, "zip", "zip:" + zipFile.getName(), false);
        } finally {
            deleteRecursive(tmpExtract);
        }
    }

    public boolean uninstallPlugin(String id, boolean deleteData) throws IOException {
        synchronized (GLOBAL_LOCK) {
            JSONObject state = loadState();
            JSONArray plugins = state.optJSONArray("plugins");
            int idx = findPluginIndex(plugins, id);
            if (idx < 0) return false;
            plugins.remove(idx);
            saveState(state);
        }
        deleteRecursive(getPluginDir(id));
        deleteRecursive(getCacheDir(id));
        if (deleteData) deleteRecursive(getUserdataDir(id));
        return true;
    }

    public boolean setEnabled(String id, boolean enabled) throws IOException {
        synchronized (GLOBAL_LOCK) {
            JSONObject state = loadState();
            JSONObject p = findPlugin(state, id);
            if (p == null) return false;
            try { p.put("enabled", enabled); } catch (JSONException ignored) { }
            saveState(state);
            return true;
        }
    }

    public boolean reorderPlugins(JSONArray ids) throws IOException {
        synchronized (GLOBAL_LOCK) {
            JSONObject state = loadState();
            JSONArray plugins = state.optJSONArray("plugins");
            if (ids == null || plugins == null) return false;
            JSONArray ordered = new JSONArray();
            Set<String> added = new HashSet<>();
            for (int i = 0; i < ids.length(); i++) {
                String id = ids.optString(i, "");
                JSONObject p = findPlugin(state, id);
                if (p != null && added.add(id)) ordered.put(p);
            }
            for (int i = 0; i < plugins.length(); i++) {
                JSONObject p = plugins.optJSONObject(i);
                if (p != null && !added.contains(p.optString("id", ""))) ordered.put(p);
            }
            try { state.put("plugins", ordered); } catch (JSONException ignored) { }
            saveState(state);
            return true;
        }
    }

    public boolean clearUserdata(String id) {
        if (!isValidId(id)) return false;
        deleteRecursive(getUserdataDir(id));
        deleteRecursive(getRemoteCacheDir(id));
        deleteRecursive(getCacheDir(id));
        synchronized (GLOBAL_LOCK) {
            JSONObject state = loadState();
            JSONObject p = findPlugin(state, id);
            if (p != null && p.optBoolean("userDataOutdated", false)) {
                try { p.put("userDataOutdated", false); saveState(state); } catch (Exception ignored) { }
            }
        }
        return true;
    }

    public JSONObject updatePlugin(String id) throws IOException {
        synchronized (GLOBAL_LOCK) {
            JSONObject state = loadState();
            JSONObject p = findPlugin(state, id);
            if (p == null) throw new IOException("插件未安装");
            String repoId = p.optString("repositoryId", "");
            if ("local".equals(repoId) || "zip".equals(repoId)) throw new IOException("本地安装的插件请重新安装更新");
        }
        return installFromRepo(repoIdOf(id), id, false);
    }

    private String repoIdOf(String id) {
        synchronized (GLOBAL_LOCK) {
            JSONObject p = findPlugin(loadState(), id);
            return p != null ? p.optString("repositoryId", "") : "";
        }
    }

    // ------------------------------------------------------------ 已安装插件 / 菜单合并

    public JSONArray listInstalledPlugins() {
        synchronized (GLOBAL_LOCK) {
            JSONObject state = loadState();
            JSONArray plugins = state.optJSONArray("plugins");
            JSONArray out = new JSONArray();
            if (plugins == null) return out;
            for (int i = 0; i < plugins.length(); i++) {
                JSONObject p = plugins.optJSONObject(i);
                if (p == null) continue;
                String id = p.optString("id", "");
                JSONObject row = new JSONObject();
                try {
                    row.put("id", id);
                    row.put("version", p.optString("version", ""));
                    row.put("enabled", p.optBoolean("enabled", true));
                    row.put("repositoryId", p.optString("repositoryId", ""));
                    row.put("sourceUrl", p.optString("sourceUrl", ""));
                    row.put("installedAt", p.optLong("installedAt", 0));
                    row.put("updatedAt", p.optLong("updatedAt", 0));
                    row.put("modules", p.optJSONObject("modules") != null ? p.optJSONObject("modules") : new JSONObject());
                    row.put("remoteModules", p.optJSONObject("remoteModules") != null ? p.optJSONObject("remoteModules") : new JSONObject());
                    File mf = getManifestFile(id);
                    if (mf.exists()) {
                        JSONObject m = new JSONObject(readFile(mf));
                        row.put("name", m.optString("name", id));
                        row.put("desc", m.optString("desc", ""));
                        row.put("apiVersion", m.optInt("apiVersion", KERNEL_API_VERSION));
                        row.put("minKernel", m.optInt("minKernel", 0));
                        row.put("kernelCompatible", isApiCompatible(m.optInt("apiVersion", KERNEL_API_VERSION)) && m.optInt("minKernel", 0) <= KERNEL_VERSION);
                        row.put("minUserdataVersion", m.optString("minUserdataVersion", ""));
                        row.put("userDataOutdated", p.optBoolean("userDataOutdated", false));
                        row.put("capabilities", m.optJSONArray("capabilities") != null ? m.optJSONArray("capabilities") : new JSONArray());
                        row.put("methods", m.optJSONArray("methods") != null ? m.optJSONArray("methods") : new JSONArray());
                        row.put("channelCount", countChannelsStatic(m.optJSONArray("groups")));
                        row.put("categoryCount", m.optJSONArray("categories") != null ? m.optJSONArray("categories").length() : 0);
                        row.put("groupCount", m.optJSONArray("groups") != null ? m.optJSONArray("groups").length() : 0);
                    }
                } catch (Exception ignored) { }
                out.put(row);
            }
            return out;
        }
    }

    private static int countChannelsStatic(JSONArray groups) {
        int n = 0;
        if (groups == null) return n;
        for (int i = 0; i < groups.length(); i++) {
            JSONObject g = groups.optJSONObject(i);
            if (g != null) {
                JSONArray chs = g.optJSONArray("channels");
                if (chs != null) n += chs.length();
            }
        }
        return n;
    }

    public JSONObject getManifest(String id) throws IOException {
        File f = getManifestFile(id);
        if (!f.exists()) throw new IOException("插件未安装：" + id);
        try { return new JSONObject(readFile(f)); } catch (Exception e) { throw new IOException("plugin.json 解析失败"); }
    }

    public String getPluginScript(String id) throws IOException {
        JSONObject m = getManifest(id);
        String script = m.optString("script", "plugin.js");
        File f = getPluginFile(id, script);
        if (f == null || !f.exists()) throw new IOException("缺少入口脚本：" + script);
        return readFile(f);
    }

    public JSONArray getEnabledPluginsRuntime() {
        synchronized (GLOBAL_LOCK) {
            JSONObject state = loadState();
            JSONArray plugins = state.optJSONArray("plugins");
            JSONArray out = new JSONArray();
            if (plugins == null) return out;
            for (int i = 0; i < plugins.length(); i++) {
                JSONObject p = plugins.optJSONObject(i);
                if (p == null || !p.optBoolean("enabled", true)) continue;
                String id = p.optString("id", "");
                try {
                    JSONObject m = getManifest(id);
                    JSONObject row = new JSONObject();
                    row.put("id", id);
                    row.put("name", m.optString("name", id));
                    row.put("version", m.optString("version", p.optString("version", "")));
                    row.put("apiVersion", m.optInt("apiVersion", KERNEL_API_VERSION));
                    row.put("minKernel", m.optInt("minKernel", 0));
                    row.put("kernelCompatible", isApiCompatible(m.optInt("apiVersion", KERNEL_API_VERSION)) && m.optInt("minKernel", 0) <= KERNEL_VERSION);
                    row.put("domains", m.optJSONArray("domains") != null ? m.optJSONArray("domains") : new JSONArray());
                    row.put("capabilities", m.optJSONArray("capabilities") != null ? m.optJSONArray("capabilities") : new JSONArray());
                    row.put("methods", m.optJSONArray("methods") != null ? m.optJSONArray("methods") : new JSONArray());
                    row.put("categories", m.optJSONArray("categories") != null ? m.optJSONArray("categories") : new JSONArray());
                    row.put("groups", m.optJSONArray("groups") != null ? m.optJSONArray("groups") : new JSONArray());
                    row.put("catalogEffects", m.optJSONArray("catalogEffects") != null ? m.optJSONArray("catalogEffects") : new JSONArray());
                    row.put("remoteModules", m.optJSONArray("remoteModules") != null ? m.optJSONArray("remoteModules") : new JSONArray());
                    row.put("remoteCacheTtlSec", m.optInt("remoteCacheTtlSec", 86400));
                    row.put("script", m.optString("script", "plugin.js"));
                    out.put(row);
                } catch (Exception e) {
                    Log.w(TAG, "读取插件失败：" + id, e);
                }
            }
            return out;
        }
    }

    /** 合并启用插件 → 菜单 v2（categories 一级页签 + groups 二级页签）。 */
    public JSONObject getMergedMenu() {
        JSONArray plugins = getEnabledPluginsRuntime();
        JSONObject result = new JSONObject();
        JSONArray catsOut = new JSONArray();
        JSONArray groupsOut = new JSONArray();
        Set<String> catTags = new HashSet<>();
        try {
            for (int i = 0; i < plugins.length(); i++) {
                JSONObject p = plugins.optJSONObject(i);
                if (p == null) continue;
                String pid = p.optString("id", "");
                String pname = p.optString("name", pid);
                JSONArray cats = p.optJSONArray("categories");
                JSONArray groups = p.optJSONArray("groups");
                if (groups == null) continue;
                java.util.Map<String, String> catNames = new LinkedHashMap<>();
                if (cats != null) {
                    for (int c = 0; c < cats.length(); c++) {
                        JSONObject co = cats.optJSONObject(c);
                        if (co == null) continue;
                        String tag = co.optString("tag", "");
                        String nm = co.optString("name", tag);
                        if (!tag.isEmpty()) catNames.put(tag, nm);
                    }
                }
                for (int gi = 0; gi < groups.length(); gi++) {
                    JSONObject g = groups.optJSONObject(gi);
                    if (g == null) continue;
                    String gid = g.optString("id", "");
                    String gname = g.optString("name", gid);
                    String cat = g.optString("category", "default");
                    if (cat.isEmpty()) cat = "default";
                    if (!catNames.containsKey(cat)) catNames.put(cat, cat);
                    if (catTags.add(cat)) {
                        JSONObject co = new JSONObject();
                        co.put("tag", cat);
                        co.put("name", catNames.get(cat));
                        catsOut.put(co);
                    }
                    JSONObject groupOut = new JSONObject();
                    groupOut.put("tag", pid + ":" + gid);
                    groupOut.put("groupKey", pid + ":" + gid);
                    groupOut.put("groupId", gid);
                    groupOut.put("name", gname);
                    groupOut.put("category", cat);
                    groupOut.put("categoryName", catNames.get(cat));
                    groupOut.put("pluginId", pid);
                    groupOut.put("pluginName", pname);
                    JSONObject providerForMenu = g.optJSONObject("provider");
                    boolean dynamic = providerForMenu != null;
                    groupOut.put("dynamic", dynamic);
                    groupOut.put("searchable", dynamic && !providerForMenu.optString("searchMethod", "").isEmpty());
                    groupOut.put("ttlSec", g.optInt("ttlSec", 300));
                    groupOut.put("refreshOnOpen", g.optBoolean("refreshOnOpen", true));
                    JSONArray vods = new JSONArray();
                    if (!dynamic) {
                        JSONArray chs = g.optJSONArray("channels");
                        if (chs != null) {
                            Set<String> seen = new HashSet<>();
                            for (int c = 0; c < chs.length(); c++) {
                                JSONObject ch = chs.optJSONObject(c);
                                if (ch == null) continue;
                                String u = ch.optString("url", "").trim().toLowerCase(java.util.Locale.ROOT);
                                if (!u.isEmpty() && !seen.add(u)) continue;
                                JSONObject vod = new JSONObject();
                                vod.put("name", ch.optString("name", ""));
                                vod.put("url", ch.optString("url", ""));
                                vod.put("loginUrl", ch.optString("loginUrl", ""));
                                vod.put("autoNextSelector", ch.optString("autoNextSelector", ""));
                                vod.put("site", ch.optString("site", ""));
                                String chId = ch.optString("id", "").trim();
                                if (!chId.isEmpty() && chId.length() <= 256) vod.put("id", chId);
                                vods.put(vod);
                            }
                        }
                    } else {
                        File f = new File(getCacheDir(pid), gid + ".json");
                        if (f.exists()) {
                            try {
                                JSONObject cache = new JSONObject(readFile(f));
                                JSONArray items = cache.optJSONArray("items");
                                if (items != null) vods = items;
                            } catch (Exception ignored) { }
                        }
                    }
                    long fetchedAt = dynamic ? readCacheFetchedAt(pid, gid) : 0;
                    int ttl = g.optInt("ttlSec", 300);
                    boolean stale = dynamic && (fetchedAt == 0 || System.currentTimeMillis() - fetchedAt > ttl * 1000L);
                    groupOut.put("fetchedAt", fetchedAt);
                    groupOut.put("stale", stale);
                    groupOut.put("error", "");
                    groupOut.put("vods", vods);
                    groupsOut.put(groupOut);
                }
            }
            result.put("code", 0);
            result.put("categories", catsOut);
            result.put("data", groupsOut);
            result.put("updatedAt", System.currentTimeMillis());
        } catch (JSONException ignored) { }
        return result;
    }

    private long readCacheFetchedAt(String pluginId, String groupId) {
        File f = new File(getCacheDir(pluginId), groupId + ".json");
        if (!f.exists()) return 0;
        try {
            return new JSONObject(readFile(f)).optLong("fetchedAt", 0);
        } catch (Exception e) {
            return 0;
        }
    }

    /** 保存动态分组缓存（CatalogManager 调用）。 */
    public void saveDynamicCache(String pluginId, String groupId, JSONObject cache) throws IOException {
        if (!isValidId(pluginId) || groupId == null || groupId.isEmpty() || groupId.length() > 64) throw new IOException("分组标识非法");
        File dir = getCacheDir(pluginId);
        if (!dir.exists()) dir.mkdirs();
        atomicWrite(new File(dir, groupId + ".json"), cache.toString().getBytes("UTF-8"));
    }

    public JSONObject loadDynamicCache(String pluginId, String groupId) {
        File f = new File(getCacheDir(pluginId), groupId + ".json");
        if (!f.exists()) return null;
        try { return new JSONObject(readFile(f)); } catch (Exception e) { return null; }
    }

    public void clearDynamicCache(String pluginId) {
        deleteRecursive(new File(getCacheDir(pluginId), "remote-modules"));
    }
}
