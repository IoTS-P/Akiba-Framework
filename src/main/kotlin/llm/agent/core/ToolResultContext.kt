package org.iotsplab.akiba.llm.agent.core

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import org.iotsplab.akiba.llm.memory.AgentChatMessage
import org.iotsplab.akiba.llm.tool.core.ToolOutputFiles

/**
 * Shapes a tool's output for the model.
 *
 * The full text lives in a workspace file; the model gets 8 000 characters at most. Longer
 * outputs are shown as their first 2 000 and last 6 000 characters, with a marker saying where
 * the file is — the middle is still in the file unless the file itself was trimmed.
 */
object ToolResultContext {
    /** Characters of tool output one observation shows. */
    const val CONTEXT_MAX_CHARS = 8_000

    /** First characters shown when the output is longer than [CONTEXT_MAX_CHARS]. */
    const val CONTEXT_HEAD_CHARS = 2_000

    /** Last characters shown when the output is longer than [CONTEXT_MAX_CHARS]. */
    const val CONTEXT_TAIL_CHARS = 6_000

    const val HISTORICAL_CONTEXT_MAX_BYTES = 2_000
    const val HISTORICAL_HEAD_BYTES = 1_600
    const val HISTORICAL_TAIL_BYTES = 400

    /**
     * What the output file holds. The database keeps only the file path plus these numbers
     * (and the hash, which duplicate detection compares).
     */
    data class StoredResult(
        val originalBytes: Int,
        val storedBytes: Int,
        val truncated: Boolean,
        val sha256: String,
        val storagePolicy: String,
    )

    /**
     * Builds the metadata of a call's output; [saved] is what writing the file reported.
     * [inline] is for tools that skip the output file: the observation itself is the only
     * stored copy, so nothing is reported as truncated on disk.
     */
    fun prepareForStorage(raw: String, saved: ToolOutputFiles.Saved? = null, inline: Boolean = false): StoredResult {
        val originalBytes = byteSize(raw)
        if (inline) {
            return StoredResult(
                originalBytes = originalBytes,
                storedBytes = originalBytes,
                truncated = false,
                sha256 = sha256Hex(raw),
                storagePolicy = "inline",
            )
        }
        return StoredResult(
            originalBytes = originalBytes,
            storedBytes = saved?.writtenBytes ?: originalBytes,
            truncated = saved?.truncated ?: false,
            sha256 = sha256Hex(raw),
            storagePolicy = if (saved?.truncated == true) "file_head_tail_1000kb" else "file",
        )
    }

    fun formatCurrentResult(
        raw: String,
        stored: StoredResult,
        outputPath: String? = null,
        maxChars: Int = CONTEXT_MAX_CHARS,
    ): String {
        val header = buildString {
            if (stored.truncated) {
                appendLine("⚠️ TRUNCATED: The output (${stored.originalBytes} bytes) is too large for its output file.")
                appendLine(
                    "  The file keeps the first ${ToolOutputFiles.FILE_HEAD_BYTES / 1024} KiB and the last " +
                        "${ToolOutputFiles.FILE_TAIL_BYTES / 1024} KiB (${stored.storedBytes} bytes)."
                )
                appendLine("  The middle of the output was dropped; do NOT assume it was empty.")
                appendLine()
            }
            appendLine("[Tool result context view]")
            if (outputPath != null) {
                appendLine("${ToolOutputFiles.OUTPUT_FILE_LINE}$outputPath")
            }
            appendLine("original_bytes: ${stored.originalBytes}")
            appendLine("stored_bytes: ${stored.storedBytes}")
            appendLine("storage_policy: ${stored.storagePolicy}")
            appendLine("sha256: ${stored.sha256}")
            if (outputPath != null) {
                appendLine("The full output is saved in that file — read it with read_file when you need more than this view.")
            }
        }
        val headChars = minOf(CONTEXT_HEAD_CHARS, maxChars)
        val tailChars = (maxChars - headChars).coerceAtLeast(0)
        val body = if (raw.length <= maxChars) {
            raw
        } else {
            buildString {
                append(raw.take(headChars))
                appendLine()
                append(
                    "⚠️ TRUNCATED for context: total ${raw.length} characters; only the first " +
                        "$headChars and the last $tailChars are shown. "
                )
                if (outputPath != null) {
                    append("More is in $outputPath — read it with read_file.")
                } else {
                    append("The rest was omitted.")
                }
                appendLine()
                append(raw.takeLast(tailChars))
            }
        }
        return header + body
    }

    /**
     * Tools whose output is reference material the model asked for by name (a skill document,
     * a file page, a stored result). Their text is kept whole even when it ages out of the
     * recent-results window; squeezing it to 2k made the agent re-read every skill in
     * fragments.
     */
    private val REFERENCE_TOOLS = setOf("read_skill", "read_workspace_file", "read_history_tool_call")

