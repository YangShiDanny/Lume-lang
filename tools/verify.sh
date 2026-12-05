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

# liblume-mlir-capi.so 的 RUNPATH 指向 apt 版 MLIR 库目录；部分沙箱里该目录的
# 兼容 symlink（libedit.so.2 等）会失效，显式补进 LD_LIBRARY_PATH 才能 dlopen。
MLIR_LIBDIR="$BASE/mlir-root/usr/lib/llvm-23/lib"
MLIR_DEPS="$BASE/mlir-deps"
# mlir-deps 必须排在 LIBDIR 前面：LIBDIR 里可能有失效的兼容 symlink。
if [ -d "$MLIR_LIBDIR" ]; then
    export LD_LIBRARY_PATH="$MLIR_LIBDIR${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
fi
if [ -d "$MLIR_DEPS" ]; then
    export LD_LIBRARY_PATH="$MLIR_DEPS${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
fi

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

# ---------------------------------------------------------------- 编译期优化 pass
echo "=> 16. 编译期优化：常量折叠 / CSE / LICM"
OPT_SRC="$ROOT/examples/compiler_opt_showcase.lux"
MLIR_OPT="$HOME/WorkBuddy/tmp/LumeLang/LLVM-23.1.5-Linux-X64/bin/mlir-opt"
if [ -f "$OPT_SRC" ] && [ -x "$MLIR_OPT" ]; then
    OPT_VAL=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$OPT_SRC" --main answer --out "$OUT/compiler_opt" 2>/dev/null | tail -1)
    OPT_EMIT=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$OPT_SRC" --main answer --emit-only 2>/dev/null)
    # emitter 原始 IR 里 const_fold 有 muli+addi（未折叠），cse_test 循环体内两处 i*i。
    EMIT_MUL=$(printf '%s' "$OPT_EMIT" | grep -c 'arith.muli' || true)

    # 单独跑前四个编译期 pass（不展开、不降级），观察结构变化。
    printf '%s\n' "$OPT_EMIT" > "$OUT/compiler_opt_emit.mlir"
    "$MLIR_OPT" --pass-pipeline='builtin.module(func.func(canonicalize),func.func(cse),func.func(loop-invariant-code-motion),func.func(affine-loop-invariant-code-motion))' \
        "$OUT/compiler_opt_emit.mlir" -o "$OUT/compiler_opt_opted.mlir" 2>/dev/null
    # (a) 常量折叠：const_fold 函数体变成单一常量 14
    FOLDED=$(awk '/func.func @const_fold/,/^  }/' "$OUT/compiler_opt_opted.mlir" | grep -c 'arith.constant 14' || true)
    # (b) CSE：cse_test 里 i*i 只算一次（一个 muli，两处引用）
    CSE_MUL=$(awk '/func.func @cse_test/,/^  }/' "$OUT/compiler_opt_opted.mlir" | grep -c 'arith.muli' || true)
    # (c) LICM：n*7 出现在 affine.for 之前（循环外）
    LICM_OK=$(awk '/func.func @licm_test/,/^  }/' "$OUT/compiler_opt_opted.mlir" | \
        awk '/arith.muli/{mul=NR} /affine.for/{loop=NR} END{print (mul>0 && loop>0 && mul<loop) ? 1 : 0}')

    if [ "$OPT_VAL" = "216" ] && [ "$EMIT_MUL" -ge 4 ] && [ "$FOLDED" -ge 1 ] &&
       [ "$CSE_MUL" -eq 1 ] && [ "$LICM_OK" = "1" ]; then
        echo "   [PASS] 编译期优化 (216; emit mul=$EMIT_MUL -> CSE mul=$CSE_MUL; 常量14折叠; LICM 外提)"
    else
        echo "   [FAIL] 编译期优化异常: value='$OPT_VAL' emit_mul=$EMIT_MUL folded=$FOLDED cse_mul=$CSE_MUL licm=$LICM_OK" >&2
        exit 1
    fi
fi

