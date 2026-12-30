package com.sanhe.sv.ui;

import android.app.Activity;
import android.content.pm.ActivityInfo;
import android.provider.Settings;

/**
 * Rotation policy for the whole app.
 *
 * Portrait is the default. A landscape clip (video wider than tall) may turn the screen to
 * landscape, but only while the phone's system auto-rotate switch is ON and the phone is
 * actually held sideways (SCREEN_ORIENTATION_SENSOR). Vertical clips, or auto-rotate switched
 * off, keep the activity locked to portrait exactly like earlier versions.
 */
public final class Orientation {
    private Orientation() {}

    /** True when the system "auto-rotate" toggle is on. */
    public static boolean autoRotateOn(Activity a) {
        try {
            return Settings.System.getInt(a.getContentResolver(), Settings.System.ACCELEROMETER_ROTATION, 0) == 1;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * @param allowLandscape the clip on screen right now is a landscape video
     */
    public static void apply(Activity a, boolean allowLandscape) {
        if (a == null || a.isFinishing()) return;
        int want = (allowLandscape && autoRotateOn(a))
                ? ActivityInfo.SCREEN_ORIENTATION_SENSOR
                : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT;
        try {
            if (a.getRequestedOrientation() != want) a.setRequestedOrientation(want);
        } catch (Throwable ignored) {}
    }
}
