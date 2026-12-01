# -*- mode: python ; coding: utf-8 -*-
# 打包配置：PyInstaller
# 用法： pyinstaller CopyManga.spec
# 依赖资源目录（需与本 spec 同级）：
#   app_icon.png / app_icon.ico  —— 程序图标
#   realesrgan/                  —— Real-ESRGAN ncnn 超分引擎（含模型）
#   swiftshader/                 —— 软件 Vulkan，用于无独显时的 CPU AI 超分

a = Analysis(
    ['copymanga_app.py'],
    pathex=[],
    binaries=[],
    datas=[
        ('app_icon.png', '.'),
        ('realesrgan', 'realesrgan'),
        ('swiftshader', 'swiftshader'),
    ],
    hiddenimports=[],
    hookspath=[],
    hooksconfig={},
    runtime_hooks=[],
    excludes=[],
    noarchive=False,
    optimize=0,
)

pyz = PYZ(a.pure)

exe = EXE(
    pyz,
    a.scripts,
    a.binaries,
    a.datas,
    [],
    name='CopyManga_v172',
    debug=False,
    bootloader_ignore_signals=False,
    strip=False,
    upx=True,
    upx_exclude=[],
    runtime_tmpdir=None,
    console=False,
    disable_windowed_traceback=False,
    argv_emulation=False,
    target_arch=None,
    codesign_identity=None,
    entitlements_file=None,
    icon=['app_icon.ico'],
)
