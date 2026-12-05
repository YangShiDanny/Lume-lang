package lume.frontend

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.nio.charset.StandardCharsets

/** 原生运行时绑定异常。 */
class LumeRtException(message: String) : Exception(message)

private const val LUME_RT_ABI_VERSION = 1

/** GPU 后端，优先级严格为 CUDA > oneAPI > Vulkan。 */
enum class GpuBackend(val label: String, val code: Int) {
    NONE("none", 0),
    CUDA("cuda", 1),
    ONEAPI("oneapi", 2),
    VULKAN("vulkan", 3);

    companion object {
        fun of(code: Int): GpuBackend = entries.firstOrNull { it.code == code } ?: NONE
    }
}

/** 日志事件（已从后台线程完成格式化回调）。 */
data class LogEvent(
    val level: Int,
    val target: String,
    val message: String,
    val fields: Map<String, LogFields.Value> = emptyMap(),
)

/** 一层薄封装的 FFI 值，bits 对 f64 是 doubleToRawLongBits，对 ptr 是地址。 */
data class RtValue(val kind: Int, val bits: Long) {
    companion object {
        fun i64(v: Long) = RtValue(1, v)
        fun f64(v: Double) = RtValue(2, java.lang.Double.doubleToRawLongBits(v))
        fun ptr(v: MemorySegment) = RtValue(3, v.address())
    }
}

/** Kotlin 侧日志接收器，默认打印到 stderr，可由宿主替换。 */
object LumeLogSink {
    @Volatile
    var handler: ((LogEvent) -> Unit)? = null

    @JvmStatic
    fun onLog(level: Int, target: MemorySegment, targetLen: Long,
              message: MemorySegment, messageLen: Long, userData: MemorySegment) {
        val t = String(target.reinterpret(targetLen).toArray(ValueLayout.JAVA_BYTE), StandardCharsets.UTF_8)
        val m = String(message.reinterpret(messageLen).toArray(ValueLayout.JAVA_BYTE), StandardCharsets.UTF_8)
        val event = LogEvent(level, t, m)
        handler?.invoke(event) ?: System.err.println("[${levelName(level)}] $t: $m")
    }

    /** 结构化日志回调：解析 TLV 字段后填充 LogEvent.fields。 */
    @JvmStatic
    fun onLogEx(level: Int, target: MemorySegment, targetLen: Long,
                message: MemorySegment, messageLen: Long,
                fields: MemorySegment, fieldsLen: Long, userData: MemorySegment) {
        val t = String(target.reinterpret(targetLen).toArray(ValueLayout.JAVA_BYTE), StandardCharsets.UTF_8)
        val m = String(message.reinterpret(messageLen).toArray(ValueLayout.JAVA_BYTE), StandardCharsets.UTF_8)
        val parsed = if (fieldsLen == 0L || fields == MemorySegment.NULL) {
            emptyMap()
        } else {
            LogFields.parse(fields.reinterpret(fieldsLen).toArray(ValueLayout.JAVA_BYTE))
        }
        val event = LogEvent(level, t, m, parsed)
        handler?.invoke(event) ?: System.err.println(
            "[${levelName(level)}] $t: $m" + parsed.entries.joinToString("") { " ${it.key}=${it.value}" }
        )
    }

    private fun levelName(level: Int) = when (level) {
        0 -> "TRACE"
        1 -> "DEBUG"
        2 -> "INFO"
        3 -> "WARN"
        4 -> "ERROR"
        else -> "?"
    }
}

/**
 * Zig 原生运行时的 Panama FFI 绑定。
 *
 * 对应 core/native/lume_rt.zig / ffi/headers/lume_abi.h。
 * 所有调用都在 confined arena 内完成，关闭时自动释放。
 */
class LumeRt(val libraryPath: String) : AutoCloseable {

    companion object {
        private val PTR = ValueLayout.ADDRESS
        private val LONG = ValueLayout.JAVA_LONG
        private val INT = ValueLayout.JAVA_INT
        private val DOUBLE = ValueLayout.JAVA_DOUBLE
        private val VOID_PTR = ValueLayout.ADDRESS
    }

