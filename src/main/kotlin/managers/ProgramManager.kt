package org.iotsplab.akiba.managers

import org.apache.logging.log4j.LogManager

import com.google.errorprone.annotations.FormatString
import ghidra.app.plugin.core.analysis.AutoAnalysisManager
import ghidra.app.util.importer.ProgramLoader
import ghidra.app.util.opinion.*
import ghidra.base.project.GhidraProject
import ghidra.framework.options.Options
import ghidra.program.model.lang.Language
import ghidra.program.model.lang.LanguageID
import ghidra.program.model.listing.Program
import ghidra.program.util.GhidraProgramUtilities
import ghidra.util.exception.DuplicateFileException
import ghidra.util.task.TaskMonitor
import ghidra.util.task.TimeoutTaskMonitor
import io.ktor.http.HttpStatusCode
import java.io.BufferedInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.*
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.io.path.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.serialization.json.Json
import org.apache.logging.log4j.Level
import org.iotsplab.akiba.Main
import org.iotsplab.akiba.data.database.DatabaseClient
import org.iotsplab.akiba.managers.ConfigManager.config
import org.iotsplab.akiba.managers.ConfigManager.mainConf
import org.iotsplab.akiba.managers.ConfigManager.projectConf
import org.iotsplab.akiba.managers.ConfigManager.sqlSource
import org.iotsplab.akiba.managers.WorkspaceManager.globalLogger
import org.iotsplab.akiba.managers.WorkspaceManager.languageProvider
import org.iotsplab.akiba.managers.WorkspaceManager.logRootDir
import org.iotsplab.akiba.managers.WorkspaceManager.projectName
import org.iotsplab.akiba.module.*
import org.iotsplab.akiba.module.AkibaModule.Companion.pascalToSnake
import org.iotsplab.akiba.utils.DoNotCreateTable
import org.iotsplab.akiba.utils.ProcedureArguments
import org.iotsplab.akiba.utils.ProgressReporter
import org.iotsplab.akiba.utils.WithTableColumn
import org.iotsplab.akiba.utils.WithView
import sun.misc.Signal

/** Where ignored failures are reported for this file. */
private val swallowedLog = LogManager.getLogger("ProgramManager")
/** For failures the user will see; [swallowedLog] is for ones that are meant to pass. */
private val logger = LogManager.getLogger(ProgramManager::class.java)

object ProgramManager {
    private val db: DatabaseClient get() = DatabaseClient.global!!
    lateinit var metadata: List<BinaryMetadata>
    private lateinit var taskSemaphore: Semaphore

    private var successTestCount: Int = 0
    val successCount: Int
        get() = successTestCount
    private var failureTestCount: Int = 0
    val failureCount: Int
        get() = failureTestCount

    private var programInitLock: ReentrantLock = ReentrantLock()
    private var programNames: MutableSet<String> = mutableSetOf()

    private lateinit var skipList: MutableList<Int>

    val successDir: Path
        get() = logRootDir.resolve("success")
    val failedDir: Path
        get() = logRootDir.resolve("failed")
    val runtimeErrorDir: Path
        get() = logRootDir.resolve("runtime_error")
    val notFoundDir: Path
        get() = logRootDir.resolve("not_found")

    val programCoroutineScope: CoroutineScope = CoroutineScope(Dispatchers.IO)

    /**
     * Set by [Main.interruptHandler] when the user clicks Stop or the
     * subprocess receives SIGINT/SIGTERM. Coroutines in
     * [programCoroutineScope] consult this flag at well-defined checkpoints
     * (entry of [workOnBinary], end of a module loop iteration) so that an
     * in-flight binary can finish its cleanup — moving the log directory to
     * `runtime_error/`, releasing the Ghidra program, and reporting the
     * final status — before the JVM exits.
     *
     * Marked `@Volatile` because the writer is the JVM's signal-handler
     * thread, while readers run on the coroutine dispatcher threads.
     */
    @Volatile
    var stopRequested: Boolean = false

    /**
     * Reset the stop flag. Currently only used by tests; production code
     * runs the program manager once per subprocess lifetime.
     */
    fun resetStopFlag() {
        stopRequested = false
    }

