package com.copymanga.mobile;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 本地漫画详情（已下载）：与在线详情同款视觉（白卡片 + 两列章节胶囊），
 * 点击章节直接进入本地阅读；顶部「继续阅读」直接跳到上次读到的章节。
 */
public class LocalDetailActivity extends Activity {

    private static final int COLLAPSED_COUNT = 20;

    private final ExecutorService net = Executors.newFixedThreadPool(1);
    private final Handler ui = new Handler(Looper.getMainLooper());

    private String comicName;
    private final List<String> chapters = new ArrayList<>();
    private final List<Integer> counts = new ArrayList<>();
    private String coverFile = "";
    private boolean expanded = false;

    // ---------------- 【v1.8】本地 / 在线章节同步 ----------------
    /**
     * 统一的章节条目：本地与在线合并后的展示单元。
     * name   = 章节名（本地目录名 / 在线章节名）
     * group  = 所属分组（默认 / 单行本 / 番外篇 …），本地独有章节为"本地"
     * count  = 本地已下载图片数（0 = 未下载）
     * uuid   = 在线章节 uuid（未下载或本地独有时可能为空）
     * online = 是否在在线章节列表中存在
     */
    private static class Item {
        String name = "";
        String group = "";
        int count = 0;
        String uuid = "";
        boolean online = false;
    }

    private final List<Item> items = new ArrayList<>();
    /** 在线章节（按分组顺序），用于与本地对齐 */
    private final List<Api.Chapter> onlineChapters = new ArrayList<>();
    /** 在线章节名 → uuid */
    private final Map<String, String> onlineUuid = new HashMap<>();
    /** 在线章节名 → 分组名 */
    private final Map<String, String> onlineGroup = new HashMap<>();
    /** 渲染行模型（分组标题行 + 章节行） */
    private final List<LocalRow> rows = new ArrayList<>();

    private static class LocalRow {
        int type;          // 0=分组标题 1=章节
        String group = "";
        int start;         // 该行第一个条目在 items 中的下标
        int count;         // 该行条目数
    }

