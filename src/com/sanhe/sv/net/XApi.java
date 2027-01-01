package com.sanhe.sv.net;

import com.sanhe.sv.auth.Cookies;
import com.sanhe.sv.diag.Diag;
import com.sanhe.sv.model.Item;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * v6.2: X（Twitter）视频推荐流 —— 用设置页 X 登录得到的 Cookie（auth_token + ct0）调网页端 GraphQL HomeTimeline。
 *
 * 难点：X 的 GraphQL 接口带「queryId + features 开关」三元组，且会过一段时间整体换版本，
 * 所以不在代码里写死：运行时从 x.com 首页引用的 client-web JS 包里找到 HomeTimeline 的
 * queryId / featureSwitches / fieldToggles（结果缓存在内存里），再拼请求。
 * 401/403 -> 提示重新登录；429 -> 提示限流；其它 -> 明确报 HTTP 码，让用户点一下重试。
 * 未登录时用一个 guest token 试一次 SearchTimeline（X 现在几乎都拒绝游客），失败就明确引导登录。
 * 只把 cookie 放在本机请求头里，日志里只记状态码 / 条目数，不记 cookie。
 */
public final class XApi {
    public static final String PLATFORM = "x";
    public static final String UA = Cookies.UA_DESKTOP;
    public static final String REFERER = "https://x.com/";
    private static final String BEARER = "AAAAAAAAAAAAAAAAAAAAANRILgAAAAAAnNwIzUejRCOuH5E6I8xnZz4puTs%3D1Zv7ttfk8LF81IUq16cHjhLTvJu4FA33AGWWjCpTnA";

    private static final Object QLOCK = new Object();
    private static String homeQid = null, homeFeat = null, homeFt = null;
    private static long homeAt = 0L;
    private static String searchQid = null, searchFeat = null, searchFt = null;
    private static long searchAt = 0L;
    private static final long QID_TTL_MS = 6L * 3600L * 1000L;

    private String cookie = "", authToken = "", ct0 = "";
    private String cursor = "";
    private int rounds = 0;

    public void setCookie(String c) {
        cookie = c == null ? "" : c.trim();
        Map<String, String> m = Cookies.parse(cookie);
        authToken = m.containsKey("auth_token") ? m.get("auth_token") : "";
        ct0 = m.containsKey("ct0") ? m.get("ct0") : "";
    }

    public boolean gameLoggedIn() { return !authToken.isEmpty() && !ct0.isEmpty(); }

    private Map<String, String> headers(String csrf) {
        Map<String, String> h = Http.map(
                "User-Agent", UA,
                "Accept", "*/*",
                "Accept-Language", "en-US,en;q=0.9,zh-CN;q=0.8",
                "Referer", "https://x.com/home",
                "authorization", "Bearer " + BEARER,
                "x-twitter-active-user", "yes",
                "x-twitter-client-language", "en");
        if (cookie != null && !cookie.isEmpty()) h.put("cookie", cookie);
        if (csrf != null && !csrf.isEmpty()) {
            h.put("x-csrf-token", csrf);
            h.put("x-twitter-auth-type", "OAuth2Session");
        }
        return h;
    }

