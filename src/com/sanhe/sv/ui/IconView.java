package com.sanhe.sv.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;

/** Hand-drawn icons so the APK needs no image resources: heart / broken heart / comment / person. */
public class IconView extends View {
    public static final int HEART = 0, POOP = 1, COMMENT = 2, PERSON = 3, PLAY = 4, DOWNLOAD = 5, LIVE = 6, VIDEO = 7, SWITCH = 8;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private int type = HEART;
    private boolean active = false;
    private int inactiveColor = 0xB3FFFFFF;
    private int activeColor = 0xFFFF2D55;

    public IconView(Context c, int type) {
        super(c);
        this.type = type;
        p.setStyle(Paint.Style.FILL);
        // v3.7: 垃圾 uses exactly the same colours as 评论 / 很赞 — plain white normally, the same active red (was orange-red)
        if (type == POOP) { inactiveColor = 0xFFFFFFFF; activeColor = 0xFFFF2D55; }
        if (type == HEART) inactiveColor = 0xFFFFFFFF;                                  // v3.5: same plain white as 评论
        if (type == COMMENT || type == PERSON || type == DOWNLOAD || type == LIVE || type == VIDEO || type == SWITCH) inactiveColor = 0xFFFFFFFF;
    }

    public void setActive(boolean a) { if (active != a) { active = a; invalidate(); } }
    /** v3.2: switch the glyph in place (left-column live button: LIVE waves <-> video camera). */
    public void setType(int t) { if (type != t) { type = t; inactiveColor = 0xFFFFFFFF; activeColor = 0xFFFF2D55; invalidate(); } }
    public boolean isActive() { return active; }

    @Override protected void onDraw(Canvas cv) {
        float w = getWidth(), h = getHeight();
        if (type == PLAY) { drawPlay(cv, w, h); return; }
        if (type == HEART) { drawSoftHeart(cv, w, h, false); return; }
        if (type == POOP) { drawTrash(cv, w, h); return; }     // v4.8: 垃圾 = lid + handle + tapered bin with three slots
        // plain icon, no outline (v2.1): the scaled-up black copy looked heavy on bright frames
        p.setStyle(Paint.Style.FILL);
        p.setColor(active ? activeColor : inactiveColor);
        drawShape(cv, w, h);
    }

    /** v3.4: rounded filled heart (很赞) / broken heart with a zigzag crack (垃圾). Soft drop shadow, no outline. */
    private void drawSoftHeart(Canvas cv, float w, float h, boolean broken) {
        Path heart = heartPath(w, h);
        Path glyph = heart;
        if (broken) {
            Path crack = new Path();
            float cx = w / 2f, g = w * 0.042f;
            crack.moveTo(cx - g, h * 0.16f);
            crack.lineTo(cx - w * 0.095f - g, h * 0.38f);
            crack.lineTo(cx + w * 0.070f - g, h * 0.55f);
            crack.lineTo(cx - w * 0.050f - g, h * 0.72f);
            crack.lineTo(cx + w * 0.005f - g, h * 0.96f);
            crack.lineTo(cx + w * 0.005f + g, h * 0.96f);
            crack.lineTo(cx - w * 0.050f + g, h * 0.72f);
            crack.lineTo(cx + w * 0.070f + g, h * 0.55f);
            crack.lineTo(cx - w * 0.095f + g, h * 0.38f);
            crack.lineTo(cx + g, h * 0.16f);
            crack.close();
            glyph = new Path();
            try { glyph.op(heart, crack, Path.Op.DIFFERENCE); } catch (Throwable t) { glyph = heart; }
            if (glyph.isEmpty()) glyph = heart;
        }
        p.setStyle(Paint.Style.FILL);
        // v3.5: flat glyph like 评论 (no drop shadow / outline) — plain white, red when active
        p.setColor(active ? activeColor : inactiveColor);
        cv.drawPath(glyph, p);
    }

