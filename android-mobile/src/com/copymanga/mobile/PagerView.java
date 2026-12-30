package com.copymanga.mobile;

import android.content.Context;
import android.graphics.Matrix;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.animation.ValueAnimator;
import android.widget.ImageView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/**
 * 阅读器翻页视图（升级版）：
 *  - 单页 / 双页跨页并排（Slot 槽位游标，跨页大图独占整屏跨栏，窄屏回落单页）
 *  - 四态手势状态机：NORMAL(翻页) / PINCH(双指缩放) / PAN(放大平移) / FLING(动画锁)
 *  - 缩放矩阵只作用于当前页 ImageView（ScaleType.MATRIX），不缩放 PagerView 整体
 *  - pages/pageUrls 与图片 URL 1:1，getCurrent()/onPageChanged() 恒为图索引
 *
 * 保留既有 ignoreUntil / lastTapAt / firstShown / settle() / turn() / runningAnim / destroyed
 * 与弱网空 pages 时中区仍可呼出菜单的修复。
 */
public class PagerView extends ViewGroup {

    public interface OnPageListener {
        /** 页码变化（index 恒为图索引，total 恒为图片数） */
        void onPageChanged(int index, int total);

        /** 末页继续滑动 → 下一章 */
        void onSwipeNextChapter();

        /** 【v3.2】首页反向滑动 → 上一章 */
        void onSwipePrevChapter();

        /** 点击区域：0=左 1=中 2=右 */
        void onTapArea(int area);

        /** 用户主动滑动（用于暂停自动翻页） */
        void onUserInteract();

        /** 缩放态变化（PAN/PINCH 为 true，用于自动翻页互斥） */
        void onZoomStateChanged(boolean zoomed);
    }

    // 手势四态
    private static final int NORMAL = 0;
    private static final int PINCH = 1;
    private static final int PAN = 2;
    private static final int FLING = 3;
    private static final float ZOOM_EPS = 1.05f;

    /** 双页排版槽位：screen=屏序号，start=起始图索引，count=页数量，spread=跨页大图 */
    private static class Slot {
        final int screen;
        final int start;
        final int count;
        final boolean spread;
        Slot(int screen, int start, int count, boolean spread) {
            this.screen = screen;
            this.start = start;
            this.count = count;
            this.spread = spread;
        }
    }

    /** 单页缩放/平移状态（作用于该页 ImageView 的 Matrix） */
    private static class ZoomState {
        float baseScale = 1f;
        float matrixScale = 1f;
        float panX = 0f;
        float panY = 0f;
        int bw = 0, bh = 0;      // 实际解码后位图尺寸
        int vw = 0, vh = 0;      // ImageView 视口尺寸
        float effScale() { return baseScale > 0f ? matrixScale / baseScale : 1f; }
        void reset() { matrixScale = baseScale; panX = 0f; panY = 0f; }
    }

    private final ArrayList<ImageView> pages = new ArrayList<>();
    private final ArrayList<String> pageUrls = new ArrayList<>();
    private final ArrayList<Slot> slots = new ArrayList<>();
    private final ArrayList<Integer> pageSlot = new ArrayList<>();
    private final ArrayList<ZoomState> zooms = new ArrayList<>();
    /** url → {origW, origH, decW, decH} */
    private final HashMap<String, int[]> sizeMap = new HashMap<>();
    /** 图索引 → 手动跨页校正（R5.7 兜底） */
    private final HashMap<Integer, Boolean> manualSpread = new HashMap<>();
    private String slotsSignature = "";

    /** 只预加载当前页附近，避免一次性请求上百张图 */
    private static final int PRELOAD = 2;
    private final Context ctx;
    private int curSlot = 0;
    private float downX, downY, dx;
    private boolean moved;
    private float lastPanX, lastPanY;
    private int slop;
    private boolean rtl = false;
    private OnPageListener listener;
    /** 打开页面后的短暂保护期 + 连续点击去抖，避免"刚打开就翻页" */
    private long ignoreUntil = 0;
    /** 【v2.3】保护期是否已用掉（只在首次进入生效，切章/重试不再重置） */
    private boolean firstShown = false;
    private long lastTapAt = 0;

