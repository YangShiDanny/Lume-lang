package lume.frontend

// ===== 诊断 =====

enum class Severity { ERROR, WARNING }

data class Diagnostic(val severity: Severity, val message: String, val line: Int = 0, val col: Int = 0) {
    override fun toString(): String = "${severity.name.lowercase()}: $message @ $line:$col"
}

class Diagnostics {
    val items = mutableListOf<Diagnostic>()
    fun error(message: String) { items.add(Diagnostic(Severity.ERROR, message)) }
    fun warning(message: String) { items.add(Diagnostic(Severity.WARNING, message)) }
    val hasErrors: Boolean get() = items.any { it.severity == Severity.ERROR }
    override fun toString(): String = items.joinToString("\n")
}

/** 语义分析产物，供 MLIR 发射器消费，避免发射器重复做推断。 */
data class SemanticInfo(
    val globals: Map<String, TypeRef>,
    val functions: Map<String, FnDecl>,
    val functionReturns: Map<String, TypeRef?>,
    val functionEffects: Map<String, Set<String>>,
    val structFields: Map<String, List<Param>>,
    /** 声明了 @repr(C) 的 struct 名；这些 struct 的字段按 C ABI 宽度发射。 */
    val structReprC: Set<String> = emptySet(),
)

private data class BindingInfo(val ty: TypeRef, val mutable: Boolean)
private data class FnContext(val name: String, val returnType: TypeRef?, val effects: Set<String>)

/**
 * 生命周期第三阶段：语义分析。
 * 负责名字解析、作用域/可变性、类型推断与检查、效果传播、
 * match 穷尽性、标注合法性。输出 [SemanticInfo] 交给 MLIR 发射器。
 */
class SemanticAnalyzer {

    companion object {
        private val UNIT = TypeRef("()")
        private val I64 = TypeRef("i64")
        private val BOOL = TypeRef("bool")
        private val RANGE = TypeRef("Range")

        /** 语言内建：允许出现在 syntax.md 示例中 */
        private val BUILTIN_EFFECTS = mapOf(
            "println" to emptySet<String>(),
            "read_file" to setOf("io"),
            "thread_id" to setOf("gpu"),
            "array.sum" to emptySet<String>(),
            "array.mean" to emptySet<String>(),
            "array.vadd" to emptySet<String>(),
            "array.vmul" to emptySet<String>(),
            "array.iadd" to emptySet<String>(),
            "array.imul" to emptySet<String>(),
            "array.dot" to emptySet<String>(),
            "array.sin" to emptySet<String>(),
            "array.cos" to emptySet<String>(),
            "array.exp" to emptySet<String>(),
            "array.log" to emptySet<String>(),
            "array.sqrt" to emptySet<String>(),
        )
    }

    private lateinit var diags: Diagnostics
    private lateinit var info: SemanticInfo
    private var currentFn: FnContext? = null

