package com.sanhe.sv.data;

import android.content.Context;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.ConcurrentHashMap;

/**
 * v2.5: tiny loopback HTTP server that streams a clip out of the prefetch cache while the
 * prefetcher is still writing it to disk.
 *
 * The player opens http://127.0.0.1:<port>/s/<dir>/<name> instead of the CDN url as soon as
 * a few hundred KB of the next clip are on disk, so the same download feeds both playback and
 * the prefetch file (no second download from the network, first frame arrives much earlier).
 *
 * Only listens on 127.0.0.1 and only serves files inside the app's own cache dir.
 */
public final class LocalStream {
    private static ServerSocket server;
    private static int port = 0;
    private static File cacheRoot;

    private static final ConcurrentHashMap<String, Long> totals = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Boolean> done = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Boolean> failed = new ConcurrentHashMap<>();
    private static final Boolean T = Boolean.TRUE;

    private LocalStream() {}

    /** Starts the loopback server once per process (cheap, silently gives up on failure). */
    public static synchronized void init(Context ctx) {
        try { cacheRoot = ctx.getApplicationContext().getCacheDir(); } catch (Throwable ignored) {}
        if (server != null || cacheRoot == null) return;
        try {
            ServerSocket ss = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
            server = ss;
            port = ss.getLocalPort();
            Thread t = new Thread(new Runnable() { @Override public void run() { acceptLoop(ss); } }, "local-stream");
            t.setDaemon(true);
            t.start();
        } catch (Throwable e) {
            server = null; port = 0;
        }
    }

    /** True when the loopback server is up (so local stream urls can be handed to the player). */
    public static boolean ready() { return server != null && port > 0 && cacheRoot != null; }

    static String key(File dir, String name) { return dir.getName() + "/" + name; }

    /** The loopback url for a prefetch file (still downloading or complete), or null. */
    public static String urlFor(File dir, String name) {
        if (!ready()) return null;
        return "http://127.0.0.1:" + port + "/s/" + dir.getName() + "/" + name;
    }

    static void total(File dir, String name, long len) {
        String k = key(dir, name);
        if (len > 0) totals.put(k, len);
        failed.remove(k);   // 新一轮下载/续传开始，清除上一轮临时失败标记
    }

    /** v17.6: 这条的 Content-Length（未知返回 null）。 */
    public static Long totalOf(File dir, String name) {
        try { return totals.get(key(dir, name)); } catch (Throwable t) { return null; }
    }

    /** v17.6: 这条是否已经整段下完。 */
    public static boolean isDone(File dir, String name) {
        try { return done.containsKey(key(dir, name)); } catch (Throwable t) { return false; }
    }

    static void markDone(File dir, String name) {
        String k = key(dir, name);
        done.put(k, T);
        failed.remove(k);
    }

    static void markFailed(File dir, String name) {
        String k = key(dir, name);
        failed.put(k, T);
        totals.remove(k);
        done.remove(k);
    }

    static void forget(File dir, String name) {
        String k = key(dir, name);
        totals.remove(k); failed.remove(k); done.remove(k);
    }

    private static void acceptLoop(ServerSocket ss) {
        while (true) {
            try {
                final Socket s = ss.accept();
                Thread t = new Thread(new Runnable() { @Override public void run() { handle(s); } }, "local-stream-conn");
                t.setDaemon(true);
                t.start();
            } catch (Throwable e) {
                if (ss.isClosed()) return;
            }
        }
    }

