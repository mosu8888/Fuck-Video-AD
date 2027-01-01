package com.sanhe.sv.net;

import com.sanhe.sv.model.Item;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 抖音直播推荐流（游客）。
 *
 * 接口：GET https://live.douyin.com/webcast/feed/
 *   - 不需要签名（无 a_bogus / X-Bogus），只要一个 ttwid 游客 cookie 就返回 status_code=0 + 6 个直播房间；
 *   - 每个房间的 stream_url.live_core_sdk_data.pull_data.stream_data 是一段 JSON 字符串，
 *     data 下按档位给出 HLS(m3u8) 地址：origin(原画) / uhd(蓝光) / hd(超清) / sd(高清) / ld(标清) / md(流畅)。
 *   - stream_data 缺失时退回 stream_url.hls_pull_url_map（FULL_HD1 / HD1 / SD2 / SD1）与 hls_pull_url。
 *
 * 清晰度策略（v3.2）：原画 > 蓝光(uhd) > 超清(hd) > 高清(sd) > 标清(ld) > 流畅(md)，
 * 取第一个带 m3u8 的档位作为播放地址；其余档位按顺序写进 Item.extra（每行一个），
 * 播放失败时由 FeedPage 依次降级。
 */
public class DouyinLiveApi {
    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36";
    private static final String FEED = "https://live.douyin.com/webcast/feed/?aid=6383&app_name=douyin_web&live_id=1&device_platform=web&language=zh-CN&enter_from=web_live&cookie_enabled=true&screen_width=1920&screen_height=1080&browser_language=zh-CN&browser_platform=Win32&browser_name=Chrome&browser_version=130.0.0.0";
    private static final String REFERER = "https://live.douyin.com/";

    /** 档位优先级：原画 → 蓝光 → 超清 → 高清 → 标清 → 流畅 */
    private static final String[] TIERS = {"origin", "uhd", "hd", "sd", "ld", "md"};
    private static final String[] TIER_NAMES = {"原画", "蓝光", "超清", "高清", "标清", "流畅"};
    /** hls_pull_url_map 兜底顺序（键, 显示名） */
    private static final String[][] MAP_TIERS = {{"FULL_HD1", "蓝光"}, {"HD1", "超清"}, {"SD2", "高清"}, {"SD1", "标清"}};

    public static final String PLATFORM = "dylive";

    private String ttwid = "";
    private String userCookie = "";

    public void setCookie(String c) { this.userCookie = c == null ? "" : c.trim(); }

    private synchronized String cookie() {
        StringBuilder sb = new StringBuilder();
        if (!ttwid.isEmpty()) sb.append("ttwid=").append(ttwid);
        if (!userCookie.isEmpty()) { if (sb.length() > 0) sb.append("; "); sb.append(userCookie); }
        if (sb.length() == 0) {
            // 没有 ttwid 时先向 ttwid 注册接口要一个游客 ttwid
            try {
                Http.Resp r = Http.post("https://ttwid.bytedance.com/ttwid/union/register/",
                        Http.map("Content-Type", "application/json", "User-Agent", UA),
                        "{\"region\":\"cn\",\"aid\":1768,\"needFid\":false,\"service\":\"www.ixigua.com\",\"migrate_info\":{\"ticket\":\"\",\"source\":\"node\"},\"cbUrlProtocol\":\"https\",\"union\":true}");
                String t = r.cookie("ttwid");
                if (t != null && !t.isEmpty()) ttwid = t;
            } catch (Throwable ignored) {}
            if (!ttwid.isEmpty()) { sb.setLength(0); sb.append("ttwid=").append(ttwid); }
        }
        return sb.toString();
    }

    // ---- v3.7: 进直播间后在后台先把下一批房间拉好（含 FLV/HLS 地址），刷到最后一间时几乎立刻能起播 ----
    private static final java.util.concurrent.atomic.AtomicBoolean PREFETCHING = new java.util.concurrent.atomic.AtomicBoolean(false);
    private static volatile List<Item> PREFETCHED = null;
    private static volatile long PREFETCHED_AT = 0L;
    private static final long PREFETCH_TTL_MS = 90 * 1000L;

    /** 一个推荐批次：最多 6 个直播房间。 */
    public List<Item> feed() throws Exception {
        // 后台预取好的下一批还新鲜 → 直接交出去，同时在后台再拉下下批
        List<Item> pre = PREFETCHED;
        if (pre != null && !pre.isEmpty() && System.currentTimeMillis() - PREFETCHED_AT < PREFETCH_TTL_MS) {
            PREFETCHED = null;
            prefetchNext();
            return pre;
        }
        List<Item> items = fetchBatch();
        prefetchNext();
        return items;
    }

