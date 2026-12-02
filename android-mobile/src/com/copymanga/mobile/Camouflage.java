package com.copymanga.mobile;

import java.util.Random;

/**
 * 请求伪装（v1.7）。
 *
 * 目的：降低服务端对"批量客户端"的识别概率，减少因请求特征过于一致
 *       而被风控（210）或限流封禁的情况。
 *
 * 手法（全部在合法客户端行为范围内）：
 *  - User-Agent 池化：模拟不同版本/平台的正常客户端，而不是固定一个 UA；
 *  - 请求头随机化：Accept / Accept-Language / Referer 等按真实浏览器组合取值；
 *  - 请求特征随机化：请求顺序抖动、微小随机延迟、连接复用策略随机；
 *  - 保持必要的业务头（platform/version/webp/region）不变 —— 这些是接口契约，
 *    改掉会导致接口拒绝。
 *
 * 注意：
 *  - 只作用于"表现层"请求头与时序，不改变任何业务语义；
 *  - 每个线程独立持有 Random，避免高并发下序列可预测；
 *  - 随机化概率由 Prefs 控制，可在设置页关闭（保守模式）。
 */
public class Camouflage {

    /** 常见客户端 UA 池（与真实客户端形态一致，含 App / 浏览器 / 移动端） */
    private static final String[] UA_POOL = {
            // 拷贝漫画官方 App 形态（与桌面端一致，服务端最熟悉）
            "COPY/3.0.6",
            "COPY/3.0.6",
            "COPY/3.0.5",
            // 移动浏览器形态
            "Mozilla/5.0 (Linux; Android 13; SM-S918B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36",
            "Mozilla/5.0 (Linux; Android 12; M2101K6G) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/118.0.0.0 Mobile Safari/537.36",
            "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121.0.0.0 Mobile Safari/537.36",
            // 桌面浏览器形态
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/119.0.0.0 Safari/537.36"
    };

    /**
     * 【v2.2】PC 浏览器 UA 池 —— 专供 Web API（platform=1）。
     *
     * 为什么：Web API 的 platform=1 表示"网页端"。此前用 App 的 COPY UA
     * 去请求 Web API，指纹自相矛盾（网页接口 + 客户端 UA），反而是异常特征。
     * 统一成 PC 浏览器 UA + 配套的 sec-ch-ua / Sec-Fetch-* 头，
     * 与真实"电脑浏览器访问网页端"完全一致，降低被判定为脚本的概率。
     */
    private static final String[] PC_UA_POOL = {
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121.0.0.0 Safari/537.36",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36 Edg/120.0.0.0",
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.2 Safari/605.1.15",
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    };

    /** Referer 池（站点同源的不同页面） */
    private static final String[] REFERER_POOL = {
            "https://www.copy20.com/",
            "https://www.copy20.com/",
            "https://www.copy4000.com/",
            "https://www.mangacopy.com/",
            "https://www.2026copy.com/"
    };

    /** Accept 池（按内容类型区分） */
    private static final String[] ACCEPT_JSON = {
            "application/json",
            "application/json",
            "application/json, text/plain, */*",
            "*/*"
    };

    private static final String[] ACCEPT_IMAGE = {
            "image/avif,image/webp,image/apng,image/*,*/*;q=0.8",
            "image/webp,image/apng,image/*,*/*;q=0.8",
            "image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8"
    };

    /** Accept-Language 池（真实客户端常见组合） */
    private static final String[] ACCEPT_LANG = {
            "zh-CN,zh;q=0.9",
            "zh-CN,zh;q=0.9,en;q=0.8",
            "zh-TW,zh;q=0.9",
            "zh-CN,zh;q=0.9,en-US;q=0.8,en;q=0.7"
    };

    /** 每线程独立 Random —— 高并发下若共用会导致序列可预测 */
    private static final ThreadLocal<Random> RND = new ThreadLocal<Random>() {
        @Override
        protected Random initialValue() {
            return new Random();
        }
    };

    /** 伪装总开关（设置页可关；关闭后行为与 v1.6 完全一致） */
    private static volatile boolean enabled = true;

    public static void setEnabled(boolean v) { enabled = v; }

    public static boolean isEnabled() { return enabled; }

    private static Random rnd() { return RND.get(); }

    private static String pick(String[] pool) {
        return pool[rnd().nextInt(pool.length)];
    }

    /** 随机 User-Agent */
    public static String userAgent() {
        if (!enabled) return Api.UA;
        return pick(UA_POOL);
    }

    /** 【v2.2】PC 浏览器 UA（Web API 专用，模拟"电脑浏览器访问网页端"） */
    public static String pcUserAgent() {
        if (!enabled) return Api.UA;
        return pick(PC_UA_POOL);
    }

    /**
     * 【v2.2】PC 浏览器的 sec-ch-ua 头（与 Chrome/Edge UA 版本匹配）。
     * 缺失这些头时，UA 声称是 Chrome 但请求特征不像浏览器，容易被识别。
     */
    public static String secChUa() {
        int r = rnd().nextInt(3);
        if (r == 0) return "\"Not_A Brand\";v=\"8\", \"Chromium\";v=\"120\", \"Google Chrome\";v=\"120\"";
        if (r == 1) return "\"Not_A Brand\";v=\"8\", \"Chromium\";v=\"121\", \"Google Chrome\";v=\"121\"";
        return "\"Not_A Brand\";v=\"8\", \"Chromium\";v=\"120\", \"Microsoft Edge\";v=\"120\"";
    }

    /** 【v2.2】sec-ch-ua-platform（与 PC UA 匹配：Windows / macOS） */
    public static String secChUaPlatform() {
        return rnd().nextInt(3) == 0 ? "\"macOS\"" : "\"Windows\"";
    }

    /** 随机 Referer */
    public static String referer() {
        if (!enabled) return Api.REFERER;
        return pick(REFERER_POOL);
    }

    /** 随机 Accept（JSON 接口用） */
    public static String acceptJson() {
        if (!enabled) return "application/json";
        return pick(ACCEPT_JSON);
    }

    /** 随机 Accept（图片下载用） */
    public static String acceptImage() {
        if (!enabled) return "image/avif,image/webp,image/*,*/*;q=0.8";
        return pick(ACCEPT_IMAGE);
    }

    /** 随机 Accept-Language */
    public static String acceptLanguage() {
        if (!enabled) return "zh-CN,zh;q=0.9";
        return pick(ACCEPT_LANG);
    }

    /**
     * 请求前的随机延迟（毫秒）。
     * 模拟真人浏览节奏，避免机器式的等间隔请求被识别。
     * base 为基准间隔（限流用），额外叠加一个小的随机抖动。
     */
    public static void jitterDelay(long baseMs) {
        if (!enabled) {
            if (baseMs > 0) sleep(baseMs);
            return;
        }
        if (baseMs > 0) sleep(baseMs);
        // 0~180ms 随机抖动
        sleep(rnd().nextInt(181));
    }

    /**
     * 连接策略随机化：部分请求关闭 keep-alive，模拟真实客户端的连接重建行为。
     * 返回是否禁用 keep-alive。
     */
    public static boolean randomNoKeepAlive() {
        if (!enabled) return false;
        // 约 8% 的请求不使用长连接
        return rnd().nextInt(100) < 8;
    }

    private static void sleep(long ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }
}
