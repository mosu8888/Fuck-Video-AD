package com.sanhe.sv.net;

import com.sanhe.sv.model.Comment;
import com.sanhe.sv.model.Item;
import com.sanhe.sv.sign.ABogus;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

import java.net.URLEncoder;
import java.util.Map;
import java.util.Random;

/** Douyin web API client (ported from MyDouyin internal/dy). */
public class DouyinApi {
    public static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36";
    public static final String BASE = "device_platform=webapp&aid=6383&channel=channel_pc_web&pc_client_type=1&version_code=190500&version_name=19.5.0&cookie_enabled=true&screen_width=1920&screen_height=1080&browser_language=zh-CN&browser_platform=Win32&browser_name=Chrome&browser_version=130.0.0.0&browser_online=true&engine_name=Blink&engine_version=130.0.0.0&os_name=Windows&os_version=10&cpu_core_num=8&device_memory=8&platform=PC";
    private static final String ALNUM = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final String TOKEN = ALNUM + "=-_";

    private final ABogus signer = new ABogus(UA);
    private final Random rnd = new Random();
    private String userCookie = "";
    private String ttwid = "";
    private String uifid = "";      // v3.7: UIFID_TEMP — ArgusSecurityPlugin wants it on author-post calls
    private String msToken = "";
    private String verifyFp = "";
    private boolean guestLoaded = false;      // v4.7: cached ttwid / UIFID already looked up this run
    private boolean guestFromCache = false;   // v4.7: the current ttwid / UIFID came from the local cache

    public void setCookie(String c) { this.userCookie = c == null ? "" : c.trim(); }