    private static void handle(Socket s) {
        try {
            s.setSoTimeout(15000);
            java.io.InputStream in = s.getInputStream();
            // read the request head
            StringBuilder sb = new StringBuilder();
            int b, n = 0;
            while ((b = in.read()) >= 0 && n++ < 8192) {
                sb.append((char) b);
                if (sb.length() >= 4 && sb.charAt(sb.length() - 4) == '\r' && sb.charAt(sb.length() - 3) == '\n'
                        && sb.charAt(sb.length() - 2) == '\r' && sb.charAt(sb.length() - 1) == '\n') break;
            }
            String head = sb.toString();
            String[] lines = head.split("\r\n");
            if (lines.length == 0) { s.close(); return; }
            String[] req = lines[0].split(" ");
            if (req.length < 2 || !"GET".equals(req[0])) { sendStatus(s, "400 Bad Request"); return; }
            String path = req[1];
            String rangeHdr = null;
            for (int i = 1; i < lines.length; i++) {
                int c = lines[i].indexOf(':');
                if (c > 0 && lines[i].substring(0, c).trim().equalsIgnoreCase("Range")) rangeHdr = lines[i].substring(c + 1).trim();
            }
            if (!path.startsWith("/s/")) { sendStatus(s, "404 Not Found"); return; }
            String key = path.substring(3);
            int cut = key.indexOf('?');
            if (cut >= 0) key = key.substring(0, cut);
            int slash = key.indexOf('/');
            if (slash <= 0 || slash >= key.length() - 1 || key.contains("..")) { sendStatus(s, "404 Not Found"); return; }
            String dirName = key.substring(0, slash), name = key.substring(slash + 1);
            File dir = new File(cacheRoot, dirName);
            File doneFile = new File(dir, name);
            File partFile = new File(dir, name + ".part");

            // wait until there is something to send (or the fetch has clearly failed)
            File file = null;
            long waitStart = System.currentTimeMillis();
            while (true) {
                if (doneFile.exists() && doneFile.length() > 0) { file = doneFile; break; }
                if (partFile.exists() && partFile.length() > 0) { file = partFile; break; }
                if (failed.containsKey(key)) { sendStatus(s, "404 Not Found"); return; }
                if (System.currentTimeMillis() - waitStart > 6000) { sendStatus(s, "503 Service Unavailable"); return; }
                try { Thread.sleep(15); } catch (InterruptedException e) { s.close(); return; }
            }
            Long tl = totals.get(key);
            long total = tl == null ? -1 : tl;
            if (file == doneFile) total = doneFile.length();

            long start = 0, end = -1;
            boolean rangeReq = false;
            if (rangeHdr != null && rangeHdr.startsWith("bytes=")) {
                String r = rangeHdr.substring(6);
                int dash = r.indexOf('-');
                if (dash >= 0) {
                    try {
                        String a = r.substring(0, dash).trim(), z = r.substring(dash + 1).trim();
                        if (!a.isEmpty()) start = Long.parseLong(a);
                        if (!z.isEmpty()) { long e2 = Long.parseLong(z); if (e2 >= start) end = e2; }
                        rangeReq = !a.isEmpty() || end >= 0;
                    } catch (NumberFormatException ignored) { rangeReq = false; start = 0; end = -1; }
                }
            }
            if (total > 0 && start >= total) {
                OutputStream o = s.getOutputStream();
                String msg = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */" + total + "\r\nConnection: close\r\n\r\n";
                o.write(msg.getBytes("US-ASCII")); o.flush(); s.close(); return;
            }
            // v17.6: 预取只下了头部（>48MB 的大文件只下 8MB）就收工时，文件不会再增长；
            // 播放器拖动进度条会请求 8MB 之后的位置 —— 这里必须立刻返回 416，
            // 否则循环一直等数据（原来会卡到 15s 超时），表现为「卡住 + 拖动无效」。
            long realLen = file.length();
            long knownTotal = total > 0 ? total : 0;
            if (knownTotal > 0 && realLen < knownTotal && start >= realLen
                    && (done.containsKey(key) || doneFile.exists())) {
                OutputStream o = s.getOutputStream();
                String msg = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */" + realLen + "\r\nConnection: close\r\n\r\n";
                o.write(msg.getBytes("US-ASCII")); o.flush(); s.close(); return;
            }
            if (rangeReq && total > 0) {
                if (end < 0 || end >= total) end = total - 1;
            } else if (rangeReq && total <= 0) {
                rangeReq = false; start = 0; end = -1;       // unknown length: plain 200 from the top
            }
            OutputStream out = new BufferedOutputStream(s.getOutputStream(), 64 * 1024);
            StringBuilder h = new StringBuilder();
            if (rangeReq) {
                h.append("HTTP/1.1 206 Partial Content\r\n");
                // v17.6: 原来 end<0 时写成 Long.MAX_VALUE（9223372036854775807），
                // 不是合法 HTTP 范围，部分播放器（MediaPlayer）解析直接失败 -> 首帧永远不出来。
                // 长度未知就按通配写，并且不带 Content-Length（连接关闭即结束）。
                long rangeEnd = (end >= 0) ? end : (total > 0 ? total - 1 : -1);
                h.append("Content-Range: bytes ").append(start).append('-').append(rangeEnd >= 0 ? String.valueOf(rangeEnd) : "*")
                        .append('/').append(total > 0 ? String.valueOf(total) : "*").append("\r\n");
                if (total > 0 && rangeEnd >= 0) h.append("Content-Length: ").append(rangeEnd - start + 1).append("\r\n");
            } else {
                h.append("HTTP/1.1 200 OK\r\n");
                if (total > 0) h.append("Content-Length: ").append(total - start).append("\r\n");
            }
            h.append("Content-Type: video/mp4\r\n");
            h.append("Accept-Ranges: bytes\r\n");
            h.append("Connection: close\r\n\r\n");
            out.write(h.toString().getBytes("US-ASCII"));
            out.flush();

            long pos = start;
            long lastProgress = System.currentTimeMillis(), lastLen = -1;
            RandomAccessFile raf = new RandomAccessFile(file, "r");
            try {
                byte[] buf = new byte[64 * 1024];
                while (true) {
                    long cur = file.length();
                    long limit = end >= 0 ? end + 1 : Long.MAX_VALUE;
                    if (pos < cur && pos < limit) {
                        int want = (int) Math.min(buf.length, Math.min(cur - pos, limit - pos));
                        raf.seek(pos);
                        int r = raf.read(buf, 0, want);
                        if (r <= 0) break;
                        out.write(buf, 0, r);
                        out.flush();
                        pos += r;
                        lastProgress = System.currentTimeMillis();
                        continue;
                    }
                    // caught up with the writer
                    boolean complete = done.containsKey(key) || doneFile.exists();
                    if (complete) {
                        if (file == partFile) {
                            // the rename happened while we were streaming the .part file
                            if (doneFile.exists() && doneFile.length() > 0) { raf.close(); raf = new RandomAccessFile(doneFile, "r"); file = doneFile; continue; }
                        }
                        if (pos >= cur) break;                // served everything
                    }
                    if (failed.containsKey(key)) break;
                    if (cur != lastLen) { lastLen = cur; lastProgress = System.currentTimeMillis(); }
                    if (System.currentTimeMillis() - lastProgress > 15000) break;   // writer stalled: let the player fail over
                    try { Thread.sleep(20); } catch (InterruptedException e) { break; }
                }
            } finally {
                try { raf.close(); } catch (Throwable ignored) {}
            }
            try { out.flush(); } catch (Throwable ignored) {}
        } catch (Throwable ignored) {
        } finally {
            try { s.close(); } catch (Throwable ignored) {}
        }
    }

    private static void sendStatus(Socket s, String status) {
        try {
            OutputStream o = s.getOutputStream();
            o.write(("HTTP/1.1 " + status + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").getBytes("US-ASCII"));
            o.flush();
        } catch (Throwable ignored) {}
        try { s.close(); } catch (Throwable ignored) {}
    }
}
