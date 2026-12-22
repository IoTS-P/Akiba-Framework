package org.iotsplab.akiba.server.routes

import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.receiveMultipart
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondFile
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.utils.io.jvm.javaio.toInputStream
import org.iotsplab.akiba.data.database.AgentDatabaseClient
import org.iotsplab.akiba.managers.ConfigManager
import org.iotsplab.akiba.managers.WorkspacePaths
import org.iotsplab.akiba.module.ModuleJarManager
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Largest file the editor will open; beyond this it is shown as a head+tail preview. */
private const val MAX_EDIT_BYTES = 4L * 1024 * 1024

/** How much of a file too large to edit is shown from each end. */
private const val PREVIEW_SIDE_BYTES = 1024L * 1024

/** Read at most [length] bytes from [offset]; short reads happen when the file changes under us. */
private fun readSlice(target: Path, offset: Long, length: Int): ByteArray {
    if (length <= 0) return ByteArray(0)
    return java.io.RandomAccessFile(target.toFile(), "r").use { raf ->
        raf.seek(offset)
        val buffer = ByteArray(length)
        val read = raf.read(buffer)
        if (read <= 0) ByteArray(0) else buffer.copyOf(read)
    }
}

/**
 * Browsing and editing the two kinds of workspace Akiba keeps.
 *
 * A conversation owns `sessions/<id>/` and does not move when it switches programs; a program owns
 * `programs/<path>/` and keeps what was produced for it. The handlers are the same for both — only
 * the directory they are pointed at differs, so the scope is resolved once, up front.
 */
internal fun Route.workspaceRoutes(daemonHost: String, daemonPort: Int) {

    post("/agent/sessions/{id}/workspace/directory") { call.makeDirectory(daemonHost, daemonPort) }
    get("/agent/sessions/{id}/workspace/tree") { call.tree(daemonHost, daemonPort) }
    get("/agent/sessions/{id}/workspace/file") { call.readFile(daemonHost, daemonPort) }
    put("/agent/sessions/{id}/workspace/file") { call.writeFile(daemonHost, daemonPort) }
    post("/agent/sessions/{id}/workspace/upload") { call.upload(daemonHost, daemonPort) }
    post("/agent/sessions/{id}/workspace/load-module") { call.loadModule(daemonHost, daemonPort) }
    delete("/agent/sessions/{id}/workspace/entry") { call.deleteEntry(daemonHost, daemonPort) }
    get("/agent/sessions/{id}/workspace/download") { call.download(daemonHost, daemonPort) }

    post("/skills/{skillId}/workspace/directory") { call.makeDirectory(daemonHost, daemonPort) }
    get("/skills/{skillId}/workspace/tree") { call.tree(daemonHost, daemonPort) }
    get("/skills/{skillId}/workspace/file") { call.readFile(daemonHost, daemonPort) }
    put("/skills/{skillId}/workspace/file") { call.writeFile(daemonHost, daemonPort) }
    post("/skills/{skillId}/workspace/upload") { call.upload(daemonHost, daemonPort) }
    post("/skills/{skillId}/workspace/load-module") { call.loadModule(daemonHost, daemonPort) }
    delete("/skills/{skillId}/workspace/entry") { call.deleteEntry(daemonHost, daemonPort) }
    get("/skills/{skillId}/workspace/download") { call.download(daemonHost, daemonPort) }

    post("/projects/{name}/workspace/directory") { call.makeDirectory(daemonHost, daemonPort) }
    get("/projects/{name}/workspace/tree") { call.tree(daemonHost, daemonPort) }
    get("/projects/{name}/workspace/file") { call.readFile(daemonHost, daemonPort) }
    put("/projects/{name}/workspace/file") { call.writeFile(daemonHost, daemonPort) }
    post("/projects/{name}/workspace/upload") { call.upload(daemonHost, daemonPort) }
    post("/projects/{name}/workspace/load-module") { call.loadModule(daemonHost, daemonPort) }
    delete("/projects/{name}/workspace/entry") { call.deleteEntry(daemonHost, daemonPort) }
    get("/projects/{name}/workspace/download") { call.download(daemonHost, daemonPort) }
}

// ---------------------------------------------------------------- handlers

