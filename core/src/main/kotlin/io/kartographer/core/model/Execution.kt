package io.kartographer.core.model

import kotlinx.coroutines.CancellationException
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

interface UserPrompter {
    fun prompt(message: String, secret: Boolean = false): String
    fun forTask(task: Node): UserPrompter = this
}

interface ExecutionEnvironment {
    suspend fun execute(
        command: String,
        workingDir: String,
        environment: Map<String, String>,
        requiresElevation: Boolean
    ): Int = execute(command, workingDir, environment, requiresElevation, null, null)

    suspend fun execute(
        command: String,
        workingDir: String,
        environment: Map<String, String>,
        requiresElevation: Boolean,
        onStdoutLine: ((String) -> Unit)?,
        onStderrLine: ((String) -> Unit)?
    ): Int = execute(command, workingDir, environment, requiresElevation)
}

data class ExecutionContext(
    val projectDir: Path,
    val environment: Map<String, String> = System.getenv(),
    val worker: Worker,
    val variables: java.util.concurrent.ConcurrentHashMap<String, Any> = java.util.concurrent.ConcurrentHashMap(),
    val observer: ExecutionObserver? = null,
    val dryRun: Boolean = false,
    val runId: String? = null,
    val redirectOutput: ProcessBuilder.Redirect? = null,
    val redirectError: ProcessBuilder.Redirect? = null,
    val prompter: UserPrompter = io.kartographer.local.ConsoleUserPrompter(),
    val executionEnvironment: ExecutionEnvironment? = null,
    val task: Task<*, *>? = null,
    val executionNode: Node? = null,
    val invocationId: String? = null,
    val inputHash: String? = null,
    val stdinChannel: kotlinx.coroutines.channels.ReceiveChannel<String>? = null,
    /** The permits this task holds; null outside a run, or for a task that declared none. */
    val semaphores: SemaphoreLeases? = null,
    /**
     * Every task this one depends on, transitively, by invocation id.
     *
     * For a task whose job is to say something about the run below it — collecting test
     * results, checking that everything expected actually reported. The ids are the keys of
     * [ProviderResolution.producedOutputs], so a task can pair what it expected with what
     * was produced, and tell "produced nothing" apart from "was never asked to run".
     */
    val dependencyTasks: Map<String, Task<*, *>> = emptyMap(),
    /** Scheduler-owned hooks used by service tasks. Pipeline code should use [markReady] and [emitOutput]. */
    val serviceReadySignal: (() -> Unit)? = null,
    val emittedOutputConsumer: ((String, Any?, Boolean) -> Unit)? = null,
    val progressRegistry: TaskProgressRegistry? = null
)

/** Marks a signal-based service ready. Repeated calls are intentionally harmless. */
fun ExecutionContext.markReady() {
    val signal = serviceReadySignal
        ?: throw IllegalStateException("markReady() is only available while a signal-based service is running.")
    signal()
}

/**
 * Hands back a semaphore permit before the task finishes.
 *
 * For the task that knows when its conflicting phase is over — a test run that owns a
 * shared asset directory only while it builds the bundle, say. Safe to call from a
 * process-output callback, and a no-op when the permit was never held.
 */
fun ExecutionContext.releaseSemaphore(handle: SemaphoreHandle) {
    semaphores?.release(handle)
}

fun ExecutionContext.releaseSemaphore(name: String) {
    semaphores?.release(name)
}

fun <T> ExecutionContext.emitOutput(output: Output<T>, value: T) {
    output.set(value)
    emittedOutputConsumer?.invoke(output.name, value, output.secret)
    val node = executionNode ?: task
    if (node != null) {
        observer?.onEvent(ExecutionEvent.TaskOutputProduced(node, output.name, value.toString(), output.secret))
    }
}

sealed interface ExecutionResult<out O : OutputSet> {
    val outputs: O

