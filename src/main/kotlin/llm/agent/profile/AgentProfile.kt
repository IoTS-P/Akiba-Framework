package org.iotsplab.akiba.llm.agent.profile

import com.fasterxml.jackson.databind.JsonNode
import org.iotsplab.akiba.utils.AkibaJson

/**
 * What a conversation is allowed to do, read from its profile asset.
 *
 * A missing list means "everything the build offers"; an empty list means "nothing". The two
 * are different: unticking every tool is a decision, and reading it back as "no restriction"
 * made the ticks impossible to save.
 *
 * Filtering happens when the tools are registered, never in the prompt — an instruction the
 * model can ignore is not a limit.
 */
data class AgentProfile(
    /** Asset id of the profile, or null for the built-in default. */
    val assetId: String? = null,
    val name: String = DEFAULT_NAME,
    val modelName: String? = null,
    val maxIterations: Int? = null,
    val toolsAllow: Set<String>? = null,
    val skillsAllow: Set<String>? = null,
    val scriptsAllow: Set<String>? = null,
    /** Extra instructions appended to the agent's own system prompt; blank adds nothing. */
    val systemPrompt: String? = null,
    /** Replaces the framework's role definition ("you are ..."); blank keeps the default. */
    val role: String? = null,
    /** Replaces the workflow rules; blank keeps the default. The protocol block stays. */
    val workflow: String? = null,
    /** Kotlin source of a harness script; blank means the framework's own harness. */
    val hooksScript: String? = null,
) {
    fun allowsTool(name: String): Boolean = toolsAllow == null || name in toolsAllow

    fun allowsSkill(id: String): Boolean = skillsAllow == null || id in skillsAllow

    /**
     * Whether `script_library` may see and run a script.
     *
     * Without an explicit list only the official library is open: the scripts an agent wrote in
     * one conversation are scratch work for that conversation, and offering them to every later
     * one made the library grow with noise. A profile that does want them lists them by name.
     */
    fun allowsScript(name: String, author: String? = null): Boolean =
        scriptsAllow?.contains(name) ?: isOfficialScript(author)

    /** The names this profile would remove from the built-in set, for the panel to show. */
    fun hiddenTools(allNames: Collection<String>): List<String> =
        toolsAllow?.let { allow -> allNames.filterNot { it in allow } } ?: emptyList()

    companion object {
        const val DEFAULT_NAME = "Built-in default"

        /** The author the shipped library carries; anything else was written in a workspace. */
        const val OFFICIAL_AUTHOR = "Akiba"

        fun isOfficialScript(author: String?): Boolean =
            author?.trim()?.equals(OFFICIAL_AUTHOR, ignoreCase = true) == true

        /** Everything the build offers, which is what a conversation without a profile gets. */
        val BUILT_IN = AgentProfile()

        /**
         * Reads the `meta` object of a profile asset.
         *
         * Unknown keys are ignored rather than refused: an asset written by a newer build
         * should still be usable here, just with the settings this build understands.
         */
        fun fromMeta(
            assetId: String?,
            name: String,
            metaJson: String?,
            body: String? = null,
        ): AgentProfile {
            val prompt = body?.trim()?.takeIf { it.isNotEmpty() }
            if (metaJson.isNullOrBlank()) return AgentProfile(assetId = assetId, name = name, systemPrompt = prompt)
            val node = runCatching { AkibaJson.mapper.readTree(metaJson) }.getOrNull()
                ?: return AgentProfile(assetId = assetId, name = name)
            // `systemPrompt` / `agentRules` are the names the editor writes; the earlier
            // `role` / `workflow` keys are still read so existing profiles keep working.
            val roleText = textOf(node, "systemPrompt") ?: textOf(node, "role")
            val workflowText = textOf(node, "agentRules") ?: textOf(node, "workflow")
            return AgentProfile(
                assetId = assetId,
                name = name,
                role = roleText,
                workflow = workflowText,
                modelName = node.path("model").takeIf { it.isTextual }?.asText()?.takeIf { it.isNotBlank() },
                maxIterations = node.path("maxIterations").takeIf { it.isInt }?.asInt()?.coerceIn(1, 200),
                toolsAllow = namesIn(node.path("tools").path("allow")),
                skillsAllow = namesIn(node.path("skills").path("allow")),
                scriptsAllow = namesIn(node.path("scripts").path("allow")),
                systemPrompt = prompt,
                hooksScript = textOf(node, "hooksScript"),
            )
        }

        private fun textOf(node: JsonNode, key: String): String? =
            node.path(key).takeIf { it.isTextual }?.asText()?.trim()?.takeIf { it.isNotEmpty() }

        /** Null when the key is absent (no restriction), a set when it is present. */
        private fun namesIn(node: JsonNode): Set<String>? {
            if (node.isMissingNode || node.isNull) return null
            if (!node.isArray) return null
            return node.mapNotNull { it.takeIf { n -> n.isTextual }?.asText()?.trim()?.takeIf { s -> s.isNotEmpty() } }
                .toSet()
        }
    }
}
