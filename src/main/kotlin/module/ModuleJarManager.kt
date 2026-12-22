package org.iotsplab.akiba.module

import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.jar.JarFile
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import org.apache.logging.log4j.LogManager
import org.apache.logging.log4j.Logger
import org.iotsplab.akiba.utils.AkibaJson

/**
 * Manages module jar files under `modules/`: `modules/<name>.jar` is available
 * to every user, `modules/<username>/<name>.jar` only to that user.
 *
 * All operations enforce path-traversal protection — usernames go through
 * [safeSegment] before being used as directory names.
 */
object ModuleJarManager {
    private val logger: Logger = LogManager.getLogger("ModuleJarManager")

    private const val MAX_JAR_BYTES = 100L * 1024 * 1024 // 100 MiB

    /** Root directory for all module jars. */
    val modulesRoot: Path = Path.of("modules").toAbsolutePath().normalize()

    data class ModuleIssue(
        /** `missing-dependency`, `dependency-broken`, or another short machine-readable kind. */
        val type: String,
        /** Human-readable explanation shown in the module details pane. */
        val message: String,
        /** The dependency module this issue is about, when it is about one. */
        val dependency: String? = null,
    )

    data class ModuleEntry(
        val mainClassName: String,
        val jarFileName: String,
        /** `null` for public modules; the owning username for private modules. */
        val owner: String?,
        /** Absolute path to the jar file. */
        val jarPath: String,
        /** `Module-Version` from the manifest, when present. */
        val version: String? = null,
        /** Direct module dependencies declared in `META-INF/module-deps`. */
        val dependencies: List<String> = emptyList(),
        /** Modules that declare this module as a direct dependency. */
        val dependents: List<String> = emptyList(),
        /** Dependency/health problems found by the current analysis. */
        val issues: List<ModuleIssue> = emptyList(),
    )

    data class PersistedHealth(
        val checkedAt: String = "",
        val scopes: Map<String, PersistedScope> = emptyMap(),
    )

    data class PersistedScope(
        val checkedAt: String = "",
        val modules: List<ModuleEntry> = emptyList(),
    )

    /** Persisted dependency-health snapshot, shared by the server, workers and plan JVMs. */
    private val healthFile: Path = modulesRoot.resolve(".module-health.json")
    private val healthWriteLock = Any()

    /**
     * Thrown when a requested module is blocked by the saved/current dependency analysis.
     * Both the agent tool and the plan runner reject before opening a program or starting
     * the module process.
     */
    class ModuleDependencyException(
        val moduleClass: String,
        val issues: List<ModuleIssue>,
    ) : IllegalStateException(
        "Module '$moduleClass' cannot run because of dependency problem(s): " +
            issues.joinToString("; ") { it.message }
    )

    // ── Path helpers ──────────────────────────────────────────────

    /** Sanitise a username so it is always safe to use as a single path segment. */
    private fun safeSegment(value: String): String =
        value.replace(Regex("[^A-Za-z0-9._-]+"), "_")
            .take(64)
            .ifBlank { "default" }

    /** Per-user private module directory: `modules/<username>/`. */
    fun userModulesDir(username: String): Path =
        modulesRoot.resolve(safeSegment(username)).toAbsolutePath().normalize()

    // ── Listing ───────────────────────────────────────────────────

    /**
     * List all modules available to [username]: public modules from
     * the `modules/` root plus private modules from `modules/<username>/`.
     *
     * If a private module has the same simple class name as a public one,
     * the private one takes precedence (user-specific override).
     */
    fun listModules(username: String): List<ModuleEntry> {
        val merged = linkedMapOf<String, ModuleEntry>()

        // Public modules first (lower priority)
        scanJars(modulesRoot)?.forEach { entry ->
            merged.putIfAbsent(entry.mainClassName, entry)
        }

        // Private modules (higher priority — overrides public with same class)
        val userDir = userModulesDir(username)
        if (userDir.exists() && userDir.isDirectory()) {
            scanJars(userDir, owner = username)?.forEach { entry ->
                merged[entry.mainClassName] = entry
            }
        }

        val analyzed = analyzeModules(merged.values.toList())
        persistHealth(username, analyzed)
        return analyzed
    }

    /**
     * Every module jar in the library, independent of the caller's username. Runtime
     * resolution (`ProcedureArgumentsDeserializer`) searches all one-level user
     * directories, so the runtime dependency gate uses the same view.
     */
    fun listAllModules(): List<ModuleEntry> {
        val merged = linkedMapOf<String, ModuleEntry>()
        scanJars(modulesRoot)?.forEach { entry -> merged.putIfAbsent(entry.mainClassName, entry) }
        modulesRoot.toFile().listFiles { file -> file.isDirectory }?.sortedBy { it.name }?.forEach { dir ->
            scanJars(dir.toPath(), owner = dir.name)?.forEach { entry -> merged[entry.mainClassName] = entry }
        }
        return analyzeModules(merged.values.toList())
    }

