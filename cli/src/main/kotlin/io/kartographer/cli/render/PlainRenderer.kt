package io.kartographer.cli.render

import io.kartographer.core.model.ExecutionEvent
import io.kartographer.core.model.ExecutionResult
import kotlinx.coroutines.channels.Channel
import java.time.LocalTime
import java.time.format.DateTimeFormatter

class PlainRenderer : Renderer {
    override val events = Channel<ExecutionEvent>(Channel.UNLIMITED)
    private val timeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")

    private fun log(message: String, isError: Boolean = false) {
        val time = LocalTime.now().format(timeFormatter)
        if (isError) {
            System.err.println("[$time] $message")
        } else {
            println("[$time] $message")
        }
    }

    private val summary = LinkedHashMap<String, Pair<String, Map<String, String>>>()
    private val stateTrackers = mutableMapOf<String, PlainStateTracker>()
    private val trackedSnapshots = mutableMapOf<String, MutableMap<String, io.kartographer.core.model.ProgressStateSnapshot>>()
    private val timings = mutableMapOf<String, ProgressFormatters.Timing>()

    private fun progressText(taskName: String, stateId: String, snapshot: io.kartographer.core.model.ProgressStateSnapshot): String {
        val path = buildPath(taskName, stateId)
        val depth = trackedSnapshots[taskName].orEmpty().let { states ->
            var parent = snapshot.parentId
            var count = 0
            while (parent != null && count < states.size) { count++; parent = states[parent]?.parentId }
            count
        }
        val bar = if (snapshot.isDeterminate) ProgressFormatters.renderBar(snapshot.fraction) + " " else ""
        val metrics = timings.getOrPut("$taskName:$stateId") {
            ProgressFormatters.Timing(snapshot.startedAtMillis.takeIf { it > 0 } ?: System.currentTimeMillis())
        }.format(snapshot)
        val phase = snapshot.phase?.let { " - $it" }.orEmpty()
        val status = if (snapshot.status.isTerminal) " [${snapshot.status.name.lowercase()}]" else ""
        return "[${taskName}] ${"  ".repeat(depth)}$path: $bar${ProgressFormatters.formatCount(snapshot)} | $metrics$phase$status"
    }

    private data class PlainStateTracker(
        var lastLoggedSnapshot: io.kartographer.core.model.ProgressStateSnapshot? = null,
        var lastLoggedAtMillis: Long = 0L,
        var lastLoggedPercent: Int? = null,
        var createdLogged: Boolean = false,
        var terminalLogged: Boolean = false
    )

    private fun buildPath(taskName: String, stateId: String): String {
        val taskStates = trackedSnapshots[taskName].orEmpty()
        val segments = mutableListOf<String>()
        var cur = taskStates[stateId]
        val seen = mutableSetOf<String>()
        while (cur != null && seen.add(cur.id)) {
            segments.add(cur.label)
            cur = cur.parentId?.let { taskStates[it] }
        }
        return segments.asReversed().joinToString(" / ")
    }

    private fun printSummary() {
        if (summary.isEmpty()) return
        println("")
        println("Summary:")
        val width = summary.keys.maxOf { it.length }
        for ((task, entry) in summary) {
            val (status, outputs) = entry
            println("  ${task.padEnd(width)}  $status")
            for ((key, value) in outputs) {
                println("  ${" ".repeat(width)}    $key = $value")
            }
        }
    }

