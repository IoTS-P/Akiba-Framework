package analysis

import java.nio.file.Files
import java.nio.file.Path
import org.iotsplab.akiba.llm.skill.SkillManager
import org.iotsplab.akiba.llm.tool.analysis.MAX_BATCH
import org.iotsplab.akiba.llm.tool.analysis.draftsOf
import org.iotsplab.akiba.llm.tool.analysis.installFolder
import org.iotsplab.akiba.llm.tool.analysis.skillDraftOf
import org.iotsplab.akiba.llm.tool.analysis.writeSkill
import org.iotsplab.akiba.utils.AkibaJson
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Batch registration: one call may carry several skills, a folder arrives whole, and a
 * malformed item is named rather than half-written. These run without a session, so the write
 * is the only thing that can quietly go wrong.
 */
class RegisterToolsTest {

    private val keys = listOf("dir", "id", "name", "description", "instructions", "tags")
    private val workspace: Path = Files.createTempDirectory("akiba_ws_test")

    @Test
    fun `a batch of two skills becomes two drafts`() {
        val batch = """
            [{"id":"stm32-vectors","name":"STM32 vectors","description":"Find the table","instructions":"Step one."},
             {"id":"uart-dma","name":"UART DMA","description":"Trace the ring","instructions":"Step two.","tags":"dma, uart"}]
        """.trimIndent()

        val (items, error) = draftsOf(mapOf("batch" to batch), keys.associateWith { it }, "batch")

        assertNull(error)
        assertEquals(2, items?.size)
        val (draft, draftError) = skillDraftOf(items!![1], 1, workspace)
        assertNull(draftError)
        assertEquals("uart-dma", draft?.id)
        assertEquals(listOf("dma", "uart"), draft?.tags)
    }

    @Test
    fun `one item's fields and a batch are refused together`() {
        val args = mapOf("batch" to """[{"id":"a","description":"d","instructions":"i"}]""", "id" to "b")

        val (items, error) = draftsOf(args, keys.associateWith { it }, "batch")

        assertNull(items)
        assertTrue(error!!.contains("not both"))
    }

    @Test
    fun `an unusable item says which one it is`() {
        // "Bad Id!" would only be renamed, so this uses an id nothing is left of.
        val batch = """[{"id":"good","description":"d","instructions":"i"},{"id":"@@@","description":"d","instructions":"i"}]"""
        val (items, _) = draftsOf(mapOf("batch" to batch), keys.associateWith { it }, "batch")

        val (draft, error) = skillDraftOf(items!![1], 1, workspace)

        assertNull(draft)
        assertTrue(error!!.startsWith("item 2:"), "was: $error")
    }

    @Test
    fun `more items than the limit is refused`() {
        val tooMany = (1..MAX_BATCH + 1).joinToString(",", "[", "]") {
            """{"id":"s$it","description":"d","instructions":"i"}"""
        }

        val (items, error) = draftsOf(mapOf("batch" to tooMany), keys.associateWith { it }, "batch")

        assertNull(items)
        assertTrue(error!!.contains("limit is $MAX_BATCH"))
    }

    @Test
    fun `a written skill is a folder the library can read`() {
        val root = Files.createTempDirectory("akiba_skill_test")
        val (draft, _) = skillDraftOf(
            mapOf("id" to "probe", "name" to "Probe", "description" to "Why", "instructions" to "# Probe\n"),
            0,
            workspace,
        )

        val dir = writeSkill(root, assertNotNull(draft))

        val manifest = AkibaJson.mapper.readTree(dir.resolve("skill.json").toFile())
        assertEquals("probe", manifest.path("id").asText())
        assertEquals("instructions.md", manifest.path("entry").asText())
        assertEquals("# Probe\n", Files.readString(dir.resolve("instructions.md")))
    }

    @Test
    fun `a folder arrives whole, not just its instructions`() {
        val folder = workspace.resolve("skills/demo")
        Files.createDirectories(folder.resolve("data"))
        Files.writeString(folder.resolve("a.md"), "# Demo\n")
        Files.writeString(folder.resolve("helper.kt"), "class Helper\n")
        Files.writeString(folder.resolve("data/notes.txt"), "fixture\n")
        Files.write(folder.resolve("data/sample.bin"), byteArrayOf(0, 1, 2))

        val (draft, error) = skillDraftOf(
            mapOf("dir" to "skills/demo", "description" to "Copies everything"),
            0,
            workspace,
        )

        assertNull(error)
        val installed = installFolder("unit-register-test", assertNotNull(draft))
        try {
            // a.md, helper.kt, data/notes.txt, data/sample.bin and the manifest the tool added
            assertEquals(5, installed.files, "helper.kt, notes.txt and sample.bin must travel with the skill")
            val library = SkillManager.skillsRootForUser("unit-register-test").resolve("demo")
            assertTrue(Files.isRegularFile(library.resolve("helper.kt")))
            assertTrue(Files.isRegularFile(library.resolve("data/notes.txt")))
            assertTrue(Files.isRegularFile(library.resolve("data/sample.bin")))
            // the generated manifest points at the Markdown that was there
            val manifest = AkibaJson.mapper.readTree(library.resolve("skill.json").toFile())
            assertEquals("a.md", manifest.path("entry").asText())
        } finally {
            Files.walk(SkillManager.skillsRootForUser("unit-register-test")).use { s ->
                s.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
    }

    @Test
    fun `a folder outside the workspace is refused`() {
        val (draft, error) = skillDraftOf(
            mapOf("dir" to "../..", "description" to "Escape"),
            0,
            workspace,
        )

        assertNull(draft)
        assertTrue(error!!.contains("inside the workspace"), "was: $error")
    }
}
