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
import java.util.LinkedHashMap;
import java.util.Locale;

/**
 * v6.0: 设置页「调试日志」开关打开后，debug_* 日志自动中继上传（异步、失败重试、不阻塞播放）。
 *
 * 为什么是「中继」：App 没有 Today 账号令牌，不能直接写 Today Space。所以走两步：
 *   1) 把一段日志文本 POST 到 paste.rs，拿回一个一次性链接；
 *   2) 往 ntfy.sh 的固定私有信道发一条很小的通知（文件名 / 大小 / sha256 / 链接）。
 * 助手侧的定时任务读到通知后，把链接内容抓取并存进 Today 私有 Space（上滑调试日志），助手就能直接取。
 *
 * 限制：每次最多 280KB 文本、同一信道内存里最多攒 700KB（多了丢最旧的）；只传纯文本；
 * 上传前会先把疑似 cookie / token 片段打码；开关关闭时不会记录也不会发起任何网络请求。
 */
public final class LogUploader {
    private LogUploader() {}

    public static final String PASTE_URL = "https://paste.rs/";
    public static final String TOPIC = "slide_dbg_k7m2q9x4v1p8";
    public static final String NTFY_URL = "https://ntfy.sh/" + TOPIC;

    private static final String PREF = Diag.DBG_PREF;
    private static final int MAX_CHUNK = 280000;
    private static final int MAX_PENDING = 700000;
    private static final int BIG_BATCH = 8000;
    private static final long QUIET_MS = 5000L;
    private static final long RETRY_BASE_MS = 8000L;
    private static final long RETRY_MAX_MS = 120000L;

    private static final class Chan {
        final StringBuilder buf = new StringBuilder();
        long lastNoteAt = 0L;
        long nextTryAt = 0L;
    }

    private static final Object LOCK = new Object();
    private static final LinkedHashMap<String, Chan> CH = new LinkedHashMap<String, Chan>();
    private static Context appCtx;
    private static volatile boolean enabled = false;
    private static Thread worker;
    private static volatile long lastOkAt = 0L;
    private static volatile String lastOkName = "";
    private static volatile String lastError = "";
    private static volatile int failCount = 0;

    /** Turns the uploader on (called from Diag.setDebugEnabled when the user flips the switch on). */
    public static void onEnabled(Context ctx) {
        if (ctx != null) appCtx = ctx.getApplicationContext();
        synchronized (LOCK) {
            if (enabled) return;
            enabled = true;
            CH.clear();
            failCount = 0;
            try {
                SharedPreferences sp = appCtx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
                lastOkAt = sp.getLong("upload_last_ok", 0L);
                lastOkName = sp.getString("upload_last_name", "");
            } catch (Throwable ignored) {}
            startWorker();
        }
    }

    /** Turns the uploader off and drops anything not yet sent. */
    public static void onDisabled() {
        synchronized (LOCK) {
            enabled = false;
            CH.clear();
            failCount = 0;
            LOCK.notifyAll();
        }
    }

    public static long lastOkAt() { return lastOkAt; }
    public static String lastOkName() { return lastOkName == null ? "" : lastOkName; }
    public static String lastError() { return lastError == null ? "" : lastError; }

