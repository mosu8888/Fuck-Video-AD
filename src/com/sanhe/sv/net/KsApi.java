package com.sanhe.sv.net;

import com.sanhe.sv.model.Comment;
import com.sanhe.sv.model.Item;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Kuaishou (快手) web GraphQL client: guest feed works without login or signature. */
public class KsApi {
    public static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36";
    private static final String GQL = "https://www.kuaishou.com/graphql";
    private static final String FEED_QUERY = "query visionNewRecoFeed($page: String) { visionNewRecoFeed(page: $page) { result pcursor feeds { photo { ... on PhotoEntity { id photoUrl duration caption videoRatio coverUrl realLikeCount likeCount commentCount } } author { id name headerUrl } } } }";
    // v2.5: one author's published videos (profile page), same feed shape as the recommendation query
    private static final String PROFILE_QUERY = "query visionProfilePhotoList($pcursor: String, $userId: String, $page: String, $webPageArea: String) { visionProfilePhotoList(pcursor: $pcursor, userId: $userId, page: $page, webPageArea: $webPageArea) { result pcursor feeds { photo { ... on PhotoEntity { id photoUrl duration caption videoRatio coverUrl realLikeCount likeCount commentCount } } author { id name headerUrl } } } }";
    private static final String COMMENT_QUERY = "query commentListQuery($photoId: String, $pcursor: String) { visionCommentList(photoId: $photoId, pcursor: $pcursor) { commentCount pcursor rootComments { commentId authorId authorName content headurl timestamp likedCount liked status subCommentCount __typename } __typename } }";

    private String userCookie = "";
    private String guestCookie = "";
    private boolean warmed = false;

    public void setCookie(String c) { this.userCookie = c == null ? "" : c.trim(); }

    /** v4.7: fetch the guest cookie ahead of time on a worker thread so the first feed call does not wait for it. */
    public void warmUp() {
        try { cookieHeader(); } catch (Throwable ignored) {}
    }

    private synchronized String cookieHeader() {
        if (!warmed) {
            warmed = true;
            // v4.7: the did/clientid pair is a device cookie and stays valid across launches; reuse the
            // cached one so the first 快手 feed request leaves the phone without two extra page loads.
            String cached = com.sanhe.sv.data.GuestCache.get("ks_guest", "");
            if (!cached.isEmpty()) guestCookie = cached;
            if (!guestCookie.isEmpty()) return cookieHeaderNow();
            long gt = android.os.SystemClock.uptimeMillis();
            try {
                // v3.5: the bare home page often answers from cache with no Set-Cookie at all (and then
                // the short-video page carries no signed photoUrl); ?isHome=1 hands out did/clientid…
                // (the cache-buster t= matters: a cached home page hands out no fresh did, and a did that the
                // server did not issue itself makes the short-video page come back without its photoUrl)
                Http.Resp r = Http.get("https://www.kuaishou.com/?isHome=1&t=" + System.nanoTime(), Http.map("User-Agent", UA, "Accept", "text/html,application/xhtml+xml"));
                String sc = r.headers.get("set-cookie");
                if (sc == null || !sc.contains("did=")) {
                    r = Http.get("https://www.kuaishou.com/short-video/x?t=" + System.nanoTime(), Http.map("User-Agent", UA, "Accept", "text/html,application/xhtml+xml"));
                    sc = r.headers.get("set-cookie");
                }
                if (sc != null) {
                    StringBuilder sb = new StringBuilder();
                    for (String line : sc.split("\n")) {
                        String kv = line.split(";", 2)[0].trim();
                        if (kv.contains("=") && sb.indexOf(kv.split("=", 2)[0] + "=") < 0) {
                            if (sb.length() > 0) sb.append("; ");
                            sb.append(kv);
                        }
                    }
                    guestCookie = sb.toString();
                }
            } catch (Exception ignored) {}
            if (!guestCookie.isEmpty()) com.sanhe.sv.data.GuestCache.put("ks_guest", guestCookie);
            com.sanhe.sv.diag.Diag.boot("ks guest cookie " + (guestCookie.isEmpty() ? "MISSING" : "fetched") + " in " + (android.os.SystemClock.uptimeMillis() - gt) + "ms");
        }
        return cookieHeaderNow();
    }

    private String cookieHeaderNow() {
        String all = guestCookie;
        // v4.8: use the logged-in cookie from 我的 → Cookie → 快手 when available
        String uc = userCookie.isEmpty() ? com.sanhe.sv.auth.Cookies.header("ks") : userCookie;
        if (!uc.isEmpty()) all = all.isEmpty() ? uc : all + "; " + uc;
        return all;
    }

