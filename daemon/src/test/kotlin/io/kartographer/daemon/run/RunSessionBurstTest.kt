package io.kartographer.daemon.run

import io.kartographer.daemon.project.ProjectCache
import io.kartographer.daemon.proto.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class RunSessionBurstTest {

    @Test
    fun `coalesces rapid progress bursts against stalled consumer preserving create and terminal`(@TempDir dir: File) = runBlocking {
        val script = File(dir, "karto.kts")
        script.writeText("""
            import io.kartographer.testing.ScriptedTask
            task<ScriptedTask>("burst_task") {
                action { ctx ->
                    ctx.withProgress("Fast Processing", id = "fast", expected = 1000L) { bar ->
                        for (i in 1..1000) {
                            bar.update(current = i.toLong())
                        }
                    }
                }
            }
        """.trimIndent())

        val cache = ProjectCache()
        cache.use(dir, null) { project ->
            val start = runStart {
                taskName = "burst_task"
                context = projectContext {
                    projectDir = dir.absolutePath
                }
            }
            val outbound = Channel<RunServerMessage>(16)
            val session = RunSession(project, start, outbound)

            // Consumer is initially stalled: we launch execution in background without draining
            val sessionJob = launch { session.execute() }

            // Allow the task's rapid loop to run while consumer is stalled
            delay(100)

            // Now consumer wakes up and drains outbound
            val received = mutableListOf<RunServerMessage>()
            val drainJob = launch {
                for (msg in outbound) {
                    received.add(msg)
                }
            }

            sessionJob.join()
            // Drain remaining messages handed to outbound
            delay(50)
            drainJob.cancel()

            val progressMessages = received.filter { it.hasTaskProgress() }.map { it.taskProgress }
            assertTrue(progressMessages.isNotEmpty(), "Must receive progress messages")

            // Burst suppression check: 1000 iterations must NOT produce 1000 messages
            assertTrue(
                progressMessages.size < 50,
                "Expected coalesced progress messages to be well under 50, but got ${progressMessages.size}"
            )

            // Creation preserved
            val first = progressMessages.first()
            assertEquals("fast", first.stateId)
            assertEquals(1L, first.snapshot.sequence)
            assertEquals(ProgressStatusProto.PROGRESS_RUNNING, first.status)

            // Terminal preserved with final count
            val last = progressMessages.last()
            assertEquals("fast", last.stateId)
            assertEquals(ProgressStatusProto.PROGRESS_DONE, last.status)
            assertEquals(1000L, last.snapshot.current)
            assertEquals(1000L, last.snapshot.expected)

            // Lifecycle events preserved
            assertTrue(received.any { it.hasPipelineStarted() }, "PipelineStarted must be preserved")
            assertTrue(received.any { it.hasTaskStarted() }, "TaskStarted must be preserved")
            assertTrue(received.any { it.hasTaskCompleted() }, "TaskCompleted must be preserved")
            assertTrue(received.any { it.hasPipelineCompleted() }, "PipelineCompleted must be preserved")
        }
    }

    @Test
    fun `backpressures critical path under stalled consumer across many states and delivers all lossless`(@TempDir dir: File) = runBlocking {
        val script = File(dir, "karto.kts")
        script.writeText("""
            import io.kartographer.testing.ScriptedTask
            val t1 = task<ScriptedTask>("task_1") {
                action { ctx ->
                    for (i in 1..50) {
                        ctx.withProgress("T1 State " + i, id = "t1-s" + i, expected = 10L) { bar ->
                            bar.update(current = 10L)
                        }
                    }
                }
            }
            task<ScriptedTask>("task_2") {
                dependsOn(t1)
                action { ctx ->
                    for (i in 1..50) {
                        ctx.withProgress("T2 State " + i, id = "t2-s" + i, expected = 10L) { bar ->
                            bar.update(current = 10L)
                        }
                    }
                }
            }
        """.trimIndent())

        val cache = ProjectCache()
        cache.use(dir, null) { project ->
            val start = runStart {
                taskName = "task_2"
                context = projectContext {
                    projectDir = dir.absolutePath
                }
            }
            // Small buffer capacity forces backpressure on critical events
            val outbound = Channel<RunServerMessage>(8)
            val session = RunSession(project, start, outbound)

            // Consumer is initially stalled: we start execution in background without draining
            val sessionJob = launch { session.execute() }

            // Allow tasks to run until buffers fill up and backpressure halts progress
            delay(150)

            // Because outbound (8) and criticalEvents (64) are bounded, 100 states (200 critical events)
            // cannot all complete while consumer is stalled. Execution must be paused under backpressure.
            assertFalse(sessionJob.isCompleted, "Execution must be paused under backpressure while consumer is stalled")

            // Now consumer resumes and drains outbound
            val received = mutableListOf<RunServerMessage>()
            val drainJob = launch {
                for (msg in outbound) {
                    received.add(msg)
                }
            }

            // Once consumer drains, execution can finish
            sessionJob.join()
            delay(50)
            drainJob.cancel()

            val progressMessages = received.filter { it.hasTaskProgress() }.map { it.taskProgress }
            val creations = progressMessages.filter { it.snapshot.sequence == 1L }
            val terminals = progressMessages.filter { it.status == ProgressStatusProto.PROGRESS_DONE }

            // Every one of the 100 states (50 in task_1, 50 in task_2) must have creation and terminal events
            assertEquals(100, creations.size, "All 100 states must have creation events delivered")
            assertEquals(100, terminals.size, "All 100 states must have terminal events delivered")

            // Verify unique state IDs survived across both invocations
            val t1Creations = creations.filter { it.task == "task_1" }
            val t2Creations = creations.filter { it.task == "task_2" }
            assertEquals(50, t1Creations.size)
            assertEquals(50, t2Creations.size)

            val t1Terminals = terminals.filter { it.task == "task_1" }
            val t2Terminals = terminals.filter { it.task == "task_2" }
            assertEquals(50, t1Terminals.size)
            assertEquals(50, t2Terminals.size)

            // Verify task lifecycle events for both tasks
            val taskStartedNames = received.filter { it.hasTaskStarted() }.map { it.taskStarted.task }
            val taskCompletedNames = received.filter { it.hasTaskCompleted() }.map { it.taskCompleted.task }
            assertTrue(taskStartedNames.contains("task_1"))
            assertTrue(taskStartedNames.contains("task_2"))
            assertTrue(taskCompletedNames.contains("task_1"))
            assertTrue(taskCompletedNames.contains("task_2"))
            assertTrue(received.any { it.hasPipelineCompleted() })
        }
    }

    @Test
    fun `cancels cleanly when channels are full without a consumer`(@TempDir dir: File) = runBlocking {
        val script = File(dir, "karto.kts")
        script.writeText("""
            import io.kartographer.testing.ScriptedTask
            task<ScriptedTask>("cancellation_task") {
                action { ctx ->
                    for (i in 1..200) {
                        ctx.withProgress("State " + i, id = "s" + i, expected = 10L) { bar ->
                            bar.update(current = 10L)
                        }
                    }
                }
            }
        """.trimIndent())

        val cache = ProjectCache()
        cache.use(dir, null) { project ->
            val start = runStart {
                taskName = "cancellation_task"
                context = projectContext {
                    projectDir = dir.absolutePath
                }
            }
            val outbound = Channel<RunServerMessage>(8)
            val session = RunSession(project, start, outbound)

            // Start execution with NO consumer reading from outbound
            val sessionJob = launch { session.execute() }

            // Allow tasks to run until buffers fill and producer is backpressured
            delay(150)

            // Confirm producer is paused under backpressure
            assertTrue(sessionJob.isActive, "Session job must be active and backpressured")

            // Cancel the session and job as happens when client disconnects/cancels
            session.cancel("client disconnected")
            sessionJob.cancel()

            // Assert prompt completion WITHOUT any consumer ever reading from outbound
            kotlinx.coroutines.withTimeout(2000) {
                sessionJob.join()
            }

            assertTrue(sessionJob.isCompleted, "Session job must complete promptly upon cancellation")
            assertTrue(sessionJob.isCancelled, "Session job must be marked cancelled")
        }
    }
}
