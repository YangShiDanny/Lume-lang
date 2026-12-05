#!/usr/bin/env bash
# SLEEF 批量数学验收：直接测 runtime 的 batch8 ABI（不依赖 Kotlin 编译）。
# 用法：bash tools/verify-sleef.sh
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BASE="${LUME_BUILD_BASE:-$HOME/WorkBuddy/tmp/LumeLang}"
RT="$BASE/lume-native/liblume_rt.so"

if [ ! -f "$RT" ]; then
    echo "[FAIL] 缺少运行时 $RT，请先运行 bash tools/setup-mlir.sh" >&2
    exit 1
fi

# 用户环境存在 PYTHONPATH / shim 污染，必须用干净的 /usr/bin/python3。
env -u PYTHONPATH /usr/bin/python3 - "$RT" <<'PY'
import ctypes
import math
import sys

rt = ctypes.CDLL(sys.argv[1])
rt.lume_rt_init.restype = ctypes.c_int
rt.lume_math_backend.restype = ctypes.c_char_p
rt.lume_math_sleef_ready.restype = ctypes.c_int
rt.lume_math_sleef_selftest.restype = ctypes.c_int

OPS = {
    "sin": math.sin,
    "cos": math.cos,
    "exp": math.exp,
    "log": math.log,
    "sqrt": math.sqrt,
}
for op in OPS:
    fn = getattr(rt, "lume_math_%s_batch8" % op)
    fn.argtypes = [ctypes.POINTER(ctypes.c_double),
                   ctypes.POINTER(ctypes.c_double), ctypes.c_size_t]
    fn.restype = None

assert rt.lume_rt_init() == 0, "lume_rt_init failed"
backend = rt.lume_math_backend().decode()
ready = rt.lume_math_sleef_ready()
selftest = rt.lume_math_sleef_selftest()
print("backend=%s ready=%d selftest=%d" % (backend, ready, selftest))
assert backend.startswith("sleef-"), "SLEEF 未启用: %s" % backend
assert ready == 1, "SLEEF 函数表未就绪"
assert selftest == 0, "SLEEF 自检失败: %d" % selftest

for op, ref in OPS.items():
    fn = getattr(rt, "lume_math_%s_batch8" % op)
    for n in (8, 16, 10, 3):  # 整块 + 非 8 倍数尾部
        src = (ctypes.c_double * n)(*[0.05 * (i + 1) for i in range(n)])
        dst = (ctypes.c_double * n)()
        fn(src, dst, n)
        for i in range(n):
            got, want = dst[i], ref(src[i])
            assert abs(got - want) <= 1e-12, \
                "%s[%d] n=%d got=%.15f want=%.15f" % (op, i, n, got, want)
    print("  [PASS] %s batch8 (8/16/10/3 元素均匹配 libm)" % op)

print("=> SLEEF batch8 全部断言通过")
PY