    /** Blocking. Next page of video posts. Throws FeedError(needLogin) when signed out / session expired. */
    public List<Item> feed() throws Exception {
        if (!gameLoggedIn()) {
            List<Item> g = guestTry();
            if (g != null && !g.isEmpty()) return g;
            throw new FeedError("X 推荐流需要登录（" + guestMsg + "）：点下方「去登录 X」或到 我的 → Cookie → X 登录后再来", true);
        }
        if (homeQid == null || System.currentTimeMillis() - homeAt > QID_TTL_MS) discover("HomeTimeline");
        if (homeQid == null) throw new FeedError("X 接口版本没取到（x.com 页面结构可能变了），点这里重试", false);
        String vars = "{\"count\":20,\"includePromotedContent\":false,\"withCommunity\":true,\"latestControlAvailable\":true";
        if (!cursor.isEmpty()) vars += ",\"cursor\":\"" + cursor + "\"";
        vars += "}";
        String url = "https://x.com/i/api/graphql/" + homeQid + "/HomeTimeline?variables=" + enc(vars)
                + "&features=" + enc(homeFeat == null ? "{}" : homeFeat)
                + "&fieldToggles=" + enc(homeFt == null ? "{}" : homeFt);
        long t0 = android.os.SystemClock.elapsedRealtime();
        Http.Resp r;
        try { r = Http.get(url, headers(ct0)); } catch (Exception e) {
            try { Diag.dlog("x", "feed", "HomeTimeline net error " + e.getClass().getSimpleName()); } catch (Throwable ignored) {}
            throw new FeedError("X 连不上（网络错误），点这里重试", false);
        }
        long ms = android.os.SystemClock.elapsedRealtime() - t0;
        if (r.code == 401 || r.code == 403) {
            try { Diag.dlog("x", "feed", "HomeTimeline http=" + r.code + " (session rejected)"); } catch (Throwable ignored) {}
            throw new FeedError("X 登录已失效或被风控（HTTP " + r.code + "），点下方「重新登录」再试", true);
        }
        if (r.code == 429) {
            try { Diag.dlog("x", "feed", "HomeTimeline http=429 (rate limited)"); } catch (Throwable ignored) {}
            throw new FeedError("X 限流了（HTTP 429），过一会儿点这里重试", false);
        }
        if (r.code != 200) {
            try { Diag.dlog("x", "feed", "HomeTimeline http=" + r.code + " in " + ms + "ms"); } catch (Throwable ignored) {}
            throw new FeedError("X 接口返回 HTTP " + r.code + "，点这里重试", false);
        }
        String[] curOut = new String[1];
        List<Item> items = parseTimeline(r.body, curOut);
        if (curOut[0] != null && !curOut[0].isEmpty()) cursor = curOut[0];
        rounds++;
        try { Diag.dlog("x", "feed", "HomeTimeline http=200 items=" + items.size() + " page=" + rounds + " cursor=" + (cursor.isEmpty() ? "-" : "y") + " in " + ms + "ms"); } catch (Throwable ignored) {}
        if (items.isEmpty() && rounds <= 2 && curOut[0] != null && !curOut[0].isEmpty()) {
            // 这一页全是广告 / 纯文字：顺着游标再要一页
            List<Item> more = feed();
            return more;
        }
        return items;
    }

    /** 游客兜底：激活 guest token，用 SearchTimeline 找带视频的推文；X 现在基本直接拒绝，返回一句原因。 */
    private String guestMsg = "";

    private List<Item> guestTry() {
        guestMsg = "";
        try {
            Http.Resp g = Http.post("https://api.x.com/1.1/guest/activate.json",
                    Http.map("User-Agent", UA, "authorization", "Bearer " + BEARER, "content-type", "application/x-www-form-urlencoded"), "");
            if (g.code != 200) {
                try { Diag.dlog("x", "guest", "activate http=" + g.code); } catch (Throwable ignored) {}
                guestMsg = "游客令牌申请被拒 HTTP " + g.code; return null;
            }
            String gt = new JSONObject(g.body).optString("guest_token", "");
            if (gt.isEmpty()) { guestMsg = "游客令牌为空"; return null; }
            if (searchQid == null || System.currentTimeMillis() - searchAt > QID_TTL_MS) discover("SearchTimeline");
            if (searchQid == null) { guestMsg = "游客搜索接口版本没取到"; return null; }
            String vars = "{\"rawQuery\":\"filter:native_video -filter:retweets\",\"count\":20,\"querySource\":\"typed_query\",\"product\":\"Latest\"}";
            String url = "https://x.com/i/api/graphql/" + searchQid + "/SearchTimeline?variables=" + enc(vars)
                    + "&features=" + enc(searchFeat == null ? "{}" : searchFeat);
            Map<String, String> h = headers("");
            h.put("x-guest-token", gt);
            Http.Resp r = Http.get(url, h);
            try { Diag.dlog("x", "guest", "SearchTimeline http=" + r.code); } catch (Throwable ignored) {}
            if (r.code == 200) {
                String[] cur = new String[1];
                List<Item> got = parseTimeline(r.body, cur);
                if (!got.isEmpty()) {
                    guestMsg = "游客接口这次有数据";
                    return got;
                }
            }
            guestMsg = "游客接口返回 HTTP " + r.code;
            return null;
        } catch (Throwable t) {
            guestMsg = "游客接口异常 " + t.getClass().getSimpleName();
            return null;
        }
    }

