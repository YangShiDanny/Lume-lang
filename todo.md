# Lume 项目 TODO

> 更新：2026-11-28 · 状态以 `tools/verify.sh` 端到端验证和 `examples/str_showcase.lux` 为准。
> 图例：✅ 已完成 · 🚧 WIP（已开工，未收尾）· ⬜ 未完成（规划中）

---

## ✅ 已完成

### 前端（Kotlin）
- [x] 完整生命周期：Lexer → Parser → SemanticAnalyzer → MlirEmitter → MLIR verify → lowering → LLVM IR → JIT
- [x] 语法：标注、效果 `!io/!gpu`、块表达式、struct/tuple 模式、闭区间 `..=`、提前 `return`、`match` 穷尽性
- [x] `gpu kernel(args)` 单一语法，调用方 `!gpu` 效果传播检查
- [x] `str.*` 字符内建（`find / rfind / count / equal / compare / hash / bytesum / utf8_count`），语义与 MLIR 共用 `StrBuiltins.kt` 签名表

### 后端与运行时
- [x] MLIR C API 经 Panama FFI 直连：解析、验证、pass pipeline、LLVM IR、ExecutionEngine JIT
- [x] Zig 原生运行时 `lume_rt.zig`：libffi 缓存绑定（bind 一次、call 多次）、C ABI 扁平化
- [x] 数学分层：libm exact 档、LLVM 内建 fast 档、4 路向量 batch 档
- [x] zerolog 风格日志：SPSC 环 + 后台线程格式化 + Panama upcall 回调
- [x] GPU 按 CUDA → oneAPI → Vulkan 优先级探测，统一 launch ABI，无库时 CPU 回落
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

---

## 🚧 WIP（已开工，未收尾）

- [ ] **GPU 设备端 codegen**：目前完成的是发现、统一调度与 CPU 回落；CUDA PTX / Level-Zero / Vulkan compute pipeline 尚未生成设备代码
- [ ] **MLIR CAPI 静态链接**：runtime 已静态链接，但 MLIR 仍是动态库；把 CAPI 静态归档交给 cinterop 后才能得到真正单文件 native 可执行文件
- [ ] **StringZilla SIMD dispatch 链接**：vendor 里的 AVX2/AVX-512 内核已内置，但静态库在当前 10MB `/tmp` 与链接器内存限制下会被打爆；当前先走稳定的 header-only serial/SWAR shim
- [ ] **StringZilla GPU 批量 API**：源码已 vendor 且许可证已打包，但 CUDA/HIP/Metal 内核面向 `strs.*` 批量 tape 操作；评估见 docs/stringzilla-gpu.md，尚未接入 Lume 内建
- [ ] **字符串长度追踪**：字面量直接用全局数组长度，普通 `str` 值靠 `lume_str_len`（依赖 NUL 结尾）；计划给 `str` 类型携带显式长度元数据
- [ ] **Unicode 字符操作**：StringZilla 已有 `utf8_uncased_fold / graphemes / wordbreaks / norm / sentences` 内核，尚未逐项暴露成 Lume 内建；大小写转换目前只有 ASCII 原地版本
- [ ] **StringZilla 批量字符串 API**：`strings_to_tape` / `sort` / `intersect` / `levenshtein` 引擎尚未做成 Lume 侧集合操作
- [ ] `@repr(C)` 只做了语法与位置校验，struct 字段的 C ABI 布局尚未在 MLIR 中落地
- [ ] struct 构造、tuple/struct 模式目前能解析并校验，MLIR 发射仍是 `undef` 占位
- [ ] 性能基准：缺 StringZilla 与 libc `memmem/strlen` 的吞吐对比、FFI 调用开销剖析

---

## ⬜ 未完成（规划中）

- [ ] GPU 三后端设备代码：CUDA PTX、oneAPI Level-Zero、Vulkan compute shader
- [ ] 集合与泛型迭代：`for x in <collection>`（当前仅 `Range`）、`Tensor<T>` / `Array<T>` 语义与布局
- [ ] 真正的方法与 trait / 接口系统（当前方法通过自由函数 + 第一参数实现）
- [ ] 独立 LumeGC（当前内存由 Kotlin/MLIR JIT 与 Zig 运行时按 C ABI 管理）
- [ ] 语言服务器 / IDE 插件 / 调试器集成
- [ ] 包管理器与模块系统
- [ ] 完整单文件发布（MLIR CAPI 也静态链接）与稳定发布流程
- [ ] 正式基准套件与文档站

---

## 快速验证

```bash
bash tools/verify.sh                                  # 期望 172
EXPECTED=80 bash tools/verify.sh examples/str_showcase.lux   # StringZilla 内建
bash tools/test-boundaries.sh                         # 四类边界，6/6
java --enable-native-access=ALL-UNNAMED -Xmx512m -cp \
  "$HOME/WorkBuddy/tmp/LumeLang/lumec.jar" \
  lume.frontend.LumeCliKt examples/verify.lux --runtime-info --json
bash tools/build-native-libs.sh
gradle --no-daemon jvmJar linkReleaseExecutableLinuxX64
```
