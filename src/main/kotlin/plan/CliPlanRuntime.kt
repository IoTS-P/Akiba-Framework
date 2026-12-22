package org.iotsplab.akiba.plan

import ghidra.program.model.listing.Program
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.reflect.KClass
import kotlin.reflect.full.primaryConstructor
import kotlin.reflect.jvm.isAccessible
import org.apache.logging.log4j.Level
import io.ktor.http.HttpStatusCode
import org.iotsplab.akiba.data.database.DatabaseClient
import org.iotsplab.akiba.managers.ImportManager
import org.iotsplab.akiba.managers.ProjectIndex
import org.iotsplab.akiba.managers.ProjectPrograms
import org.iotsplab.akiba.managers.WorkspaceManager
import org.iotsplab.akiba.managers.BinaryMetadata
import org.iotsplab.akiba.module.AkibaModule
import org.iotsplab.akiba.module.ModuleContext
import org.iotsplab.akiba.module.ModuleRun
import org.iotsplab.akiba.utils.ProcedureArgumentsDeserializer
import org.iotsplab.akiba.server.db.ServerDatabase
import org.iotsplab.akiba.utils.AkibaJson
import org.iotsplab.akiba.utils.WithConfigClass
import org.iotsplab.akiba.utils.WithTableColumn
import java.nio.file.Files
import java.nio.file.Path

/**
 * A plan run from the command line, against the projects on this machine.
 *
 * Verbs open a project only for as long as the fact they need, then release it: a plan
 * that holds a project open would lock the UI out of it exactly like a worker would.
 */
