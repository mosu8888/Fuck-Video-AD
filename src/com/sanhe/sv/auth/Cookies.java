package com.sanhe.sv.auth;

import android.content.Context;
import android.webkit.CookieManager;

import com.sanhe.sv.data.Store;
import com.sanhe.sv.diag.Diag;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * v4.8: one place for the four platforms' login cookies.
 *
 * Cookies are obtained by letting the viewer sign in inside a system WebView (WebLoginActivity) and
 * reading the jar back from CookieManager. They are kept in the app-private SharedPreferences
 * (Store) only — never uploaded — and a plain-text copy is dropped into the sherror log folder
 * (cookie_<platform>_v48_yyyyMMdd_HHmmss.txt) so a login problem can be debugged from the file.
 */
public final class Cookies {
    private Cookies() {}

    public static final String DY = "dy", KS = "ks", BV = "bv", XHS = "xhs", WB = "wb", TX = "tx", X = "x", YB = "yb";
    public static final String[] PLATFORMS = {DY, KS, BV, XHS, TX, WB, X, YB};   // v17.1: 加入腾讯视频（第 5 位）
    /** v6.2: 小红书入口暂时隐藏的静态开关 —— 改回 true 重新打包即恢复（代码与 Cookie 支持都保留）。 */
    public static final boolean SHOW_XHS = false;   // v17.7: 去掉小红书图标（分享链接解析保留）    // v12.0: 重新打开小红书入口（游客走隐藏 WebView 截 /feed 详情流，不要求登录）

    /** 设置页 / 底栏实际显示的平台（小红书按 SHOW_XHS 开关过滤）。 */
    public static String[] visiblePlatforms() {
        if (SHOW_XHS) return PLATFORMS;
        java.util.ArrayList<String> out = new java.util.ArrayList<String>();
        for (String p : PLATFORMS) if (!XHS.equals(p)) out.add(p);
        return out.toArray(new String[0]);
    }

    public static String label(String p) {
        if (DY.equals(p)) return "抖音";
        if (KS.equals(p)) return "快手";
        if (BV.equals(p)) return "B站";
        if (XHS.equals(p)) return "小红书";
        if (WB.equals(p)) return "微博";
        if (TX.equals(p)) return "腾讯视频";
        if (X.equals(p)) return "X";
        if (YB.equals(p)) return "腾讯元宝（视频号解析）";
        return p;
    }

    /** Short ASCII tag used in the log file name: cookie_douyin_v48_....txt */
    public static String tag(String p) {
        if (DY.equals(p)) return "douyin";
        if (KS.equals(p)) return "kuaishou";
        if (BV.equals(p)) return "bilibili";
        if (XHS.equals(p)) return "xhs";
        if (WB.equals(p)) return "weibo";
        if (TX.equals(p)) return "tencent";
        if (X.equals(p)) return "x";
        if (YB.equals(p)) return "yuanbao";
        return "other";
    }

