package com.copymanga.mobile;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 漫画详情（v1.3 重新设计）：
 * 顶部封面信息卡 + 操作按钮 + 两列圆角章节胶囊（可展开/收起全部），
 * 章节显示已下载 ✓ 与当前阅读进度 ▶。
 */
public class ComicDetailActivity extends Activity {

    private static final int COLLAPSED_COUNT = 20;

    private final ExecutorService net = Executors.newFixedThreadPool(2);
    private final Handler ui = new Handler(Looper.getMainLooper());

    private String comicName, pw, cover, author, status, brief;
    /** 【v2.3+】题材 tag：每项 String[]{name, path_word}，来自 /comic2 详情 */
    private List<String[]> themes = new ArrayList<String[]>();
    private TextView authorView;
    private LinearLayout themeChipRow;
    private LinearLayout heroHost;
    private View heroCard;
    private final List<Api.Chapter> chapters = new ArrayList<>();
    /** uuid → 本地已下载图片张数 */
    private final Map<String, Integer> localMap = new HashMap<>();
    /**
     * 【v2.0】分组清单：group 名 → 该组章节在 chapters 中的下标。
     * 用于「单行本」等分组入口；章节加载完成后重建。
     */
    private final Map<String, List<Integer>> groupIndex = new LinkedHashMap<String, List<Integer>>();
    private TextView groupBtn;

    private ChapterGridAdapter adapter;
    private TextView statusLine, favBtn, expandFoot;

    // 【v2.5】210 风控：自动退避重试状态（20s → 40s → 80s，最多 3 次）
    private int riskRetryStep = 0;
    private final android.os.Handler riskHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private Runnable riskTick;
    /** 勾选模式：选择要下载的章节 */
    private boolean selectMode = false;
    private final java.util.Set<Integer> selected = new java.util.HashSet<>();
    private TextView dlAllBtn, pickBtn;
    private ListView list;
    private boolean expanded = false;

