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
# JVM 在默认大堆（本机 15GB 内存）下会预留巨量连续地址空间；apt 版 libMLIR.so.23.1
# 体积约 117MB，其 PT_LOAD 段在地址空间被 JVM 预留后无法映射，dlopen 报
# "Cannot open library: liblume-mlir-capi.so" / "无法从共享目标中映射段"。
# 显式限制堆大小（-Xmx512m，前端 + JIT 远用不到更多）即可让出地址空间；已实测
# -XX:-UseCompressedOops 单独使用无效，-Xmx512m 单独使用即通过。CI 干净环境无此问题。
JAVA_OPTS=(--enable-native-access=ALL-UNNAMED -Xmx512m)
ACTUAL=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt "$SRC" \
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

# ---------------------------------------------------------------- 边界断言
echo "=> 3. 边界断言"
INFO=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt "$SRC" \
    --runtime-info --json 2>/dev/null | grep '^{' | tail -1)
if [ -z "$INFO" ]; then
    echo "   [FAIL] --runtime-info --json 无输出" >&2
    exit 1
fi

# (a) ABI 版本校验：宿主与运行时在 start() 已强校验，这里断言输出值等于规范版本 1。
ABI=$(echo "$INFO" | grep -o '"abi_version":[0-9]*' | cut -d: -f2)
if [ "$ABI" = "1" ]; then
    echo "   [PASS] ABI 版本校验通过 (abi_version=$ABI)"
else
    echo "   [FAIL] ABI 版本异常: '$ABI'" >&2
    exit 1
fi

# (b) SPSC 环满计数：字段必须存在且为非负整数；环满时丢事件计数递增，生产者不阻塞。
DROPPED=$(echo "$INFO" | grep -o '"log_dropped":[0-9]*' | cut -d: -f2)
if [[ "$DROPPED" =~ ^[0-9]+$ ]]; then
    echo "   [PASS] SPSC 环满计数字段有效 (log_dropped=$DROPPED)"
else
    echo "   [FAIL] log_dropped 字段缺失或非整数: '$DROPPED'" >&2
    exit 1
fi

# (c) 无 GPU 回落：强制禁用全部后端后，!gpu 样例仍须在 CPU 上返回正确值。
if [ -f "$ROOT/examples/runtime_showcase.lux" ]; then
    GPU_OFF=$(LUME_GPU_DISABLE=all java "${JAVA_OPTS[@]}" -cp "$JAR" \
        lume.frontend.LumeCliKt "$ROOT/examples/runtime_showcase.lux" \
        --main answer 2>/dev/null | tail -1)
    OFF_INFO=$(LUME_GPU_DISABLE=all java "${JAVA_OPTS[@]}" -cp "$JAR" \
        lume.frontend.LumeCliKt "$SRC" --runtime-info --json 2>/dev/null | grep '^{' | tail -1)
    if [ "$GPU_OFF" = "42" ] && [[ "$OFF_INFO" == *'"gpu_active":"none"'* ]]; then
        echo "   [PASS] 无 GPU 回落 (gpu_active=none, !gpu 函数仍返回 42)"
    else
        echo "   [FAIL] 无 GPU 回落异常: value='$GPU_OFF' info='$OFF_INFO'" >&2
        exit 1
    fi
fi

echo "=> 全部边界断言通过"