    private val arena: Arena = Arena.ofConfined()
    private val linker: Linker = Linker.nativeLinker()
    private val lookup: SymbolLookup = SymbolLookup.libraryLookup(libraryPath, arena)
    private val logStub: MemorySegment
    private val logStubEx: MemorySegment?

    private val rtAbiVersion: MethodHandle
    private val rtInit: MethodHandle
    private val rtShutdown: MethodHandle
    private val rtError: MethodHandle
    private val ffiOpen: MethodHandle
    private val ffiSym: MethodHandle
    private val ffiBind: MethodHandle
    private val ffiCall: MethodHandle
    private val ffiClose: MethodHandle
    private val logSet: MethodHandle
    private val logSetEx: MethodHandle?
    private val logEmit: MethodHandle
    private val logStructured: MethodHandle?
    private val logDropped: MethodHandle
    private val logFiltered: MethodHandle?
    private val logSetLevel: MethodHandle?
    private val logSetSampling: MethodHandle?
    private val gpuCount: MethodHandle
    private val gpuKind: MethodHandle
    private val gpuName: MethodHandle
    private val gpuActive: MethodHandle
    private val gpuRegister: MethodHandle
    private val gpuLaunch: MethodHandle
    // 阶段 1 新增的 GPU dispatch 诊断 API：旧版 runtime 没有这些符号时保持 null，
    // 避免启动即失败（CI 上可能复用预编译的 .so）。
    private val gpuPtxCount: MethodHandle?
    private val gpuApiReady: MethodHandle?
    private val gpuSelftest: MethodHandle?
    private val gpuRegisterPtx: MethodHandle?
    private val strFind: MethodHandle
    private val strRfind: MethodHandle
    private val strCount: MethodHandle
    private val strEqual: MethodHandle
    private val strCompare: MethodHandle
    private val strHash: MethodHandle
    private val strBytesum: MethodHandle
    private val strUtf8Count: MethodHandle
    private val strCaps: MethodHandle
    private val strVersion: MethodHandle
    private val mathFn = HashMap<String, MethodHandle>()
    private val mathBackendHandle: MethodHandle?
    private val mathSleefReady: MethodHandle?
    private val mathSleefSelftest: MethodHandle?
    private val mathBatchFns = HashMap<String, MethodHandle>()
    // 数组热路径（Zig SIMD）为可选扩展面：旧 runtime 缺符号时不阻塞启动。
    private val arrayDot: MethodHandle?
    private val arrayDotSelftest: MethodHandle?

