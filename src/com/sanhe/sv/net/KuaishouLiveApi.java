package com.sanhe.sv.net;

import com.sanhe.sv.model.Item;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * v3.4 快手直播推荐流（游客）。
 *
 * 接口：GET https://live.kuaishou.com/live_api/liveroom/recommend
 *   - 只要普通浏览器 UA + Referer: https://live.kuaishou.com/ 就返回 data.list[]（约 3 间）：
 *     id / caption / watchingCount / poster / author{id,name,avatar} /
 *     playUrls[].adaptationSet.representation[] {name, qualityType, level, bitrate, url}
 *   - url 都是 FLV 直链（*.pull.yximgs.com/...flv），按 level 从高到低排。
 *   - 已知限制：安卓 MediaPlayer 对 FLV 直播流的支持因机型而异（多数国产 ROM 可播，部分 AOSP 机型不行），
 *     播不了时由 FeedPage 的直播 watchdog 给出「看不了」提示并跳到下一间（不编造数据）。
 */
public class KuaishouLiveApi {
    public static final String PLATFORM = "kslive";
    private static final String URL = "https://live.kuaishou.com/live_api/liveroom/recommend";
    private static final String REFERER = "https://live.kuaishou.com/";

    /** v5.0: 60s 内存缓存（房间号 → 已解析好的拉流地址），来回切直播 tab 时直接秒开。 */
    private static List<Item> cached = null;
    private static long cachedAt = 0;
    private static final long TTL_MS = 60 * 1000L;
    private static boolean cachedMobile = false;

    public List<Item> feed() throws Exception {
        long now = System.currentTimeMillis();
        boolean mob = NetState.mobile();
        if (cached != null && now - cachedAt < TTL_MS && mob == cachedMobile) return cached;
        long t0 = android.os.SystemClock.uptimeMillis();
        Http.Resp r = Http.get(URL, Http.map("User-Agent", KsApi.UA, "Referer", REFERER,
                "Accept", "application/json, text/plain, */*", "Accept-Language", "zh-CN,zh;q=0.9"));
        com.sanhe.sv.diag.Diag.dlog("live", "kslive", "recommend HTTP " + r.code + " len=" + (r.body == null ? 0 : r.body.length()) + " in " + (android.os.SystemClock.uptimeMillis() - t0) + "ms");
        if (r.code != 200) throw new Exception("快手直播接口返回 " + r.code);
        List<Item> out = parse(r.body);
        try {
            com.sanhe.sv.diag.Diag.dlog("live", "kslive", "parsed rooms=" + out.size());
            for (int i = 0; i < out.size(); i++) {
                Item li = out.get(i);
                String[] tiers = li.qualityList == null ? new String[0] : li.qualityList.split("\n");
                com.sanhe.sv.diag.Diag.dlog("live", "kslive", "room#" + i + " id=" + li.id + " tiers=" + (tiers.length == 0 ? li.quality : java.util.Arrays.toString(tiers)) + " host=" + hostOf(li.playUrl));
            }
        } catch (Throwable ignored) {}
        if (out.isEmpty()) throw new Exception("快手直播暂时没有可播的房间");
        cached = out; cachedAt = now; cachedMobile = mob;
        return out;
    }

    public static List<Item> parse(String body) {
        List<Item> out = new ArrayList<>();
        try {
            JSONObject d = new JSONObject(body).optJSONObject("data");
            JSONArray arr = d == null ? null : d.optJSONArray("list");
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String id = o.optString("id", "");
                if (id.isEmpty()) continue;
                // v6.3: 每个 playUrls 项算一条线路（线路一 / 线路二 …）；线路内按档位名去重、高码率在前
                final List<Quality.Line> qls = new ArrayList<>();
                JSONArray pus = o.optJSONArray("playUrls");
                if (pus != null) for (int p = 0; p < pus.length(); p++) {
                    JSONObject pu = pus.optJSONObject(p);
                    JSONObject as = pu == null ? null : pu.optJSONObject("adaptationSet");
                    JSONArray ra = as == null ? null : as.optJSONArray("representation");
                    if (ra == null) continue;
                    final List<String[]> reps = new ArrayList<>();     // {level, name, url}
                    for (int k = 0; k < ra.length(); k++) {
                        JSONObject rep = ra.optJSONObject(k);
                        if (rep == null) continue;
                        String u = rep.optString("url", "");
                        if (u.isEmpty() || !(u.startsWith("http://") || u.startsWith("https://"))) continue;
                        reps.add(new String[]{String.valueOf(rep.optInt("level", 0)), rep.optString("name", ""), u});
                    }
                    if (reps.isEmpty()) continue;
                    // highest level first (FLV direct links)
                    Collections.sort(reps, new Comparator<String[]>() { @Override public int compare(String[] a, String[] b) {
                        return Integer.parseInt(b[0]) - Integer.parseInt(a[0]);
                    }});
                    Quality.Line line = Quality.newLine(Quality.cnNum(qls.size()));
                    for (String[] rp : reps) Quality.add(line, rp[1], rp[2]);
                    if (!line.options.isEmpty()) qls.add(line);
                }
                if (qls.isEmpty()) continue;
                if (qls.size() == 1) qls.get(0).name = "线路一";
                Item it = new Item();
                it.platform = PLATFORM;
                it.id = id;
                it.title = o.optString("caption", "").trim();
                JSONObject au = o.optJSONObject("author");
                it.author = au == null ? "" : au.optString("name", "").trim();
                it.authorId = au == null ? "" : au.optString("id", "");
                it.avatarUrl = au == null ? "" : au.optString("avatar", "");
                it.coverUrl = o.optString("poster", "");
                StringBuilder extra = new StringBuilder(), ql = new StringBuilder();
                boolean firstTier = true;
                StringBuilder lb = new StringBuilder();
                for (int li = 0; li < qls.size(); li++) for (Quality.Option op : qls.get(li).options) {
                    if (firstTier) { it.playUrl = op.url; it.quality = op.label; firstTier = false; }
                    else if (extra.indexOf(op.url) < 0) { if (extra.length() > 0) extra.append('\n'); extra.append(op.url); }
                    if (ql.length() > 0) ql.append('\n');
                    ql.append(op.label);
                }
                it.extra = extra.toString();
                it.qualityList = ql.toString();     // v5.0: 档位名，跟 playUrl + extra 一一对应
                it.lines = Quality.encode(qls);     // v6.3: 线路分组（已去重）
                long w = 0;
                try { w = Long.parseLong(o.optString("watchingCount", "0")); } catch (Throwable ignored) {}
                it.viewers = w > 0 ? fmt(w) + "人在看" : "";
                it.badge = (it.quality.isEmpty() ? "" : it.quality) + (it.viewers.isEmpty() ? "" : (it.quality.isEmpty() ? "" : " · ") + it.viewers);
                out.add(it);
                if (out.size() >= 6) break;
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private static String hostOf(String u) {
        try { return new java.net.URL(u).getHost(); } catch (Throwable t) { return "?"; }
    }

    static String fmt(long n) {
        if (n >= 100000000L) return trim(n / 100000000.0) + "亿";
        if (n >= 10000L) return trim(n / 10000.0) + "万";
        return String.valueOf(n);
    }
    private static String trim(double v) {
        if (v >= 100) return String.valueOf(Math.round(v));
        String s = String.format(java.util.Locale.US, "%.1f", v);
        return s.endsWith(".0") ? s.substring(0, s.length() - 2) : s;
    }
}
