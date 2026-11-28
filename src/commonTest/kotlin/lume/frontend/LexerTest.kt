package lume.frontend

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class LexerTest {

    private fun types(src: String) = Lexer(src).tokenize().map { it.type }

    @Test
    fun bindingHasNoIndent() {
        assertEquals(
            listOf(
                TokenType.IDENT, TokenType.EQ, TokenType.INT,
                TokenType.NEWLINE, TokenType.EOF
            ),
            types("x = 42")
        )
    }

    @Test
    fun singleExprFnIsOneLine() {
        // -> 后面跟表达式，不应触发 INDENT
        assertEquals(
            listOf(
                TokenType.IDENT, TokenType.EQ, TokenType.LPAREN,
                TokenType.IDENT, TokenType.COLON, TokenType.IDENT,
                TokenType.RPAREN, TokenType.ARROW,
                TokenType.IDENT, TokenType.PLUS, TokenType.IDENT,
                TokenType.NEWLINE, TokenType.EOF
            ),
            types("add = (a: i64, b: i64) -> a + b")
        )
    }

    @Test
    fun blockEmitsIndentDedent() {
        val t = types(
            """
            f = (x: i32) -> (y: i32):
                y = x + 1
                y
            """.trimIndent()
        )
        assert(t.contains(TokenType.INDENT))
        assertEquals(1, t.count { it == TokenType.INDENT })
        assertEquals(1, t.count { it == TokenType.DEDENT })
        assertEquals(TokenType.EOF, t.last())
    }

    @Test
    fun nestedBlockEmitsTwoDedents() {
        val t = types(
            """
            f = () -> (n: i32):
                for i in 0..3:
                    n = i
                n
            """.trimIndent()
        )
        assertEquals(2, t.count { it == TokenType.INDENT })
        assertEquals(2, t.count { it == TokenType.DEDENT })
    }

    @Test
    fun tabIsRejected() {
        assertFailsWith<LexException> {
            Lexer("f = () -> (x: i32):\n\ty = 1\n\tx").tokenize()
        }
    }

    @Test
    fun emptyLinesAreIgnored() {
        val t = types("x = 1\n\n\ny = 2")
        // 只应有一个 NEWLINE 在 x 和 y 之间
        assertEquals(2, t.count { it == TokenType.NEWLINE })
    }
}
