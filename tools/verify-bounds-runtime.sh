#!/usr/bin/env bash
# 边界检查运行时验收：安全模式越界必须 abort；--no-bounds-check 则不 abort。
# abort 会让 JVM 进程以 SIGABRT 退出，必须用子进程隔离，不能放进 verify.sh 主流程。
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BASE="${HOME}/WorkBuddy/tmp/LumeLang"
JAR="$BASE/lumec.jar"
OUT="$BASE/e2e/bounds_runtime"
mkdir -p "$OUT"
for d in "$BASE/mlir-root/usr/lib/llvm-23/lib" "$BASE/mlir-deps"; do
    [ -d "$d" ] || continue
    export LD_LIBRARY_PATH="$d${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
done

JAVA=(java --enable-native-access=ALL-UNNAMED -Xmx512m -cp "$JAR" lume.frontend.LumeCliKt)

cat > "$OUT/oob.lux" <<'EOF'
# 越界下标：a[i] with i=5, len=3
unsafe_oob = () -> (r: i64):
    a = Array[10, 20, 30]
    i = 5
    a[i]

answer = () -> (v: i64):
    v = unsafe_oob()
    v
EOF

FAILED=0

# 1) 安全模式：越界 -> 非 0 退出（SIGABRT=134）
# 注：cf.assert 降级成 puts + abort()，puts 走全缓冲 stdout，abort 不 flush，
# 所以诊断文本可能丢失；这里只验证进程确实被拦截（rc=134）。
"${JAVA[@]}" "$OUT/oob.lux" --main answer > "$OUT/safe.stdout" 2> "$OUT/safe.stderr"
SAFE_RC=$?
if [ "$SAFE_RC" -eq 134 ]; then
    echo "   [PASS] 安全模式越界 abort (rc=134 / SIGABRT)"
else
    echo "   [FAIL] 安全模式未拦截越界: rc=$SAFE_RC (期望 134)" >&2
    tail -8 "$OUT/safe.stderr" >&2
    FAILED=1
fi

# 2) 关闭检查：不 abort（读越界内存是 UB，但此处只验证检查开关生效）
"${JAVA[@]}" "$OUT/oob.lux" --main answer --no-bounds-check > "$OUT/nocheck.stdout" 2> "$OUT/nocheck.stderr"
NOCHECK_RC=$?
if [ "$NOCHECK_RC" -eq 0 ]; then
    echo "   [PASS] --no-bounds-check 关闭检查后不 abort (rc=0)"
else
    echo "   [FAIL] --no-bounds-check 仍然异常退出: rc=$NOCHECK_RC" >&2
    tail -8 "$OUT/nocheck.stderr" >&2
    FAILED=1
fi

if [ "$FAILED" -eq 0 ]; then
    echo "=> 边界检查运行时验收通过"
else
    exit 1
fi
