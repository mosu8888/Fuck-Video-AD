package com.sanhe.sv.data;

import android.content.Context;
import android.content.SharedPreferences;

import com.sanhe.sv.model.Item;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Local-only storage: cookies, liked list, local taste (liked / disliked authors & topics). */
public class Store {
    private static Store inst;
    private final SharedPreferences sp;
    // v2.5: global "already watched" ids per platform (抖音 aweme_id / 快手 photo_id, plus a url fingerprint),
    // kept in their own prefs file so they survive restarts and are never uploaded anywhere
    private final SharedPreferences wsp;
    private final Map<String, LinkedHashSet<String>> watchedMem = new HashMap<>();
    private static final int WATCHED_CAP = 4000;   // per platform; oldest ids roll off beyond this

    private Store(Context c) {
        Context app = c.getApplicationContext();
        appCtx = app;
        sp = app.getSharedPreferences("sv_store", Context.MODE_PRIVATE);
        wsp = app.getSharedPreferences("sv_watched", Context.MODE_PRIVATE);
    }

    public static synchronized Store get(Context c) {
        if (inst == null) inst = new Store(c);
        return inst;
    }
    public static Store get() { return inst; }

    /** v5.0: application context kept for helpers that have no Context at hand (e.g. 小红书网页抓取). */
    private static Context appCtx;
    public static Context appContext() { return appCtx; }

    // ---------- cookies ----------
    public synchronized String cookie(String platform) { return sp.getString("cookie_" + platform, ""); }
    public synchronized void setCookie(String platform, String value) { sp.edit().putString("cookie_" + platform, value == null ? "" : value.trim()).apply(); }
    // v4.8: bookkeeping for the WebView login (shown on the settings page + the sherror cookie dump)
    public synchronized void setCookieMeta(String platform, String fileName, long timeMs, int count, boolean loggedIn) {
        sp.edit().putString("cookie_file_" + platform, fileName == null ? "" : fileName)
                .putLong("cookie_time_" + platform, timeMs)
                .putInt("cookie_count_" + platform, count)
                .putBoolean("cookie_logged_" + platform, loggedIn).apply();
    }
    public synchronized void clearCookieMeta(String platform) {
        sp.edit().remove("cookie_file_" + platform).remove("cookie_time_" + platform)
                .remove("cookie_count_" + platform).remove("cookie_logged_" + platform).apply();
    }
    public synchronized String cookieFile(String platform) { return sp.getString("cookie_file_" + platform, ""); }
    public synchronized long cookieTime(String platform) { return sp.getLong("cookie_time_" + platform, 0L); }
    public synchronized int cookieCount(String platform) { return sp.getInt("cookie_count_" + platform, 0); }

    // ---------- liked list ----------
    private synchronized JSONArray likedArray() {
        try { return new JSONArray(sp.getString("liked", "[]")); } catch (Exception e) { return new JSONArray(); }
    }
    private synchronized void saveLiked(JSONArray a) { sp.edit().putString("liked", a.toString()).apply(); }

    public synchronized List<Item> likedList() {
        List<Item> out = new ArrayList<>();
        JSONArray a = likedArray();
        for (int i = 0; i < a.length(); i++) { JSONObject o = a.optJSONObject(i); if (o != null) out.add(Item.fromJson(o)); }
        return out;
    }

