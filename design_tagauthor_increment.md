# 增量系统设计 + 任务分解：详情页题材 Tag / 作者直达搜索 & 书架在线列表「最新章节」

| 项目 | 内容 |
| --- | --- |
| 依据 | `prd_tagauthor_increment.md`（P0：R1/R2/R3，P1：R4/R5）+ 主理人服务端实测 |
| 代码根目录 | `android-mobile/src/com/copymanga/mobile/`（26 个 Java 文件，纯 Java + 原生 View） |
| 构建约束 | `-source 8 -target 8`，android.jar 无 LambdaMetafactory → **一律匿名内部类**，无 AndroidX，无 Lambda |
| 构建命令 | `cd C:\Users\19852\WorkBuddy\2026-07-01-13-04-33\android-mobile && rm -rf out_* && timeout 500 bash build_noclean.sh` → `CopyMangaMobile_2.3.apk` |
| 角色 | 高见远（Gao）· 架构师 |

---

## Part A：系统设计

### 1. 实现方案与最小变更策略

#### 1.1 三条 P0 的落地路径总览

| 需求 | 数据来自 | 页面容器 | 新增网络请求 | 核心改动 |
| --- | --- | --- | --- | --- |
| **R1** 题材 tag chip → 分类页 theme 筛选 | `results.comic.theme[]`（`/comic2/{pw}`） | 复用 `MainActivity` 分类页（tab=2） | **0（复用已有 `/comic2` 响应）** | `Api.Comic.theme` + `parseComic` + `ComicDetailActivity` 渲染/点击 + `MainActivity` 接收 Intent 并应用筛选 |
| **R2** 作者点击 → `q_type=author` 搜索 | `/search/comic?q={作者}&q_type=author` | 复用 `MainActivity` 搜索页（tab=1） | 仅点击后 1 次（业务必需） | 新增 `Api.searchByAuthor` + `MainActivity` 搜索模式区分 + `ComicDetailActivity` 作者可点击 |
| **R3** 在线列表「最新章节」 | `comic.last_chapter_name`（browse/comics、collect/comics 嵌套对象） | `OnlineHistAdapter` / `FavAdapter` | **0** | 缓存模型增字段 + `parseItem`/`parseComic` 解析 + `toJson/fromJson` + 两个 Adapter 增一行 |

#### 1.2 关键架构发现（务必先读，避免踩坑）

1. **`Api.detail(pw)` 目前是死代码**：`ComicDetailActivity.loadDetailAsync()`（第 97 行）**从未被任何地方调用**；全项目仅 `Api.detail()` 定义处出现一次 `/comic2`。真正已经在进入详情页时请求 `/comic2/{pw}?in_mainland=true` 的是 `loadChapters() → chaptersFast() → chapterGroups()`（`Api.java:1584`，带 `GROUP_CACHE` 60s 短缓存）。
   - **结论**：不能假设「`detail()` 已在跑、加字段即零请求」。必须**激活详情补拉**，同时通过「复用 `chapterGroups` 已拿到的 `/comic2` 响应」保证**零新增请求**。
   - **做法**：在 `Api` 内新增 `COMIC2_CACHE`（`ConcurrentHashMap<String, Object[]>`，缓存 `Comic` + 60s 过期），在 `chapterGroups()` 拿到 `JSONObject r` 后顺手解析 `r.optJSONObject("comic")` → `parseComic()` 写入 `COMIC2_CACHE`；`detail(pw)` 优先读 `COMIC2_CACHE` 命中即返回（不再发 HTTP），未命中才 `requestFast("/comic2/...")`。这样 `loadDetailAsync()` 在绝大多数情况下是**缓存命中、零 HTTP**，仅在竞态（缓存未写入）时补一次 `/comic2`，仍属同一既有接口、无逐条请求。

