package com.sanhe.sv.ui;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.view.Window;
import android.view.WindowManager;

/**
 * App-wide "screen stays on" rule: as soon as the app is in the foreground the screen is kept
 * awake (playing or paused alike). After 30 minutes without any touch / key interaction the
 * flag is dropped so the system can turn the screen off; the next interaction turns it back on.
 */
public final class Awake {
    public static final long IDLE_MS = 30L * 60L * 1000L;

    private static final Handler H = new Handler(Looper.getMainLooper());
    private static Activity current;

    private static final Runnable IDLE = new Runnable() {
        @Override public void run() {
            if (current != null) {
                try {
                    Window w = current.getWindow();
                    if (w != null) w.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                } catch (Throwable ignored) {}
            }
        }
    };

    private Awake() {}

    private static void keepOn(Activity a) {
        try {
            Window w = a.getWindow();
            if (w != null) w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } catch (Throwable ignored) {}
    }

    public static void onResume(Activity a) {
        current = a;
        keepOn(a);
        H.removeCallbacks(IDLE);
        H.postDelayed(IDLE, IDLE_MS);
    }

    public static void onPause(Activity a) {
        if (current == a) {
            H.removeCallbacks(IDLE);
            try {
                Window w = a.getWindow();
                if (w != null) w.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            } catch (Throwable ignored) {}
            current = null;
        }
    }

    /** Any touch / key inside the activity counts as "操作": keep the screen on and restart the 30-min clock. */
    public static void onUserInteraction(Activity a) {
        if (current == a) {
            keepOn(a);
            H.removeCallbacks(IDLE);
            H.postDelayed(IDLE, IDLE_MS);
        }
    }
}
