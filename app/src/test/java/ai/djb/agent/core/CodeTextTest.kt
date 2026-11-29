package ai.djb.agent.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * These tests exist because the same class of bug broke three real builds in this
 * project: a brace counter that counted braces inside strings, then inside comments, then
 * a comment opener hidden inside prose that swallowed the rest of a file. Every case
 * below is one of those failures, frozen so it cannot come back.
 */
class CodeTextTest {

    @Test
    fun `braces inside string literals do not count`() {
        val code = """
            fun f() {
                val s = "{{not a brace pair}}"
                val t = "${'$'}{"nested"} and ${'$'}{"more"}"
            }
        """.trimIndent()

        val stripped = CodeText.stripLiteralsAndComments(code)
        assertEquals(0, stripped.count { it == '{' } - stripped.count { it == '}' })
    }

    @Test
    fun `braces inside a line comment do not count`() {
        val code = "fun f() { // this { comment is unbalanced\n}"
        val stripped = CodeText.stripLiteralsAndComments(code)
        assertEquals(0, stripped.count { it == '{' } - stripped.count { it == '}' })
    }

    @Test
    fun `braces inside a block comment do not count`() {
        val code = """
            /**
             * A doc comment mentioning { an opening brace
             */
            fun f() { }
        """.trimIndent()
        val stripped = CodeText.stripLiteralsAndComments(code)
        assertEquals(0, stripped.count { it == '{' } - stripped.count { it == '}' })
    }

    @Test
    fun `an unclosed block comment is detected`() {
        // This exact shape broke a CI build: a glob written as two characters opened a
        // nested comment and silently consumed the rest of the file.
        val broken = "fun f() { }\n/* a glob written inline in prose\nfun g() { }"
        assertTrue(CodeText.hasNestedCommentTrap(broken))
    }

    @Test
    fun `a balanced comment is not a trap`() {
        val fine = "/** doc */\nfun f() { }"
        assertFalse(CodeText.hasNestedCommentTrap(fine))
    }

    @Test
    fun `nested block comments are tracked by depth`() {
        // Kotlin allows nesting, so a naive first-close wins implementation is wrong.
        val nested = "/* outer /* inner */ still comment */ fun f() { }"
        val stripped = CodeText.stripLiteralsAndComments(nested)
        assertTrue(stripped.contains("fun f()"))
    }

    @Test
    fun `char literals containing a quote do not open a string`() {
        val code = "fun f() { val c = '\"'\n}"
        val stripped = CodeText.stripLiteralsAndComments(code)
        assertEquals(0, stripped.count { it == '{' } - stripped.count { it == '}' })
    }

    @Test
    fun `raw strings do not terminate on a single quote`() {
        val code = "fun f() {\n val s = \"\"\"a \" b\"\"\"\n}"
        val stripped = CodeText.stripLiteralsAndComments(code)
        assertEquals(0, stripped.count { it == '{' } - stripped.count { it == '}' })
    }
}