2. **`MainActivity` 是 tab 内单 Activity 架构**（`switchTab(idx)` 切换 `pages` 列表，tab 索引：0 发现 / 1 搜索 / 2 分类 / 3 下载 / 4 书架 / 5 设置），`onCreate` 当前**无条件 `switchTab(0)`**。分类页 `browseTheme` 是**数组下标**，且 `browseThemes` 由 `loadBrowseThemes()` **异步**填充。
   - **结论**：R1 不能只靠一个 `browseTheme` 数值传递，必须设计「**pending theme + path_word 覆盖串**」机制，解决「Intent 到达时题材 chip 列表尚未加载完成」与「该 theme 不在分类页筛选列表中（PRD Q3）」两个竞态。

3. **`MainActivity` 声明为默认 launchMode=standard**（`AndroidManifest.xml:23`），从 `ComicDetailActivity` 返回需 `FLAG_ACTIVITY_CLEAR_TOP | FLAG_ACTIVITY_SINGLE_TOP`，并处理 `onNewIntent` + `onCreate` 两条入口。

4. **R3 字段语义严格二分（不可混用）**：
   - 顶层 `last_chapter_name` = **用户读到的章节**（最近阅读）→ `OnlineReadItem.lastChapterName`（已有，保持不动）。
   - 嵌套 `comic.last_chapter_name` = **漫画已更新的最新章节** → `OnlineReadItem.comicLastChapterName`（新增）/ `OnlineFav.latestChapterName`（新增）。
   - `HistorySyncApi.parseItem` 与 `SyncApi.parseComic` 现有代码有 `if (c == null) c = o;` 兜底，**新增字段绝不可使用该兜底**，否则会把顶层「最近阅读」误当「最新章节」。

#### 1.3 最小变更策略

- **零新增类、零新增文件**：全部改动落在 7 个现有文件内（`Api.java`、`ComicDetailActivity.java`、`MainActivity.java`、`ReadHistoryStore.java`、`HistorySyncApi.java`、`OnlineFavStore.java`、`SyncApi.java`）。
- **零新增接口端点**：`Api.browse`、`/comic2/{pw}`、`/search/comic` 均已存在；仅新增 `searchByAuthor()` 一个薄封装方法。
- **零逐条详情请求**：R3 完全读已加载字段/本地缓存；R1 复用 `/comic2` 既有响应。
- **向后兼容**：所有新增缓存字段 `optString(key, "")` 容错，老缓存缺字段降级空串并隐藏「最新章节」行，不崩溃、不改旧字段语义。

---

### 2. 文件列表及相对路径

相对 `android-mobile/src/com/copymanga/mobile/`：

| 文件 | 新增/修改 | 改动要点 |
| --- | --- | --- |
| `Api.java` | 修改 | ① `Comic` 增 `public List<String[]> theme = new ArrayList<String[]>();`（`{name, path_word}`）；② `parseComic()` 解析 `c.optJSONArray("theme")`；③ 新增 `COMIC2_CACHE` + `detail(pw)` 命中缓存优先；④ `chapterGroups()` 写 `COMIC2_CACHE`；⑤ 新增 `searchByAuthor(keyword, offset)`（`q_type=author`） |
| `ComicDetailActivity.java` | 修改 | ① 增字段 `themes`、`authorView`、`themeChipRow`；② `onCreate` 调 `loadDetailAsync()`；③ `loadDetailAsync()` 去早退、回写 `themes` 与 `author` 后 `rebuildHero()`；④ `buildHero()` 作者行可点击 + chips 行追加 theme chip；⑤ `rebuildHero()` 刷新作者态与 theme chip；⑥ `chipClickable()` 按下态；⑦ `goAuthorSearch()` / `goThemeBrowse()` 构造 Intent |
| `MainActivity.java` | 修改 | ① 字段 `searchAuthorMode`、`pendingBrowseThemePathWord/Name`、`browseThemePathOverride`、`browseTitle`；② `onCreate` 调 `consumeIntent(getIntent())` + 新增 `onNewIntent`；③ `consumeIntent()` 分流 `open_tab=2`（R1）/ `open_tab=1`（R2）；④ `doSearch()` 按 `searchAuthorMode` 选 `searchByAuthor`；⑤ 搜索框手动编辑/按钮清除 `searchAuthorMode`；⑥ `loadBrowse()` 用 `browseThemePathOverride`；⑦ `loadBrowseThemes()` 解析 pending theme 并选中/合成 chip；⑧ `OnlineHistAdapter` 增「最新章节」行；⑨ `FavAdapter` 增「最新：」行 |
| `ReadHistoryStore.java` | 修改 | `OnlineReadItem` 增 `comicLastChapterName`；`toJson/fromJson` 容错读写 |
| `HistorySyncApi.java` | 修改 | `parseItem()` 仅从嵌套 `comic` 对象解析 `comic.last_chapter_name` → `comicLastChapterName`（**禁止顶层兜底**） |
| `OnlineFavStore.java` | 修改 | `OnlineFav` 与 `FavItem` 增 `latestChapterName`；`toJson/fromJson` 容错读写；`fromOnline()` 透传 |
| `SyncApi.java` | 修改 | `parseComic()` 仅从嵌套 `comic` 对象解析 `last_chapter_name` → `latestChapterName`（**禁止顶层兜底**） |

