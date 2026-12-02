"""v2.5 210 风控自助引导 + 自动退避重试 单元测试。"""
import sys

SRC = r'C:\Users\19852\WorkBuddy\2026-07-01-13-04-33\android-mobile\src\com\copymanga\mobile'
AP = open(SRC + r'\Api.java', encoding='utf-8').read()
CDA = open(SRC + r'\ComicDetailActivity.java', encoding='utf-8').read()

results = []
def ck(name, cond, extra=''):
    results.append((name, bool(cond)))
    print(('  PASS ' if cond else '  FAIL ') + name + (('  ' + str(extra)) if extra else ''))

print("=== 1. Api 全局 210 状态 ===")
ck('有 mark210 方法', 'public static void mark210()' in AP)
ck('有 isRiskLimited', 'public static boolean isRiskLimited()' in AP)
ck('有 riskLimitedAgoSec', 'public static long riskLimitedAgoSec()' in AP)
ck('210 判断处已埋点', AP.count('mark210();') >= 3, AP.count('mark210();'))

print("\n=== 2. 详情页 210 引导 ===")
ck('有 showRiskTip', 'private void showRiskTip()' in CDA)
ck('有取消重试 cancelRiskRetry', 'private void cancelRiskRetry()' in CDA)
ck('有 onDestroy 清理', 'protected void onDestroy()' in CDA and 'cancelRiskRetry();' in CDA)
ck('倒计时提示含换网络', '换 WiFi/流量' in CDA)
ck('弹窗说明含切换网络', '切换网络：WiFi ↔ 移动数据' in CDA)
ck('弹窗说明含开代理', '开启代理（如 clash）' in CDA)
ck('弹窗说明含已下载可离线', '已下载的漫画不受影响' in CDA)
ck('弹窗含去重试按钮', '去重试' in CDA)
ck('退避序列 20/40/80', 'new int[]{20, 40, 80}' in CDA)
ck('最多自动重试 3 次', 'riskRetryStep >= 3' in CDA)
ck('自动重试后递增步进', 'riskRetryStep++;' in CDA)
ck('手动重试重置步进', 'riskRetryStep = 0;' in CDA)
ck('弹窗只弹一次', 'riskDialogShown' in CDA)

print("\n=== 3. 逻辑仿真 ===")
# 3.1 退避序列
def backoff(step):
    return [20, 40, 80][min(step, 2)]
seq = [backoff(s) for s in range(4)]
ck('退避序列 20/40/80/80(封顶)', seq == [20, 40, 80, 80], seq)

# 3.2 最多 3 次后停止自动重试
def should_auto_retry(step):
    return step < 3
ck('step=0 自动重试', should_auto_retry(0))
ck('step=2 自动重试', should_auto_retry(2))
ck('step=3 停止自动（转手动）', not should_auto_retry(3))

# 3.3 风控有效期窗口
WINDOW = 5 * 60 * 1000
def limited(elapsed_ms):
    return elapsed_ms < WINDOW
ck('刚 210 → 受限', limited(1000))
ck('4 分钟后 → 仍受限', limited(4 * 60 * 1000))
ck('6 分钟后 → 解除', not limited(6 * 60 * 1000))

# 3.4 总等待时长（3 次自动重试）
total = sum(backoff(s) for s in range(3))
ck('3 次自动重试总等待 140s', total == 140, f'{total}s')

ok = sum(1 for _, c in results if c)
print('\n==== 结果: %d 通过 / %d 失败 ====' % (ok, len(results) - ok))
fails = [n for n, c in results if not c]
if fails:
    print('失败项:', fails)
sys.exit(0 if ok == len(results) else 1)
