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
import com.sanhe.sv.net.DouyinApi;
import com.sanhe.sv.net.Http;
import com.sanhe.sv.net.KsApi;
import com.sanhe.sv.net.XhsApi;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * v5.0: 作者作品列表（视频列表页）。
 *
 * 以前点顶部头像胶囊会直接进入该作者的全屏播放页（看起来像「跳到了一个视频」），
 * 现在改为先给一页作品列表：两列封面卡片（封面 + 时长角标 + 两行标题），
 * 滑到底自动加载下一页；点某条再进入播放入口（从这条开始、上滑继续看该作者的其他作品）。
 */
public class WorksList extends FrameLayout {
    public interface Listener {
        void onOpen(Item it);
        void onNeedMore();
        void onRetry();
    }

    private final Listener listener;
    private final String platform;
    private final ScrollView scroll;
    private final LinearLayout grid;
    private final LinearLayout col;          // v6.7: kept as a field so a header view can be inserted above the grid
    private final TextView footer;
    private final TextView empty;
    private final List<Item> items = new ArrayList<>();
    private LinearLayout row;
    private int inRow = 0;
    private boolean loading = false, done = false;
    private String error = null;
    private View headerView;
    private String blockedMsg = null;
    private int pad, cellW, cellH, topInset = 0;
    /** v5.9: search-result list mode — each cell also shows the author name and like count under the title. */
    public boolean showMeta = false;
    /** v5.9: texts for the empty / footer states (defaults are the author-works wording). */
    public String loadingHint = "正在加载作品…";
    public String doneHint = "这位作者还没有作品";
    /** v6.7: author home grid — 3 columns, cover only, white background, time / 置顶 / like overlays. */
    public boolean grid3 = false;
    /** v6.8: author-home 分类 filter (a hashtag from Item.topics; null = 全部). */
    private String filterTag = null;
    private int visibleCount = 0;
    /** v6.8: fired when the filter changes from inside the list (e.g. tapping the empty hint to go back to 全部). */
    public Runnable onFilterChange = null;
    private boolean lightMode = false;
    private int gap3 = 1;

