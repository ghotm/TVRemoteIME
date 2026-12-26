package com.android.tvremoteime;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.os.IBinder;
import android.text.TextUtils;
import android.util.Log;

import com.zxt.dlna.dmr.ZxtMediaRenderer;

import org.fourthline.cling.UpnpService;
import org.fourthline.cling.android.AndroidUpnpService;
import org.fourthline.cling.android.AndroidUpnpServiceImpl;

public class DLNAUtils {
    private static String TAG = "DLNAUtils";
    private static ZxtMediaRenderer mMediaRenderer = null;
    // 保存当前绑定的 ServiceConnection 与 UpnpService 引用，便于 stop 时解绑并关闭服务
    private static ServiceConnection mServiceConnection = null;
    private static AndroidUpnpService mUpnpService = null;
    // 保存绑定时使用的 ApplicationContext，stop 时即使无参调用也能安全 unbind
    private static Context mAppContext = null;
    // 标记是否处于停止中：防止 stop 后迟到的 onServiceConnected 再次创建设备
    private static boolean mStopping = false;

    public static void setDLNANameSuffix(Context context, String nameSuffix){
        SharedPreferences sharedPreferences = context.getApplicationContext().getSharedPreferences("dlna_settings", 0);
        SharedPreferences.Editor editor = sharedPreferences.edit();
        editor.putString("nameSuffix", nameSuffix);
        editor.commit();
        startDLNAService(context);
    }

    public static String getDLNANameSuffix(Context context){
        SharedPreferences sharedPreferences = context.getApplicationContext().getSharedPreferences("dlna_settings", 0);
        return sharedPreferences.getString("nameSuffix", "");
    }

    public static synchronized void startDLNAService(final Context context){
        final Context appContext = context.getApplicationContext();
        // 重复 start 前先清理已有绑定，避免泄漏旧 ServiceConnection 和多个 UpnpService 实例
        stopDLNAService();
        mStopping = false;
        mAppContext = appContext;

        mServiceConnection = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
                AndroidUpnpService upnpService = (AndroidUpnpService) service;
                Log.i(TAG, "DLNA: onServiceConnected");
                synchronized (DLNAUtils.class) {
                    // 若连接回调在 stop 之后才到达，直接忽略，避免重新注册 DLNA 设备
                    if (mStopping) {
                        Log.i(TAG, "DLNA: onServiceConnected ignored because stopping");
                        return;
                    }
                    mUpnpService = upnpService;
                }
                String dlnaName = appContext.getString(R.string.app_name);
                String dlnaNameSuffix = getDLNANameSuffix(appContext);
                if(!TextUtils.isEmpty(dlnaNameSuffix)) dlnaName += "(" + dlnaNameSuffix + ")";
                if(mMediaRenderer != null){
                    mMediaRenderer.stopAllMediaPlayers();
                    upnpService.getRegistry().removeAllLocalDevices();
                    mMediaRenderer = null;
                }
                mMediaRenderer = new ZxtMediaRenderer(1, dlnaName , appContext);
                upnpService.getRegistry().addDevice(mMediaRenderer.getDevice());
                Environment.toastInHandler(appContext, appContext.getString(R.string.app_name)  + " DLNA服务已启动");
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                Log.i(TAG, "DLNA: onServiceDisconnected");
                synchronized (DLNAUtils.class) {
                    mUpnpService = null;
                }
            }
        };
        appContext.bindService(
                new Intent(appContext, AndroidUpnpServiceImpl.class),
                mServiceConnection, Context.BIND_AUTO_CREATE);
    }

    public static synchronized void stopDLNAService(){
        mStopping = true;
        if(mMediaRenderer != null){
            // 停止投屏播放并结束 LastChange 推送线程
            mMediaRenderer.shutdown();
            mMediaRenderer = null;
        }
        if(mAppContext != null && mServiceConnection != null){
            try {
                mAppContext.unbindService(mServiceConnection);
            } catch (IllegalArgumentException e) {
                // 未绑定或已解绑时忽略，确保重复 stop 安全
                Log.w(TAG, "unbindService failed", e);
            }
        }
        mServiceConnection = null;
        mAppContext = null;

        AndroidUpnpService upnpService = mUpnpService;
        mUpnpService = null;
        if(upnpService != null){
            UpnpService service = upnpService.get();
            if(service != null){
                // 主动关闭 UPnP 服务，释放网络线程与播放器资源（若服务同时随解绑销毁，shutdown 可重复调用）
                try {
                    service.shutdown();
                } catch (Exception e) {
                    Log.w(TAG, "upnpService.shutdown failed", e);
                }
            }
        }
    }
}
