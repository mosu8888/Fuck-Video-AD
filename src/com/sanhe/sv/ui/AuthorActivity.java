package com.sanhe.sv.ui;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.database.ContentObserver;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.sanhe.sv.data.Store;
import com.sanhe.sv.feed.FeedManager;
import com.sanhe.sv.model.Item;
import com.sanhe.sv.net.DouyinApi;
import com.sanhe.sv.net.KsApi;

import java.util.ArrayList;
import java.util.List;

/**
 * v2.5: an author's own video listing, opened by tapping the author pill on a clip.
 *
 * It hosts a normal FeedPage (vertical swipe, 6 -> 3 prefetch, like / comment / dislike / download)
 * whose source is that platform's "author posts" endpoint instead of the recommendation feed:
 *   抖音  /aweme/v1/web/aweme/post/   (sec_user_id + max_cursor)
 *   快手  visionProfilePhotoList      (userId + pcursor)
 * Back returns to the recommendation feed, which keeps the clip it was on.
 */
public class AuthorActivity extends Activity implements FeedPage.Host {
    public static final String EXTRA_PLATFORM = "platform";
    public static final String EXTRA_AUTHOR_ID = "author_id";
    public static final String EXTRA_AUTHOR = "author";
    public static final String EXTRA_AVATAR = "avatar";

    private Store store;
    private FeedPage page;
    private String platform = "";
    private String authorId = "";
    private String authorName = "";
    private boolean wantLandscape = false;
    private boolean firstShow = true;
    private ContentObserver rotateObserver;
    private LinearLayout topBar;

