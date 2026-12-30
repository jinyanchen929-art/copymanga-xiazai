# QA 验证报告：详情页题材 Tag / 作者直达搜索 + 书架在线列表「最新章节」

| 项目 | 内容 |
| --- | --- |
| 验证对象 | `CopyMangaMobile_2.3.apk`（214133 字节，11:10 编译成功） |
| 代码基线 | `android-mobile/src/com/copymanga/mobile/`（27 个 Java 文件；本次仅修改 7 个，零新增文件） |
| 依据 | `prd_tagauthor_increment.md`、`design_tagauthor_increment.md`（T01-T08 / 1.2 架构发现 / PRD R1-R5） |
| 新增测试 | `test_mobile_v35.py`（静态断言 + 逻辑仿真） |
| 角色 | 严过关（Yan）· QA 工程师 |
| 结论 | **全部通过，无需转工程师修复源码 Bug** |

---

## 1. 新增测试：`test_mobile_v35.py`

**结果：116 通过 / 0 失败（共 116，100%）**

覆盖分组：
- **T01 Api.java（24 项）**：`Comic.theme` 为 `List<String[]>`；`parseComic` 解析 `theme[]` name/path_word 并跳过空值；`COMIC2_CACHE`（ConcurrentHashMap + 60s TTL）使 `detail(pw)` 命中缓存零 HTTP、`chapterGroups` 复用 `/comic2` 响应写缓存；`searchByAuthor` 请求 `q_type=author`（URL 编码 + null 安全）；含 COMIC2_CACHE 命中/未命中/过期/theme 解析逻辑仿真。
- **T02/T03 ComicDetailActivity.java（22 项）**：`onCreate` 调 `loadDetailAsync()`；回写 `themes`/`author` 后 `rebuildHero()` 原位替换不叠加；作者行可点击（`Ui.PRIMARY`+下划线+点击态，「佚名」不可点）；theme chip ≤4、按下态、无 theme 不渲染；`goThemeBrowse`/`goAuthorSearch` 构造 Intent extra 契约与 `CLEAR_TOP|SINGLE_TOP`。
- **T04/T05 MainActivity.java（32 项）**：`consumeIntent()` + `onNewIntent` + `onCreate` 双入口；`browseThemePathOverride` 首发筛选；`applyPendingBrowseTheme` 按 path_word 匹配或合成 chip（Q3）；`searchAuthorMode` 按模式调用 `searchByAuthor`/`search`、手动编辑/IME/搜索按钮清除模式；`-datetime_updated` 排序、分页、空态「没有找到相关漫画」；含 Intent extra 契约与 pending theme 匹配/合成仿真。
- **T06/T07 R3 字段严格二分（25 项，重点核查）**：`OnlineReadItem.comicLastChapterName`、`OnlineFav/FavItem.latestChapterName` 及 `toJson/fromJson` 容错；`HistorySyncApi.parseItem` 与 `SyncApi.parseComic` 新增字段**仅从嵌套 `comicObj` 解析，无 `if (c == null) c = o` 顶层/扁平兜底**；含真实结构仿真（顶层「第190话」vs 嵌套「第191话」）、无 comic 包装留空仿真、老缓存缺字段降级空串仿真。
- **T08 两个 Adapter（9 项）**：`OnlineHistAdapter`「最新章节：」行、`FavAdapter` 在线卡片「最新：」行；淡色单行省略、空值 GONE、本地来源不显示、零新增请求。
- **全局约束（5 项）**：7 文件无 Lambda、无 AndroidX、零新增 Java 文件、Manifest 未新增 Activity、APK 产物存在。

