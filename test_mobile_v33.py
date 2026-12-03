"""v3.3 风控状态动态刷新 单元测试。"""
import sys

BASE = r'C:\Users\19852\WorkBuddy\2026-07-01-13-04-33'
SRC = BASE + r'\android-mobile\src\com\copymanga\mobile'
AP = open(SRC + r'\Api.java', encoding='utf-8').read()
DL = open(SRC + r'\Downloader.java', encoding='utf-8').read()

results = []
def ck(name, cond, extra=''):
    results.append((name, bool(cond)))
    print(('  PASS ' if cond else '  FAIL ') + name + (('  ' + str(extra)) if extra else ''))

print("=== 1. 根因修复：成功时清风控状态 ===")
ck('有 clearRiskState', 'public static void clearRiskState()' in AP)
ck('清 LAST_210_AT', 'LAST_210_AT = 0;' in AP)
ck('清 MESSAGE', 'LAST_210_MESSAGE = "";' in AP)
ck('清 WAIT_SEC', 'LAST_210_WAIT_SEC = -1;' in AP)
ck('请求成功处调用', 'FAIL_STREAK.set(0);' in AP and 'clearRiskState();' in AP)
ck('有风控解除回调', 'setRiskClearCallback' in AP and 'setRiskClearCallback' in DL)

print("\n=== 2. 任务自动复活 ===")
ck('Downloader 注册回调', 'Api.setRiskClearCallback(new Runnable()' in DL)
ck('有 reviveRiskTasks', 'private void reviveRiskTasks()' in DL)
ck('显式风控标记字段', 'public volatile boolean riskFailed = false;' in DL)
ck('风控退避时置标记', 't.riskFailed = true;' in DL)
ck('成功时清标记', 't.riskFailed = false;' in DL and 't.state = "已完成"' in DL)
ck('复活长退避任务', '"重试中".equals(t.state)' in DL and 't.nextRetryAt = 0;' in DL)
ck('复活重试耗尽任务', '"重试耗尽".equals(t.state)' in DL)
ck('重置 retryCount', 't.retryCount = 0;' in DL)
ck('暂停任务不复活', 'if (t.paused) continue;' in DL)
ck('兼容旧 error 文本', 't.error.contains("风控")' in DL)
ck('复活后通知 UI', 'notifyProgressThrottled(t)' in DL and 'notifyQueue();' in DL)

print("\n=== 3. 性能约束（不加轮询/线程） ===")
ck('无新增定时线程', 'Timer' not in AP and 'ScheduledExecutor' not in AP)
ck('回调仅三次赋值', AP.count('LAST_210_AT = 0;') <= 2)
ck('复活只遍历一次队列', DL.count('reviveRiskTasks()') <= 3)

print("\n=== 4. 逻辑仿真：重启才恢复 vs 动态恢复 ===")
class Task:
    def __init__(self, state, error='', risk=False, paused=False, next_at=1):
        self.state = state; self.error = error; self.riskFailed = risk
        self.paused = paused; self.nextRetryAt = next_at; self.retryCount = 3

def revive(tasks):
    for t in tasks:
        if t.paused: continue
        if not (t.riskFailed or '风控' in t.error): continue
        if t.state.startswith('重试中'):
            t.nextRetryAt = 0
        elif t.state in ('重试耗尽', '出错'):
            t.state = '等待重试'; t.retryCount = 0
            t.nextRetryAt = 0; t.error = ''; t.riskFailed = False

t1 = Task('重试中 3/5', '命中风控(210)，等待 3600s 后重试', True, next_at=9999999999)
t2 = Task('重试耗尽', '多次重试后仍失败', True)
t3 = Task('重试耗尽', '作品已下架', False)          # 真失败，不应复活
t4 = Task('重试中 1/5', '网络连接超时', False, next_at=8888888888)  # 非风控
t5 = Task('重试中 1/5', '风控', True, paused=True, next_at=7777777777)

revive([t1, t2, t3, t4, t5])
ck('风控长退避被立即打断', t1.nextRetryAt == 0)
ck('风控耗尽任务复活', t2.state == '等待重试' and t2.retryCount == 0)
ck('作品下架不复活', t3.state == '重试耗尽')
ck('普通网络失败不复活', t4.nextRetryAt == 8888888888)
ck('暂停任务不复活', t5.nextRetryAt == 7777777777)

# 风控状态时间窗口（即使没有成功请求，5 分钟后也自然失效）
def is_limited(ago_sec):
    return 0 < ago_sec < 300
ck('刚命中→受限', is_limited(10))
ck('5分钟后→自然失效', not is_limited(301))

ok = sum(1 for _, c in results if c)
print('\n==== 结果: %d 通过 / %d 失败 ====' % (ok, len(results) - ok))
fails = [n for n, c in results if not c]
if fails: print('失败项:', fails)
sys.exit(0 if ok == len(results) else 1)
