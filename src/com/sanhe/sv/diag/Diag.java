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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * v3.6 diagnostics: writes a readable report whenever the app crashes or the main thread freezes,
 * so the file can simply be copied off the phone and sent over for analysis. Everything here is
 * wrapped in try/catch — logging must never become a second reason to crash.
 *
 * v3.7: everything goes into one folder named "sherror":
 *   crash_yyyyMMdd_HHmmss.txt / anr_yyyyMMdd_HHmmss.txt / error_yyyyMMdd_HHmmss.txt
 * v4.3: the version is part of the file name so a report shows at a glance which build wrote it:
 *   crash_v42_yyyyMMdd_HHmmss.txt / anr_v42_yyyyMMdd_HHmmss.txt / error_v42_yyyyMMdd_HHmmss.txt
 *   ("v42" is the versionName 4.2 with its dots removed; the folder and time format are unchanged)
 *
 * Where: first /storage/emulated/0/sherror/ (works up to Android 9, and Android 10 with legacy
 * storage); if that is refused, Download/sherror/ through MediaStore (Android 10+); then the app's
 * own external folder .../files/sherror/; finally internal files/sherror/. The chosen path is
 * shown in a toast (crash/anr) or kept in the in-memory log (errors).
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
            try { GhLogUploader.note(line + "\n"); } catch (Throwable ignored) {}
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
        try { BOOT_AT = Process.getStartUptimeMillis(); } catch (Throwable ignored) { BOOT_AT = SystemClock.uptimeMillis(); }
        installCrashHandler();
        startAnrWatchdog();
        ensureDbgThread();
        // v6.0: 调试日志开关，默认关闭；只有用户在设置页手动打开后才写 debug_* 并上传
        try { DBG_ON = appCtx.getSharedPreferences(DBG_PREF, Context.MODE_PRIVATE).getBoolean("debug_log", false); } catch (Throwable t) { DBG_ON = false; }
        if (DBG_ON) { try { com.sanhe.sv.diag.LogUploader.onEnabled(appCtx); } catch (Throwable ignored) {} }
        try { GhLogUploader.init(appCtx); } catch (Throwable ignored) {}
        try { com.sanhe.sv.net.ClipLink.init(appCtx); } catch (Throwable ignored) {}
        try { pruneLocalLogs(); } catch (Throwable ignored) {}   // v16.3: 启动也清本地日志，只留最近2条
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
                        String name = reportName("crash");
                        path = saveReport(appCtx, name, body);
                        toastFromAnyThread(path == null ? "崩溃报告写入失败" : "崩溃报告已保存: " + path);
                        log("Diag", "crash saved -> " + path);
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
                                // v3.9: a big "no heartbeat" gap does NOT prove a hang. When the app is in the
                                // background the system's cached-app freezer pauses the WHOLE process — the main
                                // thread and this watchdog thread alike — so after unfreezing the uptime gap is
                                // large although nothing was blocked. Confirm with a ping to the main looper and
                                // only report if the main thread really does not answer right now.
                                boolean answered = pingMain(main, 1500);
                                if (answered) {
                                    beat.set(SystemClock.uptimeMillis());
                                    reported = false;
                                    continue;
                                }
                                if (!reported) {
                                    reported = true;
                                    String body = buildAnrReport(stall);
                                    String name = reportName("anr");
                                    String path = saveReport(appCtx, name, body);
                                    log("Diag", "anr saved -> " + path);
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

    /**
     * v3.9: posts an empty message to the main looper and waits up to timeoutMs for it to run.
     * true  -> the main thread is alive and processing messages right now (not a real ANR).
     * false -> nothing ran in time: the main thread really is stuck (or the looper is frozen/blocked).
     */
    private static boolean pingMain(Handler main, long timeoutMs) {
        try {
            final CountDownLatch latch = new CountDownLatch(1);
            boolean posted = main.post(new Runnable() {
                @Override public void run() { latch.countDown(); }
            });
            if (!posted) return false;
            return latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            return false;
        }
    }

    private static String stamp() {
        synchronized (FILE_TS) { return FILE_TS.format(new Date()); }
    }

    /** v4.3: cached short version tag for report file names — versionName "4.2" -> "v42". */
    private static volatile String VER_TAG = null;

    private static String verTag() {
        String v = VER_TAG;
        if (v != null) return v;
        String out = "v0";
        try {
            PackageInfo pi = appCtx.getPackageManager().getPackageInfo(appCtx.getPackageName(), 0);
            String n = pi.versionName == null ? "" : pi.versionName.trim();
            StringBuilder sb = new StringBuilder("v");
            for (int i = 0; i < n.length(); i++) {
                char ch = n.charAt(i);
                if ((ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')) sb.append(ch);
            }
            if (sb.length() > 1) out = sb.toString();
        } catch (Throwable ignored) {}
        VER_TAG = out;
        return out;
    }

    /** v4.3: report file name: <prefix>_<vNN>_<yyyyMMdd_HHmmss>.txt */
    private static String reportName(String prefix) {
        return prefix + "_" + verTag() + "_" + stamp() + ".txt";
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
        sb.append("复核：心跳超时后又向主线程发了一次探测消息，等了 1.5 秒仍未处理，确认卡住（v3.9 起会先复核，进程在后台被系统冻结不再误报）\n");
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

    // ---------------- v3.7: error logs -> sherror/error_*.txt ----------------

    private static final java.util.concurrent.ConcurrentHashMap<String, Long> ERR_LAST = new java.util.concurrent.ConcurrentHashMap<>();
    private static final AtomicLong ERR_FILES = new AtomicLong(0);
    private static final int ERR_FILE_CAP = 60;          // per run: never let a failing loop fill the folder

    /**
     * v3.7: records one error (network failure, bad API answer, parse failure, playback error ...) as
     * sherror/error_yyyyMMdd_HHmmss.txt. Never throws, never blocks the caller for long; the same tag
     * is throttled to one file every 2 s so a retry loop cannot flood the folder.
     */
    public static void error(String tag, String msg) {
        try { error(tag, msg, null); } catch (Throwable ignored) {}
    }

    public static void error(String tag, String msg, Throwable t) {
        try {
            log(tag, msg + (t == null ? "" : (" | " + t)));
            if (appCtx == null) return;
            long now = System.currentTimeMillis();
            Long last = ERR_LAST.get(tag);
            if (last != null && now - last < 2000L) return;
            if (ERR_FILES.get() >= ERR_FILE_CAP) return;
            ERR_LAST.put(tag, now);
            StringBuilder sb = new StringBuilder(header("错误 [error]"));
            sb.append("类型: ").append(tag).append('\n');
            sb.append("\n---- 错误 ----\n");
            sb.append(msg == null ? "(null)" : msg).append('\n');
            if (t != null) {
                java.io.StringWriter sw = new java.io.StringWriter();
                t.printStackTrace(new java.io.PrintWriter(sw));
                sb.append(sw.toString()).append('\n');
            }
            sb.append("\n---- 最近日志 ----\n").append(recentLogs());
            String path = saveReport(appCtx, reportName("error"), sb.toString());
            if (path != null) ERR_FILES.incrementAndGet();
        } catch (Throwable ignored) {}
    }

    // ---------------- v4.0: launch timing + 10 s load-timeout report ----------------

    private static volatile long BOOT_AT = 0L;

    /** v4.0: launch stage timing, "+Nms" counts from process start (also lands in recentLogs for later reports). */
    public static void boot(String stage) {
        try {
            long now = SystemClock.uptimeMillis();
            if (BOOT_AT == 0L) { try { BOOT_AT = Process.getStartUptimeMillis(); } catch (Throwable ignored) { BOOT_AT = now; } }
            long ms = now - BOOT_AT;
            log("Boot", "+" + ms + "ms " + stage);
            bootStage(stage);
            // v5.5: 启动阶段也进 debug_app（含启动页消失时刻，供「启动页消失→首帧」耗时用）
            if (stage != null && (stage.startsWith("dismissSplash") || stage.indexOf("first frame") >= 0 || stage.startsWith("quickstart"))) {
                if (stage.startsWith("dismissSplash")) SPLASH_GONE_AT = now;
                dlog("app", "boot", "+" + ms + "ms " + stage);
            }
        } catch (Throwable ignored) {}
    }

    // v4.7: the boot timeline is kept aside so the launch can be profiled from a plain file
    private static final java.util.ArrayList<String> BOOT_STAGES = new java.util.ArrayList<>();

    /** v4.7: append one launch-timeline line (same "+Nms stage" text as the log). */
    public static void bootStage(String stage) {
        try {
            long now = SystemClock.uptimeMillis();
            if (BOOT_AT == 0L) { try { BOOT_AT = Process.getStartUptimeMillis(); } catch (Throwable ignored) { BOOT_AT = now; } }
            long ms = now - BOOT_AT;
            synchronized (BOOT_STAGES) {
                BOOT_STAGES.add("+" + ms + "ms  " + stage);
                if (BOOT_STAGES.size() > 200) BOOT_STAGES.remove(0);
            }
        } catch (Throwable ignored) {}
    }

    /**
     * v4.7: write the collected launch timeline to sherror/boot_vNN_yyyyMMdd_HHmmss.txt so the start-up
     * profile can be read straight off the phone. Returns the path, or null when nothing was written.
     */
    public static String flushBootLog() {
        try {
            if (appCtx == null) return null;
            StringBuilder sb = new StringBuilder();
            sb.append("上滑 启动时间线\n");
            sb.append("时间: ").append(nowText()).append('\n');
            sb.append("版本: ").append(versionText()).append("  (包名 com.sanhe.sv)\n");
            sb.append("机型: ").append(safe(Build.MANUFACTURER)).append(' ').append(safe(Build.MODEL)).append('\n');
            sb.append("系统: Android ").append(safe(Build.VERSION.RELEASE)).append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n\n");
            sb.append("---- 启动阶段（自进程启动起的毫秒数） ----\n");
            synchronized (BOOT_STAGES) {
                if (BOOT_STAGES.isEmpty()) sb.append("  (无)\n");
                for (String l : BOOT_STAGES) sb.append("  ").append(l).append('\n');
            }
            sb.append("\n---- 最近日志 ----\n").append(recentLogs());
            String path = saveReport(appCtx, "boot_" + verTag() + "_" + stamp() + ".txt", sb.toString());
            log("Diag", "boot log -> " + path);
            return path;
        } catch (Throwable t) { return null; }
    }

    /** v4.0: milliseconds since process start (for timing lines in normal logs). */
    public static long sinceBootMs() {
        try { return SystemClock.uptimeMillis() - BOOT_AT; } catch (Throwable t) { return -1L; }
    }

    /**
     * v4.0: a clip (or live room) was still not playing 10 s after it started loading.
     * Always writes sherror/error_yyyyMMdd_HHmmss.txt (the caller guarantees one file per load attempt,
     * so there is no throttling here). Returns the written path / location, or null when nothing could be written.
     */
    public static String loadTimeout(String detail) {
        try {
            log("LoadTimeout", detail == null ? "(null)" : detail.replace('\n', ' '));
            if (appCtx == null) return null;
            StringBuilder sb = new StringBuilder(header("加载超时"));
            sb.append("类型: load-timeout\n");
            sb.append("\n---- 加载超时详情 ----\n");
            sb.append(detail == null ? "(null)" : detail).append('\n');
            sb.append("\n---- 主线程堆栈 ----\n");
            try {
                StackTraceElement[] st = Looper.getMainLooper().getThread().getStackTrace();
                for (int i = 0; i < Math.min(st.length, 40); i++) sb.append("    at ").append(st[i]).append('\n');
            } catch (Throwable t) { sb.append("  (读取失败: ").append(t).append(")\n"); }
            sb.append("\n---- 最近日志 ----\n").append(recentLogs());
            return saveReport(appCtx, reportName("error"), sb.toString());
        } catch (Throwable t) {
            return null;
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
        String kind = name.startsWith("crash_") ? "崩溃" : (name.startsWith("anr_") ? "卡顿" : "错误");
        // v3.7: every report goes into a "sherror" folder
        //   1) /storage/emulated/0/sherror/            (shared storage root; Android 10 with legacy storage and below)
        //   2) Download/sherror/ via MediaStore        (Android 10+ where the root is refused)
        //   3) Android/data/com.sanhe.sv/files/sherror (app's own external folder)
        //   4) internal files/sherror                  (last resort, adb only)
        // 1) shared storage root: /storage/emulated/0/sherror/
        try {
            File root = Environment.getExternalStorageDirectory();
            if (root != null && root.exists()) {
                File dir = new File(root, "sherror");
                if (!dir.exists()) dir.mkdirs();
                if (dir.isDirectory()) {
                    File f = new File(dir, name);
                    if (writeBytes(f, data) && f.length() > 0) {
                        try { MediaScannerConnection.scanFile(ctx, new String[]{f.getAbsolutePath()}, new String[]{"text/plain"}, null); } catch (Throwable ignored) {}
                        return f.getAbsolutePath();
                    }
                }
            }
        } catch (Throwable ignored) {}

        // 2) public Download/sherror via MediaStore (Android 10+)
        if (Build.VERSION.SDK_INT >= 29) {
            OutputStream os = null;
            Uri uri = null;
            try {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                v.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/sherror/");
                uri = ctx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (uri != null) {
                    os = ctx.getContentResolver().openOutputStream(uri);
                    if (os != null) {
                        os.write(data);
                        os.flush();
                        os.close();
                        os = null;
                        return "Download/sherror/" + name + "（根目录不可写，已放到下载文件夹的 sherror 里）";
                    }
                }
            } catch (Throwable ignored) {
                if (os != null) try { os.close(); } catch (Throwable ignored2) {}
                try { if (uri != null) ctx.getContentResolver().delete(uri, null, null); } catch (Throwable ignored2) {}
            }
        }

        // 3) the app's own external folder: Android/data/com.sanhe.sv/files/sherror/
        try {
            File base = ctx.getExternalFilesDir(null);
            if (base != null) {
                File dir = new File(base, "sherror");
                if (!dir.exists()) dir.mkdirs();
                File f = new File(dir, name);
                if (writeBytes(f, data) && f.length() > 0) return f.getAbsolutePath();
            }
        } catch (Throwable ignored) {}

        // 4) internal storage: /data/data/com.sanhe.sv/files/sherror/ (only reachable via adb / root)
        try {
            File base = ctx.getFilesDir();
            if (base != null) {
                File dir = new File(base, "sherror");
                if (!dir.exists()) dir.mkdirs();
                File f = new File(dir, name);
                if (writeBytes(f, data) && f.length() > 0) return f.getAbsolutePath();
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** v13.0: 日志上传成功后清理本地 sherror 日志，只留最近 2 条。 */
    public static void pruneLocalLogs() {
        try {
            java.util.ArrayList<File> dirs = new java.util.ArrayList<>();
            try { File root = Environment.getExternalStorageDirectory(); if (root != null) dirs.add(new File(root, "sherror")); } catch (Throwable ignored) {}
            try { if (appCtx != null && appCtx.getExternalFilesDir(null) != null) dirs.add(new File(appCtx.getExternalFilesDir(null), "sherror")); } catch (Throwable ignored) {}
            try { if (appCtx != null) dirs.add(new File(appCtx.getFilesDir(), "sherror")); } catch (Throwable ignored) {}
            java.util.ArrayList<File> all = new java.util.ArrayList<>();
            for (File dir : dirs) {
                File[] fs = dir.listFiles();
                if (fs == null) continue;
                for (File f : fs) if (f.isFile() && (f.getName().endsWith(".txt") || f.getName().endsWith(".zip")) && !f.getName().startsWith("cookie_")) all.add(f);
            }
            java.util.Collections.sort(all, new java.util.Comparator<File>() {
                @Override public int compare(File a, File b) { return Long.compare(b.lastModified(), a.lastModified()); }
            });
            for (int i = 2; i < all.size(); i++) { try { all.get(i).delete(); } catch (Throwable ignored) {} }
            // MediaStore Download/sherror
            if (appCtx != null && Build.VERSION.SDK_INT >= 29) {
                android.database.Cursor cur = null;
                try {
                    cur = appCtx.getContentResolver().query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        new String[]{MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.DATE_MODIFIED},
                        MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?", new String[]{"Download/sherror/%"}, MediaStore.MediaColumns.DATE_MODIFIED + " DESC");
                    int n = 0;
                    while (cur != null && cur.moveToNext()) {
                        String name = cur.getString(1);
                        if (name == null || !(name.endsWith(".txt") || name.endsWith(".zip")) || name.startsWith("cookie_")) continue;
                        n++;
                        if (n > 2) {
                            try { appCtx.getContentResolver().delete(android.content.ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cur.getLong(0)), null, null); } catch (Throwable ignored) {}
                        }
                    }
                } catch (Throwable ignored) {} finally { if (cur != null) cur.close(); }
            }
        } catch (Throwable ignored) {}
    }

    // ---------------- v4.8: cookie log files (cookie_<platform>_vNN_yyyyMMdd_HHmmss.txt) ----------------

    public static String verTagNow() { try { return verTag(); } catch (Throwable t) { return "v0"; } }
    public static String stampNow() { try { return stamp(); } catch (Throwable t) { return "0"; } }

    public static String versionNameNow() {
        try {
            PackageInfo pi = appCtx.getPackageManager().getPackageInfo(appCtx.getPackageName(), 0);
            return pi.versionName == null ? "?" : pi.versionName;
        } catch (Throwable t) { return "?"; }
    }

    /** v4.8: writes a cookie dump into the sherror folder (same fallback chain as every other report). */
    public static String saveCookieLog(String name, String body) {
        try {
            if (appCtx == null) return null;
            return saveReport(appCtx, name, body);
        } catch (Throwable t) { return null; }
    }

    /** v4.8: removes an earlier cookie dump wherever it was written. Never throws. */
    public static void deleteCookieLog(Context ctx, String name) {
        if (ctx == null || name == null || name.isEmpty()) return;
        try {
            File root = Environment.getExternalStorageDirectory();
            if (root != null) {
                File f = new File(new File(root, "sherror"), name);
                if (f.exists()) f.delete();
            }
        } catch (Throwable ignored) {}
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                ctx.getContentResolver().delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        MediaStore.MediaColumns.DISPLAY_NAME + "=? AND " + MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?",
                        new String[]{name, Environment.DIRECTORY_DOWNLOADS + "/sherror/%"});
            } catch (Throwable ignored) {}
        }
        try {
            File base = ctx.getExternalFilesDir(null);
            if (base != null) { File f = new File(new File(base, "sherror"), name); if (f.exists()) f.delete(); }
        } catch (Throwable ignored) {}
        try {
            File base = ctx.getFilesDir();
            if (base != null) { File f = new File(new File(base, "sherror"), name); if (f.exists()) f.delete(); }
        } catch (Throwable ignored) {}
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

    // ---------------- v5.5: debug channel files -> sherror/debug_<channel>_vNN_yyyyMMdd_HHmmss.txt ----------------
    // 每条链路的关键步骤都进这里，方便对着日志定位问题（不含 cookie 值 / token）。
    // 上限：单文件 2MB（写满加一行说明后停写）；sherror 里最多保留最近 5 个 debug_*.txt（新文件落盘时删最旧的）。

    // v6.0: 调试日志总开关（默认关）
    public static final String DBG_PREF = "sv_dbg";
    private static volatile boolean DBG_ON = false;
    public static boolean debugEnabled() { return DBG_ON; }
    public static void setDebugEnabled(Context ctx, boolean on) {
        DBG_ON = on;
        try {
            if (ctx != null) ctx.getApplicationContext().getSharedPreferences(DBG_PREF, Context.MODE_PRIVATE).edit().putBoolean("debug_log", on).apply();
        } catch (Throwable ignored) {}
        if (on) {
            ensureDbgThread();
            synchronized (DBG_LOCK) { DBG_SINKS.clear(); }      // 每次开启从新文件写起
            try { com.sanhe.sv.diag.LogUploader.onEnabled(ctx == null ? appCtx : ctx.getApplicationContext()); } catch (Throwable ignored) {}
            dlog("app", "dbg", "debug logging ON");
        } else {
            try { com.sanhe.sv.diag.LogUploader.onDisabled(); } catch (Throwable ignored) {}
            synchronized (DBG_LOCK) { DBG_SINKS.clear(); }
        }
    }

    private static final long DBG_MAX_BYTES = 2L * 1024 * 1024;
    private static final int DBG_KEEP_FILES = 5;
    private static final int DBG_MAX_LINE = 1500;
    private static final Object DBG_LOCK = new Object();
    private static final java.util.LinkedHashMap<String, DebugSink> DBG_SINKS = new java.util.LinkedHashMap<>();
    private static volatile long SPLASH_GONE_AT = 0L;
    private static android.os.HandlerThread dbgThread;
    private static volatile Handler dbgHandler;
    private static final Runnable DBG_FLUSH_RUN = new Runnable() { @Override public void run() { flushDebug(); } };

    private static final class DebugSink {
        String name;
        final StringBuilder pending = new StringBuilder();
        Uri uri;
        File file;
        boolean media = false;
        long written = 0L;
        boolean capped = false;
        long lines = 0L;                 // v6.1: total debug lines noted for this channel (upload bookkeeping)
    }

    /** v6.1: how many debug lines have been noted for this channel so far (0 if none yet). */
    public static long debugLineSeq(String channel) {
        if (channel == null) return 0L;
        synchronized (DBG_LOCK) {
            DebugSink s = DBG_SINKS.get(channel);
            return s == null ? 0L : s.lines;
        }
    }

    /**
     * v6.1: called by LogUploader right after a chunk of this channel was uploaded successfully.
     * Only when nothing new was logged since the uploaded snapshot (lines == seqAtUpload) do we drop the
     * local debug_* file; otherwise the file stays so the remaining lines can still be uploaded (and deleted
     * after that next success). Never throws.
     */
    public static void afterDebugUploaded(String channel, long seqAtUpload) {
        if (!DBG_ON || channel == null) return;
        try {
            File f = null; Uri u = null; String name = null; boolean media = false;
            synchronized (DBG_LOCK) {
                DebugSink s = DBG_SINKS.get(channel);
                if (s == null) return;
                if (s.lines != seqAtUpload) return;      // new lines arrived after the snapshot: keep the file for now
                // everything in "pending" belongs to the snapshot that was just uploaded -> drop it, do not write
                s.pending.setLength(0);
                f = s.file; u = s.uri; name = s.name; media = s.media;
                s.file = null; s.uri = null; s.written = 0L; s.capped = false;
                DBG_SINKS.remove(channel);               // next lines (if any) start a fresh file with a new timestamped name
            }
            boolean deleted = false;
            if (f != null && !media) {
                try { if (f.exists()) deleted = f.delete(); else deleted = true; } catch (Throwable ignored) {}
            } else if (u != null && appCtx != null) {
                try {
                    int n = appCtx.getContentResolver().delete(u, null, null);
                    deleted = n > 0;
                } catch (Throwable ignored) {}
                deleted = true;   // MediaStore row gone (or never created) — the file is not kept by us
            } else {
                deleted = true;   // nothing had been flushed to disk yet
            }
            log("Diag", "debug log uploaded & local file deleted: " + name + " ok=" + deleted);
        } catch (Throwable ignored) {}
    }

    private static void ensureDbgThread() {
        if (dbgHandler != null) return;
        try {
            android.os.HandlerThread ht = new android.os.HandlerThread("diag-dbg");
            ht.setDaemon(true);
            ht.start();
            dbgThread = ht;
            dbgHandler = new Handler(ht.getLooper());
        } catch (Throwable ignored) {}
    }

    /** v5.5: one debug line into sherror/debug_<channel>_vNN_<time>.txt (channel = xhs / dy / bv / app ...). Never throws. */
    public static void dlog(String channel, String tag, String msg) {
        if (!DBG_ON) return;          // v6.0: 开关关闭时不产生任何 debug 日志
        try {
            if (channel == null || channel.isEmpty()) channel = "app";
            String m = msg == null ? "" : msg;
            if (m.length() > DBG_MAX_LINE) m = m.substring(0, DBG_MAX_LINE) + "…";
            String line;
            synchronized (TS) { line = TS.format(new Date()); }
            line = line.substring(11) + " [" + tag + "] " + m + "\n";
            synchronized (DBG_LOCK) {
                DebugSink s = DBG_SINKS.get(channel);
                if (s == null) {
                    s = new DebugSink();
                    s.name = "debug_" + channel + "_" + verTag() + "_" + stamp() + ".txt";
                    DBG_SINKS.put(channel, s);
                }
                if (!s.capped && s.pending.length() < 262144) s.pending.append(line);
                s.lines++;
            }
            try { com.sanhe.sv.diag.LogUploader.note(channel, line); } catch (Throwable ignored) {}
            try { GhLogUploader.note(line); } catch (Throwable ignored) {}
            Handler h = dbgHandler;
            if (h != null) { h.removeCallbacks(DBG_FLUSH_RUN); h.postDelayed(DBG_FLUSH_RUN, 700); }
        } catch (Throwable ignored) {}
    }

    /** v5.5: milliseconds since the splash screen went away (0 when it has not gone yet). */
    public static long splashGoneAt() { return SPLASH_GONE_AT; }

    /** v5.5: appends every pending debug line to its file. Safe to call from any thread. */
    public static void flushDebug() {
        if (!DBG_ON) return;
        try {
            if (appCtx == null) return;
            java.util.ArrayList<DebugSink> list;
            synchronized (DBG_LOCK) { list = new java.util.ArrayList<DebugSink>(DBG_SINKS.values()); }
            for (int i = 0; i < list.size(); i++) {
                DebugSink s = list.get(i);
                String chunk;
                synchronized (DBG_LOCK) {
                    if (s.pending.length() == 0 || s.capped) continue;
                    chunk = s.pending.toString();
                    s.pending.setLength(0);
                }
                if (s.written == 0L) chunk = dbgHeader(s.name) + chunk;
                byte[] bytes = chunk.getBytes(StandardCharsets.UTF_8);
                long room = DBG_MAX_BYTES - s.written;
                if (room <= 0) { synchronized (DBG_LOCK) { s.capped = true; } continue; }
                if (bytes.length > room) {
                    int cut = (int) Math.max(0L, room - 160L);
                    chunk = new String(bytes, 0, cut, StandardCharsets.UTF_8) + "\n…（已达单文件 2MB 上限，后续记录已停止）\n";
                    synchronized (DBG_LOCK) { s.capped = true; }
                    bytes = chunk.getBytes(StandardCharsets.UTF_8);
                }
                if (s.written == 0L) openDebugSink(s);
                writeDebugChunk(s, bytes);
            }
        } catch (Throwable ignored) {}
    }

    private static String dbgHeader(String name) {
        StringBuilder sb = new StringBuilder();
        sb.append("上滑 调试日志 (").append(name).append(")\n");
        sb.append("版本: ").append(versionText()).append("  (包名 com.sanhe.sv)\n");
        sb.append("机型: ").append(safe(Build.MANUFACTURER)).append(' ').append(safe(Build.MODEL)).append('\n');
        sb.append("系统: Android ").append(safe(Build.VERSION.RELEASE)).append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("开始: ").append(nowText()).append("\n\n");
        return sb.toString();
    }

    private static void openDebugSink(DebugSink s) {
        if (appCtx == null) return;
        try { pruneDebugFiles(s.name); } catch (Throwable ignored) {}
        // 1) 共享存储根目录 sherror/（Android 10 以下 / 旧版存储）
        try {
            File root = Environment.getExternalStorageDirectory();
            if (root != null && root.exists()) {
                File dir = new File(root, "sherror");
                if (!dir.exists()) dir.mkdirs();
                if (dir.isDirectory()) {
                    File probe = new File(dir, ".dbg_probe");
                    if (writeBytes(probe, new byte[]{1})) {
                        try { probe.delete(); } catch (Throwable ignored) {}
                        s.file = new File(dir, s.name); s.media = false; return;
                    }
                }
            }
        } catch (Throwable ignored) {}
        // 2) Download/sherror 通过 MediaStore（Android 10+，用户能在下载文件夹 sherror 里直接看到）
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, s.name);
                v.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/sherror/");
                Uri uri = appCtx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (uri != null) { s.uri = uri; s.media = true; return; }
            } catch (Throwable ignored) {}
        }
        // 3) 应用外部目录 4) 内部目录
        try {
            File base = appCtx.getExternalFilesDir(null);
            if (base != null) {
                File dir = new File(base, "sherror");
                if (!dir.exists()) dir.mkdirs();
                s.file = new File(dir, s.name); s.media = false; return;
            }
        } catch (Throwable ignored) {}
        try {
            File base = appCtx.getFilesDir();
            if (base != null) {
                File dir = new File(base, "sherror");
                if (!dir.exists()) dir.mkdirs();
                s.file = new File(dir, s.name); s.media = false;
            }
        } catch (Throwable ignored) {}
    }

    private static void writeDebugChunk(DebugSink s, byte[] data) {
        if (s.file != null && !s.media) {
            FileOutputStream fo = null;
            try {
                fo = new FileOutputStream(s.file, true);
                fo.write(data); fo.flush(); fo.close(); fo = null;
                s.written += data.length;
                return;
            } catch (Throwable t) { try { if (fo != null) fo.close(); } catch (Throwable ignored) {} }
        }
        if (s.uri != null && appCtx != null) {
            OutputStream os = null;
            try {
                os = appCtx.getContentResolver().openOutputStream(s.uri, "wa");
                if (os != null) { os.write(data); os.flush(); os.close(); os = null; s.written += data.length; return; }
            } catch (Throwable t) { try { if (os != null) os.close(); } catch (Throwable ignored) {} }
            try {
                os = appCtx.getContentResolver().openOutputStream(s.uri, "wt");
                if (os != null) { os.write(data); os.flush(); os.close(); os = null; s.written += data.length; return; }
            } catch (Throwable t) { try { if (os != null) os.close(); } catch (Throwable ignored) {} }
        }
        // 兜底：应用自己的 sherror 目录
        try {
            File base = appCtx.getExternalFilesDir(null);
            if (base != null && (s.file == null || s.media)) {
                File dir = new File(base, "sherror");
                if (!dir.exists()) dir.mkdirs();
                s.file = new File(dir, s.name); s.media = false; s.uri = null;
                FileOutputStream fo = new FileOutputStream(s.file, true);
                fo.write(data); fo.flush(); fo.close();
                s.written += data.length;
            }
        } catch (Throwable ignored) {}
    }

    /** v5.5: keeps at most DBG_KEEP_FILES debug_*.txt files in sherror (oldest by name removed when a new one opens). */
    private static void pruneDebugFiles(String keepName) {
        try {
            java.util.ArrayList<String> names = new java.util.ArrayList<>();
            try {
                File root = Environment.getExternalStorageDirectory();
                if (root != null) {
                    File dir = new File(root, "sherror");
                    File[] fs = dir.isDirectory() ? dir.listFiles() : null;
                    if (fs != null) for (int i = 0; i < fs.length; i++) {
                        String n = fs[i].getName();
                        if (n.startsWith("debug_") && n.endsWith(".txt")) names.add(n);
                    }
                }
            } catch (Throwable ignored) {}
            if (Build.VERSION.SDK_INT >= 29 && appCtx != null) {
                android.database.Cursor c = null;
                try {
                    c = appCtx.getContentResolver().query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                            new String[]{MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME},
                            MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ? AND " + MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?",
                            new String[]{"debug_%", Environment.DIRECTORY_DOWNLOADS + "/sherror/%"}, null);
                    if (c != null) while (c.moveToNext()) {
                        String n = c.getString(1);
                        if (n != null && n.startsWith("debug_") && n.endsWith(".txt") && !names.contains(n)) names.add(n);
                    }
                } catch (Throwable ignored) {
                } finally { try { if (c != null) c.close(); } catch (Throwable ignored) {} }
            }
            if (names.size() < DBG_KEEP_FILES) return;
            java.util.Collections.sort(names);
            int toDelete = names.size() - (DBG_KEEP_FILES - 1);
            for (int i = 0; i < toDelete && i < names.size(); i++) {
                String n = names.get(i);
                if (n.equals(keepName)) continue;
                deleteDebugFile(n);
            }
        } catch (Throwable ignored) {}
    }

    private static void deleteDebugFile(String name) {
        try {
            File root = Environment.getExternalStorageDirectory();
            if (root != null) { File f = new File(new File(root, "sherror"), name); if (f.exists()) f.delete(); }
        } catch (Throwable ignored) {}
        if (Build.VERSION.SDK_INT >= 29 && appCtx != null) {
            try {
                appCtx.getContentResolver().delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        MediaStore.MediaColumns.DISPLAY_NAME + "=? AND " + MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?",
                        new String[]{name, Environment.DIRECTORY_DOWNLOADS + "/sherror/%"});
            } catch (Throwable ignored) {}
        }
        try { File base = appCtx.getExternalFilesDir(null); if (base != null) { File f = new File(new File(base, "sherror"), name); if (f.exists()) f.delete(); } } catch (Throwable ignored) {}
    }

    /** v5.5: URL safe for debug logs: scheme://host/path only — query string / fragment dropped (no signatures or tokens). */
    public static String urlForLog(String u) {
        try {
            if (u == null) return "";
            int q = u.indexOf('?');
            if (q >= 0) u = u.substring(0, q);
            int h = u.indexOf('#');
            if (h >= 0) u = u.substring(0, h);
            if (u.length() > 160) u = u.substring(0, 160) + "…";
            return u;
        } catch (Throwable t) { return ""; }
    }

    /** v5.5: short safe preview of a response body for debug logs (first N chars, whitespace collapsed). */
    public static String preview(String body, int n) {
        if (body == null) return "(null)";
        String t = body.replace('\n', ' ').replace('\r', ' ').trim();
        if (t.length() > n) t = t.substring(0, n) + "…";
        return t;
    }

    // ---------------- v6.3: 待上传日志文件（全前缀扫描，cookie_* 永不外传） ----------------

    /** v6.3: 一个位于 sherror 目录（共享根目录 / Download/sherror / 应用外置 / 应用内置）里的日志文件。 */
    public static final class UpFile {
        public final String name;
        public final long size;
        public final long mtime;      // ms
        final File file;              // 普通文件路径（media 时为 null）
        final Uri uri;                // MediaStore 项（普通文件时为 null）
        UpFile(String name, long size, long mtime, File file, Uri uri) {
            this.name = name; this.size = size; this.mtime = mtime; this.file = file; this.uri = uri;
        }
        public boolean isMedia() { return uri != null; }
    }

    private static boolean uploadableName(String n) {
        if (n == null) return false;
        if (!n.endsWith(".txt")) return false;
        if (n.startsWith("cookie_")) return false;      // cookie 文件含 cookie 值，永不上传
        if (n.startsWith(".")) return false;
        return true;
    }

    private static void addUpDir(File dir, java.util.ArrayList<UpFile> out, java.util.HashSet<String> seen) {
        try {
            File[] fs = dir != null && dir.isDirectory() ? dir.listFiles() : null;
            if (fs == null) return;
            for (int i = 0; i < fs.length; i++) {
                File f = fs[i];
                try {
                    if (f == null || !f.isFile()) continue;
                    String n = f.getName();
                    if (!uploadableName(n) || seen.contains(n)) continue;
                    seen.add(n);
                    out.add(new UpFile(n, f.length(), f.lastModified(), f, null));
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
    }

    /** v6.3: 列出所有可上传的 sherror 日志文件（error_/login_fail_/crash_/anr_/boot_/debug_ 及任何其它 .txt，排除 cookie_*），按 mtime 旧→新。 */
    public static java.util.List<UpFile> listUploadFiles() {
        java.util.ArrayList<UpFile> out = new java.util.ArrayList<UpFile>();
        java.util.HashSet<String> seen = new java.util.HashSet<String>();
        // 1) 共享存储根目录 sherror/
        try {
            File root = Environment.getExternalStorageDirectory();
            if (root != null) addUpDir(new File(root, "sherror"), out, seen);
        } catch (Throwable ignored) {}
        // 2) Download/sherror/（MediaStore，Android 10+）
        if (Build.VERSION.SDK_INT >= 29 && appCtx != null) {
            android.database.Cursor c = null;
            try {
                c = appCtx.getContentResolver().query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        new String[]{MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
                                MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED},
                        MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ? AND " + MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?",
                        new String[]{"%.txt", Environment.DIRECTORY_DOWNLOADS + "/sherror/%"}, null);
                if (c != null) while (c.moveToNext()) {
                    try {
                        long id = c.getLong(0);
                        String n = c.getString(1);
                        long size = c.getLong(2);
                        long mod = c.getLong(3) * 1000L;
                        if (!uploadableName(n) || seen.contains(n)) continue;
                        seen.add(n);
                        Uri u = android.content.ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id);
                        out.add(new UpFile(n, size, mod, null, u));
                    } catch (Throwable ignored) {}
                }
            } catch (Throwable ignored) {
            } finally { try { if (c != null) c.close(); } catch (Throwable ignored) {} }
        }
        // 3) 应用外置目录 4) 应用内置目录
        try { File base = appCtx != null ? appCtx.getExternalFilesDir(null) : null; if (base != null) addUpDir(new File(base, "sherror"), out, seen); } catch (Throwable ignored) {}
        try { File base = appCtx != null ? appCtx.getFilesDir() : null; if (base != null) addUpDir(new File(base, "sherror"), out, seen); } catch (Throwable ignored) {}
        try {
            java.util.Collections.sort(out, new java.util.Comparator<UpFile>() {
                @Override public int compare(UpFile a, UpFile b) {
                    if (a.mtime != b.mtime) return a.mtime < b.mtime ? -1 : 1;
                    return a.name.compareTo(b.name);
                }
            });
        } catch (Throwable ignored) {}
        return out;
    }

    /** v6.3: 读出一个待上传文件的全部文本（读不了返回 null）。 */
    public static String readUpFile(UpFile f) {
        if (f == null) return null;
        InputStream in = null;
        try {
            if (f.file != null) in = new java.io.FileInputStream(f.file);
            else if (f.uri != null && appCtx != null) in = appCtx.getContentResolver().openInputStream(f.uri);
            if (in == null) return null;
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) { bo.write(b, 0, n); if (bo.size() > 8 * 1024 * 1024) break; }
            return new String(bo.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        } finally { try { if (in != null) in.close(); } catch (Throwable ignored) {} }
    }

    /** v6.3: 删除某个名字的日志文件（所有位置全部删掉，MediaStore 行也删）。 */
    public static boolean deleteUpFile(String name) {
        if (name == null || name.isEmpty()) return false;
        boolean any = false;
        try {
            File root = Environment.getExternalStorageDirectory();
            if (root != null) { File f = new File(new File(root, "sherror"), name); if (f.exists()) { any |= f.delete(); } }
        } catch (Throwable ignored) {}
        if (Build.VERSION.SDK_INT >= 29 && appCtx != null) {
            try {
                int n = appCtx.getContentResolver().delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        MediaStore.MediaColumns.DISPLAY_NAME + "=? AND " + MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?",
                        new String[]{name, Environment.DIRECTORY_DOWNLOADS + "/sherror/%"});
                any |= n > 0;
            } catch (Throwable ignored) {}
        }
        try { File base = appCtx != null ? appCtx.getExternalFilesDir(null) : null; if (base != null) { File f = new File(new File(base, "sherror"), name); if (f.exists()) any |= f.delete(); } } catch (Throwable ignored) {}
        try { File base = appCtx != null ? appCtx.getFilesDir() : null; if (base != null) { File f = new File(new File(base, "sherror"), name); if (f.exists()) any |= f.delete(); } } catch (Throwable ignored) {}
        return any;
    }

    /** v6.3: 正在被写入（活跃 debug sink）的文件名 —— 上传器会等它空闲下来再传。 */
    public static java.util.HashSet<String> activeDebugNames() {
        java.util.HashSet<String> out = new java.util.HashSet<String>();
        try {
            synchronized (DBG_LOCK) {
                for (DebugSink s : DBG_SINKS.values()) if (s != null && s.name != null) out.add(s.name);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    /**
     * v6.3: 上传器确认某个 debug_ 文件已送达（uploadedSize = 上传快照时的字节数）后调用：
     *  - 期间没有新内容 -> 关掉这个 sink（下一行日志会开一个新文件），并删掉本地文件；
     *  - 期间又有新行 -> 关掉当前文件并换一个新文件名继续写（旧文件删掉，新内容下一轮再传）。
     */
    public static void afterDebugFileUploaded(String name, long uploadedSize) {
        try {
            if (name != null && name.startsWith("debug_")) {
                String ch = null; boolean quiet = false;
                synchronized (DBG_LOCK) {
                    for (java.util.Map.Entry<String, DebugSink> e : DBG_SINKS.entrySet()) {
                        DebugSink s = e.getValue();
                        if (s != null && name.equals(s.name)) {
                            ch = e.getKey();
                            quiet = s.written <= uploadedSize && s.pending.length() == 0;
                            if (quiet) DBG_SINKS.remove(ch);
                            else {
                                s.file = null; s.uri = null; s.media = false; s.written = 0L; s.capped = false;
                                s.name = "debug_" + ch + "_" + verTag() + "_" + stamp() + ".txt";
                            }
                            break;
                        }
                    }
                }
                log("Diag", "debug file uploaded: " + name + " quiet=" + quiet + " ch=" + ch);
            }
        } catch (Throwable ignored) {}
        try { deleteUpFile(name); } catch (Throwable ignored) {}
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
