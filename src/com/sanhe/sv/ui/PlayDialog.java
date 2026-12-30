package com.sanhe.sv.ui;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.Toast;

import com.sanhe.sv.model.Item;

/**
 * Full-screen player opened from the "我的" liked list.
 *
 * It hosts a normal FeedPage seeded with the tapped clip: the clip starts playing right away
 * (at the best quality tier available), and swiping up keeps going with that platform's live
 * feed using the usual 6 -> 3 prefetch rhythm. 「我的」 inside the player simply closes it,
 * which drops the viewer back on the liked list.
 */
public class PlayDialog {
    private static FeedPage activePage;   // page waiting for a storage-permission answer (Android 9 and older)
    private static boolean showing = false;
    private static Dialog activeDialog;   // v4.4: the link player currently on screen (a new clipboard link replaces it)

    /** v4.4: closes the clip on screen so a newly copied link can take its place. */
    public static void dismissActive() {
        final Dialog d = activeDialog;
        if (d != null) {
            try { d.dismiss(); } catch (Throwable ignored) {}
        }
    }

    /** True while a replayed clip is on screen (the liked list behind it stays portrait otherwise). */
    public static boolean isShowing() { return showing; }

    public static void show(final Context ctx, final Item it) {
        if (it == null) return;
        if ("dylive".equals(it.platform) || "kslive".equals(it.platform) || "bvlive".equals(it.platform)) {
            String tab = "dylive".equals(it.platform) ? "小抖" : ("kslive".equals(it.platform) ? "小快" : "小B");
            Toast.makeText(ctx, "直播不支持回放，去「" + tab + "」点「看直播」继续看", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!"dy".equals(it.platform) && !"ks".equals(it.platform) && !"bv".equals(it.platform)) {
            Toast.makeText(ctx, "这个视频暂不支持播放", Toast.LENGTH_SHORT).show();
            return;
        }
        final Dialog d = new Dialog(ctx, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        FrameLayout root = new FrameLayout(ctx);
        root.setBackgroundColor(Color.BLACK);

        final Activity act = (ctx instanceof Activity) ? (Activity) ctx : null;
        final boolean[] allowLandscape = {false};
        final ContentObserver[] rotateObs = {null};
        final FeedPage page = new FeedPage(ctx, it.platform, new FeedPage.Host() {
            @Override public void openMy() { d.dismiss(); }
            @Override public void onOrientationHint(boolean landscape) {
                allowLandscape[0] = landscape;
                Orientation.apply(act, landscape);
            }
        }, it);
        activePage = page;
        activeDialog = d;
        showing = true;
        if (act != null) {
            // follow the system auto-rotate switch while the clip is on screen
            rotateObs[0] = new ContentObserver(new Handler(Looper.getMainLooper())) {
                @Override public void onChange(boolean selfChange) { Orientation.apply(act, allowLandscape[0]); }
            };
            try {
                act.getContentResolver().registerContentObserver(
                        Settings.System.getUriFor(Settings.System.ACCELEROMETER_ROTATION), false, rotateObs[0]);
            } catch (Throwable ignored) {}
        }
        root.addView(page, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override public WindowInsets onApplyWindowInsets(View v, WindowInsets in) {
                int t, b;
                if (Build.VERSION.SDK_INT >= 30) {
                    android.graphics.Insets ins = in.getInsets(WindowInsets.Type.systemBars());
                    t = ins.top; b = ins.bottom;
                } else {
                    t = in.getSystemWindowInsetTop(); b = in.getSystemWindowInsetBottom();
                }
                page.setInsets(t, b);
                return in;
            }
        });

        d.setContentView(root);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.BLACK));
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
            w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        d.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override public void onDismiss(DialogInterface di) {
                page.onHide();
                page.destroy();
                if (activePage == page) activePage = null;
                if (activeDialog == d) activeDialog = null;
                showing = false;
                if (act != null) {
                    if (rotateObs[0] != null) {
                        try { act.getContentResolver().unregisterContentObserver(rotateObs[0]); } catch (Throwable ignored) {}
                    }
                    Orientation.apply(act, false);      // back to the upright liked list
                }
            }
        });
        d.show();
        page.onShow();
    }

    /** Forwards the storage-permission answer to the player dialog, if one is on screen. */
    public static boolean handlePermissionResult(int requestCode, int[] grantResults) {
        FeedPage p = activePage;
        if (requestCode != 41 || p == null) return false;
        boolean granted = grantResults != null && grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        p.onStoragePermissionResult(granted);
        return true;
    }
}
