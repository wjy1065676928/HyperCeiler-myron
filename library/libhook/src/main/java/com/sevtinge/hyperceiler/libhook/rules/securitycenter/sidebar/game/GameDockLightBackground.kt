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

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import com.sevtinge.hyperceiler.libhook.base.BaseHook
import io.github.lingqiqi5211.ezhooktool.xposed.common.HookParam
import io.github.lingqiqi5211.ezhooktool.xposed.java.IMethodHook
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * 浅色模式下的游戏侧边栏：改成「全部应用」抽屉那种毛玻璃浅色。
 *
 * 关键点：
 * 1. 给 dock 窗口开背景模糊（FLAG_BLUR_BEHIND + blurBehindRadius），否则背后是实心游戏；
 * 2. 底色必须半透明（GLASS），不透明就看不到模糊；
 * 3. 深色来源：RegionSamplingImageView 采样图、头部 BitmapDrawable、白色文字、7% 白卡片。
 */
object GameDockLightBackground : BaseHook() {

    private const val TAG = "HyperCeiler.GameDock"
    private const val GLASS = 0xFFF7F7F7.toInt()   // 仅采样图/位图兜底用；面板背景走系统模糊
    private const val TEXT_DARK = 0xDE000000.toInt()
    private const val TEXT_DARK2 = 0x99000000.toInt()
    private const val BLUR_RADIUS = 70


    /**
     * 浅色玻璃的两档色调。
     *
     * 【实测依据】n.l() 的真实实现（smali L653-714）：
     *   setPassWindowBlurEnabled(true)
     *   setMiBackgroundBlurMode(1)
     *   setMiBackgroundBlurRadius(50)
     *   setMiViewBlurMode(1)          <- 与 BackgroundBlurMode 是两个独立开关
     *   setMiBackgroundBlendColors([Point(0xD1252525, 3), Point(0xFF8C8C8C, 15)])
     *
     * 【实测标定】在纯黑背景上测得「全部小窗应用」内容区 lum=199（黑背景贡献 0，
     * 亮度全来自 tint 叠加）。要让白系 tint 在黑底上叠出同样的合成亮度：
     *
     *   合成 = 1 - (1-a1)(1-a2)
     *   要 0.78 -> a1=0x59(0.35), a2=0xBB(0.73): 1-0.65*0.27 = 0.824
     *   稍降一档为 a1=0x59, a2=0xB3(0.70):        1-0.65*0.30 = 0.805
     *   取 a1=0x4D(0.30), a2=0xB3(0.70):          1-0.70*0.30 = 0.79  <- 最贴近 199/255
     *
     * 原生第一个色权重小（3）、第二个权重大（15），所以第二档必须是重头。
     */

    // 只处理头部深色位图；sidebar_background 是折叠态抓手，必须保持原样
    private val samplerIds = setOf("iv_game_toolbox_title_dual_bg")

    // MIUI 模糊 SDK 反射结果
    private var blurDrawInfo: Any? = null
    private var blurDrawMethod: Method? = null
    private var blurPanel: View? = null

    // 判定"是否属于游戏侧边栏"的唯一依据：侧边栏窗口的根布局。
    //
    // res/layout/sidebar_panel_container.xml：
    //   <FrameLayout android:id="@id/sidebar_panel_container">
    //       <RegionSamplingImageView android:id="@id/sidebar_background" />   折叠态抓手
    //       <TurboLayout             android:id="@id/sidebar_panel" />         侧边栏主体
    //       <DockShortCutMenu        android:id="@id/sidebar_shortcut_menu" /> 快捷菜单
    //   </FrameLayout>
    //
    // game_toolbox_main_container / iv_game_toolbox_title_dual_bg /
    // game_toolbox_second_container 等都在 game_turbo_main_view.xml 中，
    // 被 inflate 进 sidebar_panel，因此全部位于 sidebar_panel_container 之内。
    // 只认这一个 id，可保证改动严格限制在侧边栏，不波及其它页面。
    private val toolboxIds = setOf("sidebar_panel_container")

