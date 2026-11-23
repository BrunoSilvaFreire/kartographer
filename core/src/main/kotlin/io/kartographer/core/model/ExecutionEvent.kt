package io.kartographer.core.model

import io.kartographer.core.model.graph.AdjacencyList

sealed interface ExecutionEvent {
    data class PipelineStarted(
        val totalTasks: Int,
        val graph: AdjacencyList<Node, DependencyCondition>
    ) : ExecutionEvent
    data class TaskQueued(val task: Node) : ExecutionEvent
    data class TaskStarted(val task: Node) : ExecutionEvent
    data class TaskReady(val task: Node, val outputs: Map<String, String> = emptyMap()) : ExecutionEvent
    data class TaskStopped(val task: Node, val outputs: Map<String, String> = emptyMap()) : ExecutionEvent
    data class TaskOutput(val task: Node, val line: String, val isError: Boolean) : ExecutionEvent
    data class TaskCompleted(
        val task: Node,
        val result: ExecutionResult<*>,
        val outputs: Map<String, String> = emptyMap()
    ) : ExecutionEvent
    data class TaskOutputProduced(
        val task: Node,
        val name: String,
        val value: String,
        val secret: Boolean = false
    ) : ExecutionEvent
    data class TaskProgress(
        val task: Node,
        val invocationId: String,
        val stateId: String,
        val parentId: String?,
        val snapshot: ProgressStateSnapshot,
        val status: ProgressStatus
    ) : ExecutionEvent
    data class PipelineCompleted(val result: ExecutionResult<*>) : ExecutionEvent
    data class PromptRequested(val task: Node?, val message: String) : ExecutionEvent
    object PromptCompleted : ExecutionEvent
}

interface ExecutionObserver {
    fun onEvent(event: ExecutionEvent)
}
