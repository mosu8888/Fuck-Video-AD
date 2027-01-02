package com.sanhe.sv.feed;

import android.os.Handler;
import android.os.Looper;

import com.sanhe.sv.data.Store;
import com.sanhe.sv.model.Item;
import com.sanhe.sv.net.DouyinApi;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Holds one tab's queue. Prefetch rhythm: 6 first, then 3 more once the viewer
 * reaches the third item (i.e. when fewer than 3 unseen items are left ahead).
 */
public class FeedManager {
    public interface Source { List<Item> rawBatch() throws Exception; }
    public interface Callback { void onUpdate(); }

    public final String platform;
    private final Source source;
    private final Callback cb;
    private final Handler main = new Handler(Looper.getMainLooper());

    public final ArrayList<Item> items = new ArrayList<>();
    private final ArrayList<Item> pool = new ArrayList<>();
    private final Set<String> seen = new HashSet<>();
    public int index = 0;
    /** v2.6: highest index the viewer has actually seen in this tab; anything at or below it can be swiped back to. */
    public int maxIndex = 0;
    public boolean loading = false;
    public String error = null;
    /** v6.0: 本页的错误是「需要重新登录」（小红书要求登录 / 账号异常），页面据此显示「重新登录」按钮。 */
    public boolean errorNeedLogin = false;
    public boolean ended = false;
    public int lastAdded = 0;
    /**
     * v3.2: manual mode (抖音直播). No look-ahead prefetch: ensurePrefetch() does nothing, the next
     * batch is only pulled when the viewer actually swipes past the last queued room (demandMore()).
     */
    public boolean manual = false;
    /**
     * v3.7: manual mode + aheadLookahead (live rooms): while the viewer is one room away from the end of the
     * queue, the next batch is fetched quietly in the background so the next room opens almost at once.
     */
    public boolean aheadLookahead = false;
    /** v4.9: cellular-data gate shut — do not start / continue loading batches (no extra link parsing). */
    public volatile boolean hold = false;
    /**
     * v5.0: exact / list-order mode (search results, UP主 works, liked replay).
     * Every clip handed in by the source is queued and shown in the source's own order:
     * no "already watched" filtering, no blocked filtering, no score re-ordering. Without this,
     * tapping a search result that had been watched before dropped it and played the next
     * unwatched clip on the list instead ("点A播B").
     */
    public volatile boolean verbatim = false;

    public FeedManager(String platform, Source source, Callback cb) {
        this.platform = platform; this.source = source; this.cb = cb;
    }

    public synchronized Item current() { return index >= 0 && index < items.size() ? items.get(index) : null; }

    /**
     * Start the queue with one known clip (e.g. a liked video the viewer tapped).
     * Its key goes into the seen set, so the live feed will not show it a second time.
     */
    public synchronized void seed(Item first) {
        if (first == null) return;
        items.add(first);
        seen.add(first.key());
    }

    private void notifyUpdate() {
        main.post(new Runnable() { @Override public void run() { cb.onUpdate(); } });
    }

    /** Call when a tab becomes visible. */
    public void start() {
        if (hold) return;
        if (items.isEmpty() && !loading) load(6);
    }

    /** 6 -> 3 prefetch rhythm. Call whenever index changes or a load finishes. */
    public void ensurePrefetch() {
        if (hold) return;
        if (loading || error != null || ended) return;
        if (manual) {
            // v3.7: live rooms — line up the next batch one room ahead (never more than one batch in flight)
            if (aheadLookahead && items.size() - 1 - index <= 1) load(3);
            return;
        }
        if (items.isEmpty()) { load(6); return; }
        int remaining = items.size() - 1 - index;
        // v5.3: 队列里只有冷启动快启那 1 条时，后台仍按首批 6 条去拉，节奏不变
        if (remaining <= 0 && items.size() == 1) { load(6); return; }
        if (remaining <= 3) load(3);     // v3.3: 6 -> 3 rhythm: the next batch starts as soon as the viewer reaches the 3rd-to-last clip
    }

