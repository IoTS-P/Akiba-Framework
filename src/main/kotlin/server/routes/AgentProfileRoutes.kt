package org.iotsplab.akiba.server.routes

import com.fasterxml.jackson.databind.JsonNode
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import org.iotsplab.akiba.data.database.AgentDatabaseClient
import org.iotsplab.akiba.data.database.DatabaseClient
import org.iotsplab.akiba.utils.AkibaJson

/** Shape of a profile file: enough to recreate it somewhere else, and nothing else. */
data class ProfileDocument(
    val kind: String = "akiba-profile",
    val version: Int = 1,
    val name: String? = null,
    val description: String? = null,
    val meta: JsonNode? = null,
)

/** Import: a document, and optionally a new name to use when the old one is taken. */
data class ProfileImportRequest(
    val profile: ProfileDocument? = null,
    /** Use this name instead of the document's; the caller picks it after a conflict. */
    val name: String? = null,
)

/** What a profile may say about itself; anything else in the body is stored as written. */
data class ProfileSaveRequest(
    val assetId: String? = null,
    val name: String? = null,
    val description: String? = null,
    /** A JSON object: the references that make up the profile. */
    val meta: JsonNode? = null,
    val body: String? = null,
)

/**
 * Agent profiles: the named bundles a conversation can run on.
 *
 * A profile is one asset row; what it references lives in `meta`, so the editor can change one
 * field without rewriting a graph. Until a conversation picks one, it runs on the built-in
 * default (null `profile_id`).
 */
