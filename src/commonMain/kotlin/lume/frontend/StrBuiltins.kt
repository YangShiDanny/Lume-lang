package lume.frontend

/**
 * StringZilla 内建表：`str.find(hay, needle)` 一类的点号调用。
 *
 * 语义分析和 MLIR 发射共用这一份定义，避免两边签名漂移。
 * 所有偏移/长度都是字节单位 i64；equal 返回 bool（MLIR 侧先拿 i32 再 trunci）。
 */
object StrBuiltins {

    data class Spec(
        val symbol: String,
        val arity: Int,
        val result: String,
        val mlirResult: String = "i64",
    )

    private val specs = mapOf(
        "find" to Spec("lume_str_find", 2, "i64"),
        "rfind" to Spec("lume_str_rfind", 2, "i64"),
        "count" to Spec("lume_str_count", 2, "i64"),
        "equal" to Spec("lume_str_equal", 2, "bool", "i32"),
        // Unicode 大小写无关比较：StringZilla utf8_uncased order，走同一套双字符串参数 ABI。
        "iequal" to Spec("lume_str_iequal", 2, "bool", "i32"),
        "compare" to Spec("lume_str_compare", 2, "i64", "i32"),
        "starts_with" to Spec("lume_str_starts_with", 2, "bool", "i32"),
        "ends_with" to Spec("lume_str_ends_with", 2, "bool", "i32"),
        "hash" to Spec("lume_str_hash", 2, "i64"),
        "bytesum" to Spec("lume_str_bytesum", 1, "i64"),
        "utf8_count" to Spec("lume_str_utf8_count", 1, "i64"),
        // UAX #29 分段计数：grapheme_count 计可见字符（组合序列/emoji 算 1），word_count 计词边界段（含空白段），sentence_count 计句子边界段。
        "grapheme_count" to Spec("lume_str_grapheme_count", 1, "i64"),
        "word_count" to Spec("lume_str_word_count", 1, "i64"),
        "sentence_count" to Spec("lume_str_sentence_count", 1, "i64"),
        // ASCII 大小写转换：runtime 拷贝到静态轮换 buffer 后原地转换，返回 NUL 结尾指针。
        "to_lower" to Spec("lume_str_to_lower", 1, "str", "!llvm.ptr"),
        "to_upper" to Spec("lume_str_to_upper", 1, "str", "!llvm.ptr"),
    )

    /** 识别 `str.<name>(...)`；其他调用返回 null。 */
    fun of(call: Call): Spec? {
        val field = call.callee as? Field ?: return null
        if ((field.target as? Ident)?.name != "str") return null
        return specs[field.name]
    }

    /** 需要在模块头部声明的全部外部符号。 */
    val declarations: List<String>
        get() = buildList {
            add("func.func private @lume_str_len(!llvm.ptr) -> i64")
            specs.values.distinctBy { it.symbol }.forEach { spec ->
                val args = when (spec.symbol) {
                    "lume_str_hash" -> "!llvm.ptr, i64, i64"
                    "lume_str_bytesum", "lume_str_utf8_count",
                    "lume_str_grapheme_count", "lume_str_word_count", "lume_str_sentence_count",
                    "lume_str_to_lower", "lume_str_to_upper" -> "!llvm.ptr, i64"
                    else -> "!llvm.ptr, i64, !llvm.ptr, i64"
                }
                add("func.func private @${spec.symbol}($args) -> ${spec.mlirResult}")
        }
    }
}

/** 数组内建：`array.sum(arr)` / `array.mean(arr)` 全数组归约，编译期发射 linalg reduction。 */
object ArrayBuiltins {
    /** 识别 `array.<name>(...)`；其他调用返回 null。 */
    fun of(call: Call): String? {
        val field = call.callee as? Field ?: return null
        if ((field.target as? Ident)?.name != "array") return null
        return field.name.takeIf { it == "sum" || it == "mean" }
    }

    /** 识别向量化逐元素运算 `array.vadd/vmul(a, b)`。 */
    fun vectorOp(call: Call): String? {
        val field = call.callee as? Field ?: return null
        if ((field.target as? Ident)?.name != "array") return null
        return field.name.takeIf { it == "vadd" || it == "vmul" }
    }

    /** 识别原地逐元素运算 `array.iadd/imul(a, b)`：结果写回 a 的 buffer，不新分配。 */
    fun inplaceOp(call: Call): String? {
        val field = call.callee as? Field ?: return null
        if ((field.target as? Ident)?.name != "array") return null
        return field.name.takeIf { it == "iadd" || it == "imul" }
    }

    /** 识别 SLEEF 批量数学 `array.sin/cos/exp/log/sqrt(a)`：单 f64 数组，原地写回。 */
    fun mathOp(call: Call): String? {
        val field = call.callee as? Field ?: return null
        if ((field.target as? Ident)?.name != "array") return null
        return field.name.takeIf { it in setOf("sin", "cos", "exp", "log", "sqrt") }
    }

    /** 识别 `array.dot(a, b)`：Zig 4 路 SIMD i64 点积，下沉 runtime 热路径。 */
    fun dotOp(call: Call): Boolean {
        val field = call.callee as? Field ?: return false
        return (field.target as? Ident)?.name == "array" && field.name == "dot"
    }

    /** 批量数学对应的 runtime 符号。 */
    fun mathSymbol(op: String): String = "lume_math_${op}_batch8"

    /** 点积对应的 runtime 符号。 */
    const val dotSymbol: String = "lume_array_dot_i64"
}