    private static String enc(String s) {
        try { return URLEncoder.encode(s, "UTF-8"); } catch (Throwable t) { return s; }
    }

    /** 从 x.com 首页引用的 client-web JS 包里找某个 operation 的 queryId 与 features 开关。 */
    private static void discover(String op) {
        synchronized (QLOCK) {
            long now = System.currentTimeMillis();
            if ("HomeTimeline".equals(op) && homeQid != null && now - homeAt <= QID_TTL_MS) return;
            if ("SearchTimeline".equals(op) && searchQid != null && now - searchAt <= QID_TTL_MS) return;
            try {
                Http.Resp home = Http.get("https://x.com/", Http.map("User-Agent", UA, "Accept", "text/html"));
                if (home.code != 200) {
                    try { Diag.dlog("x", "discover", "x.com home http=" + home.code); } catch (Throwable ignored) {}
                    return;
                }
                LinkedHashSet<String> js = new LinkedHashSet<String>();
                Matcher m = Pattern.compile("https://abs\\.twimg\\.com/responsive-web/client-web[^\\s\"'<>]+?\\.js").matcher(home.body);
                while (m.find() && js.size() < 12) js.add(m.group());
                Pattern p1 = Pattern.compile("queryId:\"([A-Za-z0-9_-]{12,40})\",operationName:\"" + op + "\"");
                Pattern p2 = Pattern.compile("operationName:\"" + op + "\",queryId:\"([A-Za-z0-9_-]{12,40})\"");
                String qid = null, feat = null, ft = null;
                for (String u : js) {
                    String code;
                    try { code = Http.get(u, Http.map("User-Agent", UA, "Accept", "*/*")).body; } catch (Throwable t) { continue; }
                    if (code == null || code.indexOf(op) < 0) continue;
                    Matcher a = p1.matcher(code);
                    if (!a.find()) { a = p2.matcher(code); if (!a.find()) continue; }
                    qid = a.group(1);
                    int from = Math.max(0, a.start() - 40);
                    int to = Math.min(code.length(), a.end() + 900);
                    String block = code.substring(from, to);
                    feat = switches(block, "featureSwitches");
                    ft = switches(block, "fieldToggles");
                    break;
                }
                if (qid == null) {
                    try { Diag.dlog("x", "discover", op + " queryId not found in " + js.size() + " js"); } catch (Throwable ignored) {}
                    return;
                }
                synchronized (QLOCK) {
                    if ("HomeTimeline".equals(op)) { homeQid = qid; homeFeat = feat; homeFt = ft; homeAt = now; }
                    else if ("SearchTimeline".equals(op)) { searchQid = qid; searchFeat = feat; searchFt = ft; searchAt = now; }
                }
                try { Diag.dlog("x", "discover", op + " queryId ok (js=" + js.size() + ", features=" + (feat == null ? "-" : "y") + ", toggles=" + (ft == null ? "-" : "y") + ")"); } catch (Throwable ignored) {}
            } catch (Throwable t) {
                try { Diag.dlog("x", "discover", op + " failed " + t.getClass().getSimpleName()); } catch (Throwable ignored) {}
            }
        }
    }

    /** ["a","b"] -> {"a":true,"b":true}；找不到返回 null。 */
    private static String switches(String block, String key) {
        try {
            int i = block.indexOf(key + ":");
            if (i < 0) return null;
            int l = block.indexOf('[', i), r = block.indexOf(']', l + 1);
            if (l < 0 || r < 0) return null;
            String arr = block.substring(l, r + 1);
            JSONArray a = new JSONArray(arr);
            JSONObject o = new JSONObject();
            LinkedHashMap<String, Boolean> map = new LinkedHashMap<String, Boolean>();
            for (int k = 0; k < a.length(); k++) {
                String name = a.optString(k, "");
                if (!name.isEmpty()) map.put(name, Boolean.TRUE);
            }
            for (Map.Entry<String, Boolean> e : map.entrySet()) o.put(e.getKey(), true);
            return o.toString();
        } catch (Throwable t) { return null; }
    }

