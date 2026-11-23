package io.kartographer.cli.render

import io.kartographer.core.model.ProgressStateSnapshot
import io.kartographer.core.model.ProgressStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ProgressFormattersTest {

    @Test
    fun `state line renders each terminal status with its glyph and text`() {
        val base = ProgressStateSnapshot(
            id = "id", label = "Label", expected = 10, current = 5, unit = "rows",
            phase = "copying", status = ProgressStatus.RUNNING, sequence = 1,
            startedAtMillis = 1_000, updatedAtMillis = 2_000
        )
        val timing = ProgressFormatters.Timing(startedAt = 0)

        val running = ProgressFormatters.formatStateLine(base, depth = 2, timing = timing)
        assertTrue(running.startsWith("    "))
        assertTrue(running.contains("Label:"))
        assertTrue(running.contains(" - copying"))
        assertFalse(running.contains("[done]"))

        val done = ProgressFormatters.formatStateLine(base.copy(status = ProgressStatus.DONE), timing = timing)
        assertTrue(done.contains("✓"))
        assertTrue(done.contains("[done]"))

        val failed = ProgressFormatters.formatStateLine(base.copy(status = ProgressStatus.FAILED), timing = timing)
        assertTrue(failed.contains("✗"))
        assertTrue(failed.contains("[failed]"))

        val cancelled = ProgressFormatters.formatStateLine(base.copy(status = ProgressStatus.CANCELLED), timing = timing)
        assertTrue(cancelled.contains("■"))
        assertTrue(cancelled.contains("[cancelled]"))
    }

    @Test
    fun `truncation is skipped when there is no room for an ellipsis`() {
        val long = ProgressStateSnapshot(id = "id", label = "A".repeat(100), current = 1)
        assertEquals(ProgressFormatters.formatStateLine(long, maxWidth = 5), ProgressFormatters.formatStateLine(long, maxWidth = 5))
        val rendered = ProgressFormatters.formatStateLine(long, maxWidth = 5)
        assertFalse(rendered.endsWith("..."), "a 5-column budget cannot fit an ellipsis")
        assertTrue(rendered.length > 5)
    }

    @Test
    fun `snapshot metrics fall back to unknown elapsed for snapshots without a start`() {
        val snapshot = ProgressStateSnapshot(id = "id", label = "L", total = 100, current = 10)
        val metrics = ProgressFormatters.formatSnapshotMetrics(snapshot, now = 5_000)
        assertTrue(metrics.contains("elapsed: unknown"))
        assertTrue(metrics.contains("items/s"))
        assertTrue(metrics.contains("ETA: unknown"))
    }

    @Test
    fun `snapshot metrics guard zero, negative and absurd denominators`() {
        val zeroTotal = ProgressStateSnapshot(
            id = "id", label = "L", total = 0, current = 0, unit = "rows",
            startedAtMillis = 1_000, updatedAtMillis = 2_000, recentRatePerSecond = 5.0
        )
        // current >= total is "complete" even when the denominator is zero.
        assertTrue(ProgressFormatters.formatSnapshotMetrics(zeroTotal, now = 3_000).contains("complete"))

        val negativeCurrent = zeroTotal.copy(total = 10, current = -5)
        assertTrue(ProgressFormatters.formatSnapshotMetrics(negativeCurrent, now = 3_000).contains("ETA: unknown"))

        val slow = zeroTotal.copy(total = 1_000_000_000L, current = 1, recentRatePerSecond = 0.000_001)
        assertTrue(ProgressFormatters.formatSnapshotMetrics(slow, now = 3_000).contains("ETA: unknown"))

        val infiniteRate = zeroTotal.copy(total = 100, current = 10, recentRatePerSecond = Double.POSITIVE_INFINITY)
        assertTrue(ProgressFormatters.formatSnapshotMetrics(infiniteRate, now = 3_000).contains("0.0 rows/s"))

        val complete = zeroTotal.copy(total = 10, current = 10)
        assertTrue(ProgressFormatters.formatSnapshotMetrics(complete, now = 3_000).contains("complete"))
    }

    @Test
    fun `timing without a start time samples updates and completes`() {
        val timing = ProgressFormatters.Timing(startedAt = 1_000)
        val snapshot = ProgressStateSnapshot(id = "id", label = "L", total = 10, current = 0)
        assertTrue(timing.format(snapshot, now = 2_000).contains("elapsed: 1s"))

        val moving = snapshot.copy(current = 5)
        assertTrue(timing.format(moving, now = 3_000).contains("5.0 items/s"))

        val done = snapshot.copy(current = 10, status = ProgressStatus.DONE)
        assertTrue(timing.format(done, now = 4_000).contains("complete"))

        val ahead = snapshot.copy(current = 20)
        assertTrue(timing.format(ahead, now = 5_000).contains("complete"))
    }

    @Test
    fun `bars clamp and absent fractions render nothing`() {
        assertEquals("", ProgressFormatters.renderBar(null))
        assertEquals("[░░░░░░░░░░]", ProgressFormatters.renderBar(-0.5))
        assertEquals("[██████░░░░]", ProgressFormatters.renderBar(0.6))
        assertEquals("[░░░░]", ProgressFormatters.renderBar(0.0, width = 4))
    }

    @Test
    fun `counts handle indeterminate, count-only and revised denominators`() {
        val indeterminate = ProgressStateSnapshot(id = "id", label = "L")
        assertEquals("indeterminate", ProgressFormatters.formatCount(indeterminate))

        val countOnly = indeterminate.copy(current = 3)
        assertEquals("3", ProgressFormatters.formatCount(countOnly))
        assertEquals("3 files", ProgressFormatters.formatCount(countOnly.copy(unit = "files")))

        val zeroDenominator = countOnly.copy(expected = 0)
        assertEquals("3/0 (0%)", ProgressFormatters.formatCount(zeroDenominator))

        val matching = countOnly.copy(expected = 10, total = 10)
        assertEquals("3/10 (30%)", ProgressFormatters.formatCount(matching))

        val missingCurrent = matching.copy(current = null)
        assertEquals("0/10 (0%)", ProgressFormatters.formatCount(missingCurrent))
    }

    @Test
    fun `hierarchy treats orphaned parents as roots and keeps empty input empty`() {
        assertTrue(ProgressFormatters.buildHierarchy(emptyList()).isEmpty())

        val orphan = ProgressStateSnapshot(id = "child", label = "Child", parentId = "missing", sequence = 2)
        val root = ProgressStateSnapshot(id = "root", label = "Root", sequence = 1)
        val hierarchy = ProgressFormatters.buildHierarchy(listOf(orphan, root))

        assertEquals(listOf("root", "child"), hierarchy.map { it.snapshot.id })
        assertEquals(listOf(0, 0), hierarchy.map { it.depth })
        assertFalse(hierarchy.any { it.hasChildFailure })
    }
}