    /**
     * Block the calling thread until all coroutines launched on
     * [programCoroutineScope] have completed.
     *
     * This is called from the JVM's signal-handler thread (when the user
     * presses Ctrl-C or the route's `stopWorkflow` sends SIGINT) to give
     * the in-flight `workOnBinary` calls a chance to finalize their state
     * on disk before the JVM exits.
     *
     * @param timeoutMs Maximum time to wait for the drain. After the
     *                  timeout the call returns regardless, so that a
     *                  misbehaving task cannot hang the entire shutdown
     *                  indefinitely.
     */
    fun drainGracefully(timeoutMs: Long = 60_000L) {
        if (!::taskSemaphore.isInitialized) {
            // `startProcess` was never called, nothing to drain.
            return
        }
        globalLogger.info("Draining in-flight binaries (timeout=${timeoutMs}ms)...")
        val job = programCoroutineScope.coroutineContext[Job]
        runBlocking {
            try {
                withTimeoutOrNull(timeoutMs) {
                    job?.children?.forEach { it.join() }
                } ?: globalLogger.warn(
                    "Drain timed out after ${timeoutMs}ms; " +
                        "some in-flight binaries may not have been finalized."
                )
            } catch (e: Exception) {
                globalLogger.warn("Drain interrupted: ${e.message}")
            }
        }
        globalLogger.info("Drain complete. success=${successTestCount} failure=${failureTestCount}")
    }

    // TODO: Use ClassGraph to find all loaders
    private val loaderMap: Map<String, Class<out Loader>> = mapOf(
        "Raw Binary" to BinaryLoader::class.java,
        "Executable and Linking Format (ELF)" to ElfLoader::class.java,
        "Intel Hex" to IntelHexLoader::class.java,
        "Relocatable Object Module Format (OMF)" to OmfLoader::class.java,
        "Object Module Format (OMF-51)" to Omf51Loader::class.java,
        "Portable Executable (PE)" to PeLoader::class.java,
    )

    /** Formats a re-import may name, i.e. the loaders this build knows how to run. */
    val formats: List<String> get() = loaderMap.keys.toList()

    /** The loader for a format name, or null when the name is not one of [formats]. */
    fun loaderFor(format: String): Class<out Loader>? =
        loaderMap.entries.firstOrNull { it.key.equals(format, ignoreCase = true) }?.value

    /**
     * Initialize the program manager, including:
     * 1. Initialize log directories
     * 2. Read metadata of binaries selected
     * 3. Check if all required property is present
     * 4. If it's a restore task, create skip list to skip finished binaries
     */
    fun init(): Boolean {
        // delete incomplete cases and failed cases
        logRootDir.toFile().listFiles { file -> file.isDirectory }
            ?.forEach {
                if (it.name != "failed" && it.name != "success" && it.name != "runtime_error")
                    it.deleteRecursively()
            }

        // create directories for success and failed cases
        try {
            Files.createDirectories(successDir)
            Files.createDirectories(failedDir)
            Files.createDirectories(runtimeErrorDir)
            if (projectConf.mode == "base")
                Files.createDirectories(notFoundDir)
        } catch (_: IOException) {
            globalLogger.error("Failed to create directories for success and failed cases")
            return false
        }

        // If the binary root is a directory, the sqlite path need to be specified
        if (!Files.exists(Path.of(mainConf.binariesRoot))) {
            globalLogger.error("Binary (root) path not exists")
            return false
        }

        // read metadata
        if (sqlSource.constraint != "server") {
            metadata = readMetadata()

            if (metadata.isEmpty()) {
                globalLogger.error("Empty query results, quit immediately")
                return false
            }

            // Report file IDs to parent server for frontend display
            val fileIds = metadata.joinToString(",") { it.id.toString() }
            globalLogger.info("Processing ${metadata.size} file(s): [$fileIds]")
            ProgressReporter.report("[FILES] $fileIds")
            ProgressReporter.report("Processing ${metadata.size} file(s)")
        }

        setSkipList()

        return true
    }

    private fun setSkipList() {
        // Manual-agent workers (one throwaway JVM per interactive chat
        // turn) must ALWAYS run the turn: after the first turn succeeds,
        // its binary's log dir lives under success/, so the batch-mode
        // skip-list would silently no-op every subsequent chat turn on
        // the same session (worker exits 0 without producing messages).
        if (System.getenv("AKIBA_MANUAL_AGENT") == "1") {
            skipList = mutableListOf()
            return
        }
        if (Main.restoreFailedOnly) {
            val whiteList = failedDir.toFile().listFiles()?.map {
                it.name.toInt()
            } ?.toMutableList() ?: mutableListOf()
            skipList = metadata.map { it.id }.filter { !whiteList.contains(it) }.toMutableList()
        } else if (Main.restoreErrorOnly) {
            val whiteList = runtimeErrorDir.toFile().listFiles()?.map {
                it.name.toInt()
            }?.toMutableList() ?: mutableListOf()
            skipList = metadata.map { it.id }.filter { !whiteList.contains(it) }.toMutableList()
        } else {
            skipList = successDir.toFile().listFiles()?.map {
                it.name.toInt()
            }?.toMutableList() ?: let {
                globalLogger.warn("No success directory found, ignored restore config")
                mutableListOf()
            }
            skipList.addAll(failedDir.toFile().listFiles()?.map {
                it.name.toInt()
            } ?: mutableListOf())
            skipList.addAll(runtimeErrorDir.toFile().listFiles()?.map {
                it.name.toInt()
            } ?: mutableListOf())
        }
    }

