package org.iotsplab.akiba.llm.tool.web

import com.fasterxml.jackson.databind.JsonNode
import java.io.StringReader
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import javax.xml.parsers.DocumentBuilderFactory
import org.apache.logging.log4j.LogManager
import org.iotsplab.akiba.llm.tool.core.Tool
import org.iotsplab.akiba.llm.tool.core.ToolParameter
import org.iotsplab.akiba.utils.AkibaJson
import org.xml.sax.InputSource

private val swallowedLog = LogManager.getLogger("WebSearchTool")
private val mapper = AkibaJson.mapper

private const val DEFAULT_RESULTS = 5
private const val MAX_RESULTS = 10
private const val DEFAULT_MAX_CHARS = 5000
private const val MIN_MAX_CHARS = 800
private const val MAX_MAX_CHARS = 16_000

internal data class WebSearchResult(
    val title: String,
    val url: String,
    val published: String? = null,
    val author: String? = null,
    val snippet: String = "",
)

internal class WebSearchException(message: String) : Exception(message)

/**
 * Search the public web and return a compact, cleaned list of results.
 *
 * The providers are the same MCP search services used by opencode: Exa's MCP
 * endpoint and Parallel's MCP endpoint.  Both return extracted page text
 * rather than raw HTML.  A Bing RSS endpoint is the final no-key fallback for
 * networks where the MCP services are rate limited or unavailable.
 *
 * Result pages still carry HTML fragments, entities, scripts and navigation
 * boilerplate on some providers, so each snippet goes through
 * [cleanSearchText] before it reaches the model.  Result count and total
 * output characters are capped to keep search noise out of the context.
 */
fun WebSearchTool(): Tool = Tool(
    name = "web_search",
    description = buildString {
        appendLine("Search the public web for current information: news, documentation, release notes, vulnerabilities, library usage, or facts beyond your knowledge cutoff.")
        appendLine("Returns a short ranked list with title, URL, published date when available, and a cleaned extracted snippet.")
        appendLine("There is no need to fetch raw pages just to read them: this tool already strips residual HTML/scripts, removes duplicate/blank noise, deduplicates URLs, and caps the result count and total characters.")
        appendLine("Use specific natural-language queries; include the year for recent events. Treat snippets as leads rather than proof: cite the URL and open the original page when accuracy matters.")
        appendLine("Parameters: query (required); maxResults default $DEFAULT_RESULTS (1-$MAX_RESULTS); maxChars default $DEFAULT_MAX_CHARS ($MIN_MAX_CHARS-$MAX_MAX_CHARS).")
    },
    parameters = listOf(
        ToolParameter(
            "query",
            "string",
            "What to search for. Prefer a natural-language description of the ideal page, not just keywords.",
            required = true,
        ),
        ToolParameter(
            "maxResults",
            "integer",
            "Maximum number of results to return (default $DEFAULT_RESULTS, range 1-$MAX_RESULTS).",
            required = false,
        ),
        ToolParameter(
            "maxChars",
            "integer",
            "Maximum total characters of cleaned output (default $DEFAULT_MAX_CHARS, range $MIN_MAX_CHARS-$MAX_MAX_CHARS).",
            required = false,
        ),
    ),
    timeoutSeconds = { 35 },
    contextMaxChars = 20_000,
) { args ->
    val query = (args["query"] as? String)?.trim().orEmpty()
    if (query.isBlank()) {
        return@Tool "Tool argument error for 'web_search': missing required parameter 'query'."
    }
    val maxResults = intArg(args, "maxResults", "numResults", "limit", "count")
        ?.coerceIn(1, MAX_RESULTS) ?: DEFAULT_RESULTS
    val maxChars = intArg(args, "maxChars", "max_chars")
        ?.coerceIn(MIN_MAX_CHARS, MAX_MAX_CHARS) ?: DEFAULT_MAX_CHARS
    try {
        searchWeb(query, maxResults, maxChars)
    } catch (e: Exception) {
        "Error: web_search failed: ${maskSecrets(e.message ?: e.javaClass.simpleName)}"
    }
}

