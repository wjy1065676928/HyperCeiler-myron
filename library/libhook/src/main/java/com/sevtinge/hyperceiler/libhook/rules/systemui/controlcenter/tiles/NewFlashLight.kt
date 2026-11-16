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
package com.sevtinge.hyperceiler.libhook.rules.systemui.controlcenter.tiles

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.provider.Settings
import com.sevtinge.hyperceiler.common.log.XposedLog
import com.sevtinge.hyperceiler.common.utils.PrefsBridge
import com.sevtinge.hyperceiler.common.utils.ShellUtils
import com.sevtinge.hyperceiler.libhook.appbase.systemui.TileConfig
import com.sevtinge.hyperceiler.libhook.appbase.systemui.TileContext
import com.sevtinge.hyperceiler.libhook.appbase.systemui.TileState
import com.sevtinge.hyperceiler.libhook.appbase.systemui.TileUtils
import com.sevtinge.hyperceiler.libhook.utils.api.MathUtils
import io.github.lingqiqi5211.ezhooktool.core.callMethod
import io.github.lingqiqi5211.ezhooktool.xposed.dsl.beforeHookMethod
import io.github.lingqiqi5211.ezhooktool.xposed.dsl.hookAllConstructors
import org.json.JSONException
import org.json.JSONObject
import kotlin.math.roundToInt
import java.util.concurrent.Executors

/**
 * 手电筒亮度调节磁贴
 *
 * 功能：通过系统亮度滑块调节手电筒亮度
 */
object NewFlashLight : TileUtils() {

    // 手电筒亮度控制文件路径
    private const val TORCH = "/sys/class/leds/yellow:flash-0/brightness"
    private const val FLASH_SWITCH = "/sys/class/leds/led:switch_0/brightness"
    private const val MAX_BRIGHTNESS = "/sys/class/leds/yellow:flash-0/max_brightness"

    // Settings keys
    private const val SETTING_FLASH_ENABLED = "flash_light_enabled"
    private const val SETTING_FLASH_BRIGHTNESS = "flash_light_brightness"
    private const val STATE_CONTEXT = "NewFlashLight.context"
    private const val STATE_CONTROLLER = "NewFlashLight.controller"

    private var mode: Int = 0
    private var lastFlash: Int = -1
    private var isListening: Boolean = false
    private var isHook: Boolean = false
    private var brightnessObserver: ContentObserver? = null
    private val writeExecutor = Executors.newSingleThreadExecutor()

    override fun onCreateTileConfig(): TileConfig {
        return TileConfig.Builder()
            .setTileClass(findClassIfExists("com.android.systemui.qs.tiles.MiuiFlashlightTile"))
            .build()
    }

    override fun init() {
        super.init()
        // 读取配置
        mode = PrefsBridge.getStringAsInt("security_flash_light_switch", 0)


        // 设置文件权限
        setPermission(TORCH)

        // Hook 相关方法
        runCatching { initBrightnessControllerHook() }
            .onFailure { XposedLog.e(TAG, "initBrightnessControllerHook 失败", it) }
        runCatching { hookBrightnessControl() }
            .onFailure { XposedLog.e(TAG, "hookBrightnessControl 失败", it) }
        runCatching { hookBrightnessUtils() }
            .onFailure { XposedLog.e(TAG, "hookBrightnessUtils 失败", it) }


        val restoredContext = getHotReloadRuntimeState(STATE_CONTEXT, Context::class.java)
        val restoredController = getHotReloadRuntimeState(STATE_CONTROLLER, Any::class.java)
        if (restoredContext != null && restoredController != null) {
            setupBrightnessListener(restoredContext, restoredController)
        }
    }

    override fun onUpdateState(ctx: TileContext): TileState? {
        val context = ctx.context
        val flashController = ctx.getField<Any>("flashlightController")
        val isEnabled = flashController?.callMethod("isEnabled") as? Boolean ?: false

        // 同步手电筒状态到 Settings
        if (isEnabled) {
            setFlashLightEnabled(context, 1)
        } else {
            setFlashLightEnabled(context, 0)
        }

        // 返回 null 使用原有状态逻辑
        return null
    }

