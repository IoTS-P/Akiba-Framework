package org.iotsplab.akiba.llm.tool.project

import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.iotsplab.akiba.llm.tool.core.ConfirmationManager
import org.iotsplab.akiba.llm.tool.core.Tool
import org.iotsplab.akiba.llm.tool.core.ToolDedupStrategy
import org.iotsplab.akiba.llm.tool.core.ToolParameter
import org.iotsplab.akiba.llm.tool.core.detectWorkerServerPort
import org.iotsplab.akiba.llm.tool.core.requestConfirmationViaHttp
import org.iotsplab.akiba.data.database.AgentDatabaseClient
import org.iotsplab.akiba.managers.ConfigManager
import org.iotsplab.akiba.managers.ProgramManager
import org.iotsplab.akiba.managers.ProgramWorkspace
import org.iotsplab.akiba.managers.ProjectIndexPublisher
import org.iotsplab.akiba.managers.ProjectPrograms
import org.iotsplab.akiba.managers.WorkspaceManager
import org.iotsplab.akiba.llm.agent.module.AgentModule
import org.iotsplab.akiba.utils.AkibaJson

private val toolLog: org.apache.logging.log4j.Logger =
    org.apache.logging.log4j.LogManager.getLogger("ManageProgramTool")

/**
 * Projects and the programs inside them: list, inspect, copy, move, rename, delete,
 * re-import, and pick the one the conversation is using.
 *
 * Every action the Projects sidebar offers is here under one name, because eight
 * separate tools would cost more context than they are worth. Copy and move stay
 * inside the project: a program carries a Ghidra domain file whose folders belong to
 * one project, so crossing projects is the user's call, not the agent's.
 *
 * Deleting, re-importing and switching program are confirmed by the user first,
 * through the same hook the shell tool uses.
 */
fun ManageProgramTool(parent: AgentModule): Tool = Tool(
    name = "manage_program",
    description = buildString {
        appendLine("Work with the programs in a Ghidra project.")
        appendLine("Actions:")
        appendLine("  list     — programs in the project with their ids; paged: limit (default 200),")
        appendLine("             offset, filter (substring of the program path)")
        appendLine("  status   — one program's identity, language, compiler spec and format")
        appendLine("  languages — the language and compiler combinations this build can import as")
        appendLine("  open     — make a program the one this conversation is using (asks the user)")
        appendLine("  copy     — duplicate a program inside the same project; newName names the copy")
        appendLine("             (a copy is a separate program, not a way to change the original)")
        appendLine("  move     — move a program to another folder of the same project")
        appendLine("  rename   — rename a program in place")
        appendLine("  delete   — delete a program and its workspace (asks the user)")
        appendLine("  reimport — rebuild a program from its binary as another language, format or")
        appendLine("             compiler; the program id and workspace are kept, annotations are not")
        appendLine("  import   — add a binary from the file library to the project")
        appendLine("Cross-project moves are not offered: the user does those in the Projects sidebar.")
        appendLine("reimport and delete close this turn's handle on the program if it is the one open,")
        appendLine("and the result says so: analyse again only after the user sends a new message.")
    },
    parameters = listOf(
        ToolParameter(
            "action", "string", "What to do; see the description.",
            enum = listOf("list", "status", "languages", "open", "copy", "move", "rename", "delete", "reimport", "import"),
        ),
        ToolParameter("project", "string", "Project name. Defaults to the conversation's project.", required = false),
        ToolParameter("limit", "integer", "list: how many programs to return (default 200, max 1000).", required = false),
        ToolParameter("offset", "integer", "list: skip this many matching programs (default 0).", required = false),
        ToolParameter("filter", "string", "list: only programs whose path contains this text (case-insensitive).", required = false),
        ToolParameter("path", "string", "Program path inside the project, e.g. 'sub/fw.elf'.", required = false),
        ToolParameter("targetFolder", "string", "Folder to move or copy into; '' is the project root.", required = false),
        ToolParameter("newName", "string", "New name for rename or move.", required = false),
        ToolParameter("binaryId", "integer", "Binary from the file library, for import.", required = false),
        ToolParameter("languageId", "string", "Language to import as, e.g. 'ARM:LE:32:v8'.", required = false),
        ToolParameter("compilerSpecId", "string", "Compiler spec of that language, e.g. 'gcc'.", required = false),
        ToolParameter(
            "baseAddress", "string",
            "Load address for a raw image, e.g. '0x08000000'. A raw dump has no header, so " +
                "Ghidra cannot place it without one and refuses to import it at all.",
            required = false,
        ),
        ToolParameter("format", "string", "Loader to force, e.g. 'Raw Binary'.", required = false),
    ),
    // The same call twice in a row never means two imports.
    dedupStrategy = ToolDedupStrategy.ARGS_ONLY,
    timeoutSeconds = { 600 },
    execute = { args -> runBlocking { runManageProgram(parent, args) } },
)

