package com.sanhe.sv.data;

import android.content.Context;

import com.sanhe.sv.model.Item;
import com.sanhe.sv.net.DouyinApi;
import com.sanhe.sv.net.KsApi;
import com.sanhe.sv.net.MediaUrls;
import com.sanhe.sv.net.UrlRefresh;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

/**
 * Prefetch cache for one feed (v2.2).
 *
 * While a clip is on screen the next one (and, once that is done, the one after it) is
 * downloaded in the background into cacheDir/vpf_<platform>/<platform>_<id>.mp4, so swiping
 * up opens it from disk instead of the network.
 *
 * Housekeeping: only the current clip and the next two in line may stay on disk. As soon as
 * the viewer swipes on, every file that is no longer current / next / next-next is deleted.
 * Leaving the tab stops the downloads and drops the prefetched files (the one being played is
 * kept until the page goes away). The total size is capped too.
 */
public final class Prefetcher {
    public static final int AHEAD = 4;                                   // Wi-Fi 窗口收窄到 4 条，避免 8 条一起下成大量半截文件
    public static final int WORKERS = 3;                                 // 最多 3 路预取，让紧邻下一条更快完整落地
    /** 移动网络只预取 2 条，Wi-Fi 预取 4 条。 */
    public static int aheadNow() { return com.sanhe.sv.net.NetState.mobile() ? 2 : AHEAD; }
    private static final long MAX_CACHE_BYTES = 160L * 1024 * 1024;      // hard cap for one page's cache dir
    // v9.0: 单条超过 48MB 不整段预取（日志实测有 162MB/40s、40MB/25s 的预取，长时间抢带宽拖慢当前播放）；
    // 这类大文件直接远程播，预取带宽留给后面正常大小的条目。
    private static final long MAX_PREFETCH_BYTES = 48L * 1024 * 1024;

    private final Context app;
    private final String platform;
    private final File dir;
    private final Object lock = new Object();

    private final HashSet<String> allowed = new HashSet<>();   // file names that may stay on disk
    private final HashSet<String> inflight = new HashSet<>();   // v8.2: 正在下载中的文件名
    private boolean live = false;                               // v8.2: 直播/非点播窗口（不预取当前条）
    private final HashSet<String> failed = new HashSet<>();    // 正在冷却的失败项；20 秒后可重试，不永久拉黑
    private final java.util.HashMap<String, Long> failedAt = new java.util.HashMap<>();
    private final ArrayList<Item> queue = new ArrayList<>();   // clips waiting to be downloaded (nearest first)
    private final ArrayList<Thread> workers = new ArrayList<>();   // v8.0: 多个并行下载线程
    private int gen = 0;
    private boolean stopped = false;
    private final boolean disabled;

    public Prefetcher(Context ctx, String platform) { this(ctx, platform, ""); }

    /** v2.5: optional namespace keeps an extra page (author profile) from sharing files with the main tab. */
    public Prefetcher(Context ctx, String platform, String namespace) {
        this.app = ctx.getApplicationContext();
        this.platform = platform;
        // v6.2: 微博（部分只有 m3u8）/ X（最高码率可到几十 MB，且常是 HLS）不整段预取缓存，直接带请求头在线播
        this.disabled = "bv".equals(platform) || "wb".equals(platform) || "x".equals(platform) || "tx".equals(platform) || "xg4k".equals(platform);   // v16.9: 腾讯视频单条几十~几百 MB，不整段预取   // v2.6: B站 clips are 60–250 MB mp4s -> play straight from the CDN, do not cache them
        String ns = namespace == null ? "" : namespace.trim();
        this.dir = new File(app.getCacheDir(), "vpf_" + platform + (ns.isEmpty() ? "" : "_" + ns));
        // v5.1: LocalStream.init 只在第一次真正要预取时才做（见 loop()）：它要 bind 一个本地 ServerSocket，
        // 以前在构造时（主线程、每个 tab 一次）就跑，会拖慢冷启动建页。
        // v4.0: the leftover-file wipe moved off the constructor (it runs on the UI thread while the feed starts);
        // the worker thread does it once before its first download.
        needWipe = true;
    }
    private boolean needWipe = false;
    private boolean needTrim = false;

