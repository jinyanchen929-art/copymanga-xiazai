package com.copymanga.mobile;

import android.content.Context;
import android.graphics.Color;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.animation.ValueAnimator;
import android.widget.ImageView;
import android.widget.LinearLayout;

import java.util.ArrayList;
import java.util.List;

/**
 * 单页横向翻页视图（左右滑动翻页，支持 RTL 从右往左）。
 * 自绘实现，避免依赖 AndroidX ViewPager / 已废弃的 Gallery。
 *
 * 手势：
 *  - 横向拖动超过 1/3 页宽 → 翻到相邻页（带跟手动画）
 *  - 未拖动的点击按屏幕区域响应：左 1/3 上一页 / 右 1/3 下一页 / 中间 切换工具栏
 */
public class PagerView extends ViewGroup {

    public interface OnPageListener {
        /** 页码变化 */
        void onPageChanged(int index, int total);

        /** 末页继续滑动 → 下一章 */
        void onSwipeNextChapter();

        /** 【v3.2】首页反向滑动 → 上一章 */
        void onSwipePrevChapter();

        /** 点击区域：0=左 1=中 2=右 */
        void onTapArea(int area);

        /** 用户主动滑动（用于暂停自动翻页） */
        void onUserInteract();
    }

    private final ArrayList<ImageView> pages = new ArrayList<>();
    private final ArrayList<String> pageUrls = new ArrayList<>();
    /** 只预加载当前页附近，避免一次性请求上百张图 */
    private static final int PRELOAD = 2;
    private final Context ctx;
    private int cur = 0;
    private float downX, downY, dx;
    private boolean moved;
    private int slop;
    private boolean rtl = false;
    private OnPageListener listener;
    /** 打开页面后的短暂保护期 + 连续点击去抖，避免"刚打开就翻页" */
    private long ignoreUntil = 0;
    /** 【v2.3】保护期是否已用掉（只在首次进入生效，切章/重试不再重置） */
    private boolean firstShown = false;
    private long lastTapAt = 0;

    public PagerView(Context c) {
        super(c);
        ctx = c;
        slop = android.view.ViewConfiguration.get(c).getScaledTouchSlop();
        setClipChildren(true);
        setBackgroundColor(0xFF0D0D12);
    }

    public void setOnPageListener(OnPageListener l) { listener = l; }

    public void setRtl(boolean r) { rtl = r; requestLayout(); }

    public int getCurrent() { return cur; }

    public int getCount() { return pages.size(); }

    /** 设置当前页（数据索引） */
    public void setCurrent(int index, boolean animate) {
        if (pages.isEmpty()) { cur = 0; return; }
        cur = Math.max(0, Math.min(index, pages.size() - 1));
        offset = 0;
        layoutPages();
        updateWindow();
        notifyPage();
    }

    /** 重新加载页面（urls 为图片地址，可为 http 或 file:） */
    public void setPages(List<String> urls) {
        // 【v2.0】切章时先取消旧动画，否则旧章的动画结束回调会在新章数据上执行
        if (runningAnim != null) {
            try { runningAnim.cancel(); } catch (Exception ignored) {}
            runningAnim = null;
        }
        // 【v2.0】释放旧章的图片再移除 View，避免 Bitmap 随 View 一起滞留
        for (ImageView v : pages) {
            try { v.setImageDrawable(null); } catch (Exception ignored) {}
            removeView(v);
        }
        pages.clear();
        pageUrls.clear();
        loadedUrls.clear();
        cur = 0;
        offset = 0;
        // 【v2.3】保护期只在"首次进入阅读器"设置一次。
        // 之前每次 setPages（含切章、弱网重试）都重置为 now+700，
        // 弱网反复重试时点击会被无限期忽略 → 表现为"点了没反应"。
        if (!firstShown) {
            firstShown = true;
            ignoreUntil = android.os.SystemClock.uptimeMillis() + 700;
        }
        if (urls == null) return;
        for (String u : urls) {
            ImageView iv = new ImageView(ctx);
            iv.setAdjustViewBounds(true);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            iv.setBackgroundColor(0xFF0D0D12);
            addView(iv);
            pages.add(iv);
            pageUrls.add(u);
        }
        requestLayout();
        updateWindow();
        notifyPage();
    }

