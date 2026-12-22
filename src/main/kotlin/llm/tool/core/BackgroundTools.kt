package org.iotsplab.akiba.llm.tool.core

import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import org.apache.logging.log4j.LogManager
import org.iotsplab.akiba.llm.agent.stream.StreamingChunkPusher
import org.iotsplab.akiba.utils.AkibaJson
import org.iotsplab.akiba.utils.InternalToken

/**
 * One tool call that was started behind its turn.
 *
 * [status] is [RUNNING] until the call returns, then [DONE], [FAILED] or [CANCELLED]. The
 * result itself is not kept in full here: the UI only needs enough to say what happened, and
 * the full text goes to the agent's mailbox.
 */
data class BackgroundToolTask(
    val id: String,
    val sessionId: String,
    val toolName: String,
    val argsSummary: String,
    val startedAt: Long,
    val status: String = RUNNING,
    val finishedAt: Long? = null,
    val durationMs: Long? = null,
    val resultSummary: String? = null,
    val error: String? = null,
    /** Where the full output is saved (workspace-relative when inside the workspace). */
    val outputPath: String? = null,
) {
    companion object {
        const val RUNNING = "running"
        const val DONE = "done"
        const val FAILED = "failed"
        const val CANCELLED = "cancelled"
    }
}

/**
 * Registry and launcher for tool calls that run in the background.
 *
 * A background call is launched on [work], a scope of its own: the turn that started it can
 * finish (or be cancelled) without stopping it. When the call returns, [launch]'s callback
 * runs with the finished task and its full output — the agent strategy uses that to put the
 * result in the session's mailbox. The registry exists for the UI: each process keeps its own
 * and a worker forwards its updates to the server, whose copy the frontend polls.
 */
object BackgroundTools {

    private val logger = LogManager.getLogger(BackgroundTools::class.java)
    private val mapper = AkibaJson.mapper

    private val tasks = ConcurrentHashMap<String, BackgroundToolTask>()
    private val work = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Running jobs in this JVM, so a cancel request can interrupt the tool's thread. */
    private val jobs = ConcurrentHashMap<String, kotlinx.coroutines.Job>()

    /** Tasks a person asked to stop. On the server these are read by the worker that owns them. */
    private val cancelRequests = ConcurrentHashMap.newKeySet<String>()

    /** Live output streamed by the running tool via [appendOutput]. */
    private val streamed = ConcurrentHashMap<String, StringBuilder>()

    /** Final output of a finished task, capped at [MAX_OUTPUT_CHARS]. */
    private val finalOutputs = ConcurrentHashMap<String, String>()

    /** The task the current thread is running, so a tool can push output while it works. */
    private val currentTask = ThreadLocal<String?>()

    /** Where each running task's output goes, so streamed chunks reach the file live too. */
    private val targets = ConcurrentHashMap<String, ToolOutputFiles.Target>()

    /**
     * How long a finished task stays listed (and its output readable). A day keeps the
     * frontend's completed-tasks panel useful after the user comes back; the server's mirror
     * holds the same window so a page reload still sees the tasks.
     */
    private const val KEEP_FINISHED_MS = 24 * 60 * 60_000L

    /** Upper bound on finished tasks kept in memory, oldest dropped first. */
    private const val MAX_FINISHED_TASKS = 100

    /**
     * Output kept per task: 1 MiB. Enough to read a whole plan's console output, small enough
     * that a runaway printer cannot fill memory or disk — the rest is dropped, not rotated.
     */
    const val MAX_OUTPUT_CHARS = 1_048_576

    /** Output kept for the one-line panel summary (the mailbox gets the whole result). */
    private const val SUMMARY_CHARS = 300

