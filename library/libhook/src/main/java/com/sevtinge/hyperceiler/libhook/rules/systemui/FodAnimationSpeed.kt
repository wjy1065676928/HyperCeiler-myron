package com.sevtinge.hyperceiler.libhook.rules.systemui

import com.sevtinge.hyperceiler.common.utils.PrefsBridge
import com.sevtinge.hyperceiler.libhook.base.BaseHook
import io.github.lingqiqi5211.ezhooktool.xposed.dsl.afterHookMethod
import io.github.lingqiqi5211.ezhooktool.xposed.dsl.beforeHookMethod
import io.github.lingqiqi5211.ezhooktool.xposed.dsl.getIntField
import io.github.lingqiqi5211.ezhooktool.xposed.dsl.getObjectFieldAs
import io.github.lingqiqi5211.ezhooktool.xposed.dsl.setIntField
import java.io.File

/**
 * 自定义指纹动画的帧间隔，以及从 sdcard 自动部署帧到 SystemUI 私有目录。
 *
 * ## 为什么需要部署这一步
 *
 * SystemUI 只读自己的私有目录：
 *
 *     context.getDir("fods", 0)   →  /data/user_de/0/com.android.systemui/app_fods
 *
 * 它不会去 /sdcard 读。系统原生的路径是「设置里选动画 → MiuiGxzwAnimProvider.copyAnim
 * 跨进程把文件拷进 app_fods → 写 setting」，我们绕过了那个 provider，所以得自己补这一步。
 *
 * 关键在于**在 SystemUI 自己的进程里复制**：进程 uid 就是 app_fods 的属主（10231），
 * 它创建的目录和文件会自动继承正确的属主和 SELinux 上下文
 * （app_data_file:s0:c512,c768），不需要 chown / chcon，也不需要 root。
 *
 * ## 帧间隔为什么固定 16ms
 *
 * doFrame 由 Choreographer 驱动，每帧回调一次，间隔只能是 vsync 的整数倍。做成滑条的话，
 * 用户给的任意毫秒数在换算时必然被量化——120 帧想要 2 秒是 16.7ms/帧（正好 2 个 vsync），
 * 想要 2.5 秒是 20.8ms，卡在 2 和 3 个 vsync 之间，向上或向下取整都会差 0.25 秒以上。
 * 所以固定成 ColorOS 的原生节奏，帧数决定总时长。
 */
object FodAnimationSpeed : BaseHook() {

    private const val TAG = "HyperCeiler.FodSpeed"

    /** 固定帧间隔，与 ColorOS 的 60 帧动画一致。 */
    private const val FIXED_INTERVAL_MS = 16

    /** 用户放素材的地方，由设置页配置。 */
    private const val PREF_PATH = "system_settings_custom_fod_animation_path"
    private const val DEFAULT_PATH = "/sdcard/HyperCeiler/fod_anim"

    /**
     * 帧根目录。
     *
     * 允许用户填相对路径（比如 "主题/指纹"），此时按外部存储根目录理解。
     * 这样不必强制大家在 /sdcard 下建一个本模块专用的文件夹。
     */
    private fun sourceRoot(): File {
        val raw = PrefsBridge.getString(PREF_PATH, DEFAULT_PATH).trim()
        val path = when {
            raw.isEmpty() -> DEFAULT_PATH
            raw.startsWith("/") -> raw
            else -> "/sdcard/$raw"
        }
        return File(path)
    }

    /** fod_animation_path 的第一段，SystemUI 只用第二段当目录名。 */
    private const val PATH_PREFIX = "1"

