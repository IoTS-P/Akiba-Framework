package org.iotsplab.akiba.llm.tool.core

import dev.langchain4j.model.chat.request.json.JsonBooleanSchema
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The runtime-provided `background` switch every tool accepts. */
class BackgroundToolsTest {

    private fun echoTool() = Tool(
        name = "echo",
        description = "echo the text back",
        parameters = listOf(ToolParameter("text", "string", "what to say")),
    ) { args -> "echo:" + (args["text"] ?: "") }

    @Test
    fun `every tool advertises an optional boolean background switch`() {
        val spec = assertNotNull(echoTool().toToolSpecification().parameters())
        val switch = spec.properties()["background"]
        assertTrue(switch is JsonBooleanSchema, "background must be a boolean parameter")
        assertFalse(spec.required().contains("background"), "background is optional")
    }

    @Test
    fun `background is recognised from booleans, strings and numbers`() {
        val tool = echoTool()
        assertTrue(tool.backgroundRequested(mapOf("background" to true)))
        assertTrue(tool.backgroundRequested(mapOf("background" to "true")))
        assertTrue(tool.backgroundRequested(mapOf("background" to "yes")))
        assertTrue(tool.backgroundRequested(mapOf("background" to 1)))
        assertFalse(tool.backgroundRequested(mapOf("background" to false)))
        assertFalse(tool.backgroundRequested(mapOf("background" to "false")))
        assertFalse(tool.backgroundRequested(emptyMap()))
    }

    @Test
    fun `the switch reaches the runtime but not the tool body`() {
        val seen = AtomicReference<Map<String, Any?>>()
        val tool = Tool(name = "spy", description = "record its args") { args ->
            seen.set(args)
            "ok"
        }
        val out = tool.safeExecute(mapOf("background" to true))
        assertTrue(out == "ok", "a background call must not be an argument error: $out")
        assertEquals(emptyMap(), seen.get(), "the tool never asked for the switch")
    }

    @Test
    fun `a background call runs on its own and reports its result`() {
        val finished = AtomicReference<BackgroundToolTask>()
        val output = AtomicReference<String>()
        val latch = CountDownLatch(1)
        val tool = Tool(name = "slow_echo", description = "waits for the latch", parameters = listOf(
            ToolParameter("text", "string", "what to say"),
        )) { args ->
            Thread.sleep(50)
            "done:" + (args["text"] ?: "")
        }

        val task = BackgroundTools.launch("session-1", tool, mapOf("text" to "hi", "background" to true)) { t, out ->
            finished.set(t)
            output.set(out)
            latch.countDown()
        }

        assertTrue(latch.await(5, TimeUnit.SECONDS), "the background call never finished")
        assertEquals("done:hi", output.get())
        val done = assertNotNull(finished.get())
        assertEquals(BackgroundToolTask.DONE, done.status)
        assertEquals("slow_echo", done.toolName)
        assertNotNull(done.finishedAt)
        assertEquals(task.id, done.id)
        assertTrue(BackgroundTools.list("session-1").any { it.id == task.id })
        assertTrue(BackgroundTools.list("other-session").none { it.id == task.id })
    }

    @Test
    fun `a running task can stream output that the inspector can read before it ends`() {
        val released = CountDownLatch(1)
        val streamedOne = CountDownLatch(1)
        val tool = Tool(name = "printer", description = "prints while it runs") {
            BackgroundTools.appendOutput("line one\n")
            streamedOne.countDown()
            released.await(5, TimeUnit.SECONDS)
            "final text"
        }
        val finished = CountDownLatch(1)
        val task = BackgroundTools.launch("session-3", tool, emptyMap()) { _, _ -> finished.countDown() }
        assertTrue(streamedOne.await(5, TimeUnit.SECONDS))
        assertTrue(
            BackgroundTools.outputOf(task.id) == "line one\n",
            "streamed output should be readable while running: ${BackgroundTools.outputOf(task.id)}",
        )
        released.countDown()
        assertTrue(finished.await(5, TimeUnit.SECONDS))
        assertEquals("final text", BackgroundTools.outputOf(task.id), "finished task shows its result")
        // Outside a background task the call is simply ignored.
        BackgroundTools.appendOutput("stray")
    }

