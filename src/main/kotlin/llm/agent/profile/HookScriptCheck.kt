package org.iotsplab.akiba.llm.agent.profile

import org.iotsplab.akiba.script.CompilationException
import org.iotsplab.akiba.script.ScriptCompiler

/** One complaint from the Kotlin compiler, with the line when it named one. */
data class HookProblem(val line: Int?, val message: String)

/**
 * Compiles a hooks script without installing it.
 *
 * Whether a script compiles is a question the reader should get an answer to while looking at
 * the code, not a line in a log the next day after a turn quietly ran without hooks.
 */
object HookScriptCheck {

    /** The class name a hooks script must define; the compiler needs one to name the file. */
    const val CLASS_NAME = "Hooks"

    /** Empty when the script compiles. */
    fun check(source: String): List<HookProblem> {
        if (source.isBlank()) return emptyList()
        return try {
            ScriptCompiler.compile(source, CLASS_NAME)
            emptyList()
        } catch (e: CompilationException) {
            problemsIn(e.message.orEmpty())
        } catch (e: Throwable) {
            listOf(HookProblem(null, e.message ?: e::class.simpleName ?: "the script did not compile"))
        }
    }

    /**
     * Reads the compiler's own report.
     *
     * Lines look like `Hooks.kt:12:5: error: unresolved reference 'x'.` — the file name and
     * column are noise here, the line and the sentence are what the reader needs.
     */
    internal fun problemsIn(report: String): List<HookProblem> {
        val problems = report.lineSequence()
            .mapNotNull { DIAGNOSTIC_PATTERN.find(it.trim()) }
            .map { match ->
                HookProblem(
                    line = match.groupValues[1].toIntOrNull(),
                    message = match.groupValues[2].trim(),
                )
            }
            .toList()
        if (problems.isNotEmpty()) return problems
        // Anything the compiler said that does not match the shape is still worth showing.
        val fallback = report.trim().takeIf { it.isNotEmpty() }
        return listOf(HookProblem(null, fallback ?: "the script did not compile"))
    }

    /** `Hooks.kt:LINE:COL: error: text` */
    private val DIAGNOSTIC_PATTERN = Regex("""^\S+\.kt:(\d+):\d+: error: (.+)$""")
}
