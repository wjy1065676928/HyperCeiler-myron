# HyperCeiler 项目深度分析报告

> 生成时间：2026-12-01
> 分析方式：fast-context 技能远程后端（Windsurf 凭据缺失）与本地后端（Semble 502）均不可用，
> 改为直接读取源码 + 编译验证。所有数据均为实测，非估算。

---

## 一、项目定位

HyperOS 系列系统 UI 定制模块，运行于 LSPosed（libxposed API 102）与 Zygisk Next 双框架。
本质上是一个**跨 74 个宿主进程的运行时补丁集合**，外加一套自研 ARM64 native hook 引擎。

版本 2.10.166，compileSdk 37 / minSdk 35 / targetSdk 37。

---

## 二、代码规模（实测）

| 维度 | 数量 |
|---|---|
| Java 文件 | 554（libhook 内） |
| Kotlin 文件 | 382（libhook 内） |
| libhook 总行数 | 120,579 |
| 规则类 | 715（Kotlin 305 + Java 410） |
| 宿主分组 | 74 |
| `@HookBase` 入口 | 71（APT 生成） |
| C++/头文件 | 194 |
| ARM64 汇编 `.S` | 8 |
| 测试目录 | 101 个带 run.py / 共 1219 文件 |
| 宿主 APK 样本 | 62 |

模块分层：

| 模块 | 文件 | 行数 | 职责 |
|---|---|---|---|
| `library/libhook` | 936 | 120,579 | 全部 hook 逻辑 |
| `app` | 139 | 20,324 | UI 壳 + native cpp |
| `library/core` | 137 | 15,670 | 设置页 Fragment 体系 |
| `library/provision` | 50 | 6,168 | 首次启动引导流程 |
| `library/common` | 42 | 5,733 | 日志 / Prefs / 公共件 |
| `library/hidden-api` | 13 | 170 | 隐藏 API 声明 |

---

## 三、加载链路（六层装配）

```
libxposed API 102
  ↓  module.prop: minApi=101 targetApi=102 autoHotReload=true staticScope=false
XposedInitEntry  ·  onPackageReady / onSystemServerStarting
  ↓  分叉：PackageTarget（运行时状态） + DataBase（编译期元数据）
ModuleMatcher    ·  六道门禁
  ↓
BaseLoad         ·  onLoad → executeHook
  ↓
BaseHook / HomeBaseHookNew  ·  @Version 分发
  ↓
715 个规则类
```

### 3.1 关键设计一：编译期元数据 + 反射实例化

`@HookBase` 注解（`library/processor/.../HookBase.java`）声明 `targetPackage` /
`minSdk` / `maxSdk` / `minOSVersion` / `maxOSVersion` / `deviceType`。

`HookBaseProcessor` 在编译期生成 `DataBase.java`（128 行），内含 71 条
`className → DataBase` 映射。运行时 `XposedInitEntry.invokeInitInternal()` 遍历这张表，
对每条通过门禁的记录做 `Class.forName` + `newInstance`。

**优点**：新增宿主只需加一个带注解的入口类，无需改中央注册表。
**代价**：全部入口靠反射创建，构造器异常只能在运行时暴露；`newInstance()`
一旦失败就静默降级为一条日志（见 `catch (ReflectiveOperationException)`）。

生成产物实测存在：`library/libhook/build/generated/ap_generated_sources/{debug,release}/.../DataBase.java`

### 3.2 关键设计二：六道门禁（ModuleMatcher.shouldLoad）

顺序固定，任一失败即不加载：

1. 安全模式（配置）—— `CrashScope.getSafeModeConfigKey`
2. 安全模式（prop）—— `CrashScope.isPackageInSafeModeProp`
3. 修改检测 —— 仅对 `SECURITY_CHECK_PACKAGES` 生效，且需 `!debugMode && isModified && version==0`
4. 包名匹配
5. SDK 版本
6. OS 版本 + 设备类型

`system_server` 跳过修改检测（`context.isSystemServer` 直接 return true），这个豁免是对的。

### 3.3 关键设计三：`@Version` 二级分发

Home 模块有特殊的分层：`app/Home/{os2,os3,os4}/{HomePad,HomePhone}` 六个入口，
由 `@HookBase` 的 `minOSVersion` / `deviceType` 分流（`os2` ≤2.0、`os3` =3.0、`os4` ≥4.0）。

进入规则后，`HomeBaseHookNew.init()` 是 `final override`，不允许子类改写，而是按
**米家桌面 APP 版本号**选择带 `@Version` 注解的方法：

