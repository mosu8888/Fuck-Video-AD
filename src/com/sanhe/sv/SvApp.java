package com.sanhe.sv;

import android.app.Application;

import com.sanhe.sv.diag.Diag;

/** v3.6: installs the crash report handler and the main-thread watchdog before anything else runs. */
public class SvApp extends Application {
    /** App 退到后台（不可见）标记：true 时全 App 禁止上传、下载、预取、拉列表等耗流量行为。 */
    public static volatile boolean IN_BACKGROUND = false;

    @Override public void onCreate() {
        super.onCreate();
        try { Diag.install(this); } catch (Throwable ignored) {}
        Diag.log("App", "onCreate");
        com.sanhe.sv.diag.Diag.boot("App.onCreate");
        // v5.1: 冷启动重活全部丢到后台线程：SharedPreferences 预热、封面缓存目录、游客 token 缓存、已看/喜欢记录
        // （都只是建对象/读盘，不碰网络；之前 ImageLoader.init 与 GuestCache.init 的 getSharedPreferences 是在主线程做的）
        try {
            final android.content.Context c = getApplicationContext();
            Thread t = new Thread(new Runnable() { @Override public void run() {
                try { com.sanhe.sv.ui.ImageLoader.init(c); } catch (Throwable ignored) {}
                try { com.sanhe.sv.data.GuestCache.init(c); } catch (Throwable ignored) {}
                try { com.sanhe.sv.data.Store.get(c); } catch (Throwable ignored) {}
                try { com.sanhe.sv.data.LocalStream.init(c); } catch (Throwable ignored) {}
                try { com.sanhe.sv.data.GuestCache.get("warm", ""); } catch (Throwable ignored) {}
                try { com.sanhe.sv.data.Store.get().warm(); } catch (Throwable ignored) {}
                com.sanhe.sv.diag.Diag.boot("bg warm-up (Store + watched + LocalStream) done");
            }}, "boot-warm");
            t.setDaemon(true);
            t.start();
        } catch (Throwable ignored) {}
    }
}