# ---------------------------------------------------------------- 数组原地运算（避免临时分配）
echo "=> 17. 数组原地运算 array.iadd/imul（复用左 buffer）"
INPLACE_SRC="$ROOT/examples/array_inplace_showcase.lux"
if [ -f "$INPLACE_SRC" ]; then
    INPLACE_VAL=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$INPLACE_SRC" --main answer --out "$OUT/array_inplace" 2>/dev/null | tail -1)
    INPLACE_EMIT=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$INPLACE_SRC" --main answer --emit-only 2>/dev/null)
    # 原地 linalg.generic 的 outs 必须是左数组 SSA（同一 SSA 同时出现在 ins[0] 与 outs）。
    printf '%s\n' "$INPLACE_EMIT" > "$OUT/array_inplace_emitted.mlir"
    INPLACE_OK=$(env -u PYTHONPATH /usr/bin/python3 - "$OUT/array_inplace_emitted.mlir" <<'PY'
import re, sys
text = open(sys.argv[1]).read()
pat = re.compile(r'linalg\.generic \{indexing_maps = \[#map1d, #map1d, #map1d\].*ins\(%(\w+), %(\w+) :.*outs\(%(\w+) :')
print(sum(1 for a, _b, c in pat.findall(text) if a == c))
PY
)
    if [ "$INPLACE_VAL" = "198" ] && [ "$INPLACE_OK" -ge 2 ]; then
        echo "   [PASS] 数组原地运算 (198, 2 条 linalg.generic outs 复用左 buffer)"
    else
        echo "   [FAIL] 数组原地运算异常: value='$INPLACE_VAL' inplace_outs=$INPLACE_OK" >&2
        exit 1
    fi
fi

# ---------------------------------------------------------------- SLEEF 批量数学
echo "=> 18. SLEEF batch8 数学后端（AVX-512/AVX2，5 算子 × 4 种长度）"
if [ -f "$ROOT/tools/verify-sleef.sh" ]; then
    SLEEF_LOG="$OUT/sleef.log"
    if bash "$ROOT/tools/verify-sleef.sh" > "$SLEEF_LOG" 2>&1 && \
       grep -q '=> SLEEF batch8 全部断言通过' "$SLEEF_LOG"; then
        echo "   [PASS] SLEEF batch8 ($(grep -m1 '^backend=' "$SLEEF_LOG"))"
    else
        echo "   [FAIL] SLEEF batch8 验证失败" >&2
        tail -12 "$SLEEF_LOG" >&2
        exit 1
    fi
fi

# ---------------------------------------------------------------- SLEEF 语言层内建
echo "=> 19. array.sin/cos/exp/log/sqrt（SLEEF 语言层批量数学）"
MATH_SRC="$ROOT/examples/array_math_showcase.lux"
if [ -f "$MATH_SRC" ]; then
    MATH_VAL=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$MATH_SRC" --main answer --out "$OUT/array_math" 2>/dev/null | tail -1)
    MATH_EMIT=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$MATH_SRC" --main answer --emit-only 2>/dev/null)
    printf '%s\n' "$MATH_EMIT" > "$OUT/array_math_emitted.mlir"
    MATH_EMIT_CALLS=$(grep -cE 'func.call @lume_math_.*_batch8' "$OUT/array_math_emitted.mlir" || true)
    # LLVM IR：5 个 batch8 调用，src/dst 必须是同一 SSA（原地语义）。
    MATH_LL_CALLS=$(env -u PYTHONPATH /usr/bin/python3 - "$OUT/array_math/verify.ll" <<'PY'
import re, sys
text = open(sys.argv[1]).read()
pat = re.compile(r'call void @lume_math_\w+_batch8\(ptr (%\w+), ptr (%\w+), i64 3\)')
print(sum(1 for a, b in pat.findall(text) if a == b))
PY
)
    if [ "$MATH_VAL" = "5" ] && [ "$MATH_EMIT_CALLS" -eq 5 ] && [ "$MATH_LL_CALLS" -eq 5 ]; then
        echo "   [PASS] array 批量数学 (5/5; emit 5 个 func.call; LLVM IR 5 个原地 batch8 调用)"
    else
        echo "   [FAIL] array 批量数学异常: value='$MATH_VAL' emit=$MATH_EMIT_CALLS ll_inplace=$MATH_LL_CALLS" >&2
        exit 1
    fi
fi

