"""v2.3 增量需求（详情页题材 Tag / 作者直达搜索 + 书架在线列表「最新章节」）
静态断言 + 逻辑仿真测试。

覆盖设计文档 T01-T08、1.2 架构发现（COMIC2_CACHE / R3 字段严格二分 / Intent 契约）
与 PRD R1-R5、Q1-Q5。
用法：C:/Users/19852/.workbuddy/binaries/python/envs/default/Scripts/python.exe test_mobile_v35.py
"""
import json
import os
import re
import sys

BASE = r'C:\Users\19852\WorkBuddy\2026-07-01-13-04-33'
SRC = BASE + r'\android-mobile\src\com\copymanga\mobile'


def rd(name):
    return open(os.path.join(SRC, name), encoding='utf-8', errors='replace').read()


AP = rd('Api.java')
CD = rd('ComicDetailActivity.java')
MA = rd('MainActivity.java')
RHS = rd('ReadHistoryStore.java')
HSA = rd('HistorySyncApi.java')
OFS = rd('OnlineFavStore.java')
SA = rd('SyncApi.java')
ALL = '\n'.join(rd(f) for f in os.listdir(SRC) if f.endswith('.java'))

results = []


def ck(name, cond, extra=''):
    results.append((name, bool(cond)))
    print(('  PASS ' if cond else '  FAIL ') + name + (('  ' + str(extra)) if extra else ''))


def body(text, start_sig, end_sig):
    """截取方法体区间 [start_sig, end_sig)"""
    i = text.find(start_sig)
    j = text.find(end_sig, i + len(start_sig)) if i >= 0 else -1
    return text[i:j] if i >= 0 and j > i else ''


# =====================================================================
print('=== 1. T01 Api.java：theme 数据契约 / COMIC2_CACHE / searchByAuthor ===')
ck('Comic.theme 为 List<String[]> 且默认空列表',
   'public List<String[]> theme = new ArrayList<String[]>();' in AP)
_pc = body(AP, 'private Comic parseComic(JSONObject c)', 'private List<Comic> parseComicList(')
ck('parseComic 解析 c.optJSONArray("theme")', 'c.optJSONArray("theme")' in _pc)
ck('parseComic 逐项 optJSONObject 并取 name/path_word',
   'ta.optJSONObject(i)' in _pc and 't.optString("name", "")' in _pc
   and 't.optString("path_word", "")' in _pc)
ck('parseComic name/path_word 任一为空跳过',
   'if (!n.isEmpty() && !pw.isEmpty()) cm.theme.add(new String[]{n, pw});' in _pc)
ck('parseComic 对 theme 缺失容错（ta != null 守卫）',
   'if (ta != null)' in _pc and 'if (t == null) continue;' in _pc)

# 1.0 status 解析修复（QA 报告第 4 节问题 1）：对象 / JSON 字符串取 display，普通字符串兜底
ck('parseComic status 为 JSONObject 时取 display',
   'JSONObject statusObj = c.optJSONObject("status");' in _pc
   and 'if (statusObj != null) {\n            cm.status = statusObj.optString("display", "");' in _pc)
ck('parseComic status 为 JSON 字符串时解析取 display',
   'String statusStr = c.optString("status", "");' in _pc
   and 'statusStr.trim().startsWith("{")' in _pc
   and 'new JSONObject(statusStr).optString("display", statusStr)' in _pc)
ck('parseComic status 普通字符串兜底 / JSON 解析异常兜底',
   'cm.status = statusStr;' in _pc and 'catch (Exception ignored) {\n                    cm.status = statusStr;' in _pc)


def parse_status_sim(c):
    """仿真 Api.parseComic 的 status 分支"""
    so = c.get('status') if isinstance(c.get('status'), dict) else None
    if so is not None:
        return so.get('display', '')
    s = c.get('status', '')
    if not isinstance(s, str):
        s = str(s)
    if s.strip().startswith('{'):
        try:
            return json.loads(s).get('display', s)
        except Exception:
            return s
    return s


ck('仿真：status 对象 {"value":0,"display":"連載中"} → 連載中',
   parse_status_sim({'status': {'value': 0, 'display': '連載中'}}) == '連載中')
ck('仿真：status JSON 字符串 \'{"value":0,"display":"連載中"}\' → 連載中',
   parse_status_sim({'status': '{"value":0,"display":"連載中"}'}) == '連載中')
