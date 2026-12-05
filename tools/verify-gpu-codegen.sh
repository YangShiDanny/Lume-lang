#!/usr/bin/env bash
# GPU 阶段 2 端到端验收：@gpu.kernel -> 独立 gpu.module -> 离线 PTX -> CPU 回落数值。
# 不需要真 GPU；PTX 由驱动 JIT 消费，CI 只验证 codegen 产物与回落路径。
set -euo pipefail

cd "$(dirname "$0")/.."
BASE="${LUME_BASE:-$HOME/WorkBuddy/tmp/LumeLang}"
JAR="${LUME_JAR:-$BASE/lumec.jar}"
OUT="$BASE/e2e/gpu_codegen"
mkdir -p "$OUT"

MLIR_LIBDIR="$BASE/mlir-root/usr/lib/llvm-23/lib"
DEPS="$BASE/mlir-deps"
# mlir-deps 必须在 LIBDIR 之前：LIBDIR 里有自环 libedit.so.2 符号链接会让 dlopen 失败。
PREFIX=""
if [ -d "$MLIR_LIBDIR" ]; then PREFIX="$MLIR_LIBDIR"; fi
if [ -d "$DEPS" ]; then PREFIX="$DEPS${PREFIX:+:$PREFIX}"; fi
export LD_LIBRARY_PATH="$PREFIX${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"

RUN=(java --enable-native-access=ALL-UNNAMED -Xmx512m -cp "$JAR" lume.frontend.LumeCliKt)

echo "=> 1. 导出独立 gpu.module"
"${RUN[@]}" examples/gpu_kernel_showcase.lux --dump-gpu-module "$OUT/kernel_gpu.mlir"
grep -q 'gpu.module @lume_gpu_kernels' "$OUT/kernel_gpu.mlir"
grep -q 'gpu.func @lume_kernel' "$OUT/kernel_gpu.mlir"
grep -q 'kernel {' "$OUT/kernel_gpu.mlir"
grep -q 'gpu.return' "$OUT/kernel_gpu.mlir"
echo "   gpu.module 结构 OK"

echo "=> 2. 离线 PTX codegen（mlir-opt -> mlir-translate -> llc）"
"${RUN[@]}" examples/gpu_kernel_showcase.lux --dump-ptx "$OUT" > "$OUT/ptx_stdout.txt"
grep -q '\.version' "$OUT/kernel.ptx"
grep -q '\.target sm_' "$OUT/kernel.ptx"
grep -q '\.entry' "$OUT/kernel.ptx"
echo "   PTX 含 .version/.target sm_/.entry"

echo "=> 3. 主链路不回归：CPU 回落返回 42"
VALUE=$("${RUN[@]}" examples/gpu_kernel_showcase.lux --main answer 2>/dev/null)
[ "$VALUE" = "42" ] || { echo "期望 42，实得 $VALUE"; exit 1; }
echo "   CPU 回落 = $VALUE"

echo "全部 GPU codegen 断言通过"
