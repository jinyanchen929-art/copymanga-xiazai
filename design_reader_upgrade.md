# 增量系统设计 + 任务分解：CopyManga 阅读器大升级（手势 / 缩放 / 多模式 / 平板 / 进度条 / 护眼）

| 项目 | 内容 |
| --- | --- |
| 依据 | `prd_reader_upgrade.md`（P0 全部 + P1 关键项 R5.4/R5.5）+ 主理人源码调研（已逐文件核查） |
| 代码根目录 | `android-mobile/src/com/copymanga/mobile/`（27 个 Java 文件，纯 Java + 原生 View） |
| 构建约束 | `-source 8 -target 8 -bootclasspath android-34/android.jar`，**无 LambdaMetafactory / 无 AndroidX → 一律匿名内部类**，禁用 `->` / 方法引用 / Stream / `java.util.function`（`test_mobile_v34.py` 有 `'->' not in RA` 断言） |
| 构建命令 | `cd C:\Users\19852\WorkBuddy\2026-07-01-13-04-33\android-mobile && rm -rf out_* && timeout 500 bash build_noclean.sh` → `CopyMangaMobile_2.3.apk` |
| 角色 | 高见远（Gao）· 架构师 |

---

## Part A：系统设计

### 1. 实现方案与最小变更策略

#### 1.1 核心结论：**零新增 Java 文件，仅扩展 3 个现有 Java 类 + 1 个可选资源**

| 需求 | 落地载体 | 新增文件 | 关键手法 |
| --- | --- | --- | --- |
| **R1** 可拖动 SeekBar + "12/180" | `ReaderActivity` | 0 | `ProgressBar` → `SeekBar`；轨道/拇指用 `GradientDrawable`+`ClipDrawable`+`LayerDrawable` **代码构造**，不新增 drawable XML；SeekBar 绑定**图索引** |
| **R2** 亮度 + 护眼暖色 + 持久化 | `ReaderActivity` + `Prefs` | 0 | 在 `center` 容器内追加 2 个纯色 `View` 蒙版（位于 `pager`/`scrollList` 之上、`topBar`/`bottomBar` 之下）；不重绘 Bitmap、不改系统亮度 |
| **R3** 三分区 + 四态分离状态机 | `PagerView` + `ReaderActivity` | 0 | 在 `PagerView.onTouchEvent` 上叠加 `ScaleGestureDetector` + `GestureDetector` + 4 态枚举；**保留** `ignoreUntil`/`lastTapAt`/`firstShown`/`settle()`/`turn()` 全部逻辑 |
| **R4** 三种缩放 + 双击 + 捏合 | `PagerView` + `ImgLoader` + `Prefs` | 0 | 缩放矩阵作用于**单页 ImageView**（`ScaleType.MATRIX` + `setImageMatrix`），非 `PagerView` 整体；`ImgLoader` 增一个带尺寸回调与 reqWidth 的重载 |
| **R5** 四模式 + 双页跨页 | `Prefs` + `PagerView` + `ReaderActivity` | 0 | `PagerView` 引入 `Slot` 槽位游标模型；`pages` 仍与 URL 1:1（`getCurrent()` 恒为图索引）；双页排版 = 槽位表驱动 |
| **R6** 横竖屏适配 | `ReaderActivity` + `Ui` | 0 | Manifest **已声明** `configChanges="orientation\|screenSize\|keyboardHidden"` → 免重建；重写 `onConfigurationChanged` 落盘+重算模式+重排双页；复用 `Ui.useWideLayout()` |

> **AndroidManifest.xml 无需改动**（`configChanges` 已具备，`ReaderTheme` 已是 `#000000` 暗色）。`build_noclean.sh` 无需改动。因此**净新增文件 = 0**，改动集中在 4 个现有文件：`Prefs.java`、`ImgLoader.java`、`PagerView.java`、`ReaderActivity.java`（+ 可选同步 `MainActivity.java` 设置页模式 chip）。

#### 1.2 现有代码硬事实复核（全部已读源码确认）

1. `Prefs.java:372-382`：`MODE_PAGER=0`、`MODE_SCROLL=1`；`setReaderMode` **当前硬钳制 `mode == MODE_SCROLL ? MODE_SCROLL : MODE_PAGER`** → 必须放宽才能支持新值。`saveProgress/progressPage/progressTotal/lastChapter` 均带 `source` 参数；`raw/putRaw/rawInt/putRawInt`（485-504）可直接复用作设置项持久化。
2. `ReaderActivity.java:80`：`ProgressBar pageBar`（`max=1000`）；`updateIndicator(int first,int total)`（746）写 `pageView`/`posView`/`progressText`；`jumpToPage`（814）、`currentPage`（824）、`saveProgressNow`（834）、`restoreProgress`（862）、`applyMode`（411）、`applyMode` 内 `applyingMode` 屏蔽标志（409）。`buildUi()`（126-388）中 `center` 先于 `topBar`/`bottomBar` 加入 `root`，天然满足蒙版层级。
3. `PagerView.java`：`onInterceptTouchEvent` 恒 `return true`（213），所有触摸都进 `onTouchEvent`（218）；`handleTap(x)`（259）三分区 + `ignoreUntil`/`lastTapAt`；`settle()`（282）/`turn()`（366）走 `animateOffset()`（325）与 `runningAnim`；`layoutPages()`（194）按 `(i-cur)*w` 定位；`setPages()`（86）每个 `ImageView` 固定 `FIT_CENTER`；`PRELOAD=2`（45）。
4. `ImgLoader.java`：`decodeSampled(path, reqWidth)`（59）先用 `inJustDecodeBounds` 取 `outWidth/outHeight` 再按 `reqWidth` 采样，`inPreferredConfig=RGB_565`；`load(url, iv)`（77）以 `iv.getWidth()`（或 `screenWidth()`）为 `req`。**缓存 key = `url + "@" + req`**，跨缩放模式复用需注意。
5. `Ui.java`：`isTablet()`（≥600dp）、`isLandscape()`、`useWideLayout()`（=isTablet||isLandscape）、`dp()` 均已就绪，直接复用。
6. `AndroidManifest.xml:45-48`：ReaderActivity 已声明 `ReaderTheme` + `configChanges="orientation|screenSize|keyboardHidden"`。
7. `MainActivity.java:3195-3235`：设置页模式 chip 仅 2 项 `{MODE_PAGER, MODE_SCROLL}`，需同步扩到 4+自动，否则 `Prefs.setReaderMode` 放宽后设置页无法选新模式。

