package lume.frontend

class MlirEmitException(message: String) : Exception(message)

/**
 * 生命周期第四阶段：AST -> MLIR 文本。
 * 方言：func / arith / cf / scf / affine / memref / llvm。
 * @unroll 且 Range 两端为字面量时发射 affine.for，由 pipeline 的
 * func.func(affine-loop-unroll) 全展开，再经 lower-affine 降级回 scf。
 * 输出可被 MLIR C API 直接解析、验证、降级与 JIT。
 */
class MlirEmitter {

    private val sb = StringBuilder()
    private val stringGlobals = StringBuilder()
    /** 全局数组常量的静态存储声明（memref.global），避免 alloca 栈帧返回后悬空。 */
    private val arrayGlobals = StringBuilder()
    /**
     * GPU 阶段 2：`@gpu.kernel` 的独立设备模块。不混进主 module，避免 func/cf/llvm
     * 方言污染设备路径；由 CLI 导出后经 mlir-opt → mlir-translate → llc 离线产 PTX。
     * 固定 ABI：kernel 名 lume_kernel，参数 4×i64 + out memref<1xi64>，与阶段 1 对齐。
     */
    private val gpuModules = StringBuilder()

    /** 导出所有 `@gpu.kernel` 的独立 MLIR 模块（可为空字符串）。 */
    fun gpuModuleText(): String = gpuModules.toString()
    private var counter = 0
    private var stringCounter = 0

    private var env = LinkedHashMap<String, String>()                  // 不可变变量 -> SSA
    private var varTypes = LinkedHashMap<String, String>()             // 变量 -> MLIR 类型
    private var storage = LinkedHashMap<String, Pair<String, String>>() // 可变变量 -> (memref, 元素类型)

    private lateinit var info: SemanticInfo
    private lateinit var funcs: Map<String, FnDecl>
    private var constTypes: Map<String, String> = emptyMap()
    private var currentExit: String? = null
    private var currentRetTy: String? = null
    private var blockTerminated = false

    /** 安全模式：对无法静态证明合法的下标发 cf.assert。--no-bounds-check 可全局关闭。 */
    private var boundsCheck = true

    /** 归纳变量范围 [lo, hi) + 绑定时的 SSA；SSA 变化说明变量被重绑，消除失效。 */
    private data class Bound(val lo: Long, val hi: Long, val ssa: String)
    /** 循环归纳变量范围，用于边界检查消除；嵌套循环用栈式保存/恢复。 */
    private val inductionBounds = LinkedHashMap<String, Bound>()

    fun emit(module: Module, info: SemanticInfo, entry: String? = null, boundsCheck: Boolean = true): String {
        this.info = info
        funcs = info.functions
        // 全局数组常量的真实 MLIR 类型是 memref<NxT>：语义层 TypeRef 只记 Array<T>，
        // 长度要从 ArrayLit 元素数取。若沿用 mlirType(Array)=!llvm.ptr，
        // emitConstInit 会声明返回 !llvm.ptr 却 return memref，MLIR 验证失败。
        constTypes = info.globals.mapValues { (name, t) ->
            if (t.name == "Array") {
                val lit = module.decls.filterIsInstance<Binding>().firstOrNull { it.name == name }?.value
                val elem = t.args.firstOrNull()?.name ?: "i64"
                when (lit) {
                    is ArrayLit -> arrayType(lit.elements.size, mlirType(TypeRef(elem)))
                    else -> mlirType(t)
                }
            } else mlirType(t)
        }
        this.boundsCheck = boundsCheck

        sb.clear()
        stringGlobals.clear()
        arrayGlobals.clear()
        counter = 0
        stringCounter = 0
        env = LinkedHashMap()
        varTypes = LinkedHashMap()
        storage = LinkedHashMap()
        inductionBounds.clear()

        sb.appendLine("// LumeC generated MLIR | dialects: func, arith, cf, scf, affine, memref, linalg, llvm")
        sb.appendLine("#map1d = affine_map<(d0) -> (d0)>")
        sb.appendLine("#map0d = affine_map<(d0) -> ()>")
        sb.appendLine("module {")
        // 统一 GPU 运算入口：后端差异全部封装在 Zig 运行时内部
        sb.appendLine("  func.func private @lume_gpu_launch_i64(!llvm.ptr, i64, i64, i64, i64, i64) -> i64")
        // 语义分析内置但无函数体的外部内建，发射时必须声明，否则 MLIR 符号验证失败。
        sb.appendLine("  func.func private @thread_id() -> i64")
        sb.appendLine("  func.func private @read_file(!llvm.ptr) -> !llvm.ptr")
        StrBuiltins.declarations.forEach { sb.appendLine("  $it") }
        // SLEEF 批量数学：8×f64，src/dst 均为 double*，第三参数为元素数。
        for (op in listOf("sin", "cos", "exp", "log", "sqrt")) {
            sb.appendLine("  func.func private @${ArrayBuiltins.mathSymbol(op)}(!llvm.ptr, !llvm.ptr, i64)")
        }
        // 数组热路径：Zig 4 路 i64 SIMD 点积（两个只读 buffer + 元素数）。
        sb.appendLine("  func.func private @${ArrayBuiltins.dotSymbol}(!llvm.ptr, !llvm.ptr, i64) -> i64")
        for (d in module.decls) {
            when (d) {
                is FnDecl -> emitFn(d)
                is Binding -> emitConstInit(d)
                is StructDecl -> sb.appendLine("// struct ${d.name}: ${d.fields.joinToString { "${it.name}: ${it.ty}" }}")
                else -> Unit
            }
        }
        if (entry != null) emitMain(entry)
        sb.appendLine("}")

        return sb.toString().replace(
            "module {\n",
            "module {\n" + stringGlobals.toString() + arrayGlobals.toString(),
        )
    }

    // ---------- 基础设施 ----------

    private fun fresh(): String = "%v${counter++}"
    private fun label(): String = "^bb${counter++}"
    private fun isFloat(t: String): Boolean = t == "f32" || t == "f64"

    private fun mlirType(t: TypeRef): String = when (t.name) {
        "i32", "i64", "f32", "f64" -> t.name
        "bool" -> "i1"
        "u32", "u64", "usize", "index" -> "i64"
        "str", "Ptr", "Array" -> "!llvm.ptr"
        "()" -> ""
        // 具名 struct 必须映射为 llvm.struct 聚合体，否则返回槽/签名会退化成
        // memref<1xi64> 承载 struct 值，MLIR 验证报类型不匹配。
        else -> if (t.name in info.structFields) mlirStructType(t.name) else "i64"
    }

    /**
     * memref 只承载标量；llvm.struct 聚合体与 !llvm.ptr 都不是合法 memref 元素类型。
     * 这些类型的返回槽/可变绑定走 SSA（重新绑定），不做 memref.alloca。
     */
    private fun needsSsaSlot(ty: String): Boolean =
        ty.startsWith("!llvm.struct") || ty == "!llvm.ptr"

    /** 一维数组类型 memref<NxT>，N 来自字面量；标量元素用默认 mlirType 映射。 */
    private fun arrayType(len: Int, elemTy: String): String = "memref<${len}x$elemTy>"

    /**
     * 数组 buffer 统一 64 字节对齐（AVX-512 一个 cache line），让 memref 首地址
     * 落在向量 load/store 的自然边界上。降级后 LLVM IR 是 `alloca ... align 64`。
     * 标量返回槽（memref<1xT> 的 var 绑定）不必对齐，避免无谓栈空间浪费。
     */
    private fun alignedAlloca(ty: String): String =
        "memref.alloca() {alignment = 64} : $ty"

    /** 从 memref<NxT> 解析 (N, T)；非数组返回 null。 */
    private fun parseArrayType(ty: String): Pair<Int, String>? {
        // 兼容 subview 带 layout 的类型：memref<3xi64, strided<[1], offset: 1>>
        val m = Regex("memref<(\\d+)x([^>,]+)(?:,\\s*strided<[^>]*>)?>").matchEntire(ty) ?: return null
        return m.groupValues[1].toInt() to m.groupValues[2]
    }

    /** C ABI 字段宽度：u32 -> i32、usize/u64 -> i64；其余沿用 Lume 默认映射。 */
    private fun mlirFieldType(t: TypeRef, cAbi: Boolean): String = when {
        cAbi && t.name == "u32" -> "i32"
        cAbi && (t.name == "u64" || t.name == "usize") -> "i64"
        else -> mlirType(t)
    }

    private fun mlirStructType(name: String): String {
        val fields = info.structFields[name] ?: return "!llvm.struct<()>"
        val cAbi = name in info.structReprC
        val inner = fields.joinToString(", ") { mlirFieldType(it.ty, cAbi).ifEmpty { "i8" } }
        return "!llvm.struct<($inner)>"
    }

