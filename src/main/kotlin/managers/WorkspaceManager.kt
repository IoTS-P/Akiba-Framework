package org.iotsplab.akiba.managers

import ghidra.GhidraJarApplicationLayout
import ghidra.app.plugin.processors.sleigh.SleighLanguageProvider
import ghidra.base.project.GhidraProject
import ghidra.framework.Application
import ghidra.framework.ApplicationConfiguration
import ghidra.framework.HeadlessGhidraApplicationConfiguration
import ghidra.program.model.lang.LanguageProvider
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.absolutePathString
import kotlin.io.path.copyTo
import kotlin.io.path.copyToRecursively
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.notExists
import kotlin.io.path.writeText
import kotlinx.coroutines.runBlocking
import org.apache.logging.log4j.Level
import org.apache.logging.log4j.LogManager
import org.apache.logging.log4j.Logger
import org.apache.logging.log4j.core.LoggerContext
import org.apache.logging.log4j.core.appender.ConsoleAppender
import org.apache.logging.log4j.core.appender.FileAppender
import org.apache.logging.log4j.core.appender.RollingFileAppender
import org.apache.logging.log4j.core.appender.rolling.DefaultRolloverStrategy
import org.apache.logging.log4j.core.appender.rolling.SizeBasedTriggeringPolicy
import org.apache.logging.log4j.core.filter.ThresholdFilter
import org.apache.logging.log4j.core.layout.PatternLayout
import org.iotsplab.akiba.Main
import org.iotsplab.akiba.Main.Companion.mainConfigPath
import org.iotsplab.akiba.data.database.DatabaseClient
import org.iotsplab.akiba.managers.ConfigManager.KEY_SEPARATOR
import org.iotsplab.akiba.managers.ConfigManager.config
import org.iotsplab.akiba.managers.ConfigManager.mainConf
import org.iotsplab.akiba.managers.ConfigManager.mergeConfigs
import org.iotsplab.akiba.managers.ConfigManager.projectConf
import org.iotsplab.akiba.utils.LoggerFactory

object WorkspaceManager: Closeable {
    lateinit var logRootDir: Path
    lateinit var taskConfigPath: File

    /**
     * Expand a leading `~` (or `~/...`) in [path] to the current user's home
     * directory. This mirrors shell behaviour so config files written by the
     * Settings UI (which displays paths like `~/.akiba/logs/<username>`) work
     * correctly with [java.nio.file.Path] APIs.
     */
    fun expandUserHome(path: String?): String {
        if (path.isNullOrEmpty()) return ""
        val home = System.getProperty("user.home")
        return when {
            path == "~" -> home
            path.startsWith("~/") || path.startsWith("~\\") -> home + path.substring(1)
            else -> path
        }
    }

    /** Expand all path-like fields on the loaded config. Mutates in place. */
    private fun normalizePathFields() {
        mainConf.logsRoot = expandUserHome(mainConf.logsRoot).ifEmpty { mainConf.logsRoot }
        mainConf.workspaceRoot = expandUserHome(mainConf.workspaceRoot).ifEmpty { mainConf.workspaceRoot }
        mainConf.binariesRoot = expandUserHome(mainConf.binariesRoot)
        mainConf.importRoot = expandUserHome(mainConf.importRoot)
        projectConf.projectRoot = expandUserHome(projectConf.projectRoot)
    }

    /**
     * Public accessor for `::logRootDir.isInitialized`. Kotlin only allows the
     * `isInitialized` reference on a `lateinit` property to be queried from inside the
     * declaring class/object, so callers outside this object (e.g. `ServerCommand`, which
     * bootstraps a fallback log root because it bypasses [initWorkspace]) need this bridge.
     */
    val isLogRootDirInitialized: Boolean
        get() = ::logRootDir.isInitialized

    val globalLogger: Logger = LogManager.getRootLogger()

