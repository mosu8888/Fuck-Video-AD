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
 * v5.0: 抖音个性化推荐 —— 走已登录网页自己签名（a_bogus / X-Argus 由页面 JS 算）。
 *
 * App 自己拼的 a_bogus 直连 /aweme/v1/web/tab/feed/ 拿到的是通用热门流，跟账号无关。
 * 这里改为：不可见 WebView 打开已登录的 www.douyin.com 推荐页（带本机保存的 cookie），
 * 页面自己发签好名的 tab/feed 请求，注入 fetch / XHR 钩子把响应 JSON 桥接回 Java，
 * 交给 DouyinApi 现有解析。只用本机 cookie，不外传；失败只写 sherror 日志（DyWeb 标签），退回通用 feed。
 */
public final class DouyinWebFeed {
    private DouyinWebFeed() {}

    private static final String HOME = "https://www.douyin.com/?recommend=1";
    private static final Object CALL = new Object();
    private static final Object LOCK = new Object();
    private static final ArrayList<String> captured = new ArrayList<>();
    private static int served = 0;
    private static WebView web;
    private static Handler main;
    private static String currentUrl = "";

    private static final String HOOK = "(function(){"
            + "if(window.__dyHook)return;window.__dyHook=true;"
            + "function post(t){try{DyBridge.onResponse(t);}catch(e){}}"
            + "function want(t){return typeof t==='string'&&t.length>400&&t.indexOf('\"aweme_list\"')>=0;}"
            + "try{var _f=window.fetch;if(_f){window.fetch=function(){var s=this,a=arguments;return _f.apply(s,a).then(function(r){try{if(r&&r.clone){r.clone().text().then(function(t){if(want(t))post(t);});}}catch(e){}return r;});};}}catch(e){}"
            + "try{var _o=XMLHttpRequest.prototype.open,_s=XMLHttpRequest.prototype.send;"
            + "XMLHttpRequest.prototype.open=function(m,u){try{this.__u=u;}catch(e){}return _o.apply(this,arguments);};"
            + "XMLHttpRequest.prototype.send=function(){var x=this;try{x.addEventListener('load',function(){try{if(x.status===200&&want(x.responseText))post(x.responseText);}catch(e){}});}catch(e){}return _s.apply(this,arguments);};}catch(e){}"
            + "window.__dyNext=function(){try{window.scrollTo(0,document.body.scrollHeight);window.scrollBy(0,-200);}catch(e){}};"
            + "})();";

    private static final class Bridge {
        @JavascriptInterface public void onResponse(String body) {
            if (body == null || body.length() < 200 || body.indexOf("\"aweme_list\"") < 0) return;
            synchronized (LOCK) {
                if (captured.size() > 16) captured.remove(0);
                captured.add(body);
                LOCK.notifyAll();
            }
            Diag.log("DyWeb", "captured feed len=" + body.length());
        }
        @JavascriptInterface public void onLog(String msg) { Diag.log("DyWeb", "js " + msg); }
    }

    /** 已登录（cookie 里有 sessionid）才走网页个性化推荐。 */
    public static boolean usable() {
        String ck = Cookies.header("dy");
        return ck != null && !ck.isEmpty() && Cookies.parse(ck).containsKey("sessionid");
    }

    /** 阻塞（工作线程调用）直到页面吐出下一份带 aweme_list 的推荐 JSON，超时返回 null。 */
    public static String nextFeedJson(long timeoutMs) {
        synchronized (CALL) {
            Context ctx = com.sanhe.sv.data.Store.appContext();
            if (ctx == null) return null;
            try {
                if (!ensureWeb(ctx)) return null;
            } catch (Throwable t) {
                Diag.log("DyWeb", "ensureWeb failed " + t);
                return null;
            }
            if (!HOME.equals(currentUrl)) openTarget(HOME);
            long start = android.os.SystemClock.uptimeMillis();
            long deadline = start + timeoutMs;
            // v6.8: 首屏 web-capture MISS —— 以前第一次 nudge（滚动触发推荐 XHR）在 t=0 页面还没加载完就发出去了，
            // 之后要等 3.5s 才会再滚，而首屏只等 2.5s，所以冷启动几乎必 MISS。现在前 4 秒每 ~0.9s 滚一次，
            // 页面加载完的第一次滚动就能触发推荐接口，截获赶在窗口内到。
            long lastNudge = start - 1100L;
            synchronized (LOCK) {
                while (true) {
                    if (served < captured.size()) {
                        String body = captured.get(served);
                        served++;
                        return body;
                    }
                    long now = android.os.SystemClock.uptimeMillis();
                    if (now >= deadline) break;
                    long gap = (now - start < 4000L) ? 900L : 3500L;
                    if (now - lastNudge >= gap) { lastNudge = now; nudge(); }
                    try { LOCK.wait(250); } catch (InterruptedException e) { break; }
                }
            }
            Diag.log("DyWeb", "timeout waiting for feed, captured=" + captured.size() + " served=" + served);
            return null;
        }
    }