#### 1.3 架构模式与关键设计原则

- **数据索引 vs 屏索引彻底分离**：`PagerView.pages` / `pageUrls` 恒与 chapters 的图片 URL 1:1；`getCurrent()` 恒返回**图索引**；双页翻页以 `curSlot`（屏索引）推进，落盘/进度条/跳转全部走图索引 → 单双页切换、旋转、跨章进度永不漂移。
- **状态机前置分派**：`onTouchEvent` 首行按 `gestureState` 分派，把新手势"夹"在既有翻页链路之前，避免破坏去抖、跨章、防抖（`chapterSwitching`）。
- **缩放作用于单页**：每个 `ImageView` 独立持有 `Matrix`/`baseScale`/`effScale`，双页下可单独放大左页或右页，不影响相邻页布局。
- **覆盖层而非重绘**：亮度/护眼只改 2 个 `View` 的 alpha，零 Bitmap 重采样、零内存增长、零白底闪光。
- **保守内存**：保留 `PRELOAD` 窗口；双页半屏 `ImageView` 测量宽度减半 → `ImgLoader` 采样宽度减半；1:1 模式对 `reqWidth` 设上限防 OOM。

---

### 2. 文件列表及相对路径

相对 `android-mobile/`（Java 文件在 `src/com/copymanga/mobile/`）：

| 文件 | 新增/修改 | 改动要点 |
| --- | --- | --- |
| `src/com/copymanga/mobile/Prefs.java` | 修改 | ① 增 `MODE_AUTO=-1`、`MODE_SINGLE=0`（=`MODE_PAGER` 别名保留）、`MODE_SCROLL=1`、`MODE_DOUBLE=2`、`MODE_LONGSTRIP=3`；② 放宽 `setReaderMode` 到 `[-1,3]`；③ 新增亮度/护眼开关/强度/缩放适配/跨页阈值/跨页手动校正的 getter/setter（统一基于 `rawInt`/`putRawInt`） |
| `src/com/copymanga/mobile/ImgLoader.java` | 修改 | ① 新增 `public interface SizeCallback { void onSize(int w, int h); }`；② 新增 `load(url, iv, reqWidth, cb)` 重载，`decodeSampled` 的 `inJustDecodeBounds` 顺带回传原始 `outWidth/outHeight` 与解码后尺寸；③ 保留原 `load(url, iv)` 委托（零回归） |
| `src/com/copymanga/mobile/PagerView.java` | 修改 | ① 新增 `GestureState` 四态常量、`FitMode` 常量、`Slot` 内部模型、`ZoomState` 内部模型；② 新增 `ScaleGestureDetector` + `GestureDetector`（双击）+ 双页/跨页 `buildSlots()` + `layoutPages()` 槽位排版 + `onMeasure` 半宽测量 + `applyImageMatrix()`；③ 重构 `onTouchEvent` 按状态分派；④ `OnPageListener` 增 `onZoomStateChanged(boolean)`；⑤ 对外增 `setDoublePage/setFitMode/setSpreadThreshold/resetZoom/setZoomStateListener` |
| `src/com/copymanga/mobile/ReaderActivity.java` | 修改 | ① `ProgressBar pageBar` → `SeekBar`（代码构造暗色样式）；② 增 `brightnessMask`/`warmMask` 两个 `View` 叠入 `center`；③ 增 `⚙ 显示/护眼` 弹窗 + `modeBtn` 模式菜单；④ `applyMode()` 4 模式分派 + `resolveMode()`；⑤ `onConfigurationChanged`；⑥ `updateIndicator`/`jumpToPage`/`currentPage` 适配 SeekBar 与图索引；⑦ `onZoomStateChanged` 暂停自动翻页；⑧ `ScrollAdapter` 按模式调间隔与缩放 |
| `src/com/copymanga/mobile/MainActivity.java` | 修改（可选，推荐同步） | 设置页模式 chip 从 2 项扩到「自动/单页/双页/长条/条漫」5 项，`modeVals`/`modeNames` 数组扩容，选中态兼容 `curMode` |
| `AndroidManifest.xml` | 核查（不改） | 确认 `ReaderActivity` 已声明 `configChanges` 与 `ReaderTheme` |
| `build_noclean.sh` | 核查（不改） | 确认 `-source 8`、无 Lambda desugar；构建产物 `CopyMangaMobile_2.3.apk` |

---

### 3. 数据结构与接口（Mermaid classDiagram）

