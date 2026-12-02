package com.copymanga.mobile;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;

/** 【v1.8】下载通知构建：Android 8+ Channel、13+ 权限降级（Service 仍运行，仅通知不显示）。 */
public class DownloadNotifier {

    public static final String CHANNEL_ID = "download";
    public static final int NOTIF_ID = 1001;
    public static final int COMPLETE_ID = 1002;

    private final Context ctx;
    private final NotificationManager nm;
    private final boolean canPost;

    public DownloadNotifier(Context c) {
        this.ctx = c.getApplicationContext();
        this.nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        // Android 13+ 运行时权限：拒绝时 Service 继续跑，只是不发通知
        this.canPost = Build.VERSION.SDK_INT < 33
                || ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** 幂等创建 Channel（Android 8+ 必需） */
    public void createChannel() {
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "下载进度",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("拷贝漫画后台下载进度");
            ch.setSound(null, null);
            ch.enableVibration(false);
            nm.createNotificationChannel(ch);
        }
    }

    /** 常驻进度通知 */
    public Notification progress(String title, int done, int total, int percent) {
        Notification.Builder b = builder();
        int p = Math.max(0, Math.min(100, percent));
        b.setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title)
                .setContentText("已完成 " + done + "/" + total + " 章"
                        + (p > 0 ? " · " + p + "%" : ""))
                .setProgress(100, p, p <= 0)
                .setOngoing(true)
                .setContentIntent(openAppIntent());
        return b.build();
    }

    /** 队列清空后的完成通知（只发一次，由 Service 控制） */
    public Notification complete(String title, int finished) {
        Notification.Builder b = builder();
        b.setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(title)
                .setContentText("下载完成：" + finished + " 章")
                .setOngoing(false)
                .setAutoCancel(true)
                .setContentIntent(openAppIntent());
        return b.build();
    }

    public boolean canPost() { return canPost; }

    public void notify(int id, Notification n) {
        if (canPost && nm != null && n != null) nm.notify(id, n);
    }

    public void cancel(int id) {
        if (nm != null) nm.cancel(id);
    }

    private Notification.Builder builder() {
        if (Build.VERSION.SDK_INT >= 26) return new Notification.Builder(ctx, CHANNEL_ID);
        return new Notification.Builder(ctx);
    }

    private PendingIntent openAppIntent() {
        Intent it = new Intent(ctx, MainActivity.class);
        int flag = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) flag |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getActivity(ctx, 0, it, flag);
    }
}
