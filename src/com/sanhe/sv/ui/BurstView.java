package com.sanhe.sv.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;

import java.util.ArrayList;
import java.util.Random;

/**
 * Lightweight particle burst drawn on top of the feed page: red/pink hearts when the
 * viewer likes a clip, brown poop-ish blobs when they mark it as trash.
 * Purely decorative: never consumes touch events.
 */
public class BurstView extends View {
    private static final int HEART = 0, BLOB = 1;

    private static class P {
        float x, y, vx, vy, size, rot, vr, life, maxLife;
        int color, kind;
    }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final ArrayList<P> list = new ArrayList<>();
    private final Random rnd = new Random();
    private final Path heartPath = new Path();
    private boolean running = false;

    public BurstView(Context c) {
        super(c);
        setWillNotDraw(false);
        setClickable(false);
        setFocusable(false);
    }

    /** Spawn a burst centred at (cx, cy) in this view's coordinates. */
    public void burst(float cx, float cy, boolean like) {
        float d = getResources().getDisplayMetrics().density;
        int n = like ? 16 : 14;
        for (int i = 0; i < n; i++) {
            P p = new P();
            p.x = cx + (rnd.nextFloat() - 0.5f) * 8 * d;
            p.y = cy + (rnd.nextFloat() - 0.5f) * 8 * d;
            if (like) {
                // hearts fan upward and to the left (away from the screen edge)
                double ang = Math.toRadians(-160 + rnd.nextFloat() * 140); // mostly up, leaning left
                float sp = (140 + rnd.nextFloat() * 260) * d;
                p.vx = (float) Math.cos(ang) * sp;
                p.vy = (float) Math.sin(ang) * sp;
                p.kind = HEART;
                p.size = (12 + rnd.nextFloat() * 14) * d;
                int[] cols = {0xFFFF2D55, 0xFFFF4D6D, 0xFFFF6B81, 0xFFFF8FA3, 0xFFFFB3C1, 0xFFFF1E3C};
                p.color = cols[rnd.nextInt(cols.length)];
                p.maxLife = 0.65f + rnd.nextFloat() * 0.45f;
                p.vr = (rnd.nextFloat() - 0.5f) * 260;
            } else {
                // brown blobs pop out in all directions, then fall with gravity
                double ang = Math.toRadians(-180 + rnd.nextFloat() * 180); // upper half, left side biased
                float sp = (120 + rnd.nextFloat() * 300) * d;
                p.vx = (float) Math.cos(ang) * sp * 1.15f;
                p.vy = (float) Math.sin(ang) * sp - 60 * d;
                p.kind = BLOB;
                p.size = (9 + rnd.nextFloat() * 12) * d;
                int[] cols = {0xFFFFFFFF, 0xFFE2E2E6, 0xFFC4C4C9, 0xFFA8A8AE};   // v4.8: neutral white/grey to match the 垃圾 bin
                p.color = cols[rnd.nextInt(cols.length)];
                p.maxLife = 0.6f + rnd.nextFloat() * 0.4f;
                p.vr = (rnd.nextFloat() - 0.5f) * 400;
            }
            p.rot = rnd.nextFloat() * 360;
            p.life = 0;
            list.add(p);
        }
        if (!running) { running = true; postInvalidateOnAnimation(); }
    }

    public void clear() { list.clear(); running = false; }

    @Override protected void onDraw(Canvas cv) {
        if (list.isEmpty()) { running = false; return; }
        long now = System.nanoTime();
        float dt = lastNs == 0 ? 0.016f : Math.min(0.032f, (now - lastNs) / 1e9f);
        lastNs = now;
        float d = getResources().getDisplayMetrics().density;
        float grav = 900 * d;
        for (int i = list.size() - 1; i >= 0; i--) {
            P p = list.get(i);
            p.life += dt;
            if (p.life >= p.maxLife) { list.remove(i); continue; }
            p.x += p.vx * dt;
            p.y += p.vy * dt;
            p.vy += (p.kind == HEART ? grav * 0.25f : grav) * dt;
            p.vx *= (1f - 1.4f * dt);
            p.rot += p.vr * dt;
            float t = p.life / p.maxLife;
            float alpha = t < 0.6f ? 1f : Math.max(0f, 1f - (t - 0.6f) / 0.4f);
            float scale = t < 0.15f ? (0.5f + t / 0.15f * 0.7f) : 1.2f - 0.2f * (t - 0.15f) / 0.85f;
            paint.setAlpha((int) (alpha * 255));
            paint.setColor(p.color);
            cv.save();
            cv.translate(p.x, p.y);
            cv.rotate(p.rot);
            float s = p.size * scale;
            if (p.kind == HEART) drawHeart(cv, s);
            else drawBlob(cv, s);
            cv.restore();
        }
        if (list.isEmpty()) { running = false; lastNs = 0; return; }
        postInvalidateOnAnimation();
    }

    private long lastNs = 0;

    private void drawHeart(Canvas cv, float s) {
        heartPath.reset();
        float w = s, h = s;
        heartPath.moveTo(0, h * 0.35f);
        heartPath.cubicTo(-w * 0.55f, -h * 0.1f, -w * 0.35f, -h * 0.55f, 0, -h * 0.2f);
        heartPath.cubicTo(w * 0.35f, -h * 0.55f, w * 0.55f, -h * 0.1f, 0, h * 0.35f);
        heartPath.close();
        cv.drawPath(heartPath, paint);
    }

    private void drawBlob(Canvas cv, float s) {
        // soft round blob with a lighter top highlight
        int base = paint.getColor();
        int alpha = paint.getAlpha();
        cv.drawCircle(0, 0, s * 0.5f, paint);
        paint.setColor(Color.argb((int) (alpha * 0.35f), 255, 230, 190));
        cv.drawCircle(-s * 0.14f, -s * 0.16f, s * 0.16f, paint);
        paint.setColor(base);
        paint.setAlpha(alpha);
    }
}
