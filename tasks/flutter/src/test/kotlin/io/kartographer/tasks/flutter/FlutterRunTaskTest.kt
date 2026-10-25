package io.kartographer.tasks.flutter

import io.kartographer.core.model.*
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files

class FlutterRunTaskTest {

    private val capturedCommands = mutableListOf<String>()

    private val mockExecutionEnv = object : ExecutionEnvironment {
        override suspend fun execute(
            command: String,
            workingDir: String,
            environment: Map<String, String>,
            requiresElevation: Boolean
        ): Int {
            capturedCommands.add(command)
            return 0
        }
    }

    private fun createContext(): ExecutionContext = ExecutionContext(
        projectDir = Files.createTempDirectory("flutter-run-test"),
        worker = Worker(WorkerId("test-worker"), capabilities = setOf("flutter")),
        executionEnvironment = mockExecutionEnv
    )

    @Test
    fun `does not request the tooling daemon by default`() = runBlocking {
        FlutterRun("run").execute(createContext())

        val cmd = capturedCommands.first()
        assertFalse(cmd.contains("--print-dtd"))
    }

    @Test
    fun `dtd adds print-dtd after the build mode flags`() = runBlocking {
        val task = FlutterRun("run")
        task.dtd.set(true)

        task.execute(createContext())

        val cmd = capturedCommands.first()
        assertTrue(cmd.contains("flutter run -d linux"))
        assertTrue(cmd.contains("--print-dtd"))
        assertTrue(cmd.indexOf("--print-dtd") > cmd.indexOf("run -d linux"))
    }
}