```mermaid
classDiagram
    class Prefs {
        +int MODE_AUTO = -1
        +int MODE_SINGLE = 0
        +int MODE_PAGER = 0
        +int MODE_SCROLL = 1
        +int MODE_DOUBLE = 2
        +int MODE_LONGSTRIP = 3
        +int FIT_PAGE = 0
        +int FIT_WIDTH = 1
        +int FIT_ORIGINAL = 2
        +String KEY_BRIGHTNESS = "rd_brightness"
        +String KEY_WARM_ON = "rd_warm_on"
        +String KEY_WARM_LEVEL = "rd_warm_level"
        +String KEY_FIT_MODE = "rd_fit_mode"
        +String KEY_SPREAD_T = "rd_spread_t100"
        +int readerMode(Context c)
        +void setReaderMode(Context c, int mode)
        +int readerBrightness(Context c)
        +void setReaderBrightness(Context c, int pct)
        +boolean readerWarmOn(Context c)
        +void setReaderWarmOn(Context c, boolean on)
        +int readerWarmLevel(Context c)
        +void setReaderWarmLevel(Context c, int pct)
        +int readerFitMode(Context c)
        +void setReaderFitMode(Context c, int fit)
        +int readerSpreadT100(Context c)
        +void setReaderSpreadT100(Context c, int t100)
        +int rawInt(Context c, String key, int def)
        +void putRawInt(Context c, String key, int v)
    }

    class ImgLoader {
        +interface SizeCallback
        +void load(String url, ImageView iv)
        +void load(String url, ImageView iv, int reqWidth, SizeCallback cb)
        -Bitmap decodeSampled(String path, int reqWidth, int[] out)
    }
    class SizeCallback {
        <<interface>>
        +void onSize(int origW, int origH, int decW, int decH)
    }

    class GestureState {
        <<enumeration>>
        +int NORMAL = 0
        +int PINCH = 1
        +int PAN = 2
        +int FLING = 3
    }

    class FitMode {
        <<enumeration>>
        +int FIT_PAGE = 0
        +int FIT_WIDTH = 1
        +int FIT_ORIGINAL = 2
    }

    class Slot {
        +int screen
        +int start
        +int count
        +boolean spread
    }

    class ZoomState {
        +float baseScale
        +float matrixScale
        +float panX
        +float panY
        +int bw
        +int bh
        +int vw
        +int vh
        +float effScale()
        +void reset()
    }

    class PagerView {
        -ArrayList~ImageView~ pages
        -ArrayList~String~ pageUrls
        -ArrayList~Slot~ slots
        -ArrayList~ZoomState~ zooms
        -HashMap~String,int[]~ sizeMap
        -HashMap~Integer,Boolean~ manualSpread
        -static int PRELOAD = 2
        -int curSlot
        -int gestureState
        -ScaleGestureDetector scaleDetector
        -GestureDetector tapDetector
        -int fitMode
        -boolean doublePage
        -float spreadT
        -long pinchEndGuard
        +OnPageListener listener
        +int getCurrent()
        +int getCount()
        +void setPages(List~String~ urls)
        +void setCurrent(int imageIndex, boolean animate)
        +void turn(int dir)
        +void setRtl(boolean r)
        +void setDoublePage(boolean on)
        +void setFitMode(int fit)
        +void setSpreadThreshold(float t)
        +void resetZoom()
        +void destroy()
        -void buildSlots()
        -boolean isSpread(int idx)
        -int slotOf(int imageIndex)
        -void layoutPages()
        -void applyImageMatrix(int idx)
        -void updateWindow()
        -boolean onTouchEvent(MotionEvent ev)
        -void handleTap(float x)
        -void settle()
    }

    class OnPageListener {
        <<interface>>
        +void onPageChanged(int imageIndex, int total)
        +void onSwipeNextChapter()
        +void onSwipePrevChapter()
        +void onTapArea(int area)
        +void onUserInteract()
        +void onZoomStateChanged(boolean zoomed)
    }

    class ReaderActivity {
        -int prefMode
        -int mode
        -boolean rtl
        -SeekBar pageBar
        -boolean seeking
        -View brightnessMask
        -View warmMask
        -boolean zoomed
        -FrameLayout center
        -PagerView pager
        -ListView scrollList
        -ScrollAdapter scrollAdapter
        -List~String~ currentUrls
        +void buildUi()
        +void applyMode()
        +int resolveMode()
        +void updateIndicator(int first, int total)
        +void jumpToPage(int page)
        +int currentPage()
        +void saveProgressNow()
        +int restoreProgress(String ch, int total)
        +void onConfigurationChanged(Configuration cfg)
        +void openSettingsDialog()
        +void openModeMenu()
        +void applyOverlay()
    }

    class ScrollAdapter {
        -List~String~ urls
        -int fitMode
        +void setUrls(List~String~ u)
        +void setFitMode(int fit)
        +View getView(int pos, View cv, ViewGroup parent)
    }

    class Ui {
        +boolean isTablet(Context c)
        +boolean isLandscape(Context c)
        +boolean useWideLayout(Context c)
        +int dp(Context c, float v)
    }

    Prefs ..> GestureState : 模式常量映射
    Prefs <.. ReaderActivity : 读写设置/模式/进度
    ImgLoader ..> SizeCallback : 尺寸回传
    PagerView --> GestureState : 当前态
    PagerView --> FitMode : 基准缩放
    PagerView *-- Slot : 槽位表
    PagerView *-- ZoomState : 每页缩放态
    PagerView ..> ImgLoader : load(url,iv,reqWidth,cb)
    PagerView --> OnPageListener : 回调
    ReaderActivity ..> OnPageListener : 实现
    ReaderActivity *-- PagerView
    ReaderActivity *-- ScrollAdapter
    ReaderActivity *-- ListView
    ReaderActivity ..> Ui : useWideLayout/dp
    ReaderActivity ..> Prefs
```

