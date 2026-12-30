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

    /** Remembers the resolved (post-redirect) media url for this clip, in memory only. */
    public static void rememberDirect(Item it, String url) {
        if (it == null || url == null || !(url.startsWith("http://") || url.startsWith("https://"))) return;
        if (it.playUrl != null && url.equals(it.playUrl)) return;
        String k = it.platform + ":" + it.id;
        if (it.id == null || it.id.isEmpty()) return;
        if (direct.size() > 40) direct.clear();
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
        if (it == null || !"dy".equals(it.platform) || it.playUrl == null || !it.playUrl.contains("/aweme/v1/play/")) return c;
        if (c.size() < 2) return c;
        String vid = DouyinApi.queryParam(it.playUrl, "video_id");
        if (vid.isEmpty()) return c;
        List<String> out = new ArrayList<>();
        String fast = DouyinApi.playUrl(vid, "720p");
        if (!out.contains(fast)) out.add(fast);
        for (String u : c) if (!out.contains(u)) out.add(u);
        return out;
    }
}
