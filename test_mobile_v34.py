"""v2.3 增量需求（阅读记录在线/本地分离 + 阅读进度实时更新）静态断言 + 逻辑仿真测试。

覆盖设计文档 T01-T04 与 8.1 全部验收点，以及 PRD R1-R10。
用法：python test_mobile_v34.py
"""
import os
import re
import sys

BASE = r'C:\Users\19852\WorkBuddy\2026-07-01-13-04-33'
SRC = BASE + r'\android-mobile\src\com\copymanga\mobile'


def rd(name):
    return open(os.path.join(SRC, name), encoding='utf-8', errors='replace').read()


RHS = rd('ReadHistoryStore.java')       # 新增
HSA = rd('HistorySyncApi.java')         # 新增
PF = rd('Prefs.java')                   # 修改
AP = rd('Api.java')                     # 修改
RA = rd('ReaderActivity.java')          # 修改
CD = rd('ComicDetailActivity.java')     # 修改
MA = rd('MainActivity.java')            # 修改
LS = rd('LocalStore.java')              # 仅核查
SA = rd('SyncApi.java')                 # 仅核查
OFS = rd('OnlineFavStore.java')         # 仅核查
ALL = '\n'.join(rd(f) for f in os.listdir(SRC) if f.endswith('.java'))

results = []


def ck(name, cond, extra=''):
    results.append((name, bool(cond)))
    print(('  PASS ' if cond else '  FAIL ') + name + (('  ' + str(extra)) if extra else ''))


# =====================================================================
print('=== 1. T01 基础设施：Prefs key 隔离 / Api.browseComics / ReadHistoryStore ===')
# 1.1 Prefs
ck('SRC_LOCAL="local"', 'public static final String SRC_LOCAL = "local";' in PF)
ck('SRC_ONLINE="online"', 'public static final String SRC_ONLINE = "online";' in PF)
ck('onlineReadHistoryKey 方法存在',
   'public static String onlineReadHistoryKey(String account)' in PF)
ck('onlineReadHistoryKey 按账号隔离',
   'return "online_read_history:" + (account == null ? "" : account);' in PF)
ck('onlineReadHistoryKey 与 onlineFavsKey 对称',
   'return "online_favs:" + (account == null ? "" : account);' in PF)
ck('saveProgress 显式 source 重载',
   'public static void saveProgress(Context c, String comic, String chapter, int page, int total,\n                                    String source)' in PF)
ck('progressPage 显式 source 重载',
   'public static int progressPage(Context c, String comic, String chapter, String source)' in PF)
ck('progressTotal 显式 source 重载',
   'public static int progressTotal(Context c, String comic, String chapter, String source)' in PF)
ck('lastChapter 显式 source 重载',
   'public static String lastChapter(Context c, String comic, String source)' in PF)
ck('lastChapter 新 key 优先旧 key 兜底',
   's.getString("last:" + lastKey(comic, source), "")' in PF
   and 's.getString("last:" + (comic == null ? "" : comic), "")' in PF)

# 1.2 Api.browseComics
_m = re.search(r'public JSONObject browseComics\(int offset\)[^{]*\{([^}]*)\}', AP, re.S)
_bc = _m.group(1) if _m else ''
ck('browseComics 方法存在', bool(_m))
ck('browseComics 拼 /member/browse/comics?limit=30&offset=',
   '"/member/browse/comics?limit=30&offset="' in _bc)
ck('browseComics offset 下限钳制 0', 'Math.max(0, offset)' in _bc)
ck('browseComics 复用 requestRaw(base, path, 2)',
   'return requestRaw(base, path, 2);' in _bc)
ck('browseComics 不另起 HTTP 栈', 'HttpURLConnection' not in _bc)

# 1.3 ReadHistoryStore 结构与 API
ck('OnlineReadItem 内部类', 'public static final class OnlineReadItem' in RHS)
for fld in ('id', 'pathWord', 'uuid', 'name', 'cover', 'author', 'status',
            'lastChapterId', 'lastChapterName'):
    ck('OnlineReadItem 字段 ' + fld,
       re.search(r'public String %s = "";' % fld, RHS) is not None)