    public WorksList(Context c, String platform, Listener l) {
        super(c);
        this.platform = platform == null ? "" : platform;
        this.listener = l;
        setBackgroundColor(0xFF0E0E0E);
        pad = dp(6);
        int sw = c.getResources().getDisplayMetrics().widthPixels;
        cellW = (sw - pad * 3) / 2;
        cellH = (int) (cellW * 1.32f);

        scroll = new ScrollView(c);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOnScrollChangeListener(new OnScrollChangeListener() {
            @Override public void onScrollChange(View v, int sx, int sy, int osx, int osy) {
                View child = scroll.getChildAt(0);
                if (child == null) return;
                int max = child.getHeight() - scroll.getHeight();
                if (max > 0 && sy >= max - dp(420)) maybeMore();
            }
        });
        addView(scroll, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(col, new ScrollView.LayoutParams(ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));

        grid = new LinearLayout(c);
        grid.setOrientation(LinearLayout.VERTICAL);
        grid.setPadding(pad, 0, pad, 0);
        col.addView(grid, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        applyTop();

        footer = new TextView(c);
        footer.setTextColor(0x99FFFFFF);
        footer.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        footer.setGravity(Gravity.CENTER);
        footer.setPadding(dp(16), dp(14), dp(16), dp(26));
        col.addView(footer, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        empty = new TextView(c);
        empty.setTextColor(0xCCFFFFFF);
        empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        empty.setGravity(Gravity.CENTER);
        empty.setLineSpacing(dp(4), 1f);
        empty.setPadding(dp(24), dp(60), dp(24), dp(24));
        empty.setClickable(true);
        empty.setOnClickListener(new OnClickListener() { @Override public void onClick(View v) {
            if (filterTag != null && blockedMsg == null && error == null) {   // v6.8: 「这个分类下没有作品」→ 点一下回到全部
                setFilter(null);
                if (onFilterChange != null) onFilterChange.run();
                return;
            }
            if (error != null && listener != null) listener.onRetry();
        }});
        col.addView(empty, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        refreshText();
    }

    private int dp(float v) { return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()); }

    /** Top bar sits over the list: push the first row below it (status bar inset + bar height). */
    public void setTopInset(int px) {
        if (topInset == px) return;
        topInset = px;
        applyTop();
    }

    private void applyTop() {
        if (grid3) grid.setPadding(gap3, 0, gap3, 0);     // v6.7: header covers the top area itself
        else grid.setPadding(pad, topInset + dp(52), pad, 0);
    }

    /**
     * v6.7: switch to the 3-column author-home grid (white background, cover-only cells).
     * Must be called before addItems().
     */
    public void setGrid3(boolean on) {
        grid3 = on;
        if (on) {
            lightMode = true;
            gap3 = Math.max(1, dp(1.5f));
            int sw = getResources().getDisplayMetrics().widthPixels;
            cellW = (sw - gap3 * 2) / 3;
            cellH = (int) (cellW * 4f / 3f);
            setBackgroundColor(Color.WHITE);
            footer.setTextColor(0xFF999999);
            empty.setTextColor(0xFF666666);
            applyTop();
        }
    }

    /** v6.7: put a view (author header) above the grid inside the same scroll container. */
    public void setHeader(View v) {
        if (v == null) return;
        headerView = v;
        col.addView(v, 0, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    /** v6.7: hide the grid and show a centered notice (or null to show the grid again). */
    public void setBlockedMessage(String msg) {
        blockedMsg = msg;
        if (msg == null) grid.setVisibility(VISIBLE); else grid.setVisibility(GONE);
        refreshText();
    }

    /** v6.7: scrolls the list so the header is fully out of view (used when switching to the 喜欢 tab). */
    public void scrollToHeaderBottom() {
        if (headerView != null) scroll.scrollTo(0, headerView.getHeight());
    }

    public List<Item> items() { return items; }
    public int size() { return items.size(); }
    public boolean isLoading() { return loading; }
    public boolean isDone() { return done; }
    public String error() { return error; }

    /** v5.9: wipe all cells and paging state (used when a new search starts on the same list view). */
    public void reset() {
        items.clear();
        grid.removeAllViews();
        row = null;
        inRow = 0;
        loading = false; done = false; error = null;
        visibleCount = 0;
        if (scroll != null) scroll.scrollTo(0, 0);
        refreshText();
    }

    /** v5.9: jump back to the top of the list. */
    public void scrollToTop() {
        if (scroll != null) scroll.scrollTo(0, 0);
    }

    /** Appends one page of works and draws the new cells. */
    public void addItems(List<Item> more) {
        if (more == null || more.isEmpty()) return;
        for (Item it : more) {
            if (it == null) continue;
            if (it.playUrl == null) it.playUrl = "";
            items.add(it);
            if (matchesFilter(it)) { addCell(it); visibleCount++; }   // v6.8: filtered-out works are kept in `items`, just not drawn
        }
        refreshText();
    }

    // ---------------- v6.8: 分类 (hashtag) filter for the author-home grid ----------------
    /** Distinct hashtags across the works loaded so far, in order of first appearance. */
    public List<String> tags() {
        List<String> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (Item it : items) {
            if (it == null || it.topics == null) continue;
            for (String t : it.topics.split(",")) {
                String s = t.trim();
                if (s.isEmpty()) continue;
                if (seen.add(s.toLowerCase(java.util.Locale.ROOT))) out.add(s);
            }
        }
        return out;
    }

    public String filterTag() { return filterTag; }

    public boolean matchesFilter(Item it) {
        if (filterTag == null) return true;
        return it != null && it.topicList().contains(filterTag.toLowerCase(java.util.Locale.ROOT));
    }

    /** null / empty = 全部; otherwise only works carrying that hashtag are drawn. */
    public void setFilter(String tag) {
        filterTag = (tag == null || tag.trim().isEmpty()) ? null : tag.trim();
        redraw();
    }

    /** Rebuilds the grid from `items` under the current filter. */
    private void redraw() {
        grid.removeAllViews();
        row = null;
        inRow = 0;
        visibleCount = 0;
        for (Item it : items) {
            if (!matchesFilter(it)) continue;
            addCell(it);
            visibleCount++;
        }
        refreshText();
    }

    public int visibleCount() { return visibleCount; }

    public void setState(boolean loadingNow, boolean ended, String err) {
        loading = loadingNow; done = ended; error = err;
        refreshText();
    }

    private void addCell(final Item it) {
        if (grid3) { addCell3(it); return; }              // v6.7
        if (row == null || inRow >= 2) {
            row = new LinearLayout(getContext());
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(0, pad, 0, 0);
            grid.addView(row, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            inRow = 0;
        }
        LinearLayout cell = new LinearLayout(getContext());
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setClickable(true);
        cell.setOnClickListener(new OnClickListener() { @Override public void onClick(View v) {
            if (listener != null) listener.onOpen(it);
        }});

        FrameLayout cover = new FrameLayout(getContext());
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF1C1C1C);
        bg.setCornerRadius(dp(8));
        cover.setBackground(bg);
        ImageView iv = new ImageView(getContext());
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        cover.addView(iv, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        String cu = it.coverUrl == null ? "" : it.coverUrl;
        if (!cu.isEmpty()) {
            try {
                com.sanhe.sv.diag.Diag.log("WorksList", "cover load");
                ImageLoader.load(cu, iv, coverHeaders(cu), null);
            } catch (Throwable ignored) {}
        }
        if (it.durationSec > 0) {
            TextView dur = new TextView(getContext());
            dur.setText(fmt(it.durationSec));
            dur.setTextColor(Color.WHITE);
            dur.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            dur.setShadowLayer(dp(2), 0, dp(1), 0xCC000000);
            FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
            dlp.gravity = Gravity.BOTTOM | Gravity.END;
            dlp.rightMargin = dp(6); dlp.bottomMargin = dp(5);
            cover.addView(dur, dlp);
        }
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(cellW, cellH);
        cell.addView(cover, clp);

        TextView title = new TextView(getContext());
        title.setText(it.title == null || it.title.trim().isEmpty() ? "（无标题）" : it.title.trim());
        title.setTextColor(0xF0FFFFFF);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setLineSpacing(dp(1.5f), 1f);
        title.setPadding(dp(2), dp(5), dp(2), dp(6));
        cell.addView(title, new LinearLayout.LayoutParams(cellW, LinearLayout.LayoutParams.WRAP_CONTENT));

        if (showMeta) {                                  // v5.9: author + like count line (search results)
            String an = it.author == null ? "" : it.author.trim();
            String likes = it.diggCount >= 0 ? ("♥ " + likeFmt(it.diggCount)) : "";
            String meta = an.isEmpty() ? likes : (likes.isEmpty() ? an : an + "  ·  " + likes);
            if (!meta.isEmpty()) {
                TextView mv = new TextView(getContext());
                mv.setText(meta);
                mv.setTextColor(0x99FFFFFF);
                mv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                mv.setSingleLine(true);
                mv.setEllipsize(TextUtils.TruncateAt.END);
                mv.setPadding(dp(2), 0, dp(2), dp(2));
                cell.addView(mv, new LinearLayout.LayoutParams(cellW, LinearLayout.LayoutParams.WRAP_CONTENT));
            }
        }

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = inRow == 0 ? 0 : pad;
        row.addView(cell, lp);
        inRow++;
    }

    /** v6.7: 3-column author-home cell — cover, 左上时间, 右上置顶, 左下 ♥ 数. */
    private void addCell3(final Item it) {
        if (row == null || inRow >= 3) {
            row = new LinearLayout(getContext());
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(0, 0, 0, gap3);
            grid.addView(row, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            inRow = 0;
        }
        FrameLayout cover = new FrameLayout(getContext());
        cover.setBackgroundColor(0xFFEDEDED);
        cover.setClickable(true);
        cover.setOnClickListener(new OnClickListener() { @Override public void onClick(View v) {
            if (listener != null) listener.onOpen(it);
        }});
        ImageView iv = new ImageView(getContext());
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        cover.addView(iv, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        String cu = it.coverUrl == null ? "" : it.coverUrl;
        if (!cu.isEmpty()) {
            try { ImageLoader.load(cu, iv, coverHeaders(cu), null); } catch (Throwable ignored) {}
        }
        String t = com.sanhe.sv.model.AuthorProfile.fmtTime(it.createTime);
        if (!t.isEmpty()) {
            TextView tv = new TextView(getContext());
            tv.setText(t);
            tv.setTextColor(Color.WHITE);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            tv.setShadowLayer(dp(2), 0, dp(1), 0xAA000000);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.leftMargin = dp(6); lp.topMargin = dp(5);
            cover.addView(tv, lp);
        }
        if (it.isTop) {
            TextView tv = new TextView(getContext());
            tv.setText("置顶");
            tv.setTextColor(Color.WHITE);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
            tv.setBackgroundColor(0x99000000);
            tv.setPadding(dp(4), dp(1), dp(4), dp(1));
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
            lp.gravity = Gravity.TOP | Gravity.END;
            lp.rightMargin = dp(4); lp.topMargin = dp(4);
            cover.addView(tv, lp);
        }
        if (it.diggCount >= 0) {
            TextView tv = new TextView(getContext());
            tv.setText("♡ " + likeFmt(it.diggCount));
            tv.setTextColor(Color.WHITE);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            tv.setShadowLayer(dp(2), 0, dp(1), 0xAA000000);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
            lp.gravity = Gravity.BOTTOM | Gravity.START;
            lp.leftMargin = dp(6); lp.bottomMargin = dp(5);
            cover.addView(tv, lp);
        }
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(cellW, cellH);
        if (inRow > 0) clp.leftMargin = gap3;
        row.addView(cover, clp);
        inRow++;
    }

    /** v5.9: 12345 -> 1.2万, 987 -> 987 */
    private static String likeFmt(long n) {
        if (n >= 100000000L) return String.format(java.util.Locale.US, "%.1f亿", n / 100000000f);
        if (n >= 10000L) return String.format(java.util.Locale.US, "%.1f万", n / 10000f);
        return String.valueOf(n);
    }

    private static String fmt(int sec) {
        int m = sec / 60, s = sec % 60;
        return m + ":" + (s < 10 ? "0" : "") + s;
    }

    private void refreshText() {
        if (blockedMsg != null) {
            empty.setText(blockedMsg);
            empty.setVisibility(VISIBLE);
            footer.setText("");
            return;
        }
        if (!items.isEmpty() && filterTag != null && visibleCount == 0) {
            // v6.8: the chosen category has no works among the ones loaded so far
            empty.setText("「" + filterTag + "」分类下暂时没有作品\n点这里看全部");
            empty.setVisibility(VISIBLE);
            footer.setText("");
            footer.setClickable(false);
            return;
        }
        if (items.isEmpty()) {
            if (error != null) { empty.setText(error + "\n点这里重试"); empty.setVisibility(VISIBLE); }
            else if (done) { empty.setText(doneHint); empty.setVisibility(VISIBLE); }
            else { empty.setText(loadingHint); empty.setVisibility(VISIBLE); }
        } else {
            empty.setVisibility(GONE);
        }
        if (items.isEmpty()) footer.setText("");
        else if (error != null) footer.setText("加载失败：" + error + "（点这里重试）");
        else if (loading) footer.setText("正在加载更多…");
        else if (done) footer.setText(filterTag != null ? ("— 「" + filterTag + "」下没有更多了 —") : (showMeta ? "— 没有更多了 —" : "— 没有更多作品了 —"));
        else footer.setText("");
        footer.setClickable(error != null);
        footer.setOnClickListener(new OnClickListener() { @Override public void onClick(View v) {
            if (error != null && listener != null) listener.onRetry();
        }});
    }

    private void maybeMore() {
        if (loading || done || error != null) return;
        if (items.isEmpty()) return;
        if (listener != null) listener.onNeedMore();
    }

    /** Platform-correct cover image headers (some CDNs check UA / Referer). */
    private Map<String, String> coverHeaders(String url) {
        String u = url == null ? "" : url;
        if ("dy".equals(platform) || u.contains("douyinpic") || u.contains("douyin")) {
            return Http.map("User-Agent", DouyinApi.UA, "Referer", "https://www.douyin.com/");
        }
        if ("bv".equals(platform) || u.contains("hdslb")) {
            return Http.map("User-Agent", BiliApi.UA, "Referer", BiliApi.REFERER);
        }
        if ("xhs".equals(platform) || u.contains("xhscdn")) {
            return Http.map("User-Agent", XhsApi.UA, "Referer", XhsApi.REFERER);
        }
        return Http.map("User-Agent", KsApi.UA, "Referer", "https://www.kuaishou.com/");
    }
}
