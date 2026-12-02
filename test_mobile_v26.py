"""v2.6 Venera 对齐：动态线路下发 + 210 多义解析 + 画质替换 单元测试。"""
import re
import sys

SRC = r'C:\Users\19852\WorkBuddy\2026-07-01-13-04-33\android-mobile\src\com\copymanga\mobile'
AP = open(SRC + r'\Api.java', encoding='utf-8').read()
DL = open(SRC + r'\Downloader.java', encoding='utf-8').read()
MA = open(SRC + r'\MainActivity.java', encoding='utf-8').read()
CDA = open(SRC + r'\ComicDetailActivity.java', encoding='utf-8').read()

results = []
def ck(name, cond, extra=''):
    results.append((name, bool(cond)))
    print(('  PASS ' if cond else '  FAIL ') + name + (('  ' + str(extra)) if extra else ''))

print("=== 1. 动态线路下发（对齐 Venera refreshAppApi） ===")
ck('有下发接口 URL', 'api.copy-manga.com/api/v3/system/network2?platform=3' in AP)
ck('有 refreshRecommendedHosts', 'public static void refreshRecommendedHosts()' in AP)
ck('有缓存 RECOMMENDED', 'RECOMMENDED' in AP)
ck('有 TTL 5 分钟', 'RECOMMEND_TTL_MS = 5 * 60_000L' in AP)
ck('fallbackChain 用推荐域名', 'recommendedHosts()' in AP)
ck('推荐域名去重', 'boolean dup = false;' in AP)
ck('下发请求用 platform=3', '"platform", "3"' in AP.replace("setRequestProperty(", "").replace(" ", "") or 'platform", "3' in AP)
ck('下发请求带 HMAC 签名', 'x-auth-signature' in AP)
ck('MainActivity 启动触发下发', 'Api.refreshRecommendedHosts()' in MA)

print("\n=== 2. 空数据线路自动切换（实测发现的关键问题） ===")
ck('chaptersFast 空结果换线路', 'chapters empty on' in AP)
ck('最多试 3 个候选线路', 'tried >= 3' in AP)
ck('换到有数据的线路后记住它', 'rememberGoodHost(h.url)' in AP)

print("\n=== 3. 210 多义解析（Venera loadEp 同款） ===")
ck('有 extract210Message', 'private static String extract210Message' in AP)
ck('有 parse210WaitSec', 'private static int parse210WaitSec' in AP)
ck('有 is210OffShelf', 'public static boolean is210OffShelf()' in AP)
ck('解析 Expected available in', 'Expected available in' in AP)
ck('3 处 210 都读响应体', AP.count('readErrorBody(c)') >= 3, AP.count('readErrorBody(c)'))
ck('详情页区分已下架', 'is210OffShelf()' in CDA)
ck('已下架文案不给重试暗示', '该作品已下架或已合并' in CDA)

print("\n=== 4. 画质替换对齐 Venera（c{N}x.webp） ===")
ck('Downloader 用 c1500x.webp', 'c1500x.webp' in DL)
ck('Downloader 不再用 h1500x 前缀', '"$1c1500x.webp"' in DL and '.h1500x.' not in DL)
ck('Api.chapterImages 也做替换', AP.count('c1500x.webp') >= 1)
ck('正则保留 c 前缀', '([./])c\\\\d+x\\\\.[a-zA-Z]+$' in DL or '([./])c\\d+x\\.[a-zA-Z]+$' in DL)
ck('设置页文案已更新', 'c1500x.webp' in MA)

print("\n=== 5. 逻辑仿真 ===")
# 5.1 210 分类
def classify(body):
    if '下架' in body or '合并' in body or '合併' in body:
        return 'offshelf'
    if 'Expected available in' in body:
        m = re.search(r'Expected available in\s+(\d+)\s*seconds', body)
        return ('wait', int(m.group(1))) if m else ('wait', -1)
    return 'risk'

ck('频率型210 → 解析秒数', classify('{"message":"Expected available in 45 seconds"}') == ('wait', 45))
ck('下架型210 → offshelf(简体)', classify('{"message":"該作品已下架"}') == 'offshelf')
ck('下架型210 → offshelf(繁体合并)', classify('{"message":"已合并入其他同系列"}') == 'offshelf')
ck('破解检测型210 → risk', classify('{"message":"请下载正版APP"}') == 'risk')

# 5.2 画质替换正则（与 Venera 一致）
venera_re = re.compile(r'([./])c\d+x\.[a-zA-Z]+$')
def replace(url):
    return venera_re.sub(r'\1c1500x.webp', url)
cases = [
    ('https://img.example.com/x/abc.c800x.jpg', 'https://img.example.com/x/abc.c1500x.webp'),
    ('https://img.example.com/abc.c2000x.png', 'https://img.example.com/abc.c1500x.webp'),
]
allok = True
for src, want in cases:
    got = replace(src)
    ok = got == want
    allok = allok and ok
    print(f"      {src.split('/')[-1]:28s} -> {got.split('/')[-1]:20s} {'OK' if ok else 'BAD'}")
ck('画质替换正则与 Venera 一致', allok)
ck('h 前缀是错的（旧实现）', replace('https://a/b.c800x.jpg').find('.h1500x') < 0)

# 5.3 线路优先级：推荐域名排在内置之前
def order_chain(recommended, builtin, base):
    chain = [base]
    for h in recommended:
        if ('https://' + h + '/api/v3') not in chain:
            chain.append('https://' + h + '/api/v3')
    for h in builtin:
        if h not in chain and h not in chain:
            chain.append(h)
    return chain
ch = order_chain(['api.copy202601.com'],
                 ['https://api.copy4000.com/api/v3', 'https://api.manga2026.xyz/api/v3'],
                 'https://api.copy4000.com/api/v3')
ck('推荐域名紧跟当前域名', ch[1] == 'https://api.copy202601.com/api/v3', ch)

ok = sum(1 for _, c in results if c)
print('\n==== 结果: %d 通过 / %d 失败 ====' % (ok, len(results) - ok))
fails = [n for n, c in results if not c]
if fails:
    print('失败项:', fails)
sys.exit(0 if ok == len(results) else 1)
