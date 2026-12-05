# Lume 项目 TODO

> 更新：2026-12-06 · 状态以 `tools/verify.sh` 端到端验证和 `examples/str_showcase.lux` 为准。
> 图例：✅ 已完成 · 🚧 WIP（已开工，未收尾）· ⬜ 未完成（规划中）· [~] 当前架构不适用（前置特性未引入）

## 性能优化总纲（整理自 2026-12-05 讨论）

两个核心结论先放在这里，后面的优化项都以此为准：

1. **除了暴力枚举剪枝之外，对解释器 / 数值语言收益最高的大多是编译期优化 + 运行时特化，不是单纯的「算法」**。暴力枚举剪枝属于「问题层面」的算法优化，和「让代码本身跑更快」不是一类。
2. **原生 C 很难稳定超过，但在特定场景可以打平甚至局部更快；通用场景想持续比 C 快非常难**。只要带动态类型 / 自动内存 / 边界检查 / 字节码分发就有固有开销；哪怕上 JIT，保守的类型检查与安全约束也会拖后腿。持平的场景来自：更强的静态分析（自动向量化 / 分块 / 边界检查消除，而手写 C 未必做）、薄封装 + 高度优化的 BLAS/SIMD 后端、追踪 JIT 命中热点消除动态分发。
> 定位：一轮优化的目标是**缩小差距、接近 C**，不是「加几个 pass 就超过 C」。

---

## ✅ 已完成

### 前端（Kotlin）
- [x] 完整生命周期：Lexer → Parser → SemanticAnalyzer → MlirEmitter → MLIR verify → lowering → LLVM IR → JIT
- [x] 语法：标注、效果 `!io/!gpu`、块表达式、struct/tuple 模式、闭区间 `..=`、提前 `return`、`match` 穷尽性
- [x] **集合迭代 `for x in Array<T>`**：语义层允许 Array 迭代并把循环变量绑定为元素类型 T；emitter 用 `affine.for/scf.for` + `memref.load a[i]` 现场取元素，累加器语义不变。`examples/array_for_showcase.lux` 求和=100，固化进 `verify.sh` 第 14 组断言
- [x] `gpu kernel(args)` 单一语法，调用方 `!gpu` 效果传播检查
- [x] `str.*` 字符内建（`find / rfind / count / equal / compare / hash / bytesum / utf8_count`），语义与 MLIR 共用 `StrBuiltins.kt` 签名表
- [x] **循环优化接线：`@unroll` + 常量边界自动 `affine.for`**——AST/Parser/Semantics/Emitter 全链路。字面量边界且 trip count ≤16 自动发 `affine.for`，`@unroll` 强制任意正数 trip 全展开，更大边界退回 `scf.for` 防代码爆炸；pipeline 接入 `func.func(affine-loop-unroll{unroll-factor=-1})` + `lower-affine`。实测：8 次→8 条 `llvm.mul`（结果 140）、4 次自动→4 条（14）、100 次保持 1 条循环体 `llvm.mul`（328350，emit 仍为 `scf.for`）。固化进 `verify.sh` 第 4/5 组断言；回归 `verify.lux` 172

### 后端与运行时
- [x] MLIR C API 经 Panama FFI 直连：解析、验证、pass pipeline、LLVM IR、ExecutionEngine JIT
- [x] Zig 原生运行时 `lume_rt.zig`：libffi 缓存绑定（bind 一次、call 多次）、C ABI 扁平化
- [x] 数学分层：libm exact 档、LLVM 内建 fast 档、4 路向量 batch 档
- [x] zerolog 风格日志：SPSC 环 + 后台线程格式化 + Panama upcall 回调
- [x] GPU 按 CUDA → oneAPI → Vulkan 优先级探测，统一 launch ABI，无库时 CPU 回落
- [x] **GPU 阶段 1：真 dispatch 骨架 + CUDA PTX 链路**：`BackendInfo.cuda_api` 解析 CUDA Driver 最小函数表；`lume_gpu_register_kernel_ptx` PTX 注册表（复制字符串）；`lume_gpu_launch_i64` 只在 CUDA ready + kernel 注册 PTX 时走设备路径，其他情况全回落 CPU；`lume_gpu_selftest` 用固定 PTX（a0+a1+a2+a3=100）自检，PTX 由驱动 JIT 不需 ptxas；Kotlin JVM/Native 两侧接线，`--runtime-info --json` 增 `gpu_cuda_api_ready` / `gpu_ptx_kernels`。`tools/verify-gpu-dispatch.sh` 4/4 通过（无 GPU 沙箱），`docs/gpu-codegen-plan.md` 阶段 1 标完成
- [x] **StringZilla v6 合并**：`core/native/vendor/stringzilla/` 内置 C 99 源码，`lume_stringzilla_shim.c` 用 header-only 方式编译实际用到的 serial/SWAR 内核，不依赖系统安装包
- [x] `lume_rt.zig` 的 `lume_sz_*` 适配层 + `lume_str_*` 扁平 C ABI + Kotlin Panama 绑定 + `--runtime-info` 版本/能力掩码冒烟输出
- [x] 端到端样例：`examples/verify.lux`（172）、`examples/runtime_showcase.lux`（42）、`examples/str_showcase.lux`（80）
- [x] C ABI 版本 `LUME_RT_ABI_VERSION`，JVM/native 启动时校验；SPSC 环满丢事件并计数；`LUME_GPU_DISABLE=all` 强制 CPU 回落
- [x] `--runtime-info --json` 单行 JSON 输出，CI 可直接断言