    /**
     * Read metadata from database, all the properties are read from the latter columns of the query result
     * @return A list of BinaryMetadata
     */
    private fun readMetadata(): List<BinaryMetadata> {
        lateinit var data: List<BinaryMetadata>

        val propertyFile = logRootDir.resolve("properties.json")
        if (propertyFile.exists()) {
            return try {
                Json.decodeFromString<List<BinaryMetadata>>(propertyFile.toFile().readText())
            } catch (e: Exception) {
                swallowedLog.warn("readMetadata: {}", e.message)
                throw RuntimeException("Failed to deserialize properties.json")
            }
        }

        // for single file
        if (Files.isRegularFile(Path.of(mainConf.binariesRoot))) {
            data = listOf(BinaryMetadata(
                            -1,
                            Path.of(mainConf.binariesRoot).absolutePathString(),
                            mainConf.processor,
                            null, null,
                            checksum = getFileMD5Checksum(Path.of(mainConf.binariesRoot))
                        ))
        } else {
            // not a single file, ready to read the database and check the validity of binary paths
            db.enableRoute("/get/id/sql")
            val ids = db.getIdInSQL(sqlSource.constraint)
            db.disableRoute("/get/id/sql")

            val metadata = ids.map { db.getMetadata(it) }
            data = metadata
        }

        globalLogger.info(String.format("Loaded %s binary paths", data.size))

        // write those paths into log file
        if (!propertyFile.exists()) {
            propertyFile.createFile()
            propertyFile.writeText(Json.encodeToString(data))
        }

        return data
    }

    @Throws(DatabaseClient.DatabaseDaemonException::class)
    fun startProcess(project: GhidraProject) = runBlocking {
        createTablesAndViews()

        if (sqlSource.constraint == "server") {
            invokeServerMode()
            return@runBlocking
        }

        taskSemaphore = Semaphore(mainConf.threads)
        val limitedDispatcher = Dispatchers.Default.limitedParallelism(mainConf.threads)

        // Send heartbeat pack every 30 seconds
        val heartbeatJob = launch {
            while (isActive) {
                delay(30000)
                db.sendHeartbeat()
            }
        }

        val jobs = metadata.map { p ->
            programCoroutineScope.launch(limitedDispatcher) {
                withContext(coroutineContext + ModuleContext(p) + GlobalContext) {
                    taskSemaphore.acquire()
                    try {
                        if (stopRequested) {
                            globalLogger.info(
                                "Skipping file #${p.id} because stop was requested before this job started"
                            )
                            return@withContext
                        }
                        workOnBinary(p, project)
                    } catch (e: Exception) {
                        globalLogger.error("Error while processing file #${p.id}: ${e.message}")
                        e.printStackTrace()
                    } finally {
                        taskSemaphore.release()
                    }
                }
            }
        }

        jobs.joinAll()

        heartbeatJob.cancelAndJoin()

        db.lockedTables.toList().forEach {
            try {
                db.tableUnlock(it)
            } catch (e: Exception) {
                globalLogger.error("Failed to unlock table $it: ${e.message}")
                throw IllegalStateException("Failed to unlock table $it")
            }
        }
    }

    private fun invokeServerMode() {
        globalLogger.info("invokeServerMode() called, tasks count = ${config.tasks.size}")
        config.tasks.forEach { task ->
            globalLogger.info("Task: ${task.mainClassName}, mainClass = ${task.mainClass}")
            task.mainClass?.let { clazz ->
                globalLogger.info("Checking clazz.simpleName = ${clazz.simpleName}")
                if (clazz.simpleName == "AkibaUtils") {
                    try {
                        val constructor = clazz.getDeclaredConstructor(
                            String::class.java,
                            Any::class.java,
                            Int::class.javaPrimitiveType,
                            Program::class.java,
                            Map::class.java,
                            Level::class.java,
                            Level::class.java,
                            String::class.java
                        )
                        constructor.isAccessible = true
                        @Suppress("UNCHECKED_CAST")
                        val module = constructor.newInstance(
                            task.configKey, null, -1, null, emptyMap<String, String?>(),
                            Level.INFO, Level.INFO, "akiba_server_results"
                        ) as? AkibaModule
                        if (module != null) {
                            globalLogger.info("Calling module.startProcess()")
                            runBlocking {
                                module.startProcess()
                            }
                        } else {
                            globalLogger.error("module is null for AkibaUtils!")
                        }
                    } catch (e: Exception) {
                        // Log the full chain: InvocationTargetException carries a
                        // null message and the real cause only in its stack trace.
                        globalLogger.error("Failed to create AkibaUtils instance", e)
                    }
                }
            }
        }
    }

