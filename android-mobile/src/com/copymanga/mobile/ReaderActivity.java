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
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 阅读器（v1.2 新版视觉）：
 * 深色画布 + 悬浮圆角工具栏 + 底部进度条，图片按原始比例铺满宽度，竖向连续阅读。
 */
public class ReaderActivity extends Activity {

    private static final int BG = 0xFF0D0D12;
    private static final int PANEL = 0xE61C1C26;   // 悬浮面板
    private static final int ACCENT = 0xFF7C6BFF;

    private final ExecutorService net = Executors.newFixedThreadPool(1);
    private final Handler ui = new Handler(Looper.getMainLooper());

    private String pw, comicName = "", localDir, title, chapterName = "", coverUrl = "";
    private ArrayList<String> names = new ArrayList<>();
    private ArrayList<String> uuids = new ArrayList<>();
    private int index = 0;

    private ListView list;
    private PageAdapter adapter;
    private LinearLayout topBar, bottomBar;
    private TextView titleView, pageView, subTitleView;
    private ProgressBar pageBar;
    private boolean barsVisible = true;
    private final Handler autoHide = new Handler(Looper.getMainLooper());
    private Runnable hideTask;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        ImgLoader.init(getApplicationContext());
        Intent i = getIntent();
        pw = i.getStringExtra("pw");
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
        buildUi();
        if (localDir != null) loadLocal(localDir);
        else loadOnline(index);
        scheduleAutoHide();
    }

    private static String nz(String s) { return s == null ? "" : s; }

    private int roundBg(int color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(Ui.dp(this, radiusDp));
        return 0; // 占位（不使用返回值）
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

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(BG);

        list = new ListView(this);
        list.setDivider(null);
        list.setDividerHeight(0);
        list.setBackgroundColor(BG);
        list.setCacheColorHint(Color.TRANSPARENT);
        list.setVerticalScrollBarEnabled(false);
        list.setPadding(0, Ui.dp(this, 2), 0, Ui.dp(this, 2));
        adapter = new PageAdapter();
        list.setAdapter(adapter);
        root.addView(list, new FrameLayout.LayoutParams(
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

        pageView = Ui.text(this, "", 11.5f, Color.WHITE, true);
        pageView.setGravity(Gravity.CENTER);
        pageView.setPadding(Ui.dp(this, 10), Ui.dp(this, 4), Ui.dp(this, 10), Ui.dp(this, 4));
        pageView.setBackground(panel(0x33FFFFFF, 12));
        topBar.addView(pageView);

        FrameLayout.LayoutParams topLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        topLp.gravity = Gravity.TOP;
        topLp.setMargins(Ui.dp(this, 10), Ui.dp(this, 10), Ui.dp(this, 10), 0);
        root.addView(topBar, topLp);

        // ---------- 底部悬浮栏：进度条 + 上下章 ----------
        bottomBar = Ui.vertical(this);
        bottomBar.setBackground(panel(PANEL, 18));
        bottomBar.setPadding(Ui.dp(this, 14), Ui.dp(this, 10), Ui.dp(this, 14), Ui.dp(this, 10));

        pageBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        pageBar.setMax(1000);
        pageBar.setProgressDrawable(getResources().getDrawable(R.drawable.progress_bar));
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 4));
        bottomBar.addView(pageBar, plp);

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
        chapterPos.setTag("pos");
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

        FrameLayout.LayoutParams botLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        botLp.gravity = Gravity.BOTTOM;
        botLp.setMargins(Ui.dp(this, 10), 0, Ui.dp(this, 10), Ui.dp(this, 10));
        root.addView(bottomBar, botLp);

        list.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            public void onItemClick(AdapterView<?> p, View v, int pos, long id) {
                toggleBars();
            }
        });
        list.setOnScrollListener(new AbsListView.OnScrollListener() {
            public void onScrollStateChanged(AbsListView v, int s) {
                if (s == SCROLL_STATE_IDLE) saveProgressNow();
            }
            public void onScroll(AbsListView v, int first, int vis, int total) {
                updateIndicator(first, total);
            }
        });
        setContentView(root);
    }

    private void updateIndicator(int first, int total) {
        if (total <= 0) {
            pageView.setText("0 / 0");
            pageBar.setProgress(0);
            return;
        }
        pageView.setText((first + 1) + "/" + total);
        pageBar.setProgress((int) ((first + 1) * 1000L / total));
        TextView pos = (TextView) bottomBar.findViewWithTag("pos");
        if (pos != null) pos.setText((first + 1) + " / " + total);
    }

    // ---------- 工具栏自动隐藏 ----------
    private void scheduleAutoHide() {
        if (hideTask != null) autoHide.removeCallbacks(hideTask);
        hideTask = new Runnable() {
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
        if (!barsVisible) {
            if (hideTask != null) autoHide.removeCallbacks(hideTask);
        } else {
            scheduleAutoHide();
        }
    }

    private void saveProgressNow() {
        try {
            if (comicName.isEmpty()) return;
            String ch = localDir != null ? chapterName
                    : (index < names.size() ? names.get(index) : "");
            if (ch == null || ch.isEmpty()) return;
            int total = adapter.getCount();
            if (total <= 0) return;
            int page = Math.min(list.getFirstVisiblePosition(), total - 1);
            Prefs.saveProgress(this, comicName, ch, page, total);
            LocalStore.recordHistory(this, comicName, nz(pw), coverUrl, ch, page, total);
        } catch (Exception ignored) {
        }
    }

    @Override
    protected void onPause() {
        saveProgressNow();
        super.onPause();
    }

    // ---------- 在线 ----------
    private void loadOnline(final int idx) {
        if (idx < 0 || idx >= uuids.size()) {
            Toast.makeText(this, "没有更多章节了", Toast.LENGTH_SHORT).show();
            return;
        }
        index = idx;
        titleView.setText(comicName);
        subTitleView.setText(names.get(idx));
        adapter.setUrls(new ArrayList<String>());
        net.execute(new Runnable() {
            public void run() {
                try {
                    Api api = Prefs.getApi(ReaderActivity.this);
                    final List<String> urls = api.chapterImages(pw, uuids.get(idx));
                    ui.post(new Runnable() {
                        public void run() {
                            adapter.setUrls(urls);
                            subTitleView.setText(names.get(idx) + " · " + urls.size() + " 页");
                            updateIndicator(0, urls.size());
                            restoreProgress(names.get(idx));
                            LocalStore.recordHistory(ReaderActivity.this, comicName, nz(pw), coverUrl,
                                    names.get(idx),
                                    Prefs.progressPage(ReaderActivity.this, comicName, names.get(idx)),
                                    urls.size());
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        public void run() {
                            Toast.makeText(ReaderActivity.this, "加载失败：" + e.getMessage(),
                                    Toast.LENGTH_LONG).show();
                        }
                    });
                }
            }
        });
    }

    private void gotoChapter(int idx) {
        if (localDir != null) { finish(); return; }
        if (idx < 0) { Toast.makeText(this, "已经是第一章", Toast.LENGTH_SHORT).show(); return; }
        if (idx >= uuids.size()) { Toast.makeText(this, "已经是最后一章", Toast.LENGTH_SHORT).show(); return; }
        saveProgressNow();
        loadOnline(idx);
    }

    // ---------- 本地 ----------
    private void loadLocal(String dir) {
        File d = new File(dir);
        if (chapterName.isEmpty()) chapterName = d.getName();
        if (title == null) title = (comicName.isEmpty() ? nz(d.getParentFile().getName()) : comicName);
        titleView.setText(comicName.isEmpty() ? nz(d.getParentFile().getName()) : comicName);
        subTitleView.setText(chapterName);
        File[] fs = d.listFiles();
        List<String> urls = new ArrayList<>();
        if (fs != null) {
            Arrays.sort(fs);
            for (File f : fs) {
                String lf = f.getName().toLowerCase();
                if (lf.endsWith(".jpg") || lf.endsWith(".jpeg") || lf.endsWith(".png")
                        || lf.endsWith(".webp")) {
                    urls.add("file:" + f.getAbsolutePath());
                }
            }
        }
        adapter.setUrls(urls);
        updateIndicator(0, urls.size());
        if (urls.isEmpty()) Toast.makeText(this, "本地没有图片", Toast.LENGTH_SHORT).show();
        restoreProgress(chapterName);
        LocalStore.recordHistory(this, comicName, nz(pw), coverUrl, chapterName,
                Prefs.progressPage(this, comicName, chapterName), urls.size());
    }

    private void restoreProgress(String chapter) {
        if (comicName.isEmpty() || chapter == null) return;
        int total = adapter.getCount();
        if (total <= 0) return;
        int page = Math.min(Prefs.progressPage(this, comicName, chapter), total - 1);
        if (page > 0) {
            final int p = page;
            list.post(new Runnable() {
                public void run() {
                    list.setSelection(p);
                    updateIndicator(p, adapter.getCount());
                }
            });
        }
    }

    // ---------- 适配器：按原图比例铺满宽度 ----------
    class PageAdapter extends BaseAdapter {
        private final List<String> urls = new ArrayList<>();

        void setUrls(List<String> u) {
            urls.clear();
            urls.addAll(u);
            notifyDataSetChanged();
        }

        public int getCount() { return urls.size(); }
        public Object getItem(int i) { return urls.get(i); }
        public long getItemId(int i) { return i; }

        public View getView(int pos, View cv, ViewGroup parent) {
            FrameLayout wrap;
            ImageView iv;
            if (cv == null) {
                wrap = new FrameLayout(ReaderActivity.this);
                wrap.setLayoutParams(new AbsListView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                wrap.setPadding(0, 0, 0, Ui.dp(ReaderActivity.this, 4));
                wrap.setBackgroundColor(BG);

                iv = new ImageView(ReaderActivity.this);
                iv.setAdjustViewBounds(true);
                iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                iv.setBackgroundColor(BG);
                iv.setTag("img");
                wrap.addView(iv, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                cv = wrap;
            } else {
                wrap = (FrameLayout) cv;
            }
            iv = (ImageView) wrap.findViewWithTag("img");
            String url = urls.get(pos);
            iv.setTag(url);
            iv.setImageDrawable(null);
            ImgLoader.load(url, iv);
            return cv;
        }
    }
}