    /**
     * Reject a module before it starts when its dependency graph is broken.
     *
     * A workspace jar is analyzed in the context of the installed modules (it may declare
     * dependencies and may be an override with the same main class). For library modules
     * the current analysis is recomputed and also written by [listModules], so the saved
     * snapshot and the runtime gate agree.
     */
    @Throws(ModuleDependencyException::class)
    fun requireRunnable(className: String, jarPath: Path? = null) {
        if (jarPath != null) {
            val target = jarPath.toAbsolutePath().normalize()
            if (!Files.isRegularFile(target)) return // let the loader report a missing jar
            val mainClass = manifestMainClass(target) ?: className
            val installed = listAllModules()
                .filterNot { it.mainClassName == mainClass || it.jarPath == target.toString() }
            val workspaceEntry = scanEntry(target, owner = null, mainClass = mainClass) ?: return
            val analyzed = analyzeModules(installed + workspaceEntry)
            val issues = analyzed.firstOrNull { it.jarPath == target.toString() }?.issues.orEmpty()
            if (issues.isNotEmpty()) throw ModuleDependencyException(mainClass, issues)
            return
        }

        val analyzed = listAllModules()
        val entry = analyzed.firstOrNull { it.mainClassName == className }
            ?: analyzed.firstOrNull {
                it.mainClassName.substringAfterLast('.') == className.substringAfterLast('.')
            }
            ?: return // unknown class: the loader reports the missing class as before
        if (entry.issues.isNotEmpty()) {
            throw ModuleDependencyException(entry.mainClassName, entry.issues)
        }
    }

    /** The latest saved health snapshot, for diagnostics and tests. */
    fun persistedHealth(): PersistedHealth = readPersistedHealth()

    private fun scanEntry(target: Path, owner: String?, mainClass: String): ModuleEntry? = runCatching {
        val manifest = JarFile(target.toFile()).use { it.manifest }
        val version = manifest?.mainAttributes?.getValue("Module-Version")
            ?.trim()?.takeIf { it.isNotEmpty() }
        ModuleEntry(
            mainClassName = mainClass,
            jarFileName = target.fileName.toString(),
            owner = owner,
            jarPath = target.toString(),
            version = version,
        )
    }.getOrDefault(null)

    private fun manifestMainClass(jar: Path): String? = runCatching {
        JarFile(jar.toFile()).use { file ->
            file.manifest?.mainAttributes?.getValue("Main-Class")?.trim()?.takeIf { it.isNotEmpty() }
        }
    }.getOrNull()

    private fun persistHealth(scope: String, modules: List<ModuleEntry>) {
        try {
            synchronized(healthWriteLock) {
                val current = readPersistedHealth()
                val scopes = current.scopes.toMutableMap()
                val checkedAt = Instant.now().toString()
                scopes[scope] = PersistedScope(checkedAt, modules)
                Files.createDirectories(modulesRoot)
                val tmp = healthFile.resolveSibling(".module-health.json.tmp")
                AkibaJson.mapper.writerWithDefaultPrettyPrinter().writeValue(
                    tmp.toFile(),
                    PersistedHealth(checkedAt = checkedAt, scopes = scopes),
                )
                try {
                    Files.move(
                        tmp, healthFile,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE,
                    )
                } catch (_: Exception) {
                    Files.move(tmp, healthFile, StandardCopyOption.REPLACE_EXISTING)
                }
            }
        } catch (e: Exception) {
            logger.warn("Failed to persist module health: ${e.message}")
        }
    }

    private fun readPersistedHealth(): PersistedHealth = runCatching {
        if (Files.isRegularFile(healthFile)) {
            AkibaJson.mapper.readValue(healthFile.toFile(), PersistedHealth::class.java)
        } else {
            PersistedHealth()
        }
    }.getOrDefault(PersistedHealth())

