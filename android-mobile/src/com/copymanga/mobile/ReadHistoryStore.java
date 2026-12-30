package com.copymanga.mobile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 【v2.3】账号云端阅读记录缓存（对称 OnlineFavStore）。
 * - 按账号隔离：Prefs.raw(ctx, "online_read_history:{account}")
 * - pathWord 去重主键；clear() 只清当前账号云端缓存，绝不动 read_history / local_favs
 * - 对应 GET /api/v3/member/browse/comics 的 results.list[]：
 *   顶层 id / last_chapter_id / last_chapter_name，嵌套 comic{...}
 */
public class ReadHistoryStore {

    /** 一条云端阅读记录 */
    public static final class OnlineReadItem {
        public String id = "";
        public String pathWord = "";
        public String uuid = "";
        public String name = "";
        public String cover = "";
        public String author = "";
        public String status = "";
        public String lastChapterId = "";
        public String lastChapterName = "";
        /** 【v2.3+】嵌套 comic.last_chapter_name = 漫画最新章节，与顶层 lastChapterName 语义严格分离 */
        public String comicLastChapterName = "";
    }

    // ---------------------------------------------------------------- 缓存读写

    public static void save(android.content.Context c, String account,
                            List<OnlineReadItem> items) {
        JSONObject root = new JSONObject();
        try {
            root.put("account", account == null ? "" : account);
            root.put("fetchedAt", System.currentTimeMillis());
            JSONArray arr = new JSONArray();
            if (items != null) {
                for (OnlineReadItem it : items) {
                    if (it != null && it.pathWord != null && !it.pathWord.isEmpty()) {
                        arr.put(toJson(it));
                    }
                }
            }
            root.put("items", arr);
        } catch (Exception ignored) {
        }
        Prefs.putRaw(c, Prefs.onlineReadHistoryKey(account), root.toString());
    }

    public static List<OnlineReadItem> load(android.content.Context c, String account) {
        List<OnlineReadItem> out = new ArrayList<OnlineReadItem>();
        try {
            JSONObject root = new JSONObject(
                    Prefs.raw(c, Prefs.onlineReadHistoryKey(account), "{}"));
            JSONArray arr = root.optJSONArray("items");
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                OnlineReadItem it = fromJson(o);
                if (!it.pathWord.isEmpty()) out.add(it);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** 登出/401：只清当前账号云端阅读记录缓存，绝不动 read_history 本地记录 */
    public static void clear(android.content.Context c, String account) {
        JSONObject root = new JSONObject();
        try {
            root.put("account", account == null ? "" : account);
            root.put("fetchedAt", 0);
            root.put("items", new JSONArray());
        } catch (Exception ignored) {
        }
        Prefs.putRaw(c, Prefs.onlineReadHistoryKey(account), root.toString());
    }

    /** 查某本漫画的云端阅读记录，无则 null */
    public static OnlineReadItem find(android.content.Context c, String account,
                                      String pathWord) {
        if (pathWord == null || pathWord.isEmpty()) return null;
        for (OnlineReadItem it : load(c, account)) {
            if (pathWord.equals(it.pathWord)) return it;
        }
        return null;
    }

    /** 按 pathWord 去重（保留首次出现，即最近阅读靠前，与分页顺序一致） */
    public static List<OnlineReadItem> dedup(List<OnlineReadItem> items) {
        List<OnlineReadItem> out = new ArrayList<OnlineReadItem>();
        if (items == null) return out;
        Set<String> seen = new HashSet<String>();
        for (OnlineReadItem it : items) {
            if (it == null || it.pathWord == null || it.pathWord.isEmpty()) continue;
            if (seen.add(it.pathWord)) out.add(it);
        }
        return out;
    }

    // ---------------------------------------------------------------- JSON

    private static JSONObject toJson(OnlineReadItem it) {
        JSONObject o = new JSONObject();
        try {
            o.put("id", it.id);
            o.put("pathWord", it.pathWord);
            o.put("uuid", it.uuid);
            o.put("name", it.name);
            o.put("cover", it.cover);
            o.put("author", it.author);
            o.put("status", it.status);
            o.put("lastChapterId", it.lastChapterId);
            o.put("lastChapterName", it.lastChapterName);
            o.put("comicLastChapterName", it.comicLastChapterName);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static OnlineReadItem fromJson(JSONObject o) {
        OnlineReadItem it = new OnlineReadItem();
        it.id = o.optString("id", "");
        it.pathWord = o.optString("pathWord", "");
        it.uuid = o.optString("uuid", "");
        it.name = o.optString("name", "");
        it.cover = o.optString("cover", "");
        it.author = o.optString("author", "");
        it.status = o.optString("status", "");
        it.lastChapterId = o.optString("lastChapterId", "");
        it.lastChapterName = o.optString("lastChapterName", "");
        it.comicLastChapterName = o.optString("comicLastChapterName", "");
        return it;
    }
}
