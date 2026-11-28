package lume.frontend

enum class TokenType {
    IDENT, INT, FLOAT, STRING,

    IF, ELSE, FOR, IN, MATCH, STRUCT, VAR, LET, TYPE, RETURN,
    TRUE, FALSE, NIL, GPU,

    PLUS, MINUS, STAR, SLASH, PERCENT,
    EQ, EQEQ, NEQ, LT, LTE, GT, GTE,
    AND, OR, NOT,
    ARROW, FAT_ARROW, COLON, DOT, RANGE, RANGE_INCLUSIVE, BANG, AT,

    LPAREN, RPAREN, LBRACKET, RBRACKET, LBRACE, RBRACE, COMMA, SEMICOLON,

    INDENT, DEDENT, NEWLINE,
    EOF,
}

data class Token(
    val type: TokenType,
    val lexeme: String,
    val line: Int,
    val col: Int,
) {
    override fun toString() = "$type('$lexeme')@$line:$col"
}