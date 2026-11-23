package io.kartographer.tasks.pulumi

import io.kartographer.core.model.ExecutionContext
import io.kartographer.core.model.ExecutionEnvironment
import io.kartographer.core.model.ExecutionResult
import io.kartographer.core.model.Task
import io.kartographer.core.model.Worker
import io.kartographer.core.model.WorkerId
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/** Records the commands and output directories the task asks for. */
private class PulumiEnv(
    private val stdout: String = "",
    private val exit: Int = 0
) : ExecutionEnvironment {
    val commands = mutableListOf<String>()
    val workingDirs = mutableListOf<String>()

    override suspend fun execute(
        command: String,
        workingDir: String,
        environment: Map<String, String>,
        requiresElevation: Boolean,
        onStdoutLine: ((String) -> Unit)?,
        onStderrLine: ((String) -> Unit)?
    ): Int {
        commands.add(command)
        workingDirs.add(workingDir)
        stdout.lineSequence().filter { it.isNotEmpty() }.forEach { onStdoutLine?.invoke(it) }
        return exit
    }
}

private fun pulumiContext(
    projectDir: Path = Paths.get("").toAbsolutePath(),
    env: ExecutionEnvironment,
    dryRun: Boolean = false
) = ExecutionContext(
    projectDir = projectDir,
    worker = Worker(WorkerId("test-worker"), capabilities = setOf("pulumi")),
    executionEnvironment = env,
    dryRun = dryRun
)

private suspend fun <I : io.kartographer.core.model.InputSet, O : io.kartographer.core.model.OutputSet> Task<I, O>.runIn(
    context: ExecutionContext
): ExecutionResult<O> = execute(context, buildInputs(context))

class PulumiCommandCompositionTest {

    @Test
    fun `the base task previews by default`() = runBlocking {
        val env = PulumiEnv()

        PulumiTask("preview").runIn(pulumiContext(env = env))

        assertEquals(listOf("pulumi preview"), env.commands)
    }

    @Test
    fun `stack cwd arguments and binary are composed in order`() = runBlocking {
        val env = PulumiEnv()
        val task = PulumiTask("preview").apply {
            pulumiBin.set("/opt/pulumi")
            stack.set("prod")
            cwd.set("infra")
            arg("--color", "never")
        }

        task.runIn(pulumiContext(env = env))

        assertEquals(listOf("/opt/pulumi preview --stack prod --cwd infra --color never"), env.commands)
    }

    @Test
    fun `up runs pulumi up`() = runBlocking {
        val env = PulumiEnv()
        val task = PulumiUp("up").apply {
            stack.set("dev")
            arg("--yes")
        }

        task.runIn(pulumiContext(env = env))

        assertEquals(listOf("pulumi up --stack dev --yes"), env.commands)
    }

    @Test
    fun `preview refresh destroy and install each run their verb`() = runBlocking {
        val env = PulumiEnv()

        PulumiPreview("preview").runIn(pulumiContext(env = env))
        PulumiRefresh("refresh").runIn(pulumiContext(env = env))
        PulumiDestroy("destroy").runIn(pulumiContext(env = env))
        PulumiInstall("install").runIn(pulumiContext(env = env))

        assertEquals(
            listOf("pulumi preview", "pulumi refresh", "pulumi destroy", "pulumi install"),
            env.commands
        )
    }

    @Test
    fun `a failing run is reported with its exit code`() = runBlocking {
        val env = PulumiEnv(exit = 2)

        val result = PulumiUp("up").runIn(pulumiContext(env = env))

        assertTrue(result is ExecutionResult.Failure<*>)
        assertEquals(2, (result as ExecutionResult.Failure<*>).exitCode)
    }

    @Test
    fun `build inputs expose the configured properties`() = runBlocking {
        val task = PulumiTask("preview").apply {
            pulumiBin.set("pulumi-beta")
            stack.set("staging")
            cwd.set("platform")
            arg("--diff")
        }

        val inputs = task.buildInputs(pulumiContext(env = PulumiEnv()))

        assertEquals("pulumi-beta", inputs.pulumiBin)
        assertEquals("staging", inputs.stack)
        assertEquals("platform", inputs.cwd)
        assertEquals(listOf("--diff"), inputs.args)
    }
}

class PulumiPackageAddTest {

    @Test
    fun `package add defaults to a terraform provider`() = runBlocking {
        val env = PulumiEnv()
        val task = PulumiPackageAdd("add").apply { source.set("pulumi/pulumiservice") }

        task.runIn(pulumiContext(env = env))

        assertEquals(listOf("pulumi package add terraform-provider pulumi/pulumiservice"), env.commands)
    }

