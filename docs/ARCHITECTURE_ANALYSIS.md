# HyperCeiler 项目架构详解

> 分析时间：2026-12-02
> 版本：2.10.166 · 分支 `main` · HEAD `a4ea9522a`
> 代码规模：Java/Kotlin 168,848 行 · C/C++/ASM 65,197 行 · 合计约 23.4 万行

## 一、这是什么

HyperCeiler 是面向小米 HyperOS 的 **Xposed/LSPosed 模块**，通过 hook MIUI/HyperOS 系统应用与框架，
提供大量 UI 与行为定制。核心矛盾是：**目标实现不公开、随版本变化、且跑在关键系统进程里**。
整个架构几乎都是围绕这三件事设计的。

## 二、模块划分

| 模块 | 源文件 | 行数 | 职责 |
|---|---|---|---|
| `library/libhook` | 936 | 120,579 | 全部 hook 逻辑。项目绝对主体 |
| `app` | 139 | — | UI 壳 + native C++ |
| `library/core` | 137 | — | 设置界面、版本兼容提示、prefs 定义 |
| `library/provision` | 50 | — | 预置 / 激活流程 |
| `library/common` | 42 | — | 日志、`PrefsBridge` 跨进程偏好 |
| `library/hidden-api` | 13 | — | 隐藏 API 声明（android/miui 包，compileOnly） |
| `library/processor` | 2 | — | `@HookBase` 注解处理器 |

`:library:hook` 与 `:library:xposed-api-101` 在 `settings.gradle.kts` 中是**注释状态** ——
项目已从旧 Xposed API 迁到 libxposed API 102 + 自建 libhook。

`app/src/main/cpp` 另有 65,197 行 native 代码，是独立的一大块（见第八节）。

## 三、启动与注册链路（最核心的机制）

理解这个项目，关键在于搞清一条链：**编译期生成注册表 → 运行期匹配 → 反射实例化**。

### 3.1 编译期：`@HookBase` 生成 `DataBase`

`library/processor/` 里两个类，用 `@AutoService` 注册的注解处理器：

```java
// library/processor/src/main/java/com/hchen/database/HookBase.java
@Retention(RetentionPolicy.SOURCE)
@Target(ElementType.TYPE)
public @interface HookBase {
    String targetPackage();        // 目标作用域
    int minSdk() default -1;
    int maxSdk() default -1;
    float minOSVersion() default -1F;
    float maxOSVersion() default -1F;
    int deviceType() default 0;    // 0=ALL, 1=PAD_ONLY, 2=PHONE_ONLY
}
```

`HookBaseProcessor` 扫描所有被标注类，生成 `com.sevtinge.hyperceiler.libhook.base.DataBase`，
一个 `HashMap<String className, DataBase>` 表。**当前 release 构建生成 79 条**
（`library/libhook/build/generated/ap_generated_sources/release/out/.../DataBase.java`，128 行）。

这正是 `library/processor` 只有 2 个文件却不可或缺的原因：它把「哪些类 hook 哪个包」这个
元信息从运行期反射探测变成了编译期常量表，避免在系统进程里做昂贵的注解扫描。

### 3.2 入口层：`app/` 是薄壳

`libhook/app/` 下 67 个文件，每个对应一个宿主包，绝大多数只有十几行：

```java
@HookBase(targetPackage = "com.miui.home", deviceType = 2, minOSVersion = 4.0F)
public class HomePhone extends BaseLoad {
    @Override
    public void onPackageLoaded() {
        NativeHomeHooksOS4.INSTANCE.init();
        initHook(HomeSettingsOS4.INSTANCE, true);
        initHook(HomeGestureOS4.INSTANCE, true);
        initHook(new HomePortraitReverse(), PrefsBridge.getBoolean("home_other_portrait_reverse"));
    }
}
```

**按 OS 版本 × 设备类型做文件级分支**，这是项目应对版本差异的主要手段：

```
app/Home/
├── os2/HomePhoneOld.java, HomePadOld.java
├── os3/HomePhone.java,     HomePad.java
└── os4/HomePhone.java,     HomePad.java    ← 当前主力
app/SystemUI/
├── SystemUIB.java    (手机)
├── SystemUIV.java    (平板 + 小版本判断)
└── SystemUIPlugin.java
app/SystemFramework/{SystemFrameworkB, SystemFrameworkV}.java
app/SystemSettings/{SystemSettingsB, SystemSettingsV}.java
```

