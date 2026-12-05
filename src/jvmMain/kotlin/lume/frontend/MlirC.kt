package lume.frontend

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.nio.charset.StandardCharsets

class MlirException(message: String) : Exception(message)

/** MLIR 23 的 MlirStringCallback 签名：void(MlirStringRef, void*) */
object MlirCallback {
    private val capture = ThreadLocal<StringBuilder>()

    @JvmStatic
    fun onMessage(ref: MemorySegment, userData: MemorySegment) {
        write(ref) { System.err.print(it) }
    }

    @JvmStatic
    fun collect(ref: MemorySegment, userData: MemorySegment) {
        write(ref) { capture.get()?.append(it) }
    }

    fun beginCapture() { capture.set(StringBuilder()) }
    fun endCapture(): String = capture.get()?.toString().orEmpty().also { capture.remove() }

    private fun write(ref: MemorySegment, sink: (String) -> Unit) {
        val len = ref.get(ValueLayout.JAVA_LONG, 8L)
        if (len <= 0) return
        val ptr = ref.get(ValueLayout.ADDRESS, 0L)
        val bytes = ptr.reinterpret(len).toArray(ValueLayout.JAVA_BYTE)
        sink(String(bytes, StandardCharsets.UTF_8))
    }
}

/**
 * JVM 侧 MLIR C ABI 绑定（Project Panama / java.lang.foreign，JDK 22+ 稳定 API）。
 *
 * 直接调用由 tools/setup-mlir.sh 把 apt 的 libMLIRCAPI*.a 打成的
 * liblume-mlir-capi.so，覆盖：解析 -> 验证 -> pass 管线 -> LLVM IR -> JIT。
 * 不经过 JNI，不依赖 Rust/C++ 胶水代码。
 */
class MlirC(private val libraryPath: String) : AutoCloseable {

    companion object {
        private val PTR = ValueLayout.ADDRESS
        private val LONG = ValueLayout.JAVA_LONG
        private val INT = ValueLayout.JAVA_INT
        private val BOOL = ValueLayout.JAVA_BOOLEAN
        private val SR = MemoryLayout.structLayout(
            PTR.withName("data"), LONG.withName("length")
        )

        // 注意：mlirOpPassManagerAddPipeline 已经嵌套在 builtin.module 下，
        // 这里只放 pass 元素，不能再包一层 builtin.module(...)。
const val LOWER_PIPELINE =
    // ---- 编译期优化（在降级前跑，保留 affine/scf 结构供分析）----
    // canonicalize: 常量折叠 + 不可达分支删除（DCE）；cse: 公共子表达式消除。
    // loop-invariant-code-motion / affine-loop-invariant-code-motion: 循环不变量外提。
    "func.func(canonicalize)," +
    "func.func(cse)," +
    "func.func(loop-invariant-code-motion)," +
    "func.func(affine-loop-invariant-code-motion)," +
    // @unroll 生成的 affine.for 先全展开，再降级回 scf；无 affine.for 时这两个 pass 是 no-op。
    // 阶段三：融合相邻 linalg 逐元素 op；向量化由 emitter 直接发 vector.* 完成。
    "func.func(linalg-fuse-elementwise-ops)," +
    "func.func(affine-loop-unroll{unroll-factor=-1})," +
        "lower-affine," +
        // linalg.generic（数组逐元素运算）降级成 scf.for，必须在 convert-scf-to-cf 之前。
        "convert-linalg-to-loops," +
        // 向量化产生的 vector.* op 必须先降到 LLVM/scf，否则 finalize 阶段会残留 unrealized cast。
        "convert-vector-to-llvm," +
        "convert-scf-to-cf," +
                "convert-arith-to-llvm," +
                "convert-cf-to-llvm," +
                "expand-strided-metadata," +
                "finalize-memref-to-llvm," +
                "convert-func-to-llvm," +
                "reconcile-unrealized-casts"
    }

    private val arena: Arena = Arena.ofConfined()
    private val linker: Linker = Linker.nativeLinker()
    private val lookup: SymbolLookup = SymbolLookup.libraryLookup(libraryPath, arena)

    private val ctx: MemorySegment
    private val callbackStub: MemorySegment
    private val freeFn: MethodHandle

