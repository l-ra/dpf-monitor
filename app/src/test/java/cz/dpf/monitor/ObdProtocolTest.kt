package cz.dpf.monitor

import org.junit.Assert.*
import org.junit.Test

class ObdProtocolTest {
    @Test fun realActiveFirstFrame() {
        val r = ObdProtocol.parse("018B", "7E81009418B5303FF00\r\r>")
        assertTrue(r.valid)
        assertFalse(r.complete)
        val v = ObdProtocol.decode("018B", "7E81009418B5303FF00\r\r>", 1000L)!!
        assertEquals(RegenFlag.ACTIVE, v.flag)
        assertEquals(100.0, v.triggerPercent!!, 0.0001)
        assertTrue(v.partial)
    }
    @Test fun measuredScaleFromUserLog() {
        assertEquals(132.0, ObdProtocol.decode("22208D", "7E80562208D0528", 0L)!!.number!!, 0.00001)
        assertEquals(768.0 * .64, ObdProtocol.decode("22207D", "7E80562207D0300", 0L)!!.number!!, 0.00001)
        assertEquals(140.15, ObdProtocol.decode("22449B", "7E80562449B1025", 0L)!!.number!!, 0.0001)
    }
    @Test fun nrcPendingThenPositive() {
        val r = ObdProtocol.parse("22208B", "7E8037F2278\r7E80562208B0960")
        assertTrue(r.valid)
        assertEquals(24.0, ObdProtocol.decode("22208B", r.raw, 1)!!.number!!, .00001)
    }
    @Test fun incompleteReplyNeverGeneratesVin() {
        val part = "7E8101462F190544D42"
        assertNull(ObdProtocol.vin(part, "22F190"))
    }
    @Test fun vinRequiresExact17Characters() {
        val vin = "TMBJK7NE0K0123456"
        assertEquals(17, vin.length)
        val hex = vin.toByteArray(Charsets.US_ASCII).joinToString("") { "%02X".format(it) }
        assertEquals(vin, ObdProtocol.vin("62F190" + hex, "22F190"))
    }
    @Test fun completeIsoTp() {
        val frames = "7E81009418B5303FF00\r7E82100000000000000"
        val result = ObdProtocol.parse("018B", frames)
        assertTrue(result.complete)
        assertEquals(RegenFlag.ACTIVE, ObdProtocol.decode("018B", frames, 1L)!!.flag)
    }
}

class RegenEngineTest {
    private fun sample(cmd: String, at: Long, n: Double? = null, flag: RegenFlag? = null) =
        SensorValue(cmd, at, number = n, flag = flag,
            triggerPercent = if (cmd == "018B") 100.0 else null)

    private fun start(engine: RegenEngine, t: Long) {
        engine.consume(sample("22208D", t, 180.0))
        engine.consume(sample("222089", t + 100, 19_000.0))
        engine.consume(sample("22208B", t + 150, 24.0))
        engine.consume(sample("018B", t + 300, flag = RegenFlag.ACTIVE))
        assertEquals(EventKind.START,
            engine.consume(sample("018B", t + 1500, flag = RegenFlag.ACTIVE)).single().kind)
    }

    @Test fun ordinaryFinishRequiresTwoIndependentResets() {
        val t = 1_000_000L
        val e = RegenEngine()
        start(e, t)
        e.consume(sample("018B", t + 1_030_000, flag = RegenFlag.PASSIVE))
        e.consume(sample("018B", t + 1_031_500, flag = RegenFlag.PASSIVE))
        assertEquals(RegenPhase.FINISH_PENDING, e.phase)
        assertTrue(e.consume(sample("22208D", t + 1_033_000, 0.1)).isEmpty())
        val done = e.consume(sample("222089", t + 1_034_000, 14.0))
        assertEquals(EventKind.COMPLETE, done.single().kind)
        assertEquals(RegenPhase.COMPLETED, e.phase)
    }