private suspend fun ApplicationCall.tree(daemonHost: String, daemonPort: Int) {
    val root = scopeRoot(daemonHost, daemonPort) ?: return
    val target = WorkspacePaths.resolveInside(
        root, request.queryParameters["path"].orEmpty(), allowFrameworkSources = true
    )
        ?: return respond(HttpStatusCode.BadRequest, mapOf("error" to "Path escapes the workspace"))
    if (!Files.exists(target)) return respond(HttpStatusCode.NotFound, mapOf("error" to "No such directory"))

    val entries = Files.list(target).use { it.toList() }
        // The binary is Akiba's, not the user's: it is not part of the file list.
        .filter { !WorkspacePaths.isReservedName(it.fileName.toString()) }
        .sortedBy { it.fileName.toString().lowercase() }
        .map { p ->
            mapOf<String, Any>(
                "name" to p.fileName.toString(),
                "path" to relative(root, p),
                "directory" to Files.isDirectory(p),
                "size" to if (Files.isDirectory(p)) 0L
                          else runCatching { Files.size(p) }.getOrDefault(0L),
                "modified" to runCatching { Files.getLastModifiedTime(p).toMillis() }.getOrDefault(0L),
            )
        }
    respond(mapOf("path" to relative(root, target), "entries" to entries))
}

private suspend fun ApplicationCall.makeDirectory(daemonHost: String, daemonPort: Int) {
    val root = scopeRoot(daemonHost, daemonPort) ?: return
    val target = WorkspacePaths.resolveInside(root, request.queryParameters["path"].orEmpty())
        ?: return respond(HttpStatusCode.BadRequest, mapOf("error" to "Path escapes the workspace"))
    if (isReservedRootTarget(root, target)) {
        return respond(HttpStatusCode.BadRequest, mapOf("error" to "That name is reserved by Akiba"))
    }
    val existed = Files.exists(target)
    Files.createDirectories(target)
    respond(mapOf("status" to "ok", "path" to relative(root, target), "created" to !existed))
}

private suspend fun ApplicationCall.readFile(daemonHost: String, daemonPort: Int) {
    val root = scopeRoot(daemonHost, daemonPort) ?: return
    val target = WorkspacePaths.resolveInside(
        root, request.queryParameters["path"].orEmpty(), allowFrameworkSources = true
    )
        ?: return respond(HttpStatusCode.BadRequest, mapOf("error" to "Path escapes the workspace"))
    if (!Files.isRegularFile(target)) return respond(HttpStatusCode.NotFound, mapOf("error" to "No such file"))

    val size = Files.size(target)
    if (size > MAX_EDIT_BYTES) {
        // A big file (a plan's run.jsonl, a dump) still has to be inspectable: show its first
        // and last megabyte, read-only, and let the tree download the whole thing.
        val head = readSlice(target, 0, minOf(PREVIEW_SIDE_BYTES, size).toInt())
        val tailStart = maxOf(0L, size - PREVIEW_SIDE_BYTES)
        val tail = readSlice(target, tailStart, (size - tailStart).toInt())
        val binary = head.any { it == 0.toByte() } || tail.any { it == 0.toByte() }
        val omitted = maxOf(0L, size - head.size - tail.size)
        val content = if (binary) "" else buildString {
            append(String(head, Charsets.UTF_8))
            append("\n… [").append(omitted).append(" bytes omitted — preview only; download the full file] …\n")
            append(String(tail, Charsets.UTF_8))
        }
        return respond(
            mapOf(
                "path" to relative(root, target),
                "size" to size,
                "binary" to binary,
                "content" to content,
                "truncated" to true,
                "modified" to runCatching { Files.getLastModifiedTime(target).toMillis() }.getOrDefault(0L),
            ),
        )
    }
    val bytes = Files.readAllBytes(target)
    val binary = bytes.any { it == 0.toByte() }
    respond(
        mapOf(
            "path" to relative(root, target),
            "size" to size,
            "binary" to binary,
            "content" to if (binary) "" else String(bytes, Charsets.UTF_8),
            "truncated" to false,
            "modified" to Files.getLastModifiedTime(target).toMillis(),
        ),
    )
}

