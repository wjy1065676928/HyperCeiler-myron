#!/usr/bin/env python3
"""
把插帧后的视频拆回 SystemUI 能用的 webp 帧序列。

SystemUI 的帧扫描规则（反编译自 MiuiGxzwAnimManager）：

    for (String name : dir.list()) {
        if (name.toLowerCase().endsWith(".webp")) list.add(dir + "/" + name);
    }
    list.sort(new MiuiGxzwAnimManager$3());   // 按 .*_(\\d+)\\.webp 的数字排序

所以：
  1. 只认 .webp，png/mp4 一律跳过
  2. 名字必须以 _<数字> 结尾，且数字要补零对齐，否则 10 会排在 2 前面
  3. 没有帧数上限，120 帧可以

用法：

    # 从带 alpha 的 mov 直接拆
    python extract.py --video fod_video/fod_inbetween.mov --out ./frames120

    # 从无 alpha 的 mp4 + 单独 alpha 遮罩合成
    python extract.py --video rgb.mp4 --alpha alpha.mp4 --out ./frames120

    # 指定目标尺寸
    python extract.py --video in.mov --out ./frames120 --size 720
"""

from __future__ import annotations

import argparse
import os
import shutil
import subprocess
import sys
import tempfile

from PIL import Image

FFMPEG = shutil.which("ffmpeg") or "/f/2/ffmpeg/bin/ffmpeg"


def probe_size(video: str) -> tuple[int, int]:
    out = subprocess.run(
        [FFMPEG.replace("ffmpeg", "ffprobe"), "-v", "error",
         "-select_streams", "v:0", "-show_entries", "stream=width,height",
         "-of", "csv=p=0", video],
        capture_output=True, text=True, check=True,
    ).stdout.strip()
    w, h = out.split(",")[:2]
    return int(w), int(h)


def extract(video: str, out_dir: str, size: int, alpha: str | None) -> None:
    os.makedirs(out_dir, exist_ok=True)

    with tempfile.TemporaryDirectory() as tmp:
        # 统一先拆成 png，alpha 需要单独拼的话在这里做。
        pattern = os.path.join(tmp, "f%05d.png")
        cmd = [FFMPEG, "-y", "-i", video]
        if alpha:
            cmd += ["-i", alpha]
            # alpha 视频当灰度 mask，合并到主视频的 A 通道。
            cmd += ["-filter_complex",
                    "[1:v]format=gray[mask];[0:v][mask]alphamerge[v]",
                    "-map", "[v]"]
        cmd += ["-pix_fmt", "rgba", pattern]

        print("解帧中:", " ".join(cmd))
        subprocess.run(cmd, check=True, capture_output=True)

        frames = sorted(f for f in os.listdir(tmp) if f.endswith(".png"))
        if not frames:
            sys.exit("没解出任何帧，检查输入视频")

        # 数字位数按总帧数决定，保证 10 排在 2 后面。
        width = max(3, len(str(len(frames) - 1)))

        for i, name in enumerate(frames):
            im = Image.open(os.path.join(tmp, name)).convert("RGBA")
            if size and im.size != (size, size):
                im = im.resize((size, size), Image.LANCZOS)
            dst = os.path.join(out_dir, f"fod_{i:0{width}d}.webp")
            im.save(dst, "WEBP", quality=95, method=6)

    print(f"完成：{len(frames)} 帧 -> {out_dir}")
    if len(frames) < 60:
        print("警告：帧数偏少，动画可能很短", file=sys.stderr)


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--video", required=True, help="插帧后的视频")
    ap.add_argument("--out", required=True, help="输出目录")
    ap.add_argument("--size", type=int, default=0, help="缩放到 NxN，默认保持原尺寸")
    ap.add_argument("--alpha", help="单独的 alpha 遮罩视频（主视频无 alpha 时用）")
    args = ap.parse_args()

    if not os.path.isfile(args.video):
        sys.exit(f"找不到视频: {args.video}")

    w, h = probe_size(args.video)
    print(f"输入 {w}x{h}")
    extract(args.video, args.out, args.size, args.alpha)


if __name__ == "__main__":
    main()
