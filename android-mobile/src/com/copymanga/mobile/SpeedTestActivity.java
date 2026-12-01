package com.copymanga.mobile;

import android.app.Activity;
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
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** API 测速：逐域名实测「章节列表 → 章节内容 → 图片下载」，与桌面端算法一致 */
public class SpeedTestActivity extends Activity {

    private final ExecutorService net = Executors.newFixedThreadPool(1);
    private final Handler ui = new Handler(Looper.getMainLooper());

    private static class Result {
        String name = "";
        double tList = -1, tContent = -1, tImg = -1;
        double kbps = 0;
        int imgs = 0;
        String err = "";
        double score = -1;
    }

    private final List<Result> results = new ArrayList<>();
    private Adapter adapter;
    private volatile boolean stop = false;
    private volatile boolean running = false;
    private TextView summary;
    private TextView startBtn, stopBtn, applyBtn;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        buildUi();
    }

    private void buildUi() {
        LinearLayout root = Ui.vertical(this);
        root.setBackgroundColor(Ui.BG);

        LinearLayout bar = Ui.horizontal(this);
        bar.setBackgroundColor(Ui.PRIMARY);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 12));
        TextView back = Ui.text(this, "←", 22, Color.WHITE, true);
        back.setPadding(Ui.dp(this, 6), 0, Ui.dp(this, 10), 0);
        back.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                stop = true;
                finish();
            }
        });
        bar.addView(back);
        bar.addView(Ui.text(this, "API 测速", 17, Color.WHITE, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(bar);

        TextView tip = Ui.text(this,
                "逐域名实测：① 章节列表 ② 章节内容 ③ 下载第 1 张图（实测带宽）。每项各请求一次，"
                        + "含 TLS 握手；测速只针对该域名本身，不触发回退。",
                11.5f, Ui.TEXT2, false);
        tip.setPadding(Ui.dp(this, 14), Ui.dp(this, 10), Ui.dp(this, 14), Ui.dp(this, 6));
        root.addView(tip);

        // 表头
        LinearLayout head = Ui.horizontal(this);
        head.setBackgroundColor(Ui.CARD);
        head.setPadding(Ui.dp(this, 14), Ui.dp(this, 8), Ui.dp(this, 14), Ui.dp(this, 8));
        head.addView(cell("API 域名", 1.7f, Ui.TEXT2, true, 11.5f));
        head.addView(cell("章节列表", 1f, Ui.TEXT2, true, 11.5f));
        head.addView(cell("章节内容", 1f, Ui.TEXT2, true, 11.5f));
        head.addView(cell("图片", 1.1f, Ui.TEXT2, true, 11.5f));
        head.addView(cell("评级", 0.8f, Ui.TEXT2, true, 11.5f));
        root.addView(head);

        ListView list = new ListView(this);
        list.setDivider(null);
        list.setDividerHeight(Ui.dp(this, 1));
        list.setBackgroundColor(Ui.BG);
        adapter = new Adapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            public void onItemClick(AdapterView<?> p, View v, int pos, long id) {
                if (pos < results.size() && results.get(pos).score > 0) {
                    final Result r = results.get(pos);
                    new android.app.AlertDialog.Builder(SpeedTestActivity.this)
                            .setTitle(r.name)
                            .setMessage(String.format(
                                    "章节列表：%.0f ms\n章节内容：%.0f ms（%d 张）\n图片：%.2f s（%.0f KB/s）\n综合得分：%.2f",
                                    r.tList * 1000, r.tContent * 1000, r.imgs, r.tImg, r.kbps, r.score))
                            .setPositiveButton("应用此域名", new android.content.DialogInterface.OnClickListener() {
                                public void onClick(android.content.DialogInterface d, int w) {
                                    applyHost(r.name);
                                }
                            })
                            .setNegativeButton("关闭", null)
                            .show();
                }
            }
        });
        root.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        summary = Ui.text(this, "尚未开始测速", 12, Ui.TEXT, false);
        summary.setPadding(Ui.dp(this, 14), Ui.dp(this, 8), Ui.dp(this, 14), Ui.dp(this, 8));
        summary.setBackgroundColor(Ui.CARD);
        root.addView(summary);

        LinearLayout btns = Ui.horizontal(this);
        btns.setBackgroundColor(Ui.CARD);
        btns.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 14));

        startBtn = pill("⚡ 开始测速", true);
        startBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { start(); }
        });
        btns.addView(startBtn, new LinearLayout.LayoutParams(0, Ui.dp(this, 42), 1f));

        stopBtn = pill("⏹ 停止", false);
        stopBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                stop = true;
                summary.setText("正在停止…");
            }
        });
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, Ui.dp(this, 42), 1f);
        lp2.leftMargin = Ui.dp(this, 8);
        btns.addView(stopBtn, lp2);

        applyBtn = pill("✅ 应用最快", false);
        applyBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                Result best = best();
                if (best == null) {
                    Toast.makeText(SpeedTestActivity.this, "先完成一次测速", Toast.LENGTH_SHORT).show();
                    return;
                }
                applyHost(best.name);
            }
        });
        LinearLayout.LayoutParams lp3 = new LinearLayout.LayoutParams(0, Ui.dp(this, 42), 1.2f);
        lp3.leftMargin = Ui.dp(this, 8);
        btns.addView(applyBtn, lp3);
        root.addView(btns);

        setContentView(root);
        syncButtons();
    }

    private TextView cell(String s, float weight, int color, boolean bold, float sp) {
        TextView t = Ui.text(this, s, sp, color, bold);
        t.setGravity(Gravity.CENTER);
        t.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, weight));
        return t;
    }

    private TextView pill(String text, boolean primary) {
        TextView t = Ui.text(this, text, 13.5f, primary ? Color.WHITE : Ui.PRIMARY, true);
        t.setGravity(Gravity.CENTER);
        t.setBackgroundResource(primary ? R.drawable.btn_primary : R.drawable.btn_ghost);
        return t;
    }

    private void syncButtons() {
        startBtn.setEnabled(!running);
        startBtn.setAlpha(running ? 0.5f : 1f);
        stopBtn.setEnabled(running);
        stopBtn.setAlpha(running ? 1f : 0.4f);
    }

    // ---------------- 测速流程 ----------------

    private void start() {
        if (running) return;
        running = true;
        stop = false;
        results.clear();
        final List<Api.Host> hosts = Prefs.allHosts(this);
        for (Api.Host h : hosts) {
            Result r = new Result();
            r.name = h.name;
            results.add(r);
        }
        adapter.notifyDataSetChanged();
        summary.setText("正在解析测试目标…");
        syncButtons();

        net.execute(new Runnable() {
            public void run() {
                String pathWord = null;
                String uuid = null;
                String chapterName = "";
                String comicName = "";
                try {
                    Api api = Prefs.getApi(SpeedTestActivity.this);
                    List<Api.Comic> cs = api.search("斗罗大陆", 0);
                    if (!cs.isEmpty()) {
                        pathWord = cs.get(0).pathWord;
                        comicName = cs.get(0).name;
                        List<Api.Chapter> chs = api.chapters(pathWord);
                        if (!chs.isEmpty()) {
                            Api.Chapter ch = chs.get(chs.size() - 1);
                            uuid = ch.uuid;
                            chapterName = ch.name;
                        }
                    }
                } catch (Exception e) {
                    final String m = String.valueOf(e.getMessage());
                    ui.post(new Runnable() {
                        public void run() {
                            summary.setText("解析目标失败：" + m);
                            running = false;
                            syncButtons();
                        }
                    });
                    return;
                }
                if (pathWord == null || uuid == null) {
                    ui.post(new Runnable() {
                        public void run() {
                            summary.setText("未找到可测试的漫画（稍后重试）");
                            running = false;
                            syncButtons();
                        }
                    });
                    return;
                }
                final String pw = pathWord, uu = uuid, cn = comicName, chn = chapterName;
                ui.post(new Runnable() {
                    public void run() {
                        summary.setText("测试目标：《" + cn + "》" + chn + " —— 开始逐个域名测速…");
                    }
                });

                for (int i = 0; i < results.size(); i++) {
                    if (stop) break;
                    Result r = results.get(i);
                    Api.Host h = hosts.get(i);
                    ui.post(new Runnable() {
                        public void run() { adapter.notifyDataSetChanged(); }
                    });
                    testOne(r, h, pw, uu);
                    ui.post(new Runnable() {
                        public void run() { adapter.notifyDataSetChanged(); }
                    });
                }
                ui.post(new Runnable() {
                    public void run() {
                        running = false;
                        syncButtons();
                        Result b = best();
                        int ok = 0;
                        for (Result r : results) if (r.score > 0) ok++;
                        if (b == null) {
                            summary.setText("测速结束：全部 " + results.size() + " 个域名失败或被风控");
                        } else {
                            summary.setText(String.format("测速结束：%d/%d 可用 · 最快 %s（得分 %.2f，章节 %.0f ms，图片 %.0f KB/s）",
                                    ok, results.size(), b.name, b.score, b.tContent * 1000, b.kbps));
                        }
                    }
                });
            }
        });
    }

    private void testOne(Result r, Api.Host h, String pw, String uuid) {
        try {
            Api api = new Api(h);
            // 预热一次（不计分）
            try {
                api.chapters(pw);
            } catch (Exception ignored) {
            }
            if (stop) return;

            long t0 = System.currentTimeMillis();
            List<Api.Chapter> chs = api.chapters(pw);
            r.tList = (System.currentTimeMillis() - t0) / 1000.0;
            if (chs.isEmpty() && r.err.isEmpty()) r.err = "章节列表为空";
            if (stop) return;

            t0 = System.currentTimeMillis();
            List<String> urls = api.chapterImages(pw, uuid);
            r.tContent = (System.currentTimeMillis() - t0) / 1000.0;
            r.imgs = urls.size();
            if (urls.isEmpty()) {
                if (r.err.isEmpty()) r.err = "章节内容为空";
                return;
            }
            if (stop) return;

            String imgUrl = urls.get(0);
            t0 = System.currentTimeMillis();
            long bytes = 0;
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(imgUrl).openConnection();
                c.setConnectTimeout(12000);
                c.setReadTimeout(15000);
                c.setRequestProperty("User-Agent", Api.UA);
                c.setRequestProperty("Referer", "https://www.copy20.com/");
                if (c.getResponseCode() == 200) {
                    InputStream in = c.getInputStream();
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        bytes += n;
                        if (System.currentTimeMillis() - t0 > 15000) break;
                    }
                    in.close();
                }
            } catch (Exception ignored) {
            } finally {
                if (c != null) c.disconnect();
            }
            double dt = (System.currentTimeMillis() - t0) / 1000.0;
            r.tImg = dt;
            r.kbps = dt > 0 ? bytes / 1024.0 / dt : 0;
            if (r.tList >= 0 && r.tContent >= 0 && r.tImg >= 0) {
                r.score = r.tList * 0.30 + r.tContent * 0.45 + r.tImg * 0.25;
            }
        } catch (Exception e) {
            r.err = String.valueOf(e.getMessage());
        }
    }

    private Result best() {
        Result best = null;
        for (Result r : results) {
            if (r.score > 0 && r.err.isEmpty()) {
                if (best == null || r.score < best.score) best = r;
            }
        }
        return best;
    }

    private void applyHost(String name) {
        for (Api.Host h : Prefs.allHosts(this)) {
            if (h.name.equals(name)) {
                Prefs.setHost(this, h.name, h.url);
                Toast.makeText(this, "已切换到 " + name, Toast.LENGTH_SHORT).show();
                summary.setText("已切换到 " + name);
                return;
            }
        }
    }

    private String grade(Result r) {
        if (r.score < 0) return r.err.isEmpty() ? "…" : "失败";
        if (r.score <= 0.8) return "极快";
        if (r.score <= 1.6) return "快";
        if (r.score <= 3.2) return "一般";
        return "慢";
    }

    private int gradeColor(Result r) {
        if (r.score < 0) return r.err.isEmpty() ? Ui.TEXT2 : Color.parseColor("#9E9E9E");
        if (r.score <= 1.6) return Ui.SUCCESS;
        if (r.score <= 3.2) return Ui.WARNING;
        return Color.parseColor("#C62828");
    }

    class Adapter extends BaseAdapter {
        public int getCount() { return results.size(); }
        public Object getItem(int i) { return results.get(i); }
        public long getItemId(int i) { return i; }

        public View getView(int pos, View cv, ViewGroup parent) {
            LinearLayout row;
            if (cv == null) {
                row = Ui.horizontal(SpeedTestActivity.this);
                row.setBackgroundColor(Ui.CARD);
                row.setPadding(Ui.dp(SpeedTestActivity.this, 14), Ui.dp(SpeedTestActivity.this, 11),
                        Ui.dp(SpeedTestActivity.this, 14), Ui.dp(SpeedTestActivity.this, 11));
                String[] tags = {"n", "l", "c", "i", "g"};
                float[] ws = {1.7f, 1f, 1f, 1.1f, 0.8f};
                for (int k = 0; k < tags.length; k++) {
                    TextView t = Ui.text(SpeedTestActivity.this, "", 11.5f, Ui.TEXT, false);
                    t.setGravity(Gravity.CENTER);
                    t.setTag(tags[k]);
                    row.addView(t, new LinearLayout.LayoutParams(0,
                            ViewGroup.LayoutParams.WRAP_CONTENT, ws[k]));
                }
                cv = row;
            }
            Result r = results.get(pos);
            TextView n = (TextView) cv.findViewWithTag("n");
            n.setText(r.name);
            n.setTextColor(Ui.TEXT);
            TextView l = (TextView) cv.findViewWithTag("l");
            l.setText(r.tList >= 0 ? String.format("%.0f ms", r.tList * 1000)
                    : (r.err.isEmpty() ? "…" : "—"));
            TextView c = (TextView) cv.findViewWithTag("c");
            c.setText(r.tContent >= 0 ? String.format("%.0f ms", r.tContent * 1000)
                    : (r.err.isEmpty() ? "…" : "—"));
            TextView i = (TextView) cv.findViewWithTag("i");
            i.setText(r.tImg >= 0 ? String.format("%.1fs", r.tImg) : (r.err.isEmpty() ? "…" : "—"));
            TextView g = (TextView) cv.findViewWithTag("g");
            g.setText(grade(r));
            g.setTextColor(gradeColor(r));
            g.setTypeface(null, android.graphics.Typeface.BOLD);
            return cv;
        }
    }
}