    private int dp(float v) { return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        store = Store.get(this);
        Intent in = getIntent();
        platform = in == null ? "" : in.getStringExtra(EXTRA_PLATFORM);
        authorId = in == null ? "" : in.getStringExtra(EXTRA_AUTHOR_ID);
        authorName = in == null ? "" : in.getStringExtra(EXTRA_AUTHOR);
        final String avatar = in == null ? "" : in.getStringExtra(EXTRA_AVATAR);
        if (!"dy".equals(platform) && !"ks".equals(platform) && !"bv".equals(platform)) { finish(); return; }   // v4.4: B站 UP主 works too
        if (authorId == null || authorId.isEmpty()) { finish(); return; }
        if (authorName == null || authorName.isEmpty()) authorName = "博主";

        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        Window w = getWindow();
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(0x33000000);
        w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        page = new FeedPage(this, platform, this, null, buildSource(), true, "au_" + Integer.toHexString(authorId.hashCode()));
        root.addView(page, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // floating header (under the status bar): back + author name
        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(6), dp(4), dp(12), dp(4));
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setColor(0x66000000);
        bg.setCornerRadius(dp(20));
        topBar.setBackground(bg);

        TextView back = new TextView(this);
        back.setText("‹ 返回");
        back.setTextColor(Color.WHITE);
        back.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        back.setPadding(dp(10), dp(8), dp(10), dp(8));
        back.setClickable(true);
        back.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { finish(); } });
        topBar.addView(back);

        TextView title = new TextView(this);
        title.setText(authorName + " · 作品");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = dp(2);
        topBar.addView(title, tlp);

        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        blp.gravity = Gravity.TOP | Gravity.START;
        blp.leftMargin = dp(10);
        blp.topMargin = dp(8);
        root.addView(topBar, blp);

        final View insetsTarget = root;
        insetsTarget.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override public WindowInsets onApplyWindowInsets(View v, WindowInsets in) {
                int t, b, l, r;
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    android.graphics.Insets ins = in.getInsets(WindowInsets.Type.systemBars());
                    t = ins.top; b = ins.bottom; l = ins.left; r = ins.right;
                } else {
                    t = in.getSystemWindowInsetTop(); b = in.getSystemWindowInsetBottom();
                    l = in.getSystemWindowInsetLeft(); r = in.getSystemWindowInsetRight();
                }
                page.setInsets(t, b, l, r);
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) topBar.getLayoutParams();
                lp.topMargin = t + dp(8);
                lp.leftMargin = l + dp(10);
                lp.rightMargin = r + dp(10);
                topBar.setLayoutParams(lp);
                return in;
            }
        });

        setContentView(root);
        page.onShow();
        firstShow = false;
    }

    /** Author's published videos, page by page, on top of the platform's own web endpoint. */
    private FeedManager.Source buildSource() {
        if ("dy".equals(platform)) {
            final DouyinApi api = new DouyinApi();
            final String aid = authorId;
            return new FeedManager.Source() {
                private long cursor = 0;
                private boolean done = false;
                @Override public List<Item> rawBatch() throws Exception {
                    if (done) return new ArrayList<>();
                    DouyinApi.PostsResult r = api.posts(aid, cursor);
                    cursor = r.maxCursor;
                    if (!r.hasMore) done = true;
                    return r.items == null ? new ArrayList<Item>() : r.items;
                }
            };
        }
        if ("bv".equals(platform)) {                    // v4.4: B站 UP主 作品列表（/x/space/wbi/arc/search，游客可用）
            final com.sanhe.sv.net.BiliApi api = new com.sanhe.sv.net.BiliApi();
            String midStr = authorId.startsWith("bvmid:") ? authorId.substring(6) : authorId;
            final long mid;
            try { mid = Long.parseLong(midStr.trim()); } catch (Throwable t) { return emptySource(); }
            return new FeedManager.Source() {
                private int page = 0;
                private boolean done = false;
                @Override public List<Item> rawBatch() throws Exception {
                    if (done) return new ArrayList<>();
                    if (mid <= 0) { done = true; return new ArrayList<>(); }
                    List<Item> more = api.userWorks(mid, ++page);
                    if (more == null || more.isEmpty()) { done = true; return new ArrayList<>(); }
                    if (more.size() < 15) done = true;
                    final List<Item> chunk = new ArrayList<>(more);
                    java.util.concurrent.ExecutorService ex = java.util.concurrent.Executors.newFixedThreadPool(Math.min(6, Math.max(1, chunk.size())));
                    List<java.util.concurrent.Future<Boolean>> fs = new ArrayList<>();
                    for (final Item c : chunk) fs.add(ex.submit(new java.util.concurrent.Callable<Boolean>() {
                        @Override public Boolean call() { return com.sanhe.sv.net.BiliApi.resolvePlay(c); }
                    }));
                    ex.shutdown();
                    List<Item> out = new ArrayList<>();
                    for (int i = 0; i < chunk.size(); i++) {
                        try { if (Boolean.TRUE.equals(fs.get(i).get(12, java.util.concurrent.TimeUnit.SECONDS))) out.add(chunk.get(i)); }
                        catch (Throwable ignored) {}
                    }
                    return out;
                }
            };
        }
        final KsApi api = new KsApi();
        final String uid = authorId;
        return new FeedManager.Source() {
            private String pcursor = "";
            private boolean done = false;
            @Override public List<Item> rawBatch() throws Exception {
                if (done) return new ArrayList<>();
                KsApi.PostsResult r = api.posts(uid, pcursor);
                pcursor = r.pcursor == null ? "" : r.pcursor;
                if (!r.hasMore) done = true;
                return r.items == null ? new ArrayList<Item>() : r.items;
            }
        };
    }

    private static FeedManager.Source emptySource() {
        return new FeedManager.Source() { @Override public List<Item> rawBatch() { return new ArrayList<>(); } };
    }

    @Override public void openMy() { finish(); }

    @Override public void onOrientationHint(boolean landscape) {
        wantLandscape = landscape;
        if (topBar != null) topBar.setVisibility(landscape ? View.GONE : View.VISIBLE);   // v2.5: landscape stays clean
        Orientation.apply(this, landscape);
    }

    @Override public void onUserInteraction() {
        super.onUserInteraction();
        Awake.onUserInteraction(this);
    }

    @Override protected void onResume() {
        super.onResume();
        Awake.onResume(this);
        if (page != null && !firstShow) page.onShow();
        firstShow = false;
        Orientation.apply(this, wantLandscape);
        if (rotateObserver == null) {
            rotateObserver = new ContentObserver(new Handler(Looper.getMainLooper())) {
                @Override public void onChange(boolean selfChange) { Orientation.apply(AuthorActivity.this, wantLandscape); }
            };
        }
        try {
            getContentResolver().registerContentObserver(
                    Settings.System.getUriFor(Settings.System.ACCELEROMETER_ROTATION), false, rotateObserver);
        } catch (Throwable ignored) {}
    }

    @Override protected void onPause() {
        super.onPause();
        Awake.onPause(this);
        if (page != null) page.onHide();
        if (rotateObserver != null) {
            try { getContentResolver().unregisterContentObserver(rotateObserver); } catch (Throwable ignored) {}
        }
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        if (page != null) page.destroy();
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != 41) return;
        boolean granted = grantResults != null && grantResults.length > 0 && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED;
        if (page != null) page.onStoragePermissionResult(granted);
    }
}