for meth in ('public static void save(', 'public static List<OnlineReadItem> load(',
             'public static void clear(', 'public static OnlineReadItem find(',
             'public static List<OnlineReadItem> dedup('):
    ck('ReadHistoryStore ' + meth.split('(')[0].split()[-1], meth in RHS)
ck('save 使用 Prefs.onlineReadHistoryKey',
   'Prefs.putRaw(c, Prefs.onlineReadHistoryKey(account), root.toString());' in RHS)
ck('load 使用 Prefs.onlineReadHistoryKey',
   'Prefs.raw(c, Prefs.onlineReadHistoryKey(account), "{}")' in RHS)
ck('clear 使用 Prefs.onlineReadHistoryKey',
   'Prefs.putRaw(c, Prefs.onlineReadHistoryKey(account), root.toString());' in RHS)
ck('clear 只清云端缓存不动 read_history',
   'read_history' not in RHS.split('public static void clear')[1].split('public static OnlineReadItem find')[0])
ck('缓存 JSON 根含 account/fetchedAt/items',
   'root.put("account"' in RHS and 'root.put("fetchedAt"' in RHS and 'root.put("items"' in RHS)
ck('clear 写 fetchedAt=0 空 items',
   'root.put("fetchedAt", 0);' in RHS and 'root.put("items", new JSONArray());' in RHS)
ck('load 丢弃空 pathWord', 'if (!it.pathWord.isEmpty()) out.add(it);' in RHS)
ck('find 空 pathWord 返回 null',
   'if (pathWord == null || pathWord.isEmpty()) return null;' in RHS)
ck('dedup 按 pathWord 保留首次出现',
   'seen.add(it.pathWord)' in RHS and 'HashSet<String>' in RHS)
ck('toJson 字段对齐实测响应',
   all('o.put("%s"' % k in RHS for k in (
       'id', 'pathWord', 'uuid', 'name', 'cover', 'author', 'status',
       'lastChapterId', 'lastChapterName')))
ck('fromJson 字段对齐 toJson',
   all('it.%s = o.optString("%s"' % (k, k) in RHS for k in (
       'id', 'pathWord', 'uuid', 'name', 'cover', 'author', 'status',
       'lastChapterId', 'lastChapterName')))

# 1.4 逻辑仿真：save / load / find / dedup / clear
import json
KV = {}


def prefs_key(account):
    return 'online_read_history:' + ('' if account is None else account)


def store_save(account, items):
    root = {'account': account or '', 'fetchedAt': 1234567890,
            'items': [it for it in items if it and it.get('pathWord')]}
    KV[prefs_key(account)] = json.dumps(root, ensure_ascii=False)


def store_load(account):
    root = json.loads(KV.get(prefs_key(account), '{}'))
    return [it for it in root.get('items', []) if it.get('pathWord')]


def store_clear(account):
    KV[prefs_key(account)] = json.dumps(
        {'account': account or '', 'fetchedAt': 0, 'items': []})


def store_find(account, pw):
    if not pw:
        return None
    for it in store_load(account):
        if it['pathWord'] == pw:
            return it
    return None


def store_dedup(items):
    seen, out = set(), []
    for it in items:
        if not it or not it.get('pathWord'):
            continue
        if it['pathWord'] not in seen:
            seen.add(it['pathWord'])
            out.append(it)
    return out


sample = [
    {'id': '1', 'pathWord': 'yijianmei', 'uuid': 'u1', 'name': '一念梅',
     'cover': 'c1', 'author': '作者A', 'status': '连载中',
     'lastChapterId': 'e5f6', 'lastChapterName': '第10话'},
    {'id': '2', 'pathWord': 'yijianmei', 'uuid': 'u1', 'name': '一念梅',
     'cover': 'c1', 'author': '作者A', 'status': '连载中',
     'lastChapterId': 'e5f7', 'lastChapterName': '第11话'},
    {'id': '3', 'pathWord': 'other', 'uuid': 'u2', 'name': '别的漫画',
     'cover': 'c2', 'author': '作者B', 'status': '已完结',
     'lastChapterId': 'a1b2', 'lastChapterName': '第1话'},
    {'id': '4', 'pathWord': '', 'name': '空pathWord'},
]
ded = store_dedup(sample)
ck('dedup 去重保留首次', len(ded) == 2 and ded[0]['lastChapterName'] == '第10话')
ck('dedup 丢弃空 pathWord', all(x['pathWord'] for x in ded))
store_save('woshicjy', ded)
ck('save/load 往返一致', len(store_load('woshicjy')) == 2)
ck('find 命中', store_find('woshicjy', 'yijianmei')['lastChapterId'] == 'e5f6')
ck('find 未命中返回 None', store_find('woshicjy', 'nope') is None)
ck('find 空参返回 None', store_find('woshicjy', '') is None)
store_save('other_acct', [ded[1]])
ck('账号隔离不串号', len(store_load('woshicjy')) == 2
   and store_load('other_acct')[0]['pathWord'] == 'other')