    /**
     * v4.8: 垃圾 (dislike) — a plain white trash can matching the reference picture: a wide rounded lid with a
     * small rounded handle on top, a tapered body with rounded bottom corners and three rounded vertical slots
     * punched out of it (so the video shows through, like the teal slots in the reference). Same white as
     * 评论 / 很赞; turns the shared active red once tapped (same behaviour as before).
     */
    private void drawTrash(Canvas cv, float w, float h) {
        p.setStyle(Paint.Style.FILL);
        p.setColor(active ? activeColor : inactiveColor);
        // handle (small rounded nub on the lid)
        cv.drawRoundRect(new RectF(w * 0.395f, h * 0.045f, w * 0.605f, h * 0.27f), w * 0.06f, w * 0.06f, p);
        // lid (wide rounded bar)
        cv.drawRoundRect(new RectF(w * 0.075f, h * 0.205f, w * 0.925f, h * 0.325f), w * 0.06f, w * 0.06f, p);
        // body: tapered trapezoid, rounded bottom corners
        float top = h * 0.385f, bot = h * 0.945f;
        float tL = w * 0.175f, tR = w * 0.825f, bL = w * 0.235f, bR = w * 0.775f;
        float r = w * 0.055f;
        Path body = new Path();
        body.moveTo(tL, top);
        body.lineTo(tR, top);
        body.lineTo(bR, bot - r);
        body.quadTo(bR, bot, bR - r, bot);
        body.lineTo(bL + r, bot);
        body.quadTo(bL, bot, bL, bot - r);
        body.close();
        // three rounded slots
        Path slots = new Path();
        float sw = w * 0.070f, sTop = h * 0.475f, sBot = h * 0.815f;
        float[] cxs = {w * 0.375f, w * 0.50f, w * 0.625f};
        for (float cx : cxs) slots.addRoundRect(new RectF(cx - sw / 2f, sTop, cx + sw / 2f, sBot), sw / 2f, sw / 2f, Path.Direction.CW);
        Path glyph;
        try { glyph = new Path(); glyph.op(body, slots, Path.Op.DIFFERENCE); } catch (Throwable t) { glyph = body; }
        if (glyph.isEmpty()) glyph = body;
        cv.drawPath(glyph, p);
    }

    private static Path heartPath(float w, float h) {
        float cx = w / 2f;
        Path pth = new Path();
        pth.moveTo(cx, h * 0.885f);
        pth.cubicTo(w * 0.10f, h * 0.63f, w * 0.035f, h * 0.42f, w * 0.145f, h * 0.25f);
        pth.cubicTo(w * 0.255f, h * 0.065f, w * 0.44f, h * 0.10f, cx, h * 0.30f);
        pth.cubicTo(w * 0.56f, h * 0.10f, w * 0.745f, h * 0.065f, w * 0.855f, h * 0.25f);
        pth.cubicTo(w * 0.965f, h * 0.42f, w * 0.90f, h * 0.63f, cx, h * 0.885f);
        pth.close();
        return pth;
    }

    private void drawShape(Canvas cv, float w, float h) {
        switch (type) {
            case HEART: drawThumb(cv, w, h, true); break;
            case POOP: drawThumb(cv, w, h, false); break;
            case COMMENT: drawComment(cv, w, h); break;
            case DOWNLOAD: drawDownload(cv, w, h); break;
            case LIVE: drawLive(cv, w, h); break;
            case VIDEO: drawVideo(cv, w, h); break;
            case SWITCH: drawSwitch(cv, w, h); break;
            default: drawPerson(cv, w, h); break;
        }
    }