    private String gql(String operation, String variablesJson, String query) throws Exception {
        String body = "{\"operationName\":\"" + operation + "\",\"variables\":" + variablesJson + ",\"query\":" + JSONObject.quote(query) + "}";
        Http.Resp r = Http.post(GQL, Http.map("User-Agent", UA, "Content-Type", "application/json", "Origin", "https://www.kuaishou.com", "Referer", "https://www.kuaishou.com/", "Cookie", cookieHeader()), body);
        return r.body;
    }

    public static volatile String category = "";
    public static final String[] CATEGORIES = {"推荐","搞笑","美食","游戏","音乐","舞蹈","影视","体育","旅行","生活","萌宠","汽车","美妆","三农","手工"};
    private String catPcursor = "";
    private String catKw = "";

    /** Fetches one recommendation batch (about 20 videos). */
    public List<Item> feed() throws Exception {
        if (category != null && !category.isEmpty()) {
            if (!category.equals(catKw)) { catKw = category; catPcursor = ""; }
            SearchPage sp = search(category, catPcursor);
            if (sp != null && sp.items != null && !sp.items.isEmpty()) {
                catPcursor = sp.pcursor == null ? "" : sp.pcursor;
                return sp.items;
            }
            throw new Exception("快手分类暂时没有返回视频，稍后再试");
        }
        String body = gql("visionNewRecoFeed", "{\"page\":\"pc\"}", FEED_QUERY);
        JSONObject d = new JSONObject(body);
        JSONObject rec = d.optJSONObject("data") == null ? null : d.optJSONObject("data").optJSONObject("visionNewRecoFeed");
        List<Item> out = new ArrayList<>();
        if (rec == null) throw new Exception("快手返回异常: " + body.substring(0, Math.min(120, body.length())));
        JSONArray feeds = rec.optJSONArray("feeds");
        if (feeds == null) return out;
        return parseFeeds(feeds);
    }

    private static List<Item> parseFeeds(JSONArray feeds) {
        List<Item> out = new ArrayList<>();
        for (int i = 0; i < feeds.length(); i++) {
            JSONObject f = feeds.optJSONObject(i);
            if (f == null) continue;
            JSONObject p = f.optJSONObject("photo");
            if (p == null) continue;
            String url = p.optString("photoUrl", "");
            if (url.isEmpty()) continue;
            Item it = new Item();
            it.platform = "ks";
            it.id = p.optString("id");
            it.title = p.optString("caption", "");
            it.playUrl = url;
            it.coverUrl = p.optString("coverUrl", "");
            it.diggCount = p.has("realLikeCount") && !p.isNull("realLikeCount") ? p.optLong("realLikeCount", -1) : -1;
            it.commentCount = p.has("commentCount") && !p.isNull("commentCount") ? p.optLong("commentCount", -1) : -1;
            it.topics = extractTopics(it.title);
            JSONObject a = f.optJSONObject("author");
            it.author = a == null ? "" : a.optString("name", "");
            it.avatarUrl = a == null ? "" : a.optString("headerUrl", "");
            it.authorId = a == null ? "" : a.optString("id", "");     // v2.5: for the profile page
            out.add(it);
        }
        return out;
    }

    // ---------------- author profile works (v2.5) ----------------
    public static class PostsResult {
        public List<Item> items = new ArrayList<>();
        public String pcursor = "";
        public boolean hasMore = false;
    }

    /**
     * One page of an author's published videos (快手网页版 visionProfilePhotoList).
     * Pass "" for the first page, then the returned pcursor; "no_more" means the end.
     */
    public PostsResult posts(String userId, String pcursor) throws Exception {
        if (userId == null || userId.isEmpty()) throw new Exception("缺少博主信息");
        String vars = "{\"pcursor\":" + JSONObject.quote(pcursor == null ? "" : pcursor) + ",\"userId\":" + JSONObject.quote(userId)
                + ",\"page\":\"profile\",\"webPageArea\":\"profile\"}";
        String body = gql("visionProfilePhotoList", vars, PROFILE_QUERY);
        JSONObject d;
        try { d = new JSONObject(body); } catch (Exception e) { throw new Exception("这位博主的主页暂时打不开，点下面重试或返回"); }
        JSONObject rec = d.optJSONObject("data") == null ? null : d.optJSONObject("data").optJSONObject("visionProfilePhotoList");
        if (rec == null) throw new Exception("快手返回异常: " + body.substring(0, Math.min(120, body.length())));
        PostsResult res = new PostsResult();
        String err = rec.optString("error_msg", "");
        if (!err.isEmpty() && rec.optJSONArray("feeds") == null) throw new Exception("快手主页：" + err);
        JSONArray feeds = rec.optJSONArray("feeds");
        if (feeds != null) res.items = parseFeeds(feeds);
        String cur = rec.optString("pcursor", "");
        res.pcursor = cur;
        res.hasMore = !cur.isEmpty() && !"no_more".equals(cur);
        Object result = rec.opt("result");
        if (result instanceof Number && ((Number) result).intValue() != 1 && res.items.isEmpty()) {
            throw new Exception("快手主页暂时拿不到作品 (result=" + result + ")");
        }
        return res;
    }

