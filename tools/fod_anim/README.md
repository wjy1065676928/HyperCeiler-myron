# ColorOS 指纹动画移植到 HyperOS

把 ColorOS 的指纹解锁动画（主题包 APK）转成 HyperOS 能播放的格式。

## 为什么不能直接装安装包

ColorOS 的指纹动画包是个 RRO：

```
package: com.android.systemui.overlay.fingerprint.anim.keqing
overlay: targetPackage='com.android.systemui' priority='1000'
```

它覆盖 `com.android.systemui` 里一批 `kgd_*` 资源（`kgd_fingerprint_element_0..29`、
`kgd_fingerprint_element_60fps_0..59`、`kgd_osfingerprint_fadein_0..24`）。

问题是 HyperOS 的 SystemUI 里**一个 `kgd_` 字符串都没有**（DexSQL 查 `strings` 表命中 0）。
包能装上，overlay 也能生效，但没有任何代码会去读这些资源名，所以画面毫无变化。

## HyperOS 自己的机制

小米的指纹动画由 SystemUI 的 `com.miui.keyguard.biometrics.fod` 包负责：

| 类 | 作用 |
|---|---|
| `MiuiGxzwAnimManager` | 决定用哪套动画 |
| `MiuiGxzwAnimItemTheme` | 自定义动画项，`anim_paths` 是帧数组 |
| `MiuiGxzwFrameAnimation` | 逐帧解码绘制 |
| `MiuiGxzwAnimRes` | `(帧间隔, 是否循环, 资源数组)` |

关键是 `MiuiGxzwAnimManager.getRecognizingAnimItem()`：

```java
if (mThemeFodAnim && mThemeAnimItem != null) return mThemeAnimItem;   // 自定义

mFodAnimPath = Settings.System.getStringForUser(cr, "fod_animation_path", userId);
if (!isEmpty(mFodAnimPath)) {
    String[] parts = mFodAnimPath.split("/");
    if (parts.length == 2) {
        File dir = new File(context.getDir("fods", 0), parts[1]);
        if (dir.exists()) {
            for (String f : dir.list())
                if (f.toLowerCase().endsWith(".webp")) list.add(dir + "/" + f);
            // 目录不存在时：mkdirs() + copyAnim()，也就是去 provider 拿
        }
    }
}
list.sort(comparator);
if (list.size() > 0) {
    MiuiGxzwAnimItemTheme.anim_paths = list.toArray();
    mThemeAnimItem = new MiuiGxzwAnimItemTheme();
    return mThemeAnimItem;
}
return mAnimItemMap.get(10);   // 回退到内置动画
```

两点结论：

- **帧格式是 `.webp`**，一个目录里的平铺文件，不是图集也不是 animated webp
- **排序靠文件名里的数字**：`MiuiGxzwAnimManager$3.compare` 用正则 `.*_(\d+)\.webp`
  抓数字再比大小，所以必须补零

## 三个坑

**1. 目录在 `/data/user_de`，不在 `/data/user_0`**

`Context.getDir("fods", 0)` 对这个 app 解析到 device-encrypted 存储，并且框架会给目录名加
`app_` 前缀：

```
正确: /data/user_de/0/com.android.systemui/app_fods/<name>/
错误: /data/user/0/com.android.systemui/fods/<name>/
```

放错位置的现象很有迷惑性：目录存在、文件也在、权限也给了，但 `listFiles()` 返回空，
日志里只看到回退到内置动画。

**2. 属主必须是 SystemUI 的运行 UID，不是 `system`**

```bash
uid:gid=$(adb shell su -c "stat -c '%u:%g' /data/user_de/0/com.android.systemui")
```

本次设备上是 `10231:10231`。写成 `system:system` 会读不到。

**3. SELinux 类别要匹配**

SystemUI 跑在 `u:r:platform_app:s0:c512,c768`，目录没有 `c512,c768` 类别就访问不了：

```bash
chcon -R u:object_r:app_data_file:s0:c512,c768 <目录>
```

## 用法

```bash
# 1. 转换（默认取 30 帧组，匹配 MIUI 的 30ms 帧间隔）
python convert.py --apk "刻晴-1.0.apk" --out ./frames

# 2. 安装
./install.sh ./frames keqing
```

脚本会处理 UID、权限、SELinux、设置项和 SystemUI 重启。

## 参数对照

| ColorOS 资源 | 帧数 | 用途 |
|---|---|---|
| `kgd_fingerprint_element_*` | 30 | 主序列，`--group 30` |
| `kgd_fingerprint_element_60fps_*` | 60 | 高刷版，`--group 60` |
| `kgd_osfingerprint_fadein_*` | 25 | 淡入序列，`--group fadein` |

`MiuiGxzwAnimItemTheme.generalNormalRecognizing()` 里写的是 `frameInterval = 0x10`（16ms），
但 `getRecognizingAnimArgs` 的默认值是 `0x1e`（30ms）。两者都在用，30 帧组是更稳的选择。

## 相关设置项

```bash
settings --user 0 put system fod_animation_enabled 1
settings --user 0 put system fod_animation_path 1/<name>    # 按 / 分割必须正好两段
settings --user 0 put system fod_animation_type 10
settings --user 0 put system is_theme_fod_animation 1
```

## 验证

```bash
adb logcat -c
# 锁屏再点亮
adb logcat | grep -E "getRecognizingAnimItem|MiuiGxzwFrameAnimation: draw"
```

看的两个点：

- `mThemeFodAnim = true` — 自定义动画分支已开启
- `draw: res = /data/user_de/.../fod_00.webp` — 用的是路径。若仍是 `res = 2131xxxxxx`，
  那是资源 ID，说明帧没读到，回去看上面三个坑

## 回滚

```bash
adb shell su -c 'settings --user 0 delete system fod_animation_path'
adb shell su -c 'settings --user 0 put system is_theme_fod_animation 0'
adb shell su -c 'killall com.android.systemui'
```
