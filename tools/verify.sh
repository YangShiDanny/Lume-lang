#!/usr/bin/env bash
# Lume 端到端验证：.lux -> Kotlin 前端 -> MLIR -> C API 验证/降级/LLVM IR -> JIT
# 后端完全由 Kotlin + Panama FFI 驱动，不依赖 Rust。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BASE="$HOME/WorkBuddy/tmp/LumeLang"
JAR="$BASE/lumec.jar"
SRC="${1:-$ROOT/examples/verify.lux}"
OUT="$BASE/e2e"
EXPECTED="${EXPECTED:-172}"

mkdir -p "$BASE" "$OUT"

echo "=> 0. 准备 Zig 原生运行时（FFI / 数学 / 日志 / GPU）"
if [ ! -s "$BASE/lume-native/liblume_rt.so" ]; then
    bash "$ROOT/tools/setup-mlir.sh" >/dev/null
fi

echo "=> 1. 编译 Kotlin（前端 + Panama FFI 后端）"
NEED_BUILD=0
if [ ! -s "$JAR" ]; then
    NEED_BUILD=1
elif [ -n "$(find "$ROOT/src/commonMain/kotlin" "$ROOT/src/jvmMain/kotlin" -name '*.kt' -newer "$JAR" -print -quit 2>/dev/null)" ]; then
    NEED_BUILD=1
fi
if [ "$NEED_BUILD" = 1 ]; then
    kotlinc "$ROOT"/src/commonMain/kotlin/lume/frontend/*.kt \
            "$ROOT"/src/jvmMain/kotlin/lume/frontend/*.kt \
            -include-runtime -d "$JAR"
fi

echo "=> 2. 运行完整生命周期"
ACTUAL=$(java --enable-native-access=ALL-UNNAMED -cp "$JAR" lume.frontend.LumeCliKt "$SRC" \
    --main "${ENTRY:-answer}" --out "$OUT/kotlin" -o "$OUT/verify.mlir" | tail -1)

echo "   期望=$EXPECTED 实际=$ACTUAL"
if [ "$ACTUAL" != "$EXPECTED" ]; then
    echo "验证失败" >&2
    exit 1
fi
echo "=> 验证通过"
echo "   产物: $OUT/verify.mlir"
echo "         $OUT/kotlin/verify.lowered.mlir"
echo "         $OUT/kotlin/verify.ll"
