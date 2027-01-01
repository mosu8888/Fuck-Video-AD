package com.sanhe.sv.net;

import com.sanhe.sv.diag.Diag;
import com.sanhe.sv.model.Item;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * v3.5: recognises a shared video link on the clipboard (抖音 / 快手 / B站, including short links and
 * share captions), resolves it to a playable Item. Blocking — call from a worker thread.
 */
public final class ClipLink {
    private ClipLink() {}

    private static android.content.Context appCtx;
    public static void init(android.content.Context ctx) {
        if (ctx != null) appCtx = ctx.getApplicationContext();
    }

    public static final class Found {
        public String platform = "";   // "dy" | "ks" | "bv"
        public String id = "";         // empty when the text only carried a short link
        public String url = "";        // what was matched in the text
    }

    private static final String UA_DESKTOP = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36";
    private static final String UA_IPHONE = "Mozilla/5.0 (iPhone; CPU iPhone OS 16_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/16.0 Mobile/15E148 Safari/604.1";

    private static final Pattern P_DY_ID = Pattern.compile("(?:douyin\\.com|iesdouyin\\.com)/(?:share/)?(?:video|note)/(\\d{8,})");
    private static final Pattern P_DY_MODAL = Pattern.compile("douyin\\.com/[^\\s]*[?&](?:modal_id|vid)=(\\d{8,})");
    private static final Pattern P_DY_SHORT = Pattern.compile("https?://v\\.douyin\\.com/[A-Za-z0-9_\\-]+");
    private static final Pattern P_BV_ID = Pattern.compile("bilibili\\.com/video/(BV[0-9A-Za-z]{10})");
    private static final Pattern P_BV_SHORT = Pattern.compile("https?://b23\\.tv/[0-9A-Za-z]+");
    private static final Pattern P_KS_ID = Pattern.compile("kuaishou\\.com/(?:short-video|fw/photo)/([A-Za-z0-9_\\-]{6,})");
    private static final Pattern P_KS_SHORT = Pattern.compile("https?://(?:v\\.kuaishou\\.com|v\\.m\\.chenzhongtech\\.com)/[A-Za-z0-9_\\-]+");
    // v16.5: 小红书分享链接。短链 xhslink.com/xxx，或长链 discovery/item/<id> / explore/<id>
    // v16.6: 长链必须连 query 一起捕获（xsec_token 在 query 里）；之前 f.url 只有 host+path，token 丢了。
    private static final Pattern P_XHS_ID = Pattern.compile("https?://(?:www\\.)?xiaohongshu\\.com/(?:discovery/item|explore)/([0-9a-f]{24})[^\\s]*");
    private static final Pattern P_XHS_SHORT = Pattern.compile("https?://xhslink\\.com/[A-Za-z0-9_\\-/]+");
    // v17.52: 微信视频号分享链接 weixin.qq.com/sph/<id> 或 channels 预览页 id=
    private static final Pattern P_WX_SPH = Pattern.compile("(?:weixin\\.qq\\.com/sph/|channels\\.weixin\\.qq\\.com/finder-preview/pages/sph\\?id=)([A-Za-z0-9_\\-]{6,})");

    /** Finds the first supported video link in a piece of text; null when there is none. */
    public static Found detect(String text) {
        if (text == null) return null;
        String t = text.trim();
        if (t.isEmpty() || t.length() > 4000) return null;
        Found f = new Found();
        Matcher m = P_DY_ID.matcher(t);
        if (m.find()) { f.platform = "dy"; f.id = m.group(1); f.url = m.group(); return f; }
        m = P_DY_MODAL.matcher(t);
        if (m.find()) { f.platform = "dy"; f.id = m.group(1); f.url = m.group(); return f; }
        m = P_DY_SHORT.matcher(t);
        if (m.find()) { f.platform = "dy"; f.url = m.group(); return f; }
        m = P_BV_ID.matcher(t);
        if (m.find()) { f.platform = "bv"; f.id = m.group(1); f.url = m.group(); return f; }
        m = P_BV_SHORT.matcher(t);
        if (m.find()) { f.platform = "bv"; f.url = m.group(); return f; }
        m = P_KS_ID.matcher(t);
        if (m.find()) { f.platform = "ks"; f.id = m.group(1); f.url = m.group(); return f; }
        m = P_KS_SHORT.matcher(t);
        if (m.find()) { f.platform = "ks"; f.url = m.group(); return f; }
        m = P_XHS_ID.matcher(t);
        if (m.find()) { f.platform = "xhs"; f.id = m.group(1); f.url = m.group(); return f; }
        m = P_XHS_SHORT.matcher(t);
        if (m.find()) { f.platform = "xhs"; f.url = m.group(); return f; }
        m = P_WX_SPH.matcher(t);
        if (m.find()) { f.platform = "wx"; f.id = m.group(1); f.url = "https://weixin.qq.com/sph/" + m.group(1); return f; }
        return null;
    }

