package com.copymanga.mobile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * 【v2.8】拷贝漫画源的自动更新（对齐 Venera venera-configs 的做法）。
 *
 * 背景：
 *  Venera 的源是「index.json 登记 + 单文件 js 实现」的结构，
 *  源作者更新 js 后，客户端只需比对 index.json 里的 version 就能知道要不要更新。
 *
 * 我们的做法（只取我们真正需要的部分，不执行 js）：
 *  1) GET index.json → 找 key == "copy_manga" 的 version
 *  2) 与本地记录的版本比较，不同则继续
 *  3) GET copy_manga.js（纯文本）→ 用正则解析几个静态常量：
 *       static defaultApiUrl       = 'api.copy2000.online'   默认 API 域名
 *       static defaultCopyRegion   = "0"                     默认线路（0=海外/1=国内）
 *       static defaultImageQuality = "1500"                   默认画质
 *       region 设置项默认值 / search_api 默认值（可选）
 *  4) 写入 Prefs，供 Api 使用；记录新版本号
 *
 * 安全性：**只做文本解析，不执行任何 js**，避免任意代码执行。
 */
public class SourceUpdater {

    /** 源登记表（Venera 官方） */
    public static final String INDEX_URL =
            "https://cdn.jsdelivr.net/gh/venera-app/venera-configs@main/index.json";
    /** 源实现文件（由 index.json 的 fileName 决定，这里固定 copy_manga.js） */
    public static final String SOURCE_URL =
            "https://cdn.jsdelivr.net/gh/venera-app/venera-configs@main/copy_manga.js";
    /** 我们在 index.json 里关心的 key */
    public static final String SOURCE_KEY = "copy_manga";

    /** 检查+应用更新的结果 */
    public static class Result {
        public boolean checked = false;      // 是否成功取到 index.json
        public boolean updated = false;      // 是否应用了新配置
        public String remoteVersion = "";    // 远端版本
        public String localVersion = "";     // 本地已记录版本
        public String apiUrl = "";           // 解析出的默认 API 域名
        public String region = "";           // 解析出的默认线路
        public String imageQuality = "";     // 解析出的默认画质
        public String error = "";
    }

    /**
     * 检查并（在有新版本时）应用更新。耗时操作，必须在子线程调用。
     *
     * @param force true = 无论版本是否相同都重新解析一次配置（用于「强制刷新」按钮）
     */
    public static Result checkAndUpdate(android.content.Context ctx, boolean force) {
        Result r = new Result();
        r.localVersion = Prefs.sourceVersion(ctx);
        try {
            // ---------- 1) 读 index.json，找 copy_manga 的版本 ----------
            String index = httpGet(INDEX_URL);
            if (index == null) { r.error = "无法获取源索引"; return r; }
            r.checked = true;

            String remoteVer = "";
            JSONArray arr = new JSONArray(index);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                if (SOURCE_KEY.equals(o.optString("key", ""))) {
                    remoteVer = o.optString("version", "");
                    break;
                }
            }
            if (remoteVer.isEmpty()) { r.error = "索引里找不到 copy_manga"; return r; }
            r.remoteVersion = remoteVer;

            // 版本没变且非强制 → 直接返回（省一次 js 下载）
            if (!force && remoteVer.equals(r.localVersion)) return r;

            // ---------- 2) 下载 copy_manga.js，解析静态常量 ----------
            String js = httpGet(SOURCE_URL);
            if (js == null) { r.error = "无法获取源文件"; return r; }

            String apiUrl = find(js, "static\\s+defaultApiUrl\\s*=\\s*['\"]([^'\"]+)['\"]");
            String region = find(js, "static\\s+defaultCopyRegion\\s*=\\s*[\"']([^\"']+)[\"']");
            String quality = find(js, "static\\s+defaultImageQuality\\s*=\\s*[\"']([^\"']+)[\"']");

            // 【v3.0 修复】Venera 源里的 defaultApiUrl 是 App API 域名
            //   （1.4.3 = api.copy2000.online, platform=3），实测其 chapter2
            //   恒返回 results:null → 手机端两种线路都拿不到图、下载为空。
            //   服务端目前只经 Web API(platform=1) 下发完整 contents，因此
            //   这里不直接采用源里的 App 域名，而是映射到可用的 Web API 入口。
            //   保留 r.apiUrl 原始值供 UI 展示（用户仍可在源配置页看到官方值）。
            r.apiUrl = apiUrl;
            r.region = region;
            r.imageQuality = quality;

            String usableHost = usableWebHost(apiUrl);

            // ---------- 3) 落库 ----------
            Prefs.setSourceVersion(ctx, remoteVer);
            if (!usableHost.isEmpty()) Prefs.setAutoApiHost(ctx, usableHost);
            if (!region.isEmpty()) Prefs.setAutoRegion(ctx, region);
            if (!quality.isEmpty()) Prefs.setImageQuality(ctx, quality);
            Prefs.setSourceUpdatedAt(ctx, System.currentTimeMillis());
            r.updated = true;
            android.util.Log.i("CopyManga",
                    "source updated v" + remoteVer + " api=" + apiUrl
                            + " region=" + region + " q=" + quality);
        } catch (Exception e) {
            r.error = e.getMessage() == null ? "更新失败" : e.getMessage();
        }
        return r;
    }

    private static String find(String src, String regex) {
        Matcher m = Pattern.compile(regex).matcher(src);
        return m.find() ? m.group(1) : "";
    }

    /**
     * 【v3.0】把 Venera 源下发的 App API 域名映射到可用的 Web API 域名。
     * App API(platform=3) 的 chapter2 当前恒为空(results:null)，而 Web API 正常。
     * 若源里已是 Web 域名则原样返回。
     */
    private static String usableWebHost(String srcHost) {
        if (srcHost == null || srcHost.isEmpty()) return "";
        // 已是可用的 Web API 域名 → 直接用
        for (Api.Host h : Api.BUILTIN_HOSTS) {
            if (h.platform.equals("1") && h.url.contains("//" + srcHost + "/"))
                return srcHost;
        }
        // App API 域名 → 映射到第一个 Web API 域名（实测可返回完整章节图）
        for (Api.Host h : Api.BUILTIN_HOSTS) {
            if (h.platform.equals("1")) {
                String u = h.url.replace("https://", "").replace("/api/v3", "");
                return u;
            }
        }
        return srcHost;
    }

    /** 简易 GET（跟随重定向、支持 gzip） */
    private static String httpGet(String url) throws Exception {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestMethod("GET");
            c.setConnectTimeout(10000);
            c.setReadTimeout(15000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) CopyManga");
            c.setRequestProperty("Accept", "*/*");
            int code = c.getResponseCode();
            if (code != 200) return null;
            InputStream in = c.getInputStream();
            if ("gzip".equalsIgnoreCase(c.getContentEncoding())) in = new GZIPInputStream(in);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            return new String(bos.toByteArray(), "UTF-8");
        } finally {
            if (c != null) c.disconnect();
        }
    }
}
