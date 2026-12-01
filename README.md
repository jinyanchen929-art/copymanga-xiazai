# 拷贝漫画批量下载器 GUI 工具（CopyManga GUI）v1.2

一个基于 **Python + tkinter** 的拷贝漫画（第三方镜像站）桌面客户端，支持搜索、分类浏览、章节下载与本地阅读，并内置 **AI 图片超分** 功能。

> ⚠️ **免责声明**：本项目为个人学习用途的第三方工具，与拷贝漫画官方无关。请遵守当地法律法规，下载内容仅供个人学习研究，勿用于商业用途。部分功能依赖第三方镜像站 API，站点调整时相关功能可能暂时无法使用。

---

## ✨ 功能特性

- 🔍 **发现与搜索**：「发现」页展示最新更新、推荐与排行榜；「搜索」页可按关键词查找漫画。
- 📚 **分类浏览**：按题材 / 地区 / 排序条件筛选漫画，支持多域名自动回退。
- 📥 **异步下载**：多线程并发下载章节，空内容自动检测与重试，支持高清选项，可随时停止 / 清除。
- 📖 **全功能阅读器**：多种阅读模式、平滑缩放（Ctrl + 滚轮）、页码跳转、继续阅读。
- 🗂️ **本地库存管理**：扫描 / 比对本地已下载漫画，可直接打开阅读并记阅读进度；支持批量重新下载以校正图片顺序。
- ⚡ **API 测速**：设置页「⚡ 测速」逐个域名实测「章节列表 → 章节内容 → 图片下载」耗时与带宽，综合评级并一键切换到最快域名。
- 🚀 **AI 图片超分**：内置 Real-ESRGAN（ncnn-vulkan）引擎，可放大模糊图片；
  - 自动调用独立显卡（GPU）加速；
  - 无独显时自动回退到内置 **SwiftShader** 软件 Vulkan，在 CPU 上完成 AI 推理；
  - 提供「 GPU / CPU」设备选择

---

## 📦 下载

- **Windows 用户**：前往 [GitHub Releases](../../releases) 下载最新 `CopyManga_1.2.exe`（已内置图标与超分引擎，双击即用，无需安装 Python）。

---

## 🛠️ 从源码运行（开发）

环境要求：**Python 3.11 ~ 3.13**

```bash
git clone https://github.com/jinyanchen929-art/copymanga-xiazai.git
cd copymanga-xiazai
pip install -r requirements.txt
python copymanga_app.py
```

> Linux 需额外安装 `sudo apt install python3-tk`；tkinter 为 Python 标准库，Windows / macOS 自带。

---

## 📦 自行打包（Windows）

已提供 `CopyManga.spec`，打包前请确保同级存在 `app_icon.png`、`app_icon.ico`、`realesrgan/`、`swiftshader/` 目录：

```bash
pip install pyinstaller
pyinstaller CopyManga.spec
# 产物位于 dist/CopyManga.exe
```

---

## 📁 项目结构

```
copymanga-xiazai/
├── copymanga_app.py          # 桌面端主程序（Windows，tkinter）
├── CopyManga.spec            # PyInstaller 打包配置（含超分资源）
├── requirements.txt          # 桌面端 Python 依赖
├── app_icon.*                # 程序图标（ico / png）
├── realesrgan/               # Real-ESRGAN ncnn 超分引擎（内置模型）
└── swiftshader/              # 软件 Vulkan，CPU AI 推理回退
```

---

## 🔧 超分功能说明

阅读器内的「图片超分」使用 [Real-ESRGAN](https://github.com/xinntao/Real-ESRGAN) 的 ncnn-vulkan 实现：

| 模式 | 说明 |
|------|------|
| GPU  | 指定 GPU 进行硬件加速 |
| CPU  | 强制使用内置 SwiftShader 软件推理（无需独显） |

超分引擎与 SwiftShader 已随仓库内置（`realesrgan/`、`swiftshader/`），打包后一并打入 exe。

---

## 📝 更新日志

- **v1.2**（当前版本）：
  - ⚡ **API 测速**：设置页「⚡ 测速」逐个域名实测「章节列表 → 章节内容 → 图片下载」耗时与带宽，综合评级并一键切换到最快域名。
  - 🔁 **批量重新下载**：本地库存支持选中 / 全部重新下载，修正旧版本下载的图片顺序。
  - 🔢 **图片顺序修复**：新接口（copy4000）不再返回 `index` 且 contents 乱序，改为按上传时间戳重排，文件名按真实页序编号，与网页端一致。
  - 🛡️ **覆盖下载续传修复**：force 任务中断恢复不再把旧错序图误判为已下载。
  - 🧰 新增工具：`verify_web_order.py`（校验顺序）、`repair_chapter_order.py`（修复现有文件夹）、`batch_redownload.py`（批量重下）。
- **v1.1**：在 v1.0 基础上修复本地库存与下载模块的大量稳定性问题（覆盖补丁 16–31）：
  - **本地库存**：缺页（incomplete）检测与统一缺页算法；打开在线详情实时同步主界面；下载完成后状态实时刷新；重复文件夹与跨组冲突问题；断点续传（不再从 0 重下）；本地库存 JSON 持久化与快速加载；网格封面墙与线上封面下载。
  - **下载模块**：下载中可暂停 / 继续；断点续传不再从 0 重下；右键菜单动态百分比状态匹配；异常「已完成」死锁状态可恢复；批量暂停 / 继续 / 删除。
  - **其它**：阅读器设置全局同步、分类浏览对齐网页端、默认 API 改为 `api.copy3000.com`。
- **v1.0**：正式发布版。内置 AI 图片超分引擎（Real-ESRGAN + SwiftShader CPU 回退）；支持账号登录、发现 / 搜索 / 分类浏览、章节异步下载、本地库存管理与全功能阅读器。

---

## ⚖️ 许可证

仅供个人学习研究使用。请遵守相关法律法规与站点使用条款。
