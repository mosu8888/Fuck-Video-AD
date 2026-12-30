package com.sanhe.sv.net;

import com.sanhe.sv.model.Item;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * v3.5: recognises a shared video link on the clipboard (抖音 / 快手 / B站, including short links and
 * share captions), resolves it to a playable Item. Blocking — call from a worker thread.
 */
public final class ClipLink {
    private ClipLink() {}

    public static final class Found {
        public String platform = "";   // "dy" | "ks" | "bv"
        public String id = "";         // empty when the text only carried a short link
        public String url = "";        // what was matched in the text
    }

    private static final String UA_DESKTOP = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36";
    private static final String UA_IPHONE = "Mozilla/5.0 (iPhone; CPU iPhone OS 16_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/16.0 Mobile/15E148 Safari/604.1";

    private static final Pattern P_DY_ID = Pattern.compile("(?:douyin\\.com|iesdouyin\\.com)/(?:share/)?(?:video|note)/(\\d{8,})");
    private static final Pattern P_DY_MODAL = Pattern.compile("douyin\\.com/[^\\s]*[?&](?:modal_id|vid)=(\\d{8,})");
    private static final Pattern P_DY_SHORT = Pattern.compile("https?://v\\.douyin\\.com/[A-Za-z0-9_\\-]+");
    private static final Pattern P_BV_ID = Pattern.compile("bilibili\\.com/video/(BV[0-9A-Za-z]{10})");
    private static final Pattern P_BV_SHORT = Pattern.compile("https?://b23\\.tv/[0-9A-Za-z]+");
    private static final Pattern P_KS_ID = Pattern.compile("kuaishou\\.com/(?:short-video|fw/photo)/([A-Za-z0-9_\\-]{6,})");
    private static final Pattern P_KS_SHORT = Pattern.compile("https?://(?:v\\.kuaishou\\.com|v\\.m\\.chenzhongtech\\.com)/[A-Za-z0-9_\\-]+");

    /** Finds the first supported video link in a piece of text; null when there is none. */
    public static Found detect(String text) {
        if (text == null) return null;
        String t = text.trim();
        if (t.isEmpty() || t.length() > 4000) return null;
        Found f = new Found();
        Matcher m = P_DY_ID.matcher(t);
        if (m.find()) { f.platform = "dy"; f.id = m.group(1); f.url = m.group(); return f; }
        m = P_DY_MODAL.matcher(t);
        if (m.find()) { f.platform = "dy"; f.id = m.group(1); f.url = m.group(); return f; }
        m = P_DY_SHORT.matcher(t);
        if (m.find()) { f.platform = "dy"; f.url = m.group(); return f; }
        m = P_BV_ID.matcher(t);
        if (m.find()) { f.platform = "bv"; f.id = m.group(1); f.url = m.group(); return f; }
        m = P_BV_SHORT.matcher(t);
        if (m.find()) { f.platform = "bv"; f.url = m.group(); return f; }
        m = P_KS_ID.matcher(t);
        if (m.find()) { f.platform = "ks"; f.id = m.group(1); f.url = m.group(); return f; }
        m = P_KS_SHORT.matcher(t);
        if (m.find()) { f.platform = "ks"; f.url = m.group(); return f; }
        return null;
    }

    /** Resolves the link to a playable Item, or null when it cannot be opened. */
    public static Item resolve(Found f) {
        if (f == null || f.platform == null || f.platform.isEmpty()) return null;
        try {
            String id = f.id == null ? "" : f.id;
            if (id.isEmpty()) {
                String fin = expand(f.url, 4);
                Found g = detect(fin);
                if (g != null && g.platform.equals(f.platform) && g.id != null && !g.id.isEmpty()) id = g.id;
            }
            if (id.isEmpty()) return null;
            if ("dy".equals(f.platform)) return resolveDy(id);
            if ("ks".equals(f.platform)) return resolveKs(id);
            if ("bv".equals(f.platform)) return resolveBv(id);
        } catch (Throwable ignored) {}
        return null;
    }

    /** Follows a short link's redirects; returns the final absolute url (or the original when nothing moved). */
    private static String expand(String url, int hops) {
        String cur = url;
        for (int i = 0; i < hops; i++) {
            try {
                Http.Resp r = Http.getNoRedirect(cur, Http.map("User-Agent", UA_DESKTOP, "Accept", "text/html,application/xhtml+xml,*/*"));
                String next = "";
                if (r.code >= 300 && r.code < 400) {
                    next = r.headers.get("location");
                    if (next == null) next = "";
                } else if (r.code == 200 && r.body != null) {
                    // some short links answer 200 with a JS / meta bounce
                    Matcher mm = Pattern.compile("(?i)fetch\\(\"([^\"]+)\"\\)").matcher(r.body);
                    if (mm.find()) next = mm.group(1);
                }
                next = next == null ? "" : next.trim();
                if (next.isEmpty()) break;
                if (next.startsWith("//")) next = "https:" + next;
                else if (next.startsWith("/")) {
                    try { URL u = new URL(cur); next = u.getProtocol() + "://" + u.getHost() + next; } catch (Throwable ignored) {}
                }
                if (!(next.startsWith("http://") || next.startsWith("https://"))) break;
                if (next.equals(cur)) break;
                cur = next;
            } catch (Throwable t) { break; }
        }
        return cur;
    }

