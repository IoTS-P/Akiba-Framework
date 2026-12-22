package server.routes

import org.iotsplab.akiba.server.routes.ghidraProjectsRootFor
import org.iotsplab.akiba.server.routes.workspaceRootFor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Projects and workspaces of two instances must never resolve to the same directory. */
class InstancePathTest {

    @Test
    fun `each instance gets its own project and workspace roots`() {
        val a = ghidraProjectsRootFor("alpha")
        val b = ghidraProjectsRootFor("beta")

        assertNotEquals(a, b)
        assertTrue(a.fileName.toString() == "alpha")
        assertTrue(b.fileName.toString() == "beta")
        assertTrue(a.parent == b.parent)

        val aw = workspaceRootFor("alpha")
        val bw = workspaceRootFor("beta")
        assertNotEquals(aw, bw)
        assertEquals("alpha", aw.fileName.toString())
        assertEquals("beta", bw.fileName.toString())
    }
}
