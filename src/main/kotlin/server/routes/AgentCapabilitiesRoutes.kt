package org.iotsplab.akiba.server.routes

import io.ktor.http.HttpHeaders
import io.ktor.http.ContentType
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.ktor.server.routing.Route
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import org.apache.logging.log4j.LogManager
import org.iotsplab.akiba.data.database.AgentDatabaseClient
import org.iotsplab.akiba.llm.agent.builder.AgentBuilderComponents
import org.iotsplab.akiba.llm.agent.core.AgentPrompts
import org.iotsplab.akiba.llm.agent.core.Iterations
import org.iotsplab.akiba.llm.agent.core.LLM_RETRY_BACKOFF_MS
import org.iotsplab.akiba.llm.agent.profile.AgentProfile
import org.iotsplab.akiba.llm.agent.profile.HookScriptCheck
import org.iotsplab.akiba.llm.client.LLM_ATTEMPT_TIMEOUT_MS
import org.iotsplab.akiba.llm.skill.SkillManager
import org.iotsplab.akiba.utils.AkibaJson

/** Fallback skill namespace when the request carries no signed-in user. */
private const val SKILL_OWNER = "akiba"

/** Default ReAct budget; a module may raise it, the settings panel shows the base. */
private const val DEFAULT_ITERATIONS = 10

/**
 * The payload behind the settings panel: what a conversation can use, and what it may not
 * change. Split out from the route so the shape can be checked without a server.
 */
internal fun capabilitiesPayload(
    scripts: List<AgentDatabaseClient.ScriptInfo>,
    profile: AgentProfile = AgentProfile.BUILT_IN,
    /** Whose skill directory to list — the tools run for the signed-in user, so this must be them too. */
    skillOwner: String = SKILL_OWNER,
): Map<String, Any?> {
    val tools = AgentBuilderComponents.toolDescriptors.values
        .sortedBy { it.name }
        .map { descriptor ->
            mapOf(
                "name" to descriptor.name,
                "risk" to descriptor.risk,
                "capabilities" to descriptor.capabilities.sorted(),
                "description" to descriptor.description,
                // Whether the profile on this conversation lets the model call it.
                "enabled" to profile.allowsTool(descriptor.name),
            )
        }

    val skills = runCatching { SkillManager.listSkills(skillOwner) }
        .getOrElse { emptyList() }
        .sortedBy { it.id }
        .map { info ->
            mapOf(
                "id" to info.id,
                "name" to info.name,
                "description" to info.description,
                "files" to info.files.size,
                "enabled" to profile.allowsSkill(info.id),
            )
        }

    val scriptRows = scripts.sortedBy { it.name }.map { script ->
        mapOf(
            "id" to script.id,
            "name" to script.name,
            "description" to (script.description ?: ""),
            "language" to (script.language ?: "kotlin"),
            "official" to AgentProfile.isOfficialScript(script.author),
            "enabled" to profile.allowsScript(script.name, script.author),
        )
    }

    // The numbers the framework enforces on every turn: shown, never configured.
    val limits = listOf(
        mapOf(
            "label" to "Streaming attempt",
            "value" to "${LLM_ATTEMPT_TIMEOUT_MS / 1000}s",
            "note" to "An attempt that sends nothing for this long is abandoned and retried.",
        ),
        mapOf(
            "label" to "Retries",
            "value" to LLM_RETRY_BACKOFF_MS.joinToString(" / ") { "${it / 1000}s" },
            "note" to "After the last one the error goes up the agent tree.",
        ),
        mapOf(
            "label" to "Iterations",
            "value" to DEFAULT_ITERATIONS.toString(),
            "note" to "Per agent; a module may raise it.",
        ),
        mapOf(
            "label" to "Compaction",
            "value" to "min(75% of window, window − 32K)",
            "note" to "Applied before every prompt; it cannot be switched off.",
        ),
    )

    return mapOf(
        "profile" to mapOf(
            "assetId" to profile.assetId,
            "name" to profile.name,
            // Null means "no restriction"; the panel shows every entry ticked then.
            "toolsAllow" to profile.toolsAllow?.sorted(),
            "skillsAllow" to profile.skillsAllow?.sorted(),
            "scriptsAllow" to profile.scriptsAllow?.sorted(),
            "maxIterations" to profile.maxIterations,
            "systemPrompt" to profile.systemPrompt,
        ),
        "tools" to tools,
        "skills" to skills,
        "scripts" to scriptRows,
        "limits" to limits,
    )
}

/**
 * Read-only for now: the panel that shows this is the first step towards editable agent
 * profiles, and seeing the real list is more useful than a design document.
 */
