# 增量 PRD：详情页题材 Tag / 作者直达搜索，及书架列表「最新章节」展示

| 项目信息 | 内容 |
| --- | --- |
| Language | 中文 |
| 类型 | 已有 Android 项目的增量需求（纯 Java，26 个 Java 文件） |
| 入口界面 | **漫画详情页**（`ComicDetailActivity`，非全屏阅读页） |
| 原始需求 | 在漫画阅读界面获取 tag，点击 tag 跳转相同 tag 漫画搜索；点击作者搜索相同作者漫画；在「在线阅读记录 / 收藏 / 在线」列表条目显示该漫画最新章节在最近阅读下方；若模拟器测试加载很慢可不增加该功能 |
| 技术约束依据 | 主理人服务端实测 + 现有代码核验；**R3 零额外请求**（读已有字段） |

---

## 1. 产品目标（一句话）

让用户在详情页一键按「题材 tag」或「作者」发现同类漫画，并在书架在线列表中一眼看出每本漫画已更新到哪一话，且不因逐条请求详情而变慢。

---

## 2. 用户故事

1. **As a** 在详情页看到「彩色」题材 tag 的用户，**I want** 点击该 tag 直接看到所有「彩色」题材的漫画，**so that** 快速按题材扩展阅读，不必手动切到分类页再筛选。
2. **As a** 喜欢某作者（如 BIGA）的用户，**I want** 点击作者名看到该作者的全部作品，**so that** 一次性找齐同作者漫画，无需手动输入搜索词。
3. **As a** 在书架「在线阅读记录 / 收藏」中看到自己读到第 190 话的用户，**I want** 同时看到该漫画已更新到第 191 话，**so that** 判断是否有新章可追，而不用逐本点进详情页确认。

---

## 3. 需求池

### 数据与可行性口径（先对齐，避免误解）

| 项 | 结论 |
| --- | --- |
| 题材 tag 来源 | `GET /api/v3/comic2/{path_word}?in_mainland=true` → `results.comic.theme[]`（含 `name` + `path_word`）。现有 `Api.detail()` 已调此接口，仅需让 `Api.Comic` 增 `theme` 字段并在 `parseComic()` 解析，**零新增请求**。 |
| tag 结果列表 | `GET /api/v3/comics?limit=30&offset=0&ordering=-datetime_updated&theme={path_word}&top=`，实测 200。现有 `Api.browse(offset, ordering, theme, top)` 已支持 `theme`，复用分类浏览页即可。 |
| 作者结果列表 | `GET /api/v3/search/comic?q={作者名}&q_type=author&limit=30&offset=0`，实测 200，返回扁平 comic 列表（`parseComicList` 已兼容）。现有 `Api.search()` 写死 `q_type=`，需扩展支持 `q_type=author`（推荐新增 `searchByAuthor(keyword, offset)`）。 |
| **最新章节来源（决定性）** | `/member/browse/comics` 与 `/member/collect/comics` 的 **`comic` 子对象自带 `last_chapter_name`**，语义为「该漫画最新章节」（如「劍尊歸來 第191话」）；而 browse/comics **顶层** `last_chapter_name` 是「用户读到的章节」（如「第190话」）。R3 直接读嵌套 `comic.last_chapter_name`，**零额外请求**、无性能风险，故性能兜底条款不触发，R3 完整实现。 |

### 需求列表

