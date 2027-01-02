package com.sanhe.sv.data;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import com.sanhe.sv.model.Item;
import com.sanhe.sv.net.DouyinApi;
import com.sanhe.sv.net.KsApi;
import com.sanhe.sv.net.MediaUrls;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Saves one clip into the phone's public Downloads folder.
 *
 * Android 10+ : MediaStore.Downloads (no permission needed) -> /storage/emulated/0/Download/
 * Android 7-9 : WRITE_EXTERNAL_STORAGE (asked by FeedPage) + Environment.DIRECTORY_DOWNLOADS
 *
 * File name: 平台_作者_时间.mp4. The download runs on its own thread; the callbacks fire on
 * that thread (FeedPage hops back to the main thread itself).
 */
public final class Downloader {
    public interface Cb {
        void onDone(String displayName, String where);
        void onError(String message);
    }

    private static final Set<String> BUSY = new HashSet<>();

    private Downloader() {}

    public static String platformName(String p) {
        if ("dy".equals(p)) return "抖音";
        if ("ks".equals(p)) return "快手";
        if ("bv".equals(p)) return "B站";
        if ("xhs".equals(p)) return "小红书";
        if ("wb".equals(p)) return "微博";
        if ("tx".equals(p)) return "腾讯视频";
        if ("x".equals(p)) return "X";
        if ("wx".equals(p)) return "视频号";
        return "视频";
    }

    /** e.g. 抖音_作者名_20261230_145501.mp4 */
    public static String buildName(Item it) {
        String author = clean(it.author, 14);
        if (author.isEmpty()) author = "未知作者";
        String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        return platformName(it.platform) + "_" + author + "_" + ts + ".mp4";
    }

