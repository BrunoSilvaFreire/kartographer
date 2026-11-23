package io.kartographer.cli.render

import androidx.compose.runtime.BroadcastFrameClock
import com.jakewharton.mosaic.terminal.KeyboardEvent
import io.kartographer.core.model.DependencyCondition
import io.kartographer.core.model.ExecutionEvent
import io.kartographer.core.model.ExecutionResult
import io.kartographer.core.model.NoOutputs
import io.kartographer.core.model.Node
import io.kartographer.core.model.ProgressStateSnapshot
import io.kartographer.core.model.ProgressStatus
import io.kartographer.core.model.graph.AdjacencyList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private class TuiNode(name: String) : Node(name)

private fun key(codepoint: Int, text: String = "", modifiers: Int = 0) =
    KeyboardEvent(codepoint = codepoint, text = text, modifiers = modifiers)

class MosaicRendererRenderTest {

    private fun graph(vararg edges: Pair<String, String>): AdjacencyList<Node, DependencyCondition> {
        val g = AdjacencyList<Node, DependencyCondition>()
        val indices = mutableMapOf<String, Int>()
        fun indexOf(name: String) = indices.getOrPut(name) { g.push(TuiNode(name)) }
        for ((from, to) in edges) g.connect(indexOf(from), indexOf(to), DependencyCondition.COMPLETED)
        return g
    }

    private class Harness : AutoCloseable {
        val terminal = FakeTerminal(columns = 60, rows = 24)
        val renderer = MosaicRenderer(terminal)

        // Mosaic needs an external frame clock; the test drives it like a 60 Hz terminal.
        private val frameClock = BroadcastFrameClock()
        private lateinit var frames: Job
        lateinit var render: Job

        fun start(scope: CoroutineScope) {
            frames = scope.launch {
                while (true) {
                    delay(16)
                    frameClock.sendFrame(System.nanoTime())
                }
            }
            render = scope.launch(frameClock) { renderer.render() }
        }

        fun send(event: ExecutionEvent) = renderer.onEvent(event)

        fun press(codepoint: Int, text: String = "", modifiers: Int = 0) =
            terminal.send(key(codepoint, text, modifiers))

        override fun close() {
            frames.cancel()
        }
    }

