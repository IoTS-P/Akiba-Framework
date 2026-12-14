package profile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.iotsplab.akiba.llm.agent.core.AgentHarnessDirective
import org.iotsplab.akiba.llm.agent.profile.ProfileHarness

/**
 * The hook script is reader-written code running inside the loop, so the cases that matter are
 * the unhelpful ones: a script that answers a point, one that ignores it, one that throws, and
 * one that does not compile at all. None of them may stop a turn.
 */
class ProfileHarnessTest {

    private fun script(body: String) = """
        class Hooks {
        $body
        }
    """.trimIndent()

    @Test
    fun `a hook that answers a point becomes a directive`() {
        val harness = ProfileHarness(
            script(
                """
                fun beforeChat(ctx: Map<String, Any?>): Map<String, Any?> =
                    mapOf("userMessages" to listOf("check the loader first"), "rejectAnswer" to true)
                """.trimIndent()
            )
        )
        val directive = harness.dispatch("beforeChat", mapOf("sessionId" to "s1"))
        assertEquals(listOf("check the loader first"), directive.userMessages)
        assertTrue(directive.rejectAnswer)
    }

    @Test
    fun `a point the script does not define is a no-op`() {
        val harness = ProfileHarness(script("""fun beforeChat(ctx: Map<String, Any?>) = emptyMap<String, Any?>()"""))
        assertEquals(AgentHarnessDirective.None, harness.dispatch("afterNoAction", emptyMap()))
    }

    @Test
    fun `a hook that throws leaves no opinion rather than failing the turn`() {
        val harness = ProfileHarness(
            script("""fun afterToolExecution(ctx: Map<String, Any?>): Map<String, Any?> = error("boom")""")
        )
        assertEquals(AgentHarnessDirective.None, harness.dispatch("afterToolExecution", emptyMap()))
    }

    @Test
    fun `a script that does not compile is ignored`() {
        val harness = ProfileHarness("class Hooks { this is not kotlin }")
        assertEquals(AgentHarnessDirective.None, harness.dispatch("beforeChat", emptyMap()))
    }

    @Test
    fun `directive fields are read from the map and unknown keys are ignored`() {
        val harness = ProfileHarness(script(""))
        val directive = harness.toDirective(
            mapOf(
                "systemPromptAppend" to "  stay on the loader  ",
                "skipCurrentAction" to true,
                "notAField" to "ignored",
                "userMessages" to listOf("a", 3, "b"),
            )
        )
        assertEquals("stay on the loader", directive.systemPromptAppend)
        assertTrue(directive.skipCurrentAction)
        assertEquals(listOf("a", "b"), directive.userMessages)
        assertNull(directive.loopBreakReason)
    }

    @Test
    fun `a hook returning something other than a map is a no-op`() {
        val harness = ProfileHarness(script(""))
        assertEquals(AgentHarnessDirective.None, harness.toDirective("just a string"))
        assertEquals(AgentHarnessDirective.None, harness.toDirective(null))
    }
}
