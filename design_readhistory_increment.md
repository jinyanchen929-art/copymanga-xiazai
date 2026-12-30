# 增量系统设计 + 任务分解：阅读记录（在线/本地分离）与阅读进度实时更新

| 项目 | 内容 |
| --- | --- |
| 目标项目 | `android-mobile/src/com/copymanga/mobile/`（已有 Java Android 项目，24 个 Java 文件，纯 Java + 原生 View，无 AndroidX / Lambda，`-source 8`） |
| 构建 | `bash build_noclean.sh` → `CopyMangaMobile_2.3.apk`（android.jar 无 LambdaMetafactory，**所有回调必须用匿名内部类**） |
| 上游输入 | `prd_readhistory_increment.md`（许清楚）+ 主理人服务端实测与代码核验结论 |
| 设计原则 | 最小增量、不动下载/请求主链路、完全对称复用既有 `OnlineFavStore` / `SyncApi` / `Api.requestRaw` 范式 |
| 架构师 | 高见远（Gao） |

---

## Part A：系统设计

### 1. 实现方案与框架选型

#### 1.1 核心技术难点
1. **云端阅读记录只读**：`GET /api/v3/member/browse/comics?limit=30&offset=0` 已实测 200（带 `authorization: Token <token>` + Web 头），POST/PUT 返回 210，客户端无法上报，云端进度由服务端在带 token 请求章节接口时自动落库 → "实时更新"只能实现为「进入阅读记录页 / 切回前台 / 登录成功 / 手动刷新时拉取一次 + 本地即时落盘」。
2. **source 口径一致性（根因①）**：`Prefs.saveProgress` 双写新旧 key，旧 key `last:<comic>` / `pg:<comic>|<chapter>` 不带 source，后写覆盖先写；读取方若用无 source 重载或默认 `SRC_LOCAL`，在线读完第 10 话后仍会显示旧的本地章节。
3. **历史页码写死 0（根因②）**：`ReaderActivity.loadOnline` / `loadLocalChapter` 成功回调中的 `recordHistory(chName, 0, urls.size())` 会把 `read_history` 中真实页码覆盖为 0。
4. **可靠性与风控**：账号实测 1036 条，需 ≤5 页（150 条）上限；401 清缓存提示重登，其它失败保留上次成功缓存；不做重试风暴。
5. **章节级跳转映射**：云端只给 `last_chapter_id` + `last_chapter_name`，本地章节列表以 `Api.Chapter.uuid` / `name` 为键，需匹配 + 降级。

#### 1.2 框架与架构模式选型
- **不引入任何新框架/依赖**：沿用原生 View、`org.json`、`HttpURLConnection`、`Handler(Looper.getMainLooper())` 工作线程 + 主线程回调范式，与 `SyncApi` / `OnlineFavStore` 严格对称。
- **MVC 增量分层**：
  - Model（数据/缓存）：`ReadHistoryStore`（对称 `OnlineFavStore`，按账号隔离缓存 + 数据模型）、`Prefs`（新增一个缓存 key 生成器）。
  - Network（契约/编排）：`Api.browseComics`（对称 `collectComics`，复用 `requestRaw` → `applyHeaders`）、`HistorySyncApi`（对称 `SyncApi`）。
  - Controller/View：`MainActivity`（阅读记录页二级切换 + 云端列表 + 引导 + 刷新 + 生命周期钩子）、`ComicDetailActivity`（R5 source 口径 + R4 目标章节定位）、`ReaderActivity`（R6/R7 落盘）。
- **关键复用**：`Api.requestRaw(base, path, 2)` 已自动注入 `platform=1`、`version=2025.08.15`、`region`、`webp=1`、`authorization: Token <token>`、`request_id` 与域名冷却/回退链，因此 `browseComics` 不另起 HTTP 栈，风险最低。

#### 1.3 增量策略（最小变更）
- **新增 2 个文件**：`ReadHistoryStore.java`、`HistorySyncApi.java`。
- **修改 5 个文件**：`Api.java`（+1 方法）、`Prefs.java`（+1 key 生成器）、`MainActivity.java`、`ComicDetailActivity.java`、`ReaderActivity.java`。
- **不动**：`Downloader`、`LocalStore`、`SyncApi`、`OnlineFavStore`、`PagerView`、请求主链路、UI 资源文件。`LocalStore.Hist` 现有 `source` 字段与 `(comic,source)` 去重逻辑已满足需求，直接复用。

