package com.android.tvremoteime.server;


import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;

import fi.iki.elonen.NanoHTTPD;

/**
 * Created by kingt on 2018/1/7.
 */

public class RawRequestProcesser implements RequestProcesser {
    private Context context;
    private String fileName;
    private int resourceId;
    private String mimeType;

    public RawRequestProcesser(Context context, String fileName, int resourceId, String mimeType){
        this.context = context;
        this.fileName = fileName;
        this.resourceId = resourceId;
        this.mimeType = mimeType;
    }

    @Override
    public boolean isRequest(NanoHTTPD.IHTTPSession session, String fileName) {
        return session.getMethod() == NanoHTTPD.Method.GET && this.fileName.equalsIgnoreCase(fileName);
    }

    @Override
    public NanoHTTPD.Response doResponse(NanoHTTPD.IHTTPSession session, String fileName, Map<String, String> params, Map<String, String> files) {
        // 注意：不能用 inputStream.available() 作为 Content-Length——它只是"当前可不阻塞读取的字节数"，
        // 对大文件（如 1MB 的 element-plus js、365KB 的 css）可能返回 0 或小于实际大小，导致响应被截断/白屏。
        // 这里读满全部字节后再按实际长度返回，并附带 Cache-Control 让浏览器缓存静态资源。
        InputStream inputStream = null;
        try {
            inputStream = context.getResources().openRawResource(this.resourceId);
            java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int n;
            while ((n = inputStream.read(chunk)) != -1) {
                buffer.write(chunk, 0, n);
            }
            byte[] data = buffer.toByteArray();
            NanoHTTPD.Response resp = RemoteServer.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, mimeType + "; charset=utf-8", new java.io.ByteArrayInputStream(data), (long)data.length);
            resp.addHeader("Cache-Control", "max-age=3600");
            return resp;
        }catch (IOException ioex){
            return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.INTERNAL_ERROR, "SERVER INTERNAL ERROR: IOException: " + ioex.getMessage());
        }finally {
            if (inputStream != null) {
                try { inputStream.close(); } catch (IOException ignored) { }
            }
        }
    }
}
