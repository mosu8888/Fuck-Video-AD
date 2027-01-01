package com.sanhe.sv.model;

import java.util.Locale;

/**
 * v6.7: 作者主页资料（作者作品列表页顶部的资料区用）。
 * 字段取不到时保持默认值（null / -1 / 空串），界面只显示拿得到的项。
 */
public class AuthorProfile {
    public String platform = "";
    public String nickname = "";
    public String accountLabel = "";     // 抖音号 / 快手号 / 小红书号 / UID
    public String accountId = "";
    public String avatar = "";
    public String cover = "";
    public String signature = "";
    public String ipLocation = "";       // 例如 广东
    public String gender = "";           // 男 / 女 / 空
    public int age = -1;
    public long likes = -1;              // 获赞
    public long following = -1;          // 关注
    public long followers = -1;          // 粉丝
    public long works = -1;              // 作品数
    public long likedCount = -1;         // 喜欢数
    public String verify = "";           // 认证信息
    public boolean loaded = false;       // 资料接口是否成功返回

    /** 8.1万 / 3.7万 / 1.2亿 / 15 —— 与抖音主页一致的缩写（去尾零：8.0万 -> 8万）。 */
    public static String fmtCount(long n) {
        if (n < 0) return "";
        if (n >= 100000000L) return trim(n / 100000000f) + "亿";
        if (n >= 10000L) return trim(n / 10000f) + "万";
        return String.valueOf(n);
    }

    private static String trim(float v) {
        String s = String.format(Locale.US, "%.1f", v);
        if (s.endsWith(".0")) s = s.substring(0, s.length() - 2);
        return s;
    }

    /** 300 -> 300；36700 -> 3.7万（作品/喜欢 tab 用，10万以下直接显示数字）。 */
    public static String fmtPlain(long n) {
        if (n < 0) return "";
        if (n >= 10000L) return fmtCount(n);
        return String.valueOf(n);
    }

    /** "7小时前" / "3天前" / "2026-12-01" —— 发布时间角标。createTime 秒；<=0 返回空串。 */
    public static String fmtTime(long createTimeSec) {
        if (createTimeSec <= 0) return "";
        long now = System.currentTimeMillis() / 1000L;
        long d = now - createTimeSec;
        if (d < 0) d = 0;
        if (d < 60) return "刚刚";
        if (d < 3600) return (d / 60) + "分钟前";
        if (d < 86400) return (d / 3600) + "小时前";
        if (d < 86400L * 30) return (d / 86400) + "天前";
        try {
            java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US);
            return f.format(new java.util.Date(createTimeSec * 1000L));
        } catch (Throwable t) { return ""; }
    }
}
