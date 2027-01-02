package com.sanhe.sv.net;

import android.content.Context;

import com.sanhe.sv.model.Item;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Eikus 原生 Feed 数据源：只产出带英语 hls.en 的 Item，接入 FeedManager / FeedPage。 */
public final class EikusApi {
    private EikusApi() {}

    public static final String PLATFORM = "eikus";
    public static final String MAIN_BASE = "https://eikus-cdn.marcuslabs.ai";
    public static final String CN_BASE = "https://v.marcuslabs.cn";

    private static final long REFRESH_AGE = 6L * 3600L * 1000L;   // 内存超过 6h 后台静默刷新
    private static final long STALE_DISK_OK = 30L * 24L * 3600L * 1000L; // 磁盘缓存 30 天内均可直接秒开

    private static final Object LOCK = new Object();
    private static ArrayList<Raw> pool = null;
    private static long poolAt = 0L;
    private static int cursor = 0;
    private static boolean refreshingBg = false;

    private static final class Raw {
        String id;
        int level;
        boolean trial;
        String hlsEn;
        String mp4En;
        String thumb;
    }

    /** 域名转换：line = "cn" 走中国 CDN，"main" 走主 CDN（保留路径与 ?v= 参数）。 */
    public static String urlForLine(String u, String line) {
        if (u == null) return null;
        if ("cn".equals(line)) {
            return u.replace(MAIN_BASE + "/", CN_BASE + "/").replace(MAIN_BASE, CN_BASE);
        }
        return u.replace(CN_BASE + "/", MAIN_BASE + "/").replace(CN_BASE, MAIN_BASE);
    }

    /** FeedManager Source 每次拉一批（24 条）英语流 Item。 */
    public static List<Item> nextBatch(Context ctx) throws Exception {
        ensurePool(ctx.getApplicationContext());
        synchronized (LOCK) {
            ArrayList<Item> out = new ArrayList<>();
            if (pool == null || pool.isEmpty()) return out;
            for (int i = 0; i < 24; i++) {
                if (cursor >= pool.size()) {
                    cursor = 0;
                    Collections.shuffle(pool);
                }
                Raw r = pool.get(cursor++);
                if (r != null) out.add(toItem(r));
            }
            return out;
        }
    }

    private static Item toItem(Raw r) {
        Item it = new Item();
        it.platform = PLATFORM;
        it.id = r.id;
        it.title = r.id;
        it.author = "Eikus";
        it.authorId = "";
        // 固定只走中国 CDN（MP4 直链与封面均走 v.marcuslabs.cn，不配置主站兜底候选）
        it.playUrl = urlForLine(r.mp4En, "cn");
        it.extra = "";
        it.coverUrl = r.thumb == null ? "" : urlForLine(r.thumb, "cn");
        it.diggCount = -1;
        it.commentCount = -1;
        return it;
    }

    /** 提前在后台拉取/缓存片单，缩短打开后的首批等待。 */
    public static void prewarmCatalog(final Context ctx) {
        final Context app = ctx.getApplicationContext();
        new Thread(new Runnable() {
            @Override public void run() {
                try { ensurePool(app); } catch (Throwable ignored) {}
            }
        }, "eikus-catalog-warm").start();
    }

    private static List<Raw> ensurePool(Context app) throws Exception {
        long now = System.currentTimeMillis();
        synchronized (LOCK) {
            if (pool != null && !pool.isEmpty()) {
                if (now - poolAt > REFRESH_AGE && !refreshingBg) startBgRefreshLocked(app);
                return pool;
            }
        }
        // 磁盘缓存直接秒读（30 天内），随后后台静默刷新，绝不卡首屏
        List<Raw> disk = readDiskPool(app, STALE_DISK_OK);
        if (disk != null && !disk.isEmpty()) {
            synchronized (LOCK) {
                if (pool == null || pool.isEmpty()) {
                    pool = new ArrayList<>(disk);
                    poolAt = now;
                    arrangeOrder(pool);
                    cursor = 0;
                }
            }
            startBgRefresh(app);
            return pool;
        }
        // 首次无缓存：主站与中国站并发竞速拉清单，谁先返回用谁
        List<Raw> net = fetchFastestRace();
        if (net == null || net.isEmpty()) throw new Exception("Eikus 片单拉取失败，请检查网络");
        saveDiskPool(app, net);
        synchronized (LOCK) {
            pool = new ArrayList<>(net);
            poolAt = System.currentTimeMillis();
            arrangeOrder(pool);
            cursor = 0;
        }
        return pool;
    }

    private static void startBgRefresh(Context app) {
        synchronized (LOCK) { startBgRefreshLocked(app); }
    }

