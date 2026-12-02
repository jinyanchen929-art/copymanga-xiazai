package com.copymanga.mobile;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.AbsListView;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 主界面：底部导航 5 页（发现 / 搜索 / 下载 / 书架 / 设置） */
public class MainActivity extends Activity implements Downloader.Listener {

    private final ExecutorService net = Executors.newFixedThreadPool(3);
    private final Handler ui = new Handler(Looper.getMainLooper());

    private FrameLayout content;
    private LinearLayout navBar;
    private final List<View> pages = new ArrayList<>();
    private final List<LinearLayout> navItems = new ArrayList<>();
    private int curTab = -1;

    // 发现页（最新 / 推荐 / 排行榜）
    private final String[] DISC_TABS = {"最新", "推荐", "排行榜"};
    private final String[] RANK_TABS = {"日榜", "周榜", "月榜"};
    private int discTab = 0;
    private int rankPeriod = 0;
    private String rankChannel = "male";   // male / female
    private LinearLayout channelRow;
    private android.webkit.WebView rankWebView;
    private int rankHostIdx = 0;
    /** (channel|period) → 数据 + 时间戳，切来切去不再重复请求/重复解析 */
    private static final java.util.Map<String, Object[]> RANK_CACHE = new java.util.HashMap<>();
    private static final long RANK_TTL = 10 * 60 * 1000L;
    private int rankGen = 0;
    private boolean RANK_WEB_LOADING = false;
    private final List<TextView> channelTabViews = new ArrayList<>();
    private final ComicAdapter[] discAdapters = new ComicAdapter[3];
    private final ListView[] discLists = new ListView[3];
    private final int[] discOffset = new int[3];
    private final boolean[] discLoading = new boolean[3];
    /** 各发现页是否已到末页 */
    private final boolean[] discNoMore = new boolean[3];
    private final TextView[] discFoot = new TextView[3];
    private final List<Api.Comic>[] discData = new List[]{new ArrayList<>(), new ArrayList<>(), new ArrayList<>()};
    private LinearLayout discStack;
    private LinearLayout rankRow;
    private final List<TextView> discTabViews = new ArrayList<>();
    private final List<TextView> rankTabViews = new ArrayList<>();

    // 搜索
    private ComicAdapter searchAdapter;
    private ListView searchList;
    private EditText searchInput;
    private int searchOffset = 0;
    private boolean searchLoading = false;
    /** 搜索结果已到最后一页（避免空结果时无限翻页） */
    private boolean searchNoMore = false;
    private String searchWord = "";
    private TextView searchFoot;

    // 下载
    private DownloadAdapter dlAdapter;
    private ListView dlList;
    private TextView dlEmpty, dlSummary;

    // 书架（已下载 / 收藏 / 阅读记录）
    private GridAdapter libAdapter;
    private ListView libList;
    private TextView libEmpty;
    private final List<LocalItem> libItems = new ArrayList<>();
    private int libTab = 0;
    private final List<TextView> libSegViews = new ArrayList<>();
    private ListView favList, histList;
    private FavAdapter favAdapter;
    private HistAdapter histAdapter;
    private TextView favEmpty, histEmpty;
    private final List<Api.Comic> favItems = new ArrayList<>();
    private final List<LocalStore.Hist> histItems = new ArrayList<>();

    static class LocalItem {
        String comic;
        final List<String> chapters = new ArrayList<>();
        int imageCount;
        String coverFile;
        String lastChapter = "";
        int lastPage = 0, lastTotal = 0;
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        ImgLoader.init(getApplicationContext());
        Downloader.get(this).addListener(this);
        // 【v1.7】把设置里的开关同步到全局伪装 / 地址变换状态
        Camouflage.setEnabled(Prefs.camouflage(this));
        EndpointPool.setEnabled(Prefs.endpointRotation(this));
        // 【v2.6】对齐 Venera init()：启动时向官方线路下发接口查询推荐域名，
        //   后台线程执行，不阻塞首屏；结果会自动排进地址回退链最前。
        new Thread(new Runnable() {
            public void run() { Api.refreshRecommendedHosts(); }
        }, "host-dispatch").start();
        buildRoot();
        switchTab(0);
    }

    @Override
    protected void onDestroy() {
        Downloader.get(this).removeListener(this);
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // 屏幕方向/尺寸变化：重建导航（手机底部栏 ↔ 宽屏侧边栏）
        boolean wasWide = wideLayout;
        wideLayout = Ui.useWideLayout(this);
        if (wasWide != wideLayout) {
            int keep = curTab;
            navItems.clear();
            pages.clear();
            buildRoot();
            switchTab(keep);
        }
    }

    /** 当前是否为宽屏布局 */
    private boolean wideLayout = false;

    // ---------------- 骨架 ----------------

    private void buildRoot() {
        // 平板 / 宽屏：左侧竖向导航栏 + 右侧内容区（双栏）
        wideLayout = Ui.useWideLayout(this);
        if (wideLayout) {
            buildRootWide();
            return;
        }
        LinearLayout root = Ui.vertical(this);
        root.setBackgroundColor(Ui.BG);

        content = new FrameLayout(this);
        root.addView(content, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        navBar = Ui.horizontal(this);
        navBar.setBackgroundColor(Ui.CARD);
        navBar.setElevation(Ui.dp(this, 8));
        root.addView(navBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 58)));

        String[][] tabs = {{"🔥", "发现"}, {"🔍", "搜索"}, {"🗂", "分类"},
                {"⬇", "下载"}, {"📚", "书架"}, {"⚙️", "设置"}};
        for (int i = 0; i < tabs.length; i++) {
            final int idx = i;
            LinearLayout item = Ui.vertical(this);
            item.setGravity(Gravity.CENTER);
            item.setLayoutParams(new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.MATCH_PARENT, 1f));
            item.setBackground(getSelectableBg());