    init {
        rtAbiVersion = down("lume_rt_abi_version", INT)
        rtInit = down("lume_rt_init", INT)
        rtShutdown = down("lume_rt_shutdown", null)
        rtError = down("lume_rt_error", PTR)
        ffiOpen = down("lume_ffi_open", PTR, PTR)
        ffiSym = down("lume_ffi_sym", PTR, PTR, PTR)
        ffiBind = down("lume_ffi_bind", PTR, PTR, PTR, INT, LONG, PTR)
        ffiCall = down("lume_ffi_call", INT, PTR, PTR, PTR)
        ffiClose = down("lume_ffi_close", null, PTR)
        logSet = down("lume_log_set_callback", null, PTR, PTR)
        logSetEx = downOptionalVoid("lume_log_set_callback_ex", PTR, PTR)
        logEmit = down("lume_log", null, INT, PTR, LONG, PTR, LONG)
        logStructured = downOptionalVoid("lume_log_structured", INT, PTR, LONG, PTR, LONG, PTR, LONG)
        logDropped = down("lume_log_dropped_count", LONG)
        logFiltered = downOptional("lume_log_filtered_count", LONG)
        logSetLevel = downOptionalVoid("lume_log_set_level", INT)
        logSetSampling = downOptionalVoid("lume_log_set_sampling", INT)
        gpuCount = down("lume_gpu_backend_count", INT)
        gpuKind = down("lume_gpu_backend_kind", INT, INT)
        gpuName = down("lume_gpu_backend_name", PTR, INT)
        gpuActive = down("lume_gpu_active_backend", INT)
        gpuRegister = down("lume_gpu_register_kernel", INT, PTR, PTR)
        gpuLaunch = down("lume_gpu_launch_i64", LONG, PTR, LONG, LONG, LONG, LONG, LONG)
        gpuPtxCount = downOptional("lume_gpu_ptx_kernel_count", INT)
        gpuApiReady = downOptional("lume_gpu_api_ready", INT, INT)
        gpuSelftest = downOptional("lume_gpu_selftest", INT)
        gpuRegisterPtx = downOptional("lume_gpu_register_kernel_ptx", INT, PTR, PTR)
        strFind = down("lume_str_find", LONG, PTR, LONG, PTR, LONG)
        strRfind = down("lume_str_rfind", LONG, PTR, LONG, PTR, LONG)
        strCount = down("lume_str_count", LONG, PTR, LONG, PTR, LONG)
        strEqual = down("lume_str_equal", INT, PTR, LONG, PTR, LONG)
        strCompare = down("lume_str_compare", INT, PTR, LONG, PTR, LONG)
        strHash = down("lume_str_hash", LONG, PTR, LONG, LONG)
        strBytesum = down("lume_str_bytesum", LONG, PTR, LONG)
        strUtf8Count = down("lume_str_utf8_count", LONG, PTR, LONG)
        strCaps = down("lume_str_caps", LONG)
        strVersion = down("lume_str_version", PTR)

        for (name in listOf("sin", "cos", "tan", "exp", "log", "sqrt", "pow", "sin_fast", "cos_fast", "exp_fast", "log_fast")) {
            mathFn[name] = when {
                name == "pow" -> down("lume_math_pow_exact", DOUBLE, DOUBLE, DOUBLE)
                name.endsWith("_fast") -> down("lume_math_${name.removeSuffix("_fast")}_fast", DOUBLE, DOUBLE)
                else -> down("lume_math_${name}_exact", DOUBLE, DOUBLE)
            }
        }
        // SLEEF 批量数学为可选扩展面：旧 runtime 缺符号时逐个返回 null，不影响启动。
        mathBackendHandle = downOptional("lume_math_backend", PTR)
        mathSleefReady = downOptional("lume_math_sleef_ready", INT)
        mathSleefSelftest = downOptional("lume_math_sleef_selftest", INT)
        for (op in listOf("sin", "cos", "exp", "log", "sqrt")) {
            downOptionalVoid("lume_math_${op}_batch8", PTR, PTR, LONG)?.let { mathBatchFns[op] = it }
        }
        arrayDot = downOptional("lume_array_dot_i64", LONG, PTR, PTR, LONG)
        arrayDotSelftest = downOptional("lume_array_dot_selftest", INT)

        val cbHandle = MethodHandles.lookup().findStatic(
            LumeLogSink::class.java, "onLog",
            MethodType.methodType(
                Void.TYPE, Int::class.javaPrimitiveType, MemorySegment::class.java, Long::class.javaPrimitiveType,
                MemorySegment::class.java, Long::class.javaPrimitiveType, MemorySegment::class.java
            )
        )
        logStub = linker.upcallStub(
            cbHandle,
            FunctionDescriptor.ofVoid(INT, PTR, LONG, PTR, LONG, PTR),
            arena
        )
        val cbExHandle = MethodHandles.lookup().findStatic(
            LumeLogSink::class.java, "onLogEx",
            MethodType.methodType(
                Void.TYPE, Int::class.javaPrimitiveType,
                MemorySegment::class.java, Long::class.javaPrimitiveType,
                MemorySegment::class.java, Long::class.javaPrimitiveType,
                MemorySegment::class.java, Long::class.javaPrimitiveType,
                MemorySegment::class.java
            )
        )
        logStubEx = if (logSetEx != null) {
            linker.upcallStub(
                cbExHandle,
                FunctionDescriptor.ofVoid(INT, PTR, LONG, PTR, LONG, PTR, LONG, PTR),
                arena
            )
        } else null
    }

    private fun down(name: String, ret: java.lang.foreign.MemoryLayout?, vararg args: java.lang.foreign.MemoryLayout): MethodHandle {
        val addr = lookup.find(name).orElseThrow { LumeRtException("运行时缺少符号 $name") }
        val descriptor = if (ret == null) FunctionDescriptor.ofVoid(*args) else FunctionDescriptor.of(ret, *args)
        return linker.downcallHandle(addr, descriptor)
    }

