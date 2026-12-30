package com.sanhe.sv.diag;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Build;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

/**
 * v6.0: 设置页「调试日志」开关打开后，debug_* 日志自动中继上传（异步、失败重试、不阻塞播放）。
 * v6.3: 重写 —— 不再只看内存里的 debug 行，而是直接扫描 sherror 目录下的所有日志文件：
 *       error_* / login_fail_* / crash_* / anr_* / boot_* / debug_* / 其它 .txt 全部上传（cookie_* 含 cookie 值，永不上传）。
 *
 * 为什么是「中继」：App 没有 Today 账号令牌，不能直接写 Today Space。所以走两步：
 *   1) 把一段日志文本 POST 到 paste.rs，拿回一个一次性链接；
 *   2) 往 ntfy.sh 的固定私有信道发一条很小的通知（文件名 / 大小 / sha256 / 链接）。
 * 助手侧读到通知后，把链接内容抓取并存进 Today 私有 Space（上滑调试日志），助手就能直接取。
 *
 * v6.3 规则：
 *   - 待上传 = sherror 下所有 .txt（排除 cookie_*），按修改时间旧→新，逐个串行上传（一轮最多 4 个）；
 *   - 正在写入的 debug_ 文件：空闲 10 秒（或已有 48KB）才上传快照，传完让 Diag 换新文件；
 *   - 大文件按行边界切片（每片 ≤ 180KB），片名 <原文件名>__partKofN，绝不因为大而跳过；
 *   - ntfy 回执里有 id 才算「已收到」→ 删本地文件；失败保留文件并指数退避（8s → 120s）；
 *   - 上传前 sanitize 打码候选 token / cookie 片段。
 */
public final class LogUploader {
    private LogUploader() {}

    public static final String PASTE_URL = "https://paste.rs/";
    public static final String TOPIC = "slide_dbg_k7m2q9x4v1p8";
    public static final String NTFY_URL = "https://ntfy.sh/" + TOPIC;

    private static final String PREF = Diag.DBG_PREF;
    private static final int PART_MAX_CHARS = 180000;   // 单片上限（字符）
    private static final int ROUND_MAX_FILES = 4;       // 一轮最多串行上传几个文件（3~5）
    private static final long RETRY_BASE_MS = 8000L;
    private static final long RETRY_MAX_MS = 120000L;
    private static final long ACTIVE_IDLE_MS = 10000L;  // 活跃 debug 文件空闲多久才算稳定
    private static final long ACTIVE_BIG_BYTES = 48L * 1024L;

    private static final Object LOCK = new Object();
    private static Context appCtx;
    private static volatile boolean enabled = false;
    private static Thread worker;
    private static volatile long lastOkAt = 0L;
    private static volatile String lastOkName = "";
    private static volatile String lastError = "";
    private static volatile int failCount = 0;
    private static volatile int pendingCount = 0;
    private static volatile String progress = "";
    private static volatile long lastScanAt = 0L;
    private static volatile boolean uploadNowRequested = false;
    private static final HashMap<String, Long> NEXT_TRY = new HashMap<String, Long>();
    private static final HashMap<String, Integer> FAILS = new HashMap<String, Integer>();

    /** Turns the uploader on (called from Diag.setDebugEnabled / Diag.install when the switch is on). */
    public static void onEnabled(Context ctx) {
        if (ctx != null) appCtx = ctx.getApplicationContext();
        synchronized (LOCK) {
            if (enabled) return;
            enabled = true;
            failCount = 0;
            NEXT_TRY.clear(); FAILS.clear();
            try {
                SharedPreferences sp = appCtx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
                lastOkAt = sp.getLong("upload_last_ok", 0L);
                lastOkName = sp.getString("upload_last_name", "");
            } catch (Throwable ignored) {}
            startWorker();
        }
    }

    /** Turns the uploader off (no network at all while the debug switch is off). */
    public static void onDisabled() {
        synchronized (LOCK) {
            enabled = false;
            NEXT_TRY.clear(); FAILS.clear();
            progress = "";
            LOCK.notifyAll();
        }
    }

