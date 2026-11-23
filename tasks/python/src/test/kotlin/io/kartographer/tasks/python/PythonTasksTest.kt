package io.kartographer.tasks.python

import io.kartographer.core.model.ExecutionContext
import io.kartographer.core.model.ExecutionEnvironment
import io.kartographer.core.model.ExecutionResult
import io.kartographer.core.model.TopologyRequirement
import io.kartographer.core.model.Worker
import io.kartographer.core.model.WorkerId
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Covers the Python task family: the command spec, the generic exec task, venv creation
 * and the Poetry verbs. Every test fakes the [ExecutionEnvironment], so no python binary
 * is ever started.
 */
class PythonTasksTest {

    @Test
    fun `a spec without a venv uses the configured interpreter`() {
        val spec = PythonSpec().apply {
            pythonBin = "python3.12"
            scriptPath = "tools/report.py"
            arg("--verbose", "today")
        }

        assertEquals("python3.12 tools/report.py --verbose today", spec.buildCommandLine())
    }

    @Test
    fun `a venv spec runs through the venv interpreter`() {
        val spec = PythonSpec().apply {
            venv = ".venv"
            pythonBin = "python3"
            scriptPath = "tools/report.py"
        }

        assertEquals(".venv/bin/python tools/report.py", spec.buildCommandLine())
    }

    @Test
    fun `module mode wins over script mode and keeps the arguments`() {
        val spec = PythonSpec().apply {
            moduleName = "pytest"
            scriptPath = "ignored.py"
            arg("-q", "tests")
        }

        assertEquals("python3 -m pytest -q tests", spec.buildCommandLine())
    }

    @Test
    fun `a bare spec runs the default interpreter with no arguments`() {
        assertEquals("python3", PythonSpec().buildCommandLine())
    }

    @Test
    fun `the exec task emits command arguments environment and working dir`() = runBlocking {
        val env = RecordingEnvironment()
        val task = PythonExecTask("py-run").apply {
            scriptPath.set("scripts/job.py")
            arg("--limit", "5")
            environment["PYTHONUNBUFFERED"] = "1"
            workingDir.set("scripts")
        }

        val result = task.execute(context(env))

        assertTrue(result is ExecutionResult.Success, result.toString())
        assertEquals(listOf("python3 scripts/job.py --limit 5"), env.commands)
        assertEquals(listOf("scripts"), env.workingDirs)
        assertEquals("1", env.environments.single()["PYTHONUNBUFFERED"])
    }

    @Test
    fun `the exec task honours a venv interpreter and module invocation`() = runBlocking {
        val env = RecordingEnvironment()
        val task = PythonExecTask("py-module").apply {
            venv.set(".venv")
            moduleName.set("pytest")
            arg("-q")
        }

        task.execute(context(env))

        assertEquals(listOf(".venv/bin/python -m pytest -q"), env.commands)
    }

    @Test
    fun `a non-zero exit becomes a failure carrying the exit code`() = runBlocking {
        val env = RecordingEnvironment(exitCode = 4)
        val task = PythonExecTask("py-fails").apply { scriptPath.set("job.py") }

        val result = task.execute(context(env))

        assertTrue(result is ExecutionResult.Failure, result.toString())
        assertEquals(4, (result as ExecutionResult.Failure).exitCode)
        assertTrue(result.error.message!!.contains("job.py"), result.error.message)
    }

    @Test
    fun `a missing interpreter surfaces as the environment's failure`() = runBlocking {
        // A missing python binary is not detected up front: the environment reports the
        // spawn failure as a non-zero exit and the task maps it like any other failure.
        val env = RecordingEnvironment(exitCode = 127)
        val task = PythonExecTask("py-missing").apply { pythonBin.set("python-does-not-exist") }

        val result = task.execute(context(env))

        assertTrue(result is ExecutionResult.Failure, result.toString())
        assertEquals(127, (result as ExecutionResult.Failure).exitCode)
        assertEquals(listOf("python-does-not-exist"), env.commands)
    }

    @Test
    fun `stdout and stderr taps are handed to the execution environment`() = runBlocking {
        val env = RecordingEnvironment()
        val task = PythonExecTask("py-streams").apply {
            scriptPath.set("job.py")
            onStdoutLine = { env.stdout.add(it) }
            onStderrLine = { env.stderr.add(it) }
        }

        task.execute(context(env))

        env.emitStdout("working")
        env.emitStderr("warning")
        assertEquals(listOf("working"), env.stdout)
        assertEquals(listOf("warning"), env.stderr)
    }

    @Test
    fun `the exec task requires the python capability`() {
        val task = PythonExecTask("py-topology")

        assertTrue(TopologyRequirement.RequiresCapability("python") in task.topologyRequirements)
    }

    @Test
    fun `the exec task build inputs round-trip every field`() = runBlocking {
        val task = PythonExecTask("py-inputs").apply {
            venv.set(".venv")
            scriptPath.set("job.py")
            moduleName.set("job")
            pythonBin.set("python3.11")
            workingDir.set("scripts")
            arg("--x")
            environment["A"] = "B"
        }

        val inputs = task.buildInputs(context(RecordingEnvironment()))

        assertEquals(".venv", inputs.venv)
        assertEquals("job.py", inputs.scriptPath)
        assertEquals("job", inputs.moduleName)
        assertEquals("python3.11", inputs.pythonBin)
        assertEquals("scripts", inputs.workingDir)
        assertEquals(listOf("--x"), inputs.args)
        assertEquals(mapOf("A" to "B"), inputs.environment)
    }