    // ---------------- response parsing ----------------

    /** HomeTimeline / SearchTimeline 共用的还原逻辑：instructions -> entries -> tweet_results.result -> legacy.extended_entities.media[].video_info.variants */
    public static List<Item> parseTimeline(String body, String[] bottomCursor) {
        List<Item> out = new ArrayList<Item>();
        if (body == null || body.isEmpty()) return out;
        try {
            JSONObject j = new JSONObject(body);
            JSONObject data = j.optJSONObject("data");
            if (data == null) return out;
            JSONArray roots = new JSONArray();
            JSONObject home = data.optJSONObject("home");
            if (home != null && home.optJSONObject("home_timeline_urt") != null) roots.put(home.optJSONObject("home_timeline_urt"));
            JSONObject st = data.optJSONObject("search_by_raw_query");
            if (st != null && st.optJSONObject("search_timeline") != null) roots.put(st.optJSONObject("search_timeline"));
            for (int ri = 0; ri < roots.length(); ri++) {
                JSONObject tl = roots.optJSONObject(ri);
                JSONArray ins = tl == null ? null : tl.optJSONArray("instructions");
                if (ins == null) continue;
                for (int i = 0; i < ins.length(); i++) {
                    JSONObject in = ins.optJSONObject(i);
                    if (in == null) continue;
                    JSONArray entries = in.optJSONArray("entries");
                    if (entries == null && in.optJSONObject("entry") != null) { entries = new JSONArray(); entries.put(in.optJSONObject("entry")); }
                    if (entries == null) continue;
                    for (int k = 0; k < entries.length(); k++) {
                        JSONObject e = entries.optJSONObject(k);
                        if (e == null) continue;
                        JSONObject content = e.optJSONObject("content");
                        String eid = e.optString("entryId", "");
                        if (content == null) continue;
                        String et = content.optString("entryType", content.optString("__typename", ""));
                        if (et.contains("Cursor") || eid.startsWith("cursor-bottom") || eid.startsWith("cursor-showMore")) {
                            String v = content.optString("value", "");
                            if (!v.isEmpty() && bottomCursor != null) bottomCursor[0] = v;
                            continue;
                        }
                        if (content.optJSONObject("tweet_results") != null) {
                            addTweet(content.optJSONObject("tweet_results"), out);
                        }
                        JSONArray citems = content.optJSONArray("items");
                        if (citems != null) {
                            for (int q = 0; q < citems.length(); q++) {
                                JSONObject ci = citems.optJSONObject(q);
                                JSONObject ic = ci == null ? null : ci.optJSONObject("item");
                                if (ic == null) continue;
                                JSONObject tr = ic.optJSONObject("tweet_results");
                                if (tr == null) {
                                    JSONObject cc = ic.optJSONObject("itemContent");
                                    tr = cc == null ? null : cc.optJSONObject("tweet_results");
                                }
                                if (tr != null) addTweet(tr, out);
                            }
                        }
                    }
                }
            }
        } catch (Throwable t) {
            try { Diag.dlog("x", "parse", "timeline parse failed " + t.getClass().getSimpleName()); } catch (Throwable ignored) {}
        }
        return out;
    }

    private static void addTweet(JSONObject tr, List<Item> out) {
        try {
            if (tr == null) return;
            JSONObject t = tr.optJSONObject("tweet_results");
            if (t == null) return;             // 广告 / 占位
            JSONObject result = t.has("result") ? t.optJSONObject("result") : t;
            if (result == null) return;
            String tn = result.optString("__typename", "");
            if ("TweetWithVisibilityResults".equals(tn)) result = result.optJSONObject("tweet");
            if (result == null) return;
            Item it = itemOfTweet(result);
            if (it != null) out.add(it);
        } catch (Throwable ignored) {}
    }

