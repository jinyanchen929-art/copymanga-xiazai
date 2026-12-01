package com.copymanga.mobile;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Color;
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
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 漫画详情：封面信息 + 章节列表 + 下载 */
public class ComicDetailActivity extends Activity {

    private final ExecutorService net = Executors.newFixedThreadPool(2);
    private final Handler ui = new Handler(Looper.getMainLooper());

    private String comicName, pw, cover, author, status, brief;
    private final List<Api.Chapter> chapters = new ArrayList<>();
    private ChapterAdapter adapter;
    private TextView statusLine;
    private ListView list;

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
        buildUi();
        loadChapters();
    }

    private void buildUi() {
        LinearLayout root = Ui.vertical(this);
        root.setBackgroundColor(Ui.BG);

        // 顶部栏
        LinearLayout bar = Ui.horizontal(this);
        bar.setBackgroundColor(Ui.PRIMARY);
        bar.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10));
        bar.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = Ui.text(this, "←", 22, Color.WHITE, true);
        back.setPadding(Ui.dp(this, 6), 0, Ui.dp(this, 12), 0);
        back.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { finish(); }
        });
        bar.addView(back);
        bar.addView(Ui.text(this, comicName == null ? "" : comicName, 16, Color.WHITE, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(bar);

        list = new ListView(this);
        list.setDivider(null);
        list.setDividerHeight(Ui.dp(this, 1));
        list.setBackgroundColor(Ui.BG);
        adapter = new ChapterAdapter();

        // 头部
        LinearLayout head = Ui.vertical(this);
        head.setBackgroundColor(Ui.CARD);
        head.setPadding(Ui.dp(this, 16), Ui.dp(this, 14), Ui.dp(this, 16), Ui.dp(this, 12));

        LinearLayout top = Ui.horizontal(this);
        ImageView cv = new ImageView(this);
        cv.setLayoutParams(new LinearLayout.LayoutParams(Ui.dp(this, 104), Ui.dp(this, 140)));
        cv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        cv.setBackgroundResource(R.drawable.cover_bg);
        ImgLoader.load(cover, cv);
        top.addView(cv);

        LinearLayout info = Ui.vertical(this);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        ilp.leftMargin = Ui.dp(this, 14);
        info.setLayoutParams(ilp);
        TextView title = Ui.text(this, comicName == null ? "" : comicName, 17, Ui.TEXT, true);
        title.setMaxLines(2);
        info.addView(title);
        TextView au = Ui.text(this, "作者：" + (author == null || author.isEmpty() ? "佚名" : author),
                12, Ui.TEXT2, false);
        au.setPadding(0, Ui.dp(this, 6), 0, 0);
        info.addView(au);
        if (status != null && !status.isEmpty()) {
            TextView st = Ui.text(this, status, 11, Ui.PRIMARY, true);
            st.setPadding(Ui.dp(this, 8), Ui.dp(this, 3), Ui.dp(this, 8), Ui.dp(this, 3));
            st.setBackground(Ui.round(Color.parseColor("#EEE9FF"), 8, this));
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            slp.topMargin = Ui.dp(this, 8);
            info.addView(st, slp);
        }
        statusLine = Ui.text(this, "章节加载中…", 12, Ui.TEXT2, false);
        statusLine.setPadding(0, Ui.dp(this, 8), 0, 0);
        info.addView(statusLine);
        top.addView(info);
        head.addView(top);

        if (brief != null && !brief.isEmpty()) {
            TextView br = Ui.text(this, brief, 12, Ui.TEXT2, false);
            br.setMaxLines(4);
            br.setLineSpacing(Ui.dp(this, 2), 1f);
            br.setPadding(0, Ui.dp(this, 10), 0, 0);
            head.addView(br);
        }

        // 操作按钮
        LinearLayout btns = Ui.horizontal(this);
        btns.setPadding(0, Ui.dp(this, 12), 0, 0);

        Button dlAll = new Button(this);
        dlAll.setText("⬇ 下载全部");
        dlAll.setAllCaps(false);
        dlAll.setTextSize(13.5f);
        dlAll.setTextColor(Color.WHITE);
        dlAll.setBackgroundResource(R.drawable.btn_primary);
        btns.addView(dlAll, new LinearLayout.LayoutParams(0, Ui.dp(this, 42), 1f));
        dlAll.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { downloadFrom(0); }
        });

        Button read = new Button(this);
        read.setText("📖 开始阅读");
        read.setAllCaps(false);
        read.setTextSize(13.5f);
        read.setTextColor(Ui.PRIMARY);
        read.setBackgroundResource(R.drawable.btn_ghost);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(0, Ui.dp(this, 42), 1f);
        rlp.leftMargin = Ui.dp(this, 10);
        btns.addView(read, rlp);
        read.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (chapters.isEmpty()) { Toast.makeText(ComicDetailActivity.this, "章节还没加载完",
                        Toast.LENGTH_SHORT).show(); return; }
                openReader(0);
            }
        });
        head.addView(btns);

        list.addHeaderView(head, null, false);
        list.setAdapter(adapter);
        root.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        list.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            public void onItemClick(AdapterView<?> p, View v, int pos, long id) {
                int idx = pos - 1;
                if (idx < 0 || idx >= chapters.size()) return;
                showChapterMenu(idx);
            }
        });
        setContentView(root);
    }

    private void loadChapters() {
        net.execute(new Runnable() {
            public void run() {
                try {
                    Api api = Prefs.getApi(ComicDetailActivity.this);
                    final List<Api.Chapter> chs = api.chapters(pw);
                    ui.post(new Runnable() {
                        public void run() {
                            chapters.clear();
                            chapters.addAll(chs);
                            adapter.notifyDataSetChanged();
                            statusLine.setText(chs.size() + " 章 · 点击章节可阅读或下载");
                        }
                    });
                } catch (Exception e) {
                    final String m = String.valueOf(e.getMessage());
                    ui.post(new Runnable() {
                        public void run() { statusLine.setText("章节加载失败：" + m); }
                    });
                }
            }
        });
    }

    private int localCount(Api.Chapter c) {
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

    private void showChapterMenu(final int idx) {
        final Api.Chapter c = chapters.get(idx);
        int local = localCount(c);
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
                        else if (localCount(c) > 0 && which == 1) openLocalReader(c);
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

    private void downloadFrom(final int start) {
        if (chapters.isEmpty()) return;
        final int n = chapters.size() - start;
        new AlertDialog.Builder(this)
                .setTitle("下载确认")
                .setMessage("从「" + chapters.get(start).name + "」开始共 " + n + " 章加入下载队列？")
                .setPositiveButton("开始", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        Downloader dler = Downloader.get(ComicDetailActivity.this);
                        int added = 0;
                        for (int i = start; i < chapters.size(); i++) {
                            Api.Chapter c = chapters.get(i);
                            Downloader.Task t = new Downloader.Task();
                            t.comicName = comicName;
                            t.pathWord = pw;
                            t.chapterUuid = c.uuid;
                            t.chapterName = c.name;
                            if (dler.enqueue(t)) added++;
                        }
                        Toast.makeText(ComicDetailActivity.this,
                                "已加入 " + added + " 章，切到书架可查看", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void openReader(int idx) {
        Intent i = new Intent(this, ReaderActivity.class);
        i.putExtra("pw", pw);
        i.putExtra("comic_name", comicName);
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
        i.putExtra("chapter_name", c.name);
        startActivity(i);
    }

    /** 章节列表适配器 */
    class ChapterAdapter extends BaseAdapter {
        public int getCount() { return chapters.size(); }
        public Object getItem(int i) { return chapters.get(i); }
        public long getItemId(int i) { return i; }

        public View getView(int pos, View cv, ViewGroup parent) {
            LinearLayout row;
            if (cv == null) {
                row = Ui.horizontal(ComicDetailActivity.this);
                row.setPadding(Ui.dp(ComicDetailActivity.this, 16), Ui.dp(ComicDetailActivity.this, 13),
                        Ui.dp(ComicDetailActivity.this, 16), Ui.dp(ComicDetailActivity.this, 13));
                row.setBackgroundColor(Ui.CARD);
                row.setGravity(Gravity.CENTER_VERTICAL);
                TextView name = Ui.text(ComicDetailActivity.this, "", 14.5f, Ui.TEXT, false);
                name.setTag("n");
                row.addView(name, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                TextView st = Ui.text(ComicDetailActivity.this, "", 11.5f, Ui.TEXT2, false);
                st.setTag("s");
                row.addView(st);
                cv = row;
            }
            Api.Chapter c = chapters.get(pos);
            ((TextView) cv.findViewWithTag("n")).setText(c.name);
            TextView st = cv.findViewWithTag("s");
            int local = localCount(c);
            if (local > 0) {
                st.setText("已下载 " + local + " 张");
                st.setTextColor(Ui.SUCCESS);
            } else if (c.size > 0) {
                st.setText(c.size + " 张");
                st.setTextColor(Ui.TEXT2);
            } else {
                st.setText("");
            }
            return cv;
        }
    }
}