# ---------------------------------------------------------------- 边界检查消除
echo "=> 20. 数组下标边界检查 + 编译期消除"
BOUNDS_SRC="$ROOT/examples/bounds_check_showcase.lux"
if [ -f "$BOUNDS_SRC" ]; then
    BOUNDS_VAL=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$BOUNDS_SRC" --main answer --out "$OUT/bounds_check" 2>/dev/null | tail -1)
    java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$BOUNDS_SRC" --main answer --emit-only 2>/dev/null > "$OUT/bounds_emitted.mlir"
    java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$BOUNDS_SRC" --main answer --emit-only --no-bounds-check 2>/dev/null > "$OUT/bounds_nocheck.mlir"
    # 每个函数体内的 cf.assert 数：safe_const/safe_loop 应为 0（消除），unsafe_index 为 1（保留）。
    BOUNDS_PER_FUNC=$(env -u PYTHONPATH /usr/bin/python3 - "$OUT/bounds_emitted.mlir" <<'PY'
import re, sys
lines = open(sys.argv[1]).read().splitlines()
starts = [(i, re.match(r'func\.func @(\w+)', l).group(1)) for i, l in enumerate(lines)
          if re.match(r'func\.func @', l)]
counts = {}
for k, (start, name) in enumerate(starts):
    end = starts[k + 1][0] if k + 1 < len(starts) else len(lines)
    counts[name] = '\n'.join(lines[start:end]).count('cf.assert')
ok = (counts.get('safe_const') == 0 and counts.get('safe_loop') == 0
      and counts.get('unsafe_index') == 1)
print('1' if ok else '0', counts)
PY
)
    BOUNDS_OK=$(printf '%s' "$BOUNDS_PER_FUNC" | awk '{print $1}')
    BOUNDS_NOCHECK=$(grep -c 'cf.assert' "$OUT/bounds_nocheck.mlir" || true)
    # cf.assert 在 convert-cf-to-llvm 后变成 puts + abort()
    BOUNDS_LL=$(grep -cE 'call void @abort\(\)' "$OUT/bounds_check/verify.ll" 2>/dev/null || true)
    if [ "$BOUNDS_VAL" = "110" ] && [ "$BOUNDS_OK" = "1" ] && \
       [ "$BOUNDS_NOCHECK" -eq 0 ] && [ "$BOUNDS_LL" -ge 1 ]; then
        echo "   [PASS] 边界检查消除 (110; safe=0/0, unsafe=1; nocheck=0; LLVM abort=$BOUNDS_LL)"
    else
        echo "   [FAIL] 边界检查异常: value='$BOUNDS_VAL' per_func='$BOUNDS_PER_FUNC' nocheck=$BOUNDS_NOCHECK abort=$BOUNDS_LL" >&2
        exit 1
    fi
fi

# ---------------------------------------------------------------- 全局数组常量
echo "=> 21. 全局数组常量静态存储（memref.global，避免 alloca 悬空）"
GA_SRC="$ROOT/examples/global_array_showcase.lux"
if [ -f "$GA_SRC" ]; then
    GA_VAL=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$GA_SRC" --main answer --out "$OUT/global_array" 2>/dev/null | tail -1)
    java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$GA_SRC" --main answer --emit-only 2>/dev/null > "$OUT/global_array_emitted.mlir"
    # emit 必须有 2 个 memref.global + 2 个 get_global；LLVM IR 里不能有 @__lume_const_*_data 的 alloca
    GA_GLOBALS=$(grep -c 'memref.global "private" constant @__lume_const_.*_data' "$OUT/global_array_emitted.mlir" || true)
    GA_GET=$(grep -c 'memref.get_global @__lume_const_.*_data' "$OUT/global_array_emitted.mlir" || true)
    GA_LL=$(grep -cE '^@__lume_const_.*_data = private constant' "$OUT/global_array/verify.ll" 2>/dev/null || true)
    if [ "$GA_VAL" = "63" ] && [ "$GA_GLOBALS" -eq 2 ] && [ "$GA_GET" -eq 2 ] && [ "$GA_LL" -eq 2 ]; then
        echo "   [PASS] 全局数组常量 (63; emit 2 global+2 get; LLVM IR 2 静态常量)"
    else
        echo "   [FAIL] 全局数组常量异常: value='$GA_VAL' globals=$GA_GLOBALS get=$GA_GET ll=$GA_LL" >&2
        exit 1
    fi
fi

