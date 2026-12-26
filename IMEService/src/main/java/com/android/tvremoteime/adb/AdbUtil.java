package com.android.tvremoteime.adb;

import android.content.Context;

import com.android.tvremoteime.Environment;
import com.android.tvremoteime.server.RemoteServer;
import com.cgutman.adblib.AdbStream;

/**
 * ADB 统一调用入口（util）。
 * 约定：所有使用 ADB 的地方都必须通过本类调用，不再直接操作 AdbHelper 单例。
 * 本类负责：
 *  - 单例创建与后台发送线程启动（init）
 *  - ADB 密钥的持久化（由 AdbHelper.loadOrCreateCrypto 读写 files/adb/ 下的密钥文件，
 *    授权一次后重启/重新连接都复用同一密钥，避免反复弹 ADB 授权）
 *  - 同步执行 shell 命令（需要结果回执的场景，如卸载应用）
 *  - 异步发送按键 / 文本 / 原始 shell 命令
 */
public final class AdbUtil {
    private AdbUtil() {
    }

    /** 确保 AdbHelper 单例已创建并已启动（不等待连接建立） */
    public static AdbHelper ensureStarted(Context context) {
        if (context == null) {
            return null;
        }
        Context appContext = context.getApplicationContext();
        AdbHelper.createInstance();
        AdbHelper helper = AdbHelper.getInstance();
        if (helper != null && !helper.isRunning()) {
            helper.init(appContext, RemoteServer.getLocalIPAddress(appContext), Environment.adbServerPort);
        }
        return helper;
    }

    /**
     * 确保 ADB 通道已就绪（会触发连接与密钥授权）。
     * @return true 表示当前已有可用的 ADB 连接
     */
    public static boolean isConnected(Context context) {
        if (context == null) {
            return false;
        }
        Context appContext = context.getApplicationContext();
        ensureStarted(appContext);
        return AdbHelper.initService(appContext);
    }

    /**
     * 异步发送数据：Integer = 按键键值；String 以 "shell:" 开头 = 原始 shell 命令；其余 = 文本输入。
     * 返回真实投递状态：仅当 ADB 已连接且命令已入队时返回 true；
     * 未连接时触发后台建连并返回 false（调用方应保留 IME / startActivity 后备通道）。
     */
    public static boolean sendData(Context context, Object data) {
        if (data == null) {
            return false;
        }
        AdbHelper helper = prepare(context);
        if (helper == null) {
            return false;
        }
        if (helper.isConnectedNow()) {
            helper.sendData(data);
            return true;
        }
        // 尚无直连 ADB 通道：后台尝试建立连接（首次连接将触发设备授权弹窗），
        // 但不入队、不返回 true——保留调用方的 IME / startActivity / Runtime.exec 后备路径。
        helper.triggerConnect();
        return false;
    }

    /** 确保 AdbHelper 已创建并启动，返回单例 */
    private static AdbHelper prepare(Context context) {
        if (context == null) {
            return null;
        }
        Context appContext = context.getApplicationContext();
        AdbHelper helper = ensureStarted(appContext);
        return helper;
    }

    /** 异步发送按键键值（如 KeyEvent.KEYCODE_DPAD_UP） */
    public static boolean sendKeyEvent(Context context, int keyCode) {
        return sendData(context, Integer.valueOf(keyCode));
    }

    /** 异步发送原始 shell 命令（无需写 "shell:" 前缀） */
    public static boolean sendShell(Context context, String command) {
        if (command == null) {
            return false;
        }
        return sendData(context, "shell:" + command);
    }

    /**
     * 同步执行 shell 命令并返回输出（读取到流结束或超时，最长约 timeoutMs 毫秒）。
     * 需要结果回执的场景（如 pm uninstall）必须使用本方法。
     * @return 命令输出；ADB 不可用或执行失败返回 null
     */
    public static String execShell(Context context, String command, long timeoutMs) {
        if (context == null || command == null) {
            return null;
        }
        AdbHelper helper = ensureStarted(context);
        if (helper == null) {
            return null;
        }
        return helper.execShell(command, timeoutMs);
    }

    /**
     * 打开长生命周期 shell 流（调用方负责读写与关闭）。
     * @return AdbStream；ADB 不可用或打开失败返回 null
     */
    public static AdbStream openShellStream(Context context, String command) {
        if (context == null || command == null) {
            return null;
        }
        AdbHelper helper = ensureStarted(context);
        if (helper == null) {
            return null;
        }
        if (!helper.isConnectedNow()) {
            // 未连接时触发后台建连并快速返回，避免调用方长时间阻塞等待授权
            helper.triggerConnect();
            return null;
        }
        return helper.openShellStream(command);
    }

    /** 当前是否已建立 ADB 连接（不触发连接，不阻塞） */
    public static boolean isConnectedNow(Context context) {
        AdbHelper helper = ensureStarted(context);
        return helper != null && helper.isConnectedNow();
    }

    /** 停止 ADB 服务并释放连接（退出时调用） */
    public static void stop() {
        AdbHelper.stopService();
    }
}
