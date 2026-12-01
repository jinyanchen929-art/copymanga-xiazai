package com.copymanga.mobile;

import android.app.Activity;
import android.content.DialogInterface;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * API 连通性 + 测速（手机端）。
 *  - 覆盖桌面端同款 8 个域名（4 个 Web API + 4 个 App API）
 *  - **并发**测试（一次跑完所有域名，比逐个串行快一个数量级）
 *  - 明确给出成功/失败**原因**（风控 210 / 超时 / TLS 失败 / 返回 HTML / 非 JSON / 内容为空 …）
 *  - 可填 path_word 或关键词指定测试目标
 */
public class SpeedTestActivity extends Activity {

    private final ExecutorService net = Executors.newFixedThreadPool(4);
    private final Handler ui = new Handler(Looper.getMainLooper());

    static class Result {
        String name = "";
        String platform = "1";
        boolean tested = false;         // 是否已开始/完成测试
        boolean connected = false;      // 连通（章节列表能拿到）
        String connReason = "";        // 连通失败原因 / 成功说明
        double tList = -1, tContent = -1, tImg = -1;
        double kbps = 0;
        int imgs = 0;
        String err = "";               // 失败阶段原因
        double score = -1;
    }

    private final List<Result> results = new ArrayList<>();
    private CardAdapter adapter;
    private volatile boolean stop = false;
    private volatile boolean running = false;
    private TextView summary;
    private TextView startBtn, stopBtn, applyBtn;
    private EditText targetInput;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        buildUi();
    }

    // ================================================================ UI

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
        bar.addView(Ui.text(this, "API 连通性与测速", 17, Color.WHITE, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(bar);

        // 测试目标
        LinearLayout targetRow = Ui.horizontal(this);
        targetRow.setBackgroundColor(Ui.CARD);
        targetRow.setGravity(Gravity.CENTER_VERTICAL);
        targetRow.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10));
        targetInput = new EditText(this);
        targetInput.setHint("测试对象：path_word 或漫画名（留空=自动搜热词）");
        targetInput.setTextSize(13);
        targetInput.setTextColor(Ui.TEXT);
        targetInput.setHintTextColor(Ui.TEXT2);
        targetInput.setSingleLine(true);
        targetInput.setInputType(InputType.TYPE_CLASS_TEXT);
        targetInput.setBackgroundResource(R.drawable.search_bg);
        targetInput.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8));
        targetRow.addView(targetInput, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(targetRow);

        TextView tip = Ui.text(this,
                "逐域名实测：① 章节列表 ② 章节内容 ③ 下载第 1 张图（实测带宽）。各域名并发测试，"
                        + "只测该域名本身、不触发回退；失败会给出具体原因。",
                11.5f, Ui.TEXT2, false);
        tip.setPadding(Ui.dp(this, 14), Ui.dp(this, 8), Ui.dp(this, 14), Ui.dp(this, 6));
        root.addView(tip);

        ListView list = new ListView(this);
        list.setDivider(null);
        list.setDividerHeight(Ui.dp(this, 6));
        list.setBackgroundColor(Ui.BG);
        list.setPadding(Ui.dp(this, 10), Ui.dp(this, 4), Ui.dp(this, 10), Ui.dp(this, 4));
        adapter = new CardAdapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            public void onItemClick(android.widget.AdapterView<?> p, View v, int pos, long id) {
                if (pos < results.size()) showDetail(results.get(pos));
            }
        });
        root.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        summary = Ui.text(this, "尚未开始测试", 12, Ui.TEXT, false);
        summary.setPadding(Ui.dp(this, 14), Ui.dp(this, 8), Ui.dp(this, 14), Ui.dp(this, 8));
        summary.setBackgroundColor(Ui.CARD);
        root.addView(summary);

        LinearLayout btns = Ui.horizontal(this);
        btns.setBackgroundColor(Ui.CARD);
        btns.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 14));

        startBtn = pill("⚡ 开始测试", true);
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
                    Toast.makeText(SpeedTestActivity.this, "先完成一次测试", Toast.LENGTH_SHORT).show();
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

    // ================================================================ 流程

    private void start() {
        if (running) return;
        running = true;
        stop = false;
        results.clear();
        final List<Api.Host> hosts = Prefs.allHosts(this);
        for (Api.Host h : hosts) {
            Result r = new Result();
            r.name = h.name;
            r.platform = h.platform;
            results.add(r);
        }
        adapter.notifyDataSetChanged();
        summary.setText("正在解析测试目标…");
        syncButtons();
        final String target = targetInput == null ? "" : targetInput.getText().toString().trim();

        net.execute(new Runnable() {
            public void run() {
                String pw = null, uuid = null, comicName = "";
                try {
                    Api api = Prefs.getApi(SpeedTestActivity.this);
                    api.noFallback = true;   // 目标解析只试当前域名，失败就换搜索
                    String t = target.isEmpty() ? "斗罗大陆" : target;
                    // 纯字母数字先当 path_word 试一次，不通再按关键词搜索
                    if (t.matches("[A-Za-z0-9]{4,32}")) {
                        try {
                            api.chapters(t);
                            pw = t;
                            comicName = t;
                        } catch (Exception ignored) {
                        }
                    }
                    if (pw == null) {
                        List<Api.Comic> cs = api.search(t, 0);
                        if (!cs.isEmpty()) {
                            pw = cs.get(0).pathWord;
                            comicName = cs.get(0).name;
                        }
                    }
                    if (pw != null) {
                        List<Api.Chapter> chs = api.chapters(pw);
                        if (!chs.isEmpty()) {
                            uuid = chs.get(chs.size() - 1).uuid;
                        }
                    }
                } catch (Exception e) {
                    // 目标解析失败不致命：仍可只测连通性
                }
                final String fpw = pw, fuu = uuid, fn = comicName;
                ui.post(new Runnable() {
                    public void run() {
                        if (fpw == null) {
                            summary.setText("未找到可测试的漫画，各域名将自行搜索热词测试");
                        } else {
                            summary.setText("测试目标：《" + fn + "》 —— " + hosts.size()
                                    + " 个域名并发测试中…");
                        }
                    }
                });

                // ---- 并发测试所有域名 ----
                final CountDownLatch latch = new CountDownLatch(hosts.size());
                for (int i = 0; i < hosts.size(); i++) {
                    final int idx = i;
                    final Api.Host h = hosts.get(i);
                    final Result r = results.get(i);
                    net.execute(new Runnable() {
                        public void run() {
                            try {
                                testOne(r, h, fpw, fuu);
                            } catch (Exception ignored) {
                            } finally {
                                latch.countDown();
                            }
                        }
                    });
                }
                try {
                    latch.await(90, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
                ui.post(new Runnable() {
                    public void run() {
                        running = false;
                        syncButtons();
                        adapter.notifyDataSetChanged();
                        Result b = best();
                        int ok = 0, conn = 0;
                        for (Result r : results) {
                            if (r.score > 0) ok++;
                            if (r.connected) conn++;
                        }
                        if (b == null) {
                            summary.setText("测试结束：连通 " + conn + "/" + results.size()
                                    + "，可用 " + ok + "/" + results.size()
                                    + "（点开条目看失败原因）");
                        } else {
                            summary.setText(String.format(
                                    "测试结束：连通 %d/%d · 可用 %d/%d · 最快 %s（得分 %.2f，图片 %.0f KB/s）",
                                    conn, results.size(), ok, results.size(), b.name, b.score, b.kbps));
                        }
                    }
                });
            }
        });
    }

    /** 单域名测试：连通性 + 三个阶段（严格只测该域名，不回退） */
    private void testOne(Result r, Api.Host h, String pw, String uuid) {
        Api api = new Api(h);
        api.ctx = getApplicationContext();
        api.noFallback = true;
        r.tested = true;
        try {
            // 未拿到全局测试目标时，本域名自行搜索热词（保证每个域名独立可测）
            if (pw == null || pw.isEmpty()) {
                try {
                    List<Api.Comic> cs = api.search("斗罗大陆", 0);
                    if (!cs.isEmpty()) {
                        pw = cs.get(0).pathWord;
                        uuid = null;
                    }
                } catch (Exception ignored) {
                }
            }
            if (pw == null || pw.isEmpty()) {
                r.tested = true;
                r.connected = false;
                r.connReason = "无法取得测试漫画";
                r.err = "连通失败：无法取得测试漫画";
                return;
            }
            if (stop) return;

            // ① 章节列表
            long t0 = System.currentTimeMillis();
            List<Api.Chapter> chs;
            try {
                chs = api.chapters(pw);
                r.tList = (System.currentTimeMillis() - t0) / 1000.0;
                r.connected = true;
                r.connReason = "连通正常";
                if (chs.isEmpty()) {
                    r.err = "章节列表为空";
                    return;
                }
            } catch (Exception e) {
                r.tList = (System.currentTimeMillis() - t0) / 1000.0;
                r.connected = false;
                r.connReason = reason(e);
                r.err = "章节列表失败：" + r.connReason;
                return;
            }
            if (stop) return;

            // ② 章节内容
            String useUuid = uuid;
            if (useUuid == null || useUuid.isEmpty()) {
                useUuid = chs.get(chs.size() - 1).uuid;
            }
            t0 = System.currentTimeMillis();
            List<String> urls;
            try {
                urls = api.chapterImages(pw, useUuid);
                r.tContent = (System.currentTimeMillis() - t0) / 1000.0;
                r.imgs = urls.size();
                if (urls.isEmpty()) {
                    r.err = "章节内容为空（该章无图）";
                    return;
                }
            } catch (Exception e) {
                r.tContent = (System.currentTimeMillis() - t0) / 1000.0;
                r.err = "章节内容失败：" + reason(e);
                return;
            }
            if (stop) return;

            // ③ 下载第 1 张图（实测带宽）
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
                int rc = c.getResponseCode();
                if (rc == 200) {
                    InputStream in = c.getInputStream();
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        bytes += n;
                        if (System.currentTimeMillis() - t0 > 15000) break;
                    }
                    in.close();
                } else {
                    r.err = "图片下载失败(HTTP " + rc + ")";
                }
            } catch (Exception e) {
                r.err = "图片下载失败：" + reason(e);
            } finally {
                if (c != null) c.disconnect();
            }
            double dt = (System.currentTimeMillis() - t0) / 1000.0;
            r.tImg = dt;
            r.kbps = dt > 0 ? bytes / 1024.0 / dt : 0;
            if (r.tList >= 0 && r.tContent >= 0 && r.tImg >= 0 && r.err.isEmpty()) {
                r.score = r.tList * 0.30 + r.tContent * 0.45 + r.tImg * 0.25;
            }
        } catch (Exception e) {
            r.err = reason(e);
        }
    }

    /** 把异常翻译成明确原因 */
    private static String reason(Exception e) {
        String m = e.getMessage();
        if (e instanceof Api.ApiError) return m;
        if (e instanceof java.net.SocketTimeoutException) return "请求超时";
        if (e instanceof java.net.UnknownHostException) return "域名无法解析";
        if (e instanceof javax.net.ssl.SSLException) return "TLS 握手失败";
        if (e instanceof java.net.ConnectException) return "连接不可达";
        if (e instanceof java.io.InterruptedIOException) return "连接中断";
        return (m == null || m.isEmpty()) ? e.getClass().getSimpleName() : m;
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

    private void showDetail(Result r) {
        StringBuilder sb = new StringBuilder();
        sb.append("平台：").append("3".equals(r.platform) ? "App API（签名）" : "Web API").append("\n");
        sb.append("连通性：").append(r.connected ? "✅ 正常" : "❌ " + r.connReason).append("\n");
        sb.append("章节列表：").append(r.tList >= 0 ? String.format("%.0f ms", r.tList * 1000) : "—").append("\n");
        sb.append("章节内容：").append(r.tContent >= 0
                ? String.format("%.0f ms（%d 张）", r.tContent * 1000, r.imgs) : "—").append("\n");
        sb.append("图片×1：").append(r.tImg >= 0
                ? String.format("%.2f s（%.0f KB/s）", r.tImg, r.kbps) : "—").append("\n");
        sb.append("综合得分：").append(r.score >= 0 ? String.format("%.2f（%s）", r.score, grade(r)) : "—");
        if (!r.err.isEmpty()) sb.append("\n失败原因：").append(r.err);
        new android.app.AlertDialog.Builder(this)
                .setTitle(r.name)
                .setMessage(sb.toString())
                .setPositiveButton("应用此域名", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) { applyHost(r.name); }
                })
                .setNegativeButton("关闭", null)
                .show();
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
        if (r.score < 0) return "失败";
        if (r.score <= 0.8) return "极快";
        if (r.score <= 1.6) return "快";
        if (r.score <= 3.2) return "一般";
        return "慢";
    }

    private int gradeColor(Result r) {
        if (r.score < 0) return Color.parseColor("#9E9E9E");
        if (r.score <= 1.6) return Ui.SUCCESS;
        if (r.score <= 3.2) return Ui.WARNING;
        return Color.parseColor("#C62828");
    }

    // ================================================================ 卡片适配器

    class CardAdapter extends BaseAdapter {
        public int getCount() { return results.size(); }
        public Object getItem(int i) { return results.get(i); }
        public long getItemId(int i) { return i; }

        public View getView(int pos, View cv, ViewGroup parent) {
            LinearLayout card;
            if (cv == null) {
                card = Ui.vertical(SpeedTestActivity.this);
                card.setBackground(Ui.round(Ui.CARD, 14, SpeedTestActivity.this));
                card.setPadding(Ui.dp(SpeedTestActivity.this, 14), Ui.dp(SpeedTestActivity.this, 11),
                        Ui.dp(SpeedTestActivity.this, 14), Ui.dp(SpeedTestActivity.this, 11));

                LinearLayout titleRow = Ui.horizontal(SpeedTestActivity.this);
                titleRow.setGravity(Gravity.CENTER_VERTICAL);
                TextView name = Ui.text(SpeedTestActivity.this, "", 13.5f, Ui.TEXT, true);
                name.setTag("n");
                titleRow.addView(name, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                TextView plat = Ui.text(SpeedTestActivity.this, "", 10.5f, Ui.TEXT2, false);
                plat.setTag("p");
                plat.setPadding(Ui.dp(SpeedTestActivity.this, 8), 0, 0, 0);
                titleRow.addView(plat);
                TextView conn = Ui.text(SpeedTestActivity.this, "", 11f, Ui.TEXT2, true);
                conn.setTag("c");
                titleRow.addView(conn);
                card.addView(titleRow);

                TextView detail = Ui.text(SpeedTestActivity.this, "", 11.5f, Ui.TEXT2, false);
                detail.setTag("d");
                detail.setPadding(0, Ui.dp(SpeedTestActivity.this, 6), 0, 0);
                card.addView(detail);

                TextView score = Ui.text(SpeedTestActivity.this, "", 11.5f, Ui.TEXT2, false);
                score.setTag("s");
                score.setPadding(0, Ui.dp(SpeedTestActivity.this, 4), 0, 0);
                card.addView(score);
                cv = card;
            } else {
                card = (LinearLayout) cv;
            }
            Result r = results.get(pos);
            ((TextView) card.findViewWithTag("n")).setText(r.name);
            ((TextView) card.findViewWithTag("p")).setText("3".equals(r.platform) ? "App" : "Web");

            TextView conn = card.findViewWithTag("c");
            if (!r.tested) {
                conn.setText("⏳ 等待");
                conn.setTextColor(Ui.TEXT2);
            } else if (r.connected) {
                conn.setText("✅ 连通");
                conn.setTextColor(Ui.SUCCESS);
            } else if (r.err.isEmpty() && r.tList < 0 && r.tContent < 0) {
                conn.setText("⏳ 测试中");
                conn.setTextColor(Ui.TEXT2);
            } else {
                conn.setText("❌ " + (r.connReason.isEmpty() ? "失败" : r.connReason));
                conn.setTextColor(Color.parseColor("#C62828"));
            }

            StringBuilder d = new StringBuilder();
            d.append("章节列表 ").append(r.tList >= 0 ? String.format("%.0f ms", r.tList * 1000) : "—");
            d.append(" · 章节内容 ").append(r.tContent >= 0
                    ? String.format("%.0f ms(%d张)", r.tContent * 1000, r.imgs) : "—");
            d.append(" · 图片 ").append(r.tImg >= 0
                    ? String.format("%.1fs(%.0fKB/s)", r.tImg, r.kbps) : "—");
            ((TextView) card.findViewWithTag("d")).setText(d.toString());

            TextView sc = card.findViewWithTag("s");
            if (r.score >= 0) {
                sc.setText("综合得分 " + String.format("%.2f", r.score) + " · " + grade(r));
                sc.setTextColor(gradeColor(r));
            } else if (!r.tested) {
                sc.setText("等待测试…");
                sc.setTextColor(Ui.TEXT2);
            } else {
                sc.setText(r.err.isEmpty() ? "测试中…" : r.err);
                sc.setTextColor(Color.parseColor("#9E9E9E"));
            }
            return card;
        }
    }
}
