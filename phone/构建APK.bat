@echo off
rem ============================================================
rem  ShareMouse Pad（Android）一键打包
rem  实际逻辑都在 build_apk.py 里（javac -> d8 -> aapt2 ->
rem  zipalign -> apksigner），这个 bat 只负责挑一个 python。
rem ============================================================
chcp 65001 >nul
cd /d "%~dp0"

set PY=..\.venv\Scripts\python.exe
if not exist "%PY%" set PY=python

"%PY%" build_apk.py
if errorlevel 1 (
    echo.
    echo 打包失败，请看上面的报错。
    exit /b 1
)
echo.
echo 传到手机上安装即可（允许"未知来源"安装一次）。
exit /b 0
