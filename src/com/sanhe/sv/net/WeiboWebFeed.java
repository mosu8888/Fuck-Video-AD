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
 * v6.2: 微博推荐流 —— 用已保存的登录 cookie 在不可见的 WebView 里打开 m.weibo.cn（手机网页版首页推荐），
 * 页面自己发出的 getIndex（XHR / fetch）响应 JSON 被钩子截下来桥接回 Java，交给 WeiboApi.parseHome 解析出
 * page_info.type=video 的微博，把 mp4 地址交给现有播放器。
 *
 * 只用本机保存的微博 cookie，不外传；这里只记字段数量 / 长度，不记 cookie 值，也不记 JSON 正文里的任何用户内容。
 */
public final class WeiboWebFeed {
    private WeiboWebFeed() {}

    private static final String HOME = "https://m.weibo.cn/";
    private static final Object CALL = new Object();
    private static final Object LOCK = new Object();
    private static final ArrayList<String> captured = new ArrayList<String>();
    private static int served = 0;
    private static WebView web;
    private static Handler main;
    private static String currentUrl = "";

    // 钩子：包一层 fetch 和 XMLHttpRequest，凡是从 m.weibo.cn 拿回来的推荐流 JSON（带 cards + mblog/cardlistInfo）都回传
    private static final String HOOK = "(function(){"
            + "if(window.__wbHook)return;window.__wbHook=true;"
            + "function post(t){try{var j=JSON.parse(t);var si=j&&j.data&&j.data.cardlistInfo&&j.data.cardlistInfo.since_id;if(si)window.__wbSince=si;}catch(e){}try{WbBridge.onResponse(t);}catch(e){}}"
            + "function want(t){return typeof t==='string'&&t.length>300&&t.indexOf('\"cards\"')>=0&&(t.indexOf('\"mblog\"')>=0||t.indexOf('cardlistInfo')>=0);}"
            + "try{var _f=window.fetch;if(_f){window.fetch=function(){var s=this,a=arguments;return _f.apply(s,a).then(function(r){try{if(r&&r.clone){r.clone().text().then(function(t){if(want(t))post(t);});}}catch(e){}return r;});};}}catch(e){}"
            + "try{var _o=XMLHttpRequest.prototype.open,_s=XMLHttpRequest.prototype.send;"
            + "XMLHttpRequest.prototype.open=function(m,u){try{this.__u=u;}catch(e){}return _o.apply(this,arguments);};"
            + "XMLHttpRequest.prototype.send=function(){var x=this;try{x.addEventListener('load',function(){try{if(x.status===200&&want(x.responseText))post(x.responseText);}catch(e){}});}catch(e){}return _s.apply(this,arguments);};}catch(e){}"
            + "window.__wbNext=function(gid){try{fetch('/api/container/getIndex?containerid='+(gid||'102803')+'&openApp=0'+(window.__wbSince?'&since_id='+window.__wbSince:''),{headers:{'X-Requested-With':'XMLHttpRequest'}});}catch(e){}try{window.scrollTo(0,document.body.scrollHeight);window.scrollBy(0,-120);"
            + "try{window.dispatchEvent(new Event('scroll'));}catch(e){}"
            + "var b=document.querySelector('.more');if(b){b.click();}}catch(e){}};"
            + "})();";

    private static final class Bridge {
        @JavascriptInterface public void onResponse(String body) {
            if (body == null || body.length() < 200) return;
            if (body.indexOf("\"cards\"") < 0) return;
            synchronized (LOCK) {
                if (captured.size() > 16) captured.remove(0);
                captured.add(body);
                LOCK.notifyAll();
            }
            Diag.log("WbWeb", "captured feed len=" + body.length());
            try { Diag.dlog("wb", "web", "captured feed json len=" + body.length()); } catch (Throwable ignored) {}
        }
        @JavascriptInterface public void onLog(String msg) { Diag.log("WbWeb", "js " + msg); }
    }

    /** v12.0: 游客也走网页抓取：m.weibo.cn 访客系统会在页面里自动种访客 Cookie（电脑浏览器未登录能看热门）。 */
    public static boolean usable() {
        return true;
    }