---

### 2. 文件列表及相对路径

路径前缀：`android-mobile/src/com/copymanga/mobile/`

| 文件 | 类型 | 改动要点 |
| --- | --- | --- |
| `ReadHistoryStore.java` | **新增** | 对称 `OnlineFavStore`：`OnlineReadItem` 数据模型；`save/load/clear/find/dedup`；缓存 key = `Prefs.onlineReadHistoryKey(account)` = `online_read_history:<account>`；JSON 根含 `account`/`fetchedAt`/`items` |
| `HistorySyncApi.java` | **新增** | 对称 `SyncApi`：`MAX_PAGES=5`；`fetchBrowseComics(Callback<List<OnlineReadItem>>)` 工作线程分页、按 `pathWord` 去重、成功写缓存、401 清缓存并提示重登、其它失败保留上次缓存；`Handler` 主线程回调；防重入 |
| `Api.java` | 修改 | 在 `// v1.8 账号收藏同步接口` 段后新增 `public JSONObject browseComics(int offset)`：`path = "/member/browse/comics?limit=30&offset=" + Math.max(0, offset)`，直接 `return requestRaw(base, path, 2)` |
| `Prefs.java` | 修改 | 在 `onlineFavsKey(account)` 旁新增 `public static String onlineReadHistoryKey(String account)`，返回 `"online_read_history:" + (account == null ? "" : account)` |
| `MainActivity.java` | 修改 | 阅读记录页新增「在线/本地」二级切换条 + 刷新按钮；新增 `onlineHistItems`/`onlineHistAdapter`/`onlineHistList`/`onlineHistEmpty` 与 `OnlineHistAdapter`；未登录引导 + 登录入口；`refreshLibTab` 分流；`loadHistory` 只取 `source=local`；登录成功/onResume/onCreate 触发云端拉取；登出清云端缓存；`loadLibrary`(2243) 显式 `SRC_LOCAL`（R5） |
| `ComicDetailActivity.java` | 修改 | `resumeIndex()`(325) 与章节 chip 高亮(1044) 改读 `Prefs.lastChapter(..., Prefs.SRC_ONLINE)`（R5）；`loadChapters` 完成后按 Intent extra `target_chapter_id` / `target_chapter_name` 定位章节，失败回退 `resumeIndex()`（R4） |
| `ReaderActivity.java` | 修改 | 新增 `restoredPage(chapter,total)`；`loadOnline`(543-544)/`loadLocalChapter`(608-609) 成功回调用真实页码替换写死 0（R6），并同步 `Prefs.saveProgress` + `recordHistory`；`restoreProgress` 改同步返回页码；`pager.onPageChanged`(137) 增加 `saveProgressNow()`（R7） |

---

### 3. 数据结构与接口

#### 3.1 类图（Mermaid classDiagram）

