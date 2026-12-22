package org.iotsplab.akiba.utils

import com.fasterxml.jackson.core.JsonGenerator
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationContext
import com.fasterxml.jackson.databind.JsonDeserializer
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.JsonSerializer
import com.fasterxml.jackson.databind.SerializerProvider
import java.io.File
import java.net.URL
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.jar.JarFile
import kotlin.io.path.isRegularFile
import org.apache.logging.log4j.Level
import org.iotsplab.akiba.managers.WorkspaceManager.globalLogger
import org.iotsplab.akiba.module.AkibaModule
import org.iotsplab.akiba.module.AkibaModule.Companion.DEFAULT_TIMEOUT

data class Configs (
    var username: String? = null,
    var password: String? = null,
    var usingInstance: String? = null,
    var globalConsoleLogLevel: String = "INFO",
    var globalFileLogLevel: String = "DEBUG",

    var general: General? = General(),
    var withGhidraProject: WithGhidraProject? = null,
    var sqlSource: SqlSource = SqlSource(),
    /** Global LLM configuration shared by all AgentModules. */
    var llm: LLMSource? = null,
    var globalPreTasks: List<ProcedureArguments> = listOf(),
    var packages: List<String>? = null,
    // Database data generated in previous tasks to import
    // Format: "table_name.column_name"
    // If all columns of a table are needed, use "table_name.*"
    var dbImports: List<String>? = null,
    var tasks: List<ProcedureArguments> = listOf()
)

data class General(
    // Root directory saving the binaries. When importing binaries, Akiba will copy them into a directory and rename
    // them with ids. If left empty, it is auto-computed as ~/.akiba/binaries/<username>/<instance>/
    var binariesRoot: String = "",
    // Root directory of files to be imported. When importing binaries, Akiba will resolve relative paths based on this
    // path. This will not be used if the task is not an import task
    var importRoot: String? = null,
    var processor: String = "n/a",
    var autoAnalysisTimeout: Int = 180,
    var threads: Int = 1,
    // Root directory for all log files. Default: ~/.akiba/logs
    var logsRoot: String = System.getProperty("user.home") + "/.akiba/logs",
    // Root directory for module workspace files. Default: ~/.akiba/workspace
    var workspaceRoot: String = System.getProperty("user.home") + "/.akiba/workspace"
)

data class WithGhidraProject (
    // Root of Ghidra projects
    var projectRoot: String = "ghidra_projects",
    // could be a path or a label that could be found in ghidra_projects/, if null, will create a new project
    var name: String? = null,
    // fork/base/new: fork means creating a copy of this project, base means continuing to work on this project,
    //                new means creating a new project
    var mode: String = "new",
    // If "fork" specified in `mode`, it means the copied project name, could be an absolute path
    var forkTo: String? = null,
    // If "fork" specified in `mode` and this specified in true, will only copy programs just before their tasks start.
    // After all tasks finished, the forked project will only contain programs handled by tasks.
    var forkOnTask: Boolean = false,
    // If "base" specified in `mode`, it means the position of logs. If null, it will overwrite previous log.
    // could be an absolute path
    var continueLog: String? = null,
    // Automatically overwrite Ghidra project of the same name (YOUR DATA MAY BE LOST!!!)
    var overwriteProject: Boolean = false,
    // Automatically delete previous program and use a newly created program (YOUR DATA MAY BE LOST!!!)
    var deletePreviousProgram: Boolean = false,
    // Automatically overwrite logs of the same name, only works on fork mode (YOUR DATA MAY BE LOST!!!)
    var overwriteLog: Boolean = false,
    // save Ghidra project after akiba finished all procedures
    var saveProject: Boolean = false,
    // Do not create program before starting procedures
    var noCreateProgram: Boolean = false
)

data class SqlSource(
    // If URL is set to null, all data will not be saved but to print out at the console
    var serverIP: String = "127.0.0.1",
    // Database username
    var serverPort: Int = 31777,
    // SELECT constraint which determines ids to be processed
    var constraint: String = "",
    // If set true, the database will become read-only and all update requests will be discarded
    var disableUpdate: Boolean = false,
    // If set, will use a local cache database saving data that failed to send to server
    var useLocalCache: String? = null
)

