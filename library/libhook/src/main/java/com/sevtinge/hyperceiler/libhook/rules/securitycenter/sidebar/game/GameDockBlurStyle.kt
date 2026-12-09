/*
 * This file is part of HyperCeiler.
 *
 * HyperCeiler is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 *
 * Copyright (C) 2023-2026 HyperCeiler Contributions
 */
package com.sevtinge.hyperceiler.libhook.rules.securitycenter.sidebar.game

import android.graphics.Color
import android.util.Log
import android.view.View
import com.sevtinge.hyperceiler.common.utils.PrefsBridge
import com.sevtinge.hyperceiler.libhook.base.BaseHook
import io.github.lingqiqi5211.ezhooktool.xposed.common.HookParam
import io.github.lingqiqi5211.ezhooktool.xposed.java.IMethodHook
import java.lang.reflect.Modifier

/**
 * 游戏侧边栏毛玻璃「模糊样式」的两套实现，由用户切换。
 *
 * 【为什么需要两套】
 * 实测（logcat + 设备 APK 反编译）确认：官方「全部小窗应用」和游戏侧边栏
 * 走的是两套完全不同的模糊参数，差得很远：
 *
 *   官方全部小窗应用（Lvr/x;->b(view)）
 *       qq.g.a(view, 100)        -> 100dp 转 px（2.625 密度下 = 262px）
 *       qq.m.K(view, 0)          -> setMiViewBlurMode(0)
 *       qq.m.r(view, 2)          -> setMiBackgroundBlurMode(2)
 *       blend: Point(0xFF919191, 107), Point(0xFFCCFA00, 106)
 *
 *   游戏侧边栏（com.miui.common.utils.n.l）
 *       setMiBackgroundBlurRadius(50)   -> 50px，比官方小 5.24 倍
 *       setMiViewBlurMode(1)            -> 与官方相反
 *       setMiBackgroundBlurMode(1)      -> 与官方不同
 *       blend: Point(0xD1252525, 3), Point(0xFF8C8C8C, 15)
 *
 * 【两套样式】
 *   CUSTOM   与官方同构的双色结构，但两档颜色可由用户分别指定：
 *            默认值就是官方原色（0xFF919191 / 0xFFCCFA00，权重 107/106），
 *            所以未调整时与「官方」逐位相同；用户可改两档颜色与统一的不透明度。
 *            半径与模糊模式维持原生 50 / 1 / 1（不做结构替换）。
 *   OFFICIAL 完全照搬官方（半径 100dp、双色原值、权重 107/106）。
 */
enum class DockBlurStyle(val key: String) {
    CUSTOM("custom"),
    OFFICIAL("official");

    companion object {
        private const val PREF_KEY = "prefs_key_security_center_game_dock_blur_style_mode"

        fun current(): DockBlurStyle {
            val v = try {
                PrefsBridge.getString(PREF_KEY, CUSTOM.key)
            } catch (t: Throwable) {
                CUSTOM.key
            }
            return entries.firstOrNull { it.key == v } ?: CUSTOM
        }
    }
}

object GameDockBlurStyle {

    private const val TAG = "HyperCeiler.GameDockBlur"

    /** 官方「全部小窗应用」用的模糊半径，单位 dp（Lvr/x;->b 里 const/16 0x64 = 100） */
    private const val OFFICIAL_RADIUS_DP = 100f

    /**
     * 官方 ViewBlurMode（qq.m.K 第二段传 0）。
     *
     * 【不要下发这个值】实测把它设成 0 会让面板变成全透明。
     * 保留仅作记录：官方只在它自己的窗口环境下用 0，
     * 游戏侧边栏是独立悬浮窗，必须保持原生 1。
     */
    @Suppress("unused")
    private const val OFFICIAL_VIEW_BLUR_MODE = 0

    /**
     * 官方 BackgroundBlurMode（qq.m.r 第二段传 2）。
     *
     * 【不要下发这个值】同上，它和 ViewBlurMode=0 是配套的，
     * 单独改或一起改都会破坏侧边栏原有的模糊链路。
     */
    @Suppress("unused")
    private const val OFFICIAL_BG_BLUR_MODE = 2

    /** 原生游戏侧边栏半径，单位 px（n.l 内部写死 50） */
    private const val NATIVE_RADIUS_PX = 50

    /** 自定义色调的偏好 key，与设置页 ColorPickerPreference 对应 */
    /** 自定义色调 1 的偏好 key（对应官方第一档 0xFF919191），与设置页 ColorPickerPreference 对应 */
    private const val PREF_TINT_COLOR = "prefs_key_security_center_game_dock_blur_tint_color"

    /** 自定义色调 2 的偏好 key（对应官方第二档 0xFFCCFA00） */
    private const val PREF_TINT_COLOR2 = "prefs_key_security_center_game_dock_blur_tint_color2"