    /** 阻塞（工作线程调用）直到页面吐出下一份推荐流 JSON，超时返回 null。 */
    public static String nextFeedJson(long timeoutMs) {
        synchronized (CALL) {
            Context ctx = com.sanhe.sv.data.Store.appContext();
            if (ctx == null) return null;
            try {
                if (!ensureWeb(ctx)) return null;
            } catch (Throwable t) {
                Diag.log("WbWeb", "ensureWeb failed " + t);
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
                    if (lastNudge == 0 || now - lastNudge > 3500L) { lastNudge = now; nudge(); }
                    try { LOCK.wait(300); } catch (InterruptedException e) { break; }
                }
            }
            Diag.log("WbWeb", "timeout waiting for feed, captured=" + captured.size() + " served=" + served);
            try { Diag.dlog("wb", "web", "timeout captured=" + captured.size() + " served=" + served); } catch (Throwable ignored) {}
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
                try { if (web != null) web.evaluateJavascript("window.__wbNext&&window.__wbNext('" + WeiboApi.container + "');", null); } catch (Throwable ignored) {}
            }});
        } catch (Throwable ignored) {}
    }

    private static boolean ensureWeb(final Context ctx) {
        if (Looper.myLooper() == Looper.getMainLooper()) return ensureWebMain(ctx);
        final boolean[] ok = new boolean[1];
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        new Handler(Looper.getMainLooper()).post(new Runnable() { @Override public void run() {
            try { ok[0] = ensureWebMain(ctx); } catch (Throwable t) { Diag.log("WbWeb", "main init " + t); }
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
            ws.setUserAgentString(WeiboApi.UA);
            ws.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
            w.setLayoutParams(new ViewGroup.LayoutParams(1, 1));
            w.setVisibility(android.view.View.INVISIBLE);
            w.addJavascriptInterface(new Bridge(), "WbBridge");
            try {
                CookieManager cm = CookieManager.getInstance();
                cm.setAcceptCookie(true);
                cm.setAcceptThirdPartyCookies(w, true);
                String ck = Cookies.header("wb");
                java.util.Map<String, String> m = Cookies.parse(ck);
                for (java.util.Map.Entry<String, String> e : m.entrySet()) {
                    String line = e.getKey() + "=" + e.getValue() + "; path=/";
                    cm.setCookie("https://m.weibo.cn/", line);
                    cm.setCookie("https://.weibo.cn/", line);
                    cm.setCookie("https://weibo.com/", line);
                    cm.setCookie("https://.weibo.com/", line);
                }
                cm.flush();
                int n = 0;
                for (String k : new String[] { "SUB", "SUBP", "SSOLoginState", "ALF" }) {
                    if (m.containsKey(k)) n++;
                }
                Diag.log("WbWeb", "cookie fields set=" + m.size() + " key=" + n);
                try { Diag.dlog("wb", "web", "cookie fields set=" + m.size() + " keyFields=" + n); } catch (Throwable ignored) {}
            } catch (Throwable t) { Diag.log("WbWeb", "cookie set failed " + t); }
            w.setWebViewClient(new WebViewClient() {
                @Override public void onPageStarted(WebView v, String url, android.graphics.Bitmap fav) {
                    try { v.evaluateJavascript(HOOK, null); } catch (Throwable ignored) {}
                }
                @Override public void onPageFinished(WebView v, String url) {
                    Diag.log("WbWeb", "page finished " + Diag.urlForLog(url));
                    try { Diag.dlog("wb", "web", "page finished " + Diag.urlForLog(url)); } catch (Throwable ignored) {}
                    try { v.evaluateJavascript(HOOK, null); } catch (Throwable ignored) {}
                    // 页面加载完后主动滚到底，催它发下一份 getIndex
                    try { v.evaluateJavascript("setTimeout(function(){window.__wbNext&&window.__wbNext();},600);", null); } catch (Throwable ignored) {}
                    // v12.1: 页面访客 Cookie 就绪后，自己按当前分类请求 getIndex（钩子会截响应）
                    try { v.evaluateJavascript("setTimeout(function(){window.__wbNext&&window.__wbNext('" + WeiboApi.container + "');},1200);", null); } catch (Throwable ignored) {}
                }
            });
            web = w;
            currentUrl = HOME;
            try { w.loadUrl(HOME); } catch (Throwable t) { Diag.log("WbWeb", "loadUrl " + t); }
            Diag.log("WbWeb", "webview started");
            return true;
        } catch (Throwable t) {
            Diag.log("WbWeb", "create webview failed " + t);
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
