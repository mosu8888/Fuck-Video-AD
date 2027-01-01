package com.sanhe.sv.ui;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.sanhe.sv.model.BiliUser;
import com.sanhe.sv.model.Item;
import com.sanhe.sv.net.BiliApi;
import com.sanhe.sv.net.Http;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * v3.3: B站搜索的「先列表、后播放」界面。
 * 深色列表：左封面（16:9），右标题（最多两行）+ 作者 · 播放 · 弹幕 · 时长。
 * 滑到底部时通知宿主加载下一页；点一行进入竖屏播放。
 *
 * v4.0: 顶部加「搜视频 / 搜用户」两个文字 tab（选中粉字加粗 + 下方圆角短横，短横切换时平滑滑动）。
 * 搜用户列出 UP 主（头像 / 昵称 / 粉丝数 / 简介），点一个进入 TA 的作品列表（同一列表，点卡片进播放）。
 */
public class BvSearchList extends FrameLayout {
    public static final int MODE_VIDEO = 0, MODE_USER = 1;
    private static final int ACCENT = 0xFFF25D8E;      // 选中 tab：玫红（截图取色）
    private static final int TAB_GRAY = 0xFF9AA0A6;    // 未选中 tab：灰

    public interface Listener {
        void onOpen(Item card);
        void onNeedMore();
        void onRetry();
        default void onListChanged() {}
        /** v4.0: the viewer switched between 搜视频 / 搜用户. */
        default void onModeChanged(int mode) {}
        /** v4.0: a UP主 row was tapped -> open that UP主's videos. */
        default void onOpenUser(BiliUser u) {}
        /** v4.0: the back arrow in the UP主 videos view was tapped. */
        default void onUserBack() {}
    }

    private final Listener listener;
    private final ScrollView scroll;
    private final LinearLayout rows;
    private final LinearLayout header;
    private final TextView status;
    private final LinearLayout statusBox;
    // v4.0: tab strip
    private final FrameLayout tabHost;
    private final LinearLayout tabRow;
    private final TextView tabVideo, tabUser, userBack;
    private final LinearLayout userBar;
    private final View indicator;
    private float indX = 0f, indW = 0f;
    private int mode = MODE_VIDEO;
    private boolean worksView = false;      // showing one UP主's videos
    private boolean tabsHidden = false;

    private final List<Item> cards = new ArrayList<>();
    private final List<BiliUser> users = new ArrayList<>();
    private final List<View> rowViews = new ArrayList<>();
    private boolean loading = false, done = false;
    private String error = null;
    private int page = 0, pending = 0;

