package com.sanhe.sv.diag;

import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * v3.6 diagnostics: writes a readable report whenever the app crashes or the main thread freezes,
 * so the file can simply be copied off the phone and sent over for analysis. Everything here is
 * wrapped in try/catch — logging must never become a second reason to crash.
 *
 * Crash file:  上滑_crash_yyyyMMdd_HHmmss.txt
 * ANR file:    上滑_anr_yyyyMMdd_HHmmss.txt
 *
 * Where: first the shared storage root (/storage/emulated/0/), which works up to Android 9 (and
 * Android 10 with legacy storage); if that is refused, the public Download folder (Android 10+,
 * shows up in the file manager); then the app's own external folder; finally internal storage.
 * The chosen path is shown in a toast.
 */
public final class Diag {
    private Diag() {}

    private static final int RING_CAP = 300;
    private static final String[] RING = new String[RING_CAP];
    private static int ringHead = 0, ringCount = 0;
    private static final Object RING_LOCK = new Object();

    private static final SimpleDateFormat TS = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.CHINA);
    private static final SimpleDateFormat FILE_TS = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.CHINA);

    private static volatile boolean installed = false;
    private static Context appCtx;

    // ---------------- tiny recent-log ring ----------------

    /** Remembers one line for the "最近日志" section of a report (kept in memory only). */
    public static void log(String tag, String msg) {
        try {
            String line;
            synchronized (TS) { line = TS.format(new Date()); }
            line = line.substring(11) + " [" + tag + "] " + msg;
            synchronized (RING_LOCK) {
                RING[ringHead] = line;
                ringHead = (ringHead + 1) % RING_CAP;
                if (ringCount < RING_CAP) ringCount++;
            }
        } catch (Throwable ignored) {}
    }

    private static String recentLogs() {
        StringBuilder sb = new StringBuilder();
        synchronized (RING_LOCK) {
            int start = (ringHead - ringCount + RING_CAP) % RING_CAP;
            for (int i = 0; i < ringCount; i++) {
                String l = RING[(start + i) % RING_CAP];
                if (l != null) sb.append("  ").append(l).append('\n');
            }
        }
        return sb.length() == 0 ? "  (无)\n" : sb.toString();
    }

    // ---------------- install ----------------

    public static void install(Context ctx) {
        if (ctx == null) return;
        try { appCtx = ctx.getApplicationContext(); } catch (Throwable t) { appCtx = ctx; }
        if (installed) return;
        installed = true;
        installCrashHandler();
        startAnrWatchdog();
        log("Diag", "diagnostics installed");
    }

    private static void installCrashHandler() {
        try {
            final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
                @Override public void uncaughtException(Thread t, Throwable e) {
                    String path = null;
                    try {
                        String body = buildCrashReport(t, e);
                        String name = "上滑_crash_" + stamp() + ".txt";
                        path = saveReport(appCtx, name, body);
                        toastFromAnyThread(path == null ? "崩溃报告写入失败" : "崩溃报告已保存: " + path);
                        if (path != null) { try { Thread.sleep(1400); } catch (Throwable ignored) {} }
                    } catch (Throwable ignored) {}
                    if (prev != null) {
                        try { prev.uncaughtException(t, e); return; } catch (Throwable ignored) {}
                    }
                    try { Process.killProcess(Process.myPid()); } catch (Throwable ignored) {}
                    try { System.exit(10); } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable ignored) {}
    }

    // ---------------- ANR (main thread stall) watchdog ----------------

    private static final long STALL_MS = 5000;     // report when the main thread has not answered for 5 s

    private static void startAnrWatchdog() {
        try {
            final Handler main = new Handler(Looper.getMainLooper());
            final AtomicLong beat = new AtomicLong(SystemClock.uptimeMillis());
            final Runnable hb = new Runnable() {
                @Override public void run() {
                    beat.set(SystemClock.uptimeMillis());
                    try { main.postDelayed(this, 500); } catch (Throwable ignored) {}
                }
            };
            main.postDelayed(hb, 500);
            Thread w = new Thread(new Runnable() {
                @Override public void run() {
                    boolean reported = false;
                    while (true) {
                        try { Thread.sleep(1000); } catch (Throwable t) { return; }
                        try {
                            long now = SystemClock.uptimeMillis();
                            long last = beat.get();
                            long stall = now - last;
                            if (stall > STALL_MS) {
                                if (!reported) {
                                    reported = true;
                                    String body = buildAnrReport(stall);
                                    String name = "上滑_anr_" + stamp() + ".txt";
                                    String path = saveReport(appCtx, name, body);
                                    toastFromAnyThread(path == null ? "卡顿报告写入失败" : "主线程卡住 " + (stall / 1000) + " 秒，报告已保存: " + path);
                                }
                            } else if (reported && stall < 1500) {
                                reported = false;          // main thread is alive again; re-arm
                            }
                        } catch (Throwable ignored) {}
                    }
                }
            }, "diag-anr-watchdog");
            w.setDaemon(true);
            w.start();
        } catch (Throwable ignored) {}
    }

    private static String stamp() {
        synchronized (FILE_TS) { return FILE_TS.format(new Date()); }
    }

    private static void toastFromAnyThread(final String msg) {
        try {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                Toast.makeText(appCtx, msg, Toast.LENGTH_LONG).show();
            } else {
                new Handler(Looper.getMainLooper()).post(new Runnable() {
                    @Override public void run() {
                        try { Toast.makeText(appCtx, msg, Toast.LENGTH_LONG).show(); } catch (Throwable ignored) {}
                    }
                });
            }
        } catch (Throwable ignored) {}
    }

    // ---------------- report bodies ----------------

    private static String header(String kind) {
        StringBuilder sb = new StringBuilder();
        sb.append("上滑 ").append(kind).append("报告\n");
        sb.append("时间: ").append(nowText()).append('\n');
        sb.append("版本: ").append(versionText()).append("  (包名 com.sanhe.sv)\n");
        sb.append("机型: ").append(safe(Build.MANUFACTURER)).append(' ').append(safe(Build.MODEL)).append('\n');
        sb.append("系统: Android ").append(safe(Build.VERSION.RELEASE)).append(" (SDK ").append(Build.VERSION.SDK_INT).append(")");
        try { if (Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0) sb.append("  ABI ").append(Build.SUPPORTED_ABIS[0]); } catch (Throwable ignored) {}
        sb.append('\n');
        Runtime rt = Runtime.getRuntime();
        sb.append("内存: 已用 ").append((rt.totalMemory() - rt.freeMemory()) / 1048576).append(" MB / 上限 ").append(rt.maxMemory() / 1048576).append(" MB\n");
        return sb.toString();
    }

    private static String buildCrashReport(Thread t, Throwable e) {
        StringBuilder sb = new StringBuilder(header("崩溃"));
        sb.append("线程: ").append(t == null ? "?" : (t.getName() + " (id " + t.getId() + ")")).append('\n');
        sb.append("是否主线程: ").append(Looper.getMainLooper().getThread() == t ? "是" : "否").append('\n');
        sb.append("\n---- 异常 ----\n");
        try {
            sb.append(e == null ? "(null)" : e.toString()).append('\n');
            if (e != null) {
                java.io.StringWriter sw = new java.io.StringWriter();
                e.printStackTrace(new java.io.PrintWriter(sw));
                sb.append(sw.toString()).append('\n');
            }
        } catch (Throwable ignored) {}
        sb.append("\n---- 最近日志 ----\n").append(recentLogs());
        return sb.toString();
    }

    private static String buildAnrReport(long stallMs) {
        StringBuilder sb = new StringBuilder(header("卡顿(ANR)"));
        sb.append("主线程已有 ").append(stallMs / 1000).append(" 秒多没有响应（判定阈值 5 秒）\n");
        sb.append("提示：这是 App 自己检测到的卡死；系统是否弹出“无响应”对话框取决于手机。\n");
        sb.append("\n---- 主线程堆栈 ----\n");
        try {
            Thread mt = Looper.getMainLooper().getThread();
            sb.append("线程: ").append(mt.getName()).append(" (id ").append(mt.getId()).append(")\n");
            for (StackTraceElement el : mt.getStackTrace()) sb.append("    at ").append(el).append('\n');
        } catch (Throwable t) { sb.append("  (读取失败: ").append(t).append(")\n"); }
        try {
            Map<Thread, StackTraceElement[]> all = Thread.getAllStackTraces();
            sb.append("\n---- 全部线程 (").append(all.size()).append(") ----\n");
            for (Map.Entry<Thread, StackTraceElement[]> en : all.entrySet()) {
                Thread th = en.getKey();
                sb.append("\"").append(th.getName()).append("\" id=").append(th.getId())
                  .append(" ").append(th.getState()).append(th.isDaemon() ? " daemon" : "").append('\n');
                StackTraceElement[] st = en.getValue();
                if (st != null) for (int i = 0; i < Math.min(st.length, 40); i++) sb.append("    at ").append(st[i]).append('\n');
            }
        } catch (Throwable t) { sb.append("  (读取失败: ").append(t).append(")\n"); }
        sb.append("\n---- 最近日志 ----\n").append(recentLogs());
        String sys = readSystemAnr();
        if (sys != null && sys.length() > 0) {
            sb.append("\n---- /data/anr 最新文件（截取） ----\n").append(sys).append('\n');
        }
        return sb.toString();
    }

    /** Tries to include the newest readable file under /data/anr (normally unreadable for apps). */
    private static String readSystemAnr() {
        InputStream in = null;
        try {
            File dir = new File("/data/anr");
            File[] fs = dir.listFiles();
            if (fs == null || fs.length == 0) return "";
            File best = null;
            long bestT = 0;
            for (File f : fs) {
                try {
                    if (f.isFile() && f.canRead() && f.length() > 0 && f.lastModified() > bestT) { best = f; bestT = f.lastModified(); }
                } catch (Throwable ignored) {}
            }
            if (best == null) return "";
            if (System.currentTimeMillis() - bestT > 300000L) return "";    // only something recent
            in = new java.io.FileInputStream(best);
            byte[] buf = new byte[48000];
            int n = 0, r;
            while (n < buf.length && (r = in.read(buf, n, buf.length - n)) > 0) n += r;
            return "[" + best.getName() + "]\n" + new String(buf, 0, n, StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "";
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) {}
        }
    }

    // ---------------- where the report goes ----------------

    /**
     * Writes the report and returns where it landed (human-readable), or null when every location
     * refused the write.
     */
    static String saveReport(Context ctx, String name, String body) {
        if (ctx == null) return null;
        byte[] data = body.getBytes(StandardCharsets.UTF_8);

        // 1) shared storage root: /storage/emulated/0/上滑_crash_xxx.txt
        try {
            File root = Environment.getExternalStorageDirectory();
            if (root != null && root.exists()) {
                File f = new File(root, name);
                if (writeBytes(f, data) && f.length() > 0) {
                    try { MediaScannerConnection.scanFile(ctx, new String[]{f.getAbsolutePath()}, new String[]{"text/plain"}, null); } catch (Throwable ignored) {}
                    return f.getAbsolutePath();
                }
            }
        } catch (Throwable ignored) {}

        // 2) public Download folder through MediaStore (Android 10+): shows up in 文件管理
        if (Build.VERSION.SDK_INT >= 29) {
            OutputStream os = null;
            Uri uri = null;
            try {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                v.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/");
                uri = ctx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (uri != null) {
                    os = ctx.getContentResolver().openOutputStream(uri);
                    if (os != null) {
                        os.write(data);
                        os.flush();
                        os.close();
                        os = null;
                        return "Download/" + name + " (存储根目录不可写，已放到“下载”文件夹)";
                    }
                }
            } catch (Throwable ignored) {
                if (os != null) try { os.close(); } catch (Throwable ignored2) {}
                try { if (uri != null) ctx.getContentResolver().delete(uri, null, null); } catch (Throwable ignored2) {}
            }
        }

        // 3) the app's own external folder: Android/data/com.sanhe.sv/files/
        try {
            File dir = ctx.getExternalFilesDir(null);
            if (dir != null) {
                if (!dir.exists()) dir.mkdirs();
                File f = new File(dir, name);
                if (writeBytes(f, data) && f.length() > 0) return f.getAbsolutePath();
            }
        } catch (Throwable ignored) {}

        // 4) internal storage: /data/data/com.sanhe.sv/files/ (only reachable via adb / root)
        try {
            File dir = ctx.getFilesDir();
            if (dir != null) {
                File f = new File(dir, name);
                if (writeBytes(f, data) && f.length() > 0) return f.getAbsolutePath();
            }
        } catch (Throwable ignored) {}

        return null;
    }

    private static boolean writeBytes(File f, byte[] data) {
        FileOutputStream fo = null;
        try {
            fo = new FileOutputStream(f);
            fo.write(data);
            fo.flush();
            fo.close();
            fo = null;
            return f.length() > 0;
        } catch (Throwable t) {
            try { if (fo != null) fo.close(); } catch (Throwable ignored) {}
            try { if (f.exists() && f.length() == 0) f.delete(); } catch (Throwable ignored) {}
            return false;
        }
    }

    // ---------------- misc text helpers ----------------

    private static String nowText() {
        synchronized (TS) { return TS.format(new Date()); }
    }

    private static String versionText() {
        try {
            PackageInfo pi = appCtx.getPackageManager().getPackageInfo(appCtx.getPackageName(), 0);
            return pi.versionName + " (" + pi.versionCode + ")";
        } catch (Throwable t) { return "?"; }
    }

    private static String safe(String s) { return s == null ? "?" : s; }
}
