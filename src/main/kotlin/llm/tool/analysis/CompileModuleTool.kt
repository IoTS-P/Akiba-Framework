package org.iotsplab.akiba.llm.tool.analysis

import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import org.iotsplab.akiba.llm.tool.core.Tool
import org.iotsplab.akiba.llm.tool.core.ToolParameter
import org.iotsplab.akiba.module.AkibaModule
import org.iotsplab.akiba.module.ModuleCompiler
import org.iotsplab.akiba.module.ModuleJarManager
import org.iotsplab.akiba.script.CompilationException
import org.iotsplab.akiba.utils.AkibaJson

/**
 * Create a tool that compiles a Kotlin `AkibaModule` written in the workspace into a
 * jar that `run_module` (and the Plan DSL) can run directly from the workspace.
 *
 * The container has no `kotlinc` or Gradle, so module authoring used to require
 * building outside the container and uploading the jar through the UI. This tool
 * reuses the embedded Kotlin compiler and writes the jar under `modules/build/`.
 * It intentionally does not install the jar into the module library; a user can
 * choose to load a workspace jar later from the file context menu.
 */
fun CompileModuleTool(parent: AkibaModule, username: String? = null): Tool = Tool(
    name = "compile_module",
    description = buildString {
        appendLine("STOP — check script_library first: standard Ghidra operations (disassembly, decompilation, xrefs, strings, dangerous-call search, comments, signatures, data types, memory reads) already exist as library scripts. Run them with script_library action=run (use programPath for another program in the project). Do not compile a new module to reimplement one of those tasks.")
        appendLine("STOP — before writing or editing module code, strongly read the module-dev skill first:")
        appendLine("  read_skill {\"skillId\": \"module-dev\"}  (or search_skill {\"query\": \"module-dev\"} if unsure)")
        appendLine("It documents the AkibaModule lifecycle, config/table contracts, annotations, cross-module")
        appendLine("references, Plan DSL usage, and how to export/inspect existing module APIs with export_module_sources.")
        appendLine()
        appendLine("Compile a Kotlin AkibaModule from the workspace into a module jar under")
        appendLine("modules/build/. The jar is NOT installed in the module library; run it directly")
        appendLine("from the workspace with run_module {className, jarPath} (or ModuleSpec.jarPath in")
        appendLine("a plan). The user can right-click the jar in the workspace to load it into the")
        appendLine("module library when it should be globally available.")
        appendLine()
        appendLine("Workflow:")
        appendLine("  1. Write the source with write_workspace_file, e.g. modules/MyModule.kt (or pass `source`,")
        appendLine("     or point `sourceDir` at a workspace directory of several .kt files).")
        appendLine("  2. Call compile_module with sourcePath/sourceDir (or source). It compiles with the")
        appendLine("     embedded Kotlin compiler, packages the main class with its manifest and sources,")
        appendLine("     and returns jarPath.")
        appendLine("  3. Call run_module with className and the returned jarPath to run it on the current")
        appendLine("     program (or pass targetId/configJson).")
        appendLine()
        appendLine("A module source must define a class extending AkibaModule, with a primary constructor")
        appendLine("compatible with callModule (id, program, consoleLogLevel, fileLogLevel, tableName):")
        appendLine("```kotlin")
        appendLine("package org.iotsplab.akiba.process")
        appendLine()
        appendLine("import ghidra.program.model.listing.Program")
        appendLine("import org.apache.logging.log4j.Level")
        appendLine("import org.iotsplab.akiba.module.AkibaModule")
        appendLine("import org.iotsplab.akiba.utils.DoNotCreateTable")
        appendLine()
        appendLine("@DoNotCreateTable")
        appendLine("class MyModule(")
        appendLine("    id: Int,")
        appendLine("    program: Program?,")
        appendLine("    consoleLogLevel: Level = Level.INFO,")
        appendLine("    fileLogLevel: Level = Level.INFO,")
        appendLine("    tableName: String? = null,")
        appendLine(") : AkibaModule(")
        appendLine("    id = id,")
        appendLine("    program = program,")
        appendLine("    consoleLogLevel = consoleLogLevel,")
        appendLine("    fileLogLevel = fileLogLevel,")
        appendLine("    tableName = tableName,")
        appendLine(") {")
        appendLine("    override suspend fun startProcess() {")
        appendLine("        logger.info(\"functions={}\", program?.functionManager?.functionCount)")
        appendLine("    }")
        appendLine("}")
        appendLine("```")
        appendLine()
        appendLine("Notes:")
        appendLine("- Module annotations live in package org.iotsplab.akiba.utils:")
        appendLine("  import org.iotsplab.akiba.utils.DoNotCreateTable")
        appendLine("  import org.iotsplab.akiba.utils.WithTableColumn")
        appendLine("  import org.iotsplab.akiba.utils.WithConfigClass")
        appendLine("- Use @DoNotCreateTable only when the module returns no result. If result() returns")
        appendLine("  mapOf(\"functions\" to n), declare ALL keys on the CLASS with")
        appendLine("  @WithTableColumn(\"functions\", \"bigint\") — the annotation targets the class, never")
        appendLine("  result(). Every key must match a declared column and its SQL type.")
        appendLine("- Add @WithConfigClass(MyConfig::class) against a data class to accept run_module configJson.")
        appendLine("- The source is compiled against framework/Ghidra/Kotlin stdlib classes already on")
        appendLine("  the runtime classpath; external Gradle dependencies are not bundled by this tool.")
        appendLine("- The compiled jar stays in the workspace under modules/build/ for inspection.")
    },
    parameters = listOf(
        ToolParameter(
            "sourcePath", "string",
            "Workspace-relative path of a Kotlin module source file, e.g. modules/MyModule.kt. " +
                "Mutually exclusive with `source` and `sourceDir`.",
            required = false,
        ),
        ToolParameter(
            "sourceDir", "string",
            "Workspace-relative directory containing one or more Kotlin source files; all `.kt` " +
                "files below it are compiled together. Mutually exclusive with `source` and `sourcePath`.",
            required = false,
        ),
        ToolParameter(
            "source", "string",
            "Full Kotlin source of an AkibaModule subclass. Saved to modules/<ClassName>.kt in the " +
                "workspace before compiling. Mutually exclusive with `sourcePath` and `sourceDir`.",
            required = false,
        ),
        ToolParameter(
            "className", "string",
            "Fully-qualified (or simple) class name of the AkibaModule. Defaults to the first " +
                "AkibaModule/AgentModule subclass declared in the source.",
            required = false,
        ),
        ToolParameter(
            "version", "string",
            "Module-Version manifest value. Default 1.0.",
            required = false,
        ),
        ToolParameter(
            "description", "string",
            "Module-Description manifest value.",
            required = false,
        ),
    ),
) { args ->
    val mapper = AkibaJson.mapper
    val workspaceRoot = parent.workspaceDir.normalize()
    val inlineSource = (args["source"] as? String)?.takeIf { it.isNotBlank() }
    val requestedPath = (args["sourcePath"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
    val requestedDir = (args["sourceDir"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
    val requestedClass = (args["className"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
    val version = ((args["version"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: "1.0")
        .replace(Regex("""[^A-Za-z0-9._-]"""), "_")
        .takeIf { it.isNotEmpty() } ?: "1.0"
    val description = (args["description"] as? String).orEmpty()
    val owner = username?.trim()?.takeIf { it.isNotEmpty() } ?: "akiba"

    val inputKinds = listOfNotNull(
        inlineSource?.let { "source" },
        requestedPath?.let { "sourcePath" },
        requestedDir?.let { "sourceDir" },
    )
    if (inputKinds.size > 1) {
        return@Tool "Error: pass only one of 'source', 'sourcePath' or 'sourceDir' (got ${inputKinds.joinToString(", ")})"
    }
    if (inputKinds.isEmpty()) {
        return@Tool "Error: provide 'source' (inline Kotlin), 'sourcePath' (one .kt file) or 'sourceDir' (a folder of .kt files)"
    }

    fun fail(message: String, jarPath: String? = null): String = mapper.writeValueAsString(
        buildMap {
            put("success", false)
            put("error", message)
            if (jarPath != null) put("jarPath", jarPath)
            if (requestedPath != null) put("sourcePath", requestedPath)
            if (requestedDir != null) put("sourceDir", requestedDir)
            if (requestedClass != null) put("className", requestedClass)
        }
    )

    fun classNameFor(sources: Map<String, String>): String? = when {
        requestedClass == null -> ModuleCompiler.detectMainClass(sources)
        requestedClass.contains('.') -> requestedClass
        else -> {
            val pkg = sources.values.firstNotNullOfOrNull { ModuleCompiler.packageName(it) }
            pkg?.let { "$it.$requestedClass" } ?: requestedClass
        }
    }

    val sources = LinkedHashMap<String, String>()
    val displayPaths = LinkedHashMap<String, String>()
    var writtenSource: String? = null
    var displayRoot: String? = null
    when {
        requestedPath != null -> {
            val clean = requestedPath.removePrefix("/")
            val candidate = workspaceRoot.resolve(clean).normalize()
            if (!candidate.startsWith(workspaceRoot)) {
                return@Tool fail("'$requestedPath' is outside the workspace")
            }
            if (!Files.isRegularFile(candidate)) {
                return@Tool fail("'$requestedPath' does not exist in the workspace")
            }
            if (!candidate.fileName.toString().endsWith(".kt")) {
                return@Tool fail("'$requestedPath' must be a .kt source file")
            }
            val key = candidate.fileName.toString()
            sources[key] = Files.readString(candidate)
            displayPaths[key] = clean
        }
        requestedDir != null -> {
            val clean = requestedDir.trimEnd('/').removePrefix("/")
            val dir = workspaceRoot.resolve(clean).normalize()
            if (!dir.startsWith(workspaceRoot)) {
                return@Tool fail("'$requestedDir' is outside the workspace")
            }
            if (!Files.isDirectory(dir)) {
                return@Tool fail("'$requestedDir' is not a directory in the workspace")
            }
            val files = try {
                Files.walk(dir).use { stream ->
                    stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".kt") }
                        .sorted().toList()
                }
            } catch (e: Exception) {
                return@Tool fail("Could not read '$requestedDir': ${e.message ?: e.javaClass.simpleName}")
            }
            if (files.isEmpty()) {
                return@Tool fail("'$requestedDir' contains no .kt files")
            }
            files.forEach { file ->
                val rel = dir.relativize(file).toString().replace('\\', '/')
                val display = if (clean.isEmpty()) rel else "$clean/$rel"
                sources[rel] = Files.readString(file)
                displayPaths[rel] = display
            }
            displayRoot = clean
        }
        else -> {
            val placeholder = "Inline.kt"
            sources[placeholder] = inlineSource!!
            displayPaths[placeholder] = "modules/<ClassName>.kt"
        }
    }

    val fqcn = classNameFor(sources)
        ?: return@Tool fail(
            "Could not determine the AkibaModule class name from the source. " +
                "Declare a class extending AkibaModule, or pass `className`."
        )
    val simpleName = fqcn.substringAfterLast('.')
    if (simpleName.isBlank() || !Regex("""\w+""").matches(simpleName)) {
        return@Tool fail("Invalid class name '$fqcn'")
    }

    if (inlineSource != null) {
        val key = "$simpleName.kt"
        val saved = "modules/$key"
        val sourceMap = LinkedHashMap<String, String>()
        val displayMap = LinkedHashMap<String, String>()
        sourceMap[key] = inlineSource
        displayMap[key] = saved
        sources.clear(); sources.putAll(sourceMap)
        displayPaths.clear(); displayPaths.putAll(displayMap)
        val target = workspaceRoot.resolve(saved).normalize()
        if (!target.startsWith(workspaceRoot)) return@Tool fail("Could not resolve source path")
        try {
            Files.createDirectories(target.parent)
            Files.writeString(target, inlineSource)
            writtenSource = saved
        } catch (e: Exception) {
            return@Tool fail("Could not save source to $saved: ${e.message}")
        }
    }

    val installedModules = runCatching { ModuleJarManager.listModules(owner) }.getOrDefault(emptyList())
    val compiled = try {
        ModuleCompiler.compile(
            sources,
            displayPaths,
            fqcn,
            additionalDependencies = installedModules.map { Path.of(it.jarPath) },
        )
    } catch (e: CompilationException) {
        val diagnostics = e.message.orEmpty()
        val hint = if (diagnostics.contains("unresolved reference", ignoreCase = true) ||
            diagnostics.contains("inapplicable candidate", ignoreCase = true)) {
            val available = installedModules.map { it.mainClassName }.sorted()
                .joinToString(", ").ifEmpty { "(no installed modules)" }
            "\nHint: unresolved references usually mean a required module jar is missing from modules/ " +
                "(or the code uses a compile-time API of another module). Installed modules on the " +
                "compile classpath: $available. Install the missing dependency jar(s) into modules/ " +
                "and retry, or call other modules by class name with callModule at runtime."
        } else ""
        return@Tool fail("Module compilation failed: $diagnostics$hint")
    } catch (e: Throwable) {
        return@Tool fail("Module compilation failed: ${e.javaClass.simpleName}: ${e.message}")
    }

    val jarRel = "modules/build/amod-$simpleName-$version.jar"
    val jarPath = workspaceRoot.resolve(jarRel).normalize()
    if (!jarPath.startsWith(workspaceRoot)) return@Tool fail("Could not resolve output jar path")
    val mainKey = sources.keys.firstOrNull { key ->
        sources[key]?.let { text ->
            Regex("""\bclass\s+$simpleName\b""").containsMatchIn(text)
        } == true
    } ?: sources.keys.first()
    val sourceEntry = "sources/$simpleName/$mainKey"
    val sourceEntries = sources.map { (key, text) -> "sources/$simpleName/$key" to text }.toMap()
    val sourceFiles = displayPaths.values.toList()
    val tempJar = try {
        Files.createDirectories(jarPath.parent)
        Files.createTempFile(jarPath.parent, ".amod-", ".jar")
    } catch (e: Exception) {
        return@Tool fail("Could not create output jar: ${e.message}")
    }
    try {
        try {
            ModuleCompiler.writeJar(
                compiled,
                tempJar,
                version = version,
                author = owner,
                description = description,
                // Same layout as Gradle's `-PakibaPackSources=true` jars.
                sources = sourceEntries,
            )
            ModuleCompiler.verifyJar(tempJar, fqcn)
        } catch (e: Throwable) {
            return@Tool fail(
                "Module packaging failed: ${e.javaClass.simpleName}: ${e.message}",
            )
        }
        try {
            Files.move(
                tempJar, jarPath,
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tempJar, jarPath, StandardCopyOption.REPLACE_EXISTING)
        }
    } finally {
        Files.deleteIfExists(tempJar)
    }

    mapper.writeValueAsString(
        buildMap {
            put("success", true)
            put("className", fqcn)
            put("sourcePath", displayPaths[mainKey] ?: mainKey)
            if (displayRoot != null) put("sourceDir", requestedDir)
            if (writtenSource != null) put("writtenSource", writtenSource)
            put("sourceFiles", sourceFiles)
            put("jarPath", jarRel)
            put("sourceEntry", sourceEntry)
            put("loadedIntoLibrary", false)
            put(
                "note",
                "Built at $jarRel in the workspace. Run it directly with " +
                    "run_module {\"className\": \"$fqcn\", \"jarPath\": \"$jarRel\"}. " +
                    "To make it available to list_modules and run_module without jarPath, " +
                    "right-click the jar in the workspace and choose Load into module library."
            )
        }
    )
}
