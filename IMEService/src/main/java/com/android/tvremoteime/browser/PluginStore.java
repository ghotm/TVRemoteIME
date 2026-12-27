package com.android.tvremoteime.browser;

import android.content.Context;
import android.util.Log;

import com.android.tvremoteime.http.HttpFetcher;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 浏览器插件存储与生命周期管理（纯逻辑，不依赖 Android UI）。
 * 目录：filesDir/browser/
 *   plugins.json            唯一持久化状态 {version,repositories[],plugins[]}
 *   repositories/<id>.json  仓库清单快照
 *   plugins/<id>/           已安装插件 {plugin.json, main.js, assets/}
 *   userdata/<id>/          插件用户数据（更新不覆盖）
 *   plugin_update/<id>.tmp/ 安装临时目录
 */
public class PluginStore {
    private static final String TAG = "PluginStore";
    public static final String STATE_VERSION = "1";
    private static final String ID_PATTERN = "^[a-z0-9][a-z0-9._-]{0,63}$";
    private static final long MAX_MANIFEST_BYTES = 2L * 1024 * 1024;
    private static final long MAX_SCRIPT_BYTES = 8L * 1024 * 1024;
    private static final long MAX_REPO_PLUGINS = 500;
    private static final long MAX_CHANNELS = 3000;
    private static final long MAX_CATEGORIES = 64;
    private static final long MAX_ZIP_TOTAL = 20L * 1024 * 1024;
    private static final long MAX_ZIP_SINGLE = 5L * 1024 * 1024;
    private static final long MAX_ZIP_ENTRIES = 500;
    /** 内核支持的当前插件 API 版本（口径与设计文档 7.4 一致）。 */
    public static final int KERNEL_API_VERSION = 1;
    /** 内核程序版本（与 apiVersion 独立，随发布递增，用于 minKernel 约束）。 */
    public static final int KERNEL_VERSION = 1;
    private static final Set<String> CAPABILITIES = new HashSet<>(Arrays.asList(
            "ok", "play", "pause", "togglePlay", "seek", "next", "prev",
            "fullscreen", "pickVideo", "episodes", "playEpisode", "qualities", "setQuality", "onPageLoaded"));

    private static final Object GLOBAL_LOCK = new Object();

    private final Context context;
    private final File baseDir;
    private final File pluginsDir;
    private final File reposDir;
    private final File userdataDir;
    private final File updateDir;
    private final File stateFile;

    public PluginStore(Context context) {
        this.context = context.getApplicationContext();
        this.baseDir = new File(this.context.getFilesDir(), "browser");
        this.pluginsDir = new File(baseDir, "plugins");
        this.reposDir = new File(baseDir, "repositories");
        this.userdataDir = new File(baseDir, "userdata");
        this.updateDir = new File(baseDir, "plugin_update");
        this.stateFile = new File(baseDir, "plugins.json");
        ensureDirs();
        synchronized (GLOBAL_LOCK) {
            recoverIncompleteInstall();
            loadState();
        }
    }

    private void ensureDirs() {
        baseDir.mkdirs();
        pluginsDir.mkdirs();
        reposDir.mkdirs();
        userdataDir.mkdirs();
        updateDir.mkdirs();
    }

    // ------------------------------------------------------------ 基础工具

