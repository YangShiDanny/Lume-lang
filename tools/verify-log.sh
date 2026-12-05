#!/usr/bin/env bash
# zerolog 结构化日志验收：TLV 字段、生产者侧级别/采样过滤、旧回调兼容。
# 直接对 Zig runtime 做 ctypes 黑盒测试，避免依赖 CLI 的日志宿主实现。
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BASE="${LUME_BASE:-$HOME/WorkBuddy/tmp/LumeLang}"
RT="$BASE/lume-native/liblume_rt.so"
if [ ! -s "$RT" ]; then
    echo "缺少 $RT，请先运行 tools/setup-mlir.sh" >&2
    exit 2
fi
export LD_LIBRARY_PATH="$(dirname "$RT"):${LD_LIBRARY_PATH:-}"

env -u PYTHONPATH /usr/bin/python3 - "$RT" <<'PY'
import ctypes, struct, sys, time

lib = ctypes.CDLL(sys.argv[1])

CHAR = ctypes.POINTER(ctypes.c_char)
U8 = ctypes.POINTER(ctypes.c_uint8)
LOG_EX = ctypes.CFUNCTYPE(None, ctypes.c_int32, CHAR, ctypes.c_size_t, CHAR, ctypes.c_size_t,
                          U8, ctypes.c_size_t, ctypes.c_void_p)
LOG_OLD = ctypes.CFUNCTYPE(None, ctypes.c_int32, CHAR, ctypes.c_size_t, CHAR, ctypes.c_size_t,
                           ctypes.c_void_p)

lib.lume_rt_init.restype = ctypes.c_int32
lib.lume_log_set_callback_ex.argtypes = [LOG_EX, ctypes.c_void_p]
lib.lume_log_set_callback.argtypes = [LOG_OLD, ctypes.c_void_p]
lib.lume_log.argtypes = [ctypes.c_int32, CHAR, ctypes.c_size_t, CHAR, ctypes.c_size_t]
lib.lume_log_structured.argtypes = [ctypes.c_int32, CHAR, ctypes.c_size_t, CHAR, ctypes.c_size_t,
                                    U8, ctypes.c_size_t]
lib.lume_log_dropped_count.restype = ctypes.c_uint64
lib.lume_log_filtered_count.restype = ctypes.c_uint64
lib.lume_log_set_level.argtypes = [ctypes.c_int32]
lib.lume_log_set_sampling.argtypes = [ctypes.c_uint32]

passed, failed = 0, 0
def check(name, ok, detail=""):
    global passed, failed
    if ok:
        print(f"  [PASS] {name}")
        passed += 1
    else:
        print(f"  [FAIL] {name} {detail}")
        failed += 1

def encode(fields):
    out = bytearray()
    for typ, key, value in fields:
        kb = key.encode()
        out += bytes([typ, len(kb)]) + kb
        if typ == 0:
            vb = value.encode()
            out += bytes([len(vb) & 0xFF, (len(vb) >> 8) & 0xFF]) + vb
        elif typ == 1:
            out += struct.pack('<q', value)
        elif typ == 2:
            out += struct.pack('<d', value)
        elif typ == 3:
            out += bytes([1 if value else 0])
    return bytes(out)

def decode(buf):
    result, i = {}, 0
    while i < len(buf):
        typ, klen = buf[i], buf[i + 1]; i += 2
        key = buf[i:i + klen].decode(); i += klen
        if typ == 0:
            n = buf[i] | (buf[i + 1] << 8); i += 2
            result[key] = buf[i:i + n].decode(); i += n
        elif typ == 1:
            result[key] = struct.unpack_from('<q', buf, i)[0]; i += 8
        elif typ == 2:
            result[key] = struct.unpack_from('<d', buf, i)[0]; i += 8
        elif typ == 3:
            result[key] = bool(buf[i]); i += 1
        else:
            break
    return result