    fun analyze(module: Module): Pair<SemanticInfo, Diagnostics> {
        diags = Diagnostics()
        currentFn = null

        val functions = LinkedHashMap<String, FnDecl>()
        val globals = LinkedHashMap<String, TypeRef>()
        val structs = LinkedHashMap<String, List<Param>>()
        val reprCStructs = LinkedHashSet<String>()

        for (d in module.decls) {
            when (d) {
                is FnDecl -> {
                    if (functions.containsKey(d.name)) diags.error("重复定义函数 ${d.name}")
                    functions[d.name] = d
                }
                is Binding -> {
                    if (globals.containsKey(d.name) || functions.containsKey(d.name)) {
                        diags.error("重复定义顶层绑定 ${d.name}")
                    }
                    globals[d.name] = d.ty ?: I64
                }
                is StructDecl -> {
                    if (structs.containsKey(d.name)) diags.error("重复定义 struct ${d.name}")
                    structs[d.name] = d.fields
                    if (d.annotations.any { it.name == "repr" && it.args.singleOrNull() == "C" }) {
                        reprCStructs.add(d.name)
                    }
                }
                else -> Unit
            }
        }

        // 内建函数视作已知的零参数外部函数
        val returns = LinkedHashMap<String, TypeRef?>()
        for ((name, f) in functions) {
            returns[name] = f.fn.sig.returns?.firstOrNull()?.ty
        }
        returns["println"] = UNIT
        returns["read_file"] = TypeRef("str")
        returns["thread_id"] = I64

        val effects = LinkedHashMap<String, Set<String>>()
        for ((name, f) in functions) effects[name] = f.fn.sig.effects.toSet()
        effects.putAll(BUILTIN_EFFECTS)

        info = SemanticInfo(globals, functions, returns, effects, structs, reprCStructs)

        validateAnnotations(module)

        // 推断单表达式糖的返回类型（先填一轮，供互相调用）。
        // 必须连同前面的绑定语句一起走，否则块尾引用前面定义的变量会误报未定义。
        for ((name, f) in functions) {
            if (returns[name] != null) continue
            val env = LinkedHashMap<String, BindingInfo>()
            f.fn.sig.params.forEach { env[it.name] = BindingInfo(it.ty, false) }
            f.fn.sig.returns?.forEach { env[it.name] = BindingInfo(it.ty, true) }
            val saved = diags
            diags = Diagnostics() // 预推断阶段不重复报诊断
            returns[name] = checkBlock(f.fn.body, env)
            diags = saved
        }

        // 顶层绑定的真实类型
        for (d in module.decls.filterIsInstance<Binding>()) {
            val inferred = infer(d.value, LinkedHashMap()) ?: I64
            globals[d.name] = d.ty ?: inferred
        }

        // 逐个函数体做完整检查
        for (f in functions.values) checkFunction(f)
        for (b in module.decls.filterIsInstance<Binding>()) {
            infer(b.value, LinkedHashMap())
        }

        checkEffects(functions)
        return info to diags
    }

    // ===== 标注 =====

    private fun validateAnnotations(module: Module) {
        for (d in module.decls) {
            when (d) {
                is FnDecl -> for (a in d.annotations) when (a.name) {
                    "c_abi" -> Unit
                    "gpu.kernel" -> if (!d.fn.sig.effects.contains("gpu")) {
                        diags.error("@gpu.kernel 函数 ${d.name} 必须声明 !gpu 效果")
                    }
                    else -> diags.error("未知函数标注 @${a.name}")
                }
                is StructDecl -> for (a in d.annotations) {
                    if (a.name != "repr" || a.args.singleOrNull() != "C") {
                        diags.error("struct ${d.name} 只支持 @repr(C) 标注")
                    }
                }
                else -> Unit
            }
        }
    }

    // ===== 函数 =====

    private fun checkFunction(f: FnDecl) {
        val declared = f.fn.sig.returns?.firstOrNull()?.ty
        val inferred = info.functionReturns[f.name]
        currentFn = FnContext(f.name, declared ?: inferred, f.fn.sig.effects.toSet())

        val env = LinkedHashMap<String, BindingInfo>()
        f.fn.sig.params.forEach { env[it.name] = BindingInfo(it.ty, false) }
        // 位置即权限：返回槽在函数体内可写
        f.fn.sig.returns?.forEach { env[it.name] = BindingInfo(it.ty, true) }

        val isExternal = f.annotations.any { it.name == "c_abi" }
        if (isExternal) {
            if (f.fn.body.stmts.isNotEmpty() || f.fn.body.tail != null) {
                diags.error("@c_abi 函数 ${f.name} 只能有签名，不能有函数体")
            }
        } else {
            checkBlock(f.fn.body, env)
            if (f.fn.sig.returns != null && f.fn.body.tail == null &&
                f.fn.body.stmts.none { it is ReturnStmt }
            ) {
                diags.error("函数 ${f.name} 声明了返回槽，但函数体没有产出值")
            }
        }
        currentFn = null
    }

    // ===== 语句与块 =====