    /** 每个 ImageView 当前已加载的 URL（与 ImageView 的 tag 分开，避免互相覆盖） */
    private final ArrayList<String> loadedUrls = new ArrayList<>();

    /** 当前进行中的翻页动画（切章/销毁时必须取消，否则旧回调会写坏新章节状态） */
    private ValueAnimator runningAnim = null;
    private boolean destroyed = false;

    /** Activity 销毁时调用：取消动画并释放所有图片，避免内存泄漏与崩溃 */
    public void destroy() {
        destroyed = true;
        if (runningAnim != null) {
            try { runningAnim.cancel(); } catch (Exception ignored) {}
            runningAnim = null;
        }
        releaseAll();
    }

    /** 释放所有已加载的图片（切章时先释放旧章，避免内存峰值叠加） */
    private void releaseAll() {
        for (int i = 0; i < pages.size(); i++) {
            ImageView v = pages.get(i);
            try { v.setImageDrawable(null); } catch (Exception ignored) {}
        }
        for (int i = 0; i < loadedUrls.size(); i++) loadedUrls.set(i, null);
    }

    /** 懒加载：只加载当前页 ±PRELOAD 的图片，其余释放 */
    private void updateWindow() {
        int n = pages.size();
        int from = Math.max(0, cur - PRELOAD);
        int to = Math.min(n - 1, cur + PRELOAD);
        while (loadedUrls.size() < n) loadedUrls.add(null);
        for (int i = 0; i < n; i++) {
            ImageView v = pages.get(i);
            String url = i < pageUrls.size() ? pageUrls.get(i) : null;
            boolean need = i >= from && i <= to && url != null && !url.isEmpty();
            String loaded = loadedUrls.get(i);
            if (need) {
                if (!url.equals(loaded)) {
                    loadedUrls.set(i, url);
                    v.setImageDrawable(null);
                    ImgLoader.load(url, v);
                }
            } else if (loaded != null) {
                // 窗口外的页释放内存（但保留 loadedUrls 记录，回滑时能重新取到）
                loadedUrls.set(i, null);
                v.setImageDrawable(null);
            }
        }
    }