注意 `HomePhone` 里那句注释：`// OS4 dock background is installed by SystemFrameworkB (HomeDockWindow).`
—— 一个特性可能挂在**意料之外的宿主**上，跨入口的归属关系靠注释维护。

### 3.3 运行期：匹配 → 反射 → 初始化

`XposedInitEntry.invokeInitInternal()` 是分发核心：

```java
private void invokeInitInternal(String packageName, ModuleLoader loader) {
    HashMap<String, DataBase> dataMap = DataBase.get();
    ModuleMatcher.MatchContext context = buildMatchContext(packageName, dataMap);
    ModuleMatcher matcher = new ModuleMatcher(context);

    dataMap.forEach((className, data) -> {
        if (!matcher.shouldLoad(data, packageName)) return;
        Class<?> clazz = classLoader.loadClass(className);
        BaseLoad module = (BaseLoad) clazz.getDeclaredConstructor().newInstance();
        loader.load(module);
    });
}
```

`ModuleMatcher.shouldLoad()` 的判定顺序（`base/ModuleMatcher.java:69`）：

1. **安全模式** —— 命中则整包跳过（最高优先级）
2. **修改检测** —— 仅对三个敏感包生效（`com.miui.securitycenter`、`com.android.camera`、`com.miui.home`）
3. **包名匹配** —— 精确 / `VariousSystemApps` 通配 / `VariousThirdApps` 兜底
4. **SDK 版本**
5. **OS 版本**
6. **设备类型**（pad/phone）

通配匹配有个细节值得注意：`VariousSystemApps` 与精确匹配**并行加载**，
而 `VariousThirdApps` 只在 `!context.hasExactMatch` 时作为兜底 —— 避免第三方通配规则干扰精确规则。

### 3.4 `BaseLoad`：单包加载生命周期

```java
public void onLoad(PackageTarget target) {
    synchronized (sLock) { sTarget = target; ... }
    loadModuleResources();   // 注入宿主资源
    executeHook();           // onPackageLoaded() + DexKit flush + 清理
}
```

`initHook()` 有四个重载，全部包了 `try/catch` 并走 `logHookFailure()` ——
**单条规则失败绝不中断同包其它规则**，这是模块能在系统进程里活下来的前提。

`initHookInternal()` 做了三件事：

- `markHookClassInitialized()` 按**规则类**去重。注释写得很清楚：同一条规则注册两次会挂两批方法、
  注册两批 receiver，实例字段互相覆盖（「截屏隐藏状态栏」就因此把状态栏又设回隐藏）。
- DexKit 规则**延迟批量 flush**：先 `prepareDexKitSession()` 打开会话并加入 `mPendingDexKitHooks`，
  全部登记完后用线程池并发跑 `initDexKit()`，再统一 `runHookInit()`。
- `runHookInit()` 用 `HookDiagnostics.scope(hook)` 绑定归属后调用 `hook.init()`。

## 四、规则层（rules/）

715 个文件，按 **74 个宿主包**分组，是项目体量的主体。规模分布：

| 分组 | 文件数 | 分组 | 文件数 |
|---|---|---|---|
| systemui | 186 | securitycenter | 60 |
| home | 161 | systemsettings | 29 |
| systemframework | 83 | various | 12 |
| gallery | 12 | camera | 10 |
| packageinstaller | 10 | phone | 9 |

两个头部组还做了二级拆分：

```
home/       dock 36 · recent 29 · title 17 · gesture 16 · folder 13 · other 13 · layout 8 · widget 5
systemui/   controlcenter 49 · barfollow 38 · statusbar 37 · lockscreen 17 · plugin 17 · other 14
```

### 4.1 两种规则写法并存

| 写法 | 数量 | 说明 |
|---|---|---|
| `extends BaseHook` | 290 | Java 为主，工具方法来自 `BaseHook`（继承 EzHookTool） |
| Kotlin + EzHookTool DSL | 305（.kt 总数） | 新代码倾向 Kotlin 字符串描述符 |

语言分布：Java 410 / Kotlin 305。

### 4.2 典型规则

```java
public class HomePortraitReverse extends BaseHook {
    private static final String LAUNCHER_ACTIVITY = "com.miui.home.launcher.Launcher";

    @Override
    public void init() {
        if (isMoreHyperOSVersion(4.0F)) {
            findAndHookMethod(Activity.class, "onCreate", Bundle.class, new IMethodHook() {
                @Override
                public void after(HookParam param) {
                    Activity activity = (Activity) param.getThisObject();
                    if (activity.getComponentName() != null
                        && LAUNCHER_ACTIVITY.equals(activity.getComponentName().getClassName())) {
                        activity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
                    }
                }
            });
            return;
        }
        // OS4 以下直接 hook Launcher.onCreate
        findAndHookMethod("com.miui.home.launcher.Launcher", "onCreate", Bundle.class, ...);
    }
}
```

