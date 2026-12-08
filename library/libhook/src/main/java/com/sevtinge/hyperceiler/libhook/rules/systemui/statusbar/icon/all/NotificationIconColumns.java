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
package com.sevtinge.hyperceiler.libhook.rules.systemui.statusbar.icon.all;


import static com.sevtinge.hyperceiler.libhook.utils.api.DeviceHelper.System.isMoreAndroidVersion;

import android.content.Context;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.provider.Settings;

import com.sevtinge.hyperceiler.common.log.XposedLog;
import com.sevtinge.hyperceiler.common.utils.PrefsBridge;
import com.sevtinge.hyperceiler.libhook.base.BaseHook;
import io.github.lingqiqi5211.ezhooktool.xposed.java.IMethodHook;

import io.github.lingqiqi5211.ezhooktool.xposed.common.HookParam;

public class NotificationIconColumns extends BaseHook {

    private static final String TAG = "NotificationIconColumns";

    private static final String STATE_CONTEXT = "NotificationIconColumns.context";
    private static final String STATE_USER_ID = "NotificationIconColumns.userId";

    /**
     * 系统设置里真正控制状态栏通知图标个数的 key。
     * 与小米设置页「通知与状态栏 → 图标自定义显示 → 通知图标显示个数」是同一项。
     */
    private static final String KEY_SYSTEM_ICON_COUNT = "status_bar_show_notification_icon";

    /** 本模块设置项：用户想要的通知图标显示个数 */
    private static final String PREF_MAXIMUM = "system_ui_status_bar_notification_icon_maximum";

    private Context mContext;
    private int mCurrentUserId;
    private boolean mObserverRegistered;

    @Override
    public void init() {
        int maxIconsNum = PrefsBridge.getInt(PREF_MAXIMUM, 1);
        initHooks(maxIconsNum);

        mContext = getHotReloadRuntimeState(STATE_CONTEXT, Context.class);
        Integer restoredUserId = getHotReloadRuntimeState(STATE_USER_ID, Integer.class);
        if (restoredUserId != null) {
            mCurrentUserId = restoredUserId;
        }
        if (mContext != null) {
            registerObserver(mContext);
            // 关键：把本模块的设置写成系统设置，新架构读的是这个值。
            applyIconCount(mContext, maxIconsNum);
        }
    }

    /**
     * 把「通知图标显示个数」写进系统设置。
     *
     * 【为什么必须这么做】
     * Android 17 的 SystemUI 把状态栏通知图标区迁到了 MVVM 架构，数量上限完全由
     * Settings.System.status_bar_show_notification_icon 驱动（运行时验证）：
     *
     *     Settings.System.status_bar_show_notification_icon
     *         -> NotificationIconContainerStatusBarViewModel.icons
     *             -> NotificationIconsViewData(iconLimit = 该值)
     *
     * 而旧实现只 hook NotificationIconContainer 的 mMaxIcons 字段——那个字段在新架构里
     * 已是死字段（全类只有 toString() 等调试代码读它），改了完全不影响 iconLimit。
     * 实测：mMaxIcons 已被改成 6，iconLimit 仍恒为 3。
     *
     * 所以改为直接写系统设置。这个值本来也就是小米设置页
     * 「通知与状态栏 - 图标自定义显示 - 通知图标显示个数」所控制的同一项，
     * 写它等价于用户手动在系统设置里改，SystemUI 会自己监听并刷新。
     */
    private void applyIconCount(Context context, int count) {
        if (context == null) return;
        try {
            // putIntForUser 是 @hide，必须反射调用（直接编译不过）
            callStaticMethod(Settings.System.class, "putIntForUser",
                context.getContentResolver(), KEY_SYSTEM_ICON_COUNT, count, mCurrentUserId);
        } catch (Throwable t) {
            XposedLog.w(TAG, getPackageName(), "applyIconCount failed: " + t);
        }
    }

