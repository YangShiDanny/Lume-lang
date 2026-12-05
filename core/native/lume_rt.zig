//! Lume 原生运行时（Zig 实现）
//!
//! 四个职责，全部通过扁平 C ABI 暴露给 Kotlin / MLIR JIT：
//!   1. FFI 一等公民：dlopen/dlsym 一次绑定，libffi 缓存 cif，热路径只做 ffi_call
//!   2. 数学：直接复用系统 libm（exact）与 LLVM 内建（fast），不重写算法
//!   3. 日志：zerolog 风格二进制事件进 SPSC 环，后台线程格式化并回调宿主
//!   4. GPU：按 CUDA -> oneAPI -> Vulkan 优先级运行期探测；统一 launch ABI
//!   5. 字符串：字符操作统一走 StringZilla（长度显式、运行时 SIMD dispatch），零拷贝零分配
//!
//! 系统没有 CUDA / oneAPI / Vulkan 也能正常工作，GPU 调用自动回落到 CPU kernel。

const std = @import("std");
const builtin = @import("builtin");

// ---------------------------------------------------------------- 公共 ABI 类型

pub const Status = enum(c_int) {
    ok = 0,
    bad_arg = 1,
    not_found = 2,
    unsupported = 3,
    internal = 4,
};

pub const ValueKind = enum(c_int) { void = 0, i64 = 1, f64 = 2, ptr = 3 };

pub const LogLevel = enum(c_int) { trace = 0, debug = 1, info = 2, warn = 3, err = 4 };

pub const Backend = enum(c_int) { none = 0, cuda = 1, oneapi = 2, vulkan = 3 };

pub const LumeValue = extern struct {
    kind: ValueKind,
    bits: u64,
};

pub const LogCallback = *const fn (
    level: c_int,
    target: [*]const u8,
    target_len: usize,
    message: [*]const u8,
    message_len: usize,
    user_data: ?*anyopaque,
) callconv(.c) void;

/// 结构化日志回调：额外带一段 TLV 字段序列（见 docs/runtime-abi.md §扩展面）。
/// 旧 LogCallback 仍然有效；两者同时注册时优先用这个扩展版本。
pub const LogCallbackEx = *const fn (
    level: c_int,
    target: [*]const u8,
    target_len: usize,
    message: [*]const u8,
    message_len: usize,
    fields: [*]const u8,
    fields_len: usize,
    user_data: ?*anyopaque,
) callconv(.c) void;

pub const KernelFn = *const fn (i64, i64, i64, i64) callconv(.c) i64;

// ---------------------------------------------------------------- libffi（不依赖头文件，手工声明 ABI）

const FfiType = extern struct {
    size: usize,
    alignment: u16,
    type_: u16,
    elements: ?[*]*FfiType,
};

const FfiCif = extern struct {
    abi: c_uint,
    nargs: c_uint,
    arg_types: [*]*FfiType,
    rtype: *FfiType,
    bytes: usize,
    flags: c_uint,
};

extern "c" fn ffi_prep_cif(cif: *FfiCif, abi: c_uint, nargs: c_uint, rtype: *FfiType, atypes: [*]*FfiType) c_int;
extern "c" fn ffi_call(cif: *FfiCif, fnptr: *const fn () callconv(.c) void, rvalue: ?*anyopaque, avalues: [*]?*anyopaque) void;
extern "c" var ffi_type_void: FfiType;
extern "c" var ffi_type_sint64: FfiType;
extern "c" var ffi_type_double: FfiType;
extern "c" var ffi_type_pointer: FfiType;

/// Linux x86-64: FFI_FIRST_ABI=1, FFI_UNIX64=2（即 FFI_DEFAULT_ABI）。
/// AArch64: FFI_SYSV=1。这里按构建目标选择。
const ffi_default_abi: c_uint = if (builtin.target.cpu.arch == .x86_64) 2 else 1;

// ---------------------------------------------------------------- libm（复用系统实现，不重写）

extern "c" fn sin(x: f64) f64;
extern "c" fn cos(x: f64) f64;
extern "c" fn exp(x: f64) f64;
extern "c" fn log(x: f64) f64;
extern "c" fn sqrt(x: f64) f64;
extern "c" fn pow(x: f64, y: f64) f64;
extern "c" fn tan(x: f64) f64;
extern "c" fn getenv(name: [*:0]const u8) ?[*:0]const u8;

// ---------------------------------------------------------------- SLEEF（C shim 动态加载）
// shim 负责 dlopen vendor 库、CPU 特性检测与 AVX-512/AVX2 分发；
// 缺库或无 SIMD 时它自身标量回落，因此这些 extern 始终安全可调用。
extern "c" fn lume_sleef_backend() [*:0]const u8;
extern "c" fn lume_sleef_ready() c_int;
extern "c" fn lume_sleef_selftest() c_int;
extern "c" fn lume_sleef_sin_batch8(src: [*]const f64, dst: [*]f64, n: c_int) void;
extern "c" fn lume_sleef_cos_batch8(src: [*]const f64, dst: [*]f64, n: c_int) void;
extern "c" fn lume_sleef_exp_batch8(src: [*]const f64, dst: [*]f64, n: c_int) void;
extern "c" fn lume_sleef_log_batch8(src: [*]const f64, dst: [*]f64, n: c_int) void;
extern "c" fn lume_sleef_sqrt_batch8(src: [*]const f64, dst: [*]f64, n: c_int) void;

/// C ABI 版本，必须与 ffi/headers/lume_abi.h 的 LUME_RT_ABI_VERSION 一致。
pub const abi_version: u32 = 1;

// ---------------------------------------------------------------- 全局状态

var allocator: std.mem.Allocator = std.heap.c_allocator;
var inited = false;
var last_error: [1024]u8 = undefined;
var last_error_len: usize = 0;

// ASCII 大小写转换的输出缓冲：字符串字面量在只读段，不能原地改。
// 4 个 buffer 轮换，避免同一表达式里连续两次转换互相覆盖（与 lume_rt_error 同样的非线程安全约定）。
var case_bufs: [4][4096]u8 = undefined;
var case_buf_round: usize = 0;

fn setError(comptime fmt: []const u8, args: anytype) void {
    const s = std.fmt.bufPrint(&last_error, fmt, args) catch "unknown error";
    last_error_len = s.len;
}

fn kindType(k: ValueKind) *FfiType {
    return switch (k) {
        .void => &ffi_type_void,
        .i64 => &ffi_type_sint64,
        .f64 => &ffi_type_double,
        .ptr => &ffi_type_pointer,
    };
}

// ---------------------------------------------------------------- FFI 绑定

const FnHandle = struct {
    fn_ptr: *anyopaque,
    cif: FfiCif,
    ret_kind: ValueKind,
    arg_kinds: [8]ValueKind,
    /// ffi_prep_cif 只保存指针，不拷贝类型数组；必须与 cif 同生命周期。
    arg_type_ptrs: [8]*FfiType,
    nargs: usize,
};

