# Lume 语言架构设计
Lume 是一门面向胶水、GPU 加速与跨语言互操作的现代综合语言。
核心目标：提供极低的 FFI 开销、AOT/VM 双执行路径、无缝的 GPU 异构计算能力。

> 阅读顺序：先看 §1.1「当前实现 v0.1」（已跑通，有验证产物），再看 §1.2「目标架构 v1.0」（规划，尚未实现）。
> 不要把两张图混为一谈——v0.1 里**没有** Julia、C++ MLIR 驱动或 Rust VM。

### 1.1 当前实现（v0.1，已验证）

前端是 Kotlin Multiplatform 的纯 Kotlin 子集；JVM 开发版通过 Project Panama（`java.lang.foreign`）
直连 MLIR C ABI 与 Zig 运行时，不存在 Julia 构建期或 C++ 中间层。native 版用 cinterop 走同一套 C ABI。

```mermaid
graph TD
    A["x.lux 源码"] --> B["Kotlin 前端 commonMain<br/>Lexer → Parser → Semantics → MlirEmitter"]
    B --> C{"目标平台"}
    C -->|Kotlin JVM 开发版| D["Panama FFI<br/>MlirC.kt + LumeRt.kt"]
    C -->|Kotlin/Native 发布版| D2["cinterop<br/>MlirC/LumeRt.native.kt"]
    D --> E["MLIR C ABI<br/>parse → verify → pass pipeline → LLVM IR"]
    D2 --> E
    E --> F["Zig 原生运行时 lume_rt<br/>libffi / libm / 日志 / StringZilla / GPU 探测"]
    F --> G["ExecutionEngine JIT<br/>lookup + downcall"]
    G --> H["结果（如 verify.lux → 172）"]
```

当前实现的十阶段链路见 §8，验证入口见 §8 的 `tools/verify.sh`。

### 1.2 目标架构（v1.0，规划中，尚未实现）

下图描述长期方向：把构建期数学优化交给 Julia、编译后端换成 C++ MLIR 驱动、VM 用 Rust + Immix GC。
这些组件**目前都不在仓库里**（旧的 Rust/C++/UI 原型已清理），仅作为演进目标保留。

```mermaid
graph TD
    A["x.lux 源码"] --> B["Kotlin 前端"]
    B --> C{"目标平台"}
    C -->|Native 发布版| D["AOT 编译路由"]
    C -->|VM 路由| E["字节码"]
    D --> F["Julia Compiler 构建期<br/>复杂数学优化 / codegen（规划）"]
    F --> G["C++ MLIR 驱动（规划）"]
    G --> H["LLVM IR → 机器码 / PTX"]
    E --> I["Rust VM + Immix GC（规划）"]
    I --> J["运行时"]
    K["CUDA / oneAPI / Vulkan 设备码（规划）"] --> H
```

2. 核心模块与文件结构

```text
Lume lang（v0.1 实际结构）
├── src/                    # 编译器前端 (Kotlin Multiplatform)
│   ├── commonMain/         # 纯 Kotlin: Lexer, Parser, AST, 类型检查, MLIR 生成逻辑
│   ├── jvmMain/            # 开发期: JVM CLI, Panama FFI 绑定 (MlirC/LumeRt/Pipeline)
│   └── nativeMain/         # 发布期: Native CLI, cinterop 绑定 (无 Panama)
├── core/native/            # Zig 原生运行时 (唯一后端胶水)
│   ├── lume_rt.zig         # libffi / libm / SPSC 日志 / GPU 探测 / StringZilla
│   ├── lume_stringzilla_shim.c  # header-only StringZilla C ABI shim
│   └── vendor/stringzilla/ # StringZilla v6 源码 (Apache-2.0)
├── ffi/headers/            # 统一暴露的 C ABI 头文件
├── native/cinterop/        # Kotlin/Native cinterop 定义 + 扁平 ABI 头
├── examples/               # .lux 样例 (verify / runtime / str / unroll / auto-unroll / large-loop / syntax)
├── docs/                   # 语法、StringZilla GPU 评估、运行时 ABI 契约
├── licenses/               # 第三方完整许可证
└── tools/                  # setup-mlir / build-native-libs / verify / test-boundaries
```