```mermaid
classDiagram
    class Prefs {
        +String SRC_LOCAL
        +String SRC_ONLINE
        +saveProgress(c, comic, chapter, page, total) void
        +saveProgress(c, comic, chapter, page, total, source) void
        +progressPage(c, comic, chapter, source) int
        +progressTotal(c, comic, chapter, source) int
        +lastChapter(c, comic, source) String
        +chapterFinished(c, comic, chapter, source) boolean
        +onlineFavsKey(account) String
        +onlineReadHistoryKey(account) String
        +loggedIn(c) boolean
        +token(c) String
        +userName(c) String
        +getApi(c) Api
        +raw(c, key, def) String
        +putRaw(c, key, value) void
    }

    class Api {
        +String token
        +String region
        +browseComics(offset) JSONObject
        +collectComics(offset, ordering) JSONObject
        +chaptersFast(pathWord) List~Chapter~
        +chapterImages(pathWord, uuid) List~String~
        -requestRaw(baseUrl, path, maxRetry) JSONObject
        -applyHeaders(c, plat, ver) void
    }

    class Api_Chapter {
        +String uuid
        +String name
        +String group
        +int size
    }

    class ReadHistoryStore {
        +save(c, account, items) void
        +load(c, account) List~OnlineReadItem~
        +clear(c, account) void
        +find(c, account, pathWord) OnlineReadItem
        +dedup(items) List~OnlineReadItem~
        -toJson(item) JSONObject
        -fromJson(o) OnlineReadItem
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
    }

    class HistorySyncApi {
        +Callback~T~
        +int MAX_PAGES
        -Context ctx
        -Api api
        -String account
        -Handler ui
        +fetchBrowseComics(cb) void
        -parseItem(o) OnlineReadItem
        -isAuthError(msg) boolean
        -errMsg(e) String
        -postSuccess(cb, value) void
        -postFailure(cb, err) void
    }

    class SyncApi {
        +Callback~T~
        +fetchCollectComics(cb) void
        +isAuthError(msg) boolean
    }

    class LocalStore {
        +Hist
        +history(c) List~Hist~
        +recordHistory(c, comic, pathWord, cover, chapter, page, total, source) void
        +removeHistory(c, comic, chapter, source) void
    }

    class LocalStore_Hist {
        +String comic
        +String pathWord
        +String cover
        +String chapter
        +int page
        +int total
        +String time
        +String source
    }

    class MainActivity {
        -int libTab
        -int histSrcTab
        -List~LocalStore.Hist~ histItems
        -List~ReadHistoryStore.OnlineReadItem~ onlineHistItems
        +buildLibrary() View
        +selectLibTab(idx) void
        +refreshLibTab() void
        +loadHistory() void
        +loadLibrary() void
        +refreshHistoryTab() void
        +onResume() void
        +confirmLogout() void
    }

    class OnlineHistAdapter {
        +getCount() int
        +getView(pos, cv, parent) View
        -openOnlineItem(item) void
    }

    class HistAdapter {
        +getView(pos, cv, parent) View
    }

    class ComicDetailActivity {
        -List~Api.Chapter~ chapters
        -String targetChapterId
        -String targetChapterName
        +resumeIndex() int
        +loadChapters() void
        +openReader(idx) void
    }

    class ReaderActivity {
        -String localDir
        -String comicName
        -String chapterName
        -List~String~ currentUrls
        +readSource() String
        +restoredPage(chapter, total) int
        +saveProgressNow() void
        +restoreProgress(chapter, total) void
        +loadOnline(idx, restore) void
        +loadLocalChapter(idx, restore) void
        +onPause() void
        +onBackPressed() void
    }

    Prefs <.. ReadHistoryStore : "uses key/raw"
    Prefs <.. HistorySyncApi : "uses token/account/api"
    Prefs <.. Api : "getApi injects token"
    Api o-- Api_Chapter : "returns"
    Api <.. HistorySyncApi : "browseComics"
    ReadHistoryStore *-- OnlineReadItem : "caches"
    HistorySyncApi ..> ReadHistoryStore : "save / clear"
    HistorySyncApi ..> SyncApi : "same pattern"
    LocalStore *-- LocalStore_Hist : "stores"
    MainActivity ..> HistorySyncApi : "fetchBrowseComics"
    MainActivity ..> ReadHistoryStore : "load / clear"
    MainActivity ..> LocalStore : "history / removeHistory"
    MainActivity *-- OnlineHistAdapter : "online list"
    MainActivity *-- HistAdapter : "local list"
    MainActivity ..> ComicDetailActivity : "openDetail + target chapter"
    ComicDetailActivity ..> ReaderActivity : "openReader"
    ReaderActivity ..> Prefs : "saveProgress / progressPage"
    ReaderActivity ..> LocalStore : "recordHistory"
    LocalStore_Hist <.. MainActivity : "source=local filter"
```

#### 3.2 `ReadHistoryStore.OnlineReadItem` 字段定义

对应 `GET /api/v3/member/browse/comics` 的 `results.list[]`（顶层 `id` / `last_chapter_id` / `last_chapter_name`，嵌套 `comic{...}`）：

