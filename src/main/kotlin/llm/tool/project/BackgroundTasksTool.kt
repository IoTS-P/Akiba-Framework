package org.iotsplab.akiba.llm.tool.project

import org.iotsplab.akiba.llm.agent.module.AgentModule
import org.iotsplab.akiba.llm.tool.core.BackgroundToolTask
import org.iotsplab.akiba.llm.tool.core.BackgroundTools
import org.iotsplab.akiba.llm.tool.core.Tool
import org.iotsplab.akiba.llm.tool.core.ToolParameter

/**
 * Lets the agent look at the background tool calls started in its conversation.
 *
 * A background call returns at once and the completion message arrives later; between those
 * two points the agent otherwise has no idea whether the task is progressing, stuck, or how
 * far along it is. This answers that: status, elapsed time and output so far.
 */
fun BackgroundTasksTool(parent: AgentModule): Tool = Tool(
    name = "background_tasks",
    description = buildString {
        appendLine("Check the background tool calls started in this conversation.")
        appendLine("- Without taskId: lists every task with its id, tool, status, elapsed time and args.")
        appendLine("- With taskId: shows that task's status, elapsed time and its output so far.")
        appendLine()
        appendLine("`run_plan` streams its console output while it runs, so this is how you watch")
        appendLine("a long plan's progress. Other tools report only when they finish.")
        appendLine("Output is kept up to 1 MiB per task (older characters beyond that are dropped);")
        appendLine("finished tasks stay readable for 10 minutes, then disappear.")
        appendLine("Do not poll in a tight loop: check when you need to know where things stand.")
    },
    parameters = listOf(
        ToolParameter(
            "taskId", "string",
            "Full task id or its first 8 characters; omit to list every task of this conversation.",
            required = false,
        ),
        ToolParameter(
            "tailChars", "integer",
            "How many trailing characters of the output to return (default 4000, max 20000).",
            required = false,
        ),
    ),
) { args ->
    val sessionId = parent.agentSessionId
    if (sessionId.isNullOrBlank()) {
        return@Tool "No session: background tasks belong to a conversation."
    }
    val all = BackgroundTools.list(sessionId)
    val wanted = (args["taskId"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
    val tail = ((args["tailChars"] as? Number)?.toInt() ?: 4000).coerceIn(200, 20_000)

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
            }
            appendLine()
            appendLine("Call background_tasks with taskId=<id> to read a task's status and output.")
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
        if (output.isEmpty()) {
            if (task.status == BackgroundToolTask.RUNNING) {
                appendLine("output: (none yet — this tool reports its output when it finishes)")
            } else {
                appendLine("output: (empty)")
            }
        } else {
            val shown = if (output.length > tail) output.takeLast(tail) else output
            val note = if (output.length > tail) "${output.length} chars, last $tail shown" else "${output.length} chars"
            appendLine("output ($note):")
            append(output)
        }
    }
}
