package cz.dpf.monitor

import kotlin.math.max
import kotlin.math.min

enum class RegenPhase {
    UNKNOWN, IDLE, APPROACHING, ACTIVE, FINISH_PENDING,
    COOL_DOWN, COMPLETED, INTERRUPTED, UNRESOLVED
}
enum class EventKind {
    APPROACHING, START, COMPLETE, INTERRUPT, UNRESOLVED, NEXT_TRIP_WARNING
}
data class EngineEvent(val kind: EventKind, val text: String, val sound: Boolean = false)

data class EngineView(
    val phase: RegenPhase,
    val flag: RegenFlag,
    val triggerPercent: Double?,
    val distanceKm: Double?,
    val secondsSinceLast: Double?,
    val sootGrams: Double?,
    val tempA: Double?,
    val tempB: Double?,
    val elapsedSeconds: Long?,
    val remainingSeconds: Long?,
    val nextStartSeconds: Long?,
    val activeSince: Long,
    val lastCompletedAt: Long,
    val lastDurationSeconds: Long?,
    val partial: Boolean,
    val lastSampleAt: Long,
    val dataAgeSeconds: Long,
    val lastFlagAt: Long
)

/**
 * The evidence belongs to a regeneration session, not to the state entered
 * when a second "passive" 018B packet arrives. Counters may reset earlier.
 *
 * The old implementation overwrote its "before" counter with zero when it
 * entered COOL_DOWN, then declared INTERRUPT after 90 seconds. This is now
 * explicitly impossible: counter baselines and reset evidence are latched.
 */
class RegenEngine {
    var phase = RegenPhase.UNKNOWN
        private set
    var activeSince = 0L
        private set
    var lastCompletedAt = 0L
        private set
    var lastDurationSeconds: Long? = null
        private set
    var lastDistanceBefore: Double? = null
        private set
    var lastTimeBefore: Double? = null
        private set
    var pendingSince = 0L
        private set
    var resetDistance = false
        private set
    var resetTime = false
        private set
    var endObserved = false
        private set
    var disconnectSince = 0L
        private set
    var lastActiveObservedAt = 0L
        private set
    var nextTripWarningPending = false
        private set
    var startSoot: Double? = null
        private set

    private val values = mutableMapOf<String, SensorValue>()
    private val triggerPoints = ArrayDeque<Pair<Long, Double>>()
    private val durations = ArrayDeque<Long>()
    private var activeStreak = 0
    private var offStreak = 0
    private var offConfirmed = false
    private var minSoot = Double.POSITIVE_INFINITY
    private var lastCriterion: Double? = null
    private var lastRpmAt = 0L
    private var lastRpm = 0.0
    private var tripWarningIssued = false
    private var lastDistanceResetAt = 0L
    private var lastTimeResetAt = 0L

    private val pendingPhases = setOf(
        RegenPhase.ACTIVE, RegenPhase.FINISH_PENDING,
        RegenPhase.COOL_DOWN, RegenPhase.UNRESOLVED, RegenPhase.INTERRUPTED
    )

    /** Old persisted COOL_DOWN is retained for safe backwards compatibility. */
    fun restore(
        savedPhase: RegenPhase,
        savedActiveSince: Long,
        savedCompletedAt: Long,
        savedDuration: Long?,
        savedDistanceBefore: Double?,
        savedTimeBefore: Double?,
        now: Long,
        savedDistanceReset: Boolean = false,
        savedTimeReset: Boolean = false,
        savedEndObserved: Boolean = false,
        savedDisconnectSince: Long = 0,
        savedLastActiveObservedAt: Long = 0,
        savedTripWarningPending: Boolean = false,
        savedStartSoot: Double? = null
    ) {
        activeSince = savedActiveSince
        lastCompletedAt = savedCompletedAt
        lastDurationSeconds = savedDuration
        lastDistanceBefore = savedDistanceBefore?.takeIf { it >= 10.0 }
        lastTimeBefore = savedTimeBefore?.takeIf { it >= 180.0 }
        resetDistance = savedDistanceReset
        resetTime = savedTimeReset
        endObserved = savedEndObserved
        lastActiveObservedAt = savedLastActiveObservedAt
        startSoot = savedStartSoot
        phase = when (savedPhase) {
            RegenPhase.ACTIVE, RegenPhase.FINISH_PENDING, RegenPhase.COOL_DOWN -> RegenPhase.UNRESOLVED
            else -> savedPhase
        }
        disconnectSince = if (phase in pendingPhases) {
            savedDisconnectSince.takeIf { it > 0 } ?: now
        } else 0
        nextTripWarningPending = savedTripWarningPending ||
            phase in setOf(RegenPhase.UNRESOLVED, RegenPhase.INTERRUPTED)
        pendingSince = if (phase == RegenPhase.UNRESOLVED) now else 0
        tripWarningIssued = false
    }

