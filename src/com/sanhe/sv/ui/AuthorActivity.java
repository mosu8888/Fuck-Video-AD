package com.sanhe.sv.ui;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.sanhe.sv.data.Store;
import com.sanhe.sv.feed.FeedManager;
import com.sanhe.sv.model.Item;
import com.sanhe.sv.net.DouyinApi;
import com.sanhe.sv.net.KsApi;
import com.sanhe.sv.net.XhsApi;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * v5.0: 作者作品列表页。
 *
 * 以前点顶部作者胶囊会直接进全屏播放（看起来像「跳到了某个视频」）。现在先给一页作品列表
 * （两列封面卡片，滑到底加载下一页），点某条作品才进入竖屏播放，从这条开始上滑继续看该作者的作品。
 *   抖音  /aweme/v1/web/aweme/post/        (sec_user_id + max_cursor)
 *   快手  visionProfilePhotoList          (userId + pcursor)
 *   B站   /x/space/wbi/arc/search          (UP 主 mid，点开时才解析播放地址)
 *   小红书 隐藏 WebView 打开作者主页，截页面自己签名的 user_posted 响应（只给一页）
 */
public class AuthorActivity extends Activity implements FeedPage.Host, WorksList.Listener {
    public static final String EXTRA_PLATFORM = "platform";
    public static final String EXTRA_AUTHOR_ID = "author_id";
    public static final String EXTRA_AUTHOR = "author";
    public static final String EXTRA_AVATAR = "avatar";

    private Store store;
    private FeedPage page;
    private WorksList list;
    private String platform = "";
    private String authorId = "";
    private String authorName = "";
    private boolean wantLandscape = false;
    private LinearLayout topBar;
    private FrameLayout root;
    private TextView titleView;

    private final Handler main = new Handler(Looper.getMainLooper());
    private ExecutorService ex;
    // paging state (only touched on the loader thread)
    private long dyCursor = 0;
    private String ksCursor = "";
    private int bvPage = 0;
    private boolean done = false, loading = false;

