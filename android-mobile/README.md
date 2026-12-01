# 拷贝漫画 Android（移动端）

把桌面端 `copymanga_app.py`（Python/tkinter）的核心能力迁移为**原生 Android 应用**，
界面按手机使用习惯重做（底部导航、触摸目标 ≥48dp、竖向滑动阅读、长列表分页加载）。

- **包名**：`com.copymanga.mobile`
- **当前版本**：1.3（versionCode 4）
- **minSdk**：21（Android 5.0+） / **targetSdk**：34
- **技术栈**：纯 Java + Android Framework（无 AndroidX / 无 Gradle），APK 约 105 KB

---

## 功能对照（桌面端 → 移动端）

| 桌面端 | 移动端实现 |
|---|---|
| 发现页三 Tab（最新 / 推荐 / 排行榜） | 底部「发现」Tab + 顶部三个分类 Tab |
| 排行榜 **男频 / 女频** | 排行榜下两级切换：**频道（男频/女频）× 周期（日榜/周榜/月榜）**，列表带名次徽标（前三金/银/铜） |
| 搜索页 | 底部「搜索」Tab，输入法回车即搜，结果分页 |
| 漫画详情 + 章节列表 | `ComicDetailActivity`（v1.3 重做）：白色封面卡（封面/作者/继续阅读/下载全部）+ **两列圆角章节胶囊** + 「▾ 显示全部 (N)」展开收起 + ✓ 已下载 / ▶ 当前进度标记 + 右上角 ★ 收藏 |
| 章节异步下载 | `Downloader` 串行队列，按真实页序写入 `0000.webp…` |
| 下载队列可视化 | 底部「下载」Tab：每任务 **进度条 + 百分比 + 已下/总数**，顶部汇总「进行中 / 已完成 / 总体 %」，可清空已完成 |
| 本地库存（书架） | 底部「书架」Tab 改为**三栏**：已下载（两列封面墙 + 阅读进度角标）/ 收藏（★ 本地收藏）/ 阅读记录（自动记录「漫画·章节·页码」，点击可回到该章） |
| 本地收藏（桌面端「我的」页） | 详情页右上角 ★ 收藏 → 书架「收藏」栏，持久化在 SharedPreferences |
| 全功能阅读器 | `ReaderActivity`（v1.2 重做视觉）：深色画布 + **悬浮圆角工具栏**（返回圆钮/标题/页码胶囊）+ **底部进度条与章节切换**，图片按原比例铺满宽度，单击显隐工具栏并 4 秒自动隐藏，仍保留阅读进度记录与恢复 |
| 设置（API / 画质） | 底部「设置」Tab：**API 域名选择 + 自定义 API 添加/删除 + ⚡ 测速**、高清画质、下载目录、清空缓存 |

**业务逻辑与桌面端一致**：

- 同一套 Web API 端点：`/comics`（最新）、`/recs?pos=3200102`（推荐）、`/ranks?date_type=day|week|month`（排行榜）、`/search/comic`、`/comic2/{pw}`、`/comic/{pw}/group/{g}/chapters`、`/comic/{pw}/chapter2/{uuid}`
- 同一套请求头（`platform=1`、`version=2025.08.15`、`webp=1`、`region=1`、`UA=COPY/3.0.0`）
- 同一套**图片页序算法**：index 完整排列 → 按 index；否则按 URL 内上传时间戳升序；异常则保持原序
- 同一套多域名回退，内置 4 个域名 + 用户自定义域名
- **API 测速**与桌面端同算法：每域名预热一次后测「章节列表 → 章节内容 → 下载第 1 张图」，
  得分 = 列表×0.30 + 内容×0.45 + 图片×0.25，评级 极快/快/一般/慢，支持一键应用最快域名

---

## 目录结构

```
android-mobile/
├── AndroidManifest.xml
├── build.sh                        # 一键构建（aapt2 → javac → d8 → zipalign → apksigner）
├── keystore.jks                    # 调试签名（storepass/keypass: copymanga）
├── CopyMangaMobile_1.1.apk         # 构建产物
├── res/                            # 图标、颜色主题、形状 drawable
├── screenshots/                    # MuMu 模拟器实测截图
└── src/com/copymanga/mobile/
    ├── Api.java                    # 网络层 + 页序算法 + 多域名回退
    ├── ImgLoader.java              # 图片内存/磁盘缓存 + 并发加载（支持 file:）
    ├── Downloader.java             # 下载队列（进度回调）
    ├── Prefs.java                  # 设置 + 自定义 API + 阅读进度持久化
    ├── Ui.java                     # dp/sp、圆角、常用控件
    ├── ComicAdapter.java           # 漫画列表适配器
    ├── MainActivity.java           # 底部导航 5 页
    ├── ComicDetailActivity.java    # 详情 + 章节列表 + 下载
    ├── ReaderActivity.java         # 阅读器（在线 / 本地，含进度恢复）
    └── SpeedTestActivity.java      # API 测速
```