class CliPlanRuntime(
    private val projectsRoot: Path = Path.of("ghidra_projects").toAbsolutePath().normalize(),
) : PlanRuntime {

    // ---- projects -------------------------------------------------------

    override fun projectExists(name: String): Boolean =
        Files.isDirectory(projectsRoot.resolve("$name.rep"))

    override fun createProject(name: String, overwrite: Boolean): ProjectRef {
        if (overwrite && projectExists(name)) deleteOnDisk(name)
        open(name, createIfMissing = true)
        return ProjectRef(name)
    }

    override fun openProject(name: String, createIfMissing: Boolean): ProjectRef {
        if (!createIfMissing && !projectExists(name)) {
            throw ProjectMissingException(name)
        }
        open(name, createIfMissing)
        return ProjectRef(name)
    }

    private fun open(name: String, createIfMissing: Boolean) {
        WorkspaceManager.initializeGhidra()
        // The manager's flag is `createNew`, and true *refuses* a project that is already
        // on disk. Plans want the other branch in every case — open it when it is there,
        // create it when it is not — and the existence checks above decide the rest.
        // Wait for a project lock held by a running worker turn, so a background plan
        // started from that turn can begin as soon as the turn releases the project.
        val waitMs = 300_000L
        val deadline = System.currentTimeMillis() + waitMs
        var announced = false
        while (true) {
            try {
                WorkspaceManager.openOrCreateInteractiveProject(name, false, projectsRoot)
                break
            } catch (e: Exception) {
                if (!isProjectLockFailure(e) || System.currentTimeMillis() >= deadline) throw e
                if (!announced) {
                    println("project '$name' is locked by another process; waiting for it (up to ${waitMs / 1000}s)")
                    announced = true
                }
                Thread.sleep(500)
            }
        }
        // Nothing else in a plan needs the handle, and holding it blocks the browser.
        WorkspaceManager.releaseActiveProject()
    }

    /**
     * Opens [name] for a module batch, waiting out a short lock held by someone else.
     *
     * The server briefly opens the project to rebuild its index after a turn, and the UI
     * opens it to list programs; a plan launched in the background (or run while the page
     * is open) would otherwise fail immediately with "Unable to lock project". A lock that
     * does not clear within [waitMs] is a real conflict and is rethrown.
     */
    private fun openForRun(name: String, waitMs: Long = 300_000): ghidra.base.project.GhidraProject {
        val deadline = System.currentTimeMillis() + waitMs
        var announced = false
        while (true) {
            try {
                return WorkspaceManager.openOrCreateInteractiveProject(name, false, projectsRoot)
            } catch (e: Exception) {
                if (!isProjectLockFailure(e) || System.currentTimeMillis() >= deadline) throw e
                if (!announced) {
                    println("project '$name' is locked by another process; waiting for it (up to ${waitMs / 1000}s)")
                    announced = true
                }
                Thread.sleep(500)
            }
        }
    }

    private fun isProjectLockFailure(e: Throwable): Boolean {
        var current: Throwable? = e
        while (current != null) {
            val message = current.message ?: ""
            if (message.contains("Unable to lock project", ignoreCase = true) ||
                message.contains("FileInUseException", ignoreCase = true) ||
                message.contains("project is locked", ignoreCase = true) ||
                current.javaClass.simpleName.contains("LockException")
            ) return true
            current = current.cause
        }
        return false
    }

    private fun deleteOnDisk(name: String) {
        listOf(projectsRoot.resolve("$name.gpr"), projectsRoot.resolve("$name.rep"))
            .forEach { runCatching { it.toFile().deleteRecursively() } }
    }

    // ---- programs -------------------------------------------------------

    override fun copyPrograms(programs: List<ProgramHandle>, target: ImportTarget): Int {
        var copied = 0
        for (program in programs) {
            val source = program.project
                ?: throw PlanException("Program '${program.name}' has no source project")
            if (source == target.project.name) continue
            val result = ProjectPrograms.copy(
                sourceProject = source,
                programName = program.path?.takeIf { it.isNotBlank() } ?: program.name,
                targetProject = target.project.name,
                projectDirectory = projectsRoot,
            )
            // copy() always lands in the project root; a target folder is a second move,
            // so a plan that says "batch / raw" gets its programs in raw/.
            val folder = target.folder?.trim('/')
            if (!folder.isNullOrBlank()) {
                ProjectPrograms.moveEntry(
                    projectName = target.project.name,
                    projectDirectory = projectsRoot,
                    path = result.targetFile,
                    targetFolderPath = folder,
                )
            }
            copied++
        }
        return copied
    }

    /**
     * Programs matching [filter], read from the index the server keeps current.
     *
     * The index lives in the server's database, so a plan can only query it when that
     * database is reachable — the CLI initialises it from the same config the server uses.
     */
    override fun findPrograms(filter: String): List<ProgramHandle> {
        check(ServerDatabase.isInitialized) {
            "the project index is not available; start the plan with a database connection"
        }
        val where = if (filter.isBlank()) "" else " AND ($filter)"
        val prefix = projectsRoot.toAbsolutePath().normalize().toString().trimEnd('/') + "/"
        val sql = """
            SELECT project_dir, path, name, program_id, size, binary_id
            FROM project_entries
            WHERE NOT folder AND starts_with(project_dir, ?)$where
        """.trimIndent()
        return ServerDatabase.newConnection().use { conn ->
            conn.prepareStatement(sql).use { stmt ->
                stmt.setString(1, prefix)
                stmt.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            val projectDir = rs.getString("project_dir")
                            add(
                                ProgramHandle(
                                    // A program the index never opened has no identity yet; its
                                    // path is unique and is what runAll keys the result by.
                                    id = rs.getString("program_id") ?: rs.getString("path"),
                                    name = rs.getString("name"),
                                    sizeBytes = rs.getLong("size"),
                                    path = rs.getString("path"),
                                    project = Path.of(projectDir).fileName?.toString(),
                                    binaryId = rs.getLong("binary_id").takeIf { !rs.wasNull() },
                                ),
                            )
                        }
                    }
                }
            }
        }
    }

    // ---- binaries ------------------------------------------------------

    override fun findBinaries(filter: String): List<BinaryHandle> {
        // `binaries` lives in the instance database, which the daemon owns — the same
        // connection modules write their results through.
        val client = DatabaseClient.global
            ?: throw PlanException(
                "the binaries table is not reachable; start the plan with a database connection"
            )
        val rows = try {
            client.queryBinaries(filter)
        } catch (e: Exception) {
            throw BinaryQueryException(filter, e)
        }
        return rows.map {
            BinaryHandle(
                id = (it["id"] as? Number)?.toLong() ?: 0L,
                path = it["original_path"] as? String ?: "",
                sizeBytes = (it["size"] as? Number)?.toLong(),
                checksum = it["checksum"] as? String,
                arch = it["arch"] as? String,
                format = it["format"] as? String,
            )
        }
    }

    override fun createPrograms(binaries: List<BinaryHandle>, target: ImportTarget): Int {
        WorkspaceManager.initializeGhidra()
        WorkspaceManager.ensureBinDirectories()
        val store = WorkspaceManager.binaryPath
        val items = mutableListOf<ProjectPrograms.PendingImport>()
        var missing = 0
        binaries.forEach { binary ->
            val source = store.resolve("${binary.id}.bin")
            if (!Files.isRegularFile(source)) {
                missing++
                return@forEach
            }
            // "n/a" is what the corpus has for a file nobody identified yet: no language,
            // no format. Raw data at address 0 is the one reading that always works.
            val language = binary.arch?.takeIf { it.isNotBlank() && it != "n/a" } ?: "DATA:LE:64:default"
            val format = binary.format?.takeIf { it.isNotBlank() && it != "n/a" } ?: "Raw Binary"
            items += ProjectPrograms.PendingImport(
                source = source,
                name = "${binary.id}-${binary.path.substringAfterLast('/').ifBlank { "${binary.id}.bin" }}",
                binaryId = binary.id,
                languageId = language,
                format = format,
            )
        }
        if (missing > 0) {
            throw PlanException("$missing of ${binaries.size} binaries have no stored file in $store")
        }
        val created = ProjectPrograms.importMany(
            projectName = target.project.name,
            projectDirectory = projectsRoot,
            folder = target.folder ?: "",
            items = items,
            onProgress = { done, total ->
                if (done % 200 == 0 || done == total) {
                    println("createPrograms: $done/$total")
                }
            },
            onFailure = { item, reason ->
                println("createPrograms: ${item.name} failed: $reason")
            },
        )
        return created
    }

    override fun importBinary(path: String): BinaryHandle {
        // The store has to exist before a row can name a file inside it.
        WorkspaceManager.ensureBinDirectories()
        val file = Path.of(path).let {
            if (it.isAbsolute) it else Path.of("").toAbsolutePath().resolve(it)
        }
        require(Files.isRegularFile(file)) { "no such file: $file" }
        val id = try {
            ImportManager.importSingleFile(file)
        } catch (e: ImportManager.DuplicateChecksumException) {
            throw BinaryExistsException(
                path = path,
                checksum = e.message?.substringAfterLast(':')?.trim() ?: "unknown",
            )
        }
        return findBinaries("id = $id").firstOrNull() ?: BinaryHandle(id, file.toString())
    }

    // ---- modules --------------------------------------------------------

    /**
     * Runs [spec] once per program and keeps what each run produced.
     *
     * The programs are opened read-only and one at a time, and the module runs with db
     * writes off — a program a plan found has no binary row to write against, so its data
     * comes back to the script instead of going into a table.
     */
    override fun runModule(
        programs: List<ProgramHandle>,
        specFor: (ProgramHandle) -> ModuleSpec,
    ): Map<String, ModuleRun> {
        WorkspaceManager.initializeGhidra()
        // Reject broken modules before opening a project or running the first program.
        val checkedSpecs = mutableSetOf<String>()
        programs.forEach { handle ->
            val spec = specFor(handle)
            val key = "${spec.className}|${spec.jarPath.orEmpty()}"
            if (checkedSpecs.add(key)) ensureSpecRunnable(spec)
        }
        val runs = LinkedHashMap<String, ModuleRun>()
        // One open per project, not one per program: opening and releasing a project with
        // thousands of programs in it is the expensive part of running a module over them.
        programs.groupBy { handle ->
            handle.project
                ?: throw PlanException("Program '${handle.name}' does not say which project it lives in")
        }.forEach { (projectName, handles) ->
            val project = openForRun(projectName)
            try {
                handles.forEach { handle -> runs[handle.id] = runOn(project, handle, specFor(handle)) }
            } finally {
                WorkspaceManager.releaseActiveProject()
            }
        }
        return runs
    }

    private fun runOn(project: ghidra.base.project.GhidraProject, handle: ProgramHandle, spec: ModuleSpec): ModuleRun {
        val path = handle.path ?: handle.name
        val folder = path.substringBeforeLast('/', "")
        val started = System.currentTimeMillis()
        // One program that cannot be opened or makes the module throw is a result for that
        // program, not the end of the batch: the other nineteen thousand still run.
        val program = try {
            project.openProgram(
                if (folder.isEmpty()) "/" else "/$folder",
                path.substringAfterLast('/'),
                !spec.writable,
            )
        } catch (e: Throwable) {
            return failedRun(handle, System.currentTimeMillis() - started, e)
        } ?: return failedRun(handle, System.currentTimeMillis() - started,
            PlanException("Program '${handle.name}' could not be opened in '${handle.project}'"))
        try {
            val module = instantiate(spec, program, handle.binaryId)
            val started = System.currentTimeMillis()
            // Modules read their target's facts from this context. A program the index
            // knows a binary for gets that row; one that was never imported is described
            // by the program itself, with no id.
            val row = handle.binaryId?.let { binaryId ->
                runCatching { DatabaseClient.global?.getMetadata(binaryId) }.getOrNull()
            }
            val metadata = BinaryMetadata.of(program, row)
            runBlocking {
                withContext(ModuleContext(metadata)) {
                    // Zero means "no limit", which is what most modules want; a plan that
                    // set one gets a TIMEOUT ending instead of hanging the whole file.
                    module.startProcess(spec.timeoutSeconds ?: 0)
                }
            }
            val run = module.collectResult(
                programId = handle.id,
                binaryId = handle.binaryId,
                durationMs = System.currentTimeMillis() - started,
            )
            // A module that changes the program only keeps its changes once saved, and a
            // run that failed or timed out may have stopped halfway through its edits.
            // An unchanged program is not saved: re-running a pass over a project is normal,
            // and rewriting every program it already handled is the expensive half.
            if (spec.writable && run.isSuccess && program.isChanged()) project.save(program)
            return run
        } catch (e: Throwable) {
            return failedRun(handle, System.currentTimeMillis() - started, e)
        } finally {
            runCatching { project.close(program) }
        }
    }

    private val log = org.apache.logging.log4j.LogManager.getLogger("PlanRuntime")

    private fun failedRun(handle: ProgramHandle, durationMs: Long, e: Throwable): ModuleRun {
        // The summary in the journal carries the message; the log carries where it came from.
        log.warn("Module run on '{}' failed", handle.name, e)
        return ModuleRun(
            result = mapOf("error" to (e.message ?: e.javaClass.simpleName)),
            status = AkibaModule.FAILED,
            statusName = "FAILED",
            durationMs = durationMs,
            programId = handle.id,
            binaryId = handle.binaryId,
        )
    }

    private fun resolvePlanJar(raw: String): Path {
        val workspace = System.getenv("AKIBA_PLAN_WORKSPACE_ROOT")
            ?.takeIf { it.isNotBlank() }?.let { Path.of(it).toAbsolutePath().normalize() }
        val input = Path.of(raw)
        val resolved = if (input.isAbsolute) input.normalize()
            else (workspace ?: Path.of("").toAbsolutePath()).resolve(input).normalize()
        if (workspace != null && !resolved.startsWith(workspace)) {
            throw PlanException("Module jar '$raw' is outside the workspace")
        }
        return resolved
    }

    /** Reject a module with dependency issues before any program is opened. */
    private fun ensureSpecRunnable(spec: ModuleSpec) {
        val jar = spec.jarPath?.takeIf { it.isNotBlank() }?.let(::resolvePlanJar)
        try {
            org.iotsplab.akiba.module.ModuleJarManager.requireRunnable(spec.className, jar)
        } catch (e: org.iotsplab.akiba.module.ModuleJarManager.ModuleDependencyException) {
            throw PlanException(e.message ?: "Module '${spec.className}' has dependency problems")
        }
    }

    /**
     * Builds a module the way its jar declares it. The five-argument shape is what every
     * module in this repository uses; the two-argument one is the minimal form.
     */
    private fun instantiate(spec: ModuleSpec, program: Program, binaryId: Long?): AkibaModule {
        val targetId = binaryId?.takeIf { it in 1..Int.MAX_VALUE }?.toInt() ?: -1
        val clazz = if (!spec.jarPath.isNullOrBlank()) {
            ProcedureArgumentsDeserializer.ensureModuleLoadedFromJar(resolvePlanJar(spec.jarPath), spec.className)
        } else {
            ProcedureArgumentsDeserializer.ensureModuleLoaded(spec.className)
        }
        // Match constructor parameters by name, like callModule does: official modules put
        // configPath before id, so positional shapes alone cannot construct them.
        val named = mapOf<String, Any?>(
            "configPath" to null,
            "defaultConfig" to null,
            "id" to targetId,
            "program" to program,
            "properties" to emptyMap<String, String?>(),
            "consoleLogLevel" to Level.INFO,
            "fileLogLevel" to Level.INFO,
            "tableName" to null,
            "skipDbWrite" to true,
        ).let { base ->
            if (DatabaseClient.global != null) base + ("dbClient" to DatabaseClient.global) else base
        }
        val primary = clazz.kotlin.primaryConstructor
        if (primary != null && primary.parameters.all { it.name in named }) {
            primary.isAccessible = true
            val module = primary.call(*primary.parameters.map { named[it.name] }.toTypedArray()) as AkibaModule
            module.skipDbWrite = true
            spec.config?.let { values -> applyConfig(module, clazz, values) }
            return module
        }
        val shapes = listOf(
            arrayOf<Class<*>>(Int::class.javaPrimitiveType!!, Program::class.java,
                Level::class.java, Level::class.java, String::class.java),
            arrayOf<Class<*>>(Int::class.javaPrimitiveType!!, Program::class.java),
        )
        for (types in shapes) {
            val constructor = runCatching { clazz.getDeclaredConstructor(*types) }.getOrNull() ?: continue
            constructor.isAccessible = true
            val args = if (types.size == 5) arrayOf<Any?>(targetId, program, Level.INFO, Level.INFO, null)
                       else arrayOf<Any?>(targetId, program)
            val module = constructor.newInstance(*args) as AkibaModule
            module.skipDbWrite = true
            spec.config?.let { values -> applyConfig(module, clazz, values) }
            return module
        }
        throw PlanException(
            "${spec.className} has no constructor a plan can call; expected (id, program, ...)")
    }

    /**
     * Hands the module the config the script wrote.
     *
     * The script cannot name the module's config class — it lives in a jar the script never
     * sees — so the map is written as JSON and read back as whatever the module declared.
     */
    private fun applyConfig(module: AkibaModule, clazz: Class<*>, values: Map<String, Any?>) {
        val declared = clazz.kotlin.annotations.filterIsInstance<WithConfigClass>().firstOrNull()?.clazz
            ?: throw PlanException("${clazz.simpleName} declares no config class, so a plan cannot pass one")
        val json = AkibaJson.mapper.writeValueAsString(values)
        @Suppress("UNCHECKED_CAST")
        val moduleClass = clazz.kotlin as KClass<out AkibaModule>
        val instance = AkibaModule.getDeserializerMapper(moduleClass).readValue(json, declared.java)
        module.replaceConfig(instance)
    }

    /**
     * Writes a run's result into the module's table. A program that was never imported has
     * no row, and a negative id says exactly that, so nothing is written.
     */
    override fun saveResult(spec: ModuleSpec, run: ModuleRun): Boolean {
        val result = run.result ?: return false
        val binaryId = run.binaryId ?: return false
        if (binaryId <= 0) return false
        val client = DatabaseClient.global ?: return false
        val table = tableNameFor(spec.className)
        // A plan can be the first thing that ever runs this module for this instance, so
        // the result table may not exist yet. The run carries the columns the module
        // declared, which keeps that declaration the single source of truth.
        ensureTable(client, table, run.columns)
        client.updateData(table, binaryId, result)
        return true
    }

    /** Create the module's result table if this instance has never seen the module. */
    private fun ensureTable(client: DatabaseClient, table: String, columns: Map<String, String>) {
        if (columns.isEmpty())
            throw PlanException("$table has no columns: the module returned a result but declares none")
        runCatching { client.createModuleTable(table, columns) }
            .onFailure { failure ->
                // Conflict means someone else created it first, which is the good case.
                val status = (failure as? DatabaseClient.DatabaseDaemonException)?.statusCode
                if (status != HttpStatusCode.Conflict)
                    throw PlanException("cannot create '$table': ${failure.message}", cause = failure)
            }
        // The daemon only writes into a table it has been told to own; the task path locks
        // it right after creating it, so a plan has to do the same.
        runCatching { client.tableLock(table) }.onFailure { failure ->
            val status = (failure as? DatabaseClient.DatabaseDaemonException)?.statusCode
            if (status != HttpStatusCode.Conflict)
                throw PlanException("cannot lock '$table': ${failure.message}", cause = failure)
        }
    }

    private fun tableNameFor(className: String): String =
        className.substringAfterLast('.')
            .replace(Regex("([a-z0-9])([A-Z])"), "$1_$2")
            .lowercase() + "_results"

    /** Kept for the index refresh the copy path performs itself. */
    internal fun refreshIndex(project: String) = ProjectIndex.refresh(project, projectsRoot)
}