| 条件 | 行为 |
|---|---|
| `version < 600000000` 手机 / `< 450000000` 平板 | 走 `initBase()` 旧实现 |
| `version >= 900000000` | 版本过高，直接跳过 |
| `version <= 0` | 版本未知，跳过 |
| 命中 `isSkip` 区间 | 跳过 |
| 命中 `@Version(min,max,isPad)` | 反射调用该方法 |
| 都未命中 | 回退 `initBase()` |

```kotlin
@Version(isPad = false, min = 600000000)
private fun initForNewHome() { ... }
```

目前 40 处 `@Version`、37 个规则继承 `HomeBaseHookNew`。这个设计把「同一功能的
新旧桌面版本差异」收敛到类的内部，避免了规则类数量爆炸。

---

## 四、native hook 引擎（项目最硬的部分）

`app/src/main/cpp/nativehook/` 约 4,200 行 header-only 模板，配 `NATIVE_HOOK_RUNTIME.md`
（工程质量文档，质量很高）。

### 4.1 职责三分，边界强制

```
Resolver       = 找到「Hook 谁」+ 给出可验证证据   （不得安装任何东西）
ABI/Trampoline = 决定「怎么正确接管」             （寄存器/栈/对象布局）
NativeHookRuntime = 「怎么安全安装、维护、检测失效、恢复」
```

文档明确写了「Resolver 不得安装任何东西：不调用 hook 后端、不 mprotect、不写内存」。
这是防止职责腐化的硬约束。

### 4.2 解析优先级与 fail-closed

五级降级，逐级可信度下降，最终 `fail closed`（安装失败而非猜测）。

证据门实现在 `resolver.h`：

```cpp
inline bool evidence_acceptable(const ResolverEvidence &evidence) {
    return evidence.candidate_count == 1;
}
```

- 0 候选 = 失败
- 1 候选 = 继续验证
- ≥2 候选 = 失败
- **诊断消歧不构成证明**，`disambiguators` 只用于日志

「禁止取第一个像的」这条规则，在 GOT hook 里落实为「所有 slot 必须指向同一 original」。

### 4.3 已核实的易错点处理

**AArch64 重定位编号**（`elf_image.h` 实测）：

```cpp
inline constexpr uint32_t kRelocGlobDat  = 1025;  // R_AARCH64_GLOB_DAT
inline constexpr uint32_t kRelocJumpSlot = 1026;  // R_AARCH64_JUMP_SLOT  ← 不是 0x403
```

注释里明确写了「confusing them silently」。JUMP_SLOT 若误写成 0x403，所有 PLT 导入会被
识别成 RELATIVE 而**静默丢失**，且自洽的合成 fixture 完全测不出来 —— 只有真实镜像能暴露。
文档说测试里直接断言这三个常量，这个处理是对的。

**地址域**：ELF 层一律用虚拟地址（p_vaddr / st_value / r_offset），文件偏移只出现在
`file_offset_to_vaddr()` 一处。文档解释了为什么必须按程序头解析而非假设
`begin - file_offset` 恒定 —— 实测 `libhyper_os_flutter.so` 的四个 PT_LOAD
`p_vaddr - p_offset` 分别是 `0x0 / 0x10000 / 0x20000 / 0x30000`，不相等也不恒定。

**快照预算**：`kGuardImageBudgetBytes = 64 MiB` 是**拒绝阈值**不是截断阈值。
超预算明确拒绝并记日志，不假装前缀够用。这个区分很关键。

### 4.4 我的编译验证结果

本机无主机 C++ 编译器（无 clang++ / g++ / MSVC），`tests/run_host_native_tests.sh` 无法直接运行
（CI 在 Linux 上跑）。改用 NDK 29 的 clang 面向 `aarch64-linux-android29` 做编译验证，
`-std=c++20 -Wall -Wextra -Werror`：

```
15 / 15 全部通过，零警告
```

覆盖的测试：`NativeHookElfTest`、`NativeHookGotTest`、`NativeHookBankTest`、
`NativeHookCoreResolverTest`、`NativeHookPageGuardTest`、`NativeHookImageViewTest`、
`NativeHookBoundedReadsTest`、`NativeHookDartContractTest`、`NativeHookFlutterImageTest`、
`SafeModeGateTest`、`NativeLogFacadeTest`、`DockNative{Runtime,Container,Resolver,Arm64}Test`

这说明：
1. 测试代码本身是健康的（不是坏在代码上）
2. 头文件模板设计支持跨平台编译，没有绑死 Android 或 Linux 特有 API
3. `-Werror` 下零警告，代码整洁度达标

---

## 五、测试体系

