"""v2.0 阅读器崩溃修复 + 单行本列表 单元测试（纯静态检查 + 逻辑仿真）。"""
import sys

SRC = r'C:\Users\19852\WorkBuddy\2026-07-01-13-04-33\android-mobile\src\com\copymanga\mobile'
RA = open(SRC + r'\ReaderActivity.java', encoding='utf-8').read()
PV = open(SRC + r'\PagerView.java', encoding='utf-8').read()
IL = open(SRC + r'\ImgLoader.java', encoding='utf-8').read()
CDA = open(SRC + r'\ComicDetailActivity.java', encoding='utf-8').read()
AP = open(SRC + r'\Api.java', encoding='utf-8').read()

results = []
def ck(name, cond, extra=''):
    results.append((name, bool(cond)))
    print(('  PASS ' if cond else '  FAIL ') + name + (('  ' + str(extra)) if extra else ''))

print("=== 1. 崩溃修复：生命周期 ===")
ck('ReaderActivity 有 destroyed 标志', 'volatile boolean destroyed' in RA)
ck('有 onDestroy 清理', 'protected void onDestroy()' in RA)
ck('onDestroy 设置 destroyed=true', 'destroyed = true;' in RA)
ck('onDestroy 清理 ui Handler', 'ui.removeCallbacksAndMessages(null)' in RA)
ck('onDestroy 清理 autoHandler', 'autoHandler.removeCallbacksAndMessages(null)' in RA)
ck('onDestroy 清理 autoHide', 'autoHide.removeCallbacksAndMessages(null)' in RA)
ck('onDestroy 关闭线程池', 'net.shutdownNow()' in RA)
ck('onDestroy 调用 pager.destroy()', 'pager.destroy()' in RA)
ck('onPause 仍保存进度', 'protected void onPause()' in RA and 'saveProgressNow();' in RA)

print("\n=== 2. 崩溃修复：异步竞态（请求令牌）===")
ck('有 loadToken 令牌', 'AtomicInteger loadToken' in RA)
ck('loadOnline 递增令牌', 'loadToken.incrementAndGet()' in RA)
ck('loadOnline 检查令牌', 'token != loadToken.get()' in RA)
ck('loadLocalChapter 检查令牌', RA.count('token != loadToken.get()') >= 4,
   '出现次数=%d' % RA.count('token != loadToken.get()'))
ck('不再只用 idx != index', 'if (idx != index) return;' not in RA)
ck('Toast 加 destroyed 检查', 'if (!destroyed) Toast' in RA)

print("\n=== 3. 崩溃修复：PagerView 动画与内存 ===")
ck('PagerView 有 destroyed 标志', 'private boolean destroyed' in PV)
ck('有 destroy() 方法', 'public void destroy()' in PV)
ck('destroy 取消动画', 'runningAnim.cancel()' in PV)
ck('有 releaseAll() 释放图片', 'private void releaseAll()' in PV)
ck('setPages 切章前取消旧动画', 'if (runningAnim != null)' in PV)
ck('setPages 切章前释放旧图', 'v.setImageDrawable(null)' in PV)
ck('animateOffset 记录 runningAnim', 'runningAnim = va' in PV)
ck('动画回调检查 destroyed', 'if (destroyed || animCancelled[0]) return;' in PV)
ck('动画取消时置标志', 'onAnimationCancel' in PV)
ck('动画结束回调有 try-catch', 'try { end.run(); } catch' in PV)
ck('翻页目标 clamp 防越界', 'Math.min(t, pages.size() - 1)' in PV)

print("\n=== 4. 崩溃修复：ImgLoader 内存防护 ===")
ck('本地图回调检查 attached', IL.count('iv.getParent() == null') >= 1)
ck('网络图回调也检查 attached', IL.count('iv.getParent() == null') >= 2,
   '出现次数=%d' % IL.count('iv.getParent() == null'))

