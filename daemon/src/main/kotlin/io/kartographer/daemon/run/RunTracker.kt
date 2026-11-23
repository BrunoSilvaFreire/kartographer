package io.kartographer.daemon.run

import io.kartographer.core.model.ProgressStateSnapshot
import io.kartographer.core.model.ProgressStatus
import io.kartographer.daemon.proto.ProgressStateSnapshotProto
import io.kartographer.daemon.proto.ProgressStatusProto
import io.kartographer.daemon.proto.QueryRunsRequest
import io.kartographer.daemon.proto.QueryRunsResponse
import io.kartographer.daemon.proto.RunInfo
import io.kartographer.daemon.proto.TaskExecutionInfo
import io.kartographer.daemon.proto.TaskExecutionState
import io.kartographer.daemon.proto.progressStateSnapshotProto
import io.kartographer.daemon.proto.queryRunsResponse
import io.kartographer.daemon.proto.runInfo
import io.kartographer.daemon.proto.taskExecutionInfo
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque

private const val MAX_RUN_TRACKER_PROGRESS_STATES = 500

fun ProgressStatus.toProto(): ProgressStatusProto = when (this) {
    ProgressStatus.RUNNING -> ProgressStatusProto.PROGRESS_RUNNING
    ProgressStatus.DONE -> ProgressStatusProto.PROGRESS_DONE
    ProgressStatus.FAILED -> ProgressStatusProto.PROGRESS_FAILED
    ProgressStatus.CANCELLED -> ProgressStatusProto.PROGRESS_CANCELLED
}

fun ProgressStateSnapshot.toProto(): ProgressStateSnapshotProto = progressStateSnapshotProto {
    id = this@toProto.id
    label = this@toProto.label
    this@toProto.parentId?.let { parentId = it }
    this@toProto.expected?.let { expected = it }
    this@toProto.total?.let { total = it }
    this@toProto.current?.let { current = it }
    this@toProto.unit?.let { unit = it }
    this@toProto.phase?.let { phase = it }
    status = this@toProto.status.toProto()
    sequence = this@toProto.sequence
    startedAtMillis = this@toProto.startedAtMillis
    updatedAtMillis = this@toProto.updatedAtMillis
    recentRatePerSecond = this@toProto.recentRatePerSecond
}

class RunTracker(private val maxRecentRuns: Int = 50) {

    data class TaskState(
        val invocationId: String,
        val taskName: String,
        @Volatile var state: TaskExecutionState = TaskExecutionState.TASK_QUEUED,
        @Volatile var startedAtMillis: Long = 0L,
        @Volatile var completedAtMillis: Long = 0L,
        val outputs: ConcurrentHashMap<String, String> = ConcurrentHashMap(),
        @Volatile var errorMessage: String = "",
        val progressStates: ConcurrentHashMap<String, ProgressStateSnapshot> = ConcurrentHashMap()
    ) {
        fun toProto(): TaskExecutionInfo = taskExecutionInfo {
            invocationId = this@TaskState.invocationId
            taskName = this@TaskState.taskName
            state = this@TaskState.state
            startedAtMillis = this@TaskState.startedAtMillis
            completedAtMillis = this@TaskState.completedAtMillis
            outputs.putAll(this@TaskState.outputs)
            if (this@TaskState.errorMessage.isNotBlank()) {
                errorMessage = this@TaskState.errorMessage
            }
            val ordered = this@TaskState.progressStates.values.sortedBy { it.sequence }
            progressStates.addAll(ordered.map { it.toProto() })
        }
    }

    data class ActiveRun(
        val runId: String,
        val projectDir: String,
        val targetTask: String,
        @Volatile var state: String = "RUNNING",
        val startedAtMillis: Long = System.currentTimeMillis(),
        @Volatile var completedAtMillis: Long = 0L,
        val tasks: ConcurrentHashMap<String, TaskState> = ConcurrentHashMap()
    ) {
        fun toProto(): RunInfo = runInfo {
            runId = this@ActiveRun.runId
            projectDir = this@ActiveRun.projectDir
            targetTask = this@ActiveRun.targetTask
            state = this@ActiveRun.state
            startedAtMillis = this@ActiveRun.startedAtMillis
            completedAtMillis = this@ActiveRun.completedAtMillis
            tasks.addAll(this@ActiveRun.tasks.values.map { it.toProto() })
        }
    }

    private val activeRuns = ConcurrentHashMap<String, ActiveRun>()
    private val completedRuns = ConcurrentLinkedDeque<ActiveRun>()

