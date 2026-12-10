package org.iotsplab.akiba.llm.tool.analysis

import com.fasterxml.jackson.databind.JsonNode
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import kotlin.io.path.extension
import kotlin.io.path.name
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
 * Writes that outlive a turn: skills and scripts.
 *
 * A draft in the workspace costs nothing, but promoting one changes the toolbox every later
 * conversation sees, so the reader approves it — once per call, even for a whole batch.
 */
internal const val MAX_BATCH = 20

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

private fun text(node: Map<String, Any?>, key: String): String =
    (node[key] as? String)?.trim().orEmpty()

private fun splitTags(raw: String): List<String> =
    raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }

/**
 * Reads the arguments as drafts: either the single-item fields, or `batch` holding a JSON
 * array of them. Mixing the two is an error rather than a guess.
 */
internal fun draftsOf(
    args: Map<String, Any?>,
    single: Map<String, Any?>,
    batch: String,
): Pair<List<Map<String, Any?>>?, String?> {
    // Some clients hand an array straight through instead of the JSON string the schema asks for.
    val rawBatch = when (val given = args[batch]) {
        is String -> given.trim()
        null -> ""
        else -> runCatching { AkibaJson.mapper.writeValueAsString(given) }.getOrDefault("")
    }
    val fillSingle = single.keys.any { (args[it] as? String)?.isNotBlank() == true }
    if (rawBatch.isEmpty() && !fillSingle) {
        return null to "Give the item's fields, or `$batch` with a JSON array of them."
    }
    if (rawBatch.isNotEmpty() && fillSingle) {
        return null to "Pass either the single item's fields or `$batch`, not both."
    }
    if (rawBatch.isEmpty()) return listOf(single.keys.associateWith { args[it] }) to null

    val parsed = try {
        AkibaJson.mapper.readTree(rawBatch)
    } catch (e: Exception) {
        return null to "`$batch` is not valid JSON: ${e.message}"
    }
    if (!parsed.isArray) return null to "`$batch` must be a JSON array."
    if (parsed.size() == 0) return null to "`$batch` is empty."
    if (parsed.size() > MAX_BATCH) return null to "`$batch` holds ${parsed.size()} items; the limit is $MAX_BATCH."

    val items = parsed.map { node: JsonNode ->
        single.keys.associateWith { key -> node.path(key).takeIf { it.isTextual }?.asText() }
    }
    return items to null
}

/**
 * One skill to install: either the folder the agent built (copied whole) or a body written
 * into a fresh folder. A folder is the standard — whatever else it holds belongs to the skill.
 */
internal class SkillDraft(
    val id: String,
    val name: String,
    val description: String,
    val instructions: String,
    val tags: List<String>,
    val sourceDir: Path? = null,
)

/** Resolves `dir` inside the workspace; a path that leaves it is refused. */
private fun resolveInWorkspace(workspace: Path, raw: String): Pair<Path?, String?> {
    val resolved = try {
        workspace.resolve(raw).normalize()
    } catch (e: Exception) {
        return null to "'dir' is not a usable path: ${e.message}"
    }
    if (!resolved.startsWith(workspace.normalize())) {
        return null to "'dir' must be inside the workspace, but '$raw' points outside it."
    }
    if (!Files.isDirectory(resolved)) return null to "'dir' is not a folder: $raw"
    return resolved to null
}

/** Turns one item into a draft, or says what is missing in it. */
internal fun skillDraftOf(
    item: Map<String, Any?>,
    index: Int,
    workspace: Path,
): Pair<SkillDraft?, String?> {
    val rawDir = text(item, "dir")
    val dir: Path?
    if (rawDir.isEmpty()) {
        dir = null
    } else {
        val (resolved, error) = resolveInWorkspace(workspace, rawDir)
        if (resolved == null) return null to "item ${index + 1}: $error"
        dir = resolved
    }

    // A folder brings its own manifest; the arguments only fill what it does not say.
    val fromManifest = dir?.let { readManifest(it) }
    val id = safeId(text(item, "id").ifEmpty { fromManifest?.id.orEmpty() }.ifEmpty { dir?.name.orEmpty() })
        ?: return null to "item ${index + 1}: 'id' must be a short lowercase name (letters, digits, '.', '_', '-')."
    val name = text(item, "name").ifEmpty { fromManifest?.name.orEmpty() }.ifEmpty { id }
    val description = text(item, "description").ifEmpty { fromManifest?.description.orEmpty() }
        .ifEmpty { return null to "item ${index + 1}: 'description' is required — later conversations read it first." }
    val instructions = (item["instructions"] as? String).orEmpty()

    if (dir == null && instructions.isBlank()) {
        return null to "item ${index + 1}: give 'dir' (a folder to install whole) or 'instructions'."
    }
    if (dir != null && Files.list(dir).use { it.noneMatch { p -> Files.isRegularFile(p) } }) {
        return null to "item ${index + 1}: the folder '$rawDir' holds no files."
    }
    return SkillDraft(id, name, description, instructions, splitTags(text(item, "tags")), dir) to null
}

