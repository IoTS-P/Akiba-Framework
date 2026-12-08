package org.iotsplab.akiba.server.routes

import org.iotsplab.akiba.managers.ProjectIndex

/** A program a conversation has worked on, as the project index knows it today. */
internal data class ProgramRef(
    val id: String,
    val name: String?,
    val path: String?,
    /** False when the project no longer holds a program with this identity. */
    val exists: Boolean,
)

/**
 * Tells apart the three things a session's program can be: a file that is still there,
 * one that was renamed or moved (the identity survives, the path changes), and one that
 * was deleted. Only the index can tell the last two apart — the session stores an id and
 * a name, and a stale name looks exactly like a current one.
 *
 * @param entries the project's index entries, as walked from disk
 * @param programIds every identity this conversation has used, oldest first
 * @param boundId the identity the next turn would open
 * @param boundName the name stored on the session, used when the id resolves to nothing
 */
internal fun describePrograms(
    entries: List<ProjectIndex.Entry>,
    programIds: List<String>,
    boundId: String?,
    boundName: String?,
): Pair<ProgramRef?, List<ProgramRef>> {
    fun describe(id: String, nameForMissing: String?): ProgramRef {
        val entry = entries.firstOrNull { it.programId == id }
        return ProgramRef(
            id = id,
            name = entry?.name ?: nameForMissing,
            path = entry?.path,
            exists = entry != null,
        )
    }

    val bound = boundId?.let { describe(it, boundName) }
    val used = programIds.distinct().map { describe(it, null) }
    return bound to used
}
