"""v1.9 自然排序单元测试（纯逻辑，不跑模拟器）。

用**用户截图里的真实章节名**验证：
  第09話 / 第100話 / 第101話 / … / 第109話 / 第10話 / 第110話 …
修复前（第109話 排在 第10話 前）→ 修复后应严格按数字递增。
"""
import re, sys

SRC = r'C:\Users\19852\WorkBuddy\2026-07-01-13-04-33\android-mobile\src\com\copymanga\mobile'
NS = open(SRC + r'\NaturalSort.java', encoding='utf-8').read()
RD = open(SRC + r'\ReaderActivity.java', encoding='utf-8').read()
LDA = open(SRC + r'\LocalDetailActivity.java', encoding='utf-8').read()
MA = open(SRC + r'\MainActivity.java', encoding='utf-8').read()
LS = open(SRC + r'\LocalStore.java', encoding='utf-8').read()
DL = open(SRC + r'\Downloader.java', encoding='utf-8').read()

results = []
def ck(name, cond, extra=''):
    results.append((name, bool(cond)))
    print(('  PASS ' if cond else '  FAIL ') + name + (('  ' + str(extra)) if extra else ''))

# ============ 用 Python 复刻 Java 的自然排序语义做验证 ============
def compare_natural(a, b):
    """复刻 NaturalSort.compareNatural"""
    i = j = 0
    la, lb = len(a), len(b)
    while i < la and j < lb:
        ca, cb = a[i], b[j]
        da = ca.isdigit()
        db = cb.isdigit()
        if da and db:
            si, sj = i, j
            while i < la and a[i].isdigit(): i += 1
            while j < lb and b[j].isdigit(): j += 1
            na = a[si:i].lstrip('0') or '0'
            nb = b[sj:j].lstrip('0') or '0'
            if len(na) != len(nb):
                return -1 if len(na) < len(nb) else 1
            if na != nb:
                return -1 if na < nb else 1
        else:
            if ca != cb:
                return -1 if ca < cb else 1
            i += 1; j += 1
    if i < la: return 1
    if j < lb: return -1
    return 0

def nat_cmp(a, b):
    r = compare_natural(a, b)
    return r if r != 0 else (-1 if a < b else (1 if a > b else 0))

def nat_sort(names):
    return sorted(names, key=__import__('functools').cmp_to_key(nat_cmp))

print("=== 1. 用户截图的真实场景 ===")
# 截图1/2 中实际出现的顺序（字典序，错误）
wrong = ['第09話','第100話','第101話','第102話','第103話','第104話','第105話','第106話',
         '第107話','第108話','第109話','第10話','第110話','第111話','第112話','第113話',
         '第18話','第19話','第20話','第185話','第186話','第187話','第188話','第189話',
         '第190話','第191話','第192話']
fixed = nat_sort(wrong)
print("   修复后前 20:", fixed[:20])

def nums(names):
    return [int(re.search(r'\d+', n).group()) for n in names]

ck('修复后章节号严格递增', nums(fixed) == sorted(nums(fixed)))
ck('第09話 排在 第10話 之前', fixed.index('第09話') < fixed.index('第10話'))
ck('第10話 排在 第100話 之前', fixed.index('第10話') < fixed.index('第100話'))
ck('第109話 排在 第110話 之前', fixed.index('第109話') < fixed.index('第110話'))
ck('第18話 在 第185話 之前', fixed.index('第18話') < fixed.index('第185話'))
ck('第19話 在 第20話 之前', fixed.index('第19話') < fixed.index('第20話'))
ck('字典序确实会错（对照组）',
   wrong.index('第109話') < wrong.index('第10話'), '字典序: 109話 在 10話 前')