    public static class CommentResult {
        public List<Comment> comments = new ArrayList<>();
        public boolean captcha = false;
        public String message = "";
    }

    public CommentResult comments(String photoId) throws Exception {
        CommentResult res = new CommentResult();
        String vars = "{\"photoId\":" + JSONObject.quote(photoId) + ",\"pcursor\":\"\"}";
        String body = gql("commentListQuery", vars, COMMENT_QUERY);
        JSONObject d = new JSONObject(body);
        JSONArray errs = d.optJSONArray("errors");
        if (errs != null && errs.length() > 0) {
            String m = errs.optJSONObject(0).optString("message", "");
            res.captcha = m.toLowerCase().contains("captcha");
            res.message = res.captcha ? "快手评论被验证码拦截了（游客或未登录状态常见），填了快手 Cookie 后可以再试" : ("快手评论加载失败：" + m);
            return res;
        }
        JSONObject data = d.optJSONObject("data");
        JSONObject vc = data == null ? null : data.optJSONObject("visionCommentList");
        if (vc == null) { res.message = "快手没有返回评论"; return res; }
        JSONArray arr = vc.optJSONArray("rootComments");
        if (arr == null || arr.length() == 0) {
            res.message = "没有评论，或快手要求登录后才给看评论";
            return res;
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject c = arr.optJSONObject(i);
            if (c == null) continue;
            String av = c.optString("headurl", "");
            if (av.isEmpty()) av = c.optString("headUrl", "");
            Comment cm = new Comment(c.optString("authorName", ""), c.optString("content", ""), c.optLong("likedCount", 0), av);
            cm.authorId = c.optString("authorId", "");
            res.comments.add(cm);
        }
        return res;
    }

    // ---------------- v3.5: refresh an expired play url ----------------
    private static final Pattern PHOTO_URL = Pattern.compile("\"photoUrl\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)+)\"");

    private static String unescapeJs(String s) {
        return s.replace("\\u002F", "/").replace("\\u002F".toLowerCase(), "/").replace("\\/", "/").replace("\\u0026", "&").replace("\\u003D", "=");
    }

    /**
     * v3.5: asks the public short-video page for a fresh signed photoUrl of one clip.
     * Returns "" when the page no longer carries a playable url. No login needed (guest cookie + UA).
     */
    public String refreshUrl(String photoId) {
        if (photoId == null || photoId.isEmpty()) return "";
        for (int attempt = 0; attempt < 4; attempt++) {
            try {
                Http.Resp r = Http.getNoRedirect("https://www.kuaishou.com/short-video/" + photoId,
                        Http.map("User-Agent", UA, "Cookie", cookieHeader(), "Accept", "text/html,application/xhtml+xml", "Referer", "https://www.kuaishou.com/"));
                if (r.code == 200 && r.body != null) {
                    Matcher m = PHOTO_URL.matcher(r.body);
                    while (m.find()) {
                        String u = unescapeJs(m.group(1));
                        if (u.startsWith("http") && u.contains(".mp4")) return u;
                    }
                }
            } catch (Throwable ignored) {}
            // the page sometimes answers without the signed url (guest cookie not settled / hiccup):
            // drop the warmed cookie so the next attempt fetches a fresh did, and try again
            synchronized (this) { warmed = false; guestCookie = ""; }
            com.sanhe.sv.data.GuestCache.remove("ks_guest");
            if (attempt < 3) { try { Thread.sleep(attempt == 0 ? 250 : (attempt == 1 ? 700 : 1400)); } catch (InterruptedException ie) { break; } }
        }
        return "";
    }

    static final Pattern HASH = Pattern.compile("#([^#\\s\\u00a0]+)");
    public static String extractTopics(String caption) {
        if (caption == null) return "";
        StringBuilder sb = new StringBuilder();
        Matcher m = HASH.matcher(caption);
        while (m.find()) {
            String t = m.group(1).replace("\u00a0", "").trim();
            if (t.isEmpty()) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(t);
        }
        return sb.toString();
    }
    // ---------------- keyword search (v3.2) ----------------
    private static final String SEARCH_QUERY = "query visionSearchPhoto($keyword: String, $pcursor: String, $page: String, $searchKey: String) { visionSearchPhoto(keyword: $keyword, pcursor: $pcursor, page: $page, searchKey: $searchKey) { result pcursor feeds { type author { id name headerUrl } photo { ... on PhotoEntity { id caption likeCount realLikeCount coverUrl photoUrl duration videoRatio } } } } }";

    public static class SearchPage {
        public List<Item> items = new ArrayList<>();
        public String pcursor = "";
        public boolean hasMore = false;
    }