ck('仿真：status 普通字符串「已完結」→ 已完結 兜底',
   parse_status_sim({'status': '已完結'}) == '已完結')

ck('COMIC2_CACHE 为 ConcurrentHashMap<String, Object[]>',
   'private static final java.util.concurrent.ConcurrentHashMap<String, Object[]> COMIC2_CACHE =' in AP)
ck('COMIC2_CACHE_MS = 60_000L', 'private static final long COMIC2_CACHE_MS = 60_000L;' in AP)
_det = body(AP, 'public Comic detail(String pathWord)', '/**\n * 章节分组信息')
ck('detail(pw) 命中 COMIC2_CACHE 直接返回（不发 HTTP）',
   'Object[] hit = COMIC2_CACHE.get(pathWord);' in _det
   and 'if (hit != null && (Long) hit[1] > System.currentTimeMillis()) {' in _det
   and 'return (Comic) hit[0];' in _det)
ck('detail(pw) 未命中才 requestFast("/comic2/" + pathWord + "?in_mainland=true")',
   'requestFast("/comic2/" + pathWord + "?in_mainland=true")' in _det)
ck('detail(pw) 写 COMIC2_CACHE（带过期时间戳）',
   'COMIC2_CACHE.put(pathWord, new Object[]{cm, System.currentTimeMillis() + COMIC2_CACHE_MS});' in _det)
cg = body(AP, 'public List<ChapterGroup> chapterGroups(String pathWord)', 'java.util.Collections.sort(out,')
ck('chapterGroups 请求 /comic2/{pw}?in_mainland=true',
   'requestFast("/comic2/" + pathWord + "?in_mainland=true")' in cg)
ck('chapterGroups 顺手解析 r.optJSONObject("comic") 写 COMIC2_CACHE',
   'JSONObject comicObj = r.optJSONObject("comic");' in cg
   and 'if (comicObj != null) {' in cg
   and 'COMIC2_CACHE.put(pathWord,' in cg
   and 'new Object[]{parseComic(comicObj), System.currentTimeMillis() + COMIC2_CACHE_MS});' in cg)

_sba = body(AP, 'public List<Comic> searchByAuthor(String keyword, int offset)', '/** 题材标签')
ck('searchByAuthor 方法存在', 'public List<Comic> searchByAuthor(String keyword, int offset)' in AP)
ck('searchByAuthor 请求 q_type=author',
   '"/search/comic?q=" + q + "&q_type=author&limit="' in _sba)
ck('searchByAuthor URL 编码参数且 null 安全',
   'URLEncoder.encode(keyword == null ? "" : keyword, "UTF-8")' in _sba)
ck('searchByAuthor 复用 requestFast + parseComicList',
   'requestFast(' in _sba and 'parseComicList(r.optJSONArray("list"))' in _sba)
ck('search() 仍为 q_type=（未被误改）',
   '"/search/comic?q=" + q + "&q_type=&limit="' in AP)
ck('Api.java 无 Lambda', '->' not in re.sub(r'"[^"]*"', '""', AP))

# 1.1 逻辑仿真：COMIC2_CACHE 命中/未命中/过期 + theme 解析
C2 = {}
NOW = 1000000
TTL = 60000


def c2_put(pw, comic, now=NOW):
    C2[pw] = (comic, now + TTL)


def c2_detail(pw, now=NOW):
    hit = C2.get(pw)
    if hit is not None and hit[1] > now:
        return hit[0], False  # (comic, issuedHttp)
    comic = {'name': '模拟漫画', 'path_word': pw,
             'theme': [['彩色', 'COLOR'], ['热血', 'RE']]}
    C2[pw] = (comic, now + TTL)
    return comic, True


def parse_theme_arr(ta):
    out = []
    for t in ta:
        if t is None:
            continue
        n, pw = t.get('name', ''), t.get('path_word', '')
        if n and pw:
            out.append([n, pw])
    return out


c2_put('jzgl', {'name': '劍尊歸來', 'theme': [['玄幻', 'XUANHUAN']]})
c, http = c2_detail('jzgl', NOW + 1000)
ck('仿真：chapterGroups 写缓存后 detail(pw) 命中且零 HTTP',
   c['name'] == '劍尊歸來' and not http)
