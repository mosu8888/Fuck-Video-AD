package com.sanhe.sv.net;

import com.sanhe.sv.diag.Diag;
import com.sanhe.sv.model.Item;

import java.io.BufferedInputStream;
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
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPInputStream;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 多源苹果 CMS / 星光4K 片库接口（免签名、无需 Cookie）。
 * - 星光4K（nativeList=true）：ac=list 自带 vod_play_url，体积小、响应快，自带 class 分类。
 * - 标准采集源（nativeList=false）：ac=list 不带 vod_play_url，必须用 ac=detail 才返回播放地址（约 70~120KB，偶发截断，需多次重试）。
 * - vod_play_url 混有 push:// 网盘、.html 页面、/share/ 分享页：只取各线路第 1 集/正片里的 .m3u8 直链（/play/xxx 附补 /index.m3u8 候选）。
 * - 点卡片播放前用 resolvePlayable() 深度验流（外层 m3u8 -> 内层 variant -> 首段视频分片真实字节，优先非加密流），全程只带 UA 不带 Referer。
 */
public final class XgApi {
    public static final String PLATFORM = "xg4k";
    public static final String API = "https://xkykmovie.com/api/maccms";
    public static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

    public static final class Source {
        public final String name;
        public final String api;
        public final boolean nativeList;
        public Source(String name, String api, boolean nativeList) {
            this.name = name;
            this.api = api;
            this.nativeList = nativeList;
        }
    }

    /** 点底栏星光图标弹出的片库接口列表（全部为实测 ac=detail 可达、有直链 m3u8 的接口；百度因详情超时未放入）。 */
    public static final Source[] SOURCES = {
            new Source("星光4K", "https://xkykmovie.com/api/maccms", true),
            new Source("巨量", "https://api.juliang.live/api/provide/vod/", false),
            new Source("暴风", "https://apibfzy.com/api.php/provide/vod/", false),
            new Source("量子", "https://lzzyapi.com/api.php/provide/vod/", false),
            new Source("非凡", "https://ffzy.tv/api.php/provide/vod/", false),
            new Source("无尽", "https://api.wujinapi.com/api.php/provide/vod/", false),
            new Source("红牛", "https://www.hongniuzy2.com/api.php/provide/vod/", false),
            new Source("光速", "https://api.guangsuapi.com/api.php/provide/vod/", false),
            new Source("360", "https://360zy.com/api.php/provide/vod/", false),
            new Source("天涯", "https://tyyszy.com/api.php/provide/vod", false),
            new Source("电影天堂", "https://api.dyttcj.com/api.php/provide/vod", false)
    };

    private static final Map<String, String> ITEM_API = new ConcurrentHashMap<String, String>();
    private static final Map<String, String> ITEM_VODID = new ConcurrentHashMap<String, String>();
    private static final Map<String, List<Episode>> ITEM_EPS = new ConcurrentHashMap<String, List<Episode>>();
    private static final Map<String, Integer> ITEM_EP_IDX = new ConcurrentHashMap<String, Integer>();

    public static final class Episode {
        public final String label;
        public final List<String> urls;
        public Episode(String label, List<String> urls) { this.label = label; this.urls = urls; }
    }

    public static int episodeCount(String key) { List<Episode> e = ITEM_EPS.get(key); return e == null ? 0 : e.size(); }
    public static List<Episode> getEpisodes(String key) { return ITEM_EPS.get(key); }
    public static int getCurrentEpIndex(String key) { Integer i = ITEM_EP_IDX.get(key); return i == null ? 0 : i; }
    public static void setCurrentEpIndex(String key, int idx) { ITEM_EP_IDX.put(key, idx); }

    /** 默认星光4K列表（兼容调用）。 */
    public List<Item> browse(int pg, int typeId, String keyword) {
        return browse(SOURCES[0], pg, typeId, keyword);
    }

