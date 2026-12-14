package profile

import org.iotsplab.akiba.llm.agent.profile.AgentProfile
import org.iotsplab.akiba.llm.tool.core.Tool
import org.iotsplab.akiba.llm.tool.core.ToolRegistry
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A profile decides what the model can see. The rules matter more than the parsing: an empty
 * list means "everything", and filtering has to happen where the tools are registered, not in
 * the prompt.
 */
class AgentProfileTest {

    @Test
    fun `a profile that says nothing allows every tool and skill, and only the official scripts`() {
        val profile = AgentProfile.fromMeta("id", "Quiet", "{}")

        assertTrue(profile.allowsTool("run_shell"))
        assertTrue(profile.allowsSkill("any-skill"))
        // Scripts are the exception: a library that fills with scratch scripts from earlier
        // conversations is noise, so the shipped ones are what a silent profile gets.
        assertTrue(profile.allowsScript("list_functions", "Akiba"))
        assertFalse(profile.allowsScript("AnyScript", "LLM Agent"))
    }

    @Test
    fun `an allow list becomes the limit`() {
        val profile = AgentProfile.fromMeta(
            "id",
            "Read only",
            """
            {"tools":{"allow":["read_workspace_file","grep_workspace"]},
             "skills":{"allow":["stm32-vectors"]},
             "scripts":{"allow":["FindHandlers"]},
             "maxIterations":12}
            """.trimIndent(),
        )

        assertTrue(profile.allowsTool("read_workspace_file"))
        assertFalse(profile.allowsTool("run_shell"))
        assertTrue(profile.allowsSkill("stm32-vectors"))
        assertFalse(profile.allowsSkill("other"))
        assertTrue(profile.allowsScript("FindHandlers"))
        assertFalse(profile.allowsScript("Other"))
        assertEquals(12, profile.maxIterations)
    }

    @Test
    fun `an explicitly empty list allows nothing`() {
        // Unticking every skill is a decision, not the absence of one.
        val profile = AgentProfile.fromMeta("id", "Nothing", """{"skills":{"allow":[]}}""")

        assertTrue(profile.allowsTool("run_script"), "tools were not mentioned, so they stay open")
        assertFalse(profile.allowsSkill("anything"))
    }

    @Test
    fun `a broken meta falls back to the built-in default`() {
        val profile = AgentProfile.fromMeta("id", "Broken", "{not json")

        assertTrue(profile.allowsTool("run_shell"))
        assertEquals(AgentProfile.DEFAULT_NAME, AgentProfile.BUILT_IN.name)
    }

    @Test
    fun `keys this build does not know are ignored`() {
        val profile = AgentProfile.fromMeta(
            "id",
            "Future",
            """{"tools":{"allow":["run_script"]},"temperature":0.2,"hooks":["x"]}""",
        )

        assertTrue(profile.allowsTool("run_script"))
        assertFalse(profile.allowsTool("run_shell"))
    }

    @Test
    fun `the profile body carries its instructions`() {
        val profile = AgentProfile.fromMeta("id", "With prompt", "{}", "Always start with strings.")

        assertEquals("Always start with strings.", profile.systemPrompt)
        // A blank body means the profile says nothing extra.
        assertEquals(null, AgentProfile.fromMeta("id", "Blank", "{}", "   ")?.systemPrompt)
    }

    @Test
    fun `a profile may replace the role and the workflow`() {
        val profile = AgentProfile.fromMeta(
            "id",
            "Triage",
            """{"systemPrompt":"You triage firmware images.","agentRules":"Check the vector table first."}""",
        )

        assertEquals("You triage firmware images.", profile.role)
        assertEquals("Check the vector table first.", profile.workflow)
        // Blank text means "keep the built-in", not "use an empty prompt".
        assertEquals(null, AgentProfile.fromMeta("id", "Blank", """{"systemPrompt":"   "}""")?.role)
        // Profiles written before the rename still carry `role` / `workflow`.
        assertEquals("Old key", AgentProfile.fromMeta("id", "Old", """{"role":"Old key"}""")?.role)
    }

    @Test
    fun `the registry drops what the profile forbids`() {
        val registry = ToolRegistry()
        registry.register(Tool("run_script", "runs") { "" })
        registry.register(Tool("run_shell", "shells") { "" })
        registry.register(Tool("read_workspace_file", "reads") { "" })

        val profile = AgentProfile.fromMeta("id", "No shell", """{"tools":{"allow":["run_script","read_workspace_file"]}}""")
        registry.retain { profile.allowsTool(it.name) }

        assertEquals(setOf("run_script", "read_workspace_file"), registry.names())
        // And the cached specs must not still describe the tool that just left.
        assertTrue(registry.toToolSpecifications().none { it.name() == "run_shell" })
    }
}
