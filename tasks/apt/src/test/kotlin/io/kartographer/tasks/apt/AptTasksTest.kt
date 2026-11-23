package io.kartographer.tasks.apt

import io.kartographer.core.TaskBoundProvider
import io.kartographer.core.model.ExecutionEnvironment
import io.kartographer.core.model.ExecutionContext
import io.kartographer.core.model.ExecutionResult
import io.kartographer.core.model.NoInputs
import io.kartographer.core.model.NoOutputs
import io.kartographer.core.model.Task
import io.kartographer.core.model.Worker
import io.kartographer.core.model.WorkerId
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path

class AptTasksTest {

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

    private fun context(projectDir: Path, executionEnvironment: ExecutionEnvironment) = ExecutionContext(
        projectDir = projectDir,
        environment = emptyMap(),
        worker = Worker(WorkerId("test-worker")),
        executionEnvironment = executionEnvironment,
    )

    private fun debTask(name: String) = AptPackage(name).apply {
        packageName.set("my-pkg")
        version.set("1.2.3")
        architecture.set("amd64")
        maintainer.set("Maintainer <m@example.com>")
        description.set("A package")
        outputDir.set("out")
    }

    @Test
    fun `package inputs fall back to documented defaults`() = runBlocking {
        val inputs = AptPackage("fallback-pkg").buildInputs(context(Path.of("."), RecordingEnvironment()))

        assertEquals("fallback-pkg", inputs.packageName)
        assertEquals("1.0.0", inputs.version)
        assertEquals("all", inputs.architecture)
        assertEquals("Kartographer <karto@example.com>", inputs.maintainer)
        assertEquals("Kartographer package", inputs.description)
        assertEquals("build/apt", inputs.outputDir)
        assertTrue(inputs.mappings.isEmpty())
    }

    @Test
    fun `package inputs use the configured properties`() = runBlocking {
        val inputs = debTask("configured").buildInputs(context(Path.of("."), RecordingEnvironment()))

        assertEquals("my-pkg", inputs.packageName)
        assertEquals("1.2.3", inputs.version)
        assertEquals("amd64", inputs.architecture)
        assertEquals("Maintainer <m@example.com>", inputs.maintainer)
        assertEquals("A package", inputs.description)
        assertEquals("out", inputs.outputDir)
    }

    @Test
    fun `from and fromFile register tracked inputs and mappings`() = runBlocking {
        val task = AptPackage("tracked").apply {
            from("dist", "usr/share/doc")
            fromFile("README.md", "usr/share/doc/README.md")
        }

        val inputs = task.buildInputs(context(Path.of("."), RecordingEnvironment()))

        assertEquals(
            mapOf("dist" to "usr/share/doc", "README.md" to "usr/share/doc/README.md"),
            inputs.mappings,
        )
        assertEquals(setOf("dist"), task.inputs.dirs)
        assertEquals(setOf("README.md"), task.inputs.files)
    }

    @Test
    fun `execute stages the package and builds a deb`(@TempDir projectDir: Path) = runBlocking {
        val environment = RecordingEnvironment()
        File(projectDir.toFile(), "dist/nested").mkdirs()
        File(projectDir.toFile(), "dist/nested/app.conf").writeText("enabled\n")
        File(projectDir.toFile(), "README.md").writeText("readme\n")
        val task = debTask("package").apply {
            from("dist", "usr/share/doc")
            fromFile("README.md", "usr/share/doc/README.md")
        }

        val result = task.execute(context(projectDir, environment))

        val success = assertInstanceOf(ExecutionResult.Success::class.java, result)
        assertEquals(
            "out/my-pkg_1.2.3_amd64.deb",
            (success.outputs as AptPackageOutputs).outputDeb.get(),
        )

        val buildPath = File(projectDir.toFile(), "out/my-pkg-1.2.3")
        assertEquals(
            """
            Package: my-pkg
            Version: 1.2.3
            Architecture: amd64
            Maintainer: Maintainer <m@example.com>
            Description: A package
            """.trimIndent() + "\n",
            File(buildPath, "DEBIAN/control").readText(),
        )
        assertEquals(
            "enabled\n",
            File(buildPath, "usr/share/doc/nested/app.conf").readText(),
        )
        assertEquals(
            "readme\n",
            File(buildPath, "usr/share/doc/README.md").readText(),
        )

        val command = environment.commands.single()
        val expectedDeb = File(projectDir.toFile(), "out/my-pkg_1.2.3_amd64.deb").absolutePath
        assertTrue(command.startsWith("dpkg-deb --build"), command)
        assertTrue(command.contains(buildPath.absolutePath), command)
        assertTrue(command.contains(expectedDeb), command)
        assertFalse(environment.requiresElevation == true)
    }

