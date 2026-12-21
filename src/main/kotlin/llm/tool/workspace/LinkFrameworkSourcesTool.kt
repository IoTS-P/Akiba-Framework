package org.iotsplab.akiba.llm.tool.workspace

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import org.iotsplab.akiba.llm.tool.core.Tool
import org.iotsplab.akiba.managers.WorkspacePaths
import org.iotsplab.akiba.module.AkibaModule
import org.iotsplab.akiba.utils.AkibaJson

private val linkMapper = AkibaJson.mapper

private fun linkResult(
    success: Boolean,
    path: String,
    target: String,
    error: String? = null,
    note: String? = null,
): String = linkMapper.writeValueAsString(buildMap {
    put("success", success)
    put("path", path)
    put("target", target)
    put("readOnly", true)
    if (error != null) put("error", error)
    if (note != null) put("note", note)
})

/**
 * Expose the container's framework Kotlin sources to the agent through a read-only
 * workspace symlink. The sources stay where they are; only a link is created.
 */
fun LinkFrameworkSourcesTool(parent: AkibaModule): Tool = Tool(
    name = "link_framework_sources",
    description = "Create a read-only symlink `framework-src` in the workspace pointing at the " +
        "framework Kotlin sources installed in the container. Use it before inspecting framework " +
        "APIs (AkibaModule, AkibaScript, annotations, loaders); read the exposed files with " +
        "read_workspace_file, list_workspace_dir and grep_workspace. The target directory is " +
        "read-only: writes, moves and deletes through the link are rejected. Calling it again " +
        "when the link already exists is safe.",
    parameters = emptyList(),
    saveOutputFile = false,
) {
    val workspaceRoot = parent.workspaceDir.normalize()
    val link = workspaceRoot.resolve(WorkspacePaths.FRAMEWORK_SOURCES_LINK).normalize()
    val source = WorkspacePaths.frameworkSourcesDir()
    val sourceReal = runCatching { source.toRealPath() }.getOrNull()
    if (sourceReal == null || !Files.isDirectory(sourceReal)) {
        return@Tool linkResult(
            false,
            WorkspacePaths.FRAMEWORK_SOURCES_LINK,
            source.toString(),
            error = "Framework sources are not available at $source in this environment.",
        )
    }

    if (Files.isSymbolicLink(link)) {
        val linked = runCatching {
            val raw = Files.readSymbolicLink(link)
            val target = if (raw.isAbsolute) raw else link.parent.resolve(raw)
            target.toRealPath()
        }.getOrNull()
        return@Tool if (linked == sourceReal) {
            linkResult(
                true,
                WorkspacePaths.FRAMEWORK_SOURCES_LINK,
                source.toString(),
                note = "framework-src is already linked to the read-only framework sources.",
            )
        } else {
            linkResult(
                false,
                WorkspacePaths.FRAMEWORK_SOURCES_LINK,
                source.toString(),
                error = "framework-src already exists and points to a different location.",
            )
        }
    }
    if (Files.exists(link, LinkOption.NOFOLLOW_LINKS)) {
        return@Tool linkResult(
            false,
            WorkspacePaths.FRAMEWORK_SOURCES_LINK,
            source.toString(),
            error = "A file or directory named framework-src already exists in the workspace.",
        )
    }

    return@Tool try {
        Files.createSymbolicLink(link, sourceReal)
        linkResult(
            true,
            WorkspacePaths.FRAMEWORK_SOURCES_LINK,
            source.toString(),
            note = "Read framework sources with workspace tools under framework-src/ (read-only).",
        )
    } catch (e: Exception) {
        linkResult(
            false,
            WorkspacePaths.FRAMEWORK_SOURCES_LINK,
            source.toString(),
            error = "Could not create the framework-sources link: ${e.message ?: e.javaClass.simpleName}",
        )
    }
}