| 编号 | 需求 | 验收标准 | 优先级 |
| --- | --- | --- | --- |
| R1 | 详情页展示题材 tag chip，点击跳转该 tag 漫画列表 | `Api.Comic` 增 `theme` 字段（`List<String[]>` 或 name/path_word 对），`parseComic()` 解析 `comic.theme[]`；`ComicDetailActivity.buildUi()` 在 status chip 同行/下方追加 theme chip，显示 `theme[].name`；点击任一 chip → 进入分类浏览页并应用 `theme=path_word` 筛选，标题显示该题材名（如「彩色」），列表按 `-datetime_updated` 排序、支持分页。无 theme 时不显示 chip 区 | P0 |
| R2 | 详情页作者名可点击 → 按作者搜索 | `buildUi()` 中「作者：{author}」TextView 设为可点击（有点击态）；点击后以作者名调用 `Api.searchByAuthor(author, offset)`（`q_type=author`），跳转到 MainActivity 搜索页展示同作者漫画，结果页标题/搜索框显示「作者：{author}」或作者名，支持分页。作者缺失（「佚名」）时不可点击、无反馈 | P0 |
| R3 | 在线阅读记录 / 收藏 / 在线列表条目显示「最新章节」，位于最近阅读下方 | ① `HistorySyncApi.parseItem` 增解析 `comic.last_chapter_name` 存入 `OnlineReadItem.comicLastChapterName`（顶层 `last_chapter_name` 仍作最近阅读，二者不可混用），并纳入 `ReadHistoryStore` 序列化；② `SyncApi.parseComic` 增解析 `comic.last_chapter_name` 存入 `OnlineFav.latestChapterName`，并纳入 `OnlineFavStore` 序列化；③ `OnlineHistAdapter` 在「最近阅读：{X}」下方加一行「最新章节：{comicLastChapterName}」；④ `FavAdapter` 在线来源卡片在作者/来源副标题下方加一行「最新：{latestChapterName}」。仅新增字段读取，**不发起任何新的详情/章节请求** | P0 |
| R4 | 数据模型与缓存兼容 | 新增字段在 `toJson/fromJson` 中容错读写；老缓存缺字段时降级为空串，不影响旧列表展示、不触发崩溃 | P1 |
| R5 | 点击反馈与空态 | tag/作者跳转结果为空时展示「没有找到相关漫画」；网络失败沿用现有重试/失败提示，不额外弹窗 | P1 |
| R6 | 全屏阅读页 tag/作者入口 | 若后续需在全屏阅读器内直达，再评估；本期仅详情页入口，不做 | P2 |

> 说明：R1、R2 均复用已有接口与页面容器，仅补解析与入口；R3 无网络开销。三条 P0 共同构成完整可交付范围，无性能兜底风险。

---

## 4. UI 交互说明

```
漫画详情页（ComicDetailActivity）
 ├─ 作者行：作者：BIGA  ← 可点击（下划线/主题色 + 按下高亮），点击 → 同作者搜索页
 └─ chips 区：[ 連載中 ] [ 彩色 ] [ 热血 ] …   ← status chip 后追加 theme chip
                 ↑ 可点击，按下高亮，点击 → 分类浏览页(theme=path_word)

跳转结果页：
 ├─ tag → 分类浏览页，顶部题材筛选选中对应 theme，标题「{theme.name}」或页内高亮
 └─ 作者 → 搜索页，搜索框/标题显示作者名，列表为 q_type=author 结果

书架列表条目：
 ├─ 阅读记录 › 在线（OnlineHistAdapter）
 │   封面 | 漫画名
 │        最近阅读：劍尊歸來 第190话          ← 现有
 │        最新章节：劍尊歸來 第191话          ← 新增，位于上一行下方
 │                                   [云端]
 └─ 收藏（FavAdapter，仅在线来源卡片）
     封面
     剑尊归来
     作者 · 云端                              ← 现有副标题
     最新：劍尊歸來 第191话                   ← 新增，位于副标题下方
```

- **theme chip 样式**：沿用 `chip()` 的圆角胶囊风格（与 status chip 一致，`#EEE9FF` 底 + `Ui.PRIMARY` 字），可点击 chip 增加轻微按下态（如按下变深/透明度）以暗示可点；chip 过多时横向换行或仅在第一行展示前若干个（建议 ≤ 4 个），不撑破布局。
- **作者点击反馈**：文字用主题色 `Ui.PRIMARY` 或加下划线，点击立即跳转；不可点击时（「佚名」）保持普通 `Ui.TEXT2` 灰色。
- **最新章节位置与样式**：紧跟「最近阅读」下方，作为第二行副标题；用比「最近阅读」更浅/次要的颜色（如 `Ui.TEXT2` 淡色，字号 11–12sp）或加「最新」前缀区分，避免与「最近阅读」混淆；单行省略（`setMaxLines(1)` + ellipsize），不撑高行布局。
- 不改动「已下载」段与「阅读记录 › 本地」段。

