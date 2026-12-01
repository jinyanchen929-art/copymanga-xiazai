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
import java.util.List;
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

    private ChapterGridAdapter adapter;
    private TextView statusLine, expandFoot, progView;
    /** 勾选模式：选择要删除的章节 */
    private boolean selectMode = false;
    private final java.util.Set<Integer> selected = new java.util.HashSet<>();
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
                if (selected.size() == chapters.size()) selected.clear();
                else for (int i = 0; i < chapters.size(); i++) selected.add(i);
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

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // 章节列数随宽度变化 → 重建适配器视图
        if (adapter != null) adapter.notifyDataSetChanged();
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
                        Arrays.sort(subs);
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
                ui.post(new Runnable() {
                    public void run() {
                        chapters.clear();
                        chapters.addAll(chs);
                        counts.clear();
                        counts.addAll(cs);
                        coverFile = cover;
                        if (coverView != null && cover != null && !cover.isEmpty()) {
                            ImgLoader.load("file:" + cover, coverView);
                        }
                        adapter.notifyDataSetChanged();
                        int total = 0;
                        for (int n : counts) total += n;
                        statusLine.setText(chapters.size() + " 章 · " + total + " 张");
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
            Arrays.sort(chs);
            for (File ch : chs) {
                if (!ch.isDirectory()) continue;
                File[] imgs = ch.listFiles();
                if (imgs == null) continue;
                Arrays.sort(imgs);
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
            if (!chapters.isEmpty())
                statusLine.setText(chapters.size() + " 章 · 点章节开始阅读");
        }
    }

    /** 删除勾选的章节 */
    private void deleteSelected() {
        if (selected.isEmpty()) {
            Toast.makeText(this, "请先勾选要删除的章节", Toast.LENGTH_SHORT).show();
            return;
        }
        final List<Integer> idxs = new ArrayList<>(selected);
        new android.app.AlertDialog.Builder(this)
                .setTitle("删除确认")
                .setMessage("将删除 " + idxs.size() + " 章的本地文件，不可恢复。")
                .setPositiveButton("删除", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        int n = 0;
                        for (int i : idxs) {
                            if (i < 0 || i >= chapters.size()) continue;
                            File dir = new File(new File(Downloader.rootDir(LocalDetailActivity.this),
                                    Downloader.safe(comicName)), Downloader.safe(chapters.get(i)));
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

    /** 章节胶囊网格 */
    class ChapterGridAdapter extends BaseAdapter {
        /** 每行胶囊数：手机 2 列，平板 3-4 列（按宽度自适应） */
        private int cols() { return Ui.chipColumns(LocalDetailActivity.this); }

        public int getCount() {
            int c = cols();
            return (visibleCount() + c - 1) / c;
        }

        public Object getItem(int i) { return chapters.get(i * cols()); }
        public long getItemId(int i) { return i; }

        public View getView(int row, View cv, ViewGroup parent) {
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
                final int idx = row * nCols + k;
                TextView t = chips[k];
                if (idx >= visibleCount()) {
                    t.setVisibility(View.INVISIBLE);
                    t.setOnClickListener(null);
                    continue;
                }
                t.setVisibility(View.VISIBLE);
                String name = chapters.get(idx);
                boolean current = name.equals(Prefs.lastChapter(LocalDetailActivity.this, comicName));
                boolean picked = selected.contains(idx);
                if (picked) {
                    t.setText("✓ " + name);
                    t.setTextColor(Color.WHITE);
                    t.setBackground(Ui.round(Color.parseColor("#C62828"), 12, LocalDetailActivity.this));
                    t.setTypeface(null, Typeface.BOLD);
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
                        if (!selectMode) {
                            selected.clear();
                            selected.add(idx);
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
                            if (selected.contains(idx)) selected.remove(idx);
                            else selected.add(idx);
                            updateSelectUi();
                            adapter.notifyDataSetChanged();
                        } else {
                            openChapter(idx, false);
                        }
                    }
                });
            }
            return cv;
        }
    }
}
