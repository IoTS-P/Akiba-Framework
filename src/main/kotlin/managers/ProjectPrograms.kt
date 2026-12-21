package org.iotsplab.akiba.managers

import ghidra.base.project.GhidraProject
import ghidra.framework.model.DomainFile
import ghidra.framework.model.DomainFolder
import ghidra.util.task.TaskMonitor
import java.nio.file.Files
import java.nio.file.Path
import org.apache.logging.log4j.LogManager
import org.apache.logging.log4j.Logger

private val logger: Logger = LogManager.getLogger("ProjectPrograms")

/**
 * Read and edit the contents of a Ghidra project.
 *
 * Every call opens the project, does its work and closes it again: Ghidra
 * grants one process at a time, so a project held by an agent session answers
 * "busy" instead. The Projects browser therefore reads [ProjectIndex], and
 * this object refreshes that index whenever it had a project open anyway.
 */
/**
 * An import the loader refused.
 *
 * [reason] is Ghidra's own wording; [headerless] says whether nothing matched, which is
 * the one case where the file can still be read — as raw data, at a chosen address.
 */
class ImportFailedException(message: String, val reason: String) :
    IllegalArgumentException(message) {
    val headerless: Boolean = reason.contains("No load spec found", ignoreCase = true)
}

object ProjectPrograms {

    data class CopyOutcome(
        val source: String,
        val program: String,
        val target: String,
        val targetFile: String,
        /** New identity of the copy, and the binary it inherited from its source. */
        val programId: String? = null,
        val binaryId: Long? = null,
    )

    /** @property programId identity written into the program's metadata. */
    data class ImportOutcome(
        val program: String,
        val folder: String,
        val programId: String? = null,
        /** The same binary was already in that folder; nothing was written. */
        val alreadyPresent: Boolean = false,
        /**
         * What Ghidra decided while importing, which is the only authoritative
         * answer for a file whose headers do not name its toolchain: the language
         * id becomes `arch`, [executableFormat] becomes `format`, and [compilerSpec]
         * is the compiler spec the loader actually used.
         */
        val arch: String? = null,
        val executableFormat: String? = null,
        val compilerSpec: String? = null,
    )

    /**
     * Import a binary file into a folder of a project.
     *
     * Missing parent folders are created on the way. The program is saved
     * under [asName], or under the source file name when no name is given.
     *
     * @param source absolute path of the binary to import
     * @param folder `/`-separated target folder, relative to the project root
     * @throws ProjectBusyException when the project is open elsewhere
     * @throws IllegalArgumentException when the file is missing or the name is taken
     */
    /**
     * @param languageId how the binary should be read, from its `binaries` row; null
     *        lets Ghidra detect it, which is the only choice for a first import
     * @param compilerSpecId compiler spec for that language, or null for its default
     * @param format loader to use, or null for the one Ghidra picks
     */
    fun importProgram(
        projectName: String,
        projectDirectory: Path,
        source: Path,
        folder: String = "",
        asName: String? = null,
        binaryId: Long? = null,
        languageId: String? = null,
        compilerSpecId: String? = null,
        format: String? = null,
        /** Load address for a raw image, as the user would give it to Ghidra. */
        baseAddress: String? = null,
    ): ImportOutcome {
        require(Files.isRegularFile(source)) { "Binary file '${source.fileName}' is missing" }
        requireExists(projectDirectory, projectName)

        var project: GhidraProject? = null
        val outcome = try {
            project = open(projectName, projectDirectory)
            val target = ensureFolder(project.projectData.rootFolder, folder)
            val name = asName?.takeIf { it.isNotBlank() } ?: source.fileName.toString()
            if (target.getFile(name) != null) {
                // Importing the same binary twice is not a conflict: the folder already
                // holds what the caller wanted to put there. Only a different file taking
                // the name is worth refusing.
                val already = runCatching { project.openProgram(target.pathname, name, true) }.getOrNull()
                val sameBinary = already != null && binaryId != null &&
                    ProgramIdentity.readBinaryId(already) == binaryId
                runCatching { already?.let { project.close(it) } }
                if (sameBinary) {
                    return ImportOutcome(name, target.pathname, alreadyPresent = true)
                }
            }
            require(target.getFile(name) == null && target.getFolder(name) == null) {
                "'$name' already exists in ${target.pathname}"
            }
            importInto(
                project, projectName, target,
                PendingImport(source, name, binaryId, languageId, compilerSpecId, format, baseAddress),
            )
        } finally {
            release(project)
        }

        // The handle is released, so the index can reopen the project itself.
        ProjectIndex.refresh(projectName, projectDirectory)
        if (binaryId != null && binaryId > 0) {
            val path = "${outcome.folder.trim('/')}/${outcome.program}".trimStart('/')
            ProjectIndex.setBinaryId(projectName, projectDirectory, path, binaryId)
        }
        return outcome
    }