    /**
     * Recompute dependency health for a complete set of available modules.
     *
     * Only metadata is read (manifest and `META-INF/module-deps`); no module code is loaded,
     * so the analysis is safe to run on every list request. A module that depends on a
     * broken module is also reported, since loading it would fail through that dependency.
     */
    private fun analyzeModules(entries: List<ModuleEntry>): List<ModuleEntry> {
        val byClass = entries.associateBy { it.mainClassName }
        val dependencies = entries.associate { entry ->
            entry.mainClassName to ModuleDepsReader.dependencies(entry.jarPath, entry.mainClassName)
        }
        val dependents = mutableMapOf<String, MutableList<String>>()
        dependencies.forEach { (module, deps) ->
            deps.forEach { dep ->
                dependents.getOrPut(dep) { mutableListOf() }.add(module)
            }
        }

        val issues = mutableMapOf<String, MutableList<ModuleIssue>>()
        dependencies.forEach { (module, deps) ->
            val list = issues.getOrPut(module) { mutableListOf() }
            deps.forEach { dep ->
                if (dep !in byClass) {
                    list.add(ModuleIssue(
                        type = "missing-dependency",
                        message = "Requires $dep, which is not installed in the module library. " +
                            "Install the dependency jar to resolve this issue.",
                        dependency = dep,
                    ))
                }
            }
        }

        // Propagate problems through the graph. Each (module, dependency) edge is added at
        // most once, so cycles that contain no missing module are left alone and the loop
        // always terminates.
        var changed = true
        while (changed) {
            changed = false
            dependencies.forEach { (module, deps) ->
                val list = issues.getOrPut(module) { mutableListOf() }
                deps.forEach { dep ->
                    if (dep in byClass && dep != module) {
                        val depIssues = issues[dep].orEmpty()
                        if (depIssues.isNotEmpty() &&
                            list.none { it.type == "dependency-broken" && it.dependency == dep }) {
                            list.add(ModuleIssue(
                                type = "dependency-broken",
                                message = "Depends on $dep, which has dependency problems: " +
                                    depIssues.first().message,
                                dependency = dep,
                            ))
                            changed = true
                        }
                    }
                }
            }
        }

        return entries.map { entry ->
            entry.copy(
                dependencies = dependencies[entry.mainClassName].orEmpty(),
                dependents = dependents[entry.mainClassName].orEmpty().sorted(),
                issues = issues[entry.mainClassName].orEmpty(),
            )
        }
    }

    /** Reads only what dependency analysis needs; a damaged jar simply has no dependencies. */
    private object ModuleDepsReader {
        fun dependencies(jarPath: String, selfClass: String): List<String> =
            org.iotsplab.akiba.utils.ProcedureArgumentsDeserializer
                .moduleDependencies(Path.of(jarPath))
                .map { it.trim() }
                .filter { it.isNotEmpty() && it != selfClass }
                .distinct()
                .filterNot { jarContainsClass(jarPath, it) }
                .toList()

        private fun jarContainsClass(jarPath: String, className: String): Boolean = runCatching {
            JarFile(File(jarPath)).use { jar ->
                jar.getJarEntry(className.replace('.', '/') + ".class") != null
            }
        }.getOrDefault(false)
    }

    /**
     * Scan a directory for `.jar` files and extract their `Main-Class`
     * manifest attribute. Returns an empty list if the directory does
     * not exist or contains no jars.
     */
    private fun scanJars(dir: Path, owner: String? = null): List<ModuleEntry> {
        if (!dir.exists() || !dir.isDirectory()) return emptyList()
        val results = mutableListOf<ModuleEntry>()
        dir.toFile().listFiles { file ->
            file.isFile && file.name.endsWith(".jar")
        }?.forEach { jarFile ->
            try {
                JarFile(jarFile).use { jar ->
                    val mainClass = jar.manifest?.mainAttributes?.getValue("Main-Class")
                    if (mainClass.isNullOrBlank()) {
                        logger.warn("Jar ${jarFile.name} in $dir has no Main-Class attribute, skipped")
                        return@forEach
                    }
                    val version = jar.manifest?.mainAttributes?.getValue("Module-Version")
                        ?.trim()?.takeIf { it.isNotEmpty() }
                    results.add(ModuleEntry(
                        mainClassName = mainClass,
                        jarFileName = jarFile.name,
                        owner = owner,
                        jarPath = jarFile.toPath().toAbsolutePath().normalize().toString(),
                        version = version,
                    ))
                }
            } catch (e: Exception) {
                logger.warn("Failed to read jar ${jarFile.name}: ${e.message}")
            }
        }
        return results
    }

    // ── Upload / install ──────────────────────────────────────────

    /**
     * Find an installed module that an upload would replace or shadow: either the same
     * `Main-Class` (including a public module) or a private jar with the same file name.
     * Returns null when the upload is new.
     */
    fun findConflict(
        username: String,
        jarPath: Path,
        preferredFileName: String? = null,
    ): ModuleEntry? {
        val mainClassName = validateJarAndGetMainClass(jarPath)
        val originalName = (preferredFileName ?: jarPath.fileName.toString())
            .replace('\\', '/')
            .substringAfterLast('/')
        return listModules(username).firstOrNull { entry ->
            entry.mainClassName == mainClassName ||
                (entry.owner == username && entry.jarFileName == originalName)
        }
    }