private const val TOOL_NAME = "manage_program"

/**
 * What each action reads, so a parameter it does not use is reported instead of ignored.
 *
 * Silently dropping `newName` once produced a copy named `…_1` that the agent then
 * analysed as if it were the original.
 */
private val allowedArgs: Map<String, Set<String>> = mapOf(
    "list" to setOf("project", "limit", "offset", "filter"),
    "status" to setOf("project", "path"),
    "languages" to emptySet(),
    "open" to setOf("project", "path"),
    "copy" to setOf("project", "path", "targetFolder", "newName"),
    "move" to setOf("project", "path", "targetFolder", "newName"),
    "rename" to setOf("project", "path", "newName"),
    "delete" to setOf("project", "path"),
    "reimport" to setOf("project", "path", "languageId", "compilerSpecId", "format", "baseAddress"),
    "import" to setOf("project", "binaryId", "targetFolder", "languageId", "compilerSpecId", "format", "baseAddress"),
)

private suspend fun runManageProgram(parent: AgentModule, args: Map<String, Any?>): String {
    val action = (args["action"] as? String)?.lowercase()?.trim().orEmpty()
    val accepted = allowedArgs[action]
    if (accepted != null) {
        val extra = args.keys.filter { it != "action" && it !in accepted }
        if (extra.isNotEmpty()) {
            return failure(
                "'$action' does not take ${extra.joinToString(", ") { "'$it'" }}; " +
                    "it reads ${accepted.joinToString(", ").ifEmpty { "no arguments" }}."
            )
        }
    }
    return try {
        when (action) {
            "list" -> listPrograms(parent, args)
            "status" -> statusOf(parent, args)
            "languages" -> languages()
            "open" -> openProgram(parent, args)
            "copy" -> copyProgram(parent, args)
            "move" -> moveProgram(parent, args)
            "rename" -> renameProgram(parent, args)
            "delete" -> deleteProgram(parent, args)
            "reimport" -> reimportProgram(parent, args)
            "import" -> importBinary(parent, args)
            else -> failure("Unknown action '$action'. Use one of: list, status, languages, open, copy, move, rename, delete, reimport, import.")
        }
    } catch (e: Exception) {
        failure(e.message ?: e.toString())
    }
}

private fun projectsRoot(): Path =
    Path.of(ConfigManager.projectConf.projectRoot).toAbsolutePath().normalize()

/** The conversation's project, unless the call names one. */
private suspend fun projectOf(parent: AgentModule, args: Map<String, Any?>): String? {
    (args["project"] as? String)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    val sessionId = parent.agentSessionId ?: return null
    return runCatching { parent.agentDbClient.getSession(sessionId).projectName }.getOrNull()
}

