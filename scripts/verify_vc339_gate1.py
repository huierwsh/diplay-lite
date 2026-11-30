#!/usr/bin/env python3
"""vc339（UI-338-01 + UI-309-04）门① 专项取证核验。

用户 11-29 23:37 裁定：方案 A（渲染层分流）/ 按钮换「查看热点信息」/ 提示阈值统一 20s /
不做抛点 AP 宽限；**本版只改码不出包**，故本脚本只做静态断言，不含产物核验。

只读，不改任何文件。退出码 0 = ALL PASS，1 = 有 FAIL。
"""
from __future__ import annotations

import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "diplay-lite/app/src/main/java/com/shilapi/diplay/lite"
MAIN = APP / "MainActivity.kt"
JUMPS = APP / "SystemSettingsJumps.kt"
STATE = APP / "LiteState.kt"
SINK_REL = "diplay-lite/shared/src/main/java/com/shilapi/xcertplay/media/AndroidMediaSink.kt"
SINK = ROOT / SINK_REL
GRADLE = ROOT / "diplay-lite/app/build.gradle.kts"
BASE = "9bbbcbd"  # vc338 源码基线

results: list[tuple[bool, str, str]] = []


def check(ok: bool, name: str, detail: str = "") -> None:
    results.append((bool(ok), name, detail))


def read(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="replace")


def read_base(rel: str) -> str:
    return subprocess.check_output(
        ["git", "show", f"{BASE}:{rel}"],
        cwd=str(ROOT), text=True, encoding="utf-8", errors="replace",
    )


def brace_block(text: str, header_pat: str) -> str | None:
    m = re.search(header_pat, text)
    if not m:
        return None
    start = m.start()
    i = text.find("{", m.end() - 1)
    if i < 0:
        return None
    depth = 0
    while i < len(text):
        if text[i] == "{":
            depth += 1
        elif text[i] == "}":
            depth -= 1
            if depth == 0:
                return text[start:i + 1]
        i += 1
    return None


main = read(MAIN)
jumps = read(JUMPS)
gradle = read(GRADLE)
rel = "diplay-lite/app/src/main/java/com/shilapi/diplay/lite/"

# ---------- 1. 版本自检 ----------
m_code = re.search(r"^[ \t]*versionCode[ \t]*=[ \t]*(\d+)", gradle, re.MULTILINE)
m_name = re.search(r'^[ \t]*versionName[ \t]*=[ \t]*"([^"]+)"', gradle, re.MULTILINE)
code = int(m_code.group(1)) if m_code else -1
name = m_name.group(1) if m_name else ""
check(code == 339, "① versionCode == 339", f"实际 {code}")
check(name == "1.7.6-vc339", "② versionName == 1.7.6-vc339", f"实际 {name}")
m_vc = re.search(r"-vc(\d+)$", name)
check(bool(m_vc) and int(m_vc.group(1)) == code, "③ vcN == versionCode", f"{name} / {code}")
check(re.fullmatch(r"\d+\.\d+\.\d+-vc\d+", name) is not None, "④ 版本格式 a.b.c-vcN", name)

# ---------- 2. UI-338-01 文案与分支 ----------
check(main.count("检查iPhone是否连上车机热点") >= 1, "⑤ 标题串「检查iPhone是否连上车机热点」存在")
check('"wait-phone", "wait-hint" -> "检查iPhone是否连上车机热点"' in main, "⑥ 标题按分支取值")
check('hotspotJumpButton.text = if (waitPhone) "查看热点信息" else "去打开热点"' in main,
      "⑦ 按钮按 AP 状态换文案（查看热点信息 / 去打开热点）")
check(main.count("hotspotJumpShowsInfo") == 3, "⑧ hotspotJumpShowsInfo 用满三处（声明/分发/赋值）",
      f"实际 {main.count('hotspotJumpShowsInfo')}")
check("if (hotspotJumpShowsInfo) {" in main and "SystemSettingsJumps.showHotspotInfo(this@MainActivity)" in main,
      "⑨ 点击按 hotspotJumpShowsInfo 分发到 showHotspotInfo")
check("val waitPhone = hotspotWaiting && apRaw == hotspotApEnabledState" in main,
      "⑩ waitPhone 判据 = S-26 且 AP==13")