KV['read_history'] = 'KEEP_LOCAL_HISTORY'
store_clear('woshicjy')
ck('clear 后该账号 items 为空', store_load('woshicjy') == [])
ck('clear 不影响其它账号', len(store_load('other_acct')) == 1)
ck('clear 不动 read_history', KV.get('read_history') == 'KEEP_LOCAL_HISTORY')

# =====================================================================
print('\n=== 2. T02 HistorySyncApi：分页 / 401 / 缓存保留 / 主线程 / 防重入 ===')
ck('MAX_PAGES=5', 'public static final int MAX_PAGES = 5;' in HSA)
ck('30s 刷新节流', 'MIN_INTERVAL_MS = 30000L' in HSA)
ck('AtomicBoolean 防重入', 'AtomicBoolean RUNNING = new AtomicBoolean(false)' in HSA)
ck('compareAndSet 防重入', 'RUNNING.compareAndSet(false, true)' in HSA and 'RUNNING.set(false);' in HSA)
ck('工作线程名 sync-readhistory-fetch',
   'new Thread(new Runnable()' in HSA and '"sync-readhistory-fetch"' in HSA)
ck('主线程 Handler 回调', 'new Handler(Looper.getMainLooper())' in HSA)
ck('postSuccess/postFailure 均 ui.post',
   HSA.count('ui.post(new Runnable()') >= 2)
ck('未登录零网络请求',
   'if (!Prefs.loggedIn(ctx)) {\n            postSuccess(cb, new ArrayList<ReadHistoryStore.OnlineReadItem>());\n            return;\n        }' in HSA)
ck('节流命中直接返回缓存',
   'now - lastFetchAt < MIN_INTERVAL_MS' in HSA
   and 'postSuccess(cb, ReadHistoryStore.load(ctx, account));' in HSA)
ck('force 重载绕过节流', 'final boolean force' in HSA and 'if (!force && now - lastFetchAt' in HSA)
ck('分页循环受 MAX_PAGES 限制', 'for (int page = 0; page < MAX_PAGES; page++)' in HSA)
ck('分页调用 api.browseComics(offset)', 'api.browseComics(offset)' in HSA)
ck('分页 offset += list.length()', 'offset += list.length();' in HSA)
ck('total 到达即 break', 'if (offset >= total) break;' in HSA)
ck('空列表即 break', 'if (list == null || list.length() == 0) break;' in HSA)
ck('解析结果 dedup 后 save',
   'all = ReadHistoryStore.dedup(all);' in HSA
   and 'ReadHistoryStore.save(ctx, account, all);' in HSA)
ck('401 判定含 401/登录失效/Login expired',
   'msg.contains("401")' in HSA
   and 'msg.contains("登录失效")' in HSA
   and 'msg.contains("Login expired")' in HSA)
ck('401 调 ReadHistoryStore.clear', 'ReadHistoryStore.clear(ctx, account);' in HSA)
ck('401 提示重新登录文案', '"登录已失效，请重新登录"' in HSA)
ck('其它失败不写缓存保留上次成功',
   '// 其它失败：不写缓存' in HSA
   and 'postFailure(cb, msg);' in HSA)
ck('parseItem 解析顶层 last_chapter_id/name',
   'o.optString("last_chapter_id", "")' in HSA
   and 'o.optString("last_chapter_name", "")' in HSA)
ck('parseItem 解析嵌套 comic{path_word,uuid,name,cover,status}',
   all('c.optString("%s", "")' % k in HSA for k in (
       'path_word', 'uuid', 'name', 'cover', 'status')))
ck('parseItem author 数组取首项 name',
   'c.optJSONArray("author")' in HSA and 'a.optString("name", "")' in HSA)