events = []
keepalive = []
def on_log_ex(level, target, tlen, msg, mlen, fields, flen, user):
    events.append((level, ctypes.string_at(target, tlen).decode(),
                   ctypes.string_at(msg, mlen).decode(),
                   ctypes.string_at(fields, flen) if flen else b''))

def on_log_old(level, target, tlen, msg, mlen, user):
    events.append((level, ctypes.string_at(target, tlen).decode(),
                   ctypes.string_at(msg, mlen).decode(), None))

def emit(level, message, fields=None):
    msg = message.encode()
    buf = encode(fields) if fields else b''
    bmsg = ctypes.create_string_buffer(msg)
    if fields:
        bfields = (ctypes.c_uint8 * max(1, len(buf))).from_buffer_copy(buf.ljust(max(1, len(buf)), b'\0'))
        lib.lume_log_structured(level, bmsg, len(msg), bmsg, len(msg), bfields, len(buf))
    else:
        lib.lume_log(level, bmsg, len(msg), bmsg, len(msg))

def wait_for(n, timeout=2.0):
    deadline = time.time() + timeout
    while len(events) < n and time.time() < deadline:
        time.sleep(0.005)
    return events[n - 1] if len(events) >= n else None

def settle():
    # lume_rt_init() 的 GPU probe 日志在注册回调前就已进环，消费者线程可能稍后才送达。
    time.sleep(0.1)
    events.clear()

assert lib.lume_rt_init() == 0
cb_ex = LOG_EX(on_log_ex)
cb_old = LOG_OLD(on_log_old)
keepalive += [cb_ex, cb_old]
lib.lume_log_set_level(0)
lib.lume_log_set_sampling(1)
lib.lume_log_set_callback_ex(cb_ex, None)
settle()

# 1. 四类字段的 TLV 往返
fields = [('name', 'lume'), ('count', 42), ('ratio', 0.5), ('ok', True)]
typed = [(0, fields[0][0], fields[0][1]), (1, fields[1][0], fields[1][1]),
         (2, fields[2][0], fields[2][1]), (3, fields[3][0], fields[3][1])]
emit(2, 'structured', typed)
ev = wait_for(1)
check('结构化字段 TLV 往返', ev is not None and decode(ev[3]) == dict(fields),
      f'got={decode(ev[3]) if ev else None}')

# 2. 生产者侧级别过滤
before = lib.lume_log_filtered_count()
lib.lume_log_set_level(3)
start = len(events)
for level in (0, 2, 3):
    emit(level, f'level-{level}')
wait_for(start + 3)
time.sleep(0.05)
levels = [e[0] for e in events[start:start + 3]]
check('级别过滤只放行 WARN 以上', levels == [3], f'levels={levels}')
check('过滤计数递增', lib.lume_log_filtered_count() - before >= 2,
      f'delta={lib.lume_log_filtered_count() - before}')

# 3. 采样：每 3 条候选保留 1 条
lib.lume_log_set_level(0)
lib.lume_log_set_sampling(3)
start = len(events)
for i in range(9):
    emit(2, f'sample-{i}')
wait_for(start + 3)
time.sleep(0.05)
sampled = [e[2] for e in events[start:start + 3]]
check('采样间隔 3 -> 9 条保留 3 条', len(events) - start == 3,
      f'kept={len(events) - start}')
check('采样命中位置正确', sampled == ['sample-0', 'sample-3', 'sample-6'], f'got={sampled}')

# 4. 旧回调兼容（注册旧回调会清除扩展回调）
lib.lume_log_set_sampling(1)
lib.lume_log_set_callback(cb_old, None)
settle()
start = len(events)
emit(2, 'legacy')
ev = wait_for(start + 1)
check('旧回调保持兼容', ev is not None and ev[2] == 'legacy' and ev[3] is None,
      f'got={ev}')

print(f'\n结构化日志验收: {passed} passed, {failed} failed')
sys.exit(1 if failed else 0)
PY