    @Test fun realDecemberSecondTraceTimeResetsBetweenPassiveFrames() {
        // Genuine 2026-12-02 samples: exact ordering, values and UTC times
        // from the supplied v1.0.3 diagnostic ZIP; no VIN is stored in this test.
        val at: (String) -> Long = { java.time.Instant.parse("2026-12-02T" + it + "Z").toEpochMilli() }
        val e = RegenEngine()
        e.consume(sample("22208D", at("08:36:08.000"), 200.0))
        e.consume(sample("222089", at("08:36:09.000"), 18_000.0))
        e.consume(sample("018B", at("08:36:13.000"), flag = RegenFlag.ACTIVE))
        e.consume(sample("018B", at("08:36:14.690"), flag = RegenFlag.ACTIVE))
        e.consume(sample("222089", at("08:52:27.603"), 19_978.0))
        e.consume(sample("22208D", at("08:52:47.181"), 214.3))
        e.consume(sample("018B", at("08:52:48.156"), flag = RegenFlag.ACTIVE))
        e.consume(sample("018B", at("08:52:49.633"), flag = RegenFlag.PASSIVE))
        // Critical counter reset occurred before second passive frame.
        e.consume(sample("222089", at("08:52:50.116"), 0.0))
        assertTrue(e.resetTime)
        e.consume(sample("018B", at("08:52:51.224"), flag = RegenFlag.PASSIVE))
        assertEquals(RegenPhase.FINISH_PENDING, e.phase)
        assertTrue(e.consume(sample("22207D", at("08:52:56.132"), 0.0)).isEmpty())
        val result = e.consume(sample("22208D", at("08:53:09.681"), 0.3))
        assertEquals(EventKind.COMPLETE, result.single().kind)
        assertEquals(RegenPhase.COMPLETED, e.phase)
        // Old implementation generated INTERRUPT here at 08:54:22 UTC.
        assertFalse(e.consume(sample("018B", at("08:54:22.662"),
            flag = RegenFlag.INACTIVE)).any { it.kind == EventKind.INTERRUPT })
    }

    @Test fun counterResetInReverseOrderAlsoCompletes() {
        val e = RegenEngine(); val t = 1_000_000L
        start(e, t)
        e.consume(sample("22208D", t + 900_000, 0.4))
        e.consume(sample("018B", t + 900_100, flag = RegenFlag.INACTIVE))
        e.consume(sample("018B", t + 900_200, flag = RegenFlag.INACTIVE))
        assertEquals(RegenPhase.FINISH_PENDING, e.phase)
        assertEquals(EventKind.COMPLETE, e.consume(sample("222089", t + 900_500, 7.0))
            .single().kind)
    }

    @Test fun ninetySecondsWithoutCounterResetIsUnresolvedNotInterrupted() {
        val e = RegenEngine(); val t = 1_000_000L
        start(e, t)
        e.consume(sample("018B", t + 10_000, flag = RegenFlag.INACTIVE))
        e.consume(sample("018B", t + 11_500, flag = RegenFlag.INACTIVE))
        e.consume(sample("22208D", t + 101_000, 181.0))
        val events = e.consume(sample("222089", t + 135_000, 19_200.0))
        assertEquals(RegenPhase.UNRESOLVED, e.phase)
        assertEquals(EventKind.UNRESOLVED, events.single().kind)
        assertFalse(events.any { it.kind == EventKind.INTERRUPT })
    }

    @Test fun fifteenSecondBleReconnectDoesNotBecomeNextTrip() {
        val e = RegenEngine(); val t = 1_000_000L
        start(e, t)
        assertEquals(EventKind.UNRESOLVED, e.onConnectionLost(t + 60_000)!!.kind)
        assertEquals(RegenPhase.UNRESOLVED, e.phase)
        assertNull(e.onTripVerified())
        e.consume(sample("22208D", t + 75_000, 183.0))
        e.consume(sample("222089", t + 76_000, 19_100.0))
        val resumed = e.consume(sample("018B", t + 76_300, flag = RegenFlag.ACTIVE)) +
            e.consume(sample("018B", t + 77_800, flag = RegenFlag.ACTIVE)) +
            e.consume(sample("010C", t + 79_000, 2000.0))
        assertEquals(RegenPhase.ACTIVE, e.phase)
        assertTrue(resumed.none { it.kind == EventKind.NEXT_TRIP_WARNING || it.kind == EventKind.START })
    }

