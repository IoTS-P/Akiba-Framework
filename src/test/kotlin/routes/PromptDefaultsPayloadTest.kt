package routes

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.iotsplab.akiba.server.routes.promptDefaultsPayload

/**
 * The panel fills its boxes from this payload. A key that goes missing does not fail loudly —
 * it shows as an empty box, which the reader reads as "the default has nothing here".
 */
class PromptDefaultsPayloadTest {

    @Test
    fun `every field the panel fills is present and non-blank`() {
        val payload = promptDefaultsPayload()
        assertEquals(setOf("systemPrompt", "agentRules", "protocol", "hookScript"), payload.keys)
        payload.forEach { (key, value) ->
            assertTrue((value as String).isNotBlank(), "$key must carry text")
        }
    }

    @Test
    fun `the default hook script is a compilable-looking Hooks class`() {
        val script = promptDefaultsPayload()["hookScript"] as String
        assertTrue(script.contains("class Hooks"), "the example must be a class named Hooks")
        assertTrue(script.contains("fun afterToolExecution"), "the example must show a real point")
        assertTrue(script.length > 200, "an example shorter than this teaches nothing")
    }

    @Test
    fun `the default rules carry the protocol block first`() {
        val rules = promptDefaultsPayload()["agentRules"] as String
        assertTrue(rules.trimStart().startsWith("<protocol>"), "the protocol block leads the rules")
    }
}
