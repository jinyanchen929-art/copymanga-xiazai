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

    /**
     * 【v2.9】一次性迁移：v2.8 把"拷贝漫画·海外/国内"插到了内置列表最前，
     * 导致默认线路从 api.copy4000.com 变成了 api.copy202601.com。
     * 该线路实测章节 total:0、图片 CDN 不可用 → 老用户升级后表现为"图片全白"。
     *
     * 这里把已存储的这两个值重置回可用的默认线路（一次性，不会再覆盖用户后续选择）。
     */
    public static void migrateOnce(Context c) {
        if (sp(c).getBoolean("migrated_v29", false)) return;
        String n = hostName(c);
        if ("拷贝漫画·海外".equals(n) || "拷贝漫画·国内".equals(n)) {
            // 默认线路必须是实际可用的入口
            for (Api.Host h : Api.BUILTIN_HOSTS) {
                if (!h.builtin || h.platform.equals("3")) continue;  // 只挑 Web API 里第一个
                setHost(c, h.name, h.url);
                break;
            }
        }
        sp(c).edit().putBoolean("migrated_v29", true).apply();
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

    // ---------- 【v2.7】账号 ----------
    public static String token(Context c) {
        return sp(c).getString("token", "");
    }

    public static void setToken(Context c, String t) {
        sp(c).edit().putString("token", t == null ? "" : t).apply();
    }

    public static boolean loggedIn(Context c) {
        return !token(c).isEmpty();
    }

    public static String userName(Context c) {
        return sp(c).getString("username", "");
    }

    public static void setUserName(Context c, String u) {
        sp(c).edit().putString("username", u == null ? "" : u).apply();
    }

    public static void logout(Context c) {
        sp(c).edit().remove("token").remove("username").apply();
    }

    // ---------- 【v2.7】设备指纹轮换（对齐 Venera auto_clear_device_info） ----------
    public static boolean autoClearDevice(Context c) {
        return sp(c).getBoolean("auto_clear_device", false);
    }

    public static void setAutoClearDevice(Context c, boolean v) {
        sp(c).edit().putBoolean("auto_clear_device", v).apply();
    }

    /** 清掉设备指纹，下次请求会重新随机生成一套 */
    public static void clearDeviceFingerprint(Context c) {
        sp(c).edit()
                .remove("dev_deviceinfo").remove("dev_device").remove("dev_pseudoid")
                .apply();
    }

    // ---------- 【v2.8】源自动更新（index.json / copy_manga.js） ----------
    public static String sourceVersion(Context c) {
        return sp(c).getString("src_version", "");
    }

    public static void setSourceVersion(Context c, String v) {
        sp(c).edit().putString("src_version", v == null ? "" : v).apply();
    }

    public static long sourceUpdatedAt(Context c) {
        return sp(c).getLong("src_updated_at", 0);
    }

    public static void setSourceUpdatedAt(Context c, long t) {
        sp(c).edit().putLong("src_updated_at", t).apply();
    }

    /** 源自动更新解析出的默认 API 域名（空 = 未获取过） */
    public static String autoApiHost(Context c) {
        return sp(c).getString("src_api_host", "");
    }

    public static void setAutoApiHost(Context c, String h) {
        sp(c).edit().putString("src_api_host", h == null ? "" : h).apply();
    }

    /** 源自动更新解析出的默认线路（0=海外 / 1=国内） */
    public static String autoRegion(Context c) {
        return sp(c).getString("src_region", "");
    }

    public static void setAutoRegion(Context c, String r) {
        sp(c).edit().putString("src_region", r == null ? "" : r).apply();
    }

    /** 画质：Venera 的 defaultImageQuality（"800"/"1200"/"1500"） */
    public static String imageQuality(Context c) {
        return sp(c).getString("img_quality", "1500");
    }

    public static void setImageQuality(Context c, String q) {
        sp(c).edit().putString("img_quality", q == null ? "1500" : q).apply();
    }

    /**
     * 【v2.8】线路覆盖：空 = 跟随当前入口的 region；"0"=强制海外；"1"=强制国内。
     * 单列一个开关比在域名列表里找两个同名 URL 的条目直观得多。
     */
    public static String regionOverride(Context c) {
        return sp(c).getString("region_override", "");
    }

    public static void setRegionOverride(Context c, String r) {
        sp(c).edit().putString("region_override", r == null ? "" : r).apply();
    }

    // ---------- API 实例 ----------
    public static Api getApi(Context c) {
        String url = hostUrl(c);
        String platform = "1";
        String version = "2025.08.15";
        String region = "0";
        for (Api.Host h : allHosts(c)) {
            if (h.name.equals(hostName(c)) && h.url.equals(url)) {
                platform = h.platform;
                version = h.version;
                region = h.region;
                break;
            }
        }
        Api a = new Api(hostName(c), url, platform, version);
        a.rankHostPref = rankHost(c);
        a.ctx = c.getApplicationContext();
        // 【v2.7】把登录 Token 注入实例，否则登录了请求也不会带授权
        a.token = token(c);
        // 【v2.8】线路：优先用该入口自己的 region；用户没选特定入口时用源自动更新的默认值
        a.region = region != null ? region : "0";
        // 用户显式切换的线路覆盖（海外/国内）
        String ov = regionOverride(c);
        if (!ov.isEmpty()) a.region = ov;
        return a;
    }

    // ---------- 阅读进度（v1.8：source 区分在线/本地，双写 + 旧 key 兜底） ----------
    public static final String SRC_LOCAL = "local";
    public static final String SRC_ONLINE = "online";

    /** 新 key 分隔符转义：漫画名/章节名本身含 '|' 时避免歧义 */
    private static String safeKey(String s) {
        return s == null ? "" : s.replace("|", "_");
    }

    /** 新 key：pg:{comic}|{chapter}[|{source}] */
    private static String progressKey(String comic, String chapter, String source) {
        String base = safeKey(comic) + "|" + safeKey(chapter);
        return (source == null || source.isEmpty()) ? base : base + "|" + safeKey(source);
    }

    /** 旧 key（保留不删，供升级后兜底读取老进度） */
    private static String oldProgressKey(String comic, String chapter) {
        return (comic == null ? "" : comic) + "|" + (chapter == null ? "" : chapter);
    }

    private static String lastKey(String comic, String source) {
        return (source == null || source.isEmpty())
                ? safeKey(comic) : safeKey(comic) + "|" + safeKey(source);
    }

    /** 保存：漫画|章节[|source] → 页码（新 key 为主，旧 key 同步写以保持老版本可读） */
    public static void saveProgress(Context c, String comic, String chapter, int page, int total) {
        saveProgress(c, comic, chapter, page, total, SRC_LOCAL);
    }

    public static void saveProgress(Context c, String comic, String chapter, int page, int total,
                                    String source) {
        String newPg = "pg:" + progressKey(comic, chapter, source);
        String newPt = "pt:" + progressKey(comic, chapter, source);
        String oldPg = "pg:" + oldProgressKey(comic, chapter);
        String oldPt = "pt:" + oldProgressKey(comic, chapter);
        String newLast = "last:" + lastKey(comic, source);
        String oldLast = "last:" + (comic == null ? "" : comic);
        SharedPreferences.Editor e = sp(c).edit();
        e.putInt(newPg, page).putInt(newPt, total).putString(newLast, chapter);
        e.putInt(oldPg, page).putInt(oldPt, total).putString(oldLast, chapter);
        e.apply();
    }

    public static int progressPage(Context c, String comic, String chapter) {
        return progressPage(c, comic, chapter, SRC_LOCAL);
    }

    public static int progressPage(Context c, String comic, String chapter, String source) {
        SharedPreferences s = sp(c);
        int v = s.getInt("pg:" + progressKey(comic, chapter, source), -1);
        if (v < 0) v = s.getInt("pg:" + oldProgressKey(comic, chapter), 0);
        return v;
    }

    public static int progressTotal(Context c, String comic, String chapter) {
        return progressTotal(c, comic, chapter, SRC_LOCAL);
    }

    public static int progressTotal(Context c, String comic, String chapter, String source) {
        SharedPreferences s = sp(c);
        int v = s.getInt("pt:" + progressKey(comic, chapter, source), -1);
        if (v < 0) v = s.getInt("pt:" + oldProgressKey(comic, chapter), 0);
        return v;
    }

    /** 最近阅读的章节名（新 key 优先，旧 key 兜底；无则空串） */
    public static String lastChapter(Context c, String comic) {
        return lastChapter(c, comic, SRC_LOCAL);
    }

    public static String lastChapter(Context c, String comic, String source) {
        SharedPreferences s = sp(c);
        String v = s.getString("last:" + lastKey(comic, source), "");
        if (v == null || v.isEmpty()) v = s.getString("last:" + (comic == null ? "" : comic), "");
        return v == null ? "" : v;
    }

    /** 章节是否已读（进度到达末页） */
    public static boolean chapterFinished(Context c, String comic, String chapter) {
        return chapterFinished(c, comic, chapter, SRC_LOCAL);
    }

    public static boolean chapterFinished(Context c, String comic, String chapter, String source) {
        int total = progressTotal(c, comic, chapter, source);
        return total > 0 && progressPage(c, comic, chapter, source) >= total - 1;
    }

    /** 【v1.8】在线收藏缓存 key（按账号隔离） */
    public static String onlineFavsKey(String account) {
        return "online_favs:" + (account == null ? "" : account);
    }

    /** 【v2.3】云端阅读记录缓存 key（按账号隔离，与 online_favs 同款） */
    public static String onlineReadHistoryKey(String account) {
        return "online_read_history:" + (account == null ? "" : account);
    }

    /** 【v1.8】下载队列持久化 key */
    public static final String DOWNLOAD_QUEUE_KEY = "dl_queue";

    // ---------- 阅读模式（全局配置，两端通用） ----------
    /** 阅读模式：-1=自动(按屏幕) 0=单页/左右翻页 1=上下滚动(条漫) 2=双页 3=长条滚动 */
    public static final int MODE_AUTO = -1;
    public static final int MODE_SINGLE = 0;
    public static final int MODE_PAGER = 0;      // 兼容旧常量（= MODE_SINGLE）
    public static final int MODE_SCROLL = 1;
    public static final int MODE_DOUBLE = 2;
    public static final int MODE_LONGSTRIP = 3;

    /** 图片适配基准：0=整页 1=整宽 2=原始尺寸 */
    public static final int FIT_PAGE = 0;
    public static final int FIT_WIDTH = 1;
    public static final int FIT_ORIGINAL = 2;

    // 阅读器设置项 key（整数型，统一走 rawInt/putRawInt）
    public static final String KEY_BRIGHTNESS = "rd_brightness";
    public static final String KEY_WARM_ON = "rd_warm_on";
    public static final String KEY_WARM_LEVEL = "rd_warm_level";
    public static final String KEY_FIT_MODE = "rd_fit_mode";
    public static final String KEY_SPREAD_T = "rd_spread_t100";
    public static final String KEY_SWIPE_CHAPTER = "rd_swipe_chapter";

    /** 全局阅读模式（设置页可切换，对所有页面生效；老用户旧值 0/1 无缝兼容） */
    public static int readerMode(Context c) {
        return sp(c).getInt("reader_mode", MODE_AUTO);
    }

    public static void setReaderMode(Context c, int mode) {
        int m = Math.max(MODE_AUTO, Math.min(MODE_LONGSTRIP, mode));
        sp(c).edit().putInt("reader_mode", m).apply();
    }

    // ---------- 阅读器显示/护眼/缩放设置（基于 rawInt/putRawInt） ----------
    /** 亮度百分比 0~100，默认 100（无蒙版） */
    public static int readerBrightness(Context c) {
        return Math.max(0, Math.min(100, rawInt(c, KEY_BRIGHTNESS, 100)));
    }

    public static void setReaderBrightness(Context c, int pct) {
        putRawInt(c, KEY_BRIGHTNESS, Math.max(0, Math.min(100, pct)));
    }

    /** 护眼滤镜开关（0/1，默认关） */
    public static boolean readerWarmOn(Context c) {
        return rawInt(c, KEY_WARM_ON, 0) != 0;
    }

    public static void setReaderWarmOn(Context c, boolean on) {
        putRawInt(c, KEY_WARM_ON, on ? 1 : 0);
    }

    /** 滑动到边界自动换章开关（全局，所有阅读模式共用；默认开，老用户零感知） */
    public static boolean swipeNextChapter(Context c) {
        return rawInt(c, KEY_SWIPE_CHAPTER, 1) != 0;
    }

    public static void setSwipeNextChapter(Context c, boolean on) {
        putRawInt(c, KEY_SWIPE_CHAPTER, on ? 1 : 0);
    }

    /** 护眼暖色强度百分比 0~100，默认 50 */
    public static int readerWarmLevel(Context c) {
        return Math.max(0, Math.min(100, rawInt(c, KEY_WARM_LEVEL, 50)));
    }

    public static void setReaderWarmLevel(Context c, int pct) {
        putRawInt(c, KEY_WARM_LEVEL, Math.max(0, Math.min(100, pct)));
    }

    /** 图片适配基准 FIT_PAGE/FIT_WIDTH/FIT_ORIGINAL，默认 FIT_PAGE */
    public static int readerFitMode(Context c) {
        int v = rawInt(c, KEY_FIT_MODE, FIT_PAGE);
        return (v >= FIT_PAGE && v <= FIT_ORIGINAL) ? v : FIT_PAGE;
    }

    public static void setReaderFitMode(Context c, int fit) {
        if (fit < FIT_PAGE || fit > FIT_ORIGINAL) fit = FIT_PAGE;
        putRawInt(c, KEY_FIT_MODE, fit);
    }

    /** 跨页大图宽高比阈值 ×100（默认 175 = 1.75，范围 160~200） */
    public static int readerSpreadT100(Context c) {
        return Math.max(160, Math.min(200, rawInt(c, KEY_SPREAD_T, 175)));
    }

    public static void setReaderSpreadT100(Context c, int t100) {
        putRawInt(c, KEY_SPREAD_T, Math.max(160, Math.min(200, t100)));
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

    // ---------- 【v3.2】图片下载并发（与章节并发分离） ----------
    /** 图片并发数：默认 6，范围 1~16。与章节并发独立配置。 */
    public static int concurrentImages(Context c) {
        int v = sp(c).getInt("dl_images_concurrent", 6);
        return Math.max(1, Math.min(16, v));
    }

    public static void setConcurrentImages(Context c, int v) {
        sp(c).edit().putInt("dl_images_concurrent", Math.max(1, Math.min(16, v))).apply();
    }

    // ---------- 下载自动重试策略（v1.7） ----------
    /** 自动重试次数上限（0=不自动重试，最大 10，默认 3） */
    public static int maxRetries(Context c) {
        int v = sp(c).getInt("dl_max_retry", 3);
        return Math.max(0, Math.min(10, v));
    }

    public static void setMaxRetries(Context c, int v) {
        sp(c).edit().putInt("dl_max_retry", Math.max(0, Math.min(10, v))).apply();
    }

    /** 重试基础间隔（秒，1-60，默认 5）—— 实际间隔按次数递增 */
    public static int retryBaseSeconds(Context c) {
        int v = sp(c).getInt("dl_retry_base", 5);
        return Math.max(1, Math.min(60, v));
    }

    public static void setRetryBaseSeconds(Context c, int v) {
        sp(c).edit().putInt("dl_retry_base", Math.max(1, Math.min(60, v))).apply();
    }

    /**
     * 计算第 attempt 次重试应等待的毫秒数（递增间隔）。
     * attempt 从 1 开始：base, 2*base, 4*base … 并叠加随机抖动。
     */
    public static long retryDelayMs(Context c, int attempt) {
        int base = retryBaseSeconds(c) * 1000;
        int n = Math.max(1, Math.min(5, attempt));
        long ms = base * (1L << (n - 1));
        // 上限 5 分钟
        if (ms > 300_000L) ms = 300_000L;
        // 叠加 0~30% 随机抖动，避免多个任务同时重试形成尖峰
        double jitter = 1.0 + (Math.random() * 0.3);
        return (long) (ms * jitter);
    }

    // ---------- 请求伪装与地址变换（v1.7） ----------
    /** 是否启用请求伪装（随机化 UA / 请求头 / 时序） */
    public static boolean camouflage(Context c) {
        return sp(c).getBoolean("dl_camouflage", true);
    }

    public static void setCamouflage(Context c, boolean v) {
        sp(c).edit().putBoolean("dl_camouflage", v).apply();
    }

    /** 是否启用动态地址变换（失败域名冷却 + 轮转） */
    public static boolean endpointRotation(Context c) {
        return sp(c).getBoolean("dl_endpoint_rot", true);
    }

    public static void setEndpointRotation(Context c, boolean v) {
        sp(c).edit().putBoolean("dl_endpoint_rot", v).apply();
    }

    // ---------- 【v2.2】下载间隔：章节(秒) 与 图片(毫秒) 分开设置 ----------
    /**
     * 章节间隔（秒）：每完成一个章节任务后等待。
     * 兼容 v2.1 旧 key "dl_interval_sec" 作为默认值，升级后不丢失用户设置。
     */
    public static int chapterIntervalSec(Context c) {
        return sp(c).getInt("dl_chapter_interval_sec",
                sp(c).getInt("dl_interval_sec", 0));
    }

    public static void setChapterIntervalSec(Context c, int sec) {
        sp(c).edit().putInt("dl_chapter_interval_sec", Math.max(0, Math.min(60, sec))).apply();
    }

    /** 图片间隔（毫秒）：每张图片下载请求之间的等待（0=不等待） */
    public static int imageIntervalMs(Context c) {
        return sp(c).getInt("dl_image_interval_ms", 0);
    }

    public static void setImageIntervalMs(Context c, int ms) {
        sp(c).edit().putInt("dl_image_interval_ms", Math.max(0, Math.min(10000, ms))).apply();
    }

    // ---------- 原始 KV（供 LocalStore 使用） ----------
    public static String raw(Context c, String key, String def) {
        return sp(c).getString(key, def);
    }

    public static void putRaw(Context c, String key, String value) {
        sp(c).edit().putString(key, value).apply();
    }

    /** 【v3.1】整数型原始读写（身份认证模式等） */
    public static int rawInt(Context c, String key, int def) {
        try {
            return sp(c).getInt(key, def);
        } catch (Exception e) {
            return def;
        }
    }

    public static void putRawInt(Context c, String key, int v) {
        sp(c).edit().putInt(key, v).apply();
    }

    // ---------- 排行榜：上次可用的镜像站（加速二次加载） ----------
    public static int rankHost(Context c) {
        return sp(c).getInt("rank_host", 0);
    }

    public static void setRankHost(Context c, int idx) {
        sp(c).edit().putInt("rank_host", idx).apply();
    }

    // ---------- 【v3.1】漫画源设置（对齐 Venera 设置项） ----------

    /** 收藏排序方式：0=更新时间 / 1=阅读时间 / 2=名称 */
    public static int favoriteSort(Context c) {
        return sp(c).getInt("favorite_sort", 0);
    }

    public static void setFavoriteSort(Context c, int v) {
        sp(c).edit().putInt("favorite_sort", v).apply();
    }

    /** 搜索方式：false=基础API / true=网页API */
    public static boolean webSearch(Context c) {
        return sp(c).getBoolean("web_search", false);
    }

    public static void setWebSearch(Context c, boolean v) {
        sp(c).edit().putBoolean("web_search", v).apply();
    }
}