# ---------------------------------------------------------------- 数组内存对齐
echo "=> 22. 数组内存布局对齐（64 字节 / AVX-512 cache line）"
ALIGN_SRC="$ROOT/examples/array_vector_showcase.lux"
if [ -f "$ALIGN_SRC" ]; then
    ALIGN_VAL=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$ALIGN_SRC" --main answer --out "$OUT/align_vec" 2>/dev/null | tail -1)
    ALIGN_ALLOCA=$(grep -cE 'alloca.*align 64' "$OUT/align_vec/verify.ll" 2>/dev/null || true)
    # 全局数组常量也走 64 字节对齐
    ALIGN_GL=$(grep -cE '@__lume_const_.*_data = private constant.*align 64' \
        "$OUT/align_global/verify.ll" 2>/dev/null || true)
    if [ "$ALIGN_VAL" = "100" ] && [ "$ALIGN_ALLOCA" -ge 3 ] && [ "$ALIGN_GL" -ge 1 ]; then
        echo "   [PASS] 数组 64B 对齐 (100; alloca align64=$ALIGN_ALLOCA; global align64=$ALIGN_GL)"
    else
        echo "   [FAIL] 数组对齐异常: value='$ALIGN_VAL' alloca=$ALIGN_ALLOCA global=$ALIGN_GL" >&2
        exit 1
    fi
fi

# ---------------------------------------------------------------- 数组热路径下沉 Zig
echo "=> 23. 数组点积下沉 Zig SIMD 热路径（array.dot）"
DOT_SRC="$ROOT/examples/array_dot_showcase.lux"
if [ -f "$DOT_SRC" ]; then
    DOT_VAL=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$DOT_SRC" --main answer --out "$OUT/array_dot" 2>/dev/null | tail -1)
    java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$DOT_SRC" --main answer --emit-only 2>/dev/null > "$OUT/array_dot_emitted.mlir"
    DOT_EMIT=$(grep -c 'func.call @lume_array_dot_i64' "$OUT/array_dot_emitted.mlir" || true)
    DOT_LL=$(grep -c 'call i64 @lume_array_dot_i64' "$OUT/array_dot/verify.ll" 2>/dev/null || true)
    DOT_SELFTEST=$(printf '%s' "$INFO" | grep -o '"array_dot_selftest":[0-9-]*' | cut -d: -f2)
    if [ "$DOT_VAL" = "198" ] && [ "$DOT_EMIT" -eq 2 ] && [ "$DOT_LL" -ge 2 ] && \
       [ "$DOT_SELFTEST" = "0" ]; then
        echo "   [PASS] Zig SIMD 点积 (198; emit 2 calls; LLVM 2 calls; selftest=$DOT_SELFTEST)"
    else
        echo "   [FAIL] 数组点积异常: value='$DOT_VAL' emit=$DOT_EMIT ll=$DOT_LL selftest='$DOT_SELFTEST'" >&2
        exit 1
    fi
fi

# ---------------------------------------------------------------- zerolog 结构化日志
echo "=> 24. zerolog 结构化日志（TLV / 生产者侧过滤 / 旧回调兼容）"
if [ -f "$ROOT/tools/verify-log.sh" ]; then
    LOG_OK=0
    if bash "$ROOT/tools/verify-log.sh" > "$OUT/verify_log.txt" 2>&1; then LOG_OK=1; fi
    LOG_FIELD=$(printf '%s' "$INFO" | grep -c '"log_filtered":' || true)
    if [ "$LOG_OK" -eq 1 ] && [ "$LOG_FIELD" -eq 1 ]; then
        echo "   [PASS] 结构化日志 (6/6 断言; runtime-info 含 log_filtered)"
    else
        echo "   [FAIL] 结构化日志异常: script_ok=$LOG_OK log_filtered_field=$LOG_FIELD" >&2
        tail -20 "$OUT/verify_log.txt" >&2 || true
        exit 1
    fi
fi

# ---------------------------------------------------------------- GPU 阶段 2 离线 PTX codegen
echo "=> 25. GPU 阶段 2：@gpu.kernel 离线 PTX codegen"
if [ -f "$ROOT/tools/verify-gpu-codegen.sh" ]; then
    if bash "$ROOT/tools/verify-gpu-codegen.sh" > "$OUT/verify_gpu_codegen.txt" 2>&1; then
        echo "   [PASS] GPU codegen (独立 gpu.module + PTX .entry/.target + CPU 回落 42)"
    else
        echo "   [FAIL] GPU codegen 异常" >&2
        tail -20 "$OUT/verify_gpu_codegen.txt" >&2 || true
        exit 1
    fi
fi