    public static long lastOkAt() { return lastOkAt; }
    public static String lastOkName() { return lastOkName == null ? "" : lastOkName; }
    public static String lastError() { return lastError == null ? "" : lastError; }
    /** v6.3: 最近一次扫描看到的待上传文件数（缓存值，不碰磁盘）。 */
    public static int pendingCount() { return pendingCount; }
    /** v6.3: 正在做什么，例如「正在上传 2/4：error_v62_….txt」。 */
    public static String progressText() { return progress == null ? "" : progress; }

    /** v6.3: 设置页「立即上传日志」——清掉退避、立刻重新扫描上传。 */
    public static void requestUploadNow() {
        synchronized (LOCK) {
            NEXT_TRY.clear(); FAILS.clear();
            failCount = 0;
            lastError = "";
            progress = "已请求立即上传，马上开始…";
            uploadNowRequested = true;
            LOCK.notifyAll();
        }
    }

    /** Kept for Diag.dlog (v6.3: the uploader now watches the files on disk; this is only a cheap hint). */
    public static void note(String channel, String line) {
        // no-op: debug_* files are flushed by Diag every 700ms and picked up by the scanner
    }

    private static void startWorker() {
        if (worker != null) return;
        Thread t = new Thread(new Runnable() { @Override public void run() { loop(); } }, "diag-upload");
        t.setDaemon(true);
        worker = t;
        t.start();
    }

    private static void loop() {
        while (true) {
            try {
                if (!enabled) { Thread.sleep(500L); continue; }
                long now = System.currentTimeMillis();
                // scan files on disk
                List<Diag.UpFile> all = null;
                try { all = Diag.listUploadFiles(); } catch (Throwable t) { all = new ArrayList<Diag.UpFile>(); }
                HashSet<String> active = null;
                try { active = Diag.activeDebugNames(); } catch (Throwable t) { active = new HashSet<String>(); }
                lastScanAt = now;

                int dueTotal = 0;
                ArrayList<Diag.UpFile> due = new ArrayList<Diag.UpFile>();
                for (int i = 0; i < all.size(); i++) {
                    Diag.UpFile f = all.get(i);
                    if (f == null || f.size <= 0) continue;
                    if (active.contains(f.name)) {
                        // still being written -> only upload a snapshot once it is quiet or big enough
                        long age = now - f.mtime;
                        if (!(age >= ACTIVE_IDLE_MS || f.size >= ACTIVE_BIG_BYTES)) continue;
                    }
                    dueTotal++;
                    Long nt = NEXT_TRY.get(f.name);
                    if (nt != null && now < nt.longValue()) continue;
                    due.add(f);
                }
                pendingCount = dueTotal;
                if (due.isEmpty()) {
                    if (dueTotal == 0 && !progress.startsWith("正在上传")) progress = "";
                    synchronized (LOCK) { LOCK.wait(900L); }
                    continue;
                }

                int doneThisRound = 0;
                for (int i = 0; i < due.size() && doneThisRound < ROUND_MAX_FILES; i++) {
                    if (!enabled) break;
                    Diag.UpFile f = due.get(i);
                    if (uploadNowRequested) { uploadNowRequested = false; }
                    String err = uploadFile(f, due.size(), i);
                    synchronized (LOCK) {
                        if (err == null) {
                            // confirmed (ntfy returned an id) -> delete local file(s) / rotate active debug sink
                            try { Diag.afterDebugFileUploaded(f.name, f.size); } catch (Throwable ignored) {}
                            NEXT_TRY.remove(f.name); FAILS.remove(f.name);
                            failCount = 0; lastError = "";
                            lastOkAt = System.currentTimeMillis();
                            lastOkName = f.name;
                            saveOk(lastOkAt, lastOkName);
                        } else {
                            failCount++;
                            lastError = err + "（" + f.name + "）";
                            Integer n0 = FAILS.get(f.name);
                            int n = (n0 == null ? 0 : n0.intValue()) + 1;
                            FAILS.put(f.name, n);
                            long back = RETRY_BASE_MS << Math.min(n - 1, 4);
                            if (back > RETRY_MAX_MS) back = RETRY_MAX_MS;
                            NEXT_TRY.put(f.name, System.currentTimeMillis() + back);
                            if (n == 1 || n == 3 || n == 6) {
                                try { Diag.log("LogUploader", "upload failed file=" + f.name + " attempts=" + n + " err=" + err); } catch (Throwable ignored) {}
                            }
                        }
                    }
                    doneThisRound++;
                }
                progress = dueTotal > 0 ? ("剩余 " + Math.max(0, dueTotal - doneThisRound) + " 份待上传") : "";
                Thread.sleep(doneThisRound > 0 ? 250L : 700L);
            } catch (Throwable t) {
                try { Thread.sleep(1500L); } catch (InterruptedException ignored) {}
            }
        }
    }

