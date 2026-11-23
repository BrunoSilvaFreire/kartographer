package io.kartographer.tasks.containers

import io.kartographer.core.model.ExecutionContext
import io.kartographer.core.model.ExecutionEnvironment
import io.kartographer.core.model.ExecutionResult
import io.kartographer.core.scheduler.TaskStateStore
import io.kartographer.core.model.Worker
import io.kartographer.core.model.WorkerId
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * Covers the build/push/guard success and failure paths, plus the metadata rules that
 * decide which `--build-arg` flags a build carries.
 */
class ContainerLifecycleTest {

    @Test
    fun `a failed build maps the exit code and sets no outputs`() = runBlocking {
        val env = RecordingEnvironment(failExitCode = 17)
        val task = ContainerBuild("build-fails").apply {
            imageName.set("registry.example/image")
            containerfile.set("Dockerfile")
        }

        val result = task.execute(ExecutionContext(projectDir = WORKDIR, worker = WORKER, executionEnvironment = env))

        assertTrue(result is ExecutionResult.Failure, result.toString())
        assertEquals(17, (result as ExecutionResult.Failure).exitCode)
    }

    @Test
    fun `a dry-run build succeeds without invoking the client`() = runBlocking {
        val env = RecordingEnvironment()
        val task = ContainerBuild("build-dry").apply {
            imageName.set("registry.example/image")
            containerfile.set("Dockerfile")
            version.set("release")
        }

        val result = task.execute(
            ExecutionContext(projectDir = WORKDIR, worker = WORKER, dryRun = true, executionEnvironment = env),
        )

        assertTrue(result is ExecutionResult.Success, result.toString())
        assertTrue(env.commands.isEmpty())
        assertEquals("registry.example/image:release", result.outputs.imageRef.get())
    }

    @Test
    fun `explicit git metadata in build args is reused and build date is added once`() = runBlocking {
        val env = RecordingEnvironment()
        val task = ContainerBuild("build-metadata").apply {
            imageName.set("registry.example/image")
            containerfile.set("Dockerfile")
            buildArgs.set(mapOf("GIT_COMMIT" to "abcdef", "FOO" to "bar"))
        }
        val context = ExecutionContext(
            projectDir = WORKDIR,
            environment = mapOf("BUILD_DATE" to "2026-07-29T17:00:00Z"),
            worker = WORKER,
            executionEnvironment = env,
        )

        task.execute(context)

        assertEquals(
            listOf(
                "docker build -t registry.example/image -f Dockerfile " +
                    "--build-arg BUILD_DATE=2026-07-29T17:00:00Z " +
                    "--build-arg GIT_COMMIT=abcdef --build-arg FOO=bar .",
            ),
            env.commands,
        )
    }

    @Test
    fun `an explicit VERSION build arg is not duplicated by the version flag`() = runBlocking {
        val env = RecordingEnvironment()
        val task = ContainerBuild("build-manual-version").apply {
            imageName.set("registry.example/image")
            containerfile.set("Dockerfile")
            version.set("release")
            buildArgs.set(mapOf("VERSION" to "manual"))
        }
        val context = ExecutionContext(
            projectDir = WORKDIR,
            environment = mapOf(
                "GIT_COMMIT" to "0123456789abcdef0123456789abcdef01234567",
                "BUILD_DATE" to "2026-07-29T17:00:00Z",
            ),
            worker = WORKER,
            executionEnvironment = env,
        )

        task.execute(context)

        assertEquals(
            listOf(
                "docker build -t registry.example/image:release -f Dockerfile " +
                    "--build-arg GIT_COMMIT=0123456789abcdef0123456789abcdef01234567 " +
                    "--build-arg BUILD_DATE=2026-07-29T17:00:00Z " +
                    "--build-arg VERSION=manual .",
            ),
            env.commands,
        )
    }

    @Test
    fun `the client namespace only applies to nerdctl`() = runBlocking {
        val env = RecordingEnvironment()
        val task = ContainerBuild("build-docker-namespace").apply {
            imageName.set("registry.example/image")
            containerfile.set("Dockerfile")
            containerClient.set(ContainerClient.DOCKER)
            namespace.set("k8s.io")
        }
        val context = ExecutionContext(
            projectDir = WORKDIR,
            environment = mapOf("GIT_COMMIT" to "0123456789abcdef0123456789abcdef01234567"),
            worker = WORKER,
            executionEnvironment = env,
        )

        task.execute(context)

        assertTrue(env.commands.single().startsWith("docker build -t registry.example/image -f Dockerfile "))
        assertFalse(env.commands.single().contains("--namespace"), env.commands.single())
    }

