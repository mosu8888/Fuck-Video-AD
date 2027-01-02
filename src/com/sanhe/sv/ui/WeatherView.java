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
    private ScrollView sv;
    private TextView pullTipTv;
    private TextView updHeadTv;
    private float downX = 0f, downY = 0f, pullPx = 0f;
    private boolean pulling = false, pullStartAllowed = false, refreshingPull = false;
    private long lastPullRefreshAt = 0L;
    private static final long PULL_MIN_INTERVAL_MS = 60000L;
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
        try {
            android.widget.ImageView bgIv = new android.widget.ImageView(act);
            bgIv.setImageResource(com.sanhe.sv.R.drawable.wx_lib_bg);
            bgIv.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
            bgIv.setClickable(false);
            addView(bgIv, 0, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        } catch (Throwable ignored) {}
        setClickable(true);

        sv = new ScrollView(act);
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

        pullTipTv = tv("下拉刷新", 13, 0xFFE6F0FC, true);
        pullTipTv.setGravity(Gravity.CENTER);
        GradientDrawable ptg = new GradientDrawable();
        ptg.setColor(0xCC1C2C44);
        ptg.setCornerRadius(dp(16));
        ptg.setStroke(Math.max(1, dp(1)), 0x44FFFFFF);
        pullTipTv.setBackground(ptg);
        pullTipTv.setPadding(dp(16), 0, dp(16), 0);
        LayoutParams ptLp = new LayoutParams(LayoutParams.WRAP_CONTENT, dp(32), Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        ptLp.topMargin = statusH + dp(6);
        addView(pullTipTv, ptLp);
        pullTipTv.setVisibility(View.GONE);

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
                    if (!closed) { render(fc, aqF); finishPullRefresh(true); }
                } });
            } catch (final Throwable e) {
                ui.post(new Runnable() { @Override public void run() {
                    if (closed) return;
                    if (refreshingPull) { finishPullRefresh(false); return; }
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
            head.addView(leftBox, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.START | Gravity.TOP));
            updHeadTv = tv(upd + " 更新", 13, 0xFFD0DEF2, false);
            updHeadTv.setIncludeFontPadding(false);
            updHeadTv.setGravity(android.view.Gravity.CENTER_VERTICAL | android.view.Gravity.END);
            TextView city = tv(cityLabel, 21, Color.WHITE, true);
            city.setTag("city");
            city.setIncludeFontPadding(false);
            city.setGravity(Gravity.CENTER_VERTICAL);
            FrameLayout.LayoutParams cityLp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, dp(42), Gravity.TOP | Gravity.CENTER_HORIZONTAL);
            // v1.39: 地区与返回键同高42dp、文字垂直居中，水平中心严格对齐
            head.addView(city, cityLp);
            FrameLayout.LayoutParams updLp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, dp(42), Gravity.TOP | Gravity.END);
            updLp.rightMargin = dp(2);
            updLp.topMargin = dp(44);
            head.addView(updHeadTv, updLp);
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

@Override public boolean onInterceptTouchEvent(android.view.MotionEvent ev) {
        int a = ev.getActionMasked();
        if (a == android.view.MotionEvent.ACTION_DOWN) {
            downX = ev.getX();
            downY = ev.getY();
            pullPx = 0f;
            pulling = false;
            pullStartAllowed = !refreshingPull && sv != null && sv.getScrollY() <= 0;
            return super.onInterceptTouchEvent(ev);
        }
        if (a == android.view.MotionEvent.ACTION_MOVE && !refreshingPull) {
            float dy = ev.getY() - downY;
            float dx = Math.abs(ev.getX() - downX);
            if (pullStartAllowed && dy > dp(14) && dy > dx * 1.2f) {
                pulling = true;
                return true;
            }
        }
        if (pulling && a == android.view.MotionEvent.ACTION_MOVE) return true;
        if (a == android.view.MotionEvent.ACTION_UP || a == android.view.MotionEvent.ACTION_CANCEL) pulling = false;
        return super.onInterceptTouchEvent(ev);
    }

    @Override public boolean onTouchEvent(android.view.MotionEvent ev) {
        int a = ev.getActionMasked();
        if (refreshingPull) return true;
        if (a == android.view.MotionEvent.ACTION_DOWN) {
            downX = ev.getX();
            downY = ev.getY();
            pullPx = 0f;
            pullStartAllowed = !refreshingPull && sv != null && sv.getScrollY() <= 0;
            pulling = pullStartAllowed;
            return pulling || super.onTouchEvent(ev);
        }
        if (!pulling) return super.onTouchEvent(ev);
        if (a == android.view.MotionEvent.ACTION_MOVE) {
            float dy = ev.getY() - downY;
            float maxPull = dp(104);
            pullPx = Math.max(0f, Math.min(maxPull, dy * 0.5f));
            if (col != null) col.setTranslationY(pullPx);
            if (pullTipTv != null) {
                pullTipTv.setVisibility(View.VISIBLE);
                pullTipTv.setText(pullPx >= dp(56) ? "松开刷新" : "下拉刷新");
                pullTipTv.setAlpha(Math.min(1f, pullPx / dp(28)));
            }
            return true;
        }
        if (a == android.view.MotionEvent.ACTION_UP || a == android.view.MotionEvent.ACTION_CANCEL) {
            pulling = false;
            pullStartAllowed = false;
            if (pullPx >= dp(56) && a == android.view.MotionEvent.ACTION_UP) triggerManualPullRefresh();
            else collapsePull(0L);
            pullPx = 0f;
            return true;
        }
        return super.onTouchEvent(ev);
    }

    private void triggerManualPullRefresh() {
        long now = System.currentTimeMillis();
        if (lastPullRefreshAt > 0L && now - lastPullRefreshAt < PULL_MIN_INTERVAL_MS) {
            collapsePull(0L);
            try {
                android.widget.Toast.makeText(act, "1分钟内不能频繁刷新，请稍后再试", android.widget.Toast.LENGTH_SHORT).show();
            } catch (Throwable ignored) {}
            return;
        }
        lastPullRefreshAt = now;
        refreshingPull = true;
        if (pullTipTv != null) {
            pullTipTv.setVisibility(View.VISIBLE);
            pullTipTv.setAlpha(1f);
            pullTipTv.setText("正在刷新…");
        }
        if (col != null) col.animate().translationY(dp(42)).setDuration(150L).start();
        fetch();
    }

    private void finishPullRefresh(boolean ok) {
        if (!refreshingPull || closed) return;
        refreshingPull = false;
        if (!ok && pullTipTv != null) pullTipTv.setText("刷新失败，稍后重试");
        collapsePull(ok ? 0L : 900L);
    }

    private void collapsePull(long delayMs) {
        pulling = false;
        pullStartAllowed = false;
        pullPx = 0f;
        if (col != null) col.animate().translationY(0f).setDuration(200L).setStartDelay(delayMs).start();
        if (pullTipTv != null) {
            pullTipTv.animate().alpha(0f).setDuration(200L).setStartDelay(delayMs).withEndAction(new Runnable() {
                @Override public void run() {
                    if (pullTipTv != null) {
                        pullTipTv.setVisibility(View.GONE);
                        pullTipTv.setAlpha(1f);
                        pullTipTv.setText("下拉刷新");
                    }
                }
            }).start();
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
        String today = curTime.length() >= 10 ? curTime.substring(0, 10) : "";
        final int[] hTemp = new int[24];
        final int[] hCode = new int[24];
        final boolean[] hHas = new boolean[24];
        for (int i = 0; i < t.length(); i++) {
            String ts = t.getString(i);
            if (ts.startsWith(today) && ts.length() >= 13) {
                int h = Integer.parseInt(ts.substring(11, 13));
                if (h >= 0 && h < 24) {
                    hTemp[h] = (int) Math.round(temp.getDouble(i));
                    hCode[h] = code.getInt(i);
                    hHas[h] = true;
                }
            }
        }
        final Calendar now = Calendar.getInstance();
        final float nowH = now.get(Calendar.HOUR_OF_DAY) + now.get(Calendar.MINUTE) / 60f;
        final int fCurCode = curCode;
        final double fCurTemp = curTemp;

        final android.graphics.Bitmap bBase = android.graphics.BitmapFactory.decodeResource(getResources(), com.sanhe.sv.R.drawable.wx_dial_base);
        final android.graphics.Bitmap bHand = android.graphics.BitmapFactory.decodeResource(getResources(), com.sanhe.sv.R.drawable.wx_blue_hand);
        final android.graphics.Bitmap bCap = android.graphics.BitmapFactory.decodeResource(getResources(), com.sanhe.sv.R.drawable.wx_cap);
        final android.graphics.Bitmap[] iconArr = new android.graphics.Bitmap[]{
                android.graphics.BitmapFactory.decodeResource(getResources(), com.sanhe.sv.R.drawable.wx_ic_sun),
                android.graphics.BitmapFactory.decodeResource(getResources(), com.sanhe.sv.R.drawable.wx_ic_cloud_sun),
                android.graphics.BitmapFactory.decodeResource(getResources(), com.sanhe.sv.R.drawable.wx_ic_cloud),
                android.graphics.BitmapFactory.decodeResource(getResources(), com.sanhe.sv.R.drawable.wx_ic_rain),
                android.graphics.BitmapFactory.decodeResource(getResources(), com.sanhe.sv.R.drawable.wx_ic_snow),
                android.graphics.BitmapFactory.decodeResource(getResources(), com.sanhe.sv.R.drawable.wx_ic_storm)
        };

        View dial = new View(act) {
            @Override protected void onMeasure(int wSpec, int hSpec) {
                int w = MeasureSpec.getSize(wSpec);
                int size = Math.min(w, dp(360));
                setMeasuredDimension(w, size);
            }

            @Override protected void onDraw(Canvas cv) {
                super.onDraw(cv);
                float cx = getWidth() / 2f, cy = getHeight() / 2f;
                float side = Math.min(getWidth(), getHeight());
                if (side <= 0) return;
                float k = side / 1568.0f;
                Paint bmpP = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
                Paint txtP = new Paint(Paint.ANTI_ALIAS_FLAG);

                if (bBase != null) {
                    cv.drawBitmap(bBase, null, new RectF(cx - side / 2f, cy - side / 2f, cx + side / 2f, cy + side / 2f), bmpP);
                }

                Typeface tNum = Typeface.create("sans-serif", Typeface.BOLD);
                for (int h = 0; h < 24; h += 2) {
                    if (!hHas[h]) continue;
                    double a = Math.toRadians(h * 15.0);
                    float sa = (float) Math.sin(a), ca = (float) Math.cos(a);
                    float ix = cx + 446f * k * sa, iy = cy - 446f * k * ca;
                    android.graphics.Bitmap ic = iconArr[iconIdxFor(hCode[h])];
                    if (ic != null) {
                        float sc = (134f * k) / Math.max(ic.getWidth(), ic.getHeight());
                        float bw = ic.getWidth() * sc, bh = ic.getHeight() * sc;
                        cv.drawBitmap(ic, null, new RectF(ix - bw / 2f, iy - bh / 2f, ix + bw / 2f, iy + bh / 2f), bmpP);
                    }
                    String ts = hTemp[h] + "°C";
                    drawDialText(cv, ts, ix, iy + 60f * k, 40f * k, 0xFFF4F7FD, tNum, 2.0f * k, txtP);
                }

                float icx = cx - 4.84f * k;
                float icy = cy - 13.18f * k;
                android.graphics.Bitmap cic = iconArr[iconIdxFor(fCurCode)];
                if (cic != null) {
                    float sc = (275f * k) / Math.max(cic.getWidth(), cic.getHeight());
                    float bw = cic.getWidth() * sc, bh = cic.getHeight() * sc;
                    cv.drawBitmap(cic, null, new RectF(icx - bw / 2f, (icy - 32f * k) - bh / 2f, icx + bw / 2f, (icy - 32f * k) + bh / 2f), bmpP);
                }
                drawDialText(cv, Math.round(fCurTemp) + "°C", icx, icy + 164f * k, 78f * k, 0xFFF5F8FC,
                        Typeface.create("sans-serif-light", Typeface.NORMAL), 3.2f * k, txtP);

                float handAng = nowH * 15.0f;
                float pvx = cx - 6.38f * k;
                float pvy = cy - 9.70f * k;
                if (bHand != null) {
                    cv.save();
                    cv.rotate(handAng, pvx, pvy);
                    float left = pvx - 32f * k;
                    float top = pvy - 405f * k;
                    cv.drawBitmap(bHand, null, new RectF(left, top, left + bHand.getWidth() * k, top + bHand.getHeight() * k), bmpP);
                    cv.restore();
                }
                if (bCap != null) {
                    float cr = 64f * k;
                    cv.drawBitmap(bCap, null, new RectF(pvx - cr, pvy - cr, pvx + cr, pvy + cr), bmpP);
                }
            }

            private void drawDialText(Canvas cv, String s, float x, float y, float size, int color, Typeface tf, float shY, Paint p) {
                p.setTypeface(tf);
                p.setTextSize(size);
                p.setTextAlign(Paint.Align.CENTER);
                float ty = y - (p.ascent() + p.descent()) / 2f;
                p.setColor(0xA6070D19);
                cv.drawText(s, x, ty + shY, p);
                p.setColor(color);
                cv.drawText(s, x, ty, p);
            }
        };
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = dp(8);
        c.addView(dial, dlp);
        return c;
    }

private static int iconIdxFor(int code) {
        if (code == 0) return 0;
        if (code == 1 || code == 2) return 1;
        if (code == 3 || code == 45 || code == 48) return 2;
        if (code >= 71 && code <= 77 || code == 85 || code == 86) return 4;
        if (code >= 95) return 5;
        if (code >= 51) return 3;
        return 1;
    }

    private View dailyCard(JSONArray dTime, JSONArray dCode, JSONArray dMin, JSONArray dMax) throws Exception {
        final android.graphics.Bitmap[] wIcons = new android.graphics.Bitmap[]{
                android.graphics.BitmapFactory.decodeResource(getResources(), com.sanhe.sv.R.drawable.wx_ic_sun),
                android.graphics.BitmapFactory.decodeResource(getResources(), com.sanhe.sv.R.drawable.wx_ic_cloud_sun),
                android.graphics.BitmapFactory.decodeResource(getResources(), com.sanhe.sv.R.drawable.wx_ic_cloud),
                android.graphics.BitmapFactory.decodeResource(getResources(), com.sanhe.sv.R.drawable.wx_ic_rain),
                android.graphics.BitmapFactory.decodeResource(getResources(), com.sanhe.sv.R.drawable.wx_ic_snow)
        };
        MetalFrameLayout c = new MetalFrameLayout(act);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(10), dp(8), dp(10), dp(8));
        float[] colW = {0.20f, 0.19f, 0.35f, 0.26f};
        c.setGridShape(5, colW);

        String[] wk = {"周日", "周一", "周二", "周三", "周四", "周五", "周六"};
        int n = Math.min(5, dTime.length());
        for (int i = 0; i < n; i++) {
            String date = dTime.getString(i);
            int mo = Integer.parseInt(date.substring(5, 7));
            int da = Integer.parseInt(date.substring(8, 10));
            Calendar cal = Calendar.getInstance();
            cal.set(Integer.parseInt(date.substring(0, 4)), mo - 1, da);
            String dayLabel = i == 0 ? "今天" : i == 1 ? "明天" : wk[cal.get(Calendar.DAY_OF_WEEK) - 1];
            final int cd = dCode.getInt(i);
            final double mn = dMin.getDouble(i), mx = dMax.getDouble(i);

            LinearLayout row = new LinearLayout(act);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, 0, 0, 0);

            TextView d1 = tv(mo + "月" + da + "日", 15, 0xFFE2ECFA, false);
            d1.setGravity(Gravity.CENTER);
            row.addView(d1, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, colW[0]));

            TextView d2 = tv(dayLabel, 16, Color.WHITE, true);
            d2.setGravity(Gravity.CENTER);
            row.addView(d2, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, colW[1]));

            LinearLayout midCol = new LinearLayout(act);
            midCol.setOrientation(LinearLayout.VERTICAL);
            midCol.setGravity(Gravity.CENTER_HORIZONTAL);

            android.widget.ImageView iv = new android.widget.ImageView(act);
            int mi = (cd == 0) ? 0 : (cd == 1 || cd == 2) ? 1 : (cd == 3 || cd == 45 || cd == 48) ? 2
                    : (cd >= 71 && cd <= 77 || cd == 85 || cd == 86) ? 4 : 3;
            iv.setImageBitmap(wIcons[mi]);
            iv.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
            iv.setPadding(0, 0, 0, 0);
            midCol.addView(iv, new LinearLayout.LayoutParams(dp(46), dp(32)));

            TextView wTv = tv(codeText(cd), 11, 0xFFE4EEFB, false);
            wTv.setSingleLine(true);
            wTv.setIncludeFontPadding(false);
            wTv.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            wlp.topMargin = dp(1);
            midCol.addView(wTv, wlp);
            row.addView(midCol, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, colW[2]));

            LinearLayout tBox = new LinearLayout(act);
            tBox.setOrientation(LinearLayout.HORIZONTAL);
            tBox.setGravity(Gravity.CENTER);
            TextView tMin = tv(Math.round(mn) + "°", 17, 0xFFDCE8F8, false);
            tBox.addView(tMin);
            View sp = new View(act);
            LinearLayout.LayoutParams splp = new LinearLayout.LayoutParams(dp(10), 1);
            tBox.addView(sp, splp);
            TextView tMax = tv(Math.round(mx) + "°", 18, Color.WHITE, true);
            tBox.addView(tMax);
            row.addView(tBox, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, colW[3]));

            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(58));
            c.addView(row, rlp);
        }
        return c;
    }

    private View gridCard(final int aqi, int hum, double windDir, double windSpd, double uvMax, String sr, String ss) {
        MetalFrameLayout c = new MetalFrameLayout(act);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(10), dp(8), dp(10), dp(8));
        c.setGridShape(2, new float[]{1f, 1f, 1f});

        final int aqiColor = aqi < 0 ? 0xFF9AA8BC : aqi <= 50 ? 0xFF00E400 : aqi <= 100 ? 0xFFFFE100
                : aqi <= 150 ? 0xFFFF3B30 : aqi <= 200 ? 0xFFFF0000 : aqi <= 300 ? 0xFF9B59B6 : 0xFF8B1A1A;
        String aqiVal = aqi >= 0 ? String.valueOf(aqi) : "--";
        String humVal = hum >= 0 ? hum + "%" : "--";
        String windVal = windText(windDir) + beaufort(windSpd) + "级";
        String uvVal = uvText(uvMax);

        String[] vals = {aqiVal, humVal, windVal, uvVal, sr, ss};
        String[] labs = {"空气质量", "湿度", "风力", "紫外线", "日出", "日落"};
        for (int r = 0; r < 2; r++) {
            LinearLayout row = new LinearLayout(act);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, 0, 0, 0);
            for (int i = 0; i < 3; i++) {
                int idx = r * 3 + i;
                LinearLayout cell = new LinearLayout(act);
                cell.setOrientation(LinearLayout.VERTICAL);
                cell.setGravity(Gravity.CENTER_HORIZONTAL);
                cell.setPadding(0, 0, 0, 0);

                LinearLayout vrow = new LinearLayout(act);
                vrow.setOrientation(LinearLayout.HORIZONTAL);
                vrow.setGravity(Gravity.CENTER_VERTICAL);
                MiniIconView mi = new MiniIconView(act, idx, idx == 0 ? aqiColor : 0);
                LinearLayout.LayoutParams milp = new LinearLayout.LayoutParams(dp(21), dp(21));
                milp.rightMargin = dp(4);
                vrow.addView(mi, milp);

                int vsize = (idx == 2) ? 14 : 20;
                TextView v = tv(vals[idx], vsize, Color.WHITE, true);
                v.setGravity(Gravity.CENTER_VERTICAL);
                v.setSingleLine(true);
                vrow.addView(v, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

                LinearLayout.LayoutParams vrlp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                cell.addView(vrow, vrlp);
                TextView l = tv(labs[idx], 13, 0xFFC4D3E8, false);
                l.setGravity(Gravity.CENTER);
                LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                llp.topMargin = dp(5);
                cell.addView(l, llp);
                row.addView(cell, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            }
            c.addView(row, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(78)));
        }
        return c;
    }

    // ---------- 小部件 ----------
    /** 金属拉丝圆角外框容器：银蓝金属描边 + 内侧半透明深蓝玻璃面板 + 顶部高光细线。 */