    // ---------------- 抖音 ----------------

    private static Item resolveDy(String id) {
        try {
            Http.Resp r = Http.get("https://www.iesdouyin.com/share/video/" + id + "/",
                    Http.map("User-Agent", UA_IPHONE, "Accept", "text/html,application/xhtml+xml"));
            if (r.code != 200 || r.body == null) return null;
            String body = r.body;
            int at = body.indexOf("_ROUTER_DATA");
            if (at < 0) return null;
            int s = body.indexOf('{', at);
            if (s < 0) return null;
            String json = braceJson(body, s);
            if (json == null) return null;
            JSONObject root = new JSONObject(json);
            JSONObject ld = root.optJSONObject("loaderData");
            if (ld == null) return null;
            JSONObject pg = null;
            JSONObject a = null;
            for (java.util.Iterator<String> ks = ld.keys(); ks.hasNext(); ) {
                JSONObject o = ld.optJSONObject(ks.next());
                if (o == null) continue;
                JSONObject vr = o.optJSONObject("videoInfoRes");
                if (vr == null) continue;
                JSONArray il = vr.optJSONArray("item_list");
                JSONObject first = il == null ? null : il.optJSONObject(0);
                if (first != null) { pg = o; a = first; break; }
            }
            if (a == null) return null;
            Item it = DouyinApi.parseAweme(a);
            if (it == null) return null;
            if (it.id == null || it.id.isEmpty()) it.id = id;
            return it;
        } catch (Throwable t) { return null; }
    }

    /** Balanced { ... } block starting at s (string-literal aware). */
    private static String braceJson(String body, int s) {
        int depth = 0;
        boolean inStr = false;
        for (int i = s; i < body.length(); i++) {
            char ch = body.charAt(i);
            if (inStr) {
                if (ch == '\\') { i++; continue; }
                if (ch == '"') inStr = false;
                continue;
            }
            if (ch == '"') { inStr = true; continue; }
            if (ch == '{') depth++;
            else if (ch == '}') {
                depth--;
                if (depth == 0) return body.substring(s, i + 1);
            }
        }
        return null;
    }

    // ---------------- 快手 ----------------

    private static Item resolveKs(String id) {
        try {
            String url = new KsApi().refreshUrl(id);
            if (url == null || url.isEmpty()) return null;
            Item it = new Item();
            it.platform = "ks";
            it.id = id;
            it.playUrl = url;
            it.title = "";
            it.author = "";
            return it;
        } catch (Throwable t) { return null; }
    }

    // ---------------- B站 ----------------

    private static Item resolveBv(String bvid) {
        try {
            JSONObject data = null;
            java.util.Map<String, String> headers = Http.map("User-Agent", BiliApi.UA, "Referer", BiliApi.REFERER);
            String ck = BiliApi.guestCookie();
            if (ck != null && !ck.isEmpty()) headers.put("Cookie", ck);
            Http.Resp r = Http.get("https://api.bilibili.com/x/web-interface/view?bvid=" + bvid, headers);
            if (r.code == 200 && r.body != null) {
                JSONObject d = new JSONObject(r.body);
                if (d.optInt("code", -1) == 0) data = d.optJSONObject("data");
            }
            if (data == null) return null;
            long cid = data.optLong("cid", 0);
            if (cid <= 0) return null;
            String u = BiliApi.playUrl(bvid, cid);
            if (u == null || u.isEmpty()) return null;
            Item it = new Item();
            it.platform = "bv";
            it.id = bvid;
            it.title = BiliApi.plain(data.optString("title", ""));
            it.durationSec = data.optInt("duration", 0);
            it.coverUrl = data.optString("pic", "");
            JSONObject owner = data.optJSONObject("owner");
            if (owner != null) {
                it.author = owner.optString("name", "");
                it.avatarUrl = owner.optString("face", "");
                it.authorId = String.valueOf(owner.optLong("mid", 0));
            }
            JSONObject stat = data.optJSONObject("stat");
            if (stat != null) {
                it.diggCount = stat.optLong("like", -1);
                it.commentCount = stat.optLong("reply", -1);
                it.playCount = stat.optLong("view", -1);
            }
            it.extra = String.valueOf(cid);
            it.playUrl = u;
            return it;
        } catch (Throwable t) { return null; }
    }
}