    /**
     * One binary waiting to become a program; the caller fills it from its own records.
     */
    data class PendingImport(
        val source: Path,
        val name: String,
        val binaryId: Long? = null,
        val languageId: String? = null,
        val compilerSpecId: String? = null,
        val format: String? = null,
        val baseAddress: String? = null,
    )

    /**
     * Imports many binaries with the project opened once.
     *
     * [importProgram] opens, imports, closes and rebuilds the index per file, which is right
     * for one file from a request and far too slow for a corpus: twenty thousand files meant
     * twenty thousand index rebuilds. Here the handle stays open for the batch and the index
     * is rebuilt once at the end. A file that cannot be read is reported through [onFailure]
     * and the batch continues — one unreadable dump must not lose the other nineteen thousand.
     *
     * @return how many programs are in the folder afterwards (imported now or already there)
     */
    fun importMany(
        projectName: String,
        projectDirectory: Path,
        folder: String,
        items: List<PendingImport>,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        onFailure: (PendingImport, String) -> Unit = { _, _ -> },
    ): Int {
        requireExists(projectDirectory, projectName)
        var project: GhidraProject? = null
        var present = 0
        val linked = mutableListOf<Pair<String, Long>>()
        try {
            project = open(projectName, projectDirectory)
            val target = ensureFolder(project.projectData.rootFolder, folder)
            val total = items.size
            items.forEachIndexed { index, item ->
                try {
                    val path = "${target.pathname.trimEnd('/')}/${item.name}".trimStart('/')
                    if (item.binaryId != null && target.getFile(item.name) != null) {
                        // Already imported by an earlier run; count it, do not rebuild it.
                        present++
                        linked += path to item.binaryId
                    } else {
                        require(target.getFile(item.name) == null && target.getFolder(item.name) == null) {
                            "'${item.name}' already exists in ${target.pathname}"
                        }
                        val outcome = try {
                            importInto(project, projectName, target, item)
                        } catch (e: Throwable) {
                            // Last resort for the corpus: a damaged ELF or a format Ghidra has
                            // no loader for is still bytes worth having. Read it as raw data.
                            if (item.format == RAW_FORMAT) throw e
                            logger.warn("Import of '{}' failed ({}); retrying as raw data",
                                item.source.fileName, e.message)
                            importInto(project, projectName, target, item.copy(
                                languageId = RAW_LANGUAGE, compilerSpecId = null, format = RAW_FORMAT))
                        }
                        present++
                        if (item.binaryId != null) linked += path to item.binaryId
                        if (outcome.arch == null) {
                            onFailure(item, "the loader produced no program")
                        }
                    }
                } catch (e: Throwable) {
                    onFailure(item, e.message ?: e.toString())
                }
                if ((index + 1) % 50 == 0 || index == total - 1) onProgress(index + 1, total)
            }
        } finally {
            release(project)
        }
        ProjectIndex.refresh(projectName, projectDirectory)
        if (linked.isNotEmpty()) ProjectIndex.setBinaryIds(projectName, projectDirectory, linked)
        return present
    }

    private const val RAW_FORMAT = "Raw Binary"
    private const val RAW_LANGUAGE = "DATA:LE:64:default"

    /** The body of one import; shared by [importProgram] and [importMany]. */
    private fun importInto(
        project: GhidraProject,
        projectName: String,
        target: DomainFolder,
        item: PendingImport,
    ): ImportOutcome {
        require(Files.isRegularFile(item.source)) { "Binary file '${item.source.fileName}' is missing" }
        val name = item.name
        // The binary's row is the record of how this file should be read, so it decides
        // here when it has an opinion. A stale or wrong setting must not make the file
        // unimportable, hence the fallback to detection just below.
        val loader = item.format?.let { ProgramManager.loaderFor(it) }
        val configured = !item.languageId.isNullOrBlank() || !item.compilerSpecId.isNullOrBlank() || loader != null
        var reason: String? = null
        var program = ProgramManager.loadProgram(
            item.source, project, languageId = item.languageId, compilerSpecId = item.compilerSpecId,
            loader = loader, baseAddress = item.baseAddress, onFailure = { reason = it },
        )
        if (program == null && configured) {
            logger.warn(
                "Import of '{}' as {}/{}/{} failed ({}); retrying with detection",
                item.source.fileName, item.languageId, item.compilerSpecId, item.format, reason,
            )
            program = ProgramManager.loadProgram(item.source, project, onFailure = { reason = it })
        }
        program ?: throw ImportFailedException(
            "Ghidra could not import '${item.source.fileName}': ${reason ?: "no loader matched"}" +
                if (configured) ". The recorded settings did not help, and detection did not either." else
                    ". Nothing in the file says what it is; it can still be read as raw data.",
            reason ?: "no loader matched",
        )
        var arch: String? = null
        var format: String? = null
        var compiler: String? = null
        val programId: String?
        try {
            // The loader leaves the program unsaved; naming it first keeps
            // the program and its domain file in step.
            val txId = program.startTransaction("import")
            try {
                program.name = name
                // Identity is issued once, at import, and then travels with
                // the artifact through every rename and move.
                programId = ProgramIdentity.ensure(program)
                // The binary this came from is inherited by copies: they are other
                // views of the same file, not different files.
                if (item.binaryId != null && item.binaryId > 0) ProgramIdentity.setBinaryId(program, item.binaryId)
                // Read back what the loader chose: a firmware image often carries no
                // toolchain string, and this is the only place the answer is known.
                arch = runCatching { program.languageID.toString() }.getOrNull()
                format = runCatching { program.executableFormat }.getOrNull()
                compiler = runCatching { program.compilerSpec.compilerSpecID.idAsString }.getOrNull()
            } finally {
                program.endTransaction(txId, true)
            }
            project.saveAs(program, target.pathname, name, false)
        } finally {
            runCatching { project.close(program) }
        }
        logger.info(
            "Imported binary '{}' into project '{}' as '{}'",
            item.source.fileName, projectName, name
        )
        return ImportOutcome(
            program = name,
            folder = target.pathname,
            programId = programId,
            arch = arch,
            executableFormat = format,
            compilerSpec = compiler,
        )
    }