    data class Success<O : OutputSet>(override val outputs: O) : ExecutionResult<O>
    data class UpToDate<O : OutputSet>(override val outputs: O) : ExecutionResult<O>
    data class Failure<O : OutputSet>(
        val error: Throwable,
        val exitCode: Int? = null,
        override val outputs: O
    ) : ExecutionResult<O>
}

abstract class ExecSpec {
    var workingDir: String? = null
    var requiresElevation: Boolean = false
    val environment = mutableMapOf<String, String>()
    var onStdoutLine: ((String) -> Unit)? = null
    var onStderrLine: ((String) -> Unit)? = null

    abstract fun buildCommandLine(): String

    fun environment(key: String, value: String) {
        environment[key] = value
    }
}

class BashSpec : ExecSpec() {
    var command: String? = null
    val args = mutableListOf<String>()

    fun command(executable: String) {
        this.command = executable
    }

    fun args(vararg arguments: String) {
        this.args.addAll(arguments)
    }

    fun args(arguments: Iterable<String>) {
        this.args.addAll(arguments)
    }

    override fun buildCommandLine(): String {
        val exe = command ?: throw IllegalStateException("Command executable not specified in BashSpec")
        val quoted = if (isWindows()) args.map(::quoteForCmd) else args.map(::quoteForPosix)
        return if (quoted.isEmpty()) exe else "$exe ${quoted.joinToString(" ")}"
    }

    private fun isWindows(): Boolean =
        System.getProperty("os.name").lowercase().contains("win")

    private fun quoteForPosix(arg: String): String {
        val hasSpecial = arg.any { c -> c in " \t\n|&;()<>*?[]$\"'\\!{}^~" }
        return if (hasSpecial) "'${arg.replace("'", "'\\''")}'" else arg
    }

    /**
     * cmd.exe quoting. Wraps arguments that would otherwise be split or interpreted by the
     * shell. Embedded double quotes are backslash-escaped, which cmd passes through to the
     * child; this is enough for paths and URLs but is not a full cmd parser, so callers that
     * need shell operators must still build the whole command themselves.
     */
    private fun quoteForCmd(arg: String): String {
        val hasSpecial = arg.any { c -> c in " \t\n|&;()<>^\"%!" }
        return if (hasSpecial) "\"${arg.replace("\"", "\\\"")}\"" else arg
    }
}

suspend fun ExecutionContext.executeSpec(spec: ExecSpec): ExecutionResult<NoOutputs> {
    val mergedEnv = this.environment + spec.environment
    val resolvedWorkingDir = spec.workingDir ?: this.projectDir.toString()

    val cmdLine = spec.buildCommandLine()

    if (this.dryRun) {
        org.slf4j.LoggerFactory.getLogger("ExecSpec").info("[DRY-RUN] Executing: {}", cmdLine)
        return ExecutionResult.Success(NoOutputs())
    }

    val exitCode = this.executionEnvironment?.execute(
        cmdLine,
        resolvedWorkingDir,
        mergedEnv,
        spec.requiresElevation,
        spec.onStdoutLine,
        spec.onStderrLine
    ) ?: -1
    if (exitCode != 0) {
        return ExecutionResult.Failure(
            RuntimeException("Command '$cmdLine' failed with exit code $exitCode"),
            exitCode,
            NoOutputs()
        )
    }

    return ExecutionResult.Success(NoOutputs())
}

suspend fun ExecutionContext.executeBash(block: BashSpec.() -> Unit): ExecutionResult<NoOutputs> {
    val spec = BashSpec().apply(block)
    return executeSpec(spec)
}

enum class ProgressStatus {
    RUNNING,
    DONE,
    FAILED,
    CANCELLED;

    val isTerminal: Boolean get() = this != RUNNING
}

