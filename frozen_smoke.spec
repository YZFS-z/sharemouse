# -*- mode: python ; coding: utf-8 -*-

from PyInstaller.utils.hooks import collect_all

vg_datas, vg_binaries, vg_hiddenimports = collect_all('vgamepad')

# 网页手柄冒烟要能读到静态页 + 生成二维码
all_datas = vg_datas + [('webpad_web', 'webpad_web')]
all_hidden = vg_hiddenimports + ['segno']


a = Analysis(
    ['frozen_smoke.py'],
    pathex=[],
    binaries=vg_binaries,
    datas=all_datas,
    hiddenimports=all_hidden,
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
    [],
    exclude_binaries=True,
    name='frozen_smoke',
    debug=False,
    bootloader_ignore_signals=False,
    strip=False,
    upx=True,
    console=True,
    disable_windowed_traceback=False,
    argv_emulation=False,
    target_arch=None,
)
coll = COLLECT(
    exe,
    a.binaries,
    a.datas,
    strip=False,
    upx=True,
    upx_exclude=[],
    name='frozen_smoke',
)
