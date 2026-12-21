package org.iotsplab.akiba.managers

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.time.Duration
import org.apache.logging.log4j.LogManager
import org.apache.logging.log4j.Logger
import org.iotsplab.akiba.utils.AkibaJson
import org.iotsplab.akiba.utils.InternalToken

/**
 * Lets a resident worker hand a freshly read project tree to the server's index.
 *
 * The worker has no database pool and its direct `ProjectIndex` writes are no-ops;
 * without this, a program copied in a conversation stayed invisible to `programs()`
 * until the end of the turn.
 */
object ProjectIndexPublisher {
    private val logger: Logger = LogManager.getLogger("ProjectIndexPublisher")

    fun publish(
        project: String,
        projectDirectory: Path,
        entries: List<ProjectPrograms.Entry>,
    ): Boolean {
        val port = System.getenv("AKIBA_MANUAL_AGENT_SERVER_PORT")?.toIntOrNull() ?: return false
        val instance = System.getenv("AKIBA_MANUAL_AGENT_INSTANCE")?.takeIf { it.isNotBlank() } ?: return false
        val token = InternalToken.readOrNull() ?: return false
        return try {
            val payload = mapOf(
                "project" to project,
                "entries" to entries.map { entry ->
                    buildMap {
                        put("path", entry.path)
                        put("name", entry.name)
                        put("folder", entry.folder)
                        put("size", entry.size)
                        put("modified", entry.modified)
                        entry.programId?.let { put("programId", it) }
                        entry.binaryId?.let { put("binaryId", it) }
                    }
                },
            )
            val body = AkibaJson.mapper.writeValueAsString(payload)
            val request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:$port/api/agent/internal/project/index"))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("X-Akiba-Instance", instance)
                .header(InternalToken.HEADER, token)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build()
            val response = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build()
                .send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() !in 200..299) {
                logger.warn("Project index publish failed: HTTP {}", response.statusCode())
            }
            response.statusCode() in 200..299
        } catch (e: Exception) {
            logger.warn("Project index publish failed: {}", e.message)
            false
        }
    }
}
