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
package com.sevtinge.hyperceiler.libhook.rules.barrage

import android.app.Notification
import android.content.Context
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.service.notification.StatusBarNotification
import com.sevtinge.hyperceiler.common.log.XposedLog
import com.sevtinge.hyperceiler.common.utils.PrefsBridge
import com.sevtinge.hyperceiler.libhook.base.BaseHook
import io.github.lingqiqi5211.ezhooktool.core.findMethod
import io.github.lingqiqi5211.ezhooktool.core.loadClass
import io.github.lingqiqi5211.ezhooktool.xposed.dsl.createBeforeHook
import io.github.lingqiqi5211.ezhooktool.xposed.dsl.getObjectFieldOrNull

/**
 * 弹幕通知使用通知的大图标
 *
 * 原实现（BarrageWindowUtils.addBarrageNotification）只取小图标：
 *     statusBarNotification.getNotification().getSmallIcon().loadDrawable(ctx)
 * 小图标是应用自身的图标，所以微信/QQ 的弹幕永远显示"微信"的图标。
 *
 * 普通通知在通知栏显示发送人头像，走的是 Notification.extras 里的
 * EXTRA_LARGE_ICON / EXTRA_LARGE_ICON_BIG。把它们取出来替换掉即可。
 *
 * 时序：addBarrageNotification 内联调用 createSpannable(Drawable, String)，
 * 后者把 drawable 包进 ImageSpanCentre —— 真正参与绘制的是这个 span，
 * 而不是 BaseBarrage.barrageDrawable 字段。所以在 createSpannable 之前
 * 换掉入参，两者在同一线程内同步调用，用 ThreadLocal 传递即可。
 */
object BarrageLargeIcon : BaseHook() {

    private const val TAG = "BarrageLargeIcon"
    private const val UTILS = "com.xiaomi.barrage.utils.BarrageWindowUtils"

    // 头像相对小图标框的放大倍数，由用户在设置里调节（80%~200%，默认 135%）
    private const val PREF_ICON_SCALE = "barrage_large_icon_scale"
    private const val DEFAULT_ICON_SCALE = 135

    private val pendingDrawable = ThreadLocal<Drawable?>()

    override fun init() {
        // 1. 弹幕生成入口：先把通知的大图标捞出来
        loadClass(UTILS)
            .findMethod { name("addBarrageNotification") }
            .createBeforeHook { param ->
                val context = param.thisObject.getObjectFieldOrNull("mContext") as? Context
                pendingDrawable.set(extractLargeIcon(param.args[0], context))
            }

        // 2. 图标真正进入 ImageSpan 的位置：替换入参
        loadClass(UTILS)
            .findMethod { name("createSpannable") }
            .createBeforeHook { param ->
                val context = param.thisObject.getObjectFieldOrNull("mContext") as? Context
                    ?: return@createBeforeHook
                val original = param.args[0] as? Drawable
                    ?: return@createBeforeHook

                val r = original.bounds
                val density = context.resources.displayMetrics.density
                // bounds 可能为空（部分通知在测量前调用），此时用 18dp 兜底
                val base = if (r.height() > 0) r.height() else (18 * density).toInt()
                val scale = PrefsBridge.getInt(PREF_ICON_SCALE, DEFAULT_ICON_SCALE) / 100f
                val box = (base * scale).toInt().coerceIn(1, 512)
                val cx = if (r.height() > 0) r.centerX() else box / 2
                val cy = if (r.height() > 0) r.centerY() else box / 2

                val target = pendingDrawable.get()?.let { source ->
                    runCatching { source.constantState?.newDrawable() ?: source }.getOrNull()
                } ?: original

                target.setBounds(cx - box / 2, cy - box / 2, cx + box / 2, cy + box / 2)
                param.args[0] = target
                pendingDrawable.remove()
            }
    }

    private fun extractLargeIcon(arg: Any?, context: Context?): Drawable? = runCatching {
        val sbn = arg as? StatusBarNotification ?: return@runCatching null
        val extras = sbn.notification?.extras ?: return@runCatching null
        val icon = (extras.getParcelable(Notification.EXTRA_LARGE_ICON_BIG) as? Icon)
            ?: (extras.getParcelable(Notification.EXTRA_LARGE_ICON) as? Icon)
            ?: return@runCatching null
        icon.loadDrawable(context ?: return@runCatching null)
    }.getOrNull()
}