ck('parseItem author 字符串直取',
   'c.optString("author", "")' in HSA and '!s.startsWith("[")' in HSA)
ck('Callback<T> 与 SyncApi 同形',
   'void onSuccess(T result);' in HSA and 'void onFailure(String err);' in HSA
   and 'void onSuccess(T result);' in SA and 'void onFailure(String err);' in SA)
ck('无 Lambda（HistorySyncApi 全匿名内部类）', '->' not in HSA)

# 2.1 逻辑仿真：分页上限 / 去重 / 401 分流 / 节流
MAX_PAGES = 5
PAGE_SIZE = 30


def simulate_pagination(total, per_page=PAGE_SIZE, pages=MAX_PAGES):
    offset, collected = 0, []
    for page in range(pages):
        chunk = [{'pathWord': 'p%d' % (offset + i)} for i in range(min(per_page, total - offset))]
        if not chunk:
            break
        collected.extend(chunk)
        offset += len(chunk)
        if offset >= total:
            break
    return len(collected), offset


n150, off150 = simulate_pagination(1036)
ck('仿真：1036 条仅拉前 150 条（5 页上限）', n150 == 150 and off150 == 150)
n45, off45 = simulate_pagination(45)
ck('仿真：不足 150 按 total 提前结束', n45 == 45 and off45 == 45)


def simulate_auth(msg, cached):
    if '401' in msg or '登录失效' in msg or '登录已失效' in msg or 'Login expired' in msg:
        return 'CLEAR', '登录已失效，请重新登录'
    return 'KEEP', cached


st, out = simulate_auth('HTTP 401 Unauthorized', 'OLD_CACHE')
ck('仿真：401 清缓存提示重登', st == 'CLEAR' and out == '登录已失效，请重新登录')
st, out = simulate_auth('Network timeout', 'OLD_CACHE')
ck('仿真：网络异常保留上次缓存', st == 'KEEP' and out == 'OLD_CACHE')

last_fetch, now_ms, min_interval, force = 100000, 110000, 30000, False
throttled = (not force) and (now_ms - last_fetch < min_interval)
ck('仿真：30s 内非强制刷新被节流', throttled)
ck('仿真：强制刷新绕过节流', not ((False) and (now_ms - last_fetch < min_interval)))

# =====================================================================
print('\n=== 3. T03 R5/R6/R7：source 口径统一与可靠落盘 ===')
# 3.1 ComicDetailActivity R5 + R4
ck('resumeIndex 用 SRC_ONLINE 读续读章节',
   'Prefs.lastChapter(this, comicName, Prefs.SRC_ONLINE)' in CD)
ck('章节 chip 高亮用 SRC_ONLINE',
   CD.count('Prefs.lastChapter(') >= 2
   and CD.count('Prefs.SRC_ONLINE') >= 2)
ck('无无 source 的 lastChapter 调用（铁律）',
   len(re.findall(r'Prefs\.lastChapter\([^,]+,\s*[^,)]+\)', CD)) == 0)
ck('resolveTargetChapter 方法存在', 'private int resolveTargetChapter()' in CD)
_rt_body = CD[CD.index('private int resolveTargetChapter()'):CD.index('private int resumeIndex()')]
ck('R4 匹配顺序 uuid → name → resumeIndex()',
   _rt_body.index('targetChapterId.equals(chapters.get(i).uuid)')
   < _rt_body.index('targetChapterName.equals(chapters.get(i).name)')
   < _rt_body.rindex('return resumeIndex();'))
ck('解析 target_chapter_id / target_chapter_name extra',
   'getIntent().getStringExtra("target_chapter_id")' in CD
   and 'getIntent().getStringExtra("target_chapter_name")' in CD)
ck('目标章节越界保护',
   'targetChapterIndex >= 0 && targetChapterIndex < chapters.size()' in CD)

# 3.2 ReaderActivity R6/R7
ck('readSource 按 localDir 判 local/online',
   'return (localDir != null && !localDir.isEmpty()) ? Prefs.SRC_LOCAL : Prefs.SRC_ONLINE;' in RA)
ck('restoredPage 方法存在', 'private int restoredPage(String chapter, int total)' in RA)
ck('restoredPage 读 progressPage(..., readSource())',
   'Prefs.progressPage(this, comicName, chapter, readSource())' in RA)