/** What a folder says about itself, when it says anything. */
private fun readManifest(dir: Path): SkillDraft? {
    val manifest = dir.resolve("skill.json")
    if (!Files.isRegularFile(manifest)) return null
    return try {
        val node = AkibaJson.mapper.readTree(manifest.toFile())
        SkillDraft(
            id = node.path("id").asText(""),
            name = node.path("name").asText(""),
            description = node.path("description").asText(""),
            instructions = "",
            tags = emptyList(),
        )
    } catch (e: Exception) {
        null
    }
}

/** Writes one skill folder from the given body: the manifest SkillManager reads, and the body. */
internal fun writeSkill(root: Path, draft: SkillDraft): Path {
    val dir = root.resolve(draft.id)
    Files.createDirectories(dir)
    val manifest = mapOf(
        "id" to draft.id,
        "name" to draft.name,
        "version" to "1.0.0",
        "description" to draft.description,
        "entry" to "instructions.md",
        "tags" to draft.tags,
        "triggers" to draft.tags,
    )
    writeManifest(dir, manifest)
    val options = arrayOf(StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)
    Files.write(dir.resolve("instructions.md"), draft.instructions.toByteArray(), *options)
    return dir
}

private fun writeManifest(dir: Path, manifest: Map<String, Any>) {
    val pretty = AkibaJson.mapper.writerWithDefaultPrettyPrinter().writeValueAsString(manifest)
    Files.write(
        dir.resolve("skill.json"),
        pretty.toByteArray(),
        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE,
    )
}

/** Files a folder brought along, for the summary the reader sees before approving. */
internal fun fileCount(dir: Path): Int =
    Files.walk(dir).use { stream -> stream.filter { Files.isRegularFile(it) }.count().toInt() }

/**
 * Copies the agent's folder into the library whole, adding a manifest only when it has none.
 *
 * Everything inside is part of the skill: scripts, fixtures, notes. The library's own rules on
 * extensions and size still apply, and a refusal leaves the folder as it was.
 */
internal fun installFolder(owner: String, draft: SkillDraft): SkillInfoResult {
    val source = draft.sourceDir ?: error("no folder to install")
    val stage = Files.createTempDirectory("akiba_skill_stage_")
    try {
        copyTree(source, stage)
        if (!Files.isRegularFile(stage.resolve("skill.json")) && !Files.isRegularFile(stage.resolve("SKILL.md"))) {
            val entry = when {
                Files.isRegularFile(stage.resolve("instructions.md")) -> "instructions.md"
                else -> Files.list(stage).use { s ->
                    s.filter { it.extension.lowercase() == "md" }.map { it.name }.sorted().findFirst().orElse(null)
                } ?: "instructions.md"
            }
            writeManifest(stage, manifestFor(draft, entry))
            if (!Files.isRegularFile(stage.resolve(entry))) {
                throw IllegalArgumentException("the folder has no Markdown to use as the skill body ('$entry')")
            }
        }
        val info = SkillManager.installSkillDirectory(owner, stage)
        return SkillInfoResult(info.id, info.path ?: source.toString(), info.files.size)
    } finally {
        deleteRecursively(stage)
    }
}

internal class SkillInfoResult(val id: String, val path: String, val files: Int)

private fun manifestFor(draft: SkillDraft, entry: String): Map<String, Any> = mapOf(
    "id" to draft.id,
    "name" to draft.name,
    "version" to "1.0.0",
    "description" to draft.description,
    "entry" to entry,
    "tags" to draft.tags,
    "triggers" to draft.tags,
)

