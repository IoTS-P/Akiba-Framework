package org.iotsplab.akiba.llm.agent.builder

import java.util.concurrent.ConcurrentHashMap
import org.apache.logging.log4j.LogManager
import org.iotsplab.akiba.llm.agent.core.AgentHarness
import org.iotsplab.akiba.llm.agent.core.AgentStrategy
import org.iotsplab.akiba.llm.agent.core.DefaultAgentHarness
import org.iotsplab.akiba.llm.agent.template.HarnessSpec
import org.iotsplab.akiba.llm.agent.template.StrategySpec
import org.iotsplab.akiba.llm.agent.template.StrategySpecId
import org.iotsplab.akiba.llm.agent.strategy.ReActStrategy

// ============================================================
//  AgentBuilderComponents — single source of truth for the
//  "building blocks" used to construct child agents
// ============================================================
//
// Collects every component a parent can use to build a child: strategies,
// harnesses, tools and default budgets. Static catalogue data lives here as
// `val` constants, custom harnesses are registered at runtime, specs are
// resolved into live instances so template factories need not know how each is
// constructed, and the object is process-global — tests should call [clear].
// ============================================================

/**
 * Process-global registry of agent construction components.  This is
 * the single source of truth for the `agent_builder_alternatives`
 * tool and for any consumer that needs to enumerate / instantiate
 * strategies, harnesses, tools, or budgets.
 */
object AgentBuilderComponents {

    private val logger = LogManager.getLogger(AgentBuilderComponents::class.java)

    // ============================================================
    //  Strategy descriptors
    // ============================================================

    /**
     * Descriptor for a single strategy parameter.  Mirrors a subset of
     * JSON Schema used to render a self-describing catalogue entry.
     */
    data class ParamSchema(
        val type: String,
        val default: Any?,
        val min: Number? = null,
        val max: Number? = null,
        val description: String? = null
    )

    /**
     * Self-describing entry for one strategy.  The descriptor is the
     * stable, LLM-facing shape; the [resolve] method is the
     * runtime-facing shape.
     */
    data class StrategyDescriptor(
        val id: StrategySpecId,
        val name: String,
        val description: String,
        val paramsSchema: Map<String, ParamSchema> = emptyMap()
    )

    /** Built-in strategy catalogue.  Read-only. */
    val strategies: List<StrategyDescriptor> = listOf(
        StrategyDescriptor(
            id = StrategySpecId.REACT,
            name = "ReActStrategy",
            description = "Tool-calling loop: gather evidence, then answer. Best for exploratory work.",
            paramsSchema = mapOf(
                "maxIterations" to ParamSchema(
                    type = "integer", default = 10, min = 1, max = 1000,
                    description = "Hard cap on model/tool rounds per run."
                )
            )
        )
    )

    /** Look up a built-in strategy descriptor by id. */
    fun strategy(id: StrategySpecId): StrategyDescriptor? =
        strategies.firstOrNull { it.id == id }

    /**
     * Resolve a [StrategySpec] to a concrete [AgentStrategy].  Unknown
     * strategy ids throw — the parent agent must reference a known id.
     */
    fun resolve(spec: StrategySpec): AgentStrategy = when (spec.id) {
        StrategySpecId.REACT -> ReActStrategy()
    }

    // ============================================================
    //  Harness descriptors + custom harness registry
    // ============================================================

    /**
     * Self-describing entry for one harness.  The id is what templates
     * reference in their [HarnessSpec.id]; the runtime instance is
     * resolved via [resolve] / [resolveHarness].
     */
    data class HarnessDescriptor(
        val id: String,
        val name: String,
        val description: String,
        val custom: Boolean = false
    )

    private val customHarnesses = ConcurrentHashMap<String, AgentHarness>()

    /** Static built-in: the no-op default harness. */
    val defaultHarness: HarnessDescriptor = HarnessDescriptor(
        id = "default",
        name = "DefaultAgentHarness",
        description = "No-op harness. Use when no domain-specific workflow is required.",
        custom = false
    )

    /**
     * Register a custom harness by id.  The id is what templates
     * declare in [HarnessSpec.id].  Re-registering with the same id
     * replaces the previous instance.
     */
    fun registerHarness(id: String, harness: AgentHarness) {
        require(id.isNotBlank()) { "Harness id must not be blank" }
        require(id != defaultHarness.id) {
            "Harness id '$id' is reserved for the default harness"
        }
        customHarnesses[id] = harness
        logger.info("Registered custom harness id='{}' name='{}'", id, harness.name)
    }