const LibHandle = struct {
    lib: std.DynLib,
};

export fn lume_rt_abi_version() u32 {
    return abi_version;
}

export fn lume_rt_init() c_int {
    if (inited) return @intFromEnum(Status.ok);
    inited = true;
    setError("", .{});
    logStart();
    strInit();
    gpuProbe();
    return @intFromEnum(Status.ok);
}

export fn lume_rt_shutdown() void {
    if (!inited) return;
    logStop();
    gpuRelease();
    inited = false;
}

export fn lume_rt_error() [*:0]const u8 {
    if (last_error_len == 0) return "ok";
    last_error[last_error_len] = 0;
    return @ptrCast(&last_error);
}

export fn lume_ffi_open(path: [*:0]const u8) ?*anyopaque {
    if (!inited) {
        setError("runtime not initialized", .{});
        return null;
    }
    const p = std.mem.span(path);
    const holder = allocator.create(LibHandle) catch {
        setError("out of memory opening {s}", .{p});
        return null;
    };
    holder.* = .{ .lib = std.DynLib.open(p) catch |e| {
        allocator.destroy(holder);
        setError("dlopen({s}) failed: {s}", .{ p, @errorName(e) });
        return null;
    } };
    return @ptrCast(holder);
}

export fn lume_ffi_sym(lib: ?*anyopaque, name: [*:0]const u8) ?*anyopaque {
    const holder: *LibHandle = @ptrCast(@alignCast(lib orelse {
        setError("null library handle", .{});
        return null;
    }));
    const n = std.mem.span(name);
    return holder.lib.lookup(*anyopaque, n) orelse {
        setError("dlsym({s}) failed", .{n});
        return null;
    };
}

/// 绑定一次，之后热路径只调 lume_ffi_call。签名最多 8 个参数。
export fn lume_ffi_bind(
    lib: ?*anyopaque,
    name: [*:0]const u8,
    ret: ValueKind,
    argc: usize,
    argv: [*]const ValueKind,
) ?*anyopaque {
    if (argc > 8) {
        setError("too many arguments: {d} (max 8)", .{argc});
        return null;
    }
    const fn_ptr = lume_ffi_sym(lib, name) orelse return null;
    const h = allocator.create(FnHandle) catch {
        setError("out of memory binding symbol", .{});
        return null;
    };
    h.* = .{
        .fn_ptr = fn_ptr,
        .cif = undefined,
        .ret_kind = ret,
        .arg_kinds = undefined,
        .arg_type_ptrs = undefined,
        .nargs = argc,
    };
    for (0..argc) |i| {
        h.arg_kinds[i] = argv[i];
        h.arg_type_ptrs[i] = kindType(argv[i]);
    }
    const rc = ffi_prep_cif(&h.cif, ffi_default_abi, @intCast(argc), kindType(ret), &h.arg_type_ptrs);
    if (rc != 0) {
        allocator.destroy(h);
        setError("ffi_prep_cif failed: {d}", .{rc});
        return null;
    }
    return @ptrCast(h);
}

export fn lume_ffi_call(handle: ?*anyopaque, args: [*]const LumeValue, ret: *LumeValue) c_int {
    const h: *FnHandle = @ptrCast(@alignCast(handle orelse {
        setError("null function handle", .{});
        return @intFromEnum(Status.bad_arg);
    }));
    if (h.nargs > 8) return @intFromEnum(Status.bad_arg);

    var slots: [8]u64 = undefined;
    var ptrs: [8]?*anyopaque = undefined;
    for (0..h.nargs) |i| {
        slots[i] = args[i].bits;
        ptrs[i] = @ptrCast(&slots[i]);
    }
    var ret_bits: u64 = 0;
    const fun: *const fn () callconv(.c) void = @ptrCast(h.fn_ptr);
    ffi_call(&h.cif, fun, if (h.ret_kind == .void) null else &ret_bits, &ptrs);
    ret.* = .{ .kind = h.ret_kind, .bits = ret_bits };
    return @intFromEnum(Status.ok);
}

export fn lume_ffi_close(lib: ?*anyopaque) void {
    const holder: *LibHandle = @ptrCast(@alignCast(lib orelse return));
    holder.lib.close();
    allocator.destroy(holder);
}

// ---------------------------------------------------------------- 数学分层（复用现成实现）

export fn lume_math_sin_exact(x: f64) f64 {
    return sin(x);
}
export fn lume_math_cos_exact(x: f64) f64 {
    return cos(x);
}
export fn lume_math_tan_exact(x: f64) f64 {
    return tan(x);
}
export fn lume_math_exp_exact(x: f64) f64 {
    return exp(x);
}
export fn lume_math_log_exact(x: f64) f64 {
    return log(x);
}
export fn lume_math_sqrt_exact(x: f64) f64 {
    return sqrt(x);
}
export fn lume_math_pow_exact(x: f64, y: f64) f64 {
    return pow(x, y);
}

/// fast 档走 LLVM 内建，允许编译器向量化；精度约 1 ULP。
export fn lume_math_sin_fast(x: f64) f64 {
    return @sin(x);
}
export fn lume_math_cos_fast(x: f64) f64 {
    return @cos(x);
}
export fn lume_math_exp_fast(x: f64) f64 {
    return @exp(x);
}
export fn lume_math_log_fast(x: f64) f64 {
    return @log(x);
}

/// 批量逐元素运算，显式 4 路向量，热路径零分配。
export fn lume_math_sin_batch(src: [*]const f64, dst: [*]f64, n: usize) void {
    var i: usize = 0;
    while (i + 4 <= n) : (i += 4) {
        const v: @Vector(4, f64) = .{ src[i], src[i + 1], src[i + 2], src[i + 3] };
        const r = @sin(v);
        dst[i] = r[0];
        dst[i + 1] = r[1];
        dst[i + 2] = r[2];
        dst[i + 3] = r[3];
    }
    while (i < n) : (i += 1) dst[i] = @sin(src[i]);
}

export fn lume_math_exp_batch(src: [*]const f64, dst: [*]f64, n: usize) void {
    var i: usize = 0;
    while (i + 4 <= n) : (i += 4) {
        const v: @Vector(4, f64) = .{ src[i], src[i + 1], src[i + 2], src[i + 3] };
        const r = @exp(v);
        dst[i] = r[0];
        dst[i + 1] = r[1];
        dst[i + 2] = r[2];
        dst[i + 3] = r[3];
    }
    while (i < n) : (i += 1) dst[i] = @exp(src[i]);
}