    /**
     * Where the login page opens in the WebView.
     * v4.9: fixed after real-device feedback —
     *   抖音  www.douyin.com/ 只给电脑版下载宣传页 -> 改用 www.douyin.com/login_page（手机号/验证码/扫码登录页，登录完跳回 douyin.com）
     *   小红书 www.xiaohongshu.com/login 在手机 UA 下是「你访问的页面不见了」-> 改用电脑 UA 打开 /explore（未登录会被带到 /login 登录框，登录后回到 explore）
     *   快手  www.kuaishou.com 在手机 UA 下跳 m.kuaishou.com 下载落地页 -> 改用电脑 UA 打开 passport.kuaishou.com 登录页
     *   B站   passport.bilibili.com/login（手机 UA）实测可以登录，保持不变
     */
    public static String loginUrl(String p) {
        if (DY.equals(p)) return "https://www.douyin.com/login_page";
        // v5.0: 快手 passport 直连（带 redirect/sid）被风控判「跳转地址不合法」-> 改从移动版首页 m.kuaishou.com 进入，
        // 页面里自己点登录，回跳地址由快手页面自己生成，我们不再拼任何参数
        if (KS.equals(p)) return "https://m.kuaishou.com/";
        if (BV.equals(p)) return "https://passport.bilibili.com/login";
        if (XHS.equals(p)) return "https://www.xiaohongshu.com/explore";
        // v5.0: 微博 —— passport 统一登录页（手机 UA），登录后跳回 m.weibo.cn
        if (WB.equals(p)) return "https://passport.weibo.com/sso/signin?entry=miniblog&source=miniblog&url=https%3A%2F%2Fm.weibo.cn%2F";
        // v6.2: X —— 网页版登录流程（手机 UA），登录完写 auth_token / ct0 到 .x.com
        if (X.equals(p)) return "https://x.com/i/flow/login";
        if (YB.equals(p)) return "https://yuanbao.tencent.com/";
        return "about:blank";
    }

    /** v5.0: 快手首页被拦或空页面时的第二个入口（电脑版首页，页头有登录按钮）。 */
    public static String fallbackUrl(String p) {
        if (KS.equals(p)) return "https://www.kuaishou.com/";
        if (DY.equals(p)) return "https://www.douyin.com/";
        if (XHS.equals(p)) return "https://www.xiaohongshu.com/";
        if (WB.equals(p)) return "https://m.weibo.cn/";
        if (X.equals(p)) return "https://x.com/";
        return "";
    }

    /** v5.0: Chrome 手机 UA（快手/B站 的移动页面在手机 UA 下才是正常网页，而不是下载落地页）。 */
    public static final String UA_MOBILE = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36";

    /** v4.9: 电脑版 UA (抖音/快手/小红书 的登录页在手机上都能正常显示)；B站继续用手机版。 */
    public static final String UA_DESKTOP = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36";

    public static boolean wantsDesktopUa(String p) {
        // v5.0: 快手 改用手机版首页 + Chrome 手机 UA；抖音/小红书 继续电脑 UA
        return DY.equals(p) || XHS.equals(p) || YB.equals(p);
    }

    /** The cookie name the manual "已登录，保存并返回" button requires before it will save. */
    public static String primaryKey(String p) {
        String[] k = loginKeys(p);
        return k.length > 0 ? k[0] : "Cookie";
    }

    /** Home pages whose cookie jar holds this platform's login cookies. */
    public static String[] domains(String p) {
        // v5.0: 登录字段可能写在任一相关域上（passport / sso / ies / m 站），全部扫一遍
        if (DY.equals(p)) return new String[]{"https://www.douyin.com/", "https://douyin.com/", "https://m.douyin.com/",
                "https://www.iesdouyin.com/", "https://passport.douyin.com/", "https://sso.douyin.com/", "https://www.douyin.com/login_page"};
        if (KS.equals(p)) return new String[]{"https://www.kuaishou.com/", "https://m.kuaishou.com/", "https://v.m.kuaishou.com/",
                "https://passport.kuaishou.com/", "https://id.kuaishou.com/", "https://live.kuaishou.com/"};
        // v5.3: B站 SESSDATA / DedeUserID / bili_jct 都在 .bilibili.com 域（HttpOnly），www / passport / api / m 站各扫一遍
        if (BV.equals(p)) return new String[]{"https://www.bilibili.com/", "https://passport.bilibili.com/", "https://passport.bilibili.com/login",
                "https://api.bilibili.com/", "https://m.bilibili.com/", "https://www.bilibili.com/account/history"};
        if (XHS.equals(p)) return new String[]{"https://www.xiaohongshu.com/", "https://www.xiaohongshu.com/explore", "https://edith.xiaohongshu.com/", "https://m.xiaohongshu.com/"};
        if (WB.equals(p)) return new String[]{"https://m.weibo.cn/", "https://weibo.com/", "https://www.weibo.com/", "https://passport.weibo.com/",
                "https://login.sina.com.cn/", "https://h5.video.weibo.com/", "https://video.weibo.com/"};
        if (X.equals(p)) return new String[]{"https://x.com/", "https://twitter.com/", "https://mobile.x.com/", "https://api.x.com/", "https://abs.twimg.com/"};
        if (YB.equals(p)) return new String[]{"https://yuanbao.tencent.com/"};
        return new String[0];
    }

