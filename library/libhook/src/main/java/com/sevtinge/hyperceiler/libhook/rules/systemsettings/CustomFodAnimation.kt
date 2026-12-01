/*
  * This file is part of HyperCeiler.

  * HyperCeiler is free software: you can redistribute it and/or modify
  * it under the terms of the GNU Affero General Public License as
  * published by the Free Software Foundation, either version 3 of the
  * License.

  * This program is distributed in the hope that it will be useful,
  * but WITHOUT ANY WARRANTY; without even the implied warranty of
  * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
  * GNU Affero General Public License for more details.

  * You should have received a copy of the GNU Affero General Public License
  * along with this program.  If not, see <https://www.gnu.org/licenses/>.

  * Copyright (C) 2023-2026 HyperCeiler Contributions
*/
package com.sevtinge.hyperceiler.libhook.rules.systemsettings

import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.widget.ImageView
import com.sevtinge.hyperceiler.common.log.XposedLog
import com.sevtinge.hyperceiler.common.utils.PrefsBridge
import com.sevtinge.hyperceiler.libhook.base.BaseHook
import io.github.lingqiqi5211.ezhooktool.core.callMethod
import io.github.lingqiqi5211.ezhooktool.core.findMethod
import io.github.lingqiqi5211.ezhooktool.xposed.dsl.afterHookMethod
import io.github.lingqiqi5211.ezhooktool.xposed.dsl.beforeHookMethod
import io.github.lingqiqi5211.ezhooktool.xposed.dsl.setIntField
import io.github.lingqiqi5211.ezhooktool.xposed.dsl.getIntField
import io.github.lingqiqi5211.ezhooktool.xposed.dsl.getObjectField
import io.github.lingqiqi5211.ezhooktool.xposed.dsl.getObjectFieldAs
import java.io.File
import java.lang.ref.WeakReference

/**
 * 指纹动画自定义。
 *
 * HyperOS 的指纹动画由 SystemUI 的 `MiuiGxzwAnimManager` 驱动，它读一个平铺的 webp 目录：
 *
 *     Context.getDir("fods", 0) / <name> / *.webp
 *
 * 帧顺序来自 `MiuiGxzwAnimManager$3.compare`，用正则 `.*_(\d+)\.webp` 取数字比较，故文件名须补零。
 *
 * 设置侧两条写入互相覆盖，这是设置页选不到第三方动画的根因：
 *
 *     saveGxzwAnimType(t) → putInt("fod_animation_type", t) + putInt("is_theme_fod_animation", 0)
 *     saveGxzwAnimPath(p) → putString("fod_animation_path", p) + putInt("is_theme_fod_animation", 1)
 *
 * `is_theme_fod_animation` 取「最后一次写的是 type 还是 path」。选中内置项会把它清零，于是自定义
 * 帧永远不生效。所以自定义项选中时必须只写 path。
 *
 * 帧目录固定，用户自行放置 webp：
 *
 *     /sdcard/HyperCeiler/fod_anim/<名字>/fod_00.webp ...
 */
object CustomFodAnimation : BaseHook() {

    /** 自定义项占用的 type 起点。内置动画用了 10..15，从这里起避开冲突。 */
    private const val CUSTOM_TYPE = 100

    /** 用户可配置的帧根目录。 */
    /** 最近一次点击选中的动画名和 type，供 getDefaultAnimType 兜底。 */
    @Volatile
    private var selectedName: String? = null

    @Volatile
    private var selectedType: Int = 0

    private const val PREF_PATH = "system_settings_custom_fod_animation_path"
    private const val DEFAULT_PATH = "/sdcard/HyperCeiler/fod_anim"

    private const val FRAGMENT =
        "com.android.settings.MiuiGxzwAnimSettingsInternalActivity\$MiuiGxzwAnimSettingsFragment"

    /** fod_animation_path 的第一段。SystemUI 只取第二段当目录名，第一段值无所谓。 */
    private const val CUSTOM_PATH_PREFIX = "1"

    /**
     * 动画帧的根目录，由用户在设置里填。
     *
     * 不写死成 /sdcard/HyperCeiler/fod_anim：那会在外部存储根目录留一个只属于本模块的
     * 文件夹，用户往往已经有自己的整理结构（比如按主题分类），没必要为我改。
     *
     * 允许省略前导 /sdcard：多数用户只会填 "主题/指纹" 这种相对路径。
     */
    private fun sourceRoot(): File {
        val raw = PrefsBridge.getString(PREF_PATH, DEFAULT_PATH).trim()
        return File(normalizePath(raw))
    }

