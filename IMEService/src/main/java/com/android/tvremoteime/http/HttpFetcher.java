package com.android.tvremoteime.http;

import android.text.TextUtils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.IDN;
import java.net.InetAddress;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * 轻量级 HTTP 抓取工具（影视仓 / 直播源用）。
 *
 * 特性：
 * - 支持 http + https（不复用强制 Https 的 HTTPGet）；
 * - 连接/读取双超时；
 * - 手动跟随重定向（含 http→https 跨协议、相对地址解析），每跳重新做 SSRF 校验；
 * - gzip 解压；
 * - 中文 IDN 域名归一化；
 * - 仅允许 http/https，并阻断私网/环回/链路本地/组播/IPv6 ULA（fc00::/7）/
 *   IPv4 映射 IPv6（::ffff:a.b.c.d）/CGNAT（100.64.0.0/10）地址（SSRF 基础防护）；
 * - 不使用全局 trust-all（HTTPSTrustManager），避免扩大 MITM 面。
 */
public class HttpFetcher {

    public static final String DEFAULT_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/120.0.0.0 Safari/537.36";

    private static final int MAX_REDIRECTS = 5;
    private static final int DEFAULT_CONNECT_TIMEOUT_MS = 8000;
    private static final int DEFAULT_READ_TIMEOUT_MS = 8000;
    public static final long MAX_RESPONSE_BYTES = 8L * 1024 * 1024; // 8MB 上限

    public static String fetch(String urlString) throws IOException {
        return fetch(urlString, null, DEFAULT_CONNECT_TIMEOUT_MS, DEFAULT_READ_TIMEOUT_MS);
    }

    public static String fetch(String urlString, Map<String, String> extraHeaders) throws IOException {
        return fetch(urlString, extraHeaders, DEFAULT_CONNECT_TIMEOUT_MS, DEFAULT_READ_TIMEOUT_MS);
    }

    public static String fetch(String urlString, Map<String, String> extraHeaders,
                               int connectTimeoutMs, int readTimeoutMs) throws IOException {
        Fetched result = fetchBytes(urlString, extraHeaders, connectTimeoutMs, readTimeoutMs);
        String cs = result.charset != null ? result.charset : "UTF-8";
        return new String(result.data, Charset.forName(cs));
    }

    /**
     * 抓取并返回原始字节 + 响应声明的字符集（未声明为 null）。
     * 用于调用方需要自行判定编码（如 UTF-8 / GBK）的场景。
     * 返回的字节已做 gzip 解压；每一跳重定向仍会做 SSRF 校验。
     */
    public static Fetched fetchBytes(String urlString, Map<String, String> extraHeaders,
                                     int connectTimeoutMs, int readTimeoutMs) throws IOException {
        return fetchBytes(urlString, extraHeaders, connectTimeoutMs, readTimeoutMs, MAX_RESPONSE_BYTES);
    }

    /** 同 {@link #fetchBytes(String, Map, int, int)}，但可指定响应大小上限 maxBytes。 */
    public static Fetched fetchBytes(String urlString, Map<String, String> extraHeaders,
                                     int connectTimeoutMs, int readTimeoutMs, long maxBytes) throws IOException {
        return fetchBytes(urlString, extraHeaders, connectTimeoutMs, readTimeoutMs, maxBytes, "GET");
    }

    /** 同上，但可指定 HTTP 方法（仅支持 GET / HEAD）。 */
    public static Fetched fetchBytes(String urlString, Map<String, String> extraHeaders,
                                     int connectTimeoutMs, int readTimeoutMs, long maxBytes, String method) throws IOException {
        String current = normalizeIdn(urlString);
        String httpMethod = "HEAD".equalsIgnoreCase(method) ? "HEAD" : "GET";
        // 第一跳 SSRF 校验
        checkPublicUrl(current);
        // 可变请求头副本：跨主机重定向时剥离 Cookie/Authorization，避免凭据泄漏到第三方站
        Map<String, String> headers = new java.util.HashMap<>();
        if (extraHeaders != null) {
            headers.putAll(extraHeaders);
        }
        String lastHost = new URL(current).getHost();

        for (int hop = 0; hop < MAX_REDIRECTS; hop++) {
            URL url = new URL(current);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(false); // 手动控制重定向
            conn.setConnectTimeout(connectTimeoutMs);
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestMethod(httpMethod);
            conn.setRequestProperty("User-Agent", DEFAULT_UA);
            conn.setRequestProperty("Accept", "*/*");
            conn.setRequestProperty("Accept-Encoding", "gzip");
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if (!TextUtils.isEmpty(e.getKey()) && e.getValue() != null) {
                    conn.setRequestProperty(e.getKey(), e.getValue());
                }
            }

            int code = conn.getResponseCode();
            if (code >= 300 && code < 400) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (TextUtils.isEmpty(location)) {
                    throw new IOException("Redirect without Location at " + current);
                }
                // 相对/绝对解析（base.toURI/resolve 会抛受检的 URISyntaxException）
                URL base = new URL(current);
                try {
                    current = normalizeIdn(base.toURI().resolve(location).toString());
                } catch (java.net.URISyntaxException e) {
                    throw new IOException("Invalid redirect location: " + location, e);
                }
                // 每一跳重新做 SSRF 校验，防止 302 跳转到内网/环回地址
                checkPublicUrl(current);
                String nextHost = new URL(current).getHost();
                if (nextHost == null || !nextHost.equalsIgnoreCase(lastHost)) {
                    // 跨主机重定向：剥离敏感头，防止 Cookie/Authorization 泄漏到第三方域
                    java.util.Iterator<String> it = headers.keySet().iterator();
                    while (it.hasNext()) {
                        String k = it.next();
                        if (k != null && (k.equalsIgnoreCase("Cookie")
                                || k.equalsIgnoreCase("Authorization")
                                || k.equalsIgnoreCase("Proxy-Authorization"))) {
                            it.remove();
                        }
                    }
                    lastHost = nextHost;
                }
                continue;
            }

