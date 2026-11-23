#!/bin/bash
# T3-C 重启后快速判据：failures 是否归零、是否再次卡死
D=192.168.43.1:5555
SSID="8815diplay"
LOGDIR=/sdcard/DiPlayLite
OUT="D:/Users/87878/Desktop/agent/DiPlay-4.1/tmp-analysis/2026-11-17/t3c-reboot-verify.txt"
echo "=== T3-C 重启验证启动 $(date '+%F %T') ===" > "$OUT"

# 等设备回来（最长 5 分钟），每轮先连热点
for i in $(seq 1 60); do
    ssid=$(netsh wlan show interfaces 2>/dev/null | grep -i SSID | head -1)
    if ! echo "$ssid" | grep -qi "$SSID"; then
        netsh wlan disconnect >/dev/null 2>&1; sleep 2
        netsh wlan connect name="$SSID" >/dev/null 2>&1; sleep 4
    fi
    adb connect $D >/dev/null 2>&1
    up=$(adb -s $D shell cat /proc/uptime 2>/dev/null | tr -d '\r' | awk '{print $1}')
    if [ -n "$up" ] && awk -v u="$up" 'BEGIN{exit !(u<300)}'; then
        echo "上线 uptime=${up}s $(date '+%T')" >> "$OUT"
        break
    fi
    sleep 4
done

# 找最新日志，持续抓 90s 的 failures 轨迹
LF=$(adb -s $D shell "ls $LOGDIR" 2>/dev/null | tr -d '\r' | grep '^diplay-log-' | sort | tail -1)
echo "日志=$LF" >> "$OUT"
for t in $(seq 1 30); do
    adb connect $D >/dev/null 2>&1
    adb -s $D shell "cat $LOGDIR/$LF" 2>/dev/null | tr -d '\r' > /tmp/t3c-now.txt
    peak=$(grep -oE 'failures=[0-9]+' /tmp/t3c-now.txt | cut -d= -f2 | sort -n | tail -1)
    cnt=$(grep -c 'bulk read fail' /tmp/t3c-now.txt)
    echo "[$(date '+%H:%M:%S')] fail次数=$cnt 峰值=${peak:-0}" >> "$OUT"
    sleep 3
done
adb -s $D shell "cat $LOGDIR/$LF" 2>/dev/null | tr -d '\r' > "D:/Users/87878/Desktop/agent/DiPlay-4.1/tmp-analysis/2026-11-17/t3c-reboot-full.txt"
echo "=== 结束 $(date '+%T') ===" >> "$OUT"
