package com.sanhe.sv.net;

import com.sanhe.sv.auth.Cookies;
import com.sanhe.sv.model.Item;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * v4.8: 小红书 (xiaohongshu.com) web API, used only when the viewer has signed in through
 * 我的 → Cookie → 小红书 (the cookie jar is read back from the WebView; see auth.Cookies).
 *
 * Reality check (measured 2026-12-30, no cookie):
 *   - edith.xiaohongshu.com/api/sns/web/v1/homefeed without the x-s / x-t headers answers 406 {"code":-1}
 *   - www.xiaohongshu.com/explore without a cookie answers 302 to the login page
 * So this class sends the stored cookie and surfaces exactly what came back instead of pretending:
 * a missing cookie → “需登录”, an expired one (-100) → “登录已过期”, anything else → “签名校验未通过”.
 */
public class XhsApi {
    public static final String PLATFORM = "xhs";
    public static final String UA = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36";
    public static final String REFERER = "https://www.xiaohongshu.com/";
    private static final String ORIGIN = "https://www.xiaohongshu.com";

    public static class XhsError extends Exception {
        public final boolean needLogin;
        public XhsError(String msg, boolean needLogin) { super(msg); this.needLogin = needLogin; }
    }

    private static String cookie() { return Cookies.header(PLATFORM); }

    private static Map<String, String> headers() {
        Map<String, String> h = Http.map(
                "User-Agent", UA,
                "Referer", REFERER,
                "Origin", ORIGIN,
                "Accept", "application/json, text/plain, */*",
                "Content-Type", "application/json;charset=UTF-8");
        String ck = cookie();
        if (!ck.isEmpty()) h.put("Cookie", ck);
        return h;
    }

    /** Throws the right, human-readable reason when the stored login is missing or half-baked. */
    private static void requireLogin() throws XhsError {
        String ck = cookie();
        if (ck.isEmpty()) throw new XhsError("小红书需登录：我的 → Cookie → 小红书 → 去登录", true);
        if (Cookies.loginKeyFoundPublic(PLATFORM, ck) == null)
            throw new XhsError("小红书的 Cookie 不是登录态（游客会话）：请到 我的 → Cookie → 小红书 → 去登录，登录成功后会自动返回", true);
    }

    /** Maps an API error code onto the message shown on the page. */
    private static XhsError errorFor(int code, String msg) {
        String m = msg == null ? "" : msg;
        if (code == -100 || code == -101 || m.contains("登录") || m.toLowerCase().contains("login"))
            return new XhsError("小红书登录已过期，请到 我的→Cookie 重新登录", true);
        if (code == 300013 || code == 300015 || m.toLowerCase().contains("expired"))
            return new XhsError("小红书登录已过期，请到 我的→Cookie 重新登录", true);
        return new XhsError("小红书接口需要签名校验（x-s/x-t），网页版也没抓到视频列表（code " + code + "）", false);
    }

    /**
     * 推荐流。v5.0: 先走网页版自己签名（XhsWebFeed：隐藏 WebView 打开 xiaohongshu.com/explore，页面自己发签好名的
     * homefeed 请求，我们只截它的响应 JSON）；网页版拿不到时才退回直连接口（未签名，通常 code -1）。
     */
    public List<Item> feed() throws Exception {
        requireLogin();
        String web = null;
        try { web = com.sanhe.sv.net.XhsWebFeed.nextFeedJson(16000L); } catch (Throwable t) { web = null; }
        if (web == null && com.sanhe.sv.net.XhsWebFeed.lastWasLoginRedirect()) {
            // v5.1: 页面被跳到登录墙 = cookie 不是登录态（游客/过期）。直连接口在未登录下必然失败，直接如实提示，不再空等。
            throw new XhsError("小红书要求重新登录：当前 Cookie 不是登录态或已过期。请到 我的 → Cookie → 小红书 → 去登录，登录成功会自动返回（不要用游客状态）", true);
        }
        if (web != null && !web.isEmpty()) {
            try {
                List<Item> got = parseText(web, "data", "feeds", true);
                if (got != null && !got.isEmpty()) {
                    com.sanhe.sv.diag.Diag.log("XhsWeb", "feed ok items=" + got.size());
                    return got;
                }
            } catch (Throwable t) { com.sanhe.sv.diag.Diag.log("XhsWeb", "parse failed " + t); }
        }
        com.sanhe.sv.diag.Diag.log("XhsWeb", "web feed empty, trying direct api");
        try {
            return feedDirect();
        } catch (XhsError e) {
            if (web == null) throw new XhsError("小红书网页版没返回视频列表（可能网页要求重新登录或改版了）。可到 我的→Cookie→小红书 重新登录后再试，或点这里重试", false);
            throw e;
        }
    }

