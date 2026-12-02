package cz.dpf.monitor

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipInputStream

/**
 * Runs against Android's real SQLite provider and ZIP output streams. This
 * guards against the 1.0.3 incident: telemetry.csv was populated while
 * communication.txt was zero bytes.
 */
@RunWith(AndroidJUnit4::class)
class TelemetryExportTest {
    @Test fun communicationExportIncludesTrafficEvenIfLegacyLogTableEmpty() {
        val ctx: Context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = TelemetryDatabase.get(ctx)
        val now = System.currentTimeMillis()
        val raw = "7E80562208D085E\r\r>"
        db.recordSample(null, "22208D", raw,
            SensorValue("22208D", now, number = 214.2, rawHex = "085E"), now)
        db.writableDatabase.delete("communications", null, null)
        val data = ByteArrayOutputStream()
        db.exportZip(data, now + 1000)
        val names = mutableSetOf<String>()
        val communication = StringBuilder()
        ZipInputStream(ByteArrayInputStream(data.toByteArray())).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                names += entry.name
                if (entry.name == "communication.txt") {
                    communication.append(String(zip.readBytes(), StandardCharsets.UTF_8))
                }
                zip.closeEntry()
            }
        }
        assertTrue(names.contains("telemetry.csv"))
        assertTrue(names.contains("events.csv"))
        assertTrue(names.contains("communication.txt"))
        assertTrue("communication.txt must never be empty if telemetry exists",
            communication.isNotEmpty())
        assertTrue("Missing TX/RX reconstructed from old sample",
            communication.contains("OBD TX=22208D RX=7E80562208D085E"))
    }

    @Test fun newRecordsAreWrittenToBothTables() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val db = TelemetryDatabase.get(ctx)
        val now = System.currentTimeMillis()
        db.recordSample(null, "018B", "7E81009418B5303FF00\r>",
            SensorValue("018B", now, flag = RegenFlag.ACTIVE, partial = true), now)
        val count = db.readableDatabase.rawQuery(
            "SELECT count(*) FROM communications WHERE message LIKE 'OBD TX=018B RX=%'", null
        ).use { it.moveToFirst(); it.getInt(0) }
        assertTrue("Every diagnostic request should be independently logged", count > 0)
    }
    @Test fun oldFalseInterruptionIsCorrectedOnceWithRealEcuEvidence() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val db = TelemetryDatabase.get(ctx)
        val now = System.currentTimeMillis()
        val at = now - 80_000L
        // Previously 1.0.3 declared INTERRUPT after the ECU had already reset
        // both counters; regression based on the 2026-12-02 trace.
        db.recordSample(null, "018B", "7E81009418B5303FF00\r>",
            SensorValue("018B", at - 5 * 60_000L, flag = RegenFlag.ACTIVE),
            at - 5 * 60_000L)
        db.recordSample(null, "22208D", "7E80562208D085F\r>",
            SensorValue("22208D", at - 30_000L, number = 214.3), at - 30_000L)
        db.recordSample(null, "222089", "7E8056220890B25\r>",
            SensorValue("222089", at - 20_000L, number = 19978.0), at - 20_000L)
        db.recordSample(null, "222089", "7E8056220890000\r>",
            SensorValue("222089", at - 10_000L, number = 0.0), at - 10_000L)
        db.recordSample(null, "22208D", "7E80562208D0003\r>",
            SensorValue("22208D", at - 3_000L, number = 0.3), at - 3_000L)
        db.recordEvent("INTERRUPT", "Incorrect old interrupt", at)
        val first = db.reconcileFalseInterruptions(now)
        assertTrue(first.any { it.originalEventAt == at && it.completedAt > 0L })
        val before = db.readableDatabase.rawQuery(
            "SELECT count(*) FROM events WHERE kind='CORRECTED_COMPLETE' " +
                "AND message LIKE ?",
            arrayOf("%original_event=" + at + "%")
        ).use { it.moveToFirst(); it.getInt(0) }
        val second = db.reconcileFalseInterruptions(now + 2_000L)
        val after = db.readableDatabase.rawQuery(
            "SELECT count(*) FROM events WHERE kind='CORRECTED_COMPLETE' " +
                "AND message LIKE ?",
            arrayOf("%original_event=" + at + "%")
        ).use { it.moveToFirst(); it.getInt(0) }
        assertEquals("Correction is idempotent: no duplicate event", before, after)
        assertTrue("An existing correction must remain readable after restart",
            second.any { it.originalEventAt == at })
    }

    @Test fun chartQueriesRespectRangeAndKeepRegenerationPulse() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val db = TelemetryDatabase.get(ctx)
        val now = System.currentTimeMillis()
        val daysAgo = 6 * 86_400_000L
        db.recordSample(null, "22207D", "synthetic 6d",
            SensorValue("22207D", now - daysAgo, number = 5432.0), now - daysAgo)
        db.recordSample(null, "22207D", "synthetic 1h",
            SensorValue("22207D", now - 60 * 60_000L, number = 4321.0), now - 60 * 60_000L)
        val day = db.points("22207D", ChartWindow.endingAt(1, now))
        val week = db.points("22207D", ChartWindow.endingAt(7, now))
        assertTrue(day.any { it.value == 4321.0 })
        assertFalse(day.any { it.value == 5432.0 })
        assertTrue(week.any { it.value == 5432.0 })
        assertTrue(week.any { it.value == 4321.0 })

        val base = now - 70_000L
        db.recordSample(null, "018B", "INACTIVE",
            SensorValue("018B", base, flag = RegenFlag.INACTIVE, partial = true,
                triggerPercent = 20.0), base)
        db.recordSample(null, "018B", "ACTIVE",
            SensorValue("018B", base + 10_000L, flag = RegenFlag.ACTIVE, partial = true,
                triggerPercent = 100.0), base + 10_000L)
        db.recordSample(null, "018B", "INACTIVE",
            SensorValue("018B", base + 20_000L, flag = RegenFlag.INACTIVE,
                partial = true, triggerPercent = 12.0), base + 20_000L)
        val status = db.points("018B_ACTIVE", ChartWindow.endingAt(30, now), maxBuckets = 1)
        assertTrue("A brief ACTIVE period must not be averaged away",
            status.any { it.value == 1.0 })
        assertTrue(status.any { it.value == 0.0 })
        val coverage = db.coverage(ChartWindow.endingAt(1, now))
        assertTrue(coverage.totalSamples >= 5)
    }

    @Test fun alreadyStoredCorrectionIsReturnedAfterRestartAndRepairDoesNotRequireBle() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val db = TelemetryDatabase.get(ctx)
        val now = System.currentTimeMillis()
        val eventTime = now - 70_000L
        db.recordEvent("INTERRUPT", "Legacy event", eventTime)
        db.recordEvent("CORRECTED_COMPLETE",
            "Previously verified correction; original_event=" + eventTime +
                "; completed_at=" + (eventTime - 25_000L), now)
        val reconciled = db.reconcileFalseInterruptions(now + 100L)
        assertTrue("Existing corrections cannot be forgotten at restart",
            reconciled.any { it.originalEventAt == eventTime &&
                it.completedAt == eventTime - 25_000L })

        val preferences = ctx.getSharedPreferences("dpf_monitor_private", Context.MODE_PRIVATE)
        val beforeEngine = preferences.getString("engine", null)
        val beforeView = preferences.getString("view", null)
        try {
            preferences.edit().putString("engine",
                """{"phase":"INTERRUPTED","activeSince":0}""")
                .putString("view", """{"phase":"INTERRUPTED"}""").commit()
            val store = LocalStore(ctx)
            assertTrue(store.reconcileHistoricalState(now + 100L))
            assertEquals("COMPLETED", store.view().getString("phase"))
        } finally {
            val edit = preferences.edit()
            if (beforeEngine == null) edit.remove("engine")
            else edit.putString("engine", beforeEngine)
            if (beforeView == null) edit.remove("view")
            else edit.putString("view", beforeView)
            edit.commit()
        }
    }

    @Test fun connectionErrorsCannotPushRegenerationEventsOffTheList() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val db = TelemetryDatabase.get(ctx)
        val now = System.currentTimeMillis()
        db.recordEvent("COMPLETE", "Valid completed regen marker", now)
        for (i in 1..25) db.recordEvent("ECU", "BLE transient timeout " + i, now + i)
        val latest = db.latestRegenEvents(4)
        assertTrue((0 until latest.length()).any {
            latest.getJSONObject(it).getString("message") == "Valid completed regen marker"
        })
        val links = db.latestLinkEvents(5)
        assertTrue(links.length() > 0)
    }

}
