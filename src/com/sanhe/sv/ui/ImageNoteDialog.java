package com.sanhe.sv.ui;

import android.animation.ValueAnimator;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import com.sanhe.sv.data.Downloader;
import com.sanhe.sv.model.Item;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 图文笔记全屏浏览（小红书 / 抖音图文），v17.64 重构：
 *
 * 三页回收横向分页（prev/current/next 跟手平移、速度吸附、首尾循环），
 * LruCache 图片缓存 + 前后预加载（同步命中不闪图），Matrix 双指缩放
 * （焦点缩放 1x-4x、平移钳制、双击 2x/还原动画），方向锁定
 * （横滑翻页 / 上滑关闭 / 放大平移互不打架，单图也能上滑关闭）。
 */
public final class ImageNoteDialog {
    private ImageNoteDialog() {}

    private static Dialog active;

    // ---------- 图片缓存 ----------
    private static final LruCache<String, Bitmap> CACHE = new LruCache<String, Bitmap>(
            (int) Math.max(8 * 1024, Runtime.getRuntime().maxMemory() / 1024 / 8)) {
        @Override protected int sizeOf(String key, Bitmap bm) {
            return bm.getByteCount() / 1024;
        }
    };
    private static final Set<String> IN_FLIGHT = new HashSet<String>();
    // 同一 URL 的所有等待者都登记回调；请求完成后统一通知，不再使用「最多等 15 秒」的轮询。
    private static final Map<String, List<LoadCb>> CALLBACKS = new HashMap<String, List<LoadCb>>();
    // v17.65: 当前图文会话的强引用缓存，打开时预加载全部图片，滑动时同步命中不闪烁、不被 LruCache 淘汰
    private static final java.util.Map<String, Bitmap> SESSION = new java.util.HashMap<String, Bitmap>();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private interface LoadCb { void onLoaded(String url, Bitmap bm); }

    private static Bitmap cached(String url) {
        synchronized (SESSION) { Bitmap sh = SESSION.get(url); if (sh != null) return sh; }
        Bitmap hit = CACHE.get(url);
        if (hit != null) { synchronized (SESSION) { SESSION.put(url, hit); } return hit; }
        return null;
    }

    /** 缓存命中同步返回；未命中异步加载（同 URL 只发一个请求），所有回调都在主线程收到最终结果。 */
    private static Bitmap loadAsync(final Item it, final String url, final LoadCb cb) {
        Bitmap hit = cached(url);
        if (hit != null) return hit;
        synchronized (IN_FLIGHT) {
            // 进入锁后再查一次缓存，避免刚完成的请求与新建请求之间出现空窗。
            Bitmap again = cached(url);
            if (again != null) return again;
            if (IN_FLIGHT.contains(url)) {
                if (cb != null) {
                    List<LoadCb> list = CALLBACKS.get(url);
                    if (list == null) { list = new ArrayList<LoadCb>(); CALLBACKS.put(url, list); }
                    list.add(cb);
                }
                return null;
            }
            IN_FLIGHT.add(url);
            if (cb != null) {
                List<LoadCb> list = new ArrayList<LoadCb>();
                list.add(cb);
                CALLBACKS.put(url, list);
            }
        }
        new Thread(new Runnable() { @Override public void run() {
            Bitmap bm = null;
            try { bm = loadBitmap(it, url); } catch (Throwable ignored) {}
            if (bm != null) { CACHE.put(url, bm); synchronized (SESSION) { SESSION.put(url, bm); } }
            List<LoadCb> callbacks;
            synchronized (IN_FLIGHT) {
                IN_FLIGHT.remove(url);
                callbacks = CALLBACKS.remove(url);
            }
            if (callbacks != null) for (LoadCb c : callbacks) postCb(c, url, bm);
        }}, "image-load").start();
        return null;
    }

    /** 当前图最先加载；其余图片保持预加载，但最多两个预取任务同时推进，避免 8 张一起抢带宽。 */
    private static void preloadImages(final Item it) {
        if (it.images == null || it.images.isEmpty()) return;
        final List<String> queue = new ArrayList<String>();
        final int start = Math.max(0, Math.min(it.imageIndex, it.images.size() - 1));
        queue.add(it.images.get(start));
        for (int i = 0; i < it.images.size(); i++) if (i != start) queue.add(it.images.get(i));
        final int[] next = {0};
        for (int i = 0; i < 2; i++) preloadNext(it, queue, next);
    }

    private static void preloadNext(final Item it, final List<String> queue, final int[] next) {
        if (next[0] >= queue.size()) return;
        final String url = queue.get(next[0]++);
        Bitmap hit = loadAsync(it, url, new LoadCb() {
            @Override public void onLoaded(String loadedUrl, Bitmap bm) { preloadNext(it, queue, next); }
        });
        if (hit != null) preloadNext(it, queue, next);
    }

    private static void postCb(final LoadCb cb, final String url, final Bitmap bm) {
        if (cb == null) return;
        MAIN.post(new Runnable() { @Override public void run() { cb.onLoaded(url, bm); } });
    }