    /** 和 down() 相同，但符号缺失时返回 null 而不是让整个运行时启动失败。 */
    private fun downOptional(name: String, ret: java.lang.foreign.MemoryLayout, vararg args: java.lang.foreign.MemoryLayout): MethodHandle? {
        val addr = lookup.find(name).orElse(null) ?: return null
        return linker.downcallHandle(addr, FunctionDescriptor.of(ret, *args))
    }

    /** void 返回版 downOptional，用于批量数学这类只写 dst 的 ABI。 */
    private fun downOptionalVoid(name: String, vararg args: java.lang.foreign.MemoryLayout): MethodHandle? {
        val addr = lookup.find(name).orElse(null) ?: return null
        return linker.downcallHandle(addr, FunctionDescriptor.ofVoid(*args))
    }

    @Suppress("UNCHECKED_CAST")
    private fun invoke(h: MethodHandle, vararg args: Any?): Any? = h.invokeWithArguments(*args)

    private fun cstr(text: String): MemorySegment {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        val seg = arena.allocate(bytes.size.toLong() + 1)
        seg.copyFrom(MemorySegment.ofArray(bytes))
        seg.set(ValueLayout.JAVA_BYTE, bytes.size.toLong(), 0)
        return seg
    }

    /** StringZilla 接口长度显式，不依赖 NUL 结尾。 */
    private fun bytes(text: String): Pair<MemorySegment, Long> {
        val arr = text.toByteArray(StandardCharsets.UTF_8)
        val seg = arena.allocate(arr.size.toLong().coerceAtLeast(1L))
        seg.copyFrom(MemorySegment.ofArray(arr))
        return seg to arr.size.toLong()
    }

    // ------------------------------------------------------------ 生命周期

    /** start() 校验通过后的实际运行时 ABI 版本，供 --runtime-info 输出。 */
    var abiVersion: Int = 0
        private set

    fun start() {
        val abi = invoke(rtAbiVersion) as Int
        if (abi != LUME_RT_ABI_VERSION) {
            throw LumeRtException("运行时 ABI 版本不匹配：宿主=$LUME_RT_ABI_VERSION runtime=$abi")
        }
        abiVersion = abi
        val rc = invoke(rtInit) as Int
        if (rc != 0) throw LumeRtException("lume_rt_init 返回 $rc")
        val ex = logSetEx
        if (ex != null && logStubEx != null) {
            invoke(ex, logStubEx, MemorySegment.NULL)
        } else {
            invoke(logSet, logStub, MemorySegment.NULL)
        }
    }

    fun lastError(): String =
        (invoke(rtError) as MemorySegment).reinterpret(4096).getString(0L)

    // ------------------------------------------------------------ FFI

    fun openLibrary(path: String): MemorySegment {
        val seg = invoke(ffiOpen, cstr(path)) as MemorySegment
        return if (seg != MemorySegment.NULL) seg else throw LumeRtException("dlopen 失败: ${lastError()}")
    }

    fun resolve(lib: MemorySegment, symbol: String): MemorySegment {
        val seg = invoke(ffiSym, lib, cstr(symbol)) as MemorySegment
        return if (seg != MemorySegment.NULL) seg else throw LumeRtException("dlsym($symbol) 失败: ${lastError()}")
    }

    fun bind(lib: MemorySegment, symbol: String, ret: Int, argKinds: List<Int>): MemorySegment {
        val kinds = arena.allocate(LONG, (argKinds.size * 8L).coerceAtLeast(8L))
        argKinds.forEachIndexed { i, k -> kinds.set(LONG, i * 8L, k.toLong()) }
        val seg = invoke(ffiBind, lib, cstr(symbol), ret, argKinds.size.toLong(), kinds) as MemorySegment
        return if (seg != MemorySegment.NULL) seg else throw LumeRtException("ffi_bind($symbol) 失败: ${lastError()}")
    }