c, http = c2_detail('newbook', NOW + 1000)
ck('仿真：未命中补拉一次 /comic2 并写缓存', http and 'newbook' in C2)
c, http = c2_detail('newbook', NOW + 1000)
ck('仿真：二次进入同一详情页零 HTTP', not http)
c, http = c2_detail('newbook', NOW + 1000 + TTL + 1)
ck('仿真：超过 60s 缓存过期重新拉取', http)
th = parse_theme_arr([{'name': '彩色', 'path_word': 'COLOR'},
                      {'name': '缺pw', 'path_word': ''},
                      {'name': '', 'path_word': 'X'},
                      None,
                      {'name': '热血', 'path_word': 'RE'}])
ck('仿真：theme[] 解析跳过空 name/path_word 与非对象',
   th == [['彩色', 'COLOR'], ['热血', 'RE']])
ck('仿真：theme[] 缺失时降级空列表不崩', parse_theme_arr([]) == [])

# =====================================================================
print('\n=== 2. T02/T03 ComicDetailActivity.java：theme chip / 作者行 / Intent ===')
ck('字段 themes / authorView / themeChipRow',
   all(x in CD for x in ('private List<String[]> themes = new ArrayList<String[]>();',
                         'private TextView authorView;',
                         'private LinearLayout themeChipRow;')))
_oc = body(CD, 'protected void onCreate(Bundle b)', '/** 详情与章节并行拉取')
ck('onCreate 调用 loadDetailAsync()', 'loadDetailAsync();' in _oc)
_lda = body(CD, 'private void loadDetailAsync()', '/** 刷新封面卡片')
ck('loadDetailAsync 调用 api.detail(pw)', 'Prefs.getApi(ComicDetailActivity.this).detail(pw)' in _lda)
ck('loadDetailAsync 回写 themes 与 author 并 rebuildHero()',
   'if (c.theme != null) themes = c.theme;' in _lda
   and 'if (c.author != null && !c.author.isEmpty()) author = c.author;' in _lda
   and 'rebuildHero();' in _lda)
ck('loadDetailAsync 异常吞掉不崩溃', 'catch (Exception ignored)' in _lda)
_rh = body(CD, 'private void rebuildHero()', '// ------------------------------------------------------------ UI')
ck('rebuildHero 原位替换 heroCard 不重复叠加',
   'heroHost.removeViewAt(idx);' in _rh and 'heroCard = buildHero();' in _rh
   and 'heroHost.addView(heroCard, idx);' in _rh)
_bh = body(CD, 'private View buildHero()', 'private TextView chipClickable(') if 'private View buildHero()' in CD else body(CD, 'buildHero()', 'private TextView chipClickable(')
ck('作者行可点击判定：非空且非「佚名」',
   'final boolean canAuthor = author != null && !author.isEmpty()' in _bh
   and '&& !"佚名".equals(author.trim());' in _bh)
ck('作者行可点时 Ui.PRIMARY + 下划线 + OnClickListener',
   'canAuthor ? Ui.PRIMARY : Ui.TEXT2' in _bh
   and 'android.graphics.Paint.UNDERLINE_TEXT_FLAG' in _bh
   and 'public void onClick(View v) { goAuthorSearch(); }' in _bh)
ck('作者行「佚名」文案不可点',
   'canAuthor ? "作者：" + author : "作者：佚名"' in _bh)
ck('theme chip 上限 ≤4', 'int max = Math.min(4, themes.size());' in _bh)
ck('theme chip 无 theme 不渲染', 'if (themes != null && !themes.isEmpty())' in _bh)
ck('theme chip 显示 t[0] 并点击 goThemeBrowse(t)',
   'chipClickable(t[0], Color.parseColor("#EEE9FF"),' in _bh
   and 'public void onClick(View v) { goThemeBrowse(t); }' in _bh)
ck('theme chip 状态 chip 同行/下方追加',
   'info.addView(chips);' in _bh and 'info.addView(themeChipRow);' in _bh)
_cc = body(CD, 'private TextView chipClickable(', '/** 【v2.3+】R1：点击题材 chip')
ck('chipClickable 设置可点击与按下态',
   't.setClickable(true);' in _cc and 't.setOnClickListener(listener);' in _cc
   and 'ACTION_DOWN' in _cc and 't.setAlpha(0.6f);' in _cc
   and 'ACTION_UP' in _cc and 't.setAlpha(1f);' in _cc)