    /**
     * Keep the complete tool batch of the latest assistant reply (up to
     * [MAX_BATCH_TOOL_CALLS] results), and compact only older batches.
     *
     * A fixed result count would split a batched reply: with one result kept, the first
     * four of a five-call batch would arrive already squeezed to 2 KB. Grouping by the
     * last assistant message keeps the whole current batch visible while every older
     * batch is compacted, and the rewrite never slides deeper than one assistant step.
     */
    fun compactHistoricalToolMessages(messages: List<AgentChatMessage>): List<AgentChatMessage> {
        val lastAssistant = messages.indexOfLast { it.role == "assistant" }
        val lastToolIndex = messages.indexOfLast { it.role == "tool" }
        val keep: Set<Int> = when {
            lastToolIndex < 0 -> emptySet()
            lastAssistant < 0 -> setOf(lastToolIndex)
            else -> messages.indices.filter { it > lastAssistant && messages[it].role == "tool" }.toSet()
        }
        return messages.mapIndexed { index, message ->
            if (message.role != "tool" || index in keep ||
                message.toolName in REFERENCE_TOOLS ||
                byteSize(message.content) <= HISTORICAL_CONTEXT_MAX_BYTES
            ) {
                message
            } else {
                val outputPath = extractOutputFile(message.content)
                val prefix = buildString {
                    append("[Historical tool result compacted for context")
                    if (outputPath != null) append("; output_file=$outputPath")
                    appendLine("]")
                    if (outputPath != null) appendLine("The full output is in $outputPath — read it with read_file.")
                }
                val outcome = boundedHeadTail(
                    text = message.content,
                    maxBytes = HISTORICAL_CONTEXT_MAX_BYTES,
                    preferredHeadBytes = HISTORICAL_HEAD_BYTES,
                    preferredTailBytes = HISTORICAL_TAIL_BYTES,
                    prefix = prefix
                )
                message.copy(content = outcome.result)
            }
        }
    }

    /**
     * Result of [boundedHeadTail]: the formatted string plus a flag
     * indicating whether the [text] had to be trimmed to fit [maxBytes].
     */
    private data class HeadTailOutcome(
        val result: String,
        val truncated: Boolean,
    )

    /**
     * Fit `prefix + text` into [maxBytes] (UTF-8).  When the text fits
     * entirely, returns it verbatim with `truncated=false`.  Otherwise a
     * head/tail snapshot is taken with a prominent `⚠️ TRUNCATED` marker
     * between the two halves so the LLM cannot overlook the cut.
     */
    private fun boundedHeadTail(
        text: String,
        maxBytes: Int,
        preferredHeadBytes: Int,
        preferredTailBytes: Int,
        prefix: String
    ): HeadTailOutcome {
        val prefixBytes = byteSize(prefix)
        if (prefixBytes >= maxBytes) {
            return HeadTailOutcome(takeUtf8Prefix(prefix, maxBytes), truncated = true)
        }
        val remaining = maxBytes - prefixBytes
        if (byteSize(text) <= remaining) {
            return HeadTailOutcome(prefix + text, truncated = false)
        }

        val originalTextBytes = byteSize(text)
        val marker = buildString {
            appendLine()
            append("⚠️ TRUNCATED: ${originalTextBytes} original bytes in this section; ")
            append("only head + tail shown below. ")
            append("The middle portion was omitted to fit the context budget.")
            appendLine()
            appendLine()
        }
        val markerBytes = byteSize(marker)
        val contentBudget = (remaining - markerBytes).coerceAtLeast(0)
        val headBudget = minOf(preferredHeadBytes, (contentBudget * 3) / 4)
        val tailBudget = minOf(preferredTailBytes, contentBudget - headBudget)
        val adjustedHead = (contentBudget - tailBudget).coerceAtLeast(0)
        val result = prefix + takeUtf8Prefix(text, adjustedHead) + marker + takeUtf8Suffix(text, tailBudget)
        return HeadTailOutcome(result, truncated = true)
    }

    fun byteSize(text: String): Int = text.toByteArray(StandardCharsets.UTF_8).size

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun extractOutputFile(text: String): String? =
        Regex("(?m)^" + Regex.escape(ToolOutputFiles.OUTPUT_FILE_LINE) + "(.+)$")
            .find(text)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }

    private fun takeUtf8Prefix(text: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        val out = StringBuilder()
        var bytes = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val s = String(Character.toChars(cp))
            val b = byteSize(s)
            if (bytes + b > maxBytes) break
            out.append(s)
            bytes += b
            i += Character.charCount(cp)
        }
        return out.toString()
    }

    private fun takeUtf8Suffix(text: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        val parts = ArrayDeque<String>()
        var bytes = 0
        var i = text.length
        while (i > 0) {
            val cp = text.codePointBefore(i)
            val s = String(Character.toChars(cp))
            val b = byteSize(s)
            if (bytes + b > maxBytes) break
            parts.addFirst(s)
            bytes += b
            i -= Character.charCount(cp)
        }
        return parts.joinToString("")
    }
}
