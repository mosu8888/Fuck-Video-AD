package com.sanhe.sv.ui;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.ValueCallback;
import android.net.Uri;
import android.text.InputType;
import android.widget.EditText;
import android.widget.ScrollView;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import com.sanhe.sv.auth.Cookies;
import com.sanhe.sv.diag.Diag;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * v4.8: sign in to a platform's website inside the system WebView; once the login cookie appears the
 * jar is copied into the app (Cookies.saveFromWeb) and the page closes by itself.
 */
public class WebLoginActivity extends Activity {
    public static final String EXTRA_PLATFORM = "platform";
    /** v6.1: true = 换账号登录：打开登录页前先清掉这个平台在 App 里存的和 WebView 里的全部 Cookie */
    public static final String EXTRA_CLEAR = "clear_cookies";

    private String platform = "";
    private WebView web;
    private ProgressBar bar;
    private TextView hint;
    private boolean done = false;
    private String curUrl = "";
    private String curTitle = "";
    private boolean fellBack = false;     // v5.0: 快手首页被风控拦截时已切到备用首页
    private boolean loggedOnce = false;
    private String baseLoginFp = "";       // v5.3: login-key fingerprint already in the WebView jar before this login opened
    private boolean riskHinted = false;    // v5.3: B站 风控/验证码提示只给一次
    private boolean waitHinted = false;    // v5.3: "still no login field" hint only once
    // v6.3: X 登录 —— 安全码提交后白屏 / 跳 intent:// 的处理
    private LinearLayout failBox;          // 页面加载失败 / 白屏时的可见提示条（不再一脸空白）
    private TextView failText;
    private boolean xWaitHinted = false;
    private String lastError = "";
    private int xProbeTries = 0;
    private int conCount = 0;   // v7.3: X 控制台消息计数（限 40 条，避免刷屏）
    private int gBlockCount = 0;           // v6.5: 被拦掉的 Google/Apple 第三方登录请求数（日志限量）
    private final Runnable waitHint = new Runnable() { @Override public void run() {
        if (done || waitHinted) return;
        waitHinted = true;
        if (Cookies.loginKeyFoundPublic(platform, Cookies.join(Cookies.collectFromWeb(WebLoginActivity.this, platform))) != null) return;
        if ("x".equals(platform)) {
            hint.setText("还没检测到 auth_token。页面一直加载不出来或按钮点不动：换 VPN 节点后点「重试」，或点「检测登录」；也可以在其他浏览器登录 x.com 后点底部「粘贴 Cookie」（auth_token、ct0）。");
            hint.setBackgroundColor(0xFFFFF3CD);
            return;
        }
        if ("bv".equals(platform)) {
            hint.setText("还没检测到登录字段（SESSDATA）。如果页面已显示登录成功，请点右下角「已登录，保存并返回」；如果一直卡在验证码，请在页面里改用「扫码登录」。");
            hint.setBackgroundColor(0xFFFFF3CD);
        }
    }};
    private final Handler h = new Handler(Looper.getMainLooper());
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (done) return;
            checkLogin();
            if (!done) h.postDelayed(this, 1000);
        }
    };

    private int dp(float v) { return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        platform = getIntent() == null ? "" : getIntent().getStringExtra(EXTRA_PLATFORM);
        if (platform == null) platform = "";
        String label = Cookies.label(platform);
        // v6.1: 换账号登录 —— 先清掉已保存的小红书 Cookie 和 WebView 里 xiaohongshu.com 的 Cookie，
        // 否则登录页会直接复用旧 Cookie，又把用户登回那个被风控(300011)的账号
        boolean fresh = getIntent() != null && getIntent().getBooleanExtra(EXTRA_CLEAR, false);
        if (fresh) {
            try {
                Cookies.clear(this, platform);
                android.webkit.CookieManager cm0 = android.webkit.CookieManager.getInstance();
                cm0.removeAllCookies(null);
                cm0.flush();
                if ("xhs".equals(platform)) com.sanhe.sv.net.XhsWebFeed.reset();
                Diag.log("WebLogin", "fresh login " + platform + ": stored cookie + webview cookie jar cleared");
                Diag.dlog(platform, "login", "fresh login -> cleared stored cookie and CookieManager.removeAllCookies");
            } catch (Throwable t) { Diag.log("WebLogin", "fresh clear failed " + t); }
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);

        // top bar
        FrameLayout head = new FrameLayout(this);
        head.setBackgroundColor(0xFF1B1B1E);
        TextView back = new TextView(this);
        back.setText("\u2039");
        back.setTextColor(Color.WHITE);
        back.setTextSize(TypedValue.COMPLEX_UNIT_SP, 34);
        back.setGravity(Gravity.CENTER);
        back.setIncludeFontPadding(false);
        back.setContentDescription("关闭");
        back.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { finish(); } });
        head.addView(back, new FrameLayout.LayoutParams(dp(56), dp(52), Gravity.START | Gravity.CENTER_VERTICAL));
        TextView title = new TextView(this);
        title.setText(label + " 登录");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        title.getPaint().setFakeBoldText(true);
        title.setGravity(Gravity.CENTER);
        head.addView(title, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(52), Gravity.CENTER));
        root.addView(head, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)));

        // tip strip
        hint = new TextView(this);
        if ("ks".equals(platform)) {
            hint.setText("在下面这个网页里登录「" + label + "」。进页面后点页面里的「登录」，登录完成会自动返回。（检测字段：" + Cookies.primaryKey(platform) + "）");
        } else if ("bv".equals(platform)) {
            hint.setText("在下面这个网页里登录「B站」。登录成功（出现 SESSDATA）会自动返回。若密码登录一直转圈或弹验证码过不去，请点页面上的「扫码登录」用 B站 手机客户端扫码。只拿到 buvid3 这类游客字段不算登录。");
        } else if ("x".equals(platform)) {
            hint.setText("直接在下面网页用 X 账号（用户名/手机号/邮箱）+ 密码 + 两步验证安全码登录，成功会自动返回。页面上的「使用 Google / Apple 登录」已屏蔽，别点。实在登不上：在别的浏览器登录 x.com 后点底部「粘贴 Cookie」（auth_token、ct0）。");
        } else hint.setText("在下面这个网页里登录「" + label + "」。登录成功后会自动返回，并提示「已获取登录信息」。（检测字段：" + Cookies.primaryKey(platform) + "）");
        if (fresh) hint.setText("已清掉旧的「" + label + "」Cookie。请用另一个账号登录（手机号 / 扫码），登录成功后会自动返回。");
        hint.setTextColor(0xFF444444);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        hint.setBackgroundColor(0xFFF2F2F4);
        hint.setPadding(dp(14), dp(8), dp(14), dp(8));
        root.addView(hint, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setProgress(0);
        root.addView(bar, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(4)));

        // v6.3: 加载失败 / 白屏提示条（可见 + 重试 + 检测登录），避免只看到一片空白
        failBox = new LinearLayout(this);
        failBox.setOrientation(LinearLayout.HORIZONTAL);
        failBox.setBackgroundColor(0xFFFFF3CD);
        failBox.setPadding(dp(12), dp(8), dp(12), dp(8));
        failBox.setGravity(Gravity.CENTER_VERTICAL);
        failBox.setVisibility(View.GONE);
        failText = new TextView(this);
        failText.setTextColor(0xFF7A4B00);
        failText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        failBox.addView(failText, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView retryBtn = new TextView(this);
        retryBtn.setText("重试");
        retryBtn.setTextColor(0xFFFFFFFF);
        retryBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        retryBtn.getPaint().setFakeBoldText(true);
        retryBtn.setPadding(dp(12), dp(6), dp(12), dp(6));
        GradientDrawable rbg = new GradientDrawable();
        rbg.setCornerRadius(dp(14));
        rbg.setColor(0xFFFE2C55);
        retryBtn.setBackground(rbg);
        retryBtn.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
            hideFailBox();
            lastError = "";
            String u = (curUrl != null && curUrl.startsWith("http")) ? curUrl : Cookies.loginUrl(platform);
            try { web.loadUrl(u); } catch (Throwable ignored) {}
        } });
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rlp.leftMargin = dp(8);
        failBox.addView(retryBtn, rlp);
        if ("x".equals(platform)) {
            TextView chkBtn = new TextView(this);
            chkBtn.setText("检测登录");
            chkBtn.setTextColor(0xFF1B1B1E);
            chkBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            chkBtn.setPadding(dp(12), dp(6), dp(12), dp(6));
            GradientDrawable cbg = new GradientDrawable();
            cbg.setCornerRadius(dp(14));
            cbg.setColor(0xFFDDDDDD);
            chkBtn.setBackground(cbg);
            chkBtn.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { xCheckNow(); } });
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            clp.leftMargin = dp(6);
            failBox.addView(chkBtn, clp);
        }
        root.addView(failBox, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // WebView
        web = new WebView(this);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setJavaScriptCanOpenWindowsAutomatically(true);
        ws.setLoadsImagesAutomatically(true);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);
        ws.setSupportZoom(true);
        ws.setBuiltInZoomControls(true);
        ws.setDisplayZoomControls(false);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        // v6.3: X 登录完成后有时用 window.open / intent:// 跳转 —— 多窗口关掉，让页面在当前 WebView 里继续加载
        try { ws.setSupportMultipleWindows(false); } catch (Throwable ignored) {}
        try { ws.setAllowFileAccess(false); } catch (Throwable ignored) {}
        // v6.5: X 只走账号密码 + 两步验证登录 —— GSI 的「用 Google 登录」会开新窗口/异域跳转，WebView 里直接白屏（accounts.google.com/gsi/transform）
        if ("x".equals(platform)) {
            try { ws.setJavaScriptCanOpenWindowsAutomatically(false); } catch (Throwable ignored) {}
            try { ws.setSupportMultipleWindows(false); } catch (Throwable ignored) {}
            try { ws.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW); } catch (Throwable ignored) {}
            try { ws.setGeolocationEnabled(false); } catch (Throwable ignored) {}
        }
        ws.setCacheMode(WebSettings.LOAD_DEFAULT);
        // v4.8: "normal phone browser" user agent — plain WebView UA with "wv" removed
        // v4.9: 抖音 / 快手 / 小红书 的登录页在手机 UA 下会跳下载页或 404 -> 这三个用电脑版 UA；B站继续手机 UA
        try {
            String ua = ws.getUserAgentString();
            // v5.0: 快手/B站 用 Chrome 手机 UA（移动版页面）；抖音/小红书 继续电脑 UA
            // v7.3: X 也用完整桌面 Chrome UA —— 默认 WebView UA（含 wv）会被 X 识别成内置浏览器，登录页只剩灰按钮
            if (Cookies.wantsDesktopUa(platform) || "x".equals(platform)) ua = Cookies.UA_DESKTOP;
            else ua = Cookies.UA_MOBILE;
            ws.setUserAgentString(ua);
        } catch (Throwable ignored) {}
        try {
            CookieManager cm = CookieManager.getInstance();
            cm.setAcceptCookie(true);
            // v7.1: 放开第三方 Cookie（X 登录页的 JS / 风控需要；Google/Apple 按钮另外用请求拦截 + JS 隐藏挡掉）
            cm.setAcceptThirdPartyCookies(web, true);
        } catch (Throwable ignored) {}
        // v6.5: X 登录页注入 JS 回调（页面里点到 Google / Apple 登录按钮时给提示，不跳转）
        if ("x".equals(platform)) {
            try { web.addJavascriptInterface(new XBlockBridge(), "SHX"); } catch (Throwable ignored) {}
        }
        web.setWebViewClient(new WebViewClient() {
            // v6.3: x.com 登录完成后会跳 intent:// / twitter:// —— 以前 WebView 不认这种 scheme，直接白屏。
            // 现在把这类跳转还原成 https 网址，继续在当前 WebView 里加载。
            @Override public boolean shouldOverrideUrlLoading(WebView v, String url) {
                try {
                    if ("x".equals(platform)) Diag.dlog("x", "login", "shouldOverrideUrlLoading url=" + Diag.urlForLog(url));
                } catch (Throwable ignored) {}
                try {
                    String target = deeplinkToHttps(url);
                    if (target != null) {
                        Diag.log("WebLogin", "deeplink " + Cookies.label(platform) + " intercepted -> " + Diag.urlForLog(target));
                        try { Diag.dlog(platform, "login", "shouldOverrideUrlLoading intercepted deeplink raw=" + Diag.urlForLog(url) + " -> " + Diag.urlForLog(target)); } catch (Throwable ignored) {}
                        curUrl = target;
                        if (bar != null) bar.setProgress(15);
                        if (web != null) web.loadUrl(target);
                        return true;
                    }
                } catch (Throwable ignored) {}
                // v6.5: X 登录 —— 拦掉 Google / Apple 第三方登录跳转（accounts.google.com/gsi/* 等），停在登录页并提示用账号密码
                try {
                    if ("x".equals(platform) && isThirdPartyLoginUrl(url)) {
                        onBlockedThirdPartyLogin(url);
                        return true;
                    }
                } catch (Throwable ignored) {}
                return false;
            }
            // v6.5: X 登录页里的 GSI iframe / Apple 登录脚本统统一刀切（返回 204 空内容），页面就不会被跳到空白页
            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest req) {
                try {
                    if ("x".equals(platform) && req != null) {
                        String u = req.getUrl() == null ? null : req.getUrl().toString();
                        if (isThirdPartyLoginUrl(u)) {
                            if (gBlockCount < 20) {
                                gBlockCount++;
                                try { Diag.dlog("x", "login", (req.isForMainFrame() ? "blocked main-frame " : "blocked sub-request ") + Diag.urlForLog(u)); } catch (Throwable ignored) {}
                            }
                            return new WebResourceResponse("text/html", "utf-8", 204, "No Content", null, new java.io.ByteArrayInputStream(new byte[0]));
                        }
                    }
                } catch (Throwable ignored) {}
                return null;
            }
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                try { return shouldOverrideUrlLoading(v, req == null ? null : req.getUrl().toString()); } catch (Throwable t) { return false; }
            }
            @Override public void onReceivedError(WebView v, WebResourceRequest req, WebResourceError err) {
                try {
                    if (req != null && !req.isForMainFrame()) return;
                    onPageFailed(req == null ? curUrl : String.valueOf(req.getUrl()), err == null ? -1 : err.getErrorCode(), err == null ? "" : String.valueOf(err.getDescription()));
                } catch (Throwable ignored) {}
            }
            @Override public void onReceivedError(WebView v, int code, String desc, String failingUrl) {
                onPageFailed(failingUrl, code, desc);
            }
            @Override public void onReceivedHttpError(WebView v, WebResourceRequest req, WebResourceResponse resp) {
                try {
                    if (req == null || !req.isForMainFrame() || resp == null) return;
                    int sc = resp.getStatusCode();
                    if (sc >= 400) {
                        try { Diag.dlog(platform, "login", "onReceivedHttpError url=" + Diag.urlForLog(String.valueOf(req.getUrl())) + " status=" + sc); } catch (Throwable ignored) {}
                        if ("x".equals(platform) && sc >= 500) onPageFailed(String.valueOf(req.getUrl()), sc, "HTTP " + sc);
                    }
                } catch (Throwable ignored) {}
            }
            @Override public void onPageStarted(WebView v, String url, android.graphics.Bitmap fav) {
                if (bar != null) { bar.setProgress(10); }
                if (url != null) curUrl = url;
                lastError = "";
                hideFailBox();
                try { Diag.dlog(platform, "login", "onPageStarted url=" + Diag.urlForLog(url) + " curTitle=" + curTitle); } catch (Throwable ignored) {}
                // v5.0: 登录后 URL 一旦变化就查一次登录态（不再只等 onPageFinished）
                h.postDelayed(new Runnable() { @Override public void run() { checkLogin(); } }, 700);
            }
            @Override public void onPageFinished(WebView v, String url) {
                if (bar != null) bar.setProgress(100);
                if (url != null) curUrl = url;
                Diag.log("WebLogin", "page finished " + platform + " url=" + url);
                try {
                    boolean rk = looksRisk(url, curTitle);
                    Diag.dlog(platform, "login", "onPageFinished url=" + Diag.urlForLog(url) + " title=" + curTitle
                            + " captchaOrRisk=" + rk + " blocked=" + looksBlocked(url, curTitle));
                    String hh = Cookies.header(platform);
                    Diag.dlog(platform, "login", "cookie fields=[" + Cookies.keyFields(platform, hh) + "] loginKeyFound=" + (Cookies.loginKeyFoundPublic(platform, hh) != null));
                } catch (Throwable ignored) {}
                // v5.0: 快手安全校验页「跳转地址不合法 / 已停止访问该链接」-> 自动回到快手首页（页面内有登录入口）
                if ("ks".equals(platform) && looksBlocked(url, curTitle)) {
                    if (!fellBack) {
                        fellBack = true;
                        String fb = Cookies.fallbackUrl(platform);
                        Diag.log("WebLogin", "ks page blocked by safety check, fallback -> " + fb);
                        Toast.makeText(WebLoginActivity.this, "登录页被快手安全校验拦了，已改从首页进入", Toast.LENGTH_LONG).show();
                        web.loadUrl(fb);
                    } else {
                        hint.setText("快手把这个页面拦了（跳转地址不合法）。可以在页面里改从首页/扫码登录，或者改用浏览器登录后复制 Cookie 到「我的 → Cookie → 快手」粘贴。");
                    }
                    return;
                }
                // v5.3: B站 登录页风控 / 验证码 —— 提示改扫码登录，并写一份 sherror 记录（URL + 字段名，不含值）
                if ("bv".equals(platform) && looksRisk(url, curTitle) && !riskHinted) {
                    riskHinted = true;
                    Diag.log("WebLogin", "bv risk page url=" + url + " title=" + curTitle);
                    hint.setText("B站 弹出了验证/风控页面，密码登录可能过不去：请点页面上的「扫码登录」用 B站 手机客户端扫码；扫码后还不自动返回就点右下角「已登录，保存并返回」。");
                    hint.setBackgroundColor(0xFFFFF3CD);
                    final String at = url;
                    new Thread(new Runnable() { @Override public void run() {
                        Cookies.writeFailLog(WebLoginActivity.this, platform, at, "bilibili risk/captcha page; title=" + curTitle);
                    }}).start();
                }
                if ("x".equals(platform)) {
                    // v6.3: 提交安全码后 X 会异步写 auth_token / ct0，再跳首页；多等几个时间点再查
                    try {
                        Diag.dlog("x", "login", "onPageFinished url=" + Diag.urlForLog(url) + " cookieFields=[" + Cookies.keyFields("x", Cookies.join(Cookies.collectFromWeb(WebLoginActivity.this, "x"))) + "]");
                    } catch (Throwable ignored) {}
                    lastError = "";
                    xProbeTries = 0;
                    h.postDelayed(new Runnable() { @Override public void run() { probeXBlank(url); } }, 1200);
                    // v6.5: 隐藏/移除「使用 Google 登录」「使用 Apple 登录」按钮，并阻止它们的点击与新窗口
                    injectXNoThirdPartyLogin();
                    h.postDelayed(new Runnable() { @Override public void run() { injectXNoThirdPartyLogin(); } }, 900);
                    h.postDelayed(new Runnable() { @Override public void run() { injectXNoThirdPartyLogin(); } }, 2500);
                    // v7.3: 诊断 —— 页面加载后记录 readyState / 按钮 disabled 状态 / __INITIAL_STATE__，排查灰按钮
                    final String du = url;
                    h.postDelayed(new Runnable() { @Override public void run() { probeXDiag("t1.5", du); } }, 1500);
                    h.postDelayed(new Runnable() { @Override public void run() { probeXDiag("t5", du); } }, 5000);
                }
                h.postDelayed(new Runnable() { @Override public void run() { checkLogin(); } }, 300);
                h.postDelayed(new Runnable() { @Override public void run() { checkLogin(); } }, 1200);
                if ("x".equals(platform)) {
                    h.postDelayed(new Runnable() { @Override public void run() { checkLogin(); } }, 3000);
                    h.postDelayed(new Runnable() { @Override public void run() { checkLogin(); } }, 6000);
                }
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override public void onProgressChanged(WebView v, int p) { if (bar != null) bar.setProgress(p); }
            @Override public void onReceivedTitle(WebView v, String title) {
                if (title != null) curTitle = title;
            }
            // v7.3: 把页面控制台报错记进 debug_x 日志（之前看不到 X 登录页 JS 哪里挂了）
            @Override public boolean onConsoleMessage(android.webkit.ConsoleMessage cm) {
                try {
                    if ("x".equals(platform) && cm != null && conCount < 40) {
                        String m = cm.message() == null ? "" : cm.message();
                        if (m.length() > 160) m = m.substring(0, 160);
                        conCount++;
                        Diag.dlog("x", "login", "console[" + cm.messageLevel() + "] " + Diag.urlForLog(cm.sourceId()) + ":" + cm.lineNumber() + " " + m);
                    }
                } catch (Throwable ignored) {}
                return false;
            }
        });
        root.addView(web, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // bottom bar: manual confirm
        // v6.4: 原来 tip 和两个按钮挤在同一个横排里（tip 用 weight=1 被挤成 0 宽 -> 竖排一列、压在按钮上）。
        //       改成竖排：提示文字单独一行在上（横向、居中、超长省略），按钮行在下（粘贴 Cookie 在左，已登录，保存并返回 在右）。
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setBackgroundColor(0xFF1B1B1E);
        bottom.setPadding(dp(12), dp(8), dp(12), dp(10));
        bottom.setGravity(Gravity.CENTER_HORIZONTAL);
        TextView tip = new TextView(this);
        tip.setText("登录完成会自动返回");
        tip.setTextColor(0xFF9E9E9E);
        tip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tip.setSingleLine(true);
        tip.setMaxLines(1);
        tip.setEllipsize(android.text.TextUtils.TruncateAt.END);
        tip.setGravity(Gravity.CENTER);
        bottom.addView(tip, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER);
        btnRow.setPadding(0, dp(8), 0, 0);
        if ("x".equals(platform)) {
            // v5.0/v6.3: 兜底入口 —— 在手机浏览器登录 x.com 后，把 Cookie（auth_token / ct0）粘进来也能用
            TextView paste = new TextView(this);
            paste.setText("粘贴 Cookie");
            paste.setTextColor(0xFFFFFFFF);
            paste.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            paste.setGravity(Gravity.CENTER);
            paste.setPadding(dp(12), dp(10), dp(12), dp(10));
            paste.setSingleLine(true);
            GradientDrawable pbg = new GradientDrawable();
            pbg.setCornerRadius(dp(18));
            pbg.setColor(0xFF3A3A3E);   // v7.3: 粘贴只作兜底入口（灰色），主按钮交给「已登录，保存并返回」
            paste.setBackground(pbg);
            paste.getPaint().setFakeBoldText(true);
            paste.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { showPasteDialog(); } });
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            plp.rightMargin = dp(8);
            btnRow.addView(paste, plp);
        }
        TextView save = new TextView(this);
        save.setText("已登录，保存并返回");
        save.setTextColor(Color.WHITE);
        save.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        save.getPaint().setFakeBoldText(true);
        save.setGravity(Gravity.CENTER);
        save.setSingleLine(true);
        save.setPadding(dp(16), dp(10), dp(16), dp(10));
        GradientDrawable sbg = new GradientDrawable();
        sbg.setCornerRadius(dp(18));
        sbg.setColor(0xFFFE2C55);
        save.setBackground(sbg);
        save.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { saveNow(true); } });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        btnRow.addView(save, slp);
        bottom.addView(btnRow, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        // 窄屏兜底：按钮行放不下时逐级缩小两个按钮的字号（最多缩到 11sp），保证不换行、不溢出、不挤压上方提示行
        btnRow.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b2, int ol, int ot, int or, int ob) {
                try {
                    int avail = r - l;
                    if (avail <= 0) return;
                    for (int round = 0; round < 4; round++) {
                        int need = 0;
                        for (int i = 0; i < btnRow.getChildCount(); i++) {
                            View c = btnRow.getChildAt(i);
                            need += c.getMeasuredWidth();
                            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) c.getLayoutParams();
                            need += lp.leftMargin + lp.rightMargin;
                        }
                        if (need <= avail) break;
                        for (int i = 0; i < btnRow.getChildCount(); i++) {
                            TextView c = (TextView) btnRow.getChildAt(i);
                            float sz = c.getTextSize();
                            c.setTextSize(TypedValue.COMPLEX_UNIT_PX, Math.max(dp(11), sz - dp(1)));
                        }
                        btnRow.measure(
                                View.MeasureSpec.makeMeasureSpec(avail, View.MeasureSpec.AT_MOST),
                                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
                        btnRow.layout(l, t, r, t + btnRow.getMeasuredHeight());
                    }
                } catch (Throwable ignored) {}
            }
        });
        root.addView(bottom, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        setContentView(root);
        applyInsets(root);
        try { baseLoginFp = loginFp(); } catch (Throwable ignored) {}
        if ("x".equals(platform)) h.postDelayed(new Runnable() { @Override public void run() { showXStartDialog(); } }, 350);
        web.loadUrl(Cookies.loginUrl(platform));
        Diag.log("WebLogin", "open " + platform + " " + Cookies.loginUrl(platform));
        h.postDelayed(poll, 1500);
        h.postDelayed(waitHint, 25000);
    }

    /** v5.3: hash of the login-key values currently in the WebView jar (never logged, never shown). */
    private String loginFp() {
        try {
            LinkedHashMap<String, String> m = Cookies.collectFromWeb(this, platform);
            StringBuilder sb = new StringBuilder();
            for (String k : Cookies.loginKeysPublic(platform)) {
                String v = m.get(k);
                if (v != null) sb.append(k).append('=').append(v).append(';');
            }
            return Integer.toHexString(sb.toString().hashCode()) + ":" + sb.length();
        } catch (Throwable t) { return ""; }
    }

    private void applyInsets(View root) {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener(new android.view.View.OnApplyWindowInsetsListener() {
                @Override public android.view.WindowInsets onApplyWindowInsets(View v, android.view.WindowInsets in) {
                    android.graphics.Insets i = in.getInsets(android.view.WindowInsets.Type.systemBars() | android.view.WindowInsets.Type.ime());
                    v.setPadding(0, i.top, 0, i.bottom);
                    return in;
                }
            });
        }
        getWindow().setStatusBarColor(0xFF1B1B1E);
        getWindow().setNavigationBarColor(0xFF1B1B1E);
        try {
            getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        } catch (Throwable ignored) {}
    }

    /** Polls the cookie jar; as soon as a login cookie is there the login is saved and the page closes. */
    private void checkLogin() {
        if (done) return;
        try {
            try { CookieManager.getInstance().flush(); } catch (Throwable ignored) {}
            LinkedHashMap<String, String> m = Cookies.collectFromWeb(this, platform);
            String header = Cookies.join(m);
            if (header.isEmpty()) return;
            boolean in = Cookies.loginKeyFoundPublic(platform, header) != null;
            if (!in) return;
            if ("bv".equals(platform) && !baseLoginFp.isEmpty() && baseLoginFp.equals(loginFp())) {
                // 页面上还是打开前就有的那套旧 cookie（可能是上一轮留下的），不是这次登录写的新回调 -> 不自动保存
                return;
            }
            saveNow(false);
        } catch (Throwable t) { Diag.log("WebLogin", "check failed " + t); }
    }

    /** v5.3: B站 验证码 / 风控页特征（地址或标题）。 */
    private static boolean looksRisk(String url, String title) {
        String t = (title == null ? "" : title).toLowerCase();
        String u = (url == null ? "" : url).toLowerCase();
        return t.contains("验证") || t.contains("风控") || t.contains("人机") || t.contains("安全")
                || t.contains("captcha") || t.contains("verify")
                || u.contains("captcha") || u.contains("geetest") || u.contains("risk") || u.contains("verify");
    }

    /** v5.0: 快手安全校验拦截页（标题/地址特征）。 */
    private static boolean looksBlocked(String url, String title) {
        String t = title == null ? "" : title;
        String u = url == null ? "" : url;
        return t.contains("不合法") || t.contains("停止访问") || t.contains("安全校验")
                || u.contains("captcha") || u.contains("verify") || u.contains("risk");
    }

    /**
     * v4.9: 手动点「已登录，保存并返回」时，必须真的已经有登录 cookie（如小红书的 web_session）才保存并返回；
     * 还没检测到登录字段就只提示未登录，不保存、不关闭。自动轮询那条路本来就要求有登录字段。
     */
    private void saveNow(boolean manual) {
        if (done) return;
        String header;
        try { header = Cookies.join(Cookies.collectFromWeb(this, platform)); } catch (Throwable t) { header = ""; }
        boolean logged = Cookies.loginKeyFoundPublic(platform, header) != null;
        if (manual && !logged) {
            // v5.0: 没检测到登录字段 -> 写 sherror 记录（当前 URL + 已有 cookie 名，不含值）
            final String why = "manual save without login field; title=" + curTitle;
            final String at = curUrl;
            new Thread(new Runnable() { @Override public void run() { Cookies.writeFailLog(WebLoginActivity.this, platform, at, why); } }).start();
            Toast.makeText(this, "还没有登录：没检测到 " + Cookies.label(platform) + " 的 " + Cookies.primaryKey(platform) + "，请先在上面的页面完成登录", Toast.LENGTH_LONG).show();
            return;
        }
        if (TextUtils.isEmpty(header)) {
            if (manual) Toast.makeText(this, "还没有拿到任何 Cookie，请先在网页里完成登录", Toast.LENGTH_SHORT).show();
            return;
        }
        // 真正保存（写本地 + sherror 日志）放在校验通过之后，避免未登录的游客 cookie 覆盖掉原来的登录态
        try { header = Cookies.saveFromWeb(this, platform); } catch (Throwable t) { header = ""; }
        // v5.1: cookie 变了 -> 丢掉旧的隐藏 WebView（它可能还停在上一次被跳到登录页的地址），下次用新 cookie 重开
        try {
            if ("xhs".equals(platform)) com.sanhe.sv.net.XhsWebFeed.reset();
            else if ("dy".equals(platform)) com.sanhe.sv.net.DouyinWebFeed.reset();
        } catch (Throwable ignored) {}
        done = true;
        loggedOnce = true;
        h.removeCallbacks(poll);
        h.removeCallbacks(waitHint);
        try { CookieManager.getInstance().flush(); } catch (Throwable ignored) {}
        com.sanhe.sv.diag.Diag.log("WebLogin", "saved " + platform + " logged=" + logged + " manual=" + manual
                + " fields=" + Cookies.keyFields(platform, Cookies.header(platform)));
        try { Diag.dlog(platform, "login", "saveNow logged=" + logged + " manual=" + manual + " cookieFields=[" + Cookies.keyFields(platform, Cookies.header(platform)) + "] url=" + Diag.urlForLog(curUrl)); } catch (Throwable ignored) {}
        Toast.makeText(this, logged ? "已获取登录信息" : "未检测到登录字段，没有保存", Toast.LENGTH_SHORT).show();
        try {
            Intent out = new Intent();
            out.putExtra(EXTRA_PLATFORM, platform);
            out.putExtra("logged", logged);
            setResult(RESULT_OK, out);
        } catch (Throwable ignored) {}
        finish();
    }

    // ================= v6.5: X 登录屏蔽 Google / Apple 第三方登录 =================

    /** 第三方登录相关域名：Google GSI（accounts.google.com/gsi/*、gsi.gstatic 等）与 Apple 登录。 */
    static boolean isThirdPartyLoginUrl(String url) {
        if (url == null) return false;
        String u = url.toLowerCase();
        if (u.startsWith("intent:") || u.startsWith("twitter:") || u.startsWith("x:")) return false;
        return u.contains("accounts.google.com") || u.contains("accounts.youtube.com") || u.contains("gsi.gstatic.com")
                || u.contains("gstatic.com/gsi") || u.contains("google.com/gsi") || u.contains("/gsi/")
                || u.contains("appleid.apple.com") || u.contains("idmsa.apple.com") || u.contains("appleid.cdn-apple.com");
    }

    /** 拦到第三方登录跳转/点击：写日志 + 提示用户改用账号密码，停在 x.com 登录页。 */
    private void onBlockedThirdPartyLogin(final String url) {
        try { Diag.dlog("x", "login", "blocked third-party login url=" + Diag.urlForLog(url)); } catch (Throwable ignored) {}
        try { Diag.log("WebLogin", "x blocked third-party login " + Diag.urlForLog(url)); } catch (Throwable ignored) {}
        // v7.3: 拦掉后不能把 WebView 留在 accounts.google.com 的空白页 —— 回到 x.com 登录页
        if (web != null && (url == null || isThirdPartyLoginUrl(url))) {
            h.postDelayed(new Runnable() { @Override public void run() {
                try { if (web != null && !done && curUrl != null && isThirdPartyLoginUrl(curUrl)) web.loadUrl("https://x.com/i/flow/login"); } catch (Throwable ignored) {}
            } }, 350);
        }
        runOnUiThread(new Runnable() { @Override public void run() {
            try {
                hint.setBackgroundColor(0xFFFFF3CD);
                hint.setText("已拦截 Google / Apple 第三方登录。请直接用 X 账号（用户名/手机号/邮箱）+ 密码 + 两步验证安全码登录；不行就点底部「粘贴 Cookie」。");
                Toast.makeText(WebLoginActivity.this, "不要点「使用 Google 登录」，请用 X 账号密码 + 安全码登录", Toast.LENGTH_LONG).show();
            } catch (Throwable ignored) {}
        } });
    }

    /** 页面里的 Google / Apple 登录按钮给提示（不跳转）。 */
    private final class XBlockBridge {
        @JavascriptInterface public void noG() { onBlockedThirdPartyLogin("js:google-apple-button"); }
        @JavascriptInterface public void hid() {
            try { Diag.dlog("x", "login", "hidden third-party login button (js)"); } catch (Throwable ignored) {}
        }
    }

    /** v6.5: 在 X 登录页注入 JS：隐藏 Google / Apple 登录按钮与 GSI iframe，拦截它们的点击和 window.open。 */
    private void injectXNoThirdPartyLogin() {
        if (!"x".equals(platform) || done || web == null) return;
        final String js = "(function(){try{\n var w=window;\n if(w.__shxNoG) { return 'already'; }\n w.__shxNoG=1;\n try{\n  var oo=w.open;\n  w.open=function(u){var s=String(u||'');if(/accounts\\.google\\.com|google\\.com\\/gsi|gsi\\/|appleid\\.apple\\.com|idmsa\\.apple\\.com/i.test(s)){try{w.SHX&&w.SHX.noG()}catch(e){}return null;}return oo.apply(w,arguments);};\n }catch(e){}\n try{\n  var st=document.createElement('style');st.id='shx-nog';\n  st.textContent='iframe[src*=\"accounts.google.com\"],iframe[src*=\"gsi\"],iframe[src*=\"appleid.apple.com\"],iframe[title*=\"Google\" i],iframe[title*=\"Apple\" i]{display:none!important;visibility:hidden!important;width:0!important;height:0!important;pointer-events:none!important}';\n  document.documentElement.appendChild(st);\n }catch(e){}\n var RX=/sign in with google|continue with google|use google|google\\s*(登录|登入|帐号|账号)|使用\\s*google|用\\s*google|sign in with apple|continue with apple|use apple|使用\\s*apple|apple\\s*(登录|登入|帐号|账号)/i;\n function isBad(el){try{var g=el.getAttribute?el.getAttribute.bind(el):null;var t=((g&&(g('aria-label')||g('data-testid')||g('title')||''))||'')+' '+(el.innerText||el.textContent||'');t=t.replace(/\\s+/g,' ').trim();return t.length>0&&t.length<90&&RX.test(t);}catch(e){return false;}}\n function allRoots(root,acc){try{var els=root.querySelectorAll('*');for(var i=0;i<els.length;i++){var el=els[i];if(el.shadowRoot){acc.push(el.shadowRoot);allRoots(el.shadowRoot,acc);}}}catch(e){}}\n function hide(el){try{var n=el;n.style.setProperty('display','none','important');n.style.setProperty('visibility','hidden','important');n.style.setProperty('pointer-events','none','important');n.setAttribute('data-shx-hidden','1');}catch(e){}}\n function sweepRoot(root){try{var els=root.querySelectorAll('button,a,[role=\"button\"],input[type=\"button\"],input[type=\"submit\"],[data-testid]');for(var i=0;i<els.length;i++){var el=els[i];if(el.getAttribute&&el.getAttribute('data-shx-hidden'))continue;if(isBad(el)){hide(el);try{w.SHX&&w.SHX.hid()}catch(x){}}}var fr=root.querySelectorAll('iframe');for(var j=0;j<fr.length;j++){var src=String(fr[j].src||'');if(/accounts\\.google\\.com|gsi|appleid\\.apple\\.com/i.test(src)){var pp=fr[j].parentElement;if(pp)pp.style.setProperty('display','none','important');fr[j].style.setProperty('display','none','important');}}}catch(e){}}\n function sweep(){try{sweepRoot(document);var roots=[];allRoots(document,roots);for(var i=0;i<roots.length;i++)sweepRoot(roots[i]);}catch(e){}}\n document.addEventListener('click',function(e){try{var t=e.target;for(var i=0;i<5&&t&&t.nodeType===1;i++){if(isBad(t)){e.preventDefault();e.stopPropagation();try{w.SHX&&w.SHX.noG()}catch(x){}return false;}t=(t.parentElement||null);}}catch(x){}},true);\n try{var mo=new MutationObserver(function(){sweep();});mo.observe(document.documentElement,{childList:true,subtree:true});}catch(e){}\n sweep();setTimeout(sweep,800);setTimeout(sweep,2000);setTimeout(sweep,4500);\n return 'ok';\n}catch(e){return 'err:'+e;}})()";
        try {
            web.evaluateJavascript(js, new ValueCallback<String>() {
                @Override public void onReceiveValue(String v) {
                    try { Diag.dlog("x", "login", "inject no-google result=" + v); } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable ignored) {}
    }

    // ================= v6.3: X 登录白屏 / 深链跳转 / 手动粘贴 Cookie =================

    /**
     * 把 intent:// 、twitter:// 、x:// 这类深链还原成 https 网址（交回 WebView 继续加载）。
     * 普通 http/https 返回 null（不拦截）。
     */
    static String deeplinkToHttps(String url) {
        if (url == null) return null;
        String u = url.trim();
        if (u.isEmpty() || u.startsWith("http://") || u.startsWith("https://") || u.startsWith("about:") || u.startsWith("javascript:")) return null;
        String lu = u.toLowerCase();
        if (lu.startsWith("intent:")) {
            try {
                Intent in = Intent.parseUri(u, Intent.URI_INTENT_SCHEME);
                if (in != null) {
                    String fb = in.getStringExtra("browser_fallback_url");
                    if (fb != null && fb.startsWith("http")) return fb;
                    String data = in.getDataString();
                    if (data != null && data.startsWith("http")) return data;
                    String scheme = in.getScheme();
                    String host = in.getData() == null ? null : in.getData().getHost();
                    String path = in.getData() == null ? "" : in.getData().getEncodedPath();
                    if ("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme)) {
                        if (host != null && !host.isEmpty()) return "https://" + host + (path == null ? "" : path);
                    }
                    if ("twitter".equalsIgnoreCase(scheme) || "x".equalsIgnoreCase(scheme)) {
                        return toXHttps(host, path, in.getData() == null ? "" : in.getData().getEncodedQuery());
                    }
                }
            } catch (Throwable ignored) {}
            // 兜底：手工拆 intent://host/path#Intent;scheme=https;...;end
            String body = u.substring("intent:".length());
            String scheme = "";
            int hash = body.indexOf("#Intent;");
            String left = hash >= 0 ? body.substring(0, hash) : body;
            if (hash >= 0) {
                int si = body.indexOf("scheme=", hash);
                if (si >= 0) { int e = body.indexOf(';', si); scheme = body.substring(si + 7, e < 0 ? body.length() : e); }
            }
            if (left.startsWith("//")) left = left.substring(2);
            if (left.startsWith("/")) left = "x.com" + left;
            if ("twitter".equalsIgnoreCase(scheme) || "x".equalsIgnoreCase(scheme) || scheme.isEmpty()) return "https://" + left;
            return null;
        }
        if (lu.startsWith("twitter://") || lu.startsWith("x://") || lu.startsWith("com.twitter.android://")) {
            try {
                Uri uri = Uri.parse(u);
                return toXHttps(uri.getHost(), uri.getEncodedPath(), uri.getEncodedQuery());
            } catch (Throwable t) { return "https://x.com/home"; }
        }
        // 其它不认识的 scheme（tg:// 、fb:// 等）直接吞掉，别让 WebView 报错白屏
        if (lu.contains("://")) {
            int i = lu.indexOf("://");
            String sc = lu.substring(0, i);
            if (sc.matches("[a-z][a-z0-9+.\\-]*")) return "about:blank";
        }
        return null;
    }

    private static String toXHttps(String host, String path, String query) {
        // twitter:// 深链的 host 可能是 user?with_replies 这类伪 host；只认已知的页面名
        String h = host == null ? "" : host;
        String p = path == null ? "" : path;
        String out;
        if (h.equals("home") || h.equals("i") || h.equals("login") || h.equals("settings") || h.startsWith("i/")) {
            out = "https://x.com/" + h + (p.startsWith("/") && !p.isEmpty() && !h.equals("i") ? p : p);
        } else if (h.equals("twitter.com") || h.equals("x.com") || h.equals("mobile.x.com") || h.equals("www.x.com")) {
            out = "https://x.com" + (p == null || p.isEmpty() ? "/home" : p);
        } else {
            out = "https://x.com/home";
        }
        if (query != null && !query.isEmpty() && !out.contains("?")) out += "?" + query;
        return out;
    }

    /** 页面报错（DNS / 断网 / SSL / 超时）→ 写 debug x 日志，并在界面上给可见提示 + 重试。 */
    private void onPageFailed(String url, int code, String desc) {
        String u = url == null ? "" : url;
        lastError = "错误码 " + code + "：" + (desc == null ? "" : desc);
        try {
            Diag.log("WebLogin", "page error " + platform + " code=" + code + " desc=" + desc + " url=" + Diag.urlForLog(u));
            Diag.dlog(platform, "login", "onReceivedError url=" + Diag.urlForLog(u) + " code=" + code + " desc=" + desc
                    + " cookieFields=[" + Cookies.keyFields(platform, Cookies.join(Cookies.collectFromWeb(this, platform))) + "]");
        } catch (Throwable ignored) {}
        String msg = "页面加载失败（" + lastError + "）。请检查 VPN 是否连好 / 换个节点，然后点「重试」。";
        showFailBox(msg);
        hint.setBackgroundColor(0xFFFFF3CD);
        hint.setText("加载失败：" + lastError + "。" + (u.contains("x.com") ? "多半是 VPN 没连上或节点被 X 拦了，换节点后点「重试」；已经输过安全码的话点「检测登录」试试。" : ""));
    }

    private void showFailBox(String msg) {
        try {
            if (failText != null) failText.setText(msg);
            if (failBox != null) failBox.setVisibility(View.VISIBLE);
        } catch (Throwable ignored) {}
    }

    private void hideFailBox() {
        try { if (failBox != null) failBox.setVisibility(View.GONE); } catch (Throwable ignored) {}
    }

    /** v7.3: X 登录页诊断 —— 记下 URL、readyState、__INITIAL_STATE__、各按钮文字/disabled/aria-disabled。 */
    private void probeXDiag(final String tag, final String url) {
        if (done || web == null || !"x".equals(platform)) return;
        final String js = "(function(){try{"
                + "var b=document.body;var o={u:String(location.href),rs:String(document.readyState),init:(typeof window.__INITIAL_STATE__),txt:b?((b.innerText||'').trim().length):-1,sc:document.scripts.length,btns:[]};"
                + "var a=document.querySelectorAll('button,[role=\"button\"],input[type=\"submit\"],a');"
                + "for(var i=0;i<a.length&&o.btns.length<12;i++){var e=a[i];var t=String((e.innerText||e.getAttribute('aria-label')||e.value||'')).replace(/\\s+/g,' ').trim().slice(0,18);"
                + "if(!t)continue;o.btns.push(t+'|dis='+(e.disabled===true)+'|ad='+(e.getAttribute('aria-disabled')||'-')+'|tab='+(e.getAttribute('tabindex')||'-'));}"
                + "return JSON.stringify(o);}catch(e){return 'ERR '+e}})()";
        try {
            web.evaluateJavascript(js, new ValueCallback<String>() {
                @Override public void onReceiveValue(String value) {
                    try { Diag.dlog("x", "login", "diag " + tag + " url=" + Diag.urlForLog(url) + " " + (value == null ? "null" : value)); } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable ignored) {}
    }

    /** 看完页面内容：如果正文是空的（白屏），提示「已提交安全码，正在确认登录…」并多检测几轮 cookie。 */
    private void probeXBlank(final String url) {
        if (done || web == null) return;
        try {
            web.evaluateJavascript("(function(){try{return document.body?(document.body.innerText||'').trim().length:0}catch(e){return -1}})()", new ValueCallback<String>() {
                @Override public void onReceiveValue(String value) {
                    if (done) return;
                    int n = -1;
                    try { n = Integer.parseInt(value == null ? "-1" : value.trim()); } catch (Throwable ignored) {}
                    try { Diag.dlog("x", "login", "blank probe url=" + Diag.urlForLog(url) + " textLen=" + n + " title=" + curTitle); } catch (Throwable ignored) {}
                    if (n >= 0 && n < 12) {
                        // 白屏：先多查几轮 cookie（安全码提交后 auth_token 可能要过几秒才落盘）
                        checkLogin();
                        if (!done && xProbeTries < 8) {
                            xProbeTries++;
                            h.postDelayed(new Runnable() { @Override public void run() { probeXBlank(url); } }, 1500);
                        }
                        if (!done) showXWaitHint(url);
                    }
                }
            });
        } catch (Throwable ignored) {}
    }

    private void showXWaitHint(String url) {
        if (done) return;
        hint.setBackgroundColor(0xFFFFF3CD);
        if (!xWaitHinted) {
            hint.setText("已提交安全码，正在确认登录… 登录完成后会自动返回。如果一直没反应：点「检测登录」；或者到手机浏览器登录 x.com 后点「粘贴 Cookie」。");
            try { Toast.makeText(this, "已提交安全码，正在确认登录…", Toast.LENGTH_SHORT).show(); } catch (Throwable ignored) {}
        } else {
            hint.setText("还没拿到 auth_token。可以点「检测登录」再试；不行就换 VPN 节点重登，或在手机浏览器登录 x.com 后点「粘贴 Cookie」。");
        }
        xWaitHinted = true;
        showFailBox("页面空白了（地址 " + Diag.urlForLog(url) + "）。如果刚才已输入安全码，点「检测登录」；没输过就点「重试」。");
        try {
            String hh = Cookies.join(Cookies.collectFromWeb(this, "x"));
            Diag.log("WebLogin", "x blank page url=" + Diag.urlForLog(url) + " cookieFields=[" + Cookies.keyFields("x", hh) + "]");
            Diag.dlog("x", "login", "white screen url=" + Diag.urlForLog(url) + " cookieFields=[" + Cookies.keyFields("x", hh) + "] loginKeyFound=" + (Cookies.loginKeyFoundPublic("x", hh) != null));
        } catch (Throwable ignored) {}
        try {
            final String at = url;
            new Thread(new Runnable() { @Override public void run() { Cookies.writeFailLog(WebLoginActivity.this, "x", at, "white screen after security code; title=" + curTitle); } }).start();
        } catch (Throwable ignored) {}
    }

    /** 「检测登录」：立刻 flush 并查一次 auth_token / ct0；有就保存退出，没有就去 x.com/home 试一次。 */
    private void xCheckNow() {
        try { CookieManager.getInstance().flush(); } catch (Throwable ignored) {}
        checkLogin();
        if (done) return;
        try {
            String hh = Cookies.join(Cookies.collectFromWeb(this, "x"));
            Diag.dlog("x", "login", "manual detect url=" + Diag.urlForLog(curUrl) + " cookieFields=[" + Cookies.keyFields("x", hh) + "] loginKeyFound=" + (Cookies.loginKeyFoundPublic("x", hh) != null));
        } catch (Throwable ignored) {}
        Toast.makeText(this, "还没检测到 auth_token / ct0。登录若已完成，稍等几秒再点；否则点「重试」重新登录", Toast.LENGTH_LONG).show();
        if (!done && web != null && (curUrl == null || !curUrl.contains("/home"))) {
            try { web.loadUrl("https://x.com/home"); } catch (Throwable ignored) {}
        }
    }

    /** v6.5: X 登录入口 —— 先问一句：推荐直接粘贴 Cookie（不依赖网页登录），或仍在网页里用账号密码登录。 */
    private void showXStartDialog() {
        if (done) return;
        try {
            new android.app.AlertDialog.Builder(this)
                    .setTitle("登录 X")
                    .setMessage("推荐直接在下面网页里用 X 账号 + 密码 + 两步验证安全码登录，成功会自动保存并返回（已改用桌面版 Chrome UA 打开，Google / Apple 登录已屏蔽）。\n\n如果页面按钮点不动、登不进去：点「粘贴 Cookie」，用其他浏览器（电脑 Chrome 按 F12，或手机 Kiwi 浏览器）登录 x.com 后把 auth_token、ct0 粘进来。")
                    .setPositiveButton("粘贴 Cookie", new android.content.DialogInterface.OnClickListener() {
                        @Override public void onClick(android.content.DialogInterface d, int w) { showPasteDialog(); }
                    })
                    .setNegativeButton("好的，在网页里登录", null)
                    .show();
        } catch (Throwable ignored) {}
    }

    /** 「粘贴 Cookie」：手动把浏览器里登录 x.com 后的 Cookie 粘进来（auth_token + ct0）。 */
    private void showPasteDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), dp(4));
        TextView tip = new TextView(this);
        tip.setText("在别的浏览器登录 x.com 后把 Cookie 粘进来：\n1) 手机用 Kiwi 浏览器（支持 Chrome 扩展，可装 Cookie 查看扩展）或 Via 等能看 Cookie 的浏览器登录 x.com；电脑 Chrome 则按 F12 → Application → Cookies → https://x.com。\n2) 找到 auth_token 和 ct0 两行，复制它们的值。\n3) 按 auth_token=...; ct0=... 的格式粘贴到下框。\n只保存在本机，不会上传。");
        tip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tip.setTextColor(0xFF555555);
        box.addView(tip, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        final EditText ed = new EditText(this);
        ed.setHint("auth_token=...; ct0=...");
        ed.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        ed.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        ed.setMinLines(4);
        box.addView(ed, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        new android.app.AlertDialog.Builder(this)
                .setTitle("粘贴 X 的 Cookie")
                .setView(box)
                .setPositiveButton("保存", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        String txt = ed.getText() == null ? "" : ed.getText().toString();
                        String saved = Cookies.saveText(WebLoginActivity.this, "x", txt);
                        if (saved.isEmpty()) {
                            Toast.makeText(WebLoginActivity.this, "没找到 auth_token：请确认复制的是 x.com 的完整 Cookie（auth_token=...; ct0=...）", Toast.LENGTH_LONG).show();
                            return;
                        }
                        done = true;
                        loggedOnce = true;
                        h.removeCallbacks(poll);
                        h.removeCallbacks(waitHint);
                        try { CookieManager.getInstance().flush(); } catch (Throwable ignored) {}
                        Diag.log("WebLogin", "x cookie pasted logged=true fields=" + Cookies.keyFields("x", Cookies.header("x")));
                        try { Diag.dlog("x", "login", "paste cookie saved fields=[" + Cookies.keyFields("x", Cookies.header("x")) + "]"); } catch (Throwable ignored) {}
                        Toast.makeText(WebLoginActivity.this, "已获取登录信息", Toast.LENGTH_SHORT).show();
                        try {
                            Intent out = new Intent();
                            out.putExtra(EXTRA_PLATFORM, "x");
                            out.putExtra("logged", true);
                            setResult(RESULT_OK, out);
                        } catch (Throwable ignored) {}
                        finish();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    @Override public void onBackPressed() {
        if (web != null && web.canGoBack()) { web.goBack(); return; }
        super.onBackPressed();
    }

    @Override protected void onDestroy() {
        if (!done && !loggedOnce) {
            // v5.0: 没登录就退出了 -> 记录当前 URL 和 cookie 名（不含值），便于排查登录页问题
            final String why = "closed without login; title=" + curTitle;
            final String at = curUrl;
            new Thread(new Runnable() { @Override public void run() { Cookies.writeFailLog(WebLoginActivity.this, platform, at, why); } }).start();
        }
        done = true;
        loggedOnce = true;
        h.removeCallbacks(poll);
        h.removeCallbacks(waitHint);
        try { if (web != null) { web.stopLoading(); web.destroy(); } } catch (Throwable ignored) {}
        super.onDestroy();
    }
}