    /** Do not treat a short BLE reconnect as another trip. */
    fun onConnectionLost(now: Long = System.currentTimeMillis()): EngineEvent? {
        if (phase !in setOf(RegenPhase.ACTIVE, RegenPhase.FINISH_PENDING, RegenPhase.COOL_DOWN)) return null
        phase = RegenPhase.UNRESOLVED
        disconnectSince = now
        nextTripWarningPending = true
        pendingSince = now
        return EngineEvent(
            EventKind.UNRESOLVED,
            "Spojení během regenerace skončilo; dokončení zatím nelze ověřit."
        )
    }

    /** Kept for old callers; reconnect alone must NEVER generate a next-trip alert. */
    @Deprecated("Use a validated 010C RPM observation through consume()")
    fun onTripVerified(): EngineEvent? = null

    /** Upgrade path for a false INTERRUPT that stored telemetry proves completed. */
    fun recoverHistoricalCompletion(confirmedAt: Long) {
        if (phase !in setOf(RegenPhase.INTERRUPTED, RegenPhase.UNRESOLVED, RegenPhase.FINISH_PENDING))
            return
        phase = RegenPhase.COMPLETED
        lastCompletedAt = confirmedAt
        activeSince = 0L
        disconnectSince = 0L
        nextTripWarningPending = false
        lastDistanceBefore = null
        lastTimeBefore = null
        resetDistance = false
        resetTime = false
        endObserved = false
        pendingSince = 0
    }

    private fun beginNewSession(at: Long) {
        activeSince = at
        lastActiveObservedAt = at
        lastDistanceBefore = values["22208D"]?.takeIf { at - it.timestamp in 0L..120_000L }
            ?.number?.takeIf { it >= 10.0 }
        lastTimeBefore = values["222089"]?.takeIf { at - it.timestamp in 0..120_000L }
            ?.number?.takeIf { it >= 180.0 }
        resetDistance = false
        resetTime = false
        lastDistanceResetAt = 0L
        lastTimeResetAt = 0L
        endObserved = false
        offConfirmed = false
        pendingSince = 0
        disconnectSince = 0
        nextTripWarningPending = false
        tripWarningIssued = false
        startSoot = values["22208B"]?.number
        minSoot = Double.POSITIVE_INFINITY
    }

    private fun recordCounter(command: String, number: Double, at: Long) {
        if (activeSince <= 0 || phase !in pendingPhases) return
        when (command) {
            "22208D" -> {
                val high = lastDistanceBefore
                if (high != null && high >= 10.0 &&
                    number < 2.0 && high - number > 5.0) {
                    resetDistance = true
                    if (lastDistanceResetAt == 0L) lastDistanceResetAt = at
                } else if (!resetDistance && number >= 10.0)
                    lastDistanceBefore = max(high ?: 0.0, number)
            }
            "222089" -> {
                val high = lastTimeBefore
                if (high != null && high >= 180.0 &&
                    number < 45.0 && high - number > 120.0) {
                    resetTime = true
                    if (lastTimeResetAt == 0L) lastTimeResetAt = at
                } else if (!resetTime && number >= 180.0)
                    lastTimeBefore = max(high ?: 0.0, number)
            }
        }
    }

