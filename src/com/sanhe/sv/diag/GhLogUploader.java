package com.sanhe.sv.diag;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * v10.2: 日志自动上传到用户自己的私有 GitHub 仓库，助手侧用 GitHub 连接器在线读取，
 * 不用再拷贝文件。配置（owner/repo/token）在设置页填写，只存本机 SharedPreferences。
 * 调试开关开着时，Diag 的日志行进内存缓冲，每 30 秒打包成一个文件
 * logs/yyyyMMdd_HHmmss.txt 通过 GitHub Contents API 上传；失败保留缓冲下轮重试。
 * 不上传 cookie 文件，行内疑似 token/cookie 值做简单打码。
 */
public final class GhLogUploader {
    private GhLogUploader() {}

    public static final String PREF = "gh_log";
    private static final StringBuilder BUF = new StringBuilder();
    private static Context appCtx;
    private static Thread worker;
    private static volatile String status = "";
    private static volatile long lastOkAt = 0L;
    private static long lastPruneAt = 0L;
    private static final int KEEP_REMOTE = 20;
    private static final long PRUNE_EVERY_MS = 5L * 60L * 1000L;

    public static void init(Context ctx) {
        if (ctx != null) appCtx = ctx.getApplicationContext();
        synchronized (BUF) {
            if (worker != null) return;
            worker = new Thread(new Runnable() { @Override public void run() { loop(); } }, "gh-log");
            worker.setDaemon(true);
            worker.start();
        }
    }

    public static String status() { return status; }
    public static long lastOkAt() { return lastOkAt; }

    public static boolean configured() {
        if (appCtx == null) return false;
        SharedPreferences sp = appCtx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        return !sp.getString("owner", "").isEmpty()
                && !sp.getString("repo", "").isEmpty()
                && !sp.getString("token", "").isEmpty();
    }

    /** Diag 每行日志都进来（调试开关关时 Diag 不调用 dlog；log 行也收，方便看错误）。 */
    public static void note(String line) {
        if (line == null || appCtx == null) return;
        synchronized (BUF) {
            if (BUF.length() < 512 * 1024) BUF.append(sanitize(line));
        }
    }

    private static String sanitize(String s) {
        try {
            s = s.replaceAll("(?i)(web_session|auth_token|ct0|a1|token|cookie)([=:]\\s*)[A-Za-z0-9._\\-]{8,}", "$1$2***");
            s = s.replaceAll("ghp_[A-Za-z0-9]{20,}", "ghp_***");
            s = s.replaceAll("github_pat_[A-Za-z0-9_]{20,}", "github_pat_***");
        } catch (Throwable ignored) {}
        return s;
    }

    private static void loop() {
        while (true) {
            try { Thread.sleep(30000L); } catch (InterruptedException e) { return; }
            boolean enough = false;
            synchronized (BUF) { enough = BUF.length() >= 4096; }
            try { if (enough && !com.sanhe.sv.SvApp.IN_BACKGROUND) flush(); } catch (Throwable t) { status = "上传出错 " + t; }
        }
    }

    /** 立即上传当前缓冲（设置页按钮也走这里）。返回结果说明。 */
    public static String flushNow() {
        try { return flush(); } catch (Throwable t) { status = "上传出错 " + t; return status; }
    }

    private static synchronized String flush() throws Exception {
        if (appCtx == null) return "未初始化";
        if (!configured()) { status = "未配置 GitHub 仓库/token"; return status; }
        String body;
        synchronized (BUF) {
            if (BUF.length() == 0) { status = "暂无新日志"; return status; }
            body = BUF.toString();
            BUF.setLength(0);
        }
        SharedPreferences sp = appCtx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        String owner = sp.getString("owner", "").trim();
        String repo = sp.getString("repo", "").trim();
        String token = sp.getString("token", "").trim();
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        String path = "logs/" + stamp + "_" + Build.MODEL.replaceAll("[^A-Za-z0-9]", "") + ".txt";
        String header = "上滑 日志 " + stamp + " 机型 " + Build.MODEL + " Android " + Build.VERSION.RELEASE + "\n";
        JSONObject req = new JSONObject();
        req.put("message", "log " + stamp);
        req.put("content", Base64.encodeToString((header + body).getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP));
        HttpURLConnection c = (HttpURLConnection) new URL(
                "https://api.github.com/repos/" + owner + "/" + repo + "/contents/" + path).openConnection();
        c.setRequestMethod("PUT");
        c.setConnectTimeout(10000);
        c.setReadTimeout(20000);
        c.setRequestProperty("Authorization", "Bearer " + token);
        c.setRequestProperty("Accept", "application/vnd.github+json");
        c.setRequestProperty("User-Agent", "shanghua-app");
        c.setDoOutput(true);
        OutputStream os = c.getOutputStream();
        os.write(req.toString().getBytes(StandardCharsets.UTF_8));
        os.close();
        int code = c.getResponseCode();
        if (code == 201 || code == 200) {
            lastOkAt = System.currentTimeMillis();
            status = "已上传 " + path;
            Diag.pruneLocalLogs();   // v13.0: 上传成功清本地日志，只留最近 2 条
            pruneRemote(owner, repo, token);   // v17.51: 远程 logs/ 只留最新 20 个，批量一次提交删除
            return status;
        }
        // 失败把日志放回缓冲，下轮重试
        synchronized (BUF) { BUF.insert(0, body); }
        status = "上传失败 HTTP " + code + "（检查仓库名/token 权限）";
        return status;
    }

