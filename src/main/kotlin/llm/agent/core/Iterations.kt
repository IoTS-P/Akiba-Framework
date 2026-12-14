package org.iotsplab.akiba.llm.agent.core

/** One place an iteration hands control to a hook, and what it hands over. */
data class HookPoint(val name: String, val context: String)

/**
 * A way of running a turn, together with the points it offers to hooks.
 *
 * The points belong to the iteration, not to the framework: a loop that plans before acting and
 * a loop that answers in one pass do not share a shape, and a hook written for one of them would
 * sit unused in the other. Naming them here keeps the editor, the script and the runtime reading
 * from the same list.
 */
data class IterationSpec(
    val id: String,
    val label: String,
    val summary: String,
    val hooks: List<HookPoint>,
)

/** The iterations this build can run. Only the hook points of the chosen one are live. */
object Iterations {

    val RE_ACT = IterationSpec(
        id = "react",
        label = "ReAct",
        summary = "Reason, act with a tool, observe the result, repeat until the model answers.",
        hooks = listOf(
            HookPoint("beforeRun", "sessionId — once, before the first iteration"),
            HookPoint("beforeIteration", "sessionId — before each loop pass"),
            HookPoint("beforeChat", "sessionId — before each request to the model"),
            HookPoint("afterAssistantMessage", "sessionId, assistantText"),
            HookPoint("beforeToolCalls", "sessionId, toolCalls"),
            HookPoint("beforeToolExecution", "sessionId, toolName, toolArgs"),
            HookPoint("afterToolExecution", "sessionId, toolName, toolArgs, result"),
            HookPoint("afterNoAction", "sessionId, assistantText — a reply with no tool call"),
            HookPoint("validateAnswer", "sessionId, assistantText, answer"),
            HookPoint("validatePark", "sessionId, assistantText — before parking to standby"),
        ),
    )

    val all: List<IterationSpec> = listOf(RE_ACT)

    /** A profile that names an unknown iteration still runs the default one. */
    fun byId(id: String?): IterationSpec = all.firstOrNull { it.id == id } ?: RE_ACT
}