    @Test
    fun `package add passes cwd to the process`() = runBlocking {
        val env = PulumiEnv()
        val projectDir = Files.createTempDirectory("pulumi-package")
        val task = PulumiPackageAdd("add").apply {
            pulumiBin.set("/opt/pulumi")
            kind.set("parameterized")
            source.set("github.com/example/provider")
            cwd.set("infra")
        }

        task.runIn(pulumiContext(projectDir, env))

        assertEquals(
            listOf("/opt/pulumi package add parameterized github.com/example/provider"),
            env.commands
        )
        assertEquals(listOf("infra"), env.workingDirs)
    }

    @Test
    fun `package add without cwd runs in the project directory`() = runBlocking {
        val env = PulumiEnv()
        val projectDir = Files.createTempDirectory("pulumi-package-default")
        val task = PulumiPackageAdd("add").apply { source.set("x/y") }

        task.runIn(pulumiContext(projectDir, env))

        assertEquals(listOf(projectDir.toString()), env.workingDirs)
    }
}

class PulumiStackOutputTest {

    @Test
    fun `stack output runs for the named stack`() = runBlocking {
        val env = PulumiEnv(stdout = """{"endpoint":"https://example.test"}""")
        val task = PulumiStackOutput("output").apply {
            stack.set("prod")
            cwd.set("backend")
        }

        val result = task.runIn(pulumiContext(env = env))

        assertTrue(result is ExecutionResult.Success<*>)
        assertEquals(listOf("pulumi stack output --json --stack prod"), env.commands)
        assertEquals(emptyList<String>(), env.commands.filter { it.contains("--cwd") })
        assertEquals("backend", env.workingDirs.single())
    }

    @Test
    fun `stack output is captured into the requested file`() = runBlocking {
        val env = PulumiEnv(stdout = "line-one\nline-two")
        val projectDir = Files.createTempDirectory("pulumi-output")
        val task = PulumiStackOutput("output").apply {
            stack.set("prod")
            cwd.set("infra")
            outputFile.set("stack.json")
        }

        task.runIn(pulumiContext(projectDir, env))

        val written = projectDir.resolve("infra").resolve("stack.json")
        assertTrue(Files.exists(written))
        assertEquals("line-one\nline-two\n", Files.readString(written))
    }

    @Test
    fun `output file is written relative to the project when cwd is unset`() = runBlocking {
        val env = PulumiEnv(stdout = "{}")
        val projectDir = Files.createTempDirectory("pulumi-output-root")
        val task = PulumiStackOutput("output").apply {
            stack.set("prod")
            outputFile.set("stack.json")
        }

        task.runIn(pulumiContext(projectDir, env))

        assertEquals("{}\n", Files.readString(projectDir.resolve("stack.json")))
    }

    @Test
    fun `no output file means stdout is not captured to disk`() = runBlocking {
        val env = PulumiEnv(stdout = "{}")
        val projectDir = Files.createTempDirectory("pulumi-output-none")
        val task = PulumiStackOutput("output").apply {
            stack.set("prod")
            pulumiBin.set("pulumi-beta")
        }

        task.runIn(pulumiContext(projectDir, env))

        assertEquals(listOf("pulumi-beta stack output --json --stack prod"), env.commands)
        assertFalse(Files.list(projectDir).use { stream -> stream.anyMatch { it.fileName.toString() == "stack.json" } })
    }

    @Test
    fun `a failed capture does not write a file`() = runBlocking {
        val env = PulumiEnv(stdout = "partial", exit = 1)
        val projectDir = Files.createTempDirectory("pulumi-output-failure")
        val task = PulumiStackOutput("output").apply {
            stack.set("prod")
            outputFile.set("stack.json")
        }

        val result = task.runIn(pulumiContext(projectDir, env))

        assertTrue(result is ExecutionResult.Failure<*>)
        assertFalse(Files.exists(projectDir.resolve("stack.json")))
    }

    @Test
    fun `dry run neither runs pulumi nor writes a file`() = runBlocking {
        val env = PulumiEnv(stdout = "{}")
        val projectDir = Files.createTempDirectory("pulumi-output-dry")
        val task = PulumiStackOutput("output").apply {
            stack.set("prod")
            outputFile.set("stack.json")
        }

        val result = task.runIn(pulumiContext(projectDir, env, dryRun = true))

        assertTrue(result is ExecutionResult.Success<*>)
        assertEquals(emptyList<String>(), env.commands)
        assertFalse(Files.exists(projectDir.resolve("stack.json")))
    }

    @Test
    fun `build inputs expose the configured stack and file`() = runBlocking {
        val task = PulumiStackOutput("output").apply {
            stack.set("prod")
            cwd.set("infra")
            outputFile.set("out.json")
        }

        val inputs = task.buildInputs(pulumiContext(env = PulumiEnv()))

        assertEquals("pulumi", inputs.pulumiBin)
        assertEquals("prod", inputs.stack)
        assertEquals("infra", inputs.cwd)
        assertEquals("out.json", inputs.outputFile)
    }
}
