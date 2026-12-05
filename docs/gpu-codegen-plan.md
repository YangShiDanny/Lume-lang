# GPU 设备端执行：现状、症结与落地方案

> 2026-12-05 · 状态：**阶段 1 / 2 已完成**（阶段 1 真 dispatch 骨架；阶段 2 `@gpu.kernel` 离线 PTX codegen），阶段 3–4 规划中
> 本文回答一个问题：`!gpu` / `gpu kernel(args)` 什么时候能真的在 GPU 上跑。

---

## 1. 现状三层拆解

| 层 | 实现状态 | 证据 |
| --- | --- | --- |
| 语法层 | ✅ 完成 | `@gpu.kernel`、`!gpu` 效果传播、`gpu f(args)` 唯一语法，见 `docs/syntax.md` §10.1 |
| 发现层 | ✅ 真实现 | `lume_rt.zig:probeBackend()` 用 `std.DynLib.open` 打开 `libcuda.so.1` / `libze_loader.so.1` / `libvulkan.so.1`，并实调 `cuInit(0)` / `zeInit(0)` / `vkEnumerateInstanceVersion` |
| 调度层 | ✅ 阶段 1 已实现 | `lume_gpu_launch_i64()` 按 PTX 注册表 + CUDA 函数表真分发；无 PTX / launch 失败 / 非 CUDA 后端一律 CPU 回落 |
| 设备执行 | 🚧 阶段 1 打通 | 固定 PTX 模板走 `cuModuleLoadData`（驱动 JIT，无需 ptxas）→ `cuModuleGetFunction` → `cuMemAlloc` → `cuLaunchKernel` → `cuMemcpyDtoH`；由 `lume_gpu_selftest()` 自检 |
| 设备 codegen | ✅ 阶段 2 打通 | `@gpu.kernel` → 独立 `gpu.module` → MLIR 工具链 → PTX 文本；`--dump-gpu-module` / `--dump-ptx` 可离线验收，不需要 GPU |

**阶段 2 后的准确语义**：`!gpu` 在注册了 PTX 且 CUDA 函数表完整时**真正在 GPU 上执行**；前端已能自动产出 PTX，但阶段 2 设备 kernel 签名（9 参数 memref 描述符）与阶段 1 launch ABI（5 参数）不一致，故 v0.1 默认仍走 CPU 回落，PTX 自动注册推到阶段 3（ABI v2）。Vulkan/oneAPI 属阶段 4。

---

## 2. 实测可行的技术底座（2026-12-05 从本地 MLIR 23.1 确认）

不是查文档，是直接从 `libMLIR.so.23.1` / `libLLVM.so.23.1` 的符号表确认：

```
# MLIR 23 已注册 GPU 相关 pass
convert-gpu-to-nvvm
convert-gpu-to-spirv
convert-vector-to-spirv
convert-nvvm-to-llvm
gpu-lower-to-nvvm-pipeline
gpu-module-to-binary
gpu-to-llvm

# LLVM 23 含 NVPTX target 与机器码发射入口
LLVMInitializeNVPTXTarget / TargetInfo / TargetMC / AsmPrinter
LLVMCreateTargetMachine
LLVMTargetMachineEmitToMemoryBuffer

# 项目已在用 MLIR -> LLVM IR 字符串翻译
mlirTranslateModuleToLLVMIRToString   (MlirC.kt:132 / MlirC.native.kt:114)
```

**关键洞察**：CUDA Driver 的 `cuModuleLoadData` 直接接受 **PTX 文本**，由驱动内置 JIT 编译。因此**不需要 ptxas / CUDA Toolkit** 就能跑设备代码。这解掉了 CI 无 CUDA 环境的最大障碍，也意味着：

- ❌ 不走 `gpu-module-to-binary`（它依赖 ptxas，CI 上没有）
- ✅ 走 `gpu-lower-to-nvvm-pipeline` → `convert-nvvm-to-llvm` → LLVM IR → **LLVM NVPTX target emit PTX 文本** → `cuModuleLoadData`

---

## 3. 为什么不能用 MLIR pass 一把梭

上一轮类 NumPy 阶段三踩过同样的坑，值得记录避免重复：

- MLIR 23 的 CAPI **没有注册** `linalg-vectorize` / `linalg-vectorization`（`strings libMLIR.so` 确认只有 `linalg-fuse-elementwise-ops`）。
- `transform-interpreter` 加 `transform.named_sequence` 能执行，但 sequence 残留在 module 里，LLVM 翻译报缺 `LLVMTranslationDialectInterface` 并触发 JVM SIGSEGV。

