# Lume 原生运行时 ABI 契约（v1）

Lume 的 JVM 版与 Kotlin/Native 版都通过同一套 C ABI 调用 Zig 原生运行时
（`core/native/lume_rt.zig`）。本文定义这套 ABI 的**稳定承诺**、**扩展面**与**版本规则**。
规范头文件是 [`ffi/headers/lume_abi.h`](../ffi/headers/lume_abi.h)；
`native/cinterop/lume_rt.h` 是同一 ABI 的"扁平整数"投影，供 cinterop 生成绑定，
两者函数签名必须逐个对应。

## 1. 版本规则

- `LUME_RT_ABI_VERSION`（当前为 `1`）由 `lume_rt_abi_version()` 在运行时返回。
- JVM（`LumeRt.kt`）与 Kotlin/Native（`LumeRt.native.kt`）在 `start()` 时校验该值；
  不匹配立即抛异常，不尝试兼容。
- **递增规则**：任何改变函数签名、结构体布局、枚举数值、返回值语义或缓冲区生命周期的改动，
  必须递增版本号。仅新增函数、新增枚举值（追加在末尾）属于向后兼容扩展，不递增。
- ABI 版本与 Lume 语言版本、StringZilla 版本**独立**；`--runtime-info --json` 会分别输出它们。

## 2. 稳定入口面（stable surface）

以下入口属于 v1 稳定契约，跨版本保证兼容：

| 分类 | 入口 | 语义要点 |
|---|---|---|
| 生命周期 | `lume_rt_abi_version` / `lume_rt_init` / `lume_rt_shutdown` | `init` 必须在其他调用前执行；返回非 0 表示失败 |
| 错误 | `lume_rt_error` | 见 §5 缓冲区生命周期 |
| FFI | `lume_ffi_open/sym/bind/call/close` | bind 一次、call 多次；`argc` 上限 8 |
| 数学 | `lume_math_{sin,cos,tan,exp,log,sqrt,pow}_exact` 及 `_fast` / `_batch` | exact 走系统 libm；fast 走 LLVM 内建，约 1 ULP；batch 为显式 4 路 |
| 数学（SLEEF 扩展面） | `lume_math_{sin,cos,exp,log,sqrt}_batch8` / `lume_math_backend` / `lume_math_sleef_ready` / `lume_math_sleef_selftest` | 8×f64 批量，AVX-512 优先、AVX2 次之；动态加载 vendor 库，缺库或无 SIMD 时标量回落；旧 runtime 缺符号时宿主按 `none` 处理 |
| 数组热路径（扩展面） | `lume_array_dot_i64` / `lume_array_dot_selftest` | 4 路 i64 SIMD 点积；两输入 buffer 各至少 `n` 个元素，只读；旧 runtime 缺符号时前端不应生成该调用 |
| 字符串 | `lume_str_find/rfind/count/equal/iequal/compare/starts_with/ends_with/hash/bytesum/utf8_count/grapheme_count/word_count/sentence_count/lower_ascii/upper_ascii/to_lower/to_upper/len/caps/version` | 长度显式传入，不依赖 NUL；未找到返回 `-1`（i64）；`starts_with/ends_with` 空模式返回 1、超长返回 0；`iequal` 走 StringZilla `utf8_uncased order`，长度不变的一对一 Unicode fold（`Ä/ä`），不支持 `ß↔SS` 这种一对多折叠；`grapheme_count`/`word_count` 走 UAX #29 serial 内核，按字节长度临时分配 lengths 数组后只返回计数（word 的空白也算段；sentence 的句末空白并入前一段） |
| 日志 | `lume_log_set_callback` / `lume_log` / `lume_log_dropped_count` | 热路径只编码不格式化；回调在后台线程；环满丢事件并计数 |
| 日志（结构化扩展面） | `lume_log_set_callback_ex` / `lume_log_structured` / `lume_log_filtered_count` / `lume_log_set_level` / `lume_log_set_sampling` | 字段用二进制 TLV；级别过滤与采样在生产者侧完成，与环满丢弃分开计数；旧回调仍兼容 |
| GPU | `lume_gpu_backend_count/kind/name/active_backend/register_kernel/launch_i64` | CUDA → oneAPI → Vulkan 探测；无库回落到 CPU kernel |
| GPU 设备（扩展面，阶段 1） | `lume_gpu_register_kernel_ptx / ptx_kernel_count / api_ready / selftest` | 注册 PTX 后 CUDA ready 时才真发射；缺符号时宿主应回落到 CPU，不得视为致命错误 |

