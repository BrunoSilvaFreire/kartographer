package io.kartographer.tasks.containers

import io.kartographer.core.model.ExecutionContext
import io.kartographer.core.model.ExecutionEnvironment
import io.kartographer.core.model.ExecutionResult
import io.kartographer.core.model.Worker
import io.kartographer.core.model.WorkerId
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Covers the command lines produced by the container task verbs that only wrap an
 * [ExecutionEnvironment]: run, compose, and the image maintenance tasks.
 *
 * Every test fakes the environment, so no docker/nerdctl binary is ever invoked.
 */
class ContainerCommandTest {

    @Test
    fun `container run emits every flag in order`() = runBlocking {
        val env = RecordingEnvironment()
        val task = ContainerRun("run-full").apply {
            image.set("registry.example/image:release")
            containerClient.set(ContainerClient.NERDCTL)
            remove = true
            interactive = true
            ports.add("8080:80")
            volumes.add("data:/data")
            entrypoint = "sh"
            environment["FOO"] = "bar"
            args.addAll(listOf("-c", "--verbose"))
        }

        val result = task.execute(ExecutionContext(projectDir = WORKDIR, worker = WORKER, executionEnvironment = env))

        assertTrue(result is ExecutionResult.Success, result.toString())
        assertEquals(
            listOf(
                "nerdctl run --rm -it -p 8080:80 -v data:/data --entrypoint sh " +
                    "-e FOO=bar registry.example/image:release -c --verbose",
            ),
            env.commands,
        )
        assertTrue(env.commands.single().contains("-e FOO=bar"), env.commands.single())
        assertEquals(false, env.elevations.single())
    }

    @Test
    fun `container run without optional flags is a plain docker run`() = runBlocking {
        val env = RecordingEnvironment()
        val task = ContainerRun("run-plain").apply {
            image.set("alpine")
            remove = false
        }

        task.execute(ExecutionContext(projectDir = WORKDIR, worker = WORKER, executionEnvironment = env))

        assertEquals(listOf("docker run alpine"), env.commands)
    }

    @Test
    fun `rootful run asks the exec environment to elevate`() = runBlocking {
        val env = RecordingEnvironment()
        val task = ContainerRun("run-rootful").apply {
            image.set("alpine")
            containerClient.set(ContainerClient.NERDCTL_ROOTFUL)
        }

        task.execute(ExecutionContext(projectDir = WORKDIR, worker = WORKER, executionEnvironment = env))

        assertEquals(listOf("sudo nerdctl run --rm alpine"), env.commands)
        assertEquals(true, env.elevations.single())
        assertTrue(task.requiresElevation)
    }

    @Test
    fun `compose up carries files services flags working dir and environment`() = runBlocking {
        val env = RecordingEnvironment()
        val task = ContainerComposeUp("compose-up").apply {
            files.addAll(listOf("compose.yml", "compose.prod.yml"))
            services.addAll(listOf("api", "db"))
            build = true
            wait = true
            workingDir = "deploy"
            environment["STACK"] = "prod"
        }

        task.execute(ExecutionContext(projectDir = WORKDIR, worker = WORKER, executionEnvironment = env))

        assertEquals(
            listOf("docker compose -f compose.yml -f compose.prod.yml up -d --build --wait api db"),
            env.commands,
        )
        assertEquals(listOf("deploy"), env.workingDirs)
        assertEquals("prod", env.environments.single()["STACK"])
    }

    @Test
    fun `compose down and ps keep their own verbs and omit detach`() = runBlocking {
        val env = RecordingEnvironment()
        val down = ContainerComposeDown("compose-down").apply { services.add("api") }
        val ps = ContainerComposePs("compose-ps").apply { containerClient.set(ContainerClient.NERDCTL) }

        down.execute(ExecutionContext(projectDir = WORKDIR, worker = WORKER, executionEnvironment = env))
        ps.execute(ExecutionContext(projectDir = WORKDIR, worker = WORKER, executionEnvironment = env))

        assertEquals(listOf("docker compose down api", "nerdctl compose ps"), env.commands)
    }