    private val http: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(2))
        .build()

    /** Serial sender for worker → server updates; never blocks the calling thread. */
    private val pusher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "background-tool-push").apply { isDaemon = true }
    }

    /**
     * Starts [tool] with [args] in the background.
     *
     * @param sessionId the conversation that owns the call (blank when there is none: the task
     *                  still runs and is listed, but there is nobody to notify)
     * @param onFinish  called once with the finished task and its full output
     */
    fun launch(
        sessionId: String,
        tool: Tool,
        args: Map<String, Any?>,
        workspaceDir: Path? = null,
        onFinish: (BackgroundToolTask, String) -> Unit,
    ): BackgroundToolTask {
        // Resolve the output file before the run starts, so `background_tasks` can already
        // name it while the call is still working.
        val workspace = ToolOutputFiles.workspaceDirFor(sessionId.ifBlank { null }, workspaceDir)
        val target = if (tool.saveOutputFile) {
            ToolOutputFiles.targetFor(workspace, tool.name, args[OUTPUT_FILE_ARG] as? String)
        } else {
            null
        }
        val task = BackgroundToolTask(
            id = UUID.randomUUID().toString(),
            sessionId = sessionId,
            toolName = tool.name,
            argsSummary = summarizeArgs(args - BACKGROUND_ARG - OUTPUT_FILE_ARG),
            startedAt = System.currentTimeMillis(),
            outputPath = target?.display,
        )
        tasks[task.id] = task
        streamed[task.id] = StringBuilder()
        if (target != null) {
            targets[task.id] = target
            // The file exists from the start (empty), so a reader never gets "File not found"
            // mid-run; streamed chunks below fill it while the tool works.
            ToolOutputFiles.touch(target)
        }
        publish(task)

        val job = work.launch(start = CoroutineStart.LAZY) {
            currentTask.set(task.id)
            val started = System.currentTimeMillis()
            var output = ""
            var failed = false
            var cancelled = false
            try {
                output = runInterruptible { tool.safeExecute(args) }
                if (cancelRequests.contains(task.id)) cancelled = true
                if (!cancelled) failed = isErrorOutput(tool.name, output)
            } catch (_: CancellationException) {
                cancelled = true
                output = stoppedOutput(task.id)
            } catch (e: Throwable) {
                if (cancelRequests.contains(task.id)) {
                    cancelled = true
                    output = stoppedOutput(task.id)
                } else {
                    failed = true
                    output = "Tool '${tool.name}' execution error: ${e.message ?: e.javaClass.simpleName}"
                }
            } finally {
                currentTask.remove()
            }
            if (cancelled) {
                val text = output.trimEnd()
                output = when {
                    text.isBlank() -> stoppedOutput(task.id)
                    text.contains("stopped", ignoreCase = true) ||
                        text.contains("interrupted", ignoreCase = true) -> output
                    else -> "$text\n\nThe user stopped this background task."
                }
            }
            if (target != null) ToolOutputFiles.save(target, output, workspace)
            val finished = task.copy(
                status = when {
                    cancelled -> BackgroundToolTask.CANCELLED
                    failed -> BackgroundToolTask.FAILED
                    else -> BackgroundToolTask.DONE
                },
                finishedAt = System.currentTimeMillis(),
                durationMs = System.currentTimeMillis() - started,
                resultSummary = output.take(SUMMARY_CHARS),
                error = if (failed) output.take(SUMMARY_CHARS) else null,
            )
            tasks[finished.id] = finished
            finalOutputs[finished.id] = output.take(MAX_OUTPUT_CHARS)
            streamed.remove(finished.id)
            targets.remove(finished.id)
            jobs.remove(finished.id)
            cancelRequests.remove(finished.id)
            publish(finished)
            try {
                onFinish(finished, output)
            } catch (e: Exception) {
                logger.warn("background '{}' finished but its notification failed: {}", tool.name, e.message)
            }
            prune()
        }
        jobs[task.id] = job
        job.start()
        watchForCancel(task.id)
        return task
    }

    /**
     * Ask the task to stop. A local task's thread is interrupted (the same best-effort contract
     * as [ToolRunner.interrupt]); for a worker-owned task the server keeps the request and the
     * worker's watcher picks it up on its next poll.
     */
    fun requestCancel(taskId: String): Boolean {
        val task = findTask(null, taskId) ?: return false
        if (task.finishedAt != null) return false
        cancelRequests.add(task.id)
        jobs[task.id]?.cancel()
        return true
    }

    /** Keep what the tool already streamed when the person stops it, and say it was stopped. */
    private fun stoppedOutput(taskId: String): String {
        val note = "The user stopped this background task."
        val partial = streamed[taskId]?.let { buffer -> synchronized(buffer) { buffer.toString() } }
            .orEmpty().trimEnd()
        return when {
            partial.isBlank() -> note
            partial.contains(note) -> partial
            else -> "$partial\n\n$note"
        }
    }

    /** True once someone asked to stop [taskId]. */
    fun isCancelRequested(taskId: String): Boolean = cancelRequests.contains(taskId)

    /**
     * Server-side fallback for a stop request whose worker never answers (a worker that was
     * restarted or died leaves its mirrored task 'running' forever). The cancel request stays
     * in place so a worker that is merely slow can still pick it up if it comes back.
     */
    fun finishCancelledIfStillRunning(taskId: String): Boolean {
        val current = tasks[taskId] ?: return false
        if (current.finishedAt != null || current.status != BackgroundToolTask.RUNNING) return false
        val finished = current.copy(
            status = BackgroundToolTask.CANCELLED,
            finishedAt = System.currentTimeMillis(),
            durationMs = System.currentTimeMillis() - current.startedAt,
            resultSummary = "Stopped by user",
            error = null,
        )
        tasks[taskId] = finished
        streamed.remove(taskId)
        targets.remove(taskId)
        jobs.remove(taskId)
        return true
    }

    private fun findTask(sessionId: String?, taskId: String): BackgroundToolTask? =
        tasks[taskId]?.takeIf { sessionId == null || it.sessionId == sessionId }
            ?: tasks.values.firstOrNull {
                it.id.startsWith(taskId) && (sessionId == null || it.sessionId == sessionId)
            }

    /**
     * Worker-side watcher: the task lives in this JVM, but the Stop button talks to the server.
     * Ask the server periodically until it says this task was cancelled. The loop ends when
     * the task finishes or the request arrives; the extra HTTP call is only for background
     * tasks, not ordinary turns.
     */
    private fun watchForCancel(taskId: String) {
        val port = StreamingChunkPusher.pushPort() ?: return
        Thread({
            while (true) {
                val current = tasks[taskId] ?: return@Thread
                if (current.finishedAt != null) return@Thread
                if (serverCancelRequested(port, taskId)) {
                    requestCancel(taskId)
                    return@Thread
                }
                try {
                    Thread.sleep(700)
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
        }, "bg-cancel-watch-${taskId.take(8)}").apply { isDaemon = true; start() }
    }

    private fun serverCancelRequested(port: Int, taskId: String): Boolean = try {
        val instance = System.getenv("AKIBA_MANUAL_AGENT_INSTANCE")
            ?.takeIf { it.isNotBlank() } ?: "akiba-instance"
        val builder = HttpRequest.newBuilder()
            .uri(
                URI.create(
                    "http://127.0.0.1:$port/api/agent/internal/background-tools/cancel" +
                        "?taskId=${URLEncoder.encode(taskId, "UTF-8")}"
                )
            )
            .header("X-Akiba-Instance", instance)
            .timeout(Duration.ofSeconds(2))
        InternalToken.readOrNull()?.let { builder.header(InternalToken.HEADER, it) }
        val response = http.send(builder.GET().build(), HttpResponse.BodyHandlers.ofString())
        response.statusCode() == 200 && response.body().contains("\"cancel\":true")
    } catch (_: Exception) {
        false
    }

    /** Tasks known to this process, oldest first; all sessions when [sessionId] is null. */
    fun list(sessionId: String? = null): List<BackgroundToolTask> {
        prune()
        return tasks.values
            .filter { sessionId == null || it.sessionId == sessionId }
            .sortedBy { it.startedAt }
    }

    /** Records a task snapshot forwarded by a worker process. */
    fun upsert(task: BackgroundToolTask) {
        val previous = tasks[task.id]
        // A finished update must not be regressed by an older "running" one arriving late.
        if (previous != null && previous.finishedAt != null && task.finishedAt == null) return
        tasks[task.id] = task
        if (task.finishedAt != null) cancelRequests.remove(task.id)
    }

    private fun forget(taskId: String) {
        tasks.remove(taskId)
        finalOutputs.remove(taskId)
        streamed.remove(taskId)
        targets.remove(taskId)
        cancelRequests.remove(taskId)
    }

    /** Hide one finished task from the list (a running task cannot be dismissed). */
    fun removeFinished(sessionId: String?, taskId: String): Boolean {
        val task = findTask(sessionId, taskId) ?: return false
        if (task.finishedAt == null) return false
        forget(task.id)
        return true
    }

    /** Hide every finished task, optionally only those belonging to [sessionId]. */
    fun clearFinished(sessionId: String?): Int {
        val finished = tasks.values.filter {
            it.finishedAt != null && (sessionId == null || it.sessionId == sessionId)
        }
        finished.forEach { task -> forget(task.id) }
        return finished.size
    }

    private fun prune() {
        val cutoff = System.currentTimeMillis() - KEEP_FINISHED_MS
        val stale = tasks.values.filter { it.finishedAt != null && it.finishedAt < cutoff }
        stale.forEach { task -> forget(task.id) }
        val finished = tasks.values.filter { it.finishedAt != null }
            .sortedByDescending { it.finishedAt }
        if (finished.size > MAX_FINISHED_TASKS) {
            finished.drop(MAX_FINISHED_TASKS).forEach { task -> forget(task.id) }
        }
    }

    /** True while the calling thread is executing a tool that was started in the background. */
    fun isInBackgroundTask(): Boolean = currentTask.get() != null

    /** Id of the background task this thread is executing, or null on a normal tool thread. */
    fun currentTaskId(): String? = currentTask.get()

    /**
     * Appends [text] to the output of the task this thread is running.
     *
     * Tools that read from a long-running source (a child process, a loop over many files) call
     * this as data arrives, so `background_tasks` can show progress before the call returns.
     * Calls outside a background task, and anything past [MAX_OUTPUT_CHARS], are dropped.
     */
    fun appendOutput(text: String) {
        val id = currentTask.get() ?: return
        appendOutputFor(id, text)
    }

    /**
     * Appends [text] to the output of [taskId].
     *
     * Tools that read data on a helper thread (the plan runner's reader) cannot use the
     * thread-local [appendOutput]; they capture [currentTaskId] on the task thread and pass
     * it here, so streamed progress reaches the preview and the output file while running.
     */
    fun appendOutputFor(taskId: String, text: String) {
        if (text.isEmpty()) return
        val buffer = streamed[taskId] ?: return
        synchronized(buffer) {
            val room = MAX_OUTPUT_CHARS - buffer.length
            if (room > 0) {
                if (text.length <= room) buffer.append(text) else buffer.append(text, 0, room)
            }
        }
        // Also write the live text to the output file, so the file is readable while the
        // tool is still running (the completed run overwrites it with the final content).
        targets[taskId]?.let { target -> ToolOutputFiles.appendStreamed(target, text) }
    }

    /**
     * A task's output: the final result when it has finished, otherwise what it has streamed
     * so far. Empty when there is nothing yet (or the task is unknown/expired).
     */
    fun outputOf(taskId: String): String {
        finalOutputs[taskId]?.let { return it }
        val buffer = streamed[taskId] ?: return ""
        return synchronized(buffer) { buffer.toString() }
    }

    private fun isErrorOutput(toolName: String, output: String): Boolean =
        output.startsWith("Tool '$toolName' execution error") ||
            output.startsWith("Tool argument error for '$toolName'")

    private fun summarizeArgs(args: Map<String, Any?>): String {
        val direct = listOf("command", "cmd", "script", "scriptPath", "path")
            .firstNotNullOfOrNull { key -> args[key]?.toString()?.takeIf { it.isNotBlank() } }
        if (direct != null) return direct.take(120)
        val parts = args.entries
            .filter { it.value != null && it.value.toString().isNotBlank() }
            .take(2)
            .map { (key, value) -> "$key=${value.toString().take(60)}" }
        return parts.joinToString("  ")
    }

    // ---- worker → server mirror -------------------------------------------

    /**
     * Tells the frontend's process about this task.
     *
     * Inside the server JVM the registry is the one the route reads, so nothing travels. A
     * worker posts to `/api/agent/internal/background-tool` with the shared internal token,
     * the same way it pushes stream chunks.
     */
    private fun publish(task: BackgroundToolTask) {
        val port = StreamingChunkPusher.pushPort() ?: return
        val body = try {
            mapper.writeValueAsString(
                mapOf(
                    "id" to task.id,
                    "sessionId" to task.sessionId,
                    "toolName" to task.toolName,
                    "argsSummary" to task.argsSummary,
                    "startedAt" to task.startedAt,
                    "status" to task.status,
                    "finishedAt" to task.finishedAt,
                    "durationMs" to task.durationMs,
                    "resultSummary" to task.resultSummary,
                    "error" to task.error,
                    "outputPath" to task.outputPath,
                )
            )
        } catch (e: Exception) {
            logger.warn("background task could not be serialised: {}", e.message)
            return
        }
        pusher.execute {
            try {
                val instance = System.getenv("AKIBA_MANUAL_AGENT_INSTANCE")
                    ?.takeIf { it.isNotBlank() } ?: "akiba-instance"
                val builder = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:$port/api/agent/internal/background-tool"))
                    .header("Content-Type", "application/json")
                    .header("X-Akiba-Instance", instance)
                    .timeout(Duration.ofSeconds(3))
                InternalToken.readOrNull()?.let { builder.header(InternalToken.HEADER, it) }
                val response = http.send(
                    builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                    HttpResponse.BodyHandlers.discarding(),
                )
                if (response.statusCode() !in 200..299) {
                    logger.warn("background-tool update rejected: HTTP {}", response.statusCode())
                }
            } catch (e: Exception) {
                logger.warn("background-tool update failed: {}", e.message)
            }
        }
    }
}
