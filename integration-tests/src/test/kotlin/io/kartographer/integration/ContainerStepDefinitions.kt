package io.kartographer.integration

import io.cucumber.java.en.Given
import io.cucumber.java.en.When
import io.cucumber.java.en.Then
import io.kartographer.core.model.*
import io.kartographer.tasks.containers.*
import io.kartographer.daemon.project.KtsPipelineLoader
import io.kartographer.core.scheduler.ConcurrentScheduler
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ContainerStepDefinitions {
    private val tasks = mutableMapOf<TaskId, Node>()
    private val capturedCommands = mutableListOf<String>()
    private var executionResult: ExecutionResult<*>? = null
    private var projectDir: Path? = null

    private var mockExitCode = 0

    private val mockExecutionEnv = object : ExecutionEnvironment {
        override suspend fun execute(command: String, workingDir: String, environment: Map<String, String>, requiresElevation: Boolean): Int {
            capturedCommands.add(command)
            return mockExitCode
        }
    }

    @Given("we load container script {string}")
    fun given_load_container_script(scriptPath: String) {
        val loader = KtsPipelineLoader()
        tasks.putAll(loader.load(resolveScriptPath(scriptPath)))
        projectDir = Files.createTempDirectory("karto-container-test")
        mockExitCode = 0
    }

    @Given("we configure execution environment to fail on next commands")
    fun given_configure_fail() {
        mockExitCode = 1
    }

    @When("we dry-run the ContainerBuild task {string}")
    fun when_dry_run_build(name: String) = runBlocking {
        val task = tasks[TaskId(name)] as? ContainerBuild ?: throw IllegalArgumentException("Task $name not found")
        val context = ExecutionContext(
            projectDir = projectDir ?: Files.createTempDirectory("karto-container-test"),
            worker = Worker(WorkerId("test-worker")),
            executionEnvironment = mockExecutionEnv
        )
        capturedCommands.clear()
        executionResult = ConcurrentScheduler(tasks).execute(task, context, checkTopology = { true })
    }

    @When("we dry-run the ContainerPush task {string}")
    fun when_dry_run_push(name: String) = runBlocking {
        val task = tasks[TaskId(name)] as? ContainerPush ?: throw IllegalArgumentException("Task $name not found")
        val context = ExecutionContext(
            projectDir = projectDir ?: Files.createTempDirectory("karto-container-test"),
            worker = Worker(WorkerId("test-worker")),
            executionEnvironment = mockExecutionEnv
        )
        capturedCommands.clear()
        executionResult = ConcurrentScheduler(tasks).execute(task, context, checkTopology = { true })
    }

    @When("we dry-run the ContainerPush task {string} and expect failure")
    fun when_dry_run_push_fail(name: String) = runBlocking {
        val task = tasks[TaskId(name)] as? ContainerPush ?: throw IllegalArgumentException("Task $name not found")
        val context = ExecutionContext(
            projectDir = projectDir ?: Files.createTempDirectory("karto-container-test"),
            worker = Worker(WorkerId("test-worker")),
            executionEnvironment = mockExecutionEnv
        )
        capturedCommands.clear()
        executionResult = ConcurrentScheduler(tasks).execute(task, context, checkTopology = { true })
    }

    @Then("the executed container command should be {string}")
    fun then_container_command_is(expected: String) {
        val cmd = capturedCommands.firstOrNull()
        assertNotNull(cmd, "No command was generated")
        assertEquals(expected, cmd)
    }

    @Then("the executed container commands should be:")
    fun then_container_commands_are(expectedCmds: List<String>) {
        assertEquals(expectedCmds.size, capturedCommands.size)
        for (i in expectedCmds.indices) {
            assertEquals(expectedCmds[i], capturedCommands[i])
        }
    }

    @Then("the execution result should be failure")
    fun then_result_failure() {
        assertTrue(executionResult is ExecutionResult.Failure<*>, "Expected Failure, got $executionResult")
    }

    @Then("the task {string} should require elevation")
    fun then_task_requires_elevation(name: String) {
        val task = tasks[TaskId(name)] as Task<*, *>
        assertTrue(task.requiresElevation, "Expected task to require elevation")
    }

    @Then("the task {string} should not require elevation")
    fun then_task_not_requires_elevation(name: String) {
        val task = tasks[TaskId(name)] as Task<*, *>
        kotlin.test.assertFalse(task.requiresElevation, "Expected task to not require elevation")
    }

    @When("we execute the container group {string}")
    fun when_execute_group(name: String) = runBlocking {
        val group = tasks[TaskId(name)]
            ?: throw IllegalArgumentException("Container group $name not found")
        val context = ExecutionContext(
            projectDir = projectDir ?: Files.createTempDirectory("karto-container-test"),
            worker = Worker(WorkerId("test-worker")),
            executionEnvironment = mockExecutionEnv
        )
        capturedCommands.clear()
        executionResult = ConcurrentScheduler(tasks).execute(group, context, checkTopology = { true })
    }

    @Then("the execution result should succeed")
    fun then_result_success() {
        assertTrue(executionResult is ExecutionResult.Success<*>, "Expected Success, got $executionResult")
    }

    @Then("the container task {string} should depend on {string}")
    fun then_container_task_depends_on(name: String, dependency: String) {
        val task = tasks[TaskId(name)] as? Task<*, *>
            ?: throw IllegalArgumentException("Task $name not found")
        val dependencies = task.dependencyObjects.map { it.name }.toSet()
        assertTrue(
            dependency in dependencies,
            "Task '$name' should depend on '$dependency', but depends on $dependencies"
        )
    }

    @Then("the container task {string} should acquire the {string} semaphore with {int} permits")
    fun then_container_task_acquires_semaphore(name: String, resource: String, permits: Int) {
        val task = tasks[TaskId(name)] as? Task<*, *>
            ?: throw IllegalArgumentException("Task $name not found")
        assertTrue(
            SemaphoreHandle(resource, permits) in task.semaphores,
            "Task '$name' should acquire $resource/$permits, but acquires ${task.semaphores}"
        )
    }

    @Then("the container task {string} should acquire no semaphores")
    fun then_container_task_acquires_nothing(name: String) {
        val task = tasks[TaskId(name)] as? Task<*, *>
            ?: throw IllegalArgumentException("Task $name not found")
        assertTrue(task.semaphores.isEmpty(), "Task '$name' should acquire no semaphores, got ${task.semaphores}")
    }

    @Then("the container push {string} should read the build invocation {string}")
    fun then_push_reads_build_invocation(name: String, invocation: String) {
        val push = tasks[TaskId(name)] as? ContainerPush
            ?: throw IllegalArgumentException("ContainerPush $name not found")
        assertEquals(
            invocation,
            push.imageRef.producingInvocation?.id,
            "Push '$name' should read the plain build invocation instead of minting a parametrized one"
        )
    }

    @Then("exactly {int} container build commands should have run")
    fun then_exact_build_commands(expected: Int) {
        val builds = capturedCommands.filter { it.contains(" build ") }
        assertEquals(expected, builds.size, "Expected $expected build commands, got: $capturedCommands")
    }

    @Then("exactly {int} container push commands should have run")
    fun then_exact_push_commands(expected: Int) {
        val pushes = capturedCommands.filter { it.contains(" push ") }
        assertEquals(expected, pushes.size, "Expected $expected push commands, got: $capturedCommands")
    }

    @Then("the container command containing {string} should run before the command containing {string}")
    fun then_container_command_order(first: String, second: String) {
        val firstIndex = capturedCommands.indexOfFirst { first in it }
        val secondIndex = capturedCommands.indexOfFirst { second in it }
        assertTrue(firstIndex >= 0, "No command contained '$first'. Commands: $capturedCommands")
        assertTrue(secondIndex >= 0, "No command contained '$second'. Commands: $capturedCommands")
        assertTrue(
            firstIndex < secondIndex,
            "'$first' (index $firstIndex) should run before '$second' (index $secondIndex)"
        )
    }

    @Then("every container build command should contain:")
    fun then_every_build_command_contains(pieces: List<String>) {
        val builds = capturedCommands.filter { it.contains(" build ") }
        assertTrue(builds.isNotEmpty(), "No container build command was executed")
        for (build in builds) {
            for (piece in pieces) {
                assertTrue(piece in build, "Build command did not contain '$piece': $build")
            }
        }
    }
}
