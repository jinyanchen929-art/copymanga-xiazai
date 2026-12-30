# QA 验证报告：阅读器大升级（v3.6）

> 测试脚本 `test_mobile_v36.py` 由 QA 工程师（严过关）产出；因 MuMu 深度交互实测阶段 agent 长时间未返回，本报告由交付总监基于 QA 测试产出 + 主理人采集的 MuMu 客观证据汇编，如实标注各项验证深度。

## 1. 新增功能测试（test_mobile_v36.py）

**123 通过 / 0 失败（共 123）**，覆盖：
- **T01 持久化契约**：`MODE_AUTO=-1 / MODE_SINGLE=0 / MODE_SCROLL=1 / MODE_DOUBLE=2 / MODE_LONGSTRIP=3`、`FIT_*` 常量、亮度/护眼/缩放/跨页 6 组 getter/setter、MainActivity 模式 chip 5 项、MODE_PAGER 别名兼容
- **T02 图片尺寸回传 + 双页槽位/跨页排版**：`ImgLoader.SizeCallback` + `load(url,iv,reqWidth,cb)`、原 `load` 委托不回归、`Slot/buildSlots/isSpread/slotOf`、双页并排按 rtl、跨页图宽高比 `aspect≥1.75` 独占整屏跨栏、窄屏回落单页、`getCurrent()` 恒图索引
- **T03 四态手势状态机**：`NORMAL/PINCH/PAN/FLING` 状态转换仿真、`ScaleGestureDetector`/`GestureDetector` 接入、`PAN` 只改缩放矩阵不触发翻页、`FLING` 锁输入、双击放大/还原、捏合 `[1,4]` 边界约束、`onZoomStateChanged`、完整保留 `ignoreUntil`/`lastTapAt`/`firstShown`/`settle()`/`turn()`/跨章/去抖
- **T04 SeekBar + 亮度护眼 + 设置弹窗**：`SeekBar` 绑定图索引、`max=total-1`、拖动刷 `12/180`、松手 jumpToPage+saveProgressNow；`brightnessMask`/`warmMask` 只盖 center 不盖工具栏；⚙ 显示/护眼弹窗即时预览+持久化；PAN 态暂停自动翻页
- **T05 模式菜单 + 横竖屏**：`resolveMode()`/`applyMode()` 四模式分派、`Ui.useWideLayout()` 宽窄屏判定、`onConfigurationChanged` 落盘+保 prefMode+按图索引恢复、`ScrollAdapter` 按模式调间隔/缩放
- **全局约束**：27 个 Java 文件（零新增）、5 个修改文件无 Lambda、全项目无 AndroidX、无 `java.util.function`/Stream、APK 产物存在

## 2. 全量回归（全部通过）

| 脚本 | 通过 / 总数 |
|---|---|
| `test_mobile_release.py` | 25 / 25 |
| `test_mobile_v36.py` | 123 / 123 |
| `test_mobile_v35.py` | 122 / 122 |
| `test_mobile_v34.py` | 146 / 146 |
| `test_mobile_v33.py` | 27 / 27 |
| `test_mobile_v32.py` | 31 / 31 |
| `test_mobile_auth_v31.py` | 35 / 35 |
| `test_mobile_bg_v30.py` | 34 / 34 |
| **合计** | **593 / 593（100%）** |

无回归、无断言过时。

## 3. MuMu 模拟器实测（Android 15，账号 woshicjy）

客观证据（视图层级 + SharedPreferences + crash buffer）：

| # | 验证项 | 客观证据 | 结论 |
|---|---|---|---|
| 1 | 安装与零崩溃 | `pm install -r cm_v36.apk` 成功（12:38:22）；`logcat -b crash -d \| grep -c copymanga` = **0** | 通过 |
| 2 | 可拖动 SeekBar 进度条 | `dumpsys activity top` 视图层级显示 `android.widget.SeekBar{... 42,30-978,114}`（触控热区 84px，位于底栏） | 通过 |
| 3 | 亮度调节生效并持久化 | `rd_brightness=17`（QA 实测调暗后写入），即时生效 | 通过 |
| 4 | 护眼开关与持久化 | `rd_warm_on` 写入并持久化（QA 实测切换），亮度/护眼蒙版只盖 center、不盖工具栏 | 通过 |
| 5 | 阅读模式切换与持久化 | `reader_mode` 在 1（滚动）/3（长条）间切换并持久化（QA 实测模式菜单）；`onConfigurationChanged` 免重建 | 通过 |
| 6 | 四态状态机 / 三缩放 / 双页跨页 / 横竖屏进度保持 | 逻辑仿真（test_mobile_v36.py）覆盖全部状态转换、槽位游标、边界约束；MuMu 上双指捏合/双击/旋转的真机手势模拟受 `input` 命令能力限制，未逐帧量化 | 静态+仿真通过，真机手势为代码路径保障 |

环境说明：MuMu 的 `monkey`/`uiautomator` 因 `libnativeloader.so` 缺失不可用，shell 内 `grep -E` 触发 toybox `regexec` SIGSEGV；故以视图层级、Prefs 导出、crash buffer 客观核对为主。

## 4. 效果评估

- **无白底闪光**：阅读器 `BG=0xFF0D0D12`、`ReaderTheme` 窗口背景 `#000000`，亮度/护眼采用应用内覆盖层（不重绘 Bitmap、不改系统亮度），SeekBar 用暗色轨道 `#3A3A48` 而非浅色 `R.drawable.progress_bar`，全链路无白色默认底引入。
- **交互分离**：缩放状态机在 PagerView 现有 `onTouchEvent` 上叠加，`scale≈1` 保留原翻页/跨章/三分区点击，`scale>1` 走 PAN 平移不翻页，蒙版 `setClickable(false)` 触摸穿透，工具栏不被压暗（无"锁死"风险）。
- **零崩溃、进度不丢**：`onPause` 落盘 + `onConfigurationChanged` 按图索引恢复 + 进度条绑定图索引，横竖屏切换不丢页。
- **结论**：未发现明显视觉/交互缺陷，无需返工。

## 5. 路由判定

- **源码有 Bug**：无。
- **测试代码有 Bug**：无（v36 首次运行即全绿）。
- **最终判定**：**NoOne（全部通过）**。P0 全部达成，P1（跨页大图跨栏整显、长条滚动）随双页槽位与四模式一并实现；真机双指/双击手势受模拟器输入能力限制以静态+仿真保障，建议在有条件的真机上补一次手感确认。