    private int dp(float v) { return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()); }

    // v5.9: list <-> player slide, same numbers as SearchActivity (SLIDE_MS / PARALLAX, decelerate 1.6 in, accelerate 1.4 out)
    private static final int SLIDE_MS = 270;
    private static final float PARALLAX = 0.22f;
    private boolean closingPlayer = false;
    private int insetTop = 0, insetBottom = 0, insetLeft = 0, insetRight = 0;

    private int stageW() {
        int w = root == null ? 0 : root.getWidth();
        return w > 0 ? w : getResources().getDisplayMetrics().widthPixels;
    }

    /** v5.9: leave the works page with the same transition as the search page. */
    private void finishSlide() {
        finish();
        overridePendingTransition(com.sanhe.sv.R.anim.slide_out_right, com.sanhe.sv.R.anim.parallax_in);
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        store = Store.get(this);
        Intent in = getIntent();
        platform = in == null ? "" : in.getStringExtra(EXTRA_PLATFORM);
        authorId = in == null ? "" : in.getStringExtra(EXTRA_AUTHOR_ID);
        authorName = in == null ? "" : in.getStringExtra(EXTRA_AUTHOR);
        if (!"dy".equals(platform) && !"ks".equals(platform) && !"bv".equals(platform) && !"xhs".equals(platform)) { finish(); return; }   // v6.2: 微博 / X 暂无博主主页（authorId 为空，进不到这里）
        if (authorId == null || authorId.isEmpty()) { finish(); return; }
        if (authorName == null || authorName.isEmpty()) authorName = "博主";
        ex = Executors.newSingleThreadExecutor();

        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        Window w = getWindow();
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(0x33000000);
        w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);

        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF0E0E0E);

        list = new WorksList(this, platform, this);
        root.addView(list, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // floating header (under the status bar): back + author name
        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(2), dp(2), dp(12), dp(2));   // v5.7: left inset now comes from the icon's own touch box
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setColor(0x66000000);
        bg.setCornerRadius(dp(20));
        topBar.setBackground(bg);

        // v5.7: text "返回" removed — only a chevron icon, sized to the same height as the title text
        // (15sp) and vertically centred on the same line; the 44dp square stays as the touch target.
        int titlePx = Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 15f, getResources().getDisplayMetrics()));
        int touchPx = dp(44);
        int iconPx = titlePx;
        int iconPad = Math.max(0, (touchPx - iconPx) / 2);
        ImageView back = new ImageView(this);
        back.setImageResource(com.sanhe.sv.R.drawable.ic_back_chevron);
        back.setScaleType(ImageView.ScaleType.FIT_CENTER);
        back.setPadding(iconPad, iconPad, iconPad, iconPad);
        back.setContentDescription("返回");
        back.setClickable(true);
        back.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
            if (page != null || closingPlayer) closePlayer(); else finishSlide();   // v5.9
        }});
        LinearLayout.LayoutParams blpBack = new LinearLayout.LayoutParams(touchPx, touchPx);
        blpBack.gravity = Gravity.CENTER_VERTICAL;
        topBar.addView(back, blpBack);

        titleView = new TextView(this);
        titleView.setText(authorName + " · 作品");
        titleView.setTextColor(Color.WHITE);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        titleView.setIncludeFontPadding(false);                 // v5.7: glyphs centred on the bar's CENTER_VERTICAL axis
        titleView.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tlp.gravity = Gravity.CENTER_VERTICAL;
        tlp.leftMargin = dp(2);
        topBar.addView(titleView, tlp);

        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        blp.gravity = Gravity.TOP | Gravity.START;
        blp.leftMargin = dp(10);
        blp.topMargin = dp(8);
        root.addView(topBar, blp);

        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override public WindowInsets onApplyWindowInsets(View v, WindowInsets in) {
                int t, b, l, r;
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    android.graphics.Insets ins = in.getInsets(WindowInsets.Type.systemBars());
                    t = ins.top; b = ins.bottom; l = ins.left; r = ins.right;
                } else {
                    t = in.getSystemWindowInsetTop(); b = in.getSystemWindowInsetBottom();
                    l = in.getSystemWindowInsetLeft(); r = in.getSystemWindowInsetRight();
                }
                insetTop = t; insetBottom = b; insetLeft = l; insetRight = r;
                if (page != null) page.setInsets(t, b, l, r);
                list.setTopInset(t + (page != null ? 0 : 0));
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) topBar.getLayoutParams();
                lp.topMargin = t + dp(8);
                lp.leftMargin = l + dp(10);
                lp.rightMargin = r + dp(10);
                topBar.setLayoutParams(lp);
                return in;
            }
        });

        setContentView(root);
        overridePendingTransition(com.sanhe.sv.R.anim.slide_in_right, com.sanhe.sv.R.anim.parallax_out);   // v5.9: same as the search page
        loadMore();
    }

    // ---------------- paging loader ----------------
    private void loadMore() {
        if (loading || done || list == null) return;
        loading = true;
        list.setState(true, false, null);
        final int want = 12;
        ex.submit(new Runnable() { @Override public void run() {
            List<Item> out = new ArrayList<>();
            String err = null;
            boolean end = false;
            try {
                if ("dy".equals(platform)) {
                    DouyinApi api = new DouyinApi();
                    api.setCookie(com.sanhe.sv.auth.Cookies.header("dy"));
                    DouyinApi.PostsResult r = api.posts(authorId, dyCursor);
                    dyCursor = r.maxCursor;
                    if (r.items != null) out.addAll(r.items);
                    end = !r.hasMore;
                } else if ("ks".equals(platform)) {
                    KsApi api = new KsApi();
                    api.setCookie(com.sanhe.sv.auth.Cookies.header("ks"));
                    KsApi.PostsResult r = api.posts(authorId, ksCursor);
                    ksCursor = r.pcursor == null ? "" : r.pcursor;
                    if (r.items != null) out.addAll(r.items);
                    end = !r.hasMore;
                } else if ("bv".equals(platform)) {
                    if (bvPage == 0 && !authorId.startsWith("bvmid:")) {
                        // B站 authorId 可能是 "bvmid:<mid>" 或 "uid_xxx" 形式：解析不出数字时再看有没有纯数字
                    }
                    final long mid;
                    try { mid = Long.parseLong((authorId.startsWith("bvmid:") ? authorId.substring(6) : authorId).trim()); }
                    catch (Throwable t) { throw new Exception("这位 B站 UP 主的主页信息不完整"); }
                    com.sanhe.sv.net.BiliApi api = new com.sanhe.sv.net.BiliApi();
                    List<Item> more = api.userWorks(mid, ++bvPage);
                    if (more != null) out.addAll(more);
                    end = more == null || more.size() < 15;
                } else if ("xhs".equals(platform)) {
                    String json = com.sanhe.sv.net.XhsWebFeed.userNotesJson(authorId, 16000L);
                    if (json == null || json.isEmpty()) throw new Exception("小红书作者主页没抓到作品列表（网页可能需要重新登录或改版了）");
                    List<Item> got = XhsApi.parseText(json, "data", "notes", true);
                    if (got != null) out.addAll(got);
                    end = true;
                }
            } catch (Throwable t) {
                err = t.getMessage() == null ? "加载失败" : t.getMessage();
            }
            final List<Item> fOut = out;
            final String fErr = err;
            final boolean fEnd = end;
            main.post(new Runnable() { @Override public void run() {
                loading = false;
                if (isFinishing() || isDestroyed()) return;
                if (fErr != null && list.size() == 0) { list.setState(false, false, fErr); return; }
                if (fErr != null && fOut.isEmpty()) {
                    // 已经有内容但这一页失败：保留列表，允许点重试
                    list.setState(false, false, fErr);
                    return;
                }
                done = fEnd || fOut.isEmpty();
                if (!fOut.isEmpty()) list.addItems(fOut);
                list.setState(false, done, null);
                if (!done && list.size() < want) loadMore();
            }});
        }});
    }

    @Override public void onNeedMore() { loadMore(); }
    @Override public void onRetry() { loading = false; if (list.size() == 0 && !done) { done = false; } loadMore(); }

    /** 点某条作品：进入竖屏播放（从这条开始，上滑继续看该作者的其他作品）。 */
    @Override public void onOpen(final Item it) {
        if (it == null) return;
        if ("bv".equals(platform) && (it.playUrl == null || it.playUrl.isEmpty())) {
            com.sanhe.sv.diag.Diag.log("Works", "resolvePlay " + it.id);
            list.setState(true, false, null);
            final String msg = "正在打开…";
            titleView.setText(authorName + " · " + msg);
            ex.submit(new Runnable() { @Override public void run() {
                final boolean ok = com.sanhe.sv.net.BiliApi.resolvePlay(it);
                main.post(new Runnable() { @Override public void run() {
                    if (isFinishing() || isDestroyed()) return;
                    titleView.setText(authorName + " · 作品");
                    list.setState(false, done, null);
                    if (!ok) { list.setState(false, list.isDone(), "这条作品的播放地址暂时拿不到，再点一次试试"); return; }
                    openPlayer(it);
                }});
            }});
            return;
        }
        openPlayer(it);
    }

    private void openPlayer(final Item it) {
        if (page != null) { closePlayerWithoutRefresh(); }
        closingPlayer = false;
        topBar.animate().cancel(); topBar.setAlpha(1f);
        list.animate().cancel(); list.setTranslationX(0f);
        page = new FeedPage(this, platform, this, it, buildSource(), true, "au_" + Integer.toHexString(authorId.hashCode()));
        // v5.9: author-works playback shows the same top capsule (avatar + name + progress line) as the main feed,
        // and tapping that capsule returns to the works list (onAuthorPillTap) instead of opening the author page.
        page.showAuthorPill = true;
        page.onAuthorPillTap = new Runnable() { @Override public void run() {
            main.post(new Runnable() { @Override public void run() { if (!isFinishing() && !isDestroyed()) closePlayer(); } });
        }};
        root.addView(page, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        root.bringChildToFront(page);                 // above the list so it slides IN OVER it
        page.setInsets(insetTop, insetBottom, insetLeft, insetRight);
        page.onShow();
        slideIn(page);                                // v5.9: right -> left, the list drifts left 22% underneath
    }

    /** v5.9: same slide-in as SearchActivity (new page from the right edge, decelerate 1.6). */
    private void slideIn(final FeedPage p) {
        final int w = stageW();
        list.animate().cancel();
        list.setTranslationX(0f);
        list.animate().translationX(-w * PARALLAX).setDuration(SLIDE_MS)
            .setInterpolator(new android.view.animation.DecelerateInterpolator(1.6f)).start();
        p.animate().cancel();
        p.setTranslationX(w);
        p.animate().translationX(0f).setDuration(SLIDE_MS)
            .setInterpolator(new android.view.animation.DecelerateInterpolator(1.6f))
            .withEndAction(new Runnable() { @Override public void run() {
                if (page != p) return;
                list.animate().cancel();
                list.setTranslationX(0f);
                list.setVisibility(View.GONE);       // the list hides only once the player fully covers it
                topBar.setVisibility(View.GONE);
                p.setTranslationX(0f);
            }}).start();
    }

    private void closePlayerWithoutRefresh() {
        if (page == null) return;
        try { page.animate().cancel(); page.onHide(); page.destroy(); } catch (Throwable ignored) {}
        try { root.removeView(page); } catch (Throwable ignored) {}
        page = null;
    }

    /** 返回作品列表（保留已加载的列表和滚动位置）。v5.9: slides out to the right like SearchActivity. */
    private void closePlayer() {
        final FeedPage p = page;
        if (p == null || closingPlayer) return;
        closingPlayer = true;
        page = null;
        try { p.onHide(); } catch (Throwable ignored) {}
        Orientation.apply(this, false);
        wantLandscape = false;
        final int w = stageW();
        list.animate().cancel();
        list.setTranslationX(-w * PARALLAX);
        list.animate().translationX(0f).setDuration(SLIDE_MS)
            .setInterpolator(new android.view.animation.DecelerateInterpolator(1.6f)).start();
        topBar.setVisibility(View.VISIBLE);           // revealed under the leaving page
        p.animate().cancel();
        p.animate().translationX(w).setDuration(SLIDE_MS)
            .setInterpolator(new android.view.animation.AccelerateInterpolator(1.4f))
            .withEndAction(new Runnable() { @Override public void run() {
                closingPlayer = false;
                p.setTranslationX(0f);
                list.animate().cancel();
                list.setTranslationX(0f);
                try { root.removeView(p); p.destroy(); } catch (Throwable ignored) {}
            }}).start();
    }

    /** Fullscreen playback inside this page still uses the author's posts as its source. */
    private FeedManager.Source buildSource() {
        if ("dy".equals(platform)) {
            final DouyinApi api = new DouyinApi();
            api.setCookie(com.sanhe.sv.auth.Cookies.header("dy"));
            final String aid = authorId;
            return new FeedManager.Source() {
                private long cursor = 0;
                private boolean end = false;
                @Override public List<Item> rawBatch() throws Exception {
                    if (end) return new ArrayList<>();
                    DouyinApi.PostsResult r = api.posts(aid, cursor);
                    cursor = r.maxCursor;
                    if (!r.hasMore) end = true;
                    return r.items == null ? new ArrayList<Item>() : r.items;
                }
            };
        }
        if ("bv".equals(platform)) {
            final com.sanhe.sv.net.BiliApi api = new com.sanhe.sv.net.BiliApi();
            final long mid;
            try { mid = Long.parseLong((authorId.startsWith("bvmid:") ? authorId.substring(6) : authorId).trim()); }
            catch (Throwable t) { return emptySource(); }
            return new FeedManager.Source() {
                private int p = 0;
                private boolean end = false;
                @Override public List<Item> rawBatch() throws Exception {
                    if (end) return new ArrayList<>();
                    List<Item> more = api.userWorks(mid, ++p);
                    if (more == null || more.isEmpty()) { end = true; return new ArrayList<>(); }
                    if (more.size() < 15) end = true;
                    final List<Item> chunk = new ArrayList<>(more);
                    java.util.concurrent.ExecutorService pex = java.util.concurrent.Executors.newFixedThreadPool(Math.min(6, Math.max(1, chunk.size())));
                    List<java.util.concurrent.Future<Boolean>> fs = new ArrayList<>();
                    for (final Item c : chunk) fs.add(pex.submit(new java.util.concurrent.Callable<Boolean>() {
                        @Override public Boolean call() { return com.sanhe.sv.net.BiliApi.resolvePlay(c); }
                    }));
                    pex.shutdown();
                    List<Item> out = new ArrayList<>();
                    for (int i = 0; i < chunk.size(); i++) {
                        try { if (Boolean.TRUE.equals(fs.get(i).get(12, java.util.concurrent.TimeUnit.SECONDS))) out.add(chunk.get(i)); }
                        catch (Throwable ignored) {}
                    }
                    return out;
                }
            };
        }
        if ("xhs".equals(platform)) {
            final String uid = authorId;
            return new FeedManager.Source() {
                private boolean end = false;
                @Override public List<Item> rawBatch() throws Exception {
                    if (end) return new ArrayList<>();
                    end = true;
                    String json = com.sanhe.sv.net.XhsWebFeed.userNotesJson(uid, 16000L);
                    if (json == null || json.isEmpty()) throw new Exception("小红书作者主页没抓到作品列表");
                    return XhsApi.parseText(json, "data", "notes", true);
                }
            };
        }
        final KsApi api = new KsApi();
        api.setCookie(com.sanhe.sv.auth.Cookies.header("ks"));
        final String uid = authorId;
        return new FeedManager.Source() {
            private String pcursor = "";
            private boolean end = false;
            @Override public List<Item> rawBatch() throws Exception {
                if (end) return new ArrayList<>();
                KsApi.PostsResult r = api.posts(uid, pcursor);
                pcursor = r.pcursor == null ? "" : r.pcursor;
                if (!r.hasMore) end = true;
                return r.items == null ? new ArrayList<Item>() : r.items;
            }
        };
    }

    private static FeedManager.Source emptySource() {
        return new FeedManager.Source() { @Override public List<Item> rawBatch() { return new ArrayList<>(); } };
    }

    @Override public void openMy() {
        if (page != null || closingPlayer) closePlayer(); else finishSlide();
    }

    @Override public void onOrientationHint(boolean landscape) {
        if (page == null) return;
        wantLandscape = landscape;
        Orientation.apply(this, landscape);
    }

    @Override public void onUserInteraction() {
        super.onUserInteraction();
        Awake.onUserInteraction(this);
    }

    @Override public void onBackPressed() {
        if (page != null || closingPlayer) { closePlayer(); return; }
        finishSlide();                                   // v5.9: slide out like the search page
    }

    @Override protected void onResume() {
        super.onResume();
        Awake.onResume(this);
        if (page != null && !wantLandscape) Orientation.apply(this, false);
    }

    @Override protected void onPause() {
        super.onPause();
        Awake.onPause(this);
        if (page != null) page.onHide();
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        if (page != null) { try { page.destroy(); } catch (Throwable ignored) {} page = null; }
        try { ex.shutdownNow(); } catch (Throwable ignored) {}
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != 41) return;
        boolean granted = grantResults != null && grantResults.length > 0 && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED;
        if (page != null) page.onStoragePermissionResult(granted);
    }
}
