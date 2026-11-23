package io.kartographer.tasks.gradle

import io.kartographer.core.gradle.GradleDaemonPolicy
import io.kartographer.core.model.ExecutionEnvironment
import io.kartographer.core.model.ExecutionContext
import io.kartographer.core.model.ExecutionResult
import io.kartographer.core.model.Worker
import io.kartographer.core.model.WorkerId
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission

class GradleTasksTest {

    @TempDir
    lateinit var projectDir: Path

    /**
     * Every wrapper-based test needs a real `./gradlew` next to the working directory: the task
     * now checks for it before shelling out, exactly as it would on a user's machine.
     */
    @BeforeEach
    fun createWrapper() {
        val wrapper = projectDir.resolve("gradlew")
        Files.writeString(wrapper, "#!/bin/sh\nexit 0\n")
        runCatching {
            Files.setPosixFilePermissions(
                wrapper,
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                ),
            )
        }
    }

    private class RecordingEnvironment(private val exitCode: Int = 0) : ExecutionEnvironment {
        val commands = mutableListOf<String>()
        var requiresElevation: Boolean? = null

        override suspend fun execute(
            command: String,
            workingDir: String,
            environment: Map<String, String>,
            requiresElevation: Boolean,
        ): Int {
            commands.add(command)
            this.requiresElevation = requiresElevation
            return exitCode
        }
    }

    private fun context(
        environment: Map<String, String> = emptyMap(),
        executionEnvironment: ExecutionEnvironment = RecordingEnvironment(),
        workingDir: Path = projectDir,
        dryRun: Boolean = false,
    ) = ExecutionContext(
        projectDir = workingDir,
        environment = environment,
        worker = Worker(WorkerId("test-worker")),
        executionEnvironment = executionEnvironment,
        dryRun = dryRun,
    )

    @Test
    fun `buildInputs snapshots the configured task`() = runBlocking {
        val task = GradleTask("assemble").apply {
            tasks.add("build")
            tasks.add("test")
            buildFile = "custom.gradle.kts"
            projectDir = "subproject"
            useWrapper = false
            extraArgs.add("--stacktrace")
        }

        val inputs = task.buildInputs(context())

        assertEquals(listOf("build", "test"), inputs.tasks)
        assertEquals("custom.gradle.kts", inputs.buildFile)
        assertEquals("subproject", inputs.projectDir)
        assertEquals(false, inputs.useWrapper)
        assertEquals(listOf("--stacktrace"), inputs.extraArgs)
    }

    @Test
    fun `the wrapper is used by default and extra flags follow the daemon policy`() = runBlocking {
        val environment = RecordingEnvironment()
        val task = GradleTask("assemble").apply { tasks.add("assemble") }

        val result = task.execute(context(executionEnvironment = environment))

        assertInstanceOf(ExecutionResult.Success::class.java, result)
        assertEquals(
            listOf("./gradlew -Dorg.gradle.daemon.idletimeout=600000 assemble"),
            environment.commands,
        )
    }

    @Test
    fun `without the wrapper the gradle executable is used`() = runBlocking {
        val environment = RecordingEnvironment()
        val task = GradleTask("assemble").apply {
            tasks.add("assemble")
            useWrapper = false
        }

        task.execute(context(executionEnvironment = environment))

        assertEquals(
            listOf("gradle -Dorg.gradle.daemon.idletimeout=600000 assemble"),
            environment.commands,
        )
    }

    @Test
    fun `build file and project directory flags precede extra arguments and tasks`() = runBlocking {
        val environment = RecordingEnvironment()
        val task = GradleTask("assemble").apply {
            tasks.add("publish")
            buildFile = "custom.gradle.kts"
            projectDir = "module"
            useWrapper = false
            extraArgs.add("--stacktrace")
            extraArgs.add("--info")
        }

        task.execute(context(executionEnvironment = environment))

        assertEquals(
            listOf(
                "gradle -Dorg.gradle.daemon.idletimeout=600000 " +
                    "-b custom.gradle.kts -p module --stacktrace --info publish",
            ),
            environment.commands,
        )
    }

    @Test
    fun `the throwaway daemon policy is read from the environment`() = runBlocking {
        val environment = RecordingEnvironment()
        val task = GradleTask("assemble").apply { tasks.add("assemble") }

        task.execute(
            context(
                environment = mapOf(GradleDaemonPolicy.ENV to "throwaway"),
                executionEnvironment = environment,
            ),
        )

        assertEquals(listOf("./gradlew --no-daemon assemble"), environment.commands)
    }

    @Test
    fun `a numeric daemon policy keeps a daemon alive for that many minutes`() = runBlocking {
        val environment = RecordingEnvironment()
        val task = GradleTask("assemble").apply { tasks.add("assemble") }

        task.execute(
            context(
                environment = mapOf(GradleDaemonPolicy.ENV to "30"),
                executionEnvironment = environment,
            ),
        )

        assertEquals(
            listOf("./gradlew -Dorg.gradle.daemon.idletimeout=1800000 assemble"),
            environment.commands,
        )
    }

    @Test
    fun `a per-task daemon policy overrides the environment`() = runBlocking {
        val environment = RecordingEnvironment()
        val task = GradleTask("assemble").apply {
            tasks.add("assemble")
            gradleDaemon = GradleDaemonPolicy.KeepAlive(2)
        }

        task.execute(
            context(
                environment = mapOf(GradleDaemonPolicy.ENV to "throwaway"),
                executionEnvironment = environment,
            ),
        )

        assertEquals(
            listOf("./gradlew -Dorg.gradle.daemon.idletimeout=120000 assemble"),
            environment.commands,
        )
    }

    @Test
    fun `an invalid daemon policy fails without running gradle`() = runBlocking {
        val environment = RecordingEnvironment()
        val task = GradleTask("assemble").apply { tasks.add("assemble") }

        val result = task.execute(
            context(
                environment = mapOf(GradleDaemonPolicy.ENV to "sometimes"),
                executionEnvironment = environment,
            ),
        )

        val failure = assertInstanceOf(ExecutionResult.Failure::class.java, result)
        assertEquals(
            "KARTOGRAPHER_GRADLE_DAEMON must be 'throwaway' or a positive number of minutes, " +
                "got 'sometimes'",
            failure.error.message,
        )
        assertNull(failure.exitCode)
        assertTrue(environment.commands.isEmpty())
    }

    @Test
    fun `no tasks is rejected before anything is executed`() = runBlocking {
        val environment = RecordingEnvironment()
        val task = GradleTask("assemble")

        val result = task.execute(context(executionEnvironment = environment))

        val failure = assertInstanceOf(ExecutionResult.Failure::class.java, result)
        assertInstanceOf(IllegalArgumentException::class.java, failure.error)
        assertEquals(
            "No gradle tasks specified for GradleTask 'assemble'",
            failure.error.message,
        )
        assertTrue(environment.commands.isEmpty())
    }

    @Test
    fun `a non-zero exit code becomes a failure carrying the exit code`() = runBlocking {
        val environment = RecordingEnvironment(exitCode = 3)
        val task = GradleTask("assemble").apply { tasks.add("assemble") }

        val result = task.execute(context(executionEnvironment = environment))

        val failure = assertInstanceOf(ExecutionResult.Failure::class.java, result)
        assertEquals(3, failure.exitCode)
        assertTrue(failure.error.message!!.contains("exit code 3"))
    }

    @Test
    fun `a missing wrapper fails before executing anything and names the path`() = runBlocking {
        val environment = RecordingEnvironment()
        val withoutWrapper = Files.createDirectory(projectDir.resolve("no-wrapper"))
        val task = GradleTask("assemble").apply { tasks.add("assemble") }

        val result = task.execute(
            context(executionEnvironment = environment, workingDir = withoutWrapper)
        )

        val failure = assertInstanceOf(ExecutionResult.Failure::class.java, result)
        assertTrue(environment.commands.isEmpty())
        val message = failure.error.message!!
        assertTrue(message.contains(withoutWrapper.resolve("gradlew").toString()), message)
        assertTrue(message.contains("gradle wrapper"), message)
        assertTrue(message.contains("useWrapper = false"), message)
        assertNull(failure.exitCode)
    }

    @Test
    fun `a non-executable wrapper asks for chmod instead of failing in the shell`() = runBlocking {
        assumeTrue(!System.getProperty("os.name").lowercase().contains("win"))
        val wrapper = projectDir.resolve("gradlew")
        runCatching {
            Files.setPosixFilePermissions(
                wrapper,
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            )
        }
        assumeTrue(!Files.isExecutable(wrapper))

        val environment = RecordingEnvironment()
        val task = GradleTask("assemble").apply { tasks.add("assemble") }

        val result = task.execute(context(executionEnvironment = environment))

        val failure = assertInstanceOf(ExecutionResult.Failure::class.java, result)
        assertTrue(environment.commands.isEmpty())
        assertTrue(failure.error.message!!.contains("chmod +x"), failure.error.message)
    }

    @Test
    fun `a dry run reports the command line without requiring the wrapper`() = runBlocking {
        val environment = RecordingEnvironment()
        val withoutWrapper = Files.createDirectory(projectDir.resolve("dry"))
        val task = GradleTask("assemble").apply { tasks.add("assemble") }

        val result = task.execute(
            context(
                executionEnvironment = environment,
                workingDir = withoutWrapper,
                dryRun = true,
            )
        )

        assertInstanceOf(ExecutionResult.Success::class.java, result)
        assertTrue(environment.commands.isEmpty())
    }
}
