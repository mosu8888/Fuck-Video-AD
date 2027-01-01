package com.sanhe.sv.ui;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.sanhe.sv.auth.Cookies;
import com.sanhe.sv.data.Store;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * v4.8: 「我的 → Cookie」 — one login entry per platform (抖音 / 快手 / B站 / 小红书).
 * v4.9: 标题改为「Cookie 登录」（按钮文案同步改成 Cookie）。
 * Each row shows whether a login cookie is saved, how many cookies there are, the key fields,
 * when it was last refreshed and the sherror log file name; buttons: 登录 / 重新登录 and 清除.
 */
public class SettingsActivity extends Activity {
    private LinearLayout list;
    private Store store;
    // v5.5: 抖音卡片的登录状态标签（检测结果回来后原地刷新，不重建整页）
    private TextView dyStatusView;
    private boolean dyLogged = false;

    private int dp(float v) { return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        store = Store.get(this);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF111113);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        root.addView(col, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // header
        FrameLayout head = new FrameLayout(this);
        head.setBackgroundColor(0xFF1B1B1E);
        TextView back = new TextView(this);
        back.setText("\u2039");
        back.setTextColor(Color.WHITE);
        back.setTextSize(TypedValue.COMPLEX_UNIT_SP, 34);
        back.setGravity(Gravity.CENTER);
        back.setIncludeFontPadding(false);
        back.setContentDescription("返回");
        back.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { finish(); } });
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(dp(56), dp(52), Gravity.START | Gravity.CENTER_VERTICAL);
        blp.leftMargin = dp(4);
        head.addView(back, blp);
        TextView title = new TextView(this);
        title.setText("Cookie 登录");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        title.getPaint().setFakeBoldText(true);
        title.setGravity(Gravity.CENTER);
        head.addView(title, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(52), Gravity.CENTER));
        col.addView(head, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)));

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(0xFF111113);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(14), dp(12), dp(14), dp(24));
        sv.addView(list, new ScrollView.LayoutParams(ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        col.addView(sv, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        applyInsets(root);
        build();
    }

    private void applyInsets(View root) {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener(new android.view.View.OnApplyWindowInsetsListener() {
                @Override public android.view.WindowInsets onApplyWindowInsets(View v, android.view.WindowInsets in) {
                    android.graphics.Insets i = in.getInsets(android.view.WindowInsets.Type.systemBars());
                    v.setPadding(0, i.top, 0, i.bottom);
                    return in;
                }
            });
        }
        getWindow().setStatusBarColor(0xFF1B1B1E);
        getWindow().setNavigationBarColor(0xFF111113);
    }

    @Override public void onUserInteraction() { super.onUserInteraction(); Awake.onUserInteraction(this); }
    @Override protected void onResume() { super.onResume(); Awake.onResume(this); build(); }
    @Override protected void onPause() { super.onPause(); Awake.onPause(this); }
    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        PlayDialog.handlePermissionResult(requestCode, grantResults);
    }

    /** Rebuilds the four platform cards from the current store. */
    private void build() {
        if (list == null) return;
        list.removeAllViews();
        dyStatusView = null; dyLogged = false;

        TextView intro = new TextView(this);
        intro.setText("在这里登录各平台网页版，App 会自动取到 Cookie 并保存（只存本机，不会上传）。\n登录后的身份会用在刷视频 / 搜索的请求里；Cookie 同时会在日志文件夹 sherror 里留一份 cookie_平台_v48_时间.txt，方便排查。");
        intro.setTextColor(0xFF9E9E9E);
        intro.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        intro.setLineSpacing(dp(3), 1f);
        intro.setPadding(dp(4), dp(2), dp(4), dp(12));
        list.addView(intro);

        // v6.2: 小红书入口隐藏（Cookies.SHOW_XHS=false 时不在设置页出现）；微博 / X 显示
        // v7.4: 未登录的平台排在最上面（优先去登录），已登录的往下排；保持原有相对顺序
        String[] vis = Cookies.visiblePlatforms();
        java.util.ArrayList<String> todo = new java.util.ArrayList<String>();
        java.util.ArrayList<String> done = new java.util.ArrayList<String>();
        for (String p : vis) {
            String hh = Cookies.header(p);
            if (Cookies.loginKeyFoundPublic(p, hh) != null) done.add(p); else todo.add(p);
        }
        for (String p : todo) list.addView(card(p));
        for (String p : done) list.addView(card(p));

        // v6.0: 调试日志开关（默认关闭）
        list.addView(dbgCard());

        TextView foot = new TextView(this);
        foot.setText("没有登录＝游客模式：小抖 / 小快 / 小B 照常能刷；小博（微博）和小X（X）的推荐流必须登录，未登录时会提示去登录。\nCookie 失效时重新登录一次即可。");
        foot.setTextColor(0xFF77777C);
        foot.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        foot.setLineSpacing(dp(3), 1f);
        foot.setPadding(dp(4), dp(12), dp(4), dp(4));
        list.addView(foot);

        // v5.5: 抖音登录是真登录的话，后台用这份 Cookie 真测一次搜索接口；结果回来刷新卡片上的状态和放大镜开关
        if (dyStatusView != null) {
            refreshDyStatus();
            com.sanhe.sv.auth.DyLogin.ensureProbe(this, new Runnable() { @Override public void run() { refreshDyStatus(); } });
        }
    }

    /** v5.5: 抖音卡片状态 = 设置页「已登录」的唯一口径（含会话字段）+ 检测结果，和小抖放大镜的显示条件完全一致。 */
    private void refreshDyStatus() {
        final TextView v = dyStatusView;
        if (v == null || !dyLogged) return;
        int st = com.sanhe.sv.auth.DyLogin.state(this);
        if (st == com.sanhe.sv.auth.DyLogin.ST_OK) {
            v.setText("已登录 · 搜索可用");
            v.setTextColor(0xFF3DDC84);
            v.setBackground(round(0x223DDC84, 10));
        } else if (st == com.sanhe.sv.auth.DyLogin.ST_FAIL) {
            v.setText("已登录 · 检测未通过");
            v.setTextColor(0xFFFFB74D);
            v.setBackground(round(0x22FFB74D, 10));
        } else {
            v.setText("已登录 · 检测中…");
            v.setTextColor(0xFF3DDC84);
            v.setBackground(round(0x223DDC84, 10));
        }
    }

    private GradientDrawable round(int color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private View card(final String p) {
        String header = Cookies.header(p);
        String key = Cookies.loginKeyFoundPublic(p, header);
        boolean hasCookie = !header.isEmpty();
        boolean logged = key != null;

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(round(0xFF1B1B1E, 12));
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        clp.bottomMargin = dp(10);
        card.setLayoutParams(clp);

        // name + status
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = new TextView(this);
        name.setText(Cookies.label(p));
        name.setTextColor(Color.WHITE);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        name.getPaint().setFakeBoldText(true);
        top.addView(name, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView status = new TextView(this);
        if (logged) status.setText("已登录");
        // v5.3: 只有游客字段（如 B站 的 buvid3 / 小红书 的匿名 web_session）不算已保存 —— 明说未登录、请重新登录
        else if (hasCookie) status.setText("未登录 · 请重新登录");
        else status.setText("未登录 · 游客");
        status.setTextColor(logged ? 0xFF3DDC84 : (hasCookie ? 0xFFFFB74D : 0xFF8A8A8E));
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        status.setPadding(dp(8), dp(3), dp(8), dp(3));
        status.setBackground(round(logged ? 0x223DDC84 : (hasCookie ? 0x22FFB74D : 0x228A8A8E), 10));
        if (Cookies.DY.equals(p)) {
            dyStatusView = status; dyLogged = logged;
            if (logged) refreshDyStatus();
        }
        top.addView(status, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        card.addView(top);

        // detail lines
        TextView meta = new TextView(this);
        StringBuilder sb = new StringBuilder();
        if (hasCookie) {
            int n = store == null ? 0 : store.cookieCount(p);
            if (n <= 0) n = Cookies.parse(header).size();
            sb.append("Cookie ").append(n).append(" 项");
            String kf = Cookies.keyFields(p, header);
            if (!kf.isEmpty()) sb.append(" · 含 ").append(kf);
            long t = store == null ? 0L : store.cookieTime(p);
            if (t > 0) sb.append("\n获取时间 ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(new Date(t)));
            String f = store == null ? "" : store.cookieFile(p);
            if (f != null && !f.isEmpty()) sb.append("\n日志文件 sherror/").append(f);
            if (!logged) {
                if (Cookies.BV.equals(p)) sb.append("\n（当前只有游客 Cookie，如 buvid3，不含 SESSDATA —— 不算登录，点「重新登录」扫码即可）");
                else sb.append("\n（当前保存的 Cookie 里没有登录字段 —— 不算登录，请点「重新登录」）");
            } else if (Cookies.DY.equals(p)) {
                sb.append("\n（小抖右上角的搜索按钮只在「已登录 · 搜索可用」时显示；检测未通过就重新登录抖音）");
            }
        } else {
            sb.append(loggedOrGuestNote(p));
        }
        meta.setText(sb.toString());
        meta.setTextColor(0xFF9E9E9E);
        meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        meta.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = dp(6);
        card.addView(meta, mlp);

        // buttons
        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(10);

        TextView login = new TextView(this);
        login.setText(hasCookie ? "重新登录" : "去登录");
        login.setTextColor(Color.WHITE);
        login.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        login.getPaint().setFakeBoldText(true);
        login.setGravity(Gravity.CENTER);
        login.setPadding(dp(18), dp(9), dp(18), dp(9));
        login.setBackground(round(0xFFFE2C55, 18));
        login.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                Intent in = new Intent(SettingsActivity.this, WebLoginActivity.class);
                in.putExtra(WebLoginActivity.EXTRA_PLATFORM, p);
                try { startActivity(in); } catch (Throwable t) { Toast.makeText(SettingsActivity.this, "打不开登录页", Toast.LENGTH_SHORT).show(); }
            }
        });
        btns.addView(login, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        if (hasCookie) {
            TextView clear = new TextView(this);
            clear.setText("清除 Cookie");
            clear.setTextColor(0xFFCFCFD4);
            clear.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            clear.setGravity(Gravity.CENTER);
            clear.setPadding(dp(16), dp(9), dp(16), dp(9));
            clear.setBackground(round(0xFF2A2A2E, 18));
            LinearLayout.LayoutParams xlp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            xlp.leftMargin = dp(10);
            clear.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    Cookies.clear(SettingsActivity.this, p);
                    Toast.makeText(SettingsActivity.this, "已清除" + Cookies.label(p) + " Cookie", Toast.LENGTH_SHORT).show();
                    build();
                }
            });
            btns.addView(clear, xlp);
        }
        card.addView(btns, blp);
        if (Cookies.XHS.equals(p)) {
            // v10.7: 粘贴电脑浏览器小红书 Cookie（游客/登录都行）导入测试
            final android.widget.EditText ckField = new android.widget.EditText(this);
            ckField.setHint("粘贴电脑浏览器小红书 Cookie（整段）");
            ckField.setTextColor(Color.WHITE);
            ckField.setHintTextColor(0xFF77777C);
            ckField.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            ckField.setBackground(round(0xFF26262A, 10));
            ckField.setPadding(dp(10), dp(8), dp(10), dp(8));
            LinearLayout.LayoutParams ckLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            ckLp.topMargin = dp(12);
            card.addView(ckField, ckLp);
            TextView ckSave = new TextView(this);
            ckSave.setText("保存粘贴的Cookie");
            ckSave.setTextColor(Color.WHITE);
            ckSave.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            ckSave.setPadding(dp(14), dp(8), dp(14), dp(8));
            ckSave.setBackground(round(0xFF6A1B9A, 10));
            ckSave.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
                String raw = ckField.getText().toString().trim();
                if (raw.isEmpty()) { Toast.makeText(SettingsActivity.this, "先粘贴 Cookie", Toast.LENGTH_SHORT).show(); return; }
                String r = Cookies.saveText(SettingsActivity.this, Cookies.XHS, raw);
                Toast.makeText(SettingsActivity.this, "已保存：" + r, Toast.LENGTH_LONG).show();
                build();
            } });
            LinearLayout ckRow = new LinearLayout(this);
            ckRow.setOrientation(LinearLayout.HORIZONTAL);
            ckRow.setPadding(0, dp(10), 0, 0);
            ckRow.addView(ckSave, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            card.addView(ckRow);
        }
        return card;
    }

    /** v6.0: 「调试日志」卡片 —— 默认关；打开后才写 debug_* 并自动上传（只上传不含 cookie 值的排查日志）。 */
    private View dbgCard() {
        final boolean on = com.sanhe.sv.diag.Diag.debugEnabled();
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(round(0xFF1B1B1E, 12));
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        clp.bottomMargin = dp(10);
        card.setLayoutParams(clp);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = new TextView(this);
        name.setText("调试日志");
        name.setTextColor(Color.WHITE);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        name.getPaint().setFakeBoldText(true);
        top.addView(name, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        final TextView sw = new TextView(this);
        sw.setText(on ? "已开启 · 点击关闭" : "已关闭 · 点击开启");
        sw.setTextColor(on ? 0xFF3DDC84 : 0xFF9E9E9E);
        sw.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        sw.setPadding(dp(10), dp(6), dp(10), dp(6));
        sw.setBackground(round(on ? 0x223DDC84 : 0x228A8A8E, 10));
        sw.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
            com.sanhe.sv.diag.Diag.setDebugEnabled(SettingsActivity.this, !com.sanhe.sv.diag.Diag.debugEnabled());
            build();
        } });
        top.addView(sw, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        card.addView(top);

        TextView desc = new TextView(this);
        desc.setText("默认关闭。开启后记录排查日志（不含 Cookie / 令牌的值）保存在本机 sherror；下方填好 GitHub 私有仓库和 token 后，日志还会自动上传到该仓库，方便在线排查。");
        desc.setTextColor(0xFF9E9E9E);
        desc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        desc.setLineSpacing(dp(3), 1f);
        desc.setPadding(0, dp(8), 0, 0);
        card.addView(desc);

        // v10.2: GitHub 私有仓库日志上传配置（owner/repo/token 只存本机）
        android.content.SharedPreferences sp = getSharedPreferences(com.sanhe.sv.diag.GhLogUploader.PREF, MODE_PRIVATE);
        final android.widget.EditText[] fields = new android.widget.EditText[3];
        String[] hints = {"GitHub 用户名（owner）", "私有仓库名（repo）", "Token（只限该仓库）"};
        String[] keys = {"owner", "repo", "token"};
        for (int i = 0; i < 3; i++) {
            android.widget.EditText et = new android.widget.EditText(this);
            et.setHint(hints[i]);
            et.setText(sp.getString(keys[i], ""));
            et.setTextColor(Color.WHITE);
            et.setHintTextColor(0xFF77777C);
            et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            et.setSingleLine(true);
            if (i == 2) et.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
            et.setBackground(round(0xFF26262A, 10));
            et.setPadding(dp(10), dp(8), dp(10), dp(8));
            LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            elp.topMargin = dp(8);
            card.addView(et, elp);
            fields[i] = et;
        }
        final TextView ghStatus = new TextView(this);
        ghStatus.setText(com.sanhe.sv.diag.GhLogUploader.status());
        ghStatus.setTextColor(0xFF9E9E9E);
        ghStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        ghStatus.setPadding(0, dp(8), 0, 0);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(10), 0, 0);
        TextView save = new TextView(this);
        save.setText("保存并立即上传");
        save.setTextColor(Color.WHITE);
        save.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        save.setPadding(dp(14), dp(8), dp(14), dp(8));
        save.setBackground(round(0xFF2E7D32, 10));
        save.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
            android.content.SharedPreferences.Editor ed = getSharedPreferences(com.sanhe.sv.diag.GhLogUploader.PREF, MODE_PRIVATE).edit();
            ed.putString("owner", fields[0].getText().toString().trim());
            ed.putString("repo", fields[1].getText().toString().trim());
            ed.putString("token", fields[2].getText().toString().trim());
            ed.apply();
            com.sanhe.sv.diag.GhLogUploader.init(SettingsActivity.this);
            ghStatus.setText("上传中…");
            new Thread(new Runnable() { @Override public void run() {
                final String r = com.sanhe.sv.diag.GhLogUploader.flushNow();
                runOnUiThread(new Runnable() { @Override public void run() { ghStatus.setText(r); } });
            } }).start();
        } });
        row.addView(save, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        card.addView(row);
        card.addView(ghStatus);
        return card;
    }

    private String loggedOrGuestNote(String p) {
        if (Cookies.XHS.equals(p)) return "小红书推荐流需要登录后才有数据（未登录时接口只返回登录页）。";
        if (Cookies.WB.equals(p)) return "微博推荐视频流需要登录（游客请求会被要求登录，返回 ok:-100）。登录后小博 tab 自动取流。";
        if (Cookies.X.equals(p)) return "X 的视频时间线需要登录 cookie（auth_token + ct0）。未登录只能试游客接口，通常会被拒绝。";
        if (Cookies.DY.equals(p)) return "游客也能刷推荐；登录后推荐带上账号身份，登录检测通过后小抖才有搜索按钮。";
        if (Cookies.KS.equals(p)) return "游客也能刷推荐；评论等接口游客容易被滑块验证。";
        if (Cookies.BV.equals(p)) return "游客也能刷推荐；登录后清晰度与接口权限更高。";
        return "";
    }
}
