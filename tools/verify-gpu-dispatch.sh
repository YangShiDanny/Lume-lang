#!/usr/bin/env bash
# GPU 阶段 1 验证：PTX 注册表 / CUDA 函数表 / 设备自检 / CPU 回落。
# 沙箱无 CUDA 时只验证注册与回落（selftest=3 unsupported）；有 CUDA 的机器可验证真 launch。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BASE="$HOME/WorkBuddy/tmp/LumeLang"
RT="$BASE/lume-native/liblume_rt.so"

if [ ! -s "$RT" ]; then
    echo "缺少运行时 $RT，请先运行 bash tools/setup-mlir.sh" >&2
    exit 1
fi

# PATH 里的托管 Python 带 shim 污染；用系统 Python 并清掉 PYTHONPATH。
env -u PYTHONPATH /usr/bin/python3 - "$RT" <<'PY'
import ctypes
import sys

rt = ctypes.CDLL(sys.argv[1])

rt.lume_rt_init.restype = ctypes.c_int
rt.lume_gpu_ptx_kernel_count.restype = ctypes.c_int
rt.lume_gpu_api_ready.argtypes = [ctypes.c_int]
rt.lume_gpu_api_ready.restype = ctypes.c_int
rt.lume_gpu_selftest.restype = ctypes.c_int
rt.lume_gpu_register_kernel_ptx.argtypes = [ctypes.c_char_p, ctypes.c_char_p]
rt.lume_gpu_register_kernel_ptx.restype = ctypes.c_int
rt.lume_gpu_active_backend.restype = ctypes.c_int
rt.lume_gpu_register_kernel.argtypes = [ctypes.c_char_p, ctypes.c_void_p]
rt.lume_gpu_register_kernel.restype = ctypes.c_int
rt.lume_gpu_launch_i64.argtypes = [ctypes.c_char_p, ctypes.c_int64] + [ctypes.c_int64] * 4
rt.lume_gpu_launch_i64.restype = ctypes.c_int64

assert rt.lume_rt_init() == 0, "lume_rt_init 失败"

# (a) 初始 PTX 表为空
n0 = rt.lume_gpu_ptx_kernel_count()
assert n0 == 0, f"初始 PTX kernel 数应为 0，实际 {n0}"
print(f"   [PASS] 初始 PTX 表为空 ({n0})")

# (b) 注册 PTX（固定 entry 名 lume_kernel，结果写 p_out）
PTX = b""".version 8.0
.target sm_80
.address_size 64
.visible .entry lume_kernel(
    .param .u64 p_out,
    .param .u64 p_a0,
    .param .u64 p_a1,
    .param .u64 p_a2,
    .param .u64 p_a3
)
{
    .reg .u64 %r<2>;
    ld.param.u64 %r0, [p_out];
    ld.param.u64 %r1, [p_a0];
    st.global.u64 [%r0], %r1;
    ret;
}
"""
assert rt.lume_gpu_register_kernel_ptx(b"probe_kernel", PTX) == 0, "PTX 注册失败"
n1 = rt.lume_gpu_ptx_kernel_count()
assert n1 == 1, f"注册后 PTX kernel 数应为 1，实际 {n1}"
assert rt.lume_gpu_register_kernel_ptx(b"probe_kernel", PTX) == 0, "重复注册应覆盖成功"
assert rt.lume_gpu_ptx_kernel_count() == 1, "重复注册不应增加条目数"
print("   [PASS] PTX 注册/覆盖/计数 (1)")

# (c) CUDA 函数表状态 + 设备自检
ready = rt.lume_gpu_api_ready(0)
assert ready in (0, 1), f"cuda api_ready 应为 0/1，实际 {ready}"
selftest = rt.lume_gpu_selftest()
assert selftest in (0, 3, 4), f"cuda selftest 返回值异常: {selftest}"
print(f"   [PASS] CUDA 函数表诊断 (ready={ready}, selftest={selftest})")

# (d) 未注册 PTX 的 kernel 必须走 CPU 回落（保持既有语义）
KernelFn = ctypes.CFUNCTYPE(ctypes.c_int64, ctypes.c_int64, ctypes.c_int64,
                            ctypes.c_int64, ctypes.c_int64)

def scale(x, k, _a2, _a3):
    return x * k

cb = KernelFn(scale)
assert rt.lume_gpu_register_kernel(b"scale", ctypes.cast(cb, ctypes.c_void_p)) == 0
r = rt.lume_gpu_launch_i64(b"scale", 1, 7, 6, 0, 0)
assert r == 42, f"CPU 回落结果应为 42，实际 {r}"
print(f"   [PASS] 未注册 PTX 时 CPU 回落 (scale(7,6)=42)")
print("GPU dispatch 阶段 1 全部通过")
PY
