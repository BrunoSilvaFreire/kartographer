package io.kartographer.cli.render

import io.kartographer.core.model.ProgressStateSnapshot
import io.kartographer.core.model.ProgressStatus
import kotlin.math.roundToInt

data class HierarchyItem(
    val snapshot: ProgressStateSnapshot,
    val depth: Int,
    val hasChildFailure: Boolean = false
)

object ProgressFormatters {

    fun formatSnapshotMetrics(snapshot: ProgressStateSnapshot, now: Long = System.currentTimeMillis()): String {
        val end = if (snapshot.status.isTerminal && snapshot.updatedAtMillis > 0) snapshot.updatedAtMillis else now
        val elapsed = if (snapshot.startedAtMillis > 0) formatDuration((end - snapshot.startedAtMillis).coerceAtLeast(0) / 1000)
            else "unknown"
        val rate = if (snapshot.status == ProgressStatus.RUNNING && now - snapshot.updatedAtMillis <= 5_000L)
            snapshot.recentRatePerSecond.takeIf { it.isFinite() && it > 0.0 } ?: 0.0 else 0.0
        val total = snapshot.effectiveDenominator
        val current = snapshot.current ?: 0L
        val eta = when {
            snapshot.status == ProgressStatus.DONE || (total != null && current >= total) -> "complete"
            total == null || current <= 0 || rate <= 0.0 -> "ETA: unknown"
            else -> {
                val seconds = (total - current) / rate
                if (!seconds.isFinite() || seconds > 315_360_000) "ETA: unknown"
                else "ETA: ${formatDuration(seconds.toLong())}"
            }
        }
        return "elapsed: $elapsed, ${"%.1f".format(java.util.Locale.ROOT, rate)} ${snapshot.unit ?: "items"}/s, $eta"
    }

    /** Rates use the last five seconds of observed updates, including idle time. */
    class Timing(private val startedAt: Long = System.currentTimeMillis()) {
        private val samples = ArrayDeque<Pair<Long, Long>>()

        fun format(snapshot: ProgressStateSnapshot, now: Long = System.currentTimeMillis()): String {
            if (snapshot.startedAtMillis > 0) return formatSnapshotMetrics(snapshot, now)
            val current = snapshot.current ?: 0L
            if (samples.isEmpty() || samples.last().second != current) samples.addLast(now to current)
            val cutoff = now - 5_000L
            while (samples.size > 1 && samples[1].first <= cutoff) samples.removeFirst()
            val elapsed = formatDuration(((now - startedAt).coerceAtLeast(0L) / 1_000L))
            val first = samples.first()
            val seconds = (now - first.first).toDouble() / 1_000.0
            val rate = if (seconds > 0 && current > first.second) (current - first.second) / seconds else 0.0
            val rateText = "%.1f".format(java.util.Locale.ROOT, rate)
            val total = snapshot.effectiveDenominator
            val etaSeconds = if (total != null && rate > 0.0) (total - current) / rate else Double.NaN
            val remaining = if (snapshot.status == ProgressStatus.DONE) "complete"
                else if (total == null || current <= 0 || rate <= 0.0) "ETA: unknown"
                else if (current >= total) "complete"
                else if (!etaSeconds.isFinite() || etaSeconds > 315_360_000) "ETA: unknown"
                else "ETA: ${formatDuration(etaSeconds.toLong())}"
            return "elapsed: $elapsed, $rateText ${snapshot.unit ?: "items"}/s, $remaining"
        }
    }

    private fun formatDuration(seconds: Long): String = when {
        seconds >= 3600 -> "${seconds / 3600}h ${(seconds % 3600) / 60}m ${seconds % 60}s"
        seconds >= 60 -> "${seconds / 60}m ${seconds % 60}s"
        else -> "${seconds}s"
    }

    fun renderBar(fraction: Double?, width: Int = 10): String {
        if (fraction == null) return ""
        val clamped = fraction.coerceIn(0.0, 1.0)
        val filled = (clamped * width).roundToInt().coerceIn(0, width)
        return "[" + "█".repeat(filled) + "░".repeat(width - filled) + "]"
    }

    fun formatCount(snapshot: ProgressStateSnapshot): String {
        val unitSuffix = snapshot.unit?.let { " $it" }.orEmpty()
        return when {
            snapshot.isDeterminate -> {
                val cur = snapshot.current ?: 0L
                val denom = snapshot.effectiveDenominator!!
                val pct = ((snapshot.fraction ?: 0.0) * 100).toInt()
                if (snapshot.total != null && snapshot.expected != null && snapshot.total != snapshot.expected) {
                    "$cur/$denom$unitSuffix (expected ${snapshot.expected}, $pct%)"
                } else {
                    "$cur/$denom$unitSuffix ($pct%)"
                }
            }
            snapshot.isCountOnly -> {
                "${snapshot.current}$unitSuffix"
            }
            else -> {
                unitSuffix.trim().ifEmpty { "indeterminate" }
            }
        }
    }

    fun formatStateLine(
        snapshot: ProgressStateSnapshot,
        spinnerGlyph: String = "⠋",
        depth: Int = 0,
        maxWidth: Int = 120,
        barWidth: Int = 10,
        timing: Timing? = null
    ): String {
        val indent = "  ".repeat(depth)
        val glyph = when (snapshot.status) {
            ProgressStatus.RUNNING -> spinnerGlyph
            ProgressStatus.DONE -> "✓"
            ProgressStatus.FAILED -> "✗"
            ProgressStatus.CANCELLED -> "■"
        }
        val bar = if (snapshot.isDeterminate) renderBar(snapshot.fraction, barWidth) + " " else ""
        val count = formatCount(snapshot)
        val phase = snapshot.phase?.let { " - $it" }.orEmpty()
        val statusText = when (snapshot.status) {
            ProgressStatus.DONE -> " [done]"
            ProgressStatus.FAILED -> " [failed]"
            ProgressStatus.CANCELLED -> " [cancelled]"
            ProgressStatus.RUNNING -> ""
        }
        val metrics = timing?.format(snapshot)?.let { " | $it" }.orEmpty()
        val full = "$indent$glyph ${snapshot.label}: $bar$count$metrics$phase$statusText"
        return if (full.length > maxWidth && maxWidth > 5) full.take(maxWidth - 3) + "..." else full
    }

    fun buildHierarchy(states: Collection<ProgressStateSnapshot>): List<HierarchyItem> {
        if (states.isEmpty()) return emptyList()
        val stateMap = states.associateBy { it.id }
        val childrenByParent = LinkedHashMap<String?, MutableList<ProgressStateSnapshot>>()
        for (state in states.sortedBy { it.sequence }) {
            val parent = if (state.parentId != null && stateMap.containsKey(state.parentId)) state.parentId else null
            childrenByParent.computeIfAbsent(parent) { mutableListOf() }.add(state)
        }

        fun hasDescendantFailure(id: String): Boolean {
            val children = childrenByParent[id].orEmpty()
            return children.any { it.status == ProgressStatus.FAILED || hasDescendantFailure(it.id) }
        }

        val result = mutableListOf<HierarchyItem>()
        fun visit(item: ProgressStateSnapshot, depth: Int) {
            result.add(HierarchyItem(item, depth, hasChildFailure = hasDescendantFailure(item.id)))
            val children = childrenByParent[item.id].orEmpty()
            for (child in children) {
                visit(child, depth + 1)
            }
        }

        for (root in childrenByParent[null].orEmpty()) {
            visit(root, 0)
        }
        return result
    }
}