所以 GPU codegen 也采取同样策略：**pass 只负责方言降级（可验证），最终设备指令由我们自己的 emitter / shim 生成（可控）**。

---

## 4. 推荐路线：四阶段，每阶段可独立验收

### 阶段 1：真 dispatch 骨架 ✅ 已完成（2026-12-05）

目标：让 backend 真的参与决策，而不是只打日志。已落地内容：

1. `BackendInfo.cuda_api` 解析 CUDA Driver 最小函数表：`cuModuleLoadData` / `cuModuleGetFunction` / `cuModuleUnload` / `cuMemAlloc` / `cuMemFree` / `cuMemcpyDtoH` / `cuLaunchKernel`。任一符号缺失时 `ready()==false`，该后端不参与设备分发。
2. 新增 PTX 注册表 `lume_gpu_register_kernel_ptx(name, ptx)`（字符串复制，调用方可释放），`lume_gpu_ptx_kernel_count()` 诊断条目数。
3. `lume_gpu_launch_i64` 真分发：CUDA ready 且 kernel 注册过 PTX → `launchCuda()`；否则（含 Vulkan/oneAPI、未注册 PTX、launch 任一步失败）CPU 回落，`emitEvent(.warn, ...)` + `setError`。`grid` 真正传给 `cuLaunchKernel` 的 gridDim。
4. 固定 PTX 模板 `SELFTEST_PTX`（a0+a1+a2+a3）由 `lume_gpu_selftest()` 自检；PTX 不依赖 ptxas，交给驱动的 JIT。
5. Kotlin 两侧接线：JVM 用 Panama `downOptional()`（旧 runtime 缺符号也不影响启动），Native 用 cinterop 头文件声明；`--runtime-info` 增加 `gpu_cuda_api_ready` / `gpu_ptx_kernels`。

**PTX kernel ABI（阶段 1 固定）**：`.entry` 名必须是 `lume_kernel`，参数为
`(.param .u64 p_out, .param .u64 p_a0, .param .u64 p_a1, .param .u64 p_a2, .param .u64 p_a3)`，
kernel 把 64 位结果写入 `p_out` 指向的 device 槽。阶段 3 会扩展成 buffer 描述符。

验收：`bash tools/verify-gpu-dispatch.sh` 4/4 通过（PTX 注册/覆盖/计数、CUDA 函数表诊断、selftest=3 无 CUDA、CPU 回落 42）；`bash tools/verify.sh` 15 组断言全绿无回归。有 CUDA 的机器上 `lume_gpu_selftest()` 应返回 0（PTX 链路真实跑通）。**CI 只验证回落与诊断路径**。

### 阶段 2：离线 PTX codegen ✅ 已完成（2026-12-05）

目标：从 `@gpu.kernel` 的函数体自动产出 PTX，而不是固定模板。**已落地，且与原方案的差异见下**。

1. ✅ Emitter 对 `@gpu.kernel` 额外发一个**独立** `gpu.module @lume_gpu_kernels { gpu.func @lume_kernel(%out: memref<1xi64>, %p0..%p3: i64) kernel { ... } }`。当前只支持 i64 参数/返回、最多 4 个标量（与阶段 1 ABI 对齐）；`gpu.thread_id` 与 `Ptr/Array` buffer 属阶段 3。
2. ✅ 降级链路用本地 MLIR 23 工具链（不引入 C++ shim）：`mlir-opt --convert-gpu-to-nvvm` → `mlir-opt --convert-nvvm-to-llvm --convert-arith-to-llvm --reconcile-unrealized-casts` → **拆掉 `gpu.module` 包裹**（否则 `mlir-translate` 跳过嵌套函数只产空 IR）→ `mlir-translate --mlir-to-llvmir` → `llc -mtriple=nvptx64-nvidia-cuda -filetype=asm` → PTX 文本。
3. ✅ 实现在 `src/jvmMain/kotlin/lume/frontend/GpuPtx.kt`；CLI 新增 `--dump-gpu-module <file>`（导出独立 MLIR，JVM/native 都有）与 `--dump-ptx <dir>`（JVM，调上述工具链）。工具路径 `LUME_MLIR_BIN` 可覆盖，默认 `~/WorkBuddy/tmp/LumeLang/LLVM-23.1.5-Linux-X64/bin`。
4. ⏸ 原计划「把 PTX 通过 `lume_emit_ptx` C++ shim 嵌进模块并自动注册到 runtime」**未做**：本地 CAPI 库由 apt 包提供、无源码侧 shim 可挂；且阶段 2 设备 kernel 签名是 9 个参数（memref 描述符展开），与阶段 1 runtime 的 5 参数 launch ABI 不一致，强行注册会错位。PTX 自动注册与 launch 参数打包统一放到阶段 3（ABI v2）。
5. ⏸ `gpu.thread_id` 表达索引同样推到阶段 3，当前 kernel 用 4 个标量参数直接算。

