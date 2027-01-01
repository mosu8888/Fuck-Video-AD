package com.sanhe.sv.ui;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.sanhe.sv.model.Comment;
import com.sanhe.sv.model.Item;
import com.sanhe.sv.net.DouyinApi;
import com.sanhe.sv.net.KsApi;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Read-only comment list (no input box), loaded from the platform's web comment API.
 * v5.6: redesign — rounded card panel (left / right / all corners rounded, inset from the screen edges),
 * centred title "评论(N)" with the count in brackets, no close button, and a circular avatar to the
 * left of every commenter's name (loaded from the avatar URL when the API returned one, otherwise a
 * coloured circle with the first character of the name).
 */
public class CommentsDialog {
    private static final int PANEL_BG = 0xF2161618;
    private static final float CORNER_DP = 18f;
    private static final float SIDE_INSET_DP = 8f;
    private static final float BOTTOM_INSET_DP = 10f;
    private static final float AVATAR_DP = 36f;

    public static void show(Context ctx, final String platform, Item item, DouyinApi dy, KsApi ks) {
        show(ctx, platform, item, dy, ks, null);
    }

    /** v8.0: onClosed runs once the sheet has really gone (slide-out done / dismissed) — 评论区关闭后续播用。 */
    public static void show(Context ctx, final String platform, Item item, DouyinApi dy, KsApi ks, final Runnable onClosed) {
        // v7.8: bottom sheet feel — slides up from the bottom on open, slides back down on close
        // (tap outside / back / drag down); the dim behind fades in and out with it.
        final SlideDismissDialog d = new SlideDismissDialog(ctx);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        final Handler main = new Handler(Looper.getMainLooper());
        final float density = ctx.getResources().getDisplayMetrics().density;
        int pad = dp(ctx, 16);

        // outer transparent frame: insets the rounded card from the screen edges so the corners are visible
        // v7.8: SlideFrame also handles the drag-down-to-close gesture on the card.
        final SlideFrame outer = new SlideFrame(ctx);
        outer.setBackgroundColor(Color.TRANSPARENT);
        outer.setPadding(dp(ctx, SIDE_INSET_DP), 0, dp(ctx, SIDE_INSET_DP), dp(ctx, BOTTOM_INSET_DP));

        final LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setClickable(true);                     // v7.8: taps on the card never fall through to the dim area
        GradientDrawable card = new GradientDrawable();
        card.setShape(GradientDrawable.RECTANGLE);
        card.setColor(PANEL_BG);
        card.setCornerRadius(dp(ctx, CORNER_DP));
        root.setBackground(card);
        root.setClipToOutline(true);                 // keeps list content inside the rounded corners
        root.setPadding(pad, 0, pad, 0);
        outer.addView(root, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // centred title: 评论(123)  — no close button any more (tap outside / back to dismiss)
        TextView title = new TextView(ctx);
        title.setText("评论" + (item.commentCount > 0 ? "(" + item.commentCount + ")" : ""));
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        title.setGravity(Gravity.CENTER);
        title.getPaint().setFakeBoldText(true);
        title.setPadding(0, dp(ctx, 14), 0, dp(ctx, 10));
        root.addView(title, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        final LinearLayout status = new LinearLayout(ctx);
        status.setOrientation(LinearLayout.VERTICAL);
        status.setGravity(Gravity.CENTER);
        status.setPadding(0, pad * 2, 0, pad * 2);
        final ProgressBar bar = new ProgressBar(ctx);
        status.addView(bar, new LinearLayout.LayoutParams(pad * 2, pad * 2));
        final TextView statusText = new TextView(ctx);
        statusText.setTextColor(0xFFBDBDBD);
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        statusText.setGravity(Gravity.CENTER);
        statusText.setPadding(pad, pad, pad, pad);
        status.addView(statusText, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(status, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        final ListView list = new ListView(ctx);
        list.setDivider(null);
        list.setDividerHeight(0);
        list.setBackgroundColor(Color.TRANSPARENT);
        list.setClipToPadding(false);
        list.setPadding(0, 0, 0, dp(ctx, 10));
        list.setVerticalScrollBarEnabled(false);
        list.setVisibility(View.GONE);
        root.addView(list, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        final TextView more = new TextView(ctx);
        int cp = dp(ctx, 10);
        more.setText("加载更多");
        more.setTextColor(0xFF8AB4F8);
        more.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        more.setGravity(Gravity.CENTER);
        more.setPadding(cp, (int)(cp * 1.5f), cp, (int)(cp * 1.5f));
        more.setVisibility(View.GONE);
        root.addView(more, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        d.setContentView(outer);
        final Window w = d.getWindow();
        final int winH = (int) (ctx.getResources().getDisplayMetrics().heightPixels * 0.72);
        float targetDim = 0.6f;
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, winH);
            w.setGravity(Gravity.BOTTOM);
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            WindowManager.LayoutParams wl = w.getAttributes();
            if (wl.dimAmount > 0.01f) targetDim = wl.dimAmount;
            wl.dimAmount = 0f;                        // v7.8: starts fully clear, fades in with the slide
            w.setAttributes(wl);
        }
        d.setCanceledOnTouchOutside(true);
        outer.setWindow(w);
        outer.setCard(root);
        outer.setList(list);
        outer.setTargetDim(targetDim);
        outer.setTranslationY(winH);                  // start below the screen edge until the open animation runs

        // v7.8: open = slide up 280ms (ease-out) + dim fades in; close = slide down 220ms (ease-in) + dim fades out.
        final boolean[] closing = {false};
        final Animator[] running = {null};
        final int winHf = winH;
        final float dimTarget = targetDim;
        final Runnable startOpen = new Runnable() { @Override public void run() {
            if (closing[0]) return;
            final float from = outer.getHeight() > 0 ? Math.max(outer.getTranslationY(), 0f) : winHf;
            ValueAnimator va = ValueAnimator.ofFloat(from, 0f);
            va.setDuration(280);
            va.setInterpolator(new DecelerateInterpolator(2.2f));
            va.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() { @Override public void onAnimationUpdate(ValueAnimator a) {
                float t = (Float) a.getAnimatedValue();
                outer.setTranslationY(t);
                outer.applyDim(dimTarget * (1f - t / winHf));
            }});
            running[0] = va;
            va.start();
        }};
        final Runnable closeAnim = new Runnable() { @Override public void run() {
            if (closing[0]) return;
            closing[0] = true;
            if (running[0] != null) { try { running[0].cancel(); } catch (Throwable ignored) {} }
            float from = outer.getTranslationY();
            float to = Math.max(outer.getHeight(), winHf);
            ValueAnimator va = ValueAnimator.ofFloat(from, to);
            va.setDuration(220);
            va.setInterpolator(new AccelerateInterpolator(2.0f));
            va.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() { @Override public void onAnimationUpdate(ValueAnimator a) {
                float t = (Float) a.getAnimatedValue();
                outer.setTranslationY(t);
                outer.applyDim(dimTarget * Math.max(0f, 1f - t / winHf));
            }});
            va.addListener(new AnimatorListenerAdapter() { @Override public void onAnimationEnd(Animator a) {
                try { d.dismissNow(); } catch (Throwable ignored) {}
            }});
            running[0] = va;
            va.start();
        }};
        outer.setOnReleaseListener(new SlideFrame.OnRelease() { @Override public void onRelease(float translationY, float velocityY) {
            // finger lifted after a drag: fling / drag far enough => close, otherwise settle back up
            if (translationY > winHf * 0.18f || velocityY > 900f) { closeAnim.run(); return; }
            ValueAnimator va = ValueAnimator.ofFloat(translationY, 0f);
            long dur = Math.max(120L, (long) (220f * Math.min(1f, translationY / winHf)));
            va.setDuration(dur);
            va.setInterpolator(new DecelerateInterpolator(2f));
            va.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() { @Override public void onAnimationUpdate(ValueAnimator a) {
                float t = (Float) a.getAnimatedValue();
                outer.setTranslationY(t);
                outer.applyDim(dimTarget * (1f - t / winHf));
            }});
            running[0] = va;
            va.start();
        }});
        d.onDismissRequest = closeAnim;
        outer.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { closeAnim.run(); } });   // taps on the thin side/bottom inset

