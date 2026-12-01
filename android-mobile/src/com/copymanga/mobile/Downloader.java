package com.copymanga.mobile;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 下载队列（并行 + 断点续传）。
 *
 * - 并发：可配置并发任务数（默认 3，最大 8），多章节同时下载；
 *   单个章节内的图片也按并发数切片并行下载。
 * - 断点续传：图片先写入 ".part" 文件并记录已下载字节，
 *   中断后重新下载会带 "Range: bytes=N-" 续传，不重下已完成部分。
 * - 并发冲突：同一任务用 synchronized 抢占（claimed 标记），
 *   同一章节只允许一个线程在跑；同一漫画不同章节可并行（不同目录）。
 */
public class Downloader {

    public static class Task {
        public String comicName;
        public String pathWord;
        public String chapterUuid;
        public String chapterName;
        public volatile String state = "等待中";
        public volatile int done = 0;
        public volatile int total = 0;
        public boolean force = false;
        /** 已被某个线程抢占，防止同一任务被重复执行 */
        volatile boolean claimed = false;
        /** 失败原因（出错时展示） */
        public volatile String error = "";
        public String key() { return pathWord + "|" + chapterUuid; }
    }

    public interface Listener {
        void onProgress(Task t);
        void onQueueChanged();
    }

    private static Downloader instance;
    private final Context ctx;
    private final Handler UI = new Handler(Looper.getMainLooper());
    public final List<Task> queue = new ArrayList<>();
    private final List<Listener> listeners = new ArrayList<>();

    /** 章节级工作线程池（按并发数动态调整） */
    private ExecutorService chapterPool;
    private int poolSize = 0;
    /** 图片级线程池（独立，避免章节任务与图片任务互相等待造成死锁） */
    private ExecutorService imgPool;
    private int imgPoolSize = 0;

    private Downloader(Context c) {
        this.ctx = c.getApplicationContext();
    }

    public static synchronized Downloader get(Context c) {
        if (instance == null) instance = new Downloader(c);
        return instance;
    }

    public void addListener(Listener l) {
        if (!listeners.contains(l)) listeners.add(l);
    }

    public void removeListener(Listener l) { listeners.remove(l); }

    // ---------------------------------------------------------------- 路径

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

    // ---------------------------------------------------------------- 队列

    public boolean enqueue(Task t) {
        for (Task q : queue) {
            if (q.key().equals(t.key()) && !"已完成".equals(q.state)) return false;
        }
        queue.add(t);
        notifyQueue();
        pump();
        return true;
    }

    /** 移除任务（等待中/出错的可直接移除） */
    public void remove(Task t) {
        synchronized (queue) {
            queue.remove(t);
        }
        notifyQueue();
    }

    /** 清空已完成 */
    public void clearFinished() {
        synchronized (queue) {
            for (int i = queue.size() - 1; i >= 0; i--) {
                if ("已完成".equals(queue.get(i).state)) queue.remove(i);
            }
        }
        notifyQueue();
    }

