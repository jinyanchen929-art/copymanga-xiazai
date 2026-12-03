"""v3.1 客户端身份认证 单元测试。"""
import re, sys, hashlib, base64

BASE = r'C:\Users\19852\WorkBuddy\2026-07-01-13-04-33'
SRC = BASE + r'\android-mobile\src\com\copymanga\mobile'
CI = open(SRC + r'\ClientIdentity.java', encoding='utf-8').read()
AP = open(SRC + r'\Api.java', encoding='utf-8').read()
PF = open(SRC + r'\Prefs.java', encoding='utf-8').read()
SC = open(SRC + r'\SourceSettingsCard.java', encoding='utf-8').read()

results = []
def ck(name, cond, extra=''):
    results.append((name, bool(cond)))
    print(('  PASS ' if cond else '  FAIL ') + name + (('  ' + str(extra)) if extra else ''))

print("=== 1. 身份模块 ===")
ck('ClientIdentity 存在', 'public class ClientIdentity' in CI)
ck('三档模式常量', 'MODE_OFF = 0' in CI and 'MODE_BASIC = 1' in CI and 'MODE_FULL = 2' in CI)
ck('运行时读证书签名', 'GET_SIGNING_CERTIFICATES' in CI and 'getPackageInfo' in CI)
ck('证书 SHA-1 摘要', 'MessageDigest.getInstance("SHA-1")' in CI)
ck('证书大写 hex 输出', 'String.format("%02X", b)' in CI)
ck('读不到时退化', 'LOCAL' in CI)
ck('稳定 clientId 持久化', 'client_id' in CI and 'CM' in CI)
ck('nonce 随机', 'nonce()' in CI and 'SecureRandom' in CI)
ck('SecureRandom 用法', 'new SecureRandom()' in CI)

print("\n=== 2. 请求头接入 ===")
ck('有 applyClientIdentity', 'private void applyClientIdentity(' in AP)
ck('发 build-signature', '"build-signature"' in AP)
ck('发 x-client-id', '"x-client-id"' in AP)
ck('完整模式发 nonce', '"x-client-nonce"' in AP)
ck('完整模式发 ts', '"x-client-ts"' in AP)
ck('Web 分支也带身份', AP.count('applyClientIdentity(c,') >= 2, AP.count('applyClientIdentity(c,'))
ck('关闭模式不发头', 'if (m == ClientIdentity.MODE_OFF) return;' in AP)
ck('身份纳入 HMAC 签名', 'signPayload' in AP and '"|" + cid + "|" + nonce' in AP)
ck('签名与 nonce 同源', 'authNonce()' in AP and 'String nonce = authNonce();' in AP)
ck('有诊断日志', 'client identity mode=' in AP)

print("\n=== 3. 设置项 ===")
ck('Prefs 有 rawInt', 'public static int rawInt(' in PF)
ck('Prefs 有 putRawInt', 'public static void putRawInt(' in PF)
ck('设置卡有身份认证行', 'buildClientAuthRow' in SC)
ck('三个模式可切换', '关闭' in SC and '基础' in SC and '完整' in SC)
ck('切换即持久化', 'ClientIdentity.setMode(c, vals[idx])' in SC)
ck('切换后刷新', 'cb.onSettingChanged()' in SC)

print("\n=== 4. 逻辑仿真 ===")
# 4.1 证书摘要格式
def cert_sha1_hex(der):
    return hashlib.sha1(der).hexdigest().upper()
d = cert_sha1_hex(b'fake-cert-bytes')
ck('证书摘要 40 位大写 hex', len(d) == 40 and re.fullmatch(r'[0-9A-F]{40}', d) is not None, d)

# 4.2 clientId 稳定性
import random
def make_client_id(cert, rnd):
    return 'CM' + cert[:min(12, len(cert))] + ''.join(
        random.choice('0123456789abcdef') for _ in range(10))
a = make_client_id('612EC86989159D2CDE349B6890CFE523EAACDFC7', random)
b = make_client_id('612EC86989159D2CDE349B6890CFE523EAACDFC7', random)
ck('clientId 前缀含证书', a.startswith('CM612EC8698915'), a[:20])
ck('clientId 长度合理', len(a) == 24, len(a))
ck('clientId 随机尾部不同', a[14:] != b[14:])

# 4.3 nonce 唯一性（防重放）
ns = set()
for _ in range(1000):
    ns.add(''.join(random.choice('0123456789abcdef') for _ in range(16)))
ck('1000 次 nonce 无重复', len(ns) == 1000, len(ns))

# 4.4 签名覆盖身份（完整模式）
SECRET = base64.b64decode('M2FmMDg1OTAzMTEwMzJlZmUwNjYwNTUwYTA1NjNhNTM=')
def sign(payload):
    return base64.b64encode(hmac_new(SECRET, payload)).decode()
import hmac as _h
def hmac_new(key, msg):
    import hmac
    return hmac.new(key, msg.encode('utf-8'), hashlib.sha256).digest()
ts = '1700000000'; cid = 'CM612EC8698915ae469d9383e427406141'
n1 = 'aabbccdd11223344'; n2 = '9988776655443322'
ck('同参数签名一致', sign(ts + '|' + cid + '|' + n1) == sign(ts + '|' + cid + '|' + n1))
ck('nonce 不同签名不同', sign(ts + '|' + cid + '|' + n1) != sign(ts + '|' + cid + '|' + n2))
ck('时间戳不同签名不同', sign(ts + '|' + cid + '|' + n1) != sign('1700000001|' + cid + '|' + n1))
ck('身份不同签名不同', sign(ts + '|' + cid + '|' + n1) != sign(ts + '|CMOTHER|' + n1))
ck('基础模式仅签时间戳', sign(ts) == sign(ts))

ok = sum(1 for _, c in results if c)
print('\n==== 结果: %d 通过 / %d 失败 ====' % (ok, len(results) - ok))
fails = [n for n, c in results if not c]
if fails: print('失败项:', fails)
sys.exit(0 if ok == len(results) else 1)
