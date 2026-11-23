package io.kartographer.daemon.run

import io.kartographer.core.model.ProgressStatus
import io.kartographer.core.model.emitOutput
import io.kartographer.core.model.withProgress
import io.kartographer.daemon.project.LoadedProject
import io.kartographer.daemon.proto.PromptKind
import io.kartographer.daemon.proto.RunServerMessage
import io.kartographer.daemon.proto.RunStatus
import io.kartographer.daemon.proto.TaskExecutionState
import io.kartographer.daemon.proto.projectContext
import io.kartographer.daemon.proto.queryRunsRequest
import io.kartographer.daemon.proto.runStart
import io.kartographer.daemon.testing.ElevatedSampleTask
import io.kartographer.daemon.testing.SampleTask
import io.kartographer.daemon.testing.loadedProject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class RunSessionLifecycleTest {

    private fun start(dir: File, taskName: String, block: io.kartographer.daemon.proto.RunStartKt.Dsl.() -> Unit = {}) =
        runStart {
            this.taskName = taskName
            context = projectContext {
                projectDir = dir.absolutePath
                projectDirExplicit = true
            }
            block()
        }

    private suspend fun CoroutineScope.execute(
        project: LoadedProject,
        start: io.kartographer.daemon.proto.RunStart,
        tracker: RunTracker? = null,
        onMessage: suspend (RunSession, RunServerMessage) -> Unit = { _, _ -> }
    ): Pair<RunSession, List<RunServerMessage>> {
        val outbound = Channel<RunServerMessage>(Channel.UNLIMITED)
        val session = RunSession(project, start, outbound, tracker)
        val received = mutableListOf<RunServerMessage>()
        val runJob = launch { session.execute() }
        val collector = launch {
            for (message in outbound) {
                received += message
                onMessage(session, message)
            }
        }
        runJob.join()
        delay(50)
        collector.cancel()
        return session to received
    }

    @Test
    fun `an unknown target yields a run error instead of starting anything`(@TempDir dir: File) = runBlocking {
        val project = loadedProject(dir, SampleTask("known"))
        try {
            val (_, messages) = execute(project, start(dir, "ghost"))
            val error = messages.filter { it.hasError() }.single().error
            assertTrue(error.message.contains("Node 'ghost' not found"))
            assertEquals(1, error.exitCode)
            assertFalse(messages.any { it.hasPipelineStarted() })
        } finally {
            project.retire()
        }
    }

    @Test
    fun `an unknown cli property is a run error before the scheduler starts`(@TempDir dir: File) = runBlocking {
        val project = loadedProject(dir, SampleTask("build"))
        try {
            val start = start(dir, "build") { properties["nope"] = "1" }
            val (_, messages) = execute(project, start)
            val error = messages.filter { it.hasError() }.single().error
            assertTrue(error.message.contains("Unknown property --nope"))
            assertFalse(messages.any { it.hasPipelineStarted() })
        } finally {
            project.retire()
        }
    }

    @Test
    fun `outputs are streamed masked and recorded in the run tracker`(@TempDir dir: File) = runBlocking {
        val task = SampleTask("build").apply {
            endpointValue = "https://example.test"
            tokenValue = "super-secret"
            body = {
                it.emitOutput(sampleOutputs.endpoint, endpointValue!!)
                it.emitOutput(sampleOutputs.token, tokenValue!!)
            }
        }
        val project = loadedProject(dir, task)
        val tracker = RunTracker()
        try {
            val (_, messages) = execute(project, start(dir, "build"), tracker) { session, message ->
                if (message.hasTaskProgress()) session.onStdin("ignored")
            }

            val produced = messages.filter { it.hasTaskOutputProduced() }.map { it.taskOutputProduced }
            assertEquals(2, produced.size, "messages: ${messages.joinToString("\n")}")
            val endpoint = produced.single { it.name == "endpoint" }
            assertEquals("https://example.test", endpoint.value)
            assertFalse(endpoint.isSecret)
            val token = produced.single { it.name == "token" }
            assertEquals("***", token.value)
            assertTrue(token.isSecret)

            val completed = messages.filter { it.hasPipelineCompleted() }.single().pipelineCompleted
            assertEquals(RunStatus.RUN_SUCCESS, completed.status)
            assertTrue(messages.any { it.hasTaskStarted() })
            assertTrue(messages.any { it.hasTaskCompleted() })

            val run = tracker.queryRuns(queryRunsRequest { activeOnly = false }).getRuns(0)
            assertEquals("COMPLETED", run.state)
            val tracked = run.getTasks(0)
            assertEquals(TaskExecutionState.TASK_COMPLETED, tracked.state)
            assertEquals("https://example.test", tracked.outputsMap["endpoint"])
            assertEquals("***", tracked.outputsMap["token"])
        } finally {
            project.retire()
        }
    }

    @Test
    fun `a prompt is answered over the stream and its answer reaches the task`(@TempDir dir: File) = runBlocking {
        val task = SampleTask("deploy").apply {
            body = { context ->
                endpointValue = context.prompter.prompt("Deploy to which environment?", secret = true)
            }
        }
        val project = loadedProject(dir, task)
        try {
            val (_, messages) = execute(project, start(dir, "deploy")) { session, message ->
                if (message.hasPromptRequested()) {
                    val prompt = message.promptRequested
                    assertEquals("deploy", prompt.task)
                    assertTrue(prompt.secret)
                    assertEquals(PromptKind.PROMPT_GENERIC, prompt.kind)
                    assertEquals("Deploy to which environment?", prompt.message)
                    session.onPromptResponse(prompt.requestId, "production")
                }
            }

            val completed = messages.filter { it.hasTaskCompleted() }.single().taskCompleted
            assertEquals("production", completed.outputsMap["endpoint"])
            assertEquals(RunStatus.RUN_SUCCESS,
                messages.filter { it.hasPipelineCompleted() }.single().pipelineCompleted.status)
        } finally {
            project.retire()
        }
    }

    @Test
    fun `an abandoned prompt releases the task with an empty answer`(@TempDir dir: File) = runBlocking {
        val task = SampleTask("deploy").apply {
            body = { context ->
                val answer = context.prompter.prompt("Continue?")
                endpointValue = "answer=[$answer]"
            }
        }
        val project = loadedProject(dir, task)
        try {
            val outbound = Channel<RunServerMessage>(Channel.UNLIMITED)
            val session = RunSession(project, start(dir, "deploy"), outbound)
            val received = mutableListOf<RunServerMessage>()
            val runJob = launch { session.execute() }
            val collector = launch {
                for (message in outbound) {
                    received += message
                    if (message.hasPromptRequested()) {
                        // Answering with an unknown id is a no-op, then the prompt is abandoned.
                        session.onPromptResponse("not-a-request", "ignored")
                        session.abandonPrompts("client disconnected")
                    }
                }
            }

            withTimeout(10_000) { runJob.join() }
            delay(50)
            collector.cancel()

            val completed = received.filter { it.hasTaskCompleted() }.single().taskCompleted
            assertEquals("answer=[]", completed.outputsMap["endpoint"])
            assertTrue(received.any { it.hasPipelineCompleted() })
        } finally {
            project.retire()
        }
    }

    @Test
    fun `privilege escalation asks the client for the sudo password`(@TempDir dir: File) = runBlocking {
        assumeFalse(isRoot())
        val project = loadedProject(dir, ElevatedSampleTask("install"))
        try {
            val (_, messages) = execute(project, start(dir, "install")) { session, message ->
                if (message.hasPromptRequested()) {
                    val prompt = message.promptRequested
                    assertEquals(PromptKind.PROMPT_SUDO_PASSWORD, prompt.kind)
                    assertTrue(prompt.secret)
                    assertEquals(listOf("install"), prompt.elevatedTasksList)
                    session.onPromptResponse(prompt.requestId, "hunter2")
                }
            }
            assertEquals(RunStatus.RUN_SUCCESS,
                messages.filter { it.hasPipelineCompleted() }.single().pipelineCompleted.status)
        } finally {
            project.retire()
        }
    }

    @Test
    fun `a denied escalation abandons the run with an error`(@TempDir dir: File) = runBlocking {
        assumeFalse(isRoot())
        val project = loadedProject(dir, ElevatedSampleTask("install"))
        try {
            val (_, messages) = execute(project, start(dir, "install")) { session, message ->
                if (message.hasPromptRequested()) session.abandonPrompts("denied")
            }
            val error = messages.filter { it.hasError() }.single().error
            assertTrue(error.message.contains("Privilege escalation was not authorized"))
            assertEquals(1, error.exitCode)
            assertFalse(messages.any { it.hasPipelineCompleted() })
        } finally {
            project.retire()
        }
    }

    @Test
    fun `a declared project root redirects execution when -d was not explicit`(@TempDir dir: File) = runBlocking {
        var observed: File? = null
        val task = SampleTask("build").apply {
            body = { observed = it.projectDir.toFile() }
        }
        val project = loadedProject(dir, task)
        project.registry.projectRoot = "service"
        try {
            val start = runStart {
                taskName = "build"
                context = projectContext {
                    projectDir = dir.absolutePath
                    projectDirExplicit = false
                }
            }
            execute(project, start)
            assertEquals(File(dir, "service").absoluteFile.normalize(), observed?.absoluteFile?.normalize())
        } finally {
            project.retire()
        }
    }

    @Test
    fun `hierarchical progress is tracked with parent ids`(@TempDir dir: File) = runBlocking {
        val task = SampleTask("sample").apply {
            body = { context ->
                context.withProgress("Root", id = "root", expected = 10) { bar ->
                    val child = bar.createChild("Child", id = "child", expected = 5)
                    child.update(current = 1)
                    child.close()
                    bar.update(current = 10)
                }
            }
        }
        val project = loadedProject(dir, task)
        val tracker = RunTracker()
        try {
            val (_, messages) = execute(project, start(dir, "sample"), tracker)

            val progress = messages.filter { it.hasTaskProgress() }.map { it.taskProgress }
            assertTrue(progress.any { it.stateId == "root" && !it.hasParentId() })
            assertTrue(progress.any { it.stateId == "child" && it.parentId == "root" })
            assertTrue(progress.any { it.stateId == "child" && it.status == io.kartographer.daemon.proto.ProgressStatusProto.PROGRESS_DONE })

            val run = tracker.queryRuns(queryRunsRequest { activeOnly = false }).getRuns(0)
            val states = run.getTasks(0).progressStatesList.associateBy { it.id }
            assertEquals("root", states.getValue("child").parentId)
            assertEquals(ProgressStatus.DONE.name, states.getValue("child").status.name.removePrefix("PROGRESS_"))
        } finally {
            project.retire()
        }
    }

    @Test
    fun `file logging writes one log file for the run`(@TempDir dir: File) = runBlocking {
        val task = SampleTask("talk").apply {
            endpointValue = "logged-line"
            body = { it.emitOutput(sampleOutputs.endpoint, endpointValue!!) }
        }
        val project = loadedProject(dir, task)
        try {
            val start = start(dir, "talk") {
                context = context.toBuilder()
                    .putAllEnvironment(mapOf("KARTO_LOG_BACKEND" to "FILE"))
                    .build()
            }
            execute(project, start)
            val logs = File(dir, ".kartographer/logs/runs").listFiles().orEmpty()
            assertTrue(logs.any { it.name.contains(".log") }, "expected a run log, got ${logs.toList()}")
        } finally {
            project.retire()
        }
    }

    @Test
    fun `unavailable native log backends degrade to file logging without failing the run`(@TempDir dir: File) = runBlocking {
        val project = loadedProject(dir, SampleTask("build"))
        try {
            for (backend in listOf("JOURNALD", "EVENTLOG")) {
                val start = start(dir, "build") {
                    context = context.toBuilder()
                        .putAllEnvironment(mapOf("KARTO_LOG_BACKEND" to backend))
                        .build()
                }
                val (_, messages) = execute(project, start)
                assertEquals(RunStatus.RUN_SUCCESS,
                    messages.filter { it.hasPipelineCompleted() }.single().pipelineCompleted.status,
                    "backend $backend should not fail the run")
            }
        } finally {
            project.retire()
        }
    }

    @Test
    fun `an unwritable log location is reported once and does not fail the run`(@TempDir dir: File) = runBlocking {
        // A regular file where the project directory should be makes log setup fail.
        val notADirectory = File(dir, "not-a-directory").apply { writeText("x") }
        val project = loadedProject(dir, SampleTask("build"))
        try {
            val start = runStart {
                taskName = "build"
                context = projectContext {
                    projectDir = notADirectory.absolutePath
                    projectDirExplicit = true
                }
            }
            val (_, messages) = execute(project, start)
            assertEquals(RunStatus.RUN_SUCCESS,
                messages.filter { it.hasPipelineCompleted() }.single().pipelineCompleted.status)
        } finally {
            project.retire()
        }
    }

    @Test
    fun `logging can be disabled entirely`(@TempDir dir: File) = runBlocking {
        val project = loadedProject(dir, SampleTask("build"))
        try {
            val start = start(dir, "build") {
                context = context.toBuilder()
                    .putAllEnvironment(mapOf("KARTO_LOG_BACKEND" to "OFF"))
                    .build()
            }
            execute(project, start)
            assertFalse(File(dir, ".kartographer/logs/runs").exists())
        } finally {
            project.retire()
        }
    }

    private fun isRoot(): Boolean =
        System.getenv("USER") == "root" || System.getProperty("user.name") == "root"
}
