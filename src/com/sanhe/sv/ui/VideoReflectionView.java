package com.sanhe.sv.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;

/**
 * v5.0: 横屏视频下方的高斯模糊倒影。
 *
 * 竖屏窗口里放横屏视频时，画面按宽度居中、上下留黑；这里在视频下缘紧贴一块和视频等宽的镜像：
 * 取画面最底下一条 → 上下翻转 → 三次盒式模糊（近似高斯）→ 逐行从 ~0.35 的透明度淡出到 0。
 * 每 ~600ms 从正在播放的 TextureView 抓一张很小的画面更新倒影（不流畅也至少是静态效果）。
 * 竖屏视频、横屏全屏（转屏）、直播、作者作品页都不显示倒影。
 */
public class VideoReflectionView extends View {
    private final CropVideoView video;
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
    private final Handler main = new Handler(Looper.getMainLooper());
    private Bitmap bmp;
    private boolean allowed = false;
    private boolean busy = false;
    private long lastTick = 0;
    private final int capW = 240;            // width of the low-res capture used to build the reflection
    private final float density;

    public VideoReflectionView(Context c, CropVideoView video) {
        super(c);
        this.video = video;
        this.density = c.getResources().getDisplayMetrics().density;
        setWillNotDraw(false);
        setClickable(false);
        setFocusable(false);
    }

    /** Called by the feed page when the window shape / mode changes (portrait + a video clip on screen). */
    public void setAllowed(boolean a) {
        if (allowed == a) return;
        allowed = a;
        if (!a) { clear(); }
        invalidate();
    }

    public boolean isAllowed() { return allowed; }

    public void clear() {
        if (bmp != null) { bmp = null; invalidate(); }
    }

    private int dp(float v) { return Math.round(v * density); }

    /** Reflection rectangle in this view's coordinates: {left, top, right, bottom} or null when nothing to draw. */
    private float[] geom() {
        int w = getWidth(), h = getHeight();
        int vw = video == null ? 0 : video.getVideoWidth();
        int vh = video == null ? 0 : video.getVideoHeight();
        if (!allowed || w <= 0 || h <= 0 || vw <= 0 || vh <= 0 || vw <= vh) return null;   // portrait clip: no reflection
        float s = Math.min(w / (float) vw, h / (float) vh);
        float dw = vw * s, dh = vh * s;
        float left = (w - dw) / 2f;
        float bottom = (h - dh) / 2f + dh;                 // picture bottom edge (letterboxed, centred)
        float space = h - bottom;
        if (space <= dp(6)) return null;                   // no black area under the picture (e.g. full-screen landscape)
        float refH = Math.min(dh * 0.34f, space * 0.98f);
        if (refH < dp(8)) return null;
        return new float[] { left, bottom, left + dw, bottom + refH };
    }

    /** Called from the feed page's periodic tick (main thread). Captures a fresh frame when needed. */
    public void tick() {
        if (!allowed || busy) return;
        if (geom() == null) { clear(); return; }
        long now = SystemClock.uptimeMillis();
        if (bmp != null && now - lastTick < 520) return;
        lastTick = now;
        busy = true;
        final int vw = getWidth(), vh = getHeight();
        final float[] g = geom();
        Thread t = new Thread(new Runnable() { @Override public void run() {
            Bitmap out = null;
            try {
                int capH = Math.max(1, Math.round(capW * (float) vh / vw));
                Bitmap cap = video.getBitmap(capW, capH);
                if (cap != null) {
                    out = build(cap, vw, vh, g);
                    if (cap != out) cap.recycle();
                }
            } catch (Throwable ignored) {}
            final Bitmap ready = out;
            main.post(new Runnable() { @Override public void run() {
                busy = false;
                if (ready == null) return;
                if (!allowed) { ready.recycle(); return; }
                bmp = ready;
                invalidate();
            }});
        }}, "refl-capture");
        t.setDaemon(true);
        t.start();
    }

