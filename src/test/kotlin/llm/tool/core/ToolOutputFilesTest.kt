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
