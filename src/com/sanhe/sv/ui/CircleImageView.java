package com.sanhe.sv.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.ImageView;

/**
 * Square ImageView whose picture is clipped to a circle (author avatars, comment avatars, feed capsules).
 * v6.9: the old version only did canvas.clipPath() inside onDraw — on some phones/ROMs that is ignored for
 * hardware-accelerated views and the avatar showed up as an uncut square sticking out over the white ring.
 * Now the circle is enforced three ways: an oval ViewOutlineProvider + clipToOutline, a BitmapShader circle
 * drawn directly when the picture is a bitmap, and the old clipPath as a last fallback.
 */
public class CircleImageView extends ImageView {
    private final Path clip = new Path();
    private final Paint bmpPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Matrix mtx = new Matrix();
    private Bitmap shaderBmp;
    private BitmapShader shader;
    private int bgColor = 0;          // 0 = no placeholder fill; setFillColor() to show a grey disc while loading

    public CircleImageView(Context c) {
        super(c);
        setScaleType(ScaleType.CENTER_CROP);
        setClipToOutline(true);
        setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View view, Outline outline) {
                int l = view.getPaddingLeft(), t = view.getPaddingTop();
                int r = view.getWidth() - view.getPaddingRight(), b = view.getHeight() - view.getPaddingBottom();
                if (r - l <= 0 || b - t <= 0) { outline.setEmpty(); return; }
                outline.setOval(l, t, r, b);
            }
        });
    }

    /** v6.9: solid colour disc drawn behind the picture (e.g. grey placeholder while the avatar downloads). */
    public void setFillColor(int color) { bgColor = color; invalidate(); }

    @Override protected void onDraw(Canvas canvas) {
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) { super.onDraw(canvas); return; }
        int l = getPaddingLeft(), t = getPaddingTop();
        int cw = w - l - getPaddingRight(), ch = h - t - getPaddingBottom();
        float cx = l + cw / 2f, cy = t + ch / 2f;
        float rad = Math.min(cw, ch) / 2f;
        if (rad <= 0) return;
        if (bgColor != 0) {
            fillPaint.setColor(bgColor);
            canvas.drawCircle(cx, cy, rad, fillPaint);
        }
        Drawable d = getDrawable();
        if (d == null) return;
        Bitmap bmp = null;
        if (d instanceof BitmapDrawable) bmp = ((BitmapDrawable) d).getBitmap();
        if (bmp != null && !bmp.isRecycled() && bmp.getWidth() > 0 && bmp.getHeight() > 0) {
            if (bmp != shaderBmp || shader == null) {
                shaderBmp = bmp;
                shader = new BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                bmpPaint.setShader(shader);
            }
            // centre-crop: scale the bitmap so it covers the circle, centred
            float bw = bmp.getWidth(), bh = bmp.getHeight();
            float sc = Math.max((rad * 2f) / bw, (rad * 2f) / bh);
            mtx.reset();
            mtx.setScale(sc, sc);
            mtx.postTranslate(cx - bw * sc / 2f, cy - bh * sc / 2f);
            shader.setLocalMatrix(mtx);
            canvas.drawCircle(cx, cy, rad, bmpPaint);
            return;
        }
        if (d instanceof ColorDrawable) return;
        // vector / other drawables: draw them through the old circular clip path
        clip.reset();
        clip.addCircle(cx, cy, rad, Path.Direction.CW);
        int save = canvas.save();
        canvas.clipPath(clip);
        super.onDraw(canvas);
        canvas.restoreToCount(save);
    }
}