    // 双页 / 跨页 / 缩放配置
    private boolean doublePage = false;
    private float spreadT = 1.75f;
    private int fitMode = Prefs.FIT_PAGE;
    private int gestureState = NORMAL;
    private int activeIdx = -1;
    private long pinchEndGuard = 0;
    private ScaleGestureDetector scaleDetector;
    private GestureDetector tapDetector;

    public PagerView(Context c) {
        super(c);
        ctx = c;
        slop = android.view.ViewConfiguration.get(c).getScaledTouchSlop();
        setClipChildren(true);
        setBackgroundColor(0xFF0D0D12);
        scaleDetector = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScaleBegin(ScaleGestureDetector d) {
                gestureState = PINCH;
                dx = 0;
                offset = 0;
                moved = false;
                activeIdx = getCurrent();
                getParent().requestDisallowInterceptTouchEvent(true);
                return true;
            }

            @Override
            public boolean onScale(ScaleGestureDetector d) {
                if (gestureState != PINCH) return false;
                ZoomState z = activeZoom();
                if (z == null || z.bw <= 0 || z.bh <= 0) return false;
                float min = z.baseScale;
                float max = 4f * z.baseScale;
                float next = clamp(z.matrixScale * d.getScaleFactor(), min, max);
                if (Math.abs(next - z.matrixScale) < 0.0001f) return true;
                ImageView iv = pages.get(activeIdx);
                float fx = d.getFocusX() - iv.getLeft();
                float fy = d.getFocusY() - iv.getTop();
                zoomAround(z, fx, fy, next);
                return true;
            }
        });
        tapDetector = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDoubleTap(MotionEvent e) {
                return onDoubleTapAction(e);
            }
        });
    }

    public void setOnPageListener(OnPageListener l) { listener = l; }

    public void setRtl(boolean r) { rtl = r; requestLayout(); }

    /** 恒返回图索引（双页槽取起始图索引） */
    public int getCurrent() {
        if (slots.isEmpty()) return 0;
        int cs = Math.max(0, Math.min(curSlot, slots.size() - 1));
        return slots.get(cs).start;
    }

    public int getCount() { return pages.size(); }

    /** 设置双页模式（宽窄屏判定由 ReaderActivity 负责，窄屏应传 false） */
    public void setDoublePage(boolean on) {
        if (doublePage == on) return;
        doublePage = on;
        int keep = getCurrent();
        buildSlots();
        curSlot = slotOf(keep);
        offset = 0;
        gestureState = NORMAL;
        requestLayout();
        layoutPages();
        updateWindow();
        notifyPage();
    }

    /** 跨页大图宽高比阈值（如 1.75） */
    public void setSpreadThreshold(float t) {
        spreadT = t;
        int keep = getCurrent();
        buildSlots();
        curSlot = slotOf(keep);
        offset = 0;
        requestLayout();
        layoutPages();
        updateWindow();
        notifyPage();
    }

    /** 手动校正某页是否为跨页图（R5.7 兜底） */
    public void setManualSpread(int imageIndex, boolean spread) {
        if (imageIndex < 0 || imageIndex >= pages.size()) return;
        manualSpread.put(imageIndex, Boolean.valueOf(spread));
        int keep = getCurrent();
        buildSlots();
        curSlot = slotOf(keep);
        offset = 0;
        requestLayout();
        layoutPages();
        updateWindow();
        notifyPage();
    }

    /** 图片适配基准：FIT_PAGE / FIT_WIDTH / FIT_ORIGINAL */
    public void setFitMode(int fit) {
        fitMode = fit;
        resetZoom();
    }

    /** 复位所有页的缩放/平移矩阵（旋转、切模式、切章时调用） */
    public void resetZoom() {
        gestureState = NORMAL;
        for (int i = 0; i < pages.size(); i++) {
            ZoomState z = zooms.get(i);
            z.vw = pages.get(i).getWidth();
            z.vh = pages.get(i).getHeight();
            z.baseScale = computeBaseScale(z);
            z.reset();
            applyImageMatrix(i);
        }
        notifyZoom();
    }

    /** 设置当前页（参数恒为图索引） */
    public void setCurrent(int index, boolean animate) {
        if (pages.isEmpty() || slots.isEmpty()) { curSlot = 0; return; }
        curSlot = slotOf(index);
        offset = 0;
        gestureState = NORMAL;
        activeIdx = -1;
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
        zooms.clear();
        slots.clear();
        pageSlot.clear();
        manualSpread.clear();
        slotsSignature = "";
        curSlot = 0;
        offset = 0;
        gestureState = NORMAL;
        activeIdx = -1;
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
            zooms.add(new ZoomState());
        }
        buildSlots();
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

    // ------------------------------------------------------------ 双页槽位 / 跨页判定

    /** 基于当前页尺寸信息与双页开关重建槽位表 */
    private void buildSlots() {
        slots.clear();
        pageSlot.clear();
        int n = pageUrls.size();
        int sp = 0;
        int screen = 0;
        StringBuilder sig = new StringBuilder();
        while (sp < n) {
            if (isSpread(sp)) {
                slots.add(new Slot(screen++, sp, 1, true));
                for (int j = 0; j < 1; j++) pageSlot.add(screen - 1);
                sig.append(screen - 1).append(':').append(sp).append(":1:S;");
                sp += 1;
            } else if (doublePage && sp + 1 < n && !isSpread(sp + 1)) {
                slots.add(new Slot(screen++, sp, 2, false));
                for (int j = 0; j < 2; j++) pageSlot.add(screen - 1);
                sig.append(screen - 1).append(':').append(sp).append(":2:N;");
                sp += 2;
            } else {
                slots.add(new Slot(screen++, sp, 1, false));
                pageSlot.add(screen - 1);
                sig.append(screen - 1).append(':').append(sp).append(":1:N;");
                sp += 1;
            }
        }
        slotsSignature = sig.toString();
    }

    /** 跨页大图判定：aspect >= T 且宽度 >= 1200px，或 URL 含标记，或手动校正 */
    private boolean isSpread(int idx) {
        if (idx < 0 || idx >= pageUrls.size()) return false;
        Boolean m = manualSpread.get(idx);
        if (m != null) return m.booleanValue();
        String u = pageUrls.get(idx);
        if (u == null) return false;
        String lu = u.toLowerCase();
        if (lu.contains("spread") || lu.contains("double") || lu.contains("跨页")) return true;
        int[] sz = sizeMap.get(u);
        if (sz == null || sz[0] <= 0 || sz[1] <= 0) return false;
        float aspect = sz[0] / (float) sz[1];
        return aspect >= spreadT && sz[0] >= 1200;
    }

    /** 由图索引反查所在槽位 */
    private int slotOf(int imageIndex) {
        for (int i = 0; i < slots.size(); i++) {
            Slot s = slots.get(i);
            if (imageIndex >= s.start && imageIndex < s.start + s.count) return i;
        }
        return 0;
    }

    /** 按槽位类型计算 ImgLoader 采样宽度（双页半宽 → 采样减半；1:1 设上限防 OOM） */
    private int reqWidthFor(int imageIndex) {
        int vw = getWidth() > 0 ? getWidth()
                : getResources().getDisplayMetrics().widthPixels;
        int si = (imageIndex >= 0 && imageIndex < pageSlot.size()) ? pageSlot.get(imageIndex) : -1;
        Slot s = (si >= 0 && si < slots.size()) ? slots.get(si) : null;
        int w = (doublePage && s != null && s.count == 2 && !s.spread) ? vw / 2 : vw;
        if (fitMode == Prefs.FIT_ORIGINAL) {
            float d = getResources().getDisplayMetrics().density;
            w = Math.min((int) (vw * d), 4096);
        }
        return Math.max(1, w);
    }

    /** 懒加载：按当前槽位 ±PRELOAD 窗口加载图片，窗口外释放 */
    private void updateWindow() {
        int n = pages.size();
        if (n == 0 || slots.isEmpty()) return;
        while (loadedUrls.size() < n) loadedUrls.add(null);
        int window = doublePage ? 1 : PRELOAD;
        int lo = Math.max(0, curSlot - window);
        int hi = Math.min(slots.size() - 1, curSlot + window);
        boolean[] need = new boolean[n];
        for (int s = lo; s <= hi; s++) {
            Slot sl = slots.get(s);
            for (int j = 0; j < sl.count; j++) {
                int idx = sl.start + j;
                if (idx >= 0 && idx < n) need[idx] = true;
            }
        }
        for (int i = 0; i < n; i++) {
            ImageView v = pages.get(i);
            String url = i < pageUrls.size() ? pageUrls.get(i) : null;
            boolean want = need[i] && url != null && !url.isEmpty();
            String loaded = loadedUrls.get(i);
            if (want) {
                if (!url.equals(loaded)) {
                    loadedUrls.set(i, url);
                    v.setImageDrawable(null);
                    zooms.get(i).reset();
                    ImgLoader.load(url, v, reqWidthFor(i), makeSizeCallback(i, url));
                }
            } else if (loaded != null) {
                // 窗口外的页释放内存（但保留 loadedUrls 记录，回滑时能重新取到）
                loadedUrls.set(i, null);
                v.setImageDrawable(null);
                zooms.get(i).reset();
            }
        }
    }

    /** 图片尺寸回传：更新 sizeMap、必要时重排槽位并应用缩放矩阵 */
    private ImgLoader.SizeCallback makeSizeCallback(final int idx, final String url) {
        return new ImgLoader.SizeCallback() {
            public void onSize(int origW, int origH, int decW, int decH) {
                if (destroyed) return;
                sizeMap.put(url, new int[]{origW, origH, decW, decH});
                int keep = getCurrent();
                String before = slotsSignature;
                buildSlots();
                if (!slotsSignature.equals(before)) {
                    curSlot = slotOf(keep);
                    offset = 0;
                    requestLayout();
                    layoutPages();
                    updateWindow();
                    notifyPage();
                }
                if (idx >= 0 && idx < zooms.size() && decW > 0 && decH > 0) {
                    ZoomState z = zooms.get(idx);
                    z.bw = decW;
                    z.bh = decH;
                    z.vw = pages.get(idx).getWidth();
                    z.vh = pages.get(idx).getHeight();
                    z.baseScale = computeBaseScale(z);
                    z.reset();
                    applyImageMatrix(idx);
                }
            }
        };
    }

    private float offset = 0;

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = MeasureSpec.getSize(widthMeasureSpec);
        int h = MeasureSpec.getSize(heightMeasureSpec);
        setMeasuredDimension(w, h);
        for (int i = 0; i < pages.size(); i++) {
            int si = (i < pageSlot.size()) ? pageSlot.get(i) : -1;
            Slot s = (si >= 0 && si < slots.size()) ? slots.get(si) : null;
            int cw = (doublePage && s != null && s.count == 2 && !s.spread) ? w / 2 : w;
            pages.get(i).measure(MeasureSpec.makeMeasureSpec(cw, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
        }
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        layoutPages();
    }

    /** 槽位排版：当前槽占满视口；双页并排按 rtl；跨页图独占整屏跨栏 */
    private void layoutPages() {
        int n = pages.size();
        int w = getWidth();
        int h = getHeight();
        if (w == 0 || slots.isEmpty()) return;
        for (int i = 0; i < n; i++) {
            int si = (i < pageSlot.size()) ? pageSlot.get(i) : -1;
            if (si < 0 || si >= slots.size()) continue;
            Slot s = slots.get(si);
            int baseX = rtl ? (curSlot - s.screen) * w : (s.screen - curSlot) * w;
            int subX = 0;
            int cw = w;
            if (doublePage && s.count == 2 && !s.spread) {
                cw = w / 2;
                if (i == s.start) subX = rtl ? cw : 0;
                else subX = rtl ? 0 : cw;
            }
            int xx = baseX + subX + (int) offset;
            pages.get(i).layout(xx, 0, xx + cw, h);
            if (zooms.get(i).bw > 0) applyImageMatrix(i);
        }
    }

    private void notifyPage() {
        if (listener != null) listener.onPageChanged(getCurrent(), pages.size());
    }

    private void notifyZoom() {
        if (listener != null) {
            listener.onZoomStateChanged(gestureState == PAN || gestureState == PINCH);
        }
    }

    // ------------------------------------------------------------ 缩放矩阵（单页 ImageView）

    private float computeBaseScale(ZoomState z) {
        if (z.bw <= 0 || z.bh <= 0 || z.vw <= 0 || z.vh <= 0) return 1f;
        if (fitMode == Prefs.FIT_WIDTH) return z.vw / (float) z.bw;
        if (fitMode == Prefs.FIT_ORIGINAL) return 1f;
        return Math.min(z.vw / (float) z.bw, z.vh / (float) z.bh);
    }

    private float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /** 把矩阵施加到单个 ImageView，并按可视边界钳制平移（不露整屏空白） */
    private void applyImageMatrix(int idx) {
        if (idx < 0 || idx >= pages.size()) return;
        ImageView iv = pages.get(idx);
        ZoomState z = zooms.get(idx);
        if (z.bw <= 0 || z.bh <= 0) {
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            return;
        }
        iv.setScaleType(ImageView.ScaleType.MATRIX);
        int newVw = iv.getWidth();
        int newVh = iv.getHeight();
        if (newVw != z.vw || newVh != z.vh) {
            // 视口尺寸变化（首次布局、旋转、单双页切换）：按比例缩放基准，保持 effScale 不变
            float oldBase = z.baseScale;
            z.vw = newVw;
            z.vh = newVh;
            z.baseScale = computeBaseScale(z);
            if (oldBase > 0f && z.baseScale > 0f && z.matrixScale > 0f) {
                float ratio = z.baseScale / oldBase;
                z.matrixScale *= ratio;
                z.panX *= ratio;
                z.panY *= ratio;
            } else {
                z.reset();
            }
        }
        float sc = clamp(z.matrixScale, z.baseScale, 4f * z.baseScale);
        z.matrixScale = sc;
        float sw = z.bw * sc;
        float sh = z.bh * sc;
        float tx0 = (z.vw - sw) / 2f;
        float ty0 = (z.vh - sh) / 2f;
        float tx = tx0 + z.panX;
        float ty = ty0 + z.panY;
        if (sw > z.vw) tx = clamp(tx, z.vw - sw, 0f); else tx = tx0;
        if (sh > z.vh) ty = clamp(ty, z.vh - sh, 0f); else ty = ty0;
        z.panX = tx - tx0;
        z.panY = ty - ty0;
        Matrix m = new Matrix();
        m.setScale(sc, sc);
        m.postTranslate(tx, ty);
        iv.setImageMatrix(m);
    }

    /** 以焦点 (fx,fy) 为固定点缩放（双击/捏合通用） */
    private void zoomAround(ZoomState z, float fx, float fy, float newScale) {
        float oldScale = z.matrixScale;
        if (oldScale <= 0f) oldScale = z.baseScale;
        float txOld = (z.vw - z.bw * oldScale) / 2f + z.panX;
        float tyOld = (z.vh - z.bh * oldScale) / 2f + z.panY;
        float ix = (fx - txOld) / oldScale;
        float iy = (fy - tyOld) / oldScale;
        float txNew = fx - ix * newScale;
        float tyNew = fy - iy * newScale;
        z.matrixScale = newScale;
        z.panX = txNew - (z.vw - z.bw * newScale) / 2f;
        z.panY = tyNew - (z.vh - z.bh * newScale) / 2f;
        applyImageMatrix(activeIdx);
    }

    private ZoomState activeZoom() {
        if (activeIdx < 0 || activeIdx >= zooms.size()) activeIdx = getCurrent();
        return (activeIdx >= 0 && activeIdx < zooms.size()) ? zooms.get(activeIdx) : null;
    }

    /** 双击：放大到 2×baseScale 或以触点还原；图片未加载则降级切换 fitMode */
    private boolean onDoubleTapAction(MotionEvent e) {
        if (android.os.SystemClock.uptimeMillis() < ignoreUntil) return false;
        activeIdx = getCurrent();
        ZoomState z = activeZoom();
        if (z == null) return false;
        if (z.bw <= 0 || z.bh <= 0) {
            fitMode = (fitMode == Prefs.FIT_ORIGINAL) ? Prefs.FIT_PAGE : fitMode + 1;
            resetZoom();
            return true;
        }
        ImageView iv = pages.get(activeIdx);
        float fx = e.getX() - iv.getLeft();
        float fy = e.getY() - iv.getTop();
        float target = (z.effScale() > ZOOM_EPS) ? z.baseScale : 2f * z.baseScale;
        zoomAround(z, fx, fy, clamp(target, z.baseScale, 4f * z.baseScale));
        gestureState = (z.effScale() > ZOOM_EPS) ? PAN : NORMAL;
        notifyZoom();
        return true;
    }

    // ------------------------------------------------------------ 手势

    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        return true;
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        int action = ev.getActionMasked();
        if (destroyed) return true;
        // FLING 动画期间锁定输入，避免旧动画与新手势打架
        if (gestureState == FLING && action != MotionEvent.ACTION_UP
                && action != MotionEvent.ACTION_CANCEL) return true;
        scaleDetector.onTouchEvent(ev);
        tapDetector.onTouchEvent(ev);
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                downX = ev.getX();
                downY = ev.getY();
                dx = 0;
                lastPanX = 0;
                lastPanY = 0;
                moved = false;
                activeIdx = getCurrent();
                if (gestureState != FLING && gestureState != PINCH) {
                    ZoomState z = activeZoom();
                    gestureState = (z != null && z.effScale() > ZOOM_EPS) ? PAN : NORMAL;
                }
                return true;

            case MotionEvent.ACTION_POINTER_DOWN:
                if (ev.getPointerCount() >= 2) {
                    gestureState = PINCH;
                    moved = false;
                    dx = 0;
                    offset = 0;
                    activeIdx = getCurrent();
                    layoutPages();
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                return true;

            case MotionEvent.ACTION_MOVE:
                if (gestureState == PINCH) {
                    getParent().requestDisallowInterceptTouchEvent(true);
                    return true;
                }
                if (gestureState == PAN) {
                    ZoomState z = activeZoom();
                    if (z == null) return true;
                    float mx = ev.getX() - downX;
                    float my = ev.getY() - downY;
                    if (!moved && (Math.abs(mx) > slop || Math.abs(my) > slop)) {
                        moved = true;
                        getParent().requestDisallowInterceptTouchEvent(true);
                    }
                    if (moved) {
                        // 放大态只改平移矩阵，绝不改 offset/layoutPages → 不翻页
                        z.panX += mx - lastPanX;
                        z.panY += my - lastPanY;
                        lastPanX = mx;
                        lastPanY = my;
                        applyImageMatrix(activeIdx);
                    }
                    return true;
                }
                // NORMAL 态：保留既有翻页跟手逻辑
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

            case MotionEvent.ACTION_POINTER_UP:
                // 捏合中抬起一指仍保持 PINCH，直到全部抬起，防止误翻页
                return true;

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (gestureState == FLING) return true;
                if (gestureState == PINCH) {
                    pinchEndGuard = android.os.SystemClock.uptimeMillis() + 250;
                    ZoomState z = activeZoom();
                    if (z != null && z.effScale() <= ZOOM_EPS) {
                        z.reset();
                        applyImageMatrix(activeIdx);
                        gestureState = NORMAL;
                    } else {
                        gestureState = PAN;
                    }
                    moved = false;
                    dx = 0;
                    offset = 0;
                    layoutPages();
                    notifyZoom();
                    return true;
                }
                if (gestureState == PAN) {
                    if (!moved) handleTap(ev.getX());
                    moved = false;
                    return true;
                }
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
        if (now < pinchEndGuard) return;            // 捏合结束保护期，防抬指误翻页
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
        // PAN 态仅中区切菜单，左右区不翻页（防误触）；pages 为空时同理
        if ((gestureState == PAN || pages.isEmpty()) && area != 1) return;
        if (listener != null) listener.onTapArea(area);
    }

    /** 松手：决定是否翻页（按槽位推进） */
    private void settle() {
        if (android.os.SystemClock.uptimeMillis() < pinchEndGuard) {
            animateOffset(0);
            return;
        }
        android.util.Log.i("CopyManga", "pager settle dx=" + dx + " curSlot=" + curSlot);
        int w = getWidth();
        float effective = rtl ? -dx : dx;
        float threshold = w / 3f;
        int target = curSlot;
        if (effective < -threshold) target = curSlot + 1;
        else if (effective > threshold) target = curSlot - 1;
        final int t = target;
        if (target >= slots.size() && !slots.isEmpty()
                && curSlot >= slots.size() - 1 && Math.abs(effective) > threshold) {
            // 末页继续滑 → 进入下一章（必须停在最后一槽，空列表/中间槽不跨章）
            gestureState = FLING;
            animateOffset(0);
            if (listener != null) listener.onSwipeNextChapter();
            return;
        }
        if (target < 0 && !slots.isEmpty()
                && curSlot <= 0 && Math.abs(effective) > threshold) {
            // 【v3.2】首页反向滑 → 进入上一章（必须停在第一槽，空列表/中间槽不跨章）
            gestureState = FLING;
            animateOffset(0);
            if (listener != null) listener.onSwipePrevChapter();
            return;
        }
        if (target < 0 || target >= slots.size()) {
            gestureState = FLING;
            animateOffset(0);   // 越界回弹
            return;
        }
        gestureState = FLING;
        animateOffset(0, new Runnable() {
            @Override
            public void run() {
                // 【v2.0】切章后 slots 已换，旧目标可能越界 → clamp
                if (slots.isEmpty()) return;
                curSlot = Math.max(0, Math.min(t, slots.size() - 1));
                offset = 0;
                syncStateAfterAnim();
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
                } else {
                    syncStateAfterAnim();
                }
            }

            @Override
            public void onAnimationCancel(android.animation.Animator animation) {
                animCancelled[0] = true;
            }
        });
        va.start();
    }

    private void syncStateAfterAnim() {
        ZoomState z = activeZoom();
        gestureState = (z != null && z.effScale() > ZOOM_EPS) ? PAN : NORMAL;
        notifyZoom();
    }

    /** 按钮/自动翻页：滑到相邻槽（带动画） */
    public void turn(int dir) {
        if (slots.isEmpty()) return;
        int target = curSlot + dir;
        if (target < 0 || target >= slots.size()) return;
        if (listener != null) listener.onUserInteract();
        final int t = target;
        // RTL：下一槽在左侧 → 内容整体右移 w；LTR：下一槽在右侧 → 内容左移 w
        final float to = rtl ? dir * getWidth() : -dir * getWidth();
        gestureState = FLING;
        animateOffset(to, new Runnable() {
            @Override
            public void run() {
                if (slots.isEmpty()) return;
                // 【v2.0】clamp 防止切章后旧目标越界
                curSlot = Math.max(0, Math.min(t, slots.size() - 1));
                offset = 0;
                syncStateAfterAnim();
                layoutPages();
                // 【关键】必须重新加载新页图片，否则整屏黑（此前遗漏导致黑屏）
                updateWindow();
                notifyPage();
            }
        });
    }
}
