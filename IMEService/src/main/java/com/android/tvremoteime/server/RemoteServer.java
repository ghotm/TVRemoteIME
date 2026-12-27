package com.android.tvremoteime.server;


import android.content.Context;
import android.net.wifi.WifiManager;
import android.util.Log;

import com.android.tvremoteime.Environment;
import com.android.tvremoteime.IMEService;
import com.android.tvremoteime.R;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Map;

import fi.iki.elonen.*;

/**
 * Created by kingt on 2018/1/7.
 */

public class RemoteServer extends NanoHTTPD
{
    public interface DataReceiver{
        /**
         *
         * @param keyCode
         * @param keyAction : 0 = keypressed, 1 = keydown, 2 = keyup
         */
        void onKeyEventReceived(String keyCode, int keyAction);

        /**
         *
         * @param text
         */
        void onTextReceived(String text);
    }

    public static int serverPort = 9978;
    private boolean isStarted = false;
    private DataReceiver mDataReceiver = null;
    private Context mContext = null;
    private RemoteServerFileManager.Factory fileManagerFactory = new RemoteServerFileManager.Factory();
    private ArrayList<RequestProcesser> getRequestProcessers = new ArrayList<>();
    private ArrayList<RequestProcesser> postRequestProcessers = new ArrayList<>();
    private MovieRequestProcesser movieRequestProcesser = null;
    private LiveRequestProcesser liveRequestProcesser = null;
    private BrowserRequestProcesser browserRequestProcesser = null;

    public void setDataReceiver(DataReceiver receiver){
        mDataReceiver = receiver;
    }
    public DataReceiver getDataReceiver(){
        return mDataReceiver;
    }
    public boolean isStarting(){
        return isStarted;
    }

    public RemoteServer(int port, Context context) {
        super(port);
        mContext = context;
        movieRequestProcesser = new MovieRequestProcesser(context);
        liveRequestProcesser = new LiveRequestProcesser(context);
        browserRequestProcesser = new BrowserRequestProcesser(context);
        this.addGetRequestProcessers();
        this.addPostRequestProcessers();
    }

    @Override
    public void start(int timeout, boolean daemon) throws IOException {
        isStarted = true;
        setTempFileManagerFactory(fileManagerFactory);
        super.start(timeout, daemon);
    }

    @Override
    public void stop() {
        super.stop();
        isStarted = false;
    }

    public static String getLocalIPAddress(Context context){
        // 1. 优先遍历网卡：wlan0 > 任意非 loopback IPv4 site-local（覆盖 eth0 有线盒子）
        try {
            String fallbackIpv4 = null;
            Enumeration<NetworkInterface> enumerationNi = NetworkInterface.getNetworkInterfaces();
            while (enumerationNi != null && enumerationNi.hasMoreElements()) {
                NetworkInterface networkInterface = enumerationNi.nextElement();
                if (networkInterface == null) continue;
                String interfaceName = networkInterface.getName();
                if (interfaceName == null) continue;
                boolean isLoopbackOrDown;
                try {
                    isLoopbackOrDown = networkInterface.isLoopback() || !networkInterface.isUp();
                } catch (SocketException e) {
                    continue;
                }
                if (isLoopbackOrDown || "lo".equals(interfaceName)) continue;
                Enumeration<InetAddress> enumIpAddr = networkInterface.getInetAddresses();
                while (enumIpAddr.hasMoreElements()) {
                    InetAddress inetAddress = enumIpAddr.nextElement();
                    if (inetAddress instanceof Inet4Address
                            && !inetAddress.isLoopbackAddress()
                            && inetAddress.isSiteLocalAddress()) {
                        String hostAddress = inetAddress.getHostAddress();
                        if ("wlan0".equals(interfaceName)) {
                            return hostAddress;
                        }
                        if (fallbackIpv4 == null) {
                            fallbackIpv4 = hostAddress;
                        }
                    }
                }
            }
            if (fallbackIpv4 != null) {
                return fallbackIpv4;
            }
        } catch (Exception e) {
            Log.e(IMEService.TAG, "遍历网卡获取本地IP出错", e);
        }
        // 2. 回退原逻辑：wifi 管理器（部分设备/无 wifi 服务时 getSystemService 可能返回 null）
        WifiManager wifiManager = context != null ? (WifiManager)context.getSystemService(Context.WIFI_SERVICE) : null;
        int ipAddress = 0;
        try {
            if (wifiManager != null && wifiManager.getConnectionInfo() != null) {
                ipAddress = wifiManager.getConnectionInfo().getIpAddress();
            }
        } catch (Exception e) {
            Log.e(IMEService.TAG, "获取 wifi IP 出错", e);
        }
        if(ipAddress == 0){
            try {
                Enumeration<NetworkInterface> enumerationNi = NetworkInterface.getNetworkInterfaces();
                while (enumerationNi.hasMoreElements()) {
                    NetworkInterface networkInterface = enumerationNi.nextElement();
                    String interfaceName = networkInterface.getDisplayName();
                    if (interfaceName.equals("eth0") || interfaceName.equals("wlan0")) {
                        Enumeration<InetAddress> enumIpAddr = networkInterface.getInetAddresses();

                        while (enumIpAddr.hasMoreElements()) {
                            InetAddress inetAddress = enumIpAddr.nextElement();
                            if (!inetAddress.isLoopbackAddress() && inetAddress instanceof Inet4Address) {
                                return inetAddress.getHostAddress();
                            }
                        }
                    }
                }
            } catch (SocketException e) {
                Log.e(IMEService.TAG, "获取本地IP出错", e);
            }
        }else {
            return String.format("%d.%d.%d.%d", (ipAddress & 0xff), (ipAddress >> 8 & 0xff), (ipAddress >> 16 & 0xff), (ipAddress >> 24 & 0xff));
        }
        return "0.0.0.0";
    }

