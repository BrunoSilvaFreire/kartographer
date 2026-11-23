package io.kartographer

import io.kartographer.core.model.*
import io.kartographer.core.scheduler.ConcurrentScheduler
import io.kartographer.dsl.task
import io.kartographer.dsl.TaskRegistry
import io.kartographer.testing.ScriptedTask
import kotlinx.coroutines.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Paths

class TaskProgressTest {

    @BeforeEach
    fun setup() {
        TaskRegistry.clear()
    }

    private fun testContext(
        observer: ExecutionObserver? = null,
        invocationId: String = "test-invocation"
    ): ExecutionContext {
        val dummyTask = object : Task<NoInputs, NoOutputs>("dummy") {
            override suspend fun buildInputs(context: ExecutionContext) = NoInputs()
            override fun buildOutputs() = NoOutputs()
            override suspend fun execute(context: ExecutionContext, inputSet: NoInputs) = ExecutionResult.Success(NoOutputs())
        }
        return ExecutionContext(
            projectDir = Paths.get("").toAbsolutePath(),
            worker = Worker(WorkerId("test-worker")),
            observer = observer,
            task = dummyTask,
            executionNode = dummyTask,
            invocationId = invocationId
        )
    }

    @Test
    fun testScopeExitOnSuccess() = runBlocking {
        val events = mutableListOf<ExecutionEvent.TaskProgress>()
        val observer = object : ExecutionObserver {
            override fun onEvent(event: ExecutionEvent) {
                if (event is ExecutionEvent.TaskProgress) events.add(event)
            }
        }
        val context = testContext(observer)

        val result = context.withProgress("Root Task", id = "root", expected = 100L) { root ->
            root.update(current = 50L)
            assertEquals(50L, root.snapshot.current)
            assertEquals(100L, root.snapshot.expected)
            "success-result"
        }

        assertEquals("success-result", result)
        // Check event transitions: created (RUNNING), updated (RUNNING, current=50), completed (DONE)
        assertTrue(events.size >= 3)
        assertEquals(ProgressStatus.RUNNING, events.first().status)
        val finalEvent = events.last()
        assertEquals(ProgressStatus.DONE, finalEvent.status)
        assertEquals("root", finalEvent.stateId)
        // DONE does not invent 100% when current is below total:
        assertEquals(50L, finalEvent.snapshot.current)
        assertEquals(100L, finalEvent.snapshot.expected)
    }

    @Test
    fun testScopeExitOnFailure() = runBlocking {
        val events = mutableListOf<ExecutionEvent.TaskProgress>()
        val observer = object : ExecutionObserver {
            override fun onEvent(event: ExecutionEvent) {
                if (event is ExecutionEvent.TaskProgress) events.add(event)
            }
        }
        val context = testContext(observer)

        val thrown = assertThrows<IllegalStateException> {
            runBlocking {
                context.withProgress("Failing Task", id = "fail-root") { root ->
                    root.update(current = 10L)
                    throw IllegalStateException("Task internal crash")
                }
            }
        }

        assertEquals("Task internal crash", thrown.message)
        val finalEvent = events.last()
        assertEquals(ProgressStatus.FAILED, finalEvent.status)
        assertEquals("fail-root", finalEvent.stateId)
        assertEquals(10L, finalEvent.snapshot.current)
    }

    @Test
    fun testScopeExitOnCancellation() = runBlocking {
        val events = mutableListOf<ExecutionEvent.TaskProgress>()
        val observer = object : ExecutionObserver {
            override fun onEvent(event: ExecutionEvent) {
                if (event is ExecutionEvent.TaskProgress) events.add(event)
            }
        }
        val context = testContext(observer)

        val job = launch {
            context.withProgress("Cancellable Task", id = "cancel-root") { root ->
                root.update(current = 25L)
                awaitCancellation()
            }
        }
        delay(50)
        job.cancelAndJoin()

        val finalEvent = events.last()
        assertEquals(ProgressStatus.CANCELLED, finalEvent.status)
        assertEquals("cancel-root", finalEvent.stateId)
        assertEquals(25L, finalEvent.snapshot.current)
    }

    @Test
    fun testDynamicChildAndSiblingCreationAndOrder() = runBlocking {
        val events = mutableListOf<ExecutionEvent.TaskProgress>()
        val observer = object : ExecutionObserver {
            override fun onEvent(event: ExecutionEvent) {
                if (event is ExecutionEvent.TaskProgress) events.add(event)
            }
        }
        val context = testContext(observer)

        context.withProgress("Root", id = "root") { root ->
            root.withChild("Child 1", id = "child1", expected = 10L) { c1 ->
                c1.withChild("Grandchild 1", id = "gc1", expected = 5L) { gc1 ->
                    gc1.update(current = 5L)
                }
            }
            root.withChild("Child 2", id = "child2", expected = 20L) { c2 ->
                c2.update(current = 10L)
            }
        }

        val completedEvents = events.filter { it.status == ProgressStatus.DONE }
        val completedIds = completedEvents.map { it.stateId }
        // Child-before-parent order: gc1 before child1, child1 before root, child2 before root
        val gc1Idx = completedIds.indexOf("gc1")
        val c1Idx = completedIds.indexOf("child1")
        val c2Idx = completedIds.indexOf("child2")
        val rootIdx = completedIds.indexOf("root")

        assertTrue(gc1Idx != -1 && c1Idx != -1 && c2Idx != -1 && rootIdx != -1)
        assertTrue(gc1Idx < c1Idx, "gc1 must complete before child1")
        assertTrue(c1Idx < rootIdx, "child1 must complete before root")
        assertTrue(c2Idx < rootIdx, "child2 must complete before root")
    }