    private float offset = 0;

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = MeasureSpec.getSize(widthMeasureSpec);
        int h = MeasureSpec.getSize(heightMeasureSpec);
        setMeasuredDimension(w, h);
        for (ImageView v : pages) {
            v.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
        }
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        layoutPages();
    }

    /** 相对当前页定位：当前页永远占满视口(next 在左/右取决于 rtl) */
    private void layoutPages() {
        int n = pages.size();
        int w = getWidth();
        int h = getHeight();
        if (w == 0) return;
        for (int i = 0; i < n; i++) {
            int x = rtl ? (cur - i) * w : (i - cur) * w;
            int xx = x + (int) offset;
            pages.get(i).layout(xx, 0, xx + w, h);
        }
    }

    private void notifyPage() {
        if (listener != null) listener.onPageChanged(cur, pages.size());
    }

    // ------------------------------------------------------------ 手势

    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        return true;
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        int action = ev.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                downX = ev.getX();
                downY = ev.getY();
                dx = 0;
                moved = false;
                return true;

            case MotionEvent.ACTION_MOVE: {
                float x = ev.getX();
                float y = ev.getY();
                float mx = x - downX;
                float my = y - downY;
                if (!moved && Math.abs(mx) > slop && Math.abs(mx) > Math.abs(my)) {
                    moved = true;
                    if (listener != null) listener.onUserInteract();
                }
                if (moved) {
                    getParent().requestDisallowInterceptTouchEvent(true);
                    dx = mx;
                    layoutPages();
                }
                return true;
            }

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (!moved) {
                    handleTap(ev.getX());
                } else {
                    settle();
                }
                moved = false;
                return true;
            }
        }
        return super.onTouchEvent(ev);
    }

    private void handleTap(float x) {
        long now = android.os.SystemClock.uptimeMillis();
        // 【v2.3 关键修复】此前第一行是 `if (pages.isEmpty()) return;`：
        // 弱网时章节图片 URL 还没到手 → pages 为空 → 点击被完全吞掉，
        // 菜单栏永远出不来，用户卡在全黑页面（本次反馈的"点不出菜单"根因）。
        // 现在无论有没有图，点击都必须能调出菜单（中间区域切工具栏）。
        if (now < ignoreUntil) return;              // 刚打开页面，忽略误触
        if (now - lastTapAt < 220) return;          // 连续点击去抖
        lastTapAt = now;
        android.util.Log.i("CopyManga", "pager tap x=" + x + " w=" + getWidth()
                + " rtl=" + rtl + " pages=" + pages.size());
        int w = getWidth();
        if (w <= 0) { if (listener != null) listener.onTapArea(1); return; }
        int area;
        if (x < w / 3f) area = 0;
        else if (x > w * 2f / 3f) area = 2;
        else area = 1;
        // pages 为空时只响应"中间区域切菜单"，左右区域翻页无意义
        if (pages.isEmpty() && area != 1) return;
        if (listener != null) listener.onTapArea(area);
    }

    /** 松手：决定是否翻页 */
    private void settle() {
        android.util.Log.i("CopyManga", "pager settle dx=" + dx + " cur=" + cur);
        int w = getWidth();
        float effective = rtl ? -dx : dx;
        float threshold = w / 3f;
        int target = cur;
        if (effective < -threshold) target = cur + 1;
        else if (effective > threshold) target = cur - 1;
        final int t = target;
        if (target >= pages.size() && Math.abs(effective) > threshold) {
            // 末页继续滑 → 进入下一章
            animateOffset(0);
            if (listener != null) listener.onSwipeNextChapter();
            return;
        }
        if (target < 0 && Math.abs(effective) > threshold) {
            // 【v3.2】首页反向滑 → 进入上一章
            animateOffset(0);
            if (listener != null) listener.onSwipePrevChapter();
            return;
        }
        if (target < 0 || target >= pages.size()) {
            animateOffset(0);   // 越界回弹
            return;
        }
        animateOffset(0, new Runnable() {
            @Override
            public void run() {
                // 【v2.0】切章后 pages 已换，旧目标页码可能越界 → clamp
                if (pages.isEmpty()) return;
                cur = Math.max(0, Math.min(t, pages.size() - 1));
                offset = 0;
                layoutPages();
                updateWindow();
                notifyPage();
            }
        });
    }

    private void animateOffset(float to) {
        animateOffset(to, null);
    }

    private void animateOffset(float to, final Runnable end) {
        if (destroyed) return;
        if (runningAnim != null) {
            try { runningAnim.cancel(); } catch (Exception ignored) {}
        }
        final float from = offset;
        ValueAnimator va = ValueAnimator.ofFloat(from, to);
        runningAnim = va;
        final boolean[] animCancelled = new boolean[]{false};
        va.setDuration(180);
        va.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                if (destroyed) return;
                try {
                    offset = (Float) animation.getAnimatedValue();
                    layoutPages();
                } catch (Exception ignored) {
                }
            }
        });
        va.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                if (runningAnim == animation) runningAnim = null;
                // 【v2.0】动画被取消（切章/销毁）时不要执行结束回调
                if (destroyed || animCancelled[0]) return;
                if (end != null) {
                    try { end.run(); } catch (Exception ignored) {}
                }
            }

            @Override
            public void onAnimationCancel(android.animation.Animator animation) {
                animCancelled[0] = true;
            }
        });
        va.start();
    }

    /** 按钮/自动翻页：滑到相邻页（带动画） */
    public void turn(int dir) {
        if (pages.isEmpty()) return;
        int target = cur + dir;
        if (target < 0 || target >= pages.size()) return;
        if (listener != null) listener.onUserInteract();
        final int t = target;
        // RTL：下一页在左侧 → 内容整体右移 w；LTR：下一页在右侧 → 内容左移 w
        final float to = rtl ? dir * getWidth() : -dir * getWidth();
        animateOffset(to, new Runnable() {
            @Override
            public void run() {
                if (pages.isEmpty()) return;
                // 【v2.0】clamp 防止切章后旧目标越界
                cur = Math.max(0, Math.min(t, pages.size() - 1));
                offset = 0;
                layoutPages();
                // 【关键】必须重新加载新页图片，否则整屏黑（此前遗漏导致黑屏）
                updateWindow();
                notifyPage();
            }
        });
    }
}