    /** Translucent round backdrop with a soft white play triangle (shown only while paused). */
    private void drawPlay(Canvas cv, float w, float h) {
        p.setColor(0x66000000);
        cv.drawCircle(w / 2f, h / 2f, Math.min(w, h) * 0.46f, p);
        Path tri = new Path();
        tri.moveTo(w * 0.40f, h * 0.29f);
        tri.lineTo(w * 0.40f, h * 0.71f);
        tri.lineTo(w * 0.73f, h * 0.50f);
        tri.close();
        p.setColor(0xCCFFFFFF);
        cv.drawPath(tri, p);
    }

    /** Down arrow into an open tray: "save to Downloads". */
    private void drawDownload(Canvas cv, float w, float h) {
        float cx = w / 2f;
        // shaft
        cv.drawRoundRect(new RectF(cx - w * 0.075f, h * 0.07f, cx + w * 0.075f, h * 0.55f), w * 0.075f, w * 0.075f, p);
        // arrow head
        Path head = new Path();
        head.moveTo(cx - w * 0.25f, h * 0.48f);
        head.lineTo(cx + w * 0.25f, h * 0.48f);
        head.lineTo(cx, h * 0.80f);
        head.close();
        cv.drawPath(head, p);
        // tray (open bracket)
        float l = w * 0.11f, r = w * 0.89f, top = h * 0.72f, bot = h * 0.93f, t = w * 0.095f;
        cv.drawRoundRect(new RectF(l, bot - t, r, bot), t * 0.6f, t * 0.6f, p);
        cv.drawRoundRect(new RectF(l, top, l + t, bot), t * 0.5f, t * 0.5f, p);
        cv.drawRoundRect(new RectF(r - t, top, r, bot), t * 0.5f, t * 0.5f, p);
    }

    /**
     * v4.8: 看直播 — a bright red filled circle with bold white "LIVE" lettering, matching the reference
     * picture (always red on white letters, regardless of active state).
     */
    private void drawLive(Canvas cv, float w, float h) {
        float cx = w / 2f, cy = h / 2f;
        float r = Math.min(w, h) * 0.47f;
        p.setStyle(Paint.Style.FILL);
        p.setColor(0xFFE8192C);
        cv.drawCircle(cx, cy, r, p);

        p.setColor(Color.WHITE);
        p.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        p.setTextAlign(Paint.Align.CENTER);
        p.setTextSize(r * 1.0f);
        // scale the lettering so "LIVE" spans about 84% of the circle's width
        float target = r * 1.70f;
        float tw = p.measureText("LIVE");
        if (tw > 0f) p.setTextSize(p.getTextSize() * (target / tw));
        Paint.FontMetrics fm = p.getFontMetrics();
        float baseY = cy - (fm.ascent + fm.descent) / 2f;
        cv.drawText("LIVE", cx, baseY, p);
        p.setTextAlign(Paint.Align.LEFT);
        p.setTypeface(android.graphics.Typeface.DEFAULT);
    }

    /** Video camera: rounded body with the lens triangle on the right. */
    /** v5.0: 清晰度切换图标 —— 上下两支反向箭头（⇄）。 */
    private void drawSwitch(Canvas cv, float w, float h) {
        float t = h * 0.135f;
        // top arrow: shaft left -> right, head on the right
        float ty = h * 0.30f;
        cv.drawRoundRect(new RectF(w * 0.10f, ty - t / 2f, w * 0.76f, ty + t / 2f), t / 2f, t / 2f, p);
        Path top = new Path();
        top.moveTo(w * 0.92f, ty);
        top.lineTo(w * 0.63f, ty - h * 0.21f);
        top.lineTo(w * 0.63f, ty + h * 0.21f);
        top.close();
        cv.drawPath(top, p);
        // bottom arrow: shaft right -> left, head on the left
        float by = h * 0.70f;
        cv.drawRoundRect(new RectF(w * 0.24f, by - t / 2f, w * 0.90f, by + t / 2f), t / 2f, t / 2f, p);
        Path bot = new Path();
        bot.moveTo(w * 0.08f, by);
        bot.lineTo(w * 0.37f, by - h * 0.21f);
        bot.lineTo(w * 0.37f, by + h * 0.21f);
        bot.close();
        cv.drawPath(bot, p);
    }