> 不改动 `AndroidManifest.xml`（无新 Activity、无 launchMode 变更）、不改动 `build_noclean.sh`、不改动「已下载」段与「阅读记录 › 本地」段。

---

### 3. 数据结构与接口

#### 3.1 类图（Mermaid classDiagram）

```mermaid
classDiagram
    class Api {
        +List~Comic~ search(String keyword, int offset)
        +List~Comic~ searchByAuthor(String keyword, int offset)
        +List~Comic~ browse(int offset, String ordering, String theme, String top)
        +Comic detail(String pathWord)
        +List~ChapterGroup~ chapterGroups(String pathWord)
        -COMIC2_CACHE : ConcurrentHashMap~String, Object~
        -parseComic(JSONObject c) Comic
    }
    class Comic {
        +String name
        +String pathWord
        +String cover
        +String author
        +String status
        +long popular
        +String brief
        +long addedAt
        +String uuid
        +List~StringPair~ theme
    }
    class ComicDetailActivity {
        -List~StringPair~ themes
        -TextView authorView
        -LinearLayout themeChipRow
        -loadDetailAsync()
        -rebuildHero()
        -buildHero() View
        -chipClickable(String text, int bg, int fg, OnClickListener) TextView
        -goThemeBrowse(StringPair theme)
        -goAuthorSearch()
    }
    class MainActivity {
        -boolean searchAuthorMode
        -String pendingBrowseThemePathWord
        -String pendingBrowseThemeName
        -String browseThemePathOverride
        -TextView browseTitle
        -consumeIntent(Intent) boolean
        -onNewIntent(Intent)
        -doSearch(boolean reset)
        -loadBrowse(boolean reset)
        -loadBrowseThemes()
    }
    class ReadHistoryStore {
        +save(Context, String, List~OnlineReadItem~)
        +load(Context, String) List~OnlineReadItem~
        -toJson(OnlineReadItem) JSONObject
        -fromJson(JSONObject) OnlineReadItem
    }
    class OnlineReadItem {
        +String id
        +String pathWord
        +String uuid
        +String name
        +String cover
        +String author
        +String status
        +String lastChapterId
        +String lastChapterName
        +String comicLastChapterName
    }
    class HistorySyncApi {
        -parseItem(JSONObject o) OnlineReadItem
    }
    class OnlineFavStore {
        +merge(Context, List~Comic~, List~OnlineFav~, boolean) List~FavItem~
        -fromOnline(OnlineFav) FavItem
        -fromLocal(Context, Comic) FavItem
        -toJson(OnlineFav) JSONObject
        -fromJson(JSONObject) OnlineFav
    }
    class OnlineFav {
        +String pathWord
        +String uuid
        +String name
        +String cover
        +String author
        +String status
        +String brief
        +String updatedAt
        +long addedAt
        +String syncState
        +String latestChapterName
    }
    class FavItem {
        +String source
        +boolean downloaded
        +long addedAt
        +String uuid
        +String updatedAt
        +String syncState
        +String latestChapterName
    }
    class SyncApi {
        -parseComic(JSONObject item) OnlineFav
    }
    class OnlineHistAdapter {
        +getView(int, View, ViewGroup) View
    }
    class FavAdapter {
        +getView(int, View, ViewGroup) View
        -buildCard() View
        -bind(View, Comic)
    }

    Api ..> Comic : parseComic / returns
    Api <.. HistorySyncApi : browseComics
    Api <.. SyncApi : collectComics
    ComicDetailActivity ..> Api : detail(pw)
    ComicDetailActivity ..> MainActivity : Intent(open_tab + extra)
    MainActivity ..> Api : searchByAuthor / browse
    MainActivity ..> ReadHistoryStore : load
    MainActivity ..> OnlineFavStore : load / merge
    MainActivity o-- OnlineHistAdapter
    MainActivity o-- FavAdapter
    HistorySyncApi ..> ReadHistoryStore : save
    ReadHistoryStore o-- OnlineReadItem
    SyncApi ..> OnlineFavStore : save
    OnlineFavStore o-- OnlineFav
    OnlineFavStore o-- FavItem
    FavItem --|> Comic
    OnlineHistAdapter ..> OnlineReadItem : bind lastChapterName + comicLastChapterName
    FavAdapter ..> FavItem : bind latestChapterName
```

