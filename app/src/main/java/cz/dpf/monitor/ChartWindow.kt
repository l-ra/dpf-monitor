package cz.dpf.monitor

import java.util.TimeZone

/**
 * The selected range is a fixed calendar-independent rolling UTC interval.
 * Every chart uses exactly the same bounds; labels use the device timezone.
 */
data class ChartWindow(val fromMs: Long, val untilMs: Long, val days: Int) {
    companion object {
        fun endingAt(days: Int, now: Long): ChartWindow {
            require(days in setOf(1, 7, 30))
            return ChartWindow(now - days * 86_400_000L, now, days)
        }
    }
}

object ChartDownsampler {
    /**
     * Return at most four points per time bucket, preserving FIRST, MIN, MAX
     * and LAST in timestamp order. In contrast with SQL AVG, a short regen
     * event or a counter reset cannot disappear between longer readings.
     * Raw samples must be sorted ascending by timestamp.
     */
    fun preserveEdges(points: List<ChartPoint>, window: ChartWindow, buckets: Int = 300): List<ChartPoint> {
        val valid = points.filter {
            it.timeMs in window.fromMs..window.untilMs && it.value.isFinite()
        }
        if (valid.isEmpty()) return emptyList()
        val bucketSize = ((window.untilMs - window.fromMs) / buckets.coerceAtLeast(1)).coerceAtLeast(1L)
        val out = ArrayList<ChartPoint>(minOf(valid.size, buckets * 4))
        var previousIndex = -1
        val batch = mutableListOf<ChartPoint>()
        fun emit() {
            if (batch.isEmpty()) return
            val selected = listOf(batch.first(), batch.minBy { it.value },
                batch.maxBy { it.value }, batch.last())
                .distinctBy { it.timeMs }
                .sortedBy { it.timeMs }
            out.addAll(selected)
            batch.clear()
        }
        for (point in valid) {
            val index = ((point.timeMs - window.fromMs) / bucketSize).toInt()
            if (previousIndex != -1 && index != previousIndex) emit()
            batch.add(point)
            previousIndex = index
        }
        emit()
        return out
    }

    /** Do not connect separate trips (or a dead adapter) by a straight line. */
    fun gapThresholdMs(): Long = 5 * 60_000L
}