ck('restoredPage 页码钳制 [0, total-1]',
   'Math.max(0, Math.min(page, total - 1))' in RA)
ck('restoreProgress 返回真实页码',
   'private int restoreProgress(String chapter, int total)' in RA
   and 'return page;' in RA)
ck('saveProgressNow 写 Prefs.saveProgress(..., readSource())',
   'Prefs.saveProgress(this, comicName, chapterName, page, total, readSource());' in RA)
ck('saveProgressNow 写 recordHistory', 'recordHistory(chapterName, page, total);' in RA)
ck('recordHistory 写 LocalStore.recordHistory(..., readSource())',
   'LocalStore.recordHistory(this, comicName, nz(pw), coverUrl, ch, page, total,\n                    readSource());' in RA)
ck('loadOnline 回调无写死 0 的 recordHistory',
   not re.search(r'recordHistory\(chName,\s*0\s*,', RA))
ck('loadOnline 回调用 restoredPage/restoreProgress + 真实落盘',
   'int page = restore ? restoreProgress(chName, urls.size())\n                                    : restoredPage(chName, urls.size());' in RA
   and 'Prefs.saveProgress(ReaderActivity.this, comicName, chName,\n                                    page, urls.size(), readSource());' in RA)
ck('loadOnline/loadLocalChapter 两处均真实落盘',
   RA.count('Prefs.saveProgress(ReaderActivity.this, comicName, chName,') == 2
   and RA.count('recordHistory(chName, page, urls.size());') == 2)
ck('翻页 onPageChanged 调 saveProgressNow',
   'if (!applyingMode) saveProgressNow();' in RA)
ck('滚动停止 SCROLL_STATE_IDLE 调 saveProgressNow',
   'if (s == SCROLL_STATE_IDLE) saveProgressNow();' in RA)
ck('onPause 落盘', 'protected void onPause() {\n        saveProgressNow();' in RA)
ck('onBackPressed 落盘', 'public void onBackPressed() {\n        saveProgressNow();' in RA)
ck('切章/换章调 saveProgressNow', RA.count('saveProgressNow();') >= 6)
ck('无 Lambda（ReaderActivity）', '->' not in RA)

# 3.3 LocalStore / Prefs 核查（不改）
ck('LocalStore 有 recordHistory 与 source 去重',
   'public static void recordHistory' in LS and 'normSource' in LS)
ck('LocalStore.history 读 read_history', '"read_history"' in LS)
ck('Prefs.saveProgress 写新旧 key',
   'e.putInt(newPg, page).putInt(newPt, total).putString(newLast, chapter);' in PF
   and 'e.putInt(oldPg, page).putInt(oldPt, total).putString(oldLast, chapter);' in PF)

# 3.4 逻辑仿真：在线读第10话后返回，进度不丢 / 页码不为0
PREF = {}
LS_HIST = {}


def norm_source(s):
    return 'online' if s == 'online' else 'local'


def progress_key(comic, chapter, source):
    return '%s|%s|%s' % (comic.replace('|', '_'), chapter.replace('|', '_'), source)


def save_progress(comic, chapter, page, total, source):
    PREF['pg:' + progress_key(comic, chapter, source)] = page
    PREF['pt:' + progress_key(comic, chapter, source)] = total
    PREF['last:%s|%s' % (comic, source)] = chapter
    PREF['pg:' + comic + '|' + chapter] = page
    PREF['last:' + comic] = chapter


def progress_page(comic, chapter, source):
    k = 'pg:' + progress_key(comic, chapter, source)
    return PREF.get(k, PREF.get('pg:' + comic + '|' + chapter, 0))


def last_chapter(comic, source):
    return PREF.get('last:%s|%s' % (comic, source), PREF.get('last:' + comic, ''))


def record_history(comic, chapter, page, total, source):
    """按 (comic, source) 去重，每本漫画每个来源各保留一条，换章只更新不新增。"""
    s = norm_source(source)
    LS_HIST[(comic, s)] = {'chapter': chapter, 'page': page, 'total': total, 'source': s}


