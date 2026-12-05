package lume.frontend

import kotlinx.cinterop.CFunction
import kotlinx.cinterop.CPointed
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import lume.rtnative.*

private const val LUME_RT_ABI_VERSION = 1

class LumeRtException(message: String) : Exception(message)

enum class GpuBackend(val label: String, val code: Int) {
    NONE("none", 0),
    CUDA("cuda", 1),
    ONEAPI("oneapi", 2),
    VULKAN("vulkan", 3);

    companion object {
        fun of(code: Int): GpuBackend = entries.firstOrNull { it.code == code } ?: NONE
    }
}

data class LogEvent(
    val level: Int,
    val target: String,
    val message: String,
    val fields: Map<String, LogFields.Value> = emptyMap(),
)

data class RtValue(val kind: Int, val bits: Long) {
    companion object {
        fun i64(v: Long) = RtValue(1, v)
        fun f64(v: Double) = RtValue(2, v.toBits())
        fun ptr(v: CPointer<out CPointed>) = RtValue(3, v.toLong())
    }
}

private object NativeLogSink {
    var handler: ((LogEvent) -> Unit)? = null

    val callback = staticCFunction {
            level: Int,
            target: CPointer<ByteVar>?,
            targetLen: ULong,
            message: CPointer<ByteVar>?,
            messageLen: ULong,
            _: CPointer<out CPointed>?,
        ->
        val t = target.readString(targetLen.toInt())
        val m = message.readString(messageLen.toInt())
        val event = LogEvent(level, t, m)
        handler?.invoke(event) ?: println("[${levelName(level)}] $t: $m")
    }

    /** 与 JVM 的 LumeLogSink.onLogEx 对齐：解析 TLV 后填充 LogEvent.fields。 */
    val callbackEx = staticCFunction {
            level: Int,
            target: CPointer<ByteVar>?,
            targetLen: ULong,
            message: CPointer<ByteVar>?,
            messageLen: ULong,
            fields: CPointer<UByteVar>?,
            fieldsLen: ULong,
            _: COpaquePointer?,
        ->
        val t = target.readString(targetLen.toInt())
        val m = message.readString(messageLen.toInt())
        val parsed = if (fields == null || fieldsLen == 0UL) {
            emptyMap()
        } else {
            LogFields.parse(ByteArray(fieldsLen.toInt()) { fields[it].toByte() })
        }
        val event = LogEvent(level, t, m, parsed)
        handler?.invoke(event) ?: println(
            "[${levelName(level)}] $t: $m" + parsed.entries.joinToString("") { " ${it.key}=${it.value}" }
        )
    }