验收：`tools/verify-gpu-codegen.sh` 3/3——导出独立 gpu.module 含结构标记、离线 PTX 含 `.version/.target sm_/.entry`、主链路 CPU 回落返回 42。样例 `examples/gpu_kernel_showcase.lux`。**无 GPU 即可验证 codegen 正确性**；真设备执行仍需阶段 3 对齐 ABI 后有 GPU 的机器验证。

### 阶段 3：参数与内存（`Ptr<T>` / `Array<T>`）

当前 ABI 只有 4 个 i64 标量，saxpy 的 `Ptr<f32>` 根本传不进去。这是 `docs/syntax.md` §10.1「最多 4 个标量」限制的根因。

1. 扩展 ABI：`lume_gpu_launch(name, grid, KernelArg *args, int argc)`，`KernelArg` 用 tagged union（i64 / f64 bits / buffer{ptr, len, elem_size, flags}）。
2. Emitter 把 `Array<T>` 实参降级成 buffer 描述符；runtime 在 CUDA 分支做 `cuMemAlloc` + `cuMemcpyHtoD`，kernel 返回后 `cuMemcpyDtoH`。
3. `Array<T>` 的 MLIR 表示已经是 `memref<NxT>`，阶段四的 buffer 映射可以直接复用 `memref` 的 base/offset/stride。

验收：`examples/saxpy_showcase.lux`（指针参数）能在 GPU 上跑出正确结果；CPU 回落路径结果一致。

### 阶段 4：oneAPI / Vulkan

两者都吃 **SPIR-V**，可以共用一套 codegen：

1. Pipeline 加 `convert-gpu-to-spirv` + `convert-vector-to-spirv`。
2. oneAPI：`zeModuleCreate`（SPRIV）→ `zeKernelCreate` → `zeKernelLaunch`。
3. Vulkan：`vkCreateShaderModule` → descriptor set → `vkCmdDispatch`。
4. 优先级 CUDA → oneAPI → Vulkan 保持不变，某后端失败时降级到下一个而不是直接 CPU。

验收：三后端各自的最小 kernel 样例；CI 仍只验证回落。

---

## 5. 明确不做 / 已排除

| 方案 | 排除原因 |
| --- | --- |
| `gpu-module-to-binary` | 依赖 ptxas（CUDA Toolkit），CI 无此环境；且 PTX 文本已足够，`cuModuleLoadData` 自己 JIT |
| `transform-interpreter` 自动向量化 | sequence 残留导致 LLVM 翻译崩溃（见 §3），已用 emitter 直发 vector op 替代 |
| 把 LLVM 静态链进 runtime | 破坏「runtime 轻量 / 可静态链接」的设计；LLVM IR→PTX 放编译器侧（Kotlin + shim）完成 |
| 手写每个 kernel 的 PTX | 不可扩展；只作为阶段 1 打通链路的临时手段 |

---

## 6. 前置条件与现实约束

- **需要一台有 NVIDIA GPU 的机器**才能验证阶段 1/3 的真执行路径。这台沙箱没有 GPU，只能验证探测、回落、以及阶段 2 的离线 PTX 生成。
- **CI 不装 CUDA / Vulkan SDK**：构建与 CPU 回落测试不依赖这些库；`LUME_GPU_DISABLE=all` 已在边界测试中覆盖。
- **`docs/runtime-abi.md` 需要扩 ABI 版本**：阶段 3 改 `lume_gpu_launch_i64` 签名后，`LUME_RT_ABI_VERSION` 从 1 升到 2，JVM/native 启动校验同步。
- **工作量估计**：阶段 1 ≈ 1 轮；阶段 2 ≈ 2–3 轮（最大）；阶段 3 ≈ 2 轮；阶段 4 ≈ 2 轮。建议按序推进，每阶段独立验收后再进下一阶段。

---

## 7. 一句话回答

> GPU 不是「再加个 pass」就能解决的。最务实的第一步是**让 backend 真参与 dispatch + 用固定 PTX 打通链路**（不需要 CUDA Toolkit），
> 第二步用 MLIR GPU dialect 离线生成 PTX（不需要真 GPU 就能验证）——前两步已完成；
> 第三步解决 `Ptr/Array` 参数搬运并把 PTX 自动注册到 runtime（ABI v2），第四步扩到 oneAPI/Vulkan 的 SPIR-V。