    private val contextDestroy: MethodHandle
    private val moduleCreateParse: MethodHandle
    private val moduleGetOperation: MethodHandle
    private val moduleDestroy: MethodHandle
    private val operationVerify: MethodHandle
    private val operationPrint: MethodHandle
    private val passManagerCreate: MethodHandle
    private val passManagerDestroy: MethodHandle
    private val passManagerAsOp: MethodHandle
    private val opPassManagerAddPipeline: MethodHandle
    private val passManagerRunOnOp: MethodHandle
    private val translateToIrString: MethodHandle
    private val engineCreate: MethodHandle
    private val engineDestroy: MethodHandle
    private val engineLookup: MethodHandle

    init {
        fun down(name: String, ret: java.lang.foreign.MemoryLayout?, vararg args: java.lang.foreign.MemoryLayout): MethodHandle {
            val addr = lookup.find(name).orElseThrow { MlirException("MLIR C API 缺少符号: $name") }
            val fd = if (ret == null) FunctionDescriptor.ofVoid(*args) else FunctionDescriptor.of(ret, *args)
            return linker.downcallHandle(addr, fd)
        }

        val contextCreate = down("mlirContextCreate", PTR)
        contextDestroy = down("mlirContextDestroy", null, PTR)
        val registryCreate = down("mlirDialectRegistryCreate", PTR)
        val registryDestroy = down("mlirDialectRegistryDestroy", null, PTR)
        val registerDialects = down("mlirRegisterAllDialects", null, PTR)
        val appendRegistry = down("mlirContextAppendDialectRegistry", null, PTR, PTR)
        val registerPasses = down("mlirRegisterAllPasses", null)
        val registerTranslations = down("mlirRegisterAllLLVMTranslations", null, PTR)

        moduleCreateParse = down("mlirModuleCreateParse", PTR, PTR, SR)
        moduleGetOperation = down("mlirModuleGetOperation", PTR, PTR)
        moduleDestroy = down("mlirModuleDestroy", null, PTR)
        operationVerify = down("mlirOperationVerify", BOOL, PTR)
        operationPrint = down("mlirOperationPrint", null, PTR, PTR, PTR)
        passManagerCreate = down("mlirPassManagerCreate", PTR, PTR)
        passManagerDestroy = down("mlirPassManagerDestroy", null, PTR)
        passManagerAsOp = down("mlirPassManagerGetAsOpPassManager", PTR, PTR)
        opPassManagerAddPipeline = down("mlirOpPassManagerAddPipeline", LONG, PTR, SR, PTR, PTR)
        passManagerRunOnOp = down("mlirPassManagerRunOnOp", LONG, PTR, PTR)
        translateToIrString = down("mlirTranslateModuleToLLVMIRToString", PTR, PTR)
        engineCreate = down("mlirExecutionEngineCreate", PTR, PTR, INT, INT, PTR, BOOL, BOOL)
        engineDestroy = down("mlirExecutionEngineDestroy", null, PTR)
        engineLookup = down("mlirExecutionEngineLookup", PTR, PTR, SR)

        freeFn = linker.downcallHandle(
            linker.defaultLookup().find("free").orElseThrow { MlirException("找不到 free") },
            FunctionDescriptor.ofVoid(PTR)
        )

        val cbHandle = MethodHandles.lookup().findStatic(
            MlirCallback::class.java, "onMessage",
            MethodType.methodType(Void.TYPE, MemorySegment::class.java, MemorySegment::class.java)
        )
        callbackStub = linker.upcallStub(cbHandle, FunctionDescriptor.ofVoid(SR, PTR), arena)

        ctx = invoke(contextCreate) as MemorySegment
        val registry = invoke(registryCreate) as MemorySegment
        invoke(registerDialects, registry)
        invoke(appendRegistry, ctx, registry)
        invoke(registerPasses)
        invoke(registerTranslations, ctx)
        invoke(registryDestroy, registry)
    }

    // ---------- 公共 API ----------

    fun parse(text: String): MemorySegment {
        val ref = stringRef(text)
        val module = invoke(moduleCreateParse, ctx, ref) as MemorySegment
        if (module == MemorySegment.NULL) throw MlirException("MLIR 解析失败")
        return module
    }

    fun verify(module: MemorySegment): Boolean =
        invoke(operationVerify, invoke(moduleGetOperation, module) as MemorySegment) as Boolean