    private List<Item> feedDirect() throws Exception {
        JSONObject body = new JSONObject();
        body.put("cursor_score", "");
        body.put("num", 20);
        body.put("refresh_type", 3);
        body.put("note_index", 0);
        body.put("unread_begin_note_id", "");
        body.put("unread_end_note_id", "");
        body.put("unread_note_count", 0);
        body.put("category", "homefeed_recommend");
        body.put("search_key", "");
        body.put("need_num", 10);
        JSONArray fmt = new JSONArray();
        fmt.put("jpg"); fmt.put("webp"); fmt.put("avif");
        body.put("image_formats", fmt);
        body.put("need_filter_image", false);
        Http.Resp r = Http.post("https://edith.xiaohongshu.com/api/sns/web/v1/homefeed", headers(), body.toString());
        return parseNotes(r, "data", "feeds", true);
    }

    /** 搜索：POST /api/sns/web/v1/search/notes */
    public List<Item> search(String keyword, int page) throws Exception {
        requireLogin();
        JSONObject body = new JSONObject();
        body.put("keyword", keyword == null ? "" : keyword);
        body.put("page", Math.max(1, page));
        body.put("page_size", 20);
        body.put("search_id", "");
        body.put("sort", "general");
        body.put("note_type", 0);
        Http.Resp r = Http.post("https://edith.xiaohongshu.com/api/sns/web/v1/search/notes", headers(), body.toString());
        return parseNotes(r, "data", "items", false);
    }

    private List<Item> parseNotes(Http.Resp r, String dataKey, String listKey, boolean feed) throws Exception {
        String text = r == null || r.body == null ? "" : r.body;
        if (text.trim().isEmpty())
            throw new XhsError("小红书没有返回数据（HTTP " + (r == null ? 0 : r.code) + "），可能是签名校验或风控", false);
        try {
            return parseText(text, dataKey, listKey, feed);
        } catch (org.json.JSONException e) {
            // 406 / 302 bodies are sometimes empty or HTML
            throw new XhsError("小红书接口被拒绝（HTTP " + (r == null ? 0 : r.code) + "），需要签名校验（x-s/x-t）", false);
        }
    }

    /** Parses one JSON body (either a direct API answer or a captured web-response). */
    public static List<Item> parseText(String text, String dataKey, String listKey, boolean feed) throws Exception {
        JSONObject d = new JSONObject(text);
        int code = d.optInt("code", d.optBoolean("success", false) ? 0 : -1);
        if (code != 0) throw errorFor(code, d.optString("msg", d.optString("message", "")));
        JSONObject data = d.optJSONObject(dataKey);
        JSONArray arr = data == null ? null : data.optJSONArray(listKey);
        List<Item> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            Item it = toItem(o, feed);
            if (it != null) out.add(it);
        }
        return out;
    }

    private static Item toItem(JSONObject o, boolean feed) {
        try {
            JSONObject card = o.optJSONObject("note_card");
            if (card == null) card = o;
            String id = o.optString("id", card.optString("note_id", ""));
            if (id.isEmpty()) return null;
            Item it = new Item();
            it.platform = PLATFORM;
            it.id = id;
            it.title = card.optString("display_title", card.optString("title", ""));
            it.xsecToken = o.optString("xsec_token", "");
            JSONObject user = card.optJSONObject("user");
            if (user != null) {
                it.author = user.optString("nickname", user.optString("nick_name", ""));
                it.authorId = user.optString("user_id", "");
                it.avatarUrl = user.optString("avatar", "");
            }
            JSONObject cover = card.optJSONObject("cover");
            if (cover != null) {
                String c = cover.optString("url_default", "");
                if (c.isEmpty()) c = cover.optString("url_pre", "");
                if (c.isEmpty()) c = cover.optString("url", "");
                it.coverUrl = c;
            }
            // video stream (only video notes are playable in the swipe feed)
            String play = "";
            JSONObject video = card.optJSONObject("video");
            if (video != null) {
                JSONObject media = video.optJSONObject("media");
                JSONObject stream = media == null ? null : media.optJSONObject("stream");
                if (stream != null) {
                    JSONArray h264 = stream.optJSONArray("h264");
                    if (h264 == null) h264 = stream.optJSONArray("h265");
                    if (h264 != null && h264.length() > 0) {
                        JSONObject v0 = h264.optJSONObject(0);
                        if (v0 != null) {
                            play = v0.optString("master_url", "");
                            if (play.isEmpty()) {
                                JSONArray bk = v0.optJSONArray("backup_urls");
                                if (bk != null && bk.length() > 0) play = bk.optString(0, "");
                            }
                        }
                    }
                }
            }
            if (play.isEmpty()) return null;      // image notes carry no video
            it.playUrl = play;
            return it;
        } catch (Throwable t) { return null; }
    }
}