#### 3.2 关键数据结构定义

**`Api.Comic.theme`**（统一为 `{name, path_word}` 二元组列表，与 `Api.themeTags()`、`MainActivity.browseThemes` 同构）：

```java
/** 【v2.3+】题材 tag：每项 String[]{name, path_word}，如 {"彩色", "COLOR"}；缺省空列表 */
public List<String[]> theme = new ArrayList<String[]>();
```

`parseComic(JSONObject c)` 追加（容错，任一缺失跳过）：

```java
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
```

**字段语义对照表（R3 核心，严禁混用）**：

| 字段 | 所属类 | 服务端来源 | 语义 | 展示位置 |
| --- | --- | --- | --- | --- |
| `lastChapterName` | `OnlineReadItem` | browse/comics **顶层** `last_chapter_name` | 用户读到的章节（最近阅读） | `OnlineHistAdapter`：「最近阅读：{X}」 |
| `comicLastChapterName` | `OnlineReadItem` | browse/comics **嵌套 `comic`** `last_chapter_name` | 漫画最新章节 | `OnlineHistAdapter`：「最新章节：{Y}」 |
| `latestChapterName` | `OnlineFav` / `FavItem` | collect/comics **嵌套 `comic`** `last_chapter_name` | 漫画最新章节 | `FavAdapter`：「最新：{Y}」 |

**缓存 JSON 键名（新增，均为 `optString(key, "")` 容错）**：
- `ReadHistoryStore`：`"comicLastChapterName"`
- `OnlineFavStore`：`"latestChapterName"`

#### 3.3 新增接口签名

```java
// Api.java —— 与 search() 并列，仅 q_type 不同
public List<Comic> searchByAuthor(String keyword, int offset) throws Exception {
    String q = URLEncoder.encode(keyword, "UTF-8");
    JSONObject r = requestFast("/search/comic?q=" + q + "&q_type=author&limit="
            + PAGE_SIZE + "&offset=" + offset);
    return parseComicList(r.optJSONArray("list"));
}
```

```java
// Api.java —— 复用 /comic2 响应，0 新增请求
private static final java.util.concurrent.ConcurrentHashMap<String, Object[]> COMIC2_CACHE =
        new java.util.concurrent.ConcurrentHashMap<String, Object[]>();
private static final long COMIC2_CACHE_MS = 60_000L;

public Comic detail(String pathWord) throws Exception {
    Object[] hit = COMIC2_CACHE.get(pathWord);
    if (hit != null && (Long) hit[1] > System.currentTimeMillis()) {
        return (Comic) hit[0];
    }
    JSONObject r = requestFast("/comic2/" + pathWord + "?in_mainland=true");
    JSONObject c = r.optJSONObject("comic");
    if (c == null) throw new ApiError("详情为空");
    Comic cm = parseComic(c);
    COMIC2_CACHE.put(pathWord, new Object[]{cm, System.currentTimeMillis() + COMIC2_CACHE_MS});
    return cm;
}
```
在 `chapterGroups(pathWord)` 中拿到 `JSONObject r` 后（`groups` 解析之前或之后）追加：
```java
JSONObject comicObj = r.optJSONObject("comic");
if (comicObj != null) {
    COMIC2_CACHE.put(pathWord,
            new Object[]{parseComic(comicObj), System.currentTimeMillis() + COMIC2_CACHE_MS});
}
```