    private fun zero(ty: String): String = when {
        ty == "!llvm.ptr" -> fresh().also { sb.appendLine("  $it = llvm.mlir.null : !llvm.ptr") }
        ty == "i1" -> constant("false", ty)
        isFloat(ty) -> constant("0.0", ty)
        // llvm.struct 没有 arith.constant 形式，用 undef 做零值占位。
        ty.startsWith("!llvm.struct") -> fresh().also { sb.appendLine("  $it = llvm.mlir.undef : $ty") }
        else -> constant("0", ty)
    }

    private fun constant(value: String, ty: String): String {
        val v = fresh()
        sb.appendLine("  $v = arith.constant $value : $ty")
        return v
    }

    /** 整数位宽，用于 struct 字段的宽度适配。 */
    private fun mlirIntWidth(ty: String): Int = when (ty) {
        "i1" -> 1
        "i8" -> 8
        "i16" -> 16
        "i32" -> 32
        "i64", "index", "!llvm.ptr" -> 64
        else -> 64
    }

    /** memref 索引必须是 index 类型的 SSA 值，字面量 0 不被 MLIR 23 接受。 */
    private fun indexZero(): String = constant("0", "index")

    private fun escape(s: String): String = s.replace("\\", "\\\\").replace("\"", "\\\"")
        .replace("\n", "\\0A").replace("\t", "\\09")

    private fun stringLiteral(value: String): String {
        val sym = "__lume_str${stringCounter++}"
        val bytes = value.toByteArray(Charsets.UTF_8).size + 1
        stringGlobals.appendLine(
            "  llvm.mlir.global internal constant @$sym(\"${escape(value)}\\00\") : !llvm.array<$bytes x i8>"
        )
        val v = fresh()
        sb.appendLine("  $v = llvm.mlir.addressof @$sym : !llvm.ptr")
        return v
    }

    // ---------- 函数 ----------

    private fun emitFn(f: FnDecl) {
        env = LinkedHashMap()
        varTypes = LinkedHashMap()
        storage = LinkedHashMap()
        blockTerminated = false

        val retTy = info.functionReturns[f.name]?.let { mlirType(it) }?.takeIf { it.isNotEmpty() }
        currentRetTy = retTy

        // GPU 阶段 2：@gpu.kernel 额外产出一个独立 gpu.module（设备侧）。
        // 用完全独立的状态快照与临时 buffer，避免 SSA 计数/env 污染主模块发射。
        if (f.annotations.any { it.name == "gpu.kernel" }) emitGpuModule(f, retTy)

        val params = f.fn.sig.params.mapIndexed { i, p ->
            val name = "%p$i"
            env[p.name] = name
            varTypes[p.name] = mlirType(p.ty)
            "$name: ${mlirType(p.ty)}"
        }.joinToString(", ")

        if (f.annotations.any { it.name == "c_abi" }) {
            val ret = if (retTy == null) "" else " -> $retTy"
            sb.appendLine("func.func private @${f.name}($params)$ret")
            sb.appendLine()
            return
        }

        val ret = if (retTy == null) "" else " -> $retTy"
        sb.appendLine("func.func @${f.name}($params)$ret {")

        // 返回槽是位置即权限中的“可写位”，标量用 memref 承载。
        // struct/聚合体不能作为 memref 元素类型（memref<1x!llvm.struct<...>> 非法），
        // 改走 SSA：只在 varTypes 登记类型，函数体对槽名的赋值/尾部表达式
        // 直接产出 llvm.struct 值，由函数退出块返回。
        f.fn.sig.returns?.forEach { slot ->
            val ty = mlirType(slot.ty)
            varTypes[slot.name] = ty
            if (needsSsaSlot(ty)) return@forEach
            val ptr = fresh()
            sb.appendLine("  $ptr = memref.alloca() : memref<1x$ty>")
            val z = zero(ty)
            sb.appendLine("  memref.store $z, $ptr[${indexZero()}] : memref<1x$ty>")
            storage[slot.name] = ptr to ty
        }

        val exit = label()
        currentExit = exit
        emitBlock(f.fn.body)
        if (!blockTerminated) {
            val value = f.fn.body.tail?.let { emitExpr(it) }
            if (retTy == null) {
                sb.appendLine("  cf.br $exit")
            } else {
                sb.appendLine("  cf.br $exit(${value?.first ?: zero(retTy)} : $retTy)")
            }
        }

        if (retTy == null) {
            sb.appendLine("$exit:")
            sb.appendLine("  return")
        } else {
            sb.appendLine("$exit(%ret : $retTy):")
            sb.appendLine("  return %ret : $retTy")
        }
        sb.appendLine("}")
        sb.appendLine()
        currentExit = null
        currentRetTy = null
    }

    /**
     * GPU 阶段 2：为一个 @gpu.kernel 函数发射独立设备模块。
     *
     * 设备侧 ABI 固定（与 runtime 阶段 1 对齐）：
     *   gpu.func @lume_kernel(%out: memref<1xi64>, %p0..%p3: i64) kernel
     * 参数少于 4 个补 0，多于 4 个在语义层已拒绝。函数体复用 emitBlockValue，
     * 得到 i64 结果后 store 进 %out；kernel 含 !llvm.ptr/struct 等宿主方言时
     * 跳过（明确报错），避免把不可降级的操作带进 NVVM 链路。
     *
     * 用 sb 的长度快照 + truncate 把设备代码搬到 gpuModules，不污染主 module；
     * SSA 计数共享是安全的（各 module 独立命名空间），但 env/storage 必须快照恢复，
     * 因为紧随其后的主模块 emitFn 会重新初始化它们。
     */
    private fun emitGpuModule(f: FnDecl, retTy: String?) {
        if (retTy == null || retTy != "i64") {
            throw MlirEmitException("@gpu.kernel ${f.name} 的返回槽当前只支持 i64（设备 ABI 限制）")
        }
        val params = f.fn.sig.params
        if (params.size > 4) {
            throw MlirEmitException("@gpu.kernel ${f.name} 最多 4 个标量参数（设备 ABI 限制）")
        }
        if (params.any { mlirType(it.ty) != "i64" }) {
            throw MlirEmitException("@gpu.kernel ${f.name} 当前只支持 i64 参数（阶段 2 最小实现）")
        }

        val savedEnv = LinkedHashMap(env)
        val savedTypes = LinkedHashMap(varTypes)
        val savedStorage = LinkedHashMap(storage)
        val savedTerminated = blockTerminated
        val savedExit = currentExit
        val savedRetTy = currentRetTy
        val sbStart = sb.length

        try {
            env = LinkedHashMap()
            varTypes = LinkedHashMap()
            storage = LinkedHashMap()
            blockTerminated = false
            currentExit = null
            currentRetTy = retTy

            params.forEachIndexed { i, p ->
                env[p.name] = "%p$i"
                varTypes[p.name] = "i64"
            }

            gpuModules.appendLine("gpu.module @lume_gpu_kernels {")
            gpuModules.appendLine("  gpu.func @lume_kernel(%out: memref<1xi64>, %p0: i64, %p1: i64, %p2: i64, %p3: i64) kernel {")

            val result = emitBlockValue(f.fn.body)
                ?: throw MlirEmitException("@gpu.kernel ${f.name} 的函数体没有 i64 结果")
            if (result.second != "i64") {
                throw MlirEmitException("@gpu.kernel ${f.name} 的结果类型为 ${result.second}，设备 ABI 要求 i64")
            }
            val deviceBody = sb.substring(sbStart)
            sb.setLength(sbStart)

            deviceBody.lines().filter { it.isNotBlank() }.forEach { gpuModules.appendLine("  $it") }
            val c0 = fresh()
            gpuModules.appendLine("    $c0 = arith.constant 0 : index")
            gpuModules.appendLine("    memref.store ${result.first}, %out[$c0] : memref<1xi64>")
            gpuModules.appendLine("    gpu.return")
            gpuModules.appendLine("  }")
            gpuModules.appendLine("}")
            gpuModules.appendLine()
        } finally {
            // emitBlockValue 的副作用代码已随 sb truncate 清除；状态必须恢复给主模块 emitFn。
            env = savedEnv
            varTypes = savedTypes
            storage = savedStorage
            blockTerminated = savedTerminated
            currentExit = savedExit
            currentRetTy = savedRetTy
        }
    }