    private void drawVideo(Canvas cv, float w, float h) {
        RectF body = new RectF(w * 0.07f, h * 0.27f, w * 0.66f, h * 0.73f);
        float rad = w * 0.11f;
        cv.drawRoundRect(body, rad, rad, p);
        Path lens = new Path();
        lens.moveTo(w * 0.68f, h * 0.42f);
        lens.lineTo(w * 0.93f, h * 0.27f);
        lens.lineTo(w * 0.93f, h * 0.73f);
        lens.lineTo(w * 0.68f, h * 0.58f);
        lens.close();
        cv.drawPath(lens, p);
    }

    /** v3.3: rounded line-art thumb up (很赞) / thumb down (垃圾), plain white, no outline. */
    private void drawThumb(Canvas cv, float w, float h, boolean up) {
        cv.save();
        if (!up) { cv.rotate(180f, w / 2f, h / 2f); }       // thumb-down = the same glyph turned upside down
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
        float sw = w * 0.085f;
        p.setStrokeWidth(sw);
        // cuff (small rounded bar at the lower left)
        RectF cuff = new RectF(w * 0.10f, h * 0.50f, w * 0.26f, h * 0.90f);
        cv.drawRoundRect(cuff, sw * 0.8f, sw * 0.8f, p);
        // palm + thumb contour
        Path path = new Path();
        path.moveTo(w * 0.32f, h * 0.50f);
        path.lineTo(w * 0.58f, h * 0.14f);
        path.cubicTo(w * 0.62f, h * 0.08f, w * 0.70f, h * 0.10f, w * 0.72f, h * 0.17f);
        path.lineTo(w * 0.79f, h * 0.40f);
        path.cubicTo(w * 0.82f, h * 0.50f, w * 0.91f, h * 0.52f, w * 0.89f, h * 0.62f);
        path.lineTo(w * 0.83f, h * 0.84f);
        path.cubicTo(w * 0.81f, h * 0.90f, w * 0.74f, h * 0.90f, w * 0.66f, h * 0.90f);
        path.lineTo(w * 0.32f, h * 0.90f);
        path.lineTo(w * 0.32f, h * 0.50f);
        path.close();
        cv.drawPath(path, p);
        cv.restore();
        p.setStyle(Paint.Style.FILL);
    }

    private void drawHeart(Canvas cv, float w, float h) {
        Path path = new Path();
        float cx = w / 2f;
        path.moveTo(cx, h * 0.27f);
        path.cubicTo(cx - w * 0.08f, h * 0.04f, w * 0.04f, h * 0.06f, w * 0.04f, h * 0.36f);
        path.cubicTo(w * 0.04f, h * 0.60f, cx - w * 0.10f, h * 0.74f, cx, h * 0.95f);
        path.cubicTo(cx + w * 0.10f, h * 0.74f, w * 0.96f, h * 0.60f, w * 0.96f, h * 0.36f);
        path.cubicTo(w * 0.96f, h * 0.06f, cx + w * 0.08f, h * 0.04f, cx, h * 0.27f);
        path.close();
        cv.drawPath(path, p);
    }

    private void drawPoop(Canvas cv, float w, float h) {
        // three stacked blobs, a swirl tip and a small curl: a stylised 💩 silhouette
        cv.drawOval(new RectF(w * 0.08f, h * 0.68f, w * 0.92f, h * 0.94f), p);
        cv.drawOval(new RectF(w * 0.18f, h * 0.49f, w * 0.82f, h * 0.76f), p);
        cv.drawOval(new RectF(w * 0.27f, h * 0.31f, w * 0.73f, h * 0.56f), p);
        // curl tip
        Path tip = new Path();
        tip.moveTo(w * 0.42f, h * 0.36f);
        tip.cubicTo(w * 0.36f, h * 0.16f, w * 0.58f, h * 0.06f, w * 0.72f, h * 0.18f);
        tip.cubicTo(w * 0.78f, h * 0.24f, w * 0.70f, h * 0.30f, w * 0.64f, h * 0.26f);
        tip.cubicTo(w * 0.68f, h * 0.24f, w * 0.64f, h * 0.22f, w * 0.60f, h * 0.26f);
        tip.cubicTo(w * 0.56f, h * 0.32f, w * 0.54f, h * 0.36f, w * 0.54f, h * 0.40f);
        tip.close();
        cv.drawPath(tip, p);
    }

