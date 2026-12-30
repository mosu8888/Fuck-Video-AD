package com.sanhe.sv.net;

import com.sanhe.sv.model.Item;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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

    private static final ExecutorService POOL = Executors.newFixedThreadPool(4, new java.util.concurrent.ThreadFactory() {
        @Override public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "bili-play");
            t.setDaemon(true);
            return t;
        }
    });

    private int fresh = 0;

    /** One recommendation batch: 12 cards, each resolved to a progressive mp4 url. */
    public List<Item> feed() throws Exception {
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

    /** Progressive mp4 (single durl, H.264/AAC, up to 720p). Returns null when unavailable. */
    public static String playUrl(String bvid, long cid) {
        try {
            String url = "https://api.bilibili.com/x/player/playurl?bvid=" + bvid + "&cid=" + cid
                    + "&qn=64&fnval=1&fnver=0&fourk=0&platform=html5&high_quality=1";
            // v3.2: playurl and view both want the guest fingerprint cookie (buvid3/buvid4)
            Map<String, String> h = Http.map("User-Agent", UA, "Referer", REFERER);
            String ck = guestCookie();
            if (!ck.isEmpty()) h.put("Cookie", ck);
            Http.Resp r = Http.get(url, h);
            JSONObject d = new JSONObject(r.body);
            if (d.optInt("code", -1) != 0) return null;
            JSONObject data = d.optJSONObject("data");
            JSONArray du = data == null ? null : data.optJSONArray("durl");
            if (du == null || du.length() == 0) return null;
            JSONObject u = du.optJSONObject(0);
            String main = u == null ? "" : u.optString("url", "");
            if (!main.isEmpty()) return main;
            JSONArray bk = u == null ? null : u.optJSONArray("backup_url");
            if (bk != null && bk.length() > 0) return bk.optString(0, "");
        } catch (Throwable ignored) {}
        return null;
    }

    // ---------------- keyword search (v3.2) ----------------
    private static String guestCookie = "";

    /** Guest fingerprint cookie (buvid3/buvid4) handed out by /x/frontend/finger/spi — no login needed. */
    public static synchronized String guestCookie() {
        if (!guestCookie.isEmpty()) return guestCookie;
        try {
            Http.Resp r = Http.get("https://api.bilibili.com/x/frontend/finger/spi",
                    Http.map("User-Agent", UA, "Referer", REFERER));
            JSONObject d = new JSONObject(r.body);
            JSONObject data = d.optJSONObject("data");
            if (data != null) {
                String b3 = data.optString("b_3", ""), b4 = data.optString("b_4", "");
                if (!b3.isEmpty() || !b4.isEmpty()) guestCookie = "buvid3=" + b3 + "; buvid4=" + b4;
            }
        } catch (Throwable ignored) {}
        return guestCookie;
    }

    /** Strips the <em class="keyword">…</em> highlight tags B站 puts around matched words. */
    public static String plain(String s) {
        if (s == null) return "";
        return s.replaceAll("<[^>]+>", "").replace("&quot;", "\"").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&#39;", "'").trim();
    }

    /**
     * One page of B站 web video search: /x/web-interface/search/type?search_type=video.
     * Works as a guest (buvid cookie + UA + Referer is enough, no WBI signature needed).
     * Every card is then resolved to a cid + progressive mp4 url, exactly like the home feed.
     */
    public List<Item> search(String keyword, int page) throws Exception {
        String kw = keyword == null ? "" : keyword.trim();
        if (kw.isEmpty()) return new ArrayList<>();
        String url = "https://api.bilibili.com/x/web-interface/search/type?search_type=video&keyword="
                + java.net.URLEncoder.encode(kw, "UTF-8") + "&page=" + Math.max(1, page) + "&page_size=20&order=totalrank";
        java.util.Map<String, String> h = Http.map("User-Agent", UA, "Referer", REFERER, "Accept", "application/json");
        String ck = guestCookie();
        if (!ck.isEmpty()) h.put("Cookie", ck);
        Http.Resp r = Http.get(url, h);
        JSONObject d = new JSONObject(r.body);
        int code = d.optInt("code", -1);
        if (code != 0) {
            String msg = d.optString("message", "");
            throw new Exception("B站搜索失败：" + (msg.isEmpty() ? ("code " + code) : msg));
        }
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
        String url = "https://api.bilibili.com/x/web-interface/search/type?search_type=video&keyword="
                + java.net.URLEncoder.encode(kw, "UTF-8") + "&page=" + Math.max(1, page) + "&page_size=20&order=totalrank";
        java.util.Map<String, String> h = Http.map("User-Agent", UA, "Referer", REFERER, "Accept", "application/json");
        String ck = guestCookie();
        if (!ck.isEmpty()) h.put("Cookie", ck);
        Http.Resp r = Http.get(url, h);
        JSONObject d = new JSONObject(r.body);
        int code = d.optInt("code", -1);
        if (code != 0) {
            String msg = d.optString("message", "");
            throw new Exception("B站搜索失败：" + (msg.isEmpty() ? ("code " + code) : msg));
        }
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

    /** "4:57" / "1:02:03" -> seconds. */
    static int parseDuration(String s) {
        if (s == null) return 0;
        int total = 0;
        for (String p : s.trim().split(":")) {
            try { total = total * 60 + Integer.parseInt(p.trim()); } catch (Throwable ignored) { return 0; }
        }
        return total;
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
            String ck = guestCookie();
            if (!ck.isEmpty()) h.put("Cookie", ck);
            Http.Resp r = Http.get("https://api.bilibili.com/x/web-interface/view?bvid=" + bvid, h);
            JSONObject d = new JSONObject(r.body);
            if (d.optInt("code", -1) != 0) return 0;
            JSONObject data = d.optJSONObject("data");
            return data == null ? 0 : data.optLong("cid", 0);
        } catch (Throwable t) { return 0; }
    }
}
