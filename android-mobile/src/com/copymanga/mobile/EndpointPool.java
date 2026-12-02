package com.copymanga.mobile;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 动态地址变换（v1.7）—— 应对 IP 封禁 / 单域名被限流。
 *
 * 背景：服务端对同一 IP 的高频请求会返回 210（风控）或直接超时。
 *      单一域名被"钉死"后，继续重试该域名毫无意义。
 *
 * 方案（在现有 Api.fallbackChain 架构上扩展，不改动原有调用方式）：
 *  1. **地址池**：把同一业务的多个可用入口（API 域名 / 站点镜像）组成池子；
 *  2. **失败冷却**：某个地址失败后进入冷却期，冷却期内不再优先使用它；
 *  3. **动态轮换**：每次请求按下标轮转起点，保证流量分散在多个地址上；
 *  4. **冷却退避**：连续失败次数越多，冷却时间越长（递增退避）。
 *
 * 设计约束：
 *  - 不改变任何业务语义，只是"换一个入口拿同样的数据"；
 *  - 冷却表是进程内静态的，避免频繁持久化；
 *  - 全部地址都不可用时返回空列表，由调用方走原有的错误路径。
 */
public class EndpointPool {

    /** 单个地址的失败状态 */
    private static class Entry {
        /** 连续失败次数 */
        int fails = 0;
        /** 冷却截止时间戳 */
        long coolUntil = 0;
    }

    /** 地址 → 状态（ConcurrentHashMap 支持并发读写） */
    private static final ConcurrentHashMap<String, Entry> STATES =
            new ConcurrentHashMap<String, Entry>();

    /** 基础冷却时长（毫秒），随失败次数递增 */
    private static final long BASE_COOL_MS = 30_000L;
    /** 冷却时长上限（毫秒） */
    private static final long MAX_COOL_MS = 10 * 60_000L;

    /** 轮转指针（静态共享，保证多实例请求分散到不同地址） */
    private static final java.util.concurrent.atomic.AtomicInteger ROTATE =
            new java.util.concurrent.atomic.AtomicInteger(0);

    /** 是否启用地址变换（设置页可关） */
    private static volatile boolean enabled = true;

    public static void setEnabled(boolean v) { enabled = v; }

    public static boolean isEnabled() { return enabled; }

    /**
     * 递增退避的冷却时长：30s → 60s → 120s … 最长 10 分钟。
     */
    static long coolMs(int fails) {
        int n = Math.max(1, Math.min(6, fails));
        long ms = BASE_COOL_MS * (1L << (n - 1));
        return Math.min(MAX_COOL_MS, ms);
    }

    /** 记录一次失败，该地址进入冷却 */
    public static void markFailed(String url) {
        if (url == null || url.isEmpty()) return;
        Entry e = STATES.get(url);
        if (e == null) {
            Entry ne = new Entry();
            e = STATES.putIfAbsent(url, ne);
            if (e == null) e = ne;
        }
        synchronized (e) {
            e.fails++;
            e.coolUntil = System.currentTimeMillis() + coolMs(e.fails);
        }
    }

    /**
     * 【v2.2】记录一次**风控（210）**命中。
     * 风控比普通网络失败严重得多：服务端已明确标记该入口/IP 可疑，
     * 立刻重试只会加深封禁。因此给更长冷却（3 分钟起，递增到 30 分钟上限）。
     */
    public static void markRiskControl(String url) {
        if (url == null || url.isEmpty()) return;
        Entry e = STATES.get(url);
        if (e == null) {
            Entry ne = new Entry();
            e = STATES.putIfAbsent(url, ne);
            if (e == null) e = ne;
        }
        synchronized (e) {
            e.fails += 3;                     // 风控一次约等于三次普通失败
            long ms = Math.min(30 * 60_000L, 180_000L * Math.max(1, e.fails / 3));
            e.coolUntil = System.currentTimeMillis() + ms;
        }
    }

    /** 记录一次成功，该地址解除冷却并重置失败计数 */
    public static void markSuccess(String url) {
        if (url == null || url.isEmpty()) return;
        Entry e = STATES.get(url);
        if (e != null) {
            synchronized (e) {
                e.fails = 0;
                e.coolUntil = 0;
            }
        }
    }

    /** 该地址当前是否处于冷却中 */
    public static boolean isCooling(String url) {
        Entry e = STATES.get(url);
        if (e == null) return false;
        synchronized (e) {
            return e.coolUntil > System.currentTimeMillis();
        }
    }

    /** 该地址的连续失败次数 */
    public static int failCount(String url) {
        Entry e = STATES.get(url);
        if (e == null) return 0;
        synchronized (e) {
            return e.fails;
        }
    }

    /**
     * 取地址的函数接口。
     * 刻意不用 java.util.function.Function —— 那需要 API 24，而本项目 minSdk 21。
     */
    public interface UrlOf<T> {
        String url(T item);
    }

    /**
     * 生成有序的候选地址列表：
     *  - 轮转起点随机推进，把请求分散到不同地址；
     *  - 冷却中的地址排到后面（不是直接剔除 —— 万一全部都在冷却，仍要能试）；
     *  - 可用地址在前，调用方"依次尝试"即可最快命中。
     */
    public static <T> List<T> order(List<T> items, UrlOf<T> urlOf) {
        if (items == null || items.isEmpty()) return new ArrayList<T>();
        if (!enabled || items.size() <= 1) return new ArrayList<T>(items);

        int start = ROTATE.getAndIncrement();
        if (start < 0) start = -start;
        start = start % items.size();

        List<T> hot = new ArrayList<T>();
        List<T> cold = new ArrayList<T>();
        for (int i = 0; i < items.size(); i++) {
            T it = items.get((start + i) % items.size());
            String u = urlOf.url(it);
            if (isCooling(u)) cold.add(it);
            else hot.add(it);
        }
        // 全部冷却时仍然按顺序尝试（可能已恢复）
        if (hot.isEmpty()) return new ArrayList<T>(cold);
        hot.addAll(cold);
        return hot;
    }

    /** 清理所有冷却状态（设置页可手动触发"重置封禁冷却"） */
    public static void resetAll() {
        STATES.clear();
    }

    /** 当前处于冷却中的地址数量（用于展示） */
    public static int coolingCount() {
        int n = 0;
        long now = System.currentTimeMillis();
        for (Entry e : STATES.values()) {
            synchronized (e) {
                if (e.coolUntil > now) n++;
            }
        }
        return n;
    }
}
