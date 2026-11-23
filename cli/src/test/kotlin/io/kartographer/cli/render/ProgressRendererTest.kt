package io.kartographer.cli.render

import io.kartographer.core.model.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream

class ProgressRendererTest {

    @Test
    fun testRecentRateEtaAndIdleFallback() {
        val timing = ProgressFormatters.Timing(startedAt = 0)
        val base = ProgressStateSnapshot(id = "copy", label = "Copy", total = 100, current = 0, unit = "rows")
        val initial = timing.format(base, now = 1_000)
        assertTrue(initial.contains("elapsed: 1s"))
        assertTrue(initial.contains("ETA: unknown"))
        val moving = timing.format(base.copy(current = 20), now = 3_000)
        assertTrue(moving.contains("10.0 rows/s"))
        assertTrue(moving.contains("ETA: 8s"))
        val stalled = timing.format(base.copy(current = 20), now = 10_000)
        assertTrue(stalled.contains("0.0 rows/s"))
        assertTrue(stalled.contains("ETA: unknown"))
        val done = timing.format(base.copy(current = 100, status = ProgressStatus.DONE), now = 11_000)
        assertTrue(done.contains("complete"))
        assertFalse(done.contains("Infinity"))
        assertFalse(done.contains("NaN"))
    }

    @Test
    fun testSnapshotMetricsForPs() {
        val state = ProgressStateSnapshot(
            id = "copy", label = "Copy", total = 100, current = 20, unit = "rows",
            startedAtMillis = 1_000, updatedAtMillis = 3_000, recentRatePerSecond = 10.0
        )
        assertTrue(ProgressFormatters.formatSnapshotMetrics(state, now = 4_000).contains("ETA: 8s"))
        assertTrue(ProgressFormatters.formatSnapshotMetrics(state, now = 9_000).contains("ETA: unknown"))
        assertTrue(ProgressFormatters.formatSnapshotMetrics(state.copy(status = ProgressStatus.DONE), now = 20_000)
            .contains("elapsed: 2s"))
    }

    private class TestNode(name: String) : Node(name)

    @Test
    fun testDeterminateIndeterminateAndCountOnlyFormatting() {
        val indet = ProgressStateSnapshot(
            id = "indet",
            label = "Scanning",
            parentId = null,
            expected = null,
            total = null,
            current = null,
            unit = "files",
            phase = "indexing",
            status = ProgressStatus.RUNNING,
            sequence = 1L
        )
        assertTrue(indet.isIndeterminate)
        val indetLine = ProgressFormatters.formatStateLine(indet, spinnerGlyph = "⠋")
        assertTrue(indetLine.contains("Scanning"))
        assertTrue(indetLine.contains("files"))
        assertTrue(indetLine.contains("indexing"))

        val countOnly = indet.copy(current = 42L)
        assertTrue(countOnly.isCountOnly)
        assertFalse(countOnly.isDeterminate)
        val countLine = ProgressFormatters.formatStateLine(countOnly)
        assertTrue(countLine.contains("42 files"))

        val determinate = countOnly.copy(expected = 100L)
        assertTrue(determinate.isDeterminate)
        val detLine = ProgressFormatters.formatStateLine(determinate)
        assertTrue(detLine.contains("[████░░░░░░]"))
        assertTrue(detLine.contains("42/100 files (42%)"))
    }

    @Test
    fun testRevisedTotalsAndOverflowClamping() {
        val revised = ProgressStateSnapshot(
            id = "rev",
            label = "Downloading",
            expected = 1000L,
            total = 800L,
            current = 200L,
            unit = "MB",
            status = ProgressStatus.RUNNING,
            sequence = 1L
        )
        val countStr = ProgressFormatters.formatCount(revised)
        // Shows discovered total 800 alongside declared expected 1000
        assertTrue(countStr.contains("200/800 MB"))
        assertTrue(countStr.contains("expected 1000"))
        assertTrue(countStr.contains("25%"))

        // Overflow: current > total
        val overflow = revised.copy(current = 900L)
        assertEquals(1.0, overflow.fraction)
        val bar = ProgressFormatters.renderBar(overflow.fraction, width = 10)
        assertEquals("[██████████]", bar)
        val overflowCount = ProgressFormatters.formatCount(overflow)
        assertTrue(overflowCount.contains("900/800 MB"))
        assertTrue(overflowCount.contains("100%"))
    }

