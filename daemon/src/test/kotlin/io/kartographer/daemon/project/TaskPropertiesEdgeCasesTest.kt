package io.kartographer.daemon.project

import io.kartographer.core.model.ExecutionContext
import io.kartographer.core.model.NoInputs
import io.kartographer.core.model.NoOutputs
import io.kartographer.core.model.Task
import io.kartographer.core.model.Worker
import io.kartographer.core.model.WorkerId
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Paths

private open class BaseTypedTask(name: String) : Task<NoInputs, NoOutputs>(name) {
    val label = property<String> { set("default") }.withCLI("label", "A label")
    override suspend fun buildInputs(context: ExecutionContext) = NoInputs()
    override fun buildOutputs() = NoOutputs()
    override suspend fun execute(context: ExecutionContext, inputSet: NoInputs) = success()
}

private class TypedTask(name: String) : BaseTypedTask(name) {
    val flag = property<Boolean> { set(false) }.withCLI("flag", "A flag")
    val count = property<Int> { set(0) }.withCLI("count", "A count")
    val big = property<Long> { set(0L) }.withCLI("big", "A big number")
    val ratio = property<Double> { set(0.0) }.withCLI("ratio", "A ratio")
    val internal = property<String> { set("hidden") }

    var captured: List<Any?> = emptyList()

    override suspend fun buildInputs(context: ExecutionContext): NoInputs {
        captured = listOf(label.get(), flag.get(), count.get(), big.get(), ratio.get(), internal.get())
        return NoInputs()
    }
}

class TaskPropertiesEdgeCasesTest {

    private val context = ExecutionContext(
        projectDir = Paths.get("").toAbsolutePath(),
        worker = Worker(WorkerId("test-worker"), emptyMap(), emptySet())
    )

    @Test
    fun `declaredOn walks superclasses and reports the generic value type`() {
        val task = TypedTask("typed")
        val declared = TaskProperties.declaredOn(task)
        val byName = declared.associateBy { it.fieldName }

        assertEquals(
            setOf("label", "flag", "count", "big", "ratio", "internal"),
            byName.keys
        )
        assertEquals("String", TaskProperties.typeNameOf(byName.getValue("label")))
        assertEquals("Boolean", TaskProperties.typeNameOf(byName.getValue("flag")))
        assertEquals("Integer", TaskProperties.typeNameOf(byName.getValue("count")))
        assertEquals("Long", TaskProperties.typeNameOf(byName.getValue("big")))
        assertEquals("Double", TaskProperties.typeNameOf(byName.getValue("ratio")))
    }

    @Test
    fun `validateCliValues accepts known names and rejects everything else`() {
        val task = TypedTask("typed")
        TaskProperties.validateCliValues(listOf(task), emptyMap())
        TaskProperties.validateCliValues(listOf(task), mapOf("flag" to "true", "count" to "2"))

        val error = assertThrows(IllegalArgumentException::class.java) {
            TaskProperties.validateCliValues(listOf(task), mapOf("nope" to "1"))
        }
        assertTrue(error.message!!.contains("Unknown property --nope"))
    }

    @Test
    fun `withCliValues coerces every supported type and restores afterwards`() = runBlocking {
        val task = TypedTask("typed")

        val captured = TaskProperties.withCliValues(
            listOf(task),
            mapOf(
                "label" to "release",
                "flag" to "true",
                "count" to "42",
                "big" to "9000000000",
                "ratio" to "0.25"
            )
        ) {
            task.buildInputs(context)
            task.captured
        }

        assertEquals(listOf("release", true, 42, 9_000_000_000L, 0.25, "hidden"), captured)
        assertEquals("default", task.label.get())
        assertEquals(false, task.flag.get())
        assertEquals(0, task.count.get())
        assertEquals(0L, task.big.get())
        assertEquals(0.0, task.ratio.get())
    }

    @Test
    fun `withCliValues rejects an unknown flag and an empty map is a no-op`() = runBlocking {
        val task = TypedTask("typed")

        val error = assertThrows(IllegalArgumentException::class.java) {
            runBlocking { TaskProperties.withCliValues(listOf(task), mapOf("missing" to "x")) { } }
        }
        assertTrue(error.message!!.contains("Unknown property --missing"))

        val seen = TaskProperties.withCliValues(emptyList(), emptyMap()) { "passed through" }
        assertEquals("passed through", seen)
    }

    @Test
    fun `materialize applies typed values while inputs are built then restores them`() = runBlocking {
        val task = TypedTask("typed")
        val materialized = TaskProperties.materialize(
            task,
            context,
            mapOf(
                "label" to "staging",
                "flag" to "true",
                "count" to "7",
                "big" to "8",
                "ratio" to "1.5",
                "unknown" to "ignored"
            )
        )

        assertEquals(listOf("staging", true, 7, 8L, 1.5, "hidden"), task.captured)
        assertEquals(mapOf("label" to "label", "flag" to "flag", "count" to "count", "big" to "big", "ratio" to "ratio"),
            materialized.cliFields)
        assertEquals("default", task.label.get())
        assertEquals(false, task.flag.get())
    }
}
