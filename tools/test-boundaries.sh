#!/usr/bin/env bash
# Lume 运行时边界测试（黑盒，仅依赖 CLI 输出）。
# 覆盖用户建议的四类边界：
#   1. FFI 绑定失败 -> 清晰错误信息
#   2. GPU 全失败回落 -> gpu_active=none 且 !gpu 程序仍在 CPU 上返回正确值
#   3. SPSC 环满计数 -> log_dropped 字段存在且为整数（真正灌满需长时间高频日志）
#   4. 数学三档一致性 -> exact 档 sin/exp 结果在容差内（fast/batch 由单测覆盖）
# 注意：本机大内存 + apt MLIR 需 -Xmx512m，与 tools/verify.sh 同源。
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BASE="${LUME_BASE:-$HOME/WorkBuddy/tmp/LumeLang}"
JAR="${LUME_JAR:-$BASE/lumec.jar}"
CAPI="${LUME_CAPI:-$BASE/lume-native/liblume-mlir-capi.so}"
# 兼容库以真实文件放在 mlir-deps，优先于 MLIR 库目录里可能失效的 symlink。
for d in "$BASE/mlir-root/usr/lib/llvm-23/lib" "$BASE/mlir-deps"; do
    [ -d "$d" ] || continue
    export LD_LIBRARY_PATH="$d${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
done
JVM=(java --enable-native-access=ALL-UNNAMED -Xmx512m -cp "$JAR" lume.frontend.LumeCliKt)
PASS=0; FAIL=0

ok()   { echo "  [PASS] $1"; PASS=$((PASS+1)); }
bad()  { echo "  [FAIL] $1"; FAIL=$((FAIL+1)); }
contains() { [[ "$1" == *"$2"* ]]; }

preflight() {
  for f in "$JAR" "$CAPI"; do
    if [ ! -s "$f" ]; then echo "缺少 $f，请先运行 tools/verify.sh" >&2; exit 2; fi
  done
}

echo "== 1. FFI 绑定失败 =="
out=$("${JVM[@]}" examples/verify.lux \
  --rt-lib /nonexistent/liblume_rt.so --mlir-lib "$CAPI" 2>&1)
if contains "$out" "Cannot open library" && contains "$out" "/nonexistent/liblume_rt.so"; then
  ok "缺失 runtime 库时给出包含库路径的清晰错误"
else
  bad "FFI 绑定错误信息不明确: $out"
fi

echo "== 2. GPU 全失败回落 =="
json=$(LUME_GPU_DISABLE=all "${JVM[@]}" examples/verify.lux \
  --runtime-info --json --mlir-lib "$CAPI" 2>/dev/null | grep '^{' | tail -1)
if contains "$json" '"gpu_found":"none"' && contains "$json" '"gpu_active":"none"'; then
  ok "LUME_GPU_DISABLE=all 时探测与激活后端均为 none"
else
  bad "GPU 禁用后状态异常: $json"
fi
val=$(LUME_GPU_DISABLE=all "${JVM[@]}" examples/runtime_showcase.lux \
  --main answer --mlir-lib "$CAPI" 2>/dev/null | tail -1)
if [ "$val" = "42" ]; then
  ok "!gpu 函数在 GPU 全部失效时仍经 CPU 回落返回 42"
else
  bad "GPU 回落后返回值异常: $val"
fi

echo "== 3. SPSC 环满计数 =="
json=$("${JVM[@]}" examples/verify.lux --runtime-info --json --mlir-lib "$CAPI" 2>/dev/null | grep '^{' | tail -1)
dropped=$(echo "$json" | grep -o '"log_dropped":[0-9]*' | cut -d: -f2)
if [[ "$dropped" =~ ^[0-9]+$ ]]; then
  ok "log_dropped 字段存在且为非负整数 ($dropped)"
else
  bad "log_dropped 字段缺失或非整数: $json"
fi

echo "== 4. 数学三档一致性（exact 档冒烟） =="
sin05=$(echo "$json" | grep -o '"math_sin_0_5":[0-9.]*' | cut -d: -f2)
exp1=$(echo "$json" | grep -o '"math_exp_1":[0-9.]*' | cut -d: -f2)
if awk -v s="$sin05" 'BEGIN{exit !(s>0.4794 && s<0.4795)}'; then
  ok "sin(0.5)=$sin05 落在容差内"
else
  bad "sin(0.5) 异常: $sin05"
fi
if awk -v e="$exp1" 'BEGIN{exit !(e>2.71828 && e<2.71829)}'; then
  ok "exp(1)=$exp1 落在容差内"
else
  bad "exp(1) 异常: $exp1"
fi

echo
echo "结果: $PASS passed, $FAIL failed"
[ "$FAIL" -eq 0 ]
