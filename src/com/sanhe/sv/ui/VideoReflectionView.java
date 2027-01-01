package com.sanhe.sv.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * v5.0 / v5.6: 横屏视频上下两条高斯模糊倒影（实时逐帧刷新）。
 *
 * 竖屏窗口里放横屏视频时，画面按宽度居中、上下留黑；这里在视频下缘紧贴一块和视频等宽的镜像（向下渐隐），
 * v5.6 起在上方也放一块对称的镜像（向上渐隐），两块高度都按上下可用黑边自适应、不会占太多。
 * v5.6: 不再每 600ms 定时截一张 —— CropVideoView 每画一帧（onSurfaceTextureUpdated）就通知 onFrame()，
 * 后台单线程做「小图抓取 → 镜像取条 → 三次盒式模糊 → 逐行渐隐」，主线程只负责 drawBitmap；
 * 抓的是 192px 宽的小图并在后台线程里做模糊，主线程不做任何模糊计算。帧率/耗时每 3 秒写一条 diag 日志。
 * 竖屏视频、横屏全屏（转屏）、直播、作者作品页都不显示倒影。
 */
public class VideoReflectionView extends View {
    private final CropVideoView video;
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final float density;
    private final int capW = 192;

    private volatile boolean allowed = false;
    private volatile boolean busy = false;
    private volatile long lastStart = 0;

    // double-buffered strips: index 0 / 1 ; main draws `shown`, worker writes `1 - shown`
    private final Bitmap[] bot = new Bitmap[2];
    private final Bitmap[] top = new Bitmap[2];
    private volatile int shown = -1;
    private int cur = 0;                       // buffer index currently shown (worker-side bookkeeping)
    private volatile float[] gBot = null;      // {l,t,r,b}
    private volatile float[] gTop = null;

    private ExecutorService exec;
    private String logPlatform = "refl";

    // stats (main thread)
    private long winStart = 0;
    private int winFrames = 0, winSkips = 0, winUpdates = 0;
    private long winCapMs = 0, winWorkMs = 0;
    private long lastCapMs = 0, lastWorkMs = 0;

    public VideoReflectionView(Context c, CropVideoView video) {
        super(c);
        this.video = video;
        this.density = c.getResources().getDisplayMetrics().density;
        setWillNotDraw(false);
        setClickable(false);
        setFocusable(false);
    }

    public void setLogPlatform(String p) { this.logPlatform = p == null ? "refl" : p; }

    /** Called by the feed page when the window shape / mode changes (portrait + a landscape clip on screen). */
    public void setAllowed(boolean a) {
        if (allowed == a) return;
        allowed = a;
        if (!a) { clear(); }
        invalidate();
    }

    public boolean isAllowed() { return allowed; }

    public void clear() {
        shown = -1;
        gBot = null; gTop = null;
        invalidate();
    }

    private int dp(float v) { return Math.round(v * density); }