    @Test
    fun `rootful compose elevates the whole invocation`() = runBlocking {
        val env = RecordingEnvironment()
        val task = ContainerComposeUp("compose-rootful").apply {
            containerClient.set(ContainerClient.NERDCTL_ROOTFUL)
        }

        task.execute(ExecutionContext(projectDir = WORKDIR, worker = WORKER, executionEnvironment = env))

        assertEquals(listOf("sudo nerdctl compose up -d"), env.commands)
        assertEquals(true, env.elevations.single())
    }

    @Test
    fun `remove images forces removal of every named image`() = runBlocking {
        val env = RecordingEnvironment()
        val task = ContainerRemoveImages("rmi").apply {
            containerClient.set(ContainerClient.NERDCTL)
            images.addAll(listOf("one:1", "two:2"))
        }

        task.execute(ExecutionContext(projectDir = WORKDIR, worker = WORKER, executionEnvironment = env))

        assertEquals(listOf("nerdctl rmi --force one:1 two:2"), env.commands)
    }

    @Test
    fun `list images can be filtered by the configured names`() = runBlocking {
        val env = RecordingEnvironment()
        val task = ContainerListImages("images").apply { images.add("registry.example/image") }

        task.execute(ExecutionContext(projectDir = WORKDIR, worker = WORKER, executionEnvironment = env))

        assertEquals(listOf("docker images registry.example/image"), env.commands)
    }

    @Test
    fun `container run build inputs round-trip their configuration`() = runBlocking {
        val task = ContainerRun("run-inputs").apply {
            image.set("alpine")
            interactive = true
            ports.add("80:80")
            volumes.add("v:/v")
            environment["A"] = "B"
            args.add("sh")
        }

        val inputs = task.buildInputs(ExecutionContext(projectDir = WORKDIR, worker = WORKER))

        assertEquals("alpine", inputs.image)
        assertEquals(true, inputs.remove)
        assertEquals(true, inputs.interactive)
        assertEquals(listOf("80:80"), inputs.ports)
        assertEquals(listOf("v:/v"), inputs.volumes)
        assertEquals(mapOf("A" to "B"), inputs.environment)
        assertEquals(listOf("sh"), inputs.args)
    }

    @Test
    fun `compose build inputs round-trip their configuration`() = runBlocking {
        val task = ContainerComposeDown("compose-inputs").apply {
            containerClient.set(ContainerClient.NERDCTL)
            files.add("compose.yml")
            services.add("api")
            build = true
            wait = true
            workingDir = "deploy"
            environment["A"] = "B"
        }

        val inputs = task.buildInputs(ExecutionContext(projectDir = WORKDIR, worker = WORKER))

        assertEquals(ContainerClient.NERDCTL, inputs.containerClient)
        assertEquals(listOf("compose.yml"), inputs.files)
        assertEquals(listOf("api"), inputs.services)
        assertEquals(true, inputs.build)
        assertEquals(true, inputs.wait)
        assertEquals("deploy", inputs.workingDir)
        assertEquals(mapOf("A" to "B"), inputs.environment)
    }

    private class RecordingEnvironment : ExecutionEnvironment {
        val commands = mutableListOf<String>()
        val workingDirs = mutableListOf<String>()
        val environments = mutableListOf<Map<String, String>>()
        val elevations = mutableListOf<Boolean>()

        override suspend fun execute(
            command: String,
            workingDir: String,
            environment: Map<String, String>,
            requiresElevation: Boolean,
        ): Int {
            commands.add(command)
            workingDirs.add(workingDir)
            environments.add(environment)
            elevations.add(requiresElevation)
            return 0
        }
    }

    private companion object {
        val WORKDIR: Path = Paths.get("").toAbsolutePath()
        val WORKER = Worker(WorkerId("test-worker"))
    }
}
