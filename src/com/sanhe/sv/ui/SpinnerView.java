package com.sanhe.sv.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.SystemClock;
import android.view.View;

/**
 * v3.4: self-drawn loading spinner (dark translucent disc + rotating white arc) that drives itself.
 * The old version only called postInvalidateOnAnimation() from onVisibilityChanged/onDraw, which
 * could stop after a single frame (GONE -> VISIBLE before the view was attached, tab switches,
 * parent re-layout), leaving a black screen with no spinner. This one runs its own animation
 * runnable for as long as it is attached and VISIBLE, and restarts it on every attach /
 * visibility / window-visibility change.
 */
public class SpinnerView extends View {
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arc = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF oval = new RectF();
    private boolean running = false;
    private long lastStep = 0;
    private float angle = 0f;

    private final Runnable spin = new Runnable() {
        @Override public void run() {
            if (!running) return;
            if (!isAttachedToWindow() || getVisibility() != VISIBLE || getWindowVisibility() != VISIBLE) {
                running = false;
                return;
            }
            long now = SystemClock.uptimeMillis();
            long dt = Math.max(0, Math.min(64, now - lastStep));
            lastStep = now;
            angle = (angle + dt * 0.36f) % 360f;
            invalidate();
            postOnAnimation(this);
        }
    };

    public SpinnerView(Context c) {
        super(c);
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(0xB3000000);
        arc.setStyle(Paint.Style.STROKE);
        arc.setColor(0xFFFFFFFF);
        arc.setStrokeCap(Paint.Cap.ROUND);
    }

    private void kick() {
        boolean want = isAttachedToWindow() && getVisibility() == VISIBLE && getWindowVisibility() == VISIBLE;
        if (want && !running) {
            running = true;
            lastStep = SystemClock.uptimeMillis();
            invalidate();
            postOnAnimation(spin);
        } else if (!want) {
            running = false;
            removeCallbacks(spin);
        }
        invalidate();
    }

    @Override public void setVisibility(int v) {
        super.setVisibility(v);
        kick();
    }

    @Override protected void onVisibilityChanged(View changed, int vis) {
        super.onVisibilityChanged(changed, vis);
        kick();
    }

    @Override protected void onWindowVisibilityChanged(int vis) {
        super.onWindowVisibilityChanged(vis);
        kick();
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        kick();
    }

    @Override protected void onDetachedFromWindow() {
        running = false;
        removeCallbacks(spin);
        super.onDetachedFromWindow();
    }

    @Override protected void onDraw(Canvas cv) {
        float w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        float cx = w / 2f, cy = h / 2f;
        float rad = Math.min(w, h) * 0.46f;
        cv.drawCircle(cx, cy, rad, fill);
        float sw = Math.max(2f, rad * 0.20f);
        arc.setStrokeWidth(sw);
        float r = rad - sw * 0.9f;
        oval.set(cx - r, cy - r, cx + r, cy + r);
        cv.drawArc(oval, angle, 270f, false, arc);
    }
}