### Kotlin/Native 与发布
- [x] `src/nativeMain/` 独立 cinterop 后端，不依赖 Panama：MlirC / LumeRt / Pipeline / CLI
- [x] `liblume_rt.a` 静态链接进 native 可执行文件；MLIR CAPI 当前仍为动态库
- [x] 跨平台构建脚本（`tools/build-native-libs.sh` / `.ps1`）与 GitHub Actions 矩阵：Linux / macOS / Windows 同时产出 jar 与 native 可执行文件
- [x] 修复 CI 致命缺陷：官方 LLVM tarball 不含 `libMLIRCAPI*.a`，Linux job 先跑 `tools/fetch-mlir-capi.sh` 从清华 apt 镜像取 `libmlir-23-dev`；`build-native-libs.sh` 自动回退到 apt 库目录
- [x] CI artifact 补打 `LICENSE` / `THIRD_PARTY_NOTICES.md` / `licenses/`，确保 MIT + Apache-2.0 声明随每个发布包分发

### 工程化与许可证
- [x] 下载全部走镜像（gh-proxy / USTC / 清华），不依赖 root
- [x] 删除废弃 Rust/C++/UI 原型与本地产物，补全 `.gitignore`；再次清理残留的 `tools/build-all.sh`（仍在调用已删除的 cargo/cmake 后端）
- [x] 项目 MIT `LICENSE`；StringZilla Apache-2.0 完整许可证与 `THIRD_PARTY_NOTICES.md` 一并打包
- [x] `tools/setup-mlir.sh` 一键准备 MLIR 与原生库；`tools/verify.sh` 端到端验证
- [x] 定位并修复 Arch 大内存机器上 JVM `dlopen` MLIR 失败：根因是默认大堆预留地址空间，`-Xmx512m` 即可（`-XX:-UseCompressedOops` 无效）；已固化到 `tools/verify.sh` 与 README 排错章节
- [x] 边界测试 `tools/test-boundaries.sh`：FFI 绑定失败错误、GPU 全失败回落、SPSC 环满计数字段、数学 exact 档一致性，6/6 通过
- [x] `tools/verify.sh` 内嵌三个边界断言：ABI 版本校验（`abi_version=1`）、SPSC 环满计数、无 GPU 回落（`gpu_active=none` 且 `!gpu` 仍返回 42）；主验证 172 + 3/3 断言全绿
- [x] `docs/runtime-abi.md`：v1 ABI 契约（稳定入口面、扩展面、线程与所有权、`lume_rt_error` 静态 buffer 生命周期、cinterop 扁平头对应关系），87 行
- [x] README 架构图拆成「当前实现 v0.1」与「目标架构 v1.0」两张，修正 `test.lume`→`x.lux`、清理已删除的 Rust/C++/UI 目录描述；THIRD_PARTY_NOTICES 补 libm/libc 行
- [x] 定位 Kotlin/Native 编译在本沙箱的三级环境障碍：`run_konan` 写死 `-Xmx3G`、tar 解压恢复 1970 时间戳被禁（utime）、fork 的 worker JVM 地址空间耗尽（连 64MB metaspace 都分配失败）。均属环境问题非代码问题；CI 干净 runner 不受影响
- [x] **struct 构造与字段访问落地**：`emitStructInit` 用 `llvm.insertvalue`、`emitField` 用 `llvm.extractvalue` 替换 `undef` 占位（按声明顺序索引）；修复 FloatLit 发射 bug（`"$e.value"` → `"${e.value}"`，`syntax_showcase` 的 f64 常量不再非法）。`examples/struct_showcase.lux` 返回 9，固化进 `verify.sh` 第 6 组断言
- [x] **@repr(C) C ABI 字段宽度**：`SemanticInfo` 保存 `structReprC` 集合；`mlirStructType` 对 repr(C) 的 `u32` 发 `i32`、`u64/usize` 发 `i64`，并在 insert/extract 两侧做 trunci/extsi 宽度适配。`examples/reprc_showcase.lux` 返回 2，固化进 `verify.sh` 第 7 组断言
- [x] **性能基准** `tools/bench-stringzilla.sh` + `docs/benchmarks.md`：实测当前 serial/SWAR shim 的 `find` 5.04 GB/s vs glibc memmem 10.15 GB/s（0.50x，因 AVX2 未启用）、utf8 计数 1.10x；如实记录差距，对应 SIMD dispatch WIP
- [x] **struct 具名返回槽落地**：`mlirType` 把具名 struct 映射为 `!llvm.struct<...>`（原先错误回退成 `i64`）；struct/`!llvm.ptr` 返回槽改走 SSA，不再用非法 `memref<1x!llvm.struct<...>>`/`memref<1x!llvm.ptr>`；`zero()` 对 struct 发 `llvm.mlir.undef`。`examples/struct_return_showcase.lux` 跨函数返回 Vec3 并取字段求和得 6，固化进 `verify.sh` 第 8 组断言
- [x] **类 NumPy 阶段三：向量化逐元素运算**：`array.vadd/vmul` 由 emitter 直发 `vector.transfer_read` + `arith.addi/muli` on `vector<NxT>` + `vector.transfer_write`，pipeline 加 `convert-vector-to-llvm`（JVM/native 同步），LLVM IR 实测 `<4 x i64>` 向量 load/add/mul；pipeline 另加 `linalg-fuse-elementwise-ops` 融合相邻 linalg。`examples/array_vector_showcase.lux`（vadd+vmul+sum=100）固化进 `verify.sh` 第 13 组断言。**未走 MLIR pass 自动向量化**：MLIR 23 CAPI 未注册 linalg vectorize pass，`transform-interpreter` 的 sequence 残留无法翻译到 LLVM IR，故改为 emitter 直发（更可控，不影响阶段一/二路径）
- [x] **类 NumPy 阶段二：归约与零拷贝切片**：`array.sum/array.mean` 全数组归约（`linalg.generic` reduction iterator，0D memref 读回；mean 统一 f64）、`a[l:r]` 左闭右开切片（`memref.subview` 静态 offset/size/stride，零拷贝；边界限整数字面量并编译期越界检查）。`examples/array_reduce_showcase.lux`（sum+mean=15）、`array_slice_showcase.lux`（切片索引+归约=150）固化进 `verify.sh` 第 12 组断言
- [x] **类 NumPy 阶段一：数组字面量 + 逐元素运算**：`Array[e1,...]` 解析/AST/类型推断（`Array<T>`）、编译期广播与元素类型检查（`SemanticAnalyzer.inferBinary`）、emitter 用 `memref<NxT>` + `linalg.generic`（`#map1d`/`#map0d`）发射 `+ - * /`，索引走 `memref.load`；降级管线新增 `convert-linalg-to-loops`（JVM/native 两侧）。`examples/array_showcase.lux`（广播=12）、`array_ops_showcase.lux`（数组+数组/f64 乘法=34）固化进 `verify.sh` 第 11 组断言
- [x] **struct/tuple 模式匹配真正解构**：重写 `MlirEmitter.bindPatternVars`，`StructPat`/`TuplePat` 分支用 `llvm.extractvalue` 从聚合体 subject 逐字段取值并绑定子变量（原先重复绑定整个 SSA 导致取不到字段）；`repr(C)` 字段复用 `emitField` 的宽度适配。`examples/pattern_match_showcase.lux` 解构 Vec3 求和得 6，固化进 `verify.sh` 第 10 组断言
- [x] **前后缀匹配内建** `str.starts_with/str.ends_with`：runtime 用 `lume_sz_equal_best` 比较等长前/后缀切片（空模式返回 true、超长返回 false），`StrBuiltins` + `MlirEmitter` 全链路接线。`examples/str_prefix_showcase.lux` 返回 4，固化进 `verify.sh` 第 15 组断言；`docs/syntax.md` 与 `docs/runtime-abi.md` 同步
- [x] **ASCII 大小写内建** `str.to_lower/str.to_upper`：runtime 侧 `lume_str_to_lower/to_upper` 把只读字面量拷贝到 4 槽轮换静态 buffer 后原地 ASCII 转换（非线程安全、指针下次调用前有效）；`StrBuiltins` + `MlirEmitter.emitStrCall` 全链路接线。`examples/str_case_showcase.lux` 返回 1712，固化进 `verify.sh` 第 9 组断言；`docs/syntax.md` 与 `docs/runtime-abi.md` 同步