#### 3.4 Intent extra 约定（跨 Activity 契约，统一常量命名）

`ComicDetailActivity` → `MainActivity`，统一带 flags `Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP`：

| extra key | 类型 | 用途 | 发送方 |
| --- | --- | --- | --- |
| `open_tab` | `int` | 目标 tab 索引：`2`=分类浏览（R1），`1`=搜索（R2） | 两者 |
| `browse_theme_pw` | `String` | `theme[].path_word`（如 `COLOR`）→ `Api.browse(theme=...)` | R1 |
| `browse_theme_name` | `String` | `theme[].name`（如 `彩色`）→ 分类页标题/合成 chip | R1 |
| `search_author` | `String` | 首作者名（如 `kim keyboard`）→ `q_type=author` 搜索 | R2 |

> 约定：`open_tab` 是唯一路由键；有 `browse_theme_pw` 才应用 theme 筛选，有 `search_author` 才进入作者搜索模式。所有 extra 读取均做 `null`/空串判空。

---

### 4. 调用流程

#### 4.1 ① 详情页 tag 点击 → 分类页 theme 筛选（R1）

```mermaid
sequenceDiagram
    participant U as 用户
    participant D as ComicDetailActivity
    participant A as Api
    participant M as MainActivity
    U->>D: 进入详情页
    D->>D: onCreate → buildUi(); loadChapters(); loadDetailAsync()
    D->>A: loadChapters → chaptersFast → chapterGroups(pw)
    A->>A: GET /comic2/{pw}?in_mainland=true → 解析 groups + comic → 写 COMIC2_CACHE
    D->>A: loadDetailAsync → detail(pw)
    A-->>D: 命中 COMIC2_CACHE 返回 Comic(含 theme[])，零新增 HTTP
    D->>D: themes = c.theme; rebuildHero() 追加 status chip + theme chip
    U->>D: 点击「彩色」chip
    D->>M: Intent(open_tab=2, browse_theme_pw=COLOR, browse_theme_name=彩色)<br/>FLAG_ACTIVITY_CLEAR_TOP|SINGLE_TOP
    M->>M: onNewIntent / onCreate → consumeIntent()
    M->>M: 置 pendingBrowseTheme*, browseThemePathOverride=COLOR, browseSource=0, browseOrder=0
    M->>M: switchTab(2) → buildBrowse() → loadBrowse(true) 用 override 请求
    M->>A: browse(0, "-datetime_updated", "COLOR", "")
    A-->>M: List<Comic>（按 -datetime_updated 排序、支持分页）
    M->>A: loadBrowseThemes() → themeTags()
    A-->>M: 题材 chip 列表
    M->>M: 按 path_word 匹配 → 选中对应 chip，browseTitle="彩色"，清空 override；<br/>未匹配则合成 chip{彩色,COLOR} 并选中（Q3）
    M-->>U: 分类页显示「彩色」题材结果
```

#### 4.2 ② 作者点击 → 搜索页 `q_type=author`（R2）

```mermaid
sequenceDiagram
    participant U as 用户
    participant D as ComicDetailActivity
    participant M as MainActivity
    participant A as Api
    U->>D: 点击「作者：kim keyboard」（非佚名）
    D->>D: goAuthorSearch() → 取首作者名（按 " / " 切分）
    D->>M: Intent(open_tab=1, search_author="kim keyboard")<br/>FLAG_ACTIVITY_CLEAR_TOP|SINGLE_TOP
    M->>M: onNewIntent / onCreate → consumeIntent()
    M->>M: switchTab(1) → buildSearch() 确保 searchInput 存在
    M->>M: settingSearchInput=true; searchInput.setText("kim keyboard");<br/>searchAuthorMode=true; searchHint="作者：kim keyboard"
    M->>M: doSearch(true)
    M->>A: searchByAuthor("kim keyboard", 0)
    A-->>M: /search/comic?q=kim+keyboard&q_type=author&limit=30&offset=0 → List<Comic>
    M-->>U: 搜索页展示同作者漫画，滚动到底 doSearch(false) 分页
    U->>M: 手动改动搜索框 / 点「搜索」按钮
    M->>M: searchAuthorMode=false → 后续走普通 api.search()
```

