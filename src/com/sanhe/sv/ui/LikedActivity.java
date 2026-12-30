package com.sanhe.sv.ui;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import com.sanhe.sv.data.Store;
import com.sanhe.sv.model.Item;
import com.sanhe.sv.net.DouyinApi;
import com.sanhe.sv.net.Http;
import com.sanhe.sv.net.KsApi;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** "我的": local-only liked list. No login needed. */
public class LikedActivity extends Activity {
    private Store store;
    private List<Item> items = new ArrayList<>();
    private Adapter adapter;
    private TextView countView;
    private LinearLayout emptyView;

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

        // header (v2.6): centered title, no "返回" text, a bigger arrow with a larger touch area on the left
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
        title.setText("点过赞");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        title.getPaint().setFakeBoldText(true);
        title.setGravity(Gravity.CENTER);
        head.addView(title, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(52), Gravity.CENTER));
        // v4.8: 设置 entry (top right): login / cookies for 抖音 · 快手 · B站 · 小红书
        TextView settings = new TextView(this);
        settings.setText("设置");
        settings.setTextColor(Color.WHITE);
        settings.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        settings.setGravity(Gravity.CENTER);
        settings.setPadding(dp(12), dp(8), dp(12), dp(8));
        android.graphics.drawable.GradientDrawable sgbg = new android.graphics.drawable.GradientDrawable();
        sgbg.setCornerRadius(dp(16));
        sgbg.setColor(0xFF2E2E33);
        settings.setBackground(sgbg);
        settings.setContentDescription("设置");
        settings.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
            try { startActivity(new Intent(LikedActivity.this, SettingsActivity.class)); }
            catch (Throwable t) { android.widget.Toast.makeText(LikedActivity.this, "打不开设置", android.widget.Toast.LENGTH_SHORT).show(); }
        }});
        FrameLayout.LayoutParams stlp = new FrameLayout.LayoutParams(dp(60), dp(32), Gravity.END | Gravity.CENTER_VERTICAL);
        stlp.rightMargin = dp(10);
        head.addView(settings, stlp);
        col.addView(head, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)));

        countView = new TextView(this);
        countView.setTextColor(0xFF8A8A8E);
        countView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        countView.setPadding(dp(16), dp(10), dp(16), dp(6));
        col.addView(countView, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        ListView list = new ListView(this);
        list.setDivider(null);
        list.setDividerHeight(0);
        list.setBackgroundColor(Color.TRANSPARENT);
        adapter = new Adapter();
        list.setAdapter(adapter);
        col.addView(list, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        emptyView = new LinearLayout(this);
        emptyView.setOrientation(LinearLayout.VERTICAL);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setPadding(dp(28), dp(28), dp(28), dp(28));
        TextView et = new TextView(this);
        et.setText("还没有赞过的视频\n\n刷视频时点右侧的「很赞」，\n视频就会出现在这里\n\n只保存在本机，不需要登录，卸载即清空");
        et.setTextColor(0xFF9E9E9E);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        et.setGravity(Gravity.CENTER);
        et.setLineSpacing(dp(3), 1f);
        emptyView.addView(et);
        root.addView(emptyView, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        setContentView(root);
        applyInsets(root);
        reload();
    }

    private void applyInsets(View root) {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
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

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        PlayDialog.handlePermissionResult(requestCode, grantResults);
    }

    @Override protected void onResume() {
        super.onResume(); Awake.onResume(this); reload();
        // the list itself is always upright; a landscape clip replayed in PlayDialog may unlock sensor rotation
        if (!PlayDialog.isShowing()) Orientation.apply(this, false);
    }

    @Override protected void onPause() { super.onPause(); Awake.onPause(this); }

    private void reload() {
        items = store.likedList();
        adapter.notifyDataSetChanged();
        countView.setText("共 " + items.size() + " 条 · 仅存本机 · 点视频可以再看一遍");
        emptyView.setVisibility(items.isEmpty() ? View.VISIBLE : View.GONE);
    }

    static String platName(String p) { return "dy".equals(p) ? "抖音" : ("ks".equals(p) ? "快手" : ("bv".equals(p) ? "B站" : ("dylive".equals(p) ? "抖音直播" : ("kslive".equals(p) ? "快手直播" : ("bvlive".equals(p) ? "B站直播" : "小红书"))))); }

    class Adapter extends BaseAdapter {
        @Override public int getCount() { return items.size(); }
        @Override public Object getItem(int i) { return items.get(i); }
        @Override public long getItemId(int i) { return i; }
        @Override public View getView(int i, View cv, ViewGroup parent) {
            LinearLayout row;
            ImageView cover;
            TextView title, sub, unlike;
            if (cv instanceof LinearLayout) {
                row = (LinearLayout) cv;
                cover = (ImageView) row.getChildAt(0);
                LinearLayout mid = (LinearLayout) row.getChildAt(1);
                title = (TextView) mid.getChildAt(0);
                sub = (TextView) mid.getChildAt(1);
                unlike = (TextView) row.getChildAt(2);
            } else {
                row = new LinearLayout(LikedActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(14), dp(10), dp(8), dp(10));
                row.setLayoutParams(new AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                cover = new ImageView(LikedActivity.this);
                cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
                cover.setBackgroundColor(0xFF2A2A2E);
                row.addView(cover, new LinearLayout.LayoutParams(dp(66), dp(88)));
                LinearLayout mid = new LinearLayout(LikedActivity.this);
                mid.setOrientation(LinearLayout.VERTICAL);
                LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                mlp.leftMargin = dp(12);
                row.addView(mid, mlp);
                title = new TextView(LikedActivity.this);
                title.setTextColor(Color.WHITE);
                title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                title.setMaxLines(3);
                title.setEllipsize(android.text.TextUtils.TruncateAt.END);
                mid.addView(title);
                sub = new TextView(LikedActivity.this);
                sub.setTextColor(0xFF8A8A8E);
                sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                slp.topMargin = dp(6);
                mid.addView(sub, slp);
                unlike = new TextView(LikedActivity.this);
                unlike.setText("取消赞");
                unlike.setTextColor(0xFF9E9E9E);
                unlike.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                unlike.setPadding(dp(10), dp(12), dp(8), dp(12));
                row.addView(unlike);
            }
            final Item it = items.get(i);
            title.setText(it.title == null || it.title.isEmpty() ? "（无标题）" : it.title.trim());
            sub.setText("@" + it.author + " · " + platName(it.platform));
            Map<String, String> ch = "kslive".equals(it.platform) ? Http.map("User-Agent", KsApi.UA, "Referer", "https://live.kuaishou.com/")
                    : "bvlive".equals(it.platform) ? Http.map("User-Agent", com.sanhe.sv.net.BiliApi.UA, "Referer", "https://live.bilibili.com/")
                    : ("dy".equals(it.platform) || "dylive".equals(it.platform)) ? Http.map("User-Agent", DouyinApi.UA, "Referer", "https://www.douyin.com/")
                    : ("ks".equals(it.platform) ? Http.map("User-Agent", KsApi.UA, "Referer", "https://www.kuaishou.com/")
                    : ("bv".equals(it.platform) ? Http.map("User-Agent", com.sanhe.sv.net.BiliApi.UA, "Referer", com.sanhe.sv.net.BiliApi.REFERER) : null));
            if (it.coverUrl != null && !it.coverUrl.isEmpty()) ImageLoader.load(it.coverUrl, cover, ch); else cover.setImageDrawable(null);
            row.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { PlayDialog.show(LikedActivity.this, it); } });
            unlike.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
                store.removeLike(it.key());
                reload();
            }});
            return row;
        }
    }
}