    /** What a program says about itself: its identities and the language it is in. */
    data class ProgramDescription(
        val path: String,
        val programId: String?,
        val binaryId: Long?,
        /** Language the program is stored in, e.g. `ARM:LE:32:v8`. */
        val languageId: String?,
        /** Compiler spec the program is stored with, e.g. `gcc`. */
        val compilerSpecId: String?,
        val executableFormat: String?,
    )

    /**
     * Point a program at another `binaries` row.
     *
     * Used when the row it was imported from disappeared but the same file is still
     * recorded under a new id: the program is the same file, so the link is repairable.
     */
    fun reassignBinary(
        projectName: String,
        projectDirectory: Path,
        path: String,
        binaryId: Long,
    ) {
        requireExists(projectDirectory, projectName)
        var project: GhidraProject? = null
        try {
            project = open(projectName, projectDirectory)
            val (parent, name) = resolveParent(project.projectData.rootFolder, path)
            val program = project.openProgram(parent.pathname, name, true)
            try {
                val txId = program.startTransaction("relink binary")
                try {
                    ProgramIdentity.setBinaryId(program, binaryId)
                } finally {
                    program.endTransaction(txId, true)
                }
            } finally {
                runCatching { project.close(program) }
            }
            logger.info("Repointed '{}' in '{}' at binary #{}", path, projectName, binaryId)
        } finally {
            release(project)
        }
        ProjectIndex.setBinaryId(projectName, projectDirectory, path, binaryId)
    }

    /**
     * Whether this process currently holds [path] open.
     *
     * A program that is open cannot be deleted or rebuilt: Ghidra refuses to touch a
     * domain file another handle is using. The agent's worker holds the program it is
     * analysing, which is exactly the one a caller usually wants to rebuild.
     */
    fun isProgramOpen(projectName: String, projectDirectory: Path, path: String): Boolean {
        val handle = WorkspaceManager.attachedProject(projectName, projectDirectory) ?: return false
        return runCatching {
            val (parent, name) = resolveParent(handle.projectData.rootFolder, path)
            parent.getFile(name)?.isBusy == true
        }.getOrDefault(false)
    }

    /**
     * Read one program's identity and language without changing it.
     *
     * The Projects sidebar shows these so a re-import starts from what the program
     * actually is, not from what the binary's row happens to claim.
     */
    fun describeProgram(projectName: String, projectDirectory: Path, path: String): ProgramDescription {
        requireExists(projectDirectory, projectName)
        var project: GhidraProject? = null
        try {
            project = open(projectName, projectDirectory)
            val (parent, name) = resolveParent(project.projectData.rootFolder, path)
            parent.getFile(name) ?: throw IllegalArgumentException("'$path' is not a program in '$projectName'")
            val program = project.openProgram(parent.pathname, name, true)
            try {
                return ProgramDescription(
                    path = path,
                    programId = ProgramIdentity.read(program),
                    binaryId = ProgramIdentity.readBinaryId(program),
                    languageId = runCatching { program.languageID.idAsString }.getOrNull(),
                    compilerSpecId = runCatching { program.compilerSpec.compilerSpecID.idAsString }.getOrNull(),
                    executableFormat = runCatching { program.executableFormat }.getOrNull(),
                )
            } finally {
                runCatching { project.close(program) }
            }
        } finally {
            release(project)
        }
    }