    /** Remove a previously-registered custom harness.  No-op if unknown. */
    fun unregisterHarness(id: String): AgentHarness? {
        val removed = customHarnesses.remove(id)
        if (removed != null) {
            logger.info("Unregistered custom harness id='{}'", id)
        }
        return removed
    }

    /** Whether a harness with the given id is currently registered (incl. the default). */
    fun hasHarness(id: String): Boolean =
        id == defaultHarness.id || customHarnesses.containsKey(id)

    /**
     * Snapshot of every harness currently visible (default + custom).
     * Returned list is immutable.
     */
    fun harnesses(): List<HarnessDescriptor> {
        val custom = customHarnesses.entries
            .map { (id, h) -> HarnessDescriptor(id, h.name, defaultHarnessDescription(h), custom = true) }
        return listOf(defaultHarness) + custom
    }

    /**
     * Resolve a [HarnessSpec] to a concrete [AgentHarness].  Returns the
     * default no-op harness when [spec] is null or references an
     * unknown id (with a warning).
     */
    fun resolveHarness(spec: HarnessSpec?): AgentHarness {
        if (spec == null) return DefaultAgentHarness
        val custom = customHarnesses[spec.id]
        if (custom != null) return custom
        if (spec.id == defaultHarness.id) return DefaultAgentHarness
        logger.warn(
            "Harness id='{}' is not registered; falling back to DefaultAgentHarness",
            spec.id
        )
        return DefaultAgentHarness
    }

    private fun defaultHarnessDescription(h: AgentHarness): String {
        val cls = h::class
        // Try to find a kdoc-ish first sentence via the class name.  We
        // don't have a clean way to extract kdoc at runtime, so the
        // descriptor just says "custom harness" with the class name.
        return "Custom harness: ${cls.simpleName ?: "anonymous"}"
    }

    // ============================================================
    //  Tool descriptors
    // ============================================================

    /**
     * Internal classification of every known tool: risk level,
     * capability tags, and whether a child agent is allowed to use it.
     */
    data class ToolDescriptor(
        val name: String,
        val risk: String,
        val capabilities: Set<String>,
        val childEligible: Boolean,
        val description: String
    )

