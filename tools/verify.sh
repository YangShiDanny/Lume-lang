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

# ---------------------------------------------------------------- @unroll 展开断言
echo "=> 4. @unroll 常量边界展开验证"
UNROLL_SRC="$ROOT/examples/unroll_showcase.lux"
if [ -f "$UNROLL_SRC" ]; then
    UNROLL_EMIT=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$UNROLL_SRC" --main answer --emit-only 2>/dev/null)
    UNROLL_VAL=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$UNROLL_SRC" --main answer --out "$OUT/unroll" 2>/dev/null | tail -1)
    if [ "$UNROLL_VAL" = "140" ] && [[ "$UNROLL_EMIT" == *'affine.for'* ]]; then
        echo "   [PASS] @unroll 生效 (结果=140, emitter 输出 affine.for)"
    else
        echo "   [FAIL] @unroll 异常: value='$UNROLL_VAL'" >&2
        exit 1
    fi
fi

# ---------------------------------------------------------------- 自动 affine.for / 大循环保护
echo "=> 5. 常量边界自动 affine.for 与大循环保护"
AUTO_SRC="$ROOT/examples/auto_unroll_showcase.lux"
LARGE_SRC="$ROOT/examples/large_loop_showcase.lux"
if [ -f "$AUTO_SRC" ] && [ -f "$LARGE_SRC" ]; then
    AUTO_EMIT=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$AUTO_SRC" --main answer --emit-only 2>/dev/null)
    AUTO_VAL=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$AUTO_SRC" --main answer --out "$OUT/auto" 2>/dev/null | tail -1)
    LARGE_EMIT=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$LARGE_SRC" --main answer --emit-only 2>/dev/null)
    LARGE_VAL=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$LARGE_SRC" --main answer --out "$OUT/large" 2>/dev/null | tail -1)
    if [ "$AUTO_VAL" = "14" ] && [[ "$AUTO_EMIT" == *'affine.for'* ]] &&
       [ "$LARGE_VAL" = "328350" ] && [[ "$LARGE_EMIT" == *'scf.for'* ]]; then
        echo "   [PASS] 小边界自动 affine.for(14) + 大边界退回 scf.for(328350)"
    else
        echo "   [FAIL] 自动 affine/大循环保护异常: auto='$AUTO_VAL' large='$LARGE_VAL'" >&2
        exit 1
    fi
fi

# ---------------------------------------------------------------- struct 字段访问断言
echo "=> 6. struct 构造与字段访问"
STRUCT_SRC="$ROOT/examples/struct_showcase.lux"
if [ -f "$STRUCT_SRC" ]; then
    STRUCT_EMIT=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$STRUCT_SRC" --main answer --emit-only 2>/dev/null)
    STRUCT_VAL=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$STRUCT_SRC" --main answer --out "$OUT/struct" 2>/dev/null | tail -1)
    if [ "$STRUCT_VAL" = "9" ] && [[ "$STRUCT_EMIT" == *'llvm.insertvalue'* ]] &&
       [[ "$STRUCT_EMIT" == *'llvm.extractvalue'* ]]; then
        echo "   [PASS] struct 字段访问 (结果=9, insertvalue/extractvalue 生效)"
    else
        echo "   [FAIL] struct 字段访问异常: value='$STRUCT_VAL'" >&2
        exit 1
    fi
fi

# ---------------------------------------------------------------- @repr(C) 宽度断言
echo "=> 7. @repr(C) 字段宽度"
REPRC_SRC="$ROOT/examples/reprc_showcase.lux"
if [ -f "$REPRC_SRC" ]; then
    REPRC_EMIT=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$REPRC_SRC" --main answer --emit-only 2>/dev/null)
    REPRC_VAL=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$REPRC_SRC" --main answer --out "$OUT/reprc" 2>/dev/null | tail -1)
    if [ "$REPRC_VAL" = "2" ] && [[ "$REPRC_EMIT" == *'!llvm.struct<(i32, i32)>'* ]]; then
        echo "   [PASS] @repr(C) u32 按 i32 发射 (结果=2)"
    else
        echo "   [FAIL] @repr(C) 宽度异常: value='$REPRC_VAL'" >&2
        exit 1
    fi
fi