    /**
     * Rebuild a program from its stored binary under a chosen language.
     *
     * The language of a program is fixed when its file is created, so changing it
     * is not an edit: the file is deleted and imported again from the bytes it came
     * from. Two things survive on purpose — the program id, which session bindings
     * and module results name, and the workspace, which holds the notes about it.
     *
     * @param source the stored binary, unchanged since the first import
     * @param languageId language to import as, or null to let Ghidra decide again
     * @param compilerSpecId compiler spec for that language, or null for its default
     * @param format loader to import with, e.g. `Raw Binary`; null lets Ghidra pick,
     *        which is right for well-formed files and wrong for damaged ones
     */
    fun reimportProgram(
        projectName: String,
        projectDirectory: Path,
        path: String,
        source: Path,
        languageId: String? = null,
        compilerSpecId: String? = null,
        format: String? = null,
        baseAddress: String? = null,
    ): ImportOutcome {
        require(Files.isRegularFile(source)) { "The stored binary for '$path' is missing" }
        val loader = format?.let {
            ProgramManager.loaderFor(it) ?: throw IllegalArgumentException("Unknown format '$it'")
        }
        requireExists(projectDirectory, projectName)

        var project: GhidraProject? = null
        var programId: String? = null
        var binaryId: Long? = null
        var folderPath = ""
        var name = ""
        val outcome = try {
            project = open(projectName, projectDirectory)
            val (parent, fileName) = resolveParent(project.projectData.rootFolder, path)
            val file = parent.getFile(fileName)
                ?: throw IllegalArgumentException("'$path' is not a program in '$projectName'")
            folderPath = parent.pathname
            name = fileName

            val existing = project.openProgram(folderPath, name, true)
            try {
                programId = ProgramIdentity.read(existing)
                binaryId = ProgramIdentity.readBinaryId(existing)
            } finally {
                runCatching { project.close(existing) }
            }

            // Load the replacement first, and only then remove what it replaces. A
            // language or format the loader cannot honour leaves the existing program
            // untouched instead of deleting it and failing to put anything back.
            var reason: String? = null
            val program = ProgramManager.loadProgram(
                source, project, languageId = languageId, compilerSpecId = compilerSpecId, loader = loader,
                baseAddress = baseAddress, onFailure = { reason = it },
            ) ?: throw ImportFailedException(
                "Ghidra could not import '${source.fileName}' as " +
                    "${languageId ?: "its own choice"}: ${reason ?: "no loader matched"}",
                reason ?: "no loader matched",
            )

            // Ghidra will not delete a file another handle still holds, so the read
            // above closed it before this point.
            file.delete()
            require(parent.getFile(fileName) == null) {
                "Ghidra could not delete '$path' before re-importing it"
            }
            var arch: String? = null
            var format: String? = null
            var compiler: String? = null
            try {
                // Same treatment as an import: identity first, then what the loader chose.
                val txId = program.startTransaction("reimport")
                try {
                    program.name = name
                    programId?.let { ProgramIdentity.restore(program, it) }
                    binaryId?.takeIf { it > 0 }?.let { ProgramIdentity.setBinaryId(program, it) }
                    arch = runCatching { program.languageID.toString() }.getOrNull()
                    format = runCatching { program.executableFormat }.getOrNull()
                    compiler = runCatching { program.compilerSpec.compilerSpecID.idAsString }.getOrNull()
                } finally {
                    program.endTransaction(txId, true)
                }
                project.saveAs(program, folderPath, name, false)
            } finally {
                runCatching { project.close(program) }
            }
            logger.info(
                "Re-imported '{}' in '{}' as {} ({})", path, projectName, arch, compiler
            )
            ImportOutcome(
                program = name,
                folder = folderPath,
                programId = programId,
                arch = arch,
                executableFormat = format,
                compilerSpec = compiler,
            )
        } finally {
            release(project)
        }

        ProjectIndex.refresh(projectName, projectDirectory)
        if (binaryId != null && binaryId!! > 0) {
            val programPath = "${outcome.folder.trim('/')}/${outcome.program}".trimStart('/')
            ProjectIndex.setBinaryId(projectName, projectDirectory, programPath, binaryId!!)
        }
        return outcome
    }

