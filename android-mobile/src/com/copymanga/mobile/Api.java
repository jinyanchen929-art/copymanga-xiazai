package com.copymanga.mobile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.GZIPInputStream;

/**
 * 拷贝漫画 Web API 客户端（platform=1，无 HMAC 签名）。
 * 与桌面端 copymanga_app.py 使用同一套端点、请求头与图片页序算法。
 */
public class Api {

    public static final class ApiError extends Exception {
        public ApiError(String m) { super(m); }
    }

    public static final class Comic {
        public String name = "";
        public String pathWord = "";
        public String cover = "";
        public String author = "";
        public String status = "";
        public long popular = 0;
        public String brief = "";
    }

    public static final class Chapter {
        public String uuid = "";
        public String name = "";
        public String group = "";
        public int size = 0;
    }

    /** 域名条目（内置 + 用户自定义） */
    public static final class Host {
        public final String name;
        public final String url;
        public final boolean builtin;
        public Host(String name, String url, boolean builtin) {
            this.name = name; this.url = url; this.builtin = builtin;
        }
    }

    public static final Host[] BUILTIN_HOSTS = {
            new Host("api.copy4000.com", "https://api.copy4000.com/api/v3", true),
            new Host("api.2025copy.com", "https://api.2025copy.com/api/v3", true),
            new Host("api.copy3000.com", "https://api.copy3000.com/api/v3", true),
            new Host("api.copymanga.info", "https://api.copymanga.info/api/v3", true)
    };

    static final String UA = "COPY/3.0.0";
    static final String VER = "2025.08.15";
    public static final int PAGE_SIZE = 20;

    private final String base;
    public final String hostName;
    /** 上次可用的网页镜像下标（优先尝试） */
    public int rankHostPref = 0;
    /** 本次实际命中的镜像下标 */
    public int lastRankHostIdx = -1;

    public Api(String hostName, String baseUrl) {
        this.hostName = hostName;
        this.base = baseUrl;
    }

    public Api(Host h) {
        this(h.name, h.url);
    }

    /** 全部候选域名（当前域名优先，其余作为回退） */
    private List<Host> fallbackChain() {
        List<Host> chain = new ArrayList<>();
        chain.add(new Host(hostName, base, true));
        for (Host h : BUILTIN_HOSTS) {
            if (!h.url.equals(base)) chain.add(h);
        }
        return chain;
    }

    // ---------------- 底层 HTTP ----------------