    @Test
    fun `venv creation upgrades pip and installs the requirements file`() = runBlocking {
        val env = RecordingEnvironment()
        val task = PythonVenv("venv").apply {
            pythonBin = "python3.11"
            venv = ".venv"
            requirements = "requirements.txt"
            upgradePip = true
        }

        val result = task.execute(context(env))

        assertTrue(result is ExecutionResult.Success, result.toString())
        assertEquals(
            listOf(
                "python3.11 -m venv .venv",
                ".venv/bin/pip install --upgrade pip",
                ".venv/bin/pip install -r requirements.txt",
            ),
            env.commands,
        )
    }

    @Test
    fun `venv creation without requirements ends after the venv step`() = runBlocking {
        val env = RecordingEnvironment()
        val task = PythonVenv("venv-noreqs").apply { requirements = null }

        val result = task.execute(context(env))

        assertTrue(result is ExecutionResult.Success, result.toString())
        assertEquals(listOf("python3 -m venv .venv"), env.commands)
    }

    @Test
    fun `a failed venv creation stops before pip runs`() = runBlocking {
        val env = RecordingEnvironment(exitCode = 9)
        val task = PythonVenv("venv-fails")

        val result = task.execute(context(env))

        assertTrue(result is ExecutionResult.Failure, result.toString())
        assertEquals(9, (result as ExecutionResult.Failure).exitCode)
        assertEquals(1, env.commands.size)
    }

    @Test
    fun `a failed pip upgrade stops before requirements are installed`() = runBlocking {
        val env = RecordingEnvironment(failOnCommand = "install --upgrade")
        val task = PythonVenv("venv-upgrade-fails").apply { upgradePip = true }

        val result = task.execute(context(env))

        assertTrue(result is ExecutionResult.Failure, result.toString())
        assertEquals(
            listOf("python3 -m venv .venv", ".venv/bin/pip install --upgrade pip"),
            env.commands,
        )
    }

    @Test
    fun `a failed requirements install is reported`() = runBlocking {
        val env = RecordingEnvironment(failOnCommand = "install -r")
        val task = PythonVenv("venv-reqs-fails")

        val result = task.execute(context(env))

        assertTrue(result is ExecutionResult.Failure, result.toString())
        assertEquals(2, env.commands.size)
    }

    @Test
    fun `venv build inputs round-trip their configuration`() = runBlocking {
        val task = PythonVenv("venv-inputs").apply {
            pythonBin = "python3.11"
            venv = ".env"
            requirements = "requirements-dev.txt"
            upgradePip = true
        }

        val inputs = task.buildInputs(context(RecordingEnvironment()))

        assertEquals("python3.11", inputs.pythonBin)
        assertEquals(".env", inputs.venv)
        assertEquals("requirements-dev.txt", inputs.requirements)
        assertEquals(true, inputs.upgradePip)
    }

    @Test
    fun `poetry check and build keep their verbs and arguments`() = runBlocking {
        val env = RecordingEnvironment()
        val check = PoetryCheck("poetry-check").apply {
            poetryBin = "poetry2"
            args.add("--lock")
            workingDir = "service"
        }
        val build = PoetryBuild("poetry-build")

        check.execute(context(env))
        build.execute(context(env))

        assertEquals(listOf("poetry2 check --lock", "poetry build"), env.commands)
        assertEquals(listOf("service", WORKDIR.toString()), env.workingDirs)
    }

    @Test
    fun `poetry build inputs carry the binary working dir and args`() = runBlocking {
        val task = PoetryBuild("poetry-inputs").apply {
            poetryBin = "poetry2"
            workingDir = "service"
            args.addAll(listOf("--format", "wheel"))
        }

        val inputs = task.buildInputs(context(RecordingEnvironment()))

        assertEquals("poetry2", inputs.poetryBin)
        assertEquals("service", inputs.workingDir)
        assertEquals(listOf("--format", "wheel"), inputs.args)
    }

    private class RecordingEnvironment(
        private val exitCode: Int = 0,
        private val failOnCommand: String? = null,
    ) : ExecutionEnvironment {
        val commands = mutableListOf<String>()
        val workingDirs = mutableListOf<String>()
        val environments = mutableListOf<Map<String, String>>()
        val stdout = mutableListOf<String>()
        val stderr = mutableListOf<String>()
        private var onStdout: ((String) -> Unit)? = null
        private var onStderr: ((String) -> Unit)? = null

        override suspend fun execute(
            command: String,
            workingDir: String,
            environment: Map<String, String>,
            requiresElevation: Boolean,
            onStdoutLine: ((String) -> Unit)?,
            onStderrLine: ((String) -> Unit)?,
        ): Int {
            commands.add(command)
            workingDirs.add(workingDir)
            environments.add(environment)
            onStdout = onStdoutLine
            onStderr = onStderrLine
            return when {
                failOnCommand != null && command.contains(failOnCommand) -> 1
                else -> exitCode
            }
        }

        fun emitStdout(line: String) = onStdout?.invoke(line) ?: Unit
        fun emitStderr(line: String) = onStderr?.invoke(line) ?: Unit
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
