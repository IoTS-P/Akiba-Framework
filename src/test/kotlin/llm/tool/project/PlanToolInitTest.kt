package org.iotsplab.akiba.llm.tool.project

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Loading the tool files runs the top-level regex initialisers; a malformed pattern there
 * throws ExceptionInInitializerError only when an agent first asks for tools — which is a
 * dead worker, not a test failure. This touches both classes so the suite catches it first.
 */
class PlanToolInitTest {

    @Test
    fun `the plan and background tool files initialise without throwing`() {
        Class.forName("org.iotsplab.akiba.llm.tool.project.RunPlanToolKt")
        Class.forName("org.iotsplab.akiba.llm.tool.project.BackgroundTasksToolKt")
        assertTrue(true)
    }
}
