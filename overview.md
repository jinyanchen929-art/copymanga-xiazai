# 补丁31 概述 — 修复"继续下载"点击后不开始下载

## 问题描述
用户反馈：右键出现"继续下载"选项，但点击后不会开始继续下载。
截图显示状态为 **"已完成 43/69"**（异常状态——标记完成但实际只下了 43/69 页）。

## 根因分析（3 个独立 bug）

### Bug 1 (致命): `_dl_start` 跳过"已完成"状态的暂停任务
```python
# 10020 行 — 问题代码
if q.get("_paused", False) and q.get("status") != "已完成"):
    # ↑ status=="已完成" 时直接跳过！_paused 永远不被清除！
```
- 如果某任务异常停留在 `status="已完成" + _paused=True`
- `_dl_start` 不恢复它 → `_paused` 保持 True
- `_dl_worker` 的 `pending` 过滤排除 "已完成" → 任务永远不执行
- **形成死锁**

### Bug 2: `_dl_resume_task` 不自动触发下载
- 只设置 `status="等待中"` + `_resumed=True`
- 不启动 `dl_running` → 用户需手动点"开始下载"
- 但用户可能不知道还需要这一步

### Bug 3: 并发模式 new_tasks 遗漏已提交的 resumed 任务
- `id(t) not in submitted_ids` 条件过于严格
- 已提交过（因暂停而 return）的任务 id 在 submitted_ids 中
- resume 后即使 status 变回 "等待中"，也不会被重新提交

## 修复内容

| 位置 | 改动 |
|------|------|
| `_dl_start` (~10017) | 移除 `status != "已完成"` 条件；扩大状态重置列表 |
| `_dl_resume_task` (~10270) | 自动调用 `_dl_start()` 触发下载；清除 `_empty_retry` |
| `_dl_batch_resume` (~10312) | 同样自动触发下载；增加 `_paused` 标志检查 |
| 并发 new_tasks (~10489) | 增加 `_resumed` 标志识别，重新提交已提交但 resumed 的任务 |

## 测试结果
- **test_patch31.py**: 22/22 通过 ✅
- **test_patch30.py 回归**: 4组/50+断言 全通过 ✅
- **test_patch29.py 回归**: 全部通过 ✅

## 交付
- **`dist/CopyManga_v156.exe`** — 请先关旧版再测试
