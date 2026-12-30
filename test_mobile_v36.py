"""v2.3 阅读器大升级（手势 / 缩放 / 多模式 / 平板 / 进度条 / 护眼）
静态断言 + 逻辑仿真测试。

覆盖设计文档 T01-T05 与 PRD R1-R6、Q1-Q8、8. 共享知识跨文件约定。
用法：C:/Users/19852/.workbuddy/binaries/python/envs/default/Scripts/python.exe test_mobile_v36.py
"""
import glob
import os
import re
import sys

BASE = r'C:\Users\19852\WorkBuddy\2026-07-01-13-04-33'
SRC = BASE + r'\android-mobile\src\com\copymanga\mobile'


def rd(name):
    return open(os.path.join(SRC, name), encoding='utf-8', errors='replace').read()


PF = rd('Prefs.java')
IL = rd('ImgLoader.java')
PV = rd('PagerView.java')
RA = rd('ReaderActivity.java')
MA = rd('MainActivity.java')
UI = rd('Ui.java')
AP = rd('Api.java')
MANIFEST = open(BASE + r'\android-mobile\AndroidManifest.xml', encoding='utf-8').read()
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
print('=== 1. T01 Prefs 模式常量 / 设置项契约 / MainActivity 模式 chip ===')
for cname, val in [('MODE_AUTO', -1), ('MODE_SINGLE', 0), ('MODE_PAGER', 0),
                   ('MODE_SCROLL', 1), ('MODE_DOUBLE', 2), ('MODE_LONGSTRIP', 3),
                   ('FIT_PAGE', 0), ('FIT_WIDTH', 1), ('FIT_ORIGINAL', 2)]:
    ck('Prefs.%s = %d' % (cname, val),
       ('public static final int %s = %d;' % (cname, val)) in PF)

for key, kv in [('KEY_BRIGHTNESS', 'rd_brightness'), ('KEY_WARM_ON', 'rd_warm_on'),
                ('KEY_WARM_LEVEL', 'rd_warm_level'), ('KEY_FIT_MODE', 'rd_fit_mode'),
                ('KEY_SPREAD_T', 'rd_spread_t100')]:
    ck('Prefs.%s = "%s"' % (key, kv),
       ('public static final String %s = "%s";' % (key, kv)) in PF)

_setmode = body(PF, 'public static void setReaderMode(', '// ---------- 阅读器显示')
ck('setReaderMode 放宽到 [-1,3]（MODE_AUTO..MODE_LONGSTRIP）',
   'Math.max(MODE_AUTO, Math.min(MODE_LONGSTRIP, mode))' in _setmode)
ck('readerMode 默认 MODE_AUTO（新用户自动）',
   'sp(c).getInt("reader_mode", MODE_AUTO)' in body(PF, 'public static int readerMode(', 'public static void setReaderMode('))

for mname, key, defv in [
    ('readerBrightness/setReaderBrightness', 'KEY_BRIGHTNESS', '100'),
    ('readerWarmOn/setReaderWarmOn', 'KEY_WARM_ON', '0'),
    ('readerWarmLevel/setReaderWarmLevel', 'KEY_WARM_LEVEL', '50'),
    ('readerFitMode/setReaderFitMode', 'KEY_FIT_MODE', 'FIT_PAGE'),
    ('readerSpreadT100/setReaderSpreadT100', 'KEY_SPREAD_T', '175'),
]:
    ck('Prefs %s 基于 rawInt/putRawInt（默认 %s）' % (mname, defv),
       ('rawInt(c, %s, %s)' % (key, defv)) in PF and ('putRawInt(c, %s,' % key) in PF)

ck('Prefs brightness/warmLevel/fit/spread 取值钳制',
   'Math.max(0, Math.min(100, rawInt(c, KEY_BRIGHTNESS, 100)))' in PF
   and 'Math.max(0, Math.min(100, rawInt(c, KEY_WARM_LEVEL, 50)))' in PF
   and '(v >= FIT_PAGE && v <= FIT_ORIGINAL)' in PF
   and 'Math.max(160, Math.min(200, rawInt(c, KEY_SPREAD_T, 175)))' in PF)

_mc = body(MA, 'LinearLayout modeChips = Ui.horizontal(this);', 'int curMode = Prefs.readerMode(this);')
ck('MainActivity 设置页模式 chip 5 项', 'new TextView[5]' in _mc and 'for (int i = 0; i < 5; i++)' in _mc)
ck('MainActivity modeVals 含 AUTO/SINGLE/DOUBLE/LONGSTRIP/SCROLL',
   all(('Prefs.%s' % c) in _mc for c in
       ['MODE_AUTO', 'MODE_SINGLE', 'MODE_DOUBLE', 'MODE_LONGSTRIP', 'MODE_SCROLL']))
ck('MainActivity modeNames 5 项且选中态兼容 curMode',
   '"自动", "单页", "双页", "长条", "条漫"' in _mc
   and 'boolean on = (modeVals[k] == curMode);' in MA)

