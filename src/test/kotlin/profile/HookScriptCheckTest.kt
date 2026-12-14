package profile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.iotsplab.akiba.llm.agent.profile.HookScriptCheck

/**
 * The point of checking a hook script is that the reader learns about a mistake while looking
 * at the code, so the cases that matter are the shapes of answer: clean, broken, and the
 * compiler's own report read back with line numbers.
 */
class HookScriptCheckTest {

    @Test
    fun `a script that compiles reports nothing`() {
        val source = """
            class Hooks {
                fun beforeChat(ctx: Map<String, Any?>): Map<String, Any?> =
                    mapOf("userMessages" to listOf("hi"))
            }
        """.trimIndent()
        assertEquals(emptyList(), HookScriptCheck.check(source))
    }

    @Test
    fun `a blank script is not a mistake`() {
        assertEquals(emptyList(), HookScriptCheck.check(""))
        assertEquals(emptyList(), HookScriptCheck.check("   \n  "))
    }

    @Test
    fun `a broken script comes back with a line and a sentence`() {
        val problems = HookScriptCheck.check(
            """
            class Hooks {
                fun beforeChat(ctx: Map<String, Any?>) = notDefinedAnywhere(ctx)
            }
            """.trimIndent()
        )
        assertTrue(problems.isNotEmpty(), "a script that does not compile must say so")
        val first = problems.first()
        assertEquals(2, first.line)
        assertTrue(first.message.contains("notDefinedAnywhere"), first.message)
    }

    @Test
    fun `the compiler report is read back with line numbers`() {
        val report = """
            Hooks.kt:12:5: error: unresolved reference 'nope'.
            Hooks.kt:14:1: error: expecting a top level declaration.
        """.trimIndent()
        val problems = HookScriptCheck.problemsIn(report)
        assertEquals(listOf(12, 14), problems.map { it.line })
        assertEquals("unresolved reference 'nope'.", problems.first().message)
    }

    @Test
    fun `a report that names no line is still shown`() {
        val problems = HookScriptCheck.problemsIn("the Kotlin compiler is not installed")
        assertEquals(null, problems.single().line)
        assertTrue(problems.single().message.contains("not installed"))
    }
}