// ---------------------------------------------------------------- SLEEF batch8 ABI
/// 数学后端名："sleef-avx512" / "sleef-avx2" / "none"（--runtime-info 诊断用）。
export fn lume_math_backend() [*:0]const u8 {
    return lume_sleef_backend();
}
export fn lume_math_sleef_ready() c_int {
    return lume_sleef_ready();
}
/// 0 = 全部通过, 1 = 数值不符, 2 = 未加载库, 3 = CPU 无 SIMD。
export fn lume_math_sleef_selftest() c_int {
    return lume_sleef_selftest();
}

/// 8 路 f64 批量数学：SLEEF SIMD（AVX-512 优先，AVX2 次之），缺失时标量回落。
export fn lume_math_sin_batch8(src: [*]const f64, dst: [*]f64, n: usize) void {
    lume_sleef_sin_batch8(src, dst, @intCast(n));
}
export fn lume_math_cos_batch8(src: [*]const f64, dst: [*]f64, n: usize) void {
    lume_sleef_cos_batch8(src, dst, @intCast(n));
}
export fn lume_math_exp_batch8(src: [*]const f64, dst: [*]f64, n: usize) void {
    lume_sleef_exp_batch8(src, dst, @intCast(n));
}
export fn lume_math_log_batch8(src: [*]const f64, dst: [*]f64, n: usize) void {
    lume_sleef_log_batch8(src, dst, @intCast(n));
}
export fn lume_math_sqrt_batch8(src: [*]const f64, dst: [*]f64, n: usize) void {
    lume_sleef_sqrt_batch8(src, dst, @intCast(n));
}

// ---------------------------------------------------------------- 数组热路径（Zig SIMD）
//
// 与 linalg.generic 降级出的标量循环不同，这里直接发 Zig 的 4 路 i64 向量乘加，
// 让前端把长数组归约下沉到 runtime。调用方（emitter）用 memref 静态长度保证 a/b 各有 n 个元素。

/// 一维 i64 数组点积；4 路 SIMD 累加 + 尾部标量，零分配、无越界访问。
export fn lume_array_dot_i64(a: [*]const i64, b: [*]const i64, n: usize) i64 {
    var acc: @Vector(4, i64) = @splat(0);
    var i: usize = 0;
    while (i + 4 <= n) : (i += 4) {
        const va: @Vector(4, i64) = .{ a[i], a[i + 1], a[i + 2], a[i + 3] };
        const vb: @Vector(4, i64) = .{ b[i], b[i + 1], b[i + 2], b[i + 3] };
        acc += va * vb;
    }
    var total: i64 = @reduce(.Add, acc);
    while (i < n) : (i += 1) total += a[i] * b[i];
    return total;
}

/// 0 = 通过, 1 = 数值不符。7 个元素覆盖 4 路 SIMD + 3 个尾部标量。
export fn lume_array_dot_selftest() c_int {
    const a = [_]i64{ 1, 2, 3, 4, 5, 6, 7 };
    const b = [_]i64{ 2, 3, 4, 5, 6, 7, 8 };
    return if (lume_array_dot_i64(a[0..].ptr, b[0..].ptr, a.len) == 168) 0 else 1;
}

// ---------------------------------------------------------------- 字符串：StringZilla
//
// 算法全部来自 vendor/stringzilla（C 99，运行时按 CPU 能力 dispatch 到 AVX2/AVX-512/SWAR）。
// 这里只做 C ABI 适配：长度显式、不分配、不拷贝；找不到统一返回 -1。

const SzCapability = u64;
const SzBool = c_uint;
const SzOrdering = c_int;

extern "c" fn lume_sz_version_major() c_int;
extern "c" fn lume_sz_version_minor() c_int;
extern "c" fn lume_sz_version_patch() c_int;
extern "c" fn lume_sz_capabilities_enabled_cpu(caps: *SzCapability) c_int;
extern "c" fn lume_sz_find_best(
    haystack: [*]const u8, haystack_length: usize,
    needle: [*]const u8, needle_length: usize,
    match: *?[*]const u8, capabilities: SzCapability, stream: ?*anyopaque,
) c_int;
extern "c" fn lume_sz_rfind_best(
    haystack: [*]const u8, haystack_length: usize,
    needle: [*]const u8, needle_length: usize,
    match: *?[*]const u8, capabilities: SzCapability, stream: ?*anyopaque,
) c_int;
extern "c" fn lume_sz_find_byte_best(
    haystack: [*]const u8, haystack_length: usize,
    needle: [*]const u8, match: *?[*]const u8,
    capabilities: SzCapability, stream: ?*anyopaque,
) c_int;
extern "c" fn lume_sz_equal_best(
    a: [*]const u8, b: [*]const u8, length: usize,
    equal: *SzBool, capabilities: SzCapability, stream: ?*anyopaque,
) c_int;
extern "c" fn lume_sz_order_best(
    a: [*]const u8, a_length: usize, b: [*]const u8, b_length: usize,
    ordering: *SzOrdering, capabilities: SzCapability, stream: ?*anyopaque,
) c_int;
extern "c" fn lume_sz_hash_best(
    text: [*]const u8, length: usize, seed: u64,
    hash: *u64, capabilities: SzCapability, stream: ?*anyopaque,
) c_int;
extern "c" fn lume_sz_bytesum_best(
    text: [*]const u8, length: usize, checksum: *u64,
    capabilities: SzCapability, stream: ?*anyopaque,
) c_int;
extern "c" fn lume_sz_utf8_count_best(
    text: [*]const u8, length: usize, count: *usize,
    capabilities: SzCapability, stream: ?*anyopaque,
) c_int;
extern "c" fn lume_sz_utf8_graphemes_count_best(
    text: [*]const u8, length: usize, count: *usize,
    capabilities: SzCapability, stream: ?*anyopaque,
) c_int;
extern "c" fn lume_sz_utf8_wordbreaks_count_best(
    text: [*]const u8, length: usize, count: *usize,
    capabilities: SzCapability, stream: ?*anyopaque,
) c_int;
extern "c" fn lume_sz_utf8_sentences_count_best(
    text: [*]const u8, length: usize, count: *usize,
    capabilities: SzCapability, stream: ?*anyopaque,
) c_int;
extern "c" fn lume_sz_utf8_iequal_best(
    a: [*]const u8, a_length: usize, b: [*]const u8, b_length: usize,
    equal: *SzBool, capabilities: SzCapability, stream: ?*anyopaque,
) c_int;

var str_caps: SzCapability = 0;
var str_version_buf: [32]u8 = undefined;

fn strInit() void {
    _ = lume_sz_capabilities_enabled_cpu(&str_caps);
    // 没有编译进任何 SIMD kernel 时至少保留 serial 能力，dispatch 仍能工作。
    if (str_caps == 0) str_caps = 1;
}

inline fn strOk(status: c_int) bool {
    return status == 0;
}

