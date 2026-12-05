package lume.frontend

sealed interface Node

data class TypeRef(val name: String, val args: List<TypeRef> = emptyList()) : Node {
    override fun toString(): String =
        if (args.isEmpty()) name else "$name<${args.joinToString(", ")}>"
}

/** 顶层/函数标注：@repr(C) -> Annotation("repr", ["C"])，@gpu.kernel -> Annotation("gpu.kernel") */
data class Annotation(val name: String, val args: List<String> = emptyList()) : Node

sealed interface Expr : Node
data class IntLit(val value: Long) : Expr
data class FloatLit(val value: Double) : Expr
data class StrLit(val value: String) : Expr
/** 数组字面量 Array[1, 2, 3]，元素类型必须一致（阶段一只支持标量元素）。 */
data class ArrayLit(val elements: List<Expr>) : Expr
data class BoolLit(val value: Boolean) : Expr
object NilLit : Expr
data class Ident(val name: String) : Expr
data class BinaryOp(val op: String, val lhs: Expr, val rhs: Expr) : Expr
data class RangeExpr(val from: Expr, val to: Expr, val inclusive: Boolean = false) : Expr
data class UnaryOp(val op: String, val operand: Expr) : Expr
data class Call(val callee: Expr, val args: List<Expr>) : Expr
/** 统一 GPU 运算语法：gpu kernel(args)。后端由运行时按 CUDA→oneAPI→Vulkan 选择，源码不变。 */
data class GpuCall(val callee: Expr, val args: List<Expr>, val grid: Long = 1) : Expr
data class Index(val target: Expr, val index: Expr) : Expr
/** 数组切片 a[l:r]（左闭右开），阶段二用 memref.subview 零拷贝实现。 */
data class Slice(val target: Expr, val from: Expr, val to: Expr) : Expr
data class Field(val target: Expr, val name: String) : Expr
data class StructInit(val name: String, val fields: List<Pair<String, Expr>>) : Expr
data class IfExpr(val cond: Expr, val then: Block, val elseBranch: Expr?) : Expr
data class MatchExpr(val subject: Expr, val arms: List<MatchArm>) : Expr
/** 循环级标注支持 @unroll（常量边界时由 emitter 发射 affine.for）。 */
data class ForExpr(
    val pattern: Pattern,
    val iter: Expr,
    val body: Block,
    val annotations: List<Annotation> = emptyList(),
) : Expr
data class FnExpr(val sig: FnSig, val body: Block) : Expr
data class BlockExpr(val block: Block) : Expr

sealed interface Pattern : Node
data class VarPat(val name: String) : Pattern
object WildcardPat : Pattern
data class LitPat(val value: Expr) : Pattern
data class TuplePat(val items: List<Pattern>) : Pattern
data class StructPat(val name: String, val fields: List<Pair<String, Pattern>>) : Pattern

data class MatchArm(val pattern: Pattern, val body: Expr) : Node

data class Block(val stmts: List<Stmt>, val tail: Expr?) : Node

sealed interface Stmt : Node
/** 声明式绑定：x = 1（不可变）/ var y = 0 / let z: f64 = 3.14 */
data class Binding(val name: String, val mutable: Boolean, val ty: TypeRef?, val value: Expr) : Stmt
/** 赋值：对已存在的可变绑定或返回槽写入 */
data class Assign(val name: String, val value: Expr) : Stmt
data class ReturnStmt(val value: Expr?) : Stmt
data class ExprStmt(val expr: Expr) : Stmt

data class Param(val name: String, val ty: TypeRef) : Node
data class ReturnSlot(val name: String, val ty: TypeRef) : Node
data class FnSig(
    val params: List<Param>,
    val returns: List<ReturnSlot>?,   // null = 从 tail 推断
    val effects: List<String>,        // ["io", "gpu"]
) : Node

data class FnDecl(
    val name: String,
    val fn: FnExpr,
    val annotations: List<Annotation> = emptyList(),
) : Node

data class StructDecl(
    val name: String,
    val fields: List<Param>,
    val annotations: List<Annotation> = emptyList(),
) : Node

data class Module(val decls: List<Node>) : Node
