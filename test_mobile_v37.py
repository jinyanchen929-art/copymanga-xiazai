"""v2.3 阅读器改动（跨章开关 + 进度条拖动跟手）静态断言 + 逻辑仿真测试。

覆盖验收点：
  1) Prefs.swipeNextChapter 默认 true / setSwipeNextChapter 持久化 rd_swipe_chapter(1/0)
  2) ReaderActivity 底部 swBtn「⇅ 滑动换章 开/关」+ toggleSwipeChapter 翻转持久化 Toast
  3) 4 处跨章判断（翻页模式 onSwipeNextChapter/onSwipePrevChapter，滚动模式 ACTION_UP 末屏/首屏）
  4) 关闭后手动「上一章/下一章」按钮仍可用
  5) pageBar.onProgressChanged(fromUser) → jumpToPage(p,false) 跟手不落盘
  6) jumpToPage(int) 委托 jumpToPage(int,boolean)；saveProgress=false 临时 applyingMode 避免 onPageChanged 写盘
  7) onStopTrackingTouch 落盘一次；updateIndicator 保留 if(!seeking) 保护

用法：C:/Users/19852/.workbuddy/binaries/python/envs/default/Scripts/python.exe test_mobile_v37.py
"""
import os
import sys

BASE = r'C:\Users\19852\WorkBuddy\2026-07-01-13-04-33'
SRC = BASE + r'\android-mobile\src\com\copymanga\mobile'


def rd(name):
    return open(os.path.join(SRC, name), encoding='utf-8', errors='replace').read()


PF = rd('Prefs.java')
RA = rd('ReaderActivity.java')
ALL = '\n'.join(rd(f) for f in sorted(os.listdir(SRC)) if f.endswith('.java'))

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
print('=== 1. 跨章开关：Prefs 契约 + 默认 true + 持久化 ===')
ck('Prefs.KEY_SWIPE_CHAPTER = "rd_swipe_chapter"',
   'public static final String KEY_SWIPE_CHAPTER = "rd_swipe_chapter";' in PF)

_swipe_get = body(PF, 'public static boolean swipeNextChapter(', 'public static void setSwipeNextChapter(')
_swipe_set = body(PF, 'public static void setSwipeNextChapter(', 'public static int readerWarmLevel(')
ck('swipeNextChapter(c) 基于 rawInt(c, KEY_SWIPE_CHAPTER, 1) != 0（默认 true）',
   'rawInt(c, KEY_SWIPE_CHAPTER, 1) != 0' in _swipe_get)
ck('setSwipeNextChapter(c, on) 写 putRawInt(c, KEY_SWIPE_CHAPTER, on ? 1 : 0)',
   'putRawInt(c, KEY_SWIPE_CHAPTER, on ? 1 : 0);' in _swipe_set)

# --- 逻辑仿真：SharedPreferences 原始 int 存取 ---
_store = {}


def raw_int_sim(store, key, default):
    return store.get(key, default)


def put_raw_int_sim(store, key, val):
    store[key] = val


def swipe_next_sim(store):
    return raw_int_sim(store, 'rd_swipe_chapter', 1) != 0


def set_swipe_next_sim(store, on):
    put_raw_int_sim(store, 'rd_swipe_chapter', 1 if on else 0)


ck('仿真：新用户无 key → 默认开启(True)',
   swipe_next_sim({}) is True)
ck('仿真：关闭 → 落盘 0，读取 False；再开启 → 落盘 1，读取 True',
   (set_swipe_next_sim(_store, False), _store['rd_swipe_chapter'], swipe_next_sim(_store))
   == (None, 0, False)
   and (set_swipe_next_sim(_store, True), _store['rd_swipe_chapter'], swipe_next_sim(_store))
   == (None, 1, True))
ck('仿真：任意非零值视为开启，0 视为关闭',
   swipe_next_sim({'rd_swipe_chapter': 1}) is True
   and swipe_next_sim({'rd_swipe_chapter': 5}) is True
   and swipe_next_sim({'rd_swipe_chapter': 0}) is False)

# =====================================================================
print('\n=== 2. 全局按钮 swBtn + toggleSwipeChapter ===')
ck('ReaderActivity 声明 swBtn 字段',
   'dirBtn, swBtn;' in RA)
ck('底部工具栏构造 swBtn 并加入 tools 容器',
   'swBtn = Ui.text(this, "", 11.5f, 0xFFD0D0DC, true);' in RA
   and 'swBtn.setGravity(Gravity.CENTER);' in RA
   and 'tools.addView(swBtn, swLp);' in RA)
ck('swBtn 点击监听调用 toggleSwipeChapter()',
   'swBtn.setOnClickListener(new View.OnClickListener() {' in RA
   and 'public void onClick(View v) { toggleSwipeChapter(); }' in RA)
ck('onCreate 末尾调用 swBtnText() 初始化按钮文案',
   'dirBtnText();' in RA and 'swBtnText();' in RA)