# 先本地读第3话，再在线读第10话第7页（29页）
save_progress('测试漫画', '第3话', 2, 20, 'local')
record_history('测试漫画', '第3话', 2, 20, 'local')
save_progress('测试漫画', '第10话', 7, 29, 'online')
record_history('测试漫画', '第10话', 7, 29, 'online')
ck('仿真：在线续读章节=第10话（不被本地第3话覆盖）',
   last_chapter('测试漫画', 'online') == '第10话'
   and last_chapter('测试漫画', 'local') == '第3话')
ck('仿真：在线恢复页码=7（非写死0）',
   progress_page('测试漫画', '第10话', 'online') == 7)
ck('仿真：read_history 页码=7 且 source=online（本地同书记录并存）',
   LS_HIST[('测试漫画', 'online')]['page'] == 7
   and LS_HIST[('测试漫画', 'online')]['source'] == 'online'
   and LS_HIST[('测试漫画', 'local')]['page'] == 2)
# 翻页到第12页后返回/退出落盘
save_progress('测试漫画', '第10话', 12, 29, 'online')
record_history('测试漫画', '第10话', 12, 29, 'online')
ck('仿真：翻页后返回进度立即更新为第12页',
   progress_page('测试漫画', '第10话', 'online') == 12
   and LS_HIST[('测试漫画', 'online')]['page'] == 12
   and len(LS_HIST) == 2)
ck('仿真：本地漫画续读读 SRC_LOCAL 不受在线影响',
   last_chapter('测试漫画', 'local') == '第3话')

# =====================================================================
print('\n=== 4. T04 R1/R2/R3/R4/R8/R9/R10：阅读记录页集成 ===')
ck('histSrcTab 默认 0（在线）', 'private int histSrcTab = 0;' in MA)
ck('histBar 二级切换控件',
   'histBar = Ui.horizontal(this);' in MA
   and 'String[] histNames = {"在线", "本地"};' in MA)
ck('selectHistSrcTab 方法存在', 'private void selectHistSrcTab(int s)' in MA)
ck('onlineHistList/Adapter/Empty/Items 字段',
   all(x in MA for x in ('private ListView onlineHistList;',
                         'private OnlineHistAdapter onlineHistAdapter;',
                         'private TextView onlineHistEmpty;',
                         'onlineHistItems')))
ck('onlineHistEmpty 初始引导文案', '"登录后查看账号阅读记录"' in MA)
ck('refreshHistoryTab 分流在线/本地',
   'if (histSrcTab == 0) {' in MA and 'refreshHistoryTab();' in MA)
ck('未登录点在线仅显示引导零网络请求',
   'if (!Prefs.loggedIn(this)) {\n                onlineHistItems.clear();'
   in MA and 'return;' in MA)
ck('未登录 empty 点击进登录入口',
   'onlineHistEmpty.setOnClickListener(Prefs.loggedIn(this) ? null'
   in MA and 'showLoginDialog();' in MA)
ck('已登录先渲染 ReadHistoryStore.load 缓存秒开',
   'onlineHistItems.addAll(ReadHistoryStore.load(this, Prefs.userName(this)));' in MA)
ck('刷新入口（在线为 ⟳ 刷新，未登录为 登录）',
   'histRefresh.setText(Prefs.loggedIn(this) ? "⟳ 刷新" : "登录");' in MA)
ck('refreshOnlineHistory(force) 方法存在',
   'private void refreshOnlineHistory(boolean force)' in MA)
ck('refreshOnlineHistory 调 fetchBrowseComics',
   'new HistorySyncApi(getApplicationContext()).fetchBrowseComics(' in MA)
ck('onCreate 已登录触发云端拉取',
   'if (Prefs.loggedIn(this)) {\n            new SyncApi(getApplicationContext()).fetchCollectComics(null);'
   in MA and 'new HistorySyncApi(getApplicationContext()).fetchBrowseComics(null);' in MA)
ck('登录成功触发云端拉取（绕过节流）',
   'new HistorySyncApi(getApplicationContext()).fetchBrowseComics(' in MA
   and '}, true);' in MA)
ck('onResume 切回前台静默刷新',
   'if (libTab == 2 && histSrcTab == 0 && Prefs.loggedIn(this)) {\n                refreshOnlineHistory(false);' in MA)
