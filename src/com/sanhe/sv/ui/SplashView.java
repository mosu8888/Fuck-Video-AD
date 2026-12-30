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
 * v3.4 launch screen: app icon + 「上滑」 + spinner while the first batch is loading and the
 * first clip is getting ready. Stays opaque over the feed until then, so the viewer never stares
 * at a black screen. On failure it says why and offers 重试; when ready the host slides it up.
 */
public class SplashView extends FrameLayout {
    public interface Listener { void onRetry(); }

    private final Listener listener;
    private final SpinnerView spinner;
    private final TextView status;
    private final TextView retry;
    private final TextView sub;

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
        logo.setImageResource(R.drawable.ic_launcher);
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

        sub = new TextView(c);
        sub.setText("小抖 · 小快 · 小B");
        sub.setTextColor(0xB3FFFFFF);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        sub.setGravity(Gravity.CENTER);
        sub.setLetterSpacing(0.12f);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(8);
        col.addView(sub, slp);

        spinner = new SpinnerView(c);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(dp(46), dp(46));
        plp.topMargin = dp(56);
        plp.gravity = Gravity.CENTER_HORIZONTAL;
        col.addView(spinner, plp);

        status = new TextView(c);
        status.setText("正在加载…");
        status.setTextColor(0xCCFFFFFF);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        status.setGravity(Gravity.CENTER);
        status.setLineSpacing(dp(3), 1f);
        LinearLayout.LayoutParams stlp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        stlp.topMargin = dp(16);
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
        spinner.setVisibility(VISIBLE);
        retry.setVisibility(GONE);
        status.setText("正在加载…");
    }

    /** Still loading but slower than usual: keep the spinner, say so, and offer 重试. */
    public void showSlow() {
        spinner.setVisibility(VISIBLE);
        status.setText("还在加载，网络有点慢…\n可以点下面重试");
        retry.setVisibility(VISIBLE);
    }

    public void showError(String msg) {
        spinner.setVisibility(GONE);
        status.setText((msg == null || msg.isEmpty() ? "加载失败" : msg) + "\n请检查网络后重试");
        retry.setVisibility(VISIBLE);
    }
}