    private fun emitConstInit(b: Binding) {
        val savedEnv = LinkedHashMap(env)
        val savedTypes = LinkedHashMap(varTypes)
        val savedStorage = LinkedHashMap(storage)
        env = LinkedHashMap(); varTypes = LinkedHashMap(); storage = LinkedHashMap()

        val ty = constTypes[b.name] ?: "i64"
        // 数组常量必须用 memref.global 静态存储：若用 emitArrayLit 的 memref.alloca，
        // 描述符指向函数栈帧，func.call 返回后悬空，后续调用覆盖同一栈区导致数据错乱。
        // 元素须为字面量才能生成 dense<>；非常量元素回退原路径（调用方保证只读）。
        val lit = b.value as? ArrayLit
        val allLiteral = lit?.elements?.all { it is IntLit || it is FloatLit || it is BoolLit } == true
        if (lit != null && allLiteral && ty.startsWith("memref<")) {
            val dense = lit.elements.joinToString(", ") {
                when (it) {
                    is IntLit -> "${it.value}"
                    is FloatLit -> "${it.value}"
                    is BoolLit -> if (it.value) "1" else "0"
                    else -> "0" // allLiteral 已保证不会走到
                }
            }
            val gname = "__lume_const_${b.name}_data"
            arrayGlobals.appendLine("  memref.global \"private\" constant @$gname : $ty = dense<[$dense]> {alignment = 64}")
            sb.appendLine("func.func @__lume_const_${b.name}() -> $ty {")
            sb.appendLine("  %g = memref.get_global @$gname : $ty")
            sb.appendLine("  return %g : $ty")
            sb.appendLine("}")
        } else {
            fallbackConstInit(b, ty)
        }
        sb.appendLine()

        env = savedEnv; varTypes = savedTypes; storage = savedStorage
    }

    /** 非字面量元素常量的回退路径（保留原行为）。 */
    private fun fallbackConstInit(b: Binding, ty: String) {
        sb.appendLine("func.func @__lume_const_${b.name}() -> $ty {")
        val value = emitExpr(b.value)
        sb.appendLine("  return ${value?.first ?: zero(ty)} : $ty")
        sb.appendLine("}")
    }

    /** 供后端 JIT 调用的无参入口 */
    private fun emitMain(entry: String) {
        env = LinkedHashMap(); varTypes = LinkedHashMap(); storage = LinkedHashMap()
        sb.appendLine("func.func @main() -> i64 {")
        val ret = info.functionReturns[entry]?.let { mlirType(it) }?.takeIf { it.isNotEmpty() }
        if (ret == null) {
            sb.appendLine("  func.call @$entry() : () -> ()")
            sb.appendLine("  %r = arith.constant 0 : i64")
        } else {
            sb.appendLine("  %r = func.call @$entry() : () -> $ret")
            if (ret != "i64") {
                val cast = fresh()
                sb.appendLine("  $cast = arith.extsi %r : $ret to i64")
                sb.appendLine("  return $cast : i64")
                sb.appendLine("}")
                return
            }
        }
        sb.appendLine("  return %r : i64")
        sb.appendLine("}")
    }

    // ---------- 块与语句 ----------

    private fun emitBlock(b: Block) {
        for (s in b.stmts) {
            if (blockTerminated) break
            emitStmt(s)
        }
    }

    private fun emitStmt(s: Stmt) {
        when (s) {
            is Binding -> {
                val v = emitExpr(s.value) ?: return
                val ty = s.ty?.let { mlirType(it) } ?: v.second
                if (s.mutable) {
                    val ptr = fresh()
                    sb.appendLine("  $ptr = memref.alloca() : memref<1x$ty>")
                    sb.appendLine("  memref.store ${v.first}, $ptr[${indexZero()}] : memref<1x$ty>")
                    storage[s.name] = ptr to ty
                    varTypes[s.name] = ty
                } else {
                    env[s.name] = v.first
                    varTypes[s.name] = v.second
                }
            }
            is Assign -> {
                val value = emitExpr(s.value) ?: return
                val slot = storage[s.name]
                if (slot != null) {
                    sb.appendLine("  memref.store ${value.first}, ${slot.first}[${indexZero()}] : memref<1x${slot.second}>")
                } else {
                    // 语义分析已保证只有可变目标会被赋值；此处退化为重新绑定 SSA
                    env[s.name] = value.first
                    varTypes[s.name] = value.second
                }
            }
            is ReturnStmt -> {
                val exit = currentExit ?: throw MlirEmitException("return 出现在函数外")
                val retTy = currentRetTy
                if (s.value == null || retTy == null) {
                    sb.appendLine("  cf.br $exit")
                } else {
                    val value = emitExpr(s.value)
                    sb.appendLine("  cf.br $exit(${value?.first ?: zero(retTy)} : $retTy)")
                }
                blockTerminated = true
            }
            is ExprStmt -> emitExpr(s.expr)
        }
    }

    // ---------- 表达式 ----------

    private fun emitExpr(e: Expr): Pair<String, String>? = when (e) {
        is IntLit -> constant("${e.value}", "i64") to "i64"
        is FloatLit -> constant("${e.value}", "f64") to "f64"
        is BoolLit -> constant(if (e.value) "true" else "false", "i1") to "i1"
        is StrLit -> stringLiteral(e.value) to "!llvm.ptr"
        is ArrayLit -> emitArrayLit(e)
        is NilLit -> null
        is Ident -> emitIdent(e.name)
        is BinaryOp -> emitBinary(e)
        is UnaryOp -> emitUnary(e)
        is Call -> emitCall(e)
        is GpuCall -> emitGpuCall(e)
        is Index -> emitIndex(e)
        is Slice -> emitSlice(e)
        is Field -> emitField(e)
        is StructInit -> emitStructInit(e)
        is BlockExpr -> emitBlockValue(e.block)
        is IfExpr -> emitIf(e)
        is MatchExpr -> emitMatch(e)
        is ForExpr -> emitFor(e)
        is RangeExpr -> throw MlirEmitException("Range 只能出现在 for 的迭代位置")
        is FnExpr -> throw MlirEmitException("函数字面量暂未接入 MLIR 发射")
    }

    /**
     * Array[e1, e2, ...] -> memref.alloca + 逐元素 store。
     * 数组是可变内存（不是 SSA 聚合体），后续逐元素运算通过 linalg.generic 读写。
     */
    private fun emitArrayLit(e: ArrayLit): Pair<String, String> {
        if (e.elements.isEmpty()) throw MlirEmitException("数组字面量至少需要一个元素")
        val vals = e.elements.map { emitExpr(it) ?: throw MlirEmitException("数组元素没有值") }
        val elemTy = vals.first().second
        vals.drop(1).forEach {
            if (it.second != elemTy) {
                throw MlirEmitException("数组元素类型不一致：$elemTy / ${it.second}")
            }
        }
        val ty = arrayType(vals.size, elemTy)
        val ptr = fresh()
        sb.appendLine("  $ptr = ${alignedAlloca(ty)}")
        vals.forEachIndexed { i, v ->
            val idx = constant("$i", "index")
            sb.appendLine("  memref.store ${v.first}, $ptr[$idx] : $ty")
        }
        return ptr to ty
    }

    private fun emitIdent(name: String): Pair<String, String> {
        val slot = storage[name]
        if (slot != null) {
            val v = fresh()
            sb.appendLine("  $v = memref.load ${slot.first}[${indexZero()}] : memref<1x${slot.second}>")
            return v to slot.second
        }
        val local = env[name]
        if (local != null) return local to (varTypes[name] ?: "i64")
        val ty = constTypes[name] ?: throw MlirEmitException("未定义标识符: $name")
        val v = fresh()
        sb.appendLine("  $v = func.call @__lume_const_$name() : () -> $ty")
        return v to ty
    }

    private fun emitBlockValue(b: Block): Pair<String, String>? {
        val savedTerminated = blockTerminated
        emitBlock(b)
        val result = b.tail?.let { emitExpr(it) }
        blockTerminated = savedTerminated
        return result
    }

    private fun emitUnary(e: UnaryOp): Pair<String, String> {
        val x = emitExpr(e.operand) ?: throw MlirEmitException("一元运算的操作数没有值")
        if (e.op == "!") {
            val t = constant("true", "i1")
            val v = fresh()
            sb.appendLine("  $v = arith.xori ${x.first}, $t : i1")
            return v to "i1"
        }
        if (e.op == "-") {
            if (isFloat(x.second)) {
                val v = fresh()
                sb.appendLine("  $v = arith.negf ${x.first} : ${x.second}")
                return v to x.second
            }
            val z = constant("0", x.second)
            val v = fresh()
            sb.appendLine("  $v = arith.subi $z, ${x.first} : ${x.second}")
            return v to x.second
        }
        throw MlirEmitException("未知一元运算符: ${e.op}")
    }