#### 4.3 ③ 云端记录/收藏加载 → 显示最新章节（R3，零额外请求）

```mermaid
sequenceDiagram
    participant U as 用户
    participant M as MainActivity
    participant H as HistorySyncApi
    participant S as SyncApi
    participant RS as ReadHistoryStore
    participant FS as OnlineFavStore
    participant A as Api
    U->>M: 进入书架「阅读记录 › 在线」或「收藏」
    M->>RS: ReadHistoryStore.load(ctx, account) 秒开渲染（含 comicLastChapterName）
    M->>H: refreshOnlineHistory(false) → fetchBrowseComics()
    H->>A: GET /member/browse/comics（复用已有同步请求）
    A-->>H: results.list[]：顶层 last_chapter_name + 嵌套 comic.last_chapter_name
    H->>H: parseItem()：lastChapterName=顶层；comicLastChapterName=仅嵌套 comic
    H->>RS: save(ctx, account, all)（含 comicLastChapterName）
    H-->>M: onSuccess(List<OnlineReadItem>)
    M->>M: OnlineHistAdapter：「最近阅读：{lastChapterName}」<br/>下方「最新章节：{comicLastChapterName}」（空则 GONE）
    M->>FS: loadFavs() → OnlineFavStore.merge(...)
    S->>A: GET /member/collect/comics（登录/刷新时已有同步请求）
    A-->>S: results.list[]：嵌套 comic.last_chapter_name
    S->>S: parseComic()：latestChapterName=仅嵌套 comic
    S->>FS: save(ctx, account, all)（含 latestChapterName）
    FS-->>M: merge → FavItem.latestChapterName
    M->>M: FavAdapter 在线来源卡片：副标题下方「最新：{latestChapterName}」（空则 GONE）
    Note over M,A: 全程无任何新增详情/章节请求；无网络时读缓存，同样零请求
```

---

## Part B：任务分解

### 5. 任务列表（有序、含依赖，按实现顺序执行）

> 依赖规则：T01 是全局数据与接口契约，必须先完成；T02/T03 可并行但均依赖 T01；T04 集成联调依赖全部前置。

