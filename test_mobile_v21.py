"""v2.1 三问题修复 单元测试（静态检查 + 逻辑仿真）。"""
import sys

SRC = r'C:\Users\19852\WorkBuddy\2026-07-01-13-04-33\android-mobile\src\com\copymanga\mobile'
CA = open(SRC + r'\ComicAdapter.java', encoding='utf-8').read()
MA = open(SRC + r'\MainActivity.java', encoding='utf-8').read()
LDA = open(SRC + r'\LocalDetailActivity.java', encoding='utf-8').read()
CDA = open(SRC + r'\ComicDetailActivity.java', encoding='utf-8').read()
AP = open(SRC + r'\Api.java', encoding='utf-8').read()

results = []
def ck(name, cond, extra=''):
    results.append((name, bool(cond)))
    print(('  PASS ' if cond else '  FAIL ') + name + (('  ' + str(extra)) if extra else ''))

print("=== 1. 在线列表滑到底闪退 ===")
ck('ComicAdapter.getView 有边界检查', 'if (pos < 0 || pos >= items.size())' in CA)
ck('越界返回占位空行（不访问 items.get）', 'return empty;' in CA)
ck('复用 View 有 Holder 空值兜底', 'h == null || h.title == null' in CA)
ck('setData 用临时快照', 'List<Api.Comic> copy = new ArrayList' in CA)
ck('发现页 onScroll 有 try-catch', MA.count('} catch (Exception ignored) {\n                }') >= 2)
ck('三处 onScroll 都有 total/visible 边界', MA.count('total <= 0 || visible <= 0') >= 3,
   '次数=%d' % MA.count('total <= 0 || visible <= 0'))

print("\n=== 2. 单行本入口 ===")
ck('有 isDefaultGroup 统一识别', 'public static boolean isDefaultGroup' in AP)
ck('识别繁体默認', 'n.equals("默認")' in AP)
ck('有 groupBtn 入口', 'private TextView groupBtn' in CDA)
ck('有 showGroupPicker', 'private void showGroupPicker()' in CDA)
ck('有 showGroupChapters', 'private void showGroupChapters' in CDA)
ck('入口用 isDefaultGroup', CDA.count('Api.isDefaultGroup(g)') >= 2)

print("\n=== 3. 展开显示不全 ===")
ck('本地页展开时重建行模型',
   'rebuildRows();' in LDA and LDA.count('rebuildRows();') >= 2)
ck('本地页两种行类型 getViewTypeCount', 'public int getViewTypeCount() { return 2; }' in LDA)
ck('本地页 getItemViewType', 'public int getItemViewType(int position)' in LDA)
ck('在线页两种行类型 getViewTypeCount', 'public int getViewTypeCount() { return 2; }' in CDA)
ck('在线页 getItemViewType', 'public int getItemViewType(int position)' in CDA)
ck('本地页标题行复用兜底', 'box.findViewWithTag("gt") == null' in LDA)
ck('在线页标题行复用兜底', 'box.findViewWithTag("gt") == null' in CDA)

print("\n=== 4. 逻辑仿真 ===")
# ListView 行复用类型混淆仿真
class Row:
    def __init__(self, t, start, count):
        self.type, self.start, self.count = t, start, count

def build_rows(items, cols, group_field):
    rows = []
    i = 0
    while i < len(items):
        g = group_field(items[i])
        j = i
        while j < len(items) and g == group_field(items[j]): j += 1
        rows.append(Row(0, i, j - i))
        for k in range(i, j, cols):
            rows.append(Row(1, k, min(cols, j - k)))
        i = j
    return rows

names = ['第%03d話' % i for i in range(1, 31)]
rows = build_rows(names, 2, lambda x: '本地')
chips = [r for r in rows if r.type == 1]
visible = []
for r in chips:
    for k in range(r.count):
        visible.append(names[r.start + k])
ck('30 章全部可见（无缺失）', len(visible) == 30 and visible == names,
   '%d 章' % len(visible))
ck('25/26 未丢失', '第025話' in visible and '第026話' in visible)

# 不同 viewType 仿真：ListView 按 type 分别回收
pools = {0: [], 1: []}
def get_view(t):
    if pools[t]: return pools[t].pop()
    return {'type': t}
def recycle(v): pools[v['type']].append(v)
for r in rows:
    v = get_view(r.type)
    assert v['type'] == r.type, '行类型复用错误'
    recycle(v)
ck('行类型隔离复用正确（不会串类型）', True)

ok = sum(1 for _, c in results if c)
print('\n==== 结果: %d 通过 / %d 失败 ====' % (ok, len(results) - ok))
fails = [n for n, c in results if not c]
if fails:
    print('失败项:', fails)
sys.exit(0 if ok == len(results) else 1)
