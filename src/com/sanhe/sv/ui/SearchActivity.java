package com.sanhe.sv.ui;

import android.app.Activity;
import android.content.pm.ActivityInfo;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.sanhe.sv.R;
import com.sanhe.sv.feed.FeedManager;
import com.sanhe.sv.model.Item;
import com.sanhe.sv.net.DouyinApi;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * v2.7: Douyin keyword search page (the magnifier at the top-right of 小抖).
 *
 * Results come from the very same web endpoint as the home feed
 * (/aweme/v1/web/general/search/single/) and are shown in a normal FeedPage, so swiping,
 * 很赞 / 垃圾 / 我的 / 下载 all behave like the recommendation stream.
 * As a guest Douyin currently answers status 2483 (login required); that answer is shown
 * as it is — no made-up results.
 */
public class SearchActivity extends Activity implements FeedPage.Host {
    /** v3.2: which platform to search — "dy" (抖音) / "bv" (B站); v4.0: 快手 removed. */
    public static final String EXTRA_PLATFORM = "platform";
    private String platform = "dy";
    private FrameLayout root;
    private FeedPage page;
    private EditText input;
    private boolean wantLandscape = false;
    private LinearLayout topBar;
    // v3.3: B站 search shows a result list first (cover + title + UP主 + 播放/弹幕/时长); tapping a row opens the player
    private BvSearchList bvList;
    // v5.9: 抖音搜索也先出结果列表（沿用博主作品列表的两列卡片：封面 + 标题 + 作者 + 点赞数），点某条才进播放
    private WorksList dyList;
    private String dyKeyword = "";
    private boolean dyAttached = false;
    private int dyGen = 0;
    private boolean dyLoading = false, dyDone = false;
    private String dyError = null;
    private long dyCursor = 0;               // paging state of the list (loader thread -> UI thread)
    private String dySearchId = "";
    private String bvKeyword = "";
    private boolean bvAttached = false;      // list currently in the root (vs. a FeedPage playing on top of it)
    private int bvGen = 0;
    // v4.0: B站搜索「搜视频 / 搜用户」切换 + UP主作品列表
    private long bvUserMid = 0;              // >0 while viewing one UP主's videos
    private String bvUserName = "";                   // v4.0: bumped on every new search so late answers for the old keyword are dropped
    // v3.3: bottom-centre icon of the current platform (B站 blue TV / 抖音 / 快手); tap = back to list (bv) or close the player
    private ImageView bottomIcon;
    private int insetTop = 0, insetBottom = 0, insetLeft = 0, insetRight = 0;
    // v4.4: floating platform icon metrics (dp) — the playing clip's title box is lifted above the icon
    private static final int BOTTOM_ICON_DP = 48, BOTTOM_ICON_GAP_DP = 22, TITLE_ICON_AIR_DP = 10;
    // v4.9: slide transition between the search list and the player (list -> player: in from the right; back: out to the right)
    private static final int SLIDE_MS = 270;
    private static final float PARALLAX = 0.22f;
    private boolean closing = false;

