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
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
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
            new Source("电影天堂", "https://api.dyttcj.com/api.php/provide/vod", false),
            new Source("尤酷", "https://api.ukuapi88.com/api.php/provide/vod/", false),
            new Source("最大", "https://api.zuidapi.com/api.php/provide/vod/", false),
            new Source("百度", "https://api.apibdzy.com/api.php/provide/vod", false)
    };

    public static volatile int CURRENT_SOURCE_INDEX = 0;

    public static int indexOfSource(Source s) {
        if (s == null) return 0;
        for (int i = 0; i < SOURCES.length; i++) if (SOURCES[i].api.equals(s.api) && SOURCES[i].name.equals(s.name)) return i;
        return 0;
    }

    private static final Map<String, String> ITEM_API = new ConcurrentHashMap<String, String>();
    private static final Map<String, String> ITEM_VODID = new ConcurrentHashMap<String, String>();
    private static final Map<String, List<Episode>> ITEM_EPS = new ConcurrentHashMap<String, List<Episode>>();
    private static final Map<String, Integer> ITEM_EP_IDX = new ConcurrentHashMap<String, Integer>();

    private static final ThreadLocal<String> HTTP_ERR = new ThreadLocal<String>();
    private static final ThreadLocal<String> LIST_ERR = new ThreadLocal<String>();
    private static final ExecutorService VERIFY_POOL = Executors.newFixedThreadPool(8, new ThreadFactory() {
        @Override public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "xg-verify");
            t.setDaemon(true);
            return t;
        }
    });

    private static void libLog(String s) {
        try { Diag.log("Lib", s); } catch (Throwable ignored) {}
    }

    private static String shortU(String u) {
        try { return Diag.urlForLog(u); } catch (Throwable t) { return u == null ? "" : u; }
    }

    private static String cut(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "..";
    }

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
        String reqUrl = sb.toString();
        long bt0 = System.currentTimeMillis();
        int maxTries = src.nativeList ? 3 : 5;
        String body = fetchListJson(reqUrl, maxTries, src.nativeList ? 12000L : 26000L);
        if (body == null) {
            libLog("browse FAIL src=" + src.name + " pg=" + pg + " kw=" + (keyword == null ? "" : keyword)
                    + " tries=" + maxTries + " last=" + LIST_ERR.get() + " took=" + (System.currentTimeMillis() - bt0) + "ms url=" + shortU(reqUrl));
            return null;
        }
        List<Item> out = new ArrayList<Item>();
        int rawN = 0, hasPuN = 0;
        try {
            JSONArray arr = new JSONObject(body).optJSONArray("list");
            if (arr == null) { libLog("browse empty-json-list src=" + src.name + " pg=" + pg); return out; }
            rawN = arr.length();
            String prefix = src.nativeList ? "s0_" : (Integer.toHexString(src.api.hashCode()) + "_");
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String vid = o.optString("vod_id", "").trim();
                if (vid.isEmpty()) vid = o.optString("id", "").trim();
                String name = o.optString("vod_name", "").trim();
                String puText = o.optString("vod_play_url", "");
                if (puText != null && !puText.trim().isEmpty()) hasPuN++;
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
            libLog("browse PARSE-ERR src=" + src.name + " pg=" + pg + " err=" + t.getMessage());
        }
        libLog("browse ok src=" + src.name + " pg=" + pg + " kw=" + (keyword == null ? "" : keyword)
                + " raw=" + rawN + " hasUrl=" + hasPuN + " cards=" + out.size() + " took=" + (System.currentTimeMillis() - bt0) + "ms");
        return out;
    }

    /** 点开某部片时调用（后台线程）：并发验多条候选，谁先通过用谁；返回验证过能拉到视频分片的 m3u8。 */
    public static String resolvePlayable(Item it) {
        if (it == null) return null;
        long t0 = System.currentTimeMillis();
        Set<String> set = new LinkedHashSet<String>();
        if (it.playUrl != null && it.playUrl.startsWith("http") && it.playUrl.toLowerCase().contains(".m3u8")) set.add(it.playUrl.trim());
        if (it.extra != null) for (String line : it.extra.split("\n")) {
            String u = line.trim();
            if (u.startsWith("http") && u.toLowerCase().contains(".m3u8")) set.add(u);
        }
        List<String> urls = new ArrayList<String>(set);
        libLog("pick start key=" + it.key() + " title=" + cut(it.title, 12) + " cands=" + urls.size() + " first=" + (urls.isEmpty() ? "-" : shortU(urls.get(0))));

        StringBuilder fail1 = new StringBuilder();
        String ok = urls.isEmpty() ? null : verifyConcurrent(urls, false, 10000L, fail1);
        boolean viaAes = false;
        StringBuilder fail2 = new StringBuilder();
        if (ok == null && !urls.isEmpty()) { ok = verifyConcurrent(urls, true, 8000L, fail2); if (ok != null) viaAes = true; }

        // 缓存候选全不通时，按 vod_id 重新拉一次详情换最新线路再并发试一次
        if (ok == null) {
            String api = ITEM_API.get(it.key());
            String vid = ITEM_VODID.get(it.key());
            if (api != null && vid != null) {
                try {
                    String u = withSep(api) + "ac=detail&ids=" + URLEncoder.encode(vid, "UTF-8");
                    String body = fetchListJson(u, 2, 10000L);
                    List<String> fresh = new ArrayList<String>();
                    if (body != null) {
                        JSONArray arr = new JSONObject(body).optJSONArray("list");
                        if (arr != null && arr.length() > 0) {
                            JSONObject o = arr.optJSONObject(0);
                            if (o != null) {
                                List<Episode> feps = parseEpisodes(o.optString("vod_play_url", ""));
                                if (!feps.isEmpty()) fresh = new ArrayList<String>(feps.get(0).urls);
                            }
                        }
                    }
                    libLog("pick refetch key=" + it.key() + " freshCands=" + fresh.size() + " bodyNull=" + (body == null));
                    if (!fresh.isEmpty()) {
                        for (String fu : fresh) if (!urls.contains(fu)) urls.add(fu);
                        StringBuilder ex = new StringBuilder();
                        for (int i = 0; i < urls.size() && i < 5; i++) { if (i > 0) ex.append('\n'); ex.append(urls.get(i)); }
                        StringBuilder fail3 = new StringBuilder();
                        ok = verifyConcurrent(fresh, false, 9000L, fail3);
                        if (ok == null) ok = verifyConcurrent(fresh, true, 6000L, fail3);
                        if (ok == null) { synchronized (fail1) { fail1.append(" | refetch:").append(fail3); } }
                        else {
                            if (it.playUrl == null) it.playUrl = ok;
                        }
                    }
                } catch (Throwable t) {
                    libLog("pick refetch EXC " + t.getMessage());
                }
            }
        }

        long took = System.currentTimeMillis() - t0;
        if (ok != null) {
            it.playUrl = ok;
            libLog("pick OK key=" + it.key() + " mode=" + (viaAes ? "AES-128" : "plain") + " took=" + took + "ms url=" + shortU(ok)
                    + (viaAes ? "" : (fail1.length() > 0 ? " | otherCands: " + cut(fail1.toString(), 120) : "")));
        } else {
            libLog("pick FAIL key=" + it.key() + " took=" + took + "ms pass1(plain)=" + cut(fail1.toString(), 180) + " | pass2(aes)=" + cut(fail2.toString(), 180));
        }
        return ok;
    }

    private static final class VRes {
        final String url; final String why; final int idx;
        VRes(String url, String why, int idx) { this.url = url; this.why = why; this.idx = idx; }
    }

    /** 并发对前 6 条候选做深度验流，第一个通过的立即返回并取消其它任务。 */
    private static String verifyConcurrent(final List<String> urls, final boolean allowAes, long budgetMs, final StringBuilder failSummary) {
        if (urls == null || urls.isEmpty()) return null;
        final long deadline = System.currentTimeMillis() + budgetMs;
        ExecutorCompletionService<VRes> ecs = new ExecutorCompletionService<VRes>(VERIFY_POOL);
        List<Future<VRes>> fs = new ArrayList<Future<VRes>>();
        int n = Math.min(urls.size(), 6);
        for (int i = 0; i < n; i++) {
            final int idx = i;
            final String u = urls.get(i);
            fs.add(ecs.submit(new Callable<VRes>() {
                @Override public VRes call() {
                    long s = System.currentTimeMillis();
                    if (com.sanhe.sv.SvApp.IN_BACKGROUND) return new VRes(null, "bg", idx);
                    String why = null;
                    try { why = checkM3u8Why(u, allowAes); } catch (Throwable t) { why = "EXC:" + t.getClass().getSimpleName(); }
                    long ms = System.currentTimeMillis() - s;
                    if (why == null) return new VRes(u, null, idx);
                    return new VRes(null, "#" + idx + " " + why + "(" + ms + "ms) " + shortHost(u), idx);
                }
            }));
        }
        String ok = null;
        int got = 0;
        try {
            while (got < n) {
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) break;
                Future<VRes> f = ecs.poll(remain, TimeUnit.MILLISECONDS);
                if (f == null) break;
                got++;
                VRes r = null;
                try { r = f.get(); } catch (Throwable ignored) {}
                if (r == null) continue;
                if (r.url != null) { ok = r.url; break; }
                if (r.why != null) {
                    synchronized (failSummary) {
                        if (failSummary.length() < 600) {
                            if (failSummary.length() > 0) failSummary.append("; ");
                            failSummary.append(r.why);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            for (Future<VRes> f : fs) if (!f.isDone()) f.cancel(true);
        }
        return ok;
    }

    private static String shortHost(String u) {
        try {
            URL url = new URL(u);
            String h = url.getHost();
            return h == null ? cut(u, 24) : h;
        } catch (Throwable t) { return cut(u, 24); }
    }

    /** 深度验流（返回 null = 通过；失败返回具体原因字符串）。 */
    private static String checkM3u8Why(String masterUrl, boolean allowAes) {
        if (com.sanhe.sv.SvApp.IN_BACKGROUND) return "bg";
        String[] master = httpGetText(masterUrl, 3500, 4200);
        if (master == null) return "master:" + HTTP_ERR.get();
        if (!master[1].contains("#EXTM3U")) return "master:notM3U8(" + master[1].length() + "B)";
        String playUrl = masterUrl;
        String playText = master[1];

        if (playText.contains("#EXT-X-STREAM-INF")) {
            String variantRel = firstMediaLine(playText);
            if (variantRel == null) return "var:noLine";
            String variantUrl = resolveUrl(playUrl, variantRel);
            String[] variant = httpGetText(variantUrl, 3500, 4200);
            if (variant == null) return "var:" + HTTP_ERR.get();
            if (!variant[1].contains("#EXTM3U")) return "var:notM3U8";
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
        if (aes && !allowAes) return "aes(skipPass1)";

        String segRel = firstMediaLine(playText);
        if (segRel == null) return "seg:none";

        if (aes && keyUri != null) {
            String kurl = resolveUrl(playUrl, keyUri);
            byte[] kb = httpGetBytes(kurl, 3000, 3500, false, 64);
            if (kb == null) return "key:" + HTTP_ERR.get();
            if (kb.length < 16) return "key:short(" + kb.length + ")";
        }

        String segUrl = resolveUrl(playUrl, segRel);
        byte[] sb = httpGetBytes(segUrl, 3200, 4000, true, 2048);
        if (sb == null) return "seg:" + HTTP_ERR.get();
        if (sb.length < 16) return "seg:short(" + sb.length + ")";
        if (sb[0] == '<') return "seg:html";
        return null;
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
            HTTP_ERR.set("http=" + code);
            if (code < 200 || code >= 300) return null;
            InputStream is = c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while (bo.size() < 512 * 1024 && (n = is.read(buf)) != -1) bo.write(buf, 0, n);
            c.disconnect();
            return new String[]{String.valueOf(code), new String(bo.toByteArray(), StandardCharsets.UTF_8)};
        } catch (Throwable t) {
            String sn = t.getClass().getSimpleName();
            if (t instanceof java.net.SocketTimeoutException) sn = "timeout";
            else if (t instanceof java.net.ConnectException) sn = "connRefused";
            else if (t instanceof java.net.UnknownHostException) sn = "dns";
            HTTP_ERR.set(sn);
            return null;
        } finally {
            if (c != null) try { c.disconnect(); } catch (Throwable ignored) {}
        }
    }

    private static byte[] httpGetBytes(String url, int connMs, int readMs, boolean range, int maxBytes) {
        HttpURLConnection c = null;
        try {
            c = open(url, connMs, readMs, range);
            int code = c.getResponseCode();
            HTTP_ERR.set("http=" + code);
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
            String sn = t.getClass().getSimpleName();
            if (t instanceof java.net.SocketTimeoutException) sn = "timeout";
            else if (t instanceof java.net.ConnectException) sn = "connRefused";
            else if (t instanceof java.net.UnknownHostException) sn = "dns";
            HTTP_ERR.set(sn);
            return null;
        } finally {
            if (c != null) try { c.disconnect(); } catch (Throwable ignored) {}
        }
    }

    private static HttpURLConnection open(String url, int connMs, int readMs, boolean range) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("GET");
        boolean mob = NetState.mobile();
        c.setConnectTimeout(mob ? Math.min(connMs, 4000) : connMs);
        c.setReadTimeout(mob ? Math.min(readMs, 4500) : readMs);
        c.setUseCaches(false);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Connection", "close");
        c.setRequestProperty("Accept-Encoding", "identity");
        if (range) c.setRequestProperty("Range", "bytes=0-1023");
        return c;
    }

    private static String fetchListJson(String url, int maxTries, long budgetMs) {
        boolean mob = NetState.mobile();
        long t0 = System.currentTimeMillis();
        boolean isSingle = url.contains("ids=");
        for (int attempt = 0; attempt < maxTries; attempt++) {
            if (com.sanhe.sv.SvApp.IN_BACKGROUND) { LIST_ERR.set("app in background"); return null; }
            if (attempt > 0 && System.currentTimeMillis() - t0 > budgetMs) { LIST_ERR.set("budget exceed after " + attempt + " tries"); return null; }
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(url).openConnection();
                c.setRequestMethod("GET");
                c.setConnectTimeout(mob ? 5000 : 6000);
                c.setReadTimeout(mob ? 8500 : 9500);
                c.setUseCaches(false);
                c.setRequestProperty("User-Agent", UA);
                c.setRequestProperty("Connection", "close");
                c.setRequestProperty("Accept", "application/json");
                c.setRequestProperty("Accept-Encoding", "identity");
                int code = c.getResponseCode();
                if (code == 200) {
                    long len = c.getContentLength();
                    InputStream is = c.getInputStream();
                    BufferedInputStream bis = new BufferedInputStream(is);
                    bis.mark(4);
                    int b1 = bis.read(), b2 = bis.read();
                    bis.reset();
                    InputStream readIn = (b1 == 0x1f && b2 == 0x8b) ? new GZIPInputStream(bis) : bis;
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    byte[] buf = new byte[16384];
                    int n;
                    try {
                        while ((n = readIn.read(buf)) != -1) bo.write(buf, 0, n);
                    } catch (Throwable ioReadErr) {
                        // 分块流提前断开时，已读进 bo 的前半部分数据绝不丢弃，下面走抢救解析
                    }
                    byte[] data = bo.toByteArray();
                    try { c.disconnect(); } catch (Throwable ignored) {}
                    String text = new String(data, StandardCharsets.UTF_8).trim();
                    if (text.startsWith("{")) {
                        ParsedL pl = parseListLoose(text);
                        if (pl != null && pl.list != null) {
                            if (!pl.salvaged) { LIST_ERR.set(""); return text; }
                            int need = isSingle ? 1 : 6;
                            if (pl.list.length() >= need) {
                                LIST_ERR.set("");
                                JSONObject wrap = new JSONObject();
                                wrap.put("list", pl.list);
                                return wrap.toString();
                            }
                            LIST_ERR.set("partial(" + pl.list.length() + " rows, " + data.length + "B)");
                        } else {
                            LIST_ERR.set("json parse fail bytes=" + data.length);
                        }
                    } else {
                        LIST_ERR.set("not JSON bytes=" + data.length);
                    }
                } else {
                    LIST_ERR.set("HTTP " + code);
                }
            } catch (Throwable t) {
                String sn = t.getClass().getSimpleName();
                if (t instanceof java.net.SocketTimeoutException) sn = "timeout";
                LIST_ERR.set(sn + (t.getMessage() != null ? ":" + cut(t.getMessage(), 40) : ""));
            } finally {
                if (c != null) try { c.disconnect(); } catch (Throwable ignored) {}
            }
            try { Thread.sleep(350L * (attempt + 1)); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return null; }
        }
        return null;
    }

    private static final class ParsedL {
        final JSONArray list; final boolean salvaged;
        ParsedL(JSONArray l, boolean s) { this.list = l; this.salvaged = s; }
    }

    /** 宽松解析列表：完整 JSON 直接解析；半截 JSON 按花括号深度抢救前面所有完整闭合的 {..} 条目。 */
    private static ParsedL parseListLoose(String text) {
        try {
            JSONObject j = new JSONObject(text);
            JSONArray arr = j.optJSONArray("list");
            if (arr != null) return new ParsedL(arr, false);
        } catch (Throwable ignored) {}
        try {
            int k = text.indexOf("\"list\"");
            if (k < 0) return null;
            int lb = text.indexOf('[', k);
            if (lb < 0) return null;
            JSONArray out = new JSONArray();
            int depth = 0, objStart = -1;
            boolean inStr = false, esc = false;
            for (int i = lb + 1; i < text.length(); i++) {
                char ch = text.charAt(i);
                if (inStr) {
                    if (esc) esc = false;
                    else if (ch == '\\') esc = true;
                    else if (ch == '"') inStr = false;
                    continue;
                }
                if (ch == '"') { inStr = true; continue; }
                if (ch == '{') {
                    if (depth == 0) objStart = i;
                    depth++;
                } else if (ch == '}') {
                    if (depth > 0) depth--;
                    if (depth == 0 && objStart >= 0) {
                        String sub = text.substring(objStart, i + 1);
                        try { out.put(new JSONObject(sub)); } catch (Throwable ignored) {}
                        objStart = -1;
                    }
                } else if (ch == ']' && depth == 0) {
                    break;
                }
            }
            if (out.length() > 0) return new ParsedL(out, true);
            return null;
        } catch (Throwable t) {
            return null;
        }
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

    /** 切到指定第 idx 集播放（后台并发验流该集候选，通了返回该集 m3u8 地址）。 */
    public static String resolveEpisode(Item it, int idx) {
        if (it == null) return null;
        List<Episode> eps = ITEM_EPS.get(it.key());
        if (eps == null || idx < 0 || idx >= eps.size()) { libLog("ep resolve BAD idx=" + idx + " key=" + (it == null ? "-" : it.key())); return null; }
        long t0 = System.currentTimeMillis();
        Episode e = eps.get(idx);
        List<String> urls = new ArrayList<String>(e.urls);
        libLog("ep start key=" + it.key() + " idx=" + idx + " label=" + e.label + " cands=" + urls.size());
        StringBuilder fail = new StringBuilder();
        String ok = verifyConcurrent(urls, false, 10000L, fail);
        if (ok == null) ok = verifyConcurrent(urls, true, 7000L, fail);
        if (ok != null) {
            ITEM_EP_IDX.put(it.key(), idx);
            StringBuilder ex = new StringBuilder();
            for (int i = 0; i < e.urls.size() && i < 5; i++) { if (i > 0) ex.append('\n'); ex.append(e.urls.get(i)); }
            it.playUrl = ok;
            it.extra = ex.toString();
            libLog("ep OK idx=" + idx + " took=" + (System.currentTimeMillis() - t0) + "ms url=" + shortU(ok));
        } else {
            libLog("ep FAIL idx=" + idx + " took=" + (System.currentTimeMillis() - t0) + "ms reason: " + cut(fail.toString(), 320));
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