fn strFindOffset(hay: [*]const u8, hay_len: usize, needle: [*]const u8, needle_len: usize, reverse: bool) i64 {
    if (needle_len == 0 or hay_len == 0 or needle_len > hay_len) return -1;
    var found: ?[*]const u8 = null;
    const status = if (reverse)
        lume_sz_rfind_best(hay, hay_len, needle, needle_len, &found, str_caps, null)
    else
        lume_sz_find_best(hay, hay_len, needle, needle_len, &found, str_caps, null);
    if (!strOk(status)) return -1;
    const p = found orelse return -1;
    return @intCast(@intFromPtr(p) - @intFromPtr(hay));
}

export fn lume_str_find(hay: [*]const u8, hay_len: usize, needle: [*]const u8, needle_len: usize) i64 {
    return strFindOffset(hay, hay_len, needle, needle_len, false);
}

export fn lume_str_rfind(hay: [*]const u8, hay_len: usize, needle: [*]const u8, needle_len: usize) i64 {
    return strFindOffset(hay, hay_len, needle, needle_len, true);
}

export fn lume_str_find_byte(hay: [*]const u8, hay_len: usize, byte: u8) i64 {
    var one = [_]u8{byte};
    var found: ?[*]const u8 = null;
    const status = lume_sz_find_byte_best(hay, hay_len, &one, &found, str_caps, null);
    if (!strOk(status)) return -1;
    const p = found orelse return -1;
    return @intCast(@intFromPtr(p) - @intFromPtr(hay));
}

/// 计数允许重叠：`aaa` 里 `aa` 出现 2 次。
export fn lume_str_count(hay: [*]const u8, hay_len: usize, needle: [*]const u8, needle_len: usize) i64 {
    if (needle_len == 0 or needle_len > hay_len) return 0;
    var count: i64 = 0;
    var offset: usize = 0;
    while (offset + needle_len <= hay_len) {
        const rest = hay[offset..hay_len];
        var found: ?[*]const u8 = null;
        const status = lume_sz_find_best(rest.ptr, rest.len, needle, needle_len, &found, str_caps, null);
        if (!strOk(status)) break;
        const p = found orelse break;
        count += 1;
        offset += (@intFromPtr(p) - @intFromPtr(rest.ptr)) + 1;
    }
    return count;
}

export fn lume_str_equal(a: [*]const u8, a_len: usize, b: [*]const u8, b_len: usize) c_int {
    if (a_len != b_len) return 0;
    if (a_len == 0) return 1;
    var equal: SzBool = 0;
    const status = lume_sz_equal_best(a, b, a_len, &equal, str_caps, null);
    return if (strOk(status) and equal != 0) 1 else 0;
}

/// Unicode 大小写无关比较：走 StringZilla uncased order（按 Unicode fold 逐码点比较）。
/// 长度可不同（如 "HELLO" vs "hello" 都是 5；"Ä" vs "ä" 字节数相同）；
/// ß↔SS 这类一对多折叠不改变长度，不在 uncased order 覆盖范围。
export fn lume_str_iequal(a: [*]const u8, a_len: usize, b: [*]const u8, b_len: usize) c_int {
    if (a_len == 0 and b_len == 0) return 1;
    if (a_len == 0 or b_len == 0) return 0;
    var equal: SzBool = 0;
    const status = lume_sz_utf8_iequal_best(a, a_len, b, b_len, &equal, str_caps, null);
    return if (strOk(status) and equal != 0) 1 else 0;
}

/// 前缀/后缀匹配：用 StringZilla equal 内核比较等长切片，短串长于长串时直接 false。
export fn lume_str_starts_with(text: [*]const u8, text_len: usize, prefix: [*]const u8, prefix_len: usize) c_int {
    if (prefix_len > text_len) return 0;
    if (prefix_len == 0) return 1;
    var equal: SzBool = 0;
    const status = lume_sz_equal_best(text, prefix, prefix_len, &equal, str_caps, null);
    return if (strOk(status) and equal != 0) 1 else 0;
}

export fn lume_str_ends_with(text: [*]const u8, text_len: usize, suffix: [*]const u8, suffix_len: usize) c_int {
    if (suffix_len > text_len) return 0;
    if (suffix_len == 0) return 1;
    var equal: SzBool = 0;
    const status = lume_sz_equal_best(text + (text_len - suffix_len), suffix, suffix_len, &equal, str_caps, null);
    return if (strOk(status) and equal != 0) 1 else 0;
}

export fn lume_str_compare(a: [*]const u8, a_len: usize, b: [*]const u8, b_len: usize) c_int {
    var order: SzOrdering = 0;
    const status = lume_sz_order_best(a, a_len, b, b_len, &order, str_caps, null);
    return if (strOk(status)) order else 0;
}

export fn lume_str_hash(text: [*]const u8, text_len: usize, seed: u64) u64 {
    var hash: u64 = 0;
    const status = lume_sz_hash_best(text, text_len, seed, &hash, str_caps, null);
    return if (strOk(status)) hash else 0;
}

export fn lume_str_bytesum(text: [*]const u8, text_len: usize) u64 {
    var sum: u64 = 0;
    const status = lume_sz_bytesum_best(text, text_len, &sum, str_caps, null);
    return if (strOk(status)) sum else 0;
}

/// 按 UTF-8 码点数计数，而不是字节数；非法字节也按单个码点计。
export fn lume_str_utf8_count(text: [*]const u8, text_len: usize) i64 {
    var count: usize = 0;
    const status = lume_sz_utf8_count_best(text, text_len, &count, str_caps, null);
    return if (strOk(status)) @intCast(count) else -1;
}

/// UAX #29 字素簇计数：组合序列（如 e + 组合重音）与 emoji 各算 1 个可见字符。
export fn lume_str_grapheme_count(text: [*]const u8, text_len: usize) i64 {
    if (text_len == 0) return 0;
    var count: usize = 0;
    const status = lume_sz_utf8_graphemes_count_best(text, text_len, &count, str_caps, null);
    return if (strOk(status)) @intCast(count) else -1;
}

/// UAX #29 词边界段数：空白也是一个段，所以 "hello world" = 3。
export fn lume_str_word_count(text: [*]const u8, text_len: usize) i64 {
    if (text_len == 0) return 0;
    var count: usize = 0;
    const status = lume_sz_utf8_wordbreaks_count_best(text, text_len, &count, str_caps, null);
    return if (strOk(status)) @intCast(count) else -1;
}

/// UAX #29 句子边界段数：按 StringZilla serial 内核计数，句末空白并入前一段。
export fn lume_str_sentence_count(text: [*]const u8, text_len: usize) i64 {
    if (text_len == 0) return 0;
    var count: usize = 0;
    const status = lume_sz_utf8_sentences_count_best(text, text_len, &count, str_caps, null);
    return if (strOk(status)) @intCast(count) else -1;
}

export fn lume_str_lower_ascii(buf: [*]u8, len: usize) void {
    for (buf[0..len]) |*c| {
        if (c.* >= 'A' and c.* <= 'Z') c.* += 32;
    }
}