_swtxt = body(RA, 'private void swBtnText()', 'private void toggleSwipeChapter()')
_tog = body(RA, 'private void toggleSwipeChapter()', '// ================================================================ 自动翻页')
ck('swBtnText 文案「⇅ 滑动换章 开/关」随 Prefs 状态切换',
   'swBtn.setText(Prefs.swipeNextChapter(this) ? "⇅ 滑动换章 开" : "⇅ 滑动换章 关");' in _swtxt)
ck('toggleSwipeChapter 翻转 + 持久化 + 刷新文案 + Toast',
   'boolean on = !Prefs.swipeNextChapter(this);' in _tog
   and 'Prefs.setSwipeNextChapter(this, on);' in _tog
   and 'swBtnText();' in _tog
   and 'Toast.makeText(this, on ? "已开启 滑动到边界自动换章" : "已关闭 滑动到边界自动换章",' in _tog)

# --- 逻辑仿真：按钮点击翻转 ---
_s = {}
_events = []


def toggle_sim(store):
    on = not swipe_next_sim(store)
    set_swipe_next_sim(store, on)
    _events.append('已开启' if on else '已关闭')
    return on


ck('仿真：连续两次点击 → 默认开→关(0)→开(1)，Toast 各一次',
   (toggle_sim(_s), _s['rd_swipe_chapter'],
    toggle_sim(_s), _s['rd_swipe_chapter'], _events)
   == (False, 0, True, 1, ['已关闭', '已开启']))

# =====================================================================
print('\n=== 3. 4 处跨章判断齐全 + 手动按钮保底 ===')
_sw_next = body(RA, 'public void onSwipeNextChapter()', 'public void onSwipePrevChapter()')
_sw_prev = body(RA, 'public void onSwipePrevChapter()', 'public void onZoomStateChanged(')
_au = body(RA, 'case android.view.MotionEvent.ACTION_UP:', 'return false;\n                }')

ck('翻页模式 onSwipeNextChapter：末页跨章受 Prefs 控制',
   'if (!Prefs.swipeNextChapter(ReaderActivity.this)) return;' in _sw_next
   and 'gotoChapter(index + 1);' in _sw_next)
ck('翻页模式 onSwipePrevChapter：首页跨章受 Prefs 控制',
   'if (!Prefs.swipeNextChapter(ReaderActivity.this)) return;' in _sw_prev
   and 'gotoChapter(index - 1);' in _sw_prev)
ck('滚动模式 ACTION_UP 末屏上滑跨章受 Prefs 控制',
   'if (Prefs.swipeNextChapter(ReaderActivity.this)) gotoChapter(index + 1);' in _au)
ck('滚动模式 ACTION_UP 首屏下滑跨章受 Prefs 控制',
   'if (Prefs.swipeNextChapter(ReaderActivity.this)) gotoChapter(index - 1);' in _au)
ck('全 ReaderActivity 恰好 4 处 Prefs.swipeNextChapter 跨章门禁',
   RA.count('Prefs.swipeNextChapter(ReaderActivity.this)') == 4,
   RA.count('Prefs.swipeNextChapter(ReaderActivity.this)'))

_nav = body(RA, 'LinearLayout nav = Ui.horizontal(this);', 'bottomBar.addView(nav')
ck('关闭后手动「上一章/下一章」按钮仍直接 gotoChapter',
   'public void onClick(View v) { gotoChapter(index - 1); }' in _nav
   and 'public void onClick(View v) { gotoChapter(index + 1); }' in _nav)


def swipe_gate_sim(enabled, direction, at_boundary):
    """仿真跨章门禁：仅开关开且处于边界才换章；手动按钮不受影响"""
    if not at_boundary:
        return None
    return ('next' if direction < 0 else 'prev') if enabled else None


ck('仿真：开关开时末屏上滑→下一章、首屏下滑→上一章',
   swipe_gate_sim(True, -1, True) == 'next'
   and swipe_gate_sim(True, 1, True) == 'prev')
ck('仿真：开关关时末屏/首屏滑动均不换章',
   swipe_gate_sim(False, -1, True) is None
   and swipe_gate_sim(False, 1, True) is None)
ck('仿真：非边界滑动本来就不换章（与开关无关）',
   swipe_gate_sim(True, -1, False) is None)

# =====================================================================
print('\n=== 4. 进度条拖动跟手 + 不落盘 + 松手落盘一次 ===')
_opc = body(RA, 'public void onProgressChanged(SeekBar sb, int progress, boolean fromUser)',
            'public void onStartTrackingTouch(')
_ost = body(RA, 'public void onStopTrackingTouch(SeekBar sb)',
            'LinearLayout nav = Ui.horizontal(this);')
_upd = body(RA, 'private void updateIndicator(', 'private void updateProgressText(')
_jp = body(RA, 'private void jumpToPage(int page, boolean saveProgress)', 'private int currentPage()')
_jp1 = body(RA, 'private void jumpToPage(int page) {', 'private void jumpToPage(int page, boolean saveProgress)')
_opc_ch = body(RA, 'public void onPageChanged(int index, int total) {', 'public void onUserInteract()')

ck('onProgressChanged：仅 fromUser 生效，调用 jumpToPage(p, false) 跟手',
   'if (!fromUser) return;' in _opc
   and 'int p = Math.max(0, Math.min(progress, total - 1));' in _opc
   and 'jumpToPage(p, false);' in _opc)