    /**
     * 拉一页列表。
     * 返回值约定：网络/解析全部失败返回 null；服务端返回合法 list JSON（即使 0 条）返回非 null 的 List。
     */
    public List<Item> browse(Source src, int pg, int typeId, String keyword) {
        if (src == null) src = SOURCES[0];
        StringBuilder sb = new StringBuilder(withSep(src.api));
        sb.append(src.nativeList ? "ac=list&pg=" : "ac=detail&pg=").append(Math.max(1, pg));
        if (typeId > 0) sb.append("&t=").append(typeId);
        if (keyword != null && !keyword.trim().isEmpty()) {
            try { sb.append("&wd=").append(URLEncoder.encode(keyword.trim(), "UTF-8").replace("+", "%20")); }
            catch (Throwable ignored) {}
        }
        String body = fetchListJson(sb.toString(), src.nativeList ? 3 : 5, src.nativeList ? 12000L : 26000L);
        if (body == null) return null;
        List<Item> out = new ArrayList<Item>();
        try {
            JSONArray arr = new JSONObject(body).optJSONArray("list");
            if (arr == null) return out;
            String prefix = src.nativeList ? "s0_" : (Integer.toHexString(src.api.hashCode()) + "_");
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String vid = o.optString("vod_id", "").trim();
                if (vid.isEmpty()) vid = o.optString("id", "").trim();
                String name = o.optString("vod_name", "").trim();
                String puText = o.optString("vod_play_url", "");
                List<Episode> eps = parseEpisodes(puText);
                if (vid.isEmpty() || name.isEmpty() || eps.isEmpty()) continue;
                List<String> urls = eps.get(0).urls;

                String tname = o.optString("type_name", "").trim();
                String remarks = o.optString("vod_remarks", "").trim();
                String sub = tname + (remarks.isEmpty() ? "" : (tname.isEmpty() ? "" : " · ") + remarks);

                Item it = new Item();
                it.platform = PLATFORM;   // 统一走 xg4k 片库播放规则（无 Referer、不预取、失败退回片库等）
                it.id = prefix + vid;
                it.title = name;
                it.badge = sub;
                it.author = "片库 " + src.name;
                it.authorId = "";
                it.coverUrl = coverOf(o.optString("vod_pic", ""), src.api);
                it.playUrl = urls.get(0);
                StringBuilder ex = new StringBuilder();
                for (int k = 0; k < urls.size() && k < 5; k++) {
                    if (k > 0) ex.append('\n');
                    ex.append(urls.get(k));
                }
                it.extra = ex.toString();
                it.previewSec = 0;

                if (ITEM_API.size() > 6000) ITEM_API.clear();
                if (ITEM_VODID.size() > 6000) ITEM_VODID.clear();
                ITEM_API.put(it.key(), src.api);
                ITEM_VODID.put(it.key(), vid);
                ITEM_EPS.put(it.key(), eps);
                ITEM_EP_IDX.put(it.key(), 0);
                out.add(it);
            }
        } catch (Throwable t) {
            try { Diag.dlog(PLATFORM, "feed", "browse parse err src=" + src.name + " " + t.getMessage()); } catch (Throwable ignored) {}
        }
        return out;
    }

    /** 点开某部片时调用（后台线程）：返回验证过能拉到视频分片的播放地址，全部不通返回 null。 */
    public static String resolvePlayable(Item it) {
        if (it == null) return null;
        Set<String> set = new LinkedHashSet<String>();
        if (it.playUrl != null && it.playUrl.startsWith("http") && it.playUrl.toLowerCase().contains(".m3u8")) set.add(it.playUrl.trim());
        if (it.extra != null) for (String line : it.extra.split("\n")) {
            String u = line.trim();
            if (u.startsWith("http") && u.toLowerCase().contains(".m3u8")) set.add(u);
        }
        List<String> urls = new ArrayList<String>(set);
        long deadline = System.currentTimeMillis() + 20000L;
        String ok = urls.isEmpty() ? null : resolveInList(urls, false, deadline);
        if (ok == null && System.currentTimeMillis() < deadline) ok = resolveInList(urls, true, deadline);

        // 缓存的候选都不通时，按 vod_id 重新拉一次详情换最新线路再试
        if (ok == null) {
            String api = ITEM_API.get(it.key());
            String vid = ITEM_VODID.get(it.key());
            if (api != null && vid != null) {
                try {
                    String u = withSep(api) + "ac=detail&ids=" + URLEncoder.encode(vid, "UTF-8");
                    String body = fetchListJson(u, 2, 10000L);
                    if (body != null) {
                        JSONArray arr = new JSONObject(body).optJSONArray("list");
                        if (arr != null && arr.length() > 0) {
                            JSONObject o = arr.optJSONObject(0);
                            if (o != null) {
                                List<String> fresh = extractFirstEpM3u8(o.optString("vod_play_url", ""));
                                List<String> fUrls = new ArrayList<String>(urls);
                                for (String fu : fresh) if (!fUrls.contains(fu)) fUrls.add(fu);
                                if (!fUrls.isEmpty()) {
                                    StringBuilder ex = new StringBuilder();
                                    for (int i = 0; i < fUrls.size() && i < 5; i++) { if (i > 0) ex.append('\n'); ex.append(fUrls.get(i)); }
                                    it.playUrl = fUrls.get(0);
                                    it.extra = ex.toString();
                                    long dl2 = System.currentTimeMillis() + 15000L;
                                    ok = resolveInList(fUrls, false, dl2);
                                    if (ok == null && System.currentTimeMillis() < dl2) ok = resolveInList(fUrls, true, dl2);
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {}
            }
        }

        try { Diag.dlog(PLATFORM, "play", "resolvePlayable key=" + it.key() + " ok=" + (ok != null)); } catch (Throwable ignored) {}
        return ok;
    }

    private static String resolveInList(List<String> urls, boolean allowAes, long deadline) {
        int tries = 0;
        for (String u : urls) {
            if (System.currentTimeMillis() > deadline || tries++ >= 5) break;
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
        byte[] sb = httpGetBytes(segUrl, 3200, 4000, true, 2048);
        if (sb == null || sb.length < 16) return false;
        if (sb[0] == '<') return false;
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
        try {
            c = open(url, connMs, readMs, false);
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) return null;
            InputStream is = c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while (bo.size() < 512 * 1024 && (n = is.read(buf)) != -1) bo.write(buf, 0, n);
            c.disconnect();
            return new String[]{String.valueOf(code), new String(bo.toByteArray(), StandardCharsets.UTF_8)};
        } catch (Throwable t) {
            return null;
        } finally {
            if (c != null) try { c.disconnect(); } catch (Throwable ignored) {}
        }
    }

    /** 拉小量字节立即 disconnect（不先 close 输入流，避免把剩余大分片排空）。 */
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
                if (bo.size() >= 512) break;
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
        c.setRequestProperty("User-Agent", UA);   // 不带 Referer
        c.setRequestProperty("Connection", "close");
        c.setRequestProperty("Accept-Encoding", "identity");
        if (range) c.setRequestProperty("Range", "bytes=0-1023");
        return c;
    }

    /** 列表/详情请求：Connection: close、Content-Length 截断检测、gzip 兼容、JSON 完整性校验、多次重试。 */
    private static String fetchListJson(String url, int maxTries, long budgetMs) {
        boolean mob = NetState.mobile();
        long t0 = System.currentTimeMillis();
        for (int attempt = 0; attempt < maxTries; attempt++) {
            if (attempt > 0 && System.currentTimeMillis() - t0 > budgetMs) return null;
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(url).openConnection();
                c.setRequestMethod("GET");
                c.setConnectTimeout(mob ? 5000 : 7000);
                c.setReadTimeout(mob ? 11000 : 13000);
                c.setUseCaches(false);
                c.setRequestProperty("User-Agent", UA);
                c.setRequestProperty("Connection", "close");
                c.setRequestProperty("Accept", "application/json");
                c.setRequestProperty("Accept-Encoding", "identity");
                int code = c.getResponseCode();
                if (code == 200) {
                    long len = c.getContentLength();
                    InputStream raw = c.getInputStream();
                    BufferedInputStream bis = new BufferedInputStream(raw);
                    bis.mark(4);
                    int b1 = bis.read(), b2 = bis.read();
                    bis.reset();
                    InputStream is = (b1 == 0x1f && b2 == 0x8b) ? new GZIPInputStream(bis) : bis;
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = is.read(buf)) != -1) bo.write(buf, 0, n);
                    byte[] data = bo.toByteArray();
                    c.disconnect();
                    if (len > 0 && data.length < len) continue;   // Content-Length 不够 = 截断，直接重试
                    String text = new String(data, StandardCharsets.UTF_8).trim();
                    if (text.startsWith("{")) {
                        JSONObject j = new JSONObject(text);
                        if (j.optJSONArray("list") != null) return text;
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (c != null) try { c.disconnect(); } catch (Throwable ignored) {}
            }
            try { Thread.sleep(400L * (attempt + 1)); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return null; }
        }
        return null;
    }

    private static String withSep(String api) {
        return api.contains("?") ? (api.endsWith("?") || api.endsWith("&") ? api : api + "&") : api + "?";
    }

    /** 从 vod_play_url 各线路的第 1 集里提取 m3u8 候选（避免拿第 N 集当正片播）。 */
    /** 解析 vod_play_url 全部剧集：取集数最多的线路为主序列，合并其它线路同集号的 m3u8 作为兜底。 */
    private static List<Episode> parseEpisodes(String pu) {
        List<List<Episode>> lines = new ArrayList<List<Episode>>();
        if (pu != null && !pu.isEmpty()) {
            for (String group : pu.split("\\$\\$\\$")) {
                int dollar = group.indexOf('$');
                String rest = dollar >= 0 ? group.substring(dollar + 1) : group;
                String[] raw = rest.split("#");
                List<Episode> lineEps = new ArrayList<Episode>();
                for (int i = 0; i < raw.length; i++) {
                    String seg = raw[i].trim();
                    if (seg.isEmpty()) continue;
                    int d = seg.indexOf('$');
                    String lbl = d > 0 ? seg.substring(0, d).trim() : "";
                    String uPart = d >= 0 ? seg.substring(d + 1) : seg;
                    List<String> u = extractSegM3u8(uPart);
                    if (u.isEmpty()) continue;
                    if (lbl.isEmpty()) lbl = "第" + (i + 1) + "集";
                    lineEps.add(new Episode(lbl, new ArrayList<String>(u)));
                }
                if (!lineEps.isEmpty()) lines.add(lineEps);
            }
        }
        if (lines.isEmpty()) return new ArrayList<Episode>();
        List<Episode> best = lines.get(0);
        for (List<Episode> l : lines) if (l.size() > best.size()) best = l;
        List<Episode> out = new ArrayList<Episode>();
        for (int i = 0; i < best.size(); i++) {
            Episode base = best.get(i);
            Set<String> all = new LinkedHashSet<String>(base.urls);
            for (List<Episode> l : lines) {
                if (l == best || i >= l.size()) continue;
                for (String u : l.get(i).urls) all.add(u);
            }
            String lbl = base.label;
            if (out.size() != i || lbl.length() > 12) lbl = "第" + (i + 1) + "集";
            out.add(new Episode(lbl, new ArrayList<String>(all)));
        }
        return out;
    }

    private static List<String> extractSegM3u8(String part) {
        List<String> direct = new ArrayList<String>();
        List<String> derived = new ArrayList<String>();
        for (String u : httpTokens(part)) {
            String low = u.toLowerCase();
            if (low.contains(".m3u8")) {
                if (!direct.contains(u)) direct.add(u);
            } else if (low.contains("/play/") && !low.contains(".html")) {
                String clean = u.split("\\?")[0].replaceAll("/+$", "");
                String cand = clean + "/index.m3u8";
                if (!direct.contains(cand) && !derived.contains(cand)) derived.add(cand);
            }
        }
        List<String> out = new ArrayList<String>(direct);
        out.addAll(derived);
        return out;
    }

    /** 切到指定第 idx 集播放（后台线程验流该集候选，通了返回该集 m3u8 地址）。 */
    public static String resolveEpisode(Item it, int idx) {
        if (it == null) return null;
        List<Episode> eps = ITEM_EPS.get(it.key());
        if (eps == null || idx < 0 || idx >= eps.size()) return null;
        List<String> urls = new ArrayList<String>(eps.get(idx).urls);
        long deadline = System.currentTimeMillis() + 18000L;
        String ok = resolveInList(urls, false, deadline);
        if (ok == null && System.currentTimeMillis() < deadline) ok = resolveInList(urls, true, deadline);
        try { Diag.dlog(PLATFORM, "play", "resolveEpisode key=" + it.key() + " ep=" + idx + " ok=" + (ok != null)); } catch (Throwable ignored) {}
        if (ok != null) {
            ITEM_EP_IDX.put(it.key(), idx);
            Episode e = eps.get(idx);
            StringBuilder ex = new StringBuilder();
            for (int i = 0; i < e.urls.size() && i < 5; i++) { if (i > 0) ex.append('\n'); ex.append(e.urls.get(i)); }
            it.playUrl = ok;
            it.extra = ex.toString();
        }
        return ok;
    }

    private static List<String> extractFirstEpM3u8(String pu) {
        List<String> direct = new ArrayList<String>();
        List<String> derived = new ArrayList<String>();
        if (pu == null || pu.isEmpty()) return direct;
        for (String group : pu.split("\\$\\$\\$")) {
            int dollar = group.indexOf('$');
            String rest = dollar >= 0 ? group.substring(dollar + 1) : group;
            String firstEp = rest.split("#")[0].trim();
            for (String u : httpTokens(firstEp)) {
                String low = u.toLowerCase();
                if (low.contains(".m3u8")) {
                    if (!direct.contains(u)) direct.add(u);
                } else if (low.contains("/play/") && !low.contains(".html")) {
                    String clean = u.split("\\?")[0].replaceAll("/+$", "");
                    String cand = clean + "/index.m3u8";
                    if (!direct.contains(cand) && !derived.contains(cand)) derived.add(cand);
                }
            }
        }
        List<String> out = new ArrayList<String>(direct);
        out.addAll(derived);
        return out;
    }

    private static List<String> httpTokens(String s) {
        List<String> out = new ArrayList<String>();
        if (s == null) return out;
        int i = 0;
        while (i < s.length()) {
            int h1 = s.indexOf("http://", i);
            int h2 = s.indexOf("https://", i);
            int start;
            if (h1 < 0 && h2 < 0) break;
            else if (h1 < 0) start = h2;
            else if (h2 < 0) start = h1;
            else start = Math.min(h1, h2);
            int end = start;
            while (end < s.length()) {
                char ch = s.charAt(end);
                if (ch == ' ' || ch == '"' || ch == '\'' || ch == '<' || ch == '>' || ch == '\t' || ch == '\n') break;
                end++;
            }
            String u = s.substring(start, end).trim();
            if (!u.isEmpty()) out.add(u);
            i = Math.max(end, start + 7);
        }
        return out;
    }

    private static String coverOf(String pic, String api) {
        if (pic == null) return "";
        pic = pic.trim();
        int q = pic.indexOf("?url=");
        if (q > 0 && pic.contains("wsrv")) {
            String raw = pic.substring(q + 5);
            int amp = raw.indexOf('&');
            if (amp > 0) raw = raw.substring(0, amp);
            try { pic = URLDecoder.decode(raw, "UTF-8"); } catch (Throwable ignored) {}
        }
        if (pic.startsWith("http://") || pic.startsWith("https://")) return pic;
        if (pic.startsWith("/")) {
            try {
                java.net.URL u = new java.net.URL(api);
                return u.getProtocol() + "://" + u.getAuthority() + pic;
            } catch (Throwable ignored) {}
        }
        return "";
    }
}
