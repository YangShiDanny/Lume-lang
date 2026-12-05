package lume.frontend

class ParseException(message: String) : Exception(message)

/**
 * 递归下降 + Pratt 表达式解析器。
 * 严格按 syntax.md：缩进块、单表达式函数糖、返回槽、效果标注、模式匹配。
 */
class Parser(private val tokens: List<Token>) {
    private var pos = 0

    fun parseModule(): Module {
        val decls = mutableListOf<Node>()
        skipNewlines()
        while (!check(TokenType.EOF)) {
            decls.add(parseTopLevel())
            skipNewlines()
        }
        return Module(decls)
    }

    // ===== 顶层 =====

    private fun parseTopLevel(): Node {
        val annotations = parseAnnotations()
        when {
            check(TokenType.STRUCT) -> return parseStruct(annotations)
            check(TokenType.VAR) || check(TokenType.LET) -> return parseTypedBinding()
            check(TokenType.IDENT) && peekAhead(1).type == TokenType.EQ -> {
                if (isFunctionLike()) return parseFnDecl(annotations)
                return parseBinding()
            }
        }
        error("期望顶层声明（函数 / 绑定 / struct）")
    }

    /**
     * `IDENT EQ ...` 判定为函数：EQ 后是 LPAREN，且括号内是 `)` 或 `IDENT :`。
     * 这样 `PI = 3.14` 不会被误判成函数。
     */
    private fun isFunctionLike(): Boolean {
        if (peekAhead(2).type != TokenType.LPAREN) return false
        val afterParen = peekAhead(3)
        if (afterParen.type == TokenType.RPAREN) return true
        return afterParen.type == TokenType.IDENT && peekAhead(4).type == TokenType.COLON
    }

    private fun parseAnnotations(): List<Annotation> {
        val result = mutableListOf<Annotation>()
        while (match(TokenType.AT)) {
            val first = if (check(TokenType.GPU)) {
                advance().lexeme
            } else expect(TokenType.IDENT).lexeme
            val name = if (match(TokenType.DOT)) "$first.${expect(TokenType.IDENT).lexeme}" else first
            val args = mutableListOf<String>()
            if (match(TokenType.LPAREN)) {
                if (!check(TokenType.RPAREN)) {
                    do { args.add(expect(TokenType.IDENT).lexeme) } while (match(TokenType.COMMA))
                }
                expect(TokenType.RPAREN)
            }
            result.add(Annotation(name, args))
            skipNewlines()
        }
        return result
    }

    private fun parseFnDecl(annotations: List<Annotation>): FnDecl {
        val name = expect(TokenType.IDENT).lexeme
        expect(TokenType.EQ)
        return FnDecl(name, parseFnExpr(), annotations)
    }

    private fun parseStruct(annotations: List<Annotation>): StructDecl {
        expect(TokenType.STRUCT)
        val name = expect(TokenType.IDENT).lexeme
        expect(TokenType.COLON)
        expect(TokenType.NEWLINE)
        expect(TokenType.INDENT)
        val fields = mutableListOf<Param>()
        skipNewlines()
        while (!check(TokenType.DEDENT) && !check(TokenType.EOF)) {
            val fname = expect(TokenType.IDENT).lexeme
            expect(TokenType.COLON)
            fields.add(Param(fname, parseType()))
            skipNewlines()
        }
        expect(TokenType.DEDENT)
        return StructDecl(name, fields, annotations)
    }

    private fun parseBinding(): Binding {
        val name = expect(TokenType.IDENT).lexeme
        expect(TokenType.EQ)
        return Binding(name, false, null, parseExpr())
    }

    // ===== 函数与签名 =====

    private fun parseFnExpr(): FnExpr {
        expect(TokenType.LPAREN)
        val params = mutableListOf<Param>()
        if (!check(TokenType.RPAREN)) {
            do {
                val pname = expect(TokenType.IDENT).lexeme
                expect(TokenType.COLON)
                params.add(Param(pname, parseType()))
            } while (match(TokenType.COMMA))
        }
        expect(TokenType.RPAREN)
        expect(TokenType.ARROW)

        return if (isReturnSlotList()) {
            val returns = parseReturnSlots()
            val effects = parseEffects()
            // @c_abi 外部声明可以没有函数体；普通函数必须跟 `:` + INDENT 块。
            val body = if (match(TokenType.COLON)) {
                skipNewlines()
                parseIndentedBlock()
            } else {
                Block(emptyList(), null)
            }
            FnExpr(FnSig(params, returns, effects), body)
        } else {
            // 单表达式糖：-> 后同一行只有一个表达式，不带返回槽与效果标注
            FnExpr(FnSig(params, null, emptyList()), Block(emptyList(), parseExpr()))
        }
    }