    private static String readFile(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), "UTF-8");
        }
    }

    private static void atomicWrite(File target, byte[] data) throws IOException {
        File parent = target.getParentFile();
        if (parent != null) parent.mkdirs();
        File tmp = new File(parent, target.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(data);
            out.flush();
        }
        if (!tmp.renameTo(target)) {
            // 某些文件系统 rename 覆盖失败：先删旧文件再重试
            if (target.exists() && target.delete() && tmp.renameTo(target)) return;
            throw new IOException("无法写入文件 " + target.getName());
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
        if (parent != null) parent.mkdirs();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        long total = 0;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > maxBytes) throw new IOException("文件过大");
            bos.write(buf, 0, n);
        }
        try (FileOutputStream fos = new FileOutputStream(out)) {
            fos.write(bos.toByteArray());
            fos.flush();
        }
    }

    private static String resolveUrl(String base, String rel) throws IOException {
        if (rel == null) return null;
        String r = rel.trim();
        if (r.isEmpty()) return null;
        if (r.startsWith("http://") || r.startsWith("https://")) return r;
        return new URL(new URL(base), r).toString();
    }

    private static void validateHttpUrl(String url) throws IOException {
        if (url == null) throw new IOException("地址为空");
        String u = url.trim();
        if (!u.startsWith("http://") && !u.startsWith("https://")) {
            throw new IOException("仅支持 http/https 地址");
        }
        try {
            URL parsed = new URL(u);
            if (parsed.getHost() == null || parsed.getHost().isEmpty()) throw new IOException("地址无效");
        } catch (Exception e) {
            throw new IOException("地址无效：" + url);
        }
    }

    private static boolean isValidId(String id) {
        return id != null && id.matches(ID_PATTERN);
    }

    // ------------------------------------------------------------ plugins.json 状态

    private JSONObject loadState() {
        ensureDirs();
        if (!stateFile.exists()) {
            JSONObject fresh = new JSONObject();
            try {
                fresh.put("version", STATE_VERSION);
                fresh.put("repositories", new JSONArray());
                fresh.put("plugins", new JSONArray());
            } catch (JSONException ignored) { }
            try { atomicWrite(stateFile, fresh.toString().getBytes("UTF-8")); } catch (IOException ignored) { }
            return fresh;
        }
        try {
            JSONObject o = new JSONObject(readFile(stateFile));
            if (!o.has("repositories")) o.put("repositories", new JSONArray());
            if (!o.has("plugins")) o.put("plugins", new JSONArray());
            if (!o.has("version")) o.put("version", STATE_VERSION);
            return o;
        } catch (Exception e) {
            Log.e(TAG, "读取 plugins.json 失败，使用空状态", e);
            JSONObject fresh = new JSONObject();
            try {
                fresh.put("version", STATE_VERSION);
                fresh.put("repositories", new JSONArray());
                fresh.put("plugins", new JSONArray());
            } catch (JSONException ignored) { }
            return fresh;
        }
    }

    private void saveState(JSONObject state) throws IOException {
        try {
            atomicWrite(stateFile, state.toString().getBytes("UTF-8"));
        } catch (IOException e) {
            throw e;
        }
    }

    /** 启动恢复：plugin_update/<id>.tmp 清理；plugins/<id>.bak 回滚或删除。 */
    private void recoverIncompleteInstall() {
        File[] tmps = updateDir.listFiles();
        if (tmps != null) {
            for (File f : tmps) deleteRecursive(f);
        }
        File[] dirs = pluginsDir.listFiles();
        if (dirs != null) {
            for (File f : dirs) {
                if (f.getName().endsWith(".bak")) {
                    String id = f.getName().substring(0, f.getName().length() - 4);
                    File target = new File(pluginsDir, id);
                    if (!target.exists()) {
                        f.renameTo(target);
                    } else {
                        deleteRecursive(f);
                    }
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

    // ------------------------------------------------------------ 仓库管理

    /** 校验并规范化仓库清单 JSON（返回副本，包含 _baseUrl）。 */
    private JSONObject parseRepoManifest(String body, String baseUrl) throws IOException {
        JSONObject m;
        try {
            m = new JSONObject(body);
        } catch (Exception e) {
            throw new IOException("仓库清单不是合法 JSON");
        }
        String name = m.optString("name", "").trim();
        if (name.isEmpty()) name = "未命名仓库";
        JSONArray plugins = m.optJSONArray("plugins");
        if (plugins == null) throw new IOException("仓库清单缺少 plugins 数组");
        JSONArray cleanPlugins = new JSONArray();
        int limit = Math.min(plugins.length(), (int) MAX_REPO_PLUGINS);
        for (int i = 0; i < limit; i++) {
            JSONObject p = plugins.optJSONObject(i);
            if (p == null) continue;
            String id = p.optString("id", "");
            if (!isValidId(id)) continue;
            String pn = p.optString("name", id).trim();
            String pv = p.optString("version", "0.0.0").trim();
            JSONObject item = new JSONObject();
            try {
                item.put("id", id);
                item.put("name", pn);
                item.put("version", pv);
                item.put("desc", p.optString("desc", ""));
                String icon = p.optString("icon", "");
                if (icon.startsWith("https://")) item.put("icon", icon);
                item.put("manifest", p.optString("manifest", ""));
                item.put("script", p.optString("script", ""));
                if (p.has("assets")) item.put("assets", p.optJSONArray("assets"));
            } catch (JSONException ignored) { }
            cleanPlugins.put(item);
        }
        JSONObject out;
        try {
            out = new JSONObject(m.toString());
        } catch (JSONException e) {
            throw new IOException("仓库清单 JSON 解析失败: " + e.getMessage());
        }
        try {
            out.put("name", name);
            out.put("plugins", cleanPlugins);
            out.put("_baseUrl", baseUrl);
        } catch (JSONException e) {
            throw new IOException("仓库清单格式错误: " + e.getMessage());
        }
        return out;
    }

    /** 解析后的仓库清单中取出某个插件条目（manifest/script 相对路径）。 */
    private JSONObject findRepoEntry(JSONObject repo, String pluginId) {
        try {
            JSONArray ps = repo.optJSONArray("plugins");
            if (ps == null) return null;
            for (int i = 0; i < ps.length(); i++) {
                JSONObject p = ps.optJSONObject(i);
                if (p != null && pluginId.equals(p.optString("id", ""))) return p;
            }
        } catch (Exception ignored) { }
        return null;
    }

    private String fetchText(String url) throws IOException {
        HttpFetcher.Fetched f = HttpFetcher.fetchBytes(url, null, 8000, 8000, MAX_MANIFEST_BYTES);
        if (f.status < 200 || f.status >= 300) throw new IOException("HTTP " + f.status + "：" + url);
        return new String(f.data, f.charset != null ? f.charset : "UTF-8");
    }

    private static void requireOkStatus(HttpFetcher.Fetched f, String what) throws IOException {
        if (f == null) throw new IOException(what + "失败");
        if (f.status < 200 || f.status >= 300) throw new IOException(what + "失败（HTTP " + f.status + "）");
    }

    /** 添加仓库：拉取仓库清单并保存快照。 */
    public JSONObject addRepository(String url, String customName) throws IOException {
        String u = url == null ? "" : url.trim();
        validateHttpUrl(u);
        String body = fetchText(u);
        JSONObject manifest = parseRepoManifest(body, u);
        if (customName != null && !customName.trim().isEmpty()) {
            try { manifest.put("name", customName.trim()); } catch (JSONException ignored) { }
        }
        synchronized (GLOBAL_LOCK) {
            JSONObject state = loadState();
            JSONArray repos = state.optJSONArray("repositories");
            String repoId = "r" + Integer.toHexString(u.hashCode());
            JSONObject repo = findRepo(state, repoId);
            if (repo == null) {
                repo = new JSONObject();
                try {
                    repo.put("id", repoId);
                    repo.put("name", manifest.optString("name", "仓库"));
                    repo.put("url", u);
                    repo.put("addedAt", System.currentTimeMillis());
                    repo.put("lastFetchedAt", System.currentTimeMillis());
                    repo.put("lastError", "");
                    repos.put(repo);
                } catch (JSONException e) {
                    throw new IOException("保存仓库失败");
                }
            } else {
                try {
                    repo.put("name", manifest.optString("name", repo.optString("name", "仓库")));
                    repo.put("url", u);
                    repo.put("lastFetchedAt", System.currentTimeMillis());
                    repo.put("lastError", "");
                } catch (JSONException ignored) { }
            }
            try {
                atomicWrite(new File(reposDir, repoId + ".json"), manifest.toString().getBytes("UTF-8"));
                saveState(state);
            } catch (IOException e) {
                throw e;
            }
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
            String body = fetchText(url);
            JSONObject manifest = parseRepoManifest(body, url);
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
                    try { repo.put("lastError", e.getMessage() == null ? "刷新失败" : e.getMessage()); } catch (JSONException ignored) { }
                    try { saveState(state); } catch (IOException ignored) { }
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

    /** 所有仓库目录（含已安装状态与可更新标记）。 */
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

    // ------------------------------------------------------------ 插件清单校验

    /** apiVersion 是否被当前内核支持（当前版本 + N-1）。 */
    public static boolean isApiCompatible(int apiVersion) {
        return apiVersion >= Math.max(1, KERNEL_API_VERSION - 1) && apiVersion <= KERNEL_API_VERSION;
    }

    /** 更新/安装后写入版本元数据；minUserdataVersion 变化且已有用户数据时标记需提示重置。 */
    private void applyManifestMeta(JSONObject stateEntry, JSONObject manifest, String id, boolean isUpdate) {
        try {
            String newMin = manifest.optString("minUserdataVersion", "");
            if (isUpdate) {
                String oldMin = stateEntry.optString("minUserdataVersion", "");
                if (!newMin.isEmpty() && !newMin.equals(oldMin) && getUserdataDir(id).exists()) {
                    stateEntry.put("userDataOutdated", true);
                }
            }
            stateEntry.put("minUserdataVersion", newMin);
        } catch (JSONException ignored) { }
    }

    private static String sha256Hex(File f) {
        try (InputStream in = new FileInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            byte[] d = md.digest();
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private JSONObject validateManifest(JSONObject m, String expectedId) throws IOException {
        if (m == null) throw new IOException("插件清单为空");
        String id = m.optString("id", "");
        if (!isValidId(id)) throw new IOException("插件 id 不合法");
        if (expectedId != null && !expectedId.equals(id)) throw new IOException("插件清单 id 与目录/条目不一致");
        String name = m.optString("name", "").trim();
        if (name.isEmpty() || name.length() > 80) throw new IOException("插件名称无效");
        String version = m.optString("version", "").trim();
        if (version.isEmpty() || version.length() > 32) throw new IOException("插件版本无效");
        int apiVersion = m.optInt("apiVersion", 1);
        if (apiVersion < 1 || apiVersion > 1000) throw new IOException("apiVersion 无效");
        int minKernel = m.optInt("minKernel", 0);
        if (minKernel < 0 || minKernel > 1000) throw new IOException("minKernel 无效");
        String minUserdataVersion = m.optString("minUserdataVersion", "");
        if (minUserdataVersion.length() > 32) throw new IOException("minUserdataVersion 过长");
        JSONArray cats = m.optJSONArray("categories");
        if (cats != null) {
            if (cats.length() > MAX_CATEGORIES) throw new IOException("分类过多");
            for (int i = 0; i < cats.length(); i++) {
                JSONObject c = cats.optJSONObject(i);
                if (c == null) throw new IOException("分类格式错误");
                String tag = c.optString("tag", "");
                String cn = c.optString("name", "");
                if (tag.isEmpty() || tag.length() > 64 || cn.length() > 80) throw new IOException("分类信息无效");
            }
        }
        JSONArray channels = m.optJSONArray("channels");
        if (channels == null) throw new IOException("插件清单缺少 channels");
        if (channels.length() > MAX_CHANNELS) throw new IOException("频道数量超过上限");
        for (int i = 0; i < channels.length(); i++) {
            JSONObject ch = channels.optJSONObject(i);
            if (ch == null) throw new IOException("频道格式错误");
            String cn = ch.optString("name", "").trim();
            String cu = ch.optString("url", "").trim();
            if (cn.isEmpty() || cn.length() > 120) throw new IOException("频道名称无效");
            try { validateHttpUrl(cu); } catch (IOException e) { throw new IOException("频道地址无效：" + cu); }
            JSONObject opts = ch.optJSONObject("options");
            if (opts != null) {
                String login = opts.optString("loginUrl", "");
                if (!login.isEmpty()) validateHttpUrl(login);
                String sel = opts.optString("autoNextSelector", "");
                if (sel.length() > 256) throw new IOException("autoNextSelector 过长");
            }
        }
        JSONArray caps = m.optJSONArray("capabilities");
        if (caps != null) {
            for (int i = 0; i < caps.length(); i++) {
                String c = caps.optString(i, "");
                if (!CAPABILITIES.contains(c)) throw new IOException("未知能力：" + c);
            }
        }
        JSONArray domains = m.optJSONArray("domains");
        if (domains != null && domains.length() > 50) throw new IOException("domains 过多");
        return m;
    }

    private JSONObject readManifestFile(File dir) throws IOException {
        File f = new File(dir, "plugin.json");
        if (!f.exists()) throw new IOException("缺少 plugin.json");
        if (f.length() > MAX_MANIFEST_BYTES) throw new IOException("plugin.json 过大");
        try {
            return new JSONObject(readFile(f));
        } catch (Exception e) {
            throw new IOException("plugin.json 不是合法 JSON");
        }
    }

    private void writeBundle(File targetDir, JSONObject manifest, byte[] script, JSONObject assets,
                             String repositoryId, String sourceUrl, boolean keepEnabled) throws IOException {
        String id = manifest.optString("id", "");
        File tmp = new File(updateDir, id + ".tmp");
        deleteRecursive(tmp);
        if (!tmp.mkdirs()) throw new IOException("无法创建临时目录");
        try {
            atomicWrite(new File(tmp, "plugin.json"), manifest.toString().getBytes("UTF-8"));
            atomicWrite(new File(tmp, "main.js"), script != null ? script : new byte[0]);
            if (assets != null) {
                java.util.Iterator<String> it = assets.keys();
                while (it.hasNext()) {
                    String rel = it.next();
                    String safe = sanitizeAssetPath(rel);
                    if (safe == null) continue;
                    File out = new File(new File(tmp, "assets"), safe);
                    atomicWrite(out, assets.optString(rel, "").getBytes("UTF-8"));
                }
            }
            File target = new File(pluginsDir, id);
            File bak = new File(pluginsDir, id + ".bak");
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

    private static String sanitizeAssetPath(String rel) {
        if (rel == null) return null;
        String s = rel.replace('\\', '/');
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

    // ------------------------------------------------------------ 安装/更新/卸载

    /** 从仓库快照安装插件（同仓库可更新；跨来源需 switchSource=true）。 */
    public JSONObject installFromRepo(String repoId, String pluginId, boolean switchSource) throws IOException {
        if (repoId == null || !repoId.matches("[A-Za-z0-9_-]{1,64}")) throw new IOException("仓库标识非法");
        JSONObject entry;
        String manifestRel;
        String scriptRel;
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
            manifestRel = entry.optString("manifest", "");
            scriptRel = entry.optString("script", "");
        }
        String manifestUrl = resolveUrl(repoUrl, manifestRel.isEmpty() ? ("plugins/" + pluginId + "/plugin.json") : manifestRel);
        validateHttpUrl(manifestUrl);
        HttpFetcher.Fetched mf = HttpFetcher.fetchBytes(manifestUrl, null, 10000, 15000, MAX_MANIFEST_BYTES);
        requireOkStatus(mf, "下载插件清单");
        JSONObject manifest;
        try {
            manifest = new JSONObject(new String(mf.data, "UTF-8"));
        } catch (Exception e) {
            throw new IOException("插件清单不是合法 JSON");
        }
        manifest = validateManifest(manifest, pluginId);
        String scriptUrl;
        if (scriptRel != null && !scriptRel.isEmpty()) {
            scriptUrl = resolveUrl(manifestUrl, scriptRel);
        } else {
            String s = manifest.optString("script", "main.js");
            scriptUrl = resolveUrl(manifestUrl, s);
        }
        byte[] script = new byte[0];
        boolean hasCaps = manifest.optJSONArray("capabilities") != null && manifest.optJSONArray("capabilities").length() > 0;
        if (scriptUrl != null) {
            try {
                HttpFetcher.Fetched sf = HttpFetcher.fetchBytes(scriptUrl, null, 10000, 15000, MAX_SCRIPT_BYTES);
                requireOkStatus(sf, "下载插件脚本");
                script = sf.data;
            } catch (IOException e) {
                if (hasCaps) throw new IOException("下载插件脚本失败：" + e.getMessage());
                Log.w(TAG, "下载插件脚本失败（纯数据插件，忽略）：" + scriptUrl + " " + e.getMessage());
            }
        }
        synchronized (GLOBAL_LOCK) {
            JSONObject state = loadState();
            JSONObject existing = findPlugin(state, pluginId);
            boolean keepEnabled = true;
            if (existing != null) {
                String from = existing.optString("repositoryId", "");
                if (!repoId.equals(from) && !switchSource) {
                    throw new IOException("已从其他来源安装同 id 插件，请先卸载或确认切换来源");
                }
                if (repoId.equals(from) && compareVersions(manifest.optString("version", ""), existing.optString("version", "")) < 0) {
                    throw new IOException("仓库版本低于已安装版本");
                }
                keepEnabled = existing.optBoolean("enabled", true);
            }
            writeBundle(getPluginDir(pluginId), manifest, script, null, repoId, manifestUrl, keepEnabled);
            long now = System.currentTimeMillis();
            JSONObject p = existing != null ? existing : new JSONObject();
            try {
                p.put("id", pluginId);
                p.put("repositoryId", repoId);
                p.put("sourceUrl", manifestUrl);
                p.put("version", manifest.optString("version", "0.0.0"));
                p.put("enabled", keepEnabled);
                p.put("installedAt", existing != null ? existing.optLong("installedAt", now) : now);
                p.put("updatedAt", now);
                if (existing == null) p.put("userDataOutdated", false);
                applyManifestMeta(p, manifest, pluginId, existing != null);
            } catch (JSONException e) { throw new IOException("保存插件状态失败"); }
            JSONArray plugins = state.optJSONArray("plugins");
            if (existing == null) plugins.put(p);
            saveState(state);
            return p;
        }
    }

    /** 通过单插件清单 URL 安装（辅）。 */
    public JSONObject installFromManifestUrl(String url) throws IOException {
        validateHttpUrl(url);
        HttpFetcher.Fetched mf = HttpFetcher.fetchBytes(url, null, 10000, 15000, MAX_MANIFEST_BYTES);
        requireOkStatus(mf, "下载插件清单");
        String body = new String(mf.data, mf.charset != null ? mf.charset : "UTF-8");
        JSONObject manifest;
        try { manifest = validateManifest(new JSONObject(body), null); }
        catch (Exception e) { throw new IOException("插件清单无效：" + e.getMessage()); }
        String id = manifest.optString("id", "");
        String scriptRel = manifest.optString("script", "main.js");
        String scriptUrl = resolveUrl(url, scriptRel);
        byte[] script = new byte[0];
        boolean hasCaps = manifest.optJSONArray("capabilities") != null && manifest.optJSONArray("capabilities").length() > 0;
        try {
            HttpFetcher.Fetched sf = HttpFetcher.fetchBytes(scriptUrl, null, 10000, 15000, MAX_SCRIPT_BYTES);
            requireOkStatus(sf, "下载插件脚本");
            script = sf.data;
        } catch (IOException e) {
            if (hasCaps) throw new IOException("下载插件脚本失败：" + e.getMessage());
            Log.w(TAG, "下载插件脚本失败（纯数据插件，忽略）：" + e.getMessage());
        }
        synchronized (GLOBAL_LOCK) {
            JSONObject state = loadState();
            JSONObject existing = findPlugin(state, id);
            if (existing != null && !"local".equals(existing.optString("repositoryId", ""))) {
                throw new IOException("已从其他来源安装同 id 插件，请先卸载或确认切换来源");
            }
            writeBundle(getPluginDir(id), manifest, script, null, "local", url, true);
            long now = System.currentTimeMillis();
            JSONObject p = existing != null ? existing : new JSONObject();
            try {
                p.put("id", id);
                p.put("repositoryId", "local");
                p.put("sourceUrl", url);
                p.put("version", manifest.optString("version", "0.0.0"));
                p.put("enabled", existing != null ? existing.optBoolean("enabled", true) : true);
                p.put("installedAt", existing != null ? existing.optLong("installedAt", now) : now);
                p.put("updatedAt", now);
                if (existing == null) p.put("userDataOutdated", false);
                applyManifestMeta(p, manifest, id, existing != null);
            } catch (JSONException e) { throw new IOException("保存插件状态失败"); }
            if (existing == null) state.optJSONArray("plugins").put(p);
            saveState(state);
            return p;
        }
    }

    /** 本地 zip 安装：校验 zip slip、大小、数量、压缩比，解压后校验 plugin.json。 */
    public JSONObject installFromZip(File zipFile) throws IOException {
        if (zipFile == null || !zipFile.exists()) throw new IOException("上传文件不存在");
        if (zipFile.length() > MAX_ZIP_TOTAL) throw new IOException("zip 文件过大");
        File tmpExtract = new File(updateDir, "zip_extract_" + System.currentTimeMillis() + "_" + (int)(Math.random() * 100000) + ".tmp");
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
                    if (name.isEmpty()) continue;
                    if (name.startsWith("/") || name.contains("../") || name.equals("..") || name.contains("/..")) {
                        throw new IOException("zip 包含非法路径：" + name);
                    }
                    if (e.isDirectory()) continue;
                    long size = e.getSize();
                    long comp = e.getCompressedSize();
                    if (size > MAX_ZIP_SINGLE) throw new IOException("zip 内单个文件过大");
                    if (size > 0 && comp > 0 && size > comp * 100) throw new IOException("zip 压缩比异常");
                    String safe = sanitizeAssetPath(name);
                    if (safe == null) throw new IOException("zip 包含非法路径：" + name);
                    File out = new File(tmpExtract, safe);
                    String canonOut = out.getCanonicalPath();
                    String canonBase = tmpExtract.getCanonicalPath() + File.separator;
                    if (!canonOut.startsWith(canonBase)) throw new IOException("zip 路径穿越：" + name);
                    try (InputStream in = zf.getInputStream(e)) {
                        copyLimited(in, out, MAX_ZIP_SINGLE);
                    }
                    long actual = out.length();
                    if (actual > MAX_ZIP_SINGLE) throw new IOException("zip 内单个文件过大");
                    total += actual;
                    if (total > MAX_ZIP_TOTAL) throw new IOException("zip 解压总量过大");
                }
            } finally {
                zf.close();
            }
            JSONObject manifest = validateManifest(readManifestFile(tmpExtract), null);
            String id = manifest.optString("id", "");
            byte[] script = new byte[0];
            File scriptFile = new File(tmpExtract, "main.js");
            if (scriptFile.exists()) {
                if (scriptFile.length() > MAX_SCRIPT_BYTES) throw new IOException("main.js 过大");
                script = readFile(scriptFile).getBytes("UTF-8");
            }
            synchronized (GLOBAL_LOCK) {
                JSONObject state = loadState();
                JSONObject existing = findPlugin(state, id);
                if (existing != null && !"local".equals(existing.optString("repositoryId", ""))) {
                    throw new IOException("已从仓库安装同 id 插件，请先卸载后再安装本地版本");
                }
                File target = new File(pluginsDir, id);
                File bak = new File(pluginsDir, id + ".bak");
                deleteRecursive(bak);
                if (target.exists() && !target.renameTo(bak)) throw new IOException("备份旧插件失败");
                if (!tmpExtract.renameTo(target)) {
                    if (bak.exists()) bak.renameTo(target);
                    throw new IOException("安装插件失败");
                }
                deleteRecursive(bak);
                long now = System.currentTimeMillis();
                JSONObject p = existing != null ? existing : new JSONObject();
                try {
                    p.put("id", id);
                    p.put("repositoryId", "local");
                    p.put("sourceUrl", "zip:" + zipFile.getName());
                    p.put("version", manifest.optString("version", "0.0.0"));
                    p.put("enabled", existing != null ? existing.optBoolean("enabled", true) : true);
                    p.put("installedAt", existing != null ? existing.optLong("installedAt", now) : now);
                    p.put("updatedAt", now);
                    if (existing == null) p.put("userDataOutdated", false);
                    applyManifestMeta(p, manifest, id, existing != null);
                    p.put("sha256", sha256Hex(zipFile));
                } catch (JSONException e) { throw new IOException("保存插件状态失败"); }
                if (existing == null) state.optJSONArray("plugins").put(p);
                saveState(state);
                return p;
            }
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
            deleteRecursive(getPluginDir(id));
            if (deleteData) deleteRecursive(getUserdataDir(id));
            return true;
        }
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
            if (ids == null) return false;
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
        synchronized (GLOBAL_LOCK) {
            JSONObject state = loadState();
            JSONObject p = findPlugin(state, id);
            if (p != null && p.optBoolean("userDataOutdated", false)) {
                try {
                    p.put("userDataOutdated", false);
                    saveState(state);
                } catch (Exception ignored) { }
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
            if ("local".equals(repoId)) throw new IOException("本地安装的插件请重新安装更新");
            return installFromRepo(repoId, id, false);
        }
    }

    // ------------------------------------------------------------ 已安装插件与合并频道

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
                    File mf = getManifestFile(id);
                    JSONObject m = mf.exists() ? new JSONObject(readFile(mf)) : null;
                    if (m != null) {
                        row.put("name", m.optString("name", id));
                        row.put("desc", m.optString("desc", ""));
                        row.put("apiVersion", m.optInt("apiVersion", 1));
                        JSONArray chs = m.optJSONArray("channels");
                        row.put("channelCount", chs != null ? chs.length() : 0);
                        JSONArray cats = m.optJSONArray("categories");
                        row.put("categoryCount", cats != null ? cats.length() : 0);
                        JSONArray caps = m.optJSONArray("capabilities");
                        row.put("capabilities", caps != null ? caps : new JSONArray());
                        int minKernel = m.optInt("minKernel", 0);
                        row.put("minKernel", minKernel);
                        row.put("kernelCompatible", isApiCompatible(m.optInt("apiVersion", 1)) && minKernel <= KERNEL_VERSION);
                        row.put("minUserdataVersion", m.optString("minUserdataVersion", ""));
                        row.put("userDataOutdated", p.optBoolean("userDataOutdated", false));
                    }
                } catch (Exception ignored) { }
                out.put(row);
            }
            return out;
        }
    }

    /** 获取已启用插件的运行时元数据（频道菜单 + 脚本 + 能力 + domains）。 */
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
                    File dir = getPluginDir(id);
                    JSONObject m = new JSONObject(readFile(new File(dir, "plugin.json")));
                    JSONObject row = new JSONObject();
                    row.put("id", id);
                    row.put("name", m.optString("name", id));
                    row.put("version", m.optString("version", p.optString("version", "")));
                    row.put("apiVersion", m.optInt("apiVersion", 1));
                    row.put("minKernel", m.optInt("minKernel", 0));
                    row.put("domains", m.optJSONArray("domains"));
                    row.put("capabilities", m.optJSONArray("capabilities"));
                    row.put("categories", m.optJSONArray("categories"));
                    row.put("channels", m.optJSONArray("channels"));
                    File sf = new File(dir, "main.js");
                    row.put("script", sf.exists() ? readFile(sf) : "");
                    out.put(row);
                } catch (Exception e) {
                    Log.w(TAG, "读取插件失败：" + id, e);
                }
            }
            return out;
        }
    }

    /** 合并已启用插件 → 频道菜单格式 {categories:[{tag,name}], data:[{tag,name,category,pluginId,pluginName,vods:[{name,url,category,pluginId,options,loginUrl,autoNextSelector}]}]}; 兼容旧 page_browser/BrowserActivity。 */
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
                JSONArray chs = p.optJSONArray("channels");
                if (chs == null) continue;
                java.util.Map<String, String> catNames = new java.util.LinkedHashMap<>();
                if (cats != null) {
                    for (int c = 0; c < cats.length(); c++) {
                        JSONObject co = cats.optJSONObject(c);
                        if (co == null) continue;
                        String tag = co.optString("tag", "");
                        String nm = co.optString("name", tag);
                        if (!tag.isEmpty()) catNames.put(tag, nm);
                    }
                }
                java.util.LinkedHashMap<String, JSONArray> byCat = new java.util.LinkedHashMap<>();
                Set<String> seenUrls = new HashSet<>();
                for (int c = 0; c < chs.length(); c++) {
                    JSONObject ch = chs.optJSONObject(c);
                    if (ch == null) continue;
                    String normU = ch.optString("url", "").trim().toLowerCase();
                    if (!normU.isEmpty() && !seenUrls.add(normU)) continue;
                    String cat = ch.optString("category", "default");
                    if (cat.isEmpty()) cat = "default";
                    if (!catNames.containsKey(cat)) catNames.put(cat, cat);
                    JSONArray arr = byCat.get(cat);
                    if (arr == null) { arr = new JSONArray(); byCat.put(cat, arr); }
                    JSONObject vod = new JSONObject();
                    vod.put("name", ch.optString("name", ""));
                    vod.put("url", ch.optString("url", ""));
                    vod.put("category", cat);
                    vod.put("pluginId", pid);
                    JSONObject opts = ch.optJSONObject("options");
                    if (opts != null) {
                        if (opts.has("loginUrl")) vod.put("loginUrl", opts.optString("loginUrl", ""));
                        if (opts.has("autoNextSelector")) vod.put("autoNextSelector", opts.optString("autoNextSelector", ""));
                        if (opts.has("site")) vod.put("site", opts.optString("site", ""));
                    }
                    arr.put(vod);
                }
                for (java.util.Map.Entry<String, JSONArray> e : byCat.entrySet()) {
                    String cat = e.getKey();
                    String catName = catNames.get(cat);
                    if (catName == null) catName = cat;
                    if (catTags.add(cat)) {
                        JSONObject co = new JSONObject();
                        co.put("tag", cat);
                        co.put("name", catName);
                        catsOut.put(co);
                    }
                    JSONObject g = new JSONObject();
                    g.put("tag", pid + "-" + cat);
                    g.put("name", catName + "（" + pname + "）");
                    g.put("category", cat);
                    g.put("pluginId", pid);
                    g.put("pluginName", pname);
                    g.put("vods", e.getValue());
                    groupsOut.put(g);
                }
            }
            result.put("code", 0);
            result.put("categories", catsOut);
            result.put("data", groupsOut);
            result.put("version", 1);
            result.put("updated", System.currentTimeMillis());
        } catch (JSONException ignored) { }
        return result;
    }

    private static String[] parseVersionParts(String v) {
        String[] raw = (v == null ? "" : v).trim().split("[^0-9]+");
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String s : raw) { if (s != null && !s.isEmpty()) out.add(s); }
        return out.toArray(new String[0]);
    }

    /** 语义化版本比较：返回 a>b 正数，a<b 负数，相等 0。 */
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
}