| 字段 | 类型 | 来源 | 说明 |
| --- | --- | --- | --- |
| `id` | `String` | 顶层 `id` | 记录 id（排序/调试用） |
| `pathWord` | `String` | `comic.path_word` | 去重主键 + 章节列表请求参数 |
| `uuid` | `String` | `comic.uuid` | 漫画 UUID |
| `name` | `String` | `comic.name` | 漫画名 |
| `cover` | `String` | `comic.cover` | 封面 URL |
| `author` | `String` | `comic.author`（数组取首项 `name`，字符串直取） | 作者，容错解析 |
| `status` | `String` | `comic.status` | 连载状态 |
| `lastChapterId` | `String` | 顶层 `last_chapter_id` | 章节 UUID，R4 首选匹配键 |
| `lastChapterName` | `String` | 顶层 `last_chapter_name` | 章节名，UI 副标题 + R4 次选匹配键 |

> 接口无页码、无 `datetime_browse` → 云端记录只恢复到**章节级**（Q2）。

#### 3.3 缓存 JSON 结构

Key：`Prefs.onlineReadHistoryKey(account)` = `"online_read_history:" + Prefs.userName(ctx)`（与 `online_favs:<account>` 同款按账号隔离）。

```json
{
  "account": "woshicjy",
  "fetchedAt": 1751366400000,
  "items": [
    {
      "id": "123456",
      "pathWord": "yijianmei",
      "uuid": "a1b2c3d4-...",
      "name": "一念梅",
      "cover": "https://.../cover.jpg",
      "author": "作者名",
      "status": "连载中",
      "lastChapterId": "e5f6...",
      "lastChapterName": "第10话"
    }
  ]
}
```

- `save(c, account, items)`：写 root 并 `Prefs.putRaw`；`load()` 解析，`pathWord` 为空的项丢弃；`clear()` 写 `{"account":"...","fetchedAt":0,"items":[]}`（与 `OnlineFavStore.clear` 一致，绝不动 `read_history` / `local_favs`）。
- `dedup(items)`：按 `pathWord` 去重（保留首次出现，即最近阅读靠前），与分页顺序一致。

#### 3.4 新增接口签名

```java
// Api.java
public JSONObject browseComics(int offset) throws Exception {
    String path = "/member/browse/comics?limit=30&offset=" + Math.max(0, offset);
    return requestRaw(base, path, 2);
}

// Prefs.java
public static String onlineReadHistoryKey(String account) {
    return "online_read_history:" + (account == null ? "" : account);
}

// HistorySyncApi.java
public void fetchBrowseComics(final Callback<List<ReadHistoryStore.OnlineReadItem>> cb);
```

---

### 4. 程序调用流程（Mermaid sequenceDiagram）

