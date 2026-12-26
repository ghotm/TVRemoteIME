package com.android.tvremoteime;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;
import android.os.Handler;
import android.text.TextUtils;
import android.util.JsonReader;
import android.util.Log;
import android.view.WindowManager;

import com.android.tvremoteime.http.HTTPGet;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.Set;
/**
 * Created by kingt on 2018/4/11.
 */
public class AutoUpdateManager {
    private static String TAG = "AutoUpdateManager";
    private Context context;
    private Handler handler;
    private File localFile = null;
    private static String VERSION_URL = "https://gitee.com/kingthy/TVRemoteIME/raw/master/released/version.json";
    public AutoUpdateManager(Context context, Handler handler){
        this.context = context;
        this.handler = handler;
        this.localFile = new File(context.getExternalCacheDir(), context.getString(R.string.app_name) + ".apk");
        this.startUpdateThread();
    }

    private void startUpdateThread(){
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try{
                    JSONObject versionObj = getServerVersionObj();
                    if(versionObj != null && needUpdate(versionObj)){
                        if(downloadInstallAPK(versionObj)){
                            String message = versionObj.has("message") ? versionObj.getString("message") : "";
                            String versionName = versionObj.has("versionName") ? versionObj.getString("versionName") : AppPackagesHelper.getCurrentPackageVersion(context);
                            StringBuilder msg = new StringBuilder();
                            msg.append("发现新版本：").append(versionName);
                            if(!TextUtils.isEmpty(message)){
                                msg.append("\r\n更新内容：\r\n\r\n").append(message);
                            }
                            final String content = msg.toString();
                            final boolean forced = versionObj.has("forced") && versionObj.getBoolean("forced");

                            handler.post(new Runnable() {
                                @Override
                                public void run() {
                                    AlertDialog.Builder builder = new AlertDialog.Builder(context);
                                    builder.setTitle(context.getString(R.string.app_name) + "版本更新提示").setIcon(R.drawable.ic_launcher);
                                    builder.setMessage(content);
                                    if (!forced) {
                                        builder.setPositiveButton("稍后更新", new DialogInterface.OnClickListener() {
                                            @Override
                                            public void onClick(DialogInterface dialog, int which) {
                                                dialog.dismiss();
                                            }
                                        });
                                    }
                                    builder.setNegativeButton("马上更新", new DialogInterface.OnClickListener() {
                                        @Override
                                        public void onClick(DialogInterface dialog, int which) {
                                            installUpdateApk();
                                            dialog.dismiss();
                                        }
                                    });
                                    try {
                                        AlertDialog dialog = builder.create();
                                        dialog.getWindow().setType(WindowManager.LayoutParams.TYPE_SYSTEM_ALERT);
                                        dialog.setCanceledOnTouchOutside(false);
                                        dialog.show();
                                    } catch (Exception ex) {
                                        // 弹窗兜底分支：同样先过签名校验，通过才允许安装
                                        installUpdateApk();
                                    }
                                }
                            });
                        }
                    }
                }catch (Exception e){
                    Log.e(TAG, "startUpdateThread", e);
                }
            }
        });
        thread.start();
    }

    private int getCurrentPackageVersion(){
        try {
            PackageInfo packageInfo = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            return packageInfo.versionCode;
        }catch (PackageManager.NameNotFoundException e){}
        return -1;
    }

    /**
     * 校验更新 APK 签名通过后发起安装；签名缺失或与当前应用不一致则拒绝安装。
     */
    private void installUpdateApk(){
        if(this.localFile == null || !isUpdateApkSignatureValid(this.localFile)){
            Log.w(TAG, "installUpdateApk: update APK signature missing or mismatch, install refused.");
            // 给用户明确反馈，避免点击「马上更新」后无任何反应
            if (context != null) {
                Environment.toastInHandler(context, "更新包签名校验失败，已取消安装");
            }
            return;
        }
        AppPackagesHelper.installPackage(this.localFile, context);
    }

    /**
     * 比较下载的更新 APK 与当前已安装应用的签名证书（SHA-256 摘要集合是否相交）。
     * 拿不到任一方签名（null/空）时返回 false（拒绝安装）。
     */
    private boolean isUpdateApkSignatureValid(File apkFile){
        try {
            PackageManager pm = context.getPackageManager();
            String apkPath = apkFile.getAbsolutePath();
            // 部分 ROM 的 getPackageArchiveInfo 需要 GET_SIGNATURES 才返回签名，两种 flags 都传，任一拿到即可
            int archiveFlags = PackageManager.GET_SIGNING_CERTIFICATES | PackageManager.GET_SIGNATURES;
            PackageInfo ownInfo;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                ownInfo = pm.getPackageInfo(context.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
            } else {
                ownInfo = pm.getPackageInfo(context.getPackageName(), PackageManager.GET_SIGNATURES);
            }
            PackageInfo apkInfo = pm.getPackageArchiveInfo(apkPath, archiveFlags);

            Set<String> ownDigests = extractSignatureDigests(ownInfo);
            Set<String> apkDigests = extractSignatureDigests(apkInfo);
            if (ownDigests.isEmpty()) {
                Log.w(TAG, "isUpdateApkSignatureValid: cannot read own package signatures");
                return false;
            }
            if (apkDigests.isEmpty()) {
                Log.w(TAG, "isUpdateApkSignatureValid: cannot read downloaded APK signatures, path=" + apkPath);
                return false;
            }
            for (String digest : apkDigests) {
                if (ownDigests.contains(digest)) {
                    return true;
                }
            }
            Log.w(TAG, "isUpdateApkSignatureValid: APK signature does not match current app, path=" + apkPath);
            return false;
        } catch (Exception e) {
            Log.w(TAG, "isUpdateApkSignatureValid", e);
            return false;
        }
    }

    /**
     * 提取 PackageInfo 中全部签名证书的 SHA-256 摘要（十六进制小写）。
     * 优先 SigningInfo（API 28+），回退 deprecated 的 signatures 字段（兼容旧 ROM 及 getPackageArchiveInfo）。
     */
    private static Set<String> extractSignatureDigests(PackageInfo info){
        Set<String> result = new HashSet<String>();
        if(info == null) return result;

        Signature[] signatures = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && info.signingInfo != null) {
            signatures = info.signingInfo.getApkContentsSigners();
        }
        if (signatures == null && info.signatures != null) {
            signatures = info.signatures;
        }
        if (signatures == null) return result;

        for (Signature signature : signatures) {
            if (signature == null) continue;
            try {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                byte[] digest = md.digest(signature.toByteArray());
                StringBuilder hex = new StringBuilder(digest.length * 2);
                for (byte b : digest) {
                    hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                    hex.append(Character.forDigit(b & 0xF, 16));
                }
                result.add(hex.toString());
            } catch (NoSuchAlgorithmException e) {
                Log.w(TAG, "extractSignatureDigests", e);
            }
        }
        return result;
    }

    private JSONObject getServerVersionObj(){
        try{
            String jsonData = HTTPGet.readString(VERSION_URL);
            if (!TextUtils.isEmpty(jsonData)) {
                if(Environment.needDebug) Environment.debug(TAG, "getServerVersionObj:\r\n" + jsonData);
                return new JSONObject(jsonData);
            }
        } catch (Exception e) {
            Log.e(TAG, "getServerVersionObj", e);
        }
        return null;
    }

    private boolean needUpdate(JSONObject versionObj){
        int version = getCurrentPackageVersion();
        if(version == -1 || versionObj == null) return false;

        try {
            return (versionObj.has("versionCode") &&
                     versionObj.has("installAPK") &&
                     version < versionObj.getInt("versionCode"));
        } catch (JSONException e) {
            return false;
        }
    }

    private boolean needDownloadAPK(JSONObject versionObj) {
        try {
            if(! this.localFile.exists()) return true;

            PackageManager pm = context.getPackageManager();
            PackageInfo packInfo = pm.getPackageArchiveInfo(this.localFile.getAbsolutePath(), PackageManager.GET_ACTIVITIES);
            int localVersion = packInfo.versionCode;
            if(Environment.needDebug) Environment.debug(TAG, "needDownloadAPK: localVersion = " + localVersion);
            int version = versionObj.getInt("versionCode");
            return localVersion < version;
        }catch (Exception e){
            return true;
        }
    }

    private boolean downloadInstallAPK(JSONObject versionObj){
        try {
            if(!needDownloadAPK(versionObj)){
                return true;
            }

            String url = versionObj.getString("installAPK");
            if(TextUtils.isEmpty(url)) return false;
            if(Environment.needDebug) Environment.debug(TAG, "downloadInstallAPK starting: " + url);
            boolean flag = HTTPGet.downloadFile(url, this.localFile);
            if(Environment.needDebug) Environment.debug(TAG, "downloadInstallAPK finished. result: " + flag);
            return flag;
        } catch (Exception e) {
            Log.e(TAG, "downloadInstallAPK", e);
        }
        return false;
    }
}
