package com.sanhe.sv.net;

/** v6.2: 带「需要登录」标记的通用信息流错误（微博 / X 共用），FeedManager 据此显示「重新登录」按钮。 */
public class FeedError extends Exception {
    public final boolean needLogin;
    public FeedError(String msg, boolean needLogin) {
        super(msg);
        this.needLogin = needLogin;
    }
}
