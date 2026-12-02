"""Venera 风格请求头与请求工具（无副作用）。"""
import base64, hashlib, hmac, json, random, string, subprocess, time
from datetime import datetime

CURL = r"C:\Windows\System32\curl.exe"
SECRET_B64 = "M2FmMDg1OTAzMTEwMzJlZmUwNjYwNTUwYTA1NjNhNTM="
UMSTRING = "b4c89ca4104ea9a97750314d791520ac"


def gen_deviceinfo():
    return f"{random.randint(1000000, 9999999)}V-{random.randint(1000, 9999)}"


def gen_device():
    A = lambda: chr(65 + random.randint(0, 25))
    D = lambda: chr(48 + random.randint(0, 9))
    return f"{A()}{A()}{D()}.{D()*6}.{D()*3}"


def gen_pseudoid():
    chars = string.ascii_letters + string.digits
    return "".join(random.choice(chars) for _ in range(16))


def headers(region="0"):
    ts = str(int(time.time()))
    sig = base64.b64encode(
        hmac.new(base64.b64decode(SECRET_B64), ts.encode(), hashlib.sha256).digest()
    ).decode()
    now = datetime.now()
    return [
        "-H", "User-Agent: COPY/3.0.6",
        "-H", "source: copyApp",
        "-H", f"deviceinfo: {gen_deviceinfo()}",
        "-H", f"dt: {now.year}.{now.month:02d}.{now.day:02d}",
        "-H", "platform: 3",
        "-H", "referer: com.copymanga.app-3.0.6",
        "-H", "version: 3.0.6",
        "-H", f"device: {gen_device()}",
        "-H", f"pseudoid: {gen_pseudoid()}",
        "-H", "Accept: application/json",
        "-H", f"region: {region}",
        "-H", "authorization: Token",
        "-H", f"umstring: {UMSTRING}",
        "-H", f"x-auth-timestamp: {ts}",
        "-H", f"x-auth-signature: {sig}",
    ]


def get_json(url, region="0", timeout=15):
    cmd = [CURL, "-s", "--compressed", "--max-time", str(timeout),
           "-w", "\n%{http_code}"] + headers(region) + [url]
    try:
        p = subprocess.run(cmd, capture_output=True, text=True,
                           encoding="utf-8", errors="replace", timeout=timeout + 5)
    except subprocess.TimeoutExpired:
        return None, "TIMEOUT"
    out = (p.stdout or "").strip()
    body, _, code = out.rpartition("\n")
    try:
        return (json.loads(body) if body.startswith("{") else None), code
    except Exception:
        return None, code


def head(url, timeout=15):
    r = subprocess.run(
        [CURL, "-s", "-o", "/dev/null", "--max-time", str(timeout),
         "-w", "%{http_code} %{size_download}B %{content_type}",
         "-H", "User-Agent: COPY/3.0.6", "-H", "Referer: com.copymanga.app-3.0.6", url],
        capture_output=True, text=True, timeout=timeout + 5)
    return r.stdout.strip()