    public static void dismissActive() {
        if (active != null) {
            try { active.dismiss(); } catch (Throwable ignored) {}
            active = null;
        }
    }

    public static boolean isShowing() { return active != null && active.isShowing(); }

    public static void show(Context ctx, Item it) { show(ctx, it, null); }

    /** onDismiss：关闭后回调（调用方用来恢复底层视频播放）。 */
    public static void show(final Context ctx, final Item it, final Runnable onDismiss) {
        if (it == null || it.images == null || it.images.isEmpty()) {
            if (onDismiss != null) onDismiss.run();
            return;
        }
        dismissActive();
        synchronized (SESSION) { SESSION.clear(); }
        // 当前页优先，其余图片限流预加载；加载完成仍会通知当前页的回调。
        preloadImages(it);

        final Dialog d = new Dialog(ctx, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        final FrameLayout root = new FrameLayout(ctx);
        root.setBackgroundColor(Color.BLACK);

        final PagerView pager = new PagerView(ctx, it);
        root.addView(pager, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        pager.onDismissRequest = new Runnable() { @Override public void run() { d.dismiss(); } };

        final ProgressBar spinner = new ProgressBar(ctx);
        FrameLayout.LayoutParams spLP = new FrameLayout.LayoutParams(dp(ctx, 44), dp(ctx, 44));
        spLP.gravity = Gravity.CENTER;
        spinner.setVisibility(View.GONE);
        root.addView(spinner, spLP);
        pager.spinner = spinner;

        // 顶部：计数 + 作者/标题
        LinearLayout top = new LinearLayout(ctx);
        top.setOrientation(LinearLayout.VERTICAL);
        top.setGravity(Gravity.CENTER_HORIZONTAL);
        top.setPadding(dp(ctx, 24), dp(ctx, 44), dp(ctx, 24), 0);
        final TextView counter = new TextView(ctx);
        counter.setTextColor(Color.WHITE);
        counter.setTextSize(14);
        counter.setShadowLayer(4f, 0f, 0f, Color.BLACK);
        counter.setGravity(Gravity.CENTER);
        top.addView(counter);
        String head = "";
        if (it.author != null && !it.author.isEmpty()) head = it.author;
        if (it.title != null && !it.title.trim().isEmpty())
            head = head.isEmpty() ? it.title.trim() : head + " · " + it.title.trim();
        if (!head.isEmpty()) {
            TextView headTv = new TextView(ctx);
            headTv.setText(head);
            headTv.setTextColor(0xE6FFFFFF);
            headTv.setTextSize(13);
            headTv.setSingleLine(true);
            headTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
            headTv.setGravity(Gravity.CENTER);
            headTv.setShadowLayer(4f, 0f, 0f, Color.BLACK);
            top.addView(headTv);
        }
        FrameLayout.LayoutParams topLP = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        topLP.gravity = Gravity.TOP;
        root.addView(top, topLP);
        pager.counter = counter;

        // 多图底部小滑块：细白线 + 小圆点，拖动时连续切图；位于下载按钮上方，不挡图片操作。
        if (it.images.size() > 1) {
            ImageSeekBar seek = new ImageSeekBar(ctx, it.images.size(), new ImageSeekBar.Callback() {
                @Override public void onSeek(int index, boolean dragging) { pager.onScrubSeek(index); }
                @Override public void onSeekEnd() { pager.onScrubEnd(); }
            });
            FrameLayout.LayoutParams seekLP = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, dp(ctx, 56));
            seekLP.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            seekLP.leftMargin = dp(ctx, 24);
            seekLP.rightMargin = dp(ctx, 24);
            seekLP.bottomMargin = dp(ctx, 84);
            root.addView(seek, seekLP);
            pager.slider = seek;
        }
        pager.updateCounter();

        // 底部下载按钮：只显示下载图标（v17.65，用户要求去掉「下载」文字）
        final FrameLayout dl = new FrameLayout(ctx);
        dl.setBackground(borderBg());
        dl.setContentDescription("下载");
        IconView dlIcon = new IconView(ctx, IconView.DOWNLOAD);
        FrameLayout.LayoutParams dlIconLP = new FrameLayout.LayoutParams(dp(ctx, 26), dp(ctx, 26));
        dlIconLP.gravity = Gravity.CENTER;
        dl.addView(dlIcon, dlIconLP);
        FrameLayout.LayoutParams dlLP = new FrameLayout.LayoutParams(dp(ctx, 52), dp(ctx, 52));
        dlLP.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        dlLP.bottomMargin = dp(ctx, 28);
        root.addView(dl, dlLP);
        dl.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                int total = it.images.size();
                if (total == 1) { downloadOne(ctx, it, 0); return; }
                showDownloadPopup(ctx, v, it, pager.currentIndex());
            }
        });

        d.setContentView(root);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.BLACK));
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
            w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        d.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
            @Override public void onDismiss(android.content.DialogInterface di) {
                if (active == d) active = null;
                pager.release();
                if (onDismiss != null) onDismiss.run();
            }
        });
        active = d;
        d.show();
        pager.bindAll();
    }

    /** 贴近下载按钮的小弹窗：下载当前图 / 下载全部图。 */
    private static void showDownloadPopup(final Context ctx, View anchor, final Item it, final int cur) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xE62A2A2E);
        bg.setCornerRadius(dp(ctx, 14));
        bg.setStroke(1, 0x33FFFFFF);
        box.setBackground(bg);
        box.setPadding(dp(ctx, 6), dp(ctx, 6), dp(ctx, 6), dp(ctx, 6));
        final PopupWindow pop = new PopupWindow(box,
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true);
        pop.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        pop.setOutsideTouchable(true);
        pop.setElevation(dp(ctx, 8));
        String[] labels = {"下载当前图", "下载全部图（" + it.images.size() + " 张）"};
        for (int i = 0; i < labels.length; i++) {
            final int which = i;
            TextView tv = new TextView(ctx);
            tv.setText(labels[i]);
            tv.setTextColor(Color.WHITE);
            tv.setTextSize(15);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(dp(ctx, 22), dp(ctx, 11), dp(ctx, 22), dp(ctx, 11));
            tv.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    pop.dismiss();
                    if (which == 0) downloadOne(ctx, it, cur);
                    else downloadAll(ctx, it);
                }
            });
            box.addView(tv);
            if (i == 0) {
                View line = new View(ctx);
                line.setBackgroundColor(0x2AFFFFFF);
                box.addView(line, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, 1));
            }
        }
        box.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int xOff = (anchor.getWidth() - box.getMeasuredWidth()) / 2;
        int yOff = -(box.getMeasuredHeight() + anchor.getHeight() + dp(ctx, 10));
        pop.showAsDropDown(anchor, xOff, yOff);
    }

    private static int dp(Context ctx, float v) {
        return (int) (v * ctx.getResources().getDisplayMetrics().density + 0.5f);
    }

    private static GradientDrawable borderBg() {
        GradientDrawable g = new GradientDrawable();
        g.setColor(0x66000000);
        g.setCornerRadius(999f);
        g.setStroke(2, Color.WHITE);
        return g;
    }

    // ================= 三页分页 + 缩放 =================
    private static final class PagerView extends FrameLayout {
        private final Item item;
        private final int total;
        private int cur;
        private final Page[] pages = new Page[3];   // 0=prev 1=current 2=next
        private float dragX = 0f;                    // 横向拖动偏移（px）
        private float dragY = 0f;                    // 上滑关闭偏移（px，<=0）
        private ValueAnimator settleAnim;
        private boolean settling = false;

        // 缩放状态（只作用于 current 页）：scale 相对 fit 尺寸，left/top 为图片矩形左上角
        private float zoomScale = 1f;
        private float zoomLeft = 0f, zoomTop = 0f;
        private ValueAnimator zoomAnim;

        private static final int MODE_NONE = 0, MODE_H = 1, MODE_V = 2, MODE_PAN = 3, MODE_PINCH = 4;
        private int mode = MODE_NONE;
        private float downX, downY, lastX, lastY;
        private float pinchDist, pinchFocusX, pinchFocusY;
        private VelocityTracker velocity;
        private final int touchSlop;
        private long lastTapTime = 0;
        private float lastTapX, lastTapY;
        private boolean movedFar = false;

        TextView counter;
        ImageSeekBar slider;
        ProgressBar spinner;
        TextView failureView;
        private final Set<String> failedUrls = new HashSet<String>();
        Runnable onDismissRequest;

        PagerView(Context ctx, Item it) {
            super(ctx);
            item = it;
            total = it.images.size();
            cur = Math.max(0, Math.min(it.imageIndex, total - 1));
            touchSlop = ViewConfiguration.get(ctx).getScaledTouchSlop();
            setBackgroundColor(Color.BLACK);
            for (int i = 0; i < 3; i++) {
                pages[i] = new Page(ctx);
                addView(pages[i].iv, new LayoutParams(
                        LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
            }
            failureView = new TextView(ctx);
            failureView.setText("图片加载失败\n点击重试");
            failureView.setTextColor(0xE6FFFFFF);
            failureView.setTextSize(15);
            failureView.setGravity(Gravity.CENTER);
            failureView.setPadding(dp(ctx, 20), dp(ctx, 14), dp(ctx, 20), dp(ctx, 14));
            GradientDrawable fbg = new GradientDrawable();
            fbg.setColor(0xCC202024);
            fbg.setCornerRadius(dp(ctx, 22));
            failureView.setBackground(fbg);
            failureView.setVisibility(GONE);
            failureView.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { retryCurrent(); }
            });
            addView(failureView, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        }

        int currentIndex() { return cur; }

        void release() {
            if (settleAnim != null) settleAnim.cancel();
            if (zoomAnim != null) zoomAnim.cancel();
            if (velocity != null) { velocity.recycle(); velocity = null; }
        }

        void updateCounter() {
            if (counter != null) counter.setText((cur + 1) + " / " + total);
            if (slider != null) slider.setProgress(total > 1 ? cur / (float) (total - 1) : 0f);
            item.imageIndex = cur;
        }

        void onScrubSeek(int target) {
            target = Math.max(0, Math.min(total - 1, target));
            if (target != cur) {
                if (settleAnim != null) settleAnim.cancel();
                settling = false;
                dragX = 0f;
                dragY = 0f;
                resetZoom();
                cur = target;
                bindAll();
            }
        }

        void onScrubEnd() {
            if (slider != null) slider.setProgress(total > 1 ? cur / (float) (total - 1) : 0f);
        }

        private int idx(int slot) {
            if (total == 1) return 0;
            int d = slot - 1;
            return ((cur + d) % total + total) % total;
        }

        void bindAll() {
            for (int slot = 0; slot < 3; slot++) bindSlot(slot);
            layoutPages();
            updateSpinner();
            updateCounter();
        }

        private void bindSlot(final int slot) {
            final Page p = pages[slot];
            p.index = idx(slot);
            p.url = item.images.get(p.index);
            failedUrls.remove(p.url);
            p.iv.setVisibility(total == 1 && slot != 1 ? INVISIBLE : VISIBLE);
            Bitmap hit = loadAsync(item, p.url, new LoadCb() {
                @Override public void onLoaded(String url, Bitmap bm) {
                    // 只更新仍绑定同一 URL 的页；成功或最终失败都结束当前页的转圈状态。
                    if (!url.equals(p.url)) return;
                    if (bm != null) {
                        failedUrls.remove(url);
                        p.setBitmap(bm, getWidth(), getHeight());
                        if (slot == 1) applyZoomMatrix();
                    } else {
                        failedUrls.add(url);
                    }
                    updateSpinner();
                }
            });
            if (hit != null) { failedUrls.remove(p.url); p.setBitmap(hit, getWidth(), getHeight()); }
            else p.setBitmap(null, getWidth(), getHeight());
            if (slot == 1) applyZoomMatrix();
        }

        private void retryCurrent() {
            failedUrls.remove(pages[1].url);
            bindSlot(1);
            updateSpinner();
        }

        private void updateSpinner() {
            if (spinner == null) return;
            boolean failed = pages[1].bitmap == null && failedUrls.contains(pages[1].url);
            spinner.setVisibility(pages[1].bitmap == null && !failed ? VISIBLE : GONE);
            if (failureView != null) failureView.setVisibility(failed ? VISIBLE : GONE);
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            super.onSizeChanged(w, h, ow, oh);
            for (int i = 0; i < 3; i++) {
                pages[i].refit(w, h);
                if (i != 1) pages[i].applyFit();
            }
            clampZoom();
            applyZoomMatrix();
            layoutPages();
        }

        /** 三页按 dragX 平移；current 页另加 dragY（上滑关闭时整组上移）。 */
        private void layoutPages() {
            int w = getWidth();
            for (int slot = 0; slot < 3; slot++) {
                pages[slot].iv.setTranslationX((slot - 1) * w + dragX);
                pages[slot].iv.setTranslationY(dragY);
            }
            float alpha = dragY < 0 ? Math.max(0.25f, 1f + dragY / (getHeight() * 0.9f)) : 1f;
            setAlpha(alpha);
        }

        // ---------- 缩放 ----------
        private void applyZoomMatrix() {
            Page p = pages[1];
            if (p.bitmap == null) return;
            if (zoomScale <= 1.001f) {
                p.applyFit();
            } else {
                Matrix m = new Matrix();
                float s = p.baseScale * zoomScale;
                m.setScale(s, s);
                m.postTranslate(zoomLeft, zoomTop);
                p.iv.setImageMatrix(m);
            }
        }

        private void clampZoom() {
            Page p = pages[1];
            int w = getWidth(), h = getHeight();
            if (w == 0 || h == 0 || p.bitmap == null) return;
            float rw = p.fitW * zoomScale, rh = p.fitH * zoomScale;
            zoomLeft = rw <= w ? (w - rw) / 2f : Math.max(w - rw, Math.min(0f, zoomLeft));
            zoomTop = rh <= h ? (h - rh) / 2f : Math.max(h - rh, Math.min(0f, zoomTop));
        }

        private void resetZoom() {
            if (zoomAnim != null) zoomAnim.cancel();
            zoomScale = 1f;
            Page p = pages[1];
            zoomLeft = p.fitLeft; zoomTop = p.fitTop;
            applyZoomMatrix();
        }

        private void animateZoom(final float toScale, float focusX, float focusY) {
            Page p = pages[1];
            if (p.bitmap == null) return;
            final float fromScale = zoomScale, fromLeft = zoomLeft, fromTop = zoomTop;
            float toLeft, toTop;
            if (toScale <= 1.001f) {
                toLeft = p.fitLeft; toTop = p.fitTop;
            } else {
                float ratio = toScale / Math.max(0.01f, fromScale);
                toLeft = focusX - (focusX - fromLeft) * ratio;
                toTop = focusY - (focusY - fromTop) * ratio;
            }
            // 先按目标钳制
            float keepScale = zoomScale, keepL = zoomLeft, keepT = zoomTop;
            zoomScale = toScale; zoomLeft = toLeft; zoomTop = toTop; clampZoom();
            toLeft = zoomLeft; toTop = zoomTop;
            zoomScale = keepScale; zoomLeft = keepL; zoomTop = keepT;
            final float fToLeft = toLeft, fToTop = toTop;
            if (zoomAnim != null) zoomAnim.cancel();
            zoomAnim = ValueAnimator.ofFloat(0f, 1f);
            zoomAnim.setDuration(240);
            zoomAnim.setInterpolator(new DecelerateInterpolator());
            zoomAnim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override public void onAnimationUpdate(ValueAnimator a) {
                    float t = (Float) a.getAnimatedValue();
                    zoomScale = fromScale + (toScale - fromScale) * t;
                    zoomLeft = fromLeft + (fToLeft - fromLeft) * t;
                    zoomTop = fromTop + (fToTop - fromTop) * t;
                    applyZoomMatrix();
                }
            });
            zoomAnim.start();
        }

        // ---------- 翻页吸附 ----------
        private void settleTo(final int dir, float velX) {
            // dir: -1 上一张（dragX->+W） 0 回位 +1 下一张（dragX->-W）
            int w = getWidth();
            if (w == 0) return;
            final float from = dragX;
            final float to = dir == 0 ? 0f : -dir * w;
            float dist = Math.abs(to - from);
            long dur = velX > 1 ? (long) Math.min(320, Math.max(140, dist / velX * 1000f)) : 240;
            if (settleAnim != null) settleAnim.cancel();
            settling = true;
            settleAnim = ValueAnimator.ofFloat(from, to);
            settleAnim.setDuration(dur);
            settleAnim.setInterpolator(new DecelerateInterpolator(1.6f));
            settleAnim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override public void onAnimationUpdate(ValueAnimator a) {
                    dragX = (Float) a.getAnimatedValue();
                    layoutPages();
                }
            });
            settleAnim.addListener(new android.animation.AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(android.animation.Animator a) {
                    settling = false;
                    dragX = 0f;
                    if (dir != 0 && total > 1) {
                        cur = ((cur + dir) % total + total) % total;
                        resetZoom();
                        bindAll();
                    } else {
                        layoutPages();
                    }
                }
                @Override public void onAnimationCancel(android.animation.Animator a) {
                    settling = false;
                }
            });
            settleAnim.start();
        }

        private void settleVertical(final boolean dismiss) {
            final float from = dragY;
            final float to = dismiss ? -getHeight() * 0.6f : 0f;
            ValueAnimator a = ValueAnimator.ofFloat(from, to);
            a.setDuration(dismiss ? 200 : 220);
            a.setInterpolator(new DecelerateInterpolator());
            a.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override public void onAnimationUpdate(ValueAnimator an) {
                    dragY = (Float) an.getAnimatedValue();
                    layoutPages();
                }
            });
            a.addListener(new android.animation.AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(android.animation.Animator an) {
                    if (dismiss) {
                        if (onDismissRequest != null) onDismissRequest.run();
                    } else { dragY = 0f; layoutPages(); }
                }
            });
            a.start();
        }

        // ---------- 触摸 ----------
        @Override public boolean onTouchEvent(MotionEvent e) {
            if (velocity == null) velocity = VelocityTracker.obtain();
            velocity.addMovement(e);
            int action = e.getActionMasked();
            switch (action) {
                case MotionEvent.ACTION_DOWN: {
                    if (settling) { movedFar = true; return true; }
                    if (zoomAnim != null) zoomAnim.cancel();
                    mode = MODE_NONE;
                    movedFar = false;
                    downX = lastX = e.getX();
                    downY = lastY = e.getY();
                    return true;
                }
                case MotionEvent.ACTION_POINTER_DOWN: {
                    if (e.getPointerCount() == 2) {
                        mode = MODE_PINCH;
                        movedFar = true;
                        if (dragX != 0f) { dragX = 0f; layoutPages(); }
                        if (dragY != 0f) { dragY = 0f; layoutPages(); }
                        pinchDist = pointerDist(e);
                        pinchFocusX = (e.getX(0) + e.getX(1)) / 2f;
                        pinchFocusY = (e.getY(0) + e.getY(1)) / 2f;
                        // 初始化缩放矩形（从 fit 态开始捏）
                        if (zoomScale <= 1.001f) {
                            zoomScale = 1f;
                            zoomLeft = pages[1].fitLeft;
                            zoomTop = pages[1].fitTop;
                        }
                    }
                    return true;
                }
                case MotionEvent.ACTION_MOVE: {
                    if (mode == MODE_PINCH && e.getPointerCount() >= 2) {
                        float dist = pointerDist(e);
                        float fx = (e.getX(0) + e.getX(1)) / 2f;
                        float fy = (e.getY(0) + e.getY(1)) / 2f;
                        if (pinchDist > 0 && pages[1].bitmap != null) {
                            float newScale = Math.max(0.85f, Math.min(4f, zoomScale * dist / pinchDist));
                            float ratio = newScale / zoomScale;
                            zoomLeft = fx - (fx - zoomLeft) * ratio + (fx - pinchFocusX);
                            zoomTop = fy - (fy - zoomTop) * ratio + (fy - pinchFocusY);
                            zoomScale = newScale;
                            if (zoomScale > 1f) clampZoom();
                            applyZoomMatrix();
                        }
                        pinchDist = dist;
                        pinchFocusX = fx; pinchFocusY = fy;
                        return true;
                    }
                    float x = e.getX(), y = e.getY();
                    float dx = x - lastX, dy = y - lastY;
                    if (mode == MODE_NONE) {
                        float adx = Math.abs(x - downX), ady = Math.abs(y - downY);
                        if (adx > touchSlop || ady > touchSlop) {
                            movedFar = true;
                            if (zoomScale > 1.01f) mode = MODE_PAN;
                            else if (adx >= ady && total > 1) mode = MODE_H;
                            else mode = MODE_V;
                            // 锁定后把已走的位移补上，避免起步丢一段
                            if (mode == MODE_H) dragX = x - downX;
                            if (mode == MODE_V) dragY = Math.min(0f, y - downY);
                            layoutPages();
                        }
                    } else if (mode == MODE_H) {
                        dragX += dx;
                        // 首尾循环不做阻尼；单图已在锁定阶段排除
                        layoutPages();
                    } else if (mode == MODE_V) {
                        dragY = Math.min(0f, dragY + dy);
                        layoutPages();
                    } else if (mode == MODE_PAN) {
                        zoomLeft += dx;
                        zoomTop += dy;
                        clampZoom();
                        applyZoomMatrix();
                    }
                    lastX = x; lastY = y;
                    return true;
                }
                case MotionEvent.ACTION_POINTER_UP: {
                    if (mode == MODE_PINCH) {
                        // 松手小于 1x 回弹；剩余手指重新锚定，避免跳变
                        if (zoomScale < 1f) animateZoom(1f, pinchFocusX, pinchFocusY);
                        int remain = e.getActionIndex() == 0 ? 1 : 0;
                        if (remain < e.getPointerCount()) {
                            lastX = downX = e.getX(remain);
                            lastY = downY = e.getY(remain);
                        }
                        mode = zoomScale > 1.01f ? MODE_PAN : MODE_NONE;
                        movedFar = true;   // 捏合后的抬手不算点击
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    velocity.computeCurrentVelocity(1000);
                    float vx = velocity.getXVelocity();
                    float vy = velocity.getYVelocity();
                    velocity.recycle(); velocity = null;
                    int w = getWidth();
                    if (mode == MODE_H) {
                        int dir = 0;
                        if (dragX < -w * 0.25f || vx < -900) dir = 1;
                        else if (dragX > w * 0.25f || vx > 900) dir = -1;
                        settleTo(dir, Math.abs(vx));
                    } else if (mode == MODE_V) {
                        boolean dismiss = dragY < -dp(getContext(), 110) || vy < -1200;
                        settleVertical(dismiss);
                    } else if (mode == MODE_PAN) {
                        clampZoom();
                        applyZoomMatrix();
                    } else if (!movedFar && action == MotionEvent.ACTION_UP) {
                        // 双击检测
                        long now = System.currentTimeMillis();
                        float tx = e.getX(), ty = e.getY();
                        if (now - lastTapTime < 300
                                && Math.hypot(tx - lastTapX, ty - lastTapY) < dp(getContext(), 48)) {
                            lastTapTime = 0;
                            if (zoomScale > 1.01f) animateZoom(1f, tx, ty);
                            else animateZoom(2f, tx, ty);
                        } else {
                            lastTapTime = now; lastTapX = tx; lastTapY = ty;
                        }
                    }
                    mode = MODE_NONE;
                    return true;
                }
                default:
                    return true;
            }
        }

        private float pointerDist(MotionEvent e) {
            return (float) Math.hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1));
        }

        /** 单页：ImageView + fit 矩阵参数。 */
        private static final class Page {
            final ImageView iv;
            int index = -1;
            String url = "";
            Bitmap bitmap;
            float baseScale = 1f, fitW = 0f, fitH = 0f, fitLeft = 0f, fitTop = 0f;

            Page(Context ctx) {
                iv = new ImageView(ctx);
                iv.setScaleType(ImageView.ScaleType.MATRIX);
                iv.setBackgroundColor(Color.BLACK);
            }

            void setBitmap(Bitmap bm, int w, int h) {
                bitmap = bm;
                iv.setImageBitmap(bm);
                refit(w, h);
                applyFit();
            }

            void refit(int w, int h) {
                if (bitmap == null || w == 0 || h == 0) return;
                baseScale = Math.min((float) w / bitmap.getWidth(), (float) h / bitmap.getHeight());
                fitW = bitmap.getWidth() * baseScale;
                fitH = bitmap.getHeight() * baseScale;
                fitLeft = (w - fitW) / 2f;
                fitTop = (h - fitH) / 2f;
            }

            void applyFit() {
                if (bitmap == null) return;
                Matrix m = new Matrix();
                m.setScale(baseScale, baseScale);
                m.postTranslate(fitLeft, fitTop);
                iv.setImageMatrix(m);
            }
        }
    }

    /** 明显可拖动的胶囊手柄：双箭头 + 加宽轨道 + 大尺寸触控区域。 */
    private static final class ImageSeekBar extends View {
        interface Callback {
            void onSeek(int index, boolean dragging);
            void onSeekEnd();
        }

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int total;
        private final Callback callback;
        private float progress = 0f;
        private float touchProgress = 0f;
        private boolean dragging = false;

        ImageSeekBar(Context ctx, int total, Callback callback) {
            super(ctx);
            this.total = Math.max(1, total);
            this.callback = callback;
            setContentDescription("左右滑动切换图片");
        }

        void setProgress(float p) {
            if (dragging) return;
            progress = Math.max(0f, Math.min(1f, p));
            invalidate();
        }

        // 拖动中手柄半宽 26dp，加上阴影与 4dp 安全边距后内缩 30dp；两端不再超出 View 边界。
        private float trackLeft() {
            float d = getResources().getDisplayMetrics().density;
            return 30f * d;
        }

        private float trackRight() {
            float d = getResources().getDisplayMetrics().density;
            return Math.max(trackLeft(), getWidth() - 30f * d);
        }

        private void drawArrow(Canvas canvas, float tipX, float cy, int dir, float density) {
            android.graphics.Path p = new android.graphics.Path();
            p.moveTo(tipX - dir * 5f * density, cy - 6f * density);
            p.lineTo(tipX, cy);
            p.lineTo(tipX - dir * 5f * density, cy + 6f * density);
            canvas.drawPath(p, paint);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float d = getResources().getDisplayMetrics().density;
            float left = trackLeft(), right = trackRight(), cy = getHeight() / 2f;
            float p = dragging ? touchProgress : progress;
            float activeX = left + (right - left) * p;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0xB8222834);
            canvas.drawRoundRect(left, cy - 6f * d, right, cy + 6f * d, 6f * d, 6f * d, paint);
            paint.setColor(0xFF55C7F5);
            canvas.drawRoundRect(left, cy - 6f * d, activeX, cy + 6f * d, 6f * d, 6f * d, paint);

            float hw = (dragging ? 52f : 48f) * d, hh = (dragging ? 36f : 32f) * d;
            paint.setColor(0x52000000);
            canvas.drawRoundRect(activeX - hw / 2f + 2f * d, cy - hh / 2f + 3f * d,
                    activeX + hw / 2f + 2f * d, cy + hh / 2f + 3f * d, hh / 2f, hh / 2f, paint);
            paint.setColor(0xFFF5FAFF);
            canvas.drawRoundRect(activeX - hw / 2f, cy - hh / 2f, activeX + hw / 2f, cy + hh / 2f,
                    hh / 2f, hh / 2f, paint);

            paint.setColor(0xFF172536);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(2.4f * d);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            drawArrow(canvas, activeX - 8f * d, cy, -1, d);
            drawArrow(canvas, activeX + 8f * d, cy, 1, d);
            paint.setStyle(Paint.Style.FILL);
        }

        private void updateTouch(MotionEvent e) {
            float left = trackLeft(), right = trackRight();
            float span = Math.max(1f, right - left);
            touchProgress = Math.max(0f, Math.min(1f, (e.getX() - left) / span));
            int index = Math.round(touchProgress * (total - 1));
            if (callback != null) callback.onSeek(index, true);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                dragging = true;
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                updateTouch(e);
                invalidate();
                return true;
            }
            if (action == MotionEvent.ACTION_MOVE && dragging) {
                updateTouch(e);
                invalidate();
                return true;
            }
            if (action == MotionEvent.ACTION_UP && dragging) {
                updateTouch(e);
                dragging = false;
                if (callback != null) callback.onSeekEnd();
                invalidate();
                performClick();
                return true;
            }
            if (action == MotionEvent.ACTION_CANCEL && dragging) {
                dragging = false;
                if (callback != null) callback.onSeekEnd();
                invalidate();
                return true;
            }
            return false;
        }

        @Override public boolean performClick() { return super.performClick(); }
    }

    // ================= 下载（逻辑不变） =================
    private static Bitmap loadBitmap(Item it, String url) {
        // v17.72: 小红书原图域名偶发连不上/极慢，换备用域名重试，不再一直转圈
        java.util.List<String> tries = new java.util.ArrayList<>();
        tries.add(url);
        if (url.contains("sns-img-bd.xhscdn.com")) {
            tries.add(url.replace("sns-img-bd.xhscdn.com", "sns-img-qc.xhscdn.com"));
            tries.add(url.replace("https://sns-img-bd.xhscdn.com/", "https://ci.xiaohongshu.com/"));
        }
        for (String u : tries) {
            Bitmap bm = loadBitmapOnce(it, u);
            if (bm != null) return bm;
        }
        try { com.sanhe.sv.diag.Diag.log("Clip", "image load failed host=" + new URL(url).getHost() + " tries=" + tries.size()); } catch (Throwable ignored) {}
        return null;
    }

    private static Bitmap loadBitmapOnce(Item it, String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setInstanceFollowRedirects(true);
            c.setConnectTimeout(8000);
            c.setReadTimeout(15000);
            if ("dy".equals(it.platform)) {
                c.setRequestProperty("User-Agent", com.sanhe.sv.net.DouyinApi.UA);
                c.setRequestProperty("Referer", "https://www.douyin.com/");
            } else if ("xhs".equals(it.platform)) {
                c.setRequestProperty("User-Agent",
                        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36");
                c.setRequestProperty("Referer", "https://www.xiaohongshu.com/");
            }
            c.setRequestProperty("Accept", "image/avif,image/webp,image/*,*/*;q=0.8");
            InputStream in = c.getInputStream();
            try {
                // 先读全量字节再按尺寸采样解码，避免超大原图 OOM
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                byte[] raw = bos.toByteArray();
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(raw, 0, raw.length, bounds);
                BitmapFactory.Options opt = new BitmapFactory.Options();
                int sample = 1;
                while (bounds.outWidth / (sample * 2) >= 2048 || bounds.outHeight / (sample * 2) >= 2048) {
                    sample *= 2;
                    if (sample >= 16) break;
                }
                opt.inSampleSize = sample;
                return BitmapFactory.decodeByteArray(raw, 0, raw.length, opt);
            } finally { try { in.close(); } catch (Throwable ignored) {} }
        } catch (Throwable t) { return null; }
        finally { if (c != null) try { c.disconnect(); } catch (Throwable ignored) {} }
    }

    private static void downloadOne(final Context ctx, Item it, int index) {
        int total = it.images.size();
        if (index < 0 || index >= total) return;
        final String url = it.images.get(index);
        final String name = Downloader.buildImageName(it, index, total);
        Toast.makeText(ctx, "开始下载…", Toast.LENGTH_SHORT).show();
        Downloader.downloadImage(ctx, it, url, name, new Downloader.Cb() {
            @Override public void onDone(String nm, String where) {
                MAIN.post(new Runnable() { @Override public void run() {
                    Toast.makeText(ctx.getApplicationContext(), "已保存到" + where + "：" + nm, Toast.LENGTH_SHORT).show();
                }});
            }
            @Override public void onError(String m) {
                MAIN.post(new Runnable() { @Override public void run() {
                    Toast.makeText(ctx.getApplicationContext(), "下载失败：" + m, Toast.LENGTH_SHORT).show();
                }});
            }
        });
    }

    private static void downloadAll(final Context ctx, final Item it) {
        final int total = it.images.size();
        Toast.makeText(ctx, "开始下载 " + total + " 张图…", Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() { @Override public void run() {
            int ok = 0, fail = 0;
            for (int i = 0; i < total; i++) {
                final Object lock = new Object();
                final Boolean[] box = new Boolean[1];
                String nm = Downloader.buildImageName(it, i, total);
                Downloader.downloadImage(ctx, it, it.images.get(i), nm, new Downloader.Cb() {
                    @Override public void onDone(String s, String w) { synchronized (lock) { box[0] = Boolean.TRUE; } }
                    @Override public void onError(String m) { synchronized (lock) { box[0] = Boolean.FALSE; } }
                });
                for (int w = 0; w < 300; w++) {
                    synchronized (lock) { if (box[0] != null) break; }
                    try { Thread.sleep(100); } catch (Exception ignored) {}
                }
                synchronized (lock) { if (Boolean.TRUE.equals(box[0])) ok++; else fail++; }
            }
            final int fok = ok, ffail = fail;
            MAIN.post(new Runnable() { @Override public void run() {
                if (ffail == 0) Toast.makeText(ctx.getApplicationContext(), "已保存 " + fok + " 张到手机「下载」文件夹", Toast.LENGTH_SHORT).show();
                else Toast.makeText(ctx.getApplicationContext(), "保存了 " + fok + " 张，失败 " + ffail + " 张", Toast.LENGTH_SHORT).show();
            }});
        }}, "dl-all-img").start();
    }
}
