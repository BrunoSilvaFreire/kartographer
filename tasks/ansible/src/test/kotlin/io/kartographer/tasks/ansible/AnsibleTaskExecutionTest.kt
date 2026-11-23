package io.kartographer.tasks.ansible

import io.kartographer.core.model.ExecutionContext
import io.kartographer.core.model.ExecutionEnvironment
import io.kartographer.core.model.ExecutionResult
import io.kartographer.core.model.OutputSet
import io.kartographer.core.model.Task
import io.kartographer.core.model.Worker
import io.kartographer.core.model.WorkerId
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/** Records the command and working directory, answering with a canned exit code. */
private class AnsibleEnv(private val exit: Int = 0) : ExecutionEnvironment {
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
        return exit
    }
}

private fun ansibleContext(
    projectDir: Path = Files.createTempDirectory("ansible-test"),
    env: ExecutionEnvironment,
    dryRun: Boolean = false
) = ExecutionContext(
    projectDir = projectDir,
    worker = Worker(WorkerId("test-worker"), capabilities = setOf("ansible")),
    executionEnvironment = env,
    dryRun = dryRun
)

private suspend fun <I : io.kartographer.core.model.InputSet, O : OutputSet> Task<I, O>.runWith(
    context: ExecutionContext
): ExecutionResult<O> = execute(context, buildInputs(context))

@Suppress("UNCHECKED_CAST")
private fun <O : OutputSet> assertFailure(result: ExecutionResult<O>): ExecutionResult.Failure<O> {
    assertTrue(result is ExecutionResult.Failure<*>, "expected failure but was $result")
    return result as ExecutionResult.Failure<O>
}

class AnsiblePlaybookRunExecutionTest {

    @Test
    fun `a minimal playbook run uses the default binary`() = runBlocking {
        val env = AnsibleEnv()
        val task = AnsiblePlaybookRun("playbook").apply { playbook.set("site.yml") }

        val result = task.runWith(ansibleContext(env = env))

        assertTrue(result is ExecutionResult.Success<*>)
        assertEquals(listOf("ansible-playbook site.yml"), env.commands)
    }

    @Test
    fun `inventory tags and arguments are composed in order`() = runBlocking {
        val env = AnsibleEnv()
        val task = AnsiblePlaybookRun("playbook").apply {
            playbook.set("site.yml")
            inventory.set("inventory/hosts.ini")
            tags += listOf("deploy", "restart")
            arg("--check", "--diff")
        }

        task.runWith(ansibleContext(env = env))

        assertEquals(
            listOf("ansible-playbook site.yml -i inventory/hosts.ini --tags deploy,restart --check --diff"),
            env.commands
        )
    }

    @Test
    fun `a single extra variable needs no quoting`() = runBlocking {
        val env = AnsibleEnv()
        val task = AnsiblePlaybookRun("playbook").apply {
            playbook.set("site.yml")
            extraVars["env"] = "production"
        }

        task.runWith(ansibleContext(env = env))

        assertEquals(listOf("ansible-playbook site.yml --extra-vars env=production"), env.commands)
    }

    @Test
    fun `several extra variables are passed as one joined argument`() = runBlocking {
        val env = AnsibleEnv()
        val task = AnsiblePlaybookRun("playbook").apply {
            playbook.set("site.yml")
            extraVars["env"] = "production"
            extraVars["version"] = "1.2.3"
        }

        task.runWith(ansibleContext(env = env))

        val command = env.commands.single()
        assertTrue(command.startsWith("ansible-playbook site.yml --extra-vars "))
        assertTrue(command.contains("env=production"))
        assertTrue(command.contains("version=1.2.3"))
    }

    @Test
    fun `a custom binary and working directory are honoured`() = runBlocking {
        val env = AnsibleEnv()
        val task = AnsiblePlaybookRun("playbook").apply {
            playbook.set("deploy/site.yml")
            ansibleBin.set("/opt/venv/bin/ansible-playbook")
            workingDir.set("ansible")
        }

        task.runWith(ansibleContext(env = env))

        assertEquals(listOf("/opt/venv/bin/ansible-playbook deploy/site.yml"), env.commands)
        assertEquals(listOf("ansible"), env.workingDirs)
    }

    @Test
    fun `a failing playbook run is a failure result`() = runBlocking {
        val env = AnsibleEnv(exit = 2)
        val task = AnsiblePlaybookRun("playbook").apply { playbook.set("site.yml") }

        val failure = assertFailure(task.runWith(ansibleContext(env = env)))

        assertEquals(2, failure.exitCode)
        assertTrue(failure.error.message!!.contains("ansible-playbook site.yml"))
    }