| ID | 任务 | 依赖 | 涉及文件 | 验收点 |
| --- | --- | --- | --- | --- |
| **T01** | 数据模型与 API 契约：theme 解析、`COMIC2_CACHE`、`searchByAuthor` | — | `Api.java` | ① `Comic.theme` 为 `List<String[]>`；② `parseComic` 解析 `theme[]` 的 `name/path_word`；③ `detail(pw)` 命中 `COMIC2_CACHE` 不再发请求，`chapterGroups` 写入缓存；④ `searchByAuthor` 请求 `q_type=author`；⑤ 匿名内部类、无 Lambda，javac 通过 |
| **T02** | R1 详情页 theme chip 渲染与点击跳转 | T01 | `ComicDetailActivity.java` | ① `onCreate` 调 `loadDetailAsync()`，加载后 `rebuildHero()` 追加 theme chip（status chip 同行/下方，≤4 个，按下态）；② 无 theme 不渲染 chip 区；③ 点击 chip 发 `open_tab=2, browse_theme_pw, browse_theme_name` Intent；④ 编译通过 |
| **T03** | R2 详情页作者行可点击与跳转 | T01 | `ComicDetailActivity.java` | ① 作者行用 `Ui.PRIMARY` + 下划线 + 点击态；② 「佚名」/空时不可点、无反馈；③ 点击取首作者名发 `open_tab=1, search_author` Intent；④ 与 T02 共用 `rebuildHero()` 不互相覆盖 |
| **T04** | R1 分类页接收 Intent 并应用 theme 筛选 | T02 | `MainActivity.java` | ① `onCreate`/`onNewIntent` 调 `consumeIntent()`；② `switchTab(2)` + `browseThemePathOverride=path_word` 首发即正确筛选；③ `loadBrowseThemes()` 后按 path_word 选中 chip 或合成 chip（Q3），标题显示题材名；④ 排序 `-datetime_updated`、分页、空态「没有找到相关漫画」；⑤ 切「全部」或切数据源时清 override |
| **T05** | R2 搜索页 `q_type=author` 模式 | T03 | `MainActivity.java` | ① `consumeIntent` 填 `searchInput=作者名`、`searchAuthorMode=true`、`searchHint="作者：{author}"` 并 `doSearch(true)`；② `doSearch` 按模式调用 `searchByAuthor`/`search`；③ 手动编辑/搜索按钮清 `searchAuthorMode`；④ 分页与空态/失败提示沿用现有逻辑 |
| **T06** | R3 阅读记录数据链：`comicLastChapterName` | T01 | `ReadHistoryStore.java`、`HistorySyncApi.java` | ① `OnlineReadItem` 增 `comicLastChapterName`；② `parseItem` 仅从嵌套 `comic` 解析，**不顶层兜底**；③ `lastChapterName` 仍读顶层不变；④ `toJson/fromJson` 容错读写，老缓存降级空串 |
| **T07** | R3 收藏数据链：`latestChapterName` | T01 | `OnlineFavStore.java`、`SyncApi.java` | ① `OnlineFav`/`FavItem` 增 `latestChapterName`；② `parseComic` 仅从嵌套 `comic` 解析，**不顶层兜底**；③ `toJson/fromJson` 容错读写；④ `fromOnline` 透传、`fromLocal` 留空 |
| **T08** | R3 两个 Adapter 展示「最新章节」 | T06、T07 | `MainActivity.java` | ① `OnlineHistAdapter` 在「最近阅读」下方加「最新章节：{comicLastChapterName}」，淡色单行省略，空则 GONE；② `FavAdapter` 在线来源卡片副标题下方加「最新：{latestChapterName}」，空则 GONE；③ 本地来源/本地记录不显示；④ 零新增网络请求 |
| **T09** | 构建验证与回归冒烟 | T04、T05、T08 | — | `rm -rf out_* && timeout 500 bash build_noclean.sh` 生成 `CopyMangaMobile_2.3.apk`；冒烟：tag 跳转筛选、作者搜索、在线记录/收藏最新章节、老缓存不崩、佚名不可点、空态提示 |

#### 任务依赖图

```mermaid
graph LR
    T01 --> T02
    T01 --> T03
    T01 --> T06
    T01 --> T07
    T02 --> T04
    T03 --> T05
    T06 --> T08
    T07 --> T08
    T04 --> T09
    T05 --> T09
    T08 --> T09
```

---

### 6. 共享知识 / 跨文件约定

1. **theme 数据结构统一**：全链路（详情页 `Api.Comic.theme`、分类页 `browseThemes`、题材 chip）统一 `List<String[]>`，每项 `String[]{name, path_word}`；`Api.browse(theme=path_word)` 只接受 `path_word`，`name` 仅用于展示。解析时 `name`/`path_word` 任一为空则跳过该条。

2. **Intent extra 命名**：见 3.4 表。所有跳转统一 `FLAG_ACTIVITY_CLEAR_TOP | FLAG_ACTIVITY_SINGLE_TOP`，`MainActivity` 同时实现 `onCreate`（冷启动）与 `onNewIntent`（栈内复用，须 `setIntent(intent)`）两条入口，共用 `consumeIntent(Intent)`，消费后清零 pending 态避免污染后续手动操作。

3. **缓存 JSON 容错**：新增字段一律 `o.optString(key, "")` 读、非空即 `put`；老缓存缺字段 → 空串 → UI 隐藏对应行，不崩溃。不得更改已有 JSON 键名与语义。