    /**
     * @param asName optional target name; Ghidra appends a suffix when the name is
     *        taken instead of overwriting, and the outcome reports what was written
     * @throws ProjectBusyException when either project is open elsewhere
     * @throws IllegalArgumentException when a project or program does not exist
     */
    fun copy(
        sourceProject: String,
        programName: String,
        targetProject: String,
        projectDirectory: Path,
        asName: String? = null,
    ): CopyOutcome {
        require(sourceProject != targetProject) {
            "Source and target project are the same ('$sourceProject')"
        }
        requireExists(projectDirectory, sourceProject)
        requireExists(projectDirectory, targetProject)

        var source: GhidraProject? = null
        var target: GhidraProject? = null
        val outcome = try {
            source = open(sourceProject, projectDirectory)
            target = open(targetProject, projectDirectory)

            val program = findFile(source.projectData.rootFolder, programName)
                ?: throw IllegalArgumentException(
                    "Program '$programName' is not in project '$sourceProject'"
                )
            val copied: DomainFile = program.copyTo(target.projectData.rootFolder, TaskMonitor.DUMMY)
            // Rename the copy, never the source: the source project belongs to
            // another conversation and must not change as a side effect.
            // `copied.name` keeps the old value after setName(), so the rest of this
            // function has to use the name the copy actually has.
            val finalName = if (asName != null && asName.isNotBlank() && asName != copied.name) {
                copied.setName(asName)
                asName
            } else copied.name
            val identity = reissueIdentity(target, target.projectData.rootFolder, finalName)
            logger.info(
                "Copied program '{}' from project '{}' to '{}' as '{}'",
                programName, sourceProject, targetProject, finalName
            )
            CopyOutcome(
                source = sourceProject,
                program = programName,
                target = targetProject,
                targetFile = finalName,
                programId = identity.programId,
                binaryId = identity.binaryId,
            )
        } finally {
            runCatching { target?.close() }
            runCatching { source?.close() }
        }
        // The copy may land in a project the index has never seen, so the row has to exist
        // before the ids can be stamped onto it.
        ProjectIndex.refresh(targetProject, projectDirectory, force = true)
        outcome.programId?.let {
            ProjectIndex.setProgramId(targetProject, projectDirectory, outcome.targetFile, it)
        }
        outcome.binaryId?.let {
            ProjectIndex.setBinaryId(targetProject, projectDirectory, outcome.targetFile, it)
        }

        // Both handles are released, so the index can reopen the target itself.
        ProjectIndex.refresh(targetProject, projectDirectory)
        return outcome
    }

    /** Programs of a project, for the UI to offer as copy sources. */
    fun programs(projectName: String, projectDirectory: Path): List<String> {
        requireExists(projectDirectory, projectName)
        var project: GhidraProject? = null
        return try {
            project = open(projectName, projectDirectory)
            collect(project.projectData.rootFolder, "").sorted()
        } finally {
            release(project)
        }
    }


    /** One entry of a project's tree. `path` is relative, `/`-separated. */
    data class Entry(
        val path: String,
        val name: String,
        val folder: Boolean,
        val size: Long,
        val modified: Long,
        /** Filled by the index, not by the walk: reading it needs the program open. */
        val programId: String? = null,
        /** Binary this program came from, when known. */
        val binaryId: Long? = null,
    )

    /** Full tree of a project, folders first at every level. */
    fun tree(projectName: String, projectDirectory: Path): List<Entry> {
        requireExists(projectDirectory, projectName)
        var project: GhidraProject? = null
        return try {
            project = open(projectName, projectDirectory)
            walk(project.projectData.rootFolder, "").sortedWith(
                compareBy({ !it.folder }, { it.path })
            )
        } finally {
            release(project)
        }
    }

    fun createFolder(projectName: String, projectDirectory: Path, parentPath: String, name: String) {
        require(name.isNotBlank()) { "Folder name is required" }
        mutate(projectName, projectDirectory) { root ->
            val parent = resolveFolder(root, parentPath)
            require(parent.getFolder(name) == null && parent.getFile(name) == null) {
                "'$name' already exists in ${parentPath.ifBlank { "/" }}"
            }
            parent.createFolder(name)
            null
        }
    }

    fun renameEntry(projectName: String, projectDirectory: Path, path: String, newName: String) {
        require(newName.isNotBlank()) { "New name is required" }
        mutate(projectName, projectDirectory) { root ->
            val (parent, name) = resolveParent(root, path)
            require(parent.getFolder(newName) == null && parent.getFile(newName) == null) {
                "'$newName' already exists in this folder"
            }
            val folder = parent.getFolder(name)
            if (folder != null) folder.setName(newName) else
                (parent.getFile(name) ?: throw IllegalArgumentException("'$path' does not exist"))
                    .setName(newName)
            // A rename that silently did not happen is worse than one that fails: later
            // lookups by the new name would find nothing and the caller would not know why.
            require(parent.getFolder(newName) != null || parent.getFile(newName) != null) {
                "Renaming '$path' to '$newName' did not take effect"
            }
            null
        }
    }

