# Lume 语言架构设计图
Lume 是一门面向胶水、GPU 加速与跨语言互操作的现代综合语言。
核心目标：提供极低的 FFI 开销、AOT/VM 双执行路径、无缝的 GPU 异构计算能力。

1. 编译与执行生命周期 (Data Flow)

```mermaid
graph TD
    A[test.lume 源码] --> B[Kotlin Parser & Compiler Frontend]
    
    B -->|KMP commonMain| C{目标平台分支}
    
    %% 开发调试路线
    C -->|Kotlin JVM| D[JVM 开发版 - 用于快速迭代]
    D -->|Panama FFI| E[调用 C ABI / 测试逻辑]
    
    %% 最终发布路线
    C -->|Kotlin Native| F[Native 发布版 - 单文件二进制]
    
    F -->|输出 IR| G[AOT 编译器路由]
    F -->|输出 Bytecode| H[VM 路由]
    F -->|输出 GPU 声明| I[GPU 路由]
    F -->|cinterop 直连| J[FFI 路由]

    G --> K[Julia Compiler 构建期]
    K --> L[C++ MLIR]
    L --> M[LLVM IR]
    M --> N[机器码 / PTX]
    
    H --> O[Rust VM 含 Immix GC]
    O -->|解释/执行| P[运行时]
    
    I --> Q[C++ GPU Engine]
    Q --> R[CUDA / OpenCL / Vulkan]
```

2. 核心模块与文件结构

```text
Lume lang
├── src/                    # 编译器前端 (Kotlin Multiplatform)
│   ├── commonMain/         # 纯 Kotlin: Lexer, Parser, AST, 类型检查, MLIR 生成逻辑
│   ├── jvmMain/            # 开发期: JVM CLI, Panama FFI 调用, JUnit 测试
│   └── nativeMain/         # 发布期: Native CLI, cinterop 绑定, 打包单文件
├── core/                   # 运行时与后端 (Rust / C++)
│   ├── mlir-backend/       # Rust + melior: 接收 Kotlin 生成的 MLIR 文本/对象
│   ├── vm/                 # Rust VM: 字节码解释器, 基于 Immix 算法的 GC
│   └── gpu/                # C++: CUDA / ONEAPI / OpenCL / Vulkan 图形与计算
├── ffi/                    # FFI 胶水层 (可选 Zig/C++ 编写)
│   ├── headers/            # 统一暴露的 C ABI 头文件
│   └── loader/             # 动态库加载与符号解析
├── ui/                     # Node.js + React (桌面端/调试可视化面板)
└── tools/                  # 构建脚本, 预编译 Julia 插件等
```

3. 技术选型与职责对照表

模块 实现语言 核心职责 优势 缺点/妥协
Frontend Kotlin (KMP) 词法/语法分析、AST、MLIR生成 强类型、IDE 支持好、JVM 调试极快 Kotlin/Native 编译慢
Compiler Julia (构建期) 复杂数学优化、代码生成 开发极快、科学计算生态强 构建慢，仅限构建期，不进用户环境
IR & Backend C++ & Rust MLIR 驱动、LLVM 降级 工业级优化、极高性能 内存不安全(C++)、开发慢
VM Runtime Rust 字节码解释、Immix GC、热加载 内存安全、无 GC 停顿、并发好 借用检查器限制动态类型设计
GPU C/C++ CUDA/Vulkan 底层调用 原生 API、性能天花板 开发效率极低、跨平台麻烦
FFI 胶水 Zig / C++ 提供统一 C ABI，内存生命周期管理 比 Rust 轻快，零成本调用 C 需严格手动管理内存
UI Node + React 图表可视化、项目配置面板 界面开发极快、生态好 性能一般，需通过 Sidecar 通信

4. FFI 与内存管理机制

Lume 的 FFI 不仅是一个模块，而是贯穿语言的核心能力：

- C ABI 桥梁：底层（Rust VM、C++ GPU）统一暴露 C ABI 接口。
- Kotlin JVM 端：使用 JDK 22+ 的 Project Panama (FFM API) 直接调用 C ABI，零 JNI 开销。
- Kotlin Native 端：使用 cinterop 生成原生绑定，运行时直接链接。
- Rust VM 内部：使用 libloading 动态加载外部 .so/.dll。
- 所有权传递：在 Lume 语法层显式标记 borrow / move / Ptr<T>，防止跨语言内存泄漏。

5. 关键底层组件选型

- MLIR 驱动：Rust 使用 melior 或 mlir-sys（性能好，比 C++ 安全）。
- Rust VM GC：采用 Immix 算法（Mark-Region）。
  - 参考库：chronostasys/immix（支持 LLVM StackMap）或 jatcwang/immix-rust。
- 无锁异步日志：
  - Rust VM 内部使用 zerolog-rs（基于 Thread-local SPSC 环形缓冲区，零锁竞争）。
  - 日志事件通过 FFI 回调传给 Kotlin 统一输出。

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
| `core/native/vendor/stringzilla/` | StringZilla v6 C 源码（C 99 头文件 + kernel + dispatch + CMake），MIT/Apache 双许可见 LICENSE |
| `core/native/lume_stringzilla_shim.c` | 只编译 Lume 用到的 StringZilla serial/SWAR 内核，导出稳定的 `lume_sz_*` C ABI |
| `ffi/headers/lume_abi.h` | 原生运行时 C ABI |
| `tools/setup-mlir.sh` | 本地准备 MLIR 工具链 + 打包 `liblume-mlir-capi.so` + 编译 Zig 运行时 |
| `tools/verify.sh` | 端到端验证 |

常用命令：

```bash
bash tools/setup-mlir.sh                        # 首次准备工具链（走镜像）
bash tools/verify.sh                            # 端到端验证，期望 answer() == 172
java --enable-native-access=ALL-UNNAMED -cp \
  "$HOME/WorkBuddy/tmp/LumeLang/lumec.jar" \
  lume.frontend.LumeCliKt examples/verify.lux --main answer
java -cp "$HOME/WorkBuddy/tmp/LumeLang/lumec.jar" \
  lume.frontend.LumeCliKt examples/syntax_showcase.lux --emit-only
java --enable-native-access=ALL-UNNAMED -cp \
  "$HOME/WorkBuddy/tmp/LumeLang/lumec.jar" \
  lume.frontend.LumeCliKt examples/verify.lux --runtime-info
java --enable-native-access=ALL-UNNAMED -cp \
  "$HOME/WorkBuddy/tmp/LumeLang/lumec.jar" \
  lume.frontend.LumeCliKt examples/runtime_showcase.lux --main answer   # 期望 42
EXPECTED=80 bash tools/verify.sh examples/str_showcase.lux              # 字符串内建，期望 80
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

> `liblume-mlir-capi.so` 由 apt 包的 `libMLIRCAPI*.a` 静态库链接而成（只做链接，不写 C 源码），因为 LLVM 官方 release 包不带 C API 静态库。运行时需要 `--enable-native-access=ALL-UNNAMED`。