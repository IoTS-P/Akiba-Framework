package org.iotsplab.akiba.llm.tool.analysis

import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.Path
import java.util.HashSet
import java.util.jar.JarFile
import kotlin.system.measureTimeMillis
import kotlinx.coroutines.runBlocking
import org.iotsplab.akiba.llm.tool.core.Tool
import org.iotsplab.akiba.llm.tool.core.ToolParameter
import org.iotsplab.akiba.managers.WorkspaceManager
import org.iotsplab.akiba.module.AkibaModule
import org.iotsplab.akiba.module.ModuleJarManager
import org.iotsplab.akiba.module.ModuleResults
import org.iotsplab.akiba.module.RuntimeReport
import org.iotsplab.akiba.utils.AkibaJson

/**
 * Create a tool that runs another [AkibaModule] on the current or a different binary.
 *
 * The agent provides the fully-qualified class name of the target module,
 * an optional target binary id (defaults to the current binary), and an
 * optional JSON config snippet. The module is invoked via
 * [AkibaModule.callModule], which handles classpath resolution,
 * lifecycle, and result collection.
 *
 * If [targetId] is specified and differs from the current module's [id],
 * the tool will automatically resolve the corresponding Ghidra [Program]
 * from the project using [AkibaModule.getProgram].
 *
 * The returned string is a JSON object containing:
 * - `success` — whether the module finished without errors
 * - `failureSign` — the module's [AkibaModule.failureSign] value
 * - `data` — the module's [RuntimeReport] data (if any)
 * - `executionTimeMs` — wall-clock time in milliseconds
 */