    /** Resolves the link to a playable Item, or null when it cannot be opened. */
    public static Item resolve(Found f) {
        if (f == null || f.platform == null || f.platform.isEmpty()) return null;
        try {
            String id = f.id == null ? "" : f.id;
            String fullUrl = f.url == null ? "" : f.url;
            if ("xhs".equals(f.platform)) {
                // v16.6: 小红书必须用 Android UA 展开。桌面 UA 会被 302 到 /login，
                // 而 login 的 redirectPath 里 id/token 是 percent 编码，detect 认不出来 → 之前一直 null。
                if (id.isEmpty() || xhsToken(fullUrl).isEmpty()) {
                    String fin = expand(fullUrl, 5, UA_XHS_ANDROID);
                    Found g = detect(fin);
                    if (g != null && "xhs".equals(g.platform)) {
                        if (g.id != null && !g.id.isEmpty()) id = g.id;
                        if (fin != null && !fin.isEmpty()) fullUrl = fin;
                    }
                }
                if (id.isEmpty()) {
                    Diag.log("Clip", "xhs resolve failed: no note id, url=" + clipUrl(fullUrl));
                    return null;
                }
                Diag.log("Clip", "xhs expand -> idLen=" + id.length() + " hasToken=" + !xhsToken(fullUrl).isEmpty());
                return resolveXhs(fullUrl, id);
            }
            if (id.isEmpty()) {
                String fin = expand(f.url, 4, UA_DESKTOP);
                Found g = detect(fin);
                if (g != null && g.platform.equals(f.platform) && g.id != null && !g.id.isEmpty()) id = g.id;
            }
            if (id.isEmpty()) return null;
            if ("wx".equals(f.platform)) return resolveWx(id);
            if ("dy".equals(f.platform)) return resolveDy(id);
            if ("ks".equals(f.platform)) return resolveKs(id);
            if ("bv".equals(f.platform)) return resolveBv(id);
        } catch (Throwable ignored) {}
        return null;
    }

    /** From a share url, pulls xsec_token=... (kept as-is, still percent-encoded). */
    private static String xhsToken(String url) {
        if (url == null) return "";
        Matcher mt = Pattern.compile("[?&]xsec_token=([^&#]+)").matcher(url);
        return mt.find() ? mt.group(1) : "";
    }

    /** Short loggable form: no token, no query. */
    private static String clipUrl(String url) {
        if (url == null) return "";
        int q = url.indexOf('?');
        String u = q >= 0 ? url.substring(0, q) : url;
        return u.length() > 120 ? u.substring(0, 120) : u;
    }

    /** Follows a short link's redirects; returns the final absolute url (or the original when nothing moved). */
    private static String expand(String url, int hops, String ua) {
        String cur = url;
        for (int i = 0; i < hops; i++) {
            try {
                Http.Resp r = Http.getNoRedirect(cur, Http.map("User-Agent", ua, "Accept", "text/html,application/xhtml+xml,*/*"));
                String next = "";
                if (r.code >= 300 && r.code < 400) {
                    next = r.headers.get("location");
                    if (next == null) next = "";
                } else if (r.code == 200 && r.body != null) {
                    // some short links answer 200 with a JS / meta bounce
                    Matcher mm = Pattern.compile("(?i)fetch\\(\"([^\"]+)\"\\)").matcher(r.body);
                    if (mm.find()) next = mm.group(1);
                }
                next = next == null ? "" : next.trim();
                if (next.isEmpty()) break;
                if (next.startsWith("//")) next = "https:" + next;
                else if (next.startsWith("/")) {
                    try { URL u = new URL(cur); next = u.getProtocol() + "://" + u.getHost() + next; } catch (Throwable ignored) {}
                }
                if (!(next.startsWith("http://") || next.startsWith("https://"))) break;
                if (next.equals(cur)) break;
                cur = next;
            } catch (Throwable t) { break; }
        }
        return cur;
    }

    // ---------------- 小红书 v16.5 ----------------
    // v16.5: 游客态走 Android UA 的“App 分享页”：服务端按 UA 分流，桌面 UA 会 302 去登录，
    // Android UA 直接 200 且 __INITIAL_STATE__ 里带完整 noteData（视频 masterUrl / 图文 imageList）。
    private static final String UA_XHS_ANDROID =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";