export fn lume_str_upper_ascii(buf: [*]u8, len: usize) void {
    for (buf[0..len]) |*c| {
        if (c.* >= 'a' and c.* <= 'z') c.* -= 32;
    }
}

/// 大小写转换的公开入口：从输入拷贝 len 字节到轮换 buffer，原地转换后补 NUL 返回。
/// 输入是 NUL 结尾的 Lume 字符串；返回指针只在下一次转换（或 4 次后回绕）前有效。
fn caseConvert(src: [*]const u8, len: usize, to_upper: bool) [*:0]u8 {
    const slot = case_buf_round % case_bufs.len;
    case_buf_round += 1;
    const buf = &case_bufs[slot];
    const n = @min(len, buf.len - 1);
    @memcpy(buf[0..n], src[0..n]);
    buf[n] = 0;
    if (to_upper) {
        lume_str_upper_ascii(buf, n);
    } else {
        lume_str_lower_ascii(buf, n);
    }
    return @ptrCast(buf);
}

export fn lume_str_to_lower(src: [*]const u8, len: usize) [*:0]u8 {
    return caseConvert(src, len, false);
}

export fn lume_str_to_upper(src: [*]const u8, len: usize) [*:0]u8 {
    return caseConvert(src, len, true);
}

/// Lume 字符串都以 NUL 结尾；前端对非常量字符串用这个取长度。
extern "c" fn strlen(s: [*:0]const u8) usize;

export fn lume_str_len(s: [*:0]const u8) usize {
    return strlen(s);
}

export fn lume_str_caps() SzCapability {
    return str_caps;
}

export fn lume_str_version() [*:0]const u8 {
    const s = std.fmt.bufPrint(&str_version_buf, "{d}.{d}.{d}", .{
        lume_sz_version_major(), lume_sz_version_minor(), lume_sz_version_patch(),
    }) catch "?";
    str_version_buf[s.len] = 0;
    return @ptrCast(&str_version_buf);
}

// ---------------------------------------------------------------- 日志：SPSC 环 + 后台格式化

const LogEvent = struct {
    level: LogLevel,
    target_len: usize,
    msg_len: usize,
    fields_len: usize,
    target: [48]u8,
    msg: [256]u8,
    fields: [128]u8,
};

const ring_capacity = 1024;
var log_ring: [ring_capacity]LogEvent = undefined;
var log_head = std.atomic.Value(usize).init(0);
var log_tail = std.atomic.Value(usize).init(0);
var log_cb: ?LogCallback = null;
var log_cb_ex: ?LogCallbackEx = null;
var log_user: ?*anyopaque = null;
var log_thread: ?std.Thread = null;
var log_stop = std.atomic.Value(bool).init(false);
var log_dropped = std.atomic.Value(u64).init(0);
/// 生产者侧过滤统计：级别不够或采样未命中的事件数，与环满丢事件分开计数。
var log_filtered = std.atomic.Value(u64).init(0);
var log_min_level = std.atomic.Value(u32).init(0);
var log_sampling = std.atomic.Value(u32).init(1);
var log_seq = std.atomic.Value(u64).init(0);

const Timespec = extern struct { tv_sec: i64, tv_nsec: i64 };
extern "c" fn nanosleep(req: *const Timespec, rem: ?*Timespec) c_int;

fn logStart() void {
    if (log_thread != null) return;
    log_stop.store(false, .monotonic);
    log_thread = std.Thread.spawn(.{}, logConsumer, .{}) catch null;
}

fn logStop() void {
    if (log_thread == null) return;
    log_stop.store(true, .monotonic);
    log_thread.?.join();
    log_thread = null;
    logConsumerDrain();
}

export fn lume_log_set_callback(cb: ?LogCallback, user_data: ?*anyopaque) void {
    log_cb = cb;
    log_cb_ex = null;
    log_user = user_data;
}

/// 结构化日志回调（扩展面）。注册后优先于旧回调；传 null 恢复旧回调。
export fn lume_log_set_callback_ex(cb: ?LogCallbackEx, user_data: ?*anyopaque) void {
    log_cb_ex = cb;
    if (cb != null) log_cb = null;
    log_user = user_data;
}

/// 生产者侧级别过滤：0=TRACE .. 4=ERROR，超出范围钳制。
export fn lume_log_set_level(level: c_int) void {
    const v: u32 = if (level < 0) 0 else if (level > 4) 4 else @intCast(level);
    log_min_level.store(v, .monotonic);
}

/// 采样间隔：每 interval 条候选事件保留 1 条；<=1 表示全采。
export fn lume_log_set_sampling(interval: u32) void {
    log_sampling.store(if (interval == 0) 1 else interval, .monotonic);
}

export fn lume_log_filtered_count() u64 {
    return log_filtered.load(.monotonic);
}

/// 在生产者侧完成级别与采样判断，避免无谓事件占用 SPSC 环。
/// 采样计数只在通过级别判断后递增，保证 interval 语义与总日志量无关。
fn logAccepted(level: LogLevel) bool {
    if (@intFromEnum(level) < log_min_level.load(.monotonic)) {
        _ = log_filtered.fetchAdd(1, .monotonic);
        return false;
    }
    const interval = log_sampling.load(.monotonic);
    if (interval <= 1) return true;
    const seq = log_seq.fetchAdd(1, .monotonic);
    if (seq % interval != 0) {
        _ = log_filtered.fetchAdd(1, .monotonic);
        return false;
    }
    return true;
}

fn emitEventFields(level: LogLevel, target: []const u8, msg: []const u8, fields: []const u8) void {
    const h = log_head.load(.monotonic);
    if (h -% log_tail.load(.acquire) >= ring_capacity) {
        // 明确语义：环满时丢事件并计数，绝不阻塞生产者。
        _ = log_dropped.fetchAdd(1, .monotonic);
        return;
    }
    const ev = &log_ring[h % ring_capacity];
    ev.level = level;
    ev.target_len = @min(target.len, ev.target.len);
    ev.msg_len = @min(msg.len, ev.msg.len);
    ev.fields_len = @min(fields.len, ev.fields.len);
    @memcpy(ev.target[0..ev.target_len], target[0..ev.target_len]);
    @memcpy(ev.msg[0..ev.msg_len], msg[0..ev.msg_len]);
    @memcpy(ev.fields[0..ev.fields_len], fields[0..ev.fields_len]);
    log_head.store(h +% 1, .release);
}

/// 内部调用的无字段版本（GPU probe 等）。
fn emitEvent(level: LogLevel, target: []const u8, msg: []const u8) void {
    emitEventFields(level, target, msg, &.{});
}

/// 热路径只做 memcpy + 一次 release store，无格式化、无分配、无锁。
export fn lume_log(level: LogLevel, target: [*]const u8, target_len: usize, msg: [*]const u8, msg_len: usize) void {
    if (!logAccepted(level)) return;
    emitEvent(level, target[0..target_len], msg[0..msg_len]);
}

