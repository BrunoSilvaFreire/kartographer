package io.kartographer.daemon

import io.grpc.Status
import io.grpc.StatusException
import io.kartographer.daemon.proto.CompleteRequest
import io.kartographer.daemon.proto.DaemonInfoRequest
import io.kartographer.daemon.proto.ExecuteTaskRequest
import io.kartographer.daemon.proto.ExecuteTaskResponse
import io.kartographer.daemon.proto.RunClientMessage
import io.kartographer.daemon.proto.RunServerMessage
import io.kartographer.daemon.proto.ShutdownRequest
import io.kartographer.daemon.proto.TaskLifecycle
import io.kartographer.daemon.proto.WorkerInfoRequest
import io.kartographer.daemon.proto.completeRequest
import io.kartographer.daemon.proto.executeTaskRequest
import io.kartographer.daemon.proto.projectContext
import io.kartographer.daemon.proto.queryRunsRequest
import io.kartographer.daemon.proto.runCancel
import io.kartographer.daemon.proto.runClientMessage
import io.kartographer.daemon.proto.runStart
import io.kartographer.daemon.proto.stdinData
import io.kartographer.daemon.proto.describeProjectRequest
import io.kartographer.daemon.run.RunTracker
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class KartographerDaemonServiceTest {

    private val scriptHeader = "import io.kartographer.testing.ScriptedTask\n"

    private fun writeProject(dir: File, vararg tasks: String) {
        File(dir, "karto.kts").writeText(
            scriptHeader + tasks.joinToString("\n") { """task<ScriptedTask>("$it") { }""" }
        )
    }

    private fun contextFor(dir: File) = projectContext {
        projectDir = dir.absolutePath
        projectDirExplicit = true
    }

    private fun startMessage(dir: File, taskName: String) = runClientMessage {
        start = runStart {
            this.taskName = taskName
            context = contextFor(dir)
        }
    }

    @Test
    fun `reports worker and daemon metadata`() = runBlocking {
        KartographerDaemonService().use { service ->
            val worker = service.getWorkerInfo(WorkerInfoRequest.getDefaultInstance())
            assertEquals("daemon-worker", worker.workerId)
            assertTrue(worker.capabilitiesList.contains("local-exec"))
            assertEquals(System.getProperty("os.name"), worker.labelsMap["os"])

            val info = service.getDaemonInfo(DaemonInfoRequest.getDefaultInstance())
            assertTrue(info.pid > 0)
            assertTrue(info.uptimeMillis >= 0)
            assertEquals(0, info.activeRuns)
            assertEquals(0, info.cachedProjects)
            assertTrue(info.version.isNotBlank())
            assertFalse(service.isBusy)
        }
    }

    @Test
    fun `shutdown acknowledges before invoking the transport callback`() = runBlocking {
        val service = KartographerDaemonService()
        val latch = CountDownLatch(1)
        service.onShutdownRequested = { latch.countDown() }

        val response = service.shutdown(ShutdownRequest.getDefaultInstance())

        assertTrue(response.accepted)
        assertTrue(latch.await(5, TimeUnit.SECONDS), "shutdown callback was not invoked")
        service.close()
    }

    @Test
    fun `describes a project, completes its task names and rejects an invalid one`(@TempDir dir: File) = runBlocking {
        writeProject(dir, "assemble", "audit", "build")
        KartographerDaemonService().use { service ->
            val described = service.describeProject(
                describeProjectRequest { context = contextFor(dir) }
            )
            assertEquals(listOf("assemble", "audit", "build"), described.nodesList.map { it.name })

            val completed = service.complete(
                completeRequest {
                    context = contextFor(dir)
                    words.addAll(listOf("karto", "run", "a"))
                    cword = 2
                }
            )
            assertEquals(listOf("assemble", "audit"), completed.candidatesList)
        }
    }

    @Test
    fun `a missing pipeline maps to INVALID_ARGUMENT and completion stays silent`(@TempDir dir: File) = runBlocking {
        KartographerDaemonService().use { service ->
            val described = assertThrows(StatusException::class.java) {
                runBlocking {
                    service.describeProject(describeProjectRequest { context = contextFor(dir) })
                }
            }
            assertEquals(Status.Code.INVALID_ARGUMENT, described.status.code)

            // Completion is a shell convenience: a broken pipeline must not print a stack trace.
            val completed = service.complete(
                CompleteRequest.newBuilder().setContext(contextFor(dir)).addWords("karto").build()
            )
            assertEquals(0, completed.candidatesCount)
        }
    }

    @Test
    fun `queryRuns delegates to the run tracker`() = runBlocking {
        val tracker = RunTracker()
        tracker.onRunStarted("run-1", "/project", "build")
        val service = KartographerDaemonService(
            projects = io.kartographer.daemon.project.ProjectCache(),
            runTracker = tracker
        )
        try {
            val response = service.queryRuns(queryRunsRequest { activeOnly = true })
            assertEquals(listOf("run-1"), response.runsList.map { it.runId })
        } finally {
            service.close()
        }
    }

    @Test
    fun `runs a pipeline, forwards early and live stdin, and reports completion`(@TempDir dir: File) = runBlocking {
        File(dir, "karto.kts").writeText(
            """
            import io.kartographer.testing.ScriptedTask

            task<ScriptedTask>("interactive") {
                action { context -> context.stdinChannel!!.receive() }
            }
            """.trimIndent()
        )

        KartographerDaemonService().use { service ->
            val requests = Channel<RunClientMessage>(Channel.UNLIMITED)
            // STDIN that arrives before START is buffered and replayed once the run exists.
            requests.send(
                runClientMessage { stdinData = stdinData { data = "first\n" } }
            )
            requests.send(startMessage(dir, "interactive"))

            val messages = mutableListOf<RunServerMessage>()
            val sawStart = CompletableDeferred<Unit>()
            val secondStdin = launch {
                sawStart.await()
                requests.send(runClientMessage { stdinData = stdinData { data = "second\n" } })
            }

            withTimeout(60_000) {
                service.runPipeline(requests.consumeAsFlow()).collect { message ->
                    messages += message
                    if (message.hasTaskStarted()) sawStart.complete(Unit)
                }
            }
            secondStdin.cancel()

            assertTrue(messages.any { it.hasTaskStarted() })
            assertTrue(messages.any { it.hasPipelineCompleted() }, "run never completed: $messages")
            assertEquals(
                io.kartographer.daemon.proto.RunStatus.RUN_SUCCESS,
                messages.filter { it.hasPipelineCompleted() }.single().pipelineCompleted.status
            )
        }
    }

    @Test
    fun `a pipeline load failure is reported as a run error`(@TempDir dir: File) = runBlocking {
        KartographerDaemonService().use { service ->
            val requests = Channel<RunClientMessage>(Channel.UNLIMITED)
            requests.send(startMessage(dir, "anything"))

            val messages = withTimeout(60_000) {
                service.runPipeline(requests.consumeAsFlow()).toList()
            }

            val error = messages.filter { it.hasError() }.single().error
            assertTrue(error.message.contains("karto.kts"), error.message)
            assertEquals(1, error.exitCode)
        }
    }

    @Test
    fun `cancelling a run stops it and records the cancellation`(@TempDir dir: File) = runBlocking {
        File(dir, "karto.kts").writeText(
            """
            import io.kartographer.testing.ScriptedTask
            import kotlinx.coroutines.delay

            task<ScriptedTask>("slow") {
                action { delay(60_000) }
            }
            """.trimIndent()
        )

        val tracker = RunTracker()
        KartographerDaemonService(runTracker = tracker).use { service ->
            val requests = Channel<RunClientMessage>(Channel.UNLIMITED)
            requests.send(startMessage(dir, "slow"))

            val sawStart = CompletableDeferred<Unit>()
            val canceller = launch {
                sawStart.await()
                requests.send(runClientMessage { cancel = runCancel { } })
            }

            withTimeout(60_000) {
                service.runPipeline(requests.consumeAsFlow()).collect { message ->
                    if (message.hasTaskStarted()) sawStart.complete(Unit)
                }
            }
            canceller.cancel()

            val runs = tracker.queryRuns(queryRunsRequest { activeOnly = false })
            assertEquals("CANCELLED", runs.getRuns(0).state)
        }
    }

    @Test
    fun `a client that hangs up releases a blocked prompt`(@TempDir dir: File) = runBlocking {
        File(dir, "karto.kts").writeText(
            """
            import io.kartographer.testing.ScriptedTask

            task<ScriptedTask>("asks") {
                action { context -> context.prompter.prompt("well?") }
            }
            """.trimIndent()
        )

        KartographerDaemonService().use { service ->
            val requests = Channel<RunClientMessage>(Channel.UNLIMITED)
            requests.send(startMessage(dir, "asks"))

            withTimeout(60_000) {
                service.runPipeline(requests.consumeAsFlow()).collect { message ->
                    if (message.hasPromptRequested()) requests.close()
                }
            }
        }
    }

    @Test
    fun `a service task cannot use unary remote execution`() = runBlocking {
        KartographerDaemonService().use { service ->
            val response = service.executeTask(
                executeTaskRequest {
                    taskType = "io.kartographer.testing.ScriptedTask"
                    taskName = "svc"
                    lifecycle = TaskLifecycle.TASK_SERVICE
                    projectDir = System.getProperty("java.io.tmpdir")
                    runId = "svc-run"
                }
            )
            assertEquals(ExecuteTaskResponse.Status.FAILURE, response.status)
            assertTrue(response.errorMessage.contains("cannot use unary remote execution"))
        }
    }

    @Test
    fun `an unknown task type is reported without crashing the daemon`(@TempDir dir: File) = runBlocking {
        KartographerDaemonService().use { service ->
            val response = service.executeTask(
                request(dir, "io.example.DoesNotExist", "missing")
            )
            assertEquals(ExecuteTaskResponse.Status.FAILURE, response.status)
            assertTrue(response.errorMessage.contains("not found on the daemon"))
            cleanup(response)
        }
    }

    @Test
    fun `a task type without a String constructor is rejected clearly`(@TempDir dir: File) = runBlocking {
        KartographerDaemonService().use { service ->
            val response = service.executeTask(
                request(dir, "io.kartographer.daemon.testing.NoStringConstructorTask", "no-ctor")
            )
            assertEquals(ExecuteTaskResponse.Status.FAILURE, response.status)
            assertTrue(response.errorMessage.contains("single String argument"))
            cleanup(response)
        }
    }

    @Test
    fun `task execution success returns canonical outputs and a log path`(@TempDir dir: File) = runBlocking {
        KartographerDaemonService().use { service ->
            val response = service.executeTask(
                executeTaskRequest {
                    taskType = "io.kartographer.testing.ScriptedTask"
                    taskName = "remote-task"
                    projectDir = dir.absolutePath
                    runId = "unit-run-success"
                    inputSetJson = "{}"
                    inputFiles.add("input.txt")
                    inputDirs.add("input-dir")
                    outputFiles.add("output.txt")
                    outputDirs.add("output-dir")
                }
            )
            assertEquals(ExecuteTaskResponse.Status.SUCCESS, response.status)
            assertTrue(File(response.logPath).exists())
            assertTrue(File(response.logPath).readText().contains("Task Name: remote-task"))
            cleanup(response)
        }
    }

    @Test
    fun `task execution can report up-to-date and failures`(@TempDir dir: File) = runBlocking {
        KartographerDaemonService().use { service ->
            val upToDate = service.executeTask(
                request(dir, "io.kartographer.daemon.testing.UpToDateSampleTask", "cached")
            )
            assertEquals(ExecuteTaskResponse.Status.UP_TO_DATE, upToDate.status)
            cleanup(upToDate)

            val failed = service.executeTask(
                request(dir, "io.kartographer.daemon.testing.FailingSampleTask", "failing")
            )
            assertEquals(ExecuteTaskResponse.Status.FAILURE, failed.status)
            assertEquals(9, failed.exitCode)
            assertTrue(failed.errorMessage.contains("fixture failure"))
            cleanup(failed)
        }
    }

    @Test
    fun `a task that throws while being constructed is contained`(@TempDir dir: File) = runBlocking {
        KartographerDaemonService().use { service ->
            val response = service.executeTask(
                request(dir, "io.kartographer.daemon.testing.ThrowingConstructorTask", "boom")
            )
            assertEquals(ExecuteTaskResponse.Status.FAILURE, response.status)
            assertTrue(response.errorMessage.contains("Daemon execution crash"))
            cleanup(response)
        }
    }

    private fun request(dir: File, type: String, name: String) = executeTaskRequest {
        taskType = type
        taskName = name
        projectDir = dir.absolutePath
        runId = "unit-run-" + type.hashCode()
    }

    private fun cleanup(response: ExecuteTaskResponse) {
        val log = File(response.logPath)
        log.delete()
        log.parentFile?.delete()
    }
}