    public BvSearchList(Context c, Listener l) {
        super(c);
        this.listener = l;
        setBackgroundColor(Color.BLACK);

        scroll = new ScrollView(c);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(true);
        scroll.setOnScrollChangeListener(new OnScrollChangeListener() {
            @Override public void onScrollChange(View v, int sx, int sy, int osx, int osy) {
                View child = scroll.getChildAt(0);
                if (child == null) return;
                int max = child.getHeight() - scroll.getHeight();
                if (max > 0 && sy >= max - dp(360)) maybeMore();
            }
        });
        addView(scroll, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(col, new ScrollView.LayoutParams(ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));

        header = new LinearLayout(c);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(0, dp(14), 0, 0);
        col.addView(header, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // ---- v4.0: 搜视频 / 搜用户 tabs (text only; selected = bold accent + short rounded bar underneath) ----
        tabHost = new FrameLayout(c);
        tabRow = new LinearLayout(c);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        tabRow.setPadding(dp(20), dp(4), dp(20), dp(12));
        tabVideo = makeTab("搜视频", MODE_VIDEO);
        tabUser = makeTab("搜用户", MODE_USER);
        LinearLayout.LayoutParams t1 = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        t1.rightMargin = dp(26);
        tabRow.addView(tabVideo, t1);
        tabRow.addView(tabUser, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        tabHost.addView(tabRow, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));

        indicator = new View(c);
        GradientDrawable indBg = new GradientDrawable();
        indBg.setShape(GradientDrawable.RECTANGLE);
        indBg.setColor(ACCENT);
        indBg.setCornerRadius(dp(2));
        indicator.setBackground(indBg);
        FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(dp(20), dp(3));
        ilp.gravity = Gravity.TOP | Gravity.START;
        tabHost.addView(indicator, ilp);
        header.addView(tabHost, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        tabHost.addOnLayoutChangeListener(new OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                layoutIndicator(mode, false);
            }
        });

        // ---- v4.0: UP主作品视图的顶栏（‹ 昵称 · 粉丝） ----
        userBar = new LinearLayout(c);
        userBar.setOrientation(LinearLayout.HORIZONTAL);
        userBar.setGravity(Gravity.CENTER_VERTICAL);
        userBar.setPadding(dp(10), dp(2), dp(14), dp(8));
        userBar.setVisibility(GONE);
        userBack = new TextView(c);
        userBack.setText("‹");
        userBack.setTextColor(Color.WHITE);
        userBack.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        userBack.setPadding(dp(10), 0, dp(10), dp(2));
        userBack.setContentDescription("返回UP主列表");
        userBack.setClickable(true);
        userBack.setOnClickListener(new OnClickListener() { @Override public void onClick(View v) {
            if (listener != null) listener.onUserBack();
        }});
        userBar.addView(userBack);
        userTitle = new TextView(c);
        userTitle.setTextColor(Color.WHITE);
        userTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        userTitle.setSingleLine(true);
        userTitle.setEllipsize(TextUtils.TruncateAt.END);
        userBar.addView(userTitle, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(userBar, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        rows = new LinearLayout(c);
        rows.setOrientation(LinearLayout.VERTICAL);
        col.addView(rows, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // status box (loading / error / end) sits centred over the list when there is nothing to show
        statusBox = new LinearLayout(c);
        statusBox.setOrientation(LinearLayout.VERTICAL);
        statusBox.setGravity(Gravity.CENTER);
        statusBox.setClickable(true);
        statusBox.setOnClickListener(new OnClickListener() { @Override public void onClick(View v) {
            if (error != null) { if (listener != null) listener.onRetry(); }
        }});
        status = new TextView(c);
        status.setTextColor(0xCCFFFFFF);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        status.setGravity(Gravity.CENTER);
        status.setLineSpacing(dp(4), 1f);
        statusBox.addView(status, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        LayoutParams sbp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        addView(statusBox, sbp);
        applyTabStyle();
        refreshStatus();
    }

    private TextView userTitle;

    private int dp(float v) { return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()); }

    private TextView makeTab(String label, final int m) {
        TextView t = new TextView(getContext());
        t.setText(label);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        t.setIncludeFontPadding(false);
        t.setSingleLine(true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(1), dp(2), dp(1), dp(2));
        t.setClickable(true);
        t.setOnClickListener(new OnClickListener() { @Override public void onClick(View v) { selectMode(m); } });
        return t;
    }

    private void applyTabStyle() {
        tabVideo.setTextColor(mode == MODE_VIDEO ? ACCENT : TAB_GRAY);
        tabVideo.setTypeface(mode == MODE_VIDEO ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT, Typeface.NORMAL);
        tabUser.setTextColor(mode == MODE_USER ? ACCENT : TAB_GRAY);
        tabUser.setTypeface(mode == MODE_USER ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT, Typeface.NORMAL);
    }

    /** Moves the short rounded bar under the selected tab (smoothly when animate=true). */
    private void layoutIndicator(final int m, boolean animate) {
        TextView t = m == MODE_USER ? tabUser : tabVideo;
        int tw = t.getWidth();
        if (tw <= 0 || tabRow.getWidth() <= 0) return;
        int w = Math.round(tw * 0.80f);
        if (w < dp(14)) w = dp(14);
        final int targetW = w;
        final int targetX = t.getLeft() + (tw - w) / 2;
        final int top = tabRow.getTop() + t.getBottom() + dp(5);
        final FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) indicator.getLayoutParams();
        float fromX = indX, fromW = indW;
        final boolean first = indW <= 0f;
        indX = targetX; indW = targetW;
        lp.topMargin = top - tabRow.getTop();
        if (!animate || first || !isLaidOut()) {
            lp.width = targetW;
            indicator.setLayoutParams(lp);
            indicator.setTranslationX(targetX);
            return;
        }
        indicator.animate().cancel();
        android.animation.ValueAnimator va = android.animation.ValueAnimator.ofFloat(0f, 1f);
        va.setDuration(200);
        va.setInterpolator(new DecelerateInterpolator());
        va.addUpdateListener(new android.animation.ValueAnimator.AnimatorUpdateListener() {
            @Override public void onAnimationUpdate(android.animation.ValueAnimator a) {
                float f = a.getAnimatedFraction();
                lp.width = Math.round(fromW + (targetW - fromW) * f);
                indicator.setLayoutParams(lp);
                indicator.setTranslationX(fromX + (targetX - fromX) * f);
            }
        });
        va.start();
    }

    /** v4.0: switch between 搜视频 / 搜用户 (the host restarts the search for the same keyword). */
    public void selectMode(int m) {
        if (m != MODE_VIDEO && m != MODE_USER) return;
        if (worksView) return;
        if (m == mode) return;
        mode = m;
        applyTabStyle();
        layoutIndicator(mode, true);
        if (listener != null) listener.onModeChanged(mode);
    }

    public void setModeSilently(int m) {
        mode = m == MODE_USER ? MODE_USER : MODE_VIDEO;
        applyTabStyle();
        layoutIndicator(mode, false);
    }

    public int mode() { return mode; }
    public boolean isWorksView() { return worksView; }

    public int size() { return cards.size(); }
    public List<BiliUser> users() { return users; }
    public int userCount() { return users.size(); }
    public List<Item> cards() { return cards; }
    public boolean isLoading() { return loading; }
    public boolean isDone() { return done; }
    public int page() { return page; }

    public void setHeaderText(String kw) { /* v4.0: the keyword stays in the search box; tabs replace the old text line */ }

    /** Backward-compatible helper (the tab strip sits right under the floating search bar). */
    public void setTabsHidden(boolean hide) {
        tabsHidden = hide;
        tabHost.setVisibility(hide ? GONE : VISIBLE);
    }

    /** v4.0: enter one UP主's video list. */
    public void setUserWorks(BiliUser u) {
        worksView = true;
        userTitle.setText(u == null ? "" : (u.name + (u.fans >= 0 ? "  ·  " + fmt(u.fans) + "粉丝" : "")));
        tabHost.setVisibility(GONE);
        userBar.setVisibility(VISIBLE);
        resetInternal();
        scroll.scrollTo(0, 0);
        refreshStatus();
        if (listener != null) listener.onListChanged();
    }

    /** v4.0: back to the user-search results we already have. */
    public void showUsers(List<BiliUser> users, boolean isDone, int pageNo, boolean isWorks) {
        worksView = false;
        tabHost.setVisibility(tabsHidden ? GONE : VISIBLE);
        userBar.setVisibility(GONE);
        resetInternal();
        page = pageNo;
        done = isDone;
        if (users != null) appendUsers(users);
        scroll.scrollTo(0, 0);
        refreshStatus();
        if (listener != null) listener.onListChanged();
    }

    /** New search: clear everything and show the first page when it lands. */
    public void reset() {
        worksView = false;
        tabHost.setVisibility(tabsHidden ? GONE : VISIBLE);
        userBar.setVisibility(GONE);
        resetInternal();
        scroll.scrollTo(0, 0);
        refreshStatus();
        if (listener != null) listener.onListChanged();
    }

    private void resetInternal() {
        cards.clear();
        users.clear();
        rowViews.clear();
        rows.removeAllViews();
        loading = false; done = false; error = null; page = 0; pending = 0;
    }

    public void setLoading(int pageNo) {
        this.loading = true; this.error = null; this.pending = pageNo;
        refreshStatus();
    }

    public void setError(String msg) {
        loading = false; error = msg;
        refreshStatus();
        if (listener != null) listener.onListChanged();
    }

    public void setDone() {
        loading = false; done = true;
        refreshStatus();
    }

    public void addCards(List<Item> more) {
        loading = false; error = null; page = pending;
        if (more == null || more.isEmpty()) { done = true; refreshStatus(); return; }
        if (more.size() < 15) done = true;
        Context c = getContext();
        for (Item it : more) {
            cards.add(it);
            View row = makeRow(c, it);
            rows.addView(row, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            rowViews.add(row);
        }
        refreshStatus();
        if (listener != null) listener.onListChanged();
    }

    /** v4.0: one page of UP主 results. */
    public void addUsers(List<BiliUser> more) {
        loading = false; error = null; page = pending;
        if (more == null || more.isEmpty()) { done = true; refreshStatus(); return; }
        if (more.size() < 15) done = true;
        appendUsers(more);
        refreshStatus();
        if (listener != null) listener.onListChanged();
    }

    private void appendUsers(List<BiliUser> more) {
        Context c = getContext();
        for (BiliUser u : more) {
            users.add(u);
            rows.addView(makeUserRow(c, u), new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        }
    }

    public void scrollToTop() { scroll.scrollTo(0, 0); }

    /** Keeps the first rows clear of the floating search bar (the list itself scrolls underneath it). */
    public void setHeaderTopPad(int px) { header.setPadding(0, px, 0, 0); }

    /** Room under the last row for the bottom platform icon / gesture bar. */
    public void setListBottomPad(int px) { rows.setPadding(0, 0, 0, px); }

    private void maybeMore() {
        if (loading || done || error != null) return;
        if (listener != null) listener.onNeedMore();
    }

    private void refreshStatus() {
        if (cards.isEmpty()) {
            statusBox.setVisibility(VISIBLE);
            rows.setVisibility(GONE);
            if (error != null) status.setText(error + "\n点这里重试");
            else if (loading) status.setText(mode == MODE_USER && !worksView ? "正在搜索 UP主…" : "正在搜索…");
            else if (done) status.setText(mode == MODE_USER && !worksView ? "没有搜到相关 UP主" : "没有搜到相关视频");
            else status.setText("");
            LayoutParams lp0 = (LayoutParams) statusBox.getLayoutParams();
            lp0.gravity = Gravity.CENTER;
            lp0.bottomMargin = 0;
            statusBox.setLayoutParams(lp0);
            statusBox.setBackgroundColor(Color.TRANSPARENT);
        } else {
            rows.setVisibility(VISIBLE);
            statusBox.setVisibility(VISIBLE);
            if (error != null) status.setText(error + "\n点这里重试");
            else if (loading) status.setText("加载中…");
            else if (done) status.setText("— 没有更多了 —");
            else status.setText("");
            // bottom hint floats under the last row
            LayoutParams lp = (LayoutParams) statusBox.getLayoutParams();
            lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            lp.bottomMargin = dp(8);
            statusBox.setLayoutParams(lp);
            statusBox.setBackgroundColor(Color.BLACK);
        }
    }

    // ---------------- rows ----------------

    /** v4.0: one UP主 row: round avatar · name (+ 认证) · 粉丝 / 视频 · 简介. Tap = that UP主's videos. */
    private View makeUserRow(Context c, final BiliUser u) {
        LinearLayout wrap = new LinearLayout(c);
        wrap.setOrientation(LinearLayout.VERTICAL);
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(11), dp(14), dp(11));
        row.setClickable(true);
        TypedValue tv = new TypedValue();
        c.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, tv, true);
        if (tv.resourceId != 0) row.setBackgroundResource(tv.resourceId);
        row.setOnClickListener(new OnClickListener() { @Override public void onClick(View v) {
            if (listener != null) listener.onOpenUser(u);
        }});

        CircleImageView avatar = new CircleImageView(c);
        avatar.setScaleType(ImageView.ScaleType.CENTER_CROP);
        GradientDrawable ph = new GradientDrawable();
        ph.setShape(GradientDrawable.OVAL);
        ph.setColor(0xFF2A2A2E);
        avatar.setBackground(ph);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(dp(54), dp(54));
        alp.rightMargin = dp(12);
        row.addView(avatar, alp);
        if (u.face != null && !u.face.isEmpty()) {
            ImageLoader.load(u.face, avatar, Http.map("User-Agent", BiliApi.UA, "Referer", BiliApi.REFERER), null);
        }

        LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        row.addView(col, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout nameRow = new LinearLayout(c);
        nameRow.setOrientation(LinearLayout.HORIZONTAL);
        nameRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = new TextView(c);
        name.setText(u.name == null ? "" : u.name);
        name.setTextColor(Color.WHITE);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        nameRow.addView(name, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        if (u.verify != null && !u.verify.isEmpty()) {
            TextView vb = new TextView(c);
            vb.setText(" " + u.verify);
            vb.setTextColor(0xFFFFB35C);
            vb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            vb.setSingleLine(true);
            vb.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            vlp.leftMargin = dp(5);
            nameRow.addView(vb, vlp);
        }
        col.addView(nameRow, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView meta = new TextView(c);
        StringBuilder sb = new StringBuilder();
        if (u.fans >= 0) sb.append("粉丝 ").append(fmt(u.fans));
        if (u.videos >= 0) { if (sb.length() > 0) sb.append(" · "); sb.append("视频 ").append(fmt(u.videos)); }
        meta.setText(sb.toString());
        meta.setTextColor(0xFFFF9BB3);
        meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        meta.setSingleLine(true);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = dp(3);
        col.addView(meta, mlp);

        String sign = u.sign == null ? "" : u.sign.replace("\n", " ").trim();
        if (sign.isEmpty() || "-".equals(sign)) sign = "这个 UP主还没有填写简介";
        TextView sg = new TextView(c);
        sg.setText(sign);
        sg.setTextColor(0x99FFFFFF);
        sg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        sg.setMaxLines(2);
        sg.setEllipsize(TextUtils.TruncateAt.END);
        sg.setLineSpacing(dp(1), 1f);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(2);
        col.addView(sg, slp);

        wrap.addView(row, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        View line = new View(c);
        line.setBackgroundColor(0x1AFFFFFF);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1));
        dlp.leftMargin = dp(14); dlp.rightMargin = dp(14);
        wrap.addView(line, dlp);
        return wrap;
    }

    private View makeRow(Context c, final Item it) {
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(12), dp(9), dp(12), dp(9));
        row.setClickable(true);
        TypedValue tv = new TypedValue();
        c.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, tv, true);
        if (tv.resourceId != 0) row.setBackgroundResource(tv.resourceId);
        row.setOnClickListener(new OnClickListener() { @Override public void onClick(View v) {
            if (listener != null) listener.onOpen(it);
        }});

        ImageView cover = new ImageView(c);
        cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        cover.setBackgroundColor(0xFF222222);
        int w = dp(144), h = dp(81);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(w, h);
        clp.rightMargin = dp(11);
        row.addView(cover, clp);
        Map<String, String> hd = Http.map("User-Agent", BiliApi.UA, "Referer", BiliApi.REFERER);
        if (it.coverUrl != null && !it.coverUrl.isEmpty()) ImageLoader.load(it.coverUrl, cover, hd, null);

        LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        row.addView(col, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView title = new TextView(c);
        title.setText(it.title);
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setLineSpacing(dp(2), 1f);
        col.addView(title, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView up = new TextView(c);
        String a = it.author == null ? "" : it.author;
        up.setText("UP主 " + a);
        up.setTextColor(0xFFFF9BB3);
        up.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        up.setSingleLine(true);
        up.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams uplp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        uplp.topMargin = dp(4);
        col.addView(up, uplp);

        TextView meta = new TextView(c);
        StringBuilder sb = new StringBuilder();
        if (it.playCount >= 0) sb.append(fmt(it.playCount)).append("播放");
        if (it.danmakuCount >= 0) { if (sb.length() > 0) sb.append(" · "); sb.append(fmt(it.danmakuCount)).append("弹幕"); }
        if (it.durationSec > 0) { if (sb.length() > 0) sb.append(" · "); sb.append(fmtDur(it.durationSec)); }
        meta.setText(sb.toString());
        meta.setTextColor(0x99FFFFFF);
        meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        meta.setSingleLine(true);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = dp(2);
        col.addView(meta, mlp);

        View line = new View(c);
        line.setBackgroundColor(0x1AFFFFFF);
        // thin divider drawn as bottom padding row
        LinearLayout wrap = new LinearLayout(c);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.addView(row, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1));
        dlp.leftMargin = dp(12); dlp.rightMargin = dp(12);
        wrap.addView(line, dlp);
        return wrap;
    }

    private static String fmt(long n) {
        if (n >= 100000000L) return String.format(Locale.US, "%.1f亿", n / 100000000.0);
        if (n >= 10000L) return String.format(Locale.US, "%.1f万", n / 10000.0);
        return String.valueOf(n);
    }

    private static String fmtDur(int sec) {
        int h = sec / 3600, m = (sec % 3600) / 60, s = sec % 60;
        if (h > 0) return String.format(Locale.US, "%d:%02d:%02d", h, m, s);
        return String.format(Locale.US, "%d:%02d", m, s);
    }
}
