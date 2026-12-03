"""实测：服务端是否校验 build-signature（自证身份，用我方证书）。"""
import sys, json, subprocess, time
sys.path.insert(0, '.')
from vcommon import CURL, headers, gen_deviceinfo, gen_device, gen_pseudoid

OUR_SHA1 = '612EC86989159D2CDE349B6890CFE523EAACDFC7'   # 我方 APK 签名证书
OFFICIAL_SHA1 = '73493C45AA85DB4CF634FE94CCE01242F9FF452F'

HOSTS = ['api.manga2026.xyz', 'api.2024manga.com', 'api.copy202601.com']
PATH = '/api/v3/comics?limit=5&offset=0&ordering=-datetime_updated&theme=&top='


def req(host, extra=None, tag=''):
    cmd = [CURL, '-s', '--compressed', '--max-time', '10', '-w', '\n%{http_code}']
    cmd += headers()
    if extra:
        for k, v in extra.items():
            cmd += ['-H', f'{k}: {v}']
    cmd += [f'https://{host}{PATH}']
    try:
        p = subprocess.run(cmd, capture_output=True, text=True,
                           encoding='utf-8', errors='replace', timeout=14)
    except subprocess.TimeoutExpired:
        return 'TIMEOUT', None
    out = (p.stdout or '').strip()
    body, _, code = out.rpartition('\n')
    n = None
    msg = ''
    if body.startswith('{'):
        try:
            j = json.loads(body)
            r = j.get('results')
            if isinstance(r, dict) and isinstance(r.get('list'), list):
                n = len(r['list'])
            msg = str(j.get('message', ''))[:34]
        except Exception:
            pass
    return code, (n, msg)


print('=' * 78)
print('实验：build-signature 头对服务端判定的影响（章节/列表接口）')
print('=' * 78)
for host in HOSTS:
    print(f'\n--- {host} ---')
    a = req(host)
    time.sleep(0.6)
    b = req(host, {'build-signature': OUR_SHA1})
    time.sleep(0.6)
    c = req(host, {'buildSignature': OUR_SHA1})
    time.sleep(0.6)
    d = req(host, {'build-signature': OFFICIAL_SHA1})
    print(f'  无 build-signature      : http={a[0]} 数据={a[1]}')
    print(f'  build-signature=我方    : http={b[0]} 数据={b[1]}')
    print(f'  buildSignature=我方     : http={c[0]} 数据={c[1]}')
    print(f'  build-signature=官方    : http={d[0]} 数据={d[1]}')
