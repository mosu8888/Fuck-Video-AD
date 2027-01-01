package com.sanhe.sv.data;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.HashMap;
import java.util.Map;

/**
 * v4.7: tiny local cache for anonymous guest tokens handed out by the platforms
 * (抖音 ttwid / UIFID_TEMP, 快手 did cookie, B站 buvid3/buvid4).
 *
 * They are device-registration cookies that stay valid across launches. Re-asking for them on every
 * cold start cost one or two extra round trips before the very first video request could leave the
 * phone; now the cached pair is used straight away and only refreshed when a request is refused.
 *
 * Stored in its own SharedPreferences file, only on this phone, never sent anywhere else.
 */
public final class GuestCache {
    private static SharedPreferences sp;
    private static final Map<String, String> MEM = new HashMap<>();

    private GuestCache() {}

    private static Context appCtx;

    public static synchronized void init(Context c) {
        if (c == null) return;
        appCtx = c.getApplicationContext();
        if (sp != null) return;
        try { sp = appCtx.getSharedPreferences("sv_guest", Context.MODE_PRIVATE); } catch (Throwable ignored) {}
    }

    private static synchronized SharedPreferences prefs() {
        if (sp == null && appCtx != null) {
            try { sp = appCtx.getSharedPreferences("sv_guest", Context.MODE_PRIVATE); } catch (Throwable ignored) {}
        }
        return sp;
    }

    public static synchronized String get(String key, String def) {
        try {
            SharedPreferences p = prefs();
            if (p == null) { String m = MEM.get(key); return m == null ? def : m; }
            return p.getString(key, def);
        } catch (Throwable t) { return def; }
    }

    public static synchronized void put(String key, String value) {
        if (key == null || value == null || value.isEmpty()) return;
        try {
            MEM.put(key, value);
            SharedPreferences p = prefs();
            if (p != null) p.edit().putString(key, value).apply();
        } catch (Throwable ignored) {}
    }

    public static synchronized void remove(String key) {
        try {
            MEM.remove(key);
            SharedPreferences p = prefs();
            if (p != null) p.edit().remove(key).apply();
        } catch (Throwable ignored) {}
    }
}
