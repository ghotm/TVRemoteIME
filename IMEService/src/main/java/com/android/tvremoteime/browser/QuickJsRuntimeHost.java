package com.android.tvremoteime.browser;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.webkit.CookieManager;

import com.android.tvremoteime.http.HttpFetcher;
import com.android.tvremoteime.quickjs.QuickJsBootstrap;
import com.android.tvremoteime.quickjs.QuickJsNative;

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
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 进程级 QuickJS-NG 运行时宿主：单 JSRuntime + 每插件一个 JSContext；
 * 统一 ctx 工具桥（http/dom/video/navigate/episodes/qualities/storage/log），
 * 支持本地/远程 ES Module、超时、定时器、Page Agent 调用与调试日志。
 */
public final class QuickJsRuntimeHost implements PageAgentBridge {
    private static final String TAG = "QuickJsHost";
    private static final int MAX_MODULES = 100;
    private static final int MAX_REMOTE_MODULES = 50;
    private static final long MAX_MODULE_BYTES = 2L * 1024 * 1024;
    private static final long MAX_REMOTE_TOTAL_BYTES = 10L * 1024 * 1024;

    private static volatile QuickJsRuntimeHost INSTANCE;

    private final Context appContext;
    private final PluginStore pluginStore;
    private final HandlerThread hostThread;
    private final Handler hostHandler;
    private final ExecutorService ioExecutor = Executors.newFixedThreadPool(4);
    private final ScheduledExecutorService timerExecutor = Executors.newScheduledThreadPool(3);
    private final DebugLogStore debugLog = DebugLogStore.getInstance();

    private volatile PageAgentBridge pageBridge;

    private long runtimePtr = 0;
    private final Map<Integer, ContextEntry> contexts = new HashMap<>();
    private final Map<String, ContextEntry> pluginContexts = new HashMap<>();
    private final AtomicInteger contextSeq = new AtomicInteger(1);
    private final AtomicInteger callSeq = new AtomicInteger(1);
    private final Map<String, PendingInvocation> pending = new HashMap<>();
    private final Map<String, ScheduledFuture<?>> timers = new HashMap<>();
    private final Map<String, ArrayDeque<Long>> requestTimes = new HashMap<>();
    private int inFlightRequests = 0;

    public interface Callback {
        void onResult(boolean ok, String payloadJson, String code, String message, String stack);
    }

    private static final class ContextEntry {
        final int id;
        final String pluginId;
        final String version;
        final JSONObject manifest;
        long ptr;
        boolean ready;
        final Set<String> remoteDeclared = new HashSet<>();
        final Set<String> loadedModules = new HashSet<>();
        final long createdAt = System.currentTimeMillis();
        int ctxEpoch = 1;

        ContextEntry(int id, String pluginId, String version, JSONObject manifest) {
            this.id = id;
            this.pluginId = pluginId;
            this.version = version;
            this.manifest = manifest;
        }
    }

    private static final class PendingInvocation {
        final String callId;
        final int contextId;
        final Callback callback;
        ScheduledFuture<?> timeout;
        boolean settled;

        PendingInvocation(String callId, int contextId, Callback callback) {
            this.callId = callId;
            this.contextId = contextId;
            this.callback = callback;
        }
    }

    private QuickJsRuntimeHost(Context context) {
        this.appContext = context.getApplicationContext();
        this.pluginStore = new PluginStore(this.appContext);
        this.hostThread = new HandlerThread("quickjs-host");
        this.hostThread.start();
        this.hostHandler = new Handler(hostThread.getLooper());
        this.hostHandler.post(new Runnable() {
            @Override public void run() {
                QuickJsNative.nativeSetHost(QuickJsRuntimeHost.this);
                runtimePtr = QuickJsNative.nativeCreateRuntime();
                if (runtimePtr == 0) {
                    Log.e(TAG, "创建 QuickJS runtime 失败");
                }
            }
        });
    }

    public static QuickJsRuntimeHost getInstance(Context context) {
        if (INSTANCE == null) {
            synchronized (QuickJsRuntimeHost.class) {
                if (INSTANCE == null) INSTANCE = new QuickJsRuntimeHost(context);
            }
        }
        return INSTANCE;
    }

    public void setPageBridge(PageAgentBridge bridge) {
        this.pageBridge = bridge;
    }

    public void clearPageBridge(PageAgentBridge bridge) {
        if (this.pageBridge == bridge) this.pageBridge = null;
    }

    // ------------------------------------------------------------ 页面桥（Host 自身也实现 PageAgentBridge 供 bootstrap 访问）

    @Override public JSONObject pageEnv() {
        PageAgentBridge b = pageBridge;
        if (b != null) {
            try {
                JSONObject e = b.pageEnv();
                if (e != null) return e;
            } catch (Exception ignored) { }
        }
        return new JSONObject();
    }

    @Override public JSONObject callPage(String op, JSONObject args) throws Exception {
        PageAgentBridge b = pageBridge;
        if (b == null || !b.isPageReady()) throw new IOException("page-not-ready");
        return b.callPage(op, args);
    }