---

## 构建

环境：JDK 17 + Android SDK（build-tools 34.0.0、platform android-34）

```bash
cd android-mobile
bash build.sh
# 产物：CopyMangaMobile_1.0.apk（脚本内版本号会随 manifest 更新）
```

## 安装 / 测试

```bash
adb connect 127.0.0.1:16384        # MuMu 模拟器
adb install -r CopyMangaMobile_1.1.apk
adb shell am start -n com.copymanga.mobile/.MainActivity
```

### MuMu 实测结果（Android 15 / 1080×1920，v1.1）

| 功能 | 结果 | 截图 |
|---|---|---|
| 发现 → 最新 / 推荐 / 排行榜（日·周·月） | ✅ 三 Tab 均返回真实数据、可滚动分页 | `01_discover_newest.png` `02_discover_rank.png` |
| 书架封面墙（两列 + 封面 + 进度「继续：第01卷 1/193」） | ✅ | `03_library_grid.png` |
| 下载队列可视化（进度条 15% 3/20 + 汇总） | ✅ | `04_download.png` |
| API 测速（4 域名实测 + 评级 + 推荐最快） | ✅ 最快 api.copy4000.com（0.84） | `05_api_speedtest.png` |
| 设置：API 选择 / 添加自定义 / 删除 / 测速入口 | ✅ | `06_settings_api.png` |
| 阅读器进度恢复（本地 1/193 定位） | ✅ | `07_reader_resume.png` |
| 全程无崩溃 | ✅ logcat FATAL = 0 | — |

---

## v1.2 本次变更

1. **排行榜男频 / 女频**（桌面端与移动端一致）
   - 接口：优先 `/ranks?type=male|female&date_type=day|week|month`
   - 回退：网页排行榜 `/rank?type=...&table=...`（桌面端 curl / 移动端 HttpURLConnection + WebView），
     **多镜像轮询**：`www.copy20.com → copy20.com → www.2026copy.com → www.copy4000.com`
   - 列表带名次徽标：桌面端 `#` 列前三金/银/铜配色；移动端圆形徽标（前三金/银/铜，其余灰）
2. **移动端阅读页重做**：深色背景、悬浮工具栏、底部进度条与上一章/下一章、按比例全宽显示、工具栏自动隐藏

---

## 已知限制 / 后续可做

1. 阅读器为竖向连续模式，可加「单页翻页 + 左右点击」模式
2. 下载为串行（桌面端并发 3）；暂无断点续传 UI 与暂停/继续
3. 书架封面取本地首章首图，未做线上封面下载
4. 未适配横屏/平板分栏
5. 桌面端 `android/`（KivyMD 旧方案）保留未动，本目录是新的原生实现

> 免责声明：仅个人学习研究使用，与拷贝漫画官方无关。所有数据仅保存在本机。

---

## v1.3 本次变更

1. **修复点击跳错漫画**：书架两列封面墙之前按整行取左侧索引，点右侧卡片会打开左边那本。现在每张卡片独立绑定点击（点「社長與酒」不会再跳到「火影忍者」）。
2. **排行榜性能**：4 个网页镜像**并行**抓取（谁快用谁）、记住上次可用域名、10 分钟内存缓存、请求时序号丢弃过期结果 → 频道切换 ≈170ms。
3. **章节明细页重做**：两列圆角胶囊 + 「▾ 显示全部 (N)」/「▴ 收起」、✓ 已下载、▶ 当前进度；顶部白色封面卡 + 「继续阅读 / 下载全部」；右上角 ★ 收藏。
4. **本地收藏 + 阅读记录**：书架页三栏（已下载 / 收藏 / 阅读记录）；阅读器进入与退出时自动写入记录，长按可删除单条。
5. 修复：历史列表复用 footer 导致的 NPE、`ImgLoader.load` 空指针、排行榜请求期间切换频道导致数据错位。