    @Test
    fun testHierarchyMultipleRootsAndChildFailurePropagation() {
        val root1 = ProgressStateSnapshot(id = "r1", label = "Root 1", sequence = 1L)
        val child1 = ProgressStateSnapshot(id = "c1", label = "Child 1", parentId = "r1", sequence = 2L)
        val grandchild1 = ProgressStateSnapshot(
            id = "gc1",
            label = "Grandchild 1",
            parentId = "c1",
            status = ProgressStatus.FAILED,
            sequence = 3L
        )
        val root2 = ProgressStateSnapshot(id = "r2", label = "Root 2", sequence = 4L)

        val hierarchy = ProgressFormatters.buildHierarchy(listOf(root2, grandchild1, child1, root1))
        val ids = hierarchy.map { it.snapshot.id }
        // Roots in creation order: r1 before r2. Subtree r1 -> c1 -> gc1 before r2
        assertEquals(listOf("r1", "c1", "gc1", "r2"), ids)
        assertEquals(listOf(0, 1, 2, 0), hierarchy.map { it.depth })

        val r1Item = hierarchy.first { it.snapshot.id == "r1" }
        val c1Item = hierarchy.first { it.snapshot.id == "c1" }
        val r2Item = hierarchy.first { it.snapshot.id == "r2" }

        assertTrue(r1Item.hasChildFailure, "Root 1 must detect descendant failure")
        assertTrue(c1Item.hasChildFailure, "Child 1 must detect child failure")
        assertFalse(r2Item.hasChildFailure, "Root 2 has no failure")
    }

    @Test
    fun testNarrowTerminalTruncation() {
        val longState = ProgressStateSnapshot(
            id = "long-id",
            label = "A very long detailed descriptive label that would definitely wrap in narrow screens",
            expected = 100L,
            current = 50L,
            phase = "processing long batch of transactions"
        )
        val formatted = ProgressFormatters.formatStateLine(longState, maxWidth = 40)
        assertTrue(formatted.length <= 40)
        assertTrue(formatted.endsWith("..."))
    }

    @Test
    fun testMosaicReducerProgressRetention() {
        val node = TestNode("task-a")
        var state = reduce(PipelineViewState(), ExecutionEvent.TaskQueued(node))
        state = reduce(state, ExecutionEvent.TaskStarted(node))

        val snapshot = ProgressStateSnapshot(
            id = "prog-1",
            label = "Sampling",
            expected = 100L,
            current = 50L,
            status = ProgressStatus.RUNNING,
            sequence = 1L
        )
        state = reduce(state, ExecutionEvent.TaskProgress(node, "inv-1", "prog-1", null, snapshot, ProgressStatus.RUNNING))
        assertEquals(1, state.tasks["task-a"]?.progress?.size)
        assertEquals(50L, state.tasks["task-a"]?.progress?.get("prog-1")?.current)

        // Terminal task completion preserves progress
        state = reduce(state, ExecutionEvent.TaskCompleted(node, ExecutionResult.Success(NoOutputs()), emptyMap()))
        assertEquals(TaskStatus.SUCCESS, state.tasks["task-a"]?.status)
        assertEquals(1, state.tasks["task-a"]?.progress?.size)
        assertEquals("prog-1", state.tasks["task-a"]?.progress?.get("prog-1")?.id)
    }

    @Test
    fun testPlainRendererBurstSuppressionAndTerminalLastValue() = runBlocking {
        val originalOut = System.out
        val outBuffer = ByteArrayOutputStream()
        System.setOut(PrintStream(outBuffer))

        try {
            val renderer = PlainRenderer()
            val node = TestNode("burst-task")

            val renderJob = launch { renderer.render() }

            renderer.events.send(ExecutionEvent.PipelineStarted(1, io.kartographer.core.model.graph.AdjacencyList()))
            renderer.events.send(ExecutionEvent.TaskStarted(node))

            // Initial creation event
            val base = ProgressStateSnapshot(
                id = "counter",
                label = "Count items",
                expected = 1000L,
                current = 0L,
                status = ProgressStatus.RUNNING,
                sequence = 1L
            )
            renderer.events.send(ExecutionEvent.TaskProgress(node, "inv-1", "counter", null, base, ProgressStatus.RUNNING))

            // Burst of 100 rapid updates within milliseconds
            for (i in 1..100) {
                val burstSnapshot = base.copy(current = i.toLong(), sequence = (i + 1).toLong())
                renderer.events.send(ExecutionEvent.TaskProgress(node, "inv-1", "counter", null, burstSnapshot, ProgressStatus.RUNNING))
            }

            // Terminal event with final value 1000
            val doneSnapshot = base.copy(
                current = 1000L,
                status = ProgressStatus.DONE,
                sequence = 102L
            )
            renderer.events.send(ExecutionEvent.TaskProgress(node, "inv-1", "counter", null, doneSnapshot, ProgressStatus.DONE))

            renderer.events.send(ExecutionEvent.TaskCompleted(node, ExecutionResult.Success(NoOutputs())))
            renderer.events.send(ExecutionEvent.PipelineCompleted(ExecutionResult.Success(NoOutputs())))

            renderJob.join()

            val lines = outBuffer.toString().lines().filter { it.contains("Count items") }
            // Must have suppressed bursts: far fewer than 100 lines
            assertTrue(lines.size in 2..15, "Expected burst suppression but got ${lines.size} lines")
            // Must contain terminal line with final count 1000
            assertTrue(lines.last().contains("1000/1000") && lines.last().contains("[done]"), "Last line must retain terminal status and count: ${lines.last()}")
        } finally {
            System.setOut(originalOut)
        }
    }