    /** Keeps names safe for the filesystem: no slashes, colons, spaces or other awkward characters. */
    static String clean(String s, int max) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length() && sb.length() < max; i++) {
            char c = s.charAt(i);
            boolean bad = c < 0x20 || "\\/:*?\"<>| \t\u00a0#%&{};$'`~^[]()+=".indexOf(c) >= 0;
            sb.append(bad ? '_' : c);
        }
        String out = sb.toString();
        int a = 0, b = out.length();
        while (a < b && (out.charAt(a) == '_' || out.charAt(a) == '.')) a++;
        while (b > a && (out.charAt(b - 1) == '_' || out.charAt(b - 1) == '.')) b--;
        return out.substring(a, b);
    }

    public static synchronized boolean isBusy(Item it) { return it != null && BUSY.contains(it.key()); }

    // ---------------- v16.5: 图片下载 ----------------

    /** 图片下载的忙碌标记（按 url 记，避免和视频的 key 冲突）。 */
    private static final Set<String> BUSY_IMG = new HashSet<>();

    /** 图文笔记图片的文件名：平台_作者_时间_N.jpg */
    public static String buildImageName(Item it, int index, int total) {
        String author = clean(it.author, 14);
        if (author.isEmpty()) author = "未知作者";
        String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        String suffix = total > 1 ? "_" + (index + 1) : "";
        return platformName(it.platform) + "_" + author + "_" + ts + suffix + ".jpg";
    }

    public static synchronized boolean isImageBusy(String url) {
        return url != null && BUSY_IMG.contains(url);
    }

    /** v16.5: 下载一张图片到手机「下载」文件夹。 */
    public static void downloadImage(final Context ctx, final Item it, final String imageUrl, final String name, final Cb cb) {
        if (imageUrl == null || imageUrl.isEmpty()) { cb.onError("这张图片没有可下载的地址"); return; }
        synchronized (Downloader.class) {
            if (!BUSY_IMG.add(imageUrl)) { cb.onError("这张图片正在下载，请稍候"); return; }
        }
        final Context app = ctx.getApplicationContext();
        new Thread(new Runnable() { @Override public void run() {
            try {
                InputStream in = openImage(it, imageUrl);
                try {
                    if (Build.VERSION.SDK_INT >= 29) saveImageMediaStore(app, in, name, cb);
                    else saveImageLegacy(app, in, name, cb);
                } finally {
                    try { in.close(); } catch (Exception ignored) {}
                }
            } catch (Throwable t) {
                cb.onError(friendly(t));
            } finally {
                synchronized (Downloader.class) { BUSY_IMG.remove(imageUrl); }
            }
        } }, "dli-" + it.platform).start();
    }

    private static InputStream openImage(Item it, String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        if ("wb".equals(it.platform)) {
            c.setRequestProperty("User-Agent", com.sanhe.sv.net.WeiboApi.UA);
            c.setRequestProperty("Referer", com.sanhe.sv.net.WeiboApi.REFERER);
        } else if ("x".equals(it.platform)) {
            c.setRequestProperty("User-Agent", com.sanhe.sv.net.XApi.UA);
            c.setRequestProperty("Referer", com.sanhe.sv.net.XApi.REFERER);
        } else if ("dy".equals(it.platform)) {
            c.setRequestProperty("User-Agent", DouyinApi.UA);
            c.setRequestProperty("Referer", "https://www.douyin.com/");
        } else if ("xhs".equals(it.platform)) {
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36");
            c.setRequestProperty("Referer", "https://www.xiaohongshu.com/");
        } else {
            c.setRequestProperty("User-Agent", KsApi.UA);
            c.setRequestProperty("Referer", "https://www.kuaishou.com/");
        }
        c.setRequestProperty("Accept", "image/avif,image/webp,image/*,*/*;q=0.8");
        int code = c.getResponseCode();
        if (code == 200) return c.getInputStream();
        c.disconnect();
        throw new IOException("HTTP " + code);
    }

    private static void saveImageMediaStore(Context ctx, InputStream in, String name, Cb cb) throws Exception {
        ContentResolver cr = ctx.getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        if (uri == null) throw new IOException("无法在下载文件夹里创建文件");
        try {
            OutputStream out = cr.openOutputStream(uri);
            if (out == null) throw new IOException("无法写入下载文件夹");
            try { copy(in, out); } finally { try { out.close(); } catch (Exception ignored) {} }
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            cr.update(uri, done, null, null);
        } catch (Exception e) {
            try { cr.delete(uri, null, null); } catch (Exception ignored) {}
            throw e;
        }
        cb.onDone(name, "手机「下载」文件夹");
    }

    private static void saveImageLegacy(Context ctx, InputStream in, String name, Cb cb) throws Exception {
        File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法访问下载文件夹");
        File f = new File(dir, name);
        if (f.exists()) throw new IOException("同名文件已存在");
        FileOutputStream out = new FileOutputStream(f);
        try { copy(in, out); } finally { try { out.close(); } catch (Exception ignored) {} }
        try { MediaScannerConnection.scanFile(ctx, new String[]{f.getAbsolutePath()}, new String[]{"image/jpeg"}, null); } catch (Exception ignored) {}
        cb.onDone(name, "手机「下载」文件夹");
    }

    public static void download(final Context ctx, final Item it, final Cb cb) {
        if (it == null) { cb.onError("这个视频没有可下载的地址"); return; }
        final String key = it.key();
        final boolean bv = "bv".equals(it.platform);
        if (!bv && (it.playUrl == null || it.playUrl.isEmpty())) { cb.onError("这个视频没有可下载的地址"); return; }
        synchronized (Downloader.class) {
            if (!BUSY.add(key)) { cb.onError("这个视频正在下载，请稍候"); return; }
        }
        final Context app = ctx.getApplicationContext();
        final String name = buildName(it);
        new Thread(new Runnable() { @Override public void run() {
            try {
                // v17.4: B站下载走最高清（DASH 1080P 视频轨 + 音频轨合成一个 mp4，无水印）
                if (bv && saveBiliBest(app, it, name, cb)) return;
                final List<String> urls = MediaUrls.candidates(it);
                if (Build.VERSION.SDK_INT >= 29) saveMediaStore(app, it, urls, name, cb);
                else saveLegacy(app, it, urls, name, cb);
            } catch (Throwable t) {
                cb.onError(friendly(t));
            } finally {
                synchronized (Downloader.class) { BUSY.remove(key); }
            }
        } }, "dl-" + it.platform).start();
    }

    // ---------------- v17.4: B站最高清下载（DASH 视频+音频 合成 mp4） ----------------

    /** 尝试用 B站最高清源下载；返回 true 表示已处理（成功走 cb.onDone，失败走 cb.onError）。 */
    private static boolean saveBiliBest(final Context ctx, final Item it, final String name, final Cb cb) {
        try {
            long cid = 0;
            try { cid = Long.parseLong(it.extra == null ? "" : it.extra.trim()); } catch (Throwable ignored) {}
            if (cid <= 0) cid = com.sanhe.sv.net.BiliApi.cidOf(it.id);
            if (cid <= 0) return false;
            com.sanhe.sv.net.BiliApi.Hi hi = com.sanhe.sv.net.BiliApi.hiQuality(it.id, cid);
            if (hi == null) return false;
            // 1) 单文件流只在「没有 DASH 高清」时才直接下（单文件上限 720P）
            if ((hi.videoUrls.isEmpty() || hi.audioUrls.isEmpty()) && hi.url != null && !hi.url.isEmpty()) {
                List<String> urls = MediaUrls.candidates(it);
                if (!urls.contains(hi.url)) urls.add(0, hi.url);
                if (Build.VERSION.SDK_INT >= 29) saveMediaStore(ctx, it, urls, name, cb);
                else saveLegacy(ctx, it, urls, name, cb);
                return true;
            }
            // 2) DASH：视频轨 + 音频轨 -> 合成
            if (hi.videoUrls.isEmpty() || hi.audioUrls.isEmpty()) {
                if (hi.url != null && !hi.url.isEmpty()) {
                    List<String> urls = MediaUrls.candidates(it);
                    if (!urls.contains(hi.url)) urls.add(0, hi.url);
                    if (Build.VERSION.SDK_INT >= 29) saveMediaStore(ctx, it, urls, name, cb);
                    else saveLegacy(ctx, it, urls, name, cb);
                    return true;
                }
                return false;
            }
            File vf = File.createTempFile("bili_v_", ".mp4", ctx.getCacheDir());
            File af = File.createTempFile("bili_a_", ".m4a", ctx.getCacheDir());
            try {
                int vCode = DashMux.fetchAny(hi.videoUrls, vf, com.sanhe.sv.net.BiliApi.UA, com.sanhe.sv.net.BiliApi.REFERER, com.sanhe.sv.net.BiliApi.fullCookie());
                if (vCode != 200) { cb.onError("高清视频轨下载失败 HTTP " + vCode); return true; }
                int aCode = DashMux.fetchAny(hi.audioUrls, af, com.sanhe.sv.net.BiliApi.UA, com.sanhe.sv.net.BiliApi.REFERER, com.sanhe.sv.net.BiliApi.fullCookie());
                if (aCode != 200) { cb.onError("音频轨下载失败 HTTP " + aCode); return true; }
                File muxed = new File(ctx.getCacheDir(), "bili_mux_" + System.currentTimeMillis() + ".mp4");
                boolean ok = DashMux.mux(vf, af, muxed);
                if (!ok) { cb.onError("音视频合成失败"); return true; }
                InputStream in = new FileInputStream(muxed);
                try {
                    if (Build.VERSION.SDK_INT >= 29) saveMediaStoreStream(ctx, in, name, cb);
                    else saveLegacyStream(ctx, in, name, cb);
                } finally { try { in.close(); } catch (Exception ignored) {} try { muxed.delete(); } catch (Exception ignored) {} }
                return true;
            } finally {
                try { vf.delete(); } catch (Exception ignored) {}
                try { af.delete(); } catch (Exception ignored) {}
            }
        } catch (Throwable t) {
            cb.onError(friendly(t));
            return true;
        }
    }

    private static void saveMediaStoreStream(Context ctx, InputStream in, String name, Cb cb) throws Exception {
        ContentResolver cr = ctx.getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        if (uri == null) throw new IOException("无法在下载文件夹里创建文件");
        try {
            OutputStream out = cr.openOutputStream(uri);
            if (out == null) throw new IOException("无法写入下载文件夹");
            try { copy(in, out); } finally {
                try { out.close(); } catch (Exception ignored) {}
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            cr.update(uri, done, null, null);
        } catch (Exception e) {
            try { cr.delete(uri, null, null); } catch (Exception ignored) {}
            throw e;
        }
        cb.onDone(name, "手机「下载」文件夹");
    }

    private static void saveLegacyStream(Context ctx, InputStream in, String name, Cb cb) throws Exception {
        File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法访问下载文件夹");
        File f = new File(dir, name);
        if (f.exists()) throw new IOException("同名文件已存在");
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(f);
            copy(in, out);
        } catch (Exception e) {
            try { if (out != null) out.close(); } catch (Exception ignored) {}
            out = null;
            f.delete();
            throw e;
        } finally {
            try { if (out != null) out.close(); } catch (Exception ignored) {}
        }
        try { MediaScannerConnection.scanFile(ctx, new String[]{f.getAbsolutePath()}, new String[]{"video/mp4"}, null); } catch (Exception ignored) {}
        cb.onDone(name, "手机「下载」文件夹");
    }

    static String friendly(Throwable t) {
        if (t instanceof UnknownHostException) return "网络连不上";
        if (t instanceof SocketTimeoutException) return "网络超时";
        String m = t.getMessage();
        if (m == null || m.trim().isEmpty()) m = t.getClass().getSimpleName();
        return m;
    }

    /** Android 10+: insert into MediaStore Downloads, write, then clear IS_PENDING. */
    private static void saveMediaStore(Context ctx, Item it, List<String> urls, String name, Cb cb) throws Exception {
        ContentResolver cr = ctx.getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        if (uri == null) throw new IOException("无法在下载文件夹里创建文件");
        try {
            InputStream in = open(it, urls);
            OutputStream out = null;
            try {
                out = cr.openOutputStream(uri);
                if (out == null) throw new IOException("无法写入下载文件夹");
                copy(in, out);
            } finally {
                try { in.close(); } catch (Exception ignored) {}
                try { if (out != null) out.close(); } catch (Exception ignored) {}
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            cr.update(uri, done, null, null);
        } catch (Exception e) {
            try { cr.delete(uri, null, null); } catch (Exception ignored) {}
            throw e;
        }
        cb.onDone(name, "手机「下载」文件夹");
    }

    /** Android 7-9: plain file in the public Downloads directory (needs WRITE_EXTERNAL_STORAGE). */
    private static void saveLegacy(Context ctx, Item it, List<String> urls, String name, Cb cb) throws Exception {
        File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法访问下载文件夹");
        File f = new File(dir, name);
        if (f.exists()) throw new IOException("同名文件已存在");
        InputStream in = open(it, urls);
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(f);
            copy(in, out);
        } catch (Exception e) {
            try { if (out != null) out.close(); } catch (Exception ignored) {}
            out = null;
            f.delete();
            throw e;
        } finally {
            try { in.close(); } catch (Exception ignored) {}
            try { if (out != null) out.close(); } catch (Exception ignored) {}
        }
        try { MediaScannerConnection.scanFile(ctx, new String[]{f.getAbsolutePath()}, new String[]{"video/mp4"}, null); } catch (Exception ignored) {}
        cb.onDone(name, "手机「下载」文件夹");
    }

    /**
     * Opens the first url that really streams video bytes. Candidates are tried best-first
     * (Douyin: 1080p -> 720p -> 540p), so a tier the gateway refuses is skipped.
     */
    private static InputStream open(Item it, List<String> urls) throws IOException {
        String last = "没有可用的下载地址";
        boolean dy = "dy".equals(it.platform);
        for (String u : urls) {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(u).openConnection();
                c.setInstanceFollowRedirects(true);
                c.setConnectTimeout(15000);
                c.setReadTimeout(30000);
                boolean bv = "bv".equals(it.platform);
                // v6.2: 微博 / X 的视频 CDN 要带对应 UA 和来源页，否则 403
                if ("tx".equals(it.platform)) {
                    c.setRequestProperty("User-Agent", com.sanhe.sv.net.TxApi.UA);
                    c.setRequestProperty("Referer", com.sanhe.sv.net.TxApi.REFERER);
                } else if ("wb".equals(it.platform)) {
                    c.setRequestProperty("User-Agent", com.sanhe.sv.net.WeiboApi.UA);
                    c.setRequestProperty("Referer", com.sanhe.sv.net.WeiboApi.REFERER);
                } else if ("x".equals(it.platform)) {
                    c.setRequestProperty("User-Agent", com.sanhe.sv.net.XApi.UA);
                    c.setRequestProperty("Referer", com.sanhe.sv.net.XApi.REFERER);
                } else if ("xhs".equals(it.platform)) {
                    // v16.7: sns-video-bd 原片要小红书 UA + 来源页，用快手头会 403
                    c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36");
                    c.setRequestProperty("Referer", "https://www.xiaohongshu.com/");
                } else {
                    c.setRequestProperty("User-Agent", dy ? DouyinApi.UA : (bv ? com.sanhe.sv.net.BiliApi.UA : KsApi.UA));
                    c.setRequestProperty("Referer", dy ? "https://www.douyin.com/" : (bv ? com.sanhe.sv.net.BiliApi.REFERER : "https://www.kuaishou.com/"));
                }
                c.setRequestProperty("Accept", "*/*");
                int code = c.getResponseCode();
                if (code == 200) {
                    String ct = c.getContentType();
                    if (ct != null && ct.toLowerCase(Locale.US).startsWith("text/")) {
                        last = "服务器返回的不是视频";
                    } else {
                        return c.getInputStream();
                    }
                } else {
                    last = "HTTP " + code;
                }
                c.disconnect();
            } catch (IOException e) {
                last = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                if (c != null) try { c.disconnect(); } catch (Exception ignored) {}
            }
        }
        throw new IOException(last);
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[64 * 1024];
        int n;
        while (!com.sanhe.sv.SvApp.IN_BACKGROUND && (n = in.read(buf)) > 0) out.write(buf, 0, n);
        if (com.sanhe.sv.SvApp.IN_BACKGROUND) throw new java.io.IOException("app background stop");
        out.flush();
    }
}