    public synchronized void ensureGuest() {
        // v4.7: ttwid + UIFID are device-registration cookies that stay valid across launches. They used to be
        // fetched again on every cold start (two more round trips before the very first feed request could
        // even leave the phone). Now they are kept locally and reused; a refused request clears them once.
        if (!guestLoaded) {
            guestLoaded = true;
            String t = com.sanhe.sv.data.GuestCache.get("dy_ttwid", "");
            String u = com.sanhe.sv.data.GuestCache.get("dy_uifid", "");
            if (ttwid.isEmpty() && !t.isEmpty()) { ttwid = t; guestFromCache = true; }
            if (uifid.isEmpty() && !u.isEmpty()) { uifid = u; guestFromCache = true; }
            if (guestFromCache) com.sanhe.sv.diag.Diag.boot("dy guest tokens from cache (ttwid=" + !ttwid.isEmpty() + " uifid=" + !uifid.isEmpty() + ")");
        }
        final boolean needT = ttwid.isEmpty();
        final boolean needU = uifid.isEmpty();
        long gt = android.os.SystemClock.uptimeMillis();
        if (needT || needU) {
            // v4.0: ttwid (POST ttwid.bytedance.com) and UIFID (GET live.douyin.com) are independent —
            // run them at the same time so startup waits for one round trip instead of two.
            final String[] got = new String[2];      // [0] ttwid from live.douyin.com, [1] UIFID
            Thread liveT = null;
            if (needU && needT) {
                liveT = new Thread(new Runnable() { @Override public void run() {
                    try {
                        Http.Resp r = Http.get("https://live.douyin.com/?from_nav=1",
                                Http.map("User-Agent", UA, "Range", "bytes=0-2047"));
                        String u = r.cookie("UIFID_TEMP");
                        if (u == null) u = r.cookie("UIFID");
                        if (u != null && !u.isEmpty()) got[1] = u;
                        String t = r.cookie("ttwid");
                        if (t != null && !t.isEmpty()) got[0] = t;
                    } catch (Exception ignored) {}
                }}, "ttwid-uifid");
                liveT.setDaemon(true);
                liveT.start();
            }
            if (needT) {
                try {
                    Http.Resp r = Http.post("https://ttwid.bytedance.com/ttwid/union/register/",
                            Http.map("Content-Type", "application/json"),
                            "{\"region\":\"cn\",\"aid\":1768,\"needFid\":false,\"service\":\"www.ixigua.com\",\"migrate_info\":{\"ticket\":\"\",\"source\":\"node\"},\"cbUrlProtocol\":\"https\",\"union\":true}");
                    String t = r.cookie("ttwid");
                    if (t != null && !t.isEmpty()) ttwid = t;
                } catch (Exception ignored) {}
            }
            if (liveT != null) {
                try { liveT.join(4000); } catch (InterruptedException ignored) {}
                if (uifid.isEmpty() && got[1] != null) uifid = got[1];
                if (ttwid.isEmpty() && got[0] != null) ttwid = got[0];
            }
            // v3.7: /aweme/v1/web/aweme/post/ answers 403 "Blocked by ArgusSecurityPlugin Uifid Not Found"
            // unless the request carries an anonymous UIFID. live.douyin.com hands out ttwid + UIFID_TEMP
            // in Set-Cookie; only the first 2 KB of the page are requested, the cookies arrive on the headers.
            if (needU && liveT == null) {
                try {
                    Http.Resp r = Http.get("https://live.douyin.com/?from_nav=1",
                            Http.map("User-Agent", UA, "Range", "bytes=0-2047"));
                    String u = r.cookie("UIFID_TEMP");
                    if (u == null) u = r.cookie("UIFID");
                    if (u != null && !u.isEmpty()) uifid = u;
                    if (ttwid.isEmpty()) {
                        String t = r.cookie("ttwid");
                        if (t != null) ttwid = t;
                    }
                } catch (Exception ignored) {}
            }
        }
        if (!ttwid.isEmpty()) com.sanhe.sv.data.GuestCache.put("dy_ttwid", ttwid);
        if (!uifid.isEmpty()) com.sanhe.sv.data.GuestCache.put("dy_uifid", uifid);
        if (needT || needU) {
            com.sanhe.sv.diag.Diag.boot("dy guest tokens fetched in " + (android.os.SystemClock.uptimeMillis() - gt) + "ms (ttwid=" + !ttwid.isEmpty() + " uifid=" + !uifid.isEmpty() + ")");
        }
        if (msToken.isEmpty()) msToken = rand(107, TOKEN);
        if (verifyFp.isEmpty()) verifyFp = "verify_" + Long.toString(System.currentTimeMillis(), 36) + "_" + rand(8, ALNUM) + "_" + rand(4, ALNUM) + "_" + rand(4, ALNUM) + "_" + rand(4, ALNUM) + "_" + rand(12, ALNUM);
    }

    /** v4.7: the cached ttwid / UIFID was refused — forget it so the next call registers a fresh pair. */
    public synchronized void invalidateGuest() {
        ttwid = ""; uifid = ""; guestLoaded = false; guestFromCache = false;
        com.sanhe.sv.data.GuestCache.remove("dy_ttwid");
        com.sanhe.sv.data.GuestCache.remove("dy_uifid");
    }

    public String cookieHeader() {
        StringBuilder sb = new StringBuilder();
        if (!ttwid.isEmpty()) sb.append("ttwid=").append(ttwid).append("; ");
        if (!uifid.isEmpty()) sb.append("UIFID_TEMP=").append(uifid).append("; ");
        // v4.8: fall back to the cookie captured by 我的 → Cookie → 抖音 when setCookie() was not called
        String uc = userCookie.isEmpty() ? com.sanhe.sv.auth.Cookies.header("dy") : userCookie;
        if (!uc.isEmpty()) sb.append(uc);
        String s = sb.toString().trim();
        if (s.endsWith(";")) s = s.substring(0, s.length() - 1);
        return s;
    }

    public String get(String path, String extra) throws Exception {
        ensureGuest();
        String q = BASE;
        q += "&verifyFp=" + enc(verifyFp) + "&fp=" + enc(verifyFp);
        if (extra != null && !extra.isEmpty()) q += "&" + extra;
        if (!q.contains("msToken=")) q += "&msToken=" + enc(msToken);
        q += "&a_bogus=" + enc(signer.sign(q, ""));
        long ht = android.os.SystemClock.uptimeMillis();
        Http.Resp r = Http.get("https://www.douyin.com" + path + "?" + q, webHeaders());
        if (path != null && path.contains("/tab/feed")) com.sanhe.sv.diag.Diag.boot("dy feed http " + r.code + " in " + (android.os.SystemClock.uptimeMillis() - ht) + "ms len=" + r.body.length());
        return r.body;
    }

