"""v3.0 后台下载可靠性 单元测试（静态+逻辑仿真）。"""
import re, sys

BASE = r'C:\Users\19852\WorkBuddy\2026-07-01-13-04-33'
SRC = BASE + r'\android-mobile\src\com\copymanga\mobile'
DL = open(SRC + r'\Downloader.java', encoding='utf-8').read()
SV = open(SRC + r'\DownloadService.java', encoding='utf-8').read()
MF = open(BASE + r'\android-mobile\AndroidManifest.xml', encoding='utf-8').read()

results = []
def ck(name, cond, extra=''):
    results.append((name, bool(cond)))
    print(('  PASS ' if cond else '  FAIL ') + name + (('  ' + str(extra)) if extra else ''))

print("=== 1. 前台服务（进程存活） ===")
ck('服务类存在', 'public class DownloadService extends Service' in SV)
ck('首帧 startForeground', 'startForeground(DownloadNotifier.NOTIF_ID' in SV)
ck('START_STICKY（被杀后重启）', 'return START_STICKY;' in SV)
ck('PARTIAL_WAKE_LOCK', 'PowerManager.PARTIAL_WAKE_LOCK' in SV)
ck('WakeLock 续租', 'wakeRenew' in SV and '5 * 60 * 1000L' in SV)
ck('队列持久化恢复', 'Downloader.restoreQueue(this)' in SV)
ck('清单声明服务', '<service' in MF and 'DownloadService' in MF)
ck('前台服务权限', 'FOREGROUND_SERVICE' in MF)
ck('WAKE_LOCK 权限', 'android.permission.WAKE_LOCK' in MF)
ck('网络状态权限', 'ACCESS_NETWORK_STATE' in MF)

print("\n=== 2. 网络切换恢复（本次新增） ===")
ck('有网络广播接收器', 'BroadcastReceiver netReceiver' in SV)
ck('监听 CONNECTIVITY_ACTION', 'ConnectivityManager.CONNECTIVITY_ACTION' in SV)
ck('动态注册', 'registerReceiver(netReceiver' in SV)
ck('动态注销', 'unregisterReceiver(netReceiver)' in SV)
ck('上线检测 isOnline', 'NetworkInfo ni = cm.getActiveNetworkInfo()' in SV)
ck('恢复时调用下载器', 'downloader.onNetworkRestored()' in SV)
ck('Downloader 有 onNetworkRestored', 'public void onNetworkRestored()' in DL)
ck('清零 nextRetryAt 作为信号', 't.nextRetryAt = 0;' in DL)
ck('退避循环检测信号', 'if (t.nextRetryAt == 0) return true;' in DL)
ck('有恢复日志', 'network restored' in SV)

print("\n=== 3. 断点续传（沿用既有机制） ===")
ck('.part 文件续传', 'part.exists() ? part.length()' in DL)
ck('Range 请求头', '"Range", "bytes=" + have + "-"' in DL)
ck('206 续传判定', 'code == 206' in DL)
ck('完成后 rename', 'part.renameTo(out)' in DL)
ck('队列持久化 key', 'dl_queue_v18' in DL)
ck('恢复去重（幂等）', 'q.key().equals(t.key())' in DL)

print("\n=== 4. 进度通知 ===")
ck('通知渠道创建', 'notifier.createChannel()' in SV)
ck('进度通知刷新', 'notifier.notify(DownloadNotifier.NOTIF_ID' in SV)
ck('完成通知', 'DownloadNotifier.COMPLETE_ID' in SV)
ck('进度回调驱动通知', 'public void onProgress(Downloader.Task t)' in SV)

print("\n=== 5. 逻辑仿真：网络恢复打断退避 ===")
class Task:
    def __init__(self, state, retry_at):
        self.state = state; self.nextRetryAt = retry_at; self.error = ''

def on_network_restored(tasks):
    for t in tasks:
        if t.state is not None and t.state.startswith('重试中'):
            t.nextRetryAt = 0
            t.error = '网络已恢复，立即续传'

def sleep_backoff(t, delay_ms, ticks=1):
    # 仿真：每次循环检查信号，网络恢复后立刻返回
    for _ in range(ticks):
        if t.nextRetryAt == 0: return 'interrupted'
    return 'waited'

retrying = Task('重试中 3/5', 9999999999999)
waiting = Task('等待中', 9999999999999)
on_network_restored([retrying, waiting])
ck('重试中任务被打断', sleep_backoff(retrying, 300000) == 'interrupted')
ck('正常任务不受影响', sleep_backoff(waiting, 300000) == 'waited')
ck('错误信息已更新', retrying.error == '网络已恢复，立即续传')

# 网络反复切换的幂等性
for _ in range(5):
    on_network_restored([retrying])
ck('多次恢复信号幂等', retrying.nextRetryAt == 0)

ok = sum(1 for _, c in results if c)
print('\n==== 结果: %d 通过 / %d 失败 ====' % (ok, len(results) - ok))
fails = [n for n, c in results if not c]
if fails: print('失败项:', fails)
sys.exit(0 if ok == len(results) else 1)