    /**
     * Classify every known built-in tool by risk and capability tags.
     *
     * Keep this table aligned with `BuiltInTools.all` and the per-tool
     * implementation files.  New tools should add their entry here.
     */
    val toolDescriptors: Map<String, ToolDescriptor> = listOf(
        ToolDescriptor(
            name = "run_module",
            risk = "high",
            capabilities = setOf("EXEC_MODULE", "WRITE_DB", "WRITE_FS"),
            childEligible = false,
            description = "Run another Akiba module on the same binary. Side-effecting."
        ),
        ToolDescriptor(
            name = "run_plan",
            risk = "high",
            capabilities = setOf("EXEC_PLAN", "WRITE_FS", "WRITE_DB"),
            childEligible = false,
            description = "Run a Plan DSL batch script (create projects, import binaries, run modules) in its own JVM."
        ),
        ToolDescriptor(
            name = "background_tasks",
            risk = "low",
            capabilities = setOf("READ_TASK", "READ_SESSION"),
            childEligible = true,
            description = "Check background tool tasks started in this conversation: status, elapsed time, output."
        ),
        ToolDescriptor(
            name = "send_agent_message",
            risk = "medium",
            capabilities = setOf("SEND_MESSAGE"),
            childEligible = false,
            description = "Reply to a mailbox message (auto-acks the original)."
        ),
        ToolDescriptor(
            name = "read_agent_messages",
            risk = "low",
            capabilities = setOf("READ_SESSION"),
            childEligible = false,
            description = "Read one mailbox message in full."
        ),
        ToolDescriptor(
            name = "ack_agent_message",
            risk = "low",
            capabilities = setOf("UPDATE_SESSION"),
            childEligible = false,
            description = "Mark a mailbox message as handled without replying."
        ),
        ToolDescriptor(
            name = "close_conversation",
            risk = "medium",
            capabilities = setOf("UPDATE_SESSION"),
            childEligible = false,
            description = "Close a mailbox conversation thread."
        ),
        ToolDescriptor(
            name = "spawn_sub_agent",
            risk = "high",
            capabilities = setOf("SPAWN_AGENT", "RECURSIVE"),
            childEligible = false,
            description = "Spawn a child LLM agent (template path or freeform path). " +
                "Returns a handle immediately; use await_multiple_children to wait. Reserved for parent use."
        ),
        ToolDescriptor(
            name = "query_module_data",
            risk = "low",
            capabilities = setOf("READ_DB"),
            childEligible = true,
            description = "Read analysis results from the database for the current binary."
        ),
        ToolDescriptor(
            name = "query_session_history",
            risk = "medium",
            capabilities = setOf("READ_SESSION"),
            childEligible = false,
            description = "Read a session's transcript. Parent-only."
        ),
        ToolDescriptor(
            name = "query_memories",
            risk = "low",
            capabilities = setOf("READ_MEMORY"),
            childEligible = true,
            description = "Search the long-term memory store."
        ),
        ToolDescriptor(
            name = "read_history_tool_call",
            risk = "low",
            capabilities = setOf("READ_TOOL_RESULT"),
            childEligible = true,
            description = "Read a stored historical tool-call result by uuid."
        ),
        ToolDescriptor(
            name = "list_modules",
            risk = "low",
            capabilities = setOf("READ_REGISTRY"),
            childEligible = true,
            description = "List available Akiba modules."
        ),
        ToolDescriptor(
            name = "script_library",
            risk = "medium",
            capabilities = setOf("EXEC_SCRIPT", "READ_SCRIPT_LIB"),
            childEligible = false,
            description = "Search and run pre-built scripts from the library."
        ),
        ToolDescriptor(
            name = "search_skill",
            risk = "low",
            capabilities = setOf("READ_SKILL_METADATA"),
            childEligible = true,
            description = "List or search installed skills without reading their content."
        ),
        ToolDescriptor(
            name = "read_skill",
            risk = "low",
            capabilities = setOf("READ_SKILL"),
            childEligible = true,
            description = "Read a file from an installed skill package."
        ),
        ToolDescriptor(
            name = "compile_module",
            risk = "high",
            capabilities = setOf("WRITE_FS"),
            childEligible = false,
            description = "Compile a Kotlin AkibaModule into a workspace jar (does not install it into the library)."
        ),
        ToolDescriptor(
            name = "export_module_sources",
            risk = "low",
            capabilities = setOf("READ_FS", "WRITE_FS"),
            childEligible = true,
            description = "Export embedded source code of installed Akiba modules into the workspace."
        ),
        ToolDescriptor(
            name = "run_script",
            risk = "high",
            capabilities = setOf("EXEC_SCRIPT"),
            childEligible = false,
            description = "Compile and run a Kotlin script. Code execution."
        ),
        ToolDescriptor(
            name = "query_ghidra_api",
            risk = "low",
            capabilities = setOf("READ_API_DOCS"),
            childEligible = true,
            description = "Search and read Ghidra API documentation."
        ),
        ToolDescriptor(
            name = "web_search",
            risk = "low",
            capabilities = setOf("NETWORK"),
            childEligible = true,
            description = "Search the public web and return cleaned, size-limited results."
        ),
        ToolDescriptor(
            name = "run_shell",
            risk = "high",
            capabilities = setOf("SHELL_EXEC"),
            childEligible = false,
            description = "Execute a shell command in the module workspace."
        ),
        ToolDescriptor(
            name = "agent_builder_alternatives",
            risk = "low",
            capabilities = setOf("READ_CATALOG"),
            childEligible = true,
            description = "List agent construction components and templates."
        ),
        ToolDescriptor(
            name = "identify_architecture",
            risk = "low",
            capabilities = setOf("READ_FS", "RUN_MODULE"),
            childEligible = true,
            description = "Detect architecture, format and toolchain of the current binary."
        ),
        ToolDescriptor(
            name = "list_sub_agents",
            risk = "low",
            capabilities = setOf("READ_SESSION"),
            childEligible = false,
            description = "List the child agents this session has spawned, with their state."
        ),
        ToolDescriptor(
            name = "await_multiple_children",
            risk = "medium",
            capabilities = setOf("READ_SESSION"),
            childEligible = false,
            description = "Wait for several child agents and collect their results."
        ),
        ToolDescriptor(
            name = "get_agent_status",
            risk = "low",
            capabilities = setOf("READ_SESSION"),
            childEligible = true,
            description = "Report one session's runtime state and stop reason."
        ),
        ToolDescriptor(
            name = "search_history_tool_calls",
            risk = "low",
            capabilities = setOf("READ_SESSION"),
            childEligible = true,
            description = "Search past tool calls by name or text across sessions."
        ),
        ToolDescriptor(
            name = "register_skill",
            risk = "medium",
            capabilities = setOf("WRITE_FS"),
            childEligible = false,
            description = "Save a reusable skill (a folder or a Markdown body) after the user approves."
        ),
        ToolDescriptor(
            name = "register_script",
            risk = "medium",
            capabilities = setOf("WRITE_DB"),
            childEligible = false,
            description = "Save a Kotlin script to the shared library after the user approves."
        ),
        ToolDescriptor(
            name = "ask_user_choice",
            risk = "low",
            capabilities = setOf("ASK_HUMAN"),
            childEligible = false,
            description = "Ask the reader to pick an answer or type one."
        ),
        ToolDescriptor(
            name = "manage_program",
            risk = "high",
            capabilities = setOf("WRITE_FS", "WRITE_DB", "DELETE"),
            childEligible = false,
            description = "List, copy, move, rename, delete, re-import programs, or pick the one in use."
        ),
        ToolDescriptor(
            name = "read_workspace_file",
            risk = "low",
            capabilities = setOf("READ_FS"),
            childEligible = true,
            description = "Read a file under the conversation workspace."
        ),
        ToolDescriptor(
            name = "write_workspace_file",
            risk = "medium",
            capabilities = setOf("WRITE_FS"),
            childEligible = true,
            description = "Create or overwrite a file under the conversation workspace."
        ),
        ToolDescriptor(
            name = "list_workspace_dir",
            risk = "low",
            capabilities = setOf("READ_FS"),
            childEligible = true,
            description = "List a directory of the conversation workspace."
        ),
        ToolDescriptor(
            name = "create_workspace_dir",
            risk = "low",
            capabilities = setOf("WRITE_FS"),
            childEligible = true,
            description = "Create a directory under the conversation workspace."
        ),
        ToolDescriptor(
            name = "move_workspace_file",
            risk = "low",
            capabilities = setOf("WRITE_FS"),
            childEligible = true,
            description = "Move or rename a workspace file."
        ),
        ToolDescriptor(
            name = "delete_workspace_file",
            risk = "medium",
            capabilities = setOf("DELETE"),
            childEligible = false,
            description = "Delete a workspace file or an empty directory."
        ),
        ToolDescriptor(
            name = "grep_workspace",
            risk = "low",
            capabilities = setOf("READ_FS"),
            childEligible = true,
            description = "Search the workspace for a pattern."
        ),
        ToolDescriptor(
            name = "link_framework_sources",
            risk = "low",
            capabilities = setOf("READ_FS"),
            childEligible = true,
            description = "Create a read-only workspace symlink to the framework Kotlin sources."
        )
    ).associateBy { it.name }

