package com.sanhe.sv.net;

import android.text.Html;

import com.sanhe.sv.auth.Cookies;
import com.sanhe.sv.diag.Diag;
import com.sanhe.sv.model.Item;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * v6.2: 微博视频推荐流（m.weibo.cn 手机网页版「发现/热门」容器 getIndex）。
 *
 * 取流只有一条真路：带上网页登录 Cookie 请求
 *   https://m.weibo.cn/api/container/getIndex?containerid=102803&openApp=0[&since_id=...]
 * 游客（不带 Cookie）实测一律返回 {"ok":-100, "url":"...passport.weibo.com/sso/signin"} —— 必须登录。
 * Cookie 已在设置页 / 网页登录里保存（SUB / SUBP / ALF …），只存本机，这里只放进请求头，不外传。
 * 直连失败时 FeedPage 会退回 WeiboWebFeed（隐藏 WebView 打开 m.weibo.cn，截它自己发出的同一接口响应）。
 */
public final class WeiboApi {
    public static final String PLATFORM = "wb";
    public static final String UA = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36";
    public static final String REFERER = "https://m.weibo.cn/";
    public static final String CONTAINER = "102803";   // 首页「推荐」（未登录会被要求登录）
    public static final String[][] CATEGORIES = {
        {"热门","102803"},{"榜单","102803_ctg1_8999_-_ctg1_8999_home"},{"同城","102803_2222"},
        {"社会","102803_ctg1_4188_-_ctg1_4188"},{"科技","102803_ctg1_2088_-_ctg1_2088"},
        {"明星","102803_ctg1_4288_-_ctg1_4288"},{"电影","102803_ctg1_3288_-_ctg1_3288"},
        {"音乐","102803_ctg1_5288_-_ctg1_5288"},{"数码","102803_ctg1_5088_-_ctg1_5088"},
        {"汽车","102803_ctg1_5188_-_ctg1_5188"},{"游戏","102803_ctg1_4888_-_ctg1_4888"}};
    private static final String API = "https://m.weibo.cn/api/container/getIndex?containerid=" + CONTAINER + "&openApp=0";

    public static volatile String container = CONTAINER;   // v12.1: 当前分类 gid
    private String cookie = "";
    private String sinceId = "";
    private int rounds = 0;

    public void setCookie(String c) { cookie = c == null ? "" : c.trim(); }

    public static Map<String, String> headers(String cookie) {
        Map<String, String> h = Http.map(
                "User-Agent", UA,
                "Referer", REFERER,
                "Accept", "application/json, text/plain, */*",
                "X-Requested-With", "XMLHttpRequest",
                "MWeibo-Pwa", "1",
                "Accept-Language", "zh-CN,zh;q=0.9");
        if (cookie != null && !cookie.isEmpty()) h.put("Cookie", cookie);
        return h;
    }

    /** Blocking. Returns the next page of video weibo; throws FeedError with needLogin when signed out / expired. */
    public List<Item> feed() throws Exception {
        if (cookie.isEmpty()) {
            throw new FeedError("微博推荐流需要登录：点下方「去登录微博」或到 我的 → Cookie → 微博 登录后再来", true);
        }
        String url = "https://m.weibo.cn/api/container/getIndex?containerid=" + container + "&openApp=0" + (sinceId.isEmpty() ? "" : "&since_id=" + sinceId);
        long t0 = android.os.SystemClock.elapsedRealtime();
        Http.Resp r = Http.get(url, headers(cookie));
        long ms = android.os.SystemClock.elapsedRealtime() - t0;
        if (r.code != 200) {
            try { Diag.dlog("wb", "feed", "http=" + r.code + " in " + ms + "ms"); } catch (Throwable ignored) {}
            throw new FeedError("微博接口返回 HTTP " + r.code + "，点这里重试", false);
        }
        String body = r.body == null ? "" : r.body;
        JSONObject j;
        try { j = new JSONObject(body); } catch (Throwable t) {
            try { Diag.dlog("wb", "feed", "not json len=" + body.length() + " in " + ms + "ms"); } catch (Throwable ignored) {}
            throw new FeedError("微博返回的不是数据（可能被跳到了登录/验证页），请重新登录微博", true);
        }
        int ok = j.optInt("ok", -1);
        boolean hasCookieField = Cookies.loginKeyFoundPublic(PLATFORM, cookie) != null;
        if (ok != 1) {
            String redir = j.optString("url", "");
            try { Diag.dlog("wb", "feed", "ok=" + ok + " redirect=" + (redir.contains("passport") ? "passport" : (redir.isEmpty() ? "-" : "other")) + " loginField=" + hasCookieField + " in " + ms + "ms"); } catch (Throwable ignored) {}
            if (ok == -100 || redir.contains("passport") || redir.contains("signin") || ok == 0) {
                throw new FeedError(hasCookieField ? "微博登录已失效，点下方「重新登录」再试" : "微博推荐流需要登录：点下方「去登录微博」或到 我的 → Cookie → 微博 登录后再来", true);
            }
            throw new FeedError("微博接口返回 ok=" + ok + "，点这里重试", false);
        }
        List<Item> out = parse(body, new String[1]);
        String ns = "";
        JSONObject data = j.optJSONObject("data");
        if (data != null) {
            JSONObject info = data.optJSONObject("cardlistInfo");
            if (info != null) ns = info.optString("since_id", "");
        }
        if (!ns.isEmpty()) sinceId = ns;
        rounds++;
        try { Diag.dlog("wb", "feed", "ok items=" + out.size() + " page=" + rounds + " since=" + (ns.isEmpty() ? "-" : "y") + " in " + ms + "ms"); } catch (Throwable ignored) {}
        return out;
    }