    /**
     * Move [path] into [targetFolderPath], keeping its name unless [newName] is
     * given. Returns the entry's new path.
     */
    fun moveEntry(
        projectName: String,
        projectDirectory: Path,
        path: String,
        targetFolderPath: String,
        newName: String? = null,
    ): String = mutate(projectName, projectDirectory) { root ->
        val (parent, name) = resolveParent(root, path)
        val target = resolveFolder(root, targetFolderPath)
        require(path != targetFolderPath) { "Cannot move '$path' into itself" }
        require(!targetFolderPath.startsWith("$path/")) { "Cannot move '$path' into its own subtree" }
        val finalName = newName?.takeIf { it.isNotBlank() } ?: name
        if (parent.pathname != target.pathname || finalName != name) {
            require(target.getFolder(finalName) == null && target.getFile(finalName) == null) {
                "'$finalName' already exists in ${targetFolderPath.ifBlank { "/" }}"
            }
        }
        val folder = parent.getFolder(name)
        if (folder != null) {
            folder.moveTo(target)
        } else {
            val file = parent.getFile(name) ?: throw IllegalArgumentException("'$path' does not exist")
            file.moveTo(target)
        }
        if (finalName != name) {
            val movedFolder = target.getFolder(name)
            if (movedFolder != null) {
                movedFolder.setName(finalName)
            } else {
                (target.getFile(name)
                    ?: throw IllegalArgumentException("'$path' vanished during the move"))
                    .setName(finalName)
            }
        }
        target.pathname.trimEnd('/') + "/" + finalName
    }

    /**
     * Copy [path] into [targetFolderPath]. A name already used there gets a
     * `_1`, `_2`, … suffix, the way a file manager would.
     */
    fun copyEntry(
        projectName: String,
        projectDirectory: Path,
        path: String,
        targetFolderPath: String,
    ): String = mutateProject(projectName, projectDirectory) { project, root ->
        val (parent, name) = resolveParent(root, path)
        val target = resolveFolder(root, targetFolderPath)
        require(!targetFolderPath.startsWith("$path/")) { "Cannot copy '$path' into its own subtree" }
        val folder = parent.getFolder(name)
        if (folder != null) {
            val copyName = uniqueName(target, name)
            val created = target.createFolder(copyName)
            copyFolderInto(folder, created, project, target)
            created.pathname
        } else {
            val file = parent.getFile(name) ?: throw IllegalArgumentException("'$path' does not exist")
            val copyName = uniqueName(target, name)
            val copy = file.copyTo(target, TaskMonitor.DUMMY)
            if (copy.name != copyName) copy.setName(copyName)
            val identity = reissueIdentity(project, target, copyName)
            val copyPath = "$targetFolderPath/$copyName".trimStart('/')
            identity.programId?.let {
                ProjectIndex.setProgramId(projectName, projectDirectory, copyPath, it)
            }
            identity.binaryId?.let {
                ProjectIndex.setBinaryId(projectName, projectDirectory, copyPath, it)
            }
            "$targetFolderPath/$copyName".trimStart('/')
        }
    }

    /**
     * Copy or move an entry between two projects.
     *
     * Ghidra can only move inside one project, so a cross-project move is a
     * copy followed by a delete in the source. A name already used in the
     * target gets the same `_1`, `_2` suffix a local copy would.
     *
     * @return the entry's path in the target project.
     */
    fun transferAcross(
        sourceProject: String,
        sourceDirectory: Path,
        path: String,
        targetProject: String,
        targetDirectory: Path,
        targetFolder: String,
        move: Boolean,
    ): String {
        require(sourceProject != targetProject) {
            "Source and target project are the same ('$sourceProject')"
        }
        requireExists(sourceDirectory, sourceProject)
        requireExists(targetDirectory, targetProject)

        var source: GhidraProject? = null
        var target: GhidraProject? = null
        try {
            source = open(sourceProject, sourceDirectory)
            target = open(targetProject, targetDirectory)
            val sourceRoot = source.projectData.rootFolder
            val targetRoot = target.projectData.rootFolder
            val (parent, name) = resolveParent(sourceRoot, path)
            val targetParent = resolveFolder(targetRoot, targetFolder)
            val wanted = uniqueName(targetParent, name)

            val folder = parent.getFolder(name)
            val resultingPath = if (folder != null) {
                val created = targetParent.createFolder(wanted)
                copyFolderInto(folder, created, target, targetParent)
                if (move) folder.delete()
                created.pathname
            } else {
                val file = parent.getFile(name)
                    ?: throw IllegalArgumentException("'$path' does not exist in '$sourceProject'")
                val copied = file.copyTo(targetParent, TaskMonitor.DUMMY)
                if (copied.name != wanted) copied.setName(wanted)
                val identity = reissueIdentity(target, targetParent, wanted)
                val copyPath = targetFolder.trimEnd('/') + "/" + wanted
                identity.programId?.let {
                    ProjectIndex.setProgramId(targetProject, targetDirectory, copyPath, it)
                }
                identity.binaryId?.let {
                    ProjectIndex.setBinaryId(targetProject, targetDirectory, copyPath, it)
                }
                if (move) file.delete()
                targetParent.pathname.trimEnd('/') + "/" + wanted
            }
            logger.info(
                "{} '{}' from '{}' to '{}' as '{}'",
                if (move) "Moved" else "Copied", path, sourceProject, targetProject, wanted
            )
            return resultingPath
        } finally {
            runCatching { source?.close() }
            runCatching { target?.close() }
            runCatching { ProjectIndex.refresh(targetProject, targetDirectory) }
            runCatching { ProjectIndex.refresh(sourceProject, sourceDirectory) }
        }
    }