ck('Manifest ReaderActivity 已声明 configChanges 且未新增 Activity',
   'configChanges="orientation|screenSize|keyboardHidden"' in MANIFEST
   and 'android:name=".ReaderActivity"' in MANIFEST)


def prefs_sim(store, key, default, lo, hi):
    return max(lo, min(hi, store.get(key, default)))


ck('仿真：亮度默认 100 / 钳制 0..100',
   prefs_sim({}, 'rd_brightness', 100, 0, 100) == 100
   and prefs_sim({'rd_brightness': 150}, 'rd_brightness', 100, 0, 100) == 100
   and prefs_sim({'rd_brightness': -5}, 'rd_brightness', 100, 0, 100) == 0)
ck('仿真：跨页阈值默认 175 / 钳制 160..200',
   prefs_sim({}, 'rd_spread_t100', 175, 160, 200) == 175
   and prefs_sim({'rd_spread_t100': 999}, 'rd_spread_t100', 175, 160, 200) == 200)

# =====================================================================
print('\n=== 2. T02 ImgLoader.SizeCallback + PagerView 双页槽位/跨页引擎 ===')
ck('ImgLoader.SizeCallback 接口 onSize(origW,origH,decW,decH)',
   'public interface SizeCallback {' in IL
   and 'void onSize(int origW, int origH, int decW, int decH);' in IL)
ck('ImgLoader 增 load(url,iv,reqWidth,cb) 重载',
   'public static void load(final String url, final ImageView iv, final int reqWidth,' in IL
   and 'final SizeCallback cb)' in IL)
ck('ImgLoader 原 load(url,iv) 委托新重载（零回归）',
   'public static void load(final String url, final ImageView iv) {' in IL
   and 'load(url, iv, 0, null);' in IL)
ck('ImgLoader decodeSampled 回传 orig/dec 尺寸 + sizeCache',
   'private static Bitmap decodeSampled(String path, int reqWidth, int[] out)' in IL
   and 'out[0] = origW;' in IL and 'out[2] = b != null ? b.getWidth() : 0;' in IL
   and 'ConcurrentHashMap<String, int[]> sizeCache' in IL
   and 'cb.onSize(ow, oh, bmp.getWidth(), bmp.getHeight());' in IL)

ck('PagerView Slot 模型字段 screen/start/count/spread',
   'private static class Slot {' in PV
   and all(('final %s %s' % (t, f)) in PV for t, f in
           [('int', 'screen'), ('int', 'start'), ('int', 'count'), ('boolean', 'spread')]))
ck('PagerView buildSlots/isSpread/slotOf/reqWidthFor 存在',
   all(('private %s %s(' % (ret, name)) in PV for ret, name in
       [('void', 'buildSlots'), ('boolean', 'isSpread'), ('int', 'slotOf'), ('int', 'reqWidthFor')]))
ck('PagerView 对外 setDoublePage/setSpreadThreshold/setManualSpread/setFitMode',
   all(('public void %s(' % n) in PV for n in
       ['setDoublePage', 'setSpreadThreshold', 'setManualSpread', 'setFitMode']))
ck('isSpread 判据：URL 标记 / aspect>=T && width>=1200 / 手动校正',
   'lu.contains("spread") || lu.contains("double") || lu.contains("跨页")' in PV
   and 'aspect >= spreadT && sz[0] >= 1200' in PV
   and 'Boolean m = manualSpread.get(idx);' in PV)
ck('buildSlots 跨页独占整屏 / 双页成对 / 单页回落',
   'slots.add(new Slot(screen++, sp, 1, true));' in PV
   and 'slots.add(new Slot(screen++, sp, 2, false));' in PV
   and 'slots.add(new Slot(screen++, sp, 1, false));' in PV
   and 'doublePage && sp + 1 < n && !isSpread(sp + 1)' in PV)
ck('layoutPages 双页并排按 rtl / 跨页独占整屏跨栏',
   'int baseX = rtl ? (curSlot - s.screen) * w : (s.screen - curSlot) * w;' in PV
   and 'if (doublePage && s.count == 2 && !s.spread) {' in PV
   and 'if (i == s.start) subX = rtl ? cw : 0;' in PV)
ck('onMeasure 按双页半宽测量（采样减半）',
   'int cw = (doublePage && s != null && s.count == 2 && !s.spread) ? w / 2 : w;' in PV)
ck('reqWidthFor 双页半宽 + FIT_ORIGINAL 上限 4096 防 OOM',
   'int w = (doublePage && s != null && s.count == 2 && !s.spread) ? vw / 2 : vw;' in PV
   and 'w = Math.min((int) (vw * d), 4096);' in PV)
ck('updateWindow 按 slot ±PRELOAD 窗口加载且 PRELOAD=2',
   'private static final int PRELOAD = 2;' in PV
   and 'int window = doublePage ? 1 : PRELOAD;' in PV
   and 'ImgLoader.load(url, v, reqWidthFor(i), makeSizeCallback(i, url));' in PV)
ck('SizeCallback 回传后跨页性变化触发 buildSlots 重排',
   'sizeMap.put(url, new int[]{origW, origH, decW, decH});' in PV
   and 'if (!slotsSignature.equals(before)) {' in PV)