---

## 5. 边界与待确认

| # | 问题 | 说明 / 建议 |
| --- | --- | --- |
| Q1 | theme / author 缺失或为空 | `comic.theme[]` 为空 → 不渲染 theme chip；`author` 为空或「佚名」→ 作者名不可点击、不发起搜索。均不崩溃、不请求。 |
| Q2 | 多作者与作者名繁简 | 现有 `Api.Comic.author` 是 `author[]` 拼接后的显示串；`q_type=author` 按名称匹配，多作者时建议用**首作者名**搜索以贴合服务端作者记录。接口不支持按 `author.path_word` 精确检索（实测按 `q` 名称匹配），繁简差异可能导致命中数不同，属服务端行为，客户端按详情页展示名直传即可。 |
| Q3 | theme 名称与分类页筛选值不一致 | 分类页 `browseThemeRow` 的筛选列表来自 `/h5/filterIndex/comic/tags?type=1`，其 `path_word` 与 `comic2` 的 `theme[].path_word` 预期一致（如 COLOR）；若某详情页 theme 未出现在分类页列表中，仍可用 `Api.browse(theme=path_word)` 直接取列表，不依赖分类页筛选 chip 选中态。 |
| Q4 | 最新章节字段缺失降级 | `comic.last_chapter_name` 为空/缺失（如老缓存、扁平对象无 comic 包装、本地收藏无服务端字段）→ 隐藏「最新章节」行，仅保留原「最近阅读」行，不显示空标签、不报错。 |
| Q5 | 无网络 / 风控 210 降级 | tag/作者跳转使用现有请求与失败提示，无网络时提示重试；R3 完全读本地缓存/已加载字段，无网络不影响展示，不新增请求、不触发风控。 |
| Q6 | 「在线」列表覆盖范围确认 | 本 PRD 将 R3 范围定为「阅读记录 › 在线」与「收藏」中的**在线来源**条目（数据源分别为 browse/comics、collect/comics 的 `comic.last_chapter_name`）。「收藏」中纯本地来源条目无服务端最新章节字段，按 Q4 隐藏该行。若产品期望本地收藏也显示最新章节，需逐条请求详情，会重新引入慢加载，建议不做。 |
| Q7 | 缓存刷新时机 | 在线列表最新章节随现有云端记录刷新（进入列表 / `onResume` 静默刷新）自动更新；无需为 R3 单独增加刷新逻辑。 |

---

## 6. 接口限制诚实标注

- `GET /api/v3/comic2/{path_word}?in_mainland=true`：只读，返回 `results.comic.theme[]`（`name` + `path_word`）、`author[]`、`status`；可零新增请求解析出题材 tag。
- `GET /api/v3/comics?...&theme={path_word}`：只读，实测 200（COLOR 19713 条、aiqing 12182 条），现有 `Api.browse` 已支持。
- `GET /api/v3/search/comic?q={作者名}&q_type=author&...`：只读，实测 200（kim keyboard 107 条），返回扁平 comic 对象，`parseComicList` 已兼容；需扩展 `Api.search` 支持 `q_type=author`。
- `GET /api/v3/member/browse/comics`、`/member/collect/comics`：只读，需 token + Web 头；最新章节取 **`comic.last_chapter_name`**，与 browse/comics 顶层“用户读到章节”语义不同，**不可混用**。
- 三条 P0 均可基于现有只读接口与现有页面容器实现，**无新增服务端接口、无逐条详情请求**，性能兜底条款不触发。
