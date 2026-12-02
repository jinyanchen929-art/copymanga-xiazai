package com.copymanga.mobile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;

/**
 * copyapi 接入层（对齐 Venera copy_manga.js 1.4.3）。
 *
 * 背景 —— 为什么单独抽一层：
 * ------------------------------------------------------------------
 * 之前手机端"海外/国内线路图全部加载不出来 + 下载不到图"，根因有两处，
 * 都集中在「线路 → 请求」这一段，而图片 CDN 本身是好的（带 UA+Referer
 * 就能拿到 200 + 完整字节）。
 *
 *  1) 国内线路(region=1)缺失 request_id：
 *     Venera 的做法是把 getReqID() 换到的 request_id **直接拼进 chapter2 /
 *     comic2 / chapters 的查询串**；而旧 Api.withRequestId() 只在一个
 *     path 里"恰好含 request_id= 字面量"时才替换，手机端所有 path 都没写
 *     这个占位符 → 国内线路从未真正带上它 → 服务端返回 results:null。
 *
 *  2) 线路与请求头 / 查询串不一致：
 *     Venera 的 region 既是 header 也是 in_mainland 的依据；海外(0)用
 *     in_mainland=true、国内(1)同样 true，但 request_id 只在国内换取。
 *     旧实现把 region 只放在 header，path 完全不体现线路，切换线路时
 *     请求体没有任何变化。
 *
 * 本类提供与 Venera 一致的三个能力，供 Api / ImgLoader / Downloader 复用：
 *  - requestId(region)       : 按线路换取并缓存 request_id
 *  - withRequestId(path)     : 将 request_id 拼入业务 path（幂等）
 *  - imageHeaders()          : 图片 CDN 专用请求头（COPY UA + Referer）
 *  - qualityVariant/degrade  : 图片画质变体与回退
 *
 * 注意：本类只做"线路参数 + 图片 URL"的规范化，不负责 API 业务请求，
 * 也不执行任何 JS，保持与现有 Api 的完全兼容。
 */
public final class CopyApi {
    private CopyApi() {}

    /** Venera copy_manga.js: reqIdUrl */
    private static final String REQ_ID_URL =
            "https://marketing.aiacgn.com/api/v2/adopr/query3/?format=json&ident=200100001";

    /** 图片 CDN 请求头（Venera issue #232：Safari UA 已被禁用，必须用 COPY UA） */
    public static final String IMAGE_UA = "COPY/3.0.6";
    public static final String IMAGE_REFERER = "https://www.copy20.com/";
    public static final String IMAGE_REFERER_ALT = "https://www.mangacopy.com/";
    public static final String IMAGE_ACCEPT = "image/avif,image/webp,image/apng,image/*,*/*;q=0.8";
    private static final String BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36";

    /** request_id 缓存（互斥：region 切换时按 region 分别缓存） */
    private static volatile String cachedId = "";
    private static volatile String cachedRegion = "";
    private static volatile long cachedAt = 0;
    private static final long TTL_MS = 60_000L;