/**
 * Global LLM configuration for AgentModules, read from the `"llm"` key of the
 * main config JSON. Every field is optional; [toLLMConfig] fills provider
 * defaults, so a config only needs the fields its provider requires.
 */
data class LLMSource(
    /** Provider identifier (matches [LLMProvider] enum name, case-insensitive). E.g. `"DEEP_SEEK"`, `"OLLAMA"`. */
    var provider: String = "",
    /** Model identifier recognised by the provider. E.g. `"deepseek-v4-flash"`, `"qwen3.6"`. */
    var modelName: String = "",
    /** Environment variable name that holds the API key. Takes precedence over [apiKey]. */
    var apiKeyEnv: String = "",
    /** Literal API key. Not recommended for production; prefer [apiKeyEnv]. */
    var apiKey: String = "",
    /** Base URL override. When blank the provider's default endpoint is used. */
    var baseUrl: String = "",
    /** Temperature: 0.0 → deterministic, 1.0 → creative. */
    var temperature: Double? = null,
    /** Top-P nucleus sampling. */
    var topP: Double? = null,
    /** Maximum tokens the model may generate in a single response. */
    var maxTokens: Int? = null,
    /** Request timeout in seconds (adapters cap this at 30 s). */
    var timeoutSeconds: Int = 120,
    /** Retry budget per message: attempts = 1 + maxRetries, 3/5/7 s backoff. */
    var maxRetries: Int = 3,
    /** Whether to log full request/response bodies for debugging. */
    var debugLogging: Boolean = false
) {
    /**
     * Convert this config-source to an [LLMConfig].
     *
     * @throws IllegalArgumentException if [provider] is not a valid [LLMProvider] name.
     * @throws IllegalStateException if no API key can be resolved (neither env var nor literal).
     */
    fun toLLMConfig(): org.iotsplab.akiba.llm.client.LLMConfig {
        val resolvedProvider = org.iotsplab.akiba.llm.client.LLMProvider.fromString(provider)
            ?: throw IllegalArgumentException(
                "Unknown LLM provider '$provider'. Valid values: " +
                org.iotsplab.akiba.llm.client.LLMProvider.entries.joinToString { it.name }
            )

        val resolvedApiKey = when {
            apiKeyEnv.isNotBlank() -> System.getenv(apiKeyEnv)
                ?: throw IllegalStateException(
                    "Environment variable '$apiKeyEnv' not set (specified in llm.apiKeyEnv)"
                )
            apiKey.isNotBlank() -> apiKey
            else -> throw IllegalStateException(
                "No API key configured. Set llm.apiKeyEnv or llm.apiKey in the main config."
            )
        }

        return org.iotsplab.akiba.llm.client.LLMConfig(
            provider = resolvedProvider,
            modelName = modelName,
            apiKey = resolvedApiKey,
            baseUrl = baseUrl.ifBlank { null },
            temperature = temperature,
            topP = topP,
            maxTokens = maxTokens,
            timeoutSeconds = timeoutSeconds,
            maxRetries = maxRetries,
            debugLogging = debugLogging
        )
    }

    /** Whether this source has enough information to produce an [LLMConfig]. */
    val isConfigured: Boolean get() = provider.isNotBlank() && modelName.isNotBlank()
}

data class ProcedureArguments(
    // Main class name (Full class path) of the task
    var mainClassName: String,
    // Main class object of the task (No need to fill in config, will be found automatically)
    var mainClass: Class<*>? = null,
    // Config key of the task (File Path + Json Path)
    var configKey: String? = null,
    // Timeout of the task
    var timeout: Int = DEFAULT_TIMEOUT,
    // Console log level
    var consoleLogLevel: Level = Level.INFO,
    // File log level
    var fileLogLevel: Level = Level.INFO,
    // Table name to update data to, has a default value specified according to task class name
    // e.g. task class name = "GetFunctions", default table name = "get_functions_results"
    var tableName: String? = null
)

object ProcedureArgumentsDeserializer: JsonDeserializer<ProcedureArguments>() {
    // Key: class full path, Value: module file path
    val allModules: MutableMap<String, Path> = mutableMapOf()
    val jarLoaded: MutableSet<URL> = mutableSetOf()
    lateinit var loader: URLClassLoader