data class ProgressStateSnapshot(
    val id: String,
    val label: String,
    val parentId: String? = null,
    val expected: Long? = null,
    val total: Long? = null,
    val current: Long? = null,
    val unit: String? = null,
    val phase: String? = null,
    val status: ProgressStatus = ProgressStatus.RUNNING,
    val sequence: Long = 0L,
    val startedAtMillis: Long = 0L,
    val updatedAtMillis: Long = 0L,
    val recentRatePerSecond: Double = 0.0
) {
    val effectiveDenominator: Long? get() = total ?: expected

    val isIndeterminate: Boolean get() = effectiveDenominator == null && current == null
    val isCountOnly: Boolean get() = effectiveDenominator == null && current != null
    val isDeterminate: Boolean get() = effectiveDenominator != null

    val fraction: Double? get() {
        val denom = effectiveDenominator ?: return null
        val cur = current ?: 0L
        if (denom <= 0L) return 0.0
        return (cur.toDouble() / denom.toDouble()).coerceIn(0.0, 1.0)
    }
}

interface ProgressHandle : AutoCloseable {
    val id: String
    val label: String
    val parentId: String?
    val expected: Long?
    val unit: String?
    val snapshot: ProgressStateSnapshot

    fun update(
        current: Long? = null,
        total: Long? = null,
        phase: String? = null,
        clearTotal: Boolean = false
    )

    fun createChild(
        label: String,
        id: String = label,
        expected: Long? = null,
        total: Long? = null,
        unit: String? = null
    ): ProgressHandle

    suspend fun <R> withChild(
        label: String,
        id: String = label,
        expected: Long? = null,
        total: Long? = null,
        unit: String? = null,
        block: suspend (ProgressHandle) -> R
    ): R

    suspend fun <R> withProgress(
        label: String,
        id: String = label,
        expected: Long? = null,
        total: Long? = null,
        unit: String? = null,
        block: suspend (ProgressHandle) -> R
    ): R = withChild(label, id, expected, total, unit, block)

    fun close(status: ProgressStatus = ProgressStatus.DONE)

    override fun close() {
        close(ProgressStatus.DONE)
    }
}

private const val MAX_PROGRESS_STATES = 500
private const val MAX_TEXT_LENGTH = 256
private const val MAX_ID_LENGTH = 128
private const val MAX_UNIT_LENGTH = 64

private fun validateProgressText(text: String, field: String, maxLen: Int) {
    require(text.isNotBlank()) { "$field must not be blank" }
    require(text.length <= maxLen) { "$field length (${text.length}) exceeds maximum allowed length of $maxLen" }
    require(text.none { it.isISOControl() }) { "$field must not contain control characters" }
}

private fun validateOptionalProgressText(text: String?, field: String, maxLen: Int) {
    if (text == null) return
    require(text.length <= maxLen) { "$field length (${text.length}) exceeds maximum allowed length of $maxLen" }
    require(text.none { it.isISOControl() }) { "$field must not contain control characters" }
}

class ProgressStateEntry(
    val id: String,
    val label: String,
    val parentId: String?,
    val expected: Long?,
    val unit: String?,
    var total: Long?,
    var current: Long?,
    var phase: String?,
    var status: ProgressStatus = ProgressStatus.RUNNING,
    var sequence: Long = 1L
) {
    val startedAtMillis: Long = System.currentTimeMillis()
    var updatedAtMillis: Long = startedAtMillis
    var recentRatePerSecond: Double = 0.0
    val rateSamples = ArrayDeque<Pair<Long, Long>>()
    val lock = Any()
    val children = CopyOnWriteArrayList<String>()

    fun snapshotInternal(): ProgressStateSnapshot = ProgressStateSnapshot(
        id = id,
        label = label,
        parentId = parentId,
        expected = expected,
        total = total,
        current = current,
        unit = unit,
        phase = phase,
        status = status,
        sequence = sequence,
        startedAtMillis = startedAtMillis,
        updatedAtMillis = updatedAtMillis,
        recentRatePerSecond = recentRatePerSecond
    )
}