    /** Cookie names that only exist after a real sign-in (first non-empty one decides). */
    static String[] loginKeys(String p) {
        // v5.0: 抖音认 sessionid/sessionid_ss/sid_tt 任一；快手认 web_st/web_ph/userId/passToken 任一
        // v5.5: 去掉 uid_tt —— 它不是会话凭证，只看它会把「只有游客字段」的 Cookie 当已登录（设置页 / 搜索按钮不一致）
        if (DY.equals(p)) return new String[]{"sessionid", "sessionid_ss", "sid_tt"};
        if (KS.equals(p)) return new String[]{"kuaishou.server.web_st", "kuaishou.server.web_ph", "userId", "passToken"};
        if (BV.equals(p)) return new String[]{"SESSDATA", "DedeUserID", "bili_jct"};
        if (XHS.equals(p)) return new String[]{"web_session"};
        if (WB.equals(p)) return new String[]{"SUB", "SUBP", "SSOLoginState", "ALF"};
        if (X.equals(p)) return new String[]{"auth_token", "ct0"};
        if (YB.equals(p)) return new String[]{"hy_token", "hy_user"};
        return new String[0];
    }

    /** Cookie names worth showing on the settings page. */
    static String[] keyNames(String p) {
        if (DY.equals(p)) return new String[]{"sessionid", "sessionid_ss", "sid_tt", "uid_tt", "ttwid", "odin_tt", "passport_csrf_token"};
        if (KS.equals(p)) return new String[]{"kuaishou.server.web_st", "kuaishou.server.web_ph", "userId", "passToken", "did", "kuaishou.smart_captcha"};
        if (BV.equals(p)) return new String[]{"SESSDATA", "bili_jct", "DedeUserID", "buvid3"};
        if (XHS.equals(p)) return new String[]{"web_session", "a1", "webId", "xsecuid"};
        if (WB.equals(p)) return new String[]{"SUB", "SUBP", "SSOLoginState", "ALF", "XSRF-TOKEN", "_T_WM", "M_WEIBOCN_PARAMS"};
        if (X.equals(p)) return new String[]{"auth_token", "ct0", "twid", "kdt", "guest_id"};
        if (YB.equals(p)) return new String[]{"hy_token", "hy_user"};
        return new String[0];
    }

    // ---------- stored header ----------

    public static String header(String p) {
        try {
            Store s = Store.get();
            String c = s == null ? "" : s.cookie(p);
            return c == null ? "" : c.trim();
        } catch (Throwable t) { return ""; }
    }

    public static boolean isLoggedIn(String p) { return loginKeyFound(p, header(p)) != null; }