    private fun checkBlock(block: Block, outer: MutableMap<String, BindingInfo>): TypeRef? {
        val env = LinkedHashMap(outer)
        for (stmt in block.stmts) {
            when (stmt) {
                is Binding -> {
                    val valueTy = infer(stmt.value, env)
                    if (stmt.ty != null && valueTy != null && !compatible(stmt.ty, valueTy)) {
                        diags.error("绑定 ${stmt.name} 类型不匹配：期望 $stmt.ty，实际 $valueTy")
                    }
                    env[stmt.name] = BindingInfo(stmt.ty ?: valueTy ?: I64, stmt.mutable)
                }
                is Assign -> {
                    val existing = env[stmt.name]
                    if (existing == null) {
                        // 公式化写法：块内首次裸赋值视作隐式不可变绑定
                        val ty = infer(stmt.value, env) ?: I64
                        env[stmt.name] = BindingInfo(ty, false)
                    } else {
                        if (!existing.mutable) {
                            diags.error("${stmt.name} 是不可变绑定，不能重新赋值")
                        }
                        val valueTy = infer(stmt.value, env)
                        if (valueTy != null && !compatible(existing.ty, valueTy)) {
                            diags.error("赋值 ${stmt.name} 类型不匹配：期望 ${existing.ty}，实际 $valueTy")
                        }
                    }
                }
                is ReturnStmt -> {
                    val ty = stmt.value?.let { infer(it, env) } ?: UNIT
                    val expected = currentFn?.returnType
                    if (expected != null && !compatible(expected, ty)) {
                        diags.error("return 类型不匹配：期望 $expected，实际 $ty")
                    }
                }
                is ExprStmt -> infer(stmt.expr, env)
            }
        }
        return block.tail?.let { infer(it, env) }
    }

    // ===== 表达式类型推断 =====