```mermaid
sequenceDiagram
    autonumber
    actor U as 用户
    participant MA as MainActivity
    participant HSA as HistorySyncApi
    participant API as Api.requestRaw
    participant RHS as ReadHistoryStore
    participant CD as ComicDetailActivity
    participant RA as ReaderActivity
    participant P as Prefs
    participant LS as LocalStore
    participant S as 服务端

    Note over U,S: ① 登录 → 拉云端阅读记录
    U->>MA: 输入账号密码点登录
    MA->>API: api.login(user, pwd)
    API-->>MA: token
    MA->>P: setToken / setUserName
    MA->>HSA: new HistorySyncApi(ctx).fetchBrowseComics(cb)
    MA->>HSA: new SyncApi(ctx).fetchCollectComics(cb)
    HSA->>HSA: 工作线程: offset=0, page<5
    loop 最多5页
        HSA->>API: browseComics(offset)
        API->>S: GET /member/browse/comics?limit=30&offset=N (Token)
        S-->>API: 200 results{total, list[]}
        API-->>HSA: JSONObject
        HSA->>HSA: parseItem + dedup(pathWord), offset+=len
    end
    alt 成功
        HSA->>RHS: save(ctx, account, all)
        HSA-->>MA: ui.post cb.onSuccess(all)
    else 401 登录失效
        HSA->>RHS: clear(ctx, account)
        HSA-->>MA: cb.onFailure("登录已失效，请重新登录")
        MA->>U: Toast 提示重登 / 显示引导
    else 其它失败
        Note right of HSA: 不写缓存，保留上次成功缓存
        HSA-->>MA: cb.onFailure(msg)
    end

    Note over U,S: ② 在线阅读第10话 → 返回 → 书架/详情进度更新
    MA->>CD: openDetail(cm) → ComicDetailActivity
    CD->>API: chaptersFast(pathWord)
    API-->>CD: chapters[]
    CD->>P: lastChapter(..., SRC_ONLINE)
    P-->>CD: "第10话"(或旧key兜底)
    CD->>RA: openReader(resumeIndex) [无 local_dir, 有 pw]
    RA->>API: chapterImages(pw, uuid)
    API->>S: GET /comic/{pw}/chapter2/{uuid} (Token)
    S-->>RA: 图片列表（服务端自动写云端历史）
    RA->>RA: restoredPage("第10话", total) 读 progressPage(..., SRC_ONLINE)
    RA->>RA: restoreProgress → 定位真实页
    RA->>P: saveProgress(comic,"第10话",page,total,SRC_ONLINE)
    RA->>LS: recordHistory(...,"第10话",page,total,SRC_ONLINE)
    U->>RA: 翻页 / 滚动停止 / 切章 / 返回 / onPause
    RA->>P: saveProgressNow() → saveProgress(..., readSource())
    RA->>LS: recordHistory(..., readSource())
    U->>MA: 返回书架 / 进详情页
    MA->>P: loadLibrary: lastChapter(comic,SRC_LOCAL)+progressPage/SRC_LOCAL
    CD->>P: resumeIndex: lastChapter(comic,SRC_ONLINE) → "第10话"
    Note over MA,CD: R5: 在线漫画读 SRC_ONLINE，本地漫画读 SRC_LOCAL

    Note over U,S: ③ 阅读记录页在线/本地切换与点击跳转
    U->>MA: 书架 → 阅读记录(libTab=2)
    MA->>MA: refreshHistoryTab(): histSrcTab=0(在线默认)
    alt 未登录
        MA->>U: 显示引导文案 + 登录按钮（零网络）
    else 已登录
        MA->>RHS: load(ctx, account) 先渲染缓存
        MA->>HSA: fetchBrowseComics(cb) 静默刷新
        HSA-->>MA: cb.onSuccess(list)
        MA->>MA: onlineHistItems 更新, OnlineHistAdapter 刷新
    end
    U->>MA: 点「本地」
    MA->>MA: histSrcTab=1 → loadHistory(): 仅取 source=local
    U->>MA: 点「在线」某条目 (pathWord, lastChapterName, lastChapterId)
    MA->>CD: openDetail(cm) + extra target_chapter_name/id
    CD->>CD: 匹配 uuid==id → name==chapterName → resumeIndex()
    CD->>RA: openReader(idx) 在线续读
```

---

### 5.  Anything UNCLEAR（架构假设）

- **A1**：`applyHeaders` 的 Web 分支当前使用 `Camouflage.pcUserAgent()`（PC 浏览器指纹），而主理人实测用的是 `User-Agent: COPY/3.0.0`；但业务头（`platform=1`、`version=2025.08.15`、`region`、`webp=1`、`authorization: Token <token>`）一致，且既有 `collectComics` 已走同一 `requestRaw` 链路验证登录态可用 → 设计假定 `browseComics` 复用 `requestRaw` 即可返回 200；若实测因 UA 差异失败，再单独覆写 UA，不预设风险。
- **A2**：在线阅读记录点击跳转优先走 `ComicDetailActivity`（复用其 `chaptersFast` 与 `openReader`），而非在 `MainActivity` 直接请求章节列表，以减少重复网络请求与代码复制。
- **A3**：`onResume` 静默刷新不加额外轮询定时器（避免风控），仅依赖 Activity 生命周期事件 + `HistorySyncApi` 防重入 + 30s 最小间隔节流。

---

## Part B：任务分解

### 6. Required Packages

无新增第三方依赖（纯 JDK 8 + Android SDK 21~34，复用现有 `org.json`、`HttpURLConnection`、`android.os.Handler`）。

```
- 无新增包：完全复用现有项目依赖与 android.jar
```

### 7. Task List（按依赖顺序，供工程师逐条执行）

> 硬性约束：≤5 个任务、每任务 ≥3 个相关文件（含「仅对齐核查，不改」文件）、T01 为基础设施、所有回调用匿名内部类（禁止 Lambda）。

