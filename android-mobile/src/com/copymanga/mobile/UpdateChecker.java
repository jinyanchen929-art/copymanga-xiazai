package com.copymanga.mobile;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 【v2.0】章节更新检测。
 *
 * 职责：
 *  1. 建立「本地漫画名 → pathWord」映射（来源：阅读历史 / 在线收藏缓存）
 *  2. 对每个有 pathWord 的本地漫画，拉取服务端章节列表，与本地已下载章节对比
 *  3. 得出「未下载章节数 / 最新章节名」，缓存结果供书架显示角标
 *
 * 设计要点：
 *  - 纯 Java + 现有 Api，不引入新依赖；检测在后台线程执行，不阻塞 UI。
 *  - 章节名归一化：服务端可能用简体「话」，本地目录用繁体「話」，统一比较。
 *  - 结果缓存到 Prefs，书架读取无需重复请求；用户主动刷新时才重新检测。
 */
public class UpdateChecker {

    /** 单本漫画的更新检测结果 */
    public static final class Result {
        public String comic = "";        // 本地目录名（漫画名）
        public String pathWord = "";
        public int localCount = 0;       // 本地已下载章节数
        public int remoteCount = 0;      // 服务端章节总数
        public int pending = 0;          // 未下载章节数 = remote - local
        public String latestChapter = ""; // 服务端最新章节名
        public boolean hasUpdate() { return pending > 0; }
    }

    private static final String CACHE_KEY = "update_check_v20";

    /** 同步检测一本漫画（调用方需在后台线程） */
    public static Result checkOne(Context c, String comicName, String pathWord,
                                  Set<String> localChapters) {
        Result r = new Result();
        r.comic = comicName;
        r.pathWord = pathWord;
        r.localCount = localChapters == null ? 0 : localChapters.size();
        if (pathWord == null || pathWord.isEmpty()) return r;
        try {
            Api api = Prefs.getApi(c);
            List<Api.Chapter> remote = api.chaptersFast(pathWord);
            if (remote == null || remote.isEmpty()) return r;
            r.remoteCount = remote.size();
            r.latestChapter = remote.get(remote.size() - 1).name;
            Set<String> normLocal = new HashSet<String>();
            if (localChapters != null) {
                for (String s : localChapters) normLocal.add(normalize(s));
            }
            int pend = 0;
            for (Api.Chapter ch : remote) {
                if (ch == null || ch.name == null) { pend++; continue; }
                if (!normLocal.contains(normalize(ch.name))) pend++;
            }
            r.pending = pend;
        } catch (Exception ignored) {
        }
        return r;
    }

    /**
     * 建立「漫画名 → pathWord」映射。
     * 来源优先级：阅读历史（含在线记录）> 在线收藏缓存 > 下载队列持久化。
     */
    public static Map<String, String> buildNamePathMap(Context c) {
        Map<String, String> map = new HashMap<String, String>();
        // 1) 阅读历史（LocalStore.Hist 有 comic + pathWord）
        try {
            for (LocalStore.Hist h : LocalStore.history(c)) {
                if (h.comic != null && h.pathWord != null && !h.pathWord.isEmpty()
                        && !map.containsKey(h.comic)) {
                    map.put(h.comic, h.pathWord);
                }
            }
        } catch (Exception ignored) {
        }
        // 2) 在线收藏缓存（按账号）
        try {
            String acct = Prefs.userName(c);
            if (!acct.isEmpty()) {
                for (OnlineFavStore.OnlineFav f : OnlineFavStore.load(c, acct)) {
                    if (f != null && f.name != null && f.pathWord != null
                            && !f.pathWord.isEmpty() && !map.containsKey(f.name)) {
                        map.put(f.name, f.pathWord);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return map;
    }

    /** 章节名归一化：繁简「话/話」、空白、全角数字统一，便于本地/服务端对比 */
    public static String normalize(String name) {
        if (name == null) return "";
        String s = name.trim()
                .replace('話', '话')
                .replace('巻', '卷')
                .replace('　', ' ')   // 全角空格
                .replaceAll("\\s+", "");
        // 全角数字 → 半角
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch >= 0xFF10 && ch <= 0xFF19) sb.append((char) (ch - 0xFF10 + '0'));
            else sb.append(ch);
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- 结果缓存

    /** 缓存检测结果（JSON：comic → {pathWord,pending,remoteCount,latestChapter}） */
    public static void saveResults(Context c, List<Result> results) {
        try {
            JSONObject root = new JSONObject();
            if (results != null) {
                for (Result r : results) {
                    if (r == null || r.comic == null) continue;
                    JSONObject o = new JSONObject();
                    o.put("pathWord", r.pathWord == null ? "" : r.pathWord);
                    o.put("pending", r.pending);
                    o.put("remoteCount", r.remoteCount);
                    o.put("latestChapter", r.latestChapter == null ? "" : r.latestChapter);
                    root.put(r.comic, o);
                }
            }
            root.put("_ts", System.currentTimeMillis());
            Prefs.putRaw(c, CACHE_KEY, root.toString());
        } catch (Exception ignored) {
        }
    }

    /** 读取某本漫画的缓存检测结果，无则 null */
    public static Result loadResult(Context c, String comicName) {
        try {
            String raw = Prefs.raw(c, CACHE_KEY, "");
            if (raw == null || raw.isEmpty()) return null;
            JSONObject root = new JSONObject(raw);
            JSONObject o = root.optJSONObject(comicName);
            if (o == null) return null;
            Result r = new Result();
            r.comic = comicName;
            r.pathWord = o.optString("pathWord", "");
            r.pending = o.optInt("pending", 0);
            r.remoteCount = o.optInt("remoteCount", 0);
            r.latestChapter = o.optString("latestChapter", "");
            r.localCount = Math.max(0, r.remoteCount - r.pending);
            return r;
        } catch (Exception ignored) {
            return null;
        }
    }

    /** 缓存时间（毫秒），用于判断是否需要重新检测 */
    public static long cacheTime(Context c) {
        try {
            String raw = Prefs.raw(c, CACHE_KEY, "");
            if (raw == null || raw.isEmpty()) return 0;
            return new JSONObject(raw).optLong("_ts", 0);
        } catch (Exception ignored) {
            return 0;
        }
    }
}