    /** 自定义色调不透明度的偏好 key，与设置页 SeekBarPreferenceCompat 对应 */
    private const val PREF_TINT_ALPHA = "prefs_key_security_center_game_dock_blur_tint_alpha"

    /** 不透明度默认值：官方两档都是不透明（0xFF=255），自定义以此为空档基准 */
    private const val DEFAULT_ALPHA = 255

    /** 已 hook 过的 Method，避免重复创建 hook */
    private val hooked = java.util.Collections.synchronizedSet(HashSet<String>())

    /** 当前样式名，仅用于日志 */
    fun currentStyle(): String = DockBlurStyle.current().key

    /** 当前是否启用官方结构 */
    private fun official(): Boolean = DockBlurStyle.current() == DockBlurStyle.OFFICIAL

    /**
     * 安装模糊参数 hook。
     *
     * 收口点选在 View 上的三个 setMi*，因为所有路径（n.l / qq.m / TurboLayout 直接调）
     * 最终都会落到这里，一次到位，不用分别 hook 各个封装。
     *
     * @param inTarget 判定某个 View 是否属于游戏侧边栏，由调用方提供
     * @param isNight  判定当前是否深色模式
     */
    fun install(
        inTarget: (View) -> Boolean,
        isNight: (View) -> Boolean
    ) {
        hookSetter("setMiBackgroundBlurRadius", inTarget, isNight) { v, args ->
            if (!official()) return@hookSetter null
            val orig = args.getOrNull(0) as? Int ?: return@hookSetter null
            if (orig != NATIVE_RADIUS_PX) return@hookSetter null
            val px = dpToPx(v, OFFICIAL_RADIUS_DP)
            Log.i(TAG, "radius $orig -> $px id=${idName(v)} cls=${v.javaClass.simpleName}")
            arrayOf<Any?>(px)
        }

        // 注意：这里刻意**不碰** setMiViewBlurMode / setMiBackgroundBlurMode。
        //
        // 官方 Lvr/x;->b 里确实把 ViewBlurMode 改成 0、BackgroundBlurMode 改成 2，
        // 但那是配合它自己的窗口环境（背景模糊走窗口层）。
        // 游戏侧边栏是独立悬浮窗，模糊依赖 n.l() 里的
        //   setPassWindowBlurEnabled(true) + setMiViewBlurMode(1) + BgBlurMode(1)
        // 这套组合。一旦把 ViewBlurMode 改成 0，View 自模糊被关闭，
        // 窗口层又没接力上，面板就会直接变成全透明——这是实测到的现象。
        //
        // 所以「官方结构」只对齐半径（50px -> 100dp），模糊模式保持原生值。
    }

    /**
     * 通用 setter hook。
     *
     * 用 BaseHook.hookMethod 而不是 findAndHookMethod，因为这些 setMi* 是
     * 隐藏 API，只能拿到 Method 直接挂。同时遍历 View 与 ViewGroup，
     * 因为不同系统版本声明的位置不一样。
     */
    private inline fun hookSetter(
        name: String,
        crossinline inTarget: (View) -> Boolean,
        crossinline isNight: (View) -> Boolean,
        crossinline rewrite: (View, List<Any?>) -> Array<Any?>?
    ) {
        for (clsName in listOf("android.view.View", "android.view.ViewGroup")) {
            val cls = try {
                Class.forName(clsName)
            } catch (t: Throwable) {
                continue
            }
            for (m in cls.declaredMethods) {
                if (m.name != name) continue
                if (Modifier.isStatic(m.modifiers)) continue
                if (!hooked.add("$clsName#$name${m.parameterTypes.joinToString()}")) continue
                try {
                    m.isAccessible = true
                    BaseHook.hookMethod(m, object : IMethodHook {
                        override fun before(param: HookParam) {
                            try {
                                val v = param.thisObject as? View ?: return
                                if (isNight(v)) return
                                if (!inTarget(v)) return
                                val orig = param.args?.toList() ?: return
                                val next = rewrite(v, orig) ?: return
                                // HookParam.args 是数组，原地写回每个元素
                                val target = param.args ?: return
                                if (next.size != target.size) return
                                for (i in next.indices) target[i] = next[i]
                            } catch (t: Throwable) {
                                Log.w(TAG, "rewrite $name fail: $t")
                            }
                        }
                    })
                    Log.i(TAG, "hooked $clsName#$name")
                } catch (t: Throwable) {
                    Log.w(TAG, "hook $clsName#$name fail: $t")
                }
            }
        }
    }

