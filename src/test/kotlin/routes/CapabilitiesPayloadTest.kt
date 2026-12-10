package routes

import org.iotsplab.akiba.data.database.AgentDatabaseClient
import org.iotsplab.akiba.llm.agent.profile.AgentProfile
import org.iotsplab.akiba.server.routes.capabilitiesPayload
import org.iotsplab.akiba.utils.AkibaJson
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The settings panel reads this payload, so its shape is a contract: nested lists survive
 * serialisation, every tool says what it is, and the enforced limits are named.
 */
class CapabilitiesPayloadTest {

    private fun script(id: Int, name: String) = AgentDatabaseClient.ScriptInfo(
        id = id,
        name = name,
        description = "does $name",
        author = "LLM Agent",
        code = "class $name : AkibaScript() { override suspend fun execute() = Unit }",
        codeSize = 64,
        language = "kotlin",
        output = null,
        outputSize = null,
        status = "ready",
        saveResult = true,
        maxOutputSize = 1_048_576,
        createdAt = "2026-12-10T00:00:00Z",
        finishedAt = null,
    )

    @Test
    fun `the payload says which profile is in force and what it allows`() {
        val profile = AgentProfile.fromMeta(
            "asset-1",
            "Read only",
            """{"tools":{"allow":["run_script"]}}""",
        )
        val root = AkibaJson.mapper.readTree(
            AkibaJson.mapper.writeValueAsString(capabilitiesPayload(emptyList(), profile))
        )

        assertEquals("asset-1", root.path("profile").path("assetId").asText())
        val tools = root.path("tools").associateBy { it.path("name").asText() }
        assertEquals(true, tools.getValue("run_script").path("enabled").asBoolean())
        assertEquals(false, tools.getValue("run_shell").path("enabled").asBoolean())
    }

    @Test
    fun `the payload serialises with tools, skills, scripts and limits`() {
        val json = AkibaJson.mapper.writeValueAsString(
            capabilitiesPayload(listOf(script(2, "Second"), script(1, "First")))
        )
        val root = AkibaJson.mapper.readTree(json)

        assertTrue(root.has("tools") && root.has("skills") && root.has("scripts") && root.has("limits"))
        assertTrue(root.path("tools").size() >= 20, "the catalogue should hold every built-in tool")
        assertEquals(2, root.path("scripts").size())
        // Sorted by name, so the panel does not need to sort again.
        assertEquals("First", root.path("scripts")[0].path("name").asText())
        assertEquals(4, root.path("limits").size())
    }

    @Test
    fun `every tool carries what the panel shows`() {
        val root = AkibaJson.mapper.readTree(
            AkibaJson.mapper.writeValueAsString(capabilitiesPayload(emptyList()))
        )
        val names = mutableSetOf<String>()

        for (tool in root.path("tools")) {
            val name = tool.path("name").asText()
            assertTrue(name.isNotBlank())
            assertTrue(names.add(name), "duplicate tool '$name'")
            assertTrue(tool.path("description").asText().isNotBlank(), "'$name' has no description")
            assertTrue(tool.path("risk").asText() in setOf("low", "medium", "high"), "'$name' risk")
            assertTrue(tool.path("capabilities").isArray)
        }
    }
}