    public String getServerAddress() {
        return getServerAddress(mContext);
    }
    public static String getServerAddress(Context context){
        String ipAddress = getLocalIPAddress(context);
        if(Environment.needDebug) {
            Environment.debug(IMEService.TAG, "ip-address:" + ipAddress);
        }
        return "http://" + ipAddress + ":" + RemoteServer.serverPort + "/";
    }

    public static Response createPlainTextResponse(Response.IStatus status, String text){
        return newFixedLengthResponse(status, NanoHTTPD.MIME_PLAINTEXT, text);
    }

    public static Response createJSONResponse(Response.IStatus status, String text){
        return newFixedLengthResponse(status, "application/json", text);
    }

    private void addGetRequestProcessers(){
        this.getRequestProcessers.add(new RawRequestProcesser(this.mContext, "/index.html", R.raw.index, NanoHTTPD.MIME_HTML));
        this.getRequestProcessers.add(new RawRequestProcesser(this.mContext, "/style.css", R.raw.style, "text/css"));
        this.getRequestProcessers.add(new RawRequestProcesser(this.mContext, "/jquery_min.js", R.raw.jquery_min, "application/x-javascript"));
        this.getRequestProcessers.add(new RawRequestProcesser(this.mContext, "/ime_core.js", R.raw.ime_core, "application/x-javascript"));
        this.getRequestProcessers.add(new RawRequestProcesser(this.mContext, "/keys.png", R.raw.keys, "image/png"));
        this.getRequestProcessers.add(new RawRequestProcesser(this.mContext, "/ic_dl_folder.png", R.raw.ic_dl_folder, "image/png"));
        this.getRequestProcessers.add(new RawRequestProcesser(this.mContext, "/ic_dl_other.png", R.raw.ic_dl_other, "image/png"));
        this.getRequestProcessers.add(new RawRequestProcesser(this.mContext, "/ic_dl_video.png", R.raw.ic_dl_video, "image/png"));
        // Vue 3 + Element Plus 前端（全局 script 引入，无构建）
        this.getRequestProcessers.add(new RawRequestProcesser(this.mContext, "/vue_global_prod.js", R.raw.vue_global_prod, "application/x-javascript"));
        this.getRequestProcessers.add(new RawRequestProcesser(this.mContext, "/element_plus_full_min.js", R.raw.element_plus_full_min, "application/x-javascript"));
        this.getRequestProcessers.add(new RawRequestProcesser(this.mContext, "/element_plus.css", R.raw.element_plus, "text/css"));
        this.getRequestProcessers.add(new RawRequestProcesser(this.mContext, "/element_plus_zh_cn_min.js", R.raw.element_plus_zh_cn_min, "application/x-javascript"));
        this.getRequestProcessers.add(new RawRequestProcesser(this.mContext, "/element_plus_icons_iife_min.js", R.raw.element_plus_icons_iife_min, "application/x-javascript"));
        this.getRequestProcessers.add(new RawRequestProcesser(this.mContext, "/app_api.js", R.raw.app_api, "application/x-javascript"));
        this.getRequestProcessers.add(new RawRequestProcesser(this.mContext, "/app_ui.js", R.raw.app_ui, "application/x-javascript"));
        this.getRequestProcessers.add(new RawRequestProcesser(this.mContext, "/app.js", R.raw.app, "application/x-javascript"));
        this.getRequestProcessers.add(new RawRequestProcesser(this.mContext, "/page_app.js", R.raw.page_app, "application/x-javascript"));
        this.getRequestProcessers.add(new RawRequestProcesser(this.mContext, "/page_file.js", R.raw.page_file, "application/x-javascript"));
        this.getRequestProcessers.add(new RawRequestProcesser(this.mContext, "/page_video.js", R.raw.page_video, "application/x-javascript"));
        this.getRequestProcessers.add(new RawRequestProcesser(this.mContext, "/page_movie.js", R.raw.page_movie, "application/x-javascript"));
        this.getRequestProcessers.add(new RawRequestProcesser(this.mContext, "/page_browser.js", R.raw.page_browser, "application/x-javascript"));
        this.getRequestProcessers.add(new RawRequestProcesser(this.mContext, "/app_shell.js", R.raw.app_shell, "application/x-javascript"));
        this.getRequestProcessers.add(new RawRequestProcesser(this.mContext, "/favicon.ico", R.drawable.ic_launcher, "image/x-icon"));
        this.getRequestProcessers.add(new FileRequestProcesser(this.mContext));
        this.getRequestProcessers.add(new AppIconRequestProcesser(this.mContext));
        this.getRequestProcessers.add(new TVRequestProcesser(this.mContext));
        this.getRequestProcessers.add(new MouseRequestProcesser(this.mContext, this));
        this.getRequestProcessers.add(new OtherGetRequestProcesser(this.mContext));
        this.getRequestProcessers.add(this.liveRequestProcesser);
        this.getRequestProcessers.add(this.movieRequestProcesser);
        this.getRequestProcessers.add(this.browserRequestProcesser);
    }
    private void addPostRequestProcessers(){
        this.postRequestProcessers.add(new InputRequestProcesser(this.mContext, this));
        this.postRequestProcessers.add(new MouseRequestProcesser(this.mContext, this));
        this.postRequestProcessers.add(new UploadRequestProcesser(this.mContext));
        this.postRequestProcessers.add(new AppRequestProcesser(this.mContext));
        this.postRequestProcessers.add(new PlayRequestProcesser(this.mContext));
        this.postRequestProcessers.add(new FileRequestProcesser(this.mContext));
        this.postRequestProcessers.add(new TVRequestProcesser(this.mContext));
        this.postRequestProcessers.add(new TorrentRequestProcesser(this.mContext));
        this.postRequestProcessers.add(new OtherPostRequestProcesser(this.mContext));
        this.postRequestProcessers.add(this.liveRequestProcesser);
        this.postRequestProcessers.add(this.movieRequestProcesser);
        this.postRequestProcessers.add(this.browserRequestProcesser);
    }


