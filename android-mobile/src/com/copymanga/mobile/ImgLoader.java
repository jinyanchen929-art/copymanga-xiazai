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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 图片加载：内存 LruCache + 磁盘缓存 + 4 线程下载 */
public class ImgLoader {

    /** 图片尺寸回传（origW/origH=原始宽高，decW/decH=采样解码后宽高） */
    public interface SizeCallback {
        void onSize(int origW, int origH, int decW, int decH);
    }

    /** 缓存 key → {origW, origH, decW, decH}，命中内存缓存时也能回传尺寸 */
    private static final ConcurrentHashMap<String, int[]> sizeCache =
            new ConcurrentHashMap<String, int[]>();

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

    /** 按目标宽度做采样解码（避免加载原图造成卡顿/内存暴涨）；out 顺带回传原始/解码尺寸 */
    private static Bitmap decodeSampled(String path, int reqWidth) {
        return decodeSampled(path, reqWidth, null);
    }

    private static Bitmap decodeSampled(String path, int reqWidth, int[] out) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, o);
            int origW = o.outWidth;
            int origH = o.outHeight;
            int sample = 1;
            if (reqWidth > 0 && o.outWidth > reqWidth) {
                while (o.outWidth / (sample * 2) >= reqWidth) sample *= 2;
            }
            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = sample;
            o2.inPreferredConfig = android.graphics.Bitmap.Config.RGB_565;
            Bitmap b = BitmapFactory.decodeFile(path, o2);
            if (out != null && out.length >= 4) {
                out[0] = origW;
                out[1] = origH;
                out[2] = b != null ? b.getWidth() : 0;
                out[3] = b != null ? b.getHeight() : 0;
            }
            return b;
        } catch (Throwable t) {
            return null;
        }
    }

    public static void load(final String url, final ImageView iv) {
        load(url, iv, 0, null);
    }

    /** 指定采样宽度 + 尺寸回调的加载（供双页半宽采样、跨页判定、缩放基准使用） */
    public static void load(final String url, final ImageView iv, final int reqWidth,
                            final SizeCallback cb) {
        load(url, iv, 0, reqWidth, cb);
    }

    /** 【v2.3】自动重试上限：弱网下最多再试 3 次（总计 4 次机会） */
    private static final int MAX_RETRY = 3;

    /**
     * 【v2.3】带重试与占位的加载。
     * 旧版失败时直接 return —— 页面永远黑屏，用户不知道发生了什么。
     * 新版：失败自动退避重试（1s/2s/4s），最终失败显示可识别的占位提示。
     */
    private static void load(final String url, final ImageView iv, final int attempt,
                             final int reqOverride, final SizeCallback cb) {
        if (iv == null || url == null || url.isEmpty()) return;
        int w = reqOverride > 0 ? reqOverride : iv.getWidth();
        if (w <= 0) w = screenWidth();
        final int req = w;
        final String ck = url + "@" + req;
        iv.setTag(url);

        // 【v2.3】首次尝试就放一个"加载中"占位，避免弱网时区域一片死黑什么都没
        if (attempt == 0 && cb == null) {
            UI.post(new Runnable() {
                public void run() {
                    if (url.equals(iv.getTag()) && iv.getDrawable() == null) {
                        iv.setImageBitmap(placeholder(req, "加载中…", false));
                    }
                }
            });
        }

        // 本地图片（file:/path）
        if (url.startsWith("file:")) {
            Bitmap lb = mem.get(ck);
            if (lb != null) {
                iv.setImageBitmap(lb);
                deliverSize(url, iv, ck, lb, cb);
                return;
            }
            pool.execute(new Runnable() {
                public void run() {
                    int[] sz = new int[4];
                    Bitmap b = decodeSampled(url.substring(5), req, sz);
                    sizeCache.put(ck, sz);
                    deliverBitmap(url, iv, b, ck, attempt, true, cb, sz);
                }
            });
            return;
        }
        Bitmap cached = mem.get(ck);
        if (cached != null) {
            iv.setImageBitmap(cached);
            deliverSize(url, iv, ck, cached, cb);
            return;
        }
        final File f = new File(diskDir, key(url) + ".img");
        pool.execute(new Runnable() {
            public void run() {
                Bitmap bmp = null;
                int[] sz = new int[4];
                try {
                    if (f.exists() && f.length() > 0) {
                        bmp = decodeSampled(f.getAbsolutePath(), req, sz);
                    }
                    if (bmp == null) {
                        bmp = download(url, f, req, sz);
                    }
                } catch (Exception ignored) {
                }
                if (bmp != null) sizeCache.put(ck, sz);
                deliverBitmap(url, iv, bmp, ck, attempt, false, cb, sz);
            }
        });
    }

    /** 内存缓存命中时回传尺寸（优先用记录的原始尺寸，否则回退位图尺寸） */
    private static void deliverSize(String url, ImageView iv, String ck, Bitmap bmp,
                                    SizeCallback cb) {
        if (cb == null || bmp == null) return;
        int[] sz = sizeCache.get(ck);
        int ow = sz != null && sz[0] > 0 ? sz[0] : bmp.getWidth();
        int oh = sz != null && sz[1] > 0 ? sz[1] : bmp.getHeight();
        cb.onSize(ow, oh, bmp.getWidth(), bmp.getHeight());
    }

    /** 统一交付：成功设图 / 失败重试 / 最终失败显示占位 */
    private static void deliverBitmap(final String url, final ImageView iv, final Bitmap bmp,
                                      final String ck, final int attempt, final boolean local,
                                      final SizeCallback cb, final int[] sz) {
        if (bmp != null) {
            mem.put(ck, bmp);
            UI.post(new Runnable() {
                public void run() {
                    if (iv.getParent() == null) return;
                    if (url.equals(iv.getTag())) {
                        iv.setImageBitmap(bmp);
                        if (cb != null) {
                            int ow = sz != null && sz[0] > 0 ? sz[0] : bmp.getWidth();
                            int oh = sz != null && sz[1] > 0 ? sz[1] : bmp.getHeight();
                            cb.onSize(ow, oh, bmp.getWidth(), bmp.getHeight());
                        }
                    }
                }
            });
            return;
        }
        // 失败 → 退避重试（1s、2s、4s），仍失败则显示占位
        if (attempt < MAX_RETRY) {
            long delay = 1000L << attempt;      // 1000 / 2000 / 4000
            UI.postDelayed(new Runnable() {
                public void run() {
                    if (!url.equals(iv.getTag())) return;   // 已被复用/切章
                    if (iv.getParent() == null) return;
                    load(url, iv, attempt + 1, 0, cb);
                }
            }, delay);
            return;
        }
        UI.post(new Runnable() {
            public void run() {
                if (iv.getParent() == null) return;
                if (!url.equals(iv.getTag())) return;
                int vw = iv.getWidth() > 0 ? iv.getWidth() : screenWidth();
                iv.setImageBitmap(placeholder(vw, "图片加载失败", true));
            }
        });
    }

    /** 【v2.3】生成占位图（深色底 + 提示文字），用于加载中/失败态 */
    private static Bitmap placeholder(int width, String text, boolean failed) {
        int w = width > 0 ? width : screenWidth();
        int h = (int) (w * 1.4f);
        try {
            Bitmap bm = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565);
            android.graphics.Canvas c = new android.graphics.Canvas(bm);
            c.drawColor(0xFF15151C);
            android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            p.setTextAlign(android.graphics.Paint.Align.CENTER);
            p.setColor(failed ? 0xFF9AA3B2 : 0xFF5B6272);
            p.setTextSize(Math.max(24f, h * 0.035f));
            c.drawText(text, w / 2f, h / 2f, p);
            if (failed) {
                android.graphics.Paint p2 = new android.graphics.Paint(p);
                p2.setTextSize(Math.max(16f, h * 0.022f));
                p2.setColor(0xFF6B7283);
                c.drawText("请检查网络后重试", w / 2f, h / 2f + h * 0.045f, p2);
            }
            return bm;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 下载图片。
     * 【v3.0】请求头统一走 CopyApi.imageHeaderSets()（Venera 对齐）：
     *   1) COPY UA + copy20 Referer  ← 唯一稳定可用组合
     *   2) COPY UA + mangacopy Referer
     *   3) 浏览器 UA 兜底
     * 旧实现内联的三套头与下载器不一致；venera-configs#232 证实拷贝 CDN
     * 禁用 Safari UA，统一后在线阅读与下载不会再出现"一个能看一个空白"。
     */
    private static Bitmap download(String url, File cacheFile, int reqWidth, int[] sz) throws Exception {
        // 【v2.9】先按请求的 URL（可能是高清变体 c1500x.webp）下载；
        //   失败再回退原始尺寸（c800x.jpg）——不同线路的 CDN 只提供部分尺寸，
        //   没有这一步就会出现"在线看整章空白"。
        Bitmap b = downloadWithHeaders(url, cacheFile, reqWidth, sz);
        if (b != null) return b;
        String fb = Api.degradeImageUrl(url);
        if (fb != null) {
            android.util.Log.i("CopyManga", "img fallback → " + fb);
            return downloadWithHeaders(fb, cacheFile, reqWidth, sz);
        }
        return null;
    }

    private static Bitmap downloadWithHeaders(String url, File cacheFile, int reqWidth, int[] sz) throws Exception {
        String[][] headerSets = CopyApi.imageHeaderSets();
        for (String[] hs : headerSets) {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(12000);
                c.setReadTimeout(25000);
                c.setRequestProperty("User-Agent", hs[0]);
                c.setRequestProperty("Referer", hs[1]);
                c.setRequestProperty("Accept", hs[2]);
                if (c.getResponseCode() != 200) continue;
                InputStream in = c.getInputStream();
                FileOutputStream out = new FileOutputStream(cacheFile);
                byte[] buf = new byte[16384];
                int n;
                long total = 0;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    total += n;
                }
                out.close();
                in.close();
                if (total <= 0) continue;      // 空响应 → 换下一套头
                return decodeSampled(cacheFile.getAbsolutePath(), reqWidth, sz);
            } catch (Exception e) {
                // 换下一套头重试
            } finally {
                if (c != null) c.disconnect();
            }
        }
        return null;
    }
}
