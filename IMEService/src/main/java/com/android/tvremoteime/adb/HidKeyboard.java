package com.android.tvremoteime.adb;

import android.content.Context;
import android.util.Log;

import com.cgutman.adblib.AdbStream;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 虚拟 HID 键盘：通过 Android 自带的 `hid -` 命令（/dev/uhid）注册一个 USB HID 键盘设备，
 * 可以按住修饰键（Ctrl/Alt/Shift/Win）并同时按下其它键，从而实现组合键输入（Ctrl+C、Alt+Tab 等）。
 *
 * 说明：
 *  - hid 进程从 stdin 读取 JSON 指令；stdin 关闭（EOF）时设备被注销，所以流需要保持打开。
 *  - 只有在设备端 Android 提供 /system/bin/hid 且 shell 用户可访问 /dev/uhid 时可用，
 *    否则 send() 返回 false，调用方应回退到普通 `/key` 通道。
 *  - 本类非 Android 线程安全要求：所有操作在 synchronized 内串行执行。
 */
public final class HidKeyboard {
    private static final String TAG = "HidKeyboard";

    /** 标准引导键盘 Report Descriptor（8 个修饰位 + 6 个键位，带 Report ID 1） */
    private static final int[] REPORT_DESCRIPTOR = {
            0x05, 0x01, 0x09, 0x06, 0xA1, 0x01, 0x05, 0x07, 0x19, 0xE0, 0x29, 0xE7,
            0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x08, 0x81, 0x02, 0x95, 0x01,
            0x75, 0x08, 0x81, 0x01, 0x95, 0x05, 0x75, 0x01, 0x05, 0x08, 0x19, 0x01,
            0x29, 0x05, 0x91, 0x02, 0x95, 0x01, 0x75, 0x03, 0x91, 0x01, 0x95, 0x06,
            0x75, 0x08, 0x15, 0x00, 0x25, 0x65, 0x05, 0x07, 0x19, 0x00, 0x29, 0x65,
            0x81, 0x00, 0xC0
    };

    /** 修饰键位（HID 报告第 1 字节） */
    public static final int MOD_CTRL = 0x01;
    public static final int MOD_SHIFT = 0x02;
    public static final int MOD_ALT = 0x04;
    public static final int MOD_WIN = 0x08;

    private static final HidKeyboard INSTANCE = new HidKeyboard();
    private static final Object INIT_LOCK = new Object();

    private AdbStream stream;
    private Thread reader;
    private volatile boolean ready;
    /** 上次发送时间，用于在同一组合键事件间保留极短间隔 */
    private long lastReportAt = 0;

    private HidKeyboard() {
    }

    public static HidKeyboard getInstance() {
        return INSTANCE;
    }

    public synchronized boolean isReady() {
        return ready && stream != null && !stream.isClosed();
    }

    /**
     * 发送一次组合键：修饰键 modifier（位掩码）+ HID usage（键值，0x00 表示只有修饰键）。
     * 内部按「按下组合 -> 短暂保持 -> 全部释放」发送两次报告。
     * @return true 表示已写入 HID 流；false 表示虚拟键盘不可用（调用方回退）
     */
    public synchronized boolean send(Context context, int modifier, int usage) {
        if (context == null) return false;
        if (!isReady() && !ensureReady(context)) {
            return false;
        }
        try {
            int[] keys = new int[6];
            if (usage > 0) keys[0] = usage & 0xFF;
            JSONObject down = reportJson(modifier & 0xFF, keys);
            JSONObject up = reportJson(0, new int[6]);
            AdbStream s = stream;
            if (s == null || s.isClosed()) {
                ready = false;
                return false;
            }
            // 两次报告之间保留约 30ms，确保被系统识别为「组合中的按下」而不是独立按键
            long gap = System.currentTimeMillis() - lastReportAt;
            if (gap < 30) {
                try { Thread.sleep(30 - gap); } catch (InterruptedException ignored) { }
            }
            s.write(down.toString() + "\n");
            try { Thread.sleep(25); } catch (InterruptedException ignored) { }
            s.write(up.toString() + "\n");
            lastReportAt = System.currentTimeMillis();
            return true;
        } catch (Exception e) {
            Log.w(TAG, "发送 HID 报告失败，注销虚拟键盘", e);
            resetLocked();
            return false;
        }
    }