    /** One debug line for the upload buffer. Cheap; never blocks or throws. */
    public static void note(String channel, String line) {
        if (!enabled || line == null || line.isEmpty()) return;
        synchronized (LOCK) {
            if (!enabled) return;
            Chan c = CH.get(channel);
            if (c == null) { c = new Chan(); CH.put(channel, c); }
            c.buf.append(line);
            c.lastNoteAt = System.currentTimeMillis();
            if (c.buf.length() > MAX_PENDING) c.buf.delete(0, c.buf.length() - (MAX_PENDING * 2 / 3));
        }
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
                boolean didAny = false;
                // snapshot the channels
                ArrayList<String> names = new ArrayList<String>();
                synchronized (LOCK) { names.addAll(CH.keySet()); }
                for (int i = 0; i < names.size(); i++) {
                    if (!enabled) break;
                    String ch = names.get(i);
                    String text = null;
                    long seqAt = 0L;
                    synchronized (LOCK) {
                        Chan c = CH.get(ch);
                        if (c == null || c.buf.length() == 0) continue;
                        long now = System.currentTimeMillis();
                        boolean due = c.buf.length() >= BIG_BATCH || (now - c.lastNoteAt >= QUIET_MS);
                        if (!due || now < c.nextTryAt) continue;
                        int n = Math.min(c.buf.length(), MAX_CHUNK);
                        if (n < c.buf.length()) {
                            int nl = c.buf.lastIndexOf("\n", n - 1);
                            if (nl > n / 2) n = nl + 1;
                        }
                        text = c.buf.substring(0, n);
                        c.buf.delete(0, n);
                        seqAt = com.sanhe.sv.diag.Diag.debugLineSeq(ch);
                    }
                    if (text == null || text.length() == 0) continue;
                    didAny = true;
                    String err = upload(ch, text);
                    if (err == null) {
                        // v6.1: upload confirmed -> delete the local debug_* file for this channel (only when nothing newer is pending)
                        try { com.sanhe.sv.diag.Diag.afterDebugUploaded(ch, seqAt); } catch (Throwable ignored) {}
                    }
                    synchronized (LOCK) {
                        Chan c = CH.get(ch);
                        if (c != null) {
                            if (err == null) {
                                c.nextTryAt = 0L;
                                failCount = 0;
                                lastError = "";
                                lastOkAt = System.currentTimeMillis();
                                saveOk(lastOkAt, lastOkName);
                            } else {
                                failCount++;
                                lastError = err;
                                // v6.1: 上传失败不再完全静默 —— 写进普通 sherror 日志（不含 cookie/token），方便排查「日志空间没数据」
                                if (failCount == 1 || failCount == 3 || failCount == 6) {
                                    try { com.sanhe.sv.diag.Diag.log("LogUploader", "upload failed ch=" + ch + " attempts=" + failCount + " err=" + err); } catch (Throwable ignored) {}
                                }
                                long back = RETRY_BASE_MS << Math.min(failCount - 1, 4);
                                if (back > RETRY_MAX_MS) back = RETRY_MAX_MS;
                                c.nextTryAt = System.currentTimeMillis() + back;
                                // 放回去等下次重试（总量仍受 MAX_PENDING 限制）
                                c.buf.insert(0, text);
                                if (c.buf.length() > MAX_PENDING) c.buf.delete(c.buf.length() - MAX_PENDING, c.buf.length());
                            }
                        }
                    }
                }
                Thread.sleep(didAny ? 200L : 700L);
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

    /** Returns null on success, otherwise a short reason. Blocking (runs on the upload thread only). */
    private static String upload(String channel, String raw) {
        try {
            String text = sanitize(raw);
            byte[] body = text.getBytes(StandardCharsets.UTF_8);
            String sha = sha256(body);
            String ver = verTag();
            String name = "debug_" + channel + "_v" + ver + "_" + stamp() + ".txt";
            // 1) paste.rs
            String url = httpPost(PASTE_URL, body, "text/plain; charset=utf-8", null);
            if (url == null) return "paste.rs 无响应";
            int nl = url.indexOf('\n');
            String link = (nl > 0 ? url.substring(0, nl) : url).trim();
            if (!link.startsWith("https://") || link.length() > 200) return "paste.rs 返回异常";
            // 2) ntfy.sh 通知
            String dev = (Build.MANUFACTURER + "-" + Build.MODEL).replace(' ', '_').replace('\n', '_');
            String msg = "SLIDELOG1 ver=" + ver + " dev=" + dev + " ch=" + channel + " file=" + name
                    + " bytes=" + body.length + " sha=" + sha + " url=" + link;
            String nr = httpPost(NTFY_URL, msg.getBytes(StandardCharsets.UTF_8), "text/plain; charset=utf-8", "yes");
            if (nr == null) return "ntfy 通知失败";
            synchronized (LOCK) { lastOkName = name; }
            return null;
        } catch (Throwable t) {
            return String.valueOf(t);
        }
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
            if (code < 200 || code >= 300) return null;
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
