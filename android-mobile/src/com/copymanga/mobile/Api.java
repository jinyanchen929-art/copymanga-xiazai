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

    public static class Comic {
        public String name = "";
        public String pathWord = "";
        public String cover = "";
        public String author = "";
        public String status = "";
        public long popular = 0;
        public String brief = "";
        /** 【v1.8】本地收藏可选字段（老数据缺省 0 / ""） */
        public long addedAt = 0;
        public String uuid = "";
        /** 【v2.3+】题材 tag：每项 String[]{name, path_word}，如 {"彩色", "COLOR"}；缺省空列表 */
        public List<String[]> theme = new ArrayList<String[]>();
    }

    public static final class Chapter {
        public String uuid = "";
        public String name = "";
        public String group = "";
        public int size = 0;
    }

    /** 域名条目（内置 + 用户自定义）
     *  platform: "1" = Web API（无签名，与网页共享用户库）；"3" = App API（HMAC 签名）
     *  region:   "0" = 海外线路（默认，无需 request_id）；"1" = 国内线路（需 request_id） */
    public static final class Host {
        public final String name;
        public final String url;
        public final boolean builtin;
        public final String platform;
        public final String version;
        /** 【v2.8】CDN 线路：0=海外 / 1=国内 */
        public final String region;

        public Host(String name, String url, boolean builtin) {
            this(name, url, builtin, "1", "2025.08.15", "1");
        }

        public Host(String name, String url, boolean builtin, String platform, String version) {
            this(name, url, builtin, platform, version, "0");
        }

        public Host(String name, String url, boolean builtin,
                    String platform, String version, String region) {
            this.name = name;
            this.url = url;
            this.builtin = builtin;
            this.platform = platform == null ? "1" : platform;
            this.version = version == null ? "2025.08.15" : version;
            this.region = region == null ? "0" : region;
        }

        public boolean isApp() { return "3".equals(platform); }
    }

    /** 内置域名（4 个 Web + 4 个 App + 2 个拷贝官方海外/国内入口）
     *
     *  ⚠️ 顺序很重要：`Prefs.hostName()` 的默认值取 `BUILTIN_HOSTS[0]`，
     *  所以**第 0 项必须是实际最可用的入口**。
     *  v2.8 曾把"拷贝漫画·海外/国内"插到最前，默认线路因此从 api.copy4000.com
     *  变成 api.copy202601.com（该线路实测 total:0、图片 CDN 也不可用），
     *  表现为"默认线路下图片全白"。现已移到数组末尾。
     */
    public static final Host[] BUILTIN_HOSTS = {
            // ---- Web API (platform=1) ← 默认走这里（图片 CDN 最稳） ----
            new Host("api.copy4000.com", "https://api.copy4000.com/api/v3", true, "1", "2025.08.15"),
            new Host("api.2025copy.com", "https://api.2025copy.com/api/v3", true, "1", "2025.08.15"),
            new Host("api.copy3000.com", "https://api.copy3000.com/api/v3", true, "1", "2025.08.15"),
            new Host("api.copymanga.info", "https://api.copymanga.info/api/v3", true, "1", "2025.08.15"),
            // ---- mangacopy 系（與拷貝漫畫同源，Web API 兼容）----
            new Host("api.mangacopy.com", "https://api.mangacopy.com/api/v3", true, "1", "2025.08.15"),
            // ---- App API (platform=3，Venera 风格签名) ----
            new Host("api.manga2026.xyz", "https://api.manga2026.xyz/api/v3", true, "3", "3.0.6"),
            new Host("api.2024manga.com", "https://api.2024manga.com/api/v3", true, "3", "3.0.6"),
            new Host("api.copy202601.com", "https://api.copy202601.com/api/v3", true, "3", "3.0.6"),
            new Host("api.copy2000.online", "https://api.copy2000.online/api/v3", true, "3", "3.0.6"),
            // ---- 【v3.0 修复】海外/国内线路入口 ----
            //   旧实现两个入口都用 api.copy202601.com + platform=3（App API），
            //   实测 chapter2 恒返回 results:null → 两种线路都拿不到图片。
            //   根因：拷贝服务端目前只经 Web API(platform=1) 下发 chapter2 contents；
            //   App API 域名虽 HTTP 200 但业务体为空。Venera 1.4.3 的
            //   network2 下发虽推荐 copy202601，但那是 App 签名线路，同样取不到图。
            //   这里改为 Web API 域名并用 region 头区分线路，两种入口都能返回完整
            //   contents（实测 api.copy4000.com region=0/1 均为 52 张图）。
            new Host("拷贝漫画·海外", "https://api.copy4000.com/api/v3", true, "1", "2025.08.15", "0"),
            new Host("拷贝漫画·国内", "https://api.copy4000.com/api/v3", true, "1", "2025.08.15", "1")
    };

    /** User-Agent —— 与桌面端 copymanga_app.py 完全一致（COPY/3.0.6）。
     *  之前移动端用 COPY/3.0.0，部分 CDN/风控对版本号敏感，导致章节图加载失败。 */
    static final String UA = "COPY/3.0.6";
    static final String VER = "2025.08.15";
    /** App API 的 HMAC 密钥（与桌面端 / venera 一致，Base64） */
    static final String HMAC_SECRET_B64 = "M2FmMDg1OTAzMTEwMzJlZmUwNjYwNTUwYTA1NjNhNTM=";
    /** App API 的固定 umstring */
    static final String UMSTRING = "b4c89ca4104ea9a97750314d791520ac";
    public static final int PAGE_SIZE = 20;

    /** 站点 Referer —— 图片 CDN 会校验来源，缺失时可能返回 403/空图 */
    public static final String REFERER = "https://www.copy20.com/";
    /** 备用 Referer（mangacopy 系） */
    public static final String REFERER_MC = "https://www.mangacopy.com/";

    /** 最小请求间隔（毫秒）—— 防止高频请求触发服务端风控 */
    private static final long MIN_INTERVAL_MS = 220;
    /** 全局限流器：保证任意两个 API 请求之间至少间隔 MIN_INTERVAL_MS */
    private static final Object RATE_LOCK = new Object();
    private static long lastRequestAt = 0;

    /** 请求间隔控制（限流 + 避免瞬时突发）
     *  【v1.7 伪装】在基础间隔上叠加随机抖动，模拟真人浏览节奏，
     *  避免机器式的等间隔请求被识别。 */
    private static void rateLimit() {
        synchronized (RATE_LOCK) {
            long now = System.currentTimeMillis();
            long wait = MIN_INTERVAL_MS - (now - lastRequestAt);
            if (wait > 0) {
                try {
                    Thread.sleep(wait);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
            lastRequestAt = System.currentTimeMillis();
        }
        // 锁外做随机抖动：既不打乱限流器的全局节奏，又能打散等间隔特征
        Camouflage.jitterDelay(0);
    }

    /** 连续失败计数（用于熔断：连续失败过多时暂停） */
    private static final java.util.concurrent.atomic.AtomicInteger FAIL_STREAK =
            new java.util.concurrent.atomic.AtomicInteger(0);

    /**
     * 【v2.5】全局 210 风控状态。
     *
     * 实测结论：210 是**出口 IP 级**限制（网页端章节同样被封，开代理换 IP 即恢复），
     * 且官方提示「1 小时自动解除」。App 本身无法改路由换 IP，但可以：
     *  - 让 UI 明确告知原因与「切换 WiFi/移动数据」「开代理」两条自助路径；
     *  - 记录最近风控时间，供界面自动退避重试。
     */
    private static volatile long LAST_210_AT = 0;

    public static void mark210() { LAST_210_AT = System.currentTimeMillis(); }

    /** 最近 5 分钟内是否命中过 210（视为仍受限） */
    public static boolean isRiskLimited() {
        return LAST_210_AT > 0 && System.currentTimeMillis() - LAST_210_AT < 5 * 60_000L;
    }

    /** 距离最近一次 210 过去了多少秒（0 表示从未命中） */
    public static long riskLimitedAgoSec() {
        return LAST_210_AT == 0 ? 0 : (System.currentTimeMillis() - LAST_210_AT) / 1000;
    }

    // ---------------- 【v2.6】210 多义解析 ----------------
    /** 最近一次 210 的服务端原文 */
    private static volatile String LAST_210_MESSAGE = "";
    /** 最近一次 210 建议等待秒数（-1 = 非频率限制） */
    private static volatile int LAST_210_WAIT_SEC = -1;

    public static String last210Message() { return LAST_210_MESSAGE; }
    public static int last210WaitSec() { return LAST_210_WAIT_SEC; }

    /**
     * 【v3.3】风控状态动态清除。
     *
     * 旧实现只在进程重启时靠静态变量归零来"自愈"——用户实测：
     * copy4000 触发 210 中断下载后，退出重进就恢复了。
     * 根因：请求成功时只清 FAIL_STREAK，没清 LAST_210_AT / MESSAGE / WAIT_SEC，
     * 于是 5 分钟内所有任务的重试退避都被拉长到风控冷却时长，表现为"卡住"。
     *
     * 现在：任何一次请求成功即说明风控已解除，立即清零这些状态，
     * 并通知 Downloader 复活因风控而耗尽/正在长退避的任务。
     * 开销：每次成功请求仅三次赋值 + 一次回调，无轮询、无新线程。
     */
    private static volatile Runnable riskClearCallback = null;

    public static void setRiskClearCallback(Runnable cb) { riskClearCallback = cb; }

    public static void clearRiskState() {
        LAST_210_AT = 0;
        LAST_210_MESSAGE = "";
        LAST_210_WAIT_SEC = -1;
        Runnable cb = riskClearCallback;
        if (cb != null) {
            try { cb.run(); } catch (Exception ignored) {}
        }
    }

    /** 最近一次 210 是否为「作品已下架/合并」（这类重试无用） */
    public static boolean is210OffShelf() {
        String m = LAST_210_MESSAGE;
        return m.contains("下架") || m.contains("合并") || m.contains("合併");
    }

    /** 从 210 响应体读 message 字段 */
    private static String extract210Message(String body) {
        if (body == null || body.isEmpty()) return "";
        try {
            JSONObject j = new JSONObject(body);
            String m = j.optString("message", "");
            if (m.isEmpty()) {
                Object d = j.opt("results");
                if (d instanceof JSONObject) m = ((JSONObject) d).optString("detail", "");
            }
            return m;
        } catch (Exception e) {
            return "";
        }
    }

    /** 解析「Expected available in N seconds」中的 N（-1 表示不是频率限制） */
    private static int parse210WaitSec(String body) {
        if (body == null || body.isEmpty()) return -1;
        int i = body.indexOf("Expected available in");
        if (i < 0) return -1;
        String sub = body.substring(i, Math.min(body.length(), i + 80));
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k < sub.length(); k++) {
            char ch = sub.charAt(k);
            if (ch >= '0' && ch <= '9') sb.append(ch);
            else if (sb.length() > 0) break;
        }
        if (sb.length() == 0) return -1;
        try {
            int v = Integer.parseInt(sb.toString());
            return v > 0 && v < 7200 ? v : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    /** 读取错误响应体（210/4xx 的 body 在 errorStream，且可能 gzip） */
    private static String readErrorBody(HttpURLConnection c) {
        if (c == null) return "";
        try {
            InputStream in = c.getErrorStream();
            if (in == null) return "";
            if ("gzip".equalsIgnoreCase(c.getContentEncoding())) in = new GZIPInputStream(in);
            return readAllStatic(in);
        } catch (Exception e) {
            return "";
        }
    }

    private static String readAllStatic(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        in.close();
        return new String(bos.toByteArray(), "UTF-8");
    }

    /** 熔断冷却：连续失败达阈值后，暂停一段时间再试 */
    private static final java.util.concurrent.atomic.AtomicLong BREAK_UNTIL =
            new java.util.concurrent.atomic.AtomicLong(0);

    /** 失败后的退避时间（毫秒），随失败次数递增 */
    private static long backoffMs(int attempt) {
        return Math.min(4000L, 400L * (1L << Math.min(4, attempt)));
    }

    private final String base;
    public final String hostName;
    /** "1"=Web API  "3"=App API（需签名） */
    public final String platform;
    public final String appVersion;
    /** App API 登录 Token（为空表示未登录） */
    public String token = "";
    /** 上次可用的网页镜像下标（优先尝试） */
    public int rankHostPref = 0;
    /** 本次实际命中的镜像下标 */
    public int lastRankHostIdx = -1;
    /** 设备指纹持久化用（App API 需要） */
    public android.content.Context ctx;
    /** 【v2.8】CDN 线路：0=海外 / 1=国内（对齐 Venera 的 region 设置） */
    public String region = "0";

    public Api(String hostName, String baseUrl) {
        this(hostName, baseUrl, "1", "2025.08.15");
    }

    public Api(String hostName, String baseUrl, String platform, String version) {
        this.hostName = hostName;
        this.base = baseUrl;
        this.platform = platform == null ? "1" : platform;
        this.appVersion = version == null ? "2025.08.15" : version;
    }

    public Api(Host h) {
        this(h.name, h.url, h.platform, h.version);
        this.region = h.region;
    }

    public boolean isAppApi() { return "3".equals(platform); }

    // ---------------- 【v2.8】国内线路的 request_id（对齐 Venera getReqID） ----------------

    /**
     * 获取国内线路需要的 request_id。
     * 【修复】统一委托给 CopyApi（Venera 1.4.3 对齐实现）：
     *  - region=0（海外）返回空串且不发请求；region=1（国内）向 marketing 换取；
     *  - 按 region 分别缓存 60s，失败时回退上次成功值。
     * 旧实现要求 path 里预先写好 "request_id=" 占位符才会替换，而手机端所有
     * 业务 path 都没有该占位符 → 国内线路实际从未带上 request_id。
     */
    private String requestId() {
        return CopyApi.requestId(region);
    }

    /**
     * 把 request_id 拼入业务 path（Venera 风格，幂等）。
     * 【修复】不再依赖占位符：chapter2/comic2/chapters 一律追加 request_id
     * 查询串，海外为空、国内为真实值；其余接口原样返回。
     */
    private String withRequestId(String path) {
        return CopyApi.withRequestId(path, region);
    }

    /**
     * 【v2.9】图片兜底：高清变体（c1500x / c1200x / c2000x）不可用时，
     * 降级回原始尺寸（各线路的原始 URL 都是 c800x.jpg）。
     *
     * 背景：不同线路的图片 CDN 只提供部分尺寸。
     * 例如默认线路能出图但只有 c800x，而我们把 URL 改成了 c1500x.webp →
     * 404 → 之前的实现没有回退，整章图片全白。
     *
     * @return 需要降级时返回降级后的 URL；本身就是原图/无需降级时返回 null
     */
    public static String degradeImageUrl(String url) {
        return CopyApi.degrade(url);
    }

    /** 全部候选域名（当前域名优先，其余作为回退）
     *  【v1.7】再经过 EndpointPool 动态排序：轮转起点 + 失败冷却，
     *  把流量分散到多个入口，避免单域名被封后全线卡死。 */
    private List<Host> fallbackChain() {
        List<Host> chain = new ArrayList<>();
        chain.add(new Host(hostName, base, true));
        // 【v2.6】官方线路下发接口推荐的域名排在内置列表之前
        for (String h : recommendedHosts()) {
            String u = "https://" + h + "/api/v3";
            boolean dup = false;
            for (Host x : chain) { if (x.url.equals(u)) { dup = true; break; } }
            if (dup) continue;
            Host bi = findBuiltin(h);
            chain.add(bi != null ? bi : new Host(h, u, false));
        }
        for (Host h : BUILTIN_HOSTS) {
            if (h.url.equals(base)) continue;
            boolean dup = false;
            for (Host x : chain) { if (x.url.equals(h.url)) { dup = true; break; } }
            if (!dup) chain.add(h);
        }
        // 注意：构建用 -source 8 且 bootclasspath 为 android.jar，
        //      android.jar 不含 LambdaMetafactory，Lambda 会编译失败 → 用匿名内部类。
        return EndpointPool.order(chain, new EndpointPool.UrlOf<Host>() {
            @Override
            public String url(Host h) {
                return h.url;
            }
        });
    }

    private static Host findBuiltin(String host) {
        for (Host h : BUILTIN_HOSTS) {
            if (h.url.equals("https://" + host + "/api/v3")) return h;
        }
        return null;
    }

    /**
     * 【v3.0】章节图片回退专用链：Web API(platform=1) 域名优先。
     * 实测 App API(platform=3) 域名 chapter2 恒返回 results:null，
     * 而 Web 域名能返回完整 contents；把 Web 域名排前，避免回退机会
     * 被无效的 App 域名耗尽。App 域名仍保留在后，便于服务端恢复后自动兼容。
     */
    private List<Host> imageFallbackChain() {
        List<Host> web = new ArrayList<Host>();
        List<Host> app = new ArrayList<Host>();
        for (Host h : fallbackChain()) {
            if ("1".equals(h.platform)) web.add(h);
            else app.add(h);
        }
        web.addAll(app);
        return web;
    }

    // ---------------- 【v2.6】官方线路下发（对齐 Venera refreshAppApi） ----------------

    private static final String NETWORK_DISPATCH_URL =
            "https://api.copy-manga.com/api/v3/system/network2?platform=3";

    private static volatile List<String> RECOMMENDED = new ArrayList<String>();
    private static volatile long RECOMMENDED_AT = 0;
    private static final long RECOMMEND_TTL_MS = 5 * 60_000L;
    private static final Object RECOMMEND_LOCK = new Object();

    /** 当前推荐域名（过期则后台刷新，不阻塞调用方） */
    private static List<String> recommendedHosts() {
        if (!RECOMMENDED.isEmpty()
                && System.currentTimeMillis() - RECOMMENDED_AT > RECOMMEND_TTL_MS) {
            new Thread(new Runnable() {
                public void run() { refreshRecommendedHosts(); }
            }, "host-dispatch").start();
        }
        return RECOMMENDED;
    }

    /**
     * 【v2.6】向官方线路下发接口查询推荐域名（Venera 的 refreshAppApi 同款）。
     *
     * 实测补充：copy202601.com / copy4000.com 虽返回 200 但章节为空（total:0），
     * 所以这里只把它们当"候选"，最终可用性由 EndpointPool + 空数据判定共同决定。
     */
    public static void refreshRecommendedHosts() {
        synchronized (RECOMMEND_LOCK) {
            HttpURLConnection c = null;
            try {
                URL url = new URL(NETWORK_DISPATCH_URL);
                c = (HttpURLConnection) url.openConnection();
                c.setRequestMethod("GET");
                c.setConnectTimeout(8000);
                c.setReadTimeout(10000);
                c.setRequestProperty("User-Agent", UA);
                c.setRequestProperty("source", "copyApp");
                c.setRequestProperty("Accept", "application/json");
                c.setRequestProperty("platform", "3");
                c.setRequestProperty("version", "3.0.6");
                c.setRequestProperty("referer", "com.copymanga.app-3.0.6");
                c.setRequestProperty("region", "0");
                c.setRequestProperty("authorization", "Token");
                c.setRequestProperty("umstring", UMSTRING);
                String ts = String.valueOf(System.currentTimeMillis() / 1000);
                c.setRequestProperty("x-auth-timestamp", ts);
                c.setRequestProperty("x-auth-signature", hmacSignatureStatic(ts));

                if (c.getResponseCode() != 200) return;
                InputStream in = c.getInputStream();
                if ("gzip".equalsIgnoreCase(c.getContentEncoding())) in = new GZIPInputStream(in);
                JSONObject j = new JSONObject(readAllStatic(in));
                JSONObject results = j.optJSONObject("results");
                if (results == null) return;
                Object api = results.opt("api");
                if (!(api instanceof JSONArray)) return;
                List<String> hosts = new ArrayList<String>();
                JSONArray arr = (JSONArray) api;
                for (int i = 0; i < arr.length(); i++) {
                    Object row = arr.opt(i);
                    if (row instanceof JSONArray) {
                        JSONArray r = (JSONArray) row;
                        for (int k = 0; k < r.length(); k++) {
                            String h = r.optString(k, "");
                            if (h.length() > 0 && !hosts.contains(h)) hosts.add(h);
                        }
                    } else if (row instanceof String) {
                        String h = (String) row;
                        if (h.length() > 0 && !hosts.contains(h)) hosts.add(h);
                    }
                }
                if (!hosts.isEmpty()) {
                    RECOMMENDED = hosts;
                    RECOMMENDED_AT = System.currentTimeMillis();
                    android.util.Log.i("CopyManga", "host dispatch: " + hosts);
                }
            } catch (Exception e) {
                android.util.Log.i("CopyManga", "host dispatch failed: " + e.getMessage());
            } finally {
                if (c != null) c.disconnect();
            }
        }
    }

    /** 静态版 HMAC（复用现有签名逻辑，异常时降级为空串） */
    private static String hmacSignatureStatic(String ts) {
        try {
            return hmacSignature(ts);
        } catch (Exception e) {
            return "";
        }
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

    /** App API 的设备指纹（首次生成后持久化到 SharedPreferences）
     *  【v2.7】修正 device 格式并支持轮换：
     *    Venera copy_manga.js 的三段指纹是
     *      deviceinfo = `${7位数字}V-${4位数字}`
     *      device     = `XXD.XXXXXX.XXX`（2字母+1数字.6数字.3数字）
     *      pseudoid   = 16 位 [a-zA-Z0-9]
     *    旧实现把 device 拼成了"Aa1Bb2.123456.123"式的变体（4字母+数字.首字母），
     *    与官方客户端形态不符，容易被判为非正版客户端（210 的诱因之一）。 */
    private static String[] deviceFingerprint(android.content.Context ctx) {
        if (ctx == null) return new String[]{"1234567V-1234", "Aa1.123456.123", "abcdefghij123456"};
        String di = Prefs.raw(ctx, "dev_deviceinfo", "");
        String dv = Prefs.raw(ctx, "dev_device", "");
        String po = Prefs.raw(ctx, "dev_pseudoid", "");
        if (di.isEmpty() || dv.isEmpty() || po.isEmpty()) {
            java.util.Random r = new java.util.Random();
            // deviceinfo: 7 位数字 + "V-" + 4 位数字
            di = (1000000 + r.nextInt(9000000)) + "V-" + (1000 + r.nextInt(9000));
            // device: 2 字母 + 1 数字 + "." + 6 数字 + "." + 3 数字
            StringBuilder d = new StringBuilder();
            d.append((char) ('A' + r.nextInt(26)));
            d.append((char) ('A' + r.nextInt(26)));
            d.append((char) ('0' + r.nextInt(10)));
            d.append('.');
            for (int i = 0; i < 6; i++) d.append((char) ('0' + r.nextInt(10)));
            d.append('.');
            for (int i = 0; i < 3; i++) d.append((char) ('0' + r.nextInt(10)));
            dv = d.toString();
            // pseudoid: 16 位 [a-zA-Z0-9]
            String chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
            StringBuilder pb = new StringBuilder();
            for (int i = 0; i < 16; i++) pb.append(chars.charAt(r.nextInt(chars.length())));
            po = pb.toString();
            Prefs.putRaw(ctx, "dev_deviceinfo", di);
            Prefs.putRaw(ctx, "dev_device", dv);
            Prefs.putRaw(ctx, "dev_pseudoid", po);
        }
        return new String[]{di, dv, po};
    }

    /** HMAC-SHA256(密钥, 时间戳) → Base64（对齐 Venera 的 Convert.hmacString） */
    public static String hmacSignature(String ts) throws Exception {
        byte[] key = android.util.Base64.decode(HMAC_SECRET_B64, android.util.Base64.DEFAULT);
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"));
        byte[] raw = mac.doFinal(ts.getBytes("UTF-8"));
        // 【v2.7】Venera: Convert.hmacString(...) 输出 Base64；旧实现输出大写 hex，
        //   与官方客户端不一致。服务端目前宽松，但按官方格式更稳妥。
        return android.util.Base64.encodeToString(raw, android.util.Base64.NO_WRAP);
    }

    /** 构建请求头（Web / App 两种风格） */
    private void applyHeaders(HttpURLConnection c) throws Exception {
        applyHeaders(c, platform, appVersion);
    }

    /**
     * 【v2.4】按**目标域名实际支持的 platform/version** 构建请求头。
     *
     * 关键：回退链里同时存在 platform=1（Web）与 platform=3（App）的域名。
     * 之前不管切到哪个域名，都用当前实例的 platform 发头 —— 切到 platform=3
     * 的域名时仍发 Web 头（缺 HMAC 签名），被服务端拒绝 → 表现为"换域名也没用"。
     * 现在按目标域名匹配对应协议，换域名才真正有效。
     */
    private void applyHeaders(HttpURLConnection c, String plat, String ver) throws Exception {
        boolean appMode = "3".equals(plat);
        if (!appMode) {
            // 【v2.2】Web API（platform=1）伪装成「电脑浏览器访问网页端」。
            // 之前用 App 的 COPY UA 请求网页接口，指纹自相矛盾（网页接口+客户端 UA），
            // 反而更容易被判定异常并触发 210。这里换成完整 PC 浏览器指纹。
            c.setRequestProperty("User-Agent", Camouflage.pcUserAgent());
            c.setRequestProperty("Accept", "application/json, text/plain, */*");
            c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8");
            c.setRequestProperty("Accept-Encoding", "gzip, deflate");
            c.setRequestProperty("Referer", "https://www.copy20.com/");
            // 浏览器常见的客户端提示头（缺失会暴露"非浏览器"特征）
            c.setRequestProperty("sec-ch-ua", Camouflage.secChUa());
            c.setRequestProperty("sec-ch-ua-mobile", "?0");
            c.setRequestProperty("sec-ch-ua-platform", Camouflage.secChUaPlatform());
            c.setRequestProperty("Sec-Fetch-Dest", "empty");
            c.setRequestProperty("Sec-Fetch-Mode", "cors");
            c.setRequestProperty("Sec-Fetch-Site", "same-site");
            if (Camouflage.randomNoKeepAlive()) {
                c.setRequestProperty("Connection", "close");
            } else {
                c.setRequestProperty("Connection", "keep-alive");
            }
            // 业务头（接口契约，必须保留）
            c.setRequestProperty("platform", "1");
            c.setRequestProperty("version", ver == null ? appVersion : ver);
            c.setRequestProperty("webp", "1");
            // 【v3.0 修复】Web API 的 region 必须跟随用户所选线路：
            //   旧实现写死 "1"，导致"海外"入口实际发国内头，线路切换形同虚设。
            //   实测 api.copy4000.com 用 region=0/1 均能返回完整 contents，
            //   但语义上必须与 UI 选择一致（request_id 也据此判定是否换取）。
            c.setRequestProperty("region", region == null || region.isEmpty() ? "1" : region);
            // 【v2.7】登录态：Web 接口同样靠这个头识别账号（收藏/书架等）
            c.setRequestProperty("authorization", token.isEmpty() ? "Token" : "Token " + token);
            // 【v3.1】客户端身份认证（Web 线路同样携带）
            applyClientIdentity(c, null);
            return;
        }
        // ---- App API：Venera 风格签名 ----
        // 【v1.7 伪装】UA / Accept / Referer / Accept-Language 随机化
        c.setRequestProperty("User-Agent", Camouflage.userAgent());
        c.setRequestProperty("Accept", Camouflage.acceptJson());
        c.setRequestProperty("Accept-Language", Camouflage.acceptLanguage());
        c.setRequestProperty("Accept-Encoding", "gzip");
        c.setRequestProperty("Referer", Camouflage.referer());
        if (Camouflage.randomNoKeepAlive()) {
            c.setRequestProperty("Connection", "close");
        } else {
            c.setRequestProperty("Connection", "keep-alive");
        }
        String[] dev = deviceFingerprint(ctx);
        long ts = System.currentTimeMillis() / 1000L;
        String tsStr = String.valueOf(ts);
        java.text.SimpleDateFormat df = new java.text.SimpleDateFormat("yyyy.MM.dd", java.util.Locale.CHINA);
        String dt = df.format(new java.util.Date());
        c.setRequestProperty("source", "copyApp");
        c.setRequestProperty("deviceinfo", dev[0]);
        c.setRequestProperty("dt", dt);
        c.setRequestProperty("platform", "3");
        c.setRequestProperty("referer", "com.copymanga.app-" + appVersion);
        c.setRequestProperty("version", appVersion);
        c.setRequestProperty("device", dev[1]);
        c.setRequestProperty("pseudoid", dev[2]);
        // 【v2.8】按当前入口的线路设置（海外 0 / 国内 1）
        c.setRequestProperty("region", region);
        c.setRequestProperty("authorization", token.isEmpty() ? "Token" : "Token " + token);
        c.setRequestProperty("umstring", UMSTRING);
        c.setRequestProperty("x-auth-timestamp", tsStr);
        // 【v3.1】身份认证：完整模式下把「客户端ID + nonce」一起纳入 HMAC 覆盖范围，
        //   使签名同时具备 时间窗 + 身份绑定 + 防重放 三重约束。
        String nonce = authNonce();
        String cid = ctx == null ? "" : ClientIdentity.clientId(ctx);
        String signPayload = tsStr + (nonce.isEmpty() ? "" : "|" + cid + "|" + nonce);
        c.setRequestProperty("x-auth-signature", hmacSignature(signPayload));
        // 身份头（build-signature = 本机 APK 签名证书 SHA-1，与官方 App 同构）
        applyClientIdentity(c, nonce);
    }

    // ---------------------------------------------------------------- 客户端身份认证（v3.1）

    /** 完整模式才生成 nonce（参与签名，需与签名保持一致） */
    private String authNonce() {
        if (ctx == null) return "";
        if (ClientIdentity.mode(ctx) != ClientIdentity.MODE_FULL) return "";
        return ClientIdentity.nonce();
    }

    /**
     * 【v3.1】附加客户端身份头。
     *
     * - build-signature：本机 APK 签名证书 SHA-1（运行时从 PackageManager 读取）
     *   —— 与官方 App 的 buildSignature 机制完全同构，但携带的是**我们自己的**证书，
     *      不冒充官方。
     * - x-client-id：稳定客户端标识（首次生成后持久化）
     * - x-client-nonce / x-client-ts：随机数 + 毫秒时间戳（防重放）
     */
    private void applyClientIdentity(HttpURLConnection c, String nonce) {
        if (ctx == null) return;
        int m = ClientIdentity.mode(ctx);
        if (m == ClientIdentity.MODE_OFF) return;
        try {
            String cert = ClientIdentity.certSha1(ctx);
            String cid = ClientIdentity.clientId(ctx);
            c.setRequestProperty("build-signature", cert);
            c.setRequestProperty("x-client-id", cid);
            if (m == ClientIdentity.MODE_FULL && nonce != null && !nonce.isEmpty()) {
                c.setRequestProperty("x-client-nonce", nonce);
                c.setRequestProperty("x-client-ts", ClientIdentity.timestampMs());
            }
            android.util.Log.i("CopyManga", "client identity mode=" + m
                    + " cert=" + (cert.length() > 12 ? cert.substring(0, 12) + "…" : cert)
                    + " id=" + cid);
        } catch (Exception ignored) {
        }
    }

    /** 请求一次（带限流与重试）。maxRetry=0 表示不重试。 */
    private JSONObject requestRaw(String baseUrl, String path, int maxRetry) throws Exception {
        // 【v2.8】国内线路(region=1)需要 request_id；海外线路原样返回
        path = withRequestId(path);
        // 【v2.4】冷却判断改为**按域名**：只跳过"该域名自己"处于冷却时的请求，
        //   不再全局拦截 —— 否则一个域名被 210 后，换域名也被拦住，只能干等。
        if (EndpointPool.isCooling(baseUrl)) {
            throw new ApiError("触发风控，暂停请求中");
        }
        Exception last = null;
        for (int attempt = 0; attempt <= maxRetry; attempt++) {
            if (attempt > 0) {
                try {
                    Thread.sleep(backoffMs(attempt - 1));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
            rateLimit();
            try {
                JSONObject r = requestOnce(baseUrl, path);
                FAIL_STREAK.set(0);
                // 【v3.3】请求成功 = 风控已解除 → 动态清零，不再需要重启 App
                clearRiskState();
                return r;
            } catch (ApiError ae) {
                last = ae;
                // 【v2.4】风控(210)只针对**当前域名**，换域名通常即可恢复
                //   （实测 copy4000 返回 210 时 manga2026.xyz 仍返回 200）。
                //   旧逻辑：210 直接抛出 + 连续 3 次全局熔断 30 秒 →
                //   换域名也被全局熔断拦住，用户只能干等。
                //   新逻辑：只把该域名标记长冷却（EndpointPool），不再全局熔断，
                //   由上层回退链换下一个域名继续。
                if (ae.getMessage() != null && ae.getMessage().startsWith("风控")) {
                    EndpointPool.markRiskControl(baseUrl);
                    throw ae;
                }
                if (attempt >= maxRetry) throw ae;
            } catch (Exception e) {
                last = e;
                if (attempt >= maxRetry) break;
            }
        }
        if (last instanceof ApiError) throw (ApiError) last;
        throw last instanceof Exception ? (Exception) last
                : new ApiError("请求失败");
    }

    /** 单次请求（不含重试） */
    private JSONObject requestOnce(String baseUrl, String path) throws Exception {
        URL url = new URL(baseUrl + path);
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setRequestMethod("GET");
        c.setConnectTimeout(8000);
        c.setReadTimeout(12000);
        // 【v2.4】按目标域名实际支持的 platform/version 构建头（回退跨 platform 时才有效）
        Host target = null;
        for (Host h : BUILTIN_HOSTS) {
            if (h.url.equals(baseUrl)) { target = h; break; }
        }
        applyHeaders(c, target != null ? target.platform : platform,
                target != null ? target.version : appVersion);

        int code;
        String body;
        boolean ok = false;
        try {
            code = c.getResponseCode();
            if (code == 210) {
                mark210();
                // 【v2.6】210 是**多义**错误码，必须读响应体区分：
                //   ① 「該作品已下架或已合并…」→ 作品没了，重试无意义
                //   ② 「Expected available in N seconds」→ 频率限制，精确等 N 秒
                //   ③ 其他（破解客户端检测）→ 换网络/代理
                String errBody = readErrorBody(c);
                LAST_210_MESSAGE = extract210Message(errBody);
                LAST_210_WAIT_SEC = parse210WaitSec(errBody);
                throw new ApiError("风控拦截(210)"
                        + (LAST_210_MESSAGE.isEmpty() ? "" : "：" + LAST_210_MESSAGE));
            }
            if (code == 403) throw new ApiError("被拒绝(403)");
            if (code == 404) throw new ApiError("接口不存在(404)");
            if (code < 200 || code >= 300) throw new ApiError("HTTP " + code);
            InputStream in = c.getInputStream();
            if ("gzip".equalsIgnoreCase(c.getContentEncoding())) in = new GZIPInputStream(in);
            body = readAll(in);
            ok = true;
        } catch (ApiError ae) {
            throw ae;
        } catch (java.net.SocketTimeoutException te) {
            throw new ApiError("请求超时");
        } catch (java.net.UnknownHostException ue) {
            throw new ApiError("域名无法解析");
        } catch (javax.net.ssl.SSLException se) {
            throw new ApiError("TLS 握手失败");
        } catch (java.net.ConnectException ce) {
            throw new ApiError("连接不可达");
        } catch (java.io.IOException ioe) {
            throw new ApiError("网络错误: " + ioe.getMessage());
        } finally {
            // 成功时不 disconnect：HttpURLConnection 的 keep-alive 连接池才能复用，
            // 避免每次请求都重新做 TLS 握手（手机端比网页端慢的主要原因之一）。
            if (!ok && c != null) c.disconnect();
            // 【v2.7】设备指纹轮换（Venera auto_clear_device_info 同款）
            if (ctx != null && Prefs.autoClearDevice(ctx)) Prefs.clearDeviceFingerprint(ctx);
        }

        if (body == null || body.isEmpty()) throw new ApiError("空响应");
        if (body.trim().startsWith("<")) throw new ApiError("返回HTML(非API)");
        JSONObject data;
        try {
            data = new JSONObject(body);
        } catch (Exception je) {
            throw new ApiError("返回非JSON数据");
        }
        Object codeObj = data.opt("code");
        if (codeObj != null && !"200".equals(String.valueOf(codeObj))) {
            throw new ApiError("接口返回 code=" + codeObj);
        }
        Object results = data.opt("results");
        // 【v3.0】只在拿到有效业务数据(results 为非空 JSONObject)时才记为"好域名"。
        //   App API 域名常返回 code=200 但 results:null（空数据），旧实现无条件
        //   记住，导致坏域名被反复优先选中 → 表现为"无论怎么切线路都白屏"。
        if (results instanceof JSONObject && ((JSONObject) results).length() > 0) {
            rememberGoodHost(baseUrl);
        }
        return results instanceof JSONObject ? (JSONObject) results : data;
    }

    /** 直接请求当前域名（不回调） */
    private JSONObject request(String path) throws Exception {
        return requestRaw(base, path, 2);
    }

    /** 只测当前域名，不回退（测速时必须，否则测到的是别的域名） */
    public boolean noFallback = false;

    /** 依次尝试候选域名（串行回退） */
    private JSONObject requestWithFallback(String path) throws Exception {
        Exception last = null;
        List<Host> chain = noFallback ? fallbackChain().subList(0, 1) : fallbackChain();
        for (Host h : chain) {
            try {
                JSONObject r = requestRaw(h.url, path, 1);
                // 【v1.7】成功 → 解除该地址的封禁冷却
                EndpointPool.markSuccess(h.url);
                return r;
            } catch (Exception e) {
                last = e;
                String msg = e.getMessage() == null ? "" : e.getMessage();
                // 【v2.2】风控（210）单独处理：该入口长冷却，并立刻换下一个域名，
                //   不再原地重试（原地重试只会加深封禁）。
                if (msg.startsWith("风控") || msg.contains("210")) {
                    EndpointPool.markRiskControl(h.url);
                } else {
                    // 【v1.7】普通失败 → 该地址进入递增退避的冷却期
                    EndpointPool.markFailed(h.url);
                }
            }
        }
        throw last instanceof ApiError ? (ApiError) last : new ApiError(String.valueOf(
                last == null ? "请求失败" : last.getMessage()));
    }

    /** 竞速线程池（多域名并发请求，取最快成功者） */
    private static final java.util.concurrent.ExecutorService RACE_POOL =
            java.util.concurrent.Executors.newFixedThreadPool(8,
                    new java.util.concurrent.ThreadFactory() {
                        public Thread newThread(Runnable r) {
                            Thread t = new Thread(r, "api-race");
                            t.setDaemon(true);
                            return t;
                        }
                    });

    /** 上次成功的域名在 fallbackChain 中的下标（跨请求记忆，静态共享） */
    private static final java.util.concurrent.atomic.AtomicInteger LAST_GOOD_HOST =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private int lastGoodHost = 0;

    /** 记录成功域名（供下次快速请求使用） */
    public void rememberGoodHost(String url) {
        List<Host> chain = fallbackChain();
        for (int i = 0; i < chain.size(); i++) {
            if (chain.get(i).url.equals(url)) {
                LAST_GOOD_HOST.set(i);
                lastGoodHost = i;
                return;
            }
        }
    }

    /**
     * 首屏关键路径的快速请求。
     *
     * 策略（刻意保守，避免并发打多个域名触发风控 210）：
     *  1) 先单发当前域名 —— 大多数情况一次就中，且能复用 keep-alive 连接；
     *  2) 只有当前域名超时/连接失败时，才并发补一次"上次成功域名"；
     *  3) 仍失败 → 走串行回退链。
     *
     * 与网页端的差别主要在连接复用：网页端用 Session 复用 TLS，
     * 手机端此前每次 disconnect() 都重新握手，这里改成成功后不关闭连接。
     */
    /**
     * 【v2.4】在途请求去重。
     *
     * 问题：切页签/下拉刷新/下载任务叠加时，同一 path 可能被并发请求多次，
     *       请求量成倍放大 → 更易触发 210 风控。
     * 方案：同一 (base|path) 同时只允许一个网络请求在途，其他调用者直接
     *       复用它的结果（或共享它的失败）。请求结束后立即移除，不缓存过期数据。
     */
    private static final java.util.concurrent.ConcurrentHashMap<
            String, java.util.concurrent.FutureTask<JSONObject>> INFLIGHT =
            new java.util.concurrent.ConcurrentHashMap<>();

    private JSONObject requestFast(final String path) throws Exception {
        if (noFallback) return requestRaw(base, path, 2);
        final String key = base + "|" + path;
        java.util.concurrent.FutureTask<JSONObject> ft =
                new java.util.concurrent.FutureTask<>(new java.util.concurrent.Callable<JSONObject>() {
                    public JSONObject call() throws Exception { return requestFastInner(path); }
                });
        java.util.concurrent.FutureTask<JSONObject> prev = INFLIGHT.putIfAbsent(key, ft);
        if (prev != null) {
            // 已有同一路径的请求在途 → 等它，避免重复打服务端
            try {
                return prev.get(20, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // 在途请求失败/超时 → 自己再发一次（不再等待）
            }
        } else {
            try {
                ft.run();
                return ft.get();
            } finally {
                INFLIGHT.remove(key, ft);
            }
        }
        return requestFastInner(path);
    }

    private JSONObject requestFastInner(final String path) throws Exception {
        if (noFallback) return requestRaw(base, path, 2);

        long t0 = System.currentTimeMillis();
        try {
            JSONObject r = requestRaw(base, path, 2);
            if (r != null) return r;
        } catch (ApiError ae) {
            // 【v2.4】210 风控只针对当前域名 → 继续走补路/回退链换域名；
            //   其余业务错误（403/404/code!=200）才直接抛。
            String m = ae.getMessage() == null ? "" : ae.getMessage();
            if (!(m.startsWith("风控") || m.contains("210"))) throw ae;
            android.util.Log.i("CopyManga",
                    "host risk-control(210) on " + base + " → try fallback hosts");
        } catch (Exception e) {
            // 网络层异常（超时/连接不可达）→ 走下面的补路逻辑
            android.util.Log.i("CopyManga", "fast req failed on current host: " + e.getMessage());
        }

        // 补路：上次成功的域名（跨请求记忆）并发试一次
        List<Host> chain = fallbackChain();
        if (lastGoodHost > 0 && lastGoodHost < chain.size()) {
            final Host backup = chain.get(lastGoodHost);
            final java.util.concurrent.CountDownLatch latch =
                    new java.util.concurrent.CountDownLatch(1);
            final List<JSONObject> okList =
                    java.util.Collections.synchronizedList(new ArrayList<JSONObject>());
            RACE_POOL.execute(new Runnable() {
                public void run() {
                    try {
                        JSONObject r = requestRaw(backup.url, path, 1);
                        if (r != null) okList.add(r);
                    } catch (Exception ignored) {
                    } finally {
                        latch.countDown();
                    }
                }
            });
            latch.await(6, java.util.concurrent.TimeUnit.SECONDS);
            if (!okList.isEmpty()) {
                android.util.Log.i("CopyManga", "fast req ok via backup host in "
                        + (System.currentTimeMillis() - t0) + "ms");
                return okList.get(0);
            }
        }

        // 最后兜底：串行回退链
        return requestWithFallback(path);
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
        // 【v2.3+】服务端 status 可能是 {"value":0,"display":"連載中"} 对象或其 JSON 字符串形态，
        // 取 display 展示文案，避免直接显示 "0"
        JSONObject statusObj = c.optJSONObject("status");
        if (statusObj != null) {
            cm.status = statusObj.optString("display", "");
        } else {
            String statusStr = c.optString("status", "");
            if (statusStr != null && statusStr.trim().startsWith("{")) {
                try {
                    cm.status = new JSONObject(statusStr).optString("display", statusStr);
                } catch (Exception ignored) {
                    cm.status = statusStr;
                }
            } else {
                cm.status = statusStr;
            }
        }
        cm.popular = c.optLong("popular", 0);
        cm.brief = c.optString("brief", "");
        JSONArray ta = c.optJSONArray("theme");
        if (ta != null) {
            for (int i = 0; i < ta.length(); i++) {
                JSONObject t = ta.optJSONObject(i);
                if (t == null) continue;
                String n = t.optString("name", "");
                String pw = t.optString("path_word", "");
                if (!n.isEmpty() && !pw.isEmpty()) cm.theme.add(new String[]{n, pw});
            }
        }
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
        JSONObject r = requestFast("/search/comic?q=" + q + "&q_type=&limit="
                + PAGE_SIZE + "&offset=" + offset);
        return parseComicList(r.optJSONArray("list"));
    }

    /** 【v2.3+】按作者搜索（q_type=author），与 search() 并列，仅 q_type 不同 */
    public List<Comic> searchByAuthor(String keyword, int offset) throws Exception {
        String q = URLEncoder.encode(keyword == null ? "" : keyword, "UTF-8");
        JSONObject r = requestFast("/search/comic?q=" + q + "&q_type=author&limit="
                + PAGE_SIZE + "&offset=" + offset);
        return parseComicList(r.optJSONArray("list"));
    }

    /** 题材标签（name + path_word），用于分类页筛选 */
    public List<String[]> themeTags() throws Exception {
        List<String[]> out = new ArrayList<>();
        JSONObject r = requestWithFallback("/h5/filterIndex/comic/tags?type=1");
        JSONArray arr = r.optJSONArray("theme");
        if (arr == null) arr = r.optJSONArray("tags");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String name = o.optString("name", "");
                if (name.isEmpty()) continue;
                out.add(new String[]{name, o.optString("path_word", name)});
            }
        }
        return out;
    }

    // ================================================================
    // mangacopy.com 数据源（与拷贝漫画同源，网页 SSR 提供题材与列表）
    // ================================================================

    /** mangacopy 站点 */
    private static final String MC_SITE = "https://www.mangacopy.com";

    /** mangacopy 官方 Web API（支持完整分页/筛选，优于网页 SSR） */
    private static final String MC_API_BASE = "https://api.mangacopy.com/api/v3";

    /** mangacopy 题材清单缓存 */
    private static final java.util.concurrent.atomic.AtomicReference<List<String[]>>
            MC_THEMES = new java.util.concurrent.atomic.AtomicReference<List<String[]>>(null);

    /**
     * 获取 mangacopy 题材清单。
     *
     * 【v1.6】网页 /filter 页给出完整 64 个题材，但该页在部分网络下不稳定
     * → 先用官方 API /h5/filterIndex/comic/tags 拿基础 20 个，
     * 再尝试网页补齐剩余题材；两者合并去重。
     * 返回 [题材名(path_word), 显示名] 的列表。
     */
    public List<String[]> mangacopyThemes() {
        List<String[]> cached = MC_THEMES.get();
        if (cached != null && !cached.isEmpty()) return cached;
        final java.util.List<String[]> out = new ArrayList<String[]>();
        final java.util.Set<String> seen = new java.util.HashSet<String>();

        // ---- 1) 官方 API（快、稳，但只有 20 个）----
        try {
            JSONObject r = mangacopyApiTags();
            JSONArray th = r.optJSONArray("theme");
            if (th != null) {
                for (int i = 0; i < th.length(); i++) {
                    JSONObject o = th.optJSONObject(i);
                    if (o == null) continue;
                    String pw = o.optString("path_word", "");
                    String label = o.optString("name", "");
                    if (pw.isEmpty() || !seen.add(pw)) continue;
                    out.add(new String[]{label.isEmpty() ? pw : label, pw});
                }
            }
        } catch (Exception e) {
            android.util.Log.w("CopyManga", "mangacopy API tags failed", e);
        }

        // ---- 2) 网页 /filter（补齐到 64 个）----
        String html = fetchText(MC_SITE + "/filter", 15000);
        if (html != null) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                    "href=\"/comics\\?theme=([a-z0-9_]+)\"[^>]*>\\s*([^<]{1,20})\\s*<")
                    .matcher(html);
            while (m.find()) {
                String pw = m.group(1);
                String label = m.group(2).trim();
                if (pw.isEmpty() || !seen.add(pw)) continue;
                out.add(new String[]{label.isEmpty() ? pw : label, pw});
            }
        }

        if (!out.isEmpty()) MC_THEMES.set(out);
        return out;
    }

    /** mangacopy 官方 API 题材清单 /h5/filterIndex/comic/tags?type=1 */
    private JSONObject mangacopyApiTags() throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(
                MC_API_BASE + "/h5/filterIndex/comic/tags?type=1").openConnection();
        c.setRequestMethod("GET");
        c.setConnectTimeout(10000);
        c.setReadTimeout(15000);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Accept", "application/json");
        c.setRequestProperty("platform", "1");
        c.setRequestProperty("version", "2025.08.15");
        c.setRequestProperty("region", "1");
        String body;
        boolean ok = false;
        try {
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) throw new ApiError("HTTP " + code);
            InputStream in = c.getInputStream();
            if ("gzip".equalsIgnoreCase(c.getContentEncoding())) in = new GZIPInputStream(in);
            body = readAll(in);
            ok = true;
        } catch (ApiError ae) {
            throw ae;
        } catch (Exception e) {
            throw new ApiError("网络错误: " + e.getMessage());
        } finally {
            if (!ok && c != null) c.disconnect();
            // 【v2.7】设备指纹轮换（Venera auto_clear_device_info 同款）
            if (ctx != null && Prefs.autoClearDevice(ctx)) Prefs.clearDeviceFingerprint(ctx);
        }
        if (body == null || body.isEmpty()) throw new ApiError("空响应");
        JSONObject data = new JSONObject(body);
        if (data.optInt("code", 200) != 200) throw new ApiError("API code=" + data.optInt("code"));
        JSONObject res = data.optJSONObject("results");
        return res != null ? res : new JSONObject();
    }

    /**
     * mangacopy 分类浏览。
     *
     * 【v1.6】优先走 mangacopy 官方 Web API（api.mangacopy.com/api/v3/comics），
     * 支持 limit/offset/theme/ordering 完整分页与筛选；
     * 失败时回退到网页 SSR（/comics 页面把数据放在
     * <div class="exemptComic-box" total="N" list="[...]"> 的 list 属性里，
     * 但 SSR 只提供首页 50 条，不支持翻页）。
     */
    public List<Comic> mangacopyBrowse(String theme, String ordering, int offset) throws Exception {
        // ---- 优先：官方 Web API（分页正确）----
        Exception apiErr = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            if (attempt > 0) {
                try { Thread.sleep(400L * attempt); } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
            try {
                List<Comic> r = mangacopyApiComics(theme, ordering, offset, 50);
                if (r != null) return r;
                break;   // 空列表是合法结果（末页越界），不重试
            } catch (Exception e) {
                apiErr = e;
            }
        }
        android.util.Log.w("CopyManga", "mangacopy API failed, fallback to SSR", apiErr);

        // ---- 回退：网页 SSR（仅首页 50 条）----
        if (offset > 0) return new ArrayList<Comic>();   // SSR 拿不到第 2 页以后
        StringBuilder url = new StringBuilder(MC_SITE + "/comics?");
        if (theme != null && !theme.isEmpty()) url.append("theme=").append(theme).append('&');
        if (ordering != null && !ordering.isEmpty()) url.append("ordering=").append(ordering);
        String html = fetchText(url.toString(), 18000);
        if (html == null) return new ArrayList<Comic>();

        java.util.regex.Matcher mm = java.util.regex.Pattern.compile(
                "exemptComic-box([^>]*)").matcher(html);
        if (!mm.find()) return new ArrayList<Comic>();
        String attrs = mm.group(1);
        java.util.regex.Matcher lm = java.util.regex.Pattern.compile(
                "list=\"([^\"]+)\"").matcher(attrs);
        if (!lm.find()) return new ArrayList<Comic>();

        String raw = htmlUnescape(lm.group(1));
        String json = pyLiteralToJson(raw);
        if (json == null) return new ArrayList<Comic>();
        JSONArray arr = new JSONArray(json);
        List<Comic> out = new ArrayList<Comic>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            Comic cm = new Comic();
            cm.name = o.optString("name", "");
            cm.pathWord = o.optString("path_word", "");
            cm.cover = o.optString("cover", "");
            cm.author = joinArr(o.optJSONArray("author"));
            cm.status = o.optString("status", "");
            if (cm.name.isEmpty() || cm.pathWord.isEmpty()) continue;
            out.add(cm);
        }
        return out;
    }

    /**
     * 通过 mangacopy 官方 Web API 取分类列表（支持完整分页/筛选）。
     * 端点: https://api.mangacopy.com/api/v3/comics
     */
    private List<Comic> mangacopyApiComics(String theme, String ordering, int offset, int limit)
            throws Exception {
        StringBuilder sb = new StringBuilder(MC_API_BASE + "/comics?limit=" + limit
                + "&offset=" + offset);
        if (theme != null && !theme.isEmpty()) sb.append("&theme=").append(theme);
        if (ordering != null && !ordering.isEmpty()) sb.append("&ordering=").append(ordering);

        HttpURLConnection c = (HttpURLConnection) new URL(sb.toString()).openConnection();
        c.setRequestMethod("GET");
        c.setConnectTimeout(10000);
        c.setReadTimeout(15000);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Accept", "application/json");
        c.setRequestProperty("platform", "1");
        c.setRequestProperty("version", "2025.08.15");
        c.setRequestProperty("region", "1");
        String body;
        boolean ok = false;
        try {
            int code = c.getResponseCode();
            if (code == 210) {
                mark210();
                String eb = readErrorBody(c);
                LAST_210_MESSAGE = extract210Message(eb);
                LAST_210_WAIT_SEC = parse210WaitSec(eb);
                throw new ApiError("风控拦截(210)"
                        + (LAST_210_MESSAGE.isEmpty() ? "" : "：" + LAST_210_MESSAGE));
            }
            if (code < 200 || code >= 300) throw new ApiError("HTTP " + code);
            InputStream in = c.getInputStream();
            if ("gzip".equalsIgnoreCase(c.getContentEncoding())) in = new GZIPInputStream(in);
            body = readAll(in);
            ok = true;
        } catch (ApiError ae) {
            throw ae;
        } catch (Exception e) {
            throw new ApiError("网络错误: " + e.getMessage());
        } finally {
            if (!ok && c != null) c.disconnect();
            // 【v2.7】设备指纹轮换（Venera auto_clear_device_info 同款）
            if (ctx != null && Prefs.autoClearDevice(ctx)) Prefs.clearDeviceFingerprint(ctx);
        }
        if (body == null || body.isEmpty()) throw new ApiError("空响应");
        if (body.trim().startsWith("<")) throw new ApiError("返回HTML(非API)");
        JSONObject data = new JSONObject(body);
        int code = data.optInt("code", 200);
        if (code != 200) {
            if (code == 210) {
                mark210();
                String eb = readErrorBody(c);
                LAST_210_MESSAGE = extract210Message(eb);
                LAST_210_WAIT_SEC = parse210WaitSec(eb);
                throw new ApiError("风控拦截(210)"
                        + (LAST_210_MESSAGE.isEmpty() ? "" : "：" + LAST_210_MESSAGE));
            }
            throw new ApiError("API code=" + code);
        }
        JSONObject results = data.optJSONObject("results");
        if (results == null) return new ArrayList<Comic>();
        JSONArray arr = results.optJSONArray("list");
        if (arr == null) return new ArrayList<Comic>();
        List<Comic> out = new ArrayList<Comic>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            Comic cm = new Comic();
            cm.name = o.optString("name", "");
            cm.pathWord = o.optString("path_word", "");
            cm.cover = o.optString("cover", "");
            cm.author = joinArr(o.optJSONArray("author"));
            cm.status = o.optString("status", "");
            if (cm.name.isEmpty() || cm.pathWord.isEmpty()) continue;
            out.add(cm);
        }
        return out;
    }

    /** HTML 实体反转义（&#x27; &#39; &amp; &quot; 等） */
    private static String htmlUnescape(String s) {
        if (s == null) return "";
        return s.replace("&#x27;", "'").replace("&#39;", "'")
                .replace("&#x2F;", "/").replace("&#x3D;", "=")
                .replace("&quot;", "\"").replace("&lt;", "<")
                .replace("&gt;", ">").replace("&nbsp;", " ")
                .replace("&amp;", "&");
    }

    /**
     * Python 字面量 → 标准 JSON。
     * mangacopy 的 list 属性是 Python repr（单引号），但实测不含双引号与反斜杠，
     * 因此可以安全地把「字符串外的单引号」换成双引号。
     */
    private static String pyLiteralToJson(String s) {
        if (s == null || s.isEmpty()) return null;
        if (s.indexOf('"') >= 0) {
            // 含双引号 → 保守处理：只替换作为定界符的单引号
            try {
                return pyLiteralToJsonSafe(s);
            } catch (Exception e) {
                return null;
            }
        }
        StringBuilder sb = new StringBuilder(s.length() + 16);
        boolean inStr = false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '\'') {
                sb.append('"');
                inStr = !inStr;
            } else if (ch == '"' && !inStr) {
                // 不该出现的裸双引号 → 转义
                sb.append("\\\"");
            } else {
                sb.append(ch);
            }
        }
        if (inStr) return null;   // 引号不配对 → 放弃
        return sb.toString();
    }

    /** 含双引号时的安全转换：逐字符扫描，区分字符串内外 */
    private static String pyLiteralToJsonSafe(String s) throws Exception {
        StringBuilder sb = new StringBuilder(s.length() + 16);
        boolean inStr = false;
        char quote = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (!inStr) {
                if (ch == '\'' || ch == '"') {
                    inStr = true;
                    quote = ch;
                    sb.append('"');
                } else {
                    sb.append(ch);
                }
            } else {
                if (ch == '\\') {
                    // 转义序列：原样保留，但把 \' 统一为 '
                    if (i + 1 < s.length()) {
                        char nx = s.charAt(i + 1);
                        if (nx == '\'') {
                            sb.append("'");
                            i++;
                            continue;
                        }
                        sb.append(ch).append(nx);
                        i++;
                        continue;
                    }
                    sb.append(ch);
                } else if (ch == quote) {
                    inStr = false;
                    sb.append('"');
                } else {
                    sb.append(ch);
                }
            }
        }
        if (inStr) throw new IllegalArgumentException("引号不配对");
        return sb.toString();
    }

    /** 分类浏览：ordering / theme / top 与桌面端一致 */
    public List<Comic> browse(int offset, String ordering, String theme, String top) throws Exception {
        StringBuilder q = new StringBuilder("/comics?limit=" + PAGE_SIZE + "&offset=" + offset);
        if (ordering != null && !ordering.isEmpty()) q.append("&ordering=").append(ordering);
        if (theme != null && !theme.isEmpty()) q.append("&theme=").append(theme);
        if (top != null && !top.isEmpty()) q.append("&top=").append(top);
        JSONObject r = requestFast(q.toString());
        return parseComicList(r.optJSONArray("list"));
    }

    /** 【v2.3+】复用 chapterGroups() 已拿到的 /comic2 响应，避免详情补拉重复请求 */
    private static final java.util.concurrent.ConcurrentHashMap<String, Object[]> COMIC2_CACHE =
            new java.util.concurrent.ConcurrentHashMap<String, Object[]>();
    private static final long COMIC2_CACHE_MS = 60_000L;

    public Comic detail(String pathWord) throws Exception {
        Object[] hit = COMIC2_CACHE.get(pathWord);
        if (hit != null && (Long) hit[1] > System.currentTimeMillis()) {
            return (Comic) hit[0];
        }
        JSONObject r = requestFast("/comic2/" + pathWord + "?in_mainland=true");
        JSONObject comicObj = r.optJSONObject("comic");
        if (comicObj == null) throw new ApiError("详情为空");
        Comic cm = parseComic(comicObj);
        COMIC2_CACHE.put(pathWord, new Object[]{cm, System.currentTimeMillis() + COMIC2_CACHE_MS});
        return cm;
    }

    /**
 * 章节分组信息（单行本 / 番外篇 / 默认话数 …）。
     * pathWord = 分组接口路径（default / tankobon / extra …）
     */
    public static final class ChapterGroup {
        public final String pathWord;
        public final String name;
        public final int count;
        public ChapterGroup(String pathWord, String name, int count) {
            this.pathWord = pathWord;
            this.name = name;
            this.count = count;
        }
    }

    /**
     * 判断是否为默认分组。
     * 服务端返回的默认组名可能是「默认」「默認」「Default」等多种写法，
     * 必须统一识别，否则会被误当成"单行本/番外"分组。
     */
    public static boolean isDefaultGroup(String name) {
        if (name == null) return true;
        String n = name.trim().toLowerCase();
        return n.isEmpty() || n.equals("默认") || n.equals("默認")
                || n.equals("default") || n.equals("默认分组") || n.equals("主线");
    }

    /**
     * 取章节分组清单。
     *
     * 【v1.8 修复】分组信息只在**漫画详情接口** /comic2/{pw} 的 results.groups 里，
     * 章节接口 /comic/{pw}/group/{gp}/chapters 的响应中**没有 groups 字段**。
     * 之前误从章节接口取分组 → 永远拿不到 → 单行本/番外篇整组丢失。
     *
     * 详情响应体积较大，这里做 60 秒短缓存，避免首屏/后台补齐各拉一次。
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, Object[]> GROUP_CACHE =
            new java.util.concurrent.ConcurrentHashMap<String, Object[]>();
    private static final long GROUP_CACHE_MS = 60_000L;

    public List<ChapterGroup> chapterGroups(String pathWord) throws Exception {
        Object[] hit = GROUP_CACHE.get(pathWord);
        if (hit != null && (Long) hit[1] > System.currentTimeMillis()) {
            @SuppressWarnings("unchecked")
            List<ChapterGroup> cached = (List<ChapterGroup>) hit[0];
            return new ArrayList<ChapterGroup>(cached);
        }
        List<ChapterGroup> out = new ArrayList<>();
        JSONObject r = requestFast("/comic2/" + pathWord + "?in_mainland=true");
        // 【v2.3+】顺手复用本次 /comic2 响应写详情缓存，供 detail(pw) 零 HTTP 命中
        JSONObject comicObj = r.optJSONObject("comic");
        if (comicObj != null) {
            COMIC2_CACHE.put(pathWord,
                    new Object[]{parseComic(comicObj), System.currentTimeMillis() + COMIC2_CACHE_MS});
        }
        JSONObject groups = r.optJSONObject("groups");
        if (groups == null) return out;
        java.util.Iterator<String> it = groups.keys();
        while (it.hasNext()) {
            String gk = it.next();
            JSONObject gv = groups.optJSONObject(gk);
            if (gv == null) continue;
            String gp = gv.optString("path_word", gk);
            String gn = gv.optString("name", gk);
            int cnt = gv.optInt("count", 0);
            out.add(new ChapterGroup(gp, gn, cnt));
        }
        // 默认分组排最前，其余按名称稳定排序
        java.util.Collections.sort(out, new Comparator<ChapterGroup>() {
            @Override
            public int compare(ChapterGroup a, ChapterGroup b) {
                boolean da = "default".equals(a.pathWord);
                boolean db = "default".equals(b.pathWord);
                if (da != db) return da ? -1 : 1;
                return a.name.compareTo(b.name);
            }
        });
        GROUP_CACHE.put(pathWord, new Object[]{out, System.currentTimeMillis() + GROUP_CACHE_MS});
        return out;
    }

    /** 首屏章节：只取默认分组（一次请求，最快，先把界面点亮）
     *  【v1.8】带上默认分组名，便于 UI 分区渲染 */
    /**
     * 【v2.7】账号登录（对齐 Venera copy_manga.js 的 account.login）。
     *
     * 密码处理：Base64(password + "-" + salt)
     *  - App 线路（platform=3）：salt 为 4 位随机数（Venera 同款）
     *  - Web 线路（platform=1）：salt 固定 1729（官方网页端约定）
     * 报文是 form-urlencoded，且 password 值后紧跟一个换行再 `&salt=`（服务端校验的一部分）。
     */
    public String login(String account, String pwd) throws Exception {
        int salt = isAppApi()
                ? (1000 + new java.util.Random().nextInt(9000))
                : 1729;
        String b64 = android.util.Base64.encodeToString(
                (pwd + "-" + salt).getBytes("UTF-8"), android.util.Base64.NO_WRAP);
        String form = "username=" + account + "&password=" + b64
                + "\n&salt=" + salt + "&authorization=Token+";

        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(base + "/login").openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(10000);
            c.setReadTimeout(15000);
            applyHeaders(c);
            c.setRequestProperty("Content-Type",
                    "application/x-www-form-urlencoded;charset=utf-8");
            java.io.OutputStream os = c.getOutputStream();
            os.write(form.getBytes("UTF-8"));
            os.flush();
            os.close();

            int code = c.getResponseCode();
            InputStream in = code == 200 ? c.getInputStream() : c.getErrorStream();
            if (in == null) throw new ApiError("登录失败(空响应)");
            if ("gzip".equalsIgnoreCase(c.getContentEncoding())) in = new GZIPInputStream(in);
            String body = readAll(in);

            if (code == 210) { mark210(); throw new ApiError("登录被风控(210)"); }
            if (code == 401) throw new ApiError("账号或密码错误");
            if (code != 200) throw new ApiError("登录失败(HTTP " + code + ")");

            JSONObject j = new JSONObject(body);
            Object cd = j.opt("code");
            if (cd != null && !"200".equals(String.valueOf(cd))) {
                throw new ApiError("登录失败：" + j.optString("message", "code=" + cd));
            }
            JSONObject r = j.optJSONObject("results");
            String tk = r == null ? "" : r.optString("token", "");
            if (tk.isEmpty()) throw new ApiError("登录失败：未返回 token");
            this.token = tk;
            return tk;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    // ==================== 【v1.8】账号收藏同步接口 ====================
    // 复用 requestRaw / requestPostRaw → applyHeaders，自动获得签名头、authorization、
    // request_id 注入与域名冷却/回退；不另起 HTTP 栈。

    /** 拉取账号收藏列表（分页）。返回 results（total/list），须在工作线程调用。 */
    public JSONObject collectComics(int offset) throws Exception {
        return collectComics(offset, "-datetime_updated");
    }

    /** 拉取账号收藏列表，ordering：-datetime_updated / -datetime_browse。 */
    public JSONObject collectComics(int offset, String ordering) throws Exception {
        String ord = (ordering == null || ordering.isEmpty()) ? "-datetime_updated" : ordering;
        String path = "/member/collect/comics?limit=30&offset=" + Math.max(0, offset)
                + "&free_type=1&ordering=" + ord;
        return requestRaw(base, path, 2);
    }

    /** 【v2.3】拉取账号云端阅读记录（只读，分页），复用 requestRaw 自动带 Token/Web 头。 */
    public JSONObject browseComics(int offset) throws Exception {
        String path = "/member/browse/comics?limit=30&offset=" + Math.max(0, offset);
        return requestRaw(base, path, 2);
    }

    /** 取漫画 UUID（增删接口 comic_id 必须是 UUID，不是 pathWord）。 */
    public String comicUuid(String pathWord) throws Exception {
        if (pathWord == null || pathWord.isEmpty()) return "";
        String path = "/comic2/" + pathWord + "?in_mainland=true";
        JSONObject results = requestRaw(base, path, 2);
        JSONObject comic = results.optJSONObject("comic");
        if (comic == null) return "";
        return comic.optString("uuid", "");
    }

    /** 收藏 / 取消收藏：isCollect=1 收藏，0 取消。 */
    public JSONObject collectComic(String uuid, int isCollect) throws Exception {
        if (uuid == null || uuid.isEmpty()) throw new ApiError("缺少漫画 UUID，无法同步收藏");
        String auth = URLEncoder.encode("Token " + token, "UTF-8");
        String form = "comic_id=" + URLEncoder.encode(uuid, "UTF-8")
                + "&is_collect=" + (isCollect != 0 ? 1 : 0)
                + "&authorization=" + auth;
        return requestPostRaw(base, "/member/collect/comic", form, 2);
    }

    /** POST 单次请求（复用 applyHeaders 的域名协议匹配与错误处理） */
    private JSONObject requestPostOnce(String baseUrl, String path, String form) throws Exception {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(baseUrl + path).openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(10000);
            c.setReadTimeout(15000);
            Host target = null;
            for (Host h : BUILTIN_HOSTS) {
                if (h.url.equals(baseUrl)) { target = h; break; }
            }
            applyHeaders(c, target != null ? target.platform : platform,
                    target != null ? target.version : appVersion);
            c.setRequestProperty("Content-Type",
                    "application/x-www-form-urlencoded;charset=utf-8");
            java.io.OutputStream os = c.getOutputStream();
            os.write(form.getBytes("UTF-8"));
            os.flush();
            os.close();

            int code = c.getResponseCode();
            InputStream in = code == 200 ? c.getInputStream() : c.getErrorStream();
            if (in == null) throw new ApiError("空响应");
            if ("gzip".equalsIgnoreCase(c.getContentEncoding())) in = new GZIPInputStream(in);
            String body = readAll(in);
            if (code == 210) { mark210(); throw new ApiError("风控拦截(210)"); }
            if (code == 401) throw new ApiError("登录已失效，请重新登录");
            if (code != 200) throw new ApiError("HTTP " + code);
            if (body.trim().startsWith("<")) throw new ApiError("返回HTML(非API)");
            JSONObject data;
            try {
                data = new JSONObject(body);
            } catch (org.json.JSONException je) {
                throw new ApiError("返回非JSON数据");
            }
            Object cd = data.opt("code");
            if (cd != null && !"200".equals(String.valueOf(cd))) {
                throw new ApiError("接口返回 code=" + cd);
            }
            Object results = data.opt("results");
            return results instanceof JSONObject ? (JSONObject) results : data;
        } catch (ApiError ae) {
            throw ae;
        } catch (java.net.SocketTimeoutException te) {
            throw new ApiError("请求超时");
        } catch (java.net.UnknownHostException ue) {
            throw new ApiError("域名无法解析");
        } catch (java.net.ConnectException ce) {
            throw new ApiError("连接不可达");
        } catch (java.io.IOException ioe) {
            throw new ApiError("网络错误: " + ioe.getMessage());
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** POST 带重试与域名冷却（与 requestRaw 同策略） */
    private JSONObject requestPostRaw(String baseUrl, String path, String form, int maxRetry)
            throws Exception {
        path = withRequestId(path);
        if (EndpointPool.isCooling(baseUrl)) throw new ApiError("触发风控，暂停请求中");
        Exception last = null;
        for (int attempt = 0; attempt <= maxRetry; attempt++) {
            if (attempt > 0) {
                try { Thread.sleep(backoffMs(attempt - 1)); }
                catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            }
            rateLimit();
            try {
                JSONObject r = requestPostOnce(baseUrl, path, form);
                FAIL_STREAK.set(0);
                return r;
            } catch (ApiError ae) {
                last = ae;
                if (ae.getMessage() != null && ae.getMessage().startsWith("风控")) {
                    EndpointPool.markRiskControl(baseUrl);
                    throw ae;
                }
                if (attempt >= maxRetry) throw ae;
            } catch (Exception e) {
                last = e;
                if (attempt >= maxRetry) break;
            }
        }
        if (last instanceof ApiError) throw (ApiError) last;
        throw last instanceof Exception ? (Exception) last : new ApiError("请求失败");
    }

    public List<Chapter> chaptersFast(String pathWord) throws Exception {
        List<Chapter> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        String gname = "默认";
        try {
            List<ChapterGroup> gs = chapterGroups(pathWord);
            for (ChapterGroup g : gs) {
                if ("default".equals(g.pathWord)) { gname = g.name; break; }
            }
        } catch (Exception ignored) {
        }
        final String chPath = "/comic/" + pathWord
                + "/group/default/chapters?limit=500&offset=0&in_mainland=true";
        JSONObject r = requestFast(chPath);
        collectChapters(r, out, seen, gname);

        // 【v2.6】空章节兜底：不同线路的数据**并非同步**。
        //   实测 copy202601.com / copy4000.com 对同一作品返回 total:0（空），
        //   而 manga2026.xyz / 2024manga.com 有完整章节。
        //   官方线路下发接口推荐的第一个域名恰好可能是"空数据"线路，
        //   因此这里在结果为空时主动换下一个候选线路再试（最多 3 个），
        //   避免用户看到"0 章"而误以为作品没内容。
        if (out.isEmpty()) {
            int tried = 0;
            for (Host h : fallbackChain()) {
                if (h.url.equals(base) || tried >= 3) continue;
                tried++;
                try {
                    JSONObject r2 = requestRaw(h.url, chPath, 1);
                    List<Chapter> alt = new ArrayList<>();
                    Set<String> seen2 = new HashSet<>();
                    collectChapters(r2, alt, seen2, gname);
                    if (!alt.isEmpty()) {
                        android.util.Log.i("CopyManga",
                                "chapters empty on " + base + " → got " + alt.size()
                                        + " from " + h.url);
                        rememberGoodHost(h.url);
                        return alt;
                    }
                } catch (Exception ignored) {
                }
            }
        }
        return out;
    }

    /** 其余分组（后台补齐；exclude 里的 uuid 不会重复返回）
     *  各分组并行拉取，避免串行等待。
     *
     *  【v1.8 修复】分组清单来自**详情接口**（章节接口没有 groups 字段），
     *  并且这里同时把分组名写进 Chapter.group，供 UI 分区渲染。 */
    public List<Chapter> chaptersOtherGroups(String pathWord, Set<String> exclude) throws Exception {
        final List<Chapter> out = new ArrayList<>();
        List<ChapterGroup> groups = chapterGroups(pathWord);
        if (groups.isEmpty()) return out;

        final List<String> groupPaths = new ArrayList<>();
        final List<String> groupNames = new ArrayList<>();
        for (ChapterGroup g : groups) {
            if ("default".equals(g.pathWord)) continue;
            groupPaths.add(g.pathWord);
            groupNames.add(g.name);
        }
        if (groupPaths.isEmpty()) return out;

        final java.util.concurrent.CountDownLatch latch =
                new java.util.concurrent.CountDownLatch(groupPaths.size());
        final Object lock = new Object();
        for (int i = 0; i < groupPaths.size(); i++) {
            final int gi = i;
            RACE_POOL.execute(new Runnable() {
                public void run() {
                    try {
                        JSONObject r2 = requestWithFallback("/comic/" + pathWord + "/group/"
                                + groupPaths.get(gi) + "/chapters?limit=500&offset=0&in_mainland=true");
                        synchronized (lock) {
                            collectChapters(r2, out, exclude, groupNames.get(gi));
                        }
                    } catch (Exception ignored) {
                    } finally {
                        latch.countDown();
                    }
                }
            });
        }
        latch.await(15, java.util.concurrent.TimeUnit.SECONDS);
        return out;
    }

    /** 章节列表（含全部分组，与桌面端一致）
     *  【v1.8 修复】分组清单来自详情接口（章节接口没有 groups 字段） */
    public List<Chapter> chapters(String pathWord) throws Exception {
        List<Chapter> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        // 默认分组优先取，保证首屏内容先到位
        try {
            JSONObject r = requestWithFallback("/comic/" + pathWord
                    + "/group/default/chapters?limit=500&offset=0&in_mainland=true");
            collectChapters(r, out, seen, "");
        } catch (Exception ignored) {
        }
        List<ChapterGroup> groups = chapterGroups(pathWord);
        for (ChapterGroup g : groups) {
            if ("default".equals(g.pathWord)) continue;
            try {
                JSONObject r2 = requestWithFallback("/comic/" + pathWord + "/group/"
                        + g.pathWord + "/chapters?limit=500&offset=0&in_mainland=true");
                collectChapters(r2, out, seen, g.name);
            } catch (Exception ignored) {
            }
            android.os.SystemClock.sleep(120);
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
        final String imgPath = "/comic/" + pathWord + "/chapter2/" + uuid
                + "?in_mainland=true";
        JSONObject r = requestFast(imgPath);
        List<String> ordered = parseChapterImages(r);

        // 【v3.0 修复】图片列表为空 → 换下一个候选线路再试。
        //   根因：默认 App 线路(api.copy2000.online / copy202601)的 chapter2
        //   实测返回 results:null，而 Web API(platform=1) 域名能返回完整 contents。
        //   旧循环用 tried>=3 且跳过 base，常常还没走到 Web 域名就耗尽；这里
        //   放宽次数并把「登录态/签名头」按目标域名协议自动匹配（requestOnce 已做）。
        if (ordered.isEmpty()) {
            int tried = 0;
            for (Host h : imageFallbackChain()) {
                if (h.url.equals(base)) continue;
                if (tried >= 8) break;              // 覆盖全部内置候选
                tried++;
                try {
                    List<String> alt = parseChapterImages(requestRaw(h.url, imgPath, 1));
                    if (!alt.isEmpty()) {
                        android.util.Log.i("CopyManga",
                                "images empty on " + base + " → got " + alt.size()
                                        + " from " + h.url);
                        rememberGoodHost(h.url);
                        return alt;
                    }
                } catch (Exception ignored) {
                }
            }
        }
        return ordered;
    }

    /** 解析 chapter2 返回的图片列表并按页序排序（含画质替换） */
    private List<String> parseChapterImages(JSONObject r) {
        if (r == null) return new ArrayList<String>();
        JSONObject ch = r.optJSONObject("chapter");
        if (ch == null) ch = r;
        JSONArray contents = ch.optJSONArray("contents");
        List<String> urls = new ArrayList<String>();
        List<Integer> idxs = new ArrayList<Integer>();
        if (contents != null) {
            for (int i = 0; i < contents.length(); i++) {
                // 【v3.0】兼容 contents 元素为 URL 字符串或 {"url":...} 对象
                String u = CopyApi.contentUrl(contents.opt(i));
                JSONObject o = contents.optJSONObject(i);
                urls.add(u);
                idxs.add(o != null && o.has("index") && !o.isNull("index")
                        ? Integer.valueOf(o.optInt("index", -1)) : null);
            }
        }
        List<String> ordered = orderImages(urls, idxs);
        // 【v3.0】对齐 Venera loadEp：画质替换统一走 CopyApi（同一正则）。
        //   在线阅读与下载共用同一套 URL，不再出现"下载高清、在线低清"的不一致。
        if (ctx != null && Prefs.highQuality(ctx)) {
            String q = Prefs.imageQuality(ctx);
            for (int i = 0; i < ordered.size(); i++) {
                String u = ordered.get(i);
                if (u == null || u.isEmpty()) continue;
                ordered.set(i, CopyApi.qualityVariant(u, q));
            }
        }
        return ordered;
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