    private void initHooks(int maxIconsNum) {
        String observerClass = isMoreAndroidVersion(36)
            ? "com.android.systemui.statusbar.policy.StatusBarIconObserver"
            : "com.android.systemui.statusbar.policy.NotificationIconObserver";

        hookAllConstructors(observerClass, new IMethodHook() {
            @Override
            public void after(HookParam param) {
                mContext = (Context) getObjectField(param.getThisObject(), "mContext");
                mCurrentUserId = (int) getObjectField(param.getThisObject(), "mCurrentUserId");
                putHotReloadRuntimeState(STATE_CONTEXT, mContext);
                putHotReloadRuntimeState(STATE_USER_ID, mCurrentUserId);
                registerObserver(mContext);
                // 拿到 Context 后立刻把设置同步进系统值，不依赖后续任何回调
                applyIconCount(mContext, maxIconsNum);
            }
        });

        findAndHookMethod(observerClass + "$1", "onUserChanged", int.class, Context.class, new IMethodHook() {
            @Override
            public void before(HookParam param) {
                mCurrentUserId = (int) param.getArgs()[0];
                putHotReloadRuntimeState(STATE_USER_ID, mCurrentUserId);
                applyIconCount(mContext, maxIconsNum);
            }
        });

        // ---- 旧架构兼容（Android 16 及以下）----
        // 老版本 SystemUI 没有 ViewModel 那套，数量上限确实走 NotificationIconContainer
        // 的 mMaxIcons。这里保留原 hook，按 SDK 版本判断是否安装，避免在老系统上失效。
        //
        // 注意：Android 17 上这段是无效的（mMaxIcons 已成死字段），数量由系统设置控制，
        // 所以新版走 applyIconCount()。两套并存不冲突。
        if (!isMoreAndroidVersion(36)) {
            IMethodHook setMaxIconsHook = new IMethodHook() {
                @Override
                public void before(HookParam param) {
                    // 官方 setMaxIconsAmount(int) 会同步写三个字段：
                    //   mMaxIcons            数量上限（旧架构实际读这个）
                    //   mMaxStaticIcons      溢出判定辅助
                    //   mInject.showNotificationIcons   animationAllowed() 用
                    Object container = param.getThisObject();
                    setObjectField(container, "mMaxIcons", maxIconsNum);
                    setObjectField(container, "mMaxStaticIcons", maxIconsNum);
                    Object inject = getObjectField(container, "mInject");
                    if (inject != null) {
                        setObjectField(inject, "showNotificationIcons", maxIconsNum);
                    }
                }
            };

            String containerClass = "com.android.systemui.statusbar.phone.NotificationIconContainer";
            findAndHookMethod(containerClass, "calculateIconXTranslations", setMaxIconsHook);
            findAndHookMethod(containerClass, "onMeasure", int.class, int.class, setMaxIconsHook);
        }

        hideOverflowDot();
    }

    /**
     * 隐藏状态栏通知图标末尾的「三个点」(dot)。
     *
     * 【它是什么 —— 反编译 SystemUI 确认】
     * 既不是独立 View，也不是 NotificationIconContainer 画的，而是
     * StatusBarIconView 自己在 onDraw 里画出来的：
     *
     *   StatusBarIconView.onDraw:
     *     0028: iget mDotAppearAmount    非 0 才继续
     *     002e: iget mVisibleState       必须 == 1
     *     0033: iget mDecorColor         → Color.alpha()
     *     004c: getWidth() / 4           ← 三个点的间距就靠这个算
     *     0070/008f/0093: drawCircle ×3  ← 中心的点和左右两个点
     *
     * 驱动它的动画走 FloatProperty，但最终仍会落到 setDotAppearAmount：
     *
     *   ObjectAnimator.ofFloat(this, DOT_APPEAR_AMOUNT, old, new)
     *     → DOT_APPEAR_AMOUNT.setValue()
     *       → setDotAppearAmount(F)V
     *
     * 【实现】
     * hook 该 setter，把非 0 入参强制改成 0。setter 内部「新旧值不同才写入 +
     * invalidate()」，所以传 0 会立刻触发重绘并把点清掉。
     */
    private void hideOverflowDot() {
        String iconViewClass = "com.android.systemui.statusbar.StatusBarIconView";
        findAndHookMethod(iconViewClass, "setDotAppearAmount", float.class,
            new IMethodHook() {
                @Override
                public void before(HookParam param) {
                    Object[] args = param.getArgs();
                    if (args == null || args.length == 0) return;
                    float v = (Float) args[0];
                    if (v != 0f) {
                        args[0] = 0f;
                    }
                }
            });
    }

    /**
     * 监听系统设置变化。
     *
     * 这个 key 现在由我们写入，理论上不会自己变；但用户在小米设置页里手动改
     * 「通知图标显示个数」时会走同一条设置，此时以本模块的配置为准重新写回，
     * 保证两者不打架（模块设置优先）。
     */
    private void registerObserver(Context context) {
        if (context == null || mObserverRegistered) return;
        ContentObserver observer = new ContentObserver(new Handler(context.getMainLooper())) {
            @Override
            public void onChange(boolean selfChange, Uri uri) {
                int want = PrefsBridge.getInt(PREF_MAXIMUM, 1);
                int current = -1;
                try {
                    Object v = callStaticMethod(Settings.System.class, "getIntForUser",
                        mContext.getContentResolver(), KEY_SYSTEM_ICON_COUNT, -1, mCurrentUserId);
                    if (v instanceof Integer) current = (Integer) v;
                } catch (Throwable ignored) {
                }
                if (current != want) {
                    applyIconCount(mContext, want);
                }
            }
        };

        context.getContentResolver().registerContentObserver(
            Settings.System.getUriFor(KEY_SYSTEM_ICON_COUNT),
            false, observer
        );
        mObserverRegistered = true;
        registerContentObserverHotReloadCleanup(context.getContentResolver(), observer);
    }
}
