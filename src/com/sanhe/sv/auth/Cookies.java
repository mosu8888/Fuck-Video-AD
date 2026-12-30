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

    public static final String DY = "dy", KS = "ks", BV = "bv", XHS = "xhs";
    public static final String[] PLATFORMS = {DY, KS, BV, XHS};

    public static String label(String p) {
        if (DY.equals(p)) return "抖音";
        if (KS.equals(p)) return "快手";
        if (BV.equals(p)) return "B站";
        if (XHS.equals(p)) return "小红书";
        return p;
    }

    /** Short ASCII tag used in the log file name: cookie_douyin_v48_....txt */
    public static String tag(String p) {
        if (DY.equals(p)) return "douyin";
        if (KS.equals(p)) return "kuaishou";
        if (BV.equals(p)) return "bilibili";
        if (XHS.equals(p)) return "xhs";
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
        if (KS.equals(p)) return "https://passport.kuaishou.com/pc/account/login/?sid=kuaishou.web.cp.api";
        if (BV.equals(p)) return "https://passport.bilibili.com/login";
        if (XHS.equals(p)) return "https://www.xiaohongshu.com/explore";
        return "about:blank";
    }

    /** v4.9: 电脑版 UA (抖音/快手/小红书 的登录页在手机上都能正常显示)；B站继续用手机版。 */
    public static final String UA_DESKTOP = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

    public static boolean wantsDesktopUa(String p) {
        return DY.equals(p) || KS.equals(p) || XHS.equals(p);
    }

    /** The cookie name the manual "已登录，保存并返回" button requires before it will save. */
    public static String primaryKey(String p) {
        String[] k = loginKeys(p);
        return k.length > 0 ? k[0] : "Cookie";
    }

    /** Home pages whose cookie jar holds this platform's login cookies. */
    public static String[] domains(String p) {
        if (DY.equals(p)) return new String[]{"https://www.douyin.com/", "https://douyin.com/", "https://m.douyin.com/"};
        if (KS.equals(p)) return new String[]{"https://www.kuaishou.com/", "https://m.kuaishou.com/"};
        if (BV.equals(p)) return new String[]{"https://www.bilibili.com/", "https://passport.bilibili.com/", "https://m.bilibili.com/"};
        if (XHS.equals(p)) return new String[]{"https://www.xiaohongshu.com/", "https://www.xiaohongshu.com/login", "https://edith.xiaohongshu.com/"};
        return new String[0];
    }

    /** Cookie names that only exist after a real sign-in (first non-empty one decides). */
    static String[] loginKeys(String p) {
        if (DY.equals(p)) return new String[]{"sessionid", "sessionid_ss"};
        if (KS.equals(p)) return new String[]{"kuaishou.server.web_st", "kuaishou.server.web_ph"};
        if (BV.equals(p)) return new String[]{"SESSDATA"};
        if (XHS.equals(p)) return new String[]{"web_session"};
        return new String[0];
    }

    /** Cookie names worth showing on the settings page. */
    static String[] keyNames(String p) {
        if (DY.equals(p)) return new String[]{"sessionid", "sessionid_ss", "sid_tt", "ttwid", "passport_csrf_token"};
        if (KS.equals(p)) return new String[]{"kuaishou.server.web_st", "kuaishou.server.web_ph", "userId", "did"};
        if (BV.equals(p)) return new String[]{"SESSDATA", "bili_jct", "DedeUserID", "buvid3"};
        if (XHS.equals(p)) return new String[]{"web_session", "a1", "webId", "xsecuid"};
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
        for (String k : loginKeys(p)) {
            String v = m.get(k);
            if (v != null && !v.isEmpty()) return k;
        }
        return null;
    }

    /** Public alias used by the UI. */
    public static String loginKeyFoundPublic(String p, String header) { return loginKeyFound(p, header); }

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
        Store s = Store.get(ctx);
        if (s != null) s.setCookie(p, h);
        String path = writeLog(ctx, p, h);
        Diag.log("Cookies", "saved " + p + " count=" + m.size() + " loggedIn=" + (loginKeyFound(p, h) != null) + " log=" + path);
        return h;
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
