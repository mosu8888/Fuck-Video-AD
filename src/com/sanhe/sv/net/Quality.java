package com.sanhe.sv.net;

import com.sanhe.sv.model.Item;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * v6.3: 清晰度菜单的数据模型 —— 按「线路」分组，每组内按分辨率去重。
 *
 * 之前直播把 HLS 和 FLV 两路档位的名字直接拼成一个列表，菜单里整组出现两遍。
 * 现在每个来源是一条线路（线路一 / 线路二 …），同一线路里相同分辨率只留第一个（高码率在前），
 * 菜单顶部给线路切换，下面只列当前线路的清晰度。
 */
public final class Quality {
    private Quality() {}

    public static final class Option {
        public final String label;
        public final String url;
        public Option(String label, String url) { this.label = label == null ? "" : label; this.url = url == null ? "" : url; }
    }

    public static final class Line {
        public String name = "";
        public final List<Option> options = new ArrayList<Option>();
    }

    public static Line newLine(String name) {
        Line l = new Line();
        l.name = name == null ? "" : name;
        return l;
    }

    private static final Pattern RES = Pattern.compile("(\\d{3,4})\\s*[pP]");

    /** 归一化清晰度：带分辨率数字的取分辨率（"超清720P" -> "720p"），否则取去掉空格的文字。 */
    public static String key(String label) {
        if (label == null) return "";
        String s = label.trim();
        Matcher m = RES.matcher(s);
        if (m.find()) return m.group(1) + "p";
        return s.toLowerCase().replace(" ", "").replace("_", "");
    }

    /** 往一条线路里加一档；地址为空 / 该线路已有同清晰度（或同地址）时忽略，返回是否加进去。 */
    public static boolean add(Line line, String label, String url) {
        if (line == null) return false;
        if (url == null) return false;
        url = url.trim();
        if (url.isEmpty()) return false;
        if (!(url.startsWith("http://") || url.startsWith("https://"))) return false;
        String k = key(label);
        for (Option o : line.options) {
            if (o.url.equals(url)) return false;
            if (!k.isEmpty() && key(o.label).equals(k)) return false;
        }
        line.options.add(new Option(label == null ? "" : label.trim(), url));
        return true;
    }

    public static String cnNum(int i) {
        String[] n = {"一", "二", "三", "四", "五", "六", "七", "八", "九", "十"};
        return i >= 0 && i < n.length ? "线路" + n[i] : "线路" + (i + 1);
    }

    public static String encode(List<Line> ls) {
        if (ls == null || ls.isEmpty()) return "";
        try {
            JSONArray arr = new JSONArray();
            for (Line l : ls) {
                if (l == null || l.options.isEmpty()) continue;
                JSONObject o = new JSONObject();
                o.put("n", l.name);
                JSONArray ts = new JSONArray();
                for (Option op : l.options) { JSONArray t = new JSONArray(); t.put(op.label); t.put(op.url); ts.put(t); }
                o.put("t", ts);
                arr.put(o);
            }
            return arr.length() == 0 ? "" : arr.toString();
        } catch (Throwable t) { return ""; }
    }

    public static List<Line> decode(String json) {
        List<Line> out = new ArrayList<Line>();
        if (json == null || json.trim().isEmpty()) return out;
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                Line l = newLine(o.optString("n", ""));
                JSONArray ts = o.optJSONArray("t");
                if (ts != null) for (int k = 0; k < ts.length(); k++) {
                    JSONArray t = ts.optJSONArray(k);
                    if (t == null || t.length() < 2) continue;
                    add(l, t.optString(0, ""), t.optString(1, ""));
                }
                if (!l.options.isEmpty()) out.add(l);
            }
        } catch (Throwable ignored) {}
        for (int i = 0; i < out.size(); i++) if (out.get(i).name == null || out.get(i).name.isEmpty()) out.get(i).name = cnNum(i);
        return out;
    }

    /**
     * 取一条视频 / 直播间的线路列表。
     * 直播：优先用解析时存好的线路（Item.lines）；老数据只有 playUrl + extra + qualityList 时按单线路还原。
     * 点播：B站多 CDN 备用线路分成多条线路，其它平台按清晰度档位排成一条线路。
     */
    public static List<Line> of(Item it, boolean live) {
        List<Line> out = new ArrayList<Line>();
        if (it == null) return out;
        List<Line> stored = decode(it.lines);
        if (!stored.isEmpty()) return stored;
        if (live) {
            Line l = newLine(cnNum(0));
            add(l, it.quality == null || it.quality.isEmpty() ? "直播" : it.quality, it.playUrl);
            String[] labels = it.qualityList == null ? new String[0] : it.qualityList.split("\n");
            String[] extra = it.extra == null ? new String[0] : it.extra.split("\n");
            for (int i = 0; i < extra.length; i++) {
                String lab = (i + 1 < labels.length) ? labels[i + 1] : ("清晰度" + (i + 2));
                add(l, lab, extra[i]);
            }
            if (!l.options.isEmpty()) out.add(l);
            return out;
        }
        List<String> urls = MediaUrls.playOrder(it);
        if (urls.isEmpty() && it.playUrl != null && !it.playUrl.isEmpty()) urls.add(it.playUrl);
        if ("bv".equals(it.platform)) {
            // 主线路 + 每条备用 CDN 各算一条线路（同画质，只换线路）
            String lab = (it.quality == null || it.quality.isEmpty()) ? "高清" : it.quality;
            for (int i = 0; i < urls.size(); i++) {
                Line l = newLine(cnNum(i));
                add(l, lab, urls.get(i));
                if (!l.options.isEmpty()) out.add(l);
            }
            return out;
        }
        Line l = newLine(cnNum(0));
        for (String u : urls) {
            String lab = "原画";
            if ("dy".equals(it.platform) && u != null && u.contains("/aweme/v1/play/")) {
                String ratio = DouyinApi.queryParam(u, "ratio");
                if ("1080p".equals(ratio)) lab = "1080P";
                else if ("720p".equals(ratio)) lab = "720P";
                else if ("540p".equals(ratio)) lab = "540P";
                else lab = "原画";
            } else if (it.quality != null && !it.quality.isEmpty()) lab = it.quality;
            add(l, lab, u);
        }
        if (!l.options.isEmpty()) out.add(l);
        return out;
    }
}
