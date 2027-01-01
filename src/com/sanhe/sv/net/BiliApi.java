package com.sanhe.sv.net;

import com.sanhe.sv.model.Item;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Bilibili (B 站) guest recommendation feed (v2.6).
 *
 * Feed:   api.bilibili.com/x/web-interface/wbi/index/top/feed/rcmd — works without WBI signing
 *         as long as the request looks like the client (UA + Referer).
 * Play:   api.bilibili.com/x/player/playurl with platform=html5&high_quality=1 returns one
 *         progressive H.264 mp4 durl (<=720p) that Android MediaPlayer can play directly over
 *         HTTP range requests. (fnval=16 DASH would give 1080p but needs a separate AAC track +
 *         muxing, so it is not used here.)
 * Comments are not wired up yet.
 */
public class BiliApi {
    public static final String UA = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36";
    public static final String REFERER = "https://www.bilibili.com/";

    private static final ExecutorService POOL = Executors.newFixedThreadPool(8, new java.util.concurrent.ThreadFactory() {
        @Override public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "bili-play");
            t.setDaemon(true);
            return t;
        }
    });

    private int fresh = 0;
    public static volatile int categoryRid = 0;   // v12.8: 分区 rid（0=推荐）
    public static final String[][] CATEGORIES = {{"推荐","0"},{"动画","1"},{"音乐","3"},{"游戏","4"},{"娱乐","5"},{"科技","36"},{"数码","188"},{"生活","160"},{"美食","211"},{"动物","217"},{"鬼畜","119"},{"时尚","155"},{"影视","181"},{"纪录片","177"},{"电影","23"},{"电视剧","11"}};
    private int catOffset = 0;
    private int catRidSeen = -1;

    /** One recommendation batch: 12 cards, each resolved to a progressive mp4 url. */
    public List<Item> feed() throws Exception {
        if (categoryRid > 0) return rankingFeed(categoryRid);
        int idx = fresh++;
        String url = "https://api.bilibili.com/x/web-interface/wbi/index/top/feed/rcmd?web_location=1430650&y_num=4"
                + "&fresh_type=4&feed_version=V8&fresh_idx=" + idx + "&fresh_idx_1h=" + idx
                + "&brush=" + idx + "&ps=12&home_phase=0";
        Http.Resp r = Http.get(url, Http.map("User-Agent", UA, "Referer", REFERER, "Accept", "application/json"));
        JSONObject d = new JSONObject(r.body);
        if (d.optInt("code", -1) != 0) {
            throw new Exception("B站返回异常: " + d.optString("message", "code " + d.optInt("code", -1)));
        }
        JSONObject data = d.optJSONObject("data");
        JSONArray arr = data == null ? null : data.optJSONArray("item");
        if (arr == null) return new ArrayList<>();

        final List<Item> items = new ArrayList<>();
        final List<String> bvids = new ArrayList<>();
        final List<Long> cids = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            if (!"av".equals(o.optString("goto", ""))) continue;     // skip ads / games / bangumi cards
            String bvid = o.optString("bvid", "");
            long cid = o.optLong("cid", 0);
            if (bvid.isEmpty() || cid <= 0) continue;
            Item it = new Item();
            it.platform = "bv";
            it.id = bvid;
            it.title = o.optString("title", "");
            JSONObject owner = o.optJSONObject("owner");
            if (owner != null) {
                it.author = owner.optString("name", "");
                it.authorId = "bvmid:" + owner.optLong("mid", 0);
                it.avatarUrl = owner.optString("face", "");
            }
            it.coverUrl = o.optString("pic", "");
            JSONObject stat = o.optJSONObject("stat");
            if (stat != null) it.diggCount = stat.optLong("like", -1);
            it.commentCount = -1;      // comment list not wired up yet
            it.extra = String.valueOf(cid);
            items.add(it);
            bvids.add(bvid);
            cids.add(cid);
        }
        if (items.isEmpty()) return items;

        // resolve the playable mp4 url for every card (4 at a time)
        List<Future<String>> futures = new ArrayList<>();
        for (int i = 0; i < bvids.size(); i++) {
            final String bv = bvids.get(i);
            final long cid = cids.get(i);
            futures.add(POOL.submit(new Callable<String>() {
                @Override public String call() { return playUrl(bv, cid); }
            }));
        }
        List<Item> out = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            String u = null;
            try { u = futures.get(i).get(12, TimeUnit.SECONDS); } catch (Throwable ignored) {}
            if (u == null || u.isEmpty()) continue;
            Item it = items.get(i);
            it.playUrl = u;
            out.add(it);
        }
        return out;
    }

    private List<Item> rankingFeed(int rid) throws Exception {
        if (rid != catRidSeen) { catRidSeen = rid; catOffset = 0; }
        String url = "https://api.bilibili.com/x/web-interface/ranking/v2?rid=" + rid + "&type=all";
        Http.Resp r = Http.get(url, Http.map("User-Agent", UA, "Referer", REFERER, "Accept", "application/json"));
        JSONObject d = new JSONObject(r.body);
        if (d.optInt("code", -1) != 0) throw new Exception("B站分类返回异常");
        JSONArray arr = d.optJSONObject("data") == null ? null : d.optJSONObject("data").optJSONArray("list");
        if (arr == null || arr.length() == 0) return new ArrayList<>();
        if (catOffset >= arr.length()) catOffset = 0;
        final List<Item> items = new ArrayList<>();
        final List<String> bvids = new ArrayList<>();
        final List<Long> cids = new ArrayList<>();
        for (int i = catOffset; i < Math.min(arr.length(), catOffset + 12); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String bvid = o.optString("bvid", "");
            long cid = o.optLong("cid", 0);
            if (bvid.isEmpty() || cid <= 0) continue;
            Item it = new Item();
            it.platform = "bv"; it.id = bvid; it.title = o.optString("title", "");
            JSONObject owner = o.optJSONObject("owner");
            if (owner != null) { it.author = owner.optString("name", ""); it.authorId = "bvmid:" + owner.optLong("mid", 0); it.avatarUrl = owner.optString("face", ""); }
            it.coverUrl = o.optString("pic", "");
            JSONObject stat = o.optJSONObject("stat");
            if (stat != null) it.diggCount = stat.optLong("like", -1);
            it.commentCount = -1;
            it.extra = String.valueOf(cid);
            items.add(it); bvids.add(bvid); cids.add(cid);
        }
        catOffset += 12;
        List<Future<String>> futures = new ArrayList<>();
        for (int i = 0; i < bvids.size(); i++) {
            final String bv = bvids.get(i); final long cid = cids.get(i);
            futures.add(POOL.submit(new Callable<String>() { @Override public String call() { return playUrl(bv, cid); } }));
        }
        List<Item> out = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            String u = null;
            try { u = futures.get(i).get(12, TimeUnit.SECONDS); } catch (Throwable ignored) {}
            if (u == null || u.isEmpty()) continue;
            items.get(i).playUrl = u;
            out.add(items.get(i));
        }
        return out;
    }

    // ---- v4.9: bvid -> progressive mp4 url cache (25 min) so a re-open / prefetched swipe costs 0 requests ----
    private static final long STREAM_TTL_MS = 25L * 60L * 1000L;
    private static final java.util.LinkedHashMap<String, String> STREAM_URL = new java.util.LinkedHashMap<String, String>(32, 0.75f, true) {
        @Override protected boolean removeEldestEntry(java.util.Map.Entry<String, String> e) { return size() > 48; }
    };
    private static final java.util.LinkedHashMap<String, Long> STREAM_AT = new java.util.LinkedHashMap<String, Long>(32, 0.75f, true) {
        @Override protected boolean removeEldestEntry(java.util.Map.Entry<String, Long> e) { return size() > 48; }
    };

    private static synchronized String cachedStream(String bvid, long cid) {
        String k = bvid + ":" + cid;
        Long at = STREAM_AT.get(k);
        if (at == null) return null;
        if (android.os.SystemClock.elapsedRealtime() - at > STREAM_TTL_MS) { STREAM_URL.remove(k); STREAM_AT.remove(k); return null; }
        return STREAM_URL.get(k);
    }

    private static synchronized void storeStream(String bvid, long cid, String url) {
        if (url == null || url.isEmpty()) return;
        String k = bvid + ":" + cid;
        STREAM_URL.put(k, url);
        STREAM_AT.put(k, android.os.SystemClock.elapsedRealtime());
    }

    /** v4.9: forget the cached link for a bvid (expired / 403). */
    public static synchronized void invalidatePlayUrl(String bvid) {
        if (bvid == null) return;
        java.util.Iterator<java.util.Map.Entry<String, String>> it = STREAM_URL.entrySet().iterator();
        while (it.hasNext()) { if (it.next().getKey().startsWith(bvid + ":")) it.remove(); }
        java.util.Iterator<java.util.Map.Entry<String, Long>> it2 = STREAM_AT.entrySet().iterator();
        while (it2.hasNext()) { if (it2.next().getKey().startsWith(bvid + ":")) it2.remove(); }
    }

    /** v4.9: warm the bvid -> stream cache in the background (view for cid when unknown, then playurl). */
    public static void prefetchPlay(final Item it) {
        if (it == null || it.id == null || it.id.isEmpty() || !"bv".equals(it.platform)) return;
        if (it.playUrl != null && !it.playUrl.isEmpty()) return;
        try {
            POOL.submit(new Runnable() { @Override public void run() {
                try {
                    long cid = 0;
                    try { cid = Long.parseLong(it.extra == null ? "" : it.extra.trim()); } catch (Throwable ignored) {}
                    if (cid <= 0) cid = cidOf(it.id);
                    if (cid <= 0) return;
                    it.extra = String.valueOf(cid);
                    playUrl(it.id, cid);
                } catch (Throwable ignored) {}
            }});
        } catch (Throwable ignored) {}
    }

    // ===== v17.4: 最高清晰度 =====
    // 游客态：platform=html5 只给到 720P 单文件（accept [64,16]）；
    // platform=pc + fnval=4048 + fourk=1 + try_look=1 会返回 DASH，
    // 视频轨可到 1080P（id 80，H.264 codecid=7），音频轨单独一条 AAC。
    // 这里统一解析出一个「最高清」的结构：单文件流优先（能直接播/直接下），
    // 没有单文件时才用 DASH 的视频轨 + 音频轨（按清晰度从高到低）。
    public static final class Hi {
        public String url = "";          // 可播的单文件 mp4 (progressive)
        public String quality = "";      // "1080P" / "720P" ...
        public int height = 0;
        public final java.util.List<String> videoUrls = new ArrayList<String>(); // DASH 视频轨（最高清在前）
        public final java.util.List<String> audioUrls = new ArrayList<String>(); // DASH 音频轨（最高码率在前）
        public boolean dash() { return url == null || url.isEmpty(); }
    }


    /** 把 quality 数字（80/64/32/16）转成可读标签。 */
    public static String qnLabel(int qn) {
        switch (qn) {
            case 127: case 126: case 125: case 120: return "4K";
            case 116: case 112: return "1080P+";
            case 80: return "1080P";
            case 74: return "720P60";
            case 64: return "720P";
            case 32: return "480P";
            case 16: return "360P";
            default: return qn > 0 ? ("Q" + qn) : "";
        }
    }

    /** v17.6: B站移动端调度会给出 PCDN 节点（*.edge.mountaintoys.cn 等），
     *  手机上一般连不上/直接超时 —— 这类地址排在最后，正规 CDN（*.bilivideo.com）优先。 */
    public static boolean isPcdn(String u) {
        if (u == null) return false;
        String l = u.toLowerCase();
        return l.contains("mountaintoys.cn") || l.contains("pcdn") || l.contains("edge.");
    }

    /** 把候选地址重排：正规 CDN 在前，PCDN 兜底，去重。 */
    private static void sortByHost(java.util.List<String> list) {
        if (list == null || list.size() < 2) return;
        java.util.List<String> good = new java.util.ArrayList<String>();
        java.util.List<String> bad = new java.util.ArrayList<String>();
        for (String u : list) {
            if (u == null || u.isEmpty()) continue;
            if (isPcdn(u)) { if (!bad.contains(u)) bad.add(u); }
            else { if (!good.contains(u)) good.add(u); }
        }
        list.clear();
        list.addAll(good);
        list.addAll(bad);
    }

    /** 高清解析：先问 DASH（能拿到 1080P），再退回 durl 单文件。失败返回 null。 */
    public static Hi hiQuality(String bvid, long cid) {
        Hi hi = new Hi();
        if (bvid == null || bvid.isEmpty() || cid <= 0) return null;
        try {
            Map<String, String> h = Http.map("User-Agent", UA, "Referer", REFERER);
            String ck = fullCookie();
            if (!ck.isEmpty()) h.put("Cookie", ck);
            // 1) DASH：拿最高清视频轨 + 最佳音频轨
            String u = "https://api.bilibili.com/x/player/playurl?bvid=" + bvid + "&cid=" + cid
                    + "&qn=120&fnval=4048&fnver=0&fourk=1&platform=pc&high_quality=1&try_look=1";
            Http.Resp r = Http.get(u, h);
            JSONObject d = new JSONObject(r.body);
            JSONObject data = d.optInt("code", -1) == 0 ? d.optJSONObject("data") : null;
            if (data != null) {
                JSONObject dash = data.optJSONObject("dash");
                if (dash != null) {
                    JSONArray vs = dash.optJSONArray("video");
                    JSONArray as = dash.optJSONArray("audio");
                    JSONObject bestV = null;
                    int bestH = -1, bestBw = -1;
                    if (vs != null) for (int i = 0; i < vs.length(); i++) {
                        JSONObject v = vs.optJSONObject(i);
                        if (v == null) continue;
                        int codecid = v.optInt("codecid", 0);
                        int hgt = v.optInt("height", 0);
                        int bw = v.optInt("bandwidth", 0);
                        // 只要 H.264（Android MediaPlayer 兼容最好），没有 H.264 才退别的编码
                        if (bestV == null) { bestV = v; bestH = hgt; bestBw = bw; }
                        else {
                            boolean better = hgt > bestH || (hgt == bestH && bw > bestBw);
                            boolean isAvc = codecid == 7, bestAvc = bestV.optInt("codecid", 0) == 7;
                            if (isAvc && !bestAvc) better = true;
                            if (better) { bestV = v; bestH = hgt; bestBw = bw; }
                        }
                    }
                    if (bestV != null) {
                        String bu = bestV.optString("baseUrl", "");
                        if (bu.isEmpty()) bu = bestV.optString("base_url", "");
                        if (!bu.isEmpty()) hi.videoUrls.add(bu);
                        JSONArray bk = bestV.optJSONArray("backupUrl");
                        if (bk == null) bk = bestV.optJSONArray("backup_url");
                        if (bk != null) for (int i = 0; i < bk.length(); i++) {
                            String x = bk.optString(i, "");
                            if (!x.isEmpty() && !hi.videoUrls.contains(x)) hi.videoUrls.add(x);
                        }
                        sortByHost(hi.videoUrls);
                        hi.height = bestH;
                        hi.quality = qnLabel(bestH);
                    }
                    // 音频：取最高码率（id 30280 是高码率）
                    JSONObject bestA = null;
                    int bestABw = -1;
                    if (as != null) for (int i = 0; i < as.length(); i++) {
                        JSONObject a = as.optJSONObject(i);
                        if (a == null) continue;
                        int bw = a.optInt("bandwidth", 0);
                        if (bestA == null || bw > bestABw) { bestA = a; bestABw = bw; }
                    }
                    if (bestA != null) {
                        String au = bestA.optString("baseUrl", "");
                        if (au.isEmpty()) au = bestA.optString("base_url", "");
                        if (!au.isEmpty()) hi.audioUrls.add(au);
                        sortByHost(hi.audioUrls);
                        JSONArray abk = bestA.optJSONArray("backupUrl");
                        if (abk == null) abk = bestA.optJSONArray("backup_url");
                        if (abk != null) for (int i = 0; i < abk.length(); i++) {
                            String x = abk.optString(i, "");
                            if (!x.isEmpty() && !hi.audioUrls.contains(x)) hi.audioUrls.add(x);
                        }
                    }
                }
            }
            // 2) 单文件流（durl）：能直接播放 / 直接下载，清晰度上限通常 720P
            // v17.6: 先用 html5 参数取（实测 html5 返回正规 bilivideo CDN，pc 参数会返回
            // PCDN 节点 edge.mountaintoys.cn:4483，手机上播放器连不上）；
            // html5 拿不到再用 pc 参数兜底。
            String u2 = "https://api.bilibili.com/x/player/playurl?bvid=" + bvid + "&cid=" + cid
                    + "&qn=64&fnval=1&fnver=0&fourk=0&platform=html5&high_quality=1";
            Http.Resp r2 = Http.get(u2, h);
            JSONObject d2 = new JSONObject(r2.body);
            JSONObject data2 = d2.optInt("code", -1) == 0 ? d2.optJSONObject("data") : null;
            JSONArray du = data2 == null ? null : data2.optJSONArray("durl");
            if (du == null || du.length() == 0) {
                String u3 = "https://api.bilibili.com/x/player/playurl?bvid=" + bvid + "&cid=" + cid
                        + "&qn=120&fnval=1&fnver=0&fourk=1&platform=pc&high_quality=1&try_look=1";
                Http.Resp r3 = Http.get(u3, h);
                JSONObject d3 = new JSONObject(r3.body);
                JSONObject data3 = d3.optInt("code", -1) == 0 ? d3.optJSONObject("data") : null;
                du = data3 == null ? null : data3.optJSONArray("durl");
                data2 = data3;
            }
            if (du != null && du.length() > 0) {
                JSONObject o = du.optJSONObject(0);
                String main = o == null ? "" : o.optString("url", "");
                if (!main.isEmpty()) {
                    // 主线路与备用线路里，正规 CDN 排前面（PCDN 兜底）
                    java.util.List<String> singles = new java.util.ArrayList<String>();
                    singles.add(main);
                    JSONArray bk = o.optJSONArray("backup_url");
                    if (bk != null) for (int k = 0; k < bk.length(); k++) {
                        String b = bk.optString(k, "");
                        if (b != null && !b.isEmpty() && !singles.contains(b)) singles.add(b);
                    }
                    sortByHost(singles);
                    hi.url = singles.isEmpty() ? main : singles.get(0);
                    // v17.6: pc 参数的主线路常是 PCDN，但它的 backup_url 一般是正规 bilivideo CDN，
                    // 单独再取一次，把那些备用线路并进候选（手机上 PCDN 连不上时靠它们兜底）。
                    try {
                        String up = "https://api.bilibili.com/x/player/playurl?bvid=" + bvid + "&cid=" + cid
                                + "&qn=80&fnval=1&platform=pc";
                        Http.Resp rp = Http.get(up, h);
                        JSONObject dp = new JSONObject(rp.body);
                        JSONObject datap = dp.optInt("code", -1) == 0 ? dp.optJSONObject("data") : null;
                        JSONArray dup = datap == null ? null : datap.optJSONArray("durl");
                        if (dup != null && dup.length() > 0) {
                            JSONObject op = dup.optJSONObject(0);
                            JSONArray bkp = op == null ? null : op.optJSONArray("backup_url");
                            if (bkp != null) for (int k = 0; k < bkp.length(); k++) {
                                String x = bkp.optString(k, "");
                                if (x != null && !x.isEmpty() && !singles.contains(x)) singles.add(x);
                            }
                        }
                    } catch (Throwable ignored) {}
                    sortByHost(singles);
                    hi.url = singles.isEmpty() ? main : singles.get(0);
                    int q = data2.optInt("quality", 0);
                    String lab = qnLabel(q);
                    if (lab.isEmpty() || lab.equals("Q" + q)) lab = "高清";
                    // 单文件与 DASH 谁清晰度高就用谁做标签
                    if (hi.height > 0) hi.quality = hi.quality;   // DASH 的更高
                    else hi.quality = lab;
                    // 记住备用线路（同样过滤 PCDN 优先）
                    if (singles.size() > 1) {
                        StringBuilder sb = new StringBuilder();
                        for (int k = 1; k < singles.size(); k++) {
                            if (sb.length() > 0) sb.append("\n");
                            sb.append(singles.get(k));
                        }
                        if (sb.length() > 0) BACKUPS.put(bvid + ":" + cid, sb.toString());
                    }
                }
            }
            if (hi.url.isEmpty() && hi.videoUrls.isEmpty()) return null;
            return hi;
        } catch (Throwable t) { return null; }
    }

    /** Progressive mp4 (single durl, H.264/AAC, up to 720p). Returns null when unavailable. */
    public static String playUrl(String bvid, long cid) {
        String hit = cachedStream(bvid, cid);
        if (hit != null) return hit;
        try {
            String url = "https://api.bilibili.com/x/player/playurl?bvid=" + bvid + "&cid=" + cid
                    + "&qn=64&fnval=1&fnver=0&fourk=0&platform=html5&high_quality=1";
            // v3.2: playurl and view both want the guest fingerprint cookie (buvid3/buvid4)
            Map<String, String> h = Http.map("User-Agent", UA, "Referer", REFERER);
            String ck = fullCookie();
            if (!ck.isEmpty()) h.put("Cookie", ck);
            Http.Resp r = Http.get(url, h);
            JSONObject d = new JSONObject(r.body);
            if (d.optInt("code", -1) != 0) return null;
            JSONObject data = d.optJSONObject("data");
            JSONArray du = data == null ? null : data.optJSONArray("durl");
            if (du == null || du.length() == 0) return null;
            JSONObject u = du.optJSONObject(0);
            // v5.0: 记住备用线路（backup_url），主线路拉流超时/失败时可立刻换线
            JSONArray bk = u == null ? null : u.optJSONArray("backup_url");
            if (bk != null && bk.length() > 0) {
                StringBuilder sb = new StringBuilder();
                for (int k = 0; k < bk.length(); k++) {
                    String b = bk.optString(k, "");
                    if (b == null || b.isEmpty()) continue;
                    if (sb.length() > 0) sb.append("\n");
                    sb.append(b);
                }
                if (sb.length() > 0) BACKUPS.put(bvid + ":" + cid, sb.toString());
            }
            String main = u == null ? "" : u.optString("url", "");
            // v17.6: 主线路落到 PCDN 节点（*.edge.mountaintoys.cn）时，再问一次 pc 参数拿
            // 它的 backup_url（一般是正规 bilivideo CDN），把那些备用线路一起记住，
            // 播放器超时可以立刻换线。
            if (!main.isEmpty() && isPcdn(main)) {
                try {
                    String up = "https://api.bilibili.com/x/player/playurl?bvid=" + bvid + "&cid=" + cid
                            + "&qn=80&fnval=1&platform=pc";
                    Http.Resp rp = Http.get(up, h);
                    JSONObject dp = new JSONObject(rp.body);
                    JSONObject datap = dp.optInt("code", -1) == 0 ? dp.optJSONObject("data") : null;
                    JSONArray dup = datap == null ? null : datap.optJSONArray("durl");
                    JSONObject op = dup == null || dup.length() == 0 ? null : dup.optJSONObject(0);
                    JSONArray bkp = op == null ? null : op.optJSONArray("backup_url");
                    StringBuilder sb = new StringBuilder();
                    String prev = BACKUPS.get(bvid + ":" + cid);
                    if (prev != null && !prev.isEmpty()) sb.append(prev);
                    if (bkp != null) for (int k = 0; k < bkp.length(); k++) {
                        String x = bkp.optString(k, "");
                        if (x == null || x.isEmpty()) continue;
                        if (sb.length() > 0) sb.append("\n");
                        sb.append(x);
                    }
                    if (sb.length() > 0) BACKUPS.put(bvid + ":" + cid, sb.toString());
                } catch (Throwable ignored) {}
            }
            if (!main.isEmpty()) { storeStream(bvid, cid, main); return main; }
            if (bk != null && bk.length() > 0) { String b = bk.optString(0, ""); if (!b.isEmpty()) { storeStream(bvid, cid, b); return b; } }
        } catch (Throwable ignored) {}
        return null;
    }

    // ---------------- keyword search (v3.2) ----------------
    private static String guestCookie = "";

    /** Guest fingerprint cookie (buvid3/buvid4) handed out by /x/frontend/finger/spi — no login needed. */
    /** v4.8: guest buvid cookie + the login cookie from 我的 → Cookie → B站 (SESSDATA, bili_jct ...). */
    public static synchronized String fullCookie() {
        String g = guestCookie();
        String u = "";
        try { u = com.sanhe.sv.auth.Cookies.header("bv"); } catch (Throwable ignored) {}
        // v4.9: merge into ONE cookie header without duplicate keys (a doubled buvid3 used to trip B站 风控);
        // the login cookie wins over the guest pair, whitespace/control chars are dropped.
        java.util.LinkedHashMap<String, String> kv = new java.util.LinkedHashMap<>();
        putCookiePairs(kv, g);
        putCookiePairs(kv, u);
        if (kv.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (java.util.Map.Entry<String, String> e : kv.entrySet()) {
            if (sb.length() > 0) sb.append("; ");
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    private static void putCookiePairs(java.util.Map<String, String> kv, String header) {
        if (header == null) return;
        for (String part : header.split(";")) {
            String t = part.replaceAll("[\\r\\n\\t]", "").trim();
            int eq = t.indexOf('=');
            if (eq <= 0) continue;
            String k = t.substring(0, eq).trim();
            String v = t.substring(eq + 1).trim();
            if (!k.isEmpty() && !v.isEmpty()) kv.put(k, v);
        }
    }

    /** JSON body or a clear error (B站 answers 412 with an HTML page — never let that look like "no results"). */
    private static JSONObject readJson(String what, Http.Resp r) throws Exception {
        String body = r == null || r.body == null ? "" : r.body;
        String t = body.trim();
        if (!t.startsWith("{")) {
            String snip = t.replaceAll("\\s+", " ");
            if (snip.length() > 140) snip = snip.substring(0, 140);
            String why = r != null && (r.code == 412 || r.code == 403) ? "（HTTP " + r.code + "，被风控）" : "（HTTP " + (r == null ? 0 : r.code) + "）";
            com.sanhe.sv.diag.Diag.error("bili-search", what + " 非JSON响应 " + why + " body=" + snip);
            throw new Exception(what + "失败：B站返回网页而非数据" + why + "，请稍后再试或在 Cookie 里粘贴已登录 B站 Cookie");
        }
        return new JSONObject(t);
    }

    /** Maps a non-zero B站 code to a readable error (and records it for sherror/). */
    private static Exception apiError(String what, int code, String msg) {
        String hint;
        switch (code) {
            case -412: hint = "触发风控 -412，请稍后再试或使用已登录 Cookie"; break;
            case -799: hint = "请求过于频繁 -799，请稍后再试"; break;
            case -509: hint = "请求过于频繁 -509，请稍后再试"; break;
            case -101: hint = "账号未登录 -101"; break;
            case -11000: hint = "被风控拦截 -11000"; break;
            default: hint = "code " + code;
        }
        String m = (msg == null || msg.isEmpty()) ? hint : msg + "（" + hint + "）";
        com.sanhe.sv.diag.Diag.error("bili-search", what + " code=" + code + " msg=" + msg);
        return new Exception(what + "失败：" + m);
    }

    public static synchronized String guestCookie() {
        if (!guestCookie.isEmpty()) return guestCookie;
        // v4.7: buvid3/buvid4 is a device cookie — reuse the cached pair across launches
        String cached = com.sanhe.sv.data.GuestCache.get("bv_guest", "");
        if (!cached.isEmpty()) { guestCookie = cached; return guestCookie; }
        try {
            Http.Resp r = Http.get("https://api.bilibili.com/x/frontend/finger/spi",
                    Http.map("User-Agent", UA, "Referer", REFERER));
            JSONObject d = new JSONObject(r.body);
            JSONObject data = d.optJSONObject("data");
            if (data != null) {
                String b3 = data.optString("b_3", ""), b4 = data.optString("b_4", "");
                if (!b3.isEmpty() || !b4.isEmpty()) guestCookie = "buvid3=" + b3 + "; buvid4=" + b4;
                if (!guestCookie.isEmpty()) com.sanhe.sv.data.GuestCache.put("bv_guest", guestCookie);
            }
        } catch (Throwable ignored) {}
        return guestCookie;
    }

    /** Strips the <em class="keyword">…</em> highlight tags B站 puts around matched words. */
    public static String plain(String s) {
        if (s == null) return "";
        return s.replaceAll("<[^>]+>", "").replace("&quot;", "\"").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&#39;", "'").trim();
    }

    /** v4.9: /x/web-interface/search/type with WBI signature (wts + w_rid); works for video and bili_user. */
    private static String searchUrl(String type, String kw, int page, boolean video) throws Exception {
        java.util.TreeMap<String, String> p = new java.util.TreeMap<>();
        p.put("keyword", kw);
        p.put("page", String.valueOf(Math.max(1, page)));
        p.put("page_size", "20");
        p.put("search_type", type);
        if (video) p.put("order", "totalrank");
        p.put("wts", String.valueOf(System.currentTimeMillis() / 1000));
        return "https://api.bilibili.com/x/web-interface/search/type?" + wbiQuery(p);
    }

    /**
     * One page of B站 web video search: /x/web-interface/search/type?search_type=video.
     * Works as a guest (buvid cookie + UA + Referer is enough, no WBI signature needed).
     * Every card is then resolved to a cid + progressive mp4 url, exactly like the home feed.
     */
    public List<Item> search(String keyword, int page) throws Exception {
        String kw = keyword == null ? "" : keyword.trim();
        if (kw.isEmpty()) return new ArrayList<>();
        Http.Resp r = Http.get(searchUrl("video", kw, page, true), webHeaders());
        JSONObject d = readJson("B站搜索", r);
        int code = d.optInt("code", -1);
        if (code != 0) throw apiError("B站搜索", code, d.optString("message", ""));
        JSONObject data = d.optJSONObject("data");
        JSONArray arr = data == null ? null : data.optJSONArray("result");
        if (arr == null || arr.length() == 0) return new ArrayList<>();

        final List<Item> cards = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String bvid = o.optString("bvid", "");
            if (bvid.isEmpty()) continue;
            Item it = new Item();
            it.platform = "bv";
            it.id = bvid;
            it.title = plain(o.optString("title", ""));
            it.author = plain(o.optString("author", ""));
            it.authorId = "bvmid:" + o.optLong("mid", 0);
            String pic = o.optString("pic", "");
            if (pic.startsWith("//")) pic = "https:" + pic;
            it.coverUrl = pic;
            it.diggCount = o.optLong("like", -1);
            it.commentCount = -1;
            it.extra = String.valueOf(o.optLong("cid", 0));
            cards.add(it);
        }
        if (cards.isEmpty()) return cards;

        List<Future<Boolean>> fs = new ArrayList<>();
        for (int i = 0; i < cards.size(); i++) {
            final Item it = cards.get(i);
            fs.add(POOL.submit(new Callable<Boolean>() {
                @Override public Boolean call() {
                    try {
                        long cid = 0;
                        try { cid = Long.parseLong(it.extra); } catch (Throwable ignored) {}
                        if (cid <= 0) cid = cidOf(it.id);
                        if (cid <= 0) return false;
                        it.extra = String.valueOf(cid);
                        String u = playUrl(it.id, cid);
                        if (u == null || u.isEmpty()) return false;
                        it.playUrl = u;
                        return true;
                    } catch (Throwable t) { return false; }
                }
            }));
        }
        List<Item> out = new ArrayList<>();
        for (int i = 0; i < cards.size(); i++) {
            try { if (Boolean.TRUE.equals(fs.get(i).get(15, TimeUnit.SECONDS))) out.add(cards.get(i)); }
            catch (Throwable ignored) {}
        }
        return out;
    }

    /**
     * v3.3: keyword search that returns the result CARDS only (no per-card play-url resolution,
     * which took several seconds before anything showed up). Each card carries cover / title /
     * author / durationSec / playCount / danmakuCount; the play url is resolved later by
     * resolvePlay() when the viewer actually opens the card.
     */
    public List<Item> searchCards(String keyword, int page) throws Exception {
        String kw = keyword == null ? "" : keyword.trim();
        if (kw.isEmpty()) return new ArrayList<>();
        Http.Resp r = Http.get(searchUrl("video", kw, page, true), webHeaders());
        JSONObject d = readJson("B站搜索", r);
        int code = d.optInt("code", -1);
        if (code != 0) throw apiError("B站搜索", code, d.optString("message", ""));
        JSONObject data = d.optJSONObject("data");
        JSONArray arr = data == null ? null : data.optJSONArray("result");
        List<Item> cards = new ArrayList<>();
        if (arr == null) return cards;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String bvid = o.optString("bvid", "");
            if (bvid.isEmpty()) continue;
            if (o.optInt("is_union_video", 0) == 1) continue;      // 广告/推广位
            Item it = new Item();
            it.platform = "bv";
            it.id = bvid;
            it.title = plain(o.optString("title", ""));
            it.author = plain(o.optString("author", ""));
            it.authorId = "bvmid:" + o.optLong("mid", 0);
            String pic = o.optString("pic", "");
            if (pic.startsWith("//")) pic = "https:" + pic;
            it.coverUrl = pic;
            it.diggCount = o.optLong("like", -1);
            it.commentCount = -1;
            it.extra = String.valueOf(o.optLong("cid", 0));       // usually 0 here; filled in by resolvePlay()
            it.playCount = o.optLong("play", -1);
            it.danmakuCount = o.optLong("video_review", -1);
            it.durationSec = parseDuration(o.optString("duration", ""));
            cards.add(it);
        }
        return cards;
    }

    // ---------------- v4.0: UP主 search + one UP主's videos ----------------

    /** Guest fingerprint header (UA + Referer + buvid cookie). */
    private static java.util.Map<String, String> webHeaders() {
        java.util.Map<String, String> h = Http.map("User-Agent", UA, "Referer", REFERER, "Accept", "application/json");
        String ck = fullCookie();
        if (!ck.isEmpty()) h.put("Cookie", ck);
        return h;
    }

    /**
     * v4.0: B站 user search — /x/web-interface/search/type?search_type=bili_user.
     * Works as a guest; returns name / avatar / fans / video count / signature.
     */
    public List<com.sanhe.sv.model.BiliUser> searchUsers(String keyword, int page) throws Exception {
        String kw = keyword == null ? "" : keyword.trim();
        List<com.sanhe.sv.model.BiliUser> out = new ArrayList<>();
        if (kw.isEmpty()) return out;
        Http.Resp r = Http.get(searchUrl("bili_user", kw, page, false), webHeaders());
        JSONObject d = readJson("B站用户搜索", r);
        int code = d.optInt("code", -1);
        if (code != 0) throw apiError("B站用户搜索", code, d.optString("message", ""));
        com.sanhe.sv.diag.Diag.log("bili-search", "kw=" + kw + " page=" + page + " code=0 numResults=" + (d.optJSONObject("data") == null ? -1 : d.optJSONObject("data").optInt("numResults", -1))
                + " result=" + (d.optJSONObject("data") == null || d.optJSONObject("data").optJSONArray("result") == null ? 0 : d.optJSONObject("data").optJSONArray("result").length()));
        JSONObject data = d.optJSONObject("data");
        JSONArray arr = data == null ? null : data.optJSONArray("result");
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            com.sanhe.sv.model.BiliUser u = new com.sanhe.sv.model.BiliUser();
            u.mid = o.optLong("mid", 0);
            if (u.mid <= 0) continue;
            u.name = plain(o.optString("uname", ""));
            u.sign = plain(o.optString("usign", ""));
            u.fans = o.optLong("fans", -1);
            u.videos = o.optLong("videos", -1);
            String pic = o.optString("upic", "");
            if (pic.startsWith("//")) pic = "https:" + pic;
            if (pic.startsWith("http://")) pic = "https://" + pic.substring(7);
            u.face = pic;
            JSONObject ov = o.optJSONObject("official_verify");
            if (ov != null) u.verify = ov.optString("desc", "");
            if (u.verify == null) u.verify = "";
            out.add(u);
        }
        return out;
    }

    // ---- WBI signing (needed by /x/space/wbi/arc/search) ----
    private static final int[] WBI_MIX = {46,47,18,2,53,8,23,32,15,50,10,31,58,3,45,35,27,43,5,49,33,9,42,19,29,28,14,39,12,38,41,13,37,48,7,16,24,55,40,61,26,17,0,1,60,51,30,4,22,25,54,21,56,59,6,63,57,62,11,36,20,34,44,52};
    private static String wbiMixin = "";

    /** Fetches /x/web-interface/nav once and derives the 32-char mixin key from wbi_img. */
    private static synchronized String wbiMixinKey() {
        if (!wbiMixin.isEmpty()) return wbiMixin;
        try {
            Http.Resp r = Http.get("https://api.bilibili.com/x/web-interface/nav", webHeaders());
            JSONObject d = new JSONObject(r.body).optJSONObject("data");
            JSONObject img = d == null ? null : d.optJSONObject("wbi_img");
            String iu = img == null ? "" : img.optString("img_url", "");
            String su = img == null ? "" : img.optString("sub_url", "");
            String ik = iu.substring(iu.lastIndexOf('/') + 1); ik = ik.substring(0, ik.indexOf('.') > 0 ? ik.indexOf('.') : ik.length());
            String sk = su.substring(su.lastIndexOf('/') + 1); sk = sk.substring(0, sk.indexOf('.') > 0 ? sk.indexOf('.') : sk.length());
            String raw = ik + sk;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < WBI_MIX.length && sb.length() < 32; i++) {
                int idx = WBI_MIX[i];
                if (idx < raw.length()) sb.append(raw.charAt(idx));
            }
            wbiMixin = sb.substring(0, Math.min(32, sb.length()));
        } catch (Throwable ignored) {}
        return wbiMixin;
    }

    private static String md5hex(String s) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] b = md.digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte x : b) sb.append(String.format("%02x", x & 0xff));
            return sb.toString();
        } catch (Throwable t) { return ""; }
    }

    /** Sorted query + w_rid signature (same rule as the web player: sorted params, url-encoded, + mixin key, md5). */
    private static String wbiQuery(java.util.TreeMap<String, String> p) throws Exception {
        StringBuilder q = new StringBuilder();
        for (java.util.Map.Entry<String, String> e : p.entrySet()) {
            if (q.length() > 0) q.append('&');
            q.append(e.getKey()).append('=').append(java.net.URLEncoder.encode(e.getValue(), "UTF-8").replace("+", "%20"));
        }
        String mixin = wbiMixinKey();
        if (mixin.isEmpty()) return q.toString();
        return q + "&w_rid=" + md5hex(q.toString() + mixin);
    }

    /**
     * v4.0: one page (20) of a UP主's videos: /x/space/wbi/arc/search (WBI signed, works as a guest).
     * Returns the same card type as searchCards(); play urls are resolved later by resolvePlay().
     */
    public List<Item> userWorks(long mid, int page) throws Exception {
        List<Item> cards = new ArrayList<>();
        if (mid <= 0) return cards;
        java.util.TreeMap<String, String> p = new java.util.TreeMap<>();
        p.put("mid", String.valueOf(mid));
        p.put("ps", "20");
        p.put("pn", String.valueOf(Math.max(1, page)));
        p.put("order", "pubdate");
        p.put("platform", "web");
        p.put("web_location", "1550101");
        p.put("dm_img_list", "[]");
        p.put("dm_img_str", "V2ViR0wgMS4wIChPcGVuR0wgRVMgMi4wIENocm9taXVtKQ");
        p.put("dm_cover_img_str", "QU5HTEUgKEludGVsLCBJbnRlbChSKSBVSEQgR3JhcGhpY3MgNjMwLCBPcGVuR0wgNC42LjAp");
        p.put("dm_img_inter", "{\"ds\":[],\"wh\":[0,0,0],\"of\":[0,0,0]}");
        p.put("wts", String.valueOf(System.currentTimeMillis() / 1000));
        Http.Resp r = Http.get("https://api.bilibili.com/x/space/wbi/arc/search?" + wbiQuery(p), webHeaders());
        JSONObject d = readJson("B站UP主作品加载", r);
        int code = d.optInt("code", -1);
        if (code != 0) throw apiError("B站UP主作品加载", code, d.optString("message", ""));
        JSONObject data = d.optJSONObject("data");
        JSONObject list = data == null ? null : data.optJSONObject("list");
        JSONArray arr = list == null ? null : list.optJSONArray("vlist");
        if (arr == null) return cards;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String bvid = o.optString("bvid", "");
            if (bvid.isEmpty()) continue;
            Item it = new Item();
            it.platform = "bv";
            it.id = bvid;
            it.title = plain(o.optString("title", ""));
            it.author = plain(o.optString("author", ""));
            it.authorId = "bvmid:" + o.optLong("mid", mid);
            String pic = o.optString("pic", "");
            if (pic.startsWith("//")) pic = "https:" + pic;
            if (pic.startsWith("http://")) pic = "https://" + pic.substring(7);
            it.coverUrl = pic;
            it.diggCount = -1;
            it.commentCount = -1;
            it.extra = "0";
            it.playCount = o.optLong("play", -1);
            it.danmakuCount = o.optLong("video_review", -1);
            it.durationSec = parseDuration(o.optString("length", ""));
            cards.add(it);
        }
        return cards;
    }

    /** "4:57" / "1:02:03" -> seconds. */
    static int parseDuration(String s) {
        if (s == null) return 0;
        int total = 0;
        for (String p : s.trim().split(":")) {
            try { total = total * 60 + Integer.parseInt(p.trim()); } catch (Throwable ignored) { return 0; }
        }
        return total;
    }

    /** v5.0: backup cdn urls (newline separated) remembered for this video's play answer. */
    private static final java.util.concurrent.ConcurrentHashMap<String, String> BACKUPS = new java.util.concurrent.ConcurrentHashMap<>();
    public static String backups(String bvid, long cid) {
        if (bvid == null) return "";
        String b = BACKUPS.get(bvid + ":" + cid);
        return b == null ? "" : b;
    }

    /** v3.3: fills in playUrl (and cid in extra) for one search-result card. True when playable. */
    public static boolean resolvePlay(Item it) {
        if (it == null || it.id == null || it.id.isEmpty()) return false;
        if (it.playUrl != null && !it.playUrl.isEmpty()) return true;
        try {
            long cid = 0;
            try { cid = Long.parseLong(it.extra); } catch (Throwable ignored) {}
            if (cid <= 0) cid = cidOf(it.id);
            if (cid <= 0) return false;
            String u = playUrl(it.id, cid);
            if (u == null || u.isEmpty()) return false;
            it.extra = String.valueOf(cid);
            it.playUrl = u;
            return true;
        } catch (Throwable t) { return false; }
    }

    /** cid of a video from /x/web-interface/view (needed to request its play url). */
    public static long cidOf(String bvid) {
        try {
            // v3.2 fix: /x/web-interface/view answers 412 (anti-crawler) without a buvid cookie, which
            // used to make cidOf() return 0 and every search result drop out. Send the guest cookie.
            Map<String, String> h = Http.map("User-Agent", UA, "Referer", REFERER);
            String ck = fullCookie();
            if (!ck.isEmpty()) h.put("Cookie", ck);
            Http.Resp r = Http.get("https://api.bilibili.com/x/web-interface/view?bvid=" + bvid, h);
            JSONObject d = new JSONObject(r.body);
            if (d.optInt("code", -1) != 0) return 0;
            JSONObject data = d.optJSONObject("data");
            return data == null ? 0 : data.optLong("cid", 0);
        } catch (Throwable t) { return 0; }
    }

    // ---------------- author profile (v6.7) ----------------
    /** B站 UP 主资料：/x/web-interface/card + /x/relation/stat。失败返回 loaded=false，不抛异常。 */
    public com.sanhe.sv.model.AuthorProfile userProfile(long mid) {
        com.sanhe.sv.model.AuthorProfile p = new com.sanhe.sv.model.AuthorProfile();
        p.platform = "bv";
        p.accountLabel = "UID";
        p.accountId = String.valueOf(mid);
        try {
            Http.Resp r = Http.get("https://api.bilibili.com/x/web-interface/card?mid=" + mid + "&photo=true", webHeaders());
            JSONObject d = readJson("B站作者资料", r);
            JSONObject data = d.optJSONObject("data");
            JSONObject c = data == null ? null : data.optJSONObject("card");
            if (c != null) {
                p.nickname = c.optString("name", "");
                p.avatar = c.optString("face", "");
                p.signature = c.optString("sign", "");
                p.followers = c.has("fans") ? c.optLong("fans", -1) : (data.has("follower") ? data.optLong("follower", -1) : -1);
                String sx = c.optString("sex", "");
                p.gender = "男".equals(sx) ? "男" : ("女".equals(sx) ? "女" : "");
                JSONObject off = c.optJSONObject("Official");
                if (off != null) p.verify = off.optString("title", "");
                p.likes = data.has("like_num") ? data.optLong("like_num", -1) : -1;
                p.works = data.has("archive_count") ? data.optLong("archive_count", -1) : -1;
                p.loaded = !p.nickname.isEmpty();
            }
        } catch (Throwable t) {
            com.sanhe.sv.diag.Diag.log("author", "bv card err " + t);
        }
        try {
            Http.Resp r2 = Http.get("https://api.bilibili.com/x/relation/stat?vmid=" + mid, webHeaders());
            JSONObject d2 = new JSONObject(r2.body == null ? "" : r2.body.trim());
            JSONObject data2 = d2.optJSONObject("data");
            if (data2 != null && data2.has("following")) p.following = data2.optLong("following", -1);
        } catch (Throwable ignored) {}
        return p;
    }

}
