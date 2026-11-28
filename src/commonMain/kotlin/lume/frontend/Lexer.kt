package lume.frontend

class LexException(message: String) : Exception(message)

class Lexer(private val source: String) {
    private var pos = 0
    private var line = 1
    private var col = 1
    private var atLineStart = true
    private val indentStack = mutableListOf(0)
    private val tokens = mutableListOf<Token>()

    fun tokenize(): List<Token> {
        while (pos < source.length) {
            if (atLineStart) {
                handleLineStart()
                atLineStart = false
                if (pos >= source.length) break
            }
            when (val c = source[pos]) {
                '\n' -> newline()
                '\r' -> pos++
                ' '  -> { pos++; col++ }
                '\t' -> error("Tab 不允许，请使用 4 空格缩进 (line $line)")
                '#'  -> skipComment()
                in 'a'..'z', in 'A'..'Z', '_' -> ident()
                in '0'..'9' -> number()
                '"'  -> string()
                else -> punct(c)
            }
        }
        while (indentStack.size > 1) {
            indentStack.removeLast()
            addToken(TokenType.DEDENT, "")
        }
        // 文件末尾没有 \n 时补一个 NEWLINE，保证 token 流以完整语句结尾。
        if (tokens.lastOrNull()?.type !in setOf(
                TokenType.NEWLINE, TokenType.INDENT, TokenType.DEDENT, TokenType.EOF
            )
        ) {
            addToken(TokenType.NEWLINE, "\n")
        }
        addToken(TokenType.EOF, "")
        return tokens
    }

    private fun handleLineStart() {
        var indent = 0
        while (pos < source.length && source[pos] == ' ') { indent++; pos++ }
        if (pos < source.length && source[pos] == '\t') {
            error("Tab 不允许，请使用 4 空格缩进 (line $line)")
        }
        col = indent + 1
        if (pos >= source.length) return
        if (source[pos] == '\n' || source[pos] == '\r' || source[pos] == '#') return

        val current = indentStack.last()
        when {
            indent > current -> {
                indentStack.add(indent)
                addToken(TokenType.INDENT, "")
            }
            indent < current -> {
                while (indentStack.size > 1 && indentStack.last() > indent) {
                    indentStack.removeLast()
                    addToken(TokenType.DEDENT, "")
                }
                if (indentStack.last() != indent) {
                    error("缩进不匹配: 期望 ${indentStack.last()} 空格，实际 $indent (line $line)")
                }
            }
        }
    }

    private fun newline() {
        val last = tokens.lastOrNull()?.type
        if (last != null && last != TokenType.NEWLINE &&
            last != TokenType.INDENT && last != TokenType.DEDENT
        ) {
            addToken(TokenType.NEWLINE, "\n")
        }
        pos++; line++; col = 1
        atLineStart = true
    }

    private fun skipComment() {
        while (pos < source.length && source[pos] != '\n') pos++
    }

    private fun ident() {
        val start = pos
        val startCol = col
        while (pos < source.length && (source[pos].isLetterOrDigit() || source[pos] == '_')) {
            pos++; col++
        }
        val text = source.substring(start, pos)
        tokens.add(Token(KEYWORDS[text] ?: TokenType.IDENT, text, line, startCol))
    }

    private fun number() {
        val start = pos
        val startCol = col
        while (pos < source.length && source[pos].isDigit()) { pos++; col++ }
        var isFloat = false
        if (pos + 1 < source.length && source[pos] == '.' && source[pos + 1].isDigit()) {
            isFloat = true
            pos++; col++
            while (pos < source.length && source[pos].isDigit()) { pos++; col++ }
        }
        val text = source.substring(start, pos)
        tokens.add(Token(if (isFloat) TokenType.FLOAT else TokenType.INT, text, line, startCol))
    }

    private fun string() {
        val startCol = col
        pos++; col++
        val sb = StringBuilder()
        while (pos < source.length && source[pos] != '"') {
            if (source[pos] == '\\' && pos + 1 < source.length) {
                pos++; col++
                sb.append(when (source[pos]) {
                    'n' -> '\n'; 't' -> '\t'; '\\' -> '\\'; '"' -> '"'
                    else -> source[pos]
                })
            } else {
                sb.append(source[pos])
            }
            pos++; col++
        }
        if (pos >= source.length) error("字符串未闭合 (line $line)")
        pos++; col++
        tokens.add(Token(TokenType.STRING, sb.toString(), line, startCol))
    }

