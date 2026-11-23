package io.kartographer.integration

import io.cucumber.java.en.Given
import io.cucumber.java.en.When
import io.cucumber.java.en.Then
import io.kartographer.core.*
import io.kartographer.core.gradle.GradleDaemonPolicy
import io.kartographer.core.model.*
import io.kartographer.core.scheduler.ConcurrentScheduler
import io.kartographer.tasks.go.*
import io.kartographer.tasks.proto.ProtoCompile
import io.kartographer.tasks.gradle.GradleTask
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class StepDefinitions {
    private val actionLog = mutableListOf<String>()
    private val tasks = mutableMapOf<String, Task<*, *>>()
    private var executionResult: ExecutionResult<*>? = null
    private var worker: Worker? = null
    private var projectDir: Path? = null
    private var executionTimeMs: Long = 0
    private val customPropertyValues = mutableMapOf<String, String>()
    private val capturedCommands = mutableListOf<String>()
    private val environmentOverrides = mutableMapOf<String, String>()
    
    private val mockExecutionEnv = object : ExecutionEnvironment {
        override suspend fun execute(command: String, workingDir: String, environment: Map<String, String>, requiresElevation: Boolean): Int {
            capturedCommands.add(command)
            return 0
        }
    }

    /**
     * A throwaway directory that looks like a Gradle checkout. `GradleTask` verifies that the
     * wrapper exists before executing (these scenarios mock the execution environment rather
     * than setting `dryRun`), so the command-generation fixtures need a real `gradlew` on disk.
     */
    private fun gradleProjectDir(): Path {
        val dir = projectDir ?: Files.createTempDirectory("kartographer-cucumber-gradle")
        val wrapper = dir.resolve("gradlew")
        if (!Files.exists(wrapper)) {
            Files.writeString(wrapper, "#!/bin/sh\nexit 0\n")
            runCatching {
                Files.setPosixFilePermissions(
                    wrapper,
                    setOf(
                        java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                        java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                        java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE,
                    ),
                )
            }
        }
        return dir
    }

    // Mock Tasks for execution simulations
    inner class TestDefaultTask(
        name: String,
        private val delayMs: Long = 0,
        private val fail: Boolean = false
    ) : Task<NoInputs, NoOutputs>(name) {
        override suspend fun buildInputs(context: ExecutionContext) = NoInputs()
        override fun buildOutputs() = NoOutputs()
        override suspend fun execute(context: ExecutionContext, inputSet: NoInputs): ExecutionResult<NoOutputs> {
            if (fail) {
                return failure(RuntimeException("Task '$name' failed by request"))
            }
            if (delayMs > 0) {
                kotlinx.coroutines.delay(delayMs)
            }
            actionLog.add(name)
            return success()
        }
    }

    inner class TestCopyTask(name: String, val src: String, val dest: String) : Task<NoInputs, NoOutputs>(name) {
        override suspend fun buildInputs(context: ExecutionContext) = NoInputs()
        override fun buildOutputs() = NoOutputs()
        override suspend fun execute(context: ExecutionContext, inputSet: NoInputs): ExecutionResult<NoOutputs> {
            actionLog.add(name)
            val srcFile = context.projectDir.resolve(src)
            val destFile = context.projectDir.resolve(dest)
            Files.createDirectories(destFile.parent)
            Files.writeString(destFile, Files.readString(srcFile))
            return success()
        }
    }

    inner class TestPropTask(name: String, val propName: String) : Task<NoInputs, NoOutputs>(name) {
        init {
            trackProperty(propName) { customPropertyValues[propName] ?: "" }
        }
        override suspend fun buildInputs(context: ExecutionContext) = NoInputs()
        override fun buildOutputs() = NoOutputs()
        override suspend fun execute(context: ExecutionContext, inputSet: NoInputs): ExecutionResult<NoOutputs> {
            actionLog.add(name)
            return success()
        }
    }

    // Step Definitions for pipeline_execution.feature
    @Given("a task named {string} that performs no-op")
    fun given_task_noop(name: String) {
        tasks[name] = TestDefaultTask(name)
    }

    @Given("a task named {string} that depends on {string}")
    fun given_task_depends(name: String, dependency: String) {
        val task = tasks.getOrPut(name) { TestDefaultTask(name) }
        val depTask = tasks.getOrPut(dependency) { TestDefaultTask(dependency) }
        task.dependsOn(depTask)
    }

    @Given("a task named {string} that depends on {string} and {string}")
    fun given_task_depends_two(name: String, dep1: String, dep2: String) {
        val task = tasks.getOrPut(name) { TestDefaultTask(name) }
        val d1 = tasks.getOrPut(dep1) { TestDefaultTask(dep1) }
        val d2 = tasks.getOrPut(dep2) { TestDefaultTask(dep2) }
        task.dependsOn(d1, d2)
    }

    @Given("a task named {string} that takes {int} milliseconds")
    fun given_task_delay(name: String, delay: Int) {
        tasks[name] = TestDefaultTask(name, delayMs = delay.toLong())
    }

    @Given("a task named {string} that fails with an error")
    fun given_task_fails(name: String) {
        tasks[name] = TestDefaultTask(name, fail = true)
    }

    @When("we execute the pipeline target {string}")
    fun when_execute_pipeline(targetName: String) = runBlocking {
        actionLog.clear()
        val target = tasks[targetName] ?: throw IllegalArgumentException("Task $targetName not found")
        val activeWorker = worker ?: Worker(WorkerId("default-worker"))
        val activeProjDir = projectDir ?: Files.createTempDirectory("kartographer-cucumber")
        
        val context = ExecutionContext(
            projectDir = activeProjDir,
            worker = activeWorker
        )

        val scheduler = ConcurrentScheduler(tasks.mapKeys { it.value.id })
        val start = System.currentTimeMillis()
        executionResult = scheduler.execute(
            targetNode = target,
            context = context,
            checkTopology = { node ->
                if (node !is Task<*, *>) true else {
                    node.topologyRequirements.all { req ->
                        when (req) {
                            is TopologyRequirement.LocalOnly -> true
                            is TopologyRequirement.RequiresLabel -> activeWorker.labels[req.key] == req.value
                            is TopologyRequirement.RequiresCapability -> activeWorker.capabilities.contains(req.capability)
                            is TopologyRequirement.PrefersLabel -> true
                        }
                    }
                }
            }
        )
        executionTimeMs = System.currentTimeMillis() - start
    }

    @Then("the task {string} should be executed before {string}")
    fun then_executed_before(first: String, second: String) {
        val idx1 = actionLog.indexOf(first)
        val idx2 = actionLog.indexOf(second)
        assertTrue(idx1 >= 0, "$first was not executed")
        assertTrue(idx2 >= 0, "$second was not executed")
        assertTrue(idx1 < idx2, "$first was not executed before $second")
    }

    @Then("the pipeline execution should succeed")
    fun then_pipeline_succeeds() {
        assertTrue(executionResult is ExecutionResult.Success<*>, "Expected pipeline success but got $executionResult")
    }

    @Then("the execution should take less than {int} milliseconds")
    fun then_execution_time_limit(limit: Int) {
        assertTrue(executionTimeMs < limit, "Execution took $executionTimeMs ms, which is not less than $limit ms")
    }

    @Then("all tasks should complete successfully")
    fun then_all_tasks_succeed() {
        assertTrue(executionResult is ExecutionResult.Success<*>)
    }

    @Then("the pipeline execution should fail")
    fun then_pipeline_fails() {
        assertTrue(executionResult is ExecutionResult.Failure<*>, "Expected pipeline failure but got $executionResult")
    }

    @Then("the task {string} should report a failure")
    fun then_task_reports_failure(name: String) {
        val res = executionResult
        assertTrue(res is ExecutionResult.Failure<*>, "Result is not Failure for task $name")
    }

    // Step Definitions for uptodate_system.feature
    @Given("a temporary test directory")
    fun given_temp_directory() {
        projectDir = Files.createTempDirectory("kartographer-cucumber-io")
    }

    @Given("an input file {string} with content {string}")
    fun given_input_file(fileName: String, content: String) {
        val dir = projectDir ?: throw IllegalStateException("Temp dir not initialized")
        val file = dir.resolve(fileName)
        Files.createDirectories(file.parent)
        Files.writeString(file, content)
    }

    @Given("an output file {string} with content {string}")
    fun given_output_file(fileName: String, content: String) {
        val dir = projectDir ?: throw IllegalStateException("Temp dir not initialized")
        val file = dir.resolve(fileName)
        Files.createDirectories(file.parent)
        Files.writeString(file, content)
    }

    @Given("a task named {string} that copies {string} to {string}")
    fun given_task_copies(name: String, src: String, dest: String) {
        tasks[name] = TestCopyTask(name, src, dest)
    }

    @Given("a task named {string} that copy-syncs {string} to {string}")
    fun given_task_copy_sync(name: String, src: String, dest: String) {
        tasks[name] = TestCopyTask(name, src, dest)
    }

    @Given("the task {string} defines {string} as input and {string} as output")
    fun given_task_defines_in_out(name: String, input: String, output: String) {
        val task = tasks[name] ?: throw IllegalArgumentException("Task $name not found")
        task.inputs.file(input)
        task.trackedOutputs.file(output)
    }

    @Given("the task {string} has input {string} and output {string}")
    fun given_task_has_in_out(name: String, input: String, output: String) {
        val task = tasks[name] ?: throw IllegalArgumentException("Task $name not found")
        task.inputs.file(input)
        task.trackedOutputs.file(output)
    }

    @Given("the task {string} uses the inputs newer than outputs check")
    fun given_task_uses_timestamp_check(name: String) {
        val task = tasks[name] ?: throw IllegalArgumentException("Task $name not found")
        task.upToDateWhenInputsNewerThanOutputs()
    }

    @When("we execute the pipeline target {string} again")
    fun when_execute_again(name: String) {
        // Run execution again
        when_execute_pipeline(name)
    }

    @Then("the task {string} should be executed")
    fun then_task_executed(name: String) {
        assertTrue(actionLog.contains(name), "Task $name was not executed")
    }

    @Then("the task {string} should be skipped as up-to-date")
    fun then_task_skipped(name: String) {
        assertTrue(!actionLog.contains(name), "Task $name was executed but should have been skipped")
    }

    @When("we modify the input file {string} to {string}")
    fun when_modify_input_file(fileName: String, content: String) {
        val dir = projectDir ?: throw IllegalStateException("Temp dir not initialized")
        Files.writeString(dir.resolve(fileName), content)
    }

    @When("the input file {string} modification time is set to {long}")
    fun when_set_input_time(fileName: String, millis: Long) {
        val dir = projectDir ?: throw IllegalStateException("Temp dir not initialized")
        Files.setLastModifiedTime(dir.resolve(fileName), FileTime.fromMillis(millis))
    }

    @When("the output file {string} modification time is set to {long}")
    fun when_set_output_time(fileName: String, millis: Long) {
        val dir = projectDir ?: throw IllegalStateException("Temp dir not initialized")
        Files.setLastModifiedTime(dir.resolve(fileName), FileTime.fromMillis(millis))
    }

    @Given("a task named {string} that tracks a custom property {string} with value {string}")
    fun given_task_tracks_prop(name: String, propName: String, value: String) {
        customPropertyValues[propName] = value
        tasks[name] = TestPropTask(name, propName)
    }

    @When("we change the tracked custom property {string} value to {string}")
    fun when_change_prop_value(propName: String, value: String) {
        customPropertyValues[propName] = value
    }

    // Step Definitions for topology_requirements.feature
    @Given("a worker with capabilities {string}")
    fun given_worker_capabilities(caps: String) {
        val capabilities = caps.split(",").map { it.trim() }.toSet()
        worker = Worker(WorkerId("custom-worker"), capabilities = capabilities)
    }

    @Given("a task named {string} requiring capability {string}")
    fun given_task_requires_capability(name: String, cap: String) {
        val task = tasks.getOrPut(name) { TestDefaultTask(name) }
        task.topology {
            requiresCapability(cap)
        }
    }

    @When("we execute the pipeline target {string} with the worker")
    fun when_execute_with_worker(name: String) {
        when_execute_pipeline(name)
    }

    @Then("the task {string} should be executed successfully")
    fun then_task_executed_success(name: String) {
        assertTrue(actionLog.contains(name))
        assertTrue(executionResult is ExecutionResult.Success<*>)
    }

    @Then("the task {string} should report a capability failure")
    fun then_task_reports_capability_failure(name: String) {
        val res = executionResult
        assertTrue(res is ExecutionResult.Failure<*>, "Expected failure for task $name")
        assertTrue(res.error.message?.contains("topology requirements not satisfied") == true, "Expected topology failure for task $name but got: ${res.error.message}")
    }

    @Given("a worker with labels {string}")
    fun given_worker_labels(labelsStr: String) {
        val labels = labelsStr.split(",").map { it.trim() }.associate {
            val parts = it.split(":")
            parts[0] to parts[1]
        }
        worker = Worker(WorkerId("custom-worker"), labels = labels)
    }

    @Given("a task named {string} requiring label {string} with value {string}")
    fun given_task_requires_label(name: String, key: String, value: String) {
        val task = tasks.getOrPut(name) { TestDefaultTask(name) }
        task.topology {
            requires(key, value)
        }
    }

    // Step Definitions for task_libraries.feature
    @Given("a GoBuild task named {string} with output {string} and mainFile {string}")
    fun given_gobuild_task(name: String, output: String, mainFile: String) {
        val task = GoBuild(name)
        task.output = output
        task.mainFile = mainFile
        tasks[name] = task
    }

    @When("we dry-run the GoBuild task {string}")
    fun when_dry_run_gobuild(name: String) = runBlocking {
        val task = tasks[name] as GoBuild
        val context = ExecutionContext(
            projectDir = projectDir ?: Files.createTempDirectory("kartographer-cucumber-dry"),
            worker = Worker(WorkerId("test-worker"), capabilities = setOf("go")),
            executionEnvironment = mockExecutionEnv
        )
        capturedCommands.clear()
        executionResult = task.execute(context)
    }

    @Then("the executed command should start with {string}")
    fun then_command_starts_with(expectedStart: String) {
        val result = executionResult
        assertTrue(result is ExecutionResult.Success<*>)
        val cmd = capturedCommands.firstOrNull()
        assertNotNull(cmd, "No command was generated")
        assertTrue(cmd.startsWith(expectedStart), "Command '$cmd' did not start with '$expectedStart'")
    }

    @Given("a ProtoCompile task named {string} with protoPath {string}, goOut {string}, and files {string}")
    fun given_protocompile_task(name: String, protoPath: String, goOut: String, files: String) {
        val task = ProtoCompile(name)
        task.protoPath = protoPath
        task.goOut = goOut
        task.protoFiles.addAll(files.split(",").map { it.trim() })
        tasks[name] = task
    }

    @When("we dry-run the ProtoCompile task {string}")
    fun when_dry_run_proto(name: String) = runBlocking {
        val task = tasks[name] as ProtoCompile
        val context = ExecutionContext(
            projectDir = projectDir ?: Files.createTempDirectory("kartographer-cucumber-dry"),
            worker = Worker(WorkerId("test-worker"), capabilities = setOf("protoc")),
            executionEnvironment = mockExecutionEnv
        )
        capturedCommands.clear()
        executionResult = task.execute(context)
    }

    @Then("the executed command should end with {string}")
    fun then_command_ends_with(expectedEnd: String) {
        val cmd = capturedCommands.firstOrNull()
        assertNotNull(cmd, "No command was generated")
        assertTrue(cmd.endsWith(expectedEnd), "Command '$cmd' did not end with '$expectedEnd'")
    }

    @Given("a GradleTask named {string} with buildFile {string}, projectDir {string}, using wrapper, and tasks {string}")
    fun given_gradletask(name: String, buildFile: String, projectDirName: String, tasksStr: String) {
        val task = GradleTask(name)
        task.buildFile = buildFile
        task.projectDir = projectDirName
        task.useWrapper = true
        task.tasks.addAll(tasksStr.split(",").map { it.trim() })
        tasks[name] = task
    }

    @When("we dry-run the GradleTask {string}")
    fun when_dry_run_gradle(name: String) = runBlocking {
        val task = tasks[name] as GradleTask
        val context = ExecutionContext(
            projectDir = gradleProjectDir(),
            worker = Worker(WorkerId("test-worker")),
            executionEnvironment = mockExecutionEnv
        )
        capturedCommands.clear()
        executionResult = task.execute(context)
    }

    @Given("a GoBuild task named {string} with environment {string}")
    fun given_gobuild_env(name: String, envStr: String) {
        val task = GoBuild(name)
        envStr.split(",").map { it.trim() }.forEach {
            val parts = it.split("=")
            task.environment[parts[0]] = parts[1]
        }
        tasks[name] = task
    }

    @Given("a GoTest task named {string} with packages {string}")
    fun given_gotest_task(name: String, packagesStr: String) {
        val task = io.kartographer.tasks.go.GoTest(name)
        task.packages.clear()
        task.packages.addAll(packagesStr.split(",").map { it.trim() })
        tasks[name] = task
    }

    @When("we dry-run the GoTest task {string}")
    fun when_dry_run_gotest(name: String) = runBlocking {
        val task = tasks[name] as io.kartographer.tasks.go.GoTest
        val context = ExecutionContext(
            projectDir = projectDir ?: Files.createTempDirectory("kartographer-cucumber-dry"),
            worker = Worker(WorkerId("test-worker"), capabilities = setOf("go")),
            executionEnvironment = mockExecutionEnv
        )
        capturedCommands.clear()
        executionResult = task.execute(context)
    }

    @Given("a GoMod task named {string} with action {string}")
    fun given_gomod_task(name: String, action: String) {
        val task = io.kartographer.tasks.go.GoMod(name)
        task.action = action
        tasks[name] = task
    }

    @When("we dry-run the GoMod task {string}")
    fun when_dry_run_gomod(name: String) = runBlocking {
        val task = tasks[name] as io.kartographer.tasks.go.GoMod
        val context = ExecutionContext(
            projectDir = projectDir ?: Files.createTempDirectory("kartographer-cucumber-dry"),
            worker = Worker(WorkerId("test-worker"), capabilities = setOf("go")),
            executionEnvironment = mockExecutionEnv
        )
        capturedCommands.clear()
        executionResult = task.execute(context)
    }

    @Given("a ProtoCompile task named {string} with goGrpcOut {string}, pythonOut {string}, javaOut {string}, extraArgs {string}, and files {string}")
    fun given_protocompile_complex(name: String, goGrpc: String, pyOut: String, jOut: String, extra: String, files: String) {
        val task = ProtoCompile(name)
        task.goGrpcOut = goGrpc
        task.pythonOut = pyOut
        task.javaOut = jOut
        task.extraArgs.addAll(extra.split(",").map { it.trim() })
        task.protoFiles.addAll(files.split(",").map { it.trim() })
        tasks[name] = task
    }

    @Given("a ProtoCompile task named {string} with no proto files")
    fun given_protocompile_no_files(name: String) {
        val task = ProtoCompile(name)
        tasks[name] = task
    }

    @When("we dry-run the ProtoCompile task {string} and expect failure")
    fun when_dry_run_proto_fail(name: String) = runBlocking {
        val task = tasks[name] as ProtoCompile
        val context = ExecutionContext(
            projectDir = projectDir ?: Files.createTempDirectory("kartographer-cucumber-dry"),
            worker = Worker(WorkerId("test-worker"), capabilities = setOf("protoc")),
            executionEnvironment = mockExecutionEnv
        )
        capturedCommands.clear()
        executionResult = task.execute(context)
    }

    @Then("the task execution should fail with IllegalArgumentException")
    fun then_task_fails_illegal_arg() {
        val res = executionResult
        assertTrue(res is ExecutionResult.Failure<*>, "Expected failure but got $res")
        assertTrue(res.error is IllegalArgumentException, "Expected IllegalArgumentException but got ${res.error}")
    }

    @Given("a GradleTask named {string} with extraArgs {string}, not using wrapper, and tasks {string}")
    fun given_gradletask_extra(name: String, extra: String, tasksStr: String) {
        val task = GradleTask(name)
        task.useWrapper = false
        task.extraArgs.addAll(extra.split(",").map { it.trim() })
        task.tasks.addAll(tasksStr.split(",").map { it.trim() })
        tasks[name] = task
    }

    @Given("a GradleTask named {string} with no tasks")
    fun given_gradletask_no_tasks(name: String) {
        val task = GradleTask(name)
        tasks[name] = task
    }

    @When("we dry-run the GradleTask {string} and expect failure")
    fun when_dry_run_gradle_fail(name: String) = runBlocking {
        val task = tasks[name] as GradleTask
        val context = ExecutionContext(
            projectDir = gradleProjectDir(),
            worker = Worker(WorkerId("test-worker")),
            executionEnvironment = mockExecutionEnv
        )
        capturedCommands.clear()
        executionResult = task.execute(context)
    }

    @Given("a GoTest task named {string} with default packages")
    fun given_gotest_default(name: String) {
        val task = io.kartographer.tasks.go.GoTest(name)
        tasks[name] = task
    }

    @When("we dry-run a custom Go command with no command name")
    fun when_dry_run_custom_go() = runBlocking {
        val context = ExecutionContext(
            projectDir = projectDir ?: Files.createTempDirectory("kartographer-cucumber-dry"),
            worker = Worker(WorkerId("test-worker"), capabilities = setOf("go")),
            executionEnvironment = mockExecutionEnv
        )
        capturedCommands.clear()
        executionResult = context.executeGo {
            arg("version")
        }
    }

    // Step Definitions for the Gradle daemon policy in task_libraries.feature
    @Given("the karto environment sets {string} to {string}")
    fun given_karto_environment(key: String, value: String) {
        environmentOverrides[key] = value
    }

    @Given("the GradleTask {string} uses a throwaway Gradle daemon")
    fun given_gradle_task_uses_throwaway_daemon(name: String) {
        val task = tasks[name] as? GradleTask ?: throw IllegalArgumentException("GradleTask $name not found")
        task.gradleDaemon = GradleDaemonPolicy.Throwaway
    }

    @When("we dry-run the GradleTask {string} under the karto environment")
    fun when_dry_run_gradle_with_environment(name: String) = runBlocking {
        val task = tasks[name] as GradleTask
        val context = ExecutionContext(
            projectDir = gradleProjectDir(),
            environment = System.getenv() + environmentOverrides,
            worker = Worker(WorkerId("test-worker")),
            executionEnvironment = mockExecutionEnv
        )
        capturedCommands.clear()
        executionResult = task.execute(context)
    }

    @Then("the executed command should contain {string}")
    fun then_command_contains(expectedPiece: String) {
        val cmd = capturedCommands.firstOrNull()
        assertNotNull(cmd, "No command was generated")
        assertTrue(expectedPiece in cmd, "Command '$cmd' did not contain '$expectedPiece'")
    }

    @Then("the executed command should not contain {string}")
    fun then_command_does_not_contain(unexpectedPiece: String) {
        val cmd = capturedCommands.firstOrNull()
        assertNotNull(cmd, "No command was generated")
        assertTrue(unexpectedPiece !in cmd, "Command '$cmd' should not contain '$unexpectedPiece'")
    }

    @Then("no command should have been executed")
    fun then_no_command_executed() {
        assertTrue(capturedCommands.isEmpty(), "Expected no command to run, but got $capturedCommands")
    }

    @Then("the task failure message should mention {string}")
    fun then_failure_message_mentions(fragment: String) {
        val res = executionResult as? ExecutionResult.Failure<*>
            ?: throw AssertionError("Expected failure but got $executionResult")
        assertTrue(
            res.error.message?.contains(fragment) == true,
            "Expected failure message to mention '$fragment' but was: ${res.error.message}"
        )
    }
}
