package com.android.tvremoteime.adb;

import android.content.Context;
import android.util.Log;

import com.android.tvremoteime.Environment;
import com.android.tvremoteime.R;
import com.android.tvremoteime.server.RemoteServer;
import com.cgutman.adblib.AdbBase64;
import com.cgutman.adblib.AdbConnection;
import com.cgutman.adblib.AdbCrypto;
import com.cgutman.adblib.AdbStream;
import com.cgutman.adblib.Base64;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayDeque;

/**
 * Created by kingt on 2018/3/7.
 */

public class AdbHelper {
    private static String TAG = "AdbHelper";
    private volatile AdbConnection connection = null;
    /** 串行化 connection 的建立与流操作，避免 execShell 与 sendDataThread 并发竞争 */
    private final Object connLock = new Object();
    private String host;
    private int port;

    private ArrayDeque<Object> sendDataDeque = new ArrayDeque<>();
    private Thread sendDataThread = null;
    private boolean running = false;
    private Context context;

    private AdbHelper(){
    }

    public boolean isRunning(){
        return running;
    }

    /** 当前是否已建立可发送命令的 ADB 连接（不触发连接） */
    public boolean isConnectedNow(){
        return connection != null;
    }

    public void init(Context context, String host, int port) {
        this.context = context;
        this.host = host;
        this.port = port;
        this.running = true;
        this.initSDThread();
    }

    public void stop() {
        this.running = false;
        this.context = null;
        synchronized (connLock) {
            if(this.connection != null){
                try {
                    this.connection.close();
                } catch (IOException e) {
                    e.printStackTrace();
                }
                this.connection = null;
            }
        }
        synchronized (sendDataDeque) {
            sendDataDeque.notifyAll();
        }
        if(sendDataThread != null && sendDataThread.isAlive()) {
            sendDataThread.interrupt();
            try {
                sendDataThread.join();
            } catch (InterruptedException e) {
            }
        }
        // #13: stop() 后清空队列，避免重新 init 后继续发送旧积压命令
        synchronized (sendDataDeque) {
            sendDataDeque.clear();
        }
    }