> 目标架构（§1.2）里的 `core/mlir-backend/`、`core/vm/`、`core/gpu/`、`ui/` 尚未实现，
> 旧的 Rust/C++/UI 原型已删除，不在当前目录树中。

3. 技术选型与职责对照表（v0.1 现状）

| 模块 | 实现 | 核心职责 | 状态 |
|---|---|---|---|
| Frontend | Kotlin (KMP) | 词法/语法分析、AST、语义检查、MLIR 生成 | ✅ 已实现 |
| MLIR 后端 | MLIR 23 C API | verify、pass 降级、LLVM IR、ExecutionEngine JIT | ✅ 经 Panama 直连，无 C++ 中间层 |
| 原生运行时 | Zig | libffi 缓存调用、libm 分层、SPSC 日志、GPU 探测、StringZilla | ✅ 已实现 |
| Kotlin/Native | cinterop | 发布版直连 C ABI，不用 Panama | ✅ 源码就绪，单文件化未完成 |
| 数学优化 | Julia 构建期 | 复杂数学优化、codegen | ⬜ v1.0 规划 |
| VM Runtime | Rust + Immix | 字节码解释、GC、热加载 | ⬜ v1.0 规划 |
| GPU 设备码 | CUDA/oneAPI/Vulkan | 生成 PTX / SPIR-V / Level-Zero 内核 | 🚧 仅探测与 CPU 回落，设备码未生成 |
| UI | Node + React | 可视化面板 | ⬜ v1.0 规划 |

4. FFI 与内存管理机制

Lume 的 FFI 是一等公民，贯穿语言核心：

- C ABI 桥梁：Zig 运行时统一暴露 `lume_abi.h` 定义的 C ABI（含 ABI 版本校验，见 [`docs/runtime-abi.md`](docs/runtime-abi.md)）。
- Kotlin JVM 端：JDK 22+ 的 Project Panama（FFM API）直接调用 C ABI，零 JNI 开销。
- Kotlin Native 端：cinterop 生成原生绑定，静态链接 `liblume_rt.a`，运行时直接链接。
- 动态函数调用：`lume_ffi_bind` 用 libffi 缓存绑定，bind 一次、call 多次，避免每次重解析签名。
- 所有权传递：语法层用 `borrow / move / Ptr<T>` 标注（规划完整所有权系统，当前先按 C ABI 扁平值传递）。

5. 关键底层组件选型（v0.1 已落地）

- MLIR 驱动：直接用 MLIR C API（Kotlin 侧自己声明签名），不经过 Rust/melior 或 C++ wrapper。
- 数学：热路径直接 libm / LLVM 内建，不经 `ffi_call`；exact/fast/batch 三档。
- 无锁异步日志：Zig 侧 SPSC 环形缓冲区，满时丢事件并计数（`lume_log_dropped_count()`），生产者不阻塞；通过 FFI 回调交给 Kotlin 输出。
- 字符串：StringZilla v6 header-only serial/SWAR 内核，SIMD dispatch 与 GPU 批量 API 见 [`docs/stringzilla-gpu.md`](docs/stringzilla-gpu.md)。
- 目标架构的 Rust Immix GC、Julia 构建期见 §1.2，尚未实现。

6. 开发与调试环境

- VSCode (唯一主力 IDE)
  - 插件：CodeLLDB, Kotlin, Kargo。
  - settings.json 配置："debug.allowBreakpointsEverywhere": true。
- 双版本调试策略：
  - 日常开发：跑 jvmMain，享受秒级编译和 IDEA/VSCode 的顶级调试体验。
  - 底层验证：用 LLDB 调试 Kotlin/Native 生成的 .kexe 文件，解决 FFI 或内存问题。