    private static void saveOk(long at, String name) {
        try {
            SharedPreferences sp = appCtx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
            sp.edit().putLong("upload_last_ok", at).putString("upload_last_name", name == null ? "" : name).apply();
        } catch (Throwable ignored) {}
    }

    /** Read, sanitize, split into parts, upload every part. Returns null when ALL parts were acknowledged. */
    private static String uploadFile(Diag.UpFile f, int total, int idx) {
        try {
            String raw = Diag.readUpFile(f);
            if (raw == null) return "读取失败";
            if (raw.length() == 0) return "空文件";
            String text = sanitize(raw);
            ArrayList<String> parts = splitParts(text, PART_MAX_CHARS);
            String ver = verTag();
            String ch = channelOf(f.name);
            String dev = (Build.MANUFACTURER + "-" + Build.MODEL).replace(' ', '_').replace('\n', '_');
            for (int k = 0; k < parts.size(); k++) {
                String part = parts.get(k);
                String pname = parts.size() == 1 ? f.name : (f.name + "__part" + (k + 1) + "of" + parts.size());
                progress = "正在上传 " + (idx + 1) + "/" + total + "：" + pname + (parts.size() > 1 ? "" : "");
                String err = uploadOne(part, ver, ch, dev, pname);
                if (err != null) return err;
            }
            return null;
        } catch (Throwable t) {
            return String.valueOf(t);
        }
    }

    /** Splits by line boundaries into chunks of at most maxChars characters (never drops anything). */
    static ArrayList<String> splitParts(String text, int maxChars) {
        ArrayList<String> out = new ArrayList<String>();
        if (text == null) return out;
        if (text.length() <= maxChars) { out.add(text); return out; }
        int pos = 0, n = text.length();
        while (pos < n) {
            int end = Math.min(n, pos + maxChars);
            if (end < n) {
                int nl = text.lastIndexOf('\n', end - 1);
                if (nl > pos + maxChars / 2) end = nl + 1;        // cut after that newline
            }
            out.add(text.substring(pos, end));
            pos = end;
        }
        return out;
    }

    /** Channel guess from the file name: debug_dy_v62_... -> dy ; error_v62_... -> error ; login_fail_x_... -> login_fail */
    static String channelOf(String name) {
        try {
            if (name == null) return "log";
            if (name.startsWith("debug_")) {
                String r = name.substring(6);
                int u = r.indexOf('_');
                return u > 0 ? r.substring(0, u) : "debug";
            }
            if (name.startsWith("login_fail_")) return "login_fail";
            int u = name.indexOf('_');
            return u > 0 ? name.substring(0, u) : name;
        } catch (Throwable t) { return "log"; }
    }

