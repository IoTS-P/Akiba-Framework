package org.iotsplab.akiba.llm.tool.project

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import org.apache.logging.log4j.LogManager
import org.iotsplab.akiba.llm.agent.module.AgentModule
import org.iotsplab.akiba.llm.tool.core.BackgroundTools
import org.iotsplab.akiba.llm.tool.core.Tool
import org.iotsplab.akiba.llm.tool.core.ToolParameter
import org.iotsplab.akiba.managers.ConfigManager
import org.iotsplab.akiba.managers.WorkspaceManager

private val log = LogManager.getLogger("RunPlanTool")

/** Longest output returned to the model; the full text stays reachable via background_tasks. */
private const val MAX_RETURN_CHARS = 12_000

/** Characters of console output kept in memory while the plan runs (matches BackgroundTools). */
private const val MAX_CAPTURE_CHARS = BackgroundTools.MAX_OUTPUT_CHARS

/** Where pure-code plans are saved inside the conversation workspace. */
private const val PLANS_DIR = "plans"

/**
 * Console lines that are the runner warming up rather than the plan saying anything — its
 * INFO/DEBUG logging, JVM notices, log4j banner. WARN and ERROR lines, and everything the
 * plan printed, are kept.
 */
private val RUNNER_NOISE: List<Regex> = listOf(
    // Both log formats: "2026-12-15 16:13:47,249 INFO  [main] ..." and the log4j startup
    // banner "2026-12-15T08:15:01.942Z main INFO Configur...".
    Regex("^\\d{4}-\\d{2}-\\d{2}[T ][0-9:.,]+Z?\\s.*?(INFO|DEBUG)\\b"),
    Regex("^WARNING: "),
    Regex(
        "^(Working directory:|Max runtime memory:|Registering signal handler|" +
            "Initializing SSL Context|Initializing Random Number Generator|" +
            "Random Number Generator initialization complete:|" +
            "Loaded \\d+ trusted CA cert|Unable to find '.*' default appender|" +
            "class org\\.iotsplab\\.akiba\\.)"
    ),
)

/**
 * Runs a Plan DSL script: batch work over projects, binaries, programs and modules.
 *
 * The plan runs in a **separate JVM** (the same `bin/akiba -p` entry point the CLI uses). That
 * is deliberate: in-process, the plan runtime opens projects through [WorkspaceManager] and
 * would close the project this conversation has its program open in — after which every
 * `run_script` call would be looking at a dead program. A child process has its own project
 * handle, its own Ghidra instance and its own journal, and the agent's session stays usable
 * while the plan works.
 */