    /** v3.7: 在后台线程把下一批房间拉好、解析好（不阻塞当前播放）。 */
    private void prefetchNext() {
        if (!PREFETCHING.compareAndSet(false, true)) return;
        Thread th = new Thread(new Runnable() { @Override public void run() {
            try {
                List<Item> l = fetchBatch();
                if (l != null && !l.isEmpty()) { PREFETCHED = l; PREFETCHED_AT = System.currentTimeMillis(); }
            } catch (Throwable ignored) {
            } finally { PREFETCHING.set(false); }
        }}, "dylive-prefetch");
        th.setDaemon(true);
        th.start();
    }

    private List<Item> fetchBatch() throws Exception {
        long tAll = android.os.SystemClock.uptimeMillis();
        String body = "";
        for (int attempt = 0; attempt < 2; attempt++) {
            long tReq = android.os.SystemClock.uptimeMillis();
            Http.Resp r = Http.get(FEED, Http.map("User-Agent", UA, "Referer", REFERER, "Accept", "application/json, text/plain, */*", "Cookie", cookie()));
            com.sanhe.sv.diag.Diag.dlog("live", "dylive", "feed attempt=" + attempt + " HTTP " + r.code + " len=" + (r.body == null ? 0 : r.body.length()) + " in " + (android.os.SystemClock.uptimeMillis() - tReq) + "ms");
            if (r.code != 200) throw new Exception("抖音直播接口返回 " + r.code);
            body = r.body;
            boolean ok = false;
            try {
                JSONObject d = new JSONObject(body);
                if (d.optInt("status_code", 0) == 0) ok = true;
                else if (attempt == 1) throw new Exception("抖音直播接口返回异常（" + d.optInt("status_code", -1) + "）");
            } catch (org.json.JSONException je) {
                if (attempt == 1) throw new Exception("抖音直播接口返回了无法解析的内容");
            }
            if (ok) break;
            ttwid = "";      // ttwid 可能过期：清掉重取一次
        }
        long tParse = android.os.SystemClock.uptimeMillis();
        List<Item> items = parse(body);
        try { com.sanhe.sv.diag.Diag.dlog("live", "dylive", "feed parsed rooms=" + items.size() + " in " + (android.os.SystemClock.uptimeMillis() - tParse) + "ms; m3u8 masters next"); } catch (Throwable ignored) {}
        resolveMasters(items);
        try { com.sanhe.sv.diag.Diag.dlog("live", "dylive", "fetchBatch done rooms=" + items.size() + " total=" + (android.os.SystemClock.uptimeMillis() - tAll) + "ms"); } catch (Throwable ignored) {}
        return items;
    }

    /**
     * v3.3: 一部分房间给的是 MASTER playlist（#EXT-X-STREAM-INF，里面再指向真正的媒体列表，
     * 且常落在 *.livehwc4.com / http 的变体地址上）—— 手机 MediaPlayer 对这种主列表常常一直停在
     * 加载中。这里在后台并行地把每个房间的第一档预解析成具体的媒体列表地址，再交给播放器。
     * 解析失败/不是主列表则保持原地址不变；整体最多等 3 秒，绝不拖住直播流。
     */
    /** roomId -> { resolvedUrl, resolvedAtMs }: v3.4 short-lived cache so a room seen again opens instantly. */
    private static final java.util.concurrent.ConcurrentHashMap<String, String[]> RESOLVED =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final long CACHE_TTL_MS = 5 * 60 * 1000L;

    private static String cachedUrl(String roomId, long now) {
        if (roomId == null || roomId.isEmpty()) return "";
        String[] c = RESOLVED.get(roomId);
        if (c == null || c.length < 2) return "";
        try {
            if (now - Long.parseLong(c[1]) > CACHE_TTL_MS) { RESOLVED.remove(roomId); return ""; }
        } catch (Throwable t) { return ""; }
        return c[0] == null ? "" : c[0];
    }

