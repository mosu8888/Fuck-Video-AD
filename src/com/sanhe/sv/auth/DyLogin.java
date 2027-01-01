package com.sanhe.sv.auth;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import com.sanhe.sv.diag.Diag;
import com.sanhe.sv.net.DouyinApi;

import java.util.ArrayList;

/**
 * v5.5: 抖音登录态「能不能用搜索」的统一判定（小抖 tab 搜索按钮 / 搜索页 / 设置页都用它）。
 *
 * 判定 = 两个条件同时成立：
 *   1) Cookie 里有真正的会话字段（sessionid / sessionid_ss / sid_tt —— 游客 Cookie 不会有这些）；
 *   2) 用这份 Cookie 真发一次抖音搜索请求（和搜索页同一个接口 /aweme/v1/web/general/search/single/、同一套签名），
 *      返回 status_code=0 才算「检测通过」。
 * 检测结果按 Cookie 指纹缓存在本机：通过管 12 小时，没通过 10 分钟后重测；Cookie 一变指纹就对不上，自动作废重测。
 * 所有状态都是本机 SharedPreferences，不上传；日志只写字段名 / 状态码，不写 Cookie 值。
 */
public final class DyLogin {
    public static final String PF = "dy";
    private static final String SP = "dy_login_probe";
    private static final long TTL_OK = 12L * 3600L * 1000L;
    private static final long TTL_FAIL = 10L * 60L * 1000L;
    /** state: 0 未登录（没有会话字段）/ 1 已登录且检测通过 / 2 检测未通过 / 3 已登录、还没检测过 */
    public static final int ST_NONE = 0, ST_OK = 1, ST_FAIL = 2, ST_UNKNOWN = 3;
    private static final Object LOCK = new Object();
    private static boolean probing = false;
    private static final ArrayList<Runnable> waiters = new ArrayList<Runnable>();

    private DyLogin() {}

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(SP, Context.MODE_PRIVATE);
    }

    private static int fp(String header) { return header == null ? 0 : header.hashCode(); }

    /** 是否含真正的会话字段（游客 Cookie 不算）。 */
    public static boolean hasSession() {
        String h = Cookies.header(PF);
        return Cookies.loginKeyFoundPublic(PF, h) != null;
    }

    /** 缓存是否还对得上当前 Cookie。0 = 没有缓存/已作废，1 = 通过，2 = 未通过（在有效期内）。 */
    private static int cached(Context c) {
        try {
            String h = Cookies.header(PF);
            if (Cookies.loginKeyFoundPublic(PF, h) == null) return 0;
            SharedPreferences s = sp(c);
            if (s.getInt("fp", 0) != fp(h)) return 0;
            long t = s.getLong("t", 0L);
            long now = System.currentTimeMillis();
            if (t <= 0L || now < t - 60000L) return 0;
            boolean ok = s.getBoolean("ok", false);
            long age = now - t;
            if (ok) return age <= TTL_OK ? 1 : 0;
            return age <= TTL_FAIL ? 2 : 0;
        } catch (Throwable t) { return 0; }
    }

    /** 设置页 / 搜索页看的状态。 */
    public static int state(Context c) {
        if (!hasSession()) return ST_NONE;
        if (c == null) return ST_UNKNOWN;
        int k = cached(c);
        if (k == 1) return ST_OK;
        if (k == 2) return ST_FAIL;
        return ST_UNKNOWN;
    }

    /** 搜索按钮的唯一开关：有会话字段 + 最近一次检测通过。 */
    public static boolean isReady(Context c) {
        return c != null && state(c) == ST_OK;
    }

    /** 运行时发现登录失效（搜索接口返回 loginRequired）：立刻记成未通过，回到主页后搜索按钮就消失。 */
    public static void markFailed(Context c) {
        if (c == null) return;
        try {
            String h = Cookies.header(PF);
            sp(c).edit().putInt("fp", fp(h)).putBoolean("ok", false).putLong("t", System.currentTimeMillis()).apply();
            Diag.dlog("app", "dyprobe", "markFailed (runtime loginRequired) hasSession=" + (Cookies.loginKeyFoundPublic(PF, h) != null));
        } catch (Throwable ignored) {}
    }

    /** 立即作废缓存（Cookie 被保存 / 清除时调用；指纹机制也会自动作废）。 */
    public static void invalidate(Context c) {
        if (c == null) return;
        try { sp(c).edit().remove("fp").remove("ok").remove("t").apply(); } catch (Throwable ignored) {}
    }

    /**
     * 需要时在后台真测一次（不阻塞 UI）；测完（或已有新结果）在主线程回调 onDone。
     * 没有会话字段 / 缓存仍有效时直接回调，不发请求。
     */
    public static void ensureProbe(final Context c, final Runnable onDone) {
        if (c == null) return;
        final Context app = c.getApplicationContext();
        Handler main = new Handler(Looper.getMainLooper());
        if (!hasSession()) {
            if (onDone != null) main.post(onDone);
            return;
        }
        if (cached(app) != 0) {
            if (onDone != null) main.post(onDone);
            return;
        }
        synchronized (LOCK) {
            if (probing) {
                if (onDone != null) waiters.add(onDone);
                return;
            }
            probing = true;
            if (onDone != null) waiters.add(onDone);
        }
        Thread t = new Thread(new Runnable() { @Override public void run() {
            boolean ok = false;
            String why = "";
            long code = 0;
            long t0 = SystemClock.uptimeMillis();
            try {
                String h = Cookies.header(PF);
                DouyinApi api = new DouyinApi();
                api.setCookie(h);
                DouyinApi.SearchResult r = api.search("抖音", 0, "");
                code = r.statusCode;
                if (r.loginRequired) { ok = false; why = "loginRequired"; }
                else if (r.statusCode == 0) { ok = true; why = "ok items=" + (r.items == null ? 0 : r.items.size()); }
                else { ok = false; why = "status=" + r.statusCode + " msg=" + r.message; }
            } catch (Throwable e) {
                ok = false;
                why = "exception " + e;
            }
            try {
                String h = Cookies.header(PF);
                sp(app).edit().putInt("fp", fp(h)).putBoolean("ok", ok).putLong("t", System.currentTimeMillis()).apply();
            } catch (Throwable ignored) {}
            Diag.dlog("app", "dyprobe", "result=" + (ok ? "PASS" : "FAIL") + " status=" + code + " " + why + " in " + (SystemClock.uptimeMillis() - t0) + "ms");
            ArrayList<Runnable> cbs;
            synchronized (LOCK) { probing = false; cbs = new ArrayList<Runnable>(waiters); waiters.clear(); }
            Handler main = new Handler(Looper.getMainLooper());
            for (int i = 0; i < cbs.size(); i++) {
                final Runnable cb = cbs.get(i);
                main.post(new Runnable() { @Override public void run() { try { cb.run(); } catch (Throwable ignored) {} } });
            }
        }}, "dy-login-probe");
        t.setDaemon(true);
        try { t.start(); } catch (Throwable e) {
            synchronized (LOCK) { probing = false; waiters.clear(); }
            if (onDone != null) main.post(onDone);
        }
    }
}
