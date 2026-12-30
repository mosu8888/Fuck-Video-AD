package com.sanhe.sv.model;

public class Comment {
    public String author = "";
    public String text = "";
    public long likes = 0;
    public String avatarUrl = "";        // v5.6: commenter avatar (may be empty)
    public Comment() {}
    public Comment(String author, String text, long likes) { this.author = author; this.text = text; this.likes = likes; }
    public Comment(String author, String text, long likes, String avatarUrl) { this.author = author; this.text = text; this.likes = likes; this.avatarUrl = avatarUrl == null ? "" : avatarUrl; }
}
