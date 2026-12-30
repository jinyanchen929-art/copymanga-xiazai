"""v3.8「加载中滑动误触发跨章」BugFix 静态断言 + 逻辑仿真测试。

覆盖验收点：
  1) ReaderActivity.chapterReady 字段（默认 false）生命周期：
     loadOnline/loadLocalChapter 开头置 false、成功回调置 !urls.isEmpty()、失败保持 false
  2) 4 处跨章触发（onSwipeNextChapter/onSwipePrevChapter + ACTION_UP 末屏/首屏）
     全部加 chapterReady && Prefs.swipeNextChapter() 双门控
  3) PagerView.settle 首/末槽保护：空列表、中间槽不跨章
  4) 逻辑仿真：加载中滑动 0 跨章、末槽下滑跨下一章、首槽上滑跨上一章、
     中间槽不跨章、开关关闭一律不跨章

用法：C:/Users/19852/.workbuddy/binaries/python/envs/default/Scripts/python.exe test_mobile_v38.py
"""
import os
import sys

BASE = r'C:\Users\19852\WorkBuddy\2026-07-01-13-04-33'
SRC = BASE + r'\android-mobile\src\com\copymanga\mobile'


def rd(name):
    return open(os.path.join(SRC, name), encoding='utf-8', errors='replace').read()


RA = rd('ReaderActivity.java')
PV = rd('PagerView.java')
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
print('=== 1. chapterReady 字段与生命周期 ===')
ck('ReaderActivity 声明 chapterReady 字段且默认 false',
   'private boolean chapterReady = false;' in RA)

_lo = body(RA, 'private void loadOnline(', 'private void loadLocalChapter(')
_ll = body(RA, 'private void loadLocalChapter(', 'private void showRetryOverlay(String msg)')
ck('loadOnline 开头 currentUrls 置空 + chapterReady=false',
   'currentUrls = new ArrayList<String>();' in _lo
   and 'chapterReady = false;' in _lo
   and _lo.find('chapterReady = false;') < _lo.find('net.execute('))
ck('loadOnline 成功回调置 chapterReady = !urls.isEmpty()',
   'chapterReady = !urls.isEmpty();' in _lo
   and 'currentUrls = urls;' in _lo)
ck('loadOnline 失败回调不置 chapterReady=true（保持 false）',
   'chapterReady' not in body(_lo, 'catch (final Exception e)', 'private void loadLocalChapter('))

ck('loadLocalChapter 开头 currentUrls 置空 + chapterReady=false',
   'currentUrls = new ArrayList<String>();' in _ll
   and 'chapterReady = false;' in _ll
   and _ll.find('chapterReady = false;') < _ll.find('net.execute('))
ck('loadLocalChapter 成功回调置 chapterReady = !urls.isEmpty()',
   'chapterReady = !urls.isEmpty();' in _ll
   and 'currentUrls = urls;' in _ll)
ck('loadLocalChapter 失败回调不置 chapterReady=true（保持 false）',
   'chapterReady' not in body(_ll, 'catch (final Exception e)', 'private void showRetryOverlay(String msg)'))
ck('ReaderActivity 中 chapterReady 恰好 8 处（1 声明 + 4 生命周期 + 3 门控）',
   RA.count('chapterReady') == 8, RA.count('chapterReady'))

# =====================================================================
print('\n=== 2. 4 处跨章触发全部加 chapterReady 门控 ===')
_sw_next = body(RA, 'public void onSwipeNextChapter()', 'public void onSwipePrevChapter()')
_sw_prev = body(RA, 'public void onSwipePrevChapter()', 'public void onZoomStateChanged(')
_au = body(RA, 'case android.view.MotionEvent.ACTION_UP:', 'return false;\n                }')

