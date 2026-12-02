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
}
