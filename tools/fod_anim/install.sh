#!/usr/bin/env bash
# Install a converted fingerprint animation onto a HyperOS device.
#
# Prerequisites: rooted device with adb, frames already converted by convert.py.
#
# The destination is /data/user_de/0/com.android.systemui/app_fods/<name>, not the CE storage
# equivalent. `Context.getDir` resolves under /data/user_de for this app and the framework prefixes
# the directory name with `app_`, so a directory hand-made at /data/user_0/.../fods/ is never the one
# the launcher reads. Ownership must match SystemUI's runtime UID (not `system`), and the SELinux
# category must match too, or listFiles() returns null and the launcher silently falls back to its
# built-in animation.
#
# Usage: ./install.sh <frames_dir> [name]

set -euo pipefail

FRAMES_DIR="${1:?用法: ./install.sh <frames_dir> [name]}"
NAME="${2:-keqing}"
SYSUI_PKG="com.android.systemui"

ADB="${ADB:-adb}"
SU="$ADB shell su -c"

say() { printf '  %s\n' "$*"; }

echo "==> 读取 SystemUI UID"
UID_GID=$($SU "stat -c '%u:%g' /data/user_de/0/$SYSUI_PKG" | tr -d '\r')
say "uid:gid = $UID_GID"

echo "==> 推送帧文件"
REMOTE_TMP="/data/local/tmp/fod_frames_$$"
$SU "rm -rf $REMOTE_TMP" >/dev/null
$ADB push "$FRAMES_DIR" "$REMOTE_TMP" >/dev/null
COUNT=$($SU "ls $REMOTE_TMP/*.webp 2>/dev/null | wc -l" | tr -d '\r')
if [ "$COUNT" -eq 0 ]; then
    echo "错误: $FRAMES_DIR 里没有 .webp 文件" >&2
    exit 1
fi
say "帧数: $COUNT"

echo "==> 安装到 app_fods/$NAME"
DEST="/data/user_de/0/$SYSUI_PKG/app_fods/$NAME"
$SU "mkdir -p $DEST"
$SU "rm -f $DEST/*.webp" >/dev/null
$SU "cp $REMOTE_TMP/*.webp $DEST/"
# Ownership, permissions and SELinux label all have to match what SystemUI itself would create.
$SU "chown -R $UID_GID $DEST"
$SU "chmod 700 $DEST"
$SU "chmod 600 $DEST/*.webp"
$SU "chcon -R u:object_r:app_data_file:s0:c512,c768 $DEST"
$SU "rm -rf $REMOTE_TMP" >/dev/null
say "已安装"

echo "==> 写入设置"
# fod_animation_path is split on '/' and must yield exactly two parts; part 1 is the directory name.
$SU "settings --user 0 put system fod_animation_enabled 1"
$SU "settings --user 0 put system fod_animation_path 1/$NAME"
$SU "settings --user 0 put system fod_animation_type 10"
$SU "settings --user 0 put system is_theme_fod_animation 1"
say "fod_animation_path = 1/$NAME"

echo "==> 重启 SystemUI"
$SU "killall $SYSUI_PKG" || true

cat <<EOF

完成。锁屏后点亮屏幕即可看到效果。

验证：
  adb logcat -c && adb logcat | grep -E 'getRecognizingAnimItem|MiuiGxzwFrameAnimation: draw'
  应看到 "mThemeFodAnim = true"；
  若 draw 的 res 仍是 2131xxxxx（资源 ID）而不是路径，说明帧没被读到，
  检查 app_fods/$NAME 的属主、SELinux 类别和文件名后缀。

回滚：
  adb shell su -c 'settings --user 0 delete system fod_animation_path'
  adb shell su -c 'settings --user 0 put system is_theme_fod_animation 0'
  adb shell su -c 'killall $SYSUI_PKG'
EOF