    /**
     * Hook 亮度控制器构造函数，添加监听
     */
    private fun initBrightnessControllerHook() {
        findClass("com.android.systemui.controlcenter.policy.MiuiBrightnessController")
            .hookAllConstructors {
                after { param ->
                    val context = getObjectField(param.thisObject, "mContext") as? Context
                    if (context != null) {
                        setupBrightnessListener(context, param.thisObject)
                    }
                }
            }
    }

    /**
     * 设置亮度监听器
     */
    private fun setupBrightnessListener(context: Context, controller: Any) {
        if (isListening) {
            XposedLog.d(TAG, "Already listening")
            return
        }


        brightnessObserver = object : ContentObserver(Handler(context.mainLooper)) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                super.onChange(selfChange, uri)

                lastFlash = -1
                isHook = isFlashLightEnabled(context)


                if (isHook) {
                    val brightness = getFlashBrightness(context)

                    if (brightness != null && brightness != "0") {
                        try {
                            val jsonObject = JSONObject(brightness)
                            val flash = jsonObject.getInt("brightness")
                            val slider = jsonObject.getInt("slider")

                            setSliderValue(controller, slider)
                            // 写入亮度值
                            writeFile(flash)
                        } catch (e: JSONException) {
                            XposedLog.e(TAG, "Failed to parse brightness JSON", e)
                        }
                    }
                }
            }
        }

        context.contentResolver.registerContentObserver(
            Settings.System.getUriFor(SETTING_FLASH_ENABLED),
            false,
            brightnessObserver!!
        )
        isListening = true
        registerContentObserverHotReloadCleanup(context.contentResolver, brightnessObserver!!)
        putHotReloadRuntimeState(STATE_CONTEXT, context)
        putHotReloadRuntimeState(STATE_CONTROLLER, controller)
        XposedLog.i(TAG, "Brightness listener set up successfully")
    }

    /**
     * Hook 亮度控制相关方法
     */
    private fun hookBrightnessControl() {
        val lambdaClass = findClassIfExists(
            $$$"com.android.systemui.controlcenter.policy.MiuiBrightnessController$$ExternalSyntheticLambda0"
        )
        lambdaClass?.let {
            it.beforeHookMethod("run") { param ->
                if (isHook) {
                    param.result = null
                }
            }
        }

        val innerClass = findClassIfExists(
            $$"com.android.systemui.controlcenter.policy.MiuiBrightnessController$2"
        )
        innerClass?.let {
            it.beforeHookMethod("run") { param ->
                if (isHook) {
                    param.result = null
                }
            }
        }

        findClass("com.android.systemui.controlcenter.policy.MiuiBrightnessController")
            .beforeHookMethod("onStop", Int::class.java) { param ->
                if (isHook && lastFlash != -1) {
                    val context = getObjectField(param.thisObject, "mContext") as Context
                    val slider = param.args[0] as Int

                    val jsonObject = JSONObject().apply {
                        put("slider", slider)
                        put("brightness", lastFlash)
                    }
                    setFlashBrightness(context, jsonObject.toString())
                }
            }
    }

    /**
     * Hook BrightnessUtils 亮度转换方法
     */
    private fun hookBrightnessUtils() {
        val brightnessUtils = findClassIfExists(
            "com.android.systemui.controlcenter.policy.BrightnessUtils"
        ) ?: return

        val hookGammaConversion = { paramOrder: Boolean ->
            brightnessUtils.beforeHookMethod(
                "convertGammaToLinearFloat",
                if (paramOrder) Int::class.java else Float::class.java,
                Float::class.java,
                if (paramOrder) Float::class.java else Int::class.java,
            ) { param ->
                if (!isHook) return@beforeHookMethod

                var min = param.args[if (paramOrder) 1 else 0] as Float
                var max = param.args[if (paramOrder) 2 else 1] as Float
                val value = param.args[if (paramOrder) 0 else 2] as Int

                // 调整最小值
                if (min < 0.001f) {
                    min = 0.00114514f
                }
                min = (min * 500).roundToInt().toFloat()
                max = (max * 500).roundToInt().toFloat()

                // 计算亮度值
                val brightness = calculateBrightness(brightnessUtils, value, min, max)


                if (brightness > 0) {
                    lastFlash = brightness
                    writeFile(brightness)
                }

                param.result = brightness.toFloat()
            }
        }

        // 尝试两种参数顺序
        runCatching {
            brightnessUtils.getDeclaredMethod(
                "convertGammaToLinearFloat",
                Int::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType
            )
            hookGammaConversion(true)
        }.recoverCatching {
            brightnessUtils.getDeclaredMethod(
                "convertGammaToLinearFloat",
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            )
            hookGammaConversion(false)
        }.onFailure {
            XposedLog.e(TAG, "convertGammaToLinearFloat method not found")
        }
    }

    /**
     * 计算亮度值
     */
    private fun calculateBrightness(
        brightnessUtils: Class<*>,
        value: Int,
        min: Float,
        max: Float
    ): Int {
        val gammaSpaceMax = getStaticIntField(brightnessUtils, "GAMMA_SPACE_MAX")
        val r = getStaticFloatField(brightnessUtils, "R")
        val a = getStaticFloatField(brightnessUtils, "A")
        val b = getStaticFloatField(brightnessUtils, "B")
        val c = getStaticFloatField(brightnessUtils, "C")

        val norm = MathUtils.norm(0.0f, gammaSpaceMax.toFloat(), value.toFloat())
        val exp = if (norm <= r) {
            MathUtils.sq(norm / r)
        } else {
            MathUtils.exp((norm - c) / a) + b
        }

        val finalMin = if (min < 10) 12f else min
        val end = MathUtils.lerpNew(finalMin, max, MathUtils.constrain(exp, 0.0f, 12.0f) / 12.0f)

        var brightness = end.roundToInt()
        val maxBrightness = getMaxBrightness()
        if (maxBrightness != -1 && brightness > maxBrightness) {
            brightness = maxBrightness
        }

        return brightness
    }

    /**
     * 动画设置滑块位置
     */
    private fun setSliderValue(controller: Any, targetValue: Int) {
        runCatching {
            val isUserSliding = getObjectField(controller, "isUserSliding") as? Boolean ?: false
            val sliderController = getObjectField(controller, "mToggleSlidersController") ?: return

            if (!isUserSliding) {
                val initialized = getObjectField(controller, "mControlValueInitialized") as? Boolean ?: false

                if (!initialized) {
                    // 尝试设置值
                    runCatching {
                        callMethod(sliderController, "setValue", targetValue, false)
                    }.recoverCatching {
                        callMethod(sliderController, "setValue", targetValue)
                    }.recoverCatching {
                        setObjectField(sliderController, "sliderValue", targetValue)
                        refreshSliders(sliderController, targetValue)
                    }.onSuccess {
                        XposedLog.d(TAG, "Set slider value successfully")
                    }.onFailure {
                        XposedLog.e(TAG, "Failed to set slider value", it)
                    }

                    setObjectField(controller, "mControlValueInitialized", true)
                }
            }
        }.onFailure {
            XposedLog.e(TAG, "Error in setSliderValue", it)
        }
    }

    private fun refreshSliders(sliderController: Any, value: Int) {
        runCatching {
            val toggleSliders = getObjectField(sliderController, "toggleSliders") ?: return
            val iterator = callMethod(toggleSliders, "iterator") as? Iterator<*> ?: return
            iterator.forEach { slider ->
                runCatching {
                    slider?.let {
                        callMethod(it, "setValue", value)
                    }
                }
            }
        }
    }

    /**
     * 读取最大亮度值
     */
    @Volatile
    private var cachedMaxBrightness = -1

    private fun getMaxBrightness(): Int {
        val cached = cachedMaxBrightness
        if (cached > 0) return cached
        return try {
            val value = ShellUtils.rootExecCmd("cat $MAX_BRIGHTNESS").trim().toInt()
            cachedMaxBrightness = value
            value
        } catch (_: Exception) {
            XposedLog.e(TAG, "读取 max_brightness 失败，回退 255: $MAX_BRIGHTNESS")
            cachedMaxBrightness = 255
            255
        }
    }

    /**
     * 写入亮度值到文件
     */
    private fun writeFile(flash: Int) {
        when (mode) {
            0, 1 -> {
                write(TORCH, flash)
            }
            2 -> {
                zero(TORCH, flash)
            }
            3 -> {
                flashSwitch(TORCH, flash)
            }
        }
    }

    private fun zero(path: String, flash: Int) {
        write(path, 0)
        write(path, flash)
    }

    private fun flashSwitch(path: String, flash: Int) {
        write(path, flash)
        write(FLASH_SWITCH, 1)
        write(FLASH_SWITCH, 0)
    }

    /**
     * 写 sysfs 节点。
     *
     * 优先直接 IO：本机 [TORCH] 权限为 0666/0777，SystemUI 可写，
     * 一次 syscall 即可，滑块每一级都能立刻落盘。
     * 早期版本每次 fork 一个 su 进程，拖动时进程创建开销 + 线程池排队
     * 会让写入成批落后，表现就是"一卡一卡"。
     * 仅在直接写抛异常（SELinux 等）时回退到 root。
     */
    // 持久 root shell：一次 fork，之后每条命令只是一次管道写入。
    // 本机节点标签 sysfs_led_torch，systemui 域无写权限，必须走 root。
    private var rootShell: Process? = null
    private var rootStdin: java.io.DataOutputStream? = null

    @Synchronized
    private fun ensureRootShell(): java.io.DataOutputStream? {
        rootStdin?.let { return it }
        return runCatching {
            val process = ProcessBuilder("su").redirectErrorStream(true).start()
            rootShell = process
            java.io.DataOutputStream(process.outputStream).also { rootStdin = it }
        }.onFailure { XposedLog.e(TAG, "启动 root shell 失败: $it") }.getOrNull()
    }

    private fun write(path: String, value: Int) {
        writeExecutor.submit {

            // 优先持久 root shell：一次 fork，之后每条只是一次管道写入。
            // 不能用 File.exists() 预判：systemui 域对 sysfs_led_torch 没有 stat 权限，
            // exists() 恒为 false，会把所有写入静默跳过。
            val stdin = ensureRootShell()
            if (stdin != null) {
                try {
                    stdin.write("echo $value > $path\n".toByteArray())
                    stdin.flush()
                    return@submit
                } catch (_: Throwable) {
                    runCatching { rootShell?.destroy() }
                    rootStdin = null
                    rootShell = null
                }
            }

            // 兜底：直接写（个别机型 systemui 有此节点写权限）
            runCatching { java.io.File(path).writeText(value.toString()) }
        }
    }

    /**
     * 设置文件权限
     */
    private fun setPermission(path: String) {
        try {
            val checkCommand = "test -e $path && echo exists || echo not_found"
            val result = ShellUtils.execCommand(checkCommand, true).toString()

            if (result.contains("not_found")) {
                XposedLog.e(TAG, "Path does not exist: $path")
                return
            }

            val chmodCommand = "chmod 777 $path"
            val chmodResult = ShellUtils.execCommand(chmodCommand, true).toString()

            if (chmodResult.isNotEmpty() && chmodResult != "null") {
                XposedLog.w(TAG, "Failed to set permissions for $path: $chmodResult")
            }
        } catch (e: Exception) {
            XposedLog.e(TAG, "Exception setting permissions for $path", e)
        }
    }

    /**
     * Settings 辅助方法
     */
    private fun isFlashLightEnabled(context: Context): Boolean {
        return try {
            Settings.System.getInt(context.contentResolver, SETTING_FLASH_ENABLED) == 1
        } catch (_: Settings.SettingNotFoundException) {
            setFlashLightEnabled(context, 0)
            false
        }
    }

    private fun setFlashLightEnabled(context: Context, value: Int) {
        Settings.System.putInt(context.contentResolver, SETTING_FLASH_ENABLED, value)
    }

    private fun getFlashBrightness(context: Context): String? {
        return try {
            Settings.System.getString(context.contentResolver, SETTING_FLASH_BRIGHTNESS)
        } catch (_: Throwable) {
            null
        }
    }

    private fun setFlashBrightness(context: Context, value: String) {
        Settings.System.putString(context.contentResolver, SETTING_FLASH_BRIGHTNESS, value)
    }
}