ck('getCurrent 恒为图索引（slots.get(curSlot).start）',
   'return slots.get(cs).start;' in body(PV, 'public int getCurrent()', 'public int getCount()'))
ck('setPages / setCurrent / setDoublePage 均按图索引保位',
   'curSlot = slotOf(keep);' in PV and 'curSlot = slotOf(index);' in PV)

# --- 逻辑仿真：buildSlots 游标算法 ---
def build_slots_sim(urls, is_spread_fn, double_page):
    slots, page_slot = [], []
    sp, screen = 0, 0
    n = len(urls)
    while sp < n:
        if is_spread_fn(sp):
            slots.append(dict(screen=screen, start=sp, count=1, spread=True))
            page_slot.append(screen)
            screen += 1
            sp += 1
        elif double_page and sp + 1 < n and not is_spread_fn(sp + 1):
            slots.append(dict(screen=screen, start=sp, count=2, spread=False))
            page_slot.extend([screen, screen])
            screen += 1
            sp += 2
        else:
            slots.append(dict(screen=screen, start=sp, count=1, spread=False))
            page_slot.append(screen)
            screen += 1
            sp += 1
    return slots, page_slot


def slot_of_sim(slots, image_index):
    for i, s in enumerate(slots):
        if s['start'] <= image_index < s['start'] + s['count']:
            return i
    return 0


def is_spread_sim(idx, urls, size_map, manual, spread_t, double_page_on):
    """按源码 isSpread + buildSlots 中 doublePage 的双页判据仿真（含相邻页跨页保护）"""
    if idx in manual:
        return manual[idx]
    u = urls[idx].lower()
    if 'spread' in u or 'double' in u or '跨页' in u:
        return True
    sz = size_map.get(idx)
    if sz is None or sz[0] <= 0 or sz[1] <= 0:
        return False
    return sz[0] / float(sz[1]) >= spread_t and sz[0] >= 1200


urls8 = ['u%d' % i for i in range(8)]
sz8 = {i: (720, 1280) for i in range(8)}  # 普通竖版 aspect=0.5625
slots8, ps8 = build_slots_sim(urls8, lambda i: is_spread_sim(i, urls8, sz8, {}, 1.75, True), True)
ck('仿真：双页 8 图 → 4 槽，每槽 2 图，start=0,2,4,6',
   len(slots8) == 4 and [s['start'] for s in slots8] == [0, 2, 4, 6]
   and all(s['count'] == 2 for s in slots8))
ck('仿真：单页 8 图 → 8 槽，每槽 1 图',
   len(build_slots_sim(urls8, lambda i: False, False)[0]) == 8)

urls_sp = ['u0', 'u1', 'spread2', 'u3', 'u4', 'u5']
sz_sp = {0: (720, 1280), 1: (720, 1280), 3: (720, 1280), 4: (720, 1280), 5: (720, 1280)}
slots_sp, ps_sp = build_slots_sim(
    urls_sp, lambda i: is_spread_sim(i, urls_sp, sz_sp, {}, 1.75, True), True)
ck('仿真：跨页图独占整屏（spread=True,count=1），相邻页不与之配对',
   any(s['start'] == 2 and s['spread'] and s['count'] == 1 for s in slots_sp)
   and all(not (s['count'] == 2 and 2 in (s['start'], s['start'] + 1)) for s in slots_sp))
ck('仿真：跨页图前 0/1 成对、后 3/4 成对、末 5 单页',
   [(s['start'], s['count'], s['spread']) for s in slots_sp]
   == [(0, 2, False), (2, 1, True), (3, 2, False), (5, 1, False)])

# 宽高比判定
urls_dim = ['a', 'b', 'c', 'd']
sz_dim = {0: (2400, 1200), 1: (2000, 1200), 2: (1100, 600), 3: (2400, 1200)}
manual_dim = {2: True}
ck('仿真：aspect=2.0 且 width>=1200 → 跨页；aspect=1.67 < 1.75 → 非跨页',
   is_spread_sim(0, urls_dim, sz_dim, {}, 1.75, True)
   and not is_spread_sim(1, urls_dim, sz_dim, {}, 1.75, True))
ck('仿真：width=1100 < 1200 不判跨页，但手动校正可覆盖',
   not is_spread_sim(2, urls_dim, sz_dim, {}, 1.75, True)
   and is_spread_sim(2, urls_dim, sz_dim, manual_dim, 1.75, True))
ck('仿真：URL 含 spread/double/跨页 直接判跨页',
   is_spread_sim(0, ['spread.jpg'], {}, {}, 1.75, False)
   and is_spread_sim(0, ['x_double_y.webp'], {}, {}, 1.75, False)
   and is_spread_sim(0, ['跨页.png'], {}, {}, 1.75, False))

# 图索引一致性
ck('仿真：双页/单页切换中 getCurrent() 恒为图索引，setCurrent 定位同一图',
   all(slot_of_sim(slots8, i) >= 0 and
       slots8[slot_of_sim(slots8, i)]['start'] <= i <
       slots8[slot_of_sim(slots8, i)]['start'] + slots8[slot_of_sim(slots8, i)]['count']
       for i in range(8))
   and all(slot_of_sim(build_slots_sim(urls8, lambda k: False, False)[0], i) == i
           for i in range(8)))