    private fun infer(e: Expr, env: MutableMap<String, BindingInfo>): TypeRef? = when (e) {
        is IntLit -> I64
        is FloatLit -> TypeRef("f64")
        is StrLit -> TypeRef("str")
        is ArrayLit -> {
            if (e.elements.isEmpty()) {
                diags.error("数组字面量至少需要一个元素")
                TypeRef("Array", listOf(I64))
            } else {
                val elemTys = e.elements.map { infer(it, env) }
                val first = elemTys.first() ?: I64
                elemTys.drop(1).forEachIndexed { i, ty ->
                    if (ty != null && !compatible(first, ty)) {
                        diags.error("数组元素类型不一致：第 0 个 $first，第 ${i + 1} 个 $ty")
                    }
                }
                TypeRef("Array", listOf(first))
            }
        }
        is BoolLit -> BOOL
        is NilLit -> UNIT
        is Ident -> env[e.name]?.ty
            ?: info.globals[e.name]
            ?: if (info.functions.containsKey(e.name) || e.name in BUILTIN_EFFECTS) TypeRef("fn")
            else { diags.error("未定义标识符 ${e.name}"); null }

        is UnaryOp -> {
            val t = infer(e.operand, env)
            when (e.op) {
                "!" -> { if (t != null && !isBool(t)) diags.error("! 需要 bool 操作数，实际 $t"); BOOL }
                "-" -> { if (t != null && !isNumeric(t)) diags.error("- 需要数值操作数，实际 $t"); t }
                else -> t
            }
        }

        is BinaryOp -> inferBinary(e, env)

        is RangeExpr -> {
            infer(e.from, env); infer(e.to, env)
            RANGE
        }

        is Call -> {
            val strSpec = StrBuiltins.of(e)
            val reduce = ArrayBuiltins.of(e)
            val vectorOp = ArrayBuiltins.vectorOp(e)
            val inplaceOp = ArrayBuiltins.inplaceOp(e)
            val mathOp = ArrayBuiltins.mathOp(e)
            val isDot = ArrayBuiltins.dotOp(e)
            if (strSpec != null) {
                if (e.args.size != strSpec.arity) {
                    diags.error("str 内建需要 ${strSpec.arity} 个参数，实际 ${e.args.size} 个")
                }
                e.args.forEach { infer(it, env) }
                TypeRef(strSpec.result)
            } else if (reduce != null) {
                // 全数组归约：sum 返回元素类型，mean 统一返回 f64。
                if (e.args.size != 1) diags.error("array.$reduce 需要 1 个数组参数，实际 ${e.args.size} 个")
                val argTy = e.args.firstOrNull()?.let { infer(it, env) }
                val elem = if (argTy?.name == "Array") argTy.args.firstOrNull() else null
                if (elem == null) diags.error("array.$reduce 只接受 Array<T>，实际 $argTy")
                if (reduce == "mean") TypeRef("f64") else elem
            } else if (vectorOp != null) {
                // 向量化逐元素运算：两侧必须等长同元素类型的数组，结果仍是数组。
                if (e.args.size != 2) diags.error("array.$vectorOp 需要 2 个数组参数，实际 ${e.args.size} 个")
                val l = e.args.getOrNull(0)?.let { infer(it, env) }
                val r = e.args.getOrNull(1)?.let { infer(it, env) }
                if (l?.name != "Array" || r?.name != "Array") {
                    diags.error("array.$vectorOp 只接受两个 Array<T>，实际 $l / $r")
                } else if (l.args.firstOrNull() != r.args.firstOrNull()) {
                    diags.error("array.$vectorOp 元素类型不一致：$l / $r")
                }
                l
            } else if (inplaceOp != null) {
                // 原地逐元素运算：两侧必须等长同元素类型的数组，结果仍是数组（复用左 buffer）。
                if (e.args.size != 2) diags.error("array.$inplaceOp 需要 2 个数组参数，实际 ${e.args.size} 个")
                val l = e.args.getOrNull(0)?.let { infer(it, env) }
                val r = e.args.getOrNull(1)?.let { infer(it, env) }
                if (l?.name != "Array" || r?.name != "Array") {
                    diags.error("array.$inplaceOp 只接受两个 Array<T>，实际 $l / $r")
                } else if (l.args.firstOrNull() != r.args.firstOrNull()) {
                    diags.error("array.$inplaceOp 元素类型不一致：$l / $r")
                }
                l
            } else if (isDot) {
                // Zig SIMD 点积：两个 Array<i64> 返回 i64；静态长度由 emitter 检查。
                if (e.args.size != 2) diags.error("array.dot 需要 2 个数组参数，实际 ${e.args.size} 个")
                val l = e.args.getOrNull(0)?.let { infer(it, env) }
                val r = e.args.getOrNull(1)?.let { infer(it, env) }
                if (l?.name != "Array" || r?.name != "Array") {
                    diags.error("array.dot 只接受两个 Array<T>，实际 $l / $r")
                } else if (l.args.firstOrNull() != TypeRef("i64") || r.args.firstOrNull() != TypeRef("i64")) {
                    diags.error("array.dot 只接受 Array<i64>（Zig batch4 为 i64 ABI），实际 $l / $r")
                }
                I64
            } else if (mathOp != null) {
                // SLEEF 批量数学：只接受单个 Array<f64>，原地写回并返回同一数组。
                if (e.args.size != 1) diags.error("array.$mathOp 需要 1 个数组参数，实际 ${e.args.size} 个")
                val argTy = e.args.firstOrNull()?.let { infer(it, env) }
                val elem = if (argTy?.name == "Array") argTy.args.firstOrNull() else null
                if (elem == null) {
                    diags.error("array.$mathOp 只接受 Array<T>，实际 $argTy")
                } else if (elem.name != "f64") {
                    diags.error("array.$mathOp 只接受 Array<f64>（SLEEF batch8 为 f64 ABI），实际 $elem")
                }
                argTy
            } else {
                val name = (e.callee as? Ident)?.name
                if (name == null) {
                    diags.error("只支持直接调用具名函数")
                    e.args.forEach { infer(it, env) }
                    null
                } else {
                    val fn = info.functions[name]
                    if (fn == null && name !in BUILTIN_EFFECTS) diags.error("未定义函数 $name")
                    val arity = fn?.fn?.sig?.params?.size ?: 0
                    if (fn != null && e.args.size != arity) {
                        diags.error("函数 $name 需要 $arity 个参数，实际 ${e.args.size} 个")
                    }
                    e.args.forEach { infer(it, env) }
                    info.functionReturns[name]
                }
            }
        }

        is GpuCall -> {
            val name = (e.callee as? Ident)?.name
            if (name == null) {
                diags.error("gpu 调用只支持具名 kernel")
                e.args.forEach { infer(it, env) }
                null
            } else {
                val fn = info.functions[name]
                if (fn == null) diags.error("未定义 GPU kernel $name")
                val arity = fn?.fn?.sig?.params?.size ?: 0
                if (fn != null && e.args.size != arity) {
                    diags.error("GPU kernel $name 需要 $arity 个参数，实际 ${e.args.size} 个")
                }
                if (fn != null && "gpu" !in (info.functionEffects[name] ?: emptySet())) {
                    diags.warning("kernel $name 没有 !gpu 效果标注，仍按 GPU 路径调度")
                }
                e.args.forEach { infer(it, env) }
                info.functionReturns[name]
            }
        }

        is Index -> {
            val targetTy = infer(e.target, env)
            infer(e.index, env)
            when {
                targetTy?.name == "Ptr" || targetTy?.name == "Array" -> targetTy.args.firstOrNull()
                else -> { diags.error("索引操作需要 Ptr<T> 或 Array<T>，实际 $targetTy"); null }
            }
        }

        is Slice -> {
            val targetTy = infer(e.target, env)
            val fromTy = infer(e.from, env)
            val toTy = infer(e.to, env)
            if (targetTy?.name != "Array") {
                diags.error("切片操作需要 Array<T>，实际 $targetTy")
            }
            listOf(fromTy, toTy).forEachIndexed { i, ty ->
                if (ty != null && !isNumeric(ty)) {
                    diags.error("切片第 ${i + 1} 个边界需要整数，实际 $ty")
                }
            }
            targetTy
        }

        is Field -> {
            val targetTy = infer(e.target, env)
            if (targetTy?.name == "Ptr" && e.name == "len") TypeRef("usize")
            else {
                val fields = info.structFields[targetTy?.name]
                if (fields == null) {
                    diags.error("类型 $targetTy 没有字段 ${e.name}")
                    null
                } else {
                    fields.firstOrNull { it.name == e.name }?.ty
                        ?: run { diags.error("类型 $targetTy 没有字段 ${e.name}"); null }
                }
            }
        }

        is StructInit -> {
            val fields = info.structFields[e.name]
            if (fields == null) {
                diags.error("未定义 struct ${e.name}")
            } else {
                val provided = e.fields.map { it.first }.toSet()
                val expected = fields.map { it.name }.toSet()
                if (provided != expected) diags.error("struct ${e.name} 字段不匹配：期望 $expected，实际 $provided")
                for ((fname, value) in e.fields) infer(value, env)
            }
            TypeRef(e.name)
        }

        is BlockExpr -> checkBlock(e.block, env)

        is IfExpr -> {
            val condTy = infer(e.cond, env)
            if (condTy != null && !isBool(condTy)) diags.error("if 条件需要 bool，实际 $condTy")
            val thenTy = checkBlock(e.then, env)
            val elseTy = e.elseBranch?.let { infer(it, env) }
            unify(thenTy, elseTy)
        }

        is MatchExpr -> {
            val subjectTy = infer(e.subject, env)
            val armTys = e.arms.map { arm ->
                val armEnv = LinkedHashMap(env)
                bindPattern(arm.pattern, subjectTy, armEnv)
                infer(arm.body, armEnv)
            }
            checkExhaustive(e, subjectTy)
            armTys.reduceOrNull { a, b -> unify(a, b) }
        }

        is ForExpr -> {
            for (a in e.annotations) {
                if (a.name != "unroll" || a.args.isNotEmpty()) {
                    diags.error("for 只支持无参数 @unroll 标注")
                }
            }
            val iterTy = infer(e.iter, env)
            val elemTy = when (iterTy?.name) {
                "Range" -> I64
                "Array" -> iterTy.args.firstOrNull() ?: run {
                    diags.error("数组迭代缺少元素类型")
                    I64
                }
                else -> {
                    diags.error("for 只支持 Range 或 Array 迭代，实际 $iterTy")
                    I64
                }
            }
            val bodyEnv = LinkedHashMap(env)
            bindPattern(e.pattern, elemTy, bodyEnv)
            checkBlock(e.body, bodyEnv)
            I64
        }

        is FnExpr -> TypeRef("fn")
    }

