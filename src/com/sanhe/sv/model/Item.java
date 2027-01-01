package com.sanhe.sv.model;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** One video in a feed. */
public class Item {
    public String platform = "";   // "dy" | "ks" | "xhs"
    public String id = "";
    public String title = "";
    public String author = "";
    public String authorId = "";   // platform author identity (v2.5): dy sec_uid (or "uid:..."), ks user id
    public String playUrl = "";
    public String coverUrl = "";
    public String avatarUrl = "";   // author avatar (v2.2)
    public long diggCount = -1;
    public long commentCount = -1;
    public String topics = "";     // comma separated hashtags (no #)
    public String xsecToken = "";  // xhs only
    public String extra = "";      // platform specific (e.g. xhs video backup url; dylive: lower-quality HLS urls, one per line)
    public String badge = "";      // v3.2 dylive only: e.g. "原画 1080P · 2.3万人在看"
    public String viewers = "";    // v3.4 live only: e.g. "2.3万人在看" (shown above 很赞)
    public String quality = "";    // v3.4 live only: e.g. "原画 1080P" (shown above 看直播/看视频)
    public String qualityList = ""; // v5.0 live only: "\n"-separated tier names matching playUrl + extra lines (for the quality switch)
    public String lines = "";       // v6.3: quality lines JSON (see net.Quality) — 多条播放线路，每线路内已按清晰度去重
    // v3.3: search-result card info (B站 search list; not persisted)
    public int durationSec = 0;
    // v17.0: 腾讯视频会员内容的试看时长（秒）。>0 表示这条服务端只发了试看片段，播完要提示并可自动切下一条。
    public int previewSec = 0;
    public long createTime = 0;     // v6.7: 发布时间（秒，0=未知），作者主页宫格角标用
    public boolean isTop = false;   // v6.7: 作者置顶作品
    public long playCount = -1;
    public long danmakuCount = -1;

    // v16.5: 图文笔记。images 为空 = 视频；非空 = 图文（看 images 里的图，没有视频可播）。
    public List<String> images = new ArrayList<>();
    public int imageIndex = 0;      // 当前展示到第几张（0 起）

    /** v16.5: 是不是图文笔记。 */
    public boolean isImageNote() { return images != null && !images.isEmpty(); }

    public List<String> topicList() {
        List<String> out = new ArrayList<>();
        if (topics == null) return out;
        for (String t : topics.split(",")) if (!t.trim().isEmpty()) out.add(t.trim().toLowerCase());
        return out;
    }

    public JSONObject toJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("platform", platform); o.put("id", id);
            if (previewSec > 0) o.put("previewSec", previewSec); o.put("title", title); o.put("author", author);
            o.put("playUrl", playUrl); o.put("coverUrl", coverUrl); o.put("avatarUrl", avatarUrl); o.put("authorId", authorId); o.put("diggCount", diggCount);
            o.put("commentCount", commentCount); o.put("topics", topics); o.put("xsecToken", xsecToken);
            o.put("extra", extra); o.put("badge", badge); o.put("viewers", viewers); o.put("quality", quality);
            if (qualityList != null && !qualityList.isEmpty()) o.put("qualityList", qualityList);
            if (lines != null && !lines.isEmpty()) o.put("lines", lines);
            if (images != null && !images.isEmpty()) {
                JSONArray ia = new JSONArray();
                for (String u : images) ia.put(u);
                o.put("images", ia);
                o.put("imageIndex", imageIndex);
            }
            return o;
        } catch (Exception e) { return new JSONObject(); }
    }

    public static Item fromJson(JSONObject o) {
        Item it = new Item();
        it.platform = o.optString("platform"); it.id = o.optString("id"); it.title = o.optString("title");
        it.author = o.optString("author"); it.playUrl = o.optString("playUrl"); it.coverUrl = o.optString("coverUrl"); it.avatarUrl = o.optString("avatarUrl"); it.authorId = o.optString("authorId");
        it.diggCount = o.optLong("diggCount", -1); it.commentCount = o.optLong("commentCount", -1);
        it.topics = o.optString("topics"); it.xsecToken = o.optString("xsecToken"); it.extra = o.optString("extra"); it.badge = o.optString("badge"); it.viewers = o.optString("viewers"); it.quality = o.optString("quality"); it.qualityList = o.optString("qualityList"); it.lines = o.optString("lines");
        JSONArray ia = o.optJSONArray("images");
        if (ia != null) for (int i = 0; i < ia.length(); i++) {
            String u = ia.optString(i, "");
            if (u != null && !u.isEmpty()) it.images.add(u);
        }
        it.imageIndex = o.optInt("imageIndex", 0);
        it.previewSec = o.optInt("previewSec", 0);
        return it;
    }

    public static Item fromJson(JSONArray a) throws Exception { return fromJson(a.getJSONObject(0)); }

    public String key() { return platform + ":" + id; }
}