    private void  initSDThread(){
        final AdbHelper adbHelper = this;
        if(sendDataThread == null || !sendDataThread.isAlive()){
            sendDataThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    Object data = 0;
                    while (running) {
                        synchronized (sendDataDeque) {
                            try {
                                if(sendDataDeque.size() == 0)
                                    sendDataDeque.wait();
                            } catch (InterruptedException e) {
                                e.printStackTrace();
                            }
                            if (sendDataDeque.size() > 0) {
                                data = sendDataDeque.poll();
                            }else{
                                continue;
                            }
                        }
                        String msg = null;
                        if(data instanceof Integer){
                            msg = "shell:input keyevent " + String.valueOf(data);
                        }else if(data instanceof String){
                            String strData = (String) data;
                            // 如果是以 "shell:" 开头，则直接作为原始命令发送
                            if(strData.startsWith("shell:")){
                                msg = strData;
                            }else{
                                msg = "shell:input text \"" + strData.replaceAll("\"", "\\\"").replaceAll("\\\\", "\\\\") + "\"";
                            }
                        }else{
                            continue;
                        }
                        try {
                            synchronized (connLock) {
                                if(connection != null || try2Connect()){
                                    AdbStream stream = connection.open(msg);
                                    if(Environment.needDebug){
                                        Environment.debug(TAG, "已成功发送adb命令：" + msg);
                                        //Environment.toastInHandler(adbHelper.context, "TVRemoteIME成功向adb服务发送命令。"  + msg);
                                    }
                                }else {
                                    if(Environment.needDebug){
                                        Environment.debug(TAG, "未发送adb命令：" + msg);
                                        //Environment.toastInHandler(adbHelper.context, "TVRemoteIME向adb服务发送命令时失败。");
                                    }
                                }
                            }
                            //stream.close();
                        } catch (Exception e) {
                            if(Environment.needDebug){
                                Environment.debug(TAG, "发送adb命令时出错：" + msg, e);
                                //Environment.toastInHandler(adbHelper.context, "TVRemoteIME向adb服务发送命令时出错。" + e.toString());
                            }
                        }
                    }
                }
            });
            sendDataThread.start();
        }
    }

    /** ADB 密钥文件所在子目录（context.getFilesDir()/adb） */
    private static final String ADB_KEY_DIR = "adb";
    private static final String ADB_KEY_PRIV = "adb_priv.pem";
    private static final String ADB_KEY_PUB = "adb_pub.pem";

    /**
     * 优先从本地加载已持久化的 ADB RSA 密钥对（避免每次连接生成新密钥导致 adbd 反复弹授权）；
     * 文件不存在或加载失败时才生成新密钥对，并仅在成功生成后保存一次。
     */
    private AdbCrypto loadOrCreateCrypto() {
        AdbBase64 base64 = new AdbBase64() {
            @Override
            public String encodeToString(byte[] data) {
                return Base64.encodeToString(data, 16);
            }
        };
        File keyDir = new File(context.getFilesDir(), ADB_KEY_DIR);
        File privKey = new File(keyDir, ADB_KEY_PRIV);
        File pubKey = new File(keyDir, ADB_KEY_PUB);

        // 1. 尝试加载已有密钥（loadAdbKeyPair 抛 IOException/NoSuchAlgorithmException/InvalidKeySpecException）
        try {
            if (privKey.exists() && pubKey.exists()) {
                return AdbCrypto.loadAdbKeyPair(base64, privKey, pubKey);
            }
        } catch (Exception e) {
            Log.w(TAG, "加载已保存的ADB密钥失败，将重新生成。", e);
        }

        // 2. 生成新密钥对并保存（仅保存一次，不在每次连接时重复保存）
        try {
            AdbCrypto crypto = AdbCrypto.generateAdbKeyPair(base64);
            if (keyDir.exists() || keyDir.mkdirs()) {
                crypto.saveAdbKeyPair(privKey, pubKey);
                Log.i(TAG, "已生成并保存新的ADB密钥对。");
            } else {
                Log.w(TAG, "无法创建ADB密钥目录，本次生成的密钥不会被持久化。");
            }
            return crypto;
        } catch (Exception e) {
            Log.e(TAG, "生成ADB密钥对失败。", e);
            return null;
        }
    }

    private volatile boolean connecting = false;

    /**
     * 异步触发连接建立（不阻塞调用方）。命令行按键/文本在无直连通道时走这里，
     * 由后台线程完成 try2Connect，成功后 sendDataThread 会继续处理队列。
     */
    private volatile long lastConnectAttemptAt = 0;

    public void triggerConnect() {
        long now = System.currentTimeMillis();
        synchronized (this) {
            // 重试节流：上次失败后不足 5 秒不再重复弹出连接/授权
            if (connection != null || connecting || !running || now - lastConnectAttemptAt < 5000) return;
            connecting = true;
            lastConnectAttemptAt = now;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    if (connection != null) return;
                    if (try2Connect()) {
                        // 连接成功后立即处理积压队列，避免等待在 wait() 的发送线程被漏掉
                        synchronized (sendDataDeque) {
                            sendDataDeque.notifyAll();
                        }
                    }
                } finally {
                    connecting = false;
                }
            }
        }, "adb-connect").start();
    }

    private boolean try2Connect()
    {
        synchronized (connLock) {
            try {
                Socket socket = new Socket();
                socket.connect(new InetSocketAddress(this.host, this.port), 3000);
                socket.setSoTimeout(1000 * 10);

                AdbCrypto crypto = loadOrCreateCrypto();
                if (crypto == null) {
                    try { socket.close(); } catch (IOException ignored) { }
                    return false;
                }

                final AdbHelper adbHelper = this;
                // 每次都基于新 socket 建立全新连接，避免复用绑定旧 socket 的失效 connection
                connection = AdbConnection.create(socket, crypto);
                final AdbConnection connRef = connection;
                connection.setOnClosedListener(new AdbConnection.ConnectionOnClosedListener() {
                    @Override
                    public void onClosed() {
                        Log.i(TAG, "adb已断开连接。");
                        Context ctx = adbHelper.context;
                        if (ctx != null) {
                            Environment.toastInHandler(ctx, ctx.getString(R.string.app_name)  + "和adb服务已断开连接。");
                        }
                        // 断开清理放在独立线程：本回调运行在 connectionThread 内，
                        // 直接调用 close()（内部 join 自身线程）会死锁，且持 connLock 会阻塞其他 ADB 操作
                        new Thread(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    connRef.close();
                                } catch (Exception e) {
                                    e.printStackTrace();
                                }
                                // 仅当断开的就是当前 connection 时才置 null，避免误清新连接
                                synchronized (connLock) {
                                    if (connection == connRef) {
                                        connection = null;
                                    }
                                }
                            }
                        }, "adb-close-cleanup").start();
                    }
                });

                connection.connect();
                Log.i(TAG, "adb已连接成功。");
                if (adbHelper.context != null) {
                    Environment.toastInHandler(adbHelper.context, context.getString(R.string.app_name)  + "和adb服务已连接成功。");
                }
                return true;
            }catch(Exception e) {
                Log.e(TAG, "adb连接失败，错误信息。" + e.toString(), e);
                // 失败（含 connect 超时）时关闭底层 socket 并置空 connection，避免半开连接泄漏
                if (connection != null) {
                    try { connection.close(); } catch (Exception ignored) { }
                }
                connection = null;
                return false;
            }
        }
    }

    public void sendData(Object data){
        synchronized (sendDataDeque) {
            // FIFO：offer/poll 保证按键/文本按发送顺序执行（push/pop 是 LIFO 会导致倒序回放）
            sendDataDeque.offer(data);
            sendDataDeque.notifyAll();
        }
    }

    /**
     * 同步执行 shell 命令并返回输出（读取到流结束或超时）。失败返回 null。
     * 用于需要结果反馈的场景（如 pm uninstall）。
     */
    public String execShell(String command, long timeoutMs) {
        if (command == null) return null;
        AdbStream stream = null;
        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
        synchronized (connLock) {
            try {
                if (connection == null && !try2Connect()) return null;
                stream = connection.open("shell:" + command);
                long deadline = System.currentTimeMillis() + timeoutMs;
                while (true) {
                    long remaining = deadline - System.currentTimeMillis();
                    if (remaining <= 0) break;
                    try {
                        byte[] chunk = stream.read(remaining);
                        if (chunk == null || chunk.length == 0) continue;
                        buffer.write(chunk, 0, chunk.length);
                    } catch (IOException e) {
                        // "read timeout"（剩余时间耗尽）或流关闭/EOF 均停止读取，返回已收内容
                        if (e.getMessage() != null && e.getMessage().contains("read timeout")) {
                            Log.i(TAG, "execShell 读取超时: " + command);
                        }
                        break;
                    }
                }
                return buffer.toString("UTF-8");
            } catch (Exception e) {
                Log.e(TAG, "execShell 执行失败: " + command, e);
                return null;
            } finally {
                if (stream != null) {
                    try { stream.close(); } catch (Exception ignored) { }
                }
            }
        }
    }

    /**
     * 打开一个长生命周期的 shell 流（调用方负责读写与关闭）。
     * 用于需要持续交互的命令（如 `hid -` 虚拟 HID 键盘）。
     * 失败返回 null。
     */
    public AdbStream openShellStream(String command) {
        if (command == null) return null;
        synchronized (connLock) {
            try {
                if (connection == null && !try2Connect()) return null;
                return connection.open("shell:" + command);
            } catch (Exception e) {
                Log.e(TAG, "openShellStream 失败: " + command, e);
                return null;
            }
        }
    }

    private static AdbHelper instance = null;
    public static AdbHelper getInstance(){
        return instance;
    }
    public static void createInstance(){
        if(instance == null){
            synchronized (AdbHelper.class){
                if(instance == null)
                    instance = new AdbHelper();
            }
        }
    }
public static boolean initService(Context context){
		if(instance != null){
			if(!instance.isRunning()){
				instance.init(context, RemoteServer.getLocalIPAddress(context), Environment.adbServerPort);
			}
			// 已有直连 ADB 通道返回 true；否则后台尝试建立连接（不阻塞调用方），
			// 首次调用返回 false 表示「尚未连接」，调用方应使用 sendData 入队等待。
			if(instance.connection != null) return true;
			instance.triggerConnect();
			return false;
		}
		return false;
	}
    public static void stopService(){
        if(instance != null) instance.stop();
    }
}