#### T01：项目基础设施（数据模型、缓存契约与 API 契约）｜P0
- **涉及文件**（3）：
  - `Prefs.java`（改：新增 `onlineReadHistoryKey(account)`）
  - `Api.java`（改：新增 `browseComics(int offset)`，复用 `requestRaw`）
  - `ReadHistoryStore.java`（新增：`OnlineReadItem` + `save/load/clear/find/dedup` + JSON 序列化）
- **依赖**：无
- **验收点**：`javac` 通过；`browseComics` 拼 `/member/browse/comics?limit=30&offset=N` 并自动携带 Token/Web 头；缓存 key 按账号隔离且与 `online_favs:<account>` 对称；`clear()` 不动 `read_history`。

#### T02：云端阅读记录同步编排层｜P0
- **涉及文件**（3）：
  - `HistorySyncApi.java`（新增：工作线程分页 `MAX_PAGES=5`、`pathWord` 去重、成功写缓存、401 清缓存提示重登、其它失败保留上次缓存、`Handler` 主线程回调、`AtomicBoolean` 防重入、30s 刷新节流）
  - `SyncApi.java`（仅对齐核查不改：复用 `Callback<T>` / `isAuthError` / `errMsg` / `postSuccess` 范式）
  - `OnlineFavStore.java`（仅对齐核查不改：复用按账号缓存结构与 `clear` 语义）
- **依赖**：T01
- **验收点**：未登录零网络请求；最多 5 页（150 条）；401 调 `ReadHistoryStore.clear` 并回传"登录已失效，请重新登录"；网络异常不覆盖缓存；回调在主线程。

#### T03：阅读器进度 source 口径统一与可靠落盘（R5/R6/R7）｜P0
- **涉及文件**（4）：
  - `ReaderActivity.java`（改：新增 `restoredPage`；`loadOnline`(543-544) 与 `loadLocalChapter`(608-609) 成功回调去掉写死 0，改 `Prefs.saveProgress` + `recordHistory` 写入真实 restoredPage；`restoreProgress` 同步化；`pager.onPageChanged`(137) 增加 `saveProgressNow()`）
  - `ComicDetailActivity.java`（改：`resumeIndex()`(325) 与章节高亮(1044) 改读 `SRC_ONLINE`；`onCreate`/`loadChapters` 解析 `target_chapter_id`/`target_chapter_name` extra 并在章节列表匹配定位，失败回退 `resumeIndex()`）
  - `LocalStore.java`（仅核查不改：确认 `recordHistory` 按 `(comic,source)` 去重、`history()` 读 `read_history`、`normSource` 兼容老数据）
  - `Prefs.java`（仅核查不改：确认 `saveProgress/progressPage/lastChapter` 的 source 参数与新旧 key 兜底逻辑）
- **依赖**：T01
- **验收点**：在线读第 10 话后返回，详情页「继续阅读」与章节高亮指向第 10 话；`read_history` 页码不再为 0；翻页/滚动停止/切章/返回/`onPause` 均落盘 `Prefs` + `LocalStore` 且 source 一致；点击云端条目能定位章节，匹配失败不崩溃。

#### T04：阅读记录页二级切换、云端列表与全局集成（R1/R2/R3/R4/R8/R9/R10）｜P0
- **涉及文件**（3）：
  - `MainActivity.java`（改：`buildLibrary` 增二级切换条 + 刷新按钮 + `onlineHistList`/`onlineHistAdapter`/`onlineHistEmpty`；新增 `histSrcTab`、`refreshHistoryTab`、`OnlineHistAdapter`；`selectLibTab`/`refreshLibTab` 分流；`loadHistory` 只取 `source=local`；未登录引导 + 登录入口；登录成功 2480 / onCreate 163 触发 `fetchBrowseComics`；`onResume` 3293 静默刷新；登出 2398 清 `ReadHistoryStore`；`loadLibrary` 2243 显式 `SRC_LOCAL`）
  - `ReadHistoryStore.java`（联调按需微调：如补 `findByPathWord`）
  - `build_noclean.sh`（执行编译验收：`bash build_noclean.sh` 产出 `CopyMangaMobile_2.3.apk`）