private static final class MetalFrameLayout extends LinearLayout {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int gridRows = 0;
        private float[] gridWeights = null;

        MetalFrameLayout(Context c) {
            super(c);
            setWillNotDraw(false);
        }

        void setGridShape(int rows, float[] weights) {
            this.gridRows = rows;
            this.gridWeights = weights;
            invalidate();
        }

        @Override protected void onDraw(Canvas cv) {
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float r = dpG(20f);
            RectF outer = new RectF(dpG(1.5f), dpG(1.5f), w - dpG(1.5f), h - dpG(1.5f));

            p.setStyle(Paint.Style.FILL);
            p.setShader(new LinearGradient(0, 0, 0, h,
                    new int[]{0x6AAEC6E2, 0x4A5E7EAA, 0x3E547499, 0x5A90B2D8},
                    new float[]{0f, 0.2f, 0.8f, 1f}, Shader.TileMode.CLAMP));
            cv.drawRoundRect(outer, r, r, p);

            android.graphics.Path clip = new android.graphics.Path();
            clip.addRoundRect(outer, r, r, android.graphics.Path.Direction.CW);
            cv.save();
            cv.clipPath(clip);

            p.setShader(new LinearGradient(0, 0, 0, dpG(28f),
                    new int[]{0x66FFFFFF, 0x22FFFFFF, 0x00FFFFFF}, new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
            cv.drawRect(0, 0, w, dpG(28f), p);

            p.setShader(new LinearGradient(0, h - dpG(20f), 0, h,
                    new int[]{0x00D8EEFF, 0x2EBCE6FF, 0x55E8F6FF}, new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
            cv.drawRect(0, h - dpG(20f), w, h, p);
            cv.restore();
            p.setShader(null);

            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(dpG(1.5f));
            p.setShader(new LinearGradient(0, 0, w, h,
                    new int[]{0xD0FFFFFF, 0x70FFFFFF, 0x50B8D8FF, 0xA8E8F8FF}, null, Shader.TileMode.CLAMP));
            cv.drawRoundRect(outer, r, r, p);
            p.setShader(null);

            p.setStrokeWidth(dpG(2.5f));
            p.setColor(0x20FFFFFF);
            cv.drawRoundRect(new RectF(dpG(0.8f), dpG(0.8f), w - dpG(0.8f), h - dpG(0.8f)), r, r, p);

            // 网格十字分割线（与子元素行列边界对齐）
            if (gridRows > 1 || (gridWeights != null && gridWeights.length > 1)) {
                float gx0 = getPaddingLeft();
                float gy0 = getPaddingTop();
                float gx1 = w - getPaddingRight();
                float gy1 = h - getPaddingBottom();
                float iw = gx1 - gx0;
                float ih = gy1 - gy0;
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(dpG(1.1f));
                p.setColor(0x74E4F2FF);
                if (gridRows > 1) {
                    for (int rr = 1; rr < gridRows; rr++) {
                        float y = gy0 + ih * ((float) rr / gridRows);
                        cv.drawLine(gx0, y, gx1, y, p);
                    }
                }
                if (gridWeights != null && gridWeights.length > 1) {
                    float sum = 0f;
                    for (float v : gridWeights) sum += v;
                    if (sum > 0f) {
                        float acc = 0f;
                        for (int ci = 0; ci < gridWeights.length - 1; ci++) {
                            acc += gridWeights[ci];
                            float x = gx0 + iw * (acc / sum);
                            cv.drawLine(x, gy0, x, gy1, p);
                        }
                    }
                }
            }
            p.setStyle(Paint.Style.FILL);
        }

        private static float dpG(float v) {
            return v * android.content.res.Resources.getSystem().getDisplayMetrics().density;
        }
    }

    /** 六宫格小图标：0 空气质量球、1 水滴、2 风、3 紫外线太阳、4 日出、5 日落 */
    private static final class MiniIconView extends View {
        private final int type;
        private final int color;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        MiniIconView(Context c, int type, int color) {
            super(c);
            this.type = type;
            this.color = color == 0 ? 0xFFFF3B30 : color;
        }

        @Override protected void onDraw(Canvas cv) {
            float w = getWidth(), h = getHeight();
            float cx = w / 2f, cy = h / 2f;
            float r = Math.min(w, h) * 0.36f;
            p.setStyle(Paint.Style.FILL);
            if (type == 0) {
                // 发光圆球：外层光晕 + 球体渐变 + 高光点
                p.setColor((color & 0x00FFFFFF) | 0x55000000);
                cv.drawCircle(cx, cy, r * 1.32f, p);
                p.setShader(new android.graphics.RadialGradient(cx - r * 0.32f, cy - r * 0.35f, r * 1.45f,
                        new int[]{0xFFFFD2C8, color, shade(color, 0.65f)}, null, Shader.TileMode.CLAMP));
                cv.drawCircle(cx, cy, r, p);
                p.setShader(null);
                p.setColor(0xAAFFFFFF);
                cv.drawCircle(cx - r * 0.32f, cy - r * 0.36f, r * 0.22f, p);
            } else if (type == 1) {
                // 水滴
                android.graphics.Path dp = new android.graphics.Path();
                dp.moveTo(cx, cy - r * 1.15f);
                dp.quadTo(cx + r * 0.85f, cy - r * 0.1f, cx + r * 0.85f, cy + r * 0.35f);
                dp.quadTo(cx + r * 0.85f, cy + r * 1.1f, cx, cy + r * 1.1f);
                dp.quadTo(cx - r * 0.85f, cy + r * 1.1f, cx - r * 0.85f, cy + r * 0.35f);
                dp.quadTo(cx - r * 0.85f, cy - r * 0.1f, cx, cy - r * 1.15f);
                p.setShader(new LinearGradient(cx, cy - r, cx, cy + r * 1.1f,
                        new int[]{0xFFE8F6FF, 0xFF63B8FF, 0xFF216CC9}, null, Shader.TileMode.CLAMP));
                cv.drawPath(dp, p);
                p.setShader(null);
                p.setColor(0x99FFFFFF);
                cv.drawCircle(cx - r * 0.28f, cy + r * 0.15f, r * 0.18f, p);
            } else if (type == 2) {
                // 风线
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(dpV(2.2f));
                p.setStrokeCap(Paint.Cap.ROUND);
                p.setColor(0xFFE4EEFC);
                for (int i = -1; i <= 1; i++) {
                    float y0 = cy + i * r * 0.72f;
                    android.graphics.Path wp = new android.graphics.Path();
                    wp.moveTo(cx - r * 1.05f, y0);
                    wp.quadTo(cx + r * 0.1f, y0, cx + r * 0.55f, y0);
                    wp.quadTo(cx + r * 1.05f, y0, cx + r * 0.82f, y0 - (i <= 0 ? r * 0.34f : -r * 0.30f));
                    cv.drawPath(wp, p);
                }
            } else if (type == 3) {
                drawSun(cv, cx, cy, r, false);
            } else if (type == 4 || type == 5) {
                // 日出/日落：地平线之上半轮金日 + 光线 + 地平线
                float hy = cy + r * 0.48f;
                cv.save();
                android.graphics.Path clip = new android.graphics.Path();
                clip.addRect(cx - r * 1.6f, cy - r * 1.8f, cx + r * 1.6f, hy, android.graphics.Path.Direction.CW);
                cv.clipPath(clip);
                p.setColor(0xFFFFC24B);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(dpV(1.7f));
                p.setStrokeCap(Paint.Cap.ROUND);
                for (int i = 0; i < 5; i++) {
                    double a = Math.toRadians(200 + i * 35);
                    cv.drawLine(cx + (float) Math.cos(a) * r * 0.95f, hy + (float) Math.sin(a) * r * 0.95f,
                            cx + (float) Math.cos(a) * r * 1.38f, hy + (float) Math.sin(a) * r * 1.38f, p);
                }
                p.setStyle(Paint.Style.FILL);
                p.setShader(new android.graphics.RadialGradient(cx - r * 0.2f, hy - r * 0.4f, r, new int[]{0xFFFFECB0, 0xFFF6B02C, 0xFFD18310}, null, Shader.TileMode.CLAMP));
                cv.drawCircle(cx, hy, r * 0.72f, p);
                p.setShader(null);
                cv.restore();

                p.setColor(0xFFD9E4F2);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(dpV(1.8f));
                p.setStrokeCap(Paint.Cap.ROUND);
                cv.drawLine(cx - r * 1.15f, hy, cx + r * 1.15f, hy, p);
                if (type == 5) {
                    // 日落向下小箭头
                    p.setColor(0xFFFFC24B);
                    cv.drawLine(cx, hy + r * 0.12f, cx, hy + r * 0.78f, p);
                    cv.drawLine(cx - r * 0.28f, hy + r * 0.5f, cx, hy + r * 0.78f, p);
                    cv.drawLine(cx + r * 0.28f, hy + r * 0.5f, cx, hy + r * 0.78f, p);
                }
            }
        }

        private void drawSun(Canvas cv, float cx, float cy, float r, boolean big) {
            p.setColor(0xFFFFC63B);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(dpV(1.8f));
            p.setStrokeCap(Paint.Cap.ROUND);
            for (int i = 0; i < 8; i++) {
                double a = Math.toRadians(i * 45);
                cv.drawLine(cx + (float) Math.cos(a) * r * 1.18f, cy + (float) Math.sin(a) * r * 1.18f,
                        cx + (float) Math.cos(a) * r * 1.6f, cy + (float) Math.sin(a) * r * 1.6f, p);
            }
            p.setStyle(Paint.Style.FILL);
            p.setShader(new android.graphics.RadialGradient(cx - r * 0.3f, cy - r * 0.3f, r * 1.3f,
                    new int[]{0xFFFFEBAD, 0xFFF6B32D, 0xFFC97D0E}, null, Shader.TileMode.CLAMP));
            cv.drawCircle(cx, cy, r, p);
        }

        private static float dpV(float v) {
            return v * android.content.res.Resources.getSystem().getDisplayMetrics().density;
        }

        private static int shade(int c, float f) {
            int r = (int) (android.graphics.Color.red(c) * f);
            int g = (int) (android.graphics.Color.green(c) * f);
            int b = (int) (android.graphics.Color.blue(c) * f);
            return 0xFF000000 | (r << 16) | (g << 8) | b;
        }
    }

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