    fun consume(sensor: SensorValue): List<EngineEvent> {
        val events = mutableListOf<EngineEvent>()
        val now = sensor.timestamp
        // Previous, valid counter evidence must not be overwritten by a low
        // reset value between the first and second passive 018B responses.
        values[sensor.command] = sensor
        when (sensor.command) {
            "018B" -> {
                if (sensor.triggerPercent != null) {
                    lastCriterion = sensor.triggerPercent
                    triggerPoints.addLast(now to sensor.triggerPercent)
                    while (triggerPoints.isNotEmpty() &&
                        now - triggerPoints.first().first > 45 * 60_000L)
                        triggerPoints.removeFirst()
                }
                when (sensor.flag) {
                    RegenFlag.ACTIVE -> {
                        activeStreak++
                        offStreak = 0
                        if (activeStreak >= 2) {
                            if (phase == RegenPhase.ACTIVE) {
                                lastActiveObservedAt = now
                            } else if (activeSince > 0 && phase in pendingPhases) {
                                // Resume same interrupted/unresolved session; no new
                                // loud alarm and no "previous trip" notification.
                                phase = RegenPhase.ACTIVE
                                lastActiveObservedAt = now
                                endObserved = false
                                offConfirmed = false
                            } else {
                                beginNewSession(now)
                                phase = RegenPhase.ACTIVE
                                events += EngineEvent(
                                    EventKind.START, "Spuštěna aktivní regenerace DPF.", sound = true
                                )
                            }
                        }
                    }
                    RegenFlag.INACTIVE, RegenFlag.PASSIVE -> {
                        activeStreak = 0
                        offStreak++
                        if (activeSince > 0 && phase in pendingPhases) {
                            // First passive frame is enough to observe transition,
                            // but require two to confirm it for completion.
                            endObserved = true
                            if (offStreak >= 2) {
                                offConfirmed = true
                                if (phase != RegenPhase.INTERRUPTED) phase = RegenPhase.FINISH_PENDING
                                if (pendingSince == 0L) pendingSince = now
                            }
                        } else if (phase == RegenPhase.UNKNOWN && offStreak >= 2) {
                            phase = RegenPhase.IDLE
                        }
                    }
                    else -> { activeStreak = 0; offStreak = 0 }
                }
            }
            "22208D", "222089" -> if (sensor.number != null)
                recordCounter(sensor.command, sensor.number, now)
            "22208B" -> if (activeSince > 0 && phase in pendingPhases && sensor.number != null) {
                minSoot = min(minSoot, sensor.number)
            }
            "010C" -> {
                if (sensor.number != null) {
                    lastRpm = sensor.number
                    lastRpmAt = now
                }
            }
        }

        // If counters reset during ACTIVE and the first passive is observed,
        // never lose that evidence when entering FINISH_PENDING later.
        if (activeSince > 0 && phase in pendingPhases && endObserved &&
            offConfirmed && resetDistance && resetTime) {
            val duration = max(0L, ((lastActiveObservedAt.takeIf { it > 0 } ?: now) - activeSince) / 1000)
            if (duration in 180L..3600L) {
                lastDurationSeconds = duration
                durations.addLast(duration)
                while (durations.size > 20) durations.removeFirst()
            }
            lastCompletedAt = max(lastDistanceResetAt, lastTimeResetAt).takeIf { it > 0 } ?: now
            activeSince = 0L
            phase = RegenPhase.COMPLETED
            pendingSince = 0L
            disconnectSince = 0L
            nextTripWarningPending = false
            tripWarningIssued = false
            resetDistance = false
            resetTime = false
            endObserved = false
            lastDistanceBefore = null
            lastTimeBefore = null
            events += EngineEvent(
                EventKind.COMPLETE, "Regenerace DPF dokončena – ověřen reset vzdálenosti i času."
            )
        } else if (phase == RegenPhase.FINISH_PENDING && pendingSince > 0L &&
            now - pendingSince >= 120_000L) {
            // Missing reset evidence is NOT proof of interruption.
            // Keep the session and the counters for a future ECU reading.
            phase = RegenPhase.UNRESOLVED
            nextTripWarningPending = true
            if (disconnectSince == 0L) disconnectSince = now
            events += EngineEvent(
                EventKind.UNRESOLVED, "Konec aktivní fáze je neověřený; čekám na další data ECU."
            )
        }

        // A genuine new engine-running observation AFTER a long gap can
        // establish a new trip. Do not send warning on a 15-second BLE reconnect.
        if (nextTripWarningPending && !tripWarningIssued &&
            phase in setOf(RegenPhase.UNRESOLVED, RegenPhase.INTERRUPTED) &&
            sensor.command == "010C" && lastRpm >= 450 &&
            disconnectSince > 0 && now - disconnectSince >= 15 * 60_000L) {
            // First allow fresh ECU counter observations to settle. If complete,
            // the completion branch above already cleared the pending warning.
            val dist = values["22208D"]
            val time = values["222089"]
            val flag = values["018B"]
            if (dist != null && time != null && flag != null &&
                dist.timestamp > disconnectSince && time.timestamp > disconnectSince &&
                flag.timestamp > disconnectSince &&
                now - dist.timestamp < 120_000L && now - time.timestamp < 120_000L &&
                flag.flag != RegenFlag.ACTIVE) {
                tripWarningIssued = true
                nextTripWarningPending = false
                val unresolved = "Předchozí regenerace nebyla potvrzena; ověřuji ECU."
                val definiteNonReset = !resetDistance && !resetTime &&
                    (dist.number ?: 0.0) > 10 && (time.number ?: 0.0) > 180 &&
                    (values["22208B"]?.takeIf {
                        it.timestamp > disconnectSince && now - it.timestamp < 120_000L
                    }?.number ?: 0.0) > 12
                if (definiteNonReset) {
                    phase = RegenPhase.INTERRUPTED
                    events += EngineEvent(
                        EventKind.INTERRUPT,
                        "Předchozí regenerace pravděpodobně nedoběhla; ECU čítače se neresetovaly."
                    )
                } else {
                    events += EngineEvent(EventKind.NEXT_TRIP_WARNING, unresolved)
                }
            }
        }

        if (phase == RegenPhase.IDLE && (lastCriterion ?: 0.0) >= 85.0) {
            phase = RegenPhase.APPROACHING
            events += EngineEvent(
                EventKind.APPROACHING,
                "DPF se blíží regeneraci – orientační kritérium alespoň 85 %."
            )
        }
        if (phase == RegenPhase.APPROACHING && (lastCriterion ?: 0.0) < 75)
            phase = RegenPhase.IDLE
        if (phase == RegenPhase.COMPLETED && sensor.command == "018B" &&
            sensor.flag == RegenFlag.INACTIVE) phase = RegenPhase.IDLE
        return events
    }

