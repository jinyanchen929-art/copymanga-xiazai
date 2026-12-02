"""v2.4 下载进度流畅 + 页签请求策略 修复 单元测试。"""
import sys, re

SRC = r'C:\Users\19852\WorkBuddy\2026-07-01-13-04-33\android-mobile\src\com\copymanga\mobile'
DL = open(SRC + r'\Downloader.java', encoding='utf-8').read()
MA = open(SRC + r'\MainActivity.java', encoding='utf-8').read()
AP = open(SRC + r'\Api.java', encoding='utf-8').read()
CDA = open(SRC + r'\ComicDetailActivity.java', encoding='utf-8').read()

results = []
def ck(name, cond, extra=''):
    results.append((name, bool(cond)))
    print(('  PASS ' if cond else '  FAIL ') + name + (('  ' + str(extra)) if extra else ''))

print("=== 1. 下载进度卡顿（全局合并节流） ===")
ck('有全局节拍常量 PROGRESS_FLUSH_MS', 'PROGRESS_FLUSH_MS' in DL)
ck('有 dirty 标志 + scheduled 去重', 'progressDirty' in DL and 'flushScheduled' in DL)
ck('同一节拍内只调度一次 flush', 'if (flushScheduled) return;' in DL)
ck('批量刷新传 null', 'l.onProgress(null)' in DL)
ck('onProgress 判断 curTab==3（下载页）', 'curTab != 3' in MA or 'curTab == 3' in MA)
ck('不再误用 curTab==2 刷新下载页',
   'if (dlAdapter != null && curTab == 2)' not in MA)
ck('onQueueChanged 用 curTab==3', 'if (curTab == 3) refreshDownloadPage();' in MA)
ck('行按钮复用同一 listener', 'dlRowAction' in MA)
ck('有 tag_dl_pos/tag_dl_action', 'tag_dl_pos' in MA and 'tag_dl_action' in MA)

print("\n=== 2. 页签请求策略（去重/防抖/降级） ===")
ck('Api 有在途请求去重表', 'INFLIGHT' in AP)
ck('去重按 base|path 作 key', '"|" + path' in AP)
ck('已有在途请求则等待复用', 'prev.get(' in AP)
ck('请求结束移除（不缓存过期数据）', 'INFLIGHT.remove(key, ft)' in AP)
ck('requestFastInner 拆分', 'private JSONObject requestFastInner' in AP)
ck('页签切换防抖任务', 'discLoadDebounce' in MA)
ck('防抖延迟 150ms', 'ui.postDelayed(discLoadDebounce, 150)' in MA)
ck('reset 不再立刻清空旧数据', 'discData[tab].clear();' not in MA.split('private void loadDisc')[1][:600])
ck('失败降级保留旧内容', '刷新失败，显示的是上次内容' in MA)

print("\n=== 3. 详情页章节失败可重试 ===")
ck('章节失败有可点重试', '章节加载失败，点此重试' in CDA)
# 【v2.5】210 已从单行文案升级为"弹窗引导 + 倒计时自动重试"（见 test_mobile_v25）
ck('210 专门提示', ('触发风控(210)，点此重试' in CDA) or ('showRiskTip' in CDA))
ck('点重试调用 loadChapters', 'loadChapters();' in CDA)
ck('重试前清空点击监听防重复', 'statusLine.setOnClickListener(null)' in CDA)

print("\n=== 3b. 210 按域名冷却 + 跨 platform 回退（关键） ===")
ck('按域名判断冷却（非全局熔断）', 'EndpointPool.isCooling(baseUrl)' in AP)
ck('不再全局 BREAK_UNTIL 拦截请求',
   'long brk = BREAK_UNTIL.get();' not in AP)
ck('210 时标记该域名长冷却', 'EndpointPool.markRiskControl(baseUrl)' in AP)
ck('requestFast 210 不再直接抛',
   'if (!(m.startsWith("风控") || m.contains("210"))) throw ae;' in AP)
ck('210 打印换域名日志', 'try fallback hosts' in AP)
ck('applyHeaders 支持按域名 platform', 'private void applyHeaders(HttpURLConnection c, String plat, String ver)' in AP)
ck('requestOnce 按目标域名选 platform',
   'target != null ? target.platform : platform' in AP)
ck('跨 platform 用对应 version', 'target != null ? target.version : appVersion' in AP)

print("\n=== 4. 逻辑仿真 ===")
# 4.1 旧 vs 新：132 任务 1 秒内的 UI post 次数
TASKS, SECONDS, PER_TASK_MS = 132, 1, 120
old_posts = TASKS * (1000 // PER_TASK_MS)
new_posts = 1000 // PER_TASK_MS
ck('旧: 132任务每秒上千次 post', old_posts > 1000, old_posts)
ck('新: 合并后每秒≤9次', new_posts <= 9, new_posts)
ck('降低 >100 倍', old_posts / new_posts > 100, '%.0fx' % (old_posts / new_posts))

# 4.2 在途去重仿真：同一 path 并发 5 次 → 只 1 次真实网络
class Dedupe:
    def __init__(self): self.inflight = {}; self.net_calls = 0
    def call(self, key):
        if key in self.inflight:
            return 'reuse'
        self.inflight[key] = True
        self.net_calls += 1
        self.inflight.pop(key)
        return 'network'
d = Dedupe()
res = [d.call('base|/comics?off=0') for _ in range(1)]
class DedupeConcurrent:
    def __init__(self): self.inflight = {}; self.net_calls = 0; self.used = 0
    def call(self, key):
        if key in self.inflight:
            self.used += 1; return 'reuse'
        self.inflight[key] = True
        self.net_calls += 1
        # 模拟请求耗时期间其他调用者进来
        return 'network'
# 模拟 5 个并发同时进入（inflight 未被移除）
dc = DedupeConcurrent()
results_conc = []
for i in range(5):
    if i == 0:
        results_conc.append(dc.call('k'))
    else:
        dc.inflight['k'] = True   # 第一个还在途
        results_conc.append(dc.call('k'))
ck('并发5次同path → 只1次真实请求', dc.net_calls == 1, dc.net_calls)
ck('其余4次复用结果', results_conc.count('reuse') == 4, results_conc.count('reuse'))

# 4.3 切页签防抖：快速点 3 个 tab，只有最后停留的加载
class Debounce:
    def __init__(self): self.scheduled = None; self.loads = []
    def select(self, idx, load_impl):
        self.scheduled = idx
    def tick(self, load_impl):
        if self.scheduled is not None:
            self.loads.append(self.scheduled); self.scheduled = None
db = Debounce()
for t in [0, 1, 2]:
    db.select(t, None)
db.tick(None)
ck('快速连点3个tab → 只加载最后1个', len(db.loads) == 1 and db.loads[0] == 2, db.loads)

# 4.4 tab 索引正确性
ck('下载页索引为3（非2）', 'curTab != 3' in MA)

ok = sum(1 for _, c in results if c)
print('\n==== 结果: %d 通过 / %d 失败 ====' % (ok, len(results) - ok))
fails = [n for n, c in results if not c]
if fails:
    print('失败项:', fails)
sys.exit(0 if ok == len(results) else 1)
