package com.sanhe.sv.net;

import com.sanhe.sv.diag.Diag;
import com.sanhe.sv.model.Item;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * v16.9: 腾讯视频源（游客，走网页公开接口，不登录）。
 *
 * 1) 推荐流：POST https://pbaccess.video.qq.com/trpc.vector_layout.page_view.PageService/getPage
 *    这是 v.qq.com 网页版自己用的接口，返回 CardList，卡片里的 params 带 vid / title / 封面 / 时长。
 * 2) 播放地址：https://vv.video.qq.com/getinfo?vids=VID&platform=101001&charge=0&otype=json&defn=SHD
 *    返回 vl.vi[0] 的 fn + ul.ui[0].url + fvkey，拼成 mp4 直链（Range 请求返回 206 / video/mp4）。
 *    直链带时效，过期后由 UrlRefresh 重新解析。
 * 3) quality_list 里给出 hd/shd 等多档，供清晰度菜单切换。
 *
 * 只走公开网页接口，不携带登录 Cookie。
 */
public final class TxApi {
    public static final String PLATFORM = "tx";
    public static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";
    public static final String REFERER = "https://v.qq.com/";
    private static final String PAGE = "https://pbaccess.video.qq.com/trpc.vector_layout.page_view.PageService/getPage?video_appid=3000010&vversion_platform=2&vdevice_guid=";
    private static final String INFO = "https://vv.video.qq.com/getinfo?platform=101001&charge=0&otype=json&sdtfrom=v1010&defn=shd&vids=";

    /** 首页频道（100101=首页，100113=电视剧，100173=电影，100109=综艺，100119=动漫） */
    public static String channel = "100101";

    private static final String GUID = (UUID.randomUUID().toString().replace("-", "") + "00000000").substring(0, 11) + "nnel1";

    private int seenCount = 0;

    /** 推荐流：网页 getPage 接口。 */
    public List<Item> feed() throws Exception {
        String body = fetchPage(0);
        List<Item> list = parsePage(body);
        if (list.isEmpty() && !"100101".equals(channel)) {
            list = parsePage(fetchPage(1));
        }
        if (list.isEmpty()) throw new Exception("腾讯视频没有拿到推荐内容");
        return list;
    }

    private String fetchPage(int pageIdx) throws Exception {
        JSONObject params = new JSONObject();
        params.put("page_id", channel);
        params.put("page_type", "channel");
        params.put("new_mark_label_enabled", "1");

        JSONObject bypassParams = new JSONObject();
        bypassParams.put("platform_id", "2");
        bypassParams.put("caller_id", "3000010");
        bypassParams.put("data_mode", "default");
        bypassParams.put("user_mode", "default");
        bypassParams.put("specified_strategy", "");

        JSONObject bypass = new JSONObject();
        bypass.put("params", bypassParams);
        bypass.put("scene", "channel");
        bypass.put("app_version", "11.0");
        bypass.put("abtest_bypass_id", GUID);

        JSONObject post = new JSONObject();
        post.put("page_context", JSONObject.NULL);
        post.put("page_params", params);
        post.put("page_bypass_params", bypass);
        if (pageIdx > 0) post.put("page_context", new JSONObject());

        Http.Resp r = Http.post(PAGE + GUID, Http.map(
                "User-Agent", UA,
                "Referer", REFERER,
                "Origin", "https://v.qq.com",
                "Content-Type", "application/json"), post.toString());
        if (r.code != 200) throw new Exception("腾讯视频接口 HTTP " + r.code);
        return r.body;
    }

    /** 解析 getPage 的 CardList，抽出带 vid 的视频卡片。 */
    public List<Item> parsePage(String body) {
        List<Item> out = new ArrayList<>();
        if (body == null || body.isEmpty()) return out;
        try {
            JSONObject root = new JSONObject(body);
            JSONObject data = root.optJSONObject("data");
            if (data == null) return out;
            JSONArray cards = data.optJSONArray("CardList");
            if (cards != null) {
                for (int i = 0; i < cards.length(); i++) {
                    JSONObject card = cards.optJSONObject(i);
                    if (card != null) collect(card, out);
                }
            } else {
                collect(data, out);
            }
        } catch (Throwable t) {
            try { Diag.dlog("tx", "feed", "parse failed " + t); } catch (Throwable ignored) {}
        }
        return out;
    }