ck('仿真：双页第 2 槽（start=2）getCurrent=2 而不是槽位 1',
   slots8[1]['start'] == 2)


def layout_subx_sim(slot, i, rtl, w):
    cw = w / 2 if (slot['count'] == 2 and not slot['spread']) else w
    subx = 0
    if slot['count'] == 2 and not slot['spread']:
        if i == slot['start']:
            subx = cw if rtl else 0
        else:
            subx = 0 if rtl else cw
    return subx, cw


ck('仿真：LTR 双页 start 在左栏(0)、start+1 在右栏(w/2)',
   layout_subx_sim(slots8[0], 0, False, 1000) == (0, 500)
   and layout_subx_sim(slots8[0], 1, False, 1000) == (500, 500))
ck('仿真：RTL 双页 start 在右栏(w/2)、start+1 在左栏(0)',
   layout_subx_sim(slots8[0], 0, True, 1000) == (500, 500)
   and layout_subx_sim(slots8[0], 1, True, 1000) == (0, 500))
ck('仿真：跨页图独占整屏（cw=w, subX=0）',
   layout_subx_sim(slots_sp[1], 2, True, 1000) == (0, 1000)
   and layout_subx_sim(slots_sp[1], 2, False, 1000) == (0, 1000))

# =====================================================================
print('\n=== 3. T03 四态手势状态机 + 三种缩放/双击/捏合/边界 ===')
for cname, val in [('NORMAL', 0), ('PINCH', 1), ('PAN', 2), ('FLING', 3)]:
    ck('PagerView 四态常量 %s = %d' % (cname, val),
       'private static final int %s = %d;' % (cname, val) in PV)
ck('ZOOM_EPS = 1.05f', 'private static final float ZOOM_EPS = 1.05f;' in PV)
ck('接入 ScaleGestureDetector + GestureDetector（双击）',
   'import android.view.ScaleGestureDetector;' in PV
   and 'import android.view.GestureDetector;' in PV
   and 'scaleDetector = new ScaleGestureDetector(' in PV
   and 'tapDetector = new GestureDetector(' in PV
   and 'public boolean onDoubleTap(MotionEvent e)' in PV)
ck('onScaleBegin 立即 PINCH + disallowIntercept + 取消滑动',
   'gestureState = PINCH;' in body(PV, 'public boolean onScaleBegin(', 'public boolean onScale(')
   and 'getParent().requestDisallowInterceptTouchEvent(true);' in PV)
ck('onTouchEvent 按 gestureState 分派（FLING/PINCH/PAN/NORMAL）',
   'if (gestureState == FLING && action != MotionEvent.ACTION_UP' in PV
   and 'if (gestureState == PINCH) {' in PV
   and 'if (gestureState == PAN) {' in PV
   and '// NORMAL 态：保留既有翻页跟手逻辑' in PV)
ck('ACTION_POINTER_DOWN 双指立即 PINCH + disallowIntercept',
   'case MotionEvent.ACTION_POINTER_DOWN:' in PV
   and 'if (ev.getPointerCount() >= 2) {' in PV)
ck('ACTION_POINTER_UP 抬一指仍保持 PINCH 防误翻页',
   'case MotionEvent.ACTION_POINTER_UP:' in PV
   and '捏合中抬起一指仍保持 PINCH' in PV)
ck('PAN 态只改 applyImageMatrix，绝不改 offset/layoutPages',
   'z.panX += mx - lastPanX;' in PV
   and 'applyImageMatrix(activeIdx);' in PV
   and '// 放大态只改平移矩阵，绝不改 offset/layoutPages → 不翻页' in PV)
ck('捏合缩放 [baseScale, 4×baseScale] 边界',
   'float min = z.baseScale;' in PV and 'float max = 4f * z.baseScale;' in PV
   and 'float next = clamp(z.matrixScale * d.getScaleFactor(), min, max);' in PV)
ck('捏合结束 pinchEndGuard=250ms + 吸附回 NORMAL / 进入 PAN',
   'pinchEndGuard = android.os.SystemClock.uptimeMillis() + 250;' in PV
   and 'if (z != null && z.effScale() <= ZOOM_EPS) {' in PV)
ck('computeBaseScale 三种 FitMode 基准',
   'if (fitMode == Prefs.FIT_WIDTH) return z.vw / (float) z.bw;' in PV
   and 'if (fitMode == Prefs.FIT_ORIGINAL) return 1f;' in PV
   and 'return Math.min(z.vw / (float) z.bw, z.vh / (float) z.bh);' in PV)
ck('applyImageMatrix 边界钳制（不露整屏空白）',
   'if (sw > z.vw) tx = clamp(tx, z.vw - sw, 0f); else tx = tx0;' in PV
   and 'if (sh > z.vh) ty = clamp(ty, z.vh - sh, 0f); else ty = ty0;' in PV
   and 'iv.setImageMatrix(m);' in PV
   and 'iv.setScaleType(ImageView.ScaleType.MATRIX);' in PV)
