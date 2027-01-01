package com.sanhe.sv.net;

import com.sanhe.sv.auth.Cookies;
import com.sanhe.sv.diag.Diag;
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
    /** v6.1: 300011 = 这个小红书账号本身被风控，重登同一账号也不会恢复 */
    public static final String MSG_RISK_300011 = "该小红书账号被风控（300011），换一个账号登录可恢复";

    // v6.1: 风控 & 换号登录次数（只记次数，不记任何 cookie 值）
    private static final String RISK_PREF = "sv_xhs_risk";

    public static synchronized int note300011() {
        int n = 0, r = 0;
        try {
            android.content.Context ctx = com.sanhe.sv.data.Store.appContext();
            if (ctx != null) {
                android.content.SharedPreferences sp = ctx.getSharedPreferences(RISK_PREF, android.content.Context.MODE_PRIVATE);
                n = sp.getInt("hit_300011", 0) + 1;
                r = sp.getInt("relogin_attempts", 0);
                sp.edit().putInt("hit_300011", n).apply();
            }
        } catch (Throwable ignored) {}
        try { Diag.dlog("xhs", "risk", "300011 hit count=" + n + " reloginAttempts=" + r); } catch (Throwable ignored) {}
        return n;
    }

    public static synchronized int noteRelogin() {
        int n = 0, r = 0;
        try {
            android.content.Context ctx = com.sanhe.sv.data.Store.appContext();
            if (ctx != null) {
                android.content.SharedPreferences sp = ctx.getSharedPreferences(RISK_PREF, android.content.Context.MODE_PRIVATE);
                r = sp.getInt("relogin_attempts", 0) + 1;
                n = sp.getInt("hit_300011", 0);
                sp.edit().putInt("relogin_attempts", r).apply();
            }
        } catch (Throwable ignored) {}
        try { Diag.dlog("xhs", "risk", "relogin attempt #" + r + " (old xhs cookie cleared first) 300011hits=" + n); } catch (Throwable ignored) {}
        return r;
    }

    public static synchronized int reloginAttempts() {
        try {
            android.content.Context ctx = com.sanhe.sv.data.Store.appContext();
            if (ctx != null) return ctx.getSharedPreferences(RISK_PREF, android.content.Context.MODE_PRIVATE).getInt("relogin_attempts", 0);
        } catch (Throwable ignored) {}
        return 0;
    }

    private static boolean isRisk(String msg) { return msg != null && (msg.indexOf("300011") >= 0 || msg.indexOf("风控") >= 0); }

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
        if (Cookies.loginKeyFoundPublic(PLATFORM, ck) == null) {
            // v16.4: 去掉了「带 a1/webId 就放行」的分支。原因：游客 Cookie 被放行后会直接进 stateFeed()
            // 走 SSR，而 /explore 对游客 302 -> /login，SSR 里没有 noteCard/masterUrl，必然 0 条并抛登录错误，
            // 导致真正的游客兜底 tryGuestWeb()（隐藏 WebView 让页面自己签名）永远执行不到。
            // 现在统一抛「无登录态」，由 feed() 的 catch 走 tryGuestWeb() -> tryGuest() 兜底。
            throw new XhsError("小红书的 Cookie 不是登录态（游客会话）：请到 我的 → Cookie → 小红书 → 去登录，登录成功后会自动返回", true);
        }
    }

    /** Maps an API error code onto the message shown on the page. */
    private static XhsError errorFor(int code, String msg) {
        String m = msg == null ? "" : msg;
        if (code == -100 || code == -101 || m.contains("登录") || m.toLowerCase().contains("login"))
            return new XhsError("小红书登录已过期，请到 我的→Cookie 重新登录", true);
        if (code == 300013 || code == 300015 || m.toLowerCase().contains("expired"))
            return new XhsError("小红书登录已过期，请到 我的→Cookie 重新登录", true);
        if (code == 300011 || m.contains("账号存在异常") || m.contains("账号异常")) {
            // v6.1: 300011 是这个账号被风控，重新登录同一账号没用 —— 明确说清楚，并引导「换账号登录」
            int n = note300011();
            return new XhsError(MSG_RISK_300011 + "（已遇到 " + n + " 次，重登当前账号无效）", true);
        }
        return new XhsError("小红书接口需要签名校验（x-s/x-t），网页版也没抓到视频列表（code " + code + "）", false);
    }

    /**
     * 推荐流。v5.0: 先走网页版自己签名（XhsWebFeed：隐藏 WebView 打开 xiaohongshu.com/explore，页面自己发签好名的
     * homefeed 请求，我们只截它的响应 JSON）；网页版拿不到时才退回直连接口（未签名，通常 code -1）。
     */
    public List<Item> feed() throws Exception {
        try {
            requireLogin();
        } catch (XhsError le) {
            // v9.1: 没有登录态 -> 先走真游客（隐藏 WebView 不带 cookie 打开 explore，页面自己种 cookie/签名，
            // 和电脑端未登录浏览同一条路），再退 SSR 游客，拿不到才提示登录
            dx("guest", "no login state -> try guest webview first: " + le.getMessage());
            List<Item> g = tryGuestWeb();
            if (g != null && !g.isEmpty()) return g;
            g = tryGuest();
            if (g != null && !g.isEmpty()) return g;
            throw le;
        }
        // v5.5: ① 同域 SSR 数据 —— GET /explore（带 cookie），解析 HTML 里的 window.__INITIAL_STATE__（home.notes）。
        //   不依赖 edith.xiaohongshu.com（v5.4 日志里那台机子 DNS 解析失败），也不需要自己算 x-s 签名。
        try {
            List<Item> st = stateFeed();
            if (st != null && !st.isEmpty()) {
                Diag.log("XhsWeb", "state feed ok items=" + st.size());
                Diag.dlog("xhs", "feed", "source=state items=" + st.size());
                probeCdn(st.get(0).playUrl);
                return st;
            }
            Diag.dlog("xhs", "feed", "source=state -> 0 items, next hidden webview");
        } catch (XhsError e) {
            // v6.1: SSR 被拒（300011 风控 / 登录墙）-> 先试游客匿名会话兜底
            dx("guest", "state feed refused (" + e.getMessage() + ") -> try guest");
            List<Item> g = tryGuest();
            if (g != null && !g.isEmpty()) return g;
            throw e;
        } catch (Throwable t) {
            Diag.dlog("xhs", "feed", "state failed " + t);
        }
        // v5.0: ② 走网页版自己签名（隐藏 WebView 打开 /explore，页面发签好名的 homefeed，我们截响应 JSON）
        // v6.0: 等待从 12s 收紧到 7s，并且网页补发被接口明确拒绝（如 300011 账号异常）时立即结束
        String web = null;
        try { web = com.sanhe.sv.net.XhsWebFeed.nextFeedJson(7000L); } catch (Throwable t) { web = null; Diag.dlog("xhs", "feed", "webview failed " + t); }
        if (web == null && com.sanhe.sv.net.XhsWebFeed.lastWasLoginRedirect()) {
            // v5.1: 页面被跳到登录墙 = cookie 不是登录态（游客/过期）。直连接口在未登录下必然失败，直接如实提示，不再空等。
            throw new XhsError("小红书要求重新登录：当前 Cookie 不是登录态或已过期。请到 我的 → Cookie → 小红书 → 去登录，登录成功会自动返回（不要用游客状态）", true);
        }
        // v6.0: ③ 网页里的 __INITIAL_STATE__（页面自己 JSON.stringify 出来的，能正确处理 undefined / new Set）
        if (web == null) {
            String sj = com.sanhe.sv.net.XhsWebFeed.lastStateJson();
            if (sj != null && !sj.isEmpty()) {
                try {
                    List<Item> ws = parseState(sj);
                    dx("state", "webview dump parsed videos=" + (ws == null ? 0 : ws.size()));
                    if (ws != null && !ws.isEmpty()) {
                        Diag.log("XhsWeb", "state(webview) feed ok items=" + ws.size());
                        probeCdn(ws.get(0).playUrl);
                        return ws;
                    }
                } catch (Throwable t) { dx("state", "webview dump parse failed " + t); }
            }
            // v6.0: 接口明确拒绝（账号异常 / 登录失效）→ 直接给出真实原因 + 重新登录入口，不再走注定失败的直连
            String fc = com.sanhe.sv.net.XhsWebFeed.lastFailCode();
            if (fc != null && !fc.isEmpty() && !"0".equals(fc) && !"-99".equals(fc) && !"-98".equals(fc)) {
                int code = -1;
                try { code = Integer.parseInt(fc); } catch (Throwable ignored) {}
                String fm = com.sanhe.sv.net.XhsWebFeed.lastFailMsg();
                dx("feed", "webview homefeed refused http=" + com.sanhe.sv.net.XhsWebFeed.lastFailHttp() + " code=" + code + " msg=" + fm);
                XhsError xe = errorFor(code, fm);
                if (isRisk(xe.getMessage())) {
                    List<Item> g = tryGuest();
                    if (g != null && !g.isEmpty()) return g;
                }
                throw xe;
            }
            String pe = com.sanhe.sv.net.XhsWebFeed.lastNameError();
            if (pe != null && !pe.isEmpty()) throw new XhsError("小红书打开失败：" + pe + "，请检查网络后点这里重试", false);
        }
        if (web != null && !web.isEmpty()) {
            try {
                List<Item> got = parseText(web, "data", "feeds", true);
                Diag.dlog("xhs", "feed", "source=webview items=" + (got == null ? -1 : got.size()));
                if (got != null && !got.isEmpty()) {
                    Diag.log("XhsWeb", "feed ok items=" + got.size());
                    probeCdn(got.get(0).playUrl);
                    return got;
                }
            } catch (Throwable t) {
                Diag.log("XhsWeb", "parse failed " + t);
                Diag.dlog("xhs", "feed", "webview parse failed " + t);
            }
        }
        // v5.5: ④ 直连接口（未签名，通常 code -1）
        Diag.log("XhsWeb", "web feed empty, trying direct api");
        Diag.dlog("xhs", "feed", "source=direct (webview got nothing)");
        try {
            List<Item> got = feedDirect();
            Diag.dlog("xhs", "feed", "source=direct items=" + (got == null ? -1 : got.size()));
            return got;
        } catch (XhsError e) {
            // v6.0: 直连也失败时优先报网页补发拿到的真实原因（否则网页版又只能给模糊提示）
            String fc = com.sanhe.sv.net.XhsWebFeed.lastFailCode();
            if (fc != null && !fc.isEmpty() && !"0".equals(fc) && !"-99".equals(fc) && !"-98".equals(fc)) {
                int code = -1;
                try { code = Integer.parseInt(fc); } catch (Throwable ignored) {}
                XhsError xe = errorFor(code, com.sanhe.sv.net.XhsWebFeed.lastFailMsg());
                if (isRisk(xe.getMessage())) {
                    List<Item> g = tryGuest();
                    if (g != null && !g.isEmpty()) return g;
                }
                throw xe;
            }
            if (web == null) throw new XhsError("小红书网页版没返回视频列表（可能网页改版了，或接口被风控拒绝 code " + (e.getMessage() == null ? "?" : e.getMessage()) + "）。可到 我的→Cookie→小红书 重新登录后再试，或点这里重试", false);
            throw e;
        }
    }

    // ---------------- v6.1: 游客兜底（匿名 web_session 030037… + explore/搜索入口 SSR） ----------------

    /** 游客兜底入口：explore 首页 → 搜索页 → 频道 explore（都只读页面 SSR 里的 __INITIAL_STATE__，不调需要签名的接口）。 */
    private static final String[] GUEST_ENTRIES = {
            "https://www.xiaohongshu.com/",
            "https://www.xiaohongshu.com/explore",
            "https://www.xiaohongshu.com/search_result?keyword=%E7%BE%8E%E9%A3%9F&source=web_explore_feed",
            "https://www.xiaohongshu.com/explore?channel_id=homefeed.food_v2"
    };

    private static volatile boolean guestBusy = false;

    static String randHex(int n) {
        try {
            java.security.SecureRandom r = new java.security.SecureRandom();
            StringBuilder sb = new StringBuilder(n);
            for (int i = 0; i < n; i++) sb.append("0123456789abcdef".charAt(r.nextInt(16)));
            return sb.toString();
        } catch (Throwable t) { return "00000000000000000000000000000000".substring(0, Math.min(n, 32)); }
    }

    /** 匿名 web_session：030037 开头 + 48 位十六进制（小红书游客会话的格式）。 */
    static String anonSession() { return "030037" + randHex(48); }

    /**
     * v6.1: 游客兜底。用一次性匿名 web_session（030037…）分别 GET explore / 搜索页 / 频道页，
     * 解析 HTML 里的 __INITIAL_STATE__，能拿到可播的视频笔记就返回，拿不到返回 null（不编造任何数据）。
     */
    public static List<Item> tryGuest() {
        if (guestBusy) return null;
        guestBusy = true;
        String old = com.sanhe.sv.net.XhsWebFeed.cookieOverride;
        try {
            // v9.1: 不再编造 cookie（指纹对不上被风控）；空手访问，靠 fetchExplore 的 cookie 罐接住服务器种的真游客 cookie
            dx("guest", "try SSR guest with empty hands (server sets real guest cookies, jar keeps them)");
            com.sanhe.sv.net.XhsWebFeed.cookieOverride = "";
            for (int i = 0; i < GUEST_ENTRIES.length; i++) {
                long t0 = android.os.SystemClock.uptimeMillis();
                com.sanhe.sv.net.XhsWebFeed.HtmlResult hr = com.sanhe.sv.net.XhsWebFeed.fetchExplore(GUEST_ENTRIES[i], 6000);
                String fu = hr.finalUrl == null ? "" : hr.finalUrl;
                int hlen = hr.html == null ? 0 : hr.html.length();
                boolean hasState = hlen > 0 && hr.html.indexOf("__INITIAL_STATE__") >= 0;
                dx("guest", "entry#" + i + " HTTP " + hr.code + " final=" + Diag.urlForLog(fu) + " hops=" + hr.hops + " len=" + hlen
                        + " hasState=" + hasState + " loginWall=" + fu.contains("/login")
                        + (hr.error.isEmpty() ? "" : " err=" + hr.error) + " in " + (android.os.SystemClock.uptimeMillis() - t0) + "ms");
                if (!hasState) continue;
                String raw = extractInitialState(hr.html);
                if (raw == null) { dx("guest", "entry#" + i + " no __INITIAL_STATE__ object"); continue; }
                List<Item> got = parseState(raw);
                if (got != null && !got.isEmpty()) {
                    Diag.log("XhsWeb", "guest feed ok items=" + got.size() + " via entry#" + i);
                    dx("guest", "OK items=" + got.size() + " via entry#" + i + " (guest mode: anonymous web_session, not logged in)");
                    probeCdn(got.get(0).playUrl);
                    return got;
                }
            }
            dx("guest", "all " + GUEST_ENTRIES.length + " guest entries gave no playable video");
            return null;
        } catch (Throwable t) {
            dx("guest", "failed " + t);
            return null;
        } finally {
            com.sanhe.sv.net.XhsWebFeed.cookieOverride = old;
            guestBusy = false;
        }
    }

    /** v9.1: 真游客 WebView：不注入 cookie 打开 explore，截页面自己发的 homefeed / __INITIAL_STATE__。 */
    public static List<Item> tryGuestWeb() {
        try {
            com.sanhe.sv.net.XhsWebFeed.guestMode = true;
            String web = null;
            try { web = com.sanhe.sv.net.XhsWebFeed.nextFeedJson(9000L); } catch (Throwable t) { dx("guest", "webview failed " + t); }
            if (web != null && !web.isEmpty()) {
                // v16.4: 页面自己发的可能是 /v1/feed 详情（data.items）也可能是 /v1/homefeed（data.feeds）
                List<Item> got = null;
                try { got = parseText(web, "data", "items", true); } catch (Throwable ignored) {}
                if (got == null || got.isEmpty()) {
                    try { got = parseText(web, "data", "feeds", true); } catch (Throwable ignored) {}
                }
                if (got != null && !got.isEmpty()) {
                    Diag.log("XhsWeb", "guest webview feed ok items=" + got.size());
                    dx("guest", "OK webview items=" + got.size());
                    probeCdn(got.get(0).playUrl);
                    return got;
                }
            }
            String sj = com.sanhe.sv.net.XhsWebFeed.lastStateJson();
            if (sj != null && !sj.isEmpty()) {
                List<Item> ws = parseState(sj);
                if (ws != null && !ws.isEmpty()) {
                    Diag.log("XhsWeb", "guest webview state ok items=" + ws.size());
                    dx("guest", "OK webview state items=" + ws.size());
                    probeCdn(ws.get(0).playUrl);
                    return ws;
                }
            }
            dx("guest", "webview gave nothing loginWall=" + com.sanhe.sv.net.XhsWebFeed.lastWasLoginRedirect()
                    + " failCode=" + com.sanhe.sv.net.XhsWebFeed.lastFailCode());
            return null;
        } catch (Throwable t) {
            dx("guest", "webview try failed " + t);
            return null;
        } finally {
            com.sanhe.sv.net.XhsWebFeed.guestMode = false;
        }
    }

    /** v9.9: 隐藏网页打开游客可进的入口页（搜索/RED），截页面接口数据解析视频。 */
    public static List<Item> tryGuestWebUrl(String url) { return tryGuestWebUrl(url, null); }

    public static List<Item> tryGuestWebUrl(String url, String apiMode) {
        try {
            com.sanhe.sv.net.XhsWebFeed.guestMode = true;
            com.sanhe.sv.net.XhsWebFeed.guestTarget = url;
            com.sanhe.sv.net.XhsWebFeed.guestApi = apiMode;
            com.sanhe.sv.net.XhsWebFeed.reset();
            String web = null;
            try { web = com.sanhe.sv.net.XhsWebFeed.nextFeedJson(10000L); } catch (Throwable t) { dx("guest", "weburl failed " + t); }
            if (web != null && !web.isEmpty()) {
                List<Item> got = null;
                try { got = parseText(web, "data", "items", true); } catch (Throwable ignored) {}
                if (got == null || got.isEmpty()) { try { got = parseText(web, "data", "feeds", true); } catch (Throwable ignored) {} }
                if (got == null || got.isEmpty()) { try { got = parseState(web); } catch (Throwable ignored) {} }
                dx("guest", "weburl " + url + " captured parsed=" + (got == null ? 0 : got.size()));
                if (got != null && !got.isEmpty()) { probeCdn(got.get(0).playUrl); return got; }
            }
            String sj = com.sanhe.sv.net.XhsWebFeed.lastStateJson();
            if (sj != null && !sj.isEmpty()) {
                List<Item> ws = parseState(sj);
                dx("guest", "weburl state parsed=" + (ws == null ? 0 : ws.size()));
                if (ws != null && !ws.isEmpty()) { probeCdn(ws.get(0).playUrl); return ws; }
            }
            return null;
        } catch (Throwable t) {
            dx("guest", "weburl try failed " + t);
            return null;
        } finally {
            com.sanhe.sv.net.XhsWebFeed.guestMode = false;
            com.sanhe.sv.net.XhsWebFeed.guestTarget = null;
            com.sanhe.sv.net.XhsWebFeed.guestApi = null;
        }
    }

    /** v9.8: 调试用：SSR 抓任意入口页解析视频（搜索页/RED频道/笔记页等游客可开的页面）。 */
    public static List<Item> tryGuestEntry(String url) {
        String old = com.sanhe.sv.net.XhsWebFeed.cookieOverride;
        try {
            com.sanhe.sv.net.XhsWebFeed.cookieOverride = "";
            com.sanhe.sv.net.XhsWebFeed.HtmlResult hr = com.sanhe.sv.net.XhsWebFeed.fetchExplore(url, 8000);
            String fu = hr.finalUrl == null ? "" : hr.finalUrl;
            int hlen = hr.html == null ? 0 : hr.html.length();
            dx("guest", "entry " + url + " HTTP " + hr.code + " final=" + com.sanhe.sv.diag.Diag.urlForLog(fu)
                    + " len=" + hlen + " hasState=" + (hlen > 0 && hr.html.indexOf("__INITIAL_STATE__") >= 0)
                    + " hasMaster=" + (hlen > 0 && hr.html.indexOf("masterUrl") >= 0));
            if (hlen == 0) return null;
            String raw = extractInitialState(hr.html);
            if (raw == null) return null;
            List<Item> got = parseState(raw);
            dx("guest", "entry parsed videos=" + (got == null ? 0 : got.size()));
            return got;
        } catch (Throwable t) {
            dx("guest", "entry failed " + t);
            return null;
        } finally {
            com.sanhe.sv.net.XhsWebFeed.cookieOverride = old;
        }
    }

    /** v11.0: 必应搜索小红书笔记链接（带 xsec_token），再 SSR 打开笔记页解析视频。 */
    public static List<Item> tryBing() {
        String old = com.sanhe.sv.net.XhsWebFeed.cookieOverride;
        try {
            com.sanhe.sv.net.XhsWebFeed.cookieOverride = "";
            String q = java.net.URLEncoder.encode("site:xiaohongshu.com/explore 美食 视频", "UTF-8");
            com.sanhe.sv.net.XhsWebFeed.HtmlResult hr = com.sanhe.sv.net.XhsWebFeed.fetchExplore("https://www.bing.com/search?q=" + q, 10000);
            String html = hr.html == null ? "" : hr.html;
            dx("bing", "HTTP " + hr.code + " len=" + html.length());
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("xiaohongshu\\.com/(?:explore|discovery/item)/([0-9a-f]{24})[^\"'<> ]*").matcher(html);
            java.util.LinkedHashSet<String> ids = new java.util.LinkedHashSet<String>();
            String firstFull = null;
            while (m.find() && ids.size() < 10) { ids.add(m.group(1)); if (firstFull == null) firstFull = m.group(0); }
            dx("bing", "note ids=" + ids.size() + " first=" + (firstFull == null ? "none" : firstFull.substring(0, Math.min(120, firstFull.length()))));
            for (String id : ids) {
                List<Item> got = tryGuestEntry("https://www.xiaohongshu.com/explore/" + id + "?xsec_source=pc_search");
                if (got != null && !got.isEmpty()) return got;
            }
            return null;
        } catch (Throwable t) {
            dx("bing", "failed " + t);
            return null;
        } finally {
            com.sanhe.sv.net.XhsWebFeed.cookieOverride = old;
        }
    }

    /** v11.0: 手机版 UA 打开发现页 SSR。 */
    public static List<Item> tryMobile() {
        try {
            com.sanhe.sv.net.XhsWebFeed.uaOverride = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";
            List<Item> got = tryGuestEntry("https://www.xiaohongshu.com/explore");
            if (got == null || got.isEmpty()) got = tryGuestEntry("https://www.xiaohongshu.com/discovery/item/6b10f0fd000000002903db0b");
            return got;
        } finally {
            com.sanhe.sv.net.XhsWebFeed.uaOverride = null;
        }
    }

    /** v11.8: 分享短链 -> discovery/item 带 xsec_token -> SSR 解析视频。 */
    public static List<Item> tryShareLinks(String[] codes) {
        for (String code : codes) {
            try {
                com.sanhe.sv.net.XhsWebFeed.HtmlResult hr = com.sanhe.sv.net.XhsWebFeed.fetchExplore("https://xhslink.com/o/" + code, 8000);
                String fu = hr.finalUrl == null ? "" : hr.finalUrl;
                dx("share", code + " -> " + com.sanhe.sv.diag.Diag.urlForLog(fu) + " len=" + (hr.html == null ? 0 : hr.html.length())
                        + " master=" + (hr.html != null && hr.html.contains("masterUrl")));
                if (hr.html != null && hr.html.contains("__INITIAL_STATE__")) {
                    String raw = extractInitialState(hr.html);
                    if (raw != null) {
                        List<Item> got = parseState(raw);
                        dx("share", code + " parsed=" + (got == null ? 0 : got.size()));
                        if (got != null && !got.isEmpty()) return got;
                    }
                }
            } catch (Throwable t) { dx("share", code + " failed " + t); }
        }
        return null;
    }

    private static void dx(String tag, String msg) { try { Diag.dlog("xhs", tag, msg); } catch (Throwable ignored) {} }

    /**
     * v5.5: 同域 SSR 推荐流。GET https://www.xiaohongshu.com/explore（带登录 cookie + 电脑 UA），
     * 页面 HTML 里自带 window.__INITIAL_STATE__（SSR 的首屏数据），home.notes / note.noteData.data.notes 就是首屏笔记。
     * 被跳到 /login 或页面没有登录态 -> 抛 XhsError(needLogin) 或返回空。
     */
    private List<Item> stateFeed() throws Exception {
        XhsWebFeed.HtmlResult hr = XhsWebFeed.fetchExplore("https://www.xiaohongshu.com/explore", 7000);
        if (hr == null) return null;
        String fu = hr.finalUrl == null ? "" : hr.finalUrl;
        boolean loginWall = fu.contains("/login");
        int hlen = hr.html == null ? 0 : hr.html.length();
        boolean hasState = hlen > 0 && hr.html.indexOf("__INITIAL_STATE__") >= 0;
        dx("state", "HTTP " + hr.code + " final=" + Diag.urlForLog(fu) + " hops=" + hr.hops + " len=" + hlen + " hasState=" + hasState + " loginWall=" + loginWall + (hr.error.isEmpty() ? "" : " err=" + hr.error));
        if (loginWall) throw new XhsError("小红书要求重新登录：当前 Cookie 不是登录态或已过期。请到 我的 → Cookie → 小红书 → 去登录，登录成功会自动返回（不要用游客状态）", true);
        if (!hasState) return null;
        String raw = extractInitialState(hr.html);
        if (raw == null) { dx("state", "no __INITIAL_STATE__ object in html"); return null; }
        dx("state", "__INITIAL_STATE__ len=" + raw.length() + " hasUndefined=" + (raw.indexOf("undefined") >= 0));
        return parseState(raw);
    }

    /**
     * v6.0: 解析 __INITIAL_STATE__ 文本（原生从 HTML 抽出来的，或隐藏网页里 JSON.stringify 出来的）。
     * 页面原文是 JS 对象字面量：含 undefined、new Set([...]) 等 JSON 不认的写法，先清洗再交给 JSONObject。
     */
    static List<Item> parseState(String raw) throws Exception {
        if (raw == null || raw.isEmpty()) return null;
        String js = raw.replace(":undefined", ":null").replace(",undefined", ",null").replace("[undefined", "[null");
        js = js.replace("new Set(", "(").replace("new Map(", "(");
        JSONObject root;
        try {
            root = new JSONObject(js);
        } catch (Throwable t) { dx("state", "state json parse failed " + t); return null; }
        JSONArray notes = findNotes(root);
        if (notes == null || notes.length() == 0) {
            // v6.1: 搜索页 / 频道页等其它入口的 state 结构不同 —— 递归找任何能解析出视频笔记的数组
            List<Item> any = collectAny(root);
            dx("state", "no home.notes array; deep-scan collected videos=" + (any == null ? 0 : any.size()));
            return any;
        }
        dx("state", "notes=" + notes.length() + " firstKeys=" + keysOf(notes.optJSONObject(0)));
        List<Item> out = new ArrayList<Item>();
        int skipped = 0;
        for (int i = 0; i < notes.length(); i++) {
            JSONObject o = notes.optJSONObject(i);
            if (o == null) continue;
            Item it = toItem(o, true);
            if (it != null) out.add(it); else skipped++;
        }
        dx("state", "parsed videos=" + out.size() + " skipped(non-video/unparsable)=" + skipped);
        if (!out.isEmpty()) {
            Item f = out.get(0);
            dx("state", "first id=" + f.id + " titleLen=" + (f.title == null ? 0 : f.title.length()) + " authorLen=" + (f.author == null ? 0 : f.author.length()) + " play=" + Diag.urlForLog(f.playUrl) + " cover=" + Diag.urlForLog(f.coverUrl));
        }
        return out;
    }

    /**
     * Pulls the JS object right after `window.__INITIAL_STATE__ =`.
     * v6.0: 先按「到 </script> 为止」截取（比花括号配对稳，不再被字符串里的 } 提前截断——v5.9 日志里
     * 「Unterminated object at character 63608」就是截短了），失败再退回花括号配对（三种引号都认）。
     */
    static String extractInitialState(String html) {
        if (html == null) return null;
        int at = html.indexOf("__INITIAL_STATE__");
        if (at < 0) return null;
        int i = at + "__INITIAL_STATE__".length();
        int n = html.length();
        while (i < n && html.charAt(i) != '{') {
            char ch = html.charAt(i);
            if (ch != ' ' && ch != '\t' && ch != '\r' && ch != '\n' && ch != '=' && ch != ':') break;   // not `= {`
            i++;
        }
        if (i >= n || html.charAt(i) != '{') return null;
        int se = html.indexOf("</script", i);
        if (se > i && se - i < 3 * 1024 * 1024) {
            String cand = html.substring(i, se).trim();
            if (cand.endsWith(";")) cand = cand.substring(0, cand.length() - 1).trim();
            if (cand.length() > 2 && cand.charAt(cand.length() - 1) == '}') return cand;
        }
        int depth = 0; char quote = 0; boolean esc = false;
        for (int j = i; j < n; j++) {
            char ch = html.charAt(j);
            if (quote != 0) {
                if (esc) esc = false;
                else if (ch == '\\') esc = true;
                else if (ch == quote) quote = 0;
                continue;
            }
            if (ch == '"' || ch == '\'' || ch == '`') quote = ch;
            else if (ch == '{') depth++;
            else if (ch == '}') { depth--; if (depth == 0) return html.substring(i, j + 1); }
            if (j - i > 3 * 1024 * 1024) break;
        }
        return null;
    }

    /** Finds the first non-empty notes array among known SSR locations. */
    static JSONArray findNotes(JSONObject root) {
        JSONArray first = null;
        try {
            JSONObject home = root.optJSONObject("home");
            if (home != null) { JSONArray a = home.optJSONArray("notes"); if (a != null) { if (a.length() > 0) return a; first = a; } }
        } catch (Throwable ignored) {}
        try {
            JSONObject note = root.optJSONObject("note");
            JSONObject nd = note == null ? null : note.optJSONObject("noteData");
            JSONObject data = nd == null ? null : nd.optJSONObject("data");
            JSONArray a = data == null ? null : data.optJSONArray("notes");
            if (a != null) { if (a.length() > 0) return a; if (first == null) first = a; }
        } catch (Throwable ignored) {}
        try {
            JSONObject nd = root.optJSONObject("noteData");
            JSONObject data = nd == null ? null : nd.optJSONObject("data");
            JSONArray a = data == null ? null : data.optJSONArray("notes");
            if (a != null) { if (a.length() > 0) return a; if (first == null) first = a; }
        } catch (Throwable ignored) {}
        return first;
    }

    /** v6.1: 深度遍历 __INITIAL_STATE__，收集任何能解析成可播视频笔记的数组（搜索页/频道页/推荐流通用）。 */
    static List<Item> collectAny(Object node) {
        List<Item> out = new ArrayList<Item>();
        java.util.HashSet<String> seen = new java.util.HashSet<String>();
        try {
            java.util.ArrayDeque<Object> q = new java.util.ArrayDeque<Object>();
            q.add(node);
            int visited = 0;
            while (!q.isEmpty() && visited++ < 4000) {
                Object cur = q.poll();
                if (cur instanceof JSONObject) {
                    JSONObject o = (JSONObject) cur;
                    JSONArray a = null;
                    try { a = o.optJSONArray("notes"); } catch (Throwable ignored) {}
                    if (a != null) pushArray(a, out, seen, q);
                    else {
                        java.util.Iterator<String> it = o.keys();
                        while (it.hasNext()) {
                            String k = it.next();
                            if ("user".equals(k) || "comments".equals(k) || "imageList".equals(k) || "image_list".equals(k)) continue;
                            Object v = o.opt(k);
                            if (v instanceof JSONObject || v instanceof JSONArray) q.add(v);
                        }
                    }
                } else if (cur instanceof JSONArray) {
                    JSONArray a = (JSONArray) cur;
                    if (!pushArray(a, out, seen, q)) {
                        for (int i = 0; i < a.length() && i < 60; i++) {
                            Object v = a.opt(i);
                            if (v instanceof JSONObject || v instanceof JSONArray) q.add(v);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    /** Tries to read the array's objects as notes; returns true when at least one item was a video note. */
    private static boolean pushArray(JSONArray a, List<Item> out, java.util.HashSet<String> seen, java.util.ArrayDeque<Object> q) {
        boolean any = false;
        try {
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o == null) continue;
                JSONObject card = obj(o, "note_card", "noteCard", "noteCardInfo");
                if (card != null || o.has("id") || o.has("note_id") || o.has("noteId")) {
                    Item it = toItem(o, true);
                    if (it != null && it.playUrl != null && !it.playUrl.isEmpty() && seen.add(it.id)) { out.add(it); any = true; }
                }
            }
        } catch (Throwable ignored) {}
        return any;
    }

    private static String keysOf(JSONObject o) {
        if (o == null) return "(null)";
        StringBuilder sb = new StringBuilder();
        try {
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) { if (sb.length() > 0) sb.append(','); sb.append(it.next()); }
        } catch (Throwable ignored) {}
        return sb.toString();
    }

    /** v5.5: 给日志用的 CDN 探测：解析播放地址的域名，再发一个 Range 0-1023 的 GET 看通不通（只记状态码 / 耗时）。 */
    private static void probeCdn(final String url) {
        if (url == null || url.isEmpty()) return;
        try {
            new Thread(new Runnable() { @Override public void run() {
                long t0 = android.os.SystemClock.uptimeMillis();
                try {
                    java.net.URL u = new java.net.URL(url);
                    String host = u.getHost();
                    String dns;
                    try {
                        java.net.InetAddress[] as = java.net.InetAddress.getAllByName(host);
                        StringBuilder sb = new StringBuilder();
                        for (int i = 0; i < as.length; i++) { if (i > 0) sb.append(','); sb.append(as[i].getHostAddress()); }
                        dns = sb.toString();
                    } catch (Throwable t) { dns = "FAILED " + t; }
                    dx("cdn", "host=" + host + " dns=" + dns);
                    java.net.HttpURLConnection c = (java.net.HttpURLConnection) u.openConnection();
                    c.setConnectTimeout(6000); c.setReadTimeout(6000);
                    c.setRequestProperty("Range", "bytes=0-1023");
                    c.setRequestProperty("User-Agent", UA);
                    c.setRequestProperty("Referer", REFERER);
                    int code = c.getResponseCode();
                    String ct = String.valueOf(c.getContentType());
                    int n = 0;
                    try {
                        java.io.InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
                        if (in != null) { byte[] b = new byte[1024]; int r; while ((r = in.read(b)) > 0) n += r; in.close(); }
                    } catch (Throwable ignored) {}
                    String cr = String.valueOf(c.getHeaderField("Content-Range"));
                    try { c.disconnect(); } catch (Throwable ignored) {}
                    dx("cdn", "probe " + host + " status=" + code + " bytes=" + n + " type=" + ct + " range=" + cr + " in " + (android.os.SystemClock.uptimeMillis() - t0) + "ms");
                } catch (Throwable t) {
                    dx("cdn", "probe failed " + Diag.urlForLog(url) + " " + t + " in " + (android.os.SystemClock.uptimeMillis() - t0) + "ms");
                }
            }}, "xhs-cdn").start();
        } catch (Throwable ignored) {}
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
            if (it == null) it = toItemFromDetail(o);   // v12.0: /feed 详情是 data.items[].note
            if (it != null) out.add(it);
        }
        return out;
    }

    /**
     * v12.0: 解析 /api/sns/web/v1/feed 的详情条目。
     * 结构：{"data":{"items":[{"id":..,"xsec_token":..,"note_card":{...}}]}}
     * 或 {"data":{"items":[{"note":{...}}]}}，video 在 note.video.media.stream.h264[0].master_url。
     */
    private static Item toItemFromDetail(JSONObject wrap) {
        if (wrap == null) return null;
        JSONObject note = obj(wrap, "note", "noteCard", "note_card");
        if (note == null) return null;
        Item it = toItem(note, true);
        if (it == null) return null;
        if (it.id == null || it.id.isEmpty()) it.id = pick(wrap, "id", "note_id", "noteId");
        if (it.xsecToken == null || it.xsecToken.isEmpty()) it.xsecToken = pick(wrap, "xsec_token", "xsecToken");
        return it;
    }

    /** Reads the first non-empty string among the given keys (camelCase and snake_case both appear in the wild). */
    private static String pick(JSONObject o, String... keys) {
        if (o == null) return "";
        for (int i = 0; i < keys.length; i++) {
            String v = o.optString(keys[i], "");
            if (v != null && !v.isEmpty() && !"null".equals(v)) return v;
        }
        return "";
    }

    private static JSONObject obj(JSONObject o, String... keys) {
        if (o == null) return null;
        for (int i = 0; i < keys.length; i++) {
            JSONObject v = o.optJSONObject(keys[i]);
            if (v != null) return v;
        }
        return null;
    }

    private static Item toItem(JSONObject o, boolean feed) {
        try {
            if (o == null) return null;
            JSONObject card = obj(o, "note_card", "noteCard");
            if (card == null) card = o;
            // a "note" wrapper may carry the real note under note_card/noteCard; id lives on either
            String id = pick(o, "id", "note_id", "noteId");
            if (id.isEmpty()) id = pick(card, "note_id", "noteId", "id");
            if (id.isEmpty()) return null;
            Item it = new Item();
            it.platform = PLATFORM;
            it.id = id;
            it.title = pick(card, "display_title", "displayTitle", "title");
            it.xsecToken = pick(o, "xsec_token", "xsecToken");
            if (it.xsecToken.isEmpty()) it.xsecToken = pick(card, "xsec_token", "xsecToken");
            JSONObject user = obj(card, "user", "userInfo");
            if (user != null) {
                it.author = pick(user, "nickname", "nick_name", "nickName");
                it.authorId = pick(user, "user_id", "userId");
                it.avatarUrl = pick(user, "avatar", "avatarUrl", "image");
            }
            JSONObject cover = obj(card, "cover", "coverInfo");
            if (cover != null) {
                String c = pick(cover, "url_default", "urlDefault", "url_pre", "urlPre", "url");
                it.coverUrl = c;
            }
            // video stream (only video notes are playable in the swipe feed)
            String play = "";
            JSONObject video = obj(card, "video", "videoInfo");
            if (video != null) {
                // v16.7: 优先 originVideoKey 拼原始无水印视频，stream 的 masterUrl 是带水印的分享版
                JSONObject vc = obj(video, "consumer");
                if (vc == null) {
                    JSONObject m0 = obj(video, "media");
                    if (m0 != null) vc = obj(m0, "consumer");
                }
                if (vc != null) {
                    String ok = pick(vc, "originVideoKey", "origin_video_key");
                    if (!ok.isEmpty()) play = "https://sns-video-bd.xhscdn.com/" + ok;
                }
                if (play.isEmpty()) {
                JSONObject media = obj(video, "media");
                JSONObject stream = media == null ? null : obj(media, "stream");
                if (stream != null) {
                    JSONArray h264 = stream.optJSONArray("h264");
                    if (h264 == null || h264.length() == 0) h264 = stream.optJSONArray("h265");
                    if (h264 == null || h264.length() == 0) h264 = stream.optJSONArray("av1");
                    if (h264 != null && h264.length() > 0) {
                        JSONObject v0 = h264.optJSONObject(0);
                        if (v0 != null) {
                            play = pick(v0, "master_url", "masterUrl", "url", "backup_url");
                            if (play.isEmpty()) {
                                JSONArray bk = v0.optJSONArray("backup_urls");
                                if (bk == null) bk = v0.optJSONArray("backupUrls");
                                if (bk != null && bk.length() > 0) play = String.valueOf(bk.optString(0, ""));
                            }
                            if (play.isEmpty()) {
                                JSONArray bk = v0.optJSONArray("backupUrls");
                                if (bk != null && bk.length() > 0) play = String.valueOf(bk.optString(0, ""));
                            }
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