    private int dp(float v) { return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        Window w = getWindow();
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(0x33000000);
        w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        String pf = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_PLATFORM);
        if ("bv".equals(pf) || "dy".equals(pf)) platform = pf;   // v4.0: 快手 search removed (slider captcha)
        // v5.5: 抖音搜索只在登录检测通过时可用（主页放大镜也只在通过时出现）；没通过直接退回并提示重新登录
        if ("dy".equals(platform) && !com.sanhe.sv.auth.DyLogin.isReady(this)) {
            android.widget.Toast.makeText(this, "抖音登录已失效，请回设置页重新登录抖音", android.widget.Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        // floating header: big back arrow + keyword box + 搜索
        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(4), dp(4), dp(6), dp(4));
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setColor(0x66000000);
        bg.setCornerRadius(dp(22));
        topBar.setBackground(bg);

        // v5.9: same back arrow as the author works page — chevron only (no text / glyph), sized to the
        // bar's text height (15sp, same as the keyword box and 搜索) and centred on the bar's CENTER_VERTICAL
        // axis; the 44dp square stays as the touch target.
        int iconPx = Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 15f, getResources().getDisplayMetrics()));
        int touchPx = dp(44);
        int iconPad = Math.max(0, (touchPx - iconPx) / 2);
        ImageView back = new ImageView(this);
        back.setImageResource(com.sanhe.sv.R.drawable.ic_back_chevron);
        back.setScaleType(ImageView.ScaleType.FIT_CENTER);
        back.setPadding(iconPad, iconPad, iconPad, iconPad);
        back.setContentDescription("返回");
        back.setClickable(true);
        back.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { finishSlide(); } });
        LinearLayout.LayoutParams blp0 = new LinearLayout.LayoutParams(touchPx, touchPx);
        blp0.gravity = Gravity.CENTER_VERTICAL;
        topBar.addView(back, blp0);

        input = new EditText(this);
        input.setHint("bv".equals(platform) ? "搜索B站视频" : "搜索抖音视频");
        input.setHintTextColor(0x99FFFFFF);
        input.setTextColor(Color.WHITE);
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        input.setSingleLine(true);
        input.setGravity(Gravity.CENTER_VERTICAL);
        input.setIncludeFontPadding(false);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setBackground(null);
        input.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        input.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int actionId, android.view.KeyEvent ev) {
                doSearch();
                return true;
            }
        });
        // v7.7: 单击文字只把光标落在手指处、长按才选择/全选 —— 去掉 v6.2 的「一点就全选」；
        // 这里只负责弹出软键盘，不再动光标/选区（系统 EditText 默认行为）。
        input.setOnFocusChangeListener(new View.OnFocusChangeListener() { @Override public void onFocusChange(View v, boolean hasFocus) {
            if (hasFocus) v.post(new Runnable() { @Override public void run() { showImeOnly(); } });
        } });
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(0, dp(44), 1f);
        ilp.gravity = Gravity.CENTER_VERTICAL;
        topBar.addView(input, ilp);

        TextView go = new TextView(this);
        go.setText("搜索");
        go.setTextColor(Color.WHITE);
        go.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        go.setGravity(Gravity.CENTER);
        go.setIncludeFontPadding(false);
        go.setPadding(dp(16), 0, dp(16), 0);
        go.setClickable(true);
        GradientDrawable gbg = new GradientDrawable();
        gbg.setShape(GradientDrawable.RECTANGLE);
        gbg.setColor(0x33FFFFFF);
        gbg.setCornerRadius(dp(16));
        go.setBackground(gbg);
        go.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { doSearch(); } });
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(38));
        glp.gravity = Gravity.CENTER_VERTICAL;
        topBar.addView(go, glp);

        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        blp.gravity = Gravity.TOP | Gravity.START;
        blp.leftMargin = dp(10);
        blp.rightMargin = dp(10);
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
                if (page != null) { page.setInsets(t, b, l, r); applyTitleLift(page); }
                if (bvList != null) {
                    bvList.setHeaderTopPad(t + dp(62));
                    bvList.setListBottomPad(b + dp(76));
                }
                if (dyList != null) dyList.setTopInset(t);
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) topBar.getLayoutParams();
                lp.topMargin = t + dp(8);
                lp.leftMargin = l + dp(10);
                lp.rightMargin = r + dp(10);
                topBar.setLayoutParams(lp);
                return in;
            }
        });

        // v3.3 bottom-centre platform icon
        bottomIcon = new ImageView(this);
        bottomIcon.setImageResource("bv".equals(platform) ? R.drawable.ic_tab_bilibili : R.drawable.ic_tab_douyin);
        bottomIcon.setContentDescription("bv".equals(platform) ? "B站" : "抖音");
        bottomIcon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        bottomIcon.setClickable(true);
        bottomIcon.setVisibility(View.GONE);
        FrameLayout.LayoutParams bilp = new FrameLayout.LayoutParams(dp(BOTTOM_ICON_DP), dp(BOTTOM_ICON_DP));
        bilp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        bilp.bottomMargin = dp(BOTTOM_ICON_GAP_DP);
        bottomIcon.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { onBottomIconClick(); } });
        root.addView(bottomIcon, bilp);

        if ("bv".equals(platform)) {
            bvList = new BvSearchList(this, new BvSearchList.Listener() {
                @Override public void onOpen(Item card) { openBvCard(card); }
                @Override public void onNeedMore() { bvLoadNext(); }
                @Override public void onRetry() { bvLoadNext(); }
                @Override public void onListChanged() { refreshChrome(); }
                @Override public void onModeChanged(int mode) {
                    // 切换 tab：清掉旧结果，用同一个关键词按新类型重新搜
                    bvGen++;
                    bvUserMid = 0;
                    bvList.reset();
                    refreshChrome();
                    if (!bvKeyword.isEmpty()) bvLoadNext();
                }
                @Override public void onOpenUser(com.sanhe.sv.model.BiliUser u) {
                    if (u == null || bvList == null) return;
                    bvGen++;
                    bvUserMid = u.mid;
                    bvUserName = u.name == null ? "" : u.name;
                    bvList.setUserWorks(u);
                    refreshChrome();
                    bvLoadNext();
                }
                @Override public void onUserBack() { userWorksBack(); }
            });
            bvList.setVisibility(View.GONE);
            root.addView(bvList, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            bvAttached = true;
            // v4.0: the result list is added last, which would paint over the floating search bar
            // and the bottom icon -> keep those two on top so the search box stays visible
            root.bringChildToFront(bottomIcon);
            root.bringChildToFront(topBar);
        }
        if ("dy".equals(platform)) {
            dyList = new WorksList(this, "dy", new WorksList.Listener() {
                @Override public void onOpen(Item it) { openDyCard(it); }
                @Override public void onNeedMore() { dyLoadMore(); }
                @Override public void onRetry() { dyLoadMore(); }
            });
            dyList.showMeta = true;
            dyList.loadingHint = "正在搜索…";
            dyList.doneHint = "没有搜到相关视频";
            dyList.setVisibility(View.GONE);
            root.addView(dyList, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            dyAttached = true;
            root.bringChildToFront(bottomIcon);
            root.bringChildToFront(topBar);
        }

        setContentView(root);
        overridePendingTransition(R.anim.slide_in_right, R.anim.parallax_out);   // v5.9: same transition as the author works page
    }

    /** v5.9: leave the search page with the shared slide-out transition (matches the works list page). */
    private void finishSlide() {
        finish();
        overridePendingTransition(R.anim.parallax_in, R.anim.slide_out_right);   // v7.7: 参数顺序修正（本页向右滑出，下面的页面回位）
    }

    /**
     * v4.4: the playing clip's title box normally sits 26dp above the bottom inset; in the search player
     * the floating platform icon (bottom gap 22dp + 48dp tall) sits in the same spot and covered the title.
     * Lift the title box so its bottom edge ends TITLE_ICON_AIR_DP above the icon's top edge.
     */
    private void applyTitleLift(FeedPage p) {
        if (p == null) return;
        int iconTop = dp(BOTTOM_ICON_GAP_DP) + dp(BOTTOM_ICON_DP);      // measured from the bottom of the window
        int lift = iconTop + dp(TITLE_ICON_AIR_DP) - insetBottom - dp(26);
        p.setTitleLift(Math.max(dp(6), lift));
    }

    /**
     * v4.4: system back / back gesture steps back one level inside the search flow instead of leaving it:
     * playing -> the result list (B站) or the search box (抖音), both with keyword / tab / results / scroll kept;
     * one UP主's works -> the user-search results it came from.
     */
    @Override public void onBackPressed() {
        if (page != null) {
            closePage();
            return;
        }
        if (bvList != null && bvList.isWorksView()) {
            userWorksBack();
            return;
        }
        finishSlide();                                   // v5.9: slide out like closing the works list
    }

    // ---------------- v4.9: list <-> player slide animation ----------------
    private int stageW() {
        int w = root == null ? 0 : root.getWidth();
        return w > 0 ? w : getResources().getDisplayMetrics().widthPixels;
    }

    /** The screen sitting behind the player: the B站 result list, or (抖音) the search box. */
    private View behindView() {
        if (bvList != null) return bvList;
        if (dyList != null) return dyList;                 // v5.9: 抖音搜索列表也作为滑入/滑出的底层
        return topBar;
    }

    private boolean isList(View v) { return v != null && (v == bvList || v == dyList); }   // v5.9

    /** v4.9: the new player page comes in from the right edge (right -> left) while what is behind drifts a little left. */
    private void slideIn(final FeedPage p) {
        final int w = stageW();
        final View behind = behindView();
        p.animate().cancel();
        p.setTranslationX(w);
        p.setAlpha(1f);
        if (behind != null) {
            behind.animate().cancel();
            behind.setTranslationX(0f);
            behind.animate().translationX(-w * PARALLAX).setDuration(SLIDE_MS)
                  .setInterpolator(new android.view.animation.DecelerateInterpolator(1.6f)).start();
        }
        p.animate().translationX(0f).setDuration(SLIDE_MS)
                .setInterpolator(new android.view.animation.DecelerateInterpolator(1.6f))
                .withEndAction(new Runnable() { @Override public void run() {
                    if (page != p) return;
                    if (behind != null) {
                        behind.animate().cancel();
                        behind.setTranslationX(0f);
                        if (isList(behind)) behind.setVisibility(View.GONE);   // the list hides only once the player fully covers it
                    }
                    p.setTranslationX(0f);
                }}).start();
    }

    /** v4.9: the player slides out to the right (left -> right) and uncovers the list / search box underneath. */
    private void slideOut(final FeedPage p, final Runnable done) {
        if (closing) return;
        closing = true;
        final int w = stageW();
        final View behind = behindView();
        if (behind != null) {
            if (isList(behind)) {
                behind.setVisibility(View.VISIBLE);       // revealed under the leaving page
                bvAttached = true;
                dyAttached = true;
            }
            behind.animate().cancel();
            behind.setTranslationX(-w * PARALLAX);
            behind.animate().translationX(0f).setDuration(SLIDE_MS)
                  .setInterpolator(new android.view.animation.DecelerateInterpolator(1.6f)).start();
        }
        p.animate().cancel();
        p.animate().translationX(w).setDuration(SLIDE_MS)
                .setInterpolator(new android.view.animation.AccelerateInterpolator(1.4f))
                .withEndAction(new Runnable() { @Override public void run() {
                    closing = false;
                    p.setTranslationX(0f);
                    if (behind != null) { behind.animate().cancel(); behind.setTranslationX(0f); }
                    if (done != null) done.run();
                }}).start();
    }

    /** v7.7: 只弹软键盘，不改光标/选区（单击定位光标，长按选择）。 */
    private void showImeOnly() {
        try {
            if (input == null) return;
            android.view.inputmethod.InputMethodManager im = (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (im != null) im.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
        } catch (Throwable ignored) {}
    }

    private void doSearch() {
        if (input == null) return;
        String kw = input.getText() == null ? "" : input.getText().toString().trim();
        if (kw.isEmpty()) {
            android.widget.Toast.makeText(this, "先输入要搜的词", android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        try { android.view.inputmethod.InputMethodManager im = (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE); im.hideSoftInputFromWindow(input.getWindowToken(), 0); } catch (Throwable ignored) {}
        if (page != null) {
            page.animate().cancel();
            root.removeView(page);
            page.destroy();
            page = null;
        }
        closing = false;
        final String keyword = kw;
        final String pf = platform;
        if ("bv".equals(pf)) {
            // v3.3: B站 -> result list first (cards show at once), playback starts only when a row is tapped
            // v4.0: a new search wipes the previous results / paging state first; the search box keeps the keyword
            bvGen++;
            bvKeyword = keyword;
            bvUserMid = 0;
            bvList.reset();
            bvList.setHeaderText(keyword);
            bvList.setVisibility(View.VISIBLE);
            bvAttached = true;
            refreshChrome();
            bvLoadNext();
            return;
        }
        if ("dy".equals(pf)) {                             // v5.9: 抖音 → 先出结果列表，点某条才进播放
            dyGen++;
            dyKeyword = keyword;
            dyCursor = 0;
            dySearchId = "";
            dyDone = false;
            dyLoading = false;
            dyError = null;
            dyList.reset();
            dyList.setVisibility(View.VISIBLE);
            dyAttached = true;
            refreshChrome();
            dyLoadMore();
            return;
        }
        // (v5.9: the old "Douyin search opens straight into playback" branch was removed — dy now uses the
        //  result-list flow above, same as B站)
    }

    /** v4.4: leave one UP主's works and show the user-search results again (scroll position kept). */
    private void userWorksBack() {
        if (bvList == null || bvUserMid == 0) return;
        bvGen++;
        bvUserMid = 0;
        bvList.showUsers(new ArrayList<>(bvList.users()), bvList.isDone(), bvList.page(), false);
        refreshChrome();
    }

    /** v3.3: the floating search bar shows whenever no player is open; the platform icon shows while playing or on the B站 list. */
    private void refreshChrome() {
        boolean listScreen = page == null && ((bvList != null && bvList.size() > 0) || (dyList != null && dyList.size() > 0));   // v5.9: dy list too
        if (topBar != null) {
            // v4.0: on the B站 result list the search box stays on screen (with the keyword still in it) so another search can be started at once
            boolean show = !wantLandscape && page == null;
            topBar.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show) { root.bringChildToFront(topBar); if (bottomIcon != null && bottomIcon.getVisibility() == View.VISIBLE) root.bringChildToFront(bottomIcon); }
        }
        if (bottomIcon != null) bottomIcon.setVisibility(!wantLandscape && (page != null || listScreen) ? View.VISIBLE : View.GONE);
    }

    // ---------------- v3.3: B站 result list ----------------
    private void bvLoadNext() {
        if (bvList == null || bvList.isLoading() || bvList.isDone()) return;
        final int pageNo = bvList.page() + 1;
        final String kw = bvKeyword;
        final int gen = bvGen;
        final int fmode = bvList.mode();
        final boolean works = bvList.isWorksView();
        final long mid = bvUserMid;
        bvList.setLoading(pageNo);
        new Thread(new Runnable() { @Override public void run() {
            try {
                final com.sanhe.sv.net.BiliApi api = new com.sanhe.sv.net.BiliApi();
                final List<Item> gotCards;
                final List<com.sanhe.sv.model.BiliUser> gotUsers;
                if (works) { gotCards = api.userWorks(mid, pageNo); gotUsers = null; }              // v4.0: 一个 UP主 的作品
                else if (fmode == BvSearchList.MODE_USER) { gotCards = null; gotUsers = api.searchUsers(kw, pageNo); }  // v4.0: 搜用户
                else { gotCards = api.searchCards(kw, pageNo); gotUsers = null; }
                runOnUiThread(new Runnable() { @Override public void run() {
                    if (bvList == null || gen != bvGen || !kw.equals(bvKeyword)) return;
                    if (gotUsers != null) bvList.addUsers(gotUsers);
                    else bvList.addCards(gotCards);
                }});
            } catch (final Throwable t) {
                com.sanhe.sv.diag.Diag.error("search-bv", "kw=" + kw + " " + t, t);   // v3.7: sherror/error_*.txt
                runOnUiThread(new Runnable() { @Override public void run() {
                    if (bvList == null || gen != bvGen || !kw.equals(bvKeyword)) return;
                    bvList.setError(FeedManager.friendly(t));
                }});
            }
        }}, "bv-search").start();
    }

    private void openBvCard(Item card) {
        if (bvList == null || card == null) return;
        List<Item> snapshot = new ArrayList<>(bvList.cards());
        // v5.0: bind the tapped row to its own bvid (not by list position / object identity alone), so the
        // player always resolves and shows exactly this card even if the list changed in the meantime.
        String tappedBv = card.id == null ? "" : card.id;
        int start = -1;
        for (int i = 0; i < snapshot.size(); i++) {
            Item c = snapshot.get(i);
            if (c != null && tappedBv.equals(c.id)) { start = i; break; }
        }
        if (start < 0) start = Math.max(0, snapshot.indexOf(card));
        com.sanhe.sv.diag.Diag.log("bvplay", "tap bvid=" + tappedBv + " start=" + start + " of " + snapshot.size()
                + (start < snapshot.size() && snapshot.get(start) != null && tappedBv.equals(snapshot.get(start).id) ? " ok" : " MISMATCH"));
        if (page != null) { page.animate().cancel(); root.removeView(page); page.destroy(); page = null; }
        closing = false;
        bvList.animate().cancel();
        bvList.setTranslationX(0f);
        FeedManager.Source src = new BvCardSource(tappedBv, bvKeyword, bvList.isWorksView() ? bvUserMid : 0, snapshot, start);
        page = new FeedPage(this, "bv", this, null, src, true, bvList.isWorksView()
                ? ("sr_bvu_" + bvUserMid) : ("sr_bv_" + Integer.toHexString(bvKeyword.hashCode())));
        root.addView(page, 0, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        root.bringChildToFront(page);             // v4.9: above the list so it slides IN OVER the list (bottom icon stays on top)
        if (bottomIcon != null) root.bringChildToFront(bottomIcon);
        page.setInsets(insetTop, insetBottom, insetLeft, insetRight);
        applyTitleLift(page);
        bvAttached = false;                       // v4.9: the list stays visible for now so the page slides in over it
        page.onShow();
        refreshChrome();                          // the player owns the full screen; the bottom icon goes back to the list
        slideIn(page);                            // v4.9: right -> left; the list hides when the page has fully covered it
    }

    private void closePage() {
        final FeedPage p = page;
        if (p == null) {
            if (bvList != null) { bvList.setVisibility(View.VISIBLE); bvAttached = true; }
            if (dyList != null) { dyList.setVisibility(View.VISIBLE); dyAttached = true; }
            refreshChrome();
            return;
        }
        if (closing) return;
        page = null;                              // no longer the current page: chrome switches back to the list right away
        p.onHide();
        refreshChrome();                          // search box / bottom icon follow the list state during the exit
        final boolean fadeTop = topBar != null && topBar.getVisibility() == View.VISIBLE;
        if (fadeTop) {
            // the search box fades in while the player slides away (instead of popping over it)
            topBar.animate().cancel();
            topBar.setAlpha(0f);
            topBar.animate().alpha(1f).setDuration(SLIDE_MS).start();
        }
        slideOut(p, new Runnable() { @Override public void run() {
            if (root != null) root.removeView(p);
            p.destroy();
            refreshChrome();
        }});
    }

    private void onBottomIconClick() {
        if (page != null) {
            // playing a search result -> back to the list (bv) / back to the search box (dy, ks)
            closePage();
        } else if (bvList != null) {
            bvList.scrollToTop();                 // on the list: jump back to the top
        } else if (dyList != null) {
            dyList.scrollToTop();
        }
    }

    /**
     * v3.3: feed source over B站 search-result cards. Each batch of 6 cards has its play url
     * resolved in parallel right when it is handed to the player (the list itself never waits for it).
     */
    private final class BvCardSource implements FeedManager.Source {
        private final String tappedBv;    // v5.0: the bvid the viewer tapped — the very first clip of this page must be it
        private final String kw;
        private final long worksMid;      // v4.0: >0 = paging one UP主's videos instead of a keyword search
        private final List<Item> known;
        private final com.sanhe.sv.net.BiliApi api = new com.sanhe.sv.net.BiliApi();
        private int cursor;
        private final int start0;
        private int nextPage = 1;
        private boolean exhausted = false;

        BvCardSource(String tappedBv, String kw, long worksMid, List<Item> known, int start) {
            this.tappedBv = tappedBv == null ? "" : tappedBv;
            this.kw = kw;
            this.worksMid = worksMid;
            this.known = known;
            this.cursor = start;
            this.start0 = start;
            this.nextPage = Math.max(1, known.size() / 20 + 1);
        }

        @Override public List<Item> rawBatch() throws Exception {
            List<Item> out = new ArrayList<>();
            int guard = 0;
            while (out.size() < 6 && guard++ < 8) {
                if (cursor >= known.size()) {
                    if (exhausted) break;
                    List<Item> more;
                    try { more = worksMid > 0 ? api.userWorks(worksMid, nextPage) : api.searchCards(kw, nextPage); }
                    catch (Exception e) { if (out.isEmpty() && known.isEmpty()) throw e; break; }
                    nextPage++;
                    if (more == null || more.isEmpty()) { exhausted = true; break; }
                    if (more.size() < 15) exhausted = true;
                    known.addAll(more);
                    continue;
                }
                final int from = cursor;
                final List<Item> chunk = new ArrayList<>();
                for (int i = cursor; i < known.size() && chunk.size() < 6 - out.size(); i++) chunk.add(known.get(i));
                cursor += chunk.size();
                java.util.concurrent.ExecutorService ex = java.util.concurrent.Executors.newFixedThreadPool(chunk.size());
                List<java.util.concurrent.Future<Boolean>> fs = new ArrayList<>();
                for (final Item c : chunk) fs.add(ex.submit(new java.util.concurrent.Callable<Boolean>() {
                    @Override public Boolean call() { return com.sanhe.sv.net.BiliApi.resolvePlay(c); }
                }));
                ex.shutdown();
                for (int i = 0; i < chunk.size(); i++) {
                    boolean ok = false;
                    try { ok = Boolean.TRUE.equals(fs.get(i).get(12, java.util.concurrent.TimeUnit.SECONDS)); }
                    catch (Throwable ignored) {}
                    // v5.0: the tapped clip is the head of the first batch. If its own link cannot be resolved,
                    // stop with an error (tap to retry the same bvid) instead of silently playing the next clip.
                    if (i == 0 && out.isEmpty() && from == start0 && (!ok || !tappedBv.isEmpty() && !tappedBv.equals(chunk.get(0).id))) {
                        cursor = from;
                        com.sanhe.sv.diag.Diag.log("bvplay", "tap bvid=" + tappedBv + " resolve failed, stay on it");
                        throw new Exception("B站搜索解析失败，点这里重试");
                    }
                    if (!ok) continue;
                    Item c = chunk.get(i);
                    if (c == null || c.playUrl == null || c.playUrl.isEmpty()) continue;
                    if (i == 0 && from == start0 && !tappedBv.isEmpty()) {
                        com.sanhe.sv.diag.Diag.log("bvplay", "first clip bvid=" + c.id + " url=" + shortUrlSafe(c.playUrl));
                    }
                    out.add(c);
                }
            }
            return out;
        }
    }

    // ---------------- v5.9: 抖音搜索结果列表 ----------------
    private void dyLoadMore() {
        if (dyList == null || dyLoading || dyDone) return;
        final String kw = dyKeyword;
        final int gen = dyGen;
        final int off = (int) dyCursor;
        final String sid = dySearchId;
        dyLoading = true;
        dyError = null;
        dyList.setState(true, false, null);
        new Thread(new Runnable() { @Override public void run() {
            List<Item> got = null;
            String err = null;
            boolean login = false;
            long nc = 0; String ns = ""; boolean more = false; int status = 0;
            try {
                DouyinApi api = new DouyinApi();
                DouyinApi.SearchResult r = api.search(kw, off, sid);
                // v7.7: a refused search (need_login / verify_check / empty) is shown as a message inside the
                // result list instead of a toast + leaving the page, so the keyword can be edited and retried.
                if (r.loginRequired) { login = true; status = r.statusCode; err = (r.message != null && !r.message.isEmpty()) ? r.message : "抖音搜索需要登录：请到 我的 → Cookie 登录抖音后再搜"; }
                else if (r.verifyRequired) { err = (r.message != null && !r.message.isEmpty()) ? r.message : "抖音搜索暂时被要求验证，过一会儿再试"; }
                else if (r.message != null && !r.message.isEmpty()) err = r.message;
                else { got = r.items; nc = r.cursor; ns = r.searchId == null ? "" : r.searchId; more = r.hasMore; }
            } catch (Throwable t) { err = FeedManager.friendly(t); }
            final List<Item> fGot = got;
            final String fErr = err;
            final boolean fLogin = login;
            final long fNc = nc; final String fNs = ns; final boolean fMore = more;
            runOnUiThread(new Runnable() { @Override public void run() {
                if (dyList == null || gen != dyGen || !kw.equals(dyKeyword)) return;
                dyLoading = false;
                if (fLogin) {
                    // v7.7: remember the probe failure (so the magnifier re-checks later) but stay here and show
                    // the reason in the list — no toast, no automatic slide back.
                    com.sanhe.sv.auth.DyLogin.markFailed(SearchActivity.this);
                    if (dyList.size() == 0) dyDone = true;          // stop auto-paging; the search box stays usable
                    dyError = fErr;
                    dyList.setState(false, dyList.size() > 0, fErr);
                    return;
                }
                if (fErr != null) {
                    dyError = fErr;
                    dyList.setState(false, false, fErr);
                    if (dyList.size() == 0) dyDone = false;
                    return;
                }
                dyCursor = fNc;
                dySearchId = fNs;
                if (!fMore) dyDone = true;
                dyList.addItems(fGot);
                if (fGot == null || fGot.isEmpty()) { dyDone = true; dyList.setState(false, true, null); return; }
                dyList.setState(false, dyDone, null);
            }});
        }}, "dy-search").start();
    }

    /** v5.9: tap a Douyin search result → play from there; swipe continues through the rest of the results. */
    private void openDyCard(Item card) {
        if (dyList == null || card == null) return;
        final List<Item> snapshot = new ArrayList<>(dyList.items());
        String tappedId = card.id == null ? "" : card.id;
        int start = -1;
        for (int i = 0; i < snapshot.size(); i++) {
            Item c = snapshot.get(i);
            if (c != null && tappedId.equals(c.id)) { start = i; break; }
        }
        if (start < 0) start = Math.max(0, snapshot.indexOf(card));
        if (page != null) { page.animate().cancel(); root.removeView(page); page.destroy(); page = null; }
        closing = false;
        dyList.animate().cancel();
        dyList.setTranslationX(0f);
        FeedManager.Source src = new DySearchSource(Collections.synchronizedList(new ArrayList<Item>(snapshot)), start, dyKeyword, dyCursor, dySearchId);
        page = new FeedPage(this, "dy", this, null, src, true, "sr_dy_" + Integer.toHexString(dyKeyword.hashCode()));
        root.addView(page, 0, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        root.bringChildToFront(page);
        if (bottomIcon != null) root.bringChildToFront(bottomIcon);
        page.setInsets(insetTop, insetBottom, insetLeft, insetRight);
        applyTitleLift(page);
        dyAttached = false;                       // the list stays visible for now so the page slides in over it
        page.onShow();
        refreshChrome();
        slideIn(page);
    }

    /** v5.9: feed over the Douyin search results — the tapped row first, then further pages of the same search. */
    private final class DySearchSource implements FeedManager.Source {
        private final List<Item> known;
        private final String kw;
        private int cursor;
        private int pageOff;
        private String sid;
        private boolean exhausted = false;

        DySearchSource(List<Item> known, int start, String kw, long pageOff, String sid) {
            this.known = known;
            this.cursor = Math.max(0, start);
            this.kw = kw == null ? "" : kw;
            this.pageOff = (int) pageOff;
            this.sid = sid == null ? "" : sid;
        }

        @Override public List<Item> rawBatch() throws Exception {
            List<Item> out = new ArrayList<>();
            int guard = 0;
            while (out.size() < 6 && guard++ < 10) {
                if (cursor >= known.size()) {
                    if (exhausted) break;
                    DouyinApi api = new DouyinApi();
                    DouyinApi.SearchResult r;
                    try { r = api.search(kw, pageOff, sid); }
                    catch (Exception e) { if (out.isEmpty()) throw e; break; }
                    if (r.loginRequired) throw new Exception((r.message != null && !r.message.isEmpty()) ? r.message : "抖音搜索需要登录：请到 我的 → Cookie 登录抖音后再搜");
                    if (r.message != null && !r.message.isEmpty()) { if (out.isEmpty()) throw new Exception(r.message); break; }
                    pageOff = (int) r.cursor;
                    if (r.searchId != null && !r.searchId.isEmpty()) sid = r.searchId;
                    if (!r.hasMore) exhausted = true;
                    if (r.items == null || r.items.isEmpty()) continue;
                    known.addAll(r.items);
                    continue;
                }
                Item c = known.get(cursor);
                cursor++;
                if (c == null) continue;
                if (c.playUrl == null || c.playUrl.isEmpty()) continue;
                out.add(c);
            }
            return out;
        }
    }

    private static String shortUrlSafe(String u) {
        if (u == null) return "";
        int q = u.indexOf('?');
        String s = q > 0 ? u.substring(0, q) : u;
        return s.length() > 90 ? s.substring(0, 90) + "…" : s;
    }

    @Override public void openMy() { closePage(); }

    @Override public void onOrientationHint(boolean landscape) {
        wantLandscape = landscape;
        refreshChrome();
        Orientation.apply(this, landscape);
    }

    @Override public void onUserInteraction() { super.onUserInteraction(); Awake.onUserInteraction(this); }

    @Override protected void onResume() {
        super.onResume();
        Awake.onResume(this);
        if (page != null) page.onShow();
        Orientation.apply(this, wantLandscape);
        refreshChrome();
    }

    @Override protected void onPause() {
        super.onPause();
        Awake.onPause(this);
        if (page != null) page.onHide();
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        if (page != null) { page.destroy(); page = null; }
    }
}
