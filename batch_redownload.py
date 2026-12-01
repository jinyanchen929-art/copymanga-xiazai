#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""批量重新下载本地漫画，修正图片顺序（v161+ 的正确页序逻辑）。

按 Z:\\copy\\新建文件夹 下已有的漫画目录与章节目录，从 API 重新拉取每个章节的
图片列表，按"文件名完整数字升序"（网页端真实顺序）重新下载到临时目录，
全部成功后才替换原章节目录（失败不动原文件）。

特性：
- 断点续传：已成功的章节记录在 _redownload_progress.json，重跑自动跳过。
- 安全：先下到 <章节>/.redownload_tmp，全部张数校验通过才替换。
- 限流保护：API 210 时指数退避；可 --delay 控制每章间隔。

用法：
  python batch_redownload.py --all                    # 全部 29 部
  python batch_redownload.py --comic 腦洞學生會        # 单部
  python batch_redownload.py --all --workers 8        # 并发
"""
import os
import re
import sys
import json
import time
import shutil
import argparse
import threading
from concurrent.futures import ThreadPoolExecutor, as_completed

import requests
from PIL import Image

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import copymanga_app as m

TARGET = r"Z:\copy\新建文件夹"
CACHE = os.path.join(TARGET, "_local_comics_cache.json")
PROGRESS = os.path.join(TARGET, "_redownload_progress.json")
LOG = os.path.join(TARGET, "_redownload.log")

HEADERS = {"platform": "1", "version": "2025.08.15", "region": "1",
           "User-Agent": "COPY/3.0.6", "Accept": "application/json"}
IMG_HEADERS = {"User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64)",
               "Referer": "https://www.copy4000.com/"}

_lock = threading.Lock()
_stats = {"ok": 0, "fail": 0, "skip": 0, "imgs": 0}


def log(msg):
    line = f"[{time.strftime('%H:%M:%S')}] {msg}"
    print(line, flush=True)
    with _lock:
        with open(LOG, "a", encoding="utf-8") as f:
            f.write(line + "\n")


def api_get(path, params=None, retries=6):
    for attempt in range(retries):
        try:
            r = requests.get(m.DEFAULT_API_BASE + path, params=params,
                             headers=HEADERS, timeout=25)
            j = r.json()
            if j.get("code") == 200:
                return j.get("results") or {}
            if j.get("code") == 210:
                wait = min(2 ** attempt * 5, 120)
                log(f"  API 210 限流，等待 {wait}s 重试 ({attempt+1}/{retries})")
                time.sleep(wait)
                continue
        except Exception as e:
            log(f"  API 异常 {str(e)[:60]}，重试 ({attempt+1}/{retries})")
            time.sleep(min(2 ** attempt * 2, 30))
    return None


def load_cache():
    d = json.load(open(CACHE, encoding="utf-8"))
    return {c.get("name", ""): c for c in d.get("comics", [])}


def load_progress():
    if os.path.exists(PROGRESS):
        return set(json.load(open(PROGRESS, encoding="utf-8")).get("done", []))
    return set()


def save_progress(done):
    tmp = PROGRESS + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump({"done": sorted(done)}, f, ensure_ascii=False, indent=1)
    os.replace(tmp, PROGRESS)


def get_chapter_map(pw):
    """返回 {章节名: uuid}，覆盖所有分组。"""
    res = api_get(f"/comic/{pw}/group/default/chapters",
                  {"limit": 500, "offset": 0, "in_mainland": "true"})
    if res is None:
        return {}
    out = {}
    groups = res.get("groups") or {}
    if groups:
        for gp in groups:
            r = api_get(f"/comic/{pw}/group/{gp}/chapters",
                        {"limit": 500, "offset": 0, "in_mainland": "true"})
            if not r:
                continue
            for c in r.get("list", []):
                if c.get("name"):
                    out[c["name"]] = c.get("uuid", "")
    else:
        for c in res.get("list", []):
            if c.get("name"):
                out[c["name"]] = c.get("uuid", "")
    # 再拉一次不带分组的扁平列表补齐（含单行本/番外）
    r = api_get(f"/comic/{pw}/group/default/chapters",
                {"limit": 500, "offset": 0, "in_mainland": "true"})
    if r:
        for c in r.get("list", []):
            if c.get("name"):
                out.setdefault(c["name"], c.get("uuid", ""))
    return out


def norm(s):
    return re.sub(r"[\s　]", "", s).replace("(", "（").replace(")", "）")


def match_chapter(local_name, chmap):
    """本地章节名 -> (远程名, uuid)"""
    n = norm(local_name)
    if local_name in chmap:
        return local_name, chmap[local_name]
    for k, v in chmap.items():
        if norm(k) == n:
            return k, v
    # 宽松匹配：本地名是远程名前缀或反之
    for k, v in chmap.items():
        kn = norm(k)
        if kn.startswith(n) or n.startswith(kn):
            return k, v
    return None, None


def get_ordered_urls(pw, uuid, retries=6):
    """按网页端真实顺序返回图片 URL 列表"""
    for attempt in range(retries):
        res = api_get(f"/comic/{pw}/chapter2/{uuid}",
                      {"in_mainland": "true"}, retries=1)
        if res is None:
            # chapter2 可能 210，退避
            time.sleep(min(2 ** attempt * 5, 120))
            continue
        ch = res.get("chapter") or res
        cont = ch.get("contents") or []
        if cont:
            ordered = m._order_chapter_contents(cont)
            return [x.get("url", "") for x in ordered if x.get("url")]
        return []
    return None


def is_valid_image(path):
    try:
        with Image.open(path) as im:
            im.verify()
        return os.path.getsize(path) > 1000
    except Exception:
        return False


def redownload_chapter(comic, pw, local_dir, remote_name, uuid, urls, workers):
    """下载单个章节到临时目录并替换，返回 (ok, 张数)"""
    tmp = os.path.join(local_dir, ".redownload_tmp")
    shutil.rmtree(tmp, ignore_errors=True)
    os.makedirs(tmp, exist_ok=True)

    def dl(item):
        i, url = item
        dst = os.path.join(tmp, f"{i:04d}.webp")
        for a in range(3):
            try:
                r = requests.get(url, headers=IMG_HEADERS, timeout=60)
                if r.status_code == 200 and len(r.content) > 1000:
                    with open(dst, "wb") as f:
                        f.write(r.content)
                    if is_valid_image(dst):
                        return i, True
            except Exception:
                pass
            time.sleep(1 + a)
        return i, False

    results = []
    with ThreadPoolExecutor(max_workers=workers) as ex:
        futs = {ex.submit(dl, it): it[0] for it in enumerate(urls)}
        for fu in as_completed(futs):
            results.append(fu.result())
    failed = [i for i, ok in results if not ok]
    if failed:
        log(f"    ! {comic}/{os.path.basename(local_dir)} 失败 {len(failed)} 张，保留原文件")
        shutil.rmtree(tmp, ignore_errors=True)
        return False, 0

    # 校验张数：本地旧图数量应与新下载一致（允许 +/-1 差异）
    old_imgs = [f for f in os.listdir(local_dir)
                if f.lower().endswith((".webp", ".jpg", ".jpeg", ".png"))]
    if abs(len(old_imgs) - len(urls)) > 1:
        log(f"    ! {comic}/{os.path.basename(local_dir)} 张数不符 本地{len(old_imgs)} vs 远程{len(urls)}，保留原文件")
        shutil.rmtree(tmp, ignore_errors=True)
        return False, 0

    # 替换：删除旧图，移入新图
    for f in old_imgs:
        try:
            os.remove(os.path.join(local_dir, f))
        except Exception:
            pass
    for f in sorted(os.listdir(tmp)):
        shutil.move(os.path.join(tmp, f), os.path.join(local_dir, f))
    shutil.rmtree(tmp, ignore_errors=True)
    return True, len(urls)


def process_comic(comic, info, done, args):
    pw = info.get("path_word", "")
    comic_dir = os.path.join(TARGET, comic)
    if not pw or not os.path.isdir(comic_dir):
        log(f"! 跳过 {comic}: 无 path_word 或目录不存在")
        return
    log(f"== 处理 {comic} (pw={pw}) ==")
    chmap = get_chapter_map(pw)
    log(f"  远程章节 {len(chmap)} 个")
    if not chmap:
        return

    chapters = sorted(d for d in os.listdir(comic_dir)
                      if os.path.isdir(os.path.join(comic_dir, d))
                      and not d.startswith(".") and d != "_covers")
    for ch in chapters:
        key = f"{comic}/{ch}"
        if key in done:
            with _lock:
                _stats["skip"] += 1
            continue
        local_dir = os.path.join(comic_dir, ch)
        remote_name, uuid = match_chapter(ch, chmap)
        if not uuid:
            log(f"  ! 未匹配远程章节: {ch}")
            continue
        urls = get_ordered_urls(pw, uuid)
        if urls is None:
            log(f"  ! 获取图片列表失败: {ch}")
            continue
        if not urls:
            log(f"  - 远程无图片: {ch}")
            continue
        ok, n = redownload_chapter(comic, pw, local_dir, remote_name, uuid, urls, args.workers)
        if ok:
            with _lock:
                _stats["ok"] += 1
                _stats["imgs"] += n
            done.add(key)
            save_progress(done)
            log(f"  ✅ {ch}: {n} 张已重排")
        else:
            with _lock:
                _stats["fail"] += 1
        time.sleep(args.delay)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--all", action="store_true", help="处理全部漫画")
    ap.add_argument("--comic", default="", help="只处理指定漫画")
    ap.add_argument("--workers", type=int, default=6, help="图片并发下载数")
    ap.add_argument("--delay", type=float, default=0.3, help="每章间隔秒")
    args = ap.parse_args()

    cache = load_cache()
    done = load_progress()
    comics = [args.comic] if args.comic else (list(cache.keys()) if args.all else [])
    if not comics:
        print(__doc__)
        return 1

    log(f"开始批量重下：{len(comics)} 部，已完成章节 {len(done)}")
    t0 = time.time()
    for comic in comics:
        if comic not in cache:
            log(f"! 缓存中无此漫画: {comic}")
            continue
        try:
            process_comic(comic, cache[comic], done, args)
        except Exception as e:
            log(f"!! {comic} 处理异常: {str(e)[:120]}")

    log(f"完成：成功 {_stats['ok']} 章 / {_stats['imgs']} 张，失败 {_stats['fail']}，跳过 {_stats['skip']}，耗时 {int(time.time()-t0)}s")
    return 0


if __name__ == "__main__":
    sys.exit(main())
