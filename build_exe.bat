@echo off
chcp 65001 >nul
cd /d "%~dp0"

set PY=.venv\Scripts\python.exe
if not exist "%PY%" set PY=python

echo 使用解释器: %PY%
%PY% -c "import PyInstaller" 2>nul
if errorlevel 1 (
    echo 正在安装 PyInstaller ...
    %PY% -m pip install pyinstaller
)

REM 打包参数统一放在 ShareMouse.spec 里（vgamepad / segno / webpad_web），
REM 直接跑 spec，免得命令行选项被同名 spec 覆盖掉。
%PY% -m PyInstaller --noconfirm --clean ShareMouse.spec

echo.
if exist dist\ShareMouse.exe (
    echo ============================================
    echo  打包完成: dist\ShareMouse.exe
    echo ============================================
) else (
    echo 打包失败，请检查上面的输出
)
pause