    override fun init() {
        val managerCls = findClass("com.miui.keyguard.biometrics.fod.MiuiGxzwAnimManager")
            ?: return
        val innerCls = findClass(
            "com.miui.keyguard.biometrics.fod.MiuiGxzwAnimView\$MiuiGxzwAnimViewInternal"
        )

        /*
         * getRecognizingAnimArgs 是每次识别必经的出口，返回的 MiuiGxzwAnimArgs 里就带
         * frameInterval 和帧路径数组。比 hook generalNormalRecognizing 靠得住——那个只在
         * 动画项构造时调一次，触发时机取决于路径是否变过。
         */
        managerCls.afterHookMethod("getRecognizingAnimArgs", Boolean::class.java) { param ->
            runCatching {
                /*
                 * 先无条件部署一次。不能等下面判断出"是自定义动画"再做——
                 * 目录缺失时 SystemUI 已经回退到内置动画，args 里是资源 id，
                 * 那个判断会直接跳过，部署永远没机会执行。
                 */
                currentContext()?.let { deployCurrent(it) }

                val args = param.result ?: return@afterHookMethod
                val frames = args.getObjectFieldAs<Array<*>>("res") ?: return@afterHookMethod
                if (frames.isEmpty() || !looksLikeCustom(frames)) return@afterHookMethod

                val old = args.getIntField("frameInterval")
                setIntField(args, "frameInterval", FIXED_INTERVAL_MS)
                android.util.Log.i(
                    TAG,
                    "  ${frames.size} 帧: 间隔 $old -> $FIXED_INTERVAL_MS ms, " +
                        "总时长 ${frames.size * FIXED_INTERVAL_MS} ms"
                )
            }.onFailure { android.util.Log.e(TAG, "adjust failed", it) }
        }

        /*
         * 选中自定义动画后必须重启 SystemUI 才生效，原因是 MiuiGxzwAnimManager 把结果缓存了：
         *
         *     getRecognizingAnimItem() {
         *         if (!isGxzwAnimTypeValidAndFodAnimEnabled()) return null;
         *         if (mThemeFodAnim) {
         *             if (mThemeAnimItem != null) return mThemeAnimItem;   // ← 缓存，不再读设置
         *             ...按 fod_animation_path 读目录...
         *         }
         *     }
         *
         * mThemeFodAnim 和 mThemeAnimItem 都只在初始化 / 收到回调时更新。用户在设置页改了
         * 选择，SystemUI 这边毫不知情。
         *
         * 每次取动画项前把这两个缓存清掉，让它重新按当前设置读一遍。
         * 只在 path 指向自定义目录时清，避免干扰系统自身的主题动画流程。
         */
        managerCls.beforeHookMethod(
            "getRecognizingAnimItem"
        ) { param ->
            runCatching {
                val self = param.thisObject
                val ctx = currentContext() ?: return@beforeHookMethod
                val path = android.provider.Settings.System.getString(
                    ctx.contentResolver, "fod_animation_path"
                ) ?: return@beforeHookMethod
                if (!path.startsWith("$PATH_PREFIX/")) return@beforeHookMethod

                val theme = android.provider.Settings.System.getInt(
                    ctx.contentResolver, "is_theme_fod_animation", 0
                )
                if (theme != 1) return@beforeHookMethod

                // 让下面的原始逻辑重新读设置、重新建 animItem
                managerCls.getDeclaredField("mThemeAnimItem").apply {
                    isAccessible = true
                    set(self, null)
                }
                managerCls.getDeclaredField("mThemeFodAnim").apply {
                    isAccessible = true
                    setBoolean(self, true)
                }
            }
        }

        if (innerCls != null) keepAnimAlive(innerCls)

        // 启动时主动同步一次：app_fods 里还没有的目录，SystemUI 根本不会去读，
        // 等 getRecognizingAnimArgs 触发就太晚了，得先铺好。
        scheduleInitialDeploy()
    }