    /** Headers shared by every web call. v3.7: x-tt-argus carries the anonymous UIFID the post endpoint demands. */
    private Map<String, String> webHeaders() {
        Map<String, String> h = Http.map("User-Agent", UA, "Referer", "https://www.douyin.com/", "Cookie", cookieHeader());
        if (!uifid.isEmpty()) h.put("x-tt-argus", "{\"uifid\":\"" + uifid + "\"}");
        return h;
    }

    public String post(String path, String extra, String body) throws Exception {
        ensureGuest();
        String q = BASE;
        q += "&verifyFp=" + enc(verifyFp) + "&fp=" + enc(verifyFp);
        if (extra != null && !extra.isEmpty()) q += "&" + extra;
        if (!q.contains("msToken=")) q += "&msToken=" + enc(msToken);
        q += "&a_bogus=" + enc(signer.sign(q, body));
        Map<String, String> h = webHeaders();
        h.put("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
        Http.Resp r = Http.post("https://www.douyin.com" + path + "?" + q, h, body);
        return r.body;
    }

    private String rand(int n, String chars) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append(chars.charAt(rnd.nextInt(chars.length())));
        return sb.toString();
    }
    private static String enc(String s) throws Exception { return URLEncoder.encode(s, "UTF-8"); }

    private int refreshIndex = 0;

    /** One web tab-feed call returns roughly 2-10 videos. */
    public synchronized List<Item> feed() throws Exception {
        // v4.7: if the request made with the cached ttwid / UIFID is refused, re-register the guest pair once
        // and try again (same behaviour as a cold start had before the cache existed).
        for (int attempt = 0; ; attempt++) {
            boolean canRetry;
            synchronized (this) {
                ensureGuest();
                canRetry = attempt == 0 && guestFromCache;
            }
            String body;
            try {
                body = get("/aweme/v1/web/tab/feed/", "count=10&refresh_index=" + (refreshIndex++ % 6) + "&video_type_select=1&aweme_pc_rec_raw_data=%7B%7D&globalwid=&pull_type=0");
            } catch (Exception e) {
                if (canRetry) { com.sanhe.sv.diag.Diag.log("dy-feed", "cached guest token request failed, re-registering: " + e); invalidateGuest(); continue; }
                throw e;
            }
            JSONObject d = new JSONObject(body);
            JSONArray list = d.optJSONArray("aweme_list");
            if (list == null) {
                if (canRetry) {
                    com.sanhe.sv.diag.Diag.log("dy-feed", "cached guest token refused (status=" + d.optInt("status_code", -1) + "), re-registering");
                    invalidateGuest();
                    continue;
                }
                // v3.7: never show raw status / byte counts to the viewer
                int sc = d.optInt("status_code", -1);
                com.sanhe.sv.diag.Diag.error("dy-feed", "status=" + sc + " len=" + body.length() + " head=" + body.substring(0, Math.min(120, body.length())));
                throw new Exception(sc == 8 ? "抖音要求登录才能继续，稍后再试" : "抖音暂时没有返回视频，稍后再试");
            }
            return parseAwemeList(list);
        }
    }