    private static void startBgRefreshLocked(final Context app) {
        if (refreshingBg) return;
        refreshingBg = true;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    List<Raw> fresh = fetchFastestRace();
                    if (fresh != null && !fresh.isEmpty()) {
                        saveDiskPool(app, fresh);
                        synchronized (LOCK) {
                            long now = System.currentTimeMillis();
                            if (pool == null || pool.isEmpty() || now - poolAt > REFRESH_AGE) {
                                pool = new ArrayList<>(fresh);
                                poolAt = now;
                                arrangeOrder(pool);
                                if (cursor > pool.size()) cursor = 0;
                            }
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    synchronized (LOCK) { refreshingBg = false; }
                }
            }
        }, "eikus-bg-refresh").start();
    }

    private static void arrangeOrder(ArrayList<Raw> list) {
        ArrayList<Raw> rest = new ArrayList<>();
        Raw first = null;
        for (int i = 0; i < list.size(); i++) {
            Raw r = list.get(i);
            if ("l1_dinner".equals(r.id) && first == null) first = r;
            else rest.add(r);
        }
        Collections.shuffle(rest);
        list.clear();
        if (first != null) list.add(first);
        list.addAll(rest);
    }

    /** 主站与中国站并发请求 manifest + clips，取第一个成功的完整片单。 */
    private static List<Raw> fetchFastestRace() throws Exception {
        // 固定只走中国 CDN 拉取片单，不请求主站 CDN
        return fetchFromLine("cn");
    }

    private static List<Raw> fetchFromLine(String line) throws Exception {
        String cdn = "cn".equals(line) ? CN_BASE : MAIN_BASE;
        String mText = httpGetString(cdn + "/catalog/manifest.v4.json", 10000, 15000);
        JSONObject m = new JSONObject(mText);
        String clipsRel = m.getString("clips").trim();
        if (clipsRel.length() == 0) throw new Exception("manifest.clips empty");
        String clipsUrl;
        if (clipsRel.startsWith("http://") || clipsRel.startsWith("https://")) {
            clipsUrl = clipsRel;
        } else {
            while (clipsRel.startsWith("/")) clipsRel = clipsRel.substring(1);
            clipsUrl = cdn + "/" + clipsRel;
        }
        String cText = httpGetString(clipsUrl, 12000, 30000);
        return parsePool(cText);
    }

    private static List<Raw> parsePool(String json) throws Exception {
        JSONObject root = new JSONObject(json);
        JSONArray arr = root.getJSONArray("clips");
        ArrayList<Raw> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            JSONObject hls = o.optJSONObject("hls");
            if (hls == null) continue;
            String hEn = hls.optString("en", "");
            if (hEn.length() == 0) continue;
            String id = o.optString("id", "");
            if (id.length() == 0) continue;
            Raw r = new Raw();
            r.id = id;
            r.level = o.optInt("level", 0);
            r.trial = o.optBoolean("trial", false);
            r.hlsEn = hEn;
            JSONObject vo = o.optJSONObject("video");
            r.mp4En = vo != null ? vo.optString("en", "") : "";
            r.thumb = o.optString("thumb", "");
            out.add(r);
        }
        return out;
    }

    private static File poolFile(Context app) {
        return new File(app.getFilesDir(), "eikus_en_pool_v1.json");
    }

    private static List<Raw> readDiskPool(Context app, long maxAgeMs) {
        try {
            File f = poolFile(app);
            if (!f.isFile()) return null;
            long age = System.currentTimeMillis() - f.lastModified();
            if (age > maxAgeMs) return null;
            FileInputStream in = new FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[32768];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            JSONObject root = new JSONObject(new String(bos.toByteArray(), StandardCharsets.UTF_8));
            JSONArray arr = root.getJSONArray("items");
            ArrayList<Raw> out = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                Raw r = new Raw();
                r.id = o.optString("i", "");
                r.level = o.optInt("l", 0);
                r.trial = o.optBoolean("t", false);
                r.hlsEn = o.optString("h", "");
                r.mp4En = o.optString("m", "");
                r.thumb = o.optString("th", "");
                if (r.id.length() > 0 && r.hlsEn.length() > 0) out.add(r);
            }
            return out.isEmpty() ? null : out;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void saveDiskPool(Context app, List<Raw> list) {
        try {
            JSONArray arr = new JSONArray();
            for (Raw r : list) {
                JSONObject o = new JSONObject();
                o.put("i", r.id);
                o.put("l", r.level);
                o.put("t", r.trial);
                o.put("h", r.hlsEn);
                o.put("m", r.mp4En);
                o.put("th", r.thumb);
                arr.put(o);
            }
            JSONObject root = new JSONObject();
            root.put("items", arr);
            byte[] bytes = root.toString().getBytes(StandardCharsets.UTF_8);
            File f = poolFile(app);
            File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
            FileOutputStream fo = new FileOutputStream(tmp);
            fo.write(bytes);
            fo.close();
            if (!tmp.renameTo(f)) tmp.delete();
        } catch (Throwable ignored) {}
    }

    private static String httpGetString(String urlStr, int connectMs, int readMs) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
        c.setConnectTimeout(connectMs);
        c.setReadTimeout(readMs);
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Mobile Safari/537.36");
        c.setRequestProperty("Accept", "application/json,*/*");
        c.setRequestProperty("Cache-Control", "no-cache");
        c.setUseCaches(false);
        try {
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) throw new Exception("HTTP " + code);
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[32768];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            c.disconnect();
        }
    }
}