    private fun emitBinary(e: BinaryOp): Pair<String, String> {
        val l = emitExpr(e.lhs) ?: throw MlirEmitException("二元运算左值无效")
        val r = emitExpr(e.rhs) ?: throw MlirEmitException("二元运算右值无效")
        // 数组逐元素运算：linalg.generic + 1D affine map。数组+数组或数组+标量广播。
        if (parseArrayType(l.second) != null || parseArrayType(r.second) != null) {
            return emitArrayBinary(e.op, l, r)
        }
        var ty = l.second
        if (ty != r.second && isFloat(r.second)) ty = r.second
        val cmpInt = mapOf(
            "==" to "eq", "!=" to "ne", "<" to "slt",
            "<=" to "sle", ">" to "sgt", ">=" to "sge"
        )[e.op]
        val cmpFloat = mapOf(
            "==" to "oeq", "!=" to "one", "<" to "olt",
            "<=" to "ole", ">" to "ogt", ">=" to "oge"
        )[e.op]
        when {
            cmpInt != null && !isFloat(ty) -> {
                val v = fresh()
                sb.appendLine("  $v = arith.cmpi $cmpInt, ${l.first}, ${r.first} : $ty")
                return v to "i1"
            }
            cmpFloat != null || cmpInt != null -> {
                val pred = mapOf(
                    "==" to "oeq", "!=" to "one", "<" to "olt",
                    "<=" to "ole", ">" to "ogt", ">=" to "oge"
                )[e.op] ?: throw MlirEmitException("未知浮点比较: ${e.op}")
                val v = fresh()
                sb.appendLine("  $v = arith.cmpf $pred, ${l.first}, ${r.first} : $ty")
                return v to "i1"
            }
            e.op == "&&" || e.op == "||" -> {
                val v = fresh()
                val name = if (e.op == "&&") "andi" else "ori"
                sb.appendLine("  $v = arith.$name ${l.first}, ${r.first} : i1")
                return v to "i1"
            }
            else -> {
                val name = when (e.op) {
                    "+" -> if (isFloat(ty)) "addf" else "addi"
                    "-" -> if (isFloat(ty)) "subf" else "subi"
                    "*" -> if (isFloat(ty)) "mulf" else "muli"
                    "/" -> if (isFloat(ty)) "divf" else "divsi"
                    "%" -> if (isFloat(ty)) "remf" else "remsi"
                    else -> throw MlirEmitException("未知二元运算符: ${e.op}")
                }
                val v = fresh()
                sb.appendLine("  $v = arith.$name ${l.first}, ${r.first} : $ty")
                return v to ty
            }
        }
    }

    /**
     * 一维数组逐元素二则运算：发射 linalg.generic。
     * 数组+数组 -> ins 两个 memref + 1D map；数组+标量 -> 标量用 0D map 广播。
     * 结果写入新分配的 outs memref，返回该 memref SSA（类型 memref<NxT>）。
     */
    private fun emitArrayBinary(op: String, l: Pair<String, String>, r: Pair<String, String>): Pair<String, String> {
        val lArr = parseArrayType(l.second)
        val rArr = parseArrayType(r.second)
        if (lArr == null && rArr == null) throw MlirEmitException("数组运算至少一侧是数组")
        val (len, elemTy) = lArr ?: rArr!!
        if (rArr != null && rArr.first != len) {
            throw MlirEmitException("数组长度不一致：${lArr?.first} / ${rArr.first}（阶段一只支持等长）")
        }
        val name = when (op) {
            "+" -> if (isFloat(elemTy)) "addf" else "addi"
            "-" -> if (isFloat(elemTy)) "subf" else "subi"
            "*" -> if (isFloat(elemTy)) "mulf" else "muli"
            "/" -> if (isFloat(elemTy)) "divf" else "divsi"
            else -> throw MlirEmitException("数组只支持 + - * /，实际 $op")
        }
        val outTy = arrayType(len, elemTy)
        val out = fresh()
        sb.appendLine("  $out = ${alignedAlloca(outTy)}")

        val insValues = mutableListOf<String>()
        val insTypes = mutableListOf<String>()
        val maps = mutableListOf<String>()
        // linalg.generic 的每个 ins operand（含 0D 标量）都作为 bb 参数传入，顺序与 ins 一致。
        insValues += l.first; insTypes += l.second; maps += if (lArr != null) "#map1d" else "#map0d"
        insValues += r.first; insTypes += r.second; maps += if (rArr != null) "#map1d" else "#map0d"
        maps += "#map1d"

        sb.appendLine(
            "  linalg.generic {indexing_maps = [${maps.joinToString(", ")}], " +
                "iterator_types = [\"parallel\"]} " +
                "ins(${insValues.joinToString(", ")} : ${insTypes.joinToString(", ")}) " +
                "outs($out : $outTy) {"
        )
        sb.appendLine("  ^bb0(%lhs: $elemTy, %rhs: $elemTy, %.out: $elemTy):")
        val result = fresh()
        sb.appendLine("    $result = arith.$name %lhs, %rhs : $elemTy")
        sb.appendLine("    linalg.yield $result : $elemTy")
        sb.appendLine("  }")
        return out to outTy
    }

    /**
     * 阶段三：array.vadd/vmul(a, b) -> vector.transfer_read + arith.* on vector + transfer_write。
     * 整条向量宽度等于编译期数组长度，由 pipeline 的 convert-vector-to-llvm 降级。
     */
    private fun emitVectorBinary(op: String, e: Call): Pair<String, String> {
        if (e.args.size != 2) throw MlirEmitException("array.$op 需要 2 个数组参数")
        val a = emitExpr(e.args[0]) ?: throw MlirEmitException("array.$op 左数组没有值")
        val b = emitExpr(e.args[1]) ?: throw MlirEmitException("array.$op 右数组没有值")
        val arrA = parseArrayType(a.second) ?: throw MlirEmitException("array.$op 左参数必须是数组")
        val arrB = parseArrayType(b.second) ?: throw MlirEmitException("array.$op 右参数必须是数组")
        val (n, elemTy) = arrA
        if (arrB.first != n || arrB.second != elemTy) {
            throw MlirEmitException("array.$op 要求等长同元素类型：$n x $elemTy / ${arrB.first} x ${arrB.second}")
        }
        val vecTy = "vector<${n}x$elemTy>"
        val outTy = arrayType(n, elemTy)
        val out = fresh()
        val zero = constant(if (isFloat(elemTy)) "0.0" else "0", elemTy)
        val c0 = constant("0", "index")
        sb.appendLine("  $out = ${alignedAlloca(outTy)}")
        val va = fresh()
        val vb = fresh()
        sb.appendLine("  $va = vector.transfer_read ${a.first}[$c0], $zero : ${a.second}, $vecTy")
        sb.appendLine("  $vb = vector.transfer_read ${b.first}[$c0], $zero : ${b.second}, $vecTy")
        val vr = fresh()
        val arithOp = when (op) {
            "vadd" -> if (isFloat(elemTy)) "addf" else "addi"
            "vmul" -> if (isFloat(elemTy)) "mulf" else "muli"
            else -> throw MlirEmitException("未知向量运算: $op")
        }
        sb.appendLine("  $vr = arith.$arithOp $va, $vb : $vecTy")
        sb.appendLine("  vector.transfer_write $vr, $out[$c0] : $vecTy, $outTy")
        return out to outTy
    }

    /**
     * 原地逐元素运算 `array.iadd/imul(a, b)`：把结果写回 a 的 buffer，不新分配 memref。
     * 左数组同时作为 linalg.generic 的 ins[0] 和 outs[0]，逐元素并行读写同一位置是合法的。
     * 因为 memref 是引用语义，返回的 SSA 就是 a 自身，后续对 a 的读取自然看到更新后的值。
     */
    private fun emitInplaceBinary(op: String, e: Call): Pair<String, String> {
        if (e.args.size != 2) throw MlirEmitException("array.$op 需要 2 个数组参数")
        val a = emitExpr(e.args[0]) ?: throw MlirEmitException("array.$op 左数组没有值")
        val b = emitExpr(e.args[1]) ?: throw MlirEmitException("array.$op 右数组没有值")
        val arrA = parseArrayType(a.second) ?: throw MlirEmitException("array.$op 左参数必须是数组")
        val arrB = parseArrayType(b.second) ?: throw MlirEmitException("array.$op 右参数必须是数组")
        val (n, elemTy) = arrA
        if (arrB.first != n || arrB.second != elemTy) {
            throw MlirEmitException("array.$op 要求等长同元素类型：$n x $elemTy / ${arrB.first} x ${arrB.second}")
        }
        val arithOp = when (op) {
            "iadd" -> if (isFloat(elemTy)) "addf" else "addi"
            "imul" -> if (isFloat(elemTy)) "mulf" else "muli"
            else -> throw MlirEmitException("未知原地运算: $op")
        }
        val outTy = arrayType(n, elemTy)
        sb.appendLine(
            "  linalg.generic {indexing_maps = [#map1d, #map1d, #map1d], " +
                "iterator_types = [\"parallel\"]} " +
                "ins(${a.first}, ${b.first} : ${a.second}, ${b.second}) " +
                "outs(${a.first} : $outTy) {"
        )
        sb.appendLine("  ^bb0(%lhs: $elemTy, %rhs: $elemTy, %.out: $elemTy):")
        val result = fresh()
        sb.appendLine("    $result = arith.$arithOp %lhs, %rhs : $elemTy")
        sb.appendLine("    linalg.yield $result : $elemTy")
        sb.appendLine("  }")
        // 返回左数组 SSA 本身：memref 引用语义，不产生新分配。
        return a.first to outTy
    }