            try {
                InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
                if (is == null) {
                    throw new IOException("HTTP " + code + " (no body) at " + current);
                }
                String contentEncoding = conn.getContentEncoding();
                if (isGzipEncoding(contentEncoding)) {
                    is = new GZIPInputStream(is);
                }
                byte[] bytes = readLimited(is, maxBytes);
                if (bytes == null) {
                    throw new IOException("Response too large (>" + maxBytes + " bytes) at " + current);
                }
                return new Fetched(bytes, parseCharset(conn.getContentType()), code, current);
            } finally {
                conn.disconnect();
            }
        }
        throw new IOException("Too many redirects");
    }

    /**
     * 判断 Content-Encoding 是否声明 gzip。
     * 大小写不敏感，按逗号拆分为多个编码 token，忽略空白、参数（;q=...）及 "x-gzip" 别名，
     * 例如 "GZip"、" gzip "、"gzip; level=9"、"br, gzip" 均识别为 gzip。
     */
    private static boolean isGzipEncoding(String contentEncoding) {
        if (TextUtils.isEmpty(contentEncoding)) {
            return false;
        }
        String[] parts = contentEncoding.split(",");
        for (String part : parts) {
            if (part == null) {
                continue;
            }
            String token = part.trim();
            int semi = token.indexOf(';');
            if (semi >= 0) {
                token = token.substring(0, semi).trim();
            }
            if ("gzip".equalsIgnoreCase(token) || "x-gzip".equalsIgnoreCase(token)) {
                return true;
            }
        }
        return false;
    }

    private static byte[] readLimited(InputStream is, long maxBytes) throws IOException {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            long total = 0;
            int n;
            while ((n = is.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) {
                    return null;
                }
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } finally {
            is.close();
        }
    }

    /** 中文 IDN 域名转 ASCII（如 http://肥猫.net/ → http://xn--.../）。 */
    /** 对外暴露：归一化 URL（IDN 转 ASCII）并做 SSRF 公网校验（供插件跨域请求桥使用）。 */
    public static String normalizeIdnPublic(String urlString) throws IOException {
        String u = normalizeIdn(urlString);
        checkPublicUrl(u);
        return u;
    }

    private static String normalizeIdn(String urlString) throws IOException {
        try {
            URL u = new URL(urlString);
            String host = u.getHost();
            if (host != null && !isAscii(host)) {
                String ascii = IDN.toASCII(host, IDN.ALLOW_UNASSIGNED);
                return urlString.replace(host, ascii);
            }
        } catch (MalformedURLException | IllegalArgumentException e) {
            throw new IOException("Invalid URL: " + urlString, e);
        }
        return urlString;
    }

    private static boolean isAscii(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) > 0x7F) {
                return false;
            }
        }
        return true;
    }

    /**
     * SSRF 基础防护：仅 http/https，解析后阻断私网/环回/链路本地/组播
     * 及 IPv6 ULA（fc00::/7）、IPv4 映射 IPv6（::ffff:a.b.c.d）、CGNAT（100.64.0.0/10）。
     */
    private static void checkPublicUrl(String urlString) throws IOException {
        URL u;
        try {
            u = new URL(urlString);
        } catch (MalformedURLException e) {
            throw new IOException("Invalid URL: " + urlString, e);
        }
        String proto = u.getProtocol();
        if (proto == null || !(proto.equalsIgnoreCase("http") || proto.equalsIgnoreCase("https"))) {
            throw new IOException("Unsupported protocol: " + proto);
        }
        String host = u.getHost();
        if (TextUtils.isEmpty(host)) {
            throw new IOException("Invalid host in: " + urlString);
        }
        try {
            InetAddress[] addrs = InetAddress.getAllByName(host);
            for (InetAddress a : addrs) {
                if (isNonPublicAddress(a)) {
                    throw new IOException("Blocked non-public address: " + host + " -> " + a.getHostAddress());
                }
            }
        } catch (java.net.UnknownHostException e) {
            throw e;
        } catch (IOException e) {
            // 保留 SSRF 阻断消息前缀，便于调用方（LiveRequestProcesser）按 "Blocked non-public address" 分档
            throw e;
        }
    }

    /**
     * 判断地址是否属于不允许访问的非公网范围。
     * 注意：Blocked 异常必须在 try 外抛出（见 checkPublicUrl 调用处），
     * 否则会被 catch(IOException) 包成 "Resolve failed for ..." 导致调用方无法识别前缀。
     */
    private static boolean isNonPublicAddress(InetAddress a) {
        if (a == null) {
            return true;
        }
        // 基础范围：任意本地（0.0.0.0/::）、环回（127/8、::1）、链路本地（169.254/16、fe80::/10）、
        // 站点本地（IPv4 10/8、172.16/12、192.168/16；IPv6 已废弃的 fec0::/10），以及组播（224/4、ff00::/8）
        if (a.isAnyLocalAddress() || a.isLoopbackAddress()
                || a.isLinkLocalAddress() || a.isSiteLocalAddress()
                || a.isMulticastAddress()) {
            return true;
        }
        byte[] b = a.getAddress();
        if (b == null || b.length == 0) {
            return true;
        }
        if (b.length == 4) {
            // CGNAT 100.64.0.0/10：首字节必须为 100，次字节高 2 位为 01（即 100.64..100.127）。
            // 注意不能只按首字节高 2 位匹配（那会误伤 64..127 整段公网 IP）。
            return b[0] == 100 && (b[1] & 0xC0) == 0x40;
        }
        if (b.length == 16) {
            // IPv6 唯一本地地址 ULA fc00::/7：首字节高 7 位为 1111110
            if ((b[0] & 0xFE) == 0xFC) {
                return true;
            }
            // IPv4 映射 IPv6（::ffff:a.b.c.d）及 IPv4 兼容 IPv6（::a.b.c.d）：
            // 其余高字节全 0（映射形式 b[10]=b[11]=0xFF，兼容形式 b[10]=b[11]=0x00）
            boolean prefixIsZero = true;
            for (int i = 0; i < 10; i++) {
                if (b[i] != 0) {
                    prefixIsZero = false;
                    break;
                }
            }
            if (prefixIsZero && ((b[10] == (byte) 0xFF && b[11] == (byte) 0xFF)
                    || (b[10] == 0 && b[11] == 0))) {
                // 提取内嵌 IPv4，递归按 IPv4 规则判断（覆盖 127/8、10/8、169.254/16、100.64/10 等）
                try {
                    byte[] v4 = new byte[] { b[12], b[13], b[14], b[15] };
                    return isNonPublicAddress(InetAddress.getByAddress(v4));
                } catch (java.net.UnknownHostException e) {
                    // 4 字节地址不会抛异常，保守视为非公网
                    return true;
                }
            }
        }
        return false;
    }

    /** 解析响应声明字符集；未声明或非法返回 null。 */
    private static String parseCharset(String contentType) {
        if (!TextUtils.isEmpty(contentType)) {
            String lower = contentType.toLowerCase();
            int idx = lower.indexOf("charset=");
            if (idx >= 0) {
                String cs = contentType.substring(idx + "charset=".length()).trim();
                int semi = cs.indexOf(';');
                if (semi >= 0) {
                    cs = cs.substring(0, semi).trim();
                }
                if (!TextUtils.isEmpty(cs)) {
                    try {
                        Charset.forName(cs);
                        return cs;
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        return null;
    }

    /** 抓取结果：原始字节（已 gzip 解压）+ 响应声明的字符集（未声明为 null）。 */
    public static final class Fetched {
        public final byte[] data;
        public final String charset;
        /** HTTP 响应状态码（2xx/3xx 跟随后的最终响应；3xx 分支不会构造 Fetched）。 */
        public final int status;
        /** 跟随重定向后的最终 URL（仅 fetchBytes 结果有值）。 */
        public final String finalUrl;

        public Fetched(byte[] data, String charset) {
            this(data, charset, 200, null);
        }

        public Fetched(byte[] data, String charset, int status) {
            this(data, charset, status, null);
        }

        public Fetched(byte[] data, String charset, int status, String finalUrl) {
            this.data = data;
            this.charset = charset;
            this.status = status;
            this.finalUrl = finalUrl;
        }
    }
}
