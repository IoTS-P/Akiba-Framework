package profile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.iotsplab.akiba.llm.agent.core.Iterations
import org.iotsplab.akiba.llm.agent.profile.ProfileHarness

/**
 * The iteration's point list is what the editor shows and what the runtime calls. If they drift
 * apart, the panel documents a method that never runs — or hides one that does.
 */
class IterationsTest {

    @Test
    fun `the react loop announces the points the harness actually dispatches`() {
        val declared = Iterations.RE_ACT.hooks.map { it.name }.toSet()
        val dispatched = ProfileHarness::class.java.methods
            .filter { method -> method.parameterCount > 0 }
            .map { it.name }
            .toSet()
        val missing = declared.filterNot { it in dispatched }
        assertTrue(missing.isEmpty(), "declared but never called: $missing")
    }

    @Test
    fun `every declared point comes with what it receives`() {
        Iterations.RE_ACT.hooks.forEach { point ->
            assertTrue(point.context.isNotBlank(), "${point.name} must say what it hands over")
        }
    }

    @Test
    fun `an unknown iteration falls back to the default rather than failing`() {
        assertEquals(Iterations.RE_ACT, Iterations.byId("something-else"))
        assertEquals(Iterations.RE_ACT, Iterations.byId(null))
        assertEquals(Iterations.RE_ACT, Iterations.byId("react"))
    }
}
