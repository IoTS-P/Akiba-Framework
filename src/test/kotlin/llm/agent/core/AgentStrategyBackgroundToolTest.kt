package org.iotsplab.akiba.llm.agent.core

import dev.langchain4j.agent.tool.ToolSpecification
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.iotsplab.akiba.llm.client.AkibaLLMClient
import org.iotsplab.akiba.llm.client.ChatChunk
import org.iotsplab.akiba.llm.client.ChatCompletion
import org.iotsplab.akiba.llm.client.LLMConfig
import org.iotsplab.akiba.llm.client.LLMProvider
import org.iotsplab.akiba.llm.memory.AgentChatMessage
import org.iotsplab.akiba.llm.memory.InMemoryChatMemory
import org.iotsplab.akiba.llm.tool.core.BackgroundToolTask
import org.iotsplab.akiba.llm.tool.core.BackgroundTools
import org.iotsplab.akiba.llm.tool.core.Tool
import org.iotsplab.akiba.llm.tool.core.ToolParameter
import org.iotsplab.akiba.llm.tool.core.ToolRegistry

/** A tool call carrying `background: true` leaves the turn and runs on its own. */
class AgentStrategyBackgroundToolTest {

    private class IdleClient : AkibaLLMClient {
        override val config = LLMConfig(
            provider = LLMProvider.DEEP_SEEK,
            modelName = "test-model",
            apiKey = "test-key",
        )

        override fun chat(
            systemPrompt: String?,
            messages: List<AgentChatMessage>,
            tools: List<ToolSpecification>?,
        ): ChatCompletion = ChatCompletion(content = "unused", finishReason = "stop")

        override fun chatStream(
            systemPrompt: String?,
            messages: List<AgentChatMessage>,
            tools: List<ToolSpecification>?,
        ): Flow<ChatChunk> = emptyFlow()

        override fun supportsToolCalling(): Boolean = true

        override fun close() = Unit
    }

    private fun context(registry: ToolRegistry, sessionId: String): StrategyContext = StrategyContext(
        client = IdleClient(),
        memory = InMemoryChatMemory(),
        memoryManager = null,
        toolRegistry = registry,
        sessionId = sessionId,
        systemPrompt = "system",
        maxIterations = 3,
        enrichSystemPromptWithMemory = false,
        auditToolCalls = false,
    )

    @Test
    fun `a background call returns at once and the work finishes on its own`() = runBlocking {
        val registry = ToolRegistry()
        registry.register(
            Tool(
                name = "slow",
                description = "sleeps, then answers",
                parameters = listOf(ToolParameter("text", "string", "what to say")),
            ) { args ->
                Thread.sleep(700)
                "slow-done:" + (args["text"] ?: "")
            }
        )
        val session = "bg-test-${System.nanoTime()}"
        val ctx = context(registry, session)
        val call = ParsedToolCall(
            callId = "call-1",
            name = "slow",
            arguments = mapOf("text" to "x", "background" to true),
            argumentsJson = """{"text":"x","background":true}""",
        )

        val startedAt = System.currentTimeMillis()
        val result = ctx.executeToolWithDuration(call)
        val elapsed = System.currentTimeMillis() - startedAt

        assertTrue(elapsed < 500, "a background call blocked the turn for ${elapsed}ms")
        assertTrue(
            result.output.contains("Started 'slow' in the background"),
            "the model should be told the task started: ${result.output}",
        )
        assertEquals(1, ctx.stats.toolCallsMade)

        var status: String? = null
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            val task = BackgroundTools.list(session).firstOrNull { it.toolName == "slow" }
            if (task?.finishedAt != null) {
                status = task.status
                break
            }
            Thread.sleep(30)
        }
        assertEquals(BackgroundToolTask.DONE, status, "the background task never finished")
        val finished = BackgroundTools.list(session).first { it.toolName == "slow" }
        assertTrue(
            finished.resultSummary?.contains("slow-done:x") == true,
            "result summary should carry the output: ${finished.resultSummary}",
        )
    }
}