    /**
     * 把 sdcard 上所有动画目录同步到 app_fods。
     *
     * 时机上延迟 3 秒：SystemUI 启动初期 context 和数据目录可能还没就绪，
     * 这个 hook 又跑在很早期的阶段，直接做文件操作容易拿到 null。
     */
    private fun scheduleInitialDeploy() {
        runCatching {
            val handler = android.os.Handler(android.os.Looper.getMainLooper())
            handler.postDelayed({
                runCatching {
                    val srcRoot = sourceRoot()
                    if (!srcRoot.isDirectory) return@runCatching

                    val ctx = currentContext() ?: return@runCatching
                    val dstRoot = ctx.getDir("fods", 0)
                    if (dstRoot == null) return@runCatching

                    val dirs = srcRoot.listFiles { f -> f.isDirectory } ?: return@runCatching
                    for (dir in dirs) {
                        val target = File(dstRoot, dir.name)
                        val frames = dir.listFiles { f ->
                            f.isFile && f.name.endsWith(".webp", true)
                        } ?: continue
                        if (frames.isEmpty()) continue

                        val existing = target.list()?.toHashSet() ?: HashSet()
                        val missing = frames.filter { it.name !in existing }
                        if (missing.isEmpty()) continue

                        target.mkdirs()
                        var n = 0
                        for (f in missing) {
                            runCatching {
                                f.inputStream().use { i ->
                                    File(target, f.name).outputStream().use { o -> i.copyTo(o) }
                                }
                                n++
                            }
                        }
                        android.util.Log.i(
                            TAG, "启动同步 ${dir.name}: 补入 $n 帧"
                        )
                    }

                    /*
                     * 反向清理：源目录里已经不存在的动画，app_fods 里那份要删掉。
                     *
                     * 不清理的话，用户删掉 sdcard 上的目录后，列表里仍然能看到它，
                     * 选中后会读到一堆已经不存在的帧。部署只补不删是不够的。
                     */
                    val valid = dirs.map { it.name }.toHashSet()
                    dstRoot.listFiles { f -> f.isDirectory }?.forEach { stale ->
                        if (stale.name !in valid) {
                            stale.deleteRecursively()
                            android.util.Log.i(TAG, "启动清理已移除的动画 ${stale.name}")
                        }
                    }
                }
            }, 3000)
        }
    }

    /** 拿当前进程的 Application。ActivityThread 是 @hide，走反射。 */
    private fun currentContext(): android.content.Context? = runCatching {
        Class.forName("android.app.ActivityThread")
            .getMethod("currentApplication")
            .invoke(null) as? android.content.Context
    }.getOrNull()

    /**
     * 按当前 fod_animation_path 部署，不依赖动画是否加载成功。
     *
     * 这条路径是必需的：app_fods 里没有对应目录时，SystemUI 加载动画直接失败、
     * 静默回退到内置动画，getRecognizingAnimArgs 返回的是资源 id 而不是路径。
     * 只靠那个 hook 的话，一旦目录被删就陷入死循环——没目录就不返回路径，
     * 不返回路径就不部署，不部署就没目录。所以必须有一个不依赖加载结果的入口。
     */
    private fun deployCurrent(ctx: android.content.Context) {
        runCatching {
            val path = android.provider.Settings.System.getString(
                ctx.contentResolver, "fod_animation_path"
            )
            android.util.Log.i(TAG, "deployCurrent: path=$path")
            if (path.isNullOrEmpty()) return@runCatching

            val parts = path.split("/")
            if (parts.size != 2) return@runCatching
            val name = parts[1]
            if (name.isEmpty()) return@runCatching

            val src = File(sourceRoot(), name)
            android.util.Log.i(TAG, "  源 $src exists=${src.isDirectory}")
            if (!src.isDirectory) {
                /*
                 * 源已经没了但 app_fods 里还留着上个版本的目录。这种残骸会让
                 * SystemUI 认为动画有效、实际读到空数据，表现为指纹图标整个消失。
                 * 顺手删掉，下次正常回退到内置动画。
                 */
                val stale = File(ctx.getDir("fods", 0), name)
                if (stale.exists()) {
                    stale.deleteRecursively()
                    android.util.Log.i(TAG, "  清理残留目录 $name")
                }
                return@runCatching
            }

            /*
             * 先确认源里有帧，再建目标目录。
             * 顺序反过来的话，一个空的 / 已被删掉的源目录会在 app_fods 下留一个空壳，
             * 而 SystemUI 看到目录存在就当成有效动画去读，最后什么都读不到。
             */
            val srcFrames = src.listFiles { f -> f.isFile && f.name.endsWith(".webp", true) }
            if (srcFrames.isNullOrEmpty()) {
                android.util.Log.w(TAG, "  源目录无帧，跳过部署")
                return@runCatching
            }

            val target = File(ctx.getDir("fods", 0), name)
            target.mkdirs()

            val existing = target.list()?.toHashSet() ?: HashSet()
            var copied = 0
            for (f in srcFrames) {
                if (f.name in existing) continue
                runCatching {
                    f.inputStream().use { i ->
                        File(target, f.name).outputStream().use { o -> i.copyTo(o) }
                    }
                    copied++
                }.onFailure { android.util.Log.e(TAG, "  复制 ${f.name} 失败", it) }
            }
            android.util.Log.i(
                TAG, "  部署 $name: 补入 $copied 帧, 目标共 ${target.list()?.size ?: 0} 个"
            )
        }.onFailure { android.util.Log.e(TAG, "deployCurrent 失败", it) }
    }