private fun copyTree(from: Path, to: Path) {
    Files.walk(from).use { stream ->
        stream.forEach { path ->
            val target = to.resolve(from.relativize(path).toString())
            if (Files.isDirectory(path)) {
                Files.createDirectories(target)
            } else {
                Files.copy(path, target, StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }
}

private fun deleteRecursively(dir: Path) {
    Files.walk(dir).use { stream ->
        stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
    }
}

/**
 * Saves skills for this user: a folder each, holding whatever the skill needs.
 *
 * The body is the whole value — write it for someone who has never seen this binary.
 */
fun RegisterSkillTool(username: String?, parent: AgentModule): Tool = Tool(
    name = "register_skill",
    description = buildString {
        appendLine("Save reusable skills to this user's skill library, so later conversations can find and follow them.")
        appendLine("Pass `dir` with the workspace folder holding the skill: everything in it is copied, so scripts and fixtures come along.")
        appendLine("The folder may carry its own skill.json; without one, id/name/description fill it in and the first Markdown file is the body.")
        appendLine("For a skill that is only prose, give id, name, description, instructions instead. Several at once: `batch`, a JSON array of either form.")
        appendLine("The user approves the whole call once; if they decline, nothing is saved and this says so.")
    },
    parameters = listOf(
        ToolParameter("dir", "string", "Workspace folder to install whole, e.g. 'skills/stm32-vectors'.", required = false),
        ToolParameter("id", "string", "Folder name in the library, lowercase; defaults to the folder name.", required = false),
        ToolParameter("name", "string", "Human-readable name.", required = false),
        ToolParameter("description", "string", "One line saying when to use this skill.", required = false),
        ToolParameter("instructions", "string", "The skill body in Markdown, when there is no folder.", required = false),
        ToolParameter("tags", "string", "Comma-separated tags, optional.", required = false),
        ToolParameter(
            "batch", "string",
            "JSON array of {dir, id, name, description, instructions, tags} for several skills at once.",
            required = false,
        ),
    ),
) { args ->
    val keys = listOf("dir", "id", "name", "description", "instructions", "tags")
    val (items, parseError) = draftsOf(args, keys.associateWith { it }, "batch")
    if (items == null) return@Tool "Error: $parseError"

    val workspace = parent.workspaceScopeRoot
    val drafts = mutableListOf<SkillDraft>()
    for ((index, item) in items.withIndex()) {
        val (draft, error) = skillDraftOf(item, index, workspace)
        if (draft == null) return@Tool "Error: $error Nothing was written."
        drafts += draft
    }

    val owner = username?.takeIf { it.isNotBlank() } ?: "akiba"
    val root = SkillManager.skillsRootForUser(owner)
    val replacing = drafts.count { Files.isDirectory(root.resolve(it.id)) }
    val summary = buildString {
        append(if (drafts.size == 1) "Add the skill " else "Add ${drafts.size} skills ")
        append(drafts.joinToString(", ") { draft ->
            val files = draft.sourceDir?.let { " (${fileCount(it)} files)" } ?: ""
            "'${draft.id}'$files"
        })
        append(" to the skill library for $owner")
        if (replacing > 0) append("; ${replacing} will be replaced")
    }

    val approved = runBlocking {
        confirmWrite(
            parent = parent,
            toolName = "register_skill",
            action = "write_skill",
            target = root.toString(),
            summary = summary,
        )
    }
    if (!approved) {
        return@Tool AkibaJson.mapper.writeValueAsString(
            mapOf("success" to false, "declined" to true, "error" to "The user declined to save these skills.")
        )
    }

    val written = mutableListOf<Map<String, Any?>>()
    val failed = mutableListOf<Map<String, Any?>>()
    runBlocking {
        withContext(Dispatchers.IO) {
            for (draft in drafts) {
                try {
                    val existed = Files.isDirectory(root.resolve(draft.id))
                    if (draft.sourceDir != null) {
                        val installed = installFolder(owner, draft)
                        written += mapOf(
                            "id" to installed.id,
                            "path" to installed.path,
                            "files" to installed.files,
                            "replaced" to existed,
                        )
                    } else {
                        val dir = writeSkill(root, draft)
                        written += mapOf(
                            "id" to draft.id,
                            "path" to dir.toString(),
                            "files" to 2,
                            "replaced" to existed,
                        )
                    }
                } catch (e: Exception) {
                    failed += mapOf("id" to draft.id, "error" to (e.message ?: e.javaClass.simpleName))
                }
            }
        }
    }

    AkibaJson.mapper.writeValueAsString(
        mapOf(
            "success" to failed.isEmpty(),
            "count" to written.size,
            "written" to written,
            "failed" to failed,
            "note" to "Later conversations find them with search_skill and read them with read_skill.",
        )
    )
}

private class ScriptDraft(val name: String, val description: String, val source: String)

/** Accepts only sources the library could actually run. */
private fun scriptDraftOf(item: Map<String, Any?>, index: Int): Pair<ScriptDraft?, String?> {
    val name = text(item, "name").ifEmpty { return null to "item ${index + 1}: 'name' is required." }
    val description = text(item, "description")
    val source = (item["source"] as? String).orEmpty()
        .ifEmpty { return null to "item ${index + 1}: 'source' is required." }
    if (!source.contains("AkibaScript") || !source.contains("execute(")) {
        return null to "item ${index + 1}: the source must declare a class extending AkibaScript with an `execute()` override."
    }
    return ScriptDraft(name, description, source) to null
}

/**
 * Saves scripts to the shared library, where `script_library` can run them again.
 *
 * The workspace copy is the draft; this is the promotion, so it asks first.
 */
fun RegisterScriptTool(
    parent: AgentModule,
    agentDbClient: AgentDatabaseClient?,
): Tool = Tool(
    name = "register_script",
    description = buildString {
        appendLine("Save Kotlin scripts (AkibaScript subclasses) to the shared script library for reuse.")
        appendLine("Worth saving is code that solved a problem generically, not a probe with addresses baked in.")
        appendLine("One script: name, description, source. Several: pass `batch` with a JSON array of those keys.")
        appendLine("The user approves the whole call once; if they decline, nothing is saved and this says so.")
    },
    parameters = listOf(
        ToolParameter("name", "string", "Name the script will be listed under.", required = false),
        ToolParameter("description", "string", "One line saying what it does and when to use it.", required = false),
        ToolParameter("source", "string", "The complete Kotlin source of the script.", required = false),
        ToolParameter(
            "batch", "string",
            "JSON array of {name, description, source} for several scripts at once.",
            required = false,
        ),
    ),
) { args ->
    val (items, parseError) = draftsOf(args, mapOf("name" to "name", "description" to "description", "source" to "source"), "batch")
    if (items == null) return@Tool "Error: $parseError"

    val drafts = mutableListOf<ScriptDraft>()
    for ((index, item) in items.withIndex()) {
        val (draft, error) = scriptDraftOf(item, index)
        if (draft == null) return@Tool "Error: $error Nothing was written."
        drafts += draft
    }

    val client = agentDbClient
        ?: return@Tool AkibaJson.mapper.writeValueAsString(
            mapOf("success" to false, "error" to "No database client is available, so the library could not be written.")
        )

    val listing = drafts.joinToString(", ") { "'${it.name}'" }
    val summary = (if (drafts.size == 1) "Add the script " else "Add ${drafts.size} scripts ") +
        "$listing to the shared script library"
    val approved = runBlocking {
        confirmWrite(
            parent = parent,
            toolName = "register_script",
            action = "write_script",
            target = "script library",
            summary = summary,
        )
    }
    if (!approved) {
        return@Tool AkibaJson.mapper.writeValueAsString(
            mapOf("success" to false, "declined" to true, "error" to "The user declined to save these scripts.")
        )
    }

    val written = mutableListOf<Map<String, Any?>>()
    val failed = mutableListOf<Map<String, Any?>>()
    for (draft in drafts) {
        try {
            val id = client.createScript(
                name = draft.name,
                description = draft.description,
                author = "LLM Agent",
                code = draft.source,
            )
            written += mapOf("scriptId" to id, "name" to draft.name)
        } catch (e: Exception) {
            failed += mapOf("name" to draft.name, "error" to e.message)
        }
    }

    AkibaJson.mapper.writeValueAsString(
        mapOf(
            "success" to failed.isEmpty(),
            "count" to written.size,
            "written" to written,
            "failed" to failed,
            "note" to "Run one again with script_library: {action: 'run', scriptName: '<name>'}.",
        )
    )
}