ck('onStartTrackingTouch seeking=true 暂停自动隐藏',
   'seeking = true;' in RA and 'autoHide.removeCallbacks(hideTask);' in RA)
ck('onStopTrackingTouch seeking=false + jumpToPage(progress) 落盘一次',
   'seeking = false;' in _ost
   and 'jumpToPage(sb.getProgress());' in _ost
   and 'scheduleAutoHide();' in _ost)
ck('updateIndicator 保留 if (!seeking) 保护（拖动中不回写 SeekBar progress）',
   'if (!seeking) {' in _upd
   and 'pageBar.setMax(total - 1);' in _upd
   and 'pageBar.setProgress(p);' in _upd)
ck('jumpToPage(int) 委托 jumpToPage(page, true)',
   'jumpToPage(page, true);' in _jp1)
ck('jumpToPage(int,boolean)：saveProgress=false 临时 applyingMode=true/finally false',
   'if (!saveProgress) applyingMode = true;' in _jp
   and 'if (!saveProgress) applyingMode = false;' in _jp
   and '} finally {' in _jp)
ck('jumpToPage(int,boolean)：仅 saveProgress=true 调 saveProgressNow()',
   'if (saveProgress) saveProgressNow();' in _jp
   and 'saveProgressNow();' not in _jp.replace('if (saveProgress) saveProgressNow();', ''))
ck('onPageChanged 仍受 applyingMode 屏蔽写盘',
   'if (!applyingMode) saveProgressNow();' in _opc_ch)
ck('onScrollStateChanged IDLE 落盘同样受 !seeking 保护',
   'if (s == SCROLL_STATE_IDLE && !seeking) saveProgressNow();' in RA)

# --- 逻辑仿真：拖动跟手与落盘次数 ---
_drag = dict(seeking=False, applyingMode=False, current=0, barProgress=0,
             disk=0, viewJumps=0, pageChangedSaves=0)


def jump_to_page_sim(page, save_progress=True):
    d = _drag
    total = 10
    p = max(0, min(page, total - 1))
    if not save_progress:
        d['applyingMode'] = True
    try:
        d['current'] = p   # pager.setCurrent / scrollList.setSelection
        d['viewJumps'] += 1
        # onPageChanged 触发的回调写盘：受 applyingMode 屏蔽
        if not d['applyingMode']:
            d['pageChangedSaves'] += 1
    finally:
        if not save_progress:
            d['applyingMode'] = False
    # updateIndicator：seeking 时不回写 barProgress
    if not d['seeking']:
        d['barProgress'] = p
    if save_progress:
        d['disk'] += 1


def drag_sim(progresses):
    """仿真一次完整拖动：先逐步 onProgressChanged(fromUser)，再 onStopTrackingTouch"""
    _drag['seeking'] = True
    for p in progresses:
        jump_to_page_sim(p, False)
    during = dict(_drag)  # 松手前的快照
    _drag['seeking'] = False
    jump_to_page_sim(progresses[-1], True)
    return during


during = drag_sim([2, 5, 8])
ck('仿真：拖动 3 步 → 3 次跟手跳转、拖动中 0 次写盘（含 onPageChanged 被屏蔽）、barProgress 保持 0',
   during['viewJumps'] == 3 and during['disk'] == 0 and during['pageChangedSaves'] == 0
   and during['current'] == 8 and during['barProgress'] == 0
   and during['applyingMode'] is False)
ck('仿真：松手后落盘恰好 1 次、applyingMode 归位 False、barProgress 同步到 8',
   _drag['disk'] == 1 and _drag['applyingMode'] is False
   and _drag['barProgress'] == 8)
ck('仿真：不处于拖动时 jumpToPage(p) 落盘 1 次且更新 bar',
   (jump_to_page_sim(3, True), _drag['disk'], _drag['barProgress']) == (None, 2, 3))

# =====================================================================
print('\n=== 5. 全局约束与构建产物 ===')
import glob
java_files = sorted(glob.glob(os.path.join(SRC, '*.java')))
ck('Java 源文件仍为 27 个（零新增 Java 文件）', len(java_files) == 27, len(java_files))
ck('本次 2 个修改文件无 Lambda 箭头 ->',
   all('->' not in rd(f) for f in ('Prefs.java', 'ReaderActivity.java')))
ck('全项目无 androidx 引用', 'androidx' not in ALL.lower())
apk = BASE + r'\android-mobile\CopyMangaMobile_2.3.apk'
ck('CopyMangaMobile_2.3.apk 存在且非空',
   os.path.exists(apk) and os.path.getsize(apk) > 100000,
   os.path.getsize(apk) if os.path.exists(apk) else 0)

ok = sum(1 for _, c in results if c)
print('\n==== 结果: %d 通过 / %d 失败 (共 %d) ====' % (ok, len(results) - ok, len(results)))
fails = [n for n, c in results if not c]
if fails:
    print('失败项:', fails)
sys.exit(0 if ok == len(results) else 1)
