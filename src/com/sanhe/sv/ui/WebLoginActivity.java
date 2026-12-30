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

    private String platform = "";
    private WebView web;
    private ProgressBar bar;
    private TextView hint;
    private boolean done = false;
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
        hint.setText("在下面这个网页里登录「" + label + "」。登录成功后会自动返回，并提示「已获取登录信息」。（检测字段：" + Cookies.primaryKey(platform) + "）");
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
            if (Cookies.wantsDesktopUa(platform)) {
                ua = Cookies.UA_DESKTOP;
            } else if (ua != null) {
                ua = ua.replace("; wv)", ")").replace(" wv", "");
                if (!ua.contains("Mobile")) ua = ua + " Mobile";
            }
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
            }
            @Override public void onPageFinished(WebView v, String url) {
                if (bar != null) bar.setProgress(100);
                h.postDelayed(new Runnable() { @Override public void run() { checkLogin(); } }, 1200);
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override public void onProgressChanged(WebView v, int p) { if (bar != null) bar.setProgress(p); }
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
        web.loadUrl(Cookies.loginUrl(platform));
        Diag.log("WebLogin", "open " + platform + " " + Cookies.loginUrl(platform));
        h.postDelayed(poll, 1500);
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
            LinkedHashMap<String, String> m = Cookies.collectFromWeb(this, platform);
            String header = Cookies.join(m);
            if (header.isEmpty()) return;
            boolean in = Cookies.loginKeyFoundPublic(platform, header) != null;
            if (in) saveNow(false);
        } catch (Throwable t) { Diag.log("WebLogin", "check failed " + t); }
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
            Toast.makeText(this, "还没有登录：没检测到 " + Cookies.label(platform) + " 的 " + Cookies.primaryKey(platform) + "，请先在上面的页面完成登录", Toast.LENGTH_LONG).show();
            return;
        }
        if (TextUtils.isEmpty(header)) {
            if (manual) Toast.makeText(this, "还没有拿到任何 Cookie，请先在网页里完成登录", Toast.LENGTH_SHORT).show();
            return;
        }
        // 真正保存（写本地 + sherror 日志）放在校验通过之后，避免未登录的游客 cookie 覆盖掉原来的登录态
        try { header = Cookies.saveFromWeb(this, platform); } catch (Throwable t) { header = ""; }
        done = true;
        h.removeCallbacks(poll);
        try { CookieManager.getInstance().flush(); } catch (Throwable ignored) {}
        com.sanhe.sv.diag.Diag.log("WebLogin", "saved " + platform + " logged=" + logged + " manual=" + manual);
        Toast.makeText(this, logged ? "已获取登录信息" : "已保存 Cookie（未检测到登录字段）", Toast.LENGTH_SHORT).show();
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
        done = true;
        h.removeCallbacks(poll);
        try { if (web != null) { web.stopLoading(); web.destroy(); } } catch (Throwable ignored) {}
        super.onDestroy();
    }
}