    /**
     * Read the identity of [path], assigning one if the program predates the
     * scheme, and record it in the index.
     *
     * Called when a conversation is about to use a program: the project is
     * opened and closed again before the worker takes it, so identity always
     * exists by the time the UI can ask for it.
     *
     * @return the id, or null when the program could not be opened.
     */
    fun ensureProgramIdentity(
        projectName: String,
        projectDirectory: Path,
        path: String,
    ): String? {
        val id = runCatching {
            mutateProject(projectName, projectDirectory) { project, root ->
                val (parent, name) = resolveParent(root, path)
                val program = project.openProgram(parent.pathname, name, false)
                try {
                    val tx = program.startTransaction("program-identity")
                    try {
                        ProgramIdentity.ensure(program)
                    } finally {
                        program.endTransaction(tx, true)
                    }
                    project.save(program)
                    // A copy inherits the binary it came from, so the index learns it the
                    // first time anyone opens the copy.
                    val knownBinary = ProgramIdentity.readBinaryId(program)
                    if (knownBinary != null)
                        ProjectIndex.setBinaryId(projectName, projectDirectory, path, knownBinary)
                    ProgramIdentity.read(program)
                } finally {
                    runCatching { project.close(program) }
                }
            }
        }.onFailure {
            logger.warn("Could not ensure an identity for '{}': {}", path, it.message)
        }.getOrNull()
        if (id != null) ProjectIndex.setProgramId(projectName, projectDirectory, path, id)
        return id
    }

    /**
     * Give a freshly copied program its own identity.
     *
     * A copy is a new artifact: sharing the source id would make two programs
     * indistinguishable to anything that tracks work by program.
     */
    private data class CopyIdentity(val programId: String?, val binaryId: Long?)

    private fun reissueIdentity(project: GhidraProject, folder: DomainFolder, fileName: String): CopyIdentity {
        return runCatching {
            val program = project.openProgram(folder.pathname, fileName, false) ?: return@runCatching null
            try {
                val tx = program.startTransaction("copy-identity")
                try {
                    ProgramIdentity.reissue(program)
                } finally {
                    program.endTransaction(tx, true)
                }
                project.save(program)
                // The program id is new; the binary id came along with the copy, because a
                // copy is another view of the same file rather than a different file.
                CopyIdentity(ProgramIdentity.read(program), ProgramIdentity.readBinaryId(program))
            } finally {
                runCatching { project.close(program) }
            }
        }.onFailure {
            logger.warn("Could not reissue the identity of '{}': {}", fileName, it.message)
        }.getOrNull() ?: CopyIdentity(null, null)
    }

    /** First free name in [folder] derived from [name] by adding `_1`, `_2`, … */
    private fun uniqueName(folder: DomainFolder, name: String): String {
        fun taken(candidate: String) =
            folder.getFolder(candidate) != null || folder.getFile(candidate) != null
        if (!taken(name)) return name
        var i = 1
        while (taken("${name}_$i")) i++
        return "${name}_$i"
    }

    private fun copyFolderInto(
        source: DomainFolder,
        target: DomainFolder,
        project: GhidraProject,
        targetParent: DomainFolder = target,
    ) {
        source.folders.forEach { child ->
            copyFolderInto(child, target.createFolder(uniqueName(target, child.name)), project, targetParent)
        }
        source.files.forEach { file ->
            val wanted = uniqueName(target, file.name)
            val copy = file.copyTo(target, TaskMonitor.DUMMY)
            if (copy.name != wanted) copy.setName(wanted)
            reissueIdentity(project, target, wanted)
        }
    }

    /**
     * Delete [path] and its index row.
     *
     * @return false when nothing was there, which is not an error for a second click
     *         but is worth reporting to a caller that expects to have removed something
     */
    fun deleteEntry(projectName: String, projectDirectory: Path, path: String): Boolean {
        var existed = true
        try {
            mutate(projectName, projectDirectory) { root ->
                val (parent, name) = resolveParent(root, path)
                val folder = parent.getFolder(name)
                if (folder != null) folder.delete() else
                    (parent.getFile(name) ?: throw IllegalArgumentException("'$path' does not exist"))
                        .delete()
                null
            }
        } catch (e: IllegalArgumentException) {
            // Already gone: a second click, or a row left behind by an older build. The
            // caller wanted it gone and it is, so the remaining index row is all to fix.
            if (!(e.message ?: "").contains("does not exist")) throw e
            existed = false
            logger.info("'{}' is already gone from '{}'; clearing its index row", path, projectName)
        }
        // The browser reads the index, not the project. Dropping the row is what the user
        // sees disappear; the refresh afterwards only keeps the rest of the tree honest —
        // and it refuses to write an empty tree, so it cannot be the only step here.
        ProjectIndex.removeEntry(projectName, projectDirectory, path)
        ProjectIndex.refresh(projectName, projectDirectory, force = true)
        return existed
    }