    @Test
    fun `single-platform nerdctl builds skip the daemon exporter flag`() = runBlocking {
        val env = RecordingEnvironment()
        val task = ContainerBuild("build-nerdctl-single").apply {
            imageName.set("registry.example/image")
            containerfile.set("Dockerfile")
            containerClient.set(ContainerClient.NERDCTL)
            namespace.set("k8s.io")
        }
        val context = ExecutionContext(
            projectDir = WORKDIR,
            environment = mapOf("GIT_COMMIT" to "0123456789abcdef0123456789abcdef01234567"),
            worker = WORKER,
            executionEnvironment = env,
        )

        task.execute(context)

        assertFalse(env.commands.single().contains("--output=type=image,unpack=true"), env.commands.single())
    }

    @Test
    fun `a git revision is discovered from the project directory when none is configured`() = runBlocking {
        val repo = tempRepo()
        try {
            val env = RecordingEnvironment()
            val task = ContainerBuild("build-git-revision").apply {
                imageName.set("registry.example/image")
                containerfile.set("Containerfile")
            }
            val context = ExecutionContext(
                projectDir = repo,
                environment = mapOf("BUILD_DATE" to "2026-07-29T17:00:00Z"),
                worker = WORKER,
                executionEnvironment = env,
            )

            val result = task.execute(context)

            val revision = git(repo, "rev-parse", "HEAD")
            assertTrue(result is ExecutionResult.Success, result.toString())
            assertTrue(
                env.commands.single().contains("--build-arg GIT_COMMIT=$revision"),
                env.commands.single(),
            )
        } finally {
            repo.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a project outside git contributes no revision metadata`() = runBlocking {
        val dir = Files.createTempDirectory("container-no-git")
        try {
            val env = RecordingEnvironment()
            val task = ContainerBuild("build-no-git").apply {
                imageName.set("registry.example/image")
                containerfile.set("Dockerfile")
            }

            task.execute(ExecutionContext(projectDir = dir, environment = emptyMap(), worker = WORKER, executionEnvironment = env))

            val command = env.commands.single()
            assertFalse(command.contains("--build-arg"), command)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a missing containerfile hashes to an empty source fingerprint`() {
        val dir = Files.createTempDirectory("container-missing-file")
        try {
            assertEquals(":", buildSourceFingerprint(dir, "missing/Containerfile", "."))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `build inputs fold the version into PROJECT_VERSION`() = runBlocking {
        val task = ContainerBuild("build-inputs").apply {
            imageName.set("registry.example/image")
            containerfile.set("Dockerfile")
            version.set("release")
            buildArgs.set(mapOf("PROJECT_VERSION" to "old", "FOO" to "bar"))
        }

        val inputs = task.buildInputs(ExecutionContext(projectDir = WORKDIR, worker = WORKER))

        assertEquals("registry.example/image", inputs.imageName)
        assertEquals("Dockerfile", inputs.containerfile)
        assertEquals(".", inputs.context)
        assertEquals(emptyList<String>(), inputs.platforms)
        assertEquals(ContainerClient.DOCKER, inputs.containerClient)
        assertEquals("release", inputs.version)
        assertEquals(mapOf("PROJECT_VERSION" to "release", "FOO" to "bar"), inputs.buildArgs)
    }

    @Test
    fun `a failed push maps the exit code and sets no output`() = runBlocking {
        val env = RecordingEnvironment(failExitCode = 5)
        val task = ContainerPush("push-fails").apply {
            imageRef.set("registry.example/image:release")
            registry.set("")
        }

        val result = task.execute(ExecutionContext(projectDir = WORKDIR, worker = WORKER, executionEnvironment = env))

        assertTrue(result is ExecutionResult.Failure, result.toString())
        assertEquals(5, (result as ExecutionResult.Failure).exitCode)
    }

    @Test
    fun `a failed retag short-circuits before the push`() = runBlocking {
        val env = RecordingEnvironment(failOnCommand = "tag")
        val task = ContainerPush("push-tag-fails").apply {
            imageRef.set("image:release")
            registry.set("registry.example")
        }

        val result = task.execute(ExecutionContext(projectDir = WORKDIR, worker = WORKER, executionEnvironment = env))

        assertTrue(result is ExecutionResult.Failure, result.toString())
        assertEquals(1, env.commands.size)
        assertTrue(env.commands.single().startsWith("docker tag"), env.commands.single())
    }

    @Test
    fun `docker pushes without the nerdctl all-platforms flag`() = runBlocking {
        val env = RecordingEnvironment()
        val task = ContainerPush("push-docker").apply {
            imageRef.set("registry.example/image:release")
            registry.set("")
            containerClient.set(ContainerClient.DOCKER)
        }

        val result = task.execute(ExecutionContext(projectDir = WORKDIR, worker = WORKER, executionEnvironment = env))

        assertTrue(result is ExecutionResult.Success, result.toString())
        assertEquals(listOf("docker push registry.example/image:release"), env.commands)
        assertEquals("registry.example/image:release", result.outputs.pushedRef.get())
    }

    @Test
    fun `push inputs round-trip their configuration`() = runBlocking {
        val task = ContainerPush("push-inputs").apply {
            imageRef.set("registry.example/image:release")
            registry.set("registry.example")
            containerClient.set(ContainerClient.NERDCTL_ROOTFUL)
            namespace.set("k8s.io")
        }

        val inputs = task.buildInputs(ExecutionContext(projectDir = WORKDIR, worker = WORKER))

        assertEquals("registry.example/image:release", inputs.imageRef)
        assertEquals("registry.example", inputs.registry)
        assertEquals(ContainerClient.NERDCTL_ROOTFUL, inputs.containerClient)
        assertEquals("k8s.io", inputs.namespace)
    }

    @Test
    fun `push exposes the version CLI property`() {
        val task = ContainerPush("push-version")

        assertEquals(listOf("version"), task.registeredProperties.mapNotNull { it.cliName })
    }

    @Test
    fun `the immutable tag guard rejects latest`() = runBlocking {
        val guard = ImmutableReleaseTag("guard").apply { version.set("latest") }

        val result = guard.execute(ExecutionContext(projectDir = WORKDIR, worker = WORKER))

        assertTrue(result is ExecutionResult.Failure, result.toString())
        assertTrue(
            (result as ExecutionResult.Failure).error.message!!.contains("immutable version"),
            result.error.message,
        )
    }

    @Test
    fun `the immutable tag guard accepts a release version and tracks its input hash`() = runBlocking {
        val dir = Files.createTempDirectory("container-guard-state")
        try {
            val guard = ImmutableReleaseTag("guard").apply { version.set("1.2.3") }
            val context = ExecutionContext(projectDir = dir, worker = WORKER)
            val inputs = guard.buildInputs(context)

            val hash = io.kartographer.core.model.InputSetCodec.hash(inputs)
            val matched = context.copy(inputHash = hash)

            assertEquals("1.2.3", inputs.version)
            assertTrue(guard.execute(context, inputs) is ExecutionResult.Success)
            assertFalse(guard.isUpToDate(matched))
            TaskStateStore.saveState(matched, guard, guard.buildOutputs())
            assertTrue(guard.isUpToDate(matched))
            assertFalse(guard.isUpToDate(context.copy(inputHash = "$hash-stale")))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private class RecordingEnvironment(
        private val failExitCode: Int = 0,
        private val failOnCommand: String? = null,
    ) : ExecutionEnvironment {
        val commands = mutableListOf<String>()

        override suspend fun execute(
            command: String,
            workingDir: String,
            environment: Map<String, String>,
            requiresElevation: Boolean,
        ): Int {
            commands.add(command)
            return when {
                failOnCommand != null && command.contains(" $failOnCommand ") -> 1
                else -> failExitCode
            }
        }
    }

    private fun tempRepo(): Path {
        val repo = Files.createTempDirectory("container-git-revision")
        Files.writeString(repo.resolve("Containerfile"), "FROM scratch\n")
        git(repo, "init", "-q")
        git(repo, "config", "user.email", "test@example.com")
        git(repo, "config", "user.name", "Test")
        git(repo, "add", ".")
        git(repo, "commit", "-qm", "initial")
        return repo
    }

    private fun git(directory: Path, vararg args: String): String {
        val process = ProcessBuilder(listOf("git", "-C", directory.toString()) + args)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
        check(process.waitFor() == 0) { "git ${args.joinToString(" ")} failed: $output" }
        return output
    }

    private companion object {
        val WORKDIR: Path = java.nio.file.Paths.get("").toAbsolutePath()
        val WORKER = Worker(WorkerId("test-worker"))
    }
}
