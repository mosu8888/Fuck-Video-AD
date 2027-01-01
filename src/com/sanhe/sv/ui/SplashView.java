package com.sanhe.sv.ui;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.sanhe.sv.R;

/**
 * v3.4 launch screen: app icon + 「上滑」 + spinner (v3.6: no platform subtitle) while the first batch is loading and the
 * first clip is getting ready. Stays opaque over the feed until then, so the viewer never stares
 * at a black screen. On failure it says why and offers 重试; when ready the host slides it up.
 */
public class SplashView extends FrameLayout {
    public interface Listener { void onRetry(); }

    private final Listener listener;
    private final SpinnerView spinner;
    private final TextView status;
    private final TextView retry;

    private int dp(float v) { return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()); }

    public SplashView(Context c, Listener l) {
        super(c);
        this.listener = l;
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xFF121218, 0xFF1C1C26, 0xFF121218});
        setBackground(bg);
        setClickable(true);       // swallow touches while it is on screen

        LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);

        ImageView logo = new ImageView(c);
        logo.setImageResource(R.mipmap.ic_launcher);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        col.addView(logo, new LinearLayout.LayoutParams(dp(104), dp(104)));

        TextView name = new TextView(c);
        name.setText("上滑");
        name.setTextColor(Color.WHITE);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 34);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setGravity(Gravity.CENTER);
        name.setLetterSpacing(0.08f);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        nlp.topMargin = dp(14);
        col.addView(name, nlp);

        // v17.70: 启动页一眼看懂功能：一句话 + 平台 + 功能小标签
        TextView slogan = new TextView(c);
        slogan.setText("五大平台，一个上滑");
        slogan.setTextColor(0xE6FFFFFF);
        slogan.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        slogan.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(8);
        col.addView(slogan, slp);

        TextView sources = new TextView(c);
        sources.setText("抖音 · 快手 · B站 · 腾讯视频 · 微博");
        sources.setTextColor(0x99FFFFFF);
        sources.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        sources.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams solp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        solp.topMargin = dp(6);
        col.addView(sources, solp);

        String[][] feats = {{"上滑刷视频", "长按 2.5 倍速"}, {"复制链接解析", "图文左右滑"}, {"无水印下载", "自动滑 · 清屏"}};
        LinearLayout grid = new LinearLayout(c);
        grid.setOrientation(LinearLayout.VERTICAL);
        grid.setGravity(Gravity.CENTER_HORIZONTAL);
        for (String[] rowF : feats) {
            LinearLayout row = new LinearLayout(c);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER);
            for (String f : rowF) {
                TextView chip = new TextView(c);
                chip.setText(f);
                chip.setTextColor(0xE6FFFFFF);
                chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                chip.setGravity(Gravity.CENTER);
                chip.setPadding(dp(14), dp(7), dp(14), dp(7));
                GradientDrawable cb = new GradientDrawable();
                cb.setColor(0x1FFFFFFF);
                cb.setCornerRadius(dp(16));
                cb.setStroke(Math.max(1, dp(1)), 0x33FFFFFF);
                chip.setBackground(cb);
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                clp.leftMargin = dp(5); clp.rightMargin = dp(5); clp.topMargin = dp(5); clp.bottomMargin = dp(5);
                row.addView(chip, clp);
            }
            grid.addView(row);
        }
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        glp.topMargin = dp(26);
        col.addView(grid, glp);

        // v17.74: 启动页不显示转圈，加载指示在启动页下层的视频页上
        spinner = new SpinnerView(c);
        spinner.setVisibility(GONE);

        status = new TextView(c);
        status.setText("");   // v17.74: 加载指示在下层视频页，启动页只在出错/太慢时说话
        status.setTextColor(0xCCFFFFFF);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        status.setGravity(Gravity.CENTER);
        status.setLineSpacing(dp(3), 1f);
        LinearLayout.LayoutParams stlp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        stlp.topMargin = dp(30);
        stlp.leftMargin = dp(28);
        stlp.rightMargin = dp(28);
        col.addView(status, stlp);

        retry = new TextView(c);
        retry.setText("重试");
        retry.setTextColor(Color.WHITE);
        retry.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        retry.setTypeface(Typeface.DEFAULT_BOLD);
        retry.setGravity(Gravity.CENTER);
        retry.setPadding(dp(30), dp(10), dp(30), dp(10));
        GradientDrawable rb = new GradientDrawable();
        rb.setShape(GradientDrawable.RECTANGLE);
        rb.setColor(0x33FFFFFF);
        rb.setCornerRadius(dp(24));
        rb.setStroke(Math.max(1, dp(1)), 0x66FFFFFF);
        retry.setBackground(rb);
        retry.setVisibility(GONE);
        retry.setClickable(true);
        retry.setOnClickListener(new OnClickListener() { @Override public void onClick(View v) {
            showLoading();
            if (listener != null) listener.onRetry();
        }});
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(18);
        col.addView(retry, rlp);

        addView(col, new FrameLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        // slow hint after a while (set by the host timer)
        postDelayed(new Runnable() { @Override public void run() {
            if (retry.getVisibility() != VISIBLE && spinner.getVisibility() == VISIBLE) status.setText("网络有点慢，还在加载…");
        }}, 6000);
    }

    public void showLoading() {
        spinner.setVisibility(GONE);
        retry.setVisibility(GONE);
        status.setText("");
    }

    /** Still loading but slower than usual: keep the spinner, say so, and offer 重试. */
    public void showSlow() {
        spinner.setVisibility(GONE);
        status.setText("还在加载，网络有点慢…\n可以点下面重试");
        retry.setVisibility(VISIBLE);
    }

    public void showError(String msg) {
        spinner.setVisibility(GONE);
        status.setText((msg == null || msg.isEmpty() ? "加载失败" : msg) + "\n请检查网络后重试");
        retry.setVisibility(VISIBLE);
    }
}