    @Test
    fun `render composes every pane, task status and navigation branch`() = runBlocking {
        val harness = Harness()
        harness.start(this)
        try {
            val graph = graph(
                "b" to "a", "c" to "b", "d" to "c", "e" to "d",
                "f" to "e", "g" to "f", "h" to "g", "i" to "h", "j" to "i"
            )
            harness.send(ExecutionEvent.PipelineStarted(10, graph))

            harness.send(ExecutionEvent.TaskStarted(TuiNode("b")))
            harness.send(ExecutionEvent.TaskReady(TuiNode("c"), mapOf("image" to "app:1")))
            harness.send(ExecutionEvent.TaskStopped(TuiNode("d"), mapOf("port" to "8080")))
            harness.send(ExecutionEvent.TaskOutput(TuiNode("b"), "compiling", isError = false))
            harness.send(ExecutionEvent.TaskOutputProduced(TuiNode("b"), "artifact", "build/app.jar", secret = false))

            // Determinate progress with a child so the hierarchy and child-failure paths run.
            val root = ProgressStateSnapshot(
                id = "root", label = "Sampling", status = ProgressStatus.RUNNING, sequence = 1
            )
            harness.send(
                ExecutionEvent.TaskProgress(
                    TuiNode("b"), "b#1", "root", null, root, ProgressStatus.RUNNING
                )
            )
            harness.send(
                ExecutionEvent.TaskProgress(
                    TuiNode("b"), "b#1", "child", "root",
                    ProgressStateSnapshot(
                        id = "child", label = "Child", parentId = "root",
                        expected = 100, current = 40, unit = "rows",
                        phase = "copying", status = ProgressStatus.FAILED, sequence = 2
                    ),
                    ProgressStatus.FAILED
                )
            )
            // Count-only and indeterminate labels for other running tasks.
            harness.send(ExecutionEvent.TaskStarted(TuiNode("h")))
            harness.send(
                ExecutionEvent.TaskProgress(
                    TuiNode("h"), "h#1", "count", null,
                    ProgressStateSnapshot(id = "count", label = "Scan", current = 7, unit = "files"),
                    ProgressStatus.RUNNING
                )
            )
            harness.send(ExecutionEvent.TaskStarted(TuiNode("i")))
            harness.send(
                ExecutionEvent.TaskProgress(
                    TuiNode("i"), "i#1", "wait", null,
                    ProgressStateSnapshot(id = "wait", label = "Waiting"),
                    ProgressStatus.RUNNING
                )
            )

            // Every terminal status, so the glyph/colour/label helpers see all branches.
            harness.send(ExecutionEvent.TaskCompleted(TuiNode("e"), ExecutionResult.Success(NoOutputs()), mapOf("x" to "1")))
            harness.send(ExecutionEvent.TaskCompleted(TuiNode("f"), ExecutionResult.UpToDate(NoOutputs()), emptyMap()))
            harness.send(
                ExecutionEvent.TaskCompleted(
                    TuiNode("g"),
                    ExecutionResult.Failure(RuntimeException("boom"), 1, NoOutputs()),
                    emptyMap()
                )
            )

            // Navigation: walk down to b (logs, outputs, progress), then back and clear the
            // selection, and finally up from nothing to select the last node.
            delay(150)
            repeat(2) {
                harness.press(106, "j")
                delay(80)
            }
            harness.press(107, "k")
            delay(80)
            harness.press(KeyboardEvent.Up)
            delay(80)
            harness.press(27)
            delay(80)
            harness.press(KeyboardEvent.Up)
            delay(80)
            // Keys that do not map to a navigation action exercise the false branch.
            harness.press(106, "j", KeyboardEvent.ModifierCtrl)
            harness.press(120, "x")
            delay(80)

            // A visible prompt answers into promptAnswers; a secret one masks the buffer.
            harness.renderer.onPromptRequested(
                PromptRequest(
                    requestId = "req-1",
                    task = "deploy",
                    message = "answer: ",
                    isSecret = false,
                    elevatedTasks = listOf("install", "docker", "systemctl", "reboot")
                )
            )
            delay(200)
            harness.press(107, "k")
            harness.press(13, "\r")
            assertEquals(PromptAnswer("req-1", "k"), withTimeout(5_000) { harness.renderer.promptAnswers.receive() })

            harness.renderer.onPromptRequested(
                PromptRequest(
                    requestId = "req-2",
                    task = "deploy",
                    message = "secret: ",
                    isSecret = true,
                    elevatedTasks = emptyList()
                )
            )
            delay(200)
            harness.press(115, "s")
            harness.press(13, "\r")
            assertEquals(PromptAnswer("req-2", "s"), withTimeout(5_000) { harness.renderer.promptAnswers.receive() })

            harness.send(ExecutionEvent.PipelineCompleted(ExecutionResult.Success(NoOutputs())))
            harness.renderer.events.close()
            harness.terminal.endEvents()
            withTimeout(10_000) { harness.render.join() }
            assertTrue(harness.render.isCompleted)
        } finally {
            harness.close()
        }
    }

    @Test
    fun `render summarises up-to-date and failed pipelines`() = runBlocking {
        for (result in listOf(
            ExecutionResult.UpToDate(NoOutputs()),
            ExecutionResult.Failure(RuntimeException("boom"), 1, NoOutputs())
        )) {
            val harness = Harness()
            harness.start(this)
            try {
                harness.send(ExecutionEvent.PipelineStarted(1, graph()))
                harness.send(ExecutionEvent.PipelineCompleted(result))
                harness.renderer.events.close()
                harness.terminal.endEvents()
                withTimeout(10_000) { harness.render.join() }
            } finally {
                harness.close()
            }
        }
    }
}