    /**
     * v17.51: 远程日志自动清理。上传成功后每 5 分钟最多检查一次：
     * 列 logs/ 文件，按文件名排序只留最新 20 个，其余用 Git Data API
     * 一次提交批量删除（tree 里 sha=null）。失败只记状态，不影响上传，
     * 下个周期重试。只删 logs/ 下文件，不动仓库其他内容。
     */
    private static void pruneRemote(String owner, String repo, String token) {
        long now = System.currentTimeMillis();
        if (now - lastPruneAt < PRUNE_EVERY_MS) return;
        lastPruneAt = now;
        try {
            String base = "https://api.github.com/repos/" + owner + "/" + repo;
            String[] list = request("GET", base + "/contents/logs", token, null);
            if (!"200".equals(list[0])) return;
            JSONArray arr = new JSONArray(list[1]);
            List<String> names = new ArrayList<String>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null || !"file".equals(o.optString("type"))) continue;
                String name = o.optString("name");
                if (name != null && !name.isEmpty()) names.add(name);
            }
            if (names.size() <= KEEP_REMOTE) return;
            Collections.sort(names);
            List<String> drop = names.subList(0, names.size() - KEEP_REMOTE);

            String[] ref = request("GET", base + "/git/refs/heads/main", token, null);
            if (!"200".equals(ref[0])) return;
            String headSha = new JSONObject(ref[1]).getJSONObject("object").getString("sha");
            String[] commit = request("GET", base + "/git/commits/" + headSha, token, null);
            if (!"200".equals(commit[0])) return;
            String treeSha = new JSONObject(commit[1]).getJSONObject("tree").getString("sha");

            JSONArray treeArr = new JSONArray();
            for (String name : drop) {
                JSONObject e = new JSONObject();
                e.put("path", "logs/" + name);
                e.put("mode", "100644");
                e.put("type", "blob");
                e.put("sha", JSONObject.NULL);
                treeArr.put(e);
            }
            JSONObject treeReq = new JSONObject();
            treeReq.put("base_tree", treeSha);
            treeReq.put("tree", treeArr);
            String[] tree = request("POST", base + "/git/trees", token, treeReq.toString());
            if (!"201".equals(tree[0])) return;
            String newTreeSha = new JSONObject(tree[1]).getString("sha");

            JSONObject commitReq = new JSONObject();
            commitReq.put("message", "清理旧日志，只保留最新" + KEEP_REMOTE + "个");
            commitReq.put("tree", newTreeSha);
            commitReq.put("parents", new JSONArray().put(headSha));
            String[] newCommit = request("POST", base + "/git/commits", token, commitReq.toString());
            if (!"201".equals(newCommit[0])) return;
            String newCommitSha = new JSONObject(newCommit[1]).getString("sha");

            JSONObject refReq = new JSONObject();
            refReq.put("sha", newCommitSha);
            refReq.put("force", false);
            String[] upd = request("PATCH", base + "/git/refs/heads/main", token, refReq.toString());
            if ("200".equals(upd[0])) {
                status = status + "；已清理远程旧日志 " + drop.size() + " 个";
            }
            // PATCH 失败多半是期间又有新日志上传导致 head 变化，下个周期重试即可
        } catch (Throwable ignored) {
            // 清理失败不影响日志上传
        }
    }

    /** 返回 {HTTP 状态码, 响应体}。 */
    private static String[] request(String method, String url, String token, String json) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(10000);
        c.setReadTimeout(20000);
        c.setRequestProperty("Authorization", "Bearer " + token);
        c.setRequestProperty("Accept", "application/vnd.github+json");
        c.setRequestProperty("User-Agent", "shanghua-app");
        if (json != null) {
            c.setDoOutput(true);
            OutputStream os = c.getOutputStream();
            os.write(json.getBytes(StandardCharsets.UTF_8));
            os.close();
        }
        int code = c.getResponseCode();
        InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String body = "";
        if (is != null) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            is.close();
            body = new String(bos.toByteArray(), StandardCharsets.UTF_8);
        }
        return new String[]{String.valueOf(code), body};
    }
}
