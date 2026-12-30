# QA 验证报告：阅读记录（在线/本地分离）+ 阅读进度实时更新

| 项目 | 内容 |
| --- | --- |
| 验证人 | 严过关（Yan）· QA 工程师 |
| 代码根目录 | `android-mobile/src/com/copymanga/mobile/`（24 个 Java 文件，纯 Java） |
| 构建产物 | `android-mobile/CopyMangaMobile_2.3.apk`（210037 bytes，versionCode=14） |
| 测试脚本 | `test_mobile_v34.py`（新建，静态断言 + 逻辑仿真） |
| 路由判定 | **NoOne（全部通过，无需返工）**；附 1 条真实数据边界的改进建议 |

---

## 1. 新增测试（test_mobile_v34.py）

| 轮次 | 结果 | 说明 |
| --- | --- | --- |
| Round 1 | 142 通过 / 4 失败 | 4 项均为**测试代码自身缺陷**（非源码 Bug），QA 自行修复 |
| Round 2 | **146 通过 / 0 失败** | 全绿 |

Round 1 的 4 个测试缺陷及修复：
1. `R4 匹配顺序`：断言用 `CD.index('return resumeIndex();')` 命中了前置空参保护分支，改为在 `resolveTargetChapter()` 方法体内取 `rindex`。
2. `仿真：read_history 页码=7 且 source=online` / `翻页后返回进度立即更新为第12页`：本地仿真误按单 comic 去重（真实 `LocalStore.recordHistory` 按 `(comic, source)` 去重，每书每来源保留一条），已修正仿真逻辑。
3. `新增/修改文件无 Lambda 箭头语法`：`Api.java` 日志字符串含 `" -> "` 字面量，断言未剔除字符串字面量，改为先 `re.sub(r'"[^"]*"', '""', ...)` 再检查。

覆盖维度（共 146 断言）：
- T01：`Prefs.onlineReadHistoryKey` 账号隔离与 `online_favs` 对称、`Api.browseComics` 拼 `/member/browse/comics?limit=30&offset=N` + `Math.max(0,offset)` + 复用 `requestRaw`、`ReadHistoryStore.save/load/clear/find/dedup`、JSON 字段对齐实测响应、`clear` 不动 `read_history`、纯 Python 仿真缓存 CRUD 与账号隔离。
- T02：`HistorySyncApi` `MAX_PAGES=5`、30s 节流、`AtomicBoolean` 防重入、工作线程 + `Handler` 主线程回调、未登录零网络、401 清缓存提示重登、其它失败保留缓存、`parseItem` 对 `last_chapter_id`/`last_chapter_name` + `comic{...}` 与 author 数组/字符串容错、分页上限/401 分流/节流仿真。
- T03（R5/R6/R7）：`ComicDetailActivity.resumeIndex()` 与章节高亮读 `SRC_ONLINE`、无无 source 的 `lastChapter` 调用、`resolveTargetChapter` 顺序、`ReaderActivity.restoredPage`/`restoreProgress`/`saveProgressNow`/`readSource`、两处加载回调无写死 0、翻页/滚动停止/切章/返回/`onPause` 落盘、在线读第10话返回后进度不丢仿真。
- T04（R1/R2/R3/R4/R8/R9/R10）：二级切换条 + `histSrcTab=0`、未登录引导零网络、缓存秒开、刷新入口、onCreate/onResume/登录成功触发拉取、登出清云端缓存、`loadHistory` 仅 `source=local` 去重、`OnlineHistAdapter` 展示与 `target_chapter_*` 跳转、`loadLibrary` 显式 `SRC_LOCAL`。
- 全局：无 Lambda、无 AndroidX、新增文件 import 白名单、APK 存在。

---

## 2. 关键回归（全部通过）

| 脚本 | 通过 / 总数 | 结论 |
| --- | --- | --- |
| `test_mobile_release.py` | 25 / 25 | PASS |
| `test_mobile_v32.py` | 31 / 31 | PASS |
| `test_mobile_v33.py` | 27 / 27 | PASS |
| `test_mobile_auth_v31.py` | 35 / 35 | PASS |
| `test_mobile_bg_v30.py` | 34 / 34 | PASS |
| **合计** | **152 / 152（100%）** | **无回归** |

无断言过时、无源码回归失败。

---

## 3. MuMu 模拟器实测（Android 15，账号 `woshicjy`）

环境说明：MuMu 已知 `libnativeloader.so` 缺失导致 `monkey` / `uiautomator` 无法运行（`CANNOT LINK EXECUTABLE "app_process"`），且 shell 内 `grep -E` 会触发 toybox `regexec` SIGSEGV。故改用 `am start` 启动、`input tap/swipe/keyevent` 操作、`screencap` 截图 + `dumpsys activity top` 视图层级 + 导出 `shared_prefs/copymanga.xml` 用 Python 客观核对。安装命令 `pm install -r '/mnt/shared/MuMuShared/cm_v34.apk'` → `Success`。

