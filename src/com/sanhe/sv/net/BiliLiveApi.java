package com.sanhe.sv.net;

import com.sanhe.sv.model.Item;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * v3.4 B站直播推荐流（游客）。
 *
 *   1) 列表：GET https://api.live.bilibili.com/xlive/web-interface/v1/index/getList?platform=web
 *        data.room_list[] 是分区模块，每块 list[] 里是房间（roomid / title / uname / face / cover|keyframe / online / area_v2_name）；
 *        data.recommend_room_list[] 另外给几间推荐房。都只需要普通 UA + Referer: https://live.bilibili.com/。
 *   2) 取流：GET https://api.live.bilibili.com/xlive/web-room/v2/index/getRoomPlayInfo?room_id=..&protocol=0,1&format=0,1,2&codec=0,1&qn=10000&platform=web&ptype=8
 *        data.playurl_info.playurl.stream[] → http_stream / flv / avc → url_info[]（host + base_url + extra）。
 *        http_stream 的 flv 直链排前面，http_hls 的 ts 列表作为降级候选写进 Item.extra。
 *   已知限制：安卓 MediaPlayer 能否直接播 FLV 直播流要看机型；播不了的房间由直播 watchdog 提示并跳过，不会编造。
 */
public class BiliLiveApi {
    public static final String PLATFORM = "bvlive";
    private static final String LIST = "https://api.live.bilibili.com/xlive/web-interface/v1/index/getList?platform=web";
    private static final String PLAY = "https://api.live.bilibili.com/xlive/web-room/v2/index/getRoomPlayInfo?protocol=0,1&format=0,1,2&codec=0,1&qn=10000&platform=web&ptype=8&dolby=5&panorama=1&room_id=";
    private static final String REFERER = "https://live.bilibili.com/";

    public List<Item> feed() throws Exception {
        Http.Resp r = Http.get(LIST, Http.map("User-Agent", BiliApi.UA, "Referer", REFERER, "Accept", "application/json, text/plain, */*"));
        if (r.code != 200) throw new Exception("B站直播接口返回 " + r.code);
        List<Item> cand = parseList(r.body);
        if (cand.isEmpty()) throw new Exception("B站直播暂时没有房间");
        if (cand.size() > 10) cand = cand.subList(0, 10);

        // resolve rooms concurrently; keep the list's order so the first card matches the list order
        ExecutorService ex = Executors.newFixedThreadPool(4);
        List<Future<String>> fs = new ArrayList<>();
        for (final Item it : cand) {
            fs.add(ex.submit(new Callable<String>() { @Override public String call() { return resolveUrls(it); } }));
        }
        ex.shutdown();
        long deadline = System.currentTimeMillis() + 6500;
        List<Item> out = new ArrayList<>();
        for (int i = 0; i < cand.size() && out.size() < 6; i++) {
            String urls;
            try { urls = fs.get(i).get(Math.max(50, deadline - System.currentTimeMillis()), TimeUnit.MILLISECONDS); }
            catch (Throwable t) { continue; }
            if (urls == null || urls.isEmpty()) continue;
            String[] parts = urls.split("\n");
            Item it = cand.get(i);
            it.playUrl = parts[0];
            StringBuilder ex2 = new StringBuilder();
            for (int k = 1; k < parts.length; k++) { if (parts[k].trim().isEmpty()) continue; if (ex2.length() > 0) ex2.append("\n"); ex2.append(parts[k].trim()); }
            it.extra = ex2.toString();
            out.add(it);
        }
        try { ex.shutdownNow(); } catch (Throwable ignored) {}
        if (out.isEmpty()) throw new Exception("B站直播暂时拿不到可播的直播流");
        return out;
    }

