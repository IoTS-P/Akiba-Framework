package org.iotsplab.akiba.llm.tool.analysis

import java.nio.file.Files
import java.nio.file.StandardOpenOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.iotsplab.akiba.data.database.AgentDatabaseClient
import org.iotsplab.akiba.llm.agent.module.AgentModule
import org.iotsplab.akiba.llm.skill.SkillManager
import org.iotsplab.akiba.llm.tool.core.ConfirmationManager
import org.iotsplab.akiba.llm.tool.core.Tool
import org.iotsplab.akiba.llm.tool.core.ToolParameter
import org.iotsplab.akiba.llm.tool.core.detectWorkerServerPort
import org.iotsplab.akiba.llm.tool.core.requestConfirmationViaHttp
import org.iotsplab.akiba.utils.AkibaJson

/**
 * Writes that outlive a turn: a skill or a script the agent is proud of.
 *
 * Both start as drafts in the workspace. Promoting one makes it part of the toolbox every
 * later conversation sees, so it is the reader's call — the tool asks before it writes and
 * the answer "no" is reported as such, not as success.
 */
private suspend fun confirmWrite(
    parent: AgentModule,
    toolName: String,
    action: String,
    target: String,
    summary: String,
): Boolean {
    val sessionId = parent.agentSessionId ?: return true
    val port = detectWorkerServerPort()
    if (port == null) {
        return ConfirmationManager.requestConfirmationBlocking(
            sessionId = sessionId,
            toolName = toolName,
            command = summary,
            workingDirectory = target,
            timeout = 300,
            action = action,
            targetPath = target,
        )
    }
    return withContext(Dispatchers.IO) {
        requestConfirmationViaHttp(
            serverPort = port,
            sessionId = sessionId,
            toolName = toolName,
            command = summary,
            workingDirectory = target,
            timeout = 300,
            action = action,
            targetPath = target,
        )
    }
}

/** A path segment that cannot escape the skills directory. */
private fun safeId(raw: String): String? {
    val id = raw.trim().lowercase().replace(Regex("[^a-z0-9._-]"), "-").trim('-')
    return id.takeIf { it.isNotEmpty() && it != "." && it != ".." }
}

/**
 * Saves a skill (a folder with `skill.json` and its instructions) for this user.
 *
 * Skills are what a conversation leaves behind for the next one; the agent writes them, the
 * reader decides whether they become part of the toolbox.
 */
fun RegisterSkillTool(username: String?, parent: AgentModule): Tool = Tool(
    name = "register_skill",
    description = buildString {
        appendLine("Save a reusable skill to this user's skill library, so later conversations can find and follow it.")
        appendLine("A skill is an id, a name, a one-line description, optional tags, and the instructions themselves in Markdown.")
        appendLine("Write the instructions as if for someone who has never seen this binary: what to check, in what order, and the traps.")
        appendLine("The user is asked to approve the write; if they decline, nothing is saved and this says so.")
    },
    parameters = listOf(
        ToolParameter("id", "string", "Folder name, lowercase, e.g. 'stm32-vector-table'.", required = true),
        ToolParameter("name", "string", "Human-readable name.", required = true),
        ToolParameter("description", "string", "One line saying when to use this skill.", required = true),
        ToolParameter("instructions", "string", "The skill body in Markdown.", required = true),
        ToolParameter("tags", "string", "Comma-separated tags, optional.", required = false),
    ),
) { args ->
    val id = safeId((args["id"] as? String).orEmpty())
        ?: return@Tool "Error: 'id' must be a short lowercase name (letters, digits, '.', '_', '-')."
    val name = (args["name"] as? String)?.trim().orEmpty().ifEmpty { id }
    val description = (args["description"] as? String)?.trim().orEmpty()
        .ifEmpty { return@Tool "Error: 'description' is required — it is what later conversations read first." }
    val instructions = (args["instructions"] as? String).orEmpty()
        .ifEmpty { return@Tool "Error: 'instructions' is required." }
    val tags = (args["tags"] as? String).orEmpty()
        .split(',').map { it.trim() }.filter { it.isNotEmpty() }

    val owner = username?.takeIf { it.isNotBlank() } ?: "akiba"
    val root = SkillManager.skillsRootForUser(owner)
    val skillDir = root.resolve(id)
    val existing = Files.isDirectory(skillDir)

    val approved = runBlocking { confirmWrite(
        parent = parent,
        toolName = "register_skill",
        action = "write_skill",
        target = skillDir.toString(),
        summary = (if (existing) "Replace the skill '$id'" else "Add the skill '$id'") +
            " in the skill library for $owner",
    ) }
    if (!approved) {
        return@Tool AkibaJson.mapper.writeValueAsString(
            mapOf("success" to false, "declined" to true, "error" to "The user declined to save this skill.")
        )
    }

    try {
        runBlocking { withContext(Dispatchers.IO) {
            Files.createDirectories(skillDir)
            val manifest = mapOf(
                "id" to id,
                "name" to name,
                "version" to "1.0.0",
                "description" to description,
                "entry" to "instructions.md",
                "tags" to tags,
                "triggers" to tags,
            )
            Files.write(
                skillDir.resolve("skill.json"),
                AkibaJson.mapper.writerWithDefaultPrettyPrinter()
                    .writeValueAsString(manifest).toByteArray(),
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE,
            )
            Files.write(
                skillDir.resolve("instructions.md"),
                instructions.toByteArray(),
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE,
            )
        } }
    } catch (e: Exception) {
        return@Tool AkibaJson.mapper.writeValueAsString(
            mapOf("success" to false, "error" to "Could not write the skill: ${e.message}")
        )
    }

    AkibaJson.mapper.writeValueAsString(
        mapOf(
            "success" to true,
            "id" to id,
            "path" to skillDir.toString(),
            "replaced" to existing,
            "files" to listOf("skill.json", "instructions.md"),
            "note" to "Later conversations can find it with search_skill and read it with read_skill.",
        )
    )
}

