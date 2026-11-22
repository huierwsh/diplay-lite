#!/bin/bash
# T3-C CSR8510 拔插监控：持续抓日志增量，覆盖 5 次拔插
# 设备 192.168.43.1:5555 / 无 root / 日志 /sdcard/DiPlayLite/
# 用法：bash scripts/t3c-dongle-replug-monitor.sh
D=192.168.43.1:5555
LOGDIR=/sdcard/DiPlayLite
OUTDIR="D:/Users/87878/Desktop/agent/DiPlay-4.1/tmp-analysis/2026-11-17"
FULL="$OUTDIR/t3c-replug-full.txt"
EV="$OUTDIR/t3c-replug-events.txt"
MARK="$OUTDIR/t3c-replug-current-log.txt"

echo "=== T3-C 拔插监控启动 $(date '+%F %T') ===" > "$EV"
echo "=== 全量快照 ===" > "$FULL"

last_lines=0
cur_lf=""
for i in $(seq 1 180); do   # 每2s × 180 = 6分钟
    # 每条循环内先 connect（adb 每新 shell 会重启 server 的坑）
    adb connect $D >/dev/null 2>&1

    # 找最新日志文件
    lf=$(adb -s $D shell "ls $LOGDIR" 2>/dev/null | tr -d '\r' | grep '^diplay-log-20261117-' | sort | tail -1)
    if [ -z "$lf" ]; then sleep 2; continue; fi

    if [ "$lf" != "$cur_lf" ]; then
        echo "[$(date '+%H:%M:%S')] 切换日志文件: $lf" >> "$EV"
        cur_lf="$lf"; echo "$lf" > "$MARK"
        last_lines=0
    fi

    # 拉全量到本地快照
    adb -s $D shell "cat $LOGDIR/$lf" 2>/dev/null | tr -d '\r' > "$FULL"
    n=$(wc -l < "$FULL")

    if [ "$n" -lt "$last_lines" ]; then last_lines=0; fi
    if [ "$n" -gt "$last_lines" ]; then
        # 增量行 → 提取关键锚点
        tail -n +$((last_lines + 1)) "$FULL" | grep -iE \
            '已检测到 dongle|usbbt: open|已打开 dongle|firmware load|portReset|claim|授权|bulk read fail|流 close|恢复常驻广播|ReadBdAddr|dongle.*(断开|拔出|移除)|USB.*disconnect' \
            | sed "s/^/[$(date '+%H:%M:%S')] /" >> "$EV"
        last_lines=$n
    fi
    sleep 2
done
echo "=== 监控结束 $(date '+%F %T') ===" >> "$EV"
