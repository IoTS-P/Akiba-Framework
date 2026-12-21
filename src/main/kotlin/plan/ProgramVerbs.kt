package org.iotsplab.akiba.plan

/** Moving programs between projects and folders. */
interface ProgramVerbs {

    /** Copies every program in [programs] into [target]; the sources are untouched. */
    fun importAll(programs: List<ProgramHandle>, target: ImportTarget): Outcome<Int>

    /**
     * Creates programs in [target] from registered binaries, one program per binary.
     *
     * ```
     * val project = createProject("firmwares").expect()
     * createPrograms(binaries().expect(), project).expect()
     * ```
     */
    fun createPrograms(binaries: List<BinaryHandle>, target: ImportTarget): Outcome<Int>

    /** Same, into the project's root folder. */
    fun createPrograms(binaries: List<BinaryHandle>, target: ProjectRef): Outcome<Int> =
        createPrograms(binaries, ImportTarget(target, null))
}

internal class ProgramOps(
    private val runtime: PlanRuntime,
    private val support: ScopeSupport,
) : ProgramVerbs {

    override fun importAll(programs: List<ProgramHandle>, target: ImportTarget): Outcome<Int> =
        support.step(
            "importPrograms",
            mapOf(
                "project" to target.project.name,
                "folder" to (target.folder ?: ""),
                "count" to programs.size,
            ),
        ) {
            if (programs.isEmpty()) throw ProgramMissingException(
                "<none matched>",
                message = "importPrograms: no source programs matched; pass at least one program from programs(...)",
            )
            runtime.copyPrograms(programs, target)
        }

    override fun createPrograms(binaries: List<BinaryHandle>, target: ImportTarget): Outcome<Int> =
        support.step(
            "createPrograms",
            mapOf(
                "project" to target.project.name,
                "folder" to (target.folder ?: ""),
                "count" to binaries.size,
            ),
        ) {
            if (binaries.isEmpty()) throw ProgramMissingException(
                "<none matched>",
                message = "createPrograms: no binaries matched; pass at least one binary from binaries(...)",
            )
            runtime.createPrograms(binaries, target)
        }
}
