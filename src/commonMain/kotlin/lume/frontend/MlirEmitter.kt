package lume.frontend

class MlirEmitException(message: String) : Exception(message)

/**
 * 生命周期第四阶段：AST -> MLIR 文本。
 * 方言：func / arith / cf / scf / memref / llvm。
 * 输出可被 MLIR C API 直接解析、验证、降级与 JIT。
 */
class MlirEmitter {

    private val sb = StringBuilder()
    private val stringGlobals = StringBuilder()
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

    fun emit(module: Module, info: SemanticInfo, entry: String? = null): String {
        this.info = info
        funcs = info.functions
        constTypes = info.globals.mapValues { (_, t) -> mlirType(t) }

        sb.clear()
        stringGlobals.clear()
        counter = 0
        stringCounter = 0
        env = LinkedHashMap()
        varTypes = LinkedHashMap()
        storage = LinkedHashMap()

        sb.appendLine("// LumeC generated MLIR | dialects: func, arith, cf, scf, memref, llvm")
        sb.appendLine("module {")
        // 统一 GPU 运算入口：后端差异全部封装在 Zig 运行时内部
        sb.appendLine("  func.func private @lume_gpu_launch_i64(!llvm.ptr, i64, i64, i64, i64, i64) -> i64")
        StrBuiltins.declarations.forEach { sb.appendLine("  $it") }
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

        return sb.toString().replace("module {\n", "module {\n" + stringGlobals.toString())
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
        else -> "i64"
    }

    private fun mlirStructType(name: String): String {
        val fields = info.structFields[name] ?: return "!llvm.struct<()>"
        val inner = fields.joinToString(", ") { mlirType(it.ty).ifEmpty { "i8" } }
        return "!llvm.struct<($inner)>"
    }

    private fun zero(ty: String): String = when {
        ty == "!llvm.ptr" -> fresh().also { sb.appendLine("  $it = llvm.mlir.null : !llvm.ptr") }
        ty == "i1" -> constant("false", ty)
        isFloat(ty) -> constant("0.0", ty)
        else -> constant("0", ty)
    }

