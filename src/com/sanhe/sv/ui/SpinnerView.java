package com.sanhe.sv.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.SystemClock;
import android.view.View;

/**
 * v3.3: self-drawn loading spinner (dark translucent disc + rotating white arc).
 * Replaces the framework ProgressBar, which was not painted reliably on some phones.
 */
public class SpinnerView extends View {
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arc = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF oval = new RectF();
    private boolean spinning = false;
    private long lastStep = 0;
    private float angle = 0f;

    public SpinnerView(Context c) {
        super(c);
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(0xB3000000);
        arc.setStyle(Paint.Style.STROKE);
        arc.setColor(0xFFFFFFFF);
        arc.setStrokeCap(Paint.Cap.ROUND);
    }

    @Override protected void onVisibilityChanged(View changed, int vis) {
        super.onVisibilityChanged(changed, vis);
        spinning = vis == VISIBLE;
        if (spinning) { lastStep = SystemClock.uptimeMillis(); postInvalidateOnAnimation(); }
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        spinning = getVisibility() == VISIBLE;
        if (spinning) postInvalidateOnAnimation();
    }

    @Override protected void onDetachedFromWindow() {
        spinning = false;
        super.onDetachedFromWindow();
    }

    @Override protected void onDraw(Canvas cv) {
        float w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        float cx = w / 2f, cy = h / 2f;
        float rad = Math.min(w, h) * 0.46f;
        // soft dark disc behind the arc so the spinner stays visible on bright frames
        cv.drawCircle(cx, cy, rad, fill);
        float sw = Math.max(2f, rad * 0.20f);
        arc.setStrokeWidth(sw);
        float r = rad - sw * 0.9f;
        oval.set(cx - r, cy - r, cx + r, cy + r);
        cv.drawArc(oval, angle, 270f, false, arc);
        if (spinning) {
            long now = SystemClock.uptimeMillis();
            long dt = Math.max(0, Math.min(64, now - lastStep));
            lastStep = now;
            angle = (angle + dt * 0.36f) % 360f;
            postInvalidateOnAnimation();
        }
    }
}