#### 3.1 Prefs 新增设置项 key 一览（全部 int，复用 `rawInt`/`putRawInt`，默认即安全）

| key | 含义 | 默认 | 范围 | 存储形式 |
| --- | --- | --- | --- | --- |
| `reader_mode` | 阅读模式（已有 key，放宽取值） | `MODE_AUTO`(-1) | -1,0,1,2,3 | int |
| `rd_brightness` | 亮度百分比 | `100` | 0~100 | int |
| `rd_warm_on` | 护眼开关 | `0` | 0/1 | int |
| `rd_warm_level` | 暖色强度百分比 | `50` | 0~100 | int |
| `rd_fit_mode` | 图片适配基准 | `FIT_PAGE`(0) | 0,1,2 | int |
| `rd_spread_t100` | 跨页宽高比阈值 ×100 | `175` | 160~200 | int（1.75） |

> 兼容旧值：老用户的 `reader_mode` 为 0 或 1，放宽后仍对应 `MODE_SINGLE`/`MODE_SCROLL`，**零迁移成本**；首次进入默认建议 `MODE_AUTO` 仅对新装用户生效（现有 `sp().getInt("reader_mode", MODE_PAGER)` 改为 `MODE_AUTO` 会让老用户 0 不变，新用户走自动）。

#### 3.2 模式常量映射（兼容旧 key）

| 常量 | 值 | 视图实现 | 与旧值关系 |
| --- | --- | --- | --- |
| `MODE_AUTO` | -1 | 运行时按 `Ui.useWideLayout()` 解析为单页/双页 | 新增（菜单首项） |
| `MODE_SINGLE` / `MODE_PAGER` | 0 | `PagerView` 单页 | 复用旧 0，老用户无缝 |
| `MODE_SCROLL` | 1 | `ListView` 条漫/Webtoon | 复用旧 1 |
| `MODE_DOUBLE` | 2 | `PagerView` 双页槽位 + 跨页 | 新增，窄屏回落单页 |
| `MODE_LONGSTRIP` | 3 | `ListView` 整宽无间隔连续铺陈 | 新增 |

---

### 4. 程序调用流程（Mermaid sequenceDiagram）

#### 4.1 缩放拖拽与翻页分离 · 四态状态机流转

```mermaid
sequenceDiagram
    actor U as 用户手指
    participant PV as PagerView.onTouchEvent
    participant SG as ScaleGestureDetector
    participant GD as GestureDetector(双击)
    participant Z as ZoomState(当前页)
    participant RA as ReaderActivity

    Note over PV,Z: 初始 gestureState = NORMAL, effScale = 1
    U->>PV: ACTION_DOWN (单指)
    PV->>PV: 记录 downX/downY, 交付 SG/GD
    alt 双指按下 ACTION_POINTER_DOWN
        U->>PV: 第2指 ACTION_POINTER_DOWN
        PV->>PV: gestureState = PINCH<br/>取消滑动 moved=false, offset=0<br/>disallowIntercept=true
        U->>PV: ACTION_MOVE (双指)
        PV->>SG: onTouchEvent
        SG-->>PV: onScale(factor, focusX, focusY)
        PV->>Z: matrixScale = clamp(matrixScale*factor, baseScale, 4*baseScale)
        PV->>Z: 以 focus 固定点重算 panX/panY 并约束边界
        PV->>PV: applyImageMatrix(activeIdx)
        U->>PV: 抬起至 1 指 / 全部抬起
        PV->>PV: pinchEndGuard = now+250ms(防抬指误翻页)
        alt effScale <= 1.05
            PV->>Z: reset() 吸附回 baseScale
            PV->>PV: gestureState = NORMAL
        else effScale > 1.05
            PV->>PV: gestureState = PAN
        end
        PV->>RA: onZoomStateChanged(zoomed = (state==PAN))
    else 单指 NORMAL 态
        U->>PV: ACTION_MOVE (水平 dx > slop)
        PV->>PV: moved=true, dx=mx, layoutPages() [既有翻页跟手]
        U->>PV: ACTION_UP
        PV->>PV: settle() → animateOffset → gestureState = FLING
        PV->>RA: onPageChanged(图索引,total) + onUserInteract()
        PV->>PV: 动画结束 → gestureState = NORMAL
    else 单指 PAN 态 (effScale > 1.05)
        U->>PV: ACTION_MOVE
        PV->>Z: panX/panY += delta, 边界钳制 [vw-sw,0]/[vh-sh,0]
        PV->>PV: applyImageMatrix(activeIdx) [绝不改 offset/layoutPages]
        U->>PV: ACTION_UP
        PV->>GD: onTouchEvent
        alt onDoubleTap
            GD-->>PV: 双击
            PV->>Z: effScale>1.05 → reset(); 否则 2×baseScale 以触点放大
            PV->>RA: onZoomStateChanged(false/true)
        else 轻点中区
            PV->>PV: handleTap(x) 仅 area==1 生效, 左右区不翻页
            PV->>RA: onTapArea(1) → toggleBars()
        end
    end
```

#### 4.2 进度条拖动跳页（SeekBar 绑定图索引）