    private void drawComment(Canvas cv, float w, float h) {
        RectF r = new RectF(w * 0.06f, h * 0.10f, w * 0.94f, h * 0.74f);
        float rad = w * 0.22f;
        cv.drawRoundRect(r, rad, rad, p);
        Path tail = new Path();
        tail.moveTo(w * 0.24f, h * 0.66f);
        tail.lineTo(w * 0.20f, h * 0.95f);
        tail.lineTo(w * 0.46f, h * 0.70f);
        tail.close();
        cv.drawPath(tail, p);
        int saved = p.getColor();
        p.setColor(0x77000000);
        float cy = h * 0.42f, rr = w * 0.065f;
        cv.drawCircle(w * 0.30f, cy, rr, p);
        cv.drawCircle(w * 0.50f, cy, rr, p);
        cv.drawCircle(w * 0.70f, cy, rr, p);
        p.setColor(saved);
    }

    /**
     * v3.5: minimal line-art person (我的) — a thick plain-white ring for the head above a wide thick
     * arch for the shoulders, whose two ends are cut on a slant. No outline; a soft drop shadow sits
     * underneath. Proportions were measured off the reference picture.
     */
    private void drawPerson(Canvas cv, float w, float h) {
        float cx = w * 0.50f;
        // head ring
        float headCy = h * 0.356f, headR = w * 0.206f, headSw = w * 0.1212f;
        // shoulders: annulus sector of a circle centred just below the box
        float archCy = h * 1.020f, ro = w * 0.4745f, ri = w * 0.349f;
        float outA0 = 205.5f, outA1 = 334.5f, inA0 = 342.6f, inA1 = 197.4f;
        Path arch = new Path();
        arch.moveTo(cx + ro * cosd(outA0), archCy + ro * sind(outA0));
        arch.arcTo(new RectF(cx - ro, archCy - ro, cx + ro, archCy + ro), outA0, outA1 - outA0, false);
        arch.lineTo(cx + ri * cosd(inA0), archCy + ri * sind(inA0));
        arch.arcTo(new RectF(cx - ri, archCy - ri, cx + ri, archCy + ri), inA0, inA1 - inA0, false);
        arch.close();

        // soft drop shadow (two faint offset copies)
        p.setColor(0x30000000);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(headSw);
        cv.drawCircle(cx, headCy + h * 0.034f, headR, p);
        p.setColor(0x22000000);
        cv.drawCircle(cx, headCy + h * 0.058f, headR, p);
        p.setColor(0x30000000);
        p.setStyle(Paint.Style.FILL);
        cv.save(); cv.translate(0f, h * 0.034f); cv.drawPath(arch, p); cv.restore();
        p.setColor(0x22000000);
        cv.save(); cv.translate(0f, h * 0.058f); cv.drawPath(arch, p); cv.restore();

        // the glyph itself: plain white, red when active
        p.setColor(active ? activeColor : inactiveColor);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(headSw);
        cv.drawCircle(cx, headCy, headR, p);
        p.setStyle(Paint.Style.FILL);
        cv.drawPath(arch, p);
    }

    private static float cosd(float deg) { return (float) Math.cos(Math.toRadians(deg)); }
    private static float sind(float deg) { return (float) Math.sin(Math.toRadians(deg)); }
}