    @Override
    public Response serve(IHTTPSession session) {
        Log.i(IMEService.TAG, "接收到HTTP请求：" + session.getMethod() + " " + session.getUri());
        if(!session.getUri().isEmpty()) {
            String fileName = session.getUri().trim();
            if (fileName.indexOf('?') >= 0) {
                fileName = fileName.substring(0, fileName.indexOf('?'));
            }
            if (session.getMethod() == Method.GET) {
                for(RequestProcesser processer : this.getRequestProcessers){
                    if(processer.isRequest(session, fileName)){
                        return processer.doResponse(session, fileName, session.getParms(), null);
                    }
                }
            } else if (session.getMethod() == Method.POST) {
                Map<String, String> files = new HashMap<String, String>();
                try {
                    session.parseBody(files);
                } catch (IOException ioex) {
                    return createPlainTextResponse(NanoHTTPD.Response.Status.INTERNAL_ERROR,  "SERVER INTERNAL ERROR: IOException: " + ioex.getMessage());
                } catch (NanoHTTPD.ResponseException rex) {
                    return createPlainTextResponse(rex.getStatus(),  rex.getMessage());
                }
                for(RequestProcesser processer : this.postRequestProcessers){
                    if(processer.isRequest(session, fileName)){
                        return processer.doResponse(session, fileName, session.getParms(), files);
                    }
                }
            }
        }
        //default page: index.html
        return this.getRequestProcessers.get(0).doResponse(session, "", null, null);
    }
}
