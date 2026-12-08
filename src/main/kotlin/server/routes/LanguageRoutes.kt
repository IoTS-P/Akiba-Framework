package org.iotsplab.akiba.server.routes

import ghidra.program.util.DefaultLanguageService
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import org.apache.logging.log4j.LogManager
import org.iotsplab.akiba.managers.ProgramManager
import org.iotsplab.akiba.managers.WorkspaceManager

private val languageLog = LogManager.getLogger("LanguageRoutes")

/** How many languages one response may carry, so a mistyped limit cannot stream the whole catalogue. */
private const val MAX_LANGUAGES = 2000

/**
 * The languages Ghidra can open, each with the compiler specs it accepts.
 *
 * Choosing a language and a compiler spec is what "re-import as something else"
 * means, and only Ghidra knows which pairs are legal: a spec id a language does not
 * define makes the importer fail. So the list is read from the language service
 * rather than assembled here.
 *
 * The reply is written by hand instead of being handed to a converter. The payload
 * is a large nested map whose values are all strings and numbers, and the one thing
 * that must never happen is a body the browser cannot parse — with the converter in
 * the path that is exactly what happened.
 *
 * Query parameters, all optional:
 * - `processor` narrows to one family, e.g. `ARM`
 * - `q` matches the id or the description, case-insensitively
 * - `limit` caps the response (default 300)
 */
fun Route.languageRoutes() {
    // One line at startup, so a deployment whose Ghidra data is missing says so in the
    // log instead of in a user's first dropdown. The catalogue is empty until the
    // Ghidra application has been initialized, hence the call first.
    runCatching {
        if (WorkspaceManager.initializeGhidra()) describeLanguages(null, null, MAX_LANGUAGES).size else -1
    }.onSuccess { count ->
        if (count >= 0) {
            languageLog.info("[languages] the catalogue holds {} languages", count)
            // Build the reply once at startup too: if quoting it ever fails, that is a
            // deployment problem worth knowing before a browser asks for it.
            runCatching { languagesJson(describeLanguages(null, null, MAX_LANGUAGES)).length }
                .onSuccess { languageLog.info("[languages] the full reply is {} chars", it) }
                .onFailure { languageLog.error("[languages] the reply cannot be built: {}", it.toString(), it) }
            val processors = runCatching {
                DefaultLanguageService.getLanguageService()
                    .getLanguageDescriptions(false)
                    .map { it.processor }
                    .distinct()
                    .sorted()
            }.getOrDefault(emptyList())
            languageLog.info("[languages] processors: {}", processors.joinToString(", "))
            // Two samples, so a compiler list that looks wrong can be checked against Ghidra
            // instead of against the UI.
            listOf("x86:LE:32:default", "ARM:LE:32:v8").forEach { id ->
                val specs = runCatching {
                    DefaultLanguageService.getLanguageService()
                        .getLanguageDescription(ghidra.program.model.lang.LanguageID(id))
                        ?.compatibleCompilerSpecDescriptions
                        ?.map { it.compilerSpecID.idAsString }
                }.getOrNull()
                languageLog.info("[languages] {} offers specs {}", id, specs)
            }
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

        try {
            val languages = describeLanguages(processor, query, limit)
            val payload = languagesJson(languages)
            languageLog.info(
                "[languages] answered {} entries, {} chars (processor={}, q={}, limit={})",
                languages.size, payload.length, processor ?: "-", query ?: "-", limit,
            )
            call.respondText(payload, ContentType.Application.Json)
        } catch (e: Exception) {
            languageLog.error("[languages] failed: {}", e.toString(), e)
            call.respond(
                HttpStatusCode.InternalServerError,
                mapOf("error" to "Could not read the language catalogue: ${e.message}"),
            )
        }
    }

    /** The formats a re-import can force, i.e. the loaders this build carries. */
    get("/languages/formats") {
        if (!call.requireAuthenticated()) return@get
        try {
            call.respond(mapOf("formats" to ProgramManager.formats))
        } catch (e: Exception) {
            languageLog.error("[languages] formats failed: {}", e.toString(), e)
            call.respond(
                HttpStatusCode.InternalServerError,
                mapOf("error" to "Could not list the formats: ${e.message}"),
            )
        }
    }

    get("/languages/processors") {
        if (!call.requireAuthenticated()) return@get
        try {
            val processors = DefaultLanguageService.getLanguageService()
                .getLanguageDescriptions(false)
                .map { it.processor }
                .distinct()
                .sorted()
            call.respond(mapOf("processors" to processors))
        } catch (e: Exception) {
            call.respond(
                HttpStatusCode.InternalServerError,
                mapOf("error" to "Could not read the language catalogue: ${e.message}"),
            )
        }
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

/** `{"languages":[…]}`: the values are ids, names and numbers, so quoting them is enough. */
private fun languagesJson(languages: List<Map<String, Any?>>): String = buildString(4096) {
    append("{\"languages\":[")
    languages.forEachIndexed { index, language ->
        if (index > 0) append(',')
        append('{')
        append("\"id\":").append(jsonString(language["id"] as? String))
        append(",\"description\":").append(jsonString(language["description"] as? String))
        append(",\"processor\":").append(jsonString(language["processor"] as? String))
        append(",\"bits\":").append((language["bits"] as? Int) ?: 0)
        append(",\"endian\":").append(jsonString(language["endian"] as? String))
        append(",\"variant\":").append(jsonString(language["variant"] as? String))
        append(",\"compilerSpecs\":[")
        @Suppress("UNCHECKED_CAST")
        val specs = language["compilerSpecs"] as? List<Map<String, Any?>> ?: emptyList()
        specs.forEachIndexed { specIndex, spec ->
            if (specIndex > 0) append(',')
            append("{\"id\":").append(jsonString(spec["id"] as? String))
            append(",\"name\":").append(jsonString(spec["name"] as? String)).append('}')
        }
        append("]}")
    }
    append("]}")
}

/** A JSON string literal, or `null`. Language names never carry control characters, but they are escaped anyway. */
private fun jsonString(value: String?): String {
    if (value == null) return "null"
    val builder = StringBuilder(value.length + 2)
    builder.append('"')
    value.forEach { c ->
        when (c) {
            '"' -> builder.append("\\\"")
            '\\' -> builder.append("\\\\")
            '\n' -> builder.append("\\n")
            '\r' -> builder.append("\\r")
            '\t' -> builder.append("\\t")
            else -> if (c < ' ') builder.append("\\u%04x".format(c.code)) else builder.append(c)
        }
    }
    builder.append('"')
    return builder.toString()
}