    /**
     * Whether the module [loader] has been initialized via [loadAllModules].
     *
     * `lateinit var` backing fields are only accessible inside the declaring
     * class, so external callers (e.g. the script subsystem) must use this
     * helper instead of `::loader.isInitialized`.
     */
    fun isLoaderInitialized(): Boolean = ::loader.isInitialized

    init {
        peekAllModules()
    }

    @Throws(IllegalArgumentException::class)
    override fun deserialize(
        parser: JsonParser,
        context: DeserializationContext
    ): ProcedureArguments? {
        val node = parser.codec.readTree<JsonNode>( parser)

        val mainClassName = node["mainClassName"] ?.textValue()
            ?: throw IllegalArgumentException("mainClassName required")
        val configKey = node["configKey"] ?.textValue()
        val timeout = node["timeout"] ?.intValue() ?: DEFAULT_TIMEOUT
        val consoleLogLevel = node["consoleLogLevel"] ?.textValue()?.let { Level.valueOf(it) } ?: Level.INFO
        val fileLogLevel = node["fileLogLevel"] ?.textValue()?.let { Level.valueOf(it) } ?: Level.INFO
        val tableName = node["tableName"] ?.textValue()

        resolveModule(mainClassName)

        return ProcedureArguments(
            mainClassName,
            null,
            configKey,
            timeout,
            consoleLogLevel,
            fileLogLevel,
            tableName
        )
    }

    /**
     * peekAllModules: Get main classes of all modules in /modules, but doesn't load them.
     *
     * Scans the top-level `modules/` directory for public jars **and** one
     * level of subdirectories (`modules/<username>/`) for per-user private
     * jars. This ensures privately uploaded modules are discoverable by the
     * module resolver at workflow-execution time.
     */
    @Throws(IllegalStateException::class)
    fun peekAllModules() {
        val modulesDir = File("modules")
        if (!modulesDir.exists() || !modulesDir.isDirectory) return

        // Collect all .jar files: top-level (public) + one-level-deep (private)
        val jarFiles = mutableListOf<File>()
        modulesDir.listFiles { file ->
            file.isFile && file.name.endsWith(".jar")
        }?.let { jarFiles.addAll(it) }

        // Scan subdirectories for private user modules
        modulesDir.listFiles { file ->
            file.isDirectory
        }?.forEach { subDir ->
            subDir.listFiles { file ->
                file.isFile && file.name.endsWith(".jar")
            }?.let { jarFiles.addAll(it) }
        }

        jarFiles.forEach { filename ->
            val jarFile = JarFile(filename)
            val mainClassAttr: String = (jarFile.manifest.mainAttributes.getValue("Main-Class")) ?: run {
                globalLogger.warn("Jar file $filename don't have attribute `Main-Class`, skipped")
                return@forEach
            }
            allModules.keys.firstOrNull {
                it != mainClassAttr && it.split(".").last() == mainClassAttr.split(".").last()
            }?.let {
                throw IllegalStateException("Conflicted module main class: $it, " +
                        "in ${allModules[it]} and $filename")
            }
            if (allModules[mainClassAttr] != filename.toPath()) {
                globalLogger.info("Found: $mainClassAttr in ${filename.name}")
                allModules[mainClassAttr] = filename.toPath()
            }
        }
    }

    @Throws(ClassNotFoundException::class)
    private fun canonicalModuleClassName(className: String): String {
        allModules[className]?.let { return className }
        peekAllModules()
        allModules[className]?.let { return className }

        val matches = allModules.keys.filter { it.substringAfterLast('.') == className }
        return when (matches.size) {
            1 -> matches.first()
            0 -> className
            else -> throw ClassNotFoundException(
                "Ambiguous module class '$className'; use one of: ${matches.joinToString()}")
        }
    }

