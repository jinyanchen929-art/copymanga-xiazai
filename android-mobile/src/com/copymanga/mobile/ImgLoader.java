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

    public static void load(final String url, final ImageView iv) {
        if (iv == null || url == null || url.isEmpty()) return;
        iv.setTag(url);
        // 本地图片（file:/path）
        if (url.startsWith("file:")) {
            Bitmap lb = mem.get(url);
            if (lb != null) { iv.setImageBitmap(lb); return; }
            pool.execute(new Runnable() {
                public void run() {
                    Bitmap b = null;
                    try {
                        b = BitmapFactory.decodeFile(url.substring(5));
                    } catch (Exception ignored) {
                    }
                    final Bitmap fb = b;
                    if (fb == null) return;
                    mem.put(url, fb);
                    UI.post(new Runnable() {
                        public void run() {
                            if (url.equals(iv.getTag())) iv.setImageBitmap(fb);
                        }
                    });
                }
            });
            return;
        }
        Bitmap cached = mem.get(url);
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
                        bmp = BitmapFactory.decodeFile(f.getAbsolutePath());
                    }
                    if (bmp == null) {
                        bmp = download(url, f);
                    }
                } catch (Exception ignored) {
                }
                final Bitmap fb = bmp;
                if (fb == null) return;
                mem.put(url, fb);
                UI.post(new Runnable() {
                    public void run() {
                        if (url.equals(iv.getTag())) iv.setImageBitmap(fb);
                    }
                });
            }
        });
    }

    private static Bitmap download(String url, File cacheFile) throws Exception {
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
        return BitmapFactory.decodeFile(cacheFile.getAbsolutePath());
    }
}
