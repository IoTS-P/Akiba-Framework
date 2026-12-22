package org.iotsplab.akiba.llm.tool.analysis

import org.apache.logging.log4j.LogManager

import com.fasterxml.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.measureTimeMillis
import kotlinx.coroutines.runBlocking
import org.iotsplab.akiba.data.database.AgentDatabaseClient
import org.iotsplab.akiba.llm.tool.core.Tool
import org.iotsplab.akiba.llm.tool.core.ToolCallParser
import org.iotsplab.akiba.llm.tool.core.ToolParameter
import org.iotsplab.akiba.module.AkibaModule
import org.iotsplab.akiba.module.RuntimeReport
import org.iotsplab.akiba.script.CompilationException
import org.iotsplab.akiba.script.ScriptCompiler
import org.iotsplab.akiba.script.ScriptInstance
import org.iotsplab.akiba.utils.AkibaJson

/** Where ignored failures are reported for this file. */
private val swallowedLog = LogManager.getLogger("RunScriptTool")

/**
 * Create a tool that dynamically compiles and runs a Kotlin script.
 *
 * The agent supplies the full source of a class extending `AkibaScript`; the
 * tool compiles it at runtime, loads it in an **isolated ClassLoader**,
 * instantiates it, runs [AkibaScript.execute], and returns the output plus any
 * structured data from the RuntimeReport.
 *
 * ### ClassLoader isolation
 *
 * Each invocation creates a fresh [ScriptInstance] with its own
 * [ScriptClassLoader][org.iotsplab.akiba.script.ScriptClassLoader], so
 * successive calls with the same class name do not conflict and the script can
 * be "hot-reloaded" without restarting the agent.
 *
 * ### Script requirements
 *
 * The source must define a **single class** extending `AkibaScript` that
 * overrides `execute()`:
 *
 * ```kotlin
 * import org.iotsplab.akiba.script.AkibaScript
 *
 * class AnalyzeStrings : AkibaScript() {
 *     override suspend fun execute() {
 *         val listing = program?.listing ?: return
 *         val iter = listing.getDefinedStrings(true)
 *         while (iter.hasNext()) appendLine(iter.next().value)
 *     }
 * }
 * ```
 */
