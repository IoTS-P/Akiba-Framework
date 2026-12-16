package org.iotsplab.akiba.plan

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * Append-only record of what a plan actually did.
 *
 * The old preview tried to predict a run before it happened; a script that branches on
 * query results makes that guess worthless. This log is written as the run unfolds, so
 * it always matches reality and still answers "what did this batch do".
 */
class PlanJournal(private val file: File?) {

    private val json = Json { encodeDefaults = false }

    /**
     * A step that returns a long list (every program in a project) would otherwise write
     * megabytes of `toString()` into one journal line and bury the rest of the run.
     */
    private fun clip(text: String, limit: Int): String =
        if (text.length <= limit) text else text.take(limit) + "…[truncated, ${text.length} chars total]"

    @Synchronized
    fun record(kind: String, args: Map<String, Any?>, result: Outcome<*>, elapsedMs: Long) {
        val target = file ?: return
        val line = buildJsonObject {
            put("kind", kind)
            put("ms", elapsedMs)
            when (result) {
                is Outcome.Ok -> {
                    put("status", "ok")
                    put("value", clip(result.value?.toString() ?: "", MAX_VALUE_CHARS))
                }
                is Outcome.Failed -> {
                    put("status", "failed")
                    put("error", clip(result.error.message ?: "", MAX_VALUE_CHARS))
                }
            }
            put("args", buildJsonObject { args.forEach { (k, v) -> put(k, clip(v?.toString() ?: "", MAX_ARG_CHARS)) } })
        }
        target.parentFile?.mkdirs()
        target.appendText(json.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), line) + "\n")
    }

    companion object {
        private const val MAX_VALUE_CHARS = 4_000
        private const val MAX_ARG_CHARS = 1_000
        fun disabled() = PlanJournal(null)
        fun at(file: File) = PlanJournal(file)
    }
}
