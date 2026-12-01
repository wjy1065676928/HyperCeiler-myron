#!/usr/bin/env python3
"""
把 webp/png 帧序列合成视频，供插帧软件处理。

为什么要专门做这件事：指纹动画 96% 是全透明，边缘还有大量半透明像素。
MP4(H.264) 完全不支持 alpha，直接合成会得到黑边或白边，插完帧再拆回去就废了。
所以这里默认输出带 alpha 的编码：

    prores4444  .mov  剪辑软件通用（PR / 达芬奇 / FCP），体积大
    qtrle       .mov  更老的 QuickTime RLE，兼容性最广
    whitebg     .mp4  白底合成，给只吃 MP4 的软件用（alpha 需另想办法）
    blackbg     .mp4  黑底合成，配合抠像

用法：

    # 默认出 prores + 白底 mp4
    python compose.py --frames ./frames60 --out ./fod_video

    # 只要白底 mp4
    python compose.py --frames ./frames60 --out ./fod_video --formats mp4_white

    # 指定帧率和缩放
    python compose.py --frames ./frames60 --out ./fod_video --fps 60
"""

from __future__ import annotations

import argparse
import glob
import os
import re
import shutil
import subprocess
import sys
import tempfile

FFMPEG = shutil.which("ffmpeg") or "/f/2/ffmpeg/bin/ffmpeg"

FORMATS = {
    "prores4444": dict(ext="mov", args=[
        "-c:v", "prores_ks", "-profile:v", "4444", "-pix_fmt", "yuva444p10le",
        "-vendor", "apl0", "-bits_per_mb", "8000",
    ], alpha=True),
    "qtrle": dict(ext="mov", args=[
        "-c:v", "qtrle", "-pix_fmt", "argb",
    ], alpha=True),
    "mp4_white": dict(ext="mp4", args=[
        "-c:v", "libx264", "-crf", "12", "-preset", "slow", "-pix_fmt", "yuv420p",
    ], alpha=False, bg="white"),
    "mp4_black": dict(ext="mp4", args=[
        "-c:v", "libx264", "-crf", "12", "-preset", "slow", "-pix_fmt", "yuv420p",
    ], alpha=False, bg="black"),
}


def collect(frames_dir: str) -> list[str]:
    """按文件名末尾的数字排序。混着 png/webp 时优先 webp。"""
    files = glob.glob(os.path.join(frames_dir, "*"))
    picked: dict[int, str] = {}
    for f in files:
        if not os.path.isfile(f):
            continue
        ext = os.path.splitext(f)[1].lower()
        if ext not in (".webp", ".png"):
            continue
        m = re.search(r"_(\d+)\.\w+$", os.path.basename(f))
        if not m:
            continue
        idx = int(m.group(1))
        # webp 优先于 png
        if idx not in picked or ext == ".webp":
            picked[idx] = f
    if not picked:
        sys.exit(f"{frames_dir} 里没找到 fod_NN.webp / fod_NN.png")
    return [picked[k] for k in sorted(picked)]


def run(frames_dir: str, out_dir: str, fps: int, fmt: str, size: int) -> None:
    spec = FORMATS[fmt]
    frames = collect(frames_dir)
    os.makedirs(out_dir, exist_ok=True)

    with tempfile.TemporaryDirectory() as tmp:
        # ffmpeg 的 image2 需要连续编号，而源文件序号可能不连续。
        for i, src in enumerate(frames):
            dst = os.path.join(tmp, f"f{i:05d}.png")
            if src.lower().endswith(".png"):
                shutil.copy(src, dst)
            else:
                subprocess.run(
                    [FFMPEG, "-y", "-i", src, "-pix_fmt", "rgba", dst],
                    check=True, capture_output=True,
                )

        vf = []
        if spec.get("bg"):
            # 把透明区域压到纯色底上，否则 mp4 会把 alpha 当黑处理。
            bg = spec["bg"]
            vf.append(
                f"format=rgba,split[a][b];"
                f"[a]drawbox=c={bg}:t=fill[bg];"
                f"[bg][b]overlay=format=auto,format=yuv420p"
            )
        if size:
            vf.insert(0, f"scale={size}:{size}:flags=lanczos")

        dst = os.path.join(out_dir, f"fod_{fps}fps_{fmt}.{spec['ext']}")
        cmd = [FFMPEG, "-y", "-framerate", str(fps), "-i",
               os.path.join(tmp, "f%05d.png")]
        if vf:
            cmd += ["-vf", ",".join(vf)]
        cmd += spec["args"] + [dst]

        print(f"[{fmt}] {len(frames)} 帧 -> {dst}")
        subprocess.run(cmd, check=True, capture_output=True)
        size_mb = os.path.getsize(dst) / 1024 / 1024
        print(f"        {size_mb:.1f} MB, alpha={spec['alpha']}")


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--frames", required=True, help="帧目录（fod_NN.webp/png）")
    ap.add_argument("--out", required=True, help="输出目录")
    ap.add_argument("--fps", type=int, default=60, help="输入帧率，默认 60")
    ap.add_argument("--size", type=int, default=0, help="缩放到 NxN")
    ap.add_argument("--formats", default="prores4444,mp4_white",
                    help=f"逗号分隔，可选: {','.join(FORMATS)}")
    args = ap.parse_args()

    for fmt in [f.strip() for f in args.formats.split(",") if f.strip()]:
        if fmt not in FORMATS:
            sys.exit(f"未知格式 {fmt}，可选: {','.join(FORMATS)}")
        run(args.frames, args.out, args.fps, fmt, args.size)


if __name__ == "__main__":
    main()
