package com.copymanga.mobile;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** 设置持久化：当前 API、自定义 API、画质、阅读进度 */
public class Prefs {
    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences("copymanga", Context.MODE_PRIVATE);
    }

    // ---------- 当前 API ----------
    public static String hostName(Context c) {
        return sp(c).getString("host_name", Api.BUILTIN_HOSTS[0].name);
    }

    public static String hostUrl(Context c) {
        return sp(c).getString("host_url", Api.BUILTIN_HOSTS[0].url);
    }

    public static void setHost(Context c, String name, String url) {
        sp(c).edit().putString("host_name", name).putString("host_url", url).apply();
    }

    /** 全部可选域名：内置 + 自定义 */
    public static List<Api.Host> allHosts(Context c) {
        List<Api.Host> list = new ArrayList<>();
        for (Api.Host h : Api.BUILTIN_HOSTS) list.add(h);
        for (Api.Host h : customHosts(c)) list.add(h);
        return list;
    }

    public static List<Api.Host> customHosts(Context c) {
        List<Api.Host> list = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(sp(c).getString("custom_hosts", "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String n = o.optString("name", "");
                String u = o.optString("url", "");
                String pl = o.optString("platform", "1");
                String ver = o.optString("version", "3.0.6");
                if (!n.isEmpty() && !u.isEmpty())
                    list.add(new Api.Host(n, u, false, pl, ver));
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    public static void addCustomHost(Context c, String name, String url) {
        addCustomHost(c, name, url, "1");
    }

    /** 添加自定义域名（platform: "1"=Web API，"3"=App API 需签名） */
    public static void addCustomHost(Context c, String name, String url, String platform) {
        List<Api.Host> list = customHosts(c);
        JSONArray arr = new JSONArray();
        boolean replaced = false;
        for (Api.Host h : list) {
            try {
                    JSONObject o = new JSONObject();
                if (h.name.equals(name)) {
                    o.put("name", name);
                    o.put("url", url);
                    o.put("platform", platform);
                    o.put("version", "3".equals(platform) ? "3.0.6" : "2025.08.15");
                    replaced = true;
                } else {
                    o.put("name", h.name);
                    o.put("url", h.url);
                    o.put("platform", h.platform);
                    o.put("version", h.version);
                }
                arr.put(o);
            } catch (Exception ignored) {
            }
        }
        if (!replaced) {
            try {
                JSONObject o = new JSONObject();
                o.put("name", name);
                o.put("url", url);
                o.put("platform", platform);
                o.put("version", "3".equals(platform) ? "3.0.6" : "2025.08.15");
                arr.put(o);
            } catch (Exception ignored) {
            }
        }
        sp(c).edit().putString("custom_hosts", arr.toString()).apply();
    }

    public static void removeCustomHost(Context c, String name) {
        JSONArray arr = new JSONArray();
        for (Api.Host h : customHosts(c)) {
            if (h.name.equals(name)) continue;
            try {
                JSONObject o = new JSONObject();
                o.put("name", h.name);
                o.put("url", h.url);
                arr.put(o);
            } catch (Exception ignored) {
            }
        }
        sp(c).edit().putString("custom_hosts", arr.toString()).apply();
    }

    // ---------- 画质 ----------
    public static boolean highQuality(Context c) {
        return sp(c).getBoolean("hd", false);
    }

    public static void setHighQuality(Context c, boolean v) {
        sp(c).edit().putBoolean("hd", v).apply();
    }

    // ---------- API 实例 ----------
    public static Api getApi(Context c) {
        String url = hostUrl(c);
        String platform = "1";
        String version = "2025.08.15";
        for (Api.Host h : allHosts(c)) {
            if (h.name.equals(hostName(c)) && h.url.equals(url)) {
                platform = h.platform;
                version = h.version;
                break;
            }
        }
        Api a = new Api(hostName(c), url, platform, version);
        a.rankHostPref = rankHost(c);
        a.ctx = c.getApplicationContext();
        return a;
    }

    // ---------- 阅读进度 ----------
    /** 保存：漫画|章节 → 页码（从 0 开始） */
    public static void saveProgress(Context c, String comic, String chapter, int page, int total) {
        sp(c).edit()
                .putInt("pg:" + comic + "|" + chapter, page)
                .putInt("pt:" + comic + "|" + chapter, total)
                .putString("last:" + comic, chapter)
                .apply();
    }

    public static int progressPage(Context c, String comic, String chapter) {
        return sp(c).getInt("pg:" + comic + "|" + chapter, 0);
    }

    public static int progressTotal(Context c, String comic, String chapter) {
        return sp(c).getInt("pt:" + comic + "|" + chapter, 0);
    }

    /** 最近阅读的章节名（无则空串） */
    public static String lastChapter(Context c, String comic) {
        return sp(c).getString("last:" + comic, "");
    }

    /** 章节是否已读（进度到达末页） */
    public static boolean chapterFinished(Context c, String comic, String chapter) {
        int total = progressTotal(c, comic, chapter);
        return total > 0 && progressPage(c, comic, chapter) >= total - 1;
    }

    // ---------- 阅读模式（全局配置，两端通用） ----------
    /** 阅读模式：0=左右翻页  1=上下滚动 */
    public static final int MODE_PAGER = 0;
    public static final int MODE_SCROLL = 1;

    /** 全局阅读模式（设置页可切换，对所有页面生效） */
    public static int readerMode(Context c) {
        return sp(c).getInt("reader_mode", MODE_PAGER);
    }

    public static void setReaderMode(Context c, int mode) {
        sp(c).edit().putInt("reader_mode", mode == MODE_SCROLL ? MODE_SCROLL : MODE_PAGER).apply();
    }

    // ---------- 下载并发数 ----------
    /** 并发下载任务数（1-8，默认 3） */
    public static int concurrentDownloads(Context c) {
        int v = sp(c).getInt("dl_concurrent", 3);
        return Math.max(1, Math.min(8, v));
    }

    public static void setConcurrentDownloads(Context c, int v) {
        sp(c).edit().putInt("dl_concurrent", Math.max(1, Math.min(8, v))).apply();
    }

    // ---------- 原始 KV（供 LocalStore 使用） ----------
    public static String raw(Context c, String key, String def) {
        return sp(c).getString(key, def);
    }

    public static void putRaw(Context c, String key, String value) {
        sp(c).edit().putString(key, value).apply();
    }

    // ---------- 排行榜：上次可用的镜像站（加速二次加载） ----------
    public static int rankHost(Context c) {
        return sp(c).getInt("rank_host", 0);
    }

    public static void setRankHost(Context c, int idx) {
        sp(c).edit().putInt("rank_host", idx).apply();
    }
}
