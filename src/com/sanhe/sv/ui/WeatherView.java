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
    private static android.graphics.Bitmap dialBaseBmp;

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
        int statusH = dp(24);
        try {
            int rid = act.getResources().getIdentifier("status_bar_height", "dimen", "android");
            if (rid > 0) statusH = act.getResources().getDimensionPixelSize(rid);
        } catch (Throwable ignored) {}
        col.setPadding(pad, statusH + dp(6), pad, dp(28));   // v1.34: 地区显示在状态栏下方
        sv.addView(col, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        addView(sv, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        statusTv = tv("正在加载天气…", 15, 0xFFB9C6D6, false);
        statusTv.setGravity(Gravity.CENTER);
        statusTv.setPadding(0, dp(120), 0, 0);
        col.addView(statusTv);

        locate();
        // v1.42: 先用缓存秒开，再后台刷新
        try {
            android.content.SharedPreferences sp = act.getSharedPreferences("weather_cache", Context.MODE_PRIVATE);
            String cf = sp.getString("forecast", null);
            if (cf != null) {
                String ca = sp.getString("aqi", null);
                final JSONObject fc0 = new JSONObject(cf);
                final JSONObject aq0 = ca != null ? new JSONObject(ca) : null;
                cityLabel = sp.getString("city", cityLabel);
                ui.post(new Runnable() { @Override public void run() { if (!closed) render(fc0, aq0); } });
            }
        } catch (Throwable ignored) {}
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
                final JSONObject[] aqBox = new JSONObject[1];
                Thread aqThread = new Thread(new Runnable() { @Override public void run() {
                    try { aqBox[0] = getJson(aUrl); } catch (Throwable ignored) {}
                } });
                aqThread.start();
                final JSONObject fc = getJson(fUrl);
                try { aqThread.join(6000); } catch (Throwable ignored) {}
                final JSONObject aqF = aqBox[0];
                try {
                    act.getSharedPreferences("weather_cache", Context.MODE_PRIVATE).edit()
                            .putString("forecast", fc.toString())
                            .putString("aqi", aqF != null ? aqF.toString() : null)
                            .putString("city", cityLabel).apply();
                } catch (Throwable ignored) {}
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
            // v1.34: 左上角返回按钮（回视频流），更新时间在返回右侧短暂显示后消失，右侧无关闭按钮
            LinearLayout leftBox = new LinearLayout(act);
            leftBox.setOrientation(LinearLayout.VERTICAL);   // v1.35: 更新文字在返回键下方
            // v1.36: 返回箭头纯 Canvas 画，精确居中于边框
            View back = new View(act) {
                @Override protected void onDraw(Canvas cv) {
                    Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
                    paint.setColor(Color.WHITE);
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(dp(2.5f));
                    paint.setStrokeCap(Paint.Cap.ROUND);
                    paint.setStrokeJoin(Paint.Join.ROUND);
                    float cx = getWidth() / 2f, cy = getHeight() / 2f;
                    android.graphics.Path path = new android.graphics.Path();
                    path.moveTo(cx + dp(5), cy - dp(9));
                    path.lineTo(cx - dp(5), cy);
                    path.lineTo(cx + dp(5), cy + dp(9));
                    cv.drawPath(path, paint);
                }
            };
            GradientDrawable backBg = new GradientDrawable();
            backBg.setColor(0x1AFFFFFF);
            backBg.setCornerRadius(dp(14));
            backBg.setStroke(Math.max(1, dp(1)), 0x4DFFFFFF);
            back.setBackground(backBg);
            back.setContentDescription("返回");
            back.setClickable(true);
            back.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) { if (onClose != null) onClose.onClose(); }
            });
            leftBox.addView(back, new LinearLayout.LayoutParams(dp(42), dp(42)));
            final TextView updTv = tv(upd + " 更新", 12, 0xFF9FB2C8, false);
            LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            ulp.topMargin = dp(5);
            leftBox.addView(updTv, ulp);
            head.addView(leftBox, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.START | Gravity.TOP));
            updTv.postDelayed(new Runnable() { @Override public void run() {
                updTv.animate().alpha(0f).setDuration(600L).start();
            } }, 2500L);
            TextView city = tv(cityLabel, 21, Color.WHITE, true);
            city.setTag("city");
            city.setIncludeFontPadding(false);
            city.setGravity(Gravity.CENTER_VERTICAL);
            FrameLayout.LayoutParams cityLp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, dp(42), Gravity.TOP | Gravity.CENTER_HORIZONTAL);
            // v1.39: 地区与返回键同高42dp、文字垂直居中，水平中心严格对齐
            head.addView(city, cityLp);
            col.addView(head, lp(0, 2));

            // 大温度：数字本身中心对齐，° 挂在右上角不参与居中
            FrameLayout bigBox = new FrameLayout(act);
            bigBox.setPadding(0, dp(4), 0, 0);   // v1.35: 给°留顶部空间防截断
            bigBox.setClipChildren(false);
            bigBox.setClipToPadding(false);
            TextView big = tv(String.valueOf(Math.round(temp)), 96, Color.WHITE, false);
            big.setIncludeFontPadding(false);
            FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
            bigBox.addView(big, blp);
            TextView deg = tv("°", 44, Color.WHITE, false);
            deg.setIncludeFontPadding(false);
            FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
            dlp.leftMargin = dp(58); dlp.bottomMargin = dp(38);
            bigBox.addView(deg, dlp);
            LinearLayout.LayoutParams bigLp = lp(0, 0); bigLp.topMargin = -dp(16); col.addView(bigBox, bigLp);   // v1.42: 温度紧贴地区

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

            // 未来2小时降雨（v1.34: 不下雨不显示）
            View rain = rainCard(fc, curTime);
            if (rain != null) col.addView(rain, lp(20, 0));

            // 24小时表盘
            col.addView(dialCard(hourly, curTime, code, temp), lp(14, 0));

            // 未来几天
            col.addView(dailyCard(dTime, dCode, dMin, dMax), lp(14, 0));

            // 六宫格
            int aqiVal = -1;
            if (aq != null) {
                JSONObject ac = aq.optJSONObject("current");
                if (ac != null && !ac.isNull("us_aqi")) aqiVal = (int) Math.round(ac.optDouble("us_aqi", 0));
            }
            double uvMax = uv != null && uv.length() > 0 && !uv.isNull(0) ? uv.getDouble(0) : -1;
            String sr = sunrise != null && sunrise.length() > 0 ? timeOf(sunrise.getString(0)) : "--";
            String ss = sunset != null && sunset.length() > 0 ? timeOf(sunset.getString(0)) : "--";
            col.addView(gridCard(aqiVal, hum, windDir, windSpd, uvMax, sr, ss), lp(14, 0));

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
        if ("未来2小时无雨".equals(verdict)) return null;   // v1.34: 无雨整卡隐藏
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
                    float tx = Math.min(w * k / 2f - tw / 2, w - tw);
                    cv.drawText(s, tx, getHeight() - dp(4), paint);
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
        final int fCurCode = curCode;
        final double fCurTemp = curTemp;
        View dial = new View(act) {
            @Override protected void onMeasure(int wSpec, int hSpec) {
                int w = MeasureSpec.getSize(wSpec);
                int size = Math.min(w, dp(360));
                setMeasuredDimension(w, size);
            }
            @Override protected void onDraw(Canvas cv) {
                super.onDraw(cv);
                float cx = getWidth() / 2f, cy = getHeight() / 2f;
                float rOut = Math.min(cx, cy) - dp(4);
                Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

                // v1.45: 豆包切片素材——拉丝钢表圈底图（layout_manifest 坐标排版动态元素）
                try {
                    if (dialBaseBmp == null) {
                        byte[] raw = android.util.Base64.decode(WeatherDialBase.b64(), android.util.Base64.DEFAULT);
                        dialBaseBmp = android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.length);
                    }
                    android.graphics.Bitmap base = dialBaseBmp;
                    if (base != null) {
                        cv.save();
                        android.graphics.Path bc = new android.graphics.Path();
                        bc.addCircle(cx, cy, rOut, android.graphics.Path.Direction.CW);
                        cv.clipPath(bc);
                        cv.drawBitmap(base, null, new RectF(cx - rOut, cy - rOut, cx + rOut, cy + rOut), paint);
                        cv.restore();
                    }
                } catch (Throwable ignored) {}
                paint.setAlpha(255);

                float rFace = rOut * 0.892f;   // 与素材表圈内缘对齐，覆盖烘焙元素
                // 表盘面：深蓝放射纹
                paint.setShader(new android.graphics.RadialGradient(cx, cy - rFace * 0.3f, rFace * 1.3f,
                        new int[]{0xFF2C4468, 0xFF1D3252, 0xFF12233C},
                        new float[]{0f, 0.6f, 1f}, Shader.TileMode.CLAMP));
                cv.drawCircle(cx, cy, rFace, paint);
                paint.setShader(null);
                cv.save();
                android.graphics.Path clip = new android.graphics.Path();
                clip.addCircle(cx, cy, rFace, android.graphics.Path.Direction.CW);
                cv.clipPath(clip);
                paint.setColor(0x0AFFFFFF);
                for (int i = 0; i < 120; i += 2) {
                    double a1 = Math.toRadians(i * 3f), a2 = Math.toRadians(i * 3f + 1.5f);
                    android.graphics.Path wedge = new android.graphics.Path();
                    wedge.moveTo(cx, cy);
                    wedge.lineTo(cx + (float) Math.cos(a1) * rFace, cy + (float) Math.sin(a1) * rFace);
                    wedge.lineTo(cx + (float) Math.cos(a2) * rFace, cy + (float) Math.sin(a2) * rFace);
                    wedge.close();
                    cv.drawPath(wedge, paint);
                }
                cv.restore();
                // 表盘内缘阴影（表圈压住表盘的深度）
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(dp(7));
                paint.setColor(0x40000000);
                cv.drawCircle(cx, cy, rFace - dp(3), paint);
                paint.setStrokeWidth(dp(1.4f));
                paint.setColor(0x59FFFFFF);
                cv.drawCircle(cx, cy, rFace - dp(7), paint);
                paint.setStyle(Paint.Style.FILL);

                // 分钟刻度圈
                paint.setStrokeCap(Paint.Cap.ROUND);
                for (int m = 0; m < 60; m++) {
                    double a = Math.toRadians(m / 60f * 360f - 90f);
                    boolean hour = m % 5 == 0;
                    paint.setColor(hour ? 0xD9FFFFFF : 0x66FFFFFF);
                    paint.setStrokeWidth(dp(hour ? 1.8f : 1.1f));
                    float r1 = rFace * (hour ? 0.945f : 0.962f), r2 = rFace * 0.985f;
                    cv.drawLine(cx + (float) Math.cos(a) * r1, cy + (float) Math.sin(a) * r1,
                            cx + (float) Math.cos(a) * r2, cy + (float) Math.sin(a) * r2, paint);
                }

                // 偶数小时：外圈数字（竖向）+ 金属天气图标 + 温度
                for (int h = 0; h < 24; h += 2) {
                    double a = Math.toRadians(h / 24f * 360f - 90f);
                    float hx = cx + (float) Math.cos(a) * rOut * 0.866f;
                    float hy = cy + (float) Math.sin(a) * rOut * 0.866f;
                    paint.setColor(0x40000000);
                    paint.setTextSize(dp(16));
                    paint.setTypeface(Typeface.DEFAULT_BOLD);
                    paint.setTextAlign(Paint.Align.CENTER);
                    cv.drawText(String.valueOf(h), hx, hy + dp(6.5f), paint);
                    paint.setColor(0xFFF2F6FB);
                    cv.drawText(String.valueOf(h), hx, hy + dp(5.5f), paint);
                    float ix = cx + (float) Math.cos(a) * rOut * 0.723f;
                    float iy = cy + (float) Math.sin(a) * rOut * 0.723f;
                    drawMetalWx(cv, ix, iy, dp(11), hCode[h]);
                    paint.setColor(0xFFE8EEF6);
                    paint.setTextSize(dp(11.5f));
                    paint.setTypeface(Typeface.DEFAULT);
                    float tx = cx + (float) Math.cos(a) * (rOut * 0.723f - dp(25));
                    float ty = cy + (float) Math.sin(a) * (rOut * 0.723f - dp(25));
                    cv.drawText(hTemp[h] + "°C", tx, ty + dp(4), paint);
                }
                paint.setTextAlign(Paint.Align.LEFT);

                // ===== 中心盘：双抛光圆环 + 凹陷盘面 =====
                float rCenter = rFace * 0.545f;
                paint.setColor(0xFF0B1728);
                cv.drawCircle(cx, cy, rCenter + dp(9), paint);
                paint.setShader(new android.graphics.RadialGradient(cx, cy - rCenter * 0.35f, rCenter * 1.25f,
                        new int[]{0xFF2A4162, 0xFF1B2F4C, 0xFF12233C},
                        new float[]{0f, 0.65f, 1f}, Shader.TileMode.CLAMP));
                cv.drawCircle(cx, cy, rCenter, paint);
                paint.setShader(null);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(dp(2.6f));
                paint.setShader(new android.graphics.LinearGradient(cx - rCenter, cy - rCenter, cx + rCenter, cy + rCenter,
                        new int[]{0xFFE8EDF3, 0xFF8A939E, 0xFFD3DAE2, 0xFF6E7780}, null, Shader.TileMode.CLAMP));
                cv.drawCircle(cx, cy, rCenter + dp(4), paint);
                paint.setStrokeWidth(dp(1.6f));
                cv.drawCircle(cx, cy, rCenter + dp(8.5f), paint);
                paint.setShader(null);
                paint.setStyle(Paint.Style.FILL);

                // 中心大金属云 + 金太阳（当前天气）
                drawMetalWx(cv, cx, cy - dp(18), dp(38), fCurCode);
                // 当前温度
                paint.setColor(0x40000000);
                paint.setTextSize(dp(30));
                paint.setTypeface(Typeface.DEFAULT_BOLD);
                paint.setTextAlign(Paint.Align.CENTER);
                cv.drawText(Math.round(fCurTemp) + "°C", cx, cy + rCenter * 0.72f + dp(1.5f), paint);
                paint.setColor(0xFFF2F6FB);
                cv.drawText(Math.round(fCurTemp) + "°C", cx, cy + rCenter * 0.72f, paint);
                paint.setTextAlign(Paint.Align.LEFT);
                paint.setTypeface(Typeface.DEFAULT);

                // 蓝色长指针指向当前时间
                cv.save();
                cv.translate(cx, cy);
                cv.rotate(nowH / 24f * 360f);
                android.graphics.Path needle = new android.graphics.Path();
                needle.moveTo(-dp(4.5f), dp(14));
                needle.lineTo(0, -rFace * 0.80f);
                needle.lineTo(dp(4.5f), dp(14));
                needle.close();
                paint.setColor(0x59000000);
                cv.save();
                cv.translate(dp(2.5f), dp(3.5f));
                cv.drawPath(needle, paint);
                cv.restore();
                paint.setShader(new android.graphics.LinearGradient(-dp(5), 0, dp(5), 0,
                        new int[]{0xFF0B3D91, 0xFF2E7DE0, 0xFF0A2E6E}, null, Shader.TileMode.CLAMP));
                cv.drawPath(needle, paint);
                paint.setShader(null);
                cv.restore();

                // 中心轴盖：钢圈 + 蓝宝石
                paint.setShader(new android.graphics.LinearGradient(cx - dp(13), cy - dp(13), cx + dp(13), cy + dp(13),
                        new int[]{0xFFE8EDF3, 0xFF8A939E, 0xFFD3DAE2}, null, Shader.TileMode.CLAMP));
                cv.drawCircle(cx, cy, dp(13), paint);
                paint.setShader(null);
                paint.setShader(new android.graphics.RadialGradient(cx - dp(3), cy - dp(3), dp(11),
                        new int[]{0xFF4DA3FF, 0xFF0B4FA8, 0xFF062F66}, null, Shader.TileMode.CLAMP));
                cv.drawCircle(cx, cy, dp(8.5f), paint);
                paint.setShader(null);
                paint.setColor(0xCCFFFFFF);
                cv.drawCircle(cx - dp(3), cy - dp(3.5f), dp(2.2f), paint);

                // 表镜反光
                cv.save();
                android.graphics.Path clip2 = new android.graphics.Path();
                clip2.addCircle(cx, cy, rFace, android.graphics.Path.Direction.CW);
                cv.clipPath(clip2);
                paint.setShader(new android.graphics.LinearGradient(cx - rFace, cy - rFace, cx + rFace * 0.35f, cy + rFace * 0.35f,
                        new int[]{0x26FFFFFF, 0x08FFFFFF, 0x00FFFFFF},
                        new float[]{0f, 0.45f, 0.68f}, Shader.TileMode.CLAMP));
                cv.drawRect(cx - rFace, cy - rFace, cx + rFace, cy + rFace, paint);
                paint.setShader(null);
                cv.restore();
            }
        };
        // v1.34: 表盘按卡片可用宽度自适应正方形，两侧图标不截断
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = dp(8);
        c.addView(dial, dlp);
        return c;   // v1.35: 去掉表盘下方时间天气文字
    }

    private View dailyCard(JSONArray dTime, JSONArray dCode, JSONArray dMin, JSONArray dMax) throws Exception {
        LinearLayout c = card();   // v1.34: 去掉「未来几天天气」标题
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

    private View gridCard(final int aqi, int hum, double windDir, double windSpd, double uvMax, String sr, String ss) {
        LinearLayout c = card();
        String[][] cells = {
                {(aqi >= 0 ? String.valueOf(aqi) : "--"), "空气质量"},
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
                if (r == 0 && i == 0 && aqi >= 0) {
                    // v1.34: 空气质量等级用彩色圆点图标表示，不用文字
                    final int dotColor = aqi <= 50 ? 0xFF00E400 : aqi <= 100 ? 0xFFFFFF00
                            : aqi <= 150 ? 0xFFFF7E00 : aqi <= 200 ? 0xFFFF0000
                            : aqi <= 300 ? 0xFF8F3F97 : 0xFF7E0023;
                    View dot = new View(act) {
                        @Override protected void onDraw(Canvas cv) {
                            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
                            paint.setColor(dotColor);
                            cv.drawCircle(getWidth() / 2f, getHeight() / 2f, dp(6.5f), paint);
                        }
                    };
                    LinearLayout valRow = new LinearLayout(act);
                    valRow.setOrientation(LinearLayout.HORIZONTAL);
                    valRow.setGravity(Gravity.CENTER_VERTICAL | Gravity.CENTER_HORIZONTAL);
                    LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(18), dp(18));
                    dotLp.rightMargin = dp(6);
                    dotLp.topMargin = dp(2);   // v1.36: 圆点下移与数字水平中心对齐
                    valRow.addView(dot, dotLp);
                    valRow.addView(v);
                    cell.addView(valRow);
                    TextView l0 = tv(cells[0][1], 13, 0xFF9FB2C8, false);
                    l0.setGravity(Gravity.CENTER);
                    cell.addView(l0, lp(4, 0));
                    row.addView(cell, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                    continue;
                }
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


    /** v1.44: 拟物金属天气图标：银云渐变+投影、金太阳、蓝雨滴、雪花。r 半径 */
    private void drawMetalWx(Canvas cv, float cx, float cy, float r, int code) {
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        boolean sun = code == 0 || code == 1;
        boolean partly = code == 2;
        boolean rain = (code >= 51 && code <= 67) || (code >= 80 && code <= 82) || code >= 95;
        boolean snow = (code >= 71 && code <= 77) || code == 85 || code == 86;
        if (sun || partly) {
            float sx = partly ? cx + r * 0.38f : cx;
            float sy = partly ? cy - r * 0.42f : cy;
            float sr = partly ? r * 0.52f : r * 0.62f;
            paint.setColor(0xFFD9930D);
            paint.setStrokeWidth(Math.max(dp(1.6f), r * 0.11f));
            paint.setStrokeCap(Paint.Cap.ROUND);
            for (int i = 0; i < 8; i++) {
                double a = Math.toRadians(i * 45);
                if (partly && i >= 2 && i <= 4) continue;
                cv.drawLine(sx + (float) Math.cos(a) * sr * 1.28f, sy + (float) Math.sin(a) * sr * 1.28f,
                        sx + (float) Math.cos(a) * sr * 1.68f, sy + (float) Math.sin(a) * sr * 1.68f, paint);
            }
            paint.setStyle(Paint.Style.FILL);
            paint.setShader(new android.graphics.RadialGradient(sx - sr * 0.35f, sy - sr * 0.35f, sr * 1.5f,
                    new int[]{0xFFFFE29A, 0xFFF2B33D, 0xFFC47F0A}, null, Shader.TileMode.CLAMP));
            cv.drawCircle(sx, sy, sr, paint);
            paint.setShader(null);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(dp(1), r * 0.05f));
            paint.setColor(0xFF9A6206);
            cv.drawCircle(sx, sy, sr, paint);
            paint.setStyle(Paint.Style.FILL);
        }
        if (!sun) {
            float kx = cx, ky = cy + r * 0.08f;
            // 云影
            paint.setColor(0x4D000000);
            drawCloudPath(cv, paint, kx, ky + r * 0.14f, r);
            // 银云渐变
            paint.setShader(new android.graphics.LinearGradient(kx, ky - r * 0.85f, kx, ky + r * 0.62f,
                    new int[]{0xFFF4F7FA, 0xFFC3CCD6, 0xFF8E99A6}, null, Shader.TileMode.CLAMP));
            drawCloudPath(cv, paint, kx, ky, r);
            paint.setShader(null);
            // 云高光
            paint.setColor(0x66FFFFFF);
            cv.drawOval(new RectF(kx - r * 0.42f, ky - r * 0.62f, kx + r * 0.30f, ky - r * 0.28f), paint);
        }
        if (rain) {
            paint.setShader(new android.graphics.LinearGradient(cx, cy + r * 0.6f, cx, cy + r * 1.25f,
                    new int[]{0xFF9CCBFF, 0xFF2E7DE0}, null, Shader.TileMode.CLAMP));
            for (int i = -1; i <= 1; i++) {
                float x = cx + i * r * 0.48f;
                android.graphics.Path drop = new android.graphics.Path();
                drop.moveTo(x, cy + r * 0.66f);
                drop.quadTo(x + r * 0.17f, cy + r * 0.98f, x, cy + r * 1.12f);
                drop.quadTo(x - r * 0.17f, cy + r * 0.98f, x, cy + r * 0.66f);
                cv.drawPath(drop, paint);
            }
            paint.setShader(null);
        }
        if (snow) {
            paint.setColor(0xFFF4F7FA);
            paint.setStrokeWidth(Math.max(dp(1.6f), r * 0.10f));
            paint.setStrokeCap(Paint.Cap.ROUND);
            float sy2 = cy + r * 0.95f;
            for (int i = 0; i < 3; i++) {
                double a = Math.toRadians(i * 60);
                cv.drawLine(cx - (float) Math.cos(a) * r * 0.30f, sy2 - (float) Math.sin(a) * r * 0.30f,
                        cx + (float) Math.cos(a) * r * 0.30f, sy2 + (float) Math.sin(a) * r * 0.30f, paint);
            }
            paint.setStyle(Paint.Style.FILL);
        }
    }

    private void drawCloudPath(Canvas cv, Paint paint, float kx, float ky, float r) {
        android.graphics.Path cloud = new android.graphics.Path();
        cloud.moveTo(kx - r * 0.95f, ky + r * 0.52f);
        cloud.lineTo(kx + r * 0.95f, ky + r * 0.52f);
        cloud.arcTo(new RectF(kx + r * 0.35f, ky - r * 0.08f, kx + r * 1.05f, ky + r * 0.62f), 0f, -95f);
        cloud.arcTo(new RectF(kx - r * 0.55f, ky - r * 0.88f, kx + r * 0.55f, ky + r * 0.22f), -35f, -130f);
        cloud.arcTo(new RectF(kx - r * 1.05f, ky - r * 0.28f, kx - r * 0.25f, ky + r * 0.52f), -115f, -85f);
        cloud.close();
        cv.drawPath(cloud, paint);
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