    @Throws(DatabaseClient.DatabaseDaemonException::class)
    private fun createTablesAndViews() {
        config.tasks.forEach { task ->
            @Suppress("UNCHECKED_CAST")
            val taskClass = (task.mainClass as Class<AkibaModule>)

            // Try to create table, if it already exists, ignore
            if (taskClass.annotations.none { it is DoNotCreateTable }) {
                val tableName = task.tableName
                    ?: "${pascalToSnake(task.mainClassName.split(".").last())}_results"
                val columns = taskClass.kotlin.annotations
                    .filter { it is WithTableColumn }
                    .map { it as WithTableColumn }
                    .associate { it.name to it.type }

                try {
                    db.createModuleTable(tableName, columns)
                } catch (e: DatabaseClient.DatabaseDaemonException) {
                    if (e.statusCode == HttpStatusCode.Conflict)
                        globalLogger.warn(e.statusMsg)
                    else {
                        globalLogger.error("Error while creating table $tableName: ${e.statusMsg}")
                        throw e
                    }
                }

                // Lock this table
                try {
                    db.tableLock(tableName)
                } catch (e: DatabaseClient.DatabaseDaemonException) {
                    if (e.statusCode == HttpStatusCode.Conflict)
                        globalLogger.warn(e.statusMsg)
                    else {
                        globalLogger.error("Failed to lock table $tableName: ${e.statusMsg}")
                        throw e
                    }
                }
            }

            // Try to create views, if it already exists or causes errors, ignore (don't throw exceptions)
            taskClass.annotations
                .filter { it is WithView }
                .map { it as WithView }
                .associate { it.viewName to it.creationSql }
                .forEach { viewName, viewSQL ->
                    try {
                        db.createView(viewName, viewSQL, false)
                    } catch (e: DatabaseClient.DatabaseDaemonException) {
                        if (e.statusCode == HttpStatusCode.Conflict)
                            globalLogger.warn(e.statusMsg)
                        else {
                            globalLogger.error("Error while creating view ${viewName}: ${e.statusMsg}")
                        }
                    }
                }
        }
    }