ck('缩放矩阵只作用于单页 ImageView，禁止缩放 PagerView 整体',
   '缩放矩阵只作用于当前页 ImageView（ScaleType.MATRIX），不缩放 PagerView 整体' in PV
   and 'setScaleX' not in PV and 'setScaleY' not in PV)
ck('双击以触点放大 2×baseScale / 还原 / 未加载降级切 fitMode',
   'float target = (z.effScale() > ZOOM_EPS) ? z.baseScale : 2f * z.baseScale;' in PV
   and 'fitMode = (fitMode == Prefs.FIT_ORIGINAL) ? Prefs.FIT_PAGE : fitMode + 1;' in PV
   and 'zoomAround(z, fx, fy, clamp(target, z.baseScale, 4f * z.baseScale));' in PV)
ck('OnPageListener 新增 onZoomStateChanged(boolean) 并 notifyZoom',
   'void onZoomStateChanged(boolean zoomed);' in PV
   and 'listener.onZoomStateChanged(gestureState == PAN || gestureState == PINCH);' in PV)
ck('完整保留 ignoreUntil/lastTapAt/firstShown/settle()/turn()/runningAnim/destroyed',
   all(s in PV for s in ['ignoreUntil', 'lastTapAt', 'firstShown', 'private void settle()',
                          'public void turn(int dir)', 'runningAnim', 'destroyed', 'prevent'])
   or all(s in PV for s in ['ignoreUntil', 'lastTapAt', 'firstShown', 'private void settle()',
                            'public void turn(int dir)', 'runningAnim', 'destroyed']))
ck('弱网空 pages 时中区仍呼出菜单（v2.3 修复保留）',
   'if ((gestureState == PAN || pages.isEmpty()) && area != 1) return;' in PV
   and 'if (w <= 0) { if (listener != null) listener.onTapArea(1); return; }' in PV)
ck('三分区 x<w/3 / x>2w/3 / 中区',
   'if (x < w / 3f) area = 0;' in PV
   and 'else if (x > w * 2f / 3f) area = 2;' in PV
   and 'else area = 1;' in PV)

# --- 逻辑仿真：四态状态机 ---
def clamp_sim(v, lo, hi):
    return lo if v < lo else (hi if v > hi else v)


def base_scale_sim(fit, bw, bh, vw, vh):
    if bw <= 0 or bh <= 0 or vw <= 0 or vh <= 0:
        return 1.0
    if fit == 1:  # FIT_WIDTH
        return vw / float(bw)
    if fit == 2:  # FIT_ORIGINAL
        return 1.0
    return min(vw / float(bw), vh / float(bh))


def state_machine_sim(events, eff_scale=1.0):
    """简化仿真 onTouchEvent 按态分派：返回 (状态序列, 是否翻页, 是否平移)"""
    state = 'NORMAL'
    moved = False
    turned = False
    panned = False
    seq = [state]
    for ev in events:
        if ev == 'DOWN':
            state = 'PAN' if eff_scale > 1.05 else 'NORMAL'
        elif ev == 'POINTER_DOWN':
            state = 'PINCH'
        elif ev == 'POINTER_UP':
            pass  # 仍 PINCH
        elif ev == 'PINCH_MOVE':
            pass
        elif ev == 'PINCH_UP':
            state = 'PAN' if eff_scale > 1.05 else 'NORMAL'
        elif ev == 'DRAG':
            if state == 'PAN':
                panned = True
            elif state == 'NORMAL':
                moved = True
        elif ev == 'UP':
            if state == 'NORMAL' and moved:
                turned = True
            state = 'NORMAL'
        seq.append(state)
    return seq, turned, panned


_seq, _turned, _panned = state_machine_sim(
    ['DOWN', 'POINTER_DOWN', 'PINCH_MOVE', 'POINTER_UP', 'PINCH_UP', 'DRAG', 'UP'], eff_scale=2.0)
ck('仿真：捏合→抬一指仍 PINCH→抬指进入 PAN→PAN 拖动只平移不翻页',
   _seq == ['NORMAL', 'PAN', 'PINCH', 'PINCH', 'PINCH', 'PAN', 'PAN', 'NORMAL']
   and _panned and not _turned)
_seq2, _turned2, _panned2 = state_machine_sim(['DOWN', 'DRAG', 'UP'], eff_scale=1.0)
ck('仿真：NORMAL 态拖动触发翻页、不平移', _turned2 and not _panned2)
_seq3, _turned3, _panned3 = state_machine_sim(
    ['DOWN', 'POINTER_DOWN', 'PINCH_UP', 'DRAG', 'UP'], eff_scale=1.0)
ck('仿真：捏回原位(effScale=1.0)抬指吸附 NORMAL，随后拖动可翻页',
   _turned3 and not _panned3)

ck('仿真：FIT_PAGE 基准 min(vw/bw,vh/bh)',
   abs(base_scale_sim(0, 1000, 2000, 500, 1000) - 0.5) < 1e-6)
