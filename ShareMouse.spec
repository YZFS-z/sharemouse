# -*- mode: python ; coding: utf-8 -*-
from PyInstaller.utils.hooks import collect_all

# webpad_web：网页手柄前端（HTML/CSS/JS/PWA 图标），按目录整体带进 exe
# segno：二维码生成（纯 Python，webpad.py 里是函数内 import，显式声明）
datas = [('assets', 'assets'), ('webpad_web', 'webpad_web')]
binaries = []
hiddenimports = ['segno']
tmp_ret = collect_all('vgamepad')
datas += tmp_ret[0]; binaries += tmp_ret[1]; hiddenimports += tmp_ret[2]


a = Analysis(
    ['app.py'],
    pathex=[],
    binaries=binaries,
    datas=datas,
    hiddenimports=hiddenimports,
    hookspath=[],
    hooksconfig={},
    runtime_hooks=[],
    excludes=['matplotlib', 'pytest', 'scipy'],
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
    name='ShareMouse',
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
    icon=['assets/sharemouse.ico'],
)