        // v6.7: 点评论者头像或名字 -> 该作者主页；返回时评论面板保持打开（Dialog 不关，滚动位置不变）
        final Context ui = unwrap(ctx);
        final OnUserClick openAuthor = new OnUserClick() { @Override public void onClick(Comment c) {
            if (c == null) return;
            String aid = c.authorId == null ? "" : c.authorId.trim();
            if (aid.isEmpty() || aid.startsWith("uid:")) {
                // v6.8: no usable profile id on this commenter — say why in the debug log, keep the short toast
                com.sanhe.sv.diag.Diag.dlog("dy", "cmtclick", "skip platform=" + platform + " id=" + aid + " name=" + (c.author == null ? "" : c.author) + " reason=" + (aid.isEmpty() ? "no_author_id" : "uid_only_no_sec_uid"));
                android.widget.Toast.makeText(ui, "这位评论者没有公开主页", android.widget.Toast.LENGTH_SHORT).show();
                return;
            }
            try {
                android.content.Intent in = new android.content.Intent(ui, AuthorActivity.class);
                in.putExtra(AuthorActivity.EXTRA_PLATFORM, platform);
                in.putExtra(AuthorActivity.EXTRA_AUTHOR_ID, aid);
                in.putExtra(AuthorActivity.EXTRA_AUTHOR, c.author == null ? "" : c.author);
                in.putExtra(AuthorActivity.EXTRA_AVATAR, c.avatarUrl == null ? "" : c.avatarUrl);
                // v6.8: the dialog's context used to be unwrapped down to a non-Activity ContextImpl, so startActivity()
                // always threw "requires FLAG_ACTIVITY_NEW_TASK" and the click showed 打不开这位评论者的主页.
                if (!(ui instanceof android.app.Activity)) in.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                ui.startActivity(in);
                com.sanhe.sv.diag.Diag.dlog("dy", "cmtclick", "open platform=" + platform + " id=" + aid.substring(0, Math.min(18, aid.length())) + " ctx=" + ui.getClass().getSimpleName());
            } catch (Throwable t) {
                com.sanhe.sv.diag.Diag.dlog("dy", "cmtclick", "fail platform=" + platform + " id=" + aid.substring(0, Math.min(18, aid.length())) + " ctx=" + ui.getClass().getSimpleName() + " err=" + t);
                com.sanhe.sv.diag.Diag.error("cmtclick", "open author failed id=" + aid, t);
                android.widget.Toast.makeText(ui, "打不开这位评论者的主页", android.widget.Toast.LENGTH_SHORT).show();
            }
        } };
        final CommentAdapter adapter = new CommentAdapter(ctx, platform, openAuthor);
        list.setAdapter(adapter);

