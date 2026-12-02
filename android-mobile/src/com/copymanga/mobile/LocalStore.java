package com.copymanga.mobile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** 本地收藏 / 阅读记录（纯本地，不需要登录，与桌面端 json 结构保持一致） */
public class LocalStore {

    // ---------------- 收藏 ----------------

    public static List<Api.Comic> favs(android.content.Context c) {
        List<Api.Comic> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(Prefs.raw(c, "local_favs", "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                out.add(toComic(o));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    public static boolean isFav(android.content.Context c, String pathWord) {
        if (pathWord == null || pathWord.isEmpty()) return false;
        for (Api.Comic x : favs(c)) if (pathWord.equals(x.pathWord)) return true;
        return false;
    }

    /** 收藏/取消收藏，返回操作后是否已收藏 */
    public static boolean toggleFav(android.content.Context c, Api.Comic cm) {
        if (cm == null) return false;
        List<Api.Comic> list = favs(c);
        boolean removed = false;
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).pathWord.equals(cm.pathWord)) {
                list.remove(i);
                removed = true;
                break;
            }
        }
        if (!removed) list.add(0, cm);
        JSONArray arr = new JSONArray();
        for (Api.Comic x : list) arr.put(fromComic(x));
        Prefs.putRaw(c, "local_favs", arr.toString());
        return !removed;
    }

    public static void removeFav(android.content.Context c, String pathWord) {
        List<Api.Comic> list = favs(c);
        JSONArray arr = new JSONArray();
        for (Api.Comic x : list) if (!x.pathWord.equals(pathWord)) arr.put(fromComic(x));
        Prefs.putRaw(c, "local_favs", arr.toString());
    }

    /** 【v1.8】取回某本本地收藏对象（用于取消收藏失败时回滚） */
    public static Api.Comic findFav(android.content.Context c, String pathWord) {
        for (Api.Comic x : favs(c)) if (x.pathWord.equals(pathWord)) return x;
        return null;
    }

    // ---------------- 阅读记录 ----------------

    public static class Hist {
        public String comic = "";
        public String pathWord = "";
        public String cover = "";
        public String chapter = "";
        public int page = 0;
        public int total = 0;
        public String time = "";
        /** 【v1.8】online | local，老数据缺省 local */
        public String source = "local";
    }

    /** 老数据缺省按 local 处理，保证升级可读 */
    private static String normSource(String s) {
        return "online".equals(s) ? "online" : "local";
    }

    public static List<Hist> history(android.content.Context c) {
        List<Hist> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(Prefs.raw(c, "read_history", "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                Hist h = new Hist();
                h.comic = o.optString("comic", "");
                h.pathWord = o.optString("pathWord", "");
                h.cover = o.optString("cover", "");
                h.chapter = o.optString("chapter", "");
                h.page = o.optInt("page", 0);
                h.total = o.optInt("total", 0);
                h.time = o.optString("time", "");
                h.source = normSource(o.optString("source", "local"));
                if (!h.comic.isEmpty()) out.add(h);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** 记录/更新一条阅读记录（兼容旧调用，source=local）。 */
    public static void recordHistory(android.content.Context c, String comic, String pathWord,
                                     String cover, String chapter, int page, int total) {
        recordHistory(c, comic, pathWord, cover, chapter, page, total, "local");
    }

    /** 【v1.8】每本漫画 + 每个来源各保留一条（最多 2 条/书），换章只更新不新增。 */
    public static void recordHistory(android.content.Context c, String comic, String pathWord,
                                     String cover, String chapter, int page, int total,
                                     String source) {
        if (comic == null || comic.isEmpty() || chapter == null || chapter.isEmpty()) return;
        String src = normSource(source);
        List<Hist> list = history(c);
        for (int i = 0; i < list.size(); i++) {
            Hist h = list.get(i);
            if (h.comic.equals(comic) && src.equals(h.source)) {
                list.remove(i);
                break;
            }
        }
        if (cover == null || cover.isEmpty()) {
            cover = localCover(c, comic);
        }
        Hist h = new Hist();
        h.comic = comic;
        h.pathWord = pathWord == null ? "" : pathWord;
        h.cover = cover == null ? "" : cover;
        h.chapter = chapter;
        h.page = page;
        h.total = total;
        h.time = new java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA)
                .format(new java.util.Date());
        h.source = src;
        list.add(0, h);
        writeHistory(c, list);
    }

    /** 删除记录（兼容旧调用：删除该漫画的所有来源记录） */
    public static void removeHistory(android.content.Context c, String comic, String chapter) {
        removeHistory(c, comic, chapter, null);
    }

    /** 【v1.8】source 非空时只删除该来源的一条 */
    public static void removeHistory(android.content.Context c, String comic, String chapter,
                                     String source) {
        List<Hist> srcList = history(c);
        List<Hist> out = new ArrayList<>();
        for (Hist x : srcList) {
            if (!x.comic.equals(comic)) { out.add(x); continue; }
            if (source != null && !normSource(source).equals(x.source)) out.add(x);
        }
        writeHistory(c, out);
    }

    public static void clearHistory(android.content.Context c) {
        Prefs.putRaw(c, "read_history", "[]");
    }

    private static void writeHistory(android.content.Context c, List<Hist> list) {
        JSONArray arr = new JSONArray();
        for (int i = 0; i < list.size() && i < 200; i++) {
            Hist x = list.get(i);
            JSONObject o = new JSONObject();
            try {
                o.put("comic", x.comic);
                o.put("pathWord", x.pathWord);
                o.put("cover", x.cover);
                o.put("chapter", x.chapter);
                o.put("page", x.page);
                o.put("total", x.total);
                o.put("time", x.time);
                o.put("source", x.source);
            } catch (Exception ignored) {
            }
            arr.put(o);
        }
        Prefs.putRaw(c, "read_history", arr.toString());
    }

    /** 本地漫画封面兜底：取下载目录中该漫画的第一章第一张图 */
    public static String localCover(android.content.Context c, String comic) {
        try {
            File root = Downloader.rootDir(c);
            File dir = new File(root, Downloader.safe(comic));
            File[] chs = dir.listFiles();
            if (chs == null) return "";
            // 【v1.9】章节自然排序
            NaturalSort.sort(chs);
            for (File ch : chs) {
                if (!ch.isDirectory()) continue;
                File[] imgs = ch.listFiles();
                if (imgs == null) continue;
                // 【v1.9】页面自然排序
                NaturalSort.sort(imgs);
                for (File f : imgs) {
                    String lf = f.getName().toLowerCase();
                    if (lf.endsWith(".jpg") || lf.endsWith(".jpeg") || lf.endsWith(".png")
                            || lf.endsWith(".webp")) {
                        return "file:" + f.getAbsolutePath();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    // ---------------- 序列化 ----------------

    private static JSONObject fromComic(Api.Comic x) {
        JSONObject o = new JSONObject();
        try {
            o.put("name", x.name);
            o.put("pathWord", x.pathWord);
            o.put("cover", x.cover);
            o.put("author", x.author);
            o.put("status", x.status);
            o.put("brief", x.brief);
            // 可选字段，老数据缺省 0 / ""
            if (x.addedAt > 0) o.put("addedAt", x.addedAt);
            if (x.uuid != null && !x.uuid.isEmpty()) o.put("uuid", x.uuid);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static Api.Comic toComic(JSONObject o) {
        Api.Comic x = new Api.Comic();
        x.name = o.optString("name", "");
        x.pathWord = o.optString("pathWord", "");
        x.cover = o.optString("cover", "");
        x.author = o.optString("author", "");
        x.status = o.optString("status", "");
        x.brief = o.optString("brief", "");
        x.addedAt = o.optLong("addedAt", 0);
        x.uuid = o.optString("uuid", "");
        return x;
    }
}
