package org.iotsplab.akiba.module

import com.fasterxml.jackson.databind.JsonDeserializer
import com.fasterxml.jackson.databind.JsonSerializer
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.module.SimpleModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import ghidra.program.model.lang.Language
import ghidra.program.model.listing.Program
import ghidra.util.exception.CancelledException
import ghidra.util.task.TaskMonitorAdapter
import ghidra.util.task.TimeoutTaskMonitor
import io.ktor.http.HttpStatusCode
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.*
import java.util.concurrent.TimeUnit
import java.util.jar.JarFile
import kotlin.coroutines.Continuation
import kotlin.coroutines.coroutineContext
import kotlin.io.path.absolutePathString
import kotlin.io.path.notExists
import kotlin.reflect.KClass
import kotlin.reflect.KFunction
import kotlin.reflect.full.findAnnotation
import kotlin.reflect.full.primaryConstructor
import kotlin.system.exitProcess
import kotlin.system.measureTimeMillis
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.apache.logging.log4j.Level
import org.apache.logging.log4j.LogManager
import org.apache.logging.log4j.Logger
import org.apache.logging.log4j.core.LoggerContext
import org.apache.logging.log4j.core.appender.ConsoleAppender
import org.apache.logging.log4j.core.appender.FileAppender
import org.apache.logging.log4j.core.config.LoggerConfig
import org.apache.logging.log4j.core.layout.PatternLayout
import org.iotsplab.akiba.data.database.DatabaseClient
import org.iotsplab.akiba.llm.agent.stream.StreamingChunkPusher
import org.iotsplab.akiba.managers.BinaryMetadata
import org.iotsplab.akiba.managers.ConfigManager
import org.iotsplab.akiba.managers.ConfigManager.KEY_SEPARATOR
import org.iotsplab.akiba.managers.ConfigManager.mainConf
import org.iotsplab.akiba.managers.ConfigManager.parseModuleConfig
import org.iotsplab.akiba.managers.ImportManager
import org.iotsplab.akiba.managers.WorkspaceManager
import org.iotsplab.akiba.managers.WorkspacePaths
import org.iotsplab.akiba.utils.*
import org.iotsplab.akiba.utils.CoroutineTaskMonitor
import org.iotsplab.akiba.utils.CoroutineTaskMonitor.Companion.asCoroutineAware

private fun describeModuleThrowable(t: Throwable): String {
    var root = t
    val seen = HashSet<Throwable>()
    while (root.cause != null && root.cause !in seen) {
        seen.add(root)
        root = root.cause!!
    }
    val message = root.message?.takeIf { it.isNotBlank() }
        ?: t.message?.takeIf { it.isNotBlank() }
    return if (message != null) "${root.javaClass.simpleName}: $message" else root.javaClass.name
}

private fun moduleTracebackOf(t: Throwable): String {
    val sw = StringWriter()
    t.printStackTrace(PrintWriter(sw))
    return sw.toString()
}

/**
 * Abstract base for auto-processing modules: config loading, logging, process
 * start/timeout handling and result-table plumbing.
 *
 * `runtimeReport` mirrors this module's side effects ([updateData], [updateErr],
 * task timestamps and total execution time) into an in-memory map that a parent
 * invoking it via [callModule] can read without a database round-trip — see
 * [RuntimeReport]; top-level modules pass `null` and nothing is mirrored.
 * `skipDbWrite` keeps those writes in that report only, with no database access.
 */
