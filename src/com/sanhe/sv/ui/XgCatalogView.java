package com.sanhe.sv.ui;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.AbsListView;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.sanhe.sv.model.Item;
import com.sanhe.sv.net.Http;
import com.sanhe.sv.net.XgApi;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * 星光4K 及各 MacCMS 接口的通用片库页：顶部搜索框 + 分类胶囊（仅星光显示）+ 双列封面网格，上滑滚动到底自动加载下一页。
 * 切换接口用 setSource(XgApi.Source)，列表样式保持一致。
 */
public final class XgCatalogView extends FrameLayout {
    public interface Callback {
        void onPick(Item it);
        void onResumeClip();
        void onSwitchLib();
        void onExitToFeed();
    }

    private static final String[][] CATS = {
            {"全部", "0"}, {"电影", "1"}, {"电视剧", "2"}, {"动漫", "3"}, {"综艺", "4"}
    };

    private final Context ctx;
    private final Callback cb;
    private final XgApi api = new XgApi();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Item> items = new ArrayList<Item>();
    private final HashSet<String> seenIds = new HashSet<String>();
    private final List<Item> history = new ArrayList<Item>();
    private final HashSet<String> historyIds = new HashSet<String>();
    private final CatAdapter adapter;

    private XgApi.Source source = XgApi.SOURCES[0];
    private TextView titleTv;
    private HorizontalScrollView catScroll;
    private TextView statusTv;
    private TextView continueBtn;
    private TextView checkingTv;
    private EditText searchInput;
    private GridView grid;
    private android.widget.ScrollView cardScroll;
    private LinearLayout cardRowsBox;
    private final List<TextView> catChips = new ArrayList<TextView>();

    private static final class CachedPage {
        final List<Item> list; final long at;
        CachedPage(List<Item> l, long t) { this.list = l; this.at = t; }
    }
    private static final Map<String, CachedPage> PAGE_CACHE = new java.util.HashMap<String, CachedPage>();
    private List<Item> prePage2 = null;
    private boolean prePage2Done = false;
    private int selectedType = 0;
    private String keyword = "";
    private int page = 1;
    private boolean loading = false;
    private boolean endReached = false;
    private int loadGen = 0;
    private boolean startedOnce = false;

