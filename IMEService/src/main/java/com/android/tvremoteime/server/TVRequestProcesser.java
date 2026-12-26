package com.android.tvremoteime.server;

import android.content.Context;
import android.util.Log;

import com.android.tvremoteime.IMEService;
import com.android.tvremoteime.R;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.util.Map;

import fi.iki.elonen.NanoHTTPD;

/**
 * Created by kingt on 2018/3/3.
 */

public class TVRequestProcesser implements RequestProcesser {
    private Context context;
    private File tvFile = new File(RemoteServerFileManager.baseDir, "tv.txt");
    public TVRequestProcesser(Context context){
        this.context = context;
        initTVData();
    }

    private void initTVData(){
        if(!tvFile.exists()){
            try (InputStream ins = context.getResources().openRawResource(R.raw.tv);
                 FileOutputStream out = new FileOutputStream(tvFile)) {
                byte[] b = new byte[1024];
                int n;
                while ((n = ins.read(b)) != -1) {
                    out.write(b, 0, n);
                }
            }catch (Exception e) {
                Log.e(IMEService.TAG, "initTVData 复制内置 tv.txt 失败", e);
            }
        }
    }

    @Override
    public boolean isRequest(NanoHTTPD.IHTTPSession session, String fileName) {
        return "/tv.txt".equalsIgnoreCase(fileName);
    }

    @Override
    public NanoHTTPD.Response doResponse(NanoHTTPD.IHTTPSession session, String fileName, Map<String, String> params, Map<String, String> files) {
        //if(!tvFile.exists()) return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.OK, "");
        if(session.getMethod() == NanoHTTPD.Method.POST){
            // edit：先写同目录临时文件，再 rename 原子覆盖（Android/Linux 同目录 rename 覆盖语义）；
            // 失败时保留旧文件并返回 fail，异常路径不关流的问题由 try-with-resources 解决
            String text = params.get("text");
            synchronized (RemoteServerFileManager.tvFileLock) {
                File tmp = new File(RemoteServerFileManager.baseDir, tvFile.getName() + ".tmp");
                try (OutputStreamWriter out = new OutputStreamWriter(new FileOutputStream(tmp), "utf-8")) {
                    out.write(text == null ? "" : text);
                    out.flush();
                } catch (IOException e) {
                    Log.e(IMEService.TAG, "POST /tv.txt 写临时文件失败", e);
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                    return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.OK, "fail");
                }
                if (!tmp.renameTo(tvFile)) {
                    Log.e(IMEService.TAG, "POST /tv.txt 重命名临时文件失败，保留旧文件");
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                    return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.OK, "fail");
                }
                return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.OK, "ok");
            }
        }else{
            synchronized (RemoteServerFileManager.tvFileLock) {
                try {
                    InputStream inputStream = tvFile.exists() ? new FileInputStream(tvFile) : context.getResources().openRawResource(R.raw.tv);
                    // 用真实字节长度作为 Content-Length（InputStream.available() 对资源流/大文件可能不准导致响应截断）
                    long len = tvFile.exists() ? tvFile.length() : -1;
                    if (len < 0) {
                        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
                        byte[] chunk = new byte[8192];
                        int n;
                        while ((n = inputStream.read(chunk)) != -1) buffer.write(chunk, 0, n);
                        try { inputStream.close(); } catch (IOException ignored) { }
                        byte[] data = buffer.toByteArray();
                        return RemoteServer.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "text/plain; charset=utf-8", new java.io.ByteArrayInputStream(data), (long) data.length);
                    }
                    return RemoteServer.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "text/plain; charset=utf-8", inputStream, len);
                } catch (IOException ioex) {
                    return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.INTERNAL_ERROR, "SERVER INTERNAL ERROR: IOException: " + ioex.getMessage());
                }
            }
        }
    }
}