    @Override public boolean isPageReady() {
        PageAgentBridge b = pageBridge;
        return b != null && b.isPageReady();
    }

    @Override public String currentPluginId() {
        PageAgentBridge b = pageBridge;
        return b == null ? "" : b.currentPluginId();
    }

    // ------------------------------------------------------------ 对外调用

    public void callExport(final String pluginId, final String exportName, final String argsJson,
                           final String mode, final String method, final String group,
                           final String paramsJson, final long timeoutMs, final Callback callback) {
        hostHandler.post(new Runnable() {
            @Override public void run() {
                ContextEntry entry = ensureContext(pluginId);
                if (entry == null) {
                    callback.onResult(false, "", "plugin-not-loaded", "插件上下文不可用", "");
                    return;
                }
                String callId = "c" + entry.id + "_" + callSeq.getAndIncrement();
                final PendingInvocation inv = new PendingInvocation(callId, entry.id, callback);
                pending.put(callId, inv);
                if (timeoutMs > 0) {
                    inv.timeout = timerExecutor.schedule(new Runnable() {
                        @Override public void run() {
                            hostHandler.post(new Runnable() {
                                @Override public void run() {
                                    PendingInvocation p = pending.remove(callId);
                                    if (p == null || p.settled) return;
                                    p.settled = true;
                                    p.callback.onResult(false, "", "capability-timeout", "插件调用超时", "");
                                }
                            });
                        }
                    }, timeoutMs, TimeUnit.MILLISECONDS);
                }
                JSONObject env = new JSONObject();
                try {
                    PageAgentBridge pb = pageBridge;
                    if (pb != null && pluginId.equals(pb.currentPluginId())) {
                        JSONObject pe = pageEnv();
                        if (pe != null) {
                            Iterator<String> it = pe.keys();
                            while (it.hasNext()) {
                                String k = it.next();
                                env.put(k, pe.opt(k));
                            }
                        }
                    }
                    JSONObject p = new JSONObject();
                    p.put("id", entry.pluginId);
                    p.put("version", entry.version);
                    env.put("plugin", p);
                    if (!env.has("pageUrl")) env.put("pageUrl", "");
                    if (!env.has("prevUrl")) env.put("prevUrl", "");
                    if (!env.has("host")) env.put("host", "");
                    if (!env.has("channelKey")) env.put("channelKey", "");
                } catch (JSONException ignored) { }
                debugLog.add(pluginId, mode, "invoke", exportName, "", "", "", "");
                QuickJsNative.nativeCallExport(entry.ptr, callId, exportName,
                        argsJson == null ? "[]" : argsJson, env.toString(), mode, method, group,
                        paramsJson == null ? "{}" : paramsJson);
            }
        });
    }

    public void deliverEvent(final String pluginId, final String eventJson) {
        hostHandler.post(new Runnable() {
            @Override public void run() {
                ContextEntry e = pluginContexts.get(pluginId);
                if (e == null || e.ptr == 0) return;
                try { QuickJsNative.nativeDeliverEvent(e.ptr, eventJson); } catch (Throwable t) { Log.w(TAG, "deliverEvent", t); }
            }
        });
    }

    public void notifyPageReady(final String pluginId, final int pageEpoch) {
        if (pluginId == null || pluginId.isEmpty()) return;
        hostHandler.post(new Runnable() {
            @Override public void run() {
                ContextEntry e = pluginContexts.get(pluginId);
                if (e == null) {
                    // 触发懒创建；创建后由 callExport 的 ensureContext 处理
                    e = ensureContext(pluginId);
                }
                if (e == null) return;
                if (hasCapability(e, "onPageLoaded")) {
                    callExportInternal(e, "onPageLoaded", "[]", "player", "", "", "{}", 10000, null);
                }
                if (hasCapability(e, "pickVideo")) {
                    callExportInternal(e, "pickVideo", "[]", "player", "", "", "{}", 5000, null);
                }
            }
        });
    }

    private void callExportInternal(ContextEntry e, String exp, String argsJson, String mode,
                                    String method, String group, String paramsJson, long timeout, Callback cb) {
        String callId = "i" + e.id + "_" + callSeq.getAndIncrement();
        PendingInvocation inv = new PendingInvocation(callId, e.id, cb == null ? new Callback() {
            @Override public void onResult(boolean ok, String payloadJson, String code, String message, String stack) { }
        } : cb);
        pending.put(callId, inv);
        if (timeout > 0) {
            inv.timeout = timerExecutor.schedule(new Runnable() {
                @Override public void run() {
                    hostHandler.post(new Runnable() {
                        @Override public void run() {
                            PendingInvocation p = pending.remove(callId);
                            if (p == null || p.settled) return;
                            p.settled = true;
                            p.callback.onResult(false, "", "capability-timeout", "插件调用超时", "");
                        }
                    });
                }
            }, timeout, TimeUnit.MILLISECONDS);
        }
        JSONObject env = new JSONObject();
        try {
            PageAgentBridge pb = pageBridge;
            if (pb != null && e.pluginId.equals(pb.currentPluginId())) {
                JSONObject pe = pageEnv();
                if (pe != null) {
                    Iterator<String> it = pe.keys();
                    while (it.hasNext()) { String k = it.next(); env.put(k, pe.opt(k)); }
                }
            }
            JSONObject p = new JSONObject();
            p.put("id", e.pluginId);
            p.put("version", e.version);
            env.put("plugin", p);
        } catch (JSONException ignored) { }
        QuickJsNative.nativeCallExport(e.ptr, callId, exp, argsJson, env.toString(), mode, method, group, paramsJson);
    }