    @Throws(ClassNotFoundException::class)
    fun addJar(
        className: String,
        jarNeeded: MutableSet<URL> = mutableSetOf(),
        requiredBy: String? = null,
    ) {
        val resolvedClassName = canonicalModuleClassName(className)
        try {
            Class.forName(resolvedClassName)
            return
        } catch (_: ClassNotFoundException) {}

        // Find in /modules to see if there is a jar file
        fun notFound(): ClassNotFoundException = if (requiredBy != null) {
            ClassNotFoundException(
                "Module '$requiredBy' requires dependency module '$resolvedClassName', " +
                    "but it is not installed under modules/"
            )
        } else {
            ClassNotFoundException("Module not found: $resolvedClassName")
        }
        val modulePath = allModules[resolvedClassName]?.let {
            if (it.isRegularFile()) it.toFile() else throw notFound()
        } ?: throw notFound()

        if (jarNeeded.contains(modulePath.toURI().toURL()))
            return

        val tempLoader = URLClassLoader(arrayOf(modulePath.toURI().toURL()))
        val mainClass = tempLoader.loadClass(resolvedClassName)

        if (AkibaModule::class.java.isAssignableFrom(mainClass)) {
            globalLogger.info("Got: ${modulePath.name}")
            // If there are dependencies, load them and report every missing one with its parent.
            val missing = mutableListOf<String>()
            getRequireModules(mainClass).forEach { dep ->
                try { Class.forName(dep) }
                catch (_: ClassNotFoundException) {
                    try { addJar(dep, jarNeeded, requiredBy = resolvedClassName) }
                    catch (e: ClassNotFoundException) {
                        missing += (e.message ?: "module $dep is not installed")
                    }
                }
            }
            if (missing.isNotEmpty()) {
                throw ClassNotFoundException(
                    "Module '$resolvedClassName' is missing dependency module(s): " +
                        missing.joinToString("; ") +
                        ". Install the required module jar(s) under modules/ and try again."
                )
            }
            globalLogger.info("Found Jar file needed to be loaded: ${modulePath.name}")
            jarNeeded.add(modulePath.toURI().toURL())
        } else
            throw ClassNotFoundException(
                "Module invalid: $resolvedClassName is not a subclass of `AkibaModule`")
    }

    private fun getRequireModules(clazz: Class<*>): List<String> {
        return clazz.classLoader.getResourceAsStream("META-INF/module-deps")
            ?.bufferedReader() ?.readLines() ?: listOf()
    }

    /** Dependency main classes declared by a jar's `META-INF/module-deps`. */
    fun moduleDependencies(jarPath: Path): List<String> = runCatching {
        moduleDependencyNames(jarPath)
    }.getOrDefault(emptyList())

    /** Direct dependency modules declared by a jar that are not available to this process. */
    fun missingModuleDependencies(jarPath: Path): List<String> {
        val deps = moduleDependencies(jarPath)
        if (deps.isEmpty()) return emptyList()
        peekAllModules()
        return deps.filter { dep ->
            !isOnParentClasspath(dep) &&
                !jarContainsModuleClass(jarPath, dep) &&
                findInstalledModuleJar(dep) == null
        }
    }

    @Throws(ClassNotFoundException::class)
    fun resolveModule(className: String): String {
        val resolvedClassName = canonicalModuleClassName(className)
        val jarNeeded: MutableSet<URL> = mutableSetOf()

        try { Class.forName(resolvedClassName) }
        catch (_: ClassNotFoundException) {
            // Find all Jars needed to be loaded, including dependencies
            addJar(resolvedClassName, jarNeeded)
        }

        jarLoaded.addAll(jarNeeded)
        globalLogger.info("Loading modules: ${jarNeeded.map { it.file }}")
        return resolvedClassName
    }

    /**
     * Replace a module's jar and rebuild the dynamic loader so the next
     * [ensureModuleLoaded] loads the new bytecode instead of the cached class.
     *
     * Any previously loaded jar declaring the same `Main-Class` is dropped from
     * [jarLoaded] before the new URL is added; otherwise the old URL could win
     * class resolution in the rebuilt loader.
     */
    @Synchronized
    fun reloadModule(className: String, jarPath: Path) {
        val jar = jarPath.toAbsolutePath().normalize()
        val stale = jarLoaded.filter { url ->
            runCatching {
                val file = File(url.toURI())
                if (!file.isFile) true else JarFile(file).use { jarFile ->
                    jarFile.manifest?.mainAttributes?.getValue("Main-Class") == className
                }
            }.getOrDefault(false)
        }.toSet()
        jarLoaded.removeAll(stale)
        jarLoaded.add(jar.toUri().toURL())
        allModules[className] = jar
        // A fresh loader reads the overwritten jar lazily; no need to eagerly load
        // every class of every module just to pick up one rebuilt module.
        loader = URLClassLoader(jarLoaded.toTypedArray())
    }