    fun call(handle: MemorySegment, args: List<RtValue>): RtValue {
        // 每个 lume_value 用两个 i64 槽表示（kind + bits），避免 4+8 结构的对齐 padding。
        val argv = arena.allocate(LONG, (args.size * 16L).coerceAtLeast(16L))
        args.forEachIndexed { i, v ->
            argv.set(LONG, i * 16L, v.kind.toLong())
            argv.set(LONG, i * 16L + 8L, v.bits)
        }
        val ret = arena.allocate(LONG, 16L)
        val rc = invoke(ffiCall, handle, argv, ret) as Int
        if (rc != 0) throw LumeRtException("ffi_call 失败: ${lastError()}")
        return RtValue(ret.get(LONG, 0L).toInt(), ret.get(LONG, 8L))
    }

    fun closeLibrary(lib: MemorySegment) { invoke(ffiClose, lib) }

    // ------------------------------------------------------------ 字符串（StringZilla）

    /** 首次出现位置，-1 表示未找到；按字节偏移，UTF-8 多字节字符按字节计。 */
    fun find(hay: String, needle: String): Long {
        val (h, hLen) = bytes(hay)
        val (n, nLen) = bytes(needle)
        return invoke(strFind, h, hLen, n, nLen) as Long
    }

    /** 最后一次出现位置，-1 表示未找到。 */
    fun rfind(hay: String, needle: String): Long {
        val (h, hLen) = bytes(hay)
        val (n, nLen) = bytes(needle)
        return invoke(strRfind, h, hLen, n, nLen) as Long
    }

    /** 出现次数，允许重叠。 */
    fun count(hay: String, needle: String): Long {
        val (h, hLen) = bytes(hay)
        val (n, nLen) = bytes(needle)
        return invoke(strCount, h, hLen, n, nLen) as Long
    }

    fun equal(a: String, b: String): Boolean {
        val (x, xLen) = bytes(a)
        val (y, yLen) = bytes(b)
        return (invoke(strEqual, x, xLen, y, yLen) as Int) != 0
    }

    /** 字典序：-1 / 0 / 1。 */
    fun compare(a: String, b: String): Int {
        val (x, xLen) = bytes(a)
        val (y, yLen) = bytes(b)
        return invoke(strCompare, x, xLen, y, yLen) as Int
    }

    fun hash(text: String, seed: Long = 0L): Long {
        val (p, len) = bytes(text)
        return invoke(strHash, p, len, seed) as Long
    }

    fun bytesum(text: String): Long {
        val (p, len) = bytes(text)
        return invoke(strBytesum, p, len) as Long
    }

    /** UTF-8 码点数，不是字节数。 */
    fun utf8Count(text: String): Long {
        val (p, len) = bytes(text)
        return invoke(strUtf8Count, p, len) as Long
    }

    fun stringCaps(): Long = invoke(strCaps) as Long

    /** 原生返回的裸指针没有长度信息，先重解释成一段可读内存再按 C 字符串读取。 */
    fun stringVersion(): String = (invoke(strVersion) as MemorySegment).reinterpret(64).getString(0L)

    // ------------------------------------------------------------ 数学

    fun math(name: String, x: Double): Double =
        invoke(mathFn[name] ?: throw LumeRtException("未知数学函数 $name"), x) as Double

    fun pow(x: Double, y: Double): Double =
        invoke(mathFn["pow"]!!, x, y) as Double

    /** "sleef-avx512" / "sleef-avx2" / "none"；旧 runtime 无符号时返回 "none"。 */
    fun mathBackend(): String {
        val h = mathBackendHandle ?: return "none"
        return (invoke(h) as MemorySegment).reinterpret(64).getString(0L)
    }
    fun mathSleefReady(): Int = mathSleefReady?.let { invoke(it) as Int } ?: 0
    fun mathSleefSelftest(): Int = mathSleefSelftest?.let { invoke(it) as Int } ?: -1

    /** 8×f64 SLEEF 批量运算；src/dst 必须是至少 n 个 double 的原生内存段。 */
    fun mathBatch(op: String, src: MemorySegment, dst: MemorySegment, n: Long) {
        val h = mathBatchFns[op] ?: throw LumeRtException("运行时不支持 SLEEF batch8: $op")
        invoke(h, src, dst, n)
    }