    private fun inferBinary(e: BinaryOp, env: MutableMap<String, BindingInfo>): TypeRef? {
        val l = infer(e.lhs, env)
        val r = infer(e.rhs, env)
        // 数组逐元素运算：Array<T> op Array<T> 要求元素类型一致；Array<T> op 标量广播。
        // 阶段一只支持一维、标量元素，且不做长度检查（长度在 emitter 从字面量取）。
        val lArr = l?.takeIf { it.name == "Array" }
        val rArr = r?.takeIf { it.name == "Array" }
        if (lArr != null || rArr != null) {
            if (e.op !in setOf("+", "-", "*", "/")) {
                diags.error("数组只支持 + - * / 逐元素运算，实际 ${e.op}")
            }
            val elem = lArr?.args?.firstOrNull() ?: rArr?.args?.firstOrNull()
            if (lArr != null && rArr != null &&
                lArr.args.firstOrNull() != rArr.args.firstOrNull()
            ) {
                diags.error("数组元素类型不一致：${lArr.args.firstOrNull()} / ${rArr.args.firstOrNull()}")
            }
            if (elem != null && (lArr == null || rArr == null)) {
                val scalar = if (lArr != null) r else l
                if (scalar != null && !compatible(elem, scalar)) {
                    diags.error("数组广播类型不匹配：元素 $elem 与标量 $scalar")
                }
            }
            return TypeRef("Array", listOfNotNull(elem))
        }
        return when (e.op) {
            "==", "!=" -> { if (l != null && r != null && !compatible(l, r)) diags.error("比较两侧类型不一致: $l / $r"); BOOL }
            "<", "<=", ">", ">=" -> {
                if (l != null && !isNumeric(l)) diags.error("比较需要数值操作数，实际 $l")
                if (r != null && !isNumeric(r)) diags.error("比较需要数值操作数，实际 $r")
                BOOL
            }
            "&&", "||" -> {
                if (l != null && !isBool(l)) diags.error("${e.op} 需要 bool 操作数，实际 $l")
                if (r != null && !isBool(r)) diags.error("${e.op} 需要 bool 操作数，实际 $r")
                BOOL
            }
            "+", "-", "*", "/", "%" -> {
                if (l != null && !isNumeric(l)) diags.error("${e.op} 需要数值操作数，实际 $l")
                if (r != null && !isNumeric(r)) diags.error("${e.op} 需要数值操作数，实际 $r")
                l ?: r
            }
            else -> l
        }
    }

