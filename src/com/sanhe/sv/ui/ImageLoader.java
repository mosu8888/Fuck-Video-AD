package com.sanhe.sv.ui;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.widget.ImageView;

import com.sanhe.sv.net.Http;

import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Minimal async image loader for cover pictures and avatars. */
public final class ImageLoader {
    private static final LruCache<String, Bitmap> CACHE = new LruCache<>(48);
    private static final ExecutorService POOL = Executors.newFixedThreadPool(3);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private ImageLoader() {}

    public static void load(final String url, final ImageView iv, final Map<String, String> headers) {
        load(url, iv, headers, null);
    }

    /** Same as {@link #load(String, ImageView, Map)} but shows {@code placeholder} while loading and when it fails. */
    public static void load(final String url, final ImageView iv, final Map<String, String> headers, final Drawable placeholder) {
        if (iv == null) return;
        final String want = url == null ? "" : url;
        iv.setTag(want);
        if (want.isEmpty()) { iv.setImageDrawable(placeholder); return; }
        Bitmap b = CACHE.get(want);
        if (b != null) { iv.setImageBitmap(b); return; }
        iv.setImageDrawable(placeholder);
        POOL.submit(new Runnable() { @Override public void run() {
            Bitmap bm = null;
            try {
                Http.Resp r = Http.get(want, headers);
                if (r.code >= 200 && r.code < 300 && r.bytes != null) {
                    BitmapFactory.Options o = new BitmapFactory.Options();
                    o.inJustDecodeBounds = true;
                    BitmapFactory.decodeByteArray(r.bytes, 0, r.bytes.length, o);
                    int big = Math.max(o.outWidth, o.outHeight);
                    int ss = 1;
                    while (big / ss > 720) ss *= 2;      // keep decoded bitmaps small (covers + avatars)
                    BitmapFactory.Options d = new BitmapFactory.Options();
                    d.inSampleSize = ss;
                    bm = BitmapFactory.decodeByteArray(r.bytes, 0, r.bytes.length, d);
                }
            } catch (Throwable ignored) {}
            final Bitmap fb = bm;
            if (fb != null) CACHE.put(want, fb);
            MAIN.post(new Runnable() { @Override public void run() {
                if (!want.equals(iv.getTag())) return;
                if (fb != null) iv.setImageBitmap(fb);
                else iv.setImageDrawable(placeholder);     // failed: default picture
            }});
        }});
    }
}
