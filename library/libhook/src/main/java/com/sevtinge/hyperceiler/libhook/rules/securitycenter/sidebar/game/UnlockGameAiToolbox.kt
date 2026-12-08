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
package com.sevtinge.hyperceiler.libhook.rules.securitycenter.sidebar.game

import android.content.Context
import android.content.pm.PackageManager
import com.sevtinge.hyperceiler.libhook.base.BaseHook
import io.github.lingqiqi5211.ezhooktool.core.findMethod
import io.github.lingqiqi5211.ezhooktool.xposed.dsl.createHook
import java.lang.reflect.Method

/**
 * 解锁游戏工具箱的「AI 游戏服务」磁贴，并隐藏「AI 攻略」磁贴。
 *
 * 磁贴列表由 AbsActiveRepository.getFunctionDataV2() 构建，分两条路径：
 * ```
 * List cloud = absActiveRepository.m(pkg)      // 云端下发的 ActiveModel 列表
 * if (cloud 为空) {
 *     return GTPToolsFunctionManager.getLocalFunctionData(ctx, pkg, i)   // 本地回退
 * }
 * // 云端非空：逐条 ActiveModel.isSupportFunction() 过滤后拼装
 * ```
 *
 * 本地回退列表里本来就写死了两个 AI 条目，它们分别被 m0.b() / m0.a() 拦住：
 * ```
 * 0x98e568 AI Guide  <- m0.b() = sIsAiQaEnable && PrivacyDeclareAndAllowNetworkUtil.isAllowNetwork()
 * 0x98e569 AI 服务    <- m0.a() = sIsAiServiceEnable && aihelper.L.a(ctx) > 0 && aihelper.L.c()
 * ```
 * 这两个静态开关字段由云控下发，且服务端并未给本机型下发 AI 条目
 * （设备 shared_prefs 中搜不到任何 AI functionId），因此实际路径上：
 *   · 云端列表非空时根本不走本地回退，本地那两个 AI 条目无从谈起；
 *   · 云端列表为空时，两个开关恒为 false，AI 条目被过滤掉。
 *
 * 所以光放开 m0 的开关不够 —— 云端路径压根不会调用本地列表。
 * 做法分两层：
 *   1. 只放开 m0.a()（AI 游戏服务）的开关，让本地回退路径能自然构建出该条目；
 *   2. 在唯一出口 getFunctionDataV2() 返回后，先剔除 0x98e568（AI Guide），
 *      再按 functionId 去重地补入 0x98e569（AI 游戏服务）。
 *
 * 注意 m0.b() 是 AI Guide 的开关，这里刻意不去放开它，否则本地回退路径会
 * 重新把 AI Guide 显示出来。
 *
 * ---------------------------------------------------------------------------
 * 【按游戏白名单过滤】
 * 上面两层都是「无差别生效」，会导致任何游戏的工具箱里都冒出 AI 磁贴，
 * 包括官方本来不支持的游戏。
 *
 * 官方白名单的位置（反编译确认）：写在 com.xiaomi.migameservice 的
 * AndroidManifest meta-data 里，键名 venus_gameai_support_apps，逗号分隔：
 * ```
 * com.tencent.tmgp.sgame, com.miHoYo.Yuanshen, com.miHoYo.ys.mi,
 * com.miHoYo.ys.bilibili, com.miHoYo.yuanshencb, com.tencent.tmgp.pubgmhd
 * ```
 * 但 securitycenter 自己并不读它（全 dex 只有一处，且仅拼进日志字符串），
 * 所以这里由我们读出来做过滤，跟着官方元数据走，小米更新白名单后自动同步。
 *
 * 另外注意 m0.a() 本身也拿不到 pkg（无参静态方法，只判断 migameservice 版本号
 * 大于 0），因此放开它对所有游戏都一样；真正的按游戏区分只能在这一层做。
 * ---------------------------------------------------------------------------
 */
object UnlockGameAiToolbox : BaseHook() {

    // 云控开关所在类
    private const val AI_GATE = "com.miui.gamebooster.utils.m0"

    // 磁贴条目模型
    private const val TILE_MODEL = "com.miui.gamebooster.model.n"

    // AI Guide（AI 攻略）—— 只用于剔除，不主动添加
    private const val FUNC_AI_GUIDE = 0x98e568

    // AI 游戏服务
    private const val FUNC_AI_SERVICE = 0x98e569

    private const val RES_AI_SERVICE_TITLE = "game_toolbox_ai_service_title"
    private const val RES_AI_SERVICE_DESC = "game_toolbox_ai_service_desc"
    private const val RES_AI_SERVICE_ICON = "game_toolbox_ai_service_icon"

    // 承载官方白名单的包与 meta 键
    private const val PKG_MIGAMESERVICE = "com.xiaomi.migameservice"
    private const val META_SUPPORT_APPS = "venus_gameai_support_apps"

    override fun useDexKit() = true

    private lateinit var getFunctionDataMethod: Method

