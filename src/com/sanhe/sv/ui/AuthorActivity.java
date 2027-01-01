package com.sanhe.sv.ui;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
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
import java.util.Map;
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

    // v6.7: author header (cover + avatar + nickname + account + stats card + signature + tags + 作品/喜欢 tabs)
    private ImageView hCover;
    private CircleImageView hAvatar;
    private FrameLayout headerWrap, headerAvatar;   // v6.9: 头部叠层 + 头像圆环
    private int headerCoverH;
    private TextView hNick, hAccount, hAccountId, hCopy, hSign, hMore, hVerify, hStatLikes, hStatFollowing, hStatFollowers;
    private TextView hStatLikesL, hStatFollowingL, hStatFollowersL;
    private View hStatsCard, hStatsDiv1, hStatsDiv2, hTagsRow, hSignRow;
    private LinearLayout hTags;
    private TextView hTabWorks, hTabLikes;
    private View hIndWorks, hIndLikes;
    // v6.8: 「分类」按钮（作者作品带标签时才显示）+ 类别菜单
    private TextView hCatBtn;
    private android.app.AlertDialog catDialog;
    private boolean catActive = false;
    private View headerView;
    private String avatarUrl = "";
    private com.sanhe.sv.model.AuthorProfile profile;
    private boolean likedTab = false;
    private boolean headerIsWhite = false;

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
        // v7.7: overridePendingTransition(enterAnim, exitAnim) 的第一个参数是「进来的页面（下面的列表）」，
        // 第二个是「退出的本页」。之前两个参数写反了 —— 本页只轻微右移、下面的列表却滑出去了。
        // 正确：本页从左往右滑出（0 -> 100%p），下面的列表从 -22% 回到原位。
        overridePendingTransition(com.sanhe.sv.R.anim.parallax_in, com.sanhe.sv.R.anim.slide_out_right);
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        store = Store.get(this);
        Intent in = getIntent();
        platform = in == null ? "" : in.getStringExtra(EXTRA_PLATFORM);
        authorId = in == null ? "" : in.getStringExtra(EXTRA_AUTHOR_ID);
        authorName = in == null ? "" : in.getStringExtra(EXTRA_AUTHOR);
        avatarUrl = in == null ? "" : in.getStringExtra(EXTRA_AVATAR);
        if (avatarUrl == null) avatarUrl = "";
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
        list.setGrid3(true);                         // v6.7: 3-column author grid, white background
        list.onFilterChange = new Runnable() { @Override public void run() { updateCategoryButton(); } };   // v6.8: 空结果提示点了「看全部」
        headerView = buildHeader();
        list.setHeader(headerView);
        root.addView(list, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // floating header (under the status bar): back + author name
        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(2), dp(2), dp(12), dp(2));   // v5.7: left inset now comes from the icon's own touch box
        // v6.7: the new header has its own cover; the floating bar is now a plain transparent back button
        topBar.setBackgroundColor(0x00000000);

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

        back.setColorFilter(Color.WHITE);
        try { back.setBackgroundResource(0); } catch (Throwable ignored) {}
        {   // dark translucent circle so the white back arrow stays visible on any cover colour
            GradientDrawable cbg = new GradientDrawable();
            cbg.setShape(GradientDrawable.OVAL);
            cbg.setColor(0x59000000);
            back.setBackground(cbg);
        }
        titleView = new TextView(this);
        titleView.setText("");
        titleView.setTextColor(Color.WHITE);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        titleView.setIncludeFontPadding(false);                 // v5.7: glyphs centred on the bar's CENTER_VERTICAL axis
        titleView.setGravity(Gravity.CENTER_VERTICAL);
        titleView.setShadowLayer(dp(3), 0, dp(1), 0x99000000);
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
        initHeaderValues();
        loadMore();
        loadProfile();
    }

    // ---------------- v6.7 author header ----------------
    private static GradientDrawable roundBg(int color, float radiusPx) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radiusPx);
        return g;
    }

    private final TextView[] statVals = new TextView[3];

    /** 作者主页顶部：封面+渐变、白圈圆头像、昵称、账号+复制、数据卡（获赞/关注/粉丝）、签名+更多、标签、作品/喜欢 tab。 */
    private View buildHeader() {
        LinearLayout h = new LinearLayout(this);
        h.setOrientation(LinearLayout.VERTICAL);
        h.setBackgroundColor(Color.WHITE);

        // ---- cover + dark bottom gradient + avatar + nickname ----
        FrameLayout cover = new FrameLayout(this);
        hCover = new ImageView(this);
        hCover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        hCover.setBackgroundColor(0xFF232327);
        cover.addView(hCover, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        View grad = new View(this);
        grad.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[] { 0x00000000, 0x33000000, 0xB0000000 }));
        cover.addView(grad, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // v6.9: 头像改为「外层白色圆环 + 内层整圆裁剪的头像」，圆环和头像同心、宽度一致（3dp），
        // 头像不再用方图盖在白圈上；头像放到头部叠层里、压在封面底边上，避免被封面裁掉半个圆。
        final int av = dp(74), ringPad = dp(3);
        FrameLayout ring = new FrameLayout(this);
        GradientDrawable ringBg = new GradientDrawable();
        ringBg.setShape(GradientDrawable.OVAL);
        ringBg.setColor(Color.WHITE);
        ring.setBackground(ringBg);
        ring.setPadding(ringPad, ringPad, ringPad, ringPad);
        ring.setClipToOutline(true);
        ring.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override public void getOutline(View view, android.graphics.Outline outline) { outline.setOval(0, 0, view.getWidth(), view.getHeight()); }
        });
        hAvatar = new CircleImageView(this);
        hAvatar.setFillColor(0xFF3A3A40);
        ring.addView(hAvatar, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        LinearLayout nameCol = new LinearLayout(this);
        nameCol.setOrientation(LinearLayout.VERTICAL);
        hNick = new TextView(this);
        hNick.setText(authorName);
        hNick.setTextColor(Color.WHITE);
        hNick.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
        hNick.getPaint().setFakeBoldText(true);
        hNick.setSingleLine(true);
        hNick.setEllipsize(TextUtils.TruncateAt.END);
        hNick.setShadowLayer(dp(3), 0, dp(1), 0x99000000);
        nameCol.addView(hNick, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        LinearLayout accRow = new LinearLayout(this);
        accRow.setOrientation(LinearLayout.HORIZONTAL);
        accRow.setGravity(Gravity.CENTER_VERTICAL);
        hAccount = new TextView(this);
        hAccount.setTextColor(0xE6FFFFFF);
        hAccount.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        hAccount.setSingleLine(true);
        hAccount.setEllipsize(TextUtils.TruncateAt.END);
        hAccount.setShadowLayer(dp(2), 0, dp(1), 0x99000000);
        hAccount.setVisibility(View.GONE);
        accRow.addView(hAccount, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        hCopy = new TextView(this);
        hCopy.setText("复制");
        hCopy.setTextColor(0xEEFFFFFF);
        hCopy.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        hCopy.setPadding(dp(7), dp(2), dp(7), dp(2));
        hCopy.setBackground(roundBg(0x40FFFFFF, dp(9)));
        hCopy.setVisibility(View.GONE);
        hCopy.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { copyAccount(); } });
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        clp.leftMargin = dp(6);
        accRow.addView(hCopy, clp);
        nameCol.addView(accRow, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        FrameLayout.LayoutParams nlp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        nlp.gravity = Gravity.BOTTOM | Gravity.START;
        nlp.leftMargin = dp(14) + av + dp(10);
        nlp.rightMargin = dp(14);
        nlp.bottomMargin = dp(22);
        cover.addView(nameCol, nlp);

        // v6.9: 头部叠层 = 封面(200dp) + 下方白底内容；头像最后加入，画在最上层并压住交界处
        final int coverH = dp(200);
        FrameLayout headWrap = new FrameLayout(this);
        headWrap.addView(cover, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, coverH));
        final FrameLayout ringRef = ring;
        FrameLayout.LayoutParams rlp = new FrameLayout.LayoutParams(av, av);
        rlp.gravity = Gravity.TOP | Gravity.START;
        rlp.leftMargin = dp(14);
        rlp.topMargin = coverH - av + dp(10);        // 头像底部压到下方白底 10dp
        headWrap.addView(ring, rlp);
        headerWrap = headWrap;
        headerCoverH = coverH;
        headerAvatar = ring;

        // ---- white section ----
        LinearLayout white = new LinearLayout(this);
        white.setOrientation(LinearLayout.VERTICAL);
        white.setBackgroundColor(Color.WHITE);
        white.setPadding(dp(14), dp(20), dp(14), 0);
        FrameLayout.LayoutParams wlp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        wlp.topMargin = coverH;
        headWrap.addView(white, wlp);
        ring.bringToFront();                          // 白底后加进叠层，把头像提到最上层
        h.addView(headWrap, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // stats card: 获赞 / 关注 / 粉丝
        LinearLayout stats = new LinearLayout(this);
        stats.setOrientation(LinearLayout.HORIZONTAL);
        stats.setBackground(roundBg(0xFFF6F6F8, dp(12)));
        stats.setPadding(dp(6), dp(12), dp(6), dp(12));
        stats.setVisibility(View.GONE);
        hStatsCard = stats;
        String[] labels = { "获赞", "关注", "粉丝" };
        for (int i = 0; i < 3; i++) {
            if (i > 0) {
                View d = new View(this);
                d.setBackgroundColor(0xFFE6E6EA);
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(1), dp(22));
                dlp.gravity = Gravity.CENTER_VERTICAL;
                stats.addView(d, dlp);
                if (i == 1) hStatsDiv1 = d; else hStatsDiv2 = d;
            }
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setGravity(Gravity.CENTER_HORIZONTAL);
            TextView v = new TextView(this);
            v.setText("0");
            v.setTextColor(0xFF111111);
            v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
            v.getPaint().setFakeBoldText(true);
            v.setSingleLine(true);
            col.addView(v, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            TextView l = new TextView(this);
            l.setText(labels[i]);
            l.setTextColor(0xFF8A8A8E);
            l.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            l.setPadding(0, dp(2), 0, 0);
            col.addView(l, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            statVals[i] = v;
            stats.addView(col, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        }
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(2);
        white.addView(stats, slp);

        // signature + 更多 / 收起
        LinearLayout signRow = new LinearLayout(this);
        signRow.setOrientation(LinearLayout.HORIZONTAL);
        signRow.setGravity(Gravity.TOP);
        signRow.setVisibility(View.GONE);
        hSignRow = signRow;
        hSign = new TextView(this);
        hSign.setTextColor(0xFF444448);
        hSign.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        hSign.setLineSpacing(dp(3), 1f);
        hSign.setMaxLines(2);
        hSign.setEllipsize(TextUtils.TruncateAt.END);
        signRow.addView(hSign, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        hMore = new TextView(this);
        hMore.setText("更多");
        hMore.setTextColor(0xFF8A8A8E);
        hMore.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        hMore.setPadding(dp(8), 0, 0, 0);
        hMore.setVisibility(View.GONE);
        hMore.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { toggleSign(); } });
        signRow.addView(hMore, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams sglp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sglp.topMargin = dp(12);
        white.addView(signRow, sglp);

        // tags (IP / 性别·年龄 / 认证)
        hTags = new LinearLayout(this);
        hTags.setOrientation(LinearLayout.HORIZONTAL);
        hTags.setVisibility(View.GONE);
        hTagsRow = hTags;
        LinearLayout.LayoutParams tglp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tglp.topMargin = dp(10);
        white.addView(hTags, tglp);

        // v7.8: 用户要求去掉「喜欢」tab —— 只保留居中的「作品」标题（带下划线）
        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(14);
        white.addView(tabs, tlp);

        LinearLayout wcol = tabColumn(false);
        hTabWorks = (TextView) wcol.getChildAt(0);
        hIndWorks = wcol.getChildAt(1);
        hTabLikes = null;                       // v7.8: 「喜欢」tab 已去掉
        hIndLikes = null;
        // v6.8: 左侧「分类」按钮（作品没有 hashtag 标签时隐藏）；右侧同宽占位，让 作品 / 喜欢 仍然居中
        hCatBtn = new TextView(this);
        hCatBtn.setText("分类 ▾");
        hCatBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        hCatBtn.setGravity(Gravity.CENTER);
        hCatBtn.setSingleLine(true);
        hCatBtn.setIncludeFontPadding(false);
        hCatBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
        hCatBtn.setBackground(roundBg(0xFFF1F1F4, dp(14)));
        hCatBtn.setTextColor(0xFF333333);
        hCatBtn.setClickable(true);
        hCatBtn.setVisibility(View.GONE);
        hCatBtn.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { showCategoryMenu(); } });
        LinearLayout catBox = new LinearLayout(this);
        catBox.setOrientation(LinearLayout.HORIZONTAL);
        catBox.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams cbl = new LinearLayout.LayoutParams(dp(64), LinearLayout.LayoutParams.WRAP_CONTENT);
        catBox.addView(hCatBtn, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        tabs.addView(catBox, cbl);
        tabs.addView(wcol, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        View catSpacer = new View(this);
        tabs.addView(catSpacer, new LinearLayout.LayoutParams(dp(64), 1));
        return h;
    }

    private LinearLayout tabColumn(final boolean likes) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setClickable(likes);                // v7.8: 只剩「作品」，不再可切换
        TextView tv = new TextView(this);
        tv.setText("作品");
        tv.setTextColor(0xFF111111);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tv.getPaint().setFakeBoldText(true);
        tv.setSingleLine(true);
        col.addView(tv, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        View ind = new View(this);
        ind.setBackground(roundBg(0xFF111111, dp(1.5f)));
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(22), dp(3));
        ilp.topMargin = dp(5);
        col.addView(ind, ilp);
        return col;
    }

    private String headerCookie(String p) {
        try { return com.sanhe.sv.auth.Cookies.header(p); } catch (Throwable t) { return ""; }
    }

    private Map<String, String> imgHeaders(String url) {
        String u = url == null ? "" : url;
        if ("dy".equals(platform) || u.contains("douyin")) return com.sanhe.sv.net.Http.map("User-Agent", com.sanhe.sv.net.DouyinApi.UA, "Referer", "https://www.douyin.com/");
        if ("bv".equals(platform) || u.contains("hdslb")) return com.sanhe.sv.net.Http.map("User-Agent", com.sanhe.sv.net.BiliApi.UA, "Referer", com.sanhe.sv.net.BiliApi.REFERER);
        if ("xhs".equals(platform) || u.contains("xhscdn")) return com.sanhe.sv.net.Http.map("User-Agent", com.sanhe.sv.net.XhsApi.UA, "Referer", com.sanhe.sv.net.XhsApi.REFERER);
        return com.sanhe.sv.net.Http.map("User-Agent", com.sanhe.sv.net.KsApi.UA, "Referer", "https://www.kuaishou.com/");
    }

    private void loadImg(String url, ImageView iv) {
        if (url == null || url.isEmpty() || iv == null) return;
        try { ImageLoader.load(url, iv, imgHeaders(url), null); } catch (Throwable ignored) {}
    }

    /** 先用 intent 带过来的昵称 + 头像把头部画出来（不等资料接口）。 */
    private void initHeaderValues() {
        hNick.setText(authorName);
        if (!avatarUrl.isEmpty()) loadImg(avatarUrl, hAvatar);
        hAccount.setVisibility(View.GONE); hCopy.setVisibility(View.GONE);
        hStatsCard.setVisibility(View.GONE);
        hSignRow.setVisibility(View.GONE);
        hTags.setVisibility(View.GONE);
    }

    /** 后台拉作者资料（抖音 profile/other、B站 card+relation、快手 visionProfile）；拿不到就保持精简头部。 */
    private void loadProfile() {
        if ("xhs".equals(platform)) return;
        try {
            ex.submit(new Runnable() { @Override public void run() {
                final com.sanhe.sv.model.AuthorProfile p;
                try {
                    if ("dy".equals(platform)) {
                        DouyinApi api = new DouyinApi();
                        api.setCookie(headerCookie("dy"));
                        p = api.userProfile(authorId);
                    } else if ("bv".equals(platform)) {
                        long mid = Long.parseLong((authorId.startsWith("bvmid:") ? authorId.substring(6) : authorId).trim());
                        p = new com.sanhe.sv.net.BiliApi().userProfile(mid);
                    } else if ("ks".equals(platform)) {
                        KsApi api = new KsApi();
                        api.setCookie(headerCookie("ks"));
                        p = api.userProfile(authorId);
                    } else {
                        p = null;
                    }
                } catch (Throwable t) {
                    com.sanhe.sv.diag.Diag.log("author", "profile err " + t);
                    return;
                }
                if (p == null) return;
                main.post(new Runnable() { @Override public void run() {
                    if (isFinishing() || isDestroyed()) return;
                    applyProfile(p);
                } });
            } });
        } catch (Throwable ignored) {}
    }

    private void applyProfile(com.sanhe.sv.model.AuthorProfile p) {
        if (p == null) return;
        profile = p;
        if (p.nickname != null && !p.nickname.isEmpty()) { authorName = p.nickname; hNick.setText(p.nickname); }
        if (p.avatar != null && !p.avatar.isEmpty()) loadImg(p.avatar, hAvatar);
        if (p.cover != null && !p.cover.isEmpty()) { hCover.setBackgroundColor(0xFF232327); loadImg(p.cover, hCover); }
        // account row
        if (p.accountId != null && !p.accountId.isEmpty()) {
            String label = p.accountLabel == null || p.accountLabel.isEmpty() ? "ID" : p.accountLabel;
            hAccount.setText(label + "：" + p.accountId);
            hAccount.setVisibility(View.VISIBLE);
            hCopy.setVisibility(View.VISIBLE);
        } else {
            hAccount.setVisibility(View.GONE); hCopy.setVisibility(View.GONE);
        }
        // stats card
        boolean anyStat = p.likes >= 0 || p.following >= 0 || p.followers >= 0;
        if (anyStat) {
            statVals[0].setText(p.likes >= 0 ? com.sanhe.sv.model.AuthorProfile.fmtCount(p.likes) : "-");
            statVals[1].setText(p.following >= 0 ? com.sanhe.sv.model.AuthorProfile.fmtCount(p.following) : "-");
            statVals[2].setText(p.followers >= 0 ? com.sanhe.sv.model.AuthorProfile.fmtCount(p.followers) : "-");
            hStatsCard.setVisibility(View.VISIBLE);
        } else {
            hStatsCard.setVisibility(View.GONE);
        }
        // signature
        String sig = p.signature == null ? "" : p.signature.trim();
        if (!sig.isEmpty()) {
            hSign.setText(sig);
            hSign.setMaxLines(2);
            hSign.setEllipsize(TextUtils.TruncateAt.END);
            hMore.setText("更多");
            hSignRow.setVisibility(View.VISIBLE);
            hSign.post(new Runnable() { @Override public void run() {
                try {
                    android.text.Layout l = hSign.getLayout();
                    boolean over = l != null && l.getLineCount() > 2;
                    hMore.setVisibility(over ? View.VISIBLE : View.GONE);
                } catch (Throwable ignored) {}
            } });
        } else {
            hSignRow.setVisibility(View.GONE);
        }
        // tags
        hTags.removeAllViews();
        addTag(p.ipLocation == null ? "" : ("IP：" + p.ipLocation));
        String g = p.gender == null ? "" : p.gender;
        if (!g.isEmpty()) {
            String ga = p.age > 0 ? (g + "·" + p.age + "岁") : g;
            addTag(ga);
        }
        addTag(p.verify == null ? "" : p.verify);
        hTags.setVisibility(hTags.getChildCount() > 0 ? View.VISIBLE : View.GONE);
        // tab counts
        hTabWorks.setText(p.works >= 0 ? ("作品 " + com.sanhe.sv.model.AuthorProfile.fmtCount(p.works)) : "作品");
        // v7.8: 不再显示「喜欢」计数（喜欢 tab 已去掉）
    }

    private void addTag(String t) {
        if (t == null) return;
        String s = t.trim();
        if (s.isEmpty()) return;
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextColor(0xFF5A5A5E);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setPadding(dp(8), dp(3), dp(8), dp(3));
        tv.setBackground(roundBg(0xFFF1F1F4, dp(8)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(6);
        lp.topMargin = dp(4);
        hTags.addView(tv, lp);
    }

    private void toggleSign() {
        boolean expanded = hSign.getMaxLines() != 2;
        if (expanded) {
            hSign.setMaxLines(2);
            hSign.setEllipsize(TextUtils.TruncateAt.END);
            hMore.setText("更多");
        } else {
            hSign.setMaxLines(60);
            hSign.setEllipsize(null);
            hMore.setText("收起");
        }
    }

    private void copyAccount() {
        try {
            if (profile == null || profile.accountId == null || profile.accountId.isEmpty()) return;
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("id", profile.accountId));
            android.widget.Toast.makeText(this, "已复制" + (profile.accountLabel == null || profile.accountLabel.isEmpty() ? "账号" : profile.accountLabel), android.widget.Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {}
    }

    /** v7.8: 「喜欢」tab 已去掉 —— 这里只保留空实现，任何调用都不会再切到喜欢列表。 */
    private void selectTab(boolean likes) {
        if (likes) return;
        if (likedTab == likes) return;
        likedTab = likes;
        boolean white = true;
        if (hTabWorks != null) {
            hTabWorks.setTextColor(likes ? 0xFF8A8A8E : 0xFF111111);
            hTabWorks.getPaint().setFakeBoldText(!likes);
            hTabWorks.invalidate();
        }
        if (hTabLikes != null) {
            hTabLikes.setTextColor(likes ? 0xFF111111 : 0xFF8A8A8E);
            hTabLikes.getPaint().setFakeBoldText(likes);
            hTabLikes.invalidate();
        }
        if (hIndWorks != null) hIndWorks.setVisibility(likes ? View.INVISIBLE : View.VISIBLE);
        if (hIndLikes != null) hIndLikes.setVisibility(likes ? View.VISIBLE : View.INVISIBLE);
        if (list != null) {
            if (likes) list.setBlockedMessage("作者的「喜欢」列表不对外公开\n抖音 / 快手 / B站 / 小红书 都不给第三方看，这里只能显示「作品」");
            else list.setBlockedMessage(null);
            list.scrollToTop();
        }
    }

    // ---------------- v6.8 作者作品「分类」 ----------------
    /** 作品（已加载的）带 hashtag 标签时才显示左侧「分类」按钮；当前筛选被清空（如点了空结果提示）也在这里同步样式。 */
    private void updateCategoryButton() {
        if (hCatBtn == null || list == null) return;
        List<String> tags = list.tags();
        boolean show = !tags.isEmpty();
        String cur = list.filterTag();
        boolean active = cur != null && show;
        hCatBtn.setVisibility(show ? View.VISIBLE : View.GONE);
        hCatBtn.setText(active ? "分类·" + (cur.length() > 3 ? cur.substring(0, 3) + "…" : cur) : "分类 ▾");
        hCatBtn.setTextColor(active ? Color.WHITE : 0xFF333333);
        hCatBtn.setBackground(roundBg(active ? 0xFF111111 : 0xFFF1F1F4, dp(14)));
        catActive = active;
    }

    /** 类别菜单：样式同播放页的清晰度菜单（深色圆角面板、当前项红色高亮、点外部/返回键关闭＝不切换）。 */
    private void showCategoryMenu() {
        if (list == null) return;
        if (catDialog != null && catDialog.isShowing()) return;
        final List<String> tags = list.tags();
        if (tags.isEmpty()) return;
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(16), dp(14), dp(16), dp(14));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF21C1C1E);
        bg.setCornerRadius(dp(16));
        panel.setBackground(bg);
        TextView title = new TextView(this);
        title.setText("分类");
        title.setTextColor(0xFFAAAAAA);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        title.setPadding(dp(6), 0, 0, dp(6));
        panel.addView(title);
        final android.app.AlertDialog[] holder = new android.app.AlertDialog[1];
        final String cur = list.filterTag();
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        LinearLayout rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        sv.addView(rows, new android.widget.ScrollView.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        panel.addView(sv, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        // 「全部」+ 每个标签
        final List<String> names = new ArrayList<>();
        names.add(null);
        names.addAll(tags);
        for (int i = 0; i < names.size(); i++) {
            final String tag = names.get(i);
            final String label = tag == null ? "全部" : tag;
            final boolean isCur = (tag == null) ? (cur == null) : tag.equals(cur);
            TextView row = new TextView(this);
            row.setText(label);
            row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            row.setTextColor(isCur ? 0xFFFE2C55 : 0xFFFFFFFF);
            row.setTypeface(null, isCur ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
            row.setPadding(dp(10), dp(12), dp(10), dp(12));
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setSingleLine(true);
            row.setEllipsize(TextUtils.TruncateAt.END);
            if (isCur) {
                GradientDrawable rb = new GradientDrawable();
                rb.setColor(0x33FE2C55);
                rb.setCornerRadius(dp(10));
                row.setBackground(rb);
            }
            row.setClickable(true);
            row.setContentDescription(isCur ? (label + "，当前") : label);
            row.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
                if (holder[0] != null) { try { holder[0].dismiss(); } catch (Throwable ignored) {} }
                catDialog = null;
                applyCategory(tag);
            } });
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rlp.topMargin = dp(4);
            rows.addView(row, rlp);
        }
        final int maxH = Math.round(getResources().getDisplayMetrics().heightPixels * 0.5f);
        sv.post(new Runnable() { @Override public void run() {
            if (sv.getHeight() > maxH) { android.view.ViewGroup.LayoutParams lp = sv.getLayoutParams(); lp.height = maxH; sv.setLayoutParams(lp); }
        } });
        android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this).setView(panel).setCancelable(true).create();
        holder[0] = dlg;
        catDialog = dlg;
        dlg.show();
        try {
            Window dw = dlg.getWindow();
            if (dw != null) {
                dw.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
                int sw = getResources().getDisplayMetrics().widthPixels;
                dw.setLayout(Math.min(dp(250), (int) (sw * 0.76f)), android.view.WindowManager.LayoutParams.WRAP_CONTENT);
            }
        } catch (Throwable ignored) {}
    }

    /** 选中某个类别（null = 全部）：过滤宫格、回到「作品」页并把头部滚出视野，再从顶部看结果。 */
    private void applyCategory(String tag) {
        if (list == null) return;
        if (likedTab) selectTab(false);
        list.setFilter(tag);
        updateCategoryButton();
        list.scrollToHeaderBottom();
        try { com.sanhe.sv.diag.Diag.dlog("Works", "category", "filter=" + (tag == null ? "(all)" : tag) + " total=" + list.size() + " visible=" + list.visibleCount()); } catch (Throwable ignored) {}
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
                updateCategoryButton();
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
        try { list.setVisibility(View.VISIBLE); topBar.setVisibility(View.VISIBLE); } catch (Throwable ignored) {}   // v7.6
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
        list.setVisibility(View.VISIBLE);             // v7.6: slideIn hid the list (GONE) — bring it back or 返回后黑屏
        list.setAlpha(1f);
        try { com.sanhe.sv.diag.Diag.dlog("play", "author", "closePlayer list->VISIBLE"); } catch (Throwable ignored) {}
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
