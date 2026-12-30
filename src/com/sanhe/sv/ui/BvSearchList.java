package com.sanhe.sv.ui;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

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
 */
public class BvSearchList extends FrameLayout {
    public interface Listener {
        void onOpen(Item card);
        void onNeedMore();
        void onRetry();
        default void onListChanged() {}
    }

    private final Listener listener;
    private final ScrollView scroll;
    private final LinearLayout rows;
    private final LinearLayout header;
    private final TextView status;
    private final LinearLayout statusBox;
    private final List<Item> cards = new ArrayList<>();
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
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(14), dp(14), dp(14), dp(10));
        col.addView(header, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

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
        refreshStatus();
    }

    private int dp(float v) { return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()); }

    public int size() { return cards.size(); }
    public List<Item> cards() { return cards; }
    public boolean isLoading() { return loading; }
    public boolean isDone() { return done; }
    public int page() { return page; }

    public void setHeaderText(String kw) {
        header.removeAllViews();
        TextView t = new TextView(getContext());
        t.setText("B站搜索结果：" + (kw == null ? "" : kw));
        t.setTextColor(0xCCFFFFFF);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(t, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    /** New search: clear everything and show the first page when it lands. */
    public void reset() {
        cards.clear();
        rowViews.clear();
        rows.removeAllViews();
        loading = false; done = false; error = null; page = 0; pending = 0;
        scroll.scrollTo(0, 0);
        refreshStatus();
        if (listener != null) listener.onListChanged();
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

    public void scrollToTop() { scroll.scrollTo(0, 0); }

    /** Keeps the first rows clear of the floating search bar (the list itself scrolls underneath it). */
    public void setHeaderTopPad(int px) { header.setPadding(dp(14), px, dp(14), dp(10)); }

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
            else if (loading) status.setText("正在搜索…");
            else if (done) status.setText("没有搜到相关视频");
            else status.setText("");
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
            statusBox.setBackgroundColor(cards.isEmpty() ? Color.TRANSPARENT : Color.BLACK);
        }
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