```mermaid
sequenceDiagram
    actor U as 用户
    participant SB as SeekBar(pageBar)
    participant RA as ReaderActivity
    participant PV as PagerView
    participant P as Prefs
    participant AH as autoHide Handler

    Note over RA: max = total-1, progress = currentPage()(图索引)
    U->>SB: onStartTrackingTouch
    SB->>RA: seeking = true; 暂停自动隐藏
    RA->>AH: removeCallbacks(hideTask)
    U->>SB: onProgressChanged(p)
    SB->>RA: updateIndicatorText(p, total) [仅刷 "12/180" 与气泡]
    Note over RA: 拖动中不调用 jumpToPage, 避免图片抖动
    U->>SB: onStopTrackingTouch
    SB->>RA: seeking = false; jumpToPage(progress)
    RA->>PV: setCurrent(progress, false) → slotOf(图索引) → curSlot
    PV-->>RA: onPageChanged(图索引, total)
    RA->>RA: updateIndicator(图索引, total) → pageBar.setProgress(progress)
    RA->>P: saveProgress(..., 图索引, total, readSource())
    RA->>AH: scheduleAutoHide() 恢复 4s 计时
```

#### 4.3 双页槽位游标算法 · 跨页大图跨栏整显

```mermaid
sequenceDiagram
    participant RA as ReaderActivity
    participant PV as PagerView
    participant IL as ImgLoader
    participant P as Prefs

    RA->>PV: setPages(currentUrls) + setDoublePage(true) + setSpreadThreshold(T)
    PV->>PV: buildSlots(): sp=0, screen=0
    loop 遍历图索引 sp < urls.size()
        alt isSpread(sp)  [aspect>=T && width>=1200 或 URL 含 spread/double/跨页 或 手动校正]
            PV->>PV: slots.add(Slot(screen++, sp, 1, spread=true)); sp+=1
        else doublePage && sp+1 < n
            PV->>PV: slots.add(Slot(screen++, sp, 2, spread=false)); sp+=2
        else
            PV->>PV: slots.add(Slot(screen++, sp, 1, spread=false)); sp+=1
        end
    end
    PV->>IL: load(url, iv, reqWidth, SizeCallback) [窗口内 ±1 slot]
    IL-->>PV: onSize(origW, origH, decW, decH)
    PV->>PV: sizeMap.put(url, {origW,origH}); 若跨页性变化 → buildSlots() 重排
    PV->>PV: layoutPages()
    Note over PV: spread 槽: pages.get(start) 占 [x, x+w] 整屏跨栏<br/>双页槽: 宽 w/2 各占半栏<br/>LTR: start=左, start+1=右<br/>RTL: start=右, start+1=左<br/>单页槽: [x, x+w]
    PV->>PV: onMeasure 按槽位类型给 ImageView 测量宽度<br/>(双页半宽 → ImgLoader 采样减半)
    PV-->>RA: onPageChanged(getCurrent()=slots.get(curSlot).start, total)
```

#### 4.4 横竖屏 onConfigurationChanged（免重建、不丢进度）

```mermaid
sequenceDiagram
    participant OS as Android
    participant RA as ReaderActivity
    participant P as Prefs
    participant PV as PagerView
    participant U as Ui

    OS->>RA: onConfigurationChanged(newConfig)
    RA->>P: saveProgress(... currentPage(), total, readSource()) [先落盘图索引]
    RA->>RA: keep = currentPage() [图索引]
    RA->>U: useWideLayout(this) [≥600dp 或横屏]
    RA->>RA: mode = resolveMode() [prefMode==AUTO ? 宽屏DOUBLE:SINGLE : prefMode;<br/>DOUBLE 且窄屏 → 回落 SINGLE]
    RA->>PV: resetZoom() [缩放态复位, 防止旧尺寸矩阵错乱]
    RA->>RA: applyMode() [applyingMode=true]
    RA->>PV: setDoublePage(mode==DOUBLE && useWideLayout)
    RA->>PV: setFitMode(Prefs.readerFitMode(this))
    RA->>PV: setPages(...) → setCurrent(keep, false) [按图索引定位同一张]
    RA->>RA: applyOverlay() [亮度/护眼蒙版按新尺寸重设 alpha]
    RA->>RA: updateIndicator(keep, total); restartAuto()
    RA->>RA: applyingMode=false
    Note over RA: prefMode 未被覆盖 → 旋回竖屏仍记住用户选择
```

---

### 5. 待明确事项与架构决策（PRD Q1–Q8 明确默认决策）