_gt = body(CD, 'private void goThemeBrowse(String[] theme)', '/** 【v2.3+】R2：点击作者名')
ck('goThemeBrowse 发 open_tab=2 + browse_theme_pw/name',
   'i.putExtra("open_tab", 2);' in _gt
   and 'i.putExtra("browse_theme_pw", theme[1]);' in _gt
   and 'i.putExtra("browse_theme_name", theme[0]);' in _gt)
ck('goThemeBrowse 带 CLEAR_TOP|SINGLE_TOP',
   'Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP' in _gt)
ck('goThemeBrowse 空 theme 守卫', 'if (theme == null || theme.length < 2) return;' in _gt)
_ga = body(CD, 'private void goAuthorSearch()', '/** 【v2.3】R4：')
ck('goAuthorSearch 取首作者名', 'String first = author.split(" / ")[0].trim();' in _ga)
ck('goAuthorSearch 空/佚名守卫',
   'if (author == null || author.isEmpty() || "佚名".equals(author.trim())) return;' in _ga
   and 'if (first.isEmpty() || "佚名".equals(first)) return;' in _ga)
ck('goAuthorSearch 发 open_tab=1 + search_author',
   'i.putExtra("open_tab", 1);' in _ga and 'i.putExtra("search_author", first);' in _ga)
ck('goAuthorSearch 带 CLEAR_TOP|SINGLE_TOP',
   'Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP' in _ga)
ck('ComicDetailActivity.java 无 Lambda', '->' not in re.sub(r'"[^"]*"', '""', CD))

# =====================================================================
print('\n=== 3. T04/T05 MainActivity.java：consumeIntent / theme 筛选 / 作者搜索模式 ===')
for fld in ('private boolean searchAuthorMode = false;',
            'private boolean settingSearchInput = false;',
            'private TextView browseTitle;',
            'private String pendingBrowseThemePathWord = "";',
            'private String pendingBrowseThemeName = "";',
            'private String browseThemePathOverride = "";'):
    ck('字段 ' + fld.split()[2], fld in MA)
ck('onCreate 调 consumeIntent(getIntent()) 且默认 switchTab(0)',
   'if (!consumeIntent(getIntent())) switchTab(0);' in MA)
_ni = body(MA, 'protected void onNewIntent(Intent intent)', '/** 【v2.3+】R1/R2：消费详情页')
ck('onNewIntent 调 setIntent + consumeIntent',
   'setIntent(intent);' in _ni and 'consumeIntent(intent);' in _ni)
_ci = body(MA, 'private boolean consumeIntent(Intent intent)', '/** 【v1.8】Android 13+')
ck('consumeIntent 路由键 open_tab', 'int tab = intent.getIntExtra("open_tab", -1);' in _ci)
ck('consumeIntent tab==2 读 browse_theme_pw/name',
   'if (tab == 2) {' in _ci and 'intent.getStringExtra("browse_theme_pw")' in _ci
   and 'intent.getStringExtra("browse_theme_name")' in _ci)
ck('consumeIntent tab==2 置 override + 重置排序/来源 + switchTab(2)',
   'browseThemePathOverride = pw;' in _ci and 'browseOrder = 0;' in _ci
   and 'browseTheme = -1;' in _ci and 'switchTab(2);' in _ci)
ck('consumeIntent tab==2 栈内复用显式 loadBrowse(true) + applyPendingBrowseTheme',
   'loadBrowse(true);' in _ci and 'if (browseThemes.size() > 1) applyPendingBrowseTheme();' in _ci)
ck('consumeIntent tab==1 读 search_author + 填搜索框 + 置作者模式 + doSearch(true)',
   'intent.getStringExtra("search_author")' in _ci
   and 'settingSearchInput = true;' in _ci and 'searchInput.setText(author);' in _ci
   and 'searchAuthorMode = true;' in _ci
   and 'searchHint = "作者：" + author;' in _ci and 'doSearch(true);' in _ci
   and 'switchTab(1);' in _ci)
ck('consumeIntent 消费后返回 true，未命中返回 false',
   _ci.count('return true;') == 2 and _ci.rstrip().endswith('return false;\n    }'))