/** Search with the configured providers (default: Exa -> Parallel -> Bing). */
internal fun searchWeb(
    query: String,
    maxResults: Int = DEFAULT_RESULTS,
    maxChars: Int = DEFAULT_MAX_CHARS,
    providers: List<String> = providerOrder(),
): String {
    val failures = mutableListOf<String>()
    for (provider in providers) {
        try {
            val results: List<WebSearchResult> = when (provider) {
                "exa" -> {
                    val text = callExa(query, maxResults, maxChars)
                    parseExaResults(text).ifEmpty { throw WebSearchException("no parsable results") }
                }
                "parallel" -> {
                    val text = callParallel(query)
                    parseParallelResults(text).ifEmpty { throw WebSearchException("no parsable results") }
                }
                "bing" -> {
                    val xml = callBing(query, maxResults)
                    parseBingRssResults(xml).ifEmpty { throw WebSearchException("no parsable results") }
                }
                else -> throw WebSearchException("unknown provider '$provider'")
            }
            if (results.isNotEmpty()) {
                return formatSearchResults(query, provider, results.take(maxResults), maxChars)
            }
            failures += "$provider: no results"
        } catch (e: Exception) {
            val reason = maskSecrets(e.message ?: e.javaClass.simpleName)
            failures += "$provider: $reason"
            swallowedLog.debug("web_search provider '{}' failed: {}", provider, reason)
        }
    }
    return "Error: web_search failed: ${failures.joinToString("; ").ifBlank { "no provider configured" }}"
}

/** Provider selection: explicit env first, otherwise Exa -> Parallel -> Bing. */
internal fun providerOrder(): List<String> {
    val configured = System.getenv("AKIBA_WEB_SEARCH_PROVIDER")?.trim()?.lowercase().orEmpty()
    if (configured.isNotEmpty() && configured != "auto") {
        return configured.split(',').map { it.trim() }
            .filter { it in setOf("exa", "parallel", "bing") }
            .ifEmpty { listOf("bing") }
    }
    val keyed = mutableListOf<String>()
    if (!System.getenv("EXA_API_KEY").isNullOrBlank()) keyed += "exa"
    if (!System.getenv("PARALLEL_API_KEY").isNullOrBlank()) keyed += "parallel"
    return (keyed + listOf("exa", "parallel", "bing")).distinct()
}

private fun callExa(query: String, maxResults: Int, maxChars: Int): String {
    val arguments = linkedMapOf<String, Any?>(
        "query" to query,
        "type" to "auto",
        "numResults" to maxResults,
        "livecrawl" to "fallback",
        "contextMaxCharacters" to maxChars.coerceIn(2000, MAX_MAX_CHARS),
    )
    val body = mcpRequestBody("web_search_exa", arguments)
    val responseBody = postJson(exaEndpoint(), body)
    val text = extractMcpText(responseBody)
        ?: throw WebSearchException("empty response")
    if (text.contains("You've hit Exa", ignoreCase = true) && !text.contains("Title:", ignoreCase = true)) {
        throw WebSearchException("rate limited")
    }
    return text
}

private fun callParallel(query: String): String {
    val arguments = linkedMapOf<String, Any?>(
        "objective" to query,
        "search_queries" to listOf(query),
        "session_id" to "akiba",
    )
    val body = mcpRequestBody("web_search", arguments)
    val responseBody = postJson(
        parallelEndpoint(),
        body,
        bearerToken = System.getenv("PARALLEL_API_KEY")?.trim()?.takeIf { it.isNotEmpty() },
    )
    return extractMcpText(responseBody) ?: throw WebSearchException("empty response")
}

private fun callBing(query: String, maxResults: Int): String {
    val encoded = URLEncoder.encode(query, StandardCharsets.UTF_8).replace("+", "%20")
    val url = "https://www.bing.com/search?format=rss&count=${maxOf(maxResults, 5).coerceAtMost(10)}&q=$encoded"
    return getText(url)
}

private fun exaEndpoint(): String {
    val base = System.getenv("AKIBA_WEB_SEARCH_EXA_URL")?.trim()?.takeIf { it.isNotEmpty() }
        ?: "https://mcp.exa.ai/mcp"
    val key = System.getenv("EXA_API_KEY")?.trim().orEmpty()
    if (key.isEmpty()) return base
    val separator = if (base.contains('?')) "&" else "?"
    return "$base${separator}exaApiKey=${URLEncoder.encode(key, StandardCharsets.UTF_8)}"
}

private fun parallelEndpoint(): String =
    System.getenv("AKIBA_WEB_SEARCH_PARALLEL_URL")?.trim()?.takeIf { it.isNotEmpty() }
        ?: "https://search.parallel.ai/mcp"