---

- [x] **SLEEF 批量数学接入（runtime 层）**：vendor SLEEF 4.0.0 + 依赖 tlfloat 1.15.0 到 `core/native/vendor/sleef/`（archlinuxcn 清华镜像拉包解包，无 root）；`lume_sleef_shim.c` 用 `dladdr` 自定位 + `dlopen` 动态加载，CPU 特性检测 AVX-512 优先/AVX2 次之，缺库自动回落 libm；`lume_rt.zig` 导出 `lume_math_{sin,cos,exp,log,sqrt}_batch8` + `backend/ready/selftest`；JVM/Native 两侧接线，`--runtime-info --json` 增 `math_backend/math_sleef_ready/math_sleef_selftest`。`tools/verify-sleef.sh` 5 算子 × (8/16/10/3) 元素全匹配 libm，固化进 `verify.sh` 第 18 组。许可证 **BSL-1.0**（非早期误记的 BSD-3），补 `licenses/SLEEF-BSL-1.0.txt` 与 THIRD_PARTY_NOTICES
- [x] **全局数组常量静态存储（修复 alloca 悬空 bug）**：顶层 `a = Array[...]` 原先发射 `memref.alloca` 的 `func.call @__lume_const_a()`，描述符指向栈帧，返回后悬空，多次调用覆盖同一栈区导致 `a[2]+(a+b)[2]` 得 36 而非 63。改为 `memref.global "private" constant @a_data = dense<[...]>` + 返回 `memref.get_global`，`constTypes` 也从 `!llvm.ptr` 修正为真实 `memref<NxT>`。`examples/global_array_showcase.lux`=63，固化进 `verify.sh` 第 21 组。仅字面量元素走静态存储，含表达式元素回退旧路径（只读场景）
- [x] **数组下标边界检查 + 编译期消除**：安全模式下 `arr[i]` 发 `cf.assert(0<=i<len)`（越界 abort 而非静默越界读），编译期可证安全时自动消除；`--no-bounds-check` 全局关闭。`examples/bounds_check_showcase.lux`=110，固化进 `verify.sh` 第 20 组。注意全局数组常量返回类型有既有 bug（`!llvm.ptr` 声明 vs memref 实际），样例用函数内局部数组规避
- [x] **SLEEF 语言层内建 `array.sin/cos/exp/log/sqrt`**：`ArrayBuiltins.mathOp` 识别单 `Array<f64>` 参数，Semantics 做类型检查并登记 builtin effect；emitter 用 `memref.extract_aligned_pointer_as_index` + `llvm.inttoptr` 把连续 buffer 同时作 src/dst 传给 `lume_math_*_batch8`，原地写回零分配（runtime 自动 AVX-512/AVX2/libm 回落）。`examples/array_math_showcase.lux` 返回 5，固化进 `verify.sh` 第 19 组；`docs/syntax.md` 同步
- [x] **数组热路径下沉 Zig：`array.dot(a, b)`**：Zig runtime 导出 `lume_array_dot_i64`（4 路 i64 SIMD 乘加 + 尾部标量）与 `lume_array_dot_selftest`；emitter 用与 SLEEF 相同的 buffer 指针提取链路调用 runtime，跳过 linalg 的标量降级。Semantics 限定两个等长 `Array<i64>`，emitter 编译期检查静态长度。`examples/array_dot_showcase.lux`=198，固化进 `verify.sh` 第 23 组；JVM/native 绑定 + `--runtime-info --json` 的 `array_dot_selftest` 字段同步，ffi/cinterop 头文件补声明
- [x] **zerolog 结构化日志增强**：① Zig runtime 新增 `lume_log_structured` + `lume_log_set_callback_ex`，字段用二进制 TLV（str/i64/f64/bool），热路径只 memcpy；② `lume_log_set_level` / `lume_log_set_sampling` 在生产者侧过滤，`lume_log_filtered_count()` 与环满 `dropped` 分开统计；③ `LogFields.kt` 放 commonMain，JVM（Panama upcall 解析 TLV 填 `LogEvent.fields`）与 Native（cinterop `staticCFunction` 回调）输出对齐。`tools/verify-log.sh` 6/6（TLV 往返、级别过滤、采样位置、旧回调兼容），固化进 `verify.sh` 第 24 组
- [x] **UAX #29 分段计数 `str.grapheme_count` / `str.word_count`**：StringZilla `utf8_graphemes/serial.h` + `utf8_wordbreaks/serial.h`（header-only，shim 产物 ~91KB），按字节长度临时分配 lengths 数组后只返回计数；Zig runtime 导出 `lume_str_grapheme_count` / `lume_str_word_count`；前端复用 `StrBuiltins` 单参数 i64 spec + `emitStrCall` 通用路径。grapheme 把组合序列/ZWJ emoji 算 1（`"👨‍👩‍👧‍👦"`=1 vs utf8 码点=7），word 含空白段（`"hello world"`=3）。`examples/str_unicode_segments_showcase.lux`=17，固化进 `verify.sh` 第 27 组；ffi/cinterop 头文件 + 文档同步
- [x] **UAX #29 句子边界计数 `str.sentence_count`**：StringZilla `utf8_sentences/serial.h` header-only 接入同一 shim，按字节长度临时分配 lengths 数组后只返回计数（空串直接 0）；Zig runtime 导出 `lume_str_sentence_count`，前端继续复用单参数 i64 spec + `emitStrCall`。语义：`"Hello world."`=1、`"One. Two! Three?"`=3、`"你好。世界！"`=2，句末空白并入前一段；缩写（如 `Dr.`）按 StringZilla 当前规则处理，不做词典例外。`examples/str_unicode_sentences_showcase.lux`=6，固化进 `verify.sh` 第 28 组；ffi/cinterop 头文件与 `syntax.md` / `runtime-abi.md` 同步
- [x] **Unicode 大小写无关比较 `str.iequal`**：StringZilla `utf8_uncased/serial.h` 的 `sz_utf8_uncased_order_serial`（header-only，产物仅 +48KB）经 shim `lume_sz_utf8_iequal_best` → Zig `lume_str_iequal` → 前端 `StrBuiltins` 通用双字符串 spec；语义/emitter 全走既有 str 内建分支，无需单独类型检查。覆盖 ASCII（`HELLO/hello`）与 Latin-1（`Ä/ä`）一对一 fold；`ß↔SS` 这类一对多折叠长度变化不支持，已在文档标注。`examples/str_unicode_showcase.lux`=4，固化进 `verify.sh` 第 26 组；ffi/cinterop 头文件同步
- [x] **GPU 阶段 2：前端自动 PTX codegen（离线）**：emitter 对 `@gpu.kernel` 额外发独立 `gpu.module @lume_gpu_kernels { gpu.func @lume_kernel(%out: memref<1xi64>, %p0..%p3: i64) kernel { ... } }`（只支持 i64 参数/返回，与阶段 1 ABI 对齐）；`GpuPtx.kt` 用本地 MLIR 23 工具链 `mlir-opt --convert-gpu-to-nvvm` → `--convert-nvvm-to-llvm` → 拆 `gpu.module` 包裹（否则 translate 只产空 IR）→ `mlir-translate --mlir-to-llvmir` → `llc -mtriple=nvptx64-nvidia-cuda` 得 PTX。CLI 加 `--dump-gpu-module` / `--dump-ptx`；`tools/verify-gpu-codegen.sh` 3/3（module 结构 + PTX 标记 + CPU 回落 42）。**PTX 自动注册/launch 推到阶段 3**：阶段 2 设备签名 9 参数（memref 展开）与阶段 1 launch ABI 5 参数不一致，v0.1 默认仍 CPU 回落；详见 `docs/gpu-codegen-plan.md`

