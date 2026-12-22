package org.iotsplab.akiba.managers

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * Where a program or a conversation keeps its files.
 *
 * ```
 * <workspaceRoot>/<project>/
 *   programs/<path inside Ghidra>/     one directory per program
 *   sessions/<sessionId>/              one directory per conversation
 * ```
 *
 * Programs and sessions sit side by side on purpose: a conversation can switch the program it
 * works on, and deleting a program must not take a conversation's files with it.
 *
 * Every segment is sanitised before it reaches the filesystem, because program names come from
 * Ghidra (spaces, colons, slashes) and session ids come from a URL.
 */
object WorkspacePaths {

    /** Workspace-root symlink created by `link_framework_sources`. */
    const val FRAMEWORK_SOURCES_LINK = "framework-src"

    /** Session-workspace link to the current program's shared workspace. */
    const val PROGRAM_WORKSPACE_LINK = "program-workspace"

    /**
     * Directory holding the framework Kotlin sources inside the runtime.
     *
     * The default is `sources/` under the framework home; tests and local runs can
     * point `AKIBA_FRAMEWORK_SOURCES_DIR` elsewhere.
     */
    fun frameworkSourcesDir(): Path {
        val override = System.getenv("AKIBA_FRAMEWORK_SOURCES_DIR")?.trim()?.takeIf { it.isNotEmpty() }
        return (override?.let { Path.of(it) } ?: Path.of("sources")).toAbsolutePath().normalize()
    }

    /**
     * True when [path] is the workspace's framework-sources link or a path below it
     * whose real target lives inside [frameworkSourcesDir].
     */
    fun isFrameworkSourcesPath(root: Path, path: Path): Boolean {
        val base = root.normalize()
        val link = base.resolve(FRAMEWORK_SOURCES_LINK).normalize()
        val candidate = path.normalize()
        if (!candidate.startsWith(link)) return false
        val sourceRoot = frameworkSourcesDir()
        val realSource = runCatching { sourceRoot.toRealPath() }.getOrNull() ?: return false
        var probe: Path? = candidate
        while (probe != null && !java.nio.file.Files.exists(probe)) probe = probe.parent
        val existing = probe ?: return false
        val real = runCatching { existing.toRealPath() }.getOrNull() ?: return false
        return real.startsWith(realSource)
    }

    /**
     * True when [path] is the session workspace's `program-workspace` link or a path
     * below it whose real target lives inside [programRoot].
     */
    fun isProgramWorkspacePath(root: Path, path: Path, programRoot: Path?): Boolean {
        if (programRoot == null) return false
        val base = root.normalize()
        val link = base.resolve(PROGRAM_WORKSPACE_LINK).normalize()
        val candidate = path.normalize()
        if (!candidate.startsWith(link)) return false
        val realProgram = runCatching { programRoot.toRealPath() }.getOrNull() ?: return false
        var probe: Path? = candidate
        while (probe != null && !Files.exists(probe)) probe = probe.parent
        val existing = probe ?: return false
        val real = runCatching { existing.toRealPath() }.getOrNull() ?: return false
        return real.startsWith(realProgram)
    }

