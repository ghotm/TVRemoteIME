package com.android.tvremoteime.browser;

import android.media.MediaDrm;

import org.json.JSONObject;

import java.util.UUID;

/** 调试页 DRM 检测：读取设备 MediaDrm 的 Widevine 支持与安全等级。 */
public final class DrmProbe {
    private static final UUID WIDEVINE_UUID = UUID.fromString("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed");

    private DrmProbe() { }

    public static JSONObject probeDeviceWidevine() {
        JSONObject out = new JSONObject();
        MediaDrm md = null;
        try {
            boolean supported = MediaDrm.isCryptoSchemeSupported(WIDEVINE_UUID);
            out.put("widevineSupported", supported);
            if (!supported) {
                out.put("available", false);
                out.put("message", "设备未声明支持 Widevine");
                return out;
            }
            md = new MediaDrm(WIDEVINE_UUID);
            out.put("available", true);
            putProperty(out, md, "securityLevel", "securityLevel");
            putProperty(out, md, "vendor", "vendor");
            putProperty(out, md, "version", "version");
            putProperty(out, md, "description", "description");
            putProperty(out, md, "algorithms", "algorithms");
            putProperty(out, md, "hdcpLevel", "hdcpLevel");
        } catch (Throwable t) {
            try {
                out.put("available", false);
                out.put("error", t.getClass().getSimpleName() + (t.getMessage() == null ? "" : ": " + t.getMessage()));
            } catch (Exception ignored) { }
        } finally {
            if (md != null) {
                try { md.release(); } catch (Throwable ignored) { }
            }
        }
        return out;
    }

    private static void putProperty(JSONObject out, MediaDrm md, String key, String jsonKey) {
        try {
            String v = md.getPropertyString(key);
            if (v != null && !v.isEmpty()) out.put(jsonKey, v);
        } catch (Throwable ignored) { }
    }
}