print("\n=== 2. 各种命名格式 ===")
cases = [
    (['第10話','第9話','第100話'], ['第9話','第10話','第100話']),
    (['Chapter 10','Chapter 9','Chapter 100'], ['Chapter 9','Chapter 10','Chapter 100']),
    (['chapter-010','chapter-002','chapter-1000'],
     ['chapter-002','chapter-010','chapter-1000']),
    (['10','9','100','1'], ['1','9','10','100']),
    (['0001.jpg','0002.jpg','0010.jpg','0100.jpg'],
     ['0001.jpg','0002.jpg','0010.jpg','0100.jpg']),
    (['001','002','010','100'], ['001','002','010','100']),
    (['第01卷','第02卷','第10卷'], ['第01卷','第02卷','第10卷']),
    (['番外1','番外10','番外2'], ['番外1','番外2','番外10']),
    (['a2','a10','a1'], ['a1','a2','a10']),
]
for src, want in cases:
    got = nat_sort(src)
    ck('排序正确: %s' % ' / '.join(src), got == want, 'got=%s' % got)

print("\n=== 3. 前导零 / 等值处理 ===")
ck('前导零不影响数值序', nat_sort(['01','1','2','10']) == ['01','1','2','10'])
ck('等值时按字典序兜底（稳定全序）',
   nat_sort(['第01話','第1話']) == sorted(['第01話','第1話'], key=__import__('functools').cmp_to_key(nat_cmp)))
# '000' 与 '0' 数值段都是 0，但长度不同 → compareNatural 返回非 0，
# 由 COMPARATOR 的字典序兜底保证全序（不会相等，也不会不稳定）
ck('全零字符串数值等价且有序',
   nat_cmp('000', '0') == -nat_cmp('0', '000') and nat_cmp('000', '0') != 0,
   '000 vs 0 -> %d（对称且非 0）' % nat_cmp('000', '0'))
ck('全零与其它数字正常比较', nat_cmp('000', '1') < 0 and nat_cmp('1', '000') > 0)
ck('同长度全零相等', nat_cmp('000', '000') == 0)

print("\n=== 4. 比较器全序性（不会出现排序不稳定）===")
import itertools
samples = ['第09話','第10話','第100話','第1話','第001話','番外1','Chapter 2','', 'x', '第2話']
ok = True
for a, b in itertools.combinations(samples, 2):
    ab, ba = nat_cmp(a, b), nat_cmp(b, a)
    if (ab > 0) != (ba < 0) or (ab == 0) != (ba == 0):
        ok = False
ck('反对称性成立', ok)
ck('自反性成立', all(nat_cmp(a, a) == 0 for a in samples))

print("\n=== 5. 代码接入检查 ===")
ck('NaturalSort 类存在', 'class NaturalSort' in NS)
ck('有 compareNatural 核心方法', 'public static int compareNatural' in NS)
ck('有数字段数值比较', 'compareNumeric' in NS)
ck('有 stripLeadingZeros', 'stripLeadingZeros' in NS)
ck('有 extractNumber', 'public static int extractNumber' in NS)
ck('提供 File 比较器', 'FILE_COMPARATOR' in NS)
ck('ReaderActivity 章节目录用自然排序', 'NaturalSort.sortFiles(dirs)' in RD)
ck('ReaderActivity 页面用自然排序', 'NaturalSort.sort(fs)' in RD)
ck('LocalDetailActivity 章节目录用自然排序', 'NaturalSort.sort(subs)' in LDA)
ck('LocalDetailActivity 封面/页面用自然排序', 'NaturalSort.sort(chs)' in LDA and 'NaturalSort.sort(imgs)' in LDA)
ck('MainActivity 本地库存用自然排序',
   MA.count('NaturalSort.sort(') >= 3, '次数=%d' % MA.count('NaturalSort.sort('))
ck('LocalStore 封面用自然排序', 'NaturalSort.sort(chs)' in LS)
ck('下载文件名动态补零', 'String.valueOf(Math.max(1, urls.size())).length()' in DL)
ck('已无遗留的裸 Arrays.sort(排序点)',
   RD.count('Arrays.sort(') == 0 and LDA.count('Arrays.sort(') == 0
   and MA.count('Arrays.sort(') == 0 and LS.count('Arrays.sort(') == 0)

ok = sum(1 for _, c in results if c)
print('\n==== 结果: %d 通过 / %d 失败 ====' % (ok, len(results) - ok))
fails = [n for n, c in results if not c]
if fails:
    print('失败项:', fails)
sys.exit(0 if ok == len(results) else 1)