    @Test
    fun `a failing dpkg-deb fails the task with its exit code`(@TempDir projectDir: Path) = runBlocking {
        val environment = RecordingEnvironment(exitCode = 2)
        val task = debTask("package")

        val result = task.execute(context(projectDir, environment))

        val failure = assertInstanceOf(ExecutionResult.Failure::class.java, result)
        assertEquals(2, failure.exitCode)
        val outputs = failure.outputs as AptPackageOutputs
        val reported = try {
            outputs.outputDeb.get()
        } catch (expected: IllegalStateException) {
            null
        }
        assertNull(reported, "a failed deb build must not report an output")
    }

    @Test
    fun `install records each deb path as a tracked input`() {
        val task = AptInstall("install").apply {
            install("out/one.deb")
            install("out/two.deb")
        }

        assertEquals(setOf("out/one.deb", "out/two.deb"), task.inputs.files)
    }

    @Test
    fun `install resolves direct and provided packages and elevates`(@TempDir projectDir: Path) = runBlocking {
        val environment = RecordingEnvironment()
        val producer = object : Task<NoInputs, NoOutputs>("producer") {
            override suspend fun buildInputs(context: ExecutionContext) = NoInputs()
            override fun buildOutputs() = NoOutputs()
            override suspend fun execute(context: ExecutionContext, inputSet: NoInputs) =
                success()
        }
        val provided = object : TaskBoundProvider<String> {
            override val producingTask: Task<*, *> = producer
            override suspend fun get() = "generated/service.deb"
        }
        val task = AptInstall("install").apply {
            install("vendor/runtime.deb")
            install(provided)
        }

        val result = task.execute(context(projectDir, environment))

        assertInstanceOf(ExecutionResult.Success::class.java, result)
        assertTrue(task.dependencyObjects.contains(producer))
        assertEquals(true, environment.requiresElevation)
        val command = environment.commands.single()
        assertTrue(command.startsWith("apt-get install -y"), command)
        assertTrue(
            command.contains(File(projectDir.toFile(), "vendor/runtime.deb").absolutePath),
            command,
        )
        assertTrue(
            command.contains(File(projectDir.toFile(), "generated/service.deb").absolutePath),
            command,
        )
    }

    @Test
    fun `install lists every package in order after the apt-get flags`(@TempDir projectDir: Path) = runBlocking {
        val environment = RecordingEnvironment()
        val task = AptInstall("install").apply {
            install("one.deb")
            install("two.deb")
        }

        task.execute(context(projectDir, environment))

        val command = environment.commands.single()
        val one = command.indexOf(File(projectDir.toFile(), "one.deb").absolutePath)
        val two = command.indexOf(File(projectDir.toFile(), "two.deb").absolutePath)
        assertTrue(one > 0, command)
        assertTrue(two > one, command)
    }

    @Test
    fun `install with no packages is rejected before anything is executed`(@TempDir projectDir: Path) = runBlocking {
        val environment = RecordingEnvironment()

        val result = AptInstall("install").execute(context(projectDir, environment))

        val failure = assertInstanceOf(ExecutionResult.Failure::class.java, result)
        assertInstanceOf(IllegalArgumentException::class.java, failure.error)
        assertEquals("No packages to install for AptInstall task 'install'", failure.error.message)
        assertNull(failure.exitCode)
        assertTrue(environment.commands.isEmpty())
    }

    @Test
    fun `a failing apt-get fails the task with its exit code`(@TempDir projectDir: Path) = runBlocking {
        val environment = RecordingEnvironment(exitCode = 100)
        val task = AptInstall("install").apply { install("one.deb") }

        val result = task.execute(context(projectDir, environment))

        val failure = assertInstanceOf(ExecutionResult.Failure::class.java, result)
        assertEquals(100, failure.exitCode)
    }
}