    override fun initDexKit(): Boolean {
        // getFunctionDataV2(Context, String, int)List
        // 用 "getFunctionDataV2: " 这行日志做锚点，避免被混淆后的短方法名误匹配
        getFunctionDataMethod = requiredMember("UnlockGameAiToolbox") {
            it.findMethod {
                matcher {
                    addEqString("getFunctionDataV2: ")
                    returnType = "java.util.List"
                }
            }.single()
        }

        // 只放开 m0.a()（AI 游戏服务的开关）。m0.b() 是 AI Guide 的开关，
        // 放开会让 AI Guide 重新出现，因此这里只 hook "a"。
        //
        // 注意：这个开关是无参静态方法，只判断 migameservice 版本号 > 0 且云控开，
        // 拿不到 pkg，所以它对所有游戏一视同仁。按游戏区分由 init() 里的
        // isSupportApp() 白名单负责，两者互不替代：
        //   · 这里保证「白名单内的游戏」能通过官方开关
        //   · init() 保证「白名单外的游戏」不会额外多出磁贴
        runCatching {
            findClass(AI_GATE)
                .findMethod {
                    name("a")
                    paramCount(0)
                }
                .createHook { returnConstant(value = true) }
        }

        return true
    }

    override fun init() {
        getFunctionDataMethod.createHook {
            after {
                @Suppress("UNCHECKED_CAST")
                val list = (it.result as? MutableList<Any>) ?: return@after
                val ctx = (it.args[0] as? Context) ?: return@after
                // args[1] 就是当前游戏的包名，用它做白名单过滤
                val pkg = (it.args[1] as? String) ?: return@after

                // 不在官方白名单里的游戏：一个 AI 磁贴都不给，行为与未装本模块时一致。
                if (!isSupportApp(ctx, pkg)) {
                    // AI Guide 仍要剔除，避免它在白名单外应用里意外露出
                    val guideClass = runCatching {
                        Class.forName(TILE_MODEL, false, ctx.classLoader)
                    }.getOrNull()
                    if (guideClass != null) removeAiGuide(list, guideClass)
                    return@after
                }

                val tileClass = runCatching {
                    Class.forName(TILE_MODEL, false, ctx.classLoader)
                }.getOrNull() ?: return@after

                // 先剔除 AI Guide：无论它来自云端下发还是本地回退，都不显示。
                // 单独 runCatching，避免剔除失败连带跳过下面的添加。
                runCatching { removeAiGuide(list, tileClass) }

                runCatching {
                    list.addTileIfAbsent(
                        ctx, tileClass, FUNC_AI_SERVICE,
                        RES_AI_SERVICE_TITLE, RES_AI_SERVICE_DESC, RES_AI_SERVICE_ICON,
                    )
                }
            }
        }
    }

    /** 剔除 AI Guide 条目（0x98e568），它的 functionId getter 是 e() */
    private fun removeAiGuide(list: MutableList<Any>, tileClass: Class<*>) {
        runCatching {
            list.removeAll { item ->
                runCatching {
                    tileClass.getMethod("e").invoke(item) == FUNC_AI_GUIDE
                }.getOrDefault(false)
            }
        }
    }

    /**
     * 当前游戏是否在官方 AI 白名单里。
     *
     * 白名单来自 com.xiaomi.migameservice 的 meta-data：
     * `venus_gameai_support_apps = "com.tencent.tmgp.sgame,com.miHoYo.Yuanshen,..."`
     *
     * 读不到包 / 读不到键 / 键为空，一律视为不支持（保守策略：宁可不显示，
     * 也不要给不支持的游戏塞一个点了没反应的磁贴）。
     */
    private fun isSupportApp(ctx: Context, pkg: String): Boolean {
        val meta = runCatching {
            val ai = ctx.packageManager.getApplicationInfo(
                PKG_MIGAMESERVICE, PackageManager.GET_META_DATA,
            )
            ai.metaData
        }.getOrNull() ?: return false

        val supported = runCatching { meta.getString(META_SUPPORT_APPS) }.getOrNull()
        if (supported.isNullOrBlank()) return false

        return supported.split(",").any { it.trim() == pkg }
    }

    /**
     * 按 functionId 去重后追加一条 AI 磁贴。
     *
     * 这里完全照搬 q9.a.h() 里构建 AI 条目的写法：
     * ```
     * new model.n(0x98e569, res(game_toolbox_ai_service_title), res(game_toolbox_ai_service_desc), res(game_toolbox_ai_service_icon))
     * ```
     * 注意 model.n 并没有 getFunctionId()，它的 functionId getter 是 e()。
     */
    private fun MutableList<Any>.addTileIfAbsent(
        ctx: Context,
        tileClass: Class<*>,
        functionId: Int,
        titleRes: String,
        descRes: String,
        iconRes: String,
    ) {
        // 云端已下发同 functionId 的条目时不再重复添加
        val exists = any { item ->
            runCatching {
                tileClass.getMethod("e").invoke(item) == functionId
            }.getOrDefault(false)
        }
        if (exists) return

        val titleId = stringResId(ctx, titleRes)
        val iconId = drawableResId(ctx, iconRes)
        // 缺少标题或图标时磁贴会显示异常，宁可跳过
        if (titleId == 0 || iconId == 0) return

        val descId = stringResId(ctx, descRes)
        val tile = tileClass
            .getConstructor(
                Int::class.javaPrimitiveType,
                String::class.java,
                String::class.java,
                Int::class.javaPrimitiveType,
            )
            .newInstance(
                functionId,
                ctx.getString(titleId),
                if (descId == 0) "" else ctx.getString(descId),
                iconId,
            )

        add(tile)
    }

    private fun stringResId(ctx: Context, name: String): Int =
        ctx.resources.getIdentifier(name, "string", ctx.packageName)

    private fun drawableResId(ctx: Context, name: String): Int =
        ctx.resources.getIdentifier(name, "drawable", ctx.packageName)
}