# ---------------------------------------------------------------- Unicode 大小写无关比较
echo "=> 26. str.iequal（StringZilla utf8_uncased order）"
UNICODE_SRC="$ROOT/examples/str_unicode_showcase.lux"
if [ -f "$UNICODE_SRC" ]; then
    UNICODE_EMIT=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$UNICODE_SRC" --main answer --emit-only 2>/dev/null)
    UNICODE_VAL=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$UNICODE_SRC" --main answer --out "$OUT/str_unicode" 2>/dev/null | tail -1)
    UNICODE_DECL=$(printf '%s' "$UNICODE_EMIT" | grep -c 'func.func private @lume_str_iequal' || true)
    UNICODE_CALLS=$(printf '%s' "$UNICODE_EMIT" | grep -c 'func.call @lume_str_iequal' || true)
    if [ "$UNICODE_VAL" = "4" ] && [ "$UNICODE_DECL" -ge 1 ] && [ "$UNICODE_CALLS" -ge 4 ]; then
        echo "   [PASS] str.iequal (结果=4, 4 次调用, runtime 声明已生成)"
    else
        echo "   [FAIL] str.iequal 异常: value='$UNICODE_VAL' decl=$UNICODE_DECL calls=$UNICODE_CALLS" >&2
        exit 1
    fi
fi

# ---------------------------------------------------------------- UAX #29 分段计数
echo "=> 27. str.grapheme_count / str.word_count（UAX #29 分段）"
SEG_SRC="$ROOT/examples/str_unicode_segments_showcase.lux"
if [ -f "$SEG_SRC" ]; then
    SEG_EMIT=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$SEG_SRC" --main answer --emit-only 2>/dev/null)
    SEG_VAL=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$SEG_SRC" --main answer --out "$OUT/str_unicode_segments" 2>/dev/null | tail -1)
    SEG_G_DECL=$(printf '%s' "$SEG_EMIT" | grep -c 'func.func private @lume_str_grapheme_count' || true)
    SEG_W_DECL=$(printf '%s' "$SEG_EMIT" | grep -c 'func.func private @lume_str_word_count' || true)
    SEG_G_CALLS=$(printf '%s' "$SEG_EMIT" | grep -c 'func.call @lume_str_grapheme_count' || true)
    SEG_W_CALLS=$(printf '%s' "$SEG_EMIT" | grep -c 'func.call @lume_str_word_count' || true)
    if [ "$SEG_VAL" = "17" ] && [ "$SEG_G_DECL" -ge 1 ] && [ "$SEG_W_DECL" -ge 1 ] &&
       [ "$SEG_G_CALLS" -ge 2 ] && [ "$SEG_W_CALLS" -ge 2 ]; then
        echo "   [PASS] UAX #29 分段计数 (结果=17, grapheme 2 次 / word 2 次调用, 声明已生成)"
    else
        echo "   [FAIL] 分段计数异常: value='$SEG_VAL' g_decl=$SEG_G_DECL w_decl=$SEG_W_DECL g_calls=$SEG_G_CALLS w_calls=$SEG_W_CALLS" >&2
        exit 1
    fi
fi

# ---------------------------------------------------------------- UAX #29 句子边界计数
echo "=> 28. str.sentence_count（UAX #29 句子分段）"
SENT_SRC="$ROOT/examples/str_unicode_sentences_showcase.lux"
if [ -f "$SENT_SRC" ]; then
    SENT_EMIT=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$SENT_SRC" --main answer --emit-only 2>/dev/null)
    SENT_VAL=$(java "${JAVA_OPTS[@]}" -cp "$JAR" lume.frontend.LumeCliKt \
        "$SENT_SRC" --main answer --out "$OUT/str_unicode_sentences" 2>/dev/null | tail -1)
    SENT_DECL=$(printf '%s' "$SENT_EMIT" | grep -c 'func.func private @lume_str_sentence_count' || true)
    SENT_CALLS=$(printf '%s' "$SENT_EMIT" | grep -c 'func.call @lume_str_sentence_count' || true)
    if [ "$SENT_VAL" = "6" ] && [ "$SENT_DECL" -ge 1 ] && [ "$SENT_CALLS" -ge 4 ]; then
        echo "   [PASS] UAX #29 句子分段计数 (结果=6, sentence_count 4 次调用, 声明已生成)"
    else
        echo "   [FAIL] 句子计数异常: value='$SENT_VAL' decl=$SENT_DECL calls=$SENT_CALLS" >&2
        exit 1
    fi
fi

echo "=> 全部边界断言通过"
