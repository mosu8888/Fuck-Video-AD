package com.sanhe.sv.ui;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.DialogInterface;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkRequest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.ColorMatrix;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import com.sanhe.sv.data.Downloader;
import com.sanhe.sv.data.Prefetcher;
import com.sanhe.sv.data.Store;
import com.sanhe.sv.feed.FeedManager;
import com.sanhe.sv.model.Item;
import com.sanhe.sv.net.DouyinApi;
import com.sanhe.sv.net.KsApi;
import com.sanhe.sv.net.MediaUrls;
import com.sanhe.sv.net.NetState;
import com.sanhe.sv.net.UrlRefresh;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * One vertical feed for a single platform.
 *
 * Layout: [ peekLayer (neighbour preview) ] underneath [ content (current page) ].
 * Dragging moves both layers with the finger so the next/previous clip (or its
 * loading placeholder) slides in from the edge; releasing snaps with an easing
 * animation (settle to the neighbour, or spring back).
 */
public class FeedPage extends FrameLayout implements FeedManager.Callback {
    /** Author / title: plain white text with a black outline, no background box (legible on dark and bright footage alike). */
    private static final int AUTHOR_TEXT = 0xFFFFFFFF;

    public interface Host {
        void openMy();
        /** True = the clip on screen is a landscape video, the screen may turn sideways (if auto-rotate is on). */
        void onOrientationHint(boolean landscape);
        /** v2.9: true when the host draws the loading spinner on its bottom platform-icon row instead of the page centre. */
        default boolean showsLoadingInIconBar() { return false; }
        /** v2.9: called whenever the "clip not on screen yet / loading" state changes. */
        default void onLoadingState(boolean loading) {}
        /** v3.0: true when the host draws the pause mark on its bottom selected icon instead of the page centre. */
        default void onPausedState(boolean paused) {}
    }

    public final String platform;
    /** Active queue: the video feed, or the live-room list while liveMode (v3.2) is on. */
    public FeedManager mgr;
    private FeedManager videoMgr, liveMgr;       // v3.2: 抖音 tab keeps a second, manually-driven queue for live rooms
    private boolean liveMode = false;
    private LinearLayout liveCell, downloadCellL, commentCellL;
    private IconView liveIcon;
    private IconView autoIcon;
    private LinearLayout autoCell;   // v12.3: 自动上滑开关
    private boolean autoSwipe = false;
    // v17.0: 腾讯会员内容的试看提示 —— 服务端只发 180 秒片段时显示「会员内容 · 试看 N 秒」，放完自动滑下一条
    private int previewHintSec = 0;
    private String previewHintKey = "";
    private Runnable previewSkip;
    private String lastAutoKey = "";
    private TextView liveLabel;
    // v3.4: live-room info split out of the title — viewer count above 很赞 (right column), quality above 看直播/看视频 (left column)
    private TextView liveCountView, liveQualityView;
    // v5.5: 清晰度「切换」按钮 —— 左列「看视频」正上方的同款图标 + 文字格（同一列、同一个圆角框、同尺寸同字号），点击循环切换清晰度
    private LinearLayout qualityCell;
    private List<String> urlLabels = new ArrayList<>();
    // v6.3: 清晰度菜单的线路分组（线路一 / 线路二 …），每条线路内已按分辨率去重
    private List<com.sanhe.sv.net.Quality.Line> qLines = new ArrayList<>();
    private int qLine = 0;
    private boolean liveQualitySwitchable = false;
    private boolean liveUserSwitch = false;
    private int liveSwitchTries = 0;
    private String liveCountText = "", liveQualityText = "";
    private int leftBarH = 0;
    private final Host host;
    private final Store store;
    private final Handler main = new Handler(Looper.getMainLooper());

    private DouyinApi dyApi;
    private KsApi ksApi;

    // layers
    private FrameLayout content;       // current page (video + all chrome)
    private FrameLayout peekLayer;     // neighbour preview sitting behind content
    private ImageView peekCover;
    private TextView peekAuthor, peekTitle, peekHint;
    // v3.4: true when the clip on screen / the neighbour has real title text — no text, no title box (frame included)
    private boolean titleHasText = false, peekTitleHasText = false;
    private CircleImageView peekAvatar;
    private LinearLayout peekAuthorRow;

    // current page views
    private ImageView cover;
    private CropVideoView video;
    private VideoReflectionView refl;      // v5.0: blurred mirror under a landscape clip (portrait window only)
    private boolean reflRunning = false;
    private LinearLayout stateBox;
    private String xhsLastCookie = "";      // v4.8: cookie seen on the last 小红书 onShow()
    private TextView stateText;
    private TextView reloginBtn;          // v6.0: xhs need-login shortcut
    private TextView loadHint;      // v5.1: 启动骨架占位文字（加载第一批时显示在画面中央，不挡手势）
    private FrameLayout loadBadge;      // centre spinner in a white translucent rounded box (no text)
    private FrameLayout peekLoadBadge;  // same badge on the neighbour placeholder while the next batch loads
    private TextView authorView;
    private LinearLayout authorRow;
    private CircleImageView authorAvatar;
    private TextView titleView;
    private static final int TITLE_FOLD_LINES = 3;   // v7.4: 标题折叠最多显示 3 行，超出省略号（点一下可展开全文）
    private boolean titleExpanded = false;          // v3.5: tapped open (whole caption) vs. folded to a few lines
    private boolean titleScrollDrag = false;        // v3.5: dragging inside an unfolded caption that is taller than its cap
    private float titleScrollStartY = 0, titleScrollLastY = 0;
    private TextView moreText;
    // v3.4: 很赞 / 评论 / 垃圾 / 我的 / 下载 all live on the root layer (likeBar, fixedBar, leftBar) and never move;
    // peekLikeBar is kept only for layout measurements and stays INVISIBLE.
    private LinearLayout likeBar;       // inside content: 很赞 + 评论 of the clip on screen
    private LinearLayout peekLikeBar;   // inside peekLayer: 很赞 + 评论 of the neighbour clip
    private LinearLayout fixedBar;      // root level right: 垃圾 (never translates)
    private LinearLayout leftBar;       // v2.8 root level left: 我的 / 下载 (never translates)
    private View rightFrame;            // v3.2 hairline frame around the whole right-hand column (很赞 / 评论 + 垃圾)
    private int likeBarH = 0;           // measured height of likeBar (很赞 / 评论 cells)
    private IconView likeIcon, dislikeIcon, commentIcon, personIcon, downloadIcon;
    private IconView peekLikeIcon, peekCommentIcon;
    private TextView likeLabel, commentLabel;
    private TextView peekLikeLabel, peekCommentLabel;
    private int fixedBarH = 0;          // measured height of fixedBar: likeBar sits directly above it
    // quality tiers for the current clip, best first (Douyin only: 1080p -> 720p -> 540p)
    private List<String> urlCandidates = new ArrayList<>();
    private int urlIdx = 0;
    // v2.2 prefetch cache: next clips downloaded in the background, old ones deleted as we swipe on
    private Prefetcher prefetcher;
    // v8.0: ready-race —— 进入/切条时，接下来最多 6 条同时预加载；哪条先落地（本地文件完整）就立刻切去播哪条
    private boolean raceActive = false;
    private String raceKey = null;
    private long raceStartAt = 0;
    private Runnable raceTick = null;
    private static final int RACE_MAX_ITEMS = 6;
    private static final long RACE_TIMEOUT_MS = 2600;
    private boolean playingCached = false;      // current clip is playing from the local prefetch file
    private static final int AVATAR_DP = 24;   // v3.5: avatar inside the 灵动岛 capsule
    private static final int ISLAND_PAD_DP = 5;   // v3.8: capsule left/right padding — avatar inset from the left rim == name inset from the right rim
    private static final int AVATAR_GAP_DP = 7;   // v3.8: gap between the avatar and the author name
    private static final int ISLAND_H_DP = 34; // v3.5: 灵动岛 capsule height (full round ends, radius = height / 2)
    private static final int BAR_INSET_DP = 13;  // v4.2: progress line inset from both capsule ends — 13dp keeps the rounded tip inside the 17dp-radius outline
    private static final int COL_ICON_DP = 26; // v3.5: side column glyph size (was 32dp)
    private static final float COL_LABEL_SP = 10.5f;   // v3.5: side column caption size (was 12sp)
    private Item pendingDl = null;              // clip waiting for the storage permission (Android 9 and older)
    private static final int REQ_STORAGE = 41;
    private View frameMask;      // black overlay between the video surface and the cover: hides the previous clip until the new one paints
    private boolean videoError = false;
    private BurstView burstView;
    // v7.8: in-app 「赞啦」 bubble that pops right above the like icon (was a system Toast at the screen bottom)
    private TextView likeToastView;
    private Runnable likeToastHideRun;
    private IconView playOverlay;
    private FrameLayout progressTrack;
    private View progressFill;   // long playback progress bar directly under the title (v2.2)
    private TextView zoomResetBtn;  // left-side "还原" pill, only visible while the picture is zoomed in
    private LinearLayout rotateBtn;   // v8.1: 「切换横屏」 capsule — portrait: centred under the picture; landscape: far left
    private TextView rotateTxt;
    private ImageView rotateIco;
    private boolean manualLand = false;   // v8.1: landscape is manual only (no auto-rotate); toggled by rotateBtn
    private int contentW = 0;
    private int progressPct = 0;                // 0..1000, kept so the bar survives the bind/next hand-off
    private boolean progressShown = false;      // v4.0: the bar is only revealed once the clip really paints its first frame (250 ms fade-in)
    // v4.0: 3 s prefetch gate — nothing is downloaded for the next clips until the clip on screen has played 3 s;
    // swiping on earlier cancels the timer and keeps the gate shut (the new clip then has to earn its own 3 s).
    private boolean prefetchGateOpen = false;
    private long swipeAt = 0;             // v8.2: 上次上滑/切条的时刻，用来记「上滑→出首帧」耗时
    // v8.3: 慢起播诊断 —— 记下这一条走的起播路径和换档次数，首帧超过 1.5 s 时单独写一行 SLOW 日志（含原因）
    private String lastPath = "";
    private int tierTimeouts = 0;
    private static final long SLOW_FIRST_FRAME_MS = 1500L;
    private static final long FAST_TIER_TIMEOUT_MS = 3500L;   // v8.3: 未缓存直连时首档 3.5 s 没出帧就换下一档（原来是干等 10 s）
    private Runnable prefetchGateTask;
    // v4.0: 10 s load timeout report (one error_*.txt per load attempt, only when the first frame never arrived)
    private static final long LOAD_TIMEOUT_MS = 2500L;   // v12.9: 首档没出帧 4s 就换档，不再等 10s
    private Runnable loadTimeoutTask;
    private boolean loadTimeoutLogged = false;
    // v6.2: 直播加载失败后的明确提示（不再无限转圈）——失败的是哪间房 / 原因 / 已尝试档位
    private String liveFailKey = null;
    private String liveFailMsg = "";
    private int liveTries = 0;
    private static final long LIVE_LOAD_TIMEOUT_MS = 3300L;   // v8.5: 直播每档 3.3s（2.5s 太短，CDN 拉 m3u8 实测 3.6~9.2s，还没播就被切走）
    private long loadStartedAt = 0;
    private String lastPlayerError = "";
    // v5.0 cellular-data guard: ONE 是 per mobile session — after that no more questions until Wi-Fi → mobile again.
    // 否 / no answer at all (back key, tap outside, tab hidden, timeout) = no playback, no prefetch, no feed request.
    private boolean mobileBlocked = false;      // no consent yet / declined: paused, prefetch stopped, feed on hold
    private boolean mobileAsking = false;       // question dialog is on screen
    private boolean mobileOk = false;           // viewer tapped 是 on mobile data: stays true for the rest of this mobile session
    private boolean mobileHoldAtStart = false;  // held before any source was handed to the player (nothing loaded / parsed yet)
    private boolean lastMobile = false;         // previous transport state, to notice a Wi-Fi → mobile switch
    private boolean pausedByGate = false;       // pause came from the guard, not from a tap
    private AlertDialog mobileDialog;
    private static final long MOBILE_ASK_TIMEOUT_MS = 15000L;   // v5.0: no answer in 15 s = not agreed
    private final Runnable mobileAskTimeout = new Runnable() { @Override public void run() {
        if (!mobileAsking) return;
        mobileAsking = false;
        AlertDialog d = mobileDialog;
        mobileDialog = null;
        if (d != null) { try { d.dismiss(); } catch (Throwable ignored) {} }
        denyMobile();                                    // v5.0: unanswered = no playback, no prefetch
    }};
    // v2.4 unplayable watchdog: 20 s without a first frame -> toast and skip to the next clip
    private static final long WATCHDOG_MS = 20000L;
    private static final long LIVE_WATCHDOG_MS = 12500L;   // v8.5: 7s 自动跳下一间太快（用户刚点进就“失败已跳过”）；交给分档超时在 ~10s 内给明确结果
    private Runnable watchdog;
    private long watchdogDeadline = 0;
    private final HashSet<String> badKeys = new HashSet<>();   // clips that failed to start; never replayed
    // v3.5: expired-link recovery (403/404, player error, stream cut -> new link, resume where it stopped)
    private static final int MAX_URL_RETRIES = 3;              // link refreshes per clip before giving up
    private final HashMap<String, Integer> urlRetries = new HashMap<>();
    private boolean refreshing = false;                        // a link refresh for showingKey is in flight
    private int resumeMs = 0;                                  // position the next setSource should start from
    private com.sanhe.sv.ui.XgCatalogView xgCatalog;
    private FrameLayout xgBackBtn;
    private FrameLayout landBar;
    private View landBarFill;
    private LinearLayout xgEpCell;
    private FrameLayout xgResumeBtn;
    private android.app.Dialog xgEpDlg;
    private boolean xgCatalogShowing = true;
    private volatile boolean xgPicking = false;
    private boolean xgTimeoutExtended = false;
    private int lastPosMs = 0;                                 // last playback position reported by the ticker
    private int skipGuard = 0;
    private final HashMap<String, Integer> resumeByKey = new HashMap<>();   // v5.0: 剪贴板插入后，回到上一条时接着上次的进度
    private ConnectivityManager.NetworkCallback netCb;
    private boolean netWatching = false;

    // state
    private String showingKey = null;
    private boolean visible = false;
    private boolean userPaused = false;
    private boolean menuPausedByUs = false; // v8.5: 「视频源」面板打开造成的临时暂停（面板关闭就续播，不算用户暂停）
    private boolean playBadgeShown = false;  // v8.5: 中央/底部播放徽标此刻是否处于显示（暂停）态 -> 只在状态变化时播入场/退场动画
    private boolean bgWasPlaying = false;   // v5.2: the clip was playing when the app went to the background -> resume on return
    private boolean bgUserPaused = false;  // v6.3: the user had paused on purpose before hiding -> stay paused on return
    private boolean resumePending = false; // v6.3: resume watchdog (after returning to the foreground)
    private int resumeTries = 0;
    private boolean frameShown = false;   // current clip has already painted its first frame
    private boolean buffering = false;    // player reports buffering
    private int bottomInset = 0;
    private int topInset = 0;
    private int leftInset = 0;
    private int rightInset = 0;
    private int bottomReserve = 0;   // extra space kept clear at the lower-left for the host's platform icons
    private int titleLift = 0;       // v4.4: extra upward lift for the title box only (search playback: clears the floating platform icon)
    private int bottomBarGap = -1;   // v3.7: host's bottom bar frame starts this far above the bottom inset (-1 = unknown)
    // right-hand action column, kept so it can shrink into a compact column on a landscape screen
    private final List<LinearLayout> cells = new ArrayList<>();
    private boolean compactBar = false;
    private boolean peekHintWanted = false;     // the neighbour placeholder wants its loading words shown (portrait only)
    private boolean landscapeNow = false;      // v2.5: sideways screen -> text overlays hidden, video kept inside the system bars

    // drag state
    private int touchSlop;
    private VelocityTracker vt;
    private boolean dragging = false;
    private boolean animating = false;
    private boolean peekUp = false;
    private boolean peekPrepared = false;
    private boolean peekHasItem = false;
    private boolean pendingAdvance = false;
    private boolean zooming = false;                  // >=2 fingers down: pinch zoom owns the gesture
    // v4.4: small caption directly under the top progress capsule (2.5x speed notice / drag-to-seek time)
    private TextView hintView;
    private boolean boosting = false;                 // long-press on the picture: 2.5x while the finger stays down
    private boolean speedHolding = false;             // v6.7: 长按倍速期间忽略上下滑动（不拖动、不切换），松手才恢复
    private boolean downOnAuthor = false;             // this gesture started on the author capsule
    private boolean scrubActive = false;              // horizontal drag on the picture = drag the progress line
    private int scrubStartPct = 0, scrubPct = 0, scrubDurMs = 0;
    private static final float BOOST_SPEED = 2.5f;
    private static final float SCRUB_SPAN = 0.8f;     // a drag of 80% of the screen width covers the whole clip
    private float lastSpan = 0f;                      // finger distance at the previous pinch event (px)
    private float zoomLastFx = 0f, zoomLastFy = 0f;   // v7.8: focal point of the previous pinch event (two-finger drag = pan)
    private boolean zoomHasFocus = false;
    private float downX, downY;
    private long downT;

    // v2.5: author profile page mode + clip we started from (its own replay is always allowed once)
    private boolean profileMode = false;
    /**
     * v5.9: author-works playback (opened from the works list page) keeps profileMode's "no watched filter /
     * original order" behaviour but DOES show the top author capsule (avatar + name + progress line).
     */
    public boolean showAuthorPill = false;
    /** v5.9: when set, tapping the author capsule runs this instead of opening the author's page (→ back to the works list). */
    public Runnable onAuthorPillTap = null;
    private String seedKey = "";
    // v5.3: 冷启动快启 —— 上一次出过画面的那条视频 + 起播地址（本机缓存，30 分钟内有效）
    private static final long QUICK_START_MS = 30L * 60 * 1000;
    private String lastHandedUrl = "";
    private boolean quickSeeded = false;
    private boolean dyMain = false;      // v3.2: the 小抖 tab's own home feed (video + live toggle live here)
    private boolean liveTab = false;     // v3.4: 小抖 / 小快 / 小B home feeds all get a 看直播 toggle

    public FeedPage(Context ctx, String platform, Host host) {
        this(ctx, platform, host, false);
    }

    public FeedPage(Context ctx, String platform, Host host, boolean initialSplashHold) {
        this(ctx, platform, host, null, null, false, "", initialSplashHold);
    }

    /**
     * @param seed optional clip to start from (a liked video the viewer tapped); swiping up
     *             continues with that platform's live feed.
     */
    public FeedPage(Context ctx, String platform, Host host, Item seed) {
        this(ctx, platform, host, seed, null, false, "");
    }

    /**
     * v2.5: full constructor. A non-null custom source replaces the platform recommendation feed
     * (used by the author profile page); profileMode hides the author pill and skips the
     * "already watched" filter so an author's whole listing stays browsable.
     */
    public FeedPage(Context ctx, String platform, Host host, Item seed, FeedManager.Source customSrc, boolean profileMode, String prefetchNs) {
        this(ctx, platform, host, seed, customSrc, profileMode, prefetchNs, false);
    }

    public FeedPage(Context ctx, String platform, Host host, Item seed, FeedManager.Source customSrc, boolean profileMode, String prefetchNs, boolean initialSplashHold) {
        super(ctx);
        this.platform = platform;
        this.host = host;
        this.store = Store.get(ctx);
        this.profileMode = profileMode;
        this.splashHold = initialSplashHold;   // 必须在 build/feed/render 之前就生效
        dyMain = "dy".equals(platform) && customSrc == null && !profileMode && seed == null;
        liveTab = false;   // v17.63: 用户要求去掉「看直播」，入口与直播队列都不再启用（代码保留）
        setBackgroundColor(Color.BLACK);
        setClickable(true);
        {
            long bt = SystemClock.uptimeMillis();
            build();
            if (initialSplashHold && video != null) video.setLaunchHold(true);
            com.sanhe.sv.diag.Diag.boot("page built " + platform + " in " + (SystemClock.uptimeMillis() - bt) + "ms");
        }
        FeedManager.Source src;
        if (customSrc != null) {
            src = customSrc;
        } else if ("dy".equals(platform)) {
            final DouyinApi api = new DouyinApi();
            // v4.8: cookie captured by the in-app WebView login (empty string = guest)
            api.setCookie(com.sanhe.sv.auth.Cookies.header("dy"));
            dyApi = api;
            src = new FeedManager.Source() { @Override public List<Item> rawBatch() throws Exception {
                // v5.0: 登录后优先用隐藏 WebView 打开已登录的抖音推荐页，截获页面自己签名的 tab/feed 响应
                //（跟账号兴趣相关）；截不到/超时就退回下面的通用 tab/feed，并写日志。
                if (!com.sanhe.sv.net.DouyinApi.category.isEmpty()) return api.feed();
                if (com.sanhe.sv.net.DouyinWebFeed.usable()) {
                    // v5.4: 网页截获要是没抓住，之前要空等 14 s 才退回通用接口（日志里首条 15 s 就是这么来的）。
                    // 现在只给网页截获 2.5 s 的优先窗口：截到就用（跟着账号兴趣走）；没截到先用通用 tab/feed 起播，
                    // 通用接口也失败再回头等网页截获剩下的时间。
                    long w0 = android.os.SystemClock.elapsedRealtime();
                    try {
                        String body = com.sanhe.sv.net.DouyinWebFeed.nextFeedJson(3000L);   // v6.8: 2.5s -> 3.0s（配合更早/更密的滚动触发）
                        long wms = android.os.SystemClock.elapsedRealtime() - w0;
                        if (body != null) {
                            List<Item> got = com.sanhe.sv.net.DouyinApi.parseWebBody(body);
                            if (got != null && !got.isEmpty()) {
                                com.sanhe.sv.diag.Diag.log("DyWeb", "feed ok items=" + got.size());
                                com.sanhe.sv.diag.Diag.dlog(platform, "firstscreen", "race web-capture HIT items=" + got.size() + " in " + wms + "ms (<=3000ms window)");
                                return got;
                            }
                            com.sanhe.sv.diag.Diag.dlog(platform, "firstscreen", "race web-capture body but parsed 0 items, bodyLen=" + (body == null ? 0 : body.length()) + " in " + wms + "ms");
                        } else {
                            com.sanhe.sv.diag.Diag.dlog(platform, "firstscreen", "race web-capture MISS after " + wms + "ms -> generic tab/feed");
                        }
                        com.sanhe.sv.diag.Diag.log("DyWeb", "web feed not captured in 2.5s, racing generic tab/feed");
                    } catch (Throwable t) {
                        com.sanhe.sv.diag.Diag.dlog(platform, "firstscreen", "race web-capture THREW after " + (android.os.SystemClock.elapsedRealtime() - w0) + "ms: " + t);
                        com.sanhe.sv.diag.Diag.log("sherror", "dy web feed failed: " + t + ", fallback to generic tab/feed");
                    }
                }
                List<Item> first = null;
                Throwable firstErr = null;
                long g0 = android.os.SystemClock.elapsedRealtime();
                try { first = api.feed(); } catch (Throwable t) { firstErr = t; }
                com.sanhe.sv.diag.Diag.dlog(platform, "firstscreen", "generic tab/feed items=" + (first == null ? -1 : first.size()) + " in " + (android.os.SystemClock.elapsedRealtime() - g0) + "ms" + (firstErr == null ? "" : (" err=" + firstErr)));
                if (first != null && !first.isEmpty()) return first;
                if (com.sanhe.sv.net.DouyinWebFeed.usable()) {
                    // 通用接口也空手：再给网页截获一点时间（已登录时这条通常才是跟账号兴趣相关的推荐）
                    try {
                        for (int k = 0; k < 2; k++) {
                            long w1 = android.os.SystemClock.elapsedRealtime();
                            String body = com.sanhe.sv.net.DouyinWebFeed.nextFeedJson(k == 0 ? 6000L : 5000L);
                            if (body == null) { com.sanhe.sv.diag.Diag.dlog(platform, "firstscreen", "fallback web-capture wait#" + (k + 1) + " returned nothing after " + (android.os.SystemClock.elapsedRealtime() - w1) + "ms"); break; }
                            List<Item> got = com.sanhe.sv.net.DouyinApi.parseWebBody(body);
                            if (got != null && !got.isEmpty()) {
                                com.sanhe.sv.diag.Diag.log("DyWeb", "feed ok items=" + got.size());
                                com.sanhe.sv.diag.Diag.dlog(platform, "firstscreen", "fallback web-capture HIT items=" + got.size() + " after generic failed, wait#" + (k + 1) + " " + (android.os.SystemClock.elapsedRealtime() - w1) + "ms");
                                return got;
                            }
                        }
                    } catch (Throwable t) {
                        com.sanhe.sv.diag.Diag.log("sherror", "dy web feed failed: " + t);
                    }
                }
                if (firstErr != null) throw (firstErr instanceof Exception ? (Exception) firstErr : new Exception(firstErr));
                return first;
            } };
        } else if ("ks".equals(platform)) {
            final KsApi api = new KsApi();
            api.setCookie(com.sanhe.sv.auth.Cookies.header("ks"));
            ksApi = api;
            src = new FeedManager.Source() { @Override public List<Item> rawBatch() throws Exception { return api.feed(); } };
        } else if ("bv".equals(platform)) {
            final com.sanhe.sv.net.BiliApi api = new com.sanhe.sv.net.BiliApi();
            src = new FeedManager.Source() { @Override public List<Item> rawBatch() throws Exception { return api.feed(); } };
        } else if ("xhs".equals(platform)) {
            final com.sanhe.sv.net.XhsApi api = new com.sanhe.sv.net.XhsApi();
            src = new FeedManager.Source() { @Override public List<Item> rawBatch() throws Exception { return api.feed(); } };
        } else if ("wb".equals(platform)) {
            // v6.2: 微博 —— 直连带 Cookie 请求 m.weibo.cn 推荐容器；直连没拿到就退回隐藏 WebView 截 m.weibo.cn 自己的响应
            final com.sanhe.sv.net.WeiboApi api = new com.sanhe.sv.net.WeiboApi();
            api.setCookie(com.sanhe.sv.auth.Cookies.header("wb"));
            src = new FeedManager.Source() { @Override public List<Item> rawBatch() throws Exception {
                Exception first = null;
                List<Item> got = null;
                try { got = api.feed(); } catch (Exception e) { first = e; }
                if (got != null && !got.isEmpty()) return got;
                if (com.sanhe.sv.net.WeiboWebFeed.usable()) {
                    String body = com.sanhe.sv.net.WeiboWebFeed.nextFeedJson(12000L);
                    if (body != null) {
                        List<Item> w = com.sanhe.sv.net.WeiboApi.parseWebBody(body);
                        if (!w.isEmpty()) return w;
                    }
                }
                if (first != null) throw first;
                return new ArrayList<Item>();
            } };
        } else if ("tx".equals(platform)) {
            // v16.9: 腾讯视频源 —— 走网页公开接口（getPage 推荐流 + getinfo 取直链，游客不登录）
            final com.sanhe.sv.net.TxApi api = new com.sanhe.sv.net.TxApi();
            src = new FeedManager.Source() { @Override public List<Item> rawBatch() throws Exception {
                List<Item> got = api.feed();
                for (Item x : got) if (x.playUrl == null || x.playUrl.isEmpty()) {
                    try { x.playUrl = com.sanhe.sv.net.TxApi.resolve(com.sanhe.sv.net.TxApi.vidOf(x)); } catch (Throwable ignored) {}
                }
                return got;
            } };
        } else if ("x".equals(platform)) {
            // v6.2: X —— 带 Cookie 的 GraphQL HomeTimeline（queryId 运行时从 x.com 的 JS 包里找）
            final com.sanhe.sv.net.XApi api = new com.sanhe.sv.net.XApi();
            src = new FeedManager.Source() { @Override public List<Item> rawBatch() throws Exception { return api.feed(); } };
        } else if ("xg4k".equals(platform)) {
            // v17.792: 星光4K 改为片库网格选片（XgCatalogView），底层 FeedManager 不自动拉随机片源，只播用户在片库挑中的那条
            src = new FeedManager.Source() { @Override public List<Item> rawBatch() throws Exception { return new ArrayList<Item>(); } };
        } else if ("eikus".equals(platform)) {
            src = new FeedManager.Source() { @Override public List<Item> rawBatch() throws Exception {
                return com.sanhe.sv.net.EikusApi.nextBatch(getContext().getApplicationContext());
            } };
        } else {
            src = new FeedManager.Source() { @Override public List<Item> rawBatch() throws Exception {
                throw new Exception("这个平台暂未接入");
            } };
        }
        videoMgr = new FeedManager(platform, src, new FeedManager.Callback() {
            @Override public void onUpdate() { if (mgr == videoMgr) FeedPage.this.onUpdate(); }
        });
        videoMgr.verbatim = profileMode || "xg4k".equals(platform) || "eikus".equals(platform);     // v5.0: search results / UP主作品 / 我的回放 —— 点哪条就播哪条，不按已看过过滤、不重排
        mgr = videoMgr;
        if (dyMain && liveTab) {
            final com.sanhe.sv.net.DouyinLiveApi lapi = new com.sanhe.sv.net.DouyinLiveApi();
            liveMgr = new FeedManager(com.sanhe.sv.net.DouyinLiveApi.PLATFORM, new FeedManager.Source() {
                @Override public List<Item> rawBatch() throws Exception { return lapi.feed(); }
            }, new FeedManager.Callback() {
                @Override public void onUpdate() { if (mgr == liveMgr) FeedPage.this.onUpdate(); }
            });
            liveMgr.manual = true;
            liveMgr.aheadLookahead = true;   // v3.7: 下一批直播在后台先拉好      // v3.2: 直播不预加载下一条 —— 刷到最后一间再拉
        } else if ("ks".equals(platform) && liveTab) {
            // v3.4: 小快 看直播 — 快手网页版直播推荐（游客）
            final com.sanhe.sv.net.KuaishouLiveApi lapi = new com.sanhe.sv.net.KuaishouLiveApi();
            liveMgr = new FeedManager(com.sanhe.sv.net.KuaishouLiveApi.PLATFORM, new FeedManager.Source() {
                @Override public List<Item> rawBatch() throws Exception { return lapi.feed(); }
            }, new FeedManager.Callback() {
                @Override public void onUpdate() { if (mgr == liveMgr) FeedPage.this.onUpdate(); }
            });
            liveMgr.manual = true;
            liveMgr.aheadLookahead = true;   // v3.7: 下一批直播在后台先拉好
        } else if ("bv".equals(platform) && liveTab) {
            // v3.4: 小B 看直播 — B站直播推荐（游客）
            final com.sanhe.sv.net.BiliLiveApi lapi = new com.sanhe.sv.net.BiliLiveApi();
            liveMgr = new FeedManager(com.sanhe.sv.net.BiliLiveApi.PLATFORM, new FeedManager.Source() {
                @Override public List<Item> rawBatch() throws Exception { return lapi.feed(); }
            }, new FeedManager.Callback() {
                @Override public void onUpdate() { if (mgr == liveMgr) FeedPage.this.onUpdate(); }
            });
            liveMgr.manual = true;
            liveMgr.aheadLookahead = true;   // v3.7: 下一批直播在后台先拉好
        }
        prefetcher = new Prefetcher(getContext(), platform, prefetchNs);
        if (seed != null) {
            // liked clips saved before v1.9 carry ratio=540p; replay them at 1080p (falls back if unsupported)
            if ("dy".equals(platform)) DouyinApi.upgradeLegacy(seed);
            seedKey = seed.key();
            mgr.seed(seed);
        } else if (customSrc == null && !profileMode && !"dylive".equals(platform) && !"kslive".equals(platform) && !"bvlive".equals(platform) && !"xg4k".equals(platform)) {
            // v5.3: 冷启动先把上次那条 + 起播地址塞进队列（不等网络）。onShow 时直接 bind/setSource，
            // 启动页还在时播放器就开始 prepare；列表接口在后台跑完再把后面的队列补上。
            try {
                Item q = store.quickStart(platform, QUICK_START_MS);
                if (q != null) {
                    quickSeeded = true;
                    videoMgr.seed(q);
                    com.sanhe.sv.diag.Diag.boot("quickstart seed " + platform + " key=" + q.key());
                    com.sanhe.sv.diag.Diag.dlog(platform, "firstscreen", "quickstart seeded key=" + q.key());
                }
            } catch (Throwable ignored) {}
        }

        if ("xg4k".equals(platform) && !profileMode) {
            xgCatalogShowing = true;
            xgCatalog = new com.sanhe.sv.ui.XgCatalogView(getContext(), new com.sanhe.sv.ui.XgCatalogView.Callback() {
                @Override public void onPick(Item it) { playXgFromCatalog(it); }
                @Override public void onResumeClip() { resumeXgClip(); }
                @Override public void onSwitchLib() { if (getContext() instanceof MainActivity) ((MainActivity) getContext()).showXgLibMenu(); }
                @Override public void onExitToFeed() { if (getContext() instanceof MainActivity) ((MainActivity) getContext()).exitXgToVideoFeed(); }
            });
            xgCatalog.setTopInset(dp(24));

            xgBackBtn = new FrameLayout(getContext());
            xgBackBtn.setClickable(true);
            xgBackBtn.setContentDescription("返回片库");
            GradientDrawable bbg = new GradientDrawable();
            bbg.setShape(GradientDrawable.OVAL);
            bbg.setColor(0xB31A1A1E);
            bbg.setStroke(Math.max(1, dp(1)), 0x44FFFFFF);
            xgBackBtn.setBackground(bbg);
            xgBackBtn.setOnClickListener(new OnClickListener() { @Override public void onClick(View v) { if (isXgLandscapeNow()) exitLandscapeKeepPlaying(); else returnToCatalog(null); } });
            ImageView backIv = new ImageView(getContext());
            backIv.setImageResource(com.sanhe.sv.R.drawable.ic_back_chevron);
            backIv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            xgBackBtn.addView(backIv, new FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER));
            LayoutParams blp = new LayoutParams(dp(ISLAND_H_DP), dp(ISLAND_H_DP), Gravity.TOP | Gravity.START);
            blp.topMargin = dp(34); blp.leftMargin = dp(8);
            addView(xgBackBtn, blp);
            xgBackBtn.setVisibility(GONE);

            xgResumeBtn = new FrameLayout(getContext());
            xgResumeBtn.setClickable(true);
            xgResumeBtn.setContentDescription("继续播放");
            GradientDrawable rbg = new GradientDrawable();
            rbg.setShape(GradientDrawable.OVAL);
            rbg.setColor(0xB81A1A1E);
            rbg.setStroke(Math.max(1, dp(1.5f)), 0x99FFFFFF);
            xgResumeBtn.setBackground(rbg);
            xgResumeBtn.setOnClickListener(new OnClickListener() { @Override public void onClick(View v) { resumeXgClip(); } });
            ImageView playIv = new ImageView(getContext());
            playIv.setImageResource(com.sanhe.sv.R.drawable.ic_play_white);
            playIv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            playIv.setPadding(dp(3), 0, 0, 0);
            xgResumeBtn.addView(playIv, new FrameLayout.LayoutParams(dp(32), dp(32), Gravity.CENTER));
            LayoutParams xrl = new LayoutParams(dp(64), dp(64), Gravity.CENTER);
            addView(xgResumeBtn, xrl);
            xgResumeBtn.setVisibility(GONE);

            addView(xgCatalog, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
            xgCatalog.bringToFront();
            xgCatalog.onPageShown();
        }
    }

