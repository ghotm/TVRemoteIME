package com.android.tvremoteime.server;

import android.content.Context;
import android.text.TextUtils;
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
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import fi.iki.elonen.NanoHTTPD;

/**
 * Web 端直播源更新：从 awesome-zhuiju-free 的 tvbox_config 配置中提取 `lives[]`，
 * 用户选择后下载直播列表（M3U / TVBox txt），转换为本项目 tv.txt 格式并整体替换（自动备份）。
 *
 * 端点：
 * - GET  /live/sources[?refresh=1]   直播源清单（后台刷新 + 缓存）
 * - GET  /live/backups               备份列表（最多 3 份，按时间倒序）
 * - POST /live/apply {url, name}     下载并应用某个直播列表
 * - POST /live/restore {file}        还原到指定备份
 *
 * tv.txt 的读写与 TVRequestProcesser 共用 RemoteServerFileManager.tvFileLock。
 */
public class LiveRequestProcesser implements RequestProcesser {

    private static final String TAG = "LiveRequestProcesser";

    private static final String RAW_RESOURCES_URL =
            "https://raw.githubusercontent.com/laoma2053/awesome-zhuiju-free/main/resources/resources.json";
    private static final String CDN_RESOURCES_URL =
            "https://cdn.jsdelivr.net/gh/laoma2053/awesome-zhuiju-free@main/resources/resources.json";
    /** 第三备选：GitHub 加速代理前缀（直连 GitHub raw / jsDelivr 均不可达时使用）。 */
    private static final String PROXY_RESOURCES_URL =
            "https://gh-proxy.com/https://raw.githubusercontent.com/laoma2053/awesome-zhuiju-free/main/resources/resources.json";
    private static final String RESOURCES_CATEGORY_TVBOX = "tvbox_config";

    private static final int CONFIG_TIMEOUT_MS = 6000;
    private static final int APPLY_CONNECT_TIMEOUT_MS = 10000;
    private static final int APPLY_READ_TIMEOUT_MS = 15000;
    private static final int MAX_BACKUPS = 3;

    /** 添加自定义源时的探测超时与大小上限（避免大列表阻塞请求线程）。 */
    private static final int ADD_SOURCE_PROBE_CONNECT_MS = 10000;
    private static final int ADD_SOURCE_PROBE_READ_MS = 10000;
    private static final long ADD_SOURCE_PROBE_MAX_BYTES = 2L * 1024 * 1024; // 2MB
    /** 应用/合并直播列表时的下载上限（直播列表可达数十 MB）。 */
    private static final long LIVE_LIST_MAX_BYTES = 32L * 1024 * 1024; // 32MB
    /** 读取 tv.txt / 缓存文件的大小上限（防异常大文件导致内存峰值）。 */
    private static final long READ_FILE_MAX_BYTES = 64L * 1024 * 1024; // 64MB
    /** 一次合并请求最多允许的源数量（避免请求线程长时间阻塞与内存峰值）。 */
    private static final int MERGE_MAX_SOURCES = 20;
    /** 探测因大小/超时未完成时的标记（源仍保存，前端据此提示）。 */
    private static final String VERIFY_WARNING = "未完整验证（列表较大或响应超时）";

    /** 备份文件名：tv.txt.bak.<毫秒时间戳>（严格全匹配，防路径穿越）。 */
    private static final Pattern BACKUP_NAME = Pattern.compile("tv\\.txt\\.bak\\.\\d+");
    private static final String BACKUP_PREFIX = "tv.txt.bak.";

    private final Context context;
    private final File tvFile = new File(RemoteServerFileManager.baseDir, "tv.txt");
    private final File sourcesCacheFile;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean refreshing = new AtomicBoolean(false);
    /** 保护 live_sources.json 的读改写（刷新 / 添加 / 删除 / 合并读缓存）。 */
    private static final Object liveSourcesLock = new Object();

    public LiveRequestProcesser(Context context) {
        this.context = context;
        this.sourcesCacheFile = new File(context.getFilesDir(), "live_sources.json");
    }

    // ---------------------------------------------------------------- 路由

    @Override
    public boolean isRequest(NanoHTTPD.IHTTPSession session, String fileName) {
        if (fileName == null) {
            return false;
        }
        switch (fileName) {
            case "/live/sources":
            case "/live/backups":
            case "/live/apply":
            case "/live/restore":
            case "/live/addSource":
            case "/live/removeSource":
            case "/live/subscriptions":
            case "/live/addSubscription":
            case "/live/removeSubscription":
            case "/live/merge":
                return true;
            default:
                return false;
        }
    }