    private var proj: GhidraProject? = null
    val project: GhidraProject
        get() = proj!!
    val isProjectInitialized: Boolean
        get() = proj != null
    lateinit var projectName: String
    /**
     * True when [proj] currently represents a usable handle to the project
     * named in [projectName]. We can't clear a `lateinit` once it has been
     * set, so the flag is what makes [activeProjectName] return `null` after
     * [releaseActiveProject] runs (and what stops callers from picking up a
     * stale `projectName` from a previously closed project).
     */
    private var projectLoaded: Boolean = false
    private var activeProjectDirectory: Path? = null
    val activeProjectName: String?
        get() = if (projectLoaded) projectName else null

    /**
     * The project this process already has open, when it is the one asked for.
     *
     * Ghidra grants one handle per project per process, so a caller that opens the
     * project the agent is working in is refused outright. Returning the existing
     * handle is both the only way in and the honest answer: it is the same project.
     */
    fun attachedProject(name: String, directory: Path): GhidraProject? {
        if (!isProjectInitialized || !projectLoaded || projectName != name) return null
        val open = activeProjectDirectory
        if (open != null && open.toAbsolutePath().normalize() != directory.toAbsolutePath().normalize()) {
            return null
        }
        return proj
    }
    // Global language provider, we only need one
    lateinit var languageProvider: LanguageProvider

    // Directory saving all binaries in database
    lateinit var binaryPath: Path
    // Directory saving all binaries processed in database
    lateinit var processedBinaryPath: Path

    private val ghidraLogFile: File = File("configs/ghidra_log.xml")