    public void invalidatePlugin(final String pluginId) {
        hostHandler.post(new Runnable() {
            @Override public void run() {
                ContextEntry e = pluginContexts.remove(pluginId);
                if (e != null) destroyEntry(e);
            }
        });
    }

    public void invalidateAll() {
        hostHandler.post(new Runnable() {
            @Override public void run() {
                for (ContextEntry e : new ArrayList<>(contexts.values())) destroyEntry(e);
                contexts.clear();
                pluginContexts.clear();
            }
        });
    }

    public boolean hasCapability(String pluginId, String cap) {
        try {
            ContextEntry e = pluginContexts.get(pluginId);
            if (e != null) return hasCapability(e, cap);
            JSONObject m = pluginStore.getManifest(pluginId);
            return hasCapability(m, cap);
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean hasCapability(ContextEntry e, String cap) {
        return hasCapability(e.manifest, cap);
    }

    private static boolean hasCapability(JSONObject m, String cap) {
        if (m == null) return false;
        if (!PluginStore.isApiCompatible(m.optInt("apiVersion", PluginStore.KERNEL_API_VERSION))
                || m.optInt("minKernel", 0) > PluginStore.KERNEL_VERSION) return false;
        JSONArray a = m.optJSONArray("capabilities");
        if (a == null) return false;
        for (int i = 0; i < a.length(); i++) if (cap.equals(a.optString(i))) return true;
        return false;
    }

    // ------------------------------------------------------------ 上下文管理（quickjs-host 线程）

    private ContextEntry ensureContext(String pluginId) {
        if (pluginId == null || pluginId.isEmpty()) return null;
        ContextEntry existing = pluginContexts.get(pluginId);
        if (existing != null && existing.ready) return existing;
        if (runtimePtr == 0) {
            Log.e(TAG, "runtime 未就绪");
            return null;
        }
        try {
            JSONObject manifest = pluginStore.getManifest(pluginId);
            if (!PluginStore.isApiCompatible(manifest.optInt("apiVersion", PluginStore.KERNEL_API_VERSION))
                    || manifest.optInt("minKernel", 0) > PluginStore.KERNEL_VERSION) {
                debugLog.add(pluginId, "player", "compat", "incompatible", "plugin-not-loaded", "API 不兼容", "", "incompatible");
                return null;
            }
            String version = manifest.optString("version", "0");
            ContextEntry entry = new ContextEntry(contextSeq.getAndIncrement(), pluginId, version, manifest);
            try { prefetchRemoteModules(entry, manifest); } catch (Exception e) {
                debugLog.add(pluginId, "player", "module", "import-network-failed", "import-network-failed", e.getMessage(), "", "");
                return null;
            }
            int ctxId = entry.id;
            long ptr = QuickJsNative.nativeCreateContext(runtimePtr, ctxId, QuickJsBootstrap.JS);
            if (ptr == 0) {
                debugLog.add(pluginId, "player", "context", "plugin-load-error", "plugin-load-error", "bootstrap 失败", "", "");
                return null;
            }
            entry.ptr = ptr;
            contexts.put(ctxId, entry);
            pluginContexts.put(pluginId, entry);
            String script = manifest.optString("script", "plugin.js");
            String entryModule = "plugin://" + pluginId + "@" + version + "/" + script;
            String res = QuickJsNative.nativeLoadEntry(ptr, entryModule);
            JSONObject r = new JSONObject(res == null ? "{}" : res);
            if (!r.optBoolean("ok", false)) {
                String code = r.optString("error", "plugin-load-error");
                String msg = r.optString("message", "插件加载失败");
                debugLog.add(pluginId, "player", "load", "plugin-load-error", code, msg, "", "");
                destroyEntry(entry);
                pluginContexts.remove(pluginId);
                return null;
            }
            entry.ready = true;
            debugLog.add(pluginId, "player", "context", "context-created", "", "version=" + version, "", "");
            return entry;
        } catch (Exception e) {
            Log.w(TAG, "创建插件上下文失败：" + pluginId, e);
            debugLog.add(pluginId, "player", "context", "plugin-load-error", "plugin-load-error", e.getMessage(), "", "");
            ContextEntry ce = pluginContexts.get(pluginId);
            if (ce != null) { destroyEntry(ce); pluginContexts.remove(pluginId); }
            return null;
        }
    }

    private void destroyEntry(ContextEntry e) {
        if (e == null) return;
        e.ready = false;
        contexts.remove(e.id);
        if (e.ptr != 0) {
            try { QuickJsNative.nativeDestroyContext(e.ptr); } catch (Throwable ignored) { }
            e.ptr = 0;
        }
    }

    // ------------------------------------------------------------ 远程模块预取 / 本地模块

    private void prefetchRemoteModules(ContextEntry entry, JSONObject manifest) throws IOException {
        JSONArray arr = manifest.optJSONArray("remoteModules");
        if (arr == null || arr.length() == 0) return;
        int ttl = manifest.optInt("remoteCacheTtlSec", 86400);
        File dir = pluginStore.getRemoteCacheDir(entry.pluginId);
        if (!dir.exists()) dir.mkdirs();
        long total = 0;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject rm = arr.optJSONObject(i);
            if (rm == null) continue;
            String rawUrl = rm.optString("url", "");
            String url = PluginStore.normalizeRemoteUrl(rawUrl);
            entry.remoteDeclared.add(url);
            String declaredSha = rm.optString("sha256", "").toLowerCase(Locale.ROOT);
            File cache = new File(dir, sha256Hex(url.getBytes("UTF-8")) + ".js");
            boolean useCache = false;
            if (cache.exists() && ttl > 0 && System.currentTimeMillis() - cache.lastModified() <= ttl * 1000L) {
                if (declaredSha.isEmpty() || declaredSha.equalsIgnoreCase(sha256Hex(readBytes(cache)))) useCache = true;
            }
            if (!useCache) {
                try {
                    HttpFetcher.Fetched f = HttpFetcher.fetchBytes(url, null, 10000, 15000, MAX_MODULE_BYTES);
                    if (f.status < 200 || f.status >= 300) throw new IOException("HTTP " + f.status);
                    if (f.data.length > MAX_MODULE_BYTES) throw new IOException("模块过大");
                    String actual = sha256Hex(f.data);
                    if (!declaredSha.isEmpty() && !declaredSha.equalsIgnoreCase(actual)) {
                        throw new IOException("import-integrity-failed");
                    }
                    writeBytes(cache, f.data);
                    total += f.data.length;
                } catch (Exception e) {
                    if (cache.exists()) {
                        if (!declaredSha.isEmpty() && !declaredSha.equalsIgnoreCase(sha256Hex(readBytes(cache)))) {
                            throw new IOException("import-integrity-failed");
                        }
                        debugLog.add(entry.pluginId, "player", "module", "remote-cache-stale-used", "remote-cache-stale-used", e.getMessage(), "", "");
                    } else {
                        throw new IOException(e.getMessage() == null ? "import-network-failed" : e.getMessage());
                    }
                }
            } else {
                total += cache.length();
            }
            if (total > MAX_REMOTE_TOTAL_BYTES) throw new IOException("modules-too-large");
        }
    }

    private static byte[] readBytes(File f) {
        try {
            FileInputStream in = new FileInputStream(f);
            try {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                return bos.toByteArray();
            } finally { try { in.close(); } catch (IOException ignored) { } }
        } catch (Exception e) { return new byte[0]; }
    }

    private static void writeBytes(File f, byte[] data) throws IOException {
        File parent = f.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        FileOutputStream out = new FileOutputStream(f);
        try { out.write(data); out.flush(); } finally { try { out.close(); } catch (IOException ignored) { } }
    }

    private static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (Exception e) { return ""; }
    }