    /**
     * Process binaries at the specified path
     *
     * This function is responsible for importing a binary into the project, analyzing it, and updating the database
     * with the analysis results
     * It skips files larger than 10MB to avoid processing overly large files
     *
     * @param metadata Binary file metadata
     * @param project Ghidra project in which to import and analyze the binary
     */
    @Throws(IllegalStateException::class, Exception::class)
    private suspend fun workOnBinary(metadata: BinaryMetadata, project: GhidraProject) {
        ProgressReporter.report("[FILE:${metadata.id}] running")
        val path = WorkspaceManager.processedBinaryPath.resolve("${metadata.id}.bin").let {
            if (it.exists()) it
            else WorkspaceManager.binaryPath.resolve("${metadata.id}.bin")
        } .let {
            if (it.exists()) it
            else throw IllegalStateException("File ${it.fileName} does not exist")
        }

        val logDir = Path.of("logs/$projectName/${metadata.id}")

        // Skip ids
        if (skipList.contains(metadata.id)) {
            // Success automatically
            globalLogger.info("Case ${metadata.id} found, skipped")
            successTestCount++
            return
        }

        if (stopRequested) {
            globalLogger.info("Stop requested before #${metadata.id} started setup; skipping")
            try { logDir.moveTo(runtimeErrorDir.resolve(logDir.fileName)) } catch (e: Exception) {
                swallowedLog.warn("workOnBinary: {}", e.message)
            }
            ProgressReporter.report("[FILE:${metadata.id}] stopped")
            return
        }

        if (logDir.notExists())
            logDir.createDirectories()

        var finalized = false

        // Import the program into the project
        var program: Program? = null
        var programIsCreated = false
        if (!projectConf.noCreateProgram) {
            val programName = "${metadata.id}-${path.fileName}"

            // In restore mode, previous program may have some errors that is not suitable for use, need to delete them
            if (Main.restore != null || config.withGhidraProject!!.deletePreviousProgram) {
                project.projectData.rootFolder.files.firstOrNull { it.name.startsWith("${metadata.id}-") } ?.let {
                    try {
                        globalLogger.info("Found program ${it.name} in restore mode, deleting...")
                        it.delete()
                    } catch (e: Exception) {
                        globalLogger.error("Failed to delete program ${it.name}: ${e.message}")
                    }
                }
            }

            // If we can find the program, use existing
            project.projectData.rootFolder.files.firstOrNull { it.name.startsWith("${metadata.id}-") } ?.let {
                globalLogger.info("Found program $programName in ghidra project")
                program = project.openProgram("/", it.name, false)
            } ?: run {
                globalLogger.info("Program $programName not found")
                if (listOf("fork").contains(projectConf.mode)) {
                    globalLogger.error("Unable to find program in the project, skipped.")
                    try {
                        logDir.moveTo(notFoundDir.resolve(logDir.fileName))
                    } catch (e: Exception) {
                        swallowedLog.warn("workOnBinary: {}", e.message)
                    }
                    return
                } else {
                    programInitLock.withLock {
                        program = (
                                if (metadata.arch == "n/a" || metadata.arch == null)
                                    tryCreateProgramWithoutLang(project, path)
                                else
                                    createProgramWithLang(
                                        metadata.id, project, path, LanguageID(metadata.arch),
                                        metadata.format ?: "Raw Binary"
                                    )
                                ) ?: run {
                            logDir.moveTo(runtimeErrorDir.resolve(logDir.fileName))
                            throw IllegalStateException("Failed to create program")
                        }
                    }
                    programIsCreated = true
                }
            }

            // Check if Ghidra can auto-detect the format of the file, if the file is a known format, we won't need to
            // calculate the base address and entry point
            globalLogger.info("File format: ${program!!.executableFormat}")
            if (SKIP_ANALYSIS_FORMATS.contains(program.executableFormat)) {
                globalLogger.info("Ghidra detected a unique file format that don't need to be analyzed, skipped")
                return
            }
        }

        // Import data from the database with given ID
        importDbData(metadata.id)

        var failed = false
        // Open a transaction for module execution. Modules (and their
        // auto-analysis calls) expect an active transaction on the program.
        // The transaction is committed before saveAs (which requires no open tx).
        val moduleTxId = if (program != null) program!!.startTransaction("modules") else -1

        try {
            program ?. let { initialAnalysis(it) }
            for ((procIndex, procedure) in config.tasks.withIndex()) {
                globalLogger.info("Running ${procedure.mainClass!!.name} on #${metadata.id}")
                val arguments = hashMapOf(
                    "configPath" to procedure.configKey,
                    "id" to metadata.id,
                    "program" to if (!projectConf.noCreateProgram) program else null,
                    "consoleLogLevel" to procedure.consoleLogLevel,
                    "fileLogLevel" to procedure.fileLogLevel,
                    "tableName" to procedure.tableName
                )
                // Race-avoidance check
                if (stopRequested) {
                    globalLogger.info(
                        "Stop requested after initialAnalysis for procedure " +
                            "#${procIndex + 1} (${procedure.mainClass!!.name}) on " +
                            "#${metadata.id}; breaking out of the module loop"
                    )
                    break
                }
                if (ProcedureManager.invokeProcedure(
                        path, procedure, arguments, currentCoroutineContext()[ModuleContext.Key]!!)) {
                    failed = true
                    break
                }
                globalLogger.info("Finished ${procedure.mainClass!!.name} on #${metadata.id}")
            }

            // End the module transaction before saving (saveAs requires no open tx)
            if (program != null && moduleTxId >= 0) {
                program!!.endTransaction(moduleTxId, true)
            }

            // Save the program
            if (!projectConf.noCreateProgram && projectConf.saveProject) {
                globalLogger.info("Saving program ${program!!.name}")
                if (programIsCreated)
                    project.saveAs(program, "/", program.name, true)
                else {
                    project.save(program)
                    project.close(program)
                }
            }

            if (!failed) {
                successTestCount++
                logDir.moveTo(successDir.resolve(logDir.fileName))
                ProgressReporter.report("[FILE:${metadata.id}] completed")
                finalized = true
            } else {
                ProgressReporter.report("[FILE:${metadata.id}] failed")
                try { logDir.moveTo(failedDir.resolve(logDir.fileName)) } catch (e: Exception) {
                    swallowedLog.warn("workOnBinary: {}", e.message)
                }
                finalized = true
            }
        } catch (e: NoSuchMethodError) {
            // Ensure tx is closed on error paths
            if (program != null && moduleTxId >= 0) {
                try { program!!.endTransaction(moduleTxId, false) } catch (e: Exception) {
                    swallowedLog.warn("workOnBinary: {}", e.message)
                }
            }
            globalLogger.error("Fatal error, there exists a method not found. It may be caused by incorrect module" +
                    "dependencies or incorrect module definitions. Check your module code.")
            e.printStackTrace()
            Signal.raise(Signal("INT"))
        } catch (e: DuplicateFileException) {
            if (program != null && moduleTxId >= 0) {
                try { program!!.endTransaction(moduleTxId, false) } catch (e: Exception) {
                    swallowedLog.warn("workOnBinary: {}", e.message)
                }
            }
            globalLogger.error("duplicated file found: ${e.message}")
        } catch (e: Exception) {     // If we reach here, it means that something bad happens.
            if (program != null && moduleTxId >= 0) {
                try { program!!.endTransaction(moduleTxId, false) } catch (e: Exception) {
                    swallowedLog.warn("workOnBinary: {}", e.message)
                }
            }
            globalLogger.error(
                "Exception occurred while running #${metadata.id}: ${e.message} (${e.javaClass.simpleName})")
            e.printStackTrace()
        } finally {
            // Catch-all: if the binary was interrupted mid-flight and its logDir
            // was never moved above, promote it to `runtime_error/` so the
            // parent's skip-set logic and the audit trail stay consistent. Only
            // when the dir still exists, the binary was not skipped, and no
            // earlier block handled it. Best-effort: failures are logged, never
            // propagated.
            if (!finalized && logDir.exists()) {
                val destination = if (stopRequested) {
                    runtimeErrorDir.resolve(logDir.fileName)
                } else {
                    // Unexpected exception path — also treat as runtime
                    // error so the user can find the trace.
                    runtimeErrorDir.resolve(logDir.fileName)
                }
                try {
                    logDir.moveTo(destination)
                    globalLogger.info(
                        "Moved orphaned logDir for #${metadata.id} to ${destination} " +
                            "(stopRequested=$stopRequested)"
                    )
                } catch (e: Exception) {
                    globalLogger.warn(
                        "Failed to move orphaned logDir for #${metadata.id} to " +
                            "${destination}: ${e.message}"
                    )
                }
                ProgressReporter.report(
                    "[FILE:${metadata.id}] " + (if (stopRequested) "stopped" else "runtime_error")
                )
            }
        }
    }

