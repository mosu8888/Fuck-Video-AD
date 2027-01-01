package com.sanhe.sv.net;

import com.sanhe.sv.diag.Diag;
import com.sanhe.sv.model.Item;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 星光4K（xkykmovie.com 苹果 CMS JSON 接口，免签名、无需 Cookie）。
 * - 列表：GET /api/maccms?ac=list&pg=N（可加 &t=分类ID、&wd=关键词）。不要带 ac=detail&pg=（会被服务端挂起）。
 * - 服务端偶发截断分块响应：请求必须带 Connection: close + Accept-Encoding: identity，并校验 JSON 完整、失败重试。
 * - vod_play_url 里混有大量 push:// 网盘链接，只保留 http(s) 的 m3u8 直链；备选线路放进 it.extra（每行一个）。
 * - 播放前用 resolvePlayable() 做深度验流（外层 m3u8 -> 内层 variant -> 首段视频分片真实拉取字节，优先非加密流），
 *   全程只带 User-Agent、不带 Referer（部分 CDN 遇到 xkykmovie 的 Referer 会拒连）。
 */
public final class XgApi {
    public static final String PLATFORM = "xg4k";
    public static final String API = "https://xkykmovie.com/api/maccms";
    public static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

    /** 拉一页可展示条目（只含 m3u8 直链条目，封面/标题可直接上屏，不在此阶段做慢速验流）。 */
    public List<Item> browse(int pg, int typeId, String keyword) {
        StringBuilder sb = new StringBuilder(API).append("?ac=list&pg=").append(Math.max(1, pg));
        if (typeId > 0) sb.append("&t=").append(typeId);
        if (keyword != null && !keyword.trim().isEmpty()) {
            try { sb.append("&wd=").append(URLEncoder.encode(keyword.trim(), "UTF-8").replace("+", "%20")); }
            catch (Throwable ignored) {}
        }
        String body = fetchListJson(sb.toString());
        List<Item> out = new ArrayList<Item>();
        if (body == null) return out;
        try {
            JSONArray arr = new JSONObject(body).optJSONArray("list");
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String id = o.optString("vod_id", "").trim();
                if (id.isEmpty()) id = o.optString("id", "").trim();
                String name = o.optString("vod_name", "").trim();
                List<String> urls = extractM3u8(o.optString("vod_play_url", ""));
                if (id.isEmpty() || name.isEmpty() || urls.isEmpty()) continue;

                String tname = o.optString("type_name", "").trim();
                String remarks = o.optString("vod_remarks", "").trim();
                String sub = tname + (remarks.isEmpty() ? "" : (tname.isEmpty() ? "" : " · ") + remarks);

                Item it = new Item();
                it.platform = PLATFORM;
                it.id = id;
                it.title = name;
                it.badge = sub;
                it.author = "星光4K";
                it.authorId = "";
                it.coverUrl = coverOf(o.optString("vod_pic", ""));
                it.playUrl = urls.get(0);
                StringBuilder ex = new StringBuilder();
                for (int k = 0; k < urls.size() && k < 4; k++) {
                    if (k > 0) ex.append('\n');
                    ex.append(urls.get(k));
                }
                it.extra = ex.toString();
                it.previewSec = 0;
                out.add(it);
            }
        } catch (Throwable t) {
            try { Diag.dlog(PLATFORM, "feed", "browse parse err " + t.getMessage()); } catch (Throwable ignored) {}
        }
        return out;
    }

    /** 点开某部片时调用（后台线程）：返回验证过能拉到视频分片的播放地址，全部不通返回 null。 */
    public static String resolvePlayable(Item it) {
        if (it == null) return null;
        Set<String> set = new LinkedHashSet<String>();
        if (it.playUrl != null && it.playUrl.startsWith("http")) set.add(it.playUrl.trim());
        if (it.extra != null) for (String line : it.extra.split("\n")) {
            String u = line.trim();
            if (u.startsWith("http")) set.add(u);
        }
        List<String> urls = new ArrayList<String>(set);
        if (urls.isEmpty()) return null;
        long deadline = System.currentTimeMillis() + 20000L;
        String ok = resolveInList(urls, false, deadline);   // 先找非加密流（兼容性最好）
        if (ok == null && System.currentTimeMillis() < deadline) ok = resolveInList(urls, true, deadline);   // 再试 AES-128 流
        try { Diag.dlog(PLATFORM, "play", "resolvePlayable key=" + it.key() + " ok=" + (ok != null) + " cands=" + urls.size()); } catch (Throwable ignored) {}
        return ok;
    }

    private static String resolveInList(List<String> urls, boolean allowAes, long deadline) {
        int tries = 0;
        for (String u : urls) {
            if (System.currentTimeMillis() > deadline || tries++ >= 4) break;
            try {
                if (deepCheckM3u8(u, allowAes, deadline)) return u;
            } catch (Throwable ignored) {}
        }
        return null;
    }

    /** 深度验流：master -> 第一个 variant -> 第一个视频分片（真实拉到字节才算数）；优先排除 AES-128。 */
    private static boolean deepCheckM3u8(String masterUrl, boolean allowAes, long deadline) {
        String[] master = httpGetText(masterUrl, 3500, 4500);
        if (master == null || !(master[1].contains("#EXTM3U"))) return false;
        String playUrl = masterUrl;
        String playText = master[1];

        if (playText.contains("#EXT-X-STREAM-INF")) {
            String variantRel = firstMediaLine(playText);
            if (variantRel == null) return false;
            String variantUrl = resolveUrl(playUrl, variantRel);
            String[] variant = httpGetText(variantUrl, 3500, 4500);
            if (variant == null || !variant[1].contains("#EXTM3U")) return false;
            playUrl = variantUrl;
            playText = variant[1];
        }

        boolean aes = false;
        String keyUri = null;
        for (String line : playText.split("\n")) {
            String l = line.trim();
            if (l.startsWith("#EXT-X-KEY")) {
                if (l.contains("METHOD=") && !l.contains("METHOD=NONE")) {
                    aes = true;
                    int p = l.indexOf("URI=\"");
                    if (p >= 0) {
                        int e = l.indexOf('"', p + 5);
                        if (e > p) keyUri = l.substring(p + 5, e);
                    }
                }
            }
        }
        if (aes && !allowAes) return false;

        String segRel = firstMediaLine(playText);
        if (segRel == null) return false;
        if (System.currentTimeMillis() > deadline) return false;

        if (aes && keyUri != null) {
            String kurl = resolveUrl(playUrl, keyUri);
            byte[] kb = httpGetBytes(kurl, 3000, 3500, false, 64);
            if (kb == null || kb.length < 16) return false;
        }

        String segUrl = resolveUrl(playUrl, segRel);
        // 只拉前几百字节确认能出流，读到即断 socket（不下载整段）
        byte[] sb = httpGetBytes(segUrl, 3200, 4000, true, 2048);
        if (sb == null || sb.length < 16) return false;
        if (sb[0] == '<') return false;   // 防盗链返回 HTML 错误页
        return true;
    }

    private static String firstMediaLine(String playlist) {
        for (String line : playlist.split("\n")) {
            String s = line.trim();
            if (s.isEmpty() || s.startsWith("#")) continue;
            return s;
        }
        return null;
    }

    private static String resolveUrl(String base, String rel) {
        try { return new URI(base).resolve(rel).toString(); }
        catch (Throwable t) {
            if (rel.startsWith("http://") || rel.startsWith("https://")) return rel;
            int q = base.indexOf('/', base.indexOf("://") + 3);
            String origin = q > 0 ? base.substring(0, q) : base;
            if (rel.startsWith("/")) return origin + rel;
            String dir = q > 0 ? base.substring(0, base.lastIndexOf('/') + 1) : base + "/";
            return dir + rel;
        }
    }

    private static String[] httpGetText(String url, int connMs, int readMs) {
        HttpURLConnection c = null;
        InputStream is = null;
        try {
            c = open(url, connMs, readMs, false);
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) return null;
            is = c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while (bo.size() < 512 * 1024 && (n = is.read(buf)) != -1) bo.write(buf, 0, n);
            return new String[]{String.valueOf(code), new String(bo.toByteArray(), StandardCharsets.UTF_8)};
        } catch (Throwable t) {
            return null;
        } finally {
            if (c != null) try { c.disconnect(); } catch (Throwable ignored) {}
        }
    }

    /** 拉小量字节立即 disconnect（不先 close 输入流，避免 HttpURLConnection 把剩余大分片排空导致卡顿）。 */
    private static byte[] httpGetBytes(String url, int connMs, int readMs, boolean range, int maxBytes) {
        HttpURLConnection c = null;
        try {
            c = open(url, connMs, readMs, range);
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) return null;
            InputStream is = c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[2048];
            int n;
            while (bo.size() < maxBytes && (n = is.read(buf, 0, Math.min(buf.length, maxBytes - bo.size()))) != -1) {
                bo.write(buf, 0, n);
                if (bo.size() >= 512) break;   // 拿到前 512 字节就够确认是流数据，立即断开
            }
            c.disconnect();
            return bo.toByteArray();
        } catch (Throwable t) {
            return null;
        } finally {
            if (c != null) try { c.disconnect(); } catch (Throwable ignored) {}
        }
    }

    private static HttpURLConnection open(String url, int connMs, int readMs, boolean range) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("GET");
        boolean mob = NetState.mobile();
        c.setConnectTimeout(mob ? Math.min(connMs, 4500) : connMs);
        c.setReadTimeout(mob ? Math.min(readMs, 5000) : readMs);
        c.setUseCaches(false);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", UA);   // 不带 Referer！部分 CDN 对 xkykmovie Referer 拒连
        c.setRequestProperty("Connection", "close");
        c.setRequestProperty("Accept-Encoding", "identity");
        if (range) c.setRequestProperty("Range", "bytes=0-1023");
        return c;
    }

    /** 列表请求（带 Connection: close + JSON 完整性校验 + 重试，最多 3 次/总预算 12s）。 */
    private static String fetchListJson(String url) {
        boolean mob = NetState.mobile();
        long t0 = System.currentTimeMillis();
        for (int attempt = 0; attempt < 3; attempt++) {
            if (attempt > 0 && System.currentTimeMillis() - t0 > 12000) return null;
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(url).openConnection();
                c.setRequestMethod("GET");
                c.setConnectTimeout(mob ? 5000 : 7000);
                c.setReadTimeout(mob ? 9000 : 11000);
                c.setUseCaches(false);
                c.setRequestProperty("User-Agent", UA);
                c.setRequestProperty("Connection", "close");
                c.setRequestProperty("Accept", "application/json");
                c.setRequestProperty("Accept-Encoding", "identity");
                int code = c.getResponseCode();
                if (code == 200) {
                    InputStream is = c.getInputStream();
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = is.read(buf)) != -1) bo.write(buf, 0, n);
                    is.close();
                    String text = new String(bo.toByteArray(), StandardCharsets.UTF_8).trim();
                    if (text.startsWith("{")) {
                        JSONObject j = new JSONObject(text);
                        if (j.optJSONArray("list") != null) return text;
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (c != null) try { c.disconnect(); } catch (Throwable ignored) {}
            }
            try { Thread.sleep(350L * (attempt + 1)); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return null; }
        }
        return null;
    }

    private static List<String> extractM3u8(String pu) {
        List<String> out = new ArrayList<String>();
        if (pu == null || pu.isEmpty()) return out;
        for (String group : pu.split("\\$\\$\\$")) {
            int dollar = group.indexOf('$');
            String rest = dollar >= 0 ? group.substring(dollar + 1) : group;
            for (String piece : rest.split("#")) {
                String s = piece.trim();
                if (s.startsWith("http://") || s.startsWith("https://")) {
                    if (s.toLowerCase().contains("m3u8") && !out.contains(s)) out.add(s);
                }
            }
        }
        return out;
    }

    private static String coverOf(String pic) {
        if (pic == null) return "";
        pic = pic.trim();
        int q = pic.indexOf("?url=");
        if (q > 0 && pic.contains("wsrv")) {
            String raw = pic.substring(q + 5);
            int amp = raw.indexOf('&');
            if (amp > 0) raw = raw.substring(0, amp);
            try { return URLDecoder.decode(raw, "UTF-8"); } catch (Throwable ignored) {}
        }
        return pic.startsWith("http") ? pic : "";
    }
}