    // ------------------------------------------------------------ JNI host 回调（quickjs-host 线程）

    public void onHostCall(final int contextId, final String callId, final String method, final String argsJson) {
        final ContextEntry entry = contexts.get(contextId);
        if (entry == null) return;
        ioExecutor.execute(new Runnable() {
            @Override public void run() {
                JSONObject result;
                boolean ok = true;
                String code = "";
                String message = "";
                try {
                    result = handleHostCall(entry, method, argsJson);
                    if (result != null && result.has("__error")) {
                        ok = false;
                        code = result.optString("code", "error");
                        message = result.optString("message", "失败");
                        result = null;
                    }
                } catch (Exception e) {
                    ok = false;
                    code = (e instanceof HostError) ? ((HostError) e).code : "plugin-error";
                    message = e.getMessage() == null ? e.toString() : e.getMessage();
                    result = null;
                }
                final String payload = ok ? (result == null ? "null" : result.toString())
                        : errorJson(code, message).toString();
                final boolean okFinal = ok;
                final String callIdFinal = callId;
                final int ctxFinal = contextId;
                hostHandler.post(new Runnable() {
                    @Override public void run() {
                        ContextEntry cur = contexts.get(ctxFinal);
                        if (cur == null || cur.ptr == 0) return;
                        try { QuickJsNative.nativeResolveHostCall(cur.ptr, callIdFinal, okFinal, payload); } catch (Throwable t) { Log.w(TAG, "resolveHostCall", t); }
                    }
                });
            }
        });
    }