| # | PRD 问题 | **架构决策（默认执行）** | 理由 / 兜底 |
| --- | --- | --- | --- |
| **Q1** | "跨页大图自动合并"语义 | **采用 PRD 5.2：识别单张跨页图并跨栏整张显示**（`left=跨页图, right=空`），不做两张相邻图的 Bitmap 拼接 | 与 PRD 5.4/5.2 一致；零 Bitmap 合成、零额外内存；`PagerView` 槽位表天然支持。若后续确需"拼接两页"，属独立需求，需另立 Bitmap 合成 + 内存方案 |
| **Q2** | 跨度阈值 T | 默认 `T=1.75` 且 `width≥1200px`，`Prefs.rd_spread_t100` 可调 160~200；URL 含 `spread/double/跨页` 直接判跨页；预留 `manualSpread` 覆盖表供 R5.7 兜底 | 普通竖版/方版 `aspect≤1.4`，横向跨页≈2:1，阈值区分度好；动态重排以 `SizeCallback` 回传后触发 `buildSlots()` |
| **Q3** | 双页 rtl 顺序 | 沿用 `rtl`：RTL 时**图索引小者居右栏、大者居左栏**；LTR 反之。跨页图不分左右、整张显示 | 与现有 `layoutPages()`  rtl 语义、`dirBtn` 开关一致 |
| **Q4** | 缩放与翻页冲突 | 严格执行 5.1 四态状态机；`PINCH` 期间 `disallowIntercept`；抬指后 `pinchEndGuard=250ms` 内屏蔽翻页；`PAN` 态 `settle()`/`handleTap` 左右区不触发 | 解决"放大后左右拖不翻页""捏回原位能翻页""双指中途抬一指不误翻页"三类高频场景 |
| **Q5** | 内存与性能 | 保留 `PRELOAD=2`（单页 ±2 屏）/ 双页 `±1 slot`；双页半屏测量宽度 → `ImgLoader` 采样减半；`1:1` 模式 `reqWidth = min(屏幕宽×density, 4096)` 防 OOM；切章 `releaseAll()`/`destroy()` 保持；亮度/护眼用覆盖层 | `ImgLoader.mem` 为 maxMemory/8 LRU，`decodeSampled` 已 `catch(Throwable)`；覆盖层零 Bitmap 重绘 |
| **Q6** | 横竖屏重建 | Manifest **已有** `configChanges`，采用**免重建 + `onConfigurationChanged`** 主动重排（覆盖 R6.3 优化，不闪重载）；同时 `onPause`/`onBackPressed` 仍落盘进度作双保险 | 旋转不重建 → 无图片重载闪烁、进度必然不丢；`prefMode` 不覆盖保证用户选择 |
| **Q7** | 亮度蒙版层级 | **蒙版仅加入 `center`**（在 `pager`/`scrollList`/`retryOverlay` 之上），`topBar`/`bottomBar` 作为 `root` 后加子 View 位于蒙版之上 → 工具栏永不被压暗 | 现有 `buildUi()` 的 `root.addView(center)` 在前、`addView(topBar/bottomBar)` 在后，天然满足；杜绝"看不清按钮无法调回亮度"锁死 |
| **Q8** | 自动翻页与新手势 | `OnPageListener.onZoomStateChanged(zoomed)`：`zoomed=true`（PAN/PINCH）时 `restartAuto` 的 `autoTask` 仅 `postDelayed(this, 1000)` 跳过翻页，缩回 NORMAL 恢复 | 避免放大阅读中自动跳页；`onUserInteract` 仍保留手动停自动 |

#### 5.1 算法与数值细节（工程师实现口径）

**A. 缩放基准 `baseScale` 与 `effScale`（作用于当前页 `ImageView`）**
- 设已加载 Bitmap 固有宽高 `bw, bh`（来自 `ImgLoader.SizeCallback` 的 `decW/decH`），槽位视口 `vw, vh`（`ImageView.getWidth()/getHeight()`）：
  - `FIT_PAGE(0)`：`baseScale = min(vw/bw, vh/bh)`（等价现有 `FIT_CENTER`，整张完整可见）
  - `FIT_WIDTH(1)`：`baseScale = vw / bw`（宽度铺满、高度自适应，可纵向滚动/平移）
  - `FIT_ORIGINAL(2)`：`baseScale = 1.0f`（1 图像像素 = 1 屏幕像素，配合 `reqWidth` 上限防 OOM）
- `matrixScale` = 实际设给 `setImageMatrix` 的绝对缩放；`effScale = matrixScale / baseScale`（相对适配基准倍率）；静止时 `effScale = 1`。
- 缩放范围：`matrixScale ∈ [baseScale, 4 × baseScale]`，即 `effScale ∈ [1, 4]`；`effScale ≤ 1.05` 判 `NORMAL`，否则 `PAN`。

**B. 平移边界约束（R3.3）**
- 缩放后图像尺寸 `sw = bw × matrixScale`, `sh = bh × matrixScale`；居中基址 `tx0=(vw-sw)/2`, `ty0=(vh-sh)/2`；实际 `tx=tx0+panX`, `ty=ty0+panY`。
- 约束"不露整屏空白"：`sw > vw` 时 `tx ∈ [vw-sw, 0]`，否则 `tx = (vw-sw)/2`（居中锁定）；`sh > vh` 时 `ty ∈ [vh-sh, 0]`，否则 `ty = (vh-sh)/2`。松手越界动画回弹到边界。

**C. 双击放大焦点（R4.2）**
- 触点 `(px, py)`（相对 `ImageView`）：缩放前图像点 `ix=(px-tx)/oldScale`, `iy=(py-ty)/oldScale`；目标 `newScale = (effScale>1.05) ? baseScale : 2×baseScale`；令该图像点仍落在触点：`tx' = px - ix×newScale`, `ty' = py - iy×newScale`，再按 B 钳制。
- 图片未加载（`bw/bh` 未知）时降级为切换 `fitMode`（PRD 5.1 要求）。

**D. SeekBar 暗色样式（零新增 XML）**
- `progressDrawable = new LayerDrawable(new Drawable[]{ trackGrad, new ClipDrawable(progressGrad, Gravity.LEFT, HORIZONTAL) })`，并 `setId(0, android.R.id.background)` / `setId(1, android.R.id.progress)`；`trackGrad` 用 `#3A3A48` 圆角，`progressGrad` 用 `Ui.PRIMARY(#5B4BFF)`；`thumb` 用 `OVAL` `GradientDrawable` 直径 `≥20dp`（`setSize` + `thumbOffset = -dp(10)` 对齐）；`setSplitTrack(false)`。触控热区高 `≥24dp`（`LinearLayout.LayoutParams(MATCH_PARENT, Ui.dp(this, 28))`）。
- **注意**：不可直接复用 `R.drawable.progress_bar`——其 `@android:id/background` 是 `#E8EAF0` 浅色，在暗色工具栏会发白。

