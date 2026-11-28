# StringZilla GPU 加速：当前边界与接入路径

StringZilla v6 的 vendored 源码确实带 GPU 后端，但它和 Lume 当前暴露的 `str.find/rfind/count/equal/compare/hash/bytesum/utf8_count` 不是同一层：

- `core/native/vendor/stringzilla/src/capabilities/cuda.cu`
- `core/native/vendor/stringzilla/src/capabilities/rocm.hip`
- `core/native/vendor/stringzilla/src/capabilities/metal.c`

这些文件提供的是 CUDA / HIP(ROCm) / Metal 的**设备内存与 stream 管理**（`sz_stream_init_*`、`sz_allocator_init_*`、`sz_device_count_*`）。真正的 GPU 算法内核在 `include/stringzilla/<family>/*` 的 `.cuh` 里，覆盖的是**批量集合操作**：

- `strings/*`：字符串 tape 的批量处理
- `levenshtein/*`：批量编辑距离
- `regex/*`：批量正则匹配
- `substrings/*`、`subdocuments/*`、`overlap/*`
- `utf8_norm/*`、`utf8_uncased_fold/*`
- `hash/simt.cuh`：批量 SHA-256

也就是说，GPU 加速的入口是 `sz_strings_view_t` / tape / stream 这一套批量 API，不是单条 `str.find`。

## 当前 Lume 的选择

当前 `lume_stringzilla_shim.c` 使用 `STRINGZILLA_HEADER_ONLY=1`，只启用 serial/SWAR，原因是：

1. 当前 `str.*` 是单字符串标量内建，GPU 启动开销远大于收益；
2. StringZilla 的 GPU 后端是 CUDA / HIP / Metal，而 Lume 当前 GPU 发现优先级是 CUDA → oneAPI → Vulkan；oneAPI 没有对应的 StringZilla GPU 内核；
3. 完整启用 GPU 后端需要 nvcc / HIP-Clang / Metal 工具链，并编译 `.cu/.hip` 单元，不适合作为默认本地构建路径。

## 后续接入路径

批量字符串 API 进入 Lume 后，可以这样接：

```text
Lume: strs.find_all(strings, needle)
  -> Zig: lume_strs_find_all(tape, needle, stream)
  -> StringZilla: strings/simt.cuh (CUDA/HIP/Metal)
  -> Lume GPU stream: 复用 lume_gpu_* 的 backend 选择
```

需要注意：

- CUDA / HIP / Metal 用各自原生 stream；oneAPI 仍走 Level Zero + SPIR-V，`gpu.binary` 抽象可复用但没有 StringZilla 现成内核；
- 设备端 codegen 与 StringZilla 批量 API 是两条独立工作，不能混为一谈；
- 当前 `--runtime-info` 不报告 StringZilla GPU 后端，因为 shim 没有编译这些能力。

结论：**源码已经在仓库里，协议也已打包，但还没有接到 Lume 的 `str.*` 内建上**。下一步应先定义 `strs.*` 批量内建，而不是把现有单条 `str.find` 硬塞进 GPU。