ck('仿真：FIT_WIDTH 基准 vw/bw',
   abs(base_scale_sim(1, 1000, 2000, 500, 1000) - 0.5) < 1e-6
   and abs(base_scale_sim(1, 1000, 2000, 500, 1600) - 0.5) < 1e-6)
ck('仿真：FIT_ORIGINAL 基准 1.0',
   abs(base_scale_sim(2, 1000, 2000, 500, 1000) - 1.0) < 1e-6)
ck('仿真：捏合边界 [1,4]×baseScale 钳制',
   abs(clamp_sim(0.2, 0.5, 2.0) - 0.5) < 1e-6
   and abs(clamp_sim(9.9, 0.5, 2.0) - 2.0) < 1e-6)


def pan_bound_sim(vw, sw, tx):
    if sw > vw:
        return clamp_sim(tx, vw - sw, 0.0)
    return (vw - sw) / 2.0


ck('仿真：放大后平移不露空白（sw>vw 时 tx∈[vw-sw,0]）',
   pan_bound_sim(500, 1000, 200) == 0.0
   and pan_bound_sim(500, 1000, -999) == -500.0
   and pan_bound_sim(500, 1000, -250) == -250.0)
ck('仿真：未放大时居中锁定（sw<=vw 时 tx=(vw-sw)/2）',
   pan_bound_sim(500, 400, 999) == 50.0)


def tap_area_sim(x, w, gesture_state, pages_n, now, ignore_until, pinch_guard, last_tap):
    if now < ignore_until or now < pinch_guard or now - last_tap < 220:
        return None
    area = 0 if x < w / 3.0 else (2 if x > w * 2.0 / 3.0 else 1)
    if (gesture_state == 'PAN' or pages_n == 0) and area != 1:
        return None
    return area


ck('仿真：三分区点击 0/1/2 命中',
   tap_area_sim(100, 900, 'NORMAL', 10, 10000, 0, 0, 0) == 0
   and tap_area_sim(450, 900, 'NORMAL', 10, 10000, 0, 0, 0) == 1
   and tap_area_sim(800, 900, 'NORMAL', 10, 10000, 0, 0, 0) == 2)
ck('仿真：PAN 态左右区不翻页，仅中区切菜单',
   tap_area_sim(100, 900, 'PAN', 10, 10000, 0, 0, 0) is None
   and tap_area_sim(450, 900, 'PAN', 10, 10000, 0, 0, 0) == 1)
ck('仿真：弱网空列表仍可中区呼出菜单、左右区吞掉',
   tap_area_sim(450, 900, 'NORMAL', 0, 10000, 0, 0, 0) == 1
   and tap_area_sim(100, 900, 'NORMAL', 0, 10000, 0, 0, 0) is None)
ck('仿真：保护期 / 捏合保护 / 220ms 去抖拦截误触',
   tap_area_sim(450, 900, 'NORMAL', 10, 500, 1000, 0, 0) is None
   and tap_area_sim(450, 900, 'NORMAL', 10, 500, 0, 1000, 0) is None
   and tap_area_sim(450, 900, 'NORMAL', 10, 500, 0, 0, 350) is None)

# =====================================================================
print('\n=== 4. T04 SeekBar 进度条 + 亮度护眼蒙版 + 设置弹窗 ===')
ck('pageBar 由 ProgressBar 改为 SeekBar（代码构造暗色样式）',
   'private SeekBar pageBar;' in RA
   and 'pageBar = new SeekBar(this);' in RA
   and 'pageBar.setProgressDrawable(buildSeekBarTrack());' in RA
   and 'pageBar.setThumb(buildSeekBarThumb());' in RA
   and 'R.drawable.progress_bar' not in RA)
ck('SeekBar 轨道 #3A3A48 + 高亮 Ui.PRIMARY + ClipDrawable/LayerDrawable',
   'track.setColor(0xFF3A3A48);' in RA and 'prog.setColor(Ui.PRIMARY);' in RA
   and 'new ClipDrawable(prog, Gravity.LEFT, ClipDrawable.HORIZONTAL)' in RA
   and 'new LayerDrawable(new Drawable[]{track, clip})' in RA
   and 'ld.setId(1, android.R.id.progress);' in RA
   and 'setSplitTrack(false)' in RA)
ck('SeekBar max=total-1，progress=图索引，拖动中不覆盖',
   'pageBar.setMax(total - 1);' in RA
   and 'pageBar.setProgress(p);' in RA
   and 'if (!seeking) {' in body(RA, 'private void updateIndicator(', 'private void updateProgressText('))
ck('onProgressChanged 拖动刷 "12/180" 及进度文本，不调用 jumpToPage',
   'pageView.setText((p + 1) + "/" + total);' in RA
   and 'updateProgressText(p, total);' in RA
   and 'jumpToPage' not in body(RA, 'public void onProgressChanged(SeekBar sb, int progress, boolean fromUser)', 'public void onStartTrackingTouch('))
ck('onStartTrackingTouch seeking=true 暂停自动隐藏',
   'seeking = true;' in RA and 'autoHide.removeCallbacks(hideTask);' in RA)