**E. 亮度/护眼 alpha 计算**
- 亮度 `pct(0~100)`：`alpha = (int)((100 - pct) / 100f * 0.70f * 255)`（最大黑蒙版 70%，最低亮度仍可见内容）；`brightnessMask.setBackgroundColor(0xFF000000)` 后用 `setAlpha(alpha/255f)` 或带 alpha 的颜色。
- 护眼开关 + 强度 `lv(0~100)`：`a = (int)(lv / 100f * 0x55)`，颜色 `(a << 24) | 0x00FFB84D`（暖橙降蓝光），两蒙版可叠加、独立生效、不压暗工具栏。

**F. `ScrollAdapter` 模式差异**
- `MODE_SCROLL`（条漫/Webtoon）：`wrap` 底部间隔 `0dp`、`FIT_CENTER`+`adjustViewBounds(true)`，整宽自适应无分页黑边。
- `MODE_LONGSTRIP`（平板长条）：同样 `0dp` 间隔，按 `Prefs.readerFitMode` 决定 `FIT_CENTER` 或 `FIT_XY` 整宽铺陈；两者均复用 `scrollList` 连续滚动。

---

## Part B：任务分解

### 6. Required Packages

无第三方依赖（纯 Android SDK + JDK 8 兼容语法）：

```
- android.view.ScaleGestureDetector : 双指捏合缩放（API 8+，android.jar 内置）
- android.view.GestureDetector / SimpleOnGestureListener : 双击检测（API 1+）
- android.graphics.Matrix : 单页 ImageView 缩放/平移矩阵
- android.widget.SeekBar / OnSeekBarChangeListener : 可拖动进度条
- android.graphics.drawable.{GradientDrawable, ClipDrawable, LayerDrawable} : 代码构造暗色 SeekBar 样式
- android.view.ViewConfiguration : getScaledTouchSlop（已有）
```

### 7. 任务列表（有序、含依赖，≤5 个任务）

> 依赖说明：T01 是全局契约/基础设施必须先做；T02 与 T03 同改 `PagerView.java` 故串行；T04 仅依赖 T01 契约、可与 T02/T03 并行推进；T05 集成与构建回归依赖全部前置。

| ID | 任务名 | 依赖 | 涉及文件 | 验收点 |
| --- | --- | --- | --- | --- |
| **T01** | 项目基础设施与持久化契约：模式常量扩展 + 设置项 key + 设置页同步 | — | `Prefs.java`、`MainActivity.java`、`AndroidManifest.xml`（核查）、`build_noclean.sh`（基线构建） | ① `MODE_AUTO=-1`/`MODE_SINGLE=0`/`MODE_SCROLL=1`/`MODE_DOUBLE=2`/`MODE_LONGSTRIP=3` 与 `FIT_*` 常量齐全，`MODE_PAGER` 别名保留；② `setReaderMode` 放宽 `[-1,3]`；③ 亮度/护眼/缩放/跨页 6 个 getter/setter 基于 `rawInt`/`putRawInt`，默认值安全；④ `MainActivity` 模式 chip 扩到 5 项；⑤ `configChanges` 核查、基线 `build_noclean.sh` 通过；⑥ 无 Lambda |
| **T02** | 图片尺寸回传 + 双页槽位/跨页排版引擎 | T01 | `ImgLoader.java`、`PagerView.java`、`Prefs.java`（读 `FIT_*`/`spreadT`） | ① `ImgLoader.SizeCallback` + `load(url,iv,reqWidth,cb)` 回传 `origW/origH/decW/decH`，原 `load` 委托不回归；② `PagerView` 增 `Slot`/`buildSlots()`/`isSpread()`/`slotOf()`、`setDoublePage`/`setSpreadThreshold`；③ `layoutPages()` 双页并排按 rtl、跨页图独占整屏跨栏、单页回落；④ `onMeasure` 半宽测量；⑤ `updateWindow()` 按 slot 预加载且 `PRELOAD` 生效；⑥ `getCurrent()` 恒图索引、`setCurrent(图索引)` 定位 slot；⑦ 尺寸回传后跨页性变化触发重排 |
| **T03** | 四态手势状态机 + 三种缩放/双击/捏合/边界约束 | T02 | `PagerView.java`、`ImgLoader.java`（焦点尺寸）、`Prefs.java`（`fitMode`） | ① `NORMAL/PINCH/PAN/FLING` 四态 + `ScaleGestureDetector`/`GestureDetector` 接入，`ACTION_POINTER_DOWN` 立即 PINCH + `disallowIntercept`；② `onTouchEvent` 按态分派，`PAN` 只改 `applyImageMatrix` 不碰 `offset/layoutPages`，`FLING` 锁输入；③ `FitMode` 基准 `baseScale`/`effScale`、`1:1` reqWidth 上限；④ 双击以触点放大/还原、捏合 `[1,4]` 边界约束 + `pinchEndGuard`；⑤ `OnPageListener.onZoomStateChanged`；⑥ **完整保留** `ignoreUntil`/`lastTapAt`/`firstShown`/`settle()`/`turn()`/跨章/去抖 |
| **T04** | SeekBar 进度条 + 亮度护眼覆盖层 + 设置弹窗 | T01 | `ReaderActivity.java`、`Prefs.java`（设置读写）、`PagerView.java`（zoom 回调接线） | ① `pageBar` 改 `SeekBar`，代码构造暗色轨道/拇指，`max=total-1`，`progress=currentPage`；② 拖动中暂停 4s 自动隐藏、`onProgressChanged` 实时刷 "12/180"、松手 `jumpToPage` + `saveProgressNow`；③ `brightnessMask`/`warmMask` 加入 `center` 不盖工具栏，即时生效、持久化；④ `⚙ 显示/护眼` 弹窗（亮度/护眼/缩放/模式）即时预览+写 Prefs；⑤ `onZoomStateChanged` 下 `PAN` 暂停自动翻页；⑥ 保留两处 `Prefs.saveProgress(ReaderActivity.this, comicName, chName,` 调用形态 |
| **T05** | 四模式菜单 + 横竖屏 onConfigurationChanged + 构建冒烟 | T02、T03、T04 | `ReaderActivity.java`、`PagerView.java`、`AndroidManifest.xml`（核查）、`build_noclean.sh` | ① `modeBtn` 弹出模式菜单（自动/单页/双页/长条/条漫），选中写 `Prefs` 并 `applyMode()`；② `resolveMode()` + `applyMode()` 四模式分派、`Ui.useWideLayout()` 宽窄屏判定、双页窄屏回落单页；③ `onConfigurationChanged` 落盘+保 `prefMode`+`resetZoom`+按图索引恢复+重排双页+重设蒙版；④ `ScrollAdapter` 按模式调间隔/缩放；⑤ `rm -rf out_* && timeout 500 bash build_noclean.sh` 产出 `CopyMangaMobile_2.3.apk`；⑥ 手机竖屏 + 平板横竖屏冒烟：进度条/护眼/手势分离/三缩放/四模式/旋转不丢页/弱网空列表菜单可呼出 |

