package com.copymanga.mobile;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.widget.ImageView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 图片加载：内存 LruCache + 磁盘缓存 + 4 线程下载 */
public class ImgLoader {

    private static LruCache<String, Bitmap> mem;
    private static ExecutorService pool = Executors.newFixedThreadPool(4);
    private static final Handler UI = new Handler(Looper.getMainLooper());
    private static File diskDir;

    public static void init(Context ctx) {
        if (mem != null) return;
        int max = (int) (Runtime.getRuntime().maxMemory() / 8);
        mem = new LruCache<String, Bitmap>(max) {
            @Override
            protected int sizeOf(String k, Bitmap v) {
                return v.getByteCount();
            }
        };
        diskDir = new File(ctx.getCacheDir(), "img");
        if (!diskDir.exists()) diskDir.mkdirs();
    }

    private static String key(String url) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(url.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return String.valueOf(url.hashCode());
        }
    }

    /** 屏幕宽度（作为默认采样基准） */
    private static int screenWidth() {
        return android.content.res.Resources.getSystem().getDisplayMetrics().widthPixels;
    }

    /** 按目标宽度做采样解码（避免加载原图造成卡顿/内存暴涨） */
    private static Bitmap decodeSampled(String path, int reqWidth) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, o);
            int sample = 1;
            if (reqWidth > 0 && o.outWidth > reqWidth) {
                while (o.outWidth / (sample * 2) >= reqWidth) sample *= 2;
            }
            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = sample;
            o2.inPreferredConfig = android.graphics.Bitmap.Config.RGB_565;
            return BitmapFactory.decodeFile(path, o2);
        } catch (Throwable t) {
            return null;
        }
    }

    public static void load(final String url, final ImageView iv) {
        if (iv == null || url == null || url.isEmpty()) return;
        int w = iv.getWidth();
        if (w <= 0) w = screenWidth();
        final int req = w;
        final String ck = url + "@" + req;
        iv.setTag(url);
        // 本地图片（file:/path）
        if (url.startsWith("file:")) {
            Bitmap lb = mem.get(ck);
            if (lb != null) { iv.setImageBitmap(lb); return; }
            pool.execute(new Runnable() {
                public void run() {
                    Bitmap b = decodeSampled(url.substring(5), req);
                    final Bitmap fb = b;
                    if (fb == null) return;
                    mem.put(ck, fb);
                    UI.post(new Runnable() {
                        public void run() {
                            if (url.equals(iv.getTag())) iv.setImageBitmap(fb);
                        }
                    });
                }
            });
            return;
        }
        Bitmap cached = mem.get(ck);
        if (cached != null) {
            iv.setImageBitmap(cached);
            return;
        }
        final File f = new File(diskDir, key(url) + ".img");
        pool.execute(new Runnable() {
            public void run() {
                Bitmap bmp = null;
                try {
                    if (f.exists() && f.length() > 0) {
                        bmp = decodeSampled(f.getAbsolutePath(), req);
                    }
                    if (bmp == null) {
                        bmp = download(url, f, req);
                    }
                } catch (Exception ignored) {
                }
                final Bitmap fb = bmp;
                if (fb == null) return;
                mem.put(ck, fb);
                UI.post(new Runnable() {
                    public void run() {
                        if (url.equals(iv.getTag())) iv.setImageBitmap(fb);
                    }
                });
            }
        });
    }

    private static Bitmap download(String url, File cacheFile, int reqWidth) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(12000);
        c.setReadTimeout(20000);
        c.setRequestProperty("User-Agent", Api.UA);
        c.setRequestProperty("Referer", "https://www.copy20.com/");
        if (c.getResponseCode() != 200) return null;
        InputStream in = c.getInputStream();
        FileOutputStream out = new FileOutputStream(cacheFile);
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        out.close();
        in.close();
        c.disconnect();
        return decodeSampled(cacheFile.getAbsolutePath(), reqWidth);
    }
}