    private fun bindPattern(p: Pattern, ty: TypeRef?, env: MutableMap<String, BindingInfo>) {
        when (p) {
            is VarPat -> env[p.name] = BindingInfo(ty ?: I64, false)
            is WildcardPat -> Unit
            is LitPat -> Unit
            is TuplePat -> p.items.forEach { bindPattern(it, ty?.args?.firstOrNull(), env) }
            is StructPat -> {
                val fields = info.structFields[p.name]
                p.fields.forEach { (fname, sub) ->
                    bindPattern(sub, fields?.firstOrNull { it.name == fname }?.ty, env)
                }
            }
        }
    }

    private fun checkExhaustive(m: MatchExpr, subjectTy: TypeRef?) {
        if (m.arms.isEmpty()) { diags.error("match 至少需要一个分支"); return }
        if (m.arms.any { it.pattern is WildcardPat || it.pattern is VarPat }) return
        if (subjectTy?.name == "bool") {
            val literals = m.arms.mapNotNull { (it.pattern as? LitPat)?.value as? BoolLit }
            if (literals.any { it.value } && literals.any { !it.value }) return
        }
        diags.error("match 非穷尽：需要 wildcard/绑定分支覆盖所有情况")
    }

    // ===== 效果传播 =====

    private fun checkEffects(functions: Map<String, FnDecl>) {
        for (f in functions.values) {
            val used = LinkedHashSet<String>()
            collectEffects(f.fn.body, used)
            // @c_abi 调用的副作用由声明本身决定，这里只检查 Lume 函数之间的传播
            for (effect in used) {
                if (effect !in f.fn.sig.effects) {
                    diags.error("函数 ${f.name} 使用了 !$effect 效果但未在签名中声明")
                }
            }
        }
    }

