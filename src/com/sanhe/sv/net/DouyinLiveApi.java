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

    /** 一个推荐批次：最多 6 个直播房间。 */
    public List<Item> feed() throws Exception {
        String body = "";
        for (int attempt = 0; attempt < 2; attempt++) {
            Http.Resp r = Http.get(FEED, Http.map("User-Agent", UA, "Referer", REFERER, "Accept", "application/json, text/plain, */*", "Cookie", cookie()));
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
        List<Item> items = parse(body);
        resolveMasters(items);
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

    /** v3.4: waits only for the FIRST room (max 1.5 s); the rest keep resolving in the background (next room pre-warmed). */
    private void resolveMasters(final List<Item> items) {
        if (items == null || items.isEmpty()) return;
        final long now = System.currentTimeMillis();
        java.util.concurrent.ExecutorService ex = java.util.concurrent.Executors.newFixedThreadPool(Math.min(6, items.size()));
        final java.util.concurrent.CountDownLatch first = new java.util.concurrent.CountDownLatch(1);
        for (int idx = 0; idx < items.size(); idx++) {
            final Item it = items.get(idx);
            if (it == null || it.playUrl == null || it.playUrl.isEmpty()) { if (idx == 0) first.countDown(); continue; }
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
        try { first.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS); } catch (Throwable ignored) {}
    }

    /** GET 一个 m3u8：如果是主列表，返回带宽最高的那个变体地址（绝对地址）；否则返回 ""。 */
    static String resolveMaster(String url) {
        try {
            Http.Resp r = Http.get(url, Http.map("User-Agent", UA, "Referer", REFERER, "Accept", "*/*"));
            if (r.code != 200 || r.body == null || !r.body.contains("#EXT-X-STREAM-INF")) return "";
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
                    if (pendingBr > bestBr) { bestBr = pendingBr; best = line; }
                    pendingBr = -1;
                }
            }
            if (best.isEmpty()) return "";
            if (!best.startsWith("http://") && !best.startsWith("https://")) {
                best = new java.net.URL(new java.net.URL(url), best).toString();
            }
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

            // ---- 档位收集：高 → 低 ----
            ArrayList<String> urls = new ArrayList<>();
            ArrayList<String> labels = new ArrayList<>();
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
                    String hls = main == null ? "" : main.optString("hls", "");
                    if (!usable(hls)) continue;
                    if (urls.contains(hls)) continue;
                    urls.add(hls);
                    labels.add(TIER_NAMES[t] + resSuffix(main.optString("sdk_params", ""), t));
                }
            }
            // 兜底：hls_pull_url_map（stream_data 里没有可用地址时）
            if (urls.isEmpty()) {
                JSONObject map = su.optJSONObject("hls_pull_url_map");
                if (map != null) {
                    for (String[] mt : MAP_TIERS) {
                        String hls = map.optString(mt[0], "");
                        if (!usable(hls) || urls.contains(hls)) continue;
                        urls.add(hls);
                        labels.add(mt[1]);
                    }
                }
                String one = su.optString("hls_pull_url", "");
                if (usable(one) && !urls.contains(one)) { urls.add(one); labels.add("直播"); }
            }
            if (urls.isEmpty()) continue;      // 没有 HLS 地址（纯 FLV / 下播 / 广告）→ 跳过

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
