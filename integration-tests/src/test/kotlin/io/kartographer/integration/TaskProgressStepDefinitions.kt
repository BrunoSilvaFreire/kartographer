package io.kartographer.integration

import io.cucumber.java.en.Given
import io.cucumber.java.en.When
import io.cucumber.java.en.Then
import io.kartographer.core.model.*
import io.kartographer.core.scheduler.ConcurrentScheduler
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TaskProgressStepDefinitions {
    private val tasks = mutableMapOf<TaskId, Node>()
    private val progressEvents = mutableListOf<ExecutionEvent.TaskProgress>()
    private val startedTasks = mutableListOf<String>()
    private var executionResult: ExecutionResult<*>? = null
    private var lateUpdateRejected = false
    private var runCancelled = false
    private var workerStarted: CompletableDeferred<Unit>? = null

    private val observer = object : ExecutionObserver {
        override fun onEvent(event: ExecutionEvent) {
            when (event) {
                is ExecutionEvent.TaskProgress -> progressEvents.add(event)
                is ExecutionEvent.TaskStarted -> startedTasks.add(event.task.name)
                else -> Unit
            }
        }
    }

    private inner class ProgressTask(
        name: String,
        declaredExpected: Long? = null,
        declaredUnit: String? = null,
        private val body: suspend (ExecutionContext) -> ExecutionResult<NoOutputs>
    ) : Task<NoInputs, NoOutputs>(name) {
        init {
            if (declaredExpected != null || declaredUnit != null) {
                progress {
                    expected = declaredExpected
                    unit = declaredUnit
                }
            }
        }

        override suspend fun buildInputs(context: ExecutionContext) = NoInputs()
        override fun buildOutputs() = NoOutputs()
        override suspend fun execute(context: ExecutionContext, inputSet: NoInputs) = body(context)
    }

    @Given("a hierarchical progress task named {string} declaring {long} {string}")
    fun given_hierarchical_progress_task(name: String, expected: Long, unit: String) {
        tasks[TaskId(name)] = ProgressTask(name, expected, unit) { context ->
            // The root picks up the task's declared expected count and unit. Children are
            // left open on purpose: the scheduler is what must close them on success.
            val root = context.createProgress()
            root.update(current = 0, phase = "scanning")

            root.createChild("Scan", id = "$name/scan").apply { update(current = 12) }
            root.createChild("Plan", id = "$name/plan")
            root.createChild("Read", id = "$name/read", expected = 200, total = 200)
                .apply { update(current = 200) }

            root.update(current = expected, phase = "done")
            ExecutionResult.Success(NoOutputs())
        }
    }

    @Given("a failing progress task named {string} declaring {long} {string}")
    fun given_failing_progress_task(name: String, expected: Long, unit: String) {
        tasks[TaskId(name)] = ProgressTask(name, expected, unit) { context ->
            val root = context.createProgress()
            root.update(current = 3, phase = "indexing")
            ExecutionResult.Failure(RuntimeException("$name failed by request"), 1, NoOutputs())
        }
    }

    @Given("a progress task named {string} that closes its scope and then updates it")
    fun given_progress_task_with_late_update(name: String) {
        tasks[TaskId(name)] = ProgressTask(name) { context ->
            val root = context.createProgress(id = name)
            root.update(current = 5)
            root.close(ProgressStatus.DONE)
            lateUpdateRejected = try {
                root.update(current = 6)
                false
            } catch (_: IllegalStateException) {
                true
            }
            ExecutionResult.Success(NoOutputs())
        }
    }

    @Given("a progress observer is recording progress events")
    fun given_progress_observer() {
        progressEvents.clear()
        startedTasks.clear()
        lateUpdateRejected = false
        runCancelled = false
    }

    @Given("a cancellable progress task named {string} declaring {long} {string}")
    fun given_cancellable_progress_task(name: String, expected: Long, unit: String) {
        val started = CompletableDeferred<Unit>()
        workerStarted = started
        tasks[TaskId(name)] = ProgressTask(name, expected, unit) { context ->
            val root = context.createProgress()
            root.update(current = 1, phase = "working")
            started.complete(Unit)
            awaitCancellation()
        }
    }

    @Given("a follower task named {string} that waits for {string}")
    fun given_follower_task(name: String, dependency: String) {
        val dependencyTask = tasks[TaskId(dependency)]
            ?: throw IllegalArgumentException("Task $dependency not found")
        tasks[TaskId(name)] = object : Task<NoInputs, NoOutputs>(name) {
            init {
                dependsOn(dependencyTask)
            }

            override suspend fun buildInputs(context: ExecutionContext) = NoInputs()
            override fun buildOutputs() = NoOutputs()
            override suspend fun execute(context: ExecutionContext, inputSet: NoInputs) =
                ExecutionResult.Success(NoOutputs())
        }
    }

    @When("we execute the progress task {string} with the progress observer")
    fun when_execute_progress_task(name: String) = runBlocking {
        val target = tasks[TaskId(name)] ?: throw IllegalArgumentException("Task $name not found")
        val context = ExecutionContext(
            projectDir = Files.createTempDirectory("karto-progress-test"),
            worker = Worker(WorkerId("test-worker")),
            observer = observer
        )
        executionResult = ConcurrentScheduler(tasks).execute(target, context, checkTopology = { true })
    }

    @When("we start the progress task {string} and cancel the run once it starts")
    fun when_start_and_cancel_progress_task(name: String) = runBlocking {
        val target = tasks[TaskId(name)] ?: throw IllegalArgumentException("Task $name not found")
        val started = workerStarted ?: throw IllegalStateException("No cancellable progress task was declared")
        val context = ExecutionContext(
            projectDir = Files.createTempDirectory("karto-progress-test"),
            worker = Worker(WorkerId("test-worker")),
            observer = observer
        )
        val scheduler = ConcurrentScheduler(tasks)
        val run = launch {
            try {
                executionResult = scheduler.execute(target, context, checkTopology = { true })
            } catch (_: CancellationException) {
                runCancelled = true
            }
        }
        started.await()
        run.cancelAndJoin()
    }

    @Then("the progress task execution should succeed")
    fun then_progress_task_succeeded() {
        assertTrue(
            executionResult is ExecutionResult.Success<*>,
            "Expected success but got $executionResult"
        )
    }

    @Then("the progress task execution should fail")
    fun then_progress_task_failed() {
        assertTrue(
            executionResult is ExecutionResult.Failure<*>,
            "Expected failure but got $executionResult"
        )
    }

    @Then("the progress run should have been cancelled")
    fun then_progress_run_cancelled() {
        assertTrue(runCancelled, "Expected the scheduled run to surface cancellation")
    }

    @Then("the task {string} should not have started")
    fun then_task_did_not_start(name: String) {
        assertFalse(name in startedTasks, "Expected '$name' not to start after cancellation; started: $startedTasks")
    }

    @Then("the progress state {string} should declare expected {long} and unit {string}")
    fun then_progress_state_declares_bounds(id: String, expected: Long, unit: String) {
        val creation = eventsFor(id).firstOrNull()
            ?: throw AssertionError("No progress event for state '$id'. Events: ${progressEvents.map { it.stateId }}")
        assertEquals(ProgressStatus.RUNNING, creation.status, "State '$id' should be created RUNNING")
        assertEquals(expected, creation.snapshot.expected, "State '$id' expected")
        assertEquals(unit, creation.snapshot.unit, "State '$id' unit")
    }

    @Then("the progress state {string} should be created as a child of {string}")
    fun then_progress_state_is_child(id: String, parentId: String) {
        val creation = eventsFor(id).firstOrNull()
            ?: throw AssertionError("No progress event for state '$id'")
        assertEquals(parentId, creation.parentId, "Parent of state '$id'")
        assertEquals(parentId, creation.snapshot.parentId, "Snapshot parent of state '$id'")
    }

    @Then("the progress state {string} should be determinate with total {long} and current {long}")
    fun then_progress_state_is_determinate(id: String, total: Long, current: Long) {
        val snapshots = eventsFor(id).map { it.snapshot }
        assertTrue(
            snapshots.any { it.isDeterminate && it.total == total && it.current == current },
            "Expected '$id' to report a determinate $current/$total, got $snapshots"
        )
    }

    @Then("the progress state {string} should be count-only with current {long}")
    fun then_progress_state_is_count_only(id: String, current: Long) {
        val snapshots = eventsFor(id).map { it.snapshot }
        assertTrue(
            snapshots.any { it.isCountOnly && it.current == current },
            "Expected '$id' to report a count-only current=$current, got $snapshots"
        )
    }

    @Then("the progress state {string} should be indeterminate")
    fun then_progress_state_is_indeterminate(id: String) {
        val snapshots = eventsFor(id).map { it.snapshot }
        assertTrue(
            snapshots.any { it.isIndeterminate },
            "Expected '$id' to report an indeterminate state, got $snapshots"
        )
    }

    @Then("the progress state {string} should end {word}")
    fun then_progress_state_ends(id: String, status: String) {
        val finalEvent = eventsFor(id).lastOrNull()
            ?: throw AssertionError("No progress event for state '$id'")
        assertEquals(ProgressStatus.valueOf(status), finalEvent.status, "Terminal status of '$id'")
    }

    @Then("the progress state {string} should have exactly one terminal event")
    fun then_progress_state_has_single_terminal_event(id: String) {
        val terminalEvents = eventsFor(id).filter { it.status.isTerminal }
        assertEquals(1, terminalEvents.size, "Terminal events for '$id': $terminalEvents")
    }

    @Then("the progress state {string} should end before {string}")
    fun then_progress_state_ends_before(first: String, second: String) {
        val firstIndex = progressEvents.indexOfFirst { it.stateId == first && it.status.isTerminal }
        val secondIndex = progressEvents.indexOfFirst { it.stateId == second && it.status.isTerminal }
        assertTrue(firstIndex >= 0, "State '$first' never reached a terminal status")
        assertTrue(secondIndex >= 0, "State '$second' never reached a terminal status")
        assertTrue(
            firstIndex < secondIndex,
            "State '$first' (event $firstIndex) should end before '$second' (event $secondIndex)"
        )
    }

    @Then("every progress state should end in a terminal status")
    fun then_every_progress_state_is_terminal() {
        assertTrue(progressEvents.isNotEmpty(), "No progress events were recorded")
        progressEvents.groupBy { it.stateId }.forEach { (stateId, events) ->
            assertTrue(
                events.last().status.isTerminal,
                "State '$stateId' was left open; last status was ${events.last().status}"
            )
        }
    }

    @Then("the sequences of every progress state should be strictly increasing")
    fun then_progress_sequences_increase() {
        assertTrue(progressEvents.isNotEmpty(), "No progress events were recorded")
        progressEvents.groupBy { it.stateId }.forEach { (stateId, events) ->
            val sequences = events.map { it.snapshot.sequence }
            sequences.zipWithNext().forEach { (previous, next) ->
                assertTrue(
                    next > previous,
                    "State '$stateId' sequences are not strictly increasing: $sequences"
                )
            }
        }
    }

    @Then("the late progress update should be rejected")
    fun then_late_progress_update_rejected() {
        assertTrue(lateUpdateRejected, "Expected a late update on a closed progress state to be rejected")
    }

    private fun eventsFor(stateId: String) = progressEvents.filter { it.stateId == stateId }
}