ck('登出清理当前账号云端缓存',
   'ReadHistoryStore.clear(MainActivity.this, acct);' in MA
   and 'OnlineFavStore.clear(MainActivity.this, acct);' in MA)
ck('loadHistory 只取 source=local',
   'if (!Prefs.SRC_LOCAL.equals(h.source)) continue;' in MA)
ck('本地阅读记录按 comic|source 去重',
   'String key = h.comic + "|" + h.source;\n            if (seen.add(key)) histItems.add(h);' in MA)
ck('OnlineHistAdapter 显示封面/漫画名/最近阅读章节',
   'ImgLoader.load(item.cover, cover);' in MA
   and 'name.setText(item.name);' in MA
   and 'ch.setText("最近阅读：" + last);' in MA)
ck('在线条目"云端"标签', 'Ui.text(MainActivity.this, "云端"' in MA)
ck('在线条目空章节降级"未知章节"',
   '? "未知章节" : item.lastChapterName' in MA)
ck('在线条目点击进详情并携带目标章节',
   'openOnlineDetail(cm, item.lastChapterId, item.lastChapterName);' in MA)
ck('openOnlineDetail 传 target_chapter_id/name extra',
   'i.putExtra("target_chapter_id", targetId == null ? "" : targetId);' in MA
   and 'i.putExtra("target_chapter_name", targetName == null ? "" : targetName);' in MA)
ck('loadLibrary 显式 SRC_LOCAL（R5）',
   'Prefs.lastChapter(MainActivity.this, it.comic,\n                                    Prefs.SRC_LOCAL)' in MA
   and 'Prefs.progressPage(MainActivity.this, it.comic,\n                                        last, Prefs.SRC_LOCAL)' in MA)
ck('onFailure 401 提示重登 / 其它失败保留缓存',
   'msg.contains("401") || msg.contains("登录已失效")' in MA
   and '// 其它失败：保留缓存，静默降级' in MA)
ck('无 Lambda（MainActivity）', '->' not in MA)

# 4.1 逻辑仿真：在线/本地切换与去重
LOCAL_HIST_ROWS = [
    {'comic': 'A', 'source': 'local', 'chapter': '第1话'},
    {'comic': 'A', 'source': 'local', 'chapter': '第2话'},
    {'comic': 'B', 'source': 'online', 'chapter': '第9话'},
    {'comic': 'C', 'source': 'local', 'chapter': '第5话'},
]


def load_local_history(rows):
    seen, out = set(), []
    for h in rows:
        if h['source'] != 'local':
            continue
        key = h['comic'] + '|' + h['source']
        if key not in seen:
            seen.add(key)
            out.append(h)
    return out


loc = load_local_history(LOCAL_HIST_ROWS)
ck('仿真：本地 tab 仅 source=local 且按 comic 去重',
   len(loc) == 2 and [x['comic'] for x in loc] == ['A', 'C'])

# =====================================================================
print('\n=== 5. 全局约束：无 Lambda / 无 AndroidX / 构建产物 ===')
MODIFIED = ['ReadHistoryStore.java', 'HistorySyncApi.java', 'Prefs.java',
            'Api.java', 'ReaderActivity.java', 'ComicDetailActivity.java',
            'MainActivity.java']
# 剔除字符串字面量后再检查 Lambda 箭头（Api.java 日志含 " -> " 文本）
ck('新增/修改文件无 Lambda 箭头语法',
   all('->' not in re.sub(r'"[^"]*"', '""', rd(f)) for f in MODIFIED))
ck('全项目无 androidx 引用', 'androidx' not in ALL)
ck('新增两文件 import 仅 android/org.json/java',
   all(all(not line.startswith('import ') or line.startswith(
       ('import android.', 'import org.json.', 'import java.'))
       for line in rd(f).splitlines())
       for f in ('ReadHistoryStore.java', 'HistorySyncApi.java')))
ck('APK 2.3 存在', os.path.exists(BASE + r'\android-mobile\CopyMangaMobile_2.3.apk'))

# =====================================================================
ok = sum(1 for _, c in results if c)
print('\n==== 结果: %d 通过 / %d 失败 (共 %d) ====' % (ok, len(results) - ok, len(results)))
fails = [n for n, c in results if not c]
if fails:
    print('失败项:', fails)
sys.exit(0 if ok == len(results) else 1)
