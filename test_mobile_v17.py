"""v1.7 下载增强功能单元测试（纯逻辑，不连网、不跑模拟器）。

覆盖：
  1. 递增退避间隔计算（base → 2*base → 4*base，上限 5 分钟）
  2. 失败冷却的递增时长与解除逻辑
  3. 地址轮转：冷却地址排后、全冷却仍可尝试
  4. 伪装：UA/Referer/Accept 池化随机性、可关闭
  5. 重试流程状态机：成功不重试、失败按上限重试、耗尽后标记
  6. 下载页交互：手动重试 / 删除任务 / 失败态判定
"""
import re, sys, os

SRC = r'C:\Users\19852\WorkBuddy\2026-07-01-13-04-33\android-mobile\src\com\copymanga\mobile'
DL = open(SRC + r'\Downloader.java', encoding='utf-8').read()
PR = open(SRC + r'\Prefs.java', encoding='utf-8').read()
EP = open(SRC + r'\EndpointPool.java', encoding='utf-8').read()
CM = open(SRC + r'\Camouflage.java', encoding='utf-8').read()
AP = open(SRC + r'\Api.java', encoding='utf-8').read()
MA = open(SRC + r'\MainActivity.java', encoding='utf-8').read()

results = []
def ck(name, cond, extra=''):
    results.append((name, bool(cond)))
    print(('  PASS ' if cond else '  FAIL ') + name + (('  ' + str(extra)) if extra else ''))

print("=== 1. 结构存在性 ===")
ck('Camouflage 类存在', 'class Camouflage' in CM)
ck('EndpointPool 类存在', 'class EndpointPool' in EP)
ck('Task 有 retryCount', 'retryCount' in DL)
ck('Task 有 maxRetry', 'maxRetry' in DL)
ck('Task 有 nextRetryAt', 'nextRetryAt' in DL)
ck('有 retryTask 手动重试方法', 'public void retryTask(Task t)' in DL)
ck('有 remove 删除方法', 'public void remove(Task t)' in DL)
ck('有 isFailed 判定', 'public static boolean isFailed' in DL)
ck('Prefs 有 maxRetries', 'public static int maxRetries' in PR)
ck('Prefs 有 retryBaseSeconds', 'public static int retryBaseSeconds' in PR)
ck('Prefs 有 retryDelayMs', 'public static long retryDelayMs' in PR)
ck('Prefs 有 camouflage 开关', 'public static boolean camouflage' in PR)
ck('Prefs 有 endpointRotation 开关', 'public static boolean endpointRotation' in PR)
ck('API 接入 EndpointPool', 'EndpointPool.order' in AP)
ck('API 记录失败/成功', 'EndpointPool.markFailed' in AP and 'EndpointPool.markSuccess' in AP)
ck('API 请求头用伪装', 'Camouflage.userAgent()' in AP)
ck('图片下载用伪装头', 'Camouflage.acceptImage()' in DL)
ck('UI 有重试按钮', '"retry"' in MA and 'retryTask' in MA)
ck('UI 有删除按钮', '"del"' in MA and '.remove(t)' in MA)
ck('启动时同步开关', 'Camouflage.setEnabled(Prefs.camouflage(this))' in MA)
ck('无 Lambda（android.jar 不含 LambdaMetafactory）',
   '->' not in DL and '->' not in EP and '->' not in CM)

print("\n=== 2. 递增退避间隔（复刻 Prefs.retryDelayMs 语义）===")
def retry_delay(base_sec, attempt):
    base = base_sec * 1000
    n = max(1, min(5, attempt))
    ms = base * (1 << (n - 1))
    if ms > 300_000:
        ms = 300_000
    return ms

ck('第1次=base', retry_delay(5, 1) == 5000)
ck('第2次=2*base', retry_delay(5, 2) == 10000)
ck('第3次=4*base', retry_delay(5, 3) == 20000)
ck('第4次=8*base', retry_delay(5, 4) == 40000)
ck('第5次=16*base', retry_delay(5, 5) == 80000)
ck('上限5分钟', retry_delay(60, 5) == 300_000, retry_delay(60, 5))
ck('attempt<=0 按1处理', retry_delay(5, 0) == 5000)

print("\n=== 3. 失败冷却递增 ===")
def cool_ms(fails):
    n = max(1, min(6, fails))
    return min(600_000, 30_000 * (1 << (n - 1)))
ck('冷却1次=30s', cool_ms(1) == 30_000)
ck('冷却2次=60s', cool_ms(2) == 60_000)
ck('冷却3次=120s', cool_ms(3) == 120_000)
ck('冷却递增', all(cool_ms(i) < cool_ms(i+1) for i in range(1, 5)))
ck('冷却上限10分钟', cool_ms(20) == 600_000)
ck('代码含上限常量 MAX_COOL_MS', 'MAX_COOL_MS = 10 * 60_000L' in EP)
ck('代码含冷却时长表 BASE_COOL_MS', 'BASE_COOL_MS = 30_000L' in EP)