private fun mcpRequestBody(toolName: String, arguments: Map<String, Any?>): String =
    mapper.writeValueAsString(
        mapOf(
            "jsonrpc" to "2.0",
            "id" to 1,
            "method" to "tools/call",
            "params" to mapOf(
                "name" to toolName,
                "arguments" to arguments,
            ),
        )
    )

private val httpClient: HttpClient = HttpClient.newBuilder()
    .connectTimeout(Duration.ofSeconds(8))
    .followRedirects(HttpClient.Redirect.NORMAL)
    .build()

private fun postJson(url: String, body: String, bearerToken: String? = null): String {
    val builder = HttpRequest.newBuilder(URI.create(url))
        .timeout(Duration.ofSeconds(25))
        .header("Content-Type", "application/json")
        .header("Accept", "application/json, text/event-stream")
        .header("User-Agent", "Akiba-WebSearch/1.0")
        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
    if (!bearerToken.isNullOrBlank()) builder.header("Authorization", "Bearer $bearerToken")
    val response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
    if (response.statusCode() !in 200..299) {
        val detail = response.body().take(300).replace(Regex("\\s+"), " ")
        throw WebSearchException("HTTP ${response.statusCode()}${if (detail.isBlank()) "" else ": $detail"}")
    }
    return response.body()
}

private fun getText(url: String): String {
    val request = HttpRequest.newBuilder(URI.create(url))
        .timeout(Duration.ofSeconds(25))
        .header("User-Agent", "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 Chrome/120 Safari/537.36")
        .header("Accept", "application/rss+xml, application/xml, text/xml;q=0.9, */*;q=0.8")
        .header("Accept-Language", "en-US,en;q=0.8")
        .GET()
        .build()
    val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
    if (response.statusCode() !in 200..299) {
        throw WebSearchException("HTTP ${response.statusCode()}")
    }
    return response.body()
}

private fun maskSecrets(message: String?): String =
    (message ?: "").replace(Regex("(?i)(exaApiKey|api_key|apikey|key)=([^&\\s]+)"), "$1=***")

/** Extract the text payload from either a plain JSON-RPC body or SSE events. */
internal fun extractMcpText(body: String): String? {
    val candidates = mutableListOf<JsonNode>()
    val trimmed = body.trim()
    if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
        runCatching { mapper.readTree(trimmed) }.getOrNull()?.let(candidates::add)
    }
    for (line in body.lineSequence()) {
        val l = line.trim()
        val payload = when {
            l.startsWith("data:") -> l.removePrefix("data:").trim()
            else -> continue
        }
        if (!payload.startsWith("{") && !payload.startsWith("[")) continue
        runCatching { mapper.readTree(payload) }.getOrNull()?.let(candidates::add)
    }
    for (node in candidates) {
        val error = node.get("error")
        if (error != null && !error.isNull) {
            val msg = error.path("message").asText(error.toString())
            throw WebSearchException("provider error: $msg")
        }
        val result = node.path("result")
        if (result.isMissingNode || result.isNull) continue
        if (result.path("_meta").path("ai.exa/rateLimited").asBoolean(false)) {
            throw WebSearchException("rate limited")
        }
        if (result.path("isError").asBoolean(false)) {
            val msg = result.path("content").path(0).path("text").asText("tool error")
            throw WebSearchException("provider error: $msg")
        }
        val content = result.path("content")
        if (content.isArray) {
            val texts = content.mapNotNull { item ->
                item.path("text").asText(null)?.takeIf { it.isNotBlank() }
            }
            if (texts.isNotEmpty()) return texts.joinToString("\n\n")
        }
    }
    return null
}

internal fun parseExaResults(text: String): List<WebSearchResult> {
    val titleMatches = Regex("(?m)^Title:\\s*(.*)$").findAll(text).toList()
    if (titleMatches.isEmpty()) return emptyList()
    return titleMatches.mapIndexedNotNull { index, match ->
        val end = titleMatches.getOrNull(index + 1)?.range?.first ?: text.length
        val section = text.substring((match.range.last + 1).coerceAtMost(end), end)
        val lines = section.lines()
        val url = field(lines, "URL:") ?: return@mapIndexedNotNull null
        if (!isHttpUrl(url)) return@mapIndexedNotNull null
        val published = field(lines, "Published:")?.takeUnless(::isNullish)
        val author = field(lines, "Author:")?.takeUnless(::isNullish)
        val highlightsIndex = lines.indexOfFirst { it.trim().startsWith("Highlights:", ignoreCase = true) }
        val snippet = if (highlightsIndex >= 0) {
            lines.drop(highlightsIndex + 1).joinToString("\n").trim()
        } else {
            lines.filterNot {
                val t = it.trim()
                t.startsWith("URL:") || t.startsWith("Published:") || t.startsWith("Author:")
            }.joinToString("\n").trim()
        }
        val title = match.groupValues[1].trim().ifBlank { url }
        WebSearchResult(
            title = title,
            url = url,
            published = published,
            author = author,
            snippet = snippet,
        )
    }
}