/// 结构化日志：fields 是 TLV 字节序列，格式见 docs/runtime-abi.md。
/// 宿主可用 LogFields（JVM）/ LogFields（native）构造；这里只做一次 memcpy。
export fn lume_log_structured(
    level: LogLevel,
    target: [*]const u8, target_len: usize,
    msg: [*]const u8, msg_len: usize,
    fields: [*]const u8, fields_len: usize,
) void {
    if (!logAccepted(level)) return;
    emitEventFields(level, target[0..target_len], msg[0..msg_len], fields[0..fields_len]);
}

export fn lume_log_dropped_count() u64 {
    return log_dropped.load(.monotonic);
}

fn readLe64(bytes: []const u8) u64 {
    var v: u64 = 0;
    for (0..8) |j| v |= @as(u64, bytes[j]) << @intCast(8 * j);
    return v;
}

/// 默认输出把 TLV 解析成 ` key=value` 追加在消息后；解析出错就停在出错处。
fn appendFields(buf: []u8, n: usize, fields: []const u8) usize {
    var used = n;
    var i: usize = 0;
    while (i < fields.len) {
        if (i + 2 > fields.len) break;
        const typ = fields[i];
        const key_len = fields[i + 1];
        i += 2;
        if (key_len == 0 or i + key_len > fields.len) break;
        const key = fields[i .. i + key_len];
        i += key_len;
        var piece: []const u8 = undefined;
        switch (typ) {
            0 => { // str: u16 LE 长度 + 字节
                if (i + 2 > fields.len) break;
                const val_len = @as(usize, fields[i]) | (@as(usize, fields[i + 1]) << 8);
                i += 2;
                if (i + val_len > fields.len) break;
                piece = std.fmt.bufPrint(buf[used..], " {s}={s}", .{ key, fields[i .. i + val_len] }) catch break;
                i += val_len;
            },
            1 => { // i64: 8 字节 LE
                if (i + 8 > fields.len) break;
                const v: i64 = @bitCast(readLe64(fields[i .. i + 8]));
                i += 8;
                piece = std.fmt.bufPrint(buf[used..], " {s}={d}", .{ key, v }) catch break;
            },
            2 => { // f64: 8 字节 LE 位模式
                if (i + 8 > fields.len) break;
                const v: f64 = @bitCast(readLe64(fields[i .. i + 8]));
                i += 8;
                piece = std.fmt.bufPrint(buf[used..], " {s}={d}", .{ key, v }) catch break;
            },
            3 => { // bool: 1 字节
                if (i + 1 > fields.len) break;
                const v = fields[i] != 0;
                i += 1;
                piece = std.fmt.bufPrint(buf[used..], " {s}={s}", .{ key, if (v) "true" else "false" }) catch break;
            },
            else => break,
        }
        used += piece.len;
    }
    return used;
}

fn logConsumerDrain() void {
    while (log_tail.load(.monotonic) != log_head.load(.acquire)) {
        const t = log_tail.load(.monotonic);
        const ev = &log_ring[t % ring_capacity];
        if (log_cb_ex) |cb| {
            cb(@intFromEnum(ev.level), &ev.target, ev.target_len, &ev.msg, ev.msg_len,
                &ev.fields, ev.fields_len, log_user);
        } else if (log_cb) |cb| {
            cb(@intFromEnum(ev.level), &ev.target, ev.target_len, &ev.msg, ev.msg_len, log_user);
        } else {
            var line: [1024]u8 = undefined;
            const names = [_][]const u8{ "TRACE", "DEBUG", "INFO", "WARN", "ERROR" };
            const head = std.fmt.bufPrint(&line, "[{s}] {s}: {s}", .{
                names[@intCast(@intFromEnum(ev.level))],
                ev.target[0..ev.target_len],
                ev.msg[0..ev.msg_len],
            }) catch "";
            const used = appendFields(&line, head.len, ev.fields[0..ev.fields_len]);
            std.debug.print("{s}\n", .{line[0..used]});
        }
        log_tail.store(t +% 1, .release);
    }
}

fn logConsumer() void {
    while (!log_stop.load(.monotonic)) {
        if (log_tail.load(.monotonic) == log_head.load(.acquire)) {
            const ts = Timespec{ .tv_sec = 0, .tv_nsec = 500_000 };
            _ = nanosleep(&ts, null); // 0.5ms
            continue;
        }
        logConsumerDrain();
    }
}

// ---------------------------------------------------------------- GPU：按 CUDA -> oneAPI -> Vulkan 探测

/// CUDA Driver API 函数表（阶段 1：只解析 launch 必需的最小集合）。
/// 每个字段都是 optional：解析失败的 symbol 保持 null，整个表 ready() 才走设备路径。
const CudaApi = struct {
    module_load_data: ?*const fn (*?*anyopaque, ?*const anyopaque) callconv(.c) c_int = null,
    module_get_function: ?*const fn (*?*anyopaque, ?*anyopaque, [*:0]const u8) callconv(.c) c_int = null,
    module_unload: ?*const fn (?*anyopaque) callconv(.c) c_int = null,
    mem_alloc: ?*const fn (*?*anyopaque, usize) callconv(.c) c_int = null,
    mem_free: ?*const fn (?*anyopaque) callconv(.c) c_int = null,
    memcpy_dtoh: ?*const fn (?*anyopaque, ?*anyopaque, usize) callconv(.c) c_int = null,
    launch_kernel: ?*const fn (
        ?*anyopaque, // CUfunction
        c_uint, c_uint, c_uint, // gridDim X/Y/Z
        c_uint, c_uint, c_uint, // blockDim X/Y/Z
        c_uint, // sharedMemBytes
        ?*anyopaque, // CUstream
        ?[*]?*anyopaque, // kernelParams (void**)
        ?*anyopaque, // extra
    ) callconv(.c) c_int = null,

    fn ready(self: *const CudaApi) bool {
        return self.module_load_data != null and
            self.module_get_function != null and
            self.module_unload != null and
            self.mem_alloc != null and
            self.mem_free != null and
            self.memcpy_dtoh != null and
            self.launch_kernel != null;
    }
};

const BackendInfo = struct {
    kind: Backend,
    name: []const u8,
    lib_name: []const u8,
    holder: ?*LibHandle = null,
    cuda_api: CudaApi = .{},
};

var gpu_backends: [3]BackendInfo = .{
    .{ .kind = .cuda, .name = "cuda", .lib_name = "libcuda.so.1" },
    .{ .kind = .oneapi, .name = "oneapi", .lib_name = "libze_loader.so.1" },
    .{ .kind = .vulkan, .name = "vulkan", .lib_name = "libvulkan.so.1" },
};
var gpu_available: [3]bool = .{ false, false, false };
var gpu_count: usize = 0;

