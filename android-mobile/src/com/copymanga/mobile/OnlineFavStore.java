package com.copymanga.mobile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 【v1.8】在线收藏缓存 + 合并去重。
 * - 按账号隔离：Prefs.raw(ctx, "online_favs:{account}")
 * - pathWord 主键；服务端元数据优先、本地"已下载"状态独立保留
 * - 未登录 / 登出：load() 返回空，merge() 走纯本地分支
 */
public class OnlineFavStore {

    public static final String SRC_LOCAL = "local";
    public static final String SRC_ONLINE = "online";
    public static final String SRC_BOTH = "both";      // 角标"已同步"
    public static final String SYNCED = "synced";
    public static final String PENDING_ADD = "pending_add";
    public static final String PENDING_DEL = "pending_del";

    /** 在线收藏缓存项 */
    public static final class OnlineFav {
        public String pathWord = "";
        public String uuid = "";
        public String name = "";
        public String cover = "";
        public String author = "";
        public String status = "";
        public String brief = "";
        public String updatedAt = "";
        public long addedAt = 0;
        public String syncState = SYNCED;
        /** 【v2.3+】嵌套 comic.last_chapter_name = 漫画最新章节 */
        public String latestChapterName = "";
    }

    /** 书架展示项：本地收藏 + 来源角标 + 已下载状态（继承 Comic 以复用详情页跳转） */
    public static final class FavItem extends Api.Comic {
        public String source = SRC_LOCAL;   // local / online / both
        public boolean downloaded = false;
        public long addedAt = 0;
        public String uuid = "";
        public String updatedAt = "";
        public String syncState = SYNCED;
        /** 【v2.3+】在线来源漫画最新章节；本地来源留空 */
        public String latestChapterName = "";
    }

    // ---------------------------------------------------------------- 缓存读写

    public static void save(android.content.Context c, String account, List<OnlineFav> items) {
        JSONObject root = new JSONObject();
        try {
            root.put("account", account == null ? "" : account);
            root.put("fetchedAt", System.currentTimeMillis());
            JSONArray arr = new JSONArray();
            if (items != null) {
                for (OnlineFav f : items) arr.put(toJson(f));
            }
            root.put("items", arr);
        } catch (Exception ignored) {
        }
        Prefs.putRaw(c, Prefs.onlineFavsKey(account), root.toString());
    }