    private String readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        in.close();
        return new String(bos.toByteArray(), "UTF-8");
    }

    private JSONObject requestRaw(String baseUrl, String path) throws Exception {
        URL url = new URL(baseUrl + path);
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setRequestMethod("GET");
        c.setConnectTimeout(12000);
        c.setReadTimeout(15000);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Accept", "application/json");
        c.setRequestProperty("Accept-Encoding", "gzip");
        c.setRequestProperty("platform", "1");
        c.setRequestProperty("version", VER);
        c.setRequestProperty("webp", "1");
        c.setRequestProperty("region", "1");

        int code = c.getResponseCode();
        if (code == 210) throw new ApiError("风控拦截 (210)");
        if (code != 200) throw new ApiError("HTTP " + code);

        InputStream in = c.getInputStream();
        if ("gzip".equalsIgnoreCase(c.getContentEncoding())) in = new GZIPInputStream(in);
        String body = readAll(in);
        c.disconnect();

        if (body == null || body.isEmpty()) throw new ApiError("空响应");
        if (body.trim().startsWith("<")) throw new ApiError("域名不可用（返回HTML）");

        JSONObject data = new JSONObject(body);
        Object codeObj = data.opt("code");
        if (codeObj != null && !"200".equals(String.valueOf(codeObj))) {
            throw new ApiError("code=" + codeObj);
        }
        Object results = data.opt("results");
        return results instanceof JSONObject ? (JSONObject) results : data;
    }

    /** 直接请求当前域名（不回调） */
    private JSONObject request(String path) throws Exception {
        return requestRaw(base, path);
    }

    /** 依次尝试候选域名 */
    private JSONObject requestWithFallback(String path) throws Exception {
        Exception last = null;
        for (Host h : fallbackChain()) {
            try {
                return requestRaw(h.url, path);
            } catch (Exception e) {
                last = e;
            }
        }
        throw last instanceof ApiError ? (ApiError) last : new ApiError(String.valueOf(
                last == null ? "请求失败" : last.getMessage()));
    }

    // ---------------- 解析 ----------------

    private String joinArr(JSONArray a) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < a.length(); i++) {
            if (i > 0) sb.append(" / ");
            Object o = a.opt(i);
            if (o instanceof JSONObject) sb.append(((JSONObject) o).optString("name", ""));
            else if (o != null) sb.append(String.valueOf(o));
        }
        return sb.toString();
    }

    private Comic parseComic(JSONObject c) {
        Comic cm = new Comic();
        cm.name = c.optString("name", "");
        cm.pathWord = c.optString("path_word", "");
        cm.cover = c.optString("cover", "");
        cm.author = c.optJSONArray("author") != null ? joinArr(c.optJSONArray("author"))
                : c.optString("author", "");
        cm.status = c.optString("status", "");
        cm.popular = c.optLong("popular", 0);
        cm.brief = c.optString("brief", "");
        return cm;
    }

    private List<Comic> parseComicList(JSONArray arr) {
        List<Comic> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            JSONObject c = o.optJSONObject("comic");
            if (c == null) c = o;
            Comic cm = parseComic(c);
            if (cm.name.isEmpty() || cm.pathWord.isEmpty()) continue;
            out.add(cm);
        }
        return out;
    }

    // ---------------- 端点 ----------------

    /** 最新更新 */
    public List<Comic> latest(int offset) throws Exception {
        JSONObject r = requestWithFallback("/comics?limit=" + PAGE_SIZE + "&offset=" + offset
                + "&ordering=-datetime_updated");
        return parseComicList(r.optJSONArray("list"));
    }

    /** 推荐（首页推荐位 pos=3200102，与桌面端一致） */
    public List<Comic> recs(int offset) throws Exception {
        JSONObject r = requestWithFallback("/recs?pos=3200102&limit=" + PAGE_SIZE + "&offset=" + offset);
        return parseComicList(r.optJSONArray("list"));
    }

    /** 排行榜：channel = male / female，dt = day / week / month。
     *  官方 /ranks 接口不区分男女频（type 参数被忽略），只有网页榜单才准确，
     *  所以首页直接走「多镜像并行抓网页」，最快 ~2s 且频道正确。 */
    public List<Comic> ranks(String channel, String dt, int offset) throws Exception {
        String ch = "female".equalsIgnoreCase(channel) ? "female" : "male";
        if (offset > 0) {
            JSONObject r = request("/ranks?date_type=" + dt + "&limit=" + PAGE_SIZE
                    + "&offset=" + offset + "&_update=true&type=" + ch);
            return parseComicList(r.optJSONArray("list"));
        }
        return ranksFromHtml(ch, dt);
    }

    /** 排行榜镜像站（按顺序尝试，任一可用即可） */
    public static final String[] RANK_HOSTS = {
            "https://www.copy20.com",
            "https://copy20.com",
            "https://www.2026copy.com",
            "https://www.copy4000.com"
    };

    /** 网页排行榜：多镜像**并行**抓取，谁先成功用谁（单镜像最多等 8s）。 */
    public List<Comic> ranksFromHtml(String channel, String dt) {
        final int n = RANK_HOSTS.length;
        final int pref = Math.max(0, Math.min(n - 1, rankHostPref));
        java.util.concurrent.ExecutorService ex =
                java.util.concurrent.Executors.newFixedThreadPool(n);
        java.util.List<java.util.concurrent.Future<List<Comic>>> futs = new ArrayList<>();
        try {
            for (int i = 0; i < n; i++) {
                final int idx = (pref + i) % n;
                final String host = RANK_HOSTS[idx];
                futs.add(ex.submit(new java.util.concurrent.Callable<List<Comic>>() {
                    public List<Comic> call() {
                        String html = fetchText(rankUrl(host, channel, dt), 8000);
                        if (html == null) return new ArrayList<>();
                        List<Comic> l = parseRankHtml(html);
                        android.util.Log.i("CopyManga", "rank html " + host + " "
                                + channel + "/" + dt + " -> " + l.size());
                        return l;
                    }
                }));
            }
            for (int i = 0; i < futs.size(); i++) {
                try {
                    List<Comic> l = futs.get(i).get(10, java.util.concurrent.TimeUnit.SECONDS);
                    if (!l.isEmpty()) {
                        lastRankHostIdx = (pref + i) % n;
                        return l;
                    }
                } catch (Exception ignored) {
                }
            }
        } finally {
            ex.shutdownNow();
        }
        return new ArrayList<>();
    }

    public static String rankUrl(String host, String channel, String dt) {
        return host + "/rank?type=" + channel + "&table=" + dt;
    }

    /** 从排行榜 HTML 中解析漫画条目（桌面端同一套正则） */
    public static List<Comic> parseRankHtml(String html) {
        List<Comic> out = new ArrayList<>();
        if (html == null || !html.contains("class=\"col-4\"")) return out;
        try {
            java.util.regex.Pattern pBlock = java.util.regex.Pattern.compile(
                    "<li class=\"col-4\">(.*?)</li>", java.util.regex.Pattern.DOTALL);
            java.util.regex.Pattern pPw = java.util.regex.Pattern.compile("<a href=\"/comic/([A-Za-z0-9]+)\"");
            java.util.regex.Pattern pName = java.util.regex.Pattern.compile("<p class=\"threeLines\" title=\"([^\"]*)\"");
            java.util.regex.Pattern pCover = java.util.regex.Pattern.compile("data-src=\"([^\"]+)\"");
            java.util.regex.Pattern pAuthor = java.util.regex.Pattern.compile(
                    "作者：\\s*<a href=\"/author/[^\"]*\"[^>]*>([^<]*)</a>");
            java.util.regex.Matcher mb = pBlock.matcher(html);
            while (mb.find()) {
                String block = mb.group(1);
                java.util.regex.Matcher mPw = pPw.matcher(block);
                java.util.regex.Matcher mNm = pName.matcher(block);
                if (!mPw.find() || !mNm.find()) continue;
                Comic c = new Comic();
                c.pathWord = mPw.group(1);
                c.name = mNm.group(1).trim();
                java.util.regex.Matcher mCv = pCover.matcher(block);
                if (mCv.find()) c.cover = mCv.group(1);
                java.util.regex.Matcher mAu = pAuthor.matcher(block);
                if (mAu.find()) c.author = mAu.group(1).trim();
                if (!c.name.isEmpty()) out.add(c);
            }
        } catch (Exception e) {
            android.util.Log.e("CopyManga", "rank parse fail", e);
        }
        android.util.Log.i("CopyManga", "rank parsed items=" + out.size());
        return out;
    }

    /** 拉取纯文本（HTML） */
    private String fetchText(String urlStr) { return fetchText(urlStr, 12000); }

    private String fetchText(String urlStr, int timeoutMs) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(urlStr).openConnection();
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Accept", "text/html");
            c.setRequestProperty("Accept-Encoding", "gzip");
            int rc = c.getResponseCode();
            android.util.Log.i("CopyManga", "fetchText " + urlStr + " code=" + rc);
            if (rc != 200) return null;
            InputStream in = c.getInputStream();
            if ("gzip".equalsIgnoreCase(c.getContentEncoding())) in = new GZIPInputStream(in);
            return readAll(in);
        } catch (Exception e) {
            android.util.Log.e("CopyManga", "fetchText fail " + urlStr, e);
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    public List<Comic> search(String keyword, int offset) throws Exception {
        String q = URLEncoder.encode(keyword, "UTF-8");
        JSONObject r = requestWithFallback("/search/comic?q=" + q + "&q_type=&limit="
                + PAGE_SIZE + "&offset=" + offset);
        return parseComicList(r.optJSONArray("list"));
    }

    public Comic detail(String pathWord) throws Exception {
        JSONObject r = requestWithFallback("/comic2/" + pathWord + "?in_mainland=true");
        JSONObject c = r.optJSONObject("comic");
        if (c == null) throw new ApiError("详情为空");
        return parseComic(c);
    }

    /** 首屏章节：只取默认分组（一次请求，最快，先把界面点亮） */
    public List<Chapter> chaptersFast(String pathWord) throws Exception {
        List<Chapter> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        JSONObject r = requestWithFallback("/comic/" + pathWord
                + "/group/default/chapters?limit=500&offset=0&in_mainland=true");
        collectChapters(r, out, seen, "");
        return out;
    }

    /** 其余分组（后台补齐；exclude 里的 uuid 不会重复返回） */
    public List<Chapter> chaptersOtherGroups(String pathWord, Set<String> exclude) throws Exception {
        List<Chapter> out = new ArrayList<>();
        JSONObject r = requestWithFallback("/comic/" + pathWord
                + "/group/default/chapters?limit=500&offset=0&in_mainland=true");
        JSONObject groups = r.optJSONObject("groups");
        if (groups == null) return out;
        java.util.Iterator<String> it = groups.keys();
        while (it.hasNext()) {
            String gk = it.next();
            JSONObject gv = groups.optJSONObject(gk);
            if (gv == null) continue;
            String gp = gv.optString("path_word", gk);
            if ("default".equals(gp)) continue;
            try {
                JSONObject r2 = requestWithFallback("/comic/" + pathWord + "/group/" + gp
                        + "/chapters?limit=500&offset=0&in_mainland=true");
                collectChapters(r2, out, exclude, gv.optString("name", gk));
            } catch (Exception ignored) {
            }
            android.os.SystemClock.sleep(100);
        }
        return out;
    }

    /** 章节列表（含分组遍历，与桌面端一致） */
    public List<Chapter> chapters(String pathWord) throws Exception {
        List<Chapter> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        JSONObject r = requestWithFallback("/comic/" + pathWord
                + "/group/default/chapters?limit=500&offset=0&in_mainland=true");
        collectChapters(r, out, seen, "");
        JSONObject groups = r.optJSONObject("groups");
        if (groups != null) {
            java.util.Iterator<String> it = groups.keys();
            while (it.hasNext()) {
                String gk = it.next();
                JSONObject gv = groups.optJSONObject(gk);
                if (gv == null) continue;
                String gp = gv.optString("path_word", gk);
                String gn = gv.optString("name", gk);
                if ("default".equals(gp)) continue;
                try {
                    JSONObject r2 = requestWithFallback("/comic/" + pathWord + "/group/" + gp
                            + "/chapters?limit=500&offset=0&in_mainland=true");
                    collectChapters(r2, out, seen, gn);
                } catch (Exception ignored) {
                }
                android.os.SystemClock.sleep(120);
            }
        }
        return out;
    }

    private void collectChapters(JSONObject r, List<Chapter> out, Set<String> seen, String groupName) {
        JSONArray list = r == null ? null : r.optJSONArray("list");
        if (list == null) return;
        for (int i = 0; i < list.length(); i++) {
            JSONObject ch = list.optJSONObject(i);
            if (ch == null) continue;
            String uuid = ch.optString("uuid", "");
            String name = ch.optString("name", "");
            if (uuid.isEmpty() || name.isEmpty() || seen.contains(uuid)) continue;
            seen.add(uuid);
            Chapter c = new Chapter();
            c.uuid = uuid;
            c.name = name;
            c.size = ch.optInt("size", 0);
            c.group = ch.optString("group_name", groupName);
            out.add(c);
        }
    }

    /** 章节图片 URL（已按真实页序排序） */
    public List<String> chapterImages(String pathWord, String uuid) throws Exception {
        JSONObject r = requestWithFallback("/comic/" + pathWord + "/chapter2/" + uuid
                + "?in_mainland=true");
        JSONObject ch = r.optJSONObject("chapter");
        if (ch == null) ch = r;
        JSONArray contents = ch.optJSONArray("contents");
        List<String> urls = new ArrayList<>();
        List<Integer> idxs = new ArrayList<>();
        if (contents != null) {
            for (int i = 0; i < contents.length(); i++) {
                JSONObject o = contents.optJSONObject(i);
                if (o == null) { idxs.add(null); urls.add(""); continue; }
                urls.add(o.optString("url", ""));
                idxs.add(o.has("index") && !o.isNull("index") ? Integer.valueOf(o.optInt("index", -1)) : null);
            }
        }
        return orderImages(urls, idxs);
    }

    /**
     * 页序算法（与桌面端 _order_chapter_contents 一致）：
     * 1) index 构成 0..n-1 / 1..n 完整排列 → 按 index
     * 2) 否则按 URL 中最长数字串（上传时间戳）升序
     * 3) 取不到 / 有重复 → 保持原顺序
     */
    static List<String> orderImages(List<String> urls, List<Integer> idxs) {
        int n = urls.size();
        if (n <= 1) return urls;

        boolean idxOk = idxs.size() == n;
        Set<Integer> uniq = new HashSet<>();
        for (int i = 0; idxOk && i < n; i++) {
            Integer v = idxs.get(i);
            if (v == null || v < 0) idxOk = false;
            else uniq.add(v);
        }
        if (idxOk && uniq.size() == n) {
            int min = Collections.min(uniq), max = Collections.max(uniq);
            if ((min == 0 && max == n - 1) || (min == 1 && max == n)) {
                List<Integer> order = new ArrayList<>();
                for (int i = 0; i < n; i++) order.add(i);
                final List<Integer> ii = idxs;
                Collections.sort(order, new Comparator<Integer>() {
                    public int compare(Integer a, Integer b) {
                        return Integer.compare(ii.get(a), ii.get(b));
                    }
                });
                List<String> out = new ArrayList<>();
                for (int i : order) out.add(urls.get(i));
                return out;
            }
        }

        final long[] ts = new long[n];
        for (int i = 0; i < n; i++) {
            String t = extractTimestamp(urls.get(i));
            if (t.isEmpty()) return urls;
            try {
                ts[i] = Long.parseLong(t);
            } catch (Exception e) {
                return urls;
            }
        }
        Set<Long> tset = new HashSet<>();
        for (long t : ts) tset.add(t);
        if (tset.size() != n) return urls;

        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < n; i++) order.add(i);
        Collections.sort(order, new Comparator<Integer>() {
            public int compare(Integer a, Integer b) {
                return Long.compare(ts[a], ts[b]);
            }
        });
        List<String> out = new ArrayList<>();
        for (int i : order) out.add(urls.get(i));
        return out;
    }

    static String extractTimestamp(String url) {
        if (url == null || url.isEmpty()) return "";
        String best = "";
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < url.length(); i++) {
            char ch = url.charAt(i);
            if (ch >= '0' && ch <= '9') cur.append(ch);
            else {
                if (cur.length() > best.length()) best = cur.toString();
                cur.setLength(0);
            }
        }
        if (cur.length() > best.length()) best = cur.toString();
        return best.length() >= 8 ? best : "";
    }
}
