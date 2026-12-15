package org.iotsplab.akiba.llm.tool.core

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ThreadLocalRandom
import org.apache.logging.log4j.LogManager
import org.iotsplab.akiba.managers.ConfigManager
import org.iotsplab.akiba.managers.WorkspaceManager
import org.iotsplab.akiba.managers.WorkspacePaths

/**
 * Where tool output lives.
 *
 * A tool call no longer writes its output into the database: the full text goes to a file in
 * the conversation's workspace and the database keeps only the path. That keeps the tables
 * small and makes cleanup a matter of deleting files.
 */
object ToolOutputFiles {

    private val logger = LogManager.getLogger(ToolOutputFiles::class.java)

    /** Directory under the workspace that holds the default output files. */
    const val OUTPUT_DIR = "tool-outputs"

    /** How many recent output files one agent keeps in [OUTPUT_DIR]; older ones are deleted. */
    const val MAX_FILES = 50

    /** Bytes of the head of a too-long output that the file keeps. */
    const val FILE_HEAD_BYTES = 300 * 1024

    /** Bytes of the tail of a too-long output that the file keeps. */
    const val FILE_TAIL_BYTES = 700 * 1024

    /** Outputs up to this size are written whole; larger ones keep [FILE_HEAD_BYTES] + [FILE_TAIL_BYTES]. */
    const val FILE_MAX_BYTES = FILE_HEAD_BYTES + FILE_TAIL_BYTES

    /** What writing a tool output left on disk. */
    data class Saved(val writtenBytes: Int, val truncated: Boolean)

    /** Line a tool observation carries so the path survives into history and the database. */
    const val OUTPUT_FILE_LINE = "output_file: "

    private val NAME_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

    private val OUTPUT_FILE_PATTERN = Regex("(?m)^output_file: (.+)$")

    /** A resolved output destination: the file to write and the short path shown to the agent. */
    data class Target(val file: Path, val display: String) {
        /** True when the file sits in the managed default directory, so it counts toward the cap. */
        val managed: Boolean get() = file.parent?.fileName?.toString() == OUTPUT_DIR
    }

    /**
     * The workspace of the conversation with [sessionId].
     *
     * Same formula the agent module uses for its own `workspaceDir`, computed here because
     * tool execution only carries the session id.
     */
    fun workspaceDirFor(sessionId: String?, workspaceDir: Path? = null): Path {
        if (workspaceDir != null) return workspaceDir
        val root = runCatching { ConfigManager.mainConf.workspaceRoot }
            .getOrNull()?.takeIf { it.isNotBlank() }
        val project = runCatching { WorkspaceManager.projectName }.getOrNull() ?: "default"
        // Without a configured workspace (unit tests, a bare JVM) stay out of the user's home.
        if (root == null) {
            return Path.of(System.getProperty("java.io.tmpdir"), "akiba-tool-outputs")
                .resolve(project).resolve("sessions").resolve(sessionId ?: "default")
        }
        return WorkspacePaths.sessionRoot(root, project, sessionId ?: "default")
    }

    /**
     * Resolves where a call's output goes: the agent's `outputFile` argument when it gave one,
     * otherwise [defaultFile] under the workspace.
     */
    fun targetFor(workspace: Path, toolName: String, requested: String?): Target {
        val asked = requested?.trim()?.takeIf { it.isNotEmpty() }
        if (asked != null) {
            val path = runCatching {
                val raw = Path.of(asked)
                if (raw.isAbsolute) raw.normalize() else workspace.resolve(raw).normalize()
            }.getOrNull()
            if (path != null) return Target(path, displayOf(workspace, path))
        }
        val file = workspace.resolve(OUTPUT_DIR).resolve(defaultFileName(toolName))
        return Target(file, "$OUTPUT_DIR/${file.fileName}")
    }

    /**
     * Default file name: tool name, timestamp and four random hex digits.
     *
     * Short enough to read in a log line, specific enough that two calls in the same second
     * (a parallel batch) never land on the same file.
     */
    fun defaultFileName(toolName: String, now: Instant = Instant.now()): String {
        val safeTool = toolName.replace(Regex("[^A-Za-z0-9_-]"), "_").take(32).ifEmpty { "tool" }
        val stamp = LocalDateTime.ofInstant(now, java.time.ZoneId.systemDefault()).format(NAME_STAMP)
        val suffix = "%04x".format(ThreadLocalRandom.current().nextInt(0x10000))
        return "$safeTool-$stamp-$suffix.log"
    }