    @Test
    fun testMosaicRendererRejectsStaleOutOfOrderSnapshots() {
        val node = TestNode("task-mosaic-stale")
        val seq1 = ProgressStateSnapshot(
            id = "p-stale",
            label = "Stale test",
            status = ProgressStatus.RUNNING,
            current = 10L,
            total = 100L,
            sequence = 1L
        )
        val seq3Terminal = ProgressStateSnapshot(
            id = "p-stale",
            label = "Stale test",
            status = ProgressStatus.DONE,
            current = 100L,
            total = 100L,
            sequence = 3L
        )
        val seq2Delayed = ProgressStateSnapshot(
            id = "p-stale",
            label = "Stale test",
            status = ProgressStatus.RUNNING,
            current = 50L,
            total = 100L,
            sequence = 2L
        )

        var state = PipelineViewState()
        // 1. Deliver seq 1
        state = reduce(state, ExecutionEvent.TaskProgress(node, "inv-1", "p-stale", null, seq1, ProgressStatus.RUNNING))
        assertEquals(ProgressStatus.RUNNING, state.tasks[node.name]?.progress?.get("p-stale")?.status)
        assertEquals(1L, state.tasks[node.name]?.progress?.get("p-stale")?.sequence)

        // 2. Deliver seq 3 (terminal)
        state = reduce(state, ExecutionEvent.TaskProgress(node, "inv-1", "p-stale", null, seq3Terminal, ProgressStatus.DONE))
        assertEquals(ProgressStatus.DONE, state.tasks[node.name]?.progress?.get("p-stale")?.status)
        assertEquals(3L, state.tasks[node.name]?.progress?.get("p-stale")?.sequence)

        // 3. Deliver seq 2 (stale out-of-order)
        state = reduce(state, ExecutionEvent.TaskProgress(node, "inv-1", "p-stale", null, seq2Delayed, ProgressStatus.RUNNING))
        // Must reject seq 2 and preserve terminal seq 3
        assertEquals(ProgressStatus.DONE, state.tasks[node.name]?.progress?.get("p-stale")?.status)
        assertEquals(3L, state.tasks[node.name]?.progress?.get("p-stale")?.sequence)
        assertEquals(100L, state.tasks[node.name]?.progress?.get("p-stale")?.current)
    }

    @Test
    fun testPlainRendererRejectsStaleOutOfOrderSnapshots() = runBlocking {
        val originalOut = System.out
        val outBuffer = ByteArrayOutputStream()
        System.setOut(PrintStream(outBuffer))

        try {
            val renderer = PlainRenderer()
            val node = TestNode("task-plain-stale")
            val renderJob = launch { renderer.render() }

            renderer.events.send(ExecutionEvent.PipelineStarted(1, io.kartographer.core.model.graph.AdjacencyList()))
            renderer.events.send(ExecutionEvent.TaskStarted(node))

            val seq1 = ProgressStateSnapshot(
                id = "p-plain",
                label = "Stale plain",
                status = ProgressStatus.RUNNING,
                current = 10L,
                total = 100L,
                sequence = 1L
            )
            val seq3Terminal = ProgressStateSnapshot(
                id = "p-plain",
                label = "Stale plain",
                status = ProgressStatus.DONE,
                current = 100L,
                total = 100L,
                sequence = 3L
            )
            val seq2Delayed = ProgressStateSnapshot(
                id = "p-plain",
                label = "Stale plain",
                status = ProgressStatus.RUNNING,
                current = 50L,
                total = 100L,
                sequence = 2L
            )

            // Deliver seq 1, then terminal seq 3, then delayed seq 2
            renderer.events.send(ExecutionEvent.TaskProgress(node, "inv-1", "p-plain", null, seq1, ProgressStatus.RUNNING))
            renderer.events.send(ExecutionEvent.TaskProgress(node, "inv-1", "p-plain", null, seq3Terminal, ProgressStatus.DONE))
            renderer.events.send(ExecutionEvent.TaskProgress(node, "inv-1", "p-plain", null, seq2Delayed, ProgressStatus.RUNNING))

            renderer.events.send(ExecutionEvent.TaskCompleted(node, ExecutionResult.Success(NoOutputs())))
            renderer.events.send(ExecutionEvent.PipelineCompleted(ExecutionResult.Success(NoOutputs())))

            renderJob.join()

            val lines = outBuffer.toString().lines().filter { it.contains("Stale plain") }
            assertEquals(2, lines.size, "Should only have creation and terminal lines, got: $lines")
            assertTrue(lines.last().contains("[done]"), "Last line must be the terminal line: ${lines.last()}")
            assertTrue(lines.last().contains("100/100"), "Last line must retain sequence 3 count: ${lines.last()}")
        } finally {
            System.setOut(originalOut)
        }
    }
}
