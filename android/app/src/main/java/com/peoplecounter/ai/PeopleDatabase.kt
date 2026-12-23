package com.peoplecounter.ai

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Thread-safe SQLite database in WAL mode storing Masuk/Keluar people crossing events.
 * Hardened against lock/IO exceptions so database hiccups never crash the UI.
 */
class PeopleDatabase(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    private val lock = Any()

    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS people_events (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                timestamp TEXT NOT NULL,
                direction TEXT NOT NULL,
                confidence REAL DEFAULT 0.0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE INDEX IF NOT EXISTS idx_people_events_timestamp
            ON people_events(timestamp)
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
    }

    fun todayDateStr(): String {
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    }

    fun nowTimestamp(): String {
        return SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
    }

    fun logPerson(direction: String, confidence: Float, timestamp: String = nowTimestamp()) {
        val safeDir = if (direction == DirectionTypes.KELUAR) DirectionTypes.KELUAR else DirectionTypes.MASUK
        synchronized(lock) {
            try {
                val cv = ContentValues().apply {
                    put("timestamp", timestamp)
                    put("direction", safeDir)
                    put("confidence", (confidence * 1000f).toInt() / 1000f)
                }
                writableDatabase.insert("people_events", null, cv)
            } catch (t: Throwable) {
                Log.e(TAG, "logPerson failed", t)
            }
        }
    }

    fun getCounts(dateStr: String = todayDateStr()): PeopleCounts {
        synchronized(lock) {
            var masuk = 0
            var keluar = 0
            try {
                readableDatabase.rawQuery(
                    """
                    SELECT direction, COUNT(*) AS cnt
                    FROM people_events
                    WHERE timestamp LIKE ?
                    GROUP BY direction
                    """.trimIndent(),
                    arrayOf("$dateStr%")
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        val dir = cursor.getString(0)
                        val cnt = cursor.getInt(1)
                        when (dir) {
                            DirectionTypes.MASUK -> masuk = cnt
                            DirectionTypes.KELUAR -> keluar = cnt
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "getCounts failed", t)
            }
            return PeopleCounts(masuk = masuk, keluar = keluar)
        }
    }

    fun getHourlyBreakdown(dateStr: String = todayDateStr()): HourlyBreakdown {
        synchronized(lock) {
            val labels = List(24) { h -> String.format(Locale.US, "%02d:00", h) }
            val masuk = IntArray(24)
            val keluar = IntArray(24)

            try {
                readableDatabase.rawQuery(
                    """
                    SELECT substr(timestamp, 12, 2) AS hr, direction, COUNT(*) AS cnt
                    FROM people_events
                    WHERE timestamp LIKE ?
                    GROUP BY hr, direction
                    """.trimIndent(),
                    arrayOf("$dateStr%")
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        val hr = cursor.getString(0)?.toIntOrNull() ?: continue
                        if (hr !in 0..23) continue
                        val dir = cursor.getString(1)
                        val cnt = cursor.getInt(2)
                        when (dir) {
                            DirectionTypes.MASUK -> masuk[hr] = cnt
                            DirectionTypes.KELUAR -> keluar[hr] = cnt
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "getHourlyBreakdown failed", t)
            }
            return HourlyBreakdown(
                date = dateStr,
                labels = labels,
                masuk = masuk,
                keluar = keluar
            )
        }
    }

    fun getRecentEvents(limit: Int = 15): List<PeopleEvent> {
        synchronized(lock) {
            val list = mutableListOf<PeopleEvent>()
            try {
                readableDatabase.rawQuery(
                    """
                    SELECT id, timestamp, direction, confidence
                    FROM people_events
                    ORDER BY id DESC
                    LIMIT ?
                    """.trimIndent(),
                    arrayOf(limit.toString())
                ).use { c ->
                    while (c.moveToNext()) {
                        list.add(
                            PeopleEvent(
                                id = c.getLong(0),
                                timestamp = c.getString(1),
                                direction = c.getString(2),
                                confidence = c.getFloat(3)
                            )
                        )
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "getRecentEvents failed", t)
            }
            return list
        }
    }

    fun getAllEvents(dateStr: String? = null): List<PeopleEvent> {
        synchronized(lock) {
            val list = mutableListOf<PeopleEvent>()
            try {
                val cursor = if (!dateStr.isNullOrBlank()) {
                    readableDatabase.rawQuery(
                        "SELECT id, timestamp, direction, confidence FROM people_events WHERE timestamp LIKE ? ORDER BY id ASC",
                        arrayOf("$dateStr%")
                    )
                } else {
                    readableDatabase.rawQuery(
                        "SELECT id, timestamp, direction, confidence FROM people_events ORDER BY id ASC",
                        null
                    )
                }
                cursor.use { c ->
                    while (c.moveToNext()) {
                        list.add(
                            PeopleEvent(
                                id = c.getLong(0),
                                timestamp = c.getString(1),
                                direction = c.getString(2),
                                confidence = c.getFloat(3)
                            )
                        )
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "getAllEvents failed", t)
            }
            return list
        }
    }

    fun buildCsv(dateStr: String? = null): String {
        val events = getAllEvents(dateStr)
        val sb = StringBuilder()
        sb.append("ID,Tarikh & Masa,Arah,Keyakinan AI (%)\n")
        for (ev in events) {
            val pct = String.format(Locale.US, "%.1f", ev.confidence * 100f)
            sb.append("${ev.id},\"${ev.timestamp}\",\"${ev.direction}\",$pct\n")
        }
        return sb.toString()
    }

    fun resetCounts() {
        synchronized(lock) {
            try {
                writableDatabase.delete("people_events", null, null)
            } catch (t: Throwable) {
                Log.e(TAG, "resetCounts failed", t)
            }
        }
    }

    companion object {
        private const val TAG = "PeopleDatabase"
        private const val DB_NAME = "people_counter.db"
        private const val DB_VERSION = 1
    }
}