    /** v3.2: manual mode — the viewer has swiped past the last queued room, pull the next batch now. */
    public void demandMore() {
        if (hold) return;
        if (loading || error != null || ended) return;
        load(3);
    }

    /** v12.1: 切分类时清空队列重拉，旧请求结果作废。 */
    public synchronized void reset() {
        loadGen++;
        items.clear(); pool.clear(); seen.clear();
        index = 0; maxIndex = 0; loading = false; error = null; errorNeedLogin = false; ended = false;
        notifyUpdate();
        load(6);
    }

    /** Force another attempt after reaching the end. */
    public void retry() {
        if (hold) return;                 // v5.0: 移动网络等待「是/否」时不允许重试去拉推荐列表
        if (loading) return;
        error = null; ended = false;
        if (items.isEmpty()) load(6); else load(3);
    }

    /** v5.0: 剪贴板链接插入 —— 放在当前这条后面，成为下一条；当前这条仍留在上一条的位置。 */
    public synchronized boolean insertAfterCurrent(Item it) {
        if (it == null) return false;
        int at = index + 1;
        if (at < 0) at = 0;
        if (at > items.size()) at = items.size();
        items.add(at, it);
        seen.add(it.key());
        notifyUpdate();
        return true;
    }

    public synchronized boolean hasNext() { return index + 1 < items.size(); }
    public synchronized boolean hasPrev() { return index > 0; }

    /** v2.6: the queue keeps its history, so swiping down walks back through clips already seen. */
    public synchronized Item next() {
        if (!hasNext()) return null;
        index++;
        return items.get(index);
    }
    public synchronized Item prev() { if (!hasPrev()) return null; index--; return items.get(index); }

    /** Drops watched clips that still sit after the cursor (e.g. seen in an author page meanwhile). */
    public synchronized void pruneWatchedAhead(Store st) {
        if (st == null) return;
        int floor = Math.max(index, maxIndex);          // v2.6: never prune clips the viewer has already seen (they can be revisited)
        for (int i = items.size() - 1; i > floor; i--) {
            if (isWatched(st, items.get(i))) items.remove(i);
        }
    }

    /** Secondary fingerprint of a clip (抖音 video_id / 快手 photo url tail), used on top of the id. */
    public static String altKey(Item it) {
        if (it == null) return "";
        if ("dy".equals(it.platform)) {
            String vid = DouyinApi.queryParam(it.playUrl, "video_id");
            return vid.length() >= 6 ? "v:" + vid : "";
        }
        if ("ks".equals(it.platform)) {
            String u = it.playUrl == null ? "" : it.playUrl;
            int q = u.indexOf('?'); if (q > 0) u = u.substring(0, q);
            int h = u.indexOf('#'); if (h > 0) u = u.substring(0, h);
            int s = u.lastIndexOf('/');
            String tail = s >= 0 ? u.substring(s + 1) : u;
            return tail.length() >= 6 ? "u:" + tail : "";
        }
        return "";
    }

    /** True when this clip is already in the persistent "watched" set (id or fingerprint hit). */
    public static boolean isWatched(Store st, Item it) {
        if (st == null || it == null) return false;
        if (st.isWatched(it.platform, it.id)) return true;
        String alt = altKey(it);
        return !alt.isEmpty() && st.isWatched(it.platform, alt);
    }

    /** Records a clip the viewer is actually watching (persisted, survives restarts). */
    public static void markWatched(Store st, Item it) {
        if (st == null || it == null) return;
        if (it.id != null && !it.id.isEmpty()) st.markWatched(it.platform, it.id);
        String alt = altKey(it);
        if (!alt.isEmpty()) st.markWatched(it.platform, alt);
    }

