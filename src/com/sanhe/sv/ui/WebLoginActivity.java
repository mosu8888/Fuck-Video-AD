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
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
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
    private final Runnable waitHint = new Runnable() { @Override public void run() {
        if (done || waitHinted) return;
        waitHinted = true;
        if (Cookies.loginKeyFoundPublic(platform, Cookies.join(Cookies.collectFromWeb(WebLoginActivity.this, platform))) != null) return;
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
        ws.setCacheMode(WebSettings.LOAD_DEFAULT);
        // v4.8: "normal phone browser" user agent — plain WebView UA with "wv" removed
        // v4.9: 抖音 / 快手 / 小红书 的登录页在手机 UA 下会跳下载页或 404 -> 这三个用电脑版 UA；B站继续手机 UA
        try {
            String ua = ws.getUserAgentString();
            // v5.0: 快手/B站 用 Chrome 手机 UA（移动版页面）；抖音/小红书 继续电脑 UA
            if (Cookies.wantsDesktopUa(platform)) ua = Cookies.UA_DESKTOP;
            else ua = Cookies.UA_MOBILE;
            ws.setUserAgentString(ua);
        } catch (Throwable ignored) {}
        try {
            CookieManager cm = CookieManager.getInstance();
            cm.setAcceptCookie(true);
            cm.setAcceptThirdPartyCookies(web, true);
        } catch (Throwable ignored) {}
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, String url) { return false; }
            @Override public void onPageStarted(WebView v, String url, android.graphics.Bitmap fav) {
                if (bar != null) { bar.setProgress(10); }
                if (url != null) curUrl = url;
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
                h.postDelayed(new Runnable() { @Override public void run() { checkLogin(); } }, 1200);
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override public void onProgressChanged(WebView v, int p) { if (bar != null) bar.setProgress(p); }
            @Override public void onReceivedTitle(WebView v, String title) {
                if (title != null) curTitle = title;
            }
        });
        root.addView(web, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // bottom bar: manual confirm
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        bottom.setBackgroundColor(0xFF1B1B1E);
        bottom.setPadding(dp(12), dp(10), dp(12), dp(10));
        bottom.setGravity(Gravity.CENTER_VERTICAL);
        TextView tip = new TextView(this);
        tip.setText("登录完成会自动返回");
        tip.setTextColor(0xFF9E9E9E);
        tip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        bottom.addView(tip, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView save = new TextView(this);
        save.setText("已登录，保存并返回");
        save.setTextColor(Color.WHITE);
        save.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        save.getPaint().setFakeBoldText(true);
        save.setGravity(Gravity.CENTER);
        save.setPadding(dp(16), dp(10), dp(16), dp(10));
        GradientDrawable sbg = new GradientDrawable();
        sbg.setCornerRadius(dp(18));
        sbg.setColor(0xFFFE2C55);
        save.setBackground(sbg);
        save.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { saveNow(true); } });
        bottom.addView(save, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(bottom, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        setContentView(root);
        applyInsets(root);
        try { baseLoginFp = loginFp(); } catch (Throwable ignored) {}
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
