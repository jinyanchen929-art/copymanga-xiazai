package com.copymanga.mobile;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 下载队列（串行，单例）。图片按页序编号写入 /Android/data/<pkg>/files/CopyManga/漫画名/章节名/0001.jpg */
public class Downloader {

    public static class Task {
        public String comicName;
        public String pathWord;
        public String chapterUuid;
        public String chapterName;
        public String state = "等待中";
        public int done = 0;
        public int total = 0;
        public boolean force = false;
        public String key() { return pathWord + "|" + chapterUuid; }
    }

    public interface Listener {
        void onProgress(Task t);
        void onQueueChanged();
    }

    private static Downloader instance;
    private final Context ctx;
    private final Api api;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler UI = new Handler(Looper.getMainLooper());
    public final List<Task> queue = new ArrayList<>();
    private final List<Listener> listeners = new ArrayList<>();
    private volatile boolean running = false;

    private Downloader(Context c, Api a) {
        this.ctx = c.getApplicationContext();
        this.api = a;
    }

    public static synchronized Downloader get(Context c) {
        if (instance == null) instance = new Downloader(c, Prefs.getApi(c));
        return instance;
    }

    public void setApi(Api a) { /* 使用 Prefs 中的域名，重新取用 */ }

    public void addListener(Listener l) {
        if (!listeners.contains(l)) listeners.add(l);
    }

    public void removeListener(Listener l) { listeners.remove(l); }

    public static File rootDir(Context c) {
        File ext = c.getExternalFilesDir(null);
        File base = ext != null ? ext : c.getFilesDir();
        File r = new File(base, "CopyManga");
        if (!r.exists()) r.mkdirs();
        return r;
    }

    public static File chapterDir(Context c, String comic, String chapter) {
        File d = new File(new File(rootDir(c), safe(comic)), safe(chapter));
        if (!d.exists()) d.mkdirs();
        return d;
    }

    static String safe(String s) {
        return s.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
    }

    public boolean enqueue(Task t) {
        for (Task q : queue) {
            if (q.key().equals(t.key()) && !"已完成".equals(q.state)) return false;
        }
        queue.add(t);
        notifyQueue();
        if (!running) startWorker();
        return true;
    }

    private void notifyQueue() {
        UI.post(new Runnable() {
            public void run() {
                for (Listener l : new ArrayList<>(listeners)) l.onQueueChanged();
            }
        });
    }

    private void notifyProgress(final Task t) {
        UI.post(new Runnable() {
            public void run() {
                for (Listener l : new ArrayList<>(listeners)) l.onProgress(t);
            }
        });
    }

    private synchronized void startWorker() {
        if (running) return;
        running = true;
        worker.execute(new Runnable() {
            public void run() {
                try {
                    while (true) {
                        Task next = null;
                        for (Task t : queue) {
                            if (!"已完成".equals(t.state) && !"出错".equals(t.state)) { next = t; break; }
                        }
                        if (next == null) break;
                        runTask(next);
                    }
                } finally {
                    running = false;
                }
            }
        });
    }

    private void runTask(Task t) {
        try {
            t.state = "获取中";
            notifyProgress(t);
            Api a = Prefs.getApi(ctx);
            List<String> urls = a.chapterImages(t.pathWord, t.chapterUuid);
            if (urls.isEmpty()) {
                t.state = "无内容";
                notifyProgress(t);
                return;
            }
            t.total = urls.size();
            t.done = 0;
            File dir = chapterDir(ctx, t.comicName, t.chapterName);
            for (int i = 0; i < urls.size(); i++) {
                String u = urls.get(i);
                if (u == null || u.isEmpty()) continue;
                if (Prefs.highQuality(ctx)) {
                    u = u.replaceAll("\\.c\\d+x\\.", ".h1500x.").replaceAll("\\.h\\d+x\\.", ".h1500x.");
                }
                String ext = u.contains(".webp") ? ".webp" : ".jpg";
                File f = new File(dir, String.format(Locale.US, "%04d%s", i, ext));
                if (f.exists() && f.length() > 0) {
                    t.done++;
                    notifyProgress(t);
                    continue;
                }
                t.state = "下载中 " + (int) (100.0 * i / urls.size()) + "%";
                notifyProgress(t);
                if (!downloadFile(u, f)) {
                    // 重试一次
                    downloadFile(u, f);
                }
                t.done++;
                notifyProgress(t);
            }
            t.state = "已完成";
            notifyProgress(t);
            notifyQueue();
        } catch (Exception e) {
            t.state = "出错";
            notifyProgress(t);
            notifyQueue();
        }
    }

    private boolean downloadFile(String url, File out) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(12000);
            c.setReadTimeout(25000);
            c.setRequestProperty("User-Agent", Api.UA);
            c.setRequestProperty("Referer", "https://www.copy20.com/");
            if (c.getResponseCode() != 200) return false;
            InputStream in = c.getInputStream();
            File tmp = new File(out.getAbsolutePath() + ".part");
            FileOutputStream fo = new FileOutputStream(tmp);
            byte[] buf = new byte[32768];
            int n;
            while ((n = in.read(buf)) > 0) fo.write(buf, 0, n);
            fo.close();
            in.close();
            if (tmp.length() > 0) {
                if (out.exists()) out.delete();
                return tmp.renameTo(out);
            }
            tmp.delete();
            return false;
        } catch (Exception e) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }
}