    private fun CPointer<ByteVar>?.readString(len: Int): String {
        if (this == null || len <= 0) return ""
        return ByteArray(len) { this[it] }.decodeToString()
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
 * Kotlin/Native 版原生运行时绑定：cinterop 直接调用 Zig runtime 的 C ABI。
 * 不使用 java.lang.foreign / Panama。
 */
class LumeRt(val libraryPath: String) : AutoCloseable {

    private var started = false

    fun start() {
        val abi = lume_rt_abi_version().toInt()
        if (abi != LUME_RT_ABI_VERSION) {
            throw LumeRtException("运行时 ABI 版本不匹配：宿主=$LUME_RT_ABI_VERSION runtime=$abi")
        }
        val rc = lume_rt_init()
        if (rc != 0) throw LumeRtException("lume_rt_init 返回 $rc")
        lume_log_set_callback_ex(NativeLogSink.callbackEx, null)
        started = true
    }

    fun lastError(): String = lume_rt_error()?.toKString() ?: "ok"

    // ------------------------------------------------------------ FFI

    fun openLibrary(path: String): CPointer<out CPointed> =
        memScoped { lume_ffi_open(path.cstr) ?: throw LumeRtException("dlopen 失败: ${lastError()}") }

    fun resolve(lib: CPointer<out CPointed>, symbol: String): CPointer<out CPointed> =
        memScoped { lume_ffi_sym(lib, symbol.cstr) ?: throw LumeRtException("dlsym($symbol) 失败: ${lastError()}") }

    fun bind(
        lib: CPointer<out CPointed>, symbol: String, ret: Int, argKinds: List<Int>,
    ): CPointer<out CPointed> = memScoped {
        val kinds = allocArray<IntVar>(maxOf(1, argKinds.size))
        argKinds.forEachIndexed { i, k -> kinds[i] = k }
        lume_ffi_bind(lib, symbol.cstr, ret, argKinds.size.toULong(), kinds)
            ?: throw LumeRtException("ffi_bind($symbol) 失败: ${lastError()}")
    }

    fun call(handle: CPointer<out CPointed>, args: List<RtValue>): RtValue = memScoped {
        val argv = allocArray<LumeValue>(maxOf(1, args.size))
        args.forEachIndexed { i, v ->
            argv[i].kind = v.kind
            argv[i].bits = v.bits.toULong()
        }
        val ret = alloc<LumeValue>()
        val rc = lume_ffi_call(handle, argv, ret.ptr)
        if (rc != 0) throw LumeRtException("ffi_call 失败: ${lastError()}")
        RtValue(ret.kind, ret.bits.toLong())
    }

    fun closeLibrary(lib: CPointer<out CPointed>) = lume_ffi_close(lib)

    // ------------------------------------------------------------ 字符串

    fun find(hay: String, needle: String): Long = memScoped {
        val (h, hLen) = bytes(hay, this)
        val (n, nLen) = bytes(needle, this)
        lume_str_find(h, hLen, n, nLen)
    }

    fun rfind(hay: String, needle: String): Long = memScoped {
        val (h, hLen) = bytes(hay, this)
        val (n, nLen) = bytes(needle, this)
        lume_str_rfind(h, hLen, n, nLen)
    }

    fun count(hay: String, needle: String): Long = memScoped {
        val (h, hLen) = bytes(hay, this)
        val (n, nLen) = bytes(needle, this)
        lume_str_count(h, hLen, n, nLen)
    }

    fun equal(a: String, b: String): Boolean = memScoped {
        val (x, xLen) = bytes(a, this)
        val (y, yLen) = bytes(b, this)
        lume_str_equal(x, xLen, y, yLen) != 0
    }

    fun compare(a: String, b: String): Int = memScoped {
        val (x, xLen) = bytes(a, this)
        val (y, yLen) = bytes(b, this)
        lume_str_compare(x, xLen, y, yLen)
    }

    fun hash(text: String, seed: Long = 0L): Long = memScoped {
        val (p, len) = bytes(text, this)
        lume_str_hash(p, len, seed.toULong()).toLong()
    }

    fun bytesum(text: String): Long = memScoped {
        val (p, len) = bytes(text, this)
        lume_str_bytesum(p, len).toLong()
    }

    fun utf8Count(text: String): Long = memScoped {
        val (p, len) = bytes(text, this)
        lume_str_utf8_count(p, len)
    }

    fun stringCaps(): Long = lume_str_caps().toLong()
    fun stringVersion(): String = lume_str_version()?.toKString() ?: "?"
    fun droppedLogs(): Long = lume_log_dropped_count().toLong()

    // ------------------------------------------------------------ 数学

    fun math(name: String, x: Double): Double = when (name) {
        "sin" -> lume_math_sin_exact(x)
        "cos" -> lume_math_cos_exact(x)
        "tan" -> lume_math_tan_exact(x)
        "exp" -> lume_math_exp_exact(x)
        "log" -> lume_math_log_exact(x)
        "sqrt" -> lume_math_sqrt_exact(x)
        "sin_fast" -> lume_math_sin_fast(x)
        "cos_fast" -> lume_math_cos_fast(x)
        "exp_fast" -> lume_math_exp_fast(x)
        "log_fast" -> lume_math_log_fast(x)
        else -> throw LumeRtException("未知数学函数 $name")
    }

    fun pow(x: Double, y: Double): Double = lume_math_pow_exact(x, y)

    /** "sleef-avx512" / "sleef-avx2" / "none"。 */
    fun mathBackend(): String = lume_math_backend?.toKString() ?: "none"
    fun mathSleefReady(): Int = lume_math_sleef_ready()
    fun mathSleefSelftest(): Int = lume_math_sleef_selftest()

    /** 8×f64 SLEEF 批量运算。 */
    fun mathBatch(op: String, src: CPointer<DoubleVar>, dst: CPointer<DoubleVar>, n: Long) {
        when (op) {
            "sin" -> lume_math_sin_batch8(src, dst, n.toULong())
            "cos" -> lume_math_cos_batch8(src, dst, n.toULong())
            "exp" -> lume_math_exp_batch8(src, dst, n.toULong())
            "log" -> lume_math_log_batch8(src, dst, n.toULong())
            "sqrt" -> lume_math_sqrt_batch8(src, dst, n.toULong())
            else -> throw LumeRtException("不支持的 SLEEF batch8 运算: $op")
        }
    }

    /** 一维 i64 数组点积，Zig 4 路 SIMD。 */
    fun dot(a: CPointer<LongVar>, b: CPointer<LongVar>, n: Long): Long =
        lume_array_dot_i64(a, b, n.toULong())

    /** 0 = SIMD 点积数值正确, 1 = 不符。 */
    fun dotSelftest(): Int = lume_array_dot_selftest()

    // ------------------------------------------------------------ 日志

    fun log(level: Int, target: String, message: String) = memScoped {
        val (t, tLen) = bytes(target, this)
        val (m, mLen) = bytes(message, this)
        lume_log(level, t, tLen, m, mLen)
    }

    /** 结构化日志：字段由 LogFields 编码成 TLV，在回调线程解析。 */
    fun log(level: Int, target: String, message: String, fields: LogFields) = memScoped {
        val (t, tLen) = bytes(target, this)
        val (m, mLen) = bytes(message, this)
        val data = fields.toByteArray()
        val f = if (data.isEmpty()) null else allocArray<UByteVar>(data.size).also {
            for (i in data.indices) it[i] = data[i].toUByte()
        }
        lume_log_structured(level, t, tLen, m, mLen, f, data.size.toULong())
    }

    /** 生产者侧被级别/采样过滤掉的事件数。 */
    fun filteredLogs(): Long = lume_log_filtered_count().toLong()

    fun setLogLevel(level: Int) { lume_log_set_level(level) }
    fun setLogSampling(interval: Int) { lume_log_set_sampling(interval.toUInt()) }

    // ------------------------------------------------------------ GPU

    fun gpuBackends(): List<GpuBackend> =
        (0 until lume_gpu_backend_count()).map { GpuBackend.of(lume_gpu_backend_kind(it)) }

    fun gpuBackendName(index: Int): String = lume_gpu_backend_name(index)?.toKString() ?: "none"
    fun gpuActive(): GpuBackend = GpuBackend.of(lume_gpu_active_backend())

    fun registerKernel(name: String, fn: CPointer<out CPointed>): Boolean = memScoped {
        val kernel = fn.reinterpret<CFunction<(Long, Long, Long, Long) -> Long>>()
        lume_gpu_register_kernel(name.cstr, kernel) == 0
    }

    fun launch(name: String, grid: Long, a0: Long, a1: Long, a2: Long, a3: Long): Long =
        memScoped { lume_gpu_launch_i64(name.cstr, grid, a0, a1, a2, a3) }

    fun registerKernelPtx(name: String, ptx: String): Boolean = memScoped {
        lume_gpu_register_kernel_ptx(name.cstr, ptx.cstr) == 0
    }

    fun gpuPtxKernels(): Int = lume_gpu_ptx_kernel_count()
    fun gpuCudaApiReady(): Boolean = lume_gpu_api_ready(0) != 0
    fun gpuSelftest(): Int = lume_gpu_selftest()

    override fun close() {
        if (started) {
            lume_rt_shutdown()
            started = false
        }
    }

    private fun bytes(text: String, scope: kotlinx.cinterop.MemScope): Pair<CPointer<ByteVar>, ULong> {
        val arr = text.encodeToByteArray()
        val ptr = scope.allocArray<ByteVar>(arr.size + 1)
        arr.forEachIndexed { i, b -> ptr[i] = b }
        ptr[arr.size] = 0
        return ptr to arr.size.toULong()
    }
}