# ---------------------------------------------------------------- struct 具名返回槽断言
echo "=> 8. struct 具名返回槽（跨函数返回 llvm.struct 并取字段）"
STRUCT_RET_SRC="$ROOT/examples/struct_return_showcase.lux"
if [ -f "$STRUCT_RET_SRC" ]; then
    STRUCT_RET_EMIT=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$STRUCT_RET_SRC" --main answer --emit-only 2>/dev/null)
    STRUCT_RET_VAL=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$STRUCT_RET_SRC" --main answer --out "$OUT/struct_return" 2>/dev/null | tail -1)
    if [ "$STRUCT_RET_VAL" = "6" ] && [[ "$STRUCT_RET_EMIT" == *'-> !llvm.struct<(i64, i64, i64)>'* ]]; then
        echo "   [PASS] struct 返回槽 (结果=6, 函数签名返回 llvm.struct)"
    else
        echo "   [FAIL] struct 返回槽异常: value='$STRUCT_RET_VAL'" >&2
        exit 1
    fi
fi

# ---------------------------------------------------------------- ASCII 大小写内建断言
echo "=> 9. str.to_lower/to_upper ASCII 大小写内建"
CASE_SRC="$ROOT/examples/str_case_showcase.lux"
if [ -f "$CASE_SRC" ]; then
    CASE_EMIT=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$CASE_SRC" --main answer --emit-only 2>/dev/null)
    CASE_VAL=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$CASE_SRC" --main answer --out "$OUT/str_case" 2>/dev/null | tail -1)
    if [ "$CASE_VAL" = "1712" ] && [[ "$CASE_EMIT" == *'lume_str_to_lower'* ]] &&
       [[ "$CASE_EMIT" == *'lume_str_to_upper'* ]]; then
        echo "   [PASS] ASCII 大小写内建 (结果=1712, 两个 runtime 符号已调用)"
    else
        echo "   [FAIL] ASCII 大小写内建异常: value='$CASE_VAL'" >&2
        exit 1
    fi
fi

# ---------------------------------------------------------------- struct/tuple 模式匹配解构断言
echo "=> 10. struct 模式匹配 llvm.extractvalue 解构"
PAT_SRC="$ROOT/examples/pattern_match_showcase.lux"
if [ -f "$PAT_SRC" ]; then
    PAT_EMIT=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$PAT_SRC" --main answer --emit-only 2>/dev/null)
    PAT_VAL=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$PAT_SRC" --main answer --out "$OUT/pattern" 2>/dev/null | tail -1)
    PAT_EXTRACT=$(echo "$PAT_EMIT" | grep -c 'llvm.extractvalue' || true)
    if [ "$PAT_VAL" = "6" ] && [ "$PAT_EXTRACT" -ge 3 ]; then
        echo "   [PASS] struct 模式解构 (结果=6, $PAT_EXTRACT 条 llvm.extractvalue)"
    else
        echo "   [FAIL] struct 模式解构异常: value='$PAT_VAL' extract=$PAT_EXTRACT" >&2
        exit 1
    fi
fi

# ---------------------------------------------------------------- 类 NumPy 阶段一断言
echo "=> 11. 类 NumPy 阶段一：Array 字面量 + linalg.generic 逐元素运算"
ARR_SRC="$ROOT/examples/array_showcase.lux"
ARROPS_SRC="$ROOT/examples/array_ops_showcase.lux"
if [ -f "$ARR_SRC" ] && [ -f "$ARROPS_SRC" ]; then
    ARR_EMIT=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$ARR_SRC" --main answer --emit-only 2>/dev/null)
    ARR_VAL=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$ARR_SRC" --main answer --out "$OUT/array" 2>/dev/null | tail -1)
    ARROPS_VAL=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$ARROPS_SRC" --main answer --out "$OUT/array_ops" 2>/dev/null | tail -1)
    ARR_LINALG=$(echo "$ARR_EMIT" | grep -c 'linalg.generic' || true)
    if [ "$ARR_VAL" = "12" ] && [ "$ARROPS_VAL" = "34" ] && [ "$ARR_LINALG" -ge 1 ]; then
        echo "   [PASS] Array 逐元素运算 (广播=12, 数组+数组/f64=34, $ARR_LINALG 条 linalg.generic)"
    else
        echo "   [FAIL] Array 逐元素运算异常: broadcast='$ARR_VAL' ops='$ARROPS_VAL' linalg=$ARR_LINALG" >&2
        exit 1
    fi
fi

