#!/usr/bin/env python3
"""Convert a ColorOS fingerprint-animation APK into HyperOS frame files.

HyperOS does not read the ColorOS overlay directly. The overlay targets
`com.android.systemui` and only overrides `kgd_*` resources, but MIUI's SystemUI has no code that
ever asks for those names — the overlay installs cleanly and changes nothing.

What HyperOS *does* support is a plain directory of .webp frames:

    /data/user_de/0/com.android.systemui/app_fods/<name>/*.webp

read by `MiuiGxzwAnimManager.getRecognizingAnimItem()` when `fod_animation_path` names that
directory. That path is reached through `Context.getDir("fods", 0)`, which lands under
`/data/user_de` and carries an `app_` prefix — hence `app_fods`, not `fods`.

Frame order is decided by `MiuiGxzwAnimManager$3.compare`, which matches `.*_(\\d+)\\.webp` and
compares the captured integer. Names must therefore end in `_<number>.webp`, zero-padded so that
plain integer comparison is enough; this script writes `fod_00.webp` .. `fod_NN.webp`.

Usage:
    python convert.py --apk path/to/theme.apk --out ./frames
    python convert.py --apk theme.apk --out ./frames --fps 60 --size 536
"""

import argparse
import os
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile

try:
    from PIL import Image
except ImportError:
    sys.exit("需要 Pillow：pip install pillow")


# ColorOS ships two cadences. The 30-frame set is what the 30 ms interval on the MIUI side expects.
GROUPS = {
    "30": re.compile(r"kgd_fingerprint_element_(?!60fps)(\d+)\.png$"),
    "60": re.compile(r"kgd_fingerprint_element_60fps_(\d+)\.png$"),
    "fadein": re.compile(r"kgd_osfingerprint_fadein_(\d+)\.png$"),
}


def collect(apk_path, group):
    """Return the entry names of one frame group, ordered by their trailing number."""
    pattern = GROUPS[group]
    found = []
    with zipfile.ZipFile(apk_path) as zf:
        for name in zf.namelist():
            m = pattern.search(name)
            if m:
                found.append((int(m.group(1)), name))
    found.sort()
    return [n for _, n in found]


def convert(apk_path, out_dir, group, size, quality):
    entries = collect(apk_path, group)
    if not entries:
        sys.exit(f"APK 里没有找到 {group} 帧组，可用组: {', '.join(GROUPS)}")

    os.makedirs(out_dir, exist_ok=True)
    # Clear stale frames so a shorter animation cannot leave a longer one's tail behind.
    for old in os.listdir(out_dir):
        if re.fullmatch(r"fod_\d+\.webp", old):
            os.remove(os.path.join(out_dir, old))

    width = len(str(len(entries) - 1))
    with tempfile.TemporaryDirectory() as tmp:
        with zipfile.ZipFile(apk_path) as zf:
            for i, entry in enumerate(entries):
                raw = zf.read(entry)
                frame_path = os.path.join(tmp, "frame.png")
                with open(frame_path, "wb") as f:
                    f.write(raw)
                im = Image.open(frame_path).convert("RGBA")
                if size and im.size != (size, size):
                    im = im.resize((size, size), Image.LANCZOS)
                # Zero-padded so MiuiGxzwAnimManager$3's integer compare keeps the order.
                out = os.path.join(out_dir, f"fod_{i:0{width}d}.webp")
                im.save(out, "WEBP", quality=quality, method=6)
    return len(entries), width


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--apk", required=True, help="ColorOS 指纹动画 APK")
    ap.add_argument("--out", required=True, help="输出目录（将写入 fod_NN.webp）")
    ap.add_argument("--group", default="30", choices=sorted(GROUPS), help="帧组，默认 30（匹配 MIUI 的 30ms 间隔）")
    ap.add_argument("--size", type=int, default=0, help="缩放到 NxN，默认保持原尺寸")
    ap.add_argument("--quality", type=int, default=95, help="webp 质量，默认 95")
    args = ap.parse_args()

    n, width = convert(args.apk, args.out, args.group, args.size, args.quality)
    total = sum(os.path.getsize(os.path.join(args.out, f)) for f in os.listdir(args.out))
    print(f"已转换 {n} 帧到 {args.out}")
    print(f"命名: fod_{'0' * width}.webp ... fod_{n - 1:0{width}d}.webp")
    print(f"总大小: {total / 1048576:.2f} MB")


if __name__ == "__main__":
    main()