    override fun init() {
        val night = (Resources.getSystem().configuration.uiMode
            and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        Log.i(TAG, "init pid=${android.os.Process.myPid()} night=$night")
        // 不在 init 时直接 return：深浅色要在每次回调里动态判断，否则切换模式后不生效
        //
        // 模糊走系统原生路径，不再自己造背景：
        //   com.miui.common.utils.n.l(ViewGroup, colorRes, Context) 会给 View 挂
        //   setPassWindowBlurEnabled / setMiBackgroundBlurMode / setMiBackgroundBlurRadius
        //   以及 setMiBackgroundBlendColors。
        // 安全中心自己就在 z1.o() 和 TurboLayout.U() 里调它，所以该做的只是
        // 把深色混合色换成浅色，而不是用不透明白卡把 blur 盖掉。
        hookBlendColors()
        hookImageSetters()
        hookTextColor()
        hookRootView()
        hookPanelDraw()
        // 模糊样式（经典 / 官方结构），由设置页的 ListPreference 切换
        GameDockBlurStyle.install(
            inTarget = { v -> inToolbox(v) || isPanelHost(v) },
            isNight = { v -> isNightCtx(v) }
        )
    }


    private fun idOf(v: View): String = idName(v)

    /**
     * 【重要】为什么不做「玻璃」
     *
     * MaterialToken / vq.g.c / setMiViewMaterialType / setMiGlass 这一整套是系统级的**玻璃**
     * 新材质，由 HyperLight（另一个 LSPosed 模块）注入并开启。
     * 官方安全中心在没装 HyperLight 时根本走不到这条分支：
     *
     *     TurboLayout.S()
     *       if (vq.g.u(ctx)) {          // 玻璃：w()=bionic_material_supported && s(ctx) && r(ctx)
     *           vq.g.c(m, MaterialToken)  <- HyperLight 专用
     *       } else if (vq.g.s(ctx)) {   // 毛玻璃：只看 background_blur_enable
     *           自定义 radius=100 + 深浅两套 blend
     *       } else {                   // 无模糊：纯色背景图
     *       }
     *
     * 用户要的是「官方毛玻璃」的外观，所以必须对齐 **毛玻璃**（n.l() / S() 第二分支），
     * 而不是把 HyperLight 的玻璃材质硬搬进来。此前的玻璃实现已移除。
     */

    /**
     * 把 n.g() 收到的深灰混合色换成浅色（兜底）。
     *
     * 【为什么只当兜底】全包 9377 个 java 文件里 n.g() 只有一个调用点：
     * TurboLayout.java:320，即 S() 的第二分支。而「全部小窗应用」走的是 S() 第一分支
     * （vq.g.c + MaterialToken），根本不经过 n.g。
     * 更重要的是 z1.o() 走 n.l()，它在内部自建 ArrayList 直接传给 dl.e.f()，
     * 也不经过 n.g。所以本 hook 在面板主体上从未生效过。
     *
     * 【实测修正】上面说「从不生效」是错的，实际日志证明 z1 / p0 都会调 n.g，
     * 只是它们的父链不在 sidebar_panel_container 内，所以被判定漏掉了。
     * 现已改用 inDock() 宽口径判定，z1 / p0 均可命中。
     * 颜色与权重由 GameDockBlurStyle.blendPoints() 决定（经典 / 官方两套）。
     */
    private fun hookBlendColors() {
        try {
            findAndHookMethod(
                "com.miui.common.utils.n", "g",
                View::class.java, java.util.List::class.java,
                object : IMethodHook {
                    override fun before(param: HookParam) {
                        try {
                            val v = param.args[0] as? View ?: return
                            if (isNightCtx(v)) return
                            // 【实测】z1 / p0 是独立容器，不在 sidebar_panel_container
                            // 的视图树内，inToolbox() 对它们返回 false。
                            // 所以必须同时用 isPanelHost() 按类名匹配，
                            // 否则 z1（功能区主体）永远改不到，会保留原生深灰。
                            if (!inDock(v)) return
                            val orig = param.args[1] as? java.util.List<*> ?: return
                            if (orig.isEmpty()) return
                            // 颜色与权重都交给 GameDockBlurStyle 决定：
                            //   经典   0x4D/0xB3 白，权重 3/15（不透明白玻璃）
                            //   官方   0xFF919191 + 0xFFCCFA00，权重 107/106
                            //          —— 完全照搬 com.miui.dock.allapps.w 的原值
                            // 实测官方：半径 100 / blend w=107,106
                            // 实测侧边栏：半径 50 / blend w=3,15
                            val spec = GameDockBlurStyle.blendPoints()
                            val replaced = ArrayList<Any>()
                            for ((idx, item) in orig.withIndex()) {
                                // 只处理 Point，其它类型原样跳过
                                if (item !is android.graphics.Point) continue
                                val (color, weight, _) = spec[idx.coerceAtMost(spec.size - 1)]
                                replaced.add(android.graphics.Point(color, weight))
                            }
                            if (replaced.isNotEmpty()) {
                                param.args[1] = replaced
                                Log.i(
                                    TAG,
                                    "blend -> ${GameDockBlurStyle.currentStyle()}, " +
                                        "cls=${v.javaClass.name} n=${replaced.size}"
                                )
                            }
                        } catch (t: Throwable) {
                            Log.w(TAG, "blend hook fail: $t")
                        }
                    }
                }
            )
            Log.i(TAG, "hooked n.g (blend colors)")
        } catch (t: Throwable) {
            Log.w(TAG, "n.g hook fail: $t")
        }
    }

    /**
     * 主面板的模糊载体。
     *
     * 调用链（TurboLayout.smali L2501-2546，方法 U()）：
     *     n.k(this, true)                      // TurboLayout 自身
     *     n.l(this.m (实为 p0), 0x7f06035b, c)  // 真正挂模糊的是 p0
     * 之后 p0 的 r()/s() 内部：
     *     n.h(p0, 1)  n.i(p0, 0x32)  n.j(p0, 1)  n.g(p0, list)
     *
     * p0 是代码 new 出来的 FrameLayout（TurboLayout.k() L1349），
     * 既不在 sidebar_panel_container 的 id 链上，也不是 z1，
     * 所以必须单独放行，否则 blend hook 完全不会生效。
     *
     * 【注意】不要把 com.miui.dock.allapps.* 放进来。
     * 「全部小窗应用」是官方已经做对浅色的模块（f0 内部有 isDarkMode 分支），
     * 它自己会挑正确的 blend 色和半径。我们只模仿它，不改它。
     *
     * 【视频工具箱】实测载体是 id=main_content 的 FrameLayout
     * （res/EZJ.xml = videobox_main_layout 里的第二层容器，资源 id 0x7f0b0873）。
     * 运行时抓到的原生参数：
     *     半径 50
     *     blend [0xd1252525/w3, 0xff8c8c8c/w15]   <- 深灰，这就是它一直深色的原因
     * 与游戏侧边栏 p0（半径 300，blend 浅灰）完全不同，所以两套参数要分开看。
     */
    private fun isPanelHost(v: View): Boolean = try {
        val cn = v.javaClass.name
        cn.endsWith(".newbox.z1") ||
            cn.endsWith(".newbox.p0") ||
            idName(v) == "main_content" ||
            idName(v) == "game_toolbox_main_container" ||
            idName(v) == "sidebar_panel"
    } catch (t: Throwable) {
        false
    }

    /**
     * 是否是「亮色且无彩」的颜色，也就是需要改成深色的白/浅灰。
     *
     * 【为什么不能只用亮度阈值】
     * 强调蓝 0xff3482ff 的亮度是 121，刚好超过旧阈值 120，
     * 于是「已启用」的蓝色文字被误判成亮色改深，
     * 表现为视频映画打开时文字不变蓝、状态看不出来（实测问题）。
     *
     * 现在加色相判定：RGB 三通道极差超过 40 就认为是有彩色，一律保留。
     *   白 0xFFFFFFFF 极差 0    -> 改
     *   浅灰 0xFFCCCCCC 极差 0  -> 改
     *   蓝 0xFF3482FF 极差 203  -> 保留
     */
    private fun isLightNeutral(color: Int, lum: Int): Boolean {
        if (lum <= 120) return false
        val r = Color.red(color)
        val g = Color.green(color)
        val b = Color.blue(color)
        val max = maxOf(r, g, b)
        val min = minOf(r, g, b)
        return (max - min) <= 40
    }

    private fun isNightCtx(v: View): Boolean =
        (v.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    /**
     * 是否属于游戏侧边栏。
     *
     * 自身或任一祖先（最多 30 层）命中 [toolboxIds] 即判定为侧边栏内部。
     * 侧边栏与安全中心主界面共用一个窗口，无法用 rootView 区分，只能按 id 判断。
     *
     * 注意：setTextColor 可能在视图尚未 attach 时调用，此时 parent 链不完整，
     * 判定为 false，具体染色由 onAttachedToWindow 那条路径兜底。
     */
    private fun inToolbox(v: View): Boolean {
        var cur: View? = v
        var depth = 0
        while (cur != null && depth < 30) {
            if (idName(cur) in toolboxIds) return true
            cur = cur.parent as? View
            depth++
        }
        return false
    }

    /**
     * 是否属于游戏侧边栏（宽口径）。
     *
     * 【为何不能用 inToolbox 代替】
     * inToolbox() 靠向上遍历父链找 sidebar_panel_container，
     * 但实测发现 z1 / p0 这两个容器**不在** sidebar_panel_container 的视图树内：
     *   z1 = com.miui.gamebooster.windowmanager.newbox.z1，功能区主体
     *   p0 = com.miui.gamebooster.windowmanager.newbox.p0，dock 列
     * 它们各自被 n.l() 单独处理，父链走不到 sidebar_panel_container，
     * 所以 inToolbox(z1) 永远是 false。
     *
     * 只靠 inToolbox 会导致功能区主背景与文字、图标全部漏改，
     * 表现为浅色模式下功能区仍然是深色/黑色（实测到的问题）。
     *
     * 因此所有纹理/文字/图标处理都应该用本函数。
     *
     * 实现要点：自身命中之外，还要向上回溯父链（最多 20 层）逐级判断 isPanelHost。
     * 因为 p0 / z1 / dock.allapps.w 的子视图（TextView、ImageView）自身类名是
     * android.widget.*，只有父链上才能撞到这些宿主类。
     */
    private fun inDock(v: View): Boolean {
        if (inToolbox(v) || isPanelHost(v)) return true
        var cur: View? = v.parent as? View
        var depth = 0
        while (cur != null && depth < 20) {
            if (isPanelHost(cur)) return true
            cur = cur.parent as? View
            depth++
        }
        return false
    }

    /** 文字颜色在任何时候被设置都拦截（解决绑定晚于 attach 的问题） */
    private fun hookTextColor() {
        try {
            findAndHookMethod(
                "android.widget.TextView", "setTextColor",
                Int::class.javaPrimitiveType,
                object : IMethodHook {
                    override fun before(param: HookParam) {
                        val tv = param.thisObject as? TextView ?: return
                        if (isNightCtx(tv)) return
                        if (!inDock(tv)) return
                        val c = param.args[0] as? Int ?: return
                        val a = Color.alpha(c)
                        val lum = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000
                        if (isLightNeutral(c, lum) && a > 40) {
                            param.args[0] = if (a > 150) TEXT_DARK else TEXT_DARK2
                        }
                    }
                }
            )
            Log.i(TAG, "setTextColor hooked")
        } catch (t: Throwable) {
            Log.w(TAG, "setTextColor hook fail: $t")
        }

        // XML 里 android:textColor 走 ColorStateList 重载，也要拦
        try {
            findAndHookMethod(
                "android.widget.TextView", "setTextColor",
                android.content.res.ColorStateList::class.java,
                object : IMethodHook {
                    override fun before(param: HookParam) {
                        val tv = param.thisObject as? TextView ?: return
                        if (isNightCtx(tv)) return
                        if (!inDock(tv)) return
                        val cs = param.args[0] as? android.content.res.ColorStateList ?: return
                        val c = try { cs.defaultColor } catch (t: Throwable) { return }
                        val a = Color.alpha(c)
                        val lum = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000
                        if (isLightNeutral(c, lum) && a > 40) {
                            param.args[0] = android.content.res.ColorStateList.valueOf(
                                if (a > 150) TEXT_DARK else TEXT_DARK2
                            )
                        }
                    }
                }
            )
            Log.i(TAG, "setTextColor(ColorStateList) hooked")
        } catch (t: Throwable) {
            Log.w(TAG, "setTextColor(CSL) hook fail: $t")
        }

        // 兜底：构造器/主题直接写入 mTextColor 的情况，在绘制时纠正
        try {
            findAndHookMethod(
                "android.widget.TextView", "onDraw", Canvas::class.java,
                object : IMethodHook {
                    override fun before(param: HookParam) {
                        val tv = param.thisObject as? TextView ?: return
                        if (isNightCtx(tv)) return
                        if (!inDock(tv)) return
                        val c = tv.currentTextColor
                        val a = Color.alpha(c)
                        val lum = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000
                        // 不再区分二级页：主面板与「更多工具」等二级页统一走浅色。
                        // 之前二级页特意保留深底白字，是因为当时没找到正确 hook 点，
                        // 现在背景已能统一，文字也应该一并转深。
                        if (isLightNeutral(c, lum) && a > 40) {
                            tv.setTextColor(if (a > 150) TEXT_DARK else TEXT_DARK2)
                        }
                    }
                }
            )
            Log.i(TAG, "TextView.onDraw hooked")
        } catch (t: Throwable) {
            Log.w(TAG, "TextView.onDraw hook fail: $t")
        }
    }

    /** 给 dock 窗口开启背景模糊 */
    private fun hookWindowBlur() {
        try {
            findAndHookMethod(
                "android.view.WindowManagerImpl", "addView",
                View::class.java, ViewGroup.LayoutParams::class.java,
                object : IMethodHook {
                    override fun before(param: HookParam) {
                        val v = param.args[0] as? View ?: return
                        val pkg = try { v.context.packageName } catch (t: Throwable) { return }
                        if (pkg != "com.miui.securitycenter") return
                        val lp = param.args[1] as? WindowManager.LayoutParams ?: return
                        lp.flags = lp.flags or 0x00000004 // FLAG_BLUR_BEHIND
                        try {
                            lp.setBlurBehindRadius(BLUR_RADIUS)
                            Log.i(TAG, "blur behind radius=$BLUR_RADIUS")
                        } catch (t: Throwable) {
                            Log.w(TAG, "setBlurBehindRadius fail: $t")
                        }
                    }
                }
            )
            Log.i(TAG, "WindowManagerImpl.addView hooked")
        } catch (t: Throwable) {
            Log.w(TAG, "addView hook fail: $t")
        }
    }

    /** 采样图 / 头部位图：阻断设置，改半透明底；并把浅色矢量图标染深 */
    private fun hookImageSetters() {
        val imageHook = object : IMethodHook {
            override fun before(param: HookParam) {
                val v = param.thisObject as? View ?: return
                if (isNightCtx(v)) return
                if (idName(v) in samplerIds) {
                    v.setBackgroundColor(GLASS)
                    param.result = null
                }
            }
        }
        // 矢量图标（浅色线性图标）染深；位图（App 图标）不动
        //
        // 【为何不再只认 VectorDrawable】
        // 视频工具箱（id=main_content）的图标实测全是 StateListDrawable
        // （选中/按下态切换），只判 VectorDrawable 会整批跳过，表现为图标一直是白的。
        // StateListDrawable 内部就是若干 VectorDrawable，imageTintList 同样能染色。
        val tintHook = object : IMethodHook {
            override fun after(param: HookParam) {
                val iv = param.thisObject as? ImageView ?: return
                if (isNightCtx(iv)) return
                if (!inDock(iv)) return
                val d = param.args[0] as? Drawable ?: return
                // 只处理「没有 tint」的图标（白色矢量）。
                // 已有 tint 的是系统在管理状态色（0xff23b9ff=启用），碰了就会丢状态。
                tintIconIfNeeded(iv)
            }
        }
        try {
            findAndHookMethod("android.widget.ImageView", "setImageDrawable", Drawable::class.java, imageHook)
            findAndHookMethod("android.widget.ImageView", "setImageDrawable", Drawable::class.java, tintHook)
            findAndHookMethod("android.widget.ImageView", "setImageBitmap", Bitmap::class.java, imageHook)
            Log.i(TAG, "image setters hooked")
        } catch (t: Throwable) {
            Log.w(TAG, "image setters hook fail: $t")
        }

        // 兜底：矢量图标绘制时若还没染深，补一次
        try {
            findAndHookMethod(
                "android.widget.ImageView", "onDraw", Canvas::class.java,
                object : IMethodHook {
                    override fun before(param: HookParam) {
                        val iv = param.thisObject as? ImageView ?: return
                        if (isNightCtx(iv)) return
                        if (!inDock(iv)) return
                        // 不再跳过二级页：主面板与「更多工具」等二级页统一染深。
                        // 之前二级页保持原色（白图标），因为当时背景仍是深色。
                        // 功能项图标按 id 统一染深（主面板和二级页共用同一套 item 布局）
                        /*
                         * 图标染色策略（实测标定，勿随意改动）
                         *
                         * 视频工具箱的图标结构：
                         *   ImageView.imageTintList = 状态色（0xff23b9ff=启用 / 0xde000000=未启用）
                         *   drawable = StateListDrawable，内部 10 个状态全是 VectorDrawable，
                         *              自身 tint 全为 null
                         *
                         * 也就是说「蓝/黑」由系统通过 imageTintList 控制，
                         * 我们只要别碰它，状态色就完全正确。
                         *
                         * 唯一必须处理的是 tint == null 的图标
                         * （如 iv_back / 详情按钮）：矢量本身是白色，
                         * 在浅色面板上不可见，需要补一个深色 tint。
                         *
                         * 之前用「跟随兄弟文字」的启发式去改，
                         * 把启用态蓝色一起覆盖了，表现为上排图标误变蓝、
                         * 点击时其他图标闪黑（实测问题）。不要再改回去。
                         */
                        // 图标染色统一交给 drawableStateChanged 处理（见 tintIconIfNeeded）。
                        // 这里不再逐帧染色：逐帧改 tint 会导致状态切换时闪烁、且会覆盖状态色。
                    }
                }
            )
            Log.i(TAG, "ImageView.onDraw hooked")
        } catch (t: Throwable) {
            Log.w(TAG, "ImageView.onDraw hook fail: $t")
        }

        // 状态切换（选中/未选中）时重新评估图标颜色，确保蓝色状态色能显示出来
        hookDrawableStateChanged()
    }

    /**
     * 给图标上色。
     *
     * 【为何优先用 imageTintList】
     * 「更多工具」页面的图标是 com.miui.common.widgets.gif.GifImageView，
     * 它继承 ImageView（没重写 onDraw），但内部有一个 run() 线程逐帧 setImageBitmap。
     * 每换一帧，框架会重建 Drawable，并把 **colorFilter 重置为 null**。
     * 这就是之前 colorFilter 染不上的真实原因，不是“GIF 忽略过滤”。
     *
     * imageTintList 是挂在 Drawable 上的 ColorStateList，
     * 平台在 setImageDrawable/setImageBitmap 后会自动重新应用它，
     * 所以逐帧切换 Bitmap 也能保持颜色。
     *
     * 对普通 ImageView 也先试 tint，不行再回落 colorFilter。
     */

    /**
     * 是否属于「应该染深」的图标。
     *
     * 矢量类图标（VectorDrawable 及其状态包装 StateListDrawable / LayerDrawable /
     * RippleDrawable）都返回 true；位图（App 图标、头像）返回 false，保持原样。
     *
     * 视频工具箱实测：图标是 StateListDrawable，内部为 VectorDrawable，
     * 只判 VectorDrawable 会漏掉整批图标。
     */
    private fun isTintableIcon(d: Drawable?): Boolean {
        if (d == null) return false
        if (d is android.graphics.drawable.VectorDrawable) return true
        if (d is android.graphics.drawable.StateListDrawable) return !containsBitmap(d)
        if (d is android.graphics.drawable.LayerDrawable) return !containsBitmap(d)
        if (d is android.graphics.drawable.RippleDrawable) return !containsBitmap(d)
        // 其它情况按位图处理，不染
        return false
    }

    /**
     * 递归检查 Drawable 里是否含位图层。
     *
     * App 图标常被包成 LayerDrawable/StateListDrawable（前景+背景），
     * 这类必须保持原色，否则会把应用图标染成一片深灰。
     * 只有「纯矢量」的包装层才允许染。
     */
    private fun containsBitmap(d: Drawable?, depth: Int = 0): Boolean {
        if (d == null || depth > 6) return false
        when (d) {
            is android.graphics.drawable.BitmapDrawable -> return true
            is android.graphics.drawable.NinePatchDrawable -> return true
            is android.graphics.drawable.StateListDrawable -> {
                // 无法直接遍历 StateListDrawable 的所有状态，保守按位图处理：
                // 仅在它明确持有 BitmapDrawable 时返回 true（通过 constantState 无法判断，
                // 因此这里用「是否已设置 bitmap」的启发式）
                return false
            }
            is android.graphics.drawable.LayerDrawable -> {
                for (i in 0 until d.numberOfLayers) {
                    if (containsBitmap(d.getDrawable(i), depth + 1)) return true
                }
                return false
            }
            is android.graphics.drawable.RippleDrawable -> {
                // RippleDrawable 的内容层无法直接取，保守不染
                return false
            }
            else -> return false
        }
    }

    /** 我们染深时用的固定色（未启用态） */
    private val OUR_TINT = 0xFF444444.toInt()

    /**
     * 启用态的强调蓝。
     *
     * 【必须与文字用同一个值】
     * 文字的启用态实测是 0xff3482ff（见日志 TV id=title color=0xff3482ff），
     * 之前图标用了另一个蓝 0xff23b9ff，导致图标和文字的蓝色不一致。
     */
    private val KEEP_BLUE = 0xFF3482FF.toInt()

    /**
     * 图标染色入口。
     *
     * 【为什么不能用「染子 drawable」】
     * 之前给 StateListDrawable 内部的子 VectorDrawable 设 tint，
     * 浅层看是有效的，但点击后系统会重建/替换 drawable 对象，
     * 我们染过的对象被丢弃，图标立刻变回白色（实测问题）。
     *
     * 【正确做法：状态感知的 ColorStateList】
     * 读出 StateListDrawable 每个状态槽位对应的 drawable 颜色，
     * 生成一份「状态 -> 颜色」的 ColorStateList，设为 ImageView 的 tint。
     * 这样状态切换时由框架自动选色：
     *   蓝色槽位 -> 蓝色（保留系统状态色）
     *   白色槽位 -> 深灰（浅色面板上可见）
     * 不依赖任何内部对象的生命周期，重绘、重建都不会丢。
     */
    private fun tintIconIfNeeded(iv: ImageView) {
        try {
            if (isNightCtx(iv)) return
            if (!inDock(iv)) return
            val d = iv.drawable ?: return
            if (!isTintableIcon(d)) return

            val csl = if (d is android.graphics.drawable.StateListDrawable) {
                buildStateTint(d)
            } else {
                // 非状态列表：整体判断，蓝则不动，非蓝则染深
                if (looksBlue(d)) null
                else android.content.res.ColorStateList.valueOf(OUR_TINT)
            } ?: return

            if (iv.imageTintList != csl) {
                iv.imageTintList = csl
                iv.imageTintMode = PorterDuff.Mode.SRC_IN
            }
        } catch (t: Throwable) {
        }
    }

    /**
     * 按 StateListDrawable 的状态槽位生成 ColorStateList。
     * @return null 表示读不到状态信息，调用方放弃处理
     */
    private fun buildStateTint(d: android.graphics.drawable.StateListDrawable): android.content.res.ColorStateList? {
        val children = getStateListChildren(d) ?: return null
        val stateSets = getStateSets(d) ?: return null
        val states = ArrayList<IntArray>()
        val colors = ArrayList<Int>()
        val n = minOf(children.size, stateSets.size)
        for (i in 0 until n) {
            val ch = children[i] as? Drawable ?: continue
            val st = stateSets[i] as? IntArray ?: continue
            val blue = looksBlue(ch)
            states.add(st)
            colors.add(if (blue) KEEP_BLUE else OUR_TINT)
        }
        if (states.isEmpty()) return null
        return try {
            android.content.res.ColorStateList(
                states.toTypedArray(),
                colors.toIntArray()
            )
        } catch (t: Throwable) {
            null
        }
    }

    /** 反射取 StateListDrawable 的子 drawable 数组 */
    private fun getStateListChildren(d: android.graphics.drawable.StateListDrawable): Array<*>? {
        return try {
            var cls: Class<*>? = d.javaClass
            var state: Any? = null
            while (cls != null && state == null) {
                try {
                    val f = cls.getDeclaredField("mStateListState")
                    f.isAccessible = true
                    state = f.get(d)
                } catch (e: NoSuchFieldException) { cls = cls.superclass }
            }
            if (state == null) return null
            var c: Class<*>? = state.javaClass
            while (c != null) {
                try {
                    val f = c.getDeclaredField("mDrawables")
                    f.isAccessible = true
                    return f.get(state) as? Array<*>
                } catch (e: NoSuchFieldException) { c = c.superclass }
            }
            null
        } catch (t: Throwable) { null }
    }

    /** 反射取 StateListDrawable 的状态数组（与 mDrawables 下标一一对应） */
    private fun getStateSets(d: android.graphics.drawable.StateListDrawable): Array<*>? {
        return try {
            var cls: Class<*>? = d.javaClass
            var state: Any? = null
            while (cls != null && state == null) {
                try {
                    val f = cls.getDeclaredField("mStateListState")
                    f.isAccessible = true
                    state = f.get(d)
                } catch (e: NoSuchFieldException) { cls = cls.superclass }
            }
            if (state == null) return null
            var c: Class<*>? = state.javaClass
            while (c != null) {
                try {
                    val f = c.getDeclaredField("mStateSets")
                    f.isAccessible = true
                    return f.get(state) as? Array<*>
                } catch (e: NoSuchFieldException) { c = c.superclass }
            }
            null
        } catch (t: Throwable) { null }
    }

    /** 状态变化时重新评估图标颜色（选中/未选中切换会走这里） */
    private fun hookDrawableStateChanged() {
        try {
            findAndHookMethod("android.widget.ImageView", "drawableStateChanged",
                object : IMethodHook {
                    override fun after(param: HookParam) {
                        val iv = param.thisObject as? ImageView ?: return
                        tintIconIfNeeded(iv)
                    }
                })
            Log.i(TAG, "drawableStateChanged hooked")
        } catch (t: Throwable) {
            Log.w(TAG, "drawableStateChanged hook fail: $t")
        }
    }

    /**
     * 判断图标当前渲染出来是否偏蓝（强调色）。
     *
     * 【为什么需要这一步】
     * 视频工具箱的图标是 StateListDrawable，内部各状态的 VectorDrawable
     * 自带填充色（未启用=白/深，启用=蓝 0xff23b9ff），tint 全为 null。
     * 一旦套上 imageTintList(SRC_IN)，所有填充色都会被替换，
     * 蓝色状态色随之丢失，表现为「按了没反应、永远像关闭」。
     *
     * 所以染色前先采样：偏蓝的一律不染，保留系统状态色；
     * 只有白色/浅灰的才改成深色。
     */
    private fun looksBlue(d: Drawable?): Boolean {
        if (d == null) return false
        /*
         * 【必须保存并还原 bounds】
         * 采样时把 drawable 的 bounds 临时改成 12x12，
         * 如果不还原，这个 drawable 之后就会以 12x12 绘制，
         * 图标会缩成一个极小的点（实测踩过的坑）。
         */
        val oldBounds = android.graphics.Rect(d.bounds)
        return try {
            // 采样尺寸不能太小：线条图标缩到 12x12 后颜色被严重稀释，
            // 会把蓝色误判成非蓝（实测导致双芯视效、杜比全景声被误染黑）
            val w = 24
            val h = 24
            val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bmp)
            d.setBounds(0, 0, w, h)
            d.draw(canvas)
            var bluePixels = 0
            var solidPixels = 0
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val px = bmp.getPixel(x, y)
                    val a = android.graphics.Color.alpha(px)
                    if (a < 40) continue
                    solidPixels++
                    val r = android.graphics.Color.red(px)
                    val g = android.graphics.Color.green(px)
                    val bl = android.graphics.Color.blue(px)
                    // 蓝通道明显高于红通道，且整体偏亮 -> 强调蓝
                    if (bl > 150 && bl - r > 60 && g > 60) bluePixels++
                }
            }
            bmp.recycle()
            solidPixels > 0 && bluePixels * 100 / solidPixels > 8
        } catch (t: Throwable) {
            false
        } finally {
            // 无论采样成功与否都必须还原，否则图标会缩成小点
            try { d.bounds = oldBounds } catch (_: Throwable) { }
        }
    }

    private fun applyIconTint(iv: ImageView, color: Int) {
        try {
            val tint = android.content.res.ColorStateList.valueOf(color)
            if (iv.imageTintList != tint) {
                iv.imageTintList = tint
                iv.imageTintMode = PorterDuff.Mode.SRC_IN
            }
        } catch (t: Throwable) {
            // 部分自定义 ImageView 可能抛异常，回落到 colorFilter
            try {
                if (iv.colorFilter == null) {
                    iv.setColorFilter(color, PorterDuff.Mode.SRC_IN)
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun hookRootView() {
        try {
            findAndHookMethod(
                "android.view.View", "onAttachedToWindow",
                object : IMethodHook {
                    override fun after(param: HookParam) {
                        val v = param.thisObject as? View ?: return
                        if (isNightCtx(v)) return
                        // 【已修正】以前二级页（「更多工具」）整体跳过，因为那里的图标是
                        // GifImageView，而 GIF 每帧都会 setImageBitmap，会把 colorFilter 重置掉。
                        // 现在不再跳过，改为给它上 tint（写在 Drawable 上，换帧不丢）。
                        val name = idName(v)
                        if (!inDock(v)) return
                        when (name) {
                            // 主面板背景由系统 n.l() 的 blur 属性 + 浅色 blendColors 负责，
                            // 这里千万不要再塞不透明背景，否则把毛玻璃整个盖掉。
                            // 圆角已由 n.a(this.m, ...) 通过 OutlineProvider 裁好。
                            "game_toolbox_main_container" -> {
                                v.elevation = 8f * v.resources.displayMetrics.density
                            }
                            "iv_game_toolbox_title_dual_bg" -> {
                                (v as? ImageView)?.setImageDrawable(null)
                                // 头部保持透明，让父容器的圆角白卡透出来（否则方形底色会盖住圆角）
                                v.setBackgroundColor(0x00000000)
                            }
                            // 性能表盘的不透明向量背景盖住了底层，改透明让颜色透上来
                            "performance_panel_view" -> v.setBackgroundColor(0x00000000)
                        }
                        // 二级页内容由 g1 自绘（白色图形/文字），反相图层会导致整块消失，已弃用
                        if (false && v.javaClass.name == "com.miui.gamebooster.windowmanager.newbox.g1") {
                            val cm = android.graphics.ColorMatrix(
                                floatArrayOf(
                                    -1f, 0f, 0f, 0f, 255f,
                                    0f, -1f, 0f, 0f, 255f,
                                    0f, 0f, -1f, 0f, 255f,
                                    0f, 0f, 0f, 1f, 0f
                                )
                            )
                            val p = Paint()
                            p.colorFilter = android.graphics.ColorMatrixColorFilter(cm)
                            v.setLayerType(View.LAYER_TYPE_HARDWARE, p)
                            Log.i(TAG, "invert layer -> g1")
                        }
                        // 文字亮色 -> 深色
                        if (v is TextView) {
                            val c = v.currentTextColor
                            val a = Color.alpha(c)
                            val lum = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000
                            when {
                                lum > 170 && a > 150 -> v.setTextColor(TEXT_DARK)
                                lum > 170 && a > 40 -> v.setTextColor(TEXT_DARK2)
                            }
                        }
                        // 左侧 dock 列 p0：背景同样交给系统 n.l()（TurboLayout.U() 调的就是它），
                        // 不要再挂白卡，否则左侧会跟主面板不一致。仅补 elevation。
                        if (v.javaClass.name == "com.miui.gamebooster.windowmanager.newbox.p0") {
                            v.elevation = 8f * v.resources.displayMetrics.density
                        }
                        // 功能项图标染深
                        if (name == "function_icon" && v is ImageView) {
                            // 用 tint 而非 colorFilter：GifImageView 逐帧 setImageBitmap
                            // 会把 colorFilter 重置掉，tint 则会被平台自动重新应用。
                            applyIconTint(v, 0xFF333333.toInt())
                        }
                        // 【已移除】原先把任何「淡白色 GradientDrawable」重写成 CARD(0x0F000000，
                        // 6% 黑)。该规则在浅色模式下是错的：MaterialToken 玻璃底和原生 7% 白卡片
                        // 本身都是淡白色，被这行主动刷上一层黑，面板自然发灰、与「全部小窗应用」对不上。
                        // 面板背景现在完全交给原生玻璃材质（见 applyMaterialGlass），这里不再插手。
                    }
                }
            )
            Log.i(TAG, "onAttachedToWindow hooked")
        } catch (t: Throwable) {
            Log.w(TAG, "onAttachedToWindow hook fail: $t")
        }
    }

    /** 只模糊面板那块：反射 setBlurRegions(隐藏 API) */
    private fun applyBlurRegion(v: View) {
        try {
            if (v.width <= 0 || v.height <= 0) return
            val root = v.rootView
            val sc = getSurfaceControl(root)
            if (sc == null) {
                Log.w(TAG, "no SurfaceControl")
                return
            }
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            val region = floatArrayOf(
                loc[0].toFloat(), loc[1].toFloat(),
                (loc[0] + v.width).toFloat(), (loc[1] + v.height).toFloat()
            )
            val t = android.view.SurfaceControl.Transaction()
            val m = t.javaClass.getDeclaredMethod(
                "setBlurRegions", android.view.SurfaceControl::class.java, Array<FloatArray>::class.java
            )
            m.isAccessible = true
            m.invoke(t, sc, arrayOf(region))
            t.apply()
            Log.i(TAG, "blur region ok: ${region.joinToString()}")
        } catch (t: Throwable) {
            Log.w(TAG, "applyBlurRegion fail: $t")
        }
    }

    private fun getSurfaceControl(root: View): android.view.SurfaceControl? {
        return try {
            val m1 = View::class.java.getDeclaredMethod("getViewRootImpl")
            m1.isAccessible = true
            val impl = m1.invoke(root) ?: return null
            val m2 = impl.javaClass.getDeclaredMethod("getSurfaceControl")
            m2.isAccessible = true
            m2.invoke(impl) as? android.view.SurfaceControl
        } catch (t: Throwable) {
            Log.w(TAG, "getSurfaceControl fail: $t")
            null
        }
    }

    /** 用 MIUI 模糊 SDK（BlurManager + BlurDrawInfo 动态代理）给面板做真模糊 */
    private fun setupBlur(v: View) {
        try {
            if (v.width <= 0 || v.height <= 0) {
                v.postDelayed({ setupBlur(v) }, 500)
                return
            }
            val cl = v.context.classLoader
            val drawInfoCls = cl.loadClass("com.miui.blur.sdk.backdrop.BlurDrawInfo")
            val managerCls = cl.loadClass("com.miui.blur.sdk.backdrop.BlurManager")
            val styleCls = cl.loadClass("com.miui.blur.sdk.backdrop.n")
            val defaultStyle = styleCls.getField("f").get(null)

            val proxy = Proxy.newProxyInstance(cl, arrayOf(drawInfoCls), InvocationHandler { _, method, args ->
                when (method.name) {
                    "getBlurViewRootImpl" -> viewRootImpl(v)
                    "getWidth" -> v.width
                    "getHeight" -> v.height
                    "getLocationOnScreen" -> {
                        v.getLocationOnScreen(args!![0] as IntArray); null
                    }
                    "getBlurOutline" -> {
                        (args!![0] as Outline).setRect(0, 0, v.width, v.height); null
                    }
                    "getBlurStyle" -> defaultStyle
                    "getRequestedSamplingPeriodNs" -> 20_000_000
                    "postInvalidateOnAnimation" -> {
                        v.postInvalidateOnAnimation(); null
                    }
                    else -> {
                        Log.w(TAG, "unhandled blur method: ${method.name} -> ${method.returnType.name}")
                        when (method.returnType) {
                            Int::class.javaPrimitiveType, Int::class.javaObjectType -> 0
                            Boolean::class.javaPrimitiveType, Boolean::class.javaObjectType -> false
                            Float::class.javaPrimitiveType, Float::class.javaObjectType -> 0f
                            else -> null
                        }
                    }
                }
            })

            val e = managerCls.getDeclaredMethod("e", Context::class.java, drawInfoCls)
            e.isAccessible = true
            Log.i(TAG, "invoking BlurManager.e ...")
            e.invoke(null, v.context, proxy)
            Log.i(TAG, "BlurManager.e ok")

            val b = managerCls.getDeclaredMethod("b", Canvas::class.java, drawInfoCls)
            b.isAccessible = true

            blurDrawInfo = proxy
            blurDrawMethod = b
            Log.i(TAG, "blur sdk registered ${v.width}x${v.height}")
        } catch (t: Throwable) {
            var c: Throwable? = t
            var depth = 0
            while (c != null && depth < 5) {
                Log.w(TAG, "setupBlur fail[$depth]: ${c.javaClass.name}: ${c.message}")
                c = c.cause
                depth++
            }
        }
    }

    private fun viewRootImpl(v: View): Any? = try {
        val m = View::class.java.getDeclaredMethod("getViewRootImpl")
        m.isAccessible = true
        m.invoke(v)
    } catch (t: Throwable) { null }

    private fun hookPanelDraw() {
        try {
            findAndHookMethod(
                "android.view.View", "draw", Canvas::class.java,
                object : IMethodHook {
                    override fun before(param: HookParam) {
                        val v = param.thisObject as? View ?: return
                        if (v !== blurPanel) return
                        val info = blurDrawInfo ?: return
                        val m = blurDrawMethod ?: return
                        try {
                            m.invoke(null, param.args[0], info)
                        } catch (t: Throwable) {
                            Log.w(TAG, "blur draw fail: $t")
                        }
                    }
                }
            )
            Log.i(TAG, "View.draw hooked (blur)")
        } catch (t: Throwable) {
            Log.w(TAG, "draw hook fail: $t")
        }
    }

    /** 复用「全部应用」卡片样式：16dp 圆角 + 80% 半透明白 */
    private fun roundedCard(v: View, radiusDp: Float): GradientDrawable {
        val d = GradientDrawable()
        d.shape = GradientDrawable.RECTANGLE
        d.cornerRadius = radiusDp * v.resources.displayMetrics.density
        d.setColor(0xF2FFFFFF.toInt())
        return d
    }

    /** 诊断：打印子树类名与背景 */
    private fun dumpTree(v: View, depth: Int) {
        if (depth > 25) return
        val bg = v.background
        val bgInfo = when (bg) {
            null -> "null"
            is GradientDrawable -> "Gradient"
            else -> bg.javaClass.simpleName
        }
        val tc = if (v is TextView) {
            val c = v.currentTextColor
            " textColor=#${Integer.toHexString(c)}"
        } else ""
        Log.i(
            TAG,
            "${"  ".repeat(depth)}${v.javaClass.name} id=${idName(v)} bg=$bgInfo " +
                "size=${v.width}x${v.height} alpha=${v.alpha}$tc"
        )
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) dumpTree(v.getChildAt(i), depth + 1)
        }
    }

    private fun idName(v: View): String = try {
        if (v.id != View.NO_ID) v.resources.getResourceEntryName(v.id) else ""
    } catch (t: Throwable) { "" }
}