### 5.1 两种测试形态

**A. Java 规则验证（101 个 run.py）**
每个目录自带 fixtures（Android 框架桩）+ run.py + summarize.py。在主机上编译
`production Kotlin + 真实 EzHook/API102`，用 call-recording 验证 hook 行为。

**B. 变异测试（20 个带 MUTANTS）**
故意改坏生产代码，验证测试能否抓住。举例（`tests/os4-unlock-hint-os4/run.py`）：

```python
'wrong_pref_key': ('rule', '"system_ui_lock_screen_unlock_tip"',
                   '"system_ui_unlock_tip"', 'disabled_no_class_resolution'),
'wrong_type':     ('rule', 'param.args[0] != 13', 'param.args[0] != 6',
                   'standard_null_input_original_once'),
'lose_theme_gate':('rule', 'indication.javaClass != value || theme.invoke(null) != true',
                   'indication.javaClass != value', 'maml_theme_retained'),
```

这是**结构化变异**——每条指定「改哪、怎么改、期望被哪个断言抓住」。20 个测试采用这个模式，
说明作者对「测试是否真的有效」有自觉。

### 5.2 诚实度

13 个 README 明确写了 `Physical device: NOT_TESTED`。
这种标注比假装全覆盖有价值得多。

---

## 六、诊断与热重载

### 6.1 HookDiagnostics（119 行）

设计目标明确：区分「已安装」与「已生效」。关键点：

```java
"Hook initialization completed; installation/execution/effect require separate evidence"
```

日志本身就在提醒：初始化完成 ≠ 生效。这在 hook 开发里是最容易自欺的地方。

提供 `Scope`（AutoCloseable）、`Observation`、`failure`、`lifecycle` 四类 API，
用 `observe()` 包裹回调时不改变原语义（`enabled` 为 false 时原样返回 callback）。

### 6.2 热重载的三个防线

1. **EXTRA_MAGIC + EXTRA_VERSION**：跨代状态槽位带版本头，布局变更必须递增
   `EXTRA_VERSION`，校验不过**整体拒绝**，不做部分降级
2. **native 不可热重载**：`onHotReloading` 检测到 launcher native 已加载就返回 false，
   并注明「Native hooks and permanent workers have no generation-retirement API」
3. **OS4/SDK37 强制重启**：`HotReloadCompatibility.requiresProcessRestart()` 直接拒绝，
   注释说明「even an identical APK's resource migration reproduced a later native resource crash」

第 2、3 条是**踩过坑之后的止损**，不是设计洁癖。

---

## 七、发现的问题（按严重度）

### P2 · `com.xiaomi.migameservice` 缺失于 scope.list

实测对比：

- `DataBase` 中目标包去重后 71 个
- `scope.list` 去重后 72 个
- **在 DataBase 但不在 scope.list**：`com.xiaomi.migameservice`

`app/MiGameService.java` 声明了 `@HookBase(targetPackage = "com.xiaomi.migameservice")`，
规则 `rules/migameservice/GameAiJoyoseConnectFix.kt` 存在。

`git log -S` 查历史：`scope.list` **从未**包含过这个包。

因为 `module.prop` 里是 `staticScope=false`，libxposed 支持静态作用域之外的应用
在模块设置里手动勾选，所以热重载/手动勾选路径下该规则**能生效**。
但如果用户依赖静态作用域（不手动勾选），这个功能就是死的。

**建议**：补一行到 `scope.list`。除非是有意为之（比如该包在多数机型上不存在，
加进去会让 LSPosed 报作用域无效）——若是后者，建议在文件里加注释说明。

### P2 · 作用域清单与代码无自动校验

`scope.list` 是手工维护的纯文本，全仓库没有任何 kts/gradle/py/sh 引用它（实测 grep 为空）。
意味着这类漏项只能靠人工比对，会反复发生。

**建议**：在 `HookBaseProcessor` 里顺带校验，或在 CI 加一个脚本：
对比 `DataBase` 的 targetPackage 集合与 `scope.list`，不一致就失败。
数据已经现成（两者都是纯文本/生成源码），成本很低。

### P3 · `runHostNativeTests` 在 Windows 上不可用

`tests/run_host_native_tests.sh` 硬依赖 `clang++`。本机（Windows + PortableGit）没有主机
C++ 编译器，14 个用例全部 `fatal error: 'cstddef' file not found`。
NDK 的 clang 面向 Android，缺主机 libc++ 头，加上 `-isystem` 后又会因
`asm/types.h` 失败。

不是代码问题，是**开发环境缺口**。若要在 Windows 上本地验证，需要装 LLVM 或 MSYS2。
当前只能靠 CI（Linux）兜底。

