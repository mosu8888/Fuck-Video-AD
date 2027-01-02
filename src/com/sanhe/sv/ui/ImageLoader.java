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
    private static final ExecutorService POOL = Executors.newFixedThreadPool(6);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private ImageLoader() {}

    public static void load(final String url, final ImageView iv, final Map<String, String> headers) {
        load(url, iv, headers, null);
    }

    /** Same as {@link #load(String, ImageView, Map)} but shows {@code placeholder} while loading and when it fails. */
    // v4.7: covers were fetched from the network on every single swipe (and the screen stayed black until the
    // picture arrived). They are now cached on disk too and pre-downloaded for the next clips by the
    // prefetcher, so the cover of the incoming clip is already in memory the moment it is bound.
    private static volatile java.io.File diskDir;

    public static synchronized void init(android.content.Context ctx) {
        if (diskDir != null || ctx == null) return;
        try { diskDir = new java.io.File(ctx.getApplicationContext().getCacheDir(), "imgcache"); } catch (Throwable ignored) {}
    }

    private static String key(String url) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] h = md.digest(url.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 12; i++) sb.append(String.format("%02x", h[i]));
            return sb.toString();
        } catch (Throwable t) { return Integer.toHexString(url.hashCode()) + "_" + url.length(); }
    }

    private static java.io.File diskFile(String url) {
        if (diskDir == null) return null;
        return new java.io.File(diskDir, key(url) + ".img");
    }

    private static Bitmap decode(byte[] bytes) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
            int big = Math.max(o.outWidth, o.outHeight);
            int ss = 1;
            while (big / ss > 720) ss *= 2;      // keep decoded bitmaps small (covers + avatars)
            BitmapFactory.Options d = new BitmapFactory.Options();
            d.inSampleSize = ss;
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, d);
        } catch (Throwable t) { return null; }
    }

    private static byte[] readFile(java.io.File f) {
        if (f == null || !f.exists() || f.length() <= 0) return null;
        java.io.FileInputStream in = null;
        try {
            in = new java.io.FileInputStream(f);
            byte[] b = new byte[(int) f.length()];
            int off = 0, n;
            while (off < b.length && (n = in.read(b, off, b.length - off)) > 0) off += n;
            return off == b.length ? b : null;
        } catch (Throwable t) { return null; } finally { try { if (in != null) in.close(); } catch (Throwable ignored) {} }
    }

    private static void writeFile(java.io.File f, byte[] bytes) {
        if (f == null || bytes == null || bytes.length == 0) return;
        java.io.FileOutputStream out = null;
        try {
            if (!f.getParentFile().exists()) f.getParentFile().mkdirs();
            out = new java.io.FileOutputStream(f);
            out.write(bytes);
        } catch (Throwable ignored) {
        } finally { try { if (out != null) out.close(); } catch (Throwable ignored) {} }
    }

    /** v4.7: download (or reuse the cached) cover/avatar and keep the decoded bitmap ready in memory. */
    public static void prefetch(final String url, final Map<String, String> headers) {
        if (url == null || url.isEmpty() || CACHE.get(url) != null) return;
        POOL.submit(new Runnable() { @Override public void run() {
            try {
                java.io.File f = diskFile(url);
                byte[] bytes = readFile(f);
                if (bytes == null) {
                    Http.Resp r = Http.get(url, headers);
                    if (r.code >= 200 && r.code < 300 && r.bytes != null && r.bytes.length > 0) {
                        bytes = r.bytes;
                        writeFile(f, bytes);
                    }
                }
                if (bytes != null) {
                    Bitmap bm = decode(bytes);
                    if (bm != null) CACHE.put(url, bm);
                }
            } catch (Throwable ignored) {}
        }});
    }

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
                java.io.File f = diskFile(want);
                byte[] cached = readFile(f);
                if (cached != null) bm = decode(cached);
                if (bm == null) {
                    if (com.sanhe.sv.SvApp.IN_BACKGROUND) return;
                    Http.Resp r = Http.get(want, headers);
                    if (r.code >= 200 && r.code < 300 && r.bytes != null) {
                        writeFile(f, r.bytes);
                        bm = decode(r.bytes);
                    }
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