ck('翻页模式 onSwipeNextChapter：chapterReady + Prefs 双门控',
   'if (!chapterReady) return;' in _sw_next
   and 'if (!Prefs.swipeNextChapter(ReaderActivity.this)) return;' in _sw_next
   and 'gotoChapter(index + 1);' in _sw_next)
ck('翻页模式 onSwipePrevChapter：chapterReady + Prefs 双门控',
   'if (!chapterReady) return;' in _sw_prev
   and 'if (!Prefs.swipeNextChapter(ReaderActivity.this)) return;' in _sw_prev
   and 'gotoChapter(index - 1);' in _sw_prev)
ck('滚动模式 ACTION_UP 末屏/首屏：chapterReady && cnt>0 门控 + Prefs 门控',
   'if (chapterReady && cnt > 0) {' in _au
   and _au.count('if (Prefs.swipeNextChapter(ReaderActivity.this)) gotoChapter(') == 2
   and 'if (Prefs.swipeNextChapter(ReaderActivity.this)) gotoChapter(index + 1);' in _au
   and 'if (Prefs.swipeNextChapter(ReaderActivity.this)) gotoChapter(index - 1);' in _au)
ck('全 ReaderActivity 恰好 4 处 Prefs.swipeNextChapter(ReaderActivity.this) 门禁',
   RA.count('Prefs.swipeNextChapter(ReaderActivity.this)') == 4,
   RA.count('Prefs.swipeNextChapter(ReaderActivity.this)'))
ck('4 处跨章门禁均含 chapterReady（无遗漏跨章调用）',
   _sw_next.count('chapterReady') == 1
   and _sw_prev.count('chapterReady') == 1
   and _au.count('chapterReady') == 1)

# =====================================================================
print('\n=== 3. PagerView.settle 首/末槽保护 ===')
_settle = body(PV, 'private void settle()', 'private void animateOffset(')
ck('settle 下一章分支：slots 非空 + 停在末槽才跨章',
   'target >= slots.size() && !slots.isEmpty()' in _settle
   and 'curSlot >= slots.size() - 1' in _settle
   and 'listener.onSwipeNextChapter();' in _settle)
ck('settle 上一章分支：slots 非空 + 停在第一槽才跨章',
   'target < 0 && !slots.isEmpty()' in _settle
   and 'curSlot <= 0' in _settle
   and 'listener.onSwipePrevChapter();' in _settle)
ck('settle 两个跨章分支均要求越过阈值 Math.abs(effective) > threshold',
   _settle.count('Math.abs(effective) > threshold') == 2)
ck('settle 越界回弹分支仍在（空列表/中间槽滑动仅回弹）',
   'if (target < 0 || target >= slots.size()) {' in _settle)

# =====================================================================
print('\n=== 4. 逻辑仿真：加载态 / 首末槽 / 中间槽 / 开关 ===')
THRESHOLD = 1.0


def pager_settle_sim(slots_count, cur_slot, direction):
    """仿真 PagerView.settle 跨章判定；direction=-1 下滑/左滑(下一章方向), +1 上滑/右滑(上一章方向)
    返回 'next' / 'prev' / None（None 表示按页翻或回弹，不跨章）"""
    effective = direction * (THRESHOLD + 0.1)  # 已越过阈值
    target = cur_slot + (-direction)   # effective<-thr → target=curSlot+1
    if (target >= slots_count and not (slots_count == 0)
            and cur_slot >= slots_count - 1 and abs(effective) > THRESHOLD):
        return 'next'
    if (target < 0 and slots_count != 0
            and cur_slot <= 0 and abs(effective) > THRESHOLD):
        return 'prev'
    return None


def reader_gate_sim(chapter_ready, pref_enabled, cross_signal):
    """仿真 ReaderActivity 4 处跨章门禁：chapterReady && Prefs.swipeNextChapter"""
    if not chapter_ready or not pref_enabled:
        return None
    return cross_signal