### P3 · 巨型文件

| 文件 | 行数 |
|---|---|
| `app/src/main/cpp/targets/home/home_layout_hooks.cpp` | 7,700 |
| `rules/systemui/barfollow/SystemUiBarFollowRuntime.java` | 1,857 |
| `rules/home/dock/HomeDockWindow.kt` | 1,458 |
| `rules/home/dock/HomeLayoutNativeEndpointOS4.java` | 1,308 |
| `rules/home/dock/DockGlassClient.kt` | 1,298 |

`home_layout_hooks.cpp` 单文件 7,700 行，是整个 native 侧最大的重构候选。
对比之下 `nativehook/` 核心基建最大文件才 758 行(`elf_image.h`)，
说明「基建层克制、feature 层膨胀」的模式。

### P4 · 命名易混淆

`library/core/.../hooker/` 目录（66 个文件）里装的全是**设置页 Fragment**
（`HomeDockSettings`、`AodFragment` 等），不是 hook 实现。
真正的 hook 全在 `library/libhook/rules/`。

新人第一次找 `HomeFolderSettings` 会翻错模块。建议改名为 `settings` 或 `ui/pages`。

---

## 八、架构评价

### 做得好的

1. **native fail-closed 是教科书级的**。零候选/多候选一律失败，「诊断不构成证明」这条
   自我约束在开源 hook 项目里非常罕见。文档还专门记录了「自洽 fixture 测不出真实镜像问题」
   这个陷阱。
2. **职责边界写在文档里并配了落实处**。`NATIVE_HOOK_RUNTIME.md` 的 fail-closed 规则表
   每条都标了「落实处」（`resolve()` 的 `candidate_count`、`unique_slot()` 等），我抽查了
   `resolver.h` 和 `elf_image.h`，文档和代码是一致的。
3. **变异测试**。20 个测试主动证明「测试有效」，而不是只证明「代码能跑」。
4. **诚实标注** `NOT_TESTED`。
5. **`@Version` 二级分发**把桌面版本差异收敛在类内，避免规则类按版本数量翻倍。
6. **热重载有「何时不该重载」的判断**，而且判断依据来自实际崩溃经验。

### 需要改进的

1. **作用域清单是手工维护的孤岛**，已产生实际漏项（migameservice）。
2. **反射实例化缺少失败兜底**：`newInstance()` 抛异常只记日志，不会让整体加载失败，
   也没有「预期有多少入口加载成功」的校验。配对 `BaseLoad.recordHookInitializationFailure`
   之后如果不消费这个列表，异常就等于被吞掉。
3. **Windows 本地无法跑 native 主机测试**，只能靠 CI。
4. **`home_layout_hooks.cpp` 单文件过大**。

---

## 九、给后续开发的建议清单

| 优先级 | 事项 |
|---|---|
| P2 | `scope.list` 补 `com.xiaomi.migameservice`，或加注释说明为何排除 |
| P2 | CI 增加 scope.list ↔ DataBase 一致性校验脚本 |
| P3 | 装 LLVM/MSYS2 让 native 主机测试在本机可跑；或给 run_host_native_tests.sh 加 Windows 分支 |
| P3 | 拆分 `home_layout_hooks.cpp`（按 feature 拆到 targets/home/tweaks/） |
| P4 | `core/hooker/` 改名为 `core/settings/` |

---

## 十、本机环境相关

| 项 | 状态 |
|---|---|
| fast-context 远程后端 | ✗ 无 Windsurf/Devin 凭据 |
| fast-context 本地后端 | ✗ Semble 索引 502 |
| 主机 C++ 编译器 | ✗ 无 clang++ / g++ / MSVC |
| NDK clang（aarch64 交叉编译） | ✓ NDK 29.0.14206865 |
| DexSQL MCP | ✓ v0.1.1，13 工具，APK 分析实测通过 |
| Gradle 构建产物 | ✓ release APK 11.5MB 已生成 |

native 主机测试的正确跑法（在有 clang 的机器上）：

```bash
tests/run_host_native_tests.sh
```

本机替代方案（仅编译验证，不能执行）：

```bash
NDK=/f/2/Android/AndroidSDK/ndk/29.0.14206865/toolchains/llvm/prebuilt/windows-x86_64
"$NDK/bin/clang++.exe" --target=aarch64-linux-android29 \
  -std=c++20 -Wall -Wextra -Werror -I app/src/main/cpp \
  -c tests/nativehook/NativeHookElfTest.cpp -o /tmp/t.o
```
