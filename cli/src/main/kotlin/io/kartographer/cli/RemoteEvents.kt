package io.kartographer.cli

import io.kartographer.core.model.ExecutionEvent
import io.kartographer.core.model.ExecutionResult
import io.kartographer.core.model.Node
import io.kartographer.core.model.NoOutputs
import io.kartographer.core.model.DependencyCondition
import io.kartographer.core.model.ProgressStateSnapshot
import io.kartographer.core.model.ProgressStatus
import io.kartographer.core.model.TaskLifecycle
import io.kartographer.core.model.graph.AdjacencyList
import io.kartographer.daemon.proto.ProgressStateSnapshotProto
import io.kartographer.daemon.proto.ProgressStatusProto
import io.kartographer.daemon.proto.ResolvedNode
import io.kartographer.daemon.proto.RunServerMessage
import io.kartographer.daemon.proto.RunStatus
import io.kartographer.daemon.proto.progressStateSnapshotProto

/**
 * Translates the daemon's stream back into the [ExecutionEvent] model the renderers expect.
 *
 * Keeping the renderers on the local event type means `PlainRenderer` and `MosaicRenderer`
 * did not have to change when execution moved off the CLI — they still see a pipeline
 * running, they just no longer own it.
 */
object RemoteEvents {

    /**
     * A node that exists only to label a rendered event. The CLI has no pipeline loaded and
     * no task classes on its classpath, so the name is all there is — and all the renderers
     * ever read.
     */
    private class RemoteNode(
        name: String,
        override val executionId: String = name,
        override val lifecycle: TaskLifecycle = TaskLifecycle.FINITE
    ) : Node(name)

    /** Returns null for messages the renderers have no event for (prompts, errors, completion). */
    fun toExecutionEvent(message: RunServerMessage): ExecutionEvent? = when (message.messageCase) {
        RunServerMessage.MessageCase.PIPELINE_STARTED -> ExecutionEvent.PipelineStarted(
            message.pipelineStarted.totalTasks,
            buildGraph(message.pipelineStarted.graphList)
        )
        RunServerMessage.MessageCase.TASK_QUEUED ->
            ExecutionEvent.TaskQueued(RemoteNode(message.taskQueued.task, message.taskQueued.invocationId))
        RunServerMessage.MessageCase.TASK_STARTED ->
            ExecutionEvent.TaskStarted(RemoteNode(message.taskStarted.task, message.taskStarted.invocationId))
        RunServerMessage.MessageCase.TASK_READY -> ExecutionEvent.TaskReady(
            RemoteNode(message.taskReady.task, message.taskReady.invocationId, TaskLifecycle.SERVICE),
            message.taskReady.outputsMap
        )
        RunServerMessage.MessageCase.TASK_STOPPED -> ExecutionEvent.TaskStopped(
            RemoteNode(message.taskStopped.task, message.taskStopped.invocationId, TaskLifecycle.SERVICE),
            message.taskStopped.outputsMap
        )
        RunServerMessage.MessageCase.TASK_OUTPUT -> ExecutionEvent.TaskOutput(
            RemoteNode(message.taskOutput.task, message.taskOutput.invocationId),
            message.taskOutput.line,
            message.taskOutput.isError
        )
        RunServerMessage.MessageCase.TASK_OUTPUT_PRODUCED -> ExecutionEvent.TaskOutputProduced(
            RemoteNode(message.taskOutputProduced.task, message.taskOutputProduced.invocationId),
            message.taskOutputProduced.name,
            message.taskOutputProduced.value,
            message.taskOutputProduced.isSecret
        )
        RunServerMessage.MessageCase.TASK_COMPLETED -> ExecutionEvent.TaskCompleted(
            RemoteNode(message.taskCompleted.task, message.taskCompleted.invocationId),
            toResult(message.taskCompleted.status, message.taskCompleted.errorMessage, message.taskCompleted.exitCode),
            message.taskCompleted.outputsMap
        )
        RunServerMessage.MessageCase.PIPELINE_COMPLETED -> ExecutionEvent.PipelineCompleted(
            toResult(
                message.pipelineCompleted.status,
                message.pipelineCompleted.errorMessage,
                message.pipelineCompleted.exitCode
            )
        )
        RunServerMessage.MessageCase.TASK_PROGRESS -> {
            val proto = message.taskProgress
            ExecutionEvent.TaskProgress(
                task = RemoteNode(proto.task, proto.invocationId),
                invocationId = proto.invocationId,
                stateId = proto.stateId,
                parentId = if (proto.hasParentId()) proto.parentId else null,
                snapshot = fromProto(proto.snapshot),
                status = fromProto(proto.status)
            )
        }
        else -> null
    }

