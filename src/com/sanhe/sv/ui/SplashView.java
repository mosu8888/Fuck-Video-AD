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
 * 启动页使用用户提供的整屏设计图。加载时机、滑动关闭和错误重试接口保持不变。
 */
public class SplashView extends FrameLayout {
    public interface Listener { void onRetry(); }

    private final Listener listener;
    private final LinearLayout errorBox;
    private final TextView status;
    private final TextView retry;

    private int dp(float v) { return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()); }

    public SplashView(Context c, Listener l) {
        super(c);
        this.listener = l;
        setBackgroundColor(Color.BLACK);
        setClickable(true);   // 吞掉启动页期间的触摸，逻辑保持原样

        ImageView image = new ImageView(c);
        image.setImageResource(R.drawable.splash_page);
        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        image.setContentDescription("上滑启动页");
        addView(image, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        errorBox = new LinearLayout(c);
        errorBox.setOrientation(LinearLayout.VERTICAL);
        errorBox.setGravity(Gravity.CENTER_HORIZONTAL);
        errorBox.setPadding(dp(24), dp(18), dp(24), dp(20));
        GradientDrawable eb = new GradientDrawable();
        eb.setColor(0xC8181820);
        eb.setCornerRadius(dp(22));
        eb.setStroke(Math.max(1, dp(1)), 0x55FFFFFF);
        errorBox.setBackground(eb);
        errorBox.setVisibility(GONE);

        status = new TextView(c);
        status.setText("");
        status.setTextColor(0xE6FFFFFF);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        status.setGravity(Gravity.CENTER);
        status.setLineSpacing(dp(3), 1f);
        errorBox.addView(status, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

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
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(14);
        errorBox.addView(retry, rlp);

        addView(errorBox, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
    }

    public void showLoading() {
        retry.setVisibility(GONE);
        status.setText("");
        errorBox.setVisibility(GONE);
    }

    public void showSlow() {
        status.setText("还在加载，网络有点慢…\n可以点下面重试");
        retry.setVisibility(VISIBLE);
        errorBox.setVisibility(VISIBLE);
    }

    public void showError(String msg) {
        status.setText((msg == null || msg.isEmpty() ? "加载失败" : msg) + "\n请检查网络后重试");
        retry.setVisibility(VISIBLE);
        errorBox.setVisibility(VISIBLE);
    }
}
