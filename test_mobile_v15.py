import io, re, os

BASE = r'C:\Users\19852\WorkBuddy\2026-07-01-13-04-33\android-mobile\src\com\copymanga\mobile'

def read(p):
    return io.open(p, encoding='utf-8').read()

def write(p, s):
    io.open(p, 'w', encoding='utf-8').write(s)

checks = []
def ck(name, cond, extra=''):
    checks.append((name, bool(cond), extra))

# ================= Downloader.java =================
d = read(BASE + r'\Downloader.java')

ck('Downloader 有独立图片线程池', 'imagePool()' in d and 'imgPool' in d)
ck('图片任务用 imagePool 提交', 'imagePool().execute(r)' in d)
ck('章节任务用 chapterPool 提交', 'p.execute(new Runnable()' in d)
ck('并发数来自 Prefs', 'Prefs.concurrentDownloads(ctx)' in d)
ck('断点续传：写 .part 文件', '.part' in d and 'RandomAccessFile' in d)
ck('断点续传：Range 请求头', '"Range"' in d and 'bytes=' in d)
ck('断点续传：416 视为已完成', '416' in d)
ck('断点续传：206 时追加写', '206' in d and 'append' in d)
ck('抢占式调度防重复执行', 'claimed' in d and 't.claimed = true' in d)
ck('完成后释放抢占并继续调度', 't.claimed = false' in d and 'pump();' in d)
ck('失败重试一次', 'ok = fetchImage(u, f);' in d and 'if (!ok) ok = fetchImage(u, f);' in d)
ck('线程池大小随并发数调整', 'poolSize != want' in d)
ck('线程为 daemon', 'setDaemon(true)' in d)

# ================= Prefs.java =================
pf = read(BASE + r'\Prefs.java')
ck('Prefs 有并发数配置', 'concurrentDownloads' in pf and 'setConcurrentDownloads' in pf)
ck('并发数限制 1-8', 'Math.max(1, Math.min(8, v))' in pf)

# ================= MainActivity.java =================
m = read(BASE + r'\MainActivity.java')
ck('设置页有并发数 UI', '并发下载数' in m)
ck('并发数可增减', 'concMinus' in m and 'concPlus' in m)
ck('搜索分页结束标记', 'searchNoMore' in m)
ck('搜索空结果不再无限请求', 'if (searchAdapter.getCount() == 0) return;' in m)
ck('发现页分页结束标记', 'discNoMore' in m)
ck('分类页分页结束标记', 'browseNoMore' in m)
ck('平板侧边导航', 'buildRootWide' in m)
ck('旋转重建布局', 'onConfigurationChanged' in m)

# ================= Ui.java =================
u = read(BASE + r'\Ui.java')
ck('Ui 有平板判定', 'isTablet' in u)
ck('Ui 有横屏判定', 'isLandscape' in u)
ck('Ui 有章节列数自适应', 'chipColumns' in u)
ck('Ui 无重复方法定义', u.count('public static int smallestWidthDp') == 1)

# ================= Api.java =================
a = read(BASE + r'\Api.java')
ck('Api 成功时不 disconnect（连接复用）', 'if (!ok && c != null) c.disconnect();' in a)
ck('Api 有快速请求路径', 'requestFast' in a)
ck('Api 记录成功域名', 'rememberGoodHost' in a)
ck('章节列表走快速请求', '/group/default/chapters?limit=500&offset=0&in_mainland=true");\n        collectChapters' in a or 'requestFast("/comic/" + pathWord' in a)
ck('章节内容走快速请求', 'requestFast("/comic/" + pathWord + "/chapter2/" + uuid' in a)
ck('其它分组并行拉取', 'CountDownLatch' in a)
ck('Api 无重复 requestFast 定义', a.count('private JSONObject requestFast(') == 1)

# ================= ComicDetailActivity / LocalDetailActivity =================
cd = read(BASE + r'\ComicDetailActivity.java')
ld = read(BASE + r'\LocalDetailActivity.java')
ck('在线详情章节列数自适应', 'Ui.chipColumns(ComicDetailActivity.this)' in cd)
ck('本地详情章节列数自适应', 'Ui.chipColumns(LocalDetailActivity.this)' in ld)
ck('在线详情旋转刷新', 'onConfigurationChanged' in cd)
ck('本地详情旋转刷新', 'onConfigurationChanged' in ld)

ok = sum(1 for _, c, _ in checks if c)
print('=' * 60)
for name, c, extra in checks:
    print(('  OK  ' if c else '  FAIL') + '  ' + name)
print('=' * 60)
print('%d/%d 通过' % (ok, len(checks)))