check("if (hotspotWaiting) hotspotApRawCached(nowElapsed) else null" in main,
      "⑪ AP 探测只在 S-26 期间调用（其余时刻不反射）")
check("private fun hotspotApRawCached" in main and "hotspotApProbeMs" in main,
      "⑫ AP 探测带 1s 缓存")
# 未知（null）必须落回 hotspot-off 支
check("apRaw == hotspotApEnabledState" in main and "apEnabled" not in main,
      "⑬ null 不落 wait-phone（严格 ==13 才切支）")

# ---------- 3. UI-309-04 阈值与范围 ----------
check("waitedSeconds >= 15L" not in main, "⑭ 旧 15s 阈值已清除")
check(main.count("waitedSeconds >= 20L") == 3, "⑮ 20s 阈值三处（后缀/等待卡/重试钮）",
      f"实际 {main.count('waitedSeconds >= 20L')}")
wireless = brace_block(main, r"val waitHint = !failed")
check(wireless is not None and "S08" in main and "S09" in main and "S10" in main,
      "⑯ 等待卡只认无线三码 S-08/S-09/S-10")
usb_guard = "S23" in (wireless or "") or "S24" in (wireless or "") or "S25" in (wireless or "")
check(not usb_guard, "⑰ USB 码（S-23/S-24/S-25）未进等待卡判据")
check("coarse == LiteState.CoarseState.C2" in (wireless or ""), "⑱ 等待卡限定 C-2")
check("errorTextView.maxLines" in main, "⑲ 等待卡正文放宽到 4 行")
check('else -> displayText' in main, "⑳ 卡片正文走 displayText（含已等待 N 秒）")
check("本机热点已开启，iPhone 还没连上…（不要为此改系统 WLAN）" in main,
      "㉑ wait-phone 正文＝定稿单句（含省略号与括号）")
check("请确认 iPhone 的 Wi-Fi" not in main, "㉒ 长句已删（会被卡面 maxLines 截断）")

# ---------- 4. 刷新短路（否则卡面不切支） ----------
check("cardBranch != shownCardBranch" in main, "㉓ cardBranch 纳入刷新短路")
check("val prevCardBranch = shownCardBranch" in main, "㉔ 分支切换留痕前取旧值")
check("热点提示分支=" in main, "㉕ 分支切换有日志锚点")

# ---------- 5. 秒数起算点 ----------
check("statusCode == LiteState.UiStateCode.S26 || shownStatusCode == LiteState.UiStateCode.S26" in main,
      "㉖ 进出 S-26 各重置秒数起算点")
check("shownStatusCode = statusCode" in main, "㉗ 细状态哨兵已更新")

# ---------- 6. showHotspotInfo 安全面 ----------
block = brace_block(jumps, r"fun showHotspotInfo\(activity: Activity\)")
check(block is not None, "㉘ showHotspotInfo 存在")
block = block or ""
check("startActivity" not in block, "㉙ showHotspotInfo 不跳任何系统设置")
check("ssid" in block and "password" in block, "㉚ showHotspotInfo 展示热点名与密码")
log_lines = [ln for ln in jumps.splitlines() if "LiteLog.log" in ln]
leak = [ln for ln in log_lines if ("ssid" in ln.lower() or "password" in ln.lower()
                                   or "$ssid" in ln or "$password" in ln)]
check(not leak, "㉛ 热点凭据不进日志", "; ".join(leak)[:120])
check("不要为了排查去改本机的系统 WLAN 设置" in block, "㉜ 弹窗内明示「不要改系统 WLAN」")

# ---------- 7. 红线：判据不回到文案匹配 ----------
check("statusText.contains(" not in main, "㉝ G-6 红线：renderState 无文案 contains 判据")
check("shownCardBranch" in main and "statusCode == LiteState.UiStateCode.S26" in main,
      "㉞ 分支仍以编号判据（S-26）")

# ---------- 8. 不动的东西 ----------
try:
    numstat = subprocess.check_output(
        ["git", "diff", "--numstat", "--", "diplay-lite/shared/src/main/java/com/shilapi/diplay/orchestration/CarPlayController.kt"],
        cwd=str(ROOT), text=True,
    ).strip()
except subprocess.CalledProcessError:
    numstat = "ERR"