    @Test
    fun testChildCannotOutliveParent() = runBlocking {
        val context = testContext()
        var leakedHandle: ProgressHandle? = null

        context.withProgress("Root", id = "root") { root ->
            leakedHandle = root
        }

        assertNotNull(leakedHandle)
        // Creating child under closed parent must fail
        assertThrows<IllegalStateException> {
            leakedHandle!!.createChild("Orphan", id = "orphan")
        }
    }

    @Test
    fun testDuplicateIdValidation() = runBlocking {
        val context = testContext()

        assertThrows<IllegalArgumentException> {
            runBlocking {
                context.withProgress("First", id = "same-id") { root ->
                    root.withChild("Second", id = "same-id") {
                    }
                }
            }
        }
    }

    @Test
    fun testExpectedVersusDiscoveredTotalSeparation() = runBlocking {
        val context = testContext()

        context.withProgress("Sampling", id = "sampling", expected = 1000L) { bar ->
            assertEquals(1000L, bar.snapshot.expected)
            assertNull(bar.snapshot.total)
            assertEquals(1000L, bar.snapshot.effectiveDenominator)
            assertTrue(bar.snapshot.isDeterminate)

            // Discover actual total mid-run
            bar.update(current = 250L, total = 800L)
            assertEquals(1000L, bar.snapshot.expected)
            assertEquals(800L, bar.snapshot.total)
            assertEquals(800L, bar.snapshot.effectiveDenominator)
            assertEquals(0.3125, bar.snapshot.fraction)

            // Revise discovery
            bar.update(total = 850L)
            assertEquals(1000L, bar.snapshot.expected)
            assertEquals(850L, bar.snapshot.total)
            assertEquals(850L, bar.snapshot.effectiveDenominator)

            // Clear discovered total, falls back to expected
            bar.update(clearTotal = true)
            assertEquals(1000L, bar.snapshot.expected)
            assertNull(bar.snapshot.total)
            assertEquals(1000L, bar.snapshot.effectiveDenominator)
        }
    }

    @Test
    fun testLateUpdateBehavior() = runBlocking {
        val context = testContext()
        var handle: ProgressHandle? = null

        context.withProgress("Task", id = "task") { bar ->
            handle = bar
            bar.update(current = 10L)
        }

        assertNotNull(handle)
        // Scope exited; handle is now terminal. Late update must throw IllegalStateException
        val error = assertThrows<IllegalStateException> {
            handle!!.update(current = 20L)
        }
        assertTrue(error.message!!.contains("terminal status") || error.message!!.contains("closed"))
        assertEquals(10L, handle!!.snapshot.current)
    }

    @Test
    fun testInvocationIdentityIsolation() = runBlocking {
        val events1 = mutableListOf<ExecutionEvent.TaskProgress>()
        val events2 = mutableListOf<ExecutionEvent.TaskProgress>()

        val ctx1 = testContext(object : ExecutionObserver {
            override fun onEvent(event: ExecutionEvent) {
                if (event is ExecutionEvent.TaskProgress) events1.add(event)
            }
        }, invocationId = "inv-1")

        val ctx2 = testContext(object : ExecutionObserver {
            override fun onEvent(event: ExecutionEvent) {
                if (event is ExecutionEvent.TaskProgress) events2.add(event)
            }
        }, invocationId = "inv-2")

        ctx1.withProgress("Task A", id = "shared-id") { bar ->
            bar.update(current = 10L)
        }
        ctx2.withProgress("Task A", id = "shared-id") { bar ->
            bar.update(current = 20L)
        }

        assertEquals(listOf("inv-1"), events1.map { it.invocationId }.distinct())
        assertEquals(listOf("inv-2"), events2.map { it.invocationId }.distinct())
        assertEquals(10L, events1.last().snapshot.current)
        assertEquals(20L, events2.last().snapshot.current)
    }