    fun snapshot(now: Long): EngineView {
        val pid = values["018B"]
        val elapsed = if (phase == RegenPhase.ACTIVE) {
            val counter = values["22207D"]
            if (counter != null && counter.number != null &&
                now - counter.timestamp in 0..30_000L) counter.number.toLong()
            else if (activeSince > 0) ((now - activeSince) / 1000).coerceAtLeast(0)
            else null
        } else null
        val target = if (durations.isNotEmpty()) durations.sorted()[durations.size / 2]
            else lastDurationSeconds ?: 1036L
        val last = values.values.maxOfOrNull { it.timestamp } ?: 0
        return EngineView(
            phase, pid?.flag ?: RegenFlag.UNKNOWN, pid?.triggerPercent,
            values["22208D"]?.number, values["222089"]?.number,
            values["22208B"]?.number, values["22449A"]?.number, values["22449B"]?.number,
            elapsed, elapsed?.let { max(0L, target - it) },
            estimateNext(now), activeSince, lastCompletedAt,
            lastDurationSeconds, pid?.partial ?: false,
            last, if (last == 0L) Long.MAX_VALUE else max(0L, (now - last) / 1000),
            pid?.timestamp ?: 0L
        )
    }

    private fun estimateNext(now: Long): Long? {
        if (phase in pendingPhases) return null
        val current = lastCriterion ?: return null
        if (current < 80) return null
        val start = triggerPoints.firstOrNull { now - it.first >= 8 * 60_000L } ?: return null
        val seconds = (now - start.first) / 1000.0
        val delta = current - start.second
        if (seconds < 480 || delta < 1.0) return null
        val rate = delta / seconds
        if (rate !in 0.0001..0.05) return null
        return ((100 - current) / rate).toLong().coerceIn(0L, 4L * 3600L)
    }
}
