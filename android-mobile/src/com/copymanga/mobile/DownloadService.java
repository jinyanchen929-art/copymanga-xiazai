package com.copymanga.mobile;

import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

/**
 * 【v1.8】下载前台服务。
 * - Android 12+：仅在用户主动点"下载"的前台交互中由 Activity 调用 start()
 * - onStartCommand 首帧 startForeground，避免 5s 超时抛 RemoteServiceException
 * - Android 13+ 拒绝通知权限时服务照常运行，只是不显示通知（App 内下载页兜底）
 * - P1：PARTIAL_WAKE_LOCK（带超时+续租）+ 队列持久化恢复（复用 .part 续传）
 */
public class DownloadService extends Service {

    private DownloadNotifier notifier;
    private Downloader downloader;
    private PowerManager.WakeLock wakeLock;
    private boolean completionSent = false;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean netReceiverRegistered = false;
    private boolean wasOnline = true;

    /**
     * 【v3.0】网络状态监听（动态注册）。
     *
     * Android 8+ 不允许静态注册 CONNECTIVITY_ACTION，必须在前台服务里动态注册。
     * 网络从"断开"恢复、或 WiFi↔移动数据切换时，立即打断退避等待并从 .part 续传。
     */
    private final BroadcastReceiver netReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            if (!ConnectivityManager.CONNECTIVITY_ACTION.equals(intent.getAction())) return;
            boolean online = isOnline(c);
            if (online && !wasOnline) {
                android.util.Log.i("CopyManga", "network restored → resume downloads");
                if (downloader != null) downloader.onNetworkRestored();
                updateNotification();
            }
            wasOnline = online;
        }
    };

    private static boolean isOnline(Context c) {
        try {
            ConnectivityManager cm =
                    (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            NetworkInfo ni = cm.getActiveNetworkInfo();
            return ni != null && ni.isConnected();
        } catch (Exception e) {
            return false;
        }
    }
    private final Runnable wakeRenew = new Runnable() {
        public void run() {
            renewWakeLock();
            ui.postDelayed(this, 5 * 60 * 1000L);
        }
    };

    private final Downloader.Listener listener = new Downloader.Listener() {
        public void onProgress(Downloader.Task t) {
            updateNotification();
        }
        public void onQueueChanged() {
            updateNotification();
            checkFinished();
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        notifier = new DownloadNotifier(this);
        notifier.createChannel();
        downloader = Downloader.get(this);
        downloader.addListener(listener);
        acquireWakeLock();
        // 【v3.0】动态注册网络监听（前台服务生命周期内有效）
        try {
            registerReceiver(netReceiver,
                    new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION));
            netReceiverRegistered = true;
            wasOnline = isOnline(this);
        } catch (Exception e) {
            android.util.Log.i("CopyManga", "net receiver register failed: " + e.getMessage());
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // 必须首帧调用：Android 12+ 前台服务启动后 5s 内未调用会直接崩溃
        startForeground(DownloadNotifier.NOTIF_ID,
                notifier.progress("拷贝漫画下载中", 0, activeCount(), 0));
        // P1：进程重启后自动恢复未完成队列（幂等，已存在任务不会重复入队）
        Downloader.restoreQueue(this);
        updateNotification();
        checkFinished();
        ui.postDelayed(wakeRenew, 5 * 60 * 1000L);
        return START_STICKY;
    }

    /** 统计未完成 / 已完成章节数，并计算综合进度
     *  【v3.2 修复】旧算法 percentSum / total 用整数除法：
     *    225 章队列里单章下载到 100% 也只贡献 100/225 = 0，
     *    进度条长期静止不动，只有进 App 才看到列表里单章在动。
     *  新算法：分母只用「已完成 + 已开始」的任务数，
     *    已完成记 100%，正在下的记自己的实时 percent → 进度条持续推进。 */
    private void updateNotification() {
        if (notifier == null || downloader == null) return;
        int done = 0, total = 0, started = 0, percentSum = 0;
        synchronized (downloader.queue) {
            for (Downloader.Task t : downloader.queue) {
                total++;
                if (isTerminal(t.state)) {
                    if ("已完成".equals(t.state) || "无内容".equals(t.state)) done++;
                } else if (t.percent > 0 || "下载中".equals(t.state)
                        || "重试中".equals(t.state) || "等待重试".equals(t.state)) {
                    started++;
                    percentSum += Math.max(0, Math.min(100, t.percent));
                }
            }
        }
        int percent;
        if (total == 0) percent = 0;
        else if (done + started == 0) percent = (done * 100) / total;
        else percent = (done * 100 + percentSum) / (done + started);
        notifier.notify(DownloadNotifier.NOTIF_ID,
                notifier.progress("拷贝漫画下载中", done, total, percent));
    }

    private int activeCount() {
        int n = 0;
        synchronized (downloader.queue) {
            for (Downloader.Task t : downloader.queue) if (!isTerminal(t.state)) n++;
        }
        return n;
    }

    private int finishedCount() {
        int n = 0;
        synchronized (downloader.queue) {
            for (Downloader.Task t : downloader.queue) {
                if ("已完成".equals(t.state) || "无内容".equals(t.state)) n++;
            }
        }
        return n;
    }

    /** 队列清空（只剩终态任务）→ 发一次完成通知并停止前台服务 */
    private void checkFinished() {
        boolean anyActive = false;
        boolean anyPaused = false;
        synchronized (downloader.queue) {
            for (Downloader.Task t : downloader.queue) {
                if (t.paused) { anyPaused = true; continue; }
                if (!isTerminal(t.state)) { anyActive = true; break; }
            }
        }
        if (anyActive) {
            completionSent = false;
            return;
        }
        // 【v1.9】全部任务被暂停 → 停服务但**不发完成通知**（没下完，只是暂停）
        if (anyPaused) {
            releaseWakeLock();
            ui.removeCallbacks(wakeRenew);
            stopForeground(true);
            stopSelf();
            return;
        }
        if (completionSent) return;
        completionSent = true;
        if (notifier != null) {
            notifier.notify(DownloadNotifier.COMPLETE_ID,
                    notifier.complete("拷贝漫画", finishedCount()));
        }
        releaseWakeLock();
        ui.removeCallbacks(wakeRenew);
        stopForeground(true);
        stopSelf();
    }

    private static boolean isTerminal(String state) {
        return "已完成".equals(state) || "出错".equals(state)
                || "重试耗尽".equals(state) || "无内容".equals(state);
    }

    // ---------------------------------------------------------------- WakeLock（P1）

    private void acquireWakeLock() {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm == null) return;
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CopyManga:download");
        wakeLock.setReferenceCounted(false);   // 续租不叠加引用计数，一次 release 即释放
        renewWakeLock();
    }

    private void renewWakeLock() {
        if (wakeLock == null) return;
        try {
            if (!wakeLock.isHeld()) wakeLock.acquire(10 * 60 * 1000L);
            else wakeLock.acquire(10 * 60 * 1000L);   // 重置超时
        } catch (Exception ignored) {
        }
    }

    private void releaseWakeLock() {
        if (wakeLock != null) {
            try {
                if (wakeLock.isHeld()) wakeLock.release();
            } catch (Exception ignored) {
            }
            wakeLock = null;
        }
    }

    @Override
    public void onDestroy() {
        ui.removeCallbacks(wakeRenew);
        if (downloader != null) downloader.removeListener(listener);
        if (netReceiverRegistered) {
            try { unregisterReceiver(netReceiver); } catch (Exception ignored) {}
            netReceiverRegistered = false;
        }
        releaseWakeLock();
        if (notifier != null) notifier.cancel(DownloadNotifier.NOTIF_ID);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /** 必须由 Activity 在用户点"下载"的前台交互中调用 */
    public static void start(android.content.Context c) {
        Intent i = new Intent(c, DownloadService.class);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
        else c.startService(i);
    }
}
