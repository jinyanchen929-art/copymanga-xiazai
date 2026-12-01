#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
拷贝漫画 GUI 工具 v1.0 正式版
参考: lanyeeee/copymanga-downloader, venera-app/copy_manga.js
- Web API (api.copy4000.com 等): platform=1，当前网页端 https://www.copy4000.com/
- App API (manga2026/copy202601/copy2000/2024manga): platform=3, HMAC签名
- v1.0 正式版: 二次元图标 + 搜索合并 + 队列自动下载 + 并发预加载滑动窗口 + 本地库存实时更新
"""

import sys
import tkinter as tk
from tkinter import ttk, messagebox, filedialog
import threading
import json
import os
import time
import base64
import re
import string
import hmac
import hashlib
import random
from io import BytesIO
from pathlib import Path

from concurrent.futures import ThreadPoolExecutor, as_completed

import requests
import subprocess
import urllib.parse
from PIL import Image, ImageTk

# Windows 原生 curl.exe (Schannel TLS) 路径 — 用于绕过 API 的 OpenSSL 指纹检测
# PyInstaller 打包时 curl.exe 会被复制到 exe 同目录，优先使用
def _find_curl():
    """查找 curl.exe：优先 PyInstaller 临时目录，其次 exe 同目录，最后 System32"""
    # PyInstaller --onefile 会把附加文件解压到 sys._MEIPASS
    meipass = getattr(sys, '_MEIPASS', None)
    if meipass:
        bundled = os.path.join(meipass, "curl.exe")
        if os.path.exists(bundled):
            return bundled
    # PyInstaller --onedir 或开发环境：exe 同目录
    exe_dir = os.path.dirname(sys.executable)
    bundled = os.path.join(exe_dir, "curl.exe")
    if os.path.exists(bundled):
        return bundled
    # 最后的回退：System32 中的 Windows 原生 curl.exe (Schannel TLS)
    system_curl = r"C:\Windows\System32\curl.exe"
    if os.path.exists(system_curl):
        return system_curl
    return None

_CURL_EXE = _find_curl()
_HAS_CURL = _CURL_EXE is not None


# ============================================================
# Config
# ============================================================
APP_VERSION = "1.6"
CONFIG_FILE = os.path.join(os.path.expanduser("~"), ".copymanga_gui_config.json")
READING_PROGRESS_FILE = os.path.join(os.path.expanduser("~"), ".copymanga_reading_progress.json")
LOCAL_FAVS_FILE = os.path.join(os.path.expanduser("~"), ".copymanga_local_favs.json")
READING_HISTORY_FILE = os.path.join(os.path.expanduser("~"), ".copymanga_reading_history.json")
_FAV_CHANGED_CB = None


def _load_json_list(path):
    """读取 JSON 数组文件，失败返回空列表"""
    try:
        with open(path, "r", encoding="utf-8") as f:
            data = json.load(f)
        return data if isinstance(data, list) else []
    except Exception:
        return []


def _save_json_list(path, data):
    """原子写入 JSON 数组（先写临时文件再替换）"""
    try:
        tmp = path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False, indent=1)
        os.replace(tmp, path)
    except Exception:
        pass


def _fav_key(comic):
    if not isinstance(comic, dict):
        return ""
    return str(comic.get("path_word") or comic.get("pathWord") or comic.get("name") or "").strip()


def local_favs():
    """本地收藏列表（新→旧）"""
    return _load_json_list(LOCAL_FAVS_FILE)


def is_local_fav(comic):
    k = _fav_key(comic)
    if not k:
        return False
    name = str(comic.get("name", ""))
    for x in local_favs():
        if x.get("path_word") == k or (not x.get("path_word") and x.get("name") == name):
            return True
    return False


def toggle_local_fav(comic):
    """收藏/取消收藏，返回操作后是否已收藏"""
    items = local_favs()
    k = _fav_key(comic)
    name = str(comic.get("name", ""))
    removed = False
    for i, x in enumerate(items):
        if x.get("path_word") == k or (not x.get("path_word") and x.get("name") == name):
            del items[i]
            removed = True
            break
    if not removed:
        cover = ""
        for f in ("cover", "cover_url", "image", "coverUrl"):
            v = comic.get(f)
            if isinstance(v, str) and v.strip():
                cover = v.strip()
                break
        if cover.startswith("//"):
            cover = "https:" + cover
        items.insert(0, {
            "name": name,
            "path_word": str(comic.get("path_word", "") or ""),
            "cover": cover,
            "author": field_list(comic, "author"),
            "added_at": time.strftime("%Y-%m-%d %H:%M:%S"),
        })
    _save_json_list(LOCAL_FAVS_FILE, items[:500])
    global _FAV_CHANGED_CB
    if callable(_FAV_CHANGED_CB):
        try:
            _FAV_CHANGED_CB()
        except Exception:
            pass
    return not removed


def reading_history():
    return _load_json_list(READING_HISTORY_FILE)


def record_reading_history(comic_name, path_word, chapter, page, total, local=False):
    """写入/更新一条阅读记录。
    规则：**每本漫画只保留最新一条**（换章只更新该条，不新增行）——
    与手机端「阅读记录」栏保持一致。"""
    try:
        if not comic_name or not chapter:
            return
        items = reading_history()
        key = str(path_word or comic_name).strip()
        for i, x in enumerate(items):
            if x.get("key") == key:
                del items[i]
                break
        items.insert(0, {
            "key": key,
            "comic": comic_name,
            "path_word": str(path_word or ""),
            "chapter": chapter,
            "page": int(page or 0),
            "total": int(total or 0),
            "local": bool(local),
            "updated_at": time.strftime("%Y-%m-%d %H:%M:%S"),
        })
        _save_json_list(READING_HISTORY_FILE, items[:300])
    except Exception:
        pass




def _load_reading_progress():
    """加载阅读进度: {comic_name: {chapter_uuid: page_idx}}"""
    try:
        if os.path.exists(READING_PROGRESS_FILE):
            with open(READING_PROGRESS_FILE, "r", encoding="utf-8") as f:
                return json.load(f)
    except Exception:
        pass
    return {}

def _save_reading_progress(progress):
    """保存阅读进度"""
    try:
        with open(READING_PROGRESS_FILE, "w", encoding="utf-8") as f:
            json.dump(progress, f, ensure_ascii=False, indent=2)
    except Exception:
        pass

# ---- 自定义异常 ----
class _HtmlResponseError(Exception):
    """API 返回了 HTML 页面而非 JSON（域名不支持该端点 / WAF 拦截 / 404 页面）"""
    pass

class _RateLimitError(Exception):
    """API 返回 210 限制码 — 该域名已封锁当前客户端，等待1小时后自动解除"""
    pass

# API 地址列表
# 参考 lanyeeee/copymanga-downloader 项目；网页端最新地址 https://www.copy4000.com/
# Web API (platform=1): 无 HMAC 签名，与网页共享用户库，功能最全 — 推荐默认
# api.copy4000.com:      Web API (platform=1)，当前网页端对应 API（2026-11 起）
# api.2025copy.com:      旧 Web API，多数网络已不可达，保留兼容
# api.manga2026.xyz:     App API (platform=3)，Venera 风格签名，独立用户库
# api.copy202601.com:    App API (platform=3)，与网页共享用户库，但 comic2/comics 返回空
# api.copy2000.online:   App API (platform=3)，公开API正常，登录被风控
# api.2024manga.com:     App API (platform=3)，部分端点超时
API_OPTIONS = {
    "api.copy4000.com":    {"url": "https://api.copy4000.com/api/v3",    "version": "2025.08.15", "platform": "1", "app_ver": "3.0.0"},
    "api.2025copy.com":    {"url": "https://api.2025copy.com/api/v3",    "version": "2025.08.15", "platform": "1", "app_ver": "3.0.0"},
    "api.copy3000.com":    {"url": "https://api.copy3000.com/api/v3",    "version": "2025.08.15", "platform": "1", "app_ver": "3.0.0"},
    "api.copy202601.com":   {"url": "https://api.copy202601.com/api/v3",   "version": "3.0.6",     "platform": "3", "app_ver": "3.0.6"},
    "api.manga2026.xyz":   {"url": "https://api.manga2026.xyz/api/v3",   "version": "3.0.6",     "platform": "3", "app_ver": "3.0.6"},
    "api.copy2000.online": {"url": "https://api.copy2000.online/api/v3", "version": "3.0.6",     "platform": "3", "app_ver": "3.0.6"},
    "api.2024manga.com":   {"url": "https://api.2024manga.com/api/v3",   "version": "3.0.6",     "platform": "3", "app_ver": "3.0.6"},
    "api.copymanga.info":  {"url": "https://api.copymanga.info/api/v3",  "version": "2025.08.15", "platform": "1", "app_ver": "3.0.0"},
    # mangacopy 系（與拷貝漫畫同源，Web API 完全兼容）
    "api.mangacopy.com":   {"url": "https://api.mangacopy.com/api/v3",   "version": "2025.08.15", "platform": "1", "app_ver": "3.0.6"},
}
DEFAULT_API_NAME = "api.copy4000.com"
DEFAULT_API_BASE = API_OPTIONS[DEFAULT_API_NAME]["url"]

# 内置 API 名称集合（用于区分内置与用户自定义，删除时保护内置）
_BUILTIN_API_NAMES = frozenset(API_OPTIONS.keys())

# 旧版已失效/被风控的域名 — 配置迁移用（一次性切到新默认域名）
_LEGACY_API_NAMES = frozenset({
    "api.2025copy.com", "api.copy3000.com", "api.copy2000.online",
    "api.copy202601.com", "api.2024manga.com", "api.copymanga.info",
})

# 回退域名列表 — comic2/comics/章节等受限端点自动回退
_FALLBACK_BASE_URLS = [
    "https://api.copy4000.com/api/v3",
    "https://api.copy5000.com/api/v3",
    "https://api.manga2026.xyz/api/v3",
    "https://api.copy202601.com/api/v3",
    "https://api.copymanga.info/api/v3",
    "https://api.mangacopy.com/api/v3",
]

# Network2 endpoint — 动态获取最新 API 域名
NETWORK2_URL = "https://api.copy-manga.com/api/v3/system/network2?platform=3"

# ==== 请求稳定性（限流 + 熔断） ====
# 最小请求间隔（秒）—— 避免高频请求触发服务端风控
MIN_REQUEST_INTERVAL = 0.22
# 连续风控达到该次数 → 熔断
RATE_LIMIT_STREAK_THRESHOLD = 3
# 熔断持续时间（秒）
RATE_LIMIT_BREAK_SECONDS = 30

_rate_state = {"last": 0.0, "streak": 0, "break_until": 0.0}
_rate_lock = threading.Lock()


def _global_rate_limit():
    """全局限流：保证任意两个 API 请求之间的最小间隔。"""
    with _rate_lock:
        now = time.time()
        if now < _rate_state["break_until"]:
            wait = _rate_state["break_until"] - now
            if wait > 0:
                time.sleep(min(wait, RATE_LIMIT_BREAK_SECONDS))
        d = now - _rate_state["last"]
        if d < MIN_REQUEST_INTERVAL:
            time.sleep(MIN_REQUEST_INTERVAL - d)
        _rate_state["last"] = time.time()


def _note_rate_limit():
    """记录一次风控；连续多次则熔断。"""
    with _rate_lock:
        _rate_state["streak"] += 1
        if _rate_state["streak"] >= RATE_LIMIT_STREAK_THRESHOLD:
            _rate_state["break_until"] = time.time() + RATE_LIMIT_BREAK_SECONDS
            _rate_state["streak"] = 0


def _clear_rate_limit():
    """成功一次 → 清零风控计数。"""
    with _rate_lock:
        _rate_state["streak"] = 0

# ==== Venera-style 认证常量 ====
PLATFORM  = "3"
APP_VER   = "3.0.6"
PAGE_SIZE = 20

THUMB_SIZE = (120, 160)  # 缩略图大小

UA = "COPY/3.0.6"

# HMAC-SHA256 签名密钥 (与 venera-app 一致)
_HMAC_SECRET_B64 = "M2FmMDg1OTAzMTEwMzJlZmUwNjYwNTUwYTA1NjNhNTM="  # 解码 = 3af08590311032efe0660550a0563a53
_UMSTRING = "b4c89ca4104ea9a97750314d791520ac"

BASE_HEADERS = {
    "user-agent": UA,
    "accept": "application/json",
    "platform": PLATFORM,
    "version": APP_VER,
    "webp": "1",
    "region": "0",
}


# ============================================================
# Device Info (模拟 App 指纹)
# ============================================================
def _generate_deviceinfo():
    """格式: {7位数}V-{4位数}"""
    return f"{random.randint(1000000, 9999999)}V-{random.randint(1000, 9999)}"

def _generate_device():
    """格式: {2字母}{1数字}{1字母}.{6数字}.{3数字}"""
    r = random
    c = lambda: chr(65 + r.randint(0, 25))
    d = lambda: chr(48 + r.randint(0, 9))
    return f"{c()}{c()}{d()}{c()}.{d()}{d()}{d()}{d()}{d()}{d()}.{d()}{d()}{d()}"

def _generate_pseudoid():
    """16位随机字母数字"""
    chars = string.ascii_letters + string.digits
    return ''.join(random.choice(chars) for _ in range(16))

def _load_device_cfg():
    """加载或生成设备指纹（持久化）"""
    path = os.path.join(os.path.expanduser("~"), ".copymanga_device.json")
    if os.path.exists(path):
        try:
            with open(path, "r") as f:
                return json.load(f)
        except Exception:
            pass
    cfg = {
        "deviceinfo": _generate_deviceinfo(),
        "device": _generate_device(),
        "pseudoid": _generate_pseudoid(),
    }
    with open(path, "w") as f:
        json.dump(cfg, f, indent=2)
    return cfg

def _gen_hmac_sig(ts_str):
    """生成 x-auth-signature: HMAC-SHA256(密钥, 时间戳) 转大写 hex"""
    key = base64.b64decode(_HMAC_SECRET_B64)
    msg = ts_str.encode('utf-8')
    return hmac.new(key, msg, hashlib.sha256).hexdigest().upper()


# ============================================================
# Helpers
# ============================================================
MANIFEST_FILE = ".dm_manifest.json"

def _load_dm_manifest(download_dir, comic_name):
    """Load download manifest for a comic.
    Returns complete dict {comic, updated, comic_status, comic_types, chapters:{...}}
    或空dict {}"""
    path = os.path.join(download_dir, comic_name, MANIFEST_FILE)
    try:
        if os.path.exists(path):
            with open(path, "r", encoding="utf-8") as f:
                return json.load(f)
    except Exception:
        pass
    return {}

def _save_dm_manifest(download_dir, comic_name, chapter_records, comic_status="", comic_types=None,
                      comic_alias="", comic_author="", comic_popular="", comic_updated=""):
    """Save download manifest. chapter_records: {name: {expected, actual, status}}
    comic_status: 漫画连载状态 (连载中/已完结/"/"-表示已尝试但无数据)
    comic_types: 漫画分类列表 (如 ["恋爱", "校园"])
    comic_alias: 别名
    comic_author: 作者
    comic_popular: 热度数值
    comic_updated: 最后更新日期
    """
    path = os.path.join(download_dir, comic_name, MANIFEST_FILE)
    try:
        # 读取已有 manifest，保留已有字段不被空值覆盖
        existing = {}
        if os.path.exists(path):
            try:
                with open(path, "r", encoding="utf-8") as f:
                    existing = json.load(f)
            except Exception:
                pass
        os.makedirs(os.path.dirname(path), exist_ok=True)
        data = {
            "comic": comic_name,
            "updated": time.strftime("%Y-%m-%d %H:%M:%S"),
            "chapters": chapter_records,
        }
        # 元数据字段：只在有值时写入（"-" 表示已尝试获取但无数据，也写入）
        if comic_status:
            data["comic_status"] = comic_status
        elif "comic_status" not in existing:
            data["comic_status"] = ""  # 标记为已尝试
        if comic_types:
            data["comic_types"] = comic_types
        if comic_alias:
            data["comic_alias"] = comic_alias
        if comic_author:
            data["comic_author"] = comic_author
        if comic_popular:
            data["comic_popular"] = comic_popular
        if comic_updated:
            data["comic_updated"] = comic_updated
        with open(path, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False, indent=2)
    except Exception as e:
        print(f"  save manifest failed: {e}")

# 元数据缓存目录（默认 ~/.copymanga_meta_cache，可配置）
META_CACHE_FILE = ".dm_meta.json"

def _get_meta_cache_dir():
    """获取元数据缓存目录（从配置文件读取，默认 ~/.copymanga_meta_cache）。"""
    try:
        if os.path.exists(CONFIG_FILE):
            with open(CONFIG_FILE, "r", encoding="utf-8") as f:
                cfg = json.load(f)
            d = cfg.get("meta_cache_dir", "")
            if d and os.path.isabs(d):
                return d
    except Exception:
        pass
    return os.path.join(os.path.expanduser("~"), ".copymanga_meta_cache")

def _get_meta_cache_path(comic_name):
    """获取漫画元数据缓存文件路径。"""
    safe_name = comic_name.replace("/", "_").replace("\\", "_")
    return os.path.join(_get_meta_cache_dir(), safe_name, META_CACHE_FILE)

def _load_comic_meta_cache(comic_name):
    """从独立缓存目录读取漫画元数据（不会污染下载目录）。
    返回 dict 或 {}（任何字段都可能缺失）。"""
    if not comic_name:
        return {}
    path = _get_meta_cache_path(comic_name)
    try:
        if os.path.exists(path):
            with open(path, "r", encoding="utf-8") as f:
                return json.load(f)
    except Exception:
        pass
    return {}

def _save_comic_meta_cache(comic_name, meta_dict):
    """保存漫画元数据到独立缓存目录。
    meta_dict 应包含 status/types/alias/author/popular/updated 字段。
    与下载 manifest 分离，避免在下载目录创建空文件夹。"""
    if not comic_name or not isinstance(meta_dict, dict):
        return False
    path = _get_meta_cache_path(comic_name)
    try:
        # 读取已有缓存，保留已有字段不被空值覆盖
        existing = {}
        if os.path.exists(path):
            try:
                with open(path, "r", encoding="utf-8") as f:
                    existing = json.load(f)
            except Exception:
                pass
        data = {
            "comic": comic_name,
            "cached_at": time.strftime("%Y-%m-%d %H:%M:%S"),
        }
        # 复制元数据字段（避免空值覆盖已有数据）
        for k in ("status", "types", "alias", "author", "popular", "updated"):
            if k in meta_dict and meta_dict[k]:
                data[k] = meta_dict[k]
            elif k in existing and k not in meta_dict:
                data[k] = existing[k]
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False, indent=2)
        return True
    except Exception as e:
        print(f"  save meta cache failed: {e}")
        return False

def _read_meta_for_comic(comic_name):
    """统一读取漫画元数据（优先独立缓存，回退到下载目录 manifest）。
    返回 dict {status, types, alias, author, popular, updated, name} 或 {}。"""
    if not comic_name:
        return {}
    result = {}
    # 1. 先尝试独立缓存
    cache = _load_comic_meta_cache(comic_name)
    if isinstance(cache, dict) and cache:
        for k in ("status", "types", "alias", "author", "popular", "updated"):
            if k in cache:
                result[k] = cache[k]
    # 2. 回退到下载目录的 manifest（字段映射）
    try:
        if os.path.exists(CONFIG_FILE):
            with open(CONFIG_FILE, "r", encoding="utf-8") as f:
                _cfg = json.load(f)
            dl_dir = _cfg.get("download_dir", "")
            if dl_dir:
                man = _load_dm_manifest(dl_dir, comic_name)
                if isinstance(man, dict):
                    if "comic_status" in man and "status" not in result:
                        result["status"] = man["comic_status"]
                    if "comic_types" in man and "types" not in result:
                        result["types"] = man["comic_types"]
                    if "comic_alias" in man and "alias" not in result:
                        result["alias"] = man["comic_alias"]
                    if "comic_author" in man and "author" not in result:
                        result["author"] = man["comic_author"]
                    if "comic_popular" in man and "popular" not in result:
                        result["popular"] = man["comic_popular"]
                    if "comic_updated" in man and "updated" not in result:
                        result["updated"] = man["comic_updated"]
    except Exception:
        pass
    return result

def _count_images(folder_path):
    """Count image files in a folder (used for suffixed chapter folders)"""
    IMG_EXTS = (".webp", ".jpg", ".jpeg", ".png")
    try:
        if os.path.isdir(folder_path):
            return sum(1 for f in os.listdir(folder_path)
                       if f.lower().endswith(IMG_EXTS)
                       and os.path.isfile(os.path.join(folder_path, f)))
    except Exception:
        pass
    return 0


# ===== 【v165】覆盖下载(force)的续传判定 =====
# 背景：force 任务若在「真正开始下载之前」被停止，恢复时 _resumed=True。
# 旧逻辑用 `force and not _resumed` 决定是否清理旧图 → 不清；又用
# `(not force) or _resumed` 决定是否跳过已存在图 → 全跳。结果旧错序图既没被删、
# 又被当成"已下载"跳过 → 瞬间标记完成，一张都没重下。
# 修复：用 _started 标志表示"本次覆盖是否已真正开始（旧图已清理）"：
#   - 清理旧图：force and not _started（与 _resumed 无关，首次真正开始时清理）
#   - 跳过已存在图：非 force 或 _started（只有清理过、或普通续传才有资格跳过）
def _dl_should_clear_images(task):
    """本次下载是否应清空文件夹里的旧图片（force 覆盖且尚未真正开始）"""
    return bool(task.get("force", False)) and not task.get("_started", False)


def _dl_should_skip_existing(task):
    """是否跳过已存在的图片文件（断点续传）。
    force 任务在清理旧图前不能跳过（否则旧错序图被当成已下载）；
    清理后(_started)才可跳过本次已下的图实现续传。"""
    return (not task.get("force", False)) or bool(task.get("_started", False))


_IMG_URL_RE = re.compile(r'/([^/?#]+?)\.(?:jpg|jpeg|png|webp|gif|bmp)', re.I)
# 【v166】部分 CDN 把时间戳放在"目录段"而非文件名：
#   格式A: .../1794903252380009.jpg.c1500x.jpg   （文件名首段是数字）
#   格式B: .../16400795025232/c1500x.jpg         （目录段是数字，文件名固定 c1500x）
# 统一提取 URL 路径里的纯数字段（取最长者，时间戳通常 13-16 位，排除分辨率等短数字）。
_IMG_TS_RE = re.compile(r'/(\d+)(?=[/.])', re.I)


def _extract_img_timestamp(url):
    """从图片 URL 提取时间戳数字串（页序键）。找不到返回 ''。"""
    if not url:
        return ""
    digits = [seg for seg in _IMG_TS_RE.findall(url) if seg]
    if digits:
        return max(digits, key=len)
    m = _IMG_URL_RE.search(url)
    if m:
        lead = re.match(r'(\d+)', m.group(1))
        if lead:
            return lead.group(1)
    return ""


def _order_chapter_contents(contents):
    """按真实页序排列章节图片列表。

    【v160】2026-11 起 copy4000 API 的 contents 已不再返回 `index` 字段，
    且数组顺序是**乱序**的（每次请求都可能不同）。若直接按数组顺序命名，
    下载/阅读的图片顺序就会和网页端不一致。

    排序策略：
      1. 若每项都有有效整数 `index` 且构成 0..N-1 / 1..N 完整排列 → 按 index（兼容旧 API）。
      2. 否则按图片 URL 文件名的**完整数字串**（上传时间戳，如 1794903252380009）
         数值升序 —— 这是站点真实的页序（v160 误用了尾号 3 位，已实测证明尾号不是页序）。
      3. 文件名不是纯数字 / 有重复 → 保持原顺序（不冒险）。
    """
    if not isinstance(contents, list) or len(contents) <= 1:
        return contents

    # 1) 旧 API：index 字段有效（必须是完整排列才可信，
    #    避免 index 全为 0 / 重复时按"原顺序"排等于没排、还会导致文件名覆盖）
    try:
        idxs = [it.get("index") for it in contents if isinstance(it, dict)]
        n0 = len(contents)
        if (len(idxs) == n0
                and all(isinstance(v, int) and not isinstance(v, bool) for v in idxs)
                and sorted(idxs) in (list(range(n0)), list(range(1, n0 + 1)))):
            return sorted(contents, key=lambda x: x["index"])
    except Exception:
        pass

    # 2) 按时间戳数字升序（兼容两种 CDN URL 格式，见 _extract_img_timestamp）
    n = len(contents)
    nums = []
    for it in contents:
        if not isinstance(it, dict):
            return contents
        ts = _extract_img_timestamp(it.get("url", "") or "")
        if not ts:
            return contents  # 提取不到 → 保持原顺序，不冒险
        nums.append(int(ts))
    if len(set(nums)) != n:
        return contents  # 有重复时间戳（可能是封面/广告）→ 保持原顺序
    order = sorted(range(n), key=lambda i: nums[i])
    return [contents[i] for i in order]

# ============================================================
# 图片超分辨率（Super-Resolution）模块
# ============================================================
_SR_BACKENDS = {}  # 缓存已检测的后端可用性
_RE_GPU_LIST = None  # 缓存探测到的 GPU 列表 [(id, name), ...]
# SwiftShader CPU 模式的特殊 gpu_id
_SR_CPU_DEVICE_ID = -1  # 表示使用 SwiftShader 软件 Vulkan (CPU AI)
_SR_CPU_LABEL = "CPU (SwiftShader 软件AI)"


def _get_swiftshader_icd_path():
    """查找内置的 SwiftShader ICD manifest 路径（vk_swiftshader_icd.json）。
    用于 CPU 模式下强制 ncnn-vulkan 使用 SwiftShader 在 CPU 上推理。
    返回路径字符串或 None。"""
    # PyInstaller 打包后
    meipass = getattr(sys, '_MEIPASS', None)
    if meipass:
        for sub in ("swiftshader", "."):
            p = os.path.join(meipass, sub, "vk_swiftshader_icd.json")
            if os.path.isfile(p):
                return p
    # 开发环境: exe同目录 / 项目 swiftshader/ 子目录
    base = getattr(sys, 'frozen', False) and os.path.dirname(sys.executable) or \
        os.path.dirname(os.path.abspath(__file__))
    for d in (os.path.join(base, "swiftshader"), base):
        p = os.path.join(d, "vk_swiftshader_icd.json")
        if os.path.isfile(p):
            return p
    return None


def _get_bundled_re_exe():
    """查找内置的 realesrgan-ncnn-vulkan.exe（优先于系统 PATH）。
    查找顺序：
      1. PyInstaller _MEIPASS 内置路径
      2. exe 同目录或 realesrgan/ 子目录
      3. 系统 PATH
    返回 exe 路径或 None。
    """
    import shutil
    # 1. PyInstaller 打包后：_MEIPASS/realesrgan/ 或 _MEIPASS 根
    base = getattr(sys, '_MEIPASS', None)
    if base:
        for candidate in [
            os.path.join(base, "realesrgan", "realesrgan-ncnn-vulkan.exe"),
            os.path.join(base, "realesrgan-ncnn-vulkan.exe"),
        ]:
            if os.path.isfile(candidate):
                return candidate
    # 2. exe 所在目录（开发模式 / 用户放置）
    exe_dir = os.path.dirname(sys.executable)
    if exe_dir and "python" in os.path.basename(exe_dir).lower():
        exe_dir = os.path.dirname(os.path.abspath(__file__))
    for candidate in [
        os.path.join(exe_dir, "realesrgan-ncnn-vulkan.exe"),
        os.path.join(exe_dir, "realesrgan", "realesrgan-ncnn-vulkan.exe"),
    ]:
        if os.path.isfile(candidate):
            return candidate
    # 3. 系统 PATH
    return shutil.which("realesrgan-ncnn-vulkan")


def _detect_sr_backend(backend_name):
    """检测指定后端是否可用。返回 True/False。
    支持的后端:
      - "pil": Pillow LANCZOS 上采样 + USM 锐化（始终可用）
      - "realesrgan": Real-ESRGAN AI 超分（内置/系统安装均可）
    """
    if backend_name in _SR_BACKENDS:
        return _SR_BACKENDS[backend_name]
    ok = False
    if backend_name == "pil":
        try:
            from PIL import Image, ImageFilter
            ok = True
        except ImportError:
            pass
    elif backend_name == "realesrgan":
        # 检测内置或系统的 realesrgan-ncnn-vulkan
        if _get_bundled_re_exe() is not None:
            ok = True
        else:
            try:
                import realesrgan
                ok = True
            except ImportError:
                pass
    _SR_BACKENDS[backend_name] = ok
    return ok

def _get_re_gpu_list():
    """探测 realesrgan-ncnn-vulkan 可用的本地 Vulkan GPU 列表。
    返回 [(gpu_id, gpu_name), ...]，如 [(0, "Intel(R) UHD Graphics 730")]。
    缓存结果，进程内只探测一次。"""
    global _RE_GPU_LIST
    if _RE_GPU_LIST is not None:
        return _RE_GPU_LIST
    _RE_GPU_LIST = []
    exe = _get_bundled_re_exe()
    if not exe:
        return _RE_GPU_LIST
    # 用 32x32 测试图跑一次，从 stderr 提取 Vulkan 设备信息
    # ncnn-vulkan 输出格式: "[0 Intel(R) UHD Graphics 730]  queueC=..."
    import tempfile, re
    try:
        from PIL import Image
        d = tempfile.mkdtemp(prefix="regpu_")
        src = os.path.join(d, "t.png")
        dst = os.path.join(d, "o.png")
        Image.new("RGB", (32, 32), (128, 128, 128)).save(src)
        cmd = [exe, "-i", src, "-o", dst, "-s", "2",
               "-n", "realesr-animevideov3-x2", "-g", "0"]
        r = subprocess.run(cmd, capture_output=True, timeout=120,
                           creationflags=subprocess.CREATE_NO_WINDOW)
        output = r.stderr.decode("utf-8", errors="replace")
        # 正确的正则: 匹配 "[N GPU名称]" 格式
        seen = set()  # 去重（同一物理GPU可能出现多次，如不同queue family）
        for m in re.finditer(r'^\[(\d+)\s+([^\]]+)\]', output, re.MULTILINE):
            gid = int(m.group(1))
            gname = m.group(2).strip()
            if gname and gname not in seen:
                seen.add(gname)
                _RE_GPU_LIST.append((gid, gname))
        # 清理临时文件
        try:
            shutil.rmtree(d)
        except Exception:
            pass
    except Exception:
        pass
    return _RE_GPU_LIST

def _upscale_image_pil(input_path, output_path, scale=2, on_img_progress=None):
    """PIL 后端超分：LANCZOS 上采样 + USM 锐化增强。
    适合漫画线条清晰化的场景，速度快、无额外依赖。
    返回 (成功bool, 错误信息str)。
    """
    from PIL import Image, ImageFilter
    try:
        if on_img_progress:
            on_img_progress(0.0)
        img = Image.open(input_path)
        # RGBA → RGB（JPEG 不支持透明通道）
        if img.mode in ("RGBA", "P", "LA"):
            img = img.convert("RGB")
        orig_w, orig_h = img.size
        new_w, new_h = orig_w * scale, orig_h * scale
        # LANCZOS 高质量上采样
        upscaled = img.resize((new_w, new_h), Image.LANCZOS)
        # USM 锐化：增强漫画线条边缘
        upscaled = upscaled.filter(ImageFilter.UnsharpMask(radius=2, percent=120, threshold=3))
        # 根据原格式选择输出格式
        ext = os.path.splitext(output_path)[1].lower()
        if ext in (".jpg", ".jpeg"):
            upscaled.save(output_path, "JPEG", quality=95, optimize=True)
        elif ext == ".png":
            upscaled.save(output_path, "PNG")
        elif ext == ".webp":
            upscaled.save(output_path, "WEBP", quality=95)
        else:
            upscaled.save(output_path, "PNG")
        if on_img_progress:
            on_img_progress(100.0)
        return True, ""
    except Exception as e:
        return False, str(e)


def _upscale_image(input_path, output_path, scale=2, backend="pil",
                   on_progress=None, gpu_id=0, on_img_progress=None):
    """统一的图片超分入口。
    参数:
      input_path:       输入图片路径
      output_path:      输出图片路径
      scale:            放大倍数 (1=原图复制, 2=2倍, 4=4倍)
      backend:          后端名称 ("pil" / "realesrgan")
                        pil = LANCZOS上采样+USM锐化(快/内置)
                        realesrgan = AI超分(Real-ESRGAN,支持GPU或SwiftShader CPU)
      on_progress:      可选回调 fn(msg) 用于报告文字进度
      gpu_id:           GPU 序号（仅 realesrgan 生效，对应 -g 参数）
                        特殊值: _SR_CPU_DEVICE_ID(-1) = SwiftShader CPU 软件AI模式
      on_img_progress:  可选回调 fn(pct:float) 报告单张图片处理百分比(0~100)
                        仅 realesrgan/Popen 模式实时有效；pil 模式仅 0→100 两点
    返回 (成功bool, 错误信息str)。
    """
    if scale <= 1:
        # 1x = 直接复制
        try:
            import shutil
            shutil.copy2(input_path, output_path)
            return True, ""
        except Exception as e:
            return False, f"复制失败: {e}"

    if backend == "realesrgan" and _detect_sr_backend("realesrgan"):
        # AI 后端：使用 realesrgan-ncnn-vulkan（GPU/Vulkan 或 SwiftShader CPU）
        exe = _get_bundled_re_exe()
        if exe:
            model_map = {2: "realesr-animevideov3-x2", 4: "realesr-animevideov3-x4"}
            model_name = model_map.get(scale, "realesr-animevideov3-x2")
            # 构建命令和环境变量
            cmd = [exe, "-i", input_path, "-o", output_path,
                   "-s", str(scale), "-n", model_name]
            run_env = dict(os.environ)
            use_cpu_ai = (gpu_id == _SR_CPU_DEVICE_ID)
            if use_cpu_ai:
                # SwiftShader CPU 模式：通过 VK_ICD_FILENAMES 强制使用软件 Vulkan
                ss_icd = _get_swiftshader_icd_path()
                if not ss_icd:
                    if on_progress:
                        on_progress("⚠ SwiftShader 引擎未找到，回退到PIL软件超分")
                    return _upscale_image_pil(input_path, output_path, scale,
                                              on_img_progress=on_img_progress)
                run_env["VK_ICD_FILENAMES"] = ss_icd
                # SwiftShader 用 gpu_id=0（其唯一虚拟设备）
                cmd.extend(["-g", "0"])
                if on_progress:
                    on_progress("🖥 SwiftShader CPU AI 模式（较慢，无需显卡）")
            else:
                # GPU 模式：指定物理显卡
                cmd.extend(["-g", str(gpu_id)])
            try:
                import re as _re, threading as _threading
                if on_img_progress:
                    on_img_progress(0.0)
                # 使用 Popen 实时读取 stderr 中的百分比进度
                # （realesrgan-ncnn-vulkan 的进度 NN.NN% 输出在 stderr）
                proc = subprocess.Popen(
                    cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                    creationflags=subprocess.CREATE_NO_WINDOW, env=run_env)
                _buf = b""
                _err_buf = b""
                _last_pct = 0.0

                def _reader():
                    """实时读取 stderr，解析 NN.NN% 进度（realesrgan 用 \r 覆盖行）。
                    进度单调递增，仅在百分比增大时回调，避免重复触发。"""
                    nonlocal _buf, _err_buf, _last_pct
                    stream = proc.stderr
                    while True:
                        b = stream.read(1)
                        if not b:
                            break
                        _buf = (_buf + b)[-2048:]
                        _err_buf = (_err_buf + b)[-4096:]
                        for m in _re.finditer(rb'(\d+(?:\.\d+)?)\s*%', _buf):
                            try:
                                pct = float(m.group(1))
                            except ValueError:
                                continue
                            if 0 < pct <= 100 and pct > _last_pct:
                                _last_pct = pct
                                if on_img_progress:
                                    on_img_progress(pct)

                _rt = _threading.Thread(target=_reader, daemon=True)
                _rt.start()
                try:
                    proc.wait(timeout=600)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    return False, "Real-ESRGAN 超时(10分钟)"
                _rt.join(timeout=5)
                if (proc.returncode == 0
                        and os.path.isfile(output_path)
                        and os.path.getsize(output_path) > 0):
                    if on_img_progress:
                        on_img_progress(100.0)
                    return True, ""
                else:
                    err = _err_buf.decode("utf-8", errors="replace").strip()
                    return False, f"Real-ESRGAN 错误: {err[:200]}"
            except FileNotFoundError:
                pass
        else:
            # 尝试 Python 包
            try:
                from realesrgan import RealESRGANUpscaler
                upscaler = RealESRGANUpscaler(scale=scale, model_name="realesr-animevideo-xv2")
                from PIL import Image as _PILImg
                img = _PILImg.open(input_path)
                result = upscaler.upscale(img)
                result.save(output_path)
                return True, ""
            except Exception as e:
                return False, f"realesrgan Python 包错误: {e}"
        # realesrgan 不可用，回退到 PIL
        if on_progress:
            on_progress("⚠ AI后端不可用，回退到PIL模式")

    # 默认 PIL 后端
    return _upscale_image_pil(input_path, output_path, scale,
                              on_img_progress=on_img_progress)

def _get_sr_scale_label(scale):
    """获取放大倍数的显示标签"""
    labels = {1: "1x (原图)", 2: "2x (高清)", 4: "4x (超清)"}
    return labels.get(scale, f"{scale}x")

# 网页 HTML 兜底抓取域名（API 不可用时的最后兜底）
_WEB_FALLBACK_DOMAINS = (
    "https://www.copy4000.com",
    "https://www.copy5000.com",
    "https://www.copy20.com",
    "https://www.copy3000.com",
)

def _scrape_comic_meta_from_web(path_word):
    """从网页 HTML 抓取漫画元数据（API 失败时的最后兜底）。
    返回 dict: {status, alias, author, popular, updated, types}，
    任何字段获取失败时值为空字符串/空列表。
    HTML 由服务端渲染（SSR），包含所有漫画详情字段。"""
    if not path_word:
        return {}
    result = {
        "status": "", "alias": "", "author": "", "popular": "",
        "updated": "", "types": []
    }
    headers = {
        "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36",
        "Accept-Language": "zh-CN,zh;q=0.9,en;q=0.8",
    }
    for domain in _WEB_FALLBACK_DOMAINS:
        try:
            url = f"{domain}/comic/{path_word}"
            r = requests.get(url, headers=headers, timeout=10)
            if r.status_code != 200 or not r.text:
                continue
            html = r.text
            # 状态（傳統中文 "狀態" 或簡體中文 "状态"）
            m = re.search(r'<span[^>]*>狀態：</span>\s*<span[^>]*>([^<]+)</span>', html)
            if not m:
                m = re.search(r'<span[^>]*>状态：</span>\s*<span[^>]*>([^<]+)</span>', html)
            if m:
                v = m.group(1).strip()
                # 標準化：連載中→连载中，已完結→已完结
                if "完" in v or "結" in v:
                    result["status"] = "已完结"
                elif "連載" in v or "连载" in v or "更新" in v:
                    result["status"] = "连载中"
                else:
                    result["status"] = v
            # 別名（在 <p class="comicParticulars-right-txt"> 里）
            m = re.search(r'<span>別名：</span>\s*<p[^>]*comicParticulars-right-txt[^>]*>\s*([^<\s]+)\s*</p>', html)
            if not m:
                m = re.search(r'<span>别名：</span>\s*<p[^>]*comicParticulars-right-txt[^>]*>\s*([^<\s]+)\s*</p>', html)
            if m:
                result["alias"] = m.group(1).strip()
            # 作者（在 <a href="/author/..."> 里）
            m = re.search(r'<a href="/author/[^"]+"[^>]*>([^<]+)</a>', html)
            if m:
                result["author"] = m.group(1).strip()
            # 熱度（"1067.6W" 格式）
            m = re.search(r'<span class="flameIcon allIcon"></span>\s*([^<\s]+)', html)
            if m:
                result["popular"] = m.group(1).strip()
            # 最後更新（"2026-07-25" 格式）
            m = re.search(r'<span[^>]*>最後更新：</span>\s*<span[^>]*>(\d{4}-\d{2}-\d{2})</span>', html)
            if not m:
                m = re.search(r'<span[^>]*>最后更新：</span>\s*<span[^>]*>(\d{4}-\d{2}-\d{2})</span>', html)
            if m:
                result["updated"] = m.group(1).strip()
            # 題材（多个 <a href="/comics?theme=..."> 标签）
            tags = re.findall(r'<a href="/comics\?theme=[^"]+"[^>]*>([^<]+)</a>', html)
            if tags:
                # 去掉 # 前缀
                result["types"] = [t.lstrip("#").strip() for t in tags if t.strip()]
            # 至少有一个字段抓取成功就返回
            if any([result["status"], result["author"], result["popular"],
                    result["updated"], result["types"]]):
                return result
        except Exception:
            continue
    return result

def _sync_enrich_comic_meta(api, comic):
    """同步预取漫画完整元数据（API + HTML 抓取）。
    用于在创建 DetailWindow 前阻塞获取，保证窗口打开时信息完整。
    返回更新后的 comic dict（原地修改并返回）。"""
    if not isinstance(comic, dict):
        return comic
    pw = comic.get("path_word", "")
    if not pw:
        return comic

    # ===== 第 1 步：API =====
    _api_data = {}
    try:
        detail = api.comic_detail(pw)
        if detail and isinstance(detail, dict):
            co = detail.get("comic", detail) if isinstance(detail.get("comic"), dict) else detail
            if isinstance(co, dict):
                _api_data = co
                for meta_key in ("serialize_complete", "serializeComplete", "status",
                                 "types", "theme", "tag", "popular", "hot_num",
                                 "hot_hit", "alias", "description", "cover", "author"):
                    if meta_key in co and not comic.get(meta_key):
                        comic[meta_key] = co[meta_key]
                if co.get("name") and not comic.get("name"):
                    comic["name"] = co["name"]
    except Exception:
        pass

    # ===== 第 2 步：HTML 抓取（补缺失字段）=====
    _missing = (
        not _extract_status_from_comic_obj(comic)
        or not comic.get("author")
        or not comic.get("popular")
        or not (comic.get("types") or comic.get("theme") or comic.get("tag"))
        or not comic.get("alias")
        or not (comic.get("datetime_updated") or comic.get("updated_at") or comic.get("updated"))
    )
    if _missing:
        try:
            _web = _scrape_comic_meta_from_web(pw)
            if isinstance(_web, dict) and any(_web.values()):
                if _web.get("status") and not _extract_status_from_comic_obj(comic):
                    v = _web["status"]
                    comic["serialize_complete"] = 1 if "完" in v else 0
                    comic["status"] = v
                if _web.get("author") and not comic.get("author"):
                    comic["author"] = _web["author"]
                if _web.get("alias") and not comic.get("alias"):
                    comic["alias"] = _web["alias"]
                if _web.get("types") and not (comic.get("types") or comic.get("theme") or comic.get("tag")):
                    comic["types"] = _web["types"]
                if _web.get("popular"):
                    existing_pop = comic.get("popular", comic.get("hot_num", 0))
                    if not existing_pop:
                        try:
                            _pv = _web["popular"]
                            if _pv.endswith(("W", "w")):
                                comic["popular"] = int(float(_pv[:-1]) * 10000)
                            else:
                                comic["popular"] = int(float(_pv))
                        except Exception:
                            pass
                if _web.get("updated"):
                    existing_upd = (comic.get("datetime_updated", "")
                                    or comic.get("updated_at", "")
                                    or comic.get("updated", ""))
                    if not existing_upd:
                        comic["datetime_updated"] = _web["updated"]
        except Exception:
            pass

    # ===== 第 3 步：保存到独立元数据缓存（不污染下载目录）=====
    try:
        _status_str = _extract_status_from_comic_obj(comic)
        if not _status_str: _status_str = "-"
        _upd_raw = (comic.get("datetime_updated", "")
                    or comic.get("updated_at", "")
                    or comic.get("updated", "")
                    or comic.get("last_update", ""))
        _pop_raw = comic.get("popular", comic.get("hot_num", 0))
        _types_raw = comic.get("types") or comic.get("theme") or comic.get("tag") or []
        _alias_raw = comic.get("alias", "")
        _author_raw = comic.get("author", "")
        _types_list = ([t.get("name", t) if isinstance(t, dict) else str(t)
                        for t in _types_raw[:4] if t] if isinstance(_types_raw, list) else [])
        _alias_str = (", ".join(_alias_raw[:3]) if isinstance(_alias_raw, list)
                      else (str(_alias_raw) if _alias_raw else ""))
        if isinstance(_author_raw, list):
            _author_str = ", ".join((a.get("name", "") if isinstance(a, dict) else str(a))
                                   for a in _author_raw[:3] if a)
        elif isinstance(_author_raw, dict):
            _author_str = _author_raw.get("name", "")
        else:
            _author_str = str(_author_raw) if _author_raw else ""
        _pop_str = str(int(_pop_raw)) if isinstance(_pop_raw, (int, float)) and _pop_raw > 0 else ""
        _upd_str = str(_upd_raw)[:10] if _upd_raw and str(_upd_raw) not in ("", "0", "None") else ""
        # 写入独立缓存目录（不创建下载目录下的空文件夹）
        _save_comic_meta_cache(comic.get("name", ""), {
            "status": _status_str,
            "types": _types_list,
            "alias": _alias_str,
            "author": _author_str,
            "popular": _pop_str,
            "updated": _upd_str,
        })
    except Exception:
        pass

    return comic

def _extract_status_from_comic_obj(c):
    """统一的连载状态提取函数（多字段回退）。
    返回 "连载中"/"已完结" 或空字符串（表示未找到）。
    支持的字段：serialize_complete, serializeComplete, status, is_finished,
    is_complete, is_completed, finished, is_serializing, comic_status 等。"""
    if not isinstance(c, dict):
        return ""
    # 优先级1：serialize_complete (0/1) — Web API 标准字段
    ser = c.get("serialize_complete", c.get("serializeComplete", None))
    if ser is not None:
        try:
            return "已完结" if int(ser) == 1 else "连载中"
        except (ValueError, TypeError):
            pass
    # 优先级2：status 字段（list/dict/int/string 多格式）
    st = c.get("status", None)
    if isinstance(st, list) and st:
        _v = st[0].get("label", st[0]) if isinstance(st[0], dict) else st[0]
        _s = str(_v)
        if _s in ("1", "已完结"): return "已完结"
        elif _s in ("0", "连载中"): return "连载中"
        elif _s: return _s
    elif isinstance(st, int):
        return "已完结" if st == 1 else ("连载中" if st == 0 else "")
    elif isinstance(st, str) and st:
        if st in ("0", "1"): return "已完结" if st == "1" else "连载中"
        return st
    # 优先级3：is_finished / is_complete 等布尔/数值字段（App API 可能用这些）
    for fk in ("is_finished", "is_complete", "is_completed", "finished",
               "is_serializing", "is_serialize", "serialize", "comic_status",
               "completion", "completion_status"):
        v = c.get(fk)
        if v is None: continue
        # 判断语义：finished/complete 系列 True=已完结，serialize 系列 True=连载中
        is_positive_finished = any(x in fk for x in ("finished", "complete", "completed", "completion"))
        if isinstance(v, bool):
            if is_positive_finished: return "已完结" if v else "连载中"
            else: return "连载中" if v else "已完结"
        if isinstance(v, int):
            if is_positive_finished: return "已完结" if v == 1 else ("连载中" if v == 0 else "")
            else: return "连载中" if v == 1 else ("已完结" if v == 0 else "")
        if isinstance(v, str) and v:
            vl = v.strip().lower()
            if vl in ("1", "true", "finished", "completed", "已完结", "完结"):
                return "已完结"
            elif vl in ("0", "false", "ongoing", "serializing", "连载中"):
                return "连载中"
            elif vl == "2":  # 部分 API 用 2 表示停更
                return "已完结"
    return ""

def _get_chapter_status(download_dir, comic_name, ch_name, group_name="", uuid=""):
    """Returns 'complete' / 'incomplete' / 'unknown' / 'none' for a chapter
    - complete: manifest 标记完整 或 actual >= expected
    - incomplete: manifest 标记不完整 且 actual < expected
    - unknown: 无 manifest 记录但本地有图片（无法判断是否完整）
    - none: 无本地文件
    group_name: 远程分组名（处理 "第N话(分组名)" 后缀的本地文件夹）
    uuid: 远程章节 uuid（【v158】用于识别「目录改名/分组变化」后的同名不同章节）
    """
    if not download_dir:
        return "none"
    manifest = _load_dm_manifest(download_dir, comic_name)
    # manifest 的 chapters 字段可能不存在或为空 dict
    chapters = manifest.get("chapters", {}) if isinstance(manifest, dict) else {}
    # 同时检查可能的 suffixed key（manifest 可能存储为 "第N话(分组名)"）
    suffixed_key = f"{ch_name}({group_name})" if group_name else ""
    for key in (ch_name, suffixed_key):
        if key and key in chapters:
            rec = chapters[key]
            # 【v158】目录身份校验：manifest 记录了 uuid 且与当前远程章节 uuid 不同
            # → 本地是「旧目录/旧分组的同名章节」，新章节应视为未下载。
            # 兼容旧 manifest（无 uuid 字段）：仍按名字匹配，避免历史数据全部失效。
            rec_uuid = rec.get("uuid", "") if isinstance(rec, dict) else ""
            if uuid and rec_uuid and rec_uuid != uuid:
                continue
            st = rec.get("status", "none")
            # 如果标记为 incomplete 但实际张数已达预期 → 修正为 complete
            if st == "incomplete":
                expected = rec.get("expected", 0)
                actual = rec.get("actual", 0)
                if isinstance(expected, int) and isinstance(actual, int) and expected > 0 and actual >= expected:
                    return "complete"
            return st
    # fallback: scan folder（无 manifest 记录时）
    candidates = [ch_name]
    if group_name:
        candidates.append(f"{ch_name}({group_name})")
    for folder_name in candidates:
        path = os.path.join(download_dir, comic_name, folder_name)
        if os.path.isdir(path):
            imgs = [f for f in os.listdir(path)
                    if f.lower().endswith(('.webp', '.jpg', '.jpeg', '.png'))
                    and os.path.isfile(os.path.join(path, f))]
            if imgs:
                return "unknown"  # 有图片但无 manifest 记录 → 无法判定完整性
    return "none"

def safe_str(val, dft="???"):
    return str(val) if val else dft

def field_list(item, key, sub="name"):
    v = item.get(key, [])
    if isinstance(v, list):
        return ", ".join([str(x.get(sub, "")) for x in v[:3] if x])
    if isinstance(v, dict):
        return str(v.get(sub, ""))
    return str(v) if v else ""

def field_first(item, key, sub="label", dft="???"):
    v = item.get(key, [])
    if isinstance(v, list) and v:
        return str(v[0].get(sub, dft)) if isinstance(v[0], dict) else str(v[0])
    if isinstance(v, dict):
        return str(v.get(sub, dft))
    return str(v) if v else dft


# ============================================================
# Image Download Helper (curl Schannel TLS bypass for CDNs)
# ============================================================

# 【v1.6 网络容错】curl 执行策略
#   本机通常配置了本地代理（HTTP_PROXY/HTTPS_PROXY，常见 127.0.0.1:7897）。
#   实测两链路各有限制：
#     * 直连（--noproxy "*"）：部分站点 TLS 握手直接失败（curl rc=35）
#     * 走代理：部分 CDN 也会 TLS 失败（rc=35）
#   因此统一策略：先直连，失败后自动改走代理重试；再失败则反向再试一次。
#   每个 URL 记住所「可用链路」，后续请求直接走该链路，避免重复失败开销。

_CURL_ROUTE_CACHE = {}          # url -> "direct" | "proxy"
_CURL_ROUTE_LOCK = threading.Lock()

# 本机是否配置了系统代理（HTTP_PROXY/HTTPS_PROXY）
_HAS_ENV_PROXY = bool(os.environ.get("HTTPS_PROXY") or os.environ.get("https_proxy")
                      or os.environ.get("HTTP_PROXY") or os.environ.get("http_proxy"))

# curl 返回码含义（部分）
_CURL_NET_RC = {6, 7, 28, 35, 52, 55, 56, 58, 60, 77, 83, 35}


def _curl_routes(url):
    """返回该 URL 的候选链路顺序（按上次成功结果优先）。"""
    with _CURL_ROUTE_LOCK:
        preferred = _CURL_ROUTE_CACHE.get(url)
    if preferred == "proxy":
        return (("proxy", True), ("direct", False))
    if preferred == "direct":
        return (("direct", False), ("proxy", True))
    # 首次访问：
    #   若本机配置了代理（HTTP_PROXY/HTTPS_PROXY），代理是主链路 —— 直连往往
    #   会被中间设备重置（实测 rc=35 TLS 握手失败），优先代理可省一次失败往返。
    #   没有代理配置时直连优先。
    if _HAS_ENV_PROXY:
        return (("proxy", True), ("direct", False))
    return (("direct", False), ("proxy", True))


def _curl_remember_route(url, route):
    with _CURL_ROUTE_LOCK:
        _CURL_ROUTE_CACHE[url] = route


def _curl_build(cmd, use_proxy):
    """按链路生成 curl 参数：
       直连 -> 加 --noproxy "*"；走代理 -> 去掉 --noproxy 让 curl 读环境变量。"""
    base = list(cmd)
    has_noproxy = "--noproxy" in base
    if use_proxy:
        if has_noproxy:
            i = base.index("--noproxy")
            del base[i:i + 2]
        return base
    if not has_noproxy:
        # 插到 curl 可执行文件之后、其它参数之前
        base.insert(1, "--noproxy")
        base.insert(2, "*")
    return base


def _curl_run(cmd, url, timeout=30, binary=False, want_http=False, tries_per_route=3):
    """执行 curl，自动在「直连 / 代理」两条链路间回退。

    【v1.6】同一条链路内部也做重试（默认 2 次，指数退避）——
    实测这些站点的 TLS 握手失败是间歇性的（rc=35），同链路重试即可恢复。

    返回 (ok, stdout, http_code)
      ok=False 表示所有链路都失败（网络层问题）
    """
    last_err = ""
    for route, use_proxy in _curl_routes(url):
        c = _curl_build(cmd, use_proxy)
        for attempt in range(tries_per_route):
            if attempt:
                time.sleep(0.35 * attempt)
            try:
                if binary:
                    result = subprocess.run(c, capture_output=True, text=False,
                                            timeout=timeout,
                                            creationflags=subprocess.CREATE_NO_WINDOW)
                    out = result.stdout or b""
                    err = (result.stderr or b"").decode("utf-8", "replace")
                else:
                    result = subprocess.run(c, capture_output=True, text=True,
                                            encoding='utf-8', errors='replace',
                                            timeout=timeout,
                                            creationflags=subprocess.CREATE_NO_WINDOW)
                    out = result.stdout or ""
                    err = result.stderr or ""
            except subprocess.TimeoutExpired:
                last_err = "timeout"
                continue
            except Exception as e:
                last_err = f"{type(e).__name__}: {e}"
                continue

            rc = result.returncode
            if want_http:
                # curl -w "\n%{http_code}" 已在 stdout 末尾附加状态码
                if binary:
                    ok = rc == 0 and len(out) > 0
                    return ok, out, 0
                text = out.strip()
                if not text:
                    last_err = f"empty (rc={rc})"
                    continue
                lines = text.rsplit("\n", 1)
                if len(lines) == 2 and lines[1].isdigit():
                    body, code = lines[0], int(lines[1])
                else:
                    body, code = text, 0
                # http=000 / 5xx 视为网络层问题 → 同链路重试
                if code == 0 or code >= 500:
                    last_err = f"http={code} rc={rc}"
                    continue
                _curl_remember_route(url, route)
                return True, body, code

            if rc != 0:
                last_err = f"rc={rc} {err.strip()[:120]}"
                continue
            _curl_remember_route(url, route)
            return True, out, 0
    return False, last_err, 0


def _curl_download(url, save_path, timeout=60):
    """使用 Windows 原生 curl.exe 下载图片到本地文件。
    Python requests 的 OpenSSL 无法连接某些 CDN（如 sh.mangafunb.fun），
    而 curl.exe 使用 Windows Schannel TLS 可以正常连接。
    自动在直连/代理链路间回退。
    返回 True 表示成功，False 表示失败。"""
    if not _HAS_CURL:
        return False
    cmd = [_CURL_EXE, "-s", "-L",
           "--connect-timeout", "8",
           "-H", f"User-Agent: {UA}",
           "-H", "Referer: https://www.copy4000.com/",
           "-o", save_path, url]
    ok, _, _ = _curl_run(cmd, url, timeout=timeout)
    if not ok:
        return False
    try:
        return os.path.exists(save_path) and os.path.getsize(save_path) > 0
    except Exception:
        return False

def _curl_download_bytes(url, timeout=60):
    """使用 curl.exe 下载图片并返回 bytes 内容（用于阅读器内存缓存）。
    自动在直连/代理链路间回退。返回 bytes 或 None。"""
    if not _HAS_CURL:
        return None
    cmd = [_CURL_EXE, "-s", "-L",
           "--connect-timeout", "8",
           "-H", f"User-Agent: {UA}",
           "-H", "Referer: https://www.copy4000.com/",
           url]
    ok, out, _ = _curl_run(cmd, url, timeout=timeout, binary=True)
    if ok and out and len(out) > 100:
        return out
    return None


# ============================================================
# API Client
# ============================================================
class API:
    """拷贝漫画 API 客户端 — 通过 Windows 原生 curl.exe (Schannel TLS) 发送请求。
    支持两种平台模式：
    - Web API (platform=1): 用于 api.2025copy.com，无 HMAC 签名，与网页共享用户库
    - App API (platform=3): Venera 风格认证（HMAC 签名 + 设备指纹）
    参考: lanyeeee/copymanga-downloader"""
    
    def __init__(self, token="", base_url=None, app_ver=None, platform=None, device_cfg=None):
        self.token = token
        self.base_url = base_url or DEFAULT_API_BASE
        self.app_ver = app_ver or APP_VER
        # Auto-detect platform from API_OPTIONS if not specified
        if platform is None:
            platform = self._detect_platform(self.base_url)
        self.platform = platform  # "1"=web, "3"=app
        self._lock = threading.Lock()
        self._last = 0
        self.enable_fallback = False  # 是否启用多域名自动回退（由 App 设置控制，默认关闭）
        # 设备指纹 — 持久化存储（仅 App API 需要）
        if device_cfg is None:
            device_cfg = _load_device_cfg()
        self.device_cfg = device_cfg
        # 快速连接池 — 用于不需要 curl 的普通请求（复用 TCP 连接，速度提升 30-50%）
        self._session = requests.Session()
        self._session.headers.update({
            'User-Agent': UA,
            'Accept': 'application/json',
            'Connection': 'keep-alive',
        })
    
    @staticmethod
    def _detect_platform(base_url):
        """根据 base_url 自动检测平台类型"""
        for cfg in API_OPTIONS.values():
            if cfg["url"] == base_url:
                return cfg.get("platform", "3")
        return "3"  # default to app API
    
    @property
    def _is_web_api(self):
        """Web API (platform=1) 不需要 HMAC 签名"""
        return self.platform == "1"
    
    @staticmethod
    def discover_api():
        """通过 network2 动态发现最新 API 域名，返回 base_url 或 None"""
        if not _HAS_CURL:
            return None
        try:
            # 使用设备指纹以通过防护
            dc = _load_device_cfg()
            ts = str(int(time.time()))
            sig = _gen_hmac_sig(ts)
            dt = time.strftime("%Y.%m.%d", time.localtime(time.time()))
            cmd = [_CURL_EXE, "--noproxy", "*", "-s", "--connect-timeout", "8",
                   "-H", f"User-Agent: {UA}",
                   "-H", "Accept: application/json",
                   "-H", f"source: copyApp",
                   "-H", f"deviceinfo: {dc.get('deviceinfo','')}",
                   "-H", f"platform: {PLATFORM}",
                   "-H", f"referer: com.copymanga.app-{APP_VER}",
                   "-H", f"version: {APP_VER}",
                   "-H", f"device: {dc.get('device','')}",
                   "-H", f"pseudoid: {dc.get('pseudoid','')}",
                   "-H", f"region: 0",
                   "-H", f"x-auth-timestamp: {ts}",
                   "-H", f"x-auth-signature: {sig}",
                   NETWORK2_URL]
            result = subprocess.run(cmd, capture_output=True, text=True,
                                   encoding='utf-8', errors='replace', timeout=12,
                                   creationflags=subprocess.CREATE_NO_WINDOW)
            d = json.loads(result.stdout.strip())
            api_list = d.get("results", {}).get("api", [])
            if api_list and api_list[0]:
                domain = api_list[0][0]
                return f"https://{domain}/api/v3"
        except Exception:
            pass
        return None
    
    # ---- Schannel curl HTTP 核心 ----
    def _rate(self):
        """限流（走全局状态，多个 Api 实例共享节流）。"""
        _global_rate_limit()
    
    def _note_rate_limit(self):
        _note_rate_limit()

    def _clear_rate_limit(self):
        _clear_rate_limit()

    def _auth_headers(self):
        """生成认证头部。
        Web API (platform=1): 简单 Token 认证，无需 HMAC 签名
        App API (platform=3): Venera 风格完整认证（HMAC 签名 + 设备指纹）"""
        now = int(time.time())
        ts = str(now)
        dt = time.strftime("%Y.%m.%d", time.localtime(now))
        
        if self._is_web_api:
            # Web API: 简单认证（参考 copymanga-downloader）
            return {
                "platform": self.platform,
                "version": self.app_ver,
                "webp": "1",
                "region": "1",
                "authorization": f"Token {self.token}" if self.token else "",
            }
        
        # App API: Venera 风格完整认证
        sig = _gen_hmac_sig(ts)
        token_str = "" if not self.token else f" {self.token}"
        
        return {
            "source": "copyApp",
            "deviceinfo": self.device_cfg.get("deviceinfo", ""),
            "dt": dt,
            "platform": self.platform,
            "referer": f"com.copymanga.app-{self.app_ver}",
            "version": self.app_ver,
            "device": self.device_cfg.get("device", ""),
            "pseudoid": self.device_cfg.get("pseudoid", ""),
            "region": "0",
            "authorization": f"Token{token_str}",
            "umstring": _UMSTRING,
            "x-auth-timestamp": ts,
            "x-auth-signature": sig,
        }
    
    def _curl_headers(self, extra=None):
        """构建 curl header 参数列表"""
        h = [
            "-H", f"User-Agent: {UA}",
            "-H", "Accept: application/json",
        ]
        # 添加 Venera 认证头部
        auth = self._auth_headers()
        for k, v in auth.items():
            h.extend(["-H", f"{k}: {v}"])
        if extra:
            for k, v in extra.items():
                h.extend(["-H", f"{k}: {v}"])
        return h
    
    def _curl(self, method, path, params=None, data=None, timeout=30):
        """核心方法 — 通过 subprocess 调用 Windows curl.exe"""
        if not _HAS_CURL:
            raise Exception("需要 Windows 原生 curl.exe (C:\\Windows\\System32\\curl.exe)")
        
        with self._lock:
            self._rate()
            
            url = f"{self.base_url}{path}"
            cmd = [_CURL_EXE, "--noproxy", "*", "-s", "-w", "\n%{http_code}",
                   "--connect-timeout", str(min(8, timeout))]  # 连接超时缩短到8秒
            
            if params:
                qs = urllib.parse.urlencode(params)
                url = f"{url}?{qs}"
            
            extra_h = {}
            if data is not None:
                cmd.append("-X")
                cmd.append(method if method != "GET" else "POST")
                extra_h["Content-Type"] = "application/x-www-form-urlencoded;charset=utf-8"
                if isinstance(data, dict):
                    body = urllib.parse.urlencode(data)
                else:
                    body = str(data)
                cmd.extend(["-d", body])
            
            cmd.extend(self._curl_headers(extra_h))
            cmd.append(url)
            
            try:
                # 【v1.6】统一走 _curl_run：直连失败自动切代理，代理失败再切回直连，
                #   并按 URL 记住可用链路，避免每次都重复失败开销。
                ok, resp_body, http_code = _curl_run(cmd, url, timeout=timeout, want_http=True)
                if not ok:
                    host = urllib.parse.urlparse(url).netloc
                    raise Exception(f"连接失败: {host} 不可达\n(可尝试切换 API 域名)")

                if not resp_body:
                    raise Exception(f"Empty response body (HTTP {http_code})")

                # 快速检测非 JSON 响应 (HTML/纯文本页面)
                stripped = resp_body.lstrip()
                if stripped.startswith(("<", "{%", "<!")):
                    # 域名返回了 HTML 页面（404 页面/WAF 拦截/首页）
                    # 截取前 150 字符用于错误提示
                    preview = resp_body[:150].replace("\n", " ").strip()
                    raise _HtmlResponseError(f"HTML response (HTTP {http_code}): {preview}")

                d = json.loads(resp_body)
                if not isinstance(d, dict):
                    raise Exception(f"API 返回异常: {resp_body[:300]}")
                code = d.get("code")
                if code is not None and code != 200:
                    if code == 210:
                        raise _RateLimitError("该域名已限制访问，请切换其他 API 域名或等待 1 小时后重试")
                    raise Exception(f"API code={code}: {d.get('message') or d.get('detail', 'request failed')}")
                
                results = d.get("results", d)
                if results is None:
                    return {}
                return results
                
            except json.JSONDecodeError:
                raise Exception(f"Invalid JSON: {resp_body[:200]}")
            except subprocess.TimeoutExpired:
                raise Exception("Request timeout")
            except Exception:
                raise
    
    def get(self, path, **kw):
        return self._curl("GET", path, **kw)

    def post(self, path, **kw):
        return self._curl("POST", path, **kw)

    # ---- 代理容错 ----
    # 本机若配置了本地代理（127.0.0.1:7897 之类），代理挂掉时 requests
    # 会超时或 TLS 握手失败，而 curl 不受影响 → 表现为"某些域名加载不出来"。
    # 这里做一次"代理失败 → 直接连接"的兜底。
    _direct_session = None

    @classmethod
    def _get_direct_session(cls):
        """不使用任何代理的 Session（绕过系统 http_proxy 环境变量）"""
        if cls._direct_session is None:
            s = requests.Session()
            s.trust_env = False          # 忽略 HTTP_PROXY/HTTPS_PROXY 环境变量
            s.headers.update({
                'User-Agent': UA,
                'Accept': 'application/json',
                'Connection': 'keep-alive',
            })
            cls._direct_session = s
        return cls._direct_session

    @staticmethod
    def _is_proxy_error(exc):
        """判断异常是否由代理/连接层引起（值得直连重试）"""
        name = type(exc).__name__
        if name in ('ProxyError', 'ConnectTimeout', 'ReadTimeout', 'ConnectionError',
                    'SSLError', 'Timeout', 'ReadTimeoutError', 'ConnectTimeoutError',
                    'ProtocolError', 'NewConnectionError', 'MaxRetryError'):
            return True
        msg = str(exc).lower()
        return ('proxy' in msg or 'timed out' in msg or 'handshake' in msg
                or 'connection refused' in msg or 'reset by peer' in msg)

    def _session_get(self, url, params=None, timeout=12):
        """使用 requests.Session 发送 GET 请求（绕过 curl.exe 的 TLS 指纹检测）。
        返回解析后的 JSON dict，失败时返回 None 或抛出异常。

        【v1.6 稳定性】加入：
        - 最小请求间隔（限流），避免高频请求触发服务端风控
        - 网络类异常自动重试（指数退避）；业务错误（210/403/code!=200）不重试
        - 熔断：连续风控达阈值后暂停一段时间，避免把封禁打得更死
        """
        auth = self._auth_headers()
        h = {'User-Agent': UA, 'Accept': 'application/json'}
        h.update(auth)
        # Referer 与移动端保持一致（部分站点缺失时拒绝）
        h.setdefault('Referer', 'https://www.copy20.com/')

        last_exc = None
        for attempt in range(3):        # 最多 3 次（1 次原始 + 2 次重试）
            if attempt:
                # 指数退避：0.4s / 0.8s
                time.sleep(0.4 * (2 ** (attempt - 1)))
            self._rate()               # 限流：保证请求间隔
            try:
                try:
                    r = self._session.get(url, params=params, headers=h, timeout=timeout)
                except Exception as e:
                    # 代理/连接层异常 → 绕过代理直连重试一次
                    if not API._is_proxy_error(e):
                        raise
                    r = API._get_direct_session().get(
                        url, params=params, headers=h, timeout=timeout)
                if r.status_code == 200:
                    data = r.json()
                    code = data.get("code") if isinstance(data, dict) else None
                    if code and code != 200:
                        if code == 210:
                            self._note_rate_limit()
                            raise _RateLimitError(f"Session 210 on {url[:60]}")
                        return None
                    self._clear_rate_limit()
                    results = data.get("results", data) if isinstance(data, dict) else data
                    return results
                elif r.status_code == 210:
                    self._note_rate_limit()
                    raise _RateLimitError(f"Session 210 on {url[:60]}")
                elif r.status_code in (403, 429):
                    # 明确被拒 → 不重试
                    return None
                # 5xx 等 → 继续重试
                last_exc = RuntimeError(f"HTTP {r.status_code}")
            except (_RateLimitError, _HtmlResponseError):
                raise
            except Exception as e:
                last_exc = e
        return None
    
    # ================================================================
    # mangacopy.com 数据源（与拷贝漫画同源，网页 SSR 提供题材与列表）
    # ================================================================
    MC_SITE = "https://www.mangacopy.com"

    _MC_THEMES_CACHE = None
    _MC_THEMES_LOCK = threading.Lock()
    _MC_THEMES_LOADING = False

    @staticmethod
    def _html_unescape(s):
        """HTML 实体反转义（&#x27; &#39; &amp; 等）"""
        if not s:
            return ""
        return (s.replace("&#x27;", "'").replace("&#39;", "'")
                 .replace("&#x2F;", "/").replace("&#x3D;", "=")
                 .replace("&quot;", '"').replace("&lt;", "<")
                 .replace("&gt;", ">").replace("&nbsp;", " ")
                 .replace("&amp;", "&"))

    @staticmethod
    def _py_literal_to_json(s):
        """Python 字面量 → 标准 JSON（mangacopy 的 list 属性是单引号 repr）。
        实测数据不含双引号与反斜杠，因此逐字符扫描把字符串定界符换成双引号即可。"""
        if not s:
            return None
        out = []
        in_str = False
        quote = ''
        i = 0
        n = len(s)
        while i < n:
            ch = s[i]
            if not in_str:
                if ch == "'" or ch == '"':
                    in_str = True
                    quote = ch
                    out.append('"')
                else:
                    out.append(ch)
            else:
                if ch == '\\':
                    if i + 1 < n:
                        nx = s[i + 1]
                        if nx == "'":
                            out.append("'")
                        else:
                            out.append(ch)
                            out.append(nx)
                        i += 2
                        continue
                    out.append(ch)
                elif ch == quote:
                    in_str = False
                    out.append('"')
                else:
                    out.append(ch)
            i += 1
        if in_str:
            return None
        return ''.join(out)

    def mangacopy_themes(self):
        """获取 mangacopy 题材清单（返回当前已知部分，可能为空）。

        【v1.6】题材来源有两处：
          1) 官方 API /h5/filterIndex/comic/tags —— 快但只有 20 个
          2) 网页 /filter —— 完整 64 个，但该页在部分网络下很慢/不稳定
        两者都放在后台线程里跑，本方法立即返回已有缓存，
        加载完成后调用方可通过 mangacopy_themes_ready() 轮询刷新 UI。
        """
        with API._MC_THEMES_LOCK:
            if API._MC_THEMES_CACHE:
                return API._MC_THEMES_CACHE

        # 启动一次后台加载（多线程调用时只启动一次）
        with API._MC_THEMES_LOCK:
            if API._MC_THEMES_LOADING:
                return []
            API._MC_THEMES_LOADING = True

        def worker():
            try:
                items = []
                seen = set()

                def add(name, pw):
                    if not pw or pw in seen:
                        return
                    seen.add(pw)
                    items.append({"name": (name or pw).strip(), "path_word": pw})

                # ---- 1) 官方 API（快、稳，但只有 20 个）----
                try:
                    r = self._mangacopy_api_tags()
                    for t in (r.get("theme") or []):
                        if isinstance(t, dict):
                            add(t.get("name", ""), t.get("path_word", ""))
                except Exception:
                    pass
                if items:
                    with API._MC_THEMES_LOCK:
                        API._MC_THEMES_CACHE = list(items)

                # ---- 2) 网页 /filter（补齐到 64 个）----
                html = self._fetch_html(f"{API.MC_SITE}/filter", timeout=8)
                if html:
                    for m in re.finditer(r'href="/comics\?theme=([a-z0-9_]+)"[^>]*>\s*([^<]{1,20})\s*<',
                                         html):
                        add(m.group(2), m.group(1))
                if items:
                    with API._MC_THEMES_LOCK:
                        API._MC_THEMES_CACHE = list(items)
            finally:
                with API._MC_THEMES_LOCK:
                    API._MC_THEMES_LOADING = False

        try:
            threading.Thread(target=worker, daemon=True).start()
        except Exception:
            with API._MC_THEMES_LOCK:
                API._MC_THEMES_LOADING = False
        return []

    def mangacopy_themes_ready(self):
        """后台题材加载是否已完成（用于 UI 轮询刷新）。"""
        with API._MC_THEMES_LOCK:
            return not API._MC_THEMES_LOADING

    def _mangacopy_api_tags(self):
        """mangacopy 官方 API 题材清单 /h5/filterIndex/comic/tags?type=1

        走 requests.Session（复用连接）而非 curl 子进程 —— 题材是 GUI 首屏
        需要的数据，curl 每次冷启动 + TLS 握手要 3~5 秒，Session 只要 1 秒内。
        """
        url = "https://api.mangacopy.com/api/v3/h5/filterIndex/comic/tags?type=1"
        headers = {
            "User-Agent": UA,
            "Accept": "application/json",
            "platform": "1",
            "version": "2025.08.15",
            "region": "1",
        }
        data = self._mc_api_json(url, {"type": "1"}, headers)
        if data is None:
            return {}
        results = data.get("results", data)
        return results if isinstance(results, dict) else {}

    def mangacopy_browse(self, theme="", ordering="", offset=0):
        """mangacopy 分类浏览。

        【v1.6】优先走 mangacopy 官方 Web API（api.mangacopy.com/api/v3/comics），
        支持 limit/offset/theme/ordering 完整分页与筛选；
        失败时回退到网页 SSR（/comics 页面把数据放在
        <div class="exemptComic-box" total="N" list="[...]">，但只给首页 50 条）。
        返回 {"list": [...], "total": N}
        """
        # ---- 优先：官方 Web API（分页正确）----
        # 站点偶发 TLS/风控失败，最多重试 3 次，全部失败才走 SSR 回退
        api_err = None
        for attempt in range(3):
            try:
                r = self._mangacopy_api_comics(theme=theme, ordering=ordering, offset=offset)
                if r and r.get("list"):
                    return r
                # 返回空列表是合法结果（末页越界），不重试
                if r is not None:
                    return r
            except Exception as e:
                api_err = e
                if attempt < 2:
                    time.sleep(0.5 * (attempt + 1))

        # ---- 回退：网页 SSR（仅首页 50 条，不支持翻页）----
        if offset > 0:
            # SSR 拿不到第 2 页以后的数据，返回空列表而不是错误地重复第 1 页
            return {"list": [], "total": 0}
        url = f"{API.MC_SITE}/comics?"
        if theme:
            url += f"theme={theme}&"
        if ordering:
            url += f"ordering={ordering}"
        html = self._fetch_html(url, timeout=18)
        if not html:
            return {"list": [], "total": 0}
        m = re.search(r'exemptComic-box([^>]*)', html)
        if not m:
            return {"list": [], "total": 0}
        attrs = m.group(1)
        total = 0
        mt = re.search(r'total="(\d+)"', attrs)
        if mt:
            try:
                total = int(mt.group(1))
            except Exception:
                total = 0
        ml = re.search(r'list="([^"]+)"', attrs)
        if not ml:
            return {"list": [], "total": total}
        raw = API._html_unescape(ml.group(1))
        js = API._py_literal_to_json(raw)
        if not js:
            return {"list": [], "total": total}
        try:
            arr = json.loads(js)
        except Exception:
            return {"list": [], "total": total}
        out = []
        for c in arr:
            if not isinstance(c, dict):
                continue
            name = c.get("name", "")
            pw = c.get("path_word", "")
            if not name or not pw:
                continue
            au = c.get("author")
            if isinstance(au, list):
                au = " / ".join([a.get("name", "") for a in au if isinstance(a, dict)])
            out.append({
                "name": name,
                "path_word": pw,
                "cover": c.get("cover", ""),
                "author": au if isinstance(au, str) else "",
                "status": str(c.get("status", "")),
                "popular": c.get("popular", 0) or 0,
                "brief": "",
            })
        # SSR 只有首页数据（offset 已在上面拦截），不做切片
        return {"list": out, "total": total}

    def _mangacopy_api_comics(self, theme="", ordering="", offset=0, limit=50):
        """通过 mangacopy 官方 Web API 取分类列表（支持完整分页/筛选）。

        端点: https://api.mangacopy.com/api/v3/comics
        参数: limit / offset / theme / ordering
        返回 {"list": [...], "total": N}

        【v1.6】优先走 requests.Session（复用连接，避免 curl 每次冷启动+TLS 握手），
        失败再回退 curl。
        """
        url = "https://api.mangacopy.com/api/v3/comics"
        params = {"limit": limit, "offset": offset}
        if theme:
            params["theme"] = theme
        if ordering:
            params["ordering"] = ordering
        headers = {
            "User-Agent": UA,
            "Accept": "application/json",
            "platform": "1",
            "version": "2025.08.15",
            "region": "1",
        }

        data = self._mc_api_json(url, params, headers)
        if data is None:
            # 回退：curl 路径
            saved = self.base_url
            saved_platform = self.platform
            saved_app_ver = self.app_ver
            try:
                self.base_url = "https://api.mangacopy.com/api/v3"
                self.platform = "1"
                self.app_ver = "3.0.6"
                r = self.get("/comics", params=params, timeout=20)
            finally:
                self.base_url = saved
                self.platform = saved_platform
                self.app_ver = saved_app_ver
            if not isinstance(r, dict):
                return {"list": [], "total": 0}
            results = r.get("results", r)
            if not isinstance(results, dict):
                return {"list": [], "total": 0}
            return self._mc_comics_to_list(results)

        results = data.get("results", data)
        if not isinstance(results, dict):
            return {"list": [], "total": 0}
        return self._mc_comics_to_list(results)

    @staticmethod
    def _mc_comics_to_list(results):
        """mangacopy API results → 统一列表结构"""
        total = results.get("total", 0) or 0
        out = []
        for c in (results.get("list") or []):
            if not isinstance(c, dict):
                continue
            name = c.get("name", "")
            pw = c.get("path_word", "")
            if not name or not pw:
                continue
            au = c.get("author")
            if isinstance(au, list):
                au = " / ".join([a.get("name", "") for a in au if isinstance(a, dict)])
            elif isinstance(au, dict):
                au = au.get("name", "")
            out.append({
                "name": name,
                "path_word": pw,
                "cover": c.get("cover", "") or "",
                "author": au if isinstance(au, str) else "",
                "status": str(c.get("status", "")),
                "popular": c.get("popular", 0) or 0,
                "brief": "",
            })
        return {"list": out, "total": total}

    @staticmethod
    def _mc_api_json(url, params, headers):
        """GET mangacopy API 并解析 JSON（代理优先 → 直连），失败返回 None。

        使用共享 Session（keep-alive）复用 TLS 连接，避免每次冷启动。
        """
        sess = API._mc_session()
        last = None
        for attempt in range(2):
            if attempt:
                time.sleep(0.4 * attempt)
            try:
                # 连接+读取总超时收紧到 8 秒，避免代理链路卡死时长时间无响应
                r = sess.get(url, params=params, headers=headers, timeout=(4, 8))
                if r.status_code == 200 and r.text:
                    data = r.json()
                    if isinstance(data, dict) and data.get("code") == 200:
                        return data
                    continue
            except Exception as e:
                last = e
                continue
        try:
            r = API._get_direct_session().get(url, params=params, headers=headers, timeout=(4, 10))
            if r.status_code == 200 and r.text:
                data = r.json()
                if isinstance(data, dict) and data.get("code") == 200:
                    return data
        except Exception as e:
            last = e
        return None

    _mc_sess = None

    @classmethod
    def _mc_session(cls):
        """mangacopy API 专用 Session（keep-alive，读取环境代理）"""
        if cls._mc_sess is None:
            s = requests.Session()
            s.headers.update({
                "User-Agent": UA,
                "Accept": "application/json",
                "Connection": "keep-alive",
            })
            cls._mc_sess = s
        return cls._mc_sess

    def _fetch_html(self, url, timeout=15):
        """抓取网页 HTML（带浏览器 UA）。

        【v1.6 稳定性】mangacopy.com 存在间歇性 TLS 握手失败
        （SSLError / ConnectionReset），单次请求失败会导致解析出 0 条数据。
        这里改为：代理链路重试 3 次（指数退避）→ 直连链路重试 2 次，
        任何一次拿到 200 正文即返回。"""
        headers = {
            "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                          "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
            "Accept": "text/html,application/xhtml+xml",
            "Accept-Language": "zh-CN,zh;q=0.9",
        }
        # 第一次：走代理（requests 默认读取 HTTP_PROXY/HTTPS_PROXY 环境变量）
        for attempt in range(3):
            try:
                r = requests.get(url, headers=headers, timeout=timeout)
                if r.status_code == 200 and r.text:
                    return r.text
            except Exception as e:
                if not API._is_proxy_error(e):
                    break
            if attempt < 2:
                time.sleep(0.5 * (2 ** attempt))
        # 第二次：绕过代理直连
        for attempt in range(2):
            try:
                r = API._get_direct_session().get(url, headers=headers, timeout=timeout)
                if r.status_code == 200 and r.text:
                    return r.text
            except Exception:
                pass
            if attempt < 1:
                time.sleep(0.4)
        return None

    # ---- endpoints ----
    def login(self, user, pwd):
        """登录 — 根据平台类型使用不同认证方案。
        Web API (platform=1): 固定盐值 1729，简单 Form 格式（参考 copymanga-downloader）
        App API (platform=3): Venera 风格：随机盐值 + \\n + authorization=Token+"""
        from urllib.parse import quote
        
        if self._is_web_api:
            # Web API 登录：固定盐值 1729，标准 form-urlencoded
            SALT = 1729
            pwd_b64 = base64.b64encode(f"{pwd}-{SALT}".encode('utf-8')).decode()
            body = f"username={quote(user)}&password={quote(pwd_b64)}&salt={SALT}"
        else:
            # App API (Venera) 登录：随机盐值 + \\n + Token+
            salt = random.randint(1000, 9999)
            pwd_b64 = base64.b64encode(f"{pwd}-{salt}".encode('utf-8')).decode()
            # 注意：password 后带换行符 \\n（与 venera-app 一致的格式），且 authorization body param 为 Token+
            body = f"username={quote(user)}&password={quote(pwd_b64)}%0A&salt={salt}&authorization=Token+"
        
        r = self.post("/login", data=body)
        self.token = r.get("token", "")
        return r
    
    def register(self, user, pwd):
        """注册新账号（密码原文 + source=freeSite）"""
        return self.post("/register", data={
            "username": user, "password": pwd, "source": "freeSite"})
    
    def profile(self):
        return self.get("/member/info")
    
    def search(self, q, off=0, q_type="", **kw):
        return self.get("/search/comic", params={
            "q": q, "q_type": q_type, "limit": PAGE_SIZE, "offset": off}, **kw)
    
    def newest(self, off=0):
        """最新漫画 - 先试主域名 /comics，失败则回退到其他域名或 homeIndex"""
        r = self._fallback_get("/comics", params={
            "limit": PAGE_SIZE, "offset": off, "ordering": "-datetime_updated"})
        if not r.get("list") and off == 0:
            try:
                hi = self.get("/h5/homeIndex")
                # 从 homeIndex 提取推荐和排行榜数据合并
                recs = hi.get("recComics", {}).get("list", [])
                ranks_d = hi.get("rankDayComics", {}).get("list", [])
                ranks_w = hi.get("rankWeekComics", {}).get("list", [])
                ranks_m = hi.get("rankMonthComics", {}).get("list", [])
                finish = hi.get("finishComics", {}).get("list", [])
                # 提取所有 comic 对象，去重
                seen = set()
                combined = []
                for item in recs + ranks_d + ranks_w + ranks_m + finish:
                    c = item.get("comic", item)
                    pw = c.get("path_word", "")
                    if pw and pw not in seen:
                        seen.add(pw)
                        combined.append(c)
                        if len(combined) >= PAGE_SIZE:
                            break
                if combined:
                    return {"list": combined, "total": len(combined), "limit": PAGE_SIZE, "offset": off}
            except Exception:
                pass
        return r
    
    def recs(self, off=0):
        return self.get("/recs", params={
            "pos": "3200102", "limit": PAGE_SIZE, "offset": off})
    
    # ---- 排行榜（男频/女频）----
    _RANK_BLOCK_RE = re.compile(r'<li class="col-4">(.*?)</li>', re.S)
    _RANK_PW_RE = re.compile(r'<a href="/comic/([A-Za-z0-9]+)"')
    _RANK_NAME_RE = re.compile(r'<p class="threeLines" title="([^"]*)"')
    _RANK_COVER_RE = re.compile(r'data-src="([^"]+)"')
    _RANK_AUTHOR_RE = re.compile(r'作者：\s*<a href="/author/[^"]*"[^>]*>([^<]*)</a>')
    _RANK_HOT_RE = re.compile(r'flameIcon[^>]*></span>\s*([0-9.]+[WM]?)')

    RANK_HOSTS = ("https://www.copy20.com", "https://copy20.com",
                  "https://www.2026copy.com", "https://www.copy4000.com")
    # 最近一次成功的镜像（进程内共享，下次直接优先用它）
    _rank_host_ok = None

    def ranks_html(self, channel="male", table="day"):
        """从网页排行榜抓取（API 不区分频道时的唯一可靠来源）。
        与网页一致：/rank?type=male|female&table=day|week|month。
        优化：4 个镜像**并行**抓取，谁先成功用谁；成功的镜像会被记住，下次优先。"""
        if not _HAS_CURL:
            return []
        hosts = list(self.RANK_HOSTS)
        pref = API._rank_host_ok
        if pref in hosts:
            hosts.remove(pref)
            hosts.insert(0, pref)

        def fetch(host):
            url = f"{host}/rank?type={channel}&table={table}"
            try:
                cmd = [_CURL_EXE, "-s", "-L", "--max-time", "8",
                       "-H", f"User-Agent: {UA}", "-H", "Accept: text/html", url]
                out = subprocess.run(cmd, capture_output=True, text=True,
                                     encoding="utf-8", errors="replace", timeout=12,
                                     creationflags=subprocess.CREATE_NO_WINDOW).stdout
            except Exception:
                return None, ""
            if out and 'class="col-4"' in out:
                return host, out
            return None, ""

        html = ""
        winner = None
        ex = ThreadPoolExecutor(max_workers=len(hosts))
        try:
            futs = [ex.submit(fetch, h) for h in hosts]
            for fut in as_completed(futs):
                try:
                    host, body = fut.result()
                except Exception:
                    continue
                if body:
                    winner, html = host, body
                    ex.shutdown(wait=False, cancel_futures=True)
                    break
        finally:
            try:
                ex.shutdown(wait=False)
            except Exception:
                pass
        if winner:
            API._rank_host_ok = winner
        if not html or 'class="col-4"' not in html:
            return []
        items = []
        for block in self._RANK_BLOCK_RE.findall(html):
            m_pw = self._RANK_PW_RE.search(block)
            m_nm = self._RANK_NAME_RE.search(block)
            if not (m_pw and m_nm):
                continue
            cover = ""
            m_cv = self._RANK_COVER_RE.search(block)
            if m_cv:
                cover = m_cv.group(1)
            author = ""
            m_au = self._RANK_AUTHOR_RE.search(block)
            if m_au:
                author = m_au.group(1).strip()
            hot = 0
            m_ht = self._RANK_HOT_RE.search(block)
            if m_ht:
                hv = m_ht.group(1)
                try:
                    if hv.endswith("W"):
                        hot = int(float(hv[:-1]) * 10000)
                    elif hv.endswith("M"):
                        hot = int(float(hv[:-1]) * 1000000)
                    else:
                        hot = int(float(hv))
                except Exception:
                    hot = 0
            items.append({"name": m_nm.group(1).strip(), "path_word": m_pw.group(1),
                          "cover": cover,
                          "author": [{"name": author}] if author else [],
                          "popular": hot, "_rank_source": "web"})
        return items

    def ranks(self, dt="day", off=0, channel="male"):
        """排行榜：channel=male/female，dt=day/week/month。

        说明：官方 /ranks 接口不区分男女频（type 参数被忽略），且多域名回退会
        逐个等待超时（曾导致切换要 20s+）。因此首页直接走**并行网页镜像**，
        既准确又快；翻页时才用接口。"""
        ch = "female" if str(channel).lower() in ("female", "f", "2", "女", "女频") else "male"
        if off == 0:
            return {"list": self.ranks_html(ch, dt), "total": 50, "offset": 0}
        try:
            return self._fallback_get("/ranks", params={
                "date_type": dt, "limit": PAGE_SIZE, "offset": off,
                "_update": "true", "type": ch})
        except Exception:
            return {"list": [], "total": 50, "offset": off}
    
    def tags(self):
        return self.get("/h5/filterIndex/comic/tags", params={"type": "1"})
    
    def comics(self, off=0, ordering="-datetime_updated", theme="", top=""):
        p = {"limit": PAGE_SIZE, "offset": off, "ordering": ordering}
        if theme: p["theme"] = theme
        if top:   p["top"] = top
        return self._fallback_get("/comics", params=p)
    
    def favorites(self, off=0, ordering="-datetime_updated"):
        return self._fallback_get("/member/collect/comics", params={
            "limit": PAGE_SIZE, "offset": off, "free_type": 1,
            "ordering": ordering})
    
    def _fallback_get(self, path, params=None, data=None, method="get", _timeout=30):
        """Session 优先 → curl 回退 → 多域名自动切换。
        对 HTML 响应/210 限流静默跳过。
        若 enable_fallback=False，仅使用当前选中的主域名。"""
        if not self.enable_fallback:
            return self._request(method, path, params, data, self.base_url, _timeout=_timeout)

        errors = []
        last_result = None

        # 构建完整 URL 列表（主域名 + 备用）
        all_urls = [(self.base_url, self.base_url)]
        for fb_url in _FALLBACK_BASE_URLS:
            if fb_url != self.base_url:
                all_urls.append((fb_url, fb_url))

        for base_url, url_base in all_urls:
            full_path = f"{url_base}{path}"

            # --- 快速路径: requests.Session (绕过 curl TLS 指纹检测) ---
            try:
                r = self._session_get(full_path, params=params, timeout=_timeout)
                if r is not None and self._is_valid_result(r, path):
                    return r
                if r is not None:
                    last_result = r
            except (_RateLimitError, _HtmlResponseError):
                pass
            except Exception:
                pass

            # --- 回退: curl (Schannel TLS) ---
            try:
                r = self._request(method, path, params, data, base_url, _timeout=_timeout)
                if self._is_valid_result(r, path):
                    return r
                last_result = r
            except (_HtmlResponseError, _RateLimitError):
                pass
            except Exception as e:
                host = urllib.parse.urlparse(base_url).netloc
                errors.append(f"{host}: {e}")

        # 所有域名都失败或有无效结果
        if last_result is not None:
            return last_result

        if errors:
            summary = "; ".join(err.split("\n")[0] for err in errors[:3])
            if len(errors) > 3:
                summary += f" ... (共 {len(errors)} 个域名失败)"
            raise Exception(f"所有 API 域名均无法获取数据:\n{summary}")
        raise Exception("无可用 API 域名")

    def _request(self, method, path, params, data, base_url, _timeout=30):
        """在指定 base_url 上执行请求 (不修改 self.base_url)"""
        saved = self.base_url
        self.base_url = base_url
        try:
            return self.get(path, params=params, timeout=_timeout) if method == "get" else self.post(path, data=data, timeout=_timeout)
        finally:
            self.base_url = saved
    
    @staticmethod
    def _is_valid_result(r, path):
        """判断结果是否有效 (非空/非null)"""
        if not isinstance(r, dict):
            return False
        # comic2 endpoint: results should not be null
        if "comic2" in path:
            return r.get("results") is not None
        # chapters / comics / comic endpoints: list should not be empty
        if any(k in path for k in ("chapters", "comics", "/comic/")):
            # try 'results.list' structure first
            results = r.get("results", r)
            if isinstance(results, dict):
                lst = results.get("list", [])
                return len(lst) > 0
            return False
        # general fallback
        return r.get("results") is not None or len(r.get("list", [])) > 0
    
    def comic_detail(self, path_word):
        """获取漫画详情 — Session 优先（避免 curl 被 210/封禁），失败回退 curl。
        同时尝试 comic2 和 comic 端点。"""
        for ep in ("comic2", "comic"):
            url = f"{self.base_url}/{ep}/{path_word}"
            # --- 快速路径: requests.Session ---
            try:
                r = self._session_get(url, params={"in_mainland": "true"}, timeout=12)
                if r is not None and isinstance(r, dict) and r.get("comic"):
                    return r
            except (_RateLimitError, _HtmlResponseError):
                pass
            except Exception:
                pass

            # --- 回退: _fallback_get (curl) ---
            try:
                extra_params = {"in_mainland": "true"}
                if ep == "comic2":
                    # App API 风格参数（仅对实际 App API 域名有效）
                    if not self._is_web_api:
                        extra_params["platform"] = "3"
                r = self._fallback_get(f"/{ep}/{path_word}", params=extra_params)
                if r and isinstance(r, dict) and r.get("comic"):
                    return r
            except Exception:
                continue
        return {}

    def chapters(self, path_word, group_path="default", off=0):
        """获取章节列表 — Session 优先"""
        url = f"{self.base_url}/comic/{path_word}/group/{group_path}/chapters"
        params = {"limit": 500, "offset": off, "in_mainland": "true"}

        # --- 快速路径: requests.Session ---
        try:
            r = self._session_get(url, params=params, timeout=12)
            if r is not None and isinstance(r, dict):
                return r
        except (_RateLimitError, _HtmlResponseError):
            pass
        except Exception:
            pass

        # --- 回退: _fallback_get (curl) ---
        return self._fallback_get(f"/comic/{path_word}/group/{group_path}/chapters",
                        params=params)
    
    def chapter_content(self, path_word, uuid):
        """获取章节图片列表。先试 Session（快），失败回退 curl。
        同时支持 Web API (platform=1) 和 App API (platform=3) 认证"""
        # 构建认证头
        auth = self._auth_headers()
        h = {'User-Agent': UA, 'Accept': 'application/json'}
        h.update(auth)

        for ver in ("chapter2", "chapter"):
            url = f"{self.base_url}/comic/{path_word}/{ver}/{uuid}"
            
            # --- 快速路径: requests.Session ---
            try:
                r = self._session.get(url, params={"in_mainland": "true"},
                                     headers=h, timeout=12)
                if r.status_code == 200:
                    data = r.json()
                    results = data.get("results", data)
                    ch = results.get("chapter", results) if isinstance(results, dict) else {}
                    if ch and isinstance(ch, dict) and ch.get("contents"):
                        return ch
                elif r.status_code == 210:
                    # 210 = 客户端被封，curl 也会被拦截，直接跳过 Session 回退
                    raise _RateLimitError("Session 210")
            except _RateLimitError:
                # 被封了，尝试下一种 endpoint 版本
                continue
            except Exception:
                pass  # Session 其他错误，回退 curl

            # --- 回退: curl (带域名自动回退) ---
            try:
                r = self._fallback_get(f"/comic/{path_word}/{ver}/{uuid}",
                            params={"in_mainland": "true"},
                            _timeout=10)
                ch = r.get("chapter", r)
                if ch and isinstance(ch, dict) and ch.get("contents"):
                    return ch
            except _RateLimitError:
                continue  # 当前域名被封，尝试下一个版本
            except Exception:
                continue
        return {}


# ============================================================
# 打开的章节列表窗口注册表（用于下载完成后实时刷新缺页/已下载状态）
# ============================================================
_OPEN_DETAIL_WINDOWS = []

def register_detail_window(win):
    """注册一个打开的 DetailWindow（章节列表），供下载完成后统一通知刷新。"""
    if win not in _OPEN_DETAIL_WINDOWS:
        _OPEN_DETAIL_WINDOWS.append(win)

def unregister_detail_window(win):
    """窗口关闭时注销。"""
    if win in _OPEN_DETAIL_WINDOWS:
        try:
            _OPEN_DETAIL_WINDOWS.remove(win)
        except ValueError:
            pass

def refresh_open_detail_windows():
    """通知所有仍处于打开状态的章节列表窗口重新渲染状态列（缺页/已下载/未下载）。
    下载过程中（节流）与全部下载完成后都会调用，实现缺页状态的实时更新。"""
    for win in list(_OPEN_DETAIL_WINDOWS):
        try:
            if win.winfo_exists():
                win.after(0, win.refresh_status)
        except Exception:
            try:
                _OPEN_DETAIL_WINDOWS.remove(win)
            except Exception:
                pass


# ============================================================
# Detail Window (popup) - uses ONLY pack geometry manager
# ============================================================
class DetailWindow(tk.Toplevel):
    def __init__(self, master, api, comic, loader, add_dl, download_dir="",
                 reader_mode=None, reader_zoom=None, on_reader_change=None,
                 remote_chapters=None, on_status_sync=None):
        super().__init__(master)
        # 注册到全局窗口表，下载完成/进度变化时会收到刷新通知
        register_detail_window(self)
        self.api = api
        self.comic = comic
        self.loader = loader
        self.add_dl = add_dl
        self.download_dir = download_dir
        self.chapters_data = []
        # 远程章节数据（含 size 字段，用于缺页检测——与主界面共用同一数据源）
        self.remote_chapters = remote_chapters or []
        self._manifest = {}  # pre-loaded manifest {ch_name: {expected, actual, status}}
        # 阅读器全局设置 + 父窗口回调（在线/本地阅读器统一同步）
        self._reader_mode_init = reader_mode
        self._reader_zoom_init = reader_zoom
        self._on_reader_change = on_reader_change
        # 【补丁24】章节状态同步回调：_render 检测完每章状态后调用，
        # 把已下载/缺页/未下载信息回传给主界面 local_comics 数据源
        self._on_status_sync = on_status_sync
        self.title(f"{comic.get('name', '??')} - 章节列表")
        self.geometry("720x640")
        self.minsize(600, 480)
        self.resizable(True, True)
        self.transient(master)

        # ---- Header ----
        hf = ttk.Frame(self, padding=10)
        hf.pack(fill=tk.X)
        # 本地收藏按钮（右上角，不依赖登录）
        try:
            self._fav_btn = ttk.Button(
                hf, width=11,
                text="⭐ 已收藏" if is_local_fav(comic) else "☆ 收藏",
                command=self._toggle_fav)
            self._fav_btn.pack(side=tk.RIGHT, anchor=tk.N, padx=(8, 0))
        except Exception:
            self._fav_btn = None
        name = comic.get("name", "??"); author = field_list(comic, "author")
        ttk.Label(hf, text=name, font=("Microsoft YaHei UI", 13, "bold")).pack(anchor=tk.W)
        ttk.Label(hf, text=f"作者：{author}", foreground="#666").pack(anchor=tk.W)

        # 别名
        alias = comic.get("alias", "")
        if isinstance(alias, list):
            alias_text = ", ".join(str(a) for a in alias[:3] if a)
        elif isinstance(alias, str) and alias:
            alias_text = alias
        else:
            alias_text = ""
        if alias_text:
            ttk.Label(hf, text=f"别名：{alias_text}", foreground="#00695c",
                     font=("Microsoft YaHei UI", 8)).pack(anchor=tk.W)

        # 状态 / 热度 / 题材 信息行
        info_row = ttk.Frame(hf)
        info_row.pack(anchor=tk.W, pady=(4, 0))
        # 状态
        ser = comic.get("serialize_complete", comic.get("serializeComplete", None))
        if ser is not None:
            try: st_text = "已完结" if int(ser) == 1 else "连载中"
            except: st_text = ""
        else:
            st = comic.get("status", None)
            if isinstance(st, list) and st:
                st_text = str(st[0].get("label", str(st[0]))) if isinstance(st[0], dict) else str(st[0])
            elif isinstance(st, (int, str)):
                sv = int(st) if isinstance(st, int) else (int(st) if st.isdigit() else -1)
                st_text = "已完结" if sv == 1 else ("连载中" if sv == 0 else str(st))
            else:
                st_text = ""
        # 热度
        popular = comic.get("popular", comic.get("hot_num", comic.get("hot_hit", 0)))
        if isinstance(popular, (int, float)) and popular > 0:
            hot_text = f"{popular / 10000:.1f}W" if popular >= 10000 else f"{int(popular)}"
        elif isinstance(popular, str) and popular:
            hot_text = popular
        else:
            hot_text = ""
        # 题材
        types_raw = comic.get("types") or comic.get("theme") or comic.get("tag") or []
        if isinstance(types_raw, list):
            tags = [t.get("name", t) if isinstance(t, dict) else str(t) for t in types_raw[:4] if t]
            types_text = ", ".join(tags)
        elif isinstance(types_raw, str):
            types_text = types_raw
        else:
            types_text = ""

        parts = []
        if st_text:
            parts.append(f"状态：{st_text}")
        if hot_text:
            parts.append(f"🔥 {hot_text}")
        if types_text:
            parts.append(f"🏷 {types_text}")
        if parts:
            ttk.Label(info_row, text="  |  ".join(parts), foreground="#555",
                     font=("Microsoft YaHei UI", 9)).pack(anchor=tk.W)

        # ---- Toolbar: selection buttons + DOWNLOAD button + status ----
        sf = ttk.Frame(self, padding=(10, 6))
        sf.pack(fill=tk.X)
        ttk.Button(sf, text="全选", command=self._sel_all, width=10).pack(side=tk.LEFT, padx=(0, 4))
        ttk.Button(sf, text="取消", command=self._sel_none, width=8).pack(side=tk.LEFT, padx=2)
        ttk.Button(sf, text="反选", command=self._sel_inv, width=6).pack(side=tk.LEFT, padx=2)
        # separator
        ttk.Separator(sf, orient=tk.VERTICAL).pack(side=tk.LEFT, fill=tk.Y, padx=8)
        # === 手动刷新信息按钮 ===
        self.btn_refresh = ttk.Button(sf, text="🔄 刷新信息", command=self._refresh_meta_manual, width=12)
        self.btn_refresh.pack(side=tk.LEFT, padx=2)
        # === DOWNLOAD BUTTON - prominent position ===
        self.btn_dl = ttk.Button(sf, text=">> 下载选中章节",
                                 command=self._do_download, width=24)
        self.btn_dl.pack(side=tk.LEFT, padx=4)
        # selected count label
        self.lbl_sel = ttk.Label(sf, text="已选: 0", foreground="#1976d2",
                                  font=("Microsoft YaHei UI", 9, "bold"))
        self.lbl_sel.pack(side=tk.LEFT, padx=(8, 0))
        # status on right
        self.lbl_status = ttk.Label(sf, text="正在加载章节...", foreground="#1976d2")
        self.lbl_status.pack(side=tk.RIGHT)

        # ---- Chapter Treeview ----
        tree_container = ttk.Frame(self)
        tree_container.pack(fill=tk.BOTH, expand=True, padx=10, pady=(0, 6))
        tree_container.rowconfigure(0, weight=1)
        tree_container.columnconfigure(0, weight=1)

        cols = ("#", "章节名", "分组", "状态")
        self.ch_tree = ttk.Treeview(tree_container, columns=cols, show="headings",
                                    selectmode="extended", height=24)
        self.ch_tree.heading("#", text="#")
        self.ch_tree.column("#", width=45, anchor=tk.CENTER)
        self.ch_tree.heading("章节名", text="章节名")
        self.ch_tree.column("章节名", width=380, anchor=tk.W)
        self.ch_tree.heading("分组", text="分组")
        self.ch_tree.column("分组", width=100, anchor=tk.CENTER)
        self.ch_tree.heading("状态", text="本地/状态")
        self.ch_tree.column("状态", width=130, anchor=tk.CENTER)

        vsb = ttk.Scrollbar(tree_container, orient=tk.VERTICAL, command=self.ch_tree.yview)
        hsb = ttk.Scrollbar(tree_container, orient=tk.HORIZONTAL, command=self.ch_tree.xview)
        self.ch_tree.configure(yscrollcommand=vsb.set, xscrollcommand=hsb.set)

        self.ch_tree.grid(row=0, column=0, sticky="nsew")
        vsb.grid(row=0, column=1, sticky="ns")
        hsb.grid(row=1, column=0, sticky="ew")

        # tags: 已下载/缺页/未下载/未匹配
        self.ch_tree.tag_configure("complete", foreground="#2e7d32",
                                   font=("Microsoft YaHei UI", 9))
        self.ch_tree.tag_configure("incomplete", foreground="#e65100",
                                   font=("Microsoft YaHei UI", 9, "bold"))
        self.ch_tree.tag_configure("missing", foreground="#999",
                                   font=("Microsoft YaHei UI", 9))
        self.ch_tree.tag_configure("unknown", foreground="#1976d2",
                                   font=("Microsoft YaHei UI", 9))

        # bind selection change to update counter
        self.ch_tree.bind("<<TreeviewSelect>>", self._on_sel_change)
        # bind right-click for context menu
        self.ch_tree.bind("<Button-3>", self._on_right_click)
        # bind double-click to open reader
        self.ch_tree.bind("<Double-1>", self._on_double_click)
        # 【v169】拖拽框选：按住左键上下拖动，连选起始行到当前行的整段
        self._drag_anchor = None
        self.ch_tree.bind("<Button-1>", self._on_drag_start, add="+")
        self.ch_tree.bind("<B1-Motion>", self._on_drag_move, add="+")

        # ---- Bottom hint bar ----
        hint_bar = ttk.Frame(self, padding=(10, 4))
        hint_bar.pack(fill=tk.X)
        ttk.Label(hint_bar,
                  text="[提示] 单击选择 · Ctrl 多选 · Shift 连选（已下载章节也可选中→覆盖重下） · 右键批量操作 · 双击阅读",
                  foreground="#888", font=("Microsoft YaHei UI", 9)).pack(side=tk.LEFT)

        self._load()

    def _on_drag_start(self, event):
        """记录拖拽框选起点行（列头/空白区域忽略）"""
        try:
            row = self.ch_tree.identify_row(event.y)
            region = self.ch_tree.identify_region(event.x, event.y)
            self._drag_anchor = row if (row and region == "cell") else None
        except Exception:
            self._drag_anchor = None

    def _on_drag_move(self, event):
        """拖拽过程中实时连选 [起点行, 当前行]（含已下载章节）"""
        if not self._drag_anchor:
            return
        try:
            cur = self.ch_tree.identify_row(event.y)
            if not cur:
                return
            children = list(self.ch_tree.get_children())
            i1 = children.index(self._drag_anchor)
            i2 = children.index(cur)
            lo, hi = (i1, i2) if i1 <= i2 else (i2, i1)
            self.ch_tree.selection_set(children[lo:hi + 1])
        except (ValueError, IndexError):
            pass

    def _toggle_fav(self):
        """本地收藏 / 取消收藏（写 ~/.copymanga_local_favs.json）"""
        try:
            now = toggle_local_fav(self.comic)
            if getattr(self, "_fav_btn", None) is not None:
                self._fav_btn.config(text="⭐ 已收藏" if now else "☆ 收藏")
        except Exception:
            pass

    def _on_sel_change(self, event):
        """更新已选计数。
        【v169】不再自动剔除「已下载」章节——允许框选/连选已下载章节做批量覆盖下载。"""
        sel = self.ch_tree.selection()
        n = len(sel)
        n_done = sum(1 for iid in sel
                     if "complete" in (self.ch_tree.item(iid, "tags") or ()))
        if n_done:
            self.lbl_sel.config(text=f"已选: {n}（{n_done} 章将覆盖）",
                                foreground="#e65100")
            self.btn_dl.config(text=f">> 覆盖下载选中 ({n})")
        else:
            self.lbl_sel.config(text=f"已选: {n}", foreground="#1976d2")
            self.btn_dl.config(text=">> 下载选中章节")

    # ---- Selection methods ----
    def _sel_all(self):
        """全选（包含已下载章节，用于批量覆盖下载）"""
        children = self.ch_tree.get_children()
        if children:
            self.ch_tree.selection_set(*children)
            self.lbl_sel.config(text=f"已选: {len(children)}")
            self._on_sel_change(None)

    def _sel_none(self):
        children = self.ch_tree.get_children()
        if children:
            self.ch_tree.selection_remove(*children)
            self.lbl_sel.config(text="已选: 0")

    def _sel_inv(self):
        """反选（全量取反，含已下载章节）"""
        all_iids = list(self.ch_tree.get_children())
        cur = set(self.ch_tree.selection())
        new_sel = [iid for iid in all_iids if iid not in cur]
        if cur:
            self.ch_tree.selection_remove(*cur)
        if new_sel:
            self.ch_tree.selection_set(*new_sel)
        self._on_sel_change(None)

    # ---- Load chapters ----
    def _refresh_meta_manual(self):
        """手动刷新元数据按钮回调：重新触发 API+HTML 抓取，更新头部信息。"""
        self.btn_refresh.config(state=tk.DISABLED, text="🔄 刷新中...")
        self._show_status("正在刷新信息...", "#1976d2")
        # 重置关键字段强制重新查询
        for k in ("status", "alias", "author", "types", "popular", "datetime_updated"):
            if k in self.comic:
                # 不删除已有数据，但 worker 会再次查询覆盖
                pass
        # 重新触发 _load 的数据获取部分（跳过章节加载）
        pw = self.comic.get("path_word", "")
        if not pw:
            self.btn_refresh.config(state=tk.NORMAL, text="🔄 刷新信息")
            return
        def refresher():
            import time as _t
            try:
                _t0 = _t.strftime("%H:%M:%S")
                # HTML 抓取（API 可能慢或失败）
                _web = _scrape_comic_meta_from_web(pw)
                if isinstance(_web, dict) and any(_web.values()):
                    if _web.get("status") and not _extract_status_from_comic_obj(self.comic):
                        v = _web["status"]
                        self.comic["serialize_complete"] = 1 if "完" in v else 0
                        self.comic["status"] = v
                    if _web.get("author") and not self.comic.get("author"):
                        self.comic["author"] = _web["author"]
                    if _web.get("alias") and not self.comic.get("alias"):
                        self.comic["alias"] = _web["alias"]
                    if _web.get("types") and not (self.comic.get("types") or self.comic.get("theme") or self.comic.get("tag")):
                        self.comic["types"] = _web["types"]
                    if _web.get("popular"):
                        existing_pop = self.comic.get("popular", self.comic.get("hot_num", 0))
                        if not existing_pop:
                            try:
                                _pv = _web["popular"]
                                if _pv.endswith(("W", "w")):
                                    self.comic["popular"] = int(float(_pv[:-1]) * 10000)
                                else:
                                    self.comic["popular"] = int(float(_pv))
                            except: pass
                    if _web.get("updated") and not self.comic.get("datetime_updated"):
                        self.comic["datetime_updated"] = _web["updated"]
                # 同步到独立元数据缓存（不污染下载目录）
                if self.comic.get("name"):
                    _status_str = _extract_status_from_comic_obj(self.comic)
                    if not _status_str: _status_str = "-"
                    _upd_raw = (self.comic.get("datetime_updated", "") or
                                self.comic.get("updated_at", "") or
                                self.comic.get("updated", "") or
                                self.comic.get("last_update", ""))
                    _pop_raw = self.comic.get("popular", self.comic.get("hot_num", 0))
                    _types_raw = self.comic.get("types") or self.comic.get("theme") or self.comic.get("tag") or []
                    _alias_raw = self.comic.get("alias", "")
                    _author_raw = self.comic.get("author", "")
                    _types_list = [t.get("name", t) if isinstance(t, dict) else str(t)
                                   for t in _types_raw[:4] if t] if isinstance(_types_raw, list) else []
                    _alias_str = ", ".join(_alias_raw[:3]) if isinstance(_alias_raw, list) else (str(_alias_raw) if _alias_raw else "")
                    if isinstance(_author_raw, list):
                        _author_str = ", ".join((a.get("name","") if isinstance(a,dict) else str(a)) for a in _author_raw[:3] if a)
                    elif isinstance(_author_raw, dict):
                        _author_str = _author_raw.get("name", "")
                    else:
                        _author_str = str(_author_raw) if _author_raw else ""
                    _pop_str = str(int(_pop_raw)) if isinstance(_pop_raw, (int, float)) and _pop_raw > 0 else ""
                    _upd_str = str(_upd_raw)[:10] if _upd_raw and str(_upd_raw) not in ("", "0", "None") else ""
                    try:
                        # 1. 写入独立元数据缓存目录（不创建下载文件夹）
                        _save_comic_meta_cache(self.comic.get("name", ""), {
                            "status": _status_str, "types": _types_list,
                            "alias": _alias_str, "author": _author_str,
                            "popular": _pop_str, "updated": _upd_str,
                        })
                        # 2. 仅当漫画已在下载目录时才写 download manifest（保持原有下载追踪功能）
                        if self.download_dir:
                            _comic_dir = os.path.join(self.download_dir, self.comic.get("name"))
                            if os.path.isdir(_comic_dir):
                                _save_dm_manifest(self.download_dir, self.comic.get("name"),
                                                 self._manifest if isinstance(self._manifest, dict) else {},
                                                 comic_status=_status_str, comic_types=_types_list,
                                                 comic_alias=_alias_str, comic_author=_author_str,
                                                 comic_popular=_pop_str, comic_updated=_upd_str)
                    except: pass
                # 刷新头部 + 状态提示
                try:
                    self.after(0, lambda t=_t0: (
                        self._refresh_header(),
                        self._show_status(f"已刷新于 {t}", "#2e7d32"),
                        self.btn_refresh.config(state=tk.NORMAL, text="🔄 刷新信息")))
                except RuntimeError:
                    pass
            except Exception as e:
                try:
                    self.after(0, lambda e=e: (
                        self._show_status(f"刷新失败: {e}", "#d32f2f"),
                        self.btn_refresh.config(state=tk.NORMAL, text="🔄 刷新信息")))
                except RuntimeError:
                    pass
        threading.Thread(target=refresher, daemon=True).start()

    def _load(self):
        pw = self.comic.get("path_word", "")
        if not pw:
            self._show_status("缺少 path_word", "#d32f2f")
            return
        self._show_status("加载中...", "#1976d2")
        self.btn_dl.config(state=tk.DISABLED)

        # 先从本地 manifest 读缓存元数据（即使 API 失败也能显示）
        if self.download_dir and self.comic.get("name"):
            try:
                _man = _load_dm_manifest(self.download_dir, self.comic.get("name"))
                if isinstance(_man, dict):
                    for mk, cv in (("comic_status", "status_label"),
                                   ("comic_types", "types"),
                                   ("comic_alias", "alias"),
                                   ("comic_author", "author"),
                                   ("comic_popular", "popular"),
                                   ("comic_updated", "updated_at")):
                        if mk in _man and _man[mk] not in (None, "", []):
                            if cv not in self.comic or not self.comic.get(cv):
                                self.comic[cv] = _man[mk]
                    # 同步连载状态位
                    if _man.get("comic_status") in ("连载中", "已完结"):
                        self.comic["serialize_complete"] = 1 if _man["comic_status"] == "已完结" else 0
                    try:
                        self.after(0, self._refresh_header)
                    except RuntimeError:
                        pass
            except Exception:
                pass

        def worker():
            # ===== 第 1 步：调用 comic_detail API =====
            _api_ok = False
            try:
                detail = self.api.comic_detail(pw)
                if detail and isinstance(detail, dict):
                    co = detail.get("comic", detail) if isinstance(detail.get("comic"), dict) else detail
                    if isinstance(co, dict):
                        _api_ok = True
                        # 合并到 self.comic
                        for meta_key in ("serialize_complete", "serializeComplete", "status",
                                         "types", "theme", "tag", "popular", "hot_num",
                                         "hot_hit", "alias", "description", "cover"):
                            if meta_key in co and meta_key not in self.comic:
                                self.comic[meta_key] = co[meta_key]
                        if co.get("name"): self.comic["name"] = co["name"]
                        if co.get("author"): self.comic["author"] = co["author"]
            except Exception:
                pass

            # ===== 第 2 步：HTML 网页抓取（永远执行，API 成功也作为补充）=====
            try:
                _web = _scrape_comic_meta_from_web(pw)
                if isinstance(_web, dict) and any(_web.values()):
                    # 状态 → serialize_complete
                    if _web.get("status"):
                        v = _web["status"]
                        if not _extract_status_from_comic_obj(self.comic):
                            self.comic["serialize_complete"] = 1 if "完" in v else 0
                            self.comic["status"] = v  # 也直接存 status 字段
                    # 作者
                    if _web.get("author") and not self.comic.get("author"):
                        self.comic["author"] = _web["author"]
                    # 别名
                    if _web.get("alias") and not self.comic.get("alias"):
                        self.comic["alias"] = _web["alias"]
                    # 题材
                    if _web.get("types") and not (self.comic.get("types") or self.comic.get("theme") or self.comic.get("tag")):
                        self.comic["types"] = _web["types"]
                    # 热度（转换 "1067.6W" → 数字）
                    if _web.get("popular"):
                        existing_pop = self.comic.get("popular", self.comic.get("hot_num", 0))
                        if not existing_pop or existing_pop == 0:
                            _pv = _web["popular"]
                            try:
                                if _pv.endswith(("W", "w")):
                                    self.comic["popular"] = int(float(_pv[:-1]) * 10000)
                                else:
                                    self.comic["popular"] = int(float(_pv))
                            except Exception:
                                pass
                    # 最后更新
                    if _web.get("updated"):
                        existing_upd = (self.comic.get("datetime_updated", "") or
                                        self.comic.get("updated_at", "") or
                                        self.comic.get("updated", ""))
                        if not existing_upd:
                            self.comic["datetime_updated"] = _web["updated"]
            except Exception:
                pass

            # ===== 第 3 步：保存到 manifest =====
            if self.download_dir and self.comic.get("name"):
                try:
                    _status_str = _extract_status_from_comic_obj(self.comic)
                    if not _status_str: _status_str = "-"
                    _upd_raw = (self.comic.get("datetime_updated", "") or
                                self.comic.get("updated_at", "") or
                                self.comic.get("updated", "") or
                                self.comic.get("last_update", ""))
                    _pop_raw = self.comic.get("popular", self.comic.get("hot_num", self.comic.get("hot_hit", 0)))
                    _types_raw = self.comic.get("types") or self.comic.get("theme") or self.comic.get("tag") or []
                    _alias_raw = self.comic.get("alias", "")
                    _author_raw = self.comic.get("author", "")
                    _types_list = []
                    if isinstance(_types_raw, list):
                        _types_list = [t.get("name", t) if isinstance(t, dict) else str(t) for t in _types_raw[:4] if t]
                    elif isinstance(_types_raw, str):
                        _types_list = [t.strip() for t in _types_raw.split(",") if t.strip()]
                    _alias_str = ", ".join(_alias_raw[:3]) if isinstance(_alias_raw, list) else (str(_alias_raw) if _alias_raw else "")
                    if isinstance(_author_raw, list):
                        _author_str = ", ".join((a.get("name","") if isinstance(a,dict) else str(a)) for a in _author_raw[:3] if a)
                    elif isinstance(_author_raw, dict):
                        _author_str = _author_raw.get("name", "")
                    else:
                        _author_str = str(_author_raw) if _author_raw else ""
                    _pop_str = str(int(_pop_raw)) if isinstance(_pop_raw, (int, float)) and _pop_raw > 0 else ""
                    _upd_str = str(_upd_raw)[:10] if _upd_raw and str(_upd_raw) not in ("", "0", "None") else ""
                    # 1. 写入独立元数据缓存目录（不创建下载文件夹）
                    _save_comic_meta_cache(self.comic.get("name", ""), {
                        "status": _status_str, "types": _types_list,
                        "alias": _alias_str, "author": _author_str,
                        "popular": _pop_str, "updated": _upd_str,
                    })
                    # 2. 仅当漫画已在下载目录时才写 download manifest
                    if self.download_dir:
                        _comic_dir = os.path.join(self.download_dir, self.comic.get("name"))
                        if os.path.isdir(_comic_dir):
                            _save_dm_manifest(self.download_dir, self.comic.get("name"),
                                             self._manifest if isinstance(self._manifest, dict) else {},
                                             comic_status=_status_str, comic_types=_types_list,
                                             comic_alias=_alias_str, comic_author=_author_str,
                                             comic_popular=_pop_str, comic_updated=_upd_str)
                except Exception:
                    pass

            # ===== 第 4 步：刷新头部显示 =====
            try:
                self.after(0, self._refresh_header)
            except RuntimeError:
                pass

            # ===== 第 5 步：加载章节列表 =====
            if not _api_ok:
                # API 完全失败（可能服务器升级）
                try:
                    self.after(0, lambda: self._show_status(
                        "此 API 不支援详情查询（已尝试网页兜底）", "#d32f2f"))
                except RuntimeError:
                    pass
                return

            # 重新获取 detail 用于加载章节列表
            detail = self.api.comic_detail(pw)
            if not detail or not isinstance(detail, dict):
                return

            groups = detail.get("groups", {})
            if not groups:
                # 兜底: Web API 返回 {comic: {groups: ...}} 结构
                comic_obj = detail.get("comic", {})
                if isinstance(comic_obj, dict):
                    groups = comic_obj.get("groups", {}) or {}
            if not groups:
                groups = {"default": {"path_word": "default", "name": "default"}}
            all_chs = []
            for gk, gv in groups.items():
                gp = gv.get("path_word", gk) if isinstance(gv, dict) else gk
                gn = gv.get("name", gk) if isinstance(gv, dict) else gk
                ch_result = self.api.chapters(pw, gp)
                if not isinstance(ch_result, dict):
                    raise Exception(f"章节接口返回异常 (API: {self.api.base_url}): {repr(ch_result)[:200]}")
                chs = ch_result.get("list", [])
                if not chs:
                    continue
                for ch in chs:
                    ch["_group_name"] = gn
                all_chs.extend(chs)
            self.chapters_data = all_chs
            try:
                self.after(0, self._render)
            except RuntimeError:
                pass
            except Exception as e:
                try:
                    self.after(0, lambda e=e: self._show_status(str(e), "#d32f2f"))
                except RuntimeError:
                    pass

        threading.Thread(target=worker, daemon=True).start()

    def _refresh_header(self):
        """用 comic_detail 返回的完整数据刷新头部信息"""
        # 查找头部框架中的信息行
        for child in self.winfo_children():
            if isinstance(child, ttk.Frame):
                hf = child
                break
        else:
            return
        # hf 的子组件: name label(0), author label(1), alias label(2), info_row(3)
        kids = hf.winfo_children()
        comic = self.comic

        # ---- 更新作者标签 (kids[1]) ----
        if len(kids) >= 2:
            author_lbl = kids[1]
            author = comic.get("author", "")
            if isinstance(author, list):
                author_text = ", ".join(
                    (a.get("name", "") if isinstance(a, dict) else str(a)) for a in author[:3] if a
                )
            elif isinstance(author, dict):
                author_text = author.get("name", "")
            else:
                author_text = str(author) if author else ""
            author_lbl.config(text=f"作者：{author_text}" if author_text else "作者：")

        # ---- 更新别名标签 (kids[2]) ----
        if len(kids) >= 3:
            alias_lbl = kids[2]
            alias = comic.get("alias", "")
            if isinstance(alias, list):
                alias_text = ", ".join(str(a) for a in alias[:3] if a)
            elif isinstance(alias, str) and alias:
                alias_text = alias
            else:
                alias_text = ""
            alias_lbl.config(text=f"别名：{alias_text}" if alias_text else "")

        # ---- 更新状态/热度/题材/更新行 (kids[3] = info_row) ----
        if len(kids) >= 4:
            info_row = kids[3]
            info_kids = info_row.winfo_children()
            if info_kids:
                lbl = info_kids[0]
                parts = []
                # 状态（使用统一辅助函数）
                st_text = _extract_status_from_comic_obj(comic)
                if st_text:
                    parts.append(f"状态：{st_text}")
                # 热度
                popular = comic.get("popular", comic.get("hot_num", comic.get("hot_hit", 0)))
                if isinstance(popular, (int, float)) and popular > 0:
                    hot_text = f"{popular / 10000:.1f}W" if popular >= 10000 else f"{int(popular)}"
                    parts.append(f"🔥 {hot_text}")
                # 题材
                types_raw = comic.get("types") or comic.get("theme") or comic.get("tag") or []
                if isinstance(types_raw, list):
                    tags = [t.get("name", t) if isinstance(t, dict) else str(t) for t in types_raw[:4] if t]
                    types_text = ", ".join(tags)
                elif isinstance(types_raw, str):
                    types_text = types_raw
                else:
                    types_text = ""
                if types_text:
                    parts.append(f"🏷 {types_text}")
                # 最后更新
                updated = comic.get("updated_at", comic.get("updated", comic.get("last_update", "")))
                if updated and str(updated) not in ("", "0", "None"):
                    parts.append(f"🕒 {updated}")

                if parts:
                    lbl.config(text="  |  ".join(parts))
                else:
                    lbl.config(text="")

    def _show_status(self, msg, color="#666"):
        self.lbl_status.config(text=msg, foreground=color)

    def refresh_status(self):
        """下载完成/进度变化时重渲染状态列（缺页/已下载/未下载）。
        复用 _render 的统一算法（远程 size 对比本地图片数），与主界面一致。
        会保留当前选中项。"""
        try:
            # 记录当前选中章节索引，刷新后尽量恢复
            sel_idx = None
            try:
                sel = self.ch_tree.selection()
                if sel:
                    sel_idx = self.ch_tree.index(sel[0])
            except Exception:
                sel_idx = None
            self._render()
            if sel_idx is not None:
                try:
                    children = self.ch_tree.get_children()
                    if 0 <= sel_idx < len(children):
                        self.ch_tree.selection_set(children[sel_idx])
                        self.ch_tree.see(children[sel_idx])
                except Exception:
                    pass
        except Exception:
            pass

    def destroy(self):
        # 从全局窗口表注销，避免下载回调再引用已销毁窗口
        unregister_detail_window(self)
        super().destroy()

    def _render(self):
        for iid in self.ch_tree.get_children():
            self.ch_tree.delete(iid)
        n = len(self.chapters_data)
        if n == 0:
            self._show_status("未找到章节（漫画可能已锁定）", "#d32f2f")
            return

        comic_name = self.comic.get("name", "")
        _man = _load_dm_manifest(self.download_dir, comic_name)
        self._manifest = _man.get("chapters", {}) if isinstance(_man, dict) else {}

        # ===== 【v158】同步章节状态：只对"uuid 一致"的本地章节写 complete =====
        # 目录改名/分组变化后会出现同名但 uuid 不同的新章节；若仍按名字把旧文件夹
        # 标成 complete，新章节会被永久误判"已下载"。因此必须带 uuid 记录并校验。
        if self.download_dir and self._manifest is not None:
            try:
                _needs_save = False
                for ch in self.chapters_data:
                    if not isinstance(ch, dict):
                        continue
                    ch_name = ch.get("name", "?")
                    ch_uuid = ch.get("uuid", "")
                    rec = self._manifest.get(ch_name)
                    if isinstance(rec, dict):
                        # 已有记录但 uuid 对不上 → 目录变化后的新章节，不沿用旧 complete
                        rec_uuid = rec.get("uuid", "")
                        if ch_uuid and rec_uuid and rec_uuid != ch_uuid:
                            self._manifest.pop(ch_name, None)
                            _needs_save = True
                        continue
                    # 检查本地是否有此章节文件夹 + 图片
                    _folder = os.path.join(self.download_dir, comic_name, ch_name)
                    if os.path.isdir(_folder):
                        _cnt = _count_images(_folder)
                        if _cnt > 0:
                            # 本地有图片但 manifest 无记录 → 写入 complete（带当前 uuid）
                            self._manifest[ch_name] = {
                                "expected": _cnt, "actual": _cnt,
                                "status": "complete", "uuid": ch_uuid
                            }
                            _needs_save = True
                if _needs_save:
                    _save_dm_manifest(self.download_dir, comic_name, self._manifest)
            except Exception:
                pass

        total_complete = 0
        total_incomplete = 0
        total_unknown = 0  # 有本地文件但无远程 size 数据
        total_missing = 0  # 本地完全没有
        # 【v164】主循环里已对每个章节算过 local_count，缓存起来供末尾状态回写复用，
        # 避免回调里对 280 章重复做 O(n) 的 get_children() + 磁盘扫描导致卡死。
        ch_local_count_map = {}
        ch_state_map = {}

        # ===== 统一状态检测：用远程章节的 size 字段对比本地图片数（与主界面同一算法） =====
        remote_size_map = {}
        # 【v158】优先用本窗口刚从 API 拉取的最新章节目录（含最新 size/uuid）；
        # 主界面缓存的 remote_chapters 可能是目录变化前的旧数据，仅作离线兜底。
        _size_src = list(self.chapters_data or [])
        if not _size_src:
            _size_src = list(getattr(self, 'remote_chapters', []) or [])
        for rc in _size_src:
            if not isinstance(rc, dict):
                continue
            rn = rc.get("name", "")
            sz = rc.get("size", 0)
            if rn and isinstance(sz, int) and sz > 0:
                remote_size_map[rn] = sz
                grp = rc.get("_group_name", rc.get("_group", ""))
                if grp:
                    remote_size_map[f"{rn}({grp})"] = sz
        has_remote_size = bool(remote_size_map)

        for i, ch in enumerate(self.chapters_data):
            ch_name = ch.get("name", "?")
            grp_name = ch.get("_group_name", "") or ch.get("_group", "")
            local_count = 0  # 【v164】每章重置，供末尾状态回写复用（避免重复磁盘扫描）

            # 缺省值：未下载
            state_text = "❌ 未下载"
            state_tag = "missing"
            total_missing += 1
            ch_display = ch_name

            if has_remote_size:
                # === 统一算法：用 remote_chapters[].size 对比本地图片数（与主界面一致） ===
                exp = remote_size_map.get(ch_name, 0)
                if grp_name and not exp:
                    exp = remote_size_map.get(f"{ch_name}({grp_name})", 0)

                # 查找本地实际图片数（检查两种文件夹名）
                local_count = 0
                candidates = [ch_name]
                if grp_name:
                    candidates.append(f"{ch_name}({grp_name})")
                for folder_name in candidates:
                    fpath = os.path.join(self.download_dir, comic_name, folder_name)
                    if os.path.isdir(fpath):
                        local_count = _count_images(fpath)
                        if local_count > 0:
                            break

                # 【v158】目录身份校验：同名文件夹可能属于旧目录/旧分组的章节。
                # manifest 记录的 uuid 与当前远程 uuid 不一致 → 新章节，不能沿用旧文件判为已下载。
                ch_uuid = ch.get("uuid", "")
                _rec = self._manifest.get(ch_name)
                if not isinstance(_rec, dict) and grp_name:
                    _rec = self._manifest.get(f"{ch_name}({grp_name})")
                _rec_uuid = _rec.get("uuid", "") if isinstance(_rec, dict) else ""
                _uuid_changed = bool(ch_uuid and _rec_uuid and _rec_uuid != ch_uuid)

                if local_count > 0 and not _uuid_changed:
                    total_missing -= 1
                    if isinstance(exp, int) and exp > 0:
                        if local_count >= exp:
                            state_text = "✅ 已下载"
                            state_tag = "complete"
                            total_complete += 1
                        else:
                            deficit = exp - local_count
                            state_text = f"⚠️ 缺页 ({local_count}/{exp})"
                            state_tag = "incomplete"
                            total_incomplete += 1
                    else:
                        # 有图但无远程 size 数据 → 待确认
                        state_text = f"📦 本地{local_count}张"
                        state_tag = "unknown"
                        total_unknown += 1
                elif _uuid_changed:
                    state_text = "🔄 目录已更新"
                    state_tag = "missing"
                # else: 保持 "❌ 未下载"
            else:
                # === 无 remote_chapters 时回退到原有 manifest/扫描逻辑 ===
                status = _get_chapter_status(self.download_dir, comic_name, ch_name,
                                             group_name=grp_name, uuid=ch.get("uuid", ""))
                local_count = 0  # 【v164】保证所有分支都有值，供状态回写复用
                if status == "complete":
                    state_text = "✅ 已下载"
                    state_tag = "complete"
                    total_complete += 1
                    total_missing -= 1
                elif status == "incomplete":
                    rec = self._manifest.get(ch_name) or (
                        self._manifest.get(f"{ch_name}({grp_name})") if grp_name else None
                    ) or {}
                    actual = rec.get("actual", 0)
                    expected = rec.get("expected", 0)
                    deficit_text = ""
                    is_really_complete = False
                    if isinstance(expected, int) and expected > 0 and isinstance(actual, int):
                        diff = expected - actual
                        if diff <= 0:
                            is_really_complete = True
                        else:
                            deficit_text = f" 缺{diff}张"
                    elif isinstance(actual, int) and actual > 0:
                        deficit_text = f" 本地{actual}张"
                    if is_really_complete:
                        state_text = "✅ 已下载"
                        state_tag = "complete"
                        total_complete += 1
                        total_missing -= 1
                    else:
                        state_text = f"⚠️ 缺页{deficit_text.strip()}"
                        state_tag = "incomplete"
                        total_incomplete += 1
                        total_missing -= 1
                elif status == "unknown":
                    local_count = _count_images(os.path.join(self.download_dir, comic_name, ch_name))
                    if local_count == 0 and grp_name:
                        suffixed_dir = os.path.join(self.download_dir, comic_name, f"{ch_name}({grp_name})")
                        if os.path.isdir(suffixed_dir):
                            local_count = _count_images(suffixed_dir)
                    state_text = f"📦 本地{local_count}张"
                    state_tag = "unknown"
                    total_unknown += 1
                    total_missing -= 1

            # 【v164】缓存本章最终状态与本地图片数，供末尾回调直接复用
            ch_state_map[ch_name] = state_tag
            ch_local_count_map[ch_name] = local_count

            iid = self.ch_tree.insert("", tk.END, values=(
                i + 1,
                ch_display,
                grp_name,
                state_text
            ))
            self.ch_tree.item(iid, tags=(state_tag,))

        parts = [f"已加载 {n} 个章节"]
        if total_complete:
            parts.append(f"{total_complete} ✅已下载")
        if total_incomplete:
            parts.append(f"{total_incomplete} ⚠️缺页")
        if total_unknown:
            parts.append(f"{total_unknown} 📦待确认")
        if total_missing:
            parts.append(f"{total_missing} ❌未下载")
        self._show_status(" · ".join(parts), "#2e7d32")
        self.btn_dl.config(state=tk.NORMAL)

        # 【补丁24】回调通知主界面：把章节列表检测到的已下载/缺页/未下载状态
        # 同步回 local_comics 数据源，解决"打开在线详情后主界面不更新"的问题
        if self._on_status_sync:
            try:
                # 【v164】直接复用主循环已算好的状态与图片数缓存。
                # 旧实现在这里对每章调用 get_children()（O(n)）又重新 _count_images 扫盘，
                # 280 话时变成 O(n²) 树操作 + 280 次磁盘遍历，主线程直接卡死（未响应）。
                ch_status_map = {}  # {ch_name: {"local_count": N, "tag": "complete"|...}}
                for ch in self.chapters_data:
                    if not isinstance(ch, dict):
                        continue
                    cn = ch.get("name", "?")
                    ch_status_map[cn] = {
                        "local_count": ch_local_count_map.get(cn, 0),
                        "tag": ch_state_map.get(cn, "unknown"),
                    }

                self._on_status_sync({
                    "comic_name": self.comic.get("name", ""),
                    "total_complete": total_complete,
                    "total_incomplete": total_incomplete,
                    "total_missing": total_missing,
                    "total_unknown": total_unknown,
                    "total_chapters": n,
                    "chapter_status": ch_status_map,
                    # 【补丁27】回传 remote_chapters（含 size 字段）给主界面
                    # 确保主界面用同一份远程数据计算缺失/缺页
                    "remote_chapters": self.remote_chapters or self.chapters_data,
                })
            except Exception:
                pass

    def _on_right_click(self, event):
        """右键菜单：支持多选批量下载；已下载章节可覆盖重下。
        【v169】不再限定 complete/incomplete，所有章节都能右键操作。"""
        row = self.ch_tree.identify_row(event.y)
        if not row:
            return
        # 若右键的行不在当前选中集合里 → 先把它设为唯一选中
        sel = self.ch_tree.selection()
        if row not in sel:
            self.ch_tree.selection_set(row)
            sel = (row,)
        idx = self.ch_tree.index(row)
        ch = self.chapters_data[idx] if idx < len(self.chapters_data) else None

        menu = tk.Menu(self, tearoff=0)
        n = len(sel)
        # 多选 → 批量项
        if n > 1:
            n_done = sum(1 for iid in sel
                         if "complete" in (self.ch_tree.item(iid, "tags") or ()))
            label = f"⬇ 下载选中 {n} 章"
            if n_done:
                label += f"（{n_done} 章覆盖重下）"
            menu.add_command(label=label, command=self._do_download)
            menu.add_separator()
        if ch is not None:
            tags = self.ch_tree.item(row, "tags") or ()
            if "complete" in tags:
                menu.add_command(label="🔁 覆盖重新下载此章",
                                 command=lambda c=ch: self._force_download(c))
            else:
                menu.add_command(label="⬇ 下载此章",
                                 command=lambda c=ch: self._force_download(c))
            # 有本地图片则可本地阅读
            comic_name = self.comic.get("name", "")
            ch_name = ch.get("name", "")
            local_folder = os.path.join(self.download_dir, comic_name, ch_name)
            if os.path.isdir(local_folder):
                IMG_EXTS = (".webp", ".jpg", ".jpeg", ".png")
                try:
                    has_imgs = any(
                        f.lower().endswith(IMG_EXTS)
                        and os.path.isfile(os.path.join(local_folder, f))
                        for f in os.listdir(local_folder)
                    )
                except OSError:
                    has_imgs = False
                if has_imgs:
                    menu.add_command(label="📖 本地阅读",
                        command=lambda c=ch: self._open_local_reader(c))
        if n > 1:
            menu.add_separator()
            menu.add_command(label="取消选择", command=self._sel_none)
        menu.post(event.x_root, event.y_root)

    def _force_download(self, chapter):
        """Add chapter to download queue with force overwrite"""
        comic_name = self.comic.get("name", "??")
        pw = self.comic.get("path_word", "")
        self.add_dl(comic_name, pw, chapter, force=True)
        self.destroy()
        messagebox.showinfo("完成", f"已添加「{chapter.get('name','?')}」到覆盖下载队列")

    def _open_local_reader(self, chapter):
        """用阅读器打开本地已下载的章节"""
        comic_name = self.comic.get("name", "??")
        ch_name = chapter.get("name", "?")
        
        # 检查本地文件
        local_folder = os.path.join(self.download_dir, comic_name, ch_name)
        if not os.path.isdir(local_folder):
            messagebox.showinfo("提示", f"本地文件夹不存在:\n{local_folder}")
            return
        
        IMG_EXTS = (".webp", ".jpg", ".jpeg", ".png")
        has_imgs = any(
            f.lower().endswith(IMG_EXTS) and os.path.isfile(os.path.join(local_folder, f))
            for f in os.listdir(local_folder)
        )
        if not has_imgs:
            messagebox.showinfo("提示", "该目录下没有图片文件")
            return
        
        # 打开本地阅读器
        reader = MangaReader(self.master, self.api, self.comic,
                             self.chapters_data, 0, self.download_dir,
                             initial_mode=self._reader_mode_init,
                             initial_zoom=self._reader_zoom_init,
                             on_change=self._on_reader_change)
        reader.load_local_chapter(comic_name, ch_name, self.download_dir)
        reader.focus_set()

    def _on_double_click(self, event):
        """Double-click: open manga reader for selected chapter (online reading)"""
        try:
            row = self.ch_tree.identify_row(event.y)
            if not row:
                return
            idx = self.ch_tree.index(row)
            if idx < 0 or idx >= len(self.chapters_data):
                messagebox.showwarning("提示", "章节索引无效，请稍候重试")
                return

            ch = self.chapters_data[idx]
            ch_name = ch.get("name", f"第{idx+1}话")
            pw = self.comic.get("path_word", "")
            uuid = ch.get("uuid", "")

            # 数据完整性检查
            if not pw:
                messagebox.showwarning("提示", "该漫画缺少 path_word，无法在线阅读\n\n"
                                      "建议：尝试下载后本地阅读")
                return
            if not uuid:
                messagebox.showwarning("提示", f"章节「{ch_name}」缺少 UUID，无法获取图片\n\n"
                                      "可能原因：API 返回数据不完整，请尝试刷新详情页")
                return

            # Open reader with chapter at this index
            reader = MangaReader(self.master, self.api, self.comic,
                                 self.chapters_data, idx, self.download_dir,
                                 initial_mode=self._reader_mode_init,
                                 initial_zoom=self._reader_zoom_init,
                                 on_change=self._on_reader_change)
            reader._load_current_chapter()
            reader.focus_set()
        except Exception as e:
            messagebox.showerror("阅读器启动失败",
                                 f"打开在线阅读器时发生错误:\n\n{e}\n\n"
                                 "可能原因:\n"
                                 "• 网络连接异常\n"
                                 "• API 服务不可用\n"
                                 "• 章节数据加载不完整")

    def _do_download(self):
        """下载选中章节（含已下载章节 → 覆盖重新下载）。
        【v169】支持框选/Ctrl/Shift 连选已下载章节批量覆盖下载。"""
        sels = self.ch_tree.selection()
        if not sels:
            messagebox.showinfo("提示",
                "请先选择章节：\n"
                "• 单击单章 · Ctrl 点击多选 · Shift 连选\n"
                "• 或点「全选」——已下载章节同样可选中（会覆盖重下）")
            return
        comic_name = self.comic.get("name", "??")
        pw = self.comic.get("path_word", "")
        # 收集选中章节（按列表顺序）
        picked = []
        for iid in sorted(sels, key=lambda i: self.ch_tree.index(i)):
            idx = self.ch_tree.index(iid)
            if idx < len(self.chapters_data):
                tags = self.ch_tree.item(iid, "tags") or ()
                picked.append((self.chapters_data[idx], tags))
        if not picked:
            return
        n_complete = sum(1 for _, t in picked if "complete" in t)
        # 含已下载章节 → 二次确认（覆盖会清空旧图重下）
        if n_complete:
            if not messagebox.askyesno("覆盖下载确认",
                    f"选中的 {len(picked)} 章中有 {n_complete} 章已下载完成。\n\n"
                    "继续将对这些章节【覆盖重新下载】：\n"
                    "• 先清空旧图片，再按网页正确页序重下\n"
                    "• 可随时暂停/停止\n\n确定继续？"):
                return
        count = 0
        for ch, tags in picked:
            # complete/incomplete/missing 一律 force=True：
            # 覆盖旧图并按正确页序重写（complete 也需覆盖）
            _force = ("complete" in tags or "incomplete" in tags or "missing" in tags)
            kw = {"force": _force} if _force else {}
            self.add_dl(comic_name, pw, ch, **kw)
            count += 1
        self.destroy()
        if n_complete:
            messagebox.showinfo("完成",
                f"已添加 {count} 个章节到下载队列\n（其中 {n_complete} 章为覆盖重下）")
        else:
            messagebox.showinfo("完成", f"已添加 {count} 个章节到下载队列")


# ============================================================
# Local Detail Window — 本地漫画章节详情页
# ============================================================
class LocalDetailWindow(tk.Toplevel):
    """本地漫画章节详情页：列出所有已下载的章节，支持双击阅读 + 打包"""

    def __init__(self, master, download_dir, comic_name, local_chapters,
                 api=None, path_word="", add_dl=None,
                 reader_mode=None, reader_zoom=None, on_reader_change=None,
                 on_match_callback=None, remote_chapters=None,
                 on_status_sync=None):
        super().__init__(master)
        self.download_dir = download_dir
        self.comic_name = comic_name
        self.local_chapters = local_chapters
        self.api = api
        self.path_word = path_word
        self.add_dl = add_dl
        # 远程章节数据（含 size 字段，用于缺页检测——与主界面共用同一数据源）
        self.remote_chapters = remote_chapters or []
        # 【补丁24】章节状态同步回调：DetailWindow 检测完每章状态后调用此回调，
        # 把已下载/缺页/未下载信息回传给主界面 local_comics 数据源
        self._on_status_sync = on_status_sync
        # 阅读器全局设置 + 父窗口回调（同步持久化）
        self._reader_mode_init = reader_mode
        self._reader_zoom_init = reader_zoom
        self._on_reader_change = on_reader_change
        # 匹配回调：在线搜索成功后通知父窗口同步信息到 local_comics
        self._on_match_callback = on_match_callback
        self._btn_online = None  # _build_ui 中赋值
        self.pack_output_dir = ""
        self.pack_format = tk.StringVar(value="ZIP")
        self._pack_running = False
        self._pack_paused = False
        # 文件名模板: 可用 {chapter} {comic} {author} {index}
        self.pack_filename = tk.StringVar(value="{chapter}")

        # ===== 超分（Super-Resolution）状态 =====
        self.sr_output_dir = ""
        self.sr_scale = tk.IntVar(value=2)          # 默认 2x
        self.sr_backend = tk.StringVar(value="pil")  # 后端: pil / realesrgan
        self.sr_gpu_id = tk.IntVar(value=0)          # GPU 序号（realesrgan 时生效）
        self.sr_gpu_name = tk.StringVar(value="")     # GPU 显示名称（下拉选择用）
        self._sr_running = False
        self._sr_paused = False
        # 超分后打包格式
        self.sr_pack_format = tk.StringVar(value="ZIP")

        # 加载持久化的打包设置
        try:
            if os.path.exists(CONFIG_FILE):
                with open(CONFIG_FILE, "r", encoding="utf-8") as _f:
                    _pc = json.load(_f)
                self.pack_output_dir = _pc.get("pack_output_dir", "")
                self.pack_format.set(_pc.get("pack_format", "ZIP"))
                self.pack_filename.set(_pc.get("pack_filename", "{chapter}"))
                # 超分设置
                self.sr_output_dir = _pc.get("sr_output_dir", "")
                self.sr_scale.set(_pc.get("sr_scale", 2))
                # 兼容旧版: sr_device(auto/gpu/cpu) → sr_backend(pil/realesrgan)
                _backend = _pc.get("sr_backend", "pil")
                if "sr_backend" not in _pc:
                    _old_dev = _pc.get("sr_device", "auto")
                    _backend = {"auto": "realesrgan", "gpu": "realesrgan",
                                "cpu": "pil"}.get(_old_dev, "pil")
                self.sr_backend.set(_backend if _backend in ("pil", "realesrgan") else "pil")
                self.sr_gpu_id.set(_pc.get("sr_gpu_id", 0))
                self.sr_pack_format.set(_pc.get("sr_pack_format", "ZIP"))
        except Exception:
            pass

        self.title(f"本地漫画 - {comic_name}")
        self.geometry("880x720")
        self.resizable(True, True)
        self.minsize(720, 600)
        self._build_ui()
        self._load_metadata()
        self._load_chapters()
        # UI 创建后，同步持久化的打包/超分目录标签
        if self.pack_output_dir:
            try:
                self.lbl_pack_dir.config(text=self.pack_output_dir, foreground="#333")
            except Exception:
                pass
        if self.sr_output_dir:
            try:
                self.lbl_sr_dir.config(text=self.sr_output_dir, foreground="#333")
            except Exception:
                pass

    def _build_ui(self):
        f = tk.Frame(self)
        f.pack(fill=tk.BOTH, expand=True, padx=10, pady=10)
        f.rowconfigure(4, weight=1)
        f.columnconfigure(0, weight=1)

        info = tk.Frame(f)
        info.grid(row=0, column=0, sticky="ew", pady=(0, 8))

        tk.Label(info, text=self.comic_name, font=("Microsoft YaHei UI", 14, "bold")).pack(side=tk.LEFT)
        tk.Label(info, text=f"  已下载 {len(self.local_chapters)} 话", font=("", 10), foreground="#666").pack(side=tk.LEFT, padx=(8, 0))

        # 始终显示「打开在线详情」按钮（未匹配时点击会自动搜索匹配）
        self._btn_online = ttk.Button(info, text="打开在线详情", command=self._open_online)
        self._btn_online.pack(side=tk.RIGHT)

        # 元数据信息行（别名/作者/状态/热度/题材/更新）
        self.meta_frame = tk.Frame(f)
        self.meta_frame.grid(row=1, column=0, sticky="ew", pady=(0, 6))
        self.lbl_meta = tk.Label(self.meta_frame, text="", font=("Microsoft YaHei UI", 9),
                                 foreground="#555", anchor=tk.W, justify=tk.LEFT)
        self.lbl_meta.pack(side=tk.LEFT, fill=tk.X)

        # 打包工具栏
        pack_bar = ttk.LabelFrame(f, text="打包工具", padding=6)
        pack_bar.grid(row=2, column=0, sticky="ew", pady=(0, 6))

        # 行1：格式选择 + 输出目录
        row1 = ttk.Frame(pack_bar)
        row1.pack(fill=tk.X, pady=(0, 4))
        ttk.Label(row1, text="格式:").pack(side=tk.LEFT, padx=(0, 4))
        for fmt in ("ZIP", "CBZ", "EPUB"):
            ttk.Radiobutton(row1, text=fmt, variable=self.pack_format,
                            value=fmt, command=self._save_pack_settings).pack(side=tk.LEFT, padx=2)
        ttk.Label(row1, text="  输出:").pack(side=tk.LEFT, padx=(12, 4))
        self.lbl_pack_dir = ttk.Label(row1, text="(未选择)", foreground="#888", width=25)
        self.lbl_pack_dir.pack(side=tk.LEFT, padx=(0, 4))
        ttk.Button(row1, text="选择目录", command=self._pick_pack_dir, width=8).pack(side=tk.LEFT, padx=2)

        # 行1.5：文件名模板
        row1b = ttk.Frame(pack_bar)
        row1b.pack(fill=tk.X, pady=(0, 4))
        ttk.Label(row1b, text="文件名:").pack(side=tk.LEFT, padx=(0, 4))
        self.entry_pack_name = ttk.Entry(row1b, textvariable=self.pack_filename, width=30)
        self.entry_pack_name.pack(side=tk.LEFT, padx=(0, 4))
        self.entry_pack_name.bind("<FocusOut>", lambda e: self._save_pack_settings())
        ttk.Label(row1b, text="可用: {chapter}={章节名}  {comic}={漫画名}  {index}={序号}",
                  foreground="#888", font=("", 8)).pack(side=tk.LEFT, padx=(4, 0))
        # 预设模版按钮
        for lbl, tmpl in [("章节名", "{chapter}"), ("漫画-章节", "{comic}-{chapter}"),
                          ("序号.章节", "{index}.{chapter}")]:
            ttk.Button(row1b, text=lbl, width=8,
                       command=lambda t=tmpl: (self.pack_filename.set(t),
                                               self._save_pack_settings())).pack(side=tk.LEFT, padx=1)

        # 行2：操作按钮 + 进度
        row2 = ttk.Frame(pack_bar)
        row2.pack(fill=tk.X)
        ttk.Button(row2, text="全选", command=self._select_all, width=8).pack(side=tk.LEFT, padx=2)
        ttk.Button(row2, text="反选", command=self._select_none, width=8).pack(side=tk.LEFT, padx=2)
        self.btn_pack = ttk.Button(row2, text="📦 打包选中", command=self._start_pack, width=12)
        self.btn_pack.pack(side=tk.LEFT, padx=6)
        self.btn_pack_pause = ttk.Button(row2, text="⏸ 暂停", command=self._toggle_pack_pause, width=8)
        self.btn_pack_pause.pack(side=tk.LEFT, padx=2)
        self.btn_pack_pause.config(state=tk.DISABLED)
        self.lbl_pack_progress = ttk.Label(row2, text="", foreground="#666")
        self.lbl_pack_progress.pack(side=tk.LEFT, padx=8)
        self.pack_progress = ttk.Progressbar(row2, mode="determinate", length=180)
        self.pack_progress.pack(side=tk.RIGHT, padx=4)

        # ===== 超分工具栏 =====
        sr_bar = ttk.LabelFrame(f, text="超分工具（图片增强清晰度）", padding=6)
        sr_bar.grid(row=3, column=0, sticky="ew", pady=(0, 6))
        # 把 tree 的 row 从 3 改为 4，btn_bar 从 4 改为 5
        # （下面 grid 配置会一并调整）

        # SR 行1：放大倍数 + 后端 + 显卡选择 + 输出目录
        sr_row1 = ttk.Frame(sr_bar)
        sr_row1.pack(fill=tk.X, pady=(0, 4))
        ttk.Label(sr_row1, text="倍数:").pack(side=tk.LEFT, padx=(0, 4))
        for sc in (2, 4):
            ttk.Radiobutton(sr_row1, text=f"{sc}x", variable=self.sr_scale,
                            value=sc, command=self._save_sr_settings).pack(side=tk.LEFT, padx=2)
        ttk.Label(sr_row1, text="  后端:").pack(side=tk.LEFT, padx=(12, 4))
        self.cbo_sr_backend = ttk.Combobox(sr_row1, textvariable=self.sr_backend,
                                           values=["pil", "realesrgan"], width=10, state="readonly")
        self.cbo_sr_backend.pack(side=tk.LEFT, padx=2)
        self.cbo_sr_backend.bind("<<ComboboxSelected>>", self._on_sr_backend_changed)

        # 显卡选择（仅 realesrgan 时显示）
        self.frm_sr_gpu = ttk.Frame(sr_row1)
        self.frm_sr_gpu.pack(side=tk.LEFT, padx=(8, 0))
        ttk.Label(self.frm_sr_gpu, text="显卡:").pack(side=tk.LEFT, padx=(0, 2))
        # 值列表稍后由 _refresh_gpu_list 填充
        self.cbo_sr_gpu = ttk.Combobox(self.frm_sr_gpu, textvariable=self.sr_gpu_name,
                                       values=[], width=24, state="readonly")
        self.cbo_sr_gpu.pack(side=tk.LEFT, padx=2)
        self.cbo_sr_gpu.bind("<<ComboboxSelected>>", self._on_sr_gpu_selected)
        # 初始状态：根据后端显示/隐藏
        self._refresh_gpu_list()
        # 恢复已保存的 GPU 选择（含 SwiftShader CPU）
        _saved_gid = self.sr_gpu_id.get()
        if _saved_gid == _SR_CPU_DEVICE_ID:
            self.sr_gpu_name.set(_SR_CPU_LABEL)
        self._update_gpu_visibility()

        ttk.Label(sr_row1, text="  输出:").pack(side=tk.LEFT, padx=(12, 4))
        self.lbl_sr_dir = ttk.Label(sr_row1, text="(未选择)", foreground="#888", width=25)
        self.lbl_sr_dir.pack(side=tk.LEFT, padx=(0, 4))
        ttk.Button(sr_row1, text="选择目录", command=self._pick_sr_dir, width=8).pack(side=tk.LEFT, padx=2)

        # SR 行2：操作按钮 + 进度
        sr_row2 = ttk.Frame(sr_bar)
        sr_row2.pack(fill=tk.X)
        self.btn_sr = ttk.Button(sr_row2, text="✨ 开始超分", command=self._start_sr, width=12)
        self.btn_sr.pack(side=tk.LEFT, padx=2)
        self.btn_sr_pause = ttk.Button(sr_row2, text="⏸ 暂停", command=self._toggle_sr_pause, width=8)
        self.btn_sr_pause.pack(side=tk.LEFT, padx=2)
        self.btn_sr_pause.config(state=tk.DISABLED)
        self.lbl_sr_progress = ttk.Label(sr_row2, text="", foreground="#666")
        self.lbl_sr_progress.pack(side=tk.LEFT, padx=8)
        # 单张图片实时进度（0~100%）
        self.lbl_sr_img_pct = ttk.Label(sr_row2, text="图片 0%", foreground="#2e7d32", width=8)
        self.lbl_sr_img_pct.pack(side=tk.RIGHT, padx=(0, 4))
        self.sr_img_progress = ttk.Progressbar(sr_row2, mode="determinate", length=120, maximum=100)
        self.sr_img_progress.pack(side=tk.RIGHT, padx=2)
        self.sr_progress = ttk.Progressbar(sr_row2, mode="determinate", length=180)
        self.sr_progress.pack(side=tk.RIGHT, padx=4)

        # SR 行3：超分后打包
        sr_row3 = ttk.Frame(sr_bar)
        sr_row3.pack(fill=tk.X, pady=(4, 0))
        ttk.Label(sr_row3, text="超分后打包:").pack(side=tk.LEFT, padx=(0, 4))
        for fmt in ("ZIP", "CBZ", "EPUB"):
            ttk.Radiobutton(sr_row3, text=fmt, variable=self.sr_pack_format,
                            value=fmt).pack(side=tk.LEFT, padx=2)
        self.btn_sr_pack = ttk.Button(sr_row3, text="📦 打包超分结果", command=self._start_sr_pack, width=14)
        self.btn_sr_pack.pack(side=tk.LEFT, padx=(8, 0))
        self.lbl_sr_pack_info = ttk.Label(sr_row3, text="", foreground="#888", font=("", 8))
        self.lbl_sr_pack_info.pack(side=tk.LEFT, padx=(4, 0))

        cols = ("选择", "#", "章节名", "图片数")
        self.tree = ttk.Treeview(f, columns=cols, show="headings", selectmode="extended", height=18)
        self.tree.heading("选择", text="☐")
        self.tree.column("选择", width=40, anchor=tk.CENTER)
        self.tree.heading("#", text="#")
        self.tree.column("#", width=40, anchor=tk.CENTER)
        self.tree.heading("章节名", text="章节名")
        self.tree.column("章节名", width=350, anchor=tk.W, stretch=True)
        self.tree.heading("图片数", text="图片数")
        self.tree.column("图片数", width=80, anchor=tk.CENTER)

        vsb = ttk.Scrollbar(f, orient=tk.VERTICAL, command=self.tree.yview)
        hsb = ttk.Scrollbar(f, orient=tk.HORIZONTAL, command=self.tree.xview)
        self.tree.configure(yscrollcommand=vsb.set, xscrollcommand=hsb.set)

        self.tree.grid(row=4, column=0, sticky="nsew")
        vsb.grid(row=4, column=1, sticky="ns")
        hsb.grid(row=5, column=0, sticky="ew")

        self.tree.bind("<Double-1>", self._on_double_click)
        # 单击勾选框列切换选择
        self.tree.bind("<Button-1>", self._on_tree_click)

        btn_bar = tk.Frame(f)
        btn_bar.grid(row=6, column=0, columnspan=2, sticky="ew", pady=(8, 0))

        ttk.Button(btn_bar, text="阅读选中章节", command=self._read_selected).pack(side=tk.LEFT, padx=4)
        ttk.Button(btn_bar, text="阅读第一话", command=self._read_first).pack(side=tk.LEFT, padx=4)
        ttk.Button(btn_bar, text="关闭", command=self.destroy).pack(side=tk.RIGHT, padx=4)
    
    def _load_metadata(self):
        """从本地 manifest 读取别名/作者/状态/热度/题材/更新并显示在头部"""
        try:
            man = _load_dm_manifest(self.download_dir, self.comic_name)
        except Exception:
            man = {}
        if not isinstance(man, dict):
            return
        parts = []
        # 状态
        st = man.get("comic_status", "")
        if st:
            parts.append(f"状态：{st}")
        # 作者
        au = man.get("comic_author", "")
        if au:
            parts.append(f"作者：{au}")
        # 别名
        al = man.get("comic_alias", "")
        if al:
            parts.append(f"别名：{al}")
        # 热度
        pop = man.get("comic_popular", "")
        if pop:
            parts.append(f"🔥 {pop}")
        # 题材
        ty = man.get("comic_types", "")
        if ty:
            if isinstance(ty, list):
                ty = ", ".join(str(t) for t in ty[:4] if t)
            parts.append(f"🏷 {ty}")
        # 最后更新
        up = man.get("comic_updated", "")
        if up and str(up) not in ("", "0", "None"):
            parts.append(f"🕒 {up}")
        if parts:
            self.lbl_meta.config(text="  |  ".join(parts))
        else:
            self.lbl_meta.config(text="")

    def _load_chapters(self):
        for i, (ch_name, img_count) in enumerate(self.local_chapters.items()):
            self.tree.insert("", tk.END, values=("☐", i + 1, ch_name, img_count))

    def _on_tree_click(self, event):
        """点击☐列时切换勾选状态"""
        region = self.tree.identify("region", event.x, event.y)
        if region != "cell":
            return
        col = self.tree.identify_column(event.x)
        # "选择" 列是第1列 (#1)
        if col == "#1":
            iid = self.tree.identify_row(event.y)
            if not iid:
                return
            current = self.tree.set(iid, "选择")
            new_val = "☑" if current == "☐" else "☐"
            self.tree.set(iid, "选择", new_val)
            return "break"  # 阻止默认选择行为

    def _select_all(self):
        for iid in self.tree.get_children():
            self.tree.set(iid, "选择", "☑")

    def _select_none(self):
        """反选 — 切换所有勾选状态"""
        for iid in self.tree.get_children():
            current = self.tree.set(iid, "选择")
            new_val = "☐" if current == "☑" else "☑"
            self.tree.set(iid, "选择", new_val)

    def _pick_pack_dir(self):
        d = filedialog.askdirectory(title="选择打包输出目录", parent=self)
        if d:
            self.pack_output_dir = d
            self.lbl_pack_dir.config(text=d, foreground="#333")
            self._save_pack_settings()

    def _save_pack_settings(self):
        """保存打包设置到配置文件"""
        try:
            # 读取已有配置，更新打包相关字段
            cfg = {}
            if os.path.exists(CONFIG_FILE):
                with open(CONFIG_FILE, "r", encoding="utf-8") as f:
                    cfg = json.load(f)
            cfg["pack_output_dir"] = self.pack_output_dir
            cfg["pack_format"] = self.pack_format.get()
            cfg["pack_filename"] = self.pack_filename.get()
            with open(CONFIG_FILE, "w", encoding="utf-8") as f:
                json.dump(cfg, f, ensure_ascii=False, indent=2)
        except Exception:
            pass

    # ===== 超分（Super-Resolution）方法 =====

    def _pick_sr_dir(self):
        """选择超分输出目录"""
        d = filedialog.askdirectory(title="选择超分输出目录", parent=self)
        if d:
            self.sr_output_dir = d
            self.lbl_sr_dir.config(text=d, foreground="#333")
            self._save_sr_settings()

    def _refresh_gpu_list(self):
        """探测并刷新 GPU 下拉列表（调用模块级 _get_re_gpu_list）"""
        gpus = _get_re_gpu_list()
        if gpus:
            display_values = [f"GPU {gid} - {gname}" for gid, gname in gpus]
        else:
            display_values = []
        # 末尾追加 SwiftShader CPU 软件AI选项
        display_values.append(_SR_CPU_LABEL)
        self.cbo_sr_gpu["values"] = display_values
        # 如果当前选中项不在列表中，默认选第一个（有GPU则首张卡，否则CPU）
        current = self.sr_gpu_name.get()
        if not current or current not in display_values:
            default_val = display_values[0] if display_values else "(无可用设备)"
            self.sr_gpu_name.set(default_val)
            if gpus:
                self.sr_gpu_id.set(gpus[0][0])
            else:
                self.sr_gpu_id.set(_SR_CPU_DEVICE_ID)

    def _update_gpu_visibility(self):
        """根据后端选择显示/隐藏显卡下拉框"""
        if self.sr_backend.get() == "realesrgan":
            self.frm_sr_gpu.pack(side=tk.LEFT, padx=(8, 0))
        else:
            self.frm_sr_gpu.pack_forget()

    def _on_sr_backend_changed(self, event=None):
        """后端切换回调：更新显卡可见性 + 保存设置"""
        self._update_gpu_visibility()
        self._save_sr_settings()

    def _on_sr_gpu_selected(self, event=None):
        """显卡选择回调：解析 GPU ID 并保存"""
        current = self.sr_gpu_name.get()
        if current == _SR_CPU_LABEL:
            # SwiftShader CPU 模式
            self.sr_gpu_id.set(_SR_CPU_DEVICE_ID)
        elif current and current.startswith("GPU "):
            # 物理显卡: "GPU N - 名称" 格式
            try:
                gid = int(current.split(" - ")[0].replace("GPU ", "").strip())
                self.sr_gpu_id.set(gid)
            except (ValueError, IndexError):
                pass
        self._save_sr_settings()

    def _save_sr_settings(self):
        """保存超分设置到配置文件"""
        try:
            cfg = {}
            if os.path.exists(CONFIG_FILE):
                with open(CONFIG_FILE, "r", encoding="utf-8") as f:
                    cfg = json.load(f)
            cfg["sr_output_dir"] = self.sr_output_dir
            cfg["sr_scale"] = self.sr_scale.get()
            cfg["sr_backend"] = self.sr_backend.get()
            cfg["sr_gpu_id"] = self.sr_gpu_id.get()
            cfg["sr_pack_format"] = self.sr_pack_format.get()
            with open(CONFIG_FILE, "w", encoding="utf-8") as f:
                json.dump(cfg, f, ensure_ascii=False, indent=2)
        except Exception:
            pass

    def _start_sr(self):
        """开始超分按钮回调"""
        if self._sr_running:
            messagebox.showinfo("提示", "正在超分处理中...")
            return
        if not self.sr_output_dir:
            messagebox.showerror("错误", "请先选择超分输出目录")
            return
        selected = self._get_selected_chapters()
        if not selected:
            messagebox.showerror("错误", "请勾选要超分的章节")
            return
        scale = self.sr_scale.get()
        backend = self.sr_backend.get()
        gpu_id = self.sr_gpu_id.get()
        # 检测：realesrgan 后端需 AI 引擎
        if backend == "realesrgan" and not _detect_sr_backend("realesrgan"):
            messagebox.showwarning("AI 引擎不可用",
                "Real-ESRGAN 后端未检测到。\n\n"
                "可能原因：\n"
                "• 内置二进制文件缺失\n"
                "• GPU 驱动不支持 Vulkan\n\n"
                "建议改用 PIL 模式（LANCZOS上采样+锐化，效果也不错）。")
            return
        self._save_sr_settings()
        self._sr_running = True
        self._sr_paused = False
        self.btn_sr.config(state=tk.DISABLED)
        self.btn_sr_pause.config(state=tk.NORMAL, text="⏸ 暂停")
        self.sr_progress["value"] = 0
        self.sr_progress["maximum"] = len(selected)
        self.sr_img_progress["value"] = 0
        self.lbl_sr_img_pct.config(text="图片 0%")
        total_imgs = sum(self.local_chapters.get(ch, 0) for ch in selected)
        self.lbl_sr_progress.config(text=f"开始超分 0/{len(selected)} 章 (共{total_imgs}张)")
        threading.Thread(target=self._sr_worker,
                         args=(selected, scale, backend, gpu_id), daemon=True).start()

    def _sr_worker(self, chapters, scale, backend, gpu_id):
        """后台超分线程"""
        import time
        IMG_EXTS = (".webp", ".jpg", ".jpeg", ".png", ".gif", ".bmp")
        safe_name = "".join(c if c not in r'\/:*?"<>|' else '_' for c in self.comic_name)
        success_chs = []
        error_chs = []
        total_done = 0
        total_imgs = sum(self.local_chapters.get(ch, 0) for ch in chapters)

        for ci, ch_name in enumerate(chapters):
            # 暂停等待
            while self._sr_paused and self._sr_running:
                time.sleep(0.3)
            if not self._sr_running:
                break  # 被停止

            self.lbl_sr_progress.config(text=f"超分中 {ci+1}/{len(chapters)}: {ch_name[:20]}")
            self.sr_progress["value"] = ci
            try:
                src_folder = os.path.join(self.download_dir, self.comic_name, ch_name)
                if not os.path.isdir(src_folder):
                    error_chs.append(f"{ch_name}: 文件夹不存在")
                    continue
                imgs = sorted([f for f in os.listdir(src_folder)
                               if f.lower().endswith(IMG_EXTS)])
                if not imgs:
                    error_chs.append(f"{ch_name}: 无图片")
                    continue
                safe_ch = "".join(c if c not in r'\/:*?"<>|' else '_' for c in ch_name)
                # 输出目录: {sr_output_dir}/{漫画名}/{倍数}x_{后端}/{章节名}/
                out_folder = os.path.join(
                    self.sr_output_dir, safe_name,
                    f"{scale}x_{backend}", safe_ch)
                os.makedirs(out_folder, exist_ok=True)

                ch_ok = 0
                ch_err = 0
                for img_name in imgs:
                    # 每张图片前检查暂停
                    while self._sr_paused and self._sr_running:
                        time.sleep(0.3)
                    if not self._sr_running:
                        break

                    # 重置单张进度条
                    self.after(0, lambda n=img_name[:18]:
                               (self.sr_img_progress.config(value=0),
                                self.lbl_sr_img_pct.config(text="图片 0%"),
                                self.lbl_sr_progress.config(
                                    text=f"超分中 {ci+1}/{len(chapters)}: {ch_name[:20]}  "
                                         f"({n})")))

                    src_path = os.path.join(src_folder, img_name)
                    out_path = os.path.join(out_folder, img_name)
                    # 如果已存在且非空，跳过（支持断点续传）
                    if os.path.exists(out_path) and os.path.getsize(out_path) > 0:
                        ch_ok += 1
                        total_done += 1
                        self.after(0, lambda: self._set_sr_img_progress(100.0))
                        continue
                    ok, err = _upscale_image(src_path, out_path, scale=scale,
                                             backend=backend, gpu_id=gpu_id,
                                             on_img_progress=self._set_sr_img_progress)
                    if ok:
                        ch_ok += 1
                    else:
                        ch_err += 1
                    self.after(0, lambda: self._set_sr_img_progress(100.0))
                    total_done += 1
                    self.after(0, lambda t=total_done, tt=total_imgs:
                               self.lbl_sr_progress.config(
                                   text=f"超分中 {ci+1}/{len(chapters)}: {ch_name[:20]}  ({t}/{tt}张)"))

                if ch_err == 0:
                    success_chs.append(ch_name)
                else:
                    error_chs.append(f"{ch_name}: {ch_err}/{len(imgs)} 张失败")
            except Exception as e:
                error_chs.append(f"{ch_name}: {e}")

        # 完成
        self.sr_progress["value"] = len(chapters)
        if self._sr_running:
            msg = f"✨ 超分完成: {len(success_chs)} 章成功"
        else:
            msg = f"⏹ 超分已停止: {len(success_chs)} 章成功"
        if error_chs:
            msg += f", {len(error_chs)} 章部分/全部失败"
        self.lbl_sr_progress.config(text=msg)
        self.btn_sr.config(state=tk.NORMAL)
        self.btn_sr_pause.config(state=tk.DISABLED, text="⏸ 暂停")
        self.sr_img_progress["value"] = 0
        self.lbl_sr_img_pct.config(text="图片 0%")
        self._sr_running = False
        self._sr_paused = False
        # 更新打包信息提示
        sr_out_base = os.path.join(self.sr_output_dir, safe_name, f"{scale}x_{backend}")
        self.after(0, lambda b=sr_out_base: self.lbl_sr_pack_info.config(
            text=f"输出: {b}", foreground="#555"))
        if error_chs and len(error_chs) <= 3:
            self.after(0, lambda ec=error_chs: messagebox.showwarning(
                "部分失败", "失败章节:\n" + "\n".join(ec), parent=self))

    def _set_sr_img_progress(self, pct):
        """更新单张图片实时进度条（0~100）"""
        try:
            v = max(0.0, min(100.0, float(pct)))
            self.sr_img_progress["value"] = v
            self.lbl_sr_img_pct.config(text=f"图片 {v:.0f}%")
        except Exception:
            pass

    def _toggle_sr_pause(self):
        """切换超分暂停/继续"""
        self._sr_paused = not self._sr_paused
        if self._sr_paused:
            self.btn_sr_pause.config(text="▶ 继续")
            self.lbl_sr_progress.config(text=f"⏸ 已暂停 (当前进度已保存，可安全关闭窗口)")
        else:
            self.btn_sr_pause.config(text="⏸ 暂停")

    def _start_sr_pack(self):
        """打包超分结果按钮回调"""
        if self._pack_running:
            messagebox.showinfo("提示", "正在打包中...")
            return
        if not self.sr_output_dir:
            messagebox.showerror("错误", "请先选择超分输出目录（且已完成超分）")
            return
        selected = self._get_selected_chapters()
        if not selected:
            messagebox.showerror("错误", "请勾选要打包的章节")
            return
        # 检查超分输出是否存在
        scale = self.sr_scale.get()
        backend = self.sr_backend.get()
        safe_name = "".join(c if c not in r'\/:*?"<>|' else '_' for c in self.comic_name)
        sr_base = os.path.join(self.sr_output_dir, safe_name, f"{scale}x_{backend}")
        if not os.path.isdir(sr_base):
            messagebox.showerror("错误", f"未找到超分输出目录:\n{sr_base}\n\n请先执行超分操作。")
            return
        fmt = self.sr_pack_format.get()
        self._pack_running = True
        self._pack_paused = False
        self.btn_sr_pack.config(state=tk.DISABLED)
        self.btn_pack.config(state=tk.DISABLED)  # 同时禁用普通打包
        self.btn_pack_pause.config(state=tk.NORMAL, text="⏸ 暂停")
        self.pack_progress["value"] = 0
        self.pack_progress["maximum"] = len(selected)
        self.lbl_pack_progress.config(text=f"打包超分结果 0/{len(selected)}")
        threading.Thread(target=self._sr_pack_worker,
                         args=(selected, fmt, sr_base, scale, backend),
                         daemon=True).start()

    def _sr_pack_worker(self, chapters, fmt, sr_base, scale, backend):
        """后台打包超分结果线程（复用打包逻辑，但源指向超分目录）"""
        import time
        import zipfile
        safe_name = "".join(c if c not in r'\/:*?"<>|' else '_' for c in self.comic_name)
        success = []
        errors = []

        for i, ch_name in enumerate(chapters):
            # 暂停等待
            while self._pack_paused and self._pack_running:
                time.sleep(0.3)
            if not self._pack_running:
                break

            self.lbl_pack_progress.config(text=f"打包超分中 {i+1}/{len(chapters)}: {ch_name[:20]}")
            self.pack_progress["value"] = i
            try:
                safe_ch = "".join(c if c not in r'\/:*?"<>|' else '_' for c in ch_name)
                src_folder = os.path.join(sr_base, safe_ch)
                if not os.path.isdir(src_folder):
                    errors.append(f"{ch_name}: 超分目录不存在（可能未完成超分）")
                    continue
                IMG_EXTS = (".webp", ".jpg", ".jpeg", ".png", ".gif", ".bmp")
                imgs = sorted([f for f in os.listdir(src_folder)
                               if f.lower().endswith(IMG_EXTS)])
                if not imgs:
                    errors.append(f"{ch_name}: 无图片")
                    continue
                # 打包到: {sr_output_dir}/{漫画名}/打包_{格式}/
                pack_subdir = os.path.join(self.sr_output_dir, safe_name, f"打包_{fmt}")
                os.makedirs(pack_subdir, exist_ok=True)
                # 文件名模板
                fname_tmpl = self.pack_filename.get()
                fname_base = fname_tmpl.replace("{comic}", safe_name)
                fname_base = fname_base.replace("{chapter}", safe_ch)
                fname_base = fname_base.replace("{index}", str(i + 1))
                fname_base = "".join(c if c not in r'\/:*?"<>|' else '_' for c in fname_base)
                ext = ".cbz" if fmt == "CBZ" else f".{fmt.lower()}"
                out_path = os.path.join(pack_subdir, f"{fname_base}{ext}")
                if fmt == "EPUB":
                    self._pack_epub(src_folder, imgs, out_path, ch_name)
                else:
                    with zipfile.ZipFile(out_path, 'w', zipfile.ZIP_DEFLATED) as zf:
                        for img in imgs:
                            zf.write(os.path.join(src_folder, img), arcname=img)
                success.append(ch_name)
            except Exception as e:
                errors.append(f"{ch_name}: {e}")

        self.pack_progress["value"] = len(chapters)
        if self._pack_running:
            msg = f"✓ 超分打包完成: {len(success)} 章成功"
        else:
            msg = f"⏹ 打包已停止: {len(success)} 章成功"
        if errors:
            msg += f", {len(errors)} 章失败"
        self.lbl_pack_progress.config(text=msg)
        self.btn_sr_pack.config(state=tk.NORMAL)
        self.btn_pack.config(state=tk.NORMAL)
        self.btn_pack_pause.config(state=tk.DISABLED, text="⏸ 暂停")
        self._pack_running = False
        self._pack_paused = False
        if errors and len(errors) <= 3:
            messagebox.showwarning("部分失败", "失败章节:\n" + "\n".join(errors), parent=self)

    def _toggle_pack_pause(self):
        """切换打包暂停/继续"""
        self._pack_paused = not self._pack_paused
        if self._pack_paused:
            self.btn_pack_pause.config(text="▶ 继续")
            self.lbl_pack_progress.config(text=f"⏸ 已暂停 (当前进度已保存)")
        else:
            self.btn_pack_pause.config(text="⏸ 暂停")

    def _get_selected_chapters(self):
        """获取勾选的章节列表 (按原顺序)"""
        selected = []
        for iid in self.tree.get_children():
            if self.tree.set(iid, "选择") == "☑":
                idx = self.tree.index(iid)
                ch_name = list(self.local_chapters.keys())[idx]
                selected.append(ch_name)
        return selected

    def _start_pack(self):
        if self._pack_running:
            messagebox.showinfo("提示", "正在打包中...")
            return
        if not self.pack_output_dir:
            messagebox.showerror("错误", "请先选择打包输出目录")
            return
        selected = self._get_selected_chapters()
        if not selected:
            messagebox.showerror("错误", "请勾选要打包的章节")
            return
        fmt = self.pack_format.get()
        self._pack_running = True
        self._pack_paused = False
        self.btn_pack.config(state=tk.DISABLED)
        self.btn_pack_pause.config(state=tk.NORMAL, text="⏸ 暂停")
        self.pack_progress["value"] = 0
        self.pack_progress["maximum"] = len(selected)
        self.lbl_pack_progress.config(text=f"开始打包 0/{len(selected)}")
        threading.Thread(target=self._pack_worker, args=(selected, fmt),
                         daemon=True).start()

    def _pack_worker(self, chapters, fmt):
        """后台打包线程"""
        import time
        try:
            from PIL import Image
        except ImportError:
            self.lbl_pack_progress.config(text="❌ 需要安装 Pillow")
            self.btn_pack.config(state=tk.NORMAL)
            self.btn_pack_pause.config(state=tk.DISABLED)
            self._pack_running = False
            return

        # 清理目录名中的非法字符
        safe_name = "".join(c if c not in r'\/:*?"<>|' else '_' for c in self.comic_name)
        success = []
        errors = []
        for i, ch_name in enumerate(chapters):
            # 暂停等待
            while self._pack_paused and self._pack_running:
                time.sleep(0.3)
            if not self._pack_running:
                break

            self.lbl_pack_progress.config(text=f"打包中 {i+1}/{len(chapters)}: {ch_name[:20]}")
            self.pack_progress["value"] = i
            try:
                folder = os.path.join(self.download_dir, self.comic_name, ch_name)
                if not os.path.isdir(folder):
                    errors.append(f"{ch_name}: 文件夹不存在")
                    continue
                IMG_EXTS = (".webp", ".jpg", ".jpeg", ".png", ".gif", ".bmp")
                imgs = sorted([f for f in os.listdir(folder)
                               if f.lower().endswith(IMG_EXTS)])
                if not imgs:
                    errors.append(f"{ch_name}: 无图片")
                    continue
                # 清理章节名中的非法字符
                safe_ch = "".join(c if c not in r'\/:*?"<>|' else '_' for c in ch_name)
                # 创建目录结构: 漫画名/格式/
                pack_subdir = os.path.join(self.pack_output_dir, safe_name, fmt)
                os.makedirs(pack_subdir, exist_ok=True)

                # 根据模板生成文件名
                fname_tmpl = self.pack_filename.get()
                ch_index = i + 1
                fname_base = fname_tmpl.replace("{comic}", safe_name)
                fname_base = fname_base.replace("{chapter}", safe_ch)
                fname_base = fname_base.replace("{index}", str(ch_index))
                # 清理文件名中残留的非法字符
                fname_base = "".join(c if c not in r'\/:*?"<>|' else '_' for c in fname_base)

                ext = ".cbz" if fmt == "CBZ" else f".{fmt.lower()}"
                out_path = os.path.join(pack_subdir, f"{fname_base}{ext}")
                if fmt == "EPUB":
                    self._pack_epub(folder, imgs, out_path, ch_name)
                else:
                    # ZIP / CBZ
                    import zipfile
                    with zipfile.ZipFile(out_path, 'w', zipfile.ZIP_DEFLATED) as zf:
                        for img in imgs:
                            zf.write(os.path.join(folder, img), arcname=img)
                success.append(ch_name)
            except Exception as e:
                errors.append(f"{ch_name}: {e}")

        self.pack_progress["value"] = len(chapters)
        if self._pack_running:
            msg = f"✓ 打包完成: {len(success)} 章成功"
        else:
            msg = f"⏹ 打包已停止: {len(success)} 章成功"
        if errors:
            msg += f", {len(errors)} 章失败"
        self.lbl_pack_progress.config(text=msg)
        self.btn_pack.config(state=tk.NORMAL)
        self.btn_pack_pause.config(state=tk.DISABLED, text="⏸ 暂停")
        self._pack_running = False
        self._pack_paused = False

        if errors and len(errors) <= 3:
            messagebox.showwarning("部分失败", "失败章节:\n" + "\n".join(errors), parent=self)

    def _pack_epub(self, folder, imgs, out_path, ch_name):
        """生成最简单的 EPUB 2.0 格式"""
        import zipfile
        import html as html_mod
        safe_name = "".join(c if c not in r'\/:*?"<>|' else '_' for c in self.comic_name)
        safe_ch = "".join(c if c not in r'\/:*?"<>|' else '_' for c in ch_name)

        # 生成图片 manifest 条目
        img_items = ""
        for i, img in enumerate(imgs):
            ext = os.path.splitext(img)[1].lstrip('.')
            mime = {"webp": "image/webp", "jpg": "image/jpeg", "jpeg": "image/jpeg",
                    "png": "image/png", "gif": "image/gif"}.get(ext.lower(), "image/jpeg")
            img_items += f'<item id="img{i+1}" href="images/{html_mod.escape(img)}" media-type="{mime}"/>\n'

        # 生成章节 HTML
        pages_html = ""
        for i, img in enumerate(imgs):
            pages_html += f'<div style="text-align:center;page-break-after:always;"><img src="images/{img}" alt="page{i+1}"/></div>\n'

        content_html = f'''<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE html PUBLIC "-//W3C//DTD XHTML 1.1//EN" "http://www.w3.org/TR/xhtml11/DTD/xhtml11.dtd">
<html xmlns="http://www.w3.org/1999/xhtml">
<head><title>{html_mod.escape(safe_ch)}</title></head>
<body>
{pages_html}
</body>
</html>'''

        # mimetype 必须是未压缩且第一个文件
        with zipfile.ZipFile(out_path, 'w') as zf:
            zf.writestr("mimetype", "application/epub+zip", compress_type=zipfile.ZIP_STORED)
            zf.writestr("META-INF/container.xml",
                '<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">'
                '<rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>')
            zf.writestr("OEBPS/content.opf", f'''<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" unique-identifier="bookid" version="2.0">
<metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
<dc:title>{html_mod.escape(safe_ch)}</dc:title>
<dc:creator>{html_mod.escape(safe_name)}</dc:creator>
<dc:language>zh-CN</dc:language>
</metadata>
<manifest>
<item id="content" href="content.xhtml" media-type="application/xhtml+xml"/>
<item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
{img_items}</manifest>
<spine toc="ncx"><itemref idref="content"/></spine>
</package>''')
            zf.writestr("OEBPS/toc.ncx", f'''<?xml version="1.0" encoding="UTF-8"?>
<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
<head><meta name="dtb:uid" content="bookid"/></head>
<docTitle><text>{html_mod.escape(safe_ch)}</text></docTitle>
<navMap><navPoint id="ch1" playOrder="1"><navLabel><text>{html_mod.escape(safe_ch)}</text></navLabel><content src="content.xhtml"/></navPoint></navMap>
</ncx>''')
            zf.writestr("OEBPS/content.xhtml", content_html)
            for img in imgs:
                zf.write(os.path.join(folder, img), arcname=f"OEBPS/images/{img}")

    def _get_selected_chapter(self):
        sel = self.tree.selection()
        if not sel:
            return None
        idx = self.tree.index(sel[0])
        ch_name = list(self.local_chapters.keys())[idx]
        return ch_name
    
    def _read_selected(self):
        ch_name = self._get_selected_chapter()
        if ch_name:
            self._open_reader(ch_name)
    
    def _read_first(self):
        for ch_name in self.local_chapters:
            if self.local_chapters[ch_name] > 0:
                self._open_reader(ch_name)
                break
    
    def _on_double_click(self, event):
        ch_name = self._get_selected_chapter()
        if ch_name:
            self._open_reader(ch_name)
    
    def _open_reader(self, chapter_name):
        folder = os.path.join(self.download_dir, self.comic_name, chapter_name)
        if not os.path.isdir(folder):
            messagebox.showerror("错误", f"文件夹不存在:\n{folder}")
            return
        
        IMG_EXTS = (".webp", ".jpg", ".jpeg", ".png")
        has_imgs = any(
            f.lower().endswith(IMG_EXTS) and os.path.isfile(os.path.join(folder, f))
            for f in os.listdir(folder)
        )
        if not has_imgs:
            messagebox.showerror("错误", f"该目录下没有图片文件:\n{folder}")
            return
        
        comic = {"name": self.comic_name, "path_word": self.path_word, "uuid": ""}
        local_ch_list = list(self.local_chapters.keys())
        ch_idx = local_ch_list.index(chapter_name) if chapter_name in local_ch_list else 0
        
        reader = MangaReader(self.master, self.api, comic,
                             [{"name": ch, "uuid": "", "path_word": ""} for ch in local_ch_list],
                             ch_idx, self.download_dir,
                             initial_mode=self._reader_mode_init,
                             initial_zoom=self._reader_zoom_init,
                             on_change=self._on_reader_change)
        reader.load_local_chapter(self.comic_name, chapter_name, self.download_dir)
        reader.focus_set()
    
    def _open_online(self):
        """打开在线详情（未匹配时自动搜索漫画名并同步匹配结果）"""
        if self.path_word:
            # 已有 path_word，直接打开在线详情
            comic = {"name": self.comic_name, "path_word": self.path_word, "uuid": ""}
            DetailWindow(self.master, self.api, comic, None, self.add_dl, self.download_dir,
                         reader_mode=self._reader_mode_init, reader_zoom=self._reader_zoom_init,
                         on_reader_change=self._on_reader_change,
                         remote_chapters=self.remote_chapters,
                         on_status_sync=self._on_status_sync)
            return

        # 未匹配 — 按漫画名搜索在线匹配
        self._btn_online.config(state="disabled", text="搜索中...")
        threading.Thread(target=self._search_and_open_online, daemon=True).start()

    def _search_and_open_online(self):
        """后台搜索漫画名 → 匹配成功后打开详情 + 回调同步信息到父窗口。

        使用 api.search() 走 curl.exe（与扫描本地相同的请求方式），
        确保 TLS 指纹一致、headers 完整，搜索结果可靠。
        """
        # 确保按钮最终一定会恢复（无论成功/失败/异常）
        def _reset_btn(text="打开在线详情"):
            try:
                if self.winfo_exists():
                    self._btn_online.config(state="normal", text=text)
            except Exception:
                pass

        try:
            _api_obj = self.api
            if not _api_obj:
                _reset_btn()
                return

            # 直接使用 api.search()（走 curl.exe，TLS 指纹和 headers 与扫描完全一致）
            # _curl 已剥离 results 包装层
            result = _api_obj.search(self.comic_name, 0)
            items = result.get("list", []) if isinstance(result, dict) else []

            if not items:
                self.after(0, lambda: (
                    _reset_btn(),
                    messagebox.showinfo("未找到", f"未找到「{self.comic_name}」的在线匹配\n请尝试手动在搜索页查找")))
                return

            # 精确匹配或取第一个结果
            best = None
            for c in items:
                if c.get("name", "") == self.comic_name or c.get("name", "") == self.comic_name.replace(" ", ""):
                    best = c
                    break
            if not best:
                best = items[0]

            pw = best.get("path_word", "")
            uuid = best.get("uuid", "")
            cover = best.get("cover", "")

            # 拉取远程章节列表（同步回主界面用）
            remote_chapters = []
            try:
                ch_list = _api_obj.chapters(pw)
                if isinstance(ch_list, dict):
                    groups = ch_list.get("groups", {})
                    if groups:
                        seen_total = ch_list.get("total")
                        for gp_name, gp_data in groups.items():
                            off = 0
                            while True:
                                try:
                                    ch_result = _api_obj.chapters(pw, gp_name, off=off)
                                    if isinstance(ch_result, dict):
                                        chs = ch_result.get("list", [])
                                    else:
                                        chs = []
                                    if not chs:
                                        break
                                    for ch in chs:
                                        ch["_group_name"] = gp_name
                                    remote_chapters.extend(chs)
                                    off += len(chs)
                                    if seen_total is not None and len(remote_chapters) >= seen_total:
                                        break
                                    import time as _t; _t.sleep(0.3)
                                except Exception:
                                    break
                    else:
                        remote_chapters = ch_list.get("list", []) or []
                elif isinstance(ch_list, list):
                    remote_chapters = ch_list
            except Exception:
                pass

            # 构造完整漫画对象（含基本信息+远程章节）
            matched_comic = {
                "name": best.get("name", self.comic_name),
                "path_word": pw,
                "uuid": uuid,
                "cover_url": cover,
                "remote_chapters": remote_chapters,
            }

            # 同步回本地库存（通过回调通知父窗口）
            cb = getattr(self, '_on_match_callback', None)
            if cb:
                cb(matched_comic)

            # 打开在线详情窗口
            self.after(0, lambda mc=matched_comic: (
                _reset_btn(),
                DetailWindow(self.master, self.api, mc, None, self.add_dl, self.download_dir,
                             reader_mode=self._reader_mode_init, reader_zoom=self._reader_zoom_init,
                             on_reader_change=self._on_reader_change,
                             on_status_sync=self._on_status_sync)))

        except Exception as e:
            err_str = str(e)
            # 识别常见错误并给出友好提示
            if "210" in err_str or "限制" in err_str:
                self.after(0, lambda: (
                    _reset_btn(),
                    messagebox.showwarning("受限", "当前 IP 被风控限制(210)\n请稍后重试或切换 API 域名")))
            elif "连接失败" in err_str or "不可达" in err_str:
                self.after(0, lambda: (
                    _reset_btn(),
                    messagebox.showerror("连接失败", f"无法连接 API 服务器:\n{err_str}\n\n请检查网络或切换 API 域名")))
            else:
                self.after(0, lambda err=err_str: (
                    _reset_btn(),
                    messagebox.showerror("搜索失败", f"搜索在线漫画时出错:\n{err}")))


# ============================================================
# Manga Reader — 漫画阅读器
# ============================================================
class MangaReader(tk.Toplevel):
    """全功能漫画阅读器
    模式: 单页(LTR/RTL), 双页(LTR/RTL), 上下滚动, 连续拼接
    """
    
    MODE_LABELS = {
        "single_rtl":  "单页 (右→左)",
        "single_ltr":  "单页 (左→右)",
        "double_rtl":  "双页 (右→左)",
        "double_ltr":  "双页 (左→右)",
        "vertical":    "上下滚动",
        "webtoon":     "连续拼接",
    }
    
    def __init__(self, master, api, comic, chapters, start_idx, download_dir="",
                 initial_mode=None, initial_zoom=None, on_change=None):
        super().__init__(master)
        self.api = api
        self.comic = comic
        self.chapters = chapters  # list of chapter dicts (with _group_name, uuid, name, path_word)
        self.current_idx = start_idx
        self.download_dir = download_dir
        # 父窗口回调：当用户调整模式/缩放时通知主程序持久化
        self._on_change = on_change

        # State
        self.mode = tk.StringVar(value=initial_mode or "single_rtl")
        self.zoom_level = tk.StringVar(value=initial_zoom or "适应宽度")  # 适应宽度 / 适应高度 / 100 / 150 / 200
        # Combobox 显示用 StringVar（持有中文标签），与 self.mode（持有英文 key）分离
        self._mode_display = tk.StringVar(value=self.MODE_LABELS.get(self.mode.get(), "单页 (右→左)"))
        # 同步：当 self.mode 被外部修改时，自动更新 _mode_display
        self.mode.trace_add("write", lambda *_: self._mode_display.set(
            self.MODE_LABELS.get(self.mode.get(), "单页 (右→左)")))
        self._pil_images = {}     # {index: PIL.Image} for current chapter
        self._tk_images = {}      # {index: ImageTk.PhotoImage}
        self._canvas_ids = {}     # {index: canvas_image_id}
        self._chapter_content = []  # loaded image URLs for current chapter
        self._loaded_chapter_uuid = None
        self._loading_lock = threading.Lock()
        self._preload_queue = set()
        
        # Lazy loading state (vertical/webtoon modes)
        self._img_positions = []     # [(y_offset, height), ...] for each image
        self._loaded_indices = set() # which indices have canvas items
        self._loading_indices = set()# which indices are being loaded in bg
        self._scroll_after_id = None # debounce scroll handler
        self._layout_total_h = 0    # total scroll region height
        self._load_generation = 0   # incremented on chapter change, invalidates stale loads
        self._is_local_mode = False  # True=从本地文件读取, False=从网络读取
        
        # 自定义连续缩放（Ctrl+滚轮触发，独立于下拉框预设值）
        self._custom_zoom_scale = None  # None=使用下拉框预设, float=自定义缩放比例
        
        # 统一显示尺寸基准（首张图片的尺寸），用于百分比模式下统一所有页面大小
        self._ref_img_size = None  # (width, height) of first loaded image
        
        # 阅读进度
        self._reading_progress = _load_reading_progress()
        self._comic_key = ""  # 当前漫画的唯一标识键
        
        # Window setup
        title = f"{comic.get('name', '??')} - {chapters[start_idx].get('name', '??')}"
        self.title(title)
        self.geometry("1000x700")
        self.minsize(400, 300)
        
        # --- Toolbar (自适应布局: 两行，紧凑排列) ---
        toolbar = ttk.Frame(self)
        toolbar.pack(fill=tk.X, side=tk.TOP, padx=4, pady=2)
        
        # 第一行: 上一话 | 章节信息 | 下一话 | 页码
        row1 = ttk.Frame(toolbar)
        row1.pack(fill=tk.X, pady=1)
        
        self._btn_prev = ttk.Button(row1, text="◀ 上一话", command=self._prev_chapter)
        self._btn_prev.pack(side=tk.LEFT, padx=1)
        
        self.lbl_chapter = ttk.Label(row1, text="", font=("", 9))
        self.lbl_chapter.pack(side=tk.LEFT, padx=6)
        
        # 自动切话开关
        self._var_auto_next = tk.BooleanVar(value=True)
        cb_auto_next = ttk.Checkbutton(row1, text="自动切话", variable=self._var_auto_next,
                                         style="Toolbutton")
        cb_auto_next.pack(side=tk.LEFT, padx=(12, 0))
        
        self._var_auto_prev = tk.BooleanVar(value=False)
        cb_auto_prev = ttk.Checkbutton(row1, text="自动回上", variable=self._var_auto_prev,
                                         style="Toolbutton")
        cb_auto_prev.pack(side=tk.LEFT, padx=(4, 0))
        
        self.lbl_page = ttk.Label(row1, text="", font=("", 9), foreground="#aaa")
        self.lbl_page.pack(side=tk.RIGHT, padx=6)
        
        # 加载进度条（初始隐藏，加载时显示）
        self._prog_bar = ttk.Progressbar(row1, mode="indeterminate", length=90)
        # 不在 __init__ 中 pack，由 _load_current_chapter 显示
        
        self._btn_next = ttk.Button(row1, text="下一话 ▶", command=self._next_chapter)
        self._btn_next.pack(side=tk.RIGHT, padx=1)
        
        # 第二行: 模式 | 缩放 | 跳转
        row2 = ttk.Frame(toolbar)
        row2.pack(fill=tk.X, pady=1)
        
        # Mode selector
        ttk.Label(row2, text="模式:", font=("", 8)).pack(side=tk.LEFT, padx=(0, 2))
        cb_mode = ttk.Combobox(row2, textvariable=self._mode_display,
                               values=list(self.MODE_LABELS.values()),
                               state="readonly", width=11)
        cb_mode.pack(side=tk.LEFT, padx=1)
        cb_mode.bind("<<ComboboxSelected>>", self._on_mode_change)
        
        # Zoom
        ttk.Label(row2, text="缩放:", font=("", 8)).pack(side=tk.LEFT, padx=(8, 2))
        cb_zoom = ttk.Combobox(row2, textvariable=self.zoom_level,
                               values=["适应宽度", "适应高度", "100%", "150%", "200%"],
                               state="readonly", width=9)
        cb_zoom.pack(side=tk.LEFT, padx=1)
        cb_zoom.bind("<<ComboboxSelected>>", self._on_zoom_change)
        
        # Page jump
        ttk.Label(row2, text="跳转:", font=("", 8)).pack(side=tk.LEFT, padx=(10, 2))
        self.entry_jump = ttk.Entry(row2, width=5, font=("", 9))
        self.entry_jump.pack(side=tk.LEFT, padx=1)
        self.btn_jump = ttk.Button(row2, text="跳转", command=self._jump_to_page, width=4)
        self.btn_jump.pack(side=tk.LEFT, padx=1)
        self.entry_jump.bind("<Return>", lambda e: self._jump_to_page())
        
        # --- Canvas + Scrollbars ---
        cframe = ttk.Frame(self)
        cframe.pack(fill=tk.BOTH, expand=True, side=tk.TOP)
        
        self._vbar = ttk.Scrollbar(cframe, orient=tk.VERTICAL)
        self._hbar = ttk.Scrollbar(cframe, orient=tk.HORIZONTAL)
        
        self.canvas = tk.Canvas(cframe, bg="#1a1a1a", cursor="arrow",
                                xscrollcommand=self._hbar.set,
                                yscrollcommand=self._vbar.set,
                                highlightthickness=0)
        self._hbar.config(command=self.canvas.xview)
        self._vbar.config(command=self.canvas.yview)
        
        self.canvas.grid(row=0, column=0, sticky="nsew")
        self._vbar.grid(row=0, column=1, sticky="ns")
        self._hbar.grid(row=1, column=0, sticky="ew")
        cframe.rowconfigure(0, weight=1)
        cframe.columnconfigure(0, weight=1)
        
        # --- Bindings ---
        self.canvas.bind("<Configure>", self._on_resize)
        self.canvas.bind("<Button-1>", self._on_click)
        self.canvas.bind("<MouseWheel>", self._on_mousewheel)
        self.bind("<Left>", lambda e: self._nav_page(-1))
        self.bind("<Right>", lambda e: self._nav_page(1))
        self.bind("<Control-Left>", lambda e: self._prev_chapter())
        self.bind("<Control-Right>", lambda e: self._next_chapter())
        self.bind("<a>", lambda e: self._nav_page(-1))
        self.bind("<d>", lambda e: self._nav_page(1))
        self.bind("<Prior>", lambda e: self._nav_page(-5))
        self.bind("<Next>", lambda e: self._nav_page(5))
        self.bind("<Home>", lambda e: self._go_page(0))
        self.bind("<End>", lambda e: self._go_page(len(self._chapter_content) - 1))
        self.bind("<Escape>", lambda e: self.destroy())
        self.bind("<F5>", lambda e: self._reload())
        
        # Track current page within the chapter
        self._page_idx = 0      # current page index (0-based)
        self._total_pages = 0   # total pages in current chapter
        
        # Fit-width scale cache
        self._fit_scale = 1.0
        
        # 不再自动加载章节，由调用方显式调用 _load_current_chapter()
        # 本地阅读时调用 load_local_chapter() 替代

    def _safe_after(self, ms, func):
        """线程安全的 after：仅当窗口仍存在时才调度回调，避免 RuntimeError"""
        try:
            if self.winfo_exists():
                self.after(ms, func)
        except (RuntimeError, tk.TclError):
            pass

    def destroy(self):
        """Override destroy to set a flag so threads know to stop."""
        self._destroyed = True
        super().destroy()

    # ---- Chapter Navigation ----
    
    def _prev_chapter(self):
        if self.current_idx > 0:
            self.current_idx -= 1
            self._page_idx = 0
            if self._is_local_mode:
                ch_name = self.chapters[self.current_idx].get("name", "")
                self.load_local_chapter(self.comic.get("name", ""), ch_name, self.download_dir)
            else:
                self._load_current_chapter()
    
    def _next_chapter(self):
        if self.current_idx < len(self.chapters) - 1:
            self.current_idx += 1
            self._page_idx = 0
            if self._is_local_mode:
                ch_name = self.chapters[self.current_idx].get("name", "")
                self.load_local_chapter(self.comic.get("name", ""), ch_name, self.download_dir)
            else:
                self._load_current_chapter()
    
    def _load_current_chapter(self):
        """Load chapter content (image URLs) in background thread with auto-retry"""
        ch = self.chapters[self.current_idx]
        self._loaded_chapter_uuid = ch.get("uuid", "")
        ch_name = ch.get("name", "??")
        self.title(f"{self.comic.get('name', '??')} - {ch_name}")
        self.lbl_chapter.config(text=f"第{self.current_idx+1}/{len(self.chapters)}话")
        self.lbl_page.config(text="获取章节信息...")
        self._clear_images()

        # 显示加载进度条
        self._prog_bar.pack(side=tk.RIGHT, padx=4)
        self._prog_bar.start()

        # Disable nav buttons during load
        self._btn_prev.config(state=tk.DISABLED if self.current_idx == 0 else tk.NORMAL)
        self._btn_next.config(state=tk.DISABLED if self.current_idx == len(self.chapters) - 1 else tk.NORMAL)

        # 重试仅用于网络异常，空内容不重试（API明确返回空列表=本章无图）
        max_retries = 2

        def worker(retry_count=0):
            try:
                pw = self.comic.get("path_word", "")
                uuid = ch.get("uuid", "")

                # 显示重试进度
                if retry_count > 0:
                    self._safe_after(0, lambda rc=retry_count: self.lbl_page.config(
                        text=f"重试中 ({rc}/{max_retries})..."))

                content = self.api.chapter_content(pw, uuid)

                # 防御性检查：确保 content 是字典
                if not isinstance(content, dict):
                    raise Exception(f"API 返回数据格式异常: {type(content).__name__}")

                imgs = content.get("contents", [])
                if not isinstance(imgs, list):
                    # 某些 API 可能将 contents 嵌套在其他字段
                    imgs = []

                # 【v160】按真实页序重排（新 API 无 index 字段且返回乱序）。
                # 旧代码 imgs.sort(key=lambda x: x.get("index", 0)) 在 index 为 None 时
                # 会直接 TypeError，或全部相等时保持乱序。
                imgs = _order_chapter_contents(imgs)

                # 空内容直接返回，不重试 —— API 明确告知本章无图
                # 只有网络异常才触发重试
                self._chapter_content = imgs
                self._total_pages = len(imgs)

                self._safe_after(0, lambda: self._on_content_loaded())
            except Exception as e:
                # 网络异常：重试最多2次
                if retry_count < max_retries:
                    wait_time = min(1.5 ** retry_count, 4)
                    time.sleep(wait_time)
                    try:
                        worker(retry_count + 1)
                    except RecursionError:
                        self._safe_after(0, lambda e=e: self._show_error(
                            f"加载失败(已重试{max_retries}次): {e}\n\n点击画面可重新加载"))
                else:
                    self._safe_after(0, lambda e=e: self._show_error(
                        f"加载失败(已重试{max_retries}次): {e}\n\n点击画面可重新加载"))

        threading.Thread(target=worker, daemon=True).start()
    
    def load_local_chapter(self, comic_name, chapter_name, download_dir):
        """从本地文件夹加载章节图片（离线阅读）
        扫描 {download_dir}/{comic_name}/{chapter_name}/ 下的所有图片文件
        支持多章节切换：self.chapters 由外部传入（LocalDetailWindow 构造）
        """
        self._is_local_mode = True
        self.comic = {"name": comic_name, "path_word": "", "uuid": ""}
        
        # 在 self.chapters 中找到当前章节的索引
        self.current_idx = 0
        if hasattr(self, 'chapters') and self.chapters:
            for i, ch in enumerate(self.chapters):
                if ch.get("name", "") == chapter_name:
                    self.current_idx = i
                    break
        else:
            # 如果没有 chapters 列表，构造一个只包含当前章节的列表
            self.chapters = [{"name": chapter_name, "uuid": "", "path_word": ""}]
            self.current_idx = 0
        
        self._loaded_chapter_uuid = f"local:{chapter_name}"
        
        ch_name = chapter_name
        total_ch = len(self.chapters)
        self.title(f"{comic_name} - {ch_name} [本地]")
        self.lbl_chapter.config(text=f"第{self.current_idx+1}/{total_ch}话 [本地]")
        self.lbl_page.config(text="扫描本地文件...")
        self._clear_images()
        
        # 启用/禁用话数切换按钮
        self._btn_prev.config(state=tk.NORMAL if self.current_idx > 0 else tk.DISABLED)
        self._btn_next.config(state=tk.NORMAL if self.current_idx < total_ch - 1 else tk.DISABLED)
        
        def worker():
            try:
                folder = os.path.join(download_dir, comic_name, ch_name)
                if not os.path.isdir(folder):
                    self._safe_after(0, lambda: self._show_error(
                        f"文件夹不存在:\n{folder}"))
                    return
                
                IMG_EXTS = (".webp", ".jpg", ".jpeg", ".png", ".gif", ".bmp")
                files = []
                for f in sorted(os.listdir(folder)):
                    fp = os.path.join(folder, f)
                    if os.path.isfile(fp) and f.lower().endswith(IMG_EXTS):
                        files.append(fp)
                
                if not files:
                    self._safe_after(0, lambda: self._show_error(
                        "该目录下没有图片文件"))
                    return
                
                # 构造伪 _chapter_content（与网络格式兼容）
                local_content = []
                for i, fpath in enumerate(files):
                    local_content.append({
                        "index": i,
                        "url": fpath,  # 本地文件路径作为 url
                        "_local": True,  # 标记为本地文件
                    })
                
                self._chapter_content = local_content
                self._total_pages = len(local_content)
                
                self._safe_after(0, lambda: self._on_content_loaded())
            except Exception as e:
                self._safe_after(0, lambda e=e: self._show_error(f"本地加载失败: {e}"))
        
        threading.Thread(target=worker, daemon=True).start()
    
    def _on_content_loaded(self):
        """Called on UI thread after chapter content is fetched"""
        # 隐藏加载进度条
        self._prog_bar.stop()
        self._prog_bar.pack_forget()

        if self._total_pages == 0:
            self._show_error("本章无图片内容\n\n点击画面可重新加载")
            return
        
        # 尝试恢复阅读进度
        saved_page = self._restore_progress()
        if saved_page is not None and saved_page > 0:
            self._page_idx = saved_page
            self.lbl_page.config(text=f"继续阅读: 第{saved_page+1}页 / 共{self._total_pages}页")
        else:
            self.lbl_page.config(text=f"页面 {self._page_idx+1}/{self._total_pages}")
        
        self._render()
        # 章节加载完成后立即启动全量预加载，确保翻页流畅
        self._preload_all_pages()
        # 【v1.4】打开章节即写入阅读记录（此前只在翻页/跳页时保存，
        # 导致"打开了却没记录"——阅读记录看起来不生效）
        self._save_progress()
    
    # ---- Image Loading ----
    
    def _load_image(self, idx, _retry=0):
        """Download and decode image at index idx. Thread-safe.
        支持本地文件模式（_local标记或_is_local_mode）
        内置重试机制：网络图片下载失败自动重试最多2次"""
        if idx < 0 or idx >= len(self._chapter_content):
            return None
        if idx in self._pil_images:
            return self._pil_images[idx]

        img_info = self._chapter_content[idx]

        # ---- 本地文件模式 ----
        is_local = img_info.get("_local", False) or self._is_local_mode
        if is_local:
            fpath = img_info.get("url", "")
            try:
                if os.path.exists(fpath):
                    img = Image.open(fpath)
                    # Convert palette images to RGB
                    if img.mode in ("P", "PA"):
                        img = img.convert("RGB")
                    elif img.mode == "RGBA":
                        # Keep RGBA but ensure compatibility
                        pass
                    elif img.mode not in ("RGB", "RGBA", "L"):
                        img = img.convert("RGB")
                    self._pil_images[idx] = img
                    return img
                else:
                    return None
            except Exception:
                return None

        # ---- 网络下载模式 (curl Schannel TLS) ----
        img_url = img_info.get("url", "")
        if not img_url:
            return None

        max_img_retry = 2
        try:
            # Use HQ URL if available
            hq_url = re.sub(r'\.c\d+x\.', '.h1500x.', img_url)
            hq_url = re.sub(r'\.h\d+x\.', '.h1500x.', hq_url)

            # 使用 curl.exe 下载（兼容 copy3000 CDN: sh.mangafunb.fun 等）
            raw = _curl_download_bytes(hq_url, timeout=30)
            if not raw:
                # HQ 失败，回退原始 URL
                if hq_url != img_url:
                    raw = _curl_download_bytes(img_url, timeout=30)
                if not raw and _retry < max_img_retry:
                    time.sleep(0.8 * (_retry + 1))
                    try:
                        return self._load_image(idx, _retry=_retry + 1)
                    except RecursionError:
                        return None
                if not raw:
                    return None

            img = Image.open(BytesIO(raw))
            self._pil_images[idx] = img
            return img
        except Exception as e:
            # 超时或网络错误，重试
            if _retry < max_img_retry:
                time.sleep(0.8 * (_retry + 1))  # 退避: 0.8s, 1.6s
                try:
                    return self._load_image(idx, _retry=_retry + 1)
                except RecursionError:
                    return None
            return None
    
    def _start_preload(self):
        """Preload nearby pages in background"""
        def preload_worker():
            indices = set()
            base = self._page_idx
            for offset in range(-2, 3):
                i = base + offset
                if 0 <= i < self._total_pages:
                    indices.add(i)
            
            for idx in sorted(indices):
                if idx not in self._pil_images:
                    self._load_image(idx)
        
        threading.Thread(target=preload_worker, daemon=True).start()
    
    # ---- Rendering ----
    
    def _clear_images(self):
        """Clear all canvas items and image caches"""
        self.canvas.delete("all")
        self._pil_images.clear()
        self._tk_images.clear()
        self._canvas_ids.clear()
        self._chapter_content.clear()
        self._img_positions.clear()
        self._loaded_indices.clear()
        self._loading_indices.clear()
        self._layout_total_h = 0
        self._total_pages = 0
        self._page_idx = 0
        self._ref_img_size = None  # 重置参考尺寸，让新章节重新计算
        self._load_generation += 1  # invalidate pending async loads
    
    def _get_canvas_size(self):
        """Return (width, height) of canvas content area"""
        w = self.canvas.winfo_width()
        h = self.canvas.winfo_height()
        if w <= 1:
            w = 980
        if h <= 1:
            h = 650
        return w, h
    
    def _get_scaled_size(self, img):
        """Calculate scaled image dimensions based on current zoom mode.
        支持自定义连续缩放（_custom_zoom_scale）
        百分比模式使用参考尺寸统一所有页面显示大小
        """
        cw, ch = self._get_canvas_size()
        iw, ih = img.size
        
        # 记录首张图片作为参考尺寸（用于百分比模式下统一大小）
        if self._ref_img_size is None:
            self._ref_img_size = (iw, ih)
        
        # 优先使用自定义缩放
        if self._custom_zoom_scale is not None:
            scale = self._custom_zoom_scale
        else:
            zoom = self.zoom_level.get()
            if zoom == "适应宽度":
                scale = cw / iw
            elif zoom == "适应高度":
                scale = ch / ih
            else:
                # Percentage zoom — 使用参考尺寸确保所有页面大小一致
                try:
                    pct = int(zoom.replace("%", "")) / 100.0
                except ValueError:
                    pct = 1.0
                
                ref_w, ref_h = self._ref_img_size or (iw, ih)
                # 以"适应宽度 × 百分比"为基准，确保所有页面统一缩放
                base_scale = cw / ref_w  # 参考图适应画布宽度的比例
                scale = base_scale * pct
        
        self._fit_scale = scale
        return int(iw * scale), int(ih * scale)
    
    def _scale_image(self, img, target_w, target_h):
        """Resize PIL image to target dimensions"""
        if img.size == (target_w, target_h):
            return img
        return img.resize((target_w, target_h), Image.LANCZOS)
    
    def _cache_photo(self, idx, pil_img):
        """Cache a PhotoImage - must be called from UI thread"""
        if idx in self._tk_images:
            del self._tk_images[idx]
        self._tk_images[idx] = ImageTk.PhotoImage(pil_img)
        return self._tk_images[idx]
    
    def _render(self):
        """Render current page(s) based on mode"""
        mode_key = self._get_mode_key()
        self.canvas.delete("all")
        self._tk_images.clear()
        self._canvas_ids.clear()
        
        if self._total_pages == 0:
            return
        
        if mode_key in ("single_ltr", "single_rtl"):
            # Reset lazy scroll state, restore default yscrollcommand
            self._loaded_indices.clear()
            self._loading_indices.clear()
            self.canvas.config(yscrollcommand=self._vbar.set)
            self._render_single(mode_key)
        elif mode_key in ("double_ltr", "double_rtl"):
            self._loaded_indices.clear()
            self._loading_indices.clear()
            self.canvas.config(yscrollcommand=self._vbar.set)
            self._render_double(mode_key)
        elif mode_key == "vertical":
            self._render_vertical()
        elif mode_key == "webtoon":
            self._render_webtoon()
        
        self._update_page_label()
    
    def _render_single(self, mode_key):
        """Render single page mode — 优化：缓存命中即时渲染，未缓存异步加载"""
        cw, ch = self._get_canvas_size()
        
        # 先检查是否已缓存（避免阻塞）
        img = self._pil_images.get(self._page_idx)
        if img is not None:
            # 缓存命中 → 即时渲染
            tw, th = self._get_scaled_size(img)
            scaled = self._scale_image(img, tw, th)
            photo = self._cache_photo(self._page_idx, scaled)
            
            x = max(0, (cw - tw) // 2)
            y = max(0, (ch - th) // 2)
            
            self.canvas.delete("all")
            self.canvas.create_image(x, y, anchor=tk.NW, image=photo, tags=("page",))
            self.canvas.config(scrollregion=(0, 0, cw, ch))
            self.canvas.config(cursor="hand2")
            # 后台继续预加载相邻页
            self._start_preload()
            return
        
        # 缓存未命中 → 显示占位符 + 异步加载
        self.canvas.delete("all")
        self.canvas.create_text(cw // 2, ch // 2, text="加载中...",
                                fill="#888", font=("", 14))
        self.canvas.config(scrollregion=(0, 0, cw, ch))
        
        def async_render():
            try:
                img = self._load_image(self._page_idx)
                if img is None or self._page_idx >= self._total_pages:
                    self._safe_after(0, lambda: self.canvas.create_text(
                        cw // 2, ch // 2, text="图片加载失败",
                        fill="#888", font=("", 14)))
                    return
                tw, th = self._get_scaled_size(img)
                scaled = self._scale_image(img, tw, th)
                photo = self._cache_photo(self._page_idx, scaled)
                
                x = max(0, (cw - tw) // 2)
                y = max(0, (ch - th) // 2)
                self._safe_after(0, lambda: (
                    self.canvas.delete("all"),
                    self.canvas.create_image(x, y, anchor=tk.NW, image=photo, tags=("page",)),
                    self.canvas.config(cursor="hand2"),
                    self._start_preload()
                ))
            except Exception:
                pass
        
        threading.Thread(target=async_render, daemon=True).start()
    
    def _render_double(self, mode_key):
        """Render double page mode — 优化：缓存命中即时渲染，否则异步加载"""
        cw, ch = self._get_canvas_size()
        
        # For double page: show current and next page
        if self._page_idx == 0:
            pages_to_show = [0]
        else:
            first = ((self._page_idx - 1) // 2) * 2 + 1
            pages_to_show = [first, first + 1]
            pages_to_show = [p for p in pages_to_show if p < self._total_pages]
        
        # RTL mode: reverse the order
        if "rtl" in mode_key:
            pages_to_show = list(reversed(pages_to_show))
        
        # 检查所有需要的页是否都已缓存
        all_cached = all(pg in self._pil_images for pg in pages_to_show)
        
        if all_cached:
            # 全部缓存命中 → 即时渲染
            imgs = []
            for pg in pages_to_show:
                img = self._pil_images[pg]
                half_w = cw // 2 if len(pages_to_show) > 1 else cw
                scale = min(half_w / img.width, ch / img.height)
                tw, th = int(img.width * scale), int(img.height * scale)
                scaled = self._scale_image(img, tw, th)
                photo = self._cache_photo(pg, scaled)
                imgs.append((pg, photo, tw, th))
            
            if not imgs:
                self.canvas.create_text(cw // 2, ch // 2, text="图片加载失败",
                                        fill="#888", font=("", 14))
                return
            
            total_w = sum(tw for _, _, tw, _ in imgs) + max(0, 4 * (len(imgs) - 1))
            start_x = max(0, (cw - total_w) // 2)
            x = start_x
            
            self.canvas.delete("all")
            for pg, photo, tw, th in imgs:
                y = max(0, (ch - th) // 2)
                self.canvas.create_image(x, y, anchor=tk.NW, image=photo, tags=("page",))
                x += tw + 4
            
            self.canvas.config(scrollregion=(0, 0, cw, ch))
            self.canvas.config(cursor="hand2")
            self._start_preload()
            return
        
        # 有未缓存的页 → 显示占位符 + 异步加载
        self.canvas.delete("all")
        self.canvas.create_text(cw // 2, ch // 2, text="加载中...",
                                fill="#888", font=("", 14))
        self.canvas.config(scrollregion=(0, 0, cw, ch))
        
        def async_render_double():
            try:
                imgs = []
                for pg in pages_to_show:
                    img = self._load_image(pg)
                    if img is None:
                        continue
                    half_w = cw // 2 if len(pages_to_show) > 1 else cw
                    scale = min(half_w / img.width, ch / img.height)
                    tw, th = int(img.width * scale), int(img.height * scale)
                    scaled = self._scale_image(img, tw, th)
                    photo = self._cache_photo(pg, scaled)
                    imgs.append((pg, photo, tw, th))
                
                if not imgs:
                    self._safe_after(0, lambda: (
                        self.canvas.delete("all"),
                        self.canvas.create_text(cw//2, ch//2, text="图片加载失败", fill="#888", font=("",14))
                    ))
                    return
                
                total_w = sum(tw for _, _, tw, _ in imgs) + max(0, 4 * (len(imgs) - 1))
                start_x = max(0, (cw - total_w) // 2)
                
                def do_render():
                    x = start_x
                    self.canvas.delete("all")
                    for pg, photo, tw, th in imgs:
                        y = max(0, (ch - th) // 2)
                        self.canvas.create_image(x, y, anchor=tk.NW, image=photo, tags=("page",))
                        x += tw + 4
                    self.canvas.config(cursor="hand2")
                    self._start_preload()
                
                self._safe_after(0, do_render)
            except Exception:
                pass
        
        threading.Thread(target=async_render_double, daemon=True).start()
    
    def _render_vertical(self):
        """Render vertical scrolling mode with lazy loading.
        Only loads images visible in the viewport + small buffer."""
        self._setup_lazy_scroll_layout(gap=8)
    
    def _render_webtoon(self):
        """Render webtoon (continuous scroll) mode with lazy loading.
        Only loads images visible in the viewport + small buffer."""
        self._setup_lazy_scroll_layout(gap=0)
    
    # ---- Lazy Scroll Loading (vertical / webtoon) ----
    
    def _setup_lazy_scroll_layout(self, gap=0):
        """Calculate layout positions for all images, set scroll region,
        then render only the visible images. Other images load on scroll."""
        cw = self._get_canvas_size()[0]
        if cw <= 1:
            cw = 980
        
        # Step 1: Calculate estimated positions (use cached heights or estimate)
        self._img_positions = []
        total_h = 0
        for idx in range(self._total_pages):
            if idx in self._pil_images:
                # Use actual loaded image dimensions
                img = self._pil_images[idx]
                scale = cw / img.width
                th = int(img.height * scale)
            else:
                # Estimate: canvas_width * 0.75 aspect ratio (typical manga page)
                th = int(cw * 0.75)
            self._img_positions.append((total_h, th))
            total_h += th + gap
        
        self._layout_total_h = max(total_h, 500)
        
        # Step 2: Set scroll region
        self.canvas.config(scrollregion=(0, 0, cw, self._layout_total_h))
        
        # Step 3: Clear old canvas items and render visible portion
        self.canvas.delete("all")
        self._tk_images.clear()
        self._canvas_ids.clear()
        self._loaded_indices.clear()
        self._loading_indices.clear()  # discard pending async loads
        
        # Step 4: Render visible images
        self._render_visible_images()
        
        # Step 5: Start lazy loading scroll handler
        self._bind_scroll_handler()
        
        self.canvas.config(cursor="arrow")
    
    def _bind_scroll_handler(self):
        """Bind canvas scroll events for lazy loading"""
        # Override yscrollcommand to intercept scrolls
        def on_scroll(*args):
            self._vbar.set(*args)
            self._schedule_lazy_load()
        
        self.canvas.config(yscrollcommand=on_scroll)
    
    def _schedule_lazy_load(self):
        """Debounced call to _render_visible_images on scroll"""
        if self._scroll_after_id:
            self.after_cancel(self._scroll_after_id)
        self._scroll_after_id = self.after(150, self._render_visible_images)
    
    def _get_visible_range(self):
        """Return (first_visible_idx, last_visible_idx) of images in viewport"""
        ch = self.canvas.winfo_height()
        if ch <= 1:
            ch = 700
        
        # Current scroll position
        y_top = self.canvas.canvasy(0)
        y_bottom = y_top + ch
        
        # Buffer: 2 viewports above and below for smooth scrolling
        buffer = ch * 2
        y_top -= buffer
        y_bottom += buffer
        
        first = -1
        last = -1
        for idx, (y_off, height) in enumerate(self._img_positions):
            img_bottom = y_off + height
            if img_bottom >= y_top and y_off <= y_bottom:
                if first < 0:
                    first = idx
                last = idx
            elif first >= 0 and y_off > y_bottom:
                break
        
        return first, last
    
    def _render_visible_images(self):
        """Load and display images in the visible viewport range.
        Unload images that are far outside the viewport."""
        mode_key = self._get_mode_key()
        if mode_key not in ("vertical", "webtoon") or self._total_pages == 0:
            return
        
        cw = self._get_canvas_size()[0]
        if cw <= 1:
            cw = 980
        
        first, last = self._get_visible_range()
        if first < 0:
            return
        
        # Build set of indices that should be visible
        visible = set(range(first, last + 1))
        
        # Step 1: Unload images far outside visible range
        to_unload = self._loaded_indices - visible
        for idx in list(to_unload):
            if idx in self._canvas_ids:
                self.canvas.delete(self._canvas_ids.pop(idx))
            if idx in self._tk_images:
                del self._tk_images[idx]
            self._loaded_indices.discard(idx)
        
        # Step 2: Load newly visible images
        to_load = visible - self._loaded_indices - self._loading_indices
        for idx in sorted(to_load):
            self._async_load_and_place(idx, cw)
    
    def _async_load_and_place(self, idx, cw):
        """Load an image in background thread, then place it on canvas."""
        if idx < 0 or idx >= self._total_pages:
            return
        if idx in self._loading_indices:
            return
        
        self._loading_indices.add(idx)
        gen = self._load_generation  # capture to detect stale loads
        
        # Show placeholder immediately
        y_off, est_h = self._img_positions[idx]
        ph_tag = f"ph_{idx}"
        self.canvas.create_rectangle(
            0, y_off, cw, y_off + est_h,
            fill="#2a2a2a", outline="", tags=("placeholder", ph_tag)
        )
        self.canvas.create_text(
            cw // 2, y_off + est_h // 2,
            text="加载中...", fill="#666", font=("", 10),
            tags=("placeholder", ph_tag)
        )
        
        def worker():
            try:
                img = self._load_image(idx)
                if img is None:
                    self._safe_after(0, lambda: self._on_image_error(idx, gen))
                    return
                
                # Calculate scaled dimensions
                scale = cw / img.width
                if scale * img.width > 2000:
                    scale = 2000 / img.width
                tw, th = int(img.width * scale), int(img.height * scale)
                scaled = self._scale_image(img, tw, th)
                
                self._safe_after(0, lambda: self._on_image_loaded(idx, scaled, tw, th, gen))
            except Exception:
                self._safe_after(0, lambda: self._on_image_error(idx, gen))
        
        threading.Thread(target=worker, daemon=True).start()
    
    def _on_image_loaded(self, idx, pil_img, tw, th, gen):
        """Called on UI thread when an image finishes loading"""
        # Discard stale loads from previous chapters
        if gen != self._load_generation:
            return
        self._loading_indices.discard(idx)
        
        # Remove this image's placeholder
        self.canvas.delete(f"ph_{idx}")
        
        # Update position with real height
        y_off = self._img_positions[idx][0]
        self._img_positions[idx] = (y_off, th)
        
        # Recalculate all downstream positions based on cumulative heights
        gap = 0 if self._get_mode_key() == "webtoon" else 8
        for i in range(idx + 1, len(self._img_positions)):
            prev_y, prev_h = self._img_positions[i - 1]
            correct_y = prev_y + prev_h + gap
            self._img_positions[i] = (correct_y, self._img_positions[i][1])
        
        # Update total scroll region height
        if self._img_positions:
            last_y, last_h = self._img_positions[-1]
            new_total_h = last_y + last_h
        else:
            new_total_h = 500
        
        if new_total_h != self._layout_total_h:
            self._layout_total_h = new_total_h
            cw = self._get_canvas_size()[0]
            self.canvas.config(scrollregion=(0, 0, max(cw, 1), self._layout_total_h))
        
        # Create Tk image
        photo = self._cache_photo(idx, pil_img)
        
        # Calculate correct x position (center)
        cw = self._get_canvas_size()[0]
        x = max(0, (cw - tw) // 2)
        
        # Place image on canvas
        cid = self.canvas.create_image(
            x, y_off, anchor=tk.NW, image=photo, tags=("page", f"img_{idx}")
        )
        self._canvas_ids[idx] = cid
        self._loaded_indices.add(idx)
        
        # Move already-placed images that need repositioning after height change
        for i in range(idx + 1, self._total_pages):
            if i in self._canvas_ids:
                new_y = self._img_positions[i][0]
                self.canvas.coords(self._canvas_ids[i], 
                    max(0, (cw - self._tk_images[i].width()) // 2), new_y)
        
        # Re-check: any newly visible images after height adjustment?
        self._schedule_lazy_load()
    
    def _on_image_error(self, idx, gen):
        """Called on UI thread when an image fails to load"""
        if gen != self._load_generation:
            return
        self._loading_indices.discard(idx)
        self.canvas.delete(f"ph_{idx}")
        
        y_off, est_h = self._img_positions[idx]
        cw = self._get_canvas_size()[0]
        self.canvas.create_text(
            cw // 2, y_off + est_h // 2,
            text=f"图片 {idx+1} 加载失败", fill="#d32f2f", font=("", 10)
        )
        # Release placeholder memory but don't block
        self._pil_images.pop(idx, None)
    
    def _reload(self):
        """F5: reload current chapter"""
        self._loaded_chapter_uuid = None
        self._clear_images()
        self._load_current_chapter()
    
    # ---- Navigation within a Chapter ----
    
    def _nav_page(self, delta):
        """Navigate by delta pages (positive = forward, negative = backward)"""
        mode_key = self._get_mode_key()
        
        if mode_key in ("vertical", "webtoon"):
            # Scroll by viewport height
            self.canvas.yview_scroll(delta * 3, "units")
            return
        
        if mode_key == "double_ltr":
            # In double mode, navigate by spreads
            if self._page_idx == 0:
                new_idx = max(0, min(self._total_pages - 1, self._page_idx + delta * 2))
                # Actually, cover is single. Going forward from 0 → 1, backward from 0 → 0
                if delta > 0:
                    new_idx = 1 if self._total_pages > 1 else 0
                else:
                    new_idx = 0
            else:
                new_idx = self._page_idx + delta * 2
                if new_idx == 0:
                    new_idx = 1
                new_idx = max(1, min(self._total_pages - 1, new_idx))
        elif mode_key == "double_rtl":
            if self._page_idx == 0:
                new_idx = 1 if delta > 0 and self._total_pages > 1 else 0
            else:
                new_idx = self._page_idx + delta * 2
                if new_idx == 0:
                    new_idx = 1
                new_idx = max(1, min(self._total_pages - 1, new_idx))
        else:
            new_idx = max(0, min(self._total_pages - 1, self._page_idx + delta))
        
        if new_idx != self._page_idx:
            self._page_idx = new_idx
            self._render()
            self._start_preload()
            self._save_progress()
        # 边界不再自动切换话数；话数切换请用工具栏的 ◀ ▶ 按钮或 Ctrl+方向键
    
    def _go_page(self, idx):
        """Go to specific page within current chapter"""
        if 0 <= idx < self._total_pages:
            self._page_idx = idx
            self._render()
            self._start_preload()
            self._save_progress()
    
    def _get_chapter_key(self):
        """获取当前章节的唯一标识键"""
        if self._is_local_mode:
            return f"local:{self.comic.get('name','')}:{self._loaded_chapter_uuid}"
        pw = self.comic.get("path_word", "")
        uuid = self._loaded_chapter_uuid or ""
        return f"{pw}:{uuid}"
    
    def _save_progress(self):
        """保存当前阅读进度到文件"""
        try:
            comic_name = self.comic.get("name", "")
            ch_key = self._get_chapter_key()
            if comic_name not in self._reading_progress:
                self._reading_progress[comic_name] = {}
            ch_name = (self.chapters[self.current_idx].get("name", "")
                       if 0 <= self.current_idx < len(self.chapters) else "")
            self._reading_progress[comic_name][ch_key] = {
                "page": self._page_idx,
                "total": self._total_pages,
                "chapter_name": ch_name,
                "chapter_idx": self.current_idx,
                "timestamp": time.strftime("%Y-%m-%d %H:%M:%S"),
            }
            _save_reading_progress(self._reading_progress)
            # 本地阅读记录（桌面端「我的」页可查看 / 继续）
            if ch_name:
                record_reading_history(comic_name, self.comic.get("path_word", ""),
                                       ch_name, self._page_idx, self._total_pages,
                                       local=getattr(self, "_is_local_mode", False))
        except Exception:
            pass
    
    def _jump_to_page(self):
        """跳转到指定页码（从输入框读取）"""
        try:
            val = self.entry_jump.get().strip()
            if not val:
                return
            # 支持多种格式: "50", "/50", "第50页", "50/200"
            val = val.strip("/").replace("第", "").replace("页", "").strip()
            page = int(val)
            
            if page < 1:
                page = 1
            elif page > self._total_pages:
                page = self._total_pages
            
            idx = page - 1  # 转为 0-based
            self._page_idx = idx
            self.entry_jump.delete(0, tk.END)
            self._render()
            self._start_preload()
            self._save_progress()
        except ValueError:
            # 输入不是有效数字 → 显示提示
            self.lbl_page.config(text="请输入有效页码", foreground="#d32f2f")
            self.after(2000, lambda: self._update_page_label())
    
    def _restore_progress(self):
        """尝试恢复阅读进度，返回保存的页码或 None"""
        try:
            comic_name = self.comic.get("name", "")
            ch_key = self._get_chapter_key()
            comic_prog = self._reading_progress.get(comic_name, {})
            saved = comic_prog.get(ch_key)
            if saved and isinstance(saved, dict):
                page = saved.get("page", 0)
                if isinstance(page, int) and 0 <= page < self._total_pages:
                    return page
        except Exception:
            pass
        return None
    
    def _update_page_label(self):
        """Update the page indicator label"""
        mode_key = self._get_mode_key()
        if mode_key in ("vertical", "webtoon"):
            self.lbl_page.config(text=f"共 {self._total_pages} 页 (滚动阅读)")
        elif "double" in mode_key:
            self.lbl_page.config(text=f"{self._page_idx+1}/{self._total_pages} (双页)")
        else:
            self.lbl_page.config(text=f"{self._page_idx+1}/{self._total_pages}")
    
    def _get_mode_key(self):
        """Reverse lookup mode key from label"""
        label = self.mode.get()
        for key, val in self.MODE_LABELS.items():
            if val == label:
                return key
        return "single_rtl"
    
    # ---- Event Handlers ----
    
    def _on_resize(self, event):
        """Canvas resize → re-render current view"""
        if self._total_pages == 0:
            return
        mode_key = self._get_mode_key()
        if mode_key in ("vertical", "webtoon"):
            # Lazy mode: clear scaled image cache, recalculate layout, show visible
            if hasattr(self, '_resize_after_id'):
                self.after_cancel(self._resize_after_id)
            self._resize_after_id = self.after(300, self._resize_lazy)
        else:
            if hasattr(self, '_resize_after_id'):
                self.after_cancel(self._resize_after_id)
            self._resize_after_id = self.after(100, self._render)
    
    def _resize_lazy(self):
        """Handle resize for vertical/webtoon: clear cache, recalculate, show visible"""
        # Clear scaled image caches (dimensions change on resize)
        self._tk_images.clear()
        self._canvas_ids.clear()
        self._loaded_indices.clear()
        self._load_generation += 1  # invalidate pending loads rendered at old size
        # Recalculate layout with new canvas width
        self._setup_lazy_scroll_layout(gap=0 if self._get_mode_key() == "webtoon" else 8)
    
    def _on_click(self, event):
        """Canvas click → page navigation in single/double modes"""
        mode_key = self._get_mode_key()
        if mode_key in ("vertical", "webtoon"):
            return  # scrolling modes: no click navigation
        
        cw = self.canvas.winfo_width()
        x = event.x
        
        if mode_key in ("single_rtl", "double_rtl"):
            # RTL: left half = next, right half = prev
            if x < cw * 0.4:
                self._nav_page(1)
            elif x > cw * 0.6:
                self._nav_page(-1)
            # 40%-60% middle zone = no action (prevents accidental navigation)
        else:
            # LTR: left half = prev, right half = next
            if x < cw * 0.4:
                self._nav_page(-1)
            elif x > cw * 0.6:
                self._nav_page(1)
    
    def _on_mousewheel(self, event):
        """Mouse wheel handler:
        - 无Ctrl: 垂直模式滚动，单页/双页模式翻页
        - Ctrl+滚轮: 所有模式下平滑连续缩放
        """
        # Ctrl+滚轮 → 平滑连续缩放（所有模式通用）
        if event.state & 0x4:  # Ctrl key pressed
            zoom_step = 1.08  # 每次放大/缩小 8%
            if self._custom_zoom_scale is None:
                # 从当前预设值初始化自定义缩放
                self._custom_zoom_scale = self._fit_scale
            if event.delta > 0:
                self._custom_zoom_scale *= zoom_step
            else:
                self._custom_zoom_scale /= zoom_step
            # 限制范围: 10% ~ 500%
            self._custom_zoom_scale = max(0.1, min(5.0, self._custom_zoom_scale))
            
            mode_key = self._get_mode_key()
            if mode_key in ("vertical", "webtoon"):
                # 垂直模式：重新计算布局并显示可见区域
                self._resize_lazy()
            else:
                self._render()
            return
        
        # 无 Ctrl 的常规处理
        mode_key = self._get_mode_key()
        
        # 滚轮自动切下一话（所有模式通用，受开关控制）
        if event.delta < 0 and self._var_auto_next.get() and self.current_idx < len(self.chapters) - 1:
            def _check_auto_advance():
                try:
                    should_advance = False
                    if mode_key in ("vertical", "webtoon"):
                        y_end = self.canvas.yview()[1]
                        should_advance = (y_end >= 0.98)
                    else:
                        should_advance = (self._page_idx >= self._total_pages - 1)
                    
                    if should_advance:
                        self._next_chapter()
                except (tk.TclError, RuntimeError):
                    pass
            self.after(150, _check_auto_advance)
        
        # 滚轮自动返回上一话（所有模式通用，受开关控制）
        elif event.delta > 0 and self._var_auto_prev.get() and self.current_idx > 0:
            def _check_auto_prev():
                try:
                    should_prev = False
                    if mode_key in ("vertical", "webtoon"):
                        y_start = self.canvas.yview()[0]
                        should_prev = (y_start <= 0.02)  # 接近顶部
                    else:
                        should_prev = (self._page_idx <= 0)  # 在第一页
                    
                    if should_prev:
                        self._prev_chapter()
                except (tk.TclError, RuntimeError):
                    pass
            self.after(150, _check_auto_prev)
        
        if mode_key in ("vertical", "webtoon"):
            # 垂直模式：正常滚动
            self.canvas.yview_scroll(int(-1 * (event.delta / 120)), "units")
        else:
            # 单页/双页模式：滚轮翻页（与 Ctrl+点击区分）
            if event.delta > 0:
                self._nav_page(-1)
            else:
                self._nav_page(1)
    
    def _on_mode_change(self, event=None):
        """Mode changed via dropdown"""
        # 从显示标签反查 key
        label = self._mode_display.get()
        label_to_key = {v: k for k, v in self.MODE_LABELS.items()}
        key = label_to_key.get(label, "single_rtl")
        if self.mode.get() != key:
            self.mode.set(key)
        self._page_idx = 0
        self._ref_img_size = None  # 重置参考尺寸
        self._render()
        # Reset scroll position
        self.canvas.xview_moveto(0)
        self.canvas.yview_moveto(0)
        # 通知主程序持久化新设置
        if self._on_change:
            try: self._on_change("mode", self.mode.get())
            except Exception: pass

    def _on_zoom_change(self, event=None):
        """Zoom level changed via dropdown → reset custom zoom"""
        self._custom_zoom_scale = None  # 回到预设值模式
        self._ref_img_size = None  # 重置参考尺寸，重新从当前页计算
        self._render()
        # 通知主程序持久化新设置
        if self._on_change:
            try: self._on_change("zoom", self.zoom_level.get())
            except Exception: pass
    
    def _zoom_in(self):
        """Increase zoom level (step through presets)"""
        self._custom_zoom_scale = None  # 回到预设
        z = self.zoom_level.get()
        levels = ["适应宽度", "适应高度", "100%", "150%", "200%"]
        try:
            idx = levels.index(z)
            if idx < len(levels) - 1:
                self.zoom_level.set(levels[idx + 1])
                self._render()
        except ValueError:
            self.zoom_level.set("150%")
            self._render()

    def _zoom_out(self):
        """Decrease zoom level (step through presets)"""
        self._custom_zoom_scale = None  # 回到预设
        z = self.zoom_level.get()
        levels = ["适应宽度", "适应高度", "100%", "150%", "200%"]
        try:
            idx = levels.index(z)
            if idx > 0:
                self.zoom_level.set(levels[idx - 1])
                self._render()
        except ValueError:
            self.zoom_level.set("适应宽度")
            self._render()
    
    def _show_error(self, msg):
        """Show error on canvas with retry capability"""
        # 隐藏加载进度条
        try:
            self._prog_bar.stop()
            self._prog_bar.pack_forget()
        except Exception:
            pass
        
        cw, ch = self._get_canvas_size()
        self.lbl_page.config(text="错误")
        self._clear_images()
        # 绘制错误信息（支持多行）
        self.canvas.create_text(cw // 2, ch // 2 - 10, text=msg,
                                fill="#d32f2f", font=("", 13), width=cw - 40,
                                tags="error_text")
        # 绘制重试提示
        self.canvas.create_text(cw // 2, ch // 2 + max(msg.count('\n') * 18, 40),
                                text="🔄 点击此处重新加载",
                                fill="#1976d2", font=("", 11, "underline"),
                                tags="error_retry")
        # 绑定点击事件
        self.canvas.tag_bind("error_retry", "<Button-1>", lambda e: self._retry_load())

    def _retry_load(self):
        """用户点击后重新加载当前章节"""
        if hasattr(self, '_is_local_mode') and self._is_local_mode:
            # 本地模式：重新扫描本地文件
            ch_name = self.chapters[self.current_idx].get("name", "")
            self.load_local_chapter(
                self.comic.get("name", ""), ch_name, self.download_dir)
        else:
            # 网络模式：重新请求API
            self._load_current_chapter()


# ============================================================
# API 测速（章节获取速度）
# ============================================================
class ApiSpeedTestWindow(tk.Toplevel):
    """API 测速 — 逐个域名实测「章节列表 → 章节内容 → 图片下载」耗时，
    综合评分给出评级，并支持一键应用最快域名。"""

    HOT_KEYWORD = "斗罗大陆"     # 未指定目标时用热词自动搜索

    def __init__(self, app):
        super().__init__(app.root)
        self.app = app
        self.title("API 测速 — 章节获取速度")
        self.geometry("920x540")
        self.minsize(760, 420)
        self.transient(app.root)
        self._stop_evt = threading.Event()
        self._worker = None
        self._results = []          # [{name, platform, t_list, t_content, t_img, kbps, score, err}]
        self._row_of = {}           # domain name -> tree iid
        self._build_ui()
        self.protocol("WM_DELETE_WINDOW", self._on_close)

    # ---------- UI ----------
    def _build_ui(self):
        top = ttk.Frame(self, padding=(12, 10, 12, 4))
        top.pack(fill=tk.X)
        ttk.Label(top, text="测试对象：").pack(side=tk.LEFT)
        self.var_target = tk.StringVar(value=self._guess_target())
        ent = ttk.Entry(top, textvariable=self.var_target, width=26)
        ent.pack(side=tk.LEFT, padx=(0, 8))
        ttk.Label(top, text="漫画名 / 关键词 / path_word，留空=自动搜索热词",
                  foreground="#888").pack(side=tk.LEFT)

        tip = ttk.Label(
            self,
            text="测速内容：① 章节列表  ② 章节内容（图片清单）  ③ 下载章节第 1 张图（实测带宽）。"
                 "每项各请求一次，包含 TLS 握手，贴近真实首次体验。",
            foreground="#777", padding=(12, 0, 12, 6))
        tip.pack(fill=tk.X)

        cols = ("domain", "platform", "chapters", "content", "image", "score", "grade")
        heads = {"domain": ("API 域名", 240), "platform": ("平台", 60),
                 "chapters": ("章节列表", 110), "content": ("章节内容", 110),
                 "image": ("图片×1", 130), "score": ("综合得分", 90), "grade": ("评级", 80)}
        wrap = ttk.Frame(self, padding=(12, 0, 12, 0))
        wrap.pack(fill=tk.BOTH, expand=True)
        self.tree = ttk.Treeview(wrap, columns=cols, show="headings", height=14)
        for c in cols:
            txt, w = heads[c]
            self.tree.heading(c, text=txt)
            self.tree.column(c, width=w, anchor="center" if c != "domain" else "w")
        vsb = ttk.Scrollbar(wrap, orient="vertical", command=self.tree.yview)
        self.tree.configure(yscrollcommand=vsb.set)
        self.tree.pack(side=tk.LEFT, fill=tk.BOTH, expand=True)
        vsb.pack(side=tk.RIGHT, fill=tk.Y)
        # 评级配色
        self.tree.tag_configure("fast", foreground="#1b8a2f")
        self.tree.tag_configure("ok", foreground="#1976d2")
        self.tree.tag_configure("mid", foreground="#c77700")
        self.tree.tag_configure("slow", foreground="#c62828")
        self.tree.tag_configure("fail", foreground="#888888")

        self.var_summary = tk.StringVar(value="尚未开始测速")
        ttk.Label(self, textvariable=self.var_summary, padding=(12, 6, 12, 0),
                  foreground="#333").pack(fill=tk.X)

        bar = ttk.Frame(self, padding=(12, 6, 12, 10))
        bar.pack(fill=tk.X)
        self.btn_start = ttk.Button(bar, text="⚡ 开始测速", command=self._start)
        self.btn_start.pack(side=tk.LEFT)
        self.btn_stop = ttk.Button(bar, text="⏹ 停止", command=self._stop, state="disabled")
        self.btn_stop.pack(side=tk.LEFT, padx=(6, 0))
        self.btn_apply = ttk.Button(bar, text="✅ 应用最快域名", command=self._apply_best, state="disabled")
        self.btn_apply.pack(side=tk.LEFT, padx=(6, 0))
        ttk.Button(bar, text="关闭", command=self._on_close).pack(side=tk.RIGHT)

        self._prebuild_rows()   # 打开即列出所有域名

    def _prebuild_rows(self):
        """按 API_OPTIONS 预建每个域名的占位行"""
        self._row_of.clear()
        for iid in self.tree.get_children():
            self.tree.delete(iid)
        for name, cfg in API_OPTIONS.items():
            iid = self.tree.insert("", "end", values=(
                name, cfg.get("platform", "?"), "未测试", "—", "—", "—", "—"))
            self._row_of[name] = iid

    def _guess_target(self):
        """尝试从本地库存选中项取漫画名"""
        try:
            sel = self.app.tree_local.selection()
            if sel:
                vals = self.app.tree_local.item(sel[0], "values")
                if vals and vals[0]:
                    return str(vals[0])
        except Exception:
            pass
        return ""

    # ---------- 主流程 ----------
    def _start(self):
        if self._worker and self._worker.is_alive():
            return
        self._stop_evt.clear()
        self._results.clear()
        self._prebuild_rows()   # 重置为占位行
        self.btn_start.config(state="disabled")
        self.btn_stop.config(state="normal")
        self.btn_apply.config(state="disabled")
        self.var_summary.set("正在解析测试目标…")
        self._worker = threading.Thread(target=self._run, daemon=True)
        self._worker.start()

    def _stop(self):
        self._stop_evt.set()
        self.var_summary.set("正在停止…")

    def _run(self):
        try:
            target = self._resolve_target()
        except Exception as e:
            self._ui(lambda: self.var_summary.set(f"解析测试目标失败: {e}"))
            self._finish()
            return
        if not target:
            self._ui(lambda: self.var_summary.set(
                "未找到可测试的漫画（换个关键词或填 path_word 再试）"))
            self._finish()
            return
        pw, uuid, ch_name, comic_name = target
        self._ui(lambda: self.var_summary.set(
            f"测试目标：《{comic_name}》{ch_name} —— 开始逐个域名测速…"))

        for name, cfg in list(API_OPTIONS.items()):
            if self._stop_evt.is_set():
                break
            iid = self._row_of.get(name)
            self._ui(lambda i=iid, n=name: self.tree.set(i, "chapters", "测速中…")
                     if self.tree.exists(i) else None)
            res = self._test_one(name, cfg, pw, uuid)
            self._results.append(res)
            self._ui(lambda r=res: self._render_result(r))
        self._ui(self._render_summary)
        self._finish()

    def _finish(self):
        def _d():
            self.btn_start.config(state="normal")
            self.btn_stop.config(state="disabled")
            best = self._best()
            self.btn_apply.config(state="normal" if best else "disabled")
        self._ui(_d)

    def _ui(self, fn):
        """线程安全 UI 更新"""
        try:
            self.after(0, fn)
        except Exception:
            pass

    def _resolve_target(self):
        """解析测试目标：返回 (path_word, chapter_uuid, chapter_name, comic_name)"""
        q = (self.var_target.get() or "").strip()
        api = self.app.api
        path_word = ""
        comic_name = q
        if q and re.fullmatch(r"[A-Za-z0-9_\-]+", q) and " " not in q:
            path_word = q          # 看起来像 path_word，直接用
        else:
            kw = q or self.HOT_KEYWORD
            r = api.search(kw)
            lst = []
            if isinstance(r, dict):
                res = r.get("results") or {}
                lst = res.get("list") or r.get("list") or []
            if not lst:
                return None
            first = lst[0]
            path_word = first.get("path_word") or ""
            comic_name = first.get("name") or kw
        if not path_word:
            return None
        # 取第一组第一章
        chs = api.chapters(path_word)
        uuid, ch_name = "", ""
        if isinstance(chs, dict):
            lst = chs.get("list") or []
            groups = chs.get("groups") or {}
            if not lst and groups:
                gk = next(iter(groups.keys()))
                gp = groups[gk].get("path_word", gk) if isinstance(groups[gk], dict) else gk
                g2 = api.chapters(path_word, gp)
                lst = (g2 or {}).get("list") or [] if isinstance(g2, dict) else []
            if lst:
                ch = lst[-1] if lst else {}
                uuid = ch.get("uuid") or ""
                ch_name = ch.get("name") or ""
        if not uuid:
            return None
        return (path_word, uuid, ch_name or "第一章", comic_name)

    def _test_one(self, name, cfg, pw, uuid):
        """测试单个域名，返回结果 dict"""
        res = {"name": name, "platform": cfg.get("platform", "?"),
               "t_list": None, "t_content": None, "t_img": None,
               "kbps": None, "score": None, "err": "", "n_imgs": 0}
        try:
            api = API(self.app.api.token, base_url=cfg["url"],
                      app_ver=cfg.get("version") or APP_VER)
            api.enable_fallback = False   # 只测该域名本身，不触发回退
            # 预热一次（不计入成绩）：完成 TLS 握手 / 连接复用
            try:
                api.chapters(pw)
            except Exception:
                pass
            if self._stop_evt.is_set():
                return res
            # ① 章节列表
            t0 = time.time()
            r1 = api.chapters(pw)
            res["t_list"] = time.time() - t0
            if not (isinstance(r1, dict) and (r1.get("list") or r1.get("groups"))):
                res["err"] = "章节列表为空"
            if self._stop_evt.is_set():
                return res
            # ② 章节内容（图片清单）
            t0 = time.time()
            r2 = api.chapter_content(pw, uuid)
            res["t_content"] = time.time() - t0
            imgs = []
            if isinstance(r2, dict):
                imgs = r2.get("contents") or []
                if not imgs:
                    # 个别返回结构: results.chapter.contents
                    ch = (r2.get("results") or {}).get("chapter") if isinstance(r2.get("results"), dict) else None
                    if isinstance(ch, dict):
                        imgs = ch.get("contents") or []
            res["n_imgs"] = len(imgs)
            if not imgs:
                res["err"] = res["err"] or "章节内容为空"
                return res
            if self._stop_evt.is_set():
                return res
            # ③ 下载第 1 张图（实测带宽）
            url = (imgs[0] or {}).get("url", "")
            if url:
                t0 = time.time()
                nbytes = 0
                try:
                    rr = requests.get(url, timeout=12, stream=True,
                                      headers={"User-Agent": UA})
                    for chunk in rr.iter_content(65536):
                        nbytes += len(chunk)
                        if time.time() - t0 > 15:
                            break
                    rr.close()
                except Exception:
                    pass
                dt = time.time() - t0
                res["t_img"] = dt
                if dt > 0:
                    res["kbps"] = nbytes / 1024.0 / dt
        except Exception as e:
            res["err"] = str(e)[:50]
        # 综合得分（越小越快）：章节内容权重最高
        if res["t_list"] is not None and res["t_content"] is not None and res["t_img"] is not None:
            res["score"] = (res["t_list"] * 0.30 +
                            res["t_content"] * 0.45 +
                            res["t_img"] * 0.25)
        elif not res["err"]:
            res["err"] = "部分请求失败"
        return res

    @staticmethod
    def _grade(score):
        if score is None:
            return ("—", "fail")
        if score <= 0.8:
            return ("极快", "fast")
        if score <= 1.6:
            return ("快", "fast")
        if score <= 3.2:
            return ("一般", "mid")
        return ("慢", "slow")

    def _render_result(self, res):
        iid = self._row_of.get(res["name"])
        if not iid or not self.tree.exists(iid):
            return
        def fmt(t):
            return f"{t*1000:.0f} ms" if isinstance(t, (int, float)) else "—"
        img_txt = "—"
        if res["t_img"] is not None:
            kbps = res["kbps"] or 0
            img_txt = f"{res['t_img']:.2f}s ({kbps:.0f}KB/s)"
        if res["err"] and res["score"] is None:
            grade, tag = ("失败", "fail")
            score_txt = "—"
            chapters_txt = res["err"]
        else:
            grade, tag = self._grade(res["score"])
            score_txt = f"{res['score']:.2f}" if res["score"] is not None else "—"
            chapters_txt = fmt(res["t_list"])
        content_txt = fmt(res["t_content"])
        if res["n_imgs"]:
            content_txt += f" · {res['n_imgs']}张"
        self.tree.item(iid, values=(res["name"], res["platform"], chapters_txt,
                                    content_txt, img_txt, score_txt, grade),
                       tags=(tag,))

    def _best(self):
        cand = [r for r in self._results if r.get("score") is not None and not r.get("err")]
        if not cand:
            return None
        return min(cand, key=lambda r: r["score"])

    def _render_summary(self):
        done = [r for r in self._results if r.get("score") is not None]
        fail = [r for r in self._results if r.get("score") is None]
        if not done:
            self.var_summary.set(f"测速完成：全部 {len(self._results)} 个域名均失败或被风控")
            return
        best = self._best()
        parts = [f"测速完成：{len(done)} 个可用 / {len(fail)} 个失败"]
        if best:
            parts.append(f"最快：{best['name']}（综合 {best['score']:.2f}，"
                         f"章节 {best['t_content']*1000:.0f}ms，"
                         f"图片 {best['kbps']:.0f}KB/s）")
        self.var_summary.set("　|　".join(parts))

    def _apply_best(self):
        best = self._best()
        if not best:
            return
        name = best["name"]
        if name == self.app.api_name:
            messagebox.showinfo("提示", f"当前已在使用最快的 {name}", parent=self)
            return
        if not messagebox.askyesno("应用域名", f"切换到最快的 API：{name}？", parent=self):
            return
        try:
            self.app.cb_api.set(name)
            self.app._on_api_change()
            self.var_summary.set(f"已切换到 {name}")
        except Exception as e:
            messagebox.showerror("切换失败", str(e), parent=self)

    def _on_close(self):
        self._stop_evt.set()
        try:
            self.destroy()
        except Exception:
            pass


# ============================================================
# Main Application
# ============================================================
class App:
    def __init__(self, root):
        self.root = root
        self.root.title(f"拷贝漫画工具 v{APP_VERSION}")
        self.root.geometry("900x700")
        self.root.minsize(720, 500)

        # ---- 现代扁平化主题 ----
        self._setup_theme()

        self.api_name = DEFAULT_API_NAME
        self.custom_apis = {}  # 用户自定义 API（非内置）
        self.api = API()
        self.download_dir = os.path.join(os.path.expanduser("~"), "Downloads", "CopyManga")
        self.cover_dir = ""  # 封面缓存目录（空=默认 download_dir/_covers/）
        self.high_quality = tk.BooleanVar(value=True)

        # download settings
        self.dl_concurrent = tk.IntVar(value=2)   # 同时下载章节数 (默认2)
        self.dl_img_workers = tk.IntVar(value=4)   # 每章并行图片下载数 (默认4)
        self.dl_prefetch_count = tk.IntVar(value=2)  # 预加载章节数 (默认2，0=不预加载)
        self.dl_delay_ms   = tk.IntVar(value=0)    # 图片间隔 (毫秒, 并行下载时无效)
        self.fav_ordering  = tk.StringVar(value="-datetime_updated")  # 收藏夹排序
        self.dl_retries    = tk.IntVar(value=2)    # 下载失败重试次数 (默认2)
        self.enable_fallback = tk.BooleanVar(value=False)  # 自动回退域名 (默认关闭)

        # 阅读器全局设置（持久化到配置，主界面和阅读器双向同步）
        self.reader_mode = tk.StringVar(value="single_rtl")  # 单页 (右→左) / 双页 / 上下滚动 等
        self.reader_zoom = tk.StringVar(value="适应宽度")    # 适应宽度 / 适应高度 / 100% / 150% / 200%
        self.show_done_popup = tk.BooleanVar(value=True)    # 下载完成弹窗开关

        self._load_config()
        self.api.enable_fallback = self.enable_fallback.get()

        # download state
        self.dl_queue = []
        self.dl_running = False
        self.dl_stop = False
        self._dl_autostart_pending = False
        # 预加载缓存：下载前提前获取章节图片列表，避免排队等待API
        self._dl_prefetch = {}
        self._dl_prefetch_lock = threading.Lock()

        # comic data store: {tree_iid: comic_dict}
        self._comic_data = {}

        # page state for pagination
        self._page_state = {}

        # mangacopy 题材后台加载轮询计数
        self._mc_theme_wait = tk.IntVar(value=0)

        # local inventory
        self.dl_page_frame = None    # download tab frame reference
        self.local_comics = []       # scan results: [{name, path_word, uuid, local_chapters, remote_chapters, missing_chapters}]

        # tag map: name -> path_word for browse

        # tag map: name -> path_word for browse
        self._tag_map = {}
        self._tag_paths = []
        self._tag_names = []

        self._build_ui()
        self._load_discover()
        # 预热 mangacopy 题材（后台），切到该数据源时即可立即使用
        threading.Thread(target=self.api.mangacopy_themes, daemon=True).start()

    # ================================================================
    # Config
    # ================================================================
    def _setup_theme(self):
        """应用现代扁平化主题 — 2026风格"""
        style = ttk.Style()
        # 使用 clam 主题作为基础（最扁平、易定制）
        style.theme_use("clam")

        # 颜色方案 — 柔和灰蓝 + 青色点缀
        BG = "#f5f6f8"       # 主背景
        SURFACE = "#ffffff"  # 卡片/面板背景
        BORDER = "#e0e3e8"   # 边框
        ACCENT = "#4a90d9"   # 蓝色强调
        ACCENT_DIM = "#3a7bc8"  # 深蓝（按钮悬停/按下）
        TEXT = "#2c3e50"     # 主文字
        TEXT_DIM = "#7f8c8d" # 次要文字
        DANGER = "#e74c3c"   # 红色（危险操作）
        SUCCESS = "#27ae60"  # 绿色

        # 根窗口背景
        self.root.configure(bg=BG)

        # ---- Notebook（选项卡栏）----
        style.configure("TNotebook", background=BG, borderwidth=0)
        style.configure("TNotebook.Tab",
                        background=SURFACE, foreground=TEXT_DIM,
                        padding=(14, 6), borderwidth=0, font=("Microsoft YaHei UI", 9))
        style.map("TNotebook.Tab",
                  background=[("selected", ACCENT), ("active", "#e8f0fe")],
                  foreground=[("selected", "#ffffff"), ("active", ACCENT)],
                  expand=[("selected", [0, 2, 0, 2])])

        # ---- Frame ----
        style.configure("TFrame", background=BG)
        style.configure("TLabelframe", background=BG, borderwidth=1, relief="solid")
        style.configure("TLabelframe.Label", background=BG, foreground=TEXT,
                        font=("Microsoft YaHei UI", 10, "bold"))

        # ---- Button ----
        style.configure("TButton",
                        background=SURFACE, foreground=TEXT,
                        borderwidth=1, relief="solid", bordercolor=BORDER,
                        padding=(10, 4), font=("Microsoft YaHei UI", 9))
        style.map("TButton",
                  background=[("active", "#e8f0fe"), ("pressed", ACCENT_DIM)],
                  foreground=[("pressed", "#ffffff")],
                  bordercolor=[("active", ACCENT), ("pressed", ACCENT_DIM)])

        # 主按钮（强调色）
        style.configure("Accent.TButton",
                        background=ACCENT, foreground="#ffffff",
                        borderwidth=0, padding=(10, 4))
        style.map("Accent.TButton",
                  background=[("active", ACCENT_DIM), ("disabled", "#bdc3c7")],
                  foreground=[("disabled", "#ffffff")])

        # 危险按钮
        style.configure("Danger.TButton",
                        background=DANGER, foreground="#ffffff",
                        borderwidth=0, padding=(10, 4))
        style.map("Danger.TButton",
                  background=[("active", "#c0392b"), ("disabled", "#bdc3c7")],
                  foreground=[("disabled", "#ffffff")])

        # ---- Entry ----
        style.configure("TEntry", fieldbackground=SURFACE,
                        borderwidth=1, relief="solid", bordercolor=BORDER,
                        padding=(8, 4), font=("Microsoft YaHei UI", 9))
        style.map("TEntry",
                  bordercolor=[("focus", ACCENT)],
                  lightcolor=[("focus", ACCENT)])

        # ---- Combobox ----
        style.configure("TCombobox", background=SURFACE,
                        borderwidth=1, relief="solid", bordercolor=BORDER,
                        arrowsize=14, padding=(8, 4))
        style.map("TCombobox",
                  bordercolor=[("focus", ACCENT), ("active", ACCENT)],
                  fieldbackground=[("readonly", SURFACE)])

        # ---- Treeview ----
        style.configure("Treeview",
                        background=SURFACE, foreground=TEXT,
                        fieldbackground=SURFACE, borderwidth=1,
                        relief="solid", rowheight=28,
                        font=("Microsoft YaHei UI", 9))
        style.configure("Treeview.Heading",
                        background=BG, foreground=TEXT_DIM,
                        relief="flat", borderwidth=0,
                        font=("Microsoft YaHei UI", 9, "bold"),
                        padding=(6, 4))
        style.map("Treeview.Heading",
                  background=[("active", "#e8f0fe")],
                  foreground=[("active", ACCENT)])
        style.map("Treeview",
                  background=[("selected", ACCENT)],
                  foreground=[("selected", "#ffffff")])

        # ---- Progressbar ----
        style.configure("TProgressbar",
                        background=ACCENT, troughcolor="#e0e3e8",
                        borderwidth=0, thickness=6)

        # ---- Scrollbar ----
        style.configure("TScrollbar",
                        background=BG, troughcolor=BG,
                        borderwidth=0, arrowsize=14, relief="flat")
        style.map("TScrollbar",
                  background=[("active", ACCENT), ("pressed", ACCENT)],
                  arrowcolor=[("active", TEXT)])

        # ---- Label ----
        style.configure("TLabel", background=BG, foreground=TEXT,
                        font=("Microsoft YaHei UI", 9))

        # ---- Checkbutton ----
        style.configure("TCheckbutton", background=BG, foreground=TEXT,
                        font=("Microsoft YaHei UI", 9))
        style.map("TCheckbutton",
                  background=[("active", BG)],
                  foreground=[("active", ACCENT)])

        # ---- Radiobutton ----
        style.configure("TRadiobutton", background=BG, foreground=TEXT,
                        font=("Microsoft YaHei UI", 9))
        style.map("TRadiobutton",
                  background=[("active", BG)],
                  foreground=[("active", ACCENT)])

        # ---- 保存颜色常量供代码中使用 ----
        self._colors = {
            "bg": BG, "surface": SURFACE, "border": BORDER,
            "accent": ACCENT, "text": TEXT, "text_dim": TEXT_DIM,
            "danger": DANGER, "success": SUCCESS,
        }

    def _load_config(self):
        try:
            if os.path.exists(CONFIG_FILE):
                with open(CONFIG_FILE, "r", encoding="utf-8") as f:
                    c = json.load(f)
                    self.download_dir = c.get("download_dir", self.download_dir)
                    self.cover_dir = c.get("cover_dir", "")
                    self.high_quality.set(c.get("high_quality", True))
                    self.dl_concurrent.set(c.get("dl_concurrent", 2))
                    self.dl_img_workers.set(c.get("dl_img_workers", 4))
                    self.dl_prefetch_count.set(c.get("dl_prefetch_count", 2))
                    self.dl_delay_ms.set(c.get("dl_delay_ms", 0))
                    self.dl_retries.set(c.get("dl_retries", 2))
                    self.enable_fallback.set(c.get("enable_fallback", False))
                    # 阅读器全局设置
                    self.reader_mode.set(c.get("reader_mode", "single_rtl"))
                    self.reader_zoom.set(c.get("reader_zoom", "适应宽度"))
                    self.show_done_popup.set(c.get("show_done_popup", True))
                    # 加载用户自定义 API 地址
                    self.custom_apis = c.get("custom_apis", {})
                    for name, cfg in self.custom_apis.items():
                        if name not in API_OPTIONS:  # 不覆盖内置
                            API_OPTIONS[name] = cfg

                    # support old-style api_base or new-style api_name
                    api_name = c.get("api_name", c.get("api_base", DEFAULT_API_NAME))
                    # if old config stored full URL, map back to name
                    if api_name.startswith("http"):
                        for n, cfg in API_OPTIONS.items():
                            if cfg["url"] == api_name:
                                api_name = n
                                break
                        else:
                            api_name = DEFAULT_API_NAME
                    if api_name not in API_OPTIONS:
                        api_name = DEFAULT_API_NAME
                    # 一次性迁移：旧版域名已失效/被风控，自动切到当前网页端 API。
                    # 用户之后手动改回旧域名时不再强制迁移（标记位避免反复覆盖）。
                    if api_name in _LEGACY_API_NAMES and not c.get("api_migrated_4000", False):
                        api_name = DEFAULT_API_NAME
                        c["api_name"] = api_name
                        c["api_migrated_4000"] = True
                        try:
                            with open(CONFIG_FILE, "w", encoding="utf-8") as _mf:
                                json.dump(c, _mf, ensure_ascii=False, indent=2)
                        except Exception:
                            pass
                    self.api_name = api_name
                    cfg = API_OPTIONS[api_name]
                    token = c.get("token", "")
                    if token:
                        self.api = API(token, base_url=cfg["url"], app_ver=cfg["version"])
                    else:
                        self.api = API(base_url=cfg["url"], app_ver=cfg["version"])
                    self.api.enable_fallback = self.enable_fallback.get()
        except Exception:
            pass

    def _save_config(self):
        try:
            with open(CONFIG_FILE, "w", encoding="utf-8") as f:
                json.dump({
                    "download_dir": self.download_dir,
                    "cover_dir": self.cover_dir,
                    "high_quality": self.high_quality.get(),
                    "dl_concurrent": self.dl_concurrent.get(),
                    "dl_img_workers": self.dl_img_workers.get(),
                    "dl_prefetch_count": self.dl_prefetch_count.get(),
                    "dl_delay_ms": self.dl_delay_ms.get(),
                    "dl_retries": self.dl_retries.get(),
                    "enable_fallback": self.enable_fallback.get(),
                    "reader_mode": self.reader_mode.get(),
                    "reader_zoom": self.reader_zoom.get(),
                    "show_done_popup": self.show_done_popup.get(),
                    "api_name": self.api_name,
                    "token": self.api.token,
                    "custom_apis": self.custom_apis,
                }, f, ensure_ascii=False, indent=2)
        except Exception:
            pass

    def _on_reader_setting_changed(self, kind, value):
        """阅读器内调整模式/缩放时同步到主程序并持久化"""
        try:
            if kind == "mode":
                self.reader_mode.set(value)
                # 同步更新设置页面的 Combobox 显示
                if hasattr(self, "cb_reader_mode"):
                    # key -> label 映射（key 是 reader_mode 用的英文 key）
                    key_to_label = {
                        "single_rtl": "单页 (右→左)", "single_ltr": "单页 (左→右)",
                        "double_rtl": "双页 (右→左)", "double_ltr": "双页 (左→右)",
                        "vertical":   "上下滚动",     "webtoon":    "连续拼接",
                    }
                    new_label = key_to_label.get(value, "单页 (右→左)")
                    if self.cb_reader_mode.get() != new_label:
                        self.cb_reader_mode.set(new_label)
            elif kind == "zoom":
                self.reader_zoom.set(value)
                # 同步更新设置页面的 Combobox 显示
                if hasattr(self, "cb_reader_zoom") and self.cb_reader_zoom.get() != value:
                    self.cb_reader_zoom.set(value)
            self._save_config()
        except Exception:
            pass

    # ================================================================
    # UI Builder
    # ================================================================
    def _build_ui(self):
        self._preview_cache = {}          # 封面 url -> PhotoImage
        self._preview_photos = []         # 强引用，避免被 GC 回收
        self._rank_cache = {}             # (channel, period) -> (items, ts)
        self._rank_gen = 0                # 排行榜请求时序号，丢弃过期结果

        self.nb = ttk.Notebook(self.root)
        self.nb.pack(fill=tk.BOTH, expand=True, padx=6, pady=(6, 0))

        self.nb.add(self._page_discover(), text="发现")
        self.nb.add(self._page_search(), text="搜索")
        self.nb.add(self._page_browse(), text="分类")
        self.dl_page_frame = self._page_download()
        self.nb.add(self.dl_page_frame, text="下载")
        self.nb.add(self._page_local(), text="本地库存")
        self.nb.add(self._page_mine(), text="我的")
        self.nb.add(self._page_settings(), text="设置")

        # 收藏变更 → 自动刷新「我的」页
        global _FAV_CHANGED_CB
        _FAV_CHANGED_CB = self._refresh_mine_lists
        self.nb.bind("<<NotebookTabChanged>>", self._on_main_tab_changed, add="+")

        # status bar
        sf = ttk.Frame(self.root, padding=(8, 4))
        sf.pack(fill=tk.X)
        self.status_var = tk.StringVar(value="就绪")
        ttk.Label(sf, textvariable=self.status_var, foreground="#888").pack(side=tk.LEFT)

    def _status(self, msg):
        self.status_var.set(msg)

    def _on_main_tab_changed(self, event):
        try:
            if self.nb.index(self.nb.select()) == self.nb.index(self._mine_sub.master):
                self._refresh_mine_lists()
        except Exception:
            pass

    # ================================================================
    # Reusable comic tree builder
    # ================================================================
    def _make_tree(self, parent):
        """Create a standard TreeView with scrollbar + bindings. Returns (tree, container_frame)"""
        container = ttk.Frame(parent)
        container.columnconfigure(0, weight=1)
        container.rowconfigure(0, weight=1)

        cols = ("#", "漫画名", "作者", "状态", "更新日期", "热度", "题材")
        tree = ttk.Treeview(container, columns=cols, show="headings",
                            selectmode="browse", height=18)
        for c, w in [("#", 40), ("漫画名", 280), ("作者", 140), ("状态", 70), ("更新日期", 110), ("热度", 85), ("题材", 150)]:
            tree.heading(c, text=c)
            tree.column(c, width=w, anchor=tk.W if c in ("漫画名", "作者", "题材") else tk.CENTER)

        vsb = ttk.Scrollbar(container, orient=tk.VERTICAL, command=tree.yview)
        hsb = ttk.Scrollbar(container, orient=tk.HORIZONTAL, command=tree.xview)
        tree.configure(yscrollcommand=vsb.set, xscrollcommand=hsb.set)

        tree.grid(row=0, column=0, sticky="nsew")
        vsb.grid(row=0, column=1, sticky="ns")
        hsb.grid(row=1, column=0, sticky="ew")

        tree.bind("<Double-1>", self._tree_dblclick)
        tree.bind("<Button-3>", self._tree_rightclick)

        return tree, container

    def _insert_row(self, tree, idx, item):
        name   = safe_str(item.get("name"))
        author = field_list(item, "author")
        updated = safe_str(item.get("datetime_updated", ""), "")[:10]
        meta = self._extract_meta(item)
        iid = tree.insert("", tk.END, values=(idx, name, author, meta["status"],
                                               updated, meta["hot_str"], meta["types_str"]))
        self._comic_data[iid] = item
        return iid

    def _populate(self, tree, items, start=1, enrich=True):
        for iid in tree.get_children():
            self._comic_data.pop(iid, None)
            tree.delete(iid)
        iids = []
        for i, item in enumerate(items):
            iid = self._insert_row(tree, start + i, item)
            iids.append(iid)
        # 后台增强：对缺少完整元数据的条目，异步调用 comic_detail 补充。
        # 排行榜数据来自网页 HTML，已有 名称/作者/热度，无需逐条补详情（50 条 = 50 次请求，
        # 正是切换排行榜卡顿的主因），这里直接跳过。
        if enrich:
            self._enrich_list_data(tree, items, iids)

    def _extract_meta(self, comic_obj):
        """从 comic 对象（列表项或 comic_detail 响应）提取标准化的元数据字典。
        返回 {status, hot_str, types_str, alias_str}，字段缺失时值为空字符串。"""
        # 支持 comic_detail 返回的 {comic: {...}} 包装
        c = comic_obj.get("comic", comic_obj) if isinstance(comic_obj, dict) else comic_obj

        # --- 状态（使用统一辅助函数）---
        status = _extract_status_from_comic_obj(c)
        # 兼容 comic_detail 的 comic 包装
        if not status and isinstance(comic_obj, dict):
            inner = comic_obj.get("comic")
            if isinstance(inner, dict) and inner is not c:
                status = _extract_status_from_comic_obj(inner)

        # --- 热度 ---
        popular = c.get("popular", c.get("hot_num", c.get("hot_hit", 0)))
        if isinstance(popular, (int, float)) and popular > 0:
            if popular >= 10000:
                hot_str = f"{popular / 10000:.1f}W"
            else:
                hot_str = str(int(popular))
        elif isinstance(popular, str) and popular:
            hot_str = popular
        else:
            hot_str = ""

        # --- 题材 ---
        types_raw = c.get("types") or c.get("theme") or c.get("tag") or []
        if isinstance(types_raw, list):
            tags = [t.get("name", t) if isinstance(t, dict) else str(t) for t in types_raw[:3] if t]
            types_str = ", ".join(tags)
        elif isinstance(types_raw, str):
            types_str = types_raw
        else:
            types_str = ""

        # --- 别名 ---
        alias = c.get("alias", "")
        if isinstance(alias, list):
            alias_str = ", ".join(str(a) for a in alias[:3] if a)
        elif isinstance(alias, str):
            alias_str = alias
        else:
            alias_str = ""

        return {"status": status, "hot_str": hot_str, "types_str": types_str,
                "alias_str": alias_str}

    def _enrich_list_data(self, tree, items, iids):
        """后台异步调用 comic_detail 获取完整元数据，更新树行。
        仅对缺少关键字段（status 或 types）的条目发起请求。"""
        # 列索引: values=(idx, name, author, status, updated, hot_str, types_str)
        COL_STATUS = 3
        COL_HOT = 5
        COL_TYPES = 6

        def enrich_one(iid, item):
            try:
                pw = item.get("path_word", "") if isinstance(item, dict) else ""
                if not pw:
                    return
                detail = self.api.comic_detail(pw)
                comic_obj = {}
                if detail and isinstance(detail, dict):
                    co = detail.get("comic", detail)
                    if isinstance(co, dict):
                        comic_obj = co

                # ===== HTML 网页抓取兜底：API 没返回时从网页 HTML 抓 =====
                _used_scrape = False
                if (not _extract_status_from_comic_obj(comic_obj)
                        or not comic_obj.get("popular")
                        or not (comic_obj.get("types") or comic_obj.get("theme") or comic_obj.get("tag"))
                        or not comic_obj.get("alias")):
                    try:
                        _web = _scrape_comic_meta_from_web(pw)
                        if isinstance(_web, dict) and any(_web.values()):
                            _used_scrape = True
                            # 合并网页抓取数据到 comic_obj
                            if _web.get("status"):
                                comic_obj["serialize_complete"] = 1 if "完" in _web["status"] else 0
                            if _web.get("popular"):
                                # 转换 "1067.6W" → 10676000
                                _pv = _web["popular"]
                                if _pv.endswith("W"):
                                    try: comic_obj["popular"] = int(float(_pv[:-1]) * 10000)
                                    except: pass
                                elif _pv.endswith("w"):
                                    try: comic_obj["popular"] = int(float(_pv[:-1]) * 10000)
                                    except: pass
                            if _web.get("types"):
                                comic_obj["types"] = _web["types"]
                            if _web.get("alias"):
                                comic_obj["alias"] = _web["alias"]
                            if _web.get("author"):
                                comic_obj["author"] = _web["author"]
                            if _web.get("updated"):
                                comic_obj["datetime_updated"] = _web["updated"]
                    except Exception:
                        pass

                if not comic_obj:
                    return

                # 合并元数据到原始 item（供预览面板使用）
                if isinstance(item, dict):
                    for k in ("serialize_complete", "serializeComplete", "status",
                               "popular", "hot_num", "hot_hit", "types", "theme", "tag", "alias"):
                        if k not in item or (not item[k] and k in comic_obj):
                            item[k] = comic_obj.get(k)

                meta = self._extract_meta(comic_obj)
                # 只有当新数据比原有数据更丰富时才更新
                existing_vals = tree.item(iid, "values")
                if len(existing_vals) > COL_STATUS:
                    new_vals = list(existing_vals)
                    updated = False
                    if meta["status"] and not new_vals[COL_STATUS]:
                        new_vals[COL_STATUS] = meta["status"]
                        updated = True
                    if meta["hot_str"] and not new_vals[COL_HOT]:
                        new_vals[COL_HOT] = meta["hot_str"]
                        updated = True
                    if meta["types_str"] and not new_vals[COL_TYPES]:
                        new_vals[COL_TYPES] = meta["types_str"]
                        updated = True
                    if updated:
                        try:
                            tree.item(iid, values=tuple(new_vals))
                        except tk.TclError:
                            pass
            except Exception:
                pass  # 静默失败，不影响主流程

        # 启动后台线程逐个 enrichment（控制并发避免触发限流）
        def worker():
            for iid, item in zip(iids, items):
                # 检查是否已有足够数据
                try:
                    vals = tree.item(iid, "values") if iid else ()
                except tk.TclError:
                    continue  # 该行已被删除（tree 被并发修改），跳过
                if len(vals) > COL_STATUS and vals[COL_STATUS] and vals[COL_TYPES]:
                    continue  # 已有完整数据，跳过
                enrich_one(iid, item)
                import time as _t; _t.sleep(0.15)  # 限速

        threading.Thread(target=worker, daemon=True).start()

    def _get_comic(self, tree, iid):
        item = self._comic_data.get(iid)
        if item and "comic" in item:
            item = item["comic"]
        return item

    # ================================================================
    # TreeView events
    # ================================================================
    def _tree_dblclick(self, event):
        tree = event.widget
        sel = tree.selection()
        if not sel:
            return
        comic = self._get_comic(tree, sel[0])
        if comic:
            # 同步预取完整元数据，确保窗口打开时信息完整（约 0.5-1s 阻塞）
            try:
                _sync_enrich_comic_meta(self.api, comic)
            except Exception:
                pass
            DetailWindow(self.root, self.api, comic, None, self.add_dl, self.download_dir,
                        reader_mode=self.reader_mode.get(), reader_zoom=self.reader_zoom.get(),
                        on_reader_change=self._on_reader_setting_changed)

    def _tree_rightclick(self, event):
        tree = event.widget
        row = tree.identify_row(event.y)
        if not row:
            return
        tree.selection_set(row)
        comic = self._get_comic(tree, row)
        if not comic:
            return

        name = safe_str(comic.get("name", ""))
        author = field_list(comic, "author")

        menu = tk.Menu(self.root, tearoff=0)
        menu.add_command(label="查看详情", command=lambda c=comic: DetailWindow(
            self.root, self.api, c, None, self.add_dl, self.download_dir,
            reader_mode=self.reader_mode.get(), reader_zoom=self.reader_zoom.get(),
            on_reader_change=self._on_reader_setting_changed))
        menu.add_command(label="快速下载", command=lambda c=comic: DetailWindow(
            self.root, self.api, c, None, self.add_dl, self.download_dir,
            reader_mode=self.reader_mode.get(), reader_zoom=self.reader_zoom.get(),
            on_reader_change=self._on_reader_setting_changed))
        menu.add_separator()
        menu.add_command(label=f"📋 复制漫画名: {name[:20]}{'...' if len(name) > 20 else ''}",
                         command=lambda n=name: (self.root.clipboard_clear(),
                                                  self.root.clipboard_append(n),
                                                  self._status(f"已复制: {n[:30]}")))
        if author:
            menu.add_command(label=f"📋 复制作者名: {author[:20]}{'...' if len(author) > 20 else ''}",
                             command=lambda a=author: (self.root.clipboard_clear(),
                                                        self.root.clipboard_append(a),
                                                        self._status(f"已复制: {a[:30]}")))
        menu.post(event.x_root, event.y_root)

    # ================================================================
    # Pager
    # ================================================================
    def _make_pager(self, parent, key, load_fn):
        frame = ttk.Frame(parent)
        frame.pack(fill=tk.X)  # 关键：放置 frame 到 parent 中

        self._page_state[key] = {"offset": 0}

        prev_btn = ttk.Button(frame, text="◀ 上一页", width=9,
                              command=lambda: self._page_move(key, load_fn, -1))
        prev_btn.pack(side=tk.LEFT, padx=2)

        lbl_page = ttk.Label(frame, text="第 1 页")
        lbl_page.pack(side=tk.LEFT, padx=12)
        self._page_state[key]["label"] = lbl_page

        next_btn = ttk.Button(frame, text="下一页 ▶", width=9,
                              command=lambda: self._page_move(key, load_fn, 1))
        next_btn.pack(side=tk.LEFT, padx=2)

        self._page_state[key]["buttons"] = (prev_btn, next_btn)
        return frame

    def _page_move(self, key, load_fn, delta):
        s = self._page_state[key]
        new_off = s["offset"] + delta * PAGE_SIZE
        if new_off < 0:
            new_off = 0
        s["offset"] = new_off
        pg = new_off // PAGE_SIZE + 1
        s["label"].config(text=f"第 {pg} 页")
        load_fn(new_off)

    # ================================================================
    # Page Settings (last tab)
    # ================================================================
    # ================================================================
    # 我的：本地收藏 + 阅读记录
    # ================================================================
    def _page_mine(self):
        outer = ttk.Frame(self.nb, padding=10)
        outer.columnconfigure(0, weight=1)
        outer.rowconfigure(0, weight=1)

        sub = ttk.Notebook(outer)
        sub.grid(row=0, column=0, sticky="nsew")
        self._mine_sub = sub

        # ---------- 我的收藏 ----------
        f1 = ttk.Frame(sub, padding=8)
        f1.columnconfigure(0, weight=1)
        f1.rowconfigure(1, weight=1)
        b1 = ttk.Frame(f1)
        b1.grid(row=0, column=0, sticky="ew", pady=(0, 6))
        ttk.Button(b1, text="📖 打开详情", command=self._mine_open_fav, width=12).pack(side=tk.LEFT)
        ttk.Button(b1, text="移除收藏", command=self._mine_remove_fav, width=10).pack(side=tk.LEFT, padx=6)
        ttk.Button(b1, text="刷新", command=self._refresh_mine_lists, width=7).pack(side=tk.LEFT)
        self.lbl_fav_count = ttk.Label(b1, text="", foreground="#888")
        self.lbl_fav_count.pack(side=tk.LEFT, padx=12)

        cols1 = ("name", "author", "time")
        self.tree_myfav = ttk.Treeview(f1, columns=cols1, show="headings", selectmode="browse")
        for c, w, txt in (("name", 320, "漫画名"), ("author", 180, "作者"), ("time", 160, "收藏时间")):
            self.tree_myfav.heading(c, text=txt)
            self.tree_myfav.column(c, width=w, anchor=tk.W if c != "time" else tk.CENTER)
        vs1 = ttk.Scrollbar(f1, orient=tk.VERTICAL, command=self.tree_myfav.yview)
        self.tree_myfav.configure(yscrollcommand=vs1.set)
        self.tree_myfav.grid(row=1, column=0, sticky="nsew")
        vs1.grid(row=1, column=1, sticky="ns")
        self.tree_myfav.bind("<Double-1>", lambda e: self._mine_open_fav())
        self.tree_myfav.bind("<Button-3>", self._mine_fav_rightclick)
        sub.add(f1, text="我的收藏")

        # ---------- 阅读记录 ----------
        f2 = ttk.Frame(sub, padding=8)
        f2.columnconfigure(0, weight=1)
        f2.rowconfigure(1, weight=1)
        b2 = ttk.Frame(f2)
        b2.grid(row=0, column=0, sticky="ew", pady=(0, 6))
        ttk.Button(b2, text="▶ 继续阅读", command=self._mine_open_hist, width=12).pack(side=tk.LEFT)
        ttk.Button(b2, text="移除选中", command=self._mine_remove_hist, width=10).pack(side=tk.LEFT, padx=6)
        ttk.Button(b2, text="清空历史", command=self._mine_clear_hist, width=9).pack(side=tk.LEFT)
        ttk.Button(b2, text="刷新", command=self._refresh_mine_lists, width=7).pack(side=tk.LEFT, padx=6)
        self.lbl_hist_count = ttk.Label(b2, text="", foreground="#888")
        self.lbl_hist_count.pack(side=tk.LEFT, padx=12)

        cols2 = ("comic", "chapter", "progress", "time")
        self.tree_myhist = ttk.Treeview(f2, columns=cols2, show="headings", selectmode="browse")
        for c, w, txt in (("comic", 250, "漫画"), ("chapter", 220, "章节"),
                          ("progress", 110, "进度"), ("time", 160, "阅读时间")):
            self.tree_myhist.heading(c, text=txt)
            self.tree_myhist.column(c, width=w,
                                    anchor=tk.CENTER if c in ("progress", "time") else tk.W)
        vs2 = ttk.Scrollbar(f2, orient=tk.VERTICAL, command=self.tree_myhist.yview)
        self.tree_myhist.configure(yscrollcommand=vs2.set)
        self.tree_myhist.grid(row=1, column=0, sticky="nsew")
        vs2.grid(row=1, column=1, sticky="ns")
        self.tree_myhist.bind("<Double-1>", lambda e: self._mine_open_hist())
        sub.add(f2, text="阅读记录")

        self._mine_fav_map = {}
        self._mine_hist_map = {}
        self._refresh_mine_lists()
        return outer

    def _refresh_mine_lists(self):
        if not hasattr(self, "tree_myfav"):
            return
        # 收藏
        favs = local_favs()
        self._mine_fav_map = {}
        for iid in self.tree_myfav.get_children():
            self.tree_myfav.delete(iid)
        for i, x in enumerate(favs):
            iid = self.tree_myfav.insert("", tk.END, values=(
                x.get("name", ""), x.get("author", ""), x.get("added_at", "")))
            self._mine_fav_map[iid] = x
        self.lbl_fav_count.config(text=f"共 {len(favs)} 部")

        # 历史
        hist = []
        seen = set()
        for x in reading_history():          # 每本漫画只显示最新一条
            if x.get("key") not in seen:
                seen.add(x.get("key"))
                hist.append(x)
        self._mine_hist_map = {}
        for iid in self.tree_myhist.get_children():
            self.tree_myhist.delete(iid)
        for x in hist:
            total = int(x.get("total", 0) or 0)
            page = int(x.get("page", 0) or 0)
            prog = f"{page + 1}/{total}" if total > 0 else f"第 {page + 1} 页"
            mark = "📁 " if x.get("local") else ""
            iid = self.tree_myhist.insert("", tk.END, values=(
                mark + x.get("comic", ""), x.get("chapter", ""), prog, x.get("updated_at", "")))
            self._mine_hist_map[iid] = x
        self.lbl_hist_count.config(text=f"共 {len(hist)} 条")

    def _open_comic_detail(self, comic):
        try:
            _sync_enrich_comic_meta(self.api, comic)
        except Exception:
            pass
        DetailWindow(self.root, self.api, comic, None, self.add_dl, self.download_dir,
                     reader_mode=self.reader_mode.get(), reader_zoom=self.reader_zoom.get(),
                     on_reader_change=self._on_reader_setting_changed)

    def _mine_open_fav(self):
        sel = self.tree_myfav.selection()
        if not sel:
            return
        x = self._mine_fav_map.get(sel[0])
        if not x:
            return
        if not x.get("path_word"):
            messagebox.showinfo("提示", "该收藏缺少 path_word，无法打开在线详情")
            return
        self._open_comic_detail({"name": x.get("name", ""), "path_word": x.get("path_word", ""),
                                 "cover": x.get("cover", ""),
                                 "author": [{"name": x.get("author", "")}] if x.get("author") else []})

    def _mine_remove_fav(self):
        sel = self.tree_myfav.selection()
        if not sel:
            return
        x = self._mine_fav_map.get(sel[0])
        if not x:
            return
        items = [v for v in local_favs()
                 if not (v.get("path_word") == x.get("path_word")
                         and v.get("name") == x.get("name"))]
        _save_json_list(LOCAL_FAVS_FILE, items)
        self._refresh_mine_lists()
        self._status("已移除收藏")

    def _mine_fav_rightclick(self, event):
        row = self.tree_myfav.identify_row(event.y)
        if not row:
            return
        self.tree_myfav.selection_set(row)
        x = self._mine_fav_map.get(row) or {}
        menu = tk.Menu(self.root, tearoff=0)
        menu.add_command(label="📖 打开详情", command=self._mine_open_fav)
        menu.add_command(label="移除收藏", command=self._mine_remove_fav)
        menu.add_separator()
        menu.add_command(label="📋 复制漫画名",
                         command=lambda n=x.get("name", ""): (
                             self.root.clipboard_clear(), self.root.clipboard_append(n),
                             self._status(f"已复制: {n[:30]}")))
        menu.post(event.x_root, event.y_root)

    def _mine_open_hist(self):
        sel = self.tree_myhist.selection()
        if not sel:
            return
        x = self._mine_hist_map.get(sel[0])
        if not x:
            return
        if x.get("path_word"):
            self._open_comic_detail({"name": x.get("comic", ""),
                                     "path_word": x.get("path_word", "")})
        else:
            messagebox.showinfo("提示", "这条记录没有 path_word，无法打开在线详情\n（本地阅读记录可直接在「本地库存」里打开）")

    def _mine_remove_hist(self):
        sel = self.tree_myhist.selection()
        if not sel:
            return
        x = self._mine_hist_map.get(sel[0])
        if not x:
            return
        items = [v for v in reading_history() if v.get("key") != x.get("key")]
        _save_json_list(READING_HISTORY_FILE, items)
        self._refresh_mine_lists()
        self._status("已移除阅读记录")

    def _mine_clear_hist(self):
        if not messagebox.askyesno("确认", "清空全部阅读记录？", parent=self.root):
            return
        _save_json_list(READING_HISTORY_FILE, [])
        self._refresh_mine_lists()
        self._status("阅读记录已清空")

    def _page_settings(self):
        # ===== 可滚动设置页 =====
        outer = ttk.Frame(self.nb)

        # Canvas + 垂直滚动条
        canvas = tk.Canvas(outer, highlightthickness=0)
        vsb = ttk.Scrollbar(outer, orient=tk.VERTICAL, command=canvas.yview)
        self.acct_frame = ttk.Frame(canvas)

        self.acct_frame.bind("<Configure>",
                             lambda e: canvas.configure(scrollregion=canvas.bbox("all")))
        _canvas_window = canvas.create_window((0, 0), window=self.acct_frame, anchor="nw")

        canvas.configure(yscrollcommand=vsb.set)

        # 鼠标滚轮绑定到 canvas（仅在此页面生效）
        def _on_mousewheel(event):
            canvas.yview_scroll(int(-1 * (event.delta / 120)), "units")
        canvas.bind("<MouseWheel>", _on_mousewheel)  # Windows
        self.acct_frame.bind("<MouseWheel>", _on_mousewheel)

        # 网格布局：canvas 占据全部空间，scrollbar 在右侧
        canvas.grid(row=0, column=0, sticky="nsew")
        vsb.grid(row=0, column=1, sticky="ns")
        outer.rowconfigure(0, weight=1)
        outer.columnconfigure(0, weight=1)

        # 让内容随窗口宽度自适应
        def _on_canvas_configure(event):
            canvas.itemconfig(_canvas_window, width=event.width)
        canvas.bind("<Configure>", _on_canvas_configure)

        # ===== 核心设置 =====
        sf = ttk.LabelFrame(self.acct_frame, text="核心设置", padding=14)
        sf.pack(fill=tk.X, pady=(0, 10))

        ttk.Label(sf, text="API地址：").grid(row=0, column=0, sticky=tk.W, pady=4)
        api_names = list(API_OPTIONS.keys())
        self.cb_api = ttk.Combobox(sf, values=api_names, state="readonly", width=24)
        self.cb_api.set(self.api_name)
        self.cb_api.grid(row=0, column=1, sticky=tk.W, padx=(10, 4), pady=4)
        self.cb_api.bind("<<ComboboxSelected>>", self._on_api_change)
        ttk.Button(sf, text="+ 添加", command=self._add_custom_api, width=6).grid(row=0, column=2, sticky=tk.W, padx=2, pady=4)
        ttk.Button(sf, text="- 删除", command=self._delete_api, width=6).grid(row=0, column=3, sticky=tk.W, padx=2, pady=4)
        # 【v167】API 测速：实测各域名章节获取速度
        ttk.Button(sf, text="⚡ 测速", command=self._api_speed_test,
                   width=7).grid(row=0, column=4, sticky=tk.W, padx=(6, 0), pady=4)

        ttk.Label(sf, text="下载目录：").grid(row=1, column=0, sticky=tk.W, pady=4)
        self.lbl_dir = ttk.Label(sf, text=self.download_dir, foreground="#666", wraplength=400)
        self.lbl_dir.grid(row=2, column=0, sticky=tk.W, padx=(0, 10), columnspan=2)
        ttk.Button(sf, text="更改", command=self._pick_dir).grid(row=2, column=2, sticky=tk.W)

        # 封面缓存目录
        ttk.Label(sf, text="封面目录：").grid(row=3, column=0, sticky=tk.W, pady=(8, 0))
        self.lbl_cover_dir = ttk.Label(sf,
            text=self.cover_dir if self.cover_dir else f"(默认) {os.path.join(self.download_dir, '_covers')}",
            foreground="#666", wraplength=400)
        self.lbl_cover_dir.grid(row=4, column=0, sticky=tk.W, padx=(0, 10), columnspan=2)
        ttk.Button(sf, text="选择", command=self._pick_cover_dir).grid(row=4, column=2, sticky=tk.W)
        ttk.Button(sf, text="重置", command=self._reset_cover_dir,
                   width=6).grid(row=4, column=3, sticky=tk.W, padx=(4, 0))

        ttk.Label(sf, text="画质：").grid(row=5, column=0, sticky=tk.W, pady=(12, 0))
        ttk.Checkbutton(sf, text="高清画质", variable=self.high_quality,
                        command=self._save_config).grid(row=5, column=1, sticky=tk.W, pady=(12, 0), columnspan=2)

        # 自动回退域名开关
        ttk.Label(sf, text="域名回退：").grid(row=6, column=0, sticky=tk.W, pady=(12, 0))
        ttk.Checkbutton(sf, text="自动尝试下一个域名 (关闭则仅使用上方选中的API)",
                        variable=self.enable_fallback,
                        command=self._on_fallback_toggle).grid(row=6, column=1, sticky=tk.W, pady=(12, 0), columnspan=2)

        # 完成弹窗开关
        ttk.Label(sf, text="完成提示：").grid(row=7, column=0, sticky=tk.W, pady=(12, 0))
        ttk.Checkbutton(sf, text="下载全部完成后弹窗提示",
                        variable=self.show_done_popup,
                        command=self._save_config).grid(row=7, column=1, sticky=tk.W, pady=(12, 0), columnspan=2)

        # ===== 阅读器设置 =====
        rf = ttk.LabelFrame(self.acct_frame, text="阅读器设置", padding=14)
        rf.pack(fill=tk.X, pady=(0, 10))

        # 模式
        ttk.Label(rf, text="阅读模式：").grid(row=0, column=0, sticky=tk.W, pady=4)
        mode_labels = ["单页 (右→左)", "单页 (左→右)", "双页 (右→左)", "双页 (左→右)",
                       "上下滚动", "连续拼接"]
        # 双向映射：key <-> 标签
        mode_key_to_label = {
            "single_rtl": "单页 (右→左)", "single_ltr": "单页 (左→右)",
            "double_rtl": "双页 (右→左)", "double_ltr": "双页 (左→右)",
            "vertical":   "上下滚动",     "webtoon":    "连续拼接",
        }
        mode_label_to_key = {v: k for k, v in mode_key_to_label.items()}
        # 当前 key 对应的标签
        current_mode_label = mode_key_to_label.get(self.reader_mode.get(), "单页 (右→左)")
        self.cb_reader_mode = ttk.Combobox(rf, values=mode_labels,
                                            state="readonly", width=18)
        self.cb_reader_mode.set(current_mode_label)
        self.cb_reader_mode.grid(row=0, column=1, sticky=tk.W, padx=10, pady=4)

        def _on_settings_mode_change(event=None):
            label = self.cb_reader_mode.get()
            key = mode_label_to_key.get(label, "single_rtl")
            self.reader_mode.set(key)
            self._save_config()
        self.cb_reader_mode.bind("<<ComboboxSelected>>", _on_settings_mode_change)

        # 缩放
        ttk.Label(rf, text="缩放方式：").grid(row=1, column=0, sticky=tk.W, pady=4)
        zoom_options = ["适应宽度", "适应高度", "100%", "150%", "200%"]
        self.cb_reader_zoom = ttk.Combobox(rf, values=zoom_options,
                                            state="readonly", width=18)
        if self.reader_zoom.get() not in zoom_options:
            self.reader_zoom.set("适应宽度")
        self.cb_reader_zoom.set(self.reader_zoom.get())
        self.cb_reader_zoom.grid(row=1, column=1, sticky=tk.W, padx=10, pady=4)

        def _on_settings_zoom_change(event=None):
            self.reader_zoom.set(self.cb_reader_zoom.get())
            self._save_config()
        self.cb_reader_zoom.bind("<<ComboboxSelected>>", _on_settings_zoom_change)

        ttk.Label(rf, text="（在阅读器内调整也会自动同步到此处）",
                  foreground="#888").grid(row=2, column=0, columnspan=2, sticky=tk.W, pady=(8, 0))

        # ===== 元数据缓存设置 =====
        cf = ttk.LabelFrame(self.acct_frame, text="元数据缓存", padding=14)
        cf.pack(fill=tk.X, pady=(0, 10))

        cache_row = ttk.Frame(cf)
        cache_row.pack(fill=tk.X)
        ttk.Label(cache_row, text="缓存目录：").pack(side=tk.LEFT)
        self.lbl_cache_dir = ttk.Label(cache_row, text="", foreground="#666", width=30)
        self.lbl_cache_dir.pack(side=tk.LEFT, padx=(4, 4))
        ttk.Button(cache_row, text="更改", command=self._pick_cache_dir, width=8).pack(side=tk.LEFT, padx=2)

        # 加载缓存目录 + 大小
        _cache_dir = self._get_meta_cache_dir()
        self.lbl_cache_dir.config(text=_cache_dir)
        # 计算缓存大小
        self._cache_size_var = tk.StringVar(value="计算中...")
        self._update_cache_size_display(cf)

        cache_row2 = ttk.Frame(cf)
        cache_row2.pack(fill=tk.X, pady=(6, 0))
        ttk.Label(cache_row2, text="缓存大小：").pack(side=tk.LEFT)
        ttk.Label(cache_row2, textvariable=self._cache_size_var,
                  foreground="#666").pack(side=tk.LEFT, padx=(4, 12))
        ttk.Button(cache_row2, text="🗑 清除缓存",
                   command=self._clear_meta_cache, width=14).pack(side=tk.LEFT)
        ttk.Label(cache_row2, text="（缓存漫画元数据，不包含图片）",
                  foreground="#888", font=("", 8)).pack(side=tk.LEFT, padx=(8, 0))

        # ===== 打包设置 =====
        pf = ttk.LabelFrame(self.acct_frame, text="打包设置", padding=14)
        pf.pack(fill=tk.X, pady=(0, 10))

        row_pack = ttk.Frame(pf)
        row_pack.pack(fill=tk.X)
        ttk.Label(row_pack, text="默认打包目录：").pack(side=tk.LEFT)
        self.lbl_settings_pack_dir = ttk.Label(row_pack, text="(未选择)", foreground="#888", width=30)
        self.lbl_settings_pack_dir.pack(side=tk.LEFT, padx=(0, 4))
        ttk.Button(row_pack, text="选择目录", command=self._settings_pick_pack_dir, width=8).pack(side=tk.LEFT, padx=2)

        # 加载持久化的打包目录
        try:
            if os.path.exists(CONFIG_FILE):
                with open(CONFIG_FILE, "r", encoding="utf-8") as _f:
                    _pc = json.load(_f)
                _pack_dir = _pc.get("pack_output_dir", "")
                if _pack_dir:
                    self.lbl_settings_pack_dir.config(text=_pack_dir, foreground="#333")
        except Exception:
            pass

        # ===== 超分设置 =====
        srf = ttk.LabelFrame(self.acct_frame, text="超分设置（图片增强清晰度）", padding=14)
        srf.pack(fill=tk.X, pady=(0, 10))

        sr_row1 = ttk.Frame(srf)
        sr_row1.pack(fill=tk.X)
        ttk.Label(sr_row1, text="默认输出目录：").pack(side=tk.LEFT)
        self.lbl_settings_sr_dir = ttk.Label(sr_row1, text="(未选择)", foreground="#888", width=30)
        self.lbl_settings_sr_dir.pack(side=tk.LEFT, padx=(0, 4))
        ttk.Button(sr_row1, text="选择目录", command=self._settings_pick_sr_dir, width=8).pack(side=tk.LEFT, padx=2)

        sr_row2 = ttk.Frame(srf)
        sr_row2.pack(fill=tk.X, pady=(6, 0))

        # 左侧：倍数选择
        sr_left = ttk.Frame(sr_row2)
        sr_left.pack(side=tk.LEFT)
        ttk.Label(sr_left, text="默认倍数：").pack(side=tk.LEFT)
        self.settings_sr_scale = tk.IntVar(value=2)
        for sc in (2, 4):
            ttk.Radiobutton(sr_left, text=f"{sc}x ({'高清' if sc==2 else '超清'})",
                            variable=self.settings_sr_scale, value=sc,
                            command=self._save_sr_settings_config).pack(side=tk.LEFT, padx=6)

        # 右侧：后端选择 + 显卡列表（拉开间距）
        sr_right = ttk.Frame(sr_row2)
        sr_right.pack(side=tk.RIGHT, padx=(20, 0))
        ttk.Label(sr_right, text="后端：").pack(side=tk.LEFT)
        self.settings_sr_backend = tk.StringVar(value="pil")
        self.cbo_settings_sr_backend = ttk.Combobox(
            sr_right, textvariable=self.settings_sr_backend,
            values=["pil", "realesrgan"], width=12, state="readonly")
        self.cbo_settings_sr_backend.pack(side=tk.LEFT, padx=4)
        self.cbo_settings_sr_backend.bind("<<ComboboxSelected>>",
                                         lambda e: self._on_settings_sr_backend_changed())

        # 显卡选择（仅 realesrgan 时显示）
        self.frm_settings_gpu = ttk.Frame(sr_right)
        self.frm_settings_gpu.pack(side=tk.LEFT, padx=(10, 0))
        ttk.Label(self.frm_settings_gpu, text="显卡:").pack(side=tk.LEFT, padx=(0, 2))
        self.settings_sr_gpu_name = tk.StringVar(value="")
        self.settings_sr_gpu_id = tk.IntVar(value=0)
        self.cbo_settings_sr_gpu = ttk.Combobox(
            self.frm_settings_gpu, textvariable=self.settings_sr_gpu_name,
            values=[], width=24, state="readonly")
        self.cbo_settings_sr_gpu.pack(side=tk.LEFT, padx=2)
        self.cbo_settings_sr_gpu.bind("<<ComboboxSelected>>",
                                      lambda e: self._save_sr_settings_config())
        # 初始填充 GPU 列表 + 设置可见性
        self._settings_refresh_gpu_list()
        self._settings_update_gpu_visibility()

        sr_row3 = ttk.Frame(srf)
        sr_row3.pack(fill=tk.X, pady=(6, 0))
        ttk.Label(sr_row3, text="说明：",
                  foreground="#888", font=("", 8)).pack(side=tk.LEFT)
        ttk.Label(sr_row3,
                  text="PIL=软件超分(快/无需显卡)  |  "
                       "Real-ESRGAN=AI超分(可选GPU/SwiftShader CPU)",
                  foreground="#888", font=("", 8)).pack(side=tk.LEFT)

        sr_row4 = ttk.Frame(srf)
        sr_row4.pack(fill=tk.X, pady=(6, 0))
        ttk.Label(sr_row4, text="✅ AI 超分引擎已内置（Real-ESRGAN v0.2.5，含10个模型）",
                  foreground="#2e7d32", font=("", 9)).pack(side=tk.LEFT)

        # 加载持久化的超分设置
        try:
            if os.path.exists(CONFIG_FILE):
                with open(CONFIG_FILE, "r", encoding="utf-8") as _f:
                    _sc = json.load(_f)
                _sr_dir = _sc.get("sr_output_dir", "")
                if _sr_dir:
                    self.lbl_settings_sr_dir.config(text=_sr_dir, foreground="#333")
                self.settings_sr_scale.set(_sc.get("sr_scale", 2))
                # 兼容旧版 sr_device → sr_backend
                _sb = _sc.get("sr_backend", "pil")
                if "sr_backend" not in _sc:
                    _old_dev = _sc.get("sr_device", "auto")
                    _sb = {"auto": "realesrgan", "gpu": "realesrgan",
                           "cpu": "pil"}.get(_old_dev, "pil")
                self.settings_sr_backend.set(_sb if _sb in ("pil", "realesrgan") else "pil")
                self.settings_sr_gpu_id.set(_sc.get("sr_gpu_id", 0))
                # 同步 GPU 名称下拉（含 SwiftShader CPU 选项）
                self._settings_update_gpu_visibility()
                _saved_gid = self.settings_sr_gpu_id.get()
                if _saved_gid == _SR_CPU_DEVICE_ID:
                    self.settings_sr_gpu_name.set(_SR_CPU_LABEL)
                else:
                    gpus = _get_re_gpu_list()
                    if gpus:
                        for gid, gname in gpus:
                            if gid == _saved_gid:
                                self.settings_sr_gpu_name.set(f"GPU {gid} - {gname}")
                                break
        except Exception:
            pass

        # ===== 账号（折叠） =====
        af = ttk.LabelFrame(self.acct_frame, text="  账号（点击展开）  ", padding=14)
        af.pack(fill=tk.X)
        self._login_visible = tk.BooleanVar(value=False)

        # 登录控件（初始隐藏）
        self._login_frame = ttk.Frame(af)
        ttk.Label(self._login_frame, text="用户名：").grid(row=0, column=0, sticky=tk.W, pady=4)
        self.entry_user = ttk.Entry(self._login_frame, width=28)
        self.entry_user.grid(row=0, column=1, sticky=tk.W, padx=10, pady=4)

        ttk.Label(self._login_frame, text="密码：").grid(row=1, column=0, sticky=tk.W, pady=4)
        self.entry_pwd = ttk.Entry(self._login_frame, width=28, show="*")
        self.entry_pwd.grid(row=1, column=1, sticky=tk.W, padx=10, pady=4)
        self.entry_pwd.bind("<Return>", lambda e: self._do_login())

        bf = ttk.Frame(self._login_frame)
        bf.grid(row=2, column=1, sticky=tk.W, padx=10, pady=(8, 0))
        ttk.Button(bf, text="登录", command=self._do_login, width=10).pack(side=tk.LEFT, padx=(0, 6))
        ttk.Button(bf, text="退出", command=self._do_logout, width=10).pack(side=tk.LEFT)

        self.lbl_user = ttk.Label(self._login_frame, text="未登录", foreground="#999")
        self.lbl_user.grid(row=0, column=2, rowspan=2, padx=20)

        # Token 控件
        tf = ttk.Frame(self._login_frame)
        tf.grid(row=3, column=0, columnspan=3, sticky=tk.EW, pady=(8, 0))
        ttk.Label(tf, text="Token：").pack(side=tk.LEFT)
        self.entry_token = ttk.Entry(tf, width=40)
        self.entry_token.pack(side=tk.LEFT, padx=10, fill=tk.X, expand=True)
        ttk.Button(tf, text="应用", command=self._apply_token, width=8).pack(side=tk.LEFT)

        # 折叠/展开绑定
        af.bind("<Button-1>", self._toggle_login_section)
        af.label_bind_id = af.bind("<Button-1>", self._toggle_login_section)
        # 也绑定 label 上的点击
        for child in af.winfo_children():
            if isinstance(child, ttk.Label):
                pass  # LabelFrame 的标题标签需要特殊处理

        return outer

    def _get_meta_cache_dir(self):
        """获取当前的元数据缓存目录（类方法，读取配置）。"""
        return _get_meta_cache_dir()

    def _get_meta_cache_size(self):
        """计算当前缓存目录的总大小（字节）。"""
        d = self._get_meta_cache_dir()
        if not os.path.isdir(d):
            return 0
        total = 0
        try:
            for root, dirs, files in os.walk(d):
                for f in files:
                    try:
                        total += os.path.getsize(os.path.join(root, f))
                    except Exception:
                        pass
        except Exception:
            pass
        return total

    def _format_size(self, size):
        """将字节数格式化为可读字符串。"""
        if size < 1024:
            return f"{size} B"
        elif size < 1024 * 1024:
            return f"{size / 1024:.1f} KB"
        else:
            return f"{size / (1024 * 1024):.1f} MB"

    def _update_cache_size_display(self, parent_widget=None):
        """更新缓存大小显示。"""
        def worker():
            sz = self._get_meta_cache_size()
            txt = self._format_size(sz)
            try:
                self._cache_size_var.set(txt)
            except Exception:
                pass
        threading.Thread(target=worker, daemon=True).start()

    def _pick_cache_dir(self):
        """更改元数据缓存目录。"""
        current = self._get_meta_cache_dir()
        d = filedialog.askdirectory(title="选择元数据缓存目录", initialdir=current, parent=self.root)
        if not d:
            return
        # 保存到配置
        try:
            cfg = {}
            if os.path.exists(CONFIG_FILE):
                with open(CONFIG_FILE, "r", encoding="utf-8") as f:
                    cfg = json.load(f)
            cfg["meta_cache_dir"] = d
            with open(CONFIG_FILE, "w", encoding="utf-8") as f:
                json.dump(cfg, f, ensure_ascii=False, indent=2)
        except Exception:
            pass
        self.lbl_cache_dir.config(text=d)
        self._update_cache_size_display()
        messagebox.showinfo("完成", f"缓存目录已更改为:\n{d}\n\n已有缓存文件需要手动迁移。")

    def _clear_meta_cache(self):
        """清除所有元数据缓存。"""
        d = self._get_meta_cache_dir()
        if not os.path.isdir(d):
            messagebox.showinfo("提示", "缓存目录不存在，无需清除。")
            return
        try:
            import shutil
        except ImportError:
            pass
        sz = self._format_size(self._get_meta_cache_size())
        if not messagebox.askyesno("确认清除",
                                   f"确定要删除所有漫画元数据缓存吗？\n\n"
                                   f"缓存目录: {d}\n"
                                   f"当前占用: {sz}\n\n"
                                   f"（不影响已下载的漫画和章节数据）"):
            return
        try:
            shutil.rmtree(d)
            self._cache_size_var.set("0 B")
            self._status("元数据缓存已清除")
            messagebox.showinfo("完成", f"缓存已清除，释放约 {sz} 存储空间。")
        except Exception as e:
            messagebox.showerror("错误", f"清除缓存失败:\n{e}")

    def _toggle_login_section(self, event=None):
        """切换登录区域的显示/隐藏"""
        self._login_visible.set(not self._login_visible.get())
        if self._login_visible.get():
            self._login_frame.pack(fill=tk.X, pady=(8, 0))
        else:
            self._login_frame.forget()

    def _settings_pick_pack_dir(self):
        """设置页面：选择打包输出目录"""
        d = filedialog.askdirectory(title="选择默认打包输出目录", parent=self.root)
        if d:
            self.lbl_settings_pack_dir.config(text=d, foreground="#333")
            # 持久化到配置文件
            try:
                cfg = {}
                if os.path.exists(CONFIG_FILE):
                    with open(CONFIG_FILE, "r", encoding="utf-8") as f:
                        cfg = json.load(f)
                cfg["pack_output_dir"] = d
                with open(CONFIG_FILE, "w", encoding="utf-8") as f:
                    json.dump(cfg, f, ensure_ascii=False, indent=2)
                self._status(f"打包目录已设置为: {d}")
            except Exception:
                pass

    def _settings_pick_sr_dir(self):
        """设置页面：选择超分输出目录"""
        d = filedialog.askdirectory(title="选择默认超分输出目录", parent=self.root)
        if d:
            self.lbl_settings_sr_dir.config(text=d, foreground="#333")
            try:
                cfg = {}
                if os.path.exists(CONFIG_FILE):
                    with open(CONFIG_FILE, "r", encoding="utf-8") as f:
                        cfg = json.load(f)
                cfg["sr_output_dir"] = d
                with open(CONFIG_FILE, "w", encoding="utf-8") as f:
                    json.dump(cfg, f, ensure_ascii=False, indent=2)
                self._status(f"超分输出目录已设置为: {d}")
            except Exception:
                pass

    def _save_sr_settings_config(self):
        """设置页面：保存超分倍数/后端/显卡配置"""
        try:
            cfg = {}
            if os.path.exists(CONFIG_FILE):
                with open(CONFIG_FILE, "r", encoding="utf-8") as f:
                    cfg = json.load(f)
            cfg["sr_scale"] = self.settings_sr_scale.get()
            cfg["sr_backend"] = self.settings_sr_backend.get()
            # 从 GPU 名称中提取 ID
            _gn = self.settings_sr_gpu_name.get()
            if _gn == _SR_CPU_LABEL:
                cfg["sr_gpu_id"] = _SR_CPU_DEVICE_ID
            elif _gn and _gn.startswith("GPU "):
                try:
                    cfg["sr_gpu_id"] = int(_gn.split(" - ")[0].replace("GPU ", "").strip())
                except (ValueError, IndexError):
                    pass
            with open(CONFIG_FILE, "w", encoding="utf-8") as f:
                json.dump(cfg, f, ensure_ascii=False, indent=2)
        except Exception:
            pass

    def _settings_refresh_gpu_list(self):
        """设置页：填充 GPU 下拉列表（含 SwiftShader CPU 选项）"""
        gpus = _get_re_gpu_list()
        if gpus:
            display_values = [f"GPU {gid} - {gname}" for gid, gname in gpus]
        else:
            display_values = []
        # 末尾追加 SwiftShader CPU 软件AI选项
        display_values.append(_SR_CPU_LABEL)
        self.cbo_settings_sr_gpu["values"] = display_values
        if not self.settings_sr_gpu_name.get() or self.settings_sr_gpu_name.get() not in display_values:
            default_val = display_values[0] if display_values else "(无可用设备)"
            self.settings_sr_gpu_name.set(default_val)

    def _settings_update_gpu_visibility(self):
        """设置页：根据后端选择显示/隐藏显卡下拉框"""
        if self.settings_sr_backend.get() == "realesrgan":
            self.frm_settings_gpu.pack(side=tk.LEFT, padx=(10, 0))
        else:
            self.frm_settings_gpu.pack_forget()

    def _on_settings_sr_backend_changed(self, event=None):
        """设置页后端切换回调"""
        self._settings_update_gpu_visibility()
        self._save_sr_settings_config()

    def _download_re_backend(self):
        """下载 Real-ESRGAN AI 超分引擎到 exe 同目录（带进度显示）"""
        import threading
        target_dir = os.path.dirname(sys.executable)
        # 如果是开发模式（python.exe），放到当前脚本目录
        if target_dir and "python" in os.path.basename(target_dir).lower():
            target_dir = os.path.dirname(os.path.abspath(__file__))

        btn_text = "📥 下载 AI 超分引擎 (Real-ESRGAN)"
        # 找到按钮并禁用
        for widget in self.winfo_children():
            self._disable_btn_by_text(widget, btn_text)

        self.lbl_re_status.config(text="正在连接下载服务器...", foreground="#1976d2")

        def _dl_thread():
            try:
                url = ("https://github.com/xinntao/Real-ESRGAN/releases/"
                       "download/v0.2.5.0/realesrgan-ncnn-vulkan-20220424-windows.zip")
                zip_path = os.path.join(target_dir, "realesrgan-ncnn-vulkan.zip")

                # 带进度的下载
                import urllib.request

                def _progress_hook(count, block_size, total_size):
                    if total_size > 0:
                        downloaded = count * block_size
                        pct = min(downloaded * 100 // total_size, 100)
                        mb_down = downloaded / 1024 / 1024
                        mb_total = total_size / 1024 / 1024
                        self.after(0, lambda p=pb, m=mb, t=mt: self.lbl_re_status.config(
                            text=f"下载中... {p}% ({m:.1f}/{t:.1f}MB)", foreground="#1976d2"))
                    else:
                        self.after(0, lambda: self.lbl_re_status.config(
                            text="下载中... (未知大小)", foreground="#1976d2"))

                # 先获取文件大小用于进度显示
                try:
                    req = urllib.request.Request(url, method='HEAD')
                    resp = urllib.request.urlopen(req, timeout=15)
                    total_bytes = int(resp.headers.get('Content-Length', 0))
                    resp.close()
                except Exception:
                    total_bytes = 0

                pb_val = [0]  # 用列表以便在闭包中修改
                pb_mb = [0.0]
                pb_mt = [total_bytes / 1024 / 1024 if total_bytes else 0]

                def _reporthook(count, block_size, total_size):
                    if total_size > 0:
                        downloaded = min(count * block_size, total_size)
                        pct = int(downloaded * 100 // total_size)
                        mb_d = downloaded / 1024 / 1024
                        mb_t = total_size / 1024 / 1022
                        pb_val[0] = pct
                        pb_mb[0] = mb_d
                        pb_mt[0] = mb_t
                        self.after(0, lambda p=pct, m=mb_d, t=mb_t: self.lbl_re_status.config(
                            text=f"下载中... {p}% ({m:.1f}/{t:.1f}MB)", foreground="#1976d2"))
                    else:
                        mb_d = count * block_size / 1024 / 1024
                        self.after(0, lambda m=mb_d: self.lbl_re_status.config(
                            text=f"下载中... ({m:.1f}MB)", foreground="#1976d2"))

                urllib.request.urlretrieve(url, zip_path, _reporthook)

                # 解压
                self.after(0, lambda: self.lbl_re_status.config(
                    text="下载完成，正在解压...", foreground="#1976d2"))
                import zipfile
                with zipfile.ZipFile(zip_path, 'r') as zf:
                    zf.extractall(target_dir)
                os.remove(zip_path)

                self.after(0, lambda: self.lbl_re_status.config(
                    text="✅ 下载完成！Real-ESRGAN 已就绪（重启软件生效）", foreground="#2e7d32"))
            except Exception as e:
                err_msg = str(e)
                # 截断过长的错误信息
                if len(err_msg) > 120:
                    err_msg = err_msg[:120] + "..."
                self.after(0, lambda e=err_msg: self.lbl_re_status.config(
                    text=f"❌ 下载失败: {e}", foreground="#d32f2f"))
            finally:
                self.after(0, lambda: self._enable_btn_by_text(self, btn_text))

        threading.Thread(target=_dl_thread, daemon=True).start()

    def _disable_btn_by_text(self, parent, text):
        """递归查找按钮并禁用"""
        for w in parent.winfo_children():
            if isinstance(w, ttk.Button) and (w.cget("text") or "") == text:
                w.config(state=tk.DISABLED)
                return
            self._disable_btn_by_text(w, text)

    def _enable_btn_by_text(self, parent, text):
        """递归查找按钮并启用"""
        for w in parent.winfo_children():
            if isinstance(w, ttk.Button) and (w.cget("text") or "") == text:
                w.config(state=tk.NORMAL)
                return
            self._enable_btn_by_text(w, text)

    def _do_login(self):
        u = self.entry_user.get().strip()
        p = self.entry_pwd.get().strip()
        if not u or not p:
            messagebox.showinfo("提示", "请输入用户名和密码")
            return
        self._status("正在登录...")
        
        # 登录策略（参考 copymanga-downloader）：
        # api.copy4000.com 是当前网页端 www.copy4000.com 对应的 Web API (platform=1)
        # api.copy202601.com 也是网页共享用户库，但部分端点有问题 (App API platform=3)
        # 其他域名有独立用户库，不支持收藏等功能
        _PRIMARY_WEB = ("api.copy4000.com", "https://api.copy4000.com/api/v3")
        _PRIMARY_APP = ("api.copy202601.com", "https://api.copy202601.com/api/v3")
        _LOGIN_FALLBACKS = [
            ("api.2025copy.com", "https://api.2025copy.com/api/v3"),
            ("api.copy3000.com", "https://api.copy3000.com/api/v3"),
        ]
        
        def w():
            last_err = ""
            
            # Step 1: 优先尝试 api.copy4000.com (Web API，当前网页端共享用户库)
            if self.api.base_url != _PRIMARY_WEB[1]:
                try:
                    tmp_api = API(base_url=_PRIMARY_WEB[1])
                    tmp_api.login(u, p)
                    info = tmp_api.profile()
                    nick = info.get("nickname", u)
                    self.api.token = tmp_api.token
                    self.api_name = _PRIMARY_WEB[0]
                    self.api.base_url = _PRIMARY_WEB[1]
                    self.api.platform = "1"  # Web API
                    self.root.after(0, lambda n=nick: (
                        self.cb_api.set(_PRIMARY_WEB[0]),
                        self.lbl_user.config(text=f"已登录: {n}", foreground="#2e7d32")
                    ))
                    self._save_config()
                    self.root.after(0, lambda: self._status(
                        f"登录成功: {nick} (Web API — 支持收藏/详情/所有功能)"))
                    return
                except Exception as e:
                    err = str(e)
                    if "不存在" not in err and "not exist" not in err.lower() and "not found" not in err.lower():
                        last_err = err
            
            # Step 2: 尝试 api.copy202601.com (App API，网页共享用户库)
            if self.api.base_url != _PRIMARY_APP[1]:
                try:
                    tmp_api = API(base_url=_PRIMARY_APP[1])
                    tmp_api.login(u, p)
                    info = tmp_api.profile()
                    nick = info.get("nickname", u)
                    self.api.token = tmp_api.token
                    self.api_name = _PRIMARY_APP[0]
                    self.api.base_url = _PRIMARY_APP[1]
                    self.api.platform = "3"  # App API
                    self.root.after(0, lambda n=nick: (
                        self.cb_api.set(_PRIMARY_APP[0]),
                        self.lbl_user.config(text=f"已登录: {n}", foreground="#2e7d32")
                    ))
                    self._save_config()
                    self.root.after(0, lambda: self._status(
                        f"登录成功: {nick} (App API，支持收藏)"))
                    return
                except Exception as e:
                    err = str(e)
                    if "不存在" not in err and "not exist" not in err.lower() and "not found" not in err.lower():
                        last_err = err
            
            # Step 3: 2025copy 就是当前 API，直接用它登录
            if self.api.base_url == _PRIMARY_WEB[1]:
                try:
                    self.api.login(u, p)
                    info = self.api.profile()
                    nick = info.get("nickname", u)
                    self.root.after(0, lambda n=nick: self.lbl_user.config(
                        text=f"已登录: {n}", foreground="#2e7d32"))
                    self._save_config()
                    self.root.after(0, lambda: self._status(f"登录成功: {nick} (Web API)"))
                    return
                except Exception as e:
                    err = str(e)
                    if "不存在" not in err and "not exist" not in err.lower() and "not found" not in err.lower():
                        last_err = err
            
            # Step 4: 尝试当前选中的 API（如果它是 manga2026/2024manga 等独立库域名）
            if self.api.base_url not in (_PRIMARY_WEB[1], _PRIMARY_APP[1]):
                try:
                    self.api.login(u, p)
                    info = self.api.profile()
                    nick = info.get("nickname", u)
                    self.root.after(0, lambda n=nick: self.lbl_user.config(
                        text=f"已登录: {n}", foreground="#e65100"))
                    self._save_config()
                    self.root.after(0, lambda: self._status(
                        f"登录成功: {nick}\n⚠️ 当前 API 可能不支持收藏/详情，建议使用 {_PRIMARY_WEB[0]}"))
                    return
                except Exception as e:
                    err = str(e)
                    if "不存在" not in err and "not exist" not in err.lower() and "not found" not in err.lower():
                        last_err = err
            
            # Step 5: 最后尝试其他回退域名
            for name, url in _LOGIN_FALLBACKS:
                if url == self.api.base_url:
                    continue
                try:
                    tmp_api = API(base_url=url)
                    tmp_api.login(u, p)
                    info = tmp_api.profile()
                    nick = info.get("nickname", u)
                    self.api.token = tmp_api.token
                    self.api_name = name
                    self.api.base_url = url
                    self.root.after(0, lambda n=name, u=url: (
                        self.cb_api.set(n),
                        self._on_api_change_internal(u)
                    ))
                    self.root.after(0, lambda n=nick: (
                        self.lbl_user.config(text=f"已登录: {n}", foreground="#e65100"),
                        self._save_config(),
                        self._status(f"登录成功: {n} (API: {name})\n"
                                     f"⚠️ {name} 不支持收藏/详情，请尝试用相同账号在 {_PRIMARY_WEB[0]} 登录")
                    ))
                    return
                except Exception as e:
                    err = str(e)
                    if "不存在" not in err and "not exist" not in err.lower() and "not found" not in err.lower():
                        last_err = err
            
            # 全部失败
            self.root.after(0, lambda e=last_err: messagebox.showerror(
                "登录失败", e or "所有 API 域名均登录失败，请检查账号密码"))
        
        threading.Thread(target=w, daemon=True).start()

    def _do_logout(self):
        cfg = API_OPTIONS.get(self.api_name, API_OPTIONS[DEFAULT_API_NAME])
        self.api = API(base_url=cfg["url"], app_ver=cfg["version"])
        self.api.enable_fallback = self.enable_fallback.get()
        self.lbl_user.config(text="未登录", foreground="#999")
        self._save_config()
        self._status("已退出")

    def _apply_token(self):
        token = self.entry_token.get().strip()
        if not token:
            messagebox.showinfo("提示", "请粘贴 Token")
            return
        cfg = API_OPTIONS.get(self.api_name, API_OPTIONS[DEFAULT_API_NAME])
        self.api = API(token, base_url=cfg["url"], app_ver=cfg["version"])
        self.api.enable_fallback = self.enable_fallback.get()
        self._status("正在验证 Token...")
        def w():
            try:
                info = self.api.profile()
                nick = info.get("nickname", "?")
                self.root.after(0, lambda: self.lbl_user.config(
                    text=f"已登录: {nick}", foreground="#2e7d32"))
                self._save_config()
                self.root.after(0, lambda: self._status(f"Token 有效，已登录: {nick}"))
            except Exception as e:
                self.root.after(0, lambda e=e: messagebox.showerror(
                    "错误", f"Token 无效: {e}"))
        threading.Thread(target=w, daemon=True).start()

    def _on_fallback_toggle(self):
        """域名自动回退开关切换"""
        enabled = self.enable_fallback.get()
        self.api.enable_fallback = enabled
        self._save_config()
        if enabled:
            self._status("已开启: 主域名不可用时自动尝试备用域名")
        else:
            cur = urllib.parse.urlparse(self.api.base_url).netloc
            self._status(f"已关闭: 仅使用 {cur} (不再自动切换)")

    def _on_api_change(self, event=None):
        api_name = self.cb_api.get()
        if api_name == self.api_name:
            return
        cfg = API_OPTIONS.get(api_name)
        if not cfg:
            return
        self.api_name = api_name
        token = self.api.token
        self.api = API(token, base_url=cfg["url"], app_ver=cfg["version"])
        self.api.enable_fallback = self.enable_fallback.get()
        if token:
            self.lbl_user.config(text="已切换API (已登录)", foreground="#1976d2")
        else:
            self.lbl_user.config(text="未登录", foreground="#999")
        self._save_config()
        self._status(f"已切换到: {api_name}")
        # reload discover
        self._load_discover()

    def _refresh_api_combobox(self):
        """刷新 API 下拉框列表"""
        self.cb_api["values"] = list(API_OPTIONS.keys())

    def _api_speed_test(self):
        """【v167】打开 API 测速窗口：实测各域名章节获取速度"""
        try:
            ApiSpeedTestWindow(self)
        except Exception as e:
            messagebox.showerror("测速窗口打开失败", str(e))

    def _add_custom_api(self):
        """弹出对话框添加自定义 API 地址"""
        dlg = tk.Toplevel(self.root)
        dlg.title("添加自定义 API")
        dlg.transient(self.root)
        dlg.grab_set()
        dlg.resizable(False, False)
        dlg.geometry("420x220")
        dlg.protocol("WM_DELETE_WINDOW", lambda: None)  # 禁止 X 关闭，只能点按钮

        # 居中显示
        dlg.update_idletasks()
        x = self.root.winfo_x() + (self.root.winfo_width() - 420) // 2
        y = self.root.winfo_y() + (self.root.winfo_height() - 220) // 2
        dlg.geometry(f"+{x}+{y}")

        frm = ttk.Frame(dlg, padding=16)
        frm.pack(fill=tk.BOTH, expand=True)

        ttk.Label(frm, text="名称：", font=("", 10)).grid(row=0, column=0, sticky=tk.W, pady=(0, 6))
        entry_name = ttk.Entry(frm, width=38)
        entry_name.grid(row=0, column=1, pady=(0, 6))
        entry_name.insert(0, "api.example.com")

        ttk.Label(frm, text="URL：", font=("", 10)).grid(row=1, column=0, sticky=tk.W, pady=(0, 6))
        entry_url = ttk.Entry(frm, width=38)
        entry_url.grid(row=1, column=1, pady=(0, 6))
        entry_url.insert(0, "https://api.example.com/api/v3")

        ttk.Label(frm, text="平台类型：", font=("", 10)).grid(row=2, column=0, sticky=tk.W, pady=(0, 6))
        var_platform = tk.StringVar(value="1")
        platform_frm = ttk.Frame(frm)
        platform_frm.grid(row=2, column=1, sticky=tk.W, pady=(0, 6))
        ttk.Radiobutton(platform_frm, text="Web (platform=1)", variable=var_platform, value="1").pack(side=tk.LEFT)
        ttk.Radiobutton(platform_frm, text="App (platform=3)", variable=var_platform, value="3").pack(side=tk.LEFT, padx=(10, 0))

        msg_label = ttk.Label(frm, text="", foreground="#d32f2f", wraplength=380)
        msg_label.grid(row=3, column=0, columnspan=2, sticky=tk.W, pady=(4, 0))

        def _do_add():
            name = entry_name.get().strip()
            url = entry_url.get().strip()
            platform = var_platform.get()

            # 校验
            if not name:
                msg_label.config(text="❌ 请输入名称（如 api.myserver.com）")
                return
            if not url:
                msg_label.config(text="❌ 请输入 URL（如 https://api.xxx.com/api/v3）")
                return
            if not url.startswith("http"):
                url = "https://" + url
            if name in API_OPTIONS:
                msg_label.config(text=f"❌ 名称「{name}」已存在，请换一个")
                return

            # 确定版本号
            version = "2025.08.15" if platform == "1" else "3.0.6"
            app_ver = "3.0.0" if platform == "1" else "3.0.6"

            cfg = {"url": url, "version": version, "platform": platform, "app_ver": app_ver}
            API_OPTIONS[name] = cfg
            self.custom_apis[name] = cfg
            self._refresh_api_combobox()
            self.cb_api.set(name)
            self._on_api_change()  # 切换到新 API
            self._save_config()
            self._status(f"已添加自定义 API: {name}")
            dlg.destroy()

        btn_frm = ttk.Frame(frm)
        btn_frm.grid(row=4, column=0, columnspan=2, sticky=tk.E, pady=(10, 0))
        ttk.Button(btn_frm, text="添加", command=_do_add, width=8).pack(side=tk.RIGHT, padx=(8, 0))
        ttk.Button(btn_frm, text="取消", command=dlg.destroy, width=8).pack(side=tk.RIGHT)

        entry_name.focus_set()
        entry_name.select_range(0, tk.END)
        dlg.bind("<Return>", lambda e: _do_add())
        dlg.bind("<Escape>", lambda e: dlg.destroy())

    def _delete_api(self):
        """删除当前选中的 API 地址（内置保护）"""
        api_name = self.cb_api.get()
        if not api_name:
            return

        # 保护内置 API
        if api_name in _BUILTIN_API_NAMES:
            messagebox.showwarning("无法删除",
                f"「{api_name}」是内置 API 地址，不能删除。\n\n"
                "只能删除用户自行添加的自定义 API。", parent=self.root)
            return

        # 确认删除
        if not messagebox.askyesno("确认删除",
                f"确定要删除自定义 API「{api_name}」吗？\n\n"
                f"URL: {API_OPTIONS[api_name]['url']}", parent=self.root):
            return

        # 如果正在使用被删的 API，先切回默认
        if self.api_name == api_name:
            self.cb_api.set(DEFAULT_API_NAME)
            self._on_api_change()

        # 从字典中移除
        del API_OPTIONS[api_name]
        self.custom_apis.pop(api_name, None)
        self._refresh_api_combobox()
        self._save_config()
        self._status(f"已删除自定义 API: {api_name}")

    def _on_api_change_internal(self, url):
        """内部 API 切换（不触发 UI 事件）"""
        token = self.api.token
        api_name = None
        for k, v in API_OPTIONS.items():
            if v["url"] == url:
                api_name = k
                break
        if not api_name:
            return
        self.api_name = api_name
        self.api = API(token, base_url=url, app_ver=API_OPTIONS.get(api_name, {}).get("version", APP_VER))
        self.api.enable_fallback = self.enable_fallback.get()
        self._save_config()
        self._status(f"已自动切换到: {api_name}")

    def _pick_dir(self):
        d = filedialog.askdirectory(title="选择下载目录", initialdir=self.download_dir)
        if d:
            self.download_dir = d
            self.lbl_dir.config(text=d)
            # 封面目录标签也更新（如果用的是默认路径）
            if not self.cover_dir:
                self.lbl_cover_dir.config(text=f"(默认) {os.path.join(d, '_covers')}")
            self._save_config()

    def _pick_cover_dir(self):
        """选择封面缓存目录"""
        default_dir = os.path.join(self.download_dir, "_covers")
        initial = self.cover_dir if self.cover_dir else default_dir
        d = filedialog.askdirectory(title="选择封面缓存目录", initialdir=initial)
        if d:
            self.cover_dir = d
            self.lbl_cover_dir.config(text=d)
            os.makedirs(d, exist_ok=True)
            self._save_config()

    def _reset_cover_dir(self):
        """重置封面目录为默认路径"""
        self.cover_dir = ""
        default_path = os.path.join(self.download_dir, "_covers")
        self.lbl_cover_dir.config(text=f"(默认) {default_path}")
        self._save_config()

    # ================================================================
    # Page 1 - Discover
    # ================================================================
    def _page_discover(self):
        f = ttk.Frame(self.nb, padding=10)
        f.columnconfigure(0, weight=1)
        f.rowconfigure(0, weight=1)
        f.rowconfigure(1, weight=0)

        sub = ttk.Notebook(f)
        sub.grid(row=0, column=0, sticky="nsew", pady=(0, 8))

        # ---- latest tab ----
        f1 = ttk.Frame(sub); sub.add(f1, text="最新")
        f1.columnconfigure(0, weight=1); f1.columnconfigure(1, weight=0)
        f1.rowconfigure(0, weight=1)
        self.tree_newest, c1 = self._make_tree(f1)
        c1.grid(row=0, column=0, sticky="nsew")
        self.tree_newest.bind("<<TreeviewSelect>>", lambda e: self._show_preview(e, self.tree_newest))
        self._preview_newest = self._make_preview_panel(f1)
        self._preview_newest.grid(row=0, column=1, sticky="ns", padx=(8, 0))

        # ---- recs tab ----
        f2 = ttk.Frame(sub); sub.add(f2, text="推荐")
        f2.columnconfigure(0, weight=1); f2.columnconfigure(1, weight=0)
        f2.rowconfigure(0, weight=1)
        self.tree_recs, c2 = self._make_tree(f2)
        c2.grid(row=0, column=0, sticky="nsew")
        self.tree_recs.bind("<<TreeviewSelect>>", lambda e: self._show_preview(e, self.tree_recs))
        self._preview_recs = self._make_preview_panel(f2)
        self._preview_recs.grid(row=0, column=1, sticky="ns", padx=(8, 0))

        # ---- ranks tab ----
        f3 = ttk.Frame(sub); sub.add(f3, text="排行榜")
        f3.columnconfigure(0, weight=1); f3.columnconfigure(1, weight=0)
        f3.rowconfigure(1, weight=1)

        # 频道（男频/女频）+ 周期（日/周/月）切换
        bar3 = ttk.Frame(f3, padding=(2, 4, 2, 6))
        bar3.grid(row=0, column=0, columnspan=2, sticky="ew")
        self.rank_channel = tk.StringVar(value="male")
        self.rank_period = tk.StringVar(value="day")
        ttk.Label(bar3, text="频道：", foreground="#666").pack(side=tk.LEFT)
        for txt, val in (("男频", "male"), ("女频", "female")):
            tk.Radiobutton(bar3, text=txt, value=val, variable=self.rank_channel,
                           indicatoron=0, width=6, padx=4, pady=2,
                           bg="#FFFFFF", fg="#333333", selectcolor="#D9D3FF",
                           activebackground="#EEE9FF", bd=1, relief="solid",
                           command=lambda: self._load_ranks(0)).pack(side=tk.LEFT, padx=(0, 4))
        ttk.Separator(bar3, orient=tk.VERTICAL).pack(side=tk.LEFT, fill=tk.Y, padx=10)
        ttk.Label(bar3, text="周期：", foreground="#666").pack(side=tk.LEFT)
        for txt, val in (("日榜", "day"), ("周榜", "week"), ("月榜", "month")):
            tk.Radiobutton(bar3, text=txt, value=val, variable=self.rank_period,
                           indicatoron=0, width=6, padx=4, pady=2,
                           bg="#FFFFFF", fg="#333333", selectcolor="#D9D3FF",
                           activebackground="#EEE9FF", bd=1, relief="solid",
                           command=lambda: self._load_ranks(0)).pack(side=tk.LEFT, padx=(0, 4))

        ttk.Button(bar3, text="🔄 刷新", width=8,
                   command=self._refresh_ranks).pack(side=tk.RIGHT, padx=(6, 0))

        self.tree_ranks, c3 = self._make_tree(f3)
        c3.grid(row=1, column=0, sticky="nsew")
        self.tree_ranks.bind("<<TreeviewSelect>>", lambda e: self._show_preview(e, self.tree_ranks))
        # 前三名配色
        self.tree_ranks.tag_configure("rank1", foreground="#c89100",
                                      font=("Microsoft YaHei UI", 10, "bold"))
        self.tree_ranks.tag_configure("rank2", foreground="#7a8794",
                                      font=("Microsoft YaHei UI", 10, "bold"))
        self.tree_ranks.tag_configure("rank3", foreground="#a86b3c",
                                      font=("Microsoft YaHei UI", 10, "bold"))
        self._preview_ranks = self._make_preview_panel(f3)
        self._preview_ranks.grid(row=1, column=1, sticky="ns", padx=(8, 0))

        # pager for discover pages
        pf = ttk.Frame(f)
        pf.grid(row=1, column=0, sticky="ew")
        self.pager_disc = self._make_pager(pf, "disc_newest", self._load_newest)

        sub.bind("<<NotebookTabChanged>>", self._on_disc_tab)
        return f

    def _on_disc_tab(self, event):
        idx = event.widget.index(event.widget.select())
        # 已经加载过就不再重复请求（避免每次切 Tab 都清空重建、同时刷 20~50 个封面）
        if idx == 0:
            if not self.tree_newest.get_children():
                self._load_newest()
        elif idx == 1:
            if not self.tree_recs.get_children():
                self._load_recs()
        elif idx == 2:
            if not self.tree_ranks.get_children():
                self._load_ranks()

    def _load_discover(self):
        self._load_newest()

    def _load_newest(self, offset=0):
        self._status("正在加载最新...")
        def w():
            try:
                items = self.api.newest(offset).get("list", [])
                self.root.after(0, lambda: self._populate(self.tree_newest, items))
                self.root.after(0, lambda: self._status(f"已加载 {len(items)} 部最新漫画"))
            except Exception as e:
                self.root.after(0, lambda e=e: self._status(f"加载失败: {e}"))
        threading.Thread(target=w, daemon=True).start()

    def _load_recs(self, offset=0):
        self._status("正在加载推荐...")
        def w():
            try:
                raw = self.api.recs(offset).get("list", [])
                items = [r.get("comic", r) for r in raw]
                self.root.after(0, lambda: self._populate(self.tree_recs, items))
                self.root.after(0, lambda: self._status(f"已加载 {len(items)} 部推荐"))
            except Exception as e:
                self.root.after(0, lambda e=e: self._status(f"加载失败: {e}"))
        threading.Thread(target=w, daemon=True).start()

    def _rank_key(self):
        ch = self.rank_channel.get() if hasattr(self, "rank_channel") else "male"
        pd = self.rank_period.get() if hasattr(self, "rank_period") else "day"
        return (ch, pd)

    def _refresh_ranks(self):
        """手动刷新：清掉当前频道缓存后重载"""
        self._rank_cache.pop(self._rank_key(), None)
        self._load_ranks(0, force=True)

    def _load_ranks(self, offset=0, force=False):
        ch, pd = self._rank_key()
        ch_cn = "男频" if ch == "male" else "女频"
        pd_cn = {"day": "日榜", "week": "周榜", "month": "月榜"}.get(pd, pd)

        # 命中缓存 → 立即渲染，切换零等待
        cached = self._rank_cache.get((ch, pd))
        if not force and cached and (time.time() - cached[1] < 600):
            self._populate(self.tree_ranks, cached[0], start=1, enrich=False)
            self._apply_rank_tags()
            self._status(f"{ch_cn}·{pd_cn}：{len(cached[0])} 条（缓存）")
            return

        self._status(f"正在加载{ch_cn}{pd_cn}...")
        self._rank_gen += 1
        gen = self._rank_gen

        def w():
            try:
                raw = self.api.ranks(pd, offset, ch).get("list", [])
                items = [r.get("comic", r) for r in raw]
            except Exception as e:
                self.root.after(0, lambda e=e: self._status(f"加载失败: {e}"))
                return

            def apply():
                if gen != self._rank_gen:
                    return  # 用户已经切到别的频道，丢弃过期结果
                self._rank_cache[(ch, pd)] = (items, time.time())
                self._populate(self.tree_ranks, items, start=offset + 1, enrich=False)
                self._apply_rank_tags()
                self._status(f"{ch_cn}·{pd_cn}：已加载 {len(items)} 条")
            self.root.after(0, apply)
        threading.Thread(target=w, daemon=True).start()

    def _apply_rank_tags(self):
        """前三名金/银/铜配色"""
        kids = self.tree_ranks.get_children()
        for i, tag in enumerate(("rank1", "rank2", "rank3")):
            if i < len(kids):
                self.tree_ranks.item(kids[i], tags=(tag,))

    def _page_search(self):
        f = ttk.Frame(self.nb, padding=10)
        f.columnconfigure(0, weight=1)
        f.rowconfigure(2, weight=1)

        bar = ttk.Frame(f); bar.grid(row=0, column=0, sticky="ew", pady=(0, 8))
        bar.columnconfigure(1, weight=1)
        ttk.Label(bar, text="搜索：").grid(row=0, column=0, padx=(0, 6))

        self.entry_search = ttk.Entry(bar, width=40, font=("Microsoft YaHei UI", 11))
        self.entry_search.grid(row=0, column=1, sticky="ew", padx=4)
        self.entry_search.bind("<Return>", lambda e: self._do_search())
        ttk.Button(bar, text="搜索", command=self._do_search, width=10, style="Accent.TButton").grid(row=0, column=2, padx=4)

        self.lbl_search_info = ttk.Label(f, text="输入关键词后点击搜索",
                                         foreground="#888")
        self.lbl_search_info.grid(row=1, column=0, pady=(0, 6))

        # 列表 + 缩略图并排
        main_area = ttk.Frame(f)
        main_area.grid(row=2, column=0, sticky="nsew")
        main_area.columnconfigure(0, weight=1)
        main_area.columnconfigure(1, weight=0)
        main_area.rowconfigure(0, weight=1)

        self.tree_search, c_search = self._make_tree(main_area)
        c_search.grid(row=0, column=0, sticky="nsew")
        self.tree_search.bind("<<TreeviewSelect>>", lambda e: self._show_preview(e, self.tree_search))

        self._preview_frame_search = self._make_preview_panel(main_area)
        self._preview_frame_search.grid(row=0, column=1, sticky="ns", padx=(8, 0))

        # search pager
        pf = ttk.Frame(f); pf.grid(row=3, column=0, sticky="ew", pady=(6, 0))
        self.pager_search = self._make_pager(pf, "search", self._do_search_page)

        return f

    def _do_search(self):
        self._page_state.setdefault("search", {})["offset"] = 0
        self._do_search_page(0)

    def _do_search_page(self, offset=0):
        q = self.entry_search.get().strip()
        if not q:
            messagebox.showinfo("提示", "请输入搜索关键词")
            return
        self._status(f"正在搜索(名称+作者): {q}...")
        self.lbl_search_info.config(text=f"正在搜索 '{q}' (名称+作者)...", foreground="#1976d2")
        def w():
            try:
                # 并行查询名称和作者，再合并去重（按 path_word）
                results = {}
                total = 0
                errors = []
                def _do_one(q_type):
                    try:
                        r = self.api.search(q, offset, q_type)
                        return r
                    except Exception as e:
                        errors.append(f"{q_type}: {e}")
                        return {"list": [], "total": 0}
                # 并行请求（线程）
                import threading as _t
                ret_name = [None]; ret_author = [None]
                def _run_name():
                    ret_name[0] = _do_one("name")
                def _run_author():
                    ret_author[0] = _do_one("author")
                t1 = _t.Thread(target=_run_name, daemon=True); t1.start()
                t2 = _t.Thread(target=_run_author, daemon=True); t2.start()
                t1.join(); t2.join()
                # 合并去重（作者结果优先，保持作者命中的排在前面）
                order = []
                seen_pw = set()
                for src_label, ret in [("author", ret_author[0]), ("name", ret_name[0])]:
                    items = (ret or {}).get("list", []) if ret else []
                    for it in items:
                        pw = it.get("path_word", "")
                        key = pw or f"__{it.get('name','')}__{it.get('uuid','')}"
                        if key not in seen_pw:
                            seen_pw.add(key)
                            order.append(it)
                # 取最大 total 作为参考
                tn = (ret_name[0] or {}).get("total", 0)
                ta = (ret_author[0] or {}).get("total", 0)
                total = tn + ta
                items = order
                self.root.after(0, lambda: self._populate(self.tree_search, items))
                err_text = f" | 部分失败: {'; '.join(errors)}" if errors else ""
                self.root.after(0, lambda: self.lbl_search_info.config(
                    text=f"'{q}' (名称+作者) | 名称 {tn} + 作者 {ta} = {len(items)} 条去重{err_text} | 右键复制名称/作者，双击查看详情",
                    foreground="#2e7d32"))
                self.root.after(0, lambda: self._status(f"搜索 '{q}': 名称 {tn} + 作者 {ta} = {len(items)} 条去重"))
            except Exception as e:
                self.root.after(0, lambda e=e: self.lbl_search_info.config(
                    text=f"搜索失败: {e}", foreground="#d32f2f"))
        threading.Thread(target=w, daemon=True).start()

    # ================================================================
    # Page 3 - Browse
    # ================================================================
    def _page_browse(self):
        f = ttk.Frame(self.nb, padding=10)
        f.columnconfigure(0, weight=1)
        f.rowconfigure(1, weight=1)
        f.rowconfigure(2, weight=0)

        ff = ttk.LabelFrame(f, text="筛选", padding=10)
        ff.grid(row=0, column=0, sticky="ew", pady=(0, 8))
        ff.columnconfigure(1, weight=1); ff.columnconfigure(3, weight=1)

        ttk.Label(ff, text="数据源：").grid(row=0, column=0, sticky=tk.W, pady=3)
        self.cb_source = ttk.Combobox(ff, values=["拷贝漫画", "mangacopy"], state="readonly", width=22)
        self.cb_source.current(0); self.cb_source.grid(row=0, column=1, sticky=tk.W, padx=4, pady=3)
        self.cb_source.bind("<<ComboboxSelected>>", lambda e: self._on_source_change())

        ttk.Label(ff, text="排序：").grid(row=0, column=2, sticky=tk.W, padx=(16, 0), pady=3)
        self.cb_order = ttk.Combobox(ff, values=[
            "最近更新", "最早更新", "最热门", "最多观看"
        ], state="readonly", width=12)
        self.cb_order.current(0); self.cb_order.grid(row=0, column=3, sticky=tk.W, padx=4, pady=3)

        ttk.Label(ff, text="地区/状态：").grid(row=1, column=0, sticky=tk.W, pady=3)
        self.cb_top = ttk.Combobox(ff, values=["全部", "日漫", "韩漫", "美漫", "已完结"], state="readonly", width=12)
        self.cb_top.current(0); self.cb_top.grid(row=1, column=1, sticky=tk.W, padx=4, pady=3)

        ttk.Label(ff, text="题材：").grid(row=1, column=2, sticky=tk.W, padx=(16, 0), pady=3)
        self.cb_theme = ttk.Combobox(ff, state="readonly", width=12)
        self.cb_theme.grid(row=1, column=3, sticky=tk.W, padx=4, pady=3)
        self.root.after(100, self._load_tags)

        ttk.Button(ff, text="搜索", command=self._do_browse, width=12).grid(
            row=2, column=3, sticky=tk.E, pady=3)

        # 缩略图预览 + 列表并排布局
        main_area = ttk.Frame(f)
        main_area.grid(row=1, column=0, sticky="nsew")
        main_area.columnconfigure(0, weight=1)
        main_area.columnconfigure(1, weight=0)
        main_area.rowconfigure(0, weight=1)

        self.tree_browse, c_browse = self._make_tree(main_area)
        c_browse.grid(row=0, column=0, sticky="nsew")
        self.tree_browse.bind("<<TreeviewSelect>>", lambda e: self._show_preview(e, self.tree_browse))

        # 缩略图面板
        self._preview_frame_browse = self._make_preview_panel(main_area)
        self._preview_frame_browse.grid(row=0, column=1, sticky="ns", padx=(8, 0))

        # pager
        pf = ttk.Frame(f); pf.grid(row=2, column=0, sticky="ew", pady=(6, 0))
        self.pager_browse = self._make_pager(pf, "browse", self._browse_page_cb)

        return f

    def _on_source_change(self):
        """切换数据源 → 重新加载题材"""
        self.root.after(100, self._load_tags)
        self.root.after(200, self._do_browse)

    def _load_tags(self):
        source = self.cb_source.current() if getattr(self, "cb_source", None) else 0
        def w():
            try:
                if source == 1:
                    # mangacopy 题材在后台线程加载（API 20 个 + 网页补齐 64 个）
                    self._mc_theme_wait.set(0)
                    self.api.mangacopy_themes()   # 触发后台加载
                    self.root.after(800, self._poll_mc_themes)
                    return
                else:
                    tags = self.api.tags()
                    theme = tags.get("theme", []) if isinstance(tags, dict) else []
                # API returns: {"theme": [...], "top": [...], "region": [...]}
                if isinstance(theme, list):
                    self._tag_map = {}
                    self._tag_names = ["全部"]
                    self._tag_paths = [""]
                    for t in theme:
                        if isinstance(t, dict):
                            name = t.get("name", "")
                            pw = t.get("path_word", name)
                            if name:
                                self._tag_map[name] = pw
                                self._tag_names.append(name)
                                self._tag_paths.append(pw)
                    self.root.after(0, lambda: self.cb_theme.config(values=self._tag_names))
                    if self._tag_names:
                        self.root.after(0, lambda: self.cb_theme.current(0))
            except Exception:
                pass
        threading.Thread(target=w, daemon=True).start()

    def _poll_mc_themes(self):
        """轮询等待 mangacopy 题材后台加载完成，随后刷新下拉框。"""
        if not getattr(self, "cb_source", None) or self.cb_source.current() != 1:
            return
        theme = self.api.mangacopy_themes()
        if theme:
            self._apply_mc_themes(theme)
            return
        # 尚未就绪 → 继续等（最多约 20 秒）
        if self._mc_theme_wait.get() < 20:
            self._mc_theme_wait.set(self._mc_theme_wait.get() + 1)
            self.root.after(1000, self._poll_mc_themes)

    def _apply_mc_themes(self, theme):
        """把题材列表写入下拉框（保留当前选中项）。"""
        try:
            cur = self.cb_theme.get()
            names = ["全部"]
            self._tag_map = {}
            self._tag_paths = [""]
            for t in theme:
                if isinstance(t, dict):
                    name = t.get("name", "")
                    pw = t.get("path_word", name)
                    if name:
                        self._tag_map[name] = pw
                        names.append(name)
                        self._tag_paths.append(pw)
            self._tag_names = names
            self.cb_theme.config(values=names)
            if cur in names:
                self.cb_theme.current(names.index(cur))
        except Exception:
            pass

    def _refresh_mc_themes(self):
        """mangacopy 题材补齐后刷新下拉框。"""
        self._apply_mc_themes(self.api.mangacopy_themes())

    # top 参数映射 (匹配 venera)
    _ORDER_MAP = {
        "最近更新": "-datetime_updated", "最早更新": "datetime_updated",
        "最热门": "-popular", "最多观看": "-views"
    }
    _TOP_MAP = {"全部": "", "日漫": "japan", "韩漫": "korea", "美漫": "west", "已完结": "finish"}
    # 地区关键词映射（用于客户端筛选 homeIndex 回退数据）
    _REGION_KEYWORDS = {
        "japan": ["日本", "日漫", "japan"],
        "korea": ["韩国", "韩漫", "korea"],
        "west":  ["欧美", "美漫", "west"],
    }

    def _do_browse(self):
        ordering_label = self.cb_order.get()
        ordering = self._ORDER_MAP.get(ordering_label, "-datetime_updated")
        top_label = self.cb_top.get()
        top = self._TOP_MAP.get(top_label, "")
        theme_name = self.cb_theme.get() if self.cb_theme.get() else ""
        # 使用 path_word 而非 display name
        theme = self._tag_map.get(theme_name, "") if theme_name and theme_name != "全部" else ""
        self._page_state.setdefault("browse", {})["offset"] = 0
        self._do_browse_page(0, ordering, theme, top)

    def _do_browse_page(self, offset, ordering, theme, top):
        source = self.cb_source.current() if getattr(self, "cb_source", None) else 0
        if source == 1:
            # ---- mangacopy 网页数据源 ----
            self._status("正在浏览 mangacopy...")
            def wm():
                try:
                    r = self.api.mangacopy_browse(theme=theme, ordering=ordering, offset=offset)
                    items = r.get("list", [])
                    total = r.get("total", len(items))
                    self.root.after(0, lambda: self._populate(self.tree_browse, items))
                    self.root.after(0, lambda: self._status(
                        f"mangacopy: 已加载 {len(items)} 条（共 {total}）"))
                except Exception as e:
                    self.root.after(0, lambda e=e: self._status(f"mangacopy 浏览失败: {e}"))
            threading.Thread(target=wm, daemon=True).start()
            return

        self._status("正在浏览...")
        def w():
            try:
                items = []
                used_fallback = False

                # ---- Step 1: 优先使用用户选中的 API ----
                try:
                    items = self.api.comics(ordering=ordering, theme=theme, top=top, off=offset).get("list", [])
                except Exception:
                    pass

                # ---- Step 2: 用户 API 无数据 -> 网页端同款 Web API 回退（仅在"域名回退"开启时生效）----
                # 参考 copy20.com 网页分类页：https://www.copy20.com/comics?top=japan&theme=aiqing&ordering=-datetime_updated
                # Web API 的 /comics 端点完整支持 top/theme/ordering 三个参数，行为与网页端一致
                if not items and self.enable_fallback:
                    try:
                        web_api_url = "https://api.2025copy.com/api/v3"
                        p = {"limit": PAGE_SIZE, "offset": offset, "ordering": ordering}
                        if theme: p["theme"] = theme
                        if top:   p["top"] = top
                        web_headers = {
                            "User-Agent": UA,
                            "Accept": "application/json",
                            "platform": "1",
                            "version": "2025.08.15",
                            "webp": "1",
                            "region": "1",
                        }
                        if self.api.token:
                            web_headers["authorization"] = f"Token {self.api.token}"
                        r = self.api._session.get(f"{web_api_url}/comics", params=p, headers=web_headers, timeout=12)
                        if r.status_code == 200:
                            data = r.json()
                            if isinstance(data, dict) and data.get("code") == 200:
                                results = data.get("results", data)
                                if isinstance(results, dict):
                                    lst = results.get("list", [])
                                    if lst:
                                        items = lst
                    except Exception:
                        pass

                # ---- Step 3: 所有 /comics 端点都无数据 -> homeIndex 回退 ----
                if not items and offset == 0:
                    try:
                        hi = self.api.get("/h5/homeIndex")
                        # 获取更完整的数据源（与 latest() 方法一致）
                        recs = hi.get("recComics", {}).get("list", [])
                        ranks_d = hi.get("rankDayComics", {}).get("list", [])
                        ranks_w = hi.get("rankWeekComics", {}).get("list", [])
                        ranks_m = hi.get("rankMonthComics", {}).get("list", [])
                        finish = hi.get("finishComics", {}).get("list", [])
                        topics_list = hi.get("topicsList", {}).get("list", [])

                        seen = set()
                        combined = []
                        # 合并所有数据源
                        for item in recs + ranks_d + ranks_w + ranks_m + finish:
                            c = item.get("comic", item)
                            pw = c.get("path_word", "")
                            if pw and pw not in seen:
                                seen.add(pw)
                                combined.append(c)
                        # 也加入 topicsList 中的漫画
                        for t in topics_list:
                            for c in t.get("comics", []):
                                comic = c.get("comic", c)
                                pw = comic.get("path_word", "")
                                if pw and pw not in seen:
                                    seen.add(pw)
                                    combined.append(comic)

                        if combined:
                            items = combined
                            used_fallback = True
                    except Exception:
                        pass

                # ---- Step 4: 客户端筛选（仅在 homeIndex 回退数据上生效） ----
                # Web API 的 /comics 端点已完成服务端筛选（top/theme/ordering），无需客户端再筛
                # homeIndex 是未筛选的原始首页数据，需要客户端筛选
                if items and used_fallback and (top or theme):
                    filtered = self._apply_browse_filter(items, top, theme)
                    if filtered is not None:
                        items = filtered

                # 客户端排序（仅在 homeIndex 回退数据上生效）
                if items and ordering and used_fallback:
                    items = self._apply_browse_sort(items, ordering)

                self.root.after(0, lambda: self._populate(self.tree_browse, items))
                msg = f"分类浏览: {len(items)} 条结果"
                self.root.after(0, lambda m=msg: self._status(m))
            except Exception as e:
                self.root.after(0, lambda e=e: self._status(f"加载失败: {e}"))
        threading.Thread(target=w, daemon=True).start()

    def _apply_browse_filter(self, items, top, theme):
        """对 comic 列表应用地区/状态和题材筛选（客户端过滤）"""
        if not top and not theme:
            return None  # 无需筛选

        result = []
        for comic in items:
            # 地区/状态筛选
            if top:
                if top == "finish":
                    # 已完结：检查 serialize_complete 等字段
                    ser = comic.get("serialize_complete", comic.get("serializeComplete", None))
                    st = comic.get("status", None)
                    is_finished = False
                    if ser is not None:
                        try:
                            is_finished = (int(ser) == 1)
                        except (ValueError, TypeError):
                            pass
                    if not is_finished and isinstance(st, int):
                        is_finished = (st == 1)
                    if not is_finished and isinstance(st, str) and st in ("1", "已完结"):
                        is_finished = True
                    if not is_finished:
                        continue
                elif top in self._REGION_KEYWORDS:
                    # 地区筛选：放宽策略 — region 字段缺失时放行（兼容端点数据缺字段的 API）
                    keywords = self._REGION_KEYWORDS[top]
                    region = str(comic.get("region", "") or "").strip()
                    name = str(comic.get("name", "") or "")
                    # 检查 region 字段（web API 通常有）
                    if region:
                        matched = any(kw.lower() in region.lower() for kw in keywords)
                    else:
                        # region 字段缺失 — 用 name 关键词兜底
                        matched = any(kw in name for kw in keywords[:2])
                        # 兜底也没有 → 放行（不强制筛掉，避免全空）
                        if not matched:
                            matched = True
                    if not matched:
                        continue

            # 题材筛选
            if theme and theme != "全部":
                types_raw = comic.get("types") or comic.get("theme") or comic.get("tag") or []
                type_names = set()
                if isinstance(types_raw, list):
                    for t in types_raw:
                        if isinstance(t, dict):
                            type_names.add(str(t.get("name", "")))
                            type_names.add(str(t.get("path_word", "")))
                        else:
                            type_names.add(str(t))
                # 检查题材是否匹配（theme 是 path_word 或名称）
                # 放宽：types 字段缺失时也放行（兼容端点数据缺字段的 API）
                if type_names and theme not in type_names and theme not in [tn.lower() for tn in type_names]:
                    continue

            result.append(comic)

        return result

    def _apply_browse_sort(self, items, ordering):
        """对 comic 列表进行客户端排序"""
        import time as _time
        try:
            reverse = ordering.startswith("-")
            key = ordering.lstrip("-")

            key_map = {
                "datetime_updated": "datetime_updated",
                "popular": "popular",
                "views": "views",
            }
            sort_key = key_map.get(key, "datetime_updated")

            def _sort_key(c):
                val = c.get(sort_key, 0)
                if val is None:
                    return 0
                if isinstance(val, str):
                    try:
                        return _time.mktime(_time.strptime(val, "%Y-%m-%d %H:%M:%S")) if len(val) > 10 else 0
                    except:
                        return 0
                try:
                    return float(val)
                except:
                    return 0

            return sorted(items, key=_sort_key, reverse=reverse)
        except Exception:
            return items

    def _browse_page_cb(self, offset):
        ordering_label = self.cb_order.get()
        ordering = self._ORDER_MAP.get(ordering_label, "-datetime_updated")
        top_label = self.cb_top.get()
        top = self._TOP_MAP.get(top_label, "")
        theme_name = self.cb_theme.get() if self.cb_theme.get() else ""
        theme = self._tag_map.get(theme_name, "") if theme_name and theme_name != "全部" else ""
        self._do_browse_page(offset, ordering, theme, top)

    # ================================================================
    # Thumbnail Preview Panel (shared)
    # ================================================================
    def _make_preview_panel(self, parent):
        """缩略图预览面板（封面 + 元信息）。

        关键点：把内部控件引用直接挂在 frame 上（_pv_label / _pv_info / _pv_mark），
        这样 _show_preview 不需要靠 winfo_children() 顺序去猜，避免把工具条当成预览面板。
        """
        frame = ttk.Frame(parent, width=166)
        frame.pack_propagate(False)

        holder = ttk.Frame(frame, height=THUMB_SIZE[1] + 8)
        holder.pack(fill=tk.X)
        holder.pack_propagate(False)
        lbl = ttk.Label(holder, text="缩略图预览\n\n点击列表查看", anchor=tk.CENTER,
                        background="#f0f0f0", foreground="#999", justify=tk.CENTER,
                        font=("Microsoft YaHei UI", 9))
        lbl.pack(fill=tk.BOTH, expand=True)

        # info labels: 名称/作者/状态/热度/题材/别名
        info_frame = ttk.Frame(frame)
        info_frame.pack(fill=tk.X, pady=(6, 0))
        specs = [("", ("Microsoft YaHei UI", 9, "bold"), None),
                 ("", ("Microsoft YaHei UI", 8), "#666"),
                 ("", ("Microsoft YaHei UI", 8), "#888"),
                 ("", ("Microsoft YaHei UI", 8), "#e65100"),
                 ("", ("Microsoft YaHei UI", 8), "#7b1fa2"),
                 ("", ("Microsoft YaHei UI", 8), "#00695c")]
        for text, font, fg in specs:
            kw = {"text": text, "wraplength": 158, "font": font}
            if fg:
                kw["foreground"] = fg
            ttk.Label(info_frame, **kw).pack(anchor=tk.W)

        frame._pv_mark = True
        frame._pv_label = lbl
        frame._pv_info = info_frame
        return frame

    def _find_preview_panel(self, tree):
        """在列表所在容器里按标记查找预览面板（支持任意嵌套顺序）"""
        try:
            area = tree.master.master
        except Exception:
            return None
        for child in area.winfo_children():
            if getattr(child, "_pv_mark", False):
                return child
        return None

    @staticmethod
    def _cover_url(comic):
        """归一化封面地址：补 https: / 域名前缀，兼容 cover_url 等字段"""
        if not isinstance(comic, dict):
            return ""
        url = ""
        for k in ("cover", "cover_url", "image", "coverUrl"):
            v = comic.get(k)
            if isinstance(v, str) and v.strip():
                url = v.strip()
                break
        if not url:
            inner = comic.get("comic")
            if isinstance(inner, dict):
                return App._cover_url(inner)
            return ""
        if url.startswith("//"):
            url = "https:" + url
        elif url.startswith("/"):
            url = "https://www.copy20.com" + url
        return url

    def _update_preview_text(self, panel, comic):
        info = getattr(panel, "_pv_info", None)
        if info is None:
            return
        kids = info.winfo_children()
        if len(kids) < 6:
            return
        try:
            meta = self._extract_meta(comic)
            kids[0].config(text=safe_str(comic.get("name", ""))[:20])
            kids[1].config(text=field_list(comic, "author")[:20])
            kids[2].config(text=f"状态: {meta['status']}" if meta["status"] else "")
            kids[3].config(text=f"🔥 {meta['hot_str']}" if meta["hot_str"] else "")
            kids[4].config(text=f"🏷 {meta['types_str']}" if meta["types_str"] else "")
            kids[5].config(text=f"别名: {meta['alias_str'][:25]}" if meta["alias_str"] else "")
        except Exception:
            pass

    def _show_preview(self, event, tree):
        """选中列表行 → 立即更新文字，异步（去抖 + 缓存 + 时序校验）加载封面"""
        sel = tree.selection()
        if not sel:
            return
        comic = self._get_comic(tree, sel[0])
        if not comic:
            return
        panel = self._find_preview_panel(tree)
        if not panel:
            return

        # 文字部分同步更新，零延迟
        self._update_preview_text(panel, comic)

        lbl = panel._pv_label
        url = self._cover_url(comic)
        if not url:
            panel._pv_tok = getattr(panel, "_pv_tok", 0) + 1
            lbl.config(image="", text="暂无封面")
            return

        cached = self._preview_cache.get(url)
        if cached is not None:
            panel._pv_tok = getattr(panel, "_pv_tok", 0) + 1
            lbl.config(image=cached, text="")
            return

        # 防抖：用户快速上下扫列表时只对最后一次选择发请求
        lbl.config(image="", text="加载中…")
        old = getattr(panel, "_pv_pending", None)
        if old:
            try:
                self.root.after_cancel(old)
            except Exception:
                pass
        panel._pv_pending = self.root.after(90, lambda: self._load_preview_cover(panel, url))

    def _load_preview_cover(self, panel, url):
        panel._pv_pending = None
        panel._pv_tok = getattr(panel, "_pv_tok", 0) + 1
        tok = panel._pv_tok
        try:
            if not panel.winfo_exists():
                return
        except Exception:
            return

        def w():
            data = None
            # 图片 CDN 直连通常正常，走代理反而可能 TLS 失败（rc=35），
            # 因此先直连、失败再走代理；两种 headers 各试一轮。
            sessions = (API._get_direct_session(), requests.Session())
            hdrs = (BASE_HEADERS,
                    {"User-Agent": UA, "Referer": "https://www.copy20.com/",
                     "Accept": "image/webp,image/*,*/*"})
            for sess in sessions:
                for hdr in hdrs:
                    try:
                        r = sess.get(url, headers=hdr, timeout=10)
                        if r.status_code == 200 and r.content:
                            data = r.content
                            break
                    except Exception:
                        continue
                if data:
                    break
            self.root.after(0, lambda: self._apply_preview(panel, tok, data, url))

        threading.Thread(target=w, daemon=True).start()

    def _apply_preview(self, panel, tok, data, url):
        # 期间用户已切到别的行 → 丢弃这次结果，避免"图错了"
        if getattr(panel, "_pv_tok", 0) != tok:
            return
        try:
            if not panel.winfo_exists():
                return
        except Exception:
            return
        lbl = panel._pv_label
        if not data:
            lbl.config(image="", text="封面加载失败")
            return
        try:
            img = Image.open(BytesIO(data))
            img = img.convert("RGB")
            img.thumbnail((164, THUMB_SIZE[1]), Image.LANCZOS)
            photo = ImageTk.PhotoImage(img)
        except Exception:
            lbl.config(image="", text="封面解析失败")
            return
        if len(self._preview_cache) >= 80:
            self._preview_cache.pop(next(iter(self._preview_cache)), None)
        self._preview_cache[url] = photo
        self._preview_photos.append(photo)
        if len(self._preview_photos) > 160:
            del self._preview_photos[:80]
        lbl.config(image=photo, text="")

    # ================================================================
    def _page_favorites(self):
        f = ttk.Frame(self.nb, padding=10)
        f.columnconfigure(0, weight=1)
        f.rowconfigure(1, weight=1)
        f.rowconfigure(2, weight=0)

        bf = ttk.Frame(f); bf.grid(row=0, column=0, sticky="ew", pady=(0, 8))
        ttk.Button(bf, text="加载收藏", command=self._load_favs, width=14).pack(side=tk.LEFT, padx=(0, 6))
        ttk.Label(bf, text="排序：").pack(side=tk.LEFT)
        self.fav_ordering = tk.StringVar(value="-datetime_updated")
        ttk.Combobox(bf, textvariable=self.fav_ordering, state="readonly", width=14,
                     values=["-datetime_updated", "-datetime_modifier", "-datetime_browse"]).pack(side=tk.LEFT, padx=(2, 10))
        self.lbl_fav_info = ttk.Label(bf, text="请先登录以查看收藏", foreground="#888")
        self.lbl_fav_info.pack(side=tk.LEFT, padx=12)

        # 列表 + 缩略图并排
        main_area = ttk.Frame(f)
        main_area.grid(row=1, column=0, sticky="nsew")
        main_area.columnconfigure(0, weight=1)
        main_area.columnconfigure(1, weight=0)
        main_area.rowconfigure(0, weight=1)

        self.tree_fav, c_fav = self._make_tree(main_area)
        c_fav.grid(row=0, column=0, sticky="nsew")
        self.tree_fav.bind("<<TreeviewSelect>>", lambda e: self._show_preview(e, self.tree_fav))

        self._preview_frame_fav = self._make_preview_panel(main_area)
        self._preview_frame_fav.grid(row=0, column=1, sticky="ns", padx=(8, 0))

        # pager
        pf = ttk.Frame(f); pf.grid(row=2, column=0, sticky="ew", pady=(6, 0))
        self.pager_fav = self._make_pager(pf, "fav", self._load_favs_page)

        return f

    def _load_favs_page(self, offset=0):
        if not self.api.token:
            messagebox.showinfo("提示", "请先登录")
            return
        ordering = self.fav_ordering.get()
        self._status("正在加载收藏...")
        self.lbl_fav_info.config(text="加载中...", foreground="#1976d2")
        def w():
            try:
                data = self.api.favorites(offset, ordering)
                raw = data.get("list", [])
                # 新 API 返回的每项含 comic 嵌套字段，需 unwrap
                items = []
                for item in raw:
                    if "comic" in item and isinstance(item["comic"], dict):
                        items.append(item["comic"])
                    else:
                        items.append(item)
                total = data.get("total", len(items))
                self.root.after(0, lambda: self._populate(self.tree_fav, items))
                
                # 空结果：可能是 API 不支持
                if total == 0 and "copy2000" in self.api.base_url:
                    total_str = "0 本 — ⚠️ copy2000 不支持收藏，请切换到 api.2025copy.com 登录"
                    fg = "#e65100"
                elif total == 0 and self.api.platform == "3":
                    total_str = "0 本 (收藏夹为空或 API 不支持，建议使用 api.2025copy.com)"
                    fg = "#e65100"
                elif total == 0:
                    total_str = "共 0 本 (收藏夹为空或 API 不支持)"
                    fg = "#888"
                else:
                    total_str = f"共 {total} 本 (第{offset//PAGE_SIZE+1}页)"
                    fg = "#2e7d32"
                    
                self.root.after(0, lambda s=total_str, c=fg: self.lbl_fav_info.config(
                    text=s, foreground=c))
                self.root.after(0, lambda: self._status(f"已加载 {len(items)} 本收藏 / 共 {total} 本"))
            except Exception as e:
                err_msg = str(e)
                hint = ""
                if self.api.platform != "1":
                    hint = "\n提示：api.2025copy.com (Web API) 支持完整收藏功能，请在设置中切换 API"
                self.root.after(0, lambda m=err_msg, h=hint: (
                    self.lbl_fav_info.config(text=f"加载失败: {m}{h}", foreground="#d32f2f"),
                    self._status(f"收藏加载失败: {m}"),
                ))

    def _load_favs(self):
        """加载收藏（重置到第1页）"""
        if "fav" in self._page_state:
            self._page_state["fav"]["offset"] = 0
            lbl = self._page_state["fav"].get("label")
            if lbl:
                lbl.config(text="第 1 页")
        self._load_favs_page(0)

    # ================================================================
    # Page 5 - Downloads
    # ================================================================
    def _page_download(self):
        f = ttk.Frame(self.nb, padding=10)
        f.columnconfigure(0, weight=1)
        f.rowconfigure(2, weight=1)

                # controls row
        cf = ttk.Frame(f); cf.grid(row=0, column=0, sticky="ew", pady=(0, 8))
        self.btn_dl_start = ttk.Button(cf, text="开始下载", command=self._dl_start, width=10,
                                        style="Accent.TButton")
        self.btn_dl_start.pack(side=tk.LEFT, padx=(0, 6))
        self.btn_dl_stop = ttk.Button(cf, text="停止下载", command=self._dl_stop, width=10,
                                      state=tk.DISABLED, style="Danger.TButton")
        self.btn_dl_stop.pack(side=tk.LEFT, padx=(0, 6))
        # 暂停/继续按钮已移除 — "开始下载" 自动重新激活已暂停任务
        ttk.Button(cf, text="清除已完成", command=self._dl_clear, width=10).pack(side=tk.LEFT)
        self.lbl_dl_count = ttk.Label(cf, text="队列: 0 项", foreground="#666")
        self.lbl_dl_count.pack(side=tk.LEFT, padx=12)

        # download settings row
        sf = ttk.LabelFrame(f, text="下载设置", padding=8)
        sf.grid(row=1, column=0, sticky="ew", pady=(0, 6))

        # --- 第一行：同时下载 / 图片间隔 / 重试次数 ---
        sf_row1 = ttk.Frame(sf)
        sf_row1.pack(fill=tk.X)

        # 同时下载章节数
        c1 = ttk.Frame(sf_row1)
        c1.pack(side=tk.LEFT, padx=(0, 20))
        ttk.Label(c1, text="同时下载:").pack(side=tk.LEFT)
        ttk.Spinbox(c1, from_=1, to=5, width=4,
                    textvariable=self.dl_concurrent).pack(side=tk.LEFT, padx=4)
        ttk.Label(c1, text="章").pack(side=tk.LEFT)

        # 图片下载间隔
        c2 = ttk.Frame(sf_row1)
        c2.pack(side=tk.LEFT, padx=(0, 20))
        ttk.Label(c2, text="图片间隔:").pack(side=tk.LEFT)
        ttk.Spinbox(c2, from_=0, to=5000, increment=100, width=5,
                    textvariable=self.dl_delay_ms).pack(side=tk.LEFT, padx=4)
        ttk.Label(c2, text="ms").pack(side=tk.LEFT)

        # 下载失败重试
        c3 = ttk.Frame(sf_row1)
        c3.pack(side=tk.LEFT, padx=(0, 20))
        ttk.Label(c3, text="重试次数:").pack(side=tk.LEFT)
        ttk.Spinbox(c3, from_=0, to=10, width=4,
                    textvariable=self.dl_retries).pack(side=tk.LEFT, padx=4)
        ttk.Label(c3, text="次").pack(side=tk.LEFT)

        # 每章并行图片数
        c4 = ttk.Frame(sf_row1)
        c4.pack(side=tk.LEFT, padx=(0, 20))
        ttk.Label(c4, text="每章并行:").pack(side=tk.LEFT)
        ttk.Spinbox(c4, from_=1, to=16, width=4,
                    textvariable=self.dl_img_workers).pack(side=tk.LEFT, padx=4)
        ttk.Label(c4, text="图").pack(side=tk.LEFT)

        # --- 第二行：预加载 + 保存按钮 ---
        sf_row2 = ttk.Frame(sf)
        sf_row2.pack(fill=tk.X, pady=(6, 0))

        # 预加载章数
        c5 = ttk.Frame(sf_row2)
        c5.pack(side=tk.LEFT)
        ttk.Label(c5, text="预加载:").pack(side=tk.LEFT)
        ttk.Spinbox(c5, from_=0, to=10, width=4,
                    textvariable=self.dl_prefetch_count).pack(side=tk.LEFT, padx=4)
        ttk.Label(c5, text="章(0=不预加载)").pack(side=tk.LEFT)

        # 保存设置按钮（右对齐）
        ttk.Button(sf_row2, text="保存设置", command=self._save_config,
                   width=10).pack(side=tk.RIGHT)

        # queue tree
        cols = ("漫画", "章节", "状态", "进度")
        self.tree_dl = ttk.Treeview(f, columns=cols, show="headings", height=16,
                                     selectmode="extended")
        self.tree_dl.heading("漫画", text="漫画", command=lambda: self._dl_sort_by("comic"))
        self.tree_dl.heading("章节", text="章节", command=lambda: self._dl_sort_by("chapter"))
        self.tree_dl.heading("状态", text="状态", command=lambda: self._dl_sort_by("status"))
        self.tree_dl.heading("进度", text="进度", command=lambda: self._dl_sort_by("progress"))
        self.tree_dl.column("漫画", width=260)
        self.tree_dl.column("章节", width=200)
        self.tree_dl.column("状态", width=120)
        self.tree_dl.column("进度", width=150)

        # 排序状态: {column_key: 'asc'/'desc'}
        self._dl_sort_state = {}

        # 状态列颜色标签
        self.tree_dl.tag_configure("running", foreground="#1976d2")
        self.tree_dl.tag_configure("done", foreground="#2e7d32")
        self.tree_dl.tag_configure("error", foreground="#d32f2f")
        self.tree_dl.tag_configure("paused", foreground="#e65100")

        vsb = ttk.Scrollbar(f, orient=tk.VERTICAL, command=self.tree_dl.yview)
        hsb = ttk.Scrollbar(f, orient=tk.HORIZONTAL, command=self.tree_dl.xview)
        self.tree_dl.configure(yscrollcommand=vsb.set, xscrollcommand=hsb.set)

        self.tree_dl.grid(row=2, column=0, sticky="nsew")
        vsb.grid(row=2, column=1, sticky="ns")
        hsb.grid(row=3, column=0, sticky="ew")

        # right-click context menu for per-task control
        self.tree_dl.bind("<Button-3>", self._dl_right_click)
        self._dl_menu = tk.Menu(self.root, tearoff=0)

        # overall progress + speed
        pf = ttk.Frame(f); pf.grid(row=3, column=0, sticky="ew", pady=(6, 0))
        self.dl_progress = ttk.Progressbar(pf, mode="determinate")
        self.dl_progress.pack(fill=tk.X)
        self.lbl_dl_speed = ttk.Label(pf, text="", foreground="#666", font=("Microsoft YaHei UI", 9))
        self.lbl_dl_speed.pack(anchor=tk.E, pady=(2, 0))

        # 速度统计
        self._dl_bytes = 0
        self._dl_t0 = 0
        self._dl_speed_text = ""

        return f

    # ================================================================
    # Local Inventory
    # ================================================================
    def _page_local(self):
        f = ttk.Frame(self.nb, padding=10)
        f.columnconfigure(0, weight=1)
        f.rowconfigure(3, weight=1)

        # ===== Row 0: 操作按钮 + 搜索 + 筛选（主操作行）=====
        r0 = ttk.Frame(f); r0.grid(row=0, column=0, sticky="ew", pady=(0, 2))
        r0.columnconfigure(3, weight=1)  # 搜索框列自动扩展

        # 左侧: 操作按钮
        ttk.Button(r0, text="扫描本地", command=self._local_scan_start,
                   width=10).grid(row=0, column=0, padx=(0, 4), sticky="w")
        ttk.Button(r0, text="更新选中", command=self._local_update_selected,
                   width=10).grid(row=0, column=1, padx=(0, 4), sticky="w")
        ttk.Button(r0, text="全部更新", command=self._local_update_all,
                   width=10).grid(row=0, column=2, padx=(0, 12), sticky="w")

        # 中间: 搜索框（自动伸缩）
        ttk.Label(r0, text="搜索：").grid(row=0, column=3, padx=(0, 2), sticky="w")
        self.local_search_var = tk.StringVar()
        self.local_search_var.trace_add("write", lambda *_args: self._local_apply_filter())
        self.ent_local_search = ttk.Entry(r0, textvariable=self.local_search_var, width=16)
        self.ent_local_search.grid(row=0, column=4, sticky="ew", padx=(2, 10))

        # 右侧: 状态 + 分类筛选
        ttk.Label(r0, text="状态：").grid(row=0, column=5, padx=(0, 2), sticky="e")
        self.local_status_var = tk.StringVar(value="全部")
        self.cb_local_status = ttk.Combobox(r0, textvariable=self.local_status_var,
                                             values=["全部", "连载中", "已完结"],
                                             state="readonly", width=7)
        self.cb_local_status.grid(row=0, column=6, padx=(2, 8))
        self.cb_local_status.bind("<<ComboboxSelected>>", lambda e: self._local_apply_filter())

        ttk.Label(r0, text="分类：").grid(row=0, column=7, padx=(0, 2), sticky="e")
        self.local_category_var = tk.StringVar(value="全部")
        self.cb_local_category = ttk.Combobox(r0, textvariable=self.local_category_var,
                                               values=["全部"], state="readonly", width=9)
        self.cb_local_category.grid(row=0, column=8, padx=(2, 0))
        self.cb_local_category.bind("<<ComboboxSelected>>", lambda e: self._local_apply_filter())

        # ===== Row 1: 辅助操作行（下载封面 + 视图切换）=====
        r1_aux = ttk.Frame(f); r1_aux.grid(row=1, column=0, sticky="ew", pady=(2, 4))
        r1_aux.columnconfigure(0, weight=1)  # 左侧弹性空间

        # 左侧: 下载封面 + 重新下载（修复图片顺序）
        ttk.Button(r1_aux, text="下载封面", command=self._local_download_covers,
                   width=9).pack(side=tk.LEFT)
        ttk.Button(r1_aux, text="重下选中", command=self._local_redownload_selected,
                   width=9).pack(side=tk.LEFT, padx=(6, 0))
        ttk.Button(r1_aux, text="重下全部", command=self._local_redownload_all,
                   width=9).pack(side=tk.LEFT, padx=(4, 0))

        # 右侧: 视图切换
        view_frame = ttk.Frame(r1_aux); view_frame.pack(side=tk.RIGHT)
        ttk.Label(view_frame, text="视图：").pack(side=tk.LEFT, padx=(0, 2))
        self.local_view_var = tk.StringVar(value="列表")
        self.cb_local_view = ttk.Combobox(view_frame, textvariable=self.local_view_var,
                                          values=["列表", "网格"], state="readonly", width=6)
        self.cb_local_view.pack(side=tk.LEFT)
        self.cb_local_view.bind("<<ComboboxSelected>>", lambda e: self._local_switch_view())

        # ===== Row 2: 统计标签 =====
        r1 = ttk.Frame(f); r1.grid(row=2, column=0, sticky="ew", pady=(0, 4))
        self.lbl_local_count = ttk.Label(r1, text="点击「扫描本地」开始", foreground="#666")
        self.lbl_local_count.pack(side=tk.LEFT)

        # ===== Row 3: 列表 / 网格 双视图容器 =====
        self.local_views = ttk.Frame(f)
        self.local_views.grid(row=3, column=0, sticky="nsew")
        self.local_views.rowconfigure(0, weight=1)
        self.local_views.columnconfigure(0, weight=1)

        # --- 列表视图（Treeview）---
        self.local_list_frame = ttk.Frame(self.local_views)
        self.local_list_frame.grid(row=0, column=0, sticky="nsew")
        self.local_list_frame.rowconfigure(0, weight=1)
        self.local_list_frame.columnconfigure(0, weight=1)

        cols = ("漫画名", "作者", "本地", "远程", "状态", "热度", "题材", "更新", "缺失/新章节")
        self.tree_local = ttk.Treeview(self.local_list_frame, columns=cols, show="headings",
                                       selectmode="browse", height=20)
        for c in cols:
            self.tree_local.heading(c, text=c)
        self.tree_local.column("漫画名", width=160)
        self.tree_local.column("作者", width=80)
        self.tree_local.column("本地", width=45, anchor=tk.CENTER)
        self.tree_local.column("远程", width=45, anchor=tk.CENTER)
        self.tree_local.column("状态", width=55, anchor=tk.CENTER)
        self.tree_local.column("热度", width=60, anchor=tk.CENTER)
        self.tree_local.column("题材", width=100)
        self.tree_local.column("更新", width=85, anchor=tk.CENTER)
        self.tree_local.column("缺失/新章节", width=200)

        vsb = ttk.Scrollbar(self.local_list_frame, orient=tk.VERTICAL, command=self.tree_local.yview)
        hsb = ttk.Scrollbar(self.local_list_frame, orient=tk.HORIZONTAL, command=self.tree_local.xview)
        self.tree_local.configure(yscrollcommand=vsb.set, xscrollcommand=hsb.set)

        self.tree_local.grid(row=0, column=0, sticky="nsew")
        vsb.grid(row=0, column=1, sticky="ns")
        hsb.grid(row=1, column=0, sticky="ew")

        # double-click to open detail
        self.tree_local.bind("<Double-1>", self._local_on_double_click)
        # right-click: show context menu
        self.tree_local.bind("<Button-3>", self._local_on_rightclick)
        # single-click on "缺失/新章节" column → scan single comic for remote comparison
        self.tree_local.bind("<Button-1>", self._local_on_single_click)

        # --- 网格视图（封面墙）---
        self.local_grid_frame = ttk.Frame(self.local_views)
        self.local_grid_frame.rowconfigure(0, weight=1)
        self.local_grid_frame.columnconfigure(0, weight=1)
        self.local_grid_canvas = tk.Canvas(self.local_grid_frame, bg="#ffffff",
                                           highlightthickness=0)
        self.local_grid_scroll = ttk.Scrollbar(self.local_grid_frame, orient=tk.VERTICAL,
                                               command=self.local_grid_canvas.yview)
        self.local_grid_canvas.configure(yscrollcommand=self.local_grid_scroll.set)
        self.local_grid_canvas.grid(row=0, column=0, sticky="nsew")
        self.local_grid_scroll.grid(row=0, column=1, sticky="ns")
        self.local_grid_inner = ttk.Frame(self.local_grid_canvas)
        self.local_grid_canvas.create_window((0, 0), window=self.local_grid_inner,
                                             anchor="nw", tags="inner")
        self.local_grid_canvas.bind("<Configure>", self._local_grid_on_configure)
        self._cover_cache = {}        # {comic_name: (mtime, PhotoImage)}
        self._grid_card_map = {}      # {comic_name: card Frame}
        self._grid_cards = []         # 当前筛选后的漫画列表
        self._grid_last_width = 0

        # 初始显示列表视图
        self._local_switch_view()

        # 打开本地库存 Tab 时自动快速加载（纯本地，秒开）
        self.root.after(200, self._local_quick_load)

        return f

    # ---- 本地库存 JSON 缓存（重启直接加载，无需重扫）----
    def _local_cache_path(self):
        """本地库存 JSON 缓存路径：download_dir/_local_comics_cache.json"""
        try:
            return os.path.join(self.download_dir, "_local_comics_cache.json")
        except Exception:
            return None

    def _save_local_cache(self):
        """将当前 self.local_comics 全部扫描结果保存为 JSON 缓存。
        下次启动时直接从此文件加载，无需重扫磁盘或重新 API 调用。

        保存字段：name/path_word/uuid/matched/comic_author/comic_status/
        comic_popular/comic_types/comic_updated/comic_alias/cover_url/
        local_n/local_count/remote_chapters(local_count字段)/
        missing_names/downloadable/duplicate_display/local_chapters/scanned_at
        """
        import threading as _t
        # 异步保存（避免阻塞 UI 线程）
        def _do_save():
            try:
                cache_path = self._local_cache_path()
                if not cache_path:
                    return
                comics_data = []
                for c in self.local_comics:
                    if not isinstance(c, dict):
                        continue
                    # 不保存 size/uuid 等大字段，仅保留必需的
                    entry = {
                        "name": c.get("name", ""),
                        "path_word": c.get("path_word", ""),
                        "uuid": c.get("uuid", ""),
                        "matched": bool(c.get("matched", False)),
                        "comic_author": c.get("comic_author", ""),
                        "comic_status": c.get("comic_status", ""),
                        "comic_popular": c.get("comic_popular", ""),
                        "comic_types": c.get("comic_types", []) or [],
                        "comic_updated": c.get("comic_updated", ""),
                        "comic_alias": c.get("comic_alias", ""),
                        "cover_url": c.get("cover_url", ""),
                        "local_n": c.get("local_n", c.get("local_count", 0)),
                        "local_count": c.get("local_count", 0),
                        "remote_chapters_count": len(c.get("remote_chapters", []) or []),
                        "missing_names": c.get("_missing_names", []) or [],
                        "downloadable": c.get("_downloadable", []) or [],
                        "duplicate_display": c.get("_duplicate_display", []) or [],
                        "local_chapters": c.get("local_chapters", {}) or {},
                        "scanned_at": time.strftime("%Y-%m-%d %H:%M:%S"),
                    }
                    comics_data.append(entry)
                data = {
                    "version": 1,
                    "last_scan": time.strftime("%Y-%m-%d %H:%M:%S"),
                    "download_dir": self.download_dir,
                    "comics": comics_data,
                }
                os.makedirs(self.download_dir, exist_ok=True)
                # 写入临时文件再 rename（避免半写入损坏）
                tmp_path = cache_path + ".tmp"
                with open(tmp_path, "w", encoding="utf-8") as f:
                    json.dump(data, f, ensure_ascii=False, indent=2)
                if os.path.exists(cache_path):
                    os.remove(cache_path)
                os.rename(tmp_path, cache_path)
            except Exception as e:
                try:
                    print(f"  save local cache failed: {e}")
                except Exception:
                    pass
        _t.Thread(target=_do_save, daemon=True).start()

    def _load_local_cache(self):
        """从 JSON 缓存加载本地库存数据。
        返回 list[comic_dict] 或 None（缓存不存在/失败）
        字段与 self.local_comics 兼容（缺失字段回退到空值）。
        """
        try:
            cache_path = self._local_cache_path()
            if not cache_path or not os.path.exists(cache_path):
                return None
            with open(cache_path, "r", encoding="utf-8") as f:
                data = json.load(f)
            if not isinstance(data, dict) or data.get("version") != 1:
                return None
            # 验证 download_dir 匹配（避免不同下载目录的缓存混淆）
            if data.get("download_dir") != self.download_dir:
                return None
            comics_data = data.get("comics", [])
            if not isinstance(comics_data, list):
                return None
            result = []
            for entry in comics_data:
                if not isinstance(entry, dict):
                    continue
                comic = {
                    "name": entry.get("name", ""),
                    "path_word": entry.get("path_word", ""),
                    "uuid": entry.get("uuid", ""),
                    "matched": entry.get("matched", False),
                    "comic_author": entry.get("comic_author", ""),
                    "comic_status": entry.get("comic_status", ""),
                    "comic_popular": entry.get("comic_popular", ""),
                    "comic_types": entry.get("comic_types", []) or [],
                    "comic_updated": entry.get("comic_updated", ""),
                    "comic_alias": entry.get("comic_alias", ""),
                    "cover_url": entry.get("cover_url", ""),
                    "local_n": entry.get("local_n", 0),
                    "local_count": entry.get("local_count", 0),
                    "local_chapters": entry.get("local_chapters", {}) or {},
                    # remote_chapters 不存在 → 标记需要扫描（保留空列表）
                    "remote_chapters": [],
                    "missing_chapters": [],
                    "incomplete_chapters": [],
                    "_missing_names": entry.get("missing_names", []) or [],
                    "_downloadable": entry.get("downloadable", []) or [],
                    "_duplicate_display": entry.get("duplicate_display", []) or [],
                    "_cache_loaded": True,
                    "_scanned_at": entry.get("scanned_at", ""),
                }
                # 显示用的 remote_n：根据 saved count 推算
                saved_rn = entry.get("remote_chapters_count", 0)
                if entry.get("matched") and saved_rn > 0:
                    # 设置 matched + 保留一个标记表示曾经扫描过
                    comic["remote_n_cached"] = saved_rn
                result.append(comic)
            return result
        except Exception:
            return None

    # ---- 快速加载（纯本地，打开即显示）----
    def _local_quick_load(self):
        """纯本地扫描：只读下载目录，不调API。秒开显示漫画列表+封面。
        点击「扫描本地」才做完整在线比对。"""
        if getattr(self, '_local_scanning', False):
            return  # 正在完整扫描中，跳过
        self._status("正在加载本地漫画...")
        self.lbl_local_count.config(text="加载中...")
        threading.Thread(target=self._local_quick_load_worker, daemon=True).start()

    def _local_quick_load_worker(self):
        """快速加载工作线程：优先从 JSON 缓存加载（包含元数据），回退纯本地扫描"""
        if not os.path.isdir(self.download_dir):
            self.root.after(0, lambda: (
                self._status("下载目录不存在"),
                self.lbl_local_count.config(text="目录不存在")))
            return

        # ---- 优先：JSON 缓存（含完整扫描数据）----
        cached = self._load_local_cache()
        if cached:
            # 验证：本地目录是否还匹配（防止用户中途切换 download_dir）
            local_names = set()
            try:
                for entry in os.scandir(self.download_dir):
                    if entry.is_dir() and not entry.name.startswith("_") and not entry.name.startswith("."):
                        local_names.add(entry.name)
            except Exception:
                pass
            # 过滤掉本地已删除的漫画条目
            cached = [c for c in cached if c.get("name") in local_names]
            if cached:
                self.local_comics = cached
                last_scan = cached[0].get("_scanned_at", "未知") if cached else "未知"
                total = len(cached)
                self.root.after(0, lambda t=total, ls=last_scan: (
                    self._local_apply_filter(),
                    self._status(f"已加载 {t} 部本地漫画 (上次扫描: {ls})"),
                    self.lbl_local_count.config(text=f"共 {t} 部 (从缓存加载)")))
                return

        # ---- 回退：纯本地扫描（首次启动/缓存损坏）----
        self.local_comics = []
        IMG_EXTS = (".webp", ".jpg", ".jpeg", ".png")
        local_data = []  # [(name, chapter_count, chapters_dict)]

        try:
            for entry in sorted(os.scandir(self.download_dir), key=lambda e: e.name.lower()):
                if entry.name.startswith("_") or entry.name.startswith("."):
                    continue
                if not entry.is_dir():
                    continue
                chapters = {}
                for ch_entry in sorted(os.scandir(entry.path), key=lambda e: e.name.lower()):
                    if not ch_entry.is_dir():
                        continue
                    img_count = 0
                    for f_entry in os.scandir(ch_entry.path):
                        if f_entry.is_file() and f_entry.name.lower().endswith(IMG_EXTS):
                            img_count += 1
                    if img_count > 0:
                        chapters[ch_entry.name] = img_count
                if chapters:
                    local_data.append((entry.name, len(chapters), chapters))
        except Exception as e:
            self.root.after(0, lambda: (
                self._status(f"加载失败: {e}"),
                self.lbl_local_count.config(text="加载出错")))
            return

        total = len(local_data)
        if total == 0:
            self.root.after(0, lambda: (
                self._status("未找到本地漫画"),
                self.lbl_local_count.config(text=f"目录: {self.download_dir}")))
            return

        # 构建基本 comic 对象（从 manifest 恢复已有元数据）
        for idx, (name, ch_count, chapters) in enumerate(local_data):
            # 尝试从 manifest 读取之前扫描保存的元数据
            man = {}
            try:
                man = _load_dm_manifest(self.download_dir, name)
            except Exception:
                pass
            comic = {
                "name": name,
                "path_word": man.get("path_word", ""),
                "uuid": "",
                "local_chapters": chapters,
                "remote_chapters": [],
                "missing_chapters": [],
                "incomplete_chapters": [],
                "matched": bool(man.get("path_word", "")),  # 有 path_word 说明之前匹配过
                "local_count": ch_count,
                "comic_status": man.get("comic_status", ""),
                "comic_types": man.get("comic_types", []) or [],
                "comic_author": man.get("comic_author", ""),
                "comic_popular": man.get("comic_popular", ""),
                "comic_updated": man.get("comic_updated", ""),
                "cover_url": man.get("cover_url", ""),
            }
            self.local_comics.append(comic)

        # 填充树视图
        self.root.after(0, lambda t=total: (
            self._local_apply_filter(),
            self._status(f"已加载 {t} 部本地漫画 (点击「扫描本地」检查更新)"),
            self.lbl_local_count.config(text=f"共 {t} 部本地漫画")))

    # ---- 完整扫描（含在线比对）----
    def _local_scan_start(self):
        # 检查上一次扫描线程是否真的还在运行（防止崩溃后标志卡死）
        _old_thread = getattr(self, '_local_scan_thread', None)
        if _old_thread and _old_thread.is_alive():
            self._status("扫描已在运行中...")
            return
        # 上次线程已死或不存在 → 重置标志允许重新扫描
        self._local_scanning = False
        self._local_scanning = True
        self._status("正在检查更新...")
        self.lbl_local_count.config(text="检查更新中...")
        # 保存线程引用用于下次检查
        t = threading.Thread(target=self._local_scan_worker, daemon=True)
        self._local_scan_thread = t
        t.start()

    def _local_scan_worker(self):
        # 增量模式：保留快速加载的数据，原地更新每行
        # 构建名称→索引映射（用于就地更新已有条目）
        existing_map = {c["name"]: i for i, c in enumerate(self.local_comics)}
        # 构建树行名称→iid 映射（用于原地更新树行）
        tree_iids = {}
        for iid in self.tree_local.get_children():
            vals = self.tree_local.item(iid, "values")
            if vals and len(vals) > 0:
                tree_iids[vals[0]] = iid  # 漫画名作为key
        scanned_names = set()  # 本次扫描到的名称
        updated_indices = []   # 被更新的索引（用于刷新）
        self._grid_dirty = False  # 网格刷新标记（扫描过程中不逐行重建）

        if not os.path.isdir(self.download_dir):
            self.root.after(0, lambda: (
                self._status("下载目录不存在"), self.lbl_local_count.config(text="目录不存在")))
            self._local_scanning = False
            return

        IMG_EXTS = (".webp", ".jpg", ".jpeg", ".png")

        # Step 1: walk local directory, count images per chapter (use scandir for speed)
        local_data = {}  # {comic_name: {chapter_name: img_count}}
        try:
            # Use os.scandir() — much faster than os.listdir()
            for entry in sorted(os.scandir(self.download_dir), key=lambda e: e.name.lower()):
                if not entry.is_dir():
                    continue
                comic_path = entry.path
                chapters = {}
                for ch_entry in sorted(os.scandir(comic_path), key=lambda e: e.name.lower()):
                    if not ch_entry.is_dir():
                        continue
                    ch_path = ch_entry.path
                    # Count image files (scandir: no extra stat call needed)
                    img_count = 0
                    for f_entry in os.scandir(ch_path):
                        if f_entry.is_file() and f_entry.name.lower().endswith(IMG_EXTS):
                            img_count += 1
                    chapters[ch_entry.name] = img_count
                if chapters:
                    local_data[entry.name] = chapters
        except Exception as e:
            self.root.after(0, lambda: (
                self._status(f"扫描失败: {e}"), self.lbl_local_count.config(text="扫描出错")))
            return

        # ===== 合并 manifest 记录（仅限文件夹仍存在的条目）=====
        # 扫描时同步清理manifest：删除的文件夹不再计入本地计数
        comic_base_parent = self.download_dir or ""
        for name in list(local_data.keys()):
            try:
                _man = _load_dm_manifest(self.download_dir, name)
                chapters_man = _man.get("chapters", {}) if isinstance(_man, dict) else {}
                comic_base = os.path.join(comic_base_parent, name)
                clean_manifest = {}  # 清理后的manifest（只保留文件夹存在的）
                for ch_name, rec in chapters_man.items():
                    if rec.get("actual", 0) > 0:
                        folder_path = os.path.join(comic_base, ch_name)
                        if os.path.isdir(folder_path):
                            # 文件夹确实存在 → 合并到本地计数
                            if ch_name not in local_data[name]:
                                local_data[name][ch_name] = rec.get("actual", 0)
                            clean_manifest[ch_name] = rec
                        # else: 文件夹已被删除 → 不合并也不保留（清理）
                # 如果有被清理的条目，立即更新manifest文件（保留所有元数据信息）
                if len(clean_manifest) < len(chapters_man):
                    _save_dm_manifest(self.download_dir, name, clean_manifest,
                                      _man.get("comic_status", ""),
                                      _man.get("comic_types"),
                                      _man.get("comic_alias", ""),
                                      _man.get("comic_author", ""),
                                      _man.get("comic_popular", ""),
                                      _man.get("comic_updated", ""))
            except Exception:
                pass

        total = len(local_data)
        if total == 0:
            self.root.after(0, lambda: (
                self._status("未找到本地漫画"),
                self.lbl_local_count.config(text=f"目录: {self.download_dir}")))
            return

        # Step 2: query API for each comic
        for idx, (name, chapters) in enumerate(local_data.items()):
            self.root.after(0, lambda n=name, i=idx, t=total: (
                self._status(f"比对中: {n} ({i+1}/{t})"),
                self.lbl_local_count.config(text=f"比对中... {i+1}/{t}")))

            # 继承已有条目的元数据（作为 API 失败时的 fallback）
            # existing_map 是 {name: int索引}，需通过索引取 comic dict
            old_comic = self.local_comics[existing_map[name]] if name in existing_map else None
            comic = {
                "name": name,
                "path_word": old_comic.get("path_word", "") if old_comic else "",
                "uuid": "",
                "local_chapters": chapters,
                "remote_chapters": [],
                "missing_chapters": [],
                "incomplete_chapters": [],
                "matched": False,
                # 继承旧元数据（API 成功后会被覆盖）
                "local_count": len(chapters),
                "comic_status": old_comic.get("comic_status", "") if old_comic else "",
                "comic_types": old_comic.get("comic_types", []) if old_comic else [],
                "comic_author": old_comic.get("comic_author", "") if old_comic else "",
                "comic_popular": old_comic.get("comic_popular", "") if old_comic else "",
                "comic_updated": old_comic.get("comic_updated", "") if old_comic else "",
                "cover_url": old_comic.get("cover_url", "") if old_comic else "",
            }
            try:
                result = self.api.search(name, 0)
                # _curl 已经剥离了 results 包装层，直接取 list
                items = result.get("list", []) if isinstance(result, dict) else []

                path_word = ""
                uuid = ""
                for item in items:
                    if item.get("name", "").strip() == name.strip():
                        path_word = item.get("path_word", "")
                        uuid = item.get("uuid", "")
                        break
                if not path_word and items:
                    path_word = items[0].get("path_word", "")
                    uuid = items[0].get("uuid", "")

                comic["path_word"] = path_word
                comic["uuid"] = uuid

                if path_word:
                    try:
                        # ---- 获取所有分组的章节（默认 + 单行本 + 其他） ----
                        remote_chapters = []
                        try:
                            detail = self.api.comic_detail(path_word)
                            # ===== 提取漫画完整元数据（存入 comic 对象 + manifest）=====
                            comic_status = ""   # 连载中 / 已完结
                            comic_types = []    # 分类列表, 如 ["恋爱", "校园"]
                            comic_alias = ""    # 别名
                            comic_author = ""   # 作者
                            comic_popular = ""  # 热度
                            comic_updated = ""  # 最后更新
                            if isinstance(detail, dict):
                                co = detail.get("comic", detail) if isinstance(detail.get("comic"), dict) else detail
                                # 状态: serialize_complete 字段 (0=连载, 1=完结)
                                ser = co.get("serialize_complete", co.get("serializeComplete", None))
                                if ser is not None:
                                    comic_status = "已完结" if int(ser) == 1 else "连载中"
                                elif co.get("status"):
                                    st = co.get("status")
                                    if isinstance(st, list) and st:
                                        comic_status = str(st[0].get("label", st[0]) if isinstance(st[0], dict) else st[0])
                                    elif isinstance(st, str):
                                        comic_status = st
                                # 分类/题材: types 或 theme 字段
                                types_raw = co.get("types", co.get("theme", []))
                                if isinstance(types_raw, list):
                                    comic_types = [t.get("name", t) if isinstance(t, dict) else str(t) for t in types_raw if t]
                                elif isinstance(types_raw, str):
                                    comic_types = [types_raw]
                                # 别名
                                alias = co.get("alias", "")
                                if isinstance(alias, list):
                                    comic_alias = ", ".join(str(a) for a in alias[:3] if a)
                                elif isinstance(alias, str):
                                    comic_alias = alias
                                # 作者
                                comic_author = field_list(co, "author")
                                # 热度
                                popular = co.get("popular", co.get("hot_num", co.get("hot_hit", 0)))
                                if isinstance(popular, (int, float)) and popular > 0:
                                    if popular >= 10000:
                                        comic_popular = f"{popular / 10000:.1f}W"
                                    else:
                                        comic_popular = str(int(popular))
                                # 最后更新
                                comic_updated = safe_str(co.get("datetime_updated", ""), "")[:10]
                                # 封面 URL
                                comic_cover = safe_str(co.get("cover", ""), "")
                            comic["comic_status"] = comic_status
                            comic["comic_types"] = comic_types
                            comic["comic_alias"] = comic_alias
                            comic["comic_author"] = comic_author
                            comic["comic_popular"] = comic_popular
                            comic["comic_updated"] = comic_updated
                            comic["cover_url"] = comic_cover

                            # 兼容不同 API 端点返回结构：
                            # Web API 通常: {comic: {groups: {...}}}
                            # App API 可能: {groups: {...}} 或 {comic: {groups: {...}}}
                            groups = {}
                            if isinstance(detail, dict):
                                groups = detail.get("groups", {}) or {}
                                if not groups:
                                    comic_obj = detail.get("comic", {})
                                    if isinstance(comic_obj, dict):
                                        groups = comic_obj.get("groups", {}) or {}
                            if not groups:
                                groups = {"default": {"path_word": "default", "name": ""}}
                            for gk, gv in groups.items():
                                gp = gv.get("path_word", gk) if isinstance(gv, dict) else gk
                                gn = gv.get("name", gk) if isinstance(gv, dict) else gk
                                # 分页拉取（防止单组超过 500 章被截断）
                                offset = 0
                                seen_total = None
                                while True:
                                    ch_result = self.api.chapters(path_word, gp, off=offset)
                                    chs = (ch_result or {}).get("list", [])
                                    if not isinstance(chs, list):
                                        chs = []
                                    # 取 total 字段（如果有），用于判断是否还有更多
                                    tot = (ch_result or {}).get("total")
                                    if isinstance(tot, int) and tot > 0:
                                        seen_total = tot
                                    if gn and chs:
                                        for ch in chs:
                                            ch["_group_name"] = gn
                                        remote_chapters.extend(chs)
                                    # 没数据或已收齐 → 退出
                                    if not chs:
                                        break
                                    if seen_total is not None and len(remote_chapters) >= seen_total:
                                        break
                                    if offset > 0 and len(chs) < 500:
                                        break
                                    offset += 500
                                    if offset > 5000:  # 安全上限：5 轮还没完直接跳出
                                        break
                            # ---- 补充数据源：chapters(path_word) 端点（不带分组） ----
                            # 避免 detail.get("groups") 漏抓单行本/番外/重复分组
                            # 用 uuid 去重（同一章节必唯一）
                            try:
                                ch_list = self.api.chapters(path_word)
                                if isinstance(ch_list, dict):
                                    existing_uuids = {c.get("uuid", "") for c in remote_chapters if c.get("uuid")}
                                    # 1) 补足没有 _group_name 的条目（端点不分组的扁平列表）
                                    for ch in ch_list.get("list", []) or []:
                                        cu = ch.get("uuid", "")
                                        if not cu or cu in existing_uuids:
                                            continue
                                        ch_copy = dict(ch)
                                        ch_copy.setdefault("_group_name", ch.get("group_name", ""))
                                        if not ch_copy["_group_name"]:
                                            ch_copy["_group_name"] = "default"
                                        remote_chapters.append(ch_copy)
                                        existing_uuids.add(cu)
                                    # 2) 当 groups 遍历没拿到任何章节时，兜底用端点 list
                                    if not remote_chapters:
                                        for ch in ch_list.get("list", []) or []:
                                            ch_copy = dict(ch)
                                            ch_copy.setdefault("_group_name", "default")
                                            remote_chapters.append(ch_copy)
                            except Exception:
                                pass
                            # 兜底：detail 完全失败时只用默认分组
                            if not remote_chapters:
                                ch_list = self.api.chapters(path_word)
                                if isinstance(ch_list, dict):
                                    remote_chapters = ch_list.get("list", []) or []
                        except Exception:
                            # 详情或分组请求失败 → 回退到默认分组
                            ch_list = self.api.chapters(path_word)
                            if isinstance(ch_list, dict):
                                remote_chapters = ch_list.get("list", []) or []
                        # ------------------------------------------------
                        comic["remote_chapters"] = remote_chapters
                        comic["matched"] = True

                        # ===== 基于 manifest (JSON) 的精确校验 =====
                        # 用计数器跟踪本地章节名（处理重名情况，如 default + 单行本 都有"第01卷"）
                        local_name_count = {}
                        for n in chapters.keys():
                            local_name_count[n] = local_name_count.get(n, 0) + 1

                        # 加载已有下载清单（JSON）— 记录每个章节实际下载的 expected/actual
                        _man_full = _load_dm_manifest(self.download_dir, name)
                        existing_manifest = _man_full.get("chapters", {}) if isinstance(_man_full, dict) else {}

                        missing_chs = []      # 完全缺失的章节
                        incomplete_chs = []    # 图片数量不足的章节
                        verified_count = 0     # 已验证的远程章节数
                        duplicate_chs = []     # 跨分组重名的远程条目（不缺失，只是重复）

                        for ch in remote_chapters:
                            ch_name = ch.get("name", "")
                            remote_size = ch.get("size", 0)

                            # ---- 1. 优先信任 manifest（JSON 清单）----
                            if ch_name in existing_manifest:
                                rec = existing_manifest[ch_name]
                                exp = rec.get("expected", 0)
                                act = rec.get("actual", 0)
                                # manifest 标记完整 → 还需要确认磁盘文件夹还在
                                if (isinstance(exp, int) and exp > 0
                                    and isinstance(act, int) and act >= exp):
                                    if local_name_count.get(ch_name, 0) > 0:
                                        # 正常情况：manifest完整 + 磁盘文件夹存在
                                        local_name_count[ch_name] -= 1
                                        verified_count += 1
                                        continue
                                    else:
                                        # local_name_count 已耗尽 — 两种可能：
                                        # A) 跨分组同名条目（前面的远程entry已消耗了计数）→ 可下载
                                        # B) 用户真的删除了磁盘文件夹 → 缺失
                                        # 区分方法：检查原始 chapters 字典中是否还有这个名字
                                        if ch_name in chapters:
                                            # 文件夹确实存在于磁盘（被其他分组占用）
                                            # → 跨分组重复，需要下载到带后缀的独立文件夹
                                            missing_chs.append(ch)
                                            verified_count += 1
                                            continue
                                        else:
                                            # 文件夹真的被删除了 → 视为缺失
                                            missing_chs.append(ch)
                                            verified_count += 1
                                            continue
                                # manifest 标记不完整（曾下载但失败）→ 视为不完整
                                if (isinstance(act, int) and act > 0
                                    and local_name_count.get(ch_name, 0) > 0):
                                    local_name_count[ch_name] -= 1
                                    incomplete_chs.append({
                                        "chapter": ch,
                                        "local": act,
                                        "remote": exp if isinstance(exp, int) and exp > 0 else remote_size,
                                    })
                                    verified_count += 1
                                    continue

                            # ---- 2. 未在 manifest: 用本地文件夹验证 ----
                            if local_name_count.get(ch_name, 0) > 0:
                                local_name_count[ch_name] -= 1
                                local_count = chapters.get(ch_name, 0)
                                # 检查图片数量是否完整（用 API size 字段）
                                if (isinstance(remote_size, int) and remote_size > 0
                                    and local_count < remote_size):
                                    incomplete_chs.append({
                                        "chapter": ch,
                                        "local": local_count,
                                        "remote": remote_size,
                                    })
                                else:
                                    verified_count += 1
                                continue

                            # ---- 3. manifest 无记录 + 本地无文件夹 → 完全缺失 ----
                            missing_chs.append(ch)

                        # 记录统计信息
                        comic["missing_chapters"] = missing_chs
                        comic["incomplete_chapters"] = incomplete_chs
                        comic["duplicate_chapters"] = duplicate_chs
                        comic["verified_count"] = verified_count
                        comic["local_count"] = len(chapters)

                        # build & save manifest for this comic
                        # 扫描时同步更新JSON：只保留文件夹存在的条目，清理已删除的
                        comic_base_dir = os.path.join(self.download_dir, name)
                        manifest = {}
                        # 用计数器跟踪哪些远程名字已被本地文件夹匹配（处理跨分组重名）
                        saved_names = {}
                        for ch in remote_chapters:
                            ch_name = ch.get("name", "")
                            if not ch_name:
                                continue
                            local_count = chapters.get(ch_name, 0)
                            folder_path = os.path.join(comic_base_dir, ch_name)
                            folder_exists = os.path.isdir(folder_path)

                            # 检查这个远程名是否已被前面的entry用掉了（跨分组重名）
                            name_use_count = saved_names.get(ch_name, 0)

                            if folder_exists and local_count > 0 and name_use_count == 0:
                                # 文件夹存在且还没被占用 → 正常记录
                                if ch_name in existing_manifest:
                                    rec = existing_manifest[ch_name]
                                    exp = rec.get("expected", 0)
                                    act = rec.get("actual", 0)
                                    if isinstance(exp, int) and exp > 0 and isinstance(act, int) and act >= exp:
                                        rec["actual"] = local_count
                                        rec["status"] = "complete" if local_count >= exp else "incomplete"
                                        manifest[ch_name] = rec
                                    else:
                                        manifest[ch_name] = {"expected": exp or 0, "actual": local_count, "status": "incomplete"}
                                else:
                                    manifest[ch_name] = {"expected": 0, "actual": local_count, "status": "complete"}
                                saved_names[ch_name] = 1
                            elif folder_exists and name_use_count == 0:
                                # 文件夹存在但图片数为0（空文件夹）
                                manifest[ch_name] = {"expected": 0, "actual": local_count, "status": "incomplete"}
                                saved_names[ch_name] = 1
                            elif name_use_count > 0 or not folder_exists:
                                # 跨分组重名（同名文件夹已被前一个entry占用）或 文件夹不存在
                                # → 标记为 missing（可下载），key加分组后缀以区分
                                grp = ch.get("_group_name", ch.get("_group", ""))
                                if grp:
                                    suffixed_key = f"{ch_name}({grp})"
                                else:
                                    suffixed_key = f"{ch_name}@{name_use_count}"
                                # 检查带后缀的文件夹是否已存在（之前下载过）
                                suffixed_path = os.path.join(comic_base_dir, suffixed_key)
                                if os.path.isdir(suffixed_path):
                                    # 带后缀的文件夹已存在 → 扫描其图片数
                                    suffixed_imgs = _count_images(suffixed_path)
                                    manifest[suffixed_key] = {"expected": ch.get("size", 0) or 0, "actual": suffixed_imgs, "status": "complete" if suffixed_imgs > 0 else "incomplete"}
                                else:
                                    manifest[suffixed_key] = {"expected": ch.get("size", 0) or 0, "actual": 0, "status": "missing"}
                                saved_names[ch_name] = name_use_count + 1
                        if manifest:
                            _save_dm_manifest(self.download_dir, name, manifest,
                                              comic.get("comic_status", ""),
                                              comic.get("comic_types", []),
                                              comic.get("comic_alias", ""),
                                              comic.get("comic_author", ""),
                                              comic.get("comic_popular", ""),
                                              comic.get("comic_updated", ""))
                    except Exception:
                        pass
            except Exception as e:
                comic["error"] = str(e)

            # 增量模式：更新已有条目 或 追加新条目
            scanned_names.add(name)
            if name in existing_map:
                # 已有 → 原地更新 comic dict
                idx = existing_map[name]
                self.local_comics[idx] = comic
                updated_indices.append(idx)
                # 实时更新树行（重新查找 iid 以防树被重建过）
                def _update_existing_row(c, target_name):
                    # 每次都从当前树中查找最新 iid（防止 stale reference）
                    current_iid = None
                    for ch_iid in self.tree_local.get_children():
                        vals = self.tree_local.item(ch_iid, "values")
                        if vals and len(vals) > 0 and vals[0] == target_name:
                            current_iid = ch_iid
                            break
                    if current_iid:
                        self._local_update_tree_row(c, current_iid)
                        # 强制立即刷新 UI（避免 tkinter 延迟阻塞导致全部完成后才更新）
                        try:
                            self.tree_local.update_idletasks()
                        except Exception:
                            pass
                    # 标记网格需刷新（不在此处重建，避免每行都全量重建）
                    self._grid_dirty = True
                self.root.after(0, lambda c=comic, n=name, i=idx, t=total: (
                    _update_existing_row(c, n),
                    self.lbl_local_count.config(text=f"检查中... {i+1}/{t}")))
            else:
                # 新漫画 → 追加到 local_comics + 插入新行到树
                self.local_comics.append(comic)
                def _insert_new_row(c):
                    # 构建显示值（复用 _local_update_tree_row 的逻辑但用 insert）
                    c.setdefault("local_count", len(c.get("local_chapters", {})))
                    c.setdefault("comic_status", "")
                    c.setdefault("comic_types", [])
                    c.setdefault("comic_author", "")
                    c.setdefault("comic_popular", "")
                    c.setdefault("comic_updated", "")
                    remote_n = len(c["remote_chapters"]) if c.get("matched") else "?"

                    # 简化版缺失计算（完整计算在最终刷新时做）
                    lc = c.get("local_count", 0)
                    if not c["matched"]:
                        missing_str = f"共 {lc} 章 (点击扫描检查更新)"
                    elif isinstance(remote_n, int) and remote_n != lc:
                        missing_str = f"⚠ 远程{remote_n} - 本地{lc}"
                    else:
                        missing_str = "已是最新"

                    iid = self.tree_local.insert("", "end", values=(
                        c["name"],
                        c.get("comic_author") or "-",
                        lc, remote_n,
                        c.get("comic_status") or "",
                        c.get("comic_popular") or "-",
                        ", ".join(c.get("comic_types", [])[:2]) or "-",
                        c.get("comic_updated") or "-",
                        missing_str))
                    # 设置标签颜色
                    if not c["matched"]:
                        self.tree_local.item(iid, tags=("no_match",))
                    # 强制刷新新行
                    try:
                        self.tree_local.update_idletasks()
                    except Exception:
                        pass
                    # 标记网格需刷新
                    self._grid_dirty = True

                self.root.after(0, lambda c=comic, t=total: (
                    _insert_new_row(c),
                    self.lbl_local_count.config(text=f"检查中... {len(self.local_comics)}/{t}")))

        # done — 移除已被删除的漫画 + 最终刷新
        self._local_scanning = False
        # 移除本次扫描中未出现的条目（文件夹被删除了）
        removed = [n for n in existing_map if n not in scanned_names]
        if removed:
            # 从 local_comics 中移除
            self.local_comics = [c for c in self.local_comics if c["name"] not in set(removed)]
            # 从树中移除对应行
            for n in removed:
                iid = tree_iids.get(n)
                if iid:
                    try:
                        self.tree_local.delete(iid)
                    except Exception:
                        pass
        total = len(self.local_comics)
        # ===== 全部扫描完成：保存 JSON 缓存（重启直接加载）=====
        self._save_local_cache()
        self.root.after(0, lambda: self._local_apply_filter())
        # 计数：使用与显示一致的新匹配逻辑（不再用旧的 missing_chapters 缓存）
        def _count_needs_update():
            has_missing = 0
            for c in self.local_comics:
                if not c.get("matched"):
                    has_missing += 1
                    continue
                remote_n = len(c.get("remote_chapters", []))
                local_n = c.get("local_n", 0)
                missing_names = c.get("_missing_names", [])
                downloadable = c.get("_downloadable", [])
                duplicate = c.get("_duplicate_display", [])
                if missing_names or downloadable or duplicate or (isinstance(remote_n, int) and remote_n != local_n):
                    has_missing += 1
            return has_missing
        has_missing = _count_needs_update()
        self.root.after(0, lambda h=has_missing, t=total: (
            self._status(f"扫描完成: {t} 部漫画, {h} 部可更新"),
            self.lbl_local_count.config(text=f"共 {t} 部, {h} 部需更新")))

    def _local_compute_incomplete(self, c, local_chapters_dict, remote_chapters):
        """检测本地已下载但页数不足的章节（缺页）。

        基于 remote_chapters 的 size 字段（每章应有图片数）对比本地实际图片数。
        打开在线详情 / 全部扫描后 remote_chapters 都含 size 数据，无需依赖 manifest。

        返回: [{name, local, remote}, ...] (local=实际页数, remote=应有页数)
        """
        if not remote_chapters:
            return []
        # 构建 远程章节名 -> size 映射（含分组后缀名，如 "第01话(单行本)"）
        remote_size_map = {}
        for rc in remote_chapters:
            if not isinstance(rc, dict):
                continue
            rn = rc.get("name", "")
            sz = rc.get("size", 0)
            if rn:
                remote_size_map[rn] = sz
                grp = rc.get("_group_name", rc.get("_group", ""))
                if grp:
                    remote_size_map[f"{rn}({grp})"] = sz
        incomplete = []
        for local_name, local_imgs in local_chapters_dict.items():
            exp = remote_size_map.get(local_name)
            if isinstance(exp, int) and exp > 0 and isinstance(local_imgs, int) and local_imgs < exp:
                incomplete.append({
                    "name": local_name,
                    "local": local_imgs,
                    "remote": exp,
                })
        return incomplete

    def _local_update_tree_row(self, comic, iid):
        """原地更新树行（不删除/插入，用于扫描时增量刷新）。
        复用 _local_rebuild_tree 的显示逻辑，但只操作单行。"""
        if not iid:
            return
        tree = self.tree_local
        # 标签配置
        tree.tag_configure("has_update", foreground="#d32f2f")
        tree.tag_configure("no_match", foreground="#999")
        tree.tag_configure("incomplete", foreground="#e67e22")

        c = comic
        # 远程数：优先用真实远程章节列表，否则用缓存（显示扫描过的总数）
        if c.get("matched") and c.get("remote_chapters"):
            remote_n = len(c["remote_chapters"])
        elif c.get("matched") and c.get("remote_n_cached"):
            remote_n = c["remote_n_cached"]
        else:
            remote_n = "?"

        # 构建本地名称池（同 _local_rebuild_tree）
        comic_base_dir = os.path.join(self.download_dir, c["name"])
        local_chapters_dict = c.get("local_chapters", {})
        try:
            if os.path.isdir(comic_base_dir):
                for entry in os.scandir(comic_base_dir):
                    if entry.is_dir() and entry.name not in local_chapters_dict:
                        imgs = _count_images(entry.path)
                        if imgs > 0:
                            local_chapters_dict[entry.name] = imgs
        except Exception:
            pass

        local_pool = {}
        for n in local_chapters_dict.keys():
            local_pool[n] = local_pool.get(n, 0) + 1

        matched_remote = 0
        missing_names = []
        downloadable = []
        duplicate_display = []

        has_real_remote = bool(c.get("remote_chapters"))
        if c.get("matched") and has_real_remote and isinstance(remote_n, int) and remote_n > 0:
            for rc in c["remote_chapters"]:
                if not isinstance(rc, dict):
                    continue
                rn = rc.get("name", "")
                if not rn:
                    continue
                grp = rc.get("_group_name", rc.get("_group", ""))
                if local_pool.get(rn, 0) > 0:
                    local_pool[rn] -= 1
                    matched_remote += 1
                    continue
                if grp:
                    suffixed = f"{rn}({grp})"
                    if local_pool.get(suffixed, 0) > 0:
                        local_pool[suffixed] -= 1
                        matched_remote += 1
                        continue
                has_original_folder = rn in local_chapters_dict
                has_suffixed_folder = grp and (f"{rn}({grp})" in local_chapters_dict)
                if has_suffixed_folder:
                    duplicate_display.append(f"{rn}({grp})")
                elif has_original_folder:
                    downloadable.append(f"{rn}({grp})" if grp else rn)
                else:
                    # 本地完全没有此章节的任何版本 → 真正的缺失（无论 grp 是否存在）
                    missing_names.append(rn)

        if c.get("matched") and has_real_remote and isinstance(remote_n, int) and remote_n > 0:
            local_n = matched_remote
        else:
            local_n = c.get("local_count", len(c.get("local_chapters", {})))
        c["local_n"] = local_n
        c["_missing_names"] = missing_names
        c["_downloadable"] = downloadable
        c["_duplicate_display"] = duplicate_display

        # 缺页检测（本地有章节但页数不足）：基于 remote_chapters 的 size 对比本地图片数
        incomplete_list = self._local_compute_incomplete(c, local_chapters_dict, c.get("remote_chapters", []))
        c["_incomplete"] = incomplete_list

        # 组装显示文字（缺失章节 + 缺页 合并展示）
        parts = []
        if missing_names:
            more = f" ...等共{len(missing_names)}项" if len(missing_names) > 3 else ""
            parts.append("[缺失] " + ", ".join(missing_names[:3]) + more)
        if incomplete_list:
            inc_items = [f"{inc['name']}({inc['local']}/{inc['remote']})" for inc in incomplete_list[:3]]
            more = f" ...等共{len(incomplete_list)}项" if len(incomplete_list) > 3 else ""
            parts.append("[缺页] " + ", ".join(inc_items) + more)
        if parts:
            missing_str = "; ".join(parts)
        elif downloadable:
            more = f" ...等共{len(downloadable)}项" if len(downloadable) > 3 else ""
            missing_str = "[需下载] " + ", ".join(downloadable[:3]) + more
        elif duplicate_display:
            more = f" ...等共{len(duplicate_display)}项" if len(duplicate_display) > 3 else ""
            missing_str = "[重复] " + ", ".join(duplicate_display[:3]) + more
        elif not c["matched"]:
            lc = c.get("local_count", len(c.get("local_chapters", {})))
            missing_str = f"共 {lc} 章 (点击扫描检查更新)"
        elif isinstance(remote_n, int) and remote_n != local_n:
            if remote_n > local_n:
                missing_str = f"⚠ 远程{remote_n} - 本地{local_n} = {remote_n-local_n}项差异"
            else:
                missing_str = f"⚠ 本地{local_n} > 远程{remote_n} ({local_n-remote_n}项本地独有)"
        else:
            missing_str = "已是最新"

        # 元数据：优先使用 comic 对象（API 最新数据），回退到 manifest（上次扫描缓存）
        comic_status_display = c.get("comic_status", "")
        comic_types_display = c.get("comic_types", []) or []
        comic_author_display = c.get("comic_author", "")
        comic_popular_display = c.get("comic_popular", "")
        comic_updated_display = c.get("comic_updated", "")

        # comic 对象没有时才从 manifest 回退
        if not comic_status_display or not comic_types_display or not comic_author_display or not comic_popular_display:
            try:
                man = _load_dm_manifest(self.download_dir, c["name"])
                if not comic_status_display:
                    comic_status_display = man.get("comic_status", "")
                if not comic_types_display:
                    comic_types_display = man.get("comic_types", []) or []
                if not comic_author_display:
                    comic_author_display = man.get("comic_author", "")
                if not comic_popular_display:
                    comic_popular_display = man.get("comic_popular", "")
                if not comic_updated_display:
                    comic_updated_display = man.get("comic_updated", "")
            except Exception:
                pass
        if not comic_updated_display:
            comic_updated_display = c.get("comic_updated", "")
        types_str = ", ".join(comic_types_display[:2]) if comic_types_display else ""

        # 原地更新行值
        try:
            tree.set(iid, values=(
                c["name"],
                comic_author_display or "-",
                local_n, remote_n,
                comic_status_display if comic_status_display and comic_status_display != "-" else "",
                comic_popular_display or "-",
                types_str or "-",
                comic_updated_display or "-",
                missing_str))
            # 强制刷新 UI（确保立即可见）
            try:
                tree.update_idletasks()
            except Exception:
                pass
            # 更新标签颜色
            if missing_names:
                tree.item(iid, tags=("has_update",))
            elif incomplete_list:
                tree.item(iid, tags=("incomplete",))
            elif downloadable:
                tree.item(iid, tags=("incomplete",))
            elif duplicate_display:
                tree.item(iid, tags=("incomplete",))
            elif not c["matched"]:
                tree.item(iid, tags=("no_match",))
            else:
                tree.item(iid, tags=())
        except Exception:
            pass  # 行可能已被删除

    def _local_rebuild_tree(self, new_comic=None):
        """重建/添加本地库存树
        new_comic=None: 全量重建（用于扫描开始前清空/扫描完成刷新）
        new_comic=<dict>: 增量插入单个漫画（用于扫描过程中显示进度）
        """
        tree = self.tree_local
        # 标签配置（每次重建都重新配置，防止增量插入时未生效）
        tree.tag_configure("has_update", foreground="#d32f2f")
        tree.tag_configure("no_match", foreground="#999")
        tree.tag_configure("incomplete", foreground="#e67e22")

        if new_comic is None:
            tree.delete(*tree.get_children())
            comics_to_show = self.local_comics
        else:
            # 增量插入模式
            comics_to_show = [new_comic]

        for c in comics_to_show:
            # ⚠️ 注意：不再使用缓存的 missing_chapters/incomplete_chapters/duplicate_chapters
            # 构建显示文字！统一匹配算法（下方）的结果是唯一权威数据源
            # 远程数：优先用真实远程章节列表，否则用缓存（来自 JSON 缓存加载）
            if c.get("matched") and c.get("remote_chapters"):
                remote_n = len(c["remote_chapters"])
            elif c.get("matched") and c.get("remote_n_cached"):
                remote_n = c["remote_n_cached"]
            else:
                remote_n = "?"

            # ===== 统一匹配算法：保证 local_n + missing + downloadable = remote_n =====
            # 不再独立计算 local_n，而是从匹配结果推导，避免矛盾
            comic_base_dir = os.path.join(self.download_dir, c["name"])

            # 1. 构建本地可用名称池（磁盘文件夹 + manifest中存在的后缀文件夹）
            local_chapters_dict = c.get("local_chapters", {})
            # 重扫磁盘确保包含所有文件夹（含之前下载产生的后缀文件夹）
            try:
                if os.path.isdir(comic_base_dir):
                    for entry in os.scandir(comic_base_dir):
                        if entry.is_dir() and entry.name not in local_chapters_dict:
                            imgs = _count_images(entry.path)
                            if imgs > 0:
                                local_chapters_dict[entry.name] = imgs
            except Exception:
                pass

            # 2. 用计数器构建本地名称池（每个文件夹可被匹配一次）
            local_pool = {}
            for n in local_chapters_dict.keys():
                local_pool[n] = local_pool.get(n, 0) + 1

            # 3. 统一匹配每个远程条目（仅当真实存在 remote_chapters 数据时才做匹配）
            matched_remote = 0      # 成功匹配到本地的远程条目数 (= 最终显示的 local_n)
            missing_names = []       # 真正缺失（无分组信息或无法下载）
            downloadable = []        # 可下载的同名章节（跨分组重复，有分组信息）
            duplicate_display = []   # 已有同名文件夹的跨分组条目

            has_real_remote = bool(c.get("remote_chapters"))
            if c.get("matched") and has_real_remote and isinstance(remote_n, int) and remote_n > 0:
                for rc in c["remote_chapters"]:
                    if not isinstance(rc, dict):
                        continue
                    rn = rc.get("name", "")
                    if not rn:
                        continue
                    grp = rc.get("_group_name", rc.get("_group", ""))

                    # 策略A：精确匹配远程名
                    if local_pool.get(rn, 0) > 0:
                        local_pool[rn] -= 1
                        matched_remote += 1
                        continue

                    # 策略B：匹配带分组后缀的名（如"第156话(單行本)"）
                    if grp:
                        suffixed = f"{rn}({grp})"
                        if local_pool.get(suffixed, 0) > 0:
                            local_pool[suffixed] -= 1
                            matched_remote += 1
                            continue

                    # 策略C：未匹配上 → 判断类型
                    # 检查本地是否有同名文件夹（被其他远程条目用掉了）
                    has_original_folder = rn in local_chapters_dict
                    has_suffixed_folder = grp and (f"{rn}({grp})" in local_chapters_dict)

                    if has_suffixed_folder:
                        # 后缀文件夹存在但计数耗尽（不应该发生，但防御性处理）
                        duplicate_display.append(f"{rn}({grp})")
                    elif has_original_folder:
                        # 原名文件夹存在但被其他分组用掉了 → 可以下载到后缀文件夹
                        downloadable.append(f"{rn}({grp})" if grp else rn)
                    elif grp:
                        # 无任何文件夹 → 可下载（需要创建后缀文件夹）
                        downloadable.append(f"{rn}({grp})")
                    else:
                        # 无分组信息 → 真正缺失
                        missing_names.append(rn)

            # 4. 最终 local_n：有真实远程数据时用匹配数，否则用本地实际章节数
            if c.get("matched") and has_real_remote and isinstance(remote_n, int) and remote_n > 0:
                local_n = matched_remote
            else:
                local_n = c.get("local_count", len(c.get("local_chapters", {})))
            # 缓存到 comic dict（供「需更新」计数使用）
            c["local_n"] = local_n
            c["_missing_names"] = missing_names
            c["_downloadable"] = downloadable
            c["_duplicate_display"] = duplicate_display

            # 缺页检测（本地有章节但页数不足）：基于 remote_chapters 的 size 对比本地图片数
            incomplete_list = self._local_compute_incomplete(c, local_chapters_dict, c.get("remote_chapters", []))
            c["_incomplete"] = incomplete_list

            # 5. 组装显示文字（缺失章节 + 缺页 合并展示，始终使用实时匹配结果）
            parts = []
            if missing_names:
                more = f" ...等共{len(missing_names)}项" if len(missing_names) > 3 else ""
                parts.append("[缺失] " + ", ".join(missing_names[:3]) + more)
            if incomplete_list:
                inc_items = [f"{inc['name']}({inc['local']}/{inc['remote']})" for inc in incomplete_list[:3]]
                more = f" ...等共{len(incomplete_list)}项" if len(incomplete_list) > 3 else ""
                parts.append("[缺页] " + ", ".join(inc_items) + more)
            if parts:
                missing_str = "; ".join(parts)
            elif downloadable:
                more = f" ...等共{len(downloadable)}项" if len(downloadable) > 3 else ""
                missing_str = "[需下载] " + ", ".join(downloadable[:3]) + more
            elif duplicate_display:
                more = f" ...等共{len(duplicate_display)}项" if len(duplicate_display) > 3 else ""
                missing_str = "[重复] " + ", ".join(duplicate_display[:3]) + more
            elif not c["matched"]:
                # 快速加载模式：显示本地章节数，提示用户点扫描检查更新
                lc = c.get("local_count", len(c.get("local_chapters", {})))
                missing_str = f"共 {lc} 章 (点击扫描检查更新)"
            elif isinstance(remote_n, int) and remote_n != local_n:
                if remote_n > local_n:
                    missing_str = f"⚠ 远程{remote_n} - 本地{local_n} = {remote_n-local_n}项差异"
                else:
                    missing_str = f"⚠ 本地{local_n} > 远程{remote_n} ({local_n-remote_n}项本地独有)"
            else:
                missing_str = "已是最新"

            # ===== 元数据：优先 comic 对象（API 最新），回退 manifest（缓存）=====
            comic_status_display = c.get("comic_status", "")
            comic_types_display = c.get("comic_types", []) or []
            comic_author_display = c.get("comic_author", "")
            comic_popular_display = c.get("comic_popular", "")
            comic_updated_display = c.get("comic_updated", "")

            # comic 对象没有时才从 manifest 回退
            if not comic_status_display or not comic_types_display or not comic_author_display or not comic_popular_display:
                try:
                    man = _load_dm_manifest(self.download_dir, c["name"])
                    if not comic_status_display:
                        comic_status_display = man.get("comic_status", "")
                    if not comic_types_display:
                        comic_types_display = man.get("comic_types", []) or []
                    if not comic_author_display:
                        comic_author_display = man.get("comic_author", "")
                    if not comic_popular_display:
                        comic_popular_display = man.get("comic_popular", "")
                    if not comic_updated_display:
                        comic_updated_display = man.get("comic_updated", "")
                except Exception:
                    pass
            types_str = ", ".join(comic_types_display[:2]) if comic_types_display else ""

            # ===== 筛选逻辑 =====
            show_row = True
            # 搜索词筛选
            search_text = getattr(self, 'local_search_var', None)
            if search_text:
                kw = search_text.get().strip().lower()
                if kw and kw not in c["name"].lower():
                    show_row = False
            # 状态筛选
            status_filter = getattr(self, 'local_status_var', None)
            if status_filter and show_row:
                sf = status_filter.get()
                if sf != "全部":
                    if sf == "连载中" and comic_status_display != "连载中":
                        show_row = False
                    elif sf == "已完结" and comic_status_display != "已完结":
                        show_row = False
            # 分类筛选
            cat_filter = getattr(self, 'local_category_var', None)
            if cat_filter and show_row:
                cf = cat_filter.get()
                if cf != "全部" and cf not in comic_types_display:
                    show_row = False

            if show_row:
                iid = tree.insert("", tk.END, values=(
                    c["name"],
                    comic_author_display or "-",
                    local_n, remote_n,
                    comic_status_display if comic_status_display and comic_status_display != "-" else "",
                    comic_popular_display or "-",
                    types_str or "-",
                    comic_updated_display or "-",
                    missing_str))
                # 标签颜色
                if missing_names:  # 真正缺失 → 红
                    tree.item(iid, tags=("has_update",))
                elif incomplete_list:  # 缺页（本地有但页数不足）→ 橙
                    tree.item(iid, tags=("incomplete",))
                elif downloadable:  # 可下载的同名章节 → 橙
                    tree.item(iid, tags=("incomplete",))
                elif duplicate_display:  # 重复(非缺失) → 橙
                    tree.item(iid, tags=("incomplete",))
                elif not c["matched"]:
                    tree.item(iid, tags=("no_match",))

        # ===== 自动补充缺失的元数据（状态/题材/别名/作者/热度/更新）=====
        self._enrich_local_metadata(tree)
        # ===== 同步章节状态：对"已是最新"的漫画写入章节级 complete 记录 =====
        if new_comic is None:  # 只在全量重建时同步（增量模式不做）
            self._sync_chapter_status_from_local(tree)

    def _enrich_local_metadata(self, tree):
        """后台异步补充本地库存中缺失的漫画元数据（状态/题材/别名/作者/热度/更新）。
        对缺少 status 或 types 的行自动调用 comic_detail 获取完整信息，
        同时更新 manifest JSON 文件持久化。"""
        # 本地库存列: values=(漫画名, 作者, 本地, 远程, 状态, 热度, 题材, 更新, 缺失/新章节)
        COL_STATUS = 4
        COL_HOT = 5
        COL_TYPES = 6
        COL_AUTHOR = 1
        COL_UPDATED = 7

        def enrich_one(idx, c):
            """对单条漫画补充元数据"""
            try:
                pw = c.get("path_word", "")
                if not pw:
                    return
                detail = self.api.comic_detail(pw)
                if not detail or not isinstance(detail, dict):
                    return
                co = detail.get("comic", detail) if isinstance(detail.get("comic"), dict) else detail
                if not isinstance(co, dict):
                    return

                # ===== 提取所有元数据 =====
                # 状态（使用统一辅助函数，多字段回退）
                comic_status = _extract_status_from_comic_obj(co)
                # 暂时不写占位符，等网页抓取后再判断（避免 "-" 阻断抓取条件）

                # 题材
                comic_types = []
                types_raw = co.get("types", co.get("theme", []))
                if isinstance(types_raw, list):
                    comic_types = [t.get("name", t) if isinstance(t, dict) else str(t) for t in types_raw if t]
                elif isinstance(types_raw, str):
                    comic_types = [types_raw]

                # 别名
                comic_alias = ""
                alias = co.get("alias", "")
                if isinstance(alias, list):
                    comic_alias = ", ".join(str(a) for a in alias[:3] if a)
                elif isinstance(alias, str):
                    comic_alias = alias

                # 作者
                comic_author = field_list(co, "author")

                # 热度
                comic_popular = ""
                popular = co.get("popular", co.get("hot_num", co.get("hot_hit", 0)))
                if isinstance(popular, (int, float)) and popular > 0:
                    if popular >= 10000:
                        comic_popular = f"{popular / 10000:.1f}W"
                    else:
                        comic_popular = str(int(popular))

                # 最后更新（多字段回退）
                _upd = (co.get("datetime_updated", "") or
                        co.get("updated_at", "") or
                        co.get("updated", "") or
                        co.get("last_update", ""))
                comic_updated = str(_upd)[:10] if _upd and str(_upd) not in ("", "0", "None") else ""

                # ===== HTML 网页抓取兜底：API 没返回时从网页 HTML 抓 =====
                if (not comic_status or not comic_author or not comic_popular
                        or not comic_updated or not comic_types):
                    try:
                        _web = _scrape_comic_meta_from_web(pw)
                        if isinstance(_web, dict):
                            if not comic_status and _web.get("status"):
                                comic_status = _web["status"]
                            if not comic_author and _web.get("author"):
                                comic_author = _web["author"]
                            if not comic_popular and _web.get("popular"):
                                comic_popular = _web["popular"]
                            if not comic_updated and _web.get("updated"):
                                comic_updated = _web["updated"]
                            if not comic_types and _web.get("types"):
                                comic_types = _web["types"]
                            if not comic_alias and _web.get("alias"):
                                comic_alias = _web["alias"]
                    except Exception:
                        pass
                # 占位符
                if not comic_status:
                    comic_status = "-"

                # ===== 更新内存中的 comic 对象 =====
                c["comic_status"] = comic_status
                c["comic_types"] = comic_types
                c["comic_alias"] = comic_alias
                c["comic_author"] = comic_author
                c["comic_popular"] = comic_popular
                c["comic_updated"] = comic_updated

                # ===== 更新 manifest 文件（持久化）=====
                try:
                    man = _load_dm_manifest(self.download_dir, c["name"])
                    chapters = man.get("chapters", {}) if isinstance(man, dict) else {}
                    _save_dm_manifest(self.download_dir, c["name"], chapters,
                                      comic_status, comic_types,
                                      comic_alias, comic_author,
                                      comic_popular, comic_updated)
                except Exception:
                    pass

                # ===== 更新树行显示 =====
                children = tree.get_children()
                if idx < len(children):
                    iid = children[idx]
                    vals = list(tree.item(iid, "values"))
                    if len(vals) > COL_STATUS:
                        # 只更新原来为空的字段（保留已有数据）
                        if not vals[COL_STATUS] or vals[COL_STATUS] == "-":
                            # "-" 占位符视为空，显示空白而非 "-"
                            vals[COL_STATUS] = comic_status if comic_status and comic_status != "-" else ""
                        if not vals[COL_AUTHOR] or vals[COL_AUTHOR] == "-":
                            vals[COL_AUTHOR] = comic_author or "-"
                        if not vals[COL_HOT] or vals[COL_HOT] == "-":
                            vals[COL_HOT] = comic_popular or "-"
                        if not vals[COL_TYPES] or vals[COL_TYPES] == "-":
                            vals[COL_TYPES] = ", ".join(comic_types[:2]) if comic_types else "-"
                        if not vals[COL_UPDATED] or vals[COL_UPDATED] == "-":
                            vals[COL_UPDATED] = comic_updated or "-"
                        try:
                            tree.item(iid, values=tuple(vals))
                        except tk.TclError:
                            pass
            except Exception:
                pass  # 静默失败，不影响主流程

        def worker():
            children = tree.get_children()
            for idx, iid in enumerate(children):
                if idx >= len(self.local_comics):
                    break
                c = self.local_comics[idx]
                # 检查是否需要补充（状态或题材为空/缺失）
                # 加 try/except 防护：tree 可能在并发重建时 iid 已失效
                try:
                    vals = tree.item(iid, "values") if iid else ()
                except tk.TclError:
                    continue  # 该行已被删除（tree 被并发修改），跳过
                need_enrich = False
                if len(vals) > COL_STATUS:
                    if not vals[COL_STATUS] or vals[COL_STATUS] == "-" or not vals[COL_TYPES] or vals[COL_TYPES] == "-":
                        need_enrich = True
                if need_enrich:
                    enrich_one(idx, c)
                    import time as _t; _t.sleep(0.2)  # 限速避免触发 API 限流

        threading.Thread(target=worker, daemon=True).start()

    def _sync_chapter_status_from_local(self, tree):
        """对本地库存中"已是最新"的漫画，自动写入章节级 complete 记录到 manifest。
        解决章节列表显示"待确认"但本地库存显示"已是最新"的不一致问题。
        后台异步执行，不阻塞 UI。"""
        def worker():
            import time as _t
            children = tree.get_children()
            for idx, iid in enumerate(children):
                if idx >= len(self.local_comics):
                    break
                c = self.local_comics[idx]
                # 只处理已匹配的漫画
                if not c.get("matched"):
                    continue
                remote_chs = c.get("remote_chapters", [])
                if not remote_chs:
                    continue
                local_chs = c.get("local_chapters", {})
                comic_name = c.get("name", "")
                # 计算匹配的章节数（去重，因为可能有跨分组重复）
                matched_names = set()
                for rc in remote_chs:
                    if not isinstance(rc, dict):
                        continue
                    rn = rc.get("name", "")
                    if rn and rn in local_chs:
                        matched_names.add(rn)
                if not matched_names:
                    continue
                # 检查 manifest 是否已有章节记录
                try:
                    man = _load_dm_manifest(self.download_dir, comic_name)
                except Exception:
                    man = {}
                existing_chapters = man.get("chapters", {}) if isinstance(man, dict) else {}
                # 如果已有足够记录，跳过
                if len(existing_chapters) >= len(matched_names):
                    continue
                # 写入章节记录
                for ch_name in matched_names:
                    if ch_name in existing_chapters:
                        continue
                    local_count = local_chs.get(ch_name, 0)
                    if local_count > 0:
                        existing_chapters[ch_name] = {
                            "expected": local_count,
                            "actual": local_count,
                            "status": "complete"
                        }
                # 保存 manifest
                try:
                    _save_dm_manifest(self.download_dir, comic_name, existing_chapters)
                except Exception:
                    pass
                _t.sleep(0.05)  # 短暂延时

        threading.Thread(target=worker, daemon=True).start()

    def _local_apply_filter(self):
        """根据搜索词、状态、分类筛选重新构建本地库存树"""
        if not getattr(self, 'local_comics', None):
            return
        # 更新分类下拉选项（从所有已扫描漫画中收集）
        all_types = set()
        for c in self.local_comics:
            types_list = c.get("comic_types", [])
            if not types_list:
                try:
                    man = _load_dm_manifest(self.download_dir, c["name"])
                    types_list = man.get("comic_types", [])
                except Exception:
                    pass
            if types_list:
                all_types.update(types_list)
        # 更新分类下拉（保持当前选择不变）
        cb = getattr(self, 'cb_local_category', None)
        if cb and all_types:
            current = self.local_category_var.get()
            new_values = ["全部"] + sorted(all_types)
            cb['values'] = new_values
            if current not in new_values:
                self.local_category_var.set("全部")
        # 重建树（筛选逻辑在 _local_rebuild_tree 内部）
        self._local_rebuild_tree()
        # 网格视图也要同步刷新
        if getattr(self, 'local_view_var', None) and self.local_view_var.get() == "网格":
            self._local_rebuild_grid()

    def _local_on_double_click(self, event):
        sel = self.tree_local.selection()
        if not sel:
            return
        idx = self.tree_local.index(sel[0])
        if idx >= len(self.local_comics):
            return
        self._local_open_detail(self.local_comics[idx])

    def _local_on_single_click(self, event):
        """单击 tree_local：检测是否点了「缺失/新章节」列 → 触发单本漫画远程扫描/下载缺失"""
        tree = event.widget
        row = tree.identify_row(event.y)
        if not row:
            return
        col = tree.identify_column(event.x)
        # "缺失/新章节" 是第 9 列 (#9)
        if col != "#9":
            return
        idx = tree.index(row)
        if idx >= len(self.local_comics):
            return
        c = self.local_comics[idx]

        # Case 1: 未匹配或无远程数据 → 触发单本扫描（原有逻辑）
        if not c.get("matched") or not len(c.get("remote_chapters", [])) > 0:
            self._local_scan_single(c, row)
            return

        # Case 2: 已匹配且有远程数据 → 检查是否有实际缺失/缺页可下载
        # 重新计算实时缺失状态（基于当前 remote_chapters + 本地文件）
        missing = c.get("_missing_names", [])
        incomplete = c.get("_incomplete", [])
        downloadable = c.get("_downloadable", [])

        has_actionable = bool(missing or incomplete or downloadable)
        if has_actionable:
            # 有可操作的缺失项 → 直接添加到下载队列
            self._local_download_missing(c, row)
        else:
            # 无缓存缺失但显示有差异（如 "远程68-本地11=57项差异"）
            # 或 remote_chapters 可能是旧数据 → 触发重新查询网络
            remote_n = len(c.get("remote_chapters", []))
            local_n = c.get("local_n", len(c.get("local_chapters", {})))
            if isinstance(remote_n, int) and isinstance(local_n, int) and remote_n > local_n:
                # 有数量差异但无具体缺失列表 → 重新拉取最新章节
                self._local_refresh_and_download(c, row)
            else:
                # 真正的最新状态
                messagebox.showinfo("提示", f"「{c['name']}」已是最新")

    def _local_scan_single(self, c, iid):
        """后台线程：对单本漫画执行搜索+详情+章节比对，更新显示"""
        name = c["name"]
        existing_pw = c.get("path_word", "")

        def _update_status(msg):
            try:
                self.root.after(0, lambda m=msg: self._status(m))
            except Exception:
                pass

        def _update_row():
            """在主线程更新该行显示"""
            try:
                self._local_update_tree_row(c, iid)
                self._local_apply_filter()
                # 标记网格需刷新
                self._grid_dirty = True
            except Exception:
                pass

        def _worker():
            _update_status(f"正在检查「{name}」的远程更新...")

            # Step 1: 如果已有 path_word，直接拉详情和章节
            pw = existing_pw
            if not pw:
                # 需要先搜索
                try:
                    result = self.api.search(name, 0)
                    # _curl 已剥离 results 包装层，直接取 list
                    comics = result.get("list", []) if isinstance(result, dict) else []
                    # 精确匹配
                    best = None
                    for mc in comics:
                        mn = mc.get("name", "")
                        if mn == name or mn == name.replace(" ", ""):
                            best = mc
                            break
                    if not best and comics:
                        best = comics[0]
                    if best:
                        pw = best.get("path_word", "")
                        c["path_word"] = pw
                        c["uuid"] = best.get("uuid", "")
                        c["cover_url"] = best.get("cover_url", "")
                        # 同步作者等元数据
                        if best.get("author"):
                            c["comic_author"] = best["author"]
                        if best.get("popular"):
                            c["comic_popular"] = str(best["popular"])
                        if best.get("status"):
                            c["comic_status"] = best["status"]
                        if best.get("types"):
                            c["comic_types"] = best["types"]
                except Exception as e:
                    _update_status(f"搜索「{name}」失败: {e}")
                    _update_row()
                    return

            if not pw:
                _update_status(f"未找到「{name}」的在线匹配")
                _update_row()
                return

            c["matched"] = True

            # Step 2: 拉取远程章节列表
            try:
                ch_list = self.api.chapters(pw)
                remote_chapters = []
                if isinstance(ch_list, dict):
                    groups = ch_list.get("results", {}).get("groups", {}) or ch_list.get("groups", {})
                    if groups:
                        # 分组漫画：遍历所有分组
                        seen_total = ch_list.get("results", {}).get("total") or ch_list.get("total")
                        for gp_name, gp_data in groups.items():
                            off = 0
                            while True:
                                try:
                                    ch_result = self.api.chapters(pw, gp_name, off=off)
                                    if isinstance(ch_result, dict):
                                        chs = ch_result.get("results", {}).get("list", []) or ch_result.get("list", [])
                                    else:
                                        chs = []
                                    if not chs:
                                        break
                                    for ch in chs:
                                        ch["_group_name"] = gp_name
                                    remote_chapters.extend(chs)
                                    off += len(chs)
                                    if seen_total is not None and len(remote_chapters) >= seen_total:
                                        break
                                    import time as _t; _t.sleep(0.3)
                                except Exception:
                                    break
                    else:
                        remote_chapters = ch_list.get("results", {}).get("list", []) or ch_list.get("list", []) or []
                elif isinstance(ch_list, list):
                    remote_chapters = ch_list

                c["remote_chapters"] = remote_chapters

                # Step 3: 计算比对结果
                local_chs = c.get("local_chapters", {})
                local_names = set(local_chs.keys())
                # 也读 manifest 补充
                try:
                    man = _load_dm_manifest(self.download_dir, name)
                    if isinstance(man, dict) and man.get("chapters"):
                        local_names |= set(man["chapters"].keys())
                except Exception:
                    pass

                remote_names = []
                for rc in remote_chapters:
                    rn = rc.get("name", "") if isinstance(rc, dict) else str(rc)
                    remote_names.append(rn)

                # 简单比对：远程有但本地没有的 = 缺失
                missing = [rn for rn in remote_names if rn not in local_names]
                c["_missing_names"] = missing
                c["local_n"] = len(local_names)

                _update_status(f"「{name}」检查完成: 本地{len(local_names)}章, 远程{len(remote_chapters)}章, 缺失{len(missing)}章")

            except Exception as e:
                _update_status(f"获取「{name}」远程章节失败: {e}")

            _update_row()
            # 单本扫描完成：增量保存 JSON 缓存
            self._save_local_cache()

        # 【v159】必须在 def _worker 之后才启动线程（避免 UnboundLocalError）
        import threading as _threading
        _threading.Thread(target=_worker, daemon=True).start()

    def _local_download_missing(self, c, iid):
        """将已计算的缺失/缺页章节添加到下载队列（无需重新查询 API）"""
        import re as _re
        name = c["name"]
        pw = c.get("path_word", "")
        missing = c.get("_missing_names", [])
        incomplete = c.get("_incomplete", [])
        downloadable = c.get("_downloadable", [])

        count = 0
        # 缺失章节（远程有、本地完全无）
        for ch_name in missing:
            # 从 remote_chapters 找到完整 chapter dict
            ch_dict = None
            for rc in c.get("remote_chapters", []):
                if isinstance(rc, dict) and rc.get("name", "") == ch_name:
                    ch_dict = rc
                    break
            if ch_dict:
                self.add_dl(name, pw, ch_dict)
                count += 1

        # 缺页章节（本地有但页数不足）→ 强制重新下载覆盖
        for inc in incomplete:
            ch_dict = None
            inc_name = inc.get("name", "") if isinstance(inc, dict) else ""
            for rc in c.get("remote_chapters", []):
                if isinstance(rc, dict) and rc.get("name", "") == inc_name:
                    ch_dict = rc
                    break
            if ch_dict:
                # 【补丁25】透传 _local_folder 提示（base-name 回退时指向实际本地文件夹）
                _extra = {}
                if isinstance(inc, dict) and inc.get("_local_folder"):
                    _extra["_local_folder"] = inc["_local_folder"]
                self.add_dl(name, pw, ch_dict, force=True, **_extra)
                count += 1

        # 可下载的跨分组同名章节（dl_name 可能带 (group) 后缀）
        for dl_name in downloadable:
            # 去掉 (group) 后缀得到原始章名
            bare_name = _re.sub(r"\(.*\)$", "", dl_name).strip()
            ch_dict = None
            for rc in c.get("remote_chapters", []):
                if not isinstance(rc, dict):
                    continue
                rc_name = rc.get("name", "")
                # 优先匹配完全相等，否则按 bare name 匹配（处理 (group) 后缀情况）
                if rc_name == dl_name or rc_name == bare_name:
                    ch_dict = rc
                    break
            if ch_dict:
                self.add_dl(name, pw, ch_dict)
                count += 1

        if count > 0:
            self.nb.select(self.dl_page_frame)
            self._status(f"已添加 {count} 个缺失/缺页章到下载队列「{name}」")
        else:
            messagebox.showinfo("提示", f"「{name}」没有需要下载的缺失章节")

    def _local_refresh_and_download(self, c, iid):
        """重新查询网络获取最新远程章节 → 计算缺失 → 添加到下载队列。
        用于：显示"XX项差异"但无具体缺失列表的情况（remote_chapters 为空或过期）。"""
        name = c["name"]
        pw = c.get("path_word", "")

        def _update_status(msg):
            try:
                self.root.after(0, lambda m=msg: self._status(m))
            except Exception:
                pass

        def _update_row():
            try:
                self._local_update_tree_row(c, iid)
                self._local_apply_filter()
                self._grid_dirty = True
            except Exception:
                pass

        def _worker():
            # 【v159】pw 在下方搜索分支会被重新赋值，必须声明 nonlocal，
            # 否则 Python 把 pw 当局部变量 → 首次读取 `if not pw` 抛
            # UnboundLocalError，导致每部漫画的更新都失败（表现为"全部更新"没有效果）。
            nonlocal pw
            _update_status(f"正在查询「{name}」的最新远程章节...")
            try:
                api_obj = self.api
                # Step 1: 如果没有 path_word，先搜索
                if not pw:
                    result = api_obj.search(name, 0)
                    items = result.get("list", []) if isinstance(result, dict) else []
                    if not items:
                        self.root.after(0, lambda: messagebox.showinfo(
                            "未找到", f"未找到「{name}」的在线匹配"))
                        return
                    best = None
                    for item in items:
                        if item.get("name", "") == name or item.get("name", "") == name.replace(" ", ""):
                            best = item
                            break
                    if not best:
                        best = items[0]
                    pw = best.get("path_word", "")
                    c["path_word"] = pw
                    c["uuid"] = best.get("uuid", "")
                    c["matched"] = bool(pw)

                # Step 2: 拉取最新远程章节（与 _search_and_open_online 相同逻辑）
                remote_chapters = []
                ch_list = api_obj.chapters(pw)
                if isinstance(ch_list, dict):
                    groups = ch_list.get("groups", {})
                    if groups:
                        seen_total = ch_list.get("total")
                        for gp_name, gp_data in groups.items():
                            off = 0
                            while True:
                                try:
                                    ch_result = api_obj.chapters(pw, gp_name, off=off)
                                    if isinstance(ch_result, dict):
                                        chs = ch_result.get("list", [])
                                    else:
                                        chs = []
                                    if not chs:
                                        break
                                    for ch in chs:
                                        ch["_group_name"] = gp_name
                                    remote_chapters.extend(chs)
                                    off += len(chs)
                                    if seen_total is not None and len(remote_chapters) >= seen_total:
                                        break
                                    import time as _t; _t.sleep(0.3)
                                except Exception:
                                    break
                    else:
                        remote_chapters = ch_list.get("list", []) or []
                elif isinstance(ch_list, list):
                    remote_chapters = ch_list

                # Step 3: 更新 comic 的 remote_chapters（关键！后续匹配/显示都用这个）
                c["remote_chapters"] = remote_chapters

                # Step 4: 重新扫描本地文件（确保最新）
                comic_base_dir = os.path.join(self.download_dir, name)
                local_chapters_dict = dict(c.get("local_chapters", {}))
                try:
                    if os.path.isdir(comic_base_dir):
                        for entry in os.scandir(comic_base_dir):
                            if entry.is_dir() and entry.name not in local_chapters_dict:
                                imgs = _count_images(entry.path)
                                if imgs > 0:
                                    local_chapters_dict[entry.name] = imgs
                                    c.setdefault("local_chapters", {})[entry.name] = imgs
                except Exception:
                    pass

                # Step 5: 计算缺失和缺页
                # 构建本地名称池
                local_pool = {}
                for n in local_chapters_dict.keys():
                    local_pool[n] = local_pool.get(n, 0) + 1

                matched_remote = 0
                missing_names = []
                downloadable = []

                for rc in remote_chapters:
                    if not isinstance(rc, dict):
                        continue
                    rn = rc.get("name", "")
                    if not rn:
                        continue
                    grp = rc.get("_group_name", rc.get("_group", ""))
                    if local_pool.get(rn, 0) > 0:
                        local_pool[rn] -= 1
                        matched_remote += 1
                        continue
                    if grp:
                        suffixed = f"{rn}({grp})"
                        if local_pool.get(suffixed, 0) > 0:
                            local_pool[suffixed] -= 1
                            matched_remote += 1
                            continue
                    # 2.5. 【补丁25】Base-name 回退：远程"第6話(默認認)"可能对应本地"第6话"
                    _base_rn = rn.rsplit("(", 1)[0].strip()
                    if (_base_rn and _base_rn != rn
                            and local_pool.get(_base_rn, 0) > 0):
                        local_pool[_base_rn] -= 1
                        matched_remote += 1
                        # 同时记录到 incomplete（让下载时走 force 覆盖到已有文件夹）
                        # _local_compute_incomplete 后面会补充或这里先标记
                        continue
                    # 关键修复：本地完全没有此章节 → 真正的缺失（无论 grp 是否存在）
                    # 之前的 `if grp: downloadable.append(...)` 把缺失误归为可下载
                    has_original = rn in local_chapters_dict
                    has_suffixed = grp and (f"{rn}({grp})" in local_chapters_dict)
                    # 也检查 base name 是否在本地
                    if not has_original and _base_rn and _base_rn != rn:
                        has_original = _base_rn in local_chapters_dict
                    if has_suffixed:
                        downloadable.append(f"{rn}({grp})")
                    elif has_original:
                        downloadable.append(f"{rn}({grp})" if grp else rn)
                    else:
                        missing_names.append(rn)

                # 缺页检测
                incomplete_list = self._local_compute_incomplete(
                    c, local_chapters_dict, remote_chapters)

                # 写回 comic 对象
                c["_missing_names"] = missing_names
                c["_downloadable"] = downloadable
                c["_incomplete"] = incomplete_list
                c["local_n"] = matched_remote

                # Step 6: 刷新行显示
                _update_row()

                # Step 7: 有缺失就自动添加到下载队列
                total_missing = len(missing_names) + len(incomplete_list) + len(downloadable)
                if total_missing > 0:
                    # 延迟一点让 UI 先刷新
                    def _do_add():
                        self._local_download_missing(c, iid)
                        self._save_local_cache()
                    self.root.after(500, _do_add)
                    _update_status(f"「{name}」: 远程{len(remote_chapters)}章, 本地{matched_remote}章, "
                                  f"缺失{total_missing}章 — 已添加到下载队列")
                else:
                    self._save_local_cache()
                    _update_status(f"「{name}」: 已是最新 ({len(remote_chapters)}章)")

            except Exception as e:
                _update_status(f"查询「{name}」远程更新失败: {e}")
                # 确保即使失败也刷新行
                _update_row()

        # 【v159】必须在 def _worker 之后才启动线程。
        # 原来的写法在函数体前就 threading.Thread(target=_worker)，会触发
        # UnboundLocalError，导致"全部更新"遍历到第一个需联网刷新的漫画时
        # 整体崩溃、后续漫画全部不再处理。
        import threading as _threading
        _threading.Thread(target=_worker, daemon=True).start()

    def _local_refresh_comic_row(self, comic_name):
        """【补丁24→27】按漫画名刷新本地库存单行显示（用于 DetailWindow 回调同步后更新 UI）。
        找到对应 comic 对象 + 树中 iid → 调用 _local_update_tree_row 重建该行（含缺页/缺失重新计算）。"""
        for c in self.local_comics:
            if c.get("name") == comic_name:
                # 在树中查找该漫画行的当前 iid（避免 stale reference）
                tree = self.tree_local
                target_iid = None
                for iid in tree.get_children():
                    vals = tree.item(iid, "values")
                    if vals and len(vals) > 0 and vals[0] == comic_name:
                        target_iid = iid
                        break
                if target_iid:
                    self._local_update_tree_row(c, target_iid)
                break

    def _local_open_detail(self, c):
        """打开本地漫画详情/章节页（列表与网格视图共用）"""
        comic_name = c["name"]
        local_chapters = c.get("local_chapters", {})
        path_word = c.get("path_word", "")

        if not local_chapters:
            messagebox.showinfo("提示", f"「{comic_name}」没有已下载的章节")
            return

        # 匹配回调：在线搜索成功后同步信息到 local_comics 对应条目
        def on_match(matched):
            self._local_sync_matched(comic_name, matched)

        # 【补丁24→27】章节状态同步回调：DetailWindow 检测完每章状态后，
        # 把已下载/缺页/未下载信息 + remote_chapters 回写 local_comics + 刷新主界面行显示
        def on_status_sync(status_data):
            target_name = status_data.get("comic_name", "")
            ch_status = status_data.get("chapter_status", {})
            # 找到对应漫画条目
            for comic in self.local_comics:
                if comic.get("name") == target_name:
                    # 【关键修复】同步 remote_chapters（含 size 字段）到主界面数据源
                    # DetailWindow 从 API 拉取了完整远程章节列表，主界面可能没有或过时
                    dw_remote = status_data.get("remote_chapters")
                    if isinstance(dw_remote, list) and len(dw_remote) > 0:
                        comic["remote_chapters"] = dw_remote

                    # 用 DetailWindow 检测到的每章图片数更新 local_chapters
                    old_chapters = comic.get("local_chapters", {})
                    for ch_name, info in ch_status.items():
                        new_count = info.get("local_count", 0)
                        # 未下载章节(local_count=0)也写入，确保数据一致
                        if new_count != old_chapters.get(ch_name, 0):
                            old_chapters[ch_name] = new_count
                    comic["local_chapters"] = old_chapters

                    # 始终刷新 UI（不再依赖 updated 标志）
                    self.root.after(300, lambda cn=target_name: self._local_refresh_comic_row(cn))
                    break

        # 直接打开本地章节详情页（传入 remote_chapters 让章节列表用统一数据源检测缺页）
        LocalDetailWindow(self.root, self.download_dir, comic_name,
                          local_chapters, self.api, path_word, self.add_dl,
                          reader_mode=self.reader_mode.get(),
                          reader_zoom=self.reader_zoom.get(),
                          on_reader_change=self._on_reader_setting_changed,
                          on_match_callback=on_match,
                          remote_chapters=c.get("remote_chapters", []),
                          on_status_sync=on_status_sync)

    def _local_sync_matched(self, comic_name, matched):
        """将在线匹配结果同步到 local_comics 中对应条目，并刷新显示"""
        target_c = None
        target_iid = None
        for c in self.local_comics:
            if c["name"] == comic_name:
                target_c = c
                # 同步在线信息
                c["path_word"] = matched.get("path_word", "")
                c["uuid"] = matched.get("uuid", "")
                c["cover_url"] = matched.get("cover_url", "")
                c["matched"] = bool(c["path_word"])
                # 同步远程章节列表（如果提供了）
                if "remote_chapters" in matched:
                    c["remote_chapters"] = matched["remote_chapters"]
                # 清除封面缓存（下次加载会用新 cover_url）
                cache = getattr(self, '_cover_cache', {})
                if comic_name in cache:
                    del cache[comic_name]
                break
        # 找到对应 iid 并刷新该行
        if target_c:
            for iid in self.tree_local.get_children():
                vals = self.tree_local.item(iid, "values")
                if vals and vals[0] == comic_name:
                    target_iid = iid
                    break
            if target_iid:
                self._local_update_tree_row(target_c, target_iid)
        # 刷新树和网格视图
        self._local_apply_filter()
        # 同步完成：增量保存 JSON 缓存（"打开在线详情"也算扫描）
        self._save_local_cache()
        self._status(f"已匹配在线漫画: {matched.get('name', comic_name)}")

    # ===================== 网格封面墙 =====================
    def _local_switch_view(self):
        """在列表 / 网格视图之间切换"""
        mode = getattr(self, 'local_view_var', None)
        if not mode:
            return
        if mode.get() == "网格":
            self.local_list_frame.grid_remove()
            self.local_grid_frame.grid(row=0, column=0, sticky="nsew")
            self._local_rebuild_grid()
        else:
            self.local_grid_frame.grid_remove()
            self.local_list_frame.grid(row=0, column=0, sticky="nsew")

    def _local_grid_on_configure(self, event):
        """画布尺寸变化时重新排版卡片列数 + 更新滚动区域"""
        self.local_grid_canvas.configure(scrollregion=self.local_grid_canvas.bbox("all"))
        w = self.local_grid_canvas.winfo_width()
        if w != self._grid_last_width and getattr(self, '_grid_cards', None):
            self._grid_last_width = w
            self._local_grid_relayout()

    def _local_rebuild_grid(self):
        """根据当前筛选重建网格封面墙"""
        # 清空旧卡片
        for w in list(self.local_grid_inner.winfo_children()):
            w.destroy()
        self._grid_card_map = {}
        self._grid_cards = []
        self._grid_last_width = 0
        if not getattr(self, 'local_comics', None):
            self.local_grid_canvas.configure(scrollregion=(0, 0, 0, 0))
            return
        for c in self.local_comics:
            if self._local_comic_passes_filter(c):
                self._grid_cards.append(c)
        self._local_grid_relayout()

    def _local_grid_relayout(self):
        """按画布宽度计算列数，重新 grid 所有卡片"""
        inner = self.local_grid_inner
        for w in inner.winfo_children():
            w.grid_forget()
        cw = self.local_grid_canvas.winfo_width()
        CARD_W = 132
        GAP = 14
        PAD = 14
        if cw <= 1:
            cw = 800  # 尚未绘制时的占位宽度
        cols = max(1, int((cw - 2 * PAD + GAP) / (CARD_W + GAP)))
        for i, c in enumerate(self._grid_cards):
            row = i // cols
            col = i % cols
            card = self._grid_card_map.get(c["name"])
            if card is None:
                card = self._make_grid_card(c)
                self._grid_card_map[c["name"]] = card
            card.grid(row=row, column=col, padx=GAP // 2, pady=GAP // 2, sticky="nw")
        inner.update_idletasks()
        self.local_grid_canvas.configure(scrollregion=self.local_grid_canvas.bbox("all"))
        if cw > 1:
            self._grid_last_width = cw

    def _local_comic_passes_filter(self, c):
        """网格视图复用与列表相同的搜索/状态/分类筛选逻辑"""
        show = True
        search_text = getattr(self, 'local_search_var', None)
        if search_text and show:
            kw = search_text.get().strip().lower()
            if kw and kw not in c["name"].lower():
                show = False
        status_filter = getattr(self, 'local_status_var', None)
        if status_filter and show:
            sf = status_filter.get()
            if sf != "全部":
                st = c.get("comic_status", "")
                if not st:
                    try:
                        man = _load_dm_manifest(self.download_dir, c["name"])
                        st = man.get("comic_status", "")
                    except Exception:
                        pass
                if sf == "连载中" and st != "连载中":
                    show = False
                elif sf == "已完结" and st != "已完结":
                    show = False
        cat_filter = getattr(self, 'local_category_var', None)
        if cat_filter and show:
            cf = cat_filter.get()
            if cf != "全部":
                types = c.get("comic_types", [])
                if not types:
                    try:
                        man = _load_dm_manifest(self.download_dir, c["name"])
                        types = man.get("comic_types", [])
                    except Exception:
                        pass
                if cf not in types:
                    show = False
        return show

    def _make_grid_card(self, c):
        """创建单个漫画封面卡片（封面缩略图 + 标题 + 状态角标）"""
        comic_name = c["name"]
        card = ttk.Frame(self.local_grid_inner, width=132, height=200,
                         relief="raised", borderwidth=1)
        card.grid_propagate(False)

        cover = self._local_get_cover(comic_name, c)
        if cover is not None:
            lbl_img = tk.Label(card, image=cover, bg="#eeeeee")
            lbl_img.image = cover  # 保持引用，防止被 GC
        else:
            lbl_img = tk.Label(card, text="无封面", bg="#dddddd",
                               fg="#666", anchor="center")
        lbl_img.place(x=6, y=6, width=120, height=158)

        # 标题（最多两行）
        disp = comic_name if len(comic_name) <= 13 else comic_name[:12] + "…"
        lbl_title = tk.Label(card, text=disp, font=("", 9), anchor="nw",
                             wraplength=120, justify="left")
        lbl_title.place(x=6, y=166, width=120, height=28)

        # 状态角标（需更新 → 红点提示）
        need_update = bool(c.get("_missing_names") or c.get("_downloadable")
                           or c.get("_duplicate_display"))
        if c.get("comic_status") == "已完结":
            badge = "已完结"
            bcolor = "#2e7d32"
        elif need_update:
            badge = "可更新"
            bcolor = "#d32f2f"
        elif not c.get("matched"):
            badge = "未匹配"
            bcolor = "#999999"
        else:
            badge = "最新"
            bcolor = "#1565c0"
        lbl_badge = tk.Label(card, text=badge, font=("", 8), fg="white",
                             bg=bcolor, anchor="center")
        lbl_badge.place(x=6, y=6, width=42, height=16)

        card.config(cursor="hand2")
        card.bind("<Double-1>", lambda e, cc=c: self._local_open_detail(cc))
        card.bind("<Button-3>", lambda e, cc=c: self._local_grid_rightclick(e, cc))
        lbl_img.bind("<Double-1>", lambda e, cc=c: self._local_open_detail(cc))
        lbl_img.bind("<Button-3>", lambda e, cc=c: self._local_grid_rightclick(e, cc))
        lbl_title.bind("<Double-1>", lambda e, cc=c: self._local_open_detail(cc))
        lbl_title.bind("<Button-3>", lambda e, cc=c: self._local_grid_rightclick(e, cc))
        return card

    def _local_grid_rightclick(self, event, c):
        """网格卡片右键菜单"""
        menu = tk.Menu(self.root, tearoff=0)
        menu.add_command(label="打开在线详情", command=lambda ci=c: self._local_open_detail(ci))
        if c.get("matched"):
            menu.add_separator()
            menu.add_command(label="API 差异诊断", command=lambda ci=c: self._show_api_diff(ci))
        menu.tk_popup(event.x_root, event.y_root)

    def _get_cover_dir(self):
        """获取封面缓存目录（确保目录存在）"""
        cd = getattr(self, 'cover_dir', None)
        if cd:
            return cd
        # 默认: download_dir/_covers/
        cd = os.path.join(self.download_dir, "_covers")
        os.makedirs(cd, exist_ok=True)
        return cd

    def _local_get_cover(self, comic_name, comic=None):
        """取漫画封面缩略图。优先级：封面缓存(线上) → 本地首章首图 → 占位图。带缓存。
        comic: 可选，传入 comic dict 可获取 cover_url 用于自动下载提示"""
        import os
        cache = getattr(self, '_cover_cache', {})

        # ---- 优先级1：从封面缓存目录加载已下载的线上封面 ----
        cover_dir = self._get_cover_dir()
        # 安全文件名（去除路径字符）
        safe_name = "".join(c if c.isalnum() or c in ('_', '-') else '_' for c in comic_name)
        for ext in (".jpg", ".jpeg", ".png", ".webp"):
            cover_path = os.path.join(cover_dir, safe_name + ext)
            if os.path.isfile(cover_path):
                try:
                    f_mtime = os.path.getmtime(cover_path)
                    if comic_name in cache:
                        cached_mtime, photo = cache[comic_name]
                        if cached_mtime == f_mtime:
                            return photo
                    img = Image.open(cover_path).convert("RGB")
                    img.thumbnail((120, 158), Image.LANCZOS)
                    photo = ImageTk.PhotoImage(img)
                    cache[comic_name] = (f_mtime, photo)
                    return photo
                except Exception:
                    pass

        # ---- 优先级2：本地章节图片（首章首图）----
        comic_dir = os.path.join(self.download_dir, comic_name)
        try:
            mtime = os.path.getmtime(comic_dir)
        except OSError:
            mtime = 0
        if comic_name in cache:
            cached_mtime, photo = cache[comic_name]
            if cached_mtime == mtime:
                return photo

        IMG_EXTS = (".webp", ".jpg", ".jpeg", ".png")
        img_path = None
        if os.path.isdir(comic_dir):
            for root, _dirs, files in os.walk(comic_dir):
                for fn in sorted(files):
                    if fn.lower().endswith(IMG_EXTS):
                        img_path = os.path.join(root, fn)
                        break
                if img_path:
                    break

        try:
            if img_path:
                img = Image.open(img_path).convert("RGB")
                img.thumbnail((120, 158), Image.LANCZOS)
            else:
                img = self._local_make_placeholder(comic_name)
            photo = ImageTk.PhotoImage(img)
            cache[comic_name] = (mtime, photo)
            return photo
        except Exception:
            photo = ImageTk.PhotoImage(self._local_make_placeholder(comic_name))
            cache[comic_name] = (mtime, photo)
            return photo

    def _local_make_placeholder(self, comic_name):
        """生成无封面时的占位图（浅灰底 + 标题文字）"""
        img = Image.new("RGB", (120, 158), (225, 225, 230))
        try:
            from PIL import ImageDraw
            d = ImageDraw.Draw(img)
            txt = comic_name[:12]
            d.text((8, 70), txt, fill=(110, 110, 110))
        except Exception:
            pass
        return img

    def _local_download_covers(self):
        """为所有已匹配的漫画下载线上封面到封面缓存目录（后台线程）"""
        comics = getattr(self, 'local_comics', None)
        if not comics:
            messagebox.showinfo("提示", "请先扫描本地漫画")
            return

        # 筛选有 cover_url 的已匹配漫画
        to_download = []
        for c in comics:
            if not c.get("matched"):
                continue
            cover_url = c.get("cover_url", "")
            if not cover_url:
                continue
            # 检查是否已有缓存
            safe_name = "".join(ch if ch.isalnum() or ch in ('_', '-') else '_' for ch in c["name"])
            cover_dir = self._get_cover_dir()
            exists = any(
                os.path.isfile(os.path.join(cover_dir, safe_name + ext))
                for ext in (".jpg", ".jpeg", ".png", ".webp")
            )
            if not exists:
                to_download.append((c["name"], cover_url))

        total = len(to_download)
        if total == 0:
            # 检查是否全部已有或全部无 URL
            matched_with_url = sum(1 for c in comics if c.get("matched") and c.get("cover_url"))
            if matched_with_url == 0:
                messagebox.showinfo("提示", "没有可下载的封面（未匹配到线上漫画）")
            else:
                messagebox.showinfo("提示", "所有封面已下载完成")
            return

        self._status(f"开始下载 {total} 个封面...")
        self.lbl_local_count.config(text=f"下载封面中... 0/{total}")

        def worker():
            import time as _t
            cover_dir = self._get_cover_dir()
            os.makedirs(cover_dir, exist_ok=True)
            success = 0
            fail = 0
            for idx, (comic_name, url) in enumerate(to_download):
                try:
                    r = requests.get(url, headers=BASE_HEADERS, timeout=20)
                    r.raise_for_status()
                    ct = r.headers.get("content-type", "")
                    # 根据内容类型确定扩展名
                    if "png" in ct:
                        ext = ".png"
                    elif "webp" in ct:
                        ext = ".webp"
                    else:
                        ext = ".jpg"
                    safe_name = "".join(
                        ch if ch.isalnum() or ch in ('_', '-') else '_'
                        for ch in comic_name
                    )
                    out_path = os.path.join(cover_dir, safe_name + ext)
                    with open(out_path, "wb") as f:
                        f.write(r.content)
                    success += 1
                except Exception as e:
                    fail += 1

                self.root.after(0, lambda i=idx, t=total: (
                    self.lbl_local_count.config(text=f"下载封面中... {i+1}/{t}"),
                    self._status(f"下载封面: {i+1}/{t}")
                ))
                _t.sleep(0.15)  # 限速

            self.root.after(0, lambda s=success, f=fail, t=total: (
                self._status(f"封面下载完成: 成功 {s}, 失败 {f}/{t}"),
                self.lbl_local_count.config(text=f"封面下载完成: 成功{s} 失败{f}"),
                # 清除封面缓存强制重新加载
                setattr(self, '_cover_cache', {}),
                # 刷新网格视图
                self._local_apply_filter() if getattr(self, 'local_view_var', None) and self.local_view_var.get() == "网格" else None
            ))

        threading.Thread(target=worker, daemon=True).start()

    def _local_on_rightclick(self, event):
        """右键菜单：打开在线详情 / 更新缺失章节 / API 差异诊断"""
        tree = event.widget
        row = tree.identify_row(event.y)
        if not row:
            return
        tree.selection_set(row)
        idx = tree.index(row)
        if idx >= len(self.local_comics):
            return
        c = self.local_comics[idx]

        menu = tk.Menu(self.root, tearoff=0)

        # 始终显示「打开在线详情」（未匹配时自动搜索）
        menu.add_command(label="打开在线详情", command=lambda ci=c: self._local_open_detail(ci))

        # 检查是否有可操作的缺失项
        missing = c.get("_missing_names", [])
        incomplete = c.get("_incomplete", [])
        downloadable = c.get("_downloadable", [])
        has_actionable = bool(missing or incomplete or downloadable)

        # 检查是否有数量差异（可能需要重新查询网络）
        remote_n = len(c.get("remote_chapters", []))
        local_n = c.get("local_n", len(c.get("local_chapters", {})))
        has_diff = (isinstance(remote_n, int) and isinstance(local_n, int) and remote_n > local_n)

        if has_actionable or has_diff or c.get("matched"):
            menu.add_separator()
            if has_actionable:
                menu.add_command(label=f"📥 下载缺失章节 ({len(missing)+len(incomplete)+len(downloadable)} 项)",
                                  command=lambda ci=c, ri=row: self._local_download_missing(ci, ri))
            if has_diff and not has_actionable:
                menu.add_command(label="🔄 检查更新并下载",
                                  command=lambda ci=c, ri=row: self._local_refresh_and_download(ci, ri))
            if c.get("matched"):
                menu.add_command(label="API 差异诊断", command=lambda ci=c: self._show_api_diff(ci))
            if not c.get("matched"):
                menu.add_command(label="🔍 扫描匹配在线漫画",
                                  command=lambda ci=c, ri=row: self._local_scan_single(ci, ri))

        menu.tk_popup(event.x_root, event.y_root)

    def _show_api_diff(self, c):
        """显示已匹配漫画的本地 vs 远程 API 差异"""
        # 重新比对 remote vs local+manifest
        local = c.get("local_chapters", {})
        try:
            man = _load_dm_manifest(self.download_dir, c["name"])
        except:
            man = {}
        all_local = set(local.keys()) | set(man.keys())
        remote = c.get("remote_chapters", [])

        unmatched = []
        matched = 0
        local_count = {}
        for n in all_local:
            local_count[n] = local_count.get(n, 0) + 1
        for rc in remote:
            rn = rc.get("name", "?") if isinstance(rc, dict) else ""
            if local_count.get(rn, 0) > 0:
                local_count[rn] -= 1
                matched += 1
            else:
                unmatched.append((rn, rc.get("_group_name", "?") if isinstance(rc, dict) else "?"))

        # 显示弹窗
        msg = f"漫画：{c['name']}\n"
        msg += f"本地文件+清单：{len(all_local)} 项\n"
        msg += f"API远程条目：{len(remote)} 项\n"
        msg += f"已匹配：{matched} 项\n"
        msg += f"未匹配：{len(unmatched)} 项\n\n"

        if unmatched:
            msg += "=== 未匹配的远程条目 ===\n"
            from collections import Counter
            cnt = Counter(rn for rn, _ in unmatched)
            for rn, n in cnt.items():
                # 找分组
                grps = set()
                for rnn, g in unmatched:
                    if rnn == rn:
                        grps.add(g)
                msg += f"  [{', '.join(grps)}] {rn} (x{n})\n"
        else:
            msg += "所有远程条目均已匹配。\n"

        messagebox.showinfo("API 差异诊断", msg)

    def _open_detail_for(self, comic_dict):
        """打开在线详情窗口"""
        comic = {"name": comic_dict["name"], "path_word": comic_dict.get("path_word", ""),
                 "uuid": comic_dict.get("uuid", "")}
        # 同步预取完整元数据
        try:
            _sync_enrich_comic_meta(self.api, comic)
        except Exception:
            pass
        DetailWindow(self.root, self.api, comic, None, self.add_dl, self.download_dir,
                    reader_mode=self.reader_mode.get(), reader_zoom=self.reader_zoom.get(),
                    on_reader_change=self._on_reader_setting_changed)
    def _local_update_selected(self):
        sel = self.tree_local.selection()
        if not sel:
            messagebox.showinfo("提示", "请先选中一部漫画")
            return
        idx = self.tree_local.index(sel[0])
        comic = self.local_comics[idx]
        missing = comic.get("_missing_names", [])
        incomplete = comic.get("_incomplete", [])
        downloadable = comic.get("_downloadable", [])

        # 有已计算的缺失项 → 直接下载
        if missing or incomplete or downloadable:
            self._local_download_missing(comic, sel[0])
            return

        # 无缺失项但有数量差异 → 重新查询网络
        remote_n = len(comic.get("remote_chapters", []))
        local_n = comic.get("local_n", len(comic.get("local_chapters", {})))
        if isinstance(remote_n, int) and isinstance(local_n, int) and remote_n > local_n:
            self._local_refresh_and_download(comic, sel[0])
            return

        # 真正无差异
        if not comic["matched"]:
            messagebox.showinfo("提示", f"「{comic['name']}」未匹配到在线漫画，请先「扫描匹配」或「打开在线详情」")
        else:
            messagebox.showinfo("提示", f"「{comic['name']}」已是最新")

    def _local_update_all(self):
        """全部更新：遍历所有漫画，将缺失/缺页章节加入下载队列。
        使用实时计算的 _missing_names/_incomplete/_downloadable（非旧缓存）。"""
        total = 0
        needs_refresh = []  # 有数量差异但无具体缺失列表的漫画

        for c in self.local_comics:
            missing = c.get("_missing_names", [])
            incomplete = c.get("_incomplete", [])
            downloadable = c.get("_downloadable", [])

            if missing or incomplete or downloadable:
                # 有已计算的缺失项 → 直接添加
                for ch_name in missing:
                    ch_dict = None
                    for rc in c.get("remote_chapters", []):
                        if isinstance(rc, dict) and rc.get("name", "") == ch_name:
                            ch_dict = rc
                            break
                    if ch_dict:
                        self.add_dl(c["name"], c.get("path_word", ""), ch_dict)
                        total += 1
                for inc in incomplete:
                    inc_name = inc.get("name", "") if isinstance(inc, dict) else ""
                    ch_dict = None
                    for rc in c.get("remote_chapters", []):
                        if isinstance(rc, dict) and rc.get("name", "") == inc_name:
                            ch_dict = rc
                            break
                    if ch_dict:
                        _extra = {}
                        if isinstance(inc, dict) and inc.get("_local_folder"):
                            _extra["_local_folder"] = inc["_local_folder"]
                        self.add_dl(c["name"], c.get("path_word", ""), ch_dict, force=True, **_extra)
                        total += 1
                for dl_name in downloadable:
                    ch_dict = None
                    for rc in c.get("remote_chapters", []):
                        if isinstance(rc, dict) and rc.get("name", "") == dl_name:
                            ch_dict = rc
                            break
                    if ch_dict:
                        self.add_dl(c["name"], c.get("path_word", ""), ch_dict)
                        total += 1
            elif c.get("matched"):
                # 已匹配但无具体缺失 → 检查是否有数量差异
                # 【v159】快速加载的漫画 remote_chapters 为空，只有 remote_n_cached，
                # 旧逻辑 remote_n=0 会把它静默跳过 → "全部更新"只更新了一部。
                remote_n = len(c.get("remote_chapters", []))
                if not remote_n:
                    remote_n = c.get("remote_n_cached", 0)
                local_n = c.get("local_n", len(c.get("local_chapters", {})))
                if not isinstance(local_n, int):
                    local_n = len(c.get("local_chapters", {}))
                if isinstance(remote_n, int) and remote_n > local_n:
                    needs_refresh.append(c)
                elif not c.get("remote_chapters") and c.get("path_word"):
                    # 无远程缓存但有 path_word → 也需联网确认是否有更新
                    needs_refresh.append(c)

        # 对需要重新查询的漫画触发后台刷新+下载
        if needs_refresh:
            for c in needs_refresh:
                # 找到对应 iid
                iid = None
                for tid in self.tree_local.get_children():
                    vals = self.tree_local.item(tid, "values")
                    if vals and vals[0] == c["name"]:
                        iid = tid
                        break
                if iid:
                    self._local_refresh_and_download(c, iid)

        if total == 0 and not needs_refresh:
            messagebox.showinfo("提示", "所有漫画已是最新，无可更新的章节")
            return

        if total > 0:
            self.nb.select(self.dl_page_frame)
            self._status(f"已添加 {total} 个缺失/缺页章到下载队列"
                          + (f"，{len(needs_refresh)} 部正在查询网络..." if needs_refresh else ""))

    # ===== 【v162】重新下载（修复图片顺序）=====
    def _local_redownload_selected(self):
        """重新下载选中的漫画（按正确页序覆盖本地文件）"""
        sel = self.tree_local.selection()
        if not sel:
            messagebox.showinfo("提示", "请先在列表/网格中选中要重新下载的漫画")
            return
        comics = []
        for iid in sel:
            try:
                idx = self.tree_local.index(iid)
                if idx < len(self.local_comics):
                    comics.append(self.local_comics[idx])
            except Exception:
                continue
        if not comics:
            return
        self._local_redownload_start(comics)

    def _local_redownload_all(self):
        """重新下载全部本地漫画（按正确页序覆盖本地文件）"""
        if not self.local_comics:
            messagebox.showinfo("提示", "本地库存为空，请先扫描本地")
            return
        self._local_redownload_start(list(self.local_comics))

    def _local_redownload_start(self, comics):
        """确认后启动后台任务：遍历每部漫画的本地章节，按正确页序重新下载。

        新下载逻辑（v161 的 _order_chapter_contents + 文件名按重排位置）会保证
        图片顺序与网页端一致；force=True 覆盖旧文件，_local_folder 复用原文件夹。
        """
        # 统计本地章节数用于提示
        total_ch = 0
        for c in comics:
            d = os.path.join(self.download_dir, c.get("name", ""))
            if os.path.isdir(d):
                total_ch += sum(1 for e in os.scandir(d) if e.is_dir()
                                and not e.name.startswith("."))
        names = "、".join(c.get("name", "") for c in comics[:3])
        if len(comics) > 3:
            names += f" 等 {len(comics)} 部"
        if not messagebox.askyesno(
                "重新下载确认",
                f"将对 {len(comics)} 部漫画（约 {total_ch} 个章节）重新下载，\n"
                f"按网页端正确顺序覆盖本地图片。\n\n{names}\n\n"
                "• 已有图片会被同名覆盖（不会删除额外文件）\n"
                "• 过程较慢且受站点限流影响，可随时停止\n\n确定继续？"):
            return
        self.nb.select(self.dl_page_frame)
        self._status(f"准备重新下载 {len(comics)} 部漫画…")
        threading.Thread(target=self._local_redownload_worker,
                         args=(list(comics),), daemon=True).start()

    def _local_redownload_worker(self, comics):
        """后台：解析每部漫画的本地章节 → 加入下载队列（force 覆盖）"""
        import time as _t

        def ui(msg):
            try:
                self.root.after(0, lambda m=msg: self._status(m))
            except Exception:
                pass

        # 构建 本地章节名 -> 远程 chapter dict 的映射（复用扫描逻辑）
        def remote_map(pw):
            result = {}
            if not pw:
                return result
            try:
                r = self.api.chapters(pw)
                if not isinstance(r, dict):
                    return result
                groups = r.get("groups", {})
                if groups:
                    for gk, gv in groups.items():
                        gp = gv.get("path_word", gk) if isinstance(gv, dict) else gk
                        gn = gv.get("name", gk) if isinstance(gv, dict) else gk
                        rr = self.api.chapters(pw, gp)
                        if isinstance(rr, dict):
                            for ch in rr.get("list", []):
                                if isinstance(ch, dict) and ch.get("name"):
                                    ch = dict(ch)
                                    ch["_group_name"] = gn
                                    result[ch["name"]] = ch
                        _t.sleep(0.2)
                else:
                    for ch in r.get("list", []):
                        if isinstance(ch, dict) and ch.get("name"):
                            result[ch["name"]] = ch
            except Exception:
                pass
            return result

        added = 0
        skipped = 0
        for ci, c in enumerate(comics):
            name = c.get("name", "")
            pw = c.get("path_word", "")
            comic_dir = os.path.join(self.download_dir, name)
            if not os.path.isdir(comic_dir):
                continue
            ui(f"重新下载：解析 {name} ({ci+1}/{len(comics)}) …")

            # 无 path_word 先搜索
            if not pw:
                try:
                    sr = self.api.search(name)
                    items = sr.get("list", []) if isinstance(sr, dict) else []
                    if items:
                        pw = items[0].get("path_word", "")
                        c["path_word"] = pw
                except Exception:
                    pass

            rmap = remote_map(pw)
            local_dirs = [e.name for e in os.scandir(comic_dir)
                          if e.is_dir() and not e.name.startswith(".")
                          and e.name != "_covers"]

            for lname in local_dirs:
                local_folder = os.path.join(comic_dir, lname)
                if not any(f.lower().endswith((".webp", ".jpg", ".jpeg", ".png"))
                           for f in os.listdir(local_folder)):
                    continue
                ch_dict = rmap.get(lname)
                if not ch_dict:
                    # 分组后缀回退：本地 "第6话(默認認)" → 远程 "第6话"
                    base = lname.rsplit("(", 1)[0].strip()
                    ch_dict = rmap.get(base) or rmap.get(lname.replace("(", "（").replace(")", "）"))
                if not ch_dict:
                    skipped += 1
                    continue
                try:
                    # force=True 覆盖重下；_local_folder 复用原文件夹名
                    self.root.after(0, lambda n=name, p=pw, ch=ch_dict, lf=lname:
                                    self.add_dl(n, p, ch, force=True, _local_folder=lf))
                    added += 1
                except Exception:
                    skipped += 1
            _t.sleep(0.3)

        def finish():
            self._status(f"重新下载：已加入 {added} 个章节"
                         + (f"，{skipped} 个未匹配远程跳过" if skipped else "")
                         + "（下载队列中）")
        try:
            self.root.after(0, finish)
        except Exception:
            pass

    def add_dl(self, comic_name, path_word, chapter, force=False, **kwargs):
        ch_name = chapter.get("name", "?")
        status = "等待中"
        if force:
            status = "等待中·覆盖"
        iid = self.tree_dl.insert("", tk.END, values=(
            comic_name, ch_name, status, "0/0"))
        task = {
            "iid": iid, "comic_name": comic_name, "path_word": path_word,
            "chapter": chapter, "status": "等待中", "force": force,
            "_display_progress": "0/0"
        }
        task.update(kwargs)  # 透传额外参数（如 _local_folder 用于 base-name 回退）
        self.dl_queue.append(task)
        self._dl_refresh()
        # 添加到队列后，若未在下载则自动开始（延迟触发，避免批量添加时反复启动）
        if not self.dl_running and not self.dl_stop:
            if not getattr(self, "_dl_autostart_pending", False):
                self._dl_autostart_pending = True
                self.root.after(300, self._dl_autostart)

    def _dl_autostart(self):
        """延迟自动开始下载（批量添加时合并为一次启动）"""
        self._dl_autostart_pending = False
        if not self.dl_running and not self.dl_stop:
            self._dl_start()

    def _dl_refresh(self):
        n = len([q for q in self.dl_queue if q["status"] not in ("已完成", "无内容", "出错")])
        self.lbl_dl_count.config(text=f"队列: {n} 项")

    def _dl_start(self):
        if not self.dl_queue:
            return
        # 【补丁31】恢复所有 _paused 任务（不再排除"已完成"状态）。
        # 之前要求 status!="已完成" 会导致异常状态(status="已完成"+_paused=True)的
        # 任务永远无法被恢复——_dl_worker 的 pending 过滤会跳过"已完成"，而
        # _dl_start 又不清除 _paused，形成死锁。
        # 同时设置 _resumed=True 确保续传逻辑正确。
        reactivated = 0
        for q in self.dl_queue:
            if q.get("_paused", False):
                q["_paused"] = False
                q["_resumed"] = True  # 标记为续传
                # 只有非已完成状态才重置为等待中（已完成的需要 force 重新下载语义）
                if q.get("status") in ("已暂停", "已停止", "⏸ 已暂停", "⏹ 已停止",
                                        "暂停", "预加载完成", "预加载中...",
                                        "获取中...", "获取章节..."):
                    q["status"] = "等待中"
                    try:
                        self.tree_dl.set(q["iid"], "状态", "等待中")
                        self.tree_dl.set(q["iid"], "进度", "0/0")
                    except Exception:
                        pass
                reactivated += 1
        # 关键修复: 把"卡在预加载阶段"的任务全部重置为等待中
        # 防止 prefetch 设了"预加载完成"状态但实际从未被下载过的任务永久卡住
        stuck_recovered = 0
        for q in self.dl_queue:
            if q["status"] in ("预加载完成", "预加载中...", "获取中...", "获取章节...", "重试中"):
                q["status"] = "等待中"
                try:
                    self.tree_dl.set(q["iid"], "状态", "等待中")
                except Exception:
                    pass
                stuck_recovered += 1
        if reactivated:
            self._status(f"已重新激活 {reactivated} 个任务，开始下载...")
        elif stuck_recovered:
            self._status(f"已恢复 {stuck_recovered} 个预加载阶段卡住的任务")

        self.dl_running = True
        self.dl_stop = False
        # 重置速度统计
        self._dl_bytes = 0
        self._dl_t0 = time.time()
        self.lbl_dl_speed.config(text="")
        self._dl_speed_updater()  # 启动速度刷新
        self.btn_dl_start.config(state=tk.DISABLED)
        self.btn_dl_stop.config(state=tk.NORMAL)
        # 【v163】代际守卫：每次启动 worker 递增代际号并传入。
        # 停止后立刻继续会产生新旧两个 worker，旧 worker 异步退出时若执行 finish
        # 会把 dl_running/按钮状态重置，覆盖新 worker → 表面看就是任务卡住。
        self._dl_gen = getattr(self, "_dl_gen", 0) + 1
        threading.Thread(target=self._dl_worker, args=(self._dl_gen,), daemon=True).start()
        # 启动卡死看门狗：每 3 秒检查"预加载完成"状态是否持续 > 10 秒
        self._dl_stuck_watchdog()

    def _dl_stuck_watchdog(self):
        """看门狗：检测卡在"预加载完成"超过 10 秒的任务，自动重置为等待中"""
        if not self.dl_running:
            return
        import time as _t
        now = _t.time()
        for q in self.dl_queue:
            if q.get("status") in ("预加载完成", "预加载中..."):
                ts = q.get("_stuck_since", 0)
                if ts == 0:
                    q["_stuck_since"] = now
                elif now - ts > 10:
                    # 卡住超过 10 秒，重置状态
                    q["_stuck_since"] = 0
                    q["status"] = "等待中"
                    try:
                        self.tree_dl.set(q["iid"], "状态", "等待中(自动恢复)")
                    except Exception:
                        pass
                    self._status(f"已自动恢复卡住任务: {q.get('chapter', {}).get('name', '?')}")
            else:
                q["_stuck_since"] = 0
        # 继续轮询
        self.root.after(3000, self._dl_stuck_watchdog)

    def _dl_speed_updater(self):
        """每 0.5s 刷新一次下载速度显示"""
        if not self.dl_running:
            self.lbl_dl_speed.config(text="")
            return
        elapsed = time.time() - self._dl_t0
        if elapsed < 0.5:
            elapsed = 0.5  # 避免初期抖动
        bps = self._dl_bytes / elapsed if elapsed > 0 else 0
        if bps > 1024 * 1024:
            text = f"↓ {bps / (1024*1024):.1f} MB/s"
        elif bps > 1024:
            text = f"↓ {bps / 1024:.0f} KB/s"
        elif bps > 0:
            text = f"↓ {bps:.0f} B/s"
        else:
            text = ""
        self.lbl_dl_speed.config(text=text)
        if self.dl_running:
            self.root.after(500, self._dl_speed_updater)

    def _dl_sort_by(self, key):
        """按列对下载队列排序 — 同一列点击在升序/降序之间切换"""
        # 切换排序方向
        if self._dl_sort_state.get(key) == "asc":
            self._dl_sort_state[key] = "desc"
            reverse = True
        else:
            self._dl_sort_state[key] = "asc"
            reverse = False

        # 解析进度字符串 "X/Y" → (X, Y)
        def _progress_key(task):
            prog = task.get("_display_progress", "0/0")
            try:
                parts = prog.split("/")
                cur = int(parts[0]) if parts[0].isdigit() else 0
                tot = int(parts[1]) if len(parts) > 1 and parts[1].isdigit() else 0
                return (cur, tot)
            except Exception:
                return (0, 0)

        # 收集任务并排序
        tasks = list(self.dl_queue)
        if key == "comic":
            tasks.sort(key=lambda q: q.get("comic_name", ""), reverse=reverse)
        elif key == "chapter":
            tasks.sort(key=lambda q: q.get("chapter", {}).get("name", ""), reverse=reverse)
        elif key == "status":
            # 【补丁30】状态优先级: 已完成 > 出错 > 暂停 > 等待/下载中
            # 动态百分比状态（如 "下载中 30%"、"续传 45%"）通过 _status_order_key 回退到基础状态
            def _status_order_key(s):
                if s in ("已完成",): return 0
                if s in ("无内容",): return 1
                if s in ("出错",): return 2
                if s in ("已停止", "⏹ 已停止"): return 3
                if s in ("⏸ 已暂停", "已暂停", "暂停"): return 4
                if s in ("等待中", "等待中·覆盖"): return 5
                if s.startswith("下载中") or s.startswith("续传"): return 6
                if s in ("获取中...", "获取章节...", "预加载中..."): return 7
                if s in ("预加载完成",): return 8
                if s in ("重试中",): return 9
                return 99
            tasks.sort(key=lambda q: _status_order_key(q.get("status", "")), reverse=reverse)
        elif key == "progress":
            tasks.sort(key=lambda q: _progress_key(q), reverse=reverse)

        # 重排 Treeview
        for idx, q in enumerate(tasks):
            self.tree_dl.move(q["iid"], "", idx)

        # 更新表头箭头指示
        for col, k in [("漫画", "comic"), ("章节", "chapter"), ("状态", "status"), ("进度", "progress")]:
            if k == key:
                arrow = " ↓" if reverse else " ↑"
                self.tree_dl.heading(col, text=col.rstrip(" ↑↓") + arrow)
            else:
                # 重置其他列的箭头
                self.tree_dl.heading(col, text=col.rstrip(" ↑↓"))

    def _dl_stop(self):
        """立即停止所有任务并把所有进行中的状态改为已停止"""
        self.dl_stop = True
        self.btn_dl_stop.config(state=tk.DISABLED)
        # 立即标记所有未完成的任务为"已停止"，避免从上到下慢慢变化
        stopped = 0
        for q in self.dl_queue:
            if q.get("status") not in ("已完成", "无内容", "出错", "已停止"):
                q["_paused"] = True  # 防止下载继续
                q["status"] = "已停止"
                try:
                    self.tree_dl.set(q["iid"], "状态", "⏹ 已停止")
                except Exception:
                    pass
                stopped += 1
        self._status(f"已立即停止 {stopped} 个任务")
        # 【v163】关键修复：立即释放 dl_running，不能再依赖后台 worker 异步清理。
        # 之前停止后 dl_running 残留 True，导致「继续下载」的
        # `if not self.dl_running: self._dl_start()` 判定不成立，worker 永不重启，
        # 任务永久卡在「等待中」。同时增加代际计数，让旧 worker 退出时不覆盖新状态。
        self.dl_running = False
        self._dl_gen = getattr(self, "_dl_gen", 0) + 1
        self.root.after(100, lambda: self.btn_dl_start.config(state=tk.NORMAL))

    def _update_manifest(self, comic_name, ch_name, expected, actual, uuid=""):
        """Update download manifest for a single chapter.
        【v158】同时记录章节 uuid —— 目录改名/分组变化后，同名章节uuid不同，
        据此可判断本地文件属于旧目录，新章节应视为未下载。"""
        _man = _load_dm_manifest(self.download_dir, comic_name)
        chapters = _man.get("chapters", {}) if isinstance(_man, dict) else {}
        status = "complete" if actual >= expected else "incomplete"
        rec = chapters.get(ch_name) if isinstance(chapters.get(ch_name), dict) else {}
        rec["expected"] = expected
        rec["actual"] = actual
        rec["status"] = status
        if uuid:
            rec["uuid"] = uuid
        chapters[ch_name] = rec
        _save_dm_manifest(self.download_dir, comic_name, chapters,
                          _man.get("comic_status", ""),
                          _man.get("comic_types"))

    def _dl_clear(self):
        """仅清除状态为'已完成'的任务"""
        removed = 0
        for q in self.dl_queue[:]:
            if q["status"] == "已完成":
                self.tree_dl.delete(q["iid"])
                self.dl_queue.remove(q)
                removed += 1
        self._dl_refresh()
        if removed:
            self._status(f"已清除 {removed} 个已完成任务")

    # ---- Per-Task Download Controls (右键菜单) ----
    def _dl_right_click(self, event):
        """右键菜单: 支持单选/多选批量操作（暂停/继续/删除）"""
        iid = self.tree_dl.identify_row(event.y)
        if not iid:
            return
        # 如果点击的行未被选中，则选中它（Ctrl多选时保留其他选择）
        sel = self.tree_dl.selection()
        cur_sel = self.tree_dl.selection()
        if iid not in cur_sel:
            self.tree_dl.selection_set(iid)

        # 获取所有选中项对应的 task
        selected_iids = self.tree_dl.selection()
        selected_tasks = []
        for sid in selected_iids:
            for q in self.dl_queue:
                if q["iid"] == sid:
                    selected_tasks.append(q)
                    break
        if not selected_tasks:
            return

        self._dl_menu.delete(0, tk.END)
        n = len(selected_tasks)

        if n == 1:
            # 单项菜单
            # 【补丁30】用 startswith 前缀匹配替代精确字符串匹配，
            # 因为实际状态文本包含动态百分比，如 "下载中 30%"、"续传 45%"、"下载中 30% (2失败)"
            task = selected_tasks[0]
            status = task.get("status", "")
            # 优先以 _paused 标志为准（补丁29遗留逻辑）
            if task.get("_paused", False) or status in ("暂停", "已暂停", "⏸ 已暂停"):
                self._dl_menu.add_command(label="▶ 继续下载", command=lambda: self._dl_resume_task(task))
                self._dl_menu.add_command(label="🔄 重新下载", command=lambda: self._dl_retry_task(task))
            elif (status in ("等待中", "预加载中...", "获取中...", "获取章节...", "重试中")
                  or status.startswith("下载中") or status.startswith("续传")):
                # 覆盖: "下载中", "下载中...", "下载中 30%", "下载中 30% (2失败)", "续传 30%" 等
                self._dl_menu.add_command(label="⏸ 暂停", command=lambda: self._dl_pause_task(task))
                self._dl_menu.add_command(label="❌ 删除", command=lambda: self._dl_delete_task(task))
            elif status in ("出错", "无内容", "⚠ 无图片(已重试3次)"):
                self._dl_menu.add_command(label="🔄 重试", command=lambda: self._dl_retry_task(task))
                self._dl_menu.add_command(label="❌ 删除", command=lambda: self._dl_delete_task(task))
            else:
                # 已完成 / 已停止 / 其他未知状态
                self._dl_menu.add_command(label="🔄 重新下载", command=lambda: self._dl_retry_task(task))
                self._dl_menu.add_command(label="❌ 删除", command=lambda: self._dl_delete_task(task))
        else:
            # 多项批量菜单
            self._dl_menu.add_command(label=f"⏸ 暂停选中 ({n} 项)",
                                      command=lambda tasks=selected_tasks: self._dl_batch_pause(tasks))
            self._dl_menu.add_command(label=f"▶ 继续选中 ({n} 项)",
                                      command=lambda tasks=selected_tasks: self._dl_batch_resume(tasks))
            self._dl_menu.add_command(label=f"❌ 删除选中 ({n} 项)",
                                      command=lambda tasks=selected_tasks: self._dl_batch_delete(tasks))

        self._dl_menu.tk_popup(event.x_root, event.y_root)

    def _dl_pause_task(self, task):
        """暂停单个任务"""
        task["status"] = "已暂停"
        task["_paused"] = True
        self.tree_dl.set(task["iid"], "状态", "⏸ 已暂停")

    def _dl_resume_task(self, task):
        """恢复单个任务
        【补丁31】恢复后如果 dl_running=True（有其他任务在下载），
        任务会被 _dl_worker 的 new_tasks 检测自动拾取。
        如果 dl_running=False，自动调用 _dl_start 触发下载。"""
        task["status"] = "等待中"
        task["_paused"] = False
        # 【补丁28】标记续传：让 _download_chapter 复用已有文件夹 + 跳过已下载图片
        task["_resumed"] = True
        # 清除可能的完成/错误状态标记，确保 _dl_worker 能拾取
        task.pop("_empty_retry", None)
        self.tree_dl.set(task["iid"], "状态", "等待中")
        self.tree_dl.set(task["iid"], "进度", "0/0")
        # 【v163】自动启动下载：没有在运行、或处于停止态（dl_stop 残留）都要重启。
        # 之前只看 dl_running，停止后残留 True 会让 worker 永不重启→卡在等待中。
        if not self.dl_running or self.dl_stop:
            self._status("任务已恢复，自动开始下载...")
            self._dl_start()
        else:
            self._status("任务已恢复，加入当前下载队列...")

    def _dl_retry_task(self, task):
        """重试单个任务"""
        task["status"] = "等待中"
        task["_paused"] = False
        task["_retry_count"] = task.get("_retry_count", 0) + 1
        self.tree_dl.set(task["iid"], "状态", "等待中(重试)")
        self.tree_dl.set(task["iid"], "进度", "0/0")
        # 【v163】停止态下重试也要自动重启 worker，否则卡在等待中
        if not self.dl_running or self.dl_stop:
            self._status("任务已加入重试，自动开始下载...")
            self._dl_start()
        else:
            self._status("任务已加入重试，点击「开始下载」继续")

    def _dl_delete_task(self, task):
        """删除单个任务"""
        self.tree_dl.delete(task["iid"])
        self.dl_queue.remove(task)
        self._dl_refresh()

    # ---- 批量操作（多选右键菜单）----
    def _dl_batch_pause(self, tasks):
        """批量暂停选中的任务"""
        count = 0
        for t in tasks:
            s = t.get("status", "")
            if s not in ("已完成", "已暂停", "暂停", "出错", "无内容"):
                t["status"] = "已暂停"
                t["_paused"] = True
                self.tree_dl.set(t["iid"], "状态", "⏸ 已暂停")
                count += 1
        self._status(f"已暂停 {count}/{len(tasks)} 项任务")

    def _dl_batch_resume(self, tasks):
        """批量继续选中的已暂停任务"""
        count = 0
        for t in tasks:
            if t.get("status") in ("暂停", "已暂停") or t.get("_paused", False):
                t["status"] = "等待中"
                t["_paused"] = False
                # 【补丁28】标记续传
                t["_resumed"] = True
                t.pop("_empty_retry", None)
                self.tree_dl.set(t["iid"], "状态", "等待中")
                self.tree_dl.set(t["iid"], "进度", "0/0")
                count += 1
        self._status(f"已恢复 {count}/{len(tasks)} 项任务")
        # 【v163】自动启动下载：没有在运行、或停止态残留都要重启 worker
        if count > 0:
            if not self.dl_running or self.dl_stop:
                self._status(f"{count} 项任务已恢复，自动开始下载...")
                self._dl_start()
            else:
                self._status(f"{count} 项任务已加入当前下载队列")

    def _dl_batch_delete(self, tasks):
        """批量删除选中的任务（需确认）"""
        n = len(tasks)
        # 过滤出可删除的（排除正在下载的）
        downloadable = [t for t in tasks if t.get("status") not in ("下载中", "下载中...")]
        running = n - len(downloadable)
        if running > 0:
            if not messagebox.askyesno("确认删除",
                    f"选中 {n} 项中有 {running} 项正在下载。\n"
                    f"只能删除未在下载的 {len(downloadable)} 项，是否继续？"):
                return
        elif not messagebox.askyesno("确认删除", f"确定要删除选中的 {n} 项下载任务吗？"):
            return

        for t in downloadable:
            try:
                self.tree_dl.delete(t["iid"])
                self.dl_queue.remove(t)
            except ValueError:
                pass
        self._dl_refresh()
        self._status(f"已删除 {len(downloadable)} 项任务")

    def _dl_worker(self, gen=None):
        # 【v163】代际守卫：旧代际 worker（停止后又被新的 _dl_start 取代）必须
        # 尽快退出，且绝不能执行 finish 覆盖新 worker 的状态。
        def _is_stale():
            return gen is not None and gen != getattr(self, "_dl_gen", gen)

        if _is_stale():
            return
        delay_sec = self.dl_delay_ms.get() / 1000.0
        max_retries = self.dl_retries.get()
        max_workers = self.dl_concurrent.get()
        img_workers = self.dl_img_workers.get()
        prefetch_n = self.dl_prefetch_count.get()  # 预加载数量（0=不预加载）

        # 跳过已暂停和已完成的任务
        pending = [t for t in self.dl_queue if t["status"] not in ("已完成", "已暂停")]

        if max_workers <= 1:
            # 顺序下载：流水线式预加载 — 下载当前章 N 时，后台预加载 N+1
            active = [t for t in pending if not t.get("_paused", False)]
            if not active:
                if _is_stale():
                    return
                self.root.after(0, lambda: self._status("所有任务已完成或已暂停"))
                self.dl_running = False
                self.root.after(0, lambda: (
                    self.btn_dl_start.config(state=tk.NORMAL),
                    self.btn_dl_stop.config(state=tk.DISABLED)))
                return

            # 流水线预加载: 进入循环前先预加载前 N 章，进入循环后每次开始下载第 i 章前
            # 预加载第 i+N 章。这样下载 N 时 N+1 已经在预加载，下载 N+1 时 N+2 已经在预加载。
            prefetched_keys = set()  # 跟踪哪些已经预加载，避免重复请求

            def _launch_prefetch(task):
                pw = task.get("path_word", "")
                uuid = task["chapter"].get("uuid", "")
                key = f"{pw}:{uuid}"
                if key in prefetched_keys:
                    return
                prefetched_keys.add(key)
                threading.Thread(target=self._prefetch_content, args=(task,),
                                 daemon=True).start()

            # 进入循环前：预加载前 N 章（如果 prefetch_n>=1 至少预加载第 0 和第 1）
            init_n = min(prefetch_n, len(active))
            for j in range(init_n):
                _launch_prefetch(active[j])

            for i, task in enumerate(active):
                if self.dl_stop or _is_stale():
                    break
                if task.get("_paused", False):
                    continue
                # 在开始下载当前章前，确保当前章已预加载完成
                self._wait_prefetch(task)
                # 下载当前章（在后台下载时，下一章将继续预加载）
                self._download_chapter(task, delay_sec, max_retries, img_workers)
                # 当前章完成后，立即预加载后续 N 章（滑动窗口）
                for j in range(1, prefetch_n + 1):
                    if i + j < len(active):
                        _launch_prefetch(active[i + j])
                self.root.after(0, self._dl_refresh)
                # 每完成一章，增量更新一次本地库存
                if task.get("status") == "已完成":
                    self.root.after(0, lambda: threading.Thread(
                        target=self._quick_local_refresh, daemon=True).start())
        else:
            # 并发下载：维护滑动窗口预加载 — 同时最多 N+max_workers 个任务处于"预加载或下载"状态
            active = [t for t in pending if not t.get("_paused", False)]
            if not active:
                if _is_stale():
                    return
                self.root.after(0, lambda: self._status("所有任务已完成或已暂停"))
                self.dl_running = False
                self.root.after(0, lambda: (
                    self.btn_dl_start.config(state=tk.NORMAL),
                    self.btn_dl_stop.config(state=tk.DISABLED)))
                return

            # 跟踪已发起预加载的 chapter key，避免重复请求
            prefetched_keys = set()
            all_tasks = list(active)  # 保存任务列表用于滑动窗口

            def _launch_prefetch(task):
                pw = task.get("path_word", "")
                uuid = task["chapter"].get("uuid", "")
                key = f"{pw}:{uuid}"
                if key in prefetched_keys:
                    return False
                prefetched_keys.add(key)
                threading.Thread(target=self._prefetch_content, args=(task,),
                                 daemon=True).start()
                return True

            # 维护一个队列索引：下一个需要预加载的位置
            next_prefetch_idx = 0

            def _refill_prefetch():
                """补充预加载窗口，保持同时有 max_workers+prefetch_n 个预加载任务在飞"""
                nonlocal next_prefetch_idx
                target = max(prefetch_n, max_workers) + max_workers
                while next_prefetch_idx < len(all_tasks):
                    # 检查窗口中已有多少未完成（下载中或预加载中）的任务
                    in_flight = sum(1 for t in all_tasks
                                    if t.get("status") not in ("已完成", "无内容", "出错")
                                    and not t.get("_paused", False))
                    # 已预加载未下载 = prefetched_keys 中但 task 还在等待
                    # 简单估算：prefetched_keys 大小
                    if len(prefetched_keys) >= target:
                        break
                    if in_flight + len(prefetched_keys) >= target + max_workers:
                        break
                    _launch_prefetch(all_tasks[next_prefetch_idx])
                    next_prefetch_idx += 1

            # 进入前先预加载前 N+max_workers 个
            _refill_prefetch()

            with ThreadPoolExecutor(max_workers=max_workers) as executor:
                futures = {
                    executor.submit(self._download_chapter, t, delay_sec, max_retries, img_workers): t
                    for t in active
                }
                for f in as_completed(futures):
                    self.root.after(0, self._dl_refresh)
                    # 每完成一章，立即补充预加载窗口
                    _refill_prefetch()
                    # 并发模式下节流更新本地库存（每 3 秒最多一次）
                    self.root.after(0, self._maybe_refresh_local)
                    # 关键: 检测下载期间新加入的任务（如用户点击"下载缺失"/"继续下载"）
                    # 【补丁31】增强：即使任务 id 已在 submitted_ids 中（之前已提交过但被暂停/停止），
                    # 如果当前状态是活跃的(等待中等)且有 _resumed 标志，说明用户刚点了"继续下载"，
                    # 需要重新提交执行续传。
                    submitted_ids = {id(t) for t in futures.values()}
                    new_tasks = []
                    for t in self.dl_queue:
                        tid = id(t)
                        is_new = tid not in submitted_ids
                        is_resumed = t.get("_resumed", False) and t["status"] == "等待中"
                        if (is_new or is_resumed) \
                                and t["status"] not in ("已完成", "已暂停", "无内容", "出错", "⚠ 无图片(已重试3次)") \
                                and not t.get("_paused", False):
                            new_tasks.append(t)
                            # 清除 _resumed 防止重复提交
                            if is_resumed:
                                t["_resumed_submitted"] = True
                    for nt in new_tasks:
                        try:
                            new_f = executor.submit(self._download_chapter, nt, delay_sec, max_retries, img_workers)
                            futures[new_f] = nt
                            all_tasks.append(nt)
                        except RuntimeError:
                            break  # executor 已关闭
                    # 检测到全局停止或所有任务都暂停，提前退出
                    if self.dl_stop or _is_stale() or all(q.get("_paused", False) for q in self.dl_queue
                                           if q["status"] not in ("已完成", "无内容", "出错", "⚠ 无图片(已重试3次)")):
                        break

        # 【v163】旧代际 worker 绝不能执行 finish（否则覆盖新 worker 的状态）
        if _is_stale():
            return

        # finish — 区分正常完成 vs 被停止
        self.dl_running = False
        # 清理预加载缓存
        with self._dl_prefetch_lock:
            self._dl_prefetch.clear()
        if self.dl_stop:
            remaining = len([q for q in self.dl_queue if q["status"] not in ("已完成",)])
            self.root.after(0, lambda r=remaining: (
                self.btn_dl_start.config(state=tk.NORMAL),
                self.btn_dl_stop.config(state=tk.DISABLED),
                self._status(f"已停止，剩余 {r} 项未完成")))
        else:
            self.root.after(0, lambda: (
                self.btn_dl_start.config(state=tk.NORMAL),
                self.btn_dl_stop.config(state=tk.DISABLED),
                self.dl_progress.config(value=100),
                self._status("全部下载完成 — 正在刷新本地库存..."),
                # 延迟 2 秒后自动刷新本地库存
                self.root.after(2000, self._auto_refresh_local)))
            # 弹窗提示（延迟，让预加载线程有机会完成）
            # _show_done_popup 内部会验证所有任务是否真的全部完成
            self.root.after(1500, self._show_done_popup)

    def _show_done_popup(self):
        """全部下载完成弹窗（可设置关闭；始终置顶）
        必须先验证所有任务确实已完成，防止预加载阶段的误触发"""
        # 配置开关
        try:
            if not self.show_done_popup.get():
                return
        except Exception:
            pass
        # 安全检查: 确认真所有任务已全部完成
        for q in self.dl_queue:
            if q["status"] not in ("已完成", "无内容", "出错", "⚠ 无图片(已重试3次)"):
                # 还有任务在进行中/等待中/预加载中 — 不弹窗
                return

        self._var_hide_done_popup = tk.BooleanVar(value=False)
        dlg = tk.Toplevel(self.root)
        dlg.title("下载完成")
        dlg.geometry("320x170")
        dlg.resizable(False, False)
        dlg.transient(self.root)
        dlg.grab_set()
        # 始终置顶
        try:
            dlg.attributes('-topmost', True)
            dlg.focus_force()
            dlg.lift()
        except Exception:
            pass
        # 居中
        dlg.update_idletasks()
        x = self.root.winfo_rootx() + (self.root.winfo_width() - 320) // 2
        y = self.root.winfo_rooty() + (self.root.winfo_height() - 170) // 2
        dlg.geometry(f"+{x}+{y}")

        f = ttk.Frame(dlg, padding=16)
        f.pack(fill=tk.BOTH, expand=True)
        ttk.Label(f, text="✅ 全部下载完成！",
                  font=("Microsoft YaHei UI", 14, "bold")).pack(pady=(8, 8))
        ttk.Label(f, text="所有章节已下载完毕，可在本地库存浏览阅读。",
                  foreground="#555").pack()

        def _ok():
            # 如果本次勾选了"不再提示"，关闭全局开关
            if self._var_hide_done_popup.get():
                self.show_done_popup.set(False)
                self._save_config()
            dlg.destroy()
        ttk.Button(f, text="确定", command=_ok, width=10).pack(pady=(12, 0))
        ttk.Checkbutton(f, text="以后不再显示",
                        variable=self._var_hide_done_popup).pack(pady=(0, 0))
        dlg.bind("<Return>", lambda e: _ok())
        dlg.bind("<Escape>", lambda e: _ok())
        # 10秒自动关闭
        dlg.after(10000, dlg.destroy)

    def _auto_refresh_local(self):
        """下载完成后自动增量更新本地库存（轻量级，不重新搜索API）。
        传入 save_on_done=True：刷新完成后将最新状态写入本地库存 JSON 缓存。"""
        threading.Thread(target=lambda: self._quick_local_refresh(save_on_done=True), daemon=True).start()

    def _maybe_refresh_local(self):
        """节流调用 — 每 3 秒最多刷新一次本地库存（并发下载防抖）"""
        t = time.time()
        if not hasattr(self, '_last_local_refresh'):
            self._last_local_refresh = 0
        if t - self._last_local_refresh >= 3:
            self._last_local_refresh = t
            threading.Thread(target=self._quick_local_refresh, daemon=True).start()

    def _quick_local_refresh(self, save_on_done=False):
        """快速增量刷新：扫描本地文件，添加新漫画/更新已有漫画的章节数和缺失信息
        save_on_done=True 时（仅下载完全完成后调用）刷新完写入本地库存 JSON 缓存；
        下载过程中调用的刷新不写 JSON，避免写入不完整的下载数据。"""
        import os
        IMG_EXTS = (".webp", ".jpg", ".jpeg", ".png")
        local_data = {}
        try:
            for entry in os.scandir(self.download_dir):
                if not entry.is_dir():
                    continue
                chapters = {}
                for ch_entry in os.scandir(entry.path):
                    if not ch_entry.is_dir():
                        continue
                    img_count = sum(1 for f in os.scandir(ch_entry.path)
                                    if f.is_file() and f.name.lower().endswith(IMG_EXTS))
                    if img_count > 0:
                        chapters[ch_entry.name] = img_count
                if chapters:
                    local_data[entry.name] = chapters
        except Exception:
            return

        if not local_data:
            return

        # 已有的漫画名集合
        existing_names = {c["name"]: c for c in self.local_comics}
        updated = 0
        added = 0
        missing_updated = 0

        for name, chapters in local_data.items():
            if name in existing_names:
                # 更新已有漫画的章节数据
                comic = existing_names[name]
                old_count = len(comic.get("local_chapters", {}))
                # 合并 manifest 记录（仅限文件夹仍存在的，防止删除后残留导致误判）
                # 同时清理manifest中已删除文件夹的残留记录
                try:
                    _man = _load_dm_manifest(self.download_dir, name)
                    chapters_man = _man.get("chapters", {}) if isinstance(_man, dict) else {}
                    comic_base = os.path.join(self.download_dir, name)
                    clean_man = {}
                    for ch_name, rec in chapters_man.items():
                        if rec.get("actual", 0) > 0:
                            if os.path.isdir(os.path.join(comic_base, ch_name)):
                                clean_man[ch_name] = rec
                                if ch_name not in chapters:
                                    chapters[ch_name] = rec.get("actual", 0)
                    # 有被清理的条目时同步更新文件（保留所有元数据信息）
                    if len(clean_man) < len(chapters_man):
                        _save_dm_manifest(self.download_dir, name, clean_man,
                                          _man.get("comic_status", ""),
                                          _man.get("comic_types"),
                                          _man.get("comic_alias", ""),
                                          _man.get("comic_author", ""),
                                          _man.get("comic_popular", ""),
                                          _man.get("comic_updated", ""))
                except Exception:
                    pass
                comic["local_chapters"] = chapters
                if len(chapters) != old_count:
                    updated += 1
                    # 重新计算缺失/不完整章节（仅对已匹配在线的漫画）
                if comic.get("matched") and comic.get("remote_chapters"):
                    # 用计数器跟踪本地章节名（处理重名）
                    local_name_count = {}
                    for n in chapters.keys():
                        local_name_count[n] = local_name_count.get(n, 0) + 1
                    # 加载 manifest 作为权威
                    existing_manifest = _load_dm_manifest(self.download_dir, name)
                    new_missing = []
                    new_incomplete = []
                    new_duplicate = []  # 跨分组重名条目
                    for ch in comic["remote_chapters"]:
                        ch_name = ch.get("name", "")
                        remote_size = ch.get("size", 0)
                        # 1. manifest 标记完整 → 已下载
                        if ch_name in existing_manifest:
                            rec = existing_manifest[ch_name]
                            exp = rec.get("expected", 0)
                            act = rec.get("actual", 0)
                            if (isinstance(exp, int) and exp > 0
                                and isinstance(act, int) and act >= exp):
                                if local_name_count.get(ch_name, 0) > 0:
                                    local_name_count[ch_name] -= 1
                                    continue
                                else:
                                    # 计数耗尽 — 区分跨分组重复(可下载) vs 真删除(缺失)
                                    if ch_name in chapters:
                                        # 跨分组同名 → 可下载（需要带后缀文件夹）
                                        new_missing.append(ch)
                                        continue
                                    else:
                                        new_missing.append(ch)
                                        continue
                            if (isinstance(act, int) and act > 0
                                and local_name_count.get(ch_name, 0) > 0):
                                # 【关键修复】验证当前文件夹实际图片数（重启后续下载可能已补全）
                                # manifest 可能记录了旧的 partial 下载数据（如 actual=20），
                                # 但文件夹现在已有全部图片（61张）。必须以文件夹为准。
                                current_local = chapters.get(ch_name, 0)
                                if isinstance(exp, int) and exp > 0 and current_local >= exp:
                                    # 文件夹已完整 → 更新 manifest 为 complete，视为已下载
                                    existing_manifest[ch_name] = {
                                        "expected": exp, "actual": current_local,
                                        "status": "complete"
                                    }
                                    try:
                                        _save_dm_manifest(
                                            self.download_dir, name, existing_manifest,
                                            existing_manifest.get("comic_status", ""),
                                            existing_manifest.get("comic_types"))
                                    except Exception:
                                        pass
                                    local_name_count[ch_name] -= 1
                                    continue
                                # 仍未完整：用当前文件夹实际数（非旧 manifest 数）
                                local_name_count[ch_name] -= 1
                                new_incomplete.append({
                                    "chapter": ch,
                                    "local": current_local,
                                    "remote": exp if isinstance(exp, int) and exp > 0 else remote_size,
                                })
                                continue
                        # 2. 用本地文件夹验证
                        if local_name_count.get(ch_name, 0) > 0:
                            local_name_count[ch_name] -= 1
                            local_count = chapters.get(ch_name, 0)
                            if (isinstance(remote_size, int) and remote_size > 0
                                and local_count < remote_size):
                                new_incomplete.append({
                                    "chapter": ch,
                                    "local": local_count,
                                    "remote": remote_size,
                                })
                            continue
                        # 2.5. 【补丁25】Base-name 回退：远程"第6話(默認認)"可能对应本地"第6话"
                        # 精确名不命中时，去掉 (group) 后缀再试一次
                        _bn = ch_name.rsplit("(", 1)[0].strip()
                        if (_bn and _bn != ch_name
                                and local_name_count.get(_bn, 0) > 0):
                            local_name_count[_bn] -= 1
                            _local_cnt = chapters.get(_bn, 0)
                            if (isinstance(remote_size, int) and remote_size > 0
                                    and _local_cnt < remote_size):
                                new_incomplete.append({
                                    "chapter": ch,
                                    "local": _local_cnt,
                                    "remote": remote_size,
                                    "_local_folder": _bn,
                                })
                            # 即使页数已够也消耗计数（避免后续重复归入 missing）
                            continue
                        # 3. 完全缺失
                        new_missing.append(ch)
                    old_missing = len(comic.get("missing_chapters", []))
                    old_incomplete = len(comic.get("incomplete_chapters", []))
                    comic["missing_chapters"] = new_missing
                    comic["incomplete_chapters"] = new_incomplete
                    comic["duplicate_chapters"] = new_duplicate
                    if len(new_missing) != old_missing or len(new_incomplete) != old_incomplete:
                        missing_updated += 1
            else:
                # 添加新漫画到库存（不查 API，留空等用户手动触发扫描匹配）
                self.local_comics.append({
                    "name": name,
                    "path_word": "",
                    "uuid": "",
                    "local_chapters": chapters,
                    "remote_chapters": [],
                    "missing_chapters": [],
                    "incomplete_chapters": [],
                    "matched": False,
                })
                added += 1

        # 检测已删除的漫画文件夹（从本地库存中移除）
        removed = 0
        disk_names = set(local_data.keys())
        surviving = []
        for c in self.local_comics:
            if c["name"] not in disk_names:
                # 文件夹已从磁盘删除，移除此条目
                removed += 1
                # 清除封面缓存
                cache = getattr(self, '_cover_cache', {})
                if c["name"] in cache:
                    del cache[c["name"]]
            else:
                surviving.append(c)
        if removed:
            self.local_comics = surviving

        if updated or added or missing_updated or removed:
            def _apply_refresh(u=updated, a=added, m=missing_updated, r=removed):
                parts = []
                if a: parts.append(f"+{a}部新增")
                if u: parts.append(f"~{u}部更新")
                if m: parts.append(f"{m}部缺失更新")
                if r: parts.append(f"-{r}部已删除")
                msg = "本地库存已刷新（" + ", ".join(parts) + ")" if parts else "本地库存已刷新"
                self._status(msg)
                self._local_rebuild_tree()
            self.root.after(0, _apply_refresh)
        else:
            self.root.after(0, lambda: self._status("全部下载完成"))

        # 仅当下载完全完成后（save_on_done=True）才持久化本地库存 JSON，
        # 避免下载中途写入不完整的章节数据
        if save_on_done:
            try:
                self._save_local_cache()
            except Exception:
                pass

        # 通知所有打开的章节列表窗口（DetailWindow）实时刷新缺页/已下载状态。
        # 下载过程中（节流调用）也会走到这里 → 实现真正的"实时更新"；
        # 全部下载完成后同样刷新一次，确保缺页标记被清除。
        try:
            self.root.after(0, refresh_open_detail_windows)
        except Exception:
            pass

    def _prefetch_content(self, task):
        """后台预加载章节图片列表，存入缓存供 _download_chapter 使用"""
        pw = task.get("path_word", "")
        uuid = task["chapter"].get("uuid", "")
        key = f"{pw}:{uuid}"
        # 暂停检查: 已被暂停的任务直接跳过
        if task.get("_paused", False):
            return
        # 已有缓存则不重复请求
        with self._dl_prefetch_lock:
            if key in self._dl_prefetch:
                return
        try:
            # 预加载时更新任务状态提示
            self.root.after(0, lambda t=task:
                (self.tree_dl.set(t["iid"], "状态", "预加载中..."),
                 self.tree_dl.set(t["iid"], "进度", "获取API...")))
            content = self.api.chapter_content(pw, uuid)
            # 完成后再次检查暂停
            if task.get("_paused", False):
                # 已暂停，结果仍缓存但标记 paused
                with self._dl_prefetch_lock:
                    self._dl_prefetch[key] = {"content": content, "paused": True}
                return
            with self._dl_prefetch_lock:
                self._dl_prefetch[key] = {"content": content}
            # 预加载完成提示
            img_count = len(content.get("contents", [])) if isinstance(content, dict) else 0
            # === 【v158】预加载"本地已完整"检查 —— 必须校验目录身份 ===
            # 旧逻辑只按 章节名 + 图片数 判断，目录改名/分组变化后：
            #   新章节(新 uuid) 与本地旧文件夹同名，图片数又 >= 远程数 → 被误判"已完成"跳过下载。
            # 修复：① force(覆盖下载) 一律不跳过；② 比对本地记录的 uuid，
            #       uuid 不一致说明是目录变化后的新章节，不能复用旧文件夹。
            comic_name = task.get("comic_name", "")
            ch_name = task.get("chapter", {}).get("name", "?")
            ch_uuid = task.get("chapter", {}).get("uuid", "")
            _force_skip = bool(task.get("force", False))
            if img_count > 0 and comic_name and ch_name != "?" and not _force_skip:
                folder = os.path.join(self.download_dir, comic_name, ch_name)
                local_imgs = 0
                if os.path.isdir(folder):
                    try:
                        local_imgs = sum(1 for f in os.listdir(folder)
                                          if f.lower().endswith(('.webp', '.jpg', '.jpeg', '.png')))
                    except Exception:
                        pass
                # 目录身份校验：manifest 里同名章节的 uuid 与当前远程 uuid 不同 → 视为新章节
                _uuid_changed = False
                try:
                    _man = _load_dm_manifest(self.download_dir, comic_name)
                    _recs = _man.get("chapters", {}) if isinstance(_man, dict) else {}
                    _rec = _recs.get(ch_name) if isinstance(_recs, dict) else None
                    if isinstance(_rec, dict):
                        _rec_uuid = _rec.get("uuid", "")
                        if ch_uuid and _rec_uuid and _rec_uuid != ch_uuid:
                            _uuid_changed = True
                except Exception:
                    pass
                if local_imgs >= img_count and not _uuid_changed:
                    # 本地已完整下载（且确实是同一章节），直接标记完成，跳过网络下载
                    task["status"] = "已完成"
                    self.root.after(0, lambda t=task, lc=local_imgs, ic=img_count, cn=ch_name: (
                        self.tree_dl.set(t["iid"], "状态", f"✅ 已完成(本地 {lc}/{ic})"),
                        self.tree_dl.set(t["iid"], "进度", f"{lc}/{lc}")
                    ))
                    # 写入 manifest（带 uuid，供下次目录变化比对）
                    try:
                        self._update_manifest(comic_name, ch_name, img_count, local_imgs, uuid=ch_uuid)
                    except Exception:
                        pass
                    # 直接更新 local_comics 缓存（让库存立即变 220/220）
                    try:
                        for c in self.local_comics:
                            if c.get("name") == comic_name:
                                if "local_chapters" not in c:
                                    c["local_chapters"] = {}
                                c["local_chapters"][ch_name] = local_imgs
                                # 从 missing/incomplete 中移除此章节
                                c["missing_chapters"] = [
                                    ch for ch in c.get("missing_chapters", [])
                                    if ch.get("name") != ch_name
                                ]
                                c["incomplete_chapters"] = [
                                    inc for inc in c.get("incomplete_chapters", [])
                                    if inc["chapter"].get("name") != ch_name
                                ]
                                break
                        # 立即刷新库存 UI
                        self.root.after(0, self._local_rebuild_tree)
                    except Exception:
                        pass
                    return
            # =========================================================
            self.root.after(0, lambda t=task, c=img_count:
                (self.tree_dl.set(t["iid"], "状态", "预加载完成"),
                 self.tree_dl.set(t["iid"], "进度", f"{c}张待下载")))
        except Exception as e:
            with self._dl_prefetch_lock:
                self._dl_prefetch[key] = {"error": str(e)}
            self.root.after(0, lambda t=task, err=str(e)[:30]:
                self.tree_dl.set(t["iid"], "状态", f"预加载失败: {err}"))

    def _wait_prefetch(self, task, timeout=15):
        """等待预加载完成（最多 timeout 秒），避免进入 _download_chapter 时 API 还在请求。
        暂停感知: 任务被暂停时立即返回"""
        pw = task.get("path_word", "")
        uuid = task["chapter"].get("uuid", "")
        key = f"{pw}:{uuid}"
        started = time.time()
        while time.time() - started < timeout:
            if task.get("_paused", False):
                return  # 暂停了，立即返回不阻塞
            with self._dl_prefetch_lock:
                if key in self._dl_prefetch:
                    return
            time.sleep(0.1)  # 短轮询，更快响应暂停

    def _download_chapter(self, task, delay_sec, max_retries, img_workers=4):
        """下载单个章节的所有图片，支持并行下载和重试。
        优化：空内容检测、准确状态报告、章节内并行下载
        暂停支持：进入和关键步骤都会检查 _paused 标记"""
        # 入口暂停检查：如果任务已被暂停，直接跳过
        if task.get("_paused", False):
            return

        # 暂停感知的状态更新函数 — 已暂停时不覆盖"⏸ 已暂停"
        def _safe_set(status, progress):
            if task.get("_paused", False):
                return  # 保持 ⏸ 已暂停 状态
            self.tree_dl.set(task["iid"], "状态", status)
            if progress is not None:
                self.tree_dl.set(task["iid"], "进度", progress)

        # 【补丁30】不再无条件重置 _paused=False。
        # 入口已有 _paused 检查(10896行)，若真 paused 会直接 return。
        # 无条件重置会导致竞态：用户在"等待中"时点暂停→_paused=True→
        # _dl_worker 调用本函数→入口检查(因GIL时序)恰好还没看到→执行到这里把 _paused 清掉了
        if task.get("_paused", False):
            return  # 二次确认：防止入口到此处之间被暂停
        task["status"] = "获取中..."
        self.root.after(0, lambda t=task: _safe_set("获取章节...", "等待API..."))

        try:
            pw = task["path_word"]
            uuid = task["chapter"].get("uuid", "")
            ch_name = task["chapter"].get("name", "?")

            # ---- 暂停检查: 获取章节前 ----
            if task.get("_paused", False):
                # 恢复 preload cache 给其他任务用
                return

            # ---- 获取章节图片列表（优先使用预加载缓存）----
            prefetch_key = f"{pw}:{uuid}"
            cached = None
            with self._dl_prefetch_lock:
                cached = self._dl_prefetch.pop(prefetch_key, None)

            if cached and "content" in cached:
                content = cached["content"]
            elif cached and "error" in cached:
                err_msg = f"获取章节失败: {cached['error']}"
                task["status"] = "出错"
                self.root.after(0, lambda t=task, e=err_msg:
                    _safe_set(e[:30], "—"))
                return
            else:
                # 缓存未命中，正常请求（并发模式或预加载失败的回退）
                # ---- 暂停检查: API 请求前 ----
                if task.get("_paused", False):
                    return
                try:
                    content = self.api.chapter_content(pw, uuid)
                except Exception as content_err:
                    err_msg = f"获取章节失败: {content_err}"
                    task["status"] = "出错"
                    self.root.after(0, lambda t=task, e=err_msg:
                        _safe_set(e[:30], "—"))
                    return

            # 【v160】API 返回的 contents 顺序是乱的且无 index 字段，
            # 必须按真实页序重排，否则下载后的图片顺序与网页不一致。
            imgs = _order_chapter_contents(content.get("contents", []) or [])

            total_imgs = len(imgs)

            # ---- 空内容自动重试 ----
            if total_imgs == 0:
                retry = task.get("_empty_retry", 0)
                if retry < 3:
                    task["_empty_retry"] = retry + 1
                    delay = 2 * (retry + 1)  # 2s, 4s, 6s
                    task["status"] = "重试中"
                    self.root.after(0, lambda t=task, cn=ch_name, d=delay, r=retry+1: (
                        _safe_set(f"🔄 重试({r}/3)", f"等待{d}s..."),
                        self._status(f"「{cn}」API返回空, {d}秒后重试({r}/3)")
                    ))
                    time.sleep(delay)
                    # 递归重试前检查是否已暂停
                    if task.get("_paused", False):
                        return
                    # 递归重试（不清除缓存，让API重新请求）
                    old_key = f"{pw}:{uuid}"
                    with self._dl_prefetch_lock:
                        self._dl_prefetch.pop(old_key, None)
                    return self._download_chapter(task, delay_sec, max_retries, img_workers)
                else:
                    task["status"] = "无内容"
                    self.root.after(0, lambda t=task, cn=ch_name: (
                        _safe_set("⚠ 无图片(已重试3次)", "0/0"),
                        self._status(f"「{cn}」章节无图片，已重试3次，请手动重试")
                    ))
                    return

            folder = os.path.join(self.download_dir, task["comic_name"], ch_name)

            # ---- 处理跨分组同名章节 / 续传已有文件夹 ----
            # 【补丁26】区分两种场景：
            #   A) 同一章节部分下载续传（force=True 或 _local_folder 有值）→ 直接用已有文件夹
            #   B) 不同分组同名章节（普通下载，文件夹被其他组占用）→ 加后缀建新文件夹
            _actual_ch_name = ch_name  # 用于 manifest 的实际 key
            _use_local = task.get("_local_folder", "")
            # 【补丁28】_resumed: 暂停后继续的任务也视为续传（复用已有文件夹，不新建重复文件夹）
            _is_continue = task.get("force", False) or bool(_use_local) or task.get("_resumed", False)

            def _count_imgs(_d):
                try:
                    return sum(1 for f in os.listdir(_d)
                               if f.lower().endswith(('.webp', '.jpg', '.jpeg', '.png')))
                except Exception:
                    return 0

            if _use_local and _use_local != ch_name:
                # base-name 回退匹配：remote "第6話(默認認)" → 本地 "第6话"
                _actual_ch_name = _use_local
                folder = os.path.join(self.download_dir, task["comic_name"], _use_local)
                task["_actual_ch_name"] = _actual_ch_name
            elif _is_continue:
                # 【补丁29】续传/覆盖：必须回到「上次实际写入」的文件夹，否则找不到部分图片 → 误判从0重下。
                # 优先用首次运行时记录的 _actual_ch_name；若会话重启丢失该值，则重检测
                # （候选：记录的 > 纯章名 > 带分组后缀名）选「图片数最多」的那个文件夹。
                _stored = task.get("_actual_ch_name", "")
                grp = task["chapter"].get("_group_name", "") or task["chapter"].get("_group", "")
                candidates = []
                if _stored:
                    candidates.append(_stored)
                candidates.append(ch_name)
                if grp:
                    candidates.append(f"{ch_name}({grp})")
                best = None
                best_n = -1
                for cand in candidates:
                    cf = os.path.join(self.download_dir, task["comic_name"], cand)
                    if os.path.isdir(cf):
                        cnt = _count_imgs(cf)
                        if cnt > best_n:
                            best_n = cnt
                            best = cand
                if best:
                    _actual_ch_name = best
                    folder = os.path.join(self.download_dir, task["comic_name"], best)
                else:
                    folder = os.path.join(self.download_dir, task["comic_name"], ch_name)
                task["_actual_ch_name"] = _actual_ch_name
            else:
                # 非续传：检测「跨组冲突」——文件夹已被其他分组占用 → 加后缀避免覆盖
                if os.path.isdir(folder):
                    has_content = _count_imgs(folder) > 0
                    if has_content:
                        group_tag = task["chapter"].get("_group_name", "") or task["chapter"].get("_group", "")
                        if group_tag:
                            _actual_ch_name = f"{ch_name}({group_tag})"
                            folder = os.path.join(self.download_dir, task["comic_name"], _actual_ch_name)
                task["_actual_ch_name"] = _actual_ch_name
            # _is_continue=True 时：直接使用已有文件夹（即使有内容也继续写入）
            os.makedirs(folder, exist_ok=True)

            # 【v165】覆盖重下(force)：首次真正开始时清空旧图片，避免旧错序图残留。
            # 关键修复：不再用 `_resumed` 判断（force 任务被"停止→继续"后 _resumed=True，
            # 旧逻辑就不清旧图 → 旧图又被当成已下载跳过 → 瞬间完成却没重下）。
            # 改用 _started：无论是否续传，只要本次覆盖还没真正开始过，就清理一次；
            # 清理后标记 _started，之后暂停续传就不再清理（保留本次已下的断点）。
            if _dl_should_clear_images(task):
                try:
                    for _f in os.listdir(folder):
                        if _f.lower().endswith(('.webp', '.jpg', '.jpeg', '.png')):
                            _fp = os.path.join(folder, _f)
                            if os.path.isfile(_fp):
                                os.remove(_fp)
                except Exception:
                    pass
                task["_started"] = True

            # ---- 构建下载任务列表 ----
            download_tasks = []  # [(img_idx, img_url, fname), ...]
            already_done = 0

            for img_idx, img in enumerate(imgs):
                img_url = img.get("url", "")
                if not img_url:
                    continue
                if self.high_quality.get():
                    img_url = re.sub(r'\.c\d+x\.', '.h1500x.', img_url)
                    img_url = re.sub(r'\.h\d+x\.', '.h1500x.', img_url)

                # 【v160】统一用"重排后的位置"作为文件名编号（0000、0001…）。
                # 不再依赖 index 字段（新 API 已移除；即使残留也可能为 None，会产出
                # "None.webp"；也避免 index 重复/为 0 时相互覆盖）。
                # imgs 已由 _order_chapter_contents 按真实页序排好，故枚举位置即页序。
                idx_str = str(img_idx).zfill(4)
                ext = ".webp" if ".webp" in img_url else ".jpg"
                fname = os.path.join(folder, f"{idx_str}{ext}")

                # 【v165】续传跳过逻辑（改用 helper）：
                #  - 普通下载(force=False)：跳过已存在图片（续传）
                #  - 覆盖下载(force=True)：清理旧图前(_started=False)不跳过——否则旧错序图
                #    被当成"已下载"→ 瞬间完成不重下；清理后(_started=True)才跳过本次已下图续传
                #  只跳 size>0 的文件，避免 0 字节残文件误判为已完成
                _skip_existing = _dl_should_skip_existing(task)
                if _skip_existing:
                    try:
                        if os.path.exists(fname) and os.path.getsize(fname) > 0:
                            already_done += 1
                            continue
                    except OSError:
                        pass

                download_tasks.append((img_idx, img_url, fname))

            total_to_download = len(download_tasks)
            dl_count = already_done   # 已存在的 + 已下载的
            fail_count = 0

            # 【补丁28】续传时预置进度显示（已从 N 张续传，而非 0）
            if already_done > 0 and task.get("_resumed", False):
                pct = int(already_done / total_imgs * 100) if total_imgs > 0 else 0
                self.root.after(0, lambda t=task, dc=already_done, ti=total_imgs, p=pct: (
                    self.tree_dl.set(t["iid"], "状态", f"续传 {p}%"),
                    self.tree_dl.set(t["iid"], "进度", f"{dc}/{ti}")))

            if total_to_download == 0:
                # 所有图片已存在
                task["status"] = "已完成"
                self.root.after(0, lambda t=task, dc=total_imgs: _safe_set("已完成", f"{dc}/{dc}"))
                _manifest_key = task.get("_actual_ch_name", ch_name)
                self._update_manifest(task["comic_name"], _manifest_key, total_imgs, total_imgs,
                                            uuid=task["chapter"].get("uuid", ""))
                return

            # ---- 并行下载图片 ----
            lock = threading.Lock()

            def download_one(args):
                nonlocal dl_count, fail_count
                img_idx, img_url, fname = args

                if self.dl_stop or task.get("_paused", False):
                    return False

                success = False
                for attempt in range(max_retries + 1):
                    # 使用 curl.exe 下载（支持 Schannel TLS，兼容 copy3000 CDN）
                    if _curl_download(img_url, fname, timeout=90):
                        # 统计已下载字节
                        try:
                            self._dl_bytes += os.path.getsize(fname)
                        except Exception:
                            pass
                        success = True
                        break
                    if attempt < max_retries:
                        time.sleep(0.5)

                with lock:
                    dl_count += 1
                    if not success:
                        fail_count += 1
                    pct = int(dl_count / total_imgs * 100) if total_imgs > 0 else 0
                    st = f"下载中 {pct}%" if fail_count == 0 else f"下载中 {pct}% ({fail_count}失败)"
                    task["_display_progress"] = f"{dl_count}/{total_imgs}"
                    self.root.after(0, lambda t=task, d=dl_count, t2=total_imgs, st=st: _safe_set(st, f"{d}/{t2}"))

                return success

            # 使用线程池并行下载
            with ThreadPoolExecutor(max_workers=img_workers) as executor:
                futures = {executor.submit(download_one, args): args for args in download_tasks}
                for future in as_completed(futures):
                    if self.dl_stop:
                        # 取消未完成的任务
                        for f in futures:
                            if not f.done():
                                f.cancel()
                        break

            # 检查是否被停止或暂停
            if self.dl_stop or task.get("_paused", False):
                status_text = "⏸ 已暂停" if task.get("_paused", False) else "已停止"
                self.root.after(0, lambda t=task, dc=dl_count, ti=total_imgs, st=status_text: (
                    self.tree_dl.set(t["iid"], "状态", f"{st} ({dc}/{ti})"),
                    self.tree_dl.set(t["iid"], "进度", f"{dc}/{ti}")))
                # 不要覆盖 _paused 标记，除非是全局停止
                if not task.get("_paused", False):
                    task["status"] = "已停止"
                _manifest_key = task.get("_actual_ch_name", ch_name)
                self._update_manifest(task["comic_name"], _manifest_key, total_imgs, dl_count - fail_count,
                                        uuid=task["chapter"].get("uuid", ""))
                return

            # ---- 完成状态判断 ----
            if dl_count == already_done:
                status_label = f"全部失败({fail_count}张)"
                task["status"] = "出错"
            elif fail_count > 0:
                status_label = f"已完成({fail_count}张失败)"
                task["status"] = "已完成"
            else:
                status_label = "已完成"
                task["status"] = "已完成"
            self.root.after(0, lambda t=task, dc=dl_count, ti=total_imgs, sl=status_label: _safe_set(sl, f"{dc}/{ti}"))
            _manifest_key = task.get("_actual_ch_name", ch_name)
            self._update_manifest(task["comic_name"], _manifest_key, total_imgs, dl_count - fail_count,
                                        uuid=task["chapter"].get("uuid", ""))

        except Exception as e:
            task["status"] = "出错"
            self.root.after(0, lambda t=task, err=str(e)[:40]: _safe_set(f"出错: {err}", None))


# ============================================================
# Entry Point
# ============================================================
def main():
    root = tk.Tk()
    App(root)
    root.mainloop()


if __name__ == "__main__":
    main()