internal fun Route.agentCapabilitiesRoutes(daemonHost: String, daemonPort: Int) {
    // The default prompt text, so the editor can start from it instead of from a blank box the
    // reader would have to reconstruct. The protocol block is shown but never offered for edit.
    get("/agent/prompts") {
        if (!call.requireAuthenticated()) return@get
        call.noStore()
        // Said out loud so "the panel shows an empty box" can be answered from the log instead
        // of from guesswork: either this line is here and the payload went out, or it is not.
        LogManager.getLogger("AgentPrompts").info(
            "serving prompt defaults: hookScript {} chars, rules {} chars",
            AgentPrompts.DEFAULT_HOOK_SCRIPT.length,
            AgentPrompts.DEFAULT_AGENT_RULES.length,
        )
        call.respondText(
            AkibaJson.mapper.writeValueAsString(promptDefaultsPayload()),
            ContentType.Application.Json,
        )
    }

    /**
     * The iterations this build can run, each with the points its hooks may answer.
     *
     * The editor reads its point list from here rather than from a copy pasted into the panel,
     * so a new iteration documents itself where the script is written.
     */
    get("/agent/iterations") {
        if (!call.requireAuthenticated()) return@get
        call.noStore()
        call.respondText(
            AkibaJson.mapper.writeValueAsString(
                Iterations.all.map { spec ->
                    mapOf(
                        "id" to spec.id,
                        "label" to spec.label,
                        "summary" to spec.summary,
                        "hooks" to spec.hooks.map { mapOf("name" to it.name, "context" to it.context) },
                    )
                }
            ),
            ContentType.Application.Json,
        )
    }

    /**
     * Compiles a hooks script and reports what the compiler said.
     *
     * Running this before saving turns "the hooks silently did nothing" into a sentence with a
     * line number, while the reader still has the code in front of them.
     */
    post("/agent/hooks/check") {
        if (!call.requireAuthenticated()) return@post
        val body = call.receive<HookCheckRequest>()
        val problems = withContext(Dispatchers.IO) { HookScriptCheck.check(body.source) }
        call.respondText(
            AkibaJson.mapper.writeValueAsString(
                mapOf(
                    "ok" to problems.isEmpty(),
                    "problems" to problems.map {
                        mapOf("line" to it.line, "message" to it.message)
                    },
                )
            ),
            ContentType.Application.Json,
        )
    }

    get("/agent/capabilities") {
        val instance = call.requireInstanceHeader() ?: return@get
        call.noStore()

        val sessionId = call.parameters["sessionId"]?.takeIf { it.isNotBlank() }

        // The library lives in the database, so a daemon hiccup must not blank the panel.
        val scripts: List<AgentDatabaseClient.ScriptInfo> = try {
            withDaemonSession(daemonHost, daemonPort, instance) { db ->
                AgentDatabaseClient(db).listScripts(limit = 200)
            }
        } catch (e: Exception) {
            emptyList()
        }

        // What this conversation may use: its profile, or the built-in default when it has none.
        // A failure here used to look exactly like "this conversation has no profile", which
        // sent the panel back to the default and hid the reason; it is reported now.
        var profileError: String? = null
        val profile = sessionId?.let { id ->
            try {
                withDaemonSession(daemonHost, daemonPort, instance) { db ->
                    val client = AgentDatabaseClient(db)
                    val boundId = client.getSession(id).profileId
                        ?: return@withDaemonSession AgentProfile.BUILT_IN
                    val asset = client.getAsset(boundId)
                    if (asset == null) {
                        profileError = "The conversation's profile $boundId no longer exists."
                        return@withDaemonSession AgentProfile.BUILT_IN
                    }
                    AgentProfile.fromMeta(asset.assetId, asset.name, asset.meta, asset.body)
                }
            } catch (e: Exception) {
                profileError = e.message ?: e.javaClass.simpleName
                AgentProfile.BUILT_IN
            }
        } ?: AgentProfile.BUILT_IN

        // The panel lists the skills the conversation's tools can actually read: those live
        // under the signed-in user, the same name the worker registers the tools with.
        // Listing a fixed "akiba" namespace showed the panel empty while Skills showed the skill.
        val skillOwner = call.currentUsernameOrNull() ?: SKILL_OWNER
        // Nested maps through ContentNegotiation have bitten this codebase before
        // (/api/languages), so the JSON is built here where a test can see it.
        val body = capabilitiesPayload(scripts, profile, skillOwner).toMutableMap()
        body["profileError"] = profileError
        val payload = AkibaJson.mapper.writeValueAsString(body)
        call.respondText(payload, ContentType.Application.Json)
    }
}

/** The script to compile; nothing else is needed to answer whether it compiles. */
private data class HookCheckRequest(val source: String = "")

/**
 * The built-in text the editor starts from.
 *
 * Kept as a function so a test can hold the shape: a missing key reads in the panel as an empty
 * box, which looks like "the default has no prompt" rather than like a mistake.
 */
internal fun promptDefaultsPayload(): Map<String, Any?> = mapOf(
    "systemPrompt" to AgentPrompts.DEFAULT_SYSTEM_PROMPT,
    "agentRules" to AgentPrompts.DEFAULT_AGENT_RULES,
    "protocol" to AgentPrompts.PROTOCOL_RULES,
    "hookScript" to AgentPrompts.DEFAULT_HOOK_SCRIPT,
)

/**
 * API answers that describe the current build must not be cached.
 *
 * A browser is free to keep a GET response that carries no cache directive and reuse it, which
 * it did for the prompt defaults: the panel asked, got the previous build's JSON from cache, and
 * showed an empty box where a new field should have been.
 */
private fun ApplicationCall.noStore(): ApplicationCall {
    response.header(HttpHeaders.CacheControl, "no-store")
    return this
}