    private static Item resolveXhs(String shareUrl, String id) {
        try {
            if (shareUrl == null || shareUrl.isEmpty()) return null;
            // 分享链接里必须带 xsec_token，它是游客查看单条笔记的凭证
            String tok = xhsToken(shareUrl);
            if (tok.isEmpty()) {
                // 短链或长链里没带，再展开一次拿完整 302 目标（必须 Android UA，否则被 302 到 /login）
                String fin = expand(shareUrl, 5, UA_XHS_ANDROID);
                tok = xhsToken(fin);
            }
            Diag.log("Clip", "xhs fetch idLen=" + id.length() + " hasToken=" + !tok.isEmpty() + " url=" + clipUrl(shareUrl));
            String url = "https://www.xiaohongshu.com/discovery/item/" + id;
            if (!tok.isEmpty()) url += "?xsec_token=" + tok + "&xsec_source=app_share&type=video";
            Http.Resp r = Http.get(url, Http.map(
                    "User-Agent", UA_XHS_ANDROID,
                    "Accept", "text/html,application/xhtml+xml,*/*"));
            Diag.log("Clip", "xhs http=" + r.code + " len=" + (r.body == null ? 0 : r.body.length()));
            if (r.code != 200 || r.body == null) return null;
            String body = r.body;
            int at = body.indexOf("__INITIAL_STATE__");
            if (at < 0) { Diag.log("Clip", "xhs no __INITIAL_STATE__"); return null; }
            int s = body.indexOf('{', at);
            if (s < 0) return null;
            String json = braceJson(body, s);
            if (json == null) return null;
            // v16.5: 页面原文是 JS 对象字面量，含 undefined / new Set(...) 等 JSON 不认的写法，先清洗
            json = json.replace(":undefined", ":null").replace(",undefined", ",null").replace("[undefined", "[null");
            json = json.replace("new Set(", "(").replace("new Map(", "(");
            JSONObject root = new JSONObject(json);
            // v16.5: 分享页的 state 顶层是 noteData（不是 note），路径 noteData.data.noteData
            JSONObject note = root.optJSONObject("noteData");
            if (note == null) note = root.optJSONObject("note");
            if (note == null) { Diag.log("Clip", "xhs no noteData key, keys=" + root.length()); return null; }
            JSONObject nd = note.optJSONObject("data");
            if (nd != null) nd = nd.optJSONObject("noteData");
            if (nd == null) { Diag.log("Clip", "xhs no data.noteData"); return null; }
            Item it = parseXhsNote(nd, id);
            if (it == null) {
                Diag.log("Clip", "xhs note parse empty type=" + nd.optString("type", "?")
                        + " imgs=" + (nd.optJSONArray("imageList") == null ? 0 : nd.optJSONArray("imageList").length()));
            } else {
                Diag.log("Clip", "xhs ok type=" + (it.isImageNote() ? "image" : "video")
                        + " imgs=" + (it.images == null ? 0 : it.images.size())
                        + " play=" + (it.playUrl != null && !it.playUrl.isEmpty()));
            }
            return it;
        } catch (Throwable t) {
            Diag.log("Clip", "xhs resolve threw " + t.getClass().getSimpleName() + ": " + t.getMessage());
            return null;
        }
    }