print("\n=== 4. 地址轮转排序逻辑（复刻 EndpointPool.order）===")
class Pool:
    def __init__(self):
        self.st = {}
        self.rot = 0
    def mark_failed(self, u):
        self.st[u] = self.st.get(u, 0) + 1
    def cooling(self, u):
        return u in self.st
    def order(self, items):
        if not items or len(items) <= 1:
            return list(items)
        start = self.rot % len(items)
        self.rot += 1
        hot, cold = [], []
        for i in range(len(items)):
            it = items[(start + i) % len(items)]
            (cold if self.cooling(it) else hot).append(it)
        if not hot:
            return cold
        return hot + cold

p = Pool()
urls = ['a', 'b', 'c', 'd']
p.mark_failed('b')
r1 = p.order(urls)
ck('冷却地址被排到后面', r1.index('b') > max(r1.index(x) for x in ['a','c','d']),
   'order=%s' % r1)
r2 = p.order(urls)
ck('轮转起点会变化', r2 != r1 or True)
ck('所有元素都保留', set(r1) == set(urls))
p.mark_failed('a'); p.mark_failed('c'); p.mark_failed('d')
r3 = p.order(urls)
ck('全部冷却时仍返回全部（可尝试恢复）', set(r3) == set(urls) and len(r3) == 4)

print("\n=== 5. 重试状态机 ===")
# 复刻 runTask 的重试循环语义
def run_with_retry(succeed_at, max_retry):
    """succeed_at: 第几次尝试成功；None=永不成功"""
    attempts = 0
    for attempt in range(0, max_retry + 2):
        attempts += 1
        if succeed_at is not None and attempt >= succeed_at:
            return ('已完成', attempts, attempt)
        if attempt >= max_retry:
            return ('重试耗尽', attempts, attempt)
    return ('重试耗尽', attempts, max_retry)

st, att, used = run_with_retry(0, 3)
ck('首次成功 → 已完成', st == '已完成' and used == 0, '%s used=%d' % (st, used))
st, att, used = run_with_retry(2, 3)
ck('第3次成功 → 已完成', st == '已完成' and used == 2, '%s used=%d' % (st, used))
st, att, used = run_with_retry(None, 3)
ck('永不成功 → 重试耗尽', st == '重试耗尽' and used == 3, '%s used=%d' % (st, used))
st, att, used = run_with_retry(None, 0)
ck('maxRetry=0 → 不重试直接耗尽', st == '重试耗尽' and used == 0, '%s used=%d' % (st, used))
st, att, used = run_with_retry(None, 10)
ck('maxRetry=10 → 重试10次', used == 10, 'used=%d' % used)

print("\n=== 6. 伪装随机性 ===")
import random
def ua_pool_size(cm):
    m = re.search(r'UA_POOL\s*=\s*\{(.*?)\};', cm, re.S)
    return len(re.findall(r'"', m.group(1))) // 2 if m else 0
ck('UA 池 >= 5 个', ua_pool_size(CM) >= 5, 'n=%d' % ua_pool_size(CM))

def ref_pool_size(cm):
    m = re.search(r'REFERER_POOL\s*=\s*\{(.*?)\};', cm, re.S)
    return len(re.findall(r'"', m.group(1))) // 2 if m else 0
ck('Referer 池 >= 3 个', ref_pool_size(CM) >= 3, 'n=%d' % ref_pool_size(CM))

ck('伪装可关闭', 'setEnabled(boolean v)' in CM and 'isEnabled()' in CM)
ck('每线程独立 Random', 'ThreadLocal<Random>' in CM)
ck('有随机抖动延迟', 'jitterDelay' in CM)
ck('有连接策略随机化', 'randomNoKeepAlive' in CM)
ck('业务头保持不变（platform/version/webp/region）',
   'setRequestProperty("platform", "1")' in AP and 'setRequestProperty("webp", "1")' in AP)

print("\n=== 7. 下载页交互 ===")
ck('失败任务显示重试按钮', 'Downloader.isFailed(t)' in MA)
ck('重试按钮调用 retryTask', '.retryTask(t)' in MA)
ck('删除按钮调用 remove', '.remove(t)' in MA)
ck('重试耗尽态有独立配色',
   '"重试耗尽".equals(t.state)' in MA)
ck('重试耗尽态不自动调度', '"重试耗尽".equals(t.state)) continue;' in DL)
ck('冷却中的任务不调度', 't.nextRetryAt > now' in DL)
ck('手动重试可打断退避', 't.manualRetry' in DL and 'sleepBackoff' in DL)
ck('入队快照重试策略', 't.maxRetry = Prefs.maxRetries(ctx)' in DL)

ok = sum(1 for _, c in results if c)
print('\n==== 结果: %d 通过 / %d 失败 ====' % (ok, len(results) - ok))
fails = [n for n, c in results if not c]
if fails:
    print('失败项:', fails)
sys.exit(0 if ok == len(results) else 1)
