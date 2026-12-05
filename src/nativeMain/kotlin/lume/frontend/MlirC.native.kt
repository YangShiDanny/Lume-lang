package lume.frontend

import kotlinx.cinterop.CFunction
import kotlinx.cinterop.CPointed
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.MemScope
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.cstr
import kotlinx.cinterop.getPointer
import kotlinx.cinterop.pointed
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.memScoped
import lume.mlirnative.*

class MlirException(message: String) : Exception(message)

private object MlirNativeCallback {
    var captured = StringBuilder()

    // C 签名 void(MlirStringRef, void*)：MlirStringRef 按值传入，cinterop 映射为结构体值类型。
    val collect = staticCFunction { ref: MlirStringRef, _: CPointer<out CPointed>? ->
        captured.append(read(ref))
    }

    val diagnostic = staticCFunction { ref: MlirStringRef, _: CPointer<out CPointed>? ->
        println("[mlir] ${read(ref)}")
    }

    private fun read(value: MlirStringRef): String {
        val len = value.length.toInt()
        if (len <= 0) return ""
        val data = value.data ?: return ""
        return ByteArray(len) { data[it] }.decodeToString()
    }
}

/**
 * Kotlin/Native 版 MLIR C API 绑定：由 cinterop 直接调用 C 函数，不经过 Panama。
 * 生命周期与 JVM 版一致：context -> parse -> verify -> lower -> LLVM IR -> JIT。
 */
class MlirC(libraryPath: String) : AutoCloseable {

    companion object {
        const val LOWER_PIPELINE =
            // 编译期优化：常量折叠/DCE + CSE + 循环不变量外提（降级前跑，保留结构）。
            "func.func(canonicalize)," +
            "func.func(cse)," +
            "func.func(loop-invariant-code-motion)," +
            "func.func(affine-loop-invariant-code-motion)," +
            // 融合相邻 linalg 逐元素 op；向量化由 emitter 直接发 vector.* 完成。
            "func.func(linalg-fuse-elementwise-ops)," +
                // @unroll 生成的 affine.for 先全展开，再降级回 scf；无 affine.for 时这两个 pass 是 no-op。
                "func.func(affine-loop-unroll{unroll-factor=-1})," +
                "lower-affine," +
                // linalg.generic（数组逐元素运算）降级成 scf.for，必须在 convert-scf-to-cf 之前。
                "convert-linalg-to-loops," +
                // vector.transfer_read/write 降级为 LLVM 向量 load/store。
                "convert-vector-to-llvm," +
                "convert-scf-to-cf," +
                "convert-arith-to-llvm," +
                "convert-cf-to-llvm," +
                "expand-strided-metadata," +
                "finalize-memref-to-llvm," +
                "convert-func-to-llvm," +
                "reconcile-unrealized-casts"
    }

    private val ctx = mlirContextCreate()
        ?: throw MlirException("MLIR context 创建失败")

    init {
        val registry = mlirDialectRegistryCreate()
            ?: throw MlirException("MLIR dialect registry 创建失败")
        mlirRegisterAllDialects(registry)
        mlirContextAppendDialectRegistry(ctx, registry)
        mlirRegisterAllPasses()
        mlirRegisterAllLLVMTranslations(ctx)
        mlirDialectRegistryDestroy(registry)
    }

    fun parse(text: String): CPointer<out CPointed> = memScoped {
        val module = mlirModuleCreateParse(ctx, stringRef(text, this))
            ?: throw MlirException("MLIR 解析失败")
        module
    }

    fun verify(module: CPointer<out CPointed>): Boolean =
        mlirOperationVerify(mlirModuleGetOperation(module))

    fun print(module: CPointer<out CPointed>): String {
        MlirNativeCallback.captured = StringBuilder()
        mlirOperationPrint(mlirModuleGetOperation(module), MlirNativeCallback.collect, null)
        return MlirNativeCallback.captured.toString()
    }

    fun lower(module: CPointer<out CPointed>): CPointer<out CPointed> = memScoped {
        val op = mlirModuleGetOperation(module)
        val pm = mlirPassManagerCreate(ctx) ?: throw MlirException("PassManager 创建失败")
        val opm = mlirPassManagerGetAsOpPassManager(pm)
        val added = mlirOpPassManagerAddPipeline(
            opm, stringRef(LOWER_PIPELINE, this), MlirNativeCallback.diagnostic, null
        )
        if (added.value == 0L) {
            mlirPassManagerDestroy(pm)
            throw MlirException("pass 管线解析失败")
        }
        val ran = mlirPassManagerRunOnOp(pm, op)
        mlirPassManagerDestroy(pm)
        if (ran.value == 0L) throw MlirException("pass 管线执行失败")
        parse(print(module))
    }

    fun toLlvmIr(module: CPointer<out CPointed>): String {
        val ptr = mlirTranslateModuleToLLVMIRToString(mlirModuleGetOperation(module))
            ?: throw MlirException("MLIR -> LLVM IR 翻译失败")
        return try {
            ptr.toKString()
        } finally {
            free(ptr)
        }
    }

    fun run(
        module: CPointer<out CPointed>,
        entry: String,
        sharedLibs: List<String> = emptyList(),
        kernels: List<String> = emptyList(),
        onKernel: ((String, CPointer<out CPointed>) -> Unit)? = null,
    ): Long = memScoped {
        val paths = allocArray<CPointerVar<ByteVar>>(maxOf(1, sharedLibs.size))
        sharedLibs.forEachIndexed { i, path -> paths[i] = path.cstr.getPointer(this) }
        val engine = mlirExecutionEngineCreate(module, 0, sharedLibs.size, paths, false, false)
            ?: throw MlirException("ExecutionEngine 创建失败")
        try {
            if (onKernel != null) {
                for (kernel in kernels) {
                    val ptr = lookup(engine, kernel)
                    if (ptr != null) onKernel(kernel, ptr)
                }
            }
            val fn = lookup(engine, entry) ?: throw MlirException("JIT 中找不到入口函数 $entry")
            return@memScoped fn.reinterpret<CFunction<() -> Long>>().invoke()
        } finally {
            mlirExecutionEngineDestroy(engine)
        }
    }

    fun lookup(engine: CPointer<out CPointed>, symbol: String): CPointer<out CPointed>? =
        memScoped { mlirExecutionEngineLookup(engine, stringRef(symbol, this)) }

    fun destroyModule(module: CPointer<out CPointed>) = mlirModuleDestroy(module)

    private fun stringRef(text: String, scope: MemScope): MlirStringRef {
        val bytes = text.encodeToByteArray()
        val data = scope.allocArray<ByteVar>(bytes.size + 1)
        bytes.forEachIndexed { i, b -> data[i] = b }
        data[bytes.size] = 0
        val ref = scope.alloc<MlirStringRef>()
        ref.data = data
        ref.length = bytes.size.toULong()
        return ref.pointed
    }

    override fun close() {
        mlirContextDestroy(ctx)
    }
}
