#!/usr/bin/env python3
"""vc338 产物硬核查（§⑦）：sha256 / 字节 / 条目 / 签名 / badging / zipalign / dex 正负断言 / native 指纹。

用法：python scripts/verify_vc338_artifact.py <apk 路径>
只读。退出码 0 = ALL PASS。
"""
from __future__ import annotations

import hashlib
import re
import subprocess
import sys
import zipfile
from pathlib import Path

SDK = Path("C:/Users/87878/AppData/Local/Android/Sdk/build-tools/36.0.0")
V337 = Path("apks/DiPlay-1.7.5-vc337-cluster1-vc337.apk")

NATIVE_EXPECT = {
    "lib/armeabi-v7a/liblwip_ncm_relay.so": ("2d10c004157499a3", 113408),
    "lib/arm64-v8a/liblwip_ncm_relay.so": ("c2222041dcb890cb", 154176),
    "lib/armeabi-v7a/libusb_host_compat.so": ("f41f28c8ab7a0d9a", 5344),
    "lib/arm64-v8a/libusb_host_compat.so": ("c736bc1e596b8418", 7104),
    "lib/armeabi-v7a/libxcertplay_opus.so": ("49998a2b86cb8c82", 303964),
    "lib/arm64-v8a/libxcertplay_opus.so": ("1dc8432dff5a64e1", 373720),
}

DEX_POSITIVE = [
    "hotspot recovery start source=",
    "hotspot recovery skip source=",
    "hotspot recovery abort source=",
    "hotspot exec skip who=",
    "hotspot snapshot tag=",
    "进入系统 WLAN 设置可能中断当前车机热点",
]
DEX_NEGATIVE = ["1.7.5-vc337", "staSsid="]

results: list[tuple[bool, str, str]] = []


def check(ok: bool, name: str, detail: str = "") -> None:
    results.append((ok, name, detail))


def main(apk_path: str) -> int:
    apk = Path(apk_path)
    if not apk.is_file():
        print(f"[artifact] APK 不存在: {apk}")
        return 2
    data = apk.read_bytes()
    check(data[:2] == b"PK", "zip 魔数")
    print(f"[artifact] file={apk}")
    print(f"[artifact] bytes={len(data):,}  sha256={hashlib.sha256(data).hexdigest()}")

    z = zipfile.ZipFile(apk)
    names = z.namelist()
    check(len(names) == 228, "条目数 == 228", f"{len(names)}")

    dex = z.read("classes.dex")
    check(True, "classes.dex 尺寸", f"{len(dex):,} B（vc337 8,164,048 B，增量 {len(dex) - 8164048:+,} B）")
    check(len(dex) - 8164048 < 20480, "dex 增量 < 20KB", f"{len(dex) - 8164048:+,} B")

    for s in DEX_POSITIVE:
        hit = s.encode("utf-8") in dex
        check(hit, f"dex 正: {s}")
    for s in DEX_NEGATIVE:
        hit = s.encode("utf-8") in dex
        check(not hit, f"dex 负: {s} == 0")

    # 脱敏增量口径：`ssid=` 在 dex 里绝大多数是既有 `bssid=` 的子串，故与 vc337 比"零增"而不是"必须为 0"。
    base_ssid = 0
    if V337.is_file():
        base_dex = zipfile.ZipFile(V337).read("classes.dex")
        base_ssid = len(re.findall(rb"(?<!b)ssid=", base_dex))
    now_ssid = len(re.findall(rb"(?<!b)ssid=", dex))
    check(now_ssid <= base_ssid, "dex 负: 独立 ssid= 相对 vc337 零增",
          f"vc337={base_ssid} vc338={now_ssid}")

    for entry, (fp, size) in NATIVE_EXPECT.items():
        try:
            blob = z.read(entry)
        except KeyError:
            check(False, f"native 缺条目 {entry}")
            continue
        got = hashlib.sha256(blob).hexdigest()[:16]
        check(got == fp and len(blob) == size, f"native {entry}", f"{got} {len(blob)}")

    # 签名
    apksigner = SDK / "apksigner.bat"
    if apksigner.is_file():
        out = subprocess.run(
            [str(apksigner), "verify", "--print-certs", str(apk)],
            capture_output=True, text=True, encoding="utf-8", errors="replace",
        ).stdout
        m = re.search(r"SHA-256 digest: ([0-9a-f]+)", out)
        digest = m.group(1) if m else "?"
        check(digest.startswith("21703b44"), "debug key 21703b44…", digest[:16])
    else:
        check(False, "apksigner 缺失")

    # badging
    aapt = SDK / "aapt2.exe"
    if not aapt.is_file():
        aapt = SDK / "aapt.exe"
    if aapt.is_file():
        out = subprocess.run(
            [str(aapt), "dump", "badging", str(apk)],
            capture_output=True, text=True, encoding="utf-8", errors="replace",
        ).stdout
        ok_vc = "versionCode='338'" in out
        ok_vn = "versionName='1.7.5-vc338'" in out
        ok_min = ("minSdkVersion:'16'" in out) or ("sdkVersion:'16'" in out)
        ok_tgt = "targetSdkVersion:'34'" in out
        check(ok_vc and ok_vn and ok_min and ok_tgt, "badging vc338/1.7.5-vc338/16/34",
              f"vc={ok_vc} vn={ok_vn} min={ok_min} tgt={ok_tgt}")
    else:
        check(False, "aapt2/aapt 缺失")

    # zipalign
    za = SDK / "zipalign.exe"
    if za.is_file():
        r = subprocess.run([str(za), "-c", "-v", "4", str(apk)],
                           capture_output=True, text=True, encoding="utf-8", errors="replace")
        check(r.returncode == 0, "zipalign -c 4", f"exit={r.returncode}")
    else:
        check(False, "zipalign 缺失")

    # Manifest / META-INF 字节数
    for e in ("AndroidManifest.xml",):
        check(True, f"{e} 字节", f"{z.getinfo(e).file_size:,}")

    fails = [r for r in results if not r[0]]
    print(f"\n{'结果':<6}{'项':<46}明细")
    for ok, name, detail in results:
        print(f"{'PASS' if ok else 'FAIL':<6}{name:<46}{detail}")
    print(f"\n合计 {len(results)} 项，FAIL {len(fails)}")
    return 0 if not fails else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1] if len(sys.argv) > 1 else "apks/DiPlay-1.7.5-vc338-cluster1-vc338.apk"))