check(numstat == "", "㉟ CarPlayController 零改动（判死窗口/超时/编号一律未动）", f"numstat={numstat!r}")

state_now = read(STATE)
state_base = read_base(rel + "LiteState.kt")
check(state_now == state_base, "㊱ LiteState 零改动（未新增 S 编号）")

base_jumps = read_base(rel + "SystemSettingsJumps.kt")
for fn, pat in (
    ("openWifiSettings", r"fun openWifiSettings\(activity: Activity\)"),
    ("openHotspotSettings", r"fun openHotspotSettings\(activity: Activity\)"),
):
    now_b = brace_block(jumps, pat)
    old_b = brace_block(base_jumps, pat)
    check(now_b is not None and now_b == old_b, f"㊲ {fn} 与 vc338 逐字相同")

base_main = read_base(rel + "MainActivity.kt")
check(main.count("Thread(") == base_main.count("Thread("),
      "㊳ app 层未新增线程（Thread( 计数不变）",
      f"{main.count('Thread(')} vs {base_main.count('Thread(')}")
check("SystemClock.sleep" not in main or main.count("SystemClock.sleep") == base_main.count("SystemClock.sleep"),
      "㊴ 未新增阻塞 sleep")
check(main.count("CarHotspotStatus.rawState") == 1, "㊵ 反射读 AP 只有一处调用点",
      f"实际 {main.count('CarHotspotStatus.rawState')}")

# ---------- vc339 追加（用户 11-30 01:17 提出 80 → 01:48 裁定取消）：缺省恒 100 ----------
CFG = APP / "LiteConfig.kt"
cfg = read(CFG)
check("val videoScalePercent: Int = 100," in cfg, "㊶ videoScalePercent data class 缺省 100（降分辨率已取消）")
check('prefs.getInt("video_scale_percent", 100)' in cfg,
      "㊷ load 的 prefs 缺省 100（两处同步，防只改一处）")
check('getInt("video_scale_percent", 80)' not in cfg, "㊸ 无残留的 80 缺省")
check("putInt(\"video_scale_percent\", config.videoScalePercent)" in cfg, "㊹ 保存路径未动（仍写当前值）")

# ---------- vc339 追加（用户 11-30 09:58 选项 A）：VID-336-01 ② 硬解路径也落真名 ----------
sink = read(SINK)
sink_base = read_base(SINK_REL)
check("attempt.name = defaultDecoderNameFor(mime)" in sink,
      "㊺ 默认硬解路径按清单取名（API16/17 不再恒 unknown）")
check("attempt.name = null" not in sink, "㊻ 默认路径已无硬置 null 的残留")
check(sink.count("decoderNamesFor(mime).firstOrNull()") == 1,
      "㊼ 取名复用 decoderNamesFor 首个匹配（与 createDecoderByType 同序，非首次软解）",
      f"实际 {sink.count('decoderNamesFor(mime).firstOrNull()')}")
check('attempt.nameSrc = if (attempt.name != null) "inferred" else null' in sink,
      "㊽ 默认路径名字来源标 inferred（推断名不得当实测组件名）")
check(sink.count('attempt.nameSrc = "exact"') == 2,
      "㊾ 软解两条路径（API21+ / API16 探测）标 exact",
      f"实际 {sink.count('attempt.nameSrc = \"exact\"')}")
check("decoder=$name decoderSrc=$src" in sink, "㊿ decoder= 行带 decoderSrc 字段")
check(sink.count("createByCodecName(") == sink_base.count("createByCodecName("),
      "⑤① 未新增按名字建解码器（仍按 mime 建流，防 T32 原生崩）",
      f"{sink.count('createByCodecName(')} vs {sink_base.count('createByCodecName(')}")
check("MediaCodecList(" not in sink.split("private fun defaultDecoderNameFor")[1].split("}")[0],
      "⑤② 取名 helper 不直连 MediaCodecList（API16 走 codecProbe 反射清单）")

# ---------- 输出 ----------
failed = 0
for ok, nm, dt in results:
    print(f"[{'PASS' if ok else 'FAIL'}] {nm}" + (f"  ({dt})" if (dt and not ok) else ""))
    if not ok:
        failed += 1
print(f"\n合计 {len(results)} 项，PASS {len(results) - failed}，FAIL {failed}")
sys.exit(0 if failed == 0 else 1)