abstract class AkibaModule (
    private val configPath: String? = null,
    private val defaultConfig: Any? = null,
    val id: Int = -1,
    var program: Program? = null,
    protected val properties: Map<String, String?> = mapOf(),
    consoleLogLevel: Level = Level.INFO,
    fileLogLevel: Level = Level.INFO,
    tableName: String? = null,
    private var runtimeReport: RuntimeReport? = null,
    var skipDbWrite: Boolean = false,
    val dbClient: DatabaseClient = DatabaseClient.global
        ?: error("DatabaseClient.global not initialized. In CLI mode this is set by WorkspaceManager.initDatabase(); in server mode pass a per-request instance explicitly."),
) : AutoCloseable {
    val logDir: Path = WorkspaceManager.logRootDir.resolve(id.toString())
    var logger: Logger = initLogger(logDir, consoleLogLevel, fileLogLevel)
    private val hasTable: Boolean = this::class.annotations.none { it is DoNotCreateTable }
    internal val hasResultTable: Boolean
        get() = hasTable
    protected var config: Any? = null
    private var loggerConfig: LoggerConfig? = null
    // failureSign is used to skip all latter tasks. If it is true, then all latter tasks will be skipped.
    var failureSign: Int = SUCCESS

    /**
     * Binary id a nested module should use when none is passed explicitly.
     * Conversation modules know their opened program's id from the session even while
     * this module itself was constructed with the default `-1`.
     */
    open val resolvedBinaryId: Int
        get() = id

    /** What [result] answered just before the module closed, if it got that far. */
    private var sealedResult: Map<String, Any?>? = null
    private var resultSealed: Boolean = false

    /**
     * Read-only view of this module's [RuntimeReport], if one was supplied at
     * construction time (typically by [callModule]); `null` for top-level
     * modules launched directly by `ProcedureManager`, which have no parent.
     *
     * Reading it *before* `startProcess` returns is supported, but the map is
     * still being filled in, so the parent should consume it only after the
     * [callModule] coroutine has resumed. See [RuntimeReport] for the schema.
     */
    val runtimeReportView: Map<String, Any?>?
        get() = runtimeReport?.view

    protected val dbTableName: String =
        tableName ?: "${pascalToSnake(this.javaClass.simpleName)}_results"
    protected val allDefinedDbColumns: Map<String, String> = this.javaClass.kotlin.annotations
        .filterIsInstance<WithTableColumn>()
        .associate{ it.name to it.type }

    val configClass: KClass<*>?
        get() = this::class.findAnnotation<WithConfigClass>() ?.clazz

    // Lazy on purpose: `id` may be injected via reflection AFTER construction
    // (dynamically-compiled scripts use the no-arg constructor, where id is
    // still the -1 default), so eagerly built paths would stay at `-1.bin` —
    // see ScriptClassLoader.instantiateScript.
    /**
     * The stored binary this module works on: `<binariesRoot>/original/<id>.bin`.
     *
     * Read-only by contract. Importing keeps one canonical copy, and it is the file the
     * whole database points at — a module that writes to it corrupts every later run of
     * every module on that binary. A module that needs different bytes copies them into
     * its own [workspaceDir] first.
     *
     * Nothing was ever stored for a program that was opened without being imported, so
     * that case is refused here, with the reason, instead of failing on a missing path.
     */
    val usingFile: File by lazy {
        check(id > 0) {
            "${this.javaClass.simpleName} needs the stored binary of its target, but " +
                "'${program?.name}' was opened without being imported"
        }
        File("${mainConf.binariesRoot}/original/$id.bin")
    }

    // ============================================================
    //  Module workspace — persistent file storage for modules
    // ============================================================

    /**
     * Per-module workspace directory, created lazily on first access:
     * `<workspaceRoot>/<projectName>/<id>/<ModuleClassName>/` (the root
     * defaults to `~/.akiba/workspace`, overridable via `general.workspaceRoot`).
     *
     * Modules persist intermediate results, downloads, temp scripts and shell
     * output here. A read-only copy of the binary sits one level up at
     * `<workspaceRoot>/<projectName>/<id>/binary` and is linked into this
     * workspace as `binary`, so scripts can use `./binary` without risking the
     * original file in `binariesRoot`.
     */
    /**
     * The directory this program owns, shared by every module run against it:
     * `<workspaceRoot>/<project>/programs/<path inside Ghidra>/`.
     *
     * Bringing a file into Akiba is what makes an id; a program's identity for the filesystem is
     * its path, which is also what a person would look for.
     */
    val programWorkspaceRoot: Path
        get() {
            val projectName = WorkspaceManager.projectName ?: "default"
            val programPath = program?.domainFile?.pathname ?: "/${program?.name ?: "program"}"
            return WorkspacePaths.programRoot(mainConf.workspaceRoot, projectName, programPath)
        }

    /**
     * The root this module's output hangs under.
     *
     * A script runs a module against a program, so the program's directory is the root. A
     * conversation owns its own directory, so it overrides this and takes its files with it when
     * it moves to another program.
     */
    open val workspaceScopeRoot: Path
        get() = programWorkspaceRoot

    /**
     * Per-module workspace directory, created lazily on first access.
     *
     * A copy of the binary sits at the program root and is linked in as `binary`, so scripts can
     * use `./binary` without touching the file in `binariesRoot`.
     */
    /**
     * Whether each run gets its own directory.
     *
     * A script run may overwrite what the previous one produced; a conversation must not, because
     * two answers that cite "the output file" would point at the same place.
     */
    open val workspaceOutputIsTimestamped: Boolean
        get() = false

    /**
     * Whether this module *is* the scope rather than a tool inside it.
     *
     * A conversation's own directory is its workspace; timestamping it would move the agent's
     * files out from under it on every start.
     */
    open val workspaceIsScopeRoot: Boolean
        get() = false

    // A resident agent worker reuses one module instance across turns, sessions and programs,
    // so the workspace cannot be cached blindly: the first session to touch it would otherwise
    // keep pointing at a directory that later turns (or a deleted session) no longer own.
    private var moduleDirCache: Pair<Path, Path>? = null

    val workspaceDir: Path
        get() {
            val scope = workspaceScopeRoot
            val dir = if (workspaceIsScopeRoot) scope else synchronized(this) {
                val cached = moduleDirCache
                if (cached != null && cached.first == scope) cached.second
                else {
                    val stamp = java.time.LocalDateTime.now()
                        .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
                    val created = WorkspacePaths.moduleOutput(
                        scope, this.javaClass.simpleName, workspaceOutputIsTimestamped, stamp,
                    )
                    moduleDirCache = scope to created
                    created
                }
            }
            if (!Files.exists(dir)) Files.createDirectories(dir)
            provisionBinaryLink(dir)
            return dir
        }

    /** Copy the binary once per program and expose it inside [dir] as `binary`. */
    private fun provisionBinaryLink(dir: Path) {
        // A conversation runs in its own session workspace; expose the current program's
        // shared workspace beside the binary so modules can hand package outputs back to it.
        if (program != null && workspaceScopeRoot.normalize() != programWorkspaceRoot.normalize()) {
            if (!WorkspacePaths.ensureProgramWorkspaceLink(workspaceScopeRoot, programWorkspaceRoot)) {
                logger.warn("workspace: could not link the program workspace into ${workspaceScopeRoot.fileName}")
            }
        }
        if (id <= 0) return
        try {
            val binaryCopy = programWorkspaceRoot.resolve("binary")
            val sourceFile = usingFile
            if (sourceFile.exists() && !Files.exists(binaryCopy)) {
                Files.createDirectories(binaryCopy.parent)
                sourceFile.copyTo(binaryCopy.toFile())
            }
            if (workspaceScopeRoot != programWorkspaceRoot) {
                val scopeLink = workspaceScopeRoot.resolve("binary")
                if (!Files.exists(scopeLink)) {
                    Files.createDirectories(workspaceScopeRoot)
                    try {
                        Files.createSymbolicLink(scopeLink, binaryCopy)
                    } catch (_: java.nio.file.FileSystemException) {
                        if (!Files.exists(scopeLink)) sourceFile.copyTo(scopeLink.toFile())
                    }
                }
            }
            val link = dir.resolve("binary")
            if (Files.exists(binaryCopy) && !Files.exists(link)) {
                try {
                    Files.createSymbolicLink(link, binaryCopy)
                } catch (_: java.nio.file.FileSystemException) {
                    // Some filesystems / containers refuse symlinks; a copy is just as correct.
                    if (!Files.exists(link)) sourceFile.copyTo(link.toFile())
                }
            }
        } catch (e: Exception) {
            // Best effort: the workspace still works without the link.
            logger.warn("workspace: could not link the binary into ${dir.fileName}: ${e.message}")
        }
    }

    /**
     * Resolve a file path within this module's workspace directory.
     *
     * ```kotlin
     * val output = resolveWorkspacePath("result.json")
     * output.writeText(jsonString)
     * ```
     *
     * @param relativePath Relative path within the workspace dir.
     * @return Absolute [Path] to the file (parent dirs are created).
     */
    fun resolveWorkspacePath(relativePath: String): Path {
        val resolved = workspaceDir.resolve(relativePath)
        val parent = resolved.parent
        if (parent != null && !Files.exists(parent)) {
            Files.createDirectories(parent)
        }
        return resolved
    }

    /**
     * Write text content to a file in this module's workspace.
     *
     * @param relativePath Relative path within the workspace dir.
     * @param content      Text content to write.
     * @return The absolute [Path] of the written file.
     */
    fun writeWorkspaceFile(relativePath: String, content: String): Path {
        val target = resolveWorkspacePath(relativePath)
        Files.writeString(target, content)
        return target
    }

    /**
     * Read text content from a file in this module's workspace.
     *
     * @param relativePath Relative path within the workspace dir.
     * @return File content as [String], or null if the file does not exist.
     */
    fun readWorkspaceFile(relativePath: String): String? {
        val target = workspaceDir.resolve(relativePath)
        return if (Files.exists(target)) Files.readString(target) else null
    }

    /**
     * List files in this module's workspace directory (non-recursive).
     *
     * @param subdirectory Optional subdirectory within the workspace.
     * @return List of file names, or empty if directory does not exist.
     */
    fun listWorkspaceFiles(subdirectory: String? = null): List<String> {
        val dir = if (subdirectory != null) workspaceDir.resolve(subdirectory) else workspaceDir
        if (!Files.exists(dir) || !Files.isDirectory(dir)) return emptyList()
        return Files.list(dir).use { stream ->
            stream.map { it.fileName.toString() }.toList()
        }
    }

    /**
     * Resolve the Ghidra [Program] for a given binary [targetId].
     *
     * Programs in the project root are named `"<id>-<name>"`, but
     * `<name>` differs by import path: pipeline-imported binaries use
     * `"<id>-<id>.bin"` (see `ProgramManager`), while module imports
     * via [importFile] keep the ORIGINAL file name (e.g.
     * `"13-libnotecore.so"`, see `ImportManager.importSingleFile`).
     * Reconstructing the full name from the stored `.bin` file is
     * therefore unreliable — instead we scan the project root for the
     * `"<id>-"` prefix (same convention as the restore-mode lookup in
     * `ProgramManager`).  If no program matches, `null` is returned.
     *
     * @param targetId The binary ID whose program should be opened.
     * @return The resolved [Program], or `null` if not found.
     */
    fun getProgram(targetId: Int): Program? {
        val project = WorkspaceManager.project
        val programName = try {
            project.projectData.rootFolder.files.firstOrNull {
                it.name.startsWith("$targetId-")
            }?.name
        } catch (_: Exception) {
            null
        } ?: return null
        return try {
            project.openProgram("/", programName, false)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Opens another program of the current project by its project-relative path.
     *
     * Tools such as `script_library` and `run_script` normally see the conversation's
     * current program. A firmware analysis often has the outer image as that program
     * while the interesting components are imported siblings (`2-httpd`, `11-dns_ping`,
     * ...); this lets existing scripts target one of those siblings without switching the
     * conversation's program or compiling a one-off module.
     */
    fun getProgramByPath(programPath: String): Program? {
        val normalized = programPath.trim().trim('/')
        if (normalized.isEmpty()) return null
        val folder = normalized.substringBeforeLast('/', "")
        // GhidraProject.openProgram expects a folder pathname rooted at "/", e.g.
        // "/" for the project root and "/asus-rt-ax57go" for a subfolder. Passing
        // the bare folder name (no leading slash) made every nested program look
        // missing even though manage_program list/status resolved its path.
        val folderPath = if (folder.isEmpty()) "/" else "/$folder"
        val name = normalized.substringAfterLast('/')
        if (name.isEmpty()) return null
        return try {
            WorkspaceManager.project.openProgram(folderPath, name, false)
        } catch (_: Exception) {
            null
        }
    }

    lateinit var taskGlobalMonitor: CoroutineTaskMonitor

    /**
     * Initializes the logger and attempts to load the configuration if a configuration path and class are provided.
     */
    init {
        // Initialize config
        try {
            configClass ?. let {
                config = if (configPath != null && configClass != null) {
                    val confPathAndKey = if (configPath.startsWith(KEY_SEPARATOR.repeat(2))) {
                        ConfigManager.mainConfigFile.path + KEY_SEPARATOR + configPath.substring(2)
                    } else configPath

                    parseModuleConfig(confPathAndKey, getDeserializerMapper(this::class), it.java)
                } else
                    defaultConfig
            }
        } catch (e: Exception) {
            logger.error("Failed to load config file $configPath")
            logger.error(e.message)
            e.printStackTrace()
            exitProcess(1)
        }
    }

    protected suspend fun callTaskAPI(function: KFunction<*>, vararg args: Any?): Any? {
        return if (function.isSuspend)
            coroutineContext[ModuleContext]!!.call(function, *args,
                Continuation<Any?>(coroutineContext[ModuleContext.Key]!!) { result ->
                    result.getOrThrow()
                }
            )
        else
            coroutineContext[ModuleContext.Key]!!.call(function, *args)
    }

    @Throws(NoSuchElementException::class)
    open suspend fun getTaskData(key: String?): Any? {
        return if (key == null)
            coroutineContext[ModuleContext.Key]!!.data
        else
            coroutineContext[ModuleContext.Key]!!.data.getValue(key)
    }

    open suspend fun setTaskData(key: String, value: Any?) {
        coroutineContext[ModuleContext.Key]!!.data[key] = value
    }

    open suspend fun getMetadata(): BinaryMetadata {
        return coroutineContext[ModuleContext.Key]!!.metadata
    }

    /**
     * Override the config object that was loaded during construction: the
     * constructor only reads from disk ([configPath] / [parseModuleConfig]) or
     * from the [defaultConfig] fallback, while a caller invoking this module via
     * [callModule] usually has an in-memory object to hand over.
     *
     * The value must be `null` or an instance of the module's [WithConfigClass]
     * type; without that annotation the call only logs. Calling this after
     * `startProcess` has begun is unsupported.
     *
     * @param newConfig The replacement config. Pass `null` to clear the config.
     * @throws IllegalArgumentException If [newConfig] is not assignable to the module's declared
     *                                  config class.
     */
    @Throws(IllegalArgumentException::class)
    open fun replaceConfig(newConfig: Any?) {
        val declared = configClass
        if (declared == null) {
            logger.debug("replaceConfig() ignored: module has no @WithConfigClass")
            return
        }
        if (newConfig != null) {
            require(declared.java.isInstance(newConfig)) {
                "replaceConfig: provided config is of type ${newConfig.javaClass.name}, " +
                "but module ${this.javaClass.simpleName} declares config class " +
                "${declared.qualifiedName}"
            }
        }
        config = newConfig
    }

    /**
     * Install (or replace) the [RuntimeReport] that mirrors this module's runtime
     * side-effects for the parent module.
     *
     * This is called by [callModule] right after constructing the child instance, so that a
     * subclass which does not (yet) thread the `runtimeReport` constructor parameter
     * through to `super(...)` still gets the mirroring for free. It is **not** intended for
     * end-user code; modules should declare a `runtimeReport` constructor parameter and
     * forward it to `super(...)` instead, which is more explicit.
     *
     * Calling this after `startProcess` has already completed is supported but pointless —
     * the side-effects worth mirroring have already happened.
     */
    internal fun installRuntimeReport(report: RuntimeReport?) {
        this.runtimeReport = report
    }

    /**
     * Dynamically invoke another module on the binary currently under analysis
     * (or on an arbitrary binary id, if [targetId] is supplied) — unlike the
     * static `config.tasks` list, which is resolved before any analysis starts.
     *
     * The child shares this module's coroutine context, including the
     * [ModuleContext] that holds the per-binary task data and the registered
     * task APIs, so data exchange via [setTaskData] / [getTaskData] keeps
     * working.
     *
     * Its lifecycle runs fully here: it is constructed, [startProcess] is
     * invoked (subject to [timeout]), and the instance is closed unless it is
     * annotated [NoNeedToClose]; its task interfaces are registered into the
     * current [ModuleContext] via [ModuleContext.lookup] just as
     * `ProcedureManager.invokeProcedure` does, so this module can call its
     * `@TaskInterface` methods through [callTaskAPI] after the call returns.
     *
     * Configuration comes from the first non-null of [config] (in-memory object,
     * no disk I/O, installed via [replaceConfig]), [configJson] (parsed with the
     * child's own `@WithConfigDeserializer` via [getDeserializerMapper]) or
     * [configKey] (`<file>@<json-pointer>`, or `@@<json-pointer>` for a key in
     * the main config file). If all three are null the child is constructed with
     * no `configPath` and falls back to its constructor's default.
     *
     * @param mainClassName Fully-qualified class name of the [AkibaModule] subclass to invoke.
     *                      The corresponding jar must be present under `modules/`.
     * @param config        Optional in-memory config object. Highest priority. See above.
     * @param configJson    Optional JSON string. Second priority. See above.
     * @param configKey     Optional disk-file config-key path. Lowest priority. Same semantics
     *                      as `tasks[*].configKey` in the global config file.
     * @param targetId      Binary id the called module should operate on. Defaults to this
     *                      module's own [id], i.e. the binary currently under analysis.
     * @param timeout       Per-invocation timeout (seconds). 0 disables the runtime timeout.
     * @param consoleLogLevel Console log level for the spawned module.
     * @param fileLogLevel    File log level for the spawned module.
     * @param tableName     Optional override for the result table name.
     * @param skipDbWrite  When `true`, the child module's [updateData] / [updateErr] /
     *                     [clearErr] will only write to the in-memory [RuntimeReport] and skip
     *                     all database operations (table creation, locking, start/finish task,
     *                     data updates). Useful when the caller only needs the result through
     *                     [runtimeReportView] and does not want database side-effects.
     *                     Defaults to `false`.
     * @param moduleJar  Optional jar to load the module from instead of the installed
     *                   module library, e.g. a workspace build from `compile_module`.
     *                   Dependencies declared by the jar are resolved from installed modules.
     * @return The newly created [AkibaModule] instance after it has finished running. Inspect
     *         [AkibaModule.failureSign] to determine whether the call succeeded, and read
     *         [AkibaModule.runtimeReportView] to observe the child's runtime side-effects
     *         (data written via `updateData` / `updateErr`, plus the start / end timestamps
     *         and total execution time) without having to query the database.
     * @throws ClassNotFoundException   If [mainClassName] cannot be resolved as an [AkibaModule].
     * @throws IllegalArgumentException If [config] is of a type incompatible with the called
     *                                  module's declared config class.
     */
    @Throws(ClassNotFoundException::class, IllegalArgumentException::class, Exception::class)
    open suspend fun callModule(
        program: Program?,
        mainClassName: String,
        config: Any? = null,
        configJson: String? = null,
        configKey: String? = null,
        targetId: Int = this.resolvedBinaryId,
        timeout: Int = DEFAULT_TIMEOUT,
        consoleLogLevel: Level = Level.INFO,
        fileLogLevel: Level = Level.INFO,
        tableName: String? = null,
        skipDbWrite: Boolean = false,
        moduleJar: Path? = null,
    ): AkibaModule {
        val moduleCtx = coroutineContext[ModuleContext.Key]
            ?: createStandaloneModuleContext(targetId)

        // Resolve the target class. If it is not yet on the classpath, ProcedureArgumentsDeserializer
        // will locate the jar under modules/, rebuild the dynamic loader when needed,
        // and load all its dependencies. A workspace jar is loaded from its own file
        // instead, without installing it into the module library.
        val mainClass: Class<*> = if (moduleJar != null) {
            ProcedureArgumentsDeserializer.ensureModuleLoadedFromJar(moduleJar, mainClassName)
        } else {
            ProcedureArgumentsDeserializer.ensureModuleLoaded(mainClassName)
        }
        require(AkibaModule::class.java.isAssignableFrom(mainClass)) {
            "$mainClassName is not a subclass of AkibaModule"
        }

        @Suppress("UNCHECKED_CAST")
        val mainClassKClass = mainClass.kotlin as KClass<out AkibaModule>

        // Resolve in-memory config: object > JSON > disk-key.
        // We pre-validate `config` here (before constructing the instance) so a clear error
        // is raised on the parent's stack rather than after a successful but no-op construction.
        val resolvedInMemoryConfig: Any? = when {
            config != null -> {
                val declared = mainClassKClass.findAnnotation<WithConfigClass>()?.clazz
                require(declared != null) {
                    "Cannot pass `config` to $mainClassName: it has no @WithConfigClass"
                }
                require(declared.java.isInstance(config)) {
                    "config is of type ${config.javaClass.name}, but $mainClassName declares " +
                    "config class ${declared.qualifiedName}"
                }
                config
            }
            configJson != null -> {
                val declared = mainClassKClass.findAnnotation<WithConfigClass>()?.clazz
                require(declared != null) {
                    "Cannot pass `configJson` to $mainClassName: it has no @WithConfigClass"
                }
                getDeserializerMapper(mainClassKClass).readValue(configJson, declared.java)
            }
            else -> null
        }

        // Only forward `configKey` to the constructor when no in-memory config was provided.
        // Otherwise the constructor's disk-loading branch would run uselessly (and could fail
        // on a stale path) before we override the result via replaceConfig().
        val ctorConfigPath = if (resolvedInMemoryConfig == null) configKey else null

        // Create a fresh runtime report for the child. We pass it both via the constructor
        // arg map (in case the subclass forwards a `runtimeReport` parameter to super()) and
        // via installRuntimeReport() after construction (so the mirroring works even when the
        // subclass does not declare such a parameter — which is the common case).
        val childReport = RuntimeReport()

        val args = hashMapOf(
            "configPath" to ctorConfigPath,
            "id" to targetId,
            "program" to program,
            "consoleLogLevel" to consoleLogLevel,
            "fileLogLevel" to fileLogLevel,
            "tableName" to tableName,
            "runtimeReport" to childReport,
            "skipDbWrite" to skipDbWrite,
            "dbClient" to this.dbClient,
        )

        // Construct the instance the same way ProcedureManager does, but capture it here so we
        // can return it to the caller.
        val constructor = mainClass.kotlin.primaryConstructor
            ?: throw IllegalStateException("$mainClassName has no primary constructor")
        val instance = constructor.call(
            *constructor.parameters.map { args[it.name] }.toTypedArray()
        ) as AkibaModule

        // Apply in-memory config override now that the instance exists.
        if (resolvedInMemoryConfig != null)
            instance.replaceConfig(resolvedInMemoryConfig)

        instance.installRuntimeReport(childReport)
        // Modules written with the usual five-argument constructor do not take skipDbWrite as
        // a parameter, so `args[...]` never reached them and their updateData tried to write
        // into a table that was never locked ("Table ... is not locked"). Set it directly.
        instance.skipDbWrite = skipDbWrite
        if (!skipDbWrite && instance.hasResultTable) {
            try {
                dbClient.createModuleTable(instance.dbTableName, instance.allDefinedDbColumns)
            } catch (e: DatabaseClient.DatabaseDaemonException) {
                if (e.statusCode == HttpStatusCode.Conflict)
                    logger.debug("callModule: child table ${instance.dbTableName} already exists")
                else throw e
            }
            try {
                dbClient.tableLock(instance.dbTableName)
            } catch (e: DatabaseClient.DatabaseDaemonException) {
                if (e.statusCode == HttpStatusCode.Conflict)
                    logger.debug("callModule: child table ${instance.dbTableName} already locked")
                else throw e
            }
        }

        kotlinx.coroutines.withContext(coroutineContext + moduleCtx + ModuleLogContext(instance.logger)) {
            instance.startProcess(timeout)
        }

        // Register the called module's @TaskInterface methods into the current context so that
        // after this call returns, the parent module can callTaskAPI() into the spawned one.
        moduleCtx.lookup(instance)

        if (instance.javaClass.annotations.none { it is NoNeedToClose })
            instance.close()

        if (ExitCode.isFatal(instance.failureSign)) {
            logger.warn("callModule(${mainClassName}) finished with failureSign=" +
                "${instance.failureSign}")
        }

        return instance
    }

    /**
     * Build a ModuleContext for call sites that are not already running inside
     * ProgramManager's module coroutine (for example the interactive chat agent).
     */
    private fun createStandaloneModuleContext(targetId: Int): ModuleContext {
        val contextId = when {
            targetId >= 0 -> targetId
            id >= 0 -> id
            else -> null
        }
        // No id means the program was opened without being imported. It still knows its
        // own language and format, which is what a module needs from this context; the
        // missing id is what tells anything that writes to the database to stay away.
        val metadata = contextId
            ?.let { runCatching { dbClient.getMetadata(it.toLong()) }.getOrNull() }
            ?: BinaryMetadata.of(requireNotNull(program) {
                "run_module needs a program or an explicit targetId"
            })
        return ModuleContext(metadata)
    }

    /**
     * Import a new binary file at runtime and register it in the database — the
     * runtime counterpart of the static import config consumed by
     * `ImportManager`, for modules that discover or generate extra binaries
     * while analyzing another file (e.g. unpacked payloads, embedded firmware).
     *
     * Provenance is recorded (`source_id` = this module's [id], `source_module` =
     * its simple class name), and the file is copied to
     * `<binariesRoot>/original/<newId>.bin` (plus `processed/` when preprocessing
     * applies) just like a top-level import, so the returned id can be fed back
     * to [callModule].
     *
     * @param path Absolute path to the file to import.
     * @param arch Optional language hint. If null, Ghidra format auto-detection is attempted
     *             first, then language guessing falls back if that fails.
     * @return The id assigned to the newly registered binary. The returned value is suitable
     *         for use as [callModule]'s `targetId` parameter.
     * @throws IllegalArgumentException If [path] does not point to an existing regular file.
     * @throws ImportManager.DuplicateChecksumException If a binary with the same MD5 checksum
     *         is already registered (the file is *not* re-imported in this case).
     */
    @Throws(
        IllegalArgumentException::class,
        ImportManager.DuplicateChecksumException::class,
    )
    open fun importFile(path: Path, arch: Language? = null): Int {
        val newId = ImportManager.importSingleFile(
            originalPath = path,
            arch = arch,
            sourceId = if (this.id >= 0) this.id else null,
            sourceModule = this.javaClass.simpleName,
        )
        logger.info("Imported $path as binary id=$newId " +
            "(sourceId=${this.id}, sourceModule=${this.javaClass.simpleName})")
        // The database column is INTEGER (int4); cast is safe.
        return newId.toInt()
    }

    fun initLogger(logDir: Path, consoleLogLevel: Level = Level.INFO,
                             fileLogLevel: Level = Level.WARN): Logger {
        if (logDir.notExists())
            Files.createDirectories(logDir)

        val context = LoggerContext.getContext()
        val rootConfig = context.configuration.rootLogger
        val patternLayout = rootConfig.appenders["Console"]?.layout ?: PatternLayout.newBuilder()
            .withPattern("%d %-5level [%t] %c{1.}.%M(%L): %msg%n")
            .build()
        val loggerFileName = this.javaClass.simpleName
        val loggerName = "$loggerFileName--$id"

        // Create logger config
        val newLoggerConfig = LoggerConfig.createLogger(
            false,
            if (consoleLogLevel > fileLogLevel) { consoleLogLevel } else { fileLogLevel },
            UUID.randomUUID().toString(),
            "true", arrayOf(), null,
            context.configuration, null
        )

        // Create console appender
        if (consoleLogLevel != Level.OFF) {
            val individualConsoleAppender = ConsoleAppender.newBuilder()
                .setLayout(patternLayout)
                .setName("Console-${this.javaClass.simpleName}-$id")
                .build()
            individualConsoleAppender.start()
            newLoggerConfig.addAppender(individualConsoleAppender, consoleLogLevel, null)
        }

        loggerConfig = newLoggerConfig

        // Create file appender
        if (fileLogLevel != Level.OFF) {
            val logFile = logDir.resolve("$loggerFileName.log")
            if (!Files.exists(logFile))
                Files.createFile(logFile)
            val fileAppender: FileAppender = FileAppender.newBuilder()
                .setName("File-${this.javaClass.simpleName}-$id")
                .withFileName(logFile.absolutePathString())
                .setLayout(
                    PatternLayout.newBuilder()
                        .withPattern("%d %-5level [%t] %c{1.}.%M(%L): %msg%n")
                        .build()
                )
                .build()
            fileAppender.start()
            loggerConfig!!.addAppender(fileAppender, fileLogLevel, null)
        }

        context.configuration.addLogger(loggerName, loggerConfig)
        context.updateLoggers()
        return LogManager.getLogger(loggerName)
    }

    @Throws(Exception::class)
    protected fun extractFileInJar(inPath: String, outPath: Path) {
        val moduleJarPath = ProcedureArgumentsDeserializer.allModules[this::class.qualifiedName]!!
        JarFile(moduleJarPath.toFile()).use {
            val entry = it.getEntry(inPath)
                ?: throw IllegalStateException("$inPath not found in $moduleJarPath")
            it.getInputStream(entry).use { stream ->
                val out = FileOutputStream(outPath.toFile())
                stream.copyTo(out)
                logger.debug("Copied {} to {}", inPath, outPath)
                out.close()
            }
        }
    }

    /**
     * Starts the process with an optional timeout. If a timeout is specified, it will run in a separate thread.
     *
     * @param timeout The timeout for the process in seconds. If 0, there is no timeout.
     * @throws Exception
     */
    /**
     * Who to name when this run is refused because another one holds the target.
     *
     * A script says `script`; a conversation says which conversation.
     */
    open val runOwner: String
        get() = "script"

    /** Run at most one of these at a time per target; a second attempt is refused, not queued. */
    @Throws(Exception::class)
    open suspend fun startProcess(timeout: Int = 0) {
        val lock = ModuleRunLock.acquire(workspaceDir, runOwner)
        try {
            requireSupportedLanguage()
            // Standalone runs (interactive run_module, Plan, a called child with no outer
            // transaction) still get a program transaction so Ghidra edits are legal and
            // roll back on failure. ProgramManager and scripts already opened one.
            val standaloneTx = beginStandaloneTransaction()
            try {
                startProcessLocked(timeout)
                if (standaloneTx >= 0) {
                    program?.endTransaction(standaloneTx, failureSign == SUCCESS)
                }
            } catch (e: Throwable) {
                if (standaloneTx >= 0) {
                    runCatching { program?.endTransaction(standaloneTx, false) }
                }
                throw e
            }
        } finally {
            lock.release()
        }
    }

    private fun beginStandaloneTransaction(): Int {
        val current = program ?: return -1
        if (current.currentTransactionInfo != null) return -1
        return try {
            current.startTransaction("module:${javaClass.simpleName}")
        } catch (e: Exception) {
            logger.debug("Running {} without a framework transaction: {}", javaClass.simpleName, e.message)
            -1
        }
    }

    private suspend fun startProcessLocked(timeout: Int) {
        // Record the canonical "start" timestamp into the runtime report, regardless of
        // whether the module owns a database table — the report is an independent mirror,
        // and the time at which startProcess() was entered is meaningful in either case.
        runtimeReport?.recordStart(Instant.now())

        if (hasTable && !skipDbWrite)
            dbClient.startTask(dbTableName, id.toLong())

        val job = CoroutineScope(coroutineContext).launch(start = CoroutineStart.LAZY) {
            this@AkibaModule.startProcess()
        }

        // TimeoutTaskMonitor will start the timer on constructing
        val timeoutMonitor =
            if (this.javaClass.annotations.none { it is IgnoreRuntimeTimeout } && timeout > 0)
                TimeoutTaskMonitor.timeoutIn(timeout.toLong(), TimeUnit.SECONDS)
            else null
        taskGlobalMonitor = (timeoutMonitor ?: TaskMonitorAdapter(true)).asCoroutineAware(
            if (timeoutMonitor != null) coroutineContext.job else job
        )

        val monitorId = ActiveTaskMonitors.register(taskGlobalMonitor)

        val executionTime = measureTimeMillis {
            try {
                job.start()
                job.join()
            } catch (_: CancelledException) {
                logger.warn("Process cancelled")
            } catch (e: Exception) {
                val detail = describeModuleThrowable(e)
                logger.error("Process failed: $detail")
                e.printStackTrace()
                failureSign = FAILED
                runtimeReport?.recordErr("Process failed: $detail")
                runtimeReport?.recordTraceback(moduleTracebackOf(e))
                if (hasTable)
                    updateErr("Process failed: $detail")
                // Manual agent workers MUST propagate exceptions so the
                // server's runManualAgentWorker detects a non-zero exit
                // code and reports the failure.  Without this re-throw
                // the framework swallows the error and the process exits
                // with code 0, causing the server to see "no user message
                // persisted" instead of the real failure.
                if (System.getenv("AKIBA_MANUAL_AGENT") == "1") throw e
            } catch (e: OutOfMemoryError) {
                val detail = describeModuleThrowable(e)
                logger.error("Process out of memory: $detail")
                failureSign = RUNTIME_ERROR
                runtimeReport?.recordErr("Process out of memory: $detail")
                runtimeReport?.recordTraceback(moduleTracebackOf(e))
                if (hasTable)
                    updateErr("Process out of memory: $detail")
            } catch (e: Error) {
                val detail = describeModuleThrowable(e)
                logger.error("Process error: $detail")
                failureSign = RUNTIME_ERROR
                runtimeReport?.recordErr("Process error: $detail")
                runtimeReport?.recordTraceback(moduleTracebackOf(e))
                if (hasTable)
                    updateErr("Process error: $detail")
            } finally {
                // Flush queued cross-process stream chunks before this
                // worker JVM exits.  The chunk sender thread is a
                // daemon, so without this drain the response TAIL and
                // the `done` marker can be discarded at process exit —
                // the browser then shows the final answer truncated.
                runCatching {
                    org.iotsplab.akiba.llm.agent.stream.StreamingChunkPusher.awaitQuiescence(3_000)
                }
            }
        }

        logger.debug("execution time: $executionTime ms")
        runtimeReport?.recordExecutionTime(executionTime)

        val timedOut = timeout > 0 && timeoutMonitor?.isCancelled == true
        if (timedOut) {
            // A run that ran out of time did not finish. Saying so is more useful than the
            // bare FAILED the old rule produced, and it is still a framework code, so a
            // task chain still stops here.
            failureSign = ExitCode.TIMEOUT
            runtimeReport?.recordErr("Timed out after ${timeout}s")
            try {
                // The module coroutine is already cancelled; the fallback still needs a live
                // context so it can record whatever the module can salvage from partial work.
                withContext(NonCancellable) { timeoutHandler() }
            } catch (e: Throwable) {
                val detail = describeModuleThrowable(e)
                logger.warn("timeoutHandler failed: $detail")
                runtimeReport?.recordTraceback(moduleTracebackOf(e))
            }
        } else if (taskGlobalMonitor.isCancelled) {
            // A failed or externally cancelled job also leaves the monitor cancelled, but
            // it is not a timeout: keep the failure the module already recorded.
            if (failureSign == SUCCESS && this.javaClass.annotations.any { it is FailOnCancelled })
                failureSign = FAILED
        } else {
            try {
                if (job.isActive)
                    taskGlobalMonitor.cancel()
            } catch (_: Exception) {}
        }

        ActiveTaskMonitors.unregister(monitorId)

        runtimeReport?.recordEnd(Instant.now())

        if (hasTable && !skipDbWrite)
            dbClient.finishTask(dbTableName, id.toLong())

        if (failureSign == SUCCESS)
            clearErr()

        // Take the result now: after close() the program is gone, and a module whose
        // result() reads it would fail there instead of here.
        sealedResult = runCatching { result() }.getOrNull()
        resultSealed = true
        close()
    }

    /**
     * Refuse to run a module on a program whose language does not match [RequiresLanguage].
     * The opened program is the source of truth, so every run path gets the same guard.
     */
    private fun requireSupportedLanguage() {
        val requirements = javaClass.annotations.filterIsInstance<RequiresLanguage>()
        if (requirements.isEmpty()) return
        val current = program ?: return
        val language = current.languageID?.toString().orEmpty()
        if (requirements.any { Regex(it.pattern).matches(language) }) return
        val expected = requirements.joinToString(" or ") { "'${it.pattern}'" }
        throw IllegalArgumentException(
            "${javaClass.simpleName} requires a program language matching $expected, " +
                "but '${current.name}' uses '${language.ifEmpty { "<unknown>" }}'"
        )
    }

    /**
     * Abstract method to start the process without a timeout. To be implemented by subclasses.
     * @throws Exception
     */
    @Throws(Exception::class)
    /**
     * What this run produced, for callers that want the data rather than the table row.
     *
     * Every key must be declared with [WithTableColumn]; returning anything else is a bug
     * in the module and is rejected rather than written somewhere unexpected.
     */
    open fun result(): Map<String, Any?>? = null

    /**
     * Snapshot of this run, taken right after `startProcess` returns: the result, the exit
     * code, and how long it took. Validation happens here so a broken contract surfaces at
     * the call site instead of halfway through a database write.
     */
    internal fun collectResult(
        durationMs: Long,
        programId: String = "",
        binaryId: Long? = null,
    ): ModuleRun {
        val payload = if (resultSealed) sealedResult else result()
        if (payload != null)
            ModuleResults.check(javaClass.simpleName, payload, allDefinedDbColumns, hasTable)
        return ModuleRun(
            result = payload,
            status = failureSign,
            statusName = exitName(failureSign),
            durationMs = durationMs,
            programId = programId,
            binaryId = binaryId,
            columns = if (hasTable) allDefinedDbColumns else emptyMap(),
        )
    }

    private fun exitName(code: Int): String = ExitCode.nameOf(code)

    open suspend fun startProcess() {}

    /**
     * Handles timeout situations, to be implemented by subclasses.
     * @throws Exception
     */
    @Throws(Exception::class)
    open suspend fun timeoutHandler() {}

    @Throws(DatabaseClient.DatabaseDaemonException::class)
    protected open fun updateData(data: Map<String, Any?>) {
        // Mirror into the runtime report first so the parent observes the data even when
        // this module has DoNotCreateTable (no DB write happens then).
        runtimeReport?.recordUpdateData(data)
        if (skipDbWrite) {
            logger.debug("skipDbWrite=true: data written to runtimeReport only, DB write skipped")
            return
        }
        if (hasTable)
            dbClient.updateData(dbTableName, id.toLong(), data)
        else
            logger.error("Update data not allowed in modules with 'DoNotCreateTable', " +
                "if you want to save data, remove this annotation")
    }

    @Throws(DatabaseClient.DatabaseDaemonException::class)
    protected open fun updateErr(msg: String) {
        runtimeReport?.recordErr(msg)
        if (skipDbWrite) return
        if (hasTable)
            dbClient.updateData(dbTableName, id.toLong(), mapOf("err_msg" to msg))
    }

    @Throws(DatabaseClient.DatabaseDaemonException::class)
    protected open fun clearErr() {
        runtimeReport?.recordErr(null)
        if (skipDbWrite) return
        if (hasTable)
            dbClient.updateData(dbTableName, id.toLong(), mapOf("err_msg" to null))
    }

    var logLevel: Level
        get() = logger.level
        set(logLevel) {
            (LogManager.getContext() as LoggerContext).configuration.getLoggerConfig(javaClass.name).level = logLevel
        }

    override fun close() {
//        loggerConfig ?. let { lc ->
//            LoggerContext.getContext().loggers.removeIf { it.name == logger.name }
//            lc.appenders.values.forEach { it.stop() }
//            lc.appenders.clear()
//            LoggerContext.getContext().configuration.removeLogger(logger.name)
//            lc.stop()
//        }
    }

    companion object {
        const val DEFAULT_TIMEOUT: Int = 180

        const val SUCCESS: Int = ExitCode.SUCCESS
        const val FAILED: Int = ExitCode.FAILED
        const val RUNTIME_ERROR: Int = ExitCode.RUNTIME_ERROR

        fun pascalToSnake(pascal: String): String = buildString {
            var prevLower = false
            for (c in pascal) {
                if (c.isUpperCase()) {
                    if (isNotEmpty() && prevLower) {
                        append('_')
                    } else if (length > 1) {
                        val nextLower = getOrNull(indexOf(c) + 1)?.isLowerCase() == true
                        if (nextLower) append('_')
                    }
                    append(c.lowercaseChar())
                    prevLower = false
                } else {
                    append(c)
                    prevLower = true
                }
            }
        }

        fun getDeserializerMapper(mod: KClass<out AkibaModule>): ObjectMapper {
            val configKClass = mod.findAnnotation<WithConfigClass>() ?.clazz ?: return jacksonObjectMapper()

            val deserializerKClass = mod.findAnnotation<WithConfigDeserializer>() ?.deserializer
                ?: return jacksonObjectMapper()

            @Suppress("UNCHECKED_CAST")
            val deserializer = (deserializerKClass as KClass<JsonDeserializer<Any>>).objectInstance

            val module = SimpleModule().apply {
                addDeserializer(configKClass.java as Class<Any>, deserializer)
            }

            return jacksonObjectMapper().registerModule(module)
        }

        fun getSerializerMapper(mod: KClass<out AkibaModule>): ObjectMapper {
            val configKClass = mod.findAnnotation<WithConfigClass>() ?.clazz ?: return jacksonObjectMapper()

            val serializerKClass = mod.findAnnotation<WithConfigSerializer>() ?.serializer
                ?: return jacksonObjectMapper()

            @Suppress("UNCHECKED_CAST")
            val serializer = (serializerKClass as KClass<JsonSerializer<Any>>).objectInstance

            val module = SimpleModule().apply {
                addSerializer(configKClass.java as Class<Any>, serializer)
            }

            return jacksonObjectMapper().registerModule(module)
        }
    }
}
