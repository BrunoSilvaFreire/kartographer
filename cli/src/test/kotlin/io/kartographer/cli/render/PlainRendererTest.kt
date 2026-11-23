package io.kartographer.cli.render

import io.kartographer.core.model.ExecutionEvent
import io.kartographer.core.model.ExecutionResult
import io.kartographer.core.model.NoOutputs
import io.kartographer.core.model.Node
import io.kartographer.core.model.ProgressStateSnapshot
import io.kartographer.core.model.ProgressStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream

private class RenderNode(name: String) : Node(name)

class PlainRendererTest {

    private val originalOut = System.out
    private val originalErr = System.err
    private val out = ByteArrayOutputStream()
    private val err = ByteArrayOutputStream()

    @BeforeEach
    fun captureOutput() {
        System.setOut(PrintStream(out, true))
        System.setErr(PrintStream(err, true))
    }

    @AfterEach
    fun restoreOutput() {
        System.setOut(originalOut)
        System.setErr(originalErr)
    }

    @Test
    fun `prompts, secret outputs and stream errors are rendered`() = runBlocking {
        val renderer = PlainRenderer()
        val node = RenderNode("task")
        val job = launch { renderer.render() }

        renderer.events.send(ExecutionEvent.PromptRequested(node, "confirm?"))
        renderer.events.send(ExecutionEvent.PromptCompleted)
        renderer.events.send(ExecutionEvent.TaskOutputProduced(node, "artifact", "build/app.jar", secret = false))
        renderer.events.send(ExecutionEvent.TaskOutputProduced(node, "token", "s3cret", secret = true))
        renderer.events.send(ExecutionEvent.TaskOutput(node, "oops", isError = true))
        renderer.events.send(ExecutionEvent.PipelineCompleted(ExecutionResult.Success(NoOutputs())))
        job.join()

        assertTrue(out.toString().contains("confirm?"))
        assertTrue(out.toString().contains("build/app.jar"))
        assertTrue(out.toString().contains("***"))
        assertTrue(err.toString().contains("oops"))
    }

    @Test
    fun `hierarchical progress shows depth, phases and terminal status`() = runBlocking {
        val renderer = PlainRenderer()
        val node = RenderNode("task")
        val job = launch { renderer.render() }

        val parent = ProgressStateSnapshot(
            id = "parent", label = "Parent", expected = 100, current = 10,
            unit = "rows", status = ProgressStatus.RUNNING, sequence = 1, startedAtMillis = 1_000
        )
        val child = ProgressStateSnapshot(
            id = "child", label = "Child", parentId = "parent", expected = 10, current = 5,
            unit = "files", phase = "copying", status = ProgressStatus.RUNNING, sequence = 2,
            startedAtMillis = 1_000
        )
        val done = child.copy(current = 10, status = ProgressStatus.DONE, sequence = 3)

        renderer.events.send(ExecutionEvent.TaskProgress(node, "n#1", "parent", null, parent, ProgressStatus.RUNNING))
        renderer.events.send(ExecutionEvent.TaskProgress(node, "n#1", "child", "parent", child, ProgressStatus.RUNNING))
        renderer.events.send(ExecutionEvent.TaskProgress(node, "n#1", "child", "parent", done, ProgressStatus.DONE))
        renderer.events.send(ExecutionEvent.PipelineCompleted(ExecutionResult.Success(NoOutputs())))
        job.join()

        val lines = out.toString().lines().filter { it.contains("Parent") || it.contains("Child") }
        assertTrue(lines.any { it.contains("Parent / Child") })
        assertTrue(lines.any { it.contains("[█████░░░░░]") })
        assertTrue(lines.any { it.contains(" - copying") })
        assertTrue(lines.any { it.contains("[done]") })
    }

    @Test
    fun `count-only progress logs a further update after a second`() = runBlocking {
        val renderer = PlainRenderer()
        val node = RenderNode("counter")
        val job = launch { renderer.render() }

        val first = ProgressStateSnapshot(
            id = "count", label = "Counting", current = 1, unit = "items",
            status = ProgressStatus.RUNNING, sequence = 1
        )
        renderer.events.send(ExecutionEvent.TaskProgress(node, "c#1", "count", null, first, ProgressStatus.RUNNING))
        delay(1_100)
        renderer.events.send(
            ExecutionEvent.TaskProgress(
                node, "c#1", "count", null,
                first.copy(current = 2, sequence = 2), ProgressStatus.RUNNING
            )
        )
        renderer.events.send(ExecutionEvent.PipelineCompleted(ExecutionResult.Success(NoOutputs())))
        job.join()

        val lines = out.toString().lines().filter { it.contains("Counting") }
        assertEquals(2, lines.size, "a count-only update a second later must be logged: $lines")
        assertTrue(lines.last().contains("2 items"))
    }

    @Test
    fun `summary lists every output beneath its task`() = runBlocking {
        val renderer = PlainRenderer()
        val short = RenderNode("a")
        val long = RenderNode("a-much-longer-task")
        val job = launch { renderer.render() }

        renderer.events.send(ExecutionEvent.TaskCompleted(short, ExecutionResult.Success(NoOutputs()), mapOf("one" to "1")))
        renderer.events.send(ExecutionEvent.TaskCompleted(long, ExecutionResult.Success(NoOutputs()), mapOf("two" to "2")))
        renderer.events.send(ExecutionEvent.PipelineCompleted(ExecutionResult.Success(NoOutputs())))
        job.join()

        val text = out.toString()
        assertTrue(text.contains("Summary:"))
        assertTrue(text.contains("one = 1"))
        assertTrue(text.contains("two = 2"))
        assertTrue(text.contains("ok"))
    }
}