    /**
     * 按线路换取 request_id（对齐 Venera getReqID）。
     * region=0（海外）返回空串且不发请求；region=1（国内）向 marketing 换取。
     * 失败时返回上次成功值（Venera 分支的 updateReqIdSync 同款策略）。
     */
    public static String requestId(String region) {
        if (!"1".equals(region)) return "";
        long now = System.currentTimeMillis();
        if (!cachedId.isEmpty() && cachedRegion.equals(region)
                && now - cachedAt < TTL_MS) return cachedId;

        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(REQ_ID_URL).openConnection();
            c.setRequestMethod("GET");
            c.setConnectTimeout(6000);
            c.setReadTimeout(8000);
            c.setRequestProperty("User-Agent", Api.UA);
            c.setRequestProperty("source", "copyApp");
            c.setRequestProperty("platform", "3");
            c.setRequestProperty("Accept", "application/json");
            c.setRequestProperty("region", "1");
            if (c.getResponseCode() != 200) return cachedId;
            InputStream in = c.getInputStream();
            if ("gzip".equalsIgnoreCase(c.getContentEncoding())) in = new GZIPInputStream(in);
            String body = readAll(in);
            JSONObject j = new JSONObject(body);
            JSONObject results = j.optJSONObject("results");
            String id = results == null ? "" : results.optString("request_id", "");
            if (!id.isEmpty()) {
                cachedId = id;
                cachedRegion = region;
                cachedAt = now;
            }
            return id;
        } catch (Exception e) {
            return cachedId;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /**
     * 把 request_id 拼入业务 path（Venera 风格，幂等）。
     *
     * 与旧实现的关键区别：不要求 path 里预先写好 "request_id=" 占位符；
     * 对 Venera 明确要求的三类接口（chapter2 / comic2 / chapters）一律
     * 追加 request_id 查询串，海外线路追加空值（request_id=），国内填真实值。
     * 其它接口原样返回，避免给搜索/排行等无关接口引入多余参数。
     */
    public static String withRequestId(String path, String region) {
        if (path == null || path.isEmpty()) return path;
        boolean need = path.contains("/chapter2/") || path.contains("/comic2/")
                || path.contains("/chapters");
        if (!need) return path;
        String id = requestId(region);
        // 已有占位符（含 http://...request_id= 空值）→ 替换，避免重复拼接
        int p = path.indexOf("request_id=");
        if (p >= 0) {
            int end = p + "request_id=".length();
            while (end < path.length() && path.charAt(end) != '&' && path.charAt(end) != '#') end++;
            return path.substring(0, p) + "request_id=" + id + path.substring(end);
        }
        return path + (path.contains("?") ? "&" : "?") + "request_id=" + id;
    }

    /** 画质变体：原始图 → c{N}x.webp（与 Venera loadEp 同一正则） */
    public static String qualityVariant(String url, String q) {
        if (url == null || url.isEmpty() || q == null || q.isEmpty()) return url;
        return url.replaceAll("([./])c\\d+x\\.[a-zA-Z]+$", "$1c" + q + "x.webp");
    }

    /** 降级回原始尺寸（c800x.jpg），用于高清变体 404 的兜底 */
    public static String degrade(String url) {
        if (url == null || !url.matches(".*\\.c(1200|1500|2000)x\\.[a-zA-Z]+$")) return null;
        return url.replaceAll("\\.c\\d+x\\.[a-zA-Z]+$", ".c800x.jpg");
    }

    /**
     * 图片 CDN 请求头组：与桌面端/ImgLoader 的多套头策略一致。
     * 第 1 套必须是 COPY UA + copy20 Referer（Venera issue #232 已验证可用）。
     */
    public static String[][] imageHeaderSets() {
        return new String[][]{
                {IMAGE_UA, IMAGE_REFERER, IMAGE_ACCEPT},
                {IMAGE_UA, IMAGE_REFERER_ALT, IMAGE_ACCEPT},
                {BROWSER_UA, IMAGE_REFERER, IMAGE_ACCEPT},
        };
    }

    /** 章节 contents 兼容 URL 字符串与 {"url": "..."} 对象（Venera 节点约定） */
    public static String contentUrl(Object o) {
        if (o instanceof String) return (String) o;
        if (o instanceof JSONObject) return ((JSONObject) o).optString("url", "");
        return "";
    }

    /** 从 chapter2 的 results 中兼容提取图片 URL（results.chapter 或 results 本身） */
    public static List<String> contents(JSONObject r) {
        List<String> out = new ArrayList<String>();
        if (r == null) return out;
        JSONObject ch = r.optJSONObject("chapter");
        if (ch == null) ch = r;
        JSONArray contents = ch.optJSONArray("contents");
        if (contents == null) return out;
        for (int i = 0; i < contents.length(); i++) {
            String u = contentUrl(contents.opt(i));
            if (!u.isEmpty()) out.add(u);
        }
        return out;
    }

    private static String readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        in.close();
        return new String(bos.toByteArray(), "UTF-8");
    }
}