    public synchronized boolean isLiked(String key) {
        JSONArray a = likedArray();
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o != null && key.equals(o.optString("key"))) return true;
        }
        return false;
    }

    // ---------- v5.3: 冷启动快启缓存（本机，仅记住「上次真正出画面」的那条：视频信息 + 当时的播放地址） ----------
    /** 出首帧时记下这条视频和实际起播用的地址；下次冷启动先拿它直接起播，不用等列表接口。 */
    public synchronized void saveQuickStart(Item it, String url) {
        if (it == null || url == null || !url.startsWith("http") || it.id == null || it.id.isEmpty()) return;
        try {
            JSONObject o = it.toJson();
            o.put("qsUrl", url);
            sp.edit().putString("qs_" + it.platform, o.toString()).putLong("qs_t_" + it.platform, System.currentTimeMillis()).apply();
            try { com.sanhe.sv.diag.Diag.dlog(it.platform, "quickstart", "saved key=" + it.key() + " url=" + com.sanhe.sv.diag.Diag.urlForLog(url)); } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
    }

    /** 取快启缓存；超过 maxAgeMs 或地址里的签名快过期（<60s）就不要了，返回 null。 */
    public synchronized Item quickStart(String platform, long maxAgeMs) {
        String miss = null;
        try {
            String s = sp.getString("qs_" + platform, "");
            if (s == null || s.isEmpty()) { miss = "no cache"; return null; }
            long t = sp.getLong("qs_t_" + platform, 0L);
            long now = System.currentTimeMillis();
            if (t <= 0) { miss = "bad time"; return null; }
            if (now - t > maxAgeMs) { miss = "expired age=" + (now - t) + "ms > " + maxAgeMs + "ms"; return null; }
            if (now < t - 60000L) { miss = "clock skew age=" + (now - t) + "ms"; return null; }
            JSONObject o = new JSONObject(s);
            Item it = Item.fromJson(o);
            String url = o.optString("qsUrl", "");
            if (url.isEmpty() || it.id.isEmpty()) { miss = "empty url/id"; return null; }
            long exp = com.sanhe.sv.net.MediaUrls.expiresAtMs(url);
            if (exp > 0 && exp - now < 60000L) { miss = "url signature about to expire in " + (exp - now) + "ms"; return null; }
            it.playUrl = url;
            try { com.sanhe.sv.diag.Diag.dlog(platform, "quickstart", "HIT key=" + it.key() + " age=" + (now - t) + "ms url=" + com.sanhe.sv.diag.Diag.urlForLog(url) + " urlExpIn=" + (exp > 0 ? (exp - now) + "ms" : "unknown")); } catch (Throwable ignored) {}
            return it;
        } catch (Throwable e) {
            miss = "exception " + e;
            return null;
        } finally {
            if (miss != null) { try { com.sanhe.sv.diag.Diag.dlog(platform, "quickstart", "MISS " + miss); } catch (Throwable ignored) {} }
        }
    }

    public synchronized void clearQuickStart(String platform) {
        sp.edit().remove("qs_" + platform).remove("qs_t_" + platform).apply();
    }

    /** Toggles like. Returns true if the item is liked after the call. */
    public synchronized boolean toggleLike(Item it) {
        JSONArray a = likedArray();
        int found = -1;
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o != null && it.key().equals(o.optString("key"))) { found = i; break; }
        }
        if (found >= 0) {
            JSONArray b = new JSONArray();
            for (int i = 0; i < a.length(); i++) if (i != found) b.put(a.opt(i));
            saveLiked(b);
            adjust("la_" + it.platform, it.author, -1);
            for (String t : it.topicList()) adjust("lt_" + it.platform, t, -1);
            return false;
        }
        // remove from disliked if previously marked
        unDislike(it);
        JSONObject o = it.toJson();
        try { o.put("key", it.key()); o.put("likedAt", System.currentTimeMillis()); } catch (Exception ignored) {}
        JSONArray b = new JSONArray();
        b.put(o);
        for (int i = 0; i < a.length(); i++) b.put(a.opt(i));
        saveLiked(b);
        if (!it.author.isEmpty()) adjust("la_" + it.platform, it.author, 1);
        for (String t : it.topicList()) adjust("lt_" + it.platform, t, 1);
        return true;
    }

    public synchronized void removeLike(String key) {
        JSONArray a = likedArray();
        JSONArray b = new JSONArray();
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null || key.equals(o.optString("key"))) continue;
            b.put(o);
        }
        saveLiked(b);
    }

    // ---------- local taste counters ----------
    private synchronized void adjust(String mapKey, String name, int delta) {
        if (name == null || name.isEmpty()) return;
        JSONObject m;
        try { m = new JSONObject(sp.getString(mapKey, "{}")); } catch (Exception e) { m = new JSONObject(); }
        int v = m.optInt(name, 0) + delta;
        try { if (v <= 0) m.remove(name); else m.put(name, v); sp.edit().putString(mapKey, m.toString()).apply(); } catch (Exception ignored) {}
    }

    private synchronized Map<String, Integer> map(String mapKey) {
        Map<String, Integer> out = new HashMap<>();
        try {
            JSONObject m = new JSONObject(sp.getString(mapKey, "{}"));
            Iterator<String> k = m.keys();
            while (k.hasNext()) { String n = k.next(); out.put(n, m.optInt(n, 0)); }
        } catch (Exception ignored) {}
        return out;
    }

    public synchronized int score(Item it) {
        int s = 0;
        Map<String, Integer> la = map("la_" + it.platform);
        Map<String, Integer> lt = map("lt_" + it.platform);
        Integer a = la.get(it.author);
        if (a != null) s += 3 * Math.min(a, 3);
        for (String t : it.topicList()) {
            Integer x = lt.get(t);
            if (x != null) s += 2 * Math.min(x, 3);
        }
        return s;
    }

    // ---------- dislikes ----------
    public synchronized boolean isDisliked(String key) { return sp.getStringSet("disliked_ids", new HashSet<String>()).contains(key); }

    public synchronized boolean isBlocked(Item it) {
        if (sp.getStringSet("disliked_ids", new HashSet<String>()).contains(it.key())) return true;
        Set<String> au = sp.getStringSet("disliked_authors", new HashSet<String>());
        if (!it.author.isEmpty() && au.contains(it.platform + "\u0001" + it.author)) return true;
        Set<String> tp = sp.getStringSet("disliked_topics", new HashSet<String>());
        for (String t : it.topicList()) if (tp.contains(it.platform + "\u0001" + t)) return true;
        return false;
    }

    public synchronized void markDislike(Item it) {
        Set<String> ids = new HashSet<>(sp.getStringSet("disliked_ids", new HashSet<String>()));
        ids.add(it.key());
        Set<String> au = new HashSet<>(sp.getStringSet("disliked_authors", new HashSet<String>()));
        if (!it.author.isEmpty()) au.add(it.platform + "\u0001" + it.author);
        Set<String> tp = new HashSet<>(sp.getStringSet("disliked_topics", new HashSet<String>()));
        for (String t : it.topicList()) tp.add(it.platform + "\u0001" + t);
        sp.edit().putStringSet("disliked_ids", ids).putStringSet("disliked_authors", au).putStringSet("disliked_topics", tp).apply();
        // remove from liked + taste counters
        JSONArray a = likedArray();
        JSONArray b = new JSONArray();
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) continue;
            if (it.key().equals(o.optString("key"))) {
                adjust("la_" + it.platform, it.author, -1);
                for (String t : it.topicList()) adjust("lt_" + it.platform, t, -1);
                continue;
            }
            b.put(o);
        }
        saveLiked(b);
    }

    private synchronized void unDislike(Item it) {
        Set<String> ids = new HashSet<>(sp.getStringSet("disliked_ids", new HashSet<String>()));
        if (ids.remove(it.key())) sp.edit().putStringSet("disliked_ids", ids).apply();
    }

    public synchronized void clearTaste() {
        sp.edit().remove("liked").remove("disliked_ids").remove("disliked_authors").remove("disliked_topics")
                .remove("la_dy").remove("la_ks").remove("la_xhs").remove("lt_dy").remove("lt_ks").remove("lt_xhs").apply();
    }

    public synchronized int likedCount() { return likedArray().length(); }

    // ---------- watched history (v2.5): 本次/历次刷过的视频，永不再进推荐流 ----------
    private synchronized LinkedHashSet<String> wset(String platform) {
        LinkedHashSet<String> set = watchedMem.get(platform);
        if (set == null) {
            set = new LinkedHashSet<>();
            String raw = wsp.getString(platform, "");
            if (raw.length() > 0) {
                for (String x : raw.split(",")) {
                    if (x.length() > 0) set.add(x);
                }
            }
            watchedMem.put(platform, set);
        }
        return set;
    }

    public synchronized boolean isWatched(String platform, String id) {
        return id != null && id.length() > 0 && wset(platform).contains(id);
    }

    public synchronized void markWatched(String platform, String id) {
        if (id == null || id.length() == 0) return;
        LinkedHashSet<String> set = wset(platform);
        if (!set.add(id)) return;
        while (set.size() > WATCHED_CAP) {
            Iterator<String> it = set.iterator();
            if (!it.hasNext()) break;
            it.next();
            it.remove();
        }
        StringBuilder sb = new StringBuilder();
        for (String x : set) {
            if (sb.length() > 0) sb.append(',');
            sb.append(x);
        }
        wsp.edit().putString(platform, sb.toString()).apply();
    }

    public synchronized int watchedCount(String platform) { return wset(platform).size(); }

    /** v5.1: 后台线程预热 —— 把喜欢列表与各平台的已看集合提前读进内存，免得第一次 bind 时在主线程读盘/拆串。 */
    public synchronized void warm() {
        try { likedArray(); } catch (Throwable ignored) {}
        for (String p : new String[]{"dy", "ks", "bv", "xhs", "wb", "tx", "x", "dylive", "kslive", "bvlive"}) {
            try { wset(p); } catch (Throwable ignored) {}
        }
    }

    public synchronized void clearWatched() {
        watchedMem.clear();
        wsp.edit().clear().apply();
    }
}
