package com.sanhe.sv.net;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import com.sanhe.sv.auth.Cookies;
import com.sanhe.sv.diag.Diag;

import java.util.ArrayList;

/**
 * v5.0: 小红书推荐流 —— 走网页版自己签名（x-s / x-t）。
 *
 * 小红书 web 接口 (edith.xiaohongshu.com/api/sns/web/v1/homefeed) 要 x-s / x-t 请求头，签名由页面 JS 用
 * cookie 里的 a1 + 请求路径/body + 时间戳算出，App 自己算要整套逆算法，改版本号/UA 都不行。
 * 这里改为：在一个不可见的 WebView 里打开 www.xiaohongshu.com/explore（带上用户已登录的 cookie），
 * 页面自己发它签好名的 homefeed 请求；我们在页面脚本之前注入一个 fetch / XMLHttpRequest 钩子，
 * 把响应 JSON 原样桥接回 Java，交给 XhsApi 解析（视频流地址是 sns-video-*.xhscdn.com 的直链，可直接播）。
 *
 * 只用本机已保存的 cookie，不发送到任何第三方；失败只写 sherror 日志（XhsWeb 标签），由 XhsApi 给出提示。
 */
public final class XhsWebFeed {
    private XhsWebFeed() {}

    private static final String HOME = "https://www.xiaohongshu.com/explore";
    private static final Object CALL = new Object();       // one request at a time
    private static final Object LOCK = new Object();
    private static final ArrayList<String> captured = new ArrayList<>();
    private static int served = 0;
    private static WebView web;
    private static Handler main;
    private static String currentUrl = "";

    /** Injected before the page's own scripts (onPageStarted) and again on finish as a safety net. */
    private static final String HOOK = "(function(){"
            + "if(window.__xhsHook)return;window.__xhsHook=true;"
            + "function post(k,t){try{XhsBridge.onResponse(k,t);}catch(e){}}"
            + "function want(t){return typeof t==='string'&&t.length>200&&(t.indexOf('\"feeds\"')>=0||t.indexOf('\"notes\"')>=0||t.indexOf('\"note_card\"')>=0);}"
            + "try{var _f=window.fetch;if(_f){window.fetch=function(){var s=this,a=arguments;return _f.apply(s,a).then(function(r){try{if(r&&r.clone){r.clone().text().then(function(t){if(want(t))post('feed',t);});}}catch(e){}return r;});};}}catch(e){}"
            + "try{var _o=XMLHttpRequest.prototype.open,_s=XMLHttpRequest.prototype.send;"
            + "XMLHttpRequest.prototype.open=function(m,u){try{this.__u=u;}catch(e){}return _o.apply(this,arguments);};"
            + "XMLHttpRequest.prototype.send=function(){var x=this;try{x.addEventListener('load',function(){try{if(x.status===200&&want(x.responseText))post('feed',x.responseText);}catch(e){}});}catch(e){}return _s.apply(this,arguments);};}catch(e){}"
            + "window.__xhsNext=function(){try{window.scrollTo(0,document.body.scrollHeight);window.scrollBy(0,-120);}catch(e){}};"
            + "})();";

    private static final class Bridge {
        @JavascriptInterface public void onResponse(String kind, String body) {
            if (body == null || body.length() < 100) return;
            if (body.indexOf("\"feed") < 0 && body.indexOf("\"note_card") < 0) return;
            synchronized (LOCK) {
                if (captured.size() > 16) captured.remove(0);
                captured.add(body);
                LOCK.notifyAll();
            }
            Diag.log("XhsWeb", "captured " + kind + " len=" + body.length());
        }
        @JavascriptInterface public void onLog(String msg) {
            Diag.log("XhsWeb", "js " + msg);
        }
    }

    /** True when the login cookie has the a1 field the web page needs to sign with. */
    public static boolean usable() {
        String ck = Cookies.header("xhs");
        return ck != null && !ck.isEmpty() && Cookies.parse(ck).containsKey("a1");
    }

    /**
     * Blocks (call from a worker thread) until the page delivers the next homefeed JSON, or null on timeout.
     * The returned text is the raw JSON body of one homefeed response.
     */
    public static String nextFeedJson(long timeoutMs) {
        synchronized (CALL) {
            Context ctx = com.sanhe.sv.data.Store.appContext();
            if (ctx == null) return null;
            try {
                if (!ensureWeb(ctx)) return null;
            } catch (Throwable t) {
                Diag.log("XhsWeb", "ensureWeb failed " + t);
                return null;
            }
            if (!HOME.equals(currentUrl)) openTarget(HOME);
            long deadline = android.os.SystemClock.uptimeMillis() + timeoutMs;
            long lastNudge = 0;
            synchronized (LOCK) {
                while (true) {
                    if (served < captured.size()) {
                        String body = captured.get(served);
                        served++;
                        return body;
                    }
                    long now = android.os.SystemClock.uptimeMillis();
                    if (now >= deadline) break;
                    if (now - lastNudge > 3500L || lastNudge == 0) {
                        lastNudge = now;
                        nudge();
                    }
                    try { LOCK.wait(300); } catch (InterruptedException e) { break; }
                }
            }
            Diag.log("XhsWeb", "timeout waiting for homefeed, captured=" + captured.size() + " served=" + served);
            return null;
        }
    }