    // ---------------- 星光4K 片库模式（v17.792） ----------------
    private boolean isXgCatalogShowing() { return "xg4k".equals(platform) && xgCatalogShowing && xgCatalog != null; }

    private void updateXgUi() {
        if (!"xg4k".equals(platform)) return;
        if (xgCatalog != null) {
            xgCatalog.setVisibility(isXgCatalogShowing() ? VISIBLE : GONE);
            if (isXgCatalogShowing()) xgCatalog.bringToFront();
        }
        if (xgBackBtn != null) {
            boolean showBack = "xg4k".equals(platform) && xgCatalog != null && !xgCatalogShowing && !uiHidden && visible;
            xgBackBtn.setVisibility(showBack ? VISIBLE : GONE);
            if (showBack) xgBackBtn.bringToFront();
        }
        syncXgBackBtnPos();
        if (isXgCatalogShowing() && host != null) { host.onLoadingState(false); host.onPausedState(false); }
        syncXgEpButton();
        syncXgResumeBtn();
        updateLandBar();
    }

    private void playXgFromCatalog(final Item it) {
        if (it == null || xgPicking) return;
        xgPicking = true;
        updateLoadingBadge();
        if (xgCatalog != null) xgCatalog.showChecking(true);
        new Thread(new Runnable() { @Override public void run() {
            final String ok = com.sanhe.sv.net.XgApi.resolvePlayable(it);
            main.post(new Runnable() { @Override public void run() {
                xgPicking = false;
                if (xgCatalog != null) xgCatalog.showChecking(false);
                if (ok == null || ok.isEmpty()) {
                    toast("这部暂时没测到能用的线路，换一部试试");
                    return;
                }
                it.playUrl = ok;
                startXgPlayback(it);
            } });
        } }, "xg-verify-pick").start();
    }

    private void startXgPlayback(Item it) {
        if (mgr == null || it == null) return;
        xgCatalogShowing = false;
        badKeys.remove(it.key());
        try { urlRetries.remove(it.key()); } catch (Throwable ignored) {}
        resumeMs = 0; lastPosMs = 0;
        userPaused = false; refreshing = false; videoError = false; frameShown = false; buffering = false;
        lastPlayerError = "";
        synchronized (mgr) {
            mgr.items.clear();
            mgr.items.add(it);
            mgr.index = 0; mgr.maxIndex = 0;
            mgr.loading = false; mgr.error = null; mgr.errorNeedLogin = false; mgr.ended = true;
        }
        showingKey = null;
        stateBox.setVisibility(GONE);
        libLog("play start key=" + it.key() + " title=" + (it.title == null ? "" : it.title) + " eps=" + com.sanhe.sv.net.XgApi.episodeCount(it.key()) + " url=" + libU(it.playUrl));
        if (xgCatalog != null) xgCatalog.setContinueVisible(true);
        updateXgUi();
        render();
        armWatchdog();
        updateLoadingBadge();
        updateXgUi();
    }

    private void returnToCatalog(String msg) {
        if (!"xg4k".equals(platform) || xgCatalog == null) return;
        if (msg != null && !msg.isEmpty()) toast(msg);
        xgCatalogShowing = true;
        userPaused = true;
        if (manualLand) { manualLand = false; syncRotateLabel(); }
        if (host != null) host.onOrientationHint(false);   // 横屏播放点返回 -> 恢复竖屏展示片库列表
        landscapeNow = false; notifyOrientation();
        cancelLoadTimeout();
        cancelWatchdog();
        cancelReadyRace();
        clearPreviewHint();
        try { video.pause(); } catch (Throwable ignored) {}
        xgCatalog.setVisibility(VISIBLE);
        xgCatalog.onPageShown();
        xgCatalog.setContinueVisible(mgr != null && mgr.current() != null && showingKey != null);
        stateBox.setVisibility(GONE);
        updateXgUi();
        updateLoadingBadge();
        updatePauseUi();
    }

    private void resumeXgClip() {
        if (mgr == null || mgr.current() == null || showingKey == null) { toast("还没有正在看的影片"); return; }
        xgCatalogShowing = false;
        userPaused = false;
        updateXgUi();
        updatePauseUi();
        try { video.play(); } catch (Throwable ignored) {}
        updateLoadingBadge();
        armWatchdog();
    }

    private void libLog(String s) { try { com.sanhe.sv.diag.Diag.log("Lib", s); } catch (Throwable ignored) {} }
    private String libU(String u) { try { return com.sanhe.sv.diag.Diag.urlForLog(u); } catch (Throwable t) { return u == null ? "" : u; } }

    private boolean isXgFullPlayMode() { return "xg4k".equals(platform) && xgCatalog != null && !xgCatalogShowing; }

