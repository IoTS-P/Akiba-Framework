package org.iotsplab.akiba.llm.tool.analysis

import org.iotsplab.akiba.llm.tool.core.Tool
import org.iotsplab.akiba.utils.ProcedureArgumentsDeserializer
import org.iotsplab.akiba.utils.AkibaJson

/**
 * Create a tool that lists all available AkibaModule classes that
 * can be invoked via `run_module`.
 *
 * The tool reads the module registry ([ProcedureArgumentsDeserializer.allModules])
 * which is populated at startup by scanning the `modules/` directory for jar
 * files with a `Main-Class` manifest attribute.
 *
 * Returns a JSON array of objects, each containing:
 * - `className` — the fully-qualified class name
 * - `jarFile` — the jar file that provides this module
 */
fun ListModulesTool(): Tool = Tool(
    name = "list_modules",
    description = buildString {
        appendLine("List all available analysis modules that can be invoked via `run_module`.")
        appendLine("Each entry includes the fully-qualified class name and the source jar file.")
        appendLine("Use this to discover which modules are available before calling `run_module`.")
    },
    parameters = emptyList(),
    saveOutputFile = false,
) {
    val mapper = AkibaJson.mapper

    try {
        ProcedureArgumentsDeserializer.peekAllModules()
        val modules = ProcedureArgumentsDeserializer.allModules.map { (className, path) ->
            val missing = ProcedureArgumentsDeserializer.missingModuleDependencies(path)
            buildMap {
                put("className", className)
                put("jarFile", path.fileName.toString())
                if (missing.isNotEmpty()) put("missingDependencies", missing)
            }
        }
        mapper.writeValueAsString(modules)
    } catch (e: Exception) {
        "Error listing modules: ${e.message}"
    }
}