注意 `isMoreHyperOSVersion(4.0F)` 的分支：OS4 之后 `Launcher` 类不再直接可用，
改成 hook 基类 `Activity.onCreate` 再用 `ComponentName` 过滤。**这类版本适配遍布整个 rules 层。**

### 4.3 从 `base/BaseHook.java` 的 1,414 行看规则作者的处境

这个文件是整个项目最厚的基础设施。它暴露了规则开发者要面对的全部现实：

- `findClassIfExists` / `findAndHookMethod` —— 类可能不存在，不能抛异常
- `BestMatchUtils`、`ClassUtils`、`Methods`、`Fields`、`Constructors` —— 按签名/形状模糊匹配
- DexKit / `IDexKit` / `IDexKitList` —— 类名混淆后只能靠字节码特征找
- `EzResources` —— 宿主的资源 ID 每个版本都在变
- `Deoptimizers` —— 需要时主动去优化
- `HotReloadCompatibility` / `snapshotHotReloadRuntimeState` —— 热重载时要保住状态

## 五、热重载（最精巧的部分）

`XposedInitEntry` 556 行，热重载占了大半。三条硬约束：

### 5.1 某些场景必须拒绝热重载

```java
@Override
public boolean onHotReloading(@NonNull HotReloadingParam param) {
    // OS4/SDK37 上，即使 APK 完全相同，资源迁移也会在之后引发 native 资源崩溃。
    // 保持旧世代完整，直到正常进程启动加载新 APK。
    if (HotReloadCompatibility.requiresProcessRestart(
            Build.VERSION.SDK_INT, DeviceHelper.System.isHyperOSVersion(4f))) {
        ModuleLog.w("HyperCeiler.HotReload", "RESTART_REQUIRED: keeping live hooks/resources intact ...");
        return false;
    }
    // native hook 和常驻 worker 没有世代退役 API
    if (processName != null && processName.startsWith(LAUNCHER_PACKAGE)
            && NativeHomeHooksOS4.INSTANCE.hasNativeLoadStarted()) {
        ... return false;
    }
}
```

**主动拒绝**比「尝试并失败」安全 —— 这是全项目的设计基调。

### 5.2 跨代状态要带版本头

```java
private static final String EXTRA_MAGIC = "HyperCeiler.HotReloadExtras";
private static final int EXTRA_VERSION = 1;
// 槽位: MAGIC / VERSION / APP_INFO / APP_CONTEXT / RUNTIME_STATE
```

注释明确：**布局一旦变化必须递增 `EXTRA_VERSION`，校验不过整体拒绝，不做部分降级**
（`restoreHotReloadExtras()` 返回 `null` → 判定热重载失败 → 要求重启进程）。

为什么需要这套自有槽位？因为 EzHookTool 的 snapshot 不含 `ApplicationInfo`，
而 DexKit 重建缓存路径需要 `dataDir` / `sourceDir` / `splitSourceDirs`。

### 5.3 热重载交接顺序

```
prepareForHotReload()
  → ThreadPoolManager.shutdownAndAwait(500ms)   // 先确认模块线程都结束
  → BaseLoad.prepareHotReload()                  // 释放运行时状态
  → LogStatusManager.detachHookLogLevelObserver()
  → [EzHookTool 批次安装新 hook]
  → BaseLoad.verifyHotReloadInitialization()     // 必须在发布新物理 hook 前验完
```

`verifyHotReloadInitialization()` 的位置很关键：有些规则会自己 `catch` 初始化异常写进 `BaseLoad`，
必须在 EzHookTool 发布新 hook **之前**把它们转回失败，否则等旧 hook 收尾完才发现就晚了。

## 六、Native 入口的主动探测（一个真实 bug 的修法）

`probeLauncherNativeEntry()` 的注释是整份代码里最有价值的一段之一：

> LSPosed 只在模块自己 dlopen native 库时才调用 `native_init`，框架侧没有自动加载。
> 在此之前唯一调用者是 `HomePhone.onPackageLoaded()`，它位于规则匹配、崩溃安全模式、
> 单包修改检测**之后**。上述任一环节拒绝，库就永远不会加载，`native_init` 不执行，
> system_server 收不到 native 采样，Dock 静默回退到 `miui.wallpaper.animation` 弹簧。