`lume_value` 是跨 FFI 的唯一值容器：`kind` 区分 `VOID/I64/F64/PTR`，`bits` 用 64 位承载
整数或浮点位模式。这样避免 C 联合体在不同 ABI 下的对齐差异。

## 3. 扩展面（extension surface）

以下属于**可增长**区域，宿主应容忍新增项：

- `lume_gpu_backend` 枚举可能追加新后端值（始终追加在末尾，不改变现有数值）。
- `lume_str_caps()` 能力掩码可能新增 bit；未知 bit 应忽略而非报错。
- `lume_log_level` 可能追加级别；回调端对未知 level 应回退到默认打印。
- 新增的 `lume_*` 函数不影响已有调用方；宿主可用 `dlsym` 探测后选择性使用。

`--runtime-info --json` 是宿主探测能力面的推荐入口，`gpu_search` 固定为
`["cuda","oneapi","vulkan"]` 顺序；阶段 1 新增 `gpu_cuda_api_ready`（bool）与
`gpu_ptx_kernels`（int，旧 runtime 为 -1）两个字段。

## 4. 线程与所有权规则

- `lume_rt_init` / `lume_rt_shutdown` 只能在主线程调用一次，非线程安全。
- `lume_log` 可从任意线程调用：SPSC 环保证生产者不阻塞，满时丢事件并递增
  `lume_log_dropped_count()`。
- 日志回调发生在**后台消费线程**，不是产生日志的线程；回调内不得调用 `lume_rt_shutdown`。
- `lume_ffi_*` 返回的句柄由调用方负责 `lume_ffi_close`（`bind` 句柄随 library 句柄释放）。
- `lume_str_to_lower` / `lume_str_to_upper` 返回指向运行时**静态轮换 buffer** 的指针
  （4 槽 × 4096 字节，非线程安全），在下一次转换调用或 4 次回绕后失效；调用方不得保存或释放。
- 所有 `const char*` 输入只在调用期间有效；运行时不会持有传入指针。
- GPU kernel 统一签名 `int64_t(int64_t,int64_t,int64_t,int64_t)`；f32/f64 按位模式传入。
- `lume_gpu_register_kernel_ptx(name, ptx)` 复制两份字符串；PTX 的 `.entry` 名固定为
  `lume_kernel`，参数 `(.param .u64 p_out, .param .u64 p_a0..p_a3)`，结果写入 `p_out`
  指向的 64 位 device 槽。见 `docs/gpu-codegen-plan.md` 阶段 1。
- `lume_gpu_selftest()` 无 CUDA / 函数表不全返回 `unsupported(3)`，PTX 链路跑通返回
  `ok(0)`；自检使用固定 PTX（10+20+30+40=100），不触碰用户 kernel 注册表。
- `lume_math_{sin,cos,exp,log,sqrt}_batch8(src, dst, n)` 签名
  `void(const double*, double*, size_t)`：`src` / `dst` 至少 `n` 个 double，
  按 8 元素分块，`n` 非 8 倍数时尾部逐标量处理；使用 SLEEF `u10`（sqrt 为 `u05`）档，
  与系统 libm 误差在 1e-12 内。
- `lume_math_backend()` 返回 `"sleef-avx512"` / `"sleef-avx2"` / `"none"`；
  `lume_math_sleef_selftest()` 返回 `0` 表示 5 个算子自检通过，`2` 表示库未加载，
  `3` 表示 CPU 无 AVX2/AVX-512。