    /** Parses one XHS note object (video or image note) into an Item. */
    private static Item parseXhsNote(JSONObject note, String id) {
        try {
            Item it = new Item();
            it.platform = "xhs";
            it.id = note.optString("noteId", id);
            it.title = note.optString("title", "");
            String desc = note.optString("desc", "");
            if (it.title.isEmpty()) it.title = desc;
            JSONObject user = note.optJSONObject("user");
            if (user != null) {
                it.author = user.optString("nickname", "");
                it.avatarUrl = user.optString("avatar", "");
                it.authorId = user.optString("userId", "");
            }
            JSONObject ii = note.optJSONObject("interactInfo");
            if (ii != null) {
                String lc = ii.optString("likedCount", "");
                if (!lc.isEmpty()) try { it.diggCount = Long.parseLong(lc); } catch (Throwable ignored) {}
                String cc = ii.optString("commentCount", "");
                if (!cc.isEmpty()) try { it.commentCount = Long.parseLong(cc); } catch (Throwable ignored) {}
            }
            it.extra = "android_share";
            it.xsecToken = "";

            String type = note.optString("type", "");
            boolean isVideo = "video".equals(type);
            // 视频笔记的 imageList 是封面帧，不是图文；只有非 video 类型才当图片笔记
            JSONArray imgs = note.optJSONArray("imageList");
            // v17.69: 有些图文笔记 type 标成 video 但 imageList 有多张图（小红书里左右滑看图），
            // 不能只看 type；多图一律按图文处理，单图+视频才是真视频笔记（封面帧）
            if (imgs != null) {
                for (int i = 0; i < imgs.length(); i++) {
                    JSONObject im = imgs.optJSONObject(i);
                    if (im == null) continue;
                    String best = pickXhsImageUrl(im);
                    if (best != null && !best.isEmpty()) it.images.add(best);
                }
            }
            // 视频
            JSONObject video = note.optJSONObject("video");
            if (video != null) {
                String mp4 = pickXhsVideoUrl(video);
                if (mp4 != null && !mp4.isEmpty()) {
                    it.playUrl = mp4;
                    // v17.67: 原片直链起播慢（2.5s 超时被放弃），压缩流作播放首选、原片兜底+下载优先
                    String stream = pickXhsStreamUrl(video);
                    if (stream != null && !stream.isEmpty() && !stream.equals(mp4)) it.extra = stream;
                }
            }
            if (it.images.size() >= 2) it.playUrl = "";   // v17.69: 多图图文，不当视频播
            else if (it.images.size() == 1 && !it.playUrl.isEmpty()) it.images.clear();   // 单图是视频封面帧
            if (isVideo && it.playUrl.isEmpty() && it.images.isEmpty()) return null;   // 视频笔记没拿到流就不算成功
            if (isVideo && imgs != null && it.coverUrl.isEmpty() && imgs.length() > 0) {
                // v16.7: video.image 是个对象（thumbnailFileid），不是 URL，之前 optString 拿到 JSON 串当封面；
                // 封面改用 imageList[0] 的 fileId 拼原图地址（无水印）。
                JSONObject im0 = imgs.optJSONObject(0);
                if (im0 != null) it.coverUrl = pickXhsImageUrl(im0);
            }
            if (it.playUrl.isEmpty() && it.images.isEmpty()) return null;
            // 纯图文：playUrl 留空，看 images
            if (it.playUrl.isEmpty() && it.coverUrl.isEmpty() && !it.images.isEmpty()) it.coverUrl = it.images.get(0);
            return it;
        } catch (Throwable t) { return null; }
    }

    /** imageList[]：v16.7 优先 fileId 拼原始无水印图（sns-img-bd），取不到再退回 infoList 的 H5_DTL。 */
    private static String pickXhsImageUrl(JSONObject image) {
        try {
            // v16.7: H5_DTL 的 !h5_1080jpg 是带「小红书」水印的预览图；fileId 走 sns-img-bd 是原图无水印
            String fid = image.optString("fileId", "");
            if (fid == null) fid = "";
            fid = fid.trim();
            if (!fid.isEmpty()) {
                if (fid.startsWith("http://") || fid.startsWith("https://")) return fid;
                return "https://sns-img-bd.xhscdn.com/" + fid;
            }
            JSONArray list = image.optJSONArray("infoList");
            if (list == null) return image.optString("url", "");
            String first = "";
            for (int i = 0; i < list.length(); i++) {
                JSONObject o = list.optJSONObject(i);
                if (o == null) continue;
                String u = o.optString("url", "");
                if (u.isEmpty()) continue;
                String scene = o.optString("imageScene", "");
                if ("H5_DTL".equals(scene)) return u;
                if (first.isEmpty()) first = u;
            }
            return first;
        } catch (Throwable t) { return ""; }
    }