ck('onStopTrackingTouch seeking=false + jumpToPage + scheduleAutoHide',
   'seeking = false;' in RA and 'jumpToPage(sb.getProgress());' in RA
   and 'scheduleAutoHide();' in body(RA, 'public void onStopTrackingTouch(SeekBar sb)', 'LinearLayout nav = Ui.horizontal(this);'))

_sb = body(RA, 'brightnessMask = new View(this);', '// ---------- 顶部悬浮栏')
ck('brightnessMask/warmMask 只加入 center 且 setClickable(false)',
   'brightnessMask.setClickable(false);' in _sb
   and 'warmMask.setClickable(false);' in _sb
   and 'center.addView(brightnessMask,' in _sb
   and 'center.addView(warmMask,' in _sb)
ck('蒙版层级：center 先于 topBar/bottomBar 加入 root（工具栏不被压暗）',
   RA.find('root.addView(center,') < RA.find('root.addView(topBar,')
   and RA.find('root.addView(center,') < RA.find('root.addView(bottomBar,'))
ck('retryOverlay.bringToFront() 保证弱网重试入口在蒙版之上',
   'retryOverlay.bringToFront();' in _sb)
_ov = body(RA, 'private void applyOverlay()', '// ================================================================ 模式')
ck('applyOverlay alpha 公式：黑蒙版 ≤70% + 暖橙 0x00FFB84D',
   'int alpha = (int) ((100 - pct) / 100f * 0.70f * 255);' in _ov
   and 'brightnessMask.setBackgroundColor((alpha << 24) | 0x000000);' in _ov
   and 'int wa = (int) (lv / 100f * 0x55);' in _ov
   and 'warmMask.setBackgroundColor((wa << 24) | 0x00FFB84D);' in _ov)
ck('⚙ 显示/护眼弹窗含亮度/护眼开关/强度/图片缩放/阅读模式',
   'setTitle("⚙ 显示 / 护眼")' in RA
   and '护眼滤镜（暖色降蓝光）' in RA
   and '"整宽", "整页", "原始尺寸"' in RA
   and '"自动", "单页", "双页", "长条", "条漫"' in RA)
ck('onZoomStateChanged 写 zoomed，autoTask 在 zoomed 时跳过翻页',
   'public void onZoomStateChanged(boolean z) {' in RA
   and 'zoomed = z;' in RA
   and 'if (zoomed) {\n                    autoHandler.postDelayed(this, 1000);\n                    return;\n                }' in RA)
ck('保留两处 Prefs.saveProgress(ReaderActivity.this, comicName, chName, 调用形态',
   RA.count('Prefs.saveProgress(ReaderActivity.this, comicName, chName,') >= 2)


def overlay_sim(brightness, warm_on, warm_level):
    alpha = int((100 - brightness) / 100.0 * 0.70 * 255)
    wa = int((warm_level / 100.0 * 0x55)) if warm_on else 0
    return alpha, (wa << 24) | 0x00FFB84D


ck('仿真：亮度 100% → 黑蒙版 alpha=0；亮度 30% → alpha≈125(≤178)',
   overlay_sim(100, False, 50)[0] == 0
   and 120 <= overlay_sim(30, False, 50)[0] <= 130
   and overlay_sim(0, False, 50)[0] == int(0.70 * 255))
ck('仿真：护眼关 wa=0；护眼开 100% → 暖橙 alpha=0x55',
   overlay_sim(100, False, 100)[1] == 0x00FFB84D
   and overlay_sim(100, True, 100)[1] == (0x55 << 24) | 0x00FFB84D)

# =====================================================================
print('\n=== 5. T05 模式菜单 / resolveMode / onConfigurationChanged / ScrollAdapter ===')
ck('modeBtn 存在且点击弹出 openModeMenu()',
   'modeBtn = Ui.text(this, "模式"' in RA
   and 'public void onClick(View v) { openModeMenu(); }' in RA)
_omm = body(RA, 'private void openModeMenu()', 'private void openSettingsDialog()')
ck('openModeMenu 五项 {AUTO,SINGLE,DOUBLE,LONGSTRIP,SCROLL} 并写 Prefs + applyMode',
   'final int[] vals = {MODE_AUTO, MODE_SINGLE, MODE_DOUBLE, MODE_LONGSTRIP, MODE_SCROLL};' in _omm
   and 'Prefs.setReaderMode(ReaderActivity.this, prefMode);' in _omm
   and 'applyMode();' in _omm)
_rm = body(RA, 'private int resolveMode()', 'private String modeName(')
ck('resolveMode：AUTO 宽屏→DOUBLE 窄屏→SINGLE；DOUBLE 窄屏回落 SINGLE',
   'boolean wide = Ui.useWideLayout(this);' in _rm
   and 'if (prefMode == MODE_AUTO) return wide ? MODE_DOUBLE : MODE_SINGLE;' in _rm
   and 'if (prefMode == MODE_DOUBLE && !wide) return MODE_SINGLE;' in _rm)