    /**
     * Load a module class from a jar that is not installed in the module library,
     * such as a jar built in the workspace by `compile_module`.
     *
     * The jar and its `META-INF/module-deps` dependencies are loaded by a fresh
     * [URLClassLoader], so a rebuilt workspace jar takes effect on the next run
     * without touching the module library or its cached loader.
     */
    @Throws(ClassNotFoundException::class)
    fun ensureModuleLoadedFromJar(jarPath: Path, className: String? = null): Class<*> {
        val requestedJar = jarPath.toAbsolutePath().normalize()
        if (!requestedJar.toFile().isFile) {
            throw ClassNotFoundException("Module jar not found: $requestedJar")
        }
        val mainClassName = className?.trim()?.takeIf { it.isNotEmpty() }
            ?: manifestMainClass(requestedJar)
            ?: throw ClassNotFoundException("Module jar '$requestedJar' has no Main-Class; pass className")

        // A workspace jar is rejected on the same dependency analysis as library modules.
        org.iotsplab.akiba.module.ModuleJarManager.requireRunnable(mainClassName, requestedJar)

        val urls = LinkedHashSet<URL>()
        val seen = LinkedHashSet<Path>()
        val missing = LinkedHashSet<String>()
        fun addJar(jar: Path) {
            val normalized = jar.toAbsolutePath().normalize()
            if (!seen.add(normalized)) return
            if (!normalized.toFile().isFile) {
                missing += normalized.toString()
                return
            }
            urls += normalized.toUri().toURL()
            val owner = runCatching { manifestMainClass(normalized) }.getOrNull()
                ?: normalized.fileName.toString()
            for (dep in moduleDependencyNames(normalized)) {
                if (isOnParentClasspath(dep) || jarContainsModuleClass(normalized, dep)) continue
                val depJar = findInstalledModuleJar(dep)
                if (depJar == null) missing += "$dep (required by $owner)" else addJar(depJar)
            }
        }

        addJar(requestedJar)
        if (missing.isNotEmpty()) {
            throw ClassNotFoundException(
                "Module '$mainClassName' is missing dependency module(s): ${missing.joinToString("; ")}. " +
                    "Install the required module jar(s) under modules/ and try again."
            )
        }
        // A workspace jar compiled against installed modules has no Gradle-generated
        // META-INF/module-deps; expose all installed module jars after it so those
        // compile-time imports resolve at runtime too. The requested jar stays first.
        allModules.values.forEach { jar ->
            val normalized = jar.toAbsolutePath().normalize()
            if (normalized.toFile().isFile && seen.add(normalized)) {
                urls += normalized.toUri().toURL()
            }
        }

        val loader = URLClassLoader(urls.toTypedArray(), AkibaModule::class.java.classLoader)
        val clazz = try {
            loader.loadClass(mainClassName)
        } catch (e: ClassNotFoundException) {
            throw ClassNotFoundException(
                "Module class '$mainClassName' not found in ${requestedJar.fileName} or its dependencies", e
            )
        }
        if (!AkibaModule::class.java.isAssignableFrom(clazz)) {
            throw ClassNotFoundException(
                "Module invalid: $mainClassName is not a subclass of `AkibaModule`")
        }
        return clazz
    }

    private fun manifestMainClass(jar: Path): String? =
        JarFile(jar.toFile()).use { file ->
            file.manifest?.mainAttributes?.getValue("Main-Class")?.trim()?.takeIf { it.isNotEmpty() }
        }

    private fun moduleDependencyNames(jar: Path): List<String> =
        JarFile(jar.toFile()).use { file ->
            val entry = file.getJarEntry("META-INF/module-deps") ?: return@use emptyList()
            file.getInputStream(entry).bufferedReader().useLines { lines ->
                lines.map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toList()
            }
        }