    public static List<OnlineFav> load(android.content.Context c, String account) {
        List<OnlineFav> out = new ArrayList<>();
        try {
            JSONObject root = new JSONObject(Prefs.raw(c, Prefs.onlineFavsKey(account), "{}"));
            JSONArray arr = root.optJSONArray("items");
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                OnlineFav f = fromJson(o);
                if (!f.pathWord.isEmpty()) out.add(f);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** 登出/401：只清账号态缓存，绝不动 local_favs / read_history */
    public static void clear(android.content.Context c, String account) {
        Prefs.putRaw(c, Prefs.onlineFavsKey(account), "{\"items\":[]}");
    }

    /** 查某本书的缓存项（主要取 uuid），无则 null */
    public static OnlineFav find(android.content.Context c, String account, String pathWord) {
        for (OnlineFav f : load(c, account)) if (f.pathWord.equals(pathWord)) return f;
        return null;
    }

    /** 【v1.8】从在线缓存移除某本书（取消收藏时先本地移除，服务端异步同步） */
    public static void removeOnline(android.content.Context c, String account, String pathWord) {
        List<OnlineFav> items = load(c, account);
        List<OnlineFav> keep = new ArrayList<OnlineFav>();
        for (OnlineFav f : items) if (!f.pathWord.equals(pathWord)) keep.add(f);
        save(c, account, keep);
    }

    /** 写入/更新 uuid，供增删接口复用，避免重复 comic2 请求 */
    public static void cacheUuid(android.content.Context c, String account,
                                 String pathWord, String uuid) {
        List<OnlineFav> items = load(c, account);
        OnlineFav hit = null;
        for (OnlineFav f : items) if (f.pathWord.equals(pathWord)) { hit = f; break; }
        if (hit == null) {
            hit = new OnlineFav();
            hit.pathWord = pathWord;
            hit.addedAt = System.currentTimeMillis();
            items.add(0, hit);
        }
        hit.uuid = uuid == null ? "" : uuid;
        save(c, account, items);
    }

    /** 标记同步状态：新增失败 pending_add / 删除失败 pending_del / 成功 synced */
    public static void markPending(android.content.Context c, String account,
                                   String pathWord, String state) {
        List<OnlineFav> items = load(c, account);
        OnlineFav hit = null;
        for (OnlineFav f : items) if (f.pathWord.equals(pathWord)) { hit = f; break; }
        if (hit == null) {
            hit = new OnlineFav();
            hit.pathWord = pathWord;
            hit.addedAt = System.currentTimeMillis();
            items.add(0, hit);
        }
        hit.syncState = state == null ? SYNCED : state;
        save(c, account, items);
    }

    // ---------------------------------------------------------------- 合并去重

    /**
     * 展示集合 = 在线收藏 ∪ 本地收藏，按 pathWord 去重。
     * 未登录直接返回纯本地（零网络、行为与旧版本一致）。
     */
    public static List<FavItem> merge(android.content.Context c,
                                      List<Api.Comic> localFavs,
                                      List<OnlineFav> onlineFavs,
                                      boolean loggedIn) {
        List<FavItem> out = new ArrayList<>();
        if (localFavs == null) localFavs = new ArrayList<Api.Comic>();
        if (!loggedIn) {
            for (Api.Comic l : localFavs) out.add(fromLocal(c, l));
            return out;
        }
        if (onlineFavs == null) onlineFavs = new ArrayList<OnlineFav>();

        Map<String, FavItem> map = new LinkedHashMap<String, FavItem>();
        for (OnlineFav o : onlineFavs) {
            FavItem it = fromOnline(o);
            map.put(o.pathWord, it);
        }
        for (Api.Comic l : localFavs) {
            if (l == null || l.pathWord == null) continue;
            FavItem exist = map.get(l.pathWord);
            if (exist != null) {
                // 同书双源：元数据服务端优先（上面已用服务端数据构造），本地"已下载"独立保留
                exist.source = SRC_BOTH;
                exist.downloaded = isDownloaded(c, l);
                exist.uuid = (exist.uuid == null || exist.uuid.isEmpty()) ? l.uuid : exist.uuid;
                exist.addedAt = l.addedAt;
            } else {
                map.put(l.pathWord, fromLocal(c, l));
            }
        }
        out.addAll(map.values());
        // 排序：最近操作时间倒序；两端都无时间时本地项排前并保持插入顺序
        Collections.sort(out, new Comparator<FavItem>() {
            public int compare(FavItem a, FavItem b) {
                long ta = timeKey(a), tb = timeKey(b);
                if (ta != tb) return ta > tb ? -1 : 1;
                boolean la = SRC_LOCAL.equals(a.source), lb = SRC_LOCAL.equals(b.source);
                if (la != lb) return la ? -1 : 1;
                return 0;
            }
        });
        return out;
    }

    private static long timeKey(FavItem f) {
        if (f.updatedAt != null && !f.updatedAt.isEmpty()) {
            try {
                String s = f.updatedAt.replace("Z", "").replace("+08:00", "");
                java.text.SimpleDateFormat fmt =
                        new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US);
                return fmt.parse(s).getTime();
            } catch (Exception ignored) {
            }
        }
        return f.addedAt;
    }

    private static FavItem fromLocal(android.content.Context c, Api.Comic l) {
        FavItem it = new FavItem();
        it.name = l.name;
        it.pathWord = l.pathWord;
        it.cover = l.cover;
        it.author = l.author;
        it.status = l.status;
        it.brief = l.brief;
        it.uuid = l.uuid;
        it.addedAt = l.addedAt;
        it.source = SRC_LOCAL;
        it.downloaded = isDownloaded(c, l);
        return it;
    }

    private static FavItem fromOnline(OnlineFav o) {
        FavItem it = new FavItem();
        it.name = o.name;
        it.pathWord = o.pathWord;
        it.cover = o.cover;
        it.author = o.author;
        it.status = o.status;
        it.brief = o.brief;
        it.uuid = o.uuid;
        it.updatedAt = o.updatedAt;
        it.addedAt = o.addedAt;
        it.syncState = o.syncState;
        it.latestChapterName = o.latestChapterName;
        it.source = SRC_ONLINE;
        return it;
    }

    /** 本地"已下载"状态：按 pathWord 或漫画名查下载目录，独立保留不被在线覆盖 */
    private static boolean isDownloaded(android.content.Context c, Api.Comic l) {
        if (l == null) return false;
        File root = Downloader.rootDir(c);
        return hasImages(new File(root, Downloader.safe(l.pathWord == null ? "" : l.pathWord)))
                || hasImages(new File(root, Downloader.safe(l.name == null ? "" : l.name)));
    }

    private static boolean hasImages(File dir) {
        if (dir == null || !dir.isDirectory()) return false;
        File[] chs = dir.listFiles();
        if (chs == null) return false;
        for (File ch : chs) {
            if (!ch.isDirectory()) continue;
            File[] imgs = ch.listFiles();
            if (imgs == null) continue;
            for (File f : imgs) {
                if (!f.isFile()) continue;
                String n = f.getName().toLowerCase();
                if (n.endsWith(".jpg") || n.endsWith(".jpeg")
                        || n.endsWith(".png") || n.endsWith(".webp")) return true;
            }
        }
        return false;
    }

    // ---------------------------------------------------------------- JSON

    private static JSONObject toJson(OnlineFav f) {
        JSONObject o = new JSONObject();
        try {
            o.put("pathWord", f.pathWord);
            o.put("uuid", f.uuid);
            o.put("name", f.name);
            o.put("cover", f.cover);
            o.put("author", f.author);
            o.put("status", f.status);
            o.put("brief", f.brief);
            o.put("updatedAt", f.updatedAt);
            o.put("addedAt", f.addedAt);
            o.put("syncState", f.syncState);
            o.put("latestChapterName", f.latestChapterName);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static OnlineFav fromJson(JSONObject o) {
        OnlineFav f = new OnlineFav();
        f.pathWord = o.optString("pathWord", "");
        f.uuid = o.optString("uuid", "");
        f.name = o.optString("name", "");
        f.cover = o.optString("cover", "");
        f.author = o.optString("author", "");
        f.status = o.optString("status", "");
        f.brief = o.optString("brief", "");
        f.updatedAt = o.optString("updatedAt", "");
        f.addedAt = o.optLong("addedAt", 0);
        f.syncState = o.optString("syncState", SYNCED);
        f.latestChapterName = o.optString("latestChapterName", "");
        return f;
    }

    /** 角标文案 */
    public static String badge(String source) {
        if (SRC_BOTH.equals(source)) return "已同步";
        if (SRC_ONLINE.equals(source)) return "云端";
        return "仅本地";
    }
}