4. **新旧字段兼容 / R3 语义隔离**：
   - `lastChapterName`（顶层，最近阅读）与 `comicLastChapterName`（嵌套，最新章节）**物理分离、展示分离**，任何情况下不得互相赋值或兜底。
   - `parseItem`/`parseComic` 中 `if (c == null) c = o;` 的兜底**禁止**用于新增的最新章节字段；仅当 `optJSONObject("comic") != null` 时才读取 `comic.last_chapter_name`。

5. **搜索模式区分**：`searchAuthorMode` 为 true 时用 `searchByAuthor`（`q_type=author`）；任何用户主动编辑搜索框或点击「搜索」按钮/IME 搜索时置 false，恢复普通搜索。程序化 `setText` 用 `settingSearchInput` 标志避免误触发监听。

6. **禁用 Lambda / AndroidX**：`-source 8` + android.jar 无 LambdaMetafactory，所有点击/回调使用匿名内部类（如 `new View.OnClickListener(){...}`）；使用原生 `LinearLayout/TextView/ListView` 与 `Ui.*` 工具，不引入 AndroidX。

7. **线程与回调**：网络请求在 `net` 线程池，UI 更新统一 `ui.post` / `runOnUiThread`，与现有 `loadDetailAsync`、`doSearch`、`HistorySyncApi` 保持一致。

8. **UI 样式口径**：theme chip 沿用 `chip()` 胶囊（`#EEE9FF` 底 + `Ui.PRIMARY` 字）加按下态；作者可点用 `Ui.PRIMARY` + 下划线；「最新章节」用 `Ui.TEXT2` 次要色、11–11.5sp、`setMaxLines(1)` + `ellipsize(END)`，位于「最近阅读」下方；不撑高行布局。

---

### 7. 待明确事项与架构决策

| # | 事项 | 架构决策 / 建议 |
| --- | --- | --- |
| **D1** | `Api.detail()` 是死代码，但 PRD 假设「已调、零新增请求」 | **决策**：激活 `loadDetailAsync()` + 新增 `COMIC2_CACHE` 复用 `chapterGroups()` 已拿到的 `/comic2` 响应。正常路径零新增 HTTP，最坏竞态补 1 次既有 `/comic2`（非逐条请求），满足零额外请求精神且 R1 可用。若主理人坚持绝对零补拉，可在 `loadChapters()` 成功回调后再触发 `loadDetailAsync()` 保证缓存已写。 |
| **D2** | 分类页 `browseTheme` 异步加载 + path_word 可能不在筛选列表（Q3） | **决策**：`browseThemePathOverride` 覆盖串保证首发正确；`loadBrowseThemes()` 后按 path_word 匹配 chip，未匹配则合成 chip 并选中，标题显示 `browse_theme_name`。 |
| **D3** | `MainActivity` standard 模式 + tab 内页面 | **决策**：`FLAG_ACTIVITY_CLEAR_TOP|SINGLE_TOP` + `onNewIntent`/`onCreate` 双入口 + `consumeIntent()`，不改动 Manifest。 |
| **D4** | 多作者搜索（Q2） | **决策**：详情页 `author` 是 `joinArr` 用 `" / "` 拼接的显示串，跳转时取**首作者名**匹配服务端作者记录；繁简差异属服务端行为，客户端直传展示名。 |
| **D5** | `collect/comics` 是否存在扁平对象（Q4） | **决策**：严格只从嵌套 `comic.last_chapter_name` 读取；若无 `comic` 包装则隐藏「最新」行，避免把顶层语义误用。若实测发现 collect/comics 返回扁平且顶层即最新章节，再单独放宽 `SyncApi.parseComic`（需主理人确认，当前按 PRD 嵌套口径实现）。 |
| **D6** | 分类页空态文案 | **决策**：R5 要求空结果「没有找到相关漫画」，将 `loadBrowse` 首屏空结果 `browseFoot` 从「没有更多了」改为「没有找到相关漫画」（分页末页仍「没有更多了」）；搜索页已有该文案，无需改。 |
| **D7** | R6 全屏阅读页入口 | **本期不做**（PRD P2），仅详情页入口；若后续需要，复用同一套 Intent extra 契约即可。 |