    @Test
    fun testConcurrentAtomicUpdates() = runBlocking {
        val context = testContext()

        context.withProgress("Concurrent Root", id = "conc-root") { root ->
            val nWorkers = 10
            val updatesPerWorker = 50
            coroutineScope {
                repeat(nWorkers) { workerId ->
                    launch(Dispatchers.Default) {
                        root.withChild("Worker $workerId", id = "worker-$workerId", expected = updatesPerWorker.toLong()) { child ->
                            repeat(updatesPerWorker) { step ->
                                child.update(current = (step + 1).toLong())
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun testTextValidationAndNumericBounds() = runBlocking {
        val context = testContext()

        // Blank id
        assertThrows<IllegalArgumentException> {
            runBlocking { context.withProgress("Label", id = "   ") {} }
        }
        // Control chars in id
        assertThrows<IllegalArgumentException> {
            runBlocking { context.withProgress("Label", id = "foo\nbar") {} }
        }
        // Control chars in label
        assertThrows<IllegalArgumentException> {
            runBlocking { context.withProgress("Label\u0000", id = "id1") {} }
        }
        // Non-positive expected
        assertThrows<IllegalArgumentException> {
            runBlocking { context.withProgress("Label", id = "id2", expected = 0L) {} }
        }
        assertThrows<IllegalArgumentException> {
            runBlocking { context.withProgress("Label", id = "id3", expected = -5L) {} }
        }
        // Negative current
        assertThrows<IllegalArgumentException> {
            runBlocking {
                context.withProgress("Label", id = "id4") { bar ->
                    bar.update(current = -1L)
                }
            }
        }
    }

    @Test
    fun testFractionClampingAndIndeterminate() = runBlocking {
        val context = testContext()

        context.withProgress("Indeterminate", id = "indet") { bar ->
            assertTrue(bar.snapshot.isIndeterminate)
            assertFalse(bar.snapshot.isCountOnly)
            assertFalse(bar.snapshot.isDeterminate)
            assertNull(bar.snapshot.fraction)

            bar.update(current = 50L)
            assertFalse(bar.snapshot.isIndeterminate)
            assertTrue(bar.snapshot.isCountOnly)
            assertFalse(bar.snapshot.isDeterminate)
            assertNull(bar.snapshot.fraction)

            // Over-counting clamps fraction to 1.0 while preserving raw count
            bar.update(total = 40L)
            assertTrue(bar.snapshot.isDeterminate)
            assertEquals(1.0, bar.snapshot.fraction)
            assertEquals(50L, bar.snapshot.current)
            assertEquals(40L, bar.snapshot.total)
        }
    }

    @Test
    fun testTaskProgressDeclarationAndNoCapabilityPreservation() = runBlocking {
        var ranWithProgress = false
        var observedExpected: Long? = null

        val pTask = task<ScriptedTask>("ProgressTask") {
            progress {
                expected = 42L
                unit = "files"
            }
            action { ctx ->
                ranWithProgress = true
                ctx.withProgress { bar ->
                    observedExpected = bar.snapshot.expected
                    bar.update(current = 42L)
                }
            }
        }

        var ranPlain = false
        val plainTask = task<ScriptedTask>("PlainTask") {
            action {
                ranPlain = true
            }
        }

        val allNodes = mapOf(pTask.id to pTask, plainTask.id to plainTask)
        val scheduler = ConcurrentScheduler(allNodes)
        val context = testContext()

        val pResult = scheduler.execute(pTask, context, { true })
        assertTrue(pResult is ExecutionResult.Success)
        assertTrue(ranWithProgress)
        assertEquals(42L, observedExpected)

        val plainResult = scheduler.execute(plainTask, context, { true })
        assertTrue(plainResult is ExecutionResult.Success)
        assertTrue(ranPlain)
    }

    @Test
    fun testEmissionsSerializedUnderConcurrentUpdateAndClose() = runBlocking {
        val emittedEvents = java.util.Collections.synchronizedList(mutableListOf<ExecutionEvent.TaskProgress>())
        val observer = object : ExecutionObserver {
            override fun onEvent(event: ExecutionEvent) {
                if (event is ExecutionEvent.TaskProgress) {
                    emittedEvents.add(event)
                }
            }
        }
        val context = testContext(observer)
        val handle = context.createProgress("Concurrent", id = "conc", expected = 1000)

        val updater = async(Dispatchers.Default) {
            for (i in 1..500) {
                try {
                    handle.update(current = i.toLong())
                } catch (_: IllegalStateException) {
                    // Terminal reached
                    break
                }
            }
        }

        val closer = async(Dispatchers.Default) {
            delay(5)
            handle.close(ProgressStatus.DONE)
        }

        updater.await()
        closer.await()

        assertTrue(emittedEvents.isNotEmpty())
        var lastSeq = 0L
        var terminalSeen = false
        for (event in emittedEvents) {
            val seq = event.snapshot.sequence
            assertTrue(seq > lastSeq, "Sequences must be strictly increasing: expected > $lastSeq but got $seq")
            lastSeq = seq

            if (terminalSeen) {
                fail<Unit>("No event should be emitted after terminal event, but got seq=$seq status=${event.status}")
            }
            if (event.status.isTerminal) {
                terminalSeen = true
            }
        }
        assertTrue(terminalSeen, "Terminal event must have been emitted")
    }
}
