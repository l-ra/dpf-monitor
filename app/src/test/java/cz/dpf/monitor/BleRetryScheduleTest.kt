package cz.dpf.monitor

import org.junit.Assert.assertEquals
import org.junit.Test

class BleRetryScheduleTest {
    @Test fun exactBoundaries() {
        val cases = listOf(0L to 5_000L, 119_999L to 5_000L,
            120_000L to 15_000L, 599_999L to 15_000L,
            600_000L to 60_000L, 3_599_999L to 60_000L,
            3_600_000L to 120_000L, 21_599_999L to 120_000L,
            21_600_000L to 120_000L, 259_200_000L to 120_000L)
        cases.forEach { (elapsed, expected) -> assertEquals(expected, BleRetrySchedule.delayMs(elapsed)) }
    }
}
