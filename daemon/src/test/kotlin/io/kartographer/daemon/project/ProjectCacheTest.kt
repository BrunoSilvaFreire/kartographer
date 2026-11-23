package io.kartographer.daemon.project

import io.kartographer.core.model.TaskId
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ProjectCacheTest {

    private val scriptHeader = "import io.kartographer.testing.ScriptedTask\n"

    private fun writeScript(dir: File, vararg taskNames: String): File {
        val script = File(dir, "karto.kts")
        script.writeText(scriptHeader + taskNames.joinToString("\n") { """task<ScriptedTask>("$it") { }""" })
        return script
    }

    @Test
    fun `serves the same instance while nothing changes`(@TempDir dir: File) = runBlocking {
        writeScript(dir, "build")
        val cache = ProjectCache()

        val first = cache.use(dir, null) { it }
        val second = cache.use(dir, null) { it }

        assertSame(first, second, "an unchanged project should not be recompiled")
        assertEquals(setOf(TaskId("build")), first.nodes.keys)
    }

    @Test
    fun `reloads when the pipeline script changes`(@TempDir dir: File) = runBlocking {
        val script = writeScript(dir, "build")
        val cache = ProjectCache()

        val first = cache.use(dir, null) { it }

        // Bump mtime explicitly: a same-second rewrite can otherwise land on the same
        // timestamp and make this pass for the wrong reason.
        script.writeText(scriptHeader + """task<ScriptedTask>("build") { }""" + "\n" + """task<ScriptedTask>("test") { }""")
        script.setLastModified(script.lastModified() + 2000)

        val second = cache.use(dir, null) { it }

        assertNotSame(first, second)
        assertEquals(setOf(TaskId("build"), TaskId("test")), second.nodes.keys)
    }

    @Test
    fun `two projects in one cache stay isolated`(@TempDir root: File) = runBlocking {
        val alpha = File(root, "alpha").apply { mkdirs() }
        val beta = File(root, "beta").apply { mkdirs() }
        writeScript(alpha, "alpha-task")
        writeScript(beta, "beta-task")
        val cache = ProjectCache()

        // Interleaved rather than sequential — the registries are per-project only if the
        // DSL binding is per-load, and a sequential test would pass either way.
        val (alphaNodes, betaNodes) = coroutineScope {
            val a = async { cache.use(alpha, null) { it.nodes.keys.toSet() } }
            val b = async { cache.use(beta, null) { it.nodes.keys.toSet() } }
            a.await() to b.await()
        }

        assertEquals(setOf(TaskId("alpha-task")), alphaNodes)
        assertEquals(setOf(TaskId("beta-task")), betaNodes)
    }

    @Test
    fun `missing karto kts is reported clearly`(@TempDir dir: File) = runBlocking {
        val error = assertThrows(IllegalArgumentException::class.java) {
            runBlocking { ProjectCache().use(dir, null) { it } }
        }
        assertTrue(error.message!!.contains("karto.kts"), "unexpected message: ${error.message}")
    }

    @Test
    fun `a relative or absolute kts override is resolved against the project`(@TempDir dir: File) = runBlocking {
        val nested = File(dir, "alt").apply { mkdirs() }
        val script = File(nested, "pipeline.kts").apply { writeText(scriptHeader + """task<ScriptedTask>("alt-task") { }""") }
        val cache = ProjectCache()

        val relative = cache.use(dir, "alt/pipeline.kts") { it.nodes.keys.toSet() }
        assertEquals(setOf(TaskId("alt-task")), relative)

        val absolute = cache.use(dir, script.absolutePath) { it.nodes.keys.toSet() }
        assertEquals(setOf(TaskId("alt-task")), absolute)
    }

    @Test
    fun `a compiled pipeline class name is accepted without a karto kts`(@TempDir dir: File) = runBlocking {
        val nodes = ProjectCache().use(dir, CompiledFixturePipeline::class.java.name) { it.nodes.keys.toSet() }
        assertEquals(setOf(TaskId("compiled")), nodes)
    }

    @Test
    fun `a failed load is reported and does not poison the slot`(@TempDir dir: File) = runBlocking {
        val script = File(dir, "karto.kts")
        script.writeText(scriptHeader + "task<ScriptedTask>(\"broken\") {\n")
        val cache = ProjectCache()

        assertThrows(RuntimeException::class.java) {
            runBlocking { cache.use(dir, null) { it } }
        }
        assertEquals(0, cache.size)

        // The same cache can load the project once the script is fixed.
        script.writeText(scriptHeader + """task<ScriptedTask>("fixed") { }""")
        script.setLastModified(script.lastModified() + 2000)
        val nodes = cache.use(dir, null) { it.nodes.keys.toSet() }
        assertEquals(setOf(TaskId("fixed")), nodes)
        assertEquals(1, cache.size)
    }

    @Test
    fun `clear drops every resident pipeline`(@TempDir dir: File) = runBlocking {
        writeScript(dir, "build")
        val cache = ProjectCache()
        cache.use(dir, null) { }
        assertEquals(1, cache.size)

        cache.clear()
        assertEquals(0, cache.size)

        // Still usable after shutdown-style cleanup.
        assertEquals(setOf(TaskId("build")), cache.use(dir, null) { it.nodes.keys.toSet() })
    }
}