    fun print(module: MemorySegment): String {
        val handle = MethodHandles.lookup().findStatic(
            MlirCallback::class.java, "collect",
            MethodType.methodType(Void.TYPE, MemorySegment::class.java, MemorySegment::class.java)
        )
        val stub = linker.upcallStub(handle, FunctionDescriptor.ofVoid(SR, PTR), arena)
        MlirCallback.beginCapture()
        invoke(operationPrint, invoke(moduleGetOperation, module) as MemorySegment, stub, MemorySegment.NULL)
        return MlirCallback.endCapture()
    }

    /** 跑降级 pass 管线，返回重新解析后的 module（新 module 由调用方自行销毁）。 */
    fun lower(module: MemorySegment): MemorySegment {
        val op = invoke(moduleGetOperation, module) as MemorySegment
        val pm = invoke(passManagerCreate, ctx) as MemorySegment
        val opm = invoke(passManagerAsOp, pm) as MemorySegment
        val result = invoke(opPassManagerAddPipeline, opm, stringRef(LOWER_PIPELINE), callbackStub, MemorySegment.NULL)
        if ((result as Long) == 0L) throw MlirException("pass 管线解析失败")
        val runResult = invoke(passManagerRunOnOp, pm, op)
        invoke(passManagerDestroy, pm)
        if ((runResult as Long) == 0L) throw MlirException("pass 管线执行失败")
        return parse(print(module))
    }

    fun toLlvmIr(module: MemorySegment): String {
        val op = invoke(moduleGetOperation, module) as MemorySegment
        val ptr = invoke(translateToIrString, op) as MemorySegment
        if (ptr == MemorySegment.NULL) throw MlirException("MLIR -> LLVM IR 翻译失败")
        val ir = ptr.reinterpret(64L * 1024 * 1024).getString(0L)
        invoke(freeFn, ptr)
        return ir
    }

    /**
     * JIT 执行无参入口，返回 i64。
     * 直接查原生符号并 downcall；InvokePacked 要求 llvm.emit_c_interface 属性，
     * 而我们的入口是普通 func.func，不需要那层包装。
     */
    fun run(
        module: MemorySegment,
        entry: String,
        sharedLibs: List<String> = emptyList(),
        kernels: List<String> = emptyList(),
        onKernel: ((String, MemorySegment) -> Unit)? = null,
    ): Long {
        val paths = arena.allocate(PTR, sharedLibs.size.toLong().coerceAtLeast(1))
        sharedLibs.forEachIndexed { i, path ->
            val bytes = path.toByteArray(StandardCharsets.UTF_8)
            val seg = arena.allocate(bytes.size.toLong() + 1)
            seg.copyFrom(MemorySegment.ofArray(bytes))
            seg.set(ValueLayout.JAVA_BYTE, bytes.size.toLong(), 0)
            paths.set(PTR, i.toLong(), seg)
        }
        val engine = invoke(
            engineCreate, module, 0, sharedLibs.size, paths, false, false
        ) as MemorySegment
        if (engine == MemorySegment.NULL) throw MlirException("ExecutionEngine 创建失败")
        try {
            if (onKernel != null) {
                for (kernel in kernels) {
                    val kp = invoke(engineLookup, engine, stringRef(kernel)) as MemorySegment
                    if (kp != MemorySegment.NULL) onKernel(kernel, kp)
                }
            }
            val fnPtr = invoke(engineLookup, engine, stringRef(entry)) as MemorySegment
            if (fnPtr == MemorySegment.NULL) throw MlirException("JIT 中找不到入口函数 $entry")
            val fn = linker.downcallHandle(fnPtr, FunctionDescriptor.of(LONG))
            return invoke(fn) as Long
        } finally {
            invoke(engineDestroy, engine)
        }
    }

    fun destroyModule(module: MemorySegment) { invoke(moduleDestroy, module) }

    private fun stringRef(text: String): MemorySegment {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        val data = arena.allocate(bytes.size.toLong() + 1)
        data.copyFrom(MemorySegment.ofArray(bytes))
        data.set(ValueLayout.JAVA_BYTE, bytes.size.toLong(), 0)
        val ref = arena.allocate(SR)
        ref.set(PTR, 0L, data)
        ref.set(LONG, 8L, bytes.size.toLong())
        return ref
    }

    @Suppress("UNCHECKED_CAST")
    private fun invoke(handle: MethodHandle, vararg args: Any?): Any? = handle.invokeWithArguments(*args)

    override fun close() {
        invoke(contextDestroy, ctx)
        arena.close()
    }
}
