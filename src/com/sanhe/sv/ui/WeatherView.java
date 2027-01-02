package com.sanhe.sv.ui;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.location.Address;
import android.location.Geocoder;
import android.location.Location;
import android.location.LocationManager;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;

/**
 * v1.32: 天气界面（Open-Meteo 免 Key 数据源，后续可切和风天气）。
 * 入口：视频源文件夹第一个格子（B站上面）。全屏覆盖层，关闭后恢复视频播放。
 * 版式按 wang 定稿图：地区紧贴状态栏、更新时间左上角、大温度数字中心对齐、
 * 未来2小时降雨柱、24小时表盘（0点正上方顺时针、数字正向）、未来几天、六宫格。
 */
public class WeatherView extends FrameLayout {

    public interface OnClose { void onClose(); }

    private final Activity act;
    private final OnClose onClose;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private LinearLayout col;
    private TextView statusTv;
    private boolean closed = false;

    // 默认深圳宝安（无定位权限/定位失败时）
    private double lat = 22.55, lon = 113.88;
    private String cityLabel = "深圳 · 宝安区";

    public WeatherView(Activity act, OnClose onClose) {
        super(act);
        this.act = act;
        this.onClose = onClose;
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFF0D1B2E, 0xFF12263D, 0xFF0D1B2E});
        setBackground(bg);
        setClickable(true);

        ScrollView sv = new ScrollView(act);
        sv.setVerticalScrollBarEnabled(false);
        col = new LinearLayout(act);
        col.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(18);
        col.setPadding(pad, dp(6), pad, dp(28));
        sv.addView(col, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        addView(sv, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        statusTv = tv("正在加载天气…", 15, 0xFFB9C6D6, false);
        statusTv.setGravity(Gravity.CENTER);
        statusTv.setPadding(0, dp(120), 0, 0);
        col.addView(statusTv);

        locate();
        fetch();
    }

    public void destroy() { closed = true; }

    // ---------- 定位 ----------
    private void locate() {
        try {
            if (act.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                LocationManager lm = (LocationManager) act.getSystemService(Context.LOCATION_SERVICE);
                Location best = null;
                if (lm != null) {
                    String[] providers = {LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.PASSIVE_PROVIDER};
                    for (String p : providers) {
                        try {
                            Location l = lm.getLastKnownLocation(p);
                            if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
                        } catch (Throwable ignored) {}
                    }
                }
                if (best != null) {
                    lat = best.getLatitude(); lon = best.getLongitude();
                    cityLabel = "当前位置";
                    final double la = lat, lo = lon;
                    new Thread(new Runnable() { @Override public void run() {
                        try {
                            Geocoder g = new Geocoder(act, Locale.CHINA);
                            List<Address> list = g.getFromLocation(la, lo, 1);
                            if (list != null && !list.isEmpty()) {
                                Address a = list.get(0);
                                String city = a.getLocality() != null ? a.getLocality() : a.getAdminArea();
                                String dist = a.getSubLocality();
                                if (city != null) {
                                    city = city.replace("市", "");
                                    final String label = dist != null && !dist.equals(city) ? city + " · " + dist : city;
                                    ui.post(new Runnable() { @Override public void run() {
                                        cityLabel = label;
                                        TextView c = (TextView) findViewWithTag("city");
                                        if (c != null) c.setText(label);
                                    } });
                                }
                            }
                        } catch (Throwable ignored) {}
                    } }).start();
                    return;
                }
            } else {
                act.requestPermissions(new String[]{android.Manifest.permission.ACCESS_COARSE_LOCATION,
                        android.Manifest.permission.ACCESS_FINE_LOCATION}, 7101);
            }
        } catch (Throwable ignored) {}
    }

    // ---------- 数据 ----------
    private void fetch() {
        new Thread(new Runnable() { @Override public void run() {
            try {
                String fUrl = "https://api.open-meteo.com/v1/forecast?latitude=" + lat + "&longitude=" + lon
                        + "&current=temperature_2m,relative_humidity_2m,apparent_temperature,weather_code,wind_speed_10m,wind_direction_10m"
                        + "&minutely_15=precipitation"
                        + "&hourly=temperature_2m,weather_code,precipitation"
                        + "&daily=weather_code,temperature_2m_max,temperature_2m_min,sunrise,sunset,uv_index_max"
                        + "&timezone=auto&forecast_days=7";
                String aUrl = "https://air-quality-api.open-meteo.com/v1/air-quality?latitude=" + lat + "&longitude=" + lon
                        + "&current=us_aqi,pm2_5";
                final JSONObject fc = getJson(fUrl);
                JSONObject aq = null;
                try { aq = getJson(aUrl); } catch (Throwable ignored) {}
                final JSONObject aqF = aq;
                ui.post(new Runnable() { @Override public void run() {
                    if (!closed) render(fc, aqF);
                } });
            } catch (final Throwable e) {
                ui.post(new Runnable() { @Override public void run() {
                    if (closed) return;
                    statusTv.setText("天气加载失败，点这里重试\n" + e.getMessage());
                    statusTv.setOnClickListener(new OnClickListener() {
                        @Override public void onClick(View v) {
                            statusTv.setText("正在加载天气…");
                            statusTv.setOnClickListener(null);
                            fetch();
                        }
                    });
                } });
            }
        } }).start();
    }

    private JSONObject getJson(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(15000);
        c.setRequestProperty("User-Agent", "ShangHua/1.32");
        BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = r.readLine()) != null) sb.append(line);
        r.close();
        return new JSONObject(sb.toString());
    }

    // ---------- 渲染 ----------
    private void render(JSONObject fc, JSONObject aq) {
        try {
            col.removeAllViews();
            JSONObject cur = fc.getJSONObject("current");
            JSONObject hourly = fc.getJSONObject("hourly");
            JSONObject daily = fc.getJSONObject("daily");
            double temp = cur.getDouble("temperature_2m");
            double feels = cur.getDouble("apparent_temperature");
            int code = cur.getInt("weather_code");
            int hum = cur.optInt("relative_humidity_2m", -1);
            double windSpd = cur.optDouble("wind_speed_10m", 0);
            double windDir = cur.optDouble("wind_direction_10m", 0);
            String curTime = cur.optString("time", "");
            String upd = curTime.length() >= 16 ? curTime.substring(11, 16) : "";

            JSONArray dMax = daily.getJSONArray("temperature_2m_max");
            JSONArray dMin = daily.getJSONArray("temperature_2m_min");
            JSONArray dCode = daily.getJSONArray("weather_code");
            JSONArray dTime = daily.getJSONArray("time");
            JSONArray sunrise = daily.optJSONArray("sunrise");
            JSONArray sunset = daily.optJSONArray("sunset");
            JSONArray uv = daily.optJSONArray("uv_index_max");

            // 头部：更新时间左上 / 地区居中紧贴状态栏 / 关闭右上
            FrameLayout head = new FrameLayout(act);
            TextView updTv = tv(upd + " 更新", 13, 0xFF9FB2C8, false);
            head.addView(updTv, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.START | Gravity.CENTER_VERTICAL));
            TextView city = tv(cityLabel, 21, Color.WHITE, true);
            city.setTag("city");
            head.addView(city, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
            TextView close = tv("✕", 20, 0xFFB9C6D6, false);
            close.setPadding(dp(12), dp(6), dp(2), dp(6));
            close.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) { if (onClose != null) onClose.onClose(); }
            });
            head.addView(close, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.END | Gravity.CENTER_VERTICAL));
            col.addView(head, lp(0, 2));

            // 大温度：数字本身中心对齐，° 挂在右上角不参与居中
            FrameLayout bigBox = new FrameLayout(act);
            TextView big = tv(String.valueOf(Math.round(temp)), 96, Color.WHITE, false);
            big.setIncludeFontPadding(false);
            FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
            bigBox.addView(big, blp);
            TextView deg = tv("°", 44, Color.WHITE, false);
            deg.setIncludeFontPadding(false);
            FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
            dlp.leftMargin = dp(58); dlp.bottomMargin = dp(52);
            bigBox.addView(deg, dlp);
            col.addView(bigBox, lp(14, 0));

            TextView cond = tv(codeText(code) + " · 体感 " + Math.round(feels) + "°", 17, 0xFFE6EDF5, false);
            cond.setGravity(Gravity.CENTER);
            col.addView(cond, lp(2, 0));

            // 最高/最低胶囊
            LinearLayout pills = new LinearLayout(act);
            pills.setOrientation(LinearLayout.HORIZONTAL);
            pills.setGravity(Gravity.CENTER);
            pills.addView(pill("▲ 最高 " + Math.round(dMax.getDouble(0)) + "°", 0xFFF5A623));
            View gap = new View(act);
            pills.addView(gap, new LinearLayout.LayoutParams(dp(14), 1));
            pills.addView(pill("▼ 最低 " + Math.round(dMin.getDouble(0)) + "°", 0xFF4DA3FF));
            col.addView(pills, lp(14, 0));

            // 未来2小时降雨
            col.addView(rainCard(fc, curTime), lp(20, 0));

            // 24小时表盘
            col.addView(dialCard(hourly, curTime, code, temp), lp(14, 0));

            // 未来几天
            col.addView(dailyCard(dTime, dCode, dMin, dMax), lp(14, 0));

            // 六宫格
            String aqiTxt = "--";
            if (aq != null) {
                JSONObject ac = aq.optJSONObject("current");
                if (ac != null && !ac.isNull("us_aqi")) {
                    int aqi = (int) Math.round(ac.optDouble("us_aqi", 0));
                    aqiTxt = aqi + " " + aqiLevel(aqi);
                }
            }
            double uvMax = uv != null && uv.length() > 0 && !uv.isNull(0) ? uv.getDouble(0) : -1;
            String sr = sunrise != null && sunrise.length() > 0 ? timeOf(sunrise.getString(0)) : "--";
            String ss = sunset != null && sunset.length() > 0 ? timeOf(sunset.getString(0)) : "--";
            col.addView(gridCard(aqiTxt, hum, windDir, windSpd, uvMax, sr, ss), lp(14, 0));

            TextView src = tv("数据来源 Open-Meteo", 11, 0xFF6E8098, false);
            src.setGravity(Gravity.CENTER);
            col.addView(src, lp(16, 0));
        } catch (Throwable e) {
            statusTv = tv("天气数据解析失败", 15, 0xFFB9C6D6, false);
            col.removeAllViews();
            col.addView(statusTv);
        }
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(act);
        c.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF1C2B3E);
        bg.setCornerRadius(dp(24));
        bg.setStroke(Math.max(1, dp(1)), 0x14FFFFFF);
        c.setBackground(bg);
        c.setPadding(dp(18), dp(16), dp(18), dp(16));
        return c;
    }

    private FrameLayout cardHead(String title, String right) {
        FrameLayout h = new FrameLayout(act);
        h.addView(tv(title, 17, Color.WHITE, true), new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.START));
        if (right != null) {
            TextView r = tv(right, 14, 0xFF9FB2C8, false);
            h.addView(r, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.END));
        }
        return h;
    }

    private View rainCard(JSONObject fc, String curTime) {
        LinearLayout c = card();
        final float[] vals = new float[24];
        String verdict = "未来2小时无雨";
        try {
            JSONObject m = fc.optJSONObject("minutely_15");
            if (m != null) {
                JSONArray t = m.getJSONArray("time");
                JSONArray p = m.getJSONArray("precipitation");
                int start = 0;
                for (int i = 0; i < t.length(); i++) {
                    if (t.getString(i).compareTo(curTime) <= 0) start = i;
                }
                // 15分钟一个点 -> 每点拆3根柱（5分钟粒度观感），共8点=2小时
                float max = 0;
                for (int i = 0; i < 8; i++) {
                    float v = start + i < p.length() && !p.isNull(start + i) ? (float) p.getDouble(start + i) : 0f;
                    vals[i * 3] = vals[i * 3 + 1] = vals[i * 3 + 2] = v;
                    if (v > max) max = v;
                }
                if (max > 0.05f) {
                    float last = vals[23];
                    verdict = last <= 0.05f ? "降雨逐渐停止" : "未来2小时有雨";
                }
            }
        } catch (Throwable ignored) {}
        c.addView(cardHead("未来 2 小时降雨", verdict));
        final String startLabel = "现在";
        final Calendar cal = Calendar.getInstance();
        View bars = new View(act) {
            @Override protected void onDraw(Canvas cv) {
                super.onDraw(cv);
                Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
                paint.setColor(0xFF4DA3FF);
                float w = getWidth(), h = getHeight() - dp(22);
                float bw = w / 24f;
                float max = 0.1f;
                for (float v : vals) if (v > max) max = v;
                for (int i = 0; i < 24; i++) {
                    float bh = Math.max(dp(3), h * Math.min(1f, vals[i] / max) * 0.92f);
                    float x = i * bw + bw * 0.18f;
                    cv.drawRoundRect(new RectF(x, h - bh, x + bw * 0.64f, h), dp(3), dp(3), paint);
                }
                paint.setColor(0xFF9FB2C8);
                paint.setTextSize(dp(12));
                cv.drawText(startLabel, 0, getHeight() - dp(4), paint);
                for (int k = 1; k <= 2; k++) {
                    Calendar c2 = (Calendar) cal.clone();
                    c2.add(Calendar.HOUR_OF_DAY, k);
                    String s = String.format(Locale.CHINA, "%02d:00", c2.get(Calendar.HOUR_OF_DAY));
                    float tw = paint.measureText(s);
                    cv.drawText(s, w * k / 2f - tw / 2, getHeight() - dp(4), paint);
                }
            }
        };
        c.addView(bars, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(104)));
        return c;
    }

    private View dialCard(JSONObject hourly, String curTime, int curCode, double curTemp) throws Exception {
        LinearLayout c = card();
        c.addView(cardHead("24 小时天气", codeText(curCode) + " " + Math.round(curTemp) + "°"));
        JSONArray t = hourly.getJSONArray("time");
        JSONArray temp = hourly.getJSONArray("temperature_2m");
        JSONArray code = hourly.getJSONArray("weather_code");
        // 今天 0..23 点（表盘按当天24小时排，0点正上方顺时针）
        String today = curTime.length() >= 10 ? curTime.substring(0, 10) : "";
        final int[] hTemp = new int[24];
        final int[] hCode = new int[24];
        for (int i = 0; i < t.length(); i++) {
            String ts = t.getString(i);
            if (ts.startsWith(today) && ts.length() >= 13) {
                int h = Integer.parseInt(ts.substring(11, 13));
                if (h >= 0 && h < 24) {
                    hTemp[h] = (int) Math.round(temp.getDouble(i));
                    hCode[h] = code.getInt(i);
                }
            }
        }
        final Calendar now = Calendar.getInstance();
        final float nowH = now.get(Calendar.HOUR_OF_DAY) + now.get(Calendar.MINUTE) / 60f;
        View dial = new View(act) {
            @Override protected void onDraw(Canvas cv) {
                super.onDraw(cv);
                float cx = getWidth() / 2f, cy = getHeight() / 2f;
                float rOut = Math.min(cx, cy) - dp(6);
                Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
                paint.setColor(0xFF16263A);
                cv.drawCircle(cx, cy, rOut, paint);
                paint.setColor(0xFF1E3249);
                cv.drawCircle(cx, cy, rOut * 0.68f, paint);
                // 指针指向当前时间
                double ang = Math.toRadians(nowH / 24f * 360f - 90f);
                paint.setColor(0xFFBFE0FF);
                paint.setStrokeWidth(dp(3));
                paint.setStrokeCap(Paint.Cap.ROUND);
                cv.drawLine(cx, cy, cx + (float) Math.cos(ang) * rOut * 0.82f,
                        cy + (float) Math.sin(ang) * rOut * 0.82f, paint);
                paint.setStyle(Paint.Style.FILL);
                cv.drawCircle(cx, cy, dp(7), paint);
                // 每2小时：图标+温度在外圈，小时数在内圈，全部正向
                for (int h = 0; h < 24; h += 2) {
                    double a = Math.toRadians(h / 24f * 360f - 90f);
                    float ix = cx + (float) Math.cos(a) * rOut * 0.86f;
                    float iy = cy + (float) Math.sin(a) * rOut * 0.86f;
                    drawWxIcon(cv, ix, iy - dp(8), dp(13), hCode[h]);
                    paint.setColor(Color.WHITE);
                    paint.setTextSize(dp(13));
                    paint.setTextAlign(Paint.Align.CENTER);
                    cv.drawText(hTemp[h] + "°", ix, iy + dp(18), paint);
                    float hx = cx + (float) Math.cos(a) * rOut * 0.60f;
                    float hy = cy + (float) Math.sin(a) * rOut * 0.60f;
                    paint.setColor(0xFF9FB2C8);
                    paint.setTextSize(dp(13));
                    cv.drawText(String.valueOf(h), hx, hy + dp(5), paint);
                }
                paint.setTextAlign(Paint.Align.LEFT);
            }
        };
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(320), dp(320));
        dlp.gravity = Gravity.CENTER_HORIZONTAL;
        dlp.topMargin = dp(8);
        c.addView(dial, dlp);
        TextView foot = tv("现在 " + String.format(Locale.CHINA, "%02d:%02d", now.get(Calendar.HOUR_OF_DAY), now.get(Calendar.MINUTE))
                + " · " + codeText(curCode) + " " + Math.round(curTemp) + "°", 14, 0xFF9FB2C8, false);
        foot.setGravity(Gravity.CENTER);
        c.addView(foot, lp(8, 0));
        return c;
    }

    private View dailyCard(JSONArray dTime, JSONArray dCode, JSONArray dMin, JSONArray dMax) throws Exception {
        LinearLayout c = card();
        c.addView(cardHead("未来几天天气", null));
        double lo = Double.MAX_VALUE, hi = -Double.MAX_VALUE;
        int n = Math.min(5, dTime.length());
        for (int i = 0; i < n; i++) {
            lo = Math.min(lo, dMin.getDouble(i));
            hi = Math.max(hi, dMax.getDouble(i));
        }
        final double fLo = lo, fHi = hi;
        String[] wk = {"周日", "周一", "周二", "周三", "周四", "周五", "周六"};
        for (int i = 0; i < n; i++) {
            String date = dTime.getString(i); // yyyy-MM-dd
            int mo = Integer.parseInt(date.substring(5, 7));
            int da = Integer.parseInt(date.substring(8, 10));
            Calendar cal = Calendar.getInstance();
            cal.set(Integer.parseInt(date.substring(0, 4)), mo - 1, da);
            String dayLabel = i == 0 ? "今天" : i == 1 ? "明天" : wk[cal.get(Calendar.DAY_OF_WEEK) - 1];
            final double mn = dMin.getDouble(i), mx = dMax.getDouble(i);
            final int cd = dCode.getInt(i);

            LinearLayout row = new LinearLayout(act);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(9), 0, dp(9));
            TextView d1 = tv(mo + "月" + da + "日", 15, 0xFFB9C6D6, false);
            row.addView(d1, new LinearLayout.LayoutParams(dp(74), LinearLayout.LayoutParams.WRAP_CONTENT));
            TextView d2 = tv(dayLabel, 16, Color.WHITE, true);
            row.addView(d2, new LinearLayout.LayoutParams(dp(52), LinearLayout.LayoutParams.WRAP_CONTENT));
            View icon = new View(act) {
                @Override protected void onDraw(Canvas cv) {
                    super.onDraw(cv);
                    drawWxIcon(cv, getWidth() / 2f, getHeight() / 2f, dp(13), cd);
                }
            };
            row.addView(icon, new LinearLayout.LayoutParams(dp(40), dp(30)));
            TextView tMin = tv(Math.round(mn) + "°", 16, 0xFFB9C6D6, false);
            tMin.setGravity(Gravity.END);
            row.addView(tMin, new LinearLayout.LayoutParams(dp(42), LinearLayout.LayoutParams.WRAP_CONTENT));
            View bar = new View(act) {
                @Override protected void onDraw(Canvas cv) {
                    super.onDraw(cv);
                    float w = getWidth(), h = dp(6), y = (getHeight() - h) / 2f;
                    Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
                    paint.setColor(0xFF2A3D55);
                    cv.drawRoundRect(new RectF(0, y, w, y + h), h / 2, h / 2, paint);
                    double range = Math.max(1, fHi - fLo);
                    float x1 = (float) ((mn - fLo) / range) * w;
                    float x2 = (float) ((mx - fLo) / range) * w;
                    paint.setShader(new LinearGradient(x1, 0, x2, 0, 0xFF4DA3FF, 0xFFF5A623, Shader.TileMode.CLAMP));
                    cv.drawRoundRect(new RectF(x1, y, Math.max(x2, x1 + h), y + h), h / 2, h / 2, paint);
                }
            };
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, dp(30), 1f);
            blp.leftMargin = dp(10); blp.rightMargin = dp(10);
            row.addView(bar, blp);
            TextView tMax = tv(Math.round(mx) + "°", 16, Color.WHITE, true);
            row.addView(tMax, new LinearLayout.LayoutParams(dp(42), LinearLayout.LayoutParams.WRAP_CONTENT));
            c.addView(row);
            if (i < n - 1) {
                View div = new View(act);
                div.setBackgroundColor(0x14FFFFFF);
                c.addView(div, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));
            }
        }
        return c;
    }

    private View gridCard(String aqi, int hum, double windDir, double windSpd, double uvMax, String sr, String ss) {
        LinearLayout c = card();
        String[][] cells = {
                {aqi, "空气质量"},
                {(hum >= 0 ? hum + "%" : "--"), "湿度"},
                {windText(windDir) + " " + beaufort(windSpd) + "级", "风力"},
                {uvText(uvMax), "紫外线"},
                {sr, "日出"},
                {ss, "日落"},
        };
        for (int r = 0; r < 2; r++) {
            LinearLayout row = new LinearLayout(act);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int i = 0; i < 3; i++) {
                LinearLayout cell = new LinearLayout(act);
                cell.setOrientation(LinearLayout.VERTICAL);
                cell.setGravity(Gravity.CENTER_HORIZONTAL);
                cell.setPadding(0, dp(8), 0, dp(8));
                TextView v = tv(cells[r * 3 + i][0], 20, Color.WHITE, true);
                v.setGravity(Gravity.CENTER);
                TextView l = tv(cells[r * 3 + i][1], 13, 0xFF9FB2C8, false);
                l.setGravity(Gravity.CENTER);
                cell.addView(v);
                cell.addView(l, lp(4, 0));
                row.addView(cell, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            }
            c.addView(row);
        }
        return c;
    }

    // ---------- 小部件 ----------
    private TextView pill(String text, int color) {
        TextView t = tv(text, 15, Color.WHITE, true);
        // 三角符号单独上色太繁琐，整颗胶囊用深色底+彩色描边区分冷暖
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF24344A);
        bg.setCornerRadius(dp(20));
        bg.setStroke(Math.max(1, dp(1)), color);
        t.setBackground(bg);
        t.setPadding(dp(18), dp(8), dp(18), dp(8));
        return t;
    }

    private TextView tv(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(act);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private LinearLayout.LayoutParams lp(int top, int bottom) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(top);
        p.bottomMargin = dp(bottom);
        return p;
    }

    private int dp(float v) {
        return (int) (v * act.getResources().getDisplayMetrics().density + 0.5f);
    }

    /** 天气图标：太阳/多云/阴/雨/雪/雷，纯 Canvas 画。r 为半径 */
    private void drawWxIcon(Canvas cv, float cx, float cy, float r, int code) {
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        boolean sun = code == 0 || code == 1;
        boolean partly = code == 2;
        boolean rain = (code >= 51 && code <= 67) || (code >= 80 && code <= 82) || code >= 95;
        boolean snow = (code >= 71 && code <= 77) || code == 85 || code == 86;
        if (sun || partly) {
            float sx = partly ? cx - r * 0.35f : cx;
            float sy = partly ? cy - r * 0.35f : cy;
            float sr = partly ? r * 0.55f : r * 0.62f;
            paint.setColor(0xFFF7B500);
            paint.setStrokeWidth(dp(2));
            paint.setStrokeCap(Paint.Cap.ROUND);
            for (int i = 0; i < 8; i++) {
                double a = Math.toRadians(i * 45);
                if (partly && i >= 1 && i <= 3) continue; // 右下被云挡住
                cv.drawLine(sx + (float) Math.cos(a) * sr * 1.25f, sy + (float) Math.sin(a) * sr * 1.25f,
                        sx + (float) Math.cos(a) * sr * 1.65f, sy + (float) Math.sin(a) * sr * 1.65f, paint);
            }
            paint.setStyle(Paint.Style.FILL);
            cv.drawCircle(sx, sy, sr, paint);
        }
        if (!sun) {
            float kx = partly ? cx + r * 0.18f : cx;
            float ky = partly ? cy + r * 0.22f : cy;
            paint.setColor(rain || snow ? 0xFFC9D6E4 : 0xFFE8EEF4);
            paint.setStyle(Paint.Style.FILL);
            cv.drawCircle(kx - r * 0.42f, ky + r * 0.12f, r * 0.42f, paint);
            cv.drawCircle(kx + r * 0.05f, ky - r * 0.18f, r * 0.55f, paint);
            cv.drawCircle(kx + r * 0.48f, ky + r * 0.14f, r * 0.40f, paint);
            cv.drawRoundRect(new RectF(kx - r * 0.82f, ky + r * 0.05f, kx + r * 0.86f, ky + r * 0.52f), r * 0.3f, r * 0.3f, paint);
        }
        if (rain) {
            paint.setColor(0xFF4DA3FF);
            paint.setStrokeWidth(dp(2));
            paint.setStrokeCap(Paint.Cap.ROUND);
            for (int i = -1; i <= 1; i++) {
                float x = cx + i * r * 0.5f;
                cv.drawLine(x, cy + r * 0.72f, x - r * 0.16f, cy + r * 1.15f, paint);
            }
        }
        if (snow) {
            paint.setColor(0xFFFFFFFF);
            for (int i = -1; i <= 1; i++) {
                cv.drawCircle(cx + i * r * 0.5f, cy + r * 0.95f, dp(2), paint);
            }
        }
    }

    // ---------- 文案映射 ----------
    static String codeText(int code) {
        if (code == 0) return "晴";
        if (code == 1) return "晴间多云";
        if (code == 2) return "多云";
        if (code == 3) return "阴";
        if (code == 45 || code == 48) return "雾";
        if (code >= 51 && code <= 57) return "毛毛雨";
        if (code == 61 || code == 80) return "小雨";
        if (code == 63 || code == 81) return "中雨";
        if (code == 65 || code == 82) return "大雨";
        if (code == 66 || code == 67) return "冻雨";
        if (code >= 71 && code <= 77) return "雪";
        if (code == 85 || code == 86) return "阵雪";
        if (code >= 95) return "雷阵雨";
        return "多云";
    }

    private String aqiLevel(int aqi) {
        if (aqi <= 50) return "优";
        if (aqi <= 100) return "良";
        if (aqi <= 150) return "轻度污染";
        if (aqi <= 200) return "中度污染";
        if (aqi <= 300) return "重度污染";
        return "严重污染";
    }

    private String uvText(double uv) {
        if (uv < 0) return "--";
        if (uv < 3) return "弱";
        if (uv < 6) return "中等";
        if (uv < 8) return "强";
        if (uv < 11) return "很强";
        return "极强";
    }

    private String windText(double dir) {
        String[] dirs = {"北风", "东北风", "东风", "东南风", "南风", "西南风", "西风", "西北风"};
        int idx = (int) Math.round(((dir % 360) + 360) % 360 / 45.0) % 8;
        return dirs[idx];
    }

    private int beaufort(double kmh) {
        double[] lim = {1, 6, 12, 20, 29, 39, 50, 62, 75, 89, 103, 118};
        for (int i = 0; i < lim.length; i++) if (kmh < lim[i]) return i;
        return 12;
    }

    private String timeOf(String iso) {
        return iso != null && iso.length() >= 16 ? iso.substring(11, 16) : "--";
    }
}