- Native 增量编译：在 gradle.properties 开启 kotlin.incremental.native=true。
			 
7. 设定

- 语言名：Lume
- 后缀名：.lux
- 编译器名：LumeC
- 内存回收器：LumeGC

---

## 8. 当前实现与验证（v0.1）

开发期编译链路已全部落在 **Kotlin JVM**，后端通过 **Project Panama FFI**（`java.lang.foreign`，JDK 22+）直连 MLIR C ABI，不再依赖 Rust 胶水层：

```
.lux 源码
  → 1/10 词法 (Lexer)
  → 2/10 语法 (Parser)
  → 3/10 语义 (SemanticAnalyzer：名字/可变性/类型/效果/穷尽性)
  → 4/10 MLIR 发射 (MlirEmitter)
  → 5/10 MLIR 验证 (mlirOperationVerify)
  → 6/10 方言降级 (OpPassManager textual pipeline)
  → 7/10 LLVM IR 翻译 (mlirTranslateModuleToLLVMIRToString)
  → 8/10 Zig 原生运行时初始化 (lume_rt_init)
  → 9/10 GPU 后端探测 (CUDA → oneAPI → Vulkan)
  → 10/10 JIT 执行 (ExecutionEngine lookup + downcall)
```

关键文件：

| 文件 | 职责 |
|---|---|
| `src/commonMain/kotlin/lume/frontend/` | Lexer / Parser / AST / 语义分析 / MLIR 发射 |
| `src/commonMain/kotlin/lume/frontend/StrBuiltins.kt` | `str.*` 内建表：语义与 MLIR 共用的 StringZilla 签名 |
| `src/jvmMain/kotlin/lume/frontend/MlirC.kt` | MLIR C API 的 Panama 绑定 |
| `src/jvmMain/kotlin/lume/frontend/LumeRt.kt` | Zig 原生运行时的 Panama 绑定（FFI / 数学 / 日志 / GPU / 字符串） |
| `src/jvmMain/kotlin/lume/frontend/Pipeline.kt` | 十阶段生命周期驱动 |
| `src/jvmMain/kotlin/lume/frontend/LumeCli.kt` | CLI |
| `core/native/lume_rt.zig` | Zig 原生运行时：libffi 缓存调用、libm 分层、SPSC 日志、GPU 探测、StringZilla 字符操作 |
| `core/native/vendor/stringzilla/` | StringZilla v6 C 源码（C 99 头文件 + kernel + dispatch + CMake），Apache-2.0 许可见 LICENSE |
| `core/native/lume_stringzilla_shim.c` | 只编译 Lume 用到的 StringZilla serial/SWAR 内核，导出稳定的 `lume_sz_*` C ABI |
| `src/nativeMain/kotlin/lume/frontend/` | Kotlin/Native 版 MLIR / runtime / Pipeline / CLI（cinterop，无 Panama） |
| `native/cinterop/` | Kotlin/Native cinterop 定义与扁平 C ABI 头 |
| `ffi/headers/lume_abi.h` | 原生运行时 C ABI（含 `LUME_RT_ABI_VERSION`） |
| `tools/setup-mlir.sh` | 本地准备 MLIR 工具链 + 打包 `liblume-mlir-capi.so` + 编译 Zig 运行时 |
| `tools/build-native-libs.sh` / `.ps1` | 为 Kotlin/Native 构建 `liblume_rt.a` 与 MLIR CAPI 库 |
| `tools/verify.sh` | JVM 端到端验证 + 三个边界断言（ABI/环满/无 GPU 回落） |
| `tools/test-boundaries.sh` | 四类黑盒边界测试（FFI 失败/GPU 回落/SPSC/数学） |
| `tools/bench-stringzilla.sh` | StringZilla vs libc 吞吐基准（结果见 `docs/benchmarks.md`） |
| `docs/runtime-abi.md` | v1 运行时 ABI 契约（稳定入口、扩展面、版本规则、error buffer 生命周期） |
| `docs/benchmarks.md` | 基准方法与当前结果（含 serial shim 慢于 glibc memmem 的如实记录） |
| `.github/workflows/build.yml` | Linux/macOS/Windows 矩阵构建 jar 与 native 可执行文件 |

