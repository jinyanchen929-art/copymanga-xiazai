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
        /**
         * 【v1.6 平滑进度】按字节加权的百分比（0~100）。
         * 图片是并行下载的，若只按「已完成张数」计算，一批图片会同时完成，
         * 进度条就会成块跳变（看起来像瞬间完成）→ 改为按字节数连续推进。
         */
        public volatile int percent = 0;
        /** 上次通知 UI 的时间戳（用于节流，避免高频刷新把列表刷爆） */
        volatile long lastNotifyAt = 0;
        // ---------------- v1.7 自动重试 ----------------
        /** 已重试次数 */
        public volatile int retryCount = 0;
        /** 允许的最大重试次数（来自配置，任务入队时快照） */
        public volatile int maxRetry = 3;
        /** 下次重试的时间戳（等待中的任务在此之前不再被调度） */
        public volatile long nextRetryAt = 0;
        /** 是否是用户手动触发的重试（手动重试不受冷却限制，且重置计数） */
        public volatile boolean manualRetry = false;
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
        // 【v1.7】入队时快照重试策略
        t.maxRetry = Prefs.maxRetries(ctx);
        t.retryCount = 0;
        t.nextRetryAt = 0;
        t.manualRetry = false;
        queue.add(t);
        notifyQueue();
        pump();
        return true;
    }

    /**
     * 【v1.7】手动重新下载单个任务。
     * - 重置重试计数与错误信息
     * - 打断正在进行的退避等待（若任务正处于重试间隔中，立即重新执行）
     * - 若任务已完成，也允许强制重下（覆盖已下载的图片）
     */
    public void retryTask(Task t) {
        if (t == null) return;
        t.retryCount = 0;
        t.error = "";
        t.percent = 0;
        t.done = 0;
        t.nextRetryAt = 0;
        t.manualRetry = true;
        // 已在运行的任务：置位 manualRetry 让它放弃当前退避并重新排队
        if (t.claimed) {
            t.state = "等待重试";
            notifyProgress(t);
            return;
        }
        t.state = "等待中";
        notifyProgress(t);
        notifyQueue();
        pump();
    }

    /** 是否处于可重试的失败状态 */
    public static boolean isFailed(Task t) {
        if (t == null) return false;
        String s = t.state;
        return "出错".equals(s) || "重试耗尽".equals(s);
    }

    /** 移除任务（等待中/出错/重试耗尽的可直接移除） */
    public void remove(Task t) {
        synchronized (queue) {
            queue.remove(t);
        }
        // 标记打断：若该任务正在退避等待中，让它立刻退出
        t.manualRetry = true;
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

    /**
     * 【v2.4 关键修复】全局合并节流。
     *
     * 旧实现是"按任务"节流（每个 Task 各自 120ms）：
     *   132 个任务并行推进时 = 132 × 每秒 8 次 ≈ 每秒上千次 UI post，
     *   每次都全量 notifyDataSetChanged + 遍历队列算汇总 →
     *   主线程消息队列被刷爆，界面冻结、滑动卡顿（本次反馈的直接原因）。
     *
     * 新实现：所有任务共享一个 120ms 节拍。任一任务有进度 → 置 dirty，
     *   然后只调度**一次** UI 刷新；节拍内的多次变化合并成一次。
     *   UI 侧最多每 120ms 刷新一次（≈8fps，足够顺滑且不卡）。
     */
    private static final long PROGRESS_FLUSH_MS = 120;
    private volatile boolean progressDirty = false;
    private volatile boolean flushScheduled = false;

    private void notifyProgressThrottled(final Task t) {
        progressDirty = true;
        if (flushScheduled) return;          // 已排定一次 flush，合并进来即可
        flushScheduled = true;
        UI.postDelayed(new Runnable() {
            public void run() {
                flushScheduled = false;
                if (!progressDirty) return;
                progressDirty = false;
                // 传 null 表示"批量进度更新"，UI 侧一次性刷新
                for (Listener l : new ArrayList<>(listeners)) l.onProgress(null);
            }
        }, PROGRESS_FLUSH_MS);
    }

    /**
     * 【v1.6】按字节计算平滑进度。
     * 以「已下载字节 / 估算总字节」为主、辅以「已完成张数」，
     * 保证进度条连续推进而不是成块跳变；上限 99%，等真正完成再置 100%。
     */
    private static void updatePercent(Task t, long bytesDone, long bytesTotal, int totalImages) {
        int p;
        if (bytesTotal > 0) {
            p = (int) Math.min(99, bytesDone * 100 / bytesTotal);
        } else {
            p = (int) Math.min(99, (long) t.done * 100 / Math.max(1, totalImages));
        }
        // 张数兜底：图片都下完了但字节估算偏高时，至少要显示到 99%
        if (totalImages > 0 && t.done >= totalImages && p < 99) p = 99;
        if (p > t.percent) t.percent = p;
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
        // 【v2.4】图片并发从 concurrentDownloads*3（默认 9）降到 *2（默认 6），
        //   并把上限从 16 降到 10：同时在途请求更少，降低瞬时突发被风控的概率，
        //   也给浏览页签的 API 请求让出带宽/连接预算。
        int want = Math.max(3, Math.min(10, Prefs.concurrentDownloads(ctx) * 2));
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
        long now = System.currentTimeMillis();
        synchronized (queue) {
            for (Task t : queue) {
                if (t.claimed) continue;
                if ("已完成".equals(t.state) || "出错".equals(t.state)
                        || "无内容".equals(t.state)) continue;
                // 【v1.7】"重试耗尽"的任务不再自动调度，等待用户手动重试
                if ("重试耗尽".equals(t.state)) continue;
                // 【v1.7】处于退避冷却中的任务暂不调度
                if (t.nextRetryAt > now) continue;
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
                            t.manualRetry = false;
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

    /**
     * 【v1.7】任务执行入口：失败后按配置自动重试。
     *
     * 策略（可配置）：
     *  - 最大重试次数：Prefs.maxRetries()（0 表示不自动重试）
     *  - 重试间隔：递增（base → 2*base → 4*base …，上限 5 分钟），并叠加随机抖动
     *  - 每次重试前重新走一遍地址变换（Api 内部会按 EndpointPool 换入口）
     */
    private void runTask(Task t) {
        int max = Math.max(0, t.maxRetry);
        for (int attempt = 0; ; attempt++) {
            boolean ok = false;
            try {
                ok = runTaskOnce(t);
            } catch (Throwable e) {
                t.state = "出错";
                t.error = String.valueOf(e.getMessage());
            }
            if (ok) return;

            // 失败：判定是否还能重试
            if (attempt >= max) {
                // 重试耗尽
                t.state = "重试耗尽";
                if (t.error == null || t.error.isEmpty()) t.error = "多次重试后仍失败";
                t.percent = 0;
                notifyProgress(t);
                notifyQueue();
                return;
            }
            t.retryCount = attempt + 1;
            long delay = Prefs.retryDelayMs(ctx, t.retryCount);
            t.nextRetryAt = System.currentTimeMillis() + delay;
            t.state = "重试中 " + t.retryCount + "/" + max;
            notifyProgress(t);
            notifyQueue();

            // 等待退避间隔（可被"手动重试"打断）
            if (!sleepBackoff(t, delay)) {
                // 被手动重试/移除打断 → 本次放弃
                return;
            }
            t.nextRetryAt = 0;
            t.state = "等待重试";
            t.percent = 0;
            t.done = 0;
            t.error = "";
            notifyProgress(t);
        }
    }

    /**
     * 退避等待。返回 false 表示被外部打断（任务被移除或用户手动触发重试）。
     */
    private boolean sleepBackoff(Task t, long delayMs) {
        long end = System.currentTimeMillis() + delayMs;
        while (System.currentTimeMillis() < end) {
            if (!queue.contains(t)) return false;      // 任务已被删除
            if (t.manualRetry) return false;            // 用户手动重试 → 立即接管
            try {
                Thread.sleep(200);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    /**
     * 单次执行（原有逻辑）。返回 true 表示成功。
     */
    private boolean runTaskOnce(Task t) {
        try {
            t.state = "获取中";
            t.error = "";
            t.percent = 0;
            notifyProgress(t);
            Api a = Prefs.getApi(ctx);
            final List<String> urls = a.chapterImages(t.pathWord, t.chapterUuid);
            if (urls == null || urls.isEmpty()) {
                t.state = "无内容";
                notifyProgress(t);
                notifyQueue();
                return true;      // 无内容不算失败，无需重试
            }
            t.total = urls.size();
            t.done = 0;
            t.percent = 0;
            final File dir = chapterDir(ctx, t.comicName, t.chapterName);

            // 章节内图片也并行下载（与章节任务共享线程池的并发预算）
            final java.util.concurrent.Semaphore sem =
                    new java.util.concurrent.Semaphore(999);
            final AtomicInteger okCount = new AtomicInteger();
            final AtomicInteger failCount = new AtomicInteger();
            final Object lock = new Object();
            final List<Runnable> futures = new ArrayList<>();

            // 【v1.6 平滑进度】按字节累计：
            //   bytesDone  = 本章已写入的字节数
            //   estTotal   = 估算总字节数（首张图拿到实际大小后会被修正）
            final java.util.concurrent.atomic.AtomicLong bytesDone =
                    new java.util.concurrent.atomic.AtomicLong(0);
            // 估算总大小：单图平均 150KB
            final java.util.concurrent.atomic.AtomicLong estTotal =
                    new java.util.concurrent.atomic.AtomicLong(urls.size() * 150000L);

            for (int i = 0; i < urls.size(); i++) {
                final int idx = i;
                final String u0 = urls.get(i);
                if (u0 == null || u0.isEmpty()) {
                    // 【v2.2】空 URL 是异常数据，计入失败（否则会被当作"已完成"，
                    //   但磁盘上没有对应文件，导致页数对不上）
                    synchronized (lock) {
                        failCount.incrementAndGet();
                        t.done++;
                    }
                    continue;
                }
                futures.add(new Runnable() {
                    public void run() {
                        sem.acquireUninterruptibly();
                        try {
                            String u = u0;
                            if (Prefs.highQuality(ctx)) {
                                // 【v2.6】对齐 Venera（copy_manga.js 1.4.3）的画质替换：
                                //   官方正则 ([./])c\d+x\.[a-zA-Z]+$ → $1c{quality}x.webp
                                //   即保留 c 前缀、改尺寸数字、扩展名转 webp。
                                //   旧实现改成 h1500x 前缀，服务端并非该命名 → 高清图 404
                                //   后静默回落到原图（低清），"高清"选项实际没生效。
                                u = u.replaceAll("([./])c\\d+x\\.[a-zA-Z]+$", "$1c1500x.webp");
                            }
                            String ext = u.contains(".webp") ? ".webp" : ".jpg";
                            // 【v1.9】按总页数动态补零宽度，保证文件名天然按数字序排列
                            //   （固定 %04d 在超过 9999 页时会变成 5 位，仍能自然排序）
                            int width = Math.max(4, String.valueOf(Math.max(1, urls.size())).length());
                            File f = new File(dir, String.format(Locale.US, "%0" + width + "d%s", idx, ext));
                            boolean ok;
                            if (f.exists() && f.length() > 0) {
                                // 已完整下载 → 跳过（不浪费流量），但要计入字节进度
                                bytesDone.addAndGet(f.length());
                                ok = true;
                            } else {
                                final long[] written = new long[]{0};
                                final long[] imgTotal = new long[]{0};
                                ByteProgress bp = new ByteProgress() {
                                    public void onBytes(long w, long total) {
                                        // 单图增量写入字节数
                                        long delta = w - written[0];
                                        if (delta > 0) {
                                            written[0] = w;
                                            bytesDone.addAndGet(delta);
                                        }
                                        if (total > 0 && imgTotal[0] == 0) {
                                            // 记录该图总大小，用于推算整章总量
                                            imgTotal[0] = total;
                                            // 用实际单图大小修正估算总量（至少不小于已下载量）
                                            long est = imgTotal[0] * urls.size();
                                            long cur = estTotal.get();
                                            if (est > cur) estTotal.set(est);
                                        }
                                        updatePercent(t, bytesDone.get(), estTotal.get(),
                                                urls.size());
                                    }
                                };
                                ok = fetchImage(u, f, bp);
                                if (!ok) {
                                    // 重试一次（断点续传会接着 .part 继续）
                                    // 重置单图计数基线，避免字节被重复累加
                                    written[0] = 0;
                                    ok = fetchImage(u, f, bp);
                                }
                            }
                            synchronized (lock) {
                                if (ok) okCount.incrementAndGet();
                                else failCount.incrementAndGet();
                                t.done++;
                            }
                            updatePercent(t, bytesDone.get(), estTotal.get(), urls.size());
                            t.state = "下载中 " + t.percent + "%";
                            notifyProgressThrottled(t);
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
            // 【v2.2 修复"只下部分页就显示完成"】
            // 旧逻辑：等待循环里 Thread.sleep 被中断 → break → 此时 fails==0
            //         → 直接判定"已完成"，但实际只下了一部分页（单行本一卷 150+ 页时高发）。
            // 新逻辑：
            //   1) 中断不再当作"完成"，而是继续等（恢复中断标志但不 break）；
            //   2) 设硬超时（每页 60s 上限），防止卡死；
            //   3) 等待结束后**核对磁盘实际文件数**，必须等于 urls.size() 才算完成；
            //   4) 数量不足 → 判为出错（外层重试会走断点续传只补缺页）。
            long waitStart = System.currentTimeMillis();
            long waitLimitMs = Math.max(120000L, (long) urls.size() * 60000L);
            boolean interrupted = false;
            while (true) {
                int d;
                synchronized (lock) {
                    d = t.done;
                }
                if (d >= urls.size()) break;
                if (System.currentTimeMillis() - waitStart > waitLimitMs) break;  // 硬超时
                try {
                    Thread.sleep(60);
                } catch (InterruptedException ie) {
                    // 不再 break：记录中断，继续等待已提交的下载任务完成
                    interrupted = true;
                }
            }
            if (interrupted) Thread.currentThread().interrupt();

            int fails;
            synchronized (lock) {
                fails = failCount.get();
            }
            // 【v2.2】磁盘核对：把真正落盘的有效图片数出来，只有全部到位才算完成。
            // 这能兜住"计数到了但文件缺失""连接中途断开只写了半截"等情况。
            int onDisk = countImagesOnDisk(dir);
            // 【v1.7】只要有图片失败就交给外层重试（断点续传会跳过已完成的，
            //   重试只补失败的图，不会重复下载）；全部失败时重试意义仍然存在，
            //   因为可能是网络暂时不通。全部成功才判定完成。
            if (fails > 0 || onDisk < urls.size()) {
                t.state = "出错";
                if (onDisk < urls.size()) {
                    int missing = urls.size() - onDisk;
                    t.error = "仅完成 " + onDisk + "/" + urls.size()
                            + " 页（缺 " + missing + " 页），可重试补下";
                } else {
                    t.error = fails >= urls.size()
                            ? "全部图片下载失败" : (fails + " 张图片失败，可重试补下");
                }
                t.percent = 0;
                notifyProgress(t);
                notifyQueue();
                return false;
            }
            t.state = "已完成";
            // 真正完成时才置 100%（下载过程中最多 99%，避免"瞬间跳满"）
            t.percent = 100;
            notifyProgress(t);
            notifyQueue();
            return true;
        } catch (Exception e) {
            t.state = "出错";
            t.error = String.valueOf(e.getMessage());
            notifyProgress(t);
            notifyQueue();
            return false;
        }
    }

    // ---------------------------------------------------------------- 图片下载（断点续传）

    /**
     * 【v2.2】统计章节目录中已完整落盘的有效图片数（不含 .part 半截图）。
     * 用于下载完成前的磁盘核对，确保「全部页面下载完毕」才标记完成。
     */
    private static int countImagesOnDisk(File dir) {
        if (dir == null) return 0;
        File[] fs = dir.listFiles();
        if (fs == null) return 0;
        int n = 0;
        for (File f : fs) {
            if (!f.isFile()) continue;
            String lf = f.getName().toLowerCase();
            if (lf.endsWith(".part")) continue;    // 半截图不算
            if (lf.endsWith(".jpg") || lf.endsWith(".jpeg")
                    || lf.endsWith(".png") || lf.endsWith(".webp")) {
                if (f.length() > 0) n++;
            }
        }
        return n;
    }

    /**
     * 下载单张图片，支持断点续传：
     * - 写入 "xxx.jpg.part"，用 RandomAccessFile 从已有长度处继续写；
     * - 再次请求时带 "Range: bytes=N-"，服务端支持则 206 续传，否则重头写；
     * - 完成后 rename 为正式文件。
     *
     * 【v1.6】progress 回调会持续上报已写入字节数（用于平滑进度条）。
     */
    private boolean fetchImage(String url, File out, ByteProgress progress) {
        HttpURLConnection c = null;
        File part = new File(out.getAbsolutePath() + ".part");
        try {
            long have = part.exists() ? part.length() : 0L;
            // 【v1.7 伪装】随机 UA / Referer / Accept + 请求前微小抖动，
            // 避免所有图片请求特征完全一致而被识别为批量客户端。
            Camouflage.jitterDelay(0);
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(12000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", Camouflage.userAgent());
            c.setRequestProperty("Referer", Camouflage.referer());
            c.setRequestProperty("Accept", Camouflage.acceptImage());
            c.setRequestProperty("Accept-Language", Camouflage.acceptLanguage());
            if (Camouflage.randomNoKeepAlive()) {
                c.setRequestProperty("Connection", "close");
            } else {
                c.setRequestProperty("Connection", "keep-alive");
            }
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

            // 已知总大小：206 时 Content-Length 是剩余部分，需加上已有字节
            long clen = c.getContentLength();
            long knownTotal = clen > 0 ? (append ? clen + have : clen) : 0;

            RandomAccessFile raf = new RandomAccessFile(part, "rw");
            raf.setLength(have);
            raf.seek(have);
            if (progress != null) progress.onBytes(have, knownTotal);
            InputStream in = c.getInputStream();
            byte[] buf = new byte[32768];
            int n;
            while ((n = in.read(buf)) > 0) {
                raf.write(buf, 0, n);
                have += n;
                if (progress != null) progress.onBytes(have, 0);
            }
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

    /** 字节进度回调 */
    private interface ByteProgress {
        /**
         * @param written 已写入字节数
         * @param total   已知总字节数（0 表示未知）
         */
        void onBytes(long written, long total);
    }
}