    @Test fun delayedResetOnNextDayConfirmsCompletion() {
        val e = RegenEngine(); val t = 1_000_000L
        start(e, t)
        e.consume(sample("22208D", t + 16_000, 152.3))
        e.consume(sample("222089", t + 17_000, 22_505.0))
        e.onConnectionLost(t + 1_000_000)
        val next = t + 15 * 3_600_000L
        e.consume(sample("018B", next, flag = RegenFlag.INACTIVE))
        e.consume(sample("018B", next + 1_500, flag = RegenFlag.INACTIVE))
        e.consume(sample("22208D", next + 2_000, 0.0))
        val result = e.consume(sample("222089", next + 3_000, 42.0))
        assertEquals(EventKind.COMPLETE, result.single().kind)
        assertTrue(e.consume(sample("010C", next + 4_000, 1250.0))
            .none { it.kind == EventKind.NEXT_TRIP_WARNING || it.kind == EventKind.INTERRUPT })
    }

    @Test fun trueNewTripWithHighCountersAndSootCanWarnOfInterruption() {
        val e = RegenEngine(); val t = 1_000_000L
        start(e, t)
        e.onConnectionLost(t + 1_000_000)
        val next = t + 5 * 3_600_000L
        e.consume(sample("018B", next + 1_000, flag = RegenFlag.INACTIVE))
        e.consume(sample("018B", next + 2_000, flag = RegenFlag.INACTIVE))
        e.consume(sample("22208D", next + 3_000, 185.0))
        e.consume(sample("222089", next + 4_000, 22_000.0))
        // 120 seconds later, ECU remains connected with old counters.
        e.consume(sample("018B", next + 130_000, flag = RegenFlag.INACTIVE))
        e.consume(sample("22208D", next + 131_000, 185.0))
        e.consume(sample("222089", next + 132_000, 22_000.0))
        e.consume(sample("22208B", next + 132_500, 19.0))
        val events = e.consume(sample("010C", next + 133_000, 1300.0))
        assertEquals(EventKind.INTERRUPT, events.single().kind)
        assertEquals(RegenPhase.INTERRUPTED, e.phase)
    }

    @Test fun persistedResetFlagSurvivesProcessRestart() {
        val e = RegenEngine(); val t = 1_000_000L
        start(e, t)
        e.consume(sample("018B", t + 10_000, flag = RegenFlag.PASSIVE))
        e.consume(sample("222089", t + 11_000, 0.0))
        val second = RegenEngine()
        second.restore(RegenPhase.ACTIVE, e.activeSince, 0, null,
            e.lastDistanceBefore, e.lastTimeBefore, t + 15_000,
            savedTimeReset = e.resetTime, savedEndObserved = e.endObserved)
        second.consume(sample("018B", t + 16_000, flag = RegenFlag.PASSIVE))
        second.consume(sample("018B", t + 17_500, flag = RegenFlag.PASSIVE))
        assertEquals(EventKind.COMPLETE, second.consume(sample("22208D", t + 18_000, 0.1))
            .single().kind)
    }

    @Test fun estimateFinishUsesKnownReference() {
        val e = RegenEngine(); val t = 1_000_000L
        start(e, t)
        e.consume(sample("22207D", t + 100_000, 100.0))
        assertEquals(936L, e.snapshot(t + 100_100).remainingSeconds)
    }

    @Test fun historicalCorrectionOverridesOldFalseState() {
        val e = RegenEngine()
        e.restore(RegenPhase.INTERRUPTED, 100000L, 0, null, 220.0, 20_000.0, 500000L)
        e.recoverHistoricalCompletion(450000L)
        assertEquals(RegenPhase.COMPLETED, e.phase)
        assertEquals(450000L, e.lastCompletedAt)
    }
}