# ---------------------------------------------------------------- 类 NumPy 阶段二：归约与零拷贝切片
echo "=> 12. 类 NumPy 阶段二：数组归约与零拷贝切片"
REDUCE_SRC="$ROOT/examples/array_reduce_showcase.lux"
SLICE_SRC="$ROOT/examples/array_slice_showcase.lux"
if [ -f "$REDUCE_SRC" ] && [ -f "$SLICE_SRC" ]; then
    REDUCE_EMIT=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$REDUCE_SRC" --main answer --emit-only 2>/dev/null)
    REDUCE_VAL=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$REDUCE_SRC" --main answer --out "$OUT/array_reduce" 2>/dev/null | tail -1)
    SLICE_EMIT=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$SLICE_SRC" --main answer --emit-only 2>/dev/null)
    SLICE_VAL=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$SLICE_SRC" --main answer --out "$OUT/array_slice" 2>/dev/null | tail -1)
    if [ "$REDUCE_VAL" = "15" ] && [ "$SLICE_VAL" = "150" ] &&
       [[ "$REDUCE_EMIT" == *'iterator_types = ["reduction"]'* ]] &&
       [[ "$SLICE_EMIT" == *'memref.subview'* ]]; then
        echo "   [PASS] 数组归约(sum+mean=15, reduction linalg) + 零拷贝切片(150, memref.subview)"
    else
        echo "   [FAIL] 数组归约/切片异常: reduce='$REDUCE_VAL' slice='$SLICE_VAL'" >&2
        exit 1
    fi
fi

# ---------------------------------------------------------------- 类 NumPy 阶段三：向量化逐元素运算
echo "=> 13. 类 NumPy 阶段三：vector.transfer_read/write 向量化"
VEC_SRC="$ROOT/examples/array_vector_showcase.lux"
if [ -f "$VEC_SRC" ]; then
    VEC_EMIT=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$VEC_SRC" --main answer --emit-only 2>/dev/null)
    VEC_VAL=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$VEC_SRC" --main answer --out "$OUT/array_vector" 2>/dev/null | tail -1)
    VEC_LL="$OUT/array_vector/verify.ll"
    if [ "$VEC_VAL" = "100" ] && [[ "$VEC_EMIT" == *'vector.transfer_read'* ]] &&
       [ -f "$VEC_LL" ] && grep -q '<4 x i64>' "$VEC_LL"; then
        echo "   [PASS] 向量化逐元素运算 (vadd+vmul+sum=100, LLVM IR 含 <4 x i64> 向量指令)"
    else
        echo "   [FAIL] 向量化异常: value='$VEC_VAL' ll='$VEC_LL'" >&2
        exit 1
    fi
fi

# ---------------------------------------------------------------- 集合迭代：for x in Array<T>
echo "=> 14. for x in Array<T> 集合迭代"
FORARR_SRC="$ROOT/examples/array_for_showcase.lux"
if [ -f "$FORARR_SRC" ]; then
    FORARR_EMIT=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$FORARR_SRC" --main answer --emit-only 2>/dev/null)
    FORARR_VAL=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$FORARR_SRC" --main answer --out "$OUT/array_for" 2>/dev/null | tail -1)
    FORARR_LOAD=$(echo "$FORARR_EMIT" | grep -c 'memref.load .*\[%i\]' || true)
    if [ "$FORARR_VAL" = "100" ] && [ "$FORARR_LOAD" -ge 1 ]; then
        echo "   [PASS] 数组集合迭代 (sum=100, 循环体内 memref.load)"
    else
        echo "   [FAIL] 数组迭代异常: value='$FORARR_VAL'" >&2
        exit 1
    fi
fi

# ---------------------------------------------------------------- 前后缀匹配内建
echo "=> 15. str.starts_with / str.ends_with（StringZilla equal 内核）"
PREFIX_SRC="$ROOT/examples/str_prefix_showcase.lux"
if [ -f "$PREFIX_SRC" ]; then
    PREFIX_EMIT=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$PREFIX_SRC" --main answer --emit-only 2>/dev/null)
    PREFIX_VAL=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$PREFIX_SRC" --main answer --out "$OUT/str_prefix" 2>/dev/null | tail -1)
    PREFIX_DECL=$(printf '%s' "$PREFIX_EMIT" | grep -c 'func.func private @lume_str_starts_with' || true)
    if [ "$PREFIX_VAL" = "4" ] && [ "$PREFIX_DECL" -ge 1 ]; then
        echo "   [PASS] str.starts_with/ends_with (结果=4, runtime 声明已生成)"
    else
        echo "   [FAIL] str.starts_with/ends_with 异常: value='$PREFIX_VAL' decl=$PREFIX_DECL" >&2
        exit 1
    fi
fi

echo "=> 全部边界断言通过"
