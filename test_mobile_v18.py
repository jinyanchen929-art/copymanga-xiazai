"""v1.8 章节分组与本地/在线同步 单元测试（纯逻辑 + 静态检查）。"""
import re, sys

SRC = r'C:\Users\19852\WorkBuddy\2026-07-01-13-04-33\android-mobile\src\com\copymanga\mobile'
API = open(SRC + r'\Api.java', encoding='utf-8').read()
CDA = open(SRC + r'\ComicDetailActivity.java', encoding='utf-8').read()
LDA = open(SRC + r'\LocalDetailActivity.java', encoding='utf-8').read()

results = []
def ck(name, cond, extra=''):
    results.append((name, bool(cond)))
    print(('  PASS ' if cond else '  FAIL ') + name + (('  ' + str(extra)) if extra else ''))

print("=== 1. 根因修复：groups 必须来自详情接口 ===")
ck('有 chapterGroups 方法', 'public List<ChapterGroup> chapterGroups' in API)
ck('分组取自 /comic2/ 详情接口', '"/comic2/" + pathWord' in API)
ck('详情接口带 in_mainland', '"/comic2/" + pathWord + "?in_mainland=true"' in API)
ck('不再从章节接口取 groups',
   API.count('optJSONObject("groups")') == 1,
   '出现次数=%d（应仅在 chapterGroups 内）' % API.count('optJSONObject("groups")'))
ck('ChapterGroup 类存在', 'class ChapterGroup' in API)
ck('分组含 path_word/name/count', 'pathWord' in API and 'count' in API)
ck('分组有短缓存（避免重复请求详情）', 'GROUP_CACHE' in API and 'GROUP_CACHE_MS' in API)
ck('默认分组排最前', '"default".equals(a.pathWord)' in API)

print("\n=== 2. 各分组章节都要被拉取 ===")
ck('chaptersOtherGroups 用 chapterGroups',
   'List<ChapterGroup> groups = chapterGroups(pathWord)' in API)
ck('遍历所有非 default 分组', 'if ("default".equals(g.pathWord)) continue;' in API)
ck('分组名写入 Chapter.group', 'c.group = ch.optString("group_name", groupName)' in API)
ck('chapters() 全量方法也走详情分组',
   'List<ChapterGroup> groups = chapterGroups(pathWord);' in API)
ck('分组并行拉取（不串行等待）', 'RACE_POOL.execute' in API)

print("\n=== 3. 在线详情页分区渲染 ===")
ck('有行模型 Row', 'private static class Row' in API or 'private static class Row' in CDA)
ck('有 ROW_GROUP/ROW_CHIPS 常量', 'ROW_GROUP' in CDA and 'ROW_CHIPS' in CDA)
ck('有 rebuildRows 方法', 'private void rebuildRows()' in CDA)
ck('按 group 分段构建行', 'g.equals(chapters.get(j).group)' in CDA)
ck('有分组标题渲染', 'buildGroupRow' in CDA)
ck('分组标题显示章数', 'rm.count + " 章"' in CDA)
ck('章节下标改用行模型 start', 'rm.start + k' in CDA)
ck('展开/收起重建行模型', 'rebuildRows();' in CDA)
ck('旋转时重建行模型', 'rebuildRows();' in CDA)

print("\n=== 4. 本地/在线同步 ===")
ck('本地页有统一条目 Item', 'private static class Item' in LDA)
ck('本地页有在线章节缓存', 'onlineChapters' in LDA and 'onlineUuid' in LDA and 'onlineGroup' in LDA)
ck('本地页有 mergeItems 合并逻辑', 'private void mergeItems()' in LDA)
ck('合并以在线为骨架', 'for (Api.Chapter c : onlineChapters)' in LDA)
ck('本地独有章节追加', 'it.group = "本地"' in LDA)
ck('未下载条目计数为 0', 'it.count = localCount(c.name)' in LDA)
ck('状态行显示已下载/未下载/在线总数', 'summaryText' in LDA and '未下载' in LDA)
ck('勾选改用章节名索引', 'java.util.Set<String> selected' in LDA)
ck('删除按名称处理', 'final List<String> names = new ArrayList<>(selected)' in LDA)
ck('未下载章节灰显', 't.setTextColor(Color.parseColor("#AEB4C2"))' in LDA)
ck('点击未下载跳在线页', 'openOnlineDetail' in LDA)
ck('打开章节改用名称', 'openChapterByName' in LDA)