    static String loginKeyFound(String p, String header) {
        Map<String, String> m = parse(header);
        if (XHS.equals(p)) {
            // v5.1: 小红书给游客也下发匿名 web_session（以 030037 开头），旧判定把游客当已登录，
            // 结果隐藏 WebView 打开 /explore 仍被跳到登录页、一条 feed 都截不到（黑屏）。
            // 真登录：cookie 里有 xsecuid，或 web_session 已换成非游客会话（不以 030037 开头）。
            String xsec = m.get("xsecuid");
            if (xsec != null && !xsec.isEmpty()) return "xsecuid";
            String ws = m.get("web_session");
            if (ws == null || ws.isEmpty()) return null;
            if (ws.startsWith("030037")) return null;
            return "web_session";
        }
        if (BV.equals(p)) {
            // v5.3: 游客也会拿到 buvid3/buvid4 等字段 —— 只有真正的登录回调才写 SESSDATA（HttpOnly, .bilibili.com）。
            // 光有 buvid3 不算登录；没有 SESSDATA 时，DedeUserID + bili_jct 两个都在才认。
            String sd = m.get("SESSDATA");
            if (sd != null && !sd.isEmpty()) return "SESSDATA";
            String du = m.get("DedeUserID"), jc = m.get("bili_jct");
            if (du != null && !du.isEmpty() && jc != null && !jc.isEmpty()) return "DedeUserID";
            return null;
        }
        if (X.equals(p)) {
            // v7.3: X 只认 auth_token —— ct0 匿名游客会话也可能有，光有 ct0 不算登录
            String at = m.get("auth_token");
            if (at != null && !at.isEmpty()) return "auth_token";
            return null;
        }
        for (String k : loginKeys(p)) {
            String v = m.get(k);
            if (v != null && !v.isEmpty()) return k;
        }
        return null;
    }

    /** Public alias used by the UI. */
    public static String loginKeyFoundPublic(String p, String header) { return loginKeyFound(p, header); }

    /** v5.3: the login cookie names checked for this platform (public alias for the login page). */
    public static String[] loginKeysPublic(String p) { return loginKeys(p); }

    /** The interesting cookie names that are present, e.g. "web_session, a1, webId". */
    public static String keyFields(String p, String header) {
        Map<String, String> m = parse(header);
        StringBuilder sb = new StringBuilder();
        for (String k : keyNames(p)) {
            if (m.containsKey(k)) { if (sb.length() > 0) sb.append(", "); sb.append(k); }
        }
        return sb.toString();
    }

    public static LinkedHashMap<String, String> parse(String header) {
        LinkedHashMap<String, String> m = new LinkedHashMap<>();
        if (header == null) return m;
        for (String part : header.split(";")) {
            String s = part.trim();
            if (s.isEmpty()) continue;
            int eq = s.indexOf('=');
            if (eq <= 0) continue;
            String k = s.substring(0, eq).trim(), v = s.substring(eq + 1).trim();
            if (!k.isEmpty()) m.put(k, v);
        }
        return m;
    }

    // ---------- WebView -> store ----------

    /** Reads every cookie the WebView holds for this platform. */
    public static LinkedHashMap<String, String> collectFromWeb(Context ctx, String p) {
        LinkedHashMap<String, String> all = new LinkedHashMap<>();
        try {
            CookieManager cm = CookieManager.getInstance();
            try { cm.flush(); } catch (Throwable ignored) {}   // v5.3: 先把 WebView 的 cookie 落盘再读
            for (String url : domains(p)) {
                String c = null;
                try { c = cm.getCookie(url); } catch (Throwable ignored) {}
                if (c == null || c.isEmpty()) continue;
                all.putAll(parse(c));
            }
        } catch (Throwable t) {
            Diag.log("Cookies", "collect failed " + p + ": " + t);
        }
        return all;
    }