fn probeBackend(i: usize) bool {
    const info = &gpu_backends[i];
    const holder = allocator.create(LibHandle) catch return false;
    holder.* = .{ .lib = std.DynLib.open(info.lib_name) catch return false };

    var ok = false;
    switch (info.kind) {
        .cuda => {
            // cuInit(0) -> CUDA_SUCCESS(0)
            if (holder.lib.lookup(*const fn (c_uint) callconv(.c) c_int, "cuInit")) |cuInit| {
                ok = cuInit(0) == 0;
            }
            if (!ok) {
                // 退而求其次：CuRuntime 的 cudaGetDeviceCount
                if (holder.lib.lookup(*const fn (*c_int) callconv(.c) c_int, "cuDeviceGetCount")) |f| {
                    var n: c_int = 0;
                    ok = f(&n) == 0;
                }
            }
            if (ok) {
                // 探测成功后再解析 launch 必需的最小函数表；缺任一符号都不算 ready，
                // launch 时会安全回落到 CPU。
                const api = &info.cuda_api;
                api.module_load_data = holder.lib.lookup(
                    *const fn (*?*anyopaque, ?*const anyopaque) callconv(.c) c_int,
                    "cuModuleLoadData",
                );
                api.module_get_function = holder.lib.lookup(
                    *const fn (*?*anyopaque, ?*anyopaque, [*:0]const u8) callconv(.c) c_int,
                    "cuModuleGetFunction",
                );
                api.module_unload = holder.lib.lookup(
                    *const fn (?*anyopaque) callconv(.c) c_int,
                    "cuModuleUnload",
                );
                api.mem_alloc = holder.lib.lookup(
                    *const fn (*?*anyopaque, usize) callconv(.c) c_int,
                    "cuMemAlloc",
                );
                api.mem_free = holder.lib.lookup(
                    *const fn (?*anyopaque) callconv(.c) c_int,
                    "cuMemFree",
                );
                api.memcpy_dtoh = holder.lib.lookup(
                    *const fn (?*anyopaque, ?*anyopaque, usize) callconv(.c) c_int,
                    "cuMemcpyDtoH",
                );
                api.launch_kernel = holder.lib.lookup(
                    *const fn (?*anyopaque, c_uint, c_uint, c_uint, c_uint, c_uint, c_uint,
                        c_uint, ?*anyopaque, ?[*]?*anyopaque, ?*anyopaque) callconv(.c) c_int,
                    "cuLaunchKernel",
                );
                if (!api.ready()) emitEvent(.warn, "lume.gpu", "cuda API table incomplete, will fall back");
            }
        },
        .oneapi => {
            // zeInit(0) -> ZE_RESULT_SUCCESS(0)
            if (holder.lib.lookup(*const fn (c_uint) callconv(.c) c_int, "zeInit")) |zeInit| {
                ok = zeInit(0) == 0;
            }
            if (!ok) ok = true; // Level Zero loader 存在即可作为 oneAPI 后端入口
        },
        .vulkan => {
            if (holder.lib.lookup(*const fn (*c_uint) callconv(.c) c_uint, "vkEnumerateInstanceVersion")) |f| {
                var version: c_uint = 0;
                ok = f(&version) == 0;
            }
            if (!ok) ok = true; // libvulkan.so 存在即视为可用
        },
        .none => {},
    }
    if (ok) {
        info.holder = holder;
        gpu_available[i] = true;
        gpu_count += 1;
    } else {
        holder.lib.close();
        allocator.destroy(holder);
    }
    return ok;
}

fn gpuDisabledByEnv() bool {
    const raw = getenv("LUME_GPU_DISABLE") orelse return false;
    const value = std.mem.span(raw);
    return std.ascii.eqlIgnoreCase(value, "all") or
        std.ascii.eqlIgnoreCase(value, "1") or
        std.ascii.eqlIgnoreCase(value, "true");
}

fn gpuProbe() void {
    gpu_count = 0;
    gpu_available = .{ false, false, false };
    if (!gpuDisabledByEnv()) {
        for (0..3) |i| _ = probeBackend(i);
    }
    emitEvent(.info, "lume.gpu", "backend probe complete");
}

fn gpuRelease() void {
    for (0..3) |i| {
        if (gpu_backends[i].holder) |h| {
            h.lib.close();
            allocator.destroy(h);
            gpu_backends[i].holder = null;
        }
    }
}

export fn lume_gpu_backend_count() c_int {
    return @intCast(gpu_count);
}

/// 第 index 个"可用"后端（按 CUDA -> oneAPI -> Vulkan 顺序），不是数组的第 index 项。
fn nthAvailable(index: c_int) ?usize {
    if (index < 0) return null;
    var seen: usize = 0;
    for (0..3) |i| {
        if (!gpu_available[i]) continue;
        if (seen == @as(usize, @intCast(index))) return i;
        seen += 1;
    }
    return null;
}

export fn lume_gpu_backend_kind(index: c_int) Backend {
    const i = nthAvailable(index) orelse return .none;
    return gpu_backends[i].kind;
}

export fn lume_gpu_backend_name(index: c_int) [*:0]const u8 {
    const i = nthAvailable(index) orelse return "none";
    return @ptrCast(gpu_backends[i].name.ptr);
}

/// 当前生效后端：严格按 CUDA -> oneAPI -> Vulkan 优先级。
export fn lume_gpu_active_backend() Backend {
    for (0..3) |i| if (gpu_available[i]) return gpu_backends[i].kind;
    return .none;
}

var kernels: ?std.StringHashMap(KernelFn) = null;
/// 阶段 1 的 PTX 注册表：key = kernel 名，value = NUL 结尾之前的 PTX 文本。
/// 只有注册了 PTX 且 CUDA API 表 ready 时才走设备路径，否则保持 CPU 回落语义。
var kernel_ptx: ?std.StringHashMap([]const u8) = null;

export fn lume_gpu_register_kernel(name: [*:0]const u8, fn_ptr: KernelFn) c_int {
    if (kernels == null) kernels = std.StringHashMap(KernelFn).init(allocator);
    kernels.?.put(std.mem.span(name), fn_ptr) catch return @intFromEnum(Status.internal);
    return @intFromEnum(Status.ok);
}

/// 注册设备侧 PTX。字符串会被复制，调用方释放缓冲区后仍然有效。
/// PTX 里的 .entry 名必须是 `lume_kernel`，签名固定为
///   (.param .u64 p_out, .param .u64 p_a0, .param .u64 p_a1,
///    .param .u64 p_a2, .param .u64 p_a3)
/// kernel 把结果写入 p_out 指向的 64 位槽（阶段 3 会扩展成 buffer 参数）。
export fn lume_gpu_register_kernel_ptx(name: [*:0]const u8, ptx: [*:0]const u8) c_int {
    if (kernel_ptx == null) kernel_ptx = std.StringHashMap([]const u8).init(allocator);
    const n = allocator.dupe(u8, std.mem.span(name)) catch return @intFromEnum(Status.internal);
    const p = allocator.dupe(u8, std.mem.span(ptx)) catch return @intFromEnum(Status.internal);
    kernel_ptx.?.put(n, p) catch return @intFromEnum(Status.internal);
    return @intFromEnum(Status.ok);
}

