#!/bin/bash
# vc318 BT-302-01 冷启动自动连接 6 轮复测
# 每轮：reboot → PC 自动重连热点 → 抓 boot 复位链 + 自动连接结果 → 追加汇总
# 用法：bash scripts/vc318-coldboot-6rounds.sh
D=192.168.43.1:5555
SSID="8815diplay"
OUTDIR="D:/Users/87878/Desktop/agent/DiPlay-4.1/tmp-analysis/2026-11-17"
SUMMARY="$OUTDIR/c8815-vc318-coldboot-6rounds-summary.txt"
LOGDIR="/storage/sdcard0/DiPlayLite"
ROUNDS=6

echo "=== vc318 冷启自动连接 6 轮复测开始 $(date '+%F %T') ===" | tee "$SUMMARY"

for round in $(seq 1 $ROUNDS); do
    echo "" | tee -a "$SUMMARY"
    echo "########## ROUND $round / $ROUNDS  $(date '+%T') ##########" | tee -a "$SUMMARY"

    # 1. reboot（先断开 adb 避免 offline 残留）
    adb disconnect $D >/dev/null 2>&1
    adb connect $D >/dev/null 2>&1
    adb -s $D reboot >/dev/null 2>&1
    echo "[$round] reboot 已下发 $(date '+%T')" | tee -a "$SUMMARY"
    sleep 12

    # 2. PC 自动重连热点 + adb 上线（最长 150s）
    online=0
    for i in $(seq 1 30); do
        netsh wlan connect name="$SSID" >/dev/null 2>&1
        sleep 3
        adb connect $D >/dev/null 2>&1
        up=$(adb -s $D shell cat /proc/uptime 2>/dev/null | tr -d '\r' | awk '{print $1}')
        # uptime 必须小于 400s 才算本轮新开机（避免误连上一轮残留）
        if [ -n "$up" ] && awk -v u="$up" 'BEGIN{exit !(u<400)}'; then
            online=1
            echo "[$round] 设备上线 uptime=${up}s $(date '+%T')" | tee -a "$SUMMARY"
            break
        fi
    done
    if [ "$online" -eq 0 ]; then
        echo "[$round] ❌ 设备未上线，跳过本轮" | tee -a "$SUMMARY"
        continue
    fi

    # 3. 找本轮日志：按文件名倒序，优先含"蓝牙复位稳定期 done"的
    LF=""
    for lf in $(adb -s $D shell "ls $LOGDIR" 2>/dev/null | tr -d '\r' | grep '^diplay-log-20261117-' | sort -r); do
        if adb -s $D shell "cat $LOGDIR/$lf" 2>/dev/null | tr -d '\r' | grep -q '蓝牙复位稳定期 done'; then
            # 只取本轮时间之后的日志（用文件名时间戳粗判）
            LF="$lf"
            break
        fi
    done
    if [ -z "$LF" ]; then
        echo "[$round] ❌ 未找到复位日志，跳过本轮" | tee -a "$SUMMARY"
        continue
    fi
    echo "[$round] 日志=$LF" | tee -a "$SUMMARY"

    # 4. 等自动连接发起（connect-begin），最长 120s
    DEST="$OUTDIR/c8815-vc318-coldboot-r$round.txt"
    found=0
    for i in $(seq 1 24); do
        adb connect $D >/dev/null 2>&1
        adb -s $D shell "cat $LOGDIR/$LF" 2>&1 | tr -d '\r' > "$DEST"
        if grep -q 'connect-begin' "$DEST"; then
            found=1
            echo "[$round] 自动连接已发起 $(date '+%T')" | tee -a "$SUMMARY"
            break
        fi
        sleep 5
    done
    if [ "$found" -eq 0 ]; then
        echo "[$round] ❌ 120s 内未发起自动连接（自启等待可能超时）" | tee -a "$SUMMARY"
    fi

    # 5. 再等 75s 让链路展开
    sleep 75
    adb connect $D >/dev/null 2>&1
    adb -s $D shell "cat $LOGDIR/$LF" 2>&1 | tr -d '\r' > "$DEST"

    # 6. 判读
    RST=$(grep -c '蓝牙复位开始' "$DEST")
    DONE=$(grep -c '蓝牙复位稳定期 done' "$DEST")
    CB=$(grep -c 'connect-begin' "$DEST")
    SDF=$(grep -c 'Service discovery failed' "$DEST")
    DIRFAIL=$(grep -c 'RFCOMM direct channel=.* failed' "$DEST")
    DIROK=$(grep -c 'RFCOMM direct channel=.* connected' "$DEST")
    SESS=$(grep -c 'SESSION_ACTIVE' "$DEST")
    FF=$(grep -c 'ANCHOR first-frame' "$DEST")
    VD=$(grep -c '\[verdict\]' "$DEST")
    DEAD=$(grep -c 'action=fail' "$DEST")
    BRING=$(grep 'SESSION_ACTIVE' "$DEST" | grep -oE 'bringUpMs=[0-9]+' | head -1)
    echo "[$round] 复位开始=$RST 稳定期done=$DONE | connect-begin=$CB | SDF=$SDF | direct失败=$DIRFAIL 成功=$DIROK | SESSION=$SESS first-frame=$FF | verdict=$VD 判死=$DEAD $BRING" | tee -a "$SUMMARY"
    grep -E '自启等待|connect-begin|direct channel=.*(connected|failed)|SESSION_ACTIVE|action=fail|action=retry' "$DEST" | tail -12 | cut -c1-150 | tee -a "$SUMMARY"
done

echo "" | tee -a "$SUMMARY"
echo "=== 6 轮复测结束 $(date '+%F %T') ===" | tee -a "$SUMMARY"
