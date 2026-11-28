# 第三方许可声明

Lume 本体使用 [MIT License](LICENSE)。下面这些依赖会被 vendored、静态链接或随发布产物分发，必须保留其原始许可声明。

| 组件 | 版本/来源 | 许可证 | 在 Lume 中的使用方式 | 许可文本 |
|---|---|---|---|---|
| StringZilla | v6（`core/native/vendor/stringzilla/`） | Apache License 2.0 | vendored C 99 头文件/内核，经 `lume_stringzilla_shim.c` 以 header-only serial/SWAR 方式编译进 `liblume_rt.a/.so` | [`licenses/STRINGZILLA-Apache-2.0.txt`](licenses/STRINGZILLA-Apache-2.0.txt)，vendored 目录内也有 `LICENSE` |
| Kotlin / Kotlin/Native runtime | 2.4.x | Apache License 2.0 | JVM jar 与 native 可执行文件链接 Kotlin stdlib/runtime | https://github.com/JetBrains/kotlin/blob/master/LICENSE.txt |
| LLVM / MLIR | 23.1.5 | Apache License 2.0 WITH LLVM-exception | CI 下载官方预编译包，链接 MLIR C API 与 ExecutionEngine | https://github.com/llvm/llvm-project/blob/main/LICENSE.TXT |
| Zig 标准库 | 0.17.1 | MIT | 编译 `core/native/lume_rt.zig` 时静态编入 | https://github.com/ziglang/zig/blob/master/LICENSE |
| libffi | 系统/CI 安装 | MIT | `lume_ffi_*` 的动态函数调用后端，静态发布时链接其 `.a` | https://github.com/libffi/libffi/blob/master/LICENSE |

## 关于 StringZilla 的许可证

StringZilla **不是 MIT**，其 vendored `LICENSE` 是完整的 Apache License 2.0。Lume 的 MIT 许可证覆盖 Lume 自己的代码；`core/native/vendor/stringzilla/` 下的文件仍按 Apache-2.0 授权。重新分发源码或二进制时：

1. 保留 `core/native/vendor/stringzilla/LICENSE`；
2. 保留顶层 `licenses/STRINGZILLA-Apache-2.0.txt` 与本声明；
3. 若修改 StringZilla 文件，按 Apache-2.0 第 4 条标注修改。

Apache-2.0 含有 MIT 没有的专利授权条款，因此不能简单把 StringZilla 代码改标为 MIT；正确做法是随 Lume 一起附带上述声明。

## Windows/macOS/Linux 发布包

CI 产出的压缩包会同时包含：

- `LICENSE`（Lume, MIT）
- `THIRD_PARTY_NOTICES.md`
- `licenses/`（第三方完整许可证）

`libm` / `libc` 由目标系统提供，不随 Lume 发布包分发。
