package com.sanhe.sv.net;

import com.sanhe.sv.model.Item;

import java.util.List;

/**
 * v3.5: re-acquires a fresh playable link for a clip whose old link expired.
 *
 *  - 抖音 (dy): the play gateway link itself is stable, only the CDN link behind it (remembered after the
 *    redirect) carries the expiry -> forget it and let the gateway hand out a new one.
 *  - 快手 (ks): the signed photoUrl is re-read from the share page (KsApi.refreshUrl).
 *  - B站 (bv): playurl is asked again for the same bvid + cid.
 *  - 直播 (dylive / kslive): the recommend feed is fetched again and the same room id is picked out of it.
 *  - B站直播 (bvlive): resolveUrls again for the room.
 *
 * Blocking; call from a worker thread.
 */
public final class UrlRefresh {
    private UrlRefresh() {}

    public static boolean fresh(Item it) {
        if (it == null) return false;
        String p = it.platform == null ? "" : it.platform;
        try {
            if ("dy".equals(p)) {
                MediaUrls.clearDirect(it);
                return it.playUrl != null && !it.playUrl.isEmpty() && it.playUrl.contains("video_id=");
            }
            if ("ks".equals(p)) {
                String u = new KsApi().refreshUrl(it.id);
                if (u == null || u.isEmpty()) return false;
                MediaUrls.clearDirect(it);
                it.playUrl = u;
                return true;
            }
            if ("bv".equals(p)) {
                long cid = 0;
                try { cid = Long.parseLong(it.extra == null ? "" : it.extra.trim()); } catch (Throwable ignored) {}
                if (cid <= 0) cid = BiliApi.cidOf(it.id);
                if (cid <= 0) return false;
                BiliApi.invalidatePlayUrl(it.id);          // v4.9: force a fresh link, never the expired cached one
                String u = BiliApi.playUrl(it.id, cid);
                // v17.4: 刷新用「带声音的单文件流」（DASH 视频轨单放没声音，下载时才用 DASH 合成）
                try {
                    BiliApi.Hi hi = BiliApi.hiQuality(it.id, cid);
                    if (hi != null && !hi.dash() && hi.url != null && !hi.url.isEmpty()) u = hi.url;
                } catch (Throwable ignored) {}
                if (u == null || u.isEmpty()) return false;
                it.extra = String.valueOf(cid);
                it.playUrl = u;
                return true;
            }
            if ("tx".equals(p)) {
                TxApi.Play pl = TxApi.resolvePlay(TxApi.vidOf(it));
                if (pl == null || pl.url == null || pl.url.isEmpty()) return false;
                MediaUrls.clearDirect(it);
                it.playUrl = pl.url;
                it.previewSec = pl.previewSec;   // v17.0
                return true;
            }
            if ("dylive".equals(p)) {
                List<Item> l = new DouyinLiveApi().feed();
                for (Item x : l) if (x != null && it.id.equals(x.id) && x.playUrl != null && !x.playUrl.isEmpty()) { copyLive(it, x); return true; }
                return false;
            }
            if ("kslive".equals(p)) {
                List<Item> l = new KuaishouLiveApi().feed();
                for (Item x : l) if (x != null && it.id.equals(x.id) && x.playUrl != null && !x.playUrl.isEmpty()) { copyLive(it, x); return true; }
                return false;
            }
            if ("bvlive".equals(p)) {
                String urls = BiliLiveApi.resolveUrls(it);
                if (urls == null || urls.isEmpty()) return false;
                String[] parts = urls.split("\n");
                if (parts.length == 0 || parts[0].trim().isEmpty()) return false;
                it.playUrl = parts[0].trim();
                StringBuilder sb = new StringBuilder();
                for (int k = 1; k < parts.length; k++) {
                    String s = parts[k].trim();
                    if (s.isEmpty()) continue;
                    if (sb.length() > 0) sb.append("\n");
                    sb.append(s);
                }
                it.extra = sb.toString();
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static void copyLive(Item dst, Item src) {
        dst.playUrl = src.playUrl;
        dst.extra = src.extra;
        dst.qualityList = src.qualityList;
        dst.lines = src.lines;
        if (src.badge != null && !src.badge.isEmpty()) dst.badge = src.badge;
        if (src.viewers != null && !src.viewers.isEmpty()) dst.viewers = src.viewers;
        if (src.quality != null && !src.quality.isEmpty()) dst.quality = src.quality;
    }
}