    /** Navigates the hidden page to a new address and starts a fresh capture window. */
    private static void openTarget(String url) {
        synchronized (LOCK) { captured.clear(); served = 0; currentUrl = url; }
        Handler h = main;
        if (h == null) return;
        h.post(new Runnable() { @Override public void run() {
            try { if (web != null) web.loadUrl(url); } catch (Throwable ignored) {}
        }});
    }

    /**
     * v5.0: 某位作者的作品（笔记）列表 —— 把隐藏页面导航到作者主页 /user/profile/<id>，
     * 页面自己签名请求 user_posted，我们截它的响应 JSON（含 "notes"）。拿不到返回 null。
     */
    public static String userNotesJson(String userId, long timeoutMs) {
        if (userId == null || userId.isEmpty()) return null;
        synchronized (CALL) {
            Context ctx = com.sanhe.sv.data.Store.appContext();
            if (ctx == null) return null;
            try {
                if (!ensureWeb(ctx)) return null;
            } catch (Throwable t) { return null; }
            openTarget("https://www.xiaohongshu.com/user/profile/" + userId);
            long deadline = android.os.SystemClock.uptimeMillis() + timeoutMs;
            long lastNudge = 0;
            synchronized (LOCK) {
                while (true) {
                    for (int i = served; i < captured.size(); i++) {
                        String b = captured.get(i);
                        if (b.indexOf("\"notes\"") >= 0) { served = i + 1; return b; }
                    }
                    long now = android.os.SystemClock.uptimeMillis();
                    if (now >= deadline) break;
                    if (now - lastNudge > 3000L) { lastNudge = now; nudge(); }
                    try { LOCK.wait(250); } catch (InterruptedException e) { break; }
                }
            }
            Diag.log("XhsWeb", "timeout waiting for user notes, captured=" + captured.size());
            return null;
        }
    }

    /** Asks the page to scroll, which makes it request the next homefeed page (signed by the page itself). */
    private static void nudge() {
        try {
            Handler h = main;
            if (h == null) return;
            h.post(new Runnable() { @Override public void run() {
                try { if (web != null) web.evaluateJavascript("window.__xhsNext&&window.__xhsNext();", null); } catch (Throwable ignored) {}
            }});
        } catch (Throwable ignored) {}
    }

    private static boolean ensureWeb(final Context ctx) {
        if (Looper.myLooper() == Looper.getMainLooper()) return ensureWebMain(ctx);
        final boolean[] ok = new boolean[1];
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        new Handler(Looper.getMainLooper()).post(new Runnable() { @Override public void run() {
            try { ok[0] = ensureWebMain(ctx); } catch (Throwable t) { Diag.log("XhsWeb", "main init " + t); }
            latch.countDown();
        }});
        try { latch.await(6, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        return ok[0];
    }

    @SuppressLint("SetJavaScriptEnabled")
    private static boolean ensureWebMain(Context ctx) {
        if (web != null) return true;
        try {
            main = new Handler(Looper.getMainLooper());
            WebView w = new WebView(ctx.getApplicationContext());
            WebSettings ws = w.getSettings();
            ws.setJavaScriptEnabled(true);
            ws.setDomStorageEnabled(true);
            ws.setDatabaseEnabled(true);
            ws.setJavaScriptCanOpenWindowsAutomatically(true);
            ws.setLoadsImagesAutomatically(true);
            ws.setUseWideViewPort(true);
            ws.setLoadWithOverviewMode(true);
            ws.setUserAgentString(Cookies.UA_DESKTOP);
            ws.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
            w.setLayoutParams(new ViewGroup.LayoutParams(1, 1));
            w.setVisibility(android.view.View.INVISIBLE);
            w.addJavascriptInterface(new Bridge(), "XhsBridge");
            try {
                CookieManager cm = CookieManager.getInstance();
                cm.setAcceptCookie(true);
                cm.setAcceptThirdPartyCookies(w, true);
                String ck = Cookies.header("xhs");
                for (java.util.Map.Entry<String, String> e : Cookies.parse(ck).entrySet()) {
                    String line = e.getKey() + "=" + e.getValue() + "; path=/";
                    cm.setCookie("https://www.xiaohongshu.com/", line);
                }
                cm.flush();
            } catch (Throwable t) { Diag.log("XhsWeb", "cookie set failed " + t); }
            w.setWebViewClient(new WebViewClient() {
                @Override public void onPageStarted(WebView v, String url, android.graphics.Bitmap fav) {
                    try { v.evaluateJavascript(HOOK, null); } catch (Throwable ignored) {}
                }
                @Override public void onPageFinished(WebView v, String url) {
                    Diag.log("XhsWeb", "page finished " + url);
                    try { v.evaluateJavascript(HOOK, null); } catch (Throwable ignored) {}
                }
            });
            web = w;
            currentUrl = HOME;
            try { w.loadUrl(HOME); } catch (Throwable t) { Diag.log("XhsWeb", "loadUrl " + t); }
            Diag.log("XhsWeb", "webview started");
            return true;
        } catch (Throwable t) {
            Diag.log("XhsWeb", "create webview failed " + t);
            web = null;
            return false;
        }
    }

    /** Drops the hidden page (e.g. after the cookie was changed or the app is shutting down). */
    public static void reset() {
        synchronized (LOCK) { captured.clear(); served = 0; }
        Handler h = main;
        if (h == null) return;
        h.post(new Runnable() { @Override public void run() {
            try { if (web != null) { web.stopLoading(); web.destroy(); } } catch (Throwable ignored) {}
            web = null;
            currentUrl = "";
        }});
    }
}
