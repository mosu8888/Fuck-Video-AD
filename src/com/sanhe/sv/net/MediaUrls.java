package com.sanhe.sv.net;

import com.sanhe.sv.model.Item;

import java.util.ArrayList;
import java.util.List;

/**
 * Playable urls for one item, best first.
 *
 * Douyin goes through the play gateway; occasionally the gateway answers a quality tier with
 * an empty 200 (no redirect), so after the best tier we line up the lower tiers as fallbacks
 * (1080p -> 720p -> 540p). Kuaishou hands out a direct mp4 url, nothing to fall back to.
 */
public final class MediaUrls {
    private MediaUrls() {}

    // v2.5: final CDN url seen when the prefetcher followed the play gateway's redirect.
    private static final java.util.concurrent.ConcurrentHashMap<String, String> direct = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Set<String> resolving = java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());
    private static final java.util.concurrent.ExecutorService resolvePool = new java.util.concurrent.ThreadPoolExecutor(
            1, 2, 30L, java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.LinkedBlockingQueue<Runnable>(),
            new java.util.concurrent.ThreadFactory() { @Override public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "cdn-pre-resolve"); t.setDaemon(true); return t;
            }});

    /** 提前在后台把 /aweme/v1/play/ 网关跳转解析成 CDN 直链，滑到这条时不再现场等跳转。 */
    public static void preResolveAhead(List<Item> items) {
        if (items == null) return;
        for (final Item it : items) {
            if (it == null || it.id == null || it.id.isEmpty() || it.playUrl == null) continue;
            if (!it.playUrl.contains("/aweme/v1/play/")) continue;
            final String dk = it.platform + ":" + it.id;
            if (direct.containsKey(dk) || !resolving.add(dk)) continue;
            resolvePool.execute(new Runnable() { @Override public void run() {
                java.net.HttpURLConnection c = null;
                try {
                    java.net.HttpURLConnection probe = (java.net.HttpURLConnection) new java.net.URL(it.playUrl).openConnection();
                    c = probe;
                    probe.setInstanceFollowRedirects(false);
                    probe.setConnectTimeout(4000); probe.setReadTimeout(4000);
                    probe.setRequestProperty("User-Agent", DouyinApi.UA);
                    probe.setRequestProperty("Referer", "https://www.douyin.com/");
                    probe.setRequestProperty("Range", "bytes=0-0");
                    int code = probe.getResponseCode();
                    String loc = probe.getHeaderField("Location");
                    if (loc != null && loc.startsWith("/")) {
                        java.net.URL base = new java.net.URL(it.playUrl);
                        loc = base.getProtocol() + "://" + base.getAuthority() + loc;
                    }
                    if (loc != null && loc.startsWith("http")) rememberDirect(it, loc);
                } catch (Throwable ignored) {
                } finally {
                    if (c != null) c.disconnect();
                    resolving.remove(dk);
                }
            }});
        }
    }

    /** Remembers the resolved (post-redirect) media url for this clip, in memory only. */
    public static void rememberDirect(Item it, String url) {
        if (it == null || url == null || !(url.startsWith("http://") || url.startsWith("https://"))) return;
        if (it.playUrl != null && url.equals(it.playUrl)) return;
        String k = it.platform + ":" + it.id;
        if (it.id == null || it.id.isEmpty()) return;
        if (direct.size() > 240) direct.clear();   // v4.7: keep resolved CDN links longer (40 was too quick to forget)
        direct.put(k, url);
    }

    public static List<String> candidates(Item it) {
        List<String> out = new ArrayList<>();
        if (it == null || it.playUrl == null || it.playUrl.isEmpty()) return out;
        // a resolved CDN link already known for this clip opens without the extra redirect round-trip
        try {
            String d = direct.get(it.platform + ":" + it.id);
            if (d != null && d.length() > 20) out.add(d);
        } catch (Throwable ignored) {}
        out.add(it.playUrl);
        if ("dylive".equals(it.platform) || "kslive".equals(it.platform) || "bvlive".equals(it.platform)) {
            // v3.2: the room's other quality tiers, highest first — tried in order when a tier fails
            if (it.extra != null) for (String u : it.extra.split("\n")) {
                u = u.trim();
                if (!u.isEmpty() && !out.contains(u)) out.add(u);
            }
            return out;
        }
        if ("dy".equals(it.platform) && it.playUrl.contains("/aweme/v1/play/") && it.playUrl.contains("video_id=")) {
            String vid = DouyinApi.queryParam(it.playUrl, "video_id");
            String ratio = DouyinApi.queryParam(it.playUrl, "ratio");
            if (vid.isEmpty()) return out;
            String[] lower;
            if ("1080p".equals(ratio)) lower = new String[]{"720p", "540p"};
            else if ("720p".equals(ratio)) lower = new String[]{"540p"};
            else lower = new String[0];
            for (String r : lower) {
                String u = DouyinApi.playUrl(vid, r);
                if (!out.contains(u)) out.add(u);
            }
        }
        if ("xhs".equals(it.platform) && it.extra != null && it.extra.startsWith("http")) {
            if (!out.contains(it.extra.trim())) out.add(it.extra.trim());   // v17.67: 压缩流备选
        }
        if ("bv".equals(it.platform)) {
            // v5.0: B站备用线路（backup_url）排在主线路后面，主线路超时/报错时换线
            try {
                long c = Long.parseLong(it.extra == null ? "" : it.extra.trim());
                for (String b : BiliApi.backups(it.id, c).split("\n")) {
                    b = b.trim();
                    if (!b.isEmpty() && !out.contains(b)) out.add(b);
                }
            } catch (Throwable ignored) {}
            // v17.6: B站移动端调度可能给 PCDN 节点（*.edge.mountaintoys.cn），手机连不上；
            // 正规 bilivideo CDN 统一排到前面，PCDN 兜底。
            try {
                java.util.List<String> good = new java.util.ArrayList<String>();
                java.util.List<String> bad = new java.util.ArrayList<String>();
                for (String u : out) {
                    if (u == null || u.isEmpty()) continue;
                    if (BiliApi.isPcdn(u)) { if (!bad.contains(u)) bad.add(u); }
                    else { if (!good.contains(u)) good.add(u); }
                }
                if (!bad.isEmpty()) {
                    out.clear();
                    out.addAll(good);
                    out.addAll(bad);
                }
            } catch (Throwable ignored) {}
        }
        if ("eikus".equals(it.platform) && it.extra != null) {
            for (String u : it.extra.split("\n")) {
                String s = u.trim();
                if (s.startsWith("http") && !out.contains(s)) out.add(s);
            }
        }
        return out;
    }

    /**
     * v3.3: order used by the PLAYER only. 抖音's 1080p gateway answer is often slow to open
     * (and frequently just re-wraps the same source), so playback starts on 720p for a quicker
     * first frame; the best tier stays right behind it as the fallback if 720p fails.
     * Downloads and the prefetcher keep using candidates() (best first) so saved files stay HD.
     */
    public static List<String> playOrder(Item it) {
        List<String> c = candidates(it);
        // v17.67: 小红书播放先走压缩流（起播快），原片无水印直链兜底；下载仍用 candidates 原片优先
        if (it != null && "xhs".equals(it.platform) && c.size() >= 2) {
            java.util.List<String> r = new ArrayList<>();
            r.add(c.get(c.size() - 1));
            for (int i = 0; i < c.size() - 1; i++) if (!r.contains(c.get(i))) r.add(c.get(i));
            return r;
        }
        if (it == null || !"dy".equals(it.platform) || it.playUrl == null || !it.playUrl.contains("/aweme/v1/play/")) return c;
        if (c.size() < 2) return c;
        // v4.7: a CDN link already resolved for this clip (from the prefetcher / an earlier play) goes first —
        // it opens directly without the extra play-gateway redirect; only without one do we start on 720p.
        try {
            String d = it.id == null ? null : direct.get(it.platform + ":" + it.id);
            if (d != null && d.length() > 20) return c;
        } catch (Throwable ignored) {}
        // v16.2: 优先最清晰档起播，低清只兜底（用户要求，不要先播720p出马赛克）
        return c;
    }

    // ---------------- v3.5: link expiry ----------------

    /** Forgets the post-redirect CDN link of this clip (its signature has expired -> ask the gateway again). */
    public static void clearDirect(Item it) {
        if (it == null || it.id == null) return;
        try { direct.remove(it.platform + ":" + it.id); } catch (Throwable ignored) {}
    }

    private static long paramLong(String url, String key) {
        int i = url.indexOf(key);
        if (i < 0) return 0;
        int s = i + key.length(), e = s;
        while (e < url.length() && url.charAt(e) >= '0' && url.charAt(e) <= '9') e++;
        if (e == s || e - s > 12) return 0;
        try { return Long.parseLong(url.substring(s, e)); } catch (Throwable t) { return 0; }
    }

    private static boolean isHex(char ch) {
        return (ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f') || (ch >= 'A' && ch <= 'F');
    }

    /** Epoch ms at which the signature inside this url expires; 0 when the url carries no readable expiry. */
    public static long expiresAtMs(String url) {
        if (url == null || url.isEmpty()) return 0;
        try {
            long v;
            if (url.contains("auth_key=")) { v = paramLong(url, "auth_key="); if (v > 1500000000L && v < 2500000000L) return v * 1000L; }
            if (url.contains("deadline=")) { v = paramLong(url, "deadline="); if (v > 1500000000L && v < 2500000000L) return v * 1000L; }
            if (url.contains("expires=")) { v = paramLong(url, "expires="); if (v > 1500000000L && v < 2500000000L) return v * 1000L; }
            if (url.contains("expire=")) { v = paramLong(url, "expire="); if (v > 1500000000L && v < 2500000000L) return v * 1000L; }
            if (url.contains("txTime=")) {
                int i = url.indexOf("txTime=") + 7, e = i;
                while (e < url.length() && isHex(url.charAt(e)) && e - i < 8) e++;
                if (e - i == 8) { v = Long.parseLong(url.substring(i, e), 16); if (v > 1500000000L && v < 2500000000L) return v * 1000L; }
            }
            // 抖音 CDN: https://<host>/<request-hex>/<expiry-hex>/video/tos/...
            if (url.contains("douyinvod") || url.contains("douyin")) {
                int p1 = url.indexOf("://");
                int slash = p1 < 0 ? -1 : url.indexOf('/', p1 + 3);
                if (slash > 0) {
                    int s1 = slash + 1, e1 = url.indexOf('/', s1);
                    int s2 = e1 + 1, e2 = e1 < 0 ? -1 : url.indexOf('/', s2);
                    if (e1 - s1 == 8 && e2 - s2 == 8) {
                        long t = Long.parseLong(url.substring(s2, e2), 16);
                        if (t > 1500000000L && t < 2500000000L) return t * 1000L;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    /**
     * v3.5: true when the link we would hand to the player is already expired or expires within the next
     * 60 s (checked before playback / prefetch). Clips we have no expiry for are treated as valid.
     */
    public static boolean isStale(Item it) {
        if (it == null) return false;
        long now = System.currentTimeMillis();
        long exp = 0;
        try {
            String d = it.id == null ? null : direct.get(it.platform + ":" + it.id);
            if (d != null) exp = expiresAtMs(d);
        } catch (Throwable ignored) {}
        if (exp == 0) exp = expiresAtMs(it.playUrl);
        if (exp == 0 && it.extra != null && ("dylive".equals(it.platform) || "kslive".equals(it.platform) || "bvlive".equals(it.platform))) {
            for (String u : it.extra.split("\n")) { long e2 = expiresAtMs(u.trim()); if (e2 > 0) { exp = e2; break; } }
        }
        return exp > 0 && exp - now < 60000L;
    }
}