        final int[] cursor = {0};
        final boolean[] hasMore = {false};
        final boolean[] loading = {false};

        if ("xhs".equals(platform)) {
            bar.setVisibility(View.GONE);
            statusText.setText("小红书暂未开放");
        } else if ("ks".equals(platform)) {
            statusText.setText("正在加载评论…");
            new Thread(new Runnable() { @Override public void run() {
                try {
                    final KsApi.CommentResult r = ks.comments(item.id);
                    main.post(new Runnable() { @Override public void run() {
                        bar.setVisibility(View.GONE);
                        if (r.comments.isEmpty()) {
                            statusText.setText(r.message);
                        } else {
                            status.setVisibility(View.GONE);
                            list.setVisibility(View.VISIBLE);
                            adapter.addAll(r.comments);
                        }
                    }});
                } catch (Throwable t) {
                    final String msg = FeedManagerMessages.friendly(t);
                    main.post(new Runnable() { @Override public void run() { bar.setVisibility(View.GONE); statusText.setText(msg); } });
                }
            }}).start();
        } else {
            statusText.setText("正在加载评论…");
            more.setVisibility(View.GONE);
            more.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
                if (loading[0]) return;
                loadMore(dy, platform, item, main, adapter, status, statusText, bar, list, more, cursor, hasMore, loading, true);
            }});
            loadMore(dy, platform, item, main, adapter, status, statusText, bar, list, more, cursor, hasMore, loading, false);
        }
        if (onClosed != null) d.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
            @Override public void onDismiss(android.content.DialogInterface di) { try { onClosed.run(); } catch (Throwable ignored) {} }
        });
        d.show();
        outer.post(startOpen);
    }

    /** v7.8: Dialog whose dismiss() is routed to the slide-out animation instead of vanishing instantly. */
    private static final class SlideDismissDialog extends Dialog {
        Runnable onDismissRequest;
        SlideDismissDialog(Context c) { super(c); }
        @Override public void dismiss() {
            if (onDismissRequest != null) onDismissRequest.run(); else dismissNow();
        }
        void dismissNow() {
            onDismissRequest = null;
            try { super.dismiss(); } catch (Throwable ignored) {}
        }
    }

    /**
     * v7.8: content frame of the comment sheet. Drag the card down (when the list is at its top, or from
     * the title / empty area) to pull the sheet down; releasing either closes it or settles it back.
     */
    private static final class SlideFrame extends FrameLayout {
        interface OnRelease { void onRelease(float translationY, float velocityY); }
        private View card;
        private ListView list;
        private Window window;
        private float targetDim = 0.6f;
        private OnRelease release;
        private final int slop;
        private float downY, downX, startTrans, lastY, lastT, lastVelY;
        private boolean dragging;
        private float lastDimSet = -1f;

        SlideFrame(Context c) {
            super(c);
            slop = ViewConfiguration.get(c).getScaledTouchSlop();
        }
        void setCard(View v) { card = v; }
        void setList(ListView l) { list = l; }
        void setWindow(Window w) { window = w; }
        void setTargetDim(float d) { targetDim = d; }
        void setOnReleaseListener(OnRelease r) { release = r; }

        void applyDim(float d) {
            if (window == null) return;
            if (Math.abs(d - lastDimSet) < 0.008f) return;
            lastDimSet = d;
            try {
                WindowManager.LayoutParams lp = (WindowManager.LayoutParams) window.getAttributes();
                lp.dimAmount = d;
                window.setAttributes(lp);
            } catch (Throwable ignored) {}
        }

        private boolean touchOnList(float x, float y) {
            if (list == null || list.getVisibility() != VISIBLE) return false;
            int[] l = new int[2], s = new int[2];
            list.getLocationOnScreen(l);
            getLocationOnScreen(s);
            // x/y are in this view's coordinates (untranslated during intercept), list rect in screen coords
            float sx = s[0] + x, sy = s[1] + y;
            return sx >= l[0] && sx <= l[0] + list.getWidth() && sy >= l[1] && sy <= l[1] + list.getHeight();
        }

        private boolean listAtTop() {
            if (list == null || list.getVisibility() != VISIBLE) return true;
            if (list.getChildCount() == 0) return true;
            return list.getFirstVisiblePosition() == 0 && list.getChildAt(0).getTop() >= list.getPaddingTop() - 1;
        }

        @Override public boolean onInterceptTouchEvent(MotionEvent ev) {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downY = ev.getRawY(); downX = ev.getRawX();
                    lastY = downY; lastT = System.currentTimeMillis(); lastVelY = 0f;
                    startTrans = getTranslationY();
                    dragging = false;
                    break;
                case MotionEvent.ACTION_MOVE: {
                    float dy = ev.getRawY() - downY;
                    float dx = Math.abs(ev.getRawX() - downX);
                    if (dy > slop && dy > dx && startTrans <= 0.5f) {
                        boolean onCard = card != null && ev.getY() >= card.getTop() && ev.getY() <= card.getBottom();
                        if (onCard && (!touchOnList(ev.getX(), ev.getY()) || listAtTop())) {
                            dragging = true;
                            downY = ev.getRawY() - (getTranslationY() - startTrans);   // continuity
                            return true;
                        }
                    }
                    break;
                }
            }
            return false;
        }

        @Override public boolean onTouchEvent(MotionEvent ev) {
            if (!dragging) return super.onTouchEvent(ev);
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_MOVE: {
                    long now = System.currentTimeMillis();
                    float y = ev.getRawY();
                    float dt = now - lastT;
                    if (dt > 0) { lastVelY = (y - lastY) / dt * 1000f; lastY = y; lastT = now; }   // px/s, +down
                    float t = Math.max(0f, startTrans + (y - downY));
                    setTranslationY(t);
                    float h = Math.max(getHeight(), 1);
                    applyDim(targetDim * Math.max(0f, 1f - t / h));
                    break;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    dragging = false;
                    float t = getTranslationY();
                    if (release != null) release.onRelease(t, ev.getActionMasked() == MotionEvent.ACTION_UP ? lastVelY : 0f);
                    break;
                }
            }
            return true;
        }
    }

    static int dp(Context ctx, float v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    private static void loadMore(final DouyinApi dy, final String platform, final Item item, final Handler main, final CommentAdapter adapter,
                                 final LinearLayout status, final TextView statusText, final ProgressBar bar,
                                 final ListView list, final TextView more, final int[] cursor, final boolean[] hasMore,
                                 final boolean[] loading, final boolean isMore) {
        loading[0] = true;
        if (isMore) more.setText("加载中…");
        final int c = cursor[0];
        new Thread(new Runnable() { @Override public void run() {
            try {
                final DouyinApi.CommentResult r = dy.comments(item.id, c);
                main.post(new Runnable() { @Override public void run() {
                    loading[0] = false;
                    bar.setVisibility(View.GONE);
                    if (!r.comments.isEmpty()) {
                        adapter.addAll(r.comments);
                        cursor[0] = adapter.getCount();
                        hasMore[0] = r.hasMore;
                        status.setVisibility(View.GONE);
                        list.setVisibility(View.VISIBLE);
                        more.setVisibility(r.hasMore ? View.VISIBLE : View.GONE);
                        more.setText("加载更多");
                    } else {
                        if (adapter.getCount() == 0) {
                            status.setVisibility(View.VISIBLE);
                            statusText.setText(r.message.isEmpty() ? "还没有评论" : r.message);
                        }
                        more.setVisibility(View.GONE);
                    }
                }});
            } catch (Throwable t) {
                final String msg = FeedManagerMessages.friendly(t);
                main.post(new Runnable() { @Override public void run() {
                    loading[0] = false;
                    bar.setVisibility(View.GONE);
                    if (adapter.getCount() == 0) { statusText.setText(msg); } else { more.setText("加载失败，点这里重试"); more.setVisibility(View.VISIBLE); }
                }});
            }
        }}).start();
    }

    public interface OnUserClick { void onClick(Comment c); }

    private static Context unwrap(Context c) {
        if (c instanceof android.app.Activity) return c;   // v6.8: an Activity IS the context we need for startActivity()
        Context cur = c;
        while (cur instanceof android.content.ContextWrapper) {
            Context base = ((android.content.ContextWrapper) cur).getBaseContext();
            if (base == null || base == cur) break;
            if (base instanceof android.app.Activity) return base;
            cur = base;
        }
        return cur;
    }

    static class Holder {
        FrameLayout avatarBox;
        TextView initial;
        CircleImageView avatar;
        TextView sub;
        TextView body;
    }

    static class CommentAdapter extends BaseAdapter {
        private static final int[] PALETTE = { 0xFFE57373, 0xFF64B5F6, 0xFF81C784, 0xFFFFB74D, 0xFFBA68C8, 0xFF4DB6AC, 0xFFF06292, 0xFF9575CD };
        private final Context ctx;
        private final String platform;
        private final List<Comment> data = new ArrayList<Comment>();
        private final float density;
        private final OnUserClick userClick;
        CommentAdapter(Context c, String platform, OnUserClick click) { ctx = c; this.platform = platform; density = c.getResources().getDisplayMetrics().density; userClick = click; }
        void addAll(List<Comment> more) { data.addAll(more); notifyDataSetChanged(); }
        @Override public int getCount() { return data.size(); }
        @Override public Object getItem(int position) { return data.get(position); }
        @Override public long getItemId(int position) { return position; }
        @Override public View getView(int position, View convertView, ViewGroup parent) {
            View row = convertView;
            Holder h;
            if (row != null) {
                h = (Holder) row.getTag();
            } else {
                LinearLayout r = new LinearLayout(ctx);
                r.setOrientation(LinearLayout.HORIZONTAL);
                int p = dp(ctx, 12);
                int top = dp(ctx, 8), bottom = dp(ctx, 8);
                r.setPadding(0, top, 0, bottom);
                r.setLayoutParams(new AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                h = new Holder();
                int av = dp(ctx, AVATAR_DP);
                h.avatarBox = new FrameLayout(ctx);
                h.initial = new TextView(ctx);
                h.initial.setTextColor(Color.WHITE);
                h.initial.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                h.initial.setGravity(Gravity.CENTER);
                h.initial.getPaint().setFakeBoldText(true);
                h.avatarBox.addView(h.initial, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
                h.avatar = new CircleImageView(ctx);
                h.avatar.setScaleType(ImageView.ScaleType.CENTER_CROP);
                h.avatarBox.addView(h.avatar, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
                LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(av, av);
                alp.rightMargin = p;
                alp.topMargin = dp(ctx, 2);
                r.addView(h.avatarBox, alp);
                LinearLayout col = new LinearLayout(ctx);
                col.setOrientation(LinearLayout.VERTICAL);
                h.sub = new TextView(ctx);
                h.sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
                h.sub.setTextColor(0xFF8A8A8E);
                h.sub.setSingleLine(true);
                h.sub.setEllipsize(android.text.TextUtils.TruncateAt.END);
                h.body = new TextView(ctx);
                h.body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                h.body.setTextColor(0xFFEDEDED);
                h.body.setLineSpacing(0, 1.15f);
                h.body.setPadding(0, dp(ctx, 3), 0, 0);
                col.addView(h.sub, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
                col.addView(h.body, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
                r.addView(col, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                r.setTag(h);
                row = r;
            }
            final Comment c = data.get(position);
            String name = (c.author == null || c.author.isEmpty()) ? "网友" : c.author;
            // v6.7: avatar and name open the commenter's author page
            View.OnClickListener oc = new View.OnClickListener() { @Override public void onClick(View v) { if (userClick != null) userClick.onClick(c); } };
            h.avatarBox.setOnClickListener(oc);
            h.sub.setOnClickListener(oc);
            h.sub.setText(name + (c.likes > 0 ? "　⬇️　" + c.likes + " 赞" : ""));   // v6.7: 名称和赞之间改下箭头
            h.body.setText(c.text == null ? "" : c.text);
            // avatar: coloured circle + first character as the placeholder; the real picture covers it once loaded
            String first = name.substring(0, 1);
            h.initial.setText(first);
            int color = PALETTE[Math.abs(name.hashCode()) % PALETTE.length];
            GradientDrawable circle = new GradientDrawable();
            circle.setShape(GradientDrawable.OVAL);
            circle.setColor(color);
            h.avatarBox.setBackground(circle);
            String url = c.avatarUrl == null ? "" : c.avatarUrl;
            if (url.isEmpty()) {
                h.avatar.setTag("");
                h.avatar.setImageDrawable(null);
            } else {
                ImageLoader.load(url, h.avatar, avatarHeaders(url), null);
            }
            return row;
        }

        private Map<String, String> avatarHeaders(String url) {
            if ("ks".equals(platform)) {
                return com.sanhe.sv.net.Http.map("User-Agent", com.sanhe.sv.net.KsApi.UA, "Referer", "https://www.kuaishou.com/");
            }
            if (url.contains("kuaishou") || url.contains("yximgs") || url.contains("kwaicdn")) {
                return com.sanhe.sv.net.Http.map("User-Agent", com.sanhe.sv.net.KsApi.UA, "Referer", "https://www.kuaishou.com/");
            }
            return com.sanhe.sv.net.Http.map("User-Agent", com.sanhe.sv.net.DouyinApi.UA, "Referer", "https://www.douyin.com/");
        }
    }
}