    /**
     * One page of Kuaishou web keyword search (graphql visionSearchPhoto, same gql helper as the feed).
     * As a guest Kuaishou usually answers result=400002 (slider captcha) — that answer is passed on as-is.
     */
    public SearchPage search(String keyword, String pcursor) throws Exception {
        SearchPage out = new SearchPage();
        String kw = keyword == null ? "" : keyword.trim();
        if (kw.isEmpty()) return out;
        String vars = "{\"keyword\":" + JSONObject.quote(kw) + ",\"pcursor\":" + JSONObject.quote(pcursor == null ? "" : pcursor)
                + ",\"page\":\"search\",\"searchKey\":" + JSONObject.quote(kw) + "}";
        String body = "{\"operationName\":\"visionSearchPhoto\",\"variables\":" + vars + ",\"query\":" + JSONObject.quote(SEARCH_QUERY) + "}";
        Http.Resp r = Http.post(GQL, Http.map("User-Agent", UA, "Content-Type", "application/json", "Origin", "https://www.kuaishou.com",
                "Referer", "https://www.kuaishou.com/search/video?searchKey=" + java.net.URLEncoder.encode(kw, "UTF-8"), "Cookie", cookieHeader()), body);
        JSONObject d = new JSONObject(r.body);
        JSONObject data = d.optJSONObject("data");
        if (data != null && !data.has("visionSearchPhoto")) {
            int rc = data.optInt("result", 0);
            if (rc == 400002) throw new Exception("快手搜索要求滑块验证（400002），游客暂时用不了");
            String msg = d.optString("message", "");
            throw new Exception("快手搜索失败" + (rc != 0 ? "（" + rc + "）" : "") + (msg.isEmpty() ? "" : "：" + msg));
        }
        JSONObject res = data == null ? null : data.optJSONObject("visionSearchPhoto");
        if (res == null) throw new Exception("快手搜索返回异常");
        int result = res.optInt("result", 0);
        if (result == 400002) throw new Exception("快手搜索要求滑块验证（400002），游客暂时用不了");
        JSONArray feeds = res.optJSONArray("feeds");
        if (feeds != null) out.items = parseFeeds(feeds);
        out.pcursor = res.optString("pcursor", "");
        out.hasMore = !out.pcursor.isEmpty() && !"no_more".equals(out.pcursor) && !out.items.isEmpty();
        return out;
    }

    // ---------------- author profile (v6.7) ----------------
    private static final String PROFILE_INFO_QUERY = "query visionProfile($userId: String) { visionProfile(userId: $userId) { result hostName userProfile { ownerCount { fan photo follow photo_public } profile { gender user_name user_id user_text user_pic } } } }";

    /** 快手作者资料（网页版 visionProfile）。游客 / 接口不肯给时返回 loaded=false，由界面退回精简头部，不抛异常。 */
    public com.sanhe.sv.model.AuthorProfile userProfile(String userId) {
        com.sanhe.sv.model.AuthorProfile p = new com.sanhe.sv.model.AuthorProfile();
        p.platform = "ks";
        p.accountLabel = "快手号";
        if (userId == null || userId.isEmpty()) return p;
        try {
            String body = gql("visionProfile", "{\"userId\":" + JSONObject.quote(userId) + "}", PROFILE_INFO_QUERY);
            JSONObject d = new JSONObject(body);
            JSONObject data = d.optJSONObject("data");
            JSONObject vp = data == null ? null : data.optJSONObject("visionProfile");
            JSONObject up = vp == null ? null : vp.optJSONObject("userProfile");
            if (up == null) {
                com.sanhe.sv.diag.Diag.log("author", "ks profile empty result=" + (vp == null ? "null" : vp.opt("result")));
                return p;
            }
            JSONObject oc = up.optJSONObject("ownerCount");
            if (oc != null) {
                p.followers = oc.has("fan") ? oc.optLong("fan", -1) : -1;
                p.following = oc.has("follow") ? oc.optLong("follow", -1) : -1;
                p.works = oc.has("photo") ? oc.optLong("photo", -1) : -1;
            }
            JSONObject pr = up.optJSONObject("profile");
            if (pr != null) {
                p.nickname = pr.optString("user_name", "");
                p.accountId = pr.optString("user_id", "");
                p.signature = pr.optString("user_text", "");
                p.avatar = pr.optString("user_pic", "");
                String g = pr.optString("gender", "");
                p.gender = "F".equalsIgnoreCase(g) ? "女" : ("M".equalsIgnoreCase(g) ? "男" : "");
            }
            p.loaded = !p.nickname.isEmpty() || p.followers >= 0;
            return p;
        } catch (Throwable t) {
            com.sanhe.sv.diag.Diag.log("author", "ks profile err " + t);
            return p;
        }
    }

}
