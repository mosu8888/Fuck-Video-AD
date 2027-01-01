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
    // v4.8: bottom 「撤回」 bar shown for 3 s after an un-like
    private View undoBar, undoFill, undoTrack;
    private TextView undoText, undoBtn;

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
        // v4.9: 文案改成「Cookie」，按钮宽高随文字自适应 + 内边距留够，文字不再被圆角按钮裁切
        TextView settings = new TextView(this);
        settings.setText("Cookie");
        settings.setTextColor(Color.WHITE);
        settings.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        settings.setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD);
        settings.setGravity(Gravity.CENTER);
        settings.setIncludeFontPadding(false);
        settings.setSingleLine(true);
        settings.setPadding(dp(14), 0, dp(14), 0);
        settings.setMinHeight(dp(32));
        settings.setMinimumHeight(dp(32));
        android.graphics.drawable.GradientDrawable sgbg = new android.graphics.drawable.GradientDrawable();
        sgbg.setCornerRadius(dp(16));
        sgbg.setColor(0xFF2E2E33);
        settings.setBackground(sgbg);
        settings.setContentDescription("Cookie 登录");
        settings.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
            try { startActivity(new Intent(LikedActivity.this, SettingsActivity.class)); }
            catch (Throwable t) { android.widget.Toast.makeText(LikedActivity.this, "打不开 Cookie 登录", android.widget.Toast.LENGTH_SHORT).show(); }
        }});
        FrameLayout.LayoutParams stlp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, dp(32), Gravity.END | Gravity.CENTER_VERTICAL);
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

        // v4.8: undo bar (bottom, above the list) — 「已取消赞 · N 秒内可撤回」 + 撤回 button + thin countdown line
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.VERTICAL);
        android.graphics.drawable.GradientDrawable bgb = new android.graphics.drawable.GradientDrawable();
        bgb.setCornerRadius(dp(14));
        bgb.setColor(0xFF2A2A2E);
        bar.setBackground(bgb);
        bar.setElevation(dp(8));
        bar.setPadding(dp(14), dp(10), dp(10), dp(8));
        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);
        undoText = new TextView(this);
        undoText.setText("已取消赞 · 3 秒内可撤回");
        undoText.setTextColor(Color.WHITE);
        undoText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        topRow.addView(undoText, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        undoBtn = new TextView(this);
        undoBtn.setText("撤回");
        undoBtn.setTextColor(Color.WHITE);
        undoBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        undoBtn.getPaint().setFakeBoldText(true);
        undoBtn.setGravity(Gravity.CENTER);
        undoBtn.setPadding(dp(18), dp(7), dp(18), dp(7));
        android.graphics.drawable.GradientDrawable ubbg = new android.graphics.drawable.GradientDrawable();
        ubbg.setCornerRadius(dp(16));
        ubbg.setColor(0xFFFE2C55);
        undoBtn.setBackground(ubbg);
        undoBtn.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { undoPending(); } });
        topRow.addView(undoBtn, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        bar.addView(topRow);
        undoTrack = new View(this);
        android.graphics.drawable.GradientDrawable trbg = new android.graphics.drawable.GradientDrawable();
        trbg.setCornerRadius(dp(2));
        trbg.setColor(0x33FFFFFF);
        undoTrack.setBackground(trbg);
        undoFill = new View(this);
        android.graphics.drawable.GradientDrawable flbg = new android.graphics.drawable.GradientDrawable();
        flbg.setCornerRadius(dp(2));
        flbg.setColor(0xFFFE2C55);
        undoFill.setBackground(flbg);
        // thin countdown line: grey track underneath, red fill on top that shrinks from full width to 0 in 3 s
        FrameLayout trackWrap = new FrameLayout(this);
        trackWrap.addView(undoTrack, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(3)));
        trackWrap.addView(undoFill, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(3)));
        LinearLayout.LayoutParams wrlp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(3));
        wrlp.topMargin = dp(8);
        bar.addView(trackWrap, wrlp);
        undoBar = bar;
        undoBar.setVisibility(View.GONE);
        FrameLayout.LayoutParams ublp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        ublp.leftMargin = dp(14); ublp.rightMargin = dp(14); ublp.bottomMargin = dp(18);
        root.addView(undoBar, ublp);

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
        super.onResume(); Awake.onResume(this);
        commitPending();          // v4.8: an un-like that was still counting down is final by the time we come back
        reload();
        // the list itself is always upright; a landscape clip replayed in PlayDialog may unlock sensor rotation
        if (!PlayDialog.isShowing()) Orientation.apply(this, false);
    }

    @Override protected void onPause() {
        commitPending();          // v4.8: leaving the page = the 3 s window is over
        super.onPause(); Awake.onPause(this);
    }

    private void reload() {
        items = store.likedList();
        adapter.notifyDataSetChanged();
        countView.setText("共 " + items.size() + " 条 · 仅存本机 · 点视频可以再看一遍");
        emptyView.setVisibility(items.isEmpty() && pending == null ? View.VISIBLE : View.GONE);
    }

    static String platName(String p) { return "dy".equals(p) ? "抖音" : ("ks".equals(p) ? "快手" : ("bv".equals(p) ? "B站" : ("dylive".equals(p) ? "抖音直播" : ("kslive".equals(p) ? "快手直播" : ("bvlive".equals(p) ? "B站直播" : "小红书"))))); }

    // ================= v4.8: 「赞」= un-like with fade-out + 3 second undo =================
    private static final long UNDO_MS = 3000L;
    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
    private Pending pending;

    /** One un-like waiting out its 3 second undo window. */
    private static final class Pending {
        Item item; int index; View row; Row holder; long endAt;
    }

    private static final class Row {
        ImageView cover; TextView title, sub; ImageView heart; TextView likeTxt; LinearLayout likeBtn;
    }

    /** Shows the bottom 「撤回」 bar with a countdown ring-less progress line. */
    private void showUndoBar() {
        if (undoBar == null) return;
        undoBar.setVisibility(View.VISIBLE);
        undoBar.setAlpha(0f);
        undoBar.animate().alpha(1f).setDuration(120).start();
    }
    private void hideUndoBar() {
        if (undoBar == null) return;
        undoBar.animate().cancel();
        undoBar.setVisibility(View.GONE);
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            Pending p = pending;
            if (p == null) return;
            long left = p.endAt - android.os.SystemClock.uptimeMillis();
            if (left <= 0) { commitPending(); return; }
            int secs = (int) ((left + 999) / 1000);
            if (undoText != null) undoText.setText("已取消赞 · " + secs + " 秒内可撤回");
            if (undoFill != null) {
                int w = undoTrack == null ? 0 : undoTrack.getWidth();
                ViewGroup.LayoutParams lp = undoFill.getLayoutParams();
                lp.width = Math.max(0, (int) (w * (left / (float) UNDO_MS)));
                undoFill.setLayoutParams(lp);
            }
            ui.postDelayed(this, 50);
        }
    };

    /** Called when the 「赞」 (un-like) button is tapped: heart → white, row fades away, 3 s undo bar. */
    private void onUnlikeClicked(final Item it, final View row, final Row h) {
        if (pending != null) commitPending();          // a previous un-like still waiting: let it go
        final int idx = items.indexOf(it);
        if (idx < 0) return;

        h.heart.setColorFilter(0xFFFFFFFF);
        h.likeTxt.setTextColor(0xFF8A8A8E);
        row.animate().cancel();

        final Pending p = new Pending();
        p.item = it; p.index = idx; p.row = row; p.holder = h;
        p.endAt = android.os.SystemClock.uptimeMillis() + UNDO_MS;
        pending = p;

        row.animate().alpha(0f).scaleX(0.94f).scaleY(0.94f).setDuration(320)
            .setListener(new android.animation.AnimatorListenerAdapter() {
                private boolean dead;
                @Override public void onAnimationEnd(android.animation.Animator a) {
                    if (dead || pending != p) return;
                    // fade finished: take the row out of the visible list (the store is only touched when the 3 s run out)
                    int at = items.indexOf(p.item);
                    if (at >= 0) { items.remove(at); adapter.notifyDataSetChanged(); }
                    updateCount();
                }
                @Override public void onAnimationCancel(android.animation.Animator a) { dead = true; }
            }).start();

        showUndoBar();
        ui.removeCallbacks(tick);
        ui.post(tick);
    }

    /** 「撤回」 tapped within 3 s: put the row back where it was, heart red again. */
    private void undoPending() {
        final Pending p = pending;
        if (p == null) return;
        pending = null;
        ui.removeCallbacks(tick);
        p.row.animate().cancel();
        p.row.setAlpha(1f); p.row.setScaleX(1f); p.row.setScaleY(1f);
        p.holder.heart.setColorFilter(0xFFFF2D55);
        p.holder.likeTxt.setTextColor(0xE6FFFFFF);
        if (!items.contains(p.item)) {
            int at = Math.max(0, Math.min(p.index, items.size()));
            items.add(at, p.item);
            adapter.notifyDataSetChanged();
        }
        hideUndoBar();
        updateCount();
        android.widget.Toast.makeText(this, "已撤回，视频还在", android.widget.Toast.LENGTH_SHORT).show();
    }

    /** 3 s are up (or the page went away): the like is really gone from the local list. */
    private void commitPending() {
        final Pending p = pending;
        if (p == null) return;
        pending = null;
        ui.removeCallbacks(tick);
        p.row.animate().cancel();
        if (items.contains(p.item)) { items.remove(p.item); adapter.notifyDataSetChanged(); }
        store.removeLike(p.item.key());
        hideUndoBar();
        updateCount();
    }

    private void updateCount() {
        if (countView == null) return;
        countView.setText("共 " + items.size() + " 条 · 仅存本机 · 点视频可以再看一遍");
        if (emptyView != null) emptyView.setVisibility(items.isEmpty() && pending == null ? View.VISIBLE : View.GONE);
    }

    class Adapter extends BaseAdapter {
        @Override public int getCount() { return items.size(); }
        @Override public Object getItem(int i) { return items.get(i); }
        @Override public long getItemId(int i) { return i; }
        @Override public View getView(int i, View cv, ViewGroup parent) {
            LinearLayout row;
            Row h;
            if (cv instanceof LinearLayout && cv.getTag() instanceof Row) {
                row = (LinearLayout) cv;
                h = (Row) row.getTag();
            } else {
                row = new LinearLayout(LikedActivity.this);
                h = new Row();
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(14), dp(10), dp(8), dp(10));
                row.setLayoutParams(new AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                h.cover = new ImageView(LikedActivity.this);
                h.cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
                h.cover.setBackgroundColor(0xFF2A2A2E);
                row.addView(h.cover, new LinearLayout.LayoutParams(dp(66), dp(88)));
                LinearLayout mid = new LinearLayout(LikedActivity.this);
                mid.setOrientation(LinearLayout.VERTICAL);
                LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                mlp.leftMargin = dp(12);
                row.addView(mid, mlp);
                h.title = new TextView(LikedActivity.this);
                h.title.setTextColor(Color.WHITE);
                h.title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                h.title.setMaxLines(3);
                h.title.setEllipsize(android.text.TextUtils.TruncateAt.END);
                mid.addView(h.title);
                h.sub = new TextView(LikedActivity.this);
                h.sub.setTextColor(0xFF8A8A8E);
                h.sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                slp.topMargin = dp(6);
                mid.addView(h.sub, slp);
                // v4.8: right side = red heart + 「赞」 (was a plain 「取消赞」 text)
                h.likeBtn = new LinearLayout(LikedActivity.this);
                h.likeBtn.setOrientation(LinearLayout.VERTICAL);
                h.likeBtn.setGravity(Gravity.CENTER);
                h.likeBtn.setPadding(dp(10), dp(8), dp(10), dp(8));
                h.heart = new ImageView(LikedActivity.this);
                h.heart.setImageResource(com.sanhe.sv.R.drawable.ic_heart);
                h.heart.setScaleType(ImageView.ScaleType.FIT_CENTER);
                h.likeBtn.addView(h.heart, new LinearLayout.LayoutParams(dp(24), dp(24)));
                h.likeTxt = new TextView(LikedActivity.this);
                h.likeTxt.setText("赞");
                h.likeTxt.setTextColor(0xE6FFFFFF);
                h.likeTxt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                h.likeTxt.setGravity(Gravity.CENTER);
                LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                tlp.topMargin = dp(3);
                h.likeBtn.addView(h.likeTxt, tlp);
                row.addView(h.likeBtn, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
                row.setTag(h);
            }
            // a recycled row must come back fully opaque and with a red heart
            row.animate().cancel();
            row.setAlpha(1f); row.setScaleX(1f); row.setScaleY(1f); row.setTranslationX(0f);
            h.heart.setColorFilter(0xFFFF2D55);
            h.likeTxt.setTextColor(0xE6FFFFFF);

            final Item it = items.get(i);
            h.title.setText(it.title == null || it.title.isEmpty() ? "（无标题）" : it.title.trim());
            h.sub.setText("@" + it.author + " · " + platName(it.platform));
            Map<String, String> ch = "kslive".equals(it.platform) ? Http.map("User-Agent", KsApi.UA, "Referer", "https://live.kuaishou.com/")
                    : "bvlive".equals(it.platform) ? Http.map("User-Agent", com.sanhe.sv.net.BiliApi.UA, "Referer", "https://live.bilibili.com/")
                    : ("dy".equals(it.platform) || "dylive".equals(it.platform)) ? Http.map("User-Agent", DouyinApi.UA, "Referer", "https://www.douyin.com/")
                    : ("ks".equals(it.platform) ? Http.map("User-Agent", KsApi.UA, "Referer", "https://www.kuaishou.com/")
                    : ("bv".equals(it.platform) ? Http.map("User-Agent", com.sanhe.sv.net.BiliApi.UA, "Referer", com.sanhe.sv.net.BiliApi.REFERER) : null));
            if (it.coverUrl != null && !it.coverUrl.isEmpty()) ImageLoader.load(it.coverUrl, h.cover, ch); else h.cover.setImageDrawable(null);
            row.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { PlayDialog.show(LikedActivity.this, it); } });
            final View r = row; final Row fh = h;
            h.likeBtn.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { onUnlikeClicked(it, r, fh); } });
            return row;
        }
    }
}