    /** video：v16.7 优先 consumer.originVideoKey 拼原始无水印视频（sns-video-bd），取不到再退回 stream.masterUrl。 */
    private static String pickXhsVideoUrl(JSONObject video) {
        try {
            // v16.7: stream 的 _259/_537 是带作者水印的分享版（h264 实测上下角都有水印）；
            // originVideoKey 指向上传原片，sns-video-bd 直出 6.4MB 1088x1942 无水印。
            JSONObject consumer = video.optJSONObject("consumer");
            if (consumer == null) {
                JSONObject media0 = video.optJSONObject("media");
                if (media0 != null) consumer = media0.optJSONObject("consumer");
            }
            if (consumer != null) {
                String ok = consumer.optString("originVideoKey", "");
                if (ok == null) ok = "";
                ok = ok.trim();
                if (!ok.isEmpty()) return "https://sns-video-bd.xhscdn.com/" + ok;
            }
            // 本笔记可能是 imageList 里的 video（图文带视频的情况）
            String direct = video.optString("masterUrl", "");
            if (direct != null && !direct.isEmpty()) return direct;
            String direct2 = video.optString("master_url", "");
            if (direct2 != null && !direct2.isEmpty()) return direct2;
            JSONObject media = video.optJSONObject("media");
            if (media == null) media = video;
            JSONObject stream = media.optJSONObject("stream");
            if (stream == null) stream = media;
            for (String codec : new String[]{"h264", "h265", "av1"}) {
                JSONArray arr = stream.optJSONArray(codec);
                if (arr == null || arr.length() == 0) continue;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    for (String k : new String[]{"masterUrl", "master_url", "url", "backup_url", "backupUrl"}) {
                        String u = o.optString(k, "");
                        if (u != null && !u.isEmpty()) return u;
                    }
                    JSONArray bk = o.optJSONArray("backup_urls");
                    if (bk == null) bk = o.optJSONArray("backupUrls");
                    if (bk != null && bk.length() > 0) {
                        String u = bk.optString(0, "");
                        if (u != null && !u.isEmpty()) return u;
                    }
                }
            }
            return "";
        } catch (Throwable t) { return ""; }
    }

    /** v17.67: stream 压缩流（起播快，播放首选）。 */
    private static String pickXhsStreamUrl(JSONObject video) {
        try {
            JSONObject media = video.optJSONObject("media");
            if (media == null) media = video;
            JSONObject stream = media.optJSONObject("stream");
            if (stream == null) stream = media;
            for (String codec : new String[]{"h264", "h265", "av1"}) {
                JSONArray arr = stream.optJSONArray(codec);
                if (arr == null) continue;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    for (String k : new String[]{"masterUrl", "master_url", "url", "backup_url", "backupUrl"}) {
                        String u = o.optString(k, "");
                        if (u != null && !u.isEmpty()) return u;
                    }
                }
            }
            return "";
        } catch (Throwable t) { return ""; }
    }

    // ---------------- 抖音 ----------------

    private static Item resolveDy(String id) {        try {
            Http.Resp r = Http.get("https://www.iesdouyin.com/share/video/" + id + "/",
                    Http.map("User-Agent", UA_IPHONE, "Accept", "text/html,application/xhtml+xml"));
            if (r.code != 200 || r.body == null) return null;
            String body = r.body;
            int at = body.indexOf("_ROUTER_DATA");
            if (at < 0) return null;
            int s = body.indexOf('{', at);
            if (s < 0) return null;
            String json = braceJson(body, s);
            if (json == null) return null;
            JSONObject root = new JSONObject(json);
            JSONObject ld = root.optJSONObject("loaderData");
            if (ld == null) return null;
            JSONObject pg = null;
            JSONObject a = null;
            for (java.util.Iterator<String> ks = ld.keys(); ks.hasNext(); ) {
                JSONObject o = ld.optJSONObject(ks.next());
                if (o == null) continue;
                JSONObject vr = o.optJSONObject("videoInfoRes");
                if (vr == null) continue;
                JSONArray il = vr.optJSONArray("item_list");
                JSONObject first = il == null ? null : il.optJSONObject(0);
                if (first != null) { pg = o; a = first; break; }
            }
            if (a == null) return null;
            Item it = DouyinApi.parseAweme(a);
            if (it == null) return null;
            if (it.id == null || it.id.isEmpty()) it.id = id;
            return it;
        } catch (Throwable t) { return null; }
    }

    /** Balanced { ... } block starting at s (string-literal aware). */
    private static String braceJson(String body, int s) {
        int depth = 0;
        boolean inStr = false;
        for (int i = s; i < body.length(); i++) {
            char ch = body.charAt(i);
            if (inStr) {
                if (ch == '\\') { i++; continue; }
                if (ch == '"') inStr = false;
                continue;
            }
            if (ch == '"') { inStr = true; continue; }
            if (ch == '{') depth++;
            else if (ch == '}') {
                depth--;
                if (depth == 0) return body.substring(s, i + 1);
            }
        }
        return null;
    }

    // ---------------- 快手 ----------------

    private static Item resolveKs(String id) {
        try {
            String url = new KsApi().refreshUrl(id);
            if (url == null || url.isEmpty()) return null;
            Item it = new Item();
            it.platform = "ks";
            it.id = id;
            it.playUrl = url;
            it.title = "";
            it.author = "";
            return it;
        } catch (Throwable t) { return null; }
    }

    // ---------------- B站 ----------------

    private static Item resolveBv(String bvid) {
        try {
            JSONObject data = null;
            java.util.Map<String, String> headers = Http.map("User-Agent", BiliApi.UA, "Referer", BiliApi.REFERER);
            String ck = BiliApi.guestCookie();
            if (ck != null && !ck.isEmpty()) headers.put("Cookie", ck);
            Http.Resp r = Http.get("https://api.bilibili.com/x/web-interface/view?bvid=" + bvid, headers);
            if (r.code == 200 && r.body != null) {
                JSONObject d = new JSONObject(r.body);
                if (d.optInt("code", -1) == 0) data = d.optJSONObject("data");
            }
            if (data == null) return null;
            long cid = data.optLong("cid", 0);
            if (cid <= 0) return null;
            // v17.4: 剪贴板 B站链接 —— 播放走「带声音的单文件流」（最高 720P），
            // 下载时由 Downloader 再取 DASH 1080P 合成；quality 记录能拿到的最高档便于展示
            String u = BiliApi.playUrl(bvid, cid);
            int qHeight = 0;
            try {
                BiliApi.Hi hi = BiliApi.hiQuality(bvid, cid);
                if (hi != null) {
                    qHeight = hi.height;
                    if (!hi.dash() && hi.url != null && !hi.url.isEmpty()) u = hi.url;
                    if (u == null || u.isEmpty()) u = BiliApi.playUrl(bvid, cid);
                }
            } catch (Throwable ignored) {}
            if (u == null || u.isEmpty()) return null;
            Item it = new Item();
            it.platform = "bv";
            it.id = bvid;
            it.title = BiliApi.plain(data.optString("title", ""));
            it.durationSec = data.optInt("duration", 0);
            it.coverUrl = data.optString("pic", "");
            JSONObject owner = data.optJSONObject("owner");
            if (owner != null) {
                it.author = owner.optString("name", "");
                it.avatarUrl = owner.optString("face", "");
                it.authorId = String.valueOf(owner.optLong("mid", 0));
            }
            JSONObject stat = data.optJSONObject("stat");
            if (stat != null) {
                it.diggCount = stat.optLong("like", -1);
                it.commentCount = stat.optLong("reply", -1);
                it.playCount = stat.optLong("view", -1);
            }
            it.extra = String.valueOf(cid);
            it.playUrl = u;
            if (qHeight > 0) it.quality = BiliApi.qnLabel(qHeight);
            return it;
        } catch (Throwable t) { return null; }
    }
    // ---------------- 微信视频号 v17.52 ----------------
    // 链路：元宝 get_parse_result（需元宝 cookie，匿名有时可用，稳定需在设置页登录元宝）
    //   -> playable_url 里的 token/eid -> finder-preview get_feed_info -> finder.video.qq.com 直链。
    // 原画争取：分享预览链路默认只给签名锁定的中等规格（X-snsvideoflag + basedata field1=3）。
    // 逐个探测变体（原链 / 去 flag / 去 flag+改 basedata field1=2 / 只留 token 前参数），
    // 用 Range 请求读总大小并校验 ftyp 头（加密原画头不是 ftyp，直接排除），选体积最大可播的一条。
    private static Item resolveWx(String sphId) {
        try {
            String shareUrl = "https://weixin.qq.com/sph/" + sphId;
            String cookie = com.sanhe.sv.auth.Cookies.header(com.sanhe.sv.auth.Cookies.YB);
            if (cookie == null || cookie.isEmpty()) {
                // 匿名 cookie：先访元宝首页拿 Set-Cookie
                try {
                    Http.Resp home = Http.get("https://yuanbao.tencent.com/",
                            Http.map("User-Agent", UA_DESKTOP));
                    String sc = home.headers.get("set-cookie");
                    if (sc != null) {
                        StringBuilder sb = new StringBuilder();
                        for (String line : sc.split("\n")) {
                            String first = line.split(";", 2)[0].trim();
                            if (first.contains("=")) {
                                if (sb.length() > 0) sb.append("; ");
                                sb.append(first);
                            }
                        }
                        cookie = sb.toString();
                    }
                } catch (Throwable ignored) {}
            }
            JSONObject parseReq = new JSONObject();
            parseReq.put("type", "video_channel_url");
            parseReq.put("url", shareUrl);
            parseReq.put("scene", 1);
            java.util.Map<String, String> ph = Http.map(
                    "User-Agent", UA_DESKTOP,
                    "Content-Type", "application/json",
                    "Origin", "https://yuanbao.tencent.com",
                    "Referer", "https://yuanbao.tencent.com/");
            if (cookie != null && !cookie.isEmpty()) ph.put("Cookie", cookie);
            Http.Resp pr = Http.post("https://yuanbao.tencent.com/api/weixin/get_parse_result", ph, parseReq.toString());
            JSONObject pdata = new JSONObject(pr.body).optJSONObject("data");
            if (pdata == null || pdata.optString("wx_export_id").isEmpty()) {
                Diag.log("Clip", "wx yuanbao parse failed http=" + pr.code
                        + " hasLoginCookie=" + (cookie != null && cookie.contains("hy_token"))
                        + ", try webview");
                // v17.53: 直连匿名 cookie 会被元宝 401；改走隐藏 WebView 页面上下文 fetch，
                // 页面 JS 会自己生成匿名会话（开源工具在浏览器里就是这么过的）。
                pdata = yuanbaoParseViaWebView(shareUrl);
                if (pdata == null || pdata.optString("wx_export_id").isEmpty()) {
                    Diag.log("Clip", "wx webview parse failed too");
                    return null;
                }
                Diag.log("Clip", "wx webview parse ok");
            }
            String playable = pdata.optString("playable_url");
            String token = queryParam(playable, "token");
            String eid = queryParam(playable, "eid");
            if (eid.isEmpty()) eid = pdata.optString("wx_export_id");

            JSONObject feedReq = new JSONObject();
            feedReq.put("baseReq", new JSONObject().put("generalToken", token));
            feedReq.put("exportId", eid);
            Http.Resp fr = Http.post("https://channels.weixin.qq.com/finder-preview/api/feed/get_feed_info",
                    Http.map("User-Agent", UA_DESKTOP,
                            "Content-Type", "application/json",
                            "Origin", "https://channels.weixin.qq.com",
                            "Referer", "https://channels.weixin.qq.com/finder-preview/pages/sph"),
                    feedReq.toString());
            JSONObject fdata = new JSONObject(fr.body).optJSONObject("data");
            JSONObject info = fdata == null ? null : fdata.optJSONObject("feedInfo");
            if (info == null) {
                Diag.log("Clip", "wx feed_info failed http=" + fr.code);
                return null;
            }
            String h264 = optVideoUrl(info, "h264VideoInfo");
            String h265 = optVideoUrl(info, "h265VideoInfo");
            if (h264.isEmpty()) h264 = info.optString("videoUrl");
            String best = pickBestWxUrl(h264, h265);
            if (best == null || best.isEmpty()) {
                Diag.log("Clip", "wx no playable url");
                return null;
            }
            Item it = new Item();
            it.platform = "wx";
            it.id = sphId;
            it.playUrl = best;
            it.title = info.optString("description").trim();
            JSONObject author = fdata.optJSONObject("authorInfo");
            if (author != null) {
                it.author = author.optString("nickname");
                it.avatarUrl = firstNonEmpty(author.optString("headImgUrl"), author.optString("avatar"));
            }
            it.coverUrl = firstNonEmpty(info.optString("coverUrl"),
                    firstNonEmpty(info.optString("thumbUrl"), info.optString("headUrl")));
            Diag.log("Clip", "wx resolve ok");
            return it;
        } catch (Throwable t) {
            Diag.log("Clip", "wx resolve error " + t);
            return null;
        }
    }

    private static String optVideoUrl(JSONObject info, String key) {
        JSONObject node = info.optJSONObject(key);
        return node == null ? "" : node.optString("videoUrl");
    }

    private static String firstNonEmpty(String a, String b) {
        return a != null && !a.isEmpty() ? a : (b == null ? "" : b);
    }

    private static String queryParam(String url, String name) {
        if (url == null) return "";
        Matcher m = Pattern.compile("[?&]" + name + "=([^&]+)").matcher(url);
        if (!m.find()) return "";
        try { return java.net.URLDecoder.decode(m.group(1), "UTF-8"); }
        catch (Throwable t) { return m.group(1); }
    }

    /** 探测所有变体，返回体积最大且 ftyp 头正常（未加密可播）的地址；全失败回退 h264 原链。 */
    private static String pickBestWxUrl(String h264, String h265) {
        java.util.LinkedHashSet<String> variants = new java.util.LinkedHashSet<String>();
        for (String base : new String[]{h264, h265}) {
            if (base == null || base.isEmpty()) continue;
            variants.add(base);
            String noFlag = removeParam(base, "X-snsvideoflag");
            variants.add(noFlag);
            variants.add(patchBasedata(noFlag));
            variants.add(stripAfterToken(base));
        }
        String best = null;
        long bestSize = -1;
        for (String u : variants) {
            long size = probeWxUrl(u);
            Diag.log("Clip", "wx variant size=" + size);
            if (size > bestSize) { bestSize = size; best = u; }
        }
        if (best == null) return h264;
        Diag.log("Clip", "wx best size=" + bestSize);
        return best;
    }

    /** Range 读前 1KB：校验 ftyp，返回总字节数；不可播/加密返回 -1。 */
    private static long probeWxUrl(String url) {
        java.net.HttpURLConnection c = null;
        try {
            c = (java.net.HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(10000);
            c.setRequestProperty("User-Agent", UA_DESKTOP);
            c.setRequestProperty("Referer", "https://channels.weixin.qq.com/");
            c.setRequestProperty("Range", "bytes=0-1023");
            int code = c.getResponseCode();
            if (code != 200 && code != 206) return -1;
            java.io.InputStream is = c.getInputStream();
            byte[] head = new byte[16];
            int got = 0;
            while (got < head.length) {
                int n = is.read(head, got, head.length - got);
                if (n < 0) break;
                got += n;
            }
            is.close();
            if (got < 8 || head[4] != 'f' || head[5] != 't' || head[6] != 'y' || head[7] != 'p') return -1;
            String range = c.getHeaderField("Content-Range");
            if (range != null) {
                int slash = range.lastIndexOf('/');
                if (slash >= 0) {
                    try { return Long.parseLong(range.substring(slash + 1).trim()); }
                    catch (Throwable ignored) {}
                }
            }
            long len = c.getContentLengthLong();
            return len > 0 ? len : 0;
        } catch (Throwable t) {
            return -1;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static String removeParam(String url, String name) {
        return url.replaceAll("([?&])" + Pattern.quote(name) + "=[^&]*&?", "$1")
                  .replaceAll("[?&]$", "");
    }

    /** 只保留 token 及之前的参数（旧抓包经验：截断后可能是更高清档）。 */
    private static String stripAfterToken(String url) {
        Matcher m = Pattern.compile("([?&]token=[^&]+)").matcher(url);
        if (!m.find()) return url;
        return url.substring(0, m.end());
    }

    /** basedata 是 base64url 的 protobuf：field1 varint 3 改 2，保留其余字节。 */
    private static String patchBasedata(String url) {
        try {
            String bd = queryParam(url, "basedata");
            if (bd.isEmpty()) return url;
            byte[] raw = android.util.Base64.decode(bd,
                    android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP);
            if (raw.length < 2 || raw[0] != 0x08) return url;
            if (raw[1] == 2) return url;
            raw[1] = 2;
            String enc = android.util.Base64.encodeToString(raw,
                    android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP | android.util.Base64.NO_PADDING);
            return url.replaceAll("([?&]basedata=)[^&]*", "$1" + Matcher.quoteReplacement(enc));
        } catch (Throwable t) {
            return url;
        }
    }

    /** 隐藏 WebView 打开元宝首页，在页面上下文里 fetch 解析接口；阻塞等待结果（工作线程调用）。 */
    private static JSONObject yuanbaoParseViaWebView(final String shareUrl) {
        if (appCtx == null) return null;
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        final String[] result = new String[1];
        new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                try {
                    final android.webkit.WebView wv = new android.webkit.WebView(appCtx);
                    wv.getSettings().setJavaScriptEnabled(true);
                    wv.getSettings().setDomStorageEnabled(true);
                    wv.getSettings().setUserAgentString(UA_DESKTOP);
                    android.webkit.CookieManager.getInstance().setAcceptCookie(true);
                    android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true);
                    wv.addJavascriptInterface(new Object() {
                        @android.webkit.JavascriptInterface
                        public void onResult(String text) {
                            result[0] = text;
                            latch.countDown();
                            new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
                                @Override public void run() { try { wv.destroy(); } catch (Throwable ignored) {} }
                            });
                        }
                    }, "ShBridge");
                    wv.setWebViewClient(new android.webkit.WebViewClient() {
                        private boolean fired = false;
                        @Override public void onPageFinished(android.webkit.WebView view, String url) {
                            if (fired) return;
                            fired = true;
                            // v17.71: 等页面匿名会话建立后再请求，401 时隔 2.5s 重试一次，并把状态码带回日志
                            String js = "function go(n){"
                                    + "fetch('https://yuanbao.tencent.com/api/weixin/get_parse_result',{method:'POST',credentials:'include',"
                                    + "headers:{'content-type':'application/json'},"
                                    + "body:JSON.stringify({type:'video_channel_url',url:'" + shareUrl + "',scene:1})})"
                                    + ".then(function(r){return r.text().then(function(t){"
                                    + "if(r.status===401&&n<2){setTimeout(function(){go(n+1);},2500);}"
                                    + "else ShBridge.onResult(r.status+'|'+t);});})"
                                    + ".catch(function(e){if(n<2)setTimeout(function(){go(n+1);},2500);else ShBridge.onResult('0|');});}"
                                    + "setTimeout(function(){go(0);},2500);";
                            view.evaluateJavascript(js, null);
                        }
                    });
                    wv.loadUrl("https://yuanbao.tencent.com/");
                } catch (Throwable t) {
                    latch.countDown();
                }
            }
        });
        try {
            if (!latch.await(25, java.util.concurrent.TimeUnit.SECONDS)) return null;
        } catch (Throwable t) { return null; }
        if (result[0] == null || result[0].isEmpty()) { Diag.log("Clip", "wx webview no result"); return null; }
        String body = result[0];
        int bar = body.indexOf('|');
        String code = bar > 0 ? body.substring(0, bar) : "?";
        if (bar >= 0) body = body.substring(bar + 1);
        Diag.log("Clip", "wx webview http=" + code + " len=" + body.length());
        try { return new JSONObject(body).optJSONObject("data"); }
        catch (Throwable t) { return null; }
    }

}