**测试代码自查修正（QA 自行修复，非源码 Bug）**：
1. 初版断言「Java 源文件 26 个」为过时基线——v34 已新增 `ReadHistoryStore.java` + `HistorySyncApi.java`，实际基线 27 个，`git status` 确认本次仅 7 个 `M` 无新增 `.java`，已修正为 27。
2. 初版若干方法体截取签名写错（如 `parseItem` 为 `private static`、`OnlineHistAdapter`/`FavAdapter` 为包内 `class`），以及 COMIC2_CACHE 过期仿真时间戳取值错误，均属测试脚本自身问题，已修正后全绿。

---

## 2. 回归测试

| 脚本 | 通过 / 总数 | 通过率 | 判定 |
| --- | --- | --- | --- |
| `test_mobile_release.py` | 25 / 25 | 100% | 通过 |
| `test_mobile_v34.py` | 146 / 146 | 100% | 通过 |
| `test_mobile_v33.py` | 27 / 27 | 100% | 通过 |
| `test_mobile_v32.py` | 31 / 31 | 100% | 通过 |
| `test_mobile_auth_v31.py` | 35 / 35 | 100% | 通过 |
| `test_mobile_bg_v30.py` | 34 / 34 | 100% | 通过 |
| **合计** | **298 / 298** | **100%** | **无失败项，无需判定归属** |

---

## 3. MuMu 模拟器实测

环境：MuMu `nx_main`（`MuMuManager.exe sh -v 0 -c "..."`），已登录 `woshicjy`，默认线路 `拷贝漫画·国内`（`api.copy4000.com`），代理出口可通。安装前已备份 `copymanga.xml` 至 `/mnt/shared/MuMuShared/qa_v35_prefs_backup.xml`（162861 字节）。

| # | 验证项 | 客观证据 | 结论 |
| --- | --- | --- | --- |
| 1 | 安装与零崩溃 | `pm install -r '/mnt/shared/MuMuShared/cm_v35.apk'` → `Success: streamed 214133 bytes`；启动后及全流程交互后 `logcat -b crash -d \| grep -c copymanga` = **0**；无 `FATAL EXCEPTION` / `ANR` | **通过** |
| 2 | R3 云端阅读记录 `comicLastChapterName` | 启动后导出 `online_read_history:woshicjy`（150 条，`fetchedAt=1798600577848`）：`lastChapterName` 非空 150 条、`comicLastChapterName` 非空 150 条、**二者不同 133 条**；专项「劍尊歸來」顶层最近阅读 **第190话** vs 嵌套最新章节 **第191话** | **通过（严格二分正确，无顶层兜底污染）** |
| 3 | R3 收藏 `latestChapterName` | `online_favs:woshicjy`（150 条，`fetchedAt=1798600579789`）：`latestChapterName` 非空 **150 条**，`lastChapterName` 全空（收藏不误取顶层） | **通过** |
| 4 | 详情页 theme / 作者 | `am start -n .../.ComicDetailActivity --es pw jianzhunguilai --es author BIGA`：截图确认作者行「作者：BIGA」蓝色下划线（可点击态），theme chip 3 个「重生 / 冒險 / 武俠」（≤4、胶囊、按下态），status chip 独立；`dumpsys activity top` 视图层级显示作者行与 chip 为 `VFED..C..`（clickable）。两次进入详情页均正常渲染、无崩溃 | **通过**（COMIC2_CACHE 命中零 HTTP 由静态断言 + 逻辑仿真覆盖，未抓包量化 HTTP 次数） |
| 5 | R1 tag 点击 → 分类页 theme 筛选 | 点击「重生」chip → 进入分类页，标题「重生」，「最近更新」(-datetime_updated) 选中，列表为重生题材结果（天才獵人的清掃生活、0歲開始當巨星、稀里糊塗異世重生） | **通过** |
| 6 | R2 作者点击 → `q_type=author` 搜索 | 点击「作者：BIGA」→ 搜索页搜索框「BIGA」，返回同作者结果（劍尊歸來 / BIGA、怠尊秘史 / kim ggulbal / BIGA / REDHOOK） | **通过** |
| 7 | R3 UI：在线阅读记录 | 截图「阅读记录 › 在线」：「劍尊歸來」最近阅读：**第190话** / 最新章节：**第191话**；「腦洞學生會」第73话 / 第195话；「戰姬求生記」49話 / 2026聖誕賀圖 | **通过** |
| 8 | R3 UI：收藏卡片「最新：」 | 截图「收藏」：「戀上鄰家的大姐姐」藤近小梅 · 云端 / **最新：最終話機翻**；「比太陽更耀眼的星星」河原和音 · 云端 / **最新：第61話** | **通过** |
| 9 | 登录态恢复 | `am force-stop` 后将备份 `copymanga.xml` 还原（恢复至 162861 字节），并清理共享文件夹内测试临时文件 | **通过** |