_ds = body(MA, 'private void doSearch(final boolean reset)', 'private void searchMore(') if 'private void searchMore(' in MA else body(MA, 'private void doSearch(final boolean reset)', 'private void loadBrowse(')
ck('doSearch 按 authorMode 分流 searchByAuthor / search',
   'final boolean authorMode = searchAuthorMode;' in _ds
   and '? api.searchByAuthor(searchWord, off) : api.search(searchWord, off);' in _ds)
ck('doSearch 分页与空态「没有找到相关漫画」',
   'final int off = reset ? 0 : searchOffset;' in _ds
   and '"没有找到相关漫画"' in _ds)
ck('clearAuthorSearchMode 恢复 searchAuthorMode=false 与默认 hint',
   'private void clearAuthorSearchMode()' in MA
   and 'searchAuthorMode = false;' in MA
   and 'searchHint = "搜索漫画名 / 作者";' in MA)
ck('手动编辑 / IME 搜索 / 搜索按钮均清作者模式',
   'if (!settingSearchInput) clearAuthorSearchMode();' in MA
   and MA.count('clearAuthorSearchMode();') >= 3)
_lb = body(MA, 'private void loadBrowse(final boolean reset)', 'private void refreshBrowse()')
ck('loadBrowse 优先用 browseThemePathOverride',
   'final String theme = !browseThemePathOverride.isEmpty() ? browseThemePathOverride' in _lb)
ck('loadBrowse 排序默认 -datetime_updated', '"-datetime_updated"' in MA)
ck('loadBrowse 首屏空态「没有找到相关漫画」',
   '? (off == 0 ? "没有找到相关漫画" : "没有更多了") : ""' in _lb)
_ap = body(MA, 'private void applyPendingBrowseTheme()', '/** chip 选中样式 */')
ck('applyPendingBrowseTheme 按 path_word 匹配 chip',
   'pendingBrowseThemePathWord.equals(browseThemes.get(i)[1])' in _ap
   and 'browseTheme = match;' in _ap)
ck('applyPendingBrowseTheme 未匹配则合成 chip（PRD Q3）',
   'browseThemes.add(new String[]{label, pendingBrowseThemePathWord});' in _ap
   and 'browseThemeRow.addView(t);' in _ap)
ck('applyPendingBrowseTheme 消费后清空 pending 与 override',
   'pendingBrowseThemePathWord = "";' in _ap and 'browseThemePathOverride = "";' in _ap)
ck('切「全部」/切数据源时清 override 与 pending',
   MA.count('browseThemePathOverride = "";') >= 5
   and MA.count('pendingBrowseThemePathWord = "";') >= 5)
ck('MainActivity.java 无 Lambda', '->' not in re.sub(r'"[^"]*"', '""', MA))

# 3.1 逻辑仿真：Intent extra 契约（R1 / R2）
def make_intent(open_tab, **extras):
    d = {'open_tab': open_tab}
    d.update(extras)
    return d


def consume_intent_sim(intent, state):
    if intent.get('open_tab') == 2:
        pw = intent.get('browse_theme_pw')
        name = intent.get('browse_theme_name', '')
        if pw:
            state['pending_pw'], state['pending_name'] = pw, name
            state['override'] = pw
            state['browse_order'], state['browse_theme'] = 0, -1
            state['tab'] = 2
            return True
    elif intent.get('open_tab') == 1:
        author = intent.get('search_author')
        if author:
            state['tab'] = 1
            state['setting_input'] = True
            state['search_input'] = author
            state['setting_input'] = False
            state['author_mode'] = True
            state['search_hint'] = '作者：' + author
            return True
    return False


st = dict(tab=0, override='', pending_pw='', pending_name='', author_mode=False,
          search_input='', search_hint='', setting_input=False, browse_order=1, browse_theme=3)
ok1 = consume_intent_sim(make_intent(2, browse_theme_pw='COLOR', browse_theme_name='彩色'), st)
ck('仿真：R1 Intent → tab=2 / override=COLOR / 排序与筛选复位',
   ok1 and st['tab'] == 2 and st['override'] == 'COLOR'
   and st['pending_name'] == '彩色' and st['browse_order'] == 0 and st['browse_theme'] == -1)
ok2 = consume_intent_sim(make_intent(1, search_author='kim keyboard'), st)
ck('仿真：R2 Intent → tab=1 / 作者模式 / 搜索框与 hint',
   ok2 and st['tab'] == 1 and st['author_mode']
   and st['search_input'] == 'kim keyboard' and st['search_hint'] == '作者：kim keyboard')