修法是在**模块入口**（规则选择之前）就探测 —— 把整类失败消掉，并让结果在 logcat 可见。
这是一个典型的「钩子挂得太深」问题：功能正确性依赖的加载动作，被放在了可能被跳过的路径里。

## 七、安全模式（safecrash/）

733 行，4 个文件。机制是「崩溃计数 → 写系统属性 → 下次启动跳过该包」：

```kotlin
object CrashScope {
    const val PROP_SAFE_MODE = "persist.service.hyperceiler.crash.report"

    private val scopeMap = mapOf(
        "com.android.systemui"   to "systemui",
        "com.android.settings"   to "settings",
        "com.miui.home"          to "home",
        "com.miui.securitycenter" to "center",
        "com.hchen.demo"         to "demo"
    )
    // config key 映射: system_ui_safe_mode_enable / home_safe_mode_enable / ...
    fun isPackageInSafeModeProp(packageName: String): Boolean {
        val alias = getAlias(packageName) ?: return false
        return getCrashingAliases().contains(alias)
    }
}
```

两条独立通道：
- **config**（`*_safe_mode_enable` 布尔偏好）—— 用户手动开关
- **prop**（`persist.service.hyperceiler.crash.report`，逗号分隔别名）—— 自动崩溃熔断

`CrashMonitor.kt` 443 行是实际计数器，hook 三个点：`hookBackgroundActivityStart`、
`hookAppErrors`、`hookRescueParty`。其中 `hookBackgroundActivityStart` 占了 250+ 行 ——
要为模块自身的 Activity 启动争取豁免，同时不破坏系统对第三方的限制，还得处理
`BalVerdict` 构造函数的多种签名（`(int,String)` / `(int,boolean,String)`）。

只覆盖 5 个关键包，不覆盖全部 74 个 —— 熔断只保最危险的那些。

## 八、Native 层（65,197 行，独立体系）

### 8.1 分层

`app/src/main/cpp/nativehook/`（27 个文件）是**与目标无关的基建**，
`targets/` 按 feature 分三组。职责边界在 `NATIVE_HOOK_RUNTIME.md` 里规定得很严格：

```
Resolver           = 找到「Hook 谁」，并给出可验证的证据
ABI/Trampoline     = 决定「怎么正确接管」（寄存器/栈/对象布局约定）
NativeHookRuntime  = 负责「怎么安全安装、维护、检测失效和恢复」
```

> **Resolver 不得安装任何东西**：不调用 hook 后端、不 mprotect、不写内存。
> 它返回 `nhk::ResolvedTarget + nhk::ResolverEvidence`，由 runtime/backend 安装。

### 8.2 解析优先级（fail-closed）

```
dynamic/exported symbol (GNU hash → SYSV hash → 线性回退)
  ↓
Rust symbol（mangled 名精确匹配，不做 demangle）
  ↓
caller-specific PLT/GOT relocation（唯一 slot，多候选即失败）
  ↓
target-specific ARM64 semantic resolver（代码形状 + call ordering + import anchor）
  ↓
validated profile/RVA fallback（必须同时验证 image identity / fingerprint / 原始指令 / 代际）
  ↓
fail closed
```

核心原则：**0 候选失败，1 候选继续验证，多候选默认失败**；`evidence_acceptable()`
只接受 `candidate_count == 1`，诊断消歧信息只进日志、**不构成证明**。

### 8.3 三个踩过的深坑（文档里明确记录）

**坑 1：地址域混用。** `libhyper_os_flutter.so` 的四个 PT_LOAD 的
`p_vaddr - p_offset` 分别是 `0x0 / 0x10000 / 0x20000 / 0x30000` —— 不相等也不恒定。
所以不能用「`begin - file_offset` 恒定」的假设。归属判定改为：每条映射在所有段上求候选
load bias，**全集合唯一一致**的 bias 才接受。

**坑 2：快照大小。** 该库的 `PT_DYNAMIC` 在 vaddr `0x1101638`（约 17.8MB），
任何「前 N MB 前缀」的常量都会漏掉动态表。预算 `kGuardImageBudgetBytes = 64MiB`
是**拒绝阈值而非截断阈值** —— 超了明确拒绝并记日志。

**坑 3：`R_AARCH64_JUMP_SLOT = 0x402` 不是 `0x403`。** 写成 `0x403` 会把所有 PLT 导入
识别成 RELATIVE 而**静默丢失**。这个错误在合成 fixture 上完全看不出来
（fixture 用什么数字，解析器就用什么数字），只有真实镜像能暴露 ——
所以测试里直接断言这三个常量。