    private fun punct(c: Char) {
        val startCol = col
        fun one(t: TokenType) { tokens.add(Token(t, c.toString(), line, startCol)); pos++; col++ }
        fun two(t: TokenType, next: Char, s: String) {
            if (pos + 1 < source.length && source[pos + 1] == next) {
                tokens.add(Token(t, s, line, startCol)); pos += 2; col += 2
            } else one(t.takeIf { false } ?: TokenType.EOF)
        }
        when (c) {
            '+' -> one(TokenType.PLUS)
            '-' -> if (pos + 1 < source.length && source[pos + 1] == '>') {
                tokens.add(Token(TokenType.ARROW, "->", line, startCol)); pos += 2; col += 2
            } else one(TokenType.MINUS)
            '*' -> one(TokenType.STAR)
            '/' -> one(TokenType.SLASH)
            '%' -> one(TokenType.PERCENT)
            '=' -> when {
                pos + 1 < source.length && source[pos + 1] == '=' -> {
                    tokens.add(Token(TokenType.EQEQ, "==", line, startCol)); pos += 2; col += 2
                }
                pos + 1 < source.length && source[pos + 1] == '>' -> {
                    tokens.add(Token(TokenType.FAT_ARROW, "=>", line, startCol)); pos += 2; col += 2
                }
                else -> one(TokenType.EQ)
            }
            '!' -> if (pos + 1 < source.length && source[pos + 1] == '=') {
                tokens.add(Token(TokenType.NEQ, "!=", line, startCol)); pos += 2; col += 2
            } else one(TokenType.BANG)
            '<' -> if (pos + 1 < source.length && source[pos + 1] == '=') {
                tokens.add(Token(TokenType.LTE, "<=", line, startCol)); pos += 2; col += 2
            } else one(TokenType.LT)
            '>' -> if (pos + 1 < source.length && source[pos + 1] == '=') {
                tokens.add(Token(TokenType.GTE, ">=", line, startCol)); pos += 2; col += 2
            } else one(TokenType.GT)
            '&' -> if (pos + 1 < source.length && source[pos + 1] == '&') {
                tokens.add(Token(TokenType.AND, "&&", line, startCol)); pos += 2; col += 2
            } else error("未知字符 & (line $line)")
            '|' -> if (pos + 1 < source.length && source[pos + 1] == '|') {
                tokens.add(Token(TokenType.OR, "||", line, startCol)); pos += 2; col += 2
            } else error("未知字符 | (line $line)")
            ':' -> one(TokenType.COLON)
            '@' -> one(TokenType.AT)
            '.' -> when {
                pos + 2 < source.length && source[pos + 1] == '.' && source[pos + 2] == '=' -> {
                    tokens.add(Token(TokenType.RANGE_INCLUSIVE, "..=", line, startCol)); pos += 3; col += 3
                }
                pos + 1 < source.length && source[pos + 1] == '.' -> {
                    tokens.add(Token(TokenType.RANGE, "..", line, startCol)); pos += 2; col += 2
                }
                else -> one(TokenType.DOT)
            }
            '(' -> one(TokenType.LPAREN)
            ')' -> one(TokenType.RPAREN)
            '[' -> one(TokenType.LBRACKET)
            ']' -> one(TokenType.RBRACKET)
            '{' -> one(TokenType.LBRACE)
            '}' -> one(TokenType.RBRACE)
            ',' -> one(TokenType.COMMA)
            ';' -> one(TokenType.SEMICOLON)
            else -> error("未知字符 '$c' (line $line:$col)")
        }
    }

    private fun addToken(type: TokenType, lexeme: String) {
        tokens.add(Token(type, lexeme, line, col))
    }

    private fun error(msg: String): Nothing = throw LexException(msg)

    companion object {
        private val KEYWORDS = mapOf(
            "if" to TokenType.IF, "else" to TokenType.ELSE,
            "for" to TokenType.FOR, "in" to TokenType.IN,
            "match" to TokenType.MATCH, "struct" to TokenType.STRUCT,
            "var" to TokenType.VAR, "let" to TokenType.LET,
            "type" to TokenType.TYPE, "return" to TokenType.RETURN,
            "true" to TokenType.TRUE, "false" to TokenType.FALSE,
            "nil" to TokenType.NIL, "gpu" to TokenType.GPU,
        )
    }
}