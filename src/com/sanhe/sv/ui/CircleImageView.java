package com.sanhe.sv.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Path;
import android.widget.ImageView;

/** Square ImageView whose picture is clipped to a circle (used for author avatars). No outline. */
public class CircleImageView extends ImageView {
    private final Path clip = new Path();

    public CircleImageView(Context c) {
        super(c);
        setScaleType(ScaleType.CENTER_CROP);
    }

    @Override protected void onDraw(Canvas canvas) {
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) { super.onDraw(canvas); return; }
        clip.reset();
        clip.addCircle(w / 2f, h / 2f, Math.min(w, h) / 2f, Path.Direction.CW);
        int save = canvas.save();
        canvas.clipPath(clip);
        super.onDraw(canvas);
        canvas.restoreToCount(save);
    }
}
