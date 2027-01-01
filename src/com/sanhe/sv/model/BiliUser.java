package com.sanhe.sv.model;

/** v4.0: one UP主 card from B站 user search (search_type=bili_user). */
public class BiliUser {
    public long mid = 0;
    public String name = "";
    public String face = "";       // avatar url (https)
    public long fans = -1;
    public long videos = -1;
    public String sign = "";       // 签名 / 简介
    public String verify = "";     // 认证说明 ("" when none)
}