    /** 当前正在执行的任务数 */
    public int runningCount() {
        int n = 0;
        synchronized (queue) {
            for (Task t : queue) {
                if (t.claimed && !"已完成".equals(t.state) && !"出错".equals(t.state)) n++;
            }
        }
        return n;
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

    // ---------------------------------------------------------------- 调度

    private synchronized ExecutorService pool() {
        int want = Math.max(1, Math.min(8, Prefs.concurrentDownloads(ctx)));
        if (chapterPool == null || poolSize != want) {
            if (chapterPool != null) chapterPool.shutdown();
            final AtomicInteger seq = new AtomicInteger(1);
            chapterPool = Executors.newFixedThreadPool(want, new ThreadFactory() {
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "dl-" + seq.getAndIncrement());
                    t.setDaemon(true);
                    t.setPriority(Thread.NORM_PRIORITY - 1);
                    return t;
                }
            });
            poolSize = want;
        }
        return chapterPool;
    }

    /** 图片下载线程池（独立于章节池） */
    private synchronized ExecutorService imagePool() {
        int want = Math.max(4, Math.min(16, Prefs.concurrentDownloads(ctx) * 3));
        if (imgPool == null || imgPoolSize != want) {
            if (imgPool != null) imgPool.shutdown();
            final AtomicInteger seq = new AtomicInteger(1);
            imgPool = Executors.newFixedThreadPool(want, new ThreadFactory() {
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "dl-img-" + seq.getAndIncrement());
                    t.setDaemon(true);
                    t.setPriority(Thread.NORM_PRIORITY - 1);
                    return t;
                }
            });
            imgPoolSize = want;
        }
        return imgPool;
    }

    /** 调度：把等待中的任务填满空闲并发位 */
    private void pump() {
        ExecutorService p = pool();
        List<Task> ready = new ArrayList<>();
        synchronized (queue) {
            for (Task t : queue) {
                if (t.claimed) continue;
                if ("已完成".equals(t.state) || "出错".equals(t.state)
                        || "无内容".equals(t.state)) continue;
                ready.add(t);
            }
        }
        int free = Math.max(0, poolSize - runningCount());
        for (int i = 0; i < ready.size() && i < free; i++) {
            final Task t = ready.get(i);
            synchronized (t) {
                if (t.claimed) continue;
                t.claimed = true;
            }
            try {
                p.execute(new Runnable() {
                    public void run() {
                        try {
                            runTask(t);
                        } finally {
                            t.claimed = false;
                            pump();
                        }
                    }
                });
            } catch (Exception e) {
                t.claimed = false;
            }
        }
    }

    // ---------------------------------------------------------------- 执行

    private void runTask(Task t) {
        try {
            t.state = "获取中";
            t.error = "";
            notifyProgress(t);
            Api a = Prefs.getApi(ctx);
            final List<String> urls = a.chapterImages(t.pathWord, t.chapterUuid);
            if (urls == null || urls.isEmpty()) {
                t.state = "无内容";
                notifyProgress(t);
                notifyQueue();
                return;
            }
            t.total = urls.size();
            t.done = 0;
            final File dir = chapterDir(ctx, t.comicName, t.chapterName);

            // 章节内图片也并行下载（与章节任务共享线程池的并发预算）
            final java.util.concurrent.Semaphore sem =
                    new java.util.concurrent.Semaphore(999);
            final AtomicInteger okCount = new AtomicInteger();
            final AtomicInteger failCount = new AtomicInteger();
            final Object lock = new Object();
            final List<Runnable> futures = new ArrayList<>();

            for (int i = 0; i < urls.size(); i++) {
                final int idx = i;
                final String u0 = urls.get(i);
                if (u0 == null || u0.isEmpty()) {
                    t.done++;
                    continue;
                }
                futures.add(new Runnable() {
                    public void run() {
                        sem.acquireUninterruptibly();
                        try {
                            String u = u0;
                            if (Prefs.highQuality(ctx)) {
                                u = u.replaceAll("\\.c\\d+x\\.", ".h1500x.")
                                        .replaceAll("\\.h\\d+x\\.", ".h1500x.");
                            }
                            String ext = u.contains(".webp") ? ".webp" : ".jpg";
                            File f = new File(dir, String.format(Locale.US, "%04d%s", idx, ext));
                            boolean ok;
                            if (f.exists() && f.length() > 0) {
                                // 已完整下载 → 跳过（不浪费流量）
                                ok = true;
                            } else {
                                ok = fetchImage(u, f);
                                if (!ok) ok = fetchImage(u, f);   // 重试一次（断点续传会接着 .part 继续）
                            }
                            synchronized (lock) {
                                if (ok) okCount.incrementAndGet();
                                else failCount.incrementAndGet();
                                t.done++;
                            }
                            t.state = "下载中 " + (int) (100.0 * t.done / Math.max(1, t.total)) + "%";
                            notifyProgress(t);
                        } finally {
                            sem.release();
                        }
                    }
                });
            }
            for (Runnable r : futures) {
                try {
                    imagePool().execute(r);
                } catch (Exception e) {
                    r.run();
                }
            }
            // 等待本章所有图片完成
            while (true) {
                int d;
                synchronized (lock) {
                    d = t.done;
                }
                if (d >= urls.size()) break;
                try {
                    Thread.sleep(60);
                } catch (InterruptedException ie) {
                    break;
                }
            }
            int fails;
            synchronized (lock) {
                fails = failCount.get();
            }
            if (fails > 0 && fails >= urls.size()) {
                t.state = "出错";
                t.error = "全部图片下载失败";
            } else {
                t.state = "已完成";
            }
            notifyProgress(t);
            notifyQueue();
        } catch (Exception e) {
            t.state = "出错";
            t.error = String.valueOf(e.getMessage());
            notifyProgress(t);
            notifyQueue();
        }
    }

    // ---------------------------------------------------------------- 图片下载（断点续传）

    /**
     * 下载单张图片，支持断点续传：
     * - 写入 "xxx.jpg.part"，用 RandomAccessFile 从已有长度处继续写；
     * - 再次请求时带 "Range: bytes=N-"，服务端支持则 206 续传，否则重头写；
     * - 完成后 rename 为正式文件。
     */
    private boolean fetchImage(String url, File out) {
        HttpURLConnection c = null;
        File part = new File(out.getAbsolutePath() + ".part");
        try {
            long have = part.exists() ? part.length() : 0L;
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(12000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", Api.UA);
            c.setRequestProperty("Referer", "https://www.copy20.com/");
            c.setRequestProperty("Accept", "image/avif,image/webp,image/*,*/*;q=0.8");
            if (have > 0) {
                c.setRequestProperty("Range", "bytes=" + have + "-");
            }
            int code = c.getResponseCode();
            if (code == 416) {           // 已经完整
                part.delete();
                return out.exists() && out.length() > 0;
            }
            if (code != 200 && code != 206) return false;

            boolean append = (code == 206 && have > 0);
            if (!append) have = 0;

            RandomAccessFile raf = new RandomAccessFile(part, "rw");
            raf.setLength(have);
            raf.seek(have);
            InputStream in = c.getInputStream();
            byte[] buf = new byte[32768];
            int n;
            while ((n = in.read(buf)) > 0) raf.write(buf, 0, n);
            raf.close();
            in.close();

            if (part.length() <= 0) {
                part.delete();
                return false;
            }
            if (out.exists()) out.delete();
            return part.renameTo(out);
        } catch (Exception e) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }
}