            TextView icon = Ui.text(this, tabs[i][0], 18, Ui.TEXT2, false);
            icon.setGravity(Gravity.CENTER);
            TextView label = Ui.text(this, tabs[i][1], 10.5f, Ui.TEXT2, false);
            label.setGravity(Gravity.CENTER);
            item.addView(icon);
            item.addView(label);
            item.setTag(new TextView[]{icon, label});
            item.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { switchTab(idx); }
            });
            navBar.addView(item);
            navItems.add(item);
        }
        setContentView(root);
    }

    /** 宽屏布局：左侧导航栏（竖排）+ 右侧内容区 */
    private void buildRootWide() {
        LinearLayout root = Ui.horizontal(this);
        root.setBackgroundColor(Ui.BG);

        // ---- 左侧导航栏 ----
        LinearLayout rail = Ui.vertical(this);
        rail.setBackgroundColor(Ui.CARD);
        rail.setGravity(Gravity.CENTER_HORIZONTAL);
        rail.setPadding(Ui.dp(this, 6), Ui.dp(this, 10), Ui.dp(this, 6), Ui.dp(this, 6));
        rail.setElevation(Ui.dp(this, 4));
        int railW = Ui.dp(this, 86);
        root.addView(rail, new LinearLayout.LayoutParams(railW,
                ViewGroup.LayoutParams.MATCH_PARENT));

        // ---- 右侧内容（宽屏时限制最大宽度并居中，避免一行过长）----
        LinearLayout right = Ui.vertical(this);
        content = new FrameLayout(this);
        int maxW = Ui.contentMaxWidthDp(this);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        if (maxW < 100000) {
            clp.width = Ui.dp(this, maxW);
            right.setGravity(Gravity.CENTER_HORIZONTAL);
        }
        right.addView(content, clp);
        root.addView(right, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        String[][] tabs = {{"🔥", "发现"}, {"🔍", "搜索"}, {"🗂", "分类"},
                {"⬇", "下载"}, {"📚", "书架"}, {"⚙️", "设置"}};
        for (int i = 0; i < tabs.length; i++) {
            final int idx = i;
            LinearLayout item = Ui.vertical(this);
            item.setGravity(Gravity.CENTER);
            item.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 10));
            item.setBackground(getSelectableBg());

            TextView icon = Ui.text(this, tabs[i][0], 20, Ui.TEXT2, false);
            icon.setGravity(Gravity.CENTER);
            TextView label = Ui.text(this, tabs[i][1], 11, Ui.TEXT2, false);
            label.setGravity(Gravity.CENTER);
            item.addView(icon);
            item.addView(label);
            item.setTag(new TextView[]{icon, label});
            item.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { switchTab(idx); }
            });
            rail.addView(item);
            navItems.add(item);
        }
        setContentView(root);
    }

    private android.graphics.drawable.Drawable getSelectableBg() {
        android.util.TypedValue tv = new android.util.TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
                && tv.resourceId != 0) {
            return getResources().getDrawable(tv.resourceId);
        }
        return null;
    }

    private void switchTab(int idx) {
        if (curTab == idx) return;
        curTab = idx;
        content.removeAllViews();
        ensurePage(idx);
        content.addView(pages.get(idx));
        for (int i = 0; i < navItems.size(); i++) {
            TextView[] ts = (TextView[]) navItems.get(i).getTag();
            boolean on = (i == idx);
            ts[0].setTextColor(on ? Ui.PRIMARY : Ui.TEXT2);
            ts[1].setTextColor(on ? Ui.PRIMARY : Ui.TEXT2);
            ts[1].setTypeface(null, on ? android.graphics.Typeface.BOLD
                    : android.graphics.Typeface.NORMAL);
        }
        if (idx == 2) refreshBrowse();
        if (idx == 3) refreshDownloadPage();
        if (idx == 4) refreshLibTab();
    }

    private void ensurePage(int idx) {
        while (pages.size() <= idx) pages.add(null);
        if (pages.get(idx) != null) return;
        try {
            switch (idx) {
                case 0: pages.set(0, buildDiscover()); break;
                case 1: pages.set(1, buildSearch()); break;
                case 2: pages.set(2, buildBrowse()); break;      // 分类
                case 3: pages.set(3, buildDownloads()); break;   // 下载
                case 4: pages.set(4, buildLibrary()); break;      // 书架
                default: pages.set(5, buildSettings()); break;    // 设置
            }
        } catch (Throwable t) {
            TextView err = Ui.text(this, "页面构建失败：\n" + android.util.Log.getStackTraceString(t),
                    10, Ui.WARNING, false);
            err.setPadding(Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 12));
            pages.set(idx, err);
            android.util.Log.e("CopyManga", "build page " + idx + " failed", t);
        }
    }

    // ---------------- 发现（最新 / 推荐 / 排行榜） ----------------

    private View buildDiscover() {
        LinearLayout page = Ui.vertical(this);

        // 标题行
        LinearLayout head = Ui.horizontal(this);
        head.setBackgroundColor(Ui.CARD);
        head.setPadding(Ui.dp(this, 16), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 4));
        head.addView(Ui.text(this, "发现", 19, Ui.TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView refresh = Ui.text(this, "⟳ 刷新", 12.5f, Ui.PRIMARY, true);
        refresh.setPadding(Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 6));
        refresh.setBackground(Ui.round(Color.parseColor("#EEE9FF"), 16, this));
        refresh.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { loadDisc(discTab, true); }
        });
        head.addView(refresh);
        page.addView(head);

        // 分类 Tab：最新 / 推荐 / 排行榜
        LinearLayout tabRow = Ui.horizontal(this);
        tabRow.setBackgroundColor(Ui.CARD);
        tabRow.setPadding(Ui.dp(this, 12), Ui.dp(this, 2), Ui.dp(this, 12), Ui.dp(this, 8));
        discTabViews.clear();
        for (int i = 0; i < DISC_TABS.length; i++) {
            final int idx = i;
            TextView t = Ui.text(this, DISC_TABS[i], 14, Ui.TEXT2, false);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, Ui.dp(this, 7), 0, Ui.dp(this, 7));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.leftMargin = Ui.dp(this, 4);
            lp.rightMargin = Ui.dp(this, 4);
            t.setLayoutParams(lp);
            t.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { selectDiscTab(idx); }
            });
            tabRow.addView(t);
            discTabViews.add(t);
        }
        page.addView(tabRow);

        // 排行榜频道（男频 / 女频）
        channelRow = Ui.horizontal(this);
        channelRow.setBackgroundColor(Ui.CARD);
        channelRow.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 12), Ui.dp(this, 2));
        channelTabViews.clear();
        String[] CH = {"男频", "女频"};
        String[] CHV = {"male", "female"};
        for (int i = 0; i < CH.length; i++) {
            final String val = CHV[i];
            TextView t = Ui.text(this, CH[i], 13, Ui.TEXT2, false);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 6));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.leftMargin = Ui.dp(this, 60);
            lp.rightMargin = Ui.dp(this, 60);
            t.setLayoutParams(lp);
            t.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { selectChannel(val); }
            });
            channelRow.addView(t);
            channelTabViews.add(t);
        }
        channelRow.setVisibility(View.GONE);
        page.addView(channelRow);

        // 排行榜时间范围（仅排行榜显示）
        rankRow = Ui.horizontal(this);
        rankRow.setBackgroundColor(Ui.CARD);
        rankRow.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 12), Ui.dp(this, 8));
        rankTabViews.clear();
        for (int i = 0; i < RANK_TABS.length; i++) {
            final int idx = i;
            TextView t = Ui.text(this, RANK_TABS[i], 12, Ui.TEXT2, false);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, Ui.dp(this, 5), 0, Ui.dp(this, 5));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.leftMargin = Ui.dp(this, 30);
            lp.rightMargin = Ui.dp(this, 30);
            t.setLayoutParams(lp);
            t.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { selectRankPeriod(idx); }
            });
            rankRow.addView(t);
            rankTabViews.add(t);
        }
        rankRow.setVisibility(View.GONE);
        page.addView(rankRow);

        // 三个列表叠加
        discStack = new LinearLayout(this);
        discStack.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            ComicAdapter ad = new ComicAdapter(this);
            ListView lv = new ListView(this);
            lv.setDivider(null);
            lv.setDividerHeight(Ui.dp(this, 1));
            TextView foot = Ui.text(this, "加载中…", 12, Ui.TEXT2, false);
            foot.setGravity(Gravity.CENTER);
            foot.setPadding(0, Ui.dp(this, 14), 0, Ui.dp(this, 18));
            lv.addFooterView(foot, null, false);
            discAdapters[i] = ad;
            discLists[i] = lv;
            discFoot[i] = foot;
            lv.setAdapter(ad);
            lv.setBackgroundColor(Ui.BG);
            lv.setOnItemClickListener(new AdapterView.OnItemClickListener() {
                public void onItemClick(AdapterView<?> p, View v, int pos, long id) {
                    if (pos < discAdapters[idx].items.size())
                        openDetail(discAdapters[idx].items.get(pos));
                }
            });
            lv.setOnScrollListener(new AbsListView.OnScrollListener() {
                public void onScrollStateChanged(AbsListView v, int s) { }
                public void onScroll(AbsListView v, int first, int visible, int total) {
                    // 【v2.1】分页加载必须加边界与异常兜底：
                    // 滑到底部时 total 含 footer，且数据可能正在异步重建。
                    try {
                        if (idx < 0 || idx >= discNoMore.length) return;
                        if (discNoMore[idx]) return;
                        if (total <= 0 || visible <= 0) return;
                        if (visible + first >= total - 2 && !discLoading[idx]
                                && discAdapters[idx] != null && discAdapters[idx].getCount() > 0)
                            loadDisc(idx, false);
                    } catch (Exception ignored) {
                    }
                }
            });
            discStack.addView(lv, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        page.addView(discStack, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        selectChannel("male");
        selectRankPeriod(0);
        selectDiscTab(0);
        return page;
    }

    private void selectDiscTab(int idx) {
        discTab = idx;
        for (int i = 0; i < discTabViews.size(); i++) {
            boolean on = i == idx;
            TextView t = discTabViews.get(i);
            t.setTextColor(on ? Ui.PRIMARY : Ui.TEXT2);
            t.setTypeface(null, on ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
            t.setBackground(on ? Ui.round(Color.parseColor("#EEE9FF"), 14, this) : null);
        }
        if (rankRow != null) rankRow.setVisibility(idx == 2 ? View.VISIBLE : View.GONE);
        if (channelRow != null) channelRow.setVisibility(idx == 2 ? View.VISIBLE : View.GONE);
        for (int i = 0; i < discLists.length; i++) {
            if (discLists[i] != null) discLists[i].setVisibility(i == idx ? View.VISIBLE : View.GONE);
        }
        if (discAdapters[idx] != null) discAdapters[idx].showRank = (idx == 2);
        // 【v2.4】切页签防抖：快速连点多个页签时只加载最后停留的那个，
        //   避免每次点击都各自发一轮请求（这是"一次发起过多请求"的主要来源之一）。
        if (discAdapters[idx] != null && discAdapters[idx].getCount() == 0) {
            if (discLoadDebounce != null) ui.removeCallbacks(discLoadDebounce);
            final int target = idx;
            discLoadDebounce = new Runnable() {
                public void run() {
                    if (discTab == target && discAdapters[target] != null
                            && discAdapters[target].getCount() == 0) {
                        loadDisc(target, true);
                    }
                }
            };
            ui.postDelayed(discLoadDebounce, 150);
        }
    }

    /** 【v2.4】页签切换防抖任务 */
    private Runnable discLoadDebounce;

    private void selectChannel(String ch) {
        rankChannel = ch;
        String[] CHV = {"male", "female"};
        for (int i = 0; i < channelTabViews.size(); i++) {
            boolean on = CHV[i].equals(ch);
            TextView t = channelTabViews.get(i);
            t.setTextColor(on ? Ui.PRIMARY : Ui.TEXT2);
            t.setTypeface(null, on ? android.graphics.Typeface.BOLD
                    : android.graphics.Typeface.NORMAL);
            t.setBackground(on ? Ui.round(Color.parseColor("#EEE9FF"), 12, this) : null);
        }
        if (discTab == 2) loadDisc(2, true);
    }

    private void selectRankPeriod(int idx) {
        rankPeriod = idx;
        for (int i = 0; i < rankTabViews.size(); i++) {
            boolean on = i == idx;
            TextView t = rankTabViews.get(i);
            t.setTextColor(on ? Ui.PRIMARY : Ui.TEXT2);
            t.setTypeface(null, on ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
            t.setBackground(on ? Ui.round(Color.parseColor("#EEE9FF"), 10, this) : null);
        }
        if (discTab == 2) loadDisc(2, true);
    }

    private void loadDisc(final int tab, final boolean reset) {
        // 排行榜：走独立通道（有缓存 + 时序号），不能被 discLoading 拦住，
        // 否则"加载中切频道"会把旧频道结果画到新频道上。
        if (tab == 2) { loadRank(reset); return; }
        if (discLoading[tab]) return;
        if (discFoot[tab] == null || discAdapters[tab] == null) return;
        discLoading[tab] = true;
        if (reset) {
            discOffset[tab] = 0;
            discNoMore[tab] = false;
            discFoot[tab].setText("加载中…");
            // 【v2.4】reset 时不再立即清空旧数据：
            //   请求失败时仍保留上一次内容（失败降级，避免白屏），
            //   请求成功且 off==0 时 setData(replace) 会整体替换。
        } else {
            discFoot[tab].setText("加载更多…");
        }
        final int off = reset ? 0 : discOffset[tab];
        net.execute(new Runnable() {
            public void run() {
                try {
                    Api api = Prefs.getApi(MainActivity.this);
                    List<Api.Comic> list;
                    if (tab == 0) list = api.latest(off);
                    else if (tab == 1) list = api.recs(off);
                    else list = api.ranks(rankChannel,
                                new String[]{"day", "week", "month"}[rankPeriod], off);
                    discOffset[tab] = off + list.size();
                    final List<Api.Comic> fl = list;
                    final boolean emptyPage = fl.isEmpty();
                    ui.post(new Runnable() {
                        public void run() {
                            discAdapters[tab].setData(fl, off > 0);
                            discFoot[tab].setText(fl.isEmpty() ? "没有更多了" : "");
                            if (emptyPage || fl.size() < Api.PAGE_SIZE) discNoMore[tab] = true;
                            discLoading[tab] = false;
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        public void run() {
                            // 【v2.4】失败降级：列表里还有旧数据就只提示、不清空
                            boolean hasOld = discAdapters[tab] != null
                                    && discAdapters[tab].getCount() > 0;
                            discFoot[tab].setText(hasOld
                                    ? "刷新失败，显示的是上次内容（下拉可重试）"
                                    : "加载失败：" + e.getMessage());
                            discLoading[tab] = false;
                        }
                    });
                }
            }
        });
    }

    // ---------------- 排行榜（API → 网页） ----------------

    private static String rankKey(String ch, String dt) { return ch + "|" + dt; }

    private void loadRank(final boolean reset) {
        final int tab = 2;
        final String ch = rankChannel;
        final String dt = new String[]{"day", "week", "month"}[rankPeriod];
        final String key = rankKey(ch, dt);

        // 1) 内存缓存命中 → 立即渲染（切换频道/周期不再等网络）
        Object[] hit = RANK_CACHE.get(key);
        if (hit != null && System.currentTimeMillis() - (Long) hit[1] < RANK_TTL) {
            @SuppressWarnings("unchecked")
            List<Api.Comic> cached = (List<Api.Comic>) hit[0];
            android.util.Log.i("CopyManga", "rank cache hit " + key + " n=" + cached.size());
            applyRank(new ArrayList<>(cached));
            return;
        }

        rankGen++;
        final int gen = rankGen;
        discLoading[tab] = true;
        discFoot[tab].setText("加载中…");
        // 不清空已有内容，避免"白屏 + 卡一下"

        net.execute(new Runnable() {
            public void run() {
                List<Api.Comic> items = new ArrayList<>();
                final int[] hostIdx = {-1};
                try {
                    Api api = Prefs.getApi(MainActivity.this);
                    items = api.ranks(ch, dt, 0);
                    hostIdx[0] = api.lastRankHostIdx;
                } catch (Exception ignored) {
                }
                final List<Api.Comic> f = items;
                final int hid = hostIdx[0];
                ui.post(new Runnable() {
                    public void run() {
                        if (gen != rankGen) return;   // 已切到别的频道，丢弃
                        if (!f.isEmpty()) {
                            RANK_CACHE.put(key, new Object[]{new ArrayList<>(f),
                                    System.currentTimeMillis()});
                            if (hid >= 0) Prefs.setRankHost(MainActivity.this, hid);
                            applyRank(f);
                        } else {
                            loadRankViaWebView(ch, dt, "镜像抓取失败");
                        }
                    }
                });
            }
        });
    }

    private void applyRank(List<Api.Comic> items) {
        discAdapters[2].setData(items, false);
        discData[2].clear();
        discData[2].addAll(items);
        discFoot[2].setText(items.isEmpty() ? "没有更多了" : "");
        discLoading[2] = false;
        RANK_WEB_LOADING = false;
    }

    /** 用隐藏 WebView（Chrome TLS 指纹）抓取排行榜页面 */
    private void loadRankViaWebView(final String ch, final String dt, final String apiErr) {
        try {
            // 首次进入时重置镜像索引（由 loadRank 置 0）
            if (rankWebView == null) {
                rankWebView = new android.webkit.WebView(this);
                rankWebView.getSettings().setJavaScriptEnabled(true);
                rankWebView.getSettings().setDomStorageEnabled(true);
                rankWebView.getSettings().setUserAgentString(
                        "Mozilla/5.0 (Linux; Android 15; Pixel) AppleWebKit/537.36 "
                                + "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36");
                rankWebView.setVisibility(View.INVISIBLE);
                ViewGroup parent = (ViewGroup) content.getParent();
                parent.addView(rankWebView, 0, 0);
            }
            final boolean[] finished = {false};
            final Runnable timeout = new Runnable() {
                public void run() {
                    if (finished[0]) return;
                    finished[0] = true;
                    discFoot[2].setText("排行榜加载失败：" + (apiErr == null ? "网络不可用" : apiErr));
                    discLoading[2] = false;
                }
            };
            ui.removeCallbacks(timeout);
            ui.postDelayed(timeout, 8000);
            rankWebView.setWebViewClient(new android.webkit.WebViewClient() {
                @Override
                public void onPageFinished(android.webkit.WebView v, String url) {
                    if (finished[0]) return;
                    v.evaluateJavascript("(function(){return document.documentElement.outerHTML;})()",
                            new android.webkit.ValueCallback<String>() {
                                public void onReceiveValue(String value) {
                                    if (finished[0]) return;
                                    finished[0] = true;
                                    ui.removeCallbacks(timeout);
                                    String html = null;
                                    try {
                                        Object o = new org.json.JSONTokener(value).nextValue();
                                        html = String.valueOf(o);
                                    } catch (Exception ignored) {
                                    }
                                    final List<Api.Comic> items = Api.parseRankHtml(html);
                                    ui.post(new Runnable() {
                                        public void run() {
                                            if (items.isEmpty()) {
                                                discFoot[2].setText("排行榜加载失败："
                                                        + (apiErr == null ? "网页解析为空" : apiErr));
                                                discLoading[2] = false;
                                            } else {
                                                applyRank(items);
                                            }
                                        }
                                    });
                                }
                            });
                }

                @Override
                public void onReceivedError(android.webkit.WebView v, int code, String desc, String failingUrl) {
                    if (finished[0]) return;
                    finished[0] = true;
                    ui.removeCallbacks(timeout);
                    // 换下一个镜像重试
                    if (++rankHostIdx < Api.RANK_HOSTS.length) {
                        loadRankViaWebView(ch, dt, apiErr);
                    } else {
                        discFoot[2].setText("排行榜加载失败：" + desc);
                        discLoading[2] = false;
                    }
                }
            });
            if (rankHostIdx == 0) rankHostIdx = Prefs.rankHost(this);
            rankWebView.loadUrl(Api.rankUrl(Api.RANK_HOSTS[rankHostIdx % Api.RANK_HOSTS.length], ch, dt));
        } catch (Throwable t) {
            discFoot[2].setText("排行榜加载失败：" + t.getMessage());
            discLoading[2] = false;
        }
    }

    // ---------------- 搜索 ----------------

    private View buildSearch() {
        LinearLayout page = Ui.vertical(this);

        LinearLayout head = Ui.horizontal(this);
        head.setBackgroundColor(Ui.CARD);
        head.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10));
        head.setGravity(Gravity.CENTER_VERTICAL);

        searchInput = new EditText(this);
        searchInput.setHint("搜索漫画名 / 作者");
        searchInput.setTextSize(14);
        searchInput.setTextColor(Ui.TEXT);
        searchInput.setHintTextColor(Ui.TEXT2);
        searchInput.setSingleLine(true);
        searchInput.setInputType(InputType.TYPE_CLASS_TEXT);
        searchInput.setBackgroundResource(R.drawable.search_bg);
        searchInput.setPadding(Ui.dp(this, 14), Ui.dp(this, 8), Ui.dp(this, 14), Ui.dp(this, 8));
        searchInput.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        searchInput.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            public boolean onEditorAction(TextView v, int actionId, android.view.KeyEvent e) {
                doSearch(true);
                return true;
            }
        });
        head.addView(searchInput, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button btn = new Button(this);
        btn.setText("搜索");
        btn.setTextSize(13);
        btn.setAllCaps(false);
        btn.setTextColor(Color.WHITE);
        btn.setBackgroundResource(R.drawable.btn_primary);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                Ui.dp(this, 72), Ui.dp(this, 38));
        blp.leftMargin = Ui.dp(this, 10);
        btn.setLayoutParams(blp);
        btn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { doSearch(true); }
        });
        head.addView(btn);
        page.addView(head);

        searchAdapter = new ComicAdapter(this);
        searchList = new ListView(this);
        searchList.setDivider(null);
        searchList.setDividerHeight(Ui.dp(this, 1));
        searchFoot = Ui.text(this, "输入关键词开始搜索", 13, Ui.TEXT2, false);
        searchFoot.setGravity(Gravity.CENTER);
        searchFoot.setPadding(0, Ui.dp(this, 40), 0, 0);
        searchList.addFooterView(searchFoot, null, false);
        searchList.setAdapter(searchAdapter);
        searchList.setBackgroundColor(Ui.BG);
        searchList.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            public void onItemClick(AdapterView<?> p, View v, int pos, long id) {
                if (pos < searchAdapter.items.size()) openDetail(searchAdapter.items.get(pos));
            }
        });
        searchList.setOnScrollListener(new AbsListView.OnScrollListener() {
            public void onScrollStateChanged(AbsListView v, int s) { }
            public void onScroll(AbsListView v, int first, int visible, int total) {
                // 【v2.1】异常兜底
                try {
                    if (searchAdapter.getCount() == 0) return;
                    if (searchNoMore) return;
                    if (total <= 0 || visible <= 0) return;
                    if (visible + first >= total - 2 && !searchLoading && !searchWord.isEmpty())
                        doSearch(false);
                } catch (Exception ignored) {
                }
            }
        });
        page.addView(searchList, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return page;
    }

    private void doSearch(final boolean reset) {
        String kw = searchInput.getText().toString().trim();
        if (kw.isEmpty()) {
            Toast.makeText(this, "请输入关键词", Toast.LENGTH_SHORT).show();
            return;
        }
        if (searchLoading) return;
        View f = getCurrentFocus();
        if (f != null) {
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(f.getWindowToken(), 0);
        }
        if (reset || !kw.equals(searchWord)) {
            searchWord = kw;
            searchOffset = 0;
            searchNoMore = false;
        }
        if (!reset && searchNoMore) return;   // 已到末页
        searchLoading = true;
        searchFoot.setText("搜索中…");
        final int off = reset ? 0 : searchOffset;
        net.execute(new Runnable() {
            public void run() {
                try {
                    Api api = Prefs.getApi(MainActivity.this);
                    final List<Api.Comic> list = api.search(searchWord, off);
                    searchOffset = off + list.size();
                    final boolean empty = list.isEmpty();
                    ui.post(new Runnable() {
                        public void run() {
                            searchAdapter.setData(list, off > 0);
                            searchFoot.setText(searchAdapter.items.isEmpty() ? "没有找到相关漫画" : "");
                            if (empty || list.size() < Api.PAGE_SIZE) searchNoMore = true;
                            searchLoading = false;
                        }
                    });
                } catch (final Exception e) {
                    final String msg = String.valueOf(e.getMessage());
                    ui.post(new Runnable() {
                        public void run() {
                            searchFoot.setText("搜索失败：" + msg);
                            searchNoMore = true;    // 失败后不再自动重试
                            searchLoading = false;
                        }
                    });
                }
            }
        });
    }

    // ---------------- 下载（可视化） ----------------

    private View buildDownloads() {
        LinearLayout page = Ui.vertical(this);

        LinearLayout head = Ui.horizontal(this);
        head.setBackgroundColor(Ui.CARD);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 12));
        head.addView(Ui.text(this, "下载队列", 17, Ui.TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView clear = Ui.text(this, "清空已完成", 12.5f, Ui.PRIMARY, true);
        clear.setPadding(Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 6));
        clear.setBackground(Ui.round(Color.parseColor("#EEE9FF"), 16, this));
        clear.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                Downloader d = Downloader.get(MainActivity.this);
                List<Downloader.Task> rm = new ArrayList<>();
                for (Downloader.Task t : d.queue) {
                    if ("已完成".equals(t.state)) rm.add(t);
                }
                d.queue.removeAll(rm);
                refreshDownloadPage();
            }
        });
        head.addView(clear);
        page.addView(head);

        dlSummary = Ui.text(this, "", 11.5f, Ui.TEXT2, false);
        dlSummary.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));
        dlSummary.setBackgroundColor(Ui.CARD);
        page.addView(dlSummary);

        dlAdapter = new DownloadAdapter();
        dlList = new ListView(this);
        dlList.setDivider(null);
        dlList.setDividerHeight(Ui.dp(this, 1));
        dlEmpty = Ui.text(this, "还没有下载任务\n在漫画详情页点「下载全部」或章节菜单里的「下载此章」",
                13, Ui.TEXT2, false);
        dlEmpty.setGravity(Gravity.CENTER);
        dlEmpty.setPadding(0, Ui.dp(this, 40), 0, 0);
        dlList.addFooterView(dlEmpty, null, false);
        dlList.setAdapter(dlAdapter);
        dlList.setBackgroundColor(Ui.BG);
        page.addView(dlList, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return page;
    }

    private void refreshDownloadPage() {
        if (dlAdapter == null) return;
        Downloader d = Downloader.get(this);
        dlAdapter.notifyDataSetChanged();
        updateDownloadSummary(d);
    }

    /**
     * 【v1.6】总体进度计算。
     * 原先按「章节平均百分比」算：等待中的章节 total=0 直接被当作 0%，
     * 一旦某章瞬间完成，整体百分比会大跳变。这里改为
     * 「已完成任务数 + 进行中任务按字节比例」加权，进度连续平滑。
     */
    private void updateDownloadSummary(Downloader d) {
        int done = 0, running = 0, failed = 0;
        long sumPercent = 0;
        int counted = 0;
        for (Downloader.Task t : d.queue) {
            if ("已完成".equals(t.state)) {
                done++;
                sumPercent += 100;
                counted++;
            } else if ("出错".equals(t.state) || "无内容".equals(t.state)) {
                failed++;
                counted++;                 // 失败的算 0%，但仍计入分母
            } else {
                running++;
                sumPercent += t.percent;
                counted++;
            }
        }
        int overall = counted == 0 ? 0 : (int) (sumPercent / counted);
        if (dlSummary != null) {
            dlSummary.setText(d.queue.isEmpty() ? "暂无任务"
                    : String.format("共 %d 任务 · 进行中 %d · 已完成 %d · 总体 %d%%",
                    d.queue.size(), running, done, overall));
        }
        if (dlEmpty != null) {
            dlEmpty.setText(d.queue.isEmpty()
                    ? "还没有下载任务\n在漫画详情页点「下载全部」或章节菜单里的「下载此章」" : "");
        }
    }

    @Override
    public void onProgress(Downloader.Task t) {
        // 【v2.4 修复】原来判断 curTab==2（分类页），但下载页是 3 —— 导致
        //   下载页进度根本不刷新（只在切 tab 时刷一次），表现为"进度不更新/卡住"。
        //   现在改为 curTab==3，并且配合 Downloader 的全局合并节流，
        //   t==null 表示"批量进度更新"，一次刷新所有可见行 + 汇总。
        if (dlAdapter == null || curTab != 3) return;
        if (t == null) {
            dlAdapter.notifyDataSetChanged();
            updateDownloadSummary(Downloader.get(this));
        } else {
            dlAdapter.notifyDataSetChanged();
        }
    }

    @Override
    public void onQueueChanged() {
        ui.post(new Runnable() {
            public void run() {
                if (curTab == 3) refreshDownloadPage();
            }
        });
    }

    class DownloadAdapter extends BaseAdapter {
        public int getCount() { return Downloader.get(MainActivity.this).queue.size(); }
        public Object getItem(int i) { return Downloader.get(MainActivity.this).queue.get(i); }
        public long getItemId(int i) { return i; }

        public View getView(int pos, View cv, ViewGroup parent) {
            LinearLayout row;
            if (cv == null) {
                row = Ui.vertical(MainActivity.this);
                row.setPadding(Ui.dp(MainActivity.this, 16), Ui.dp(MainActivity.this, 11),
                        Ui.dp(MainActivity.this, 16), Ui.dp(MainActivity.this, 11));
                row.setBackgroundColor(Ui.CARD);
                LinearLayout line1 = Ui.horizontal(MainActivity.this);
                TextView name = Ui.text(MainActivity.this, "", 14, Ui.TEXT, false);
                name.setTag("n");
                TextView st = Ui.text(MainActivity.this, "", 11.5f, Ui.TEXT2, false);
                st.setTag("s");
                line1.addView(name, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                // 【v1.7】操作按钮：重试 / 删除
                TextView retryBtn = Ui.text(MainActivity.this, "⟳ 重试", 12, Ui.PRIMARY, true);
                retryBtn.setTag("retry");
                retryBtn.setPadding(Ui.dp(MainActivity.this, 8), Ui.dp(MainActivity.this, 3),
                        Ui.dp(MainActivity.this, 8), Ui.dp(MainActivity.this, 3));
                TextView delBtn = Ui.text(MainActivity.this, "删除", 12, Ui.WARNING, true);
                delBtn.setTag("del");
                delBtn.setPadding(Ui.dp(MainActivity.this, 8), Ui.dp(MainActivity.this, 3),
                        Ui.dp(MainActivity.this, 8), Ui.dp(MainActivity.this, 3));
                line1.addView(retryBtn);
                line1.addView(delBtn);
                line1.addView(st);
                ProgressBar pb = new ProgressBar(MainActivity.this, null,
                        android.R.attr.progressBarStyleHorizontal);
                pb.setMax(100);
                pb.setProgressDrawable(getResources().getDrawable(R.drawable.progress_bar));
                LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(MainActivity.this, 5));
                plp.topMargin = Ui.dp(MainActivity.this, 7);
                pb.setTag("p");
                row.addView(line1);
                row.addView(pb, plp);
                cv = row;
            }
            final Downloader.Task t = Downloader.get(MainActivity.this).queue.get(pos);
            ((TextView) cv.findViewWithTag("n")).setText(t.chapterName);
            TextView st = (TextView) cv.findViewWithTag("s");
            st.setText(t.state + (t.total > 0 ? "  " + t.done + "/" + t.total : ""));
            if ("已完成".equals(t.state)) st.setTextColor(Ui.SUCCESS);
            else if ("出错".equals(t.state) || "无内容".equals(t.state)
                    || "重试耗尽".equals(t.state)) st.setTextColor(Ui.WARNING);
            else st.setTextColor(Ui.TEXT2);
            ProgressBar pb = (ProgressBar) cv.findViewWithTag("p");
            // 【v1.6】用字节级平滑进度，避免"一下子跳满"
            pb.setProgress(t.percent);

            // 【v2.4】按钮改用 tag 携带 pos，复用同一个 listener，避免
            //   每次 notifyDataSetChanged 都 new 一堆匿名对象（132 行 × 8fps 很可观）
            TextView retryBtn = (TextView) cv.findViewWithTag("retry");
            boolean failed = Downloader.isFailed(t);
            retryBtn.setVisibility(failed ? View.VISIBLE : View.GONE);
            retryBtn.setTag(R.id.tag_dl_pos, pos);
            if (!(retryBtn.getTag(R.id.tag_dl_action) instanceof String)) {
                retryBtn.setTag(R.id.tag_dl_action, "retry");
                retryBtn.setOnClickListener(dlRowAction);
            }
            TextView delBtn = (TextView) cv.findViewWithTag("del");
            delBtn.setTag(R.id.tag_dl_pos, pos);
            if (!(delBtn.getTag(R.id.tag_dl_action) instanceof String)) {
                delBtn.setTag(R.id.tag_dl_action, "del");
                delBtn.setOnClickListener(dlRowAction);
            }
            return cv;
        }
    }

    /** 【v2.4】下载行按钮的统一监听（重试/删除），通过 tag 取当前行 pos */
    private final View.OnClickListener dlRowAction = new View.OnClickListener() {
        public void onClick(View v) {
            Object p = v.getTag(R.id.tag_dl_pos);
            int pos = p instanceof Integer ? (Integer) p : -1;
            Downloader d = Downloader.get(MainActivity.this);
            if (pos < 0 || pos >= d.queue.size()) return;
            Downloader.Task t = d.queue.get(pos);
            String act = String.valueOf(v.getTag(R.id.tag_dl_action));
            if ("retry".equals(act)) {
                d.retryTask(t);
                Toast.makeText(MainActivity.this, "已重新加入队列", Toast.LENGTH_SHORT).show();
            } else if ("del".equals(act)) {
                d.remove(t);
                Toast.makeText(MainActivity.this, "已删除任务", Toast.LENGTH_SHORT).show();
            }
            refreshDownloadPage();
        }
    };

    // ---------------- 分类浏览（对齐桌面端「分类」页） ----------------

    private static final String[][] BROWSE_ORDERS = {
            {"最近更新", "-datetime_updated"}, {"最早更新", "datetime_updated"},
            {"最热门", "-popular"}, {"最多观看", "-views"}};
    private static final String[][] BROWSE_TOPS = {
            {"全部", ""}, {"日漫", "japan"}, {"韩漫", "korea"},
            {"美漫", "west"}, {"已完结", "finish"}};

    private ComicAdapter browseAdapter;
    private ListView browseList;
    private TextView browseFoot;
    private final List<String[]> browseThemes = new ArrayList<>();
    private int browseOrder = 0, browseTop = 0, browseTheme = -1;
    /** 分类页数据源：0=拷贝漫画 API（/comics）  1=mangacopy 网页（/comics?theme=） */
    private int browseSource = 0;
    private final List<TextView> browseSourceViews = new ArrayList<>();
    private int browseOffset = 0;
    private boolean browseLoading = false;
    /** 分类页是否已到末页 */
    private boolean browseNoMore = false;
    private final List<TextView> browseOrderViews = new ArrayList<>();
    private final List<TextView> browseTopViews = new ArrayList<>();
    private LinearLayout browseThemeRow;

    private View buildBrowse() {
        LinearLayout page = Ui.vertical(this);

        LinearLayout head = Ui.horizontal(this);
        head.setBackgroundColor(Ui.CARD);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 12));
        head.addView(Ui.text(this, "分类浏览", 17, Ui.TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView refresh = Ui.text(this, "⟳ 刷新", 12.5f, Ui.PRIMARY, true);
        refresh.setPadding(Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 6));
        refresh.setBackground(Ui.round(Color.parseColor("#EEE9FF"), 16, this));
        refresh.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { browseOffset = 0; loadBrowse(true); }
        });
        head.addView(refresh);
        page.addView(head);

        // ---- 筛选卡片 ----
        LinearLayout filter = Ui.vertical(this);
        filter.setBackgroundColor(Ui.CARD);
        filter.setPadding(Ui.dp(this, 12), Ui.dp(this, 4), Ui.dp(this, 12), Ui.dp(this, 10));

        // ---- 数据源切换（拷贝漫画 API / mangacopy 网页）----
        filter.addView(Ui.text(this, "数据源", 11.5f, Ui.TEXT2, false));
        LinearLayout srcRow = Ui.horizontal(this);
        srcRow.setPadding(0, Ui.dp(this, 5), 0, 0);
        browseSourceViews.clear();
        String[] srcNames = {"拷贝漫画", "mangacopy"};
        for (int i = 0; i < srcNames.length; i++) {
            final int idx = i;
            TextView t = Ui.text(this, srcNames[i], 12.5f, Ui.TEXT2, false);
            t.setGravity(Gravity.CENTER);
            t.setPadding(Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 6));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.rightMargin = Ui.dp(this, 6);
            t.setLayoutParams(lp);
            t.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    if (browseSource == idx) return;
                    browseSource = idx;
                    styleBrowseChips();
                    browseTheme = -1;
                    browseOffset = 0;
                    loadBrowse(true);
                    loadBrowseThemes();
                }
            });
            srcRow.addView(t);
            browseSourceViews.add(t);
        }
        filter.addView(srcRow);

        filter.addView(Ui.text(this, "排序", 11.5f, Ui.TEXT2, false));
        LinearLayout orderRow = Ui.horizontal(this);
        orderRow.setPadding(0, Ui.dp(this, 5), 0, 0);
        browseOrderViews.clear();
        for (int i = 0; i < BROWSE_ORDERS.length; i++) {
            final int idx = i;
            TextView t = Ui.text(this, BROWSE_ORDERS[i][0], 12.5f, Ui.TEXT2, false);
            t.setGravity(Gravity.CENTER);
            t.setPadding(Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 6));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.rightMargin = Ui.dp(this, 6);
            t.setLayoutParams(lp);
            t.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    browseOrder = idx;
                    styleBrowseChips();
                    browseOffset = 0;
                    loadBrowse(true);
                }
            });
            orderRow.addView(t);
            browseOrderViews.add(t);
        }
        filter.addView(orderRow);

        filter.addView(Ui.text(this, "地区 / 状态", 11.5f, Ui.TEXT2, false));
        LinearLayout topRow = Ui.horizontal(this);
        topRow.setPadding(0, Ui.dp(this, 5), 0, 0);
        browseTopViews.clear();
        for (int i = 0; i < BROWSE_TOPS.length; i++) {
            final int idx = i;
            TextView t = Ui.text(this, BROWSE_TOPS[i][0], 12.5f, Ui.TEXT2, false);
            t.setGravity(Gravity.CENTER);
            t.setPadding(Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 6));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.rightMargin = Ui.dp(this, 6);
            t.setLayoutParams(lp);
            t.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    browseTop = idx;
                    styleBrowseChips();
                    browseOffset = 0;
                    loadBrowse(true);
                }
            });
            topRow.addView(t);
            browseTopViews.add(t);
        }
        filter.addView(topRow);

        // 题材（横向滚动）
        filter.addView(Ui.text(this, "题材", 11.5f, Ui.TEXT2, false));
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        browseThemeRow = Ui.horizontal(this);
        hsv.addView(browseThemeRow);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = Ui.dp(this, 5);
        filter.addView(hsv, hlp);
        page.addView(filter);

        // ---- 列表 ----
        browseAdapter = new ComicAdapter(this);
        browseList = new ListView(this);
        browseList.setDivider(null);
        browseList.setDividerHeight(Ui.dp(this, 1));
        browseList.setBackgroundColor(Ui.BG);
        browseFoot = Ui.text(this, "加载中…", 12, Ui.TEXT2, false);
        browseFoot.setGravity(Gravity.CENTER);
        browseFoot.setPadding(0, Ui.dp(this, 14), 0, Ui.dp(this, 18));
        browseList.addFooterView(browseFoot, null, false);
        browseList.setAdapter(browseAdapter);
        browseList.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            public void onItemClick(AdapterView<?> p, View v, int pos, long id) {
                if (pos < browseAdapter.items.size()) openDetail(browseAdapter.items.get(pos));
            }
        });
        browseList.setOnScrollListener(new AbsListView.OnScrollListener() {
            public void onScrollStateChanged(AbsListView v, int s) { }
            public void onScroll(AbsListView v, int first, int visible, int total) {
                // 【v2.1】异常兜底 + 边界
                try {
                    if (browseNoMore) return;
                    if (total <= 0 || visible <= 0) return;
                    if (visible + first >= total - 2 && !browseLoading
                            && browseAdapter != null && browseAdapter.getCount() > 0) {
                        loadBrowse(false);
                    }
                } catch (Exception ignored) {
                }
            }
        });
        page.addView(browseList, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        styleBrowseChips();
        loadBrowse(true);
        loadBrowseThemes();
        return page;
    }

    /** 题材 chip（后台加载） */
    private void loadBrowseThemes() {
        final int src = browseSource;
        net.execute(new Runnable() {
            public void run() {
                final List<String[]> tags = new ArrayList<>();
                try {
                    if (src == 1) {
                        // mangacopy 网页题材（来自 https://www.mangacopy.com/filter）
                        tags.addAll(Prefs.getApi(MainActivity.this).mangacopyThemes());
                    } else {
                        tags.addAll(Prefs.getApi(MainActivity.this).themeTags());
                    }
                } catch (Exception ignored) {
                }
                ui.post(new Runnable() {
                    public void run() {
                        if (browseThemeRow == null) return;
                        browseThemes.clear();
                        browseThemes.add(new String[]{"全部", ""});
                        browseThemes.addAll(tags);
                        browseThemeRow.removeAllViews();
                        for (int i = 0; i < browseThemes.size(); i++) {
                            final int idx = i;
                            TextView t = Ui.text(MainActivity.this, browseThemes.get(i)[0],
                                    12.5f, Ui.TEXT2, false);
                            t.setGravity(Gravity.CENTER);
                            t.setPadding(Ui.dp(MainActivity.this, 12), Ui.dp(MainActivity.this, 6),
                                    Ui.dp(MainActivity.this, 12), Ui.dp(MainActivity.this, 6));
                            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT);
                            lp.rightMargin = Ui.dp(MainActivity.this, 8);
                            t.setLayoutParams(lp);
                            t.setOnClickListener(new View.OnClickListener() {
                                public void onClick(View v) {
                                    browseTheme = idx;
                                    styleBrowseChips();
                                    browseOffset = 0;
                                    loadBrowse(true);
                                }
                            });
                            browseThemeRow.addView(t);
                        }
                        styleBrowseChips();
                    }
                });
            }
        });
    }

    /** chip 选中样式 */
    private void styleBrowseChips() {
        for (int i = 0; i < browseSourceViews.size(); i++) {
            boolean on = i == browseSource;
            TextView t = browseSourceViews.get(i);
            t.setTextColor(on ? Ui.PRIMARY : Ui.TEXT2);
            t.setTypeface(null, on ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
            t.setBackground(on ? Ui.round(Color.parseColor("#EEE9FF"), 16, this)
                    : Ui.round(Color.parseColor("#F2F3F8"), 16, this));
        }
        for (int i = 0; i < browseOrderViews.size(); i++) {
            boolean on = i == browseOrder;
            TextView t = browseOrderViews.get(i);
            t.setTextColor(on ? Ui.PRIMARY : Ui.TEXT2);
            t.setTypeface(null, on ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
            t.setBackground(on ? Ui.round(Color.parseColor("#EEE9FF"), 16, this)
                    : Ui.round(Color.parseColor("#F2F3F8"), 16, this));
        }
        for (int i = 0; i < browseTopViews.size(); i++) {
            boolean on = i == browseTop;
            TextView t = browseTopViews.get(i);
            t.setTextColor(on ? Ui.PRIMARY : Ui.TEXT2);
            t.setTypeface(null, on ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
            t.setBackground(on ? Ui.round(Color.parseColor("#EEE9FF"), 16, this)
                    : Ui.round(Color.parseColor("#F2F3F8"), 16, this));
        }
        if (browseThemeRow == null) return;
        for (int i = 0; i < browseThemeRow.getChildCount(); i++) {
            TextView t = (TextView) browseThemeRow.getChildAt(i);
            boolean on = i == browseTheme;
            t.setTextColor(on ? Ui.PRIMARY : Ui.TEXT2);
            t.setTypeface(null, on ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
            t.setBackground(on ? Ui.round(Color.parseColor("#EEE9FF"), 16, this)
                    : Ui.round(Color.parseColor("#F2F3F8"), 16, this));
        }
    }

    private void loadBrowse(final boolean reset) {
        if (browseLoading || browseAdapter == null) return;
        browseLoading = true;
        if (reset) {
            browseOffset = 0;
            browseNoMore = false;
            browseFoot.setText("加载中…");
        }
        if (!reset && browseNoMore) return;
        final int off = browseOffset;
        final int src = browseSource;
        final String ordering = BROWSE_ORDERS[browseOrder][1];
        final String top = BROWSE_TOPS[browseTop][1];
        final String theme = (browseTheme >= 0 && browseTheme < browseThemes.size())
                ? browseThemes.get(browseTheme)[1] : "";
        net.execute(new Runnable() {
            public void run() {
                List<Api.Comic> list = new ArrayList<>();
                String err = null;
                try {
                    if (src == 1) {
                        // mangacopy 网页数据源（题材 + ordering）
                        list = Prefs.getApi(MainActivity.this)
                                .mangacopyBrowse(theme, ordering, off);
                    } else {
                        list = Prefs.getApi(MainActivity.this).browse(off, ordering, theme, top);
                    }
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final List<Api.Comic> fl = list;
                final String fe = err;
                ui.post(new Runnable() {
                    public void run() {
                        browseLoading = false;
                        if (fl.isEmpty() && fe != null) {
                            browseFoot.setText("加载失败：" + fe);
                            return;
                        }
                        browseAdapter.setData(fl, off > 0);
                        browseOffset = off + fl.size();
                        browseFoot.setText(fl.isEmpty() ? "没有更多了" : "");
                        if (fl.isEmpty() || fl.size() < Api.PAGE_SIZE) browseNoMore = true;
                    }
                });
            }
        });
    }

    private void refreshBrowse() {
        if (browseAdapter != null && browseAdapter.getCount() == 0) loadBrowse(true);
    }

    // ---------------- 书架（封面墙） ----------------

    private View buildLibrary() {
        LinearLayout page = Ui.vertical(this);

        LinearLayout head = Ui.horizontal(this);
        head.setBackgroundColor(Ui.CARD);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 6));
        head.addView(Ui.text(this, "书架", 17, Ui.TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView refresh = Ui.text(this, "⟳ 刷新", 12.5f, Ui.PRIMARY, true);
        refresh.setPadding(Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 6));
        refresh.setBackground(Ui.round(Color.parseColor("#EEE9FF"), 16, this));
        refresh.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { refreshLibTab(); }
        });
        head.addView(refresh);
        page.addView(head);

        // 分段：已下载 / 收藏 / 阅读记录
        LinearLayout seg = Ui.horizontal(this);
        seg.setBackgroundColor(Ui.CARD);
        seg.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 12), Ui.dp(this, 10));
        libSegViews.clear();
        String[] names = {"已下载", "收藏", "阅读记录"};
        for (int i = 0; i < names.length; i++) {
            final int idx = i;
            TextView t = Ui.text(this, names[i], 13, Ui.TEXT2, false);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, Ui.dp(this, 7), 0, Ui.dp(this, 7));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.leftMargin = Ui.dp(this, 3);
            lp.rightMargin = Ui.dp(this, 3);
            t.setLayoutParams(lp);
            t.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { selectLibTab(idx); }
            });
            seg.addView(t);
            libSegViews.add(t);
        }
        page.addView(seg);

        FrameLayout box = new FrameLayout(this);

        // ---- 已下载 ----
        libAdapter = new GridAdapter();
        libList = new ListView(this);
        libList.setDivider(null);
        libList.setDividerHeight(0);
        libEmpty = Ui.text(this, "还没有下载的漫画\n去「发现」里挑一本吧", 13, Ui.TEXT2, false);
        libEmpty.setGravity(Gravity.CENTER);
        libEmpty.setPadding(0, Ui.dp(this, 40), 0, 0);
        libList.addFooterView(libEmpty, null, false);
        libList.setAdapter(libAdapter);
        libList.setBackgroundColor(Ui.BG);
        box.addView(libList, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // ---- 收藏 ----
        favAdapter = new FavAdapter();
        favList = new ListView(this);
        favList.setDivider(null);
        favList.setDividerHeight(0);
        favEmpty = Ui.text(this, "还没有收藏\n在漫画详情页点右上角 ☆ 收藏", 13, Ui.TEXT2, false);
        favEmpty.setGravity(Gravity.CENTER);
        favEmpty.setPadding(0, Ui.dp(this, 40), 0, 0);
        favList.addFooterView(favEmpty, null, false);
        favList.setAdapter(favAdapter);
        favList.setBackgroundColor(Ui.BG);
        favList.setVisibility(View.GONE);
        box.addView(favList, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // ---- 阅读记录 ----
        histAdapter = new HistAdapter();
        histList = new ListView(this);
        histList.setDivider(null);
        histList.setDividerHeight(Ui.dp(this, 1));
        histEmpty = Ui.text(this, "还没有阅读记录\n打开任意章节后会自动记录", 13, Ui.TEXT2, false);
        histEmpty.setGravity(Gravity.CENTER);
        histEmpty.setPadding(0, Ui.dp(this, 40), 0, 0);
        histList.addFooterView(histEmpty, null, false);
        histList.setAdapter(histAdapter);
        histList.setBackgroundColor(Ui.BG);
        histList.setVisibility(View.GONE);
        box.addView(histList, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        page.addView(box, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        selectLibTab(0);
        return page;
    }

    private void selectLibTab(int idx) {
        libTab = idx;
        for (int i = 0; i < libSegViews.size(); i++) {
            boolean on = i == idx;
            TextView t = libSegViews.get(i);
            t.setTextColor(on ? Ui.PRIMARY : Ui.TEXT2);
            t.setTypeface(null, on ? android.graphics.Typeface.BOLD
                    : android.graphics.Typeface.NORMAL);
            t.setBackground(on ? Ui.round(Color.parseColor("#EEE9FF"), 14, this) : null);
        }
        if (libList != null) libList.setVisibility(idx == 0 ? View.VISIBLE : View.GONE);
        if (favList != null) favList.setVisibility(idx == 1 ? View.VISIBLE : View.GONE);
        if (histList != null) histList.setVisibility(idx == 2 ? View.VISIBLE : View.GONE);
        refreshLibTab();
    }

    private void refreshLibTab() {
        if (libTab == 0) loadLibrary();
        else if (libTab == 1) loadFavs();
        else loadHistory();
    }

    /** 两列封面墙（已下载 / 收藏共用视觉） */
    class GridAdapter extends BaseAdapter {
        public int getCount() { return (libItems.size() + 1) / 2; }
        public Object getItem(int i) { return libItems.get(i * 2); }
        public long getItemId(int i) { return i; }

        public View getView(int row, View cv, ViewGroup parent) {
            // 书架数据量小，直接重建行，避免复用导致的 tag/子视图错乱
            LinearLayout line = Ui.horizontal(MainActivity.this);
            line.setPadding(Ui.dp(MainActivity.this, 8), Ui.dp(MainActivity.this, 6),
                    Ui.dp(MainActivity.this, 8), Ui.dp(MainActivity.this, 6));
            line.setBackgroundColor(Ui.BG);
            for (int k = 0; k < 2; k++) {
                View card = buildCard();
                line.addView(card, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                int idx = row * 2 + k;
                if (idx < libItems.size()) {
                    final LocalItem it = libItems.get(idx);
                    bindCard(card, it);
                    // 关键修复：按卡片绑定点击，左/右卡片各自对应自己的漫画
                    card.setOnClickListener(new View.OnClickListener() {
                        public void onClick(View v) { openLocalDetailPage(it); }
                    });
                    card.setVisibility(View.VISIBLE);
                } else {
                    card.setOnClickListener(null);
                    card.setVisibility(View.INVISIBLE);
                }
            }
            return line;
        }

        private View buildCard() {
            LinearLayout card = Ui.vertical(MainActivity.this);
            card.setPadding(Ui.dp(MainActivity.this, 6), Ui.dp(MainActivity.this, 6),
                    Ui.dp(MainActivity.this, 6), Ui.dp(MainActivity.this, 6));
            card.setBackground(Ui.round(Ui.CARD, 12, MainActivity.this));

            ImageView cover = new ImageView(MainActivity.this);
            cover.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(MainActivity.this, 190)));
            cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
            cover.setBackgroundResource(R.drawable.cover_bg);
            cover.setTag("c");

            TextView name = Ui.text(MainActivity.this, "", 12.5f, Ui.TEXT, true);
            name.setMaxLines(2);
            name.setPadding(0, Ui.dp(MainActivity.this, 6), 0, 0);
            name.setTag("n");

            TextView sub = Ui.text(MainActivity.this, "", 10.5f, Ui.TEXT2, false);
            sub.setPadding(0, Ui.dp(MainActivity.this, 2), 0, 0);
            sub.setTag("s");

            card.addView(cover);
            card.addView(name);
            card.addView(sub);
            return card;
        }

        private void bindCard(View card, LocalItem it) {
            ImageView cover = (ImageView) card.findViewWithTag("c");
            TextView name = (TextView) card.findViewWithTag("n");
            TextView sub = (TextView) card.findViewWithTag("s");
            if (cover == null || name == null || sub == null) return;
            name.setText(it.comic);
            if (it.lastChapter != null && !it.lastChapter.isEmpty()) {
                sub.setText(String.format("继续：%s %d/%d", it.lastChapter,
                        it.lastPage + 1, Math.max(it.lastTotal, it.lastPage + 1)));
                sub.setTextColor(Ui.PRIMARY);
            } else {
                sub.setText(it.chapters.size() + " 章 · " + it.imageCount + " 张");
                sub.setTextColor(Ui.TEXT2);
            }
            cover.setImageDrawable(null);
            if (it.coverFile != null) ImgLoader.load("file:" + it.coverFile, cover);
        }
    }

    // ---------------- 收藏（本地） ----------------

    private void loadFavs() {
        favItems.clear();
        favItems.addAll(LocalStore.favs(this));
        favAdapter.notifyDataSetChanged();
        favEmpty.setText(favItems.isEmpty()
                ? "还没有收藏\n在漫画详情页点右上角 ☆ 收藏" : "");
    }

    class FavAdapter extends BaseAdapter {
        public int getCount() { return (favItems.size() + 1) / 2; }
        public Object getItem(int i) { return favItems.get(i * 2); }
        public long getItemId(int i) { return i; }

        public View getView(int row, View cv, ViewGroup parent) {
            LinearLayout line = Ui.horizontal(MainActivity.this);
            line.setPadding(Ui.dp(MainActivity.this, 8), Ui.dp(MainActivity.this, 6),
                    Ui.dp(MainActivity.this, 8), Ui.dp(MainActivity.this, 6));
            line.setBackgroundColor(Ui.BG);
            for (int k = 0; k < 2; k++) {
                int idx = row * 2 + k;
                View card = buildCard();
                line.addView(card, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                if (idx < favItems.size()) {
                    final Api.Comic cm = favItems.get(idx);
                    bind(card, cm);
                    card.setOnClickListener(new View.OnClickListener() {
                        public void onClick(View v) { openDetail(cm); }
                    });
                    card.setOnLongClickListener(new View.OnLongClickListener() {
                        public boolean onLongClick(View v) {
                            new AlertDialog.Builder(MainActivity.this)
                                    .setTitle(cm.name)
                                    .setItems(new String[]{"取消收藏"}, new DialogInterface.OnClickListener() {
                                        public void onClick(DialogInterface d, int w) {
                                            LocalStore.removeFav(MainActivity.this, cm.pathWord);
                                            loadFavs();
                                        }
                                    })
                                    .setNegativeButton("关闭", null).show();
                            return true;
                        }
                    });
                    card.setVisibility(View.VISIBLE);
                } else {
                    card.setOnClickListener(null);
                    card.setVisibility(View.INVISIBLE);
                }
            }
            return line;
        }

        private View buildCard() {
            LinearLayout card = Ui.vertical(MainActivity.this);
            card.setPadding(Ui.dp(MainActivity.this, 6), Ui.dp(MainActivity.this, 6),
                    Ui.dp(MainActivity.this, 6), Ui.dp(MainActivity.this, 6));
            card.setBackground(Ui.round(Ui.CARD, 12, MainActivity.this));
            ImageView cover = new ImageView(MainActivity.this);
            cover.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(MainActivity.this, 190)));
            cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
            cover.setBackgroundResource(R.drawable.cover_bg);
            cover.setTag("c");
            TextView name = Ui.text(MainActivity.this, "", 12.5f, Ui.TEXT, true);
            name.setMaxLines(2);
            name.setPadding(0, Ui.dp(MainActivity.this, 6), 0, 0);
            name.setTag("n");
            TextView sub = Ui.text(MainActivity.this, "", 10.5f, Ui.TEXT2, false);
            sub.setPadding(0, Ui.dp(MainActivity.this, 2), 0, 0);
            sub.setTag("s");
            card.addView(cover);
            card.addView(name);
            card.addView(sub);
            return card;
        }

        private void bind(View card, Api.Comic cm) {
            ImageView cover = (ImageView) card.findViewWithTag("c");
            TextView name = (TextView) card.findViewWithTag("n");
            TextView sub = (TextView) card.findViewWithTag("s");
            if (cover == null || name == null || sub == null) return;
            name.setText(cm.name);
            sub.setText(cm.author == null || cm.author.isEmpty() ? "佚名" : cm.author);
            sub.setTextColor(Ui.TEXT2);
            cover.setImageDrawable(null);
            ImgLoader.load(cm.cover, cover);
        }
    }

    // ---------------- 阅读记录（本地） ----------------

    private void loadHistory() {
        histItems.clear();
        // 每本漫画只显示最新一条（历史里可能残留旧版按章节记录的重复项）
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (LocalStore.Hist h : LocalStore.history(this)) {
            if (seen.add(h.comic)) histItems.add(h);
        }
        histAdapter.notifyDataSetChanged();
        histEmpty.setText(histItems.isEmpty()
                ? "还没有阅读记录\n打开任意章节后会自动记录" : "");
    }

    class HistAdapter extends BaseAdapter {
        public int getCount() { return histItems.size(); }
        public Object getItem(int i) { return histItems.get(i); }
        public long getItemId(int i) { return i; }

        public View getView(int pos, View cv, ViewGroup parent) {
            // 记录条数有限，直接重建行：避免 ListView 把 footer（无 tag）当成复用行导致 NPE
            LinearLayout row;
            {
                row = Ui.horizontal(MainActivity.this);
                row.setPadding(Ui.dp(MainActivity.this, 14), Ui.dp(MainActivity.this, 10),
                        Ui.dp(MainActivity.this, 14), Ui.dp(MainActivity.this, 10));
                row.setBackgroundColor(Ui.CARD);
                row.setGravity(Gravity.CENTER_VERTICAL);
                ImageView cover = new ImageView(MainActivity.this);
                cover.setLayoutParams(new LinearLayout.LayoutParams(Ui.dp(MainActivity.this, 46),
                        Ui.dp(MainActivity.this, 62)));
                cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
                cover.setBackgroundResource(R.drawable.cover_bg);
                cover.setTag("c");
                row.addView(cover);

                LinearLayout info = Ui.vertical(MainActivity.this);
                LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                ilp.leftMargin = Ui.dp(MainActivity.this, 12);
                info.setLayoutParams(ilp);
                TextView name = Ui.text(MainActivity.this, "", 14, Ui.TEXT, true);
                name.setTag("n");
                name.setMaxLines(1);
                TextView ch = Ui.text(MainActivity.this, "", 12, Ui.TEXT2, false);
                ch.setTag("h");
                ch.setPadding(0, Ui.dp(MainActivity.this, 5), 0, 0);
                ch.setMaxLines(1);
                info.addView(name);
                info.addView(ch);
                row.addView(info);

                LinearLayout right = Ui.vertical(MainActivity.this);
                right.setGravity(Gravity.END);
                TextView prog = Ui.text(MainActivity.this, "", 11.5f, Ui.PRIMARY, true);
                prog.setTag("p");
                TextView time = Ui.text(MainActivity.this, "", 10.5f, Ui.TEXT2, false);
                time.setTag("t");
                time.setPadding(0, Ui.dp(MainActivity.this, 5), 0, 0);
                right.addView(prog);
                right.addView(time);
                row.addView(right);
                cv = row;
            }
            final LocalStore.Hist h = histItems.get(pos);
            ImgLoader.load(h.cover, (ImageView) cv.findViewWithTag("c"));
            ((TextView) cv.findViewWithTag("n")).setText(h.comic);
            ((TextView) cv.findViewWithTag("h")).setText(h.chapter);
            TextView prog = cv.findViewWithTag("p");
            prog.setText(h.total > 0 ? String.format("%d/%d 页", h.page + 1, h.total) : "—");
            ((TextView) cv.findViewWithTag("t")).setText(h.time);
            cv.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    if (h.pathWord == null || h.pathWord.isEmpty()) {
                        // 本地阅读记录：直接回到那一章的本地阅读
                        File dir = new File(new File(Downloader.rootDir(MainActivity.this),
                                Downloader.safe(h.comic)), Downloader.safe(h.chapter));
                        if (!dir.isDirectory()) {
                            Toast.makeText(MainActivity.this, "本地文件已不存在",
                                    Toast.LENGTH_SHORT).show();
                            return;
                        }
                        Intent i = new Intent(MainActivity.this, ReaderActivity.class);
                        i.putExtra("local_dir", dir.getAbsolutePath());
                        i.putExtra("comic_name", h.comic);
                        i.putExtra("chapter_name", h.chapter);
                        if (h.cover != null && h.cover.startsWith("file:")) i.putExtra("cover", h.cover);
                        startActivity(i);
                        return;
                    }
                    Api.Comic cm = new Api.Comic();
                    cm.name = h.comic;
                    cm.pathWord = h.pathWord;
                    cm.cover = h.cover;
                    openDetail(cm);
                }
            });
            cv.setOnLongClickListener(new View.OnLongClickListener() {
                public boolean onLongClick(View v) {
                    new AlertDialog.Builder(MainActivity.this)
                            .setTitle(h.comic + " · " + h.chapter)
                            .setItems(new String[]{"删除这条记录"}, new DialogInterface.OnClickListener() {
                                public void onClick(DialogInterface d, int w) {
                                    LocalStore.removeHistory(MainActivity.this, h.comic, h.chapter);
                                    loadHistory();
                                }
                            })
                            .setNegativeButton("关闭", null).show();
                    return true;
                }
            });
            return cv;
        }
    }

    private void loadLibrary() {
        if (libAdapter == null) return;
        libEmpty.setText("扫描中…");
        net.execute(new Runnable() {
            public void run() {
                final List<LocalItem> items = new ArrayList<>();
                File root = Downloader.rootDir(MainActivity.this);
                File[] comics = root.listFiles();
                if (comics != null) {
                    // 【v1.9】漫画目录自然排序
                    NaturalSort.sort(comics);
                    for (File c : comics) {
                        if (!c.isDirectory()) continue;
                        LocalItem it = new LocalItem();
                        it.comic = c.getName();
                        File[] chs = c.listFiles();
                        if (chs == null) continue;
                        // 【v1.9】章节自然排序
                        NaturalSort.sort(chs);
                        for (File ch : chs) {
                            if (!ch.isDirectory()) continue;
                            File[] imgs = ch.listFiles();
                            int n = 0;
                            String first = null;
                            if (imgs != null) {
                                // 【v1.9】页面自然排序（封面取真正第一页）
                                NaturalSort.sort(imgs);
                                for (File f : imgs) {
                                    String lf = f.getName().toLowerCase();
                                    if (lf.endsWith(".jpg") || lf.endsWith(".jpeg")
                                            || lf.endsWith(".png") || lf.endsWith(".webp")) {
                                        n++;
                                        if (first == null) first = f.getAbsolutePath();
                                    }
                                }
                            }
                            if (n > 0) {
                                it.chapters.add(ch.getName());
                                it.imageCount += n;
                                if (it.coverFile == null) it.coverFile = first;
                            }
                        }
                        if (!it.chapters.isEmpty()) {
                            String last = Prefs.lastChapter(MainActivity.this, it.comic);
                            if (!last.isEmpty() && it.chapters.contains(last)) {
                                it.lastChapter = last;
                                it.lastPage = Prefs.progressPage(MainActivity.this, it.comic, last);
                                it.lastTotal = Prefs.progressTotal(MainActivity.this, it.comic, last);
                            }
                            items.add(it);
                        }
                    }
                }
                ui.post(new Runnable() {
                    public void run() {
                        libItems.clear();
                        libItems.addAll(items);
                        libAdapter.notifyDataSetChanged();
                        libEmpty.setText(items.isEmpty()
                                ? "还没有下载的漫画\n去「发现」里挑一本吧" : "");
                    }
                });
            }
        });
    }

    // ---------------- 设置 ----------------

    /** 【v2.7】重建设置页（登录状态变化后调用） */
    private void refreshSettingsPage() {
        pages.set(5, buildSettings());
        if (curTab == 5) {
            content.removeAllViews();
            content.addView(pages.get(5));
        } else {
            switchTab(5);
        }
    }

    /**
     * 【v2.7】账号卡片：登录 / 退出。
     *
     * 登录走 Api.login()（密码 Base64(pwd-salt) + form-urlencoded），
     * 成功后 token 存 Prefs，getApi() 会把它注入每个请求的 authorization 头。
     */
    private View buildAccountCard() {
        LinearLayout card = Ui.vertical(this);
        card.setBackground(Ui.round(Ui.CARD, 14, this));
        card.setPadding(Ui.dp(this, 16), Ui.dp(this, 14), Ui.dp(this, 16), Ui.dp(this, 14));

        LinearLayout head = Ui.horizontal(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        boolean logged = Prefs.loggedIn(this);
        head.addView(Ui.text(this, "账号", 15, Ui.TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView state = Ui.text(this, logged ? "已登录" : "未登录",
                12, logged ? Ui.SUCCESS : Ui.TEXT2, false);
        head.addView(state);
        card.addView(head);

        TextView sub = Ui.text(this,
                logged ? (Prefs.userName(this).isEmpty() ? "已保存 Token" : Prefs.userName(this))
                       : "登录后可同步收藏、查看书架",
                11.5f, Ui.TEXT2, false);
        sub.setPadding(0, Ui.dp(this, 6), 0, 0);
        card.addView(sub);

        TextView btn = Ui.text(this, logged ? "退出登录" : "登录账号", 13.5f,
                logged ? Ui.WARNING : Color.WHITE, true);
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 10));
        btn.setBackground(logged ? Ui.round(Color.parseColor("#FFF3E0"), 12, this)
                                 : Ui.round(Ui.PRIMARY, 12, this));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, 12);
        btn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (Prefs.loggedIn(MainActivity.this)) confirmLogout();
                else showLoginDialog();
            }
        });
        card.addView(btn, lp);
        return card;
    }

    private void confirmLogout() {
        new android.app.AlertDialog.Builder(this)
                .setTitle("退出登录")
                .setMessage("退出后收藏同步等功能不可用，本地已下载的漫画不受影响。")
                .setPositiveButton("退出", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        Prefs.logout(MainActivity.this);
                        Toast.makeText(MainActivity.this, "已退出登录", Toast.LENGTH_SHORT).show();
                        refreshSettingsPage();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showLoginDialog() {
        LinearLayout box = Ui.vertical(this);
        int pad = Ui.dp(this, 20);
        box.setPadding(pad, Ui.dp(this, 8), pad, 0);
        final EditText etUser = new EditText(this);
        etUser.setHint("账号（手机号/邮箱）");
        etUser.setSingleLine(true);
        etUser.setText(Prefs.userName(this));
        box.addView(etUser);

        final EditText etPwd = new EditText(this);
        etPwd.setHint("密码");
        etPwd.setSingleLine(true);
        etPwd.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        box.addView(etPwd);

        final android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
                .setTitle("登录拷贝漫画")
                .setView(box)
                .setPositiveButton("登录", null)
                .setNegativeButton("取消", null)
                .create();
        dlg.setOnShowListener(new android.content.DialogInterface.OnShowListener() {
            public void onShow(android.content.DialogInterface d) {
                dlg.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
                        .setOnClickListener(new View.OnClickListener() {
                    public void onClick(View v) {
                        final String u = etUser.getText().toString().trim();
                        String p = etPwd.getText().toString();
                        if (u.isEmpty() || p.isEmpty()) {
                            Toast.makeText(MainActivity.this, "请填写账号和密码",
                                    Toast.LENGTH_SHORT).show();
                            return;
                        }
                        doLogin(u, p, dlg);
                    }
                });
            }
        });
        dlg.show();
    }

    private void doLogin(final String user, final String pwd,
                         final android.app.AlertDialog dlg) {
        final android.app.ProgressDialog pd =
                android.app.ProgressDialog.show(this, null, "登录中…", true, false);
        new Thread(new Runnable() {
            public void run() {
                String tk = null;
                String errTmp = null;
                try {
                    Api api = Prefs.getApi(MainActivity.this);
                    tk = api.login(user, pwd);
                } catch (Exception e) {
                    errTmp = e.getMessage() == null ? "登录失败" : e.getMessage();
                }
                final String ftk = tk;
                final String err = errTmp;
                ui.post(new Runnable() {
                    public void run() {
                        pd.dismiss();
                        if (ftk != null) {
                            Prefs.setToken(MainActivity.this, ftk);
                            Prefs.setUserName(MainActivity.this, user);
                            if (dlg != null) dlg.dismiss();
                            Toast.makeText(MainActivity.this, "登录成功",
                                    Toast.LENGTH_SHORT).show();
                            refreshSettingsPage();
                        } else {
                            Toast.makeText(MainActivity.this,
                                    "登录失败：" + err, Toast.LENGTH_LONG).show();
                        }
                    }
                });
            }
        }, "login").start();
    }

    private View buildSettings() {
        ScrollView sv = new ScrollView(this);
        LinearLayout page = Ui.vertical(this);
        page.setPadding(Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 24));
        sv.addView(page);

        page.addView(Ui.text(this, "设置", 19, Ui.TEXT, true));
        page.addView(Ui.space(this, 12));

        // ---- 【v2.7】账号 ----
        page.addView(buildAccountCard());
        page.addView(Ui.space(this, 14));

        // ---- API 管理 ----
        LinearLayout apiCard = Ui.vertical(this);
        apiCard.setBackground(Ui.round(Ui.CARD, 14, this));
        apiCard.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 12));

        LinearLayout apiHead = Ui.horizontal(this);
        apiHead.setGravity(Gravity.CENTER_VERTICAL);
        apiHead.addView(Ui.text(this, "API 域名", 15, Ui.TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView addBtn = Ui.text(this, "+ 添加", 12.5f, Ui.PRIMARY, true);
        addBtn.setPadding(Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 6));
        addBtn.setBackground(Ui.round(Color.parseColor("#EEE9FF"), 16, this));
        addBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showAddApiDialog(); }
        });
        apiHead.addView(addBtn);
        apiCard.addView(apiHead);

        LinearLayout apiRow = Ui.horizontal(this);
        apiRow.setGravity(Gravity.CENTER_VERTICAL);
        apiRow.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 6));

        final List<Api.Host> hosts = Prefs.allHosts(this);
        final Spinner sp = new Spinner(this);
        final List<String> names = new ArrayList<>();
        for (Api.Host h : hosts) names.add(h.name);
        sp.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, names));
        for (int i = 0; i < hosts.size(); i++) {
            if (hosts.get(i).name.equals(Prefs.hostName(this))) { sp.setSelection(i); break; }
        }
        sp.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            public void onItemSelected(AdapterView<?> p, View v, int i, long id) {
                if (i >= 0 && i < hosts.size()) {
                    Api.Host h = hosts.get(i);
                    Prefs.setHost(MainActivity.this, h.name, h.url);
                }
            }
            public void onNothingSelected(AdapterView<?> p) { }
        });
        apiRow.addView(sp, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView delBtn = Ui.text(this, "删除", 12.5f, Color.parseColor("#C62828"), true);
        delBtn.setPadding(Ui.dp(this, 10), Ui.dp(this, 6), Ui.dp(this, 10), Ui.dp(this, 6));
        delBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                Api.Host cur = hosts.get(sp.getSelectedItemPosition());
                if (cur.builtin) {
                    Toast.makeText(MainActivity.this, "内置域名不可删除", Toast.LENGTH_SHORT).show();
                    return;
                }
                Prefs.removeCustomHost(MainActivity.this, cur.name);
                pages.set(5, buildSettings());
                content.removeAllViews();
                content.addView(pages.get(5));
                Toast.makeText(MainActivity.this, "已删除 " + cur.name, Toast.LENGTH_SHORT).show();
            }
        });
        apiRow.addView(delBtn);

        TextView testBtn = Ui.text(this, "⚡ 测速", 12.5f, Color.WHITE, true);
        testBtn.setPadding(Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 6));
        testBtn.setBackground(Ui.round(Ui.PRIMARY, 16, this));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.leftMargin = Ui.dp(this, 8);
        testBtn.setLayoutParams(tlp);
        testBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, SpeedTestActivity.class));
            }
        });
        apiRow.addView(testBtn);
        apiCard.addView(apiRow);
        page.addView(apiCard);

        page.addView(Ui.space(this, 14));

        // ---- 其它设置 ----
        LinearLayout card = Ui.vertical(this);
        card.setBackground(Ui.round(Ui.CARD, 14, this));
        card.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));

        LinearLayout row2 = Ui.horizontal(this);
        row2.setGravity(Gravity.CENTER_VERTICAL);
        row2.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 10));
        row2.addView(Ui.text(this, "高清画质（c1500x.webp）", 14, Ui.TEXT, false),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch sw = new Switch(this);
        sw.setChecked(Prefs.highQuality(this));
        sw.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(android.widget.CompoundButton b, boolean v) {
                Prefs.setHighQuality(MainActivity.this, v);
            }
        });
        row2.addView(sw);
        card.addView(row2);
        card.addView(Ui.divider(this, Ui.DIVIDER));

        // ---- 【v2.7】设备指纹轮换（对齐 Venera auto_clear_device_info）----
        LinearLayout rowDev = Ui.horizontal(this);
        rowDev.setGravity(Gravity.CENTER_VERTICAL);
        rowDev.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 10));
        LinearLayout devLeft = Ui.vertical(this);
        devLeft.addView(Ui.text(this, "每次请求后自动清除设备信息", 14, Ui.TEXT, false));
        TextView devHint = Ui.text(this, "每次请求都换一套设备指纹，降低被关联识别的概率（可能影响登录稳定性）",
                11, Ui.TEXT2, false);
        devHint.setPadding(0, Ui.dp(this, 3), 0, 0);
        devLeft.addView(devHint);
        rowDev.addView(devLeft, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch swDev = new Switch(this);
        swDev.setChecked(Prefs.autoClearDevice(this));
        swDev.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(android.widget.CompoundButton b, boolean v) {
                Prefs.setAutoClearDevice(MainActivity.this, v);
                Toast.makeText(MainActivity.this,
                        v ? "已开启：每次请求后轮换设备指纹" : "已关闭：设备指纹保持固定",
                        Toast.LENGTH_SHORT).show();
            }
        });
        rowDev.addView(swDev);
        card.addView(rowDev);
        card.addView(Ui.divider(this, Ui.DIVIDER));

        // 手动清除设备信息
        LinearLayout rowClear = Ui.horizontal(this);
        rowClear.setGravity(Gravity.CENTER_VERTICAL);
        rowClear.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 10));
        rowClear.addView(Ui.text(this, "清除设备信息", 14, Ui.TEXT, false),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView clearBtn = Ui.text(this, "点击清除", 12.5f, Ui.PRIMARY, true);
        clearBtn.setPadding(Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 6));
        clearBtn.setBackground(Ui.round(Color.parseColor("#EEE9FF"), 10, this));
        clearBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                Prefs.clearDeviceFingerprint(MainActivity.this);
                Toast.makeText(MainActivity.this, "已清除，下次请求会重新生成",
                        Toast.LENGTH_SHORT).show();
            }
        });
        rowClear.addView(clearBtn);
        card.addView(rowClear);

        // ---- 阅读模式（全局）----
        LinearLayout rowMode = Ui.horizontal(this);
        rowMode.setGravity(Gravity.CENTER_VERTICAL);
        rowMode.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 10));
        LinearLayout modeLeft = Ui.vertical(this);
        modeLeft.addView(Ui.text(this, "阅读模式", 14, Ui.TEXT, false));
        TextView modeHint = Ui.text(this, "左右翻页 / 上下滚动，对所有页面生效",
                11, Ui.TEXT2, false);
        modeHint.setPadding(0, Ui.dp(this, 3), 0, 0);
        modeLeft.addView(modeHint);
        rowMode.addView(modeLeft, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // 两个互斥 chip
        final TextView[] modeViews = new TextView[2];
        final int[] modeVals = {Prefs.MODE_PAGER, Prefs.MODE_SCROLL};
        final String[] modeNames = {"左右翻页", "上下滚动"};
        for (int i = 0; i < 2; i++) {
            final int idx = i;
            TextView t = Ui.text(this, modeNames[i], 12.5f, Ui.TEXT2, false);
            t.setGravity(Gravity.CENTER);
            t.setPadding(Ui.dp(this, 12), Ui.dp(this, 7), Ui.dp(this, 12), Ui.dp(this, 7));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.rightMargin = Ui.dp(this, 6);
            t.setLayoutParams(lp);
            t.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    Prefs.setReaderMode(MainActivity.this, modeVals[idx]);
                    for (int k = 0; k < modeViews.length; k++) {
                        boolean on = (k == idx);
                        modeViews[k].setTextColor(on ? Ui.PRIMARY : Ui.TEXT2);
                        modeViews[k].setTypeface(null, on
                                ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
                        modeViews[k].setBackground(on
                                ? Ui.round(Color.parseColor("#EEE9FF"), 16, MainActivity.this)
                                : Ui.round(Color.parseColor("#F2F3F8"), 16, MainActivity.this));
                    }
                    Toast.makeText(MainActivity.this,
                            "已切换为「" + modeNames[idx] + "」模式", Toast.LENGTH_SHORT).show();
                }
            });
            rowMode.addView(t);
            modeViews[i] = t;
        }
        int curMode = Prefs.readerMode(this);
        for (int k = 0; k < modeViews.length; k++) {
            boolean on = (k == curMode);
            modeViews[k].setTextColor(on ? Ui.PRIMARY : Ui.TEXT2);
            modeViews[k].setTypeface(null, on
                    ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
            modeViews[k].setBackground(on
                    ? Ui.round(Color.parseColor("#EEE9FF"), 16, this)
                    : Ui.round(Color.parseColor("#F2F3F8"), 16, this));
        }
        card.addView(rowMode);
        card.addView(Ui.divider(this, Ui.DIVIDER));

        // ---- 并发下载数 ----
        LinearLayout rowConc = Ui.horizontal(this);
        rowConc.setGravity(Gravity.CENTER_VERTICAL);
        rowConc.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 10));
        LinearLayout concLeft = Ui.vertical(this);
        concLeft.addView(Ui.text(this, "并发下载数", 14, Ui.TEXT, false));
        TextView concHint = Ui.text(this, "同时下载的章节数（1-8），越大越快",
                11, Ui.TEXT2, false);
        concHint.setPadding(0, Ui.dp(this, 3), 0, 0);
        concLeft.addView(concHint);
        rowConc.addView(concLeft, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView concVal = Ui.text(this,
                String.valueOf(Prefs.concurrentDownloads(this)), 15, Ui.PRIMARY, true);
        concVal.setGravity(Gravity.CENTER);
        concVal.setPadding(Ui.dp(this, 10), Ui.dp(this, 5), Ui.dp(this, 10), Ui.dp(this, 5));
        concVal.setBackground(Ui.round(Color.parseColor("#EEE9FF"), 14, this));
        LinearLayout.LayoutParams cvp = new LinearLayout.LayoutParams(
                Ui.dp(this, 42), ViewGroup.LayoutParams.WRAP_CONTENT);
        cvp.rightMargin = Ui.dp(this, 6);
        concVal.setLayoutParams(cvp);
        rowConc.addView(concVal);

        TextView concMinus = Ui.text(this, "−", 17, Ui.PRIMARY, true);
        concMinus.setGravity(Gravity.CENTER);
        concMinus.setPadding(Ui.dp(this, 12), Ui.dp(this, 3), Ui.dp(this, 12), Ui.dp(this, 3));
        concMinus.setBackground(Ui.round(Color.parseColor("#F1F2F8"), 14, this));
        concMinus.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                int n = Prefs.concurrentDownloads(MainActivity.this) - 1;
                n = Math.max(1, n);
                Prefs.setConcurrentDownloads(MainActivity.this, n);
                concVal.setText(String.valueOf(n));
            }
        });
        rowConc.addView(concMinus);

        TextView concPlus = Ui.text(this, "+", 17, Ui.PRIMARY, true);
        concPlus.setGravity(Gravity.CENTER);
        concPlus.setPadding(Ui.dp(this, 12), Ui.dp(this, 3), Ui.dp(this, 12), Ui.dp(this, 3));
        concPlus.setBackground(Ui.round(Color.parseColor("#F1F2F8"), 14, this));
        concPlus.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                int n = Prefs.concurrentDownloads(MainActivity.this) + 1;
                n = Math.min(8, n);
                Prefs.setConcurrentDownloads(MainActivity.this, n);
                concVal.setText(String.valueOf(n));
            }
        });
        rowConc.addView(concPlus);
        card.addView(rowConc);
        card.addView(Ui.divider(this, Ui.DIVIDER));

        // ---- 【v1.7】自动重试策略 ----
        LinearLayout rowRetry = Ui.horizontal(this);
        rowRetry.setGravity(Gravity.CENTER_VERTICAL);
        rowRetry.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 10));
        LinearLayout retryLeft = Ui.vertical(this);
        retryLeft.addView(Ui.text(this, "自动重试次数", 14, Ui.TEXT, false));
        TextView retryHint = Ui.text(this, "下载失败后自动重试的上限（0-10），间隔递增",
                11, Ui.TEXT2, false);
        retryHint.setPadding(0, Ui.dp(this, 3), 0, 0);
        retryLeft.addView(retryHint);
        rowRetry.addView(retryLeft, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView retryVal = Ui.text(this,
                String.valueOf(Prefs.maxRetries(this)), 15, Ui.PRIMARY, true);
        retryVal.setGravity(Gravity.CENTER);
        retryVal.setPadding(Ui.dp(this, 10), Ui.dp(this, 5), Ui.dp(this, 10), Ui.dp(this, 5));
        retryVal.setBackground(Ui.round(Color.parseColor("#EEE9FF"), 14, this));
        LinearLayout.LayoutParams rvp = new LinearLayout.LayoutParams(
                Ui.dp(this, 42), ViewGroup.LayoutParams.WRAP_CONTENT);
        rvp.rightMargin = Ui.dp(this, 6);
        retryVal.setLayoutParams(rvp);
        rowRetry.addView(retryVal);

        TextView retryMinus = Ui.text(this, "−", 17, Ui.PRIMARY, true);
        retryMinus.setGravity(Gravity.CENTER);
        retryMinus.setPadding(Ui.dp(this, 12), Ui.dp(this, 3), Ui.dp(this, 12), Ui.dp(this, 3));
        retryMinus.setBackground(Ui.round(Color.parseColor("#F1F2F8"), 14, this));
        retryMinus.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                int n = Math.max(0, Prefs.maxRetries(MainActivity.this) - 1);
                Prefs.setMaxRetries(MainActivity.this, n);
                retryVal.setText(String.valueOf(n));
            }
        });
        rowRetry.addView(retryMinus);

        TextView retryPlus = Ui.text(this, "+", 17, Ui.PRIMARY, true);
        retryPlus.setGravity(Gravity.CENTER);
        retryPlus.setPadding(Ui.dp(this, 12), Ui.dp(this, 3), Ui.dp(this, 12), Ui.dp(this, 3));
        retryPlus.setBackground(Ui.round(Color.parseColor("#F1F2F8"), 14, this));
        retryPlus.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                int n = Math.min(10, Prefs.maxRetries(MainActivity.this) + 1);
                Prefs.setMaxRetries(MainActivity.this, n);
                retryVal.setText(String.valueOf(n));
            }
        });
        rowRetry.addView(retryPlus);
        card.addView(rowRetry);
        card.addView(Ui.divider(this, Ui.DIVIDER));

        // ---- 【v1.7】重试基础间隔 ----
        LinearLayout rowDelay = Ui.horizontal(this);
        rowDelay.setGravity(Gravity.CENTER_VERTICAL);
        rowDelay.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 10));
        LinearLayout delayLeft = Ui.vertical(this);
        delayLeft.addView(Ui.text(this, "重试基础间隔", 14, Ui.TEXT, false));
        TextView delayHint = Ui.text(this, "第 1 次重试等待的秒数，之后按倍数递增",
                11, Ui.TEXT2, false);
        delayHint.setPadding(0, Ui.dp(this, 3), 0, 0);
        delayLeft.addView(delayHint);
        rowDelay.addView(delayLeft, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView delayVal = Ui.text(this,
                String.valueOf(Prefs.retryBaseSeconds(this)) + "s", 15, Ui.PRIMARY, true);
        delayVal.setGravity(Gravity.CENTER);
        delayVal.setPadding(Ui.dp(this, 10), Ui.dp(this, 5), Ui.dp(this, 10), Ui.dp(this, 5));
        delayVal.setBackground(Ui.round(Color.parseColor("#EEE9FF"), 14, this));
        LinearLayout.LayoutParams dvp = new LinearLayout.LayoutParams(
                Ui.dp(this, 52), ViewGroup.LayoutParams.WRAP_CONTENT);
        dvp.rightMargin = Ui.dp(this, 6);
        delayVal.setLayoutParams(dvp);
        rowDelay.addView(delayVal);

        TextView delayMinus = Ui.text(this, "−", 17, Ui.PRIMARY, true);
        delayMinus.setGravity(Gravity.CENTER);
        delayMinus.setPadding(Ui.dp(this, 12), Ui.dp(this, 3), Ui.dp(this, 12), Ui.dp(this, 3));
        delayMinus.setBackground(Ui.round(Color.parseColor("#F1F2F8"), 14, this));
        delayMinus.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                int n = Math.max(1, Prefs.retryBaseSeconds(MainActivity.this) - 1);
                Prefs.setRetryBaseSeconds(MainActivity.this, n);
                delayVal.setText(n + "s");
            }
        });
        rowDelay.addView(delayMinus);

        TextView delayPlus = Ui.text(this, "+", 17, Ui.PRIMARY, true);
        delayPlus.setGravity(Gravity.CENTER);
        delayPlus.setPadding(Ui.dp(this, 12), Ui.dp(this, 3), Ui.dp(this, 12), Ui.dp(this, 3));
        delayPlus.setBackground(Ui.round(Color.parseColor("#F1F2F8"), 14, this));
        delayPlus.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                int n = Math.min(60, Prefs.retryBaseSeconds(MainActivity.this) + 1);
                Prefs.setRetryBaseSeconds(MainActivity.this, n);
                delayVal.setText(n + "s");
            }
        });
        rowDelay.addView(delayPlus);
        card.addView(rowDelay);
        card.addView(Ui.divider(this, Ui.DIVIDER));

        // ---- 【v1.7】请求伪装开关 ----
        LinearLayout rowCam = Ui.horizontal(this);
        rowCam.setGravity(Gravity.CENTER_VERTICAL);
        rowCam.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 10));
        LinearLayout camLeft = Ui.vertical(this);
        camLeft.addView(Ui.text(this, "请求伪装", 14, Ui.TEXT, false));
        TextView camHint = Ui.text(this, "随机化 UA / 请求头 / 请求节奏，降低被风控概率",
                11, Ui.TEXT2, false);
        camHint.setPadding(0, Ui.dp(this, 3), 0, 0);
        camLeft.addView(camHint);
        rowCam.addView(camLeft, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final TextView camSwitch = Ui.text(this,
                Prefs.camouflage(this) ? "开" : "关", 14, Ui.PRIMARY, true);
        camSwitch.setGravity(Gravity.CENTER);
        camSwitch.setPadding(Ui.dp(this, 18), Ui.dp(this, 6), Ui.dp(this, 18), Ui.dp(this, 6));
        camSwitch.setBackground(Ui.round(Color.parseColor("#EEE9FF"), 14, this));
        camSwitch.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                boolean now = !Prefs.camouflage(MainActivity.this);
                Prefs.setCamouflage(MainActivity.this, now);
                Camouflage.setEnabled(now);
                camSwitch.setText(now ? "开" : "关");
            }
        });
        rowCam.addView(camSwitch);
        card.addView(rowCam);
        card.addView(Ui.divider(this, Ui.DIVIDER));

        // ---- 【v1.7】动态地址变换开关 ----
        LinearLayout rowRot = Ui.horizontal(this);
        rowRot.setGravity(Gravity.CENTER_VERTICAL);
        rowRot.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 10));
        LinearLayout rotLeft = Ui.vertical(this);
        rotLeft.addView(Ui.text(this, "动态地址变换", 14, Ui.TEXT, false));
        TextView rotHint = Ui.text(this, "失败域名自动冷却并轮换入口，应对 IP 封禁",
                11, Ui.TEXT2, false);
        rotHint.setPadding(0, Ui.dp(this, 3), 0, 0);
        rotLeft.addView(rotHint);
        rowRot.addView(rotLeft, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final TextView rotSwitch = Ui.text(this,
                Prefs.endpointRotation(this) ? "开" : "关", 14, Ui.PRIMARY, true);
        rotSwitch.setGravity(Gravity.CENTER);
        rotSwitch.setPadding(Ui.dp(this, 18), Ui.dp(this, 6), Ui.dp(this, 18), Ui.dp(this, 6));
        rotSwitch.setBackground(Ui.round(Color.parseColor("#EEE9FF"), 14, this));
        rotSwitch.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                boolean now = !Prefs.endpointRotation(MainActivity.this);
                Prefs.setEndpointRotation(MainActivity.this, now);
                EndpointPool.setEnabled(now);
                rotSwitch.setText(now ? "开" : "关");
            }
        });
        rowRot.addView(rotSwitch);
        card.addView(rowRot);
        card.addView(Ui.divider(this, Ui.DIVIDER));

        LinearLayout row3 = Ui.vertical(this);
        row3.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 12));
        row3.addView(Ui.text(this, "下载目录", 14, Ui.TEXT, false));
        TextView path = Ui.text(this, Downloader.rootDir(this).getAbsolutePath(), 11, Ui.TEXT2, false);
        path.setPadding(0, Ui.dp(this, 4), 0, 0);
        row3.addView(path);
        card.addView(row3);
        page.addView(card);

        page.addView(Ui.space(this, 16));

        Button clearCache = new Button(this);
        clearCache.setText("清空图片缓存");
        clearCache.setAllCaps(false);
        clearCache.setTextSize(14);
        clearCache.setTextColor(Ui.PRIMARY);
        clearCache.setBackgroundResource(R.drawable.btn_ghost);
        page.addView(clearCache, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 46)));
        clearCache.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                new Thread(new Runnable() {
                    public void run() {
                        deleteRec(new File(getCacheDir(), "img"));
                        ui.post(new Runnable() {
                            public void run() {
                                Toast.makeText(MainActivity.this, "缓存已清空", Toast.LENGTH_SHORT).show();
                            }
                        });
                    }
                }).start();
            }
        });

        page.addView(Ui.space(this, 20));
        TextView about = Ui.text(this,
                "拷贝漫画 Android v1.1\n"
                        + "发现（最新/推荐/排行榜）· 搜索 · 下载管理 · 书架封面墙 · 阅读器 · API 测速\n"
                        + "数据仅保存在本机，仅供个人学习研究使用。",
                11, Ui.TEXT2, false);
        about.setLineSpacing(Ui.dp(this, 3), 1f);
        page.addView(about);
        return sv;
    }

    private void showAddApiDialog() {
        LinearLayout box = Ui.vertical(this);
        box.setPadding(Ui.dp(this, 20), Ui.dp(this, 8), Ui.dp(this, 20), 0);

        final EditText nameEt = new EditText(this);
        nameEt.setHint("名称，如 my.api.com");
        nameEt.setTextSize(14);
        nameEt.setSingleLine(true);
        final EditText urlEt = new EditText(this);
        urlEt.setHint("地址，如 https://my.api.com/api/v3");
        urlEt.setTextSize(13);
        urlEt.setSingleLine(true);

        box.addView(Ui.text(this, "名称", 12, Ui.TEXT2, false));
        box.addView(nameEt);
        box.addView(Ui.text(this, "接口地址（含 /api/v3）", 12, Ui.TEXT2, false));
        box.addView(urlEt);

        // 平台类型：Web API（无签名）/ App API（HMAC 签名）
        box.addView(Ui.text(this, "接口类型", 12, Ui.TEXT2, false));
        LinearLayout platRow = Ui.horizontal(this);
        platRow.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 4));
        final TextView[] platViews = new TextView[2];
        final String[] platVals = {"1", "3"};
        final String[] platNames = {"Web API（无签名）", "App API（签名）"};
        for (int i = 0; i < 2; i++) {
            final int idx = i;
            TextView t = Ui.text(this, platNames[i], 12.5f, Ui.TEXT2, false);
            t.setGravity(Gravity.CENTER);
            t.setPadding(Ui.dp(this, 12), Ui.dp(this, 7), Ui.dp(this, 12), Ui.dp(this, 7));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.rightMargin = Ui.dp(this, 8);
            t.setLayoutParams(lp);
            t.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    for (int k = 0; k < platViews.length; k++) {
                        boolean on = k == idx;
                        platViews[k].setTextColor(on ? Ui.PRIMARY : Ui.TEXT2);
                        platViews[k].setBackground(on
                                ? Ui.round(Color.parseColor("#EEE9FF"), 16, MainActivity.this)
                                : Ui.round(Color.parseColor("#F2F3F8"), 16, MainActivity.this));
                    }
                }
            });
            platRow.addView(t);
            platViews[i] = t;
        }
        platViews[0].setTextColor(Ui.PRIMARY);
        platViews[0].setBackground(Ui.round(Color.parseColor("#EEE9FF"), 16, this));
        platViews[1].setTextColor(Ui.TEXT2);
        platViews[1].setBackground(Ui.round(Color.parseColor("#F2F3F8"), 16, this));
        box.addView(platRow);

        new AlertDialog.Builder(this)
                .setTitle("添加自定义 API")
                .setView(box)
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        String n = nameEt.getText().toString().trim();
                        String u = urlEt.getText().toString().trim();
                        if (n.isEmpty() || u.isEmpty()) {
                            Toast.makeText(MainActivity.this, "名称和地址都要填", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        if (!u.startsWith("http")) u = "https://" + u;
                        if (u.endsWith("/")) u = u.substring(0, u.length() - 1);
                        if (!u.contains("/api/v3")) u = u + "/api/v3";
                        String plat = "1";
                        for (int k = 0; k < platViews.length; k++) {
                            if (Ui.PRIMARY == platViews[k].getCurrentTextColor())
                                plat = platVals[k];
                        }
                        Prefs.addCustomHost(MainActivity.this, n, u, plat);
                        Prefs.setHost(MainActivity.this, n, u);
                        pages.set(5, buildSettings());
                        content.removeAllViews();
                        content.addView(pages.get(5));
                        Toast.makeText(MainActivity.this, "已添加并切换：" + n, Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] fs = f.listFiles();
            if (fs != null) for (File c : fs) deleteRec(c);
        }
        f.delete();
    }

    // ---------------- 跳转 ----------------

    private void openDetail(Api.Comic c) {
        Intent i = new Intent(this, ComicDetailActivity.class);
        i.putExtra("name", c.name);
        i.putExtra("pw", c.pathWord);
        i.putExtra("cover", c.cover);
        i.putExtra("author", c.author);
        i.putExtra("status", c.status);
        i.putExtra("brief", c.brief);
        startActivity(i);
    }

    /** 打开本地漫画详情页（章节胶囊 + 进度标记，可直接跳读） */
    private void openLocalDetailPage(final LocalItem it) {
        Intent i = new Intent(MainActivity.this, LocalDetailActivity.class);
        i.putExtra("comic_name", it.comic);
        startActivity(i);
    }

    private void openLocalDetail(final LocalItem it) {
        final String[] chs = it.chapters.toArray(new String[0]);
        String[] labels = new String[chs.length];
        for (int i = 0; i < chs.length; i++) {
            String mark = "";
            if (chs[i].equals(it.lastChapter) && it.lastTotal > 0)
                mark = String.format("  ▶ %d/%d", it.lastPage + 1, it.lastTotal);
            else if (Prefs.chapterFinished(this, it.comic, chs[i])) mark = "  ✓";
            labels[i] = chs[i] + mark;
        }
        new AlertDialog.Builder(this)
                .setTitle(it.comic)
                .setItems(labels, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        Intent i = new Intent(MainActivity.this, ReaderActivity.class);
                        i.putExtra("local_dir", new File(new File(Downloader.rootDir(MainActivity.this),
                                Downloader.safe(it.comic)), Downloader.safe(chs[which])).getAbsolutePath());
                        i.putExtra("comic_name", it.comic);
                        i.putExtra("chapter_name", chs[which]);
                        if (it.coverFile != null) i.putExtra("cover", "file:" + it.coverFile);
                        startActivity(i);
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (curTab == 4) refreshLibTab();
        if (curTab == 3) refreshDownloadPage();
        if (curTab == 2) refreshBrowse();
    }
}
