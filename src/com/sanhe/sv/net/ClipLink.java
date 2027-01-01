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
    private static final Pattern P_WB_ID = Pattern.compile("weibo\\.(?:cn|com)/(?:status/|\\d+/)([A-Za-z0-9]+)");
    private static final Pattern P_WB_SHORT = Pattern.compile("https?://t\\.cn/[A-Za-z0-9]+");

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
        m = P_WB_ID.matcher(t);
        if (m.find()) { f.platform = "wb"; f.id = m.group(1); f.url = m.group(); return f; }
        m = P_WB_SHORT.matcher(t);
        if (m.find()) { f.platform = "wb"; f.url = m.group(); return f; }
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
            if (!isVideo && imgs != null) {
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
                    if (it.coverUrl.isEmpty()) it.coverUrl = video.optString("image", "") == null ? "" : video.optString("image", "");
                }
            }
            if (isVideo && it.playUrl.isEmpty()) return null;   // 视频笔记没拿到流就不算成功
            if (isVideo && imgs != null && it.coverUrl.isEmpty() && imgs.length() > 0) {
                // 封面兜底
                JSONObject im0 = imgs.optJSONObject(0);
                if (im0 != null) it.coverUrl = pickXhsImageUrl(im0);
            }
            if (it.playUrl.isEmpty() && it.images.isEmpty()) return null;
            // 纯图文：playUrl 留空，看 images
            if (it.playUrl.isEmpty() && it.coverUrl.isEmpty() && !it.images.isEmpty()) it.coverUrl = it.images.get(0);
            return it;
        } catch (Throwable t) { return null; }
    }

    /** imageList[].infoList[]：优先 H5_DTL（详情页大图），否则取第一张。 */
    private static String pickXhsImageUrl(JSONObject image) {
        try {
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

    /** video.media.stream.{h264,h265,av1}[].masterUrl / master_url / url / backup_urls[]. */
    private static String pickXhsVideoUrl(JSONObject video) {
        try {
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
            String u = BiliApi.playUrl(bvid, cid);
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
            return it;
        } catch (Throwable t) { return null; }
    }

    private static Item resolveWb(String id) {
        try {
            Http.Resp r = Http.get("https://m.weibo.cn/statuses/show?id=" + id,
                Http.map("User-Agent", UA_DESKTOP, "Referer", "https://m.weibo.cn/"));
            if (r.code != 200 || r.body == null) return null;
            JSONObject root = new JSONObject(r.body);
            JSONObject data = root.optJSONObject("data");
            if (data == null) return null;
            JSONObject page = data.optJSONObject("page_info");
            if (page == null) return null;
            JSONObject media = page.optJSONObject("media_info");
            String url = media == null ? "" : media.optString("stream_url_hd", "");
            if (url.isEmpty() && media != null) url = media.optString("stream_url", "");
            if (url.isEmpty()) return null;
            Item it = new Item();
            it.platform = "wb"; it.id = id; it.playUrl = url;
            it.title = data.optString("text", "").replaceAll("<[^>]+>", "");
            JSONObject user = data.optJSONObject("user");
            if (user != null) { it.author = user.optString("screen_name", ""); it.avatarUrl = user.optString("profile_image_url", ""); }
            it.coverUrl = page.optString("page_pic", "");
            return it;
        } catch (Throwable t) { return null; }
    }
}
