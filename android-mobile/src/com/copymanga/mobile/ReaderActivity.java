package com.copymanga.mobile;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 全功能阅读器（v1.4）：
 *  - 两种阅读模式：**左右翻页**（单页，RTL 可切换）/ **上下滚动**（条漫连续）
 *  - 手势：左右滑动翻页；点击左 1/3 上一页、右 1/3 下一页、中间显示/隐藏工具栏；上下滑动滚动
 *  - **自动翻页**（关 / 3s / 5s / 10s），到末页自动切下一章
 *  - 在线阅读与本地阅读**同一套** UI 与交互，本地同样支持章节切换
 */
public class ReaderActivity extends Activity {

    private static final int BG = 0xFF0D0D12;
    private static final int PANEL = 0xE61C1C26;

    private static final int MODE_PAGER = Prefs.MODE_PAGER;
    private static final int MODE_SCROLL = Prefs.MODE_SCROLL;

    private final ExecutorService net = Executors.newFixedThreadPool(2);
    private final Handler ui = new Handler(Looper.getMainLooper());
    /** 【v2.0】Activity 是否已销毁 —— 后台回调必须检查，避免访问已释放的控件 */
    private volatile boolean destroyed = false;
    /**
     * 【v2.0】加载请求令牌：每次切章 +1。
     * 旧实现只用 `idx != index` 判断，连续快速切章（1→2→3，再切回1）时
     * idx 会与当前 index 相同，导致旧请求的结果覆盖新章节 → 状态错乱甚至崩溃。
     */
    private final java.util.concurrent.atomic.AtomicInteger loadToken =
            new java.util.concurrent.atomic.AtomicInteger(0);

    private String pw, comicName = "", localDir, title, chapterName = "", coverUrl = "";
    private ArrayList<String> names = new ArrayList<>();     // 章节名（在线）
    private ArrayList<String> uuids = new ArrayList<>();     // 章节 uuid（在线）
    private final List<String> localChapters = new ArrayList<>(); // 本地章节（目录名）
    private int index = 0;

    private int mode = MODE_PAGER;
    private boolean rtl = true;

    private FrameLayout center;
    private PagerView pager;
    private ListView scrollList;
    /** 【v2.3】章节加载失败时的全屏提示 + 重试入口（弱网可见可操作） */
    private LinearLayout retryOverlay;
    private ScrollAdapter scrollAdapter;
    private List<String> currentUrls = new ArrayList<>();

    private LinearLayout topBar, bottomBar;
    private TextView titleView, pageView, subTitleView, modeBtn, autoBtn, posView, dirBtn;
    private TextView progressText;
    private ProgressBar pageBar;
    private boolean barsVisible = true;
    private final Handler autoHide = new Handler(Looper.getMainLooper());
    private Runnable hideTask;

    // 自动翻页
    private int autoSeconds = 0;   // 0=关闭
    private final int[] AUTO_OPTIONS = {0, 3, 5, 10};
    private int autoIdx = 0;
    private final Handler autoHandler = new Handler(Looper.getMainLooper());
    private Runnable autoTask;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        ImgLoader.init(getApplicationContext());
        Intent i = getIntent();
        pw = nz(i.getStringExtra("pw"));
        comicName = nz(i.getStringExtra("comic_name"));
        localDir = i.getStringExtra("local_dir");
        title = i.getStringExtra("title");
        chapterName = nz(i.getStringExtra("chapter_name"));
        coverUrl = nz(i.getStringExtra("cover"));
        index = i.getIntExtra("index", 0);
        ArrayList<String> n1 = i.getStringArrayListExtra("chapter_names");
        ArrayList<String> u1 = i.getStringArrayListExtra("chapter_uuids");
        if (n1 != null) names = n1;
        if (u1 != null) uuids = u1;
        // 阅读模式：intent 指定优先，否则用全局设置（设置页切换后对所有页面生效）
        mode = i.hasExtra("mode") ? i.getIntExtra("mode", Prefs.MODE_PAGER)
                : Prefs.readerMode(this);

