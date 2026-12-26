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
 *  - hid 进程从 stdin 读取 JSON 指令；每条指令必须带 "id"（与 register 的 id 一致）；
 *    stdin 关闭（EOF）时设备被注销，所以流需要保持打开。
 *  - REPORT_DESCRIPTOR 是无编号（no Report ID）的标准引导键盘描述符，
 *    因此 report 为 8 字节：[modifier, reserved, k1..k6]，不能带前导 Report ID 字节，
 *    否则修饰键字节会错位（会被解析成左 Ctrl 一直按下）。
 *  - 只有在设备端 Android 提供 /system/bin/hid 且 shell 用户可访问 /dev/uhid 时可用，
 *    否则 send() 返回 false，调用方应回退到普通 `/key` 通道。
 */
public final class HidKeyboard {
    private static final String TAG = "HidKeyboard";

    /** 注册到 hid 命令的设备 id（register 与 report 必须一致） */
    private static final int DEVICE_ID = 1;

    /** 标准引导键盘 Report Descriptor（8 个修饰位 + 6 个键位，无 Report ID） */
    private static final int[] REPORT_DESCRIPTOR = {
            0x05, 0x01, 0x09, 0x06, 0xA1, 0x01, 0x05, 0x07, 0x19, 0xE0, 0x29, 0xE7,
            0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x08, 0x81, 0x02, 0x95, 0x01,
            0x75, 0x08, 0x81, 0x01, 0x95, 0x05, 0x75, 0x01, 0x05, 0x08, 0x19, 0x01,
            0x29, 0x05, 0x91, 0x02, 0x95, 0x01, 0x75, 0x03, 0x91, 0x01, 0x95, 0x06,
            0x75, 0x08, 0x15, 0x00, 0x25, 0x65, 0x05, 0x07, 0x19, 0x00, 0x29, 0x65,
            0x81, 0x00, 0xC0
    };

    /** 修饰键位（HID 报告第 0 字节） */
    public static final int MOD_CTRL = 0x01;
    public static final int MOD_SHIFT = 0x02;
    public static final int MOD_ALT = 0x04;
    public static final int MOD_WIN = 0x08;

    private static final HidKeyboard INSTANCE = new HidKeyboard();

    /** 流与状态（不持有长时间锁做网络 I/O：连接等待在锁外进行） */
    private volatile AdbStream stream;
    private Thread reader;
    private volatile boolean ready;
    /** 上次发送时间，用于在同一组合键事件间保留极短间隔 */
    private long lastReportAt = 0;
    /** 正在建立 hid 流（避免并发重复注册） */
    private boolean connecting = false;

    private HidKeyboard() {
    }

    public static HidKeyboard getInstance() {
        return INSTANCE;
    }

    public boolean isReady() {
        AdbStream s = stream;
        return ready && s != null && !s.isClosed();
    }