fun RunModuleTool(parent: AkibaModule): Tool = Tool(
    name = "run_module",
    description = buildString {
        appendLine("Run another analysis module and return its result.")
        appendLine("The module must be a fully-qualified class name of an AkibaModule subclass.")
        appendLine("By default it is loaded from the installed module library. Pass `jarPath` (a")
        appendLine("workspace-relative jar, e.g. modules/build/amod-MyModule-1.0.jar) to run a jar")
        appendLine("built in the workspace without installing it first; className may be omitted then")
        appendLine("and is read from the jar's Main-Class manifest.")
        appendLine("You can optionally pass a target binary ID to run the module on a different binary,")
        appendLine("and a JSON config snippet to configure the module.")
        appendLine("Use this to delegate specialized analysis tasks (e.g. decompilation, ")
        appendLine("string extraction, vulnerability scanning) to purpose-built modules.")
    },
    parameters = listOf(
        ToolParameter(
            "className", "string",
            "Fully-qualified class name of the AkibaModule to run, e.g. 'com.example.DecompileAgent'. " +
                "Optional when jarPath is given (defaults to the jar's Main-Class manifest).",
            required = false
        ),
        ToolParameter(
            "jarPath", "string",
            "Optional workspace-relative module jar to run directly, e.g. " +
                "'modules/build/amod-MyModule-1.0.jar'. Loads from this jar instead of the installed module library.",
            required = false
        ),
        ToolParameter(
            "targetId", "integer",
            "Binary ID to run the module on. Defaults to the current binary.",
            required = false
        ),
        ToolParameter(
            "configJson", "string",
            "Optional JSON config string for the called module. Must match the module's @WithConfigClass schema.",
            required = false
        ),
        ToolParameter(
            "timeout", "integer",
            "Timeout in seconds for the module execution. Default: 180.",
            required = false
        ),
        ToolParameter(
            "skipDbWrite", "boolean",
            "If true, the module will only write results to the in-memory runtime report " +
                "and skip all database operations. Useful when you only need the result returned " +
                "and don't want database side-effects. Default: false.",
            required = false
        )
    )
) { args ->
    val mapper = AkibaJson.mapper
    fun failure(error: String, exceptionType: String? = null, traceback: String? = null): String =
        mapper.writeValueAsString(buildMap {
            put("success", false)
            put("error", error)
            if (exceptionType != null) put("exceptionType", exceptionType)
            if (traceback != null) put("traceback", traceback)
        })

    val requestedClass = (args["className"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
    val requestedJar = (args["jarPath"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
    if (requestedClass == null && requestedJar == null) {
        return@Tool "Error: 'className' parameter is required (or pass 'jarPath' for a workspace module jar)"
    }

    var workspaceJar: Path? = null
    if (requestedJar != null) {
        val root = parent.workspaceDir.normalize()
        val candidate = root.resolve(requestedJar).normalize()
        if (!candidate.startsWith(root)) {
            return@Tool failure("'$requestedJar' is outside the workspace")
        }
        if (!Files.isRegularFile(candidate)) {
            return@Tool failure("Module jar '$requestedJar' does not exist in the workspace")
        }
        if (!candidate.fileName.toString().lowercase().endsWith(".jar")) {
            return@Tool failure("'$requestedJar' is not a .jar file")
        }
        workspaceJar = candidate
    }
    val className = requestedClass ?: run {
        val main = runCatching {
            JarFile(workspaceJar!!.toFile()).use { it.manifest?.mainAttributes?.getValue("Main-Class")?.trim() }
        }.getOrNull()
        main?.takeIf { it.isNotEmpty() }
            ?: return@Tool failure("Could not read Main-Class from '$requestedJar'; pass className")
    }

    val targetId = (args["targetId"] as? Number)?.toInt() ?: parent.resolvedBinaryId
    val configJson = args["configJson"] as? String
    val timeout = (args["timeout"] as? Number)?.toInt() ?: AkibaModule.DEFAULT_TIMEOUT
    val skipDbWrite = args["skipDbWrite"] as? Boolean ?: false

    try {
        var resultJson = ""
        measureTimeMillis {
            runBlocking {
                // Resolve the program for the target binary
                val targetProgram = if (parent.program != null &&
                    (targetId == parent.id || targetId == parent.resolvedBinaryId)) {
                    parent.program!!
                } else {
                    parent.getProgram(targetId)
                        ?: return@runBlocking run {
                            resultJson = mapper.writeValueAsString(mapOf(
                                "success" to false,
                                "error" to "Program not found for binary id=$targetId"
                            ))
                        }
                }

                val instance = parent.callModule(
                    program = targetProgram,
                    mainClassName = className,
                    configJson = configJson,
                    targetId = targetId,
                    timeout = timeout,
                    skipDbWrite = skipDbWrite,
                    moduleJar = workspaceJar
                )

                val report = instance.runtimeReportView
                val success = instance.failureSign == AkibaModule.SUCCESS
                // A module may hand back data; small results are printed, big ones go to a
                // file. Programs that never got a binary id have no table, so this is their
                // only way out.
                val resultText = instance.collectResult(0L).result?.let { payload ->
                    val dir = if (WorkspaceManager.isLogRootDirInitialized)
                        WorkspaceManager.logRootDir.parent.resolve("module-results")
                    else java.nio.file.Path.of(System.getProperty("java.io.tmpdir"), "akiba-module-results")
                    ModuleResults.render(className.substringAfterLast('.'), payload, dir)
                }
                @Suppress("UNCHECKED_CAST")
                val data = report?.get(RuntimeReport.KEY_DATA) as? Map<String, Any?>
                val errMsg = report?.get(RuntimeReport.KEY_ERR_MSG) as? String
                val traceback = report?.get(RuntimeReport.KEY_TRACEBACK) as? String

                resultJson = mapper.writeValueAsString(mapOf(
                    "success" to success,
                    "failureSign" to instance.failureSign,
                    "error" to if (success) null else (errMsg ?: "Module finished with failureSign=${instance.failureSign} but did not report an error message"),
                    "traceback" to traceback,
                    "data" to data,
                    "result" to resultText,
                    "executionTimeMs" to report?.get(RuntimeReport.KEY_EXECUTION_TIME_MS)
                ))
            }
        }
        resultJson
    } catch (e: ModuleJarManager.ModuleDependencyException) {
        mapper.writeValueAsString(mapOf(
            "success" to false,
            "error" to (e.message ?: "Module '$className' has dependency problems"),
            "issues" to e.issues,
            "exceptionType" to e.javaClass.name,
        ))
    } catch (e: ClassNotFoundException) {
        mapper.writeValueAsString(mapOf(
            "success" to false,
            "error" to (e.message?.takeIf { it.isNotBlank() }
                ?: "Module class '$className' not found. Ensure the module jar is in the modules/ directory or pass jarPath for a workspace jar."),
            "exceptionType" to e.javaClass.name,
            "traceback" to tracebackOf(e)
        ))
    } catch (e: IllegalArgumentException) {
        mapper.writeValueAsString(mapOf(
            "success" to false,
            "error" to describeThrowable(e),
            "exceptionType" to rootCause(e).javaClass.name,
            "traceback" to tracebackOf(e)
        ))
    } catch (e: LinkageError) {
        mapper.writeValueAsString(mapOf(
            "success" to false,
            "error" to "Error loading module '$className': ${describeThrowable(e)}",
            "exceptionType" to rootCause(e).javaClass.name,
            "traceback" to tracebackOf(e)
        ))
    } catch (e: Exception) {
        mapper.writeValueAsString(mapOf(
            "success" to false,
            "error" to "Error running module '$className': ${describeThrowable(e)}",
            "exceptionType" to rootCause(e).javaClass.name,
            "traceback" to tracebackOf(e)
        ))
    }
}

private fun rootCause(t: Throwable): Throwable {
    var current = t
    val seen = HashSet<Throwable>()
    while (current.cause != null && current.cause !in seen) {
        seen.add(current)
        current = current.cause!!
    }
    return current
}

private fun describeThrowable(t: Throwable): String {
    val root = rootCause(t)
    val message = root.message?.takeIf { it.isNotBlank() }
        ?: t.message?.takeIf { it.isNotBlank() }
    return if (message != null) {
        "${root.javaClass.simpleName}: $message"
    } else {
        root.javaClass.name
    }
}

private fun tracebackOf(t: Throwable): String {
    val sw = StringWriter()
    t.printStackTrace(PrintWriter(sw))
    return sw.toString()
}