    // 【v2.3】R4：在线阅读记录条目点击跳转时携带的目标章节
    private String targetChapterId = "";
    private String targetChapterName = "";
    private int targetChapterIndex = -1;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        ImgLoader.init(getApplicationContext());
        comicName = getIntent().getStringExtra("name");
        pw = getIntent().getStringExtra("pw");
        cover = getIntent().getStringExtra("cover");
        author = getIntent().getStringExtra("author");
        status = getIntent().getStringExtra("status");
        brief = getIntent().getStringExtra("brief");
        targetChapterId = getIntent().getStringExtra("target_chapter_id");
        targetChapterName = getIntent().getStringExtra("target_chapter_name");
        if (comicName == null) comicName = "";
        if (targetChapterId == null) targetChapterId = "";
        if (targetChapterName == null) targetChapterName = "";
        buildUi();
        loadChapters();
        // 【v2.3+】激活详情补拉以拿到 theme[] 与 author（命中 COMIC2_CACHE 时零新增 HTTP）
        loadDetailAsync();
    }

    /** 详情与章节并行拉取（命中 COMIC2_CACHE 时零 HTTP，仅竞态补拉一次既有 /comic2） */
    private void loadDetailAsync() {
        if (pw == null || pw.isEmpty()) return;
        net.execute(new Runnable() {
            public void run() {
                try {
                    final Api.Comic c = Prefs.getApi(ComicDetailActivity.this).detail(pw);
                    ui.post(new Runnable() {
                        public void run() {
                            if (c == null) return;
                            if (c.name != null && !c.name.isEmpty()) comicName = c.name;
                            if (c.author != null && !c.author.isEmpty()) author = c.author;
                            if (c.status != null && !c.status.isEmpty()) status = c.status;
                            if (c.brief != null && !c.brief.isEmpty()) brief = c.brief;
                            if (c.theme != null) themes = c.theme;
                            rebuildHero();
                        }
                    });
                } catch (Exception ignored) {
                }
            }
        });
    }

    /** 刷新封面卡片（详情异步回来后重建作者行与 theme chip，不覆盖 status chip） */
    private void rebuildHero() {
        if (statusLine != null && chapters.size() > 0) {
            statusLine.setText(chapters.size() + " 章 · 点章节开始阅读或下载");
        }
        if (heroHost == null || heroCard == null) return;
        int idx = heroHost.indexOfChild(heroCard);
        if (idx < 0) return;
        heroHost.removeViewAt(idx);
        heroCard = buildHero();
        heroHost.addView(heroCard, idx);
        heroHost.requestLayout();
    }

    // ------------------------------------------------------------ UI

    private void buildUi() {
        LinearLayout root = Ui.vertical(this);
        root.setBackgroundColor(Ui.BG);

        // ---- 顶部栏 ----
        LinearLayout bar = Ui.horizontal(this);
        bar.setBackgroundColor(Ui.CARD);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(Ui.dp(this, 8), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10));

        TextView back = Ui.text(this, "‹", 26, Ui.TEXT, false);
        back.setGravity(Gravity.CENTER);
        back.setBackground(Ui.round(Color.parseColor("#F1F2F8"), 18, this));
        bar.addView(back, new LinearLayout.LayoutParams(Ui.dp(this, 36), Ui.dp(this, 36)));
        back.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { finish(); }
        });

        TextView titleBar = Ui.text(this, comicName, 15.5f, Ui.TEXT, true);
        titleBar.setMaxLines(1);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = Ui.dp(this, 10);
        bar.addView(titleBar, tlp);

        favBtn = Ui.text(this, LocalStore.isFav(this, pw) ? "★" : "☆", 20, Ui.PRIMARY, false);
        favBtn.setGravity(Gravity.CENTER);
        favBtn.setBackground(Ui.round(Color.parseColor("#F1F2F8"), 18, this));
        bar.addView(favBtn, new LinearLayout.LayoutParams(Ui.dp(this, 36), Ui.dp(this, 36)));
        favBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { toggleFav(); }
        });
        root.addView(bar);

        // ---- 列表 ----
        list = new ListView(this);
        list.setDivider(null);
        list.setDividerHeight(0);
        list.setBackgroundColor(Ui.BG);
        list.setPadding(Ui.dp(this, 10), 0, Ui.dp(this, 10), 0);
        list.setClipToPadding(false);

        adapter = new ChapterGridAdapter();

        LinearLayout head = Ui.vertical(this);
        head.setBackgroundColor(Ui.BG);
        head.setPadding(0, Ui.dp(this, 10), 0, 0);
        heroHost = head;
        heroCard = buildHero();
        head.addView(heroCard);

        // 章节小标题
        LinearLayout secRow = Ui.horizontal(this);
        secRow.setGravity(Gravity.CENTER_VERTICAL);
        secRow.setPadding(Ui.dp(this, 4), Ui.dp(this, 16), Ui.dp(this, 4), Ui.dp(this, 8));
        secRow.addView(Ui.text(this, "章节", 15, Ui.TEXT, true));
        statusLine = Ui.text(this, "加载中…", 11.5f, Ui.TEXT2, false);
        statusLine.setGravity(Gravity.END);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        secRow.addView(statusLine, slp);
        // 【v2.0】单行本/分组入口：仅当漫画存在非默认分组时显示
        groupBtn = Ui.text(this, "单行本", 12.5f, Ui.PRIMARY, true);
        groupBtn.setPadding(Ui.dp(this, 10), Ui.dp(this, 4), Ui.dp(this, 10), Ui.dp(this, 4));
        groupBtn.setBackground(Ui.round(Color.parseColor("#EEE9FF"), 14, this));
        groupBtn.setVisibility(View.GONE);
        groupBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showGroupPicker(); }
        });
        secRow.addView(groupBtn);
        head.addView(secRow);

        expandFoot = Ui.text(this, "", 12.5f, Ui.PRIMARY, true);
        expandFoot.setGravity(Gravity.CENTER);
        expandFoot.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 22));
        expandFoot.setVisibility(View.GONE);
        expandFoot.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                expanded = !expanded;
                rebuildRows();          // 【v1.8】展开/收起后行数变化
                adapter.notifyDataSetChanged();
                updateExpandFoot();
            }
        });

        list.addHeaderView(head, null, false);
        list.addFooterView(expandFoot, null, false);
        list.setAdapter(adapter);

        root.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
    }

    /** 封面信息卡 */
    private View buildHero() {
        LinearLayout card = Ui.vertical(this);
        card.setBackground(Ui.round(Ui.CARD, 16, this));
        card.setPadding(Ui.dp(this, 14), Ui.dp(this, 14), Ui.dp(this, 14), Ui.dp(this, 14));

        LinearLayout top = Ui.horizontal(this);

        ImageView cv = new ImageView(this);
        cv.setLayoutParams(new LinearLayout.LayoutParams(Ui.dp(this, 96), Ui.dp(this, 128)));
        cv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        cv.setBackgroundResource(R.drawable.cover_bg);
        ImgLoader.load(cover, cv);
        top.addView(cv);

        LinearLayout info = Ui.vertical(this);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        ilp.leftMargin = Ui.dp(this, 14);
        info.setLayoutParams(ilp);

        TextView title = Ui.text(this, comicName, 16.5f, Ui.TEXT, true);
        title.setMaxLines(2);
        info.addView(title);

        // 【v2.3+】R2：作者行可点击（Ui.PRIMARY + 下划线 + 点击态），佚名/空不可点
        final boolean canAuthor = author != null && !author.isEmpty()
                && !"佚名".equals(author.trim());
        authorView = Ui.text(this, canAuthor ? "作者：" + author : "作者：佚名",
                12, canAuthor ? Ui.PRIMARY : Ui.TEXT2, false);
        authorView.setPadding(0, Ui.dp(this, 6), 0, 0);
        if (canAuthor) {
            authorView.setPaintFlags(authorView.getPaintFlags()
                    | android.graphics.Paint.UNDERLINE_TEXT_FLAG);
            authorView.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { goAuthorSearch(); }
            });
        }
        info.addView(authorView);

        // 状态 chip
        LinearLayout chips = Ui.horizontal(this);
        chips.setPadding(0, Ui.dp(this, 8), 0, 0);
        if (status != null && !status.isEmpty()) {
            chips.addView(chip(status, Color.parseColor("#EEE9FF"), Ui.PRIMARY));
        }
        info.addView(chips);

        // 【v2.3+】R1：状态 chip 下方追加 theme chip（≤4 个，按下态，可点击）
        themeChipRow = Ui.horizontal(this);
        if (themes != null && !themes.isEmpty()) {
            themeChipRow.setPadding(0, Ui.dp(this, 6), 0, 0);
            int max = Math.min(4, themes.size());
            for (int i = 0; i < max; i++) {
                final String[] t = themes.get(i);
                if (t == null || t.length < 2) continue;
                LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                if (i > 0) cp.leftMargin = Ui.dp(this, 6);
                themeChipRow.addView(chipClickable(t[0], Color.parseColor("#EEE9FF"),
                        Ui.PRIMARY, new View.OnClickListener() {
                            public void onClick(View v) { goThemeBrowse(t); }
                        }), cp);
            }
        }
        info.addView(themeChipRow);
        top.addView(info);
        card.addView(top);

        if (brief != null && !brief.isEmpty()) {
            TextView br = Ui.text(this, brief.trim(), 12, Ui.TEXT2, false);
            br.setMaxLines(3);
            br.setLineSpacing(Ui.dp(this, 2.4f), 1f);
            br.setPadding(0, Ui.dp(this, 10), 0, 0);
            card.addView(br);
        }

        // 按钮：继续阅读 / 下载全部（勾选模式：下载选中） / 选择章节
        LinearLayout btns = Ui.horizontal(this);
        btns.setPadding(0, Ui.dp(this, 12), 0, 0);

        Button read = new Button(this);
        read.setText("继续阅读");
        read.setAllCaps(false);
        read.setTextSize(13.5f);
        read.setTextColor(Color.WHITE);
        read.setBackgroundResource(R.drawable.btn_primary);
        btns.addView(read, new LinearLayout.LayoutParams(0, Ui.dp(this, 42), 1f));
        read.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (chapters.isEmpty()) {
                    Toast.makeText(ComicDetailActivity.this, "章节还没加载完", Toast.LENGTH_SHORT).show();
                    return;
                }
                openReader(resumeIndex());
            }
        });

        dlAllBtn = new Button(this);
        dlAllBtn.setText("下载全部");
        dlAllBtn.setAllCaps(false);
        dlAllBtn.setTextSize(13.5f);
        dlAllBtn.setTextColor(Ui.PRIMARY);
        dlAllBtn.setBackgroundResource(R.drawable.btn_ghost);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(0, Ui.dp(this, 42), 1f);
        dlp.leftMargin = Ui.dp(this, 8);
        btns.addView(dlAllBtn, dlp);
        dlAllBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (selectMode) downloadSelected();
                else confirmDownloadAll();
            }
        });

        pickBtn = new Button(this);
        pickBtn.setText("☑ 选择");
        pickBtn.setAllCaps(false);
        pickBtn.setTextSize(13.5f);
        pickBtn.setTextColor(Ui.PRIMARY);
        pickBtn.setBackgroundResource(R.drawable.btn_ghost);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(0, Ui.dp(this, 42), 1f);
        plp.leftMargin = Ui.dp(this, 8);
        btns.addView(pickBtn, plp);
        pickBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { toggleSelectMode(); }
        });
        card.addView(btns);
        return card;
    }

    private TextView chip(String text, int bg, int fg) {
        TextView t = Ui.text(this, text, 11, fg, false);
        t.setPadding(Ui.dp(this, 9), Ui.dp(this, 3), Ui.dp(this, 9), Ui.dp(this, 3));
        t.setBackground(Ui.round(bg, 8, this));
        return t;
    }

    /** 【v2.3+】可点击 chip：沿用胶囊样式，附加按下变浅的点击反馈 */
    private TextView chipClickable(String text, final int bg, int fg,
                                   View.OnClickListener listener) {
        final TextView t = chip(text, bg, fg);
        t.setClickable(true);
        t.setOnClickListener(listener);
        t.setOnTouchListener(new View.OnTouchListener() {
            public boolean onTouch(View v, android.view.MotionEvent ev) {
                int action = ev.getAction();
                if (action == android.view.MotionEvent.ACTION_DOWN) {
                    t.setAlpha(0.6f);
                } else if (action == android.view.MotionEvent.ACTION_UP
                        || action == android.view.MotionEvent.ACTION_CANCEL) {
                    t.setAlpha(1f);
                }
                return false;
            }
        });
        return t;
    }

    /** 【v2.3+】R1：点击题材 chip → 分类浏览页并应用 theme=path_word 筛选 */
    private void goThemeBrowse(String[] theme) {
        if (theme == null || theme.length < 2) return;
        Intent i = new Intent(this, MainActivity.class);
        i.putExtra("open_tab", 2);
        i.putExtra("browse_theme_pw", theme[1]);
        i.putExtra("browse_theme_name", theme[0]);
        i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(i);
    }

    /** 【v2.3+】R2：点击作者名 → 以首作者名进入 q_type=author 搜索页 */
    private void goAuthorSearch() {
        if (author == null || author.isEmpty() || "佚名".equals(author.trim())) return;
        String first = author.split(" / ")[0].trim();
        if (first.isEmpty() || "佚名".equals(first)) return;
        Intent i = new Intent(this, MainActivity.class);
        i.putExtra("open_tab", 1);
        i.putExtra("search_author", first);
        i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(i);
    }

    /** 【v2.3】R4：按 target_chapter_id → target_chapter_name → resumeIndex() 定位，失败降级不崩溃 */
    private int resolveTargetChapter() {
        targetChapterIndex = -1;
        if (targetChapterId.isEmpty() && targetChapterName.isEmpty()) return resumeIndex();
        for (int i = 0; i < chapters.size(); i++) {
            if (!targetChapterId.isEmpty() && targetChapterId.equals(chapters.get(i).uuid)) {
                targetChapterIndex = i;
                return i;
            }
        }
        for (int i = 0; i < chapters.size(); i++) {
            if (!targetChapterName.isEmpty() && targetChapterName.equals(chapters.get(i).name)) {
                targetChapterIndex = i;
                return i;
            }
        }
        return resumeIndex();
    }

    /** 【v2.3】R5：在线详情页按 SRC_ONLINE 读「继续阅读」章节；有跳转目标时优先 */
    private int resumeIndex() {
        if (targetChapterIndex >= 0 && targetChapterIndex < chapters.size()) {
            return targetChapterIndex;
        }
        String last = Prefs.lastChapter(this, comicName, Prefs.SRC_ONLINE);
        if (last != null && !last.isEmpty()) {
            for (int i = 0; i < chapters.size(); i++) {
                if (chapters.get(i).name.equals(last)) return i;
            }
        }
        return 0;
    }

    private void toggleFav() {
        Api.Comic cm = new Api.Comic();
        cm.name = comicName;
        cm.pathWord = pw == null ? "" : pw;
        cm.cover = cover == null ? "" : cover;
        cm.author = author == null ? "" : author;
        cm.status = status == null ? "" : status;
        cm.brief = brief == null ? "" : brief;
        boolean now = LocalStore.toggleFav(this, cm);
        if (favBtn != null) favBtn.setText(now ? "★" : "☆");
        // 【v1.8】登录态：异步同步服务端；失败回滚本地，避免"本地有、云端无"。
        if (Prefs.loggedIn(this)) {
            final boolean target = now;
            final Api.Comic fcm = cm;
            Toast.makeText(this, now ? "已收藏，正在同步…" : "已取消，正在同步…",
                    Toast.LENGTH_SHORT).show();
            new SyncApi(getApplicationContext()).collect(cm.pathWord, now,
                    new SyncApi.Callback<Boolean>() {
                public void onSuccess(Boolean r) {
                    runOnUiThread(new Runnable() {
                        public void run() {
                            Toast.makeText(ComicDetailActivity.this,
                                    target ? "已同步到账号收藏" : "已从账号收藏移除",
                                    Toast.LENGTH_SHORT).show();
                        }
                    });
                }
                public void onFailure(String err) {
                    // 回滚本地，保持本地与云端一致（按 PRD 4.1：取消失败回滚本地）
                    runOnUiThread(new Runnable() {
                        public void run() {
                            boolean cur = LocalStore.isFav(ComicDetailActivity.this, fcm.pathWord);
                            if (cur != target) {
                                LocalStore.toggleFav(ComicDetailActivity.this, fcm);
                                if (favBtn != null) favBtn.setText(target ? "☆" : "★");
                            }
                            Toast.makeText(ComicDetailActivity.this,
                                    "同步失败，已保留/回滚本地：" + err, Toast.LENGTH_LONG).show();
                        }
                    });
                }
            });
        } else {
            Toast.makeText(this, now ? "已加入本地收藏" : "已取消收藏", Toast.LENGTH_SHORT).show();
        }
    }

    // ------------------------------------------------------------ 数据

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // 章节列数随宽度变化 → 行模型需按新列数重建
        if (adapter != null) {
            rebuildRows();
            adapter.notifyDataSetChanged();
        }
    }

    /**
     * 【v2.5】展示 210 风控提示 + 自动退避重试。
     *
     * 210 是出口 IP 级限制（网页端章节同样被封、开代理换 IP 即恢复，官方称约 1 小时解除）。
     * App 无法自行换 IP，但能：
     *  1) 明确告诉用户原因与两条自助路径（切 WiFi/移动数据 = 换 IP；开代理）；
     *  2) 「点此立即重试」——用户换好网络后一点就恢复，不必退出重进；
     *  3) 自动退避重试 20s→40s→80s，换网络后无需任何操作也会自动恢复。
     */
    private void showRiskTip() {
        cancelRiskRetry();

        // 【v2.6】210 是多义的：若是「作品已下架/已合并」，重试毫无意义，
        //   直接告诉用户原因（Venera 也只对频率型 210 做重试）。
        if (Api.is210OffShelf()) {
            statusLine.setTextColor(0xFFE8A33D);
            statusLine.setText("该作品已下架或已合并 · 请用作品名搜索其他版本");
            statusLine.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    statusLine.setOnClickListener(null);
                    statusLine.setTextColor(0xFF6B7280);
                    statusLine.setText("重新加载中…");
                    loadChapters();
                }
            });
            return;
        }

        // 自动重试 3 次后不再打扰，只保留手动重试
        if (riskRetryStep >= 3) {
            statusLine.setTextColor(0xFFE8A33D);
            statusLine.setText("风控210未解除：请切换 WiFi/流量 或 开代理后点此重试");
            statusLine.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    statusLine.setOnClickListener(null);
                    statusLine.setTextColor(0xFF6B7280);
                    statusLine.setText("重新加载中…");
                    riskRetryStep = 0;
                    loadChapters();
                }
            });
            return;
        }
        final int delaySec = new int[]{20, 40, 80}[Math.min(riskRetryStep, 2)];
        statusLine.setTextColor(0xFFE8A33D);
        statusLine.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                cancelRiskRetry();
                statusLine.setOnClickListener(null);
                statusLine.setTextColor(0xFF6B7280);
                statusLine.setText("重新加载中…");
                riskRetryStep = 0;
                loadChapters();
            }
        });

        final long deadline = System.currentTimeMillis() + delaySec * 1000L;
        riskTick = new Runnable() {
            public void run() {
                long left = (deadline - System.currentTimeMillis()) / 1000;
                if (left > 0) {
                    statusLine.setText("风控210（换 WiFi/流量 或 开代理 可解）· " + left + "s 后自动重试 · 点此立即重试");
                    riskHandler.postDelayed(this, 1000);
                } else {
                    statusLine.setText("自动重试中…");
                    riskRetryStep++;        // 本次自动重试失败 → 下次间隔更长
                    loadChapters();
                }
            }
        };
        riskHandler.post(riskTick);

        // 首次遇到 210 时给一次说明弹窗（只弹一次，避免打扰）
        if (riskRetryStep == 0 && !riskDialogShown) {
            riskDialogShown = true;
            new android.app.AlertDialog.Builder(this)
                    .setTitle("网络受限（210）")
                    .setMessage("官方限制：检测到非正版客户端，通常约 1 小时后自动解除。\n\n"
                            + "可立即恢复的方式：\n"
                            + "① 切换网络：WiFi ↔ 移动数据（换出口 IP 最快）\n"
                            + "② 开启代理（如 clash）后点「立即重试」\n\n"
                            + "已下载的漫画不受影响，可离线阅读。")
                    .setPositiveButton("去重试", new android.content.DialogInterface.OnClickListener() {
                        public void onClick(android.content.DialogInterface d, int w) {
                            cancelRiskRetry();
                            riskRetryStep = 0;
                            loadChapters();
                        }
                    })
                    .setNegativeButton("知道了", null)
                    .show();
        }
    }

    private boolean riskDialogShown = false;

    private void cancelRiskRetry() {
        if (riskTick != null) { riskHandler.removeCallbacks(riskTick); riskTick = null; }
    }

    @Override
    protected void onDestroy() {
        cancelRiskRetry();
        super.onDestroy();
    }

    private void loadChapters() {
        net.execute(new Runnable() {
            public void run() {
                Api api = Prefs.getApi(ComicDetailActivity.this);
                // ① 先取默认分组：一次请求，尽快把章节列表点亮
                List<Api.Chapter> main;
                try {
                    main = api.chaptersFast(pw);
                } catch (final Exception e) {
                    final String m = String.valueOf(e.getMessage());
                    ui.post(new Runnable() {
                        public void run() {
                            boolean is210 = m.contains("210") || m.contains("风控");
                            if (is210) {
                                // 【v2.5】210 是出口 IP 级限制（官方：约 1 小时自动解除）。
                                //   给出可自助解决的路径 + 自动退避重试。
                                riskRetryStep = 0;
                                showRiskTip();
                            } else {
                                statusLine.setText("章节加载失败，点此重试");
                                statusLine.setTextColor(0xFFE8A33D);
                                statusLine.setOnClickListener(new View.OnClickListener() {
                                    public void onClick(View v) {
                                        statusLine.setTextColor(0xFF6B7280);
                                        statusLine.setOnClickListener(null);
                                        statusLine.setText("重新加载中…");
                                        loadChapters();
                                    }
                                });
                            }
                        }
                    });
                    return;
                }
                final Map<String, Integer> lm = new HashMap<>();
                for (Api.Chapter c : main) {
                    int n = countLocal(c);
                    if (n > 0) lm.put(c.uuid, n);
                }
                final List<Api.Chapter> first = main;
                ui.post(new Runnable() {
                    public void run() {
                        chapters.clear();
                        chapters.addAll(first);
                        localMap.clear();
                        localMap.putAll(lm);
                        resolveTargetChapter(); // 【v2.3】R4 目标章节定位
                        rebuildRows();          // 【v1.8】按分组重建行模型
                        rebuildGroupIndex();    // 【v2.0】刷新单行本入口
                        adapter.notifyDataSetChanged();
                        statusLine.setText(chapters.size() + " 章 · 点章节开始阅读或下载");
                        updateExpandFoot();
                    }
                });

                // ② 其余分组在后台补齐（不阻塞界面）
                try {
                    java.util.Set<String> seen = new java.util.HashSet<>();
                    for (Api.Chapter c : first) seen.add(c.uuid);
                    final List<Api.Chapter> extra = api.chaptersOtherGroups(pw, seen);
                    if (extra.isEmpty()) return;
                    final Map<String, Integer> lm2 = new HashMap<>();
                    for (Api.Chapter c : extra) {
                        int n = countLocal(c);
                        if (n > 0) lm2.put(c.uuid, n);
                    }
                    ui.post(new Runnable() {
                        public void run() {
                            chapters.addAll(extra);
                            localMap.putAll(lm2);
                            resolveTargetChapter(); // 【v2.3】R4 其它分组补齐后再尝试定位
                            rebuildRows();      // 【v1.8】补齐分组后重建行模型
                            rebuildGroupIndex(); // 【v2.0】补齐分组后刷新单行本入口
                            adapter.notifyDataSetChanged();
                            statusLine.setText(chapters.size() + " 章 · 点章节开始阅读或下载");
                            updateExpandFoot();
                        }
                    });
                } catch (Exception ignored) {
                }
            }
        });
    }

    private void updateExpandFoot() {
        if (expandFoot == null) return;
        int n = chapters.size();
        if (n <= COLLAPSED_COUNT) {
            expandFoot.setVisibility(View.GONE);
            return;
        }
        expandFoot.setVisibility(View.VISIBLE);
        expandFoot.setText(expanded ? "▴ 收起" : ("▾ 显示全部 (" + n + ")"));
    }

    private int visibleCount() {
        if (expanded) return chapters.size();
        return Math.min(chapters.size(), COLLAPSED_COUNT);
    }

    private int countLocal(Api.Chapter c) {
        File d = new File(new File(Downloader.rootDir(this), Downloader.safe(comicName)),
                Downloader.safe(c.name));
        if (!d.isDirectory()) return 0;
        String[] fs = d.list();
        if (fs == null) return 0;
        int n = 0;
        for (String f : fs) {
            String lf = f.toLowerCase();
            if (lf.endsWith(".jpg") || lf.endsWith(".jpeg") || lf.endsWith(".png") || lf.endsWith(".webp"))
                n++;
        }
        return n;
    }

    // ------------------------------------------------------------ 交互

    /** 进入/退出勾选模式 */
    private void toggleSelectMode() {
        selectMode = !selectMode;
        if (!selectMode) selected.clear();
        updateSelectUi();
        adapter.notifyDataSetChanged();
    }

    /** 刷新按钮文案与提示 */
    private void updateSelectUi() {
        if (dlAllBtn == null) return;
        if (selectMode) {
            dlAllBtn.setText("下载选中 (" + selected.size() + ")");
            pickBtn.setText("全选");
            pickBtn.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    if (selected.size() == chapters.size()) selected.clear();
                    else for (int i = 0; i < chapters.size(); i++) selected.add(i);
                    updateSelectUi();
                    adapter.notifyDataSetChanged();
                }
            });
            statusLine.setText("已选 " + selected.size() + " 章 · 点章节切换选中");
        } else {
            dlAllBtn.setText("下载全部");
            pickBtn.setText("☑ 选择");
            pickBtn.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { toggleSelectMode(); }
            });
            if (!chapters.isEmpty())
                statusLine.setText(chapters.size() + " 章 · 点章节开始阅读或下载");
        }
    }

    /** 只下载勾选的章节 */
    private void downloadSelected() {
        if (selected.isEmpty()) {
            Toast.makeText(this, "请先勾选章节", Toast.LENGTH_SHORT).show();
            return;
        }
        final List<Integer> idxs = new ArrayList<>(selected);
        new AlertDialog.Builder(this)
                .setTitle("下载确认")
                .setMessage("已勾选 " + idxs.size() + " 章，加入下载队列？")
                .setPositiveButton("开始", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        Downloader dler = Downloader.get(ComicDetailActivity.this);
                        int added = 0;
                        for (int i : idxs) {
                            if (i < 0 || i >= chapters.size()) continue;
                            Api.Chapter c = chapters.get(i);
                            Downloader.Task t = new Downloader.Task();
                            t.comicName = comicName;
                            t.pathWord = pw;
                            t.chapterUuid = c.uuid;
                            t.chapterName = c.name;
                            if (dler.enqueue(t)) added++;
                        }
                        Toast.makeText(ComicDetailActivity.this,
                                "已加入 " + added + " 章，可在「下载」页查看进度", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showChapterMenu(final int idx) {
        if (idx < 0 || idx >= chapters.size()) return;
        final Api.Chapter c = chapters.get(idx);
        int local = localMap.containsKey(c.uuid) ? localMap.get(c.uuid) : 0;
        String[] actions;
        if (local > 0) {
            actions = new String[]{"在线阅读", "本地阅读（" + local + " 张）", "重新下载"};
        } else {
            actions = new String[]{"在线阅读", "下载此章"};
        }
        new AlertDialog.Builder(this)
                .setTitle(c.name)
                .setItems(actions, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        if (which == 0) openReader(idx);
                        else if (localMap.containsKey(c.uuid) && which == 1) openLocalReader(c);
                        else downloadOne(c);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void downloadOne(Api.Chapter c) {
        Downloader.Task t = new Downloader.Task();
        t.comicName = comicName;
        t.pathWord = pw;
        t.chapterUuid = c.uuid;
        t.chapterName = c.name;
        boolean ok = Downloader.get(this).enqueue(t);
        Toast.makeText(this, ok ? "已加入下载队列：" + c.name : "已在队列中",
                Toast.LENGTH_SHORT).show();
    }

    private void confirmDownloadAll() {
        if (chapters.isEmpty()) return;
        final int n = chapters.size();
        new AlertDialog.Builder(this)
                .setTitle("下载确认")
                .setMessage("共 " + n + " 章加入下载队列？")
                .setPositiveButton("开始", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        Downloader dler = Downloader.get(ComicDetailActivity.this);
                        int added = 0;
                        for (Api.Chapter c : chapters) {
                            Downloader.Task t = new Downloader.Task();
                            t.comicName = comicName;
                            t.pathWord = pw;
                            t.chapterUuid = c.uuid;
                            t.chapterName = c.name;
                            if (dler.enqueue(t)) added++;
                        }
                        Toast.makeText(ComicDetailActivity.this,
                                "已加入 " + added + " 章，可在「下载」页查看进度", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void openReader(int idx) {
        Intent i = new Intent(this, ReaderActivity.class);
        i.putExtra("pw", pw);
        i.putExtra("comic_name", comicName);
        i.putExtra("cover", cover);
        i.putExtra("index", idx);
        if (idx >= 0 && idx < chapters.size()) {
            i.putExtra("chapter_name", chapters.get(idx).name);
        }
        ArrayList<String> names = new ArrayList<>();
        ArrayList<String> uuids = new ArrayList<>();
        for (Api.Chapter c : chapters) { names.add(c.name); uuids.add(c.uuid); }
        i.putStringArrayListExtra("chapter_names", names);
        i.putStringArrayListExtra("chapter_uuids", uuids);
        startActivity(i);
    }

    private void openLocalReader(Api.Chapter c) {
        Intent i = new Intent(this, ReaderActivity.class);
        i.putExtra("local_dir", new File(new File(Downloader.rootDir(this),
                Downloader.safe(comicName)), Downloader.safe(c.name)).getAbsolutePath());
        i.putExtra("title", comicName + " · " + c.name);
        i.putExtra("comic_name", comicName);
        i.putExtra("cover", cover);
        i.putExtra("chapter_name", c.name);
        startActivity(i);
    }

    // ------------------------------------------------------------ 章节网格

    /**
     * 【v2.0】按 group 聚合章节下标，并刷新「单行本」入口按钮。
     * 默认分组不算"单行本入口"（它本就是主线章节）。
     */
    private void rebuildGroupIndex() {
        groupIndex.clear();
        for (int i = 0; i < chapters.size(); i++) {
            Api.Chapter c = chapters.get(i);
            String g = (c.group == null || c.group.isEmpty()) ? "默认" : c.group;
            List<Integer> ids = groupIndex.get(g);
            if (ids == null) {
                ids = new ArrayList<Integer>();
                groupIndex.put(g, ids);
            }
            ids.add(i);
        }
        if (groupBtn == null) return;
        // 找出非默认分组（用 Api.isDefaultGroup 统一识别「默認/默认/Default」）
        List<String> others = new ArrayList<String>();
        for (String g : groupIndex.keySet()) {
            if (!Api.isDefaultGroup(g) && groupIndex.get(g) != null && !groupIndex.get(g).isEmpty()) {
                others.add(g);
            }
        }
        if (others.isEmpty()) {
            groupBtn.setVisibility(View.GONE);
            return;
        }
        groupBtn.setVisibility(View.VISIBLE);
        groupBtn.setText(others.get(0) + " (" + groupIndex.get(others.get(0)).size() + ")");
    }

    /**
     * 【v2.0】分组入口：弹出分组列表供用户选择，再展示该组章节。
     * 这样即使折叠状态只显示前 20 章，用户也能直达单行本等分组。
     */
    private void showGroupPicker() {
        if (groupIndex.isEmpty()) rebuildGroupIndex();
        final List<String> groups = new ArrayList<String>();
        for (String g : groupIndex.keySet()) {
            if (!Api.isDefaultGroup(g) && !groupIndex.get(g).isEmpty()) groups.add(g);
        }
        if (groups.isEmpty()) {
            Toast.makeText(this, "本书暂无单行本/番外分组", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] labels = new String[groups.size()];
        for (int i = 0; i < groups.size(); i++) {
            labels[i] = groups.get(i) + "（" + groupIndex.get(groups.get(i)).size() + " 章）";
        }
        new AlertDialog.Builder(this)
                .setTitle("选择分组")
                .setItems(labels, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        showGroupChapters(groups.get(which));
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 展示某个分组的章节列表（点击章节点章节菜单） */
    private void showGroupChapters(final String group) {
        final List<Integer> ids = groupIndex.get(group);
        if (ids == null || ids.isEmpty()) return;
        String[] names = new String[ids.size()];
        for (int i = 0; i < ids.size(); i++) {
            Api.Chapter c = chapters.get(ids.get(i));
            int local = localMap.containsKey(c.uuid) ? localMap.get(c.uuid) : 0;
            names[i] = (local > 0 ? "✓ " : "") + c.name;
        }
        new AlertDialog.Builder(this)
                .setTitle(group + "（" + ids.size() + " 章）")
                .setItems(names, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        if (which >= 0 && which < ids.size()) showChapterMenu(ids.get(which));
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    /**
     * 渲染行模型。
     * 【v1.8】章节按分组（默认 / 单行本 / 番外篇 …）分区展示，
     * 行分为两种：分组标题行、章节胶囊行。
     */
    private static class Row {
        /** 0=分组标题  1=章节胶囊 */
        int type;
        /** 分组名 */
        String group = "";
        /** 该行第一个章节在 chapters 中的下标 */
        int start;
        /** 该行的章节数（分组标题行为 0） */
        int count;
    }

    private static final int ROW_GROUP = 0;
    private static final int ROW_CHIPS = 1;

    private final List<Row> rows = new ArrayList<>();

    /**
     * 依据当前章节列表与分组信息重建行模型。
     * 折叠状态下只显示前 COLLAPSED_COUNT 章。
     */
    private void rebuildRows() {
        rows.clear();
        int n = visibleCount();
        if (n <= 0) return;
        int c = cols();
        int i = 0;
        while (i < n) {
            String g = chapters.get(i).group;
            if (g == null || g.isEmpty()) g = "默认";
            int j = i;
            while (j < n && g.equals(chapters.get(j).group)) j++;
            // 分组标题行
            Row hr = new Row();
            hr.type = ROW_GROUP;
            hr.group = g;
            hr.start = i;
            hr.count = j - i;
            rows.add(hr);
            // 章节胶囊行
            for (int k = i; k < j; k += c) {
                Row r = new Row();
                r.type = ROW_CHIPS;
                r.group = g;
                r.start = k;
                r.count = Math.min(c, j - k);
                rows.add(r);
            }
            i = j;
        }
    }

    /** 当前列数（与适配器一致） */
    private int cols() { return Ui.chipColumns(this); }

    class ChapterGridAdapter extends BaseAdapter {
        /** 每行胶囊数：手机 2 列，平板 3-4 列（按宽度自适应） */
        private int cols() { return Ui.chipColumns(ComicDetailActivity.this); }

        public int getCount() { return rows.size(); }

        // 【v2.1】两种行必须声明不同类型，避免 ListView 回收时
        // 分组标题行与胶囊行互相复用导致章节缺失/错位。
        @Override
        public int getViewTypeCount() { return 2; }

        @Override
        public int getItemViewType(int position) {
            if (position < 0 || position >= rows.size()) return 1;
            return rows.get(position).type == ROW_GROUP ? 0 : 1;
        }

        public Object getItem(int row) { return rows.get(row); }
        public long getItemId(int row) { return row; }

        public View getView(int row, View cv, ViewGroup parent) {
            final Row rm = rows.get(row);
            if (rm.type == ROW_GROUP) {
                return buildGroupRow(rm, cv);
            }
            return buildChipsRow(rm, cv);
        }

        /** 分组标题行 */
        private View buildGroupRow(Row rm, View cv) {
            LinearLayout box = (LinearLayout) cv;
            // 【v2.1】兜底：复用到的 View 若不是标题行则重建
            if (box != null && box.findViewWithTag("gt") == null) box = null;
            TextView tv;
            if (box == null) {
                box = Ui.vertical(ComicDetailActivity.this);
                box.setBackgroundColor(Ui.BG);
                box.setPadding(Ui.dp(ComicDetailActivity.this, 4),
                        Ui.dp(ComicDetailActivity.this, 12),
                        Ui.dp(ComicDetailActivity.this, 4),
                        Ui.dp(ComicDetailActivity.this, 4));
                LinearLayout line = Ui.horizontal(ComicDetailActivity.this);
                line.setGravity(Gravity.CENTER_VERTICAL);
                TextView title = Ui.text(ComicDetailActivity.this, "", 13.5f, Ui.TEXT, true);
                title.setTag("gt");
                line.addView(title);
                TextView cnt = Ui.text(ComicDetailActivity.this, "", 11.5f, Ui.TEXT2, false);
                cnt.setTag("gc");
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                clp.leftMargin = Ui.dp(ComicDetailActivity.this, 8);
                line.addView(cnt, clp);
                box.addView(line);
                cv = box;
            }
            ((TextView) box.findViewWithTag("gt")).setText(rm.group);
            ((TextView) box.findViewWithTag("gc")).setText(rm.count + " 章" + "  ›");
            // 【v2.0】点击分组标题 → 打开该分组章节列表（单行本等）
            final String g = rm.group;
            box.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    if (groupIndex.containsKey(g)) showGroupChapters(g);
                }
            });
            return box;
        }

        private View buildChipsRow(Row rm, View cv) {
            final int nCols = cols();
            LinearLayout line;
            TextView[] chips;
            if (cv == null) {
                line = Ui.horizontal(ComicDetailActivity.this);
                line.setPadding(0, Ui.dp(ComicDetailActivity.this, 3), 0, Ui.dp(ComicDetailActivity.this, 3));
                line.setBackgroundColor(Ui.BG);
                chips = new TextView[nCols];
                for (int k = 0; k < nCols; k++) {
                    TextView t = Ui.text(ComicDetailActivity.this, "", 13, Ui.TEXT, false);
                    t.setGravity(Gravity.CENTER);
                    t.setSingleLine(true);
                    t.setPadding(Ui.dp(ComicDetailActivity.this, 8), Ui.dp(ComicDetailActivity.this, 12),
                            Ui.dp(ComicDetailActivity.this, 8), Ui.dp(ComicDetailActivity.this, 12));
                    t.setBackground(Ui.round(Color.parseColor("#F2F3F8"), 12, ComicDetailActivity.this));
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                            ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                    lp.leftMargin = Ui.dp(ComicDetailActivity.this, 4);
                    lp.rightMargin = Ui.dp(ComicDetailActivity.this, 4);
                    line.addView(t, lp);
                    chips[k] = t;
                }
                line.setTag(chips);
                cv = line;
            } else {
                line = (LinearLayout) cv;
                chips = (TextView[]) line.getTag();
                if (chips == null || chips.length != nCols) {
                    // 列数变化（旋转/改宽度）：重建行
                    line.removeAllViews();
                    chips = new TextView[nCols];
                    for (int k = 0; k < nCols; k++) {
                        TextView t = Ui.text(ComicDetailActivity.this, "", 13, Ui.TEXT, false);
                        t.setGravity(Gravity.CENTER);
                        t.setSingleLine(true);
                        t.setPadding(Ui.dp(ComicDetailActivity.this, 8),
                                Ui.dp(ComicDetailActivity.this, 12),
                                Ui.dp(ComicDetailActivity.this, 8),
                                Ui.dp(ComicDetailActivity.this, 12));
                        t.setBackground(Ui.round(Color.parseColor("#F2F3F8"), 12,
                                ComicDetailActivity.this));
                        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                        lp.leftMargin = Ui.dp(ComicDetailActivity.this, 4);
                        lp.rightMargin = Ui.dp(ComicDetailActivity.this, 4);
                        line.addView(t, lp);
                        chips[k] = t;
                    }
                    line.setTag(chips);
                }
            }

            for (int k = 0; k < nCols; k++) {
                // 【v1.8】章节下标由行模型的 start 推导（分组标题行会占用行号，
                //   不能再用 row * nCols + k）
                final int idx = rm.start + k;
                TextView t = chips[k];
                if (k >= rm.count || idx >= visibleCount()) {
                    t.setVisibility(View.INVISIBLE);
                    t.setOnClickListener(null);
                    continue;
                }
                t.setVisibility(View.VISIBLE);
                Api.Chapter c = chapters.get(idx);
                boolean done = localMap.containsKey(c.uuid);
                // 【v2.3】R5 在线来源 + R4 目标章节高亮
                boolean current = c.name.equals(Prefs.lastChapter(
                        ComicDetailActivity.this, comicName, Prefs.SRC_ONLINE))
                        || (targetChapterIndex >= 0 && targetChapterIndex < chapters.size()
                            && c.name.equals(chapters.get(targetChapterIndex).name));
                boolean picked = selected.contains(idx);
                if (picked) {
                    t.setText("✓ " + c.name);
                    t.setTextColor(Color.WHITE);
                    t.setBackground(Ui.round(Ui.PRIMARY, 12, ComicDetailActivity.this));
                    t.setTypeface(null, Typeface.BOLD);
                } else {
                String prefix = done ? "✓ " : (current ? "▶ " : "");
                t.setText(prefix + c.name);
                if (done) {
                    t.setTextColor(Color.parseColor("#7A8296"));
                    t.setBackground(Ui.round(Color.parseColor("#EBEDF4"), 12, ComicDetailActivity.this));
                    t.setTypeface(null, Typeface.NORMAL);
                } else if (current) {
                    t.setTextColor(Ui.PRIMARY);
                    t.setBackground(Ui.roundStroke(Color.parseColor("#FFFFFF"), 12,
                            Color.parseColor("#B9B0FF"), ComicDetailActivity.this));
                    t.setTypeface(null, Typeface.BOLD);
                } else {
                    t.setTextColor(Ui.TEXT);
                    t.setBackground(Ui.round(Color.parseColor("#F2F3F8"), 12, ComicDetailActivity.this));
                    t.setTypeface(null, Typeface.NORMAL);
                }
                }
                t.setOnClickListener(new View.OnClickListener() {
                    public void onClick(View v) {
                        if (selectMode) {
                            if (selected.contains(idx)) selected.remove(idx);
                            else selected.add(idx);
                            updateSelectUi();
                            adapter.notifyDataSetChanged();
                        } else {
                            showChapterMenu(idx);
                        }
                    }
                });
            }
            return cv;
        }
    }
}