    @Override
    public NanoHTTPD.Response doResponse(NanoHTTPD.IHTTPSession session, String fileName,
                                         Map<String, String> params, Map<String, String> files) {
        try {
            switch (fileName) {
                case "/live/sources":
                    if (session.getMethod() == NanoHTTPD.Method.GET) {
                        return jsonResponse(handleSources("1".equals(params.get("refresh"))));
                    }
                    break;
                case "/live/backups":
                    if (session.getMethod() == NanoHTTPD.Method.GET) {
                        return jsonResponse(handleBackups());
                    }
                    break;
                case "/live/apply":
                    if (session.getMethod() == NanoHTTPD.Method.POST) {
                        return jsonResponse(handleApply(params.get("url"), params.get("name")));
                    }
                    break;
                case "/live/restore":
                    if (session.getMethod() == NanoHTTPD.Method.POST) {
                        return jsonResponse(handleRestore(params.get("file")));
                    }
                    break;
                case "/live/addSource":
                    if (session.getMethod() == NanoHTTPD.Method.POST) {
                        return jsonResponse(handleAddSource(params.get("name"), params.get("url")));
                    }
                    break;
                case "/live/removeSource":
                    if (session.getMethod() == NanoHTTPD.Method.POST) {
                        return jsonResponse(handleRemoveSource(params.get("key")));
                    }
                    break;
                case "/live/subscriptions":
                    if (session.getMethod() == NanoHTTPD.Method.GET) {
                        return jsonResponse(handleSubscriptions());
                    }
                    break;
                case "/live/addSubscription":
                    if (session.getMethod() == NanoHTTPD.Method.POST) {
                        return jsonResponse(handleAddSubscription(params.get("name"), params.get("url")));
                    }
                    break;
                case "/live/removeSubscription":
                    if (session.getMethod() == NanoHTTPD.Method.POST) {
                        return jsonResponse(handleRemoveSubscription(params.get("key")));
                    }
                    break;
                case "/live/merge":
                    if (session.getMethod() == NanoHTTPD.Method.POST) {
                        return jsonResponse(handleMerge(params.get("keys")));
                    }
                    break;
                default:
                    break;
            }
            return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.NOT_FOUND, "Error 404, file not found.");
        } catch (Exception e) {
            Log.e(TAG, "处理请求出错: " + fileName, e);
            return error("服务器内部错误: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------ 源清单

    private String handleSources(boolean force) throws JSONException {
        JSONObject cache;
        synchronized (liveSourcesLock) {
            cache = loadSourcesCache();
        }
        JSONArray list = cache != null ? cache.optJSONArray("list") : null;
        boolean cacheEmpty = list == null || list.length() == 0;
        if (force || cacheEmpty) {
            triggerRefresh();
        }
        JSONObject result = new JSONObject();
        result.put("code", 0);
        result.put("refreshing", refreshing.get());
        result.put("lastUpdated", cache != null ? cache.optLong("lastUpdated", 0) : 0);
        result.put("list", list != null ? list : new JSONArray());
        return result.toString();
    }

    private void triggerRefresh() {
        if (!refreshing.compareAndSet(false, true)) {
            return;
        }
        executor.submit(new Runnable() {
            @Override
            public void run() {
                try {
                    refreshSourcesSync();
                } catch (Exception e) {
                    Log.e(TAG, "刷新直播源清单失败", e);
                } finally {
                    refreshing.set(false);
                }
            }
        });
    }

    private void refreshSourcesSync() {
        // 锁外执行全部网络扫描（可能耗时数分钟），避免长时间持 liveSourcesLock 阻塞
        // handleSources / addSource / removeSource / merge 与前端轮询
        JSONArray scanned = new JSONArray();
        JSONArray resources = null;
        try {
            String body = fetchResourcesJson();
            resources = new JSONObject(body).optJSONArray("resources");
        } catch (Exception e) {
            Log.e(TAG, "拉取 resources.json 失败，保留现有扫描源", e);
        }
        // 资源清单拉取失败只跳过「内置资源清单」这一来源，不阻断订阅源扫描与本次刷新
        if (resources == null) {
            Log.w(TAG, "resources.json 拉取失败或未包含 resources 数组，跳过内置资源清单（订阅源照常刷新）");
        }
        for (int i = 0; resources != null && i < resources.length(); i++) {
            JSONObject res = resources.optJSONObject(i);
            if (res == null || !RESOURCES_CATEGORY_TVBOX.equals(res.optString("category"))) {
                continue;
            }
            String configName = res.optString("name", "配置");
            String configUrl = res.optString("url", "");
            if (TextUtils.isEmpty(configUrl)) {
                continue;
            }
            try {
                HttpFetcher.Fetched fetched = HttpFetcher.fetchBytes(configUrl, null, CONFIG_TIMEOUT_MS, CONFIG_TIMEOUT_MS);
                String cfgBody = LiveListConverter.decode(fetched.data, fetched.charset);
                JSONObject cfg = new JSONObject(cfgBody);
                JSONArray lives = cfg.optJSONArray("lives");
                if (lives == null) {
                    continue;
                }
                for (int j = 0; j < lives.length(); j++) {
                    JSONObject live = lives.optJSONObject(j);
                    if (live == null) {
                        continue;
                    }
                    String name = live.optString("name", "直播源");
                    String url = resolveUrl(configUrl, live.optString("url", ""));
                    if (TextUtils.isEmpty(url)) {
                        continue;
                    }
                    JSONObject item = new JSONObject();
                    item.put("key", sourceKey(url, "s"));
                    item.put("name", name);
                    item.put("configName", configName);
                    item.put("url", url);
                    item.put("error", "");
                    item.put("custom", false);
                    scanned.put(item);
                }
            } catch (Exception e) {
                JSONObject item = new JSONObject();
                try {
                    item.put("key", "");
                    item.put("name", "");
                    item.put("configName", configName);
                    item.put("url", "");
                    item.put("error", shorten(e.getMessage()));
                    item.put("custom", false);
                    scanned.put(item);
                } catch (JSONException je) {
                    Log.w(TAG, "构造失败源条目出错: " + configName, je);
                }
            }
        }
        // tvbox 型订阅的 lives[] 也纳入本次扫描：先在锁内短暂读取订阅列表（不持锁做网络 I/O），
        // 下载解析全部在锁外完成，避免阻塞 handleSources/addSource/removeSource/merge 与前端轮询
        List<String[]> subConfigs = new ArrayList<>(); // {subName, subUrl, subKey}
        synchronized (liveSourcesLock) {
            JSONObject snap = loadSourcesCache();
            JSONArray subsSnap = snap != null ? snap.optJSONArray("subscriptions") : null;
            if (subsSnap != null) {
                for (int i = 0; i < subsSnap.length(); i++) {
                    JSONObject sub = subsSnap.optJSONObject(i);
                    if (sub == null || !"tvbox".equals(sub.optString("kind", ""))) continue;
                    String su = sub.optString("url", "");
                    if (!TextUtils.isEmpty(su)) {
                        subConfigs.add(new String[]{sub.optString("name", "订阅"), su, sub.optString("key", "")});
                    }
                }
            }
        }
        // 记录本次订阅配置拉取成功的订阅 key（用于「以本次为准」：拉取失败的 tvbox 订阅其上次生成的源不再保留）
        java.util.Set<String> subsOkKeys = new java.util.HashSet<>();
        appendSubscriptionScanned(scanned, subConfigs, subsOkKeys);

        // 锁内：合并自定义源（刷新不覆盖；与扫描同 url 的自定义源由扫描项代替，避免重复）并原子保存
        synchronized (liveSourcesLock) {
            JSONObject oldCache = loadSourcesCache();
            // tvbox 型订阅的 key 集合：仅这些订阅刷新时会重扫，拉取失败才丢弃其旧源
            java.util.Set<String> tvboxSubKeys = new java.util.HashSet<>();
            if (oldCache != null) {
                JSONArray subsArr = oldCache.optJSONArray("subscriptions");
                if (subsArr != null) {
                    for (int i = 0; i < subsArr.length(); i++) {
                        JSONObject sub = subsArr.optJSONObject(i);
                        if (sub != null && "tvbox".equals(sub.optString("kind", ""))) {
                            String k = sub.optString("key", "");
                            if (!k.isEmpty()) {
                                tvboxSubKeys.add(k);
                            }
                        }
                    }
                }
            }
            JSONArray list = new JSONArray();
            java.util.Set<String> scannedUrls = new java.util.HashSet<>();
            // 读取墓碑：用户删除过的扫描源 url 不再合并（避免刷新重建）
            java.util.Set<String> tombstones = new java.util.HashSet<>();
            if (oldCache != null) {
                JSONArray removedArr = oldCache.optJSONArray("removedUrls");
                if (removedArr != null) {
                    for (int i = 0; i < removedArr.length(); i++) {
                        String ru = removedArr.optString(i, "");
                        if (!ru.isEmpty()) {
                            tombstones.add(ru);
                        }
                    }
                }
            }
            for (int i = 0; i < scanned.length(); i++) {
                JSONObject o = scanned.optJSONObject(i);
                if (o == null) {
                    continue;
                }
                String u = normalizeUrl(o.optString("url", ""));
                if (!u.isEmpty()) {
                    // 命中墓碑的扫描源跳过（用户已删除）；先判断墓碑再记入 scannedUrls，
                    // 否则同 url 的自定义源会被误判为「已由扫描项提供」而丢弃
                    if (tombstones.contains(u)) {
                        continue;
                    }
                    // 同一地址在多个 tvbox 配置中出现时只保留第一条，避免同 key 重复条目
                    if (!scannedUrls.add(u)) {
                        continue;
                    }
                }
                list.put(o);
            }
            if (oldCache != null) {
                JSONArray oldList = oldCache.optJSONArray("list");
                if (oldList != null) {
                    for (int i = 0; i < oldList.length(); i++) {
                        JSONObject it = oldList.optJSONObject(i);
                        if (it != null && it.optBoolean("custom", false)) {
                            // 订阅生成的源（带 subKey）：仅当它属于 tvbox 型订阅且本次拉取失败时跳过（以本次为准）；
                            // list 型订阅（M3U/TXT 直链）刷新时不重扫，其源始终保留
                            String subKey = it.optString("subKey", "");
                            if (!subKey.isEmpty() && tvboxSubKeys.contains(subKey) && !subsOkKeys.contains(subKey)) {
                                continue;
                            }
                            String u2 = normalizeUrl(it.optString("url", ""));
                            if (!u2.isEmpty() && scannedUrls.contains(u2)) {
                                continue; // 同一地址已由扫描项提供，跳过自定义副本
                            }
                            list.put(it);
                        }
                    }
                }
                // 原子保存整个缓存对象：保留 subscriptions/removedUrls 等顶层字段
                try {
                    oldCache.put("list", list);
                    oldCache.put("lastUpdated", System.currentTimeMillis());
                } catch (JSONException je) {
                    Log.w(TAG, "更新直播源缓存字段失败", je);
                }
                saveCacheObject(oldCache);
            } else {
                saveSourcesCache(list, System.currentTimeMillis());
            }
        }
    }

    private String fetchResourcesJson() throws IOException {
        try {
            return HttpFetcher.fetch(RAW_RESOURCES_URL, null, CONFIG_TIMEOUT_MS, CONFIG_TIMEOUT_MS);
        } catch (IOException e) {
            Log.w(TAG, "GitHub raw 拉取 resources.json 失败，改用 CDN", e);
        }
        try {
            return HttpFetcher.fetch(CDN_RESOURCES_URL, null, CONFIG_TIMEOUT_MS, CONFIG_TIMEOUT_MS);
        } catch (IOException e) {
            Log.w(TAG, "CDN 拉取 resources.json 失败，改用加速代理", e);
        }
        return HttpFetcher.fetch(PROXY_RESOURCES_URL, null, CONFIG_TIMEOUT_MS, CONFIG_TIMEOUT_MS);
    }

    /**
     * 解析相对地址：TVBox 配置中 lives[].url 可能是相对配置文件地址的路径
     * （如 ./lib/tv/ipv6.m3u、/live/xx.m3u、//cdn.xx/x.m3u）。以配置文件的 URL 为基准拼接为绝对地址。
     * 采用手写拼接而非 java.net.URI，避免配置 URL 含中文域名时 URI.create 抛异常。
     */
    private static String resolveUrl(String base, String url) {
        if (TextUtils.isEmpty(url)) {
            return "";
        }
        String lower = url.toLowerCase();
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            return url;
        }
        if (TextUtils.isEmpty(base)) {
            return url;
        }
        int schemeEnd = base.indexOf("://");
        if (schemeEnd < 0) {
            return url;
        }
        // 协议相对地址 //host/path
        if (url.startsWith("//")) {
            return base.substring(0, schemeEnd + 1) + url;
        }
        int pathStart = base.indexOf('/', schemeEnd + 3);
        String origin = pathStart < 0 ? base : base.substring(0, pathStart);
        String basePath = pathStart < 0 ? "/" : base.substring(pathStart);
        // 根相对地址 /path
        if (url.startsWith("/")) {
            return origin + url;
        }
        // 普通相对地址：取配置文件的目录作为基准
        int lastSlash = basePath.lastIndexOf('/');
        String dir = lastSlash >= 0 ? basePath.substring(0, lastSlash + 1) : "/";
        return origin + normalizePath(dir + url);
    }

    /** 规范化路径中的 "." 与 ".." 段。 */
    private static String normalizePath(String path) {
        String[] parts = path.split("/");
        java.util.ArrayDeque<String> stack = new java.util.ArrayDeque<>();
        for (String p : parts) {
            if (p.isEmpty() || ".".equals(p)) {
                continue;
            }
            if ("..".equals(p)) {
                if (!stack.isEmpty()) {
                    stack.removeLast();
                }
            } else {
                stack.addLast(p);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (String p : stack) {
            sb.append('/').append(p);
        }
        if (path.endsWith("/")) {
            sb.append('/');
        }
        return sb.length() == 0 ? "/" : sb.toString();
    }

    private JSONObject loadSourcesCache() {
        if (!sourcesCacheFile.exists()) {
            return null;
        }
        try {
            JSONObject cache = new JSONObject(readFileAsString(sourcesCacheFile));
            ensureUniqueKeys(cache);
            if (!cache.has("removedUrls")) {
                cache.put("removedUrls", new JSONArray());
            }
            return cache;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 修复历史缓存中缺失/重复的 key：前端用 key 做勾选标识，重复 key 会导致勾选一个源时
     * 所有同 key 的源一起被勾选（「单选变成全选」）。缺失/重复的条目重新生成唯一 key：
     * 扫描项 s+hash(url)、自定义项 c+hash(url)，hash 冲突时追加 _1/_2… 后缀。
     */
    private static void ensureUniqueKeys(JSONObject cache) {
        if (cache == null) {
            return;
        }
        JSONArray list = cache.optJSONArray("list");
        if (list == null) {
            return;
        }
        java.util.Set<String> used = new java.util.HashSet<>();
        for (int i = 0; i < list.length(); i++) {
            JSONObject it = list.optJSONObject(i);
            if (it == null) {
                continue;
            }
            String url = it.optString("url", "");
            String key = it.optString("key", "");
            boolean hasUrl = url != null && !url.trim().isEmpty();
            if (!hasUrl || key.isEmpty() || used.contains(key)) {
                if (!hasUrl) {
                    // 无 url 的失败条目：生成占位 key（不含 url），保持每条唯一
                    key = "x" + i;
                } else {
                    key = sourceKey(url, it.optBoolean("custom", false) ? "c" : "s");
                    if (used.contains(key)) {
                        int n = 1;
                        while (used.contains(key + "_" + n)) {
                            n++;
                        }
                        key = key + "_" + n;
                    }
                }
                try {
                    it.put("key", key);
                } catch (JSONException ignored) { }
            }
            used.add(key);
        }
    }

    /** 原子保存整个缓存对象（保留 version/lastUpdated/removedUrls 等顶层字段）。 */
    private void saveCacheObject(JSONObject cache) {
        try {
            File tmp = new File(sourcesCacheFile.getParentFile(), sourcesCacheFile.getName() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(cache.toString().getBytes("UTF-8"));
                out.flush();
            }
            if (!tmp.renameTo(sourcesCacheFile)) {
                Log.e(TAG, "保存直播源缓存失败：重命名临时文件失败，保留临时文件 " + tmp.getName());
            }
        } catch (Exception e) {
            Log.e(TAG, "保存直播源缓存失败", e);
        }
    }

    /** 新缓存对象骨架（version/lastUpdated/list + 空 removedUrls/subscriptions），避免丢顶层字段。 */
    private static JSONObject newCacheObject(JSONArray list, long timestamp) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("version", 1);
        o.put("lastUpdated", timestamp);
        o.put("removedUrls", new JSONArray());
        o.put("subscriptions", new JSONArray());
        o.put("list", list);
        return o;
    }

    /**
     * 保存直播源缓存。统一走 saveCacheObject：若已有缓存文件则在其对象上替换 list/lastUpdated
     * 以保留 subscriptions / removedUrls 等顶层字段，避免「双写路径」把订阅和墓碑清空。
     */
    private void saveSourcesCache(JSONArray list, long timestamp) {
        JSONObject base = loadSourcesCache();
        try {
            JSONObject o = base != null ? base : newCacheObject(list, timestamp);
            if (base != null) {
                o.put("list", list);
                o.put("lastUpdated", timestamp);
                if (!o.has("removedUrls")) o.put("removedUrls", new JSONArray());
                if (!o.has("subscriptions")) o.put("subscriptions", new JSONArray());
            }
            saveCacheObject(o);
        } catch (Exception e) {
            Log.e(TAG, "保存直播源缓存失败", e);
        }
    }

    // ------------------------------------------------------------ 备份列表

    private String handleBackups() throws JSONException {
        synchronized (RemoteServerFileManager.tvFileLock) {
            JSONObject o = new JSONObject();
            o.put("code", 0);
            o.put("list", listBackups());
            return o.toString();
        }
    }

    private JSONArray listBackups() throws JSONException {
        List<File> files = new ArrayList<>();
        File[] all = RemoteServerFileManager.baseDir.listFiles();
        if (all != null) {
            for (File f : all) {
                if (f.isFile() && BACKUP_NAME.matcher(f.getName()).matches()) {
                    files.add(f);
                }
            }
        }
        Collections.sort(files, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return Long.compare(parseTs(b.getName()), parseTs(a.getName())); // 时间倒序
            }
        });
        JSONArray arr = new JSONArray();
        for (File f : files) {
            JSONObject o = new JSONObject();
            o.put("file", f.getName());
            o.put("time", parseTs(f.getName()));
            o.put("size", f.length());
            arr.put(o);
        }
        return arr;
    }

    private long parseTs(String name) {
        try {
            return Long.parseLong(name.substring(BACKUP_PREFIX.length()));
        } catch (Exception e) {
            return 0;
        }
    }

    // ------------------------------------------------------------ 应用/还原

    private String handleApply(String url, String name) throws JSONException {
        if (TextUtils.isEmpty(url)) {
            return errorJson("缺少直播列表地址");
        }
        String lowerUrl = url.toLowerCase();
        if (!lowerUrl.startsWith("http://") && !lowerUrl.startsWith("https://")) {
            return errorJson("该源地址为相对路径，请先点「刷新」重新获取源列表");
        }
        LiveListConverter.Result conv;
        try {
            HttpFetcher.Fetched fetched = HttpFetcher.fetchBytes(url, null, APPLY_CONNECT_TIMEOUT_MS, APPLY_READ_TIMEOUT_MS, LIVE_LIST_MAX_BYTES);
            conv = LiveListConverter.convert(fetched.data, fetched.charset);
        } catch (Exception e) {
            Log.e(TAG, "下载直播列表失败: " + url, e);
            return errorJson("下载直播列表失败：" + shorten(e.getMessage()));
        }
        if (conv.sourceCount == 0) {
            return errorJson("未解析到任何直播源（可能格式不支持或列表为空）");
        }
        synchronized (RemoteServerFileManager.tvFileLock) {
            try {
                String backup = backupCurrent();
                writeAtomic(tvFile, conv.text);
                cleanupBackups();
                JSONObject o = new JSONObject();
                o.put("code", "ok");
                o.put("msg", "已更新直播源");
                o.put("channelCount", conv.channelCount);
                o.put("sourceCount", conv.sourceCount);
                o.put("format", conv.format);
                o.put("backup", backup == null ? "" : backup);
                return o.toString();
            } catch (Exception e) {
                Log.e(TAG, "写入直播源失败", e);
                return errorJson("写入直播源失败：" + e.getMessage());
            }
        }
    }

    // ------------------------------------------------------------ 自定义源 / 合并

    /** 源 key：前缀（s=扫描、c=自定义）+ 归一化 url 的 hashCode 十六进制，稳定且不含逗号。 */
    private static String sourceKey(String url, String prefix) {
        return prefix + Integer.toHexString(normalizeUrl(url).hashCode());
    }

    /** 归一化 URL：trim 并去掉尾部斜杠（用于 key 与查重）。 */
    private static String normalizeUrl(String url) {
        if (url == null) {
            return "";
        }
        String s = url.trim();
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    /** 按 key 在源列表中查找（key 为空返回 null）。 */
    private static JSONObject findSourceByKey(JSONArray list, String key) {
        if (list == null || TextUtils.isEmpty(key)) {
            return null;
        }
        for (int i = 0; i < list.length(); i++) {
            JSONObject it = list.optJSONObject(i);
            if (it != null && key.equals(it.optString("key", ""))) {
                return it;
            }
        }
        return null;
    }

    /** 按归一化 url 在缓存中查找（用于 addSource 查重）。 */
    private static JSONObject findByUrl(JSONObject cache, String napi) {
        if (cache == null) {
            return null;
        }
        JSONArray list = cache.optJSONArray("list");
        if (list == null) {
            return null;
        }
        for (int i = 0; i < list.length(); i++) {
            JSONObject it = list.optJSONObject(i);
            if (it != null && napi.equals(normalizeUrl(it.optString("url", "")))) {
                return it;
            }
        }
        return null;
    }

    /** 统计分组结构中的 url 总数（用于判断列表是否解析出频道）。 */
    private static int countSources(List<LiveListConverter.Group> groups) {
        int n = 0;
        if (groups == null) {
            return 0;
        }
        for (LiveListConverter.Group g : groups) {
            for (LiveListConverter.ChannelEntry c : g.channels) {
                n += c.urls.size();
            }
        }
        return n;
    }

    /** 添加自定义源：校验 → 锁内查重 → 锁外受限探测 → 锁内二次查重后保存（探测超限/超时仍保存并标注未完整验证）。 */
    private String handleAddSource(String name, String url) throws JSONException {
        if (TextUtils.isEmpty(name)) {
            return errorJson("请输入源名称");
        }
        if (TextUtils.isEmpty(url)) {
            return errorJson("请输入源地址");
        }
        String lower = url.toLowerCase();
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return errorJson("仅支持 http/https 地址");
        }
        String napi = normalizeUrl(url);
        // ① 锁内查重（基于最新缓存）
        synchronized (liveSourcesLock) {
            if (findByUrl(loadSourcesCache(), napi) != null) {
                return errorJson("该源已存在");
            }
        }
        // ② 锁外受限探测：只下载前 2MB 判断可解析性，避免大列表与网络 I/O 长时间持锁
        String warn = "";
        try {
            HttpFetcher.Fetched f = HttpFetcher.fetchBytes(url, null,
                    ADD_SOURCE_PROBE_CONNECT_MS, ADD_SOURCE_PROBE_READ_MS, ADD_SOURCE_PROBE_MAX_BYTES);
            if (countSources(LiveListConverter.parse(f.data, f.charset)) == 0) {
                return errorJson("未能从该地址解析到任何直播源");
            }
        } catch (Exception e) {
            String m = e.getMessage() == null ? "" : e.getMessage();
            if (m.contains("Blocked non-public address")) {
                return errorJson("被安全策略拒绝：不支持内网/私有地址");
            }
            if (m.contains("Unsupported protocol")) {
                return errorJson("仅支持 http/https 协议");
            }
            if (m.contains("Response too large") || m.contains("timed out") || m.contains("timeout")) {
                warn = VERIFY_WARNING;
            } else {
                return errorJson("下载失败：" + shorten(m));
            }
        }
        // ③ 锁内二次查重（防 TOCTOU）后写入
        synchronized (liveSourcesLock) {
            JSONObject cache = loadSourcesCache();
            if (findByUrl(cache, napi) != null) {
                return errorJson("该源已存在");
            }
            JSONArray list = cache != null ? cache.optJSONArray("list") : new JSONArray();
            // 重新添加同地址的自定义源时撤销墓碑，让刷新也能重建该扫描源
            JSONArray removed = cache != null ? cache.optJSONArray("removedUrls") : null;
            if (removed != null) {
                for (int j = removed.length() - 1; j >= 0; j--) {
                    if (napi.equals(removed.optString(j, ""))) {
                        removed.remove(j);
                    }
                }
                cache.put("removedUrls", removed);
            }
            JSONObject item = new JSONObject();
            item.put("key", sourceKey(url, "c"));
            item.put("name", name);
            item.put("configName", name);
            item.put("url", url);
            item.put("error", warn);
            item.put("custom", true);
            list.put(item);
            if (cache != null) {
                cache.put("list", list);
                cache.put("removedUrls", removed != null ? removed : new JSONArray());
                saveCacheObject(cache);
            } else {
                JSONObject fresh = new JSONObject();
                fresh.put("version", 1);
                fresh.put("lastUpdated", 0L);
                fresh.put("removedUrls", new JSONArray());
                fresh.put("subscriptions", new JSONArray());
                fresh.put("list", list);
                saveCacheObject(fresh);
            }
            JSONObject o = new JSONObject();
            o.put("code", "ok");
            o.put("msg", warn.isEmpty() ? "已添加自定义源" : "已添加自定义源（未完整验证，可尝试应用）");
            if (!warn.isEmpty()) {
                o.put("saved", true);
                o.put("warning", warn);
            }
            return o.toString();
        }
    }

    // ------------------------------------------------------------ 直播源订阅

    /** 订阅条目 JSON 结构：{key, name, url}。url 可以是 tvbox 配置 / M3U / TXT 直链。 */
    private JSONArray getSubscriptions(JSONObject cache) throws JSONException {
        if (cache == null) {
            return new JSONArray();
        }
        JSONArray arr = cache.optJSONArray("subscriptions");
        return arr != null ? arr : new JSONArray();
    }

    /** GET /live/subscriptions */
    private String handleSubscriptions() throws JSONException {
        synchronized (liveSourcesLock) {
            JSONObject cache = loadSourcesCache();
            JSONObject o = new JSONObject();
            o.put("code", 0);
            o.put("list", getSubscriptions(cache));
            return o.toString();
        }
    }

    /**
     * POST /live/addSubscription {name,url}
     * 订阅即「把一个直播列表地址作为可应用源长期保存」：
     *  - M3U / TVBox txt 直链：受限探测解析出频道即保存为订阅，同时立即生成一个 custom 源条目；
     *  - tvbox 配置 JSON：解析 lives[]，每个列表项均保存为源（configName=订阅名），订阅本身保存配置地址，刷新时重扫 lives[]。
     */
    private String handleAddSubscription(String name, String url) throws JSONException {
        if (TextUtils.isEmpty(url)) {
            return errorJson("请输入订阅地址");
        }
        String lower = url.toLowerCase();
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return errorJson("仅支持 http/https 地址");
        }
        if (name == null || name.trim().isEmpty()) {
            name = "订阅源";
        }
        name = name.trim();
        final String fname = name;
        final String furl = url;
        // ① 锁内查重（订阅列表按 url）
        synchronized (liveSourcesLock) {
            JSONObject cache0 = loadSourcesCache();
            JSONArray subs0 = getSubscriptions(cache0);
            for (int i = 0; i < subs0.length(); i++) {
                JSONObject it = subs0.optJSONObject(i);
                if (it != null && normalizeUrl(furl).equals(normalizeUrl(it.optString("url", "")))) {
                    return errorJson("该订阅已存在：" + it.optString("name", ""));
                }
            }
        }
        // ② 锁外探测（短超时）：判断是 tvbox 配置还是直播列表
        boolean isTvboxConfig = false;
        List<String[]> liveEntries = new ArrayList<>(); // {name,url}
        try {
            HttpFetcher.Fetched f = HttpFetcher.fetchBytes(furl, null,
                    ADD_SOURCE_PROBE_CONNECT_MS, ADD_SOURCE_PROBE_READ_MS, ADD_SOURCE_PROBE_MAX_BYTES);
            String body = LiveListConverter.decode(f.data, f.charset);
            JSONObject cfg = null;
            try {
                cfg = new JSONObject(body);
            } catch (Exception ignored) {
            }
            JSONArray lives = cfg != null ? cfg.optJSONArray("lives") : null;
            if (lives != null) {
                // tvbox 配置：解析 lives[] 为源条目
                isTvboxConfig = true;
                for (int j = 0; j < lives.length(); j++) {
                    JSONObject live = lives.optJSONObject(j);
                    if (live == null) continue;
                    String lname = live.optString("name", "直播源");
                    String lurl = resolveUrl(furl, live.optString("url", ""));
                    if (!TextUtils.isEmpty(lurl)) {
                        liveEntries.add(new String[]{lname, lurl});
                    }
                }
                if (liveEntries.isEmpty()) {
                    return errorJson("该配置的 lives[] 中没有可用直播列表地址");
                }
            } else {
                // M3U / TXT 直链：解析出频道即视为有效
                if (countSources(LiveListConverter.parse(f.data, f.charset)) == 0) {
                    return errorJson("未能从该地址解析到任何直播源（既不是 tvbox 配置也不是 M3U/TXT 列表）");
                }
                liveEntries.add(new String[]{fname, furl});
            }
        } catch (Exception e) {
            String m = e.getMessage() == null ? "" : e.getMessage();
            if (m.contains("Blocked non-public address")) {
                return errorJson("被安全策略拒绝：不支持内网/私有地址");
            }
            return errorJson("下载失败：" + shorten(m));
        }
        // ③ 锁内写入：订阅 + 源条目（custom，configName=订阅名）
        synchronized (liveSourcesLock) {
            JSONObject cache = loadSourcesCache();
            JSONArray subs = getSubscriptions(cache);
            // 双重查重（防 TOCTOU）
            for (int i = 0; i < subs.length(); i++) {
                JSONObject it = subs.optJSONObject(i);
                if (it != null && normalizeUrl(furl).equals(normalizeUrl(it.optString("url", "")))) {
                    return errorJson("该订阅已存在");
                }
            }
            JSONObject sub = new JSONObject();
            String subKey = sourceKey(furl, "b");
            {
                java.util.Set<String> usedSubKeys = new java.util.HashSet<>();
                for (int i = 0; i < subs.length(); i++) {
                    JSONObject e = subs.optJSONObject(i);
                    if (e != null) usedSubKeys.add(e.optString("key", ""));
                }
                if (usedSubKeys.contains(subKey)) {
                    int n = 1;
                    while (usedSubKeys.contains(subKey + "_" + n)) n++;
                    subKey = subKey + "_" + n;
                }
            }
            sub.put("key", subKey);
            sub.put("name", fname);
            sub.put("url", furl);
            sub.put("kind", isTvboxConfig ? "tvbox" : "list");
            subs.put(sub);

            if (cache == null) {
                cache = new JSONObject();
                cache.put("version", 1);
                cache.put("lastUpdated", 0L);
                cache.put("removedUrls", new JSONArray());
            }
            cache.put("subscriptions", subs);
            JSONArray list = cache.optJSONArray("list");
            if (list == null) {
                list = new JSONArray();
                cache.put("list", list);
            }
            // 撤销命中墓碑的同地址（重新订阅即恢复）
            JSONArray removed = cache.optJSONArray("removedUrls");
            if (removed != null) {
                for (int j = removed.length() - 1; j >= 0; j--) {
                    boolean match = false;
                    for (String[] e : liveEntries) {
                        if (normalizeUrl(e[1]).equals(removed.optString(j, ""))) { match = true; break; }
                    }
                    if (normalizeUrl(furl).equals(removed.optString(j, ""))) match = true;
                    if (match) removed.remove(j);
                }
                cache.put("removedUrls", removed);
            }
            int added = 0;
            java.util.Set<String> existingUrls = new java.util.HashSet<>();
            for (int i = 0; i < list.length(); i++) {
                JSONObject it = list.optJSONObject(i);
                if (it != null) existingUrls.add(normalizeUrl(it.optString("url", "")));
            }
            for (String[] e : liveEntries) {
                String nu = normalizeUrl(e[1]);
                if (nu.isEmpty() || existingUrls.contains(nu)) continue;
                JSONObject item = new JSONObject();
                item.put("key", sourceKey(e[1], "c"));
                item.put("name", e[0]);
                item.put("configName", fname + (isTvboxConfig ? "" : "（订阅）"));
                item.put("url", e[1]);
                item.put("error", "");
                item.put("custom", true);
                item.put("subKey", subKey);
                list.put(item);
                existingUrls.add(nu);
                added++;
            }
            saveCacheObject(cache);
            JSONObject o = new JSONObject();
            o.put("code", "ok");
            o.put("msg", "已添加订阅「" + fname + "」，生成 " + added + " 个源" + (added == 0 ? "（地址可能已存在）" : ""));
            return o.toString();
        }
    }

    /** POST /live/removeSubscription {key}：删除订阅并移除其生成的 custom 源条目。 */
    private String handleRemoveSubscription(String key) throws JSONException {
        if (TextUtils.isEmpty(key)) {
            return errorJson("缺少订阅标识");
        }
        synchronized (liveSourcesLock) {
            JSONObject cache = loadSourcesCache();
            JSONArray subs = getSubscriptions(cache);
            JSONObject target = null;
            for (int i = 0; i < subs.length(); i++) {
                JSONObject it = subs.optJSONObject(i);
                if (it != null && key.equals(it.optString("key", ""))) {
                    target = it;
                    subs.remove(i);
                    break;
                }
            }
            if (target == null) {
                return errorJson("订阅不存在");
            }
            String subName = target.optString("name", "");
            String subUrl = target.optString("url", "");
            cache.put("subscriptions", subs);
            // 移除该订阅生成的源条目：优先按 subKey 精确匹配（避免误删同名手动自定义源）；
            // 历史条目（无 subKey）再按 configName / url 兜底
            JSONArray list = cache.optJSONArray("list");
            if (list != null) {
                for (int i = list.length() - 1; i >= 0; i--) {
                    JSONObject it = list.optJSONObject(i);
                    if (it == null || !it.optBoolean("custom", false)) continue;
                    String sk = it.optString("subKey", "");
                    boolean matched;
                    if (!sk.isEmpty()) {
                        matched = key.equals(sk);
                    } else {
                        String cn = it.optString("configName", "");
                        boolean byName = subName.equals(cn) || (subName + "（订阅）").equals(cn);
                        boolean byUrl = normalizeUrl(it.optString("url", "")).equals(normalizeUrl(subUrl));
                        matched = byName || byUrl;
                    }
                    if (matched) {
                        list.remove(i);
                    }
                }
                cache.put("list", list);
            }
            saveCacheObject(cache);
            JSONObject o = new JSONObject();
            o.put("code", "ok");
            o.put("msg", "已删除订阅「" + subName + "」");
            return o.toString();
        }
    }

    /** 刷新时把 tvbox 型订阅的 lives[] 也纳入扫描（生成扫描源）。纯锁外执行：传入已读取的订阅配置 {name,url}。 */
    private void appendSubscriptionScanned(JSONArray scanned, List<String[]> subConfigs, java.util.Set<String> subsOkKeys) {
        if (subConfigs == null) return;
        for (String[] sub : subConfigs) {
            if (sub == null || sub.length < 2) continue;
            String subName = sub[0];
            String subUrl = sub[1];
            String subKey = sub.length > 2 ? sub[2] : "";
            if (TextUtils.isEmpty(subUrl)) continue;
            try {
                HttpFetcher.Fetched f = HttpFetcher.fetchBytes(subUrl, null, CONFIG_TIMEOUT_MS, CONFIG_TIMEOUT_MS);
                String body = LiveListConverter.decode(f.data, f.charset);
                JSONObject cfg = new JSONObject(body);
                JSONArray lives = cfg.optJSONArray("lives");
                if (lives == null) continue;
                if (!subKey.isEmpty()) subsOkKeys.add(subKey);
                for (int j = 0; j < lives.length(); j++) {
                    JSONObject live = lives.optJSONObject(j);
                    if (live == null) continue;
                    String lname = live.optString("name", "直播源");
                    String lurl = resolveUrl(subUrl, live.optString("url", ""));
                    if (TextUtils.isEmpty(lurl)) continue;
                    JSONObject item = new JSONObject();
                    item.put("key", sourceKey(lurl, "s"));
                    item.put("name", lname);
                    item.put("configName", subName);
                    item.put("url", lurl);
                    item.put("error", "");
                    item.put("custom", false);
                    scanned.put(item);
                }
            } catch (Exception e) {
                Log.w(TAG, "订阅直播配置解析失败: " + subUrl, e);
            }
        }
    }

    /**
     * 删除源（任意源均可删除）：
     *  - 自定义源（custom=true）：直接从列表移除；
     *  - 扫描源（来自 awesome-zhuiju-free tvbox 配置）：移除同时把其归一化 url 写入「墓碑」
     *    （live_sources.json 顶层 removedUrls 数组），后续刷新合并时跳过，避免被自动重建。
     *    恢复途径：用同地址重新添加自定义源（撤销墓碑）。
     */
    private String handleRemoveSource(String key) throws JSONException {
        if (TextUtils.isEmpty(key)) {
            return errorJson("缺少源标识");
        }
        synchronized (liveSourcesLock) {
            JSONObject cache = loadSourcesCache();
            JSONArray list = cache != null ? cache.optJSONArray("list") : new JSONArray();
            for (int i = 0; i < list.length(); i++) {
                JSONObject it = list.optJSONObject(i);
                if (it == null || !key.equals(it.optString("key", ""))) {
                    continue;
                }
                String url = it.optString("url", "");
                list.remove(i);
                JSONArray removed = cache != null ? cache.optJSONArray("removedUrls") : null;
                if (removed == null) {
                    removed = new JSONArray();
                }
                if (!it.optBoolean("custom", false) && !TextUtils.isEmpty(normalizeUrl(url))) {
                    // 扫描源写入墓碑（去重）
                    String nu = normalizeUrl(url);
                    boolean exists = false;
                    for (int j = 0; j < removed.length(); j++) {
                        if (nu.equals(removed.optString(j, ""))) { exists = true; break; }
                    }
                    if (!exists) {
                        removed.put(nu);
                    }
                }
                if (cache != null) {
                    cache.put("list", list);
                    cache.put("removedUrls", removed);
                    // 原子写整个缓存对象（保留 version/lastUpdated）
                    saveCacheObject(cache);
                } else {
                    saveSourcesCache(list, System.currentTimeMillis());
                }
                JSONObject o = new JSONObject();
                o.put("code", "ok");
                o.put("msg", it.optBoolean("custom", false) ? "已删除源" : "已删除源（刷新时不会再出现）");
                return o.toString();
            }
            return errorJson("源不存在");
        }
    }
    /** 合并勾选的多个源为一个列表并应用（按源分区；单源失败跳过并报告）。 */
    private String handleMerge(String keys) throws JSONException {
        if (TextUtils.isEmpty(keys)) {
            return errorJson("请先勾选要合并的源");
        }
        String[] parts = keys.split(",");
        if (parts.length > MERGE_MAX_SOURCES) {
            return errorJson("一次最多合并 " + MERGE_MAX_SOURCES + " 个源");
        }
        List<JSONObject> picked = new ArrayList<>();
        synchronized (liveSourcesLock) {
            JSONObject cache = loadSourcesCache();
            JSONArray list = cache != null ? cache.optJSONArray("list") : new JSONArray();
            Set<String> seenKeys = new HashSet<>();
            for (String k : parts) {
                String key = k.trim();
                if (key.isEmpty() || !seenKeys.add(key)) {
                    continue; // 空 key 或重复勾选跳过，避免同一源重复下载合并
                }
                JSONObject it = findSourceByKey(list, key);
                if (it != null) {
                    picked.add(it);
                }
            }
        }
        if (picked.isEmpty()) {
            return errorJson("没有匹配到所选源");
        }
        JSONArray failed = new JSONArray();
        List<LiveListConverter.ParsedSource> sources = new ArrayList<>();
        for (JSONObject it : picked) {
            String name = it.optString("name", "源");
            String url = it.optString("url", "");
            if (TextUtils.isEmpty(url)) {
                failed.put(name + ": 地址为空");
                continue;
            }
            try {
                HttpFetcher.Fetched f = HttpFetcher.fetchBytes(url, null,
                        APPLY_CONNECT_TIMEOUT_MS, APPLY_READ_TIMEOUT_MS, LIVE_LIST_MAX_BYTES);
                List<LiveListConverter.Group> groups = LiveListConverter.parse(f.data, f.charset);
                if (countSources(groups) == 0) {
                    failed.put(name + ": 未解析到任何频道");
                    continue;
                }
                // 只保留已解析结构，不保留原始 byte[]，控制多源大列表的内存峰值
                sources.add(new LiveListConverter.ParsedSource(name, groups));
            } catch (Exception e) {
                failed.put(name + ": " + shorten(e.getMessage()));
            }
        }
        if (sources.isEmpty()) {
            return errorJson("所选源全部失败，未能合并");
        }
        LiveListConverter.Result merged = LiveListConverter.mergeSources(sources);
        synchronized (RemoteServerFileManager.tvFileLock) {
            try {
                String backup = backupCurrent();
                writeAtomic(tvFile, merged.text);
                cleanupBackups();
                JSONObject o = new JSONObject();
                o.put("code", "ok");
                o.put("msg", "已合并 " + sources.size() + " 个源");
                o.put("channelCount", merged.channelCount);
                o.put("sourceCount", merged.sourceCount);
                o.put("backup", backup == null ? "" : backup);
                o.put("failed", failed);
                return o.toString();
            } catch (Exception e) {
                Log.e(TAG, "写入合并直播源失败", e);
                return errorJson("写入直播源失败：" + e.getMessage());
            }
        }
    }

    private String handleRestore(String file) throws JSONException {
        if (TextUtils.isEmpty(file)
                || !BACKUP_NAME.matcher(file).matches()
                || file.contains("/") || file.contains("\\") || file.contains("..")) {
            return errorJson("备份文件名非法");
        }
        synchronized (RemoteServerFileManager.tvFileLock) {
            File bak = new File(RemoteServerFileManager.baseDir, file);
            if (!bak.exists()) {
                return errorJson("备份不存在");
            }
            try {
                // 还原前把当前内容也备份一份，使「还原」本身可逆
                backupCurrent();
                copyAtomic(bak, tvFile);
                cleanupBackups();
                JSONObject o = new JSONObject();
                o.put("code", "ok");
                o.put("msg", "已还原到备份");
                o.put("time", parseTs(file));
                return o.toString();
            } catch (Exception e) {
                Log.e(TAG, "还原直播源失败", e);
                return errorJson("还原失败：" + e.getMessage());
            }
        }
    }

    /** 返回 code=error 的 JSON 字符串（用于需要返回 String 的内部方法）。 */
    private static String errorJson(String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("code", "error");
            o.put("msg", msg == null ? "" : msg);
        } catch (JSONException ignored) {
        }
        return o.toString();
    }