    /**
     * 官方「全部小窗应用」的两档混合色（颜色, 权重, 槽位）。
     *
     * 实测 cls=com.miui.dock.allapps.w 下发的原值：
     *   setMiBackgroundBlendColors([Point(0xff919191,w=107), Point(0xffccfa00,w=106)])
     *
     * 两个色都是不透明（alpha=FF），透明度完全靠模糊窗口本身，不靠 alpha。
     * 权重合计 213，两档各占约 50%，混合结果≈(174,197,72)。
     *
     * 这是**「官方」与「自定义未调整」共用的基准**：
     * 自定义只要没被用户改过，就下发同一套值，保证两种样式的初始观感完全一致。
     */
    private fun officialTriples(): List<Triple<Int, Int, Int>> = listOf(
        Triple(0xFF919191.toInt(), 107, 0),
        Triple(0xFFCCFA00.toInt(), 106, 1)
    )

    /**
     * 混合色（颜色, 权重）列表。
     *
     * 【官方】直接下发 [officialTriples]。
     *
     * 【自定义】以官方为起点：
     *   - 用户尚未调整色调 → 下发与官方**完全相同**的两档色与权重，
     *     此时切到自定义不会有任何视觉变化，只是解锁了可调能力；
     *   - 用户调整了色调/不透明度 → 两档都换成该色调，权重保持 107/106
     *     （结构不变，只变色），alpha 以官方 255 为基准缩放。
     *
     * 【历史】早先自定义用的是 0x4DFFFFFF/0xB3FFFFFF 白玻璃 + 权重 3/15，
     * 与官方差异很大。现已对齐，那套标定值不再作为默认。
     */
    fun blendPoints(): List<Triple<Int, Int, Int>> {
        if (official()) return officialTriples()

        // 自定义：两档各取用户色调，权重仍用官方的 107/106。
        // 用户没改过颜色时，两个 key 的默认值就是官方原色，
        // 因此这里的结果与官方逐位相同。
        val rgbs = customTintRgbs()
        val alpha = customAlpha()

        return officialTriples().mapIndexed { index, (color, weight, slot) ->
            Triple(applyTint(color, rgbs[index], alpha), weight, slot)
        }
    }

    /**
     * 读取用户自定义的两个色调。
     *
     * @return 长度为 2 的数组，[0] 对应官方第一档（0xFF919191），[1] 对应第二档（0xFFCCFA00）。
     *         任一项读不到时回落到对应的官方原值，因此默认状态下与「官方」完全一致。
     *
     * alpha 由 [customAlpha] 单独提供：ColorPickerPreference 的取色对话框只有 HSL 三个
     * 通道，内部 HSLColor 构造时把 alpha 硬编码成 255，所以从它拿不到透明度，
     * 必须另开一个滑块。
     */
    private fun customTintRgbs(): IntArray {
        val first = readTintRgb(PREF_TINT_COLOR, 0xFF919191.toInt())
        val second = readTintRgb(PREF_TINT_COLOR2, 0xFFCCFA00.toInt())
        return intArrayOf(first, second)
    }

    private fun readTintRgb(key: String, fallback: Int): Int = try {
        PrefsBridge.getInt(key, fallback) and 0x00FFFFFF
    } catch (t: Throwable) {
        fallback and 0x00FFFFFF
    }

    /**
     * 读取用户自定义的不透明度。
     *
     * 官方两档都是不透明（0xFF），所以默认值是 255：
     * 用户没动过这一项时，自定义的下发值与官方完全一致。
     * 单一滑块同时作用于两档，保证两档的权重比例（107/106）不被破坏。
     */
    private fun customAlpha(): Int {
        val v = try {
            PrefsBridge.getInt(PREF_TINT_ALPHA, DEFAULT_ALPHA)
        } catch (t: Throwable) {
            DEFAULT_ALPHA
        }
        return v.coerceIn(0, 255)
    }

    /**
     * 把官方基准色换成用户色调。
     *
     * 官方两档都是 alpha=255（不透明），所以用户的不透明度滑块直接就是最终 alpha，
     * 不需要等比缩放：拖到 255 时与官方完全一致，拖低则两档同步变透。
     *
     * 权重不动（107/106），只换 RGB 与 alpha——
     * 这样「自定义」始终是官方结构，只把颜色交给用户。
     */
    private fun applyTint(original: Int, rgb: Int, alpha: Int): Int {
        val baseAlpha = Color.alpha(original)
        val scaled = if (baseAlpha == 255) alpha else (baseAlpha * alpha / 255)
        return (scaled.coerceIn(0, 255) shl 24) or (rgb and 0x00FFFFFF)
    }

    private fun dpToPx(v: View, dp: Float): Int =
        (dp * v.resources.displayMetrics.density).toInt()

    private fun idName(v: View): String = try {
        if (v.id == View.NO_ID) "no_id" else v.resources.getResourceEntryName(v.id)
    } catch (t: Throwable) {
        "0x${Integer.toHexString(v.id)}"
    }
}