fun RunPlanTool(parent: AgentModule): Tool = Tool(
    name = "run_plan",
    description = buildString {
        appendLine("Run a Plan DSL script — the way to do batch work: create a Ghidra project,")
        appendLine("import binaries as programs, run a module over many programs, save results.")
        appendLine("For work over many files this is the tool to reach for, not a loop of run_module.")
        appendLine()
        appendLine("Before writing one, read the `plan-dsl` skill (search_skill / read_skill): it")
        appendLine("documents every verb, the Outcome helpers, the failure semantics and examples.")
        appendLine()
        appendLine("Parameters: pass either 'path' (a .kts file already in the workspace) or 'code'")
        appendLine("(the whole script). Code is saved to plans/ in this conversation's workspace")
        appendLine("before it runs, and the result says which file it was saved to.")
        appendLine()
        appendLine("The plan runs in its own JVM and does not disturb the open program. Output is")
        appendLine("returned with the exit code; the step journal is written next to the script as")
        appendLine("plans/run.jsonl. Keep plans resumable: createOrOpenProject + createPrograms skip")
        appendLine("what is already there.")
        appendLine()
        appendLine("While a plan runs, the conversation's open program is handed to the plan runner")
        appendLine("(the project lock is exclusive once a program is open); program tools work again")
        appendLine("after a foreground plan returns, and after the next turn for a background one.")
        appendLine()
        appendLine("A plan over many programs can take minutes or hours. If the work is expected to")
        appendLine("be long, pass background: true: the call returns at once with a task id, and the")
        appendLine("result arrives as a message when it finishes. While it runs, call background_tasks")
        appendLine("to check its status, elapsed time and output so far.")
    },
    parameters = listOf(
        ToolParameter(
            "path", "string",
            "Workspace-relative path to a .kts plan file (e.g. plans/trim.kts).",
            required = false,
        ),
        ToolParameter(
            "code", "string",
            "Full plan script source. Saved to plans/ before running; the result states the path.",
            required = false,
        ),
    ),
) { args ->
    val code = (args["code"] as? String)?.takeIf { it.isNotBlank() }
    val requestedPath = (args["path"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
    if (code != null && requestedPath != null) return@Tool "Error: pass either 'path' or 'code', not both"
    if (code == null && requestedPath == null) return@Tool "Error: provide 'path' or 'code'"

    val workspaceRoot: Path = parent.workspaceDir
    val plansDir = workspaceRoot.resolve(PLANS_DIR)
    val scriptPath: Path
    var savedRelative: String? = null
    if (requestedPath != null) {
        val candidate = workspaceRoot.resolve(requestedPath).normalize()
        if (!candidate.startsWith(workspaceRoot.normalize())) {
            return@Tool "Error: '$requestedPath' is outside the workspace"
        }
        if (!Files.isRegularFile(candidate)) {
            return@Tool "Error: '$requestedPath' does not exist in the workspace"
        }
        scriptPath = candidate
    } else {
        try {
            Files.createDirectories(plansDir)
            val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
            var file = plansDir.resolve("plan-$stamp.kts")
            var n = 2
            while (Files.exists(file)) {
                file = plansDir.resolve("plan-$stamp-$n.kts")
                n++
            }
            Files.writeString(file, code!!)
            scriptPath = file
            savedRelative = "$PLANS_DIR/${file.fileName}"
        } catch (e: Exception) {
            return@Tool "Error: could not save the plan in the workspace: ${e.message}"
        }
    }

    val home = frameworkHome()
    val launcher = File(home, "bin/akiba")
    if (!launcher.isFile) {
        return@Tool "Error: cannot find the plan runner (${launcher.path})"
    }
    val configFile = writeChildConfig()
        ?: return@Tool "Error: this process has no loaded main configuration, so a plan cannot be launched."
    // The plan runs in another JVM and opens its projects through Ghidra's project lock. While
    // this conversation has a program open, this JVM holds that project exclusively, so the
    // runner would fail with "Unable to lock project". A foreground call hands the project over
    // for the run and takes it back when the runner exits. A background call must NOT release
    // it: the turn keeps using the open program while the background task is still starting,
    // and clearing `parent.program` made concurrent program tools fail. The background runner
    // waits for the project lock until the turn releases the project.
    val isBackground = BackgroundTools.isInBackgroundTask()
    val handedOver = if (isBackground) null else releaseWorkerProject(parent)
    val password = databasePassword()

    val command = mutableListOf(launcher.absolutePath, "-c", configFile.absolutePath)
    if (password != null) command += listOf("--db-password", password)
    command += listOf("-p", scriptPath.toString())

    val process = try {
        val builder = ProcessBuilder(command)
            .directory(home)
            .redirectErrorStream(true)
        // Worker-only variables must not leak into the plan's JVM: it is a plain CLI run.
        builder.environment().keys.removeAll { key ->
            key.startsWith("AKIBA_MANUAL_AGENT") || key == "AKIBA_PROJECT_WORKERS"
        }
        // ModuleSpec.jarPath resolves relative paths against this conversation's workspace.
        builder.environment()["AKIBA_PLAN_WORKSPACE_ROOT"] = workspaceRoot.toString()
        builder.start()
    } catch (e: Exception) {
        runCatching { Files.deleteIfExists(configFile.toPath()) }
        if (handedOver != null) restoreWorkerProject(parent, handedOver)
        return@Tool "Error: could not start the plan runner: ${e.message}"
    }

    val captured = StringBuilder()
    // Captured here (on the tool's own thread): the reader below is another thread, where the
    // background TaskLocal is empty, so it must address the task by id to stream live output.
    val backgroundTaskId = BackgroundTools.currentTaskId()
    fun emit(line: String) {
        if (RUNNER_NOISE.any { it.containsMatchIn(line) }) return
        synchronized(captured) {
            val room = MAX_CAPTURE_CHARS - captured.length
            if (room > 0) captured.append(if (line.length <= room) line else line.substring(0, room))
        }
        // Live progress for background_tasks and the output file while the plan runs.
        if (backgroundTaskId != null) BackgroundTools.appendOutputFor(backgroundTaskId, line)
    }
    // One line as soon as the run starts, so background_tasks and the output file show
    // something while the plan runner JVM is still warming up.
    emit("Running plan: ${if (requestedPath != null) requestedPath else savedRelative}\n")
    val reader = Thread({
        try {
            process.inputStream.bufferedReader(Charsets.UTF_8).use { input ->
                val chunk = CharArray(4096)
                val pending = StringBuilder()
                while (true) {
                    val n = input.read(chunk)
                    if (n < 0) break
                    pending.append(chunk, 0, n)
                    var idx: Int
                    while (pending.indexOf("\n").also { idx = it } >= 0) {
                        val line = pending.substring(0, idx)
                        pending.delete(0, idx + 1)
                        emit(line + "\n")
                    }
                }
                if (pending.isNotEmpty()) emit(pending.toString())
            }
        } catch (_: Exception) {
            // Stream closed because the process ended or was killed; the exit code says which.
        }
    }, "run-plan-reader").apply { isDaemon = true; start() }

    var interrupted = false
    try {
        while (!process.waitFor(200, TimeUnit.MILLISECONDS)) {
            if (Thread.currentThread().isInterrupted) {
                interrupted = true
                process.destroy()
                break
            }
        }
        if (interrupted) {
            if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
        }
    } catch (_: InterruptedException) {
        interrupted = true
        process.destroy()
        if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
        Thread.currentThread().interrupt()
    }
    reader.join(2000)
    runCatching { Files.deleteIfExists(configFile.toPath()) }
    val exit = if (interrupted) -1 else runCatching { process.exitValue() }.getOrDefault(-1)
    // A background run outlives the turn and never released this JVM's project in the first
    // place; a foreground call takes the project back for the rest of the turn.
    if (handedOver != null) restoreWorkerProject(parent, handedOver)

    val output = synchronized(captured) { captured.toString() }
    return@Tool buildString {
        if (savedRelative != null) appendLine("Plan saved to workspace file: $savedRelative")
        appendLine("Plan: ${if (requestedPath != null) requestedPath else savedRelative}")
        if (interrupted) {
            appendLine("Plan was interrupted (the call was cancelled or timed out); exit: $exit")
        } else {
            appendLine("Plan finished with exit code $exit")
        }
        appendLine()
        if (output.isBlank()) {
            appendLine("(no console output)")
        } else {
            val shown = if (output.length > MAX_RETURN_CHARS) output.takeLast(MAX_RETURN_CHARS) else output
            if (output.length > MAX_RETURN_CHARS) {
                appendLine("--- output (last $MAX_RETURN_CHARS of ${output.length} chars) ---")
            } else {
                appendLine("--- output ---")
            }
            append(shown)
        }
    }
}

/**
 * The framework home (`bin/akiba` lives there): the working directory Main sets, or the
 * directory above the jar this class was loaded from.
 */
private fun frameworkHome(): File {
    val cwd = File(System.getProperty("user.dir", "."))
    if (File(cwd, "bin/akiba").isFile) return cwd
    return try {
        val location = org.iotsplab.akiba.Main::class.java.protectionDomain.codeSource.location.toURI()
        val jar = File(location)
        val home = if (jar.isFile) jar.parentFile.parentFile else cwd
        if (File(home, "bin/akiba").isFile) home else cwd
    } catch (_: Exception) {
        cwd
    }
}

/**
 * Writes a config file for the child JVM from the configuration loaded in this process.
 *
 * The server deletes a worker's `-c` file once the turn ends, so replaying the path this JVM
 * was started with fails on every later turn ("not found or is not a file"). The loaded
 * config is still in memory, so a stripped copy is written for the child: no model keys and
 * no task list, only what a plan needs (workspace, project root, instance, SQL source).
 */
private fun writeChildConfig(): File? = try {
    if (!ConfigManager.isConfigInitialized) {
        null
    } else {
        val original = ConfigManager.config
        val project = original.withGhidraProject
        val stripped = original.copy(
            llm = null,
            tasks = emptyList(),
            globalPreTasks = emptyList(),
            // Never hand the worker's real project to the plan runner: at startup it would try
            // to open (or create and delete!) that project, which the worker has open. A plan
            // opens the projects it names itself; this is only the startup log directory name.
            withGhidraProject = (project ?: org.iotsplab.akiba.utils.WithGhidraProject()).copy(
                name = "agent-plans",
                mode = "new",
                saveProject = false,
                noCreateProgram = true,
                overwriteProject = false,
                deletePreviousProgram = false,
                overwriteLog = false,
                forkTo = null,
                continueLog = null,
            ),
        )
        val file = Files.createTempFile("akiba-plan-config-", ".json")
        runCatching {
            Files.setPosixFilePermissions(
                file,
                java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"),
            )
        }
        Files.writeString(
            file,
            org.iotsplab.akiba.utils.AkibaJson.mapper.writeValueAsString(stripped),
        )
        file.toFile()
    }
} catch (e: Exception) {
    log.warn("run_plan: cannot write the child configuration: {}", e.message)
    null
}

/** Postgres password for the project index: the exported secret, or the daemon's file. */
private fun databasePassword(): String? =
    System.getenv("AKIBA_DB_PASSWORD")?.takeIf { it.isNotBlank() }
        ?: runCatching {
            Files.readString(Path.of(System.getProperty("user.home"), ".akiba", "db_password")).trim()
        }.getOrNull()?.takeIf { it.isNotBlank() }

/** The project/program this JVM handed to the plan runner, to take back when it exits. */
private data class HandedOverProject(
    val projectName: String?,
    val projectRoot: Path?,
    val programPath: String?,
)

/**
 * Releases this JVM's Ghidra project so the plan runner can open it.
 *
 * Ghidra's local project lock is shared while only the project is open, but opening a program
 * takes it exclusively: with a program open here, the runner's open fails with "Unable to
 * lock project". Clearing [AgentModule.program] too keeps tools from touching a closed handle.
 */
private fun releaseWorkerProject(parent: AgentModule): HandedOverProject {
    val projectName = runCatching { WorkspaceManager.projectName }.getOrNull()
    val root = runCatching { Path.of(ConfigManager.projectConf.projectRoot).toAbsolutePath().normalize() }
        .getOrNull()
    val programPath = parent.program?.let { prog ->
        runCatching { prog.domainFile?.pathname }.getOrNull()?.removePrefix("/") ?: prog.name
    }
    runCatching {
        if (WorkspaceManager.isProjectInitialized) WorkspaceManager.releaseActiveProject()
    }.onFailure { log.warn("run_plan: could not release the open project: {}", it.message) }
    if (parent.program != null) parent.program = null
    return HandedOverProject(projectName, root, programPath)
}

/** Reopens the project and program [releaseWorkerProject] let go, once the runner is done. */
private fun restoreWorkerProject(parent: AgentModule, saved: HandedOverProject) {
    val name = saved.projectName ?: return
    val root = saved.projectRoot ?: return
    try {
        val project = WorkspaceManager.openOrCreateInteractiveProject(name, false, root)
        val path = saved.programPath ?: return
        val folder = path.substringBeforeLast('/', "")
        val leaf = path.substringAfterLast('/')
        parent.program = project.openProgram(if (folder.isEmpty()) "/" else "/$folder", leaf, false)
    } catch (e: Exception) {
        log.warn("run_plan: could not reopen the conversation's program: {}", e.message)
    }
}