    /** 把当前 tv.txt 备份为 tv.txt.bak.<毫秒时间戳>，返回备份文件名（无源文件返回 null）。 */
    private String backupCurrent() throws IOException {
        if (!tvFile.exists()) {
            return null;
        }
        String stamp = new SimpleDateFormat("yyyyMMddHHmmssSSS", Locale.US).format(new Date());
        File bak = new File(RemoteServerFileManager.baseDir, BACKUP_PREFIX + stamp);
        copyFile(tvFile, bak);
        return bak.getName();
    }

    private void cleanupBackups() {
        JSONArray arr;
        try {
            arr = listBackups();
        } catch (JSONException e) {
            return;
        }
        for (int i = MAX_BACKUPS; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) {
                continue;
            }
            String f = o.optString("file", "");
            if (TextUtils.isEmpty(f) || !BACKUP_NAME.matcher(f).matches()) {
                continue;
            }
            //noinspection ResultOfMethodCallIgnored
            new File(RemoteServerFileManager.baseDir, f).delete();
        }
    }

    // ------------------------------------------------------------ 文件工具

    /** 原子写：写临时文件后同目录 rename 直接覆盖（Android/Linux rename(2) 覆盖语义），失败则保留临时文件并抛错。 */
    private void writeAtomic(File target, String text) throws IOException {
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(text.getBytes("UTF-8"));
            out.flush();
        }
        if (!tmp.renameTo(target)) {
            throw new IOException("重命名临时文件失败: " + tmp.getName());
        }
    }

    private void copyAtomic(File src, File target) throws IOException {
        writeAtomic(target, readFileAsString(src));
    }

    private void copyFile(File src, File dst) throws IOException {
        FileInputStream in = new FileInputStream(src);
        FileOutputStream out = new FileOutputStream(dst);
        try {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
            try {
                out.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** 读取文件为 UTF-8 字符串（限制最大 64MB，超出记日志并抛 IOException 保护内存）。 */
    private String readFileAsString(File f) throws IOException {
        long len = f.length();
        if (len > READ_FILE_MAX_BYTES) {
            Log.e(TAG, "文件过大，拒绝读取: " + f.getName() + " (" + len + " 字节)");
            throw new IOException("文件过大: " + f.getName() + " (" + len + " 字节)");
        }
        try (FileInputStream in = new FileInputStream(f);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), "UTF-8");
        }
    }

    private NanoHTTPD.Response jsonResponse(String text) {
        return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK,
                "application/json; charset=utf-8", text);
    }

    private NanoHTTPD.Response error(String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("code", "error");
            o.put("msg", msg);
        } catch (JSONException ignored) {
        }
        return jsonResponse(o.toString());
    }

    private static String shorten(String s) {
        if (s == null) {
            return "";
        }
        s = s.trim();
        return s.length() > 120 ? s.substring(0, 120) + "..." : s;
    }
}
