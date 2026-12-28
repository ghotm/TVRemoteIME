package com.android.tvremoteime.browser;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/** 进程级调试事件环（QuickJS 插件、Page Agent、Catalog 统一写入）。 */
public final class DebugLogStore {
    private static final int MAX_LOGS = 1000;
    private static final int MAX_ERRORS = 200;
    private static final DebugLogStore INSTANCE = new DebugLogStore();

    private final ArrayDeque<JSONObject> logs = new ArrayDeque<>();
    private final ArrayDeque<JSONObject> errors = new ArrayDeque<>();
    private long seq = 0;

    private DebugLogStore() { }

    public static DebugLogStore getInstance() { return INSTANCE; }

    public void add(String pluginId, String mode, String phase, String event, String code,
                    String message, String stack, String fallbackReason) {
        synchronized (this) {
            try {
                JSONObject o = new JSONObject();
                o.put("seq", ++seq);
                o.put("time", System.currentTimeMillis());
                o.put("pluginId", pluginId == null ? "" : pluginId);
                o.put("mode", mode == null ? "" : mode);
                o.put("phase", phase == null ? "" : phase);
                o.put("event", event == null ? "" : event);
                o.put("code", code == null ? "" : code);
                o.put("message", clean(message));
                o.put("stack", clean(stack));
                o.put("fallbackReason", fallbackReason == null ? "" : fallbackReason);
                logs.addLast(o);
                while (logs.size() > MAX_LOGS) logs.removeFirst();
                if (!o.optString("code").isEmpty() || !o.optString("event").contains("log")) {
                    errors.addLast(o);
                    while (errors.size() > MAX_ERRORS) errors.removeFirst();
                }
            } catch (JSONException ignored) { }
        }
    }

    public void log(String pluginId, String mode, String message) {
        add(pluginId, mode, "runtime", "log", "", message, "", "");
    }

    public JSONArray query(long since, String pluginId, String mode, int limit) {
        List<JSONObject> out = new ArrayList<>();
        synchronized (this) {
            for (JSONObject o : logs) {
                if (o.optLong("seq", 0) <= since) continue;
                if (pluginId != null && !pluginId.isEmpty() && !pluginId.equals(o.optString("pluginId"))) continue;
                if (mode != null && !mode.isEmpty() && !mode.equals(o.optString("mode"))) continue;
                out.add(o);
                if (limit > 0 && out.size() >= limit) break;
            }
        }
        JSONArray arr = new JSONArray();
        for (JSONObject o : out) arr.put(o);
        return arr;
    }

    public long nextSince() {
        synchronized (this) { return seq; }
    }

    public void clear() {
        synchronized (this) { logs.clear(); errors.clear(); }
    }

    private static String clean(String s) {
        if (s == null) return "";
        String v = s.replace("\r", " ").replace("\n", " ");
        if (v.length() > 8000) v = v.substring(0, 8000);
        return v;
    }
}