    private fun jarContainsModuleClass(jar: Path, className: String): Boolean = runCatching {
        JarFile(jar.toFile()).use { file ->
            file.getJarEntry(className.replace('.', '/') + ".class") != null
        }
    }.getOrDefault(false)

    private fun isOnParentClasspath(className: String): Boolean = runCatching {
        Class.forName(className, false, AkibaModule::class.java.classLoader)
        true
    }.getOrDefault(false)

    private fun findInstalledModuleJar(className: String): Path? {
        allModules[className]?.takeIf { it.toFile().isFile }?.let { return it }
        peekAllModules()
        allModules[className]?.takeIf { it.toFile().isFile }?.let { return it }
        return allModules.entries
            .filter { it.key.substringAfterLast('.') == className.substringAfterLast('.') }
            .map { it.value }
            .singleOrNull()
            ?.takeIf { it.toFile().isFile }
    }

    /**
     * Drop a deleted jar from the resolver maps and rebuild the class loader.
     *
     * `jarLoaded` and `allModules` are append-only during normal scans; without this, a
     * deleted module's class and URL remain visible until the process restarts.
     */
    @Synchronized
    fun forgetModuleJar(jarPath: Path) {
        val normalized = jarPath.toAbsolutePath().normalize()
        allModules.entries
            .filter { it.value.toAbsolutePath().normalize() == normalized }
            .map { it.key }
            .forEach { allModules.remove(it) }
        val stale = jarLoaded.filter { url ->
            runCatching { File(url.toURI()).toPath().toAbsolutePath().normalize() == normalized }
                .getOrDefault(false)
        }
        jarLoaded.removeAll(stale.toSet())
        if (isLoaderInitialized()) {
            loader = URLClassLoader(jarLoaded.toTypedArray())
        }
    }

    @Throws(ClassNotFoundException::class)
    @Synchronized
    fun ensureModuleLoaded(className: String): Class<*> {
        // Broken dependency graphs are rejected before the dynamic loader touches the jar.
        org.iotsplab.akiba.module.ModuleJarManager.requireRunnable(className)
        val loadedBefore = jarLoaded.toSet()
        val resolvedClassName = resolveModule(className)
        val shouldRebuildLoader = !isLoaderInitialized() || loadedBefore != jarLoaded
        if (shouldRebuildLoader) {
            loadAllModules(emptyList())
        }
        return try {
            Class.forName(resolvedClassName)
        } catch (_: ClassNotFoundException) {
            loader.loadClass(resolvedClassName)
        }
    }

    fun loadAllModules(tasks: List<ProcedureArguments>) {
        loader = URLClassLoader(jarLoaded.toTypedArray())

        jarLoaded.forEach { url ->
            JarFile(url.file).use { jar ->
                jar.entries().toList().filter { it.name.endsWith(".class") && !it.name.contains("$")
                        && !it.name.startsWith("META-INF") } .forEach {
                    try {
                        // Load all classes in jars
                        val className = it.name.replace('/', '.').dropLast(6)
                        val clazz = loader.loadClass(className)
                        globalLogger.info("Loaded ${clazz.name} from ${jar.name}")
                        tasks.firstOrNull { it.mainClassName == className } ?.let { task ->
                            println(clazz)
                            task.mainClass = clazz
                        }
                    } catch (_: NoClassDefFoundError) {}
                }
            }
        }
    }
}

object ProcedureArgumentsSerializer: JsonSerializer<ProcedureArguments>() {
    override fun serialize(
        pa: ProcedureArguments,
        generator: JsonGenerator,
        provider: SerializerProvider
    ) {
        generator.writeStartObject()
        generator.writeStringField("mainClassName", pa.mainClassName)
        pa.configKey ?. let { generator.writeStringField("configKey", it) }
        generator.writeNumberField("timeout", pa.timeout)
        generator.writeStringField("consoleLogLevel", pa.consoleLogLevel.name())
        generator.writeStringField("fileLogLevel", pa.fileLogLevel.name())
        pa.tableName ?. let { generator.writeStringField("tableName", it) }
        generator.writeEndObject()
    }
}