---

## 🚧 WIP（已开工，未收尾）

- [ ] **循环向量化**：`affine-super-vectorize` 实测对当前标量累加循环无有效产出（reduction 选项语法也受限），暂不硬接；等类 NumPy 的 `linalg.generic` 落地后由 `linalg-vectorization` 自动获得收益，无需为标量循环单独写优化器
- [ ] **MLIR CAPI 静态链接**：runtime 已静态链接，但 MLIR 仍是动态库；把 CAPI 静态归档交给 cinterop 后才能得到真正单文件 native 可执行文件
- [ ] **StringZilla SIMD dispatch 链接**：vendor 里的 AVX2/AVX-512 内核已内置，但静态库在当前 10MB `/tmp` 与链接器内存限制下会被打爆；当前先走稳定的 header-only serial/SWAR shim
- [ ] **StringZilla GPU 批量 API**：源码已 vendor 且许可证已打包，但 CUDA/HIP/Metal 内核面向 `strs.*` 批量 tape 操作；评估见 docs/stringzilla-gpu.md，尚未接入 Lume 内建
- [ ] **字符串长度追踪**：字面量直接用全局数组长度，普通 `str` 值靠 `lume_str_len`（依赖 NUL 结尾）；计划给 `str` 类型携带显式长度元数据
- [ ] **Unicode 字符操作（剩余）**：`str.iequal`（uncased order）、`str.grapheme_count` / `str.word_count` / `str.sentence_count`（UAX #29 分段计数）已接入（见已完成区）；`norm` 与真正的一对多 case folding（`ß↔SS`）仍未暴露。后者需 StringZilla fold 内核产出新字节串（长度可变），与当前「长度不变」的 uncased order 是不同 ABI
- [ ] **StringZilla 批量字符串 API**：`strings_to_tape` / `sort` / `intersect` / `levenshtein` 引擎尚未做成 Lume 侧集合操作
- [ ] **StringZilla SIMD dispatch 后重跑基准**：启用 AVX2/AVX-512 后 `find` 预期追平 glibc；另补 Panama FFI 调用开销测量，分离算法吞吐与 FFI 边界成本