### 8. 共享知识 / 跨文件约定（工程师必读）

1. **图索引 vs 屏索引**：`PagerView.pages/pageUrls` 与图片 URL 1:1，`getCurrent()` 与 `onPageChanged(index,total)` 的 `index` **恒为图索引**；双页用 `curSlot` 屏索引推进，落盘/进度条/跳转全走图索引；`total` 恒为图片数（`currentUrls.size()`），**不是槽位数**。
2. **rtl 语义**：`rtl=true` 时图索引小者居右栏；`MODE_SCROLL`/`MODE_LONGSTRIP` 不涉及 rtl；`dirBtn` 切换只影响双页并排与翻页方向。
3. **亮度/护眼蒙版层级**：只加进 `center`，`topBar`/`bottomBar` 在 `root` 中位于 `center` 之上；蒙版 `setClickable(false)` 且不设 `OnTouchListener`，保证触摸穿透到 `pager`/`scrollList`；`retryOverlay.bringToFront()` 在 `center` 内可置于蒙版之上保持可见。
4. **缩放矩阵作用域**：`Matrix` 只作用于当前页 `ImageView`（`ScaleType.MATRIX`），每页独立 `ZoomState`；**禁止缩放 `PagerView` 整体**，否则破坏相邻页布局与 `layoutPages()`。
5. **PRELOAD 与内存**：单页 `PRELOAD=2`、双页 `±1 slot`；双页半屏测量宽度让 `ImgLoader` 采样减半；`1:1` 模式 `reqWidth` 上限 4096；覆盖层不重绘 Bitmap；切章 `releaseAll()`/`destroy()` 保持。
6. **禁用 Lambda / AndroidX**：`-source 8` + android.jar 无 LambdaMetafactory → 所有监听器用匿名内部类；**不得出现 `->`**（`test_mobile_v34.py` 静态断言）；不用 `java.util.function` / Stream / 方法引用；保留 `Prefs.saveProgress(ReaderActivity.this, comicName, chName,` 两处调用形态以兼容既有测试。
7. **去抖与防抖不可破坏**：`PagerView` 的 `ignoreUntil`/`lastTapAt`/`firstShown`、`settle()`/`turn()`/`runningAnim`/`destroyed`；`ReaderActivity` 的 `applyingMode`/`chapterSwitching`/`loadToken`/`destroyed`；弱网空 `pages` 时 `handleTap` 中区仍须能呼出菜单（v2.3 修复）。
8. **进度条样式**：暗色轨道 `#3A3A48` + 高亮 `Ui.PRIMARY`，**不可复用 `R.drawable.progress_bar`**（浅色 `#E8EAF0` 轨道会发白）；拖动期间 `seeking=true` 暂停自动隐藏与图片跳转，松手才 `jumpToPage`。
9. **自动翻页与缩放互斥**：`zoomed=true`（PAN/PINCH）时 `autoTask` 跳过翻页仅延时重检，缩回 NORMAL 恢复；`restartAuto()` 在 `applyMode()`/`onConfigurationChanged` 后调用。
10. **构建与产物**：`cd C:\Users\19852\WorkBuddy\2026-07-01-13-04-33\android-mobile && rm -rf out_* && timeout 500 bash build_noclean.sh` → `CopyMangaMobile_2.3.apk`；`javac` 失败脚本会终止打包，务必看 `out_*/javac.log`。

### 9. 任务依赖图

```mermaid
graph TD
    T01["T01 基础设施与持久化契约<br/>Prefs / MainActivity / Manifest核查"]
    T02["T02 尺寸回传 + 双页跨页排版<br/>ImgLoader / PagerView"]
    T03["T03 四态状态机 + 缩放<br/>PagerView / ImgLoader"]
    T04["T04 SeekBar + 亮度护眼 + 设置弹窗<br/>ReaderActivity / Prefs"]
    T05["T05 模式菜单 + 横竖屏 + 构建冒烟<br/>ReaderActivity / PagerView"]

    T01 --> T02
    T01 --> T04
    T02 --> T03
    T02 --> T05
    T03 --> T05
    T04 --> T05
```