    private static String fileName(Item it) {
        String id = it.id == null ? "" : it.id;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < id.length() && sb.length() < 40; i++) {
            char c = id.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-';
            sb.append(ok ? c : '_');
        }
        if (sb.length() == 0) sb.append(Integer.toHexString(it.key().hashCode()));
        return it.platform + "_" + sb + ".mp4";
    }

    private java.util.Map<String, String> coverHeaders() {
        if ("dy".equals(platform)) return com.sanhe.sv.net.Http.map("User-Agent", DouyinApi.UA, "Referer", "https://www.douyin.com/");
        if ("ks".equals(platform)) return com.sanhe.sv.net.Http.map("User-Agent", KsApi.UA);
        if ("bv".equals(platform)) return com.sanhe.sv.net.Http.map("User-Agent", com.sanhe.sv.net.BiliApi.UA, "Referer", com.sanhe.sv.net.BiliApi.REFERER);
        if ("wb".equals(platform)) return com.sanhe.sv.net.Http.map("User-Agent", com.sanhe.sv.net.WeiboApi.UA, "Referer", com.sanhe.sv.net.WeiboApi.REFERER);
        if ("x".equals(platform)) return com.sanhe.sv.net.Http.map("User-Agent", com.sanhe.sv.net.XApi.UA, "Referer", com.sanhe.sv.net.XApi.REFERER);
        if ("tx".equals(platform)) return com.sanhe.sv.net.Http.map("User-Agent", com.sanhe.sv.net.TxApi.UA, "Referer", com.sanhe.sv.net.TxApi.REFERER);
        return null;
    }

    /** The finished cache file for this clip, or null when it is not (fully) cached. */
    public File completed(Item it) {
        if (it == null) return null;
        File f = new File(dir, fileName(it));
        return f.exists() && f.length() > 0 ? f : null;
    }

    /** v2.5: minimum bytes on disk before the partial file is worth starting playback from. */
    public static final long MIN_PARTIAL = 160L * 1024;

    /**
     * v2.5: loopback url streaming this clip out of the file the prefetcher is still downloading,
     * or null when too little is on disk / the loopback server is not available.
     */
    public String streamUrl(Item it) {
        if (it == null) return null;
        if (!LocalStream.ready()) { try { LocalStream.init(app); } catch (Throwable ignored) {} }
        if (!LocalStream.ready()) return null;
        String n = fileName(it);
        synchronized (lock) {
            if (failed.contains(n)) return null;
            File part = new File(dir, n + ".part");
            if (!part.exists() || part.length() < MIN_PARTIAL) return null;
            // 有半截本地文件就先走本地回环起播；当前条不在下时由 setWindow 重新排到队首继续补数据，
            // 不再因为超过 8MB 就把已有本地数据丢掉去冷启动远程直连。
            return LocalStream.urlFor(dir, n);
        }
    }

    /** 头部已够 / 已完整下载的任务不再重复排队；半截且小于总量的允许续传。调用方须持有 lock。 */
    private boolean satisfiedLocked(String n) {
        if (new File(dir, n).exists()) return true;
        File pf = new File(dir, n + ".part");
        if (!pf.exists()) return false;
        Long tl = LocalStream.totalOf(dir, n);
        return tl != null && tl > MAX_PREFETCH_BYTES && pf.length() >= 8L * 1024 * 1024 && !n.equals(priorityPart);
    }
    private String priorityPart = null;   // 正在用本地半截文件起播的当前条：允许突破 8MB 头部继续往下下

    /** v3.5: the clip has a fresh link now — let the worker try it again. */
    public void allowRetry(Item it) {
        if (it == null) return;
        synchronized (lock) { String n = fileName(it); failed.remove(n); failedAt.remove(n); }
    }

    /** Drops a cache file the player could not read, and remembers not to prefetch it again. */
    public void invalidate(Item it) {
        if (it == null) return;
        String n = fileName(it);
        synchronized (lock) {
            failed.add(n);
            LocalStream.markFailed(dir, n);
            File f = new File(dir, n);
            if (f.exists()) f.delete();
        }
    }

    /**
     * Called whenever the current clip changes or the queue behind it grows.
     * Keeps only current + next two files on disk and queues the missing ones for download.
     */
    public void setWindow(Item current, List<Item> ahead) {
        setWindow(null, current, ahead);
    }

    /**
     * v4.7: same window, plus the clip just before the current one — its file stays on disk so swiping
     * back re-opens it from the local file instead of the CDN again. Covers of the upcoming clips are
     * handed to the image loader right away (tiny files, done first), so the incoming clip can show its
     * cover immediately instead of a black screen.
     */
    public void setWindow(Item prev, Item current, List<Item> ahead) {
        if (disabled) return;
        if (ahead != null) {
            for (int i = 0; i < ahead.size(); i++) {
                Item a = ahead.get(i);
                if (a == null) continue;
                if (a.coverUrl != null && !a.coverUrl.isEmpty()) {
                    try { com.sanhe.sv.ui.ImageLoader.prefetch(a.coverUrl, coverHeaders()); } catch (Throwable ignored) {}
                }
                if (i == 0 && a.avatarUrl != null && !a.avatarUrl.isEmpty()) {
                    try { com.sanhe.sv.ui.ImageLoader.prefetch(a.avatarUrl, coverHeaders()); } catch (Throwable ignored) {}
                }
            }
        }
        synchronized (lock) {
            stopped = false;
            long nowFail = android.os.SystemClock.uptimeMillis();
            for (java.util.Iterator<java.util.Map.Entry<String, Long>> it = failedAt.entrySet().iterator(); it.hasNext(); ) {
                java.util.Map.Entry<String, Long> e = it.next();
                if (nowFail - e.getValue() >= 20000L) { failed.remove(e.getKey()); it.remove(); }
            }
            HashSet<String> keep = new HashSet<>();
            if (prev != null) { try { keep.add(fileName(prev)); } catch (Throwable ignored) {} }
            if (current != null) keep.add(fileName(current));
            queue.clear();
            priorityPart = null;
            if (ahead != null) {
                for (Item it : ahead) {
                    if (it == null || it.playUrl == null || it.playUrl.isEmpty()) continue;
                    String n = fileName(it);
                    if (!keep.add(n)) continue;
                    // 不再把 >=8MB 的半截文件一律挡在队列外；普通文件下了一半可以续传补完。
                    if (!satisfiedLocked(n) && !failed.contains(n) && !inflight.contains(n)
                            && queue.size() < aheadNow()) queue.add(it);
                }
            }
            allowed.clear();
            allowed.addAll(keep);
            // 当前这条正在用本地半截文件边下边播 -> 排到队首最高优先级，优先补数据避免播到边缘卡住
            if (current != null && !live) {
                try {
                    String cn = fileName(current);
                    File cp = new File(dir, cn + ".part");
                    if (!new File(dir, cn).exists() && cp.exists() && cp.length() > 0) {
                        priorityPart = cn;
                        if (!failed.contains(cn) && !inflight.contains(cn)) {
                            for (int k = queue.size() - 1; k >= 0; k--) { if (fileName(queue.get(k)).equals(cn)) queue.remove(k); }
                            queue.add(0, current);
                        }
                    }
                } catch (Throwable ignored) {}
            }
            // v4.0: deleting what the viewer already swiped past is done by the worker thread (it was disk I/O on the UI thread)
            needTrim = true;
            ensureWorkerLocked();
            lock.notifyAll();
        }
    }

    /** Tab hidden / left: stop downloading and drop the prefetched files, keeping only the one being played. */
    public void stop(Item keep) {
        synchronized (lock) {
            stopped = true;
            gen++;
            workers.clear();
            queue.clear();
            inflight.clear();
            allowed.clear();
            if (keep != null) allowed.add(fileName(keep));
            File[] fs = dir.listFiles();
            if (fs != null) {
                for (File f : fs) {
                    String n = f.getName();
                    String base = n.endsWith(".part") ? n.substring(0, n.length() - 5) : n;
                    if (!allowed.contains(base)) { f.delete(); LocalStream.forget(dir, base); }
                }
            }
            lock.notifyAll();
        }
    }

    /** Page destroyed: drop everything. */
    public void clearAll() {
        synchronized (lock) {
            stopped = true;
            gen++;
            workers.clear();
            queue.clear();
            inflight.clear();
            allowed.clear();
            failed.clear();
            failedAt.clear();
            File[] fs = dir.listFiles();
            if (fs != null) for (File f : fs) f.delete();
            lock.notifyAll();
        }
    }

    // ---------------- worker ----------------

    private void ensureWorkerLocked() {
        if (stopped || (queue.isEmpty() && !needTrim && !needWipe)) return;
        for (int i = workers.size() - 1; i >= 0; i--) {
            Thread t = workers.get(i);
            if (t == null || !t.isAlive()) workers.remove(i);
        }
        int want = Math.min(WORKERS, Math.max(1, queue.size()));
        while (workers.size() < want) {
            final int myGen = gen;
            Thread t = new Thread(new Runnable() { @Override public void run() { loop(myGen); } }, "pf-" + platform + "-" + workers.size());
            t.setDaemon(true);
            workers.add(t);
            t.start();
        }
    }

    private boolean stillWanted(String name, int myGen) {
        synchronized (lock) { return myGen == gen && !stopped && allowed.contains(name); }
    }

    private void loop(int myGen) {
        if (!disabled) { try { LocalStream.init(app); } catch (Throwable ignored) {} }   // v5.1: 后台线程里再起本地回环服务
        while (true) {
            while (com.sanhe.sv.SvApp.IN_BACKGROUND) { try { Thread.sleep(500); } catch (InterruptedException e) { return; } }
            Item task;
            synchronized (lock) {
                if (needTrim || needWipe) {
                    needWipe = false; needTrim = false;
                    File[] fs = dir.listFiles();
                    if (fs != null) {
                        for (File f : fs) {
                            String n = f.getName();
                            String base = n.endsWith(".part") ? n.substring(0, n.length() - 5) : n;
                            if (!allowed.contains(base)) { f.delete(); LocalStream.forget(dir, base); }
                        }
                    }
                }
                if (myGen != gen || stopped) { workers.remove(Thread.currentThread()); return; }
                while (queue.isEmpty()) {
                    if (myGen != gen || stopped) { workers.remove(Thread.currentThread()); return; }
                    try { lock.wait(4000); } catch (InterruptedException e) { workers.remove(Thread.currentThread()); return; }
                    if (myGen != gen || stopped) { workers.remove(Thread.currentThread()); return; }
                    if (queue.isEmpty()) {             // idle for a while: retire, setWindow() starts fresh workers
                        workers.remove(Thread.currentThread());
                        return;
                    }
                }
                task = queue.remove(0);
                String n = fileName(task);
                if (!allowed.contains(n) || failed.contains(n) || satisfiedLocked(n)) continue;
                inflight.add(n);
            }
            boolean ok = fetch(task, myGen);
            if (com.sanhe.sv.SvApp.IN_BACKGROUND) { synchronized (lock) { inflight.remove(fileName(task)); } continue; }
            synchronized (lock) {
                String fn = fileName(task);
                inflight.remove(fn);
                if (!ok) { failed.add(fn); failedAt.put(fn, android.os.SystemClock.uptimeMillis()); }
                else { failed.remove(fn); failedAt.remove(fn); }
            }
        }
    }

    private static long rangeStart(String contentRange) {
        try {
            if (contentRange == null || !contentRange.startsWith("bytes ")) return -1;
            int dash = contentRange.indexOf('-');
            return Long.parseLong(contentRange.substring(6, dash).trim());
        } catch (Throwable t) { return -1; }
    }

    private static long rangeTotal(String contentRange, long fallback) {
        try {
            if (contentRange != null) {
                int slash = contentRange.lastIndexOf('/');
                if (slash >= 0 && slash + 1 < contentRange.length()) {
                    String s = contentRange.substring(slash + 1).trim();
                    if (!"*".equals(s)) return Long.parseLong(s);
                }
            }
        } catch (Throwable ignored) {}
        return fallback;
    }

    private boolean fetch(Item it, int myGen) {
        final long tStart = android.os.SystemClock.uptimeMillis();
        final String name = fileName(it);
        final File part = new File(dir, name + ".part");
        final File out = new File(dir, name);
        if ("bv".equals(it.platform) && fetchBiliDash(it, name, out, part, myGen, tStart)) return true;
        if (MediaUrls.isStale(it)) {
            if (!UrlRefresh.fresh(it)) return false;
            synchronized (lock) { MediaUrls.clearDirect(it); }
        }
        List<String> urls = MediaUrls.candidates(it);
        if (urls.isEmpty()) return false;
        boolean dy = "dy".equals(it.platform);
        for (String u : urls) {
            if (!stillWanted(name, myGen)) return false;
            HttpURLConnection c = null;
            InputStream in = null;
            FileOutputStream fo = null;
            try {
                long resume = part.exists() ? part.length() : 0L;
                boolean wantRange = resume >= MIN_PARTIAL;
                c = (HttpURLConnection) new URL(u).openConnection();
                c.setInstanceFollowRedirects(true);
                c.setConnectTimeout(8000);
                c.setReadTimeout(15000);
                c.setRequestProperty("User-Agent", dy ? DouyinApi.UA : KsApi.UA);
                c.setRequestProperty("Referer", dy ? "https://www.douyin.com/" : "https://www.kuaishou.com/");
                c.setRequestProperty("Accept", "*/*");
                if (wantRange) c.setRequestProperty("Range", "bytes=" + resume + "-");
                int code = c.getResponseCode();
                if (code != 200 && code != 206) { c.disconnect(); c = null; continue; }
                String contentRange = c.getHeaderField("Content-Range");
                // 半截文件只能在正确的 206 位置续传；不支持 Range 时放弃本候选，绝不截断正在播放的文件。
                if (wantRange && (code != 206 || rangeStart(contentRange) != resume)) {
                    c.disconnect(); c = null;
                    try { com.sanhe.sv.diag.Diag.log("Prefetch", "range rejected key=" + it.key() + " resume=" + resume); } catch (Throwable ignored) {}
                    continue;
                }
                String ct = c.getContentType();
                if (ct != null && ct.toLowerCase(Locale.US).startsWith("text/")) { c.disconnect(); c = null; continue; }
                boolean append = wantRange && code == 206;
                long existing = append ? resume : 0L;
                long responseLen = c.getContentLength();
                long len = append ? rangeTotal(contentRange, existing + responseLen) : responseLen;
                boolean continueForPlayback;
                synchronized (lock) { continueForPlayback = name.equals(priorityPart); }
                // 当前正在边下边播的条目不受 8MB 头部上限限制，继续补数据；其余大文件仍只预取头部 8MB。
                boolean headOnly = len > MAX_PREFETCH_BYTES && !continueForPlayback;
                long target = headOnly ? Math.min(8L * 1024 * 1024, len) : len;
                if (headOnly && existing >= target) { c.disconnect(); c = null; return true; }
                if (!dir.exists()) dir.mkdirs();
                if (len > 0) LocalStream.total(dir, name, len);
                try {
                    URL fin = c.getURL();
                    if (fin != null && !fin.toString().equals(u)) MediaUrls.rememberDirect(it, fin.toString());
                } catch (Throwable ignored) {}
                in = c.getInputStream();
                fo = new FileOutputStream(part, append);
                byte[] buf = new byte[64 * 1024];
                long total = existing;
                int n;
                while (!com.sanhe.sv.SvApp.IN_BACKGROUND && (n = in.read(buf)) > 0) {
                    fo.write(buf, 0, n);
                    total += n;
                    if (headOnly && total >= target) break;
                    if (!headOnly && target > 0 && total > target) throw new IOException("too large");
                    if (!stillWanted(name, myGen)) throw new IOException("cancelled");
                }
                fo.flush();
                try { fo.close(); } catch (Exception ignored) {}
                fo = null;
                try { in.close(); } catch (Exception ignored) {}
                in = null;
                if (target > 0 && total < target) throw new IOException("short read " + total + "/" + target);
                if (!headOnly && len > 0 && total != len) throw new IOException("length mismatch " + total + "/" + len);
                if (total <= 0) throw new IOException("empty");
                if (headOnly) {
                    try { com.sanhe.sv.diag.Diag.log("Prefetch", "head ready " + it.platform + " key=" + it.key() + " bytes=" + total + " of=" + len + " tookMs=" + (android.os.SystemClock.uptimeMillis() - tStart)); } catch (Throwable ignored) {}
                    return true;
                }
                synchronized (lock) {
                    if (!stillWanted(name, myGen)) return false;
                    if (out.exists()) out.delete();
                    if (!part.renameTo(out)) throw new IOException("rename failed");
                    LocalStream.markDone(dir, name);
                }
                trim();
                try { com.sanhe.sv.diag.Diag.log("Prefetch", "ready " + it.platform + " key=" + it.key() + " bytes=" + total + " tookMs=" + (android.os.SystemClock.uptimeMillis() - tStart)); } catch (Throwable ignored) {}
                return true;
            } catch (Throwable t) {
                // 保留已有半截文件，下一次按 Range 续传；播放器失败时仍可按原有错误链回退直连。
            } finally {
                try { if (fo != null) fo.close(); } catch (Exception ignored) {}
                try { if (in != null) in.close(); } catch (Exception ignored) {}
                try { if (c != null) c.disconnect(); } catch (Exception ignored) {}
            }
            if (!stillWanted(name, myGen)) return false;
        }
        LocalStream.markFailed(dir, name);
        try { com.sanhe.sv.diag.Diag.log("Prefetch", "failed " + it.platform + " key=" + it.key() + " keptPart=" + (part.exists() ? part.length() : 0)); } catch (Throwable ignored) {}
        return false;
    }

    /** v17.4: 合成 B站 DASH 1080P 到缓存文件。成功（或已处理）返回 true。 */
    private boolean fetchBiliDash(Item it, String name, File out, File part, int myGen, long tStart) {
        try {
            long cid = 0;
            try { cid = Long.parseLong(it.extra == null ? "" : it.extra.trim()); } catch (Throwable ignored) {}
            if (cid <= 0) cid = com.sanhe.sv.net.BiliApi.cidOf(it.id);
            if (cid <= 0) return false;
            com.sanhe.sv.net.BiliApi.Hi hi = com.sanhe.sv.net.BiliApi.hiQuality(it.id, cid);
            if (hi == null || hi.videoUrls.isEmpty() || hi.audioUrls.isEmpty()) return false;
            File vf = new File(dir, name + ".v.part");
            File af = new File(dir, name + ".a.part");
            try {
                if (!dir.exists()) dir.mkdirs();
                int vc = DashMux.fetchAny(hi.videoUrls, vf, com.sanhe.sv.net.BiliApi.UA, com.sanhe.sv.net.BiliApi.REFERER, com.sanhe.sv.net.BiliApi.fullCookie());
                if (vc != 200) return false;
                int ac = DashMux.fetchAny(hi.audioUrls, af, com.sanhe.sv.net.BiliApi.UA, com.sanhe.sv.net.BiliApi.REFERER, com.sanhe.sv.net.BiliApi.fullCookie());
                if (ac != 200) return false;
                if (!DashMux.mux(vf, af, part)) { try { part.delete(); } catch (Exception ignored) {} return false; }
                synchronized (lock) {
                    if (!stillWanted(name, myGen)) { part.delete(); return false; }
                    if (out.exists()) out.delete();
                    if (!part.renameTo(out)) return false;
                    LocalStream.markDone(dir, name);
                }
                trim();
                try { com.sanhe.sv.diag.Diag.log("Prefetch", "ready " + it.platform + " key=" + it.key() + " bytes=" + out.length() + " hi=" + hi.quality + " tookMs=" + (android.os.SystemClock.uptimeMillis() - tStart)); } catch (Throwable ignored) {}
                // 3) 把合成结果记到这个条目上（后续下载直接用这份高清，不再重复拉轨）
                try { it.quality = hi.quality == null || hi.quality.isEmpty() ? "1080P" : hi.quality; it.lines = ""; } catch (Throwable ignored) {}
                return true;
            } finally {
                try { vf.delete(); } catch (Exception ignored) {}
                try { af.delete(); } catch (Exception ignored) {}
            }
        } catch (Throwable t) {
            return false;
        }
    }

    /** Safety net: if the cache dir ever grows past the cap, drop the oldest files (never the active download). */
    private void trim() {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        long total = 0;
        for (File f : fs) total += f.length();
        if (total <= MAX_CACHE_BYTES) return;
        java.util.Arrays.sort(fs, new java.util.Comparator<File>() {
            @Override public int compare(File a, File b) { return Long.compare(a.lastModified(), b.lastModified()); }
        });
        for (File f : fs) {
            if (total <= MAX_CACHE_BYTES) break;
            if (f.getName().endsWith(".part")) continue;
            long l = f.length();
            if (f.delete()) total -= l;
        }
    }
}