    /**
     * 发送一次组合键：修饰键 modifier（位掩码）+ HID usage（键值，0x00 表示只有修饰键）。
     * 内部按「按下组合 -> 短暂保持 -> 全部释放」发送两次报告。
     * @return true 表示已写入 HID 流；false 表示虚拟键盘不可用（调用方回退）
     */
    public boolean send(Context context, int modifier, int usage) {
        if (context == null) return false;
        if (!isReady()) {
            // 连接/注册在锁外进行，避免持锁等待 ADB 连接（最长 10 分钟授权等待）阻塞其它调用
            if (!ensureReady(context)) {
                return false;
            }
        }
        AdbStream s = stream;
        try {
            if (s == null || s.isClosed()) {
                ready = false;
                return false;
            }
            int[] keys = new int[6];
            if (usage > 0) keys[0] = usage & 0xFF;
            JSONObject down = reportJson(modifier & 0xFF, keys);
            JSONObject up = reportJson(0, new int[6]);
            synchronized (this) {
                // 两次报告之间保留约 30ms，确保被系统识别为「组合中的按下」而不是独立按键
                long gap = System.currentTimeMillis() - lastReportAt;
                if (gap < 30) {
                    try { Thread.sleep(30 - gap); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
                // 必须用 byte[] 重载：AdbStream.write(String) 会在内容后追加 NUL 字节，
                // hid 的 BufferedReader.readLine() 会连 NUL 一起读入导致 JSON 解析失败
                // （"Error reading in object, ignoring."），所有报告会被静默丢弃。
                s.write((down.toString() + "\n").getBytes("UTF-8"));
                try { Thread.sleep(25); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                s.write((up.toString() + "\n").getBytes("UTF-8"));
                lastReportAt = System.currentTimeMillis();
            }
            return true;
        } catch (Exception e) {
            Log.w(TAG, "发送 HID 报告失败，注销虚拟键盘", e);
            reset(s);
            return false;
        }
    }

    /** 无编号 boot 键盘报告：[modifier, reserved, k1..k6]（8 字节，无前导 Report ID） */
    private JSONObject reportJson(int modifier, int[] keys) throws Exception {
        JSONArray report = new JSONArray();
        report.put(modifier);     // 修饰键字节
        report.put(0);            // 保留字节
        for (int i = 0; i < 6; i++) {
            report.put(keys[i] & 0xFF);
        }
        JSONObject obj = new JSONObject();
        obj.put("id", DEVICE_ID);
        obj.put("command", "report");
        obj.put("report", report);
        return obj;
    }

    /**
     * 建立 hid 流并注册虚拟键盘。连接等待（可能等用户授权）不持有对象锁，
     * 仅用一个短标志防止并发重复注册。
     */
    private boolean ensureReady(Context context) {
        AdbStream s;
        AdbStream old;
        synchronized (this) {
            if (isReady()) return true;
            if (connecting) return false;
            connecting = true;
            // 同一临界区内清掉旧流状态，避免并发 send() 在 reset(null) 之前拿到旧流
            old = stream;
            stream = null;
            ready = false;
        }
        if (old != null) {
            try { old.close(); } catch (Exception ignored) { }
        }
        try {
            // 仅当 ADB 已连接时才建立流：未连接时不在这里阻塞等待授权（最长 10 分钟），
            // 触发后台建连（若尚未连接）并快速失败，让调用方回退到普通 /key 通道。
            if (!AdbUtil.isConnectedNow(context)) {
                // 仅触发后台建连：未连接时 sendKeyEvent 不会入队也不会阻塞，返回 false 后本方法立即返回 false
                AdbUtil.sendKeyEvent(context, 0);
                return false;
            }
            s = AdbUtil.openShellStream(context, "hid -");
            if (s == null) {
                Log.w(TAG, "无法打开 hid 流（ADB 不可用或无权限）");
                return false;
            }
            try {
                JSONObject cmd = new JSONObject();
                cmd.put("id", DEVICE_ID);
                cmd.put("command", "register");
                cmd.put("name", "TVRemoteIME Keyboard");
                cmd.put("vid", 0x18d1);
                cmd.put("pid", 0x2c40);
                cmd.put("bus", "usb");
                JSONArray desc = new JSONArray();
                for (int b : REPORT_DESCRIPTOR) desc.put(b);
                cmd.put("descriptor", desc);
                // 同样必须用 byte[] 重载避免 write(String) 追加 NUL 字节破坏 JSON 解析
                s.write((cmd.toString() + "\n").getBytes("UTF-8"));
            } catch (Exception e) {
                // 注册写失败时关闭流，避免 hid 进程残留、多个虚拟键盘叠加
                try { s.close(); } catch (Exception ignored) { }
                Log.w(TAG, "注册虚拟 HID 键盘失败", e);
                return false;
            }
            synchronized (this) {
                stream = s;
                startReader(s);
                ready = true;
            }
            Log.i(TAG, "虚拟 HID 键盘已注册");
            return true;
        } catch (Exception e) {
            Log.w(TAG, "注册虚拟 HID 键盘失败", e);
            return false;
        } finally {
            synchronized (this) {
                connecting = false;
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
                        // read(0) 无限等待直到有数据或流关闭（关闭时抛 IOException）；丢弃输出仅排空缓冲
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

    private void reset(AdbStream expected) {
        AdbStream s;
        synchronized (this) {
            s = stream;
            if (expected != null && s != expected) return;
            ready = false;
            stream = null;
        }
        if (s != null) {
            try { s.close(); } catch (Exception ignored) { }
        }
    }

    /** 退出时关闭虚拟键盘（关闭流即注销 HID 设备）。不持锁等待网络 I/O，可在主线程调用。 */
    public void shutdown() {
        AdbStream s;
        synchronized (this) {
            s = stream;
            ready = false;
            stream = null;
            reader = null;
        }
        if (s != null) {
            try { s.close(); } catch (Exception ignored) { }
        }
    }
}