    /**
     * SLEEF 批量数学 `array.sin/cos/exp/log/sqrt(a)`：
     * 把 f64 数组的连续 buffer 同时作为 src/dst 传给 runtime 的 batch8 ABI，
     * 原地写回并返回同一 memref SSA（零分配）。
     */
    private fun emitMathBatch(op: String, e: Call): Pair<String, String> {
        if (e.args.size != 1) throw MlirEmitException("array.$op 需要 1 个数组参数")
        val a = emitExpr(e.args[0]) ?: throw MlirEmitException("array.$op 参数没有值")
        val arrA = parseArrayType(a.second)
            ?: throw MlirEmitException("array.$op 只接受 Array<f64>，实际 ${a.second}")
        val (n, elemTy) = arrA
        if (elemTy != "f64") {
            throw MlirEmitException("array.$op 只接受 Array<f64>（SLEEF batch8 为 f64 ABI），实际 $elemTy")
        }
        val sym = ArrayBuiltins.mathSymbol(op)
        // memref -> 连续地址(index) -> i64 -> !llvm.ptr
        val idx = fresh()
        sb.appendLine("  $idx = memref.extract_aligned_pointer_as_index ${a.first} : ${a.second} -> index")
        val raw = fresh()
        sb.appendLine("  $raw = builtin.unrealized_conversion_cast $idx : index to i64")
        val ptr = fresh()
        sb.appendLine("  $ptr = llvm.inttoptr $raw : i64 to !llvm.ptr")
        val cn = constant(n.toString(), "i64")
        sb.appendLine("  func.call @$sym($ptr, $ptr, $cn) : (!llvm.ptr, !llvm.ptr, i64) -> ()")
        return a.first to a.second
    }

    /**
     * array.dot(a, b) -> i64：把两个 Array<i64> 的连续 buffer 直接交给 Zig runtime 的
     * 4 路 SIMD 点积，避免 linalg 降级出来的标量循环。静态长度不等直接编译期拒绝。
     */
    private fun emitArrayDot(e: Call): Pair<String, String> {
        if (e.args.size != 2) throw MlirEmitException("array.dot 需要 2 个数组参数")
        val emitted = e.args.map { emitExpr(it) ?: throw MlirEmitException("array.dot 参数没有值") }
        val arrays = emitted.map {
            parseArrayType(it.second)
                ?: throw MlirEmitException("array.dot 只接受 Array<i64>，实际 ${it.second}")
        }
        arrays.forEach { (n, elemTy) ->
            if (elemTy != "i64") throw MlirEmitException("array.dot 只接受 Array<i64>，实际 $elemTy")
            if (n != arrays[0].first) {
                throw MlirEmitException("array.dot 两侧长度不等：${arrays[0].first} / $n")
            }
        }
        val ptrs = emitted.map { (v, ty) ->
            val idx = fresh()
            sb.appendLine("  $idx = memref.extract_aligned_pointer_as_index $v : $ty -> index")
            val raw = fresh()
            sb.appendLine("  $raw = builtin.unrealized_conversion_cast $idx : index to i64")
            val p = fresh()
            sb.appendLine("  $p = llvm.inttoptr $raw : i64 to !llvm.ptr")
            p
        }
        val cn = constant(arrays[0].first.toString(), "i64")
        val res = fresh()
        sb.appendLine(
            "  $res = func.call @${ArrayBuiltins.dotSymbol}(${ptrs[0]}, ${ptrs[1]}, $cn) " +
                ": (!llvm.ptr, !llvm.ptr, i64) -> i64"
        )
        return res to "i64"
    }

    private fun emitCall(e: Call): Pair<String, String>? {
        val strSpec = StrBuiltins.of(e)
        if (strSpec != null) return emitStrCall(e, strSpec)
        val reduce = ArrayBuiltins.of(e)
        if (reduce != null) return emitArrayReduce("array.$reduce", e)
        val vectorOp = ArrayBuiltins.vectorOp(e)
        if (vectorOp != null) return emitVectorBinary(vectorOp, e)
        val inplaceOp = ArrayBuiltins.inplaceOp(e)
        if (inplaceOp != null) return emitInplaceBinary(inplaceOp, e)
        val mathOp = ArrayBuiltins.mathOp(e)
        if (mathOp != null) return emitMathBatch(mathOp, e)
        if (ArrayBuiltins.dotOp(e)) return emitArrayDot(e)
        val name = (e.callee as? Ident)?.name
            ?: throw MlirEmitException("只支持直接调用具名函数")
        if (name == "println") {
            e.args.forEach { emitExpr(it) }
            return null
        }
        val args = e.args.map { emitExpr(it) ?: throw MlirEmitException("调用参数没有值") }
        val values = args.joinToString(", ") { it.first }
        val argTypes = args.joinToString(", ") { it.second }
        val ret = info.functionReturns[name]?.let { mlirType(it) }?.takeIf { it.isNotEmpty() }
        return if (ret == null) {
            sb.appendLine("  func.call @$name($values) : ($argTypes) -> ()")
            null
        } else {
            val v = fresh()
            sb.appendLine("  $v = func.call @$name($values) : ($argTypes) -> $ret")
            v to ret
        }
    }

    /**
     * str.<name>(...) -> StringZilla 外部调用。
     * 字符串字面量直接用全局数组长度；其他 ptr 通过 @lume_str_len 取长度（Lume 字符串均以 NUL 结尾）。
     */
    private fun emitStrCall(e: Call, spec: StrBuiltins.Spec): Pair<String, String> {
        if (e.args.size != spec.arity) {
            throw MlirEmitException("str 内建需要 ${spec.arity} 个参数，实际 ${e.args.size} 个")
        }
        // hash 的第二个参数是 seed，bytesum/utf8_count/grapheme_count/word_count/sentence_count 只有一个字符串参数。
        val stringArgCount = if (spec.symbol in setOf(
                "lume_str_hash", "lume_str_bytesum", "lume_str_utf8_count",
                "lume_str_grapheme_count", "lume_str_word_count", "lume_str_sentence_count",
                "lume_str_to_lower", "lume_str_to_upper"
            )) 1 else 2
        val emitted = e.args.mapIndexed { i, arg ->
            val v = emitExpr(arg) ?: throw MlirEmitException("str 参数没有值")
            if (i >= stringArgCount) return@mapIndexed v.first to null
            if (v.second != "!llvm.ptr") {
                throw MlirEmitException("str 内建只接受字符串参数，实际 ${v.second}")
            }
            val len = if (arg is StrLit) {
                constant(arg.value.toByteArray(Charsets.UTF_8).size.toString(), "i64")
            } else {
                val l = fresh()
                sb.appendLine("  $l = func.call @lume_str_len(${v.first}) : (!llvm.ptr) -> i64")
                l
            }
            v.first to len
        }
        val values = mutableListOf<String>()
        val types = mutableListOf<String>()
        fun addStr(i: Int) {
            values += emitted[i].first; types += "!llvm.ptr"
            values += emitted[i].second!!; types += "i64"
        }
        when (spec.symbol) {
            "lume_str_hash" -> {
                addStr(0)
                val seed = emitExpr(e.args[1]) ?: throw MlirEmitException("hash seed 没有值")
                values += asI64(EmitValue(seed.first, seed.second)); types += "i64"
            }
            "lume_str_bytesum", "lume_str_utf8_count",
            "lume_str_grapheme_count", "lume_str_word_count", "lume_str_sentence_count",
            "lume_str_to_lower", "lume_str_to_upper" -> addStr(0)
            else -> { addStr(0); addStr(1) }
        }
        val v = fresh()
        sb.appendLine(
            "  $v = func.call @${spec.symbol}(${values.joinToString(", ")}) : " +
                "(${types.joinToString(", ")}) -> ${spec.mlirResult}"
        )
        return when {
            spec.mlirResult == spec.result -> v to spec.result
            spec.mlirResult == "!llvm.ptr" -> v to "!llvm.ptr"
            spec.mlirResult == "i32" && spec.result == "bool" -> {
                val b = fresh()
                sb.appendLine("  $b = arith.trunci $v : i32 to i1")
                b to "i1"
            }
            spec.mlirResult == "i32" -> {
                val w = fresh()
                sb.appendLine("  $w = arith.extsi $v : i32 to i64")
                w to "i64"
            }
            else -> v to spec.result
        }
    }