    /**
     * Validate and install a module jar for [username]: the file must be within
     * the size limit, be a valid jar with a `Main-Class` manifest attribute, and
     * that class must extend [AkibaModule].
     *
     * The jar is saved to `modules/<username>/<originalFileName>`, overwriting
     * any jar of the same name. When [overwrite] is true, other private jars of
     * the same module are removed so the library keeps one user-owned copy.
     *
     * @return The installed [ModuleEntry].
     * @throws IllegalArgumentException If validation fails.
     */
    fun installModuleJar(
        username: String,
        jarPath: Path,
        preferredFileName: String? = null,
        overwrite: Boolean = false,
    ): ModuleEntry {
        if (!jarPath.exists()) {
            throw IllegalArgumentException("Uploaded jar file not found")
        }
        val fileSize = Files.size(jarPath)
        if (fileSize > MAX_JAR_BYTES) {
            throw IllegalArgumentException(
                "Jar file exceeds ${MAX_JAR_BYTES / (1024 * 1024)} MiB (was ${fileSize / (1024 * 1024)} MiB)"
            )
        }

        // Validate jar structure and extract Main-Class
        val mainClassName = validateJarAndGetMainClass(jarPath)

        // Validate that the main class extends AkibaModule
        validateModuleClass(jarPath, mainClassName)

        // Missing dependencies are allowed to install: the Modules page analyzes every change
        // and marks the affected modules (including dependents) with actionable issues. The
        // runtime loader still reports the missing dependency clearly when a module is run.
        val missingDeps = org.iotsplab.akiba.utils.ProcedureArgumentsDeserializer
            .missingModuleDependencies(jarPath)
        if (missingDeps.isNotEmpty()) {
            logger.warn(
                "Installed module '$mainClassName' has missing dependency module(s): {}",
                missingDeps.joinToString(),
            )
        }

        // Save to modules/<username>/
        val userDir = userModulesDir(username)
        Files.createDirectories(userDir)

        // Upload routes write the body to a temporary file; keep the filename the user
        // uploaded instead of exposing the temp file's generated name in the library.
        val originalName = (preferredFileName ?: jarPath.fileName.toString())
            .replace('\\', '/')
            .substringAfterLast('/')
        // Reject path traversal in the filename itself
        if (originalName.isBlank() || originalName.contains('/') || originalName.contains('\\') ||
            originalName.contains("..") || originalName.contains('\u0000')) {
            throw IllegalArgumentException("Invalid jar filename: $originalName")
        }
        if (!originalName.endsWith(".jar")) {
            throw IllegalArgumentException("File must be a .jar file")
        }

        val target = userDir.resolve(originalName).toAbsolutePath().normalize()
        // Boundary check: target must be inside userDir
        if (!target.startsWith(userDir)) {
            throw IllegalArgumentException("Invalid target path")
        }

        val previousPrivate = if (overwrite) {
            listModules(username)
                .filter {
                    it.owner == username &&
                        it.mainClassName == mainClassName &&
                        it.jarFileName != originalName
                }
                .map { Path.of(it.jarPath) }
                .filter { old -> old.startsWith(userDir) && Files.isRegularFile(old) }
        } else {
            emptyList()
        }

        Files.copy(jarPath, target, StandardCopyOption.REPLACE_EXISTING)
        previousPrivate.forEach { old ->
            runCatching { Files.deleteIfExists(old) }
                .onSuccess { org.iotsplab.akiba.utils.ProcedureArgumentsDeserializer.forgetModuleJar(old) }
        }
        logger.info("Installed module jar '$mainClassName' for user '$username' at ${target.fileName}")

        // Refresh the module registry so the new jar is discoverable, then reload
        // the dynamic class loader so a rebuilt module replaces the cached class.
        refreshModuleRegistry()
        try {
            org.iotsplab.akiba.utils.ProcedureArgumentsDeserializer.reloadModule(mainClassName, target)
        } catch (e: Exception) {
            logger.warn("Failed to reload module '$mainClassName': ${e.message}", e)
        }

        // Return the analyzed entry so the upload response already carries its dependency
        // health; the Modules page also reloads the full list after every change.
        return listModules(username).firstOrNull {
            it.jarFileName == originalName && it.owner == username
        } ?: ModuleEntry(
            mainClassName = mainClassName,
            jarFileName = originalName,
            owner = username,
            jarPath = target.toString(),
        )
    }

