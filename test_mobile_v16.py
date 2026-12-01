import io

BASE = r'C:\Users\19852\WorkBuddy\2026-07-01-13-04-33\android-mobile\src\com\copymanga\mobile'


def read(p):
    return io.open(p, encoding='utf-8').read()


def write(p, s):
    io.open(p, 'w', encoding='utf-8').write(s)


checks = []


def ck(name, cond):
    checks.append((name, bool(cond)))


# ================= Api.java =================
a = read(BASE + r'\Api.java')
ck('移动端 UA 与桌面端一致 (COPY/3.0.6)', 'static final String UA = "COPY/3.0.6"' in a)
ck('移动端有 Referer 常量', 'REFERER = "https://www.copy20.com/"' in a)
# 【v1.7】Referer 已改为随机化（Camouflage.referer()），改为校验语义：
#   必须仍然设置 Referer 头，且随机池里包含原域名
ck('移动端 API 请求带 Referer',
   'setRequestProperty("Referer"' in a and
   ('Camouflage.referer()' in a or 'setRequestProperty("Referer", REFERER)' in a))
ck('移动端 Referer 随机池含原域名', 'copy20.com' in a)
ck('移动端 API 请求带 keep-alive', 'setRequestProperty("Connection", "keep-alive")' in a)
ck('移动端有最小请求间隔限流', 'MIN_INTERVAL_MS' in a and 'rateLimit()' in a)
ck('移动端限流有全局锁', 'RATE_LOCK' in a)
ck('移动端有退避重试', 'backoffMs' in a)
ck('移动端业务错误不重试', 'startsWith("风控")' in a)
ck('移动端有熔断机制', 'BREAK_UNTIL' in a and '熔断' in a)
ck('移动端内置 mangacopy 域名', 'api.mangacopy.com' in a)
ck('移动端有 mangacopy 题材解析', 'mangacopyThemes()' in a)
ck('移动端有 mangacopy 列表解析', 'mangacopyBrowse(' in a)
ck('移动端有 HTML 实体反转义', 'htmlUnescape' in a)
ck('移动端有 Python 字面量转 JSON', 'pyLiteralToJson' in a)
ck('移动端 py 转 JSON 有安全分支', 'pyLiteralToJsonSafe' in a)
ck('移动端 requestRaw 支持重试参数', 'requestRaw(String baseUrl, String path, int maxRetry)' in a)

# ================= ImgLoader.java =================
il = read(BASE + r'\ImgLoader.java')
ck('图片加载有浏览器 UA 兜底', 'BROWSER_UA' in il)
ck('图片加载三套请求头重试', 'headerSets' in il)
ck('图片加载带 Accept 头', 'image/webp,image/*,*/*' in il)
ck('图片加载空响应会换下一套头', 'total <= 0' in il)

# ================= PagerView.java =================
pv = read(BASE + r'\PagerView.java')
ck('PagerView turn() 调用 updateWindow（黑屏修复）',
   'layoutPages();\n                // 【关键】必须重新加载新页图片，否则整屏黑（此前遗漏导致黑屏）\n                updateWindow();' in pv)
ck('PagerView 有独立 loadedUrls 标记', 'loadedUrls' in pv)
ck('PagerView 窗口外不再清 tag', 'loadedUrls.set(i, null);' in pv)

# ================= Prefs.java =================
pf = read(BASE + r'\Prefs.java')
ck('Prefs 有全局阅读模式', 'readerMode' in pf and 'setReaderMode' in pf)
ck('Prefs 有 MODE_PAGER/MODE_SCROLL 常量', 'MODE_PAGER' in pf and 'MODE_SCROLL' in pf)

# ================= ReaderActivity.java =================
ra = read(BASE + r'\ReaderActivity.java')
ck('ReaderActivity 读全局阅读模式', 'Prefs.readerMode(this)' in ra)
ck('ReaderActivity 切换时写回全局', 'Prefs.setReaderMode(this, mode)' in ra)
ck('ReaderActivity 用 Prefs 的 MODE 常量', 'MODE_PAGER = Prefs.MODE_PAGER' in ra)

# ================= MainActivity.java =================
m = read(BASE + r'\MainActivity.java')
ck('设置页有阅读模式 UI', '阅读模式' in m and '上下滚动' in m)
ck('分类页有数据源切换', 'browseSource' in m and 'mangacopy' in m)
ck('分类页切源会重载题材', 'loadBrowseThemes();' in m)
ck('分类页按源走不同接口', 'mangacopyBrowse(' in m)

# ================= 桌面端 copymanga_app.py =================
d = read(r'C:\Users\19852\WorkBuddy\2026-07-01-13-04-33\copymanga_app.py')
ck('桌面端 UA 为 COPY/3.0.6', 'UA = "COPY/3.0.6"' in d)
ck('桌面端内置 mangacopy 域名', 'api.mangacopy.com' in d)
ck('桌面端回退列表含 mangacopy', 'https://api.mangacopy.com/api/v3' in d)
ck('桌面端有全局限流', '_global_rate_limit' in d and 'MIN_REQUEST_INTERVAL' in d)
ck('桌面端有风控熔断', '_note_rate_limit' in d and 'RATE_LIMIT_BREAK_SECONDS' in d)
ck('桌面端 Session 请求带 Referer', "h.setdefault('Referer'" in d)
ck('桌面端 Session 有重试', 'for attempt in range(3)' in d)
ck('桌面端有 mangacopy 题材解析', 'def mangacopy_themes' in d)
ck('桌面端有 mangacopy 列表解析', 'def mangacopy_browse' in d)
ck('桌面端有 py 字面量转 JSON', '_py_literal_to_json' in d)
ck('桌面端分类页有数据源下拉', 'cb_source' in d)
ck('桌面端分类页走 mangacopy', 'mangacopy_browse(theme=theme' in d)

ok = sum(1 for _, c in checks if c)
print('=' * 62)
for name, c in checks:
    print(('  OK  ' if c else '  FAIL') + '  ' + name)
print('=' * 62)
print('%d/%d 通过' % (ok, len(checks)))
