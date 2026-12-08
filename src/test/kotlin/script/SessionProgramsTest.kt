package script

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.iotsplab.akiba.managers.ProjectIndex
import org.iotsplab.akiba.server.routes.describePrograms

/**
 * A session stores a program id and a name; the project holds paths. These pin down how
 * the three are put together — in particular that a deleted program is reported as
 * missing rather than being handed back under its old name.
 */
class SessionProgramsTest {

    private fun entry(id: String, name: String, path: String) =
        ProjectIndex.Entry(path = path, name = name, folder = false, size = 0, programId = id)

    private val kept = entry("aaa", "kept.elf", "kept.elf")
    private val moved = entry("bbb", "moved.elf", "sub/moved.elf")

    @Test
    fun `a program that is still there keeps its name and path`() {
        val (bound, used) = describePrograms(listOf(kept, moved), listOf("aaa"), "aaa", "kept.elf")

        assertTrue(bound!!.exists)
        assertEquals("kept.elf", bound.name)
        assertEquals("kept.elf", bound.path)
        assertEquals(listOf("aaa"), used.map { it.id })
    }

    @Test
    fun `a program that moved is found at its new path`() {
        val (bound, _) = describePrograms(listOf(kept, moved), listOf("bbb"), "bbb", "moved.elf")

        assertTrue(bound!!.exists)
        assertEquals("sub/moved.elf", bound.path)
    }

    @Test
    fun `a program that is gone is reported as gone, not as its old name`() {
        val (bound, used) = describePrograms(listOf(kept), listOf("aaa", "ccc"), "ccc", "deleted.elf")

        assertFalse(bound!!.exists)
        assertNull(bound.path)
        assertEquals("deleted.elf", bound.name)
        assertEquals(listOf("aaa", "ccc"), used.map { it.id })
        assertFalse(used.last().exists)
    }

    @Test
    fun `a session with no program binds nothing`() {
        val (bound, used) = describePrograms(listOf(kept), emptyList(), null, "ignored.elf")

        assertNull(bound)
        assertTrue(used.isEmpty())
    }

    @Test
    fun `the same program listed twice is described once`() {
        val (_, used) = describePrograms(listOf(kept), listOf("aaa", "aaa"), null, null)

        assertEquals(1, used.size)
    }
}