---

## ⬜ 未完成（规划中）

- [ ] GPU 阶段 3/4：Array/Ptr 参数 buffer 迁移（ABI 版本升 2）；CUDA 自动 PTX codegen 之外补 oneAPI Level-Zero、Vulkan compute shader 的 SPIR-V 路径
- [ ] **类 NumPy 数组（分四阶段，收益最大的一块）**：核心是 `ptr + shape + strides` 视图语义 + 编译期广播检查 + `linalg.generic` 发射 + MLIR 现成 pass，**不自己写数组循环优化器**
  - [x] 阶段一 视图与逐元素：`Array<T>` 类型、`Array[...]` 字面量、`SemanticAnalyzer` 编译期广播拒绝、逐元素 `+ - * /` 发射 `linalg.generic`；验收 `Array[1,2,3] + 10` 广播=12、等长数组/f64 乘法=34（注：未做独立的 `lume_array_view` 运行时结构，阶段一直接用 `memref<NxT>`）
  - [ ] 阶段四 GPU / StringZilla 预留：`@gpu.kernel` 数组参数映射 `gpu.launch` buffer；`Strs` 作为特殊 `Array<str>` 的接入评估（与 `docs/stringzilla-gpu.md` 对齐，不与通用 `Array` 混用）
- [ ] 真正的方法与 trait / 接口系统（当前方法通过自由函数 + 第一参数实现）
- [ ] 独立 LumeGC（当前内存由 Kotlin/MLIR JIT 与 Zig 运行时按 C ABI 管理）
- [ ] 语言服务器 / IDE 插件 / 调试器集成
- [ ] 包管理器与模块系统
- [ ] 完整单文件发布（MLIR CAPI 也静态链接）与稳定发布流程
- [ ] 正式基准套件与文档站
- [ ] **新手入门教程（暂缓，等开发稳定后再写）**：`docs/getting-started.md`，**只教怎么用 Lume**（安装 → 第一个 `.lux` → 语法速览 → 编译/运行 → 常见错误），**不写路线图/规划**；风格要吸引新手但别堆表情符号，多用 Mermaid 思维导图与流程图、表格、小步示例。当前仍在开发期，先登记不写