    private fun normalizePath(raw: String): String {
        if (raw.isEmpty()) return DEFAULT_PATH
        // 已经是绝对路径就直接用
        if (raw.startsWith("/")) return raw
        // 裸的相对路径按外部存储根目录理解
        return "/sdcard/" + raw
    }

    /** 扫描固定目录：每个含 webp 的子目录是一个动画，目录名即名字。 */
    private fun scanAnimations(): List<File> {
        val root = sourceRoot()
        if (!root.isDirectory) return emptyList()
        return root.listFiles()
            ?.filter { it.isDirectory }
            ?.filter { dir ->
                !dir.listFiles()?.filter { it.isFile && it.name.endsWith(".webp", true) }.isNullOrEmpty()
            }
            ?.sortedBy { it.name }
            ?: emptyList()
    }

    /** 与 `MiuiGxzwAnimManager$3` 的分帧规则一致：取最后一个下划线后的数字。 */
    /**
     * 由目录名派生一个稳定的 type 偏移。
     *
     * 取名字 hash 的低 16 位。碰撞概率极低（同目录下几十个动画），而且即使撞了也只是
     * 两个项互相顶替，不会影响其他项。比下标稳定得多。
     */
    private fun typeOf(name: String): Int {
        var h = 0
        for (c in name) h = h * 31 + c.code
        return (h and 0xFFFF)
    }

    private fun frameIndex(name: String): Int =
        name.substringBeforeLast('.').substringAfterLast('_').toIntOrNull() ?: Int.MAX_VALUE

