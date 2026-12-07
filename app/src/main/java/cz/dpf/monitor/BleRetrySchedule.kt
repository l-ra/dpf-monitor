package cz.dpf.monitor

/** Active retry intervals; OS presence callbacks can wake a sleeping worker early. */
object BleRetrySchedule {
    fun delayMs(absentMs: Long): Long = when {
        absentMs < 120_000L -> 5_000L
        absentMs < 600_000L -> 15_000L
        absentMs < 3_600_000L -> 60_000L
        absentMs < 21_600_000L -> 300_000L
        else -> 900_000L
    }
}
