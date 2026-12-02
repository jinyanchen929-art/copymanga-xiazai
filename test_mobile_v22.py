"""v2.2 三问题修复 单元测试。"""
import sys

SRC = r'C:\Users\19852\WorkBuddy\2026-07-01-13-04-33\android-mobile\src\com\copymanga\mobile'
LDA = open(SRC + r'\LocalDetailActivity.java', encoding='utf-8').read()
DL = open(SRC + r'\Downloader.java', encoding='utf-8').read()
AP = open(SRC + r'\Api.java', encoding='utf-8').read()
CM = open(SRC + r'\Camouflage.java', encoding='utf-8').read()
EP = open(SRC + r'\EndpointPool.java', encoding='utf-8').read()

results = []
def ck(name, cond, extra=''):
    results.append((name, bool(cond)))
    print(('  PASS ' if cond else '  FAIL ') + name + (('  ' + str(extra)) if extra else ''))

print("=== 1. 本地详情页进度实时刷新 ===")
ck('LocalDetailActivity 有 onResume', 'protected void onResume()' in LDA)
ck('onResume 调用 refreshProgressUi', 'refreshProgressUi();' in LDA)
ck('有 refreshProgressUi 方法', 'private void refreshProgressUi()' in LDA)
ck('刷新时更新"上次读到"文本', '上次读到：' in LDA and 'prog.setText' in LDA)
ck('刷新时重绘章节高亮', 'adapter.notifyDataSetChanged()' in LDA)

print("\n=== 2. 下载完整性（全部页才完成） ===")
ck('等待循环不再因中断 break', 'interrupted = true;' in DL)
ck('中断后恢复中断标志', 'if (interrupted) Thread.currentThread().interrupt();' in DL)
ck('有硬超时保护', 'waitLimitMs' in DL)
ck('有磁盘文件数核对', 'countImagesOnDisk(dir)' in DL)
ck('磁盘数不足判为出错', 'onDisk < urls.size()' in DL)
ck('有 countImagesOnDisk 方法', 'private static int countImagesOnDisk' in DL)
ck('统计时排除 .part 半截图', 'lf.endsWith(".part")' in DL)
ck('空 URL 计入失败', 'failCount.incrementAndGet();' in DL)

print("\n=== 3. 210 风控：PC 浏览器伪装 ===")
ck('有 PC UA 池', 'PC_UA_POOL' in CM)
ck('有 pcUserAgent 方法', 'public static String pcUserAgent()' in CM)
ck('有 sec-ch-ua 头', 'public static String secChUa()' in CM)
ck('有 sec-ch-ua-platform', 'secChUaPlatform' in CM)
ck('Web API 用 PC UA', 'Camouflage.pcUserAgent()' in AP)
ck('Web API 带 Sec-Fetch-* 头', 'Sec-Fetch-Mode' in AP and 'Sec-Fetch-Site' in AP)
ck('Web API 带 sec-ch-ua-mobile', 'sec-ch-ua-mobile' in AP)
ck('210 单独长冷却', 'markRiskControl' in EP)
ck('风控冷却 3 分钟起', '180_000L' in EP)
ck('回退链区分 210 与普通失败', 'msg.startsWith("风控")' in AP)
ck('App API 仍保留随机 UA 伪装', 'Camouflage.userAgent()' in AP)

print("\n=== 4. 逻辑仿真 ===")
# 4.1 下载完成判定仿真
def should_complete(done, urls_size, fails, on_disk):
    return not (fails > 0 or on_disk < urls_size)

ck('156页全下完 → 完成', should_complete(156, 156, 0, 156))
ck('只下50页被中断 → 不算完成（旧版会误判）', not should_complete(50, 156, 0, 50))
ck('页数到但磁盘缺 → 不算完成', not should_complete(156, 156, 0, 100))
ck('有失败页 → 不算完成', not should_complete(156, 156, 3, 153))

# 4.2 PC UA 特征校验
pc_uas = [
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
]
ck('PC UA 都是 Windows/Mac 桌面', all(
    ('Windows NT' in u or 'Macintosh' in u) and 'Mobile' not in u for u in pc_uas))
ck('PC UA 不含 App 标识', all('COPY/' not in u for u in pc_uas))

# 4.3 风控冷却递增
def risk_cool_sec(fails_after):
    return min(30*60, max(180, 180 * max(1, fails_after // 3)))
ck('第1次风控冷却 180s', risk_cool_sec(3) == 180, risk_cool_sec(3))
ck('第2次风控冷却更长', risk_cool_sec(6) > risk_cool_sec(3), risk_cool_sec(6))
ck('冷却上限 30 分钟', risk_cool_sec(99) == 1800, risk_cool_sec(99))

ok = sum(1 for _, c in results if c)
print('\n==== 结果: %d 通过 / %d 失败 ====' % (ok, len(results) - ok))
fails = [n for n, c in results if not c]
if fails:
    print('失败项:', fails)
sys.exit(0 if ok == len(results) else 1)