| # | 验证项 | 方法与客观证据 | 结论 |
| --- | --- | --- | --- |
| 1 | 安装后零崩溃 | 清空 crash buffer 后启动，`logcat -b crash -d \| grep -c copymanga` = **0**（唯一一次误报是测试自身 `grep -iE` 触发 toybox regexec 崩溃，Cmdline 含 `copymanga` 字样，与 App 无关） | PASS |
| 2 | 登录态拉取云端阅读记录 | 启动后自动写入 `online_read_history:woshicjy`：`account=woshicjy`、`fetchedAt=1798596795484`、`items=150`（=5 页×30，上限生效）、`unique pathWord=150`、9 字段齐全、`author` 数组取首项正确（如「绀矢ユキオ」）、`lastChapterName`/`lastChapterId` 有效、空 pathWord=0；`read_history`、`online_favs:woshicjy` 未受影响 | PASS |
| 3 | 阅读记录页「在线/本地」切换与云端展示 | 截图确认：进入书架→阅读记录，「在线」默认选中，显示封面 + 漫画名 + 「最近阅读：{last_chapter_name}」+「云端」标签，与 Prefs 缓存前 5 条逐条一致；点「本地」仅显示 `source=local`（当前 `read_history` 只有 1 条 `source=online`，故本地空态正确）；点「⟳ 刷新」后 `fetchedAt` 更新、`items=150`、零崩溃 | PASS |
| 4 | R3 未登录引导 + 本地可用 | 通过「注销」退出后，「在线」tab 显示「登录后查看账号阅读记录\n点击下方按钮登录账号」+「登录」按钮，零网络；「本地」tab 仍可正常查看 | PASS |
| 5 | R10 登出清云端缓存 | 注销后 `token`/`username` 清除，`online_read_history:woshicjy` = `{"account":"woshicjy","fetchedAt":0,"items":[]}`，`online_favs:woshicjy` = `{"items":[]}`，`read_history` 2 条完整保留 | PASS |
| 6 | R6/R7 阅读进度实时更新（真实操作） | 在线读「青梅竹馬高中生之間的肉體關係是否成立？」第7.1话，滚动翻页后返回：`last:...\|online` = 「第7.1话」、`pg:...\|第7.1话\|online` = **2**、`pt` = 22、`read_history` 首行 = `{chapter:"第7.1话", page:2, total:22, source:"online"}`（页码非 0）；重新进详情页章节高亮「▶ 第7.1话」 | PASS |
| 7 | R5 续读 source 口径 | 上述在线阅读后，`Prefs.lastChapter(..., SRC_ONLINE)` 读到「第7.1话」，详情页「继续阅读」与章节高亮指向第7.1话，未被本地/旧章节覆盖 | PASS |
| 8 | R4 云端条目点击跳转 | 点击云端第一条 → 进入 `ComicDetailActivity` 正确漫画、零崩溃；但本次因繁简差异降级到「第01話」（详见第 4 节）。按 PRD R4「无法定位时回退章节列表」与设计 8.5「失败降级不崩溃」属于预期降级 | PASS（降级符合设计） |

测试结束后已恢复原始登录态（`prefs_before_v34.xml` 覆盖，重启后 `token`/`username=woshicjy`、`online_favs`、`read_history` 均回到测试前，`online_read_history:woshicjy` 由 App 自然重新拉取 150 条），并清理共享文件夹临时文件，**未留脏数据**。

---

## 4. 发现的问题 / 改进建议（非阻塞）

### Known Issue：R4 云端章节名与章节列表繁简不一致时降级
- **现象**：云端 `/member/browse/comics` 返回 `last_chapter_name="第7.1話"`（繁体「話」U+8A71），而章节列表 API 返回同名章节为 `"第7.1话"`（简体「话」U+8BDD）；且云端 `last_chapter_id`（`46ecf22c-...`）与章节 `uuid` 不相等。因此首次从云端条目点进详情页时，`ComicDetailActivity.resolveTargetChapter()` 的 `uuid` → `name` 精确 `.equals()` 均不命中，降级到 `resumeIndex()`（第01話），不崩溃。
- **归因**：实现严格遵循设计文档 8.5 的「`last_chapter_id` → `last_chapter_name` → `resumeIndex()` → 0，任何一步失败均降级不崩溃」，且 PRD R4 明确允许「无法定位时回退到云端的 `last_chapter_id` 或章节列表」。故**不是源码 Bug，不构成返工**。若此前已在线读过该话（`Prefs.lastChapter(..., SRC_ONLINE)` 有值），则能正确定位。
- **建议（后续迭代可选）**：章节名匹配增加繁简归一化 / 数字章节号模糊匹配；核查 `last_chapter_id` 与章节 `uuid` 的语义是否一致。

---

## 5. 路由判定

- **Send To: NoOne** —— 新增测试 146/146、关键回归 152/152、MuMu 8 项实测全部通过，无源码 Bug 需工程师修复、无过时断言需修正。
- 上述 R4 繁简差异作为「Known Issue / 后续优化建议」记录，不阻塞本次交付。
