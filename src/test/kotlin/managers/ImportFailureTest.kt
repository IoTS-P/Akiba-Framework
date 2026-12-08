package managers

import org.iotsplab.akiba.managers.ImportFailedException
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Which import refusals can still be read as raw data.
 *
 * The answer decides whether the page offers a second pass or tells the reader to choose
 * a language themselves, so it is worth pinning to Ghidra's actual wording.
 */
class ImportFailureTest {

    @Test
    fun `a file with no load spec is the one that can still be read`() {
        val failure = ImportFailedException(
            "Ghidra could not import 'x.bin': No load spec found",
            "No load spec found",
        )
        assertTrue(failure.headerless)
    }

    @Test
    fun `a refusal for any other reason is not`() {
        val failure = ImportFailedException(
            "Ghidra could not import 'x.bin': the project is in use",
            "the project is in use",
        )
        assertFalse(failure.headerless)
    }
}
