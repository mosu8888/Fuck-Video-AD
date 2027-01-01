package com.sanhe.sv.ui;

/** Small bridge so dialogs can reuse the same friendly error text as the feed. */
public class FeedManagerMessages {
    public static String friendly(Throwable t) {
        String m = t == null ? "" : (t.getMessage() == null ? "" : t.getMessage());
        if (m.contains("小红书")) return m;
        if (t instanceof java.net.UnknownHostException || t instanceof java.net.ConnectException) return "网络连不上，请检查网络后重试";
        if (t instanceof java.net.SocketTimeoutException) return "网络超时了，点这里重试";
        if (t instanceof org.json.JSONException) return "数据解析失败，点这里重试";
        return "加载失败：" + (m.isEmpty() ? (t == null ? "未知错误" : t.getClass().getSimpleName()) : m);
    }
}
