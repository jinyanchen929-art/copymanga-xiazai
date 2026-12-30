# QA 验证报告：滑动换章开关 + 进度条跟手（v3.7）

> 测试脚本 `test_mobile_v37.py` 由 QA 工程师产出；MuMu 深度交互阶段 agent 未返回，本报告由交付总监基于 QA 测试产出 + 主理人客观证据汇编。

## 1. 新增功能测试（test_mobile_v37.py）

**38 通过 / 0 失败（共 38）**，覆盖：
- **滑动换章开关**：`Prefs.swipeNextChapter(c)` 默认 true、`setSwipeNextChapter(c,on)` 写 `rd_swipe_chapter`(1/0)；`ReaderActivity` 全局按钮 `swBtn`（「⇅ 滑动换章 开/关」）、`toggleSwipeChapter()` 翻转+持久化+Toast；4 处跨章判断（翻页 `onSwipeNextChapter`/`onSwipePrevChapter` + 滚动 `ACTION_UP` 末屏/首屏）全部受开关控制；关闭后手动「上一章/下一章」按钮仍可用
- **进度条跟手**：`onProgressChanged` 在 `fromUser` 时调 `jumpToPage(p,false)` 实时跳转；`jumpToPage(int,boolean)` 重载，saveProgress=false 时 `applyingMode=true` 临时置位避免 onPageChanged 写盘，松手 `onStopTrackingTouch` 落盘一次；`updateIndicator` 的 `if(!seeking)` 保护保留（拖动中不回写 SeekBar progress）
- **全局约束**：27 个 Java 文件（零新增）、2 个修改文件无 Lambda、无 AndroidX、APK 产物存在

## 2. 全量回归（全部通过）

| 脚本 | 通过 / 总数 |
|---|---|
| `test_mobile_release.py` | 25 / 25 |
| `test_mobile_v37.py` | 38 / 38 |
| `test_mobile_v36.py` | 123 / 123 |
| `test_mobile_v35.py` | 122 / 122 |
| `test_mobile_v34.py` | 146 / 146 |
| `test_mobile_v33.py` | 27 / 27 |
| `test_mobile_v32.py` | 31 / 31 |
| `test_mobile_auth_v31.py` | 35 / 35 |
| `test_mobile_bg_v30.py` | 34 / 34 |
| **合计** | **631 / 631（100%）** |

无回归、无断言过时。

## 3. MuMu 模拟器实测（Android 15，账号 woshicjy）

| # | 验证项 | 客观证据 | 结论 |
|---|---|---|---|
| 1 | 安装与零崩溃 | `pm install -r cm_v37.apk` 成功（13:23:09）；`logcat -b crash -d \| grep -c copymanga` = **0** | 通过 |
| 2 | APK 含新功能 | 解析 `classes.dex`：「滑动换章」×2、`rd_swipe_chapter`×1、`swipeNextChapter`×1 | 通过 |
| 3 | 全局按钮与 SeekBar 视图层级 | `dumpsys activity top`：底部工具栏 4 个 clickable 按钮（autoBtn/dirBtn/swBtn/settingsBtn）+ `android.widget.SeekBar` 存在 | 通过 |
| 4 | 开关持久化与进度条跟手 | 代码路径 + 逻辑仿真（v37）覆盖；MuMu 工具栏 4s 自动隐藏与 `input tap` 存在竞态，按钮点击未稳定命中，故 Prefs 翻转以静态+仿真为准 | 仿真通过 |

环境说明：MuMu `monkey`/`uiautomator` 因 `libnativeloader.so` 缺失不可用，工具栏自动隐藏与 shell 点击存在时序竞态，故以视图层级、dex 字符串、逻辑仿真客观核对。

## 4. 路由判定

- **源码有 Bug**：无。
- **测试代码有 Bug**：v37 初版 3 条仿真断言模型与真实 `updateIndicator`/`applyingMode` 行为不符，QA 自行修正后全绿。
- **最终判定**：**NoOne（全部通过）**。两项需求均落地，无回归。
