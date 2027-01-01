package com.sanhe.sv.net;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Tiny HttpURLConnection helper (no third-party deps). */
public final class Http {
    public static final class Resp {
        public final int code;
        public final String body;
        public final byte[] bytes;
        public final Map<String, String> headers;
        Resp(int code, String body, byte[] bytes, Map<String, String> headers) { this.code = code; this.body = body; this.bytes = bytes; this.headers = headers; }
        public String cookie(String name) {
            String all = headers.get("set-cookie");
            if (all == null) return null;
            for (String line : all.split("\n")) {
                String first = line.split(";", 2)[0].trim();
                if (first.startsWith(name + "=")) return first.substring(name.length() + 1);
            }
            return null;
        }
    }

    public static Resp get(String url, Map<String, String> headers) throws Exception {
        return req("GET", url, headers, null, true);
    }

    /** v3.5: GET without following redirects, so the caller can read the hop's Location / Set-Cookie. */
    public static Resp getNoRedirect(String url, Map<String, String> headers) throws Exception {
        return req("GET", url, headers, null, false);
    }

    public static Resp post(String url, Map<String, String> headers, String body) throws Exception {
        return req("POST", url, headers, body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8), true);
    }

    public static Resp postBytes(String url, Map<String, String> headers, byte[] body) throws Exception {
        return req("POST", url, headers, body, true);
    }

    private static Resp req(String method, String url, Map<String, String> headers, byte[] body, boolean follow) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        // v5.0: on mobile data a stalled socket must not hold a request for 10-15 s; fail fast and let the caller retry
        boolean mob = NetState.mobile();
        c.setConnectTimeout(mob ? 6000 : 10000);
        c.setReadTimeout(mob ? 10000 : 15000);
        c.setInstanceFollowRedirects(follow);
        c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
        if (headers != null) for (Map.Entry<String, String> e : headers.entrySet()) c.setRequestProperty(e.getKey(), e.getValue());
        if (body != null) {
            c.setDoOutput(true);
            if (headers == null || !headers.containsKey("Content-Type")) c.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            OutputStream os = c.getOutputStream();
            os.write(body);
            os.close();
        }
        int code = c.getResponseCode();
        InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        if (is != null) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
            is.close();
        }
        Map<String, String> hs = new HashMap<>();
        for (Map.Entry<String, List<String>> e : c.getHeaderFields().entrySet()) {
            if (e.getKey() == null) continue;
            StringBuilder sb = new StringBuilder();
            for (String v : e.getValue()) { if (sb.length() > 0) sb.append('\n'); sb.append(v); }
            hs.put(e.getKey().toLowerCase(), sb.toString());
        }
        // v4.7: do NOT call disconnect() here — it closes the underlying keep-alive connection, so every
        // request had to do a fresh TCP + TLS handshake (2-3 round trips before the server even saw the
        // request). The body has been read to EOF, so the connection goes back to the pool and the next
        // call (e.g. the feed right after the guest token, or the next page) reuses it.
        byte[] raw = bo.toByteArray();
        return new Resp(code, new String(raw, StandardCharsets.UTF_8), raw, hs);
    }

    public static Map<String, String> map(String... kv) {
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }
}