    private fun collectEffects(block: Block, out: MutableSet<String>) {
        block.stmts.forEach { collectEffects(it, out) }
        block.tail?.let { collectEffects(it, out) }
    }

    private fun collectEffects(stmt: Stmt, out: MutableSet<String>) = when (stmt) {
        is Binding -> collectEffects(stmt.value, out)
        is Assign -> collectEffects(stmt.value, out)
        is ExprStmt -> collectEffects(stmt.expr, out)
        is ReturnStmt -> { stmt.value?.let { collectEffects(it, out) }; Unit }
    }

    private fun collectEffects(e: Expr, out: MutableSet<String>) {
        when (e) {
            is Call -> {
                (e.callee as? Ident)?.name?.let { name -> info.functionEffects[name]?.let(out::addAll) }
                e.args.forEach { collectEffects(it, out) }
            }
            is GpuCall -> {
                out.add("gpu")
                e.args.forEach { collectEffects(it, out) }
            }
            is BinaryOp -> { collectEffects(e.lhs, out); collectEffects(e.rhs, out) }
            is UnaryOp -> collectEffects(e.operand, out)
            is Index -> { collectEffects(e.target, out); collectEffects(e.index, out) }
            is Slice -> { collectEffects(e.target, out); collectEffects(e.from, out); collectEffects(e.to, out) }
            is Field -> collectEffects(e.target, out)
            is StructInit -> e.fields.forEach { collectEffects(it.second, out) }
            is ArrayLit -> e.elements.forEach { collectEffects(it, out) }
            is BlockExpr -> collectEffects(e.block, out)
            is IfExpr -> {
                collectEffects(e.cond, out); collectEffects(e.then, out)
                e.elseBranch?.let { collectEffects(it, out) }
            }
            is MatchExpr -> {
                collectEffects(e.subject, out); e.arms.forEach { collectEffects(it.body, out) }
            }
            is ForExpr -> { collectEffects(e.iter, out); collectEffects(e.body, out) }
            is RangeExpr -> { collectEffects(e.from, out); collectEffects(e.to, out) }
            else -> Unit
        }
    }

    // ===== 类型工具 =====

    private fun isInt(t: TypeRef) = t.name in setOf("i32", "i64", "u32", "u64", "usize", "index")
    private fun isFloat(t: TypeRef) = t.name in setOf("f32", "f64")
    private fun isNumeric(t: TypeRef) = isInt(t) || isFloat(t)
    private fun isBool(t: TypeRef) = t.name == "bool" || t.name == "i1"

    private fun compatible(expected: TypeRef, actual: TypeRef): Boolean {
        if (expected == actual) return true
        if (expected.name == "()") return actual.name == "()"
        if (isNumeric(expected) && isNumeric(actual)) return true
        if (expected.name == "str" && actual.name == "!llvm.ptr") return true
        if (expected.name == "Ptr" && actual.name == "Ptr") return true
        return false
    }

    private fun unify(a: TypeRef?, b: TypeRef?): TypeRef? = when {
        a == null -> b
        b == null -> a
        compatible(a, b) -> a
        else -> { diags.error("分支类型不一致: $a / $b"); a }
    }
}