    private fun firstFrame(dir: File): File? =
        dir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".webp", true) }
            ?.minByOrNull { frameIndex(it.name) }

    override fun init() {
        android.util.Log.i(TAG, "init ENTERED root=${sourceRoot().absolutePath} exists=${sourceRoot().exists()}")
        val itemCls = findClass(
            "com.android.settings.MiuiGxzwAnimSettingsInternalActivity\$GxzwAnimItem"
        )
        /*
         * nameRes 必须是有效字符串资源。传 0 会让 handleGxzwAnimItem 里的
         * resources.getString(0) 直接抛 Resources$NotFoundException，滑到自定义项就崩。
         * 这里取系统 settings 的 app_name 作为占位，真实名字在缩略图 hook 里用
         * setContentDescription 覆盖。
         */
        val placeholderNameRes = runCatching {
            Class.forName("com.android.settings.R\$string")
                .getField("app_name")
                .getInt(null)
        }.getOrDefault(0)

        val regularCtor = itemCls.getDeclaredConstructor(
            Int::class.javaPrimitiveType,
            String::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType
        ).apply { isAccessible = true }

        /*
         * 列表构建完成后追加自定义项。用 after 而非改参数：updateGxzwAnimList 内部会按
         * subjectUuid 把传入列表与适配器现有项做合并，直接改参数会被那次合并吞掉。
         */
        "$FRAGMENT\$GxzwAnimListRunnable".afterHookMethod(
            "updateGxzwAnimList",
            ArrayList::class.java
        ) { param ->
            runCatching {
                val animations = scanAnimations()
                if (animations.isEmpty()) {
                    android.util.Log.i(TAG, "no frames under ${sourceRoot().absolutePath}")
                    return@afterHookMethod
                }
                /*
                 * 必须改适配器的 mItemList，而不是 param.args[0]。
                 *
                 * updateGxzwAnimList 的参数是 provider 返回的列表，它的合并逻辑是「找出适配器现有
                 * 分类里没有的项再 addAll」，且只在 products 数量不同时才写回。往参数里塞项，会在
                 * 那次数量对比里被吞掉，UI 上什么都不出现。
                 */
                val fragment = param.thisObject
                    .getObjectFieldAs<WeakReference<*>>("mFragmentWeakReference")
                    .get() ?: return@afterHookMethod
                val adapter = fragment.getObjectField("mGxzwAnimCategoryAdapter")
                    ?: return@afterHookMethod
                val adapterCategories = adapter.getObjectFieldAs<MutableList<Any>>("mItemList")
                val category = adapterCategories.firstOrNull() ?: return@afterHookMethod
                @Suppress("UNCHECKED_CAST")
                val products = category.getObjectFieldAs<MutableList<Any>>("products")

                // 重复进页面时先摘掉上一轮的注入项，否则每进一次就多一批。
                products.removeAll { item ->
                    (item.getIntField("type")) >= CUSTOM_TYPE
                }

                animations.forEach { dir ->
                    /*
                     * type 用目录名派生，不用下标。
                     *
                     * 系统靠 type 记住"当前选的是哪个"，而 type 是写进 settings 的
                     * fod_animation_type。如果按数组下标算，新增或删除一个目录会让后面所有项
                     * 的 type 平移，之前存下的 type 就指向了别的动画——重启后看起来像"跳回第一个"。
                     * 目录名不变，派生出的 type 就不变。
                     *
                     * 取值落在 [CUSTOM_TYPE, CUSTOM_TYPE + 0xFFFF]，和内置的 10..15 不会撞。
                     */
                    products.add(
                        regularCtor.newInstance(
                            CUSTOM_TYPE + typeOf(dir.name), dir.name, placeholderNameRes, 0
                        )
                    )
                }
                android.util.Log.i(
                    TAG,
                    "injected ${animations.size}: " + animations.joinToString { it.name }
                )

                // updateAdapter 内部会 post 到 UI Handler，和系统自身刷新走同一条路。
                // 它是 private，扩展 callMethod 未必能命中，因此走反射。
                runCatching {
                    param.thisObject.javaClass
                        .getDeclaredMethod("updateAdapter", Int::class.javaPrimitiveType)
                        .apply { isAccessible = true }
                        .invoke(param.thisObject, 0)
                }.onFailure { e ->
                    android.util.Log.w(TAG, "updateAdapter failed, fallback notify", e)
                    adapter.callMethod("notifyDataSetChanged")
                }
            }.onFailure { android.util.Log.e(TAG, "inject failed", it) }
        }

        /*
         * 缩略图。内置项走 setImageResource(animDrawable)，而自定义项的 animDrawable 是 0，
         * 会渲染成空白。绑定完成后用目录首帧替换。
         */
        /*
         * handleGxzwAnimItem 会执行 resources.getString(item.nameRes)，nameRes 为 0 时抛
         * Resources$NotFoundException，直接把设置进程带崩。自定义项的 nameRes 在构造时拿不到
         * 合适资源，所以在这里兜底：发现是自定义项就先把 nameRes 换成一定存在的资源。
         *
         * android.R.string.ok 属于 framework，任何进程都能解析，不依赖 settings 的 R 类。
         */
        "$FRAGMENT\$GxzwAnimViewHolder".beforeHookMethod(
            "handleGxzwAnimItem",
            itemCls
        ) { param ->
            runCatching {
                val item = param.args[0] ?: return@beforeHookMethod
                if (item.getIntField("type") < CUSTOM_TYPE) return@beforeHookMethod
                if (item.getIntField("nameRes") == 0) {
                    setIntField(item, "nameRes", android.R.string.ok)
                }
            }.onFailure { android.util.Log.e(TAG, "patch nameRes failed", it) }
        }

        "$FRAGMENT\$GxzwAnimViewHolder".afterHookMethod(
            "handleGxzwAnimItem",
            itemCls
        ) { param ->
            runCatching {
                val item = param.args[0] ?: return@afterHookMethod
                val type = item.getIntField("type")
                if (type < CUSTOM_TYPE) return@afterHookMethod

                // video 字段存的是目录名
                val name = item.getObjectField("video") as? String
                    ?: return@afterHookMethod
                val frame = firstFrame(File(sourceRoot(), name))
                    ?: return@afterHookMethod
                val icon = param.thisObject
                    .getObjectFieldAs<ImageView>("mGxzwAnimIcon")
                val bitmap = BitmapFactory.decodeFile(frame.absolutePath)
                    ?: return@afterHookMethod
                icon.setImageDrawable(BitmapDrawable(icon.resources, bitmap))
            }.onFailure { android.util.Log.e(TAG, "thumbnail failed", it) }
        }

        /*
         * 点击选中。
         *
         * performItemClick 里按 item 类型分两支：
         *
         *     GxzwAnimItem      → saveGxzwAnimType(type)   → 同时把 is_theme_fod_animation 写 0
         *     GxzwAnimThemeItem → saveGxzwAnimPath("uuid/uuid") → 把 is_theme_fod_animation 写 1
         *
         * 自定义项是 GxzwAnimItem，会走第一支，标志被清零后 SystemUI 根本不看自定义帧。
         * 所以在 after 阶段补写一次 path，把标志重新拉回 1。
         *
         * 注意不能反过来在 before 里拦掉 saveGxzwAnimType：那一支同时负责更新 mType 和列表
         * 选中态，拦掉会让界面上的选中项不跟手。
         */
        /*
         * 重新进入设置页时，选中态会跳回第一项。
         *
         * 原因是 selectDefaultAnimType() 做了这两件事：
         *
         *     mType = GxzwAnimSettingHelper.getDefaultAnimType();
         *     mCurrentSelection = 0;
         *     ...再遍历分类找 item.type == mType 的那一项...
         *
         * 内置动画的 type 是 10..15，而注入项是 100 + 目录名hash，永远匹配不上，
         * 所以选中态停在 0。这里把 getDefaultAnimType 的结果改成当前 path 对应的
         * 自定义 type，匹配就能命中了。
         */
        val helperCls = findClass(
            "com.android.settings.MiuiGxzwAnimSettingsInternalActivity" +
                "$" + "GxzwAnimSettingHelper"
        )
        helperCls?.afterHookMethod("getDefaultAnimType") { param ->
            runCatching {
                val ctx = currentContext() ?: return@afterHookMethod
                val path = android.provider.Settings.System.getString(
                    ctx.contentResolver, "fod_animation_path"
                ) ?: return@afterHookMethod
                if (!path.startsWith("$CUSTOM_PATH_PREFIX/")) return@afterHookMethod

                val name = path.substringAfter('/')
                if (name.isEmpty()) return@afterHookMethod
                // 目录必须真实存在，否则算出来的 type 指向一个不存在的项
                if (!File(sourceRoot(), name).isDirectory) return@afterHookMethod

                // 刚点过就用点的那个，避免读到延迟未落盘的旧 path
                val t = if (selectedName == name && selectedType > 0) {
                    selectedType
                } else {
                    CUSTOM_TYPE + typeOf(name)
                }
                param.result = t
                android.util.Log.i(TAG, "getDefaultAnimType -> $t ($name)")
            }
        }


        // 观察描边判定：打印每个项拿到的 type 与当时的 mType
        runCatching {
            val vhCls = findClass(
                "com.android.settings.MiuiGxzwAnimSettingsInternalActivity" +
                    "$" + "MiuiGxzwAnimSettingsFragment" + "$" + "GxzwAnimViewHolder"
            )
            vhCls?.afterHookMethod(
                "bindDrawable",
                java.lang.Integer.TYPE,
                java.lang.Integer.TYPE,
                Class.forName(
                    "com.android.settings.MiuiGxzwAnimSettingsInternalActivity" + "$" + "GxzwAnim"
                )
            ) { param ->
                runCatching {
                    val item = param.args[2]
                    val t = item?.let {
                        it.javaClass.getField("type").apply { isAccessible = true }.getInt(it)
                    } ?: -1
                    if (t < CUSTOM_TYPE) return@afterHookMethod
                    val frag = param.thisObject.let {
                        it.javaClass.getDeclaredField("this\$0").apply { isAccessible = true }.get(it)
                    }
                    val mType = frag.javaClass.getDeclaredField("mType")
                        .apply { isAccessible = true }.getInt(frag)
                    val style = frag.javaClass.getDeclaredField("mCurrentStyle")
                        .apply { isAccessible = true }.getInt(frag)
                    android.util.Log.i(
                        TAG, "bindDrawable item.type=$t mType=$mType style=$style 匹配=${t == mType}"
                    )
                }
            }
        }

        /*
         * 收描边。
         *
         * bindDrawable 里画不画蓝框走的是 miuix 的 AnimState 渐变：
         *
         *     if (item.type == mType && mCurrentStyle == parentPos) applyAnimation("show")
         *     else                                                   applyAnimation("hide")
         *
         * hide 有 setMinDuration(200ms)。切换动画时旧项的 hide 一旦被打断（列表重绑、
         * 窗口重组都会打断），画面就停在"框还在"的中间态，于是两个框同时存在。
         *
         * 动画层没法可靠地打断重来，所以在 bind 之后把描边框的透明度直接钉成正解：
         * 命中的置 1，不命中的置 0，瞬时生效、不参与动画。
         */
        "$FRAGMENT\$GxzwAnimViewHolder".afterHookMethod(
            "bindDrawable",
            java.lang.Integer.TYPE,
            java.lang.Integer.TYPE,
            itemCls
        ) { param ->
            runCatching {
                val item = param.args.getOrNull(2) ?: return@afterHookMethod
                val t = item.getIntField("type")
                val frag = param.thisObject.getObjectField("this\$0") ?: return@afterHookMethod
                val mType = frag.getIntField("mType")
                val frame = param.thisObject.getObjectFieldAs<android.view.View>("mGxzwAnimIconFrame")
                frame?.alpha = if (t == mType) 1f else 0f
            }.onFailure { android.util.Log.e(TAG, "收描边失败", it) }
        }

        "$FRAGMENT".afterHookMethod(
            "performItemClick",
            android.view.View::class.java
        ) { param ->
            runCatching {
                val view = param.args[0] as? android.view.View ?: return@afterHookMethod
                val positions = view.tag as? Array<*> ?: return@afterHookMethod
                val parentPos = (positions.getOrNull(0) as? String)?.toIntOrNull()
                    ?: return@afterHookMethod
                val childPos = (positions.getOrNull(1) as? String)?.toIntOrNull()
                    ?: return@afterHookMethod

                val adapter = param.thisObject.getObjectField("mGxzwAnimCategoryAdapter")
                    ?: return@afterHookMethod
                val category = adapter.getObjectFieldAs<List<Any>>("mItemList")
                    .getOrNull(parentPos) ?: return@afterHookMethod
                val item = category.getObjectFieldAs<List<Any>>("products")
                    .getOrNull(childPos) ?: return@afterHookMethod

                val type = item.getIntField("type")
                if (type < CUSTOM_TYPE) return@afterHookMethod

                val name = item.getObjectField("video") as? String
                    ?: return@afterHookMethod
                applyCustomAnimation(param.thisObject, name, type)

                /*
                 * 让描边跟着点击走。
                 *
                 * bindDrawable 里画不画蓝框，判断的是 item.type == fragment.mType，
                 * 跟 mCurrentSelection 无关。所以只要 mType 和当前点击项一致，
                 * 界面上就只有一个框。
                 *
                 * 之前的问题：getDefaultAnimType 的 hook 会在 selectDefaultAnimType()
                 * 时按 settings 里的 path 返回 type，而那个 path 可能还是上一次的选择，
                 * 于是 mType 被刷回旧值——旧项有框、新项也被系统标了一次，两个都亮。
                 *
                 * 这里在点击后直接把 mType 钉成点击项的 type，并让相关位置重绘。
                 * 顺序上放在 applyCustomAnimation 之后，保证 settings 已经写好。
                 */
                runCatching {
                    setIntField(param.thisObject, "mType", type)
                    setIntField(param.thisObject, "mCurrentSelection", childPos)
                    setIntField(param.thisObject, "mCurrentStyle", parentPos)
                    /*
                     * 刷新整行。
                     *
                     * 只改字段不重绘的话，之前那个项的 View 还保留着"已选中"的描边状态——
                     * bindDrawable 只在 onBindViewHolder 时按当时的 mType 做一次判定，
                     * 字段改了但 View 没重新 bind，旧描边就留在屏幕上，形成两个框。
                     *
                     * 整行 notifyDataSetChanged 会让每个子项重新 bind，按新的 mType
                     * 重新判定一遍，只有一个能命中。
                     */
                    var vp: android.view.ViewParent? = view.parent
                    var rv: androidx.recyclerview.widget.RecyclerView? = null
                    while (vp != null) {
                        if (vp is androidx.recyclerview.widget.RecyclerView) { rv = vp; break }
                        vp = vp.parent
                    }
                    rv?.adapter?.notifyDataSetChanged()

                    /*
                     * 再来一次，延迟 250ms。
                     *
                     * bindDrawable 里的描边不是瞬时开关，而是 miuix 的 AnimState 渐变：
                     *
                     *     if (item.type == mType && mCurrentStyle == parentPos) applyAnimation("show")
                     *     else                                                   applyAnimation("hide")
                     *
                     * hide 的 setMinDuration 是 200ms。点击时新项开始 show、旧项开始 hide，
                     * 两个动画交错进行；如果这中间又有一次 bind（比如 notifyDataSetChanged
                     * 触发重绑），旧项的 hide 会被打断在中间态，看上去就是一个没退掉的框。
                     *
                     * 等动画走完再刷一次，每个子项重新 bind 并按当时的 mType 重新判定，
                     * 不匹配的那项会重新执行完整的 hide。
                     */
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                        runCatching { rv?.adapter?.notifyDataSetChanged() }
                    }, 250)
                }
            }.onFailure { android.util.Log.e(TAG, "click hook failed", it) }
        }
    }

    /**
     * 把某个自定义目录设为当前指纹动画。
     *
     * 只写 path，不写 type：`saveGxzwAnimType` 会把 `is_theme_fod_animation` 覆写成 0，
     * 而 `saveGxzwAnimPath` 会写成 1。必须让 path 那次写入成为最后一次，顺序不能颠倒。
     */
    private fun applyCustomAnimation(fragment: Any, name: String, type: Int) {
        val resolver = fragment.getObjectFieldAs<android.content.Context>("mActivity")?.contentResolver

        /*
         * settings 进程跑在受限制的 SELinux 域里，调不动 su（Cannot run program "su":
         * error=13），因此这里不搬帧。只负责把设置写对，搬运交给 SystemUI 侧的 hook——
         * 那个进程本身就是 platform_app，能写自己的 app_fods。
         *
         * 顺序很重要：path 那次写入会把 is_theme_fod_animation 置 1，必须让它成为最后一次。
         */
        val path = "$CUSTOM_PATH_PREFIX/$name"
        settingsPut("putStringForUser", resolver, "fod_animation_path", path)
        settingsPut("putIntForUser", resolver, "is_theme_fod_animation", 1)
        /*
         * 记下本次选择的 type。
         *
         * getDefaultAnimType 的 hook 会优先用这个值，而不是现场读 settings 的 path——
         * ContentResolver 的写入到读回有短暂延迟，同一帧内读到的可能还是上一个 path，
         * 那会让 selectDefaultAnimType 把 mType 刷回旧值，界面上留下两个选中框。
         */
        selectedType = type
        selectedName = name
        /*
         * fod_animation_type 必须写，且必须非 0。
         *
         * SystemUI 那边判断要不要用自定义动画，走的是：
         *
         *     isGxzwAnimTypeValidAndFodAnimEnabled() { return mGxzwAnimType != 0 && mFodAnimEnabled; }
         *
         * mGxzwAnimType 读的就是这个键。不写的话它是 0，判断直接 false，静默回退内置动画。
         * 这也是「选完必须重启 SystemUI 才生效」和「重启后跳回第一个」的根因——重启后重新
         * 读一次设置，读到的 type 是 0，自然当没选。
         */
        settingsPut("putIntForUser", resolver, "fod_animation_type", type)
        android.util.Log.i(TAG, "applied custom animation [$name] type=$type path=$path")
    }

    /** 调用 Settings.System 的 @hide 写入方法。 */
    private fun settingsPut(method: String, resolver: Any?, key: String, value: Any) {
        runCatching {
            val cls = Class.forName("android.provider.Settings\$System")
            val m = cls.declaredMethods.first {
                it.name == method && it.parameterTypes.size == 4
            }
            m.isAccessible = true
            m.invoke(null, resolver, key, value, 0)
            android.util.Log.i(TAG, "settings $method $key=$value ok")
        }.onFailure {
            android.util.Log.e(TAG, "settings $method $key failed", it)
        }
    }

    /** 拿当前进程的 Application（设置页进程）。ActivityThread 是 @hide，走反射。 */
    private fun currentContext(): android.content.Context? = runCatching {
        Class.forName("android.app.ActivityThread")
            .getMethod("currentApplication").invoke(null) as? android.content.Context
    }.getOrNull()

    private const val TAG = "HyperCeiler.FodAnim"
}