private fun field(lines: List<String>, prefix: String): String? =
    lines.firstOrNull { it.trimStart().startsWith(prefix, ignoreCase = true) }
        ?.trimStart()
        ?.substring(prefix.length)
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

internal fun parseParallelResults(text: String): List<WebSearchResult> {
    val root = runCatching { mapper.readTree(text) }.getOrNull() ?: return emptyList()
    val results = root.path("results")
    if (!results.isArray) return emptyList()
    return results.mapNotNull { node ->
        val url = node.path("url").asText("").trim()
        if (!isHttpUrl(url)) return@mapNotNull null
        val title = node.path("title").asText("").trim().ifBlank { url }
        val published = node.path("publish_date").asText(null)?.trim()?.takeUnless(::isNullish)
        val author = node.path("author").asText(null)?.trim()?.takeUnless(::isNullish)
        val excerpts = node.path("excerpts")
        val snippet = if (excerpts.isArray) {
            excerpts.mapNotNull { it.asText(null)?.takeIf(String::isNotBlank) }.joinToString("\n")
        } else {
            excerpts.asText("")
        }
        WebSearchResult(title = title, url = url, published = published, author = author, snippet = snippet)
    }
}

internal fun parseBingRssResults(xml: String): List<WebSearchResult> {
    val factory = DocumentBuilderFactory.newInstance()
    runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
    runCatching { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
    runCatching { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
    factory.isXIncludeAware = false
    factory.isExpandEntityReferences = false
    val doc = factory.newDocumentBuilder().parse(InputSource(StringReader(xml)))
    val items = doc.getElementsByTagName("item")
    val results = mutableListOf<WebSearchResult>()
    for (i in 0 until items.length) {
        val item = items.item(i)
        val childElements = item.childNodes
        var title = ""
        var link = ""
        var description = ""
        var pubDate: String? = null
        for (j in 0 until childElements.length) {
            val node = childElements.item(j)
            when (node.nodeName.lowercase()) {
                "title" -> title = node.textContent?.trim().orEmpty()
                "link" -> link = node.textContent?.trim().orEmpty()
                "description" -> description = node.textContent?.trim().orEmpty()
                "pubdate" -> pubDate = node.textContent?.trim()?.takeIf { it.isNotEmpty() }
            }
        }
        if (!isHttpUrl(link)) continue
        results.add(
            WebSearchResult(
                title = title.ifBlank { link },
                url = link,
                published = pubDate,
                snippet = description,
            )
        )
    }
    return results
}

/** Strip HTML/markdown noise, normalize whitespace and bound one text field. */
internal fun cleanSearchText(raw: String, maxChars: Int): String {
    if (raw.isBlank() || maxChars <= 0) return ""
    var text = raw
    text = text.replace(Regex("(?is)<script\\b[^>]*>.*?</script>"), " ")
    text = text.replace(Regex("(?is)<style\\b[^>]*>.*?</style>"), " ")
    text = text.replace(Regex("(?is)<noscript\\b[^>]*>.*?</noscript>"), " ")
    text = text.replace(Regex("(?s)<!--.*?-->"), " ")
    text = text.replace(Regex("(?i)<\\s*(?:br|/p|/div|/li|/h[1-6]|/tr|/td|/th)\\b[^>]*>"), "\n")
    text = text.replace(Regex("(?is)<[^>]{1,2000}>"), " ")
    text = decodeHtmlEntities(text)
    text = text.replace(Regex("!\\[[^\\]]*\\]\\([^)]*\\)"), " ")

    val lines = text.lines().map { it.replace(Regex("[ \\t\\x0B\\f\\r]+"), " ").trim() }
    val cleaned = ArrayList<String>(lines.size)
    var previousBlank = false
    var previousLine: String? = null
    for (line in lines) {
        if (line.isEmpty()) {
            if (cleaned.isNotEmpty() && !previousBlank) cleaned.add("")
            previousBlank = true
            continue
        }
        if (line.matches(Regex("^[-_=*#~]{3,}$"))) continue
        if (line == previousLine) continue
        cleaned.add(line)
        previousBlank = false
        previousLine = line
    }
    var result = cleaned.joinToString("\n").trim()
    if (result.length > maxChars) {
        val cut = result.take(maxChars)
        val lastSpace = cut.lastIndexOf(' ')
        result = (if (lastSpace > maxChars * 0.7) cut.substring(0, lastSpace) else cut).trimEnd() + " …"
    }
    return result
}

private val HTML_ENTITIES = mapOf(
    "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ",
    "ndash" to "–", "mdash" to "—", "hellip" to "…", "lsquo" to "‘", "rsquo" to "’",
    "ldquo" to "“", "rdquo" to "”", "copy" to "©", "reg" to "®", "trade" to "™",
)

private fun decodeHtmlEntities(text: String): String {
    if (!text.contains('&')) return text
    return Regex("&(#x[0-9a-fA-F]+|#\\d+|[a-zA-Z][a-zA-Z0-9]+);").replace(text) { m ->
        val key = m.groupValues[1]
        val decoded = when {
            key.startsWith("#x", ignoreCase = true) ->
                key.substring(2).toIntOrNull(16)?.let(::codePointString)
            key.startsWith("#") -> key.substring(1).toIntOrNull()?.let(::codePointString)
            else -> HTML_ENTITIES[key.lowercase()]
        }
        decoded ?: m.value
    }
}

private fun codePointString(codePoint: Int): String? =
    if (Character.isValidCodePoint(codePoint)) String(Character.toChars(codePoint)) else null

internal fun formatSearchResults(
    query: String,
    provider: String,
    results: List<WebSearchResult>,
    maxChars: Int,
): String {
    val limit = maxChars.coerceAtLeast(400)
    val deduped = results
        .filter { isHttpUrl(it.url) }
        .distinctBy { urlKey(it.url) }
    if (deduped.isEmpty()) return "No web search results found for \"${cleanSearchText(query, 200)}\"."
    val header = "Web search: \"${cleanSearchText(query, 200)}\" (${deduped.size} result(s), provider: $provider)\n"
    val metadata = deduped.mapIndexed { i, r ->
        buildString {
            appendLine("${i + 1}. ${cleanSearchText(r.title.ifBlank { r.url }, 240)}")
            appendLine("   URL: ${r.url.trim()}")
            r.published?.let { appendLine("   Published: ${cleanSearchText(it, 100)}") }
            r.author?.let { appendLine("   Author: ${cleanSearchText(it, 100)}") }
        }
    }
    val reserved = header.length + metadata.sumOf { it.length } + deduped.size * 8
    val perSnippet = ((limit - reserved) / deduped.size).coerceIn(120, 2000)
    val out = buildString {
        append(header)
        deduped.forEachIndexed { i, r ->
            append(metadata[i])
            val snippet = cleanSearchText(r.snippet, perSnippet)
            if (snippet.isNotBlank()) {
                append("   ").append(snippet.replace("\n", "\n   ")).append('\n')
            }
            append('\n')
        }
    }
    val trimmed = out.trimEnd()
    if (trimmed.length <= limit) return trimmed
    val marker = "\n… [web_search output truncated to $limit chars]"
    return trimmed.take((limit - marker.length).coerceAtLeast(0)).trimEnd() + marker
}

private fun isHttpUrl(url: String?): Boolean {
    if (url.isNullOrBlank()) return false
    if (url.any { it.isWhitespace() }) return false
    return try {
        val uri = URI(url.trim())
        (uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) && !uri.host.isNullOrBlank()
    } catch (_: Exception) {
        false
    }
}

private fun isNullish(value: String): Boolean =
    value.isBlank() || value.equals("N/A", ignoreCase = true) || value.equals("null", ignoreCase = true)

private fun urlKey(url: String): String = url.trim().trimEnd('/').lowercase()

private fun intArg(args: Map<String, Any?>, vararg keys: String): Int? =
    keys.firstNotNullOfOrNull { key ->
        when (val value = args[key]) {
            is Number -> value.toInt()
            is String -> value.trim().toIntOrNull()
            else -> null
        }
    }