    public String onHostCallSync(int contextId, String method, String argsJson) {
        if ("env.get".equals(method)) {
            JSONObject env = pageEnv();
            return env == null ? "{}" : env.toString();
        }
        if ("plugin.info".equals(method)) {
            ContextEntry e = contexts.get(contextId);
            if (e == null) return "{}";
            JSONObject o = new JSONObject();
            try { o.put("id", e.pluginId); o.put("version", e.version); } catch (JSONException ignored) { }
            return o.toString();
        }
        return "{}";
    }

    public void onInvocationSettled(int contextId, String callId, boolean ok, String payloadJson) {
        PendingInvocation p = pending.remove(callId);
        if (p == null || p.settled) return;
        p.settled = true;
        if (p.timeout != null) p.timeout.cancel(false);
        if (ok) {
            p.callback.onResult(true, payloadJson == null ? "null" : payloadJson, "", "", "");
        } else {
            String code = "plugin-error";
            String msg = "";
            String stack = "";
            try {
                JSONObject o = new JSONObject(payloadJson == null ? "{}" : payloadJson);
                code = o.optString("code", code);
                msg = o.optString("message", "");
                stack = o.optString("stack", "");
            } catch (Exception ignored) { }
            p.callback.onResult(false, "", code, msg, stack);
        }
    }

    public void onTimerSchedule(int contextId, long timerId, long delayMs, boolean repeat) {
        final int cid = contextId;
        final long tid = timerId;
        final ContextEntry e = contexts.get(contextId);
        if (e == null) return;
        String key = cid + ":" + tid;
        ScheduledFuture<?> old = timers.remove(key);
        if (old != null) old.cancel(false);
        long d = Math.max(10, delayMs);
        ScheduledFuture<?> f = timerExecutor.scheduleAtFixedRate(new Runnable() {
            @Override public void run() {
                hostHandler.post(new Runnable() {
                    @Override public void run() {
                        ContextEntry cur = contexts.get(cid);
                        if (cur == null || cur.ptr == 0) return;
                        try { QuickJsNative.nativeFireTimer(cur.ptr, tid); } catch (Throwable t) { Log.w(TAG, "fireTimer", t); }
                    }
                });
            }
        }, d, d, TimeUnit.MILLISECONDS);
        timers.put(key, f);
    }

    public void onTimerCancel(int contextId, long timerId) {
        String key = contextId + ":" + timerId;
        ScheduledFuture<?> f = timers.remove(key);
        if (f != null) f.cancel(false);
    }

    public String normalizeModule(int contextId, String baseName, String specifier) {
        try {
            ContextEntry e = contexts.get(contextId);
            if (e == null) return "";
            String spec = specifier == null ? "" : specifier.trim();
            String base = baseName == null ? "" : baseName;
            if (spec.startsWith("https://")) {
                String u = PluginStore.normalizeRemoteUrl(spec);
                return e.remoteDeclared.contains(u) ? u : "";
            }
            if (spec.startsWith("http://") || spec.startsWith("data:") || spec.startsWith("file:")) return "";
            if (base.startsWith("https://")) {
                if (!(spec.startsWith("./") || spec.startsWith("../"))) return "";
                URL b = new URL(base);
                URL r = new URL(b, spec);
                String u = PluginStore.normalizeRemoteUrl(r.toString());
                return e.remoteDeclared.contains(u) ? u : "";
            }
            if (base.startsWith("plugin://")) {
                if (!(spec.startsWith("./") || spec.startsWith("../"))) return "";
                int slash = base.indexOf('/', "plugin://".length());
                if (slash < 0) return "";
                String baseRel = base.substring(slash + 1);
                String rel = normalizeRel(baseRel, spec);
                if (rel == null || !(rel.endsWith(".js") || rel.endsWith(".mjs"))) return "";
                String prefix = base.substring(0, slash + 1);
                return prefix + rel;
            }
        } catch (Exception ignored) { }
        return "";
    }

