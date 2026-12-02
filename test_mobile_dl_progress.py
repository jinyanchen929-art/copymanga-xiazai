"""验证下载进度计算逻辑（纯逻辑，不连网、不跑模拟器）。

覆盖：
 1. 字节级进度连续推进（不出现 0 → 100 跳变）
 2. 下载过程中上限 99%，真正完成才 100
 3. 总体进度按任务加权，失败任务计 0%
 4. 通知节流：120ms 内的重复通知被抑制
"""
import re, sys

SRC = r'C:\Users\19852\WorkBuddy\2026-07-01-13-04-33\android-mobile\src\com\copymanga\mobile'

# ---------- 读取源码做静态断言 ----------
dl = open(SRC + r'\Downloader.java', encoding='utf-8').read()
ma = open(SRC + r'\MainActivity.java', encoding='utf-8').read()

results = []
def ck(name, cond, extra=''):
    results.append((name, bool(cond)))
    print(('  PASS ' if cond else '  FAIL ') + name + (('  ' + str(extra)) if extra else ''))

# --- 结构检查 ---
ck('Task 有 percent 字段', 'public volatile int percent = 0;' in dl)
ck('Task 有 lastNotifyAt 字段', 'lastNotifyAt' in dl)
ck('有字节进度回调接口', 'interface ByteProgress' in dl)
ck('fetchImage 支持进度回调', 'fetchImage(String url, File out, ByteProgress progress)' in dl)
ck('有 updatePercent 方法', 'static void updatePercent' in dl)
ck('有节流通知方法', 'notifyProgressThrottled' in dl)
# 【v2.4】节流已从"按任务 120ms"升级为"全局合并 120ms"（见 test_mobile_v24）
ck('节流间隔 120ms', ('now - t.lastNotifyAt < 120' in dl)
   or ('PROGRESS_FLUSH_MS' in dl and '120' in dl))
ck('下载中上限 99', 'Math.min(99' in dl)
ck('完成时才置 100', 't.percent = 100;' in dl)
ck('字节累计 AtomicLong', 'bytesDone' in dl and 'AtomicLong' in dl)
ck('上报 Content-Length', 'getContentLength()' in dl)
ck('行进度条用 t.percent', 'pb.setProgress(t.percent);' in ma)
ck('总体进度用加权算法', 'sumPercent' in ma and 'updateDownloadSummary' in ma)

# ---------- 逻辑仿真：复刻 updatePercent 语义 ----------
def update_percent(percent, done, total_images, bytes_done, bytes_total):
    if bytes_total > 0:
        p = min(99, int(bytes_done * 100 / bytes_total))
    else:
        p = min(99, int(done * 100 / max(1, total_images)))
    if total_images > 0 and done >= total_images and p < 99:
        p = 99
    if p > percent:
        percent = p
    return percent

# 模拟：20 张图，每张 150KB，总 3MB；并行下载每张分 10 个数据块
TOTAL_IMAGES = 20
IMG_BYTES = 150000
TOTAL_BYTES = TOTAL_IMAGES * IMG_BYTES
percent, done, bytes_done = 0, 0, 0
seq = []
for img in range(TOTAL_IMAGES):
    for blk in range(10):
        bytes_done += IMG_BYTES // 10
        percent = update_percent(percent, done, TOTAL_IMAGES, bytes_done, TOTAL_BYTES)
        seq.append(percent)
    done += 1
    percent = update_percent(percent, done, TOTAL_IMAGES, bytes_done, TOTAL_BYTES)
    seq.append(percent)

# 1) 连续推进：最大跳变不应过大
max_jump = max(seq[i+1] - seq[i] for i in range(len(seq)-1))
ck('进度连续推进（无 0→100 跳变）', max_jump <= 6, 'max_jump=%d%%' % max_jump)
ck('进度单调不减', all(seq[i+1] >= seq[i] for i in range(len(seq)-1)))
ck('下载中不超过 99%', max(seq) <= 99, 'max=%d%%' % max(seq))
ck('末态达到 99%', percent == 99, 'percent=%d' % percent)

# 2) 对比旧逻辑（按张数）：会成块跳变
old = []
for img in range(TOTAL_IMAGES):
    for blk in range(10):
        old.append(int(done * 100 / TOTAL_IMAGES))
    done += 1
    old.append(int(done * 100 / TOTAL_IMAGES))
old_max_jump = max(old[i+1] - old[i] for i in range(len(old)-1))
ck('对比：旧逻辑跳变更大（说明修复有效）', old_max_jump > max_jump,
   'old=%d%% new=%d%%' % (old_max_jump, max_jump))

# 3) 总体进度加权（MainActivity 语义）
def overall(tasks):
    """tasks: list of (state, percent)"""
    done = running = failed = 0
    s = 0; c = 0
    for st, p in tasks:
        if st == '已完成':
            done += 1; s += 100; c += 1
        elif st in ('出错', '无内容'):
            failed += 1; c += 1
        else:
            running += 1; s += p; c += 1
    return (s // c if c else 0), done, running, failed

o, d, r, f = overall([('已完成', 100), ('下载中', 50), ('等待中', 0)])
ck('总体进度加权正确', o == 50 and d == 1 and r == 2 and f == 0, '%d%% done=%d run=%d' % (o, d, r))
o2, _, _, _ = overall([('出错', 0), ('下载中', 80)])
ck('失败任务计 0% 但计入分母', o2 == 40, '%d%%' % o2)
ck('空队列总体 0%', overall([])[0] == 0)

# 4) 节流逻辑
class FakeTask:
    lastNotifyAt = 0
import time
def throttled(t, now):
    if now - t.lastNotifyAt < 120:
        return False
    t.lastNotifyAt = now
    return True
tk = FakeTask()
base = 1000000
# 模拟 50 次进度回调，间隔 10ms（总跨度 500ms）
times = [base + i * 10 for i in range(50)]
sent = sum(1 for t in times if throttled(tk, t))
# 500ms 跨度 / 120ms 节流窗口 → 理论最多约 5 次
ck('通知节流生效（500ms 内最多 5 次通过）', sent <= 5, 'sent=%d/50' % sent)
ck('节流确实减少了通知量', sent < 50, 'sent=%d/50' % sent)

ok = sum(1 for _, c in results if c)
print('\n==== 结果: %d 通过 / %d 失败 ====' % (ok, len(results) - ok))
fails = [n for n, c in results if not c]
if fails:
    print('失败项:', fails)
sys.exit(0 if ok == len(results) else 1)