    private static void putCache(String roomId, String url) {
        if (roomId == null || roomId.isEmpty() || url == null || url.isEmpty()) return;
        RESOLVED.put(roomId, new String[]{url, String.valueOf(System.currentTimeMillis())});
        if (RESOLVED.size() > 240) {
            long now = System.currentTimeMillis();
            for (java.util.Map.Entry<String, String[]> e : RESOLVED.entrySet()) {
                String[] v = e.getValue();
                try { if (v == null || now - Long.parseLong(v[1]) > CACHE_TTL_MS) RESOLVED.remove(e.getKey()); } catch (Throwable ignored) {}
            }
            if (RESOLVED.size() > 240) RESOLVED.clear();
        }
    }

    /**
     * v3.7: 只对 m3u8 主列表做解析（FLV 直链直接播，不再等）；只等第一间最多 700ms，
     * 没等到最高档就先用现有地址起播，其余仍在后台解析（下一间预热）。
     */
    private void resolveMasters(final List<Item> items) {
        if (items == null || items.isEmpty()) return;
        final long now = System.currentTimeMillis();
        java.util.concurrent.ExecutorService ex = java.util.concurrent.Executors.newFixedThreadPool(Math.min(6, items.size()));
        final java.util.concurrent.CountDownLatch first = new java.util.concurrent.CountDownLatch(1);
        for (int idx = 0; idx < items.size(); idx++) {
            final Item it = items.get(idx);
            String u = it == null ? null : it.playUrl;
            if (u == null || u.isEmpty() || u.indexOf(".m3u8") < 0) { if (idx == 0) first.countDown(); continue; }
            String hit = cachedUrl(it.id, now);
            if (!hit.isEmpty()) { it.playUrl = hit; if (idx == 0) first.countDown(); continue; }   // cache hit: starts at once
            final boolean isFirst = idx == 0;
            ex.submit(new Runnable() { @Override public void run() {
                try {
                    String v = resolveMaster(it.playUrl);
                    if (v != null && !v.isEmpty()) it.playUrl = v;
                    putCache(it.id, it.playUrl);
                } catch (Throwable ignored) {
                } finally {
                    if (isFirst) first.countDown();
                }
            }});
        }
        ex.shutdown();
        // v5.0: 第一间房最多等 220ms（原来是 700ms）；v6.1: 再收到 120ms —— 主列表解析没赶上就先用原地址起播，剩下仍在后台解析
        long tW = android.os.SystemClock.uptimeMillis();
        try { first.await(120, java.util.concurrent.TimeUnit.MILLISECONDS); } catch (Throwable ignored) {}
        try { com.sanhe.sv.diag.Diag.dlog("live", "dylive", "resolveMasters rooms=" + items.size() + " waited=" + (android.os.SystemClock.uptimeMillis() - tW) + "ms hit=" + items.get(0).playUrl); } catch (Throwable ignored) {}
    }

    /** GET 一个 m3u8：如果是主列表，返回带宽最高的那个变体地址（绝对地址）；否则返回 ""。 */
    static String resolveMaster(String url) {
        long tM = android.os.SystemClock.uptimeMillis();
        try {
            Http.Resp r = Http.get(url, Http.map("User-Agent", UA, "Referer", REFERER, "Accept", "*/*"));
            if (r.code != 200 || r.body == null || !r.body.contains("#EXT-X-STREAM-INF")) {
                try { com.sanhe.sv.diag.Diag.dlog("live", "dylive", "master HTTP " + r.code + " not-a-master in " + (android.os.SystemClock.uptimeMillis() - tM) + "ms"); } catch (Throwable ignored) {}
                return "";
            }
            String best = "";
            long bestBr = -1;
            String[] lines = r.body.split("\r?\n");
            long pendingBr = -1;
            for (String raw : lines) {
                String line = raw.trim();
                if (line.isEmpty()) continue;
                if (line.startsWith("#EXT-X-STREAM-INF")) {
                    long br = 0;
                    for (String part : line.substring(line.indexOf(':') + 1).split(",")) {
                        String p = part.trim();
                        if (p.startsWith("BANDWIDTH=")) { try { br = Long.parseLong(p.substring(10).trim()); } catch (Throwable ignored) {} }
                    }
                    pendingBr = br;
                } else if (!line.startsWith("#") && pendingBr >= 0) {
                    if (bestBr < 0 || pendingBr > bestBr) { bestBr = pendingBr; best = line; }
                    pendingBr = -1;
                }
            }
            if (best.isEmpty()) return "";
            if (!best.startsWith("http://") && !best.startsWith("https://")) {
                best = new java.net.URL(new java.net.URL(url), best).toString();
            }
            try { com.sanhe.sv.diag.Diag.dlog("live", "dylive", "master picked bw=" + bestBr + " url=" + com.sanhe.sv.diag.Diag.urlForLog(best) + " in " + (android.os.SystemClock.uptimeMillis() - tM) + "ms"); } catch (Throwable ignored) {}
            return best;
        } catch (Throwable t) {
            return "";
        }
    }