    /**
     * One part: POST to paste.rs, then announce on ntfy.
     * Returns null only when the ntfy response carries an id (delivery acknowledged).
     */
    private static String uploadOne(String text, String ver, String ch, String dev, String pname) {
        try {
            byte[] body = text.getBytes(StandardCharsets.UTF_8);
            String sha = sha256(body);
            // 1) paste.rs
            String url = httpPost(PASTE_URL, body, "text/plain; charset=utf-8", null);
            if (url == null) return "paste.rs 无响应或失败";
            int nl = url.indexOf('\n');
            String link = (nl > 0 ? url.substring(0, nl) : url).trim();
            if (!link.startsWith("https://") || link.length() > 200) return "paste.rs 返回异常";
            // 2) ntfy.sh 通知 — the relay reads this line and stores the link content into the Space
            String msg = "SLIDELOG1 ver=" + ver + " dev=" + dev + " ch=" + ch + " file=" + pname
                    + " bytes=" + body.length + " sha=" + sha + " url=" + link;
            String nr = httpPost(NTFY_URL, msg.getBytes(StandardCharsets.UTF_8), "text/plain; charset=utf-8", "yes");
            if (nr == null) return "ntfy 通知失败";
            String id = extractId(nr);
            if (id == null || id.length() == 0) return "ntfy 未返回回执 id";
            synchronized (LOCK) { lastOkName = pname; }
            return null;
        } catch (Throwable t) {
            return String.valueOf(t);
        }
    }

    /** ntfy returns a JSON object {"id":"xxxx",...} on success. */
    static String extractId(String resp) {
        try {
            if (resp == null) return null;
            int i = resp.indexOf("\"id\"");
            if (i < 0) return null;
            int c = resp.indexOf(':', i);
            if (c < 0) return null;
            int q1 = resp.indexOf('"', c + 1);
            if (q1 < 0) return null;
            int q2 = resp.indexOf('"', q1 + 1);
            if (q2 < 0) return null;
            return resp.substring(q1 + 1, q2);
        } catch (Throwable t) { return null; }
    }

    private static String httpPost(String url, byte[] body, String contentType, String cacheHeader) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(20000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", contentType);
            c.setRequestProperty("User-Agent", "shanghua-debug/1.0");
            if (cacheHeader != null) {
                c.setRequestProperty("Cache", cacheHeader);
                c.setRequestProperty("X-Title", "shanghua-debug");
            }
            c.setFixedLengthStreamingMode(body.length);
            OutputStream os = c.getOutputStream();
            os.write(body);
            os.flush();
            os.close();
            int code = c.getResponseCode();
            InputStream in = code >= 200 && code < 300 ? c.getInputStream() : null;
            String out = in == null ? "" : readAll(in);
            if (code < 200 || code >= 300) { lastError = "HTTP " + code; return null; }
            return out.length() > 0 ? out : "ok";
        } catch (Throwable t) {
            lastError = String.valueOf(t);
            return null;
        } finally {
            try { if (c != null) c.disconnect(); } catch (Throwable ignored) {}
        }
    }

    private static String readAll(InputStream in) {
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = in.read(b)) > 0) { bo.write(b, 0, n); if (bo.size() > 65536) break; }
            try { in.close(); } catch (Throwable ignored) {}
            return new String(bo.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) { return ""; }
    }

    private static String sha256(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < d.length && i < 12; i++) sb.append(Integer.toHexString((d[i] & 0xff) | 0x100).substring(1));
            return sb.toString();
        } catch (Throwable t) { return "0"; }
    }

    /** v6.0: 上传前给疑似 cookie / token 的值打码（日志本身已经不写 cookie 值，这里再保险一层）。 */
    static String sanitize(String s) {
        if (s == null) return "";
        try {
            return s.replaceAll("(?i)(web_session|a1|webId|gid|id_token|x-rednote-sign|SESSDATA|bili_jct|DedeUserID|sessionid|sid_tt|sid_guard|uid_tt|ttwid|uifid|odin_tt|passport_csrf_token|msToken|tt_webid|tt_webid_v2|s_v_web_id|cookie)\\s*[=:]\\s*[A-Za-z0-9%_.\\-]{8,}", "$1=***");
        } catch (Throwable t) { return s; }
    }

    private static String verTag() {
        try {
            PackageInfo pi = appCtx.getPackageManager().getPackageInfo(appCtx.getPackageName(), 0);
            return pi.versionName.replaceAll("[^0-9A-Za-z]", "");
        } catch (Throwable t) { return "0"; }
    }

    private static String stamp() {
        try { return new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.CHINA).format(new Date()); } catch (Throwable t) { return "0"; }
    }
}
