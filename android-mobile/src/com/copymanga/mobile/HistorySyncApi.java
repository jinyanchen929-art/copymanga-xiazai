package com.copymanga.mobile;

import org.json.JSONArray;
import org.json.JSONObject;

import android.os.Handler;
import android.os.Looper;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 【v2.3】账号云端阅读记录同步编排层（对称 SyncApi）。
 * - 所有网络操作在工作线程，回调统一切主线程
 * - 未登录零网络请求；分页上限 MAX_PAGES=5（150 条），按 pathWord 去重
 * - 成功写按账号隔离缓存；401 清当前账号缓存并提示重登；其它失败保留上次成功缓存
 * - AtomicBoolean 防重入 + 30s 刷新节流，避免风控与重试风暴
 */
public class HistorySyncApi {

    public interface Callback<T> {
        void onSuccess(T result);
        void onFailure(String err);
    }

    public static final int MAX_PAGES = 5;          // 30 × 5 = 150 条上限，避免风控
    private static final long MIN_INTERVAL_MS = 30000L;
    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);
    private static volatile long lastFetchAt = 0L;

    private final android.content.Context ctx;
    private final Api api;
    private final String account;
    private final Handler ui = new Handler(Looper.getMainLooper());

    public HistorySyncApi(android.content.Context c) {
        this.ctx = c.getApplicationContext();
        this.api = Prefs.getApi(this.ctx);
        this.account = Prefs.userName(this.ctx);
    }

    /** 拉取账号云端阅读记录并写缓存（默认 30s 节流，供 onResume / 进入页面静默刷新）。 */
    public void fetchBrowseComics(final Callback<List<ReadHistoryStore.OnlineReadItem>> cb) {
        fetchBrowseComics(cb, false);
    }

    /**
     * 拉取账号云端阅读记录。
     * @param force true=绕过 30s 节流（手动刷新 / 登录成功），false=节流
     */
    public void fetchBrowseComics(final Callback<List<ReadHistoryStore.OnlineReadItem>> cb,
                                  final boolean force) {
        if (!Prefs.loggedIn(ctx)) {
            postSuccess(cb, new ArrayList<ReadHistoryStore.OnlineReadItem>());
            return;
        }
        if (!RUNNING.compareAndSet(false, true)) return;  // 防重入：已有拉取在飞
        long now = System.currentTimeMillis();
        if (!force && now - lastFetchAt < MIN_INTERVAL_MS) {
            RUNNING.set(false);
            postSuccess(cb, ReadHistoryStore.load(ctx, account));
            return;
        }
        new Thread(new Runnable() {
            public void run() {
                try {
                    List<ReadHistoryStore.OnlineReadItem> all =
                            new ArrayList<ReadHistoryStore.OnlineReadItem>();
                    int offset = 0;
                    int total = 0;
                    for (int page = 0; page < MAX_PAGES; page++) {
                        JSONObject r = api.browseComics(offset);
                        JSONObject res = r.optJSONObject("results");
                        if (res != null) r = res;
                        if (page == 0) total = r.optInt("total", 0);
                        JSONArray list = r.optJSONArray("list");
                        if (list == null || list.length() == 0) break;
                        for (int i = 0; i < list.length(); i++) {
                            ReadHistoryStore.OnlineReadItem it = parseItem(list.optJSONObject(i));
                            if (it != null && !it.pathWord.isEmpty()) all.add(it);
                        }
                        offset += list.length();
                        if (offset >= total) break;
                    }
                    all = ReadHistoryStore.dedup(all);
                    ReadHistoryStore.save(ctx, account, all);
                    lastFetchAt = System.currentTimeMillis();
                    postSuccess(cb, all);
                } catch (Exception e) {
                    String msg = errMsg(e);
                    if (isAuthError(msg)) {
                        ReadHistoryStore.clear(ctx, account);
                        postFailure(cb, "登录已失效，请重新登录");
                    } else {
                        // 其它失败：不写缓存，UI 保留 ReadHistoryStore.load 上次成功结果
                        postFailure(cb, msg);
                    }
                } finally {
                    RUNNING.set(false);
                }
            }
        }, "sync-readhistory-fetch").start();
    }

    // ---------------------------------------------------------------- 内部

    private static String errMsg(Exception e) {
        String m = e.getMessage();
        return (m == null || m.isEmpty()) ? "同步失败" : m;
    }

    private static boolean isAuthError(String msg) {
        return msg.contains("401") || msg.contains("登录失效")
                || msg.contains("登录已失效") || msg.contains("Login expired");
    }

    /** 容错解析：顶层 id/last_chapter_* + 嵌套 comic{}，任一缺失均降级为空串 */
    private static ReadHistoryStore.OnlineReadItem parseItem(JSONObject o) {
        if (o == null) return null;
        JSONObject comicObj = o.optJSONObject("comic");
        JSONObject c = comicObj == null ? o : comicObj;
        ReadHistoryStore.OnlineReadItem it = new ReadHistoryStore.OnlineReadItem();
        it.id = o.optString("id", "");
        it.lastChapterId = o.optString("last_chapter_id", "");
        if (it.lastChapterId.isEmpty()) it.lastChapterId = o.optString("lastChapterId", "");
        it.lastChapterName = o.optString("last_chapter_name", "");
        if (it.lastChapterName.isEmpty()) it.lastChapterName = o.optString("lastChapterName", "");
        it.pathWord = c.optString("path_word", "");
        if (it.pathWord.isEmpty()) it.pathWord = c.optString("pathWord", "");
        it.uuid = c.optString("uuid", "");
        it.name = c.optString("name", "");
        it.cover = c.optString("cover", "");
        it.status = c.optString("status", "");
        // author: 数组取首项 name，字符串直取
        JSONArray au = c.optJSONArray("author");
        if (au != null && au.length() > 0) {
            JSONObject a = au.optJSONObject(0);
            if (a != null) it.author = a.optString("name", "");
        }
        if (it.author.isEmpty()) {
            String s = c.optString("author", "");
            if (!s.isEmpty() && !s.startsWith("[")) it.author = s;
        }
        // comic 嵌套缺失时，尝试从 comic 对象补取顶层字段
        if (it.id.isEmpty()) it.id = c.optString("id", "");
        if (it.lastChapterId.isEmpty()) it.lastChapterId = c.optString("last_chapter_id", "");
        if (it.lastChapterName.isEmpty()) it.lastChapterName = c.optString("last_chapter_name", "");
        // 最新章节仅从嵌套 comic 对象解析，禁止顶层兜底（顶层 last_chapter_name 是"最近阅读"）
        if (comicObj != null) {
            it.comicLastChapterName = comicObj.optString("last_chapter_name", "");
        }
        return it;
    }

    // ---------------------------------------------------------------- 主线程回调

    private <T> void postSuccess(final Callback<T> cb, final T value) {
        if (cb == null) return;
        ui.post(new Runnable() {
            public void run() {
                cb.onSuccess(value);
            }
        });
    }

    private <T> void postFailure(final Callback<T> cb, final String err) {
        if (cb == null) return;
        ui.post(new Runnable() {
            public void run() {
                cb.onFailure(err);
            }
        });
    }
}
