package com.sanhe.sv.ui;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.sanhe.sv.model.Comment;
import com.sanhe.sv.model.Item;
import com.sanhe.sv.net.DouyinApi;
import com.sanhe.sv.net.KsApi;

import java.util.ArrayList;
import java.util.List;

/** Read-only comment list (no input box), loaded from the platform's web comment API. */
public class CommentsDialog {
    public static void show(Context ctx, String platform, Item item, DouyinApi dy, KsApi ks) {
        final Dialog d = new Dialog(ctx);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        final Handler main = new Handler(Looper.getMainLooper());
        int pad = (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 16, ctx.getResources().getDisplayMetrics());

        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xF2161618);
        root.setPadding(pad, pad / 2, pad, pad / 2);

        LinearLayout head = new LinearLayout(ctx);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(ctx);
        title.setText("评论" + (item.commentCount > 0 ? " · " + item.commentCount : ""));
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        title.getPaint().setFakeBoldText(true);
        head.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView close = new TextView(ctx);
        close.setText("关闭");
        close.setTextColor(0xFF9E9E9E);
        close.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        int cp = (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 10, ctx.getResources().getDisplayMetrics());
        close.setPadding(cp, cp, cp, cp);
        close.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { d.dismiss(); } });
        head.addView(close);
        root.addView(head);

        final LinearLayout status = new LinearLayout(ctx);
        status.setOrientation(LinearLayout.VERTICAL);
        status.setGravity(Gravity.CENTER);
        status.setPadding(0, pad * 2, 0, pad * 2);
        final ProgressBar bar = new ProgressBar(ctx);
        status.addView(bar, new LinearLayout.LayoutParams(pad * 2, pad * 2));
        final TextView statusText = new TextView(ctx);
        statusText.setTextColor(0xFFBDBDBD);
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        statusText.setGravity(Gravity.CENTER);
        statusText.setPadding(pad, pad, pad, pad);
        status.addView(statusText, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(status, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        final ListView list = new ListView(ctx);
        list.setDivider(null);
        list.setDividerHeight(0);
        list.setBackgroundColor(Color.TRANSPARENT);
        list.setVisibility(View.GONE);
        root.addView(list, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        final TextView more = new TextView(ctx);
        more.setText("加载更多");
        more.setTextColor(0xFF8AB4F8);
        more.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        more.setGravity(Gravity.CENTER);
        more.setPadding(cp, (int)(cp * 1.5f), cp, (int)(cp * 1.5f));
        more.setVisibility(View.GONE);
        root.addView(more, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        d.setContentView(root);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(0xF2161618));
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, (int) (ctx.getResources().getDisplayMetrics().heightPixels * 0.72));
            w.setGravity(Gravity.BOTTOM);
        }
        d.setCanceledOnTouchOutside(true);

        final CommentAdapter adapter = new CommentAdapter(ctx);
        list.setAdapter(adapter);

        final int[] cursor = {0};
        final boolean[] hasMore = {false};
        final boolean[] loading = {false};

        if ("xhs".equals(platform)) {
            bar.setVisibility(View.GONE);
            statusText.setText("小红书暂未开放");
        } else if ("ks".equals(platform)) {
            statusText.setText("正在加载评论…");
            new Thread(new Runnable() { @Override public void run() {
                try {
                    final KsApi.CommentResult r = ks.comments(item.id);
                    main.post(new Runnable() { @Override public void run() {
                        bar.setVisibility(View.GONE);
                        if (r.comments.isEmpty()) {
                            statusText.setText(r.message);
                        } else {
                            status.setVisibility(View.GONE);
                            list.setVisibility(View.VISIBLE);
                            adapter.addAll(r.comments);
                        }
                    }});
                } catch (Throwable t) {
                    final String msg = FeedManagerMessages.friendly(t);
                    main.post(new Runnable() { @Override public void run() { bar.setVisibility(View.GONE); statusText.setText(msg); } });
                }
            }}).start();
        } else {
            statusText.setText("正在加载评论…");
            more.setVisibility(View.GONE);
            more.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
                if (loading[0]) return;
                loadMore(dy, item, main, adapter, status, statusText, bar, list, more, cursor, hasMore, loading, true);
            }});
            loadMore(dy, item, main, adapter, status, statusText, bar, list, more, cursor, hasMore, loading, false);
        }
        d.show();
    }

    private static void loadMore(final DouyinApi dy, final Item item, final Handler main, final CommentAdapter adapter,
                                 final LinearLayout status, final TextView statusText, final ProgressBar bar,
                                 final ListView list, final TextView more, final int[] cursor, final boolean[] hasMore,
                                 final boolean[] loading, final boolean isMore) {
        loading[0] = true;
        if (isMore) more.setText("加载中…");
        final int c = cursor[0];
        new Thread(new Runnable() { @Override public void run() {
            try {
                final DouyinApi.CommentResult r = dy.comments(item.id, c);
                main.post(new Runnable() { @Override public void run() {
                    loading[0] = false;
                    bar.setVisibility(View.GONE);
                    if (!r.comments.isEmpty()) {
                        adapter.addAll(r.comments);
                        cursor[0] = adapter.getCount();
                        hasMore[0] = r.hasMore;
                        status.setVisibility(View.GONE);
                        list.setVisibility(View.VISIBLE);
                        more.setVisibility(r.hasMore ? View.VISIBLE : View.GONE);
                        more.setText("加载更多");
                    } else {
                        if (adapter.getCount() == 0) {
                            status.setVisibility(View.VISIBLE);
                            statusText.setText(r.message.isEmpty() ? "还没有评论" : r.message);
                        }
                        more.setVisibility(View.GONE);
                    }
                }});
            } catch (Throwable t) {
                final String msg = FeedManagerMessages.friendly(t);
                main.post(new Runnable() { @Override public void run() {
                    loading[0] = false;
                    bar.setVisibility(View.GONE);
                    if (adapter.getCount() == 0) { statusText.setText(msg); } else { more.setText("加载失败，点这里重试"); more.setVisibility(View.VISIBLE); }
                }});
            }
        }}).start();
    }

    static class CommentAdapter extends BaseAdapter {
        private final Context ctx;
        private final List<Comment> data = new ArrayList<>();
        CommentAdapter(Context c) { ctx = c; }
        void addAll(List<Comment> more) { data.addAll(more); notifyDataSetChanged(); }
        @Override public int getCount() { return data.size(); }
        @Override public Object getItem(int position) { return data.get(position); }
        @Override public long getItemId(int position) { return position; }
        @Override public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout row;
            if (convertView instanceof LinearLayout) row = (LinearLayout) convertView;
            else {
                row = new LinearLayout(ctx);
                row.setOrientation(LinearLayout.VERTICAL);
                int p = (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 14, ctx.getResources().getDisplayMetrics());
                row.setPadding(0, p, 0, p);
                row.setLayoutParams(new AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                TextView sub = new TextView(ctx);
                sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                sub.setTextColor(0xFF8A8A8E);
                TextView body = new TextView(ctx);
                body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                body.setTextColor(0xFFEDEDED);
                body.setLineSpacing(0, 1.15f);
                row.addView(sub);
                row.addView(body);
            }
            Comment c = data.get(position);
            TextView sub = (TextView) row.getChildAt(0);
            TextView body = (TextView) row.getChildAt(1);
            sub.setText((c.author == null || c.author.isEmpty() ? "网友" : c.author) + (c.likes > 0 ? "　·　" + c.likes + " 赞" : ""));
            body.setText(c.text == null ? "" : c.text);
            return row;
        }
    }
}