    /**
     * Writes [content] to [target] and prunes the managed directory afterwards.
     *
     * An output larger than [FILE_MAX_BYTES] is not downloaded whole: the file keeps the first
     * [FILE_HEAD_BYTES] and the last [FILE_TAIL_BYTES] with a marker between them, so a runaway
     * printer cannot fill the disk. The returned [Saved] says how much was written and whether
     * the middle was dropped.
     */
    fun save(target: Target, content: String, workspace: Path): Saved {
        val saved = try {
            target.file.parent?.let { Files.createDirectories(it) }
            val bytes = content.toByteArray(StandardCharsets.UTF_8)
            if (bytes.size <= FILE_MAX_BYTES) {
                Files.write(target.file, bytes)
                Saved(bytes.size, truncated = false)
            } else {
                val marker = "\n... [output truncated for file: original_bytes=${bytes.size}; " +
                    "kept first ${FILE_HEAD_BYTES / 1024} KiB and last ${FILE_TAIL_BYTES / 1024} KiB] ...\n"
                val head = takeUtf8Prefix(content, FILE_HEAD_BYTES)
                val tail = takeUtf8Suffix(content, FILE_TAIL_BYTES)
                val text = head + marker + tail
                Files.writeString(target.file, text, StandardCharsets.UTF_8)
                Saved(text.toByteArray(StandardCharsets.UTF_8).size, truncated = true)
            }
        } catch (e: Exception) {
            logger.warn("could not write tool output to {}: {}", target.file, e.message)
            Saved(content.toByteArray(StandardCharsets.UTF_8).size, truncated = false)
        }
        prune(workspace)
        return saved
    }

    private fun takeUtf8Prefix(text: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        val out = StringBuilder()
        var used = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val piece = String(Character.toChars(cp))
            val size = piece.toByteArray(StandardCharsets.UTF_8).size
            if (used + size > maxBytes) break
            out.append(piece)
            used += size
            i += Character.charCount(cp)
        }
        return out.toString()
    }

    private fun takeUtf8Suffix(text: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        val parts = ArrayDeque<String>()
        var used = 0
        var i = text.length
        while (i > 0) {
            val cp = text.codePointBefore(i)
            val piece = String(Character.toChars(cp))
            val size = piece.toByteArray(StandardCharsets.UTF_8).size
            if (used + size > maxBytes) break
            parts.addFirst(piece)
            used += size
            i -= Character.charCount(cp)
        }
        return parts.joinToString("")
    }

    /** Creates [target] as an empty file so a background task's file exists while it runs. */
    fun touch(target: Target) {
        try {
            target.file.parent?.let { Files.createDirectories(it) }
            Files.write(target.file, ByteArray(0))
        } catch (e: Exception) {
            logger.warn("could not create tool output file {}: {}", target.file, e.message)
        }
    }

    /**
     * Appends text streamed by a running tool, up to [FILE_MAX_BYTES]. The final [save]
     * replaces the file with the complete (head/tail) content, so this is only the live view.
     */
    fun appendStreamed(target: Target, text: String) {
        try {
            if (!Files.exists(target.file)) touch(target)
            val current = Files.size(target.file)
            if (current >= FILE_MAX_BYTES) return
            val bytes = text.toByteArray(StandardCharsets.UTF_8)
            if (current + bytes.size > FILE_MAX_BYTES) return
            Files.write(target.file, bytes, StandardOpenOption.APPEND)
        } catch (e: Exception) {
            logger.warn("could not append tool output to {}: {}", target.file, e.message)
        }
    }

    /** Deletes all but the [MAX_FILES] newest files in `<workspace>/tool-outputs`. */
    fun prune(workspace: Path) {
        val dir = workspace.resolve(OUTPUT_DIR)
        if (!Files.isDirectory(dir)) return
        try {
            val files = Files.list(dir).use { stream ->
                stream.filter { Files.isRegularFile(it) }.toList()
            }
            if (files.size <= MAX_FILES) return
            val ordered = files.sortedWith(
                compareByDescending<Path> { lastModified(it) }.thenByDescending { it.fileName.toString() }
            )
            ordered.drop(MAX_FILES).forEach { old ->
                runCatching { Files.deleteIfExists(old) }
            }
        } catch (e: Exception) {
            logger.warn("could not prune tool outputs in {}: {}", dir, e.message)
        }
    }

    private fun lastModified(path: Path): FileTime =
        runCatching { Files.getLastModifiedTime(path) }.getOrDefault(FileTime.fromMillis(0))

    /** Path as the agent sees it: relative to the workspace when it lives inside it. */
    fun displayOf(workspace: Path, file: Path): String = try {
        val ws = workspace.toAbsolutePath().normalize()
        val abs = file.toAbsolutePath().normalize()
        if (abs.startsWith(ws)) ws.relativize(abs).toString().replace('\\', '/') else abs.toString()
    } catch (_: Exception) {
        file.toString()
    }

    /** The text the database keeps instead of the output itself: just where it was saved. */
    fun referenceFor(display: String): String = "[tool output saved to $display]"

    /**
     * Pulls the saved-output path out of an observation, or null when the text did not come
     * from a redirected call (synthetic observations, old history).
     */
    fun referenceFromObservation(observation: String): String? {
        val match = OUTPUT_FILE_PATTERN.find(observation) ?: return null
        val path = match.groupValues[1].trim()
        if (path.isEmpty()) return null
        return referenceFor(path)
    }
}
