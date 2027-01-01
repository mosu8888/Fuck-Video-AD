package com.sanhe.sv.ui;

import android.view.MotionEvent;
import android.view.View;

/**
 * v5.6: 按钮 / 按钮列 / 底部平台图标 区域上的「上滑 / 下滑」转交给视频列表。
 *
 * 做法：返回 false 让按钮自己接 DOWN（按下态、点击都正常）；手指移动超过 touchSlop 且以竖直方向为主时，
 * 立即取消按钮的长按/按下态，并把这一笔手势（补发原始 DOWN + 当前 MOVE）换算到页面坐标转发给 FeedPage 的
 * 触摸处理（即视频列表的上滑/下滑逻辑）；之后这一笔手势的 MOVE/UP 全部由这里吃掉（return true），
 * 按钮自身的 onClick 不会触发。短按（没超过阈值）照旧走按钮自己的点击。
 */
public class SwipeForward implements View.OnTouchListener {
    public interface Target { void onSwipeForward(MotionEvent pageEvent); }

    private final View page;
    private final Target target;
    private final int slop;
    private float downRawX, downRawY;
    private boolean stealing = false;
    private MotionEvent downEv = null;

    public SwipeForward(View page, int slop, Target target) {
        this.page = page;
        this.slop = slop;
        this.target = target;
    }

    /** Copy of the event re-expressed in `page`-local coordinates (robust to translations / scale of the button). */
    private static MotionEvent toPage(View page, MotionEvent e) {
        MotionEvent c = MotionEvent.obtain(e);
        try {
            int[] loc = new int[2];
            page.getLocationOnScreen(loc);
            c.offsetLocation(e.getRawX() - e.getX() - loc[0], e.getRawY() - e.getY() - loc[1]);
        } catch (Throwable ignored) {}
        return c;
    }

    private void deliver(MotionEvent e) {
        MotionEvent c;
        try { c = toPage(page, e); } catch (Throwable t) { return; }
        try { target.onSwipeForward(c); } catch (Throwable ignored) {}
        try { c.recycle(); } catch (Throwable ignored) {}
    }

    private void clearDown() {
        if (downEv != null) { try { downEv.recycle(); } catch (Throwable ignored) {} downEv = null; }
    }

    @Override public boolean onTouch(View v, MotionEvent e) {
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN) {
            stealing = false;
            downRawX = e.getRawX(); downRawY = e.getRawY();
            clearDown();
            downEv = MotionEvent.obtain(e);
            return false;                       // button handles the press itself
        }
        if (a == MotionEvent.ACTION_POINTER_DOWN) { clearDown(); return false; }   // multi-touch: not a swipe
        if (stealing) {
            if (a == MotionEvent.ACTION_MOVE) { deliver(e); return true; }
            if (a == MotionEvent.ACTION_UP) { deliver(e); }          // let the list settle (swipe to next / spring back)
            stealing = false; clearDown();
            return true;                                             // swallow UP: the button must not click after a swipe
        }
        if (a == MotionEvent.ACTION_MOVE && downEv != null && e.getPointerCount() == 1) {
            float dx = e.getRawX() - downRawX, dy = e.getRawY() - downRawY;
            if (Math.abs(dy) > slop && Math.abs(dy) > Math.abs(dx) * 1.15f) {
                stealing = true;
                try { v.cancelLongPress(); } catch (Throwable ignored) {}
                try { v.setPressed(false); } catch (Throwable ignored) {}
                deliver(downEv);
                deliver(e);
                return true;
            }
        }
        if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) { clearDown(); }
        return false;
    }
}
