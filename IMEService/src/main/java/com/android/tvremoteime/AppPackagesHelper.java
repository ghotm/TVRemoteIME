package com.android.tvremoteime;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.provider.Settings;
import android.util.Log;
import android.util.LruCache;

import androidx.core.content.FileProvider;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import com.android.tvremoteime.adb.AdbUtil;
/**
 * Created by kingt on 2018/1/9.
 */

public class AppPackagesHelper {

    public static class AppInfo implements Serializable{
        private String lable;
        private String packageName;
        private String apkPath;
        private boolean isSysApp;

        public String getLable() {
            return lable;
        }

        public void setLable(String lable) {
            this.lable = lable;
        }

        public String getPackageName() {
            return packageName;
        }

        public void setPackageName(String packageName) {
            this.packageName = packageName;
        }

        public boolean isSysApp() {
            return isSysApp;
        }

        public void setSysApp(boolean sysApp) {
            isSysApp = sysApp;
        }
        public JSONObject toJSONObject()
        {
            JSONObject obj = new JSONObject();
            try {
                obj.put("lable", getLable());
                obj.put("packageName", getPackageName());
                obj.put("apkPath", getApkPath());
                obj.put("isSysApp",  isSysApp());
            }catch (JSONException e) {
                e.printStackTrace();
            }
            return obj;
        }

        public String getApkPath() {
            return apkPath;
        }

        public void setApkPath(String apkPath) {
            this.apkPath = apkPath;
        }
    }

    public static String getCurrentPackageVersion(Context context){
        String version = "1.0.0";
        try {
            PackageInfo packageInfo = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            version = packageInfo.versionName;
        }catch (PackageManager.NameNotFoundException e){}
        return version;
    }

