package com.copymanga.mobile;

import org.json.JSONArray;
import org.json.JSONObject;

import android.os.Handler;
import android.os.Looper;

import java.util.ArrayList;
import java.util.List;

/**
 * 【v1.8】账号收藏同步编排层。
 * - 所有网络操作在工作线程，回调统一切主线程
 * - 未登录零网络请求，行为与旧版本一致
 * - 401 清账号态在线缓存并提示重登；其它失败保留上次成功缓存（降级为本地收藏）
 */
public class SyncApi {

    public interface Callback<T> {
        void onSuccess(T result);
        void onFailure(String err);
    }

    private final android.content.Context ctx;
    private final Api api;
    private final String account;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private static final int MAX_PAGES = 5;   // 30 × 5 = 150 条上限，避免风控

    public SyncApi(android.content.Context c) {
        this.ctx = c.getApplicationContext();
        this.api = Prefs.getApi(this.ctx);
        this.account = Prefs.userName(this.ctx);
    }

    /** 登录成功后拉取收藏列表并写缓存。 */
    public void fetchCollectComics(final Callback<List<OnlineFavStore.OnlineFav>> cb) {
        if (!logged()) {
            postSuccess(cb, new ArrayList<OnlineFavStore.OnlineFav>());
            return;
        }
        new Thread(new Runnable() {
            public void run() {
                List<OnlineFavStore.OnlineFav> all =
                        new ArrayList<OnlineFavStore.OnlineFav>();
                try {
                    String ordering = orderingOf(Prefs.favoriteSort(ctx));
                    int offset = 0;
                    int total = 0;
                    for (int page = 0; page < MAX_PAGES; page++) {
                        JSONObject r = api.collectComics(offset, ordering);
                        if (page == 0) total = r.optInt("total", 0);
                        JSONArray list = r.optJSONArray("list");
                        if (list == null || list.length() == 0) break;
                        for (int i = 0; i < list.length(); i++) {
                            OnlineFavStore.OnlineFav f = parseComic(list.optJSONObject(i));
                            if (f != null && !f.pathWord.isEmpty()) all.add(f);
                        }
                        offset += list.length();
                        if (offset >= total) break;
                    }
                    OnlineFavStore.save(ctx, account, all);
                    postSuccess(cb, all);
                } catch (Exception e) {
                    String msg = errMsg(e);
                    if (isAuthError(msg)) OnlineFavStore.clear(ctx, account);
                    postFailure(cb, msg);
                }
            }
        }, "sync-fav-fetch").start();
    }

    /**
     * 收藏 / 取消收藏同步到服务端。
     * 调用方负责"先写本地、即时反馈"；本方法只负责异步同步与结果回调。
     */
    public void collect(final String pathWord, final boolean isCollect,
                        final Callback<Boolean> cb) {
        if (pathWord == null || pathWord.isEmpty()) {
            postFailure(cb, "缺少漫画标识");
            return;
        }
        if (!logged()) {
            postFailure(cb, "未登录");
            return;
        }
        new Thread(new Runnable() {
            public void run() {
                try {
                    String uuid = resolveUuid(pathWord);
                    if (uuid.isEmpty()) throw new Api.ApiError("无法获取漫画 UUID");
                    api.collectComic(uuid, isCollect ? 1 : 0);
                    OnlineFavStore.markPending(ctx, account, pathWord,
                            OnlineFavStore.SYNCED);
                    postSuccess(cb, Boolean.TRUE);
                } catch (Exception e) {
                    String msg = errMsg(e);
                    if (isAuthError(msg)) OnlineFavStore.clear(ctx, account);
                    postFailure(cb, msg);
                }
            }
        }, "sync-fav-collect").start();
    }

    /** 手动重试入口：处理 pending_add / pending_del 项，返回成功条数。 */
    public void retryPending(final Callback<Integer> cb) {
        if (!logged()) {
            postFailure(cb, "未登录");
            return;
        }
        new Thread(new Runnable() {
            public void run() {
                int ok = 0;
                try {
                    List<OnlineFavStore.OnlineFav> items = OnlineFavStore.load(ctx, account);
                    for (OnlineFavStore.OnlineFav f : items) {
                        boolean add = OnlineFavStore.PENDING_ADD.equals(f.syncState);
                        boolean del = OnlineFavStore.PENDING_DEL.equals(f.syncState);
                        if (!add && !del) continue;
                        try {
                            String uuid = f.uuid.isEmpty() ? resolveUuid(f.pathWord) : f.uuid;
                            if (uuid.isEmpty()) continue;
                            api.collectComic(uuid, add ? 1 : 0);
                            OnlineFavStore.markPending(ctx, account, f.pathWord,
                                    OnlineFavStore.SYNCED);
                            ok++;
                        } catch (Exception ignored) {
                        }
                    }
                    postSuccess(cb, ok);
                } catch (Exception e) {
                    postFailure(cb, errMsg(e));
                }
            }
        }, "sync-fav-retry").start();
    }

    // ---------------------------------------------------------------- 内部

    private boolean logged() {
        return Prefs.loggedIn(ctx);
    }

    private String resolveUuid(String pathWord) throws Exception {
        OnlineFavStore.OnlineFav f = OnlineFavStore.find(ctx, account, pathWord);
        if (f != null && !f.uuid.isEmpty()) return f.uuid;
        String uuid = api.comicUuid(pathWord);
        if (!uuid.isEmpty()) OnlineFavStore.cacheUuid(ctx, account, pathWord, uuid);
        return uuid;
    }

    private static String orderingOf(int sort) {
        if (sort == 1) return "-datetime_browse";
        return "-datetime_updated";    // 0=更新时间；2=名称由本地排序处理
    }

    private static String errMsg(Exception e) {
        String m = e.getMessage();
        return (m == null || m.isEmpty()) ? "同步失败" : m;
    }

    private static boolean isAuthError(String msg) {
        return msg.contains("401") || msg.contains("登录失效")
                || msg.contains("登录已失效") || msg.contains("Login expired");
    }

    /** 列表项可能是 {comic:{...}} 包装，也可能是直接 comic 对象 */
    private static OnlineFavStore.OnlineFav parseComic(JSONObject item) {
        if (item == null) return null;
        JSONObject comicObj = item.optJSONObject("comic");
        JSONObject c = comicObj == null ? item : comicObj;
        OnlineFavStore.OnlineFav f = new OnlineFavStore.OnlineFav();
        f.pathWord = c.optString("path_word", "");
        if (f.pathWord.isEmpty()) f.pathWord = c.optString("pathWord", "");
        f.name = c.optString("name", "");
        f.cover = c.optString("cover", "");
        f.uuid = c.optString("uuid", "");
        f.updatedAt = c.optString("datetime_updated", "");
        if (f.updatedAt.isEmpty()) f.updatedAt = c.optString("datetime_modifier", "");
        JSONArray au = c.optJSONArray("author");
        if (au != null && au.length() > 0) {
            JSONObject a = au.optJSONObject(0);
            if (a != null) f.author = a.optString("name", "");
        }
        // 最新章节仅从嵌套 comic 对象解析，禁止扁平兜底
        if (comicObj != null) {
            f.latestChapterName = comicObj.optString("last_chapter_name", "");
        }
        f.addedAt = System.currentTimeMillis();
        return f;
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
