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
    private final ExecutorService pageExecutor = Executors.newCachedThreadPool();
    private final ScheduledExecutorService timerExecutor = Executors.newScheduledThreadPool(3);
    private final DebugLogStore debugLog = DebugLogStore.getInstance();

    private volatile PageAgentBridge pageBridge;

    private long runtimePtr = 0;
    private final Map<Integer, ContextEntry> contexts = new HashMap<>();
    private final Map<String, ContextEntry> pluginContexts = new HashMap<>();
    private final AtomicInteger contextSeq = new AtomicInteger(1);
    private final AtomicInteger callSeq = new AtomicInteger(1);
    private final Map<String, PendingInvocation> pending = new HashMap<>();
    private final Map<String, List<ContextCallback>> contextWaiters = new HashMap<>();
    private volatile String lastPickVideoSummary = "";
    private final Map<String, ScheduledFuture<?>> timers = new HashMap<>();
    private final Map<String, ArrayDeque<Long>> requestTimes = new HashMap<>();
    private int inFlightRequests = 0;

    public interface Callback {
        void onResult(boolean ok, String payloadJson, String code, String message, String stack);
    }

    private interface ContextCallback {
        void onReady(ContextEntry e);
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
        volatile long lastUsedAt = createdAt;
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

    public static QuickJsRuntimeHost getCachedInstance() { return INSTANCE; }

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
                withContext(pluginId, new ContextCallback() {
                    @Override public void onReady(final ContextEntry entry) {
                        final Callback cb = callback == null ? null : new Callback() {
                            @Override public void onResult(boolean ok, String payloadJson, String code, String message, String stack) {
                                debugLog.add(pluginId, mode == null || mode.isEmpty() ? "player" : mode, "invoke",
                                        exportName + "-result", ok ? "" : (code == null ? "error" : code),
                                        ok ? "" : (message == null ? "" : message), stack == null ? "" : stack, "");
                                callback.onResult(ok, payloadJson, code, message, stack);
                            }
                        };
                        if (entry == null) {
                            if (cb != null) cb.onResult(false, "", "plugin-not-loaded", "插件上下文不可用", "");
                            return;
                        }
                        entry.lastUsedAt = System.currentTimeMillis();
                        String callId = "c" + entry.id + "_" + callSeq.getAndIncrement();
                        final PendingInvocation inv = new PendingInvocation(callId, entry.id, cb);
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
                        JSONObject env = buildEnvFor(entry);
                        debugLog.add(pluginId, mode, "invoke", exportName, "", "", "", "");
                        try {
                            QuickJsNative.nativeSetDeadline(runtimePtr, timeoutMs > 0 ? timeoutMs : 30000);
                            QuickJsNative.nativeCallExport(entry.ptr, callId, exportName,
                                    argsJson == null ? "[]" : argsJson, env.toString(), mode, method, group,
                                    paramsJson == null ? "{}" : paramsJson);
                        } catch (Throwable t) {
                            PendingInvocation p = pending.remove(callId);
                            if (p != null) { p.settled = true; if (p.timeout != null) p.timeout.cancel(false); }
                            callback.onResult(false, "", "plugin-error", t.getMessage() == null ? "调用失败" : t.getMessage(), "");
                        }
                    }
                });
            }
        });
    }

    private JSONObject buildEnvFor(ContextEntry entry) {
        JSONObject env = new JSONObject();
        try {
            PageAgentBridge pb = pageBridge;
            if (pb != null && entry.pluginId.equals(pb.currentPluginId())) {
                JSONObject pe = pageEnv();
                if (pe != null) {
                    Iterator<String> it = pe.keys();
                    while (it.hasNext()) { String k = it.next(); env.put(k, pe.opt(k)); }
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
            if (!env.has("uaMode")) env.put("uaMode", "mobile");
            if (!env.has("userAgent")) env.put("userAgent", "");
        } catch (JSONException ignored) { }
        return env;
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
        try {
            JSONObject m = pluginStore.getManifest(pluginId);
            if (m == null || !m.has("script")
                    || (!hasCapability(m, "onPageLoaded") && !hasCapability(m, "pickVideo"))) return;
        } catch (Exception e) { return; }
        hostHandler.post(new Runnable() {
            @Override public void run() {
                withContext(pluginId, new ContextCallback() {
                    @Override public void onReady(final ContextEntry e) {
                        if (e == null) return;
                        debugLog.add(e.pluginId, "player", "page", "page-ready", "", "pageEpoch=" + pageEpoch, "", "");
                        if (hasCapability(e, "onPageLoaded")) {
                            debugLog.add(e.pluginId, "player", "page", "onPageLoaded", "", "开始调用 pageEpoch=" + pageEpoch, "", "");
                            callExportInternal(e, "onPageLoaded", "[]", "player", "", "", "{}", 10000, new Callback() {
                                @Override public void onResult(boolean ok, String payloadJson, String code, String message, String stack) {
                                    debugLog.add(e.pluginId, "player", "page", "onPageLoaded-result",
                                            ok ? "ok" : (code == null ? "error" : code),
                                            ok ? "pageEpoch=" + pageEpoch : "pageEpoch=" + pageEpoch + " " + (message == null ? "" : message),
                                            stack == null ? "" : stack, "");
                                }
                            });
                        }
                        requestVideoPicker(e, "page-ready");
                    }
                });
            }
        });
    }

    /** 调用插件的 pickVideo 钩子，把返回的选择器或句柄交给 Page Agent 作为主 video。 */
    private void requestVideoPicker(final ContextEntry e, final String reason) {
        final String method;
        if (hasCapability(e, "pickVideo")) method = "pickVideo";
        else return;
        debugLog.add(e.pluginId, "player", "video", "pickVideo-request", "", reason == null ? "" : reason, "", "");
        callExportInternal(e, method, "[]", "player", "", "", "{}", 5000, new Callback() {
            @Override public void onResult(boolean ok, String payloadJson, String code, String message, String stack) {
                if (!ok) {
                    lastPickVideoSummary = "error:" + (code == null ? "" : code);
                    debugLog.add(e.pluginId, "player", "video", "pickVideo-result", code == null ? "error" : code,
                            "pickVideo 调用失败：" + (message == null ? "" : message), stack == null ? "" : stack, "");
                    return;
                }
                String trimmed = payloadJson == null ? "" : payloadJson.trim();
                if (trimmed.isEmpty() || "null".equals(trimmed) || trimmed.length() > 4096) {
                    lastPickVideoSummary = "fallback:empty";
                    debugLog.add(e.pluginId, "player", "video", "pickVideo-result", "empty",
                            "pickVideo 返回空，回退通用 video 查找", "", "");
                    return;
                }
                try {
                    Object v = new org.json.JSONTokener(trimmed).nextValue();
                    if (v == null || JSONObject.NULL.equals(v)) {
                        lastPickVideoSummary = "fallback:null";
                        debugLog.add(e.pluginId, "player", "video", "pickVideo-result", "null",
                                "pickVideo 未命中，回退通用 video 查找", "", "");
                        return;
                    }
                    if (!(v instanceof String || v instanceof JSONObject)) {
                        lastPickVideoSummary = "fallback:invalid-type";
                        debugLog.add(e.pluginId, "player", "video", "pickVideo-result", "invalid-type",
                                "pickVideo 返回值类型无效，回退通用 video 查找", "", "");
                        return;
                    }
                } catch (Exception ex) {
                    lastPickVideoSummary = "fallback:invalid-json";
                    debugLog.add(e.pluginId, "player", "video", "pickVideo-result", "invalid-json",
                            "pickVideo 返回结果无法解析，回退通用 video 查找", "", "");
                    return;
                }
                PageAgentBridge pb = pageBridge;
                if (pb != null && e.pluginId.equals(pb.currentPluginId())) {
                    pb.setVideoOverride(trimmed);
                    lastPickVideoSummary = "ok:" + trimmed;
                    debugLog.add(e.pluginId, "player", "video", "pickVideo-result", "ok",
                            "pickVideo 命中并应用：" + trimmed, "", "");
                } else {
                    lastPickVideoSummary = "stale";
                    debugLog.add(e.pluginId, "player", "video", "pickVideo-result", "stale",
                            "pickVideo 返回但页面已切换插件，忽略", "", "");
                }
            }
        });
    }

    public String getLastPickVideoSummary() { return lastPickVideoSummary; }

    /** 页面内容变化或打开播放浮层时，让插件重新选择主 video。reason 会记入调试日志。 */
    public void requestVideoPicker(final String pluginId, final String reason) {
        if (pluginId == null || pluginId.isEmpty()) return;
        hostHandler.post(new Runnable() {
            @Override public void run() {
                withContext(pluginId, new ContextCallback() {
                    @Override public void onReady(ContextEntry e) {
                        if (e != null) requestVideoPicker(e, reason);
                    }
                });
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
        QuickJsNative.nativeSetDeadline(runtimePtr, timeout > 0 ? timeout : 5000);
        QuickJsNative.nativeCallExport(e.ptr, callId, exp, argsJson, env.toString(), mode, method, group, paramsJson);
    }

    public void invalidatePlugin(final String pluginId) {
        hostHandler.post(new Runnable() {
            @Override public void run() {
                ContextEntry e = pluginContexts.remove(pluginId);
                if (e != null) destroyEntry(e);
                if (pageBridge != null && pluginId != null && pluginId.equals(pageBridge.currentPluginId())) {
                    // 更新/重建后若页面仍附着该插件，重放 onPageLoaded（插件应幂等）
                    notifyPageReady(pluginId, 0);
                }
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

    private void withContext(final String pluginId, final ContextCallback cb) {
        if (pluginId == null || pluginId.isEmpty()) { cb.onReady(null); return; }
        ContextEntry existing = pluginContexts.get(pluginId);
        if (existing != null && existing.ready) { cb.onReady(existing); return; }
        List<ContextCallback> waiters = contextWaiters.get(pluginId);
        if (waiters != null) {
            waiters.add(cb);
            return;
        }
        waiters = new ArrayList<>();
        waiters.add(cb);
        contextWaiters.put(pluginId, waiters);
        if (runtimePtr == 0) {
            Log.e(TAG, "runtime 未就绪");
            completeWaiters(pluginId, null);
            return;
        }
        try {
            JSONObject manifest = pluginStore.getManifest(pluginId);
            if (manifest == null) {
                completeWaiters(pluginId, null);
                return;
            }
            if (!PluginStore.isApiCompatible(manifest.optInt("apiVersion", PluginStore.KERNEL_API_VERSION))
                    || manifest.optInt("minKernel", 0) > PluginStore.KERNEL_VERSION) {
                debugLog.add(pluginId, "player", "compat", "incompatible", "plugin-not-loaded", "API 不兼容", "", "incompatible");
                completeWaiters(pluginId, null);
                return;
            }
            String version = manifest.optString("version", "0");
            final ContextEntry entry = new ContextEntry(contextSeq.getAndIncrement(), pluginId, version, manifest);
            JSONArray remotes = manifest.optJSONArray("remoteModules");
            if (remotes != null && remotes.length() > 0) {
                // 网络预取放到独立线程池，quickjs-host 线程不被网络阻塞
                ioExecutor.execute(new Runnable() {
                    @Override public void run() {
                        boolean ok = true;
                        try {
                            prefetchRemoteModules(entry, entry.manifest);
                        } catch (Exception ex) {
                            ok = false;
                            debugLog.add(entry.pluginId, "player", "module", "import-network-failed", "import-network-failed",
                                    ex.getMessage() == null ? "remote module prefetch failed" : ex.getMessage(), "", "");
                        }
                        final boolean prefetchOk = ok;
                        hostHandler.post(new Runnable() {
                            @Override public void run() {
                                if (!prefetchOk) { completeWaiters(entry.pluginId, null); return; }
                                createContextFromEntry(entry);
                            }
                        });
                    }
                });
            } else {
                createContextFromEntry(entry);
            }
        } catch (Exception e) {
            Log.w(TAG, "创建插件上下文失败：" + pluginId, e);
            debugLog.add(pluginId, "player", "context", "plugin-load-error", "plugin-load-error", e.getMessage(), "", "");
            completeWaiters(pluginId, null);
        }
    }

    private void createContextFromEntry(final ContextEntry entry) {
        ContextEntry already = pluginContexts.get(entry.pluginId);
        if (already != null && already.ready) { completeWaiters(entry.pluginId, already); return; }
        if (contexts.size() >= 8) evictOneContext();
        long ptr = QuickJsNative.nativeCreateContext(runtimePtr, entry.id, QuickJsBootstrap.JS);
        if (ptr == 0) {
            debugLog.add(entry.pluginId, "player", "context", "plugin-load-error", "plugin-load-error", "bootstrap 失败", "", "");
            completeWaiters(entry.pluginId, null);
            return;
        }
        entry.ptr = ptr;
        contexts.put(entry.id, entry);
        pluginContexts.put(entry.pluginId, entry);
        String script = entry.manifest.optString("script", "plugin.js");
        String entryModule = "plugin://" + entry.pluginId + "@" + entry.version + "/" + script;
        String res = QuickJsNative.nativeLoadEntry(ptr, entryModule);
        JSONObject r;
        try { r = new JSONObject(res == null ? "{}" : res); } catch (Exception e) { r = new JSONObject(); }
        if (!r.optBoolean("ok", false)) {
            String code = r.optString("error", "plugin-load-error");
            String msg = r.optString("message", "插件加载失败");
            debugLog.add(entry.pluginId, "player", "load", "plugin-load-error", code, msg, "", "");
            destroyEntry(entry);
            pluginContexts.remove(entry.pluginId);
            completeWaiters(entry.pluginId, null);
            return;
        }
        entry.ready = true;
        debugLog.add(entry.pluginId, "player", "context", "context-created", "", "version=" + entry.version, "", "");
        selfCheckExports(entry);
        completeWaiters(entry.pluginId, entry);
    }

    private void selfCheckExports(ContextEntry entry) {
        try {
            String script = entry.manifest.optString("script", "plugin.js");
            File f = pluginStore.getPluginFile(entry.pluginId, script);
            if (f == null || !f.exists()) return;
            String src = new String(readBytes(f), "UTF-8");
            java.util.Set<String> found = new java.util.HashSet<>();
            java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                    "(?m)^\\s*export\\s+(?:async\\s+)?(?:function|const|let|var|class)\\s+([A-Za-z_$][A-Za-z0-9_$]*)").matcher(src);
            while (m.find()) found.add(m.group(1));
            java.util.regex.Matcher m2 = java.util.regex.Pattern.compile(
                    "export\\s*\\{([^}]*)\\}").matcher(src);
            while (m2.find()) {
                for (String part : m2.group(1).split(",")) {
                    String p = part.trim();
                    if (p.isEmpty()) continue;
                    int as = p.toLowerCase(Locale.ROOT).indexOf(" as ");
                    if (as >= 0) p = p.substring(as + 4).trim();
                    if (!p.isEmpty()) found.add(p);
                }
            }
            java.util.Set<String> expected = new java.util.HashSet<>();
            JSONArray caps = entry.manifest.optJSONArray("capabilities");
            if (caps != null) for (int i = 0; i < caps.length(); i++) expected.add(caps.optString(i));
            JSONArray methods = entry.manifest.optJSONArray("methods");
            if (methods != null) for (int i = 0; i < methods.length(); i++) expected.add(methods.optString(i));
            for (String name : expected) {
                if (!found.contains(name)) {
                    debugLog.add(entry.pluginId, "player", "selfcheck", "declared-not-implemented", "declared-not-implemented", name, "", "not-implemented");
                }
            }
            for (String name : found) {
                if (!expected.contains(name)) {
                    debugLog.add(entry.pluginId, "player", "selfcheck", "implemented-not-declared", "implemented-not-declared", name, "", "");
                }
            }
        } catch (Exception ignored) { }
    }

    private void completeWaiters(String pluginId, ContextEntry entry) {
        List<ContextCallback> ws = contextWaiters.remove(pluginId);
        if (ws == null) return;
        for (ContextCallback w : ws) {
            try { w.onReady(entry); } catch (Exception e) { Log.w(TAG, "context waiter", e); }
        }
    }

    private void evictOneContext() {
        String pagePlugin = pageBridge == null ? "" : pageBridge.currentPluginId();
        ContextEntry victim = null;
        for (ContextEntry e : contexts.values()) {
            if (e.pluginId.equals(pagePlugin)) continue;
            boolean busy = false;
            for (PendingInvocation p : pending.values()) {
                if (p.contextId == e.id && !p.settled) { busy = true; break; }
            }
            if (busy) continue;
            if (victim == null || e.lastUsedAt < victim.lastUsedAt) victim = e;
        }
        if (victim == null) return;
        pluginContexts.remove(victim.pluginId);
        destroyEntry(victim);
        debugLog.add(victim.pluginId, "player", "context", "context-evicted", "", "LRU", "", "");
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
        long startedAt = System.currentTimeMillis();
        for (int i = 0; i < arr.length(); i++) {
            if (System.currentTimeMillis() - startedAt > 60000L) throw new IOException("import-timeout");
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
                    if (f.finalUrl != null && !f.finalUrl.isEmpty()) {
                        String finalNorm = PluginStore.normalizeRemoteUrl(f.finalUrl);
                        if (!entry.remoteDeclared.contains(finalNorm)) {
                            debugLog.add(entry.pluginId, "player", "module", "import-redirect-invalid", "import-redirect-invalid", finalNorm, "", "");
                            throw new IOException("import-redirect-invalid");
                        }
                    }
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
        boolean isPage = method != null && (method.startsWith("dom.") || method.startsWith("video.")
                || method.startsWith("player.")||method.startsWith("input.")
                || "navigate".equals(method) || "episodes.set".equals(method) || "qualities.set".equals(method));
        (isPage ? pageExecutor : ioExecutor).execute(new Runnable() {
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
                if (!ok) {
                    boolean probeMiss = "dom.query".equals(method) && "not-found".equals(code);
                    if (!probeMiss) {
                        debugLog.add(entry.pluginId, "player", "ctx", "ctx-error", code,
                                method + "：" + message, "", "");
                    }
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
        if ("dom.hover".equals(m)) return pageTool(entry, "dom.hover", args);
        if ("dom.text".equals(m)) return pageTool(entry, "dom.text", args);
        if ("dom.attr".equals(m)) return pageTool(entry, "dom.attr", args);
        if ("dom.wait".equals(m)) return pageTool(entry, "dom.wait", args);
        if ("video.get".equals(m)) return pageTool(entry, "video.get", args);
        if ("video.play".equals(m)) return pageTool(entry, "video.play", args);
        if ("video.pause".equals(m)) return pageTool(entry, "video.pause", args);
        if ("video.seek".equals(m)) return pageTool(entry, "video.seek", args);
        if ("video.subscribe".equals(m)) return pageTool(entry, "video.subscribe", args);
        if ("video.fullscreen".equals(m)) return pageTool(entry, "video.fullscreen", args);
        if ("player.qualities".equals(m)) return pageTool(entry, "player.qualities", args);
        if ("player.setQuality".equals(m)) return pageTool(entry, "player.setQuality", args);
        if ("player.qualityState".equals(m)) return pageTool(entry, "player.qualityState", args);
        if ("input.tap".equals(m)) return pageTool(entry, "input.tap", args);
        if ("navigate".equals(m)) return pageTool(entry, "navigate", args);
        if ("episodes.set".equals(m)) return pageTool(entry, "episodes.set", args);
        if ("qualities.set".equals(m)) return pageTool(entry, "qualities.set", args);
        throw new HostError("unknown-tool", "未知宿主工具：" + m);
    }

    private JSONObject pageTool(ContextEntry entry, String op, JSONObject args) throws Exception {
        String callMode = args.optString("__mode", "player");
        args.remove("__mode");
        if ("catalog".equals(callMode)) {
            String effect = null;
            if ("navigate".equals(op)) effect = "navigate";
            else if ("dom.click".equals(op)) effect = "click";
            else if ("video.play".equals(op) || "video.pause".equals(op) || "video.seek".equals(op)) effect = "videoControl";
            else if ("episodes.set".equals(op)) effect = "episodes";
            else if ("qualities.set".equals(op)) effect = "qualities";
            if (effect != null && !hasCatalogEffect(entry, effect)) {
                throw new HostError("not-allowed-in-catalog", "目录调用不允许页面副作用：" + op);
            }
        }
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

    private static boolean hasCatalogEffect(ContextEntry entry, String effect) {
        JSONArray a = entry.manifest.optJSONArray("catalogEffects");
        if (a == null) return false;
        for (int i = 0; i < a.length(); i++) if (effect.equals(a.optString(i))) return true;
        return false;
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
        applyPageHeaders(entry, url, args, opts, headers);
        if (!allowRequest(entry.pluginId)) throw new HostError("rate-limited", "请求过于频繁");
        JSONObject out = new JSONObject();
        try {
            if (method.equals("GET") || method.equals("HEAD")) {
                HttpFetcher.Fetched f = HttpFetcher.fetchBytes(url, headers, timeout, timeout, HttpFetcher.MAX_RESPONSE_BYTES, method);
                out.put("ok", f.status >= 200 && f.status < 300);
                out.put("status", f.status);
                out.put("body", method.equals("HEAD") ? "" : new String(f.data, f.charset != null ? f.charset : "UTF-8"));
                if (!(f.status >= 200 && f.status < 300)) { out.put("error", "HTTP " + f.status); out.put("code", "http-error"); }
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
                if (!(code >= 200 && code < 400)) { out.put("error", "HTTP " + code); out.put("code", "http-error"); }
            }
        } catch (Exception e) {
            out.put("ok", false);
            out.put("status", 0);
            out.put("body", "");
            out.put("error", e.getMessage() == null ? "请求失败" : e.getMessage());
            out.put("code", "network-error");
        } finally {
            finishRequest(entry.pluginId);
        }
        return out;
    }

    /** 仅显式 pageHeaders 才从当前页面同站记录器附加请求头；不返回给插件 JS；找不到时记警告日志。 */
    private void applyPageHeaders(ContextEntry entry, String url, JSONObject args, JSONObject opts, Map<String, String> headers) {
        JSONArray arr = opts.optJSONArray("pageHeaders");
        if (arr == null || arr.length() == 0) return;
        String mode = args != null ? args.optString("__mode", "player") : "player";
        PageAgentBridge pb = pageBridge;
        if (pb == null || !entry.pluginId.equals(pb.currentPluginId())) {
            warnPageHeaders(entry, mode, "pageHeaders 被跳过（当前没有同插件页面）：" + arr.toString());
            return;
        }
        if (!isDeclaredDomain(entry, url)) {
            warnPageHeaders(entry, mode, "pageHeaders 被跳过（目标不在插件声明域）：" + hostOf(url));
            return;
        }
        JSONObject env = pageEnv();
        String pageHost = env.optString("host", "");
        if (pageHost.isEmpty()) {
            String pu = env.optString("pageUrl", "");
            pageHost = hostOf(pu);
        }
        String targetHost = hostOf(url);
        if (pageHost.isEmpty() || targetHost.isEmpty()) return;
        String a = BrowserActivity.etldPlusOne(pageHost);
        String b = BrowserActivity.etldPlusOne(targetHost);
        if (a.isEmpty() || !a.equals(b)) {
            warnPageHeaders(entry, mode, "pageHeaders 被同站限制跳过（页面 " + pageHost + " -> 请求 " + targetHost + "）");
            return;
        }
        for (int i = 0; i < arr.length(); i++) {
            String name = arr.optString(i, "").trim();
            if (name.isEmpty() || name.length() > 128) continue;
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.equals("host") || lower.equals("content-length") || lower.equals("connection")
                    || lower.equals("upgrade") || lower.equals("transfer-encoding")
                    || lower.equals("accept-encoding")) {
                warnPageHeaders(entry, mode, "pageHeaders 不允许透传该头，已跳过：" + name);
                continue;
            }
            if (hasHeader(headers, name)) continue;
            String val = null;
            try { val = pb.pageHeader(url, name); } catch (Exception ignored) { }
            if ((val == null || val.isEmpty()) && "cookie".equals(lower)) {
                try {
                    String ck = CookieManager.getInstance().getCookie(url);
                    if (ck != null && !ck.isEmpty()) val = ck;
                } catch (Exception ignored) { }
            }
            if (val == null || val.isEmpty() || val.length() > 8192) {
                warnPageHeaders(entry, mode, "pageHeaders 未在记录器中找到该头，已跳过：" + name + "（目标 " + targetHost + "）");
                continue;
            }
            if (val.indexOf('\r') >= 0 || val.indexOf('\n') >= 0) {
                warnPageHeaders(entry, mode, "pageHeaders 值含非法换行，已跳过：" + name);
                continue;
            }
            headers.put(name, val);
        }
    }

    private void warnPageHeaders(ContextEntry entry, String mode, String message) {
        debugLog.add(entry.pluginId, mode == null || mode.isEmpty() ? "player" : mode,
                "http", "page-header-warning", "page-header-missing", message, "", "");
    }

    private static boolean hasHeader(Map<String, String> headers, String name) {
        for (String k : headers.keySet()) if (k != null && k.equalsIgnoreCase(name)) return true;
        return false;
    }

    private boolean allowRequest(String pluginId) {
        synchronized (requestTimes) {
            long now = System.currentTimeMillis();
            ArrayDeque<Long> q = requestTimes.get(pluginId);
            if (q == null) { q = new ArrayDeque<>(); requestTimes.put(pluginId, q); }
            while (!q.isEmpty() && now - q.peekFirst() > 60000) q.removeFirst();
            if (inFlightRequests >= 4) return false;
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
        if (v == null) { JSONObject nul = new JSONObject(); nul.put("__null", true); return nul; }
        JSONObject wrap = new JSONObject();
        wrap.put("value", v == JSONObject.NULL ? null : v);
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
        long total = data.length;
        File udRoot = new File(new File(appContext.getFilesDir(), "browser"), "userdata");
        File[] dirs = udRoot.listFiles();
        File targetFile = pluginStore.getStorageFile(entry.pluginId);
        if (dirs != null) {
            for (File d : dirs) {
                File sf = new File(d, "storage.json");
                if (sf.exists() && !sf.equals(targetFile)) total += sf.length();
            }
        }
        if (total > 16L * 1024 * 1024) throw new HostError("storage-total-limit", "插件存储总量超过 16MB 上限");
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