    /** 隐藏 WebView 截到的同一接口 JSON（没有游标，只解析条目）。 */
    public static List<Item> parseWebBody(String body) {
        if (body == null) return new ArrayList<Item>();
        return parse(body, null);
    }

    /** Parses cards[] -> mblog with page_info.type == "video". nextSince[0] (optional) receives cardlistInfo.since_id. */
    public static List<Item> parse(String body, String[] nextSince) {
        List<Item> out = new ArrayList<Item>();
        if (body == null || body.isEmpty()) return out;
        JSONObject j;
        try { j = new JSONObject(body); } catch (Throwable t) { return out; }
        JSONObject data = j.optJSONObject("data");
        if (data == null) return out;
        if (nextSince != null && nextSince.length > 0) {
            JSONObject info = data.optJSONObject("cardlistInfo");
            if (info != null) nextSince[0] = info.optString("since_id", "");
        }
        collect(data.optJSONArray("cards"), out, 0);
        return out;
    }

    private static void collect(JSONArray cards, List<Item> out, int depth) {
        if (cards == null || depth > 3) return;
        for (int i = 0; i < cards.length(); i++) {
            JSONObject card = cards.optJSONObject(i);
            if (card == null) continue;
            JSONObject mblog = card.optJSONObject("mblog");
            if (mblog != null) {
                Item it = itemOf(mblog);
                if (it != null) out.add(it);
            }
            JSONArray group = card.optJSONArray("card_group");
            if (group != null) collect(group, out, depth + 1);
        }
    }

    private static Item itemOf(JSONObject mblog) {
        try {
            JSONObject page = mblog.optJSONObject("page_info");
            if (page == null) return null;
            String type = page.optString("type", "");
            if (!"video".equals(type) && page.optJSONObject("media_info") == null) return null;
            String url = pickUrl(page);
            if (url == null || url.isEmpty()) return null;
            Item it = new Item();
            it.platform = PLATFORM;
            it.id = "wb" + mblog.optString("id", "");
            if (it.id.length() <= 2) return null;
            String txt = clean(mblog.optString("text", mblog.optString("longText", "")));
            JSONObject pi = page.optJSONObject("page_info") == null ? null : page;
            String title = pi != null ? clean(pi.optString("title", pi.optString("content2", ""))) : "";
            it.title = !txt.isEmpty() ? txt : title;
            JSONObject user = mblog.optJSONObject("user");
            if (user != null) {
                it.author = user.optString("screen_name", "");
                it.avatarUrl = user.optString("avatar_hd", user.optString("profile_image_url", ""));
                it.authorId = "";   // 微博暂不支持博主主页 / 搜索
            }
            it.playUrl = url;
            String pic = page.optString("page_pic", "");
            if (pic.isEmpty() || pic.startsWith("//") || pic.startsWith("https://pagead")) {
                JSONObject ppi = page.optJSONObject("page_pic_info");
                pic = ppi == null ? "" : ppi.optString("pic_big", ppi.optString("url", ""));
            }
            if (pic.startsWith("//")) pic = "https:" + pic;
            it.coverUrl = pic;
            it.diggCount = mblog.optLong("attitudes_count", -1);
            it.commentCount = mblog.optLong("comments_count", -1);
            return it;
        } catch (Throwable t) {
            return null;
        }
    }

    /** mp4 优先（MediaPlayer 最稳），实在没有才用 m3u8 stream_url。 */
    static String pickUrl(JSONObject page) {
        JSONObject mi = page.optJSONObject("media_info");
        JSONObject urls = page.optJSONObject("urls");
        String[] mp4 = { "mp4_720p_mp4", "mp4_hd_url", "mp4_sd_url", "mp4_ld_mp4", "mp4_low_mp4" };
        String[] keys = { "mp4_720p_mp4", "mp4_hd_url", "mp4_sd_url", "mp4_ld_mp4", "mp4_low_mp4", "mp4_720p_mp4_url" };
        if (mi != null) {
            for (String k : keys) {
                String v = mi.optString(k, "");
                if (v.startsWith("http")) return v;
            }
        }
        if (urls != null) {
            for (String k : mp4) {
                String v = urls.optString(k, "");
                if (v.startsWith("http")) return v;
            }
        }
        if (mi != null) {
            String[] s = { "stream_url_hd", "stream_url", "hd_url" };
            for (String k : s) {
                String v = mi.optString(k, "");
                if (v.startsWith("http")) return v;
            }
        }
        // v6.2 末路：video_info 里的 m3u8（部分视频 page_info 被精简时会放在这里）
        String v = page.optString("stream_url", "");
        if (v.startsWith("http")) return v;
        return "";
    }

    static String clean(String s) {
        if (s == null || s.isEmpty()) return "";
        try { s = Html.fromHtml(s).toString(); } catch (Throwable ignored) {}
        s = s.replace("\u00a0", " ").replace('\n', ' ').replace('\r', ' ').trim();
        while (s.contains("  ")) s = s.replace("  ", " ");
        if (s.length() > 120) s = s.substring(0, 120) + "…";
        return s;
    }
}