    private void load(final int want) {
        loading = true; error = null; errorNeedLogin = false; ended = false;
        final int gen = ++loadGen;                 // v5.0: late answers from an older load are dropped
        notifyUpdate();
        com.sanhe.sv.diag.Diag.boot("load want=" + want + " platform=" + platform);
        new Thread(new Runnable() { @Override public void run() { doLoad(want, gen); } }, "feed-" + platform).start();
    }

    private volatile int loadGen = 0;

    private void doLoad(int want, int gen) {
        String err = null;
        boolean needLoginErr = false;
        int added = 0;
        boolean timedOut = false;
        // v3.2: time budget so a slow / repeating source can never leave the first screen spinning
        // forever. First batch gets ~15 s, later top-ups ~9 s; what did arrive is kept.
        final long t0 = android.os.SystemClock.elapsedRealtime();
        final long budget = want >= 6 ? 15000L : 9000L;
        boolean published = false;      // v4.7: first clip of an empty queue is pushed to the screen the moment it lands
        try {
            int guard = 0, dry = 0;
            // v2.5: keep pulling further pages until enough fresh (never watched) clips are queued;
            // hard caps (18 rounds / 5 consecutive useless pages) stop a server that keeps repeating itself.
            while (added < want && guard++ < 18) {
                if (com.sanhe.sv.SvApp.IN_BACKGROUND) break;
                if (hold) break;                       // v4.9: cellular gate shut mid-load
                if (!verbatim) rankPool();
                while (added < want && !pool.isEmpty()) {
                    Item p = pool.remove(0);
                    if (!verbatim && isWatched(Store.get(), p)) continue;
                    synchronized (FeedManager.this) { items.add(p); }
                    added++;
                    // v4.7: do not make the viewer wait for all 6 clips. A single 抖音 page often carries fewer
                    // than 6 usable videos, so waiting for the batch meant several extra round trips before the
                    // first frame. As soon as the very first clip of an empty queue is in, tell the page to
                    // bind and start playing it; the remaining slots keep filling in the background.
                    if (!published && added == 1 && index == 0 && items.size() == 1) {
                        published = true;
                        com.sanhe.sv.diag.Diag.boot("first clip queued (+" + (android.os.SystemClock.elapsedRealtime() - t0) + "ms in load)");
                        com.sanhe.sv.diag.Diag.dlog(platform, "feed", "first clip queued +" + (android.os.SystemClock.elapsedRealtime() - t0) + "ms (want=" + want + ")");
                        main.post(new Runnable() { @Override public void run() { cb.onUpdate(); } });
                    }
                }
                if (added >= want) break;
                if (hold) break;                       // v4.9
                if (android.os.SystemClock.elapsedRealtime() - t0 > budget) { timedOut = true; break; }
                long rq = android.os.SystemClock.elapsedRealtime();
                List<Item> raw = source.rawBatch();
                com.sanhe.sv.diag.Diag.boot("rawBatch " + (raw == null ? 0 : raw.size()) + " items in " + (android.os.SystemClock.elapsedRealtime() - rq) + "ms");
                com.sanhe.sv.diag.Diag.dlog(platform, "feed", "rawBatch round=" + guard + " items=" + (raw == null ? -1 : raw.size()) + " in " + (android.os.SystemClock.elapsedRealtime() - rq) + "ms (want=" + want + " added=" + added + " pool=" + pool.size() + " verbatim=" + verbatim + ")");
                if (raw == null || raw.isEmpty()) { dry++; if (dry >= 2) break; else continue; }
                int fresh = 0;
                Store st = Store.get();
                for (Item it : raw) {
                    if (it == null || it.playUrl == null || it.playUrl.isEmpty()) continue;
                    if (!verbatim && isWatched(st, it)) continue;   // already watched (this run or an earlier one) — never in exact/list-order mode
                    if (!seen.add(it.key())) continue;           // repeated inside this queue
                    if (!verbatim && st != null && st.isBlocked(it)) continue;
                    pool.add(it); fresh++;
                }
                if (fresh == 0) { dry++; if (dry >= 5) break; }
                else dry = 0;
            }
        } catch (Throwable t) {
            err = friendly(t);
            if (t instanceof com.sanhe.sv.net.XhsApi.XhsError) needLoginErr = ((com.sanhe.sv.net.XhsApi.XhsError) t).needLogin;
            if (t instanceof com.sanhe.sv.net.FeedError) needLoginErr = ((com.sanhe.sv.net.FeedError) t).needLogin;
            // v3.7: every batch failure lands in sherror/error_*.txt
            try { com.sanhe.sv.diag.Diag.error("feed-" + platform, "rawBatch failed (want=" + want + "): " + err, t); } catch (Throwable ignored) {}
            try { com.sanhe.sv.diag.Diag.dlog(platform, "feed", "rawBatch THREW " + t.getClass().getSimpleName() + ": " + err); } catch (Throwable ignored) {}
        }
        if (err == null && timedOut && added == 0 && items.isEmpty()) err = "加载超时了，点这里重试";
        final String ferr = err;
        final boolean fNeedLogin = needLoginErr;
        final int fadded = added;
        final boolean fto = timedOut;
        com.sanhe.sv.diag.Diag.boot("doLoad done want=" + want + " added=" + added + " total=" + (android.os.SystemClock.elapsedRealtime() - t0) + "ms");
        com.sanhe.sv.diag.Diag.dlog(platform, "feed", "doLoad done want=" + want + " added=" + added + " timedOut=" + timedOut + " err=" + (err == null ? "-" : err) + " total=" + (android.os.SystemClock.elapsedRealtime() - t0) + "ms");
        main.post(new Runnable() { @Override public void run() {
            if (gen != loadGen) return;               // v5.0: an older load's answer (page closed / reloaded) is ignored
            onLoaded(want, fadded, ferr, fto, fNeedLogin);
        } });
    }

