package com.sanhe.sv.net;

import com.sanhe.sv.diag.Diag;
import com.sanhe.sv.model.Item;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * v17.791: 星光4K（xkykmovie.com 的苹果 CMS JSON 接口，免签名、无需 Cookie）。
 * - 列表接口：GET /api/maccms?ac=list&pg=N；注意不带 ac=detail 带 pg 会被服务端挂起超时。
 * - 服务端偶发提前断开分块连接（半截 JSON），必须带 Connection: close + Accept-Encoding: identity 并重试、校验 JSON 完整。
 * - vod_play_url 混有 push:// 网盘链接，只保留 http(s) 的 m3u8 直链，且入队前并发拉前 8KB 验真（含 #EXTM3U）。
 * - 纯 m3u8 在线播（不做本地 mp4 预取）；封面优先解出 vod_pic 里 wsrv.nl 代理背后的 TMDB 原图，少一层中转。
 */
public final class XgApi {
    public static final String PLATFORM = "xg4k";
    public static final String API = "https://xkykmovie.com/api/maccms";
    public static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";
    public static final String REFERER = "https://xkykmovie.com/";
    private static final int MAX_PAGE = 8;
    private static final int VERIFY_POOL_THREADS = 8;

    private static final ExecutorService VERIFY_POOL = Executors.newFixedThreadPool(VERIFY_POOL_THREADS, new ThreadFactory() {
        @Override public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "xg4k-verify");
            t.setDaemon(true);
            return t;
        }
    });

    private static final class Cand {
        Item item;
        List<String> urls;
    }

    private int page = 1;
    private int round = 0;
    private final Random rnd = new Random();

    /** 拉下一页可用片源（已过滤空地址并逐条验证 m3u8 可拉取）。 */
    public synchronized List<Item> feed() throws Exception {
        for (int i = 0; i < 4; i++) {
            int p = page++;
            if (page > MAX_PAGE) { page = 1; round++; }
            List<Item> list = loadPage(p);
            if (list != null && !list.isEmpty()) {
                if (round > 0) Collections.shuffle(list, rnd);
                try { Diag.dlog(PLATFORM, "feed", "page=" + p + " verified items=" + list.size()); } catch (Throwable ignored) {}
                return list;
            }
        }
        return new ArrayList<Item>();
    }

    private List<Item> loadPage(int pg) {
        List<Item> out = new ArrayList<Item>();
        String body = fetchListJson(pg);
        if (body == null) return out;
        try {
            JSONObject j = new JSONObject(body);
            JSONArray arr = j.optJSONArray("list");
            if (arr == null) return out;
            List<Cand> cands = new ArrayList<Cand>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String id = o.optString("vod_id", "").trim();
                if (id.isEmpty()) id = o.optString("id", "").trim();
                String name = o.optString("vod_name", "").trim();
                String pu = o.optString("vod_play_url", "");
                List<String> urls = extractM3u8(pu);
                if (id.isEmpty() || name.isEmpty() || urls.isEmpty()) continue;   // push:// 网盘链接直接过滤

                Cand c = new Cand();
                c.item = new Item();
                c.item.platform = PLATFORM;
                c.item.id = id;
                c.item.title = name;
                String tname = o.optString("type_name", "").trim();
                c.item.author = "星光4K" + (tname.isEmpty() ? "" : " · " + tname);
                c.item.authorId = "";
                c.item.coverUrl = coverOf(o.optString("vod_pic", ""));
                c.item.extra = "";
                c.item.previewSec = 0;
                c.urls = urls;
                cands.add(c);
            }
            if (cands.isEmpty()) return out;

            // 并发验流，整体最多等 9 秒，避免卡住 FeedManager 的 15 秒首批预算
            List<Callable<String>> tasks = new ArrayList<Callable<String>>();
            final Map<String, Cand> byToken = new LinkedHashMap<String, Cand>();
            for (int i = 0; i < cands.size(); i++) {
                final Cand c = cands.get(i);
                final String token = "k" + i;
                byToken.put(token, c);
                tasks.add(new Callable<String>() {
                    @Override public String call() {
                        for (String u : c.urls) {
                            if (verifyM3u8(u)) return u;
                        }
                        return null;
                    }
                });
            }
            List<Future<String>> fs = new ArrayList<Future<String>>();
            try { fs = VERIFY_POOL.invokeAll(tasks, 7, TimeUnit.SECONDS); }
            catch (InterruptedException ie) { Thread.currentThread().interrupt(); return out; }
            List<String> tokens = new ArrayList<String>(byToken.keySet());
            for (int i = 0; i < fs.size() && i < tokens.size(); i++) {
                Future<String> f = fs.get(i);
                if (f == null || !f.isDone() || f.isCancelled()) continue;
                try {
                    String ok = f.get();
                    if (ok != null && !ok.isEmpty()) {
                        Cand c = byToken.get(tokens.get(i));
                        if (c != null) {
                            c.item.playUrl = ok;
                            out.add(c.item);
                        }
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            try { Diag.dlog(PLATFORM, "feed", "parse error pg=" + pg + " " + t.getMessage()); } catch (Throwable ignored) {}
        }
        return out;
    }

    /** GET 列表接口，带 Connection: close；响应必须能完整解析出 list 数组，否则重试（最多 3 次）。 */
    private static String fetchListJson(int pg) {
        String u = API + "?ac=list&pg=" + pg;
        boolean mob = NetState.mobile();
        long t0 = System.currentTimeMillis();
        for (int attempt = 0; attempt < 3; attempt++) {
            if (attempt > 0 && System.currentTimeMillis() - t0 > 9000) return null;
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(u).openConnection();
                c.setRequestMethod("GET");
                c.setConnectTimeout(mob ? 5000 : 7000);
                c.setReadTimeout(mob ? 9000 : 12000);
                c.setUseCaches(false);
                c.setRequestProperty("User-Agent", UA);
                c.setRequestProperty("Connection", "close");
                c.setRequestProperty("Accept", "application/json");
                c.setRequestProperty("Accept-Encoding", "identity");
                int code = c.getResponseCode();
                if (code == 200) {
                    InputStream is = c.getInputStream();
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = is.read(buf)) != -1) bo.write(buf, 0, n);
                    is.close();
                    String text = new String(bo.toByteArray(), StandardCharsets.UTF_8).trim();
                    if (!text.startsWith("{")) continue;
                    JSONObject j = new JSONObject(text);
                    JSONArray arr = j.optJSONArray("list");
                    if (arr != null) return text;
                }
            } catch (Throwable ignored) {
            } finally {
                if (c != null) try { c.disconnect(); } catch (Throwable ignored) {}
            }
            try { Thread.sleep(350L * (attempt + 1)); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return null; }
        }
        return null;
    }

    /** 验真 m3u8：HTTP 200 且前 16KB 里带 #EXTM3U。 */
    public static boolean verifyM3u8(String u) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(u).openConnection();
            c.setRequestMethod("GET");
            c.setConnectTimeout(NetState.mobile() ? 3200 : 4200);
            c.setReadTimeout(NetState.mobile() ? 3800 : 5000);
            c.setUseCaches(false);
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Connection", "close");
            c.setRequestProperty("Accept-Encoding", "identity");
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) return false;
            InputStream is = c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int n, total = 0;
            StringBuilder head = new StringBuilder();
            while (total < 16384 && (n = is.read(buf)) != -1) {
                bo.write(buf, 0, n);
                total += n;
                head.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                if (head.toString().contains("#EXTM3U")) { is.close(); return true; }
            }
            is.close();
            return false;
        } catch (Throwable t) {
            return false;
        } finally {
            if (c != null) try { c.disconnect(); } catch (Throwable ignored) {}
        }
    }

    /** vod_play_url 形如 "正片$url" 或 "第01集$url1#$url2$$$第02集$url3"；只取 http(s) 的 m3u8。 */
    private static List<String> extractM3u8(String pu) {
        List<String> out = new ArrayList<String>();
        if (pu == null || pu.isEmpty()) return out;
        for (String group : pu.split("\\$\\$\\$")) {
            int dollar = group.indexOf('$');
            String rest = dollar >= 0 ? group.substring(dollar + 1) : group;
            for (String piece : rest.split("#")) {
                String s = piece.trim();
                if (s.startsWith("http://") || s.startsWith("https://")) {
                    int sp = s.indexOf(' ');
                    if (sp > 0 && !s.contains(".m3u8")) s = s.substring(0, sp).trim();
                    if (s.toLowerCase().contains("m3u8") && !out.contains(s)) out.add(s);
                }
            }
        }
        return out;
    }

    /** vod_pic 若是 https://wsrv.nl/?url=<encode>，解出原始 TMDB 图，直连更快。 */
    private static String coverOf(String pic) {
        if (pic == null) return "";
        pic = pic.trim();
        int q = pic.indexOf("?url=");
        if (q > 0 && pic.contains("wsrv")) {
            String raw = pic.substring(q + 5);
            int amp = raw.indexOf('&');
            if (amp > 0) raw = raw.substring(0, amp);
            try { return URLDecoder.decode(raw, "UTF-8"); } catch (Throwable ignored) {}
        }
        return pic.startsWith("http") ? pic : "";
    }
}
