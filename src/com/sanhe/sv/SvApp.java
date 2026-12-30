package com.sanhe.sv;

import android.app.Application;

import com.sanhe.sv.diag.Diag;

/** v3.6: installs the crash report handler and the main-thread watchdog before anything else runs. */
public class SvApp extends Application {
    @Override public void onCreate() {
        super.onCreate();
        try { Diag.install(this); } catch (Throwable ignored) {}
        Diag.log("App", "onCreate");
    }
}
