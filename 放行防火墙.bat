@echo off
chcp 65001 >nul
cd /d "%~dp0"

net session >nul 2>&1
if errorlevel 1 (
    echo.
    echo   [!] 需要管理员权限：请右键本文件 -^> "以管理员身份运行"
    echo.
    pause
    exit /b 1
)

echo 正在放行 ShareMouse 所需端口（TCP 走数据，UDP 走扫描信标）...

rem 先删旧的，避免重复运行产生多条规则
netsh advfirewall firewall delete rule name="ShareMouse-KVM" >nul 2>&1
netsh advfirewall firewall delete rule name="ShareMouse-KVM-Discovery" >nul 2>&1
netsh advfirewall firewall delete rule name="ShareMouse-File" >nul 2>&1
netsh advfirewall firewall delete rule name="ShareMouse-File-Discovery" >nul 2>&1
netsh advfirewall firewall delete rule name="ShareMouse-Pad" >nul 2>&1
netsh advfirewall firewall delete rule name="ShareMouse-WebPad" >nul 2>&1

netsh advfirewall firewall add rule name="ShareMouse-KVM" dir=in action=allow protocol=TCP localport=24800
netsh advfirewall firewall add rule name="ShareMouse-KVM-Discovery" dir=in action=allow protocol=UDP localport=24800
netsh advfirewall firewall add rule name="ShareMouse-Pad" dir=in action=allow protocol=TCP localport=24803
netsh advfirewall firewall add rule name="ShareMouse-WebPad" dir=in action=allow protocol=TCP localport=24804

echo.
echo   已放行：
echo     24800 TCP/UDP   键鼠共享（两台电脑之间）
echo     24803 TCP       手机控制（ShareMouse Pad APK）
echo     24804 TCP       网页手柄（手机浏览器扫码）
echo.
echo   说明：电脑互控时，这一条要在"两台机器"上各执行一次。
echo   只放行一台的话会出现"我能控制对方、对方控制不了我"。
echo   扫描功能依赖 UDP，只放行 TCP 会扫不到这台机器。
echo   只用手机控制的话，只放行本机 24803 即可；
echo   想用扫码（免装 APK）再放行 24804。
echo.
pause
