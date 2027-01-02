package com.sanhe.sv.ui;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.sanhe.sv.R;
import com.sanhe.sv.data.Store;

/** Two vertical swipe feeds (抖音 / 快手); the only platform switcher is the icon pair at the lower left (v2.3: top tab strip removed). */
public class MainActivity extends Activity implements FeedPage.Host {
    // v4.8: fourth tab 小红 (小红书)
    // v6.2: 微博（小博）+ X（小X）接入底栏；小红书由 Cookies.SHOW_XHS 开关控制，默认隐藏
    private static final String[] PLATFORMS = com.sanhe.sv.auth.Cookies.SHOW_XHS
            ? new String[]{"dy", "ks", "bv", "xhs", "tx", "wb", "xg4k", "eikus"} : new String[]{"dy", "ks", "bv", "tx", "wb", "xg4k", "eikus"};   // v16.9: 加入腾讯视频源（第5个），小红书第4个
    private static final String[] LABELS = com.sanhe.sv.auth.Cookies.SHOW_XHS
            ? new String[]{"小抖", "小快", "小B", "小红", "小腾", "小博", "片库", "Eikus"} : new String[]{"小抖", "小快", "小B", "小腾", "小博", "片库", "Eikus"};
    private static final int TAB_COUNT = PLATFORMS.length;
    // v6.3: 底部图标行的显示顺序（只影响图标排列，不影响 PLATFORMS 下标 / 默认 tab / 各平台逻辑）
    // 用户要求：把「抖音」图标和「B站」图标的位置对调，其余图标不动 -> 显示顺序 bv, ks, dy, wb, x(, xhs)
    private static final int[] ORDER = buildOrder();
    private static int[] buildOrder() {
        int n = PLATFORMS.length;
        int[] o = new int[n];
        for (int i = 0; i < n; i++) o[i] = i;
        int a = -1, b = -1;
        for (int i = 0; i < n; i++) {
            if ("dy".equals(PLATFORMS[i])) a = i;
            if ("bv".equals(PLATFORMS[i])) b = i;
        }
        if (a >= 0 && b >= 0) { int t = o[a]; o[a] = o[b]; o[b] = t; }   // swap 抖音 <-> B站
        return o;
    }

    private final FeedPage[] pages = new FeedPage[TAB_COUNT];
    private FrameLayout bottomIcons;
    private LinearLayout xhsDebug;   // v9.7: 小红书调试按钮行       // v6.9: 底栏 = 当前源一个居中图标 + 左侧「视频源」菜单按钮
    private TextView srcBtn;               // v6.9: 「视频源」按钮
    private WeatherView weatherView;   // v1.32: 天气全屏覆盖层
    private FrameLayout srcOverlay;        // v7.1: 视频源小面板（直接叠在 rootView 上，不弹整屏 Dialog）
    private View srcPanel;
    private View srcScrim;
    private boolean srcMenuOpen = false;
    private final ImageView[] iconViews = new ImageView[TAB_COUNT];
    private final ImageView[] ringViews = new ImageView[TAB_COUNT];   // v3.5: highlight ring sits behind / outside the selected icon
    // v2.5 smooth switcher state: the two icons keep fixed slots (抖音 left, 快手 right) and the
    // selected one is translated to the centre slot; everything (position, alpha, scale, ring) is
    // driven by one animator so both icons glide together instead of jumping.
    private final float[] iconTx = new float[TAB_COUNT];
    private final float[] iconAlpha = new float[TAB_COUNT];
    private final float[] iconScale = new float[TAB_COUNT];
    private final float[] iconRingA = new float[TAB_COUNT];
    private final GradientDrawable[] iconRings = new GradientDrawable[TAB_COUNT];
    private android.animation.ValueAnimator iconAnim;
    private static final long ICON_ANIM_MS = 280;
    private static final float ICON_IDLE_ALPHA = 0.5f;
    private static final float ICON_IDLE_SCALE = 1f;     // v3.5: all three icons keep the same square size (no shrink on the side slots)
    private static final float ICON_SEL_SCALE = 1.28f;   // v6.5: 选中的平台图标放大显示（未选中的保持 1.0）
    private static final int ICON_DP = 46;
    // v6.6: 6 个 tab（小红书恢复）时收紧格子与两侧留白：6*52=312dp，360dp 宽的屏也放得下不缩小
    private static final int CELL_DP = ICON_DP + (TAB_COUNT >= 6 ? 6 : 20);   // icon slot: icon (46dp) + side margins
    private static final int BAR_W_DP = CELL_DP * (TAB_COUNT > 6 ? TAB_COUNT - 1 : TAB_COUNT);   // v8.6: 底栏 = 一排全部源图标（6 格 x 52dp = 312dp），居中
    private static final int BAR_RESERVE_DP = TAB_COUNT >= 6 ? 16 : 140;      // side columns reserve
    private static final int RING_EXPAND_DP = 4;          // v3.5: selected highlight ring is drawn 4dp OUTSIDE the 46dp icon square
    private static final int RING_DP = ICON_DP + RING_EXPAND_DP * 2;
    private static final int BAR_VPAD_DP = 8;             // v3.5: equal air above / below the icons inside the bar frame
    private static final int BAR_H_DP = 72;              // v6.5: 条高按「选中的放大图标(46*1.28≈59dp)+圆环(54*1.28≈69dp)」留量，避免被裁掉
    private static final int ICON_BOTTOM_GAP_DP = 8;    // v3.7: bar frame sits close to the home indicator (~half a character of air)
    private static final int ICON_RESERVE_DP = BAR_H_DP + ICON_BOTTOM_GAP_DP;
    // v4.2: the v4.0 experiment (frames stretched down to the very bottom edge, ignoring the nav-bar inset)
    // hid the left-column icons behind the home bar and pushed the bottom frame of all three columns out of
    // sight, so it is switched off again: all three frames end ICON_BOTTOM_GAP_DP above the home bar,
    // aligned on one line (left column / centre tab bar / right column share the same bottom edge).
    private static final boolean FRAMES_TO_BOTTOM = false;   // v3.5: space reserved above the bottom inset (= top edge of the bar frame)
    private FrameLayout host;
    private ImageView searchBtn;
    private TextView wbCatBtn;
    private ImageView clearBtn;
    private LinearLayout clearCell;
    private ImageView xgBarIcon;                 // 底栏左侧固定的星光图标（与右侧当前源图标并排）
    private boolean clearScreen = false;   // v12.1: 微博分类按钮（左上角）
    private FrameLayout rootView;
    // v3.4 launch screen over the feed until the first clip is actually ready
    private SplashView splash;
    private boolean splashDismissed = false, splashSlow = false;
    private boolean splashGone = false;       // v4.6: the launch screen has finished sliding out (cold-start clipboard read waits for this)
    private String splashErrShown = "";
    private long splashStartUptime = 0;
    private SpinnerView tabSpinner;
    private PauseBadge tabPaused;
    private Store store;
    private int cur = 0;
    private int topInset = 0, bottomInset = 0, leftInset = 0, rightInset = 0;
    private boolean firstShow = true;
    private boolean wantLandscape = false;   // current clip is a landscape video
    private boolean sideways = false;        // v2.5: window is currently wider than tall -> hide the bottom platform icons
    private ContentObserver rotateObserver;

    private int dp(float v) { return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        com.sanhe.sv.diag.Diag.log("Main", "MainActivity.onCreate");
        com.sanhe.sv.diag.Diag.boot("MainActivity.onCreate");
        // v17.1: 启动就把版本和生效的源列表写进日志，出包与源码对不上时一眼能看出
        try {
            String ver = "";
            try { ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName
                    + "/" + getPackageManager().getPackageInfo(getPackageName(), 0).versionCode; } catch (Throwable ignored) {}
            com.sanhe.sv.diag.Diag.log("Main", "boot ver=" + ver + " sources=" + java.util.Arrays.toString(PLATFORMS)
                    + " labels=" + java.util.Arrays.toString(LABELS) + " order=" + java.util.Arrays.toString(ORDER));
        } catch (Throwable ignored) {}
        store = Store.get(this);
        // starts upright like before; a landscape clip may unlock sensor rotation later (see Orientation)
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        Window w = getWindow();
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(0x33000000);
        w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);

        FrameLayout root = new FrameLayout(this);
        this.rootView = root;
        root.setBackgroundColor(Color.BLACK);

