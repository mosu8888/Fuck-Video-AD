package com.sanhe.sv;

import android.app.Application;

import com.sanhe.sv.diag.Diag;

/** v3.6: installs the crash report handler and the main-thread watchdog before anything else runs. */
public class SvApp extends Application {
    @Override public void onCreate() {
        super.onCreate();
        try { Diag.install(this); } catch (Throwable ignored) {}
        Diag.log("App", "onCreate");
        com.sanhe.sv.diag.Diag.boot("App.onCreate");
        // v4.0: warm the shared prefs on a worker thread so the first main-thread read does not touch the disk
        try {
            final android.content.Context c = getApplicationContext();
            Thread t = new Thread(new Runnable() { @Override public void run() {
                try { com.sanhe.sv.data.Store.get(c); } catch (Throwable ignored) {}
                try { com.sanhe.sv.data.LocalStream.init(c); } catch (Throwable ignored) {}
                com.sanhe.sv.diag.Diag.boot("bg warm-up (Store + LocalStream) done");
            }}, "boot-warm");
            t.setDaemon(true);
            t.start();
        } catch (Throwable ignored) {}
    }
}