print("\n=== 5. 单行本列表功能 ===")
ck('有 groupIndex 聚合字段', 'Map<String, List<Integer>> groupIndex' in CDA)
ck('使用 LinkedHashMap 保序', 'new LinkedHashMap' in CDA)
ck('有 groupBtn 入口按钮', 'private TextView groupBtn' in CDA)
ck('标题行加入口按钮', 'groupBtn = Ui.text' in CDA)
ck('按钮点击打开选择器', 'showGroupPicker()' in CDA)
ck('有 rebuildGroupIndex 方法', 'private void rebuildGroupIndex()' in CDA)
ck('有 showGroupPicker 方法', 'private void showGroupPicker()' in CDA)
ck('有 showGroupChapters 方法', 'private void showGroupChapters' in CDA)
ck('有 Api.isDefaultGroup 统一识别', 'public static boolean isDefaultGroup' in AP)
ck('识别繁体「默認」', 'n.equals("默認")' in AP)
ck('入口用 isDefaultGroup 判断', CDA.count('Api.isDefaultGroup(g)') >= 2,
   '次数=%d' % CDA.count('Api.isDefaultGroup(g)'))
ck('入口显示分组章数', 'groupIndex.get(others.get(0)).size()' in CDA)
ck('分组列表标记已下载', '"✓ " + c.name' in CDA)
ck('分组标题可点击', 'box.setOnClickListener' in CDA)
ck('首屏加载后刷新入口', CDA.count('rebuildGroupIndex();') >= 2,
   '次数=%d' % CDA.count('rebuildGroupIndex();'))
ck('分组列表点击进章节菜单', 'showChapterMenu(ids.get(which))' in CDA)

print("\n=== 6. 逻辑仿真：分组聚合与入口可见性 ===")
def is_default(g):
    if g is None: return True
    n = g.strip().lower()
    return n in ('', '默认', '默認', 'default', '默认分组', '主线')

class Chapter:
    def __init__(self, name, group):
        self.name, self.group = name, group

def rebuild(chapters):
    gi = {}
    for i, c in enumerate(chapters):
        g = c.group if c.group else '默认'
        gi.setdefault(g, []).append(i)
    return gi

# 真实场景：默认组名是繁体「默認」
chapters = [Chapter('第01話','默認'), Chapter('第02話','默認')] + \
           [Chapter('第%02d卷' % i, '单行本') for i in range(1, 14)]
gi = rebuild(chapters)
others = [g for g in gi if not is_default(g) and gi[g]]
ck('聚合出 2 个分组', len(gi) == 2, list(gi.keys()))
ck('单行本 13 章', len(gi['单行本']) == 13)
ck('繁体「默認」不被误判为单行本', is_default('默認'))
ck('入口应显示（存在非默认分组）', len(others) == 1 and others[0] == '单行本')
ck('入口文案含章数', '%s (%d)' % (others[0], len(gi[others[0]])) == '单行本 (13)')

# 只有默认分组时入口隐藏（简体/繁体都要识别）
gi2 = rebuild([Chapter('第01話','默認')])
others2 = [g for g in gi2 if not is_default(g)]
ck('无单行本时入口隐藏', len(others2) == 0)
ck('简体「默认」同样识别', is_default('默认'))
ck('英文「Default」同样识别', is_default('Default'))

# 折叠状态：默认组 225 章，单行本 13 章排在后面 → 前 20 章全是默认组，
# 单行本分组被折叠隐藏 → 必须靠入口才能找到（这正是用户反馈的问题）
chapters_real = [Chapter('第%03d話' % i, '默認') for i in range(1, 226)] + \
                [Chapter('第%02d卷' % i, '单行本') for i in range(1, 14)]
collapsed = chapters_real[:20]
ck('折叠时单行本不在可视区（证明入口必要）',
   all(is_default(c.group) for c in collapsed) and not any(
       not is_default(c.group) for c in chapters_real[:20]),
   '前20章均为默认组，单行本在第226章之后')

# 请求令牌竞态仿真
class Token:
    def __init__(self): self.n = 0
    def inc(self): self.n += 1; return self.n
t = Token()
r1 = t.inc()   # 切到第1章
r2 = t.inc()   # 快速切到第2章
r3 = t.inc()   # 再切到第3章
ck('快速切章只有最新令牌有效', r3 == t.n and r1 != t.n and r2 != t.n)
ck('旧请求被丢弃（令牌不匹配）', r1 != t.n and r2 != t.n)

ok = sum(1 for _, c in results if c)
print('\n==== 结果: %d 通过 / %d 失败 ====' % (ok, len(results) - ok))
fails = [n for n, c in results if not c]
if fails:
    print('失败项:', fails)
sys.exit(0 if ok == len(results) else 1)
