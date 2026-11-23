package io.kartographer.daemon.project

import io.kartographer.core.model.TaskId
import io.kartographer.core.plugins.PluginLoader
import io.kartographer.dsl.NodeRegistry
import io.kartographer.dsl.TaskRegistry
import io.kartographer.dsl.task
import io.kartographer.testing.ScriptedTask
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files

/** A compiled pipeline: constructing it is what registers its nodes. */
class CompiledFixturePipeline {
    init {
        task<ScriptedTask>("compiled") { }
    }
}

class KtsPipelineLoaderTest {

    private fun tempScript(content: String): File =
        Files.createTempFile("test_pipeline", ".kartographer.kts").toFile().apply { writeText(content) }

    private fun load(script: File): Map<TaskId, io.kartographer.core.model.Node> =
        KtsPipelineLoader().load(script.absolutePath, NodeRegistry(), PluginLoader.createProjectSet())

    @Test
    fun `loads a script into the supplied registry`() {
        val scriptContent = """
            import io.kartographer.testing.ScriptedTask

            task<ScriptedTask>("compile") {
                inputs.dir("src")
                action { context ->
                    context.executeBash {
                        command("echo")
                        args("'Compiling'")
                    }
                }
            }
        """.trimIndent()

        val tempScript = tempScript(scriptContent)
        try {
            val registry = NodeRegistry()
            val pluginSet = PluginLoader.createProjectSet()
            val tasks = try {
                KtsPipelineLoader().load(tempScript.absolutePath, registry, pluginSet)
            } catch (e: Exception) {
                println("COMPILATION ERROR DETAILS:")
                println(e.message)
                throw e
            }

            assertEquals(1, tasks.size)
            val task = tasks.values.first()
            assertTrue(task is ScriptedTask)
            assertEquals("compile", task.name)
            assertEquals("src", (task as ScriptedTask).inputs.dirs.first())

            // The whole point of the registry argument: the process-wide default is untouched,
            // so a second project loading in this JVM starts from a clean slate.
            assertFalse(TaskRegistry.nodes.containsKey(TaskId("compile")))
        } finally {
            tempScript.delete()
        }
    }

    @Test
    fun `the convenience overload loads nodes into a throwaway registry`() {
        val script = tempScript(
            """
            import io.kartographer.testing.ScriptedTask
            task<ScriptedTask>("convenience") { }
            """.trimIndent()
        )
        try {
            val nodes = KtsPipelineLoader().load(script.absolutePath)
            assertEquals(setOf(TaskId("convenience")), nodes.keys)
        } finally {
            script.delete()
        }
    }

    @Test
    fun `a missing script file is reported before compilation`() {
        val missing = File(System.getProperty("java.io.tmpdir"), "karto-missing-${System.nanoTime()}.kts")
        val error = assertThrows(IllegalArgumentException::class.java) {
            load(missing)
        }
        assertTrue(error.message!!.contains("Script file not found"))
    }

    @Test
    fun `a script that fails to compile reports the diagnostics`() {
        val script = tempScript(
            """
            import io.kartographer.testing.ScriptedTask
            task<ScriptedTask>("broken") {
            """.trimIndent()
        )
        try {
            val error = assertThrows(RuntimeException::class.java) { load(script) }
            assertTrue(error.message!!.contains("Failed to compile or execute script"), error.message)
        } finally {
            script.delete()
        }
    }

    @Test
    fun `a script that throws while evaluating propagates the runtime error`() {
        val script = tempScript(
            """
            import io.kartographer.testing.ScriptedTask
            task<ScriptedTask>("ok") { }
            error("pipeline exploded")
            """.trimIndent()
        )
        try {
            val error = assertThrows(RuntimeException::class.java) { load(script) }
            assertTrue(error.message!!.contains("pipeline exploded"), error.message)
        } finally {
            script.delete()
        }
    }

    @Test
    fun `loads a compiled pipeline class by name`() {
        val nodes = KtsPipelineLoader().load(
            CompiledFixturePipeline::class.java.name,
            NodeRegistry(),
            PluginLoader.createProjectSet()
        )
        assertEquals(setOf(TaskId("compiled")), nodes.keys)
    }

    @Test
    fun `an unknown compiled class is reported clearly`() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            KtsPipelineLoader().load(
                "io.kartographer.daemon.Nope",
                NodeRegistry(),
                PluginLoader.createProjectSet()
            )
        }
        assertTrue(error.message!!.contains("Pipeline class 'io.kartographer.daemon.Nope' not found"))
    }
}