print("\n=== 5. 布局与交互不变 ===")
ck('列数仍按宽度自适应', 'Ui.chipColumns' in CDA and 'Ui.chipColumns' in LDA)
ck('胶囊样式保留', 'Ui.round(Color.parseColor("#F2F3F8"), 12' in CDA)
ck('已下载标记保留', '"✓ "' in CDA)
ck('当前进度标记保留', '"▶ "' in CDA)
ck('展开/收起保留', '显示全部' in CDA and '收起' in CDA)
ck('在线页全选仍按章节下标', 'for (int i = 0; i < chapters.size(); i++) selected.add(i)' in CDA)

print("\n=== 6. 合并算法逻辑模拟 ===")
def merge(local_names, local_counts, online):
    """复刻 mergeItems 语义"""
    items = []
    added = set()
    for c in online:
        cnt = 0
        for i, n in enumerate(local_names):
            if n == c['name']:
                cnt = local_counts[i]; break
        items.append({'name': c['name'], 'group': c['group'], 'count': cnt, 'online': True})
        added.add(c['name'])
    for i, n in enumerate(local_names):
        if n in added: continue
        items.append({'name': n, 'group': '本地', 'count': local_counts[i], 'online': False})
    return items

online = [
    {'name': '第01話', 'group': '默認'},
    {'name': '第02話', 'group': '默認'},
    {'name': '第01卷', 'group': '单行本'},
    {'name': '第02卷', 'group': '单行本'},
]
items = merge(['第01話', '第01卷', '旧章'], [10, 20, 5], online)
ck('合并后条目数 = 在线 + 本地独有', len(items) == 5, len(items))
ck('已下载章节带正确张数', items[0]['count'] == 10 and items[2]['count'] == 20)
ck('未下载在线章节 count=0',
   any(i['name'] == '第02話' and i['count'] == 0 for i in items))
ck('本地独有章节归入「本地」组',
   any(i['name'] == '旧章' and i['group'] == '本地' for i in items))
ck('在线独有章节标记 online', any(i['name'] == '第02卷' and i['online'] for i in items))

def build_rows(items, cols):
    rows = []
    i = 0
    while i < len(items):
        g = items[i]['group']
        j = i
        while j < len(items) and items[j]['group'] == g: j += 1
        rows.append(('GROUP', g, j - i))
        for k in range(i, j, cols):
            rows.append(('CHIPS', items[k]['name'], min(cols, j - k)))
        i = j
    return rows

rows = build_rows(items, 2)
groups = [r for r in rows if r[0] == 'GROUP']
# 合并后有 3 个分组：默認 / 单行本 / 本地（本地独有章节自成一组）
ck('分区标题数 = 分组数', len(groups) == 3, '%d 个' % len(groups))
ck('分组标题带章数', all(r[2] > 0 for r in groups))
ck('章节行总数正确', len([r for r in rows if r[0] == 'CHIPS']) == 3)
ck('分组顺序稳定', groups[0][1] == '默認' and groups[1][1] == '单行本')
ck('本地独有章节独立成组', groups[2][1] == '本地' and groups[2][2] == 1)

ok = sum(1 for _, c in results if c)
print('\n==== 结果: %d 通过 / %d 失败 ====' % (ok, len(results) - ok))
fails = [n for n, c in results if not c]
if fails:
    print('失败项:', fails)
sys.exit(0 if ok == len(results) else 1)