    private static void openTarget(String url) {
        synchronized (LOCK) { captured.clear(); served = 0; currentUrl = url; }
        Handler h = main;
        if (h == null) return;
        h.post(new Runnable() { @Override public void run() {
            try { if (web != null) web.loadUrl(url); } catch (Throwable ignored) {}
        }});
    }

    private static void nudge() {
        try {
            Handler h = main;
            if (h == null) return;
            h.post(new Runnable() { @Override public void run() {
                try { if (web != null) web.evaluateJavascript("window.__dyNext&&window.__dyNext();", null); } catch (Throwable ignored) {}
            }});
        } catch (Throwable ignored) {}
    }

    private static boolean ensureWeb(final Context ctx) {
        if (Looper.myLooper() == Looper.getMainLooper()) return ensureWebMain(ctx);
        final boolean[] ok = new boolean[1];
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        new Handler(Looper.getMainLooper()).post(new Runnable() { @Override public void run() {
            try { ok[0] = ensureWebMain(ctx); } catch (Throwable t) { Diag.log("DyWeb", "main init " + t); }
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
            ws.setLoadsImagesAutomatically(false);
            ws.setUseWideViewPort(true);
            ws.setLoadWithOverviewMode(true);
            ws.setUserAgentString(Cookies.UA_DESKTOP);
            ws.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
            w.setLayoutParams(new ViewGroup.LayoutParams(1, 1));
            w.setVisibility(android.view.View.INVISIBLE);
            w.addJavascriptInterface(new Bridge(), "DyBridge");
            try {
                CookieManager cm = CookieManager.getInstance();
                cm.setAcceptCookie(true);
                cm.setAcceptThirdPartyCookies(w, true);
                String ck = Cookies.header("dy");
                java.util.Map<String, String> m = Cookies.parse(ck);
                for (java.util.Map.Entry<String, String> e : m.entrySet()) {
                    String line = e.getKey() + "=" + e.getValue() + "; path=/";
                    cm.setCookie("https://www.douyin.com/", line);
                    cm.setCookie("https://.douyin.com/", line);
                }
                cm.flush();
                int n = 0;
                for (String k : new String[] { "sessionid", "sessionid_ss", "sid_tt", "ttwid", "odin_tt", "passport_csrf_token", "msToken", "s_v_web_id" }) {
                    if (m.containsKey(k)) n++;
                }
                Diag.log("DyWeb", "cookie fields set=" + m.size() + " key=" + n);
            } catch (Throwable t) { Diag.log("DyWeb", "cookie set failed " + t); }
            w.setWebViewClient(new WebViewClient() {
                @Override public void onPageStarted(WebView v, String url, android.graphics.Bitmap fav) {
                    try { v.evaluateJavascript(HOOK, null); } catch (Throwable ignored) {}
                }
                @Override public void onPageFinished(WebView v, String url) {
                    Diag.log("DyWeb", "page finished " + url);
                    try { v.evaluateJavascript(HOOK, null); } catch (Throwable ignored) {}
                }
            });
            web = w;
            currentUrl = HOME;
            try { w.loadUrl(HOME); } catch (Throwable t) { Diag.log("DyWeb", "loadUrl " + t); }
            Diag.log("DyWeb", "webview started");
            return true;
        } catch (Throwable t) {
            Diag.log("DyWeb", "create webview failed " + t);
            web = null;
            return false;
        }
    }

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
