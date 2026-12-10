package org.iotsplab.akiba.llm.agent.profile

import com.fasterxml.jackson.databind.JsonNode
import org.iotsplab.akiba.utils.AkibaJson

/**
 * What a conversation is allowed to do, read from its profile asset.
 *
 * Empty means "everything the build offers": a profile that says nothing about tools is not a
 * profile that forbids them. Filtering happens when the tools are registered, never in the
 * prompt — an instruction the model can ignore is not a limit.
 */
data class AgentProfile(
    /** Asset id of the profile, or null for the built-in default. */
    val assetId: String? = null,
    val name: String = DEFAULT_NAME,
    val modelName: String? = null,
    val maxIterations: Int? = null,
    val toolsAllow: Set<String> = emptySet(),
    val skillsAllow: Set<String> = emptySet(),
    val scriptsAllow: Set<String> = emptySet(),
) {
    fun allowsTool(name: String): Boolean = toolsAllow.isEmpty() || name in toolsAllow

    fun allowsSkill(id: String): Boolean = skillsAllow.isEmpty() || id in skillsAllow

    fun allowsScript(name: String): Boolean = scriptsAllow.isEmpty() || name in scriptsAllow

    /** The names this profile would remove from the built-in set, for the panel to show. */
    fun hiddenTools(allNames: Collection<String>): List<String> =
        if (toolsAllow.isEmpty()) emptyList() else allNames.filterNot { it in toolsAllow }

    companion object {
        const val DEFAULT_NAME = "Built-in default"

        /** Everything the build offers, which is what a conversation without a profile gets. */
        val BUILT_IN = AgentProfile()

        /**
         * Reads the `meta` object of a profile asset.
         *
         * Unknown keys are ignored rather than refused: an asset written by a newer build
         * should still be usable here, just with the settings this build understands.
         */
        fun fromMeta(assetId: String?, name: String, metaJson: String?): AgentProfile {
            if (metaJson.isNullOrBlank()) return AgentProfile(assetId = assetId, name = name)
            val node = runCatching { AkibaJson.mapper.readTree(metaJson) }.getOrNull()
                ?: return AgentProfile(assetId = assetId, name = name)
            return AgentProfile(
                assetId = assetId,
                name = name,
                modelName = node.path("model").takeIf { it.isTextual }?.asText()?.takeIf { it.isNotBlank() },
                maxIterations = node.path("maxIterations").takeIf { it.isInt }?.asInt()?.coerceIn(1, 200),
                toolsAllow = namesIn(node.path("tools").path("allow")),
                skillsAllow = namesIn(node.path("skills").path("allow")),
                scriptsAllow = namesIn(node.path("scripts").path("allow")),
            )
        }

        private fun namesIn(node: JsonNode): Set<String> =
            if (!node.isArray) emptySet()
            else node.mapNotNull { it.takeIf { n -> n.isTextual }?.asText()?.trim()?.takeIf { s -> s.isNotEmpty() } }
                .toSet()
    }
}