    /** `-> (` 后是 `)` 或 `IDENT :` 才是返回槽；否则是单表达式 */
    private fun isReturnSlotList(): Boolean {
        if (!check(TokenType.LPAREN)) return false
        val next = peekAhead(1)
        if (next.type == TokenType.RPAREN) return true
        return next.type == TokenType.IDENT && peekAhead(2).type == TokenType.COLON
    }

    private fun parseReturnSlots(): List<ReturnSlot> {
        expect(TokenType.LPAREN)
        val slots = mutableListOf<ReturnSlot>()
        if (!check(TokenType.RPAREN)) {
            do {
                val name = expect(TokenType.IDENT).lexeme
                expect(TokenType.COLON)
                slots.add(ReturnSlot(name, parseType()))
            } while (match(TokenType.COMMA))
        }
        expect(TokenType.RPAREN)
        return slots
    }

    /** `!io !gpu` 出现在返回槽之后、冒号之前 */
    private fun parseEffects(): List<String> {
        val effects = mutableListOf<String>()
        while (match(TokenType.BANG)) {
            effects.add(if (check(TokenType.GPU)) advance().lexeme else expect(TokenType.IDENT).lexeme)
        }
        return effects
    }

    // ===== 缩进块 =====

    private fun parseIndentedBlock(): Block {
        expect(TokenType.INDENT)
        val stmts = mutableListOf<Stmt>()
        var tail: Expr? = null
        skipNewlines()
        while (!check(TokenType.DEDENT) && !check(TokenType.EOF)) {
            val stmt = parseStmtOrExpr()
            skipNewlines()
            if (check(TokenType.DEDENT) || check(TokenType.EOF)) {
                // 块尾表达式即返回值；return / 绑定 / 赋值语句不参与 tail
                if (stmt is ExprStmt) tail = stmt.expr else stmts.add(stmt)
                break
            }
            stmts.add(stmt)
        }
        if (!check(TokenType.EOF)) expect(TokenType.DEDENT)
        return Block(stmts, tail)
    }

    private fun parseStmtOrExpr(): Stmt {
        if (check(TokenType.VAR) || check(TokenType.LET)) return parseTypedBinding()
        if (check(TokenType.RETURN)) {
            advance()
            val value = if (check(TokenType.NEWLINE) || check(TokenType.DEDENT) || check(TokenType.EOF)) {
                null
            } else {
                parseExpr()
            }
            return ReturnStmt(value)
        }
        if (check(TokenType.IDENT) && peekAhead(1).type == TokenType.EQ) {
            val name = advance().lexeme
            expect(TokenType.EQ)
            return Assign(name, parseExpr())
        }
        return ExprStmt(parseExpr())
    }

    private fun parseTypedBinding(): Binding {
        val mutable = check(TokenType.VAR)
        advance()
        val name = expect(TokenType.IDENT).lexeme
        var ty: TypeRef? = null
        if (match(TokenType.COLON)) ty = parseType()
        expect(TokenType.EQ)
        return Binding(name, mutable, ty, parseExpr())
    }

    // ===== 表达式（Pratt）=====

    private fun parseExpr(): Expr {
        val lhs = parseBinary(0)
        if (match(TokenType.RANGE)) return RangeExpr(lhs, parseBinary(0))
        if (match(TokenType.RANGE_INCLUSIVE)) return RangeExpr(lhs, parseBinary(0), inclusive = true)
        return lhs
    }

    private fun parseBinary(minPrec: Int): Expr {
        var lhs = parseUnary()
        while (true) {
            val op = currentBinaryOp() ?: break
            val prec = precedence(op)
            if (prec < minPrec) break
            advance()
            lhs = BinaryOp(op, lhs, parseBinary(prec + 1))
        }
        return lhs
    }

