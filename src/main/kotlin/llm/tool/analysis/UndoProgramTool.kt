package org.iotsplab.akiba.llm.tool.analysis

import org.iotsplab.akiba.llm.agent.module.AgentModule
import org.iotsplab.akiba.llm.tool.core.Tool
import org.iotsplab.akiba.llm.tool.core.ToolParameter
import org.iotsplab.akiba.managers.WorkspaceManager
import org.iotsplab.akiba.utils.AkibaJson

/**
 * Take back (or replay) changes made to the program this conversation works on.
 *
 * Ghidra records every committed transaction in the program's undo manager — the desktop's
 * Ctrl+Z walks the same list. A script run is one transaction, so undoing once removes what
 * that script did and nothing else.
 *
 * The history is per open program and in memory: it lasts as long as the program stays
 * open, which in Akiba means the current turn.
 */
fun UndoProgramTool(parent: AgentModule): Tool = Tool(
    name = "undo_program_changes",
    description = buildString {
        appendLine("Undo or redo changes to the program this conversation works on.")
        appendLine("One step is one transaction: a script run, or a tool that edited the program.")
        appendLine("Use it after a change that went wrong — re-running a full analysis is far slower.")
        appendLine("The history lives only while the program is open, i.e. within the current turn.")
    },
    parameters = listOf(
        ToolParameter("action", "string", "'undo' (default) or 'redo'.", required = false),
        ToolParameter("steps", "number", "How many transactions to take back. Default 1, max 50.", required = false),
    ),
) { args ->
    val program = parent.program
        ?: return@Tool "Error: no program is open in this turn, so there is nothing to undo."

    val action = (args["action"] as? String)?.trim()?.lowercase().orEmpty().ifEmpty { "undo" }
    if (action != "undo" && action != "redo") {
        return@Tool "Error: 'action' must be 'undo' or 'redo', not '$action'."
    }
    val steps = ((args["steps"] as? Number)?.toInt() ?: 1).coerceIn(1, 50)
    val undo = action == "undo"

    // Undo replays against a settled program; with a transaction open Ghidra refuses and
    // the reason would be lost behind a lock error.
    if (program.getCurrentTransactionInfo() != null) {
        return@Tool "Error: a transaction is still open on the program, so nothing can be undone yet."
    }

    var done = 0
    var failure: String? = null
    for (step in 1..steps) {
        val can = if (undo) program.canUndo() else program.canRedo()
        if (!can) {
            failure = if (step == 1) {
                if (undo) "There is nothing to undo." else "There is nothing to redo."
            } else {
                null
            }
            break
        }
        try {
            if (undo) program.undo() else program.redo()
            done++
        } catch (e: Exception) {
            failure = "${e.javaClass.simpleName}: ${e.message}"
            break
        }
    }

    val saved = if (done > 0) WorkspaceManager.saveProgram(program) else null
    AkibaJson.mapper.writeValueAsString(
        mapOf(
            "action" to action,
            "steps" to done,
            "saved" to saved,
            "canUndo" to program.canUndo(),
            "canRedo" to program.canRedo(),
            "error" to failure,
        )
    )
}