### 8.4 页生命周期策略

HyperOS Flutter 运行时会对自己代码页发 `MADV_DONTNEED`，会把 trampoline 和 GOT slot 回收掉。
解法是 `page_guard.h`：hook 该库的 `madvise` import，把 discard 请求从受保护页**两侧分段转发**。

顺序强制：**先装 guard → 再登记补丁页 → 再装 hook**。

两条不可违反的规则：
- **转发目标永不撤回**。即使安装失败且回滚干净，也可能有线程刚从 GOT 取到 replacement
  地址、尚未读转发目标 ——「回滚干净」不证明无在途调用。
- **代际身份**用 `ImageIdentity{dev, inode, load_base}` 区分两种情况：
  - 身份仍在、槽位不是我们 → **第三方接管**：记日志、不再尝试、不覆盖
  - 身份消失 → **代际过期**：绝不写旧地址，保留转发目标，清记录后重新发现

### 8.5 `targets/` 三组

| 组 | 内容 |
|---|---|
| `home/` | 最大，约 170 文件。dock / folder / recents / gesture / grid / title / hotseat / widget / infinite_scroll / startup / workspace，含 `tweaks/` 子目录和内置 xz |
| `weather/` | 天气卡片 runtime / material / lifetime，多个 `.generated.h` 守卫头 |
| `hyos/` | Zygisk Next companion 入口（`hyos_entry.cpp` / `hyos_control.cpp` / `hyos_report_runtime.cpp`） |

`home/` 里有大量手写 ARM64 汇编（`.S`）：`home_layout_dart_arm64.S`、`home_back_gesture_arm64.S`、
`home_startup_arm64.S`、`home_report_dart_arm64.S`、`recents_gateway_arm64.S`、
`dock_native_motion_arm64.S`、`weather_card_arm64.S`、`hyos_app_entry_arm64.S`。

CMake 注释说明了原因：

> The Dart-side trampolines are hand-written: they follow the Dart AOT register
> rules (x15 stack, x16/x17 scratch) rather than AAPCS.

**这是整个项目技术含量最高的部分** —— Dart AOT 的调用约定与标准 ARM64 不同，必须手写跳板。

### 8.6 构建变体

```cmake
option(HYPERCEILER_HYOS_BACKEND "Build the separate Zygisk Next native-only companion" OFF)
```

打开后 `OUTPUT_NAME` 变 `HyperCeilerHyos`，追加 hyos/weather/home_startup 等源。
库名 `HyperCeilerNative` 是 **LSPosed native-hook 契约**：必须与
`META-INF/xposed/native_init.list` 及 `NativeHomeHooksOS4` 的 `System.loadLibrary` 三者一致。

## 九、配置与 UI 侧

### 9.1 `PrefsBridge`（library/common）

跨进程偏好的双向桥：

| 场景 | 句柄 | 权限 |
|---|---|---|
| App 进程 | `mPhysicalPrefs`（`createDeviceProtectedStorageContext`） | 读写 |
| Hook 进程 | `mRemotePrefs`（LSPosed service 提供） | **只读** |

`initForApp` / `initForHook` / `setRemotePrefs`（绑定服务后 `syncPhysicalToRemote`）。
`/data/user/0/` 路径是为了备份；Hook 进程写偏好会进 `sWarnedHookWrites` 并告警。

### 9.2 版本兼容提示（`DashboardFuncHintHelper`）

`library/core/dashboard/` 里一套 DSL，解决「某功能只在宿主某版本区间有效」：

```java
setFuncHints("com.xiaomi.aiasst.vision",
    rule(mSplitTranslation, APP_HINT_UNSUPPORTED, APP_MATCH_OUT_OF_RANGE, atMost(540110140))
);
```

运行时读宿主 `versionCode`，落在区间外就**置灰该开关并改写 summary**。
`versionCode` 拿不到时（`UNKNOWN_VERSION_CODE`）走
`mPageLockHelper.lockWithVersionUnavailableWarning()` + 禁用 —— 又是一次 fail-closed。

含义：**UI 上的每个开关都带宿主版本约束**。这是用户不会「开了没用还以为是 bug」的关键。

### 9.3 `library/core/hooker/` —— prefs key 与规则的对应表

66 个文件，`systemui/`（8 个 Settings 类 + `prefs/` + `statusbar/`）、`home/`、
`framework/`、`securitycenter/`、`various/`。