    private void ensureExec() {
        if (exec != null) return;
        exec = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "refl-worker");
                t.setDaemon(true);
                return t;
            }
        });
    }

    /**
     * v5.6: called on the main thread from CropVideoView.onSurfaceTextureUpdated for EVERY video frame.
     * Captures at most one frame per worker round-trip; frames that arrive while the worker is still busy are skipped.
     */
    public void onFrame() {
        if (!allowed) return;
        long now = SystemClock.uptimeMillis();
        if (winStart == 0) winStart = now;
        winFrames++;
        if (busy) { winSkips++; statTick(now); return; }
        if (now - lastStart < 8) return;             // at most ~1 capture per display frame
        start(now);
        statTick(now);
    }

    /** Fallback poll from the feed page (only captures when no frame-driven update happened recently, e.g. paused). */
    public void tick() {
        if (!allowed || busy) return;
        long now = SystemClock.uptimeMillis();
        if (now - lastStart < 520) return;
        if (shown >= 0 && now - lastCapAt < 520) return;
        start(now);
    }

    private long lastCapAt = 0;

    private void start(long now) {
        lastStart = now;
        busy = true;
        ensureExec();
        try { exec.execute(job); } catch (Throwable t) { busy = false; }
    }

    /** Adds the worker timings reported on the main thread and writes a diag line every 3 s. */
    private void statTick(long now) {
        if (winStart == 0) return;
        long dt = now - winStart;
        if (dt < 3000) return;
        double secs = dt / 1000.0;
        double fps = winUpdates / secs;
        long capAvg = winUpdates > 0 ? winCapMs / winUpdates : 0;
        long workAvg = winUpdates > 0 ? winWorkMs / winUpdates : 0;
        try {
            com.sanhe.sv.diag.Diag.dlog(logPlatform, "refl", "updates/s=" + String.format(java.util.Locale.US, "%.1f", fps)
                    + " window=" + String.format(java.util.Locale.US, "%.1f", secs) + "s"
                    + " framesSeen=" + winFrames + " updates=" + winUpdates + " skippedBusy=" + winSkips
                    + " capAvgMs=" + capAvg + " workAvgMs=" + workAvg
                    + " lastCapMs=" + lastCapMs + " lastWorkMs=" + lastWorkMs
                    + " buf=" + capW + "px"
                    + " topH=" + (gTop == null ? 0 : Math.round(gTop[3] - gTop[1]))
                    + " botH=" + (gBot == null ? 0 : Math.round(gBot[3] - gBot[1])));
        } catch (Throwable ignored) {}
        winStart = now; winFrames = 0; winSkips = 0; winUpdates = 0; winCapMs = 0; winWorkMs = 0;
    }

    private final Runnable job = new Runnable() { @Override public void run() {
        long t0 = SystemClock.uptimeMillis();
        try {
            int w = getWidth(), h = getHeight();
            int vw = video == null ? 0 : video.getVideoWidth();
            int vh = video == null ? 0 : video.getVideoHeight();
            if (!allowed || w <= 0 || h <= 0 || vw <= 0 || vh <= 0 || vw <= vh) { finish(t0, 0, false); return; }
            float s = Math.min(w / (float) vw, h / (float) vh);
            float dw = vw * s, dh = vh * s;
            float left = (w - dw) / 2f;
            float picTop = (h - dh) / 2f;
            float picBottom = picTop + dh;
            float spaceTop = picTop, spaceBottom = h - picBottom;
            // v7.8: the two mirror strips are taller (0.30 -> 0.55 of the picture height, and up to 92% of the
            // letterbox space) so they fill much more of the black bands above / below a landscape clip.
            // v8.0: 再加大一点高度（0.55/0.92 -> 0.62/0.98），横向铺满整个屏宽
            float refHBottom = spaceBottom > dp(6) ? Math.min(dh * 0.62f, spaceBottom * 0.98f) : 0f;
            float refHTop = spaceTop > dp(6) ? Math.min(dh * 0.62f, spaceTop * 0.98f) : 0f;
            if (refHBottom < dp(8)) refHBottom = 0f;
            if (refHTop < dp(8)) refHTop = 0f;
            if (refHBottom <= 0 && refHTop <= 0) { finish(t0, 0, false); return; }

            int capH = Math.max(1, Math.round(capW * (float) h / w));
            Bitmap cap = null;
            try { cap = video.getBitmap(capW, capH); } catch (Throwable t) { cap = null; }
            if (cap == null) { finish(t0, 0, false); return; }
            long t1 = SystemClock.uptimeMillis();
            int cw = cap.getWidth(), ch = cap.getHeight();
            if (src == null || src.length != cw * ch) src = new int[cw * ch];
            cap.getPixels(src, 0, cw, 0, 0, cw, ch);
            cap.recycle();

            int wb = 1 - cur;
            float fx = cw / (float) w, fy = ch / (float) h;
            // v7.8: blur strength stays as before — kernel sized from the old (0.30 / 0.74) strip height
            int blurPx = Math.max(2, Math.round(Math.min(dh * 0.30f, Math.min(spaceTop, spaceBottom) * 0.74f) * fy * 0.26f));
            int picWcap = cw;      // v8.0: 横向采样整个屏宽
            int xStart = 0;
            float[] rb = null, rt = null;
            if (refHBottom > 0) {
                int ow = Math.max(4, cw);   // v8.0: 倒影条取满整个屏宽
                int oh = Math.max(4, Math.round(refHBottom * fy));
                Bitmap b = build(src, cw, ch, wb, false, ow, oh, Math.round(picBottom * fy) - 1, xStart, picWcap, blurPx);
                bot[wb] = b;
                rb = new float[] { 0f, picBottom, w, picBottom + refHBottom };   // v8.0: 横向铺满整个屏宽
            }
            if (refHTop > 0) {
                int ow = Math.max(4, cw);   // v8.0: 倒影条取满整个屏宽
                int oh = Math.max(4, Math.round(refHTop * fy));
                Bitmap b = build(src, cw, ch, wb, true, ow, oh, Math.round(picTop * fy) + (oh - 1), xStart, picWcap, blurPx);
                top[wb] = b;
                rt = new float[] { 0f, picTop - refHTop, w, picTop };
            }
            long t2 = SystemClock.uptimeMillis();
            if (!allowed) { finish(t0, t2 - t1, false); return; }
            cur = wb;
            gBot = rb; gTop = rt;
            final int showNow = wb;
            final long capMs = t1 - t0, workMs = t2 - t1;
            main.post(new Runnable() { @Override public void run() {
                busy = false;
                shown = showNow;
                lastCapAt = SystemClock.uptimeMillis();
                lastCapMs = capMs; lastWorkMs = workMs;
                winUpdates++; winCapMs += capMs; winWorkMs += workMs;
                invalidate();
            }});
        } catch (Throwable t) {
            finish(t0, 0, false);
        }
    }};

    private void finish(long t0, long work, boolean ok) {
        busy = false;
    }

    /** int[] capture -> one mirrored, box-blurred, faded strip (one of the two buffers). */
    private int[] src;         // reused capture pixels (worker only)
    private int[] px, tmp;     // reused blur buffers (worker only)

    private Bitmap build(int[] s, int cw, int ch, int slot, boolean isTop, int ow, int oh, int syStart, int xStart, int picWcap, int blurPx) {
        if (px == null || px.length != ow * oh) { px = new int[ow * oh]; tmp = new int[ow * oh]; }
        for (int y = 0; y < oh; y++) {
            int sy = syStart - y;
            if (sy < 0) sy = 0;
            if (sy >= ch) sy = ch - 1;
            int rowOff = sy * cw, outOff = y * ow;
            for (int x = 0; x < ow; x++) {
                int sx = xStart + (picWcap <= 0 ? 0 : Math.round(x * (float) picWcap / ow));
                if (sx < 0) sx = 0;
                if (sx >= cw) sx = cw - 1;
                px[outOff + x] = s[rowOff + sx];
            }
        }
        int r = Math.max(2, Math.min(blurPx, Math.max(2, oh / 2)));   // v7.8: same blur radius on screen as before
        for (int pass = 0; pass < 3; pass++) {
            boxBlur(px, tmp, ow, oh, r);
            System.arraycopy(tmp, 0, px, 0, px.length);
        }
        float peak = 0.38f;
        for (int y = 0; y < oh; y++) {
            float t = oh <= 1 ? 0f : y / (float) (oh - 1);
            float f = isTop ? t : (1f - t);                       // strongest next to the picture edge, fading outwards
            int ai = Math.round(255f * peak * (float) Math.pow(f, 1.35));
            if (ai < 0) ai = 0;
            if (ai > 255) ai = 255;
            int off = y * ow;
            for (int x = 0; x < ow; x++) px[off + x] = (ai << 24) | (px[off + x] & 0x00FFFFFF);
        }
        Bitmap out = isTop ? top[slot] : bot[slot];
        if (out == null || out.getWidth() != ow || out.getHeight() != oh || out.isRecycled()) {
            out = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888);
            if (isTop) top[slot] = out; else bot[slot] = out;
        }
        out.setPixels(px, 0, ow, 0, 0, ow, oh);
        return out;
    }

    /** Separable sliding-window box blur (opaque RGB) — three passes approximate a Gaussian. O(w*h). */
    private static void boxBlur(int[] src, int[] dst, int w, int h, int r) {
        int[] tmpRow = new int[w * h];
        int win = 2 * r + 1;
        // horizontal
        for (int y = 0; y < h; y++) {
            int row = y * w;
            int rr = 0, gg = 0, bb = 0;
            for (int k = -r; k <= r; k++) {
                int xx = k < 0 ? 0 : (k >= w ? w - 1 : k);
                int c = src[row + xx];
                rr += (c >> 16) & 255; gg += (c >> 8) & 255; bb += c & 255;
            }
            for (int x = 0; x < w; x++) {
                tmpRow[row + x] = ((rr / win) << 16) | ((gg / win) << 8) | (bb / win);
                int xOut = x - r; if (xOut < 0) xOut = 0;
                int xIn = x + r + 1; if (xIn >= w) xIn = w - 1;
                int co = src[row + xOut], ci = src[row + xIn];
                rr += ((ci >> 16) & 255) - ((co >> 16) & 255);
                gg += ((ci >> 8) & 255) - ((co >> 8) & 255);
                bb += (ci & 255) - (co & 255);
            }
        }
        // vertical
        int[] colSums = new int[w * 3];
        for (int k = -r; k <= r; k++) {
            int yy = k < 0 ? 0 : (k >= h ? h - 1 : k);
            int base = yy * w;
            for (int x = 0; x < w; x++) {
                int c = tmpRow[base + x];
                colSums[x * 3] += (c >> 16) & 255; colSums[x * 3 + 1] += (c >> 8) & 255; colSums[x * 3 + 2] += c & 255;
            }
        }
        for (int y = 0; y < h; y++) {
            int base = y * w;
            for (int x = 0; x < w; x++) {
                dst[base + x] = 0xFF000000 | ((colSums[x * 3] / win) << 16) | ((colSums[x * 3 + 1] / win) << 8) | (colSums[x * 3 + 2] / win);
            }
            int yOut = y - r; if (yOut < 0) yOut = 0;
            int yIn = y + r + 1; if (yIn >= h) yIn = h - 1;
            int bOut = yOut * w, bIn = yIn * w;
            for (int x = 0; x < w; x++) {
                int co = tmpRow[bOut + x], ci = tmpRow[bIn + x];
                colSums[x * 3] += ((ci >> 16) & 255) - ((co >> 16) & 255);
                colSums[x * 3 + 1] += ((ci >> 8) & 255) - ((co >> 8) & 255);
                colSums[x * 3 + 2] += (ci & 255) - (co & 255);
            }
        }
    }

    @Override protected void onDraw(Canvas cv) {
        int idx = shown;
        if (!allowed || idx < 0) return;
        Bitmap b1 = bot[idx], b2 = top[idx];
        float[] rb = gBot, rt = gTop;
        android.graphics.RectF dst = new android.graphics.RectF();
        try {
            if (b1 != null && rb != null && !b1.isRecycled()) {
                dst.set(rb[0], rb[1], rb[2], rb[3]);
                cv.drawBitmap(b1, null, dst, paint);
            }
            if (b2 != null && rt != null && !b2.isRecycled()) {
                dst.set(rt[0], rt[1], rt[2], rt[3]);
                cv.drawBitmap(b2, null, dst, paint);
            }
        } catch (Throwable ignored) {}
    }
}