    /**
     * Open the jar, read the `Main-Class` manifest attribute, and verify
     * the jar is structurally valid.
     */
    private fun validateJarAndGetMainClass(jarPath: Path): String {
        try {
            JarFile(jarPath.toFile()).use { jar ->
                val manifest = jar.manifest
                    ?: throw IllegalArgumentException("Jar has no manifest")
                val mainClass = manifest.mainAttributes.getValue("Main-Class")
                    ?: throw IllegalArgumentException(
                        "Jar manifest is missing the 'Main-Class' attribute. " +
                        "Ensure the build config sets Main-Class in MANIFEST.MF."
                    )
                if (mainClass.isBlank()) {
                    throw IllegalArgumentException("Jar Main-Class attribute is blank")
                }
                return mainClass.trim()
            }
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (e: Exception) {
            throw IllegalArgumentException("Not a valid jar file: ${e.message}", e)
        }
    }

    /**
     * Load the main class from the jar using a temporary [URLClassLoader]
     * and verify it is a subclass of [AkibaModule].
     *
     * If the class cannot be loaded (missing dependencies, etc.) the
     * validation fails with a descriptive error.
     */
    private fun validateModuleClass(jarPath: Path, mainClassName: String) {
        val url = jarPath.toUri().toURL()
        URLClassLoader(arrayOf(url), javaClass.classLoader).use { loader ->
            val clazz = try {
                loader.loadClass(mainClassName)
            } catch (e: ClassNotFoundException) {
                throw IllegalArgumentException(
                    "Main-Class '$mainClassName' not found in the jar", e
                )
            } catch (e: NoClassDefFoundError) {
                throw IllegalArgumentException(
                    "Failed to load '$mainClassName': missing dependency — ${e.message}", e
                )
            }
            if (!AkibaModule::class.java.isAssignableFrom(clazz)) {
                throw IllegalArgumentException(
                    "Main-Class '$mainClassName' does not extend AkibaModule. " +
                    "Module classes must inherit from org.iotsplab.akiba.module.AkibaModule."
                )
            }
            logger.debug("Validated module class: $mainClassName extends AkibaModule")
        }
    }

    // ── Delete ────────────────────────────────────────────────────

    /**
     * Delete a module jar: the caller's private copy when present, otherwise the public jar
     * directly under `modules/`. If a private jar shadows a public jar with the same name,
     * one delete removes the private override and the next one removes the public jar.
     *
     * Akiba serves one operator per deployment, so removing a public module is allowed.
     * The jar is also removed from the dynamic resolver and its class loader is rebuilt so a
     * deleted module cannot keep resolving through a stale cache.
     *
     * @param jarFileName The jar file name to delete (e.g. `MyModule.jar`).
     * @throws IllegalArgumentException If the file doesn't exist or path traversal is detected.
     */
    fun deleteModule(username: String, jarFileName: String) {
        if (jarFileName.contains('/') || jarFileName.contains('\\') ||
            jarFileName.contains("..") || jarFileName.contains('\u0000') ||
            !jarFileName.endsWith(".jar")) {
            throw IllegalArgumentException("Invalid module file name")
        }

        val userDir = userModulesDir(username)
        val privateTarget = userDir.resolve(jarFileName).toAbsolutePath().normalize()
        val publicTarget = modulesRoot.resolve(jarFileName).toAbsolutePath().normalize()
        val target = when {
            privateTarget.startsWith(userDir) && Files.isRegularFile(privateTarget) -> privateTarget
            publicTarget.startsWith(modulesRoot) && Files.isRegularFile(publicTarget) -> publicTarget
            else -> throw IllegalArgumentException(
                "Module '$jarFileName' not found in your private modules or the public library"
            )
        }

        Files.delete(target)
        logger.info("Deleted module jar '{}' from {}", jarFileName, target)
        org.iotsplab.akiba.utils.ProcedureArgumentsDeserializer.forgetModuleJar(target)

        // Refresh the module registry and recompute saved health, since deleting a module
        // may break every module that depended on it.
        refreshModuleRegistry()
        runCatching { listModules(username) }
    }

    // ── Registry refresh ──────────────────────────────────────────

    /**
     * Re-scan the modules directory and update [ProcedureArgumentsDeserializer.allModules].
     *
     * Called after upload / delete so the module resolver sees the latest
     * set of available jars without requiring a server restart.
     */
    private fun refreshModuleRegistry() {
        try {
            org.iotsplab.akiba.utils.ProcedureArgumentsDeserializer.peekAllModules()
        } catch (e: Exception) {
            logger.warn("Failed to refresh module registry: ${e.message}", e)
        }
    }
}
