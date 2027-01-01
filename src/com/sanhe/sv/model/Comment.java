package com.sanhe.sv.model;

public class Comment {
    public String author = "";
    public String text = "";
    public long likes = 0;
    public String avatarUrl = "";        // v5.6: commenter avatar (may be empty)
    public String authorId = "";         // v6.7: 评论者的作者 id（抖音 sec_uid / 快手 authorId），点评论者头像或名字进作者主页用
    public Comment() {}
    public Comment(String author, String text, long likes) { this.author = author; this.text = text; this.likes = likes; }
    public Comment(String author, String text, long likes, String avatarUrl) { this.author = author; this.text = text; this.likes = likes; this.avatarUrl = avatarUrl == null ? "" : avatarUrl; }
}