    /** 把任意标量按位塞进 i64，供统一 kernel ABI 使用。 */
    private fun asI64(v: EmitValue): String {
        var value = v.value
        var type = v.type
        if (type == "f32") {
            val extended = fresh()
            sb.appendLine("  $extended = arith.extf $value : f32 to f64")
            value = extended
            type = "f64"
        }
        if (type == "f64") {
            val bits = fresh()
            sb.appendLine("  $bits = arith.bitcast $value : f64 to i64")
            return bits
        }
        if (type in setOf("i1", "i8", "i16", "i32")) {
            val wide = fresh()
            sb.appendLine("  $wide = arith.extsi $value : $type to i64")
            return wide
        }
        return value
    }

    private data class EmitValue(val value: String, val type: String)

    /**
     * gpu kernel(args) —— 语法与后端无关。
     * 发射成一次 @lume_gpu_launch_i64 调用；运行时按 CUDA -> oneAPI -> Vulkan 选择后端，
     * 找不到任何 GPU 库时自动 CPU 回落到同一个 kernel。
     */
    private fun emitGpuCall(e: GpuCall): Pair<String, String>? {
        val name = (e.callee as? Ident)?.name
            ?: throw MlirEmitException("gpu 调用只支持具名 kernel")
        val args = e.args.map { emitExpr(it) ?: throw MlirEmitException("GPU 参数没有值") }

        val values = mutableListOf<String>()
        values += stringLiteral(name)
        values += constant("${e.grid}", "i64")
        for (i in 0 until 4) {
            values += if (i < args.size) asI64(EmitValue(args[i].first, args[i].second))
                      else constant("0", "i64")
        }
        val argTypes = listOf("!llvm.ptr") + List(5) { "i64" }
        val ret = info.functionReturns[name]?.let { mlirType(it) }?.takeIf { it.isNotEmpty() }
        if (ret == null || ret == "unit") {
            sb.appendLine("  func.call @lume_gpu_launch_i64(${values.joinToString(", ")}) : (${argTypes.joinToString(", ")}) -> i64")
            return null
        }
        val v = fresh()
        sb.appendLine("  $v = func.call @lume_gpu_launch_i64(${values.joinToString(", ")}) : (${argTypes.joinToString(", ")}) -> i64")
        if (ret == "f64") {
            val f = fresh()
            sb.appendLine("  $f = arith.bitcast $v : i64 to f64")
            return f to "f64"
        }
        return v to "i64"
    }

    /**
     * 边界检查消除：能静态证明 0 <= i < len 时不发 cf.assert，否则安全模式下发。
     * 两类可证明的下标：
     *   1) 整数字面量，且编译期与数组静态长度比较合法；
     *   2) 循环归纳变量，其范围 [lo,hi) 满足 lo>=0 && hi<=len，且 SSA 未被重绑。
     */
    private fun indexProvenSafe(e: Index, len: Int): Boolean {
        val ix = e.index
        if (ix is IntLit) return ix.value in 0L until len.toLong()
        if (ix is Ident) {
            val b = inductionBounds[ix.name] ?: return false
            if (b.lo < 0 || b.hi > len.toLong()) return false
            // 变量被重新赋值后 env 里不再是归纳变量的原始 SSA，不能消除
            return env[ix.name] == b.ssa
        }
        return false
    }

    private fun emitBoundsCheck(idx: String, len: Int) {
        val c0 = constant("0", "index")
        val cn = constant("$len", "index")
        val ge = fresh()
        sb.appendLine("  $ge = arith.cmpi sge, $idx, $c0 : index")
        val lt = fresh()
        sb.appendLine("  $lt = arith.cmpi slt, $idx, $cn : index")
        val ok = fresh()
        sb.appendLine("  $ok = arith.andi $ge, $lt : i1")
        sb.appendLine("  cf.assert $ok, \"lume: array index out of bounds\"")
    }

    private fun emitIndex(e: Index): Pair<String, String> {
        val target = emitExpr(e.target) ?: throw MlirEmitException("索引目标没有值")
        val index = emitExpr(e.index) ?: throw MlirEmitException("索引下标没有值")
        val arr = parseArrayType(target.second)
        if (arr != null) {
            // 数组索引：memref.load，下标必须是 index 类型。
            val idx = if (index.second == "index") index.first else {
                val cast = fresh()
                sb.appendLine("  $cast = arith.index_cast ${index.first} : ${index.second} to index")
                cast
            }
            if (boundsCheck && !indexProvenSafe(e, arr.first)) emitBoundsCheck(idx, arr.first)
            val v = fresh()
            sb.appendLine("  $v = memref.load ${target.first}[$idx] : ${target.second}")
            return v to arr.second
        }
        val elemTy = target.second.removePrefix("!llvm.ptr<").removeSuffix(">").ifEmpty { "i64" }
        val v = fresh()
        sb.appendLine("  $v = llvm.load ${target.first} : !llvm.ptr -> $elemTy")
        return v to elemTy
    }

    /**
     * a[l:r] -> memref.subview，只改 offset/size/stride，不拷贝元素。
     * 阶段二要求边界为整数字面量，使结果 memref 的静态形状可在编译期确定。
     */
    private fun emitSlice(e: Slice): Pair<String, String> {
        val target = emitExpr(e.target) ?: throw MlirEmitException("切片目标没有值")
        val arr = parseArrayType(target.second)
            ?: throw MlirEmitException("切片目标必须是数组，实际 ${target.second}")
        val from = e.from as? IntLit ?: throw MlirEmitException("切片下界必须是整数字面量")
        val to = e.to as? IntLit ?: throw MlirEmitException("切片上界必须是整数字面量")
        val lo = from.value.toInt()
        val hi = to.value.toInt()
        if (lo < 0 || hi > arr.first || lo >= hi) {
            throw MlirEmitException("切片越界或空区间：[${lo}:${hi}] 超出长度 ${arr.first}")
        }
        val size = hi - lo
        val outTy = "memref<${size}x${arr.second}, strided<[1], offset: $lo>>"
        // 静态 offset/size/stride 必须写成整数属性；写成 SSA 会让结果类型变成动态 memref<?xT>。
        val v = fresh()
        sb.appendLine("  $v = memref.subview ${target.first}[$lo] [$size] [1] : ${target.second} to $outTy")
        return v to outTy
    }

    /**
     * array.sum / array.mean -> linalg.generic reduction iterator，零拷贝读取源数组。
     * sum 返回元素类型；mean 把整数和转为 f64 后除以元素个数。
     */
    private fun emitArrayReduce(name: String, e: Call): Pair<String, String> {
        val arg = e.args.firstOrNull() ?: throw MlirEmitException("$name 需要 1 个数组参数")
        val a = emitExpr(arg) ?: throw MlirEmitException("$name 的数组参数没有值")
        val arr = parseArrayType(a.second)
            ?: throw MlirEmitException("$name 只接受数组，实际 ${a.second}")
        val elemTy = arr.second
        val outTy = "memref<$elemTy>"
        val out = fresh()
        sb.appendLine("  $out = memref.alloca() : $outTy")
        sb.appendLine("  memref.store ${constant(if (isFloat(elemTy)) "0.0" else "0", elemTy)}, $out[] : $outTy")
        sb.appendLine(
            "  linalg.generic {indexing_maps = [#map1d, #map0d], " +
                "iterator_types = [\"reduction\"]} " +
                "ins(${a.first} : ${a.second}) outs($out : $outTy) {"
        )
        sb.appendLine("  ^bb0(%in: $elemTy, %.out: $elemTy):")
        val sum = fresh()
        val op = if (isFloat(elemTy)) "addf" else "addi"
        sb.appendLine("    $sum = arith.$op %in, %.out : $elemTy")
        sb.appendLine("    linalg.yield $sum : $elemTy")
        sb.appendLine("  }")
        val total = fresh()
        sb.appendLine("  $total = memref.load $out[] : $outTy")
        if (name == "array.sum") return total to elemTy

        val asF64 = when (elemTy) {
            "f64" -> total
            "f32" -> fresh().also { sb.appendLine("  $it = arith.extf $total : f32 to f64") }
            else -> fresh().also { sb.appendLine("  $it = arith.sitofp $total : $elemTy to f64") }
        }
        val divisor = constant("${arr.first.toDouble()}", "f64")
        val mean = fresh()
        sb.appendLine("  $mean = arith.divf $asF64, $divisor : f64")
        return mean to "f64"
    }

