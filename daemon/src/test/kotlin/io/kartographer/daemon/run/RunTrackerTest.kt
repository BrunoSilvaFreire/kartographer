package io.kartographer.daemon.run

import io.kartographer.daemon.proto.queryRunsRequest
import io.kartographer.daemon.proto.TaskExecutionState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RunTrackerTest {

    @Test
    fun `tracks active run lifecycle, tasks and live outputs`() {
        val tracker = RunTracker()

        val run = tracker.onRunStarted("run-1", "/test/project", "flutter:run")
        assertEquals("RUNNING", run.state)

        tracker.onTaskQueued("run-1", "flutter:run", "flutter:run")
        tracker.onTaskStarted("run-1", "flutter:run", "flutter:run")
        tracker.onTaskOutputProduced("run-1", "flutter:run", "flutter:run", "debugEndpoint", "ws://127.0.0.1:41234/ws", isSecret = false)
        tracker.onTaskOutputProduced("run-1", "flutter:run", "flutter:run", "token", "secret123", isSecret = true)

        val activeQuery = tracker.queryRuns(queryRunsRequest { activeOnly = true })
        assertEquals(1, activeQuery.runsCount)
        val activeRun = activeQuery.getRuns(0)
        assertEquals("run-1", activeRun.runId)
        assertEquals("flutter:run", activeRun.targetTask)
        assertEquals("RUNNING", activeRun.state)
        assertEquals(1, activeRun.tasksCount)

        val taskInfo = activeRun.getTasks(0)
        assertEquals("flutter:run", taskInfo.taskName)
        assertEquals(TaskExecutionState.TASK_RUNNING, taskInfo.state)
        assertEquals("ws://127.0.0.1:41234/ws", taskInfo.outputsMap["debugEndpoint"])
        assertEquals("***", taskInfo.outputsMap["token"])

        // Complete task and run
        tracker.onTaskCompleted(
            "run-1", "flutter:run", "flutter:run", TaskExecutionState.TASK_COMPLETED,
            mapOf("debugEndpoint" to "ws://127.0.0.1:41234/ws")
        )
        tracker.onRunCompleted("run-1", "COMPLETED")

        val afterActiveQuery = tracker.queryRuns(queryRunsRequest { activeOnly = true })
        assertEquals(0, afterActiveQuery.runsCount)

        val allQuery = tracker.queryRuns(queryRunsRequest { activeOnly = false })
        assertEquals(1, allQuery.runsCount)
        assertEquals("COMPLETED", allQuery.getRuns(0).state)
    }

    @Test
    fun `filters runs by project directory`() {
        val tracker = RunTracker()
        tracker.onRunStarted("run-1", "/project/a", "build")
        tracker.onRunStarted("run-2", "/project/b", "test")

        val queryA = tracker.queryRuns(queryRunsRequest { projectDir = "/project/a" })
        assertEquals(1, queryA.runsCount)
        assertEquals("run-1", queryA.getRuns(0).runId)

        val queryB = tracker.queryRuns(queryRunsRequest { projectDir = "/project/b" })
        assertEquals(1, queryB.runsCount)
        assertEquals("run-2", queryB.getRuns(0).runId)
    }

    @Test
    fun `tracks hierarchical task progress and preserves latest snapshots through completion and failure`() {
        val tracker = RunTracker()
        tracker.onRunStarted("run-p", "/test/project", "sampling")
        tracker.onTaskStarted("run-p", "inv-sampling", "sampling")

        val rootSnapshot = io.kartographer.core.model.ProgressStateSnapshot(
            id = "sampling-root",
            label = "Sampling root",
            parentId = null,
            expected = 1000L,
            total = null,
            current = 100L,
            unit = "items",
            phase = "fetching",
            status = io.kartographer.core.model.ProgressStatus.RUNNING,
            sequence = 1L
        )
        tracker.onTaskProgress("run-p", "inv-sampling", "sampling", rootSnapshot)

        val childSnapshot = io.kartographer.core.model.ProgressStateSnapshot(
            id = "db-source-1",
            label = "Source 1",
            parentId = "sampling-root",
            expected = 500L,
            total = 400L,
            current = 200L,
            unit = "rows",
            phase = "copying",
            status = io.kartographer.core.model.ProgressStatus.RUNNING,
            sequence = 2L
        )
        tracker.onTaskProgress("run-p", "inv-sampling", "sampling", childSnapshot)

        // Query while active
        var activeRuns = tracker.queryRuns(queryRunsRequest { activeOnly = true })
        assertEquals(1, activeRuns.runsCount)
        var taskInfo = activeRuns.getRuns(0).getTasks(0)
        assertEquals(2, taskInfo.progressStatesCount)

        val pRoot = taskInfo.getProgressStates(0)
        assertEquals("sampling-root", pRoot.id)
        assertTrue(pRoot.hasExpected())
        assertEquals(1000L, pRoot.expected)
        assertFalse(pRoot.hasTotal())
        assertTrue(pRoot.hasCurrent())
        assertEquals(100L, pRoot.current)
        assertEquals("items", pRoot.unit)
        assertEquals("fetching", pRoot.phase)
        assertFalse(pRoot.hasParentId())

        val pChild = taskInfo.getProgressStates(1)
        assertEquals("db-source-1", pChild.id)
        assertTrue(pChild.hasParentId())
        assertEquals("sampling-root", pChild.parentId)
        assertTrue(pChild.hasExpected())
        assertEquals(500L, pChild.expected)
        assertTrue(pChild.hasTotal())
        assertEquals(400L, pChild.total)
        assertTrue(pChild.hasCurrent())
        assertEquals(200L, pChild.current)

        // Update child to done, complete task as FAILED to ensure progress survives failure
        val childDone = childSnapshot.copy(
            current = 400L,
            status = io.kartographer.core.model.ProgressStatus.DONE,
            sequence = 3L
        )
        tracker.onTaskProgress("run-p", "inv-sampling", "sampling", childDone)
        tracker.onTaskCompleted(
            "run-p", "inv-sampling", "sampling", TaskExecutionState.TASK_FAILED,
            emptyMap(), "Simulated failure"
        )
        tracker.onRunCompleted("run-p", "FAILED")

        // Query completed runs
        val completedRuns = tracker.queryRuns(queryRunsRequest { activeOnly = false })
        assertEquals(1, completedRuns.runsCount)
        val completedRun = completedRuns.getRuns(0)
        assertEquals("FAILED", completedRun.state)
        val completedTask = completedRun.getTasks(0)
        assertEquals(TaskExecutionState.TASK_FAILED, completedTask.state)
        assertEquals(2, completedTask.progressStatesCount)
        val completedChild = completedTask.progressStatesList.first { it.id == "db-source-1" }
        assertEquals(io.kartographer.daemon.proto.ProgressStatusProto.PROGRESS_DONE, completedChild.status)
        assertEquals(400L, completedChild.current)
        assertEquals(400L, completedChild.total)
        assertEquals(500L, completedChild.expected)
    }

    @Test
    fun `rejects stale out-of-order progress updates and preserves terminal state`() {
        val tracker = RunTracker()
        tracker.onRunStarted("run-race", "/test/project", "task1")
        tracker.onTaskStarted("run-race", "inv-race", "task1")

        val seq1 = io.kartographer.core.model.ProgressStateSnapshot(
            id = "state-1",
            label = "Task 1 State",
            status = io.kartographer.core.model.ProgressStatus.RUNNING,
            current = 10L,
            total = 100L,
            sequence = 1L
        )
        val seq3Terminal = io.kartographer.core.model.ProgressStateSnapshot(
            id = "state-1",
            label = "Task 1 State",
            status = io.kartographer.core.model.ProgressStatus.DONE,
            current = 100L,
            total = 100L,
            sequence = 3L
        )
        val seq2Delayed = io.kartographer.core.model.ProgressStateSnapshot(
            id = "state-1",
            label = "Task 1 State",
            status = io.kartographer.core.model.ProgressStatus.RUNNING,
            current = 50L,
            total = 100L,
            sequence = 2L
        )

        // Deliver seq 1
        tracker.onTaskProgress("run-race", "inv-race", "task1", seq1)
        // Deliver seq 3 (terminal)
        tracker.onTaskProgress("run-race", "inv-race", "task1", seq3Terminal)
        // Forced out-of-order delivery: seq 2 arrives AFTER seq 3
        tracker.onTaskProgress("run-race", "inv-race", "task1", seq2Delayed)

        val query = tracker.queryRuns(queryRunsRequest { activeOnly = true })
        val task = query.getRuns(0).getTasks(0)
        assertEquals(1, task.progressStatesCount)
        val state = task.getProgressStates(0)
        assertEquals(io.kartographer.daemon.proto.ProgressStatusProto.PROGRESS_DONE, state.status)
        assertEquals(100L, state.current)
        assertEquals(3L, state.sequence)
    }
}