    @Test
    fun `build inputs default optional fields to null`() = runBlocking {
        val task = AnsiblePlaybookRun("playbook").apply { playbook.set("site.yml") }

        val inputs = task.buildInputs(ansibleContext(env = AnsibleEnv()))

        assertEquals("site.yml", inputs.playbook)
        assertNull(inputs.inventory)
        assertNull(inputs.workingDir)
        assertEquals("ansible-playbook", inputs.ansibleBin)
        assertEquals(emptyMap<String, String>(), inputs.extraVars)
        assertEquals(emptyList<String>(), inputs.tags)
        assertEquals(emptyList<String>(), inputs.args)
    }

    @Test
    fun `dry run does not execute the playbook`() = runBlocking {
        val env = AnsibleEnv()
        val task = AnsiblePlaybookRun("playbook").apply { playbook.set("site.yml") }

        val result = task.runWith(ansibleContext(env = env, dryRun = true))

        assertTrue(result is ExecutionResult.Success<*>)
        assertEquals(emptyList<String>(), env.commands)
    }
}

class AnsibleGalaxyInstallExecutionTest {

    @Test
    fun `default requirements install with the default binary`() = runBlocking {
        val env = AnsibleEnv()

        val result = AnsibleGalaxyInstall("galaxy").runWith(ansibleContext(env = env))

        assertTrue(result is ExecutionResult.Success<*>)
        assertEquals(listOf("ansible-galaxy collection install -r requirements.yml"), env.commands)
    }

    @Test
    fun `a custom binary requirements file and directory are honoured`() = runBlocking {
        val env = AnsibleEnv()
        val task = AnsibleGalaxyInstall("galaxy").apply {
            ansibleGalaxyBin.set("/opt/venv/bin/ansible-galaxy")
            requirements.set("galaxy/requirements.yml")
            workingDir.set("ansible")
        }

        task.runWith(ansibleContext(env = env))

        assertEquals(listOf("/opt/venv/bin/ansible-galaxy collection install -r galaxy/requirements.yml"), env.commands)
        assertEquals(listOf("ansible"), env.workingDirs)
    }

    @Test
    fun `a failing install is a failure result`() = runBlocking {
        val env = AnsibleEnv(exit = 1)

        val failure = assertFailure(AnsibleGalaxyInstall("galaxy").runWith(ansibleContext(env = env)))

        assertEquals(1, failure.exitCode)
    }
}

class AnsibleCommandTaskExecutionTest {

    @Test
    fun `inventory lists in yaml`() = runBlocking {
        val env = AnsibleEnv()

        AnsibleInventory("inventory").runWith(ansibleContext(env = env))

        assertEquals(listOf("ansible-inventory --list --yaml"), env.commands)
    }

    @Test
    fun `inventory extra arguments follow the defaults`() = runBlocking {
        val env = AnsibleEnv()
        val task = AnsibleInventory("inventory").apply {
            args += "--host"
            workingDir.set("ansible")
        }

        task.runWith(ansibleContext(env = env))

        assertEquals(listOf("ansible-inventory --list --yaml --host"), env.commands)
        assertEquals(listOf("ansible"), env.workingDirs)
    }

    @Test
    fun `ping uses the ansible module form`() = runBlocking {
        val env = AnsibleEnv()

        AnsiblePing("ping").runWith(ansibleContext(env = env))

        assertEquals(listOf("ansible all -m ping"), env.commands)
    }

    @Test
    fun `a failing command is a failure result`() = runBlocking {
        val env = AnsibleEnv(exit = 4)

        val failure = assertFailure(AnsiblePing("ping").runWith(ansibleContext(env = env)))

        assertEquals(4, failure.exitCode)
    }
}

class AnsibleCheckExecutionTest {

    @Test
    fun `check verifies the playbook and collections`() = runBlocking {
        val env = AnsibleEnv()

        val result = AnsibleCheck("check").runWith(ansibleContext(env = env))

        assertTrue(result is ExecutionResult.Success<*>)
        assertEquals(
            listOf(
                "ansible-playbook --version",
                "ansible-galaxy collection list"
            ),
            env.commands
        )
    }

    @Test
    fun `check applies the working directory to both commands`() = runBlocking {
        val env = AnsibleEnv()
        val task = AnsibleCheck("check").apply { workingDir.set("ansible") }

        task.runWith(ansibleContext(env = env))

        assertEquals(listOf("ansible", "ansible"), env.workingDirs)
    }

    @Test
    fun `a failing version probe stops before listing collections`() = runBlocking {
        val env = AnsibleEnv(exit = 3)
        val task = AnsibleCheck("check").apply { workingDir.set("ansible") }

        val failure = assertFailure(task.runWith(ansibleContext(env = env)))

        assertEquals(3, failure.exitCode)
        assertEquals(1, env.commands.size)
    }

    @Test
    fun `dry run executes neither probe`() = runBlocking {
        val env = AnsibleEnv()

        val result = AnsibleCheck("check").runWith(ansibleContext(env = env, dryRun = true))

        assertTrue(result is ExecutionResult.Success<*>)
        assertEquals(emptyList<String>(), env.commands)
    }
}