    /** 从 MLIR struct 类型反查 struct 名，用于字段索引。 */
    private fun structNameOf(ty: String): String? =
        info.structFields.keys.firstOrNull { mlirStructType(it) == ty }

    private fun emitField(e: Field): Pair<String, String> {
        val target = emitExpr(e.target) ?: throw MlirEmitException("字段访问目标没有值")
        if (e.name == "len" && target.second == "!llvm.ptr") {
            return constant("0", "i64") to "i64"
        }
        val name = structNameOf(target.second)
            ?: throw MlirEmitException("字段访问目标不是已知 struct: ${target.second}")
        val fields = info.structFields[name]!!
        val idx = fields.indexOfFirst { it.name == e.name }
        if (idx < 0) throw MlirEmitException("struct $name 没有字段 ${e.name}")
        val v = fresh()
        // MLIR 23 的 llvm.extractvalue 结果类型由聚合体推导，不能写 `-> i64`。
        sb.appendLine("  $v = llvm.extractvalue ${target.first}[$idx] : ${target.second}")
        val fieldTy = mlirFieldType(fields[idx].ty, name in info.structReprC)
        // struct 内部字段可能是 C 宽度（i32），但 Lume 标量运算统一用 i64，
        // 取出时显式扩展回默认宽度，避免函数边界类型不匹配。
        if (fieldTy != mlirType(fields[idx].ty)) {
            val wide = mlirType(fields[idx].ty)
            val adapted = fresh()
            if (isFloat(wide)) {
                sb.appendLine("  $adapted = arith.sitofp $v : $fieldTy to $wide")
            } else {
                sb.appendLine("  $adapted = arith.extsi $v : $fieldTy to $wide")
            }
            return adapted to wide
        }
        return v to fieldTy
    }

    private fun emitStructInit(e: StructInit): Pair<String, String> {
        val fields = info.structFields[e.name]
            ?: throw MlirEmitException("未知 struct: ${e.name}")
        val ty = mlirStructType(e.name)
        var agg = fresh()
        sb.appendLine("  $agg = llvm.mlir.undef : $ty")
        // 按源码给出的字段名查声明顺序索引，逐个 insertvalue，未给字段保持 undef。
        for ((fname, fexpr) in e.fields) {
            val idx = fields.indexOfFirst { it.name == fname }
            if (idx < 0) throw MlirEmitException("struct ${e.name} 没有字段 $fname")
            var value = emitExpr(fexpr) ?: throw MlirEmitException("struct 字段 $fname 没有值")
            // 字段声明类型可能与表达式推断类型不同（如 repr(C) 的 u32=i32，字面量恒为 i64）。
            val want = mlirFieldType(fields[idx].ty, e.name in info.structReprC)
            if (want != value.second) {
                val adapted = fresh()
                when {
                    isFloat(want) && !isFloat(value.second) ->
                        sb.appendLine("  $adapted = arith.sitofp ${value.first} : ${value.second} to $want")
                    !isFloat(want) && isFloat(value.second) ->
                        sb.appendLine("  $adapted = arith.fptosi ${value.first} : ${value.second} to $want")
                    else -> {
                        val w = mlirIntWidth(want)
                        val vw = mlirIntWidth(value.second)
                        if (w < vw) {
                            sb.appendLine("  $adapted = arith.trunci ${value.first} : ${value.second} to $want")
                        } else {
                            sb.appendLine("  $adapted = arith.extsi ${value.first} : ${value.second} to $want")
                        }
                    }
                }
                value = adapted to want
            }
            val next = fresh()
            // llvm.insertvalue 操作数顺序：值在前，聚合体在后；类型标注是聚合体类型。
            sb.appendLine("  $next = llvm.insertvalue ${value.first}, $agg[$idx] : $ty")
            agg = next
        }
        return agg to ty
    }

    private fun emitIf(e: IfExpr): Pair<String, String> {
        val cond = emitExpr(e.cond) ?: throw MlirEmitException("if 条件没有值")
        val thenLabel = label()
        val elseLabel = label()
        val mergeLabel = label()
        sb.appendLine("  cf.cond_br ${cond.first}, $thenLabel, $elseLabel")

        sb.appendLine("$thenLabel:")
        val thenValue = emitBlockValue(e.then)
        val thenTy = thenValue?.second ?: "i64"
        sb.appendLine("  cf.br $mergeLabel(${thenValue?.first ?: zero(thenTy)} : $thenTy)")

        sb.appendLine("$elseLabel:")
        val elseValue = e.elseBranch?.let { emitExpr(it) }
        val resultTy = elseValue?.second ?: thenTy
        sb.appendLine("  cf.br $mergeLabel(${elseValue?.first ?: zero(resultTy)} : $resultTy)")

        val result = fresh()
        sb.appendLine("$mergeLabel($result : $resultTy):")
        return result to resultTy
    }

    private fun emitFor(e: ForExpr): Pair<String, String> {
        val range = e.iter as? RangeExpr
        // 数组迭代：把 Array<T> 当作 0..N 的循环，循环变量由 memref.load 现场取元素。
        val arrayIter = if (range == null) {
            val a = emitExpr(e.iter) ?: throw MlirEmitException("for 迭代目标没有值")
            val parsed = parseArrayType(a.second)
                ?: throw MlirEmitException("for 只支持 Range 或 Array 迭代，实际 ${a.second}")
            a to parsed
        } else null
        // @unroll 只对字面量边界生效：affine.for 要求边界是 affine 表达式，
        // 且 affine-loop-unroll 只有在 trip count 已知时才能完全展开。
        // 非常量边界静默退化成 scf.for，保持原有语义。
        val unroll = e.annotations.any { it.name == "unroll" }
        val loLit = if (arrayIter == null) (range!!.from as? IntLit)?.value else 0L
        val hiLit = if (arrayIter != null) arrayIter.second.first.toLong()
        else (range!!.to as? IntLit)?.value?.let { if (range.inclusive) it + 1 else it }
        val trip = if (loLit != null && hiLit != null) hiLit - loLit else null
        // 常量边界默认走 affine.for，让 affine-loop-unroll / vectorize 能看见循环。
        // 但 pipeline 用 unroll-factor=-1 全展开，所以 trip count 超过 16 且无显式
        // @unroll 时退回 scf.for，避免把大循环炸成上千条指令。
        val affineMode = trip != null && (if (unroll) trip >= 1 else trip in 1L..16L)

        val lo: Pair<String, String>
        var hi: Pair<String, String>
        if (affineMode) {
            // 直接生成 index 类型常量，省掉 index_cast，让边界成为干净的 affine symbol。
            lo = constant(loLit.toString(), "index") to "index"
            hi = constant(hiLit.toString(), "index") to "index"
        } else if (arrayIter != null) {
            lo = constant("0", "index") to "index"
            hi = constant("${arrayIter.second.first}", "index") to "index"
        } else {
            lo = emitExpr(range!!.from) ?: throw MlirEmitException("Range 起点无效")
            hi = emitExpr(range.to) ?: throw MlirEmitException("Range 终点无效")
            if (range.inclusive) {
                val one = constant("1", hi.second)
                val next = fresh()
                sb.appendLine("  $next = arith.addi ${hi.first}, $one : ${hi.second}")
                hi = next to hi.second
            }
        }
        val init = constant("0", "i64")
        val result = fresh()
        if (affineMode) {
            sb.appendLine(
                "  $result = affine.for %i = ${lo.first} to ${hi.first} " +
                    "iter_args(%acc = $init) -> i64 {"
            )
        } else {
            fun asIndex(value: String, ty: String): String {
                if (ty == "index") return value
                val v = fresh()
                sb.appendLine("  $v = arith.index_cast $value : $ty to index")
                return v
            }
            val step = constant("1", "i64")
            val loIdx = asIndex(lo.first, lo.second)
            val hiIdx = asIndex(hi.first, hi.second)
            val stepIdx = asIndex(step, "i64")
            sb.appendLine(
                "  $result = scf.for %i = $loIdx to $hiIdx step $stepIdx " +
                    "iter_args(%acc = $init) -> i64 {"
            )
        }

        val savedEnv = LinkedHashMap(env)
        val savedTypes = LinkedHashMap(varTypes)
        val savedStorage = LinkedHashMap(storage)
        val savedBounds = LinkedHashMap(inductionBounds)
        val loopVar = fresh()
        sb.appendLine("  $loopVar = arith.index_cast %i : index to i64")

        when (val pat = e.pattern) {
            is VarPat -> {
                if (arrayIter != null) {
                    val elemTy = arrayIter.second.second
                    val element = fresh()
                    sb.appendLine("  $element = memref.load ${arrayIter.first.first}[%i] : ${arrayIter.first.second}")
                    env[pat.name] = element
                    varTypes[pat.name] = elemTy
                } else {
                    env[pat.name] = loopVar
                    varTypes[pat.name] = "i64"
                    // 常量边界 Range 循环：记录归纳变量范围供下标检查消除。
                    if (loLit != null && hiLit != null) {
                        inductionBounds[pat.name] = Bound(loLit, hiLit, loopVar)
                    }
                }
            }
            is WildcardPat -> Unit
            else -> Unit
        }
        // 兼容旧的累加写法：块内首条 Binding 名接到 iter_arg
        val accName = (e.body.stmts.firstOrNull() as? Binding)?.name
        if (accName != null) {
            env[accName] = "%acc"
            varTypes[accName] = "i64"
        }

        val savedTerminated = blockTerminated
        blockTerminated = false
        emitBlock(e.body)
        val bodyValue = e.body.tail?.let { emitExpr(it) }
        val yieldValue = bodyValue?.first ?: (accName?.let { env[it] } ?: "%acc")
        sb.appendLine("  ${if (affineMode) "affine.yield" else "scf.yield"} $yieldValue : i64")
        blockTerminated = savedTerminated
        sb.appendLine("}")

        env = savedEnv; varTypes = savedTypes; storage = savedStorage
        inductionBounds.clear(); inductionBounds.putAll(savedBounds)
        if (accName != null) {
            env[accName] = result
            varTypes[accName] = "i64"
        }
        return result to "i64"
    }