    /** 解析 /webcast/feed/ 的响应（单独提出便于离线校验）。 */
    public static List<Item> parse(String body) throws Exception {
        List<Item> out = new ArrayList<>();
        JSONObject d = new JSONObject(body);
        JSONArray arr = d.optJSONArray("data");
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject e = arr.optJSONObject(i);
            if (e == null) continue;
            if (e.optBoolean("ad", false) || e.optBoolean("is_recommend_card", false)) continue;
            JSONObject o = e.optJSONObject("data");
            if (o == null) continue;
            String roomId = o.optString("id_str", "");
            if (roomId.isEmpty()) roomId = e.optString("rid", "");
            if (roomId.isEmpty()) continue;
            JSONObject su = o.optJSONObject("stream_url");
            if (su == null) continue;

            // ---- v6.3: 按线路分组收集：线路一 = HLS，线路二 = FLV；每条线路内按分辨率去重（高码率在前，同档只留第一个） ----
            Quality.Line hlsLine = Quality.newLine("线路一");
            Quality.Line flvLine = Quality.newLine("线路二");
            JSONObject sdk = su.optJSONObject("live_core_sdk_data");
            JSONObject pull = sdk == null ? null : sdk.optJSONObject("pull_data");
            JSONObject data = null;
            String sd = pull == null ? "" : pull.optString("stream_data", "");
            if (!sd.isEmpty()) {
                try { data = new JSONObject(sd).optJSONObject("data"); } catch (Throwable ignored) {}
            }
            if (data != null) {
                for (int t = 0; t < TIERS.length; t++) {
                    JSONObject tier = data.optJSONObject(TIERS[t]);
                    if (tier == null) continue;
                    JSONObject main = tier.optJSONObject("main");
                    String res = main == null ? "" : resSuffix(main.optString("sdk_params", ""), t);
                    String label = TIER_NAMES[t] + res;
                    String flv = main == null ? "" : main.optString("flv", "");
                    if (usableFlv(flv)) Quality.add(flvLine, label, flv);
                    String hls = main == null ? "" : main.optString("hls", "");
                    if (usable(hls)) Quality.add(hlsLine, label, hls);
                }
            }
            // 兜底：flv_pull_url（没有任何 FLV 直链时）
            if (flvLine.options.isEmpty()) {
                JSONObject fmap = su.optJSONObject("flv_pull_url");
                if (fmap != null) {
                    String[][] FLV_TIERS = {{"FULL_HD1", "蓝光"}, {"HD1", "超清"}, {"SD2", "高清"}, {"SD1", "标清"}};
                    for (String[] mt : FLV_TIERS) Quality.add(flvLine, mt[1], fmap.optString(mt[0], ""));
                }
            }
            // 兜底：stream_data 里没有 HLS 时，再从 hls_pull_url_map / hls_pull_url 找 HLS
            if (hlsLine.options.isEmpty()) {
                JSONObject map = su.optJSONObject("hls_pull_url_map");
                if (map != null) {
                    for (String[] mt : MAP_TIERS) Quality.add(hlsLine, mt[1], map.optString(mt[0], ""));
                }
                Quality.add(hlsLine, "直播", su.optString("hls_pull_url", ""));
            }
            ArrayList<String> urls = new ArrayList<>();
            ArrayList<String> labels = new ArrayList<>();
            ArrayList<Quality.Line> qls = new ArrayList<>();
            if (!hlsLine.options.isEmpty()) qls.add(hlsLine);
            if (!flvLine.options.isEmpty()) qls.add(flvLine);
            if (qls.isEmpty()) continue;      // 没有可用地址（下播 / 广告）→ 跳过
            if (qls.size() == 1) qls.get(0).name = "线路一";
            for (Quality.Line ql : qls) for (Quality.Option op : ql.options) {
                if (!urls.contains(op.url)) { urls.add(op.url); labels.add(op.label); }
            }
            if (urls.isEmpty()) continue;

            Item it = new Item();
            it.platform = PLATFORM;
            it.id = roomId;
            it.title = o.optString("title", "");
            it.author = "";
            it.authorId = "";
            JSONObject ow = o.optJSONObject("owner");
            if (ow != null) {
                it.author = ow.optString("nickname", "");
                it.authorId = ow.optString("id_str", "");
                it.avatarUrl = firstUrl(ow.optJSONObject("avatar_thumb"));
            }
            it.coverUrl = firstUrl(o.optJSONObject("cover"));
            if (it.coverUrl.isEmpty()) it.coverUrl = firstUrl(o.optJSONObject("room_cover"));
            it.playUrl = urls.get(0);            // 最高清晰度这一档
            StringBuilder fx = new StringBuilder();
            for (int u = 1; u < urls.size(); u++) { if (fx.length() > 0) fx.append('\n'); fx.append(urls.get(u)); }
            it.extra = fx.toString();           // 其余档位：播放失败时依次降级
            it.quality = labels.get(0);          // v3.4: shown on its own line above 看直播 / 看视频
            {   // v5.0: 档位名列表（与 playUrl + extra 一一对应），供清晰度切换显示；默认播第二档由播放页决定
                StringBuilder ql = new StringBuilder();
                for (int q = 0; q < labels.size(); q++) { if (q > 0) ql.append('\n'); ql.append(labels.get(q)); }
                it.qualityList = ql.toString();
            }
            it.lines = Quality.encode(qls);      // v6.3: 线路分组（线路一 / 线路二），组内已去重
            long viewers = o.optLong("user_count", 0);
            it.viewers = viewers > 0 ? fmt(viewers) + "人在看" : "";   // v3.4: shown above 很赞
            StringBuilder lb = new StringBuilder(labels.get(0));
            if (viewers > 0) lb.append(" · ").append(fmt(viewers)).append("人在看");
            it.badge = lb.toString();
            it.diggCount = -1;                   // 直播不显示点赞数（user_count 是观看人数，不当作点赞）
            it.commentCount = -1;
            it.topics = "";
            out.add(it);
        }
        return out;
    }

    private static boolean usable(String u) {
        if (u == null) return false;
        u = u.trim();
        return (u.startsWith("http://") || u.startsWith("https://")) && (u.contains(".m3u8") || u.contains("pull-hls"));
    }

    /** v3.7: FLV 直链（http(s)://.../xxx.flv?...）。 */
    private static boolean usableFlv(String u) {
        if (u == null) return false;
        u = u.trim();
        return (u.startsWith("http://") || u.startsWith("https://")) && (u.contains(".flv") || u.contains("pull-flv"));
    }

    private static String firstUrl(JSONObject img) {
        if (img == null) return "";
        JSONArray a = img.optJSONArray("url_list");
        if (a == null) return "";
        for (int i = 0; i < a.length(); i++) {
            String u = a.optString(i, "");
            if (u.startsWith("http")) return u;
        }
        return "";
    }

    /** 从 sdk_params（"{VCodec, vbitrate, resolution: 1920x1080...}"）里取 " 1080P" 这类清晰度后缀。 */
    private static String resSuffix(String sdkParams, int tierIndex) {
        if (sdkParams == null || sdkParams.isEmpty()) return "";
        try {
            JSONObject p = new JSONObject(sdkParams);
            String res = p.optString("resolution", "");
            int x = res.indexOf('x');
            if (x > 0) {
                int w = Integer.parseInt(res.substring(0, x).trim());
                int h = Integer.parseInt(res.substring(x + 1).trim());
                int shortSide = Math.min(w, h);
                if (shortSide > 0) return " " + normRes(shortSide) + "P";
            }
            if (tierIndex == 0) return "";          // 原画 with no resolution given: just say 原画
            long br = p.optLong("vbitrate", 0);
            if (br > 0) return " " + (Math.round(br / 100000.0) / 10.0) + "Mbps";
        } catch (Throwable ignored) {}
        return "";
    }

    /** 1088 -> 1080, 1037 -> 720 …: snap the encoder's odd numbers to the nearest familiar label. */
    private static int normRes(int s) {
        int[] std = {2160, 1440, 1080, 900, 720, 576, 540, 480, 432, 360, 288, 240, 144};
        for (int v : std) if (Math.abs(s - v) <= Math.max(8, v / 24)) return v;
        return (s + 5) / 10 * 10;
    }

    private static String fmt(long n) {
        if (n >= 100000000L) return String.format(java.util.Locale.US, "%.1f亿", n / 100000000.0);
        if (n >= 10000L) return String.format(java.util.Locale.US, "%.1f万", n / 10000.0);
        return String.valueOf(n);
    }
}