/**
 * Saves a script to the script library, where `script_library` can find and run it again.
 *
 * The workspace copy is the draft; this is the promotion, so it asks first.
 */
fun RegisterScriptTool(
    parent: AgentModule,
    agentDbClient: AgentDatabaseClient?,
): Tool = Tool(
    name = "register_script",
    description = buildString {
        appendLine("Save a Kotlin script (an AkibaScript subclass) to the shared script library for reuse.")
        appendLine("Use it for code that solved a problem generically — not for one-off probes with addresses baked in.")
        appendLine("The source must be the full file: imports, class declaration, and `override suspend fun execute()`.")
        appendLine("The user is asked to approve the write; if they decline, nothing is saved and this says so.")
    },
    parameters = listOf(
        ToolParameter("name", "string", "Name the script will be listed under.", required = true),
        ToolParameter("description", "string", "One line saying what it does and when to use it.", required = true),
        ToolParameter("source", "string", "The complete Kotlin source of the script.", required = true),
        ToolParameter("scriptPath", "string", "Workspace path of the source file, when it already exists there.", required = false),
    ),
) { args ->
    val name = (args["name"] as? String)?.trim().orEmpty()
        .ifEmpty { return@Tool "Error: 'name' is required." }
    val description = (args["description"] as? String)?.trim().orEmpty()
    val source = (args["source"] as? String).orEmpty()
        .ifEmpty { return@Tool "Error: 'source' is required." }
    val scriptPath = (args["scriptPath"] as? String)?.trim().orEmpty()

    // The library runs what it stores, so the file has to at least hold one script class.
    if (!source.contains("AkibaScript") || !source.contains("execute(")) {
        return@Tool "Error: the source must declare a class extending AkibaScript with an `execute()` override."
    }

    val approved = runBlocking { confirmWrite(
        parent = parent,
        toolName = "register_script",
        action = "write_script",
        target = scriptPath.ifEmpty { "script library" },
        summary = "Add the script '$name' to the shared script library",
    ) }
    if (!approved) {
        return@Tool AkibaJson.mapper.writeValueAsString(
            mapOf("success" to false, "declined" to true, "error" to "The user declined to save this script.")
        )
    }

    val client = agentDbClient
        ?: return@Tool AkibaJson.mapper.writeValueAsString(
            mapOf("success" to false, "error" to "No database client is available, so the library could not be written.")
        )
    return@Tool try {
        val id = client.createScript(
            name = name,
            description = description,
            author = "LLM Agent",
            code = source,
        )
        AkibaJson.mapper.writeValueAsString(
            mapOf(
                "success" to true,
                "scriptId" to id,
                "name" to name,
                "note" to "Run it again with script_library: {action: 'run', scriptName: '$name'}.",
            )
        )
    } catch (e: Exception) {
        AkibaJson.mapper.writeValueAsString(
            mapOf("success" to false, "error" to "Could not save the script: ${e.message}")
        )
    }
}