    private void onLoaded(int want, int added, String err, boolean timedOut, boolean needLogin) {
        loading = false;
        lastAdded = added;
        errorNeedLogin = (err != null) && needLogin;
        if (err != null) error = err;
        else if (added == 0 || timedOut) ended = true;      // v3.2: a cut-short batch counts as "nothing more for now"
        if (items.isEmpty() && error == null) error = "暂时没有拿到视频";
        cb.onUpdate();
        ensurePrefetch();
    }

    private void rankPool() {
        Store st = Store.get();
        if (st == null || pool.size() < 2) return;
        final java.util.IdentityHashMap<Item, Integer> sc = new java.util.IdentityHashMap<>();
        boolean any = false;
        for (Item it : pool) { int s = st.score(it); sc.put(it, s); if (s > 0) any = true; }
        if (!any) return;
        Collections.sort(pool, new Comparator<Item>() {
            @Override public int compare(Item a, Item b) { return sc.get(b) - sc.get(a); }
        });
    }

    public static String friendly(Throwable t) {
        String m = t.getMessage() == null ? "" : t.getMessage();
        if (m.contains("小红书")) return m;
        if (m.startsWith("微博") || m.startsWith("X ")) return m;   // v6.2: 微博 / X 的错误文案原样显示（自带「点这里重试」）
        if (m.startsWith("搜索") || m.startsWith("抖音搜索") || m.startsWith("快手搜索") || m.startsWith("B站搜索") || m.startsWith("B站用户搜索") || m.startsWith("B站UP主") || m.startsWith("抖音直播")) return m;   // v2.7/v3.2: show these words as they are
        if (t instanceof java.net.UnknownHostException || t instanceof java.net.ConnectException) return "网络连不上，请检查网络后重试";
        if (t instanceof java.net.SocketTimeoutException) return "网络超时了，点这里重试";
        if (t instanceof org.json.JSONException) return "数据解析失败，点这里重试";
        return "加载失败：" + (m.isEmpty() ? t.getClass().getSimpleName() : m) + "，点这里重试";
    }
}
