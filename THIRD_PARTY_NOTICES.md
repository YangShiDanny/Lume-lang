# 第三方许可声明

Lume 本体使用 [MIT License](LICENSE)。下面这些依赖会被 vendored、静态链接或随发布产物分发，必须保留其原始许可声明。

| 组件 | 版本/来源 | 许可证 | 在 Lume 中的使用方式 | 许可文本 |
|---|---|---|---|---|
| StringZilla | v6（`core/native/vendor/stringzilla/`） | Apache License 2.0 | vendored C 99 头文件/内核，经 `lume_stringzilla_shim.c` 以 header-only serial/SWAR 方式编译进 `liblume_rt.a/.so` | [`licenses/STRINGZILLA-Apache-2.0.txt`](licenses/STRINGZILLA-Apache-2.0.txt)，vendored 目录内也有 `LICENSE` |
| SLEEF | 4.0.0（`core/native/vendor/sleef/`） | Boost Software License 1.0 | vendored `sleef.h` + `libsleef.so.4.0.0`，经 `lume_sleef_shim.c` 动态加载；提供 AVX-512/AVX2 的 8×f64 批量数学 | [`licenses/SLEEF-BSL-1.0.txt`](licenses/SLEEF-BSL-1.0.txt) |
| tlfloat | 1.15.0（`core/native/vendor/sleef/lib/`） | Boost Software License 1.0 | SLEEF 的 DT_NEEDED 依赖，随 SLEEF 一同 vendor 并随运行时分发 | [`licenses/SLEEF-BSL-1.0.txt`](licenses/SLEEF-BSL-1.0.txt)（同一许可证） |
| Kotlin / Kotlin/Native runtime | 2.4.x | Apache License 2.0 | JVM jar 与 native 可执行文件链接 Kotlin stdlib/runtime | https://github.com/JetBrains/kotlin/blob/master/LICENSE.txt |
| LLVM / MLIR | 23.1.5 | Apache License 2.0 WITH LLVM-exception | CI 下载官方预编译包，链接 MLIR C API 与 ExecutionEngine | https://github.com/llvm/llvm-project/blob/main/LICENSE.TXT |
| Zig 标准库 | 0.17.1 | MIT | 编译 `core/native/lume_rt.zig` 时静态编入 | https://github.com/ziglang/zig/blob/master/LICENSE |
| libffi | 系统/CI 安装 | MIT | `lume_ffi_*` 的动态函数调用后端，静态发布时链接其 `.a` | https://github.com/libffi/libffi/blob/master/LICENSE |
| libm / libc | 目标系统（glibc / musl / macOS libSystem / Windows UCRT） | glibc: LGPL-2.1-or-later；musl: MIT；libSystem/UCRT: 系统组件 | 数学热路径（sin/cos/exp/log/sqrt/pow）直接调用系统 libm，运行时基础 API 依赖 libc；**动态链接，不随 Lume 发布包分发** | glibc: https://www.gnu.org/licenses/old-licenses/lgpl-2.1.html ；musl: https://musl.libc.org/ |

## 关于 StringZilla 的许可证

StringZilla **不是 MIT**，其 vendored `LICENSE` 是完整的 Apache License 2.0。Lume 的 MIT 许可证覆盖 Lume 自己的代码；`core/native/vendor/stringzilla/` 下的文件仍按 Apache-2.0 授权。重新分发源码或二进制时：

1. 保留 `core/native/vendor/stringzilla/LICENSE`；
2. 保留顶层 `licenses/STRINGZILLA-Apache-2.0.txt` 与本声明；
3. 若修改 StringZilla 文件，按 Apache-2.0 第 4 条标注修改。

Apache-2.0 含有 MIT 没有的专利授权条款，因此不能简单把 StringZilla 代码改标为 MIT；正确做法是随 Lume 一起附带上述声明。

## 关于 SLEEF / tlfloat 的许可证

SLEEF 4.0.0 头文件顶部写的是 **Boost Software License 1.0**（不是 BSD-3-Clause；早期文档曾误记，已更正）。其动态库依赖 `libtlfloat.so.1`，后者同样为 BSL-1.0。

这两项以动态库形式放在 `core/native/vendor/sleef/lib/`，构建时复制到运行时同目录，由 `lume_sleef_shim.c` 通过 `dlopen` 加载；**不用时不会调用设备指令，缺库时自动标量回落到系统 libm**。重新分发时：

1. 保留 `licenses/SLEEF-BSL-1.0.txt` 与本声明；
2. 保留 `core/native/vendor/sleef/` 下的头文件与动态库；
3. 若修改 SLEEF 文件，按 BSL-1.0 条款在修改处标注。

BSL-1.0 允许二进制形式再分发，只要求在文档中保留版权声明与许可文本。

## Windows/macOS/Linux 发布包

CI 产出的压缩包会同时包含：

- `LICENSE`（Lume, MIT）
- `THIRD_PARTY_NOTICES.md`
- `licenses/`（第三方完整许可证）

## 关于 libm / libc

Lume 不打包也不静态链接 `libm` / `libc`：这两个库由目标操作系统提供，Lume 只是在运行时动态链接它们。
因此发布包中不含其二进制或许可文本，也不构成对 Lume 发行版的再分发义务。需要注意：

- 数学热路径（exact 档）直接调用系统 libm，不经 `ffi_call`，因此链接的是系统库而非 vendored 实现。
- 在 glibc 平台上 libc/libm 是 LGPL-2.1-or-later；动态链接不构成对 Lume 自身许可的传染，
  Lume 本体仍是 MIT。若未来改为静态链接 musl/libc，需要重新评估该行的许可义务。
- Windows 上对应组件是 UCRT，macOS 上是 libSystem，同样由系统提供。