    /**
     * Filter / project the static tool descriptors down to the
     * intersection of [parentTools] (the parent agent's actual
     * registry) and the catalogue, with optional text filtering.
     *
     * Tools present in the parent registry but not in the catalogue
     * are surfaced with `risk = "unknown"` and `childEligible = false`
     * so the parent agent can see the gap.
     */
    fun describeTools(
        parentTools: Set<String>,
        intent: String? = null
    ): List<Map<String, Any?>> {
        val resolved = parentTools.map { name ->
            val d = toolDescriptors[name]
            if (d == null) {
                mapOf(
                    "name" to name,
                    "risk" to "unknown",
                    "capabilities" to emptyList<String>(),
                    "childEligible" to false,
                    "description" to "(no catalogue entry — treat as high risk)"
                )
            } else {
                mapOf(
                    "name" to d.name,
                    "risk" to d.risk,
                    "capabilities" to d.capabilities.toList().sorted(),
                    "childEligible" to d.childEligible,
                    "description" to d.description
                )
            }
        }
        val filtered = if (intent.isNullOrBlank()) resolved
        else resolved.filter { entry ->
            val name = entry["name"] as String
            val desc = entry["description"] as String
            name.contains(intent, ignoreCase = true) ||
                desc.contains(intent, ignoreCase = true)
        }
        return filtered.sortedBy { it["name"] as String }
    }

    // ============================================================
    //  Budget defaults
    // ============================================================

    /**
     * Static budget ceiling applied to child agents when no override
     * is supplied.  Templates may lower these per template, but cannot
     * raise them.
     */
    val defaultBudgets: Map<String, Any?> = mapOf(
        "maxDepth" to 2,
        "maxChildrenPerCall" to 4,
        "maxChildrenPerRoot" to 8,
        "maxIterationsPerChild" to 16,
        "maxWallClockMsPerChild" to 600_000L,
        "maxTotalToolCallsPerTree" to 200,
        "interactionFlagsSupported" to emptyList<String>()
    )

    // ============================================================
    //  Test / shutdown helpers
    // ============================================================

    /**
     * Drop every dynamic registration.  Intended for tests and
     * shutdown paths.  The static catalogue (strategies, default
     * harness, tool descriptors, budget defaults) is unaffected.
     */
    fun clear() {
        customHarnesses.clear()
        logger.warn("AgentBuilderComponents: cleared custom harness registry")
    }
}