- `lume_array_dot_i64(a, b, n)` 签名 `int64_t(const int64_t*, const int64_t*, size_t)`：
  4 路 `@Vector(4, i64)` 乘加，`n` 非 4 倍数时尾部逐标量处理；两个 buffer 都必须
  至少 `n` 个元素且只读。前端用静态 `memref<Nxi64>` 长度保证等长并在编译期拒绝不等长。
- `lume_array_dot_selftest()` 返回 `0` 表示 7 元素（4 路 SIMD + 3 尾部）点积等于 168。
- 结构化日志字段 TLV（小端）布局：`type:u8, key_len:u8, key:bytes, value`；
  `type` 取 `0=str`（`len:u16 + bytes`）、`1=i64`（8 字节）、`2=f64`（IEEE754 8 字节）、
  `3=bool`（1 字节）。`lume_log_structured(level, target, target_len, msg, msg_len, fields, fields_len)`
  只把这段字节 memcpy 进 SPSC 环；解析交给宿主回调线程。Kotlin 侧 `LogFields`
  （`src/commonMain/kotlin/lume/frontend/LogFields.kt`）负责编码与解析，JVM / Native 共用。
- `lume_log_set_callback_ex()` 注册带字段的回调，优先级高于旧 `lume_log_set_callback()`；
  注册旧回调会清除扩展回调。两者都未注册时，runtime 把字段格式化成 ` key=value`
  追加到消息后打印到 stderr。
- `lume_log_set_level(0..4)` 与 `lume_log_set_sampling(interval)` 在生产者侧生效：
  级别不足或采样未命中的事件不进环，`lume_log_filtered_count()` 单独统计；
  `lume_log_dropped_count()` 仍只统计环满丢弃。采样计数只在通过级别判断后递增。
- vendor 动态库放在运行时同目录（`libsleef.so.4` + `libtlfloat.so.1`），shim 用
  `dladdr` 自定位；也可用环境变量 `LUME_SLEEF_LIB` 显式指定 `.so` 路径。

## 5. `lume_rt_error()` 缓冲区生命周期（重点）

实现细节：`lume_rt.zig` 使用一个**静态全局 1024 字节 buffer**（`last_error`），
`lume_rt_error()` 写入结尾 NUL 后返回指向它的指针。

契约：

1. **非线程安全**：任何线程的任何失败调用都可能覆盖该 buffer。多线程诊断必须使用
   `lume_log` 而不是读 `lume_rt_error`。
2. **瞬时有效**：返回值只在"下一次设置错误的调用之前"有效。调用方必须**立即拷贝**
   到自己的内存，不得缓存该指针跨调用使用。
3. 无错误时返回字面量 `"ok"`，同样不应修改。
4. JDK 27 / Panama 读取时注意：这是裸 C 字符串，`MemorySegment` 的 `byteSize` 为 0，
   需 `reinterpret(64)` 后再 `getString(0)`；历史 bug 见 `verify.sh` 排错记录。
5. 缓冲区长度上限 1024 字节，超长错误被截断；不要依赖被截断内容的完整性。

## 6. 与 cinterop 扁平头的关系

`native/cinterop/lume_rt.h` 把 `lume_abi.h` 里的枚举参数改写为 `int32_t`、
`lume_value` 写成 `struct { int32_t kind; uint64_t bits; }`，目的是避免 cinterop
生成复杂的枚举包装类型。二进制布局与 `lume_abi.h` 完全一致（枚举底层为 int32），
因此两份头文件可互换用于同一个 `.so`/`.a`。修改任一处必须同步修改另一处，
并由 `LUME_RT_ABI_VERSION` 校验在启动时兜底。

## 7. 兼容性检查清单（发版前）

- [ ] `lume_rt_abi_version()` 与宿主常量一致
- [ ] `--runtime-info --json` 可解析，含 `rt_version` / `ffi` / `math` / `gpu_search`
- [ ] `LUME_GPU_DISABLE=all` 时 `gpu_active=none` 且 `!gpu` 函数仍返回正确值
- [ ] `log_dropped` 字段存在且为整数
- [ ] `bash tools/test-boundaries.sh` 全绿