- **依赖**：T01, T02, T03
- **验收点**：「在线/本地」切换独立且在线默认；未登录点在线仅显示引导零请求；在线列表显示封面/漫画名/"最近阅读：{last_chapter_name}"；刷新按钮生效；退出登录清云端缓存但保留本地记录；切回前台刷新；整包编译通过无 Lambda 报错。

### 8. 共享知识 / 跨文件约定

#### 8.1 source 常量与精确判定规则（R5/R6/R7 一致性核心，务必严格遵守）

- **唯一常量来源**：`Prefs.SRC_LOCAL = "local"`、`Prefs.SRC_ONLINE = "online"`（禁止另立字符串常量；`LocalStore.normSource` 把非 `"online"` 归一为 `"local"`）。
- **写入口径（唯一权威）**：`ReaderActivity.readSource()` = `(localDir != null && !localDir.isEmpty()) ? SRC_LOCAL : SRC_ONLINE`。传 `local_dir` 的入口（本地历史条目点击、`ComicDetailActivity.openLocalReader`）→ `local`；传 `pw`/`chapter_uuids` 不传 `local_dir` 的入口（`ComicDetailActivity.openReader`）→ `online`。
- **读取口径判定表（"在线漫画 vs 本地漫画各自该读哪个 source"）**：

| 读取点 | 场景判定 | 必须使用的 Prefs 调用 |
| --- | --- | --- |
| `ComicDetailActivity.resumeIndex()`(325) | 在线详情页（`pw` 非空、章节来自 Web API）= **在线漫画** | `Prefs.lastChapter(this, comicName, Prefs.SRC_ONLINE)` |
| `ComicDetailActivity` 章节 chip 高亮(1044) | 同上 = **在线漫画** | `Prefs.lastChapter(this, comicName, Prefs.SRC_ONLINE)` |
| `MainActivity.loadLibrary()`(2243-2247) | 从 `Downloader.rootDir` 扫描出的已下载漫画 = **本地漫画** | `Prefs.lastChapter(this, it.comic, Prefs.SRC_LOCAL)`、`progressPage(..., SRC_LOCAL)`、`progressTotal(..., SRC_LOCAL)` |
| `ReaderActivity.restoreProgress` / `restoredPage` | 按当前 `readSource()` | `Prefs.progressPage(this, comicName, chapter, readSource())` |
| `MainActivity` 本地阅读记录条目点击 | `h.source=local` → 传 `local_dir` | `ReaderActivity` 内 `readSource()=local` 自动读 `SRC_LOCAL` |
| `MainActivity` 在线阅读记录条目点击 | `OnlineReadItem` → 进 `ComicDetailActivity` | 详情页 `SRC_ONLINE` + `target_chapter_*` 匹配 |

- **根因规避铁律**：
  1. **禁止**调用无 source 的 `Prefs.lastChapter(c, comic)` / `progressPage(c, comic, ch)` / `progressTotal(...)` 作为"继续阅读"章节来源（它们默认 `SRC_LOCAL`，会误取旧本地章节）。所有续读读取必须显式传 source。
  2. `Prefs.saveProgress` 同时写旧 key（`last:<comic>`、`pg:<comic>|<chapter>`）不带 source，旧 key 只是"最后一次任意来源"的兼容值，**不是权威**；`lastChapter(c, comic, source)` 已实现"新 key 优先、旧 key 兜底"，因此在线用 `SRC_ONLINE` 既读到在线第 10 话、又兼容老数据，且绝不会串到 `last:<comic>|local`。
  3. `read_history` 中 `source=online` 的本地条目保留作兜底，但「本地阅读记录」tab 只展示 `source=local`（Q6），云端 tab 展示 `ReadHistoryStore` 缓存，二者不互相覆盖。

#### 8.2 缓存 key 命名
- 在线收藏：`online_favs:<account>`（既有）
- 云端阅读记录：`online_read_history:<account>`（新增，`Prefs.onlineReadHistoryKey`）
- 本地阅读记录：`read_history`（既有，不动）
- `<account>` 统一取 `Prefs.userName(ctx)`；账号切换/登出/401 只清当前账号云端缓存，不动本地记录。