常用命令：

```bash
bash tools/setup-mlir.sh                        # 首次准备工具链（走镜像）
bash tools/verify.sh                            # 端到端验证，期望 answer() == 172
# 本机大内存机器上需 -Xmx512m，避免 JVM 预留地址空间导致 MLIR dlopen 失败（见 §10 排错）
java --enable-native-access=ALL-UNNAMED -Xmx512m -cp \
  "$HOME/WorkBuddy/tmp/LumeLang/lumec.jar" \
  lume.frontend.LumeCliKt examples/verify.lux --main answer
java -Xmx512m -cp "$HOME/WorkBuddy/tmp/LumeLang/lumec.jar" \
  lume.frontend.LumeCliKt examples/syntax_showcase.lux --emit-only
java --enable-native-access=ALL-UNNAMED -Xmx512m -cp \
  "$HOME/WorkBuddy/tmp/LumeLang/lumec.jar" \
  lume.frontend.LumeCliKt examples/verify.lux --runtime-info
java --enable-native-access=ALL-UNNAMED -Xmx512m -cp \
  "$HOME/WorkBuddy/tmp/LumeLang/lumec.jar" \
  lume.frontend.LumeCliKt examples/runtime_showcase.lux --main answer   # 期望 42
EXPECTED=80 bash tools/verify.sh examples/str_showcase.lux              # 字符串内建，期望 80
EXPECTED=140 bash tools/verify.sh examples/unroll_showcase.lux          # @unroll 全展开，期望 140
EXPECTED=14 bash tools/verify.sh examples/auto_unroll_showcase.lux      # 小边界自动 affine.for，期望 14
EXPECTED=328350 bash tools/verify.sh examples/large_loop_showcase.lux   # 大边界退回 scf.for，期望 328350
EXPECTED=9 bash tools/verify.sh examples/struct_showcase.lux            # struct 字段访问，期望 9
EXPECTED=2 bash tools/verify.sh examples/reprc_showcase.lux             # @repr(C) u32=i32，期望 2
bash tools/test-boundaries.sh                          # 四类边界，6/6
bash tools/bench-stringzilla.sh                        # StringZilla vs libc 吞吐
bash tools/build-native-libs.sh                        # 构建 native 依赖库（Linux/macOS）
gradle --no-daemon jvmJar linkReleaseExecutableLinuxX64 # jar + native 可执行文件
java --enable-native-access=ALL-UNNAMED -Xmx512m -cp \
  "$HOME/WorkBuddy/tmp/LumeLang/lumec.jar" \
  lume.frontend.LumeCliKt examples/verify.lux --runtime-info --json
```

---

## 9. 字符操作：StringZilla 一等接入

字符串不再自己写扫描循环，全部走 vendor 进来的 **StringZilla v6**（C 99；当前通过 `lume_stringzilla_shim.c` 走 header-only 的 serial/SWAR 内核，不要求调用方装任何系统库）。vendor 里的 AVX2/AVX-512 dispatch 源码完整保留，后续接静态库时可直接升级。

Lume 源码里用统一的 `str.*` 内建，签名对所有后端一致：

```lume
answer = () -> (r: i64):
    pos   = str.find("hello lume", "lume")      # 首次出现，未找到 -1
    last  = str.rfind("abcabc", "abc")          # 最后一次出现
    times = str.count("banana", "ana")          # 计数允许重叠
    same  = str.equal("lume", "lume")           # bool
    ord   = str.compare("abc", "abd")           # -1 / 0 / 1
    code  = str.utf8_count("你好")               # 码点数，不是字节数
    h     = str.hash("lume", 0)                 # 第三参数是 seed
    s     = str.bytesum("A")                    # 校验和
    r = pos + last + times
```