    /** Low-res capture -> mirrored bottom strip, blurred, faded. */
    private Bitmap build(Bitmap cap, int vw, int vh, float[] g) {
        int cw = cap.getWidth(), ch = cap.getHeight();
        float fx = cw / (float) vw, fy = ch / (float) vh;
        int ow = Math.max(4, Math.round((g[2] - g[0]) * fx));
        int oh = Math.max(4, Math.round((g[3] - g[1]) * fy));
        int[] src = new int[cw * ch];
        cap.getPixels(src, 0, cw, 0, 0, cw, ch);
        int[] px = new int[ow * oh];
        int x0 = Math.round(g[0] * fx);
        int picW = Math.round((g[2] - g[0]) * fx);
        int bottomRow = Math.min(ch, Math.round(g[1] * fy));
        for (int y = 0; y < oh; y++) {
            int sy = bottomRow - 1 - y;                    // mirror: the picture's last row is at the top of the reflection
            if (sy < 0) sy = 0;
            if (sy >= ch) sy = ch - 1;
            int rowOff = sy * cw, outOff = y * ow;
            for (int x = 0; x < ow; x++) {
                int sx = x0 + (picW <= 0 ? 0 : Math.round(x * (float) picW / ow));
                if (sx < 0) sx = 0;
                if (sx >= cw) sx = cw - 1;
                px[outOff + x] = src[rowOff + sx];
            }
        }
        int r = Math.max(2, Math.round(oh * 0.26f));       // ~20dp blur on a phone screen
        int[] tmp = new int[ow * oh];
        for (int pass = 0; pass < 3; pass++) {
            boxBlur(px, tmp, ow, oh, r);
            System.arraycopy(tmp, 0, px, 0, px.length);
        }
        for (int y = 0; y < oh; y++) {
            float t = oh <= 1 ? 0f : y / (float) (oh - 1);
            int ai = Math.round(255f * 0.36f * (float) Math.pow(1f - t, 1.35));
            if (ai < 0) ai = 0;
            if (ai > 255) ai = 255;
            int off = y * ow;
            for (int x = 0; x < ow; x++) px[off + x] = (ai << 24) | (px[off + x] & 0x00FFFFFF);
        }
        Bitmap out = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888);
        out.setPixels(px, 0, ow, 0, 0, ow, oh);
        return out;
    }

    /** Separable box blur (opaque RGB) — three passes approximate a Gaussian. */
    private static void boxBlur(int[] src, int[] dst, int w, int h, int r) {
        int[] tmp = new int[w * h];
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int rr = 0, gg = 0, bb = 0, n = 0;
                for (int k = -r; k <= r; k++) {
                    int xx = x + k;
                    if (xx < 0) xx = 0; else if (xx >= w) xx = w - 1;
                    int c = src[row + xx];
                    rr += (c >> 16) & 255; gg += (c >> 8) & 255; bb += c & 255; n++;
                }
                tmp[row + x] = 0xFF000000 | ((rr / n) << 16) | ((gg / n) << 8) | (bb / n);
            }
        }
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int rr = 0, gg = 0, bb = 0, n = 0;
                for (int k = -r; k <= r; k++) {
                    int yy = y + k;
                    if (yy < 0) yy = 0; else if (yy >= h) yy = h - 1;
                    int c = tmp[yy * w + x];
                    rr += (c >> 16) & 255; gg += (c >> 8) & 255; bb += c & 255; n++;
                }
                dst[y * w + x] = 0xFF000000 | ((rr / n) << 16) | ((gg / n) << 8) | (bb / n);
            }
        }
    }

    @Override protected void onDraw(Canvas cv) {
        if (!allowed || bmp == null || bmp.isRecycled()) return;
        float[] g = geom();
        if (g == null) return;
        android.graphics.RectF dst = new android.graphics.RectF(g[0], g[1], g[2], g[3]);
        try { cv.drawBitmap(bmp, null, dst, paint); } catch (Throwable ignored) {}
    }
}