class TaskProgressRegistry(
    val node: Node,
    val invocationId: String,
    val observer: ExecutionObserver?
) {
    private val lock = Any()
    private val entries = ConcurrentHashMap<String, ProgressStateEntry>()
    private val rootIds = CopyOnWriteArrayList<String>()
    var isClosed = false
        private set

    fun register(
        label: String,
        id: String,
        parentId: String?,
        expected: Long?,
        total: Long?,
        unit: String?
    ): ProgressHandle {
        validateProgressText(id, "Progress id", MAX_ID_LENGTH)
        validateProgressText(label, "Progress label", MAX_TEXT_LENGTH)
        validateOptionalProgressText(unit, "Progress unit", MAX_UNIT_LENGTH)
        expected?.let { require(it > 0) { "expected must be positive, was $it" } }
        total?.let { require(it > 0) { "total must be positive, was $it" } }

        val (entry, snapshot) = synchronized(lock) {
            check(!isClosed) { "Cannot register progress on closed invocation '$invocationId'" }
            check(entries.size < MAX_PROGRESS_STATES) { "Exceeded maximum progress states limit of $MAX_PROGRESS_STATES" }
            if (entries.containsKey(id)) {
                throw IllegalArgumentException("Progress state with id '$id' already exists in invocation '$invocationId'")
            }

            if (parentId != null) {
                val parent = entries[parentId]
                    ?: throw IllegalArgumentException("Parent progress state '$parentId' not found in invocation '$invocationId'")
                synchronized(parent.lock) {
                    check(!parent.status.isTerminal) { "Cannot create child under closed parent '$parentId'" }
                }
                parent.children.add(id)
            } else {
                rootIds.add(id)
            }

            val newEntry = ProgressStateEntry(
                id = id,
                label = label,
                parentId = parentId,
                expected = expected,
                unit = unit,
                total = total,
                current = null,
                phase = null,
                status = ProgressStatus.RUNNING,
                sequence = 1L
            )
            entries[id] = newEntry
            newEntry to newEntry.snapshotInternal()
        }

        synchronized(entry.lock) {
            emit(entry, snapshot)
        }
        return ProgressHandleImpl(entry)
    }

    private fun emit(entry: ProgressStateEntry, snapshot: ProgressStateSnapshot) {
        observer?.onEvent(
            ExecutionEvent.TaskProgress(
                task = node,
                invocationId = invocationId,
                stateId = entry.id,
                parentId = entry.parentId,
                snapshot = snapshot,
                status = snapshot.status
            )
        )
    }

    private inner class ProgressHandleImpl(private val entry: ProgressStateEntry) : ProgressHandle {
        override val id: String get() = entry.id
        override val label: String get() = entry.label
        override val parentId: String? get() = entry.parentId
        override val expected: Long? get() = entry.expected
        override val unit: String? get() = entry.unit
        override val snapshot: ProgressStateSnapshot get() = synchronized(entry.lock) { entry.snapshotInternal() }

        override fun update(
            current: Long?,
            total: Long?,
            phase: String?,
            clearTotal: Boolean
        ) {
            check(!isClosed) { "Cannot update progress on closed invocation '$invocationId'" }
            current?.let { require(it >= 0) { "current must be non-negative, was $it" } }
            total?.let { require(it > 0) { "total must be positive, was $it" } }
            validateOptionalProgressText(phase, "Progress phase", MAX_TEXT_LENGTH)

            synchronized(entry.lock) {
                check(!entry.status.isTerminal) { "Cannot update progress state '$id' after reaching terminal status ${entry.status}" }
                if (current != null) entry.current = current
                if (clearTotal) {
                    entry.total = null
                } else if (total != null) {
                    entry.total = total
                }
                if (phase != null) entry.phase = phase
                val now = System.currentTimeMillis()
                entry.updatedAtMillis = now
                if (current != null) {
                    if (entry.rateSamples.isEmpty() || entry.rateSamples.last().second != current) {
                        entry.rateSamples.addLast(now to current)
                    }
                    while (entry.rateSamples.size > 1 && entry.rateSamples[1].first <= now - 5_000L) {
                        entry.rateSamples.removeFirst()
                    }
                    val first = entry.rateSamples.first()
                    val seconds = (now - first.first) / 1000.0
                    entry.recentRatePerSecond = if (seconds > 0 && current > first.second) (current - first.second) / seconds else 0.0
                }
                entry.sequence++
                val snapshot = entry.snapshotInternal()
                emit(entry, snapshot)
            }
        }

        override fun createChild(
            label: String,
            id: String,
            expected: Long?,
            total: Long?,
            unit: String?
        ): ProgressHandle = register(label, id, parentId = entry.id, expected = expected, total = total, unit = unit)

        override suspend fun <R> withChild(
            label: String,
            id: String,
            expected: Long?,
            total: Long?,
            unit: String?,
            block: suspend (ProgressHandle) -> R
        ): R {
            val child = createChild(label, id, expected, total, unit)
            return try {
                val result = block(child)
                child.close(ProgressStatus.DONE)
                result
            } catch (c: CancellationException) {
                child.close(ProgressStatus.CANCELLED)
                throw c
            } catch (t: Throwable) {
                child.close(ProgressStatus.FAILED)
                throw t
            }
        }

        override fun close(status: ProgressStatus) {
            closeSubtree(entry.id, status)
        }
    }

    fun closeSubtree(stateId: String, status: ProgressStatus) {
        val entry = entries[stateId] ?: return
        for (childId in entry.children.asReversed()) {
            closeSubtree(childId, if (status == ProgressStatus.DONE) ProgressStatus.DONE else ProgressStatus.CANCELLED)
        }
        synchronized(entry.lock) {
            if (!entry.status.isTerminal) {
                entry.status = status
                entry.updatedAtMillis = System.currentTimeMillis()
                entry.sequence++
                val terminalSnapshot = entry.snapshotInternal()
                emit(entry, terminalSnapshot)
            }
        }
    }

    fun closeAllRemaining(status: ProgressStatus) {
        val rootsToClose = synchronized(lock) {
            isClosed = true
            rootIds.asReversed().toList()
        }
        for (rootId in rootsToClose) {
            closeSubtree(rootId, status)
        }
    }

    fun snapshot(stateId: String): ProgressStateSnapshot? = entries[stateId]?.let {
        synchronized(it.lock) { it.snapshotInternal() }
    }

    fun allSnapshots(): Map<String, ProgressStateSnapshot> = entries.mapValues { (_, entry) ->
        synchronized(entry.lock) { entry.snapshotInternal() }
    }
}