    private fun currentBinaryOp(): String? = when (peek().type) {
        TokenType.PLUS -> "+"; TokenType.MINUS -> "-"
        TokenType.STAR -> "*"; TokenType.SLASH -> "/"; TokenType.PERCENT -> "%"
        TokenType.EQEQ -> "=="; TokenType.NEQ -> "!="
        TokenType.LT -> "<"; TokenType.LTE -> "<="
        TokenType.GT -> ">"; TokenType.GTE -> ">="
        TokenType.AND -> "&&"; TokenType.OR -> "||"
        else -> null
    }

    private fun precedence(op: String): Int = when (op) {
        "||" -> 1; "&&" -> 2
        "==", "!=" -> 3
        "<", "<=", ">", ">=" -> 4
        "+", "-" -> 5
        "*", "/", "%" -> 6
        else -> 0
    }

    private fun parseUnary(): Expr {
        if (match(TokenType.GPU)) {
            val core = parsePostfix()
            if (core !is Call) throw ParseException("gpu 后面必须是函数调用，例如 gpu kernel(x)")
            return GpuCall(core.callee, core.args)
        }
        if (match(TokenType.MINUS)) return UnaryOp("-", parseUnary())
        if (match(TokenType.BANG)) return UnaryOp("!", parseUnary())
        return parsePostfix()
    }

    private fun parsePostfix(): Expr {
        var expr = parsePrimary()
        while (true) {
            when {
                match(TokenType.LPAREN) -> {
                    val args = mutableListOf<Expr>()
                    if (!check(TokenType.RPAREN)) {
                        do { args.add(parseExpr()) } while (match(TokenType.COMMA))
                    }
                    expect(TokenType.RPAREN)
                    expr = Call(expr, args)
                }
                match(TokenType.DOT) -> expr = Field(expr, expect(TokenType.IDENT).lexeme)
                match(TokenType.LBRACKET) -> {
                    val first = parseExpr()
                    if (match(TokenType.COLON)) {
                        // a[l:r]：左闭右开切片；阶段二要求边界为整数字面量（静态可知 offset/size）。
                        val last = parseExpr()
                        expect(TokenType.RBRACKET)
                        expr = Slice(expr, first, last)
                    } else {
                        expect(TokenType.RBRACKET)
                        expr = Index(expr, first)
                    }
                }
                match(TokenType.LBRACE) -> {
                    val fields = mutableListOf<Pair<String, Expr>>()
                    if (!check(TokenType.RBRACE)) {
                        do {
                            val fname = expect(TokenType.IDENT).lexeme
                            expect(TokenType.COLON)
                            fields.add(fname to parseExpr())
                        } while (match(TokenType.COMMA))
                    }
                    expect(TokenType.RBRACE)
                    val name = (expr as? Ident)?.name
                        ?: error("struct 构造的目标必须是类型名")
                    expr = StructInit(name, fields)
                }
                else -> return expr
            }
        }
    }

    private fun parsePrimary(): Expr = when (peek().type) {
        TokenType.INT -> IntLit(advance().lexeme.toLong())
        TokenType.FLOAT -> FloatLit(advance().lexeme.toDouble())
        TokenType.STRING -> StrLit(advance().lexeme)
        TokenType.TRUE -> { advance(); BoolLit(true) }
        TokenType.FALSE -> { advance(); BoolLit(false) }
        TokenType.NIL -> { advance(); NilLit }
        TokenType.IDENT -> {
            val name = advance().lexeme
            // Array[1, 2, 3]：数组字面量；与 Ptr<T> 的索引 expr[i] 区分在“Array”这个构造名。
            if (name == "Array" && check(TokenType.LBRACKET)) parseArrayLit()
            else Ident(name)
        }
        TokenType.LPAREN -> {
            advance(); val e = parseExpr(); expect(TokenType.RPAREN); e
        }
        TokenType.COLON -> {
            advance(); skipNewlines(); BlockExpr(parseIndentedBlock())
        }
        TokenType.IF -> parseIf()
        TokenType.MATCH -> parseMatch()
        TokenType.FOR -> parseFor(emptyList())
        TokenType.AT -> {
            // 循环级标注：@unroll for i in 0..8:
            val anns = parseAnnotations()
            if (!check(TokenType.FOR)) error("@标注目前只能用于 for 循环或顶层声明")
            parseFor(anns)
        }
        else -> error("期望表达式, 得到 ${peek().type}")
    }

