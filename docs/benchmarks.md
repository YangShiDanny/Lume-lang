# 性能基准

运行：

```bash
bash tools/bench-stringzilla.sh
```

脚本编译一个纯 C 基准程序，直接对比 StringZilla shim 与 libc 的原始吞吐（不经 FFI），排除调用层干扰。默认 haystack 1 MiB、needle 8 B、repeat 2000 次。

## 当前结果（本机 x86-64，gcc -O3）

| 操作 | StringZilla | 对照 | 比值 |
|---|---|---|---|
| `find`（8 B needle） | 5.04 GB/s | glibc `memmem` 10.15 GB/s | **0.50x（更慢）** |
| UTF-8 码点计数 | 3.96 GB/s | 朴素逐字节扫描 3.62 GB/s | 1.10x |

## 如何解读

- **`find` 比 glibc 慢是符合现状的**，不是基准错误。当前 `lume_stringzilla_shim.c` 只启用了 `STRINGZILLA_TARGET_SERIAL`（serial/SWAR），AVX2/AVX-512 内核虽然已 vendor 但未链接；glibc 的 `memmem` 在这台机器上走了 SIMD，所以快约一倍。这正对应 `todo.md` 里「StringZilla SIMD dispatch 链接」WIP。
- **`utf8_count` 略快于朴素扫描**（1.1x），说明 StringZilla 的 SWAR 路径对逐字节分类仍有微弱优势。
- 绝对数值随 CPU 频率、编译器和目标架构波动，**只看同机相对比值**，不要跨机器比较。

## 后续

1. 启用 StringZilla 的 AVX2/AVX-512 内核后重跑，预期 `find` 应追平或超过 glibc。
2. 补一组经 Panama FFI 的调用开销测量，分离「算法吞吐」与「FFI 边界成本」。
3. 加入批量 `strs.*` 场景，评估 GPU 批量内核的收益。
