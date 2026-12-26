package com.android.tvremoteime.server;

import android.content.Context;
import android.os.Environment;
import android.text.TextUtils;


import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Array;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Map;

import fi.iki.elonen.NanoHTTPD;
import com.android.tvremoteime.AppPackagesHelper;
import com.android.tvremoteime.util.FileUtils;

/**
 * Created by kingt on 2018/1/11.
 */

public class FileRequestProcesser  implements RequestProcesser {
    private Context context;
    private SecurityManager securityManager;

    public FileRequestProcesser(Context context){
        this.context = context;
        this.securityManager = SecurityManager.getInstance();
    }

    @Override
    public boolean isRequest(NanoHTTPD.IHTTPSession session, String fileName) {
        if(session.getMethod() == NanoHTTPD.Method.GET){
            return fileName.startsWith("/file/dir/")
                    || fileName.startsWith("/file/download/");
        }
        else if(session.getMethod() == NanoHTTPD.Method.POST){
            switch (fileName) {
                case "/file/copy":
                case "/file/cut":
                case "/file/delete":
                case "/file/upload":
                case "/file/install":
                case "/file/mkdir":
                case "/file/rename":
                    return true;
            }
        }
        return false;
    }

    @Override
    public NanoHTTPD.Response doResponse(NanoHTTPD.IHTTPSession session, String fileName, Map<String, String> params, Map<String, String> files) {
        if(session.getMethod() == NanoHTTPD.Method.GET){
            if(fileName.startsWith("/file/dir/")) {
                return responseDirData(fileName.substring("/file/dir/".length()));
            }else if(fileName.startsWith("/file/download/")){
                return downloadFileData(fileName.substring("/file/download/".length()));
            }
        }
        else if(session.getMethod() == NanoHTTPD.Method.POST) {
            String paths = params.get("paths");
            switch (fileName) {
                case "/file/copy":
                    if (!TextUtils.isEmpty(paths)) {
                        batchCopyFile(params.get("targetPath"), paths);
                    }
                    return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.OK, "ok");
                case "/file/cut":
                    if (TextUtils.isEmpty(paths)) {
                        return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.OK, "fail");
                    }
                    // 返回真实结果：目标目录不存在 / 源路径非法 / rename 失败时返回 fail，而不是恒 200 ok
                    return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.OK,
                            batchCutFile(params.get("targetPath"), paths) ? "ok" : "fail");
                case "/file/delete":
                    if (!TextUtils.isEmpty(paths)) {
                        batchDeleteFile(paths);
                    }
                    return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.OK, "ok");
                case "/file/upload":
                    return uploadFile(params, files);
                case "/file/install":
                    if (!TextUtils.isEmpty(paths)) {
                        batchInstallApk(paths);
                    }
                    return RemoteServer.createJSONResponse(NanoHTTPD.Response.Status.OK, "{\"success\":true}");
                case "/file/mkdir":
                    return mkdirFile(params.get("targetPath"), params.get("name"));
                case "/file/rename":
                    return renameFile(params.get("path"), params.get("name"));
            }
        }
        return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.NOT_FOUND, "Error 404, file not found.");
    }

    private NanoHTTPD.Response responseDirData(String dirName) {
        // Validate path to prevent path traversal
        File path = securityManager.getSafeFile(dirName);
        if (path == null) {
            return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.FORBIDDEN, "Invalid path");
        }

        String root = Environment.getExternalStorageDirectory().getPath();
        JSONArray dirs = new JSONArray();
        JSONArray files = new JSONArray();
        try {
            File[] subfiles = path.listFiles();
            if (subfiles == null) subfiles = new File[0];
            Arrays.sort(subfiles, new Comparator<File>() {
                @Override
                public int compare(File f1, File f2) {
                    return f1.getName().toLowerCase().compareTo(f2.getName().toLowerCase());
                }
            });

            for (File file : subfiles) {
                if(file.isHidden()) continue;
                JSONObject item = new JSONObject();
                item.put("name", file.getName());
                String filePath = file.getPath();
                item.put("path", filePath.startsWith(root) ? filePath.substring(root.length()) : filePath);
                item.put("fullPath", filePath);
                if (file.isDirectory()) {
                    //item.put("total", 0);
                    dirs.put(item);
                }else {
                    item.put("size", file.length());
                    item.put("isMedia", FileUtils.isMediaFile(file.getName()));
                    files.put(item);
                }
            }

            JSONObject data = new JSONObject();
            if(!TextUtils.isEmpty(dirName) && !"/".equals(dirName)) {
                File parent = path.getParentFile();
                String parentPath = parent == null ? "/" : parent.getPath();
                String parentRelative = parentPath.startsWith(root) ? parentPath.substring(root.length()) : "/";
                data.put("parent", TextUtils.isEmpty(parentRelative) ? "/" : parentRelative);
            }
            data.put("dirs", dirs);
            data.put("files", files);
            return RemoteServer.createJSONResponse(NanoHTTPD.Response.Status.OK, data.toString());
        }catch (JSONException ex){
            return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.INTERNAL_ERROR,  "SERVER INTERNAL ERROR: JSONException: " + ex.getMessage());
        }
    }

    private NanoHTTPD.Response downloadFileData(String fileName){
        // Validate path to prevent path traversal
        File file = securityManager.getSafeFile(fileName);
        if (file == null) {
            return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.FORBIDDEN, "Invalid path");
        }
        if(!file.exists()){
            return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.NOT_FOUND, "Error 404, file not found.");
        }
        try{
            // 用真实文件长度作为 Content-Length；InputStream.available() 对大于 2GB 或部分流不准
            long fileLength = file.length();
            InputStream inputStream = new FileInputStream(file);
            return RemoteServer.newFixedLengthResponse(NanoHTTPD.Response.Status.OK,
                    NanoHTTPD.getMimeTypeForFile(file.getName()) + "; charset=utf-8", inputStream, fileLength);
        } catch (Exception e) {
            return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.NOT_FOUND, "Error 404, file not found.");
        }
    }

    private NanoHTTPD.Response uploadFile(Map<String, String> params, Map<String, String> files){
        String uploadFileName  = params.get("file");
        String uploadPathName  = params.get("path");
        String localFilename = files.get("file");
        boolean r = false;
        if(!TextUtils.isEmpty(uploadFileName)) {
            if (!TextUtils.isEmpty(localFilename)) {
                // Validate path to prevent path traversal
                File saveFilename = securityManager.getSafeFile(uploadPathName);
                if (saveFilename == null) {
                    return RemoteServer.createJSONResponse(NanoHTTPD.Response.Status.OK, "{\"success\":false,\"error\":\"Invalid path\"}");
                }
                File localFile = new File(localFilename);
                saveFilename = new File(saveFilename, localFile.getName());
                // 确保目标父目录存在（目标目录可能尚未创建）
                File parent = saveFilename.getParentFile();
                if (parent != null && !parent.exists()) {
                    parent.mkdirs();
                }
                r = localFile.renameTo(saveFilename);
                if (!r && localFile.exists()) {
                    // 跨挂载点（应用私有目录→公共目录）renameTo 会失败，改用流式复制回退
                    r = copyFileStream(localFile, saveFilename);
                    if (r) {
                        localFile.delete();
                    }
                }
                if (r) {
                    scanFileToMediaStore(saveFilename.getAbsolutePath());
                }
            }
        }
        return RemoteServer.createJSONResponse(NanoHTTPD.Response.Status.OK,  "{\"success\":" + (r ? "true": "false") + "}");
    }

    private boolean copyFileStream(File src, File dest) {
        try (java.io.InputStream in = new FileInputStream(src);
             java.io.OutputStream out = new java.io.FileOutputStream(dest)) {
            byte[] buf = new byte[8192];
            int len;
            while ((len = in.read(buf)) > 0) {
                out.write(buf, 0, len);
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** 文件名合法性：禁止路径分隔符与相对引用，仅保留常见字符 */
    private static boolean isValidName(String name){
        if (TextUtils.isEmpty(name)) return false;
        if (name.contains("/") || name.contains("\\")) return false;
        if (name.contains("..")) return false;
        name = name.trim();
        return !TextUtils.isEmpty(name) && name.length() <= 255;
    }

    /** 在 targetPath 目录下新建文件夹 */
    private NanoHTTPD.Response mkdirFile(String targetPath, String name){
        if (!isValidName(name)) {
            return RemoteServer.createJSONResponse(NanoHTTPD.Response.Status.OK, "{\"success\":false,\"error\":\"名称不合法\"}");
        }
        File dir = securityManager.getSafeFile(targetPath);
        if (dir == null) {
            return RemoteServer.createJSONResponse(NanoHTTPD.Response.Status.OK, "{\"success\":false,\"error\":\"Invalid path\"}");
        }
        File newDir = new File(dir, name.trim());
        boolean ok = newDir.mkdir() || (newDir.exists() && newDir.isDirectory());
        if (ok) scanDirToMediaStore(newDir.getParentFile());
        return RemoteServer.createJSONResponse(NanoHTTPD.Response.Status.OK, "{\"success\":" + (ok ? "true" : "false") + "}");
    }

    /** 重命名/移动单个文件或目录到 targetPath 目录下的新名字（同目录即重命名，跨目录即移动） */
    private NanoHTTPD.Response renameFile(String sourcePath, String newNameWithTarget){
        // newNameWithTarget 格式："targetPath|newName"，与批量接口的 '|' 分隔保持一致
        if (TextUtils.isEmpty(newNameWithTarget)) {
            return RemoteServer.createJSONResponse(NanoHTTPD.Response.Status.OK, "{\"success\":false,\"error\":\"参数缺失\"}");
        }
        int idx = newNameWithTarget.lastIndexOf('|');
        if (idx <= 0) {
            return RemoteServer.createJSONResponse(NanoHTTPD.Response.Status.OK, "{\"success\":false,\"error\":\"参数格式错误\"}");
        }
        String targetPath = newNameWithTarget.substring(0, idx);
        String newName = newNameWithTarget.substring(idx + 1);
        if (!isValidName(newName)) {
            return RemoteServer.createJSONResponse(NanoHTTPD.Response.Status.OK, "{\"success\":false,\"error\":\"名称不合法\"}");
        }
        File source = securityManager.getSafeFile(sourcePath);
        File targetDir = securityManager.getSafeFile(targetPath);
        if (source == null || targetDir == null || !source.exists() || !targetDir.isDirectory()) {
            return RemoteServer.createJSONResponse(NanoHTTPD.Response.Status.OK, "{\"success\":false,\"error\":\"Invalid path\"}");
        }
        File target = new File(targetDir, newName.trim());
        if (target.exists()) {
            return RemoteServer.createJSONResponse(NanoHTTPD.Response.Status.OK, "{\"success\":false,\"error\":\"目标已存在同名文件\"}");
        }
        boolean ok = source.renameTo(target);
        if (!ok) {
            // 跨挂载点 rename 失败：文件用流式复制+删除回退（目录不回退，提示失败）
            if (!source.isDirectory()) {
                ok = copyFileStream(source, target);
                if (ok) source.delete();
            }
        }
        if (ok) {
            scanDirToMediaStore(target.getParentFile());
            scanFileToMediaStore(target.getAbsolutePath());
        }
        return RemoteServer.createJSONResponse(NanoHTTPD.Response.Status.OK, "{\"success\":" + (ok ? "true" : "false") + (ok ? "" : ",\"error\":\"移动失败（可能跨磁盘）\"") + "}");
    }

    private void batchDeleteFile(String paths){
        String[] pathData = paths.split("\\|");
        for(String p : pathData){
            if(!TextUtils.isEmpty(p)) {
                // Validate path to prevent path traversal
                File path = securityManager.getSafeFile(p);
                if (path != null) {
                    RemoteServerFileManager.deleteFile(path);
                }
            }
        }
    }
    private void batchCopyFile(String targetPath, String paths){
        // Validate target path
        File targetPathFile = securityManager.getSafeFile(targetPath);
        if(targetPathFile == null || !targetPathFile.exists()) return;

        String[] pathData = paths.split("\\|");
        for(String p : pathData){
            if(!TextUtils.isEmpty(p)) {
                // Validate source path
                File source = securityManager.getSafeFile(p);
                if (source != null) {
                    RemoteServerFileManager.copyFile(source, targetPathFile);
                }
            }
        }
        scanDirToMediaStore(targetPathFile);
    }
    private boolean batchCutFile(String targetPath, String paths){
        // Validate target path
        File targetPathFile = securityManager.getSafeFile(targetPath);
        if(targetPathFile == null || !targetPathFile.exists()) return false;

        boolean anySuccess = false;
        String[] pathData = paths.split("\\|");
        for(String p : pathData){
            if(!TextUtils.isEmpty(p)) {
                // Validate source path
                File source = securityManager.getSafeFile(p);
                if (source != null && source.exists()) {
                    RemoteServerFileManager.cutFile(source, targetPathFile);
                    // cutFile 内部只做 renameTo 且吞掉失败；以源文件是否已被移走判定结果
                    File moved = new File(targetPathFile, source.getName());
                    if (!source.exists() && moved.exists()) {
                        anySuccess = true;
                    }
                }
            }
        }
        scanDirToMediaStore(targetPathFile);
        return anySuccess;
    }

    /**
     * 批量安装选中的 APK 文件（仅安装 .apk 后缀的文件）
     */
    private void batchInstallApk(String paths){
        String[] pathData = paths.split("\\|");
        for(String p : pathData){
            if(TextUtils.isEmpty(p)) continue;
            if(!p.toLowerCase().endsWith(".apk")) continue;
            // Validate path to prevent path traversal
            File file = securityManager.getSafeFile(p);
            if (file != null && file.exists()) {
                AppPackagesHelper.installPackage(file, context);
            }
        }
    }

    /**
     * 通知 MediaScanner 扫描文件，使其写入 MediaStore 索引。
     * Android 11 分区存储下，应用通过 File API 写入公共目录的文件不会被自动索引，
     * 其他文件管理器（如 MiXplorer）通过 FUSE 将看不到该文件，扫描后即可见。
     */
    private void scanFileToMediaStore(String path) {
        try {
            android.media.MediaScannerConnection.scanFile(context, new String[]{path}, null, null);
        } catch (Exception e) {
            android.util.Log.e("FileRequestProcesser", "通知媒体扫描失败: " + path, e);
        }
    }

    /**
     * 扫描目录下的所有文件（用于复制/剪切后，使新文件对其他应用可见）
     */
    private void scanDirToMediaStore(File dir) {
        if (dir == null || !dir.isDirectory()) return;
        File[] files = dir.listFiles();
        if (files == null || files.length == 0) return;
        String[] paths = new String[files.length];
        for (int i = 0; i < files.length; i++) {
            paths[i] = files[i].getAbsolutePath();
        }
        try {
            android.media.MediaScannerConnection.scanFile(context, paths, null, null);
        } catch (Exception e) {
            android.util.Log.e("FileRequestProcesser", "通知媒体扫描失败: " + dir.getAbsolutePath(), e);
        }
    }
}
