package com.sanhe.sv.net;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.ViewGroup;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import com.sanhe.sv.auth.Cookies;
import com.sanhe.sv.diag.Diag;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * v5.0: 小红书推荐流 —— 走网页版自己签名（x-s / x-t）。
 *
 * 小红书 web 接口 (edith.xiaohongshu.com/api/sns/web/v1/homefeed) 要 x-s / x-t 请求头，签名由页面 JS 用
 * cookie 里的 a1 + 请求路径/body + 时间戳算出，App 自己算要整套逆算法，改版本号/UA 都不行。
 * 这里改为：在一个不可见的 WebView 里打开 www.xiaohongshu.com/explore（带上用户已登录的 cookie），
 * 页面自己发它签好名的 homefeed 请求；我们在页面脚本之前注入一个 fetch / XMLHttpRequest 钩子，
 * 把响应 JSON 原样桥接回 Java，交给 XhsApi 解析（视频流地址是 sns-video-*.xhscdn.com 的直链，可直接播）。
 *
 * v5.5: 诊断显示 v5.4 以前「captured=0」是因为 onPageStarted 里 evaluateJavascript 注入的钩子
 * 经常落在旧文档上、随新页面加载被清掉，页面自己的请求根本没被拦到。现在改为：
 *   1) shouldInterceptRequest 拦主文档 HTML（自己取 /explore），在 <head> 后面把 HOOK 直接塞进 HTML，
 *      保证钩子在页面第一个脚本之前执行；失败则退回原加载 + onPageStarted/onPageCommitVisible/onPageFinished 注入。
 *   2) 页面里还有一层兜底：__xhsSelfFetch 用页面自己的签名函数 window._webmsxyw 直接 POST homefeed
 *      （先试 edith.xiaohongshu.com，再试同域 www.xiaohongshu.com），走的是页面同源请求。
 *   3) 每个步骤、每次请求、每次截获和解析结果都写进 sherror/debug_xhs_vNN_*.txt（不含 cookie 值 / token）。
 *
 * 只用本机已保存的 cookie，不发送到任何第三方；失败只写 sherror 日志（XhsWeb 标签），由 XhsApi 给出提示。
 */
public final class XhsWebFeed {
    private XhsWebFeed() {}

    private static final String HOME = "https://www.xiaohongshu.com/explore";
    private static final String REFERER = "https://www.xiaohongshu.com/";
    private static final Object CALL = new Object();       // one request at a time
    private static final Object LOCK = new Object();
    private static final ArrayList<String> captured = new ArrayList<>();
    private static int served = 0;
    private static WebView web;
    private static Handler main;
    private static String currentUrl = "";
    private static String cookieFp = "";                 // v5.1: cookie fingerprint the hidden page was built with
    private static volatile boolean loginRedirect = false;   // v5.1: page landed on the login wall instead of /explore
    private static volatile String lastUrl = "";
    private static volatile boolean lastLoginWall = false;    // v5.1: the most recent nextFeedJson() ended on the login wall

    // v6.0: 网页里自己补发的 homefeed 返回了非 0 的 code（例如 300011 账号异常）——记下来，立刻结束等待并把原因告诉 XhsApi
    private static volatile String lastFailCode = "";
    private static volatile String lastFailMsg = "";
    private static volatile int lastFailStatus = 0;
    private static volatile boolean apiRejected = false;   // 接口给了明确拒绝（账号异常/登录失效等），再等也没用
    // v6.0: 页面里 __INITIAL_STATE__ 的 JSON.stringify 结果（能正确处理 undefined / new Set，原生 JSONObject 直接解析页面原文会失败）
    private static volatile String stateJson = null;
    private static volatile String pageError = "";

    // v5.5: debug counters (kept small; only used for logging)
    private static volatile int reqLogBudget = 60;
    private static volatile int apiLogBudget = 120;
    private static volatile int consoleBudget = 80;
    private static volatile int hookInstalls = 0;

    private static void d(String tag, String msg) {
        try { Diag.dlog("xhs", tag, msg); } catch (Throwable ignored) {}
    }