这层是**约定式的耦合点**：`library/core` 里定义的 `prefs_key_*` 字符串，
必须是 `library/libhook` 规则里 `PrefsBridge.getBoolean()` 读取的同一个 key。
两处没有编译期校验 —— 改名漏改就是静默失效。

## 十、测试与样本

- `tests/` **约 150 个目录**，每个是一个自成一体的回归场景：`os4-*`（40+）、`home-*`（20+）、
  `weather-*`（10+）、`folder-*`、`dock-*`、`recents-*` 等，多数含 `stubs/` `fixtures/` `policy/`
- `scope-apks/` **62 个宿主 APK 样本**，多数带 `decompiled/`，用于反编译比对真实实现
- `docs/investigations/` 2 份性能调查（os4 home jank、os4 performance update）
- `tools/` 有 `build_hyos_companion.py` 和 `fod_anim/`（帧动画提取/转换/合成工具链）

`tests/` 的组织方式值得注意：**不是单元测试框架，而是「每个 bug 一个目录」的场景归档**。
目录名即问题描述（`folder-auto-close-scroll-os4`、`hotseat-capacity-stability`）。

## 十一、架构评价

### 做得好的地方

1. **fail-closed 贯穿到底**：native resolver 多候选失败、热重载校验不过整体拒绝、
   versionCode 拿不到就锁页、安全模式命中整包跳过。宁可功能不生效，不可带病运行。
2. **编译期注册表**：`@HookBase` + 注解处理器把元信息变成常量，避免系统进程里的反射扫描。
3. **单规则失败隔离**：`initHook` 全部 try/catch，一条规则炸不掉同包其它规则。
4. **诊断优先于断言**：`HookDiagnostics` 明确区分 `INSTALLED` / `EXECUTED` / 效果未验证，
   注释里反复强调「installation/execution/effect require separate evidence」。
5. **native 层有真正的工程文档**：`NATIVE_HOOK_RUNTIME.md` 记录了所有踩过的坑和设计理由，
   包括「这个错误在合成 fixture 上看不出来」这种元级别提醒。

### 需要警惕的地方

1. **`PrefsBridge` key 跨模块隐式契约**：`library/core` 与 `library/libhook` 之间靠字符串约定，
   无编译期校验。改名漏改 = 静默失效，且很难测出来。
2. **跨入口的特性归属靠注释维护**：`HomePhone` 里「OS4 dock background 由 SystemFrameworkB 装」
   这类关系没有结构化表达，新人很容易在错误的地方加 hook。
3. **`BaseHook.java` 1,414 行**：单一工具类承载了类查找、方法匹配、资源、去优化、热重载
   全部职责，是新规则作者的必读但过重的入口。
4. **OS × 设备二进制组合**：`os2/os3/os4 × phone/pad` 已经是 6 个入口文件，
   加 `B/V` 变体后更多。组合增长没有收敛机制。
5. **`generated.h` 无生成脚本入库**：`home_startup_plan.generated.h`、`recents_guard.generated.h`、
   `weather_*.guard.generated.h` 等在 `tools/` 找不到生成器。

## 十二、关键文件速查

| 想了解 | 看这里 |
|---|---|
| 模块入口 / 热重载 | `libhook/base/XposedInitEntry.java`（556 行） |
| 单包加载生命周期 | `libhook/base/BaseLoad.java`（401 行） |
| 规则工具方法 | `libhook/base/BaseHook.java`（1,414 行） |
| 包匹配规则 | `libhook/base/ModuleMatcher.java`（231 行） |
| 目标进程参数 | `libhook/base/PackageTarget.java`（112 行） |
| 诊断埋点 | `libhook/base/HookDiagnostics.java`（119 行） |
| 注解处理器 | `processor/src/.../HookBaseProcessor.java` |
| 生成的注册表 | `libhook/build/generated/ap_generated_sources/release/out/.../DataBase.java` |
| 安全模式 | `libhook/safecrash/{CrashScope,CrashMonitor,SafeModeHandler}.kt` |
| native 设计全貌 | `app/src/main/cpp/nativehook/NATIVE_HOOK_RUNTIME.md` |
| native 构建 | `app/src/main/cpp/CMakeLists.txt` |
| 版本兼容 UI | `core/dashboard/DashboardFuncHintHelper.java` |
| 跨进程偏好 | `common/utils/PrefsBridge.java` |
| 宿主样本 | `scope-apks/`（62 个 APK） |