    private static String normalizeRel(String baseRel, String spec) {
        List<String> parts = new ArrayList<>();
        int slash = baseRel.lastIndexOf('/');
        if (slash > 0) {
            for (String s : baseRel.substring(0, slash).split("/")) if (!s.isEmpty()) parts.add(s);
        }
        for (String s : spec.split("/")) {
            if (s.isEmpty() || ".".equals(s)) continue;
            if ("..".equals(s)) {
                if (parts.isEmpty()) return null;
                parts.remove(parts.size() - 1);
            } else parts.add(s);
        }
        if (parts.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) sb.append('/');
            sb.append(parts.get(i));
        }
        return sb.toString();
    }

    public String loadModule(int contextId, String moduleName) {
        try {
            ContextEntry e = contexts.get(contextId);
            if (e == null) return moduleError("context-destroyed", "上下文已销毁");
            if (moduleName == null || moduleName.isEmpty()) return moduleError("import-not-found", "模块名称为空");
            if (moduleName.startsWith("https://")) {
                String u = PluginStore.normalizeRemoteUrl(moduleName);
                if (!e.remoteDeclared.contains(u)) return moduleError("import-not-declared", moduleName);
                File cache = new File(pluginStore.getRemoteCacheDir(e.pluginId), sha256Hex(u.getBytes("UTF-8")) + ".js");
                if (!cache.exists()) return moduleError("import-network-failed", moduleName);
                if (cache.length() > MAX_MODULE_BYTES) return moduleError("module-too-large", moduleName);
                return moduleOk(new String(readBytes(cache), "UTF-8"));
            }
            if (moduleName.startsWith("plugin://")) {
                int slash = moduleName.indexOf('/', "plugin://".length());
                if (slash < 0) return moduleError("import-path-invalid", moduleName);
                String rel = moduleName.substring(slash + 1);
                String safe = rel;
                if (!(safe.endsWith(".js") || safe.endsWith(".mjs"))) return moduleError("import-path-invalid", moduleName);
                File f = pluginStore.getPluginFile(e.pluginId, safe);
                if (f == null || !f.exists()) return moduleError("import-not-found", moduleName);
                if (f.length() > MAX_MODULE_BYTES) return moduleError("module-too-large", moduleName);
                if (e.loadedModules.size() >= MAX_MODULES) return moduleError("too-many-modules", moduleName);
                e.loadedModules.add(moduleName);
                return moduleOk(new String(readBytes(f), "UTF-8"));
            }
            return moduleError("import-path-invalid", moduleName);
        } catch (Exception ex) {
            return moduleError("module-load-error", ex.getMessage() == null ? "模块加载失败" : ex.getMessage());
        }
    }

    private static String moduleOk(String source) {
        try {
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("source", source);
            return o.toString();
        } catch (JSONException e) { return "{\"ok\":false,\"error\":\"module-load-error\"}"; }
    }

    private static String moduleError(String code, String message) {
        try {
            JSONObject o = new JSONObject();
            o.put("ok", false);
            o.put("error", code);
            o.put("message", message == null ? "" : message);
            return o.toString();
        } catch (JSONException e) { return "{\"ok\":false,\"error\":\"module-load-error\"}"; }
    }

    private static JSONObject errorJson(String code, String message) {
        JSONObject o = new JSONObject();
        try { o.put("code", code); o.put("message", message == null ? "" : message); } catch (JSONException ignored) { }
        return o;
    }

    private static final class HostError extends Exception {
        final String code;
        HostError(String code, String msg) { super(msg); this.code = code; }
    }

    private JSONObject handleHostCall(ContextEntry entry, String method, String argsJson) throws Exception {
        JSONObject args;
        try { args = new JSONObject(argsJson == null || argsJson.trim().isEmpty() ? "{}" : argsJson); }
        catch (Exception e) { throw new HostError("invalid-args", "参数不是合法 JSON"); }
        String m = method == null ? "" : method.trim();
        if ("http.request".equals(m)) return handleHttp(entry, args);
        if ("storage.get".equals(m)) return handleStorageGet(entry, args);
        if ("storage.set".equals(m)) return handleStorageSet(entry, args);
        if ("log".equals(m)) {
            debugLog.log(entry.pluginId, "ctx", args.optString("message", ""));
            return new JSONObject();
        }
        if ("dom.query".equals(m)) return pageTool(entry, "dom.query", args);
        if ("dom.queryAll".equals(m)) return pageTool(entry, "dom.queryAll", args);
        if ("dom.click".equals(m)) return pageTool(entry, "dom.click", args);
        if ("dom.text".equals(m)) return pageTool(entry, "dom.text", args);
        if ("dom.attr".equals(m)) return pageTool(entry, "dom.attr", args);
        if ("dom.wait".equals(m)) return pageTool(entry, "dom.wait", args);
        if ("video.get".equals(m)) return pageTool(entry, "video.get", args);
        if ("video.play".equals(m)) return pageTool(entry, "video.play", args);
        if ("video.pause".equals(m)) return pageTool(entry, "video.pause", args);
        if ("video.seek".equals(m)) return pageTool(entry, "video.seek", args);
        if ("video.subscribe".equals(m)) return pageTool(entry, "video.subscribe", args);
        if ("navigate".equals(m)) return pageTool(entry, "navigate", args);
        if ("episodes.set".equals(m)) return pageTool(entry, "episodes.set", args);
        if ("qualities.set".equals(m)) return pageTool(entry, "qualities.set", args);
        throw new HostError("unknown-tool", "未知宿主工具：" + m);
    }

    private JSONObject pageTool(ContextEntry entry, String op, JSONObject args) throws Exception {
        PageAgentBridge b = pageBridge;
        if (b == null || !b.isPageReady() || !entry.pluginId.equals(b.currentPluginId())) {
            throw new HostError("page-not-ready", "当前没有该插件的页面");
        }
        JSONObject r = b.callPage(op, args);
        if (r == null) return new JSONObject();
        if (!r.optBoolean("ok", true)) {
            throw new HostError(r.optString("code", "page-error"), r.optString("message", "页面操作失败"));
        }
        Object res = r.opt("result");
        if (res == null || res == JSONObject.NULL) {
            JSONObject nul = new JSONObject();
            nul.put("__null", true);
            return nul;
        }
        if (res instanceof JSONObject) return (JSONObject) res;
        JSONObject wrap = new JSONObject();
        wrap.put("value", res);
        return wrap;
    }

    private JSONObject handleHttp(ContextEntry entry, JSONObject args) throws Exception {
        String url = args.optString("url", "");
        JSONObject opts = args.optJSONObject("opts");
        if (opts == null) opts = new JSONObject();
        String method = opts.optString("method", "GET").trim().toUpperCase(Locale.ROOT);
        if (!(method.equals("GET") || method.equals("HEAD") || method.equals("POST") || method.equals("PUT")
                || method.equals("DELETE") || method.equals("PATCH"))) {
            throw new HostError("invalid-args", "不支持的请求方法");
        }
        if (!(url.startsWith("http://") || url.startsWith("https://"))) throw new HostError("invalid-url", "仅支持 http/https");
        int timeout = opts.optInt("timeout", 15000);
        if (timeout < 1000) timeout = 1000;
        if (timeout > 60000) timeout = 60000;
        Map<String, String> headers = new HashMap<>();
        JSONObject h = opts.optJSONObject("headers");
        if (h != null) {
            Iterator<String> it = h.keys();
            while (it.hasNext()) {
                String k = it.next();
                String v = h.optString(k, "");
                if (k == null || k.isEmpty() || k.length() > 128 || v.length() > 8192) continue;
                String kl = k.toLowerCase(Locale.ROOT);
                if (kl.equals("host") || kl.equals("content-length") || kl.equals("connection")
                        || kl.equals("upgrade") || kl.equals("transfer-encoding") || kl.equals("cookie")) continue;
                if (k.indexOf('\r') >= 0 || k.indexOf('\n') >= 0 || v.indexOf('\r') >= 0 || v.indexOf('\n') >= 0) continue;
                headers.put(k, v);
            }
        }
        if (isDeclaredDomain(entry, url)) {
            try {
                String cookie = CookieManager.getInstance().getCookie(url);
                if (cookie != null && !cookie.isEmpty()) headers.put("Cookie", cookie);
            } catch (Exception ignored) { }
        }
        if (!allowRequest(entry.pluginId)) throw new HostError("rate-limited", "请求过于频繁");
        JSONObject out = new JSONObject();
        try {
            if (method.equals("GET") || method.equals("HEAD")) {
                HttpFetcher.Fetched f = HttpFetcher.fetchBytes(url, headers, timeout, timeout, HttpFetcher.MAX_RESPONSE_BYTES, method);
                out.put("ok", f.status >= 200 && f.status < 300);
                out.put("status", f.status);
                out.put("body", method.equals("HEAD") ? "" : new String(f.data, f.charset != null ? f.charset : "UTF-8"));
                if (!(f.status >= 200 && f.status < 300)) out.put("error", "HTTP " + f.status);
            } else {
                URL u = new URL(HttpFetcher.normalizeIdnPublic(url));
                HttpURLConnection conn = (HttpURLConnection) u.openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(timeout);
                conn.setReadTimeout(timeout);
                conn.setRequestMethod(method);
                conn.setRequestProperty("User-Agent", HttpFetcher.DEFAULT_UA);
                for (Map.Entry<String, String> e : headers.entrySet()) conn.setRequestProperty(e.getKey(), e.getValue());
                String body = opts.optString("body", "");
                if (body != null && !body.isEmpty()) {
                    conn.setDoOutput(true);
                    if (!headers.containsKey("Content-Type")) conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    byte[] data = body.getBytes("UTF-8");
                    if (data.length > 4 * 1024 * 1024) throw new HostError("invalid-args", "请求体过大");
                    OutputStream os = conn.getOutputStream();
                    try { os.write(data); } finally { os.close(); }
                }
                int code = conn.getResponseCode();
                InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                if (in != null) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        bos.write(buf, 0, n);
                        if (bos.size() > HttpFetcher.MAX_RESPONSE_BYTES) break;
                    }
                    in.close();
                }
                conn.disconnect();
                out.put("ok", code >= 200 && code < 400);
                out.put("status", code);
                out.put("body", new String(bos.toByteArray(), "UTF-8"));
                if (!(code >= 200 && code < 400)) out.put("error", "HTTP " + code);
            }
        } catch (Exception e) {
            out.put("ok", false);
            out.put("status", 0);
            out.put("body", "");
            out.put("error", e.getMessage() == null ? "请求失败" : e.getMessage());
        } finally {
            finishRequest(entry.pluginId);
        }
        return out;
    }

    private boolean allowRequest(String pluginId) {
        synchronized (requestTimes) {
            long now = System.currentTimeMillis();
            ArrayDeque<Long> q = requestTimes.get(pluginId);
            if (q == null) { q = new ArrayDeque<>(); requestTimes.put(pluginId, q); }
            while (!q.isEmpty() && now - q.peekFirst() > 60000) q.removeFirst();
            if (q.size() >= 30) return false;
            q.addLast(now);
            inFlightRequests++;
            return true;
        }
    }

    private void finishRequest(String pluginId) {
        synchronized (requestTimes) { if (inFlightRequests > 0) inFlightRequests--; }
    }

    private JSONObject handleStorageGet(ContextEntry entry, JSONObject args) throws Exception {
        String key = args.optString("key", "");
        if (key.isEmpty() || key.length() > 128 || key.indexOf('\r') >= 0 || key.indexOf('\n') >= 0) throw new HostError("invalid-key", "存储 key 无效");
        JSONObject st = loadStorage(entry.pluginId);
        Object v = st.opt(key);
        if (v == null) return new JSONObject();
        if (v instanceof JSONObject) return (JSONObject) v;
        JSONObject wrap = new JSONObject();
        wrap.put("value", v);
        return wrap;
    }

    private JSONObject handleStorageSet(ContextEntry entry, JSONObject args) throws Exception {
        String key = args.optString("key", "");
        if (key.isEmpty() || key.length() > 128 || key.indexOf('\r') >= 0 || key.indexOf('\n') >= 0) throw new HostError("invalid-key", "存储 key 无效");
        JSONObject st = loadStorage(entry.pluginId);
        Object value = args.opt("value");
        st.put(key, value == null ? JSONObject.NULL : value);
        byte[] data = st.toString().getBytes("UTF-8");
        if (data.length > 1024 * 1024) throw new HostError("storage-limit", "单插件存储超过 1MB 上限");
        File f = pluginStore.getStorageFile(entry.pluginId);
        File parent = f.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        writeBytes(f, data);
        return new JSONObject();
    }

    private JSONObject loadStorage(String pluginId) {
        File f = pluginStore.getStorageFile(pluginId);
        if (!f.exists()) return new JSONObject();
        try { return new JSONObject(new String(readBytes(f), "UTF-8")); } catch (Exception e) { return new JSONObject(); }
    }

    // ------------------------------------------------------------ 声明域

    private boolean isDeclaredDomain(ContextEntry entry, String url) {
        String host = hostOf(url);
        if (host.isEmpty()) return false;
        Set<String> domains = declaredDomains(entry);
        String h = host.toLowerCase(Locale.ROOT);
        for (String d : domains) {
            if (h.equals(d) || h.endsWith("." + d)) return true;
        }
        return false;
    }

    private Set<String> declaredDomains(ContextEntry entry) {
        Set<String> out = new HashSet<>();
        JSONArray ds = entry.manifest.optJSONArray("domains");
        if (ds != null) {
            for (int i = 0; i < ds.length(); i++) {
                String d = ds.optString(i, "").trim().toLowerCase(Locale.ROOT);
                if (!d.isEmpty()) out.add(d);
            }
        }
        JSONArray groups = entry.manifest.optJSONArray("groups");
        if (groups != null) {
            for (int i = 0; i < groups.length(); i++) {
                JSONObject g = groups.optJSONObject(i);
                if (g == null) continue;
                JSONArray chs = g.optJSONArray("channels");
                if (chs == null) continue;
                for (int j = 0; j < chs.length(); j++) {
                    JSONObject ch = chs.optJSONObject(j);
                    if (ch == null) continue;
                    addDomain(out, ch.optString("url", ""));
                    addDomain(out, ch.optString("loginUrl", ""));
                }
            }
        }
        JSONObject env = pageEnv();
        if (env != null) {
            String cur = env.optString("channelKey", "");
            if (cur.startsWith(entry.pluginId + ":")) {
                JSONObject ch = env.optJSONObject("channel");
                if (ch != null) {
                    addDomain(out, ch.optString("url", ""));
                    addDomain(out, ch.optString("loginUrl", ""));
                }
            }
        }
        return out;
    }

    private static void addDomain(Set<String> out, String url) {
        String h = hostOf(url);
        if (!h.isEmpty()) out.add(etldPlusOne(h));
    }

    private static String hostOf(String url) {
        try { return new URL(url).getHost().toLowerCase(Locale.ROOT); } catch (Exception e) { return ""; }
    }

    private static String etldPlusOne(String host) {
        String h = host == null ? "" : host.toLowerCase(Locale.ROOT);
        String[] p = h.split("\\.");
        if (p.length <= 2) return h;
        String last2 = p[p.length - 2] + "." + p[p.length - 1];
        if (last2.equals("co.uk") || last2.equals("com.cn") || last2.equals("com.hk") || last2.equals("co.jp")
                || last2.equals("co.kr") || last2.equals("com.tw") || last2.equals("com.au") || last2.equals("github.io")) {
            return p[p.length - 3] + "." + last2;
        }
        return last2;
    }
}
