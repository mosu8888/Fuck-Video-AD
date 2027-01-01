package com.sanhe.sv.ui;

import android.app.Activity;
import android.content.pm.ActivityInfo;

/**
 * Rotation policy (v8.1): manual only.
 *
 * The app no longer follows the system auto-rotate switch or the gravity sensor: the playback
 * page stays upright until the viewer taps the 「切换横屏」 button, and turns back only when
 * the 「切换竖屏」 button is tapped (or the page is left). Leaving the playback page restores
 * the host activity's original (system-managed) orientation policy.
 */
public final class Orientation {
    private Orientation() {}

    /** Kept for older callers: whether the system auto-rotate toggle is on (no longer used to rotate). */
    public static boolean autoRotateOn(Activity a) {
        try {
            return android.provider.Settings.System.getInt(a.getContentResolver(), android.provider.Settings.System.ACCELEROMETER_ROTATION, 0) == 1;
        } catch (Throwable t) {
            return false;
        }
    }

    /** v8.1: landscape == true locks the activity sideways (manual toggle only); false locks it upright. */
    public static void apply(Activity a, boolean landscape) {
        if (a == null || a.isFinishing()) return;
        int want = landscape ? ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT;
        try {
            if (a.getRequestedOrientation() != want) a.setRequestedOrientation(want);
        } catch (Throwable ignored) {}
    }

    /** v8.1: hand orientation back to the system policy (used when leaving the playback page). */
    public static void restore(Activity a) {
        if (a == null || a.isFinishing()) return;
        try { a.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED); } catch (Throwable ignored) {}
    }
}