    public static String join(Map<String, String> m) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : m.entrySet()) {
            if (e.getKey() == null || e.getKey().isEmpty() || e.getValue() == null) continue;
            if (sb.length() > 0) sb.append("; ");
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    /**
     * Takes what the WebView currently holds for this platform, stores it (app-private) and writes the
     * sherror copy. Returns the cookie header, or "" when the jar was empty.
     */
    public static String saveFromWeb(Context ctx, String p) {
        LinkedHashMap<String, String> m = collectFromWeb(ctx, p);
        if (m.isEmpty()) return "";
        String h = join(m);
        // v5.3: 只有游客字段（如 B站 的 buvid3）时，绝不用它覆盖之前已经有效的登录 Cookie
        if (loginKeyFound(p, h) == null) {
            String prev = header(p);
            if (loginKeyFound(p, prev) != null) {
                Diag.log("Cookies", "save " + p + " skipped: guest-only jar would overwrite a valid login cookie");
                return prev;
            }
        }
        Store s = Store.get(ctx);
        if (s != null) s.setCookie(p, h);
        if (DY.equals(p)) DyLogin.invalidate(ctx);   // v5.5: 新 Cookie -> 抖音登录检测重新做
        String path = writeLog(ctx, p, h);
        Diag.log("Cookies", "saved " + p + " count=" + m.size() + " loggedIn=" + (loginKeyFound(p, h) != null) + " log=" + path);
        return h;
    }

    /**
     * v6.3: 用户手动粘贴的 Cookie（浏览器里登录 X 后复制出来的 auth_token / ct0 那一串）。
     * 只接受含登录字段的内容（X 必须有 auth_token）；其它平台的游客字段不会覆盖已有登录态。
     * 返回保存后的 Cookie 头（无效时返回 ""）。
     */
    public static String saveText(Context ctx, String p, String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.toLowerCase().startsWith("cookie:")) s = s.substring(7).trim();
        s = s.replace("\r", "").replace("\n", "; ").replace("\t", " ");
        // 允许用户只粘了 "auth_token=...; ct0=..."，或从请求头里连名字带值一起复制
        LinkedHashMap<String, String> parsed = parse(s);
        LinkedHashMap<String, String> m = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : parsed.entrySet()) {
            String k = e.getKey() == null ? "" : e.getKey().trim();
            String v = e.getValue() == null ? "" : e.getValue().trim();
            if (k.isEmpty() || v.isEmpty()) continue;
            m.put(k, v);
        }
        if (m.isEmpty()) return "";
        String h = join(m);
        // v10.8: 小红书电脑游客 Cookie（带 a1/webId）也允许保存，用于导入测试
        if (loginKeyFound(p, h) == null && !(XHS.equals(p) && m.containsKey("a1") && m.containsKey("webId"))) return "";
        Store st = Store.get(ctx);
        if (st != null) st.setCookie(p, h);
        if (DY.equals(p)) DyLogin.invalidate(ctx);
        writeLog(ctx, p, h);
        Diag.log("Cookies", "saveText " + p + " count=" + m.size() + " loggedIn=true");
        return h;
    }

    /** v5.0: the cookie NAMES the WebView holds right now (never values) — for the login-failure log. */
    public static String namesFromWeb(Context ctx, String p) {
        try {
            LinkedHashMap<String, String> m = collectFromWeb(ctx, p);
            StringBuilder sb = new StringBuilder();
            for (String k : m.keySet()) { if (sb.length() > 0) sb.append(", "); sb.append(k); }
            return sb.length() == 0 ? "(无)" : sb.toString();
        } catch (Throwable t) { return "(读取失败)"; }
    }

    /** v5.0: a sign-in attempt that ended without a login cookie -> sherror/login_fail_<tag>_....txt (URL + cookie names only). */
    public static void writeFailLog(Context ctx, String p, String url, String why) {
        try {
            String name = "login_fail_" + tag(p) + "_" + Diag.verTagNow() + "_" + Diag.stampNow() + ".txt";
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA);
            StringBuilder sb = new StringBuilder();
            sb.append("上滑 登录未完成记录（不含 cookie 值）\n");
            sb.append("版本: " + Diag.versionNameNow() + "\n");
            sb.append("平台: " + label(p) + " (" + tag(p) + ")\n");
            sb.append("时间: " + f.format(new Date()) + "\n");
            sb.append("当前页面: " + (url == null ? "" : url) + "\n");
            sb.append("原因: " + (why == null ? "" : why) + "\n");
            sb.append("登录判定字段: " + primaryKey(p) + "\n");
            sb.append("页面里现有的 cookie 名: " + namesFromWeb(ctx, p) + "\n");
            sb.append("已保存的 cookie 名: " + keyFields(p, header(p)) + "\n");
            String path = Diag.saveCookieLog(name, sb.toString());
            Diag.log("Cookies", "fail log " + name + " -> " + path + " url=" + url);
        } catch (Throwable t) { Diag.log("Cookies", "writeFailLog failed " + t); }
    }

    /** Writes sherror/cookie_<tag>_vNN_yyyyMMdd_HHmmss.txt (replacing this platform's previous file). */
    public static String writeLog(Context ctx, String p, String header) {
        try {
            Store s = Store.get(ctx);
            String old = s == null ? "" : s.cookieFile(p);
            String name = "cookie_" + tag(p) + "_" + Diag.verTagNow() + "_" + Diag.stampNow() + ".txt";
            if (!old.isEmpty() && !old.equals(name)) {
                try { Diag.deleteCookieLog(ctx, old); } catch (Throwable ignored) {}
            }
            LinkedHashMap<String, String> m = parse(header);
            String key = loginKeyFound(p, header);
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA);
            StringBuilder sb = new StringBuilder();
            sb.append("上滑 Cookie 记录（仅本机保存，请勿外传）\n");
            sb.append("版本: " + Diag.versionNameNow() + " (com.sanhe.sv)\n");
            sb.append("平台: " + label(p) + " (" + tag(p) + ")\n");
            String now = f.format(new Date());
            sb.append("获取时间: " + now + "\n");
            sb.append("登录检测: " + (key != null ? ("已登录（发现 " + key + "）") : "未检测到登录字段（可能只是游客 cookie）") + "\n");
            sb.append("Cookie 数量: " + m.size() + "\n");
            StringBuilder keys = new StringBuilder();
            for (String k : keyNames(p)) {
                if (m.containsKey(k)) { if (keys.length() > 0) keys.append(", "); keys.append(k); }
            }
            sb.append("关键字段: " + (keys.length() == 0 ? "(无)" : keys.toString()) + "\n");
            sb.append("\n---- Cookie 名值对（完整值，供复现请求用） ----\n");
            for (Map.Entry<String, String> e : m.entrySet()) sb.append(e.getKey()).append('=').append(e.getValue()).append('\n');
            sb.append("\n---- Cookie 请求头 ----\n").append(header).append('\n');
            String path = Diag.saveCookieLog(name, sb.toString());
            if (path != null) {
                if (s != null) s.setCookieMeta(p, name, System.currentTimeMillis(), m.size(), key != null);
                Diag.log("Cookies", "log " + name + " -> " + path);
                return path;
            }
            return null;
        } catch (Throwable t) {
            Diag.log("Cookies", "writeLog failed: " + t);
            return null;
        }
    }

    /** Forgets the platform's cookie everywhere: store, WebView jar and the sherror copy. */
    public static void clear(Context ctx, String p) {
        try {
            Store s = Store.get(ctx);
            String old = s == null ? "" : s.cookieFile(p);
            if (!old.isEmpty()) { try { Diag.deleteCookieLog(ctx, old); } catch (Throwable ignored) {} }
            if (s != null) { s.setCookie(p, ""); s.clearCookieMeta(p); }
            if (DY.equals(p)) DyLogin.invalidate(ctx);   // v5.5
            // expire the WebView's cookies for this platform's domains
            try {
                CookieManager cm = CookieManager.getInstance();
                for (String url : domains(p)) {
                    String c = cm.getCookie(url);
                    if (c == null || c.isEmpty()) continue;
                    for (String k : parse(c).keySet()) {
                        try { cm.setCookie(url, k + "=; Max-Age=0; path=/"); } catch (Throwable ignored) {}
                    }
                }
                cm.flush();
            } catch (Throwable ignored) {}
            Diag.log("Cookies", "cleared " + p);
        } catch (Throwable t) { Diag.log("Cookies", "clear failed: " + t); }
    }
}