### 优化路线图（收益 / 工作量排序）

> 分三类：编译期优化 Pass、运行时特化、数组/数值专属。前两类是「让代码本身跑更快」，暴力枚举剪枝等属于问题层面算法优化，不计入本表。

**一、编译期优化 Pass（实现成本中等、收益稳定）**
- [x] **循环展开 unroll**：`@unroll` 全展开 + 常量边界自动 `affine.for`（≤16），大循环退回 `scf.for`；见已完成区
- [x] **常量折叠 / 常量传播**：pipeline 接 `func.func(canonicalize)`，`examples/compiler_opt_showcase.lux` 的 `2+3*4` 折叠成 `arith.constant 14`
- [x] **死代码消除 DCE**：`canonicalize` 顺带把 `cf.br` 不可达分支折叠掉（在 verify.lux 上实测）
- [x] **公共子表达式消除 CSE**：pipeline 接 `func.func(cse)`，样例里循环体 `i*i` 两处合并成一条 `arith.muli`
- [x] **循环不变量外提 LICM**：pipeline 接 `loop-invariant-code-motion` + `affine-loop-invariant-code-motion`，样例里 `n*7` 提到 `affine.for` 外。第 16 组断言用 mlir-opt 单独跑四个 pass 验证结构（`emit mul=4 -> CSE mul=1`）
- [x] **范围分析 / 边界检查消除**：先补安全模式（`arr[i]` 默认发 `cf.assert(0<=i<len)`，降级成 `puts + abort`），再做编译期消除——整数字面量下标与静态长度比较、常量边界 for 的归纳变量范围 `[lo,hi) ⊆ [0,len)` 且 SSA 未被重绑，两类均省略检查。`--no-bounds-check` 可全局关闭。`examples/bounds_check_showcase.lux`=110（safe_const/safe_loop 零检查，unsafe_index 1 检查），固化进 `verify.sh` 第 20 组。嵌套循环用栈式保存/恢复范围

