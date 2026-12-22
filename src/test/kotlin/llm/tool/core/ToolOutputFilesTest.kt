package org.iotsplab.akiba.llm.tool.core

import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.iotsplab.akiba.llm.agent.core.ToolResultContext
import org.iotsplab.akiba.llm.tool.project.previewOutput

class ToolOutputFilesTest {

    @Test
    fun `default name carries tool name and timestamp and stays short`() {
        val a = ToolOutputFiles.defaultFileName("run_plan", Instant.parse("2026-12-15T16:34:06Z"))
        val b = ToolOutputFiles.defaultFileName("run_plan", Instant.parse("2026-12-15T16:34:06Z"))
        assertTrue(a.startsWith("run_plan-"), a)
        assertTrue(a.endsWith(".log"), a)
        assertTrue(a.length <= 48, "too long: $a")
        // Same instant twice still differs: a timestamp alone collides in a parallel batch.
        assertTrue(a != b)
    }

    @Test
    fun `target resolves the requested path or falls back to tool-outputs`() {
        val ws = Files.createTempDirectory("tool-output-test")
        val default = ToolOutputFiles.targetFor(ws, "run_module", null)
        assertEquals("tool-outputs/${default.file.fileName}", default.display)
        assertEquals(ws.resolve("tool-outputs").normalize(), default.file.parent)

        val custom = ToolOutputFiles.targetFor(ws, "run_module", "notes/out.txt")
        assertEquals(ws.resolve("notes/out.txt").normalize(), custom.file)
        assertEquals("notes/out.txt", custom.display)

        val absolute = ws.resolve("abs.log")
        val abs = ToolOutputFiles.targetFor(ws, "run_module", absolute.toString())
        assertEquals(absolute, abs.file)
    }

    @Test
    fun `save writes the output and pruning keeps the 50 newest files`() {
        val ws = Files.createTempDirectory("tool-output-prune")
        val dir = ws.resolve(ToolOutputFiles.OUTPUT_DIR)
        Files.createDirectories(dir)
        val files = (1..60).map { i ->
            dir.resolve("old-%02d.log".format(i)).also { Files.writeString(it, "x$i") }
        }
        ToolOutputFiles.prune(ws)
        val remaining = Files.list(dir).use { it.toList() }
        assertEquals(ToolOutputFiles.MAX_FILES, remaining.size)

        val target = ToolOutputFiles.targetFor(ws, "demo", null)
        ToolOutputFiles.save(target, "the output", ws)
        assertEquals("the output", Files.readString(target.file))
    }

    @Test
    fun `observation path becomes the database reference and leaves the text out`() {
        val raw = "line one\nline two"
        val stored = ToolResultContext.prepareForStorage(raw)
        val observation = ToolResultContext.formatCurrentResult(raw, stored, "tool-outputs/demo-1.log")
        assertTrue(observation.contains("output_file: tool-outputs/demo-1.log"), observation)
        assertFalse(observation.contains("read_history_tool_call"), observation)

        val reference = ToolOutputFiles.referenceFromObservation(observation)
        assertEquals("[tool output saved to tool-outputs/demo-1.log]", reference)
        assertNull(reference?.let { if (it.contains("line one")) it else null })

        // A synthetic observation without the marker leaves nothing to strip.
        assertNull(ToolOutputFiles.referenceFromObservation("plain text result"))
    }

    @Test
    fun `the outputFile parameter is on every tool and never reaches the tool body`() {
        var seen: Map<String, Any?>? = null
        val tool = Tool(name = "demo", description = "d", parameters = emptyList()) { args ->
            seen = args
            "ok"
        }
        assertTrue(tool.allParameters.any { it.name == OUTPUT_FILE_ARG })
        assertEquals("ok", tool.safeExecute(mapOf(OUTPUT_FILE_ARG to "x.log", BACKGROUND_ARG to false)))
        assertNotNull(seen)
        assertFalse(seen!!.containsKey(OUTPUT_FILE_ARG))
        assertFalse(seen!!.containsKey(BACKGROUND_ARG))
    }

    @Test
    fun `oversized output keeps the first 300 KiB and the last 700 KiB of the file`() {
        val ws = Files.createTempDirectory("tool-output-large")
        val target = ToolOutputFiles.targetFor(ws, "run_script", null)
        val raw = "A".repeat(ToolOutputFiles.FILE_HEAD_BYTES) +
            "B".repeat(400_000) +
            "C".repeat(ToolOutputFiles.FILE_TAIL_BYTES)
        val saved = ToolOutputFiles.save(target, raw, ws)
        assertTrue(saved.truncated)
        val text = Files.readString(target.file)
        assertTrue(text.startsWith("AAA"), "head kept")
        assertTrue(text.endsWith("CCC"), "tail kept")
        assertFalse(text.contains("BBBBBB"), "middle dropped")
        assertTrue(text.contains("output truncated for file"), "marker present")
        assertEquals("file_head_tail_1000kb", ToolResultContext.prepareForStorage(raw, saved).storagePolicy)
    }

    @Test
    fun `long output shown to the model is first 2000 and last 6000 characters`() {
        val raw = "H".repeat(2000) + "M".repeat(2000) + "T".repeat(6000)
        val observation = ToolResultContext.formatCurrentResult(
            raw,
            ToolResultContext.prepareForStorage(raw),
            "tool-outputs/demo.log",
        )
        assertTrue(observation.contains("first 2000 and the last 6000"))
        assertTrue(observation.contains("H".repeat(2000)))
        assertTrue(observation.contains("T".repeat(6000)))
        assertFalse(observation.contains("M".repeat(100)))
        assertTrue(observation.contains("read it with read_file"))
    }