private fun listPrograms(parent: AgentModule, args: Map<String, Any?>): String = runBlocking {
    val project = projectOf(parent, args) ?: return@runBlocking failure("No project given and this conversation has none")
    val limit = ((args["limit"] as? Number)?.toInt() ?: 200).coerceIn(1, 1000)
    val offset = ((args["offset"] as? Number)?.toInt() ?: 0).coerceAtLeast(0)
    val filter = (args["filter"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
    val entries = withContext(Dispatchers.IO) {
        ProjectPrograms.tree(project, projectsRoot()).filter { !it.folder }
    }.let { all -> if (filter == null) all else all.filter { it.path?.contains(filter, ignoreCase = true) == true } }
    // A project can hold tens of thousands of programs; a full listing is megabytes and
    // overflows every output view. Page it and say how many there are in total.
    val page = entries.drop(offset).take(limit)
    val programs = page.map { entry ->
        mapOf(
            "path" to entry.path,
            "programId" to entry.programId,
        )
    }
    AkibaJson.mapper.writeValueAsString(
        mapOf(
            "success" to true,
            "project" to project,
            "total" to entries.size,
            "offset" to offset,
            "returned" to programs.size,
            "hasMore" to (offset + programs.size < entries.size),
            "programs" to programs,
        )
    )
}

private suspend fun statusOf(parent: AgentModule, args: Map<String, Any?>): String {
    val project = projectOf(parent, args) ?: return failure("No project given and this conversation has none")
    val path = programPath(args) ?: currentProgram(parent)
    ?: return failure("'path' is required: this conversation is not bound to a program")
    val description = withContext(Dispatchers.IO) {
        ProjectPrograms.describeProgram(project, projectsRoot(), path)
    }
    return AkibaJson.mapper.writeValueAsString(
        mapOf(
            "success" to true,
            "project" to project,
            "path" to description.path,
            "programId" to description.programId,
            "binaryId" to description.binaryId,
            "languageId" to description.languageId,
            "compilerSpecId" to description.compilerSpecId,
            "format" to description.executableFormat,
        )
    )
}

/** Compact list: every language with the compiler specs it accepts, and the loaders. */
private suspend fun languages(): String = withContext(Dispatchers.IO) {
    WorkspaceManager.initializeGhidra()
    val service = ghidra.program.util.DefaultLanguageService.getLanguageService()
    val all = service.getLanguageDescriptions(false).map { language ->
        mapOf(
            "id" to language.languageID.idAsString,
            "compilers" to language.compatibleCompilerSpecDescriptions.map { it.compilerSpecID.idAsString },
        )
    }
    AkibaJson.mapper.writeValueAsString(
        mapOf("success" to true, "languages" to all, "formats" to ProgramManager.formats)
    )
}

private suspend fun openProgram(parent: AgentModule, args: Map<String, Any?>): String {
    val sessionId = parent.agentSessionId ?: return failure("This conversation has no session to switch")
    val project = projectOf(parent, args) ?: return failure("No project given and this conversation has none")
    val path = programPath(args) ?: return failure("'path' is required")

    val programId = withContext(Dispatchers.IO) {
        ProjectPrograms.ensureProgramIdentity(project, projectsRoot(), path)
    } ?: return failure("'$path' could not be opened as a program in '$project', so nothing was switched")
    if (!confirm(parent, "program_switch", "switch to $project:$path", "This conversation will use '$path' from the next turn on.", path)) {
        return failure("The user declined the switch.")
    }
    AgentDatabaseClient(parent.dbClient).updateSession(sessionId, programName = path, programId = programId)
    return AkibaJson.mapper.writeValueAsString(
        mapOf("success" to true, "project" to project, "path" to path, "programId" to programId)
    )
}

private suspend fun copyProgram(parent: AgentModule, args: Map<String, Any?>): String {
    val project = projectOf(parent, args) ?: return failure("No project given and this conversation has none")
    val path = programPath(args) ?: return failure("'path' is required")
    val target = (args["targetFolder"] as? String)?.trim().orEmpty()
    val requested = (args["newName"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
    val copied = withContext(Dispatchers.IO) {
        val result = ProjectPrograms.copyEntry(project, projectsRoot(), path, target)
        // Ghidra answers a taken name with a suffix of its own (`…_1`); the caller asked
        // for a specific name, so the copy is renamed rather than left under a made-up one.
        if (requested == null) return@withContext result
        ProjectPrograms.renameEntry(project, projectsRoot(), result, requested)
        "${target.trim('/')}/$requested".trimStart('/')
    }
    // The resident worker has no direct server DB connection, so ProjectIndex writes from
    // ProjectPrograms are no-ops there. Hand the fresh tree (with the copy's identity) to the
    // server now instead of leaving the copy invisible to programs() until the turn ends.
    val identity = withContext(Dispatchers.IO) {
        runCatching { ProjectPrograms.describeProgram(project, projectsRoot(), copied) }.getOrNull()
    }
    val indexed = withContext(Dispatchers.IO) {
        runCatching {
            val entries = ProjectPrograms.tree(project, projectsRoot()).map { entry ->
                if (entry.path == copied) {
                    entry.copy(programId = identity?.programId, binaryId = identity?.binaryId)
                } else entry
            }
            ProjectIndexPublisher.publish(project, projectsRoot(), entries)
        }.getOrDefault(false)
    }
    return AkibaJson.mapper.writeValueAsString(
        buildMap {
            put("success", true)
            put("project", project)
            put("from", path)
            put("to", copied)
            identity?.programId?.let { put("programId", it) }
            identity?.binaryId?.let { put("binaryId", it) }
            put("indexed", indexed)
            if (!indexed) put("warning", "copied, but the project index was not updated immediately")
        }
    )
}

private suspend fun moveProgram(parent: AgentModule, args: Map<String, Any?>): String {
    val project = projectOf(parent, args) ?: return failure("No project given and this conversation has none")
    val path = programPath(args) ?: return failure("'path' is required")
    val target = (args["targetFolder"] as? String)?.trim().orEmpty()
    val newName = (args["newName"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
    val moved = withContext(Dispatchers.IO) {
        ProjectPrograms.moveEntry(project, projectsRoot(), path, target, newName)
    }
    return AkibaJson.mapper.writeValueAsString(
        mapOf("success" to true, "project" to project, "from" to path, "to" to moved)
    )
}

private suspend fun renameProgram(parent: AgentModule, args: Map<String, Any?>): String {
    val project = projectOf(parent, args) ?: return failure("No project given and this conversation has none")
    val path = programPath(args) ?: return failure("'path' is required")
    val newName = (args["newName"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        ?: return failure("'newName' is required")
    withContext(Dispatchers.IO) {
        ProjectPrograms.renameEntry(project, projectsRoot(), path, newName)
    }
    return AkibaJson.mapper.writeValueAsString(mapOf("success" to true, "project" to project, "name" to newName))
}

private suspend fun deleteProgram(parent: AgentModule, args: Map<String, Any?>): String {
    val project = projectOf(parent, args) ?: return failure("No project given and this conversation has none")
    val path = programPath(args) ?: return failure("'path' is required")

    if (!confirm(parent, "program_delete", "delete $project:$path", "Its workspace and analysis go with it.", path)) {
        return failure("The user declined the deletion.")
    }
    val detached = detachIfOpen(project, path)
    val removedWorkspace = withContext(Dispatchers.IO) {
        try {
            val existed = ProjectPrograms.deleteEntry(project, projectsRoot(), path)
            if (existed) ProgramWorkspace.delete(ConfigManager.mainConf.workspaceRoot, project, path)
            existed
        } finally {
            reattach(project, detached)
        }
    }
    return AkibaJson.mapper.writeValueAsString(
        mapOf(
            "success" to removedWorkspace,
            "project" to project,
            "path" to path,
            "deleted" to removedWorkspace,
            "error" to if (removedWorkspace) null else "'$path' is not in '$project'; nothing was deleted",
            "note" to detachedNote(detached, path),
        )
    )
}

private suspend fun reimportProgram(parent: AgentModule, args: Map<String, Any?>): String {
    val project = projectOf(parent, args) ?: return failure("No project given and this conversation has none")
    val path = programPath(args) ?: return failure("'path' is required")
    val languageId = (args["languageId"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
    val compilerSpecId = (args["compilerSpecId"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
    val format = (args["format"] as? String)?.trim()?.takeIf { it.isNotEmpty() }

    val before = withContext(Dispatchers.IO) { ProjectPrograms.describeProgram(project, projectsRoot(), path) }
    val binaryId = before.binaryId ?: return failure("'$path' has no binary recorded, so it cannot be rebuilt")
    val source = storedBinary(binaryId) ?: return failure("Binary #$binaryId has no stored file, so '$path' cannot be rebuilt")

    val what = "${languageId ?: before.languageId} / ${compilerSpecId ?: before.compilerSpecId ?: "default"}"
    if (!confirm(parent, "program_reimport", "re-import $path as $what", "The program is rebuilt from its binary; its annotations are lost.", path)) {
        return failure("The user declined the re-import.")
    }

    val detached = detachIfOpen(project, path)
    val outcome = withContext(Dispatchers.IO) {
        try {
            ProjectPrograms.reimportProgram(
                projectName = project,
                projectDirectory = projectsRoot(),
                path = path,
                source = source,
                languageId = languageId,
                compilerSpecId = compilerSpecId,
                format = format,
                baseAddress = (args["baseAddress"] as? String)?.trim()?.takeIf { it.isNotEmpty() },
            )
        } finally {
            reattach(project, detached)
        }
    }
    recordMetadata(parent, binaryId, outcome)
    return AkibaJson.mapper.writeValueAsString(
        mapOf(
            "success" to true,
            "project" to project,
            "path" to path,
            "programId" to outcome.programId,
            "languageId" to outcome.arch,
            "format" to outcome.executableFormat,
            "compilerSpecId" to outcome.compilerSpec,
            "note" to detachedNote(detached, path),
        )
    )
}

private suspend fun importBinary(parent: AgentModule, args: Map<String, Any?>): String {
    val project = projectOf(parent, args) ?: return failure("No project given and this conversation has none")
    val binaryId = (args["binaryId"] as? Number)?.toLong()
        ?: return failure("'binaryId' is required")
    val source = storedBinary(binaryId) ?: return failure("Binary #$binaryId has no stored file")
    val folder = (args["targetFolder"] as? String)?.trim().orEmpty()

    val outcome = withContext(Dispatchers.IO) {
        ProjectPrograms.importProgram(
            projectName = project,
            projectDirectory = projectsRoot(),
            source = source,
            folder = folder,
            binaryId = binaryId,
            languageId = (args["languageId"] as? String)?.trim()?.takeIf { it.isNotEmpty() },
            compilerSpecId = (args["compilerSpecId"] as? String)?.trim()?.takeIf { it.isNotEmpty() },
            format = (args["format"] as? String)?.trim()?.takeIf { it.isNotEmpty() },
            baseAddress = (args["baseAddress"] as? String)?.trim()?.takeIf { it.isNotEmpty() },
        )
    }
    recordMetadata(parent, binaryId, outcome)
    return AkibaJson.mapper.writeValueAsString(
        mapOf(
            "success" to true,
            "project" to project,
            "path" to "${outcome.folder.trim('/')}/${outcome.program}".trimStart('/'),
            "programId" to outcome.programId,
            "alreadyPresent" to outcome.alreadyPresent,
            "languageId" to outcome.arch,
            "format" to outcome.executableFormat,
            "compilerSpecId" to outcome.compilerSpec,
        )
    )
}

/** The binary's stored copy, preferring this process's instance and falling back to a search. */
private fun storedBinary(binaryId: Long): Path? {
    val candidates = listOf(
        WorkspaceManager.binaryPath.resolve("$binaryId.bin"),
        WorkspaceManager.processedBinaryPath.resolve("$binaryId.bin"),
    )
    candidates.firstOrNull { Files.isRegularFile(it) }?.let { return it }

    val root = Path.of(System.getProperty("user.home"), ".akiba", "binaries")
    if (!Files.isDirectory(root)) return null
    return Files.list(root).use { instances ->
        instances.map { it.resolve("original").resolve("$binaryId.bin") }
            .filter { Files.isRegularFile(it) }
            .findFirst()
            .orElse(null)
    }
}

/**
 * Write what the loader decided into the binary's row.
 *
 * The row is what the next import reads, so it has to say what actually happened; a
 * failed write is reported in the result rather than failing the rebuild.
 */
private suspend fun recordMetadata(parent: AgentModule, binaryId: Long, outcome: ProjectPrograms.ImportOutcome) {
    val values = buildMap {
        outcome.arch?.takeIf { it.isNotBlank() }?.let { put("arch", it) }
        outcome.executableFormat?.takeIf { it.isNotBlank() }?.let { put("format", it) }
        outcome.compilerSpec?.takeIf { it.isNotBlank() }?.let { put("compiler_spec", it) }
    }
    if (values.isEmpty()) return
    runCatching {
        withContext(Dispatchers.IO) {
            parent.dbClient.tableLock("binaries")
            try {
                parent.dbClient.updateData("binaries", binaryId, values)
            } finally {
                parent.dbClient.tableUnlock("binaries")
            }
        }
    }.onFailure {
        // The rebuild succeeded but the row still says what it said before, which the
        // next import would then follow; silently dropping this would be a trap.
        toolLog.warn("could not record {} on binary #{}: {}", values, binaryId, it.message)
    }
}

/**
 * Ask the user, through the same queue the shell tool uses.
 *
 * Tools run in the worker process and the confirmation queue lives in the server, so
 * the request travels over the internal HTTP endpoint unless this is running in-process.
 */
private suspend fun confirm(
    parent: AgentModule,
    action: String,
    command: String,
    detail: String,
    targetPath: String,
): Boolean {
    val sessionId = parent.agentSessionId ?: return true
    val port = detectWorkerServerPort()
    if (port == null) {
        return ConfirmationManager.requestConfirmationBlocking(
            sessionId = sessionId,
            toolName = TOOL_NAME,
            command = command,
            workingDirectory = detail,
            timeout = 300,
            action = action,
            targetPath = targetPath,
        )
    }
    return withContext(Dispatchers.IO) {
        requestConfirmationViaHttp(
            serverPort = port,
            sessionId = sessionId,
            toolName = TOOL_NAME,
            command = command,
            workingDirectory = detail,
            timeout = 300,
            action = action,
            targetPath = targetPath,
        )
    }
}

/** The program this conversation is bound to, if any. */
private suspend fun currentProgram(parent: AgentModule): String? {
    val sessionId = parent.agentSessionId ?: return null
    return runCatching { parent.agentDbClient.getSession(sessionId).currentProgram }
        .getOrNull()
        ?.takeIf { it.isNotBlank() }
}

/**
 * Close this turn's handle on [path] when it is the program being worked on.
 *
 * Ghidra refuses to delete or replace a domain file any handle still holds, and the
 * worker always holds the program it is analysing — the very one a caller wants to
 * rebuild. Releasing it is fine as long as the project is opened again afterwards and
 * the caller is told that this turn's Program object is gone.
 *
 * @return true when a handle was released, so the project can be reopened afterwards
 */
private suspend fun detachIfOpen(project: String, path: String): Boolean = withContext(Dispatchers.IO) {
    val open = ProjectPrograms.isProgramOpen(project, projectsRoot(), path)
    if (open) WorkspaceManager.releaseActiveProject()
    open
}

/** Open the project again, so the rest of the turn can still read it. */
private suspend fun reattach(project: String, detached: Boolean) {
    if (!detached) return
    withContext(Dispatchers.IO) {
        runCatching { WorkspaceManager.openOrCreateInteractiveProject(project, false, projectsRoot()) }
    }
}

/**
 * What the caller should do next.
 *
 * Reopening the project gives a new Program object; the one this turn's tools hold is
 * closed. Continuing to analyse it would fail or, worse, silently act on the old state.
 */
private fun detachedNote(detached: Boolean, path: String): String? =
    if (!detached) null else
        "The program was in use by this conversation, so its handle was closed to rebuild it. " +
            "Ask the user to send the next message before analysing '$path' again — this turn " +
            "no longer holds it."

private fun programPath(args: Map<String, Any?>): String? =
    (args["path"] as? String)?.trim()?.takeIf { it.isNotEmpty() }

private fun failure(message: String): String =
    AkibaJson.mapper.writeValueAsString(mapOf("success" to false, "error" to message))