**二、运行时特化（热点代码，收益高、成本更高）**
- [~] **单态化 monomorphization —— 当前不适用**：Lume v0.1 是**静态类型**，`FnSig.params` 带 `TypeRef`、`emitCall` 静态绑定具名函数，没有泛型函数或 `def` 动态函数，也没有 `Any`/union/动态分发。函数天然已单态，没有可消除的动态类型分发。此项只有在引入泛型函数（`fn id<T>(x:T)->T`）或多态值后才成立，届时按实参 `Array<f64>` / `Array<i64>` 各生成一份特化版本
- [~] **类型特化缓存 —— 当前不适用**：同上，无动态函数/运行时类型判断可缓存。若未来引入 `def` 动态绑定或 Any 类型再加
- [ ] **追踪 JIT（Tracing JIT）**：只记录热点路径，把重复循环/数组运算翻译成机器码（Numba/PyPy/LuaJIT 路线）；最高上限、工作量巨大，非必做。注：当前已有 MLIR JIT（整模块编译执行），追踪 JIT 是更细粒度的热点特化，两者不冲突

**三、数组/数值专属（对 Lume 最值钱）**
- [x] **SIMD 向量化**：`vector.transfer_read/write` + `arith.addi/muli on vector<NxT>`，阶段三已落地
- [x] **相邻 linalg 融合**：`linalg-fuse-elementwise-ops` 已接入 pipeline
- [x] **原地运算 / 避免临时数组分配**：`array.iadd(a, b)` / `array.imul(a, b)` 发射 `linalg.generic` 时把左数组同时作 `ins[0]` 与 `outs[0]`，结果直接写回左 buffer，返回同一 SSA（memref 引用语义），不新分配。`examples/array_inplace_showcase.lux`=198，verify.sh 第 17 组断言（正则检查 ins/outs 同 SSA ≥2）
- [x] **内存布局优化**：所有数组 buffer（`Array[...]` 字面量 / 逐元素运算 out / 向量 vadd/vmul out）与全局数组常量统一 64 字节对齐——emitter 加 `alignedAlloca()` 发 `memref.alloca() {alignment = 64}`，全局常量发 `memref.global ... {alignment = 64}`；LLVM IR 实测 `alloca ... align 64` 与 `@x_data = private constant ... align 64`。连续布局由 `memref<NxT>` 保证。verify.sh 第 22 组断言
- [~] **自动分块 tiling —— 当前不适用**：Lume v0.1 只有一维 `Array<T>`，没有二维/矩阵类型与 `linalg.matmul`，无可分块的嵌套循环。等引入矩阵/多维数组后再做（届时用 `linalg.tiling` / `scf.for` 分块，与 64B 对齐配合）
- [x] **数组运算下沉 Zig 热路径 `array.dot(a, b)`**：runtime 导出 `lume_array_dot_i64`（Zig `@Vector(4,i64)` 乘加 + 尾部标量，`lume_array_dot_selftest` 覆盖 SIMD+尾部），emitter 把两个 memref 连续 buffer 经 `extract_aligned_pointer_as_index` → `llvm.inttoptr` 直接传给 runtime，不走 linalg 标量降级；`examples/array_dot_showcase.lux`=198，verify.sh 第 23 组断言（emit 2 calls / LLVM 2 calls / selftest=0）。与 SLEEF 批量数学共用同一条「数组 buffer 直接下沉 runtime」链路

**四、库层算法能力（不是通用提速，作为标准库）**
- [ ] memoization（记忆化）、动态规划自动推导、启发式搜索、自动微分

