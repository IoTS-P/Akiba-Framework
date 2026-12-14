package profile

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.iotsplab.akiba.llm.agent.profile.AgentProfile

/**
 * A profile that says nothing about scripts gets the shipped library, not everything anyone ever
 * wrote: scratch scripts from one conversation should not show up in the next one's library.
 */
class AgentProfileScriptRuleTest {

    @Test
    fun `without a list only the official library is open`() {
        val profile = AgentProfile()
        assertTrue(profile.allowsScript("list_functions", "Akiba"))
        assertFalse(profile.allowsScript("stm32_peripheral_footprint", "LLM Agent"))
        assertFalse(profile.allowsScript("PeripheralMap", " "))
        assertFalse(profile.allowsScript("anything", author = null))
    }

    @Test
    fun `an explicit list is honoured whatever the author is`() {
        val profile = AgentProfile(scriptsAllow = setOf("stm32_peripheral_footprint"))
        assertTrue(profile.allowsScript("stm32_peripheral_footprint", "LLM Agent"))
        assertFalse(profile.allowsScript("list_functions", "Akiba"))
    }

    @Test
    fun `the author comparison ignores case and padding`() {
        assertTrue(AgentProfile.isOfficialScript(" akiba "))
        assertFalse(AgentProfile.isOfficialScript("Someone Else"))
        assertFalse(AgentProfile.isOfficialScript(null))
    }
}