    private ChapterGridAdapter adapter;
    private TextView statusLine, expandFoot, progView;
    /** 勾选模式：选择要删除的章节 */
    private boolean selectMode = false;
    /** 【v1.8】勾选改用章节名索引，避免在线/本地合并后顺序变化导致错位 */
    private final java.util.Set<String> selected = new java.util.HashSet<>();
    private Button delBtn, pickBtn;
    private ImageView coverView;
    private ListView list;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        ImgLoader.init(getApplicationContext());
        comicName = getIntent().getStringExtra("comic_name");
        if (comicName == null) comicName = "";
        buildUi();
        scan();
    }

    private void buildUi() {
        LinearLayout root = Ui.vertical(this);
        root.setBackgroundColor(Ui.BG);

        // 顶部栏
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
        TextView title = Ui.text(this, comicName, 15.5f, Ui.TEXT, true);
        title.setMaxLines(1);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = Ui.dp(this, 10);
        bar.addView(title, tlp);
        root.addView(bar);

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
        head.addView(buildHero());

        LinearLayout secRow = Ui.horizontal(this);
        secRow.setGravity(Gravity.CENTER_VERTICAL);
        secRow.setPadding(Ui.dp(this, 4), Ui.dp(this, 16), Ui.dp(this, 4), Ui.dp(this, 8));
        secRow.addView(Ui.text(this, "章节", 15, Ui.TEXT, true));
        statusLine = Ui.text(this, "扫描中…", 11.5f, Ui.TEXT2, false);
        statusLine.setGravity(Gravity.END);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        secRow.addView(statusLine, slp);
        head.addView(secRow);

        expandFoot = Ui.text(this, "", 12.5f, Ui.PRIMARY, true);
        expandFoot.setGravity(Gravity.CENTER);
        expandFoot.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 22));
        expandFoot.setVisibility(View.GONE);
        expandFoot.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                expanded = !expanded;
                // 【v2.1】必须先按新的可见数量重建行模型，
                // 否则 rows 仍是折叠时的 10 行 → 展开后只看到顶部部分内容
                rebuildRows();
                adapter.notifyDataSetChanged();
                updateExpandFoot();
                // 展开后滚回顶部，避免停留在旧的中间位置看不到新增内容
                if (expanded) list.setSelection(0);
            }
        });

        list.addHeaderView(head, null, false);
        list.addFooterView(expandFoot, null, false);
        list.setAdapter(adapter);
        root.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
    }

    private View buildHero() {
        LinearLayout card = Ui.vertical(this);
        card.setBackground(Ui.round(Ui.CARD, 16, this));
        card.setPadding(Ui.dp(this, 14), Ui.dp(this, 14), Ui.dp(this, 14), Ui.dp(this, 14));

        LinearLayout top = Ui.horizontal(this);
        ImageView cv = new ImageView(this);
        cv.setLayoutParams(new LinearLayout.LayoutParams(Ui.dp(this, 96), Ui.dp(this, 128)));
        cv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        cv.setBackgroundResource(R.drawable.cover_bg);
        coverView = cv;
        top.addView(cv);

        LinearLayout info = Ui.vertical(this);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        ilp.leftMargin = Ui.dp(this, 14);
        info.setLayoutParams(ilp);
        TextView title = Ui.text(this, comicName, 16.5f, Ui.TEXT, true);
        title.setMaxLines(2);
        info.addView(title);
        TextView meta = Ui.text(this, "本地已下载", 12, Ui.TEXT2, false);
        meta.setPadding(0, Ui.dp(this, 6), 0, 0);
        info.addView(meta);
        TextView prog = Ui.text(this, "", 11.5f, Ui.PRIMARY, false);
        progView = prog;
        prog.setPadding(0, Ui.dp(this, 8), 0, 0);
        info.addView(prog);
        top.addView(info);
        card.addView(top);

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
            public void onClick(View v) { openChapter(resumeIndex(), true); }
        });

        Button first = new Button(this);
        first.setText("从第 1 章");
        first.setAllCaps(false);
        first.setTextSize(13.5f);
        first.setTextColor(Ui.PRIMARY);
        first.setBackgroundResource(R.drawable.btn_ghost);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(0, Ui.dp(this, 42), 1f);
        flp.leftMargin = Ui.dp(this, 10);
        btns.addView(first, flp);
        first.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { openChapter(0, false); }
        });

        delBtn = new Button(this);
        delBtn.setText("🗑 删除");
        delBtn.setAllCaps(false);
        delBtn.setTextSize(13.5f);
        delBtn.setTextColor(Color.parseColor("#C62828"));
        delBtn.setBackgroundResource(R.drawable.btn_ghost);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(0, Ui.dp(this, 42), 1f);
        dlp.leftMargin = Ui.dp(this, 8);
        btns.addView(delBtn, dlp);
        delBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { toggleSelectMode(); }
        });

        pickBtn = new Button(this);
        pickBtn.setText("☑ 全选");
        pickBtn.setAllCaps(false);
        pickBtn.setTextSize(13.5f);
        pickBtn.setTextColor(Color.parseColor("#C62828"));
        pickBtn.setBackgroundResource(R.drawable.btn_ghost);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(0, Ui.dp(this, 42), 1f);
        plp.leftMargin = Ui.dp(this, 8);
        btns.addView(pickBtn, plp);
        pickBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (!selectMode) { toggleSelectMode(); return; }
                // 【v1.8】全选只针对**已下载**的章节（未下载的没有本地文件可删）
                if (selected.size() == chapters.size()) selected.clear();
                else for (String nm : chapters) selected.add(nm);
                updateSelectUi();
                adapter.notifyDataSetChanged();
            }
        });
        card.addView(btns);
        return card;
    }

    private int resumeIndex() {
        String last = Prefs.lastChapter(this, comicName);
        if (last != null && !last.isEmpty()) {
            for (int i = 0; i < chapters.size(); i++) {
                if (chapters.get(i).equals(last)) return i;
            }
        }
        return 0;
    }

    /**
     * 【v2.2】刷新阅读进度显示。
     *
     * 问题：从阅读器返回本页时，「上次读到」「继续阅读」和章节 ▶ 高亮
     *       仍停留在旧数据，必须退出本页重进才更新。
     * 原因：本页原先只在 onCreate 扫描一次，没有 onResume 刷新。
     * 方案：onResume 时只重读进度（不重新扫描磁盘），并刷新章节高亮。
     */
    private void refreshProgressUi() {
        TextView prog = progView;
        if (prog != null) {
            String last = Prefs.lastChapter(this, comicName);
            if (last != null && !last.isEmpty() && chapters.contains(last)) {
                int pg = Prefs.progressPage(this, comicName, last);
                int tt = Prefs.progressTotal(this, comicName, last);
                prog.setText("上次读到：" + last + "  " + (pg + 1) + "/" + Math.max(tt, 1));
            } else {
                prog.setText("还没有阅读记录");
            }
        }
        // 章节胶囊上的 ▶ 高亮依赖 lastChapter，必须重绘
        if (adapter != null) adapter.notifyDataSetChanged();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 【v2.2】从阅读器返回 → 实时刷新进度与高亮（首次 onCreate 后也会执行一次）
        refreshProgressUi();
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // 章节列数随宽度变化 → 行模型需按新列数重建
        if (adapter != null) {
            rebuildRows();
            adapter.notifyDataSetChanged();
        }
    }

    private void scan() {
        net.execute(new Runnable() {
            public void run() {
                final List<String> chs = new ArrayList<>();
                final List<Integer> cs = new ArrayList<>();
                final String cover = findCover();
                try {
                    File dir = new File(Downloader.rootDir(LocalDetailActivity.this),
                            Downloader.safe(comicName));
                    File[] subs = dir.listFiles();
                    if (subs != null) {
                        // 【v1.9】章节目录自然排序：第09話 < 第10話 < 第100話
                        NaturalSort.sort(subs);
                        for (File f : subs) {
                            if (!f.isDirectory()) continue;
                            int n = 0;
                            File[] imgs = f.listFiles();
                            if (imgs != null) {
                                for (File im : imgs) {
                                    String lf = im.getName().toLowerCase();
                                    if (lf.endsWith(".jpg") || lf.endsWith(".jpeg")
                                            || lf.endsWith(".png") || lf.endsWith(".webp")) n++;
                                }
                            }
                            if (n > 0) {
                                chs.add(f.getName());
                                cs.add(n);
                            }
                        }
                    }
                } catch (Exception ignored) {
                }

                // ---------------- 【v1.8】拉取在线章节，与本地合并 ----------------
                // 目的：本地页与在线页展示同一份章节结构（分组一致），
                //       本地已下载的标 ✓，未下载的灰显可点击去下载。
                final List<Api.Chapter> onl = new ArrayList<>();
                final Map<String, String> onlUuid = new HashMap<>();
                final Map<String, String> onlGroup = new HashMap<>();
                String pw = getIntent().getStringExtra("pw");
                if (pw == null) pw = "";
                if (!pw.isEmpty()) {
                    try {
                        List<Api.Chapter> got = Prefs.getApi(LocalDetailActivity.this).chapters(pw);
                        for (Api.Chapter c : got) {
                            onl.add(c);
                            onlUuid.put(c.name, c.uuid);
                            onlGroup.put(c.name, c.group == null || c.group.isEmpty() ? "默认" : c.group);
                        }
                    } catch (Exception ignored) {
                    }
                }

                ui.post(new Runnable() {
                    public void run() {
                        chapters.clear();
                        chapters.addAll(chs);
                        counts.clear();
                        counts.addAll(cs);
                        onlineChapters.clear();
                        onlineChapters.addAll(onl);
                        onlineUuid.clear();
                        onlineUuid.putAll(onlUuid);
                        onlineGroup.clear();
                        onlineGroup.putAll(onlGroup);
                        mergeItems();
                        coverFile = cover;
                        if (coverView != null && cover != null && !cover.isEmpty()) {
                            ImgLoader.load("file:" + cover, coverView);
                        }
                        adapter.notifyDataSetChanged();
                        int total = 0;
                        for (int n : counts) total += n;
                        statusLine.setText(summaryText(total));
                        updateSelectUi();
                        TextView prog = progView;
                        if (prog != null) {
                            String last = Prefs.lastChapter(LocalDetailActivity.this, comicName);
                            if (last != null && !last.isEmpty() && chapters.contains(last)) {
                                int pg = Prefs.progressPage(LocalDetailActivity.this, comicName, last);
                                int tt = Prefs.progressTotal(LocalDetailActivity.this, comicName, last);
                                prog.setText("上次读到：" + last + "  " + (pg + 1) + "/" + Math.max(tt, 1));
                            } else {
                                prog.setText("还没有阅读记录");
                            }
                        }
                        updateExpandFoot();
                    }
                });
            }
        });
    }

    private String findCover() {
        try {
            File dir = new File(Downloader.rootDir(this), Downloader.safe(comicName));
            File[] chs = dir.listFiles();
            if (chs == null) return "";
            // 【v1.9】章节自然排序
            NaturalSort.sort(chs);
            for (File ch : chs) {
                if (!ch.isDirectory()) continue;
                File[] imgs = ch.listFiles();
                if (imgs == null) continue;
                // 【v1.9】页面自然排序（封面取第一张 = 真正的第一页）
                NaturalSort.sort(imgs);
                for (File f : imgs) {
                    String lf = f.getName().toLowerCase();
                    if (lf.endsWith(".jpg") || lf.endsWith(".jpeg") || lf.endsWith(".png")
                            || lf.endsWith(".webp")) {
                        return f.getAbsolutePath();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    /**
     * 【v1.8】合并本地与在线章节为统一条目列表。
     *
     * 规则：
     *  - 以**在线章节顺序**为骨架（保证两端章节列表结构一致）；
     *  - 本地已下载的章节标 count>0，并挂上在线 uuid；
     *  - 在线有但本地没有的章节 count=0（灰显，可点击去下载）；
     *  - 本地独有（在线已下架）追加到末尾，分组记为「本地」。
     */
    private void mergeItems() {
        items.clear();
        java.util.Set<String> added = new java.util.HashSet<>();
        // ① 在线章节为骨架
        for (Api.Chapter c : onlineChapters) {
            Item it = new Item();
            it.name = c.name;
            it.group = (c.group == null || c.group.isEmpty()) ? "默认" : c.group;
            it.uuid = c.uuid;
            it.online = true;
            it.count = localCount(c.name);
            items.add(it);
            added.add(c.name);
        }
        // ② 本地独有章节追加
        for (int i = 0; i < chapters.size(); i++) {
            String nm = chapters.get(i);
            if (added.contains(nm)) continue;
            Item it = new Item();
            it.name = nm;
            it.group = "本地";
            it.count = counts.get(i);
            it.uuid = onlineUuid.containsKey(nm) ? onlineUuid.get(nm) : "";
            it.online = onlineUuid.containsKey(nm);
            items.add(it);
            added.add(nm);
        }
        rebuildRows();
    }

    /** 某章节的本地图片数 */
    private int localCount(String name) {
        for (int i = 0; i < chapters.size(); i++) {
            if (chapters.get(i).equals(name)) return counts.get(i);
        }
        return 0;
    }

    /** 状态行文案：本地已下载数 + 在线总数（totalImages<0 时不显示张数） */
    private String summaryText(int totalImages) {
        int dl = chapters.size();
        StringBuilder sb = new StringBuilder();
        if (onlineChapters.isEmpty()) {
            sb.append(dl).append(" 章");
            if (totalImages >= 0) sb.append(" · ").append(totalImages).append(" 张");
            return sb.toString();
        }
        int missing = onlineChapters.size() - dl;
        sb.append("已下载 ").append(dl).append(" 章");
        if (totalImages >= 0) sb.append(" · ").append(totalImages).append(" 张");
        if (missing > 0) sb.append(" · 未下载 ").append(missing);
        sb.append(" · 在线共 ").append(onlineChapters.size()).append(" 章");
        return sb.toString();
    }

    /** 依据 items 与分组重建行模型 */
    private void rebuildRows() {
        rows.clear();
        int n = visibleItems();
        if (n <= 0) return;
        int c = cols();
        int i = 0;
        while (i < n) {
            String g = items.get(i).group;
            if (g == null || g.isEmpty()) g = "默认";
            int j = i;
            while (j < n && g.equals(items.get(j).group)) j++;
            LocalRow hr = new LocalRow();
            hr.type = 0;
            hr.group = g;
            hr.start = i;
            hr.count = j - i;
            rows.add(hr);
            for (int k = i; k < j; k += c) {
                LocalRow r = new LocalRow();
                r.type = 1;
                r.group = g;
                r.start = k;
                r.count = Math.min(c, j - k);
                rows.add(r);
            }
            i = j;
        }
    }

    private int cols() { return Ui.chipColumns(this); }

    private void updateExpandFoot() {
        if (expandFoot == null) return;
        int n = items.size();
        if (n <= COLLAPSED_COUNT) {
            expandFoot.setVisibility(View.GONE);
            return;
        }
        expandFoot.setVisibility(View.VISIBLE);
        expandFoot.setText(expanded ? "▴ 收起" : ("▾ 显示全部 (" + n + ")"));
    }

    /** 【v1.8】当前可见条目数（本地 + 在线合并后的条目） */
    private int visibleItems() {
        return expanded ? items.size() : Math.min(items.size(), COLLAPSED_COUNT);
    }

    /** 兼容旧逻辑：可见的本地章节数 */
    private int visibleCount() {
        return expanded ? chapters.size() : Math.min(chapters.size(), COLLAPSED_COUNT);
    }

    /** 进入/退出勾选删除模式 */
    private void toggleSelectMode() {
        selectMode = !selectMode;
        if (!selectMode) selected.clear();
        updateSelectUi();
        adapter.notifyDataSetChanged();
    }

    private void updateSelectUi() {
        if (delBtn == null) return;
        if (selectMode) {
            delBtn.setText("删除选中 (" + selected.size() + ")");
            delBtn.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { deleteSelected(); }
            });
            pickBtn.setText("全选");
            statusLine.setText("已选 " + selected.size() + " 章 · 点章节切换选中");
        } else {
            delBtn.setText("🗑 删除");
            delBtn.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { toggleSelectMode(); }
            });
            pickBtn.setText("☑ 全选");
            if (!items.isEmpty()) statusLine.setText(summaryText(0));
        }
    }

    /** 删除勾选的章节（【v1.8】按章节名索引） */
    private void deleteSelected() {
        if (selected.isEmpty()) {
            Toast.makeText(this, "请先勾选要删除的章节", Toast.LENGTH_SHORT).show();
            return;
        }
        final List<String> names = new ArrayList<>(selected);
        new android.app.AlertDialog.Builder(this)
                .setTitle("删除确认")
                .setMessage("将删除 " + names.size() + " 章的本地文件，不可恢复。")
                .setPositiveButton("删除", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        int n = 0;
                        for (String nm : names) {
                            File dir = new File(new File(Downloader.rootDir(LocalDetailActivity.this),
                                    Downloader.safe(comicName)), Downloader.safe(nm));
                            if (deleteRec(dir)) n++;
                        }
                        Toast.makeText(LocalDetailActivity.this, "已删除 " + n + " 章",
                                Toast.LENGTH_SHORT).show();
                        selected.clear();
                        selectMode = false;
                        scan();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 递归删除 */
    private boolean deleteRec(File f) {
        if (f == null || !f.exists()) return false;
        if (f.isDirectory()) {
            File[] fs = f.listFiles();
            if (fs != null) for (File c : fs) deleteRec(c);
        }
        return f.delete();
    }

    /** 一键全部删除 */
    private void deleteAll() {
        if (chapters.isEmpty()) return;
        new android.app.AlertDialog.Builder(this)
                .setTitle("全部删除")
                .setMessage("将删除《" + comicName + "》的全部 " + chapters.size()
                        + " 章本地文件，不可恢复。")
                .setPositiveButton("全部删除", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        int n = 0;
                        for (String ch : chapters) {
                            File dir = new File(new File(Downloader.rootDir(LocalDetailActivity.this),
                                    Downloader.safe(comicName)), Downloader.safe(ch));
                            if (deleteRec(dir)) n++;
                        }
                        Toast.makeText(LocalDetailActivity.this, "已删除 " + n + " 章",
                                Toast.LENGTH_SHORT).show();
                        selected.clear();
                        selectMode = false;
                        scan();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void openChapter(int idx, boolean resume) {
        if (idx < 0 || idx >= chapters.size()) {
            Toast.makeText(this, "没有可读章节", Toast.LENGTH_SHORT).show();
            return;
        }
        String ch = chapters.get(idx);
        File dir = new File(new File(Downloader.rootDir(this), Downloader.safe(comicName)),
                Downloader.safe(ch));
        Intent i = new Intent(this, ReaderActivity.class);
        i.putExtra("local_dir", dir.getAbsolutePath());
        i.putExtra("comic_name", comicName);
        i.putExtra("chapter_name", ch);
        i.putExtra("title", comicName + " · " + ch);
        if (coverFile != null && !coverFile.isEmpty()) i.putExtra("cover", "file:" + coverFile);
        i.putExtra("index", idx);
        startActivity(i);
    }

    /** 【v1.8】按章节名打开（合并后顺序变化，下标不再可靠） */
    private void openChapterByName(String ch) {
        int idx = chapters.indexOf(ch);
        if (idx < 0) {
            Toast.makeText(this, "该章节尚未下载", Toast.LENGTH_SHORT).show();
            return;
        }
        File dir = new File(new File(Downloader.rootDir(this), Downloader.safe(comicName)),
                Downloader.safe(ch));
        Intent i = new Intent(this, ReaderActivity.class);
        i.putExtra("local_dir", dir.getAbsolutePath());
        i.putExtra("comic_name", comicName);
        i.putExtra("chapter_name", ch);
        i.putExtra("title", comicName + " · " + ch);
        if (coverFile != null && !coverFile.isEmpty()) i.putExtra("cover", "file:" + coverFile);
        i.putExtra("index", idx);
        startActivity(i);
    }

    /** 【v1.8】跳到在线详情页（用于下载未下载的章节） */
    private void openOnlineDetail(String chapterName) {
        String pw = getIntent().getStringExtra("pw");
        if (pw == null || pw.isEmpty()) {
            Toast.makeText(this, "缺少漫画标识，无法打开在线页", Toast.LENGTH_SHORT).show();
            return;
        }
        Intent i = new Intent(this, ComicDetailActivity.class);
        i.putExtra("name", comicName);
        i.putExtra("pw", pw);
        if (coverFile != null && !coverFile.isEmpty()) i.putExtra("cover", "file:" + coverFile);
        startActivity(i);
    }

    /** 章节胶囊网格（【v1.8】按分组分区展示，本地/在线状态同步） */
    class ChapterGridAdapter extends BaseAdapter {
        /** 每行胶囊数：手机 2 列，平板 3-4 列（按宽度自适应） */
        private int cols() { return Ui.chipColumns(LocalDetailActivity.this); }

        public int getCount() { return rows.size(); }

        // 【v2.1】两种行（分组标题 / 章节胶囊）必须声明不同类型，
        // 否则 ListView 回收时会把标题行的 View 复用给胶囊行（或反之），
        // 导致部分章节"消失"、标题空白、内容错位。
        @Override
        public int getViewTypeCount() { return 2; }

        @Override
        public int getItemViewType(int position) {
            if (position < 0 || position >= rows.size()) return 1;
            return rows.get(position).type == 0 ? 0 : 1;
        }

        public Object getItem(int i) { return rows.get(i); }
        public long getItemId(int i) { return i; }

        public View getView(int row, View cv, ViewGroup parent) {
            final LocalRow rm = rows.get(row);
            if (rm.type == 0) return buildGroupRow(rm, cv);
            return buildChipsRow(rm, cv);
        }

        /** 分组标题行 */
        private View buildGroupRow(LocalRow rm, View cv) {
            LinearLayout box = (LinearLayout) cv;
            // 【v2.1】兜底：若复用到的 View 不是分组标题行（无 gt 标记），重建
            if (box != null && box.findViewWithTag("gt") == null) box = null;
            if (box == null) {
                box = Ui.vertical(LocalDetailActivity.this);
                box.setBackgroundColor(Ui.BG);
                box.setPadding(Ui.dp(LocalDetailActivity.this, 4),
                        Ui.dp(LocalDetailActivity.this, 12),
                        Ui.dp(LocalDetailActivity.this, 4),
                        Ui.dp(LocalDetailActivity.this, 4));
                LinearLayout line = Ui.horizontal(LocalDetailActivity.this);
                line.setGravity(Gravity.CENTER_VERTICAL);
                TextView title = Ui.text(LocalDetailActivity.this, "", 13.5f, Ui.TEXT, true);
                title.setTag("gt");
                line.addView(title);
                TextView cnt = Ui.text(LocalDetailActivity.this, "", 11.5f, Ui.TEXT2, false);
                cnt.setTag("gc");
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                clp.leftMargin = Ui.dp(LocalDetailActivity.this, 8);
                line.addView(cnt, clp);
                box.addView(line);
                cv = box;
            }
            // 统计该组已下载数
            int dl = 0;
            for (int k = 0; k < rm.count; k++) {
                if (items.get(rm.start + k).count > 0) dl++;
            }
            ((TextView) box.findViewWithTag("gt")).setText(rm.group);
            ((TextView) box.findViewWithTag("gc")).setText(
                    rm.count + " 章" + (dl > 0 && dl < rm.count ? "（已下载 " + dl + "）" : ""));
            return box;
        }

        private View buildChipsRow(LocalRow rm, View cv) {
            final int nCols = cols();
            LinearLayout line;
            TextView[] chips;
            if (cv == null) {
                line = Ui.horizontal(LocalDetailActivity.this);
                line.setPadding(0, Ui.dp(LocalDetailActivity.this, 3), 0,
                        Ui.dp(LocalDetailActivity.this, 3));
                line.setBackgroundColor(Ui.BG);
                chips = new TextView[nCols];
                for (int k = 0; k < nCols; k++) {
                    TextView t = Ui.text(LocalDetailActivity.this, "", 13, Ui.TEXT, false);
                    t.setGravity(Gravity.CENTER);
                    t.setSingleLine(true);
                    t.setPadding(Ui.dp(LocalDetailActivity.this, 8), Ui.dp(LocalDetailActivity.this, 12),
                            Ui.dp(LocalDetailActivity.this, 8), Ui.dp(LocalDetailActivity.this, 12));
                    t.setBackground(Ui.round(Color.parseColor("#F2F3F8"), 12, LocalDetailActivity.this));
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                            ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                    lp.leftMargin = Ui.dp(LocalDetailActivity.this, 4);
                    lp.rightMargin = Ui.dp(LocalDetailActivity.this, 4);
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
                        TextView t = Ui.text(LocalDetailActivity.this, "", 13, Ui.TEXT, false);
                        t.setGravity(Gravity.CENTER);
                        t.setSingleLine(true);
                        t.setPadding(Ui.dp(LocalDetailActivity.this, 8),
                                Ui.dp(LocalDetailActivity.this, 12),
                                Ui.dp(LocalDetailActivity.this, 8),
                                Ui.dp(LocalDetailActivity.this, 12));
                        t.setBackground(Ui.round(Color.parseColor("#F2F3F8"), 12,
                                LocalDetailActivity.this));
                        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                        lp.leftMargin = Ui.dp(LocalDetailActivity.this, 4);
                        lp.rightMargin = Ui.dp(LocalDetailActivity.this, 4);
                        line.addView(t, lp);
                        chips[k] = t;
                    }
                    line.setTag(chips);
                }
            }

            for (int k = 0; k < nCols; k++) {
                // 【v1.8】条目下标由行模型的 start 推导（分组标题行占用行号）
                final int idx = rm.start + k;
                final String name = (k < rm.count && idx < items.size())
                        ? items.get(idx).name : "";
                final int dlCount = (k < rm.count && idx < items.size())
                        ? items.get(idx).count : 0;
                final boolean hasLocal = dlCount > 0;
                TextView t = chips[k];
                if (name.isEmpty()) {
                    t.setVisibility(View.INVISIBLE);
                    t.setOnClickListener(null);
                    t.setOnLongClickListener(null);
                    continue;
                }
                t.setVisibility(View.VISIBLE);
                boolean current = name.equals(Prefs.lastChapter(LocalDetailActivity.this, comicName));
                boolean picked = selected.contains(name);
                if (picked) {
                    t.setText("✓ " + name);
                    t.setTextColor(Color.WHITE);
                    t.setBackground(Ui.round(Color.parseColor("#C62828"), 12, LocalDetailActivity.this));
                    t.setTypeface(null, Typeface.BOLD);
                } else if (!hasLocal) {
                    // 【v1.8】在线有但本地未下载 → 灰显，点击去下载
                    t.setText(name);
                    t.setTextColor(Color.parseColor("#AEB4C2"));
                    t.setBackground(Ui.roundStroke(Color.parseColor("#FFFFFF"), 12,
                            Color.parseColor("#DFE3EC"), LocalDetailActivity.this));
                    t.setTypeface(null, Typeface.NORMAL);
                } else {
                    t.setText((current ? "▶ " : "") + name);
                if (current) {
                    t.setTextColor(Ui.PRIMARY);
                    t.setBackground(Ui.roundStroke(Color.parseColor("#FFFFFF"), 12,
                            Color.parseColor("#B9B0FF"), LocalDetailActivity.this));
                    t.setTypeface(null, Typeface.BOLD);
                } else {
                    t.setTextColor(Ui.TEXT);
                    t.setBackground(Ui.round(Color.parseColor("#F2F3F8"), 12, LocalDetailActivity.this));
                    t.setTypeface(null, Typeface.NORMAL);
                }
                }
                t.setOnLongClickListener(new View.OnLongClickListener() {
                    public boolean onLongClick(View v) {
                        if (!selectMode && hasLocal) {
                            selected.clear();
                            selected.add(name);
                            selectMode = true;
                            updateSelectUi();
                            adapter.notifyDataSetChanged();
                            Toast.makeText(LocalDetailActivity.this, "已进入选择模式，可勾选后删除",
                                    Toast.LENGTH_SHORT).show();
                        }
                        return true;
                    }
                });
                t.setOnClickListener(new View.OnClickListener() {
                    public void onClick(View v) {
                        if (selectMode) {
                            if (!hasLocal) return;
                            if (selected.contains(name)) selected.remove(name);
                            else selected.add(name);
                            updateSelectUi();
                            adapter.notifyDataSetChanged();
                        } else if (hasLocal) {
                            openChapterByName(name);
                        } else {
                            // 未下载 → 提示并跳到在线详情页下载
                            Toast.makeText(LocalDetailActivity.this,
                                    "「" + name + "」尚未下载，可到在线详情页下载",
                                    Toast.LENGTH_SHORT).show();
                            openOnlineDetail(name);
                        }
                    }
                });
            }
            return cv;
        }
    }
}