        buildUi();
        if (localDir != null) {
            scanLocalChapters();
            loadLocalChapter(index, true);
        } else {
            loadOnline(index, true);
        }
        scheduleAutoHide();
    }

    private static String nz(String s) { return s == null ? "" : s; }

    // ================================================================ UI

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(BG);

        center = new FrameLayout(this);
        root.addView(center, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // ---------- 翻页模式 ----------
        pager = new PagerView(this);
        pager.setOnPageListener(new PagerView.OnPageListener() {
            public void onPageChanged(int index, int total) {
                updateIndicator(index, total);
                // 【v2.3】翻页即时落盘进度；applyMode 内的 setPages/setCurrent 由 applyingMode 屏蔽
                if (!applyingMode) saveProgressNow();
            }

            public void onTapArea(int area) {
                if (area == 1) { toggleBars(); return; }
                boolean next = rtl ? (area == 0) : (area == 2);
                if (next) turnPage(1); else turnPage(-1);
            }

            public void onUserInteract() { stopAuto(); }

            public void onSwipeNextChapter() {
                // 末页继续滑动 → 直接进入下一章
                gotoChapter(index + 1);
            }

            public void onSwipePrevChapter() {
                // 【v3.2】首页反向滑动 → 进入上一章
                gotoChapter(index - 1);
            }
        });
        center.addView(pager, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // ---------- 滚动模式 ----------
        scrollAdapter = new ScrollAdapter();
        scrollList = new ListView(this);
        scrollList.setDivider(null);
        scrollList.setDividerHeight(0);
        scrollList.setBackgroundColor(BG);
        scrollList.setCacheColorHint(Color.TRANSPARENT);
        scrollList.setVerticalScrollBarEnabled(false);
        scrollList.setPadding(0, Ui.dp(this, 2), 0, Ui.dp(this, 2));
        scrollList.setAdapter(scrollAdapter);
        // 【v2.3】点击交给下面的 onTouch 统一处理（含弱网空列表的兜底），
        // 这里不再用 OnItemClick，避免与 onTouch 双重触发导致菜单闪一下又消失。
        scrollList.setOnScrollListener(new AbsListView.OnScrollListener() {
            public void onScrollStateChanged(AbsListView v, int s) {
                if (s == SCROLL_STATE_IDLE) saveProgressNow();
            }
            public void onScroll(AbsListView v, int first, int vis, int total) {
                updateIndicator(first, total);
            }
        });
        // 【v2.3】弱网时 ListView 可能没有条目（图片未加载），OnItemClick 不会触发，
        // 导致点击无法调出菜单。这里补一个触摸兜底：轻点空白处也能切工具栏。
        scrollList.setOnTouchListener(new View.OnTouchListener() {
            private float downX, downY;
            private long downAt;
            @Override
            public boolean onTouch(View v, android.view.MotionEvent e) {
                switch (e.getActionMasked()) {
                    case android.view.MotionEvent.ACTION_DOWN:
                        downX = e.getX(); downY = e.getY();
                        downAt = System.currentTimeMillis();
                        return false;
                    case android.view.MotionEvent.ACTION_UP:
                        // 位移小、时间短 → 视为点击
                        if (Math.abs(e.getX() - downX) < Ui.dp(ReaderActivity.this, 12)
                                && Math.abs(e.getY() - downY) < Ui.dp(ReaderActivity.this, 12)
                                && System.currentTimeMillis() - downAt < 350) {
                            toggleBars();
                        } else {
                            // 【v3.2】滚动模式跨章：已在末屏还继续上滑 → 下一章；
                            //   已在首屏还继续下滑 → 上一章。与翻页模式行为一致。
                            float dy = e.getY() - downY;
                            long dt = System.currentTimeMillis() - downAt;
                            int thr = Ui.dp(ReaderActivity.this, 90);
                            if (dt < 600 && Math.abs(dy) > thr
                                    && Math.abs(dy) > Math.abs(e.getX() - downX)) {
                                int cnt = scrollAdapter.getCount();
                                if (dy < 0 && scrollList.getLastVisiblePosition() >= cnt - 1) {
                                    gotoChapter(index + 1);
                                } else if (dy > 0 && scrollList.getFirstVisiblePosition() == 0) {
                                    gotoChapter(index - 1);
                                }
                            }
                        }
                        return false;
                }
                return false;
            }
        });
        center.addView(scrollList, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        scrollList.setVisibility(View.GONE);

        // 【v2.3】加载失败提示层（默认隐藏，弱网失败时显示并可点击重试）
        retryOverlay = Ui.vertical(this);
        retryOverlay.setGravity(Gravity.CENTER);
        retryOverlay.setBackgroundColor(BG);
        retryOverlay.setVisibility(View.GONE);
        retryOverlay.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { retryLoadCurrentChapter(); }
        });
        center.addView(retryOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // ---------- 顶部悬浮栏 ----------
        topBar = Ui.horizontal(this);
        topBar.setBackground(panel(PANEL, 18));
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8));

        TextView back = Ui.text(this, "‹", 26, Color.WHITE, false);
        back.setGravity(Gravity.CENTER);
        back.setBackground(circle(0x33FFFFFF));
        topBar.addView(back, new LinearLayout.LayoutParams(Ui.dp(this, 38), Ui.dp(this, 38)));
        back.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { finish(); }
        });

        LinearLayout titles = Ui.vertical(this);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = Ui.dp(this, 10);
        titles.setLayoutParams(tlp);
        titleView = Ui.text(this, "", 14.5f, Color.WHITE, true);
        titleView.setMaxLines(1);
        subTitleView = Ui.text(this, "", 10.5f, 0xFFA8A8B8, false);
        subTitleView.setMaxLines(1);
        subTitleView.setPadding(0, Ui.dp(this, 2), 0, 0);
        titles.addView(titleView);
        titles.addView(subTitleView);
        topBar.addView(titles);

        modeBtn = Ui.text(this, "翻页", 11.5f, 0xFFD0D0DC, true);
        modeBtn.setGravity(Gravity.CENTER);
        modeBtn.setPadding(Ui.dp(this, 9), Ui.dp(this, 5), Ui.dp(this, 9), Ui.dp(this, 5));
        modeBtn.setBackground(panel(0x33FFFFFF, 12));
        topBar.addView(modeBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        modeBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { cycleMode(); }
        });

        pageView = Ui.text(this, "", 11.5f, Color.WHITE, true);
        pageView.setGravity(Gravity.CENTER);
        pageView.setPadding(Ui.dp(this, 10), Ui.dp(this, 4), Ui.dp(this, 10), Ui.dp(this, 4));
        pageView.setBackground(panel(0x33FFFFFF, 12));
        pageView.setClickable(true);
        pageView.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { askJumpPage(); }
        });
        LinearLayout.LayoutParams pvLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pvLp.leftMargin = Ui.dp(this, 8);
        topBar.addView(pageView, pvLp);

        FrameLayout.LayoutParams topLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        topLp.gravity = Gravity.TOP;
        topLp.setMargins(Ui.dp(this, 10), Ui.dp(this, 10), Ui.dp(this, 10), 0);
        root.addView(topBar, topLp);

        // ---------- 底部悬浮栏 ----------
        bottomBar = Ui.vertical(this);
        bottomBar.setBackground(panel(PANEL, 18));
        bottomBar.setPadding(Ui.dp(this, 14), Ui.dp(this, 10), Ui.dp(this, 14), Ui.dp(this, 10));

        pageBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        pageBar.setMax(1000);
        pageBar.setProgressDrawable(getResources().getDrawable(R.drawable.progress_bar));
        bottomBar.addView(pageBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 4)));

        LinearLayout nav = Ui.horizontal(this);
        nav.setGravity(Gravity.CENTER_VERTICAL);
        nav.setPadding(0, Ui.dp(this, 8), 0, 0);

        TextView prev = Ui.text(this, "‹", 22, Color.WHITE, false);
        prev.setGravity(Gravity.CENTER);
        prev.setBackground(circle(0x33FFFFFF));
        nav.addView(prev, new LinearLayout.LayoutParams(Ui.dp(this, 40), Ui.dp(this, 40)));
        prev.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { gotoChapter(index - 1); }
        });

        TextView prevLabel = Ui.text(this, "上一章", 12.5f, 0xFFD0D0DC, false);
        prevLabel.setPadding(Ui.dp(this, 8), 0, 0, 0);
        nav.addView(prevLabel, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView chapterPos = Ui.text(this, "", 12, Color.WHITE, true);
        chapterPos.setGravity(Gravity.CENTER);
        posView = chapterPos;
        nav.addView(chapterPos, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f));

        TextView nextLabel = Ui.text(this, "下一章", 12.5f, 0xFFD0D0DC, false);
        nextLabel.setGravity(Gravity.RIGHT);
        nextLabel.setPadding(0, 0, Ui.dp(this, 8), 0);
        nav.addView(nextLabel, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView next = Ui.text(this, "›", 22, Color.WHITE, false);
        next.setGravity(Gravity.CENTER);
        next.setBackground(circle(0x33FFFFFF));
        nav.addView(next, new LinearLayout.LayoutParams(Ui.dp(this, 40), Ui.dp(this, 40)));
        next.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { gotoChapter(index + 1); }
        });

        bottomBar.addView(nav);

        // 自动翻页 + 方向
        // 进度可视化：本章百分比 + 全书章节进度
        progressText = Ui.text(this, "", 11f, 0xFFB8B8C8, false);
        progressText.setGravity(Gravity.CENTER);
        progressText.setPadding(0, Ui.dp(this, 6), 0, 0);
        bottomBar.addView(progressText);

        LinearLayout tools = Ui.horizontal(this);
        tools.setGravity(Gravity.CENTER_VERTICAL);
        tools.setPadding(0, Ui.dp(this, 6), 0, 0);

        autoBtn = Ui.text(this, "⏱ 自动翻页 关", 11.5f, 0xFFD0D0DC, true);
        autoBtn.setGravity(Gravity.CENTER);
        autoBtn.setPadding(Ui.dp(this, 10), Ui.dp(this, 5), Ui.dp(this, 10), Ui.dp(this, 5));
        autoBtn.setBackground(panel(0x33FFFFFF, 12));
        tools.addView(autoBtn);
        autoBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { cycleAuto(); }
        });

        dirBtn = Ui.text(this, "", 11.5f, 0xFFD0D0DC, true);
        dirBtn.setGravity(Gravity.CENTER);
        dirBtn.setPadding(Ui.dp(this, 10), Ui.dp(this, 5), Ui.dp(this, 10), Ui.dp(this, 5));
        dirBtn.setBackground(panel(0x33FFFFFF, 12));
        LinearLayout.LayoutParams dirLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dirLp.leftMargin = Ui.dp(this, 8);
        tools.addView(dirBtn, dirLp);
        dirBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { toggleRtl(); }
        });

        bottomBar.addView(tools);

        FrameLayout.LayoutParams botLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        botLp.gravity = Gravity.BOTTOM;
        botLp.setMargins(Ui.dp(this, 10), 0, Ui.dp(this, 10), Ui.dp(this, 10));
        root.addView(bottomBar, botLp);

        setContentView(root);
        dirBtnText();
        applyMode();
    }

    private GradientDrawable panel(int color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(Ui.dp(this, radiusDp));
        return g;
    }

    private GradientDrawable circle(int color) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(color);
        return g;
    }

    // ================================================================ 模式

    /** 切章节后要从第 1 页重新开始 */
    private boolean resetPage = false;
    /** 【v2.3】applyMode 内部会触发 onPageChanged，需屏蔽以免恢复前把真实页码覆盖为 0 */
    private boolean applyingMode = false;

    private void applyMode() {
        if (pager == null || modeBtn == null) return;
        applyingMode = true;
        try {
            boolean pagerMode = (mode == MODE_PAGER);
            // 切模式时保留当前页；切章节时回到第 1 页
            int keep = (resetPage || currentUrls.isEmpty()) ? 0 : currentPage();
            resetPage = false;
            pager.setVisibility(pagerMode ? View.VISIBLE : View.GONE);
            scrollList.setVisibility(pagerMode ? View.GONE : View.VISIBLE);
            pager.setRtl(rtl);
            modeBtn.setText(pagerMode ? "翻页" : "滚动");
            if (pagerMode) {
                pager.setPages(currentUrls);
                if (keep > 0) pager.setCurrent(keep, false);
            } else {
                scrollAdapter.setUrls(currentUrls);
                if (keep > 0) scrollList.setSelection(keep);
            }
            updateIndicator(pagerMode ? pager.getCurrent() : scrollList.getFirstVisiblePosition(),
                    currentUrls.size());
        } finally {
            applyingMode = false;
        }
    }

    private void cycleMode() {
        mode = (mode == MODE_PAGER) ? MODE_SCROLL : MODE_PAGER;
        // 写入全局设置 → 对所有页面生效（下次打开阅读器直接用该模式）
        Prefs.setReaderMode(this, mode);
        applyMode();
        Toast.makeText(this, mode == MODE_PAGER ? "左右翻页模式" : "上下滚动模式",
                Toast.LENGTH_SHORT).show();
        restartAuto();
    }

    private void toggleRtl() {
        if (pager == null) return;
        rtl = !rtl;
        pager.setRtl(rtl);
        dirBtnText();
        Toast.makeText(this, rtl ? "从右往左（RTL）" : "从左往右（LTR）", Toast.LENGTH_SHORT).show();
    }

    private void dirBtnText() {
        if (dirBtn == null) return;
        dirBtn.setText(rtl ? "→ 从右往左" : "→ 从左往右");
    }

    // ================================================================ 自动翻页

    private void cycleAuto() {
        if (autoBtn == null) return;
        autoIdx = (autoIdx + 1) % AUTO_OPTIONS.length;
        autoSeconds = AUTO_OPTIONS[autoIdx];
        autoBtn.setText("⏱ 自动翻页 " + (autoSeconds == 0 ? "关" : autoSeconds + "s"));
        restartAuto();
    }

    private void restartAuto() {
        stopAuto();
        if (autoSeconds <= 0) return;
        autoTask = new Runnable() {
            @Override
            public void run() {
                if (mode == MODE_PAGER) {
                    if (pager.getCurrent() >= pager.getCount() - 1) {
                        // 末页 → 下一章
                        if (!gotoChapter(index + 1)) autoHandler.postDelayed(this, 1000);
                        return;
                    }
                    pager.turn(1);
                } else {
                    int first = scrollList.getFirstVisiblePosition();
                    if (first >= scrollAdapter.getCount() - 1) {
                        if (!gotoChapter(index + 1)) autoHandler.postDelayed(this, 1000);
                        return;
                    }
                    scrollList.smoothScrollToPosition(first + 1);
                }
                autoHandler.postDelayed(this, autoSeconds * 1000);
            }
        };
        autoHandler.postDelayed(autoTask, autoSeconds * 1000);
    }

    private void stopAuto() {
        if (autoTask != null) autoHandler.removeCallbacks(autoTask);
    }

    // ================================================================ 数据

    /** 本地：扫描同一漫画下的所有章节目录 */
    private void scanLocalChapters() {
        try {
            File cur = new File(localDir);
            File parent = cur.getParentFile();
            if (parent == null) return;
            File[] subs = parent.listFiles();
            if (subs == null) return;
            List<File> dirs = new ArrayList<>();
            for (File f : subs) if (f.isDirectory()) dirs.add(f);
            // 【v1.9】自然排序：第09話 < 第10話 < 第100話（字典序会错乱）
            NaturalSort.sortFiles(dirs);
            for (File f : dirs) localChapters.add(f.getName());
            for (int i = 0; i < localChapters.size(); i++) {
                if (localChapters.get(i).equals(cur.getName())) { index = i; break; }
            }
            if (comicName.isEmpty() && parent.getParentFile() != null) {
                comicName = parent.getParentFile().getName();
            }
        } catch (Exception ignored) {
        }
    }

    private void loadOnline(final int idx, final boolean restore) {
        if (idx < 0 || idx >= uuids.size()) {
            if (!destroyed) Toast.makeText(this, "没有更多章节了", Toast.LENGTH_SHORT).show();
            return;
        }
        final int token = loadToken.incrementAndGet();
        index = idx;
        final String chName = names.get(idx);
        chapterName = chName;
        if (titleView != null) titleView.setText(comicName.isEmpty() ? chName : comicName);
        if (subTitleView != null) subTitleView.setText(chName + " · 加载中…");
        currentUrls = new ArrayList<String>();
        applyMode();
        net.execute(new Runnable() {
            public void run() {
                try {
                    Api api = Prefs.getApi(ReaderActivity.this);
                    final List<String> urls = api.chapterImages(pw, uuids.get(idx));
                    ui.post(new Runnable() {
                        public void run() {
                            // 【v2.0】三重防护：Activity 销毁 / 令牌过期 / 索引越界
                            if (destroyed || token != loadToken.get()) return;
                            if (idx < 0 || idx >= uuids.size()) return;
                            hideRetryOverlay();      // 【v2.3】加载成功 → 收掉失败提示
                            resetPage = true;   // 新章节从第 1 页开始
                            currentUrls = urls;
                            applyMode();
                            if (subTitleView != null) subTitleView.setText(chName + " · " + urls.size() + " 页");
                            // 【v2.3】R6/R7：用真实恢复页码落盘，禁止写死 0 覆盖翻页后的进度
                            int page = restore ? restoreProgress(chName, urls.size())
                                    : restoredPage(chName, urls.size());
                            Prefs.saveProgress(ReaderActivity.this, comicName, chName,
                                    page, urls.size(), readSource());
                            recordHistory(chName, page, urls.size());
                            restartAuto();
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        public void run() {
                            if (destroyed || token != loadToken.get()) return;
                            if (subTitleView != null)
                                subTitleView.setText(chName + " · 加载失败");
                            // 【v2.3】显示可点击的全屏重试提示，而不是只弹个 Toast 就黑屏
                            showRetryOverlay("第 " + (index + 1) + " 章加载失败");
                        }
                    });
                }
            }
        });
    }

    private void loadLocalChapter(final int idx, final boolean restore) {
        if (idx < 0 || idx >= localChapters.size()) {
            if (!destroyed) Toast.makeText(this, "没有更多章节了", Toast.LENGTH_SHORT).show();
            return;
        }
        final int token = loadToken.incrementAndGet();
        index = idx;
        final String chName = localChapters.get(idx);
        chapterName = chName;
        if (titleView != null) titleView.setText(comicName.isEmpty() ? chName : comicName);
        if (subTitleView != null) subTitleView.setText(chName + " · 加载中…");
        currentUrls = new ArrayList<String>();
        applyMode();
        final File dir = new File(new File(Downloader.rootDir(this),
                Downloader.safe(comicName)), Downloader.safe(chName));
        net.execute(new Runnable() {
            public void run() {
                try {
                    final List<String> urls = new ArrayList<String>();
                    File[] fs = dir.listFiles();
                    if (fs != null) {
                        // 【v1.9】页面按自然序排列（0002.jpg 应在 0010.jpg 之前）
                        NaturalSort.sort(fs);
                        for (File f : fs) {
                            String lf = f.getName().toLowerCase();
                            if (lf.endsWith(".jpg") || lf.endsWith(".jpeg") || lf.endsWith(".png")
                                    || lf.endsWith(".webp")) {
                                urls.add("file:" + f.getAbsolutePath());
                            }
                        }
                    }
                    ui.post(new Runnable() {
                        public void run() {
                            // 【v2.0】三重防护
                            if (destroyed || token != loadToken.get()) return;
                            if (idx < 0 || idx >= localChapters.size()) return;
                            hideRetryOverlay();      // 【v2.3】加载成功 → 收掉失败提示
                            resetPage = true;
                            currentUrls = urls;
                            applyMode();
                            if (subTitleView != null) subTitleView.setText(chName + " · " + urls.size() + " 页");
                            if (urls.isEmpty() && !destroyed) {
                                Toast.makeText(ReaderActivity.this, "本地没有图片", Toast.LENGTH_SHORT).show();
                                showRetryOverlay("本章本地没有图片");
                            }
                            // 【v2.3】R6/R7：用真实恢复页码落盘，禁止写死 0 覆盖翻页后的进度
                            int page = restore ? restoreProgress(chName, urls.size())
                                    : restoredPage(chName, urls.size());
                            Prefs.saveProgress(ReaderActivity.this, comicName, chName,
                                    page, urls.size(), readSource());
                            recordHistory(chName, page, urls.size());
                            restartAuto();
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        public void run() {
                            if (destroyed || token != loadToken.get()) return;
                            if (subTitleView != null)
                                subTitleView.setText(chName + " · 加载失败");
                            showRetryOverlay("第 " + (index + 1) + " 章加载失败");
                        }
                    });
                }
            }
        });
    }

    /**
     * 【v2.3】显示加载失败提示层（弱网下可见、可点重试）。
     */
    private void showRetryOverlay(String msg) {
        if (retryOverlay == null) return;
        retryOverlay.removeAllViews();
        TextView emoji = Ui.text(this, "☁", 44, 0xFF5B6272, false);
        emoji.setGravity(Gravity.CENTER);
        retryOverlay.addView(emoji);

        TextView t1 = Ui.text(this, msg == null || msg.isEmpty() ? "网络连接不稳定" : msg,
                15f, 0xFF9AA3B2, false);
        t1.setGravity(Gravity.CENTER);
        t1.setPadding(0, Ui.dp(this, 10), 0, 0);
        retryOverlay.addView(t1);

        TextView btn = Ui.text(this, "点击重试", 14f, Color.WHITE, true);
        btn.setGravity(Gravity.CENTER);
        btn.setBackground(panel(0xFF6C5CE7, 14f));
        btn.setPadding(Ui.dp(this, 26), Ui.dp(this, 10), Ui.dp(this, 26), Ui.dp(this, 10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, 18);
        retryOverlay.addView(btn, lp);

        retryOverlay.setVisibility(View.VISIBLE);
        retryOverlay.bringToFront();
        // 失败时把工具栏亮出来，避免用户又遇到"点不出菜单"
        setBars(true);
        if (hideTask != null) autoHide.removeCallbacks(hideTask);
    }

    private void hideRetryOverlay() {
        if (retryOverlay != null) retryOverlay.setVisibility(View.GONE);
    }

    /** 重新加载当前章节 */
    private void retryLoadCurrentChapter() {
        hideRetryOverlay();
        if (localDir != null) loadLocalChapter(index, false);
        else loadOnline(index, false);
    }

    /** 切换章节：返回 false 表示已到边界
     *  【v3.2】加切章防抖：跨章滑动是异步加载，1.2s 内不重复触发，
     *   避免连续滑动导致重复请求 / 章节跳变 / 加载中再次切换。 */
    private boolean chapterSwitching = false;

    private boolean gotoChapter(int idx) {
        if (chapterSwitching) return false;
        if (idx < 0 || idx >= chapterCount()) {
            Toast.makeText(this, "已经是" + (idx < 0 ? "第一章" : "最后一章"),
                    Toast.LENGTH_SHORT).show();
            return false;
        }
        chapterSwitching = true;
        ui.postDelayed(new Runnable() {
            public void run() { chapterSwitching = false; }
        }, 1200);
        stopAuto();
        if (localDir != null) {
            if (idx < 0 || idx >= localChapters.size()) {
                Toast.makeText(this, "已经是" + (idx < 0 ? "第一章" : "最后一章"),
                        Toast.LENGTH_SHORT).show();
                return false;
            }
            saveProgressNow();
            loadLocalChapter(idx, false);   // 切章从第 1 页开始
            return true;
        }
        if (idx < 0) {
            Toast.makeText(this, "已经是第一章", Toast.LENGTH_SHORT).show();
            return false;
        }
        if (idx >= uuids.size()) {
            Toast.makeText(this, "已经是最后一章", Toast.LENGTH_SHORT).show();
            return false;
        }
        saveProgressNow();
        loadOnline(idx, false);            // 切章从第 1 页开始
        return true;
    }

    private int chapterCount() {
        return localDir != null ? localChapters.size() : uuids.size();
    }

    private void turnPage(int dir) {
        if (mode == MODE_PAGER) {
            pager.turn(dir);
        } else {
            int first = scrollList.getFirstVisiblePosition();
            int target = first + dir;
            if (target < 0 || target >= scrollAdapter.getCount()) return;
            scrollList.smoothScrollToPosition(target);
        }
    }

    // ================================================================ 进度与记录

    private void updateIndicator(int first, int total) {
        // 注意：UI 尚未构建完时（滚动监听可能提前触发）不能访问控件
        if (pageView == null || pageBar == null) return;
        if (total <= 0) {
            pageView.setText("0 / 0");
            pageBar.setProgress(0);
            if (progressText != null) progressText.setText("");
            return;
        }
        int p = Math.max(0, Math.min(first, total - 1));
        pageView.setText((p + 1) + "/" + total);
        pageBar.setProgress((int) ((p + 1) * 1000L / total));
        if (posView != null) posView.setText((p + 1) + " / " + total);
        updateProgressText(p, total);
    }

    /** 进度可视化：本章百分比 + 全书章节进度 */
    private void updateProgressText(int page, int total) {
        if (progressText == null) return;
        int pct = total > 0 ? (int) ((page + 1) * 100L / total) : 0;
        int totalCh = (localDir != null) ? localChapters.size() : uuids.size();
        StringBuilder sb = new StringBuilder();
        sb.append("本章 ").append(pct).append("%");
        if (totalCh > 0) {
            sb.append("  ·  第 ").append(index + 1).append("/").append(totalCh).append(" 章");
        }
        progressText.setText(sb.toString());
    }

    /** 手动输入页码跳转 */
    private void askJumpPage() {
        final int total = currentUrls.size();
        if (total <= 0) {
            Toast.makeText(this, "还没有加载到页面", Toast.LENGTH_SHORT).show();
            return;
        }
        final android.widget.EditText et = new android.widget.EditText(this);
        et.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        et.setHint("输入页码（1-" + total + "）");
        et.setText(String.valueOf(currentPage() + 1));
        et.setPadding(Ui.dp(this, 14), Ui.dp(this, 10), Ui.dp(this, 14), Ui.dp(this, 10));
        et.setBackgroundResource(R.drawable.search_bg);
        new android.app.AlertDialog.Builder(this)
                .setTitle("跳转到页码")
                .setView(et)
                .setPositiveButton("跳转", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        String t = et.getText().toString().trim();
                        int n;
                        try {
                            n = Integer.parseInt(t);
                        } catch (Exception e) {
                            Toast.makeText(ReaderActivity.this, "请输入数字", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        if (n < 1 || n > total) {
                            Toast.makeText(ReaderActivity.this, "页码需在 1-" + total + " 之间",
                                    Toast.LENGTH_SHORT).show();
                            return;
                        }
                        jumpToPage(n - 1);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 跳到指定页（0 基） */
    private void jumpToPage(int page) {
        if (mode == MODE_PAGER) {
            pager.setCurrent(page, false);
        } else {
            scrollList.setSelection(page);
        }
        updateIndicator(page, currentUrls.size());
        saveProgressNow();
    }

    private int currentPage() {
        if (mode == MODE_PAGER) return pager.getCurrent();
        return scrollList.getFirstVisiblePosition();
    }

    /** 【v1.8】阅读来源：本地阅读(localDir 非空) → local，否则在线 → online */
    private String readSource() {
        return (localDir != null && !localDir.isEmpty()) ? Prefs.SRC_LOCAL : Prefs.SRC_ONLINE;
    }

    private void saveProgressNow() {
        try {
            if (comicName.isEmpty() || chapterName.isEmpty()) return;
            int total = currentUrls.size();
            if (total <= 0) return;
            int page = Math.min(currentPage(), total - 1);
            Prefs.saveProgress(this, comicName, chapterName, page, total, readSource());
            recordHistory(chapterName, page, total);
        } catch (Exception ignored) {
        }
    }

    private void recordHistory(String ch, int page, int total) {
        try {
            LocalStore.recordHistory(this, comicName, nz(pw), coverUrl, ch, page, total,
                    readSource());
        } catch (Exception ignored) {
        }
    }

    /** 【v2.3】按当前 readSource() 读取真实恢复页码（0 基，钳制到 [0, total-1]） */
    private int restoredPage(String chapter, int total) {
        if (comicName.isEmpty() || chapter == null || chapter.isEmpty() || total <= 0) return 0;
        int page = Prefs.progressPage(this, comicName, chapter, readSource());
        return Math.max(0, Math.min(page, total - 1));
    }

    /** 【v2.3】同步定位恢复页，并返回真实页码供落盘（不再让回调写死 0） */
    private int restoreProgress(String chapter, int total) {
        final int page = restoredPage(chapter, total);
        if (page > 0) {
            ui.post(new Runnable() {
                public void run() {
                    if (destroyed) return;
                    if (mode == MODE_PAGER) pager.setCurrent(page, false);
                    else scrollList.setSelection(page);
                    updateIndicator(page, currentUrls.size());
                }
            });
        }
        return page;
    }

    // ================================================================ 工具栏

    private void scheduleAutoHide() {
        if (hideTask != null) autoHide.removeCallbacks(hideTask);
        hideTask = new Runnable() {
            @Override
            public void run() {
                if (barsVisible) setBars(false);
            }
        };
        autoHide.postDelayed(hideTask, 4000);
    }

    private void setBars(boolean show) {
        barsVisible = show;
        topBar.animate().alpha(show ? 1f : 0f).setDuration(180).start();
        bottomBar.animate().alpha(show ? 1f : 0f).setDuration(180).start();
        topBar.setVisibility(show ? View.VISIBLE : View.INVISIBLE);
        bottomBar.setVisibility(show ? View.VISIBLE : View.INVISIBLE);
    }

    private void toggleBars() {
        setBars(!barsVisible);
        if (barsVisible) scheduleAutoHide();
        else if (hideTask != null) autoHide.removeCallbacks(hideTask);
    }

    @Override
    protected void onPause() {
        saveProgressNow();
        stopAuto();
        super.onPause();
    }

    /**
     * 【v2.0】彻底清理异步资源 —— 这是切章/返回后闪退的主要原因。
     * 原实现没有 onDestroy：网络线程池与三个 Handler 仍持有 Activity，
     * 回调在 Activity 结束后访问已释放控件 → 崩溃并回主界面。
     */
    @Override
    protected void onDestroy() {
        destroyed = true;
        loadToken.incrementAndGet();          // 让所有在途请求失效
        try { stopAuto(); } catch (Exception ignored) {}
        try { ui.removeCallbacksAndMessages(null); } catch (Exception ignored) {}
        try { autoHandler.removeCallbacksAndMessages(null); } catch (Exception ignored) {}
        try { autoHide.removeCallbacksAndMessages(null); } catch (Exception ignored) {}
        try { if (pager != null) pager.destroy(); } catch (Exception ignored) {}
        try { net.shutdownNow(); } catch (Exception ignored) {}
        super.onDestroy();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (autoSeconds > 0) restartAuto();
    }

    @Override
    public void onBackPressed() {
        saveProgressNow();
        super.onBackPressed();
    }

    // ================================================================ 滚动模式适配器

    /** 连续滚动适配器（修复：不再用 findViewWithTag，避免 tag 被 URL 覆盖后取不到控件） */
    class ScrollAdapter extends BaseAdapter {
        private final List<String> urls = new ArrayList<>();

        void setUrls(List<String> u) {
            urls.clear();
            if (u != null) urls.addAll(u);
            notifyDataSetChanged();
        }

        public int getCount() { return urls.size(); }
        public Object getItem(int i) { return urls.get(i); }
        public long getItemId(int i) { return i; }

        public View getView(int pos, View cv, ViewGroup parent) {
            Holder h;
            FrameLayout wrap;
            if (cv == null) {
                wrap = new FrameLayout(ReaderActivity.this);
                wrap.setLayoutParams(new AbsListView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                wrap.setPadding(0, 0, 0, Ui.dp(ReaderActivity.this, 4));
                wrap.setBackgroundColor(BG);

                ImageView iv = new ImageView(ReaderActivity.this);
                iv.setAdjustViewBounds(true);
                iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                iv.setBackgroundColor(BG);
                wrap.addView(iv, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                h = new Holder();
                h.iv = iv;
                wrap.setTag(h);
                cv = wrap;
            } else {
                wrap = (FrameLayout) cv;
                h = (Holder) wrap.getTag();
                if (h == null || h.iv == null) {   // 兜底：结构异常时重建
                    return getView(pos, null, parent);
                }
            }
            if (pos < urls.size()) {
                String url = urls.get(pos);
                h.iv.setTag(url);
                h.iv.setImageDrawable(null);
                ImgLoader.load(url, h.iv);
            }
            return wrap;
        }
    }

    static class Holder {
        ImageView iv;
    }
}