    private void collect(Object node, List<Item> out) {
        if (node == null) return;
        if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) collect(a.opt(i), out);
            return;
        }
        if (!(node instanceof JSONObject)) return;
        JSONObject o = (JSONObject) node;
        String type = o.optString("type", "");
        JSONObject p = o.optJSONObject("params");
        // v17.7: 广告过滤 —— 带广告字段的卡片一律跳过（页游/手游广告，如「打金传奇」）
        if (o.has("ad_action") || o.has("ad_title") || o.has("advertiser_name")) return;
        if (p != null && (p.has("ad_action") || p.has("ad_title") || p.has("advertiser_name")
                || p.has("ad_type") || p.has("advertiser_url") || p.has("third_click_urls"))) return;
        // v17.7: pc_carousel 整卡不要，但里面 children_list.list 里是正常内容，要递归继续找；
        // ad_list 是广告列表，整块丢掉。
        if (type.startsWith("pc_carousel")) {
            JSONObject ch = o.optJSONObject("children_list");
            if (ch != null) {
                Object list = ch.opt("list");
                if (list != null) collect(list, out);
            }
            return;
        }
        if (p != null) {
            String vid = p.optString("vid", "");
            if (!vid.isEmpty() && !vid.startsWith("ad_") && !looksLikeAd(p)) {
                addItem(p, out);
            }
        }

        java.util.Iterator<String> it = o.keys();
        while (it.hasNext()) {
            String k = it.next();
            if ("params".equals(k)) continue;
            if ("ad_list".equals(k)) continue;        // v17.7: 明确的广告列表
            Object v = o.opt(k);
            if (v instanceof JSONObject || v instanceof JSONArray) collect(v, out);
        }
    }

    /** v17.7: 标题看出是页游/引流广告的，直接丢掉（有些卡片不带 ad 字段但内容是广告）。 */
    private static boolean looksLikeAd(JSONObject p) {
        String t = p.optString("title", "");
        if (t.isEmpty()) t = p.optString("mz_title", "");
        if (t.isEmpty()) t = p.optString("title_pc", "");
        if (t.isEmpty()) t = p.optString("card_title", "");
        if (t.isEmpty()) return false;
        String[] bad = {"\u6253\u91d1", "\u4f20\u5947", "\u5143\u5b9d", "\u7206\u7387", "\u6ef4\u6c34",
                "\u5b98\u670d", "\u767e\u500d", "\u5343\u500d", "\u5168\u5c4f", "\u81ea\u52a8\u56de\u6536",
                "\u624b\u6e38", "\u6e38\u620f", "\u4e0a\u7ebf", "\u653b\u57ce", "\u795e\u88c5"};
        for (String b : bad) if (t.contains(b)) return true;
        return false;
    }

    private void addItem(JSONObject p, List<Item> out) {
        String vid = p.optString("vid", "");
        if (vid.isEmpty()) return;
        for (Item e : out) if (vid.equals(e.id)) return;
        Item it = new Item();
        it.platform = PLATFORM;
        it.id = vid;
        String title = p.optString("title", "");
        if (title.isEmpty()) title = p.optString("mz_title", "");
        if (title.isEmpty()) title = p.optString("title_pc", "");
        it.title = title;
        String cover = p.optString("image_url", "");
        if (cover.isEmpty()) cover = p.optString("pic_1080x607", "");
        if (cover.isEmpty()) cover = p.optString("pic_750x422", "");
        if (cover.isEmpty()) cover = p.optString("pic_1280x720", "");
        it.coverUrl = cover;
        it.author = p.optString("area_name", "");
        if (it.author.isEmpty()) it.author = p.optString("advertiser_name", "");
        if (it.author.isEmpty()) it.author = "腾讯视频";
        String dur = p.optString("duration", "");
        try { it.durationSec = (int) (Long.parseLong(dur) / 1000L); } catch (Throwable ignored) {}
        it.extra = "vid=" + vid;
        out.add(it);
        seenCount++;
    }

    /** v17.0: 一次解析的结果。previewSec>0 表示服务端只给了试看片段（会员内容）。 */
    public static final class Play {
        public String url = "";
        public int previewSec = 0;
        public String fn = "";
    }


    /** v17.5: 剥掉腾讯接口的 "QZOutputJson=" 前缀与结尾分号，返回纯 JSON。 */
    private static String stripQZ(String body) {
        if (body == null) return "{}";
        String t = body.trim();
        if (t.startsWith("QZOutputJson=")) t = t.substring("QZOutputJson=".length());
        else if (t.startsWith("json=")) t = t.substring(5);
        t = t.trim();
        while (t.endsWith(";")) t = t.substring(0, t.length() - 1).trim();
        if (!t.startsWith("{")) {
            int i = t.indexOf('{');
            int k = t.lastIndexOf('}');
            if (i >= 0 && k > i) t = t.substring(i, k + 1);
        }
        return t;
    }

    /** 把 vid 解析成可播 mp4 直链（含 fn + fvkey）。失败返回 null。 */
    public static String resolve(String vid) {
        Play p = resolvePlay(vid);
        return p == null ? null : p.url;
    }

    /** v17.0: 解析并带出试看时长。 */
    public static Play resolvePlay(String vid) {
        if (vid == null || vid.isEmpty()) return null;
        try {
            Http.Resp r = Http.get(INFO + vid, Http.map("User-Agent", UA, "Referer", REFERER));
            if (r.code != 200) return null;
            // v17.5: 腾讯 getinfo 返回的是 "QZOutputJson={...};" —— 带 JS 变量前缀和结尾分号，
            // 直接 new JSONObject(body) 会抛异常导致拿不到播放地址（界面表现为「没拿到视频」）。
            JSONObject j = new JSONObject(stripQZ(r.body));
            JSONArray vi = j.optJSONObject("vl") == null ? null : j.optJSONObject("vl").optJSONArray("vi");
            if (vi == null || vi.length() == 0) {
                try { Diag.dlog("tx", "play", "no vi in getinfo body=" + com.sanhe.sv.diag.Diag.urlForLog(r.body == null ? "" : r.body.substring(0, Math.min(160, r.body.length())))); } catch (Throwable ignored) {}
                return null;
            }
            JSONObject v = vi.optJSONObject(0);
            if (v == null) return null;
            String fn = v.optString("fn", "");
            String vkey = v.optString("fvkey", "");
            if (vkey.isEmpty()) vkey = v.optString("vkey", "");
            JSONObject ul = v.optJSONObject("ul");
            JSONArray ui = ul == null ? null : ul.optJSONArray("ui");
            if (ui == null || ui.length() == 0) return null;
            String base = ui.optJSONObject(0) == null ? "" : ui.optJSONObject(0).optString("url", "");
            if (base.isEmpty() || fn.isEmpty() || vkey.isEmpty()) return null;
            Play out = new Play();
            out.url = base + fn + "?vkey=" + vkey;
            try { Diag.log("Tx", "resolve " + vid + " fn=" + fn + " base=" + (base.length() > 40 ? base.substring(0, 40) + "..." : base)); } catch (Throwable ignored) {}
            out.fn = fn;
            int pv = 0;
            try { pv = j.optInt("preview", 0); } catch (Throwable ignored) {}
            // preview>0 且明显短于整片时长 -> 这条只给试看片段（会员内容）
            int td = 0;
            try { td = (int) Double.parseDouble(v.optString("td", "0")); } catch (Throwable ignored) {}
            if (pv > 0 && (td <= 0 || pv < td - 1)) out.previewSec = pv;
            return out;
        } catch (Throwable t) {
            try { Diag.dlog("tx", "play", "resolve failed " + t); } catch (Throwable ignored) {}
            return null;
        }
    }

    /** 从 Item 的 extra 里取出 vid。 */
    public static String vidOf(Item it) {
        if (it == null) return "";
        if (it.extra != null && it.extra.startsWith("vid=")) return it.extra.substring(4);
        return it.id == null ? "" : it.id;
    }
}
