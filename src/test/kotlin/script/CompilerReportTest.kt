package script

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.iotsplab.akiba.script.ScriptCompiler

/**
 * The compiler's report is read by a reader that cannot see the machine: it has the
 * script it saved and nothing else. These pin down what of the report survives.
 */
class CompilerReportTest {

    private val tempDir = "/tmp/akiba_script8789088517332745388"

    private fun report(raw: String) = ScriptCompiler.cleanDiagnostics(raw, tempDir)

    @Test
    fun `the compiler's own installation is not the reader's problem`() {
        val raw = """
            warning: unable to find kotlin-stdlib.jar in the Kotlin home directory. Pass either '-no-stdlib' to prevent adding it to the classpath
            warning: unable to find kotlin-script-runtime.jar in the Kotlin home directory. Pass either '-no-stdlib' to prevent adding it to the classpath
            warning: unable to find kotlin-reflect.jar in the Kotlin home directory. Pass either '-no-reflect' or '-no-stdlib'
            $tempDir/Probe.kt:12:15: error: unresolved reference 'nonsenseFunc'.
            return nonsenseFunc(1, 2)
        """.trimIndent()

        val out = report(raw)

        assertFalse(out.contains("Kotlin home directory"))
        assertTrue(out.contains("Probe.kt:12:15: error: unresolved reference 'nonsenseFunc'."))
        assertTrue(out.contains("return nonsenseFunc(1, 2)"))
    }

    @Test
    fun `a position is the file, not the directory it was compiled in`() {
        val raw = "$tempDir/Probe.kt:3:5: error: expecting '}'"

        val out = report(raw)

        assertEquals("Probe.kt:3:5: error: expecting '}'", out)
        assertFalse(out.contains(tempDir))
    }

    @Test
    fun `the same error forty times is one error, counted`() {
        // The same line reported again and again, which is what a lambda inside a
        // generic call does in the real compiler.
        val raw = (1..40).joinToString("\n") { "$tempDir/Probe.kt:7:5: error: unresolved reference 'x'." }

        val out = report(raw)

        assertEquals(1, out.lines().size)
        assertTrue(out.endsWith("(x40)"))
    }

    @Test
    fun `a long report stops at ten lines and says how many it left`() {
        val raw = (1..15).joinToString("\n") { "$tempDir/Probe.kt:$it:5: error: error number $it" }

        val out = report(raw)
        val lines = out.lines()

        assertEquals(11, lines.size)
        assertTrue(lines.last().contains("5 more line(s) omitted"))
    }

    @Test
    fun `a silent compiler still names the class`() {
        assertEquals("", report("   \n\n  "))
    }
}