    /** 一维 i64 数组点积（Zig 4 路 SIMD）；两个内存段都必须至少含 n 个元素。 */
    fun dot(a: MemorySegment, b: MemorySegment, n: Long): Long {
        val h = arrayDot ?: throw LumeRtException("运行时不支持 lume_array_dot_i64")
        return invoke(h, a, b, n) as Long
    }

    /** 0 = SIMD 点积数值正确, 1 = 不符；-1 = 旧 runtime 无符号。 */
    fun dotSelftest(): Int = arrayDotSelftest?.let { invoke(it) as Int } ?: -1

    // ------------------------------------------------------------ 日志

    fun log(level: Int, target: String, message: String) {
        val t = cstr(target)
        val m = cstr(message)
        invoke(logEmit, level, t, target.toByteArray(StandardCharsets.UTF_8).size.toLong(),
            m, message.toByteArray(StandardCharsets.UTF_8).size.toLong())
    }

    /** 结构化日志：字段由 LogFields 编码成 TLV，在回调线程解析。 */
    fun log(level: Int, target: String, message: String, fields: LogFields) {
        val h = logStructured ?: throw LumeRtException("运行时不支持 lume_log_structured")
        val t = cstr(target)
        val m = cstr(message)
        val f = arena.allocate(fields.toByteArray().size.toLong().coerceAtLeast(1L))
        val bytes = fields.toByteArray()
        f.copyFrom(MemorySegment.ofArray(bytes))
        invoke(h, level, t, target.toByteArray(StandardCharsets.UTF_8).size.toLong(),
            m, message.toByteArray(StandardCharsets.UTF_8).size.toLong(),
            f, bytes.size.toLong())
    }

    fun droppedLogs(): Long = invoke(logDropped) as Long

    /** 生产者侧被级别/采样过滤掉的事件数（与环满丢弃分开统计）。 */
    fun filteredLogs(): Long = logFiltered?.let { invoke(it) as Long } ?: -1

    /** 0=TRACE .. 4=ERROR；低于该级别的事件在生产者侧直接丢弃。 */
    fun setLogLevel(level: Int) {
        logSetLevel?.let { invoke(it, level) }
    }

    /** 每 interval 条候选事件保留 1 条；<=1 全采。 */
    fun setLogSampling(interval: Int) {
        logSetSampling?.let { invoke(it, interval) }
    }

    // ------------------------------------------------------------ GPU

    fun gpuBackends(): List<GpuBackend> {
        val n = invoke(gpuCount) as Int
        return (0 until n).map { GpuBackend.of(invoke(gpuKind, it) as Int) }
    }

    fun gpuBackendName(index: Int): String =
        (invoke(gpuName, index) as MemorySegment).getString(0L)

    fun gpuActive(): GpuBackend = GpuBackend.of(invoke(gpuActive) as Int)

    fun registerKernel(name: String, fn: MemorySegment): Boolean =
        (invoke(gpuRegister, cstr(name), fn) as Int) == 0

    fun launch(name: String, grid: Long, a0: Long, a1: Long, a2: Long, a3: Long): Long =
        invoke(gpuLaunch, cstr(name), grid, a0, a1, a2, a3) as Long

    /** 注册设备侧 PTX（新 runtime 才有；返回 false 表示 runtime 或符号不支持）。 */
    fun registerKernelPtx(name: String, ptx: String): Boolean =
        gpuRegisterPtx?.let { (invoke(it, cstr(name), cstr(ptx)) as Int) == 0 } ?: false

    fun gpuPtxKernels(): Int = gpuPtxCount?.let { invoke(it) as Int } ?: -1

    /** index=0 是 CUDA 函数表完整性；false 表示没有 CUDA 或符号表不全。 */
    fun gpuCudaApiReady(): Boolean = gpuApiReady?.let { (invoke(it, 0) as Int) != 0 } ?: false

    /** 设备链路自检：0=PTX 加载/执行成功，3=无 CUDA，4=启动失败，-1=旧 runtime。 */
    fun gpuSelftest(): Int = gpuSelftest?.let { invoke(it) as Int } ?: -1

    override fun close() {
        invoke(rtShutdown)
        arena.close()
    }
}