fun RunScriptTool(parent: AkibaModule, agentDbClient: AgentDatabaseClient): Tool = Tool(
    name = "run_script",
    description = buildString {
        appendLine("Compile and run a one-off Kotlin script (class extending AkibaScript) against a program in this conversation's project.")
        appendLine("STOP: before writing a custom script, check script_library for an existing script.")
        appendLine("Standard analysis is already covered there: disassemble_function, decompile_function, get_xrefs,")
        appendLine("search_strings, list_strings, find_dangerous_calls, set_get_comment, manage_func_signature,")
        appendLine("list_functions, binary_info, read_memory, search_memory and more. Use script_library action=search")
        appendLine("and action=run for those tasks instead of reimplementing them with run_script or compile_module.")
        appendLine("Use run_script only for custom analysis logic the library scripts do not cover, or a quick experiment.")
        appendLine("Targeting another program: defaults to the current program. To analyze another program in the")
        appendLine("same project (for example an imported firmware component), pass programPath (e.g. \"2-httpd\") or targetId.")
        appendLine("The script must define a class extending AkibaScript with an execute() method.")
        appendLine("Inside execute(), use `program` to access the Ghidra Program object,")
        appendLine("`appendOutput()`/`appendLine()` to produce text output, and `updateData()` for structured results.")
        appendLine("Each run uses an isolated ClassLoader, so class name conflicts are avoided.")
        appendLine()
        appendLine("IMPORTANT: Scripts are written in Kotlin, NOT Java or Jython.")
        appendLine("- `program` is the loaded Ghidra Program (same as `program` in standard Ghidra scripts)")
        appendLine("- All Ghidra API packages (ghidra.program.model.*, ghidra.util.*, etc.) are available")
        appendLine("- Use `appendLine(text)` instead of `println()` — println output is not captured")
        appendLine("- The execute() method is `suspend` but you can call blocking Ghidra APIs directly")
        appendLine("- Add comments for non-obvious Ghidra API usage, hard assumptions, and output structure")
        appendLine("- Keep `saveToLibrary=false` for one-off experiments or scripts with hard-coded addresses/symbols")
        appendLine("- If `saveToLibrary=true`, the source MUST start with metadata comments before imports:")
        appendLine("  // @name: concise_snake_case_name")
        appendLine("  // @author: LLM Agent")
        appendLine("  // @description: reusable task description")
        appendLine("  // @parameters: JSON object schema or none")
        appendLine("- IMPORTANT: You MUST NOT write scripts that invoke the decompiler (DecompInterface,")
        appendLine("  FlatDecompilerAPI, ghidra.app.decompiler.*) before the target function has been")
        appendLine("  disassembled via `disassemble_function`. Decompilation is ONLY allowed AFTER disassembly.")
        appendLine("- The examples below demonstrate Kotlin syntax only; for list-functions, disassembly and")
        appendLine("  dangerous-call search use the existing script_library scripts instead of copying these.")
        appendLine()
        appendLine("=== EXAMPLE 1: List all functions ===")
        appendLine("```kotlin")
        appendLine("import org.iotsplab.akiba.script.AkibaScript")
        appendLine("")
        appendLine("class ListFunctions : AkibaScript() {")
        appendLine("    override suspend fun execute() {")
        appendLine("        val fm = program!!.functionManager")
        appendLine("        val iter = fm.getFunctions(true)")
        appendLine("        var count = 0")
        appendLine("        while (iter.hasNext()) {")
        appendLine("            val func = iter.next()")
        appendLine($$"            appendLine(\"${func.name} @ ${func.entryPoint}\")")
        appendLine("            count++")
        appendLine("        }")
        appendLine($$"        appendLine(\"Total: $count functions\")")
        appendLine("    }")
        appendLine("}")
        appendLine("```")
        appendLine()
        appendLine("=== EXAMPLE 2: Disassemble a function ===")
        appendLine("```kotlin")
        appendLine("import org.iotsplab.akiba.script.AkibaScript")
        appendLine("import ghidra.program.model.lang.Instruction")
        appendLine("")
        appendLine("class DisassembleMain : AkibaScript() {")
        appendLine("    override suspend fun execute() {")
        appendLine("        val listing = program!!.listing")
        appendLine("        val func = program!!.functionManager.getFunctionAt(")
        appendLine("            program!!.minAddress")
        appendLine("        ) ?: run { appendLine(\"No function at min address\"); return }")
        appendLine("        val iter = listing.getInstructions(func.body, true)")
        appendLine("        while (iter.hasNext()) {")
        appendLine("            val inst = iter.next()")
        appendLine($$"            appendLine(\"${inst.address}  ${inst.mnemonicString}  ${inst.defaultOperandRepresentation}\")")
        appendLine("        }")
        appendLine("    }")
        appendLine("}")
        appendLine("```")
        appendLine()
        appendLine("=== EXAMPLE 3: Find calls to dangerous functions ===")
        appendLine("```kotlin")
        appendLine("import org.iotsplab.akiba.script.AkibaScript")
        appendLine("import ghidra.program.model.symbol.ReferenceManager")
        appendLine("")
        appendLine("class FindDangerousCalls : AkibaScript() {")
        appendLine("    override suspend fun execute() {")
        appendLine("        val dangerousFns = listOf(\"gets\", \"strcpy\", \"sprintf\", \"strcat\", \"scanf\")")
        appendLine("        val fm = program!!.functionManager")
        appendLine("        val iter = fm.getFunctions(true)")
        appendLine("        while (iter.hasNext()) {")
        appendLine("            val func = iter.next()")
        appendLine("            if (func.name in dangerousFns) {")
        appendLine("                val refs = program!!.referenceManager")
        appendLine("                    .getReferencesTo(func.entryPoint)")
        appendLine($$"                appendLine(\"${func.name} @ ${func.entryPoint} — called from:\")")
        appendLine("                refs.forEach { ref ->")
        appendLine("                    val caller = fm.getFunctionContaining(ref.fromAddress)")
        appendLine($$"                    appendLine(\"  ${caller?.name ?: \"unknown\"} @ ${ref.fromAddress}\")")
        appendLine("                }")
        appendLine("            }")
        appendLine("        }")
        appendLine("    }")
        appendLine("}")
        appendLine("```")
    },
    parameters = listOf(
        ToolParameter(
            "source", "string",
            "Full Kotlin source code of the script. Must define a class extending AkibaScript " +
                "with `override suspend fun execute()`. Use appendLine() for output. " +
                "Mutually exclusive with `scriptPath`.",
            required = false
        ),
        ToolParameter(
            "scriptPath", "string",
            "Workspace-relative path of a previously saved script, e.g. scripts/AnalyzeStrings.kts. " +
                "Read the file and run it, so an earlier script can be edited and re-run without " +
                "pasting the whole source again. Mutually exclusive with `source`.",
            required = false
        ),
        ToolParameter(
            "className", "string",
            "Simple class name for the script (must match the class name in source). " +
                "Defaults to 'AkibaDynamicScript'.",
            required = false
        ),
        ToolParameter(
            "targetId", "integer",
            "Binary ID to run the script on. Defaults to the current binary. Prefer programPath when you know the project-relative path.",
            required = false
        ),
        ToolParameter(
            "programPath", "string",
            "Optional project-relative path of another program in this conversation's project (for example '2-httpd'). Runs the script on that program instead of the current one. Do not combine with targetId.",
            required = false
        ),
        ToolParameter(
            "saveToLibrary", "boolean",
            "If true, save this script to the script library for future reuse (author='LLM Agent'). " +
            "Only set this to true after the script runs successfully and performs a useful, reusable task. " +
            "Do NOT save one-off scripts with hard-coded addresses, symbol names, binary-specific constants, or experimental code. " +
            "Saved scripts must start with // @name, // @author, // @description, and // @parameters metadata comments. " +
            "Note: a script can only be overwritten by the same author. You cannot overwrite scripts authored by 'Akiba'. " +
            "Defaults to false.",
            required = false
        ),
        ToolParameter(
            "description", "string",
            "Description of what the script does. Required when saveToLibrary is true.",
            required = false
        )
    )
) { args ->
    val inlineSource = (args["source"] as? String)?.takeIf { it.isNotBlank() }
    val requestedPath = (args["scriptPath"] as? String)?.trim()?.takeIf { it.isNotEmpty() }

    if (inlineSource != null && requestedPath != null) {
        return@Tool "Error: pass either 'source' or 'scriptPath', not both"
    }
    if (inlineSource == null && requestedPath == null) {
        return@Tool "Error: provide 'source' (inline Kotlin) or 'scriptPath' (a script already in the workspace)"
    }

    val workspaceRoot: Path = parent.workspaceDir

    // A script read from the workspace is the source of truth: it was saved by an
    // earlier run so that the agent can edit it in place and run it again.
    val source: String = if (requestedPath != null) {
        val candidate = workspaceRoot.resolve(requestedPath).normalize()
        if (!candidate.startsWith(workspaceRoot.normalize())) {
            return@Tool "Error: '$requestedPath' is outside the workspace"
        }
        if (!Files.isRegularFile(candidate)) {
            return@Tool "Error: '$requestedPath' does not exist in the workspace"
        }
        Files.readString(candidate)
    } else {
        inlineSource!!
    }

    val declaredClass = Regex("""\bclass\s+(\w+)""").find(source)?.groupValues?.get(1)
    val className = args["className"] as? String ?: declaredClass ?: "AkibaDynamicScript"
    var targetId = (args["targetId"] as? Number)?.toInt() ?: parent.id
    val programPath = (args["programPath"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
    val saveToLibrary = args["saveToLibrary"] as? Boolean ?: false
    val scriptDescription = args["description"] as? String ?: ""

    val mapper = AkibaJson.mapper

    // -----------------------------------------------------------------
    //  Reverse-mistake guard: the LLM sometimes puts a tool_call JSON in
    //  `source` instead of Kotlin.  Without this guard the compile fails
    //  with a generic "missing class" error and the LLM loops on the same
    //  mistake, so bail out early with a hint pointing at the correct
    //  shape: tool calls belong in the Action JSON.
    // -----------------------------------------------------------------
    val mistakenlyWrappedTool = ToolCallParser.looksLikeToolCallJson(source)
    if (mistakenlyWrappedTool != null) {
        return@Tool mapper.writeValueAsString(mapOf(
            "success" to false,
            "error" to "The 'source' parameter of run_script must be Kotlin source code (a class " +
                "extending AkibaScript). The provided value looks like a tool_call JSON for " +
                "'$mistakenlyWrappedTool' — the LLM is treating a script run as a tool call.",
            "hint" to "If you wanted to invoke '$mistakenlyWrappedTool', emit it as a separate " +
                "Action tool_call JSON block in the same response. Do NOT wrap tool calls inside " +
                "the `source` field of run_script; that field is compiled as Kotlin code and will " +
                "fail with a syntax error. To write a script, the `source` MUST define a class " +
                "extending AkibaScript, e.g.:\n" +
                "```kotlin\nimport org.iotsplab.akiba.script.AkibaScript\n\n" +
                "class MyScript : AkibaScript() {\n" +
                "    override suspend fun execute() { /* your logic */ }\n" +
                "}\n```",
            "remediation" to "emit '${mistakenlyWrappedTool}' as its own tool_call block"
        ))
    }

    if (saveToLibrary) {
        val metadataError = validateLibraryScriptMetadata(source)
        if (metadataError != null) {
            return@Tool "Error: saveToLibrary=true requires reusable script metadata: $metadataError"
        }
    }

    // The source is saved before it is compiled: a script that fails is exactly the
    // one the agent wants to open, fix and run again.
    val savedRelative = "scripts/$className.kts"
    try {
        val scriptsDir = workspaceRoot.resolve("scripts")
        Files.createDirectories(scriptsDir)
        Files.writeString(scriptsDir.resolve("$className.kts"), source)
    } catch (e: Exception) {
        swallowedLog.warn("execute: {}", e.message)
    }

    // 1. Record the run in the per-instance DB only when the script is meant to be kept.
    //    Every probe used to land here, and the library filled with one-off scripts.
    var executionId: Int? = null
    var scriptDbId: Int = -1
    if (saveToLibrary) try {
        scriptDbId = agentDbClient.createScript(
            name = className,
            code = source,
            saveResult = true,
            maxOutputSize = 10 * 1024 * 1024
        )
        executionId = agentDbClient.createScriptExecution(scriptDbId, targetId)
        agentDbClient.updateScriptExecution(executionId, null, "running", null)
    } catch (e: Exception) {
        swallowedLog.warn("execute: {}", e.message)
        // Recording is best-effort; don't block execution if it fails
    }

    // 2. Validate
    val validationIssues = ScriptCompiler.validate(source)
    if (validationIssues.isNotEmpty()) {
        val errorMsg = "Validation failed: ${validationIssues.joinToString("; ")}"
        try {
            if (executionId != null) {
                agentDbClient.updateScriptExecution(executionId, null, "failed", errorMsg)
            }
        } catch (e: Exception) {
            swallowedLog.warn("execute: {}", e.message)
        }
        return@Tool "Error: script validation failed: ${validationIssues.joinToString("; ")}" +
            "\nThe source is saved at $savedRelative — edit it there and re-run with scriptPath."
    }

    // 3. Resolve program
    val targetProgram = if (programPath != null) {
        parent.getProgramByPath(programPath)
            ?: run {
                try {
                    if (executionId != null) {
                        agentDbClient.updateScriptExecution(
                            executionId, null, "failed", "Program not found at path '$programPath'"
                        )
                    }
                } catch (e: Exception) {
                    swallowedLog.warn("execute: {}", e.message)
                }
                return@Tool mapper.writeValueAsString(mapOf(
                    "success" to false,
                    "error" to "Program not found at path '$programPath' in this conversation's project"
                ))
            }
    } else if (targetId == parent.id) {
        parent.program
    } else {
        parent.getProgram(targetId)
            ?: run {
                try {
                    if (executionId != null) {
                        agentDbClient.updateScriptExecution(
                            executionId, null, "failed", "Program not found for binary id=$targetId"
                        )
                    }
                } catch (e: Exception) {
                    swallowedLog.warn("execute: {}", e.message)
                }
                return@Tool mapper.writeValueAsString(mapOf(
                    "success" to false,
                    "error" to "Program not found for binary id=$targetId"
                ))
            }
    }
    if (programPath != null) {
        targetId = targetProgram?.let {
            org.iotsplab.akiba.managers.ProgramIdentity.readBinaryId(it)?.toInt()
        } ?: parent.id
    }

    // 4. Compile, load, run
    try {
        var resultJson = ""

        val totalElapsed = measureTimeMillis {
            runBlocking {
                val instance = ScriptInstance.compile(source, className)

                val script = instance.newInstance(
                    binaryId = targetId,
                    program = targetProgram,
                    skipDbWrite = true
                )

                // Run with timeout
                script.startProcess(AkibaModule.DEFAULT_TIMEOUT)

                // A script edits the program in memory; without this the project closes
                // at the end of the turn and the analysis is gone with it.
                val changed = targetProgram?.isChanged() == true
                val saved = org.iotsplab.akiba.managers.WorkspaceManager.saveProgram(targetProgram)
                val report = script.runtimeReportView
                val success = script.failureSign == AkibaModule.SUCCESS
                @Suppress("UNCHECKED_CAST")
                val data = report?.get(RuntimeReport.KEY_DATA) as? Map<String, Any?>

                resultJson = mapper.writeValueAsString(mapOf(
                    "savedTo" to savedRelative,
                    "note" to "The source is saved at $savedRelative in the workspace. " +
                        "To change it, edit that file and call run_script again with " +
                        "{scriptPath: \"$savedRelative\"} — there is no need to paste the source.",
                    "success" to success,
                    "failureSign" to script.failureSign,
                    "output" to script.getOutput(),
                    "data" to data,
                    "programSaved" to if (changed) saved else null,
                    "executionTimeMs" to report?.get(RuntimeReport.KEY_EXECUTION_TIME_MS),
                    "totalTimeMs" to 0L  // placeholder, overwritten below
                ))
            }
        }
        // Patch the totalTimeMs into the result
        val finalResult = try {
            val node = mapper.readTree(resultJson)
            (node as? ObjectNode)?.put("totalTimeMs", totalElapsed)
            node?.toString() ?: resultJson
        } catch (e: Exception) {
            swallowedLog.warn("execute: {}", e.message)
            resultJson
        }

        // Update execution record and script output
        val outputText = (mapper.readTree(finalResult)["output"]?.asText() ?: "").take(10000)
        try {
            if (executionId != null) {
                agentDbClient.updateScriptExecution(executionId, outputText, "completed", null)
            }
        } catch (e: Exception) {
            swallowedLog.warn("execute: {}", e.message)
        }
        try {
            if (scriptDbId >= 0) {
                agentDbClient.updateScriptOutput(scriptDbId, outputText, "completed")
            }
        } catch (e: Exception) {
            swallowedLog.warn("execute: {}", e.message)
        }

        // Save to script library if requested and execution was successful
        if (saveToLibrary) {
            try {
                val resultNode = mapper.readTree(finalResult)
                val success = resultNode["success"]?.asBoolean() ?: false
                if (success) {
                    val libraryName = scriptMetadataValue(source, "name") ?: className
                    val libraryDescription = scriptMetadataValue(source, "description")
                        ?: scriptDescription
                    val libraryAuthor = scriptMetadataValue(source, "author") ?: "LLM Agent"
                    agentDbClient.createScript(
                        name = libraryName,
                        description = libraryDescription,
                        author = libraryAuthor,
                        code = source,
                        language = "kotlin",
                        saveResult = true,
                        maxOutputSize = 10 * 1024 * 1024
                    )
                }
            } catch (e: Exception) {
                swallowedLog.warn("execute: {}", e.message)
            }
        }

        finalResult
    } catch (e: CompilationException) {
        val errorMsg = "Compilation error: ${e.message}"
        try {
            if (executionId != null) agentDbClient.updateScriptExecution(executionId, null, "failed", errorMsg)
            if (scriptDbId >= 0) agentDbClient.updateScriptOutput(scriptDbId, errorMsg, "failed")
        } catch (e: Exception) {
            swallowedLog.warn("execute: {}", e.message)
        }
        // The compiler reports positions in the throwaway copy; the agent's file is the
        // one it saved, so the message names that instead.
        val report = e.message.orEmpty().replace("$className.kt", savedRelative)
        "Error: script compilation failed: $report\nThe source is saved at $savedRelative — edit it there and re-run with scriptPath."
    } catch (e: IllegalStateException) {
        val errorMsg = "Instantiation error: ${e.message}"
        try {
            if (executionId != null) agentDbClient.updateScriptExecution(executionId, null, "failed", errorMsg)
            if (scriptDbId >= 0) agentDbClient.updateScriptOutput(scriptDbId, errorMsg, "failed")
        } catch (e: Exception) {
            swallowedLog.warn("execute: {}", e.message)
        }
        "Error: script instantiation failed: ${e.message}"
    } catch (e: Exception) {
        val errorMsg = "${e.javaClass.simpleName}: ${e.message}"
        try {
            if (executionId != null) agentDbClient.updateScriptExecution(executionId, null, "failed", errorMsg)
            if (scriptDbId >= 0) agentDbClient.updateScriptOutput(scriptDbId, errorMsg, "failed")
        } catch (e: Exception) {
            swallowedLog.warn("execute: {}", e.message)
        }
        "Error running script: ${e.message}"
    }
}

private fun validateLibraryScriptMetadata(source: String): String? {
    val required = listOf("name", "author", "description", "parameters")
    val missing = required.filter { scriptMetadataValue(source, it).isNullOrBlank() }
    if (missing.isNotEmpty()) {
        return "missing ${missing.joinToString(", ")} comments at the top of source"
    }
    return null
}

private fun scriptMetadataValue(source: String, key: String): String? {
    for (line in source.lines()) {
        val trimmed = line.trim()
        if (trimmed.isBlank()) continue
        if (!trimmed.startsWith("//")) return null
        val prefix = "// @$key:"
        if (trimmed.startsWith(prefix)) {
            return trimmed.removePrefix(prefix).trim().takeIf { it.isNotBlank() }
        }
    }
    return null
}