        host = new FrameLayout(this);
        root.addView(host, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // v2.5 platform switcher: only the official app icons (抖音 / 快手). The selected icon sits
        // in the centre slot; the other one moves to its side (抖音 selected -> 快手 on the right,
        // 快手 selected -> 抖音 on the left), sliding smoothly when switching.
        bottomIcons = new FrameLayout(this);
        bottomIcons.setClipChildren(false);   // v6.8: the selected 1.28x icon / ring in the outermost cells must not be clipped
        bottomIcons.setClipToPadding(false);
        // v7.2: 「视频源」按钮 + 当前源图标 看作一个整体：横向 LinearLayout 在底栏（=屏幕）水平居中，
        //       中间固定 6dp 间距；图标相关视图全部放进 72dp 的 iconSlot 里（位置仍相对整体居中）
        LinearLayout centerGroup = new LinearLayout(this);
        centerGroup.setOrientation(LinearLayout.HORIZONTAL);
        centerGroup.setGravity(Gravity.CENTER_VERTICAL);
        centerGroup.setClipChildren(false);          // v8.5: 左右两格的图标要滑出 72dp 的 iconSlot
        centerGroup.setClipToPadding(false);
        FrameLayout iconSlot = new FrameLayout(this);
        iconSlot.setClipChildren(false);
        iconSlot.setClipToPadding(false);
        // v8.2: 底栏只留居中的当前源图标，去掉外面的白细框
        final int[] iconRes = com.sanhe.sv.auth.Cookies.SHOW_XHS
                ? new int[]{R.drawable.ic_tab_douyin, R.drawable.ic_tab_kuaishou, R.drawable.ic_tab_bilibili, R.drawable.ic_tab_xiaohongshu, R.drawable.ic_tab_tencent, R.drawable.ic_tab_weibo, R.drawable.ic_tab_pianku, R.drawable.ic_eikus}
                : new int[]{R.drawable.ic_tab_douyin, R.drawable.ic_tab_kuaishou, R.drawable.ic_tab_bilibili, R.drawable.ic_tab_tencent, R.drawable.ic_tab_weibo, R.drawable.ic_tab_pianku, R.drawable.ic_eikus};
        // v3.5: three identical 46dp squares on one baseline (vertically centred in the 58dp bar), the
        // selected one gets a white ring drawn 4dp outside its square (same square size, never scaled).
        // v8.2: 底栏只留图标，白圈也去掉（ringViews / iconRings 全为 null）
        for (int i = 0; i < TAB_COUNT; i++) { ringViews[i] = null; iconRings[i] = null; }
        for (int i = 0; i < TAB_COUNT; i++) {
            final int idx = i;
            ImageView iv = new ImageView(this);
            iv.setImageResource(iconRes[i]);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            iv.setPadding(0, 0, 0, 0);
            iv.setContentDescription(LABELS[i]);
            iv.setClickable(true);
            // v8.8: 底栏只留抖音图标，点它打开文件夹面板选源；其余源图标收进面板（底栏隐藏）
            iv.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
                if (idx == cur) { showSourceMenu(); return; }   // v9.2: 点底栏当前源图标打开文件夹
                if (idx != cur) {
                    try { com.sanhe.sv.diag.Diag.log("Main", "tabIcon -> " + LABELS[idx]); } catch (Throwable ignored) {}
                    select(idx);
                }
            } });
            // v5.6: 在底部平台图标上上滑 / 下滑也能切视频（短按仍旧是切换平台）
            iv.setOnTouchListener(new SwipeForward(host, android.view.ViewConfiguration.get(this).getScaledTouchSlop(), new SwipeForward.Target() {
                @Override public void onSwipeForward(android.view.MotionEvent e) {
                    FeedPage p = pages[cur];
                    if (p != null && p.getVisibility() == View.VISIBLE) p.onSwipeForward(e);
                }
            }));
            // v8.8: 底栏只显示抖音图标（居中），其余源图标隐藏、收进点击抖音弹出的文件夹面板
            if (i != 0) iv.setVisibility(View.GONE);
            FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(dp(ICON_DP), dp(ICON_DP), Gravity.START | Gravity.CENTER_VERTICAL);
            ilp.leftMargin = dp(CELL_DP * slotOf(i) + (CELL_DP - ICON_DP) / 2f);
            iconSlot.addView(iv, ilp);
            iconViews[i] = iv;
        }
        // opening state (no animation): selected icon centred and bright, the others dimmed on either side
        cur = 0;
        for (int i = 0; i < TAB_COUNT; i++) {
            boolean sel = i == 0;
            iconTx[i] = targetTx(i);
            iconAlpha[i] = targetAlpha(i);     // v8.5: 只显示当前源（居中）
            iconScale[i] = targetScale(i);
            iconRingA[i] = sel ? 1f : 0f;
        }
        for (int i = 0; i < TAB_COUNT; i++) {
            if (iconViews[i] == null) continue;
            iconViews[i].setTranslationX(iconTx[i]);
            iconViews[i].setAlpha(iconAlpha[i]);
            iconViews[i].setScaleX(iconScale[i]);
            iconViews[i].setScaleY(iconScale[i]);
            iconViews[i].setClickable(true);
            if (ringViews[i] != null) {
                ringViews[i].setTranslationX(iconTx[i]);
                ringViews[i].setScaleX(iconScale[i]);
                ringViews[i].setScaleY(iconScale[i]);
            }
            if (iconRings[i] != null) iconRings[i].setAlpha(Math.round(iconRingA[i] * 255));
        }

        // v2.9: the loading spinner is drawn on the selected (centre) icon slot of the bottom row, on top of the icons
        tabSpinner = new SpinnerView(this);
        tabSpinner.setClickable(false);
        tabSpinner.setVisibility(View.GONE);
        FrameLayout.LayoutParams splp = new FrameLayout.LayoutParams(dp(ICON_DP), dp(ICON_DP), Gravity.CENTER);
        iconSlot.addView(tabSpinner, splp);
        // v4.8: with four tabs the selected icon sits in slot 1 (half a cell left of the bar centre)
        tabSpinner.setTranslationX(0f);   // v8.8: 加载圈贴居中的抖音图标

        // v3.0: pause mark on the same selected-icon slot (dark translucent disc + two white bars)
        tabPaused = new PauseBadge(this);
        tabPaused.setClickable(false);
        tabPaused.setVisibility(View.GONE);
        FrameLayout.LayoutParams pplp = new FrameLayout.LayoutParams(dp(ICON_DP), dp(ICON_DP), Gravity.CENTER);
        iconSlot.addView(tabPaused, pplp);
        tabPaused.setTranslationX(0f);   // v8.8: 暂停标记贴居中的抖音图标

        // v8.0: 去掉「视频源」按钮（连同上方切换图标）；点居中的当前源图标本身就打开视频源面板（见上）。
        // v8.0: 底栏 = 「下载」+ 当前源图标（居中）+「我的」三者作为一个整体水平居中。
        // 原先在左列里的「我的」「下载」两格已从 FeedPage 左列去掉，统一放到底栏这里，不再重复。
        // v8.2: 「下载」「我的」回到左列（FeedPage.leftBar），底栏只居中放当前源图标
        // v8.5: iconSlot 撑满整条底栏（224dp）——左右两格图标在 ±70dp，必须落在可接收触摸的视图范围内才能点到
        centerGroup.addView(iconSlot, new LinearLayout.LayoutParams(dp(BAR_W_DP), dp(72)));
        FrameLayout.LayoutParams cglp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        bottomIcons.addView(centerGroup, cglp);
        // 抖音图标固定正中心（iconSlot 不偏移），星光图标固定在其左侧一格。
        centerGroup.setTranslationX(0f);
        xgBarIcon = new ImageView(this);
        xgBarIcon.setImageResource(R.drawable.ic_tab_pianku);
        xgBarIcon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        xgBarIcon.setPadding(0, 0, 0, 0);   // 与清屏按钮一致 0 内边距，同为 46dp 显示避免大小不一致
        xgBarIcon.setContentDescription("片库");
        xgBarIcon.setClickable(true);
        xgBarIcon.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
            try { com.sanhe.sv.diag.Diag.log("Main", "xgBarIcon -> showXgLibMenu"); } catch (Throwable ignored) {}
            showXgLibMenu();
        }});
        FrameLayout.LayoutParams xglp = new FrameLayout.LayoutParams(dp(46), dp(46), Gravity.TOP | Gravity.START);
        root.addView(xgBarIcon, xglp);
        xgBarIcon.setTranslationX(0f);
        xgBarIcon.setVisibility(View.GONE);
        // three slots wide, centred along the bottom edge; the playback progress bar sits right underneath (inside FeedPage)
        // v6.9: 条宽固定 224dp：中间 = 当前源图标，左侧 = 「视频源」按钮（点开菜单选 B站/快手/小红书/微博/X）
        FrameLayout.LayoutParams bilp = new FrameLayout.LayoutParams(dp(BAR_W_DP), dp(BAR_H_DP), Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        bilp.bottomMargin = FRAMES_TO_BOTTOM ? 0 : dp(ICON_BOTTOM_GAP_DP);
        root.addView(bottomIcons, bilp);
        // v3.4: on narrow screens the tab bar shrinks so it never touches the left / right columns (always >= 12dp clear)
        rootView.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                int w = r - l, h = b - t;
                if (w <= 0 || bottomIcons == null) return;
                boolean land = w > h;     // v3.5: was inverted (portrait counted as landscape)
                int full = dp(BAR_W_DP), avail = Math.max(dp(BAR_W_DP) / 2, w - dp(40));   // v6.9: 只和屏幕两边留 20dp
                float sc = (land || avail >= full) ? 1f : (avail / (float) full);
                if (Math.abs(bottomIcons.getScaleX() - sc) > 0.001f) {
                    bottomIcons.setPivotX(bottomIcons.getWidth() / 2f);
                    bottomIcons.setPivotY(bottomIcons.getHeight() / 2f);
                    bottomIcons.setScaleX(sc); bottomIcons.setScaleY(sc);
                }
            }
        });

        // v2.7: magnifier at the top-right of 小抖 -> Douyin keyword search page (not on the other tabs)
        searchBtn = new ImageView(this);
        searchBtn.setImageResource(R.drawable.ic_search);
        searchBtn.setScaleType(ImageView.ScaleType.FIT_CENTER);
        searchBtn.setPadding(dp(10), dp(10), dp(10), dp(10));
        searchBtn.setContentDescription("搜索");
        searchBtn.setClickable(true);
        GradientDrawable sbg = new GradientDrawable();
        sbg.setShape(GradientDrawable.OVAL);
        sbg.setColor(0x66000000);
        searchBtn.setBackground(sbg);
        searchBtn.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
            // v4.0: 只有 B站 和（v5.5）登录检测通过的 抖音 有搜索；快手搜索要滑块验证，没做
            String pf = cur == 0 ? "dy" : "bv";
            if ("dy".equals(pf) && !com.sanhe.sv.auth.DyLogin.isReady(MainActivity.this)) {
                // 按钮刚消失前的一瞬点到：不给进搜索页，提示重新登录，顺便刷新按钮
                android.widget.Toast.makeText(MainActivity.this, "抖音登录已失效，请到设置里重新登录抖音", android.widget.Toast.LENGTH_SHORT).show();
                updateSearchVisibility();
                return;
            }
            Intent in = new Intent(MainActivity.this, SearchActivity.class);
            in.putExtra(SearchActivity.EXTRA_PLATFORM, pf);
            startActivity(in);
        }});
        FrameLayout.LayoutParams sblp = new FrameLayout.LayoutParams(dp(44), dp(44));
        sblp.gravity = Gravity.TOP | Gravity.END;
        sblp.rightMargin = dp(10);
        // v7.7: 放大镜的垂直中线与顶部「作者名称」胶囊对齐：胶囊 topMargin 8dp + 高 34dp → 中线在 25dp 处；
        // 按钮高 44dp，所以 topMargin = 25 - 22 = 3dp（原来是 10dp，显得偏低）。
        sblp.topMargin = dp(3);
        root.addView(searchBtn, sblp);
        searchBtn.setVisibility(View.GONE);

        // v12.1: 微博分类按钮（左上角，只在微博源显示），点开分类菜单
        wbCatBtn = new TextView(this);
        wbCatBtn.setText("分类");
        wbCatBtn.setTextColor(0xFFFFFFFF);
        wbCatBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        wbCatBtn.setPadding(dp(14), dp(8), dp(14), dp(8));
        GradientDrawable cbg = new GradientDrawable();
        cbg.setColor(0x66000000); cbg.setCornerRadius(dp(16)); cbg.setStroke(Math.max(1, dp(1)), 0xFFFFFFFF);
        wbCatBtn.setBackground(cbg);
        wbCatBtn.setClickable(true);
        wbCatBtn.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { String pf = PLATFORMS[cur]; if ("dy".equals(pf)) showDyCategoryMenu(); else if ("ks".equals(pf)) showKsCategoryMenu(); else if ("bv".equals(pf)) showBiliCategoryMenu(); else showWbCategoryMenu(); } });
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        clp.gravity = Gravity.TOP | Gravity.START;
        clp.leftMargin = dp(10); clp.topMargin = dp(44);   // v12.5: 与博主头像胶囊水平对齐
        root.addView(wbCatBtn, clp);
        wbCatBtn.setVisibility(View.GONE);

        // v13.5: 清屏按钮在当前源图标右侧，点后只留源图标和清扫图标，其余淡出
        clearBtn = new ImageView(this);
        clearBtn.setScaleType(ImageView.ScaleType.FIT_CENTER);
        clearCell = new LinearLayout(this);
        clearCell.setOrientation(LinearLayout.VERTICAL);
        clearCell.setGravity(Gravity.CENTER);
        clearCell.setContentDescription("清屏");
        clearCell.setClickable(true);
        clearCell.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { toggleClearScreen(); } });
        clearCell.addView(clearBtn, new LinearLayout.LayoutParams(dp(46), dp(46)));
        FrameLayout.LayoutParams xlp = new FrameLayout.LayoutParams(dp(46), dp(46), Gravity.TOP | Gravity.START);   // 具体坐标由 alignBottomIconsRow 精确对齐抖音图标
        root.addView(clearCell, xlp);
        syncClearBtnIcon();
        if (getSharedPreferences("ui", MODE_PRIVATE).getBoolean("clear_screen", false)) {
            clearScreen = true;
            if (clearBtn != null) syncClearBtnIcon();
            // 页面建好后应用清屏（post 等 ensurePage）
            root.post(new Runnable() { @Override public void run() {
                if (pages[cur] != null) pages[cur].setUiHidden(true);
                if (wbCatBtn != null) wbCatBtn.setVisibility(View.GONE);
                if (searchBtn != null) searchBtn.setVisibility(View.GONE);
                updateBottomIcons();
                animateIcons();
            } });
        }

        // v4.0: only the first tab is built before the launch screen goes up; 小快 / 小B are created
        // right after it slides away (and on demand when tapped) so startup does not wait for them.
        ensurePage(0);

        // no white strip any more: the status bar sits transparently over the video, so keep its icons light

        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override public android.view.WindowInsets onApplyWindowInsets(View v, android.view.WindowInsets in) {
                int t, b, l, r;
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    android.graphics.Insets ins = in.getInsets(android.view.WindowInsets.Type.systemBars());
                    t = ins.top; b = ins.bottom; l = ins.left; r = ins.right;
                } else {
                    t = in.getSystemWindowInsetTop(); b = in.getSystemWindowInsetBottom();
                    l = in.getSystemWindowInsetLeft(); r = in.getSystemWindowInsetRight();
                }
                if (t != topInset || b != bottomInset || l != leftInset || r != rightInset) {
                    topInset = t; bottomInset = b; leftInset = l; rightInset = r;
                    if (searchBtn != null) {
                        FrameLayout.LayoutParams slp = (FrameLayout.LayoutParams) searchBtn.getLayoutParams();
                        slp.topMargin = t + dp(3);           // v7.7: same line as the author capsule (inset + 8dp + 34/2 − 44/2)
                        slp.rightMargin = r + dp(10);
                        searchBtn.setLayoutParams(slp);
                    }
                    if (bottomIcons != null) {
                        FrameLayout.LayoutParams bilp = (FrameLayout.LayoutParams) bottomIcons.getLayoutParams();
                        if (FRAMES_TO_BOTTOM) {
                            bilp.height = dp(BAR_H_DP) + b + dp(ICON_BOTTOM_GAP_DP);
                            bilp.bottomMargin = 0;
                        } else {
                            bilp.bottomMargin = b + dp(ICON_BOTTOM_GAP_DP);
                        }
                        bottomIcons.setLayoutParams(bilp);
                    }
                    for (FeedPage p : pages) if (p != null) {
                        p.setInsets(topInset, bottomInset, leftInset, rightInset);
                        p.setBottomBar(dp(ICON_RESERVE_DP), dp(ICON_BOTTOM_GAP_DP), FRAMES_TO_BOTTOM);
                    }
                }
                return in;
            }
        });

        setContentView(root);
        com.sanhe.sv.diag.Diag.boot("setContentView done");

        // v3.4: opaque launch screen (icon + 上滑 + spinner). It leaves with a quick slide-up as soon as
        // the first clip is on screen; errors are shown right here with a 重试 button instead of a black page.
        splash = new SplashView(this, new SplashView.Listener() { @Override public void onRetry() {
            splashErrShown = "";
            if (pages[0] != null) { pages[0].retryFirstScreen(); pages[0].syncHostIndicators(); }
        }});
        root.addView(splash, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        splashStartUptime = android.os.SystemClock.uptimeMillis();
        com.sanhe.sv.diag.Diag.boot("splash shown");
        uiTick.post(splashPoll);
        host.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) { updateBottomIcons(); }
        });
        updateBottomIcons();
        select(0);
        // v5.1: 启动页不再等首批推荐 / 首帧 —— 第一帧画面（底部平台栏 + 「正在加载…」占位）画出来就滑走。
        // v9.0: 最短展示 260->120ms（日志实测首帧绘制约 90ms，人为等待白白多耗约 160ms）。
        try {
            final android.view.ViewTreeObserver vto = rootView.getViewTreeObserver();
            vto.addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
                private boolean hit = false;
                @Override public boolean onPreDraw() {
                    // v5.3: 这个回调每画一帧都会来 —— 之前 vto.isAlive() 在派发中为 false、监听器没摘掉，
                    // 结果每帧都打一条 [Boot] first draw 并重复 post dismissSplash，日志被刷屏两千行、把别的诊断全冲掉。
                    if (hit) return true;
                    hit = true;
                    try { rootView.getViewTreeObserver().removeOnPreDrawListener(this); } catch (Throwable ignored) {}
                    long shown = android.os.SystemClock.uptimeMillis() - splashStartUptime;
                    long wait = Math.max(0L, 2000L - shown);   // v17.70: 冷启动启动页停留 2 秒
                    com.sanhe.sv.diag.Diag.boot("first draw (+" + shown + "ms after splash) -> splash leaves in " + wait + "ms");
                    uiTick.postDelayed(new Runnable() { @Override public void run() { dismissSplash(); } }, wait);
                    return true;
                }
            });
        } catch (Throwable ignored) {}
    }

    /** v3.4: polls the first tab while the launch screen is showing. */
    private final Runnable splashPoll = new Runnable() { @Override public void run() {
        if (splash == null || splashDismissed) return;
        FeedPage p = pages[0];
        if (p != null && p.isFirstScreenReady() && android.os.SystemClock.uptimeMillis() - splashStartUptime >= 2000) { com.sanhe.sv.diag.Diag.boot("first screen ready"); dismissSplash(); return; }
        String err = p == null ? "" : p.firstScreenError();
        if (err != null && !err.isEmpty()) {
            if (!err.equals(splashErrShown)) { splashErrShown = err; splash.showError(err); }
        } else {
            splashErrShown = "";
            long dt = android.os.SystemClock.uptimeMillis() - splashStartUptime;
            if (dt > 9000 && !splashSlow) { splashSlow = true; splash.showSlow(); }
        }
        uiTick.postDelayed(this, 30);    // v4.7: 60 -> 30 ms, leaves the splash within ~1 frame of the first frame landing
    }};

    /** v3.4: slide the launch screen up (~300 ms) and remove it from the view tree. */
    private void dismissSplash() {
        final SplashView sv = splash;
        if (sv == null || splashDismissed) return;
        splashDismissed = true;
        com.sanhe.sv.diag.Diag.log("Main", "dismissSplash");
        com.sanhe.sv.diag.Diag.boot("dismissSplash");
        uiTick.removeCallbacks(splashPoll);
        final int h = sv.getHeight() > 0 ? sv.getHeight() : Math.max(1, rootView.getHeight());
        sv.animate().translationY(-h).setDuration(220)   // v4.7: 300 -> 220 ms
                .setInterpolator(new android.view.animation.AccelerateInterpolator(1.6f))
                .withEndAction(new Runnable() { @Override public void run() {
                    if (sv.getParent() == rootView) rootView.removeView(sv);
                    splashGone = true;
                    for (FeedPage fp : pages) if (fp != null) { fp.setSplashHold(false); fp.syncHostIndicators(); }   // 启动页完全消失后才恢复加载圈与播放
                    // v4.6: the very first clipboard read waits until the launch screen has left the screen
                    com.sanhe.sv.diag.Diag.log("Clip", "splash gone, cold clipboard check");
                    // v4.7: dump the launch timeline (boot stages) to sherror/boot_v47_*.txt for profiling
                    // v9.0: 延迟 2.5s 再导出启动日志，把首批推荐返回/首帧耗时也收进来（以前导出太早，日志里看不到起播）
                    uiTick.postDelayed(new Runnable() { @Override public void run() {
                        new Thread(new Runnable() { @Override public void run() {
                            try { com.sanhe.sv.diag.Diag.flushBootLog(); } catch (Throwable ignored) {}
                        } }, "boot-log").start();
                    } }, 2500);
                    checkColdClipboard();
                }}).start();
        splash = null;
        // v4.0: build the other two tabs in the background order (nicely staggered) now that the feed is visible
        // v4.7: 250/900 -> 1200/2600 ms after the splash is gone, so building the other two tabs no longer
        // competes with the first clip's start and first seconds of playback
        // v5.1: 启动页现在很早滑走，另两个 tab 的建页再往后放一点（2.0s / 3.8s），不和首批解析、首帧抢主线程
        uiTick.postDelayed(new Runnable() { @Override public void run() { ensurePage(1); } }, 2000);
        uiTick.postDelayed(new Runnable() { @Override public void run() { ensurePage(2); } }, 3800);
    }

    /** v4.0: build a tab's page on first need (tab 0 at once, the others after the splash). */
    private FeedPage ensurePage(int i) {
        if (i < 0 || i >= TAB_COUNT) return null;
        if (pages[i] == null) {
            com.sanhe.sv.diag.Diag.boot("create page " + PLATFORMS[i]);
            FeedPage p = new FeedPage(this, PLATFORMS[i], this, !splashGone);   // 构造函数内就进入启动页 hold，只预加载不播放
            pages[i] = p;
            p.setVisibility(i == cur ? View.VISIBLE : View.GONE);
            host.addView(p, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            p.setInsets(topInset, bottomInset, leftInset, rightInset);
            p.setBottomBar(dp(ICON_RESERVE_DP), dp(ICON_BOTTOM_GAP_DP), FRAMES_TO_BOTTOM);
        }
        return pages[i];
    }

    /** v2.5: landscape hides the bottom strip (platform icons); portrait shows it again. */
    /** 横屏时清屏按钮放在最左侧、横竖屏切换按钮（rotateBtn，高 42dp 垂直居中、左距 14dp）正下方；竖屏保持原位。 */
    private boolean isXgTabSelected() { return cur >= 0 && cur < PLATFORMS.length && "xg4k".equals(PLATFORMS[cur]); }

    /** 底栏三图标严格对齐：片库在抖音左 60dp、抖音居中、清屏在抖音右 60dp，同一水平线；横屏清屏在横竖屏钮下方。 */
    /** 底栏三图标严格对齐：片库与清屏都放在 root 容器（不受 bottomIcons 缩放影响），以抖音实测中心为基准左右等距、同大同水平线。 */
    /** 清屏开启时：隐藏抖音所在 bottomIcons、左侧片库 xgBarIcon、加载圈与暂停标，只保留清屏按钮本身。 */
    private void applyClearBottomRules() {
        if (!clearScreen) return;
        if (bottomIcons != null) {
            bottomIcons.animate().cancel();
            if (bottomIcons.getVisibility() != View.GONE) bottomIcons.setVisibility(View.GONE);
        }
        if (xgBarIcon != null) {
            xgBarIcon.animate().cancel();
            if (xgBarIcon.getVisibility() != View.GONE) xgBarIcon.setVisibility(View.GONE);
        }
        if (tabSpinner != null) tabSpinner.setVisibility(View.GONE);
        if (tabPaused != null) tabPaused.setVisibility(View.GONE);
        if (clearCell != null && !isXgTabSelected()) {
            if (clearCell.getVisibility() != View.VISIBLE) clearCell.setVisibility(View.VISIBLE);
            clearCell.setAlpha(1f);
        }
    }

    /** 计算 v 在 stopAt（不含 stopAt 的 translationX）坐标系中的中心 X（纯父链布局几何计算，无 RenderNode 异步延迟）。 */
    private float localCxInAncestor(android.view.View v, android.view.View stopAt, boolean includeSelfTx) {
        float cx = v.getWidth() / 2f;
        android.view.View cur = v;
        boolean first = true;
        while (cur != stopAt && cur.getParent() instanceof android.view.View) {
            android.view.View p = (android.view.View) cur.getParent();
            cx += cur.getLeft() + (first && !includeSelfTx ? 0f : cur.getTranslationX()) - p.getScrollX();
            first = false;
            cur = p;
        }
        return cx;
    }

    /** 强制把抖音图标、暂停标、加载圈精确对齐到 rootView 水平正中（不受槽位/BAR_W 缩放/pivot 误差影响）。 */
    private void alignBottomThreeIconsExact() {
        if (rootView == null || bottomIcons == null) return;
        if (isXgTabSelected() || sideways || clearScreen) return;
        int rw = rootView.getWidth();
        if (rw <= 0) return;
        ImageView dv = (iconViews != null && iconViews.length > dyTabIndex()) ? iconViews[dyTabIndex()] : null;
        if (dv == null || dv.getWidth() <= 0 || dv.getHeight() <= 0) return;
        float bsc = bottomIcons.getScaleX();
        if (bsc <= 0.01f) bsc = 1f;
        int[] rl = new int[2], bl = new int[2];
        rootView.getLocationInWindow(rl);
        bottomIcons.getLocationInWindow(bl);
        float targetRootX = rw / 2f;

        // dv（自身 tx 当前值先排除，直接算它 tx=0 时的屏幕中心，再反推新 tx）
        float dvCx0Root = (bl[0] - rl[0]) + localCxInAncestor(dv, bottomIcons, false) * bsc;
        float txDv = (targetRootX - dvCx0Root) / bsc;
        dv.setTranslationX(txDv);
        if (iconTx != null && dyTabIndex() < iconTx.length) iconTx[dyTabIndex()] = txDv;

        View[] aux = new View[]{tabPaused, tabSpinner};
        for (View ov : aux) {
            if (ov == null || ov.getWidth() <= 0) continue;
            float oCx0Root = (bl[0] - rl[0]) + localCxInAncestor(ov, bottomIcons, false) * bsc;
            ov.setTranslationX((targetRootX - oCx0Root) / bsc);
        }
    }

private void positionClearCell(boolean land, int h) {
        if (clearCell == null || rootView == null) return;
        boolean hide = isXgTabSelected();
        int sz = dp(46);
        if (land) {
            if (xgBarIcon != null && xgBarIcon.getVisibility() != View.GONE) xgBarIcon.setVisibility(View.GONE);
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) clearCell.getLayoutParams();
            int wantLeft = leftInset + dp(14);
            int baseH = h > 0 ? h : rootView.getHeight();
            int wantTop = Math.round(baseH * 0.5f) + dp(21) + dp(10);
            if (lp.gravity != (Gravity.TOP | Gravity.START) || lp.width != sz || lp.height != sz || lp.leftMargin != wantLeft || lp.topMargin != wantTop) {
                lp.gravity = Gravity.TOP | Gravity.START;
                lp.width = sz; lp.height = sz;
                lp.leftMargin = wantLeft; lp.topMargin = wantTop; lp.bottomMargin = 0; lp.rightMargin = 0;
                clearCell.setLayoutParams(lp);
            }
            clearCell.setPadding(0, 0, 0, 0);
            clearCell.setTranslationX(0f);
            clearCell.setTranslationY(0f);
            if (clearBtn != null) {
                clearBtn.setPadding(0, 0, 0, 0);
                clearBtn.setScaleX(1f);
                clearBtn.setScaleY(1f);
                clearBtn.setLayoutParams(new LinearLayout.LayoutParams(sz, sz));
            }
            int cv = hide ? View.GONE : View.VISIBLE;
            if (clearCell.getVisibility() != cv) clearCell.setVisibility(cv);
            applyClearBottomRules();
            return;
        }

        alignBottomThreeIconsExact();
        ImageView dv = iconViews != null ? iconViews[dyTabIndex()] : null;
        int[] rl = new int[2];
        rootView.getLocationInWindow(rl);
        float bsc = (bottomIcons != null && bottomIcons.getScaleX() > 0.01f) ? bottomIcons.getScaleX() : 1f;
        int rootW = rootView.getWidth() > 0 ? rootView.getWidth() : rootView.getResources().getDisplayMetrics().widthPixels;
        int rootHt = rootView.getHeight() > 0 ? rootView.getHeight() : rootView.getResources().getDisplayMetrics().heightPixels;
        float dcx = rootW / 2f;
        float dcy = rootHt - bottomInset - dp(44);
        float iconPx = dp(46) * bsc;
        if (dv != null && dv.getWidth() > 0 && dv.getHeight() > 0) {
            int[] dl = new int[2];
            dv.getLocationInWindow(dl);
            dcx = rootW / 2f;
            dcy = (dl[1] - rl[1]) + (dv.getHeight() * bsc) / 2f;
            iconPx = dv.getHeight() * bsc;
        }
        sz = Math.max(dp(28), Math.round(iconPx));

        // 读取左右列圆角框在 root 内的真实边缘，按对称四段等间距排布
        float leftEdge = leftInset + dp(68);
        float rightEdge = rootW - rightInset - dp(68);
        try {
            if (cur >= 0 && pages != null && cur < pages.length && pages[cur] != null) {
                android.view.View lv = pages[cur].leftBarView();
                android.view.View rv = pages[cur].rightFrameView();
                if (lv != null && lv.getWidth() > 0) {
                    int[] a = new int[2];
                    lv.getLocationInWindow(a);
                    leftEdge = (a[0] - rl[0]) + lv.getWidth();
                }
                if (rv != null && rv.getWidth() > 0) {
                    int[] b = new int[2];
                    rv.getLocationInWindow(b);
                    rightEdge = b[0] - rl[0];
                }
            }
        } catch (Throwable ignored) {}

        float availHalf = Math.min(dcx - leftEdge, rightEdge - dcx);
        float g = (Math.max(availHalf, 0f) - 1.5f * sz) / 2f;
        if (g < dp(8)) g = dp(8);

        if (xgBarIcon != null) {
            FrameLayout.LayoutParams xlp = (FrameLayout.LayoutParams) xgBarIcon.getLayoutParams();
            int xl = Math.round(dcx - 1.5f * sz - g);
            int xt = Math.round(dcy - sz / 2f);
            if (xlp.gravity != (Gravity.TOP | Gravity.START) || xlp.width != sz || xlp.height != sz || xlp.leftMargin != xl || xlp.topMargin != xt) {
                xlp.gravity = Gravity.TOP | Gravity.START;
                xlp.width = sz; xlp.height = sz;
                xlp.leftMargin = xl; xlp.topMargin = xt; xlp.bottomMargin = 0; xlp.rightMargin = 0;
                xgBarIcon.setLayoutParams(xlp);
            }
            xgBarIcon.setTranslationX(0f);
            xgBarIcon.setTranslationY(0f);
            xgBarIcon.setScaleX(1f);
            xgBarIcon.setScaleY(1f);
            int xv = (hide || clearScreen) ? View.GONE : View.VISIBLE;
            if (xgBarIcon.getVisibility() != xv) xgBarIcon.setVisibility(xv);
        }

        FrameLayout.LayoutParams clp = (FrameLayout.LayoutParams) clearCell.getLayoutParams();
        int cl = Math.round(dcx + 0.5f * sz + g);
        int ct = Math.round(dcy - sz / 2f);
        if (clp.gravity != (Gravity.TOP | Gravity.START) || clp.width != sz || clp.height != sz || clp.leftMargin != cl || clp.topMargin != ct) {
            clp.gravity = Gravity.TOP | Gravity.START;
            clp.width = sz; clp.height = sz;
            clp.leftMargin = cl; clp.topMargin = ct; clp.bottomMargin = 0; clp.rightMargin = 0;
            clearCell.setLayoutParams(clp);
        }
        clearCell.setTranslationX(0f);
        clearCell.setTranslationY(0f);
        clearCell.setPadding(0, 0, 0, 0);
        if (clearBtn != null) {
            clearBtn.setPadding(0, 0, 0, 0);
            clearBtn.setScaleX(1f);
            clearBtn.setScaleY(1f);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(sz, sz);
            blp.gravity = Gravity.CENTER;
            clearBtn.setLayoutParams(blp);
        }
        int vis = hide ? View.GONE : View.VISIBLE;
        if (clearCell.getVisibility() != vis) clearCell.setVisibility(vis);
            applyClearBottomRules();
}

    private void updateBottomIcons() {
        if (clearScreen) {
            applyClearBottomRules();
            updateSearchVisibility();
            return;
        }
        int w = host != null ? host.getWidth() : 0, h = host != null ? host.getHeight() : 0;
        if (w <= 0 || h <= 0) {
            android.graphics.Point p = new android.graphics.Point();
            if (android.os.Build.VERSION.SDK_INT >= 30) getDisplay().getRealSize(p);
            else getWindowManager().getDefaultDisplay().getRealSize(p);
            w = p.x; h = p.y;
        }
        boolean land = w > h;
        positionClearCell(land, h);
        if (isXgTabSelected() && bottomIcons != null) { bottomIcons.setVisibility(View.GONE); }
        if (!isXgTabSelected() && !land && bottomIcons != null) {
            bottomIcons.animate().cancel();
            if (bottomIcons.getVisibility() != View.VISIBLE) bottomIcons.setVisibility(View.VISIBLE);
            if (bottomIcons.getAlpha() < 0.99f) bottomIcons.setAlpha(1f);
        }
        if (land == sideways) return;
        sideways = land;
        if (bottomIcons != null) {
            // v8.4: 横竖屏切换时底栏淡出/淡入，配合画面过渡动画
            bottomIcons.animate().cancel();
            if (sideways) {
                bottomIcons.animate().alpha(0f).setDuration(160).withEndAction(new Runnable() { @Override public void run() {
                    if (sideways && bottomIcons != null) bottomIcons.setVisibility(View.GONE);
                } }).start();
            } else {
                if (!isXgTabSelected()) {
                    bottomIcons.setVisibility(View.VISIBLE);
                    bottomIcons.setAlpha(0f);
                    bottomIcons.animate().alpha(1f).setDuration(300).start();
                }
            }
        }
        updateSearchVisibility();
            applyClearBottomRules();
}

    /**
     * v4.0: 小B keeps the magnifier (portrait only); 小快 search is gone (Kuaishou answers with a slider captcha).
     * v5.5: 小抖 shows it too — but only while the Douyin cookie is really usable: a session field (sessionid…)
     * is present AND the live probe with that very cookie passed (same rule the settings page shows).
     * Guest / expired / probe-failed -> hidden. A runtime loginRequired hides it on the next resume.
     */
    private void updateSearchVisibility() {
        if (searchBtn == null) return;
        String pf = cur >= 0 && cur < PLATFORMS.length ? PLATFORMS[cur] : "";
        boolean bv = !sideways && "bv".equals(pf);
        boolean dy = !sideways && "dy".equals(pf) && com.sanhe.sv.auth.DyLogin.isReady(this);
        boolean on = bv || dy;
        int want = on ? View.VISIBLE : View.GONE;
        if (searchBtn.getVisibility() != want) {
            searchBtn.setVisibility(want);
            try { com.sanhe.sv.diag.Diag.dlog("app", "searchBtn", "tab=" + pf + " visible=" + on + " dyState=" + com.sanhe.sv.auth.DyLogin.state(this)); } catch (Throwable ignored) {}
        }
    }

    /** v5.5: 抖音 tab 上按需跑一次登录检测（有缓存不重复发请求），结果回来后刷新放大镜。 */
    private void refreshDySearchProbe() {
        if (cur != 0) return;
        com.sanhe.sv.auth.DyLogin.ensureProbe(this, new Runnable() { @Override public void run() {
            updateSearchVisibility();
        }});
    }

    @Override public void onConfigurationChanged(android.content.res.Configuration cfg) {
        super.onConfigurationChanged(cfg);
        updateBottomIcons();
    }

    /** Rounded highlight ring drawn around the selected platform icon. */
    private GradientDrawable iconRing() {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(0x33000000);
        g.setCornerRadius(dp(18));    // v3.5: drawn 4dp outside the 14dp-rounded icon square (18 = 14 + 4)
        g.setStroke(Math.max(2, dp(2.5f)), 0xFFFFFFFF);
        return g;
    }

    @Override public boolean showsLoadingInIconBar() { return true; }

    @Override public void onLoadingState(boolean loading) {
        boolean show = loading && splashGone && !isXgTabSelected();   // 启动页显示及滑出期间不显示加载圈，放在启动页下一层级
        if (tabSpinner != null) { tabSpinner.setVisibility(show ? View.VISIBLE : View.GONE); if (show) tabSpinner.bringToFront(); }
    }

    @Override public void onPausedState(boolean paused) {
        boolean want = paused && !isXgTabSelected();
        if (tabPaused != null) { tabPaused.setVisibility(want ? View.VISIBLE : View.GONE); if (want) tabPaused.bringToFront(); }
    }

    /** v3.0: small round badge drawn on the bottom selected icon while the clip is paused. */
    static class PauseBadge extends View {
        private final android.graphics.Paint fill = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Paint bars = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.RectF r = new android.graphics.RectF();

        PauseBadge(Context c) {
            super(c);
            fill.setColor(0xB3000000);
            fill.setStyle(android.graphics.Paint.Style.FILL);
            bars.setColor(0xFFFFFFFF);
            bars.setStyle(android.graphics.Paint.Style.FILL);
        }

        @Override protected void onDraw(android.graphics.Canvas cv) {
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float cx = w / 2f, cy = h / 2f;
            float rad = Math.min(w, h) * 0.46f;
            cv.drawCircle(cx, cy, rad, fill);
            float bw = rad * 0.26f, bh = rad * 0.86f, gap = rad * 0.20f;
            float top = cy - bh / 2f, rr = bw * 0.32f;
            r.set(cx - gap / 2f - bw, top, cx - gap / 2f, top + bh);
            cv.drawRoundRect(r, rr, rr, bars);
            r.set(cx + gap / 2f, top, cx + gap / 2f + bw, top + bh);
            cv.drawRoundRect(r, rr, rr, bars);
        }
    }

    /** v9.7: 小红书调试按钮：0 游客网页 1 SSR游客 2 清Cookie后游客网页 3 打开可见网页版。 */
    private void xhsDebugRun(final int kind) {
        if (kind == 1) {
            try {
                android.content.Intent in = new android.content.Intent(this, com.sanhe.sv.ui.WebLoginActivity.class);
                in.putExtra(com.sanhe.sv.ui.WebLoginActivity.EXTRA_PLATFORM, "xhs");
                startActivity(in);
            } catch (Throwable t) { toast("打开失败 " + t); }
            return;
        }
        toast("测试中…");
        new Thread(new Runnable() { @Override public void run() {
            String msg;
            try {
                java.util.List<com.sanhe.sv.model.Item> got;
                got = com.sanhe.sv.net.XhsApi.tryShareLinks(new String[]{});
                msg = (got == null || got.isEmpty()) ? "没拿到视频（看日志）" : "拿到 " + got.size() + " 条视频";
                try { com.sanhe.sv.diag.Diag.log("XhsDebug", "kind=" + kind + " -> " + msg); } catch (Throwable ignored) {}
            } catch (Throwable t) { msg = "出错 " + t; }
            final String fm = msg;
            runOnUiThread(new Runnable() { @Override public void run() { toast(fm); } });
        } }, "xhs-debug").start();
    }

    private void syncClearBtnIcon() {
        if (clearBtn != null) clearBtn.setImageResource(clearScreen ? R.drawable.ic_clear_active : R.drawable.ic_clear_normal);
    }

    private void toggleClearScreen() {
        clearScreen = !clearScreen;
        getSharedPreferences("ui", MODE_PRIVATE).edit().putBoolean("clear_screen", clearScreen).apply();
        if (pages[cur] != null) pages[cur].setUiHidden(clearScreen);
        View[] vs = new View[]{wbCatBtn, searchBtn};
        for (final View v : vs) {
            if (v == null) continue;
            v.animate().cancel();
            if (clearScreen) {
                v.animate().alpha(0f).setDuration(350L).withEndAction(new Runnable() {
                    @Override public void run() { if (clearScreen) v.setVisibility(View.GONE); }
                }).start();
            } else if (v == searchBtn) {
                updateSearchVisibility();
                v.animate().alpha(1f).setDuration(350L).start();
            } else {
                v.setVisibility(View.GONE); // 分类按钮已删除，退出清屏也不恢复
                v.animate().alpha(1f).setDuration(350L).start();
            }
        }
        syncClearBtnIcon();
        positionClearCell(sideways, rootView != null ? rootView.getHeight() : 0);
        updateBottomIcons();
        animateIcons();
    }
    private void showWbCategoryMenu() {
        final String[][] cats = com.sanhe.sv.net.WeiboApi.CATEGORIES;
        final android.app.Dialog dlg = new android.app.Dialog(this);
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(16), dp(18), dp(14));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF21C1C20); bg.setCornerRadius(dp(20));
        box.setBackground(bg);
        TextView title = new TextView(this);
        title.setText("微博分类");
        title.setTextColor(0xFFFFFFFF);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        title.setPadding(dp(2), 0, 0, dp(12));
        box.addView(title);
        LinearLayout row = null;
        for (int i = 0; i < cats.length; i++) {
            if (i % 3 == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                box.addView(row);
            }
            final int idx = i;
            boolean sel = cats[i][1].equals(com.sanhe.sv.net.WeiboApi.container);
            TextView chip = new TextView(this);
            chip.setText(cats[i][0]);
            chip.setGravity(Gravity.CENTER);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            chip.setTextColor(sel ? 0xFFFFFFFF : 0xCCFFFFFF);
            chip.setPadding(0, dp(10), 0, dp(10));
            GradientDrawable cbg = new GradientDrawable();
            cbg.setCornerRadius(dp(12));
            cbg.setColor(sel ? 0xFFFF8200 : 0xFF2A2A30);
            chip.setBackground(cbg);
            chip.setClickable(true);
            chip.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
                dlg.dismiss();
                wbCatBtn.setText(cats[idx][0]);
                if (pages[cur] != null) pages[cur].setWeiboCategory(cats[idx][1]);
            }});
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            lp.setMargins(dp(4), dp(4), dp(4), dp(4));
            row.addView(chip, lp);
        }
        // 补齐最后一行空格，保持 3 列等宽
        int rem = cats.length % 3;
        if (rem != 0 && row != null) {
            for (int i = rem; i < 3; i++) {
                View sp = new View(this);
                row.addView(sp, new LinearLayout.LayoutParams(0, 1, 1f));
            }
        }
        dlg.setContentView(box);
        if (dlg.getWindow() != null) {
            dlg.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            dlg.getWindow().setLayout((int) (getResources().getDisplayMetrics().widthPixels * 0.86f),
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        dlg.show();
    }

    private void showDyCategoryMenu() {
        final String[] cats = com.sanhe.sv.net.DouyinApi.CATEGORIES;
        final android.app.Dialog dlg = new android.app.Dialog(this);
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(16), dp(18), dp(14));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF21C1C20); bg.setCornerRadius(dp(20));
        box.setBackground(bg);
        TextView title = new TextView(this);
        title.setText("抖音分类");
        title.setTextColor(0xFFFFFFFF);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        title.setPadding(dp(2), 0, 0, dp(12));
        box.addView(title);
        LinearLayout row = null;
        for (int i = 0; i < cats.length; i++) {
            if (i % 3 == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                box.addView(row);
            }
            final int idx = i;
            boolean sel = (i == 0 && com.sanhe.sv.net.DouyinApi.category.isEmpty()) || cats[i].equals(com.sanhe.sv.net.DouyinApi.category);
            TextView chip = new TextView(this);
            chip.setText(cats[i]);
            chip.setGravity(Gravity.CENTER);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            chip.setTextColor(sel ? 0xFFFFFFFF : 0xCCFFFFFF);
            chip.setPadding(0, dp(10), 0, dp(10));
            GradientDrawable cbg = new GradientDrawable();
            cbg.setCornerRadius(dp(12));
            cbg.setColor(sel ? 0xFFFF8200 : 0xFF2A2A30);
            chip.setBackground(cbg);
            chip.setClickable(true);
            chip.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
                dlg.dismiss();
                wbCatBtn.setText(idx == 0 ? "分类" : cats[idx]);
                if (pages[cur] != null) pages[cur].setDouyinCategory(idx == 0 ? "" : cats[idx]);
            }});
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            lp.setMargins(dp(4), dp(4), dp(4), dp(4));
            row.addView(chip, lp);
        }
        // 补齐最后一行空格，保持 3 列等宽
        int rem = cats.length % 3;
        if (rem != 0 && row != null) {
            for (int i = rem; i < 3; i++) {
                View sp = new View(this);
                row.addView(sp, new LinearLayout.LayoutParams(0, 1, 1f));
            }
        }
        dlg.setContentView(box);
        if (dlg.getWindow() != null) {
            dlg.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            dlg.getWindow().setLayout((int) (getResources().getDisplayMetrics().widthPixels * 0.86f),
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        dlg.show();
    }


    private void showKsCategoryMenu() {
        final String[] cats = com.sanhe.sv.net.KsApi.CATEGORIES;
        final android.app.Dialog dlg = new android.app.Dialog(this);
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(16), dp(18), dp(14));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF21C1C20); bg.setCornerRadius(dp(20));
        box.setBackground(bg);
        TextView title = new TextView(this);
        title.setText("快手分类");
        title.setTextColor(0xFFFFFFFF);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        title.setPadding(dp(2), 0, 0, dp(12));
        box.addView(title);
        LinearLayout row = null;
        for (int i = 0; i < cats.length; i++) {
            if (i % 3 == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                box.addView(row);
            }
            final int idx = i;
            boolean sel = (i == 0 && com.sanhe.sv.net.KsApi.category.isEmpty()) || cats[i].equals(com.sanhe.sv.net.KsApi.category);
            TextView chip = new TextView(this);
            chip.setText(cats[i]);
            chip.setGravity(Gravity.CENTER);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            chip.setTextColor(sel ? 0xFFFFFFFF : 0xCCFFFFFF);
            chip.setPadding(0, dp(10), 0, dp(10));
            GradientDrawable cbg = new GradientDrawable();
            cbg.setCornerRadius(dp(12));
            cbg.setColor(sel ? 0xFFFF8200 : 0xFF2A2A30);
            chip.setBackground(cbg);
            chip.setClickable(true);
            chip.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
                dlg.dismiss();
                wbCatBtn.setText(idx == 0 ? "分类" : cats[idx]);
                if (pages[cur] != null) pages[cur].setKsCategory(idx == 0 ? "" : cats[idx]);
            }});
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            lp.setMargins(dp(4), dp(4), dp(4), dp(4));
            row.addView(chip, lp);
        }
        // 补齐最后一行空格，保持 3 列等宽
        int rem = cats.length % 3;
        if (rem != 0 && row != null) {
            for (int i = rem; i < 3; i++) {
                View sp = new View(this);
                row.addView(sp, new LinearLayout.LayoutParams(0, 1, 1f));
            }
        }
        dlg.setContentView(box);
        if (dlg.getWindow() != null) {
            dlg.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            dlg.getWindow().setLayout((int) (getResources().getDisplayMetrics().widthPixels * 0.86f),
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        dlg.show();
    }



    private void showBiliCategoryMenu() {
        final String[][] cats = com.sanhe.sv.net.BiliApi.CATEGORIES;
        final android.app.Dialog dlg = new android.app.Dialog(this);
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(16), dp(18), dp(14));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF21C1C20); bg.setCornerRadius(dp(20));
        box.setBackground(bg);
        TextView title = new TextView(this);
        title.setText("B站分区");
        title.setTextColor(0xFFFFFFFF);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        title.setPadding(dp(2), 0, 0, dp(12));
        box.addView(title);
        LinearLayout row = null;
        for (int i = 0; i < cats.length; i++) {
            if (i % 3 == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                box.addView(row);
            }
            final int idx = i;
            boolean sel = Integer.parseInt(cats[i][1]) == com.sanhe.sv.net.BiliApi.categoryRid;
            TextView chip = new TextView(this);
            chip.setText(cats[i][0]);
            chip.setGravity(Gravity.CENTER);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            chip.setTextColor(sel ? 0xFFFFFFFF : 0xCCFFFFFF);
            chip.setPadding(0, dp(10), 0, dp(10));
            GradientDrawable cbg = new GradientDrawable();
            cbg.setCornerRadius(dp(12));
            cbg.setColor(sel ? 0xFFFF8200 : 0xFF2A2A30);
            chip.setBackground(cbg);
            chip.setClickable(true);
            chip.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
                dlg.dismiss();
                wbCatBtn.setText(idx == 0 ? "分类" : cats[idx][0]);
                if (pages[cur] != null) pages[cur].setBiliCategory(Integer.parseInt(cats[idx][1]));
            }});
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            lp.setMargins(dp(4), dp(4), dp(4), dp(4));
            row.addView(chip, lp);
        }
        // 补齐最后一行空格，保持 3 列等宽
        int rem = cats.length % 3;
        if (rem != 0 && row != null) {
            for (int i = rem; i < 3; i++) {
                View sp = new View(this);
                row.addView(sp, new LinearLayout.LayoutParams(0, 1, 1f));
            }
        }
        dlg.setContentView(box);
        if (dlg.getWindow() != null) {
            dlg.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            dlg.getWindow().setLayout((int) (getResources().getDisplayMetrics().widthPixels * 0.86f),
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        dlg.show();
    }


    private String catBtnLabel() {
        String pf = PLATFORMS[cur];
        if ("dy".equals(pf)) return com.sanhe.sv.net.DouyinApi.category.isEmpty() ? "分类" : com.sanhe.sv.net.DouyinApi.category;
        if ("ks".equals(pf)) return com.sanhe.sv.net.KsApi.category.isEmpty() ? "分类" : com.sanhe.sv.net.KsApi.category;
        if ("bv".equals(pf)) {
            for (String[] c : com.sanhe.sv.net.BiliApi.CATEGORIES)
                if (Integer.parseInt(c[1]) == com.sanhe.sv.net.BiliApi.categoryRid && com.sanhe.sv.net.BiliApi.categoryRid > 0) return c[0];
            return "分类";
        }
        for (String[] c : com.sanhe.sv.net.WeiboApi.CATEGORIES)
            if (c[1].equals(com.sanhe.sv.net.WeiboApi.container)) return c[0];
        return "分类";
    }

    private void toast(String s) {
        try { android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_LONG).show(); } catch (Throwable ignored) {}
    }

    private void select(int idx) {
        final int prev = cur;
        cur = idx;
        ensurePage(idx);
        if (tabSpinner != null) tabSpinner.setVisibility(View.GONE);
        if (tabPaused != null) tabPaused.setVisibility(View.GONE);
        // v9.4: 源切换用上下滑动动画（和上下滑刷视频一致）：新源槽位在后 -> 新页从下方升起、旧页向上退出；
        // 槽位在前则反向。旧页先 onHide 暂停，但保留可见播完动画再隐藏。
        final FeedPage oldPage = (prev != idx && prev >= 0 && prev < TAB_COUNT) ? pages[prev] : null;
        final FeedPage newPage = pages[idx];
        final int hostH = host == null ? 0 : host.getHeight();
        final boolean up = slotOf(idx) > slotOf(prev);
        for (int i = 0; i < TAB_COUNT; i++) {
            boolean on = i == idx;
            if (pages[i] != null) {
                if (on) { pages[i].setVisibility(View.VISIBLE); pages[i].onShow(); }
                else {
                    pages[i].onHide();
                    if (pages[i] != oldPage || hostH <= 0) pages[i].setVisibility(View.GONE);
                }
            }
        }
        if (oldPage != null && newPage != null && hostH > 0) {
            oldPage.animate().cancel(); newPage.animate().cancel();
            oldPage.setTranslationY(0f);
            newPage.setTranslationY(up ? hostH : -hostH);
            newPage.animate().translationY(0f).setDuration(300L)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator(1.6f)).start();
            oldPage.animate().translationY(up ? -hostH : hostH).setDuration(300L)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator(1.6f))
                    .withEndAction(new Runnable() { @Override public void run() {
                        oldPage.setVisibility(View.GONE);
                        oldPage.setTranslationY(0f);
                    } }).start();
        }
        updateSearchVisibility();
        if (wbCatBtn != null) { wbCatBtn.setVisibility(View.GONE); if (clearScreen && pages[cur] != null) pages[cur].setUiHidden(true); wbCatBtn.setText(catBtnLabel()); wbCatBtn.bringToFront(); }
        refreshDySearchProbe();        // v5.5: 切到小抖时确认抖音登录还是可用的
        // v3.2: old page's onHide() used to clear the shared spinner/pause badges after the new page
        // had set them -> black first screen with no spinner. Re-push the visible page's state now.
        if (pages[idx] != null) pages[idx].syncHostIndicators();
        animateIcons();
    }

    // v3.2: light safety tick — while resumed, re-sync the visible page's spinner / pause badges
    private final Handler uiTick = new Handler(Looper.getMainLooper());
    private final Runnable tickRun = new Runnable() { @Override public void run() {
        if (pages[cur] != null) pages[cur].syncHostIndicators();
        uiTick.postDelayed(this, 600);
    }};

    /**
     * v6.5: 图标位置固定 —— 每个平台永远待在 ORDER（显示顺序）里的那一格，不再因为「被选中」而挪到中间。
     * 默认 ORDER = bv, ks, dy, wb, x(, xhs) -> 抖音固定第 3 格；选中的那格只是放大 + 亮 + 白圈。
     */
    private int slotOf(int i) {
        int n = 0;
        for (int k : ORDER) { if (k == i) return n; n++; }
        return 0;
    }

    // 底栏固定两个图标：抖音图标始终精确居中，星光4K图标固定在抖音左边（不再随当前源切换位置）
    private int xgTabIndex() { for (int i = 0; i < TAB_COUNT; i++) if ("xg4k".equals(PLATFORMS[i])) return i; return -1; }
    private int dyTabIndex() { for (int i = 0; i < TAB_COUNT; i++) if ("dy".equals(PLATFORMS[i])) return i; return 0; }
    private int rightBarTabIndex() { return dyTabIndex(); }
    private float targetTx(int i) { return i == dyTabIndex() ? -slotDx(slotOf(i)) : 0f; }
    private float targetAlpha(int i) { return i == dyTabIndex() ? 1f : 0f; }
    private float targetScale(int i) { return 1f; }

    /** 槽位相对底栏中心的水平偏移（用于加载圈 / 暂停标记定位到「当前选中」那一格）。 */
    private float slotDx(int slot) { return dp(CELL_DP) * slot + dp(CELL_DP) / 2f - dp(BAR_W_DP) / 2f; }

    /** v8.0: 底栏两侧的小按钮（下载 / 我的）：图标 + 文字，和左右列里的格子同一套样式。 */
    private LinearLayout makeBarCell(int iconKind, String label, View.OnClickListener click) {
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER_HORIZONTAL);
        cell.setClickable(true);
        cell.setContentDescription(label);
        cell.setOnClickListener(click);
        IconView ic = new IconView(this, iconKind);
        cell.addView(ic, new LinearLayout.LayoutParams(dp(30), dp(30)));
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(0xFFFFFFFF);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        tv.setGravity(Gravity.CENTER);
        tv.setShadowLayer(dp(2.8f), 0f, dp(1), 0xE6000000);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(1);
        cell.addView(tv, tlp);
        return cell;
    }

    private void doMy() {
        try { openMy(); } catch (Throwable ignored) {}
    }

    /** v7.1: 「视频源」面板 —— 直接在底栏当前源图标正上方升起一条小面板：5 个平台图标横排一行，
     *  每个图标用浅色圆角边框框住（不带文字、不带标题）；菜单打开时只把视频画面高斯模糊（安卓 12+），
     *  底栏和面板保持清晰；点面板以外的模糊区域 / 返回键关闭。 */
    private void showSourceMenu() {
        try { com.sanhe.sv.net.EikusApi.prewarmCatalog(getApplicationContext()); } catch (Throwable ignored) {}
        if (srcMenuOpen || rootView == null) return;
        // v8.5: 「视频源文件夹」—— 列出全部源（含当前源，当前源那格高亮边框）
        final java.util.ArrayList<String> mPf = new java.util.ArrayList<String>();
        final java.util.ArrayList<String> mLabel = new java.util.ArrayList<String>();
        final java.util.ArrayList<Integer> mIcon = new java.util.ArrayList<Integer>();
        // v9.4: 文件夹按固定槽位顺序排（bv,ks,dy,xhs,wb,x），当前源那格空缺——
        // 例如抖音切小红书后，抖音在文件夹里排第 3 位（它自己的槽位）
        for (int oi = 0; oi < ORDER.length; oi++) {
            int i = ORDER[oi];
            if (i == cur) continue;   // 当前源在底栏，文件夹里不重复显示
            if ("xg4k".equals(PLATFORMS[i])) continue;   // 星光已外移到底栏固定图标，不再放进文件夹
            String pf = PLATFORMS[i];
            mPf.add(pf);
            mLabel.add("dy".equals(pf) ? "抖音" : "ks".equals(pf) ? "快手" : "bv".equals(pf) ? "B站"
                    : "xhs".equals(pf) ? "小红书" : "tx".equals(pf) ? "腾讯视频" : "wb".equals(pf) ? "微博" : "xg4k".equals(pf) ? "星光4K" : "eikus".equals(pf) ? "Eikus" : "X");
            int ic = "dy".equals(pf) ? R.drawable.ic_tab_douyin : "ks".equals(pf) ? R.drawable.ic_tab_kuaishou
                    : "bv".equals(pf) ? R.drawable.ic_tab_bilibili : "xhs".equals(pf) ? R.drawable.ic_tab_xiaohongshu
                    : "tx".equals(pf) ? R.drawable.ic_tab_tencent : "wb".equals(pf) ? R.drawable.ic_tab_weibo : "xg4k".equals(pf) ? R.drawable.ic_tab_pianku : "eikus".equals(pf) ? R.drawable.ic_eikus : R.drawable.ic_tab_x;
            mIcon.add(ic);
        }
        final String[] menuPf = mPf.toArray(new String[0]);
        final String[] menuLabel = mLabel.toArray(new String[0]);
        final int[] menuIcon = new int[mIcon.size()];
        for (int i = 0; i < menuIcon.length; i++) menuIcon[i] = mIcon.get(i);
        final boolean blurOk = android.os.Build.VERSION.SDK_INT >= 31;

        FrameLayout overlay = new FrameLayout(this);
        FrameLayout.LayoutParams olp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        overlay.setLayoutParams(olp);

        // 遮罩：安卓 12+ 几乎全透明（只靠背景高斯模糊）；低版本退到半透明暗色遮罩
        View scrim = new View(this);
        scrim.setBackgroundColor(blurOk ? 0x1A000000 : 0x99000000);
        scrim.setClickable(true);
        scrim.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { dismissSourceMenu(true); } });   // v8.5: 点面板外 = 取消 -> 接着播
        overlay.addView(scrim, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // 小面板：深色半透明圆角条 + 5 个带边框的图标格
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.HORIZONTAL);
        panel.setGravity(Gravity.CENTER_VERTICAL);
        panel.setPadding(dp(8), dp(8), dp(8), dp(8));
        panel.setClickable(true);   // 吃掉面板空白处的点击，只有面板外才关
        GradientDrawable pbg = new GradientDrawable();
        pbg.setColor(0x99202022);
        pbg.setCornerRadius(dp(22));
        pbg.setStroke(Math.max(1, dp(1)), 0x33FFFFFF);
        panel.setBackground(pbg);
        int scrWDp = rootView.getWidth() > 0 ? Math.round(rootView.getWidth() / getResources().getDisplayMetrics().density) : 340;
        int cellsTotal = menuPf.length + 1;
        int cellFit = (scrWDp - 20 - (cellsTotal - 1) * 5) / Math.max(1, cellsTotal);
        final int cell = Math.max(30, Math.min(46, cellFit)), iconSz = Math.max(24, Math.min(38, cell - 8)), gap = 5;   // v8.5: 全部 6 个源都进文件夹，格子略收紧（6*46+5*5+16=317dp，360dp 窄屏也放得下）
        // v1.32: 天气入口放文件夹第一个格子（B站上面/前面）
        {
            FrameLayout wbox = new FrameLayout(this);
            GradientDrawable wbg = new GradientDrawable();
            wbg.setColor(0x14FFFFFF);
            wbg.setCornerRadius(dp(14));
            wbg.setStroke(Math.max(1, dp(1.2f)), 0x99FFFFFF);
            wbox.setBackground(wbg);
            wbox.setClickable(true);
            wbox.setContentDescription("天气");
            TextView wicon = new TextView(this);
            wicon.setText("⛅");
            wicon.setTextSize(24);
            wicon.setGravity(Gravity.CENTER);
            wbox.addView(wicon, new FrameLayout.LayoutParams(dp(iconSz), dp(iconSz), Gravity.CENTER));
            wbox.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
                dismissSourceMenu(false);   // 天气层自己管暂停/恢复，不走菜单恢复
                showWeather();
            } });
            panel.addView(wbox, new LinearLayout.LayoutParams(dp(cell), dp(cell)));
        }
        for (int k = 0; k < menuPf.length; k++) {
            final int kk = k;
            boolean curOn = menuPf[k].equals(PLATFORMS[cur]);
            FrameLayout box = new FrameLayout(this);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(curOn ? 0x33FFFFFF : 0x14FFFFFF);
            bg.setCornerRadius(dp(14));
            bg.setStroke(Math.max(1, dp(curOn ? 2f : 1.2f)), curOn ? 0xFFFFFFFF : 0x99FFFFFF);
            box.setBackground(bg);
            box.setClickable(true);
            box.setContentDescription(menuLabel[k] + (curOn ? "，当前" : ""));
            ImageView iv = new ImageView(this);
            iv.setImageResource(menuIcon[k]);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            box.addView(iv, new FrameLayout.LayoutParams(dp(iconSz), dp(iconSz), Gravity.CENTER));
            box.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
                int idx = -1;
                for (int i = 0; i < TAB_COUNT; i++) if (PLATFORMS[i].equals(menuPf[kk])) { idx = i; break; }
                if (idx >= 0 && idx != cur) {
                    dismissSourceMenu(false);   // v8.5: 确认切换 -> 不恢复旧源，直接切到新源并起播
                    try { com.sanhe.sv.diag.Diag.log("Main", "sourceMenu -> " + menuPf[kk]); } catch (Throwable ignored) {}
                    select(idx);
                } else {
                    dismissSourceMenu(true);    // 点了当前源本身 = 取消文件夹 -> 接着播
                }
            } });
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(dp(cell), dp(cell));
            blp.leftMargin = dp(gap);   // v1.32: 前面有天气格，每格都留间隔
            panel.addView(box, blp);
        }
        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        plp.bottomMargin = bottomInset + dp(ICON_BOTTOM_GAP_DP + BAR_H_DP + 4);   // 正好在底栏当前源图标边框上方
        overlay.addView(panel, plp);

        srcOverlay = overlay;
        srcPanel = panel;
        srcScrim = scrim;
        srcMenuOpen = true;
        rootView.addView(overlay);
        applyMenuBlur();
        // v8.5: 面板打开期间先暂停当前视频；取消（关面板）时再接着播，确认切换则由新源自己起播
        FeedPage cp = pages[cur];
        if (cp != null) cp.pauseForSourceMenu();

        // 出现动画：从底栏位置向上弹出 + 放大 + 淡入
        scrim.setAlpha(0f);
        scrim.animate().alpha(1f).setDuration(180L).start();
        panel.setTranslationY(dp(34));
        panel.setAlpha(0f);
        panel.setScaleX(0.86f); panel.setScaleY(0.86f);
        panel.setPivotX(dp((cell + gap) * cellsTotal / 2f)); panel.setPivotY(dp(cell + 16));
        panel.animate().translationY(0f).alpha(1f).scaleX(1f).scaleY(1f).setDuration(220L)
                .setInterpolator(new android.view.animation.DecelerateInterpolator(1.8f)).start();
    }

    /** v7.1: 收起动画（向下滑出 + 缩小 + 淡出），结束后移除并清掉背景模糊。
     *  v8.5: resumePlay=true 表示「取消」（点面板外 / 返回键）-> 把面板打开时暂停的视频接着播；false 表示确认切换 -> 丢掉暂停标记。 */
    /** 点底栏星光图标弹出：选择片库接口（星光4K + 巨量/暴风/量子等），点某项跳转到该接口的双列片库列表。 */
    void exitXgToVideoFeed() {
        try {
            if (cur >= 0 && cur < pages.length && pages[cur] != null) {
                if (pages[cur].isXgLandscapeNow()) pages[cur].exitLandscapeKeepPlaying();
            }
        } catch (Throwable ignored) {}
        int di = dyTabIndex();
        if (di >= 0 && di != cur) select(di);
        updateBottomIcons();
        animateIcons();
        if (rootView != null) {
            rootView.postDelayed(new Runnable() { @Override public void run() { updateBottomIcons(); } }, 350L);
            rootView.postDelayed(new Runnable() { @Override public void run() { updateBottomIcons(); } }, 750L);
        }
    }

    void showXgLibMenu() {
        if (srcMenuOpen || rootView == null) return;
        final com.sanhe.sv.net.XgApi.Source[] libs = com.sanhe.sv.net.XgApi.SOURCES;
        final boolean blurOk = android.os.Build.VERSION.SDK_INT >= 31;

        FrameLayout overlay = new FrameLayout(this);
        FrameLayout.LayoutParams olp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        overlay.setLayoutParams(olp);

        View scrim = new View(this);
        scrim.setBackgroundColor(blurOk ? 0x1A000000 : 0x99000000);
        scrim.setClickable(true);
        scrim.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { dismissSourceMenu(true); } });
        overlay.addView(scrim, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER_HORIZONTAL);
        panel.setPadding(dp(10), dp(10), dp(10), dp(12));
        panel.setClickable(true);
        GradientDrawable pbg = new GradientDrawable();
        pbg.setColor(0xE6191E2A);
        pbg.setCornerRadius(dp(22));
        pbg.setStroke(Math.max(1, dp(1)), 0x33FFFFFF);
        panel.setBackground(pbg);

        TextView title = new TextView(this);
        title.setText("选择片库接口");
        title.setTextColor(0xE6FFFFFF);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.bottomMargin = dp(10);
        panel.addView(title, tlp);

        int screenW = rootView.getWidth() > 0 ? rootView.getWidth() : getResources().getDisplayMetrics().widthPixels;
        int gap = dp(7);
        int cellW = Math.min(dp(84), (screenW - dp(48) - gap * 3) / 4);
        final int cellH = dp(46);

        LinearLayout row = null;
        for (int k = 0; k < libs.length; k++) {
            if (k % 4 == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER);
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                if (k > 0) rlp.topMargin = dp(8);
                panel.addView(row, rlp);
            }
            final int pick = k;
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setGravity(Gravity.CENTER);
            boolean curSel = (k == com.sanhe.sv.net.XgApi.CURRENT_SOURCE_INDEX && k != 0);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(curSel ? 0x33FFC93C : 0x14FFFFFF);
            bg.setCornerRadius(dp(13));
            bg.setStroke(Math.max(1, dp(1)), curSel ? 0xFFFFC93C : 0x55FFFFFF);
            box.setBackground(bg);
            box.setClickable(true);
            box.setContentDescription(libs[k].name);

            TextView tv = new TextView(this);
            tv.setText(libs[k].name);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            tv.setSingleLine(true);
            tv.setTextColor(curSel ? 0xFFFFC93C : 0xFFFFFFFF);
            if (curSel) tv.setTypeface(null, android.graphics.Typeface.BOLD);
            tv.setGravity(Gravity.CENTER);
            box.addView(tv, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

            box.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
                dismissSourceMenu(false);   // 确认选择：关弹窗，不恢复旧页播放
                int xi = xgTabIndex();
                if (xi < 0) return;
                if (cur != xi) select(xi);   // 切到 xg4k 页（内含片库 View）
                FeedPage p = pages[xi];
                if (p != null) p.openXgSource(libs[pick]);
            } });

            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(cellW, cellH);
            if (k % 4 != 0) blp.leftMargin = gap;
            row.addView(box, blp);
        }

        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        plp.bottomMargin = bottomInset + dp(ICON_BOTTOM_GAP_DP + BAR_H_DP + 4);
        overlay.addView(panel, plp);

        srcOverlay = overlay;
        srcPanel = panel;
        srcScrim = scrim;
        srcMenuOpen = true;
        rootView.addView(overlay);
        applyMenuBlur();
        FeedPage cp = pages[cur];
        if (cp != null) cp.pauseForSourceMenu();

        scrim.setAlpha(0f);
        scrim.animate().alpha(1f).setDuration(180L).start();
        panel.setTranslationY(dp(34));
        panel.setAlpha(0f);
        panel.setScaleX(0.9f); panel.setScaleY(0.9f);
        panel.animate().translationY(0f).alpha(1f).scaleX(1f).scaleY(1f).setDuration(220L)
                .setInterpolator(new android.view.animation.DecelerateInterpolator(1.8f)).start();
    }

    /** v1.32: 打开天气全屏层（暂停当前视频，关闭时恢复）。 */
    private void showWeather() {
        if (weatherView != null || rootView == null) return;
        FeedPage cp = pages[cur];
        if (cp != null) cp.pauseForSourceMenu();
        weatherView = new WeatherView(this, new WeatherView.OnClose() {
            @Override public void onClose() { hideWeather(); }
        });
        rootView.addView(weatherView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        weatherView.setAlpha(0f);
        weatherView.animate().alpha(1f).setDuration(200L).start();
        try { com.sanhe.sv.diag.Diag.log("Main", "weather open"); } catch (Throwable ignored) {}
    }

    private void hideWeather() {
        if (weatherView == null) return;
        final WeatherView wv = weatherView;
        weatherView = null;
        wv.destroy();
        wv.animate().alpha(0f).setDuration(170L).withEndAction(new Runnable() {
            @Override public void run() {
                try { rootView.removeView(wv); } catch (Throwable ignored) {}
            }
        }).start();
        FeedPage cp = pages[cur];
        if (cp != null) cp.resumeAfterSourceMenu();
    }

    private void dismissSourceMenu(boolean resumePlay) {
        if (!srcMenuOpen) return;
        srcMenuOpen = false;
        FeedPage cp = pages[cur];
        if (cp != null) { if (resumePlay) cp.resumeAfterSourceMenu(); else cp.clearMenuPause(); }
        final FrameLayout overlay = srcOverlay;
        final View panel = srcPanel, scrim = srcScrim;
        srcOverlay = null; srcPanel = null; srcScrim = null;
        if (overlay == null) { clearMenuBlur(); return; }
        if (panel != null) {
            panel.animate().translationY(dp(34)).alpha(0f).scaleX(0.9f).scaleY(0.9f).setDuration(170L)
                    .setInterpolator(new android.view.animation.AccelerateInterpolator(1.4f)).start();
        }
        if (scrim != null) scrim.animate().alpha(0f).setDuration(170L).start();
        overlay.postDelayed(new Runnable() { @Override public void run() {
            try { rootView.removeView(overlay); } catch (Throwable ignored) {}
            clearMenuBlur();
        } }, 180L);
    }

@Override public void onBackPressed() {
        if (weatherView != null) { hideWeather(); return; }
        if (srcMenuOpen) { dismissSourceMenu(true); return; }
        FeedPage cp = (cur >= 0 && pages != null && cur < pages.length) ? pages[cur] : null;
        boolean winLand = host != null && host.getWidth() > 0 && host.getHeight() > 0 && host.getWidth() > host.getHeight();
        // 横屏播放时点击返回：切回竖屏继续播放当前影片（不回片库列表、不切视频流）
        if (cp != null && (winLand || cp.isXgLandscapeNow())) {
            cp.exitLandscapeKeepPlaying();
            updateBottomIcons();
            return;
        }
        if (isXgTabSelected()) {
            // 竖屏播放片库时返回 -> 上一级片库列表；已在片库列表再返回 -> 视频流
            if (cp != null && cp.onHostBackPressed()) return;
            int di = dyTabIndex();
            if (di >= 0 && di != cur) { select(di); updateBottomIcons(); return; }
        }
        super.onBackPressed();
    }

    /** v7.1: 安卓 12+ 把视频画面（host）做高斯模糊；菜单面板和底栏是兄弟视图，保持清晰。低版本只靠遮罩。 */
    private void applyMenuBlur() {
        if (android.os.Build.VERSION.SDK_INT < 31 || host == null) return;
        try {
            host.setRenderEffect(android.graphics.RenderEffect.createBlurEffect(60f, 60f, android.graphics.Shader.TileMode.CLAMP));
        } catch (Throwable ignored) {}
    }

    private void clearMenuBlur() {
        if (android.os.Build.VERSION.SDK_INT < 31 || host == null) return;
        try { host.setRenderEffect(null); } catch (Throwable ignored) {}
    }

    private void animateIcons() {
        if (clearScreen) {
            positionClearCell(sideways, rootView != null ? rootView.getHeight() : 0);
            applyClearBottomRules();
            return;
        }
        if (iconViews == null || bottomIcons == null) return;
        int di = dyTabIndex();
        for (int i = 0; i < TAB_COUNT; i++) {
            ImageView iv = iconViews[i];
            if (iv == null) continue;
            if (i == di) {
                float tx = -slotDx(slotOf(di));   // 抵消槽位偏移 -> 抖音图标精确居中在底栏中心
                iconTx[i] = tx; iconAlpha[i] = 1f; iconScale[i] = 1f; iconRingA[i] = 0f;
                iv.setVisibility(View.VISIBLE);
                iv.setTranslationX(tx);
                iv.setAlpha(1f);
                iv.setScaleX(1f); iv.setScaleY(1f);
            } else {
                iconTx[i] = 0f; iconAlpha[i] = 0f; iconScale[i] = 1f; iconRingA[i] = 0f;
                iv.setVisibility(View.GONE);
                iv.setAlpha(0f);
                iv.setScaleX(1f); iv.setScaleY(1f);
            }
        }
        if (xgBarIcon != null && !sideways) {
            xgBarIcon.setVisibility(View.VISIBLE);
            xgBarIcon.setAlpha(1f);
            xgBarIcon.setScaleX(1f); xgBarIcon.setScaleY(1f);
        }
        if (splashGone) { if (bottomIcons != null) bottomIcons.bringToFront(); if (clearCell != null) clearCell.bringToFront(); }
        if (tabSpinner != null) { tabSpinner.setTranslationX(0f); tabSpinner.bringToFront(); }
        if (tabPaused != null) { tabPaused.setTranslationX(0f); tabPaused.bringToFront(); }
        positionClearCell(sideways, rootView != null ? rootView.getHeight() : 0);
        if (isXgTabSelected()) {
            if (bottomIcons != null) bottomIcons.setVisibility(View.GONE);
            if (clearCell != null) clearCell.setVisibility(View.GONE);
            if (tabSpinner != null) tabSpinner.setVisibility(View.GONE);
            if (tabPaused != null) tabPaused.setVisibility(View.GONE);
        } else {
            if (bottomIcons != null && !sideways) {
                bottomIcons.animate().cancel();
                if (bottomIcons.getVisibility() != View.VISIBLE) bottomIcons.setVisibility(View.VISIBLE);
                if (bottomIcons.getAlpha() < 0.99f) bottomIcons.setAlpha(1f);
            }
        }
            applyClearBottomRules();
}

    private void applyIconFrame(float t, float[] fromTx, float[] fromA, float[] fromS, float[] fromR,
                                float[] toTx, float[] toA, float[] toS, float[] toR) {
        for (int i = 0; i < TAB_COUNT; i++) {
            ImageView iv = iconViews[i];
            if (iv == null) continue;
            iconTx[i] = fromTx[i] + (toTx[i] - fromTx[i]) * t;
            iconAlpha[i] = fromA[i] + (toA[i] - fromA[i]) * t;
            iconScale[i] = fromS[i] + (toS[i] - fromS[i]) * t;
            iconRingA[i] = fromR[i] + (toR[i] - fromR[i]) * t;
            iv.setTranslationX(iconTx[i]);
            iv.setAlpha(iconAlpha[i]);
            iv.setScaleX(iconScale[i]);
            iv.setScaleY(iconScale[i]);
            if (ringViews[i] != null) {
                ringViews[i].setTranslationX(iconTx[i]);
                ringViews[i].setScaleX(iconScale[i]);   // v6.5: 白圈跟着选中图标一起放大（同心）
                ringViews[i].setScaleY(iconScale[i]);
            }
            if (iconRings[i] != null) iconRings[i].setAlpha(Math.max(0, Math.min(255, Math.round(iconRingA[i] * 255))));
        }
        // v6.5: 加载圈 / 暂停标记固定贴在最靠近当前选中格的位置（槽位固定之后不能再写死 slot 1）
        float curDx = 0f;   // v8.8: 加载圈 / 暂停标记贴居中的抖音图标
        if (tabSpinner != null) tabSpinner.setTranslationX(curDx);
        if (tabPaused != null) tabPaused.setTranslationX(curDx);
    }

    @Override public void onUserInteraction() {
        super.onUserInteraction();
        Awake.onUserInteraction(this);
    }

    @Override protected void onResume() {
        super.onResume();
        com.sanhe.sv.diag.Diag.log("Main", "onResume tab=" + cur);
        Awake.onResume(this);
        // v4.4: back from the background → look at the clipboard again (a fresh link starts playing right away)
        // v4.6: never on the very first resume — the launch screen is still up, its end action does the cold read
        if (!firstShow && splashGone) checkClipboard(false);
        if (pages[cur] != null && !firstShow) pages[cur].onShow();
        firstShow = false;
        uiTick.removeCallbacks(tickRun);
        uiTick.postDelayed(tickRun, 600);
        if (splash != null) { uiTick.removeCallbacks(splashPoll); uiTick.post(splashPoll); }
        if (pages[cur] != null) pages[cur].syncHostIndicators();
        // v8.1: orientation is manual only — re-apply whatever the viewer chose (upright unless 切换横屏 was tapped)
        Orientation.apply(this, wantLandscape);
        updateBottomIcons();
        refreshDySearchProbe();        // v5.5: 回到前台 / 从设置页登录回来 -> 重新判定小抖放大镜
    }

    @Override protected void onStart() {
        super.onStart();
        exitBackgroundNetworkBlock();
    }

    @Override protected void onStop() {
        super.onStop();
        enterBackgroundNetworkBlock();
    }

    private void enterBackgroundNetworkBlock() {
        if (!com.sanhe.sv.SvApp.IN_BACKGROUND) {
            com.sanhe.sv.SvApp.IN_BACKGROUND = true;
            try { com.sanhe.sv.diag.Diag.log("Net", "app -> background: stop upload/download/prefetch/play streams"); } catch (Throwable ignored) {}
        }
        for (FeedPage p : pages) if (p != null) p.onAppBackgroundStop();
    }

    private void exitBackgroundNetworkBlock() {
        if (com.sanhe.sv.SvApp.IN_BACKGROUND) {
            com.sanhe.sv.SvApp.IN_BACKGROUND = false;
            try { com.sanhe.sv.diag.Diag.log("Net", "app -> foreground: resume network tasks"); } catch (Throwable ignored) {}
        }
        for (FeedPage p : pages) if (p != null) p.onAppForegroundResume();
    }

    @Override protected void onPause() {
        super.onPause();
        Awake.onPause(this);
        uiTick.removeCallbacks(tickRun);
        uiTick.removeCallbacks(splashPoll);
        for (FeedPage p : pages) if (p != null) p.onHide();
        // v8.1: 离开播放页（去设置/我的等）时把方向策略交还系统
        if (wantLandscape) { wantLandscape = false; }
        Orientation.restore(this);
    }

    @Override protected void onDestroy() {
        com.sanhe.sv.SvApp.IN_BACKGROUND = false;
        super.onDestroy();
        uiTick.removeCallbacks(splashPoll);
        for (FeedPage p : pages) if (p != null) p.destroy();
    }

    @Override public void openMy() {
        startActivity(new Intent(this, LikedActivity.class));
    }

    @Override public void onOrientationHint(boolean landscape) {
        wantLandscape = landscape;
        Orientation.apply(this, landscape);
    }


    // ---------------- v3.5: clipboard link -> play right away ----------------
    // v4.4: no longer launch-only — the clipboard is read again every time the app returns to the foreground
    // (onResume + window focus), so a link copied in another app opens as soon as you switch back.
    private boolean clipFocused = false;      // window has focus (Android 10+ only hands out the clipboard to the focused app)
    private boolean clipBusy = false;         // a link is being resolved in the background right now
    private boolean clipLaunch = true;        // the first clipboard read after a cold start (its failure toast says so)
    private String clipPendingSig = "";       // signature of the link being resolved

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        clipFocused = hasFocus;
        if (!hasFocus) return;
        // v4.6: cold start does NOT read on the first focus — it waits until the launch screen has slid away
        // (see dismissSplash). Only a return from the background reads right here.
        if (splash == null && splashGone) checkClipboard(clipLaunch);
    }

    /** v4.6: cold start — called once, right after the launch screen finished leaving the screen. */
    private void checkColdClipboard() {
        if (!clipLaunch) return;
        if (!clipFocused) return;          // no window focus yet: onWindowFocusChanged will pick it up
        checkClipboard(true);
    }

    /**
     * Looks at the clipboard for a 抖音 / 快手 / B站 video link. A link opens straight in the portrait player;
     * no link, nothing readable, or a link that cannot be resolved leaves whatever is on screen untouched.
     * The same link is never handled twice, so returning to the app while the clip it opened is still on
     * screen (playing or paused by hand) does nothing.
     */
    private void checkClipboard(final boolean fromLaunch) {
        if (clipBusy) return;
        if (fromLaunch) clipLaunch = false;      // v4.6: the cold-start read is a one-shot
        String text = "";
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            android.content.ClipData cd = cm == null ? null : cm.getPrimaryClip();
            if (cd != null && cd.getItemCount() > 0) {
                CharSequence cs = cd.getItemAt(0).coerceToText(this);
                text = cs == null ? "" : cs.toString();
            }
        } catch (Throwable ignored) { return; }
        if (text.isEmpty()) return;
        final com.sanhe.sv.net.ClipLink.Found f = com.sanhe.sv.net.ClipLink.detect(text);
        if (f == null) return;
        String u = f.url == null ? "" : f.url;
        int q = u.indexOf('?');
        if (q >= 0) u = u.substring(0, q);
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        final String sig = f.platform + ":" + (f.id == null || f.id.isEmpty() ? "" : f.id) + ":" + u;
        final android.content.SharedPreferences sp = getSharedPreferences("clip_link", MODE_PRIVATE);
        String last = sp.getString("last", "");
        if (sig.equals(last) || sig.equals(clipPendingSig)) return;      // this very link is already on screen / being opened
        sp.edit().putString("last", sig).apply();
        clipPendingSig = sig;
        clipBusy = true;
        if (pages[cur] != null) { pages[cur].pauseForSourceMenu(); pages[cur].hideAuthorRow(); }
        android.widget.Toast.makeText(this, "正在解析剪贴板链接…", android.widget.Toast.LENGTH_SHORT).show();
        com.sanhe.sv.diag.Diag.log("Clip", "clipboard text len=" + text.length() + " link=" + f.platform + " launch=" + fromLaunch);
        new Thread(new Runnable() { @Override public void run() {
            final com.sanhe.sv.model.Item it = com.sanhe.sv.net.ClipLink.resolve(f);
            com.sanhe.sv.diag.Diag.log("Clip", "resolve " + f.platform + " -> " + (it != null));
            runOnUiThread(new Runnable() { @Override public void run() {
                clipBusy = false;
                if (isFinishing() || isDestroyed()) return;
                if (it == null) {
                    android.widget.Toast.makeText(MainActivity.this, fromLaunch ? "链接解析失败，已进入主界面" : "链接解析失败", android.widget.Toast.LENGTH_SHORT).show();
                    if (pages[cur] != null) pages[cur].resumeAfterSourceMenu();
                    return;
                }
                try {
                    if (it.isImageNote()) {
                        // v17.62: 图文笔记直接打开图片浏览，不能先插入视频流（playUrl 为空会被当坏视频跳过）
                        // v17.64: 关闭图片浏览后恢复底层视频（打开前已 pauseForSourceMenu）
                        ImageNoteDialog.show(MainActivity.this, it, new Runnable() {
                            @Override public void run() {
                                if (pages[cur] != null) pages[cur].resumeAfterSourceMenu();
                            }
                        });
                    } else if (pages[cur] != null && pages[cur].insertClipAndPlay(it)) {
                        // v16.19: 插入视频流，不叠层
                    } else {
                        PlayDialog.show(MainActivity.this, it);
                    }
                }
                catch (Throwable t) { android.widget.Toast.makeText(MainActivity.this, "链接解析失败", android.widget.Toast.LENGTH_SHORT).show(); }
            }});
        }}, "clip-link").start();
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != 41) return;
        boolean granted = grantResults != null && grantResults.length > 0 && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED;
        if (cur >= 0 && cur < pages.length && pages[cur] != null) pages[cur].onStoragePermissionResult(granted);
    }
}
