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

    /** v5.0: 房间号 → 拉流地址（60s 短缓存），同一间房再进直播 tab 不用重新请求 getRoomPlayInfo。 */
    private static final java.util.concurrent.ConcurrentHashMap<String, String[]> CACHE = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long CACHE_TTL_MS = 60 * 1000L;

    private static String cachedUrls(String roomId) {
        if (roomId == null) return null;
        String[] v = CACHE.get(roomId);
        if (v == null || v.length < 2) return null;
        try { if (System.currentTimeMillis() - Long.parseLong(v[1]) > CACHE_TTL_MS) { CACHE.remove(roomId); return null; } } catch (Throwable t) { return null; }
        return v[0];
    }

    private static void putCached(String roomId, String urls) {
        if (roomId == null || urls == null || urls.isEmpty()) return;
        CACHE.put(roomId, new String[]{urls, String.valueOf(System.currentTimeMillis())});
        if (CACHE.size() > 120) CACHE.clear();
    }

    public List<Item> feed() throws Exception {
        Http.Resp r = Http.get(LIST, Http.map("User-Agent", BiliApi.UA, "Referer", REFERER, "Accept", "application/json, text/plain, */*"));
        if (r.code != 200) throw new Exception("B站直播接口返回 " + r.code);
        List<Item> cand = parseList(r.body);
        if (cand.isEmpty()) throw new Exception("B站直播暂时没有房间");
        if (cand.size() > 10) cand = cand.subList(0, 10);

        // v5.0: 谁先解析完谁先上 —— 不再按列表顺序死等第一间房。命中缓存的房间立即算完成。
        final java.util.concurrent.ExecutorService pool = Executors.newFixedThreadPool(4);
        final java.util.concurrent.ExecutorCompletionService<String> ecs =
                new java.util.concurrent.ExecutorCompletionService<>(pool);
        final java.util.LinkedHashMap<String, String> got = new java.util.LinkedHashMap<>();
        int submitted = 0;
        for (final Item it : cand) {
            String hit = cachedUrls(it.id);
            if (hit != null) { got.put(it.id, hit); continue; }
            ecs.submit(new Callable<String>() { @Override public String call() {
                String u = resolveUrls(it);
                if (u != null && !u.isEmpty()) putCached(it.id, u);
                return it.id + "\u0001" + (u == null ? "" : u);
            }});
            submitted++;
        }
        long start = System.currentTimeMillis();
        // 目标：凑够 6 间，或者至少等到 1 间 + 600ms（其余在后台继续解析，下次直接命中缓存）；总上限 4s
        final long FIRST_MIN_MS = 600, TOTAL_MS = 4000;
        while (submitted > 0 && got.size() < 6) {
            long elapsed = System.currentTimeMillis() - start;
            long remain = TOTAL_MS - elapsed;
            if (remain <= 0) break;
            long waitMs;
            if (got.size() == 0) waitMs = remain;                 // 一间都还没好：继续等（最多 TOTAL_MS）
            else waitMs = Math.max(0, FIRST_MIN_MS - elapsed);   // 已有房间可用：再等一小会多凑几间
            if (got.size() > 0 && waitMs <= 0) break;
            java.util.concurrent.Future<String> f;
            try { f = ecs.poll(waitMs, TimeUnit.MILLISECONDS); } catch (Throwable t) { break; }
            if (f == null) break;
            submitted--;
            try {
                String v = f.get();
                if (v != null) {
                    int sep = v.indexOf('\u0001');
                    String id = sep > 0 ? v.substring(0, sep) : "", urls = sep > 0 ? v.substring(sep + 1) : "";
                    if (!urls.isEmpty()) got.put(id, urls);
                }
            } catch (Throwable ignored) {}
        }
        try { pool.shutdownNow(); } catch (Throwable ignored) {}

        List<Item> out = new ArrayList<>();
        for (int i = 0; i < cand.size() && out.size() < 6; i++) {
            Item it = cand.get(i);
            String urls = got.get(it.id);
            if (urls == null || urls.isEmpty()) continue;
            String[] parts = urls.split("\n");
            it.playUrl = parts[0];
            StringBuilder ex2 = new StringBuilder();
            for (int k = 1; k < parts.length; k++) { if (parts[k].trim().isEmpty()) continue; if (ex2.length() > 0) ex2.append("\n"); ex2.append(parts[k].trim()); }
            it.extra = ex2.toString();
            out.add(it);
        }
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
            long tReq = android.os.SystemClock.uptimeMillis();
            Http.Resp r = Http.get(PLAY + it.id + (NetState.mobile() ? "&qn=250" : ""), Http.map("User-Agent", BiliApi.UA, "Referer", "https://live.bilibili.com/" + it.id, "Accept", "application/json, text/plain, */*"));
            com.sanhe.sv.diag.Diag.dlog("live", "bvlive", "playurl room=" + it.id + " HTTP " + r.code + " len=" + (r.body == null ? 0 : r.body.length()) + " in " + (android.os.SystemClock.uptimeMillis() - tReq) + "ms");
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
            long tProbe = android.os.SystemClock.uptimeMillis();
            List<String> fast = probeOrder(all);
            try { com.sanhe.sv.diag.Diag.dlog("live", "bvlive", "candidates flv=" + flv.size() + " hls=" + hls.size() + " fmp4=" + fmp4.size() + " probe=" + (android.os.SystemClock.uptimeMillis() - tProbe) + "ms first=" + (fast.isEmpty() ? "-" : com.sanhe.sv.diag.Diag.urlForLog(fast.get(0))) + " qn=" + qn); } catch (Throwable ignored) {}
            it.quality = qnName(qn > 0 ? qn : 0);
            it.badge = (it.quality.isEmpty() ? "" : it.quality) + (it.viewers.isEmpty() ? "" : (it.quality.isEmpty() ? "" : " · ") + it.viewers);
            if (fast.isEmpty()) fast = all;
            // v6.3: B站直播每条 CDN 主机算一条线路（线路一 / 线路二 …），同一条线路内只有当前这一档清晰度
            try {
                java.util.List<Quality.Line> qls = new ArrayList<>();
                String lab = qnName(qn > 0 ? qn : 0);
                if (lab.isEmpty()) lab = "直播";
                for (String u : fast) {
                    Quality.Line ln = Quality.newLine(Quality.cnNum(qls.size()));
                    if (Quality.add(ln, lab, u)) qls.add(ln);
                    if (qls.size() >= 8) break;
                }
                it.lines = Quality.encode(qls);
            } catch (Throwable ignored) {}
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
                    c.setConnectTimeout(600);
                    c.setReadTimeout(600);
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
        try { latch.await(850, java.util.concurrent.TimeUnit.MILLISECONDS); } catch (Throwable ignored) {}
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