    private fun initialAnalysis(program: Program) {
        val mgr = AutoAnalysisManager.getAnalysisManager(program)
        mgr.reAnalyzeAll(null)
        mgr.startAnalysis(TimeoutTaskMonitor.timeoutIn(120, TimeUnit.SECONDS))
        mgr.cancelQueuedTasks()
    }

    @Throws(IllegalArgumentException::class, DatabaseClient.DatabaseDaemonException::class)
    private suspend fun importDbData(id: Int) {
        config.dbImports?.forEach { entry ->
            val (table, column) = entry.split(".").let {
                if (it.size != 2)
                    throw IllegalArgumentException("Invalid db import key: $it")
                it[0] to if (it[1] == "*") null else listOf(it[1])
            }

            val data = db.getModuleData(id.toLong(), table, column)

            for (k in data.keys) {
                currentCoroutineContext()[ModuleContext.Key]!!.data["$table.$k"] = data[k]
            }
        }
    }

    /**
     * Create a program with language info
     * @param id: File ID in database
     * @param project: The project to create program in
     * @param path: The path to the binary file
     * @param arch: The architecture of MCU
     * @param format: File format (unused for now)
     * @return A nullable program, null if failed to create a program
     * @throws Exception In some cases, a malformed file may cause IOException during load
     */
    @Throws(Exception::class)
    private fun createProgramWithLang(
        id: Int,
        project: GhidraProject,
        path: Path,
        arch: LanguageID,
        format: String
    ): Program? {
        val lang = languageProvider.getLanguage(arch) ?: run {
            globalLogger.error("Failed to get language ${arch.idAsString}")
            failureTestCount++
            return null
        }

        if (!loaderMap.keys.contains(format)) {
            globalLogger.error("Unsupported format: $format")
            return null
        }

        val program: Program = loadProgram(path, project, lang)
            ?: run {
                globalLogger.error("Failed to create program for $path")
                failureTestCount++
                return null
            }

        val txId = program.startTransaction("rename")
        program.name = "${id}-${path.fileName}"
        program.endTransaction(txId, true)
        programNames.add(program.name)
        return program
    }

    fun tryCreateProgramWithAutoDetect(project: GhidraProject, path: Path): Program? {
        return try {
            loadProgram(path, project) ?. let {
                // If not raw binary, it seems Ghidra has identified the format
                if (it.executableFormat != "Raw Binary") it else null
            }
        } catch (e: Exception) {
            swallowedLog.warn("tryCreateProgramWithAutoDetect: {}", e.message)
            null
        }
    }

