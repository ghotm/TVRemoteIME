package com.android.tvremoteime.server;

import android.os.Environment;
import android.util.Log;

import java.io.File;
import java.io.IOException;

/**
 * Simple security manager for TVRemoteIME HTTP server.
 * Provides path traversal protection for local network use.
 */
public class SecurityManager {
    private static final String TAG = "SecurityManager";

    private static SecurityManager instance;

    public static synchronized SecurityManager getInstance() {
        if (instance == null) {
            instance = new SecurityManager();
        }
        return instance;
    }

    private SecurityManager() {
    }

    /**
     * Validate and sanitize file path to prevent path traversal attacks
     * @param requestedPath The path requested by the client
     * @return Sanitized path or null if invalid
     */
    public String sanitizePath(String requestedPath) {
        if (requestedPath == null) {
            return null;
        }

        // Decode URL encoding（NanoHTTPD 已对路径解码一次；文件名本身含 % 时二次 decode 会抛异常或误解码，
        // 仅当解码成功时才采用解码结果，失败则保留原串继续走后续安全检查）
        try {
            requestedPath = java.net.URLDecoder.decode(requestedPath, "UTF-8");
        } catch (Exception e) {
            // 保留原串：非法百分号序列按字面文件名处理
        }

        // Remove null bytes
        if (requestedPath.contains("\0")) {
            return null;
        }

        // Normalize path separators
        requestedPath = requestedPath.replace('\\', '/');

        // Check for path traversal patterns
        if (requestedPath.contains("../") ||
            requestedPath.contains("..\\") ||
            requestedPath.contains("/..") ||
            requestedPath.contains("\\..") ||
            requestedPath.equals("..")) {
            Log.w(TAG, "Path traversal attempt detected: " + requestedPath);
            return null;
        }

        // Remove leading slashes for relative path
        while (requestedPath.startsWith("/")) {
            requestedPath = requestedPath.substring(1);
        }

        return requestedPath;
    }

    /**
     * Validate that the resolved file is within the allowed base directory
     */
    public boolean isPathWithinBase(File file, File baseDir) {
        try {
            String canonicalFile = file.getCanonicalPath();
            String canonicalBase = baseDir.getCanonicalPath();
            // 精确等于基目录，或位于基目录子路径下；防止 "/base-evil" 误匹配 "/base"
            return canonicalFile.equals(canonicalBase)
                    || canonicalFile.startsWith(canonicalBase + File.separator);
        } catch (IOException e) {
            Log.e(TAG, "Failed to validate path", e);
            return false;
        }
    }

    /**
     * Get safe file within external storage
     */
    public File getSafeFile(String requestedPath) {
        String sanitized = sanitizePath(requestedPath);
        if (sanitized == null) {
            return null;
        }

        File baseDir = Environment.getExternalStorageDirectory();
        File requestedFile = new File(baseDir, sanitized);

        if (!isPathWithinBase(requestedFile, baseDir)) {
            Log.w(TAG, "Path escape attempt: " + requestedPath);
            return null;
        }

        return requestedFile;
    }
}