    fun toProto(status: ProgressStatus): ProgressStatusProto = when (status) {
        ProgressStatus.RUNNING -> ProgressStatusProto.PROGRESS_RUNNING
        ProgressStatus.DONE -> ProgressStatusProto.PROGRESS_DONE
        ProgressStatus.FAILED -> ProgressStatusProto.PROGRESS_FAILED
        ProgressStatus.CANCELLED -> ProgressStatusProto.PROGRESS_CANCELLED
    }

    fun fromProto(status: ProgressStatusProto): ProgressStatus = when (status) {
        ProgressStatusProto.PROGRESS_RUNNING -> ProgressStatus.RUNNING
        ProgressStatusProto.PROGRESS_DONE -> ProgressStatus.DONE
        ProgressStatusProto.PROGRESS_FAILED -> ProgressStatus.FAILED
        ProgressStatusProto.PROGRESS_CANCELLED -> ProgressStatus.CANCELLED
        else -> ProgressStatus.RUNNING
    }

    fun toProto(snapshot: ProgressStateSnapshot): ProgressStateSnapshotProto = progressStateSnapshotProto {
        id = snapshot.id
        label = snapshot.label
        snapshot.parentId?.let { parentId = it }
        snapshot.expected?.let { expected = it }
        snapshot.total?.let { total = it }
        snapshot.current?.let { current = it }
        snapshot.unit?.let { unit = it }
        snapshot.phase?.let { phase = it }
        this.status = toProto(snapshot.status)
        sequence = snapshot.sequence
        startedAtMillis = snapshot.startedAtMillis
        updatedAtMillis = snapshot.updatedAtMillis
        recentRatePerSecond = snapshot.recentRatePerSecond
    }

    fun fromProto(proto: ProgressStateSnapshotProto): ProgressStateSnapshot = ProgressStateSnapshot(
        id = proto.id,
        label = proto.label,
        parentId = if (proto.hasParentId()) proto.parentId else null,
        expected = if (proto.hasExpected()) proto.expected else null,
        total = if (proto.hasTotal()) proto.total else null,
        current = if (proto.hasCurrent()) proto.current else null,
        unit = if (proto.hasUnit()) proto.unit else null,
        phase = if (proto.hasPhase()) proto.phase else null,
        status = fromProto(proto.status),
        sequence = proto.sequence,
        startedAtMillis = proto.startedAtMillis,
        updatedAtMillis = proto.updatedAtMillis,
        recentRatePerSecond = proto.recentRatePerSecond
    )

    fun toResult(status: RunStatus, errorMessage: String, exitCode: Int): ExecutionResult<NoOutputs> = when (status) {
        RunStatus.RUN_SUCCESS -> ExecutionResult.Success(NoOutputs())
        RunStatus.RUN_UP_TO_DATE -> ExecutionResult.UpToDate(NoOutputs())
        RunStatus.RUN_CANCELLED -> ExecutionResult.Failure(
            RuntimeException(errorMessage.ifBlank { "Run cancelled" }),
            exitCode.takeIf { it != 0 } ?: 130,
            NoOutputs()
        )
        else -> ExecutionResult.Failure(
            RuntimeException(errorMessage.ifBlank { "Task failed" }),
            exitCode.takeIf { it != 0 } ?: 1,
            NoOutputs()
        )
    }

    private fun buildGraph(nodes: List<ResolvedNode>): AdjacencyList<Node, DependencyCondition> {
        val graph = AdjacencyList<Node, DependencyCondition>()
        val indices = nodes.associate { node ->
            node.invocationId to graph.push(
                RemoteNode(
                    node.name,
                    node.invocationId,
                    if (node.lifecycle == io.kartographer.daemon.proto.TaskLifecycle.TASK_SERVICE)
                        TaskLifecycle.SERVICE else TaskLifecycle.FINITE
                )
            )
        }
        for (node in nodes) {
            val from = indices[node.invocationId] ?: continue
            for (dependency in node.dependenciesList) {
                indices[dependency.invocationId]?.let {
                    graph.connect(
                        from,
                        it,
                        if (dependency.condition == io.kartographer.daemon.proto.DependencyCondition.DEPENDENCY_READY)
                            DependencyCondition.READY else DependencyCondition.COMPLETED
                    )
                }
            }
        }
        return graph
    }
}
