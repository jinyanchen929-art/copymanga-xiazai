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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
    /** 【v2.3+】R2：作者直达搜索模式（q_type=author），用户手动编辑/点搜索即清除 */
    private boolean searchAuthorMode = false;
    private boolean settingSearchInput = false;
    private String searchHint = "搜索漫画名 / 作者";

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
    // 【v2.3】阅读记录页二级切换：0=在线（默认） 1=本地
    private int histSrcTab = 0;
    private LinearLayout histBar;
    private final List<TextView> histSegViews = new ArrayList<>();
    private TextView histRefresh;
    private ListView onlineHistList;
    private OnlineHistAdapter onlineHistAdapter;
    private TextView onlineHistEmpty;
    private final List<ReadHistoryStore.OnlineReadItem> onlineHistItems = new ArrayList<>();
    // 【v2.0】更新检测：状态条 + 勾选更新集合
    private TextView updateStatus;
    private final java.util.Set<String> updateSelected = new java.util.HashSet<String>();
    private volatile boolean updateChecking = false;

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
        // 【v2.9】修正 v2.8 引入的默认线路问题（"拷贝漫画·海外/国内"数据残缺 → 图片全白）
        Prefs.migrateOnce(this);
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
        // 【v2.8】静默检查源配置更新（index.json → copy_manga.js）
        new Thread(new Runnable() {
            public void run() {
                SourceUpdater.Result r =
                        SourceUpdater.checkAndUpdate(getApplicationContext(), false);
                if (r.updated) {
                    android.util.Log.i("CopyManga", "source auto-updated to v" + r.remoteVersion);
                }
            }
        }, "src-check").start();
        buildRoot();
        // 【v2.3+】R1/R2：冷启动消费详情页跳转 Intent，无跳转则默认发现页
        if (!consumeIntent(getIntent())) switchTab(0);
        // 【v1.8】通知权限（Android 13+）——下载完成通知需要；拒绝也不影响下载
        requestNotificationPermissionIfNeeded();
        // 【v1.9】冷启动恢复未完成下载队列（只恢复记录，不自动启动前台服务——
        //   Android 12+ 禁止后台启动前台服务；由用户在下载页点"继续"触发续传）
        Downloader.restoreQueue(this);
        // 【v1.8】已登录：启动时后台拉取服务端收藏，合并进书架
        if (Prefs.loggedIn(this)) {
            new SyncApi(getApplicationContext()).fetchCollectComics(null);
            // 【v2.3】已登录：启动时后台拉取账号云端阅读记录
            new HistorySyncApi(getApplicationContext()).fetchBrowseComics(null);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        consumeIntent(intent);
    }

    /** 【v2.3+】R1/R2：消费详情页跨页 Intent，返回 true 表示已处理 */
    private boolean consumeIntent(Intent intent) {
        if (intent == null) return false;
        int tab = intent.getIntExtra("open_tab", -1);
        if (tab == 2) {
            String pw = intent.getStringExtra("browse_theme_pw");
            String name = intent.getStringExtra("browse_theme_name");
            if (pw != null && !pw.isEmpty()) {
                pendingBrowseThemePathWord = pw;
                pendingBrowseThemeName = name == null ? "" : name;
                browseThemePathOverride = pw;
                browseSource = 0;
                browseOrder = 0;
                browseTop = 0;
                browseTheme = -1;
                boolean fresh = (pages.size() <= 2 || pages.get(2) == null);
                switchTab(2);
                if (browseTitle != null && !pendingBrowseThemeName.isEmpty()) {
                    browseTitle.setText(pendingBrowseThemeName);
                }
                if (!fresh) {
                    // switchTab 在 curTab 已为 2 时早退，这里显式确保按 override 刷新
                    loadBrowse(true);
                    // 栈内复用时题材 chip 可能已加载，需在现有列表上匹配/合成 pending theme
                    if (browseThemes.size() > 1) applyPendingBrowseTheme();
                    else loadBrowseThemes();
                }
                return true;
            }
        } else if (tab == 1) {
            String author = intent.getStringExtra("search_author");
            if (author != null && !author.isEmpty()) {
                ensurePage(1);
                switchTab(1);
                settingSearchInput = true;
                searchInput.setText(author);
                settingSearchInput = false;
                searchAuthorMode = true;
                searchHint = "作者：" + author;
                searchInput.setHint(searchHint);
                doSearch(true);
                return true;
            }
        }
        return false;
    }

    /** 【v1.8】Android 13+ 动态申请 POST_NOTIFICATIONS；拒绝则仅无通知，下载照常 */
    private void requestNotificationPermissionIfNeeded() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                if (checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(
                            new String[]{"android.permission.POST_NOTIFICATIONS"}, 101);
                }
            }
        } catch (Throwable ignored) {
        }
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
        searchInput.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                // 手动编辑搜索框即退出作者搜索模式
                if (!settingSearchInput) clearAuthorSearchMode();
            }
            public void afterTextChanged(android.text.Editable e) { }
        });
        searchInput.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            public boolean onEditorAction(TextView v, int actionId, android.view.KeyEvent e) {
                clearAuthorSearchMode();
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
            public void onClick(View v) {
                clearAuthorSearchMode();
                doSearch(true);
            }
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

    /** 【v2.3+】R2：退出作者直达模式，恢复普通搜索 */
    private void clearAuthorSearchMode() {
        searchAuthorMode = false;
        searchHint = "搜索漫画名 / 作者";
        if (searchInput != null) searchInput.setHint(searchHint);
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
        final boolean authorMode = searchAuthorMode;
        net.execute(new Runnable() {
            public void run() {
                try {
                    Api api = Prefs.getApi(MainActivity.this);
                    final List<Api.Comic> list = authorMode
                            ? api.searchByAuthor(searchWord, off) : api.search(searchWord, off);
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
        // 【v2.0】开始全部下载：一次性启动所有排队/暂停任务
        TextView startAll = Ui.text(this, "▶ 开始全部", 12.5f, Color.WHITE, true);
        startAll.setPadding(Ui.dp(this, 10), Ui.dp(this, 6), Ui.dp(this, 10), Ui.dp(this, 6));
        startAll.setBackground(Ui.round(Ui.PRIMARY, 16, this));
        LinearLayout.LayoutParams saLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        saLp.rightMargin = Ui.dp(this, 6);
        startAll.setLayoutParams(saLp);
        startAll.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                Downloader d = Downloader.get(MainActivity.this);
                if (d.queue.isEmpty()) {
                    Toast.makeText(MainActivity.this, "队列为空，请先添加下载任务",
                            Toast.LENGTH_SHORT).show();
                    return;
                }
                d.resumeAll();   // 清暂停 + 拉起前台服务 + pump
                Toast.makeText(MainActivity.this, "已开始全部下载（后台保活已启动）",
                        Toast.LENGTH_SHORT).show();
                refreshDownloadPage();
            }
        });
        head.addView(startAll);
        // 【v1.9】批量暂停/继续（冷启动恢复的任务可一键续传并拉起前台服务保活）
        final TextView pauseAll = Ui.text(this, "全部暂停", 12.5f, Ui.PRIMARY, true);
        pauseAll.setPadding(Ui.dp(this, 10), Ui.dp(this, 6), Ui.dp(this, 10), Ui.dp(this, 6));
        pauseAll.setBackground(Ui.round(Color.parseColor("#EEE9FF"), 16, this));
        pauseAll.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                Downloader d = Downloader.get(MainActivity.this);
                boolean anyActive = false;
                for (Downloader.Task t : d.queue) {
                    if (!t.paused && !"已完成".equals(t.state) && !"无内容".equals(t.state)
                            && !"出错".equals(t.state) && !"重试耗尽".equals(t.state)) {
                        anyActive = true;
                        break;
                    }
                }
                if (anyActive) {
                    d.pauseAll();
                    Toast.makeText(MainActivity.this, "已暂停全部任务", Toast.LENGTH_SHORT).show();
                } else {
                    d.resumeAll();
                    Toast.makeText(MainActivity.this, "已恢复全部任务（后台保活已启动）",
                            Toast.LENGTH_SHORT).show();
                }
                refreshDownloadPage();
            }
        });
        head.addView(pauseAll);
        TextView clear = Ui.text(this, "清空", 12.5f, Ui.PRIMARY, true);
        clear.setPadding(Ui.dp(this, 10), Ui.dp(this, 6), Ui.dp(this, 10), Ui.dp(this, 6));
        clear.setBackground(Ui.round(Color.parseColor("#EEE9FF"), 16, this));
        clear.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                final Downloader d = Downloader.get(MainActivity.this);
                if (d.queue.isEmpty()) {
                    Toast.makeText(MainActivity.this, "队列已经是空的", Toast.LENGTH_SHORT).show();
                    return;
                }
                // 【v2.3】清空选项：仅已完成 / 全部队列（二次确认）
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("清空下载队列")
                        .setItems(new String[]{"仅清除已完成任务", "清空全部队列（含下载中）"},
                                new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface dg, int w) {
                                if (w == 0) {
                                    List<Downloader.Task> rm = new ArrayList<>();
                                    for (Downloader.Task t : d.queue) {
                                        if ("已完成".equals(t.state)) rm.add(t);
                                    }
                                    d.queue.removeAll(rm);
                                    Toast.makeText(MainActivity.this,
                                            "已清除 " + rm.size() + " 个已完成任务",
                                            Toast.LENGTH_SHORT).show();
                                } else {
                                    int n = d.clearQueue();   // 含中止运行中任务 + 清持久化
                                    Toast.makeText(MainActivity.this,
                                            "已清空全部队列（" + n + " 个任务）\n已下载的文件未删除",
                                            Toast.LENGTH_LONG).show();
                                }
                                refreshDownloadPage();
                            }
                        })
                        .setNegativeButton("取消", null).show();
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
            if (d.queue.isEmpty()) {
                dlSummary.setText("暂无任务");
            } else {
                // 【v2.0】显示当前正在下载的章节名，让用户知道任务在做什么
                String active = "";
                for (Downloader.Task t : d.queue) {
                    if (!t.paused && ("下载中".equals(t.state)
                            || t.state.startsWith("下载中") || "获取中".equals(t.state))) {
                        active = "\n正在下载：" + t.comicName + " · " + t.chapterName;
                        break;
                    }
                }
                dlSummary.setText(String.format(
                        "共 %d 章 · 进行中 %d · 已完成 %d · 失败 %d · 总体 %d%%%s",
                        d.queue.size(), running, done, failed, overall, active));
            }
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
                // 【v1.9】操作按钮：暂停/恢复 / 重试 / 删除
                TextView pauseBtn = Ui.text(MainActivity.this, "⏸ 暂停", 12, Ui.PRIMARY, true);
                pauseBtn.setTag("pause");
                pauseBtn.setPadding(Ui.dp(MainActivity.this, 8), Ui.dp(MainActivity.this, 3),
                        Ui.dp(MainActivity.this, 8), Ui.dp(MainActivity.this, 3));
                TextView retryBtn = Ui.text(MainActivity.this, "⟳ 重试", 12, Ui.PRIMARY, true);
                retryBtn.setTag("retry");
                retryBtn.setPadding(Ui.dp(MainActivity.this, 8), Ui.dp(MainActivity.this, 3),
                        Ui.dp(MainActivity.this, 8), Ui.dp(MainActivity.this, 3));
                TextView delBtn = Ui.text(MainActivity.this, "删除", 12, Ui.WARNING, true);
                delBtn.setTag("del");
                delBtn.setPadding(Ui.dp(MainActivity.this, 8), Ui.dp(MainActivity.this, 3),
                        Ui.dp(MainActivity.this, 8), Ui.dp(MainActivity.this, 3));
                line1.addView(pauseBtn);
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
            // 【v1.9】暂停按钮：运行中/等待中显示"暂停"，已暂停显示"恢复"；终态隐藏
            TextView pauseBtn = (TextView) cv.findViewWithTag("pause");
            boolean terminal = "已完成".equals(t.state) || "无内容".equals(t.state)
                    || "出错".equals(t.state) || "重试耗尽".equals(t.state);
            pauseBtn.setVisibility(terminal ? View.GONE : View.VISIBLE);
            pauseBtn.setText(t.paused ? "▶ 恢复" : "⏸ 暂停");
            pauseBtn.setTag(R.id.tag_dl_pos, pos);
            if (!(pauseBtn.getTag(R.id.tag_dl_action) instanceof String)) {
                pauseBtn.setTag(R.id.tag_dl_action, "pause");
                pauseBtn.setOnClickListener(dlRowAction);
            }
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
            } else if ("pause".equals(act)) {
                // 【v1.9】暂停/恢复切换：运行中的任务在当前图片下载完后停下，已下载部分保留
                if (t.paused) {
                    d.resumeTask(t);
                    Toast.makeText(MainActivity.this, "已恢复下载", Toast.LENGTH_SHORT).show();
                } else {
                    d.pauseTask(t);
                    Toast.makeText(MainActivity.this, "已暂停（已下载部分保留，可续传）",
                            Toast.LENGTH_SHORT).show();
                }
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
    private TextView browseTitle;
    /** 【v2.3+】R1：pending theme + path_word 覆盖串，解决 chip 异步加载竞态与 Q3 */
    private String pendingBrowseThemePathWord = "";
    private String pendingBrowseThemeName = "";
    private String browseThemePathOverride = "";

    private View buildBrowse() {
        LinearLayout page = Ui.vertical(this);

        LinearLayout head = Ui.horizontal(this);
        head.setBackgroundColor(Ui.CARD);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 12));
        browseTitle = Ui.text(this, "分类浏览", 17, Ui.TEXT, true);
        browseTitle.setMaxLines(1);
        head.addView(browseTitle,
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
                    // 切数据源清 override / pending，恢复标题
                    browseThemePathOverride = "";
                    pendingBrowseThemePathWord = "";
                    pendingBrowseThemeName = "";
                    if (browseTitle != null) browseTitle.setText("分类浏览");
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
                                    browseThemePathOverride = "";
                                    pendingBrowseThemePathWord = "";
                                    pendingBrowseThemeName = "";
                                    if (browseTitle != null) {
                                        browseTitle.setText(idx == 0 ? "分类浏览"
                                                : browseThemes.get(idx)[0]);
                                    }
                                    styleBrowseChips();
                                    browseOffset = 0;
                                    loadBrowse(true);
                                }
                            });
                            browseThemeRow.addView(t);
                        }
                        applyPendingBrowseTheme();
                        styleBrowseChips();
                    }
                });
            }
        });
    }

    /** 【v2.3+】按 path_word 匹配 pending theme 并选中；未匹配则合成 chip（PRD Q3） */
    private void applyPendingBrowseTheme() {
        if (pendingBrowseThemePathWord.isEmpty()) return;
        int match = -1;
        for (int i = 1; i < browseThemes.size(); i++) {
            if (pendingBrowseThemePathWord.equals(browseThemes.get(i)[1])) {
                match = i;
                break;
            }
        }
        if (match >= 0) {
            browseTheme = match;
        } else {
            String label = pendingBrowseThemeName.isEmpty()
                    ? pendingBrowseThemePathWord : pendingBrowseThemeName;
            browseThemes.add(new String[]{label, pendingBrowseThemePathWord});
            final int idx = browseThemes.size() - 1;
            browseTheme = idx;
            if (browseThemeRow != null) {
                TextView t = Ui.text(this, label, 12.5f, Ui.TEXT2, false);
                t.setGravity(Gravity.CENTER);
                t.setPadding(Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 6));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.rightMargin = Ui.dp(this, 8);
                t.setLayoutParams(lp);
                t.setOnClickListener(new View.OnClickListener() {
                    public void onClick(View v) {
                        browseTheme = idx;
                        browseThemePathOverride = "";
                        pendingBrowseThemePathWord = "";
                        pendingBrowseThemeName = "";
                        if (browseTitle != null) browseTitle.setText(browseThemes.get(idx)[0]);
                        styleBrowseChips();
                        browseOffset = 0;
                        loadBrowse(true);
                    }
                });
                browseThemeRow.addView(t);
            }
        }
        if (browseTitle != null && !pendingBrowseThemeName.isEmpty()) {
            browseTitle.setText(pendingBrowseThemeName);
        }
        pendingBrowseThemePathWord = "";
        pendingBrowseThemeName = "";
        browseThemePathOverride = "";
        styleBrowseChips();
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
        final String theme = !browseThemePathOverride.isEmpty() ? browseThemePathOverride
                : ((browseTheme >= 0 && browseTheme < browseThemes.size())
                        ? browseThemes.get(browseTheme)[1] : "");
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
                        browseFoot.setText(fl.isEmpty()
                                ? (off == 0 ? "没有找到相关漫画" : "没有更多了") : "");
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
        // 【v2.0】更新检测 + 一键全部更新
        TextView checkUpdate = Ui.text(this, "检测更新", 12.5f, Ui.PRIMARY, true);
        checkUpdate.setPadding(Ui.dp(this, 10), Ui.dp(this, 6), Ui.dp(this, 10), Ui.dp(this, 6));
        checkUpdate.setBackground(Ui.round(Color.parseColor("#EEE9FF"), 16, this));
        checkUpdate.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { startUpdateCheck(); }
        });
        head.addView(checkUpdate);
        TextView updateAll = Ui.text(this, "全部更新", 12.5f, Color.WHITE, true);
        updateAll.setPadding(Ui.dp(this, 10), Ui.dp(this, 6), Ui.dp(this, 10), Ui.dp(this, 6));
        updateAll.setBackground(Ui.round(Ui.PRIMARY, 16, this));
        LinearLayout.LayoutParams uaLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        uaLp.leftMargin = Ui.dp(this, 6);
        updateAll.setLayoutParams(uaLp);
        updateAll.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { updateAllComics(); }
        });
        head.addView(updateAll);
        TextView refresh = Ui.text(this, "⟳", 15, Ui.TEXT2, true);
        refresh.setPadding(Ui.dp(this, 10), Ui.dp(this, 6), Ui.dp(this, 4), Ui.dp(this, 6));
        refresh.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { refreshLibTab(); }
        });
        head.addView(refresh);
        page.addView(head);

        // 【v2.0】更新进度/状态提示条
        updateStatus = Ui.text(this, "", 11.5f, Ui.TEXT2, false);
        updateStatus.setBackgroundColor(Ui.CARD);
        updateStatus.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));
        page.addView(updateStatus);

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

        // 【v2.3】阅读记录二级切换：在线 / 本地 + 刷新（登录入口）按钮，仅 libTab=2 显示
        histBar = Ui.horizontal(this);
        histBar.setBackgroundColor(Ui.CARD);
        histBar.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 12), Ui.dp(this, 8));
        histSegViews.clear();
        String[] histNames = {"在线", "本地"};
        for (int i = 0; i < histNames.length; i++) {
            final int hs = i;
            TextView t = Ui.text(this, histNames[i], 12.5f, Ui.TEXT2, false);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 6));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.leftMargin = Ui.dp(this, 3);
            lp.rightMargin = Ui.dp(this, 3);
            t.setLayoutParams(lp);
            t.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { selectHistSrcTab(hs); }
            });
            histBar.addView(t);
            histSegViews.add(t);
        }
        histRefresh = Ui.text(this, "⟳ 刷新", 12.5f, Ui.PRIMARY, true);
        histRefresh.setPadding(Ui.dp(this, 10), Ui.dp(this, 6), Ui.dp(this, 4), Ui.dp(this, 6));
        histRefresh.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (Prefs.loggedIn(MainActivity.this)) refreshOnlineHistory(true);
                else showLoginDialog();
            }
        });
        histBar.addView(histRefresh);
        if (!histSegViews.isEmpty()) {
            TextView on = histSegViews.get(histSrcTab);
            on.setTextColor(Ui.PRIMARY);
            on.setTypeface(null, android.graphics.Typeface.BOLD);
            on.setBackground(Ui.round(Color.parseColor("#EEE9FF"), 14, this));
        }
        histBar.setVisibility(View.GONE);
        page.addView(histBar);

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

        // ---- 阅读记录：在线（账号云端） ----
        onlineHistAdapter = new OnlineHistAdapter();
        onlineHistList = new ListView(this);
        onlineHistList.setDivider(null);
        onlineHistList.setDividerHeight(Ui.dp(this, 1));
        onlineHistEmpty = Ui.text(this, "登录后查看账号阅读记录", 13, Ui.TEXT2, false);
        onlineHistEmpty.setGravity(Gravity.CENTER);
        onlineHistEmpty.setPadding(0, Ui.dp(this, 40), 0, 0);
        onlineHistList.addFooterView(onlineHistEmpty, null, false);
        onlineHistList.setAdapter(onlineHistAdapter);
        onlineHistList.setBackgroundColor(Ui.BG);
        onlineHistList.setVisibility(View.GONE);
        box.addView(onlineHistList, new FrameLayout.LayoutParams(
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
        if (histBar != null) histBar.setVisibility(idx == 2 ? View.VISIBLE : View.GONE);
        if (libList != null) libList.setVisibility(idx == 0 ? View.VISIBLE : View.GONE);
        if (favList != null) favList.setVisibility(idx == 1 ? View.VISIBLE : View.GONE);
        refreshLibTab();
    }

    private void refreshLibTab() {
        if (libTab == 0) loadLibrary();
        else if (libTab == 1) loadFavs();
        else refreshHistoryTab();
    }

    /** 【v2.3】阅读记录二级切换：0=在线（默认），1=本地 */
    private void selectHistSrcTab(int s) {
        histSrcTab = s;
        for (int i = 0; i < histSegViews.size(); i++) {
            boolean on = i == s;
            TextView t = histSegViews.get(i);
            t.setTextColor(on ? Ui.PRIMARY : Ui.TEXT2);
            t.setTypeface(null, on ? android.graphics.Typeface.BOLD
                    : android.graphics.Typeface.NORMAL);
            t.setBackground(on ? Ui.round(Color.parseColor("#EEE9FF"), 14, this) : null);
        }
        refreshHistoryTab();
    }

    /** 【v2.3】阅读记录页按二级来源分流，未登录点在线仅显示引导零网络请求 */
    private void refreshHistoryTab() {
        if (histBar != null) histBar.setVisibility(View.VISIBLE);
        if (histSrcTab == 0) {
            if (onlineHistList != null) onlineHistList.setVisibility(View.VISIBLE);
            if (histList != null) histList.setVisibility(View.GONE);
            histRefresh.setText(Prefs.loggedIn(this) ? "⟳ 刷新" : "登录");
            onlineHistEmpty.setOnClickListener(Prefs.loggedIn(this) ? null
                    : new View.OnClickListener() {
                        public void onClick(View v) { showLoginDialog(); }
                    });
            if (!Prefs.loggedIn(this)) {
                onlineHistItems.clear();
                onlineHistAdapter.notifyDataSetChanged();
                onlineHistEmpty.setText("登录后查看账号阅读记录\n点击下方按钮登录账号");
                return;
            }
            // 先渲染按账号隔离的缓存，秒开后再静默刷新
            onlineHistItems.clear();
            onlineHistItems.addAll(ReadHistoryStore.load(this, Prefs.userName(this)));
            onlineHistAdapter.notifyDataSetChanged();
            onlineHistEmpty.setText(onlineHistItems.isEmpty()
                    ? "暂无在线阅读记录\n登录后在线阅读的漫画会自动同步" : "");
            refreshOnlineHistory(false);
        } else {
            if (onlineHistList != null) onlineHistList.setVisibility(View.GONE);
            if (histList != null) histList.setVisibility(View.VISIBLE);
            loadHistory();
        }
    }

    /** 【v2.3】拉取账号云端阅读记录；force=true 绕过 30s 节流（手动刷新 / 登录成功） */
    private void refreshOnlineHistory(boolean force) {
        if (!Prefs.loggedIn(this)) return;
        new HistorySyncApi(getApplicationContext()).fetchBrowseComics(
                new HistorySyncApi.Callback<List<ReadHistoryStore.OnlineReadItem>>() {
            public void onSuccess(List<ReadHistoryStore.OnlineReadItem> data) {
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (curTab != 4 || libTab != 2 || histSrcTab != 0) return;
                        onlineHistItems.clear();
                        if (data != null) onlineHistItems.addAll(data);
                        onlineHistAdapter.notifyDataSetChanged();
                        onlineHistEmpty.setText(onlineHistItems.isEmpty()
                                ? "暂无在线阅读记录\n登录后在线阅读的漫画会自动同步" : "");
                    }
                });
            }
            public void onFailure(String msg) {
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (curTab != 4 || libTab != 2 || histSrcTab != 0) return;
                        if (msg != null && (msg.contains("401") || msg.contains("登录已失效"))) {
                            Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show();
                            onlineHistItems.clear();
                            onlineHistAdapter.notifyDataSetChanged();
                            onlineHistEmpty.setText("登录后查看账号阅读记录\n点击下方按钮登录账号");
                        }
                        // 其它失败：保留缓存，静默降级
                    }
                });
            }
        }, force);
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
                    // 【v2.0】长按卡片 → 选择性更新单本漫画
                    card.setOnLongClickListener(new View.OnLongClickListener() {
                        public boolean onLongClick(View v) {
                            new AlertDialog.Builder(MainActivity.this)
                                    .setTitle(it.comic)
                                    .setItems(new String[]{"更新此漫画", "打开详情"},
                                            new DialogInterface.OnClickListener() {
                                        public void onClick(DialogInterface d, int w) {
                                            if (w == 0) updateOneComic(it);
                                            else openLocalDetailPage(it);
                                        }
                                    })
                                    .setNegativeButton("取消", null).show();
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

        private void bindCard(View card, LocalItem it) {
            ImageView cover = (ImageView) card.findViewWithTag("c");
            TextView name = (TextView) card.findViewWithTag("n");
            TextView sub = (TextView) card.findViewWithTag("s");
            if (cover == null || name == null || sub == null) return;
            name.setText(it.comic);
            // 【v2.0】更新角标：缓存检测到未下载章节时显示醒目提示
            UpdateChecker.Result ur = UpdateChecker.loadResult(MainActivity.this, it.comic);
            String upd = (ur != null && ur.hasUpdate()) ? "🆕 " + ur.pending + " 章更新" : null;
            if (it.lastChapter != null && !it.lastChapter.isEmpty()) {
                sub.setText(String.format("继续：%s %d/%d", it.lastChapter,
                        it.lastPage + 1, Math.max(it.lastTotal, it.lastPage + 1))
                        + (upd != null ? "  · " + upd : ""));
                sub.setTextColor(upd != null ? Color.parseColor("#E65100") : Ui.PRIMARY);
            } else {
                sub.setText(it.chapters.size() + " 章 · " + it.imageCount + " 张"
                        + (upd != null ? "  · " + upd : ""));
                sub.setTextColor(upd != null ? Color.parseColor("#E65100") : Ui.TEXT2);
            }
            cover.setImageDrawable(null);
            if (it.coverFile != null) ImgLoader.load("file:" + it.coverFile, cover);
        }
    }

    // ---------------- 收藏（本地） ----------------

    private void loadFavs() {
        favItems.clear();
        boolean logged = Prefs.loggedIn(this);
        List<Api.Comic> local = LocalStore.favs(this);
        if (logged) {
            // 【v1.8】登录态：在线 ∪ 本地，按 pathWord 去重，带来源角标
            String acct = Prefs.userName(this);
            List<OnlineFavStore.OnlineFav> online = OnlineFavStore.load(this, acct);
            List<OnlineFavStore.FavItem> merged =
                    OnlineFavStore.merge(this, local, online, true);
            favItems.addAll(merged);
        } else {
            // 未登录：纯本地，行为与旧版一致（零网络）
            favItems.addAll(local);
        }
        favAdapter.notifyDataSetChanged();
        favEmpty.setText(favItems.isEmpty()
                ? (logged ? "还没有收藏\n可在详情页收藏，登录账号的收藏会自动同步"
                          : "还没有收藏\n在漫画详情页点右上角 ☆ 收藏") : "");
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
                                            // 先删本地（即时反馈），登录态再异步同步服务端
                                            LocalStore.removeFav(MainActivity.this, cm.pathWord);
                                            if (Prefs.loggedIn(MainActivity.this)) {
                                                String acct = Prefs.userName(MainActivity.this);
                                                OnlineFavStore.removeOnline(MainActivity.this, acct, cm.pathWord);
                                                new SyncApi(getApplicationContext()).collect(
                                                        cm.pathWord, false,
                                                        new SyncApi.Callback<Boolean>() {
                                                    public void onSuccess(Boolean r) { }
                                                    public void onFailure(String e) {
                                                        runOnUiThread(new Runnable() {
                                                            public void run() {
                                                                Toast.makeText(MainActivity.this,
                                                                        "服务端同步失败，本地已取消",
                                                                        Toast.LENGTH_SHORT).show();
                                                            }
                                                        });
                                                    }
                                                });
                                            }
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
            // 【v2.3+】R3：在线来源卡片「最新：{章节}」，空则隐藏
            TextView latest = Ui.text(MainActivity.this, "", 11, Ui.TEXT2, false);
            latest.setPadding(0, Ui.dp(MainActivity.this, 2), 0, 0);
            latest.setMaxLines(1);
            latest.setEllipsize(android.text.TextUtils.TruncateAt.END);
            latest.setTag("l");
            card.addView(cover);
            card.addView(name);
            card.addView(sub);
            card.addView(latest);
            return card;
        }

        private void bind(View card, Api.Comic cm) {
            ImageView cover = (ImageView) card.findViewWithTag("c");
            TextView name = (TextView) card.findViewWithTag("n");
            TextView sub = (TextView) card.findViewWithTag("s");
            TextView latest = (TextView) card.findViewWithTag("l");
            if (cover == null || name == null || sub == null || latest == null) return;
            // 【v2.3+】R3：仅在线来源（online/both）显示最新章节，本地来源/空值隐藏
            String latestCh = "";
            if (cm instanceof OnlineFavStore.FavItem
                    && !OnlineFavStore.SRC_LOCAL.equals(((OnlineFavStore.FavItem) cm).source)) {
                latestCh = ((OnlineFavStore.FavItem) cm).latestChapterName;
            }
            if (latestCh == null || latestCh.isEmpty()) {
                latest.setVisibility(View.GONE);
            } else {
                latest.setVisibility(View.VISIBLE);
                latest.setText("最新：" + latestCh);
            }
            name.setText(cm.name);
            String author = cm.author == null || cm.author.isEmpty() ? "佚名" : cm.author;
            // 【v1.8】登录态收藏项显示来源角标：已同步 / 云端 / 仅本地
            if (cm instanceof OnlineFavStore.FavItem) {
                String badge = OnlineFavStore.badge(((OnlineFavStore.FavItem) cm).source);
                if (badge != null && !badge.isEmpty()) {
                    sub.setText(author + "  · " + badge);
                    sub.setTextColor(Ui.PRIMARY);
                    cover.setImageDrawable(null);
                    ImgLoader.load(cm.cover, cover);
                    return;
                }
            }
            sub.setText(author);
            sub.setTextColor(Ui.TEXT2);
            cover.setImageDrawable(null);
            ImgLoader.load(cm.cover, cover);
        }
    }

    // ---------------- 阅读记录（本地 source=local） ----------------

    private void loadHistory() {
        histItems.clear();
        // 【v2.3】本地 tab 仅展示 source=local；source=online 走云端 tab，二者不重复
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (LocalStore.Hist h : LocalStore.history(this)) {
            if (!Prefs.SRC_LOCAL.equals(h.source)) continue;
            String key = h.comic + "|" + h.source;
            if (seen.add(key)) histItems.add(h);
        }
        histAdapter.notifyDataSetChanged();
        histEmpty.setText(histItems.isEmpty()
                ? "还没有本地阅读记录\n打开已下载漫画后会自动记录" : "");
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
            // 【v1.8】来源角标：在线 / 本地
            String srcTag = "local".equals(h.source) ? "  · 本地" : "  · 在线";
            ((TextView) cv.findViewWithTag("h")).setText(h.chapter + srcTag);
            TextView prog = cv.findViewWithTag("p");
            prog.setText(h.total > 0 ? String.format("%d/%d 页", h.page + 1, h.total) : "—");
            ((TextView) cv.findViewWithTag("t")).setText(h.time);
            cv.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    // 【v1.8】按来源决定续读方式：本地→打开本地目录；在线→进详情页续读
                    boolean isLocal = "local".equals(h.source)
                            || (h.pathWord == null || h.pathWord.isEmpty());
                    if (isLocal) {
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
                                    LocalStore.removeHistory(MainActivity.this, h.comic,
                                            h.chapter, h.source);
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

    /** 【v2.3】云端阅读记录适配器（封面 + 漫画名 + 最近阅读章节），点击按 pathWord 进详情页定位章节 */
    class OnlineHistAdapter extends BaseAdapter {
        public int getCount() { return onlineHistItems.size(); }
        public Object getItem(int i) { return onlineHistItems.get(i); }
        public long getItemId(int i) { return i; }

        public View getView(int pos, View cv, ViewGroup parent) {
            LinearLayout row = Ui.horizontal(MainActivity.this);
            row.setPadding(Ui.dp(MainActivity.this, 14), Ui.dp(MainActivity.this, 10),
                    Ui.dp(MainActivity.this, 14), Ui.dp(MainActivity.this, 10));
            row.setBackgroundColor(Ui.CARD);
            row.setGravity(Gravity.CENTER_VERTICAL);
            ImageView cover = new ImageView(MainActivity.this);
            cover.setLayoutParams(new LinearLayout.LayoutParams(Ui.dp(MainActivity.this, 46),
                    Ui.dp(MainActivity.this, 62)));
            cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
            cover.setBackgroundResource(R.drawable.cover_bg);
            row.addView(cover);

            LinearLayout info = Ui.vertical(MainActivity.this);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            ilp.leftMargin = Ui.dp(MainActivity.this, 12);
            info.setLayoutParams(ilp);
            TextView name = Ui.text(MainActivity.this, "", 14, Ui.TEXT, true);
            name.setMaxLines(1);
            TextView ch = Ui.text(MainActivity.this, "", 12, Ui.TEXT2, false);
            ch.setPadding(0, Ui.dp(MainActivity.this, 5), 0, 0);
            ch.setMaxLines(1);
            // 【v2.3+】R3：紧跟「最近阅读」下方显示「最新章节」，淡色单行省略，空则 GONE
            TextView latest = Ui.text(MainActivity.this, "", 11, Ui.TEXT2, false);
            latest.setPadding(0, Ui.dp(MainActivity.this, 2), 0, 0);
            latest.setMaxLines(1);
            latest.setEllipsize(android.text.TextUtils.TruncateAt.END);
            info.addView(name);
            info.addView(ch);
            info.addView(latest);
            row.addView(info);

            TextView tag = Ui.text(MainActivity.this, "云端", 11, Ui.PRIMARY, true);
            tag.setPadding(Ui.dp(MainActivity.this, 8), 0, 0, 0);
            row.addView(tag);

            final ReadHistoryStore.OnlineReadItem item = onlineHistItems.get(pos);
            ImgLoader.load(item.cover, cover);
            name.setText(item.name);
            String last = (item.lastChapterName == null || item.lastChapterName.isEmpty())
                    ? "未知章节" : item.lastChapterName;
            ch.setText("最近阅读：" + last);
            if (item.comicLastChapterName == null || item.comicLastChapterName.isEmpty()) {
                latest.setVisibility(View.GONE);
            } else {
                latest.setVisibility(View.VISIBLE);
                latest.setText("最新章节：" + item.comicLastChapterName);
            }
            row.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { openOnlineItem(item); }
            });
            return row;
        }

        private void openOnlineItem(ReadHistoryStore.OnlineReadItem item) {
            Api.Comic cm = new Api.Comic();
            cm.name = item.name;
            cm.pathWord = item.pathWord;
            cm.cover = item.cover;
            cm.author = item.author;
            cm.status = item.status;
            openOnlineDetail(cm, item.lastChapterId, item.lastChapterName);
        }
    }

    /**
     * 【v2.0】检测书架漫画的章节更新（后台线程）。
     * 对每本有 pathWord 的漫画拉取服务端章节，与本地已下载章节对比，
     * 结果缓存到 Prefs 并在书架显示角标/状态条。
     */
    private void startUpdateCheck() {
        if (updateChecking) {
            Toast.makeText(this, "正在检测中，请稍候", Toast.LENGTH_SHORT).show();
            return;
        }
        updateChecking = true;
        if (updateStatus != null) updateStatus.setText("正在检测章节更新…");
        final List<LocalItem> snapshot = new ArrayList<>(libItems);
        net.execute(new Runnable() {
            public void run() {
                final Map<String, String> map = UpdateChecker.buildNamePathMap(MainActivity.this);
                List<UpdateChecker.Result> results = new ArrayList<UpdateChecker.Result>();
                for (LocalItem it : snapshot) {
                    String pw = map.get(it.comic);
                    UpdateChecker.Result r = UpdateChecker.checkOne(
                            MainActivity.this, it.comic, pw,
                            new java.util.HashSet<String>(it.chapters));
                    results.add(r);
                }
                UpdateChecker.saveResults(MainActivity.this, results);
                final int updated = countUpdated(results);
                ui.post(new Runnable() {
                    public void run() {
                        updateChecking = false;
                        if (updateStatus != null) {
                            updateStatus.setText(updated > 0
                                    ? "检测到 " + updated + " 本漫画有未下载章节，点「全部更新」下载"
                                    : "已是最新（或无法获取章节，可稍后重试）");
                        }
                        if (libAdapter != null) libAdapter.notifyDataSetChanged();
                        Toast.makeText(MainActivity.this,
                                updated > 0 ? "检测到 " + updated + " 本可更新"
                                            : "暂未检测到更新", Toast.LENGTH_SHORT).show();
                    }
                });
            }
        });
    }

    private static int countUpdated(List<UpdateChecker.Result> rs) {
        int n = 0;
        if (rs == null) return 0;
        for (UpdateChecker.Result r : rs) if (r != null && r.hasUpdate()) n++;
        return n;
    }

    /** 【v2.0】选择性更新单本漫画：把它的未下载章节加入队列 */
    private void updateOneComic(final LocalItem it) {
        final String pw = UpdateChecker.buildNamePathMap(this).get(it.comic);
        if (pw == null || pw.isEmpty()) {
            Toast.makeText(this, "无法确定该漫画的在线标识，请先在详情页打开一次",
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (updateStatus != null) updateStatus.setText("正在检测「" + it.comic + "」的更新…");
        net.execute(new Runnable() {
            public void run() {
                final int[] added = new int[]{0};
                try {
                    Api api = Prefs.getApi(MainActivity.this);
                    List<Api.Chapter> remote = api.chaptersFast(pw);
                    Set<String> local = new java.util.HashSet<String>();
                    for (String cn : it.chapters) local.add(UpdateChecker.normalize(cn));
                    if (remote != null) {
                        for (Api.Chapter ch : remote) {
                            if (ch == null || ch.uuid == null || ch.uuid.isEmpty()) continue;
                            if (local.contains(UpdateChecker.normalize(ch.name))) continue;
                            Downloader.Task t = new Downloader.Task();
                            t.comicName = it.comic;
                            t.pathWord = pw;
                            t.chapterUuid = ch.uuid;
                            t.chapterName = ch.name;
                            if (Downloader.get(MainActivity.this).enqueue(t)) added[0]++;
                        }
                    }
                } catch (Exception ignored) {
                }
                ui.post(new Runnable() {
                    public void run() {
                        if (updateStatus != null) {
                            updateStatus.setText(added[0] > 0
                                    ? "「" + it.comic + "」已加入 " + added[0] + " 个更新任务"
                                    : "「" + it.comic + "」暂无新章节");
                        }
                        Toast.makeText(MainActivity.this,
                                added[0] > 0 ? "已加入 " + added[0] + " 个章节"
                                             : "暂无新章节", Toast.LENGTH_SHORT).show();
                        refreshDownloadPage();
                    }
                });
            }
        });
    }

    /**
     * 【v2.0】一键全部更新：把所有检测到未下载章节的漫画加入下载队列。
     * 未检测过时先检测；检测中则提示。
     */
    private void updateAllComics() {
        if (updateChecking) {
            Toast.makeText(this, "正在检测中，请稍候", Toast.LENGTH_SHORT).show();
            return;
        }
        final List<LocalItem> snapshot = new ArrayList<>(libItems);
        if (snapshot.isEmpty()) {
            Toast.makeText(this, "书架还没有已下载的漫画", Toast.LENGTH_SHORT).show();
            return;
        }
        if (updateStatus != null) updateStatus.setText("正在准备更新任务…");
        net.execute(new Runnable() {
            public void run() {
                final Map<String, String> map = UpdateChecker.buildNamePathMap(MainActivity.this);
                final int[] added = new int[]{0};
                final int[] comics = new int[]{0};
                for (LocalItem it : snapshot) {
                    String pw = map.get(it.comic);
                    if (pw == null || pw.isEmpty()) continue;   // 无法定位 pathWord 的跳过
                    try {
                        Api api = Prefs.getApi(MainActivity.this);
                        List<Api.Chapter> remote = api.chaptersFast(pw);
                        if (remote == null || remote.isEmpty()) continue;
                        Set<String> local = new java.util.HashSet<String>();
                        for (String cn : it.chapters) local.add(UpdateChecker.normalize(cn));
                        int cAdded = 0;
                        for (Api.Chapter ch : remote) {
                            if (ch == null || ch.uuid == null || ch.uuid.isEmpty()) continue;
                            if (local.contains(UpdateChecker.normalize(ch.name))) continue;
                            Downloader.Task t = new Downloader.Task();
                            t.comicName = it.comic;
                            t.pathWord = pw;
                            t.chapterUuid = ch.uuid;
                            t.chapterName = ch.name;
                            if (Downloader.get(MainActivity.this).enqueue(t)) {
                                added[0]++;
                                cAdded++;
                            }
                        }
                        if (cAdded > 0) comics[0]++;
                    } catch (Exception ignored) {
                    }
                }
                ui.post(new Runnable() {
                    public void run() {
                        if (updateStatus != null) {
                            updateStatus.setText(added[0] > 0
                                    ? "已加入 " + added[0] + " 个章节更新任务（" + comics[0] + " 本漫画）"
                                    : "没有检测到可更新的章节");
                        }
                        Toast.makeText(MainActivity.this,
                                added[0] > 0 ? "已加入 " + added[0] + " 个更新任务"
                                             : "没有可更新的章节", Toast.LENGTH_SHORT).show();
                        refreshDownloadPage();
                    }
                });
            }
        });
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
                            // 【v2.3】R5：已下载=本地漫画，续读显式读 SRC_LOCAL
                            String last = Prefs.lastChapter(MainActivity.this, it.comic,
                                    Prefs.SRC_LOCAL);
                            if (!last.isEmpty() && it.chapters.contains(last)) {
                                it.lastChapter = last;
                                it.lastPage = Prefs.progressPage(MainActivity.this, it.comic,
                                        last, Prefs.SRC_LOCAL);
                                it.lastTotal = Prefs.progressTotal(MainActivity.this, it.comic,
                                        last, Prefs.SRC_LOCAL);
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
    /**
     * 【v3.1】重置/删除漫画源配置：恢复默认域名与线路，清掉源同步缓存。
     * 对应 Venera 卡片右上角的删除图标。
     */
    private void confirmResetSource() {
        new android.app.AlertDialog.Builder(this)
                .setTitle("重置漫画源")
                .setMessage("将恢复默认 API 域名与线路，并清除源同步记录。\n"
                        + "已下载的漫画与阅读进度不受影响。")
                .setPositiveButton("重置", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        Api.Host def = Api.BUILTIN_HOSTS[0];
                        Prefs.setHost(MainActivity.this, def.name, def.url);
                        Prefs.setRegionOverride(MainActivity.this, "");
                        Prefs.setSourceVersion(MainActivity.this, "");
                        Prefs.setAutoApiHost(MainActivity.this, "");
                        Prefs.setAutoRegion(MainActivity.this, "");
                        Toast.makeText(MainActivity.this, "已重置为默认源",
                                Toast.LENGTH_SHORT).show();
                        refreshSettingsPage();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * 【v3.1】API 地址管理对话框：在 Venera 风格卡片的「API地址 ✎」入口打开。
     * 集中提供：切换内置域名、添加自定义域名、删除自定义域名、测速。
     */
    private void showApiManagerDialog() {
        final List<Api.Host> hosts = Prefs.allHosts(this);
        final List<String> rows = new ArrayList<String>();
        for (Api.Host h : hosts) {
            String mark = h.name.equals(Prefs.hostName(this)) ? "● " : "○ ";
            rows.add(mark + h.name + "  [" + ("3".equals(h.platform) ? "App" : "Web") + "]");
        }
        rows.add("＋ 添加自定义 API…");
        rows.add("⚡ 测速并自动选最快");

        final ArrayAdapter<String> ad = new ArrayAdapter<String>(this,
                android.R.layout.simple_list_item_1, rows);
        final android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
                .setTitle("API 地址管理")
                .setAdapter(ad, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int i) {
                        if (i < hosts.size()) {
                            Api.Host h = hosts.get(i);
                            Prefs.setHost(MainActivity.this, h.name, h.url);
                            Prefs.setRegionOverride(MainActivity.this, "");
                            Toast.makeText(MainActivity.this,
                                    "已切换到 " + h.name, Toast.LENGTH_SHORT).show();
                            refreshSettingsPage();
                        } else if (i == hosts.size()) {
                            showAddApiDialog();
                        } else {
                            startActivity(new Intent(MainActivity.this, SpeedTestActivity.class));
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .create();
        dlg.show();
    }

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
                        String acct = Prefs.userName(MainActivity.this);
                        Prefs.logout(MainActivity.this);
                        // 【v2.3】登出：只清当前账号在线收藏与云端阅读记录缓存，本地记录一条不动
                        if (!acct.isEmpty()) {
                            OnlineFavStore.clear(MainActivity.this, acct);
                            ReadHistoryStore.clear(MainActivity.this, acct);
                        }
                        Toast.makeText(MainActivity.this, "已退出登录（本地收藏保留）",
                                Toast.LENGTH_SHORT).show();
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
                            Toast.makeText(MainActivity.this, "登录成功，正在同步收藏…",
                                    Toast.LENGTH_SHORT).show();
                            refreshSettingsPage();
                            // 【v1.8】登录成功 → 立即后台拉取服务端收藏并合并展示
                            new SyncApi(getApplicationContext()).fetchCollectComics(
                                    new SyncApi.Callback<List<OnlineFavStore.OnlineFav>>() {
                                public void onSuccess(List<OnlineFavStore.OnlineFav> data) {
                                    runOnUiThread(new Runnable() {
                                        public void run() {
                                            // 刷新书架（若当前在书架页则重建）
                                            pages.set(4, buildLibrary());
                                            if (curTab == 4) {
                                                content.removeAllViews();
                                                content.addView(pages.get(4));
                                            }
                                            Toast.makeText(MainActivity.this,
                                                    "已同步 " + (data == null ? 0 : data.size())
                                                            + " 条在线收藏",
                                                    Toast.LENGTH_SHORT).show();
                                        }
                                    });
                                }
                                public void onFailure(String msg) {
                                    runOnUiThread(new Runnable() {
                                        public void run() {
                                            Toast.makeText(MainActivity.this,
                                                    "收藏同步失败：" + msg,
                                                    Toast.LENGTH_SHORT).show();
                                        }
                                    });
                                }
                            });
                            // 【v2.3】登录成功 → 立即拉取账号云端阅读记录（绕过节流）
                            new HistorySyncApi(getApplicationContext()).fetchBrowseComics(
                                    new HistorySyncApi.Callback<List<ReadHistoryStore.OnlineReadItem>>() {
                                public void onSuccess(List<ReadHistoryStore.OnlineReadItem> data) {
                                    runOnUiThread(new Runnable() {
                                        public void run() {
                                            if (curTab == 4 && libTab == 2 && histSrcTab == 0
                                                    && onlineHistAdapter != null) {
                                                onlineHistItems.clear();
                                                if (data != null) onlineHistItems.addAll(data);
                                                onlineHistAdapter.notifyDataSetChanged();
                                                onlineHistEmpty.setText(onlineHistItems.isEmpty()
                                                        ? "暂无在线阅读记录\n登录后在线阅读的漫画会自动同步" : "");
                                            }
                                        }
                                    });
                                }
                                public void onFailure(String msg) {
                                    // 静默降级，保留缓存
                                }
                            }, true);
                        } else {
                            Toast.makeText(MainActivity.this,
                                    "登录失败：" + err, Toast.LENGTH_LONG).show();
                        }
                    }
                });
            }
        }, "login").start();
    }

    /**
     * 【v2.8】源自动更新卡片。
     *
     * 数据源：Venera 官方的 `index.json`（登记版本号）+ `copy_manga.js`（默认配置）。
     * 只做文本解析，不执行 js。
     */
    private View buildSourceCard() {
        LinearLayout card = Ui.vertical(this);
        card.setBackground(Ui.round(Ui.CARD, 14, this));
        card.setPadding(Ui.dp(this, 16), Ui.dp(this, 14), Ui.dp(this, 16), Ui.dp(this, 14));

        LinearLayout head = Ui.horizontal(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(Ui.text(this, "源配置（拷贝漫画）", 15, Ui.TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        String ver = Prefs.sourceVersion(this);
        head.addView(Ui.text(this, ver.isEmpty() ? "未同步" : "v" + ver,
                12, ver.isEmpty() ? Ui.TEXT2 : Ui.SUCCESS, false));
        card.addView(head);

        long at = Prefs.sourceUpdatedAt(this);
        String when = at == 0 ? "尚未拉取" : android.text.format.DateFormat
                .format("MM-dd HH:mm", at).toString();
        String host = Prefs.autoApiHost(this);
        String rg = Prefs.autoRegion(this);
        StringBuilder sb = new StringBuilder();
        sb.append("上次同步：").append(when);
        if (!host.isEmpty()) sb.append("\n默认 API：").append(host);
        if (!rg.isEmpty()) sb.append("　线路：").append("1".equals(rg) ? "国内" : "海外");
        TextView info = Ui.text(this, sb.toString(), 11.5f, Ui.TEXT2, false);
        info.setPadding(0, Ui.dp(this, 6), 0, 0);
        card.addView(info);

        // ---- 【v2.8】线路切换（对齐 Venera 的 region 设置）----
        LinearLayout rowRg = Ui.horizontal(this);
        rowRg.setGravity(Gravity.CENTER_VERTICAL);
        rowRg.setPadding(0, Ui.dp(this, 12), 0, 0);
        LinearLayout rgLeft = Ui.vertical(this);
        rgLeft.addView(Ui.text(this, "线路", 14, Ui.TEXT, false));
        TextView rgHint = Ui.text(this, "国内线路需额外换取 request_id（多一次请求）",
                11, Ui.TEXT2, false);
        rgHint.setPadding(0, Ui.dp(this, 3), 0, 0);
        rgLeft.addView(rgHint);
        rowRg.addView(rgLeft, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final String[] rgVals = {"0", "1"};
        final String[] rgNames = {"海外", "国内"};
        final String[] rgHosts = {"拷贝漫画·海外", "拷贝漫画·国内"};
        final TextView[] rgViews = new TextView[2];
        // 当前线路 = 当前入口自身的 region（单一真相源，避免"域名选海外、线路选国内"的矛盾）
        String cur = "0";
        for (Api.Host h : Prefs.allHosts(this)) {
            if (h.name.equals(Prefs.hostName(this))) { cur = h.region; break; }
        }
        LinearLayout rgBtns = Ui.horizontal(this);
        for (int i = 0; i < 2; i++) {
            final int idx = i;
            final boolean on = rgVals[i].equals(cur);
            TextView t = Ui.text(this, rgNames[i], 12.5f, on ? Color.WHITE : Ui.TEXT2, on);
            t.setGravity(Gravity.CENTER);
            t.setPadding(Ui.dp(this, 14), Ui.dp(this, 7), Ui.dp(this, 14), Ui.dp(this, 7));
            t.setBackground(on ? Ui.round(Ui.PRIMARY, 12, this)
                               : Ui.round(Color.parseColor("#F0F0F5"), 12, this));
            LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp2.rightMargin = Ui.dp(this, 6);
            rgViews[i] = t;
            t.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    // 线路与入口保持一致：直接切到对应的内置入口（region 随入口走）
                    Api.Host target = null;
                    for (Api.Host h : Prefs.allHosts(MainActivity.this)) {
                        if (h.name.equals(rgHosts[idx])) { target = h; break; }
                    }
                    if (target == null) return;
                    Prefs.setRegionOverride(MainActivity.this, "");
                    Prefs.setHost(MainActivity.this, target.name, target.url);
                    Toast.makeText(MainActivity.this,
                            "已切换到" + rgNames[idx] + "线路（" + target.name + "）",
                            Toast.LENGTH_SHORT).show();
                    refreshSettingsPage();
                }
            });
            rgBtns.addView(t, lp2);
        }
        rowRg.addView(rgBtns);
        card.addView(rowRg);

        TextView btn = Ui.text(this, "检查更新", 13.5f, Color.WHITE, true);
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 10));
        btn.setBackground(Ui.round(Ui.PRIMARY, 12, this));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, 12);
        btn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { checkSourceUpdate(true); }
        });
        card.addView(btn, lp);
        return card;
    }

    /** 检查源更新；silent=true 时不弹「已是最新」的提示（用于启动时静默检查） */
    private void checkSourceUpdate(final boolean manual) {
        final android.app.ProgressDialog pd = manual
                ? android.app.ProgressDialog.show(this, null, "正在检查源更新…", true, false)
                : null;
        new Thread(new Runnable() {
            public void run() {
                final SourceUpdater.Result r =
                        SourceUpdater.checkAndUpdate(getApplicationContext(), manual);
                ui.post(new Runnable() {
                    public void run() {
                        if (pd != null) pd.dismiss();
                        if (!r.checked) {
                            if (manual) Toast.makeText(MainActivity.this,
                                    "检查失败：" + r.error, Toast.LENGTH_LONG).show();
                            return;
                        }
                        if (r.updated) {
                            Toast.makeText(MainActivity.this,
                                    "已同步源配置 v" + r.remoteVersion
                                            + (r.region.isEmpty() ? ""
                                               : "（" + ("1".equals(r.region) ? "国内" : "海外") + "线路）"),
                                    Toast.LENGTH_LONG).show();
                            refreshSettingsPage();
                        } else if (manual) {
                            Toast.makeText(MainActivity.this,
                                    "已是最新版本 v" + r.remoteVersion, Toast.LENGTH_SHORT).show();
                        }
                    }
                });
            }
        }, "src-update").start();
    }

    /** 【v2.2】间隔设置行的值变更回调 */
    private interface IntervalChange { void on(int value); }

    /**
     * 【v2.2】构建间隔设置行（章节=秒 / 图片=毫秒共用）。
     * 显示格式：秒→"Ns"，毫秒→"Nms"；步进与范围由参数决定。
     */
    private View buildIntervalRow(String label, String hint, int current,
                                  int step, int min, int max, boolean millis,
                                  final IntervalChange change) {
        LinearLayout row = Ui.horizontal(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 10));
        LinearLayout left = Ui.vertical(this);
        left.addView(Ui.text(this, label, 14, Ui.TEXT, false));
        TextView h = Ui.text(this, hint, 11, Ui.TEXT2, false);
        h.setPadding(0, Ui.dp(this, 3), 0, 0);
        left.addView(h);
        row.addView(left, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView val = Ui.text(this,
                millis ? current + "ms" : current + "s", 15, Ui.PRIMARY, true);
        val.setGravity(Gravity.CENTER);
        val.setPadding(Ui.dp(this, 8), Ui.dp(this, 5), Ui.dp(this, 8), Ui.dp(this, 5));
        val.setBackground(Ui.round(Color.parseColor("#EEE9FF"), 14, this));
        LinearLayout.LayoutParams vp = new LinearLayout.LayoutParams(
                Ui.dp(this, millis ? 68 : 52), ViewGroup.LayoutParams.WRAP_CONTENT);
        vp.rightMargin = Ui.dp(this, 6);
        val.setLayoutParams(vp);
        row.addView(val);

        TextView minus = Ui.text(this, "−", 17, Ui.PRIMARY, true);
        minus.setGravity(Gravity.CENTER);
        minus.setPadding(Ui.dp(this, 12), Ui.dp(this, 3), Ui.dp(this, 12), Ui.dp(this, 3));
        minus.setBackground(Ui.round(Color.parseColor("#F1F2F8"), 14, this));
        minus.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                String cur = val.getText().toString();
                int n;
                try { n = Integer.parseInt(cur.replace("ms", "").replace("s", "")); }
                catch (Exception e) { n = 0; }
                n = Math.max(min, n - step);
                change.on(n);
                val.setText(millis ? n + "ms" : n + "s");
            }
        });
        row.addView(minus);

        TextView plus = Ui.text(this, "+", 17, Ui.PRIMARY, true);
        plus.setGravity(Gravity.CENTER);
        plus.setPadding(Ui.dp(this, 12), Ui.dp(this, 3), Ui.dp(this, 12), Ui.dp(this, 3));
        plus.setBackground(Ui.round(Color.parseColor("#F1F2F8"), 14, this));
        plus.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                String cur = val.getText().toString();
                int n;
                try { n = Integer.parseInt(cur.replace("ms", "").replace("s", "")); }
                catch (Exception e) { n = 0; }
                n = Math.min(max, n + step);
                change.on(n);
                val.setText(millis ? n + "ms" : n + "s");
            }
        });
        row.addView(plus);
        return row;
    }

    private View buildSettings() {
        ScrollView sv = new ScrollView(this);
        LinearLayout page = Ui.vertical(this);
        page.setPadding(Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 24));
        sv.addView(page);

        page.addView(Ui.text(this, "设置", 19, Ui.TEXT, true));
        page.addView(Ui.space(this, 12));

        // ---- 【v3.1】漫画源设置卡片（Venera 风格，API 管理入口醒目）----
        SourceSettingsCard sourceCard = new SourceSettingsCard(this, new SourceSettingsCard.Callback() {
            public void onRefreshSource() { checkSourceUpdate(true); }
            public void onResetSource() { confirmResetSource(); }
            public void onEditApiAddress() { showApiManagerDialog(); }
            public void onClearDevice() {
                Prefs.clearDeviceFingerprint(MainActivity.this);
                Toast.makeText(MainActivity.this, "已清除，下次请求会重新生成",
                        Toast.LENGTH_SHORT).show();
            }
            public void onRelogin() { showLoginDialog(); }
            public void onLogout() {
                if (Prefs.loggedIn(MainActivity.this)) confirmLogout();
                else Toast.makeText(MainActivity.this, "当前未登录",
                        Toast.LENGTH_SHORT).show();
            }
            public void onOpenSpeedTest() {
                startActivity(new Intent(MainActivity.this, SpeedTestActivity.class));
            }
            public void onSettingChanged() { refreshSettingsPage(); }
        });
        page.addView(sourceCard.build());
        page.addView(Ui.space(this, 14));

        // ---- 其它设置 ----
        LinearLayout card = Ui.vertical(this);
        card.setBackground(Ui.round(Ui.CARD, 14, this));
        card.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));

        // ---- 【v3.1】画质/设备信息已上移到漫画源卡片，避免重复 ----

        // ---- 阅读模式（全局）----
        LinearLayout rowMode = Ui.horizontal(this);
        rowMode.setGravity(Gravity.CENTER_VERTICAL);
        rowMode.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 10));
        LinearLayout modeLeft = Ui.vertical(this);
        modeLeft.addView(Ui.text(this, "阅读模式", 14, Ui.TEXT, false));
        TextView modeHint = Ui.text(this, "自动 / 单页 / 双页 / 长条 / 条漫，对所有页面生效",
                11, Ui.TEXT2, false);
        modeHint.setPadding(0, Ui.dp(this, 3), 0, 0);
        modeLeft.addView(modeHint);
        rowMode.addView(modeLeft, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 0.7f));

        LinearLayout modeChips = Ui.horizontal(this);
        final TextView[] modeViews = new TextView[5];
        final int[] modeVals = {Prefs.MODE_AUTO, Prefs.MODE_SINGLE, Prefs.MODE_DOUBLE,
                Prefs.MODE_LONGSTRIP, Prefs.MODE_SCROLL};
        final String[] modeNames = {"自动", "单页", "双页", "长条", "条漫"};
        for (int i = 0; i < 5; i++) {
            final int idx = i;
            TextView t = Ui.text(this, modeNames[i], 11.5f, Ui.TEXT2, false);
            t.setGravity(Gravity.CENTER);
            t.setPadding(Ui.dp(this, 5), Ui.dp(this, 7), Ui.dp(this, 5), Ui.dp(this, 7));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.leftMargin = Ui.dp(this, 4);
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
            modeChips.addView(t);
            modeViews[i] = t;
        }
        rowMode.addView(modeChips, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1.6f));
        int curMode = Prefs.readerMode(this);
        for (int k = 0; k < modeViews.length; k++) {
            boolean on = (modeVals[k] == curMode);
            modeViews[k].setTextColor(on ? Ui.PRIMARY : Ui.TEXT2);
            modeViews[k].setTypeface(null, on
                    ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
            modeViews[k].setBackground(on
                    ? Ui.round(Color.parseColor("#EEE9FF"), 16, this)
                    : Ui.round(Color.parseColor("#F2F3F8"), 16, this));
        }
        card.addView(rowMode);
        card.addView(Ui.divider(this, Ui.DIVIDER));

        // ---- 【v2.2】下载间隔：章节(秒) / 图片(毫秒) 分开设置 ----
        card.addView(buildIntervalRow("章节间隔", "每完成一个章节后等待秒数（0-60s）",
                Prefs.chapterIntervalSec(this), 1, 0, 60, false,
                new IntervalChange() {
                    public void on(int v) { Prefs.setChapterIntervalSec(MainActivity.this, v); }
                }));
        card.addView(Ui.divider(this, Ui.DIVIDER));
        card.addView(buildIntervalRow("图片间隔", "每张图片之间的等待（0-10000ms，可精确到毫秒）",
                Prefs.imageIntervalMs(this), 100, 0, 10000, true,
                new IntervalChange() {
                    public void on(int v) { Prefs.setImageIntervalMs(MainActivity.this, v); }
                }));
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

        // ---- 【v3.2】图片下载并发（与章节并发独立）----
        LinearLayout rowImgConc = Ui.horizontal(this);
        rowImgConc.setGravity(Gravity.CENTER_VERTICAL);
        rowImgConc.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 10));
        LinearLayout imgLeft = Ui.vertical(this);
        imgLeft.addView(Ui.text(this, "图片并发数", 14, Ui.TEXT, false));
        TextView imgHint = Ui.text(this, "单章内同时下载的图片数（1-16），与章节并发分开",
                11, Ui.TEXT2, false);
        imgHint.setPadding(0, Ui.dp(this, 3), 0, 0);
        imgLeft.addView(imgHint);
        rowImgConc.addView(imgLeft, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView imgConcVal = Ui.text(this,
                String.valueOf(Prefs.concurrentImages(this)), 15, Ui.PRIMARY, true);
        imgConcVal.setGravity(Gravity.CENTER);
        imgConcVal.setPadding(Ui.dp(this, 10), Ui.dp(this, 5), Ui.dp(this, 10), Ui.dp(this, 5));
        imgConcVal.setBackground(Ui.round(Color.parseColor("#EEE9FF"), 14, this));
        LinearLayout.LayoutParams icvp = new LinearLayout.LayoutParams(
                Ui.dp(this, 42), ViewGroup.LayoutParams.WRAP_CONTENT);
        icvp.rightMargin = Ui.dp(this, 6);
        imgConcVal.setLayoutParams(icvp);
        rowImgConc.addView(imgConcVal);

        TextView imgMinus = Ui.text(this, "−", 17, Ui.PRIMARY, true);
        imgMinus.setGravity(Gravity.CENTER);
        imgMinus.setPadding(Ui.dp(this, 12), Ui.dp(this, 3), Ui.dp(this, 12), Ui.dp(this, 3));
        imgMinus.setBackground(Ui.round(Color.parseColor("#F1F2F8"), 14, this));
        imgMinus.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                int n = Math.max(1, Prefs.concurrentImages(MainActivity.this) - 1);
                Prefs.setConcurrentImages(MainActivity.this, n);
                imgConcVal.setText(String.valueOf(n));
            }
        });
        rowImgConc.addView(imgMinus);

        TextView imgPlus = Ui.text(this, "+", 17, Ui.PRIMARY, true);
        imgPlus.setGravity(Gravity.CENTER);
        imgPlus.setPadding(Ui.dp(this, 12), Ui.dp(this, 3), Ui.dp(this, 12), Ui.dp(this, 3));
        imgPlus.setBackground(Ui.round(Color.parseColor("#F1F2F8"), 14, this));
        imgPlus.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                int n = Math.min(16, Prefs.concurrentImages(MainActivity.this) + 1);
                Prefs.setConcurrentImages(MainActivity.this, n);
                imgConcVal.setText(String.valueOf(n));
            }
        });
        rowImgConc.addView(imgPlus);
        card.addView(rowImgConc);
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

        // 【v2.1】请求伪装 / 动态地址变换已上移到顶部「漫画源」卡片，
        //   这里不再重复定义开关，避免两处状态不一致（单一真相源 = Prefs）。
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

        // 【v1.9】一键清空下载目录（只删 App 专属目录，二次确认，不可恢复）
        Button clearDownloads = new Button(this);
        clearDownloads.setText("一键清空下载目录");
        clearDownloads.setAllCaps(false);
        clearDownloads.setTextSize(14);
        clearDownloads.setTextColor(Color.parseColor("#C62828"));
        clearDownloads.setBackgroundResource(R.drawable.btn_ghost);
        page.addView(clearDownloads, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 46)));
        clearDownloads.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                final File dir = Downloader.rootDir(MainActivity.this);
                final int fileCount = countFilesRec(dir);
                if (fileCount == 0) {
                    Toast.makeText(MainActivity.this, "下载目录已经是空的", Toast.LENGTH_SHORT).show();
                    return;
                }
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("清空下载目录")
                        .setMessage("将删除下载目录中的全部 " + fileCount + " 个文件（含已下载漫画）。\n"
                                + "此操作不可恢复，本地收藏与阅读进度不受影响。\n"
                                + "路径：" + dir.getAbsolutePath())
                        .setPositiveButton("确认清空", new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int w) {
                                // 先清空下载队列，避免边删边写；持久化也一并清理
                                Downloader dl = Downloader.get(MainActivity.this);
                                dl.queue.clear();
                                Prefs.putRaw(MainActivity.this, "dl_queue_v18", "[]");
                                new Thread(new Runnable() {
                                    public void run() {
                                        deleteRec(dir);
                                        if (!dir.exists()) dir.mkdirs();
                                        ui.post(new Runnable() {
                                            public void run() {
                                                Toast.makeText(MainActivity.this,
                                                        "下载目录已清空（" + fileCount + " 个文件）",
                                                        Toast.LENGTH_SHORT).show();
                                                refreshDownloadPage();
                                            }
                                        });
                                    }
                                }, "clear-downloads").start();
                            }
                        })
                        .setNegativeButton("取消", null)
                        .show();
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

    /** 【v1.9】递归统计文件数（清空下载目录二次确认时展示影响范围） */
    private int countFilesRec(File f) {
        if (f == null || !f.exists()) return 0;
        if (f.isFile()) return 1;
        int n = 0;
        File[] fs = f.listFiles();
        if (fs != null) for (File c : fs) n += countFilesRec(c);
        return n;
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

    /** 【v2.3】R4：在线阅读记录条目跳转，携带目标章节 ID/名称供详情页定位 */
    private void openOnlineDetail(Api.Comic c, String targetId, String targetName) {
        Intent i = new Intent(this, ComicDetailActivity.class);
        i.putExtra("name", c.name);
        i.putExtra("pw", c.pathWord);
        i.putExtra("cover", c.cover);
        i.putExtra("author", c.author);
        i.putExtra("status", c.status);
        i.putExtra("brief", c.brief);
        i.putExtra("target_chapter_id", targetId == null ? "" : targetId);
        i.putExtra("target_chapter_name", targetName == null ? "" : targetName);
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
        if (curTab == 4) {
            refreshLibTab();
            // 【v2.3】切回前台：阅读记录「在线」tab 且已登录时静默刷新（30s 节流防风控）
            if (libTab == 2 && histSrcTab == 0 && Prefs.loggedIn(this)) {
                refreshOnlineHistory(false);
            }
        }
        if (curTab == 3) refreshDownloadPage();
        if (curTab == 2) refreshBrowse();
    }
}
