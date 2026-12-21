package org.iotsplab.akiba.llm.tool.analysis

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.jar.JarFile
import org.iotsplab.akiba.llm.tool.core.Tool
import org.iotsplab.akiba.llm.tool.core.ToolParameter
import org.iotsplab.akiba.module.AkibaModule
import org.iotsplab.akiba.module.ModuleJarManager
import org.iotsplab.akiba.utils.AkibaJson

private data class ExportedModule(
    val className: String,
    val jarFile: String,
    val files: List<String>,
)

/**
 * Export the embedded Kotlin source files of installed modules into a workspace directory.
 *
 * Module jars built with `-PakibaPackSources=true` (and jars built by `compile_module`)
 * carry their source under `sources/<ModuleName>/...`. A conversation cannot read files
 * under the server's `modules/` directory directly through the workspace tools, so this
 * tool copies those entries into the conversation's workspace where `read_workspace_file`,
 * `list_workspace_dir`, and `grep_workspace` can inspect them.
 */
fun ExportModuleSourcesTool(parent: AkibaModule, username: String? = null): Tool = Tool(
    name = "export_module_sources",
    description = buildString {
        appendLine("Export the source code of installed Akiba modules into a directory in this workspace.")
        appendLine("Use this before writing a module or calling another module from a module:")
        appendLine("it lets you read existing modules' classes, APIs, annotations and config/table contracts")
        appendLine("with the normal workspace tools (read_workspace_file, list_workspace_dir, grep_workspace).")
        appendLine()
        appendLine("It reads the `sources/...` entries embedded in each module jar (Gradle jars built with")
        appendLine("`-PakibaPackSources=true` and jars produced by `compile_module`) and writes them under")
        appendLine("<outputDir>/<ModuleName>/... in the workspace. It does not read files outside the")
        appendLine("installed module jars. Modules whose jars carry no source are listed in")
        appendLine("`skippedModulesWithoutSources` instead of failing the whole export.")
        appendLine()
        appendLine("Read the `module-dev` skill first for module development guidance.")
    },
    parameters = listOf(
        ToolParameter(
            "outputDir", "string",
            "Workspace-relative directory to export sources into. Default `module-sources`. " +
                "Existing files under it are overwritten; paths outside the workspace are rejected.",
            required = false,
        ),
        ToolParameter(
            "className", "string",
            "Optional fully-qualified or simple class name of one module to export. Omit to export " +
                "every available module (same registry as list_modules).",
            required = false,
        ),
    ),
) { args ->
    val mapper = AkibaJson.mapper
    val workspaceRoot = parent.workspaceDir.normalize()
    val rawDir = (args["outputDir"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: "module-sources"
    val cleanDir = rawDir.removePrefix("/")
    val requestedClass = (args["className"] as? String)?.trim()?.takeIf { it.isNotEmpty() }

    fun fail(message: String, extra: Map<String, Any?> = emptyMap()): String =
        mapper.writeValueAsString(
            buildMap {
                put("success", false)
                put("error", message)
                put("outputDir", rawDir)
                putAll(extra)
            }
        )

    if (cleanDir.contains('\u0000') || cleanDir.split('/', '\\').any { it == ".." }) {
        return@Tool fail("'$rawDir' is outside the workspace")
    }
    val outputRoot = workspaceRoot.resolve(cleanDir).normalize()
    if (!outputRoot.startsWith(workspaceRoot)) {
        return@Tool fail("'$rawDir' is outside the workspace")
    }
    if (Files.exists(outputRoot) && !Files.isDirectory(outputRoot)) {
        return@Tool fail("'$rawDir' exists in the workspace but is not a directory")
    }

    val owner = username?.trim()?.takeIf { it.isNotEmpty() } ?: "akiba"
    val allModules = ModuleJarManager.listModules(owner)
    val selected = if (requestedClass == null) {
        allModules
    } else {
        allModules.filter { entry ->
            entry.mainClassName.equals(requestedClass, ignoreCase = true) ||
                entry.mainClassName.substringAfterLast('.').equals(requestedClass, ignoreCase = true)
        }
    }
    if (selected.isEmpty()) {
        val available = allModules.map { it.mainClassName }.sorted()
        return@Tool fail(
            if (requestedClass == null) "No installed modules found for user '$owner'"
            else "Module '$requestedClass' not found on this instance",
            mapOf("availableModules" to available),
        )
    }

    val exported = mutableListOf<ExportedModule>()
    val skipped = mutableListOf<Map<String, String>>()
    val failed = mutableListOf<Map<String, String>>()

    for (entry in selected) {
        val jarPath = File(entry.jarPath)
        val sourceEntries = try {
            JarFile(jarPath).use { jar ->
                jar.entries().asSequence()
                    .filter { e ->
                        !e.isDirectory && e.name.startsWith("sources/") && e.name.length > "sources/".length
                    }
                    .toList()
            }
        } catch (e: Exception) {
            failed += mapOf(
                "className" to entry.mainClassName,
                "jarFile" to entry.jarFileName,
                "error" to (e.message ?: e.javaClass.simpleName),
            )
            continue
        }
        if (sourceEntries.isEmpty()) {
            skipped += mapOf(
                "className" to entry.mainClassName,
                "jarFile" to entry.jarFileName,
                "reason" to "jar has no sources/ entries; rebuild with -PakibaPackSources=true",
            )
            continue
        }

        val simpleName = entry.mainClassName.substringAfterLast('.')
        val files = mutableListOf<String>()
        var moduleFailed: String? = null
        try {
            JarFile(jarPath).use { jar ->
                for (sourceEntry in sourceEntries) {
                    val inner = sourceEntry.name.removePrefix("sources/").trimStart('/')
                    if (inner.isBlank()) continue
                    val segments = inner.split('/', '\\')
                    if (segments.any { it == ".." || it == "." } || inner.contains('\u0000')) continue
                    // Jars normally already carry sources/<ModuleName>/...; accept both
                    // layouts and keep the module name in the destination either way.
                    val relative = if (inner.startsWith("$simpleName/")) inner else "$simpleName/$inner"
                    val dest = outputRoot.resolve(relative).normalize()
                    if (!dest.startsWith(outputRoot)) continue
                    Files.createDirectories(dest.parent)
                    jar.getInputStream(sourceEntry).use { input ->
                        Files.copy(input, dest, StandardCopyOption.REPLACE_EXISTING)
                    }
                    files += workspaceRoot.relativize(dest).toString().replace(File.separatorChar, '/')
                }
            }
        } catch (e: Exception) {
            moduleFailed = e.message ?: e.javaClass.simpleName
        }
        if (moduleFailed != null) {
            failed += mapOf(
                "className" to entry.mainClassName,
                "jarFile" to entry.jarFileName,
                "error" to moduleFailed,
            )
        } else if (files.isNotEmpty()) {
            exported += ExportedModule(entry.mainClassName, entry.jarFileName, files.sorted())
        } else {
            skipped += mapOf(
                "className" to entry.mainClassName,
                "jarFile" to entry.jarFileName,
                "reason" to "jar has only empty or unsafe sources/ entries",
            )
        }
    }

    if (exported.isEmpty()) {
        return@Tool fail(
            "No module sources were exported",
            mapOf(
                "skippedModulesWithoutSources" to skipped,
                "failedModules" to failed,
            ),
        )
    }

    val outputRelative = workspaceRoot.relativize(outputRoot).toString()
        .replace(File.separatorChar, '/')
        .ifBlank { "." }

    mapper.writeValueAsString(
        mapOf(
            "success" to true,
            "outputDir" to outputRelative,
            "exportedModules" to exported.map { module ->
                mapOf(
                    "className" to module.className,
                    "jarFile" to module.jarFile,
                    "files" to module.files,
                )
            },
            "totalFiles" to exported.sumOf { it.files.size },
            "skippedModulesWithoutSources" to skipped,
            "failedModules" to failed,
            "note" to "Read exported files with read_workspace_file / grep_workspace; " +
                "rebuild source-less module jars with -PakibaPackSources=true to export them too.",
        )
    )
}
