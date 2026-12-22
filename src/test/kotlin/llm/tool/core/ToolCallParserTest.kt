package org.iotsplab.akiba.llm.tool.core

import org.iotsplab.akiba.llm.client.ChatCompletion
import org.iotsplab.akiba.llm.client.NativeToolCall
import kotlin.test.Test
import kotlin.test.assertEquals

/** Native tool-call arguments that models wrap or close with an extra brace. */
class ToolCallParserTest {

    private fun completion(argumentsJson: String) = ChatCompletion(
        content = "",
        toolCalls = listOf(NativeToolCall("call_1", "run_plan", argumentsJson)),
    )

    @Test
    fun `native arguments nested under an arguments object are unwrapped`() {
        val calls = ToolCallParser.parseAllFromCompletion(
            completion("""{"arguments": {"code": "println(1)", "background": true}}""")
        )
        assertEquals(1, calls.size)
        assertEquals("run_plan", calls[0].name)
        assertEquals("println(1)", calls[0].arguments["code"])
        assertEquals(true, calls[0].arguments["background"])
    }

    @Test
    fun `native arguments nested as a JSON string are unwrapped`() {
        val calls = ToolCallParser.parseAllFromCompletion(
            completion("""{"arguments": "{\"code\": \"println(2)\", \"background\": true}"}""")
        )
        assertEquals("println(2)", calls[0].arguments["code"])
        assertEquals(true, calls[0].arguments["background"])
    }

    @Test
    fun `a trailing brace after the native arguments object is ignored`() {
        val calls = ToolCallParser.parseAllFromCompletion(
            completion("""{"arguments": {"code": "println(3)"}}}""")
        )
        assertEquals("println(3)", calls[0].arguments["code"])
    }

    @Test
    fun `normal native arguments are left untouched`() {
        val calls = ToolCallParser.parseAllFromCompletion(
            completion("""{"code": "println(4)", "background": false}""")
        )
        assertEquals("println(4)", calls[0].arguments["code"])
        assertEquals(false, calls[0].arguments["background"])
    }
}