private suspend fun ApplicationCall.writeFile(daemonHost: String, daemonPort: Int) {
    val root = scopeRoot(daemonHost, daemonPort) ?: return
    val target = WorkspacePaths.resolveInside(root, request.queryParameters["path"].orEmpty())
        ?: return respond(HttpStatusCode.BadRequest, mapOf("error" to "Path escapes the workspace"))
    if (isReservedRootTarget(root, target)) {
        return respond(HttpStatusCode.BadRequest, mapOf("error" to "That name is reserved by Akiba"))
    }
    val body = receiveText()
    Files.createDirectories(target.parent)
    Files.writeString(target, body)
    respond(mapOf("status" to "ok", "path" to relative(root, target), "size" to body.length))
}

private suspend fun ApplicationCall.upload(daemonHost: String, daemonPort: Int) {
    val root = scopeRoot(daemonHost, daemonPort) ?: return
    val dir = WorkspacePaths.resolveInside(root, request.queryParameters["path"].orEmpty())
        ?: return respond(HttpStatusCode.BadRequest, mapOf("error" to "Path escapes the workspace"))
    if (!Files.isDirectory(dir)) return respond(HttpStatusCode.BadRequest, mapOf("error" to "Not a directory"))

    val saved = mutableListOf<String>()
    receiveMultipart().forEachPart { part ->
        try {
            if (part is PartData.FileItem) {
                val name = part.originalFileName?.substringAfterLast('/')?.substringAfterLast('\\')
                val reserved = name != null && WorkspacePaths.isReservedName(name) &&
                    dir.normalize() == root.normalize()
                if (!name.isNullOrBlank() && !reserved) {
                    val dest = WorkspacePaths.resolveInside(root, relative(root, dir.resolve(name)))
                    if (dest != null) {
                        Files.createDirectories(dest.parent)
                        // Write beside the target and move only after the whole body arrived:
                        // a cancelled upload drops its temp file instead of leaving a truncated
                        // file under the requested name.
                        val temp = Files.createTempFile(dest.parent, ".akiba-upload-", ".tmp")
                        try {
                            Files.newOutputStream(temp).use { out ->
                                part.provider().toInputStream().copyTo(out)
                            }
                            try {
                                Files.move(
                                    temp, dest,
                                    StandardCopyOption.REPLACE_EXISTING,
                                    StandardCopyOption.ATOMIC_MOVE,
                                )
                            } catch (_: AtomicMoveNotSupportedException) {
                                Files.move(temp, dest, StandardCopyOption.REPLACE_EXISTING)
                            }
                            saved += relative(root, dest)
                        } catch (e: Throwable) {
                            runCatching { Files.deleteIfExists(temp) }
                            throw e
                        }
                    }
                }
            }
        } finally {
            part.dispose()
        }
    }
    respond(mapOf("status" to "ok", "files" to saved))
}

private suspend fun ApplicationCall.loadModule(daemonHost: String, daemonPort: Int) {
    val root = scopeRoot(daemonHost, daemonPort) ?: return
    val target = WorkspacePaths.resolveInside(root, request.queryParameters["path"].orEmpty())
        ?: return respond(HttpStatusCode.BadRequest, mapOf("error" to "Path escapes the workspace"))
    if (!Files.isRegularFile(target)) {
        return respond(HttpStatusCode.NotFound, mapOf("error" to "No such file"))
    }
    if (!target.fileName.toString().lowercase().endsWith(".jar")) {
        return respond(HttpStatusCode.BadRequest, mapOf("error" to "Only .jar files can be loaded into the module library"))
    }
    try {
        val entry = ModuleJarManager.installModuleJar(currentUsernameOrDefault(), target)
        respond(mapOf("message" to "Module loaded", "module" to entry))
    } catch (e: IllegalArgumentException) {
        respond(HttpStatusCode.BadRequest, mapOf("error" to (e.message ?: e.javaClass.simpleName)))
    } catch (e: Exception) {
        respond(HttpStatusCode.InternalServerError, mapOf("error" to (e.message ?: e.javaClass.simpleName)))
    }
}