    override suspend fun render() {
        for (event in events) {
            when (event) {
                is ExecutionEvent.PipelineStarted -> {
                    log("Pipeline started with ${event.totalTasks} tasks.")
                }
                is ExecutionEvent.TaskQueued -> {
                    log("[${event.task.name}] Queued.")
                }
                is ExecutionEvent.TaskStarted -> {
                    log("[${event.task.name}] Started.")
                }
                is ExecutionEvent.TaskReady -> {
                    log("[${event.task.name}] Ready.")
                    summary[event.task.name] = "ready" to event.outputs
                }
                is ExecutionEvent.TaskStopped -> {
                    log("[${event.task.name}] Stopped.")
                    summary[event.task.name] = "stopped" to event.outputs
                }
                is ExecutionEvent.TaskOutput -> {
                    log("[${event.task.name}] ${event.line}", isError = event.isError)
                }
                is ExecutionEvent.TaskOutputProduced -> {
                    val displayVal = if (event.secret) io.kartographer.core.model.SECRET_MASK else event.value
                    log("[${event.task.name}] Output [${event.name}]: $displayVal")
                }
                is ExecutionEvent.TaskProgress -> {
                    val taskStates = trackedSnapshots.computeIfAbsent(event.task.name) { mutableMapOf() }
                    val existing = taskStates[event.stateId]
                    val isStale = existing != null && (
                        existing.sequence > event.snapshot.sequence ||
                        (existing.status.isTerminal && !event.snapshot.status.isTerminal) ||
                        (existing.sequence == event.snapshot.sequence && existing.status.isTerminal && !event.snapshot.status.isTerminal)
                    )
                    if (isStale) {
                        continue
                    }
                    taskStates[event.stateId] = event.snapshot
                    timings.getOrPut("${event.task.name}:${event.stateId}") {
                        ProgressFormatters.Timing(event.snapshot.startedAtMillis.takeIf { it > 0 } ?: System.currentTimeMillis())
                    }.format(event.snapshot)
                    val key = "${event.task.name}:${event.stateId}"
                    val tracker = stateTrackers.computeIfAbsent(key) { PlainStateTracker() }
                    val now = System.currentTimeMillis()
                    val snapshot = event.snapshot

                    if (!tracker.createdLogged) {
                        tracker.createdLogged = true
                        tracker.lastLoggedSnapshot = snapshot
                        tracker.lastLoggedAtMillis = now
                        tracker.lastLoggedPercent = snapshot.fraction?.let { (it * 100).toInt() }
                        log(progressText(event.task.name, event.stateId, snapshot))
                    } else if (snapshot.status.isTerminal) {
                        if (!tracker.terminalLogged) {
                            tracker.terminalLogged = true
                            tracker.lastLoggedSnapshot = snapshot
                            tracker.lastLoggedAtMillis = now
                            tracker.lastLoggedPercent = snapshot.fraction?.let { (it * 100).toInt() }
                            log(progressText(event.task.name, event.stateId, snapshot))
                        }
                    } else {
                        val prev = tracker.lastLoggedSnapshot
                        val newPct = snapshot.fraction?.let { (it * 100).toInt() }
                        val oldPct = tracker.lastLoggedPercent
                        val pctJump = newPct != null && (oldPct == null || kotlin.math.abs(newPct - oldPct) >= 10)
                        val totalChanged = snapshot.total != prev?.total
                        val phaseChanged = snapshot.phase != prev?.phase
                        val timeElapsed = now - tracker.lastLoggedAtMillis
                        val countChangedSignificantly = snapshot.isCountOnly && timeElapsed >= 1000L

                        if ((pctJump || totalChanged || phaseChanged || countChangedSignificantly) && timeElapsed >= 200L) {
                            tracker.lastLoggedSnapshot = snapshot
                            tracker.lastLoggedAtMillis = now
                            tracker.lastLoggedPercent = newPct
                            log(progressText(event.task.name, event.stateId, snapshot))
                        }
                    }
                }
                is ExecutionEvent.TaskCompleted -> {
                    val status = when (val res = event.result) {
                        is ExecutionResult.Success -> {
                            log("[${event.task.name}] Completed successfully.")
                            "ok"
                        }
                        is ExecutionResult.UpToDate -> {
                            log("[${event.task.name}] Up-to-date.")
                            "up-to-date"
                        }
                        is ExecutionResult.Failure -> {
                            val msg = res.error.localizedMessage ?: "Unknown error"
                            log("[${event.task.name}] Failed: $msg", isError = true)
                            "FAILED"
                        }
                    }
                    summary[event.task.name] = status to event.outputs
                }
                is ExecutionEvent.PromptRequested -> {
                    println("🔑 ${event.message}")
                }
                is ExecutionEvent.PromptCompleted -> {
                    // Done
                }
                is ExecutionEvent.PipelineCompleted -> {
                    printSummary()
                    when (event.result) {
                        is ExecutionResult.Success -> log("Pipeline finished successfully.")
                        is ExecutionResult.UpToDate -> log("Pipeline finished (up-to-date).")
                        is ExecutionResult.Failure -> {
                            log("Pipeline failed.", isError = true)
                        }
                    }
                    break // Exit loop
                }
            }
        }
    }
}