    /** Candidate rooms from the getList response (list order: modules in order, then recommend list). */
    public static List<Item> parseList(String body) {
        List<Item> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        try {
            JSONObject d = new JSONObject(body).optJSONObject("data");
            if (d == null) return out;
            JSONArray mods = d.optJSONArray("room_list");
            if (mods != null) for (int i = 0; i < mods.length(); i++) {
                JSONObject m = mods.optJSONObject(i);
                JSONArray lst = m == null ? null : m.optJSONArray("list");
                if (lst == null) continue;
                for (int k = 0; k < lst.length(); k++) addRoom(out, seen, lst.optJSONObject(k));
            }
            JSONArray rec = d.optJSONArray("recommend_room_list");
            if (rec != null) for (int k = 0; k < rec.length(); k++) addRoom(out, seen, rec.optJSONObject(k));
        } catch (Throwable ignored) {}
        return out;
    }

    private static void addRoom(List<Item> out, Set<String> seen, JSONObject o) {
        if (o == null) return;
        String id = o.optString("roomid", "");
        if (id.isEmpty() || seen.contains(id)) return;
        JSONObject w = o.optJSONObject("watched_show");
        // skip rooms that are clearly offline / not broadcasting right now (the play API would return nothing anyway)
        String title = o.optString("title", "").trim();
        String uname = o.optString("uname", "").trim();
        if (title.isEmpty() && uname.isEmpty()) return;
        seen.add(id);
        Item it = new Item();
        it.platform = PLATFORM;
        it.id = id;
        it.title = title;
        it.author = uname;
        it.authorId = "";
        it.avatarUrl = o.optString("face", "");
        String cover = o.optString("cover", "");
        if (cover.isEmpty()) cover = o.optString("keyframe", "");
        it.coverUrl = cover;
        long online = o.optLong("online", 0);
        it.viewers = online > 0 ? KuaishouLiveApi.fmt(online) + "人气" : "";
        String area = o.optString("area_v2_name", "");
        it.badge = it.viewers;
        it.topics = "";
        out.add(it);
    }