internal fun Route.agentProfileRoutes(daemonHost: String, daemonPort: Int) {
    // ------ List ---------------------------------------------------------
    get("/agent/profiles") {
        if (!call.requireAuthenticated()) return@get
        val instance = call.requireInstanceHeader() ?: return@get
        try {
            val profiles = withDaemonSession(daemonHost, daemonPort, instance) { db ->
                AgentDatabaseClient(db).listAssets(kind = "profile", limit = 200)
            }
            call.respond(
                mapOf(
                    "profiles" to profiles.map { summary ->
                        mapOf(
                            "assetId" to summary.assetId,
                            "name" to summary.name,
                            "description" to summary.description,
                            "meta" to AkibaJson.mapper.readTree(summary.meta),
                            "updatedAt" to summary.updatedAt,
                        )
                    }
                )
            )
        } catch (e: DatabaseClient.DatabaseDaemonException) {
            val (status, body) = errorPayload(e)
            call.respond(status, body)
        }
    }

    // ------ One, in full -------------------------------------------------
    get("/agent/profiles/{id}") {
        if (!call.requireAuthenticated()) return@get
        val instance = call.requireInstanceHeader() ?: return@get
        val id = call.parameters["id"].orEmpty()
        if (id.isBlank()) {
            return@get call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Missing profile id"))
        }
        try {
            val asset = withDaemonSession(daemonHost, daemonPort, instance) { db ->
                AgentDatabaseClient(db).getAsset(id)
            }
            if (asset == null || asset.kind != "profile") {
                return@get call.respond(HttpStatusCode.NotFound, mapOf("error" to "No profile $id"))
            }
            call.respond(
                mapOf(
                    "assetId" to asset.assetId,
                    "name" to asset.name,
                    "description" to asset.description,
                    "body" to asset.body,
                    "meta" to AkibaJson.mapper.readTree(asset.meta),
                    "updatedAt" to asset.updatedAt,
                )
            )
        } catch (e: DatabaseClient.DatabaseDaemonException) {
            val (status, body) = errorPayload(e)
            call.respond(status, body)
        }
    }

    // ------ Save (create, or replace by id) -------------------------------
    post("/agent/profiles") {
        if (!call.requireAuthenticated()) return@post
        val instance = call.requireInstanceHeader() ?: return@post
        val req = call.receive<ProfileSaveRequest>()
        val name = req.name?.trim().orEmpty()
        if (name.isEmpty()) {
            return@post call.respond(HttpStatusCode.BadRequest, mapOf("error" to "name is required"))
        }
        val meta = req.meta
        if (meta != null && !meta.isObject) {
            return@post call.respond(HttpStatusCode.BadRequest, mapOf("error" to "meta must be a JSON object"))
        }
        try {
            val id = withDaemonSession(daemonHost, daemonPort, instance) { db ->
                AgentDatabaseClient(db).saveAsset(
                    kind = "profile",
                    name = name,
                    description = req.description?.trim().orEmpty(),
                    body = req.body.orEmpty(),
                    meta = (meta ?: AkibaJson.mapper.createObjectNode()).toString(),
                    assetId = req.assetId?.takeIf { it.isNotBlank() },
                )
            }
            call.respond(mapOf("assetId" to id, "name" to name))
        } catch (e: DatabaseClient.DatabaseDaemonException) {
            val (status, body) = errorPayload(e)
            call.respond(status, body)
        }
    }

    // ------ Export: a file that can be imported elsewhere ------------------
    get("/agent/profiles/{id}/export") {
        if (!call.requireAuthenticated()) return@get
        val instance = call.requireInstanceHeader() ?: return@get
        val id = call.parameters["id"].orEmpty()
        if (id.isBlank()) {
            return@get call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Missing profile id"))
        }
        try {
            val asset = withDaemonSession(daemonHost, daemonPort, instance) { db ->
                AgentDatabaseClient(db).getAsset(id)
            }
            if (asset == null || asset.kind != "profile") {
                return@get call.respond(HttpStatusCode.NotFound, mapOf("error" to "No profile $id"))
            }
            val document = mapOf(
                "kind" to "akiba-profile",
                "version" to 1,
                "name" to asset.name,
                "description" to asset.description,
                "meta" to AkibaJson.mapper.readTree(asset.meta),
            )
            val fileName = asset.name.replace(Regex("[^a-zA-Z0-9._-]"), "-") + ".profile.json"
            call.response.header("Content-Disposition", "attachment; filename=\"$fileName\"")
            call.respondText(AkibaJson.mapper.writerWithDefaultPrettyPrinter().writeValueAsString(document))
        } catch (e: DatabaseClient.DatabaseDaemonException) {
            val (status, body) = errorPayload(e)
            call.respond(status, body)
        }
    }

    // ------ Import: never overwrite what is already here -------------------
    post("/agent/profiles/import") {
        if (!call.requireAuthenticated()) return@post
        val instance = call.requireInstanceHeader() ?: return@post
        val req = call.receive<ProfileImportRequest>()
        val document = req.profile
            ?: return@post call.respond(HttpStatusCode.BadRequest, mapOf("error" to "profile is required"))
        if (document.kind != "akiba-profile") {
            return@post call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Not an Akiba profile file"))
        }
        if (document.version > 1) {
            return@post call.respond(
                HttpStatusCode.BadRequest,
                mapOf("error" to "This file was written by a newer Akiba (version ${document.version})"),
            )
        }
        val name = (req.name ?: document.name)?.trim().orEmpty()
        if (name.isEmpty()) {
            return@post call.respond(HttpStatusCode.BadRequest, mapOf("error" to "The file has no name"))
        }
        val meta = document.meta
        if (meta != null && !meta.isObject) {
            return@post call.respond(HttpStatusCode.BadRequest, mapOf("error" to "meta must be a JSON object"))
        }
        try {
            val existing = withDaemonSession(daemonHost, daemonPort, instance) { db ->
                AgentDatabaseClient(db).listAssets(kind = "profile", limit = 500)
            }
            if (existing.any { it.name == name }) {
                // Overwriting by import would be a quiet way to lose a profile.
                return@post call.respond(
                    HttpStatusCode.Conflict,
                    mapOf(
                        "error" to "A profile named '$name' already exists",
                        "existingName" to name,
                        "suggestion" to "$name (imported)",
                    ),
                )
            }
            val savedId = withDaemonSession(daemonHost, daemonPort, instance) { db ->
                AgentDatabaseClient(db).saveAsset(
                    kind = "profile",
                    name = name,
                    description = document.description?.trim().orEmpty(),
                    meta = (meta ?: AkibaJson.mapper.createObjectNode()).toString(),
                )
            }
            call.respond(mapOf("assetId" to savedId, "name" to name))
        } catch (e: DatabaseClient.DatabaseDaemonException) {
            val (status, body) = errorPayload(e)
            call.respond(status, body)
        }
    }

    // ------ Delete --------------------------------------------------------
    delete("/agent/profiles/{id}") {
        if (!call.requireAuthenticated()) return@delete
        val instance = call.requireInstanceHeader() ?: return@delete
        val id = call.parameters["id"].orEmpty()
        if (id.isBlank()) {
            return@delete call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Missing profile id"))
        }
        try {
            // A conversation still pointing at it would read a profile that is gone, so the
            // count is reported rather than quietly leaving it to fail on the next turn.
            val deleted = withDaemonSession(daemonHost, daemonPort, instance) { db ->
                AgentDatabaseClient(db).deleteAsset(id)
            }
            if (deleted == 0) {
                return@delete call.respond(HttpStatusCode.NotFound, mapOf("error" to "No profile $id"))
            }
            call.respond(mapOf("deleted" to deleted))
        } catch (e: DatabaseClient.DatabaseDaemonException) {
            val (status, body) = errorPayload(e)
            call.respond(status, body)
        }
    }
}