    /**
     * Create a program without language info (trying different language and select the one that has most functions)
     * @param project: The project to create program in, if null, will create a temporary project and will only return
     *                 the language recognized
     * @param path: The path to the binary file
     * @return A nullable program, null if failed to create a program
     */
    fun tryCreateProgramWithoutLang(project: GhidraProject?, path: Path): Program? {
        val tempProject = if (project == null) {
            GhidraProject.createProject(
                Path.of(projectConf.projectRoot).toAbsolutePath().toString(),
                "temp-${UUID.randomUUID()}", false
            )
        } else null
        val useProject = project ?: tempProject!!
        val candidates: MutableSet<Pair<String, Int>> = sortedSetOf(comparator = compareByDescending { it.second })
        for(lang: String in GUESSED_PRIMARY_LEVEL_ARCHES) {
            globalLogger.debug("Trying $lang......")
            val language = languageProvider.getLanguage(LanguageID(lang))
            var tempProgram: Program

            try {
                tempProgram = loadProgram(path, useProject, language)
                    ?: continue
            } catch (e: Exception) {
                globalLogger.error("Failed to create program for $path with $lang: ${e.message}")
                return null
            }

            autoAnalyzeInTimeout(tempProgram, mainConf.autoAnalysisTimeout)    // Will wait here
            val functionsGot = tempProgram.functionManager.functionCount
            if (functionsGot < FUNCTION_COUNT_THRESHOLD)
                globalLogger.warn("$lang disassembled fewer than 10 functions, skipped")
            else {
                candidates.add(lang to functionsGot)
                globalLogger.info("$lang disassembled $functionsGot functions")
            }
            tempProject?.close(tempProgram) ?: project?.close(tempProgram)
        }
        val selected = candidates.firstOrNull() ?: run {
            globalLogger.error("Failed to find an architecture that can disassemble more than $FUNCTION_COUNT_THRESHOLD" +
                    " functions, it may be executable files with very some rare arch or not be an executable file")
            tempProject?.close()
            return null
        }
        globalLogger.info("The ${selected.first} got the most functions (${selected.second}), set as architecture")
        tempProject?.close()
        val lang = languageProvider.getLanguage(LanguageID(selected.first))
        val ret = loadProgram(path, project ?: tempProject!!, lang)
        tempProject?.close()
        return ret
    }

    /**
     * Load (import) a binary file into a [Program] using the new
     * [ProgramLoader] builder API (Ghidra 12.0+).
     *
     * The returned [Program] has an open transaction (matching the behavior
     * of the legacy `GhidraProject.importProgram`), so callers can immediately
     * modify program state (e.g. rename, analyze). The transaction is committed
     * when `GhidraProject.saveAs()` or `GhidraProject.close()` is called.
     *
     * @param path     Path to the binary file on disk.
     * @param project  The [GhidraProject] that owns the imported program.
     * @param language Optional [Language]; when null, Ghidra will auto-detect.
     * @param languageId Optional language id such as `ARM:LE:32:v8`; overrides detection,
     *        which is what a re-import with a user-chosen architecture needs.
     * @param compilerSpecId Optional compiler spec id such as `gcc`; only meaningful
     *        together with a language, since specs belong to a language.
     * @param loader Optional loader that decides the format; when null the loader is
     *        chosen by the file's contents, which is occasionally wrong.
     * @return The primary [Program] produced by the loader, or null if the
     *         load yielded no results.
     */
    fun loadProgram(
        path: Path,
        project: GhidraProject,
        language: Language? = null,
        languageId: String? = null,
        compilerSpecId: String? = null,
        loader: Class<out Loader>? = null,
        /**
         * Where a raw image sits in memory. Ghidra's binary loader has no other way to
         * know: without it every raw dump fails with "No load spec found".
         */
        baseAddress: String? = null,
        /** Called with Ghidra's own words when there is no program to return. */
        onFailure: ((String) -> Unit)? = null,
    ): Program? {
        val builder = ProgramLoader.builder()
            .source(path.toFile())
            .project(project.getProject())
            .projectFolderPath("/")

        if (language != null) {
            builder.language(language.languageID)
        }
        if (!languageId.isNullOrBlank()) {
            builder.language(languageId)
        }
        if (!compilerSpecId.isNullOrBlank()) {
            builder.compiler(compilerSpecId)
        }
        if (loader != null) {
            builder.loaders(loader)
        }
        // Only the raw loader takes a base address; handing it to a format loader makes
        // Ghidra warn about an argument it skips.
        if (!baseAddress.isNullOrBlank() && (loader == null || loader == BinaryLoader::class.java)) {
            // Loader.createArg prefixes the loader arguments with "-loader-"; passing the
            // bare name made LoaderArgsOptionChooser skip it and the raw image always sat at 0.
            builder.addLoaderArg("-loader-baseAddr", baseAddress)
        }

        val loadResults = try {
            builder.load()
        } catch (e: Exception) {
            // The reason a file will not load is the whole point of the failure: a caller
            // that only learns "no" cannot tell a wrong language from a locked file.
            val reason = e.message ?: e.toString()
            logger.warn("loadProgram '{}' as {}: {}", path.fileName, languageId ?: "auto", reason)
            onFailure?.invoke(reason)
            return null
        }

        val primary = loadResults.getPrimary() ?: run {
            loadResults.close()
            onFailure?.invoke("the loader produced nothing")
            return null
        }
        val program = primary.getDomainObject(project)
        loadResults.close()

        return program
    }

