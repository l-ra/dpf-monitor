package cz.dpf.monitor

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.database.Cursor
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class ChartPoint(val timeMs: Long, val value: Double)

/**
 * Local, private telemetry store. No network calls and no storage permission.
 * Every successful and unsuccessful ECU reading is retained for 30 days.
 * Full ELM exchanges and events are retained for the same period.
 */
class TelemetryDatabase private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "dpf-telemetry.db", null, 1) {

    companion object {
        const val RETENTION_DAYS = 30L
        const val RETENTION_MS = RETENTION_DAYS * 24 * 60 * 60 * 1000L
        @Volatile private var instance: TelemetryDatabase? = null
        fun get(context: Context): TelemetryDatabase =
            instance ?: synchronized(this) {
                instance ?: TelemetryDatabase(context).also { instance = it }
            }
    }

    private var lastPurgeMs = 0L

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE samples (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            ts INTEGER NOT NULL,
            vin TEXT,
            command TEXT NOT NULL,
            value REAL,
            unit TEXT,
            quality TEXT NOT NULL,
            flag TEXT,
            trigger_pct REAL,
            payload_hex TEXT,
            reply TEXT
        )""")
        db.execSQL("CREATE INDEX sample_time ON samples(ts)")
        db.execSQL("CREATE INDEX sample_command_time ON samples(command, ts)")
        db.execSQL("""CREATE TABLE communications (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            ts INTEGER NOT NULL,
            message TEXT NOT NULL
        )""")
        db.execSQL("CREATE INDEX comm_time ON communications(ts)")
        db.execSQL("""CREATE TABLE events (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            ts INTEGER NOT NULL,
            kind TEXT NOT NULL,
            message TEXT NOT NULL
        )""")
        db.execSQL("CREATE INDEX event_time ON events(ts)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    /**
     * Record the decoded observation and its exact OBD request/reply together.
     * This is independent of the BLE/ELM callback logger. If the callback never
     * emits text, the communications table still receives every OBD response.
     */
    @Synchronized
    fun recordSample(vin: String?, cmd: String, raw: String, sample: SensorValue?, timestamp: Long = System.currentTimeMillis()) {
        val db = writableDatabase
        val quality = when {
            sample == null -> "error"
            sample.partial -> "partial"
            else -> "complete"
        }
        db.beginTransaction()
        try {
            db.compileStatement(
                "INSERT INTO samples(ts,vin,command,value,unit,quality,flag,trigger_pct,payload_hex,reply) VALUES(?,?,?,?,?,?,?,?,?,?)"
            ).use { stmt ->
                stmt.bindLong(1, timestamp)
                bindStringOrNull(stmt, 2, vin)
                stmt.bindString(3, cmd)
                if (sample?.number == null) stmt.bindNull(4) else stmt.bindDouble(4, sample.number)
                bindStringOrNull(stmt, 5, unitFor(cmd))
                stmt.bindString(6, quality)
                bindStringOrNull(stmt, 7, sample?.flag?.name)
                if (sample?.triggerPercent == null) stmt.bindNull(8) else stmt.bindDouble(8, sample.triggerPercent)
                bindStringOrNull(stmt, 9, sample?.rawHex)
                stmt.bindString(10, raw)
                stmt.executeInsert()
            }
            db.compileStatement("INSERT INTO communications(ts,message) VALUES(?,?)").use { stmt ->
                stmt.bindLong(1, timestamp)
                stmt.bindString(2, communicationLine(cmd, raw, quality))
                stmt.executeInsert()
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        purgeIfDue(timestamp)
    }

    private fun communicationLine(command: String, raw: String, quality: String): String =
        "OBD TX=" + command + " RX=" +
            raw.replace("\r", "\\r").replace("\n", "\\n") + " quality=" + quality

    @Synchronized
    fun recordCommunication(message: String, timestamp: Long = System.currentTimeMillis()) {
        writableDatabase.compileStatement("INSERT INTO communications(ts,message) VALUES(?,?)").use {
            it.bindLong(1, timestamp)
            it.bindString(2, message)
            it.executeInsert()
        }
        purgeIfDue(timestamp)
    }

    @Synchronized
    fun recordEvent(kind: String, message: String, timestamp: Long = System.currentTimeMillis()) {
        writableDatabase.compileStatement("INSERT INTO events(ts,kind,message) VALUES(?,?,?)").use {
            it.bindLong(1, timestamp)
            it.bindString(2, kind)
            it.bindString(3, message)
            it.executeInsert()
        }
        purgeIfDue(timestamp)
    }

    @Synchronized
    fun purgeExpired(now: Long = System.currentTimeMillis()) {
        val cutoff = now - RETENTION_MS
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("samples", "ts < ?", arrayOf(cutoff.toString()))
            db.delete("communications", "ts < ?", arrayOf(cutoff.toString()))
            db.delete("events", "ts < ?", arrayOf(cutoff.toString()))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        lastPurgeMs = now
    }

    private fun purgeIfDue(now: Long) {
        if (now - lastPurgeMs >= 3_600_000L) purgeExpired(now)
    }


    data class HistoricalCorrection(val originalEventAt: Long, val completedAt: Long)

    /**
     * Reconcile a false interruption only with stored positive physical
     * evidence (ACTIVE 018B and two high-to-low counter transitions).
     * Return PREVIOUSLY reconciled events too: 1.0.4 accidentally ignored an
     * existing CORRECTED_COMPLETE on its next startup, leaving stale UI state.
     *
     * No evidence -> no fabricated completion. Some installations lost older
     * telemetry on update; only a new read or a previously proven correction
     * may alter that historical result.
     */
    @Synchronized
    fun reconcileFalseInterruptions(now: Long = System.currentTimeMillis()): List<HistoricalCorrection> {
        val db = writableDatabase
        val interrupts = mutableListOf<Long>()
        db.rawQuery(
            "SELECT ts FROM events WHERE kind='INTERRUPT' AND ts>=? ORDER BY ts",
            arrayOf((now - RETENTION_MS).toString())
        ).use { cursor ->
            while (cursor.moveToNext()) interrupts += cursor.getLong(0)
        }

        fun resetAt(command: String, from: Long, until: Long, high: Double, low: Double): Long? {
            var highSeenAt: Long? = null
            var reset: Long? = null
            db.rawQuery(
                "SELECT ts,value FROM samples WHERE command=? AND ts BETWEEN ? AND ? " +
                    "AND quality!='error' AND value IS NOT NULL ORDER BY ts",
                arrayOf(command, from.toString(), until.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    val ts = c.getLong(0)
                    val value = c.getDouble(1)
                    if (value >= high) highSeenAt = ts
                    if (highSeenAt != null && ts > highSeenAt!! &&
                        value <= low && reset == null) reset = ts
                }
            }
            return reset
        }

        val corrected = mutableListOf<HistoricalCorrection>()
        for (originalAt in interrupts) {
            val marker = "original_event=" + originalAt
            val previous = db.rawQuery(
                "SELECT message FROM events WHERE kind='CORRECTED_COMPLETE' AND message LIKE ? " +
                    "ORDER BY ts DESC LIMIT 1", arrayOf("%" + marker + "%")
            ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
            if (previous != null) {
                val completed = Regex("completed_at=(\\d+)").find(previous)
                    ?.groupValues?.getOrNull(1)?.toLongOrNull() ?: originalAt
                corrected += HistoricalCorrection(originalAt, completed)
                continue
            }
            val from = originalAt - 30 * 60_000L
            val until = originalAt + 2 * 60_000L
            val active = db.rawQuery(
                "SELECT 1 FROM samples WHERE command='018B' AND flag='ACTIVE' " +
                    "AND ts BETWEEN ? AND ? LIMIT 1",
                arrayOf(from.toString(), until.toString())
            ).use { it.moveToFirst() }
            if (!active) continue
            val distance = resetAt("22208D", from, until, 10.0, 2.0) ?: continue
            val elapsed = resetAt("222089", from, until, 180.0, 45.0) ?: continue
            val completed = maxOf(distance, elapsed)
            recordEvent("CORRECTED_COMPLETE",
                "Potvrzeno dokončení po dřívějším falešném přerušení; " +
                    marker + "; completed_at=" + completed, now)
            corrected += HistoricalCorrection(originalAt, completed)
        }
        return corrected
    }

    @Synchronized
    fun latestEvents(limit: Int = 15): JSONArray {
        val array = JSONArray()
        readableDatabase.rawQuery(
            "SELECT ts,kind,message FROM events ORDER BY ts DESC LIMIT ?",
            arrayOf(limit.coerceIn(1, 100).toString())
        ).use { c ->
            while (c.moveToNext()) {
                array.put(JSONObject().put("at", c.getLong(0)).put("type", c.getString(1)).put("message", c.getString(2)))
            }
        }
        return array
    }

    data class DataCoverage(val totalSamples: Long, val firstAt: Long?, val lastAt: Long?)

    /** All charts share the exact same fixed X window and only use valid responses. */
    @Synchronized
    fun coverage(window: ChartWindow): DataCoverage {
        readableDatabase.rawQuery(
            "SELECT COUNT(*), MIN(ts), MAX(ts) FROM samples WHERE ts BETWEEN ? AND ?",
            arrayOf(window.fromMs.toString(), window.untilMs.toString())
        ).use { c ->
            c.moveToFirst()
            return DataCoverage(c.getLong(0),
                if (c.isNull(1)) null else c.getLong(1),
                if (c.isNull(2)) null else c.getLong(2))
        }
    }

    /**
     * Never average sensor values across a large bucket: AVG hides the
     * instantaneous DPF reset and short ACTIVE intervals. Preserve edges and
     * extrema instead, with gaps between trips drawn by TelemetryChart.
     *
     * Special virtual sensor 018B_ACTIVE shows ECU regenerative mode as 0/1.
     */
    /**
     * Separate DPF cycle events from noisy BLE / ECU reconnection diagnostics,
     * so connection failures cannot push meaningful regen conclusions off UI.
     */
    @Synchronized
    fun latestRegenEvents(limit: Int = 12): JSONArray =
        filteredEvents(true, limit)

    @Synchronized
    fun latestLinkEvents(limit: Int = 12): JSONArray =
        filteredEvents(false, limit)

    private fun filteredEvents(regeneration: Boolean, limit: Int): JSONArray {
        val categories = "'APPROACHING','START','COMPLETE','INTERRUPT'," +
            "'UNRESOLVED','NEXT_TRIP_WARNING','CORRECTED_COMPLETE'"
        val sql = "SELECT ts,kind,message FROM events WHERE kind " +
            (if (regeneration) "IN" else "NOT IN") +
            " (" + categories + ") ORDER BY ts DESC LIMIT ?"
        val array = JSONArray()
        readableDatabase.rawQuery(
            sql, arrayOf(limit.coerceIn(1, 50).toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                array.put(JSONObject().put("at", cursor.getLong(0))
                    .put("type", cursor.getString(1))
                    .put("message", cursor.getString(2)))
            }
        }
        return array
    }

    @Synchronized
    fun points(command: String, window: ChartWindow, maxBuckets: Int = 320): List<ChartPoint> {
        val sqlCommand = if (command == "018B_ACTIVE") "018B" else command
        val expression = when (command) {
            "018B" -> "trigger_pct"
            "018B_ACTIVE" -> "CASE WHEN flag='ACTIVE' THEN 1.0 " +
                "WHEN flag IN ('INACTIVE','PASSIVE') THEN 0.0 ELSE NULL END"
            else -> "value"
        }
        val raw = ArrayList<ChartPoint>()
        readableDatabase.rawQuery(
            "SELECT ts, $expression AS plotted FROM samples " +
                "WHERE command=? AND ts BETWEEN ? AND ? AND quality != 'error' " +
                "ORDER BY ts ASC",
            arrayOf(sqlCommand, window.fromMs.toString(), window.untilMs.toString())
        ).use { c ->
            while (c.moveToNext()) {
                if (!c.isNull(1)) raw.add(ChartPoint(c.getLong(0), c.getDouble(1)))
            }
        }
        return ChartDownsampler.preserveEdges(raw, window, maxBuckets)
    }


    /**
     * Streams all retained data to one ZIP using Android Storage Access Framework.
     * No temporary world-readable files. CSV records include raw ECU replies;
     * VIN and exact trip times may appear in an explicitly exported archive.
     */
    @Synchronized
    fun exportZip(stream: OutputStream, now: Long = System.currentTimeMillis()) {
        purgeExpired(now)
        val zip = ZipOutputStream(stream, StandardCharsets.UTF_8)
        try {
            writeCsv(zip, "telemetry.csv",
                "ts_utc,vin,command,value,unit,quality,flag,trigger_percent,payload_hex,reply",
                "SELECT ts,vin,command,value,unit,quality,flag,trigger_pct,payload_hex,reply FROM samples ORDER BY ts")
            writeCsv(zip, "events.csv", "ts_utc,kind,message",
                "SELECT ts,kind,message FROM events ORDER BY ts")
            zip.putNextEntry(ZipEntry("communication.txt"))
            // Existing installations may have zero communications rows (observed
            // in 1.0.3). Always reconstruct all raw OBD TX/RX from samples,
            // including historical data collected before this fix.
            zip.write("# DPF Monitor communication trace; timestamps UTC\n".toByteArray(StandardCharsets.UTF_8))
            zip.write("# Recorded BLE/ELM control and lifecycle messages\n".toByteArray(StandardCharsets.UTF_8))
            readableDatabase.rawQuery("SELECT ts,message FROM communications ORDER BY ts", null).use { c ->
                while (c.moveToNext()) {
                    val line = iso(c.getLong(0)) + " " + c.getString(1).replace("\r", "\\r").replace("\n", "\\n") + "\n"
                    zip.write(line.toByteArray(StandardCharsets.UTF_8))
                }
            }
            zip.write("# Complete OBD request/reply history reconstructed from telemetry (may overlap above)\n"
                .toByteArray(StandardCharsets.UTF_8))
            readableDatabase.rawQuery(
                "SELECT ts,command,reply,quality FROM samples ORDER BY ts", null
            ).use { c ->
                while (c.moveToNext()) {
                    val line = iso(c.getLong(0)) + " " +
                        communicationLine(c.getString(1), c.getString(2) ?: "", c.getString(3)) + "\n"
                    zip.write(line.toByteArray(StandardCharsets.UTF_8))
                }
            }
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("README.txt"))
            val coverage = coverage(ChartWindow.endingAt(30, now))
            val note = "DPF Monitor diagnostic export\n" +
                "Retained sample rows: " + coverage.totalSamples + "\n" +
                "First saved sample UTC: " +
                    (coverage.firstAt?.let(::iso) ?: "none") + "\n" +
                "Last saved sample UTC: " +
                    (coverage.lastAt?.let(::iso) ?: "none") + "\n" +
                "communication.txt includes live BLE logs and reconstructed original raw ECU replies.\n" +
                "Retention: last 30 days, cut-off UTC " + iso(now - RETENTION_MS) + "\n" +
                "Sensitive: exported data may include VIN, vehicle telemetry and exact times.\n" +
                "CSV fields are UTF-8, RFC4180-style quoting. All times UTC.\n"
            zip.write(note.toByteArray(StandardCharsets.UTF_8))
            zip.closeEntry()
        } finally { zip.finish(); zip.flush() }
    }

    private fun writeCsv(zip: ZipOutputStream, entry: String, header: String, sql: String) {
        zip.putNextEntry(ZipEntry(entry))
        zip.write((header + "\r\n").toByteArray(StandardCharsets.UTF_8))
        readableDatabase.rawQuery(sql, null).use { c ->
            while (c.moveToNext()) {
                val columns = (0 until c.columnCount).map { index ->
                    if (c.isNull(index)) "" else if (index == 0) iso(c.getLong(index))
                    else c.getString(index)
                }
                val line = columns.joinToString(",") { csv(it) } + "\r\n"
                zip.write(line.toByteArray(StandardCharsets.UTF_8))
            }
        }
        zip.closeEntry()
    }

    private fun iso(time: Long): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(time))

    private fun csv(v: String) = "\"" + v.replace("\"", "\"\"") + "\""

    private fun bindStringOrNull(stmt: android.database.sqlite.SQLiteStatement, column: Int, value: String?) =
        if (value == null) stmt.bindNull(column) else stmt.bindString(column, value)

    private fun unitFor(command: String): String? = when (command) {
        "018B" -> "%"
        "22208D" -> "km"
        "222089", "22207D" -> "s"
        "22208B", "22208C" -> "g"
        "22449A", "22449B" -> "C"
        "010C" -> "rpm"
        else -> null
    }
}
