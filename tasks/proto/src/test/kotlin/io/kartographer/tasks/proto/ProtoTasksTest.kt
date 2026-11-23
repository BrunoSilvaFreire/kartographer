package io.kartographer.tasks.proto

import io.kartographer.core.model.ExecutionContext
import io.kartographer.core.model.ExecutionEnvironment
import io.kartographer.core.model.ExecutionResult
import io.kartographer.core.model.TopologyRequirement
import io.kartographer.core.model.Worker
import io.kartographer.core.model.WorkerId
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Paths

class ProtoTasksTest {

    private class RecordingEnvironment(private val exitCode: Int = 0) : ExecutionEnvironment {
        val commands = mutableListOf<String>()

        override suspend fun execute(
            command: String,
            workingDir: String,
            environment: Map<String, String>,
            requiresElevation: Boolean,
        ): Int {
            commands.add(command)
            return exitCode
        }
    }

    private fun context(executionEnvironment: ExecutionEnvironment) = ExecutionContext(
        projectDir = Paths.get("").toAbsolutePath(),
        environment = emptyMap(),
        worker = Worker(WorkerId("test-worker")),
        executionEnvironment = executionEnvironment,
    )

    @Test
    fun `proto compile requires the protoc capability`() {
        val task = ProtoCompile("compile")

        assertTrue(
            TopologyRequirement.RequiresCapability("protoc") in task.topologyRequirements,
            "topology requirements were ${task.topologyRequirements}",
        )
    }

    @Test
    fun `buildInputs snapshots the configured task`() = runBlocking {
        val task = ProtoCompile("compile").apply {
            protoFiles.add("a.proto")
            protoFiles.add("b.proto")
            protoPath = "proto"
            goOut = "gen/go"
            goGrpcOut = "gen/go"
            pythonOut = "gen/python"
            javaOut = "gen/java"
            extraArgs.add("--experimental_allow_proto3_optional")
        }

        val inputs = task.buildInputs(context(RecordingEnvironment()))

        assertEquals(listOf("a.proto", "b.proto"), inputs.protoFiles)
        assertEquals("proto", inputs.protoPath)
        assertEquals("gen/go", inputs.goOut)
        assertEquals("gen/go", inputs.goGrpcOut)
        assertEquals("gen/python", inputs.pythonOut)
        assertEquals("gen/java", inputs.javaOut)
        assertEquals(listOf("--experimental_allow_proto3_optional"), inputs.extraArgs)
    }

    @Test
    fun `every output flag is emitted in order before extra arguments and files`() = runBlocking {
        val environment = RecordingEnvironment()
        val task = ProtoCompile("compile").apply {
            protoFiles.add("service.proto")
            protoPath = "proto"
            goOut = "gen/go"
            goGrpcOut = "gen/go-grpc"
            pythonOut = "gen/python"
            javaOut = "gen/java"
            extraArgs.add("--include_imports")
        }

        val result = task.execute(context(environment))

        assertInstanceOf(ExecutionResult.Success::class.java, result)
        assertEquals(
            listOf(
                "protoc --proto_path=proto --go_out=gen/go --go-grpc_out=gen/go-grpc " +
                    "--python_out=gen/python --java_out=gen/java --include_imports service.proto",
            ),
            environment.commands,
        )
    }

    @Test
    fun `omitted outputs do not produce flags`() = runBlocking {
        val environment = RecordingEnvironment()
        val task = ProtoCompile("compile").apply {
            protoFiles.add("service.proto")
            pythonOut = "gen/python"
        }

        task.execute(context(environment))

        assertEquals(
            listOf("protoc --python_out=gen/python service.proto"),
            environment.commands,
        )
    }

    @Test
    fun `multiple proto files are passed as separate arguments after the flags`() = runBlocking {
        val environment = RecordingEnvironment()
        val task = ProtoCompile("compile").apply {
            protoFiles.add("a.proto")
            protoFiles.add("b.proto")
            goOut = "gen/go"
        }

        task.execute(context(environment))

        assertEquals(
            listOf("protoc --go_out=gen/go a.proto b.proto"),
            environment.commands,
        )
    }

    @Test
    fun `no proto files is rejected before anything is executed`() = runBlocking {
        val environment = RecordingEnvironment()
        val task = ProtoCompile("compile")

        val result = task.execute(context(environment))

        val failure = assertInstanceOf(ExecutionResult.Failure::class.java, result)
        assertInstanceOf(IllegalArgumentException::class.java, failure.error)
        assertEquals(
            "No proto files specified for ProtoCompile task 'compile'",
            failure.error.message,
        )
        assertTrue(environment.commands.isEmpty())
    }

    @Test
    fun `a non-zero exit code becomes a failure carrying the exit code`() = runBlocking {
        val environment = RecordingEnvironment(exitCode = 1)
        val task = ProtoCompile("compile").apply { protoFiles.add("service.proto") }

        val result = task.execute(context(environment))

        val failure = assertInstanceOf(ExecutionResult.Failure::class.java, result)
        assertEquals(1, failure.exitCode)
    }
}
