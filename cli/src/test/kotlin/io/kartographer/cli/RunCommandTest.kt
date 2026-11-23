package io.kartographer.cli

import io.kartographer.daemon.proto.PromptKind
import io.kartographer.daemon.proto.RunStart
import io.kartographer.daemon.proto.RunStatus
import io.kartographer.daemon.proto.pipelineCompleted
import io.kartographer.daemon.proto.pipelineStarted
import io.kartographer.daemon.proto.progressStateSnapshotProto
import io.kartographer.daemon.proto.promptRequested
import io.kartographer.daemon.proto.propertyInfo
import io.kartographer.daemon.proto.runError
import io.kartographer.daemon.proto.runServerMessage
import io.kartographer.daemon.proto.taskCompleted
import io.kartographer.daemon.proto.taskOutput
import io.kartographer.daemon.proto.taskOutputProduced
import io.kartographer.daemon.proto.taskProgress
import io.kartographer.daemon.proto.taskQueued
import io.kartographer.daemon.proto.taskReady
import io.kartographer.daemon.proto.taskStarted
import io.kartographer.daemon.proto.taskStopped
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RunCommandTest : DaemonCommandTest() {

    private fun complete(status: RunStatus = RunStatus.RUN_SUCCESS, exitCode: Int = 0) {
        daemon.onRun = { session, _ ->
            session.send(runServerMessage { pipelineCompleted = pipelineCompleted { this.status = status; this.exitCode = exitCode } })
        }
    }

    @Test
    fun `run streams events through the plain renderer and forwards the request`() {
        var started: RunStart? = null
        daemon.onRun = { session, request ->
            started = request
            session.send(
                runServerMessage {
                    pipelineStarted = pipelineStarted {
                        totalTasks = 1
                        graph.add(resolved("build", "build#1"))
                    }
                }
            )
            session.send(runServerMessage { taskQueued = taskQueued { task = "build"; invocationId = "build#1" } })
            session.send(runServerMessage { taskStarted = taskStarted { task = "build"; invocationId = "build#1" } })
            session.send(
                runServerMessage {
                    taskOutput = taskOutput {
                        task = "build"
                        invocationId = "build#1"
                        line = "compiling"
                        isError = false
                    }
                }
            )
            session.send(
                runServerMessage {
                    taskOutput = taskOutput {
                        task = "build"
                        invocationId = "build#1"
                        line = "warning"
                        isError = true
                    }
                }
            )
            session.send(
                runServerMessage {
                    taskOutputProduced = taskOutputProduced {
                        task = "build"
                        invocationId = "build#1"
                        name = "jar"
                        value = "build/app.jar"
                    }
                }
            )
            session.send(
                runServerMessage {
                    taskOutputProduced = taskOutputProduced {
                        task = "build"
                        invocationId = "build#1"
                        name = "token"
                        value = "do-not-print"
                        isSecret = true
                    }
                }
            )
            session.send(
                runServerMessage {
                    taskProgress = taskProgress {
                        task = "build"
                        invocationId = "build#1"
                        stateId = "copy"
                        snapshot = progressStateSnapshotProto {
                            id = "copy"
                            label = "Copying"
                            expected = 100
                            total = 60
                            current = 30
                            unit = "MB"
                            phase = "uploading"
                            sequence = 1
                            startedAtMillis = 1_000
                            updatedAtMillis = 2_000
                            recentRatePerSecond = 10.0
                        }
                    }
                }
            )
            session.send(
                runServerMessage {
                    taskCompleted = taskCompleted {
                        task = "build"
                        invocationId = "build#1"
                        status = RunStatus.RUN_SUCCESS
                        outputs.put("jar", "build/app.jar")
                    }
                }
            )
            session.completeSuccessfully()
        }

        val code = exitCodeOf("run", "build", "-P", "version=1.0", "--dry-run")

        assertEquals(0, code)
        assertEquals("build", started?.taskName)
        assertEquals("1.0", started?.propertiesMap?.get("version"))
        assertTrue(started?.dryRun == true)
        assertFalse(started!!.context.projectDirExplicit)
        assertTrue(stdout().contains("compiling"))
        assertTrue(stdout().contains("build/app.jar"))
        assertTrue(stdout().contains("Summary:"))
    }

    @Test
    fun `run renders every task completion shape`() {
        daemon.onRun = { session, _ ->
            session.send(
                runServerMessage {
                    taskReady = taskReady {
                        task = "service"
                        invocationId = "service#1"
                        outputs.put("port", "8080")
                    }
                }
            )
            session.send(
                runServerMessage {
                    taskStopped = taskStopped {
                        task = "service"
                        invocationId = "service#1"
                    }
                }
            )
            session.send(
                runServerMessage {
                    taskCompleted = taskCompleted {
                        task = "up-to-date"
                        status = RunStatus.RUN_UP_TO_DATE
                    }
                }
            )
            session.send(
                runServerMessage {
                    taskCompleted = taskCompleted {
                        task = "broken"
                        status = RunStatus.RUN_FAILURE
                        errorMessage = "compile error"
                    }
                }
            )
            session.send(
                runServerMessage {
                    pipelineCompleted = pipelineCompleted {
                        status = RunStatus.RUN_UP_TO_DATE
                    }
                }
            )
        }

        assertEquals(0, exitCodeOf("run", "deploy"))

        val text = stdout()
        assertTrue(text.contains("[service] Ready."))
        assertTrue(text.contains("[service] Stopped."))
        assertTrue(text.contains("[up-to-date] Up-to-date."))
        assertTrue(stderr().contains("[broken] Failed: compile error"))
        assertTrue(text.contains("Pipeline finished (up-to-date)."))
    }

    @Test
    fun `run reports a pipeline failure with the daemon exit code`() {
        complete(RunStatus.RUN_FAILURE, exitCode = 7)
        assertEquals(7, exitCodeOf("run", "deploy"))
        assertTrue(stderr().contains("Pipeline failed."))
    }

    @Test
    fun `run maps cancelled and blank failure results`() {
        complete(RunStatus.RUN_CANCELLED)
        assertEquals(130, exitCodeOf("run", "deploy"))

        complete(RunStatus.RUN_FAILURE)
        assertEquals(1, exitCodeOf("run", "deploy"))
    }

    @Test
    fun `run reports a daemon error and honours its exit code`() {
        daemon.onRun = { session, _ ->
            session.send(
                runServerMessage {
                    error = runError {
                        message = "unknown task 'deploy'"
                        exitCode = 5
                    }
                }
            )
        }

        assertEquals(5, exitCodeOf("run", "deploy"))
        assertTrue(stderr().contains("unknown task"))

        daemon.onRun = { session, _ ->
            session.send(runServerMessage { error = runError { message = "boom" } })
        }
        assertEquals(1, exitCodeOf("run", "deploy"))
    }

    @Test
    fun `run answers a prompt from stdin`() {
        stdinLine("correct horse")
        var answer: String? = null
        daemon.onRun = { session, _ ->
            session.send(
                runServerMessage {
                    promptRequested = promptRequested {
                        requestId = "req-1"
                        task = "deploy"
                        message = "API token: "
                    }
                }
            )
            answer = session.awaitPromptResponse("req-1")
            session.completeSuccessfully()
        }

        assertEquals(0, exitCodeOf("run", "deploy"))
        assertEquals("correct horse", answer)
        assertTrue(stdout().contains("API token:"))
    }

    @Test
    fun `run prints the sudo banner for an elevation prompt`() {
        stdinLine("hunter2")
        var answer: String? = null
        daemon.onRun = { session, _ ->
            session.send(
                runServerMessage {
                    promptRequested = promptRequested {
                        requestId = "sudo-1"
                        message = "[sudo] password: "
                        kind = PromptKind.PROMPT_SUDO_PASSWORD
                        elevatedTasks.addAll(listOf("install", "docker"))
                    }
                }
            )
            answer = session.awaitPromptResponse("sudo-1")
            session.completeSuccessfully()
        }

        assertEquals(0, exitCodeOf("run", "deploy"))
        assertEquals("hunter2", answer)
        val text = stdout()
        assertTrue(text.contains("PRIVILEGE ESCALATION REQUIRED"))
        assertTrue(text.contains("  - install"))
        assertTrue(text.contains("  - docker"))
    }

    @Test
    fun `run task-help describes a task's properties`() {
        answerDescribe(
            node(
                name = "deploy",
                propertyList = listOf(
                    propertyInfo {
                        name = "version"
                        cliName = "version"
                        typeName = "String"
                        description = "release version"
                        literalCompletions.addAll(listOf("1.0", "2.0"))
                    },
                    propertyInfo {
                        name = "target"
                        cliName = "target"
                        typeName = "String"
                        hasDynamicCompletions = true
                    },
                    propertyInfo {
                        name = "internalFlag"
                        cliName = ""
                        typeName = "Boolean"
                    }
                ),
                dependencyList = listOf("build")
            )
        )

        run("run", "--task-help", "deploy")

        val text = stdout()
        assertTrue(text.contains("Task: deploy"))
        assertTrue(text.contains("--version"))
        assertTrue(text.contains("Description: release version"))
        assertTrue(text.contains("Accepted Values: 1.0, 2.0"))
        assertTrue(text.contains("Accepted Values: (Dynamic)"))
        assertTrue(text.contains("(internal, no CLI flag)"))
        assertTrue(text.contains("Dependencies: build"))
    }

    @Test
    fun `run task-help describes a task group`() {
        answerDescribe(
            node(
                name = "group",
                isTask = false,
                propertyList = listOf(propertyInfo { name = "flag"; cliName = "flag" }),
                dependencyList = listOf("a", "b")
            )
        )

        run("run", "--task-help", "group")

        val text = stdout()
        assertTrue(text.contains("Description: Task group containing 2 direct dependencies."))
        assertTrue(text.contains("Dependencies: a, b"))
        assertFalse(text.contains("Properties:"))
    }

    @Test
    fun `run task-help rejects an unknown node`() {
        answerDescribe(node(name = "build"))
        assertEquals(1, exitCodeOf("run", "--task-help", "missing"))
        assertTrue(stderr().contains("Error: Node 'missing' not found."))
    }

    @Test
    fun `run without a task prints help and fails`() {
        assertEquals(1, exitCodeOf("run"))
        assertTrue(stderr().contains("Error: Missing argument 'taskname'"))
    }

    @Test
    fun `run --task-help without a task prints help successfully`() {
        assertEquals(0, exitCodeOf("run", "--task-help"))
        assertTrue(stdout().contains("Usage:"))
    }


    @Test
    fun `run exits cleanly when the daemon closes the stream with an error`() {
        daemon.onRun = { session, _ -> session.sendError("stream desynchronised") }

        assertEquals(0, exitCodeOf("run", "deploy"))
    }

    @Test
    fun `run sends an explicit pipeline and project directory`() {
        var started: RunStart? = null
        daemon.onRun = { session, request ->
            started = request
            session.completeSuccessfully()
        }

        assertEquals(0, exitCodeOf("-p", "demo.Pipeline", "-d", ".", "run", "deploy"))
        assertEquals("demo.Pipeline", started?.context?.pipeline)
        assertTrue(started!!.context.projectDirExplicit)
        assertEquals("deploy", started?.taskName)
    }
}