**落地优先级**：
1. 边界检查消除、常量折叠、循环不变量外提（高收益 / 工作量适中）
2. 数组内存优化、避免临时分配（贴合类 NumPy 数组）
3. 单态化 / 类型特化（中高收益 / 复杂度上升）
4. 循环展开、SIMD 向量化（高收益 / 平台相关；展开已做，SIMD 已做基础版，待接 SLEEF）
5. Tracing JIT（最高上限 / 工作量巨大）

---

## 快速验证

```bash
bash tools/verify.sh                                  # 期望 172 + 28 组断言
EXPECTED=80 bash tools/verify.sh examples/str_showcase.lux   # StringZilla 内建
EXPECTED=140 bash tools/verify.sh examples/unroll_showcase.lux # @unroll 全展开
EXPECTED=14 bash tools/verify.sh examples/auto_unroll_showcase.lux   # 自动 affine.for
EXPECTED=328350 bash tools/verify.sh examples/large_loop_showcase.lux # 大循环保护
EXPECTED=9 bash tools/verify.sh examples/struct_showcase.lux   # struct 字段访问
EXPECTED=2 bash tools/verify.sh examples/reprc_showcase.lux    # @repr(C) 宽度
EXPECTED=6 bash tools/verify.sh examples/struct_return_showcase.lux # struct 具名返回槽
EXPECTED=1712 bash tools/verify.sh examples/str_case_showcase.lux # ASCII 大小写内建
EXPECTED=6 bash tools/verify.sh examples/pattern_match_showcase.lux # struct 模式解构
EXPECTED=12 bash tools/verify.sh examples/array_showcase.lux        # 数组广播 + linalg.generic
EXPECTED=34 bash tools/verify.sh examples/array_ops_showcase.lux    # 数组+数组 / f64 乘法
EXPECTED=15 bash tools/verify.sh examples/array_reduce_showcase.lux # 数组归约 sum/mean
EXPECTED=150 bash tools/verify.sh examples/array_slice_showcase.lux # 零拷贝切片 subview
EXPECTED=100 bash tools/verify.sh examples/array_vector_showcase.lux # 向量化 vadd/vmul
EXPECTED=100 bash tools/verify.sh examples/array_for_showcase.lux    # for x in Array<T>
EXPECTED=4 bash tools/verify.sh examples/str_prefix_showcase.lux     # str.starts_with/ends_with
bash tools/test-boundaries.sh                         # 四类边界，6/6
bash tools/verify-sleef.sh                            # SLEEF batch8 后端诊断 + 5 算子数值验证
EXPECTED=5 bash tools/verify.sh examples/array_math_showcase.lux # array.sin/cos/exp/log/sqrt 语言层内建
EXPECTED=216 bash tools/verify.sh examples/compiler_opt_showcase.lux # 常量折叠/CSE/LICM
EXPECTED=198 bash tools/verify.sh examples/array_inplace_showcase.lux # 数组原地运算
EXPECTED=110 bash tools/verify.sh examples/bounds_check_showcase.lux # 边界检查 + 编译期消除
EXPECTED=63 bash tools/verify.sh examples/global_array_showcase.lux   # 全局数组常量静态存储
EXPECTED=198 bash tools/verify.sh examples/array_dot_showcase.lux     # Zig SIMD 数组点积热路径
bash tools/verify-log.sh                                             # zerolog TLV/过滤/采样/回调兼容
bash tools/verify-bounds-runtime.sh                   # 越界 abort 运行时验收（子进程隔离），2/2
bash tools/verify-gpu-dispatch.sh                     # GPU 阶段 1：PTX 注册/诊断/回落，4/4
bash tools/verify-gpu-codegen.sh                      # GPU 阶段 2：独立 gpu.module -> 离线 PTX -> CPU 回落，3/3
EXPECTED=4 bash tools/verify.sh examples/str_unicode_showcase.lux # Unicode str.iequal（Ä/ä 一对一 fold）
EXPECTED=17 bash tools/verify.sh examples/str_unicode_segments_showcase.lux # UAX #29 分段计数
EXPECTED=6 bash tools/verify.sh examples/str_unicode_sentences_showcase.lux # UAX #29 句子分段计数
bash tools/bench-stringzilla.sh                       # StringZilla 吞吐基准
java --enable-native-access=ALL-UNNAMED -Xmx512m -cp \
  "$HOME/WorkBuddy/tmp/LumeLang/lumec.jar" \
  lume.frontend.LumeCliKt examples/verify.lux --runtime-info --json
bash tools/build-native-libs.sh
gradle --no-daemon jvmJar linkReleaseExecutableLinuxX64
```