    @Test
    fun `output is capped so a runaway printer cannot grow it without bound`() {
        val tool = Tool(name = "silly", description = "prints far too much") {
            val chunk = "x".repeat(10_000)
            repeat(200) { BackgroundTools.appendOutput(chunk) }
            "done"
        }
        val finished = CountDownLatch(1)
        val task = BackgroundTools.launch("session-4", tool, emptyMap()) { _, _ -> finished.countDown() }
        assertTrue(finished.await(5, TimeUnit.SECONDS))
        assertTrue(BackgroundTools.outputOf(task.id).length <= BackgroundTools.MAX_OUTPUT_CHARS)
    }

    @Test
    fun `a failing background call is reported as failed, not thrown`() {
        val finished = AtomicReference<BackgroundToolTask>()
        val latch = CountDownLatch(1)
        val tool = Tool(name = "explode", description = "throws") { error("boom") }

        BackgroundTools.launch("session-2", tool, emptyMap()) { t, _ ->
            finished.set(t)
            latch.countDown()
        }

        assertTrue(latch.await(5, TimeUnit.SECONDS))
        val done = assertNotNull(finished.get())
        assertEquals(BackgroundToolTask.FAILED, done.status)
        assertTrue(done.error?.contains("boom") == true, "error text should say why: ${done.error}")
    }

    @Test
    fun `a stale running task is settled when its worker does not answer`() {
        val id = "stale-${System.nanoTime()}"
        val started = System.currentTimeMillis()
        BackgroundTools.upsert(
            BackgroundToolTask(id = id, sessionId = "session-stale", toolName = "run_plan",
                argsSummary = "stale", startedAt = started)
        )
        assertTrue(BackgroundTools.requestCancel(id))
        assertTrue(BackgroundTools.finishCancelledIfStillRunning(id))
        val settled = BackgroundTools.list("session-stale").first { it.id == id }
        assertEquals(BackgroundToolTask.CANCELLED, settled.status)
        assertNotNull(settled.finishedAt)
        assertEquals("Stopped by user", settled.resultSummary)
        assertFalse(BackgroundTools.finishCancelledIfStillRunning(id), "a finished task is not settled twice")
        BackgroundTools.removeFinished("session-stale", id)
    }

    @Test
    fun `a running background call can be stopped by the user`() {
        val started = CountDownLatch(1)
        val finished = AtomicReference<BackgroundToolTask>()
        val latch = CountDownLatch(1)
        val tool = Tool(name = "long_sleep", description = "sleeps until interrupted") {
            BackgroundTools.appendOutput("working\n")
            started.countDown()
            try {
                Thread.sleep(30_000)
            } catch (_: InterruptedException) {
                // A tool that cleans up on interrupt returns normally; the registry still
                // records the task as cancelled, not as done.
            }
            "after sleep"
        }

        val task = BackgroundTools.launch("session-cancel", tool, emptyMap()) { t, _ ->
            finished.set(t)
            latch.countDown()
        }

        assertTrue(started.await(5, TimeUnit.SECONDS), "the tool never started")
        assertTrue(BackgroundTools.requestCancel(task.id), "stop should be accepted while running")
        assertTrue(latch.await(5, TimeUnit.SECONDS), "the cancelled task never settled")
        val done = assertNotNull(finished.get())
        assertEquals(BackgroundToolTask.CANCELLED, done.status)
        assertTrue(done.resultSummary?.contains("working") == true,
            "streamed output should survive the stop: ${done.resultSummary}")
        assertTrue(done.resultSummary?.contains("stopped") == true)
        assertFalse(BackgroundTools.isCancelRequested(task.id), "the stop request is cleared on finish")
    }
}
