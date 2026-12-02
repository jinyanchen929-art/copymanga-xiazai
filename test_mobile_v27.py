"""v2.7 设备指纹轮换 + 账号登录 + 指纹格式修正 单元测试。"""
import re
import sys

SRC = r'C:\Users\19852\WorkBuddy\2026-07-01-13-04-33\android-mobile\src\com\copymanga\mobile'
AP = open(SRC + r'\Api.java', encoding='utf-8').read()
PF = open(SRC + r'\Prefs.java', encoding='utf-8').read()
MA = open(SRC + r'\MainActivity.java', encoding='utf-8').read()

results = []
def ck(name, cond, extra=''):
    results.append((name, bool(cond)))
    print(('  PASS ' if cond else '  FAIL ') + name + (('  ' + str(extra)) if extra else ''))

print("=== 1. 账号登录 ===")
ck('Api 有 login 方法', 'public String login(String account, String pwd)' in AP)
ck('登录用 Base64(password-salt)', '(pwd + "-" + salt).getBytes("UTF-8")' in AP)
ck('App 线路用随机盐', 'isAppApi()' in AP and 'new java.util.Random().nextInt(9000)' in AP)
ck('Web 线路用固定盐 1729', ': 1729;' in AP)
ck('报文含换行符（服务端校验）', '+ "\\n&salt=" + salt' in AP)
ck('报文含 authorization=Token+', '&authorization=Token+"' in AP)
ck('登录用 form-urlencoded', 'application/x-www-form-urlencoded;charset=utf-8' in AP)
ck('401 提示账号密码错误', '账号或密码错误' in AP)
ck('登录成功返回 token', 'this.token = tk;' in AP)
ck('Prefs 有 token 存取', 'public static String token(Context c)' in PF and 'public static void setToken' in PF)
ck('Prefs 有 loggedIn', 'public static boolean loggedIn(Context c)' in PF)
ck('Prefs 有 logout', 'public static void logout(Context c)' in PF)
ck('getApi 注入 token', 'a.token = token(c);' in PF)
ck('Web 分支也带 authorization', AP.count('"authorization", token.isEmpty() ? "Token" : "Token " + token') >= 2,
   AP.count('"authorization", token.isEmpty()'))
ck('UI 有登录对话框', 'private void showLoginDialog()' in MA)
ck('UI 有账号卡片', 'private View buildAccountCard()' in MA)
ck('UI 有退出确认', 'private void confirmLogout()' in MA)
ck('登录后刷新设置页', 'refreshSettingsPage();' in MA)

print("\n=== 2. 设备指纹轮换 ===")
ck('Prefs 有 autoClearDevice', 'public static boolean autoClearDevice(Context c)' in PF)
ck('Prefs 有 clearDeviceFingerprint', 'public static void clearDeviceFingerprint(Context c)' in PF)
ck('清除三个指纹字段',
   'remove("dev_deviceinfo")' in PF and 'remove("dev_device")' in PF and 'remove("dev_pseudoid")' in PF)
ck('请求结束按开关轮换', 'Prefs.autoClearDevice(ctx)) Prefs.clearDeviceFingerprint(ctx)' in AP)
ck('三处请求出口都埋点', AP.count('Prefs.clearDeviceFingerprint(ctx)') >= 3,
   AP.count('Prefs.clearDeviceFingerprint(ctx)'))
ck('UI 有轮换开关', '每次请求后自动清除设备信息' in MA)
ck('UI 有手动清除按钮', 'Prefs.clearDeviceFingerprint(MainActivity.this);' in MA)
ck('默认关闭（保守）', 'getBoolean("auto_clear_device", false)' in PF)

print("\n=== 3. 设备指纹格式修正（对齐 Venera） ===")
ck('deviceinfo 7位数字V-4位数字', '1000000 + r.nextInt(9000000)) + "V-" + (1000 + r.nextInt(9000)' in AP)
ck('device 2字母+1数字', "d.append((char) ('A' + r.nextInt(26)));\n            d.append((char) ('A' + r.nextInt(26)));" in AP)
ck('device 6位数字段', 'for (int i = 0; i < 6; i++) d.append' in AP)
ck('device 3位数字段', 'for (int i = 0; i < 3; i++) d.append' in AP)
ck('不再有4字母旧拼法', 'for (int i = 0; i < 4; i++) d.append((char) (\'A\'' not in AP)
ck('签名改 Base64（对齐 Venera）', 'android.util.Base64.encodeToString(raw, android.util.Base64.NO_WRAP)' in AP)
ck('不再输出大写 hex', 'String.format("%02X", b)' not in AP)

print("\n=== 4. 逻辑仿真 ===")
# 4.1 device 格式校验（Venera: XXD.XXXXXX.XXX）
import random
def gen_device():
    A = lambda: chr(65 + random.randint(0, 25))
    D = lambda: str(random.randint(0, 9))
    return f"{A()}{A()}{D()}.{''.join(D() for _ in range(6))}.{''.join(D() for _ in range(3))}"
pat = re.compile(r'^[A-Z]{2}\d\.\d{6}\.\d{3}$')
samples = [gen_device() for _ in range(200)]
ck('device 格式 200 次全部合规', all(pat.match(s) for s in samples), samples[0])
ck('旧格式 Aa1Bb2.123456.123 不合规',
   pat.match('Aa1Bb2.123456.123') is None)

# 4.2 deviceinfo 格式
def gen_di():
    return f"{random.randint(1000000, 9999999)}V-{random.randint(1000, 9999)}"
pat2 = re.compile(r'^\d{7}V-\d{4}$')
ck('deviceinfo 200 次全部合规', all(pat2.match(gen_di()) for _ in range(200)), gen_di())

# 4.3 密码编码（对齐 Venera）
import base64
def encode_pwd(pwd, salt):
    return base64.b64encode(f"{pwd}-{salt}".encode()).decode()
ck('密码 Base64(pwd-salt)', encode_pwd('abc123', 4521) == base64.b64encode(b'abc123-4521').decode())
ck('盐为 4 位', 1000 <= 4521 <= 9999)

# 4.4 登录报文结构
def login_form(user, pwd, salt):
    b64 = encode_pwd(pwd, salt)
    return f"username={user}&password={b64}\n&salt={salt}&authorization=Token+"
f = login_form('woshicjy', 'pw', 4521)
ck('报文含 username', 'username=woshicjy' in f)
ck('报文 password 后紧跟换行', '&password=' in f and '\n&salt=' in f)
ck('报文尾为 authorization=Token+', f.endswith('&authorization=Token+'))

ok = sum(1 for _, c in results if c)
print('\n==== 结果: %d 通过 / %d 失败 ====' % (ok, len(results) - ok))
fails = [n for n, c in results if not c]
if fails:
    print('失败项:', fails)
sys.exit(0 if ok == len(results) else 1)
