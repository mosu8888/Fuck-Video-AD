package com.sanhe.sv.net;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;

/**
 * Cellular-data guard (v2.3): tells whether the phone is on mobile data right now and
 * remembers, for this app session, whether the viewer agreed to keep streaming on it.
 */
public final class NetState {
    public static final int UNKNOWN = 0;
    public static final int ALLOWED = 1;
    public static final int DENIED = 2;

    private static volatile int decision = UNKNOWN;   // session-wide ("同一会话记住选择")
    /** v5.0: last transport seen by isMobile(): true while the phone is on cellular data. */
    private static volatile boolean mobileNow = false;

    private NetState() {}

    /** v5.0: cheap check for the low-bandwidth mobile-data path (no ConnectivityManager call). */
    public static boolean mobile() { return mobileNow; }

    public static int decision() { return decision; }

    public static void decide(boolean allow) { decision = allow ? ALLOWED : DENIED; }

    /** True when the active connection is cellular (mobile data) and not Wi-Fi / Ethernet. */
    public static boolean isMobile(Context ctx) {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getApplicationContext()
                    .getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            Network n = cm.getActiveNetwork();
            if (n == null) return false;
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            if (c == null) return false;
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) { mobileNow = false; return false; }
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) { mobileNow = false; return false; }
            boolean cell = c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR);
            mobileNow = cell;
            return cell;
        } catch (Throwable t) {
            return false;
        }
    }
}
