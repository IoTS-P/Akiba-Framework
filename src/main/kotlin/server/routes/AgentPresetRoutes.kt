package org.iotsplab.akiba.server.routes

import com.fasterxml.jackson.databind.JsonNode
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import org.iotsplab.akiba.data.database.AgentDatabaseClient
import org.iotsplab.akiba.data.database.DatabaseClient
import org.iotsplab.akiba.utils.AkibaJson

/** What a preset can hold. Each names one section of the settings panel. */
internal val PRESET_KINDS = listOf("preset-prompt", "preset-iteration", "preset-capabilities")

/** The short name the panel uses for a preset kind. */
private fun kindOf(name: String): String? = PRESET_KINDS.firstOrNull { it.removePrefix("preset-") == name }

/**
 * A section of a profile, saved on its own so it can be applied to another one.
 *
 * Profiles answer "who is this agent"; presets answer "use this prompt / this hook script / this
 * set of tools again". Keeping them as assets of their own means a new profile can be assembled
 * from what already works instead of rebuilt by hand.
 */
internal fun Route.agentPresetRoutes(daemonHost: String, daemonPort: Int) {

    // ------ Every preset, grouped by the section it belongs to -----------
    get("/agent/presets") {
        if (!call.requireAuthenticated()) return@get
        val instance = call.requireInstanceHeader() ?: return@get
        try {
            val assets = withDaemonSession(daemonHost, daemonPort, instance) { db ->
                val client = AgentDatabaseClient(db)
                PRESET_KINDS.flatMap { kind -> client.listAssets(kind = kind, limit = 200) }
            }
            val grouped = PRESET_KINDS.associate { kind ->
                kind.removePrefix("preset-") to assets
                    .filter { it.kind == kind }
                    .map { summary ->
                        mapOf(
                            "assetId" to summary.assetId,
                            "name" to summary.name,
                            "description" to summary.description,
                            "updatedAt" to summary.updatedAt,
                        )
                    }
            }
            call.respond(grouped)
        } catch (e: DatabaseClient.DatabaseDaemonException) {
            val (status, body) = errorPayload(e)
            call.respond(status, body)
        }
    }

    // ------ One preset in full -------------------------------------------
    get("/agent/presets/{id}") {
        if (!call.requireAuthenticated()) return@get
        val instance = call.requireInstanceHeader() ?: return@get
        val id = call.parameters["id"].orEmpty()
        try {
            val asset = withDaemonSession(daemonHost, daemonPort, instance) { db ->
                AgentDatabaseClient(db).getAsset(id)
            }
            if (asset == null || asset.kind !in PRESET_KINDS) {
                return@get call.respond(HttpStatusCode.NotFound, mapOf("error" to "No preset $id"))
            }
            call.respond(
                mapOf(
                    "assetId" to asset.assetId,
                    "kind" to asset.kind.removePrefix("preset-"),
                    "name" to asset.name,
                    "description" to asset.description,
                    "body" to asset.body,
                    "meta" to AkibaJson.mapper.readTree(asset.meta),
                )
            )
        } catch (e: DatabaseClient.DatabaseDaemonException) {
            val (status, body) = errorPayload(e)
            call.respond(status, body)
        }
    }

    // ------ Save one (same name updates in place) ------------------------
    post("/agent/presets") {
        if (!call.requireAuthenticated()) return@post
        val instance = call.requireInstanceHeader() ?: return@post
        val req = call.receive<PresetSaveRequest>()
        val kind = kindOf(req.kind?.trim().orEmpty())
        if (kind == null) {
            return@post call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Unknown preset kind"))
        }
        val name = req.name?.trim().orEmpty()
        if (name.isEmpty()) {
            return@post call.respond(HttpStatusCode.BadRequest, mapOf("error" to "name is required"))
        }
        val meta = req.meta
        if (meta != null && !meta.isObject) {
            return@post call.respond(HttpStatusCode.BadRequest, mapOf("error" to "meta must be a JSON object"))
        }
        try {
            val assetId = withDaemonSession(daemonHost, daemonPort, instance) { db ->
                AgentDatabaseClient(db).saveAsset(
                    kind = kind,
                    name = name,
                    description = req.description.orEmpty(),
                    body = req.body.orEmpty(),
                    meta = (meta ?: AkibaJson.mapper.createObjectNode()).toString(),
                )
            }
            call.respond(mapOf("assetId" to assetId, "name" to name))
        } catch (e: DatabaseClient.DatabaseDaemonException) {
            val (status, body) = errorPayload(e)
            call.respond(status, body)
        }
    }

    // ------ Delete -------------------------------------------------------
    delete("/agent/presets/{id}") {
        if (!call.requireAuthenticated()) return@delete
        val instance = call.requireInstanceHeader() ?: return@delete
        val id = call.parameters["id"].orEmpty()
        try {
            val deleted = withDaemonSession(daemonHost, daemonPort, instance) { db ->
                AgentDatabaseClient(db).deleteAsset(id)
            }
            call.respond(mapOf("deleted" to deleted))
        } catch (e: DatabaseClient.DatabaseDaemonException) {
            val (status, body) = errorPayload(e)
            call.respond(status, body)
        }
    }
}

/** A preset as the panel sends it. */
private data class PresetSaveRequest(
    val kind: String? = null,
    val name: String? = null,
    val description: String? = null,
    val body: String? = null,
    val meta: JsonNode? = null,
)
