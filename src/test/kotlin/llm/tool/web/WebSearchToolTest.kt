package org.iotsplab.akiba.llm.tool.web

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebSearchToolTest {

    @Test
    fun `tool schema exposes bounded search controls`() {
        val tool = WebSearchTool()
        assertEquals("web_search", tool.name)
        assertTrue(tool.parameters.any { it.name == "query" && it.required })
        assertTrue(tool.parameters.any { it.name == "maxResults" && !it.required })
        assertTrue(tool.parameters.any { it.name == "maxChars" && !it.required })
        assertEquals(20_000, tool.contextMaxChars)
    }

    @Test
    fun `html scripts styles and entities are stripped from search text`() {
        val raw = """
            <html><head><style>body{color:red}</style><script>alert("x")</script></head>
            <body><h1>Memory &amp; Tools</h1>
            <p>Use&nbsp;<b>web_search</b> for exact&nbsp;facts &amp; &#x27;quotes&#x27;.</p>
            <div>Menu</div><div>Menu</div></body></html>
        """.trimIndent()
        val cleaned = cleanSearchText(raw, 2000)
        assertFalse(cleaned.contains('<'))
        assertFalse(cleaned.contains("alert"))
        assertFalse(cleaned.contains("color:red"))
        assertTrue(cleaned.contains("Memory & Tools"))
        assertTrue(cleaned.contains("Use web_search"))
        assertTrue(cleaned.contains("'quotes'"))
        assertEquals(1, Regex("(?m)^Menu$").findAll(cleaned).count(), "duplicate noise lines collapse")
    }

    @Test
    fun `exa result blocks become structured results`() {
        val text = """
            Title: First result
            URL: https://example.com/a
            Published: 2026-12-01
            Author: N/A
            Highlights:
            # Heading
            <b>Useful</b> snippet &amp; details.

            Title: Second result
            URL: https://example.com/b
            Published: N/A
            Author: Alice
            Highlights:
            Another snippet
        """.trimIndent()
        val results = parseExaResults(text)
        assertEquals(2, results.size)
        assertEquals("First result", results[0].title)
        assertEquals("https://example.com/a", results[0].url)
        assertEquals("2026-12-01", results[0].published)
        assertNull(results[0].author)
        assertTrue(results[0].snippet.contains("Heading"))
        assertEquals("Second result", results[1].title)
        assertNull(results[1].published)
        assertEquals("Alice", results[1].author)
    }

    @Test
    fun `parallel excerpts become structured results`() {
        val payload = """
            {"search_id":"s1","results":[
              {"url":"https://example.com/p","title":"Parallel title","publish_date":"2025-05-01",
               "excerpts":["First excerpt","Second excerpt"]},
              {"url":"ftp://bad.example/x","title":"Skipped","excerpts":[]}
            ]}
        """.trimIndent()
        val results = parseParallelResults(payload)
        assertEquals(1, results.size)
        assertEquals("Parallel title", results[0].title)
        assertEquals("https://example.com/p", results[0].url)
        assertEquals("2025-05-01", results[0].published)
        assertTrue(results[0].snippet.contains("First excerpt"))
        assertTrue(results[0].snippet.contains("Second excerpt"))
    }

    @Test
    fun `bing rss items are parsed and their markup is cleaned`() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <rss version="2.0"><channel>
              <item>
                <title>Bing &amp; Title</title>
                <link>https://example.com/bing</link>
                <description>&lt;b&gt;Bing&lt;/b&gt; snippet &amp;amp; ok</description>
                <pubDate>Mon, 01 Jan 2026 00:00:00 GMT</pubDate>
              </item>
            </channel></rss>
        """.trimIndent()
        val results = parseBingRssResults(xml)
        assertEquals(1, results.size)
        assertEquals("Bing & Title", results[0].title)
        assertEquals("https://example.com/bing", results[0].url)
        val formatted = formatSearchResults("query", "bing", results, 2000)
        assertTrue(formatted.contains("Bing snippet & ok"))
        assertFalse(formatted.contains("<b>"))
    }

    @Test
    fun `mcp text extraction reads sse and rejects rate limit notices`() {
        val sse = "event: message\n" +
            "data: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"hello\"}]}}\n"
        assertEquals("hello", extractMcpText(sse))
        assertEquals(
            "plain",
            extractMcpText("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"plain\"}]}}")
        )

        val limited = "data: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"_meta\":{\"ai.exa/rateLimited\":true},\"content\":[{\"type\":\"text\",\"text\":\"You've hit your limit\"}]}}\n"
        assertFailsWith<WebSearchException> { extractMcpText(limited) }
    }

    @Test
    fun `formatted results deduplicate urls and respect the character cap`() {
        val results = listOf(
            WebSearchResult(
                title = "One",
                url = "https://example.com/x",
                published = "2026-01-01",
                author = "Bob",
                snippet = "A".repeat(4000),
            ),
            WebSearchResult(
                title = "Duplicate",
                url = "https://example.com/x/",
                snippet = "duplicate",
            ),
            WebSearchResult(
                title = "Two",
                url = "https://example.com/y",
                snippet = "B".repeat(4000),
            ),
        )
        val out = formatSearchResults("test query", "exa", results, 1200)
        assertTrue(out.length <= 1200, "length was ${out.length}")
        assertTrue(out.contains("provider: exa"))
        assertEquals(1, Regex("https://example\\.com/x").findAll(out).count())
        assertTrue(out.contains("https://example.com/y"))
        assertFalse(out.contains("Duplicate"))
    }
}