    /** Resolve one room's playable urls (newline separated, best first); "" when the room is offline / failed. */
    static String resolveUrls(Item it) {
        try {
            Http.Resp r = Http.get(PLAY + it.id, Http.map("User-Agent", BiliApi.UA, "Referer", "https://live.bilibili.com/" + it.id, "Accept", "application/json, text/plain, */*"));
            if (r.code != 200) return "";
            JSONObject d = new JSONObject(r.body).optJSONObject("data");
            JSONObject info = d == null ? null : d.optJSONObject("playurl_info");
            JSONObject pl = info == null ? null : info.optJSONObject("playurl");
            JSONArray streams = pl == null ? null : pl.optJSONArray("stream");
            if (streams == null) return "";
            List<String> flv = new ArrayList<>(), hls = new ArrayList<>(), fmp4 = new ArrayList<>();
            int qn = 0;
            for (int s = 0; s < streams.length(); s++) {
                JSONObject st = streams.optJSONObject(s);
                if (st == null) continue;
                String proto = st.optString("protocol_name", "");
                JSONArray fmts = st.optJSONArray("format");
                if (fmts == null) continue;
                for (int f = 0; f < fmts.length(); f++) {
                    JSONObject fm = fmts.optJSONObject(f);
                    if (fm == null) continue;
                    String fmtName = fm.optString("format_name", "");
                    JSONArray codecs = fm.optJSONArray("codec");
                    if (codecs == null) continue;
                    for (int c = 0; c < codecs.length(); c++) {
                        JSONObject co = codecs.optJSONObject(c);
                        if (co == null || !"avc".equals(co.optString("codec_name", ""))) continue;
                        JSONArray ui = co.optJSONArray("url_info");
                        if (ui == null) continue;
                        String base = co.optString("base_url", "");
                        int cqn = co.optInt("current_qn", 0);
                        for (int u = 0; u < ui.length(); u++) {
                            JSONObject uo = ui.optJSONObject(u);
                            if (uo == null) continue;
                            String url = uo.optString("host", "") + base + uo.optString("extra", "");
                            if (url.isEmpty()) continue;
                            boolean isFlv = "http_stream".equals(proto) && "flv".equals(fmtName);
                            if (isFlv) { if (!flv.contains(url)) flv.add(url); if (qn == 0) qn = cqn; }
                            else if (proto.startsWith("http_hls") && "ts".equals(fmtName)) { if (!hls.contains(url)) hls.add(url); }
                            else if (proto.startsWith("http_hls") && "fmp4".equals(fmtName)) { if (!fmp4.contains(url)) fmp4.add(url); }
                        }
                    }
                }
            }
            // v4.4: FLV stays first choice, but every HLS (ts) link is kept as a real fallback behind it, so a
            // stalling / refused FLV CDN can be swapped for the HLS stream of another host instead of skipping the room.
            List<String> all = new ArrayList<>();
            all.addAll(flv);
            all.addAll(hls);
            all.addAll(fmp4);
            if (all.isEmpty()) return "";
            // v4.4: race every candidate with a tiny Range probe (parallel, <= 800 ms each) and put the quickest-
            // answering host first; anything that did not answer in time keeps its static order behind the winners.
            List<String> fast = probeOrder(all);
            it.quality = qnName(qn > 0 ? qn : 0);
            it.badge = (it.quality.isEmpty() ? "" : it.quality) + (it.viewers.isEmpty() ? "" : (it.quality.isEmpty() ? "" : " · ") + it.viewers);
            if (fast.isEmpty()) fast = all;
            StringBuilder sb = new StringBuilder();
            for (String u : fast) { if (sb.length() > 0) sb.append("\n"); sb.append(u); if (sb.length() > 6000) break; }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * v4.4: probes candidates in parallel (GET with Range bytes=0-0, connect + read timeout 800 ms) and returns
     * them ordered: reachable hosts by time-to-first-byte, then the unreachable / slow ones in their original order.
     */
    static List<String> probeOrder(final List<String> urls) {
        final int n = Math.min(urls.size(), 8);
        final long[] cost = new long[n];
        Thread[] ts = new Thread[n];
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(n);
        for (int i = 0; i < n; i++) {
            final int idx = i;
            final String u = urls.get(i);
            cost[i] = Long.MAX_VALUE;
            Thread t = new Thread(new Runnable() { @Override public void run() {
                java.net.HttpURLConnection c = null;
                try {
                    long t0 = System.nanoTime();
                    c = (java.net.HttpURLConnection) new java.net.URL(u).openConnection();
                    c.setConnectTimeout(800);
                    c.setReadTimeout(800);
                    c.setInstanceFollowRedirects(false);
                    c.setRequestProperty("User-Agent", BiliApi.UA);
                    c.setRequestProperty("Referer", "https://live.bilibili.com/");
                    c.setRequestProperty("Range", "bytes=0-0");
                    int code = c.getResponseCode();
                    if (code == 200 || code == 206) cost[idx] = (System.nanoTime() - t0) / 1000000L;
                } catch (Throwable ignored) {
                } finally {
                    try { if (c != null) c.disconnect(); } catch (Throwable ignored) {}
                    latch.countDown();
                }
            }}, "lvprobe" + i);
            ts[i] = t;
            t.start();
        }
        try { latch.await(1100, java.util.concurrent.TimeUnit.MILLISECONDS); } catch (Throwable ignored) {}
        List<Integer> ok = new ArrayList<>();
        for (int i = 0; i < n; i++) if (cost[i] != Long.MAX_VALUE) ok.add(i);
        final long[] cc = cost;
        java.util.Collections.sort(ok, new java.util.Comparator<Integer>() {
            @Override public int compare(Integer a, Integer b) { return Long.compare(cc[a], cc[b]); }
        });
        List<String> out = new ArrayList<>();
        for (int i : ok) out.add(urls.get(i));
        for (int i = 0; i < urls.size(); i++) if (i >= n || cost[i] == Long.MAX_VALUE) out.add(urls.get(i));
        return out;
    }

    static String qnName(int qn) {
        switch (qn) {
            case 20000: case 10000: return "原画";
            case 400: return "蓝光";
            case 250: return "超清";
            case 150: return "高清";
            case 80: return "流畅";
            default: return qn > 0 ? "直播" : "";
        }
    }
}