    @Test
    fun `reference reads get a larger context limit so the whole document arrives`() {
        val doc = "H".repeat(2000) + "M".repeat(8000) + "T".repeat(6000)
        val stored = ToolResultContext.prepareForStorage(doc)
        val defaultView = ToolResultContext.formatCurrentResult(doc, stored, "tool-outputs/a.log")
        assertFalse(defaultView.contains("M".repeat(1000)), "default view drops the middle")
        val wide = ToolResultContext.formatCurrentResult(doc, stored, "tool-outputs/a.log", maxChars = 20_000)
        assertTrue(wide.contains("M".repeat(8000)), "wide view keeps the whole document")
        assertFalse(wide.contains("TRUNCATED for context"))
    }

    @Test
    fun `background output file exists empty and receives streamed text before it finishes`() {
        val ws = Files.createTempDirectory("tool-output-stream")
        val target = ToolOutputFiles.targetFor(ws, "run_plan", null)
        ToolOutputFiles.touch(target)
        assertTrue(Files.exists(target.file))
        assertEquals(0L, Files.size(target.file))
        ToolOutputFiles.appendStreamed(target, "Running plan: plans/a.kts\n")
        assertEquals("Running plan: plans/a.kts\n", Files.readString(target.file))
        ToolOutputFiles.save(target, "final text", ws)
        assertEquals("final text", Files.readString(target.file))
    }

    @Test
    fun `reference tool output is not compacted when it ages out of the recent window`() {
        val longDoc = "D".repeat(9000)
        val old = (1..5).map { i ->
            org.iotsplab.akiba.llm.memory.AgentChatMessage(
                role = "tool", content = "short $i", toolCallId = "c$i", toolName = "run_script",
            )
        }
        val messages = listOf(
            org.iotsplab.akiba.llm.memory.AgentChatMessage(
                role = "tool", content = longDoc, toolCallId = "skill", toolName = "read_skill",
            ),
            org.iotsplab.akiba.llm.memory.AgentChatMessage(
                role = "tool", content = longDoc, toolCallId = "script", toolName = "run_script",
            ),
        ) + old
        val compacted = ToolResultContext.compactHistoricalToolMessages(messages)
        assertEquals(longDoc, compacted[0].content, "skill text stays whole")
        assertTrue(compacted[1].content.length < longDoc.length, "ordinary tool output is compacted")
    }

    @Test
    fun `a batched assistant reply keeps all of its tool results full`() {
        val outputs = (1..5).map { i -> "R$i-".repeat(2250) }
        val messages = listOf(
            org.iotsplab.akiba.llm.memory.AgentChatMessage(role = "assistant", content = "calling tools"),
        ) + outputs.mapIndexed { i, out ->
            org.iotsplab.akiba.llm.memory.AgentChatMessage(
                role = "tool", content = out, toolCallId = "c$i", toolName = "run_script",
            )
        }
        val compacted = ToolResultContext.compactHistoricalToolMessages(messages)
        for (i in outputs.indices) {
            assertEquals(outputs[i], compacted[i + 1].content, "batch result $i must stay full")
        }
    }

    @Test
    fun `older batches are compacted when the next assistant reply starts`() {
        val first = "A".repeat(9000)
        val second = "B".repeat(9000)
        val latest = "C".repeat(9000)
        val messages = listOf(
            org.iotsplab.akiba.llm.memory.AgentChatMessage(role = "assistant", content = "old batch"),
            org.iotsplab.akiba.llm.memory.AgentChatMessage(
                role = "tool", content = first, toolCallId = "c1", toolName = "run_script",
            ),
            org.iotsplab.akiba.llm.memory.AgentChatMessage(
                role = "tool", content = second, toolCallId = "c2", toolName = "run_script",
            ),
            org.iotsplab.akiba.llm.memory.AgentChatMessage(role = "assistant", content = "new batch"),
            org.iotsplab.akiba.llm.memory.AgentChatMessage(
                role = "tool", content = latest, toolCallId = "c3", toolName = "run_script",
            ),
        )
        val compacted = ToolResultContext.compactHistoricalToolMessages(messages)
        assertTrue(compacted[1].content.length < first.length, "older batch result 1 is compacted")
        assertTrue(compacted[2].content.length < second.length, "older batch result 2 is compacted")
        assertEquals(latest, compacted[4].content, "the latest batch stays full")
        // Rebuilding the context must leave the compacted older batch unchanged.
        val again = ToolResultContext.compactHistoricalToolMessages(compacted)
        assertEquals(compacted[1].content, again[1].content)
        assertEquals(compacted[2].content, again[2].content)
    }

    @Test
    fun `background preview stops at 10 lines or 1024 bytes whichever is shorter`() {
        val twenty = (1..20).joinToString("\n") { "line $it" }
        val byLines = previewOutput(twenty)
        assertEquals(10, byLines.count { it == '\n' })
        assertTrue(byLines.startsWith("line 1\n"))
        assertFalse(byLines.contains("line 11"))

        val wide = (1..3).joinToString("\n") { "x".repeat(600) }
        val byBytes = previewOutput(wide)
        assertTrue(byBytes.toByteArray().size <= 1024)
        assertEquals(1, byBytes.count { it == '\n' })

        val tiny = "a\nb\nc"
        assertEquals(tiny, previewOutput(tiny))
    }
}
