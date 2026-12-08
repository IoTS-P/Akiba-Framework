package org.iotsplab.akiba.server.routes

import ghidra.program.util.DefaultLanguageService
import org.iotsplab.akiba.managers.ProgramManager
import org.iotsplab.akiba.managers.WorkspaceManager
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import org.apache.logging.log4j.LogManager

private val languageLog = LogManager.getLogger("LanguageRoutes")

/** How many languages one response may carry, so a mistyped limit cannot stream the whole catalogue. */
private const val MAX_LANGUAGES = 2000

/**
 * The languages Ghidra can open, each with the compiler specs it accepts.
 *
 * Choosing a language and a compiler spec is what "re-import as something else"
 * means, and only Ghidra knows which pairs are legal: a spec id that a language
 * does not define makes the importer fail. So the list is read from the language
 * service rather than assembled here.
 *
 * Query parameters, all optional:
 * - `processor` narrows to one family, e.g. `ARM`
 * - `q` matches the id or the description, case-insensitively
 * - `limit` caps the response (default 300)
 */
fun Route.languageRoutes() {
    // One line at startup, so a deployment whose Ghidra data is missing says so in
    // the log instead of in a user's first dropdown. The catalogue is empty until
    // the Ghidra application has been initialized, hence the call first.
    runCatching {
        WorkspaceManager.initializeGhidra()
            .let { ok -> if (ok) describeLanguages(null, null, MAX_LANGUAGES).size else -1 }
    }.onSuccess {
        if (it >= 0) {
            languageLog.info("[languages] the catalogue holds {} languages", it)
            // The dropdown filters by processor, so the spellings matter: log them once.
            val processors = runCatching {
                DefaultLanguageService.getLanguageService()
                    .getLanguageDescriptions(false)
                    .map { it.processor }
                    .distinct()
                    .sorted()
            }.getOrDefault(emptyList())
            languageLog.info("[languages] processors: {}", processors.joinToString(", "))
        } else {
            languageLog.warn("[languages] Ghidra did not initialize, so the catalogue is empty")
        }
    }.onFailure {
        languageLog.warn("[languages] the catalogue is unavailable: {}", it.message)
    }

    get("/languages") {
        if (!call.requireAuthenticated()) return@get
        val processor = call.request.queryParameters["processor"]?.trim()?.takeIf { it.isNotEmpty() }
        val query = call.request.queryParameters["q"]?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 300)
            .coerceIn(1, MAX_LANGUAGES)

        val languages = try {
            describeLanguages(processor, query, limit)
        } catch (e: Exception) {
            languageLog.error("[languages] could not read the language catalogue: ${e.message}", e)
            return@get call.respond(
                HttpStatusCode.InternalServerError,
                mapOf("error" to "Could not read the language catalogue: ${e.message}"),
            )
        }
        // Written out by hand rather than left to content negotiation: the payload is
        // large, and a reply whose shape surprises the browser is worth logging with
        // its own size rather than guessing at it later.
        val json = com.fasterxml.jackson.module.kotlin.jacksonObjectMapper()
            .writeValueAsString(mapOf("languages" to languages))
        languageLog.info(
            "[languages] answered {} entries, {} chars (processor={}, q={}, limit={})",
            languages.size, json.length, processor ?: "-", query ?: "-", limit
        )
        call.respondText(json, ContentType.Application.Json)
    }

    /** The formats a re-import can force, i.e. the loaders this build carries. */
    get("/languages/formats") {
        if (!call.requireAuthenticated()) return@get
        call.respond(mapOf("formats" to ProgramManager.formats))
    }

    get("/languages/processors") {
        if (!call.requireAuthenticated()) return@get
        val processors = try {
            DefaultLanguageService.getLanguageService()
                .getLanguageDescriptions(false)
                .map { it.processor }
                .distinct()
                .sorted()
        } catch (e: Exception) {
            return@get call.respond(
                HttpStatusCode.InternalServerError,
                mapOf("error" to "Could not read the language catalogue: ${e.message}"),
            )
        }
        call.respond(mapOf("processors" to processors))
    }
}

private fun describeLanguages(processor: String?, query: String?, limit: Int): List<Map<String, Any?>> =
    DefaultLanguageService.getLanguageService()
        .getLanguageDescriptions(false)
        .asSequence()
        .filter { processor == null || it.processor.toString().equals(processor, true) }
        .filter { query == null || matches(it.languageID.idAsString, it.description ?: "", query) }
        .sortedBy { it.languageID.idAsString }
        .take(limit)
        .map { language ->
            mapOf(
                "id" to language.languageID.idAsString,
                "description" to language.description,
                "processor" to language.processor,
                "bits" to language.size,
                "endian" to language.endian.toString(),
                "variant" to language.variant,
                "compilerSpecs" to language.compatibleCompilerSpecDescriptions.map { spec ->
                    mapOf("id" to spec.compilerSpecID.idAsString, "name" to spec.compilerSpecName)
                },
            )
        }
        .toList()

private fun matches(id: String, description: String, query: String): Boolean =
    id.lowercase().contains(query) || description.lowercase().contains(query)
