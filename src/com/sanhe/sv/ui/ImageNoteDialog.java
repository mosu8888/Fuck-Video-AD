package com.sanhe.sv.ui;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.sanhe.sv.data.Downloader;
import com.sanhe.sv.model.Item;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * v16.5: 图文笔记的全屏展示（小红书 / 抖音图文）。
 *
 * 左右滑动切图、右下角「下载」按钮（单张直接下，多张弹菜单）、顶部显示第 N / M 张。
 */
public final class ImageNoteDialog {
    private ImageNoteDialog() {}

    private static Dialog active;

    public static void dismissActive() {
        if (active != null) {
            try { active.dismiss(); } catch (Throwable ignored) {}
            active = null;
        }
    }

    public static boolean isShowing() { return active != null && active.isShowing(); }

    public static void show(final Context ctx, final Item it) {
        if (it == null || it.images == null || it.images.isEmpty()) return;
        dismissActive();

        final Handler main = new Handler(Looper.getMainLooper());
        final Dialog d = new Dialog(ctx, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        FrameLayout root = new FrameLayout(ctx);
        root.setBackgroundColor(Color.BLACK);
        root.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        final ImageView iv = new ImageView(ctx);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        iv.setBackgroundColor(Color.BLACK);
        root.addView(iv, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        final android.widget.ProgressBar spinner = new android.widget.ProgressBar(ctx);
        FrameLayout.LayoutParams spLP = new FrameLayout.LayoutParams(96, 96);
        spLP.gravity = Gravity.CENTER;
        spinner.setVisibility(View.GONE);
        root.addView(spinner, spLP);

        // 顶部计数
        final TextView counter = new TextView(ctx);
        counter.setTextColor(Color.WHITE);
        counter.setTextSize(14);
        counter.setShadowLayer(4f, 0f, 0f, Color.BLACK);
        counter.setPadding(24, 140, 24, 24);
        FrameLayout.LayoutParams cLP = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        cLP.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        root.addView(counter, cLP);

        // 底部按钮条：上一张 / 下载 / 下一张 / 关闭
        LinearLayout bar = new LinearLayout(ctx);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER);
        bar.setPadding(16, 12, 16, 12);
        FrameLayout.LayoutParams bLP = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        bLP.gravity = Gravity.BOTTOM;
        root.addView(bar, bLP);


        final TextView dl = new TextView(ctx);
        dl.setText("下载");
        dl.setTextColor(Color.WHITE);
        dl.setTextSize(15);
        dl.setPadding(28, 16, 28, 16);
        dl.setBackground(borderBg(ctx));
        LinearLayout.LayoutParams dLP = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        dLP.leftMargin = 12;
        dLP.rightMargin = 12;
        bar.addView(dl, dLP);



        final float[] zoom = {1f};
        final int total = it.images.size();
        final int[] cur = {Math.max(0, Math.min(it.imageIndex, total - 1))};

        final Runnable render = new Runnable() {
            @Override public void run() {
                it.imageIndex = cur[0];
                counter.setText((cur[0] + 1) + " / " + total);
                zoom[0] = 1f; iv.setScaleX(1f); iv.setScaleY(1f); iv.setTranslationX(0);
                spinner.setVisibility(View.VISIBLE);
                final String url = it.images.get(cur[0]);
                final int want = cur[0];
                new Thread(new Runnable() { @Override public void run() {
                    try {
                        Bitmap bm = loadBitmap(it, url);
                        if (bm == null) return;
                        main.post(new Runnable() { @Override public void run() {
                            if (cur[0] == want) { iv.setImageBitmap(bm); spinner.setVisibility(View.GONE);
                                for (int k = 1; k <= 2 && total > 1; k++) {
                                    final String pu = it.images.get((want + k) % total);
                                    new Thread(new Runnable() { @Override public void run() { loadBitmap(it, pu); } }).start();
                                }
                            }
                        }});
                    } catch (Throwable ignored) {}
                }}).start();
            }
        };


        dl.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, android.view.MotionEvent e) {
                if (e.getAction() == android.view.MotionEvent.ACTION_DOWN) v.animate().scaleX(0.92f).scaleY(0.92f).alpha(0.7f).setDuration(80).start();
                else if (e.getAction() == android.view.MotionEvent.ACTION_UP || e.getAction() == android.view.MotionEvent.ACTION_CANCEL)
                    v.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(120).start();
                return false;
            }
        });
        dl.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (total == 1) {
                    downloadOne(ctx, it, 0, main);
                    return;
                }
                final String[] items = new String[]{"下载当前图", "下载全部图"};
                new android.app.AlertDialog.Builder(ctx)
                        .setTitle("图文笔记（" + total + " 张）")
                        .setItems(items, new android.content.DialogInterface.OnClickListener() {
                            @Override public void onClick(android.content.DialogInterface dialog, int which) {
                                if (which == 0) downloadOne(ctx, it, cur[0], main);
                                else downloadAll(ctx, it, main);
                            }
                        })
                        .show();
            }
        });

        final float[] downX = {0f}; final float[] downY = {0f};
        final float[] pinchDist = {0f};
        iv.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, android.view.MotionEvent e) {
                if (e.getPointerCount() == 2) {
                    float dx = e.getX(0) - e.getX(1), dy = e.getY(0) - e.getY(1);
                    float dist = (float) Math.hypot(dx, dy);
                    if (e.getActionMasked() == android.view.MotionEvent.ACTION_POINTER_DOWN) pinchDist[0] = dist;
                    else if (e.getActionMasked() == android.view.MotionEvent.ACTION_MOVE && pinchDist[0] > 0) {
                        zoom[0] = Math.max(1f, Math.min(4f, zoom[0] * dist / pinchDist[0]));
                        pinchDist[0] = dist;
                        iv.setScaleX(zoom[0]); iv.setScaleY(zoom[0]);
                    }
                    return true;
                }
                if (total <= 1) return false;
                if (e.getAction() == android.view.MotionEvent.ACTION_DOWN) { downX[0] = e.getX(); downY[0] = e.getY(); return true; }
                if (e.getAction() == android.view.MotionEvent.ACTION_MOVE) { iv.setTranslationX(e.getX() - downX[0]); return true; }
                if (e.getAction() == android.view.MotionEvent.ACTION_UP) {
                    float dx = e.getX() - downX[0];
                    if (downY[0] - e.getY() > 120) { d.dismiss(); return true; }
                    if (dx < -60) { cur[0] = (cur[0] + 1) % total; iv.setTranslationX(0); render.run(); }
                    else if (dx > 60) { cur[0] = (cur[0] - 1 + total) % total; iv.setTranslationX(0); render.run(); }
                    else iv.animate().translationX(0).setDuration(180).start();
                    return true;
                }
                return true;
            }
        });
        d.setContentView(root);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.BLACK));
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
            w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        d.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
            @Override public void onDismiss(android.content.DialogInterface di) {
                if (active == d) active = null;
            }
        });
        active = d;
        d.show();
        render.run();
    }

    private static Bitmap loadBitmap(Item it, String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setInstanceFollowRedirects(true);
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            if ("dy".equals(it.platform)) {
                c.setRequestProperty("User-Agent", com.sanhe.sv.net.DouyinApi.UA);
                c.setRequestProperty("Referer", "https://www.douyin.com/");
            } else if ("xhs".equals(it.platform)) {
                c.setRequestProperty("User-Agent",
                        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36");
                c.setRequestProperty("Referer", "https://www.xiaohongshu.com/");
            }
            c.setRequestProperty("Accept", "image/avif,image/webp,image/*,*/*;q=0.8");
            InputStream in = c.getInputStream();
            try { return BitmapFactory.decodeStream(in); } finally { try { in.close(); } catch (Throwable ignored) {} }
        } catch (Throwable t) { return null; }
        finally { if (c != null) try { c.disconnect(); } catch (Throwable ignored) {} }
    }

    private static void downloadOne(Context ctx, Item it, int index, Handler main) {
        int total = it.images.size();
        if (index < 0 || index >= total) return;
        final String url = it.images.get(index);
        final String name = Downloader.buildImageName(it, index, total);
        Toast.makeText(ctx, "开始下载…", Toast.LENGTH_SHORT).show();
        Downloader.downloadImage(ctx, it, url, name, new Downloader.Cb() {
            @Override public void onDone(String nm, String where) {
                main.post(new Runnable() { @Override public void run() {
                    Toast.makeText(ctx.getApplicationContext(), "已保存到" + where + "：" + nm, Toast.LENGTH_SHORT).show();
                }});
            }
            @Override public void onError(String m) {
                main.post(new Runnable() { @Override public void run() {
                    Toast.makeText(ctx.getApplicationContext(), "下载失败：" + m, Toast.LENGTH_SHORT).show();
                }});
            }
        });
    }

    private static void downloadAll(Context ctx, Item it, Handler main) {
        final float[] zoom = {1f};
        final int total = it.images.size();
        Toast.makeText(ctx, "开始下载 " + total + " 张图…", Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() { @Override public void run() {
            int ok = 0, fail = 0;
            for (int i = 0; i < total; i++) {
                final Object lock = new Object();
                final Boolean[] box = new Boolean[1];
                String nm = Downloader.buildImageName(it, i, total);
                Downloader.downloadImage(ctx, it, it.images.get(i), nm, new Downloader.Cb() {
                    @Override public void onDone(String s, String w) { synchronized (lock) { box[0] = Boolean.TRUE; } }
                    @Override public void onError(String m) { synchronized (lock) { box[0] = Boolean.FALSE; } }
                });
                for (int w = 0; w < 300; w++) {
                    synchronized (lock) { if (box[0] != null) break; }
                    try { Thread.sleep(100); } catch (Exception ignored) {}
                }
                synchronized (lock) { if (Boolean.TRUE.equals(box[0])) ok++; else fail++; }
            }
            final int fok = ok, ffail = fail;
            main.post(new Runnable() { @Override public void run() {
                if (ffail == 0) Toast.makeText(ctx.getApplicationContext(), "已保存 " + fok + " 张到手机「下载」文件夹", Toast.LENGTH_SHORT).show();
                else Toast.makeText(ctx.getApplicationContext(), "保存了 " + fok + " 张，失败 " + ffail + " 张", Toast.LENGTH_SHORT).show();
            }});
        }}, "dl-all-img").start();
    }

    private static android.graphics.drawable.GradientDrawable borderBg(Context ctx) {
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setColor(0x66000000);
        g.setCornerRadius(24f);
        g.setStroke(2, Color.WHITE);
        return g;
    }
}