    private fun emitMatch(e: MatchExpr): Pair<String, String> {
        val subject = emitExpr(e.subject) ?: throw MlirEmitException("match 主体没有值")
        val subjectTy = subject.second
        val resultTy = typeOf(e.arms.firstOrNull()?.body ?: NilLit) ?: "i64"
        val mergeLabel = label()
        val labels = e.arms.map { label() to label() }
        val fallback = label()
        sb.appendLine("  cf.br ${labels.first().first}")

        for (i in e.arms.indices) {
            val arm = e.arms[i]
            val (checkLabel, bodyLabel) = labels[i]
            val nextLabel = labels.getOrNull(i + 1)?.first ?: fallback
            sb.appendLine("$checkLabel:")
            when (val pattern = arm.pattern) {
                is LitPat -> {
                    val value = emitExpr(pattern.value)
                        ?: throw MlirEmitException("match 字面量模式没有值")
                    val pred = if (isFloat(value.second)) "oeq" else null
                    val cmp = fresh()
                    if (pred != null) {
                        sb.appendLine("  $cmp = arith.cmpf $pred, ${subject.first}, ${value.first} : ${value.second}")
                    } else {
                        sb.appendLine("  $cmp = arith.cmpi eq, ${subject.first}, ${value.first} : ${value.second}")
                    }
                    sb.appendLine("  cf.cond_br $cmp, $bodyLabel, $nextLabel")
                }
                is VarPat, is WildcardPat, is TuplePat, is StructPat -> sb.appendLine("  cf.br $bodyLabel")
            }

            sb.appendLine("$bodyLabel:")
            val savedEnv = LinkedHashMap(env)
            val savedTypes = LinkedHashMap(varTypes)
            bindPatternVars(arm.pattern, subject.first, subjectTy)
            val value = emitExpr(arm.body)
            env = savedEnv; varTypes = savedTypes
            sb.appendLine(
                "  cf.br $mergeLabel(${value?.first ?: zero(resultTy)} : ${value?.second ?: resultTy})"
            )
        }

        // 最后一个 arm 覆盖全部情况时，fallback 无前驱，不应生成
        if (e.arms.lastOrNull()?.pattern is LitPat) {
            sb.appendLine("$fallback:")
            sb.appendLine("  cf.br $mergeLabel(${zero(resultTy)} : $resultTy)")
        }
        val result = fresh()
        sb.appendLine("$mergeLabel($result : $resultTy):")
        return result to resultTy
    }

    /**
     * 把 subject 聚合体按 pattern 解构并绑定变量。
     * subject 是 llvm.struct 时用 llvm.extractvalue 逐字段取值；repr(C) 字段
     * 与 emitField 一样做宽度适配（i32 -> i64 / f64），保证 arm 体里类型一致。
     */
    private fun bindPatternVars(p: Pattern, value: String, ty: String) {
        when (p) {
            is VarPat -> { env[p.name] = value; varTypes[p.name] = ty }
            is WildcardPat, is LitPat -> Unit
            is StructPat -> {
                if (!ty.startsWith("!llvm.struct")) {
                    throw MlirEmitException("struct 模式 $p.name 需要聚合体 subject，实际 $ty")
                }
                val fields = info.structFields[p.name]
                    ?: throw MlirEmitException("未知的 struct 模式类型 ${p.name}")
                val cAbi = p.name in info.structReprC
                for ((fname, sub) in p.fields) {
                    val idx = fields.indexOfFirst { it.name == fname }
                    if (idx < 0) throw MlirEmitException("struct ${p.name} 没有字段 $fname")
                    val extracted = fresh()
                    sb.appendLine("  $extracted = llvm.extractvalue $value[$idx] : $ty")
                    val fieldTy = mlirFieldType(fields[idx].ty, cAbi)
                    val want = mlirType(fields[idx].ty)
                    bindPatternVars(sub, adaptField(extracted, fieldTy, want), want)
                }
            }
            is TuplePat -> {
                if (!ty.startsWith("!llvm.struct")) {
                    throw MlirEmitException("tuple 模式需要聚合体 subject，实际 $ty")
                }
                val elemTypes = structElementTypes(ty)
                p.items.forEachIndexed { i, sub ->
                    val extracted = fresh()
                    sb.appendLine("  $extracted = llvm.extractvalue $value[$i] : $ty")
                    val elemTy = elemTypes.getOrNull(i) ?: "i64"
                    bindPatternVars(sub, extracted, elemTy)
                }
            }
        }
    }

    /** 从 `!llvm.struct<(i64, i32)>` 提取元素类型列表，供 TuplePat 绑定。 */
    private fun structElementTypes(ty: String): List<String> {
        val inner = ty.removePrefix("!llvm.struct<(").removeSuffix(")>")
        return if (inner == ty) emptyList() else inner.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    }

    /** 把 struct 字段从 C ABI 宽度适配回 Lume 标量宽度（与 emitField 一致）。 */
    private fun adaptField(value: String, from: String, to: String): String {
        if (from == to) return value
        val out = fresh()
        if (isFloat(to)) {
            sb.appendLine("  $out = arith.sitofp $value : $from to $to")
        } else {
            sb.appendLine("  $out = arith.extsi $value : $from to $to")
        }
        return out
    }

    private fun typeOf(e: Expr): String? = when (e) {
        is IntLit -> "i64"
        is FloatLit -> "f64"
        is BoolLit -> "i1"
        is StrLit -> "!llvm.ptr"
        is ArrayLit -> e.elements.firstOrNull()?.let { typeOf(it) }?.let { arrayType(e.elements.size, it) }
        is Slice -> typeOf(e.target)
        is Ident -> varTypes[e.name] ?: constTypes[e.name]
        is BinaryOp -> if (e.op in setOf("==", "!=", "<", "<=", ">", ">=", "&&", "||")) "i1" else typeOf(e.lhs)
        is UnaryOp -> if (e.op == "!") "i1" else typeOf(e.operand)
        is Call -> {
            val cname = (e.callee as? Ident)?.name
            val reduce = ArrayBuiltins.of(e)
            val vectorOp = ArrayBuiltins.vectorOp(e)
            val isDot = ArrayBuiltins.dotOp(e)
            when {
                reduce == "mean" -> "f64"
                reduce == "sum" -> typeOf(e.args.firstOrNull() ?: NilLit)?.let { parseArrayType(it)?.second }
                vectorOp != null -> typeOf(e.args.firstOrNull() ?: NilLit)
                isDot -> "i64"
                else -> StrBuiltins.of(e)?.let { mlirType(TypeRef(it.result)) }
                    ?: cname?.let { info.functionReturns[it] }?.let { mlirType(it) }?.takeIf { it.isNotEmpty() }
            }
        }
        is IfExpr -> typeOf(e.then.tail ?: e.elseBranch ?: NilLit)
        is BlockExpr -> typeOf(e.block.tail ?: NilLit)
        is ForExpr -> "i64"
        is StructInit -> mlirStructType(e.name)
        is NilLit -> null
        else -> null
    }
}