    private fun parseArrayLit(): ArrayLit {
        expect(TokenType.LBRACKET)
        val elements = mutableListOf<Expr>()
        if (!check(TokenType.RBRACKET)) {
            do { elements.add(parseExpr()) } while (match(TokenType.COMMA))
        }
        expect(TokenType.RBRACKET)
        return ArrayLit(elements)
    }

    private fun parseIf(): IfExpr {
        expect(TokenType.IF)
        val cond = parseExpr()
        expect(TokenType.COLON)
        skipNewlines()
        val then = parseIndentedBlock()
        skipNewlines()
        val elseBranch = if (match(TokenType.ELSE)) {
            skipNewlines()
            if (check(TokenType.IF)) parseIf()
            else {
                expect(TokenType.COLON)
                skipNewlines()
                BlockExpr(parseIndentedBlock())
            }
        } else null
        return IfExpr(cond, then, elseBranch)
    }

    private fun parseMatch(): MatchExpr {
        expect(TokenType.MATCH)
        val subject = parseExpr()
        expect(TokenType.COLON)
        expect(TokenType.NEWLINE)
        expect(TokenType.INDENT)
        val arms = mutableListOf<MatchArm>()
        skipNewlines()
        while (!check(TokenType.DEDENT) && !check(TokenType.EOF)) {
            val pat = parsePattern()
            expect(TokenType.FAT_ARROW)
            arms.add(MatchArm(pat, parseExpr()))
            skipNewlines()
        }
        expect(TokenType.DEDENT)
        return MatchExpr(subject, arms)
    }

    private fun parsePattern(): Pattern {
        if (match(TokenType.LPAREN)) {
            val items = mutableListOf<Pattern>()
            if (!check(TokenType.RPAREN)) {
                do { items.add(parsePattern()) } while (match(TokenType.COMMA))
            }
            expect(TokenType.RPAREN)
            return TuplePat(items)
        }
        if (check(TokenType.IDENT)) {
            val name = advance().lexeme
            if (name == "_") return WildcardPat
            if (match(TokenType.LBRACE)) {
                val fields = mutableListOf<Pair<String, Pattern>>()
                if (!check(TokenType.RBRACE)) {
                    do {
                        val fname = expect(TokenType.IDENT).lexeme
                        expect(TokenType.COLON)
                        fields.add(fname to parsePattern())
                    } while (match(TokenType.COMMA))
                }
                expect(TokenType.RBRACE)
                return StructPat(name, fields)
            }
            return VarPat(name)
        }
        if (check(TokenType.INT)) return LitPat(IntLit(advance().lexeme.toLong()))
        if (check(TokenType.STRING)) return LitPat(StrLit(advance().lexeme))
        if (check(TokenType.TRUE)) { advance(); return LitPat(BoolLit(true)) }
        if (check(TokenType.FALSE)) { advance(); return LitPat(BoolLit(false)) }
        if (check(TokenType.NIL)) { advance(); return LitPat(NilLit) }
        error("期望模式, 得到 ${peek().type}")
    }

    private fun parseFor(annotations: List<Annotation>): ForExpr {
        expect(TokenType.FOR)
        val pat = parsePattern()
        expect(TokenType.IN)
        val iter = parseExpr()
        expect(TokenType.COLON)
        skipNewlines()
        return ForExpr(pat, iter, parseIndentedBlock(), annotations)
    }

    private fun parseType(): TypeRef {
        val name = expect(TokenType.IDENT).lexeme
        if (match(TokenType.LT)) {
            val args = mutableListOf<TypeRef>()
            do { args.add(parseType()) } while (match(TokenType.COMMA))
            expect(TokenType.GT)
            return TypeRef(name, args)
        }
        return TypeRef(name)
    }

    // ===== 辅助 =====

    private fun peek(): Token = tokens[pos]
    private fun peekAhead(n: Int): Token = tokens.getOrElse(pos + n) { tokens.last() }
    private fun advance(): Token = tokens[pos++]
    private fun check(t: TokenType): Boolean = peek().type == t
    private fun match(t: TokenType): Boolean = if (check(t)) { advance(); true } else false
    private fun expect(t: TokenType): Token {
        if (!check(t)) error("期望 $t, 得到 ${peek().type}")
        return advance()
    }
    private fun skipNewlines() { while (check(TokenType.NEWLINE)) advance() }
    private fun error(msg: String): Nothing =
        throw ParseException("$msg @ ${peek().line}:${peek().col}")
}