/// 诊断用：已注册的 PTX kernel 数（沙箱无 GPU 也能验证注册链路）。
export fn lume_gpu_ptx_kernel_count() c_int {
    if (kernel_ptx) |t| return @intCast(t.count());
    return 0;
}

/// 诊断用：index=0 表示 CUDA 函数表是否完整解析。
export fn lume_gpu_api_ready(index: c_int) c_int {
    if (index != 0) return 0;
    return if (gpu_backends[0].cuda_api.ready()) 1 else 0;
}

fn gpuActiveIndex() ?usize {
    for (0..3) |i| if (gpu_available[i]) return i;
    return null;
}

/// 用固定 PTX 模板打通 CUDA 链路：加载 PTX -> 取 kernel -> 分配输出槽 ->
/// cuLaunchKernel -> 读回结果。任何一步失败返回 null，由调用方回落 CPU。
fn launchCuda(api: *const CudaApi, ptx: []const u8, grid: i64, args: [4]i64) ?i64 {
    if (!api.ready()) return null;

    // cuModuleLoadData 接受 PTX 文本；CUDA Driver 自己 JIT，不需要 ptxas。
    const image = allocator.alloc(u8, ptx.len + 1) catch return null;
    defer allocator.free(image);
    @memcpy(image[0..ptx.len], ptx);
    image[ptx.len] = 0;

    var module: ?*anyopaque = null;
    if (api.module_load_data.?(&module, @ptrCast(image.ptr)) != 0) return null;
    defer _ = api.module_unload.?(module);

    var func: ?*anyopaque = null;
    if (api.module_get_function.?(&func, module, "lume_kernel") != 0) return null;

    var out_dev: ?*anyopaque = null;
    if (api.mem_alloc.?(&out_dev, 8) != 0) return null;
    defer _ = api.mem_free.?(out_dev);

    var vals = [4]u64{
        @bitCast(args[0]), @bitCast(args[1]), @bitCast(args[2]), @bitCast(args[3]),
    };
    // kernelParams 的每个元素都是「指向参数值的指针」；第一个参数指向输出槽的
    // device 指针，其余指向标量值。PTX 侧用 ld.param 读取。
    var params = [5]?*anyopaque{
        @ptrCast(&out_dev),
        @ptrCast(&vals[0]), @ptrCast(&vals[1]), @ptrCast(&vals[2]), @ptrCast(&vals[3]),
    };
    const param_ptr: [*]?*anyopaque = @ptrCast(&params);
    const g: c_uint = if (grid > 0 and grid <= 0xFFFFFFFF) @intCast(grid) else 1;
    if (api.launch_kernel.?(func, g, 1, 1, 1, 1, 1, 0, null, param_ptr, null) != 0) return null;

    var result: u64 = 0;
    if (api.memcpy_dtoh.?(@ptrCast(&result), out_dev, 8) != 0) return null;
    return @bitCast(result);
}

/// 自检 PTX：result = a0 + a1 + a2 + a3，用于在没有真 kernel 时验证链路。
const SELFTEST_PTX =
    \\.version 8.0
    \\.target sm_80
    \\.address_size 64
    \\
    \\.visible .entry lume_kernel(
    \\    .param .u64 p_out,
    \\    .param .u64 p_a0,
    \\    .param .u64 p_a1,
    \\    .param .u64 p_a2,
    \\    .param .u64 p_a3
    \\)
    \\{
    \\    .reg .u64 %r<4>;
    \\    ld.param.u64 %r0, [p_out];
    \\    ld.param.u64 %r1, [p_a0];
    \\    ld.param.u64 %r2, [p_a1];
    \\    ld.param.u64 %r3, [p_a2];
    \\    add.u64 %r1, %r1, %r2;
    \\    add.u64 %r1, %r1, %r3;
    \\    ld.param.u64 %r2, [p_a3];
    \\    add.u64 %r1, %r1, %r2;
    \\    st.global.u64 [%r0], %r1;
    \\    ret;
    \\}
;

/// 设备链路自检：10+20+30+40 应得 100。无 CUDA / 函数表不全返回 unsupported。
export fn lume_gpu_selftest() c_int {
    const i = gpuActiveIndex() orelse return @intFromEnum(Status.unsupported);
    if (gpu_backends[i].kind != .cuda) return @intFromEnum(Status.unsupported);
    const api = &gpu_backends[i].cuda_api;
    if (!api.ready()) return @intFromEnum(Status.unsupported);
    const r = launchCuda(api, SELFTEST_PTX, 1, .{ 10, 20, 30, 40 }) orelse {
        setError("cuda selftest launch failed", .{});
        return @intFromEnum(Status.internal);
    };
    return if (r == 100) @intFromEnum(Status.ok) else @intFromEnum(Status.internal);
}

/// 统一的 GPU 运算入口：后端无关的语法最终都落到这里。
/// 阶段 1 分发规则：注册了 PTX 且当前 CUDA API ready -> 真设备 launch；
/// 其余情况（含 Vulkan/oneAPI、未注册 PTX、launch 失败）一律 CPU 回落。
export fn lume_gpu_launch_i64(name: [*:0]const u8, grid: i64, a0: i64, a1: i64, a2: i64, a3: i64) i64 {
    const n = std.mem.span(name);
    const fn_ptr = if (kernels) |k| k.get(n) orelse {
        setError("kernel not registered: {s}", .{n});
        return 0;
    } else {
        setError("kernel not registered: {s}", .{n});
        return 0;
    };

    // 只有 CUDA 真正 ready 且该 kernel 注册过 PTX 才尝试设备路径。
    if (gpu_backends[0].holder != null and gpu_backends[0].cuda_api.ready()) {
        if (kernel_ptx) |table| {
            if (table.get(n)) |ptx| {
                if (launchCuda(&gpu_backends[0].cuda_api, ptx, grid, .{ a0, a1, a2, a3 })) |r| {
                    emitEvent(.debug, "lume.gpu", "CUDA device launch");
                    return r;
                }
                emitEvent(.warn, "lume.gpu", "CUDA launch failed, CPU fallback");
                setError("CUDA launch failed for {s}, CPU fallback", .{n});
            }
        }
    }

    const backend = lume_gpu_active_backend();
    if (backend == .none) {
        emitEvent(.debug, "lume.gpu", "no GPU backend, CPU fallback");
    } else {
        emitEvent(.debug, "lume.gpu", "no device PTX, CPU fallback");
    }
    return fn_ptr(a0, a1, a2, a3);
}