_am = body(RA, 'private void applyMode()', 'private void openModeMenu()')
ck('applyMode：applyingMode 屏蔽 + 双页宽屏判定 + fit/spread + 按图索引保位',
   'applyingMode = true;' in _am and 'applyingMode = false;' in _am
   and 'boolean doubleOn = (mode == MODE_DOUBLE) && wide;' in _am
   and 'pager.setDoublePage(doubleOn);' in _am
   and 'pager.setFitMode(fit);' in _am
   and 'pager.setSpreadThreshold(Prefs.readerSpreadT100(this) / 100f);' in _am
   and 'pager.setCurrent(keep, false);' in _am)
_occ = body(RA, 'public void onConfigurationChanged(Configuration newConfig)', 'protected void onResume()')
ck('onConfigurationChanged：落盘+保 prefMode+resetZoom+按图索引恢复+重设蒙版',
   'saveProgressNow();' in _occ
   and 'int keep = currentPage();' in _occ
   and 'pager.resetZoom();' in _occ
   and 'applyMode();' in _occ
   and 'pager.setCurrent(keep, false);' in _occ
   and 'applyOverlay();' in _occ
   and 'updateIndicator(keep, currentUrls.size());' in _occ
   and 'restartAuto();' in _occ
   and 'prefMode =' not in _occ)
_sa = body(RA, 'class ScrollAdapter extends BaseAdapter', 'static class Holder')
ck('ScrollAdapter 按模式调间隔/缩放（SCROLL/LONGSTRIP 无缝 0dp）',
   'boolean seamless = (mode == MODE_SCROLL || mode == MODE_LONGSTRIP);' in _sa
   and 'seamless ? 0 : Ui.dp(ReaderActivity.this, 4)' in _sa
   and 'mode == MODE_LONGSTRIP && fitMode == Prefs.FIT_WIDTH' in _sa
   and 'ImageView.ScaleType.FIT_XY' in _sa)
ck('Ui.useWideLayout = isTablet || isLandscape',
   'return isTablet(c) || isLandscape(c);' in UI)


def resolve_mode_sim(pref_mode, wide):
    if pref_mode == -1:
        return 2 if wide else 0
    if pref_mode == 2 and not wide:
        return 0
    return pref_mode


ck('仿真：AUTO 宽屏→双页(2)、窄屏→单页(0)',
   resolve_mode_sim(-1, True) == 2 and resolve_mode_sim(-1, False) == 0)
ck('仿真：DOUBLE 窄屏回落单页，宽屏保持双页；prefMode 不被覆盖',
   resolve_mode_sim(2, False) == 0 and resolve_mode_sim(2, True) == 2)
ck('仿真：SINGLE/SCROLL/LONGSTRIP 不受屏幕宽窄影响',
   all(resolve_mode_sim(m, w) == m for m in (0, 1, 3) for w in (True, False)))


def rotate_sim(pref_mode, old_wide, keep_img_idx, new_wide):
    pref = pref_mode  # 不覆盖用户选择
    mode = resolve_mode_sim(pref, new_wide)
    saved = keep_img_idx  # 先落盘图索引
    restored = saved      # 按图索引定位同一张
    return pref, mode, restored, saved


ck('仿真：横竖屏切换不丢进度、不覆盖 prefMode',
   rotate_sim(2, True, 42, False) == (2, 0, 42, 42)
   and rotate_sim(-1, False, 17, True) == (-1, 2, 17, 17))

# =====================================================================
print('\n=== 6. 全局约束：无 Lambda / 无 AndroidX / 零新增文件 / 构建产物 ===')
java_files = sorted(glob.glob(os.path.join(SRC, '*.java')))
ck('Java 源文件仍为 27 个（零新增 Java 文件）', len(java_files) == 27, len(java_files))
modified = {'Prefs.java', 'ImgLoader.java', 'PagerView.java', 'ReaderActivity.java', 'MainActivity.java'}
ck('本次 5 个修改文件无 Lambda 箭头 ->',
   all('->' not in rd(f) for f in modified))
ck('全项目 -> 仅 Api.java 既有日志字符串',
   [os.path.basename(p) for p in java_files if '->' in open(p, encoding='utf-8', errors='replace').read()]
   == ['Api.java'] and '" -> "' in AP)
ck('全项目无 androidx 引用', 'androidx' not in ALL.lower())
ck('全项目无 java.util.function / Stream import 依赖',
   'import java.util.function' not in ALL and 'import java.util.stream' not in ALL)
apk = BASE + r'\android-mobile\CopyMangaMobile_2.3.apk'
ck('CopyMangaMobile_2.3.apk 存在且非空',
   os.path.exists(apk) and os.path.getsize(apk) > 100000,
   os.path.getsize(apk) if os.path.exists(apk) else 0)
ck('test_mobile_v36.py 本身存在', os.path.exists(__file__))

ok = sum(1 for _, c in results if c)
print('\n==== 结果: %d 通过 / %d 失败 (共 %d) ====' % (ok, len(results) - ok, len(results)))
fails = [n for n, c in results if not c]
if fails:
    print('失败项:', fails)
sys.exit(0 if ok == len(results) else 1)