    public static List<AppInfo> queryAppInfo(Context context, boolean containSysApp){
        PackageManager pm = context.getPackageManager();
        // 注意：不能用 MATCH_UNINSTALLED_PACKAGES，否则会把「已卸载但保留数据」的应用也列出来（幽灵条目）
        List<ApplicationInfo> listAppcations = pm
                .getInstalledApplications(0);
        List<AppInfo> appInfos = new ArrayList<AppInfo>();
        for (ApplicationInfo app : listAppcations) {
            if(containSysApp || (app.flags & ApplicationInfo.FLAG_SYSTEM) == 0) {
                boolean isSysApp = (app.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                //过滤掉系统底层的app
                if(isSysApp &&
                        (app.packageName.startsWith("com.android.") || app.packageName.equals("android")))continue;
                AppInfo appInfo = new AppInfo();
                appInfo.setLable((String) app.loadLabel(pm));
                appInfo.setPackageName(app.packageName);
                appInfo.setApkPath(app.sourceDir);
                appInfo.setSysApp(isSysApp);
                appInfos.add(appInfo);
            }
        }
        Collections.sort(appInfos, new Comparator<AppInfo>() {
            @Override
            public int compare(AppInfo o1, AppInfo o2) {
                int i1 = (o1.isSysApp ? 2 : 1);
                int i2 = (o2.isSysApp ? 2 : 1);
                if(i1 == i2){
                    return o1.getLable().compareTo(o2.getLable());
                }else{
                    return (i1 < i2) ? -1 : 1;
                }
            }
        });
        return  appInfos;
    }
    public static String getQueryAppInfoJsonString(Context context, boolean containSysApp){
        List<AppInfo> appInfos = queryAppInfo(context, containSysApp);
        JSONArray array = new JSONArray();
        for(AppInfo app : appInfos){
            array.put(app.toJSONObject());
        }
        return  array.toString();
    }

    private static ApplicationInfo getApplicationInfo(String packageName, Context context){
        ApplicationInfo applicationInfo = null;
        if(!packageName.isEmpty()) {
            PackageManager pm = context.getPackageManager();
            try {
                applicationInfo = pm.getApplicationInfo(packageName, 0);
            }catch (PackageManager.NameNotFoundException ex){
                applicationInfo = null;
            }
        }
        return  applicationInfo;
    }

    public static void installPackage(final File apkFile, final Context context){
        try {
            PackageManager pm = context.getPackageManager();
            // 用 FileProvider 生成 content:// URI（Uri.fromFile 在 Android 7+ 会抛 FileUriExposedException）
            Uri uri = androidx.core.content.FileProvider.getUriForFile(context,
                    context.getPackageName() + ".fileprovider", apkFile);
            String apkMimeType = "application/vnd.android.package-archive";
            int installFlags = Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION;

            // 1. 优先显式使用系统 PackageInstaller：
            //    部分设备上 APK 的 ACTION_VIEW 默认入口会被第三方应用（如 AppManager）抢占，导致弹出错误界面
            String[][] systemInstallers = new String[][]{
                    {"com.android.packageinstaller", "com.android.packageinstaller.InstallStart"},
                    {"com.google.android.packageinstaller", "com.google.android.packageinstaller.InstallStart"}
            };
            for (String[] installer : systemInstallers) {
                Intent explicit = new Intent();
                explicit.addFlags(installFlags);
                explicit.setAction(Intent.ACTION_VIEW);
                explicit.setDataAndType(uri, apkMimeType);
                explicit.setClassName(installer[0], installer[1]);
                try {
                    if (pm.resolveActivity(explicit, 0) != null) {
                        context.startActivity(explicit);
                        Log.i(IMEService.TAG, String.format("已安装应用包[%s]", apkFile.getName()));
                        return;
                    }
                } catch (Exception ignore) {
                    // 该候选安装器不可用，尝试下一个
                }
            }
            // 2. 模糊定位：查询能处理 APK 安装意图的 Activity
            Intent viewIntent = new Intent();
            viewIntent.addFlags(installFlags);
            viewIntent.setAction(Intent.ACTION_VIEW);
            viewIntent.setDataAndType(uri, apkMimeType);
            List<ResolveInfo> infos = pm.queryIntentActivities(viewIntent, 0);
            // 2.1 优先选择系统安装器（包名含 packageinstaller 或类名含 installstart），跳过第三方拦截器
            for (ResolveInfo info : infos) {
                if (info.activityInfo == null) continue;
                String pkgName = info.activityInfo.packageName == null ? "" : info.activityInfo.packageName.toLowerCase();
                String clsName = info.activityInfo.name == null ? "" : info.activityInfo.name.toLowerCase();
                if (!pkgName.contains("packageinstaller") && !clsName.contains("installstart")) continue;
                Intent explicit = new Intent(viewIntent);
                explicit.setClassName(info.activityInfo.packageName, info.activityInfo.name);
                try {
                    context.startActivity(explicit);
                    Log.i(IMEService.TAG, String.format("已安装应用包[%s]", apkFile.getName()));
                    return;
                } catch (Exception ignore) {
                    // 尝试下一个
                }
            }
            // 2.2 退而求其次：任意能处理该意图的组件
            for (ResolveInfo info : infos) {
                if (info.activityInfo == null) continue;
                Intent explicit = new Intent(viewIntent);
                explicit.setClassName(info.activityInfo.packageName, info.activityInfo.name);
                try {
                    context.startActivity(explicit);
                    Log.i(IMEService.TAG, String.format("已安装应用包[%s]", apkFile.getName()));
                    return;
                } catch (Exception ignore) {
                    // 尝试下一个
                }
            }
            // 3. 系统默认解析（可能被第三方安装器接管）
            if (pm.resolveActivity(viewIntent, 0) != null) {
                context.startActivity(viewIntent);
                Log.i(IMEService.TAG, String.format("已安装应用包[%s]", apkFile.getName()));
                return;
            }
            Log.e(IMEService.TAG, String.format("安装应用包[%s]出错：未找到可用的系统安装器", apkFile.getName()));
        }catch (Exception ex){
            Log.e(IMEService.TAG, String.format("安装应用包[%s]出错", apkFile.getName()), ex);
        }
    }

    /**
     * 卸载应用（与安装一致：优先直接调用系统卸载界面）
     * 1. 显式启动 PackageInstaller 的卸载页面（部分定制固件不响应隐式 ACTION_DELETE）
     * 2. 隐式 ACTION_DELETE（系统原生卸载页）
     * 3. 传统卸载页：android.intent.action.UNINSTALL_PACKAGE
     * 4. 通过内置 ADB 客户端执行 pm uninstall（需电视已开启网络调试）
     */
    public static String uninstallPackage(final String packageName, final Context context){
        if(getApplicationInfo(packageName, context) == null){
            return "error:应用不存在";
        }
        // 1. 优先：通过内置 ADB 静默卸载并校验（无需用户在设备上确认，最可靠）
        String adbResult = uninstallByAdbAndVerify(packageName, context);
        if("ok".equals(adbResult)){
            Log.i(IMEService.TAG, String.format("已通过 ADB 卸载应用包[%s]", packageName));
            return "ok";
        }
        // 2. 回退：打开系统卸载界面（需用户在设备上确认；Android 10+ 可能因后台启动限制而不显示）
        if(launchSystemUninstall(packageName, context)){
            Log.i(IMEService.TAG, String.format("已打开系统卸载界面[%s]", packageName));
            return "launch";
        }
        Log.e(IMEService.TAG, String.format("删除应用包[%s]失败：ADB(%s)，且系统无卸载入口", packageName, adbResult));
        return "error:" + (adbResult == null ? "ADB 不可用且系统无卸载入口" : adbResult);
    }

    /**
     * 通过内置 ADB 客户端执行 pm uninstall 并校验是否真的卸载成功
     * @return "ok" 表示卸载成功；否则返回失败原因描述
     */
    private static String uninstallByAdbAndVerify(final String packageName, final Context context){
        try {
            // 命令注入防护：包名必须为合法格式，才允许拼入 shell 命令
            if(packageName == null || !packageName.matches("[A-Za-z0-9_.]+")){
                return "包名不合法";
            }
            String output = AdbUtil.execShell(context, "pm uninstall --user 0 " + packageName, 8000);
            if(output == null){
                return "ADB 连接不可用（请在设备上开启网络调试后重试）";
            }
            String text = output.trim();
            if(text.contains("Success")){
                return "ok";
            }
            // 部分固件卸载成功但输出为空，再核对一次包是否仍然存在
            if(getApplicationInfo(packageName, context) == null){
                return "ok";
            }
            return text.isEmpty() ? "ADB 卸载失败（无输出）" : text;
        }catch (Exception ex){
            Log.e(IMEService.TAG, String.format("通过 ADB 卸载应用包[%s]出错", packageName), ex);
            return "ADB 异常：" + ex.getMessage();
        }
    }

    /**
     * 打开系统卸载界面（显式 → 隐式 → 传统入口）
     * @return 是否成功启动某个卸载界面
     */
    private static boolean launchSystemUninstall(final String packageName, final Context context){
        try {
            PackageManager pm = context.getPackageManager();
            Uri packageUri = Uri.parse("package:" + packageName);
            // 1. 显式启动系统卸载界面（与安装使用 InstallStart 同理，兼容不响应隐式意图的定制固件）
            String[][] uninstallers = new String[][]{
                    {"com.android.packageinstaller", "com.android.packageinstaller.UninstallerActivity"},
                    {"com.google.android.packageinstaller", "com.google.android.packageinstaller.UninstallerActivity"}
            };
            for(String[] uninstaller : uninstallers){
                Intent explicit = new Intent();
                explicit.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                explicit.setAction(Intent.ACTION_DELETE);
                explicit.setData(packageUri);
                explicit.setClassName(uninstaller[0], uninstaller[1]);
                if(pm.resolveActivity(explicit, 0) != null){
                    try {
                        context.startActivity(explicit);
                        return true;
                    } catch (Exception ignore) { }
                }
            }
            // 2. 隐式系统原生卸载入口
            Intent intent = new Intent();
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            intent.setAction(Intent.ACTION_DELETE);
            intent.setData(packageUri);
            if (pm.resolveActivity(intent, 0) != null) {
                context.startActivity(intent);
                return true;
            }
            // 3. 传统卸载入口（部分固件用 UNINSTALL_PACKAGE）
            Intent uninstallIntent = new Intent();
            uninstallIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            uninstallIntent.setAction("android.intent.action.UNINSTALL_PACKAGE");
            uninstallIntent.setData(packageUri);
            if (pm.resolveActivity(uninstallIntent, 0) != null) {
                context.startActivity(uninstallIntent);
                return true;
            }
            return false;
        }catch (Exception ex){
            Log.e(IMEService.TAG, String.format("打开系统卸载界面[%s]出错", packageName), ex);
            return false;
        }
    }

    /**
     * 解析应用启动入口：
     * 1. 优先探测 LEANBACK_LAUNCHER（TV 应用常只有该入口，getLaunchIntentForPackage 查不到）
     * 2. 再探测 CATEGORY_LAUNCHER（手机版入口）
     * 3. 都无则回退 getLaunchIntentForPackage
     * 返回的 Intent 一律带 FLAG_ACTIVITY_NEW_TASK（Service 上下文启动 Activity 必需）
     */
    private static Intent resolveLaunchIntent(PackageManager pm, String packageName){
        String[] categories = new String[]{Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER};
        for(String category : categories){
            Intent probe = new Intent(Intent.ACTION_MAIN);
            probe.setPackage(packageName);
            probe.addCategory(category);
            ResolveInfo resolveInfo = pm.resolveActivity(probe, 0);
            if(resolveInfo != null && resolveInfo.activityInfo != null){
                Intent launchIntent = new Intent(Intent.ACTION_MAIN);
                launchIntent.setClassName(packageName, resolveInfo.activityInfo.name);
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                return launchIntent;
            }
        }
        Intent launchIntent = pm.getLaunchIntentForPackage(packageName);
        if(launchIntent != null){
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        return launchIntent;
    }

    /**
     * 运行应用
     * @return "ok" 启动成功；"error:未找到应用入口" 解析不到入口；"error:" + 异常消息 启动出错
     */
    public static String runPackage(final String packageName, final Context context){
        if(getApplicationInfo(packageName, context) == null) return "error:未找到应用入口";
        try {
            PackageManager pm = context.getPackageManager();
            Intent intent = resolveLaunchIntent(pm, packageName);
            if(intent == null){
                return "error:未找到应用入口";
            }
            // 后台 Service 上下文启动 Activity 在 Android 10+ 可能被系统静默拦截（不抛异常），
            // 因此同时通过 ADB 通道用 am start 拉起（与桌面点图标等效）。
            // 说明：am 调用必须放后台线程，避免持 ADB 连接锁阻塞按键发送。
            try {
                context.startActivity(intent);
            } catch (Exception ignore) { }
            final Intent amIntent = intent;
            new Thread(new Runnable() {
                @Override
                public void run() {
                    String amResult = launchByAm(packageName, amIntent, context);
                    Log.i(IMEService.TAG, String.format("已运行应用包[%s] am=%s", packageName, amResult));
                }
            }, "am-start").start();
            return "ok";
        }catch (Exception ex){
            Log.e(IMEService.TAG, String.format("运行应用包[%s]出错", packageName), ex);
            return "error:" + (ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
        }
    }

    /** 通过 ADB 执行 am start（带 --user 0 与 -n 组件），返回命令输出或 null */
    private static String launchByAm(String packageName, Intent intent, Context context){
        try {
            StringBuilder cmd = new StringBuilder("am start --user 0 -a android.intent.action.MAIN");
            if(intent.getComponent() != null){
                // 显式组件：已确定目标 Activity，不再附加 LAUNCHER category（避免 leanback 入口语义错位）
                cmd.append(" -n ").append(intent.getComponent().getPackageName())
                        .append("/").append(intent.getComponent().getClassName());
            } else {
                cmd.append(" -p ").append(packageName)
                        .append(" -c android.intent.category.LAUNCHER");
            }
            return AdbUtil.execShell(context, cmd.toString(), 3000);
        } catch (Throwable t) {
            return null;
        }
    }
    /**
     * 打开系统设置（多级回退，兼容标准系统与 TCL 等定制固件）
     * 1. 参数为显式包名 → 按包名启动其入口
     * 2. 参数为标准 action → 解析存在才启动（避免 ActivityNotFoundException）
     * 3. 常见系统设置包（com.android.settings / com.tcl.settings 等）逐个尝试启动
     * 4. 全部失败返回失败文本（调用方提示用户）
     * @return "ok" 启动成功；否则 "error:" + 失败原因
     */
        public static String runSystemPackage(final String packageName, final Context context){
        try {
            PackageManager pm = context.getPackageManager();
            // 1. 通用方案：参数含点优先按包名、再按 action 尝试（resolveActivity 通过才启动）
            if(packageName != null && packageName.contains(".")){
                Intent pkgIntent = new Intent(Intent.ACTION_MAIN);
                pkgIntent.setPackage(packageName);
                pkgIntent.addCategory(Intent.CATEGORY_LAUNCHER);
                pkgIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                if(pm.resolveActivity(pkgIntent, 0) != null){
                    context.startActivity(pkgIntent);
                    Log.i(IMEService.TAG, String.format("已运行系统应用包[%s]", packageName));
                    return "ok";
                }
                Intent actionIntent = new Intent(packageName);
                actionIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                if(pm.resolveActivity(actionIntent, 0) != null){
                    context.startActivity(actionIntent);
                    Log.i(IMEService.TAG, String.format("已运行系统应用包[%s]", packageName));
                    return "ok";
                }
            }
            // 2. 已知设置包优先（覆盖主流系统与常见电视品牌，比动态扫描更可靠）
            String[] settingsPkgs = new String[]{"com.android.settings", "com.tcl.settings",
                    "com.hisense.settings", "com.skyworth.settings", "com.letv.settings",
                    "com.miui.settings", "com.huawei.android.settings"};
            for(String pkg : settingsPkgs){
                Intent launchIntent = pm.getLaunchIntentForPackage(pkg);
                if(launchIntent != null){
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    context.startActivity(launchIntent);
                    Log.i(IMEService.TAG, String.format("已运行系统应用包[%s]", pkg));
                    return "ok";
                }
            }
            // 3. 模糊定位兜底：动态扫描系统应用，仅精确匹配「设置」类，避免误命中第三方应用
            List<ApplicationInfo> apps = pm.getInstalledApplications(0);
            for (ApplicationInfo ai : apps) {
                String pkg = ai.packageName;
                if (pkg == null || pkg.equals(context.getPackageName())) continue;
                if ((ai.flags & ApplicationInfo.FLAG_SYSTEM) == 0) continue; // 仅系统应用
                String label = null;
                try { label = String.valueOf(pm.getApplicationLabel(ai)); } catch (Exception ignore) {}
                String pkgLower = pkg.toLowerCase();
                boolean isSettings = pkgLower.endsWith(".settings")
                        || (label != null && ("设置".equals(label.trim()) || "Settings".equalsIgnoreCase(label.trim())));
                if (isSettings) {
                    Intent launchIntent = pm.getLaunchIntentForPackage(pkg);
                    if (launchIntent != null) {
                        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        try {
                            context.startActivity(launchIntent);
                            Log.i(IMEService.TAG, String.format("已运行系统应用包[%s]", pkg));
                            return "ok";
                        } catch (Exception ignore) { }
                    }
                }
            }
        }catch (Exception ex){
            Log.e(IMEService.TAG, String.format("运行系统应用包[%s]出错", packageName), ex);
            return "error:" + (ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
        }
        return "error:未找到系统应用入口";
    }
    // 图标最大边长：防止自适应图标等返回超大尺寸导致 OOM（按比例等比缩放）
    private static final int APP_ICON_MAX_SIZE = 256;
    // 图标 PNG 字节的内存缓存，key 为包名；按条目数限制容量（约 200 个图标）
    private static final int APP_ICON_CACHE_MAX_COUNT = 200;
    private static LruCache<String, byte[]> sAppIconCache = new LruCache<String, byte[]>(APP_ICON_CACHE_MAX_COUNT);

    public static byte[] getAppIcon(String packageName, Context context){
        if(packageName == null) return null;
        // 优先命中内存缓存，避免重复加载 Drawable 与 PNG 重绘
        byte[] cached = sAppIconCache.get(packageName);
        if(cached != null) return cached;

        ApplicationInfo applicationInfo = getApplicationInfo(packageName, context);
        if(applicationInfo == null) return  null;
        Drawable icon = applicationInfo.loadIcon(context.getPackageManager());
        if(icon == null) return null;
        // Android 8.0+ 自适应图标等并非 BitmapDrawable 子类，不能强制转型；
        // 统一用 Canvas 绘制到 Bitmap（兼容任意 Drawable 实现）
        int width = Math.max(icon.getIntrinsicWidth(), 1);
        int height = Math.max(icon.getIntrinsicHeight(), 1);
        // 尺寸钳制：最大边不超过 APP_ICON_MAX_SIZE，保持原始宽高比例
        if (width > APP_ICON_MAX_SIZE || height > APP_ICON_MAX_SIZE) {
            float scale = Math.min(
                    (float) APP_ICON_MAX_SIZE / (float) width,
                    (float) APP_ICON_MAX_SIZE / (float) height);
            width = Math.max((int) (width * scale), 1);
            height = Math.max((int) (height * scale), 1);
        }
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        icon.setBounds(0, 0, width, height);
        icon.draw(canvas);

        ByteArrayOutputStream data = new ByteArrayOutputStream();
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, data);
        byte[] result = data.toByteArray();
        // 写入内存缓存，后续同一包名直接命中
        sAppIconCache.put(packageName, result);
        return result;
    }
}