    /** 仅发送修饰键的按下/释放报告（用于 Shift/Ctrl 等「按住」模式） */
    public synchronized boolean sendModifier(Context context, int modifier, boolean down) {
        if (context == null) return false;
        if (!isReady() && !ensureReady(context)) {
            return false;
        }
        try {
            AdbStream s = stream;
            if (s == null || s.isClosed()) {
                ready = false;
                return false;
            }
            s.write(reportJson(modifier & 0xFF, new int[6]).toString() + "\n");
            lastReportAt = System.currentTimeMillis();
            return true;
        } catch (Exception e) {
            Log.w(TAG, "发送 HID 修饰键失败，注销虚拟键盘", e);
            resetLocked();
            return false;
        }
    }

    /**
     * 发送修饰键按住状态 + 键值组合（供「按住修饰键」模式：按下修饰键时发 down、松开时发 up）。
     * keys 为 HID usage 数组（最多 6 个），无键传 null。
     * @return true 表示已写入；false 表示虚拟键盘不可用
     */
    public synchronized boolean sendState(Context context, int modifier, int[] keys) {
        if (context == null) return false;
        if (!isReady() && !ensureReady(context)) {
            return false;
        }
        try {
            AdbStream s = stream;
            if (s == null || s.isClosed()) {
                ready = false;
                return false;
            }
            int[] ks = new int[6];
            if (keys != null) {
                for (int i = 0; i < keys.length && i < 6; i++) ks[i] = keys[i] & 0xFF;
            }
            s.write(reportJson(modifier & 0xFF, ks).toString() + "\n");
            lastReportAt = System.currentTimeMillis();
            return true;
        } catch (Exception e) {
            Log.w(TAG, "发送 HID 状态失败，注销虚拟键盘", e);
            resetLocked();
            return false;
        }
    }

    private JSONObject reportJson(int modifier, int[] keys) throws Exception {
        JSONArray report = new JSONArray();
        report.put(1);            // Report ID
        report.put(modifier);     // 修饰键字节
        report.put(0);            // 保留字节
        for (int i = 0; i < 6; i++) {
            report.put(keys[i] & 0xFF);
        }
        JSONObject obj = new JSONObject();
        obj.put("command", "report");
        obj.put("report", report);
        return obj;
    }

    private boolean ensureReady(Context context) {
        synchronized (INIT_LOCK) {
            if (isReady()) return true;
            resetLocked();
            try {
                AdbStream s = AdbUtil.openShellStream(context, "hid -");
                if (s == null) {
                    Log.w(TAG, "无法打开 hid 流（ADB 不可用或无权限）");
                    return false;
                }
                JSONObject cmd = new JSONObject();
                cmd.put("id", 1);
                cmd.put("command", "register");
                cmd.put("name", "TVRemoteIME Keyboard");
                cmd.put("vid", 0x18d1);
                cmd.put("pid", 0x2c40);
                cmd.put("bus", "usb");
                JSONArray desc = new JSONArray();
                for (int b : REPORT_DESCRIPTOR) desc.put(b);
                cmd.put("descriptor", desc);
                s.write(cmd.toString() + "\n");

                stream = s;
                startReader(s);
                ready = true;
                Log.i(TAG, "虚拟 HID 键盘已注册");
                return true;
            } catch (Exception e) {
                Log.w(TAG, "注册虚拟 HID 键盘失败", e);
                resetLocked();
                return false;
            }
        }
    }

    /** 后台读取 hid 进程输出，避免 adb 流缓冲区被写满导致阻塞；流结束则标记不可用 */
    private void startReader(final AdbStream s) {
        reader = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    while (!s.isClosed()) {
                        // read(0) 无限等待直到有数据或流关闭（关闭时抛 IOException）
                        s.read(0);
                    }
                } catch (Exception ignored) {
                } finally {
                    synchronized (HidKeyboard.this) {
                        if (stream == s) {
                            ready = false;
                            stream = null;
                        }
                    }
                }
            }
        }, "hid-reader");
        reader.setDaemon(true);
        reader.start();
    }

    private void resetLocked() {
        ready = false;
        if (stream != null) {
            try { stream.close(); } catch (Exception ignored) { }
            stream = null;
        }
    }

    /** 退出时关闭虚拟键盘（关闭流即注销 HID 设备） */
    public synchronized void shutdown() {
        resetLocked();
        reader = null;
    }
}