- 偏移与长度统一按**字节**计，`i64`；未找到返回 `-1`。
- 字符串字面量在 MLIR 里直接带全局数组长度；普通 `str` 值通过 `@lume_str_len` 取长度（Lume 字符串均以 NUL 结尾）。
- 热路径零分配、零拷贝；`lume_str_*` 全部是扁平 C ABI，可由 MLIR JIT 和 Panama 直接调用。
- `--runtime-info` 会打印 StringZilla 版本、CPU 能力掩码与一次 `find/count/utf8_count` 冒烟结果。

> 本地 JVM 路径的 `liblume-mlir-capi.so` 由 MLIR C API 静态库链接而成（只做链接，不写 C 源码）。运行时需要 `--enable-native-access=ALL-UNNAMED`。

## 10. Kotlin/Native 版本

`src/nativeMain/` 是独立的 native 后端，直接通过 cinterop 调用 C ABI，**不使用 Project Panama**，因此不需要 JVM：

- `liblume_rt.a` 静态链接进可执行文件（含 StringZilla shim 与 libffi 调用后端）；
- MLIR C API 当前以 `liblume-mlir-capi.so/.dylib/.dll` 形式链接，发布包需带上该库；
- Linux/macOS/Windows 的 GitHub Actions 矩阵会同时产出 `jvmJar` 与 native 可执行文件；
- `--runtime-info --json` 输出单行 JSON，便于 CI 断言；
- `LUME_GPU_DISABLE=all` 可强制走 CPU 回落，`LUME_RT_ABI_VERSION` 在启动时校验。

当前 native 版本尚未做到“整个可执行文件只含一个文件”——runtime 已静态链接，但 MLIR 仍是动态库。后续可将 MLIR C API 静态归档一并交给 cinterop，完成真正的单文件发布。

### 排错：JVM 报 `Cannot open library: liblume-mlir-capi.so`

在 Arch Linux（大内存机器）上混用 apt 提取的 MLIR 工具链时，JVM 干净进程可能在
`dlopen` 阶段报 `Cannot open library: liblume-mlir-capi.so` 或
`libMLIR.so.23.1: 无法从共享目标中映射段`，而同一库用 `ctypes`/C 却能正常加载。
根因是 JVM 默认按物理内存规模预留了巨大的堆地址空间，约 117MB 的 `libMLIR.so.23.1`
的 `PT_LOAD` 段在地址空间被 JVM 占用后无法映射。解决办法是显式限制堆大小：

```bash
java --enable-native-access=ALL-UNNAMED -Xmx512m \
  -cp <jar> lume.frontend.LumeCliKt <source.lux> --mlir-lib <liblume-mlir-capi.so>
```

实测 `-XX:-UseCompressedOops` 单独使用无效，`-Xmx512m` 单独使用即可通过（前端 + JIT
远用不到 512MB 堆）。`tools/verify.sh` 已默认带上该参数；CI 的干净环境不需要。
native（Kotlin/Native）最终可执行文件不走 JVM，因此运行时**不受此问题影响**；但**编译期**
Kotlin/Native 工具链 `run_konan` 写死了 `-Xmx3G`，在同一类大内存机器上会报
`Could not allocate compressed class space`。编译时用环境变量覆盖堆上限：

```bash
JAVA_OPTS="-Xmx1g" gradle --no-daemon linkReleaseExecutableLinuxX64
```

CI runner 内存规整，通常不需要该覆盖。

## 11. 许可证

- Lume 本体：[MIT](LICENSE)。
- 第三方依赖与打包说明：[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
- StringZilla 是 **Apache-2.0**，不是 MIT；完整许可证在 [`licenses/STRINGZILLA-Apache-2.0.txt`](licenses/STRINGZILLA-Apache-2.0.txt)，vendored 目录内也保留了原始 `LICENSE`。
- StringZilla 的 CUDA/HIP/Metal 批量内核评估见 [`docs/stringzilla-gpu.md`](docs/stringzilla-gpu.md)。