    @OptIn(ExperimentalStdlibApi::class)
    @JvmStatic
    fun getFileMD5Checksum(path: Path): String {
        val digest = MessageDigest.getInstance("MD5")
        val inputStream = BufferedInputStream(path.inputStream())
        val buffer = ByteArray(8192)
        var bytesRead: Int

        inputStream.use { input ->
            while (input.read(buffer).also { bytesRead = it } != -1) {
                digest.update(buffer, 0, bytesRead)
            }
        }

        return digest.digest().toHexString()
    }

    /**
     * Auto analyze the program in timeout (seconds)
     */
    @Throws(InterruptedException::class)
    fun autoAnalyzeInTimeout(program: Program, timeout: Int,
                             options: Options = initializeAnalyzeOptions(program),
                             timeoutHandler: (() -> Unit)? = null) {
        // Auto analysis
        // The managers has a map to store, to avoid ConcurrentModificationException, we cannot let
        // `getAnalysisManager` and `reAnalyzeAll` to run in parallel threads at the same time
        val aam: AutoAnalysisManager = AutoAnalysisManager.getAnalysisManager(program)

        aam.initializeOptions(options)

        // ProgramLoader does not leave a transaction open (unlike the legacy
        // importProgram). AutoAnalysisManager and individual Analyzers require
        // an active transaction to modify program state.
        val monitor = TimeoutTaskMonitor.timeoutIn(
            if (timeout > 0) timeout.toLong() else Int.MAX_VALUE.toLong(), TimeUnit.SECONDS)
        val txId = program.startTransaction("auto-analysis")
        try {
            aam.reAnalyzeAll(null)
            aam.startAnalysis(monitor)
            aam.cancelQueuedTasks()
            GhidraProgramUtilities.markProgramAnalyzed(program)
        } finally {
            program.endTransaction(txId, true)
        }

        if (monitor.didTimeout()) {
            if (timeoutHandler != null)
                timeoutHandler()
            return
        }
    }

    private fun initializeAnalyzeOptions(program: Program): Options {
        val options = program.getOptions("Analyzers")
        extraAnalyzerOptions.let {
            it.forEach { (optionName, optionValue) ->
                // Some analyzers only exist for specific languages (e.g.
                // "Aggressive Instruction Finder" is x86-only).  A missing
                // option simply does not apply to this program — skip it
                // instead of failing the whole analysis.
                if (!options.contains(optionName)) {
                    globalLogger.debug(
                        "Analyzer option '$optionName' not present for " +
                            "${program.languageID}; skipped"
                    )
                    return@forEach
                }
                check(options.getType(optionName).isCompatible(optionValue)) {
                    "Option $optionName value type $optionValue unmatched"
                }
                options.putObject(optionName, optionValue)
            }
        }

        return options
    }

    val GUESSED_PRIMARY_LEVEL_ARCHES: List<String> = listOf(
        "AARCH64:LE:64:v8A", "AARCH64:BE:64:v8A",
        "ARM:LE:32:v8T", "ARM:BE:32:v8T",
        "MIPS:LE:32:R6", "MIPS:BE:32:R6",
        "MIPS:LE:64:R6", "MIPS:BE:64:R6",
        "PowerPC:LE:32:default", "PowerPC:BE:32:default",
        "PowerPC:LE:64:default", "PowerPC:BE:64:default",
        "RISCV:LE:32:RV32GC", "RISCV:LE:64:RV64GC",
        "x86:LE:32:default", "x86:LE:64:default",
        "Xtensa:LE:32:default", "Xtensa:BE:32:default"
    )

    val SKIP_ANALYSIS_FORMATS: List<String> = listOf(
        // "Executable and Linking Format (ELF)"
    )

    const val FUNCTION_COUNT_THRESHOLD: Int = 30

    // <Option name, Option value>
    private val extraAnalyzerOptions: Map<String, Any> = mapOf(
        "Aggressive Instruction Finder" to true
    )
}