#### 8.3 401 与失败降级
- `SyncApi.isAuthError(msg)` 判定 `401` / `登录失效` / `登录已失效` / `Login expired`；`HistorySyncApi` 复用同款逻辑。
- 401 → `ReadHistoryStore.clear(ctx, account)` + 提示重登；其它失败 → **不写缓存**，UI 保留 `ReadHistoryStore.load(ctx, account)` 上次成功结果并静默降级（弱网/离线可用）。
- 分页上限 `MAX_PAGES=5`（30×5=150 条），不做重试风暴，`requestRaw` 内置退避与域名冷却。

#### 8.4 线程与回调约定
- 所有网络在 `new Thread(new Runnable(){...}, "sync-readhistory-fetch").start()` 工作线程执行；结果通过 `new Handler(Looper.getMainLooper()).post(new Runnable(){...})` 切主线程回调。
- 回调接口 `HistorySyncApi.Callback<T>` 与 `SyncApi.Callback<T>` 同形（`onSuccess(T)` / `onFailure(String)`）。
- **禁止 Lambda / 方法引用 / AndroidX**：android.jar 无 `LambdaMetafactory`，`-source 8`，一律匿名内部类，import 仅用 `android.*` / `org.json.*` / `java.*`。

#### 8.5 其他约定
- 所有日期/时间戳：缓存 `fetchedAt` 用 `System.currentTimeMillis()`；本地历史 `time` 沿用 `MM-dd HH:mm`（`LocalStore` 既有）。
- UI 样式沿用 `HistAdapter` 行布局（封面 + 漫画名 + 章节副标题），不改动「已下载/收藏」两段。
- R4 章节匹配顺序：`last_chapter_id` 匹配 `Api.Chapter.uuid` → `last_chapter_name` 匹配 `Api.Chapter.name` → `resumeIndex()`（`SRC_ONLINE`）→ 0；任何一步失败均降级不崩溃。

### 9. Task Dependency Graph

```mermaid
graph TD
    T01["T01 基础设施<br/>Prefs + Api.browseComics + ReadHistoryStore"] --> T02["T02 同步编排<br/>HistorySyncApi"]
    T01 --> T03["T03 阅读器 & 详情 source 口径<br/>ReaderActivity + ComicDetailActivity"]
    T01 --> T04["T04 阅读记录页集成<br/>MainActivity + 编译验收"]
    T02 --> T04
    T03 --> T04
```

---

## 附：PRD Q1–Q7 架构决策（含默认建议）

| # | 问题 | 架构决策 / 默认建议 |
| --- | --- | --- |
| Q1 | 云端与本地 chapter 名映射 | **采用**：点击云端条目携带 `target_chapter_id` + `target_chapter_name` extra 进 `ComicDetailActivity`，复用其章节列表按 `uuid` → `name` → `resumeIndex()` → 0 顺序匹配，失败降级不崩溃。避免在 MainActivity 重复拉章节。 |
| Q2 | 云端无页码 | 云端记录恢复到**章节级第 1 页**；若本机 `Prefs.progressPage(comic, lastChapterName, SRC_ONLINE)` 恰好有值则用之；不做跨设备页级续读。 |
| Q3 | 离线/弱网降级 | 先渲染 `ReadHistoryStore.load(account)` 缓存秒开；失败保留上次成功缓存并显示轻提示，不影响本地记录与本地阅读；不做重试风暴（≤5 页 + 30s 节流 + 内置退避）。 |
| Q4 | 接口只读限制 | 不新增任何 POST/PUT 上报；"实时更新"落为「刷新可见 + 本地即时落盘」，云端进度由服务端在带 token 请求章节接口时自动写入。 |
| Q5 | 分页上限 | 默认 `MAX_PAGES=5`（150 条），不做"加载更多"全量翻完 1036 条（防风控）；如产品后续要求全量，再开分页入口。 |
| Q6 | 在线阅读写本地 `source=online` 记录 | 确认口径：保留 `ReaderActivity` 写 `source=online` 的 `read_history`（作兜底），但「本地阅读记录」tab **仅过滤 `source=local`**；云端 tab 展示 `ReadHistoryStore` 缓存，二者不重复展示。 |
| Q7 | 多账号切换 | 缓存 key `online_read_history:<account>` 按 `Prefs.userName` 隔离；登录成功/onResume 检测 account 变化时强制刷新为该账号数据；登出/401 仅清当前账号缓存，禁止串号。 |