    /**
     * 识别成功后动画被打断的问题。
     *
     * KeyguardUpdateMonitor 抛 onKeyguardAuthen(true) 时会走 drawFingerprintIcon，
     * 而它以 stopAnimation + clearAnimationSurface + draw(静态图) 开头，等于把正在跑的
     * 自定义动画连画布一起清掉，用户只能看到最前面一小段。
     *
     * 不能整段拦掉 drawFingerprintIcon——它同时负责画静态指纹图标，全拦会导致图标不显示、
     * 动画也起不来。做法是播放期间先跳过，用时间窗口判断"是否还在播"，
     * 窗口结束时补一次重绘。
     */
    private fun keepAnimAlive(innerCls: Class<*>) {
        val playing = java.util.concurrent.atomic.AtomicBoolean(false)
        val pending = java.util.concurrent.atomic.AtomicBoolean(false)
        val handler = android.os.Handler(android.os.Looper.getMainLooper())

        innerCls.beforeHookMethod("drawFingerprintIcon", java.lang.Boolean.TYPE) { param ->
            runCatching {
                if (playing.get()) {
                    pending.set(true)
                    param.result = null
                }
            }
        }

        innerCls.afterHookMethod(
            "startAnim",
            findClass("com.miui.keyguard.biometrics.fod.MiuiGxzwAnimManager\$MiuiGxzwAnimArgs")
        ) { param ->
            runCatching {
                val args = param.args[0] ?: return@afterHookMethod
                val res = args.getObjectFieldAs<Array<*>>("res") ?: return@afterHookMethod
                if (res.isEmpty() || !looksLikeCustom(res)) return@afterHookMethod

                /*
                 * 用时间窗口而不是 stopAnimation 来判断播放状态。
                 * draw(int) 内部第一行就是 stopAnimation(false)，拿它当结束信号会在
                 * 播放刚开始时就误判成结束，拦截随之失效。
                 */
                playing.set(true)
                pending.set(false)
                val total = res.size * FIXED_INTERVAL_MS
                handler.postDelayed({
                    runCatching {
                        playing.set(false)
                        if (pending.getAndSet(false)) {
                            innerCls.getDeclaredMethod(
                                "drawFingerprintIcon", java.lang.Boolean.TYPE
                            ).apply { isAccessible = true }.invoke(param.thisObject, false)
                        }
                    }
                }, total.toLong() + 50)
            }
        }
    }

    /** 帧路径里带 app_fods 的才是自定义动画，内置的是资源 id（Integer）。 */
    private fun looksLikeCustom(frames: Array<*>): Boolean =
        frames.firstOrNull() is String &&
            frames.first().toString().contains("app_fods")
}