    /** Injected before the page's own scripts (both into the HTML and on page events) as a safety net. */
    private static final String HOOK = " (function(){  if(window.__xhsHook)return;window.__xhsHook=true;  function post(k,t){try{XhsBridge.onResponse(k,t);}catch(e){}}  function fail(base,st,code,msg){try{XhsBridge.onFail(String(base),String(st),String(code),String(msg));}catch(e){}}  function dg(m){try{XhsBridge.onDiag(String(m));}catch(e){}}  function want(t){return typeof t==='string'&&t.length>200&&(t.indexOf('\"feeds\"')>=0||t.indexOf('\"notes\"')>=0||t.indexOf('\"note_card\"')>=0);}  dg('hook installed fetch='+(typeof window.fetch)+' xhr='+(typeof XMLHttpRequest)+' webmsxyw='+(typeof window._webmsxyw)+' ua='+(navigator.userAgent||'').length);  try{   var _f=window.fetch;   if(_f){window.fetch=function(){var s=this,a=arguments,u='';try{u=String((a[0]&&a[0].url)||a[0]||'');}catch(e){}    return _f.apply(s,a).then(function(r){try{      var st=r.status,cu=(r&&r.url)||u,cli=String(cu).split('?')[0];      if(cli.indexOf('/api/')>=0)dg('fetch '+cli+' status='+st);      if(r&&r.clone){r.clone().text().then(function(t){if(want(t)){post('feed',t);dg('fetch HIT '+cli+' status='+st+' len='+t.length);}});}    }catch(e){}return r;});};}  }catch(e){dg('hook fetch err '+e);}  try{   var _o=XMLHttpRequest.prototype.open,_s=XMLHttpRequest.prototype.send;   XMLHttpRequest.prototype.open=function(m,u){try{this.__u=String(u).split('?')[0];}catch(e){}return _o.apply(this,arguments);};   XMLHttpRequest.prototype.send=function(){var x=this;try{x.addEventListener('load',function(){try{     if(String(x.__u||'').indexOf('/api/')>=0)dg('xhr '+x.__u+' status='+x.status);     if(x.status===200&&want(x.responseText)){post('feed',x.responseText);dg('xhr HIT '+x.__u+' status=200 len='+x.responseText.length);}   }catch(e){}});}catch(e){}return _s.apply(this,arguments);};  }catch(e){dg('hook xhr err '+e);}  window.__xhsNext=function(){try{var all=document.querySelectorAll('*');for(var i=0;i<all.length;i++){var e=all[i];try{if(e.scrollHeight&&e.clientHeight&&e.scrollHeight>e.clientHeight+60&&e.clientHeight>120){e.scrollTop=e.scrollHeight;try{e.dispatchEvent(new Event('scroll'));}catch(_){}}}catch(_){}}try{window.scrollTo(0,document.body.scrollHeight);window.dispatchEvent(new Event('scroll'));}catch(_){}try{window.dispatchEvent(new WheelEvent('wheel',{deltaY:1200,bubbles:true}));}catch(_){}}catch(e){}};  window.__xhsState=function(){try{    var n=-1,hk=!!window.__xhsHook;    try{var s=window.__INITIAL_STATE__;var arr=(s&&s.note&&s.note.noteData&&s.note.noteData.data&&s.note.noteData.data.notes)||null;n=arr?arr.length:-1;}catch(e){}    dg('state hook='+hk+' notes='+n+' sign='+(typeof window._webmsxyw)+' ready='+document.readyState+' url='+String(location.href).split('?')[0]+' title='+String(document.title||'').substring(0,40));  }catch(e){dg('state err '+e);}};  window.__xhsSelfFetch=function(base){try{    var body={cursor_score:'',num:18,refresh_type:1,note_index:0,unread_begin_note_id:'',unread_end_note_id:'',unread_note_count:0,category:'homefeed_recommend',search_key:'',need_num:8,image_formats:['jpg','webp','avif'],need_filter_image:false};    var path='/api/sns/web/v1/homefeed';    var hs={'Content-Type':'application/json;charset=UTF-8'};    var sign='none';    try{ if(typeof window._webmsxyw==='function'){var r=window._webmsxyw(path,body); if(r&&typeof r==='object'){sign='ok';for(var k in r){try{if(typeof r[k]==='string'||typeof r[k]==='number')hs[k]=String(r[k]);}catch(e){}}}else sign='bad';} }catch(e){sign='err '+e;}    dg('selffetch base='+base+' sign='+sign+' hdrNames='+Object.keys(hs).join(','));    fetch(base+path,{method:'POST',headers:hs,body:JSON.stringify(body),credentials:'include'}).then(function(r){return r.text().then(function(t){      dg('selffetch resp '+base+' status='+r.status+' len='+(t?t.length:0)+' prev='+String(t||'').replace(/\\s+/g,' ').substring(0,100));      if(want(t)){post('feed',t);}else if(t&&t.length<800){try{var j=JSON.parse(t);var c=(j&&j.code!==undefined&&j.code!==null)?j.code:-1;fail(base,r.status,c,String((j&&(j.msg||j.message))||'').substring(0,120));dg('selffetch FAIL base='+base+' status='+r.status+' code='+c);}catch(e2){fail(base,r.status,-99,String(t).substring(0,80));}}    });}).catch(function(e){dg('selffetch fail '+base+' '+e);fail(base,0,-98,String(e).substring(0,80));});  }catch(e){dg('selffetch err '+e);}};  window.__xhsDumpState=function(){try{var s=window.__INITIAL_STATE__;var t='';try{t=s?JSON.stringify(s):'';}catch(e){}try{XhsBridge.onState(t||'');}catch(e){}}catch(e){}};  dg('hook done next='+(typeof window.__xhsNext)+' state='+(typeof window.__xhsState)+' self='+(typeof window.__xhsSelfFetch)+' dump='+(typeof window.__xhsDumpState)); })(); ";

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
            d("captured", "kind=" + kind + " len=" + body.length() + " preview=" + Diag.preview(body, 200));
        }
        @JavascriptInterface public void onState(String json) {
            if (json == null || json.length() < 40) { d("state", "JS dump empty len=" + (json == null ? 0 : json.length())); return; }
            synchronized (LOCK) { stateJson = json; LOCK.notifyAll(); }
            d("state", "JS dump len=" + json.length());
        }
        @JavascriptInterface public void onFail(String base, String status, String code, String msg) {
            int c;
            try { c = Integer.parseInt(code == null ? "" : code.trim()); } catch (Throwable t) { c = -99; }
            int st = 0;
            try { st = Integer.parseInt(status == null ? "" : status.trim()); } catch (Throwable t) { st = 0; }
            boolean definitive = (c != 0 && c != -1 && c != -99 && c != -98);
            synchronized (LOCK) { lastFailStatus = st; lastFailCode = String.valueOf(c); lastFailMsg = msg == null ? "" : msg; if (definitive) apiRejected = true; LOCK.notifyAll(); }
            Diag.log("XhsWeb", "homefeed api refused base=" + base + " http=" + st + " code=" + c + (msg == null || msg.isEmpty() ? "" : (" msg=" + msg)));
            d("selffetch", "REFUSED base=" + base + " http=" + st + " code=" + c + " msg=" + (msg == null ? "" : msg));
        }
        @JavascriptInterface public void onDiag(String msg) {
            d("js", msg == null ? "" : msg);
        }
        @JavascriptInterface public void onLog(String msg) {
            Diag.log("XhsWeb", "js " + msg);
            d("js", msg == null ? "" : msg);
        }
    }

    /** True when the login cookie has the a1 field the web page needs to sign with. */
    public static boolean usable() {
        String ck = Cookies.header("xhs");
        boolean ok = ck != null && !ck.isEmpty() && Cookies.parse(ck).containsKey("a1");
        if (!ok) {
            try { d("cookie", "usable=false keys=" + fieldNames(ck)); } catch (Throwable ignored) {}
        }
        return ok;
    }

    /** v6.1: 游客兜底时临时改用另一套 Cookie（匿名 web_session）；null = 用已保存的 Cookie。 */
    public static volatile String cookieOverride = null;

    private static String fieldNames(String ck) {
        try {
            if (ck == null || ck.isEmpty()) return "(none)";
            StringBuilder sb = new StringBuilder();
            for (String k : Cookies.parse(ck).keySet()) { if (sb.length() > 0) sb.append(','); sb.append(k); }
            return sb.toString();
        } catch (Throwable t) { return "(parse error)"; }
    }

    /**
     * Blocks (call from a worker thread) until the page delivers the next homefeed JSON, or null on timeout.
     * The returned text is the raw JSON body of one homefeed response.
     */
    public static String nextFeedJson(long timeoutMs) {
        synchronized (CALL) {
            Context ctx = com.sanhe.sv.data.Store.appContext();
            if (ctx == null) { d("feed", "no app context"); return null; }
            try {
                if (!ensureWeb(ctx)) { d("feed", "ensureWeb=false (hidden WebView could not be created)"); return null; }
            } catch (Throwable t) {
                Diag.log("XhsWeb", "ensureWeb failed " + t);
                d("feed", "ensureWeb failed " + t);
                return null;
            }
            // v5.1: 登录后 cookie 变了 -> 重建隐藏页面，确保新 cookie（尤其 web_session）被带上
            String nowCk = String.valueOf(Cookies.header(XHS_PF));
            if (!nowCk.equals(cookieFp)) {
                Diag.log("XhsWeb", "cookie changed, rebuilding hidden page");
                d("cookie", "changed -> rebuilding hidden page");
                resetAndWait();
                try { if (!ensureWeb(ctx)) return null; } catch (Throwable t) { return null; }
            }
            lastLoginWall = false;
            synchronized (LOCK) { lastFailCode = ""; lastFailMsg = ""; lastFailStatus = 0; apiRejected = false; stateJson = null; }
            if (!HOME.equals(currentUrl) || loginRedirect) { d("feed", "openTarget " + HOME + " (currentUrl=" + currentUrl + " loginRedirect=" + loginRedirect + ")"); openTarget(HOME); }
            long start = SystemClock.uptimeMillis();
            long deadline = start + timeoutMs;
            long lastNudge = 0;
            boolean sf1 = false, sf2 = false, askedState = false;
            d("feed", "wait start timeout=" + timeoutMs + "ms captured=" + captured.size() + " served=" + served);
            synchronized (LOCK) {
                while (true) {
                    if (served < captured.size()) {
                        String body = captured.get(served);
                        served++;
                        d("feed", "got body len=" + body.length() + " after=" + (SystemClock.uptimeMillis() - start) + "ms");
                        return body;
                    }
                    if (loginRedirect) {
                        lastLoginWall = true;
                        Diag.log("XhsWeb", "redirected to login wall (" + lastUrl + "), captured=" + captured.size() + " — login cookie missing/expired");
                        d("feed", "LOGIN WALL lastUrl=" + Diag.urlForLog(lastUrl) + " captured=" + captured.size());
                        return null;
                    }
                    if (pageError.length() > 0 && captured.isEmpty()) {
                        d("feed", "PAGE ERROR " + pageError + " after=" + (SystemClock.uptimeMillis() - start) + "ms");
                        return null;
                    }
                    if (stateHasVideo(stateJson)) {
                        // v6.0: 页面 __INITIAL_STATE__ 里已经带着能播的视频笔记，不用再等 homefeed 接口
                        Diag.log("XhsWeb", "state(webview) has video notes after " + (SystemClock.uptimeMillis() - start) + "ms — use it");
                        d("feed", "STOP state dump has video notes after=" + (SystemClock.uptimeMillis() - start) + "ms");
                        return null;
                    }
                    if (apiRejected) {
                        // v6.0: 接口已经明确拒绝（账号异常 / 登录失效），立刻结束，不再空等超时
                        Diag.log("XhsWeb", "homefeed refused code=" + lastFailCode + " msg=" + lastFailMsg + " — stop waiting at " + (SystemClock.uptimeMillis() - start) + "ms");
                        d("feed", "STOP apiRejected code=" + lastFailCode + " msg=" + lastFailMsg + " after=" + (SystemClock.uptimeMillis() - start) + "ms captured=" + captured.size());
                        return null;
                    }
                    long now = SystemClock.uptimeMillis();
                    if (now >= deadline) break;
                    if (now - lastNudge > 3500L || lastNudge == 0) {
                        lastNudge = now;
                        nudge();
                    }
                    // v6.0: 页面加载好就问一次 __INITIAL_STATE__（JSON.stringify，原生解析更可靠）
                    if (!askedState && now - start > 2600L) { askedState = true; js("window.__xhsState&&window.__xhsState();window.__xhsDumpState&&window.__xhsDumpState();"); }
                    // v5.5: 页面自己没发 homefeed 时，用页面里的签名函数主动补发（先 edith，再同域 www；edith 已明确拒绝就不再试 www）
                    if (!sf1 && now - start > 3200L) { sf1 = true; js("window.__xhsSelfFetch&&window.__xhsSelfFetch('https://edith.xiaohongshu.com');"); }
                    if (!sf2 && !apiRejected && now - start > 5600L) { sf2 = true; js("window.__xhsSelfFetch&&window.__xhsSelfFetch('https://www.xiaohongshu.com');"); }
                    try { LOCK.wait(200); } catch (InterruptedException e) { break; }
                }
            }
            Diag.log("XhsWeb", "timeout waiting for homefeed, captured=" + captured.size() + " served=" + served + " url=" + lastUrl);
            d("feed", "TIMEOUT captured=" + captured.size() + " served=" + served + " lastUrl=" + Diag.urlForLog(lastUrl) + " hookInstalls=" + hookInstalls);
            return null;
        }
    }

    private static final String XHS_PF = "xhs";

    /** True when the last homefeed attempt ended on xiaohongshu's login wall (cookie not logged in / expired). */
    public static boolean lastWasLoginRedirect() { return lastLoginWall; }

    private static boolean stateHasVideo(String sj) {
        if (sj == null || sj.length() < 200) return false;
        if (sj.indexOf("\"notes\":[") < 0) return false;
        return sj.indexOf("masterUrl") >= 0 || sj.indexOf("master_url") >= 0;
    }

    /** v6.0: 本次网页补发 homefeed 被接口拒绝时的 code / msg（"" 表示没有明确拒绝）。 */
    public static String lastNameError() { return pageError == null ? "" : pageError; }
    public static String lastFailCode() { return lastFailCode == null ? "" : lastFailCode; }
    public static String lastFailMsg() { return lastFailMsg == null ? "" : lastFailMsg; }
    public static int lastFailHttp() { return lastFailStatus; }

    /** v6.0: 页面里 __INITIAL_STATE__ 的 JSON.stringify 结果（可能为 null）。 */
    public static String lastStateJson() { return stateJson; }

    /** v6.0: 让隐藏页立刻把 __INITIAL_STATE__ 吐出来（已经加载好的话，几十毫秒内回来）。 */
    public static void requestState() { js("window.__xhsDumpState&&window.__xhsDumpState();"); }

    /** v5.1: true when the saved cookie carries a real (non-guest) xiaohongshu session. */
    public static boolean hasRealLogin() {
        return Cookies.loginKeyFoundPublic(XHS_PF, Cookies.header(XHS_PF)) != null;
    }

    /** v5.1: blocks until the old hidden WebView is really gone (so the rebuilt one picks up the new cookie). */
    private static void resetAndWait() {
        reset();
        final Object done = new Object();
        final boolean[] fin = new boolean[1];
        Handler h = new Handler(Looper.getMainLooper());
        h.post(new Runnable() { @Override public void run() {
            synchronized (done) { fin[0] = true; done.notifyAll(); }
        }});
        synchronized (done) {
            long end = SystemClock.uptimeMillis() + 2000L;
            while (!fin[0]) {
                long left = end - SystemClock.uptimeMillis();
                if (left <= 0) break;
                try { done.wait(left); } catch (InterruptedException e) { break; }
            }
        }
    }

    /** Navigates the hidden page to a new address and starts a fresh capture window. */
    private static void openTarget(String url) {
        synchronized (LOCK) { captured.clear(); served = 0; currentUrl = url; pageError = ""; }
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
            long deadline = SystemClock.uptimeMillis() + timeoutMs;
            long lastNudge = 0;
            synchronized (LOCK) {
                while (true) {
                    for (int i = served; i < captured.size(); i++) {
                        String b = captured.get(i);
                        if (b.indexOf("\"notes\"") >= 0) { served = i + 1; return b; }
                    }
                    long now = SystemClock.uptimeMillis();
                    if (now >= deadline) break;
                    if (now - lastNudge > 3000L) { lastNudge = now; nudge(); }
                    try { LOCK.wait(250); } catch (InterruptedException e) { break; }
                }
            }
            Diag.log("XhsWeb", "timeout waiting for user notes, captured=" + captured.size());
            d("feed", "userNotes timeout userId len=" + userId.length() + " captured=" + captured.size());
            return null;
        }
    }

    /** Runs JS in the hidden page (posted to the main thread). */
    private static void js(final String code) {
        try {
            Handler h = main;
            if (h == null) return;
            h.post(new Runnable() { @Override public void run() {
                try { if (web != null) web.evaluateJavascript(code, null); } catch (Throwable ignored) {}
            }});
        } catch (Throwable ignored) {}
    }

    /** Asks the page to scroll, which makes it request the next homefeed page (signed by the page itself). */
    private static void nudge() {
        js("window.__xhsNext&&window.__xhsNext();");
    }

    private static void logDns(final String host) {
        try {
            new Thread(new Runnable() { @Override public void run() {
                try {
                    java.net.InetAddress[] as = java.net.InetAddress.getAllByName(host);
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < as.length; i++) { if (i > 0) sb.append(','); sb.append(as[i].getHostAddress()); }
                    d("dns", host + " -> " + sb);
                } catch (Throwable t) {
                    d("dns", host + " FAILED " + t);
                }
            }}, "xhs-dns").start();
        } catch (Throwable ignored) {}
    }

    private static boolean ensureWeb(final Context ctx) {
        if (Looper.myLooper() == Looper.getMainLooper()) return ensureWebMain(ctx);
        final boolean[] ok = new boolean[1];
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        new Handler(Looper.getMainLooper()).post(new Runnable() { @Override public void run() {
            try { ok[0] = ensureWebMain(ctx); } catch (Throwable t) { Diag.log("XhsWeb", "main init " + t); d("web", "main init failed " + t); }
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
            String ck = Cookies.header("xhs");
            int n = 0;
            try {
                CookieManager cm = CookieManager.getInstance();
                cm.setAcceptCookie(true);
                cm.setAcceptThirdPartyCookies(w, true);
                for (Map.Entry<String, String> e : Cookies.parse(ck).entrySet()) {
                    // v5.1: 必须带 domain=.xiaohongshu.com —— 只写 host cookie 时，页面发往 edith.xiaohongshu.com 的
                    // homefeed 请求不带登录态，页面就会把 /explore 跳到登录页（日志里 captured=0 的直接原因）。
                    String line = e.getKey() + "=" + e.getValue() + "; domain=.xiaohongshu.com; path=/";
                    cm.setCookie("https://www.xiaohongshu.com/", line);
                    cm.setCookie("https://edith.xiaohongshu.com/", line);
                    n++;
                }
                cm.flush();
                Diag.log("XhsWeb", "cookie fields set=" + n + " fp=" + Integer.toHexString(ck.hashCode()));
            } catch (Throwable t) { Diag.log("XhsWeb", "cookie set failed " + t); d("cookie", "set failed " + t); }
            d("web", "create hidden WebView ua=" + Cookies.UA_DESKTOP + " home=" + HOME + " cookieFields=" + n + " names=" + fieldNames(ck) + " realLogin=" + hasRealLogin() + " a1=" + Cookies.parse(ck).containsKey("a1"));
            logDns("www.xiaohongshu.com");
            logDns("edith.xiaohongshu.com");
            cookieFp = String.valueOf(Cookies.header(XHS_PF));
            loginRedirect = false;
            lastUrl = "";
            pageError = "";
            hookInstalls = 0;
            w.setWebViewClient(new WebViewClient() {
                @Override public void onPageStarted(WebView v, String url, android.graphics.Bitmap fav) {
                    lastUrl = url == null ? "" : url;
                    boolean login = url != null && url.contains("/login");
                    if (login) { loginRedirect = true; d("page", "onPageStarted LOGIN WALL " + Diag.urlForLog(url)); }
                    else d("page", "onPageStarted " + Diag.urlForLog(url));
                    try { v.evaluateJavascript(HOOK, null); hookInstalls++; } catch (Throwable ignored) {}
                }
                @Override public void onPageCommitVisible(WebView v, String url) {
                    d("page", "onPageCommitVisible " + Diag.urlForLog(url));
                    try { v.evaluateJavascript(HOOK, null); } catch (Throwable ignored) {}
                }
                @Override public void onReceivedError(WebView v, WebResourceRequest req, android.webkit.WebResourceError err) {
                    try {
                        if (req != null && req.isForMainFrame()) {
                            String u = req.getUrl() == null ? "" : req.getUrl().toString();
                            String dsc = err == null ? "" : (err.getErrorCode() + " " + err.getDescription());
                            d("page", "onReceivedError main frame " + Diag.urlForLog(u) + " " + dsc);
                            Diag.log("XhsWeb", "onReceivedError " + u + " " + dsc);
                            if (u.contains("/explore")) { pageError = "网页加载失败：" + dsc; synchronized (LOCK) { LOCK.notifyAll(); } }
                        }
                    } catch (Throwable ignored) {}
                }
                @Override public void onReceivedHttpError(WebView v, WebResourceRequest req, WebResourceResponse resp) {
                    try {
                        if (req != null && req.getUrl() != null) {
                            String u = req.getUrl().toString();
                            int sc = resp == null ? 0 : resp.getStatusCode();
                            if (req.isForMainFrame() || u.indexOf("/api/") >= 0) d("page", "onReceivedHttpError " + u + " status=" + sc);
                            if (req.isForMainFrame()) { pageError = "网页返回 HTTP " + sc; synchronized (LOCK) { LOCK.notifyAll(); } }
                        }
                    } catch (Throwable ignored) {}
                }
                @Override public void onPageFinished(WebView v, String url) {
                    lastUrl = url == null ? "" : url;
                    boolean login = url != null && url.contains("/login");
                    if (login) loginRedirect = true;
                    Diag.log("XhsWeb", "page finished " + url + (login ? " [LOGIN WALL]" : ""));
                    d("page", "onPageFinished " + Diag.urlForLog(url) + (login ? " [LOGIN WALL]" : ""));
                    try { v.evaluateJavascript(HOOK, null); } catch (Throwable ignored) {}
                    try {
                        v.evaluateJavascript("(function(){try{var o={title:String(document.title||'').substring(0,40),ready:String(document.readyState||''),hook:!!window.__xhsHook,sign:(typeof window._webmsxyw),url:String(location.href).split('?')[0]};XhsBridge.onDiag('pageinfo '+JSON.stringify(o));}catch(e){XhsBridge.onDiag('pageinfo err '+e);}})();", null);
                    } catch (Throwable ignored) {}
                    try { v.evaluateJavascript("window.__xhsState&&window.__xhsState();window.__xhsDumpState&&window.__xhsDumpState();", null); } catch (Throwable ignored) {}
                    if (!login) {
                        // 已登录的 explore 页面自己会发 homefeed；若还没截到，主动催一次滚动
                        try { v.evaluateJavascript("window.__xhsNext&&window.__xhsNext();", null); } catch (Throwable ignored) {}
                    }
                }
                @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest req) {
                    try {
                        if (req == null || req.getUrl() == null) return null;
                        String u = req.getUrl().toString();
                        String host = String.valueOf(req.getUrl().getHost());
                        String path = String.valueOf(req.getUrl().getPath());
                        if (u.indexOf("/api/") >= 0) {
                            if (apiLogBudget > 0) { apiLogBudget--; d("req", req.getMethod() + " " + host + path); }
                        } else if (host.indexOf("xiaohongshu") >= 0 && reqLogBudget > 0) {
                            reqLogBudget--; d("req", req.getMethod() + " " + host + path);
                        }
                        if (req.isForMainFrame() && "GET".equalsIgnoreCase(req.getMethod())
                                && "www.xiaohongshu.com".equals(host) && (path.equals("/explore") || path.equals("/"))) {
                            WebResourceResponse r = injectMainFrame(u);
                            if (r != null) return r;
                        }
                    } catch (Throwable t) { d("req", "intercept err " + t); }
                    return null;
                }
            });
            w.setWebChromeClient(new WebChromeClient() {
                @Override public boolean onConsoleMessage(ConsoleMessage cm) {
                    try {
                        if (cm != null && consoleBudget > 0) {
                            consoleBudget--;
                            String m = cm.message() == null ? "" : cm.message();
                            if (m.length() > 160) m = m.substring(0, 160) + "…";
                            d("console", m);
                        }
                    } catch (Throwable ignored) {}
                    return false;
                }
                @Override public void onReceivedTitle(WebView v, String title) {
                    d("page", "title=" + Diag.preview(title, 40));
                }
            });
            web = w;
            currentUrl = HOME;
            try { w.loadUrl(HOME); } catch (Throwable t) { Diag.log("XhsWeb", "loadUrl " + t); d("web", "loadUrl failed " + t); }
            Diag.log("XhsWeb", "webview started");
            d("web", "loadUrl " + HOME);
            return true;
        } catch (Throwable t) {
            Diag.log("XhsWeb", "create webview failed " + t);
            d("web", "create webview failed " + t);
            web = null;
            return false;
        }
    }

    /** v5.5: 一次网页 GET 的结果（给 SSR state 解析和主文档注入共用）。 */
    public static final class HtmlResult {
        public int code = 0;
        public String html = null;
        public String finalUrl = "";
        public int hops = 0;
        public String error = "";
    }

    /**
     * v5.5: 用本机保存的 cookie + 电脑 UA GET 一个 xiaohongshu 页面，手动跟 3 次跳转。
     * 永不抛异常：失败时 hr.error 有原因，hr.code=0。
     */
    public static HtmlResult fetchExplore(String url, int readTimeoutMs) {
        HtmlResult hr = new HtmlResult();
        hr.finalUrl = url == null ? "" : url;
        HttpURLConnection c = null;
        long t0 = SystemClock.uptimeMillis();
        try {
            String cur = hr.finalUrl;
            for (int hop = 0; hop < 4; hop++) {
                c = (HttpURLConnection) new URL(cur).openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(8000);
                c.setReadTimeout(readTimeoutMs);
                c.setRequestMethod("GET");
                c.setRequestProperty("User-Agent", Cookies.UA_DESKTOP);
                c.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
                c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
                c.setRequestProperty("Referer", REFERER);
                String ov = cookieOverride;
                String ck = ov != null ? ov : Cookies.header("xhs");
                if (ck != null && !ck.isEmpty()) c.setRequestProperty("Cookie", ck);
                int code = c.getResponseCode();
                hr.code = code;
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = c.getHeaderField("Location");
                    try { c.disconnect(); } catch (Throwable ignored) {}
                    c = null;
                    if (loc == null || loc.isEmpty()) break;
                    cur = new URL(new URL(cur), loc).toString();
                    hr.finalUrl = cur;
                    hr.hops++;
                    d("fetch", "redirect " + code + " -> " + Diag.urlForLog(cur));
                    continue;
                }
                if (code == 200) {
                    InputStream in = c.getInputStream();
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int n, total = 0;
                    while ((n = in.read(buf)) > 0) { bo.write(buf, 0, n); total += n; if (total > 3 * 1024 * 1024) break; }
                    try { in.close(); } catch (Throwable ignored) {}
                    hr.html = new String(bo.toByteArray(), "UTF-8");
                }
                break;
            }
            d("fetch", Diag.urlForLog(url) + " -> HTTP " + hr.code + " final=" + Diag.urlForLog(hr.finalUrl) + " hops=" + hr.hops
                    + " len=" + (hr.html == null ? 0 : hr.html.length()) + " in " + (SystemClock.uptimeMillis() - t0) + "ms");
            return hr;
        } catch (Throwable t) {
            hr.error = String.valueOf(t);
            d("fetch", "FAILED " + Diag.urlForLog(url) + " " + t + " after " + (SystemClock.uptimeMillis() - t0) + "ms");
            return hr;
        } finally {
            try { if (c != null) c.disconnect(); } catch (Throwable ignored) {}
        }
    }

    /**
     * v5.5: 主文档 HTML 自己取回来，在 <head> 后插一段 <script>HOOK</script> 再交给 WebView。
     * 这样钩子一定先于页面脚本执行（onPageStarted 里 evaluateJavascript 经常落在旧文档上，等于没注入）。
     * 任何失败都返回 null，让 WebView 按原样加载。
     */
    private static WebResourceResponse injectMainFrame(String url) {
        long t0 = SystemClock.uptimeMillis();
        try {
            HtmlResult hr = fetchExplore(url, 12000);
            String html = hr.html;
            if (html == null || hr.code != 200) {
                d("inject", "main frame " + Diag.urlForLog(url) + " -> HTTP " + hr.code + " htmlLen=" + (html == null ? 0 : html.length()) + " err=" + hr.error + " (fallback: WebView 自己加载 + 页面事件里注入钩子)");
                return null;
            }
            String lower = html.toLowerCase(Locale.ROOT);
            int insertAt = -1;
            int at = lower.indexOf("<head");
            if (at >= 0) { int gt = lower.indexOf('>', at); if (gt > 0) insertAt = gt + 1; }
            if (insertAt < 0) { int hs = lower.indexOf("<html"); if (hs >= 0) { int gt = lower.indexOf('>', hs); if (gt > 0) insertAt = gt + 1; } }
            if (insertAt < 0) { int fs = lower.indexOf("<script"); insertAt = fs >= 0 ? fs : 0; }
            String outHtml = html.substring(0, insertAt) + "<script>" + HOOK + "</script>" + html.substring(insertAt);
            d("inject", "HOOK injected at " + insertAt + " outLen=" + outHtml.length() + " hasInitialState=" + (html.indexOf("__INITIAL_STATE__") >= 0) + " total=" + (SystemClock.uptimeMillis() - t0) + "ms");
            Map<String, String> hd = new HashMap<String, String>();
            hd.put("Content-Type", "text/html; charset=utf-8");
            hd.put("Cache-Control", "no-store");
            return new WebResourceResponse("text/html", "utf-8", 200, "OK", hd, new ByteArrayInputStream(outHtml.getBytes("UTF-8")));
        } catch (Throwable t) {
            d("inject", "failed " + Diag.urlForLog(url) + " " + t + " after " + (SystemClock.uptimeMillis() - t0) + "ms");
            return null;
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
