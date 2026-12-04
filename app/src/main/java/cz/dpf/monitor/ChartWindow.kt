package cz.dpf.monitor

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
     * Retain FIRST, MIN, MAX, LAST, plus endpoints of measurement gaps
     * in each bucket, in timestamp order. In contrast with SQL AVG, a short regen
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
            // Retain both ends of any offline interval even when first/min/
            // max/last would otherwise discard that exact gap boundary.
            val gapEndpoints = mutableListOf<ChartPoint>()
            for (i in 1 until batch.size) {
                if (isUnobservedGap(batch[i - 1].timeMs, batch[i].timeMs)) {
                    gapEndpoints += batch[i - 1]
                    gapEndpoints += batch[i]
                }
            }
            val selected = (listOf(batch.first(), batch.minBy { it.value },
                batch.maxBy { it.value }, batch.last()) + gapEndpoints)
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

    /**
     * A non-measured span is visualized as last-observed-value hold, never
     * as a measured linearly interpolated value. It is an assumption, not ECU
     * evidence of a stable sensor value.
     */
    fun gapThresholdMs(): Long = 5 * 60_000L

    fun isUnobservedGap(beforeMs: Long, afterMs: Long): Boolean =
        afterMs - beforeMs > gapThresholdMs()

    /** Link model shared by drawing and JVM tests. */
    enum class LinkKind { MEASURED, LAST_KNOWN_VALUE }

    fun linkKind(before: ChartPoint, after: ChartPoint): LinkKind =
        if (isUnobservedGap(before.timeMs, after.timeMs))
            LinkKind.LAST_KNOWN_VALUE else LinkKind.MEASURED
}
