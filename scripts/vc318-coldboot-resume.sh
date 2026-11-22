#!/bin/bash
# vc318 BT-302-01 冷启动自动连接复测——续跑第 3~6 轮
# 修正：抓日志加重试（netsh 重连窗口 adb 易抖），reboot 前确认在线
D=192.168.43.1:5555
SSID="8815diplay"
OUTDIR="D:/Users/87878/Desktop/agent/DiPlay-4.1/tmp-analysis/2026-11-17"
SUMMARY="$OUTDIR/c8815-vc318-coldboot-6rounds-summary.txt"
LOGDIR="/storage/sdcard0/DiPlayLite"

echo "" >> "$SUMMARY"
echo "=== 续跑 3~6 轮（电脑重启恢复后）$(date '+%F %T') ===" >> "$SUMMARY"

for round in 3 4 5 6; do
    echo "" >> "$SUMMARY"
    echo "########## ROUND $round / 6  $(date '+%T') ##########" >> "$SUMMARY"

    # 0. 确认在线，否则先重连
    adb connect $D >/dev/null 2>&1
    up=$(adb -s $D shell cat /proc/uptime 2>/dev/null | tr -d '\r' | awk '{print $1}')
    if [ -z "$up" ]; then
        netsh wlan disconnect >/dev/null 2>&1; sleep 2
        netsh wlan connect name="$SSID" >/dev/null 2>&1; sleep 5
        adb connect $D >/dev/null 2>&1
    fi

    # 1. reboot
    adb -s $D reboot >/dev/null 2>&1
    echo "[$round] reboot 下发 $(date '+%T')" >> "$SUMMARY"
    sleep 12

    # 2. 重连 + 等新开机（uptime < 300s 判新轮）
    online=0
    for i in $(seq 1 30); do
        ssid=$(netsh wlan show interfaces 2>/dev/null | grep -i 'SSID' | head -1)
        if ! echo "$ssid" | grep -qi '8815'; then
            netsh wlan disconnect >/dev/null 2>&1; sleep 2
            netsh wlan connect name="$SSID" >/dev/null 2>&1; sleep 4
        fi
        adb connect $D >/dev/null 2>&1
        up=$(adb -s $D shell cat /proc/uptime 2>/dev/null | tr -d '\r' | awk '{print $1}')
        if [ -n "$up" ] && awk -v u="$up" 'BEGIN{exit !(u<300)}'; then
            online=1
            echo "[$round] 上线 uptime=${up}s $(date '+%T')" >> "$SUMMARY"
            break
        fi
        sleep 4
    done
    if [ "$online" -eq 0 ]; then
        echo "[$round] ❌ 未上线，跳过" >> "$SUMMARY"
        continue
    fi

    # 3. 找本轮日志（含复位锚点，按时间倒序取最新）
    LF=""
    for lf in $(adb -s $D shell "ls $LOGDIR" 2>/dev/null | tr -d '\r' | grep '^diplay-log-20261117-' | sort -r); do
        if adb -s $D shell "cat $LOGDIR/$lf" 2>/dev/null | tr -d '\r' | grep -q '蓝牙复位稳定期 done'; then
            LF="$lf"; break
        fi
    done
    [ -z "$LF" ] && { echo "[$round] ❌ 无复位日志，跳过" >> "$SUMMARY"; continue; }
    echo "[$round] 日志=$LF" >> "$SUMMARY"

    # 4. 等自动连接 + 展开
    DEST="$OUTDIR/c8815-vc318-coldboot-r$round.txt"
    cb=0
    for i in $(seq 1 24); do
        adb connect $D >/dev/null 2>&1
        adb -s $D shell "cat $LOGDIR/$LF" 2>/dev/null | tr -d '\r' > "$DEST"
        grep -q 'connect-begin' "$DEST" && { cb=1; break; }
        sleep 5
    done
    echo "[$round] connect-begin=$cb" >> "$SUMMARY"
    sleep 90
    # 重抓最终（带重试，避免空壳）
    for t in 1 2 3; do
        adb connect $D >/dev/null 2>&1
        adb -s $D shell "cat $LOGDIR/$LF" 2>/dev/null | tr -d '\r' > "$DEST"
        [ "$(wc -l < "$DEST")" -gt 100 ] && break
        sleep 3
    done

    # 5. 判读
    rst=$(grep -c '蓝牙复位开始' "$DEST")
    done_=$(grep -c '蓝牙复位稳定期 done' "$DEST")
    cbg=$(grep -c 'connect-begin' "$DEST")
    sdf=$(grep -c 'Service discovery failed' "$DEST")
    df=$(grep -c 'direct channel=.* failed' "$DEST")
    dok=$(grep -c 'direct channel=.* connected' "$DEST")
    rfok=$(grep -c 'RFCOMM connected' "$DEST")
    sess=$(grep -c 'SESSION_ACTIVE' "$DEST")
    ff=$(grep -c 'ANCHOR first-frame' "$DEST")
    vd=$(grep -c '\[verdict\]' "$DEST")
    dead=$(grep -c 'action=fail' "$DEST")
    bring=$(grep 'SESSION_ACTIVE' "$DEST" | grep -oE 'bringUpMs=[0-9]+' | tail -1)
    gen=$(grep 'SESSION_ACTIVE' "$DEST" | grep -oE 'gen=[0-9]+' | tail -1)
    echo "[$round] 复位=$rst/$done_ | CB=$cbg | SDF=$sdf | direct失败=$df/成功=$dok | RFCOMM连=$rfok | SESSION=$sess $gen $bring | FF=$ff | verdict=$vd 判死=$dead" >> "$SUMMARY"
    echo "[$round] 行数=$(wc -l < "$DEST") $(date '+%T')" >> "$SUMMARY"
done

echo "" >> "$SUMMARY"
echo "=== 续跑结束 $(date '+%F %T') ===" >> "$SUMMARY"
