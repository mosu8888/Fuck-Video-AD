package com.sanhe.sv.model;

public class Comment {
    public String author = "";
    public String text = "";
    public long likes = 0;
    public Comment() {}
    public Comment(String author, String text, long likes) { this.author = author; this.text = text; this.likes = likes; }
}