def swipe_sim(chapter_ready, pref_enabled, slots_count, cur_slot, direction):
    """端到端仿真：先 settle 边界判定，再 ReaderActivity 门控"""
    return reader_gate_sim(chapter_ready, pref_enabled,
                           pager_settle_sim(slots_count, cur_slot, direction))


def load_lifecycle_sim(urls):
    """仿真 loadOnline/loadLocalChapter：开始置 false，成功回调置 !urls.isEmpty()"""
    ready = False
    loading_mid = ready  # 加载中滑动时的门控值
    assert loading_mid is False
    if urls is None:      # 失败：不进入成功回调，保持 false
        return ready
    ready = len(urls) > 0  # 成功回调: chapterReady = !urls.isEmpty()
    return ready


ck('仿真：加载开始 chapterReady=false；成功 URLs 非空 → true',
   load_lifecycle_sim(['u1', 'u2']) is True)
ck('仿真：成功 URLs 为空 / 加载失败 → chapterReady=false',
   load_lifecycle_sim([]) is False
   and load_lifecycle_sim(None) is False)

# 加载中（currentUrls/slots 空、chapterReady=false）
ck('仿真：加载中(empty urls, chapterReady=false)任意方向滑动 → 0 次跨章',
   all(swipe_sim(False, True, 0, 0, d) is None for d in (-1, 1)))
ck('仿真：加载中(slots 非空但 chapterReady=false)末槽/首槽滑动 → 不跨章',
   swipe_sim(False, True, 3, 2, -1) is None
   and swipe_sim(False, True, 3, 0, 1) is None)

# 已就绪 + 首/末槽
ck('仿真：已就绪且停在末槽下滑 → 跨下一章',
   swipe_sim(True, True, 3, 2, -1) == 'next')
ck('仿真：已就绪停在第一槽上滑 → 跨上一章',
   swipe_sim(True, True, 3, 0, 1) == 'prev')
ck('仿真：已就绪但中间槽滑动 → 不跨章',
   swipe_sim(True, True, 3, 1, -1) is None
   and swipe_sim(True, True, 3, 1, 1) is None)
ck('仿真：已就绪单槽(仅1页)同时是首/末槽 → 下滑跨下一章、上滑跨上一章',
   swipe_sim(True, True, 1, 0, -1) == 'next'
   and swipe_sim(True, True, 1, 0, 1) == 'prev')
ck('仿真：开关关闭 → 一律不跨章（含末槽/首槽/加载中）',
   all(swipe_sim(True, False, n, s, d) is None
       for n, s, d in [(3, 2, -1), (3, 0, 1), (3, 1, -1), (0, 0, -1)]))
ck('仿真：未越过阈值不跨章（settle 内 Math.abs(effective)>threshold 保护）',
   pager_settle_sim(3, 2, 0.0) is None)

# =====================================================================
print('\n=== 5. 全局约束与构建产物 ===')
import glob
java_files = sorted(glob.glob(os.path.join(SRC, '*.java')))
ck('Java 源文件仍为 27 个（零新增 Java 文件）', len(java_files) == 27, len(java_files))
ck('本次 2 个修改文件无 Lambda 箭头 ->',
   all('->' not in rd(f) for f in ('ReaderActivity.java', 'PagerView.java')))
ck('全项目无 androidx 引用', 'androidx' not in ALL.lower())
apk = BASE + r'\android-mobile\CopyMangaMobile_2.3.apk'
ck('CopyMangaMobile_2.3.apk 存在且与修复产物一致(222325 字节)',
   os.path.exists(apk) and os.path.getsize(apk) == 222325,
   os.path.getsize(apk) if os.path.exists(apk) else 0)

ok = sum(1 for _, c in results if c)
print('\n==== 结果: %d 通过 / %d 失败 (共 %d) ====' % (ok, len(results) - ok, len(results)))
fails = [n for n, c in results if not c]
if fails:
    print('失败项:', fails)
sys.exit(0 if ok == len(results) else 1)