    /**
     * v5.0: parse a tab/feed JSON body captured from the logged-in web page (DouyinWebFeed).
     * Returns null when the body has no usable aweme list.
     */
    public static List<Item> parseWebBody(String body) {
        try {
            JSONObject d = new JSONObject(body);
            JSONArray list = d.optJSONArray("aweme_list");
            if (list == null || list.length() == 0) return null;
            List<Item> got = parseAwemeList(list);
            return got.isEmpty() ? null : got;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Converts a list of aweme objects; image posts and entries without a playable video are skipped. */
    private static List<Item> parseAwemeList(JSONArray list) {
        List<Item> out = new ArrayList<>();
        if (list == null) return out;
        for (int i = 0; i < list.length(); i++) {
            Item it = parseAweme(list.optJSONObject(i));
            if (it != null) out.add(it);
        }
        return out;
    }

    /** One aweme object -> Item; null for image posts / entries without a playable video. */
    static Item parseAweme(JSONObject a) {
        if (a == null) return null;
        {
            JSONArray images = a.optJSONArray("images");
            if (images != null && images.length() > 0) return null; // skip image posts
            JSONObject v = a.optJSONObject("video");
            if (v == null) return null;
            String direct = firstUrl(v.optJSONObject("play_addr"));
            if (direct.isEmpty()) direct = firstUrl(v.optJSONObject("play_addr_h264"));
            JSONObject pa = v.optJSONObject("play_addr");
            String vid = pa == null ? "" : pa.optString("uri", "");
            if (vid.isEmpty()) {
                JSONObject p264 = v.optJSONObject("play_addr_h264");
                vid = p264 == null ? "" : p264.optString("uri", "");
            }
            if (vid.isEmpty() && direct.isEmpty()) return null;
            Item it = new Item();
            it.platform = "dy";
            it.id = a.optString("aweme_id", "");
            it.title = a.optString("desc", "");
            // The CDN url inside the feed response is rejected (403) when fetched cold;
            // the play gateway issues a fresh signed redirect instead.  The feed's default
            // play_addr is only 540p, but video.bit_rate lists every gear the clip has,
            // so ask the gateway for the best one this clip actually offers
            // (the gateway tops out at 1080p; asking for more just returns the 1080p gear).
            if (!vid.isEmpty()) {
                String ratio = bestRatio(v);
                it.playUrl = playUrl(vid, ratio);
                it.extra = direct;
            } else {
                it.playUrl = direct;
            }
            it.coverUrl = firstUrl(v.optJSONObject("cover"));
            if (it.coverUrl.isEmpty()) it.coverUrl = firstUrl(v.optJSONObject("origin_cover"));
            JSONObject au = a.optJSONObject("author");
            it.author = au == null ? "" : au.optString("nickname", "");
            it.avatarUrl = au == null ? "" : firstUrl(au.optJSONObject("avatar_thumb"));
            if (it.avatarUrl.isEmpty() && au != null) it.avatarUrl = firstUrl(au.optJSONObject("avatar_medium"));
            // v2.5: author identity for the profile page (sec_uid preferred; uid kept as fallback marker)
            if (au != null) {
                String sec = au.optString("sec_uid", "");
                if (!sec.isEmpty()) it.authorId = sec;
                else {
                    String uid = au.optString("uid", "");
                    if (!uid.isEmpty()) it.authorId = "uid:" + uid;
                }
            }
            JSONObject st = a.optJSONObject("statistics");
            if (st != null) { it.diggCount = st.optLong("digg_count", -1); it.commentCount = st.optLong("comment_count", -1); }
            StringBuilder tags = new StringBuilder();
            JSONArray te = a.optJSONArray("text_extra");
            if (te != null) for (int k = 0; k < te.length(); k++) {
                JSONObject t = te.optJSONObject(k);
                String h = t == null ? "" : t.optString("hashtag_name", "");
                if (!h.isEmpty()) { if (tags.length() > 0) tags.append(','); tags.append(h); }
            }
            it.topics = tags.toString();
            it.createTime = a.optLong("create_time", 0);           // v6.7: 作者主页宫格角标
            it.isTop = a.optInt("is_top", 0) == 1;
            return it;
        }
    }

    // ---------------- author profile works (v2.5) ----------------
    public static class PostsResult {
        public List<Item> items = new ArrayList<>();
        public long maxCursor = 0;
        public boolean hasMore = false;
    }

    /**
     * One page of an author's published videos: /aweme/v1/web/aweme/post/ (web, same a_bogus signing as the feed).
     * cursor starts at 0; pass the previous maxCursor for the next page.
     */
    public PostsResult posts(String authorId, long cursor) throws Exception {
        String sec = authorId == null ? "" : authorId;
        if (sec.startsWith("uid:")) throw new Exception("抖音没有给出这位博主的 sec_uid，暂时打不开他的主页");
        if (sec.isEmpty()) throw new Exception("缺少博主信息");
        String extra = "sec_user_id=" + enc(sec) + "&max_cursor=" + cursor
                + "&locate_query=false&show_live_replay_strategy=1&need_time_list=1&time_list_query=0&whale_cut_token=&cut_version=1&count=18&publish_video_strategy_type=2";
        String body = null;
        Exception last = null;
        for (int attempt = 0; attempt < 2 && body == null; attempt++) {   // v3.7: one quiet retry on a network hiccup
            try {
                body = get("/aweme/v1/web/aweme/post/", extra);
            } catch (Exception e) {
                last = e;
                if (attempt == 0) { try { Thread.sleep(600); } catch (InterruptedException ignored) { break; } }
            }
        }
        if (body == null) {
            com.sanhe.sv.diag.Diag.error("dy-posts", "network error: " + last, last);
            throw new Exception("网络不太好，这位博主的主页没打开，点下面重试或返回");
        }
        JSONObject d;
        try { d = new JSONObject(body); } catch (Exception e) {
            com.sanhe.sv.diag.Diag.error("dy-posts", "non-json len=" + body.length() + " head=" + body.substring(0, Math.min(120, body.length())));
            // v3.7: the endpoint sometimes answers a plain-text block page — tell the viewer, not the byte count
            throw new Exception("这位博主的主页暂时被抖音限制了，先返回刷刷别的吧");
        }
        JSONArray list = d.optJSONArray("aweme_list");
        if (list == null) {
            int sc = d.optInt("status_code", -1);
            if (sc == 8) throw new Exception("抖音要求登录才能看这位博主的主页，暂时打不开");
            if (sc == 0) {
                // v3.7: past the last page Douyin answers {"status_code":0} with no list and no has_more -> that is the end
                PostsResult end = new PostsResult();
                end.hasMore = false;
                end.maxCursor = cursor;
                return end;
            }
            com.sanhe.sv.diag.Diag.error("dy-posts", "status=" + sc + " len=" + body.length() + " head=" + body.substring(0, Math.min(120, body.length())));
            throw new Exception("这位博主的主页暂时打不开，点下面重试或返回");
        }
        PostsResult res = new PostsResult();
        res.items = parseAwemeList(list);
        res.maxCursor = d.optLong("max_cursor", 0);
        res.hasMore = d.optInt("has_more", 0) == 1;
        return res;
    }

    // ---------------- author profile (v6.7) ----------------
    /**
     * 抖音网页版用户资料：/aweme/v1/web/user/profile/other/（与作品列表同一套 a_bogus 签名）。
     * 拿不到就抛异常，由界面退回「只有昵称+头像」的精简头部。
     */
    public com.sanhe.sv.model.AuthorProfile userProfile(String secUid) throws Exception {
        com.sanhe.sv.model.AuthorProfile p = new com.sanhe.sv.model.AuthorProfile();
        p.platform = "dy";
        p.accountLabel = "抖音号";
        if (secUid == null || secUid.isEmpty() || secUid.startsWith("uid:")) return p;
        String extra = "sec_user_id=" + enc(secUid) + "&source=channel_pc_web&publish_video_strategy_type=2&with_installed=1&with_relation=1";
        String body = null;
        Exception last = null;
        for (int attempt = 0; attempt < 2 && body == null; attempt++) {
            try { body = get("/aweme/v1/web/user/profile/other/", extra); }
            catch (Exception e) { last = e; if (attempt == 0) { try { Thread.sleep(500); } catch (InterruptedException ignored) { break; } } }
        }
        if (body == null) {
            com.sanhe.sv.diag.Diag.error("dy-user", "network error: " + last, last);
            throw new Exception("作者资料没加载出来");
        }
        JSONObject d = null;
        try { d = new JSONObject(body); } catch (Exception e) { d = null; }
        if (d == null) { com.sanhe.sv.diag.Diag.error("dy-user", "non-json len=" + body.length() + " head=" + body.substring(0, Math.min(120, body.length()))); throw new Exception("作者资料没加载出来"); }
        JSONObject u = d.optJSONObject("user");
        if (u == null) {
            com.sanhe.sv.diag.Diag.error("dy-user", "no user status=" + d.optInt("status_code", -1) + " len=" + body.length());
            throw new Exception("作者资料没加载出来");
        }
        p.nickname = u.optString("nickname", "");
        p.signature = u.optString("signature", "");
        String uid = u.optString("unique_id", "");
        if (uid.isEmpty() || "0".equals(uid)) {
            String sid = u.optString("short_id", "");
            uid = (sid.isEmpty() || "0".equals(sid)) ? u.optString("uid", "") : sid;
        }
        p.accountId = uid;
        p.ipLocation = u.optString("ip_location", "");
        if (p.ipLocation.startsWith("IP")) p.ipLocation = p.ipLocation.substring(2).replace("：", "").replace(":", "").trim();
        int g = u.optInt("gender", 0);
        p.gender = g == 1 ? "男" : (g == 2 ? "女" : "");
        p.age = u.has("age") ? u.optInt("age", -1) : -1;
        p.followers = u.has("follower_count") ? u.optLong("follower_count", -1) : -1;
        p.following = u.has("following_count") ? u.optLong("following_count", -1) : -1;
        p.likes = parseLooseLong(u.opt("total_favorited"));
        p.works = u.has("aweme_count") ? u.optLong("aweme_count", -1) : -1;
        p.likedCount = u.has("favoriting_count") ? u.optLong("favoriting_count", -1) : -1;
        p.avatar = urlOf(u.opt("avatar_larger"));
        if (p.avatar.isEmpty()) p.avatar = urlOf(u.opt("avatar_medium"));
        if (p.avatar.isEmpty()) p.avatar = urlOf(u.opt("avatar_thumb"));
        p.cover = urlOf(u.opt("cover_url"));
        if (p.cover.isEmpty()) p.cover = urlOf(u.opt("cover_and_avatar"));
        String cv = u.optString("custom_verify", "");
        String ev = u.optString("enterprise_verify_reason", "");
        p.verify = !cv.isEmpty() ? cv : ev;
        p.loaded = true;
        return p;
    }

    private static long parseLooseLong(Object o) {
        try {
            if (o == null || o == JSONObject.NULL) return -1;
            if (o instanceof Number) return ((Number) o).longValue();
            String s = String.valueOf(o).trim();
            return s.isEmpty() ? -1 : Long.parseLong(s);
        } catch (Throwable t) { return -1; }
    }

    /** url_list / {url_list:[...]} / 字符串 三种形态都取第一个 http 地址。 */
    static String urlOf(Object o) {
        try {
            if (o == null || o == JSONObject.NULL) return "";
            if (o instanceof String) { String s = (String) o; return s.startsWith("http") ? s : ""; }
            if (o instanceof JSONObject) return urlOf(((JSONObject) o).opt("url_list"));
            if (o instanceof JSONArray) {
                JSONArray a = (JSONArray) o;
                for (int i = 0; i < a.length(); i++) {
                    String s = urlOf(a.opt(i));
                    if (!s.isEmpty()) return s;
                }
            }
        } catch (Throwable t) {}
        return "";
    }

    // ---------------- keyword search (v2.6) ----------------
    public static class SearchResult {
        public List<Item> items = new ArrayList<>();
        public long cursor = 0;
        public boolean hasMore = false;
        public String searchId = "";
        public int statusCode = 0;
        /** Non-empty when the server refused / gave no usable data; shown to the viewer as-is. */
        public String message = "";
        /** True when the refusal is the "login required" wall (status 2483), not a network problem. */
        public boolean loginRequired = false;
    }

    /**
     * One page of Douyin web keyword search: /aweme/v1/web/general/search/single/ (same a_bogus signing as the feed).
     * Video cards sit in data[].aweme_info and are converted with the very same parser as the tab feed,
     * so play url / 1080p gear / author / counts behave exactly like the home stream.
     * offset starts at 0; pass the previous cursor for the next page.
     */
    public SearchResult search(String keyword, int offset, String searchId) throws Exception {
        SearchResult res = new SearchResult();
        String kw = keyword == null ? "" : keyword.trim();
        if (kw.isEmpty()) { res.message = "搜索失败：关键词是空的"; return res; }
        String body = get("/aweme/v1/web/general/search/single/",
                "search_channel=aweme_general&enable_history=1&keyword=" + enc(kw)
                        + "&search_source=normal_search&query_correct_type=1&is_filter_search=0&from_group_id="
                        + "&offset=" + offset + "&count=10&need_filter_settings=0&list_type=single"
                        + "&search_id=" + (searchId == null ? "" : searchId));
        JSONObject d;
        try { d = new JSONObject(body); } catch (Exception e) { throw new Exception("搜索失败：抖音暂时没有返回内容，稍后再试"); }
        int sc = d.optInt("status_code", 0);
        res.statusCode = sc;
        if (sc != 0) {
            String msg = d.optString("status_msg", "");
            res.loginRequired = sc == 2483 || sc == 8;
            res.message = "搜索失败：" + (msg.isEmpty() ? ("抖音返回 status=" + sc) : msg);
            return res;
        }
        JSONArray data = d.optJSONArray("data");
        if (data != null) {
            for (int i = 0; i < data.length(); i++) {
                JSONObject card = data.optJSONObject(i);
                if (card == null) continue;
                // type 1 = video card; other cards (user / live / challenge / ads) carry no aweme_info
                JSONObject info = card.optJSONObject("aweme_info");
                if (info == null) continue;
                Item it = parseAweme(info);
                if (it != null) res.items.add(it);
            }
        }
        res.cursor = d.optLong("cursor", offset + 10);
        res.hasMore = d.optInt("has_more", 0) == 1;
        res.searchId = d.optString("extra", "");
        if (res.items.isEmpty() && data == null) res.message = "搜索没有返回结果";
        return res;
    }

    /** Play-gateway url for one video at a given quality tier ("1080p" / "720p" / "540p"). */
    public static String playUrl(String vid, String ratio) {
        return "https://www.douyin.com/aweme/v1/play/?video_id=" + vid + "&ratio=" + ratio + "&line=0";
    }

    /**
     * Highest quality tier the clip actually has, read from video.bit_rate (progressive mp4 gears only).
     * The gateway serves up to the 1080p gear even when the clip also has 1440p/4K gears, so anything
     * with a >=1080p gear is requested as 1080p.
     */
    public static String bestRatio(JSONObject v) {
        int best = 0;
        JSONArray brs = v == null ? null : v.optJSONArray("bit_rate");
        if (brs != null) {
            for (int i = 0; i < brs.length(); i++) {
                JSONObject b = brs.optJSONObject(i);
                if (b == null) continue;
                String fmt = b.optString("format", "");
                if (!fmt.isEmpty() && !"mp4".equals(fmt)) continue;   // gateway only hands out progressive mp4
                JSONObject p = b.optJSONObject("play_addr");
                if (p == null) continue;
                if (firstUrl(p).isEmpty() && p.optString("uri", "").isEmpty()) continue;
                int w = p.optInt("width", 0), h = p.optInt("height", 0);
                int shortSide = (w > 0 && h > 0) ? Math.min(w, h) : gearHeight(b.optString("gear_name", ""));
                if (shortSide > best) best = shortSide;
            }
        }
        if (best >= 1080) return "1080p";
        if (best >= 720) return "720p";
        return "540p";
    }

    /** Fallback from the gear name, e.g. normal_1080_0 -> 1080, adapt_lowest_4_1 -> 2160. */
    private static int gearHeight(String name) {
        if (name == null) return 0;
        if (name.contains("2160") || name.contains("_4_")) return 2160;
        if (name.contains("1440")) return 1440;
        if (name.contains("1080")) return 1080;
        if (name.contains("720")) return 720;
        if (name.contains("540")) return 540;
        return 0;
    }

    /**
     * Older liked entries were saved with ratio=540p. On replay, ask for 1080p instead:
     * if the clip has no 1080p gear the gateway returns its 540p gear (no worse than before),
     * and if the 1080p request fails the player falls back to 720p / 540p.
     */
    public static void upgradeLegacy(Item it) {
        if (it == null || !"dy".equals(it.platform)) return;
        String p = it.playUrl;
        if (p == null || !p.contains("/aweme/v1/play/") || !p.contains("video_id=")) return;
        String ratio = queryParam(p, "ratio");
        if ("1080p".equals(ratio) || "720p".equals(ratio)) return;
        String vid = queryParam(p, "video_id");
        if (!vid.isEmpty()) it.playUrl = playUrl(vid, "1080p");
    }

    /** Reads one query parameter from a url (no decoding needed for ids / ratios). */
    public static String queryParam(String url, String name) {
        if (url == null) return "";
        int q = url.indexOf('?');
        if (q < 0) return "";
        String tail = url.substring(q + 1);
        int hash = tail.indexOf('#');
        if (hash >= 0) tail = tail.substring(0, hash);
        for (String kv : tail.split("&")) {
            int eq = kv.indexOf('=');
            if (eq > 0 && kv.substring(0, eq).equals(name)) return kv.substring(eq + 1);
        }
        return "";
    }

    private static String firstUrl(JSONObject o) {
        if (o == null) return "";
        JSONArray u = o.optJSONArray("url_list");
        if (u == null) return "";
        for (int i = 0; i < u.length(); i++) {
            String s = u.optString(i, "");
            if (s.startsWith("http")) return s.replace("http://", "https://");
        }
        return "";
    }

    public static class CommentResult {
        public List<Comment> comments = new ArrayList<>();
        public boolean hasMore = false;
        public String message = "";
    }

    public CommentResult comments(String awemeId, int cursor) throws Exception {
        CommentResult res = new CommentResult();
        String body = get("/aweme/v1/web/comment/list/", "aweme_id=" + awemeId + "&cursor=" + cursor + "&count=20&item_type=0&insert_ids=&whale_cut_token=&cut_version=1&rcFT=");
        JSONObject d = new JSONObject(body);
        JSONArray arr = d.optJSONArray("comments");
        res.hasMore = d.optInt("has_more", 0) == 1;
        if (arr == null || arr.length() == 0) {
            res.message = d.optInt("status_code", 0) == 0 ? "还没有评论" : ("抖音没有返回评论 (status=" + d.optInt("status_code", -1) + ")");
            return res;
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject c = arr.optJSONObject(i);
            if (c == null) continue;
            JSONObject u = c.optJSONObject("user");
            String av = "";
            if (u != null) {
                av = firstUrl(u.optJSONObject("avatar_thumb"));
                if (av.isEmpty()) av = firstUrl(u.optJSONObject("avatar_medium"));
                if (av.isEmpty()) av = firstUrl(u.optJSONObject("avatar_larger"));
            }
            Comment cm = new Comment(u == null ? "" : u.optString("nickname", ""), c.optString("text", ""), c.optLong("digg_count", 0), av);
            if (u != null) {
                String su = u.optString("sec_uid", "");
                if (!su.isEmpty()) cm.authorId = su;
                else { String uid = u.optString("uid", ""); if (!uid.isEmpty() && !"0".equals(uid)) cm.authorId = "uid:" + uid; }
            }
            res.comments.add(cm);
        }
        return res;
    }

    /** Best-effort platform like: only meaningful when a logged-in cookie is configured. */
    public boolean digg(String awemeId) {
        try {
            String body = get("/aweme/v1/web/commit/item/digg/", "aweme_id=" + awemeId + "&type=4");
            return new JSONObject(body).optInt("status_code", -1) == 0;
        } catch (Exception e) { return false; }
    }
}
