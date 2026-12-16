package org.iotsplab.akiba.llm.tool.project

import java.nio.charset.StandardCharsets
import org.iotsplab.akiba.llm.agent.module.AgentModule
import org.iotsplab.akiba.llm.tool.core.BackgroundToolTask
import org.iotsplab.akiba.llm.tool.core.BackgroundTools
import org.iotsplab.akiba.llm.tool.core.Tool
import org.iotsplab.akiba.llm.tool.core.ToolParameter

/** Lines of a task's output shown by the tool; a busy tool would otherwise flood the context. */
private const val PREVIEW_MAX_LINES = 10

/** Bytes of a task's output shown by the tool; whichever limit is hit first wins. */
private const val PREVIEW_MAX_BYTES = 1024

/**
 * Lets the agent look at the background tool calls started in its conversation.
 *
 * A background call returns at once and the completion message arrives later; between those
 * two points the agent otherwise has no idea whether the task is progressing, stuck, or how
 * far along it is. This answers that: status, elapsed time, output file and a short preview.
 */
fun BackgroundTasksTool(parent: AgentModule): Tool = Tool(
    name = "background_tasks",
    description = buildString {
        appendLine("Check the background tool calls started in this conversation.")
        appendLine("- Without taskId: lists every task with its id, tool, status, elapsed time, args and output file.")
        appendLine("- With taskId: shows that task's status, elapsed time, output file and output preview.")
        appendLine()
        appendLine("`run_plan` streams its console output while it runs, so this is how you watch")
        appendLine("a long plan's progress. Other tools report only when they finish.")
        appendLine("The preview is capped at 10 lines or 1024 bytes, whichever is shorter; the full")
        appendLine("output is in the task's output file (read it with read_file). Finished tasks stay")
        appendLine("listed for 24 hours, then disappear. Do not poll in a tight loop: check when you")
        appendLine("need to know where things stand.")
    },
    parameters = listOf(
        ToolParameter(
            "taskId", "string",
            "Full task id or its first 8 characters; omit to list every task of this conversation.",
            required = false,
        ),
    ),
    saveOutputFile = false,
) { args ->
    val sessionId = parent.agentSessionId
    if (sessionId.isNullOrBlank()) {
        return@Tool "No session: background tasks belong to a conversation."
    }
    val all = BackgroundTools.list(sessionId)
    val wanted = (args["taskId"] as? String)?.trim()?.takeIf { it.isNotEmpty() }

    fun elapsed(task: BackgroundToolTask): String {
        val ms = (task.finishedAt ?: System.currentTimeMillis()) - task.startedAt
        val secs = ms / 1000
        return if (secs < 60) "${secs}s" else "${secs / 60}m ${secs % 60}s"
    }

    if (wanted == null) {
        if (all.isEmpty()) return@Tool "No background tasks in this conversation."
        return@Tool buildString {
            appendLine("Background tasks (${all.size}):")
            all.forEach { t ->
                appendLine("- ${t.id.take(8)}  ${t.toolName}  ${t.status}  ${elapsed(t)}  args: ${t.argsSummary}")
                t.outputPath?.let { appendLine("    output: $it") }
            }
            appendLine()
            appendLine("Call background_tasks with taskId=<id> to read a task's status and output preview.")
        }
    }

    val task = all.firstOrNull { it.id == wanted || it.id.startsWith(wanted) }
        ?: return@Tool "No background task '$wanted' in this conversation. Known: " +
            (all.joinToString(", ") { it.id.take(8) }.ifEmpty { "(none)" })

    val output = BackgroundTools.outputOf(task.id)
    return@Tool buildString {
        appendLine("Task ${task.id}")
        appendLine("tool: ${task.toolName}")
        appendLine("status: ${task.status} (elapsed ${elapsed(task)})")
        appendLine("args: ${task.argsSummary}")
        val path = task.outputPath
        appendLine("output_file: ${path ?: "(none)"}")
        if (output.isEmpty()) {
            if (task.status == BackgroundToolTask.RUNNING) {
                appendLine("output: (none yet — this tool reports its output when it finishes)")
            } else {
                appendLine("output: (empty)")
            }
        } else {
            val preview = previewOutput(output)
            val newlines = preview.count { it == '\n' }
            val shownLines = if (preview.isEmpty()) 0 else if (preview.endsWith("\n")) newlines else newlines + 1
            val shownBytes = preview.toByteArray(StandardCharsets.UTF_8).size
            appendLine("output (first $shownLines line(s) / $shownBytes bytes; capped at $PREVIEW_MAX_LINES lines or $PREVIEW_MAX_BYTES bytes — full text in output_file):")
            append(preview)
            if (!preview.endsWith("\n")) appendLine()
            if (shownBytes < output.toByteArray(StandardCharsets.UTF_8).size || preview.length < output.length) {
                appendLine("... (preview truncated; read the output file for the rest)")
            }
        }
    }
}

/**
 * The first lines of [output] the tool is allowed to show: at most [maxLines] lines or
 * [maxBytes] UTF-8 bytes, whichever limit is reached first.
 */
internal fun previewOutput(output: String, maxLines: Int = PREVIEW_MAX_LINES, maxBytes: Int = PREVIEW_MAX_BYTES): String {
    if (output.isEmpty()) return ""
    val sb = StringBuilder()
    var bytes = 0
    var lines = 0
    var index = 0
    while (index < output.length && lines < maxLines) {
        val newline = output.indexOf('\n', index)
        val line = if (newline < 0) output.substring(index) else output.substring(index, newline)
        val withBreak = if (newline < 0) line else line + "\n"
        val lineBytes = withBreak.toByteArray(StandardCharsets.UTF_8).size
        if (bytes + lineBytes > maxBytes) {
            sb.append(takeUtf8Bytes(withBreak, maxBytes - bytes))
            break
        }
        sb.append(withBreak)
        bytes += lineBytes
        lines++
        index = if (newline < 0) output.length else newline + 1
    }
    return sb.toString()
}

/** Longest prefix of [text] whose UTF-8 form fits in [maxBytes]. */
private fun takeUtf8Bytes(text: String, maxBytes: Int): String {
    if (maxBytes <= 0) return ""
    val out = StringBuilder()
    var used = 0
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        val piece = String(Character.toChars(cp))
        val size = piece.toByteArray(StandardCharsets.UTF_8).size
        if (used + size > maxBytes) break
        out.append(piece)
        used += size
        i += Character.charCount(cp)
    }
    return out.toString()
}