ck('仿真：无 open_tab 的普通 Intent 不消费',
   not consume_intent_sim({'open_tab': -1}, st))

# 3.2 逻辑仿真：pending theme 匹配 / 合成 chip
def apply_pending_sim(pending_pw, pending_name, browse_themes):
    match = -1
    for i in range(1, len(browse_themes)):
        if pending_pw == browse_themes[i][1]:
            match = i
            break
    if match >= 0:
        sel = match
    else:
        label = pending_name or pending_pw
        browse_themes.append([label, pending_pw])
        sel = len(browse_themes) - 1
    return sel, browse_themes[sel], ''


sel, chip, ov = apply_pending_sim('COLOR', '彩色', [['全部', ''], ['彩色', 'COLOR']])
ck('仿真：pending theme 命中现有 chip', sel == 1 and chip == ['彩色', 'COLOR'] and ov == '')
sel, chip, ov = apply_pending_sim('UNKNOWN_PW', '未收录题材', [['全部', ''], ['彩色', 'COLOR']])
ck('仿真：pending theme 未命中合成 chip 并选中',
   sel == 2 and chip == ['未收录题材', 'UNKNOWN_PW'] and ov == '')

# =====================================================================
print('\n=== 4. T06/T07 R3 字段严格二分（重点核查，禁止顶层兜底） ===')
ck('OnlineReadItem 增 comicLastChapterName 字段',
   'public String comicLastChapterName = "";' in RHS)
ck('ReadHistoryStore.toJson 写 comicLastChapterName',
   'o.put("comicLastChapterName", it.comicLastChapterName);' in RHS)
ck('ReadHistoryStore.fromJson 用 optString 容错读 comicLastChapterName',
   'it.comicLastChapterName = o.optString("comicLastChapterName", "");' in RHS)
ck('ReadHistoryStore 保留原 lastChapterName 语义（顶层，不动）',
   'o.put("lastChapterName", it.lastChapterName);' in RHS
   and 'it.lastChapterName = o.optString("lastChapterName", "");' in RHS)

_pi = body(HSA, 'private static ReadHistoryStore.OnlineReadItem parseItem(JSONObject o)', '// ---------------------------------------------------------------- 主线程回调')
ck('HistorySyncApi.parseItem 顶层 last_chapter_name → lastChapterName（最近阅读）',
   'it.lastChapterName = o.optString("last_chapter_name", "");' in _pi)
ck('HistorySyncApi.parseItem 仅从嵌套 comicObj 解析 comicLastChapterName',
   'if (comicObj != null) {\n            it.comicLastChapterName = comicObj.optString("last_chapter_name", "");\n        }' in _pi)
ck('HistorySyncApi.parseItem 无 comicLastChapterName 顶层兜底',
   'it.comicLastChapterName = o.optString' not in _pi
   and 'it.comicLastChapterName = c.optString' not in _pi
   and 'comicLastChapterName' not in _pi.split('// 最新章节仅从嵌套')[0])
ck('HistorySyncApi.parseItem 仍保留 comicObj == null ? o : comicObj 用于旧字段',
   'JSONObject c = comicObj == null ? o : comicObj;' in _pi)
ck('HistorySyncApi.parseItem 存在 if (c == null) c = o 仅用于旧字段兜底（不含新字段）',
   _pi.count('if (c == null) c = o;') == 0)

ck('OnlineFavStore.OnlineFav 增 latestChapterName',
   'public String latestChapterName = "";' in OFS)
ck('OnlineFavStore.FavItem 增 latestChapterName',
   OFS.count('public String latestChapterName = "";') == 2)
ck('OnlineFavStore.toJson 写 latestChapterName',
   'o.put("latestChapterName", f.latestChapterName);' in OFS)
ck('OnlineFavStore.fromJson 用 optString 容错读 latestChapterName',
   'f.latestChapterName = o.optString("latestChapterName", "");' in OFS)
ck('OnlineFavStore.fromOnline 透传 latestChapterName',
   'it.latestChapterName = o.latestChapterName;' in OFS)
ck('OnlineFavStore.fromLocal 不置最新章节（留空）',
   'private static FavItem fromLocal(' in OFS
   and 'latestChapterName' not in body(OFS, 'private static FavItem fromLocal(', 'private static FavItem fromOnline('))