    /**
     * Make sure the session workspace exposes the current program workspace as
     * `program-workspace`, retargeting it when the conversation switches programs.
     *
     * @return true when the link points at [programRoot]; false when a non-link entry
     *         has taken the reserved name or the filesystem refused symlinks.
     */
    fun ensureProgramWorkspaceLink(workspaceRoot: Path, programRoot: Path): Boolean {
        val scope = workspaceRoot.normalize()
        val target = programRoot.normalize()
        if (scope == target) return true
        val link = scope.resolve(PROGRAM_WORKSPACE_LINK).normalize()
        return try {
            Files.createDirectories(scope)
            Files.createDirectories(target)
            if (Files.isSymbolicLink(link)) {
                val raw = Files.readSymbolicLink(link)
                val current = (if (raw.isAbsolute) raw else link.parent.resolve(raw)).normalize()
                if (current == target) return true
                Files.deleteIfExists(link)
            } else if (Files.exists(link, LinkOption.NOFOLLOW_LINKS)) {
                return false
            }
            Files.createSymbolicLink(link, target)
            true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Names a workspace user may not create.
     *
     * `binary` and `program-workspace` are provisioned by Akiba at the root of a session
     * workspace. Letting someone replace them would hand the agent a different file or
     * directory than the program it is analysing.
     */
    private val RESERVED_ROOT_NAMES = setOf("binary", PROGRAM_WORKSPACE_LINK)

    /** True when [name] is reserved and must not appear in, or be created in, a workspace root. */
    fun isReservedName(name: String): Boolean = name.lowercase() in RESERVED_ROOT_NAMES


    /** Longest a single path segment may be on common filesystems. */
    private const val MAX_SEGMENT = 120

    private val ILLEGAL = Regex("""[\\/:*?"<>|\u0000-\u001F]""")

    /**
     * Make one directory name out of arbitrary text.
     *
     * `..` and `.` are not passed through: they mean something to the filesystem and nothing to
     * us, so they become literal names. Empty input becomes `_` rather than an empty segment.
     */
    fun sanitizeSegment(raw: String): String {
        val cleaned = ILLEGAL.replace(raw.trim(), "_")
            .replace(Regex("""\s+"""), "_")
            .trim('.', '_', ' ')
        if (cleaned.isEmpty()) return "_"
        if (cleaned == "." || cleaned == "..") return "_"
        return if (cleaned.length <= MAX_SEGMENT) cleaned else cleaned.take(MAX_SEGMENT)
    }

    /**
     * Split a Ghidra domain path into safe segments.
     *
     * Ghidra reports `/folder/prog.elf`; the leading slash is a project root, not a filesystem
     * root, so it is dropped. A program that lives in the project root still needs a directory of
     * its own, so an empty path becomes a single segment.
     */
    fun programSegments(programPath: String): List<String> {
        val parts = programPath.split('/', '\\')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map(::sanitizeSegment)
        return parts.ifEmpty { listOf("_") }
    }

    /** `<workspaceRoot>/<project>` */
    fun projectRoot(workspaceRoot: String, project: String): Path =
        Path.of(workspaceRoot).resolve(sanitizeSegment(project))

    /** `<workspaceRoot>/<project>/programs/<ghidra path>` */
    fun programRoot(workspaceRoot: String, project: String, programPath: String): Path {
        var dir = projectRoot(workspaceRoot, project).resolve("programs")
        for (segment in programSegments(programPath)) dir = dir.resolve(segment)
        return dir
    }

    /** `<workspaceRoot>/<project>/sessions/<sessionId>` */
    fun sessionRoot(workspaceRoot: String, project: String, sessionId: String): Path =
        projectRoot(workspaceRoot, project).resolve("sessions").resolve(sanitizeSegment(sessionId))

    /**
     * Where a module writes when nobody said otherwise.
     *
     * A module run from a script writes into one directory per module and is expected to be run
     * again over the same files; a module run for a conversation gets a timestamped directory so
     * two calls never overwrite each other's output.
     */
    fun moduleOutput(scopeRoot: Path, moduleClass: String, timestamped: Boolean, stamp: String): Path {
        val base = scopeRoot.resolve(sanitizeSegment(moduleClass))
        return if (timestamped) base.resolve(sanitizeSegment(stamp)) else base
    }

    /**
     * Turn a request path into a file inside [root], or null if it would leave.
     *
     * `..`, absolute paths and NUL bytes are refused before anything touches the disk. Existing
     * paths are re-checked after resolving symlinks, because a link inside the tree may point out
     * of it. The single allowed exception is a file named `binary`, which by design points at the
     * program's copy rather than the conversation's own files.
     */
    fun resolveInside(
        root: Path,
        requested: String,
        allowFrameworkSources: Boolean = false,
        programWorkspaceRoot: Path? = null,
    ): Path? {
        val clean = requested.trim().removePrefix("/")
        if (clean.contains('\u0000')) return null
        if (clean.split('/', '\\').any { it == ".." }) return null

        val base = root.normalize()
        val candidate = base.resolve(clean).normalize()
        if (!candidate.startsWith(base)) return null

        // A path that does not exist yet is judged by its nearest existing ancestor: a missing
        // file under `binary/` would otherwise be created on the far side of the link.
        var probe: Path? = candidate
        while (probe != null && !java.nio.file.Files.exists(probe)) probe = probe.parent
        val existing = probe ?: return null

        val real = runCatching { existing.toRealPath() }.getOrNull() ?: return null
        val realRoot = runCatching { base.toRealPath() }.getOrNull() ?: return null
        if (real.startsWith(realRoot)) return candidate

        // Read-only framework sources are exposed through a workspace symlink.
        if (allowFrameworkSources && isFrameworkSourcesPath(base, candidate)) return candidate

        // The current program's shared workspace is exposed through a managed link.
        if (isProgramWorkspacePath(base, candidate, programWorkspaceRoot)) return candidate

        // The one permitted exception: the link to the program's binary, asked for by name.
        val allowed = existing == candidate && candidate.fileName?.toString() == "binary"
        return if (allowed) candidate else null
    }
}
