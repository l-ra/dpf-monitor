package cz.dpf.monitor

import org.junit.Assert.*
import org.junit.Test

class ChartWindowTest {
    private val now = 1_800_000_000_000L

    @Test fun timeRangesDoNotCollapseToFirstAndLastSample() {
        for (days in listOf(1, 7, 30)) {
            val window = ChartWindow.endingAt(days, now)
            assertEquals(now, window.untilMs)
            assertEquals(days * 86_400_000L, window.untilMs - window.fromMs)
        }
    }

    @Test fun selectedWindowNeverIncludesOutsideData() {
        val window = ChartWindow.endingAt(7, now)
        val points = listOf(
            ChartPoint(now - 8 * 86_400_000L, 500.0),
            ChartPoint(now - 6 * 86_400_000L, 10.0),
            ChartPoint(now - 10_000L, 20.0)
        )
        val result = ChartDownsampler.preserveEdges(points, window, 8)
        assertEquals(2, result.size)
        assertEquals(10.0, result[0].value, 0.001)
        assertEquals(20.0, result[1].value, 0.001)
    }

    @Test fun shortRegenFlagPreservedInsideOneLargeThirtyDayBucket() {
        val window = ChartWindow.endingAt(30, now)
        val base = now - 60 * 60_000L
        val samples = listOf(
            ChartPoint(base, 0.0),
            ChartPoint(base + 20_000L, 1.0), // brief active period
            ChartPoint(base + 40_000L, 1.0),
            ChartPoint(base + 60_000L, 0.0)
        )
        val result = ChartDownsampler.preserveEdges(samples, window, 5)
        assertTrue("An AVG would erase the active period", result.any { it.value == 1.0 })
        assertEquals(0.0, result.first().value, 0.01)
        assertEquals(0.0, result.last().value, 0.01)
    }

    @Test fun preservesCounterHighAndResetWithinBucket() {
        val window = ChartWindow.endingAt(30, now)
        val base = now - 40 * 60_000L
        val samples = listOf(
            ChartPoint(base, 213.0),
            ChartPoint(base + 20_000L, 214.3),
            ChartPoint(base + 40_000L, 0.3),
            ChartPoint(base + 60_000L, 0.4)
        )
        val result = ChartDownsampler.preserveEdges(samples, window, 3)
        assertTrue(result.any { it.value == 214.3 })
        assertTrue(result.any { it.value == 0.3 })
    }

    @Test fun largeTripGapIsDisconnected() {
        assertTrue(7 * 60_000L > ChartDownsampler.gapThresholdMs())
        assertFalse(30_000L > ChartDownsampler.gapThresholdMs())
    }
    @Test fun offlineGapMeansLastKnownValueNotInterpolatedMeasurement() {
        val before = ChartPoint(now - 10 * 60_000L, 15.0)
        val after = ChartPoint(now, 29.0)
        assertEquals(ChartDownsampler.LinkKind.LAST_KNOWN_VALUE,
            ChartDownsampler.linkKind(before, after))
        assertEquals(15.0, before.value, 0.001)
        assertEquals(29.0, after.value, 0.001)
        val adjacent = ChartPoint(before.timeMs + 30_000L, 16.0)
        assertEquals(ChartDownsampler.LinkKind.MEASURED,
            ChartDownsampler.linkKind(before, adjacent))
    }

    @Test fun retainsExactGapBoundaryPointsWithinSameLongBucket() {
        val window = ChartWindow.endingAt(30, now)
        val base = now - 36 * 3_600_000L
        val samples = listOf(
            ChartPoint(base, 21.0),
            ChartPoint(base + 30_000L, 25.0),
            ChartPoint(base + 10 * 60_000L, 24.0),
            ChartPoint(base + 11 * 60_000L, 20.0)
        )
        // With only one bucket, first/min/max/last alone used to discard
        // the adjacent pair of samples surrounding the 9.5-minute gap.
        val points = ChartDownsampler.preserveEdges(samples, window, 1)
        assertTrue(points.any { it.timeMs == base + 30_000L })
        assertTrue(points.any { it.timeMs == base + 10 * 60_000L })
        assertTrue(points.zipWithNext().any { (a, b) ->
            ChartDownsampler.linkKind(a, b) ==
                ChartDownsampler.LinkKind.LAST_KNOWN_VALUE &&
                a.timeMs == base + 30_000L
        })
    }

    @Test fun gapAtExactlyFiveMinutesIsMeasuredAndLongerIsAssumed() {
        val a = ChartPoint(now - 300_000L, 7.0)
        val exactlyFive = ChartPoint(now, 7.5)
        val overFive = ChartPoint(now + 1L, 7.5)
        assertEquals(ChartDownsampler.LinkKind.MEASURED,
            ChartDownsampler.linkKind(a, exactlyFive))
        assertEquals(ChartDownsampler.LinkKind.LAST_KNOWN_VALUE,
            ChartDownsampler.linkKind(a, overFive))
    }

}