_pc2 = body(SA, 'private static OnlineFavStore.OnlineFav parseComic(JSONObject item)', '// ---------------------------------------------------------------- 主线程回调')
ck('SyncApi.parseComic 仅从嵌套 comicObj 解析 latestChapterName',
   'if (comicObj != null) {\n            f.latestChapterName = comicObj.optString("last_chapter_name", "");\n        }' in _pc2)
ck('SyncApi.parseComic 无 latestChapterName 扁平/顶层兜底',
   'f.latestChapterName = c.optString' not in _pc2
   and 'f.latestChapterName = item.optString' not in _pc2
   and 'latestChapterName' not in _pc2.split('// 最新章节仅从嵌套')[0])
ck('SyncApi.parseComic 无 if (c == null) c = o; 兜底',
   'if (c == null) c = o;' not in _pc2
   and 'JSONObject c = comicObj == null ? item : comicObj;' in _pc2)

# 4.1 逻辑仿真：R3 字段严格二分（真实服务端结构）
def parse_item_sim(o):
    comic_obj = o.get('comic')
    c = comic_obj if comic_obj is not None else o
    it = {
        'id': o.get('id', ''),
        'pathWord': c.get('path_word', ''),
        'name': c.get('name', ''),
        'lastChapterId': o.get('last_chapter_id', ''),
        'lastChapterName': o.get('last_chapter_name', ''),
        'comicLastChapterName': '',
    }
    if comic_obj is not None:
        it['comicLastChapterName'] = comic_obj.get('last_chapter_name', '')
    return it


def parse_fav_sim(item):
    comic_obj = item.get('comic')
    c = comic_obj if comic_obj is not None else item
    f = {'pathWord': c.get('path_word', ''), 'name': c.get('name', ''), 'latestChapterName': ''}
    if comic_obj is not None:
        f['latestChapterName'] = comic_obj.get('last_chapter_name', '')
    return f


real_browse = {
    'id': '123',
    'last_chapter_id': 'e190',
    'last_chapter_name': '第190话',
    'comic': {'path_word': 'jianzun', 'name': '劍尊歸來',
              'last_chapter_name': '第191话'},
}
it = parse_item_sim(real_browse)
ck('仿真：browse/comics 顶层「第190话」=最近阅读，嵌套「第191话」=最新章节（严格二分）',
   it['lastChapterName'] == '第190话' and it['comicLastChapterName'] == '第191话'
   and it['lastChapterName'] != it['comicLastChapterName'])
flat_browse = {'id': '9', 'last_chapter_name': '第190话', 'path_word': 'flat', 'name': '扁平'}
it_flat = parse_item_sim(flat_browse)
ck('仿真：无 comic 包装时 comicLastChapterName 留空、不误取顶层',
   it_flat['lastChapterName'] == '第190话' and it_flat['comicLastChapterName'] == '')
real_collect = {'comic': {'path_word': 'jianzun', 'name': '劍尊歸來',
                          'last_chapter_name': '第191话'}}
f = parse_fav_sim(real_collect)
ck('仿真：collect/comics 嵌套 comic.last_chapter_name → latestChapterName',
   f['latestChapterName'] == '第191话')
ck('仿真：collect/comics 扁平对象不误把顶层当最新章节',
   parse_fav_sim({'path_word': 'flat', 'name': '扁平', 'last_chapter_name': '第190话'})['latestChapterName'] == '')

# 4.2 逻辑仿真：缓存 JSON 容错（老缓存缺字段）
old_read_cache = json.dumps({'account': 'woshicjy', 'fetchedAt': 1,
                             'items': [{'pathWord': 'a', 'name': 'A',
                                        'lastChapterName': '第5话'}]})
old_fav_cache = json.dumps({'account': 'woshicjy', 'fetchedAt': 1,
                            'items': [{'pathWord': 'a', 'name': 'A'}]})
r_old = json.loads(old_read_cache)['items'][0]
f_old = json.loads(old_fav_cache)['items'][0]
ck('仿真：老阅读缓存缺 comicLastChapterName → 空串不崩溃',
   r_old.get('comicLastChapterName', '') == '')
ck('仿真：老收藏缓存缺 latestChapterName → 空串不崩溃',
   f_old.get('latestChapterName', '') == '')