    fun onRunStarted(runId: String, projectDir: String, targetTask: String): ActiveRun {
        val run = ActiveRun(runId, projectDir, targetTask)
        activeRuns[runId] = run
        return run
    }

    fun onTaskQueued(runId: String, invocationId: String, taskName: String) {
        val run = activeRuns[runId] ?: return
        run.tasks.computeIfAbsent(invocationId) { TaskState(invocationId, taskName, state = TaskExecutionState.TASK_QUEUED) }
    }

    fun onTaskStarted(runId: String, invocationId: String, taskName: String) {
        val run = activeRuns[runId] ?: return
        val task = run.tasks.computeIfAbsent(invocationId) { TaskState(invocationId, taskName) }
        task.state = TaskExecutionState.TASK_RUNNING
        task.startedAtMillis = System.currentTimeMillis()
    }

    fun onTaskOutputProduced(runId: String, invocationId: String, taskName: String, name: String, value: String, isSecret: Boolean) {
        val run = activeRuns[runId] ?: return
        val task = run.tasks.computeIfAbsent(invocationId) { TaskState(invocationId, taskName) }
        task.outputs[name] = if (isSecret) "***" else value
    }

    fun onTaskReady(runId: String, invocationId: String, taskName: String, outputs: Map<String, String>) {
        val run = activeRuns[runId] ?: return
        val task = run.tasks.computeIfAbsent(invocationId) { TaskState(invocationId, taskName) }
        task.state = TaskExecutionState.TASK_READY
        task.outputs.putAll(outputs)
    }

    fun onTaskStopped(runId: String, invocationId: String, taskName: String, outputs: Map<String, String>) {
        val run = activeRuns[runId] ?: return
        val task = run.tasks.computeIfAbsent(invocationId) { TaskState(invocationId, taskName) }
        task.state = TaskExecutionState.TASK_STOPPED
        task.completedAtMillis = System.currentTimeMillis()
        task.outputs.putAll(outputs)
    }

    fun onTaskCompleted(
        runId: String,
        invocationId: String,
        taskName: String,
        state: TaskExecutionState,
        outputs: Map<String, String>,
        errorMessage: String = ""
    ) {
        val run = activeRuns[runId] ?: return
        val task = run.tasks.computeIfAbsent(invocationId) { TaskState(invocationId, taskName) }
        task.state = state
        task.completedAtMillis = System.currentTimeMillis()
        task.outputs.putAll(outputs)
        task.errorMessage = errorMessage
    }

    fun onTaskProgress(
        runId: String,
        invocationId: String,
        taskName: String,
        snapshot: ProgressStateSnapshot
    ) {
        val run = activeRuns[runId] ?: return
        val task = run.tasks.computeIfAbsent(invocationId) { TaskState(invocationId, taskName) }
        task.progressStates.compute(snapshot.id) { _, existing ->
            if (existing == null) {
                if (task.progressStates.size < MAX_RUN_TRACKER_PROGRESS_STATES) snapshot else null
            } else {
                if (existing.sequence > snapshot.sequence) {
                    existing
                } else if (existing.status.isTerminal && !snapshot.status.isTerminal) {
                    existing
                } else if (existing.sequence == snapshot.sequence && existing.status.isTerminal) {
                    existing
                } else {
                    snapshot
                }
            }
        }
    }

    fun onRunCompleted(runId: String, state: String) {
        val run = activeRuns.remove(runId) ?: return
        run.state = state
        run.completedAtMillis = System.currentTimeMillis()

        completedRuns.addFirst(run)
        while (completedRuns.size > maxRecentRuns) {
            completedRuns.removeLast()
        }
    }

    fun queryRuns(request: QueryRunsRequest): QueryRunsResponse {
        val normalizedFilterDir = request.projectDir.takeIf { it.isNotBlank() }?.let {
            runCatching { File(it).canonicalPath }.getOrDefault(File(it).absolutePath)
        }

        fun matchesFilter(run: ActiveRun): Boolean {
            if (normalizedFilterDir == null) return true
            val runCanonical = runCatching { File(run.projectDir).canonicalPath }.getOrDefault(File(run.projectDir).absolutePath)
            return runCanonical == normalizedFilterDir
        }

        val results = mutableListOf<RunInfo>()
        for (run in activeRuns.values) {
            if (matchesFilter(run)) {
                results.add(run.toProto())
            }
        }

        if (!request.activeOnly) {
            for (run in completedRuns) {
                if (matchesFilter(run)) {
                    results.add(run.toProto())
                }
            }
        }

        return queryRunsResponse {
            runs.addAll(results)
        }
    }
}
