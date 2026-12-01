#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""核对本地章节图片顺序是否与网页端一致。

原理：网页端把章节图片列表用 AES-CBC 加密后放在 contentKey 变量里。
  - key  = cct 变量（如 '0p0zzpvv.nmn.oop'，16 字节）
  - iv   = contentKey 前 16 字符
  - 密文 = contentKey 剩余部分，hex 编码
解密后得到网页端真实的图片顺序（含 URL），再与本地文件按序做像素比对。

用法：
  python verify_web_order.py "https://www.copy4000.com/comic/<pw>/chapter/<uuid>" "<本地章节目录>"
"""
import os
import re
import sys
import json
import subprocess

import requests
from PIL import Image, ImageChops, ImageStat

UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/130.0 Safari/537.36"
NODE = r"C:\Users\延小口关\.workbuddy\binaries\node\versions\22.22.2\node.exe"


def fetch_web_order(url):
    html = requests.get(url, headers={"User-Agent": UA}, timeout=25).text
    cct = re.search(r"var cct\s*=\s*['\"]([^'\"]+)['\"]", html)
    ck = re.search(r"var contentKey\s*=\s*['\"]([^'\"]*)['\"]", html)
    if not cct or not ck or not ck.group(1):
        raise RuntimeError("页面未返回 contentKey（可能被风控，稍后重试）")
    key, raw = cct.group(1), ck.group(1)
    iv, cipher = raw[:16], raw[16:]

    # 用 Node 解密（AES-128-CBC, hex 密文）
    js = f"""
const crypto=require('crypto');
const key=Buffer.from({json.dumps(key)},'utf8');
const iv=Buffer.from({json.dumps(iv)},'utf8');
const enc=Buffer.from({json.dumps(cipher)},'hex');
const dec=crypto.createDecipheriv('aes-128-cbc',key,iv);
process.stdout.write(Buffer.concat([dec.update(enc),dec.final()]).toString('utf8'));
"""
    p = subprocess.run([NODE, "-e", js], capture_output=True, text=True)
    if p.returncode != 0:
        raise RuntimeError("解密失败: " + p.stderr[:200])
    return json.loads(p.stdout)


def fp(path):
    return Image.open(path).convert("RGB").resize((24, 24))


def dist(a, b):
    return sum(ImageStat.Stat(ImageChops.difference(a, b)).mean) / 3


def main():
    if len(sys.argv) < 3:
        print(__doc__)
        return 1
    url, local_dir = sys.argv[1], sys.argv[2].rstrip("/\\")

    web = fetch_web_order(url)
    print(f"网页端图片数: {len(web)}")
    files = sorted(f for f in os.listdir(local_dir)
                   if f.lower().endswith((".webp", ".jpg", ".jpeg", ".png")))
    print(f"本地图片数:   {len(files)}")
    if len(web) != len(files):
        print("!! 数量不一致，无法逐张比对")

    W = []
    tmp = os.path.join(os.path.dirname(os.path.abspath(__file__)), "_verify_tmp")
    os.makedirs(tmp, exist_ok=True)
    h = {"User-Agent": UA, "Referer": "https://www.copy4000.com/"}
    for i, it in enumerate(web):
        u = it.get("url", "")
        if not u:
            continue
        dst = os.path.join(tmp, f"{i:04d}.jpg")
        if not os.path.exists(dst):
            r = requests.get(u, headers=h, timeout=30)
            if r.status_code != 200:
                print(f"!! 网页第{i}张下载失败 {r.status_code}")
                return 1
            open(dst, "wb").write(r.content)
        W.append(fp(dst))

    L = [fp(os.path.join(local_dir, f)) for f in files]
    ok = True
    mapping = []
    for i in range(min(len(W), len(L))):
        ds = sorted((dist(W[i], L[j]), j) for j in range(len(L)))
        mapping.append(ds[0][1])
        flag = "" if ds[0][1] == i else "  <-- 顺序不符"
        if ds[0][1] != i:
            ok = False
        print(f"  网页{i:04d} -> 本地{files[ds[0][1]]}  d={ds[0][0]:.1f}{flag}")

    print()
    print("结论:", "✅ 顺序与网页端完全一致" if ok else "❌ 顺序不一致")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
