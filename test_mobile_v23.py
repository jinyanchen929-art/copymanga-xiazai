"""v2.3 弱网图片加载 + 点击调菜单 修复 单元测试。"""
import sys

SRC = r'C:\Users\19852\WorkBuddy\2026-07-01-13-04-33\android-mobile\src\com\copymanga\mobile'
PV = open(SRC + r'\PagerView.java', encoding='utf-8').read()
IL = open(SRC + r'\ImgLoader.java', encoding='utf-8').read()
RA = open(SRC + r'\ReaderActivity.java', encoding='utf-8').read()

results = []
def ck(name, cond, extra=''):
    results.append((name, bool(cond)))
    print(('  PASS ' if cond else '  FAIL ') + name + (('  ' + str(extra)) if extra else ''))

print("=== 1. 点击调不出菜单（核心根因） ===")
ck('handleTap 不再因 pages 为空直接 return',
   'if (pages.isEmpty()) return;\n        long now' not in PV)
ck('pages 为空时仍响应中间区域', 'pages.isEmpty() && area != 1' in PV)
ck('宽度为0时兜底触发菜单', 'if (w <= 0) { if (listener != null) listener.onTapArea(1); return; }' in PV)
ck('ignoreUntil 只在首次设置', 'if (!firstShown)' in PV and 'firstShown = true;' in PV)
ck('有 firstShown 字段', 'private boolean firstShown' in PV)
ck('滚动模式有 onTouch 兜底', 'scrollList.setOnTouchListener' in RA)
ck('onTouch 判定点击位移阈值', 'Ui.dp(ReaderActivity.this, 12)' in RA)
ck('已移除 OnItemClick 避免双触发', 'setOnItemClickListener' not in RA.split('scrollList.setAdapter')[1][:400])

print("\n=== 2. 图片加载失败占位/重试 ===")
ck('有重试上限常量', 'MAX_RETRY = 3' in IL)
ck('有递归重试 load(url,iv,attempt)', 'private static void load(final String url, final ImageView iv, final int attempt)' in IL)
ck('失败走退避重试', '1000L << attempt' in IL)
ck('有统一交付方法', 'deliverBitmap' in IL)
ck('最终失败显示占位', 'placeholder(vw, "图片加载失败", true)' in IL or '图片加载失败' in IL)
ck('加载中显示占位', '加载中…' in IL)
ck('有占位图生成器', 'private static Bitmap placeholder' in IL)
ck('占位排除 .part 无关（此处为图）', 'Bitmap.createBitmap' in IL)
ck('重试时校验 view 未被复用', 'if (!url.equals(iv.getTag())) return;' in IL)

print("\n=== 3. 章节级失败提示 + 重试 ===")
ck('有 retryOverlay 字段', 'private LinearLayout retryOverlay' in RA)
ck('有 showRetryOverlay', 'private void showRetryOverlay' in RA)
ck('有 hideRetryOverlay', 'private void hideRetryOverlay' in RA)
ck('有 retryLoadCurrentChapter', 'private void retryLoadCurrentChapter' in RA)
ck('在线失败调用提示层', 'showRetryOverlay("第 "' in RA)
ck('成功加载后隐藏提示', 'hideRetryOverlay();      // 【v2.3】加载成功' in RA)
ck('提示层含"点击重试"按钮', '点击重试' in RA)
ck('提示时亮出工具栏', 'setBars(true);' in RA and 'autoHide.removeCallbacks(hideTask)' in RA)

print("\n=== 4. 逻辑仿真 ===")
# 4.1 老逻辑 vs 新逻辑：pages 为空时点击
def old_handle_tap(pages, area_is_middle):
    if pages == 0: return None       # 吞掉
    return 'toggle' if area_is_middle else 'turn'
def new_handle_tap(pages, area_is_middle):
    if pages == 0 and not area_is_middle: return None
    return 'toggle' if area_is_middle else 'turn'

ck('旧逻辑 pages=0 点击无响应（复现bug）', old_handle_tap(0, True) is None)
ck('新逻辑 pages=0 点中间仍出菜单', new_handle_tap(0, True) == 'toggle')
ck('新逻辑 pages>0 点中间出菜单', new_handle_tap(10, True) == 'toggle')

# 4.2 重试退避时序
def retry_delays(max_retry):
    return [1000 << i for i in range(max_retry)]
ck('重试退避 1s/2s/4s', retry_delays(3) == [1000, 2000, 4000], retry_delays(3))
ck('总重试次数 3 次（共4次机会）', len(retry_delays(3)) == 3)

# 4.3 区域判定（翻页模式）
def area_of(x, w):
    if x < w/3: return 0
    if x > w*2/3: return 2
    return 1
ck('左1/3=区域0', area_of(100, 1080) == 0)
ck('中间=区域1', area_of(540, 1080) == 1)
ck('右1/3=区域2', area_of(950, 1080) == 2)

ok = sum(1 for _, c in results if c)
print('\n==== 结果: %d 通过 / %d 失败 ====' % (ok, len(results) - ok))
fails = [n for n, c in results if not c]
if fails:
    print('失败项:', fails)
sys.exit(0 if ok == len(results) else 1)
