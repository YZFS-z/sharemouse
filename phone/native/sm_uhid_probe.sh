#!/system/bin/sh
# 真机验证：UHID 虚拟手柄能否被 Android 输入栈识别为实体游戏手柄（含多人）
LOG=/sdcard/sm_uhid_probe.log
: > "$LOG"
/data/local/tmp/sm_uhid --demo --id 1 >/sdcard/sm_uhid_1.log 2>&1 &
P1=$!
/data/local/tmp/sm_uhid --demo --id 2 >/sdcard/sm_uhid_2.log 2>&1 &
P2=$!
sleep 1
echo "=== DEVICES ===" >> "$LOG"
getevent -il 2>/dev/null | grep -E "^add device|name:" >> "$LOG"
echo "=== DUMPSYS INPUT ===" >> "$LOG"
dumpsys input 2>/dev/null | grep -A12 "ShareMouse Gamepad" >> "$LOG"
echo "=== CAPS (pad 1) ===" >> "$LOG"
getevent -il 2>/dev/null | sed -n '/ShareMouse Gamepad 1/,/add device/p' | head -26 >> "$LOG"
echo "=== LIVE EVENTS ===" >> "$LOG"
getevent -l -c 20 2>/dev/null >> "$LOG" &
GP=$!
sleep 3
kill $GP 2>/dev/null
wait $P1 2>/dev/null
wait $P2 2>/dev/null
echo "=== HELPER 1 ===" >> "$LOG"
cat /sdcard/sm_uhid_1.log >> "$LOG"
echo "=== HELPER 2 ===" >> "$LOG"
cat /sdcard/sm_uhid_2.log >> "$LOG"
echo "=== AFTER DESTROY ===" >> "$LOG"
getevent -il 2>/dev/null | grep -E "^add device|name:" >> "$LOG"
echo DONE >> "$LOG"
