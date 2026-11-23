package io.kartographer.daemon.run

import io.kartographer.core.model.ProgressStateSnapshot
import io.kartographer.core.model.ProgressStatus
import io.kartographer.daemon.proto.ProgressStatusProto
import io.kartographer.daemon.proto.TaskExecutionState
import io.kartographer.daemon.proto.queryRunsRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RunTrackerEdgeCasesTest {

    @Test
    fun `every progress status and optional snapshot field maps to the wire form`() {
        assertEquals(ProgressStatusProto.PROGRESS_RUNNING, ProgressStatus.RUNNING.toProto())
        assertEquals(ProgressStatusProto.PROGRESS_DONE, ProgressStatus.DONE.toProto())
        assertEquals(ProgressStatusProto.PROGRESS_FAILED, ProgressStatus.FAILED.toProto())
        assertEquals(ProgressStatusProto.PROGRESS_CANCELLED, ProgressStatus.CANCELLED.toProto())

        val tracker = RunTracker()
        tracker.onRunStarted("run", "/p", "t")
        tracker.onTaskStarted("run", "inv", "t")
        tracker.onTaskProgress(
            "run", "inv", "t",
            ProgressStateSnapshot(
                id = "s",
                label = "State",
                parentId = "parent",
                expected = 10,
                total = 20,
                current = 5,
                unit = "u",
                phase = "phase",
                status = ProgressStatus.FAILED,
                sequence = 7,
                startedAtMillis = 11,
                updatedAtMillis = 12,
                recentRatePerSecond = 1.5
            )
        )

        val state = tracker.queryRuns(queryRunsRequest { projectDir = "/p" }).getRuns(0).getTasks(0).getProgressStates(0)
        assertEquals("parent", state.parentId)
        assertEquals(10, state.expected)
        assertEquals(20, state.total)
        assertEquals(5, state.current)
        assertEquals("u", state.unit)
        assertEquals("phase", state.phase)
        assertEquals(ProgressStatusProto.PROGRESS_FAILED, state.status)
        assertEquals(7, state.sequence)
        assertEquals(11, state.startedAtMillis)
        assertEquals(12, state.updatedAtMillis)
        assertEquals(1.5, state.recentRatePerSecond, 0.0)
    }

    @Test
    fun `ready and stopped tasks keep their outputs, timestamps and lifecycle state`() {
        val tracker = RunTracker()
        tracker.onRunStarted("run", "/p", "t")
        tracker.onTaskReady("run", "inv", "t", mapOf("a" to "1"))
        var task = tracker.queryRuns(queryRunsRequest { }).getRuns(0).getTasks(0)
        assertEquals(TaskExecutionState.TASK_READY, task.state)
        assertEquals("1", task.outputsMap["a"])

        tracker.onTaskStopped("run", "inv", "t", mapOf("b" to "2"))
        task = tracker.queryRuns(queryRunsRequest { }).getRuns(0).getTasks(0)
        assertEquals(TaskExecutionState.TASK_STOPPED, task.state)
        assertEquals("1", task.outputsMap["a"])
        assertEquals("2", task.outputsMap["b"])
        assertTrue(task.completedAtMillis > 0)
        // Blank errors are omitted from the proto rather than sent as an empty field.
        assertEquals("", task.errorMessage)
    }

    @Test
    fun `non-blank error and completed-at values survive proto conversion`() {
        val tracker = RunTracker()
        val run = tracker.onRunStarted("run", "/p", "t")
        tracker.onTaskCompleted(
            "run", "inv", "t", TaskExecutionState.TASK_FAILED,
            mapOf("out" to "v"), "it broke"
        )
        tracker.onRunCompleted("run", "FAILED")

        val completed = tracker.queryRuns(queryRunsRequest { activeOnly = false }).getRuns(0)
        assertEquals("FAILED", completed.state)
        assertTrue(completed.completedAtMillis >= run.startedAtMillis)
        val task = completed.getTasks(0)
        assertEquals(TaskExecutionState.TASK_FAILED, task.state)
        assertEquals("it broke", task.errorMessage)
        assertEquals("v", task.outputsMap["out"])
    }

    @Test
    fun `events for unknown runs are ignored instead of creating phantom state`() {
        val tracker = RunTracker()
        tracker.onTaskQueued("missing", "inv", "t")
        tracker.onTaskStarted("missing", "inv", "t")
        tracker.onTaskOutputProduced("missing", "inv", "t", "name", "value", false)
        tracker.onTaskReady("missing", "inv", "t", emptyMap())
        tracker.onTaskStopped("missing", "inv", "t", emptyMap())
        tracker.onTaskCompleted("missing", "inv", "t", TaskExecutionState.TASK_COMPLETED, emptyMap())
        tracker.onTaskProgress(
            "missing", "inv", "t",
            ProgressStateSnapshot(id = "s", label = "S")
        )
        tracker.onRunCompleted("missing", "COMPLETED")

        assertEquals(0, tracker.queryRuns(queryRunsRequest { activeOnly = false }).runsCount)
    }

    @Test
    fun `completed runs are evicted oldest first beyond the configured limit`() {
        val tracker = RunTracker(maxRecentRuns = 2)
        tracker.onRunStarted("run-1", "/p", "t")
        tracker.onRunCompleted("run-1", "COMPLETED")
        tracker.onRunStarted("run-2", "/p", "t")
        tracker.onRunCompleted("run-2", "COMPLETED")
        tracker.onRunStarted("run-3", "/p", "t")
        tracker.onRunCompleted("run-3", "COMPLETED")

        val runs = tracker.queryRuns(queryRunsRequest { activeOnly = false })
        assertEquals(2, runs.runsCount)
        assertEquals(setOf("run-2", "run-3"), runs.runsList.map { it.runId }.toSet())
    }

    @Test
    fun `progress state count is capped per task`() {
        val tracker = RunTracker()
        tracker.onRunStarted("run", "/p", "t")
        tracker.onTaskStarted("run", "inv", "t")
        repeat(510) { i ->
            tracker.onTaskProgress(
                "run", "inv", "t",
                ProgressStateSnapshot(id = "s$i", label = "S$i", sequence = 1)
            )
        }

        val task = tracker.queryRuns(queryRunsRequest { }).getRuns(0).getTasks(0)
        assertEquals(500, task.progressStatesCount)
    }

    @Test
    fun `progress merge keeps the newer sequence and never regresses a terminal state`() {
        val tracker = RunTracker()
        tracker.onRunStarted("run", "/p", "t")
        tracker.onTaskStarted("run", "inv", "t")

        fun snapshot(seq: Long, status: ProgressStatus, current: Long) =
            ProgressStateSnapshot(id = "s", label = "S", status = status, sequence = seq, current = current)

        // A lower sequence arriving later must not overwrite the newer snapshot.
        tracker.onTaskProgress("run", "inv", "t", snapshot(5, ProgressStatus.RUNNING, 50))
        tracker.onTaskProgress("run", "inv", "t", snapshot(3, ProgressStatus.RUNNING, 30))
        assertEquals(50, currentOf(tracker))

        // A non-terminal update after a terminal one must not reopen the state.
        tracker.onTaskProgress("run", "inv", "t", snapshot(7, ProgressStatus.DONE, 100))
        tracker.onTaskProgress("run", "inv", "t", snapshot(8, ProgressStatus.RUNNING, 80))
        assertEquals(100, currentOf(tracker))

        // Same sequence: the terminal record wins.
        tracker.onTaskProgress("run", "inv", "t", snapshot(9, ProgressStatus.CANCELLED, 101))
        tracker.onTaskProgress("run", "inv", "t", snapshot(9, ProgressStatus.RUNNING, 99))
        assertEquals(101, currentOf(tracker))
    }

    private fun currentOf(tracker: RunTracker): Long =
        tracker.queryRuns(queryRunsRequest { }).getRuns(0).getTasks(0).getProgressStates(0).current

    @Test
    fun `blank and non-canonical project filters behave predictably`() {
        val tracker = RunTracker()
        tracker.onRunStarted("run", "/project/with/../dot", "t")

        // A blank filter does not filter anything out.
        assertEquals(1, tracker.queryRuns(queryRunsRequest { projectDir = "  " }).runsCount)
        // Canonicalisation resolves the `..` segment before comparing.
        assertEquals(1, tracker.queryRuns(queryRunsRequest { projectDir = "/project/dot" }).runsCount)
        assertEquals(0, tracker.queryRuns(queryRunsRequest { projectDir = "/elsewhere" }).runsCount)
    }
}