    private static Item itemOfTweet(JSONObject tweet) {
        try {
            JSONObject legacy = tweet.optJSONObject("legacy");
            if (legacy == null) return null;
            // 转推：展开原推
            JSONObject rt = legacy.optJSONObject("retweeted_status_result");
            if (rt != null) {
                JSONObject r1 = rt.optJSONObject("result");
                if (r1 != null) {
                    if ("TweetWithVisibilityResults".equals(r1.optString("__typename", ""))) r1 = r1.optJSONObject("tweet");
                    if (r1 != null && r1.optJSONObject("legacy") != null) { tweet = r1; legacy = r1.optJSONObject("legacy"); }
                }
            }
            JSONObject ext = legacy.optJSONObject("extended_entities");
            if (ext == null) ext = tweet.optJSONObject("extended_entities");
            JSONArray media = ext == null ? null : ext.optJSONArray("media");
            if (media == null) return null;
            String best = "";
            int bestRate = -1;
            String m3u8 = "";
            String cover = "";
            String kind = "";
            for (int i = 0; i < media.length(); i++) {
                JSONObject m = media.optJSONObject(i);
                if (m == null) continue;
                JSONObject vi = m.optJSONObject("video_info");
                if (vi == null) continue;
                JSONArray vs = vi.optJSONArray("variants");
                if (vs == null) continue;
                for (int k = 0; k < vs.length(); k++) {
                    JSONObject v = vs.optJSONObject(k);
                    if (v == null) continue;
                    String url = v.optString("url", "");
                    String ct = v.optString("content_type", "");
                    int br = v.optInt("bitrate", 0);
                    if (url.isEmpty() || url.indexOf(".m3u8") > 0 || ct.indexOf("mpegURL") >= 0) {
                        if (!url.isEmpty() && (m3u8.isEmpty() || br > 0)) m3u8 = url;
                        continue;
                    }
                    if (url.indexOf(".mp4") < 0) continue;
                    if (br > bestRate) { bestRate = br; best = url; kind = "mp4"; }
                }
                if (cover.isEmpty()) {
                    String mp = m.optString("media_url_https", "");
                    if (!mp.isEmpty()) cover = mp + (mp.indexOf('?') > 0 ? "&" : "?") + "name=small";
                }
            }
            String play = best.isEmpty() ? m3u8 : best;
            if (play.isEmpty()) return null;
            if (best.isEmpty()) kind = "hls";
            Item it = new Item();
            it.platform = PLATFORM;
            it.id = "x" + legacy.optString("id_str", "");
            if (it.id.length() <= 1) return null;
            String text = legacy.optString("full_text", legacy.optString("text", ""));
            text = text.replaceAll("https://t\\.co/\\S+", "").replace('\n', ' ').trim();
            if (text.length() > 120) text = text.substring(0, 120) + "…";
            it.title = text;
            it.playUrl = play;
            it.coverUrl = cover;
            it.diggCount = legacy.optLong("favorite_count", -1);
            it.commentCount = legacy.optLong("reply_count", -1);
            it.extra = "";   // 视频地址已选最高码率 mp4（没有 mp4 才用 m3u8）
            try {
                JSONObject user = null;
                JSONObject core = tweet.optJSONObject("core");
                JSONObject ur = core == null ? null : core.optJSONObject("user_results");
                JSONObject ures = ur == null ? null : ur.optJSONObject("result");
                if (ures != null) user = ures.optJSONObject("legacy");
                if (user == null) user = legacy.optJSONObject("user");
                if (user != null) {
                    it.author = user.optString("screen_name", "");
                    it.authorId = "";
                    String av = user.optString("profile_image_url_https", "");
                    if (!av.isEmpty()) it.avatarUrl = av.replace("_normal.", "_200x200.");
                }
            } catch (Throwable ignored) {}
            try { Diag.dlog("x", "parse", "video pick=" + kind + " rate=" + bestRate); } catch (Throwable ignored) {}
            return it;
        } catch (Throwable t) {
            return null;
        }
    }
}