private suspend fun ApplicationCall.deleteEntry(daemonHost: String, daemonPort: Int) {
    val root = scopeRoot(daemonHost, daemonPort) ?: return
    val target = WorkspacePaths.resolveInside(root, request.queryParameters["path"].orEmpty())
        ?: return respond(HttpStatusCode.BadRequest, mapOf("error" to "Path escapes the workspace"))
    if (isReservedRootTarget(root, target)) {
        return respond(HttpStatusCode.BadRequest, mapOf("error" to "That name is reserved by Akiba"))
    }
    if (target.normalize() == root.normalize()) {
        return respond(HttpStatusCode.BadRequest, mapOf("error" to "Refusing to delete the workspace root"))
    }
    if (!Files.exists(target)) return respond(HttpStatusCode.NotFound, mapOf("error" to "No such path"))

    Files.walk(target).use { stream ->
        stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
    }
    respond(mapOf("status" to "ok"))
}

private suspend fun ApplicationCall.download(daemonHost: String, daemonPort: Int) {
    val root = scopeRoot(daemonHost, daemonPort) ?: return
    val target = WorkspacePaths.resolveInside(
        root, request.queryParameters["path"].orEmpty(), allowFrameworkSources = true
    )
        ?: return respond(HttpStatusCode.BadRequest, mapOf("error" to "Path escapes the workspace"))
    if (!Files.exists(target)) return respond(HttpStatusCode.NotFound, mapOf("error" to "No such path"))

    if (Files.isRegularFile(target)) return respondFile(target.toFile())

    // A directory is handed over as one archive: one request, one file on the user's disk.
    val zip = Files.createTempFile("akiba-workspace-", ".zip")
    ZipOutputStream(Files.newOutputStream(zip)).use { out ->
        Files.walk(target).use { stream ->
            stream.filter { Files.isRegularFile(it) }.forEach { file ->
                out.putNextEntry(ZipEntry(target.relativize(file).toString()))
                Files.copy(file, out)
                out.closeEntry()
            }
        }
    }
    respondFile(zip.toFile())
}

// ---------------------------------------------------------------- scope

/**
 * The directory this request is about.
 *
 * `{id}` means a conversation: its own project decides where it lives, and nothing about the
 * program it is bound to does. `{name}` means a program: the client names it with `program=`.
 */
private suspend fun ApplicationCall.scopeRoot(daemonHost: String, daemonPort: Int): Path? {
    val skillId = parameters["skillId"]
    if (skillId != null) {
        // A skill is a directory of documents, so it borrows the same handlers a workspace uses.
        // The resolver knows that built-in skills live under the service user, which is why a
        // name-based guess showed an empty folder for an installed skill.
        val root = runCatching {
            org.iotsplab.akiba.llm.skill.SkillManager
                .resolveSkillDir(currentUsernameOrDefault(), skillId)
        }.getOrNull()
        if (root == null) {
            respond(HttpStatusCode.NotFound, mapOf("error" to "No such skill"))
            return null
        }
        return root
    }

    val sessionId = parameters["id"]
    if (sessionId != null) {
        val instance = requireInstanceHeader() ?: return null
        val session = runCatching {
            withDaemonSession(daemonHost, daemonPort, instance) { dbClient ->
                AgentDatabaseClient(dbClient).getSession(sessionId)
            }
        }.getOrNull()
        if (session == null) {
            respond(HttpStatusCode.NotFound, mapOf("error" to "No such session"))
            return null
        }
        val root = WorkspacePaths.sessionRoot(
            workspaceRootFor(instance).toString(), session.projectName ?: "default", sessionId,
        )
        Files.createDirectories(root)
        return root
    }

    val project = parameters["name"].orEmpty()
    val programPath = request.queryParameters["program"].orEmpty()
    if (project.isBlank() || programPath.isBlank()) {
        respond(HttpStatusCode.BadRequest, mapOf("error" to "Missing project or program"))
        return null
    }
    val instance = requireInstanceHeader() ?: return null
    val root = WorkspacePaths.programRoot(workspaceRootFor(instance).toString(), project, programPath)
    Files.createDirectories(root)
    return root
}

/** A direct child of the workspace root may not be called `binary`. */
private fun isReservedRootTarget(root: Path, target: Path): Boolean =
    target.parent?.normalize() == root.normalize() &&
        WorkspacePaths.isReservedName(target.fileName.toString())

private fun relative(root: Path, target: Path): String =
    runCatching { root.relativize(target).toString() }.getOrDefault("")
