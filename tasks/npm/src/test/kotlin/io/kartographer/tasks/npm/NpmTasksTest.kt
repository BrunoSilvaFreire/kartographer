package io.kartographer.tasks.npm

import io.kartographer.core.model.ExecutionContext
import io.kartographer.core.model.ExecutionEnvironment
import io.kartographer.core.model.ExecutionResult
import io.kartographer.core.model.TopologyRequirement
import io.kartographer.core.model.Worker
import io.kartographer.core.model.WorkerId
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Covers the npm task family: install and run-script verbs, their arguments, environment
 * and working directory, plus the failure mapping. The [ExecutionEnvironment] is faked, so
 * no npm binary is ever executed.
 */
class NpmTasksTest {

    @Test
    fun `install runs npm install in the project directory`() = runBlocking {
        val env = RecordingEnvironment()
        val task = NpmInstall("npm-install")

        val result = task.execute(context(env))

        assertTrue(result is ExecutionResult.Success, result.toString())
        assertEquals(listOf("npm install"), env.commands)
        assertEquals(listOf(WORKDIR.toString()), env.workingDirs)
    }

    @Test
    fun `install forwards its arguments and environment`() = runBlocking {
        val env = RecordingEnvironment()
        val task = NpmInstall("npm-install-args").apply {
            args.addAll(listOf("--omit=dev", "--no-audit"))
            environment["NPM_CONFIG_REGISTRY"] = "https://registry.example"
            workingDir = "web"
        }

        task.execute(context(env))

        assertEquals(listOf("npm install --omit=dev --no-audit"), env.commands)
        assertEquals(listOf("web"), env.workingDirs)
        assertEquals("https://registry.example", env.environments.single()["NPM_CONFIG_REGISTRY"])
    }

    @Test
    fun `run script prepends the script name before extra arguments`() = runBlocking {
        val env = RecordingEnvironment()
        val task = NpmRunScript("npm-build").apply {
            script = "build"
            args.add("--silent")
            workingDir = "web"
        }

        task.execute(context(env))

        assertEquals(listOf("npm run build --silent"), env.commands)
        assertEquals(listOf("web"), env.workingDirs)
    }

    @Test
    fun `run script forwards separator arguments after the script name`() = runBlocking {
        val env = RecordingEnvironment()
        val task = NpmRunScript("npm-test").apply {
            script = "test"
            args.addAll(listOf("--", "--watchAll=false"))
        }

        task.execute(context(env))

        assertEquals(listOf("npm run test -- --watchAll=false"), env.commands)
    }

    @Test
    fun `a blank script is rejected before anything runs`() {
        val env = RecordingEnvironment()
        val task = NpmRunScript("npm-blank").apply { script = "" }

        val error = assertThrows(IllegalArgumentException::class.java) {
            runBlocking { task.execute(context(env)) }
        }

        assertTrue(error.message!!.contains("npm script is required"), error.message)
        assertTrue(env.commands.isEmpty())
    }

    @Test
    fun `a non-zero exit becomes a failure carrying the exit code`() = runBlocking {
        val env = RecordingEnvironment(exitCode = 2)
        val task = NpmInstall("npm-fails")

        val result = task.execute(context(env))

        assertTrue(result is ExecutionResult.Failure, result.toString())
        assertEquals(2, (result as ExecutionResult.Failure).exitCode)
        assertTrue(result.error.message!!.contains("npm install"), result.error.message)
    }

    @Test
    fun `the configured binary is used verbatim`() = runBlocking {
        val env = RecordingEnvironment()
        val task = NpmInstall("npm-alt").apply { npmBin = "npm-cli" }

        task.execute(context(env))

        assertEquals(listOf("npm-cli install"), env.commands)
    }

    @Test
    fun `npm tasks require the node capability`() {
        assertTrue(
            TopologyRequirement.RequiresCapability("node") in NpmInstall("npm-topology").topologyRequirements,
        )
    }

    @Test
    fun `install build inputs round-trip their configuration`() = runBlocking {
        val task = NpmInstall("npm-inputs").apply {
            npmBin = "npm-cli"
            workingDir = "web"
            args.add("ci")
            environment["CI"] = "1"
        }

        val inputs = task.buildInputs(context(RecordingEnvironment()))

        assertEquals("npm-cli", inputs.npmBin)
        assertEquals("web", inputs.workingDir)
        assertEquals(listOf("ci"), inputs.args)
        assertEquals(mapOf("CI" to "1"), inputs.environment)
    }

    private class RecordingEnvironment(private val exitCode: Int = 0) : ExecutionEnvironment {
        val commands = mutableListOf<String>()
        val workingDirs = mutableListOf<String>()
        val environments = mutableListOf<Map<String, String>>()

        override suspend fun execute(
            command: String,
            workingDir: String,
            environment: Map<String, String>,
            requiresElevation: Boolean,
        ): Int {
            commands.add(command)
            workingDirs.add(workingDir)
            environments.add(environment)
            return exitCode
        }
    }

    private fun context(env: ExecutionEnvironment) = ExecutionContext(
        projectDir = WORKDIR,
        environment = emptyMap(),
        worker = WORKER,
        executionEnvironment = env,
    )

    private companion object {
        val WORKDIR: Path = Paths.get("").toAbsolutePath()
        val WORKER = Worker(WorkerId("test-worker"))
    }
}