    public XgCatalogView(Context context, Callback callback) {
        super(context);
        this.ctx = context;
        this.cb = callback;
        setBackgroundColor(Color.rgb(12, 15, 23));
        setClickable(true);
        setFocusable(true);

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        addView(root, new FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(dp(12), dp(8), dp(12), dp(4));
        root.addView(header, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        LinearLayout titleRow = new LinearLayout(context);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(titleRow, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        android.widget.FrameLayout topBackBox = new android.widget.FrameLayout(context);
        topBackBox.setBackground(pill(0x33FFFFFF, 17));
        topBackBox.setContentDescription("返回视频流");
        topBackBox.setClickable(true);
        topBackBox.setOnClickListener(new OnClickListener() { @Override public void onClick(View v) { if (cb != null) cb.onExitToFeed(); } });
        android.widget.ImageView topBackIv = new android.widget.ImageView(context);
        topBackIv.setImageResource(com.sanhe.sv.R.drawable.ic_back_chevron);
        topBackIv.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        topBackBox.addView(topBackIv, new android.widget.FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER));
        LinearLayout.LayoutParams tbbLp = new LinearLayout.LayoutParams(dp(34), dp(34));
        tbbLp.rightMargin = dp(8);
        titleRow.addView(topBackBox, tbbLp);

        titleTv = new TextView(context);
        titleTv.setText(source.name);
        titleTv.setTextSize(19f);
        titleTv.setTextColor(0xFFFFC93C);
        titleTv.setTypeface(null, android.graphics.Typeface.BOLD);
        titleRow.addView(titleTv, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));

        TextView switchBtn = new TextView(context);
        switchBtn.setText("换接口");
        switchBtn.setTextSize(11.5f);
        switchBtn.setTextColor(0xFFFFC93C);
        switchBtn.setGravity(Gravity.CENTER);
        switchBtn.setPadding(dp(9), dp(5), dp(9), dp(5));
        switchBtn.setBackground(pill(0x26FFC93C, 13));
        switchBtn.setOnClickListener(new OnClickListener() { @Override public void onClick(View v) { if (cb != null) cb.onSwitchLib(); } });
        LinearLayout.LayoutParams swlp = new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        swlp.rightMargin = dp(6);
        titleRow.addView(switchBtn, swlp);

        continueBtn = new TextView(context);
        continueBtn.setText("继续播放");
        continueBtn.setTextSize(12f);
        continueBtn.setTextColor(0xFF161B26);
        continueBtn.setTypeface(null, android.graphics.Typeface.BOLD);
        continueBtn.setGravity(Gravity.CENTER);
        continueBtn.setPadding(dp(10), dp(5), dp(10), dp(5));
        continueBtn.setBackground(pill(0xFFFFC93C, 14));
        continueBtn.setVisibility(GONE);
        continueBtn.setOnClickListener(new OnClickListener() { @Override public void onClick(View v) { if (cb != null) cb.onResumeClip(); } });
        titleRow.addView(continueBtn, new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));

        LinearLayout searchRow = new LinearLayout(context);
        searchRow.setOrientation(LinearLayout.HORIZONTAL);
        searchRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams srlp = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        srlp.topMargin = dp(8);
        header.addView(searchRow, srlp);

        searchInput = new EditText(context);
        searchInput.setHint("搜索片名，如：流浪地球、阿凡达");
        searchInput.setTextSize(14f);
        searchInput.setTextColor(0xFFF2F4F8);
        searchInput.setHintTextColor(0xFF7D8599);
        searchInput.setSingleLine(true);
        searchInput.setGravity(Gravity.CENTER_VERTICAL);
        searchInput.setPadding(dp(12), 0, dp(12), 0);
        searchInput.setBackground(pill(0xFF1B2232, 19));
        searchInput.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        searchInput.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
                if (actionId == EditorInfo.IME_ACTION_SEARCH) { doSearch(); return true; }
                return false;
            }
        });
        searchRow.addView(searchInput, new LinearLayout.LayoutParams(0, dp(38), 1f));

        TextView searchBtn = new TextView(context);
        searchBtn.setText("搜索");
        searchBtn.setTextSize(13.5f);
        searchBtn.setTextColor(0xFF161B26);
        searchBtn.setTypeface(null, android.graphics.Typeface.BOLD);
        searchBtn.setGravity(Gravity.CENTER);
        searchBtn.setBackground(pill(0xFFFFC93C, 19));
        searchBtn.setOnClickListener(new OnClickListener() { @Override public void onClick(View v) { doSearch(); } });
        LinearLayout.LayoutParams sblp = new LinearLayout.LayoutParams(dp(62), dp(38));
        sblp.leftMargin = dp(8);
        searchRow.addView(searchBtn, sblp);

        catScroll = new HorizontalScrollView(context);
        catScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout.LayoutParams hslp = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        hslp.topMargin = dp(8);
        header.addView(catScroll, hslp);

        LinearLayout catRow = new LinearLayout(context);
        catRow.setOrientation(LinearLayout.HORIZONTAL);
        catRow.setGravity(Gravity.CENTER_VERTICAL);
        catScroll.addView(catRow, new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        for (int i = 0; i < CATS.length; i++) {
            final int t = Integer.parseInt(CATS[i][1]);
            TextView chip = new TextView(context);
            chip.setText(CATS[i][0]);
            chip.setTextSize(12.5f);
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(dp(13), dp(6), dp(13), dp(6));
            chip.setTag(t);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
            clp.rightMargin = dp(7);
            chip.setLayoutParams(clp);
            chip.setOnClickListener(new OnClickListener() { @Override public void onClick(View v) {
                Integer tt = (Integer) v.getTag();
                selectCategory(tt == null ? 0 : tt);
            } });
            catRow.addView(chip, clp);
            catChips.add(chip);
        }
        refreshChips();

        statusTv = new TextView(context);
        statusTv.setTextSize(11.5f);
        statusTv.setTextColor(0xFF9AA3B8);
        statusTv.setSingleLine(true);
        statusTv.setEllipsize(TextUtils.TruncateAt.END);
        statusTv.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams stlp = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(24));
        stlp.topMargin = dp(4);
        header.addView(statusTv, stlp);
        statusTv.setOnClickListener(new OnClickListener() { @Override public void onClick(View v) {
            if (loading) return;
            if (items.isEmpty() && !keyword.isEmpty()) { startLoad(true); return; }
            if (items.isEmpty() && lastFetchNetworkFail && page <= 1) { startLoad(false); return; }
            loadMore();
        } });

        cardScroll = new CatScrollView(context);
        cardScroll.setVerticalScrollBarEnabled(false);
        cardScroll.setPadding(dp(12), dp(6), dp(12), dp(90));
        cardScroll.setClipToPadding(false);
        cardRowsBox = new LinearLayout(context);
        cardRowsBox.setOrientation(LinearLayout.VERTICAL);
        cardScroll.addView(cardRowsBox, new android.widget.ScrollView.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        adapter = new CatAdapter();
        root.addView(cardScroll, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f));

        checkingTv = new TextView(context);
        checkingTv.setText("正在检测可用线路…");
        checkingTv.setTextColor(0xFFFFFFFF);
        checkingTv.setTextSize(14f);
        checkingTv.setGravity(Gravity.CENTER);
        checkingTv.setPadding(dp(20), dp(12), dp(20), dp(12));
        checkingTv.setBackground(pill(0xE61B2232, 22));
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        addView(checkingTv, clp);
        checkingTv.setVisibility(GONE);
    }

    private int dp(float v) { return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()); }

    private GradientDrawable pill(int color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    public void setTopInset(int topInsetPx) {
        setPadding(0, topInsetPx > 0 ? topInsetPx : dp(8), 0, 0);
    }

    /** 切换到指定片库接口（星光4K / 巨量 / 暴风 …），重置列表与搜索状态重新加载。 */
    public void setSource(XgApi.Source src) {
        if (src == null) return;
        this.source = src;
        XgApi.CURRENT_SOURCE_INDEX = XgApi.indexOfSource(src);
        titleTv.setText(src.name);
        keyword = "";
        selectedType = 0;
        if (searchInput != null) searchInput.setText("");
        if (catScroll != null) catScroll.setVisibility(src.nativeList ? VISIBLE : GONE);
        refreshChips();
        history.clear();
        historyIds.clear();
        startLoad(true);
    }

    public void setContinueVisible(boolean vis) {
        if (continueBtn != null) continueBtn.setVisibility(vis ? VISIBLE : GONE);
    }

    public void showChecking(boolean show) {
        if (checkingTv != null) checkingTv.setVisibility(show ? VISIBLE : GONE);
    }

    public void onPageShown() {
        if (!startedOnce && items.isEmpty()) {
            startedOnce = true;
            startLoad(false);
        } else if (items.isEmpty() && !loading) {
            startLoad(false);
        }
    }

    private void doSearch() {
        InputMethodManager imm = (InputMethodManager) ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) try { imm.hideSoftInputFromWindow(searchInput.getWindowToken(), 0); } catch (Throwable ignored) {}
        keyword = searchInput.getText() == null ? "" : searchInput.getText().toString().trim();
        startLoad(true);
    }

    private void selectCategory(int typeId) {
        if (selectedType == typeId && keyword.isEmpty()) return;
        selectedType = typeId;
        keyword = "";
        if (searchInput != null) searchInput.setText("");
        refreshChips();
        startLoad(true);
    }

    private void refreshChips() {
        for (TextView chip : catChips) {
            Integer t = (Integer) chip.getTag();
            boolean sel = t != null && t == selectedType;
            chip.setBackground(pill(sel ? 0xFFFFC93C : 0xFF1C2333, 15));
            chip.setTextColor(sel ? 0xFF161B26 : 0xFFD5DAE6);
            chip.setTypeface(null, sel ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        }
    }

    private void startLoad(boolean clearFirst) {
        final int gen = ++loadGen;
        loading = true;
        endReached = false;
        page = 1;
        prePage2 = null;
        prePage2Done = false;
        final String cacheK = source.api + "|" + selectedType + "|" + keyword;
        boolean fromCache = false;
        if (clearFirst) {
            CachedPage cp;
            synchronized (PAGE_CACHE) { cp = PAGE_CACHE.get(cacheK); }
            if (cp != null && !cp.list.isEmpty() && System.currentTimeMillis() - cp.at < 60000L) {
                items.clear();
                seenIds.clear();
                for (Item x : cp.list) {
                    if (x != null) { items.add(x); seenIds.add(x.key()); }
                }
                adapter.notifyDataSetChanged();
                statusTv.setText(source.name + " · 已显示缓存（" + items.size() + " 部），后台刷新中…");
                fromCache = true;
            } else {
                items.clear();
                seenIds.clear();
                adapter.notifyDataSetChanged();
            }
        }
        if (!fromCache) statusTv.setText(keyword.isEmpty() ? ("正在加载「" + source.name + "」…") : ("正在搜索「" + keyword + "」…"));
        final boolean hadCache = fromCache;
        final int t = selectedType;
        final String kw = keyword;
        final XgApi.Source srcF = source;
        if (kw.isEmpty()) {
            new Thread(new Runnable() { @Override public void run() {
                final List<Item> b2 = api.browse(srcF, 2, t, "");
                main.post(new Runnable() { @Override public void run() {
                    if (gen != loadGen) return;
                    prePage2 = b2;
                    prePage2Done = true;
                    mergePrePage2();
                } });
            } }, "xg-cat-p2").start();
        }
        new Thread(new Runnable() { @Override public void run() {
            final List<Item> batch = api.browse(srcF, 1, t, kw);
            main.post(new Runnable() { @Override public void run() {
                if (gen != loadGen) return;
                if (batch == null && !hadCache && items.isEmpty()) {
                    new Thread(new Runnable() { @Override public void run() {
                        try { Thread.sleep(650L); } catch (InterruptedException ignored) {}
                        final List<Item> retry = api.browse(srcF, 1, t, kw);
                        main.post(new Runnable() { @Override public void run() {
                            if (gen != loadGen) return;
                            loading = false;
                            finishFirstPage(retry, hadCache, cacheK, kw);
                        } });
                    } }, "xg-cat-retry").start();
                    return;
                }
                loading = false;
                finishFirstPage(batch, hadCache, cacheK, kw);
            } });
        } }, "xg-cat-1").start();
    }

    private void finishFirstPage(List<Item> batch, boolean hadCache, String cacheK, String kw) {
        if (batch != null && !batch.isEmpty()) {
            items.clear();
            seenIds.clear();
            append(batch);
            synchronized (PAGE_CACHE) { PAGE_CACHE.put(cacheK, new CachedPage(new ArrayList<Item>(items), System.currentTimeMillis())); }
            adapter.notifyDataSetChanged();
            updateStatus(false);
            if (cardRowsBox.getChildCount() > 0) cardScroll.scrollTo(0, 0);
        } else if (batch == null && hadCache && !items.isEmpty()) {
            statusTv.setText(source.name + " · 显示缓存列表（后台刷新未成功，保留旧数据）");
        } else {
            if (!kw.isEmpty() && (batch == null || items.isEmpty())) appendLocalMatches(kw);
            adapter.notifyDataSetChanged();
            updateStatus(batch == null);
        }
        mergePrePage2();
    }

    private void mergePrePage2() {
        if (loading || !prePage2Done) return;
        List<Item> b2 = prePage2;
        prePage2 = null;
        prePage2Done = false;
        if (b2 == null) {
            if (!items.isEmpty() && !endReached && keyword.isEmpty()) loadMore();
            return;
        }
        if (endReached || !keyword.isEmpty()) return;
        int added = append(b2);
        adapter.notifyDataSetChanged();
        if (added > 0) {
            page = page >= 2 ? page : 2;
            endReached = false;
        }
        updateStatus(false);
    }

    private void loadMore() {
        if (!loading && prePage2Done && prePage2 != null) mergePrePage2();
        if (loading || endReached) return;
        loading = true;
        final int next = page + 1;
        final int gen = loadGen;
        statusTv.setText("加载下一页…");
        final int t = selectedType;
        final String kw = keyword;
        final XgApi.Source srcF = source;
        new Thread(new Runnable() { @Override public void run() {
            final List<Item> batch = api.browse(srcF, next, t, kw);
            main.post(new Runnable() { @Override public void run() {
                if (gen != loadGen) return;
                loading = false;
                if (batch == null) {
                    lastFetchNetworkFail = true;
                    statusTv.setText("这一页加载失败，上滑或点这里重试");
                    return;
                }
                int added = append(batch);
                adapter.notifyDataSetChanged();
                if (added > 0) page = next;
                else if (batch.isEmpty()) endReached = true;
                updateStatus(false);
            } });
        } }, "xg-cat-more").start();
    }

    private void appendLocalMatches(String kw) {
        if (history.isEmpty()) return;
        String low = kw.toLowerCase();
        List<Item> hit = new ArrayList<Item>();
        for (Item it : history) {
            if (it != null && it.title != null && it.title.toLowerCase().contains(low)) hit.add(it);
        }
        if (!hit.isEmpty()) append(hit);
    }

    private int append(List<Item> batch) {
        if (batch == null) return 0;
        int n = 0;
        for (Item it : batch) {
            if (it == null || it.id == null) continue;
            String k = it.key();
            if (!historyIds.contains(k)) {
                historyIds.add(k);
                history.add(it);
                if (history.size() > 500) { history.remove(0); }
            }
            if (seenIds.contains(k)) continue;
            seenIds.add(k);
            items.add(it);
            n++;
        }
        return n;
    }

    private boolean lastFetchNetworkFail = false;

    private void updateStatus(boolean netFail) {
        lastFetchNetworkFail = netFail;
        if (items.isEmpty()) {
            statusTv.setText(keyword.isEmpty()
                    ? (netFail ? "片库加载失败，点这里重试" : "这一页没有可直链播放的影片，点这里翻下一页试试")
                    : (netFail ? "搜索接口繁忙，点这里重试" : ("没有找到「" + keyword + "」相关的直链影片")));
        } else if (endReached) {
            statusTv.setText(source.name + " · 共 " + items.size() + " 部 · 已显示全部" + (keyword.isEmpty() ? "" : ("（搜索：" + keyword + "）")));
        } else {
            statusTv.setText(source.name + " · 共 " + items.size() + " 部 · 上滑加载更多" + (keyword.isEmpty() ? "" : ("（搜索：" + keyword + "）")));
        }
    }

    private void rebuildCardRows() {
        if (cardRowsBox == null || adapter == null) return;
        cardRowsBox.removeAllViews();
        int n = items.size();
        for (int i = 0; i < n; i += 2) {
            final int posL = i;
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.TOP);
            View vLeft = adapter.getView(i, null, cardRowsBox);
            vLeft.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { if (cb != null && posL < items.size()) cb.onPick(items.get(posL)); }
            });
            LinearLayout.LayoutParams lpL = new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
            row.addView(vLeft, lpL);
            LinearLayout.LayoutParams lpR = new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
            lpR.leftMargin = dp(10);
            if (i + 1 < n) {
                final int posR = i + 1;
                View vRight = adapter.getView(i + 1, null, cardRowsBox);
                vRight.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View ev) { if (cb != null && posR < items.size()) cb.onPick(items.get(posR)); }
                });
                row.addView(vRight, lpR);
            } else {
                row.addView(new View(ctx), lpR);
            }
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
            if (i > 0) rowLp.topMargin = dp(12);
            cardRowsBox.addView(row, rowLp);
        }
    }

    private final class CatScrollView extends android.widget.ScrollView {
        CatScrollView(android.content.Context c) { super(c); }
        @Override protected void onScrollChanged(int l, int t, int oldl, int oldt) {
            super.onScrollChanged(l, t, oldl, oldt);
            if (loading || endReached) return;
            View ch = getChildAt(0);
            if (ch != null && t + getHeight() >= ch.getHeight() - dp(520)) loadMore();
        }
    }

    private static final class Holder {
        ImageView iv;
        TextView tvTitle;
        TextView tvSub;
    }

    private final class CatAdapter extends BaseAdapter {
        private final GradientDrawable placeholder = pill(0xFF222B3E, 8);
        private final Map<String, String> coverHeaders = Http.map("User-Agent", XgApi.UA);

        @Override public void notifyDataSetChanged() {
            super.notifyDataSetChanged();
            rebuildCardRows();
        }
        @Override public int getCount() { return items.size(); }
        @Override public Object getItem(int position) { return items.get(position); }
        @Override public long getItemId(int position) { return items.get(position).id.hashCode(); }

        @Override public View getView(int position, View convertView, ViewGroup parent) {
            Holder h;
            if (convertView == null) {
                LinearLayout card = new LinearLayout(ctx);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setBackground(pill(0xFF171C28, 14));
                card.setClipToOutline(true);
                card.setOutlineProvider(new ViewOutlineProvider() {
                    @Override public void getOutline(View view, Outline outline) {
                        outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(14));
                    }
                });

                h = new Holder();
                FrameLayout posterBox = new FrameLayout(ctx) {
                    @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                        int w = MeasureSpec.getSize(widthMeasureSpec);
                        int hgt = (int) (w * 1.42f);
                        super.onMeasure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(hgt, MeasureSpec.EXACTLY));
                    }
                };
                h.iv = new ImageView(ctx);
                h.iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                posterBox.addView(h.iv, new FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
                card.addView(posterBox, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

                h.tvTitle = new TextView(ctx);
                h.tvTitle.setTextSize(13.5f);
                h.tvTitle.setTextColor(0xFFF2F4F8);
                h.tvTitle.setSingleLine(false);
                h.tvTitle.setEllipsize(null);
                h.tvTitle.setLineSpacing(dp(2), 1.0f);   // 长片名自动换行完整显示，不打省略号
                h.tvTitle.setTypeface(null, android.graphics.Typeface.BOLD);
                h.tvTitle.setPadding(dp(9), dp(7), dp(9), 0);
                card.addView(h.tvTitle, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

                h.tvSub = new TextView(ctx);
                h.tvSub.setTextSize(11f);
                h.tvSub.setTextColor(0xFFFFC93C);
                h.tvSub.setSingleLine(false);
                h.tvSub.setEllipsize(null);
                h.tvSub.setPadding(dp(9), dp(2), dp(9), dp(9));
                card.addView(h.tvSub, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

                card.setTag(h);
                convertView = card;
            } else {
                h = (Holder) convertView.getTag();
            }
            Item it = items.get(position);
            h.tvTitle.setText(it.title == null ? "" : it.title);
            h.tvSub.setText(it.badge == null ? "" : it.badge);
            h.iv.setImageDrawable(null);
            try { ImageLoader.load(it.coverUrl, h.iv, coverHeaders, placeholder); } catch (Throwable ignored) {}
            return convertView;
        }
    }
}