    /** 选集按钮：尺寸、文字、间距与 addCell 完全一致，放在左列 autoCell 原位置。 */
    private LinearLayout makeXgEpisodeCell() {
        LinearLayout cell = new LinearLayout(getContext());
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER_HORIZONTAL);
        cell.setPadding(dp(6), dp(4), dp(6), dp(4));
        android.widget.ImageView ic = new android.widget.ImageView(getContext());
        ic.setImageResource(com.sanhe.sv.R.drawable.ic_xg_episode);
        ic.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        ic.setPadding(0, 0, 0, 0);
        cell.addView(ic, new LinearLayout.LayoutParams(dp(34), dp(34)));
        TextView tv = new TextView(getContext());
        tv.setText("选集");
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, COL_LABEL_SP);
        tv.setGravity(Gravity.CENTER);
        tv.setShadowLayer(dp(2.8f), 0f, dp(1), 0xE6000000);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(1);
        cell.addView(tv, tlp);
        cell.setClickable(true);
        cell.setContentDescription("选集");
        cell.setOnClickListener(new OnClickListener() { @Override public void onClick(View v) { showXgEpisodeDialog(); } });
        cell.setVisibility(GONE);
        return cell;
    }

    private void syncXgResumeBtn() {
        if (xgResumeBtn == null) return;
        boolean show = isXgFullPlayMode() && userPaused && !uiHidden && visible;
        int want = show ? VISIBLE : GONE;
        if (xgResumeBtn.getVisibility() != want) xgResumeBtn.setVisibility(want);
        if (show) xgResumeBtn.bringToFront();
    }

    private void syncXgEpButton() {
        if (xgEpCell == null) return;
        Item it = mgr == null ? null : mgr.current();
        int count = (it != null && "xg4k".equals(it.platform)) ? com.sanhe.sv.net.XgApi.episodeCount(it.key()) : 0;
        boolean show = isXgFullPlayMode() && count > 1 && !uiHidden && visible;
        int want = show ? VISIBLE : GONE;
        if (xgEpCell.getVisibility() != want) xgEpCell.setVisibility(want);
        if (autoCell != null && autoCell.getVisibility() != GONE && "xg4k".equals(platform)) autoCell.setVisibility(GONE);
    }

    /** 选集弹窗：样式对齐切换源弹窗（深色圆角面板 + 4 列带边框格子 + 当前集金色高亮，底部升起）。 */
    private void showXgEpisodeDialog() {
        final Item cur = mgr == null ? null : mgr.current();
        if (cur == null) return;
        final java.util.List<com.sanhe.sv.net.XgApi.Episode> eps = com.sanhe.sv.net.XgApi.getEpisodes(cur.key());
        if (eps == null || eps.isEmpty()) { toast("这部片没有分集信息"); return; }
        if (xgEpDlg != null && xgEpDlg.isShowing()) { xgEpDlg.dismiss(); return; }

        final boolean wasPlaying = !userPaused && video.isPlaying();
        try { video.pause(); } catch (Throwable ignored) {}
        final int curIdx = Math.max(0, Math.min(eps.size() - 1, com.sanhe.sv.net.XgApi.getCurrentEpIndex(cur.key())));

        final android.app.Dialog dlg = new android.app.Dialog(getContext());
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        dlg.setCanceledOnTouchOutside(true);

        FrameLayout outer = new FrameLayout(getContext());
        outer.setPadding(dp(10), dp(10), dp(10), bottomInset + dp(64));

        LinearLayout panel = new LinearLayout(getContext());
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(12), dp(12), dp(12), dp(12));
        GradientDrawable pbg = new GradientDrawable();
        pbg.setColor(0xF0191E2A);
        pbg.setCornerRadius(dp(22));
        pbg.setStroke(Math.max(1, dp(1)), 0x33FFFFFF);
        panel.setBackground(pbg);

        LinearLayout head = new LinearLayout(getContext());
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(getContext());
        title.setText("选集（共 " + eps.size() + " 集）");
        title.setTextColor(0xFFFFFFFF);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setGravity(Gravity.CENTER);
        head.addView(title, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        hlp.bottomMargin = dp(10);
        panel.addView(head, hlp);

        android.widget.ScrollView sv = new android.widget.ScrollView(getContext());
        sv.setVerticalScrollBarEnabled(false);
        LinearLayout grid = new LinearLayout(getContext());
        grid.setOrientation(LinearLayout.VERTICAL);
        int gap = dp(7);
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int cellW = (int) Math.min(dp(82), (screenW - dp(68) - gap * 3) / 4);
        int cellH = dp(40);

        for (int i = 0; i < eps.size(); i++) {
            if (i % 4 == 0) {
                LinearLayout row = new LinearLayout(getContext());
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER);
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
                if (i > 0) rlp.topMargin = gap;
                grid.addView(row, rlp);
            }
            final int idx = i;
            LinearLayout box = new LinearLayout(getContext());
            box.setGravity(Gravity.CENTER);
            boolean sel = i == curIdx;
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(sel ? 0x33FFC93C : 0x14FFFFFF);
            bg.setCornerRadius(dp(11));
            bg.setStroke(Math.max(1, dp(1)), sel ? 0xFFFFC93C : 0x44FFFFFF);
            box.setBackground(bg);
            box.setClickable(true);
            TextView tv = new TextView(getContext());
            String lbl = eps.get(i).label;
            tv.setText(lbl);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, lbl.length() > 6 ? 11.5f : 13f);
            tv.setSingleLine(true);
            tv.setTextColor(sel ? 0xFFFFC93C : 0xFFFFFFFF);
            tv.setGravity(Gravity.CENTER);
            box.addView(tv, new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
            box.setOnClickListener(new OnClickListener() { @Override public void onClick(View v) {
                dlg.dismiss();
                playXgEpisode(idx);
            } });
            LinearLayout row = (LinearLayout) grid.getChildAt(grid.getChildCount() - 1);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(cellW, cellH);
            if (i % 4 != 0) blp.leftMargin = gap;
            row.addView(box, blp);
        }
        sv.addView(grid, new android.widget.FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        int maxH = Math.min(dp(380), (int) (getResources().getDisplayMetrics().heightPixels * 0.52f));
        panel.addView(sv, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, maxH));
        outer.addView(panel, new FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        dlg.setContentView(outer);
        dlg.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
            @Override public void onDismiss(android.content.DialogInterface dialog) {
                xgEpDlg = null;
                // 取消弹窗时如果之前在播，接着原位置播
                if (isXgFullPlayMode() && wasPlaying && showingKey != null && !userPaused) {
                    try { video.play(); } catch (Throwable ignored) {}
                }
            }
        });
        xgEpDlg = dlg;
        dlg.show();
        if (dlg.getWindow() != null) {
            dlg.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            dlg.getWindow().setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            dlg.getWindow().setGravity(Gravity.BOTTOM);
        }
    }

    /** 点击某一集后切换该集播放（后台先验通该集 m3u8 再交给播放器）。 */
    private void playXgEpisode(final int idx) {
        if (xgPicking) return;
        final Item cur = mgr == null ? null : mgr.current();
        if (cur == null) return;
        xgPicking = true;
        updateLoadingBadge();
        resumeMs = 0; lastPosMs = 0;
        if (video != null) video.setStartPositionMs(0);
        frameShown = false; buffering = false;
        updateLoadingBadge();
        toast("正在切换到第 " + (idx + 1) + " 集…");
        new Thread(new Runnable() { @Override public void run() {
            final String ok = com.sanhe.sv.net.XgApi.resolveEpisode(cur, idx);
            main.post(new Runnable() { @Override public void run() {
                xgPicking = false;
                if (ok == null || ok.isEmpty()) {
                    libLog("ep switch FAIL -> keep old ep idx=" + idx + " key=" + cur.key());
                    toast("这一集暂时没测到可用线路，换一集试试");
                    if (!userPaused && isXgFullPlayMode()) { try { video.play(); } catch (Throwable ignored) {} }
                    return;
                }
                cur.playUrl = ok;
                urlIdx = 0;
                urlCandidates = com.sanhe.sv.net.MediaUrls.playOrder(cur);
                urlLabels = new ArrayList<>();
                badKeys.remove(cur.key());
                try { urlRetries.remove(cur.key()); } catch (Throwable ignored) {}
                lastPlayerError = "";
                userPaused = false;
                videoError = false;
                frameShown = false;
                updatePauseUi();
                libLog("ep switch start idx=" + idx + " url=" + libU(ok));
                refreshXgTitleEp(cur);
                // 同一 key 直接走显式换地址播放（不走 render 的 key 相等判断）
                startUrl(ok);
                armWatchdog();
                updateLoadingBadge();
            } });
        } }, "xg-ep-switch").start();
    }

    private void syncXgBackBtnPos() {
        if (!"xg4k".equals(platform)) return;
        boolean fullPlay = xgCatalog != null && !xgCatalogShowing;
        int baseL = leftInset + dp(8);
        // 播放页给返回按钮让位：博主头像胶囊右移 44dp（按钮 34dp + 间隔 10dp）；回片库恢复原位
        if (authorRow != null) {
            LayoutParams alp = (LayoutParams) authorRow.getLayoutParams();
            int wantAl = baseL + (fullPlay ? dp(44) : 0);
            if (alp.leftMargin != wantAl) { alp.leftMargin = wantAl; authorRow.setLayoutParams(alp); }
        }
        if (xgBackBtn != null) {
            boolean land = getWidth() > getHeight() && getHeight() > 0;
            LayoutParams blp = (LayoutParams) xgBackBtn.getLayoutParams();
            int wantT = topInset + (fullPlay ? dp(5) : (land ? dp(6) : dp(2)));   // 与头像胶囊同一水平线，让开状态栏下进度线
            if (blp.leftMargin != baseL || blp.topMargin != wantT || blp.gravity != (Gravity.TOP | Gravity.START)) {
                blp.gravity = Gravity.TOP | Gravity.START;
                blp.leftMargin = baseL; blp.topMargin = wantT; blp.rightMargin = 0; blp.bottomMargin = 0;
                xgBackBtn.setLayoutParams(blp);
            }
        }
    }

    public void openXgSource(com.sanhe.sv.net.XgApi.Source src) {
        if (!"xg4k".equals(platform) || xgCatalog == null || src == null) return;
        libLog("open lib source name=" + src.name + " api=" + src.api);
        returnToCatalog(null);
        xgCatalog.setSource(src);
        updateXgUi();
    }

    /** 横屏专用顶部进度条：紧贴状态栏底部（topMargin = topInset），全宽细线，拖动进度时同步填充。 */
    private void updateLandBar() {
        boolean active = (landscapeNow || scrubActive || ("xg4k".equals(platform) && !isXgCatalogShowing())) && !liveMode && !isXgCatalogShowing();
        if (!active) {
            if (landBar != null) landBar.setVisibility(GONE);
            return;
        }
        if (landBar == null) {
            landBar = new FrameLayout(getContext());
            landBar.setClickable(false);
            landBar.setFocusable(false);
            landBar.setBackgroundColor(0x3DFFFFFF);
            landBarFill = new View(getContext());
            landBarFill.setBackgroundColor(0xF2FFFFFF);
            landBar.addView(landBarFill, new FrameLayout.LayoutParams(0, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.START | Gravity.CENTER_VERTICAL));
            addView(landBar, new LayoutParams(LayoutParams.MATCH_PARENT, dp(3), Gravity.TOP | Gravity.START));
        }
        boolean hasClip = mgr != null && mgr.current() != null;
        boolean show = hasClip && (!uiHidden || scrubActive);
        landBar.setVisibility(show ? VISIBLE : GONE);
        if (!show) return;
        landBar.bringToFront();
        LayoutParams lp = (LayoutParams) landBar.getLayoutParams();
        int wantTop = topInset;
        int w = getWidth();
        int wantW = w > 0 ? w : LayoutParams.MATCH_PARENT;
        if (lp.topMargin != wantTop || (w > 0 && lp.width != wantW)) {
            lp.topMargin = wantTop;
            if (w > 0) lp.width = wantW;
            landBar.setLayoutParams(lp);
        }
        int tw = w > 0 ? w : landBar.getWidth();
        if (tw <= 0) return;
        float pct = scrubActive ? (scrubPct / 1000f) : (progressPct / 1000f);
        int fw = (int) (tw * pct + 0.5f);
        android.view.ViewGroup.LayoutParams flp = landBarFill.getLayoutParams();
        if (flp.width != fw) { flp.width = fw; landBarFill.setLayoutParams(flp); }
    }

    private boolean bgStoppedPlay = false;
    private int bgSavedPos = 0;

    public void onAppBackgroundStop() {
        try {
            cancelLoadTimeout();
            cancelWatchdog();
            cancelReadyRace();
            if (video != null && !isXgCatalogShowing()) {
                int pos = video.getPositionMs();
                if (pos > 0) {
                    bgSavedPos = pos;
                    lastPosMs = pos;
                    resumeMs = pos;
                    video.setStartPositionMs(pos);
                }
                if (!userPaused && (video.isPlaying() || video.isPreparing() || frameShown)) bgStoppedPlay = true;
                video.stop();
            }
        } catch (Throwable ignored) {}
    }

    public void onAppForegroundResume() {
        try {
            if (!visible || isXgCatalogShowing()) { bgStoppedPlay = false; return; }
            if (bgStoppedPlay && !userPaused && mgr != null && mgr.current() != null) {
                bgStoppedPlay = false;
                Item it = mgr.current();
                lastPosMs = bgSavedPos;
                resumeMs = bgSavedPos;
                if (video != null) video.setStartPositionMs(bgSavedPos);
                bind(it, true);
                if (video != null) video.play();
            }
            bgStoppedPlay = false;
            refreshResumeWindow();
        } catch (Throwable ignored) {}
    }

    private void refreshResumeWindow() { refreshPrefetch(); }

    public android.view.View leftBarView() { return leftBar; }
    public android.view.View rightFrameView() { return rightFrame; }

    public boolean isXgLandscapeNow() {
        if (manualLand || wantsLandscape()) return true;
        return getWidth() > 0 && getHeight() > 0 && getWidth() > getHeight();
    }

    public void exitLandscapeKeepPlaying() {
        exitLandscapeMode();
        if (isXgFullPlayMode()) { updateXgUi(); updatePauseUi(); }
    }

    public void exitLandscapeMode() {
        manualLand = false;
        landscapeNow = false;
        try { syncRotateLabel(); } catch (Throwable ignored) {}
        if (host != null) host.onOrientationHint(false);
        notifyOrientation();
        applyLayout();
    }

    public boolean onHostBackPressed() {
        if ("xg4k".equals(platform) && xgCatalog != null && !xgCatalogShowing) {
            returnToCatalog(null);
            return true;
        }
        return false;
    }

    private int dp(float v) { return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()); }

    /** White translucent rounded box holding only a spinning loader icon (used wherever a clip is not on screen yet). */
    private FrameLayout makeLoadingBadge() {
        Context c = getContext();
        FrameLayout box = new FrameLayout(c);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setColor(0x99FFFFFF);
        bg.setCornerRadius(dp(22));
        bg.setCornerRadius(dp(26));
        box.setBackground(bg);
        box.setClickable(false);
        box.setFocusable(false);
        SpinnerView sp = new SpinnerView(c);
        box.addView(sp, new FrameLayout.LayoutParams(dp(34), dp(34), Gravity.CENTER));
        return box;
    }

    /** Show the spinner badge whenever the current clip is not on screen yet (loading / buffering) or the list is loading. */
    private void updateLoadingBadge() {
        if (isXgCatalogShowing()) {
            if (loadBadge != null) loadBadge.setVisibility(GONE);
            if (loadHint != null) loadHint.setVisibility(GONE);
            if (host != null) host.onLoadingState(false);
            return;
        }
        if (loadBadge == null) return;
        boolean show;
        if (mgr.current() == null) show = mgr.error == null && !mgr.ended && !(mobileBlocked || mobileAsking);   // loading the first batch
        else show = !userPaused && !videoError && liveFailKey == null && (!frameShown || buffering || pendingAdvance);   // v6.2: 直播已失败就不再转圈
        // v2.9: in portrait the host shows the spinner on the bottom platform-icon row (no badge in the middle of the picture);
        // landscape hides that row, so the badge comes back centred there.
        boolean hostBar = host != null && host.showsLoadingInIconBar() && !landscapeNow;
        if (host != null) host.onLoadingState(visible && show && !landscapeNow);
        boolean xgSpinNow = "xg4k".equals(platform) && !isXgCatalogShowing();
        loadBadge.setVisibility(xgSpinNow ? ((xgPicking || !frameShown || buffering) && !userPaused && !videoError ? VISIBLE : GONE) : (show && !hostBar ? VISIBLE : GONE));
        if (loadHint != null) loadHint.setVisibility(show && mgr.current() == null ? VISIBLE : GONE);   // v5.1
    }

    /** v17.0: 会员内容试看提示 —— 显示「会员内容 · 试看 N 秒」，放完自动滑下一条。 */
    private void showPreviewHint(Item it) {
        if (it == null) { clearPreviewHint(); return; }
        int sec = it.previewSec;
        if (sec <= 0) { clearPreviewHint(); return; }
        previewHintSec = sec;
        previewHintKey = it.key();
        if (moreText == null) return;
        String txt = "会员内容 · 试看 " + (sec >= 60 ? (sec / 60) + " 分 " + (sec % 60) + " 秒" : sec + " 秒") + " · 试看结束自动下一条";
        moreText.setText(txt);
        moreText.setVisibility(userPaused ? GONE : VISIBLE);
        refreshMoreText();
    }

    private void clearPreviewHint() {
        previewHintSec = 0;
        previewHintKey = "";
        if (previewSkip != null) { main.removeCallbacks(previewSkip); previewSkip = null; }
        if (moreText != null && moreText.getText().toString().startsWith("会员内容")) {
            moreText.setText("");
            moreText.setVisibility(GONE);
        }
    }

    /** Bottom transient line: only error messages stay as words; loading states use the spinner badge instead. */
    private void refreshMoreText() {
        String t = moreText.getText().toString();
        boolean err = t.startsWith("视频播放出错");
        boolean preview = previewHintSec > 0 && !t.isEmpty();
        moreText.setVisibility(!userPaused && (err || preview) ? VISIBLE : GONE);
        // v17.0: 试看提示沿用底部 moreText 一行，不额外占位
    }

    /** Translucent rounded box whose width follows the text inside it. */
    private GradientDrawable pill(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    /**
     * v3.2: quiet hairline frame — 1dp translucent white rounded outline, transparent inside.
     * Used to box the five chrome regions (author pill, left column, title, bottom tab row, right column).
     */
    static GradientDrawable frameBox(int radiusDp, float density) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(0x33000000);
        g.setCornerRadius(radiusDp * density);
        g.setStroke(Math.max(1, Math.round(1f * density)), 0x40FFFFFF);
        return g;
    }

    private GradientDrawable frameBox(int radiusDp) {
        return frameBox(radiusDp, getResources().getDisplayMetrics().density);
    }

    /** Round 26dp author avatar: plain picture, no outline; default silhouette until (or unless) it loads. */
    private CircleImageView makeAvatar(Context c) {
        CircleImageView v = new CircleImageView(c);
        v.setImageResource(com.sanhe.sv.R.drawable.ic_default_avatar);
        return v;
    }

    /**
     * v3.5: 灵动岛-style chip at the top centre: a solid black capsule with fully rounded ends,
     * [round avatar] + [white author name] inside. Replaces the old outlined author pill.
     */
    private LinearLayout makeAuthorRow(Context c, CircleImageView avatar, TextView name) {
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.VERTICAL);
        // v4.0: transparent capsule — only a fine outline frames avatar + name + progress line
        // (the old near-opaque black fill is gone); the name keeps a soft dark shadow so white text stays readable
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(0x00000000);                       // transparent fill
        g.setCornerRadius(dp(ISLAND_H_DP) / 2f);      // pill: radius = half the height
        g.setStroke(Math.max(1, Math.round(dp(1f))), 0x73FFFFFF);   // thin rim, a little brighter than the old faint stroke
        row.setBackground(g);
        // v3.7: no outline clip any more — the bar now starts at the avatar's left edge, and the pill's
        // rounded bottom-left corner would otherwise shave its first ~11dp off.
        row.setClipToOutline(false);
        // v3.8: no fixed minimum width — any extra width would sit only on the right and break the symmetric padding
        // top line: [round avatar] + [white author name]
        LinearLayout line = new LinearLayout(c);
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setPadding(dp(ISLAND_PAD_DP), 0, dp(ISLAND_PAD_DP), 0);   // v3.8: left == right (avatar inset 5dp == name inset 5dp)
        LinearLayout.LayoutParams avp = new LinearLayout.LayoutParams(dp(AVATAR_DP), dp(AVATAR_DP));
        avp.rightMargin = dp(AVATAR_GAP_DP);
        line.addView(avatar, avp);
        line.addView(name, new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        row.addView(line, new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(ISLAND_H_DP)));   // v17.795+: 头像胶囊恢复满高，下方细进度线移除
        // v3.5: playback progress line inside the capsule, hugging its bottom edge, exactly as wide as the name
        FrameLayout bar = new FrameLayout(c);
        // v4.1: on bright / white frames the old white-on-white line vanished. The track is now a dark
        // translucent rail (40 % black + a darker hairline rim) so the white played part reads on any picture;
        // the capsule itself stays transparent with only its thin outline.
        GradientDrawable trackBg = new GradientDrawable();
        trackBg.setShape(GradientDrawable.RECTANGLE);
        trackBg.setColor(0x66000000); trackBg.setCornerRadius(dp(1.6f));
        trackBg.setStroke(Math.max(1, Math.round(dp(0.6f))), 0x99000000);
        bar.setBackground(trackBg);
        bar.setClipToOutline(false);
        bar.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
        bar.setOutlineProvider(android.view.ViewOutlineProvider.BACKGROUND);
        View fill = new View(c);
        GradientDrawable fillBg = new GradientDrawable();
        fillBg.setShape(GradientDrawable.RECTANGLE);
        fillBg.setColor(0xFFFFFFFF); fillBg.setCornerRadius(dp(1.6f));
        fill.setBackground(fillBg);
        LayoutParams flp = new LayoutParams(0, LayoutParams.MATCH_PARENT);
        flp.gravity = Gravity.START | Gravity.CENTER_VERTICAL;
        bar.addView(fill, flp);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(dp(40), dp(3f));   // v4.1: a touch thicker (3dp)
        blp.leftMargin = dp(BAR_INSET_DP);     // v4.2: inset from the capsule end (was 5dp -> poked out of the rounded corner)
        blp.bottomMargin = dp(0.5f);
        bar.setVisibility(GONE);   // 头像下方短进度线不再挂载显示（保留状态栏下方 landBar）
        // row.addView(bar, blp);  -- removed
        row.setTag(new Object[] { bar, fill, name });
        return row;
    }

    private void loadAvatar(Item it, CircleImageView view) {
        if (view == null) return;
        String url = it == null || it.avatarUrl == null ? "" : it.avatarUrl;
        // v17.70: 没头像（如腾讯源）用作者名首字做文字头像，不再空白/默认图
        android.graphics.drawable.Drawable ph = textAvatar(it == null ? "" : it.author);
        if (url.isEmpty()) { view.setTag(""); view.setImageDrawable(ph); return; }
        ImageLoader.load(url, view, avatarHeaders(url), ph);
    }

    /** 作者名首字 + 按名字取色的圆形文字头像。 */
    private android.graphics.drawable.Drawable textAvatar(String author) {
        String name = author == null ? "" : author.trim();
        String ch = name.isEmpty() ? "?" : name.substring(0, 1);
        int[] colors = {0xFF5B8DEF, 0xFFEF7D54, 0xFF3FB97C, 0xFF9B6BEF, 0xFFE05299, 0xFF2FA8A0, 0xFFF0A13C};
        int color = colors[Math.abs(name.hashCode()) % colors.length];
        int size = dp(96);
        android.graphics.Bitmap bm = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888);
        android.graphics.Canvas cv = new android.graphics.Canvas(bm);
        android.graphics.Paint bg = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        bg.setColor(color);
        cv.drawCircle(size / 2f, size / 2f, size / 2f, bg);
        android.graphics.Paint tp = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        tp.setColor(Color.WHITE);
        tp.setTextSize(size * 0.52f);
        tp.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        tp.setTextAlign(android.graphics.Paint.Align.CENTER);
        android.graphics.Paint.FontMetrics fm = tp.getFontMetrics();
        cv.drawText(ch, size / 2f, size / 2f - (fm.ascent + fm.descent) / 2f, tp);
        return new android.graphics.drawable.BitmapDrawable(getResources(), bm);
    }

    private Map<String, String> avatarHeaders(String url) {
        if ("dy".equals(platform) || url.contains("douyinpic") || url.contains("douyin")) {
            return com.sanhe.sv.net.Http.map("User-Agent", DouyinApi.UA, "Referer", "https://www.douyin.com/");
        }
        if ("bv".equals(platform) || url.contains("hdslb")) {
            return com.sanhe.sv.net.Http.map("User-Agent", com.sanhe.sv.net.BiliApi.UA, "Referer", com.sanhe.sv.net.BiliApi.REFERER);
        }
        if ("wb".equals(platform) || url.contains("sinaimg")) {
            return com.sanhe.sv.net.Http.map("User-Agent", com.sanhe.sv.net.WeiboApi.UA, "Referer", "https://m.weibo.cn/");
        }
        if ("x".equals(platform) || url.contains("twimg")) {
            return com.sanhe.sv.net.Http.map("User-Agent", com.sanhe.sv.net.XApi.UA, "Referer", "https://x.com/");
        }
        if ("tx".equals(platform) || url.contains("qpic") || url.contains("gtimg")) {
            return com.sanhe.sv.net.Http.map("User-Agent", com.sanhe.sv.net.TxApi.UA, "Referer", com.sanhe.sv.net.TxApi.REFERER);
        }
        return com.sanhe.sv.net.Http.map("User-Agent", KsApi.UA, "Referer", "https://www.kuaishou.com/");
    }

    /** v3.4: tiny white caption with a soft dark shadow (live room viewer count / quality). */
    private TextView makeLiveCaption(Context c) {
        TextView tv = new TextView(c);
        tv.setTextColor(0xFFFFFFFF);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, COL_LABEL_SP);   // v5.0: 和「看直播/看视频」按钮文字同一字号
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setShadowLayer(dp(2.8f), 0f, dp(1), 0xE6000000);          // v5.0: 同一白色文字 + 阴影样式
        tv.setVisibility(GONE);
        tv.setClickable(false);
        tv.setFocusable(false);
        return tv;
    }

    private void build() {
        touchSlop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
        Context c = getContext();

        // ---------- neighbour preview layer (behind) ----------
        peekLayer = new FrameLayout(c);
        peekLayer.setBackgroundColor(Color.BLACK);
        peekCover = new ImageView(c);
        peekCover.setScaleType(ImageView.ScaleType.FIT_CENTER);
        peekLayer.addView(peekCover, new FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        peekAuthor = new TextView(c);
        peekAuthor.setTextColor(AUTHOR_TEXT);
        peekAuthor.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);   // v3.5: 灵动岛 label
        peekAuthor.setSingleLine(true);
        peekAuthor.setEllipsize(android.text.TextUtils.TruncateAt.END);
        peekAuthor.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        peekAuthor.setPadding(0, 0, 0, 0);
        peekAuthor.setShadowLayer(dp(2.5f), 0f, dp(0.8f), 0xE0000000);   // v4.0: matches authorView
        peekAvatar = makeAvatar(c);
        peekAuthorRow = makeAuthorRow(c, peekAvatar, peekAuthor);
        FrameLayout.LayoutParams palp = new FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(ISLAND_H_DP));
        palp.gravity = Gravity.TOP | Gravity.START;   // v17.65: 博主头像+名称左上角
        palp.topMargin = dp(56);
        peekLayer.addView(peekAuthorRow, palp);

        peekTitle = new TextView(c);
        peekTitle.setTextColor(AUTHOR_TEXT);
        peekTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        peekTitle.setMaxLines(TITLE_FOLD_LINES);
        peekTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        peekTitle.setLineSpacing(dp(2), 1f);
        peekTitle.setPadding(dp(6), dp(5), dp(6), dp(5));   // v4.0: mirrors titleView
        peekTitle.setGravity(Gravity.START | Gravity.TOP);  // v4.0: title text is left-aligned (mirrors titleView)
        peekTitle.setShadowLayer(dp(3f), 0f, dp(1), 0xF0000000);
        peekTitle.setBackground(frameBox(12));      // v3.2 hairline frame
        FrameLayout.LayoutParams ptl = new FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        ptl.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;   // v3.5: centred, equal margins left / right
        ptl.leftMargin = dp(80); ptl.rightMargin = dp(80); ptl.bottomMargin = dp(30);
        peekLayer.addView(peekTitle, ptl);

        peekHint = new TextView(c);
        peekHint.setTextColor(0xE6FFFFFF);
        peekHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        peekHint.setGravity(Gravity.CENTER);
        peekHint.setLineSpacing(dp(4), 1f);
        peekHint.setVisibility(GONE);
        peekLayer.addView(peekHint, new FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        peekLoadBadge = makeLoadingBadge();
        peekLoadBadge.setVisibility(GONE);
        FrameLayout.LayoutParams plbp = new FrameLayout.LayoutParams(dp(52), dp(52));
        plbp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;    // v2.9: sits just above the bottom icon row
        plbp.bottomMargin = dp(76);
        peekLayer.addView(peekLoadBadge, plbp);

        // v2.5: the neighbour clip's 很赞 / 评论, revealed as the page slides (display only)
        peekLikeBar = new LinearLayout(c);
        peekLikeBar.setOrientation(LinearLayout.VERTICAL);
        peekLikeBar.setGravity(Gravity.CENTER_HORIZONTAL);
        peekLikeIcon = addCell(peekLikeBar, IconView.HEART, "很赞", null);
        peekLikeLabel = (TextView) ((LinearLayout) peekLikeBar.getChildAt(peekLikeBar.getChildCount() - 1)).getChildAt(1);
        if ("dy".equals(platform)) {            // v2.5/2.6: 快手 and B站 comments are not wired up → button only on 小抖
            peekCommentIcon = addCell(peekLikeBar, IconView.COMMENT, "评论", null);
            peekCommentLabel = (TextView) ((LinearLayout) peekLikeBar.getChildAt(peekLikeBar.getChildCount() - 1)).getChildAt(1);
        }
        peekLikeBar.setVisibility(INVISIBLE);
        FrameLayout.LayoutParams pklp = new FrameLayout.LayoutParams(dp(64), LayoutParams.WRAP_CONTENT);
        pklp.gravity = Gravity.BOTTOM | Gravity.END;
        pklp.rightMargin = dp(4); pklp.bottomMargin = dp(28);
        peekLayer.addView(peekLikeBar, pklp);

        addView(peekLayer, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        // ---------- current page (front) ----------
        content = new FrameLayout(c);
        content.setBackgroundColor(Color.BLACK);
        content.setClipChildren(false);          // v4.0: author capsule / title are counter-translated to stay fixed while content slides
        content.setClipToPadding(false);
        addView(content, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        video = new CropVideoView(c);
        content.addView(video, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        // v5.0: 横屏视频下方的高斯模糊倒影（叠在视频之上、黑色遮罩之下：加载中/黑屏时自然被盖住）
        refl = new VideoReflectionView(c, video);
        refl.setLogPlatform(platform);
        content.addView(refl, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        // v5.6: 每一帧视频画面（onSurfaceTextureUpdated）驱动一次倒影刷新，不再靠定时截帧
        video.setFrameListener(new Runnable() { @Override public void run() {
            if (refl != null && refl.isAllowed() && frameShown && !liveMode && !landscapeNow) refl.onFrame();
        } });

        // black mask directly above the video surface: hides the previous clip's last frame
        // until the new clip reports its first frame (replaces the old "hide the TextureView" trick,
        // which stopped the player from ever delivering frame callbacks).
        frameMask = new View(c);
        frameMask.setBackgroundColor(Color.BLACK);
        frameMask.setClickable(false);
        frameMask.setFocusable(false);
        content.addView(frameMask, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        // cover sits on top of the video surface and is hidden after the first frame
        cover = new ImageView(c);
        cover.setScaleType(ImageView.ScaleType.FIT_CENTER);
        content.addView(cover, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        video.setListener(new CropVideoView.Listener() {
            @Override public void onReady() {
                com.sanhe.sv.diag.Diag.boot("player onReady");
                refreshMoreText();
                updateLoadingBadge();
                notifyOrientation();
            }
            @Override public void onBuffering(boolean b) {
                buffering = b;
                updateLoadingBadge();
            }
            @Override public void onError(final String message) {
                final String keyAtError = showingKey;
                lastPlayerError = message == null ? "" : message;   // v4.0: goes into the 10 s timeout report
                if ("xg4k".equals(platform)) libLog("onError key=" + keyAtError + " msg=" + message + " pos=" + video.getPositionMs() + "ms dur=" + video.getDurationMs() + "ms frame=" + frameShown + " url=" + libU(lastHandedUrl));
                try { com.sanhe.sv.diag.Diag.dlog(platform, "play", "onError key=" + keyAtError + " msg=" + message + " live=" + liveMode + " visible=" + visible + " frameShown=" + frameShown + " tier=" + urlIdx + "/" + urlCandidates.size()); } catch (Throwable ignored) {}
                // v3.7: playback errors go to sherror/error_*.txt too (throttled inside Diag)
                // v4.2: only the page that is actually on screen reports a playback error. A tab that was
                // left behind (onHide -> video.pause) could still deliver a late (1/-1004) IO error for the
                // clip it had been opening, which produced confusing reports about a tab the viewer was not
                // watching any more (error_20261230_192720).
                if (visible) try {
                    Item ce = mgr == null ? null : mgr.current();
                    com.sanhe.sv.diag.Diag.error("play", "player error: " + message + " | " + (ce == null ? "-" : (ce.platform + ":" + ce.id))
                            + " url=" + shortUrl(urlCandidates.isEmpty() ? "" : urlCandidates.get(Math.min(urlIdx, urlCandidates.size() - 1)))
                            + " live=" + liveMode);
                } catch (Throwable ignored) {}
                // Try the next lower quality tier first (e.g. 1080p -> 720p -> 540p);
                // only complain when every tier failed. Posted so the old player is fully
                // torn down before the retry replaces it.
                main.post(new Runnable() { @Override public void run() {
                    if (keyAtError == null || !keyAtError.equals(showingKey)) return;
                    // v4.0: a live room that fails (HLS/FLV unsupported or cut) is skipped right away — no tier loop, no slow refresh
                    if (liveMode && !frameShown) {
                        // v5.0: 用户手动切的清晰度播不了 → 先把其余档位试完，全失败才跳过这个直播间
                        if (liveUserSwitch && !urlCandidates.isEmpty() && liveSwitchTries + 1 < urlCandidates.size()) {
                            liveSwitchTries++;
                            urlIdx = (urlIdx + 1) % urlCandidates.size();
                            updateQualityCaption();
                            frameShown = false; buffering = false; videoError = false;
                            startUrl(urlCandidates.get(urlIdx));
                            armLoadTimeout();
                            return;
                        }
                        liveUserSwitch = false;
                        skipToNextRoom(keyAtError); return;
                    }
                    if (playingCached) {
                        // 本地文件播放报错先切远程地址兜底，但保留预取文件不删除/拉黑（报错可能是播放器/Surface 状态而非文件坏）
                        playingCached = false;
                        urlIdx = 0;
                        if (!urlCandidates.isEmpty()) { startUrl(urlCandidates.get(0)); return; }
                    }
                    if (urlIdx + 1 < urlCandidates.size()) {
                        urlIdx++;
                        startUrl(urlCandidates.get(urlIdx));
                        return;
                    }
                    // every quality tier failed: the link has most likely expired (403/404) -> refresh it and
                    // resume from the last position; only a clip that keeps failing gets toasted and skipped
                    frameShown = false; buffering = false; videoError = false;
                    updateLoadingBadge();
                    notifyOrientation();
                    onClipUnplayable(keyAtError);
                }});
            }
            @Override public void onVideoSize(int w, int h) {
                if (visible) notifyOrientation();
                main.post(new Runnable() { @Override public void run() { if (!landscapeNow) updateReflection(false); applyLayout(); } });   // v8.1: 尺寸出来了才知道是不是横屏视频 -> 刷新「切换横屏」按钮显隐
            }
            @Override public void onCompletion() {
                if ("xg4k".equals(platform) || "eikus".equals(platform)) { try { video.setLooping(true); } catch (Throwable ignored) {} return; }
                try { com.sanhe.sv.diag.Diag.log("Auto", "completion auto=" + autoSwipe + " live=" + liveMode + " vis=" + visible + " key=" + showingKey); } catch (Throwable ignored) {}
                if (!liveMode) {
                    final String doneKey = showingKey;
                    // v17.0: 会员试看片段放完 -> 自动滑下一条（不卡在黑屏上）
                    final boolean wasPreview = previewHintSec > 0 && doneKey != null && doneKey.equals(previewHintKey);
                    if (autoSwipe && visible) main.post(new Runnable() { @Override public void run() { if (autoSwipe && visible && !liveMode) goNext(); } });
                    else if (wasPreview && visible) main.post(new Runnable() { @Override public void run() {
                        if (visible && !liveMode && doneKey != null && doneKey.equals(showingKey)) goNext();
                    } });
                    return;
                }
                final String keyAtEnd = showingKey;
                main.post(new Runnable() { @Override public void run() {
                    if (!liveMode || keyAtEnd == null || !keyAtEnd.equals(showingKey) || !visible) return;
                    frameShown = false; buffering = false;       // v3.5: the room's stream cut mid-way
                    if (!tryRefresh(keyAtEnd)) skipToNextRoom(keyAtEnd);   // fresh link first, otherwise next room
                }});
            }
            @Override public void onFirstFrame() {
                    if ("eikus".equals(platform)) { try { prewarmNext(); } catch (Throwable ignored) {} }
                com.sanhe.sv.diag.Diag.boot("first frame" + (quickSeeded ? " (quickstart)" : ""));
                try {
                    long now = android.os.SystemClock.elapsedRealtime();
                    long sg = com.sanhe.sv.diag.Diag.splashGoneAt();
                    com.sanhe.sv.diag.Diag.dlog(platform, "play", "firstFrame key=" + showingKey + " quick=" + quickSeeded
                            + " live=" + liveMode + " url=" + com.sanhe.sv.diag.Diag.urlForLog(lastHandedUrl)
                            + " splashGone→now=" + (sg > 0 ? (now - sg) + "ms" : "n/a") + " sinceBoot=" + com.sanhe.sv.diag.Diag.sinceBootMs() + "ms"
                            + " swipe→firstFrame=" + (swipeAt > 0 ? (now - swipeAt) + "ms" : "n/a"));
                    // v8.3: 慢起播单独亮一行 —— 超过 1.5 s 就写 SLOW，带上走的哪条路、换没换过档、缓存/预取状态
                    if (swipeAt > 0 && now - swipeAt > SLOW_FIRST_FRAME_MS) {
                        long d = now - swipeAt;
                        String why;
                        if (tierTimeouts > 0) why = "tier-timeout x" + tierTimeouts + " 首档没出帧换档后才播出来";
                        else if ("remote-refresh".equals(lastPath)) why = "链接过期先刷新再直连";
                        else if ("loopback".equals(lastPath)) why = "预取还没下完，边下边播起播慢";
                        else if ("local-file".equals(lastPath)) why = "本地文件已就绪但出首帧慢（解码/准备耗时）";
                        else why = "未预取到本地且无半截文件，远程直连慢";
                        com.sanhe.sv.diag.Diag.dlog(platform, "slow", "SLOW firstFrame key=" + showingKey + " swipe→firstFrame=" + d + "ms"
                                + " path=" + lastPath + " cached=" + playingCached + " tier=" + (urlIdx + 1) + "/" + urlCandidates.size()
                                + " tierTimeouts=" + tierTimeouts + " live=" + liveMode + " why=" + why);
                        com.sanhe.sv.diag.Diag.log("Feed", "SLOW firstFrame " + showingKey + " " + d + "ms path=" + lastPath + " why=" + why);
                    }
                } catch (Throwable ignored) {}
                frameShown = true; buffering = false; videoError = false;
                // v5.3: 记下这次真正出画面的那条 + 起播地址，下次冷启动直接起播
                if (!liveMode && !profileMode && seedKey.isEmpty()) {
                    try {
                        Item qi = mgr == null ? null : mgr.current();
                        if (qi != null && qi.key().equals(showingKey) && lastHandedUrl != null && lastHandedUrl.startsWith("http"))
                            store.saveQuickStart(qi, lastHandedUrl);
                    } catch (Throwable ignored) {}
                }
                if (liveMode) {
                    try { com.sanhe.sv.diag.Diag.dlog("live", "live", "firstFrame key=" + showingKey + " in " + (android.os.SystemClock.uptimeMillis() - loadStartedAt)
                            + "ms tier=" + (urlIdx + 1) + "/" + urlCandidates.size() + " label=" + liveTierLabel(mgr == null ? null : mgr.current())); } catch (Throwable ignored) {}
                }
                liveUserSwitch = false; liveSwitchTries = 0;
                cancelReadyRace();                           // v8.0: current clip painted its first frame -> race over
                resumeMs = 0;                                // v3.5: the resumed position has been reached
                cancelWatchdog();
                cancelLoadTimeout();                         // v4.0: painted in time -> no timeout report
                lastPlayerError = "";
                armPrefetchGate();                           // v4.0: 3 s of real playback before anything is prefetched
                revealProgressBar(true);                     // v4.0: progress line fades in only now (never before the first frame)
                if (visible) notifyOrientation();
                frameMask.setVisibility(GONE);
                updateLoadingBadge();
                if (cover.getVisibility() == VISIBLE) {
                    // v15.6: 封面淡出到第一帧，避免硬切
                    cover.animate().cancel();
                    cover.setAlpha(1f);
                    cover.animate().alpha(0f).setDuration(320).withEndAction(new Runnable() {
                        @Override public void run() { cover.setVisibility(GONE); cover.setAlpha(1f); }
                    }).start();
                }
                refreshMoreText();
            }
        });
        video.setProgressListener(new Runnable() { @Override public void run() {
            // v7.6: 每 ~0.9s 给「下一条/下下条」预热响度增益（预取到本地就解本地文件，很快；已有缓存直接跳过）
            try {
                long nowW = android.os.SystemClock.uptimeMillis();
                if (nowW - lastLoudWarmAt >= 900L) { lastLoudWarmAt = nowW; warmLoudAhead(); }
            } catch (Throwable ignored) {}
            try { prewarmNext(); } catch (Throwable ignored) {}   // v8.2: 预取一完成就预热下一条
            if (scrubActive || boosting) return;   // v4.4: the bar belongs to the finger / speed hold right now
            if (!frameShown) return;               // v4.9: while the next clip is still loading the player can still report the OLD clip's position — never paint that
            int dur = video.getDurationMs();
            if (dur <= 0) return;
            int pos = video.getPositionMs();
            if (pos > 0) lastPosMs = pos;          // v3.5: remembered so an expired link can resume here
            setProgress((int) (1000L * pos / dur));
        }});

        // author: horizontally centred near the top, inside a translucent rounded box that hugs its text
        authorView = new TextView(c);
        authorView.setTextColor(AUTHOR_TEXT);
        authorView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);   // v3.5: 灵动岛 label
        authorView.setSingleLine(true);
        authorView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        authorView.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        authorView.setPadding(0, 0, 0, 0);
        authorView.setShadowLayer(dp(2.5f), 0f, dp(0.8f), 0xE0000000);   // v4.0: keeps the name readable on bright frames
        authorAvatar = makeAvatar(c);
        authorRow = makeAuthorRow(c, authorAvatar, authorView);
        { Object tg = authorRow.getTag(); if (tg instanceof Object[]) { Object[] t = (Object[]) tg; progressTrack = (FrameLayout) t[0]; progressFill = (View) t[1]; } }
        // v4.4: the capsule is NOT a child click target any more — the page handles the tap itself
        // (capsule tap = author's works list, picture tap = play/pause, long press on either = copy text)
        authorRow.setClickable(false);
        LayoutParams alp = new LayoutParams(LayoutParams.WRAP_CONTENT, dp(ISLAND_H_DP));
        alp.gravity = Gravity.TOP | Gravity.START;   // v17.65: 博主头像+名称左上角
        alp.topMargin = dp(8);
        alp.leftMargin = dp(20); alp.rightMargin = dp(20);
        content.addView(authorRow, alp);

        // title: bottom-left, inside its own translucent rounded box that hugs the text
        titleView = new TextView(c);
        titleView.setTextColor(AUTHOR_TEXT);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        titleView.setMaxLines(TITLE_FOLD_LINES);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titleView.setLineSpacing(dp(2), 1f);
        titleView.setPadding(dp(6), dp(5), dp(6), dp(5));   // v4.0: tighter left/right padding (was 8dp); box width unchanged
        titleView.setGravity(Gravity.START | Gravity.TOP);   // v4.0: title text left-aligned, also when expanded
        titleView.setShadowLayer(dp(3f), 0f, dp(1), 0xF0000000);
        titleView.setBackground(frameBox(12));      // v3.2 hairline frame
        LayoutParams tlp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        // v3.5: the title box is centred on the screen with equal margins left / right (was pinned to the left margin)
        tlp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        tlp.leftMargin = dp(80); tlp.rightMargin = dp(80); tlp.bottomMargin = dp(34) + dp(74);
        content.addView(titleView, tlp);

        // v4.4: tiny white caption right under the top progress capsule ("2.5x 倍速播放中" / "00:12 / 00:45").
        // One shared line: it only shows while the finger is down (speed boost or drag-to-seek), never in the middle.
        hintView = new TextView(c);
        hintView.setTextColor(0xFFFFFFFF);
        hintView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);      // v8.4: 11sp→14sp 加粗 + 深色圆角底，确保看得见
        hintView.setGravity(Gravity.CENTER);
        hintView.setSingleLine(true);
        hintView.getPaint().setFakeBoldText(true);
        hintView.setIncludeFontPadding(false);
        hintView.setPadding(dp(14), dp(6), dp(14), dp(6));
        hintView.setText("2.5x 倍速播放中");                          // v8.5: 创建时就有文案 + 最小尺寸 -> 首次测量不为 0
        hintView.setMinWidth(dp(112));
        hintView.setMinHeight(dp(32));
        try {
            GradientDrawable hbg = new GradientDrawable();
            hbg.setShape(GradientDrawable.RECTANGLE);
            hbg.setColor(0x99000000);
            hbg.setCornerRadius(dp(16));
            hbg.setStroke(Math.max(1, dp(1)), 0x40FFFFFF);
            hintView.setBackground(hbg);
        } catch (Throwable ignored) {}
        hintView.setShadowLayer(dp(3f), 0f, dp(1f), 0xE6000000);
        hintView.setVisibility(GONE);
        hintView.setClickable(false);
        hintView.setFocusable(false);
        hintView.setElevation(dp(20));                              // v8.4: 压在其它子视图之上
        LayoutParams hlp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        hlp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        hlp.topMargin = dp(8 + ISLAND_H_DP + 5);
        content.addView(hintView, hlp);



        // small transient status at bottom centre ("正在加载更多…")
        moreText = new TextView(c);
        moreText.setTextColor(0xE6FFFFFF);
        moreText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        moreText.setGravity(Gravity.CENTER);
        moreText.setShadowLayer(4f, 0, 1, 0xAA000000);
        moreText.setVisibility(GONE);
        LayoutParams mlp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        mlp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        mlp.bottomMargin = dp(8);
        content.addView(moreText, mlp);

        // action column (v3.4): 很赞 / 评论 / 垃圾 all live on the root layer and stay put while the clip slides.
        likeBar = new LinearLayout(c);
        likeBar.setOrientation(LinearLayout.VERTICAL);
        likeBar.setGravity(Gravity.CENTER_HORIZONTAL);
        likeIcon = addCell(likeBar, IconView.HEART, "很赞", new OnClickListener() { @Override public void onClick(View v) { doLike(); } });
        likeLabel = (TextView) ((LinearLayout) likeBar.getChildAt(likeBar.getChildCount() - 1)).getChildAt(1);
        if ("dy".equals(platform)) {            // v2.5: 小快 shows 很赞 / 垃圾 / 我的 / 下载 only
            commentIcon = addCell(likeBar, IconView.COMMENT, "评论", new OnClickListener() { @Override public void onClick(View v) { doComment(); } });
            commentLabel = (TextView) ((LinearLayout) likeBar.getChildAt(likeBar.getChildCount() - 1)).getChildAt(1);
            commentCellL = (LinearLayout) commentIcon.getParent();
        }
        LayoutParams rlp = new LayoutParams(dp(64), LayoutParams.WRAP_CONTENT);
        rlp.gravity = Gravity.BOTTOM | Gravity.END;
        rlp.rightMargin = dp(4); rlp.bottomMargin = dp(28);
        // v3.4: likeBar is attached to the root layer below (after rightFrame), never translated with the clip.

        // v2.8: right column keeps 很赞 / 评论 / 垃圾 only; 我的 + 下载 move to a left-hand column (leftBar).
        fixedBar = new LinearLayout(c);
        fixedBar.setOrientation(LinearLayout.VERTICAL);
        fixedBar.setGravity(Gravity.CENTER_HORIZONTAL);
        dislikeIcon = addCell(fixedBar, IconView.POOP, "垃圾", new OnClickListener() { @Override public void onClick(View v) { doDislike(); } });
        LayoutParams frlp = new LayoutParams(dp(64), LayoutParams.WRAP_CONTENT);
        frlp.gravity = Gravity.BOTTOM | Gravity.END;
        frlp.rightMargin = dp(4); frlp.bottomMargin = dp(28);
        addView(fixedBar, frlp);                 // root layer: above content, never translated
        fixedBar.addOnLayoutChangeListener(new OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                final int hh = b - t;
                if (hh > 0 && hh != fixedBarH) {
                    fixedBarH = hh;              // likeBar / peekLikeBar sit right on top of it: relayout
                    post(new Runnable() { @Override public void run() { applyLayout(); } });
                }
            }
        });

        // v2.8: left-hand column: 我的 + 下载 (root level, never slides with the clip; hidden in landscape)
        leftBar = new LinearLayout(c);
        leftBar.setOrientation(LinearLayout.VERTICAL);
        leftBar.setGravity(Gravity.CENTER_HORIZONTAL);
        // v12.3: 自动上滑按钮在看直播上方，状态持久化
        autoSwipe = c.getSharedPreferences("ui", Context.MODE_PRIVATE).getBoolean("auto_swipe", false);
        autoIcon = addCell(leftBar, IconView.AUTOUP, "自动滑", new OnClickListener() { @Override public void onClick(View v) { toggleAutoSwipe(); } });
        autoIcon.setActive(autoSwipe);
        autoCell = (LinearLayout) autoIcon.getParent();
        if ("xg4k".equals(platform)) {
            xgEpCell = makeXgEpisodeCell();
            likeBar.addView(xgEpCell, 0);
        }
        if (liveTab) {
            // v5.5: 清晰度「切换」按钮 = 左列最上面一格，紧贴在 看直播/看视频 正上方；图标（原切换双箭头）+ 文字「切换」
            // 的尺寸 / 颜色 / 阴影和 看直播/看视频 那格完全一样（同一个 addCell 规格），同宽同框；只有直播多档清晰度时才显示。
            qualityCell = new LinearLayout(c);
            qualityCell.setOrientation(LinearLayout.VERTICAL);
            qualityCell.setGravity(Gravity.CENTER_HORIZONTAL);
            qualityCell.setPadding(dp(6), dp(4), dp(6), dp(4));
            qualityCell.setClickable(true);
            qualityCell.setContentDescription("切换清晰度");
            qualityCell.setOnClickListener(new OnClickListener() { @Override public void onClick(View v) { cycleLiveQuality(); } });
            qualityCell.setOnTouchListener(new SwipeForward(this, touchSlop, swipeTarget));   // v5.6
            IconView qIcon = new IconView(c, IconView.SWITCH);
            qualityCell.addView(qIcon, new LinearLayout.LayoutParams(dp(COL_ICON_DP), dp(COL_ICON_DP)));
            TextView qTv = new TextView(c);
            qTv.setText("切换");
            qTv.setTextColor(Color.WHITE);
            qTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, COL_LABEL_SP);
            qTv.setGravity(Gravity.CENTER);
            qTv.setShadowLayer(dp(2.8f), 0f, dp(1), 0xE6000000);
            LinearLayout.LayoutParams qtlp = new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
            qtlp.topMargin = dp(1);
            qualityCell.addView(qTv, qtlp);
            qualityCell.setVisibility(GONE);
            leftBar.addView(qualityCell, new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
            // v3.2: live toggle sits directly ABOVE 我的 on the left column (小抖 / 小快 / 小B main pages)
            liveIcon = addCell(leftBar, IconView.LIVE, "看直播", new OnClickListener() { @Override public void onClick(View v) { toggleLive(); } });
            liveCell = (LinearLayout) liveIcon.getParent();
            liveLabel = (TextView) liveCell.getChildAt(1);
        }
        // v8.2: 「我的」「下载」回到左列（和 看直播/看视频 同一个圆角细框里），底栏只留居中的当前源图标
        personIcon = addCell(leftBar, IconView.PERSON, "我的", new OnClickListener() { @Override public void onClick(View v) { host.openMy(); } });
        downloadIcon = addCell(leftBar, IconView.DOWNLOAD, "下载", new OnClickListener() { @Override public void onClick(View v) { doDownload(); } });
        downloadCellL = (LinearLayout) downloadIcon.getParent();
        leftBar.setBackground(frameBox(14));        // v3.3 hairline frame around 我的 / 下载
        leftBar.setPadding(dp(2), dp(2), dp(2), dp(2));        // v3.5: tighter frame padding
        LayoutParams llp = new LayoutParams(dp(64), LayoutParams.WRAP_CONTENT);
        llp.gravity = Gravity.BOTTOM | Gravity.START;
        llp.leftMargin = dp(4); llp.bottomMargin = dp(28);
        addView(leftBar, llp);
        // v3.2: one hairline frame around the whole right-hand column (很赞 / 评论 live in the sliding
        // content layer while 垃圾 is root-level, so the frame itself is a static root-level view).
        rightFrame = new View(c);
        rightFrame.setBackground(frameBox(14));
        rightFrame.setClickable(false);
        FrameLayout.LayoutParams rflp = new FrameLayout.LayoutParams(dp(64), dp(100));
        rflp.gravity = Gravity.BOTTOM | Gravity.END;
        rflp.rightMargin = dp(4); rflp.bottomMargin = dp(28);
        addView(rightFrame, rflp);
        addView(likeBar, rlp);                   // v3.4: root layer, fixed — does not follow the finger
        // v4.2: rightFrame was added after fixedBar, so its translucent dark fill (0x33 black) was painted
        // OVER the 垃圾 cell and made the broken-heart icon and its label look grey (~211 instead of 255).
        // Bring the cell back on top so it is the same pure white as 很赞 / 评论 (red when active).
        fixedBar.bringToFront();

        // v3.4: small white shadowed captions for live rooms: 人数 above 很赞, 清晰度 above 看直播/看视频
        liveCountView = makeLiveCaption(c);
        FrameLayout.LayoutParams lcvp = new FrameLayout.LayoutParams(dp(64), LayoutParams.WRAP_CONTENT);
        lcvp.gravity = Gravity.BOTTOM | Gravity.END;
        lcvp.rightMargin = dp(4); lcvp.bottomMargin = dp(28);
        addView(liveCountView, lcvp);
        leftBar.addOnLayoutChangeListener(new OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                final int lh = b - t - leftFrameExtra;      // v4.0: ignore the part stretched to the screen bottom
                if (lh > 0 && lh != leftBarH) {
                    leftBarH = lh;
                    post(new Runnable() { @Override public void run() { applyLayout(); } });
                }
            }
        });
        likeBar.addOnLayoutChangeListener(new OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                final int lh = b - t;
                if (lh > 0 && lh != likeBarH) {
                    likeBarH = lh;
                    post(new Runnable() { @Override public void run() { applyLayout(); } });
                }
            }
        });
        leftBar.setVisibility(profileMode ? GONE : VISIBLE);    // author page keeps its back arrow only

        // decorative particle layer for like / dislike feedback (never takes touches)
        burstView = new BurstView(c);
        content.addView(burstView, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        // v7.8: 「赞啦」 bubble — small dark pill with white text, placed just above the like icon (see showLikeToastAboveIcon)
        likeToastView = new TextView(c);
        likeToastView.setText("赞啦");
        likeToastView.setTextColor(Color.WHITE);
        likeToastView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        likeToastView.setGravity(Gravity.CENTER);
        likeToastView.setIncludeFontPadding(false);
        likeToastView.setPadding(dp(12), dp(6), dp(12), dp(6));
        GradientDrawable ltd = new GradientDrawable();
        ltd.setShape(GradientDrawable.RECTANGLE);
        ltd.setColor(0xF0222228);
        ltd.setCornerRadius(dp(16));
        likeToastView.setBackground(ltd);
        likeToastView.setVisibility(GONE);
        likeToastView.setAlpha(0f);
        likeToastView.setClickable(false);
        likeToastView.setFocusable(false);
        likeToastView.setElevation(dp(2));
        LayoutParams ltlp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        ltlp.gravity = Gravity.TOP | Gravity.START;
        addView(likeToastView, ltlp);

        // centred translucent play badge shown only while the viewer has paused the clip
        playOverlay = new IconView(c, IconView.PLAY);
        playOverlay.setClickable(false);
        playOverlay.setVisibility(GONE);
        LayoutParams polp = new LayoutParams(dp(84), dp(84));
        polp.gravity = Gravity.CENTER;
        content.addView(playOverlay, polp);

        // full-page state overlay (error / ended only — "loading" is shown by the spinner badge)
        stateBox = new LinearLayout(c);
        stateBox.setOrientation(LinearLayout.VERTICAL);
        stateBox.setGravity(Gravity.CENTER);
        stateBox.setPadding(dp(28), dp(28), dp(28), dp(28));
        stateText = new TextView(c);
        stateText.setTextColor(0xE6FFFFFF);
        stateText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        stateText.setGravity(Gravity.CENTER);
        stateText.setLineSpacing(dp(4), 1f);
        stateBox.addView(stateText, new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        // v6.0: 小红书「需重新登录」时出现的按钮 —— 直接进网页登录，登完返回自动重试
        reloginBtn = new TextView(c);
        reloginBtn.setText("重新登录");
        reloginBtn.setTextColor(0xFFFFFFFF);
        reloginBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        reloginBtn.setGravity(Gravity.CENTER);
        reloginBtn.getPaint().setFakeBoldText(true);
        reloginBtn.setIncludeFontPadding(false);
        reloginBtn.setPadding(dp(26), dp(12), dp(26), dp(12));
        GradientDrawable rbg = new GradientDrawable();
        rbg.setShape(GradientDrawable.RECTANGLE);
        rbg.setColor(0xFFFF2E55);
        rbg.setCornerRadius(dp(24));
        reloginBtn.setBackground(rbg);
        reloginBtn.setClickable(true);
        reloginBtn.setVisibility(GONE);
        reloginBtn.setOnClickListener(new OnClickListener() { @Override public void onClick(View v) {
            if (liveFailKey != null) { retryLive(); return; }   // v6.2: 直播失败后的「重试」
            try {
                boolean risk = xhsRiskMode();
                android.content.Intent in = new android.content.Intent(getContext(), com.sanhe.sv.ui.WebLoginActivity.class);
                in.putExtra(com.sanhe.sv.ui.WebLoginActivity.EXTRA_PLATFORM, platform);
                if (risk) {
                    // v6.1: 300011 风控 = 这个账号本身被限制，重登同一账号没用 -> 换号登录，先清旧 Cookie 再开登录页
                    in.putExtra(com.sanhe.sv.ui.WebLoginActivity.EXTRA_CLEAR, true);
                    try { com.sanhe.sv.net.XhsApi.noteRelogin(); } catch (Throwable ignored) {}
                }
                getContext().startActivity(in);
            } catch (Throwable t) {
                try { toast("打不开登录页：" + t); } catch (Throwable ignored) {}
            }
        } });
        LinearLayout.LayoutParams rlbp = new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        rlbp.topMargin = dp(14);
        stateBox.addView(reloginBtn, rlbp);
        LayoutParams slp = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT);
        content.addView(stateBox, slp);
        stateBox.setOnClickListener(new OnClickListener() { @Override public void onClick(View v) {
            if (liveFailKey != null) { retryLive(); return; }   // v6.2: 直播失败页 = 点一下重试
            if (mobileBlocked && NetState.isMobile(getContext())) { askMobile(); return; }
            if ("xg4k".equals(platform)) { returnToCatalog(null); return; }   // v4.9: ask again
            if (mgr.error != null || mgr.ended) { retryFeed(); }
        }});

        // v5.1: 启动骨架占位 —— 启动页不再等首批网络结果，滑走后这里显示「正在加载…」（不接收触摸，手势照常）
        loadHint = new TextView(c);
        loadHint.setText("正在加载…");
        loadHint.setTextColor(0x99FFFFFF);
        loadHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        loadHint.setGravity(Gravity.CENTER);
        loadHint.setClickable(false);
        loadHint.setFocusable(false);
        loadHint.setVisibility(GONE);
        content.addView(loadHint, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        // centre loading badge (white translucent rounded box + spinner icon only, never takes touches)
        loadBadge = makeLoadingBadge();
        loadBadge.setVisibility(GONE);
        LayoutParams lblp = new LayoutParams(dp(52), dp(52));
        lblp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;    // v2.9: bottom centre (icon row area), never the middle of the picture
        lblp.bottomMargin = dp(19);
        content.addView(loadBadge, lblp);

        // left-side "还原" pill: appears only while the clip is pinched larger than 1x,
        // tap to go back to the original fitted size (then it hides itself)
        zoomResetBtn = new TextView(c);
        zoomResetBtn.setText("还原");
        zoomResetBtn.setTextColor(Color.WHITE);
        zoomResetBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        zoomResetBtn.setGravity(Gravity.CENTER);
        zoomResetBtn.setIncludeFontPadding(false);
        zoomResetBtn.setPadding(dp(16), dp(9), dp(16), dp(9));
        GradientDrawable zb = new GradientDrawable();
        zb.setShape(GradientDrawable.RECTANGLE);
        zb.setColor(0x99000000);
        zb.setCornerRadius(dp(20));
        zb.setStroke(Math.max(1, dp(1)), 0x59FFFFFF);
        zoomResetBtn.setBackground(zb);
        zoomResetBtn.setVisibility(GONE);
        zoomResetBtn.setOnClickListener(new OnClickListener() { @Override public void onClick(View v) {
            video.animateResetZoom();          // v7.8: glide back to 1x
            updateZoomUi();
            zoomResetBtn.postDelayed(zoomUiSync, 240);   // hide the pill once the glide has finished
        }});
        LayoutParams zlp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        zlp.gravity = Gravity.START | Gravity.CENTER_VERTICAL;
        zlp.leftMargin = dp(12);
        content.addView(zoomResetBtn, zlp);

        // v8.2: 「切换横屏」按钮 —— 圆形深色半透明小按钮，只留旋转图标（无文字）。
        // 竖屏时在右侧操作栏「很赞」图标正上方；横屏时挪到屏幕最左侧居中，点它切回竖屏。
        rotateBtn = new LinearLayout(c);
        rotateBtn.setOrientation(LinearLayout.HORIZONTAL);
        rotateBtn.setGravity(Gravity.CENTER);
        rotateBtn.setClickable(true);
        rotateBtn.setContentDescription("切换横屏");
        GradientDrawable rb = new GradientDrawable();
        rb.setShape(GradientDrawable.OVAL);
        rb.setColor(0xB31A1A1E);
        rb.setStroke(Math.max(1, dp(1)), 0x40FFFFFF);
        rotateBtn.setBackground(rb);
        IconView rotateIcon = new IconView(c, IconView.ROTATE);
        rotateBtn.addView(rotateIcon, new LinearLayout.LayoutParams(dp(26), dp(26)));
        rotateBtn.setVisibility(GONE);
        rotateBtn.setOnClickListener(new OnClickListener() { @Override public void onClick(View v) {
            manualLand = !manualLand;
            com.sanhe.sv.diag.Diag.log("Feed", "rotateBtn -> " + (manualLand ? "landscape" : "portrait"));
            notifyOrientation();
            syncRotateLabel();
            if (host instanceof View) { }   // no-op
            main.postDelayed(new Runnable() { @Override public void run() { applyLayout(); } }, 420);
        }});
        LayoutParams rblp = new LayoutParams(dp(42), dp(42));
        rblp.gravity = Gravity.BOTTOM | Gravity.END;
        addView(rotateBtn, rblp);      // root 层：右侧操作栏顶上，不上滑跟随画面

    }

    /** v8.2: 按钮只留图标（无文字），只同步无障碍描述。 */
    private void syncRotateLabel() {
        if (rotateTxt != null) rotateTxt.setText(manualLand ? "切换竖屏" : "切换横屏");
        if (rotateBtn != null) rotateBtn.setContentDescription(manualLand ? "切换竖屏" : "切换横屏");
    }

    /** v8.1: true while the viewer chose landscape with the rotate button. */
    public boolean isManualLandscape() { return manualLand; }

    /**
     * v7.8: pinch handling. The span ratio and the focus midpoint are turned into a view-space
     * zoom + two-finger pan on CropVideoView, which only updates GPU view properties (scale /
     * translation) coalesced to one update per frame — no setTransform per touch event, no layout.
     */
    private void pinchTouch(MotionEvent e) {
        final int n = e.getPointerCount();
        if (n < 2) { lastSpan = 0f; zoomHasFocus = false; return; }
        final int action = e.getActionMasked();
        if (action == MotionEvent.ACTION_POINTER_UP || action == MotionEvent.ACTION_POINTER_DOWN) {
            lastSpan = 0f; zoomHasFocus = false;         // finger set changed: re-measure the baseline (no jump)
        }
        float sx = 0f, sy = 0f;
        for (int i = 0; i < n; i++) { sx += e.getX(i); sy += e.getY(i); }
        float fx = sx / n, fy = sy / n;
        // span = mean distance of all fingers from the focal point (robust when a 3rd finger joins)
        float span = 0f;
        for (int i = 0; i < n; i++) { float dx = e.getX(i) - fx, dy = e.getY(i) - fy; span += (float) Math.sqrt(dx * dx + dy * dy); }
        span /= n;
        // two-finger drag: the picture follows the midpoint of the fingers
        if (zoomHasFocus) video.panZoomBy(fx - zoomLastFx, fy - zoomLastFy);
        if (lastSpan > 1f && span > 1f) {
            float factor = span / lastSpan;
            if (Math.abs(factor - 1f) > 0.0008f) video.zoomAbout(fx, fy, factor);
        }
        lastSpan = span;
        zoomLastFx = fx; zoomLastFy = fy; zoomHasFocus = true;
        updateZoomUi();
    }

    private boolean zoomUiShown = false;
    private final Runnable zoomUiSync = new Runnable() { @Override public void run() { updateZoomUi(); } };

    private void updateZoomUi() {
        if (zoomResetBtn == null || video == null) return;
        boolean show = video.isZoomed();
        syncReflectionZoom(show);            // v7.9: 双指放大时隐藏上下倒影，还原到 1x 后恢复
        if (show == zoomUiShown && (zoomResetBtn.getVisibility() == VISIBLE) == show) return;   // v7.8: no setVisibility per move event
        zoomUiShown = show;
        zoomResetBtn.setVisibility(show ? VISIBLE : GONE);
    }

    private IconView addCell(LinearLayout bar, int type, String label, OnClickListener l) {
        LinearLayout cell = new LinearLayout(getContext());
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER_HORIZONTAL);
        cell.setPadding(dp(6), dp(4), dp(6), dp(4));            // v3.5: 4dp top/bottom so the column reads as one tight stack (was 9 -> 6 -> 4)
        IconView icon = new IconView(getContext(), type);
        cell.addView(icon, new LinearLayout.LayoutParams(dp(COL_ICON_DP), dp(COL_ICON_DP)));   // v3.5: 26dp (was 32dp)
        // white label with a soft dark shadow: stays legible over bright frames
        TextView tv = new TextView(getContext());
        tv.setText(label);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, COL_LABEL_SP);   // v3.5: 10.5sp (was 12sp)
        tv.setGravity(Gravity.CENTER);
        tv.setShadowLayer(dp(2.8f), 0f, dp(1), 0xE6000000);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(1);                                    // v3.5: label hugged to its icon
        cell.addView(tv, lp);
        if (l != null) {                         // display-only cells (neighbour preview) take no clicks
            cell.setClickable(true);
            cell.setOnClickListener(l);
            cell.setContentDescription(label);
            cell.setOnTouchListener(new SwipeForward(this, touchSlop, swipeTarget));   // v5.6: 按钮列上滑/下滑也能切视频
        }
        bar.addView(cell, new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        cells.add(cell);
        return icon;
    }

    // ---------------- insets & orientation-aware layout ----------------
    public void setInsets(int top, int bottom) { setInsets(top, bottom, 0, 0); }

    public void setInsets(int top, int bottom, int left, int right) {
        topInset = top; bottomInset = bottom; leftInset = left; rightInset = right;
        if (xgCatalog != null) xgCatalog.setTopInset(topInset);
        applyLayout();
    }

    /** Height (px) to keep clear above the bottom inset, so the title sits above the host's platform icons. */
    /** v3.7: bottomReserve = distance from the bottom inset up to the TOP edge of the host's bar frame;
     *  barGap = distance from the bottom inset up to its BOTTOM edge. Side column frames end level with it. */
    public void setBottomBar(int reservePx, int barGapPx) { setBottomBar(reservePx, barGapPx, false); }

    /** v4.0 (experiment): flush=true lets the side-column frames extend down to the very bottom edge of the screen
     *  (their buttons stay where they are, inside the lower part of the taller frame). */
    public void setBottomBar(int reservePx, int barGapPx, boolean flush) {
        bottomReserve = Math.max(0, reservePx);
        bottomBarGap = barGapPx;
        framesFlush = flush;
        post(new Runnable() { @Override public void run() { applyLayout(); } });
    }
    private boolean framesFlush = false;
    private int leftFrameExtra = 0;
    // v4.0: swipe chrome — the author capsule and title stay fixed at their place (they are counter-translated
    // against the sliding content) and, with the right / left button columns, fade out as the swipe progresses.
    private boolean chromeFading = false;
    private static final float CHROME_MIN_ALPHA = 0.18f;

    public void setBottomReserve(int px) {
        bottomReserve = Math.max(0, px);
        applyLayout();
    }

    /** v4.4: lift the title box (and its swipe twin) by px, without touching the button columns. */
    public void setTitleLift(int px) {
        titleLift = Math.max(0, px);
        post(new Runnable() { @Override public void run() { applyLayout(); } });
    }

    public int getTitleLift() { return titleLift; }

    /** True while the clip on screen is a landscape video (and the page is the visible one). */
    // v8.1: 取消自动横竖屏 —— 只有手动点了「切换横屏」才转（不再看当前视频是不是横屏/系统自动旋转开关）
    public boolean wantsLandscape() {
        // v8.1: 只有横屏画幅的视频才有「切换横屏」按钮；竖屏视频不显示按钮，也不允许转横屏
        return visible && !liveMode && manualLand && video != null && video.isLandscape();
    }

    /** Tell the host whether the screen may turn sideways for the clip that is on screen now. */
    // ---------------- v5.0: blurred reflection under a landscape clip ----------------
    private final Runnable reflTick = new Runnable() { @Override public void run() {
        reflRunning = false;
        if (refl != null && visible && refl.isAllowed()) {
            if (frameShown && !liveMode && !landscapeNow) refl.tick();
            scheduleReflTick();
        }
    }};

    private void scheduleReflTick() {
        if (reflRunning) return;
        reflRunning = true;
        main.postDelayed(reflTick, 620);
    }

    private boolean reflZoomHidden = false;     // v7.9: last zoom state pushed to the reflection
    private boolean reflFadeOutPending = false;

    /** v7.9: 双指放大（scale > 1）期间把上下倒影淡出并停掉抓帧；回到 1x（点「还原」/双指缩回/换视频）再淡入恢复。 */
    private void syncReflectionZoom(boolean zoomed) {
        if (refl == null) return;
        if (zoomed == reflZoomHidden) return;
        reflZoomHidden = zoomed;
        updateReflection(landscapeNow);
        com.sanhe.sv.diag.Diag.log("Feed", "refl zoom " + (zoomed ? "hide" : "show"));
    }

    private void updateReflection(boolean land) {
        if (refl == null) return;
        boolean on = !land && visible && !liveMode && !profileMode && video != null && video.isLandscape()
                && !video.isZoomed();        // v7.9: zoomed-in picture -> no reflection
        if (on) {
            reflFadeOutPending = false;
            refl.animate().cancel();
            if (refl.getAlpha() < 0.999f) refl.animate().alpha(1f).setDuration(180).start();
            if (!refl.isAllowed()) refl.setAllowed(true);
            scheduleReflTick();
            return;
        }
        if (!refl.isAllowed()) {
            if (refl.getAlpha() != 0f) { refl.animate().cancel(); refl.setAlpha(0f); }
            return;
        }
        if (refl.getAlpha() <= 0.01f) { refl.setAllowed(false); return; }
        if (reflFadeOutPending) return;
        reflFadeOutPending = true;
        refl.animate().cancel();
        refl.animate().alpha(0f).setDuration(150).withEndAction(new Runnable() { @Override public void run() {
            reflFadeOutPending = false;
            if (refl != null && refl.getAlpha() <= 0.01f) refl.setAllowed(false);
        }}).start();
    }

    /** v8.1: 当前视频是不是横屏画幅（尺寸已知且宽>高）。 */
    private boolean clipIsLandscape() {
        return video != null && video.isLandscape();
    }

    private void notifyOrientation() {
        // v8.1: 切到（或用尺寸判定的）竖屏视频时，手动横屏状态复位 -> 自动回竖屏、按钮隐藏
        if (manualLand && video != null && video.getVideoWidth() > 0 && video.getVideoHeight() > 0 && !video.isLandscape()) {
            manualLand = false;
            syncRotateLabel();
        }
        if (visible && host != null) host.onOrientationHint(wantsLandscape());
    }

    /**
     * Places the floating chrome for the current window shape. Portrait keeps the classic
     * layout; on a landscape screen (a landscape clip while the phone is held sideways) the
     * action column switches to a compact size, insets on every side are respected, and the
     * title is capped to 3 lines so it never climbs over the video.
     */
    private void applyLayout() {
        if (authorView == null || likeBar == null || fixedBar == null || titleView == null) return;
        int w = getWidth(), h = getHeight();
        boolean land = w > 0 && h > 0 && w > h;
        landscapeNow = land;
        updateLandBar();
        updateReflection(land);
        int top = topInset, bottom = bottomInset, left = leftInset, right = rightInset;

        // v2.5 landscape: the picture is kept clear of the status bar (top) and the home / gesture bar
        // (bottom) by letterboxing it inside the band between them; portrait stays edge to edge.
        LayoutParams vlp = (LayoutParams) video.getLayoutParams();
        vlp.topMargin = land ? top : 0;
        vlp.bottomMargin = land ? bottom : 0;
        video.setLayoutParams(vlp);
        LayoutParams clp = (LayoutParams) cover.getLayoutParams();
        clp.topMargin = land ? top : 0;
        clp.bottomMargin = land ? bottom : 0;
        cover.setLayoutParams(clp);
        if (peekCover != null) {
            FrameLayout.LayoutParams pclp = (FrameLayout.LayoutParams) peekCover.getLayoutParams();
            pclp.topMargin = land ? top : 0;
            pclp.bottomMargin = land ? bottom : 0;
            peekCover.setLayoutParams(pclp);
        }

        // v2.5 landscape: only the author pill (avatar + name), the title and the bottom strip
        // (progress bar / platform icons) are hidden. The right-hand button column stays.
        if (!profileMode || showAuthorPill) { Item curI = (mgr != null) ? mgr.current() : null; authorRow.setVisibility(land || uiHidden || (curI != null && curI.isImageNote()) ? GONE : VISIBLE); }   // 浏览图片不显示博主胶囊
        titleView.setVisibility(land || uiHidden || !titleHasText ? GONE : VISIBLE);
        peekAuthorRow.setVisibility(land ? GONE : VISIBLE);
        peekTitle.setVisibility(land || !peekTitleHasText ? GONE : VISIBLE);
        peekHint.setVisibility(land || !peekHintWanted ? GONE : VISIBLE);

        FrameLayout.LayoutParams palp2 = (FrameLayout.LayoutParams) peekAuthorRow.getLayoutParams();
        palp2.topMargin = top + dp(2);
        palp2.leftMargin = left + dp(8);
        peekAuthorRow.setLayoutParams(palp2);
        LayoutParams alp = (LayoutParams) authorRow.getLayoutParams();
        // v2.5: author (avatar + name) sits right below the status bar / cutout, not half a screen lower
        alp.topMargin = top + (("xg4k".equals(platform) && !isXgCatalogShowing()) ? dp(5) : dp(2));   // 片库播放让开顶部细进度条
        if (hintView != null) {                                   // v4.4: caption hugs the capsule's lower edge
            LayoutParams hlp = (LayoutParams) hintView.getLayoutParams();
            hlp.topMargin = top + dp(2 + ISLAND_H_DP + 5);
            hintView.setLayoutParams(hlp);
            if (land) clearHintState();
        }
        alp.leftMargin = left + dp(8) + (("xg4k".equals(platform) && !isXgCatalogShowing()) ? dp(44) : 0); alp.rightMargin = right + dp(20);
        authorRow.setLayoutParams(alp);
        syncXgBackBtnPos();

        // v3.5: the left / right button columns are lifted so their rounded frames end 14dp ABOVE the bottom
        // bar frame (they never cross it any more). bottomReserve = distance from the bottom inset to the
        // top edge of the bar frame (set by the host). Landscape (bar hidden) keeps the old edge gap.
        int barTop = (!land && bottomReserve > 0) ? bottom + bottomReserve : -1;
        // v3.7: the left / right button columns drop down so their frames end level with the bottom bar
        // frame (same bottom edge). Landscape or pages without a host bar keep the old edge gap.
        int barBottom;
        if (barTop <= 0) barBottom = bottom + dp(land ? 10 : 26);
        else if (bottomBarGap >= 0) barBottom = bottom + bottomBarGap;   // v7.3: 左右按钮列下移到最底，底边与正中当前源图标外框的底部横线对齐（=bottomInset+ICON_BOTTOM_GAP_DP，和底栏框同一条底线）
        else barBottom = barTop + dp(14);
        // v4.0 experiment: how far the frame boxes are stretched below their buttons (to the screen bottom)
        int frameExtra = 0;
        if (framesFlush && !land && barTop > 0) frameExtra = barBottom;
        leftFrameExtra = frameExtra;
        LayoutParams frlp = (LayoutParams) fixedBar.getLayoutParams();
        frlp.bottomMargin = barBottom;
        frlp.rightMargin = right + dp(4);
        fixedBar.setLayoutParams(frlp);
        LayoutParams rlp = (LayoutParams) likeBar.getLayoutParams();     // stacked directly above fixedBar
        rlp.bottomMargin = barBottom + fixedBarH;
        rlp.rightMargin = right + dp(4);
        likeBar.setLayoutParams(rlp);
        if (peekLikeBar != null) {
            FrameLayout.LayoutParams pklp = (FrameLayout.LayoutParams) peekLikeBar.getLayoutParams();
            pklp.bottomMargin = barBottom + fixedBarH;
            pklp.rightMargin = right + dp(4);
            peekLikeBar.setLayoutParams(pklp);
        }
        if (rightFrame != null) {                                       // v3.2 frame around the whole right column
            FrameLayout.LayoutParams rflp = (FrameLayout.LayoutParams) rightFrame.getLayoutParams();
            rflp.bottomMargin = frameExtra > 0 ? 0 : barBottom;          // v4.0: box reaches the screen bottom
            rflp.rightMargin = right + dp(4);
            rflp.height = fixedBarH + likeBarH + frameExtra;
            rightFrame.setLayoutParams(rflp);
            rightFrame.setVisibility(uiHidden ? GONE : VISIBLE);
        }
        // v2.8: 我的 / 下载 sit at the lower left in portrait only
        int leftColReserve = 0;
        if (leftBar != null) {
            leftBar.setVisibility(land || profileMode || uiHidden ? GONE : VISIBLE);
            LayoutParams llp = (LayoutParams) leftBar.getLayoutParams();
            llp.bottomMargin = frameExtra > 0 ? 0 : barBottom;
            llp.leftMargin = left + dp(4);
            llp.height = frameExtra > 0 ? (leftBarH + frameExtra) : LayoutParams.WRAP_CONTENT;   // v4.0: box reaches the screen bottom
            leftBar.setLayoutParams(llp);
            leftColReserve = dp(66);
        }

        // v3.4: live captions sit directly above 很赞 (right) and 看直播/看视频 (left), inside each column's width
        if (liveCountView != null) {
            FrameLayout.LayoutParams lcvp = (FrameLayout.LayoutParams) liveCountView.getLayoutParams();
            lcvp.bottomMargin = barBottom + fixedBarH + likeBarH + dp(1);
            lcvp.rightMargin = right + dp(4);
            liveCountView.setLayoutParams(lcvp);
            liveCountView.setVisibility(!land && liveMode && !liveCountText.isEmpty() ? VISIBLE : GONE);
        }
        LayoutParams tlp = (LayoutParams) titleView.getLayoutParams();
        // v3.0: title sits right above the bottom icon row (was ~34dp gap on top of the reserved strip)
        int titleGap = land ? 12 : (bottomReserve > 0 ? 4 : 26);
        int lift = land ? 0 : titleLift;                       // v4.4: title (only) rises above a floating host icon
        tlp.bottomMargin = bottom + dp(titleGap) + bottomReserve + lift;
        // v3.8: the title box is exactly as wide as the bottom tab-bar frame and shares its left / right edges
        // (the bar is centred on the whole screen, so the box is centred on the same axis).
        if (land) {
            tlp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            tlp.width = LayoutParams.WRAP_CONTENT;
            tlp.leftMargin = left + dp(80);
            tlp.rightMargin = right + dp(80);
        } else {
            int bw = titleBoxWidth(w);
            int lx = Math.max(0, (w - bw) / 2);
            tlp.gravity = Gravity.BOTTOM | Gravity.START;
            tlp.width = bw;
            tlp.leftMargin = lx;
            tlp.rightMargin = Math.max(0, w - bw - lx);
        }
        titleView.setLayoutParams(tlp);
        applyTitleState();


        LayoutParams mlp = (LayoutParams) moreText.getLayoutParams();
        mlp.bottomMargin = bottom + dp(land ? 16 : 22);
        moreText.setLayoutParams(mlp);

        LayoutParams zlp = (LayoutParams) zoomResetBtn.getLayoutParams();
        zlp.leftMargin = left + dp(12);
        zlp.topMargin = land ? dp(70) : 0;      // v8.1: landscape -> 倒影「还原」下移，给最左侧的「切换竖屏」让位
        zoomResetBtn.setLayoutParams(zlp);

        // v8.2: 「切换横屏」按钮：竖屏时在右侧操作栏「很赞」图标正上方（圆按钮、无文字）；横屏时最左侧居中。
        if (rotateBtn != null) {
            boolean rbShow = visible && !liveMode && !profileMode && !animating && !videoError && clipIsLandscape();   // v8.1: 仅横屏画幅的视频才显示
            rotateBtn.setVisibility(rbShow ? VISIBLE : GONE);
            syncRotateLabel();
            LayoutParams blp2 = (LayoutParams) rotateBtn.getLayoutParams();
            if (land) {
                blp2.gravity = Gravity.START | Gravity.CENTER_VERTICAL;
                blp2.leftMargin = left + dp(14);
                blp2.bottomMargin = 0;
                blp2.rightMargin = 0;
            } else {
                blp2.gravity = Gravity.BOTTOM | Gravity.END;
                blp2.leftMargin = 0;
                blp2.rightMargin = right + dp(16);
                blp2.bottomMargin = barBottom + fixedBarH + likeBarH + dp(6);
            }
            rotateBtn.setLayoutParams(blp2);
        }

        // peek layer mirrors the same insets
        FrameLayout.LayoutParams palp = (FrameLayout.LayoutParams) peekAuthorRow.getLayoutParams();
        palp.topMargin = top + dp(2);   // v17.53: 作者头像+名称紧贴状态栏下边缘        // v2.6: same slot as the content layer's author row (no jump / flash after sliding)
        palp.leftMargin = left + dp(20); palp.rightMargin = right + dp(20);
        peekAuthorRow.setLayoutParams(palp);
        FrameLayout.LayoutParams ptl = (FrameLayout.LayoutParams) peekTitle.getLayoutParams();
        ptl.bottomMargin = bottom + dp(titleGap) + bottomReserve + lift;
        if (land) {
            ptl.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            ptl.width = LayoutParams.WRAP_CONTENT;
            ptl.leftMargin = left + dp(80);
            ptl.rightMargin = right + dp(80);
        } else {
            int bw = titleBoxWidth(w);
            int lx = Math.max(0, (w - bw) / 2);
            ptl.gravity = Gravity.BOTTOM | Gravity.START;
            ptl.width = bw;
            ptl.leftMargin = lx;
            ptl.rightMargin = Math.max(0, w - bw - lx);
        }
        peekTitle.setLayoutParams(ptl);
        peekTitle.setMaxLines(TITLE_FOLD_LINES);

        // v2.9: loading badge lives at the bottom (portrait) / centred (landscape); the host may draw it on its icon row
        LayoutParams lblp = (LayoutParams) loadBadge.getLayoutParams();
        lblp.gravity = land ? Gravity.CENTER : (Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        lblp.leftMargin = 0; lblp.rightMargin = 0;
        lblp.topMargin = 0;
        lblp.bottomMargin = land ? 0 : (bottom + dp(19));
        loadBadge.setLayoutParams(lblp);
        FrameLayout.LayoutParams plbp = (FrameLayout.LayoutParams) peekLoadBadge.getLayoutParams();
        plbp.gravity = land ? Gravity.CENTER : (Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        plbp.leftMargin = 0; plbp.rightMargin = 0;
        plbp.topMargin = 0;
        plbp.bottomMargin = land ? 0 : (bottom + dp(76));
        peekLoadBadge.setLayoutParams(plbp);

        applyCompactBar(land);
        applyPillWidths();
        updateLoadingBadge();
        updatePauseUi();
        updateProgressUi();
            try { syncXgEpButton(); } catch (Throwable ignored) {}
    }

    /** On a landscape screen the five buttons have to fit in ~360dp of height: shrink icons, labels and gaps. */
    private void applyCompactBar(boolean compact) {
        if (compact == compactBar) return;
        compactBar = compact;
        int iconPx = dp(compact ? 21 : COL_ICON_DP);     // v3.5: base 26dp, compact landscape 21dp
        int padV = dp(compact ? 2 : 4);                       // v3.5: 4dp cell padding (compact 2dp)
        float labelSp = compact ? 9.5f : COL_LABEL_SP;
        for (int i = 0; i < cells.size(); i++) {
            LinearLayout cell = cells.get(i);
            cell.setPadding(dp(6), padV, dp(6), padV);
            View ic = cell.getChildAt(0);
            LinearLayout.LayoutParams ilp = (LinearLayout.LayoutParams) ic.getLayoutParams();
            ilp.width = iconPx; ilp.height = iconPx;
            ic.setLayoutParams(ilp);
            TextView tv = (TextView) cell.getChildAt(1);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, labelSp);
            LinearLayout.LayoutParams tlp = (LinearLayout.LayoutParams) tv.getLayoutParams();
            tlp.topMargin = dp(1);
            tv.setLayoutParams(tlp);
        }
    }

    /** Pill boxes hug their text; cap them so a very long line never runs under the right-hand buttons. */
    private void applyPillWidths() {
        int w = contentW > 0 ? contentW : getWidth();
        if (w <= 0) return;
        int authorMax = Math.max(dp(120), w - dp(40));
        int titleMax = titleBoxWidth(w);   // v3.8: same width as the bottom tab-bar frame
        int nameMax = Math.max(dp(60), authorMax - dp(ISLAND_PAD_DP * 2 + AVATAR_GAP_DP) - dp(AVATAR_DP));   // v3.8: capsule padding 5+5, avatar gap 7
        authorView.setMaxWidth(nameMax);
        titleView.setMaxWidth(titleMax);
        peekAuthor.setMaxWidth(nameMax);
        peekTitle.setMaxWidth(titleMax);
    }

    /**
     * v3.8: width of the bottom tab-bar frame drawn by MainActivity (3 slots × 66dp = 198dp, centred;
     * shrunk to w − 160dp on narrow screens so it never touches the side columns). The title box uses
     * exactly this width and the same centre, so its left / right edges line up with the bar's.
     */
    private int titleBoxWidth(int w) {
        if (w <= 0) w = getWidth() > 0 ? getWidth() : contentW;
        int full = dp(198);
        if (w <= 0) return full;
        int avail = Math.max(dp(66), w - dp(160));
        return Math.min(full, avail);
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        boolean wasLand = oldw > oldh, nowLand = w > h;
        boolean flip = oldw > 0 && oldh > 0 && wasLand != nowLand && visible && !profileMode && !liveMode;
        contentW = w;
        applyLayout();
        if (!dragging && !animating) {
            content.setTranslationY(0);
            peekLayer.setTranslationY(h);
        }
        post(new Runnable() { @Override public void run() { updateProgressUi(); } });   // after children are laid out
        if (flip) startOrientTransition(oldw, oldh, wasLand, w, h, nowLand);   // v8.4: 横竖屏切换平滑过渡
    }

    // ---------------- v8.4: 横屏 ↔ 竖屏切换过渡动画 ----------------
    // 不重建播放器、不重新 prepare：同一路画面从旧画幅位置/大小 320ms 缓动缩放到新画幅，
    // 同时新布局下的操作栏/标题/底栏等淡入（上下模糊倒影本来就有自己的淡入淡出）。
    private android.animation.ValueAnimator orientAnim;
    private final ArrayList<View> orientFade = new ArrayList<View>();

    /** 在「band」（上下各让出 inset 的可见带）里按 fit-inside 方式居中放置 cw×ch 的画面，返回屏幕坐标矩形。 */
    private static android.graphics.RectF fitIn(int bw, int bh, int cw, int ch, float topOff) {
        float s = Math.min((float) bw / cw, (float) bh / ch);
        float pw = cw * s, ph = ch * s;
        float l = (bw - pw) / 2f, t = topOff + (bh - ph) / 2f;
        return new android.graphics.RectF(l, t, l + pw, t + ph);
    }

    private void restoreOrientChrome() {
        for (int i = 0; i < orientFade.size(); i++) { try { orientFade.get(i).setAlpha(1f); } catch (Throwable ignored) {} }
        orientFade.clear();
    }

    private void startOrientTransition(int ow, int oh, boolean wasLand, int w, int h, boolean nowLand) {
        if (video == null) return;
        int vw = video.getVideoWidth(), vh = video.getVideoHeight();
        if (vw <= 0 || vh <= 0 || video.isZoomed() || !video.hasFrame()) return;   // 画幅未知/放大中/还没出画面：不做
        android.graphics.RectF op, np;
        if (wasLand) op = fitIn(ow, oh - (topInset + bottomInset), vw, vh, topInset);
        else op = fitIn(ow, oh, vw, vh, 0f);
        int newTop = nowLand ? topInset : 0;
        if (nowLand) np = fitIn(w, h - (topInset + bottomInset), vw, vh, topInset);
        else np = fitIn(w, h, vw, vh, 0f);
        if (np.width() <= 1f || np.height() <= 1f) return;
        final float s0 = op.width() / np.width();
        final float tx0 = op.left - s0 * np.left;
        final float ty0 = op.top - newTop - s0 * (np.top - newTop);
        if (Math.abs(s0 - 1f) < 0.01f && Math.abs(tx0) < 1f && Math.abs(ty0) < 1f) return;
        if (orientAnim != null) { try { orientAnim.cancel(); } catch (Throwable ignored) {} orientAnim = null; }
        restoreOrientChrome();
        // 新布局下可见的 chrome（作者胶囊/标题/左右按钮列/切换按钮）先透明再淡入
        View[] cand = new View[] { authorRow, titleView, likeBar, fixedBar, leftBar, rightFrame, rotateBtn };
        for (int i = 0; i < cand.length; i++) {
            View v = cand[i];
            if (v != null && v.getVisibility() == VISIBLE) { v.setAlpha(0f); orientFade.add(v); }
        }
        final android.view.animation.AccelerateDecelerateInterpolator iv = new android.view.animation.AccelerateDecelerateInterpolator();
        android.animation.ValueAnimator va = android.animation.ValueAnimator.ofFloat(0f, 1f);
        va.setDuration(320);
        va.setInterpolator(iv);
        va.addUpdateListener(new android.animation.ValueAnimator.AnimatorUpdateListener() {
            @Override public void onAnimationUpdate(android.animation.ValueAnimator an) {
                float t = ((Float) an.getAnimatedValue()).floatValue();
                float sc = s0 + (1f - s0) * t;
                video.setTransientTransform(sc, tx0 * (1f - t), ty0 * (1f - t));
                for (int i = 0; i < orientFade.size(); i++) { try { orientFade.get(i).setAlpha(t); } catch (Throwable ignored) {} }
            }
        });
        va.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator an) {
                if (orientAnim != an) return;
                orientAnim = null;
                if (video != null) video.clearTransientTransform();
                restoreOrientChrome();
            }
            @Override public void onAnimationCancel(android.animation.Animator an) {
                if (orientAnim != an) return;
                orientAnim = null;
                if (video != null) video.clearTransientTransform();
                restoreOrientChrome();
            }
        });
        orientAnim = va;
        va.start();
        try { com.sanhe.sv.diag.Diag.dlog("app", "orient", "transition " + (wasLand ? "land" : "port") + "->" + (nowLand ? "land" : "port")
                + " s0=" + String.format(java.util.Locale.US, "%.3f", s0) + " tx=" + Math.round(tx0) + " ty=" + Math.round(ty0)
                + " oldPic=" + Math.round(op.width()) + "x" + Math.round(op.height()) + " newPic=" + Math.round(np.width()) + "x" + Math.round(np.height())
                + " chrome=" + orientFade.size()); } catch (Throwable ignored) {}
    }

    // ---------------- playback progress ----------------
    /** Called from the player about every 200 ms. */
    /** v3.7: the bar starts at the avatar's left edge and ends at the right edge of the author name (v3.8 symmetric capsule). */
    private void syncProgressWidth() {
        if (progressTrack == null || authorRow == null || authorView == null) return;
        int nw = authorView.getWidth();
        if (nw <= 0) return;
        // v3.8 capsule line (symmetric): [5dp pad][avatar AVATAR_DP][7dp gap][name nw][5dp pad]
        // bar: left = 5dp (avatar left edge), right = 5 + AVATAR_DP + 7 + nw (= name right edge)
        //      → the bar clears the capsule's right rim by exactly the same 5dp as on the left
        // v4.2: the pill's ends are fully rounded (radius = half the 34dp height), so a line that reached the
        // capsule's outer edges poked out of the curve on both sides. The line is now inset BAR_INSET_DP on
        // the left AND right, i.e. it spans [inset .. capsuleWidth - inset] and stays inside the outline.
        int inset = dp(BAR_INSET_DP);
        int capsuleW = dp(ISLAND_PAD_DP * 2 + AVATAR_DP + AVATAR_GAP_DP) + nw;   // [5][avatar][7][name][5]
        int target = Math.max(0, capsuleW - 2 * inset);
        // v3.6 CRASH FIX: the bar lives inside the author capsule, which is a LINEAR layout, so its
        // LayoutParams are LinearLayout.LayoutParams — casting them to FrameLayout.LayoutParams threw
        // ClassCastException the moment the first clip started (v3.5 crash on launch).
        android.view.ViewGroup.LayoutParams lp = progressTrack.getLayoutParams();
        if (lp != null) {
            boolean ch = false;
            if (lp.width != target) { lp.width = target; ch = true; }
            if (lp instanceof LinearLayout.LayoutParams && ((LinearLayout.LayoutParams) lp).leftMargin != inset) {
                ((LinearLayout.LayoutParams) lp).leftMargin = inset; ch = true;
            }
            if (ch) progressTrack.setLayoutParams(lp);
        }
    }

    private void updateProgressUi() {
        if (progressTrack != null) progressTrack.setVisibility(GONE);
        if (landscapeNow || "xg4k".equals(platform)) updateLandBar();
        syncXgResumeBtn();
    }

    /** v4.0: hide the progress line at once (new clip bound / left the screen). */
    private void hideProgressBar() {
        progressShown = false;
        if (progressTrack == null) return;
        progressTrack.animate().cancel();
        progressTrack.setAlpha(0f);
        if (progressTrack.getVisibility() != INVISIBLE) progressTrack.setVisibility(INVISIBLE);
        // v4.2: the line's width was still the PREVIOUS clip's name width. Because the capsule wraps its
        // content, that stale width kept the pill as wide as the old (longer) name for a frame or two after
        // a swipe — showing a blank gap to the right of the new, shorter name. Collapse it while hidden;
        // syncProgressWidth() sets the right width again when the line is revealed.
        android.view.ViewGroup.LayoutParams lp = progressTrack.getLayoutParams();
        if (lp != null && lp.width != 0) { lp.width = 0; progressTrack.setLayoutParams(lp); }
        // v4.9: the fill kept the PREVIOUS clip's width (e.g. the spot a drag-to-seek left it at). When the next
        // clip faded the line in, one frame drew that old fill before the first progress tick snapped it to 0 —
        // the "flash". Collapse the fill too while hidden and lay it out again from progressPct on reveal.
        if (progressFill != null) {
            android.view.ViewGroup.LayoutParams flp = progressFill.getLayoutParams();
            if (flp != null && flp.width != 0) { flp.width = 0; progressFill.setLayoutParams(flp); }
        }
    }

    /** v4.0: show the progress line — 250 ms fade-in when a clip paints its first frame. */
    private void revealProgressBar(boolean animate) {
        // 头像下方短进度线已移除，播放进度统一走状态栏下方的 landBar
        progressShown = false;
        if (progressTrack != null) progressTrack.setVisibility(GONE);
        updateLandBar();
    }

    private void setProgress(int pct) {
        if (liveMode) return;
        // v12.5: 自动上滑用进度兜底（播完回调可能不触发）
        if (autoSwipe && !"xg4k".equals(platform) && visible && pct >= 990 && showingKey != null && !showingKey.equals(lastAutoKey) && !animating && !dragging) {
            lastAutoKey = showingKey;
            main.post(new Runnable() { @Override public void run() { if (autoSwipe && visible && !liveMode) goNext(); } });
        }
        if (pct < 0) pct = 0;
        if (pct > 1000) pct = 1000;
        progressPct = pct;
        if (landscapeNow || landBar != null) updateLandBar();
        if (progressTrack != null && progressShown && !landscapeNow) {
            syncProgressWidth();
            int trackW = progressTrack.getWidth();
            if (trackW > 0) {
                int fill = (int) (trackW * (progressPct / 1000f) + 0.5f);
                View v = progressFill;
                if (v.getLayoutParams().width != fill) {
                    v.getLayoutParams().width = fill;
                    v.requestLayout();
                }
            }
        } else if (progressFill != null && pct == 0) {
            // v4.9: hidden line + reset to 0 → drop any old fill width right away (belt and braces with hideProgressBar)
            android.view.ViewGroup.LayoutParams flp = progressFill.getLayoutParams();
            if (flp != null && flp.width != 0) { flp.width = 0; progressFill.setLayoutParams(flp); }
        }
    }

    // ---------------- v4.0: 3 s prefetch gate + 10 s load timeout ----------------

    /** Starts the 3 s countdown for the clip that just painted its first frame. */
    private void armPrefetchGate() {
        cancelPrefetchGate();
        if (prefetchGateOpen) return;
        final String key = showingKey;
        if (key == null) return;
        final Runnable r = new Runnable() { @Override public void run() {
            if (prefetchGateTask != this) return;
            prefetchGateTask = null;
            if (showingKey == null || !key.equals(showingKey) || !frameShown) return;   // swiped on / stopped: the gate stays shut
            if (!visible || userPaused || blocked()) { prefetchGateTask = this; main.postDelayed(this, 500); return; }
            prefetchGateOpen = true;
            com.sanhe.sv.diag.Diag.log("Feed", "prefetch gate open key=" + key);
            refreshPrefetch();
        }};
        prefetchGateTask = r;
        main.postDelayed(r, 200L);   // v4.7: was 3000 ms — a 3 s wait meant a quick swipe always landed on a clip that had not been prefetched yet
    }

    private void cancelPrefetchGate() {
        if (prefetchGateTask != null) {
            main.removeCallbacks(prefetchGateTask);
            prefetchGateTask = null;
        }
    }

    private void cancelLoadTimeout() {
        if (loadTimeoutTask != null) {
            main.removeCallbacks(loadTimeoutTask);
            loadTimeoutTask = null;
        }
    }

    /**
     * v4.0: 10 s after a clip started loading without a first frame -> write one error_*.txt into sherror/.
     * If the viewer is still on that clip once the file is written, a short 「加载超时」 toast follows.
     */
    private void armLoadTimeout() {
        cancelLoadTimeout();
        loadTimeoutLogged = false;
        xgTimeoutExtended = false;
        loadStartedAt = SystemClock.uptimeMillis();
        if (showingKey == null) return;
        final String key = showingKey;
        final Runnable r = new Runnable() { @Override public void run() {
            if (loadTimeoutTask != this) return;
            loadTimeoutTask = null;
            if (showingKey == null || !key.equals(showingKey) || frameShown) return;
            if (!visible || userPaused || blocked()) { loadTimeoutTask = this; main.postDelayed(this, 500); return; }
            if (loadTimeoutLogged) return;
            loadTimeoutLogged = true;
            if ("xg4k".equals(platform)) {
                // 仍在加载/缓冲且未报错时先再等 10 秒，不弹假超时；达到上限再彻底 stop 退回片库，杜绝退后台后迟播
                if (!xgTimeoutExtended && video != null && (video.isPreparing() || buffering || !video.hasPlayer())) {
                    xgTimeoutExtended = true;
                    loadTimeoutLogged = false;
                    loadTimeoutTask = this;
                    libLog("timeout extend +10s (still loading) key=" + key + " preparing=" + video.isPreparing() + " buffering=" + buffering + " url=" + libU(lastHandedUrl));
                    main.postDelayed(this, 10000L);
                    return;
                }
                libLog("load-timeout giveup -> catalog key=" + key + " lastErr=" + (lastPlayerError.isEmpty() ? "-" : lastPlayerError)
                        + " pos=" + (video != null ? video.getPositionMs() : 0) + "ms url=" + libU(lastHandedUrl));
                if (video != null) video.stop();
                returnToCatalog("该片线路加载超时，已返回片库");
                return;
            }
            final Item ce = mgr == null ? null : mgr.current();
            // v5.0: 10 秒还没出首帧 —— 不再只写日志干等：先换下一个候选线路，不行就强制刷新链接再来一次
            if (ce != null && recoverLoadTimeout(ce)) return;
            if (liveMode && ce != null) { showLiveError(key, ce); return; }   // v6.2: 直播所有档位都起不来 -> 停转圈，给原因 + 重试
            String u = urlCandidates.isEmpty() ? "" : urlCandidates.get(Math.min(Math.max(urlIdx, 0), urlCandidates.size() - 1));
            final String detail = "key=" + key
                    + "\n平台=" + (ce == null ? platform : ce.platform) + "  类型=" + (liveMode ? "直播" : "视频")
                    + "\n等待=" + (LOAD_TIMEOUT_MS / 1000) + "s（仍未出现首帧）"
                    + "\n播放地址=" + shortUrl(u)
                    + "\n已尝试档位=" + (urlIdx + 1) + "/" + Math.max(1, urlCandidates.size())
                    + "  缓存播放=" + playingCached + "  缓冲=" + buffering + "  刷新中=" + refreshing
                    + "\n最近播放器错误=" + (lastPlayerError.isEmpty() ? "(无)" : lastPlayerError)
                    + "\n本次加载已等=" + (SystemClock.uptimeMillis() - loadStartedAt) + "ms";
            new Thread(new Runnable() { @Override public void run() {
                final String path = com.sanhe.sv.diag.Diag.loadTimeout(detail);
                main.post(new Runnable() { @Override public void run() {
                    if (path == null) return;
                    // only nag the viewer when they are still sitting on the same, still-not-playing clip
                    if (showingKey == null || !key.equals(showingKey) || frameShown || !visible) return;
                    toast("加载超时");
                }});
            }}, "load-timeout").start();
        }};
        loadTimeoutTask = r;
        // v5.0: 直播没首帧就主动恢复/换房，视频仍是 10s；v6.2 直播每档 4s，最多再换 2 档 -> 8~12s 内必然有结果
        long tmo = liveMode ? LIVE_LOAD_TIMEOUT_MS : LOAD_TIMEOUT_MS;
        if ("xg4k".equals(platform)) tmo = xgTimeoutExtended ? 10000L : 20000L;
        if (!liveMode && key.equals(previewInserted)) tmo = 12000L;   // v17.67: 剪贴板视频多等一会，不轻易放弃
        // v8.3: 还没缓存、远程直连、后面还有备选档位 —— 首档最多等 3.5 s（实测有 720p 网关档直接空转 10 s），
        // 由 recoverLoadTimeout 立刻换下一档；最后一档仍按 10 s 走原来的超时流程。
        if (!liveMode && !key.equals(previewInserted) && !playingCached && urlIdx + 1 < urlCandidates.size()) tmo = FAST_TIER_TIMEOUT_MS;
        if ("eikus".equals(platform)) tmo = 12000L;
        main.postDelayed(r, tmo);
    }

    /** v6.2: 直播起不来 —— 停掉转圈，写出具体中文原因 + 「重试」按钮（上滑仍可换下一间）。 */
    private void showLiveError(final String key, final Item ce) {
        if (showingKey == null || !key.equals(showingKey) || frameShown) return;
        String why = lastPlayerError == null ? "" : lastPlayerError.trim();
        if (why.isEmpty()) why = "播放器 8 秒内没有出画面（线路可能被限制、需要登录或格式不支持）";
        liveFailKey = key;
        liveFailMsg = why;
        try {
            com.sanhe.sv.diag.Diag.dlog("live", "fail", "key=" + key + " room=" + (ce == null ? "-" : ce.id) + " why=" + why
                    + " tried=" + (urlIdx + 1) + "/" + urlCandidates.size() + " q=" + (ce == null || ce.quality == null ? "-" : ce.quality)
                    + " url=" + shortUrl(lastHandedUrl));
            com.sanhe.sv.diag.Diag.error("live", "live room failed: " + why + " | " + (ce == null ? "-" : ce.id) + " tried=" + (urlIdx + 1) + "/" + urlCandidates.size());
        } catch (Throwable ignored) {}
        cancelWatchdog();
        cancelLoadTimeout();
        try { video.pause(); } catch (Throwable ignored) {}
        frameShown = false; buffering = false;
        updateLoadingBadge();
        stateBox.setVisibility(VISIBLE);
        stateText.setText("直播加载失败\n" + why + "\n点下方「重试」，或上滑换下一间");
        reloginBtn.setText("重试");
        reloginBtn.setVisibility(VISIBLE);
        long now = SystemClock.uptimeMillis();
        try { com.sanhe.sv.diag.Diag.dlog("live", "fail", "elapsedSinceLoadStart=" + (now - loadStartedAt) + "ms"); } catch (Throwable ignored) {}
    }

    /** v6.2: 点「重试」—— 同一间房重新绑定、重新起播（清掉失败标记与黑名单）。 */
    private void retryLive() {
        if (!liveMode || mgr == null) return;
        Item cur = mgr.current();
        if (cur == null) return;
        try { com.sanhe.sv.diag.Diag.dlog("live", "retry", "user retry key=" + cur.key() + " id=" + cur.id); } catch (Throwable ignored) {}
        liveFailKey = null; liveFailMsg = "";
        liveTries = 0;
        stateBox.setVisibility(GONE);
        reloginBtn.setVisibility(GONE);
        badKeys.remove(cur.key());
        urlRetries.remove(cur.key());
        try { com.sanhe.sv.net.MediaUrls.clearDirect(cur); } catch (Throwable ignored) {}
        showingKey = null;                 // force a full re-bind of the same room
        frameShown = false; videoError = false; buffering = false;
        render();
    }

    /** v5.0: 加载超时的主动恢复 —— 下一个候选线路 → 强制刷新链接；都没得试返回 false（走原来的超时提示）。 */
    private boolean recoverLoadTimeout(Item ce) {
        if (ce == null) return false;
        String key = showingKey;
        if (key == null) return false;
        if (liveMode) {
            // v6.2: 直播最多再换 2 档（每档 4s）；还不行就交给 showLiveError 明确报原因，不再无限转圈
            if (urlIdx + 1 < urlCandidates.size() && liveTries < 3) {
                liveTries++;
                urlIdx++;
                try { com.sanhe.sv.diag.Diag.dlog("live", "retry", "timeout -> next tier " + urlIdx + "/" + urlCandidates.size() + " key=" + key + " " + shortUrl(urlCandidates.get(urlIdx))); } catch (Throwable ignored) {}
                startUrl(urlCandidates.get(urlIdx));
                armLoadTimeout();
                return true;
            }
            return false;
        }
        if (urlIdx + 1 < urlCandidates.size()) {
            urlIdx++;
            tierTimeouts++;   // v8.3: 给 SLOW 日志留原因
            com.sanhe.sv.diag.Diag.log("Feed", "load-timeout -> next candidate " + urlIdx + "/" + urlCandidates.size() + " " + shortUrl(urlCandidates.get(urlIdx)));
            startUrl(urlCandidates.get(urlIdx));
            armLoadTimeout();
            return true;
        }
        if (liveMode) return false;
        Integer used = urlRetries.get(key);
        if (used != null && used >= MAX_URL_RETRIES) return false;
        com.sanhe.sv.diag.Diag.log("Feed", "load-timeout -> refresh link " + ce.platform + ":" + ce.id);
        MediaUrls.clearDirect(ce);
        return tryRefresh(key);
    }

    // ---------------- lifecycle ----------------
    public void onShow() {
        if (isXgCatalogShowing()) {
            visible = true; userPaused = true; mobileBlocked = false; pausedByGate = false;
            try { video.pause(); } catch (Throwable ignored) {}
            if (xgCatalog != null) { xgCatalog.setVisibility(VISIBLE); xgCatalog.bringToFront(); xgCatalog.onPageShown(); }
            updateXgUi(); updateLoadingBadge(); updatePauseUi(); notifyOrientation();
            return;
        }
        // v6.3: a manual pause survives a trip to another page / the background (it used to be silently forgotten)
        boolean keepPaused = bgUserPaused && mgr != null && mgr.current() != null && showingKey != null;
        visible = true;
        if (!keepPaused) { userPaused = false; setPausedUi(false); }
        // v5.0: a 是 given on mobile data keeps this page quiet for the whole mobile session (only Wi-Fi → mobile resets it)
        mobileBlocked = false; pausedByGate = false;   // mobileHoldAtStart stays: a clip held before its source still has no source
        com.sanhe.sv.diag.Diag.boot("onShow " + platform);
        boolean mobileNoConsent = NetState.isMobile(getContext()) && !mobileOk;
        try { com.sanhe.sv.diag.Diag.dlog(platform, "net", "onShow bgWasPlaying=" + bgWasPlaying + " mobile=" + NetState.isMobile(getContext())
                + " mobileOk=" + mobileOk + " cur=" + (mgr != null && mgr.current() != null) + " frameShown=" + frameShown + " live=" + liveMode); } catch (Throwable ignored) {}
        boolean deferFeed = mobileNoConsent && mgr.current() == null;
        if ("xhs".equals(platform) && !profileMode) {
            // v16.7: 小红书源只解析剪贴板链接，不加载视频流
            mgr.error = "复制小红书分享链接后回到这里自动解析播放";
        } else if (!mobileNoConsent) {
            setFeedHold(false);
            if (!"xg4k".equals(platform)) mgr.start();
            if (!profileMode && !"xg4k".equals(platform)) mgr.pruneWatchedAhead(store);
            mgr.ensurePrefetch();     // seeded replay (from 「我的」) has no batch yet: line up the next 3 right away
        }
        // v4.8: back from 我的 → Cookie → 小红书 登录 with a fresh cookie: drop the old error and ask again
        // v6.2: 同样适用于微博 / X —— 从登录页回来发现 Cookie 变了就自动重试
        if (("xhs".equals(platform) || "wb".equals(platform) || "x".equals(platform)) && !profileMode && mgr.error != null && !mgr.loading) {
            String ck = com.sanhe.sv.auth.Cookies.header(platform);
            if (!ck.equals(xhsLastCookie)) { xhsLastCookie = ck; mgr.retry(); }
        }
        render();
        Item c = mgr.current();
        if (c != null) {
            likeIcon.setActive(store.isLiked(c.key()));
            dislikeIcon.setActive(store.isDisliked(c.key()));
        }
        watchNetwork(true);
        if (deferFeed) {
            // cold start on mobile data: hold the feed itself and ask before anything is requested
            mobileHoldAtStart = true; mobileBlocked = true; pausedByGate = true; userPaused = true;
            setFeedHold(true);
            render();
            updateLoadingBadge();
            askMobile();
        } else {
            onNetworkGate();
            // v5.2: coming back from the background on Wi-Fi (or on mobile data already agreed to) — the page was
            // only frozen by onHide(), so continue the SAME clip from where it stopped (never restart / skip).
            if (false && bgWasPlaying && visible) {   // v16.16: 后台回来不自动播放，点击再播
                try { com.sanhe.sv.diag.Diag.dlog("play", "onShow resume", platform + " key=" + showingKey + " at=" + lastPosMs + "ms playing=" + video.isPlaying()
                        + " hasPlayer=" + video.hasPlayer() + " prepared=" + video.isPrepared() + " loading=" + video.isPreparing() + " surface=" + video.hasSurface()
                        + " wantPlay=" + video.wantsPlay() + " startPos=" + video.startPositionMs() + " live=" + liveMode); } catch (Throwable ignored) {}
                swipeAt = 0;        // v8.3: 从后台回来接着播不算「上滑起播」（原来会记出 62 万 ms 的假慢日志）
                video.play();
                armResumeCheck();   // v6.3: verify it really started; rebuild the player at the saved position if it did not
            } else if (bgWasPlaying) { userPaused = true; setPausedUi(true); try { video.pause(); } catch (Throwable ignored) {}
                try { com.sanhe.sv.diag.Diag.dlog("play", "onShow skip", platform + " needConsent=" + needMobileConsent() + " blocked=" + blocked() + " userPaused=" + userPaused); } catch (Throwable ignored) {}
            }
        }
        bgWasPlaying = false;
        bgUserPaused = false;
        // v4.2: if the clip failed while this tab was in the background (no error report is written then),
        // retry the link / glide on to the next one right away instead of showing a dead frame for 20 s.
        if (!frameShown && videoError && showingKey != null && !refreshing && !mgr.loading) onClipUnplayable(showingKey);
        if (!frameShown && watchdog == null && showingKey != null) { watchdogDeadline = SystemClock.uptimeMillis() + (liveMode ? LIVE_WATCHDOG_MS : WATCHDOG_MS); scheduleWatchdog(); }
        notifyOrientation();
        updateReflection(landscapeNow);
    }

    /** v3.2: re-push spinner / pause state to the host (called after a tab switch and by the host's safety tick). */
    public void syncHostIndicators() {
        updateXgUi();
        if (!visible) return;
        updateLoadingBadge();
        updatePauseUi();
    }

    /** v3.4 splash: true once the first clip is on screen, or the feed failed / ran out (nothing more to wait for). */
    public boolean isFirstScreenReady() {
        if ("xg4k".equals(platform)) return true;
        if (mgr == null) return false;
        if (NetState.isMobile(getContext()) && !mobileOk) return true;   // v5.0: the cellular question is on screen — leave the launch screen
        return (mgr.current() != null && (frameShown || videoError)) || mgr.error != null || mgr.ended;
    }

    /** v3.4 splash: error text of the first load ("" when there is none). */
    public String firstScreenError() {
        return mgr == null || mgr.error == null ? "" : mgr.error;
    }

    /** v3.4 splash: 重试 button -> ask the feed for another batch. */
    /** v12.1: 微博切分类：换容器、清网页缓存队列、清空重拉。 */
    public void setKsCategory(String kw) {
        com.sanhe.sv.net.KsApi.category = kw;
        video.pause(); showingKey = null; frameShown = false; buffering = false; videoError = false;
        if (videoMgr != null) videoMgr.reset();
        render();
    }

    public void setBiliCategory(int rid) {
        com.sanhe.sv.net.BiliApi.categoryRid = rid;
        video.pause(); showingKey = null; frameShown = false; buffering = false; videoError = false;
        if (videoMgr != null) videoMgr.reset();
        render();
    }

    public void setDouyinCategory(String kw) {
        com.sanhe.sv.net.DouyinApi.category = kw;
        video.pause();
        showingKey = null; frameShown = false; buffering = false; videoError = false;
        if (videoMgr != null) videoMgr.reset();
        render();
    }

    public void setWeiboCategory(String gid) {
        com.sanhe.sv.net.WeiboApi.container = gid;
        com.sanhe.sv.net.WeiboWebFeed.reset();
        video.pause();
        showingKey = null; frameShown = false; buffering = false; videoError = false;
        if (videoMgr != null) videoMgr.reset();
        render();
    }

    private void retryFeed() {
        if (mgr == null) return;
        if ("xg4k".equals(platform) && mgr.ended) mgr.reset();   // v17.791: 星光片池小，到底后重置 seen 重洗一轮
        else mgr.retry();
    }

    public void retryFirstScreen() {
        if (mgr != null && (mgr.error != null || mgr.ended)) retryFeed();
    }

    /** v3.2: true when the 抖音 tab is currently showing the live-room feed. */
    public boolean isLiveMode() { return liveMode; }

    /** v3.2: 看直播 <-> 看视频. Swaps the 抖音 tab's queue between the video feed and the live-room feed. */
    private void toggleAutoSwipe() {
        autoSwipe = !autoSwipe;
        getContext().getSharedPreferences("ui", Context.MODE_PRIVATE).edit().putBoolean("auto_swipe", autoSwipe).apply();
        if (autoIcon != null) autoIcon.setActive(autoSwipe);
        video.setLooping(!liveMode && (!autoSwipe || "xg4k".equals(platform) || "eikus".equals(platform)));
    }

    private boolean uiHidden = false;
    public void setUiHidden(boolean hide) {
        uiHidden = hide;
        View[] vs = new View[]{leftBar, likeBar, fixedBar, authorRow, titleView, rotateBtn, rightFrame, peekAuthorRow, peekTitle, peekLikeBar};
        for (View v : vs) {
            if (v == null) continue;
            v.animate().cancel();
            if (hide) {
                final View fv = v;
                v.animate().alpha(0f).setDuration(350L).withEndAction(new Runnable() {
                    @Override public void run() { if (uiHidden) fv.setVisibility(GONE); }
                }).start();
            } else {
                v.setVisibility(VISIBLE);
                v.animate().alpha(1f).setDuration(350L).start();
            }
        }
    }
    private void toggleLive() {
        try { com.sanhe.sv.diag.Diag.log("Live", "toggle platform=" + platform + " liveMode=" + liveMode + " mgrNull=" + (liveMgr == null) + " anim=" + animating + " drag=" + dragging); } catch (Throwable ignored) {}
        if (liveMgr == null || animating || dragging) return;
        setLiveMode(!liveMode);
    }

    private void setLiveMode(boolean on) {
        if (liveMgr == null || on == liveMode) return;
        // leaving: silence the old queue's playback state so nothing from it leaks into the new one
        video.pause();
        cancelWatchdog();
        liveMode = on;
        mgr = on ? liveMgr : videoMgr;
        applyLiveChrome();
        showingKey = null;
        pendingAdvance = false;
        userPaused = false;
        mobileBlocked = false; mobileHoldAtStart = false; pausedByGate = false;   // v5.0: consent is per mobile session, not per mode
        frameShown = false; buffering = false; videoError = false; progressPct = 0;
        prefetchGateOpen = false; cancelPrefetchGate(); cancelLoadTimeout(); hideProgressBar();   // v4.0
        if (liveIcon != null) liveIcon.setType(on ? IconView.VIDEO : IconView.LIVE);
        if (liveLabel != null) liveLabel.setText(on ? "看视频" : "看直播");
        if (liveCell != null) liveCell.setContentDescription(on ? "看视频" : "看直播");
        if (liveMode) dismissMobileDialog();
        dismissQualityMenu();
        render();
        if (visible) {
            mgr.start();
            if (mgr.current() == null) mgr.demandMore();   // v12.9: 直播手动队列进门就拉，不再一直加载中
            Item c = mgr.current();
            if (c != null) {
                likeIcon.setActive(store.isLiked(c.key()));
                dislikeIcon.setActive(store.isDisliked(c.key()));
            }
            refreshPrefetch();
        }
        notifyOrientation();
        updateLoadingBadge();
    }

    /** Live-room chrome: no comment / download cells, no progress bar, no prefetch. */
    private void applyLiveChrome() {
        if (autoCell != null) autoCell.setVisibility((liveMode || "xg4k".equals(platform)) ? GONE : VISIBLE);
        syncXgEpButton();
        if (commentCellL != null) commentCellL.setVisibility(liveMode ? GONE : VISIBLE);
        if (downloadCellL != null) downloadCellL.setVisibility(liveMode ? GONE : VISIBLE);
        updateProgressUi();
        applyLayout();
    }

    // ---- v6.3: resume watchdog — after returning to the foreground make sure the SAME clip really plays ----
    private final Runnable resumeCheck = new Runnable() { @Override public void run() {
        if (!resumePending) return;
        if (!visible || userPaused || blocked() || mgr == null || mgr.current() == null) {
            try { com.sanhe.sv.diag.Diag.dlog("play", "resumeCheck stop", platform + " visible=" + visible + " userPaused=" + userPaused + " blocked=" + blocked()); } catch (Throwable ignored) {}
            resumePending = false; return;
        }
        if (video.isPlaying()) {
            try { com.sanhe.sv.diag.Diag.dlog("play", "resumeCheck ok", platform + " playing=true tries=" + resumeTries + " at=" + lastPosMs + "ms"); } catch (Throwable ignored) {}
            resumePending = false; return;
        }
        if (videoError) {
            try { com.sanhe.sv.diag.Diag.dlog("play", "resumeCheck stop", platform + " videoError=true (error path takes over)"); } catch (Throwable ignored) {}
            resumePending = false; return;
        }
        boolean did = video.recover();
        try { com.sanhe.sv.diag.Diag.dlog("play", "resumeCheck try=" + resumeTries, platform + " did=" + did + " playing=" + video.isPlaying()
                + " hasPlayer=" + video.hasPlayer() + " prepared=" + video.isPrepared() + " loading=" + video.isPreparing() + " surface=" + video.hasSurface()
                + " startPos=" + video.startPositionMs()); } catch (Throwable ignored) {}
        resumeTries++;
        if (resumeTries < 5) main.postDelayed(this, did ? 700L : 500L);
        else resumePending = false;
    }};

    private void armResumeCheck() {
        resumePending = true; resumeTries = 0;
        main.removeCallbacks(resumeCheck);
        main.postDelayed(resumeCheck, 450L);
    }

    public void onHide() {
        boolean was = visible;
        main.removeCallbacks(resumeCheck); resumePending = false;
        // v5.2: remember whether the clip was running so onShow() can continue it (Wi-Fi / already-agreed mobile data)
        // v6.3: a clip that was still loading (no frame yet, no error) also counts -> returning must continue it
        boolean clipBound = showingKey != null && mgr != null && mgr.current() != null && showingKey.equals(mgr.current().key()) && !videoError;
        // v6.8: only a page that was actually ON SCREEN may re-save / clear the resume flags.  MainActivity.onPause()
        // calls onHide() on EVERY page, so the hidden 小抖 page used to overwrite the bgWasPlaying=true remembered
        // when the user switched to 小红书 (with visible=false), and switching back then did not resume playback.
        if (was) {
            bgUserPaused = userPaused;
            bgWasPlaying = !userPaused && !blocked() && mgr != null && mgr.current() != null && (video.isPlaying() || frameShown || clipBound);
        }
        try { com.sanhe.sv.diag.Diag.dlog("play", "onHide", platform + " was=" + was + " bgWasPlaying=" + bgWasPlaying + " key=" + showingKey + " at=" + lastPosMs
                + "ms playing=" + video.isPlaying() + " frame=" + frameShown + " bound=" + clipBound + " paused=" + userPaused + " live=" + liveMode); } catch (Throwable ignored) {}
        visible = false;
        menuPausedByUs = false;   // v8.5: 离开页面后不再替旧页面记着面板暂停
        playBadgeShown = false;   // v8.5: 离页立刻收起暂停徽标（回来时若仍是暂停态会重新播入场动效）
        hidePlayBadgeNow();
        if (manualLand) { manualLand = false; syncRotateLabel(); }
        notifyOrientation();   // v8.1: leaving the tab/page -> back to upright
        mobileBlocked = false; pausedByGate = false;   // v5.0: mobileOk survives a tab switch / trip to the background
        // v3.2: only a page that was actually on screen may clear the host's indicators — otherwise
        // hiding tab B after showing tab A wiped A's loading spinner (black first screen, no spinner).
        if (was && host != null) { host.onLoadingState(false); host.onPausedState(false); }
        clearHintState();
        video.pause();
        main.removeCallbacks(reflTick); reflRunning = false;   // v5.0: no captures while the tab is hidden
        watchNetwork(false);
        dismissMobileDialog();
        dismissQualityMenu();
        cancelReadyRace();
        // v2.5: keep the prefetch window (current + next two) when leaving the tab so returning is instant;
        // mobile-data "否" and real teardown still stop and clean it up.
    }

    public void destroy() {
        cancelWatchdog();
        cancelLoadTimeout();
        cancelPrefetchGate();
        watchNetwork(false);
        dismissMobileDialog();
        dismissQualityMenu();
        if (prefetcher != null) prefetcher.clearAll();
        main.removeCallbacks(reflTick); reflRunning = false;
        if (refl != null) refl.setAllowed(false);
        video.destroy();
    }

    // ---------------- cellular-data guard (v4.9: confirm every playback on mobile data) ----------------
    private boolean splashHold = false;   // v17.73: 启动页显示期间只预加载不播放
    public void setSplashHold(boolean hold) {
        splashHold = hold;
        video.setLaunchHold(hold);
        if (hold) video.pause();
        else if (visible && !userPaused && !blocked() && mgr != null && mgr.current() != null) video.play();
    }
    private boolean blocked() { return mobileBlocked || mobileAsking || splashHold; }

    /** True while this device is on cellular data and the viewer has not tapped 是 in this mobile session. */
    private boolean needMobileConsent() { return false; }   // 移动网络询问弹窗已移除，Wi-Fi 与流量直接播放

    private void watchNetwork(boolean on) {
        if (on == netWatching) return;
        try {
            ConnectivityManager cm = (ConnectivityManager) getContext().getApplicationContext()
                    .getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            if (on) {
                lastMobile = NetState.isMobile(getContext());
                netCb = new ConnectivityManager.NetworkCallback() {
                    @Override public void onAvailable(Network n) { onNetChanged(); }
                    @Override public void onCapabilitiesChanged(Network n, android.net.NetworkCapabilities c) { onNetChanged(); }
                    @Override public void onLost(Network n) { onNetChanged(); }
                };
                cm.registerDefaultNetworkCallback(netCb);
                netWatching = true;
            } else if (netCb != null) {
                cm.unregisterNetworkCallback(netCb);
                netWatching = false;
                netCb = null;
            }
        } catch (Throwable ignored) {}
    }

    private void onNetChanged() {
        post(new Runnable() { @Override public void run() {
            if (!visible) return;
            boolean m = NetState.isMobile(getContext());
            if (m && !lastMobile) mobileOk = false;    // just moved from Wi-Fi onto mobile data: ask again
            lastMobile = m;
            onNetworkGate();
        }});
    }

    /** Keeps the feed / prefetch on hold while the cellular gate is shut. */
    private void setFeedHold(boolean hold) {
        if (mgr != null) mgr.hold = hold;
        if (liveMgr != null) liveMgr.hold = hold;
    }

    /** Decides what to do given the current connection: play, ask, block, or (back on Wi-Fi) release. */
    private void onNetworkGate() {
        if (!visible) return;
        mobileBlocked = false; mobileAsking = false; pausedByGate = false; mobileHoldAtStart = false; mobileOk = true;
        if (mgr != null) mgr.hold = false;
        setFeedHold(false);
        boolean mobile = false;
        lastMobile = mobile;
        if (!mobile) {
            boolean heldStart = mobileHoldAtStart;
            boolean was = mobileBlocked || mobileAsking || pausedByGate;
            boolean resume = pausedByGate;
            dismissMobileDialog();
            mobileBlocked = false; mobileHoldAtStart = false; pausedByGate = false; mobileOk = false;
            setFeedHold(false);
            if (was) {
                userPaused = false;
                Item it = mgr.current();
                if (heldStart) { if (it != null) bind(it); }
                else if (resume && it != null && visible) resumeFromPause();
            }
            refreshPrefetch();
            return;
        }
        if (mobileAsking || mobileBlocked) return;      // dialog open / already declined: stay put until the viewer taps
        if (mobileOk) {
            if (!userPaused && mgr.current() != null) video.play();
            refreshPrefetch();
            return;
        }
        Item cur = mgr.current();
        if (cur == null) return;
        if (userPaused) return;                         // paused on purpose: do not nag until they press play
        holdForMobile();
    }

    /** v4.9: consent missing while on cellular data — hold everything and ask; nothing is loaded or started. */
    private void holdForMobile() {
        boolean atStart = mobileHoldAtStart;
        try { com.sanhe.sv.diag.Diag.dlog(platform, "net", "holdForMobile atStart=" + atStart + " key=" + showingKey + " at=" + lastPosMs + "ms -> ask 目前是移动网络是否继续播放"); } catch (Throwable ignored) {}
        mobileBlocked = true;
        pausedByGate = true;
        userPaused = true;
        frameShown = false; buffering = false; videoError = false;
        cancelLoadTimeout(); cancelWatchdog(); cancelPrefetchGate();
        hideProgressBar();
        if (atStart) {
            video.stop();                       // never handed a source: no request, no parse, no decode, no sound
            frameMask.setVisibility(VISIBLE);   // cover + play badge show instead
        } else {
            video.pause();                      // mid-clip: freeze on the current frame
        }
        moreText.setVisibility(GONE);
        if (prefetcher != null) { Item c = mgr.current(); if (c != null) prefetcher.stop(c); else prefetcher.setWindow(null, null); }
        setFeedHold(true);
        updateLoadingBadge();
        updatePauseUi();
        askMobile();
    }

    private void askMobile() {
        if (mobileAsking) return;
        if (!visible) return;
        if (getContext() instanceof Activity && ((Activity) getContext()).isFinishing()) return;
        mobileAsking = true;
        pausedByGate = true;
        userPaused = true;
        if (mobileHoldAtStart) video.stop(); else video.pause();   // v5.0: nothing plays behind the question
        if (mgr != null) mgr.hold = true;                          // v5.0: no feed / prefetch while the question is open
        prefetchGateOpen = false;
        if (prefetcher != null) { Item c = mgr.current(); if (c != null) prefetcher.stop(c); }
        updateLoadingBadge();
        updatePauseUi();
        try {
            mobileDialog = new AlertDialog.Builder(getContext())
                    .setMessage("目前是移动网络是否继续播放")
                    .setCancelable(true)                           // v5.0: 返回键 / 点外部 = 没同意
                    .setPositiveButton("是", new DialogInterface.OnClickListener() { @Override public void onClick(DialogInterface di, int w) {
                        if (!mobileAsking) return;
                        mobileAsking = false;
                        mobileDialog = null;
                        main.removeCallbacks(mobileAskTimeout);
                        grantMobile();
                    }})
                    .setNegativeButton("否", new DialogInterface.OnClickListener() { @Override public void onClick(DialogInterface di, int w) {
                        if (!mobileAsking) return;
                        mobileAsking = false;
                        mobileDialog = null;
                        main.removeCallbacks(mobileAskTimeout);
                        denyMobile();
                    }})
                    .create();
            mobileDialog.setOnCancelListener(new DialogInterface.OnCancelListener() { @Override public void onCancel(DialogInterface di) {
                if (mobileAsking) { mobileAsking = false; mobileDialog = null; main.removeCallbacks(mobileAskTimeout); denyMobile(); }
            }});
            mobileDialog.setOnDismissListener(new DialogInterface.OnDismissListener() { @Override public void onDismiss(DialogInterface di) {
                if (mobileAsking) { mobileAsking = false; mobileDialog = null; main.removeCallbacks(mobileAskTimeout); denyMobile(); }
            }});
            mobileDialog.show();
            main.removeCallbacks(mobileAskTimeout);
            main.postDelayed(mobileAskTimeout, MOBILE_ASK_TIMEOUT_MS);   // v5.0: no answer in 15 s = not agreed
        } catch (Throwable t) {
            mobileAsking = false;
            mobileDialog = null;
            mobileBlocked = true;
            if (mgr != null) mgr.hold = true;
            updateLoadingBadge();
        }
    }

    /** 「是」: consent for the whole mobile session — from here on this page plays and prefetches without asking again. */
    private void grantMobile() {
        mobileOk = true; mobileBlocked = false; pausedByGate = false;
        Item it = mgr.current();
        try { com.sanhe.sv.diag.Diag.dlog(platform, "net", "mobile answer=YES atStart=" + mobileHoldAtStart + " cur=" + (it != null) + " visible=" + visible); } catch (Throwable ignored) {}
        if (!visible) return;
        setFeedHold(false);
        if (it == null) {
            // first launch on mobile data: the feed itself was held back until this 是
            userPaused = false;
            mgr.start();
            mgr.ensurePrefetch();
            render();
            refreshPrefetch();
            return;
        }
        userPaused = false;
        if (mobileHoldAtStart) { mobileHoldAtStart = false; bind(it); }
        else resumeFromPause();
        refreshPrefetch();
    }

    /** 「否」/ no answer: stay paused on the current frame (or cover), no loading, no prefetch, no sound. */
    private void denyMobile() {
        try { com.sanhe.sv.diag.Diag.dlog(platform, "net", "mobile answer=NO/timeout atStart=" + mobileHoldAtStart + " key=" + showingKey); } catch (Throwable ignored) {}
        mobileOk = false;
        mobileBlocked = true;
        pausedByGate = true;
        userPaused = true;
        setFeedHold(true);
        if (mgr.current() != null && !mobileHoldAtStart) video.pause();
        moreText.setVisibility(GONE);
        if (prefetcher != null) { Item c = mgr.current(); if (c != null) prefetcher.stop(c); }
        updateLoadingBadge();
        updatePauseUi();
        refreshMoreText();
    }

    private void dismissMobileDialog() {
        if (mobileDialog != null) {
            try { mobileDialog.dismiss(); } catch (Throwable ignored) {}
            mobileDialog = null;
        }
        main.removeCallbacks(mobileAskTimeout);
        mobileAsking = false;
    }

    /**
     * Prefetch window (v2.2): keep the current clip + the next two on disk.
     * Missing ones are downloaded in the background (next first, then next-next);
     * anything the viewer already swiped past is removed immediately.
     */
    private long lastLoudWarmAt = 0L;

    /**
     * v7.6: 响度预分析。给「下 1~2 条」提前算增益：已预取到本地就解本地文件（几十~几百毫秒），
     * 否则用播放地址在后台算；刷到那条时 onPrepared 直接命中缓存，第一帧就是归一后的音量。
     * 只做后台 CPU/网络小事，任何失败都不影响播放；移动网络/待确认时不预取（与 Prefetcher 一致）。
     */
    // ---------------- v8.0: 6 条并行预加载 + 最先 ready 的就先播 ----------------

    /** 不再自动跳到后面已缓存的条目：滑到哪条就播哪条，避免 race 120ms 后再 render 一次造成二次切条和卡顿。 */
    private void startReadyRace(final Item cur) {
        cancelReadyRace();
        if (cur == null || !visible || liveMode || profileMode || prefetcher == null) return;
        if (mobileBlocked || mobileAsking || needMobileConsent()) return;
        prefetchGateOpen = true;
        refreshPrefetch();
    }

    private void cancelReadyRace() {
        raceActive = false;
        if (raceTick != null) { main.removeCallbacks(raceTick); raceTick = null; }
    }

    private void warmLoudAhead() {
        if (liveMode || mgr == null || prefetcher == null) return;
        try {
            if (mobileBlocked || mobileAsking || needMobileConsent()) return;
            int idx = mgr.index;
            // 响度预热只读本地已下载文件；不再为后续 8 条远程视频同时开 MediaExtractor 抢网络。
            for (int i = idx + 1; i <= idx + 3 && i < mgr.items.size(); i++) {
                Item it = mgr.items.get(i);
                if (it == null || it.playUrl == null || it.playUrl.isEmpty()) continue;
                String key = it.key();
                if (com.sanhe.sv.media.LoudnessProbe.cacheGet(key) != null) continue;
                File f = prefetcher.completed(it);
                if (f == null || !f.exists() || f.length() <= 0) continue;
                com.sanhe.sv.media.LoudnessProbe.warmUp(getContext(), key, "file://" + f.getAbsolutePath(), null);
            }
        } catch (Throwable ignored) {}
    }

    /**
     * v8.2: 下一条若已完整预取到本地，就让播放器提前把它 prepare 好（预热）；滑过去时直接接管开播，
     * 不再走 setDataSource/prepareAsync 的等待。没完成/不适用时清掉预热。
     */
    private void prewarmNext() {
        if (video == null) return;
        if (!visible || liveMode || profileMode || mgr == null || prefetcher == null) { video.prewarm(null); return; }
        if (mobileBlocked || mobileAsking || needMobileConsent()) { video.prewarm(null); return; }
        int i = mgr.index + 1;
        if (i >= mgr.items.size()) { video.prewarm(null); return; }
        Item nx = mgr.items.get(i);
        if (nx == null) { video.prewarm(null); return; }
        File f = prefetcher.completed(nx);
        if (f != null && f.exists() && f.length() > 0) {
            video.prewarm("file://" + f.getAbsolutePath());
            return;
        }
        // 下一条已有一截本地数据时，也用同一条本地回环流提前 prepare；不新开额外远程连接。
        String partial = prefetcher.streamUrl(nx);
        if (partial != null) video.prewarm(partial);
        else video.prewarm(null);
    }

    private void refreshPrefetch() {
        if (prefetcher == null) return;
        if (!visible) return;
        if (liveMode) return;         // v3.2: 直播不预加载下一条（也不做整文件预下载）
        if (!prefetchGateOpen) return;   // v4.0: 3 s gate — nothing is queued before the clip has played 3 s
        Item cur = mgr.current();
        if (mobileBlocked || mobileAsking || needMobileConsent()) {
            // v4.9: mobile data without a 是 for this playback → no background downloading at all
            if (cur != null) prefetcher.stop(cur); else prefetcher.setWindow(null, null);
            return;
        }
        if (cur == null) { prefetcher.setWindow(null, null); return; }
        ArrayList<Item> ahead = new ArrayList<>();
        int idx = mgr.index;
        for (int i = idx + 1; i <= idx + Prefetcher.aheadNow() && i < mgr.items.size(); i++) ahead.add(mgr.items.get(i));
        Item prev = (idx > 0 && idx - 1 < mgr.items.size()) ? mgr.items.get(idx - 1) : null;   // v4.7: keep the previous file for an instant swipe-back
        prefetcher.setWindow(prev, cur, ahead);
        // 提前后台解析接下来几条的抖音网关跳转 -> CDN 直链，起播时不用现场等 /aweme/v1/play/ 重定向
        try { com.sanhe.sv.net.MediaUrls.preResolveAhead(ahead); } catch (Throwable ignored) {}
        warmLoudAhead();   // v7.6: 窗口一动就顺手给后面的片子预热响度增益（有缓存/在算的会直接跳过）
        prewarmNext();     // v8.2: 下一条已落地就提前 prepare
    }

    // ---------------- FeedManager.Callback ----------------
    @Override public void onUpdate() {
        if (!visible) return;
        if (pendingAdvance && !dragging && !animating) {
            if (mgr.hasNext()) {
                pendingAdvance = false;
                preparePeek(true);
                content.setTranslationY(0);
                peekLayer.setTranslationY(getHeight());
                animateCommit(-1);
                return;
            }
            if (mgr.error != null) { pendingAdvance = false; toast(mgr.error); }
            else if (mgr.ended) { pendingAdvance = false; }
        }
        render();
        refreshPrefetch();
    }

    private void render() {
        if (isXgCatalogShowing()) { updateXgUi(); return; }
        Item it = mgr.current();
        if (it == null) {
            showingKey = null;
            frameShown = false; buffering = false;
            progressPct = 0;
            clearHintState();                       // v4.4: no stale 2.5x / seek caption
            cancelLoadTimeout();
            cancelPrefetchGate();
            hideProgressBar();
            updateProgressUi();
            updatePauseUi();
            video.stop();
            video.resetZoom();
            video.setStartPositionMs(0);              // v4.7: no leftover seek position
            videoError = false;
            frameMask.setVisibility(VISIBLE);
            cover.animate().cancel(); cover.setAlpha(1f); cover.setVisibility(VISIBLE); cover.setImageDrawable(null);
            likeIcon.setActive(false);
            refreshCounts(null);
            peekLikeBar.setVisibility(INVISIBLE);
            moreText.setVisibility(GONE);
            updateZoomUi();
            if (mgr.error != null) {
                stateBox.setVisibility(VISIBLE);
                showLoginErrorUi();   // v6.1: 风控 300011 -> 「换账号登录」；其它需登录 -> 「重新登录」
            } else if ((mobileBlocked || mobileAsking) && NetState.isMobile(getContext())) {
                stateBox.setVisibility(VISIBLE);
                stateText.setText("移动网络下未播放\n点这里继续");   // v4.9: tap → ask again
                reloginBtn.setVisibility(GONE);
            } else if (mgr.ended) {
                stateBox.setVisibility(VISIBLE);
                stateText.setText(liveMode ? "暂时没有更多直播了，点这里刷新" : "暂时没有更多视频了，点这里刷新");
                reloginBtn.setVisibility(GONE);
            } else {
                // loading the very first batch: spinner badge only, no words
                stateBox.setVisibility(GONE);
            }
            updateLoadingBadge();
            return;
        }
        stateBox.setVisibility(GONE);
        reloginBtn.setVisibility(GONE);
        if (!profileMode && !dragging && !animating && !"xg4k".equals(platform)) mgr.pruneWatchedAhead(store);   // an author's own listing stays complete
        boolean skip = badKeys.contains(it.key());
        // v2.6: swiping back down re-enters clips already shown in this tab (index <= maxIndex);
        // the watched filter only applies to clips the viewer has not reached yet.
        boolean history = mgr.index <= mgr.maxIndex;
        if (!skip && !profileMode && !history && !it.key().equals(showingKey)) {
            if (!it.key().equals(seedKey) && !"xg4k".equals(platform) && FeedManager.isWatched(store, it)) skip = true;
        }
        if (skip) {
            if (mgr.hasNext() && skipGuard++ < 12) { mgr.next(); render(); return; }
            if (mgr.manual) mgr.demandMore(); else mgr.ensurePrefetch();
            if (mgr.hasNext() && skipGuard++ < 12) { mgr.next(); render(); return; }
            if (mgr.loading) { updateLoadingBadge(); return; }
            // nothing fresh left to show: never fall back to a watched / broken clip
            showingKey = null;
            frameShown = false; buffering = false;
            progressPct = 0;
            clearHintState();                       // v4.4: no stale 2.5x / seek caption
            cancelLoadTimeout();
            cancelPrefetchGate();
            hideProgressBar();
            updateProgressUi();
            updatePauseUi();
            video.stop();
            video.resetZoom();
            video.setStartPositionMs(0);              // v4.7: no leftover seek position
            frameMask.setVisibility(VISIBLE);
            cover.animate().cancel(); cover.setAlpha(1f); cover.setVisibility(VISIBLE); cover.setImageDrawable(null);
            updateZoomUi();
            stateBox.setVisibility(VISIBLE);
            if (mgr.error != null) {
                showLoginErrorUi();
            } else {
                stateText.setText(liveMode ? "暂时没有更多直播了，点这里刷新" : "暂时没有更多视频了，点这里刷新");
                reloginBtn.setVisibility(GONE);
            }
            updateLoadingBadge();
            return;
        }
        if (!it.key().equals(showingKey)) {
            showingKey = it.key();
            skipGuard = 0;
            userPaused = false;
            // v5.0: consent is per mobile session — a new clip plays straight away after 是, and asks again after 否
            mobileBlocked = false; mobileHoldAtStart = false; pausedByGate = false;
            updatePauseUi();
            bind(it, false);   // v17.68: render 已先把 showingKey 改成新条，bind 里不能再用它判断同条
        }
        if (!"xg4k".equals(platform) && !playingCached && !frameShown) startReadyRace(it); else cancelReadyRace();
        refreshMoreText();
    }

    // ---------------- unplayable watchdog (v2.4) ----------------
    private void cancelWatchdog() {
        if (watchdog != null) {
            main.removeCallbacks(watchdog);
            watchdog = null;
        }
    }

    /** Starts the 20 s countdown for the clip that was just bound. Retries keep the same deadline. */
    private void armWatchdog() {
        cancelWatchdog();
        if (showingKey == null) return;
        long wait = liveMode ? LIVE_WATCHDOG_MS : ("xg4k".equals(platform) ? 32000L : WATCHDOG_MS);
        watchdogDeadline = SystemClock.uptimeMillis() + wait;
        scheduleWatchdog();
    }

    private void scheduleWatchdog() {
        final String key = showingKey;
        final Runnable r = new Runnable() { @Override public void run() {
            if (watchdog != this) return;
            watchdog = null;
            if (showingKey == null || !showingKey.equals(key) || frameShown) return;
            long now = SystemClock.uptimeMillis();
            if (!visible || userPaused || blocked()) {
                // time spent paused / hidden does not count
                watchdogDeadline += 700;
                watchdog = this;
                main.postDelayed(this, 700);
                return;
            }
            if (now < watchdogDeadline) {
                watchdog = this;
                main.postDelayed(this, watchdogDeadline - now);
                return;
            }
            onClipUnplayable(key);
        }};
        watchdog = r;
        main.postDelayed(r, liveMode ? LIVE_WATCHDOG_MS : WATCHDOG_MS);
    }

    // ---------------- v3.5: expired link -> fresh link, resume at the same spot ----------------

    /** Where to pick up when a link is refreshed: only mid-clip (past 1.5 s, at least 1 s before the end). */
    private int resumePosition() {
        if (liveMode) return 0;
        int pos = lastPosMs;
        if (pos < 1500) return 0;
        int dur = video.getDurationMs();
        if (dur > 0 && pos > dur - 1000) return 0;
        return pos;
    }

    /** Tries to give the clip a fresh link. Returns true when a refresh is running (or already was). */
    private boolean tryRefresh(final String key) {
        if ("xg4k".equals(platform)) return false;
        if (key == null || !key.equals(showingKey)) return false;
        if (refreshing) { armWatchdog(); return true; }
        Integer used = urlRetries.get(key);
        if (used != null && used >= MAX_URL_RETRIES) return false;
        urlRetries.put(key, used == null ? 1 : used + 1);
        refreshAndStart(key, resumePosition());
        return true;
    }

    /** Refreshes the link on a worker thread, then restarts the player from resumeAt (0 = from the top). */
    private void refreshAndStart(final String key, final int resumeAt) {
        final Item cur = mgr.current();
        if (cur == null || key == null || !key.equals(showingKey)) return;
        if (needMobileConsent()) { holdForMobile(); return; }   // v4.9: no 是 → no refresh / no load
        refreshing = true;
        lastPath = "remote-refresh";   // v8.3
        tierTimeouts = 0;
        frameShown = false; buffering = false; videoError = false;
        frameMask.setVisibility(VISIBLE);
        updateLoadingBadge();
        notifyOrientation();
        armWatchdog();
        new Thread(new Runnable() { @Override public void run() {
            final boolean ok = UrlRefresh.fresh(cur);
            main.post(new Runnable() { @Override public void run() {
                refreshing = false;
                if (showingKey == null || !key.equals(showingKey)) return;
                if (!ok) { failedRefresh(key); return; }
                if (prefetcher != null) prefetcher.allowRetry(cur);
                if (liveMode) { liveCandidates(cur); urlIdx = 0; }
                else { urlCandidates = MediaUrls.playOrder(cur); urlLabels = new ArrayList<>(); urlIdx = 0; }
                resumeMs = liveMode ? 0 : resumeAt;
                lastPosMs = resumeMs;
                if (urlCandidates.isEmpty()) { failedRefresh(key); return; }
                startUrl(urlCandidates.get(0));
                armWatchdog();
            }});
        }}, "url-refresh").start();
    }

    private void failedRefresh(final String key) {
        if (showingKey == null || !key.equals(showingKey)) return;
        if (liveMode) { skipToNextRoom(key); return; }
        giveUpClip(key);
    }

    /** 20 s passed without a first frame (or every tier failed): refresh the link, or move on to the next clip. */
    private void onClipUnplayable(final String key) {
        if (showingKey == null || !key.equals(showingKey) || frameShown) return;
        if ("xg4k".equals(platform)) libLog("onClipUnplayable key=" + key + " lastErr=" + lastPlayerError + " pos=" + video.getPositionMs() + "ms url=" + libU(lastHandedUrl));
        try { com.sanhe.sv.diag.Diag.dlog(platform, "play", "onClipUnplayable key=" + key + " live=" + liveMode + " lastErr=" + lastPlayerError); } catch (Throwable ignored) {}
        if (tryRefresh(key)) return;                       // v3.5: expired link -> new link, resume at the same spot
        giveUpClip(key);
    }

    /** No fresh link could be had: drop the clip and glide on to the next one. */
    private void giveUpClip(final String key) {
        if ("xg4k".equals(platform) && !isXgCatalogShowing()) {
            libLog("giveUp -> catalog key=" + key + " lastErr=" + lastPlayerError + " pos=" + video.getPositionMs() + "ms dur=" + video.getDurationMs() + "ms url=" + libU(lastHandedUrl));
            if (video != null) video.stop();
            returnToCatalog("当前线路播放失败，已返回片库"); return;
        }
        if (showingKey == null || !key.equals(showingKey)) return;
        try { com.sanhe.sv.diag.Diag.dlog(platform, "play", "giveUpClip key=" + key + " live=" + liveMode + " lastErr=" + lastPlayerError + " -> skip to next"); } catch (Throwable ignored) {}
        resumeMs = 0; lastPosMs = 0;
        badKeys.add(key);
        Item cur = mgr.current();
        if (cur != null && prefetcher != null) prefetcher.invalidate(cur);   // drop a bad prefetched file if any
        if (liveMode) { skipToNextRoom(key); return; }
        toast("视频无法播放");
        videoError = false;
        frameShown = false; buffering = false;
        if (!visible) return;
        if (mgr.hasNext()) {
            if (!animating && !dragging) {
                preparePeek(true);
                content.setTranslationY(0);
                peekLayer.setTranslationY(getHeight());
                animateCommit(-1);
            } else {
                mgr.next();
                showingKey = null;
                resetPosition();
                render();
            }
        } else {
            // nothing queued behind: fetch more; onUpdate() glides on to the new clip once it lands
            pendingAdvance = true;
            if (mgr.manual) mgr.demandMore();
            else if (!mgr.loading) mgr.ensurePrefetch();
            render();
        }
        refreshPrefetch();
    }

    /** v3.3: a live room could not be played (timeout / all tiers failed / stream ended): tell the viewer once and jump on. */
    private void skipToNextRoom(final String key) {
        if (showingKey == null || !key.equals(showingKey) || frameShown) return;
        badKeys.add(key);
        toast("直播加载失败，已跳到下一间");
        frameShown = false; buffering = false; videoError = false;
        updateLoadingBadge();
        if (!visible) return;
        if (mgr.hasNext()) {
            if (!animating && !dragging) {
                preparePeek(true);
                content.setTranslationY(0);
                peekLayer.setTranslationY(getHeight());
                animateCommit(-1);
            } else {
                mgr.next();
                showingKey = null;
                resetPosition();
                render();
            }
        } else {
            pendingAdvance = true;
            if (mgr.manual) mgr.demandMore();
            else if (!mgr.loading) mgr.ensurePrefetch();
            render();
        }
    }

    private Map<String, String> videoHeaders() {
        if (liveMode) {
            if ("ks".equals(platform)) return com.sanhe.sv.net.Http.map("User-Agent", KsApi.UA, "Referer", "https://live.kuaishou.com/");
            if ("bv".equals(platform)) return com.sanhe.sv.net.Http.map("User-Agent", com.sanhe.sv.net.BiliApi.UA, "Referer", "https://live.bilibili.com/");
            return com.sanhe.sv.net.Http.map("User-Agent", DouyinApi.UA, "Referer", "https://live.douyin.com/");
        }
        if ("dy".equals(platform)) return com.sanhe.sv.net.Http.map("User-Agent", DouyinApi.UA, "Referer", "https://www.douyin.com/");
        if ("ks".equals(platform)) return com.sanhe.sv.net.Http.map("User-Agent", KsApi.UA, "Referer", "https://www.kuaishou.com/");
        if ("bv".equals(platform)) return com.sanhe.sv.net.Http.map("User-Agent", com.sanhe.sv.net.BiliApi.UA, "Referer", com.sanhe.sv.net.BiliApi.REFERER);
        // v4.8: 小红书 video CDN wants the phone browser UA and the site as Referer
        if ("xhs".equals(platform)) return com.sanhe.sv.net.Http.map("User-Agent", com.sanhe.sv.net.XhsApi.UA, "Referer", com.sanhe.sv.net.XhsApi.REFERER);
        // v6.2: 微博视频（f.video.weibocdn.com / video.weibo.com）要手机 UA + m.weibo.cn 来源；X 的 video.twimg.com 用桌面 UA + x.com 来源
        if ("wb".equals(platform)) return com.sanhe.sv.net.Http.map("User-Agent", com.sanhe.sv.net.WeiboApi.UA, "Referer", com.sanhe.sv.net.WeiboApi.REFERER);
        if ("x".equals(platform)) return com.sanhe.sv.net.Http.map("User-Agent", com.sanhe.sv.net.XApi.UA, "Referer", com.sanhe.sv.net.XApi.REFERER);
        if ("tx".equals(platform)) return com.sanhe.sv.net.Http.map("User-Agent", com.sanhe.sv.net.TxApi.UA, "Referer", com.sanhe.sv.net.TxApi.REFERER);
        if ("xg4k".equals(platform)) return com.sanhe.sv.net.Http.map("User-Agent", com.sanhe.sv.net.XgApi.UA);
        if ("wx".equals(platform)) return com.sanhe.sv.net.Http.map("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36", "Referer", "https://channels.weixin.qq.com/");
        return null;
    }

    /** v2.5: tap the author pill → that author's own video listing; back returns to this same clip. */
    private void openAuthor() {
        if (onAuthorPillTap != null) { onAuthorPillTap.run(); return; }   // v5.9: works playback → back to the works list
        if (profileMode) return;
        if ("eikus".equals(platform)) return;
        if (liveMode) { toast("直播暂不支持进主播主页"); return; }
        if ("xg4k".equals(platform)) { toast("星光4K片单没有博主主页"); return; }
        Item it = mgr.current();
        if (it == null) return;
        Context c = getContext();
        if (!(c instanceof Activity)) {
            Toast.makeText(c, "打开博主主页需要在主界面里点", Toast.LENGTH_SHORT).show();
            return;
        }
        if (it.authorId == null || it.authorId.isEmpty()) {
            Toast.makeText(c, "没有拿到这位博主的主页信息", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            android.content.Intent in = new android.content.Intent(c, AuthorActivity.class);
            in.putExtra(AuthorActivity.EXTRA_PLATFORM, it.platform);
            in.putExtra(AuthorActivity.EXTRA_AUTHOR_ID, it.authorId);
            in.putExtra(AuthorActivity.EXTRA_AUTHOR, it.author == null ? "" : it.author);
            in.putExtra(AuthorActivity.EXTRA_AVATAR, it.avatarUrl == null ? "" : it.avatarUrl);
            c.startActivity(in);
        } catch (Throwable t) {
            Toast.makeText(c, "打开博主主页失败", Toast.LENGTH_SHORT).show();
        }
    }

    private Map<String, String> coverHeaders() {
        if ("dy".equals(platform)) return com.sanhe.sv.net.Http.map("User-Agent", DouyinApi.UA, "Referer", "https://www.douyin.com/");
        if ("ks".equals(platform)) return com.sanhe.sv.net.Http.map("User-Agent", KsApi.UA);
        if ("bv".equals(platform)) return com.sanhe.sv.net.Http.map("User-Agent", com.sanhe.sv.net.BiliApi.UA, "Referer", com.sanhe.sv.net.BiliApi.REFERER);
        if ("xhs".equals(platform)) return com.sanhe.sv.net.Http.map("User-Agent", com.sanhe.sv.net.XhsApi.UA, "Referer", com.sanhe.sv.net.XhsApi.REFERER);
        if ("wb".equals(platform)) return com.sanhe.sv.net.Http.map("User-Agent", com.sanhe.sv.net.WeiboApi.UA, "Referer", com.sanhe.sv.net.WeiboApi.REFERER);
        if ("x".equals(platform)) return com.sanhe.sv.net.Http.map("User-Agent", com.sanhe.sv.net.XApi.UA, "Referer", com.sanhe.sv.net.XApi.REFERER);
        if ("tx".equals(platform)) return com.sanhe.sv.net.Http.map("User-Agent", com.sanhe.sv.net.TxApi.UA, "Referer", com.sanhe.sv.net.TxApi.REFERER);
        if ("xg4k".equals(platform)) return com.sanhe.sv.net.Http.map("User-Agent", com.sanhe.sv.net.XgApi.UA);
        return null;
    }

    /** Generic label used only when a live room arrives without a streamer name. */
    private String hostName() {
        if ("ks".equals(platform)) return "快手主播";
        if ("bv".equals(platform)) return "B站主播";
        if ("xhs".equals(platform)) return "小红书作者";
        if ("wb".equals(platform)) return "微博博主";
        if ("x".equals(platform)) return "X 用户";
        if ("tx".equals(platform)) return "腾讯视频";
        return "抖音主播";
    }

    /** v3.4: a title counts as empty when nothing readable is left (only spaces / punctuation / emoji-like symbols). */
    static boolean blankTitle(String s) {
        if (s == null) return true;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (Character.isLetterOrDigit(ch)) return false;
        }
        return true;
    }

    /**
     * v7.4: folded = at most 3 lines with an ellipsis; unfolded = every line, box grows upwards
     * (same width, still clear of both side columns) up to ~60% of the screen and never touching
     * the author capsule. Anything taller than that cap can be dragged.
     */
    private void applyTitleState() {
        if (titleView == null) return;
        boolean land = landscapeNow;
        if (land) titleExpanded = false;
        int w = contentW > 0 ? contentW : getWidth();
        int titleMax = titleBoxWidth(w);   // v3.8: box width == bottom bar width
        if (!titleExpanded) {
            titleView.setMaxHeight(Integer.MAX_VALUE);
            if (titleMax > 0) titleView.setMaxWidth(titleMax);
            titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
            titleView.setMaxLines(TITLE_FOLD_LINES);   // v7.4: 折叠时最多 3 行（原来 4 行）
            titleView.scrollTo(0, 0);
            titleScrollDrag = false;
            return;
        }
        int maxH = (int) (getHeight() * 0.60f);
        if (authorRow != null && authorRow.getVisibility() == VISIBLE && authorRow.getBottom() > 0 && titleView.getBottom() > 0) {
            int room = titleView.getBottom() - authorRow.getBottom() - dp(8);
            if (room > dp(80)) maxH = Math.min(maxH, room);
        }
        int lineH = Math.max(1, titleView.getLineHeight());
        int textRoom = Math.max(lineH, maxH - titleView.getPaddingTop() - titleView.getPaddingBottom());
        if (titleMax > 0) titleView.setMaxWidth(titleMax);
        titleView.setMaxHeight(maxH);
        titleView.setEllipsize(null);
        titleView.setMaxLines(Math.max(4, textRoom / lineH));
        titleView.scrollTo(0, 0);
    }

    private boolean titleCanScroll() {
        return titleExpanded && titleView != null && titleView.getVisibility() == VISIBLE
                && (titleView.getLayout() != null && titleView.getLayout().getHeight() > titleView.getHeight());
    }

    /** v3.5: single tap on the caption unfolds it / folds it back. */
    private void toggleTitleExpand() {
        if (!titleHasText || landscapeNow || titleView == null) return;
        titleExpanded = !titleExpanded;
        applyTitleState();                                   // v5.0: 点标题不再震动
    }

    /** v3.4: set the title; an empty title hides the whole box (text + hairline frame). */
    private void refreshXgTitleEp(Item it) {
        if (it == null || !"xg4k".equals(it.platform) || isXgCatalogShowing()) return;
        String baseTitle = it.title == null ? "" : it.title.trim();
        java.util.List<com.sanhe.sv.net.XgApi.Episode> eps = com.sanhe.sv.net.XgApi.getEpisodes(it.key());
        int ei = com.sanhe.sv.net.XgApi.getCurrentEpIndex(it.key());
        if (eps == null || eps.size() <= 1 || ei < 0 || ei >= eps.size()) {
            setTitleText(baseTitle);
            return;
        }
        String label = eps.get(ei).label;
        if (label == null || label.trim().isEmpty()) { setTitleText(baseTitle); return; }
        label = label.trim();
        String tag = (label.contains("集") || label.contains("期") || label.length() > 5) ? label : ("第" + label + "集");
        setTitleText(baseTitle.isEmpty() ? tag : (baseTitle + "  " + tag));
    }

    private void setTitleText(String t) {
        String v = t == null ? "" : t.trim();
        titleHasText = !blankTitle(v);
        titleExpanded = false;
        titleView.setText(titleHasText ? v : "");
        titleView.setVisibility(landscapeNow || uiHidden || !titleHasText ? GONE : VISIBLE);
        applyTitleState();
    }

    private void setPeekTitleText(String t) {
        String v = t == null ? "" : t.trim();
        peekTitleHasText = !blankTitle(v);
        peekTitle.setText(peekTitleHasText ? v : "");
        peekTitle.setVisibility(landscapeNow || !peekTitleHasText ? GONE : VISIBLE);
    }

    /** v6.1: 当前错误是不是小红书 300011 账号风控（决定按钮文案/是否先清 Cookie 换号）。 */
    private boolean xhsRiskMode() {
        return mgr != null && mgr.error != null && mgr.error.indexOf("300011") >= 0;
    }

    /** v6.1: 统一的「需登录 / 风控」错误展示：风控时按钮叫「换账号登录」，普通失效才叫「重新登录」。 */
    private void showLoginErrorUi() {
        boolean needLogin = mgr != null && mgr.errorNeedLogin;
        boolean risk = xhsRiskMode();
        // v6.2: 微博 / X 未登录时按钮直接写「去登录微博 / 去登录 X」
        boolean social = "wb".equals(platform) || "x".equals(platform);
        String btn = risk ? "换账号登录" : (social ? ("wb".equals(platform) ? "去登录微博" : "去登录 X") : "重新登录");
        reloginBtn.setText(btn);
        stateText.setText(mgr.error + (needLogin
                ? (risk ? "\n点下方「换账号登录」（先清掉旧小红书 Cookie），或点这里重试"
                   : social ? "\n点下方「" + btn + "」，登录完自动返回重试或点这里重试" : "\n点下方「重新登录」，或点这里重试")
                : "\n点这里重试"));
        reloginBtn.setVisibility(needLogin ? VISIBLE : GONE);
    }

    /**
     * v5.0: 直播清晰度候选 —— 第一档默认挪到末尾，第二档成为 index 0（默认清晰度），其余档位依次兜底。
     * v6.1: 改成秒播 —— 最低码率档（列表最后一档）放 index 0 立即起播，高清档留在后面，进房间后可在清晰度菜单切换。
     * urlLabels 与 urlCandidates 一一对应；对不上（如 B站多条 CDN 同画质）时不提供切换。
     */
    private void liveCandidates(Item it) {
        // v6.3: 按线路分组（线路一 / 线路二 …），组内已按分辨率去重；同一清晰度只出现一次
        qLines = com.sanhe.sv.net.Quality.of(it, true);
        qLine = 0;
        urlCandidates = new ArrayList<>();
        urlLabels = new ArrayList<>();
        for (int li = 0; li < qLines.size(); li++) {
            com.sanhe.sv.net.Quality.Line l = qLines.get(li);
            for (com.sanhe.sv.net.Quality.Option op : l.options) {
                if (urlCandidates.contains(op.url)) continue;
                urlCandidates.add(op.url);
                urlLabels.add(op.label);
            }
        }
        if (urlCandidates.isEmpty()) { urlCandidates = MediaUrls.candidates(it); urlLabels = new ArrayList<>(); return; }
        // 秒播：第一条线路里最低码率那一档（列表由高到低，取最后一个）放到最前面先起播
        if (!qLines.isEmpty()) {
            List<com.sanhe.sv.net.Quality.Option> opts = qLines.get(0).options;
            if (opts.size() > 1) {
                int ui = urlCandidates.indexOf(opts.get(opts.size() - 1).url);
                if (ui > 0) {
                    urlCandidates.add(0, urlCandidates.remove(ui));
                    urlLabels.add(0, urlLabels.remove(ui));
                }
            }
        }
        try { com.sanhe.sv.diag.Diag.dlog("live", "live", "lines=" + qLines.size() + " tiers=" + urlLabels + " start=" + urlLabels.get(0) + " (lowest bitrate first)"); } catch (Throwable ignored) {}
    }

    private String liveTierLabel(Item it) {
        if (it == null) return "";
        if (urlLabels.size() == urlCandidates.size() && urlIdx >= 0 && urlIdx < urlLabels.size()) return urlLabels.get(urlIdx);
        return it.quality == null ? "" : it.quality.trim();
    }

    private void updateQualityCaption() {
        Item cur = mgr == null ? null : mgr.current();
        if (cur == null) return;
        liveQualityText = liveTierLabel(cur);
        if (liveQualityView != null) liveQualityView.setText(liveQualityText);
        applyLayout();   // v5.5: 切换按钮在左列里，清晰度档位变了只需刷新显隐
    }

    /** v5.0: 点击清晰度文字/切换图标 → 在房间的档位之间循环切换（并切到该档位重新起播）。 */
    private void cycleLiveQuality() {
        showQualityMenu();
    }

    /** v5.6: 点「切换」不再直接循环 —— 弹出清晰度菜单，当前档位高亮，点某一项才切换并关菜单；点外部取消不切换。 */
    private AlertDialog qualityDialog;

    private void showQualityMenu() {
        if (!liveMode || mgr == null) return;
        if (urlCandidates.size() <= 1 || urlLabels.size() != urlCandidates.size()) return;
        if (qualityDialog != null && qualityDialog.isShowing()) return;
        Context c = getContext();
        LinearLayout panel = new LinearLayout(c);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(16), dp(14), dp(16), dp(14));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF21C1C1E);
        bg.setCornerRadius(dp(16));
        panel.setBackground(bg);

        TextView title = new TextView(c);
        title.setText("清晰度");
        title.setTextColor(0xFFAAAAAA);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        title.setPadding(dp(6), 0, 0, dp(6));
        panel.addView(title);

        final AlertDialog[] holder = new AlertDialog[1];
        // v6.3: 多条播放线路时，菜单顶部给「线路一 / 线路二 …」切换行（单线路不显示）
        if (qLines.size() > 1) {
            LinearLayout lineRow = new LinearLayout(c);
            lineRow.setOrientation(LinearLayout.HORIZONTAL);
            lineRow.setPadding(dp(2), dp(2), dp(2), dp(8));
            for (int li = 0; li < qLines.size(); li++) {
                final int idx = li;
                final boolean curLine = li == qLine;
                TextView lb = new TextView(c);
                lb.setText(qLines.get(li).name == null || qLines.get(li).name.isEmpty() ? com.sanhe.sv.net.Quality.cnNum(li) : qLines.get(li).name);
                lb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                lb.setTextColor(curLine ? 0xFFFFFFFF : 0xFFBBBBBB);
                lb.setTypeface(null, curLine ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
                lb.setGravity(Gravity.CENTER);
                lb.setPadding(dp(10), dp(6), dp(10), dp(6));
                GradientDrawable lgb = new GradientDrawable();
                lgb.setCornerRadius(dp(12));
                lgb.setColor(curLine ? 0xFFFE2C55 : 0x33FFFFFF);
                lb.setBackground(lgb);
                lb.setClickable(true);
                lb.setContentDescription(curLine ? (lb.getText() + "，当前线路") : ("切换到" + lb.getText()));
                lb.setOnClickListener(new OnClickListener() { @Override public void onClick(View v) {
                    if (idx == qLine) return;
                    if (holder[0] != null) { try { holder[0].dismiss(); } catch (Throwable ignored) {} }
                    qualityDialog = null;
                    switchLiveLine(idx);
                    main.post(new Runnable() { @Override public void run() { showQualityMenu(); } });
                } });
                LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
                llp.rightMargin = dp(6);
                lineRow.addView(lb, llp);
            }
            panel.addView(lineRow, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        }

        // 当前线路的清晰度档位（已按分辨率去重），正在播的那档高亮
        final String playing = (urlIdx >= 0 && urlIdx < urlCandidates.size()) ? urlCandidates.get(urlIdx) : "";
        if (!qLines.isEmpty() && qLine >= 0 && qLine < qLines.size() && !qLines.get(qLine).options.isEmpty()) {
            List<com.sanhe.sv.net.Quality.Option> opts = qLines.get(qLine).options;
            for (int i = 0; i < opts.size(); i++) {
                final com.sanhe.sv.net.Quality.Option op = opts.get(i);
                final boolean cur = op.url.equals(playing);
                TextView row = makeQualityRow(c, op.label, cur);
                row.setContentDescription(cur ? (op.label + "，当前") : op.label);
                row.setOnClickListener(new OnClickListener() { @Override public void onClick(View v) {
                    if (holder[0] != null) { try { holder[0].dismiss(); } catch (Throwable ignored) {} }
                    qualityDialog = null;
                    int ui = urlCandidates.indexOf(op.url);
                    if (ui >= 0) applyLiveQuality(ui);
                } });
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
                rlp.topMargin = dp(4);
                panel.addView(row, rlp);
            }
        } else {
            for (int i = 0; i < urlLabels.size(); i++) {
                final int idx = i;
                final boolean cur = i == urlIdx;
                TextView row = makeQualityRow(c, urlLabels.get(i), cur);
                row.setContentDescription(cur ? (urlLabels.get(i) + "，当前") : urlLabels.get(i));
                row.setOnClickListener(new OnClickListener() { @Override public void onClick(View v) {
                    if (holder[0] != null) { try { holder[0].dismiss(); } catch (Throwable ignored) {} }
                    qualityDialog = null;
                    applyLiveQuality(idx);
                } });
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
                rlp.topMargin = dp(4);
                panel.addView(row, rlp);
            }
        }

        AlertDialog dlg = new AlertDialog.Builder(c).setView(panel).setCancelable(true).create();
        holder[0] = dlg;
        qualityDialog = dlg;
        // 点外部 / 返回键 = 取消：不切换任何档位
        dlg.setOnCancelListener(new DialogInterface.OnCancelListener() { @Override public void onCancel(DialogInterface di) {} });
        dlg.show();
        try {
            Window dw = dlg.getWindow();
            if (dw != null) {
                dw.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
                int sw = getResources().getDisplayMetrics().widthPixels;
                dw.setLayout(Math.min(dp(250), (int) (sw * 0.76f)), WindowManager.LayoutParams.WRAP_CONTENT);
            }
        } catch (Throwable ignored) {}
    }

    private TextView makeQualityRow(Context c, String label, boolean cur) {
        TextView row = new TextView(c);
        row.setText(label);
        row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        row.setTextColor(cur ? 0xFFFE2C55 : 0xFFFFFFFF);
        row.setTypeface(null, cur ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        row.setPadding(dp(10), dp(12), dp(10), dp(12));
        row.setGravity(Gravity.CENTER_VERTICAL);
        if (cur) {
            GradientDrawable rb = new GradientDrawable();
            rb.setColor(0x33FE2C55);
            rb.setCornerRadius(dp(10));
            row.setBackground(rb);
        }
        row.setClickable(true);
        return row;
    }

    /** v6.3: 切换线路 —— 尽量保持同名清晰度；新线路没有同名档就取它最高的一档。直播直接换流。 */
    private void switchLiveLine(int nl) {
        if (!liveMode || mgr == null || nl < 0 || nl >= qLines.size()) return;
        Item cur = mgr.current();
        String curLabel = liveTierLabel(cur);
        qLine = nl;
        com.sanhe.sv.net.Quality.Line dst = qLines.get(nl);
        if (dst.options.isEmpty()) return;
        com.sanhe.sv.net.Quality.Option pick = dst.options.get(0);
        for (com.sanhe.sv.net.Quality.Option op : dst.options) if (op.label.equals(curLabel)) { pick = op; break; }
        int ui = urlCandidates.indexOf(pick.url);
        try { com.sanhe.sv.diag.Diag.dlog("live", "live", "switch line=" + nl + " (" + dst.name + ") keepLabel=" + curLabel + " pick=" + pick.label + " idx=" + ui); } catch (Throwable ignored) {}
        if (ui >= 0) applyLiveQuality(ui);
    }

    /** v5.6: 菜单里选了某一档 → 切到该档重新起播。 */
    private void applyLiveQuality(int idx) {
        if (!liveMode || mgr == null) return;
        if (urlCandidates.size() <= 1 || urlLabels.size() != urlCandidates.size()) return;
        if (idx < 0 || idx >= urlCandidates.size()) return;
        if (idx == urlIdx && frameShown) return;          // 点的就是正在播的档位：不重载
        urlIdx = idx;
        liveUserSwitch = true; liveSwitchTries = 0;
        updateQualityCaption();
        frameShown = false; buffering = false; videoError = false;
        frameMask.setVisibility(VISIBLE);
        cancelWatchdog();
        startUrl(urlCandidates.get(urlIdx));
        armLoadTimeout();
    }

    private void dismissQualityMenu() {
        if (qualityDialog != null) {
            try { if (qualityDialog.isShowing()) qualityDialog.dismiss(); } catch (Throwable ignored) {}
            qualityDialog = null;
        }
    }

    /** v3.4: fill the two small live captions (人数 / 清晰度) from the room currently bound. */
    private void setLiveCaptions(Item it) {
        if (it == null) {
            liveCountText = ""; liveQualityText = "";
        } else {
            liveCountText = it.viewers == null ? "" : it.viewers.trim();
            liveQualityText = liveTierLabel(it);
            // older saved rooms only carry the combined badge ("原画 1080P · 2.3万人在看")
            if (liveCountText.isEmpty() && it.badge != null && it.badge.contains("人在看")) {
                int k = it.badge.indexOf(" · ");
                liveCountText = k >= 0 ? it.badge.substring(k + 3).trim() : it.badge.trim();
            }
            if (liveQualityText.isEmpty() && it.badge != null && !it.badge.isEmpty()) {
                int k = it.badge.indexOf(" · ");
                liveQualityText = k >= 0 ? it.badge.substring(0, k).trim() : it.badge.trim();
            }
        }
        if (liveCountView != null) { liveCountView.setText(liveCountText); liveCountView.setVisibility(GONE); }
        if (liveQualityView != null) { liveQualityView.setText(liveQualityText); liveQualityView.setVisibility(GONE); }
        // v5.5: 只有直播房间、且不止一个清晰度（档位名和候选地址一一对应）时才显示左列的「切换」按钮
        liveQualitySwitchable = it != null && urlCandidates.size() > 1 && urlLabels.size() == urlCandidates.size();
        if (qualityCell != null) {
            int want = liveQualitySwitchable ? VISIBLE : GONE;
            if (qualityCell.getVisibility() != want) qualityCell.setVisibility(want);
        }
        applyLayout();
    }

    private void bind(final Item it) { bind(it, it != null && it.key() != null && it.key().equals(showingKey)); }

    private void bind(final Item it, boolean sameClip) {
        com.sanhe.sv.diag.Diag.boot("bind " + it.platform);
        if (!sameClip) { progressPct = 0; setProgress(0); }   // v17.68: 新条进度条从头，seek 进度不带过去
        int keepPos = sameClip ? (lastPosMs > 0 ? lastPosMs : (video != null ? video.getPositionMs() : 0)) : 0;
        // v4.7: every new clip starts from 0. A drag-to-seek earlier set CropVideoView.startPosMs (and the
        // pending resume position); without clearing them the next clip's player seeked to the old spot
        // and the bar kept the dragged percentage. Reset all of it here, before anything is handed to the player.
        resumeMs = sameClip ? keepPos : 0; lastPosMs = sameClip ? keepPos : 0;
        scrubActive = false; scrubPct = 0; scrubStartPct = 0; scrubDurMs = 0;
        if (video != null) video.setStartPositionMs(sameClip ? keepPos : 0);
        // v2.5: whatever is actually put on screen goes into the persistent watched ledger
        // v3.2: live rooms never enter the watched ledger (they are ephemeral, not short videos)
        if (!liveMode && !"xg4k".equals(platform) && !"eikus".equals(platform)) FeedManager.markWatched(store, it);
        if (mgr.index > mgr.maxIndex) mgr.maxIndex = mgr.index;   // v2.6: everything up to here may be revisited by swiping down
        authorRow.setVisibility((profileMode && !showAuthorPill) || landscapeNow || uiHidden || it.isImageNote() ? GONE : VISIBLE);   // 浏览图片不显示博主胶囊
        String an = it.author == null || it.author.isEmpty() ? "" : it.author;
        if (liveMode) authorView.setText(an.isEmpty() ? hostName() : an);   // v3.4: just the streamer's name
        else authorView.setText(an.isEmpty() ? "未知作者" : an);
        loadAvatar(it, authorAvatar);   // v17.70: 无头像走文字头像
        String ti = it.title == null ? "" : it.title.trim();
        liveUserSwitch = false; liveSwitchTries = 0;
        if (liveMode) { liveFailKey = null; liveFailMsg = ""; liveTries = 0; }
        if (liveMode) {                            // v6.1: 最低码率档先起播（秒播），高清档留在菜单里
            liveCandidates(it);
            try { com.sanhe.sv.diag.Diag.dlog("live", "live", "room enter key=" + it.key() + " id=" + it.id + " tiers=" + urlCandidates.size()
                    + " quality=" + (it.quality == null ? "" : it.quality) + " viewers=" + (it.viewers == null ? "" : it.viewers)); } catch (Throwable ignored) {}
        }
        urlIdx = 0;
        if (liveMode) {
            // v3.4: no "直播 · 原画 · N人在看" prefix in the title; the two captions carry that info
            setTitleText(ti);
            setLiveCaptions(it);
        } else {
            if ("xg4k".equals(it.platform)) refreshXgTitleEp(it);
            else setTitleText(ti);   // v1.48: 非片库也要设标题（此前 refreshXgTitleEp 直接返回导致标题消失）
            setLiveCaptions(null);
        }
        likeIcon.setActive(store.isLiked(it.key()));
        dislikeIcon.setActive(store.isDisliked(it.key()));
        refreshCounts(it);
        Map<String, String> vh = videoHeaders();
        if (it.coverUrl != null && !it.coverUrl.isEmpty()) {
            cover.setVisibility(VISIBLE);
            ImageLoader.load(it.coverUrl, cover, coverHeaders());
        } else {
            cover.setVisibility(GONE);
        }
        clearPreviewHint();                       // v17.0: 换条就清掉上一条的试看提示
        moreText.setText("");
        moreText.setVisibility(GONE);
        if ("tx".equals(it.platform) && it.previewSec > 0) showPreviewHint(it);
        if ("tx".equals(it.platform) && (it.playUrl == null || it.playUrl.isEmpty())) {
                    final Item txIt = it;
                    new Thread(new Runnable() { @Override public void run() {
                        final com.sanhe.sv.net.TxApi.Play pl = com.sanhe.sv.net.TxApi.resolvePlay(com.sanhe.sv.net.TxApi.vidOf(txIt));
                        if (pl == null || pl.url == null || pl.url.isEmpty()) return;
                        final String link = pl.url;
                        txIt.playUrl = link;
                        txIt.previewSec = pl.previewSec;   // v17.0: 会员集只发试看片段时长
                        main.post(new Runnable() { @Override public void run() { if (mgr != null && mgr.current() == txIt) showPreviewHint(txIt); }});
                        main.post(new Runnable() { @Override public void run() {
                            if (mgr != null && mgr.current() == txIt && !frameShown && !refreshing) {
                                urlCandidates = com.sanhe.sv.net.MediaUrls.playOrder(txIt);
                                urlLabels = new ArrayList<>();
                                if (!urlCandidates.isEmpty() && urlIdx >= 0 && urlIdx < urlCandidates.size()) startUrl(urlCandidates.get(urlIdx));
                                else startUrl(link);
                            }
                        }});
                    } }, "tx-resolve").start();
                }
        frameShown = false; buffering = false; videoError = false;
        clearHintState();                        // v4.4: the new clip starts clean (no 2.5x / seek caption)
        cancelPrefetchGate();                    // v4.0: a new clip must play 3 s on its own before any prefetch starts
        hideProgressBar();                       // v4.0: the bar stays hidden until this clip paints its first frame
        lastPlayerError = "";
        frameMask.setVisibility(VISIBLE);        // black out the old clip's frame until the new one paints
        if (refl != null) { refl.clear(); updateReflection(landscapeNow); }   // v5.0: drop the old clip's reflection until the new size is known
        setProgress(0);                           // new clip starts from the left edge
        if (!liveMode) { urlCandidates = MediaUrls.playOrder(it); urlLabels = new ArrayList<>(); }   // v3.3: 抖音 playback opens on 720p, best tier as fallback
        try {
            boolean authHdr = false;
            if (vh != null) for (Map.Entry<String, String> e : vh.entrySet()) {
                String lk = e.getKey() == null ? "" : e.getKey().toLowerCase();
                if ((lk.equals("cookie") || lk.equals("authorization")) && e.getValue() != null && !e.getValue().isEmpty()) authHdr = true;
            }
            com.sanhe.sv.diag.Diag.dlog(platform, "bind", "key=" + it.key() + " titleLen=" + (it.title == null ? 0 : it.title.length())
                    + " author=" + (it.author == null || it.author.isEmpty() ? "none" : "yes") + " live=" + liveMode
                    + " cands=" + urlCandidates.size() + (urlLabels.size() == urlCandidates.size() && !urlLabels.isEmpty() ? ("[" + urlLabels + "]") : "")
                    + " authHdr=" + authHdr + " cached=" + (prefetcher != null && prefetcher.completed(it) != null));
        } catch (Throwable ignored) {}
        File cached = prefetcher == null ? null : prefetcher.completed(it);
        // v8.2: 上滑就马上播 —— 还没下完但已经下了一部分的，直接用本地回环流从已下载的数据起播（边下边播），
        // 不再干等 CDN 建连/缓冲（实测冷启要 2~5.5 秒）；预取线程同时把当前这条排到最高优先级继续下完。
        String partial = (cached == null && prefetcher != null && !liveMode) ? prefetcher.streamUrl(it) : null;
        playingCached = cached != null;
        lastPath = cached != null ? "local-file" : (partial != null ? "loopback" : "remote");
        tierTimeouts = 0;   // v8.3
        resumeMs = sameClip ? keepPos : 0; lastPosMs = sameClip ? keepPos : 0;
        {
            Integer saved = resumeByKey.remove(it.key());
            if (saved != null && saved > 0) { resumeMs = saved; lastPosMs = saved; video.setStartPositionMs(saved); }
            else if (sameClip && keepPos > 0) { resumeMs = keepPos; lastPosMs = keepPos; video.setStartPositionMs(keepPos); }
        }
        // v4.9: on mobile data nothing is handed to the player (and no link is refreshed) before the viewer taps 是
        if (needMobileConsent()) { mobileHoldAtStart = true; holdForMobile(); return; }
        mobileHoldAtStart = false;
        // v3.5: the link we are about to hand to the player has expired (or is about to): ask for a fresh
        // one first instead of waiting for the 403 to come back as a playback error
        if (!playingCached && partial == null && !refreshing && MediaUrls.isStale(it)) {
            video.setLooping(!liveMode && (!autoSwipe || "xg4k".equals(platform) || "eikus".equals(platform)));
            frameMask.setVisibility(VISIBLE);
            updateZoomUi();
            refreshPrefetch();
            Integer used = urlRetries.get(showingKey);
            if (used != null && used >= MAX_URL_RETRIES) { giveUpClip(showingKey); return; }
            urlRetries.put(showingKey, used == null ? 1 : used + 1);
            refreshAndStart(showingKey, 0);
            armLoadTimeout();                    // v4.0: the 10 s clock runs for this clip too
            return;
        }
        String first;
        if (cached != null) {
            first = "file://" + cached.getAbsolutePath();   // prefetched earlier: opens from disk
        } else if (partial != null) {
            first = partial;                                // loopback stream of the prefetch in progress
        } else {
            first = urlCandidates.isEmpty() ? it.playUrl : urlCandidates.get(0);
        }
        video.setLooping(!liveMode && (!autoSwipe || "xg4k".equals(platform) || "eikus".equals(platform)));                // v3.3: live rooms stop at the end instead of looping a stale buffer
        com.sanhe.sv.diag.Diag.log("Feed", "start " + it.platform + " key=" + showingKey + " cached=" + (cached != null) + " partial=" + (partial != null) + " live=" + liveMode);
        if (partial != null) { try { com.sanhe.sv.diag.Diag.dlog(platform, "play", "partial stream key=" + showingKey); } catch (Throwable ignored) {} }
        lastHandedUrl = first;
        video.setClipKey(it.key());                  // v6.7: 响度归一按视频 key 缓存（本地缓存文件 url 会变）
        video.setSource(first, playingCached ? null : vh);   // hides the old clip's frame until the new one renders (and resets zoom to 1x)
        com.sanhe.sv.diag.Diag.boot("setSource done cached=" + playingCached);
        applyLayout();                            // v8.1: 新一条尺寸未知 -> 先藏起「切换横屏」，等 onVideoSize 判定是横屏画幅再显示
        updateZoomUi();
        if (visible && !userPaused && !blocked()) video.play();
        prefetchGateOpen = true;                  // v8.0: 不等首帧，立刻把接下来 6 条丢进并行预加载
        refreshPrefetch();                        // the window just moved: start pulling the next clips now
        updateLoadingBadge();                     // spinner badge until the first frame is on screen
        armWatchdog();                            // 20 s without a first frame -> "视频无法播放" + skip
        armLoadTimeout();                         // v4.0: 10 s without a first frame -> error_*.txt + 「加载超时」
    }

    /** v3.7: url with the query string cut off, for the error log. */
    private static String shortUrl(String u) {
        if (u == null) return "";
        int q = u.indexOf('?');
        return (q > 0 ? u.substring(0, q) : u);
    }

    /** (Re)starts the player on one quality tier of the current clip. */
    private void startUrl(String url) {
        if (needMobileConsent()) { holdForMobile(); return; }
        mobileHoldAtStart = false;
        frameShown = false; buffering = false; videoError = false;
        playingCached = false;
        frameMask.setVisibility(VISIBLE);
        moreText.setVisibility(GONE);
        video.setStartPositionMs(resumeMs);          // v3.5: resume position (0 for a normal start)
        com.sanhe.sv.diag.Diag.log("Feed", "startUrl key=" + showingKey + " resumeMs=" + resumeMs);
        com.sanhe.sv.diag.Diag.dlog(platform, "play", "startUrl key=" + showingKey + " resumeMs=" + resumeMs
                + " live=" + liveMode + " tier=" + urlIdx + "/" + urlCandidates.size()
                + " label=" + (urlLabels.size() == urlCandidates.size() && urlIdx < urlLabels.size() ? urlLabels.get(urlIdx) : "-")
                + " url=" + com.sanhe.sv.diag.Diag.urlForLog(url));
        lastHandedUrl = url == null ? "" : url;
        Item cur = mgr == null ? null : mgr.current();
        if (cur != null) video.setClipKey(cur.key());   // v6.7
        video.setSource(url, videoHeaders());
        if (visible && !userPaused && !blocked()) video.play();
        updateLoadingBadge();
    }

    /**
     * v5.0: 剪贴板链接插入。正在播（已出首帧）时：当前这条保留为「上一条」（并记住进度），
     * 剪贴板视频插到当前位置直接播；没有正在播就不接（返回 false，由调用方直接打开）。
     */
    public boolean insertClipAndPlay(final Item it) {
        if (it == null || it.isImageNote() || !visible || mgr == null || liveMode) return false;
        if (dragging || animating) return false;
        if (!frameShown || showingKey == null) return false;
        Item cur = mgr.current();
        if (cur == null) return false;
        if (cur.key().equals(it.key())) return false;
        int pos = lastPosMs > 0 ? lastPosMs : 0;
        if (pos > 0) resumeByKey.put(showingKey, pos);
        cancelReadyRace();
        previewInserted = it.key();
        if (!mgr.insertAfterCurrent(it)) { previewInserted = ""; return false; }
        pendingAdvance = true;
        onUpdate();
        return true;
    }
    private String previewInserted = "";

    // ---------------- download ----------------
    /** v8.0: 宿主底栏的「下载」按钮调用这里。 */
    public void downloadCurrent() { doDownload(); }

    private void doDownload() {
        if (liveMode) { toast("直播暂不支持下载"); return; }
        final Item it = mgr.current();
        if (it == null) { toast("还没有加载出视频，稍等一下"); return; }
        if ("xg4k".equals(it.platform)) { toast("星光4K是m3u8在线流，暂不支持下载"); return; }
        if (it.isImageNote()) { downloadImageNote(it); return; }   // v16.5: 图文走图片下载
        if (Downloader.isBusy(it)) { toast("这个视频正在下载，请稍候"); return; }
        if (Build.VERSION.SDK_INT < 29) {
            Context c = getContext();
            if (c.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                if (c instanceof Activity) {
                    pendingDl = it;
                    toast("需要存储权限才能保存到下载文件夹");
                    ((Activity) c).requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_STORAGE);
                } else {
                    toast("没有存储权限，无法保存到下载文件夹");
                }
                return;
            }
        }
        startDownload(it);
    }

    /** v16.5: 图文笔记的下载。单张直接下；多张弹「下载当前图 / 下载全部图」。 */
    private void downloadImageNote(final Item it) {
        final int total = it.images.size();
        if (total <= 0) { toast("这个图文没有可下载的图片"); return; }
        if (total == 1) {
            downloadImageAt(it, 0);
            return;
        }
        // 多张：菜单
        final String[] items = new String[]{"下载当前图", "下载全部图"};
        new android.app.AlertDialog.Builder(getContext())
                .setTitle("图文笔记（" + total + " 张）")
                .setItems(items, new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface dialog, int which) {
                        if (which == 0) {
                            int cur = Math.max(0, Math.min(it.imageIndex, total - 1));
                            downloadImageAt(it, cur);
                        } else {
                            downloadAllImages(it);
                        }
                    }
                })
                .show();
    }

    /** 下载第 index 张（0 起）。 */
    private void downloadImageAt(final Item it, final int index) {
        if (index < 0 || index >= it.images.size()) { toast("这张图不存在"); return; }
        final String url = it.images.get(index);
        if (Downloader.isImageBusy(url)) { toast("这张图片正在下载，请稍候"); return; }
        final String name = Downloader.buildImageName(it, index, it.images.size());
        toast("开始下载…");
        Downloader.downloadImage(getContext(), it, url, name, new Downloader.Cb() {
            @Override public void onDone(final String nm, final String where) {
                main.post(new Runnable() { @Override public void run() { toast("已保存到" + where + "：" + nm); } });
            }
            @Override public void onError(final String message) {
                main.post(new Runnable() { @Override public void run() { toast("下载失败：" + message); } });
            }
        });
    }

    /** 下载全部图片，串行下（避免并发过多）。 */
    private void downloadAllImages(final Item it) {
        final int total = it.images.size();
        toast("开始下载 " + total + " 张图…");
        new Thread(new Runnable() { @Override public void run() {
            int ok = 0, fail = 0;
            for (int i = 0; i < total; i++) {
                final String url = it.images.get(i);
                final String nm = Downloader.buildImageName(it, i, total);
                final Object[] box = new Object[1];
                final Object lock = new Object();
                Downloader.downloadImage(getContext(), it, url, nm, new Downloader.Cb() {
                    @Override public void onDone(String s, String w) { synchronized (lock) { box[0] = Boolean.TRUE; } }
                    @Override public void onError(String m) { synchronized (lock) { box[0] = Boolean.FALSE; } }
                });
                // 等待这张完成
                for (int w = 0; w < 300; w++) {
                    synchronized (lock) { if (box[0] != null) break; }
                    try { Thread.sleep(100); } catch (Exception ignored) {}
                }
                synchronized (lock) { if (Boolean.TRUE.equals(box[0])) ok++; else fail++; }
            }
            final int fok = ok, ffail = fail;
            main.post(new Runnable() { @Override public void run() {
                if (ffail == 0) toast("已保存 " + fok + " 张到手机「下载」文件夹");
                else toast("保存了 " + fok + " 张，失败 " + ffail + " 张");
            } });
        }}, "dl-all-img").start();
    }

    /** Called by the host activity after the storage permission dialog has been answered (Android 9 and older). */
    public void onStoragePermissionResult(boolean granted) {
        Item it = pendingDl; pendingDl = null;
        if (!granted) { toast("没有存储权限，无法保存到下载文件夹"); return; }
        if (it != null) startDownload(it);
    }

    private void startDownload(final Item it) {
        toast("开始下载…");
        Downloader.download(getContext(), it, new Downloader.Cb() {
            @Override public void onDone(final String name, final String where) {
                main.post(new Runnable() { @Override public void run() { toast("已保存到" + where + "：" + name); } });
            }
            @Override public void onError(final String message) {
                main.post(new Runnable() { @Override public void run() { toast("下载失败：" + message); } });
            }
        });
    }

    // ---------------- neighbour preview ----------------
    private Item neighbour(boolean up) {
        int i = up ? mgr.index + 1 : mgr.index - 1;
        if (i >= 0 && i < mgr.items.size()) return mgr.items.get(i);
        return null;
    }

    private void preparePeek(boolean up) {
        peekUp = up;
        peekPrepared = true;
        Item nb = mgr.current() == null ? null : neighbour(up);
        peekHasItem = nb != null;
        if (nb != null) {
            peekCover.setVisibility(VISIBLE);
            peekCover.setImageDrawable(null);       // never leave the previous preview on screen
            peekHintWanted = false;
            peekHint.setVisibility(GONE);
            peekLoadBadge.setVisibility(GONE);
            String pan = nb.author == null || nb.author.isEmpty() ? "" : nb.author;
            if (liveMode) peekAuthor.setText(pan.isEmpty() ? hostName() : pan);
            else peekAuthor.setText(pan.isEmpty() ? "未知作者" : pan);
            loadAvatar(nb, peekAvatar);
            String pti = nb.title == null ? "" : nb.title.trim();
            setPeekTitleText(pti);
            // v3.4: the right-hand 很赞 / 评论 buttons are fixed on screen, so the sliding preview no longer draws its own copy
            peekLikeIcon.setActive(store.isLiked(nb.key()));
            refreshPeekCounts(nb);
            peekLikeBar.setVisibility(INVISIBLE);
            if (nb.coverUrl != null && !nb.coverUrl.isEmpty()) ImageLoader.load(nb.coverUrl, peekCover, coverHeaders());
            else peekCover.setImageDrawable(null);
        } else {
            peekCover.setImageDrawable(null);
            peekAuthor.setText("");
            if (peekAvatar != null) { peekAvatar.setTag(""); peekAvatar.setImageResource(com.sanhe.sv.R.drawable.ic_default_avatar); }
            setPeekTitleText("");
            peekLikeIcon.setActive(false);
            refreshPeekCounts(null);
            peekLikeBar.setVisibility(INVISIBLE);
            if (up && mgr.loading) {
                // next batch on its way: spinner badge only, no words
                peekHintWanted = false;
                peekHint.setVisibility(GONE);
                peekLoadBadge.setVisibility(VISIBLE);
            } else {
                peekLoadBadge.setVisibility(GONE);
                peekHintWanted = true;
                peekHint.setVisibility(landscapeNow ? GONE : VISIBLE);
                if (up) {
                    if (mgr.error != null) peekHint.setText("加载失败\n松手重试");
                    else if (mgr.ended) peekHint.setText("暂时没有更多了\n松手刷新");
                    else peekHint.setText("松手加载下一个");
                } else {
                    peekHint.setText("已经是第一个了");
                }
            }
        }
    }

    private void updateDrag(float dy) {
        int h = getHeight();
        if (h <= 0) return;
        boolean up = dy < 0;
        if (!peekPrepared || up != peekUp) preparePeek(up);
        // v4.9: swipe started → warm the next 3 B站 clips' play urls right away (view→cid→playurl, cached)
        if (up && !liveMode && "bv".equals(platform) && !mobileBlocked && !mobileAsking && !needMobileConsent()) {
            int idx = mgr.index;
            for (int i = idx + 1; i <= idx + 3 && i < mgr.items.size(); i++) com.sanhe.sv.net.BiliApi.prefetchPlay(mgr.items.get(i));
        }
        float ty = dy;
        boolean can = up ? mgr.hasNext() : mgr.hasPrev();
        if (!can) ty *= 0.32f;                       // rubber band at the ends
        if (ty < -h) ty = -h;
        if (ty > h) ty = h;
        content.setTranslationY(ty);
        peekLayer.setTranslationY(up ? ty + h : ty - h);
        applyChromeSwipe(ty, h);
    }

    /** v4.1: keep the author capsule / title fixed on screen while content slides by ty, and DEEPEN the colour
     *  of the chrome as the swipe progresses (white -> deeper grey, icons and labels together); no fading/alpha. */
    private void applyChromeSwipe(float ty, int h) {
        if (h <= 0) return;
        if (landscapeNow) { clearChromeSwipe(); return; }
        float f = Math.min(1f, Math.abs(ty) / h);
        chromeFading = true;
        if (authorRow != null) authorRow.setTranslationY(-ty);
        // v4.7: the title box stays exactly where it is (no slide) and only fades out with the swipe
        // progress — colour thins to nothing (alpha -> 0), and comes back gradually when the drag returns.
        if (titleView != null) { titleView.setTranslationY(0); titleView.setAlpha(1f - f); }
        // the sliding preview no longer draws its own author / title (they are fixed above it)
        if (peekAuthorRow != null) peekAuthorRow.setAlpha(0f);
        if (peekTitle != null) peekTitle.setAlpha(0f);
        // quantise so the colour filter is only rebuilt when it visibly changes
        float q = Math.round(f * 40f) / 40f;
        darkenChrome(q);
    }

    /** v4.1: amount of extra depth (0 = normal, 1 = full). 1 -> RGB scaled to 55 % = ~45 % deeper. */
    private static final float CHROME_DEEPEN = 0.45f;
    private Paint[] chromePaints;
    private View[] chromeViews;

    private void darkenChrome(float q) {
        if (chromeViews == null) {
            // v4.7: the title box is not colour-deepened any more — it fades out by alpha instead
            chromeViews = new View[] { authorRow, likeBar, fixedBar, leftBar, rightFrame, liveCountView };
            chromePaints = new Paint[chromeViews.length];
            for (int i = 0; i < chromeViews.length; i++) chromePaints[i] = new Paint();
        }
        if (q <= 0.001f) {
            for (int i = 0; i < chromeViews.length; i++) {
                View v = chromeViews[i];
                if (v == null) continue;
                chromePaints[i].setColorFilter(null);
                if (v.getLayerType() != View.LAYER_TYPE_NONE) v.setLayerType(View.LAYER_TYPE_NONE, null);
            }
            return;
        }
        float s = 1f - CHROME_DEEPEN * q;
        ColorMatrix cm = new ColorMatrix();
        cm.setScale(s, s, s, 1f);
        android.graphics.ColorMatrixColorFilter cf = new android.graphics.ColorMatrixColorFilter(cm);
        for (int i = 0; i < chromeViews.length; i++) {
            View v = chromeViews[i];
            if (v == null) continue;
            Paint pt = chromePaints[i];
            pt.setColorFilter(cf);
            if (v.getLayerType() != View.LAYER_TYPE_HARDWARE) {
                v.setLayerType(View.LAYER_TYPE_HARDWARE, pt);
            } else if (android.os.Build.VERSION.SDK_INT >= 29) {
                v.setLayerPaint(pt);               // refresh the layer paint without rebuilding the layer
            } else {
                v.setLayerType(View.LAYER_TYPE_HARDWARE, pt);
            }
            v.invalidate();
        }
    }

    private void clearChromeSwipe() {
        if (!chromeFading) return;
        chromeFading = false;
        if (authorRow != null) { authorRow.setTranslationY(0); authorRow.setAlpha(1f); }
        if (titleView != null) { titleView.setTranslationY(0); titleView.setAlpha(1f); }   // v4.7: back to full opacity, never displaced
        if (likeBar != null) likeBar.setAlpha(1f);
        if (fixedBar != null) fixedBar.setAlpha(1f);
        if (leftBar != null) leftBar.setAlpha(1f);
        if (rightFrame != null && !uiHidden) rightFrame.setAlpha(1f);
        if (liveCountView != null) liveCountView.setAlpha(1f);
        if (peekAuthorRow != null) peekAuthorRow.setAlpha(1f);
        if (peekTitle != null) peekTitle.setAlpha(1f);
        darkenChrome(0f);
    }

    private void resetPosition() {
        clearChromeSwipe();
        content.setTranslationY(0);
        peekLayer.setTranslationY(getHeight());
        peekPrepared = false;
        peekCover.setImageDrawable(null);
        peekAuthor.setText("");
        setPeekTitleText("");
        peekLikeBar.setVisibility(INVISIBLE);
        peekHintWanted = false;
        peekHint.setVisibility(GONE);
        peekLoadBadge.setVisibility(GONE);
    }

    /** Slide the current page out and bring the neighbour (already rendered in peekLayer) in. */
    private void animateCommit(final int dir) {
        final int h = getHeight();
        if (h <= 0) { commitMove(dir); return; }
        animating = true;
        final DecelerateInterpolator dec = new DecelerateInterpolator(1.8f);
        content.animate().cancel();
        peekLayer.animate().cancel();
        final float from = content.getTranslationY();
        final float to = dir < 0 ? -h : h;
        final boolean up = dir < 0 || content.getTranslationY() < 0;
        android.animation.ValueAnimator va = android.animation.ValueAnimator.ofFloat(0f, 1f);
        va.setDuration(240);
        va.setInterpolator(dec);
        va.addUpdateListener(new android.animation.ValueAnimator.AnimatorUpdateListener() {
            @Override public void onAnimationUpdate(android.animation.ValueAnimator an) {
                float t = ((Float) an.getAnimatedValue()).floatValue();
                float ty = from + (to - from) * t;
                content.setTranslationY(ty);
                peekLayer.setTranslationY(peekLayer.getTranslationY() + (0f - peekLayer.getTranslationY()) * 0f);
                peekLayer.setTranslationY((up ? ty + h : ty - h) * (1f - t) + 0f * t);
                applyChromeSwipe(ty, h);
                // v4.9: the outgoing clip's progress line fades out with the slide instead of popping off at bind
                if (progressTrack != null && progressShown) progressTrack.setAlpha(Math.max(0f, 1f - t));
            }
        });
        va.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator an) {
                animating = false;
                commitMove(dir);
            }
        });
        va.start();
    }

    private void commitMove(int dir) {
        swipeAt = android.os.SystemClock.elapsedRealtime();   // v8.2: 「上滑→出首帧」计时起点
        content.animate().cancel();
        peekLayer.animate().cancel();
        if (dir < 0) mgr.next(); else mgr.prev();
        userPaused = false;
        showingKey = null;               // force rebind to the new clip
        resetPosition();
        render();
        refreshPrefetch();
        if (mgr.manual && mgr.aheadLookahead) mgr.ensurePrefetch();   // v3.7: 开下一间时同时预取下一批直播
        // v3.2: live rooms never load ahead — the next batch is only requested in settle()/goNext()
        // when the viewer actually swipes up from the last queued room.
        if (dir < 0 && !mgr.manual) mgr.ensurePrefetch();
    }

    /** Ease back to the current clip (with a little overshoot bounce). */
    private void springBack() {
        final int h = getHeight();
        if (h <= 0) { resetPosition(); return; }
        animating = true;
        final float toPeek = peekUp ? h : -h;
        final OvershootInterpolator ov = new OvershootInterpolator(1.2f);
        content.animate().cancel();
        peekLayer.animate().cancel();
        final float from = content.getTranslationY();
        final float peekFrom = peekLayer.getTranslationY();
        final boolean up = from < 0;
        android.animation.ValueAnimator va = android.animation.ValueAnimator.ofFloat(0f, 1f);
        va.setDuration(260);
        va.setInterpolator(ov);
        va.addUpdateListener(new android.animation.ValueAnimator.AnimatorUpdateListener() {
            @Override public void onAnimationUpdate(android.animation.ValueAnimator an) {
                float t = ((Float) an.getAnimatedValue()).floatValue();
                float ty = from + (0f - from) * t;
                content.setTranslationY(ty);
                peekLayer.setTranslationY(peekFrom + (toPeek - peekFrom) * t);
                applyChromeSwipe(ty, h);
            }
        });
        va.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator an) {
                animating = false;
                resetPosition();
            }
        });
        va.start();
    }

    private void settle(float vy) {
        int h = getHeight();
        if (h <= 0) { resetPosition(); return; }
        float off = content.getTranslationY();
        if (Math.abs(off) < 1f) { resetPosition(); return; }
        boolean up = off < 0;
        float dist = Math.abs(off);
        float fling = 900f;                                   // px / s
        boolean commit = dist > h * 0.16f || (up ? vy < -fling : vy > fling);
        if (up && vy > fling) commit = false;                 // flicked back
        if (!up && vy < -fling) commit = false;
        if (!commit) { springBack(); return; }
        if (up) {
            if (mgr.hasNext()) {
                animateCommit(-1);
            } else {
                // nothing loaded in that direction yet: keep the placeholder revealed
                // while the next batch loads, then glide on to it automatically.
                pendingAdvance = true;
                if (!mgr.loading) {
                    if (mgr.error != null || mgr.ended) retryFeed();
                    else if (mgr.manual) mgr.demandMore();
                    else mgr.ensurePrefetch();
                }
                springBack();
            }
        } else {
            if (mgr.hasPrev()) animateCommit(1); else springBack();
        }
    }

    // ---------------- long-press copy (v3.3) ----------------
    private float lpX = 0, lpY = 0;
    private boolean lpFired = false;
    private MotionEvent lpDownEv = null;
    private final Runnable lpRun = new Runnable() { @Override public void run() {
        if (lpFired || !visible || dragging || scrubActive || animating || zooming) return;
        String text = null;
        boolean onTitle = titleView != null && titleView.getVisibility() == VISIBLE && pointIn(titleView, lpX, lpY);
        boolean onAuthor = authorRow != null && authorRow.getVisibility() == VISIBLE && pointIn(authorRow, lpX, lpY);
        if (onTitle) {
            text = plain(titleView.getText());
        } else if (onAuthor) {
            text = plain(authorView.getText());
        }
        if (text != null && !text.isEmpty()) {
            lpFired = true;
            copyText(text);                                  // v5.0: 长按复制不再震动（只弹「文字已复制」提示）
            // drop any child's press so no click fires on finger-up
            if (lpDownEv != null) {
                try {
                    MotionEvent cancel = MotionEvent.obtain(lpDownEv);
                    cancel.setAction(MotionEvent.ACTION_CANCEL);
                    sendCancelToChild(cancel);
                    cancel.recycle();
                } catch (Throwable ignored) {}
            }
            return;
        }
        // v4.4: long press on the picture itself (not on the caption, capsule or a button) = 2.5x while held
        if (onTitle || onAuthor) return;
        if (!canBoost()) return;
        lpFired = true;
        startBoost();
        if (lpDownEv != null) {
            try {
                MotionEvent cancel = MotionEvent.obtain(lpDownEv);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                sendCancelToChild(cancel);
                cancel.recycle();
            } catch (Throwable ignored) {}
        }
    }};

    private boolean syntheticCancel = false;
    private void sendCancelToChild(MotionEvent cancel) {
        // v8.5: 这份合成的 ACTION_CANCEL 只给子控件；若没有子控件接住，super.dispatchTouchEvent 会把它回灌到
        // 本页 onTouchEvent，和真的抬手一样立刻结束长按倍速（日志里 show 后 2ms 就 fingerUP_boost）。
        syntheticCancel = true;
        try { super.dispatchTouchEvent(cancel); } catch (Throwable ignored) {} finally { syntheticCancel = false; }
    }

    private static String plain(CharSequence cs) {
        if (cs == null) return "";
        String t = cs.toString().trim();
        return t;
    }

    private boolean pointIn(View v, float x, float y) {
        if (v == null) return false;
        int[] a = new int[2], b = new int[2];
        v.getLocationInWindow(a);
        getLocationInWindow(b);
        float wx = b[0] + x, wy = b[1] + y;
        return wx >= a[0] && wx <= a[0] + v.getWidth() && wy >= a[1] && wy <= a[1] + v.getHeight();
    }

    private void copyText(String text) {
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager) getContext().getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("text", text));
            toast("文字已复制");
        } catch (Throwable t) {
            toast("复制失败");
        }
    }

    private void cancelLp() {
        removeCallbacks(lpRun);
        if (lpDownEv != null) { try { lpDownEv.recycle(); } catch (Throwable ignored) {} lpDownEv = null; }
    }

    @Override public boolean dispatchTouchEvent(MotionEvent e) {
        final int action = e.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            cancelLp();
            lpFired = false;
            lpX = e.getX(); lpY = e.getY();
            lpDownEv = MotionEvent.obtain(e);
            if (visible) {
                postDelayed(lpRun, ViewConfiguration.getLongPressTimeout() + 60);
            }
        } else if (action == MotionEvent.ACTION_MOVE) {
            if (!lpFired && (Math.abs(e.getX() - lpX) > touchSlop || Math.abs(e.getY() - lpY) > touchSlop)) cancelLp();
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            cancelLp();
            speedHolding = false;                                   // v6.7
            if (boosting) stopBoost();                              // v4.4: finger lifted -> back to 1x from the current position
            if (lpFired) {
                lpFired = false;
                if (action == MotionEvent.ACTION_UP) return true;   // swallow: no click / pause after a copy or a speed boost
            }
        } else if (action == MotionEvent.ACTION_POINTER_DOWN) {
            cancelLp();                                            // second finger = pinch, not a copy
            if (boosting) stopBoost();                             // v6.7: 第二根手指落下 = 不再算长按倍速
            speedHolding = false;
        }
        return super.dispatchTouchEvent(e);
    }

    // ---------------- gestures ----------------
    /** v5.6: 左右按钮列 / 底部图标栏 上滑、下滑时把事件转到这里，走和视频画面一样的拖动逻辑。 */
    private final SwipeForward.Target swipeTarget = new SwipeForward.Target() {
        @Override public void onSwipeForward(MotionEvent e) { FeedPage.this.onTouchEvent(e); }
    };

    /** v5.6: entry used by the host's bottom platform-icon row to forward a vertical swipe into this feed. */
    public void onSwipeForward(MotionEvent e) { if (e != null) onTouchEvent(e); }

    @Override public boolean onInterceptTouchEvent(MotionEvent e) {
        if (e.getPointerCount() >= 2) return true;         // a second finger anywhere = pinch zoom, not a button press
        return super.onInterceptTouchEvent(e);
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        final int action = e.getActionMasked();
        if (syntheticCancel) return true;   // v8.5: 自己合成的取消事件不算松手，长按倍速继续
        // two or more fingers = pinch zoom on the video; never a swipe or a tap
        if (e.getPointerCount() >= 2) {
            if (!zooming) {
                zooming = true;
                lastSpan = 0f;
                zoomHasFocus = false;
                pendingAdvance = false;
                if (dragging) { dragging = false; resetPosition(); }
                if (vt != null) { vt.recycle(); vt = null; }
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);   // v7.8: pinch owns the gesture
            }
            if (animating) return true;
            if (peekPrepared) resetPosition();
            pinchTouch(e);
            return true;
        }
        if (zooming) {
            // one finger already lifted (or left over): swallow the rest of this gesture until everything is up
            lastSpan = 0f;
            zoomHasFocus = false;
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                zooming = false;
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                video.settleZoom();               // v7.8: fingers up -> ease back if only slightly zoomed
                updateZoomUi();
                if (zoomResetBtn != null) zoomResetBtn.postDelayed(zoomUiSync, 170);
            }
            return true;
        }
        if (action == MotionEvent.ACTION_DOWN) {
            if (animating) return true;                    // let the settle animation finish
            downX = e.getX(); downY = e.getY(); downT = System.currentTimeMillis();
            dragging = false;
            pendingAdvance = false;
            titleScrollDrag = false;
            scrubActive = false;
            downOnAuthor = authorRow != null && authorRow.getVisibility() == VISIBLE && pointIn(authorRow, downX, downY);
            if (boosting) stopBoost();
            if (titleCanScroll() && pointIn(titleView, downX, downY)) {   // v3.5: drag inside a very long unfolded caption
                titleScrollDrag = true;
                titleScrollStartY = downY;
                titleScrollLastY = downY;
            }
            if (vt == null) vt = VelocityTracker.obtain();
            vt.clear();
            vt.addMovement(e);
            return true;
        }
        if (action == MotionEvent.ACTION_MOVE) {
            if (speedHolding) return true;                  // v6.7: 长按倍速中 —— 手指上下滑不带动画面、不触发切换
            if (titleScrollDrag) {
                float ny = e.getY();
                titleView.scrollBy(0, Math.round(titleScrollLastY - ny));
                titleScrollLastY = ny;
                return true;
            }
            if (vt != null) vt.addMovement(e);
            if (animating) return true;
            float dx = e.getX() - downX, dy = e.getY() - downY;
            // v4.4: horizontal drag on the picture = drag the progress line (never a swipe, a dim or a pause)
            if (!scrubActive && !dragging && canScrub() && Math.abs(dx) > touchSlop && Math.abs(dx) > Math.abs(dy) * 1.2f) {
                scrubActive = true;
                scrubStartPct = progressPct;
                scrubPct = progressPct;
                scrubDurMs = video.getDurationMs();
                revealProgressBar(false);
            }
            if (scrubActive) { updateScrub(dx); updateLandBar(); return true; }
            if (!dragging && Math.abs(dy) > touchSlop && Math.abs(dy) > Math.abs(dx) * 1.2f) {
                dragging = true;
                peekPrepared = false;
                if (userPaused) { resumeFromPause(); }
            }
            if (dragging) updateDrag(dy);
            return true;
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            if (speedHolding) {                             // v6.7: 倍速松手 —— 不做位移结算、不切视频，直接回到普通状态
                speedHolding = false;
                dragging = false;
                scrubActive = false;
                downOnAuthor = false;
                titleScrollDrag = false;
                if (vt != null) { try { vt.recycle(); } catch (Throwable ignored) {} vt = null; }
                hideHint("fingerUP_boost");
                if (boosting) stopBoost();
                return true;
            }
            float dx = e.getX() - downX, dy = e.getY() - downY;
            long dt = System.currentTimeMillis() - downT;
            if (titleScrollDrag) {
                titleScrollDrag = false;
                if (vt != null) { try { vt.recycle(); } catch (Throwable ignored) {} vt = null; }
                if (action == MotionEvent.ACTION_UP && Math.abs(dy) < touchSlop && dt < 350) toggleTitleExpand();
                return true;
            }
            float vy = 0;
            if (vt != null) {
                vt.addMovement(e);
                vt.computeCurrentVelocity(1000);
                vy = vt.getYVelocity();
                vt.recycle();
                vt = null;
            }
            if (scrubActive) {                                 // v4.4: finger up = seek to the chosen position
                scrubActive = false;
                updateLandBar();
                if (action == MotionEvent.ACTION_UP && scrubDurMs > 0) {
                    int target = (int) (scrubDurMs * (scrubPct / 1000f));
                    video.seekToMs(target);
                    lastPosMs = target;
                    hideHint();
                } else {
                    setProgress(scrubStartPct);                // cancelled: the bar goes back where it was
                    hideHint();
                }
                return true;
            }
            if (dragging) {
                dragging = false;
                if (action == MotionEvent.ACTION_CANCEL) springBack(); else settle(vy);
            } else if (action == MotionEvent.ACTION_UP) {
                if (Math.abs(dx) < touchSlop && Math.abs(dy) < touchSlop && dt < 350) {
                    if (downOnAuthor) {
                        openAuthor();                     // v4.4: tap on the author capsule → that author's works list (never play/pause)
                    } else if (titleView != null && titleView.getVisibility() == VISIBLE && pointIn(titleView, e.getX(), e.getY())) {
                        toggleTitleExpand();               // v3.5: tap the caption → unfold / fold it (never a pause tap)
                    } else if (mgr.current() != null) togglePause();
                }
            }
            downOnAuthor = false;
            return true;
        }
        return super.onTouchEvent(e);
    }

    // ---------------- v4.4: caption under the capsule + 2.5x hold + drag-to-seek ----------------
    private void showHint(String text) {
        if (hintView == null) return;
        hintView.animate().cancel();
        hintView.setText(text);
        hintView.setAlpha(1f);
        try {
            if (hintView.getParent() instanceof android.view.ViewGroup) {
                android.view.ViewGroup pg = (android.view.ViewGroup) hintView.getParent();
                if (pg.indexOfChild(hintView) != pg.getChildCount() - 1) hintView.bringToFront();   // v8.4: 提到最上层
            }
            hintView.setElevation(dp(20));
        } catch (Throwable ignored) {}
        if (hintView.getVisibility() != VISIBLE) hintView.setVisibility(VISIBLE);
        layoutHintNow();     // v8.5: 立刻量实际宽高 + 摆好位置，不等下一帧布局（以前 show 当下 w/h=0）
        // 移除每次拖动进度都打 hint 调试日志的语句（拖动 1 秒会刷几百行，淹没并挤掉真正的错误日志）
    }

    /** v8.5: 提示条按当前文案立即测量、写成固定像素宽高、并当场 layout 到顶部居中位置（不依赖下一帧布局）。 */
    private void layoutHintNow() {
        if (hintView == null) return;
        try {
            int maxW = content != null && content.getWidth() > 0 ? content.getWidth() - dp(24)
                    : (getWidth() > 0 ? getWidth() - dp(24) : dp(360));
            if (maxW <= 0) maxW = dp(360);
            hintView.measure(MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(dp(64), MeasureSpec.AT_MOST));
            int mw = hintView.getMeasuredWidth(), mh = hintView.getMeasuredHeight();
            if (mw <= 0 || mh <= 0) return;
            LayoutParams lp = (LayoutParams) hintView.getLayoutParams();
            if (lp.width != mw || lp.height != mh) {
                lp.width = mw; lp.height = mh;
                hintView.setLayoutParams(lp);
            }
            android.view.View parent = (android.view.View) hintView.getParent();
            int pw = parent != null ? parent.getWidth() - parent.getPaddingLeft() - parent.getPaddingRight() : 0;
            int left = pw > 0 ? (pw - mw) / 2 + parent.getPaddingLeft() : 0;
            int top = Math.max(0, lp.topMargin);
            hintView.layout(left, top, left + mw, top + mh);
            hintView.invalidate();
        } catch (Throwable ignored) {}
    }

    private void hideHint(String why) {
        if (hintView == null) return;
        hintView.animate().cancel();
        if (hintView.getVisibility() != GONE) {
            hintView.setVisibility(GONE);
            try { com.sanhe.sv.diag.Diag.dlog("app", "hint", "hide why=" + why + " boosting=" + boosting + " speedHold=" + speedHolding + " scrub=" + scrubActive); } catch (Throwable ignored) {}
        }
    }
    private void hideHint() { hideHint(""); }

    /** Drops every transient hint state (new clip, landscape, leaving the page). */
    private void clearHintState() {
        if (boosting && video != null) { try { video.setSpeed(1f); } catch (Throwable ignored) {} }
        boosting = false;
        speedHolding = false;                           // v6.7
        scrubActive = false;
        scrubPct = 0; scrubStartPct = 0; scrubDurMs = 0;   // v4.7: a drag-to-seek never carries over to the next clip
        hideHint();
    }

    private boolean canBoost() {
        // 横屏全屏同样支持长按 2.5x 倍速，松手恢复 1x
        return !liveMode && video != null && mgr != null && mgr.current() != null
                && frameShown && !userPaused && !blocked() && !zooming;
    }

    /** Long press on the picture: 2.5x until the finger lifts. */
    private void startBoost() {
        if (!canBoost()) {
            try { com.sanhe.sv.diag.Diag.dlog("app", "hint", "boost denied live=" + liveMode + " land=" + landscapeNow + " frame=" + frameShown
                    + " paused=" + userPaused + " blocked=" + blocked() + " zooming=" + zooming + " cur=" + (mgr != null && mgr.current() != null) + " video=" + (video != null)); } catch (Throwable ignored) {}
            return;
        }
        boosting = true;
        speedHolding = true;                            // v6.7: 从这一刻到松手，上下滑一律不响应
        video.setSpeed(BOOST_SPEED);
        showHint("2.5x 倍速播放中");
        try { com.sanhe.sv.diag.Diag.dlog("app", "hint", "boost start speed=" + BOOST_SPEED); } catch (Throwable ignored) {}
        try { performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS); } catch (Throwable ignored) {}
    }

    /** Finger lifted / gesture cancelled: back to 1x, playback continues from where it is. */
    private void stopBoost() {
        speedHolding = false;                           // v6.7: 松手即恢复上下滑
        if (!boosting) return;
        boosting = false;
        if (video != null) video.setSpeed(1f);
        if (!scrubActive) hideHint();
    }

    private boolean canScrub() {
        return !liveMode && video != null && mgr != null && mgr.current() != null
                && frameShown && video.getDurationMs() > 0;
    }

    /** dx = horizontal travel since the finger went down; the line follows in real time, nothing is seeked yet. */
    private void updateScrub(float dx) {
        float span = Math.max(1f, getWidth() * SCRUB_SPAN);
        int pct = scrubStartPct + Math.round(dx / span * 1000f);
        if (pct < 0) pct = 0;
        if (pct > 1000) pct = 1000;
        if (pct == scrubPct) return;
        scrubPct = pct;
        setProgress(pct);
        int pos = (int) (scrubDurMs * (pct / 1000f));
        showHint(fmtTime(pos) + " / " + fmtTime(scrubDurMs));
    }

    private static String fmtTime(int ms) {
        if (ms < 0) ms = 0;
        int sec = ms / 1000;
        return String.format(java.util.Locale.US, "%02d:%02d", sec / 60, sec % 60);
    }

    private void togglePause() {
        if (mobileAsking) return;
        if (mobileBlocked) {
            // held by the mobile-data guard (answered 否 or never answered): tapping the clip asks again
            askMobile();
            return;
        }
        if (userPaused) {
            if (needMobileConsent()) { askMobile(); return; }   // v4.9: resuming is a new playback → ask first
            resumeFromPause();
        } else pauseByUser();
    }

    /** Paused: no caption at the bottom, just a translucent play badge in the middle of the clip. */
    private void pauseByUser() {
        userPaused = true;
        video.pause();
        moreText.setVisibility(GONE);
        updateLoadingBadge();
        updatePauseUi();     // v8.5: 暂停徽标的入场动效统一在 updatePauseUi 里做（带一点回弹）
    }

    // ---------------- v8.5: 「视频源」面板打开 / 取消时的暂停与续播 ----------------
    /** 面板打开 -> 暂停当前视频（没在播 / 用户已经手动暂停 / 被流量守卫挡住时什么都不做）。 */
    public void hideAuthorRow() { if (authorRow != null) authorRow.setVisibility(GONE); }
    public void pauseForSourceMenu() {
        if (isXgCatalogShowing()) { menuPausedByUs = false; return; }
        if (!visible || mgr == null || mgr.current() == null) return;
        if (userPaused || blocked() || videoError) return;
        boolean was = false;
        try { was = video.isPlaying(); } catch (Throwable ignored) {}
        menuPausedByUs = true;                      // 正在缓冲也先记下：面板期间 prepared 后不会自己起播
        try { video.pause(); } catch (Throwable ignored) {}
        try { com.sanhe.sv.diag.Diag.dlog("play", "menuPause", platform + " key=" + showingKey + " at=" + lastPosMs + "ms wasPlaying=" + was + " now=" + video.isPlaying()); } catch (Throwable ignored) {}
    }

    /** 面板取消（关闭）-> 如果这次暂停是面板造成的，就接着播；用户自己按的暂停保持暂停。 */
    public void resumeAfterSourceMenu() {
        if (isXgCatalogShowing()) { menuPausedByUs = false; return; }
        if (!menuPausedByUs) return;
        menuPausedByUs = false;
        if (!visible || userPaused || blocked() || needMobileConsent() || mgr == null || mgr.current() == null) {
            try { com.sanhe.sv.diag.Diag.dlog("play", "menuResume skip", platform + " visible=" + visible + " userPaused=" + userPaused
                    + " blocked=" + blocked() + " consent=" + needMobileConsent()); } catch (Throwable ignored) {}
            return;
        }
        try { video.play(); } catch (Throwable ignored) {}
        armResumeCheck();
        try { com.sanhe.sv.diag.Diag.dlog("play", "menuResume", platform + " key=" + showingKey + " at=" + lastPosMs + "ms playing=" + video.isPlaying()); } catch (Throwable ignored) {}
    }

    /** 确认切换源：丢掉「面板暂停」标记（旧页面随后 onHide，新源 onShow 自己起播）。 */
    public void clearMenuPause() {
        if (menuPausedByUs) { menuPausedByUs = false; try { com.sanhe.sv.diag.Diag.dlog("play", "menuPause cleared", platform + " key=" + showingKey); } catch (Throwable ignored) {} }
    }

    private void resumeFromPause() {
        if (blocked()) return;
        if (needMobileConsent()) { askMobile(); return; }
        userPaused = false;
        updatePauseUi();     // v8.5: 播放徽标退场动效（缩小 + 淡出）也在这里做，不再瞬间隐藏
        video.play();
        refreshMoreText();
        updateLoadingBadge();
    }

    /**
     * v3.0: pause mark follows the same rule as the loading spinner — in portrait on the host's
     * bottom platform-icon row (on the selected icon) instead of the middle of the picture;
     * landscape hides that row, so the badge sits bottom-centre there. Pages without the row
     * (author / search / dialog) also use the bottom-centre spot.
     */
    private void updatePauseUi() {
        syncXgResumeBtn();
        if (isXgCatalogShowing() || isXgFullPlayMode()) {
            if (host != null) host.onPausedState(false);
            playBadgeShown = false;
            if (playOverlay != null) { hidePlayBadgeNow(); playOverlay.setVisibility(GONE); }
            return;
        }
        boolean paused = userPaused && mgr != null && mgr.current() != null;
        boolean hostSlot = host != null && host.showsLoadingInIconBar() && !landscapeNow;
        if (host != null) host.onPausedState(visible && paused && !landscapeNow);
        if (playOverlay == null) return;
        boolean show = paused && !hostSlot && visible;
        if (show) {
            LayoutParams polp = (LayoutParams) playOverlay.getLayoutParams();
            int g = landscapeNow ? Gravity.CENTER : (Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            int bm = landscapeNow ? 0 : (bottomInset + dp(16));
            if (polp.gravity != g || polp.topMargin != 0 || polp.bottomMargin != bm) {
                polp.gravity = g;
                polp.topMargin = 0;
                polp.bottomMargin = bm;
                playOverlay.setLayoutParams(polp);
            }
            if (!playBadgeShown) { playBadgeShown = true; animatePlayBadgeIn(); }
        } else if (playBadgeShown || playOverlay.getVisibility() == VISIBLE) {
            if (playBadgeShown) { playBadgeShown = false; animatePlayBadgeOut(); }
            else hidePlayBadgeNow();
        }
            syncXgResumeBtn();
    }


    private void animatePlayBadgeIn() {
        if (playOverlay == null) return;
        try {
            playOverlay.animate().cancel();
            playOverlay.setPivotX(dp(42)); playOverlay.setPivotY(dp(42));
            playOverlay.setVisibility(VISIBLE);
            playOverlay.setAlpha(0f);
            playOverlay.setScaleX(0.35f); playOverlay.setScaleY(0.35f); playOverlay.setRotation(-18f);
            playOverlay.animate().alpha(1f).scaleX(1f).scaleY(1f).rotation(0f).setDuration(320L)
                    .setInterpolator(new OvershootInterpolator(1.9f)).start();
            com.sanhe.sv.diag.Diag.dlog("play", "badge", "in " + platform + " hostSlot=" + (host != null && host.showsLoadingInIconBar() && !landscapeNow) + " land=" + landscapeNow);
        } catch (Throwable ignored) {}
    }

    /** 播放：徽标缩到 0.6 倍并淡出，结束后才真正隐藏。 */
    private void animatePlayBadgeOut() {
        if (playOverlay == null) return;
        try {
            playOverlay.animate().cancel();
            playOverlay.setPivotX(dp(42)); playOverlay.setPivotY(dp(42));
            if (playOverlay.getVisibility() != VISIBLE) { hidePlayBadgeNow(); return; }
            playOverlay.animate().alpha(0f).scaleX(1.45f).scaleY(1.45f).rotation(12f).setDuration(260L)
                    .setInterpolator(new android.view.animation.AccelerateInterpolator(1.6f))
                    .withEndAction(new Runnable() { @Override public void run() {
                        if (!playBadgeShown && playOverlay != null) hidePlayBadgeNow();
                    } }).start();
            com.sanhe.sv.diag.Diag.dlog("play", "badge", "out " + platform + " paused=" + userPaused + " vis=" + visible);
        } catch (Throwable ignored) {}
    }

    /** 立刻隐藏徽标（不带动画）并恢复初始透明度/缩放，供下次入场用。 */
    private void hidePlayBadgeNow() {
        if (playOverlay == null) return;
        try {
            playOverlay.animate().cancel();
            playOverlay.setVisibility(GONE);
            playOverlay.setAlpha(1f);
            playOverlay.setScaleX(1f); playOverlay.setScaleY(1f);
        } catch (Throwable ignored) {}
    }

    private void setPausedUi(boolean paused) {
        updatePauseUi();
    }

    public void goNext() {
        if (animating || dragging) return;
        if (mgr.hasNext()) {
            preparePeek(true);
            content.setTranslationY(0);
            peekLayer.setTranslationY(getHeight());
            animateCommit(-1);
            return;
        }
        if (mgr.loading) return;
        // nothing loaded ahead yet: show the spinner badge and glide on automatically once it arrives
        pendingAdvance = true;
        if (mgr.manual && mgr.error == null && !mgr.ended) mgr.demandMore(); else retryFeed();
        updateLoadingBadge();
        render();
    }

    public void goPrev() {
        if (animating || dragging) return;
        if (mgr.hasPrev()) {
            preparePeek(false);
            content.setTranslationY(0);
            peekLayer.setTranslationY(getHeight());
            animateCommit(1);
        }
    }

    // ---------------- actions ----------------
    private void doLike() {
        final Item it = mgr.current(); if (it == null) { if ("xhs".equals(platform)) toast("小红书暂未开放"); return; }
        boolean liked = store.toggleLike(it);
        likeIcon.setActive(liked);
        refreshCounts(it);
        if (liked) {
            popIcon(likeIcon, likeIcon.getParent() instanceof View ? (View) likeIcon.getParent() : likeIcon, 1.45f);
            burstFrom(likeIcon, true);
            // v17.7: 点赞不再弹气泡
        } else {
            View cell = likeIcon.getParent() instanceof View ? (View) likeIcon.getParent() : likeIcon;
            cell.animate().cancel(); cell.setScaleX(1f); cell.setScaleY(1f);
        }
    }

    private void doDislike() {
        final Item it = mgr.current(); if (it == null) { if ("xhs".equals(platform)) toast("小红书暂未开放"); return; }
        store.markDislike(it);
        dislikeIcon.setActive(true);
        likeIcon.setActive(false);
        popIcon(dislikeIcon, dislikeIcon.getParent() instanceof View ? (View) dislikeIcon.getParent() : dislikeIcon, 1.5f);
        burstFrom(dislikeIcon, false);
        showLikeToastAboveIcon("不推荐");   // v7.8: 用户要求「垃圾」提示改成「不推荐」，和「赞啦」一样显示在点赞图标正上方
        main.postDelayed(new Runnable() { @Override public void run() {
            if (mgr.current() == it) goNext();
        }}, 320);
    }

    /** Quick pop-out / spring-back on the tapped button, plus a playful wiggle. */
    private void popIcon(final IconView icon, final View cell, final float peak) {
        icon.setPivotX(icon.getWidth() / 2f);
        icon.setPivotY(icon.getHeight() / 2f);
        cell.setPivotX(cell.getWidth() / 2f);
        cell.setPivotY(cell.getHeight() / 2f);
        cell.animate().cancel();
        cell.setScaleX(0.72f); cell.setScaleY(0.72f);
        cell.animate().scaleX(peak).scaleY(peak).setDuration(130)
                .setInterpolator(new DecelerateInterpolator(2f))
                .withEndAction(new Runnable() { @Override public void run() {
                    cell.animate().scaleX(1f).scaleY(1f).setDuration(260)
                            .setInterpolator(new OvershootInterpolator(2.6f)).start();
                }}).start();
        icon.animate().cancel();
        icon.setRotation(0f);
        float wig = "xhs".equals(platform) ? 0f : 10f;
        if (wig > 0) {
            icon.animate().rotationBy(-wig).setDuration(70).withEndAction(new Runnable() { @Override public void run() {
                icon.animate().rotationBy(wig * 2).setDuration(110).withEndAction(new Runnable() { @Override public void run() {
                    icon.animate().rotationBy(-wig).setDuration(90).withEndAction(new Runnable() { @Override public void run() {
                        icon.setRotation(0f);
                    }}).start();
                }}).start();
            }}).start();
        }
    }

    /** Spray hearts (like) or brown blobs (dislike) from the centre of the tapped icon. */
    private void burstFrom(View anchor, boolean like) {
        if (burstView == null) return;
        int[] a = new int[2], b = new int[2];
        anchor.getLocationInWindow(a);
        burstView.getLocationInWindow(b);
        float cx = a[0] - b[0] + anchor.getWidth() / 2f;
        float cy = a[1] - b[1] + anchor.getHeight() / 2f;
        burstView.burst(cx, cy, like);
    }

    /**
     * v7.8: 「赞啦」 pops up right above the like icon — horizontally centred on the icon, its bottom
     * edge a few dp above the icon's top edge; fades in, holds briefly, fades out. Positioned in this
     * page's own coordinates from the icon's live location, so it follows the column wherever it sits.
     */
    private void showLikeToastAboveIcon(String text) {
        if (likeToastView == null || likeIcon == null) return;
        if (text != null) likeToastView.setText(text);
        int w = likeToastView.getWidth(), h = likeToastView.getHeight();
        if (w == 0 || h == 0) {
            likeToastView.measure(MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            w = likeToastView.getMeasuredWidth(); h = likeToastView.getMeasuredHeight();
        }
        int[] a = new int[2], b = new int[2];
        likeIcon.getLocationInWindow(a);
        getLocationInWindow(b);
        int cx = a[0] - b[0] + likeIcon.getWidth() / 2;      // like icon centre (this page's coordinates)
        int iconTop = a[1] - b[1];                           // like icon top edge
        int left = cx - w / 2;
        int minLeft = dp(4), maxLeft = Math.max(minLeft, getWidth() - w - dp(4));
        if (left < minLeft) left = minLeft;
        if (left > maxLeft) left = maxLeft;
        int top = iconTop - h - dp(8);                       // 8dp above the icon
        if (top < dp(4)) top = dp(4);
        LayoutParams lp = (LayoutParams) likeToastView.getLayoutParams();
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.leftMargin = left; lp.topMargin = top;
        likeToastView.setLayoutParams(lp);
        likeToastView.animate().cancel();
        if (likeToastHideRun != null) removeCallbacks(likeToastHideRun);
        likeToastView.setVisibility(VISIBLE);
        likeToastView.setAlpha(0f);
        likeToastView.animate().alpha(1f).setDuration(110).start();
        likeToastHideRun = new Runnable() { @Override public void run() {
            if (likeToastView == null) return;
            likeToastView.animate().cancel();
            likeToastView.animate().alpha(0f).setDuration(190).withEndAction(new Runnable() { @Override public void run() {
                if (likeToastView != null && likeToastView.getAlpha() <= 0.01f) likeToastView.setVisibility(GONE);
            }}).start();
        }};
        postDelayed(likeToastHideRun, 750);
    }

    /** "很赞" / "评论" show the real number when the feed gave us one (> 0), otherwise the plain word. */
    private void refreshCounts(Item it) { applyCounts(likeLabel, commentLabel, it); }
    private void refreshPeekCounts(Item it) { applyCounts(peekLikeLabel, peekCommentLabel, it); }

    private void applyCounts(TextView lk, TextView cm, Item it) {
        if (lk != null) {
            long n = it == null ? -1 : it.diggCount;
            if (n > 0) {
                if (it != null && store.isLiked(it.key())) n += 1;
                lk.setText(fmtCount(n));
            } else {
                lk.setText("很赞");
            }
        }
        if (cm != null) {
            long n = it == null ? -1 : it.commentCount;
            cm.setText(n > 0 ? fmtCount(n) : "评论");
        }
    }

    /** 345 -> "345", 12345 -> "1.2万", 123456789 -> "1.2亿". */
    static String fmtCount(long n) {
        if (n < 10000) return String.valueOf(n);
        if (n < 100000000L) return trimZero(n / 10000.0) + "万";
        return trimZero(n / 100000000.0) + "亿";
    }

    private static String trimZero(double v) {
        String s = String.format(java.util.Locale.US, "%.1f", v);
        if (s.endsWith(".0")) s = s.substring(0, s.length() - 2);
        return s;
    }

    private void doComment() {
        if (!"dy".equals(platform) || liveMode) return;         // 快手 / B站评论暂未接入，入口已去掉；直播也没有评论
        final Item it = mgr.current();
        if (it == null) {
            if ("xhs".equals(platform)) toast("小红书暂未开放");
            return;
        }
        if (it.commentCount == 0) { toast("这条还没有评论"); return; }
        // v8.0: 打开评论区时暂停当前视频，评论区关闭（关弹窗/返回）后从原位置继续播放
        final boolean wasPlaying = !userPaused && video != null && video.isPlaying();
        if (wasPlaying) { try { video.pause(); } catch (Throwable ignored) {} }
        CommentsDialog.show(getContext(), platform, it, dyApi, ksApi, new Runnable() { @Override public void run() {
            if (wasPlaying && visible && !userPaused && !blocked() && video != null) {
                try { video.play(); } catch (Throwable ignored) {}
            }
            com.sanhe.sv.diag.Diag.log("Feed", "comment closed resume=" + wasPlaying);
        } });
    }

    private void toast(String s) { Toast.makeText(getContext(), s, Toast.LENGTH_SHORT).show(); }
}
