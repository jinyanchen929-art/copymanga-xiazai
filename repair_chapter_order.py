#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""修复已下载章节的图片顺序（v160 附带工具）。

用法：
    python repair_chapter_order.py "Z:/copy/新建文件夹/經理女孩悠悠日常/第79话"
    python repair_chapter_order.py <章节目录> [--comic-name 漫画名] [--path-word pw]

流程：
  1. 通过漫画名搜索 path_word（可用 --path-word 直接指定）
  2. 拉取章节列表，按目录名匹配章节 → 得到 uuid
  3. 拉取章节图片，用 _order_chapter_contents 得到真实页序
  4. 全部下载到临时目录，全部成功后再替换原图（失败则不动原文件）
"""
import os
import re
import sys
import shutil
import argparse

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import copymanga_app as m

HEADERS = {"platform": "1", "version": "2025.08.15", "region": "1",
           "User-Agent": "COPY/3.0.6", "Accept": "application/json"}


def api_get(path, params=None, timeout=20):
    import requests
    return requests.get(m.DEFAULT_API_BASE + path, params=params,
                        headers=HEADERS, timeout=timeout).json()


def find_comic(name):
    j = api_get("/search/comic", {"q": name, "limit": 10})
    items = (j.get("results") or {}).get("list", [])
    for it in items:
        if it.get("name") == name:
            return it
    return items[0] if items else None


def find_chapter(path_word, chapter_name):
    j = api_get(f"/comic/{path_word}/group/default/chapters",
                {"limit": 500, "offset": 0, "in_mainland": "true"})
    data = j.get("results") or {}
    groups = data.get("groups") or {}
    lists = []
    if groups:
        for gp in groups:
            r = api_get(f"/comic/{path_word}/group/{gp}/chapters",
                        {"limit": 500, "offset": 0, "in_mainland": "true"})
            lists.extend((r.get("results") or {}).get("list", []))
    else:
        lists = data.get("list", [])
    for c in lists:
        if c.get("name") == chapter_name:
            return c
    return None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("chapter_dir")
    ap.add_argument("--comic-name", default="")
    ap.add_argument("--path-word", default="")
    args = ap.parse_args()

    chapter_dir = args.chapter_dir.rstrip("/\\")
    comic_name = args.comic_name or os.path.basename(os.path.dirname(chapter_dir))
    chapter_name = os.path.basename(chapter_dir)
    print(f"漫画: {comic_name} / 章节: {chapter_name}")

    pw = args.path_word
    if not pw:
        info = find_comic(comic_name)
        if not info:
            print("!! 搜索不到漫画"); return 1
        pw = info.get("path_word", "")
        print(f"path_word = {pw}")
    if not pw:
        print("!! 缺少 path_word"); return 1

    ch = find_chapter(pw, chapter_name)
    if not ch:
        print("!! 找不到该章节（名称需与线上一致）"); return 1
    uuid = ch.get("uuid", "")
    print(f"uuid = {uuid}, 线上页数 = {ch.get('size')}")

    j = api_get(f"/comic/{pw}/chapter2/{uuid}", {"in_mainland": "true"})
    body = j.get("results") or {}
    content = body.get("chapter") or body
    raw = content.get("contents") or []
    ordered = m._order_chapter_contents(raw)
    print(f"图片数 = {len(ordered)}（原始顺序尾号: "
          f"{[re.sub(r'\\D','',os.path.basename(u.get('url','')))[-3:] for u in raw]})")
    print(f"重排后尾号: "
          f"{[re.sub(r'\\D','',os.path.basename(u.get('url','')))[-3:] for u in ordered]}")

    tmp = os.path.join(chapter_dir, "_fixed_tmp")
    shutil.rmtree(tmp, ignore_errors=True)
    os.makedirs(tmp, exist_ok=True)

    ok = 0
    for i, it in enumerate(ordered):
        url = it.get("url", "")
        if not url:
            continue
        ext = ".webp" if ".webp" in url else ".jpg"
        dst = os.path.join(tmp, f"{i:04d}{ext}")
        if m._curl_download(url, dst, timeout=90):
            ok += 1
        else:
            print(f"  !! 下载失败 {i}")

    if ok != len([x for x in ordered if x.get("url")]):
        print(f"!! 仅成功 {ok} 张，保留原文件不改动，临时目录: {tmp}")
        return 1

    # 全部成功 → 替换原图
    removed = 0
    for f in os.listdir(chapter_dir):
        if os.path.isfile(os.path.join(chapter_dir, f)) and \
                f.lower().endswith((".webp", ".jpg", ".jpeg", ".png")):
            os.remove(os.path.join(chapter_dir, f))
            removed += 1
    for f in os.listdir(tmp):
        shutil.move(os.path.join(tmp, f), os.path.join(chapter_dir, f))
    shutil.rmtree(tmp, ignore_errors=True)
    print(f"✅ 完成：删除旧图 {removed} 张，写入 {ok} 张（已按页序命名 0000…）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