fun ExecutionContext.createProgress(
    label: String? = null,
    id: String? = null,
    expected: Long? = null,
    total: Long? = null,
    unit: String? = null
): ProgressHandle {
    val registry = progressRegistry ?: (variables.computeIfAbsent("__progress_registry__") {
        val node = executionNode ?: task ?: Group(invocationId ?: "standalone")
        TaskProgressRegistry(node, invocationId ?: node.name, observer)
    } as TaskProgressRegistry)

    val isDefaultRoot = (id == null || id == "root") && (label == null || label == (executionNode?.name ?: task?.name))
    val resolvedExpected = expected ?: if (isDefaultRoot) task?.progressSpec?.expected else null
    val resolvedUnit = unit ?: if (isDefaultRoot) task?.progressSpec?.unit else null
    val resolvedLabel = label ?: executionNode?.name ?: task?.name ?: "progress"
    val resolvedId = id ?: if (isDefaultRoot) "root" else resolvedLabel

    return registry.register(
        label = resolvedLabel,
        id = resolvedId,
        parentId = null,
        expected = resolvedExpected,
        total = total,
        unit = resolvedUnit
    )
}

suspend fun <R> ExecutionContext.withProgress(
    label: String? = null,
    id: String? = null,
    expected: Long? = null,
    total: Long? = null,
    unit: String? = null,
    block: suspend (ProgressHandle) -> R
): R {
    val handle = createProgress(label, id, expected, total, unit)
    return try {
        val result = block(handle)
        handle.close(ProgressStatus.DONE)
        result
    } catch (c: CancellationException) {
        handle.close(ProgressStatus.CANCELLED)
        throw c
    } catch (t: Throwable) {
        handle.close(ProgressStatus.FAILED)
        throw t
    }
}