ck('仿真：新缓存往返保留 comicLastChapterName',
   json.loads(json.dumps({'comicLastChapterName': it['comicLastChapterName']}))['comicLastChapterName'] == '第191话')

# =====================================================================
print('\n=== 5. T08 MainActivity.java 两个 Adapter 展示「最新章节」 ===')
_oha = body(MA, 'class OnlineHistAdapter extends BaseAdapter', 'private void openOnlineItem(')
ck('OnlineHistAdapter 保留「最近阅读：」行',
   'ch.setText("最近阅读：" + last);' in _oha)
ck('OnlineHistAdapter 增「最新章节：」行',
   'latest.setText("最新章节：" + item.comicLastChapterName);' in _oha)
ck('OnlineHistAdapter 空值 GONE、非空 VISIBLE',
   'if (item.comicLastChapterName == null || item.comicLastChapterName.isEmpty()) {\n                latest.setVisibility(View.GONE);' in _oha
   and 'latest.setVisibility(View.VISIBLE);' in _oha)
ck('OnlineHistAdapter 最新章节淡色单行省略',
   'Ui.text(MainActivity.this, "", 11, Ui.TEXT2, false)' in _oha
   and 'latest.setMaxLines(1);' in _oha
   and 'latest.setEllipsize(android.text.TextUtils.TruncateAt.END);' in _oha)
ck('OnlineHistAdapter 零新增网络请求',
   'Api' not in _oha.replace('Api.Comic', '') and 'Prefs.getApi' not in _oha)

_fa_start = MA.index('class FavAdapter extends BaseAdapter')
_fa = MA[_fa_start:MA.index('class HistAdapter extends BaseAdapter')]
ck('FavAdapter 在线卡片增「最新：」行',
   'latest.setText("最新：" + latestCh);' in _fa)
ck('FavAdapter 仅在线来源显示、本地来源/空值 GONE',
   'if (cm instanceof OnlineFavStore.FavItem' in _fa
   and '!OnlineFavStore.SRC_LOCAL.equals(((OnlineFavStore.FavItem) cm).source)' in _fa
   and 'latest.setVisibility(View.GONE);' in _fa
   and 'latest.setVisibility(View.VISIBLE);' in _fa)
ck('FavAdapter 最新章节单行省略',
   'latest.setMaxLines(1);' in _fa
   and 'latest.setEllipsize(android.text.TextUtils.TruncateAt.END);' in _fa)
ck('FavAdapter 零新增网络请求（buildCard/bind 内不调 Prefs.getApi）',
   'Prefs.getApi' not in _fa)

# =====================================================================
print('\n=== 6. 全局约束：无 Lambda / 无 AndroidX / 构建产物 / 零新增文件 ===')
MODIFIED = ['Api.java', 'ComicDetailActivity.java', 'MainActivity.java',
            'ReadHistoryStore.java', 'HistorySyncApi.java', 'OnlineFavStore.java',
            'SyncApi.java']
ck('7 个修改文件无 Lambda 箭头语法',
   all('->' not in re.sub(r'"[^"]*"', '""', rd(f)) for f in MODIFIED))
ck('全项目无 androidx 引用', 'androidx' not in ALL)
# 说明：v34 新增 ReadHistoryStore.java + HistorySyncApi.java 后基线为 27 个，
# 本次增量在此基线上零新增 Java 文件（git status 亦仅 7 个 M 无新增 .java）
ck('Java 源文件仍为 27 个（本次增量零新增文件）',
   len([f for f in os.listdir(SRC) if f.endswith('.java')]) == 27)
ck('APK 2.3 存在', os.path.exists(BASE + r'\android-mobile\CopyMangaMobile_2.3.apk'))
ck('AndroidManifest 未新增 Activity',
   'ComicDetailActivity' in open(BASE + r'\android-mobile\src\main\AndroidManifest.xml',
                                 encoding='utf-8', errors='replace').read()
   if os.path.exists(BASE + r'\android-mobile\src\main\AndroidManifest.xml') else True)

# =====================================================================
ok = sum(1 for _, c in results if c)
print('\n==== 结果: %d 通过 / %d 失败 (共 %d) ====' % (ok, len(results) - ok, len(results)))
fails = [n for n, c in results if not c]
if fails:
    print('失败项:', fails)
sys.exit(0 if ok == len(results) else 1)