    private fun <T> mutate(projectName: String, projectDirectory: Path, block: (DomainFolder) -> T): T =
        mutateProject(projectName, projectDirectory) { _, root -> block(root) }

    /** Like [mutate], but the caller also gets the project handle. */
    private fun <T> mutateProject(
        projectName: String,
        projectDirectory: Path,
        block: (GhidraProject, DomainFolder) -> T,
    ): T {
        requireExists(projectDirectory, projectName)
        var project: GhidraProject? = null
        val result = try {
            project = open(projectName, projectDirectory)
            block(project, project.projectData.rootFolder)
        } finally {
            release(project)
        }
        // The project is closed again, so `tree` can reopen it without hitting
        // this process's own channel lock.
        ProjectIndex.refresh(projectName, projectDirectory)
        return result
    }

    private fun resolveFolder(root: DomainFolder, path: String): DomainFolder {
        // "/" is how a person writes the project root; the root folder has no name, so the
        // empty path is the only spelling that reaches it. Both are accepted here.
        val segments = path.trim('/').split('/').filter { it.isNotBlank() }
        return segments.fold(root) { acc, segment ->
            acc.getFolder(segment) ?: throw IllegalArgumentException("Folder '$path' does not exist")
        }
    }

    /** Like [resolveFolder], but creates missing segments instead of failing. */
    private fun ensureFolder(root: DomainFolder, path: String): DomainFolder =
        path.trim('/').split('/').filter { it.isNotBlank() }.fold(root) { acc, segment ->
            acc.getFolder(segment) ?: run {
                require(acc.getFile(segment) == null) { "'$segment' is a program, not a folder" }
                acc.createFolder(segment)
            }
        }

    private fun resolveParent(root: DomainFolder, path: String): Pair<DomainFolder, String> {
        val segments = path.trim('/').split('/').filter { it.isNotBlank() }
        require(segments.isNotEmpty()) { "Path is required" }
        val parentPath = segments.dropLast(1).joinToString("/")
        return resolveFolder(root, parentPath) to segments.last()
    }

    private fun walk(folder: DomainFolder, prefix: String): List<Entry> {
        val entries = mutableListOf<Entry>()
        folder.folders.forEach { sub ->
            val path = prefix + sub.name
            entries += Entry(path, sub.name, true, 0, 0)
            entries += walk(sub, "$path/")
        }
        folder.files.forEach { file ->
            entries += Entry(prefix + file.name, file.name, false, file.length(), 0L)
        }
        return entries
    }

    /**
     * Handles lent by [WorkspaceManager], which must not be closed here.
     *
     * The agent's worker process holds its project open for the program it is analysing,
     * so anything else that wants the same project has to share that handle.
     */
    private val borrowed: MutableSet<GhidraProject> =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())

    private fun open(projectName: String, projectDirectory: Path): GhidraProject {
        // The first project access in a fresh JVM has to initialise Ghidra,
        // otherwise ToolUtils fails its static initialiser for the whole process.
        check(WorkspaceManager.initializeGhidra()) { "Ghidra application is not available" }
        WorkspaceManager.attachedProject(projectName, projectDirectory)?.let {
            borrowed.add(it)
            return it
        }
        return try {
            GhidraProject.openProject(projectDirectory.toAbsolutePath().toString(), projectName)
        } catch (e: Exception) {
            // LockException / FileInUseException both mean "somebody else has it".
            throw ProjectBusyException(projectName, ProjectLock.owner(projectDirectory, projectName), e)
        }
    }

    /** Close a project this object opened; a borrowed handle belongs to the caller. */
    private fun release(project: GhidraProject?) {
        if (project == null) return
        if (borrowed.remove(project)) return
        runCatching { project.close() }
    }

    private fun requireExists(projectDirectory: Path, projectName: String) {
        val grp = projectDirectory.resolve("$projectName.gpr")
        val rep = projectDirectory.resolve("$projectName.rep")
        require(Files.isRegularFile(grp) && Files.isDirectory(rep)) {
            "Ghidra project '$projectName' does not exist"
        }
    }

    private fun findFile(folder: DomainFolder, name: String): DomainFile? {
        folder.files.firstOrNull { it.name == name }?.let { return it }
        for (sub in folder.folders) {
            findFile(sub, name)?.let { return it }
        }
        return null
    }

    private fun collect(folder: DomainFolder, prefix: String): List<String> =
        folder.files.map { prefix + it.name } + folder.folders.flatMap { collect(it, prefix + it.name + "/") }
}