---

## 4. 发现的问题（均非本次增量源码 Bug，不阻断交付）

1. **详情页 status chip 显示原始 JSON 文本**：首次进入「劍尊歸來」详情页时 status chip 显示 `{"value":0,"display":"連載中"}`（服务端 `status` 字段在该响应中为对象/JSON 字符串，现有 `Api.parseComic` 用 `optString` 直取）。属既有代码对 status 字段的展示口径，非本次增量引入，不影响 theme/作者/R3；如需优化可另立需求。
2. **分类页合成 chip 位于横向滚动行末尾**：点击「重生」后标题与筛选结果均正确，但按 Q3 决策合成的「重生」chip 追加在题材 chip 行尾部（首屏可见区之外），视觉上未高亮可见；属已知设计取舍，非功能缺陷。
3. **测试环境注意**：MuMu `screencap` 偶发帧缓冲延迟（切换 tab 后截图可能滞后一帧），已通过 `dumpsys activity top` 视图层级 + 重启应用交叉验证确认。

---

## 5. 路由判定

- **源码有 Bug**：无。
- **测试代码有 Bug**：`test_mobile_v35.py` 初版 2 类断言/仿真问题，已由 QA 自行修复并说明，最终全绿。
- **最终判定**：**全部通过 → 报告成功（NoOne）**，无需转工程师修复。三条 P0（R1 tag 直达、R2 作者直达、R3 最新章节）及 R4/R5 均已在 MuMu 模拟器实测达成，R3 字段严格二分经真实云端数据（150+150 条）与 UI 双重印证，回归 298/298 无退化。

---

## 6. 补充复测：status 解析修复（针对第 4 节问题 1）

工程师修复 `Api.parseComic()` 的 status 解析（对象 / JSON 字符串取 `display`，普通字符串兜底），11:28:06 重编译 `CopyMangaMobile_2.3.apk`（214133 B）。QA 复测结论：

| 项 | 内容 | 结论 |
| --- | --- | --- |
| 静态断言 + 仿真 | `test_mobile_v35.py` 追加 3 条静态断言（status 对象取 display / JSON 字符串取 display / 普通字符串与解析异常兜底）+ 3 条逻辑仿真（对象 `{"value":0,"display":"連載中"}`→連載中、JSON 字符串→連載中、普通字符串「已完結」→已完結）；全量 **122 通过 / 0 失败** | **通过** |
| MuMu 实测 | `pm install -r '/mnt/shared/MuMuShared/cm_v35_status.apk'` 成功；`am force-stop` 后 `am start -n .../.ComicDetailActivity --es pw jianzhunguilai --es author BIGA`，等待 12s 截图：status chip 显示 **「連載中」**（既非「0」亦非原始 JSON），作者行「作者：BIGA」蓝色下划线与 theme chip「重生 / 冒險 / 武俠」保持正常；`logcat -b crash -d \| grep -c copymanga` = **0**，无 FATAL | **通过** |
| 清理 | 已删除临时 APK 与截图，登录态未改动 | **通过** |

**第 4 节问题 1 已关闭**；路由判定维持 **NoOne（全部通过，无需转派）**。