    private fun defaultProjectName(): String {
        return "Analysis-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"))
    }

    /**
     * Initialize the workspace: pick the project name and root logger (restore
     * mode aware), load module JARs from `/process`, import MD5 checksums, then
     * create the log directories unless restoring, initialize Ghidra and the
     * language provider, and open or create the Ghidra project.
     *
     * Returns `false` on the first step that fails.
     */
    @OptIn(ExperimentalPathApi::class)
    fun initWorkspace(): Boolean {
        if (!initConfigs()) return false

        initRootLogger()

        initBinDirectories()

        if(!initDatabase()) return false

        if(!initGhidraProjectDir()) return false

        if(!initializeGhidra()) return false

        if(!initializeGhidraProject()) return false

        return true
    }

    fun initConfigs(): Boolean {
        Main.Mode.restore ?. let {
            // If we use restore mode, we need to get project name first
            // and then find the config according to the project name
            projectName = it

            // Expand `~/...` placeholders in path-like config fields so the
            // Settings UI can display friendly paths like `~/.akiba/logs/<user>`
            // while the rest of the codebase still receives absolute Paths.
            normalizePathFields()

            logRootDir = Path.of(mainConf.logsRoot, it)
            if (logRootDir.resolve("config.json").notExists()) {
                globalLogger.error("Failed to find config file")
                return false
            }

            taskConfigPath = logRootDir.toFile().resolve("config.json")

            globalLogger.info("Log directory: ${logRootDir.absolutePathString()}")

            if (taskConfigPath.exists()) {
                globalLogger.info("Main config path: ${taskConfigPath.absolutePath}")
                config = ConfigManager.loadGlobalConfig(taskConfigPath.absolutePath + KEY_SEPARATOR + "/main")
                mainConfigPath = taskConfigPath.absolutePath
            } else {
                globalLogger.info("Main config path: $mainConfigPath")
                config = ConfigManager.loadGlobalConfig()

                if (projectConf.overwriteLog && logRootDir.exists()) {
                    logRootDir.toFile().deleteRecursively()
                    logRootDir.createDirectories()
                }

                mergeConfigs(outputPath = taskConfigPath)
            }
            if (projectConf.mode == "fork" && projectConf.forkTo != projectName) {
                globalLogger.error("Unexpected error: fork target not equal to project name")
                return false
            } else if (projectConf.mode == "base" && projectConf.continueLog != projectName) {
                globalLogger.error("Unexpected error: project name not matched in config")
                return false
            }
            projectConf.mode = "new"
        } ?: run {
            // If we are not in restore mode, we need to initialize the config first
            // and then get the project name in the config
            globalLogger.info("Main config path: $mainConfigPath")
            config = ConfigManager.loadGlobalConfig()

            // Expand `~/...` placeholders so path-like config fields resolve to
            // absolute paths regardless of how the user authored the JSON.
            normalizePathFields()

            projectName =
                if (projectConf.mode == "fork") projectConf.forkTo ?: run {
                    globalLogger.error("Fork target not specified while in mode `fork`")
                    return false
                }
                else projectConf.name ?: defaultProjectName()

            if (projectConf.mode == "base") {
                projectConf.continueLog ?: run {
                    globalLogger.error("Continue log not specified while in mode `base`")
                    return false
                }
                logRootDir = Path.of(mainConf.logsRoot, projectConf.continueLog)
            } else
                logRootDir = Path.of(mainConf.logsRoot, projectName)

            taskConfigPath = logRootDir.toFile().resolve("config.json")
            globalLogger.info("Log directory: ${logRootDir.absolutePathString()}")
            if (projectConf.overwriteLog && logRootDir.exists()) {
                logRootDir.toFile().deleteRecursively()
                logRootDir.createDirectories()
            }
            mergeConfigs(outputPath = taskConfigPath)
        }

        logRootDir.resolve("main_config.txt").writeText(mainConfigPath)

        return true
    }

    fun initRootLogger() {
        val consoleLevel: Level = Level.getLevel(config.globalConsoleLogLevel)
        val fileLevel: Level = Level.getLevel(config.globalFileLogLevel)
        val logFile: Path = logRootDir.resolve("Root.log")

        val context = LogManager.getContext(false) as LoggerContext
        val conf = context.configuration

        // Clear old RootLogger
        val rootLogger = conf.rootLogger
        rootLogger.appenders.map { it.key }.forEach {
            rootLogger.removeAppender(it)
        }

        val fileLayout = PatternLayout.newBuilder()
            .withPattern(
                "%d %-5level [%t] %c{1.} - %msg%n"
            )
            .withConfiguration(conf)
            .build()
        val consoleLayout = PatternLayout.newBuilder()
            .withPattern(
                "%d " +
                "%highlight{%-5level}" +
                "{ERROR=Bright RED,WARN=Bright Yellow,INFO=Bright Green,DEBUG=Bright Cyan,TRACE=Bright White} " +
                "%style{[%t]}{bright,magenta} %style{%c{1.}.%M(%L)}{cyan}: %msg%n"
            )
            .withConfiguration(conf)
            .build()

        // Console Appender
        if (consoleLevel != Level.OFF) {
            val consoleFilter = ThresholdFilter.createFilter(
                consoleLevel,
                null,
                null
            )

            val consoleAppender = ConsoleAppender.newBuilder()
                .setName("Console")
                .setLayout(consoleLayout)
                .setFilter(consoleFilter)
                .setTarget(ConsoleAppender.Target.SYSTEM_OUT)
                .setConfiguration(conf)
                .build()

            consoleAppender.start()
            conf.addAppender(consoleAppender)
            rootLogger.addAppender(consoleAppender, null, null)
        }

        // File Appender
        if (fileLevel != Level.OFF) {
            logFile.toFile().parentFile?.mkdirs()

            val fileFilter = ThresholdFilter.createFilter(
                fileLevel,
                null,
                null
            )

            val fileAppender = FileAppender.newBuilder()
                .setName("File")
                .withFileName(logFile.absolutePathString())
                .withAppend(true)
                .setLayout(fileLayout)
                .setFilter(fileFilter)
                .setConfiguration(conf)
                .build()

            fileAppender.start()
            conf.addAppender(fileAppender)
            rootLogger.addAppender(fileAppender, null, null)
        }

        // Root logger level
        rootLogger.level = Level.ALL

        // apply changes
        context.updateLoggers()
    }

    /** Create the binary store if nothing has yet; safe to call repeatedly. */
    fun ensureBinDirectories() {
        if (!::binaryPath.isInitialized || !::processedBinaryPath.isInitialized) initBinDirectories()
    }

    fun initBinDirectories() {
        // Resolve binaries root: auto-compute from username/instance if not explicitly configured
        val resolvedRoot = if (mainConf.binariesRoot.isNotBlank()) {
            mainConf.binariesRoot
        } else {
            val instance = config.usingInstance ?: "default"
            "${System.getProperty("user.home")}/.akiba/binaries/$instance"
        }
        // Store the resolved root back so other code can use it consistently
        mainConf.binariesRoot = resolvedRoot
        binaryPath = Path.of(resolvedRoot).resolve("original")
        processedBinaryPath = Path.of(resolvedRoot).resolve("processed")
        binaryPath.createDirectories()
        processedBinaryPath.createDirectories()

        mainConf.importRoot ?:run {
            mainConf.importRoot = mainConf.binariesRoot
        }
    }

    fun initDatabase(): Boolean {
        val sqlSource = config.sqlSource
        val dbClient = DatabaseClient(sqlSource.serverIP, sqlSource.serverPort)
        DatabaseClient.global = dbClient   // CLI mode: store global reference

        if (!dbClient.testConnection()) {
            globalLogger.error("Database error, failed to initialize")
            return false
        }

        return runBlocking {
            config.username ?: run {
                globalLogger.error("User name not specified")
                return@runBlocking false
            }
            config.password ?: run {
                globalLogger.error("Password not specified")
                return@runBlocking false
            }
            config.usingInstance ?: run {
                globalLogger.error("Instance name not specified")
            }
            try {
                dbClient.login(config.username!!, config.password!!)

                dbClient.connectToInstance(config.usingInstance!!)
            } catch (e: Exception) {
                globalLogger.error("Failed to login to database: ${e.message}")
                return@runBlocking false
            }
            return@runBlocking true
        }
    }

    fun initGhidraProjectDir(): Boolean {
        // Create directory to save ghidra project. `createDirectories` (not
        // `createDirectory`): a chat session created without a binary has no
        // pre-made <projectRoot>/<user> tree, so the parent must be created too.
        if (!Files.exists(Path.of(projectConf.projectRoot))) {
            try {
                Files.createDirectories(Path.of(projectConf.projectRoot))
            } catch (_: IOException) {
                globalLogger.error("Failed to create ghidra project directory")
                return false
            }
        }
        return true
    }

    fun initializeGhidra(): Boolean {
        // Initialize the ghidra application
        if (!Application.isInitialized()) {
            val appConfig: ApplicationConfiguration = HeadlessGhidraApplicationConfiguration()
            appConfig.isInitializeLogging = false
            try {
                Application.initializeApplication(GhidraJarApplicationLayout(), appConfig)
                Application.initializeLogging(ghidraLogFile, ghidraLogFile)
            } catch (_: IOException) {
                globalLogger.error("Failed to initialize Ghidra application")
                return false
            }
        }

        // Initialize language provider
        try {
            languageProvider = SleighLanguageProvider.getSleighLanguageProvider()
        } catch (_: Exception) {
            globalLogger.error("Failed to build ghidra language provider for ${mainConf.processor}")
            return false
        }

        return true
    }

    fun listGhidraProjects(projectDirectory: Path): List<String> {
        val root = normalizeInteractiveProjectDirectory(projectDirectory)
        if (!Files.isDirectory(root)) return emptyList()
        return Files.list(root).use { stream ->
            stream
                .filter { it.isRegularFile() && it.fileName.toString().endsWith(".gpr") }
                .map { it.fileName.toString().removeSuffix(".gpr") }
                .sorted()
                .toList()
        }
    }

    fun openOrCreateInteractiveProject(name: String, createNew: Boolean, projectDirectory: Path): GhidraProject {
        requireValidProjectName(name)
        if (!initializeGhidra()) error("Failed to initialize Ghidra")
        if (!initGhidraProjectDir()) error("Failed to initialize Ghidra project directory")

        val root = normalizeInteractiveProjectDirectory(projectDirectory)
        Files.createDirectories(root)
        val grpFile = root.resolve("$name.gpr")
        val repFile = root.resolve("$name.rep")

        if (activeProjectName == name && activeProjectDirectory == root && proj != null) return proj!!
        proj?.close()

        proj = if (createNew) {
            if (grpFile.exists() || repFile.exists()) {
                throw IllegalArgumentException("Ghidra project '$name' already exists in '${root.fileName}'; choose 'Use existing project' or a different name")
            }
            GhidraProject.createProject(root.toString(), name, false)
        } else {
            if (grpFile.exists() && repFile.isDirectory()) {
                GhidraProject.openProject(root.toString(), name)
            } else {
                GhidraProject.createProject(root.toString(), name, false)
            }
        }
        projectName = name
        projectLoaded = true
        activeProjectDirectory = root
        return proj!!
    }

    /**
     * Release the singleton [GhidraProject] handle, the inverse of
     * [openOrCreateInteractiveProject] / [initializeGhidraProject].
     *
     * akiba_server is long-lived but tasks run in **child** processes that open
     * the same on-disk `<name>.rep/`; holding the project here would keep
     * Ghidra's `.ulock` and make every child fail with `FileInUseException`, so
     * whoever opened it must release it in `finally`.
     *
     * Safe when nothing is loaded (`false`, no-op); never throws — close errors
     * are logged at WARN and the state is still reset.
     */
    /** Consumer that owns a program opened outside GhidraProject's batch transaction. */
    private var directConsumer: Any? = null

    /**
     * Opens a program straight from its DomainFile, not through [GhidraProject].
     *
     * GhidraProject keeps one "Batch Processing" transaction open for as long as it holds
     * the program. Everything done inside it nests, so nothing is individually undoable and
     * the undo manager stays empty — the GUI avoids this by opening the file itself.
     */
    fun openProgramDirect(folderPath: String, name: String): ghidra.program.model.listing.Program? {
        val project = proj ?: return null
        val folder = project.getProjectData().getFolder(folderPath.ifEmpty { "/" }) ?: return null
        val file = folder.getFile(name) ?: return null
        val consumer = Any()
        val program = file.getDomainObject(
            consumer, false, false, ghidra.util.task.ConsoleTaskMonitor()
        ) as? ghidra.program.model.listing.Program ?: return null
        directConsumer = consumer
        return program
    }

    /** Releases a program opened by [openProgramDirect]. */
    fun releaseProgramDirect(program: ghidra.program.model.listing.Program?) {
        val consumer = directConsumer ?: return
        directConsumer = null
        if (program == null) return
        runCatching { program.release(consumer) }
            .onFailure { globalLogger.warn("Could not release '{}': {}", program.name, it.message) }
    }

    /**
     * Writes a changed program back to the project file.
     *
     * Ghidra keeps edits in memory and drops them when the project closes unsaved, so a
     * turn that analysed a program would hand the next turn the original bytes. Returns
     * true when there was nothing to write or the write succeeded.
     */
    fun saveProgram(program: ghidra.program.model.listing.Program?): Boolean {
        if (program == null || !program.isChanged()) return true
        val current = proj ?: run {
            globalLogger.warn("Could not save '{}': no project is open", program.name)
            return false
        }
        return try {
            // A direct-opened program is not GhidraProject's to save; its DomainFile is.
            val file = if (directConsumer != null) program.getDomainFile() else null
            if (file != null) {
                file.save(ghidra.util.task.ConsoleTaskMonitor())
            } else {
                current.save(program)
            }
            globalLogger.info("Saved program '{}' after changes", program.name)
            true
        } catch (e: Exception) {
            globalLogger.warn("Could not save program '{}': {}", program.name, e.message)
            false
        }
    }

    fun releaseActiveProject(): Boolean {
        val current = proj ?: run {
            projectLoaded = false
            activeProjectDirectory = null
            return false
        }
        return try {
            current.close()
            proj = null
            projectLoaded = false
            activeProjectDirectory = null
            globalLogger.info("Released active Ghidra project '${projectName}' (was holding .ulock)")
            true
        } catch (e: Exception) {
            // Reset the loaded flag regardless of close outcome so a stale
            // broken handle doesn't keep blocking child-process workflows.
            proj = null
            projectLoaded = false
            activeProjectDirectory = null
            globalLogger.warn("releaseActiveProject: close() threw for project '${projectName}': ${e.message}", e)
            false
        }
    }

    fun ensureProgramForBinary(dbClient: DatabaseClient, binaryId: Int): ghidra.program.model.listing.Program? {
        if (!::binaryPath.isInitialized || !::processedBinaryPath.isInitialized) initBinDirectories()
        val metadata = dbClient.getMetadata(binaryId.toLong())
        // Import no longer identifies architecture, so a fresh binary has none.
        // Saying so beats opening a program in a guessed language.
        if (metadata.arch.isNullOrBlank()) {
            throw IllegalStateException(
                "Binary #$binaryId has no architecture yet. Run the `identify_architecture` " +
                    "tool (module org.iotsplab.akiba.process.AkibaArch) before analysing it."
            )
        }
        val path = processedBinaryPath.resolve("$binaryId.bin").let {
            if (it.exists()) it else binaryPath.resolve("$binaryId.bin")
        }
        if (!path.exists()) return null

        val expectedName = "$binaryId-${path.fileName}"
        project.projectData.rootFolder.files.firstOrNull { it.name == expectedName || it.name.startsWith("$binaryId-") }
            ?.let { return project.openProgram("/", it.name, false) }

        val program = ProgramManager.loadProgram(path, project) ?: return null
        val txId = program.startTransaction("agent-session-import")
        try {
            program.name = expectedName
        } finally {
            program.endTransaction(txId, true)
        }
        try {
            ProgramManager.autoAnalyzeInTimeout(program, mainConf.autoAnalysisTimeout)
        } catch (e: Exception) {
            // Analysis is best-effort here; the import itself is not.
            globalLogger.warn("auto analysis of '{}' did not finish: {}", program.name, e.message)
        }
        try {
            project.saveAs(program, "/", program.name, true)
        } catch (e: Exception) {
            globalLogger.error("could not save imported program '{}': {}", program.name, e.message, e)
            runCatching { project.close(program) }
            return null
        }
        return program
    }

    private fun normalizeInteractiveProjectDirectory(projectDirectory: Path): Path {
        val base = Path.of(projectConf.projectRoot).toAbsolutePath().normalize()
        val root = if (projectDirectory.isAbsolute) {
            projectDirectory.toAbsolutePath().normalize()
        } else {
            base.resolve(projectDirectory).normalize()
        }
        require(root.startsWith(base)) {
            "Ghidra project directory must stay under configured project root"
        }
        return root
    }

    private fun requireValidProjectName(name: String) {
        require(Regex("^[A-Za-z0-9._-]{1,64}$").matches(name)) {
            "Invalid project name. Use 1-64 characters: letters, digits, dot, underscore or hyphen"
        }
        require(!name.contains("..")) { "Invalid project name" }
    }

    @OptIn(ExperimentalPathApi::class)
    fun initializeGhidraProject(): Boolean {
        // Create a Ghidra project / Use an existing Ghidra project
        try {
            val grpFile = Path.of(projectConf.projectRoot, "${projectConf.name}.gpr")
            val repFile = grpFile.parent.resolve(grpFile.name.removeSuffix("gpr") + "rep")
            when (projectConf.mode) {
                "fork" -> {
                    // Check source project
                    if (grpFile.notExists() || !grpFile.isRegularFile() || !repFile.isDirectory()) {
                        globalLogger.error("Unable to fork project: source project not found")
                        return false
                    }
                    // Check target project
                    val forkGrpFile = projectConf.forkTo ?. let {
                        if (it.startsWith("/")) Path.of(it)
                        else Path.of(projectConf.projectRoot, "$it.gpr")
                    } ?: Path.of(projectConf.projectRoot, "${defaultProjectName()}.gpr")
                    val forkRepFile = forkGrpFile.parent.resolve(
                        forkGrpFile.name.removeSuffix("gpr") + "rep")
                    if (forkGrpFile.exists()) {
                        globalLogger.error("Unable to fork project: fork target already exists")
                        return false
                    }
                    // Copy project
                    globalLogger.info("Copying project file...")

                    if (projectConf.overwriteProject) {
                        if (forkGrpFile.exists())
                            forkGrpFile.deleteExisting()
                        if (forkRepFile.exists())
                            forkRepFile.deleteRecursively()
                        val lockFile = Path.of(
                            forkGrpFile.absolutePathString().removeSuffix(".gpr") + ".lock")
                        if (lockFile.exists())
                            lockFile.deleteExisting()
                        val lockFile2 = Path.of(lockFile.absolutePathString() + "~")
                        if (lockFile2.exists())
                            lockFile2.deleteExisting()
                    }

                    grpFile.copyTo(forkGrpFile)
                    repFile.copyToRecursively(forkRepFile, followLinks = true, overwrite = true)
                    globalLogger.info("Project file forked.")
                    // Open project
                    proj = GhidraProject.openProject(grpFile.parent.absolutePathString(), projectName)
                }
                "base" -> {
                    // Check source project
                    if (grpFile.notExists() || !grpFile.isRegularFile() || !repFile.isDirectory()) {
                        globalLogger.error("Unable to find base project: not found")
                        return false
                    }
                    // Open project
                    proj = GhidraProject.openProject(grpFile.parent.absolutePathString(), projectName)
                    // Determine log directory
                    projectConf.continueLog ?. let {
                        logRootDir = logRootDir.parent.resolve(it)
                    } ?: run {
                        globalLogger.error("Log directory not specified in base mode")
                        return false
                    }
                }
                "new" -> {
                    proj = if (grpFile.exists()) {
                        try {
                            GhidraProject.openProject(grpFile.parent.absolutePathString(), projectName)
                        } catch (_: Exception) {
                            // This project may be temporary, so we may need to create a new project
                            GhidraProject.createProject(
                                Path.of(projectConf.projectRoot).toAbsolutePath().toString(),
                                projectName, !projectConf.saveProject
                            )
                        }
                    } else {
                        GhidraProject.createProject(
                            Path.of(projectConf.projectRoot).toAbsolutePath().toString(),
                            projectName, !projectConf.saveProject
                        )
                    }
                }
                else -> {
                    globalLogger.error("Invalid ghidra project mode: ${projectConf.mode}," +
                            " it must be one of: fork, base, new")
                    return false
                }
            }
            // Mirror openOrCreateInteractiveProject: mark the singleton as
            // loaded so `activeProjectName` reports the project we just opened
            // (and so the release path will be a no-op until a future caller
            // explicitly tears it down).
            projectLoaded = true
        } catch (e: IOException) {
            globalLogger.error("Failed to init Ghidra project: ${e.message}")
            return false
        }

        return true
    }

    override fun close() {
        proj ?. close()
    }
}