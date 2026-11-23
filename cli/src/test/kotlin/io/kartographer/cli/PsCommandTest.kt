package io.kartographer.cli

import io.kartographer.daemon.proto.ProgressStatusProto
import io.kartographer.daemon.proto.QueryRunsRequest
import io.kartographer.daemon.proto.RunInfo
import io.kartographer.daemon.proto.TaskExecutionState
import io.kartographer.daemon.proto.progressStateSnapshotProto
import io.kartographer.daemon.proto.queryRunsResponse
import io.kartographer.daemon.proto.runInfo
import io.kartographer.daemon.proto.taskExecutionInfo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PsCommandTest : DaemonCommandTest() {

    private fun runInfoOf(
        id: String,
        target: String = "build",
        state: String = "RUNNING",
        tasks: List<io.kartographer.daemon.proto.TaskExecutionInfo> = emptyList()
    ): RunInfo = runInfo {
        runId = id
        projectDir = "/work/project"
        targetTask = target
        this.state = state
        startedAtMillis = 1_700_000_000_000
        tasks.forEach { this.tasks.add(it) }
    }

    private fun answerRuns(vararg runs: RunInfo, capture: (QueryRunsRequest) -> Unit = {}) {
        daemon.onQueryRuns = { request ->
            capture(request)
            queryRunsResponse { runs.forEach { this.runs.add(it) } }
        }
    }

    @Test
    fun `ps with no active runs points at the -a flag`() {
        answerRuns()
        run("ps")
        assertTrue(stdout().contains("No active runs found. Use 'karto ps -a' to see completed runs."))
    }

    @Test
    fun `ps --all with no recent runs says so`() {
        answerRuns()
        run("ps", "-a")
        assertTrue(stdout().contains("No recent runs found."))
    }

    @Test
    fun `ps renders tasks, outputs, progress hierarchy and truncation`() {
        val task = taskExecutionInfo {
            taskName = "db:sample"
            invocationId = "db:sample#1"
            state = TaskExecutionState.TASK_RUNNING
            outputs.put("copied", "1320")
            errorMessage = "transient warning"
            progressStates.add(
                progressStateSnapshotProto {
                    id = "root"
                    label = "Sampling"
                    status = ProgressStatusProto.PROGRESS_RUNNING
                    sequence = 1
                }
            )
            progressStates.add(
                progressStateSnapshotProto {
                    id = "child"
                    label = "Child"
                    parentId = "root"
                    expected = 500
                    total = 350
                    current = 200
                    unit = "rows"
                    status = ProgressStatusProto.PROGRESS_RUNNING
                    sequence = 2
                    startedAtMillis = 1_000
                    updatedAtMillis = 2_000
                    recentRatePerSecond = 20.0
                }
            )
            progressStates.add(
                progressStateSnapshotProto {
                    id = "third"
                    label = "Third"
                    parentId = "root"
                    current = 5
                    status = ProgressStatusProto.PROGRESS_RUNNING
                    sequence = 3
                }
            )
        }
        answerRuns(runInfoOf("run-1", tasks = listOf(task)))

        run("ps")

        val text = stdout()
        assertTrue(text.contains("RUN ID"))
        assertTrue(text.contains("run-1"))
        assertTrue(text.contains("copied=1320"))
        assertTrue(text.contains("^root/child: 200/350 rows (expected 500, 57%)"))
        assertTrue(text.contains("+1 more"))
    }

    @Test
    fun `ps renders a run without tasks`() {
        answerRuns(runInfoOf("run-empty", target = "noop"))
        run("ps")
        assertTrue(stdout().contains("run-empty"))
        assertTrue(stdout().contains("noop"))
    }

    @Test
    fun `ps --json escapes control characters and emits null optionals`() {
        val task = taskExecutionInfo {
            taskName = "task\"one"
            invocationId = "task\"one#1"
            state = TaskExecutionState.TASK_COMPLETED
            errorMessage = "line1\nline2\r\t\b\u0001"
            outputs.put("key\"with\"quotes", "value\\with\\slashes")
            progressStates.add(
                progressStateSnapshotProto {
                    id = "id\\1"
                    label = "quote\" slash\\ newline\n tab\t cr\r back\b ctl\u0001"
                    status = ProgressStatusProto.PROGRESS_DONE
                    sequence = 9
                }
            )
        }
        answerRuns(runInfoOf("run-1", tasks = listOf(task)))

        run("ps", "--json")

        val json = stdout()
        assertTrue(json.contains("\"task\": \"task\\\"one\""))
        assertTrue(json.contains("\"parentId\": null"))
        assertTrue(json.contains("\"expected\": null"))
        assertTrue(json.contains("\"unit\": null"))
        assertTrue(json.contains("\"status\": \"DONE\""))
        assertTrue(json.contains("\\\\"))
        assertTrue(json.contains("\\n"))
        assertTrue(json.contains("\\r"))
        assertTrue(json.contains("\\t"))
        assertTrue(json.contains("\\b"))
        assertTrue(json.contains("\\u0001"))
        assertTrue(json.contains("key\\\"with\\\"quotes"))
    }

    @Test
    fun `ps --json reports null progress for runs recorded before progress existed`() {
        val task = taskExecutionInfo {
            taskName = "old"
            state = TaskExecutionState.TASK_COMPLETED
        }
        answerRuns(runInfoOf("run-old", tasks = listOf(task)))

        run("ps", "--json")

        assertTrue(stdout().contains("\"progress\": null"))
    }

    @Test
    fun `ps passes the project directory filter and active-only flag to the daemon`() {
        var captured: QueryRunsRequest? = null
        answerRuns(capture = { captured = it })

        run("ps", "-a", "-d", "/work/project")

        assertEquals("/work/project", captured?.projectDir)
        assertFalse(captured!!.activeOnly)
    }

    @Test
    fun `status mirrors ps for active, all and json output`() {
        answerRuns()
        run("status")
        assertTrue(stdout().contains("Use 'karto status -a'"))

        run("status", "-a")
        assertTrue(stdout().contains("No recent runs found."))
    }

    @Test
    fun `status prints the table and json for existing runs`() {
        val task = taskExecutionInfo {
            taskName = "build"
            state = TaskExecutionState.TASK_COMPLETED
        }
        answerRuns(runInfoOf("run-1", state = "COMPLETED", tasks = listOf(task)))

        run("status")
        assertTrue(stdout().contains("run-1"))

        out.reset()
        run("status", "--json")
        assertTrue(stdout().contains("\"runId\": \"run-1\""))
    }

    @Test
    fun `status forwards its filters to the daemon`() {
        var captured: QueryRunsRequest? = null
        answerRuns(capture = { captured = it })

        run("status", "-d", "/work/project")

        assertEquals("/work/project", captured?.projectDir)
        assertTrue(captured!!.activeOnly)
    }
}