    private fun constant(value: String, ty: String): String {
        val v = fresh()
        sb.appendLine("  $v = arith.constant $value : $ty")
        return v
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

        // 返回槽是位置即权限中的“可写位”，用 memref 承载。
        f.fn.sig.returns?.forEach { slot ->
            val ty = mlirType(slot.ty)
            val ptr = fresh()
            sb.appendLine("  $ptr = memref.alloca() : memref<1x$ty>")
            val z = zero(ty)
            sb.appendLine("  memref.store $z, $ptr[${indexZero()}] : memref<1x$ty>")
            storage[slot.name] = ptr to ty
            varTypes[slot.name] = ty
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

    private fun emitConstInit(b: Binding) {
        val savedEnv = LinkedHashMap(env)
        val savedTypes = LinkedHashMap(varTypes)
        val savedStorage = LinkedHashMap(storage)
        env = LinkedHashMap(); varTypes = LinkedHashMap(); storage = LinkedHashMap()

        val ty = constTypes[b.name] ?: "i64"
        sb.appendLine("func.func @__lume_const_${b.name}() -> $ty {")
        val value = emitExpr(b.value)
        sb.appendLine("  return ${value?.first ?: zero(ty)} : $ty")
        sb.appendLine("}")
        sb.appendLine()

        env = savedEnv; varTypes = savedTypes; storage = savedStorage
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
        is FloatLit -> constant("$e.value", "f64") to "f64"
        is BoolLit -> constant(if (e.value) "true" else "false", "i1") to "i1"
        is StrLit -> stringLiteral(e.value) to "!llvm.ptr"
        is NilLit -> null
        is Ident -> emitIdent(e.name)
        is BinaryOp -> emitBinary(e)
        is UnaryOp -> emitUnary(e)
        is Call -> emitCall(e)
        is GpuCall -> emitGpuCall(e)
        is Index -> emitIndex(e)
        is Field -> emitField(e)
        is StructInit -> emitStructInit(e)
        is BlockExpr -> emitBlockValue(e.block)
        is IfExpr -> emitIf(e)
        is MatchExpr -> emitMatch(e)
        is ForExpr -> emitFor(e)
        is RangeExpr -> throw MlirEmitException("Range 只能出现在 for 的迭代位置")
        is FnExpr -> throw MlirEmitException("函数字面量暂未接入 MLIR 发射")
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

    private fun emitCall(e: Call): Pair<String, String>? {
        val strSpec = StrBuiltins.of(e)
        if (strSpec != null) return emitStrCall(e, strSpec)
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
        // hash 的第二个参数是 seed，bytesum/utf8_count 只有一个字符串参数。
        val stringArgCount = if (spec.symbol in setOf(
                "lume_str_hash", "lume_str_bytesum", "lume_str_utf8_count"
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
            "lume_str_bytesum", "lume_str_utf8_count" -> addStr(0)
            else -> { addStr(0); addStr(1) }
        }
        val v = fresh()
        sb.appendLine(
            "  $v = func.call @${spec.symbol}(${values.joinToString(", ")}) : " +
                "(${types.joinToString(", ")}) -> ${spec.mlirResult}"
        )
        return when {
            spec.mlirResult == spec.result -> v to spec.result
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

    private fun emitIndex(e: Index): Pair<String, String> {
        val target = emitExpr(e.target) ?: throw MlirEmitException("索引目标没有值")
        val index = emitExpr(e.index) ?: throw MlirEmitException("索引下标没有值")
        val elemTy = target.second.removePrefix("!llvm.ptr<").removeSuffix(">").ifEmpty { "i64" }
        val v = fresh()
        sb.appendLine("  $v = llvm.load ${target.first} : !llvm.ptr -> $elemTy")
        return v to elemTy
    }

    private fun emitField(e: Field): Pair<String, String> {
        val target = emitExpr(e.target) ?: throw MlirEmitException("字段访问目标没有值")
        if (e.name == "len") return constant("0", "i64") to "i64"
        val v = fresh()
        sb.appendLine("  $v = llvm.mlir.undef : i64")
        return v to "i64"
    }

    private fun emitStructInit(e: StructInit): Pair<String, String> {
        val ty = mlirStructType(e.name)
        val v = fresh()
        sb.appendLine("  $v = llvm.mlir.undef : $ty")
        return v to ty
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
            ?: throw MlirEmitException("for 目前只支持 Range 迭代")
        val lo = emitExpr(range.from) ?: throw MlirEmitException("Range 起点无效")
        var hi = emitExpr(range.to) ?: throw MlirEmitException("Range 终点无效")
        if (range.inclusive) {
            val one = constant("1", hi.second)
            val next = fresh()
            sb.appendLine("  $next = arith.addi ${hi.first}, $one : ${hi.second}")
            hi = next to hi.second
        }
        val step = constant("1", "i64")
        val init = constant("0", "i64")

        fun asIndex(value: String, ty: String): String {
            if (ty == "index") return value
            val v = fresh()
            sb.appendLine("  $v = arith.index_cast $value : $ty to index")
            return v
        }
        val loIdx = asIndex(lo.first, lo.second)
        val hiIdx = asIndex(hi.first, hi.second)
        val stepIdx = asIndex(step, "i64")
        val result = fresh()
        sb.appendLine(
            "  $result = scf.for %i = $loIdx to $hiIdx step $stepIdx " +
                "iter_args(%acc = $init) -> i64 {"
        )

        val savedEnv = LinkedHashMap(env)
        val savedTypes = LinkedHashMap(varTypes)
        val savedStorage = LinkedHashMap(storage)
        val loopVar = fresh()
        sb.appendLine("  $loopVar = arith.index_cast %i : index to i64")

        when (val pat = e.pattern) {
            is VarPat -> { env[pat.name] = loopVar; varTypes[pat.name] = "i64" }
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
        sb.appendLine("  scf.yield $yieldValue : i64")
        blockTerminated = savedTerminated
        sb.appendLine("}")

        env = savedEnv; varTypes = savedTypes; storage = savedStorage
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

    private fun bindPatternVars(p: Pattern, value: String, ty: String) {
        when (p) {
            is VarPat -> { env[p.name] = value; varTypes[p.name] = ty }
            is TuplePat -> p.items.forEachIndexed { i, sub ->
                bindPatternVars(sub, value, info.globals[sub.renderName()]?.let { mlirType(it) } ?: "i64")
            }
            is StructPat -> p.fields.forEach { (name, sub) ->
                bindPatternVars(sub, value, info.structFields[p.name]
                    ?.firstOrNull { it.name == name }?.let { mlirType(it.ty) } ?: "i64")
            }
            else -> Unit
        }
    }

    private fun Pattern.renderName(): String = when (this) {
        is VarPat -> name
        else -> ""
    }

    private fun typeOf(e: Expr): String? = when (e) {
        is IntLit -> "i64"
        is FloatLit -> "f64"
        is BoolLit -> "i1"
        is StrLit -> "!llvm.ptr"
        is Ident -> varTypes[e.name] ?: constTypes[e.name]
        is BinaryOp -> if (e.op in setOf("==", "!=", "<", "<=", ">", ">=", "&&", "||")) "i1" else typeOf(e.lhs)
        is UnaryOp -> if (e.op == "!") "i1" else typeOf(e.operand)
        is Call -> StrBuiltins.of(e)?.let { mlirType(TypeRef(it.result)) }
            ?: (e.callee as? Ident)?.name?.let { info.functionReturns[it] }?.let { mlirType(it) }?.takeIf { it.isNotEmpty() }
        is IfExpr -> typeOf(e.then.tail ?: e.elseBranch ?: NilLit)
        is BlockExpr -> typeOf(e.block.tail ?: NilLit)
        is ForExpr -> "i64"
        is StructInit -> mlirStructType(e.name)
        is NilLit -> null
        else -> null
    }
